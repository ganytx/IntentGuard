package com.intentguard.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.intentguard.app.IntentGuardApplication
import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.SupportedApp
import com.intentguard.app.engine.DebugTraceStore
import com.intentguard.app.engine.FocusDriftMonitor
import com.intentguard.app.engine.ScreenScanTrace
import com.intentguard.app.overlay.Haptics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class LiveServiceStatus(
    val isConnected: Boolean = false,
    val pillAttached: Boolean = false,
    val activePackage: String = "",
    val scene: BilibiliScene = BilibiliScene.OTHER,
    val detectedCardsCount: Int = 0,
    val activeBlockedCount: Int = 0,
    val lastScanLatencyMs: Long = 0L,
    val lastError: String = "",
    val lastDiagnostic: String = ""
)

object ServiceStatusBus {
    private val _status = MutableStateFlow(LiveServiceStatus())
    val status: StateFlow<LiveServiceStatus> = _status.asStateFlow()

    val rescanRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val scrollPassthroughRequests = MutableSharedFlow<FloatArray>(extraBufferCapacity = 4)

    fun update(block: (LiveServiceStatus) -> LiveServiceStatus) {
        _status.value = block(_status.value)
    }
}

/**
 * 净流 · v4.0 双线程零错帧刚体追踪引擎 + 跨应用（B 站 / 知乎）与详情页推荐流守护：
 * 1. 专用高优线程 VeilTrackThread（URGENT_DISPLAY）：严禁执行树遍历，每帧仅做 1 次锚点 + 1 次容器刷新（~1.2ms），
 *    驱动 v4.0 VeilMotionEngine 单刚体 World Y 步进与顶部栏动态折叠裁剪，彻底根治晃动与错位；
 * 2. 独立发现线程 VeilDiscoverThread：浅层直扫 RecyclerView 命中 0.05ms 内存缓存，支持视口边缘半截入屏卡片识别、
 *    播放/详情页下方相关推荐流屏蔽与跨应用平台适配；
 * 3. 主线程零无障碍 IPC 阻塞：onAccessibilityEvent 与全量发现全部脱离主线程，保障 120Hz Canvas VSync 零掉帧。
 */
class IntentAccessibilityService : AccessibilityService() {

    private data class TrackedVeilNode(
        val card: CardSnapshot,
        val verdict: CardVerdict,
        val node: AccessibilityNodeInfo?,
        val unclippedTop: Int,
        val unclippedBottom: Int,
        val isTwoCol: Boolean,
        val wasClippedTop: Boolean,
        val wasClippedBottom: Boolean,
        val missedMergeCount: Int = 0
    )

    private data class FallbackAnchorNode(
        val node: AccessibilityNodeInfo,
        val unclippedTop: Int,
        val unclippedBottom: Int
    )

    private data class DiscoveredBlockedCandidate(
        val snapshot: CardSnapshot,
        val verdict: CardVerdict,
        val node: AccessibilityNodeInfo?,
        val isTwoCol: Boolean
    )

    private data class MergeDiscoveredRequest(
        val blockedCandidates: List<DiscoveredBlockedCandidate>,
        val fallbackAnchorNodes: List<AccessibilityNodeInfo>,
        val totalVisibleCount: Int,
        val clipTopHint: Int,
        val clipBottomHint: Int,
        val updateInsets: Boolean,
        val headerInsetFromFcTop: Int,
        val footerInsetFromFcBottom: Int,
        val headerAnchorNode: AccessibilityNodeInfo? = null,
        val headerAnchorOffsetPx: Int = 0,
        val footerAnchorNode: AccessibilityNodeInfo? = null,
        val footerAnchorOffsetPx: Int = 0,
        val subHeaderGuardNode: AccessibilityNodeInfo? = null,
        val subHeaderGuardOffsetPx: Int = 0,
        val isSettledReconcile: Boolean,
        val isDetailScene: Boolean
    )

    private data class FastCardResult(
        val snapshot: CardSnapshot,
        val node: AccessibilityNodeInfo,
        val isTwoCol: Boolean
    )

    private data class FastDiscoverBatch(
        val visible: List<FastCardResult>,
        val prefetchOnly: List<CardSnapshot>
    )

    private data class TargetWindowMatch(
        val root: AccessibilityNodeInfo,
        val windowId: Int,
        val bounds: Rect
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Dedicated urgent thread for ~1ms rigid-body anchor tracking & atomic merges (NEVER runs tree walks!)
    private var trackThread: HandlerThread? = null
    private var trackHandler: Handler? = null

    // Separate thread for shallow RecyclerView discovery & background window/player checks
    private var discoverThread: HandlerThread? = null
    private var discoverHandler: Handler? = null

    private lateinit var watchTracker: WatchSessionTracker
    private lateinit var app: IntentGuardApplication
    private val focusDriftMonitor = FocusDriftMonitor()
    private val driftDecisionCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Pair<Boolean, String>>>()
    private val appLabelCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var driftMonitorJob: Job? = null

    @Volatile private var currentSettings: GuardSettings = GuardSettings()
    @Volatile private var currentCalibrations: List<CalibrationRuleEntity> = emptyList()
    @Volatile private var currentPackage: String = ""
    @Volatile private var currentActivityClass: String = ""
    @Volatile private var activeScene: BilibiliScene = BilibiliScene.OTHER
    @Volatile private var activePlayingTitleNorm: String? = null
    @Volatile private var activePlayingTitleRaw: String? = null

    private var discoveryJob: Job? = null

    @Volatile private var fullDiscoveryInFlight: Boolean = false
    @Volatile private var fullDiscoveryNeedsRerun: Boolean = false
    @Volatile private var fullDiscoveryScheduledAtMs: Long = 0L
    @Volatile private var fastDiscoverScheduledAtMs: Long = 0L
    @Volatile private var positionSyncUntilMs: Long = 0L
    @Volatile private var positionSyncRunning: Boolean = false
    @Volatile private var lastFullSceneCheckMs: Long = 0L

    // Owned & mutated ONLY on VeilTrackThread (published as immutable snapshot for click-guard reads)
    private var trackNodes: MutableList<TrackedVeilNode> = ArrayList()
    private var trackFallbackAnchors: MutableList<FallbackAnchorNode> = ArrayList()
    private var headerInsetFromFcTop: Int = 0
    private var footerInsetFromFcBottom: Int = 0
    private var headerAnchorNode: AccessibilityNodeInfo? = null
    private var headerAnchorOffsetPx: Int = 0
    private var footerAnchorNode: AccessibilityNodeInfo? = null
    private var footerAnchorOffsetPx: Int = 0
    private var subHeaderGuardNode: AccessibilityNodeInfo? = null
    private var subHeaderGuardOffsetPx: Int = 0
    private var liveRecyclerClipTop: Int = 0
    private var liveRecyclerClipBottom: Int = 0

    @Volatile private var trackedVeilsSnapshot: List<CardSnapshot> = emptyList()
    @Volatile private var latestVisibleCards: List<CardSnapshot> = emptyList()
    @Volatile private var feedContainerNode: AccessibilityNodeInfo? = null
    @Volatile private var feedClipTop: Int = 0
    @Volatile private var feedClipBottom: Int = 0
    @Volatile private var activeTargetWindowId: Int = -1
    @Volatile private var activeTargetWindowBounds: Rect? = null
    @Volatile private var lastViewScrolledAtMs: Long = 0L
    @Volatile private var lastInScrollDiscoverAtMs: Long = 0L
    @Volatile private var lastMotionProbeAtMs: Long = 0L
    @Volatile private var lastFastDiscoverCount: Int = 0
    @Volatile private var lastOtherAppCheckAtMs: Long = 0L

    // Accidental tap-through guard (strictly tracks source scene/activity/title to prevent false GLOBAL_ACTION_BACK!)
    @Volatile private var blockedCardTitlesOnScreen: Map<String, String> = emptyMap()
    @Volatile private var lastBlockedClickCardKey: String? = null
    @Volatile private var lastBlockedClickTitleNorm: String = ""
    @Volatile private var lastBlockedClickFromScene: BilibiliScene = BilibiliScene.OTHER
    @Volatile private var lastBlockedClickFromActivity: String = ""
    @Volatile private var lastBlockedClickFromPlayingNorm: String? = null
    @Volatile private var lastBlockedClickAtMs: Long = 0L
    @Volatile private var lastAutoBackAtMs: Long = 0L

    private val trackRect = Rect()
    private val fcTrackRect = Rect()
    private val chromeTrackRect = Rect()

    private fun activeParserFor(pkg: String?): ContentPlatformParser? =
        PlatformRegistry.findParser(pkg, currentSettings.enabledApps)

    private fun isGuarded(pkg: String?): Boolean = activeParserFor(pkg) != null

    /**
     * 阶段 1（仅运行在 VeilTrackThread）：~1.2ms 单锚点刚体步进 + 实时动态视口裁剪追踪（完整保留 v4.0 手感）。
     */
    private val positionRefreshRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val settings = currentSettings

            if (!isGuarded(currentPackage) || settings.isCurrentlyPaused()) {
                positionSyncRunning = false
                clearTrackStateOnTrackThread()
                app.overlayManager?.clearAllVeils()
                return
            }

            if (trackNodes.isNotEmpty()) {
                advanceTrackedByLiveAnchorOnTrackThread(pushStep = true)
            }

            if (now < positionSyncUntilMs) {
                val spent = SystemClock.uptimeMillis() - now
                val nextDelay = (7L - spent).coerceAtLeast(1L)
                trackHandler?.postDelayed(this, nextDelay)
            } else {
                positionSyncRunning = false
                // Ensure final 0-delta brake tick is sent so motion engine settles cleanly with zero overshoot
                if (trackNodes.isNotEmpty()) {
                    app.overlayManager?.pushRigidStepFast(0f, feedClipTop, feedClipBottom)
                }
            }
        }
    }

    /**
     * 内容变动微探针（运行在 VeilTrackThread）：
     * 当 B 站搜索栏折叠/展开（AppBarLayout）或竖屏简介抽屉拖动未触发 TYPE_VIEW_SCROLLED 仅触发 CONTENT_CHANGED 时，
     * 1ms 内检测顶部栏或锚点卡片是否发生位移，一旦移动 >=2px 立即唤醒 120Hz 刚体追踪，根治搜索栏弹回瞬间 150px 脱节！
     */
    private val motionProbeRunnable = Runnable {
        val settings = currentSettings
        if (!isGuarded(currentPackage) || settings.isCurrentlyPaused()) return@Runnable
        if (trackNodes.isEmpty() || positionSyncRunning) return@Runnable

        val (screenW, screenH) = screenSizePx()
        val prevClipTop = feedClipTop
        val prevClipBot = feedClipBottom
        val clipChanged = refreshLiveViewportClipOnTrackThread(screenW, screenH)
        val clipDelta = maxOf(abs(feedClipTop - prevClipTop), abs(feedClipBottom - prevClipBot))
        val dy = advanceTrackedByLiveAnchorOnTrackThread(pushStep = false)

        if (abs(dy) >= 2 || (clipChanged && clipDelta >= 2)) {
            app.overlayManager?.pushRigidStepFast(dy.toFloat(), feedClipTop, feedClipBottom)
            kickPositionSyncLoop(durationMs = 340L)
            scheduleSettleReconcile(delayMs = 190L)
        }
    }

    /**
     * 停稳微调（仅运行在 VeilTrackThread）：滑动停止约 180ms 后对屏幕可见遮罩做一次无裁切精确校准，
     * 消除极微小的累积误差，由 VeilMotionEngine 柔和吸收，绝不跳变。
     */
    private val settleReconcileRunnable = Runnable {
        val settings = currentSettings
        if (!isGuarded(currentPackage) || settings.isCurrentlyPaused()) return@Runnable
        if (SystemClock.uptimeMillis() < positionSyncUntilMs - 120L) return@Runnable
        if (trackNodes.isEmpty()) return@Runnable

        val (screenW, screenH) = screenSizePx()
        refreshLiveViewportClipOnTrackThread(screenW, screenH)
        val clipTop = feedClipTop
        val clipBottom = feedClipBottom
        val rClipTop = if (liveRecyclerClipBottom > liveRecyclerClipTop + 80) liveRecyclerClipTop else clipTop
        val rClipBottom = if (liveRecyclerClipBottom > liveRecyclerClipTop + 80) liveRecyclerClipBottom else clipBottom
        val overlayMgr = app.overlayManager ?: return@Runnable

        val reconciled = ArrayList<TrackedVeilNode>(trackNodes.size)
        val liveEntries = ArrayList<Pair<CardSnapshot, CardVerdict>>(trackNodes.size)
        val rect = Rect()

        for (item in trackNodes) {
            if (app.pipeline.isUnveiledInSession(item.card.cardKey)) continue
            var nextItem = item
            val node = item.node
            if (node != null) {
                try {
                    if (node.refresh()) {
                        node.getBoundsInScreen(rect)
                        if (rect.width() >= 60 && rect.height() >= 40) {
                            val unclipped = overlayMgr.reconstructUnclippedBounds(
                                left = rect.left.coerceAtLeast(0),
                                top = rect.top,
                                right = rect.right.coerceAtMost(screenW),
                                bottom = rect.bottom,
                                cardKey = item.card.cardKey,
                                isTwoCol = item.isTwoCol,
                                clipTop = clipTop,
                                clipBottom = clipBottom,
                                recyclerClipTop = rClipTop,
                                recyclerClipBottom = rClipBottom
                            )
                            val newTop = unclipped.top.toInt()
                            val newBottom = unclipped.bottom.toInt()
                            // Reject ViewHolder recycle jumps or cross-column swaps
                            if (abs(newTop - item.unclippedTop) < screenH * 0.25f &&
                                abs(unclipped.left - item.card.boundsLeft) < screenW * 0.18f
                            ) {
                                val updatedCard = item.card.copy(
                                    boundsLeft = unclipped.left.toInt().coerceAtLeast(0),
                                    boundsTop = newTop,
                                    boundsRight = unclipped.right.toInt().coerceAtMost(screenW),
                                    boundsBottom = newBottom
                                )
                                nextItem = item.copy(
                                    card = updatedCard,
                                    unclippedTop = newTop,
                                    unclippedBottom = newBottom,
                                    wasClippedTop = unclipped.clippedTop,
                                    wasClippedBottom = unclipped.clippedBottom,
                                    missedMergeCount = 0
                                )
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            if (clipBottom > clipTop && (nextItem.unclippedBottom <= clipTop || nextItem.unclippedTop >= clipBottom)) {
                continue
            }
            reconciled.add(nextItem)
            liveEntries.add(nextItem.card to nextItem.verdict)
        }

        trackNodes = reconciled
        trackedVeilsSnapshot = reconciled.map { it.card }
        overlayMgr.pushVeilFrameFast(
            blockedEntries = liveEntries,
            settings = settings,
            viewportClipTop = clipTop,
            viewportClipBottom = clipBottom,
            isActivelyScrolling = false,
            targetWindowId = activeTargetWindowId,
            targetWindowBounds = activeTargetWindowBounds,
            allowIndividualCorrection = true
        )
    }

    /**
     * 阶段 2（仅运行在 VeilDiscoverThread，绝不阻塞 VeilTrackThread）：
     * 浅层扫描当前平台 RecyclerView（同时支持首页双列/全宽、播放页单列/双列相关推荐、知乎信息流），
     * 0.05ms 命中内存缓存并提交给 VeilTrackThread 做同帧原子融合，同时对即将入屏的卡片提前预判 LLM！
     */
    private val fastDiscoverRunnable = Runnable {
        fastDiscoverScheduledAtMs = 0L
        val settings = currentSettings
        val parser = activeParserFor(currentPackage)
        if (parser == null || settings.isCurrentlyPaused()) return@Runnable

        val fc = feedContainerNode
        val fcValid = try {
            fc != null && fc.refresh()
        } catch (_: Throwable) {
            false
        }
        if (!fcValid || fc == null) {
            scheduleFullDiscovery(delayMs = 20L)
            return@Runnable
        }

        val (screenW, screenH) = screenSizePx()
        val fcRect = Rect()
        try {
            fc.getBoundsInScreen(fcRect)
        } catch (_: Throwable) {
            scheduleFullDiscovery(delayMs = 20L)
            return@Runnable
        }
        if (fcRect.width() < screenW * 0.65f || fcRect.height() < screenH * 0.22f) {
            clearVeilsKeepWatchTracker()
            scheduleFullDiscovery(delayMs = 30L)
            return@Runnable
        }

        val density = resources.displayMetrics.density
        val isDetailScene = activeScene == BilibiliScene.VIDEO_PLAYER
        val maxTopRatio = if (isDetailScene) 0.58f else 0.21f
        val minSafeTop = (36f * density).toInt()
        val baseClipTop = if (feedClipTop in minSafeTop..(screenH * maxTopRatio).toInt()) {
            maxOf(fcRect.top, feedClipTop)
        } else {
            (fcRect.top + headerInsetFromFcTop).coerceIn(minSafeTop, (screenH * maxTopRatio).toInt())
        }
        val liveClipTop = baseClipTop.coerceIn(minSafeTop, (screenH * maxTopRatio).toInt())
        val baseClipBottom = if (feedClipBottom in (liveClipTop + (100f * density).toInt())..screenH) {
            minOf(fcRect.bottom, feedClipBottom)
        } else {
            (fcRect.bottom - footerInsetFromFcBottom).coerceIn(liveClipTop + (100f * density).toInt(), screenH)
        }
        val liveClipBottom = baseClipBottom.coerceIn(liveClipTop + (100f * density).toInt(), screenH)

        val batch = extractCardsShallowFromRecycler(
            recycler = fc,
            parser = parser,
            isDetailScene = isDetailScene,
            excludeNormTitle = if (isDetailScene) activePlayingTitleNorm else null,
            screenWidth = screenW,
            screenHeight = screenH,
            clipTop = liveClipTop,
            clipBottom = liveClipBottom,
            recyclerClipTop = fcRect.top,
            recyclerClipBottom = fcRect.bottom,
            density = density
        )
        if (batch == null) {
            clearVeilsKeepWatchTracker()
            return@Runnable
        }
        val fastCards = batch.visible
        lastFastDiscoverCount = fastCards.size
        if (fastCards.isEmpty() && batch.prefetchOnly.isEmpty()) {
            scheduleFullDiscovery(delayMs = 45L)
            return@Runnable
        }

        val snapshots = fastCards.map { it.snapshot }
        latestVisibleCards = snapshots

        val blockedCandidates = ArrayList<DiscoveredBlockedCandidate>(fastCards.size)
        val uncachedCards = ArrayList<CardSnapshot>()
        val fallbackPool = ArrayList<Pair<Int, AccessibilityNodeInfo>>(6)
        val midY = (liveClipTop + liveClipBottom) / 2

        for (fcItem in fastCards) {
            val scannedCard = fcItem.snapshot
            val memVerdict = app.pipeline.peekMemoryVerdict(scannedCard, settings)
            if (memVerdict != null) {
                if (memVerdict.shouldBlock && !app.pipeline.isUnveiledInSession(scannedCard.cardKey)) {
                    blockedCandidates.add(
                        DiscoveredBlockedCandidate(
                            snapshot = scannedCard,
                            verdict = memVerdict,
                            node = fcItem.node,
                            isTwoCol = fcItem.isTwoCol
                        )
                    )
                } else {
                    val unclipped = scannedCard.boundsTop > fcRect.top + 14 && scannedCard.boundsBottom < fcRect.bottom - 14
                    if (unclipped) {
                        fallbackPool.add(abs((scannedCard.boundsTop + scannedCard.boundsBottom) / 2 - midY) to fcItem.node)
                    }
                }
            } else {
                uncachedCards.add(scannedCard)
                val unclipped = scannedCard.boundsTop > fcRect.top + 14 && scannedCard.boundsBottom < fcRect.bottom - 14
                if (unclipped) {
                    fallbackPool.add(abs((scannedCard.boundsTop + scannedCard.boundsBottom) / 2 - midY) to fcItem.node)
                }
            }
        }

        // Prefetch off-screen / barely-entering RecyclerView cards so LLM verdicts are cached BEFORE entry!
        for (pre in batch.prefetchOnly) {
            if (app.pipeline.peekMemoryVerdict(pre, settings) == null) {
                uncachedCards.add(pre)
            }
        }

        val bestFallbacks = fallbackPool
            .sortedBy { it.first }
            .take(3)
            .map { it.second }

        val req = MergeDiscoveredRequest(
            blockedCandidates = blockedCandidates,
            fallbackAnchorNodes = bestFallbacks,
            totalVisibleCount = snapshots.size,
            clipTopHint = liveClipTop,
            clipBottomHint = liveClipBottom,
            updateInsets = false,
            headerInsetFromFcTop = headerInsetFromFcTop,
            footerInsetFromFcBottom = footerInsetFromFcBottom,
            isSettledReconcile = false,
            isDetailScene = isDetailScene
        )
        trackHandler?.post { applyMergeOnTrackThread(req) }

        if (uncachedCards.isNotEmpty()) {
            evaluateUncachedParallel(uncachedCards)
        }

        val now = SystemClock.uptimeMillis()
        val stillScrolling = now < positionSyncUntilMs - 90L
        if (!stillScrolling && now - lastFullSceneCheckMs > 2200L) {
            scheduleFullDiscovery(delayMs = 140L)
        }
    }

    private val inScrollDiscoverRunnable = Runnable {
        fastDiscoverRunnable.run()
    }

    /**
     * 刷新 feedContainerNode 及顶部/底部 Chrome 实时锚点，120Hz 精确跟随搜索栏折叠/展开与简介条滑动，
     * 同时分离 RecyclerView 实际裁剪边界（liveRecyclerClipTop/Bottom）与视觉裁剪边界（feedClipTop/Bottom）。
     */
    private fun refreshLiveViewportClipOnTrackThread(screenW: Int, screenH: Int): Boolean {
        val fc = feedContainerNode ?: return false
        val density = resources.displayMetrics.density
        val isDetail = activeScene == BilibiliScene.VIDEO_PLAYER
        val maxTopRatio = if (isDetail) 0.62f else 0.21f
        return try {
            if (!fc.refresh()) return false
            fc.getBoundsInScreen(fcTrackRect)
            if (fcTrackRect.width() < screenW * 0.65f || fcTrackRect.height() < screenH * 0.20f) {
                return false
            }
            liveRecyclerClipTop = fcTrackRect.top
            liveRecyclerClipBottom = fcTrackRect.bottom

            val minSafeTop = (36f * density).toInt()
            val maxSafeTop = (screenH * maxTopRatio).toInt()

            // 1. Live top chrome anchor ("推荐" tab bar / "简介" tab bar) -> 0px error as search bar collapses/expands!
            var headerTop = 0
            headerAnchorNode?.let { hNode ->
                try {
                    if (hNode.refresh()) {
                        hNode.getBoundsInScreen(chromeTrackRect)
                        if (chromeTrackRect.width() > 20 && chromeTrackRect.height() in 1..(screenH * 0.50f).toInt()) {
                            val cand = chromeTrackRect.bottom + headerAnchorOffsetPx
                            if (cand in minSafeTop..maxSafeTop) {
                                headerTop = cand
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            // 2. Optional detail-page intro / triple-action sub-header guard (moves up naturally as user scrolls past it!)
            var subGuardTop = 0
            if (isDetail) {
                subHeaderGuardNode?.let { sNode ->
                    try {
                        if (sNode.refresh()) {
                            sNode.getBoundsInScreen(chromeTrackRect)
                            if (chromeTrackRect.width() > 40 && chromeTrackRect.height() in 1..(screenH * 0.45f).toInt()) {
                                val cand = chromeTrackRect.bottom + subHeaderGuardOffsetPx
                                if (cand in minSafeTop..(screenH * 0.84f).toInt()) {
                                    subGuardTop = cand
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            // 3. Live bottom nav anchor ("首页/我的")
            var footerBottom = screenH
            footerAnchorNode?.let { fNode ->
                try {
                    if (fNode.refresh()) {
                        fNode.getBoundsInScreen(chromeTrackRect)
                        if (chromeTrackRect.width() > 20 && chromeTrackRect.height() in 1..(110f * density).toInt()) {
                            val cand = chromeTrackRect.top + footerAnchorOffsetPx
                            if (cand in (screenH * 0.78f).toInt()..screenH) {
                                footerBottom = cand
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            val fallbackTop = (fcTrackRect.top + headerInsetFromFcTop).coerceIn(minSafeTop, maxSafeTop)
            val resolvedTop = when {
                headerTop > 0 -> maxOf(fcTrackRect.top, headerTop, subGuardTop).coerceIn(minSafeTop, (screenH * 0.84f).toInt())
                subGuardTop > 0 -> maxOf(fcTrackRect.top, subGuardTop).coerceIn(minSafeTop, (screenH * 0.84f).toInt())
                else -> fallbackTop
            }
            val fallbackBottom = (fcTrackRect.bottom - footerInsetFromFcBottom).coerceIn(resolvedTop + (100f * density).toInt(), screenH)
            val resolvedBottom = if (footerBottom < screenH) {
                minOf(fcTrackRect.bottom, footerBottom).coerceIn(resolvedTop + (100f * density).toInt(), screenH)
            } else {
                fallbackBottom
            }

            val changed = abs(resolvedTop - feedClipTop) >= 1 || abs(resolvedBottom - feedClipBottom) >= 1
            feedClipTop = resolvedTop
            feedClipBottom = resolvedBottom
            changed
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 在 VeilTrackThread 上读取多锚点中位数 Δy（优先未裁切卡，容错单节点回收/裁切异常），
     * 同步平移所有已追踪遮罩与备选锚点并推入刚体步进。
     */
    private fun advanceTrackedByLiveAnchorOnTrackThread(pushStep: Boolean): Int {
        val (screenW, screenH) = screenSizePx()
        refreshLiveViewportClipOnTrackThread(screenW, screenH)
        val clipTop = feedClipTop
        val clipBottom = feedClipBottom
        val rClipTop = if (liveRecyclerClipBottom > liveRecyclerClipTop + 80) liveRecyclerClipTop else clipTop
        val rClipBottom = if (liveRecyclerClipBottom > liveRecyclerClipTop + 80) liveRecyclerClipBottom else clipBottom
        val midScreenY = (clipTop + clipBottom) / 2

        val measuredDy = measureAnchorDyOnTrackThread(screenH, rClipTop, rClipBottom, midScreenY)
        val rigidDy = measuredDy ?: 0

        if (rigidDy != 0) {
            val updated = ArrayList<TrackedVeilNode>(trackNodes.size)
            for (item in trackNodes) {
                if (app.pipeline.isUnveiledInSession(item.card.cardKey)) continue
                val newTop = item.unclippedTop + rigidDy
                val newBottom = item.unclippedBottom + rigidDy
                if (clipBottom > clipTop && (newBottom <= clipTop - 180 || newTop >= clipBottom + 180)) {
                    continue
                }
                val updatedCard = item.card.copy(boundsTop = newTop, boundsBottom = newBottom)
                updated.add(
                    item.copy(
                        card = updatedCard,
                        unclippedTop = newTop,
                        unclippedBottom = newBottom,
                        wasClippedTop = rClipBottom > rClipTop && newTop < rClipTop + 10,
                        wasClippedBottom = rClipBottom > rClipTop && newBottom > rClipBottom - 10
                    )
                )
            }
            trackNodes = updated
            trackedVeilsSnapshot = updated.map { it.card }
            if (trackFallbackAnchors.isNotEmpty()) {
                val movedFallbacks = ArrayList<FallbackAnchorNode>(trackFallbackAnchors.size)
                for (fb in trackFallbackAnchors) {
                    val nt = fb.unclippedTop + rigidDy
                    val nb = fb.unclippedBottom + rigidDy
                    if (clipBottom <= clipTop || (nb > clipTop - 120 && nt < clipBottom + 120)) {
                        movedFallbacks.add(fb.copy(unclippedTop = nt, unclippedBottom = nb))
                    }
                }
                trackFallbackAnchors = movedFallbacks
            }
        }

        if (pushStep) {
            app.overlayManager?.pushRigidStepFast(
                rigidDy = rigidDy.toFloat(),
                viewportClipTop = clipTop,
                viewportClipBottom = clipBottom
            )
        }
        return rigidDy
    }

    /**
     * 多锚点中位数共识测距：采样最多 4 个可靠未裁切/单边未裁切节点取中位数，
     * 彻底杜绝单节点被 RecyclerView 回收或瞬时裁切导致的抖动与追踪冻结！
     */
    private fun measureAnchorDyOnTrackThread(
        screenH: Int,
        recyclerClipTop: Int,
        recyclerClipBottom: Int,
        midScreenY: Int
    ): Int? {
        val maxReasonableDy = (screenH * 0.42f).toInt()
        val hasClip = recyclerClipBottom > recyclerClipTop + 80
        val samples = ArrayList<Int>(4)

        val unclippedTracked = trackNodes
            .filter { it.node != null && !it.wasClippedTop && !it.wasClippedBottom && !app.pipeline.isUnveiledInSession(it.card.cardKey) }
            .sortedBy { abs((it.unclippedTop + it.unclippedBottom) / 2 - midScreenY) }

        for (anchor in unclippedTracked) {
            if (samples.size >= 3) break
            val dy = readNodeDy(
                node = anchor.node!!,
                prevUnclippedTop = anchor.unclippedTop,
                prevUnclippedBottom = anchor.unclippedBottom,
                wasClippedTop = false,
                wasClippedBottom = false,
                clipTop = recyclerClipTop,
                clipBottom = recyclerClipBottom,
                hasClip = hasClip,
                maxReasonableDy = maxReasonableDy
            )
            if (dy != null) samples.add(dy)
        }

        for (fb in trackFallbackAnchors) {
            if (samples.size >= 4) break
            val fbClippedTop = hasClip && fb.unclippedTop <= recyclerClipTop + 12
            val fbClippedBot = hasClip && fb.unclippedBottom >= recyclerClipBottom - 12
            if (fbClippedTop && fbClippedBot) continue
            val dy = readNodeDy(
                node = fb.node,
                prevUnclippedTop = fb.unclippedTop,
                prevUnclippedBottom = fb.unclippedBottom,
                wasClippedTop = fbClippedTop,
                wasClippedBottom = fbClippedBot,
                clipTop = recyclerClipTop,
                clipBottom = recyclerClipBottom,
                hasClip = hasClip,
                maxReasonableDy = maxReasonableDy
            )
            if (dy != null) samples.add(dy)
        }

        if (samples.isEmpty()) {
            val clippedTracked = trackNodes
                .filter { it.node != null && (it.wasClippedTop xor it.wasClippedBottom) && !app.pipeline.isUnveiledInSession(it.card.cardKey) }
                .sortedBy { abs((it.unclippedTop + it.unclippedBottom) / 2 - midScreenY) }

            for (anchor in clippedTracked) {
                if (samples.size >= 3) break
                val dy = readNodeDy(
                    node = anchor.node!!,
                    prevUnclippedTop = anchor.unclippedTop,
                    prevUnclippedBottom = anchor.unclippedBottom,
                    wasClippedTop = anchor.wasClippedTop,
                    wasClippedBottom = anchor.wasClippedBottom,
                    clipTop = recyclerClipTop,
                    clipBottom = recyclerClipBottom,
                    hasClip = hasClip,
                    maxReasonableDy = maxReasonableDy
                )
                if (dy != null) samples.add(dy)
            }
        }

        if (samples.isEmpty()) return null
        if (samples.size == 1) return samples[0]
        if (samples.size == 2) {
            return if (abs(samples[0] - samples[1]) <= 24) (samples[0] + samples[1]) / 2 else samples[0]
        }
        samples.sort()
        return samples[samples.size / 2]
    }

    private fun readNodeDy(
        node: AccessibilityNodeInfo,
        prevUnclippedTop: Int,
        prevUnclippedBottom: Int,
        wasClippedTop: Boolean,
        wasClippedBottom: Boolean,
        clipTop: Int,
        clipBottom: Int,
        hasClip: Boolean,
        maxReasonableDy: Int
    ): Int? {
        return try {
            if (!node.refresh()) return null
            node.getBoundsInScreen(trackRect)
            if (trackRect.width() < 60 || trackRect.height() < 36) return null

            val nowClippedTop = hasClip && trackRect.top <= clipTop + 12
            val nowClippedBottom = hasClip && trackRect.bottom >= clipBottom - 12

            val topEdgeExact = !wasClippedTop && !nowClippedTop
            val bottomEdgeExact = !wasClippedBottom && !nowClippedBottom

            val dy = when {
                topEdgeExact && bottomEdgeExact -> {
                    val dTop = trackRect.top - prevUnclippedTop
                    val dBot = trackRect.bottom - prevUnclippedBottom
                    if (abs(dTop - dBot) > 42) return null
                    dTop
                }
                bottomEdgeExact -> trackRect.bottom - prevUnclippedBottom
                topEdgeExact -> trackRect.top - prevUnclippedTop
                else -> return null
            }

            if (abs(dy) > maxReasonableDy) null else dy
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 同帧原子融合（仅运行在 VeilTrackThread）：
     * 1. 更新实时 Chrome 锚点与 RecyclerView 裁剪边界；
     * 2. 先按多锚点中位数把所有已有卡片推到 t_now；
     * 3. 滚动中保持已锁定卡片严格刚体锁定（杜绝逐卡微颤），并保留半截已滑出标题的卡片直至彻底离开视口（杜绝闪烁漏盖！）；
     * 4. 统一推送至全屏 Display 坐标系遮罩画布。
     */
    private fun applyMergeOnTrackThread(req: MergeDiscoveredRequest) {
        val settings = currentSettings
        if (!isGuarded(currentPackage) || settings.isCurrentlyPaused()) return
        val overlayMgr = app.overlayManager ?: return

        val (screenW, screenH) = screenSizePx()
        if (req.updateInsets) {
            headerInsetFromFcTop = req.headerInsetFromFcTop
            footerInsetFromFcBottom = req.footerInsetFromFcBottom
            headerAnchorNode = req.headerAnchorNode
            headerAnchorOffsetPx = req.headerAnchorOffsetPx
            footerAnchorNode = req.footerAnchorNode
            footerAnchorOffsetPx = req.footerAnchorOffsetPx
            subHeaderGuardNode = req.subHeaderGuardNode
            subHeaderGuardOffsetPx = req.subHeaderGuardOffsetPx
        }
        if (!refreshLiveViewportClipOnTrackThread(screenW, screenH)) {
            if (req.clipBottomHint > req.clipTopHint) {
                feedClipTop = req.clipTopHint
                feedClipBottom = req.clipBottomHint
            }
        }
        val clipTop = feedClipTop
        val clipBottom = feedClipBottom
        val rClipTop = if (liveRecyclerClipBottom > liveRecyclerClipTop + 80) liveRecyclerClipTop else clipTop
        val rClipBottom = if (liveRecyclerClipBottom > liveRecyclerClipTop + 80) liveRecyclerClipBottom else clipBottom

        if (trackNodes.isNotEmpty()) {
            advanceTrackedByLiveAnchorOnTrackThread(pushStep = true)
        }

        val now = SystemClock.uptimeMillis()
        val stillScrolling = now < positionSyncUntilMs - 90L
        val existingByKey = trackNodes.associateBy { it.card.cardKey }

        val nextTracked = ArrayList<TrackedVeilNode>(req.blockedCandidates.size + 4)
        val seenKeys = HashSet<String>(req.blockedCandidates.size * 2 + 4)
        val liveEntries = ArrayList<Pair<CardSnapshot, CardVerdict>>(req.blockedCandidates.size + 4)
        val titleMap = HashMap<String, String>(req.blockedCandidates.size * 2 + 4)
        val rect = Rect()

        for (cand in req.blockedCandidates) {
            val key = cand.snapshot.cardKey
            if (app.pipeline.isUnveiledInSession(key)) continue
            if (!seenKeys.add(key)) continue

            val existing = existingByKey[key]
            val keepRigidDuringScroll = existing != null &&
                stillScrolling &&
                ((!existing.wasClippedTop && !existing.wasClippedBottom) || overlayMgr.hasKnownCanonicalHeight(key))

            val resolvedNode: TrackedVeilNode = if (keepRigidDuringScroll) {
                existing!!.copy(
                    verdict = cand.verdict,
                    node = cand.node ?: existing.node,
                    missedMergeCount = 0
                )
            } else {
                var rawL = cand.snapshot.boundsLeft
                var rawT = cand.snapshot.boundsTop
                var rawR = cand.snapshot.boundsRight
                var rawB = cand.snapshot.boundsBottom
                val node = cand.node
                if (node != null) {
                    try {
                        if (node.refresh()) {
                            node.getBoundsInScreen(rect)
                            if (rect.width() >= 60 && rect.height() >= 40) {
                                rawL = rect.left.coerceAtLeast(0)
                                rawT = rect.top
                                rawR = rect.right.coerceAtMost(screenW)
                                rawB = rect.bottom
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
                val unclipped = overlayMgr.reconstructUnclippedBounds(
                    left = rawL,
                    top = rawT,
                    right = rawR,
                    bottom = rawB,
                    cardKey = key,
                    isTwoCol = cand.isTwoCol,
                    clipTop = clipTop,
                    clipBottom = clipBottom,
                    recyclerClipTop = rClipTop,
                    recyclerClipBottom = rClipBottom
                )
                val finalCard = cand.snapshot.copy(
                    boundsLeft = unclipped.left.toInt().coerceAtLeast(0),
                    boundsTop = unclipped.top.toInt(),
                    boundsRight = unclipped.right.toInt().coerceAtMost(screenW),
                    boundsBottom = unclipped.bottom.toInt()
                )
                TrackedVeilNode(
                    card = finalCard,
                    verdict = cand.verdict,
                    node = node ?: existing?.node,
                    unclippedTop = finalCard.boundsTop,
                    unclippedBottom = finalCard.boundsBottom,
                    isTwoCol = cand.isTwoCol,
                    wasClippedTop = unclipped.clippedTop,
                    wasClippedBottom = unclipped.clippedBottom,
                    missedMergeCount = 0
                )
            }

            if (clipBottom > clipTop && (resolvedNode.unclippedBottom <= clipTop || resolvedNode.unclippedTop >= clipBottom)) {
                continue
            }
            nextTracked.add(resolvedNode)
            liveEntries.add(resolvedNode.card to resolvedNode.verdict)
            titleMap[key] = normalizeTitle(resolvedNode.card.title)
        }

        // CRITICAL ANTI-FLICKER FIX: Never abruptly drop a tracked blocked card whose title scrolled off
        // the top/bottom edge while part of its thumbnail is STILL visible inside [clipTop, clipBottom]!
        for (prev in trackNodes) {
            val key = prev.card.cardKey
            if (key in seenKeys || app.pipeline.isUnveiledInSession(key)) continue
            if (clipBottom > clipTop && (prev.unclippedBottom <= clipTop + 6 || prev.unclippedTop >= clipBottom - 6)) {
                continue
            }
            var verifiedCarried: TrackedVeilNode? = null
            var nodeDetached = false
            val pNode = prev.node
            if (pNode != null) {
                try {
                    if (pNode.refresh()) {
                        pNode.getBoundsInScreen(rect)
                        val sameCol = rect.width() >= 60 && abs(rect.left - prev.card.boundsLeft) < 48
                        val visibleInside = rect.height() >= 20 && rect.bottom > clipTop + 6 && rect.top < clipBottom - 6
                        val edgeNear = abs(rect.bottom - prev.unclippedBottom) < 120 || abs(rect.top - prev.unclippedTop) < 120
                        if (sameCol && visibleInside && edgeNear) {
                            val unclipped = overlayMgr.reconstructUnclippedBounds(
                                left = rect.left.coerceAtLeast(0),
                                top = rect.top,
                                right = rect.right.coerceAtMost(screenW),
                                bottom = rect.bottom,
                                cardKey = key,
                                isTwoCol = prev.isTwoCol,
                                clipTop = clipTop,
                                clipBottom = clipBottom,
                                recyclerClipTop = rClipTop,
                                recyclerClipBottom = rClipBottom
                            )
                            val updatedCard = prev.card.copy(
                                boundsLeft = unclipped.left.toInt().coerceAtLeast(0),
                                boundsTop = unclipped.top.toInt(),
                                boundsRight = unclipped.right.toInt().coerceAtMost(screenW),
                                boundsBottom = unclipped.bottom.toInt()
                            )
                            verifiedCarried = prev.copy(
                                card = updatedCard,
                                unclippedTop = updatedCard.boundsTop,
                                unclippedBottom = updatedCard.boundsBottom,
                                wasClippedTop = unclipped.clippedTop,
                                wasClippedBottom = unclipped.clippedBottom,
                                missedMergeCount = 0
                            )
                        }
                    } else {
                        nodeDetached = true
                    }
                } catch (_: Throwable) {
                    nodeDetached = true
                }
            }
            val carried = verifiedCarried ?: if (!nodeDetached && (stillScrolling || prev.wasClippedTop || prev.wasClippedBottom) && prev.missedMergeCount < 3) {
                prev.copy(missedMergeCount = prev.missedMergeCount + 1)
            } else null

            if (carried != null && (clipBottom <= clipTop || (carried.unclippedBottom > clipTop + 6 && carried.unclippedTop < clipBottom - 6))) {
                seenKeys.add(key)
                nextTracked.add(carried)
                liveEntries.add(carried.card to carried.verdict)
                titleMap[key] = normalizeTitle(carried.card.title)
            }
        }

        if (req.fallbackAnchorNodes.isNotEmpty()) {
            val freshFallbacks = ArrayList<FallbackAnchorNode>(req.fallbackAnchorNodes.size)
            for (fbNode in req.fallbackAnchorNodes) {
                try {
                    if (fbNode.refresh()) {
                        fbNode.getBoundsInScreen(rect)
                        if (rect.width() >= 60 && rect.height() >= 70 &&
                            (rClipBottom <= rClipTop || (rect.top > rClipTop + 12 && rect.bottom < rClipBottom - 12))
                        ) {
                            freshFallbacks.add(FallbackAnchorNode(fbNode, rect.top, rect.bottom))
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            if (freshFallbacks.isNotEmpty()) {
                trackFallbackAnchors = freshFallbacks
            }
        }

        trackNodes = nextTracked
        trackedVeilsSnapshot = nextTracked.map { it.card }
        blockedCardTitlesOnScreen = titleMap

        overlayMgr.pushVeilFrameFast(
            blockedEntries = liveEntries,
            settings = settings,
            viewportClipTop = clipTop,
            viewportClipBottom = clipBottom,
            isActivelyScrolling = stillScrolling,
            targetWindowId = activeTargetWindowId,
            targetWindowBounds = activeTargetWindowBounds,
            allowIndividualCorrection = true
        )

        ServiceStatusBus.update {
            it.copy(detectedCardsCount = req.totalVisibleCount, activeBlockedCount = liveEntries.size)
        }
        overlayMgr.syncGlobalPill(settings, inTarget = true, blockedCount = liveEntries.size)
    }

    private fun clearTrackStateOnTrackThread() {
        trackNodes.clear()
        trackFallbackAnchors.clear()
        headerAnchorNode = null
        footerAnchorNode = null
        subHeaderGuardNode = null
        liveRecyclerClipTop = 0
        liveRecyclerClipBottom = 0
        trackedVeilsSnapshot = emptyList()
        blockedCardTitlesOnScreen = emptyMap()
    }

    private fun screenSizePx(): Pair<Int, Int> {
        return app.overlayManager?.screenSizePx()
            ?: (resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        app = application as IntentGuardApplication
        app.ensureOverlayManager().attachAccessibilityService(this)

        trackThread = HandlerThread("VeilTrackThread", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
            start()
            trackHandler = Handler(looper)
        }
        discoverThread = HandlerThread("VeilDiscoverThread", Process.THREAD_PRIORITY_DEFAULT).apply {
            start()
            discoverHandler = Handler(looper)
        }

        watchTracker = WatchSessionTracker(
            db = app.database,
            llmBackend = app.llmBackend,
            scope = serviceScope
        )

        ServiceStatusBus.update { it.copy(isConnected = true, lastError = "") }

        serviceScope.launch {
            app.pipeline.preloadMemoryCache()
        }

        startCrossAppFocusDriftLoop()

        serviceScope.launch {
            app.settingsRepository.settingsFlow.collectLatest { settings ->
                currentSettings = settings
                Haptics.enabled = settings.hapticsEnabled
                OverlayForegroundService.sync(
                    this@IntentAccessibilityService,
                    settings.guardEnabled && settings.floatingPillEnabled
                )
                val inTarget = isGuarded(currentPackage)
                app.overlayManager?.syncGlobalPill(
                    settings = settings,
                    inTarget = inTarget,
                    blockedCount = ServiceStatusBus.status.value.activeBlockedCount
                )
                if (inTarget) {
                    if (settings.isCurrentlyPaused()) {
                        stopAllTrackingAndClear()
                    } else {
                        scheduleFullDiscovery(delayMs = 50L)
                    }
                } else {
                    stopAllTrackingAndClear()
                }
            }
        }

        serviceScope.launch {
            app.database.calibrationRuleDao().observeAll().collectLatest { rules ->
                currentCalibrations = rules
            }
        }

        serviceScope.launch {
            ServiceStatusBus.rescanRequests.collectLatest {
                if (feedContainerNode != null) {
                    scheduleFastDiscover(delayMs = 15L)
                } else {
                    scheduleFullDiscovery(delayMs = 20L)
                }
            }
        }

        serviceScope.launch {
            ServiceStatusBus.scrollPassthroughRequests.collectLatest { coords ->
                if (coords.size >= 5) {
                    performScrollPassthrough(coords[0], coords[1], coords[2], coords[3], coords[4].toLong())
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            handleAccessibilityEvent(event)
        } catch (t: Throwable) {
            ServiceStatusBus.update { it.copy(lastError = "无障碍异常兜底: ${t.message}") }
        }
    }

    private fun handleAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) {
            // CRITICAL: Our own overlay windows (CardTouchGuardView, FloatingPillView, popover) belong to
            // `packageName` and emit TYPE_WINDOW_STATE_CHANGED with className=FrameLayout/View/LinearLayout!
            // ONLY flush & clear veils when the user actually opens our MainActivity — NEVER on overlay windows!
            val cls = event.className?.toString().orEmpty()
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                cls.contains("MainActivity") &&
                isGuarded(currentPackage)
            ) {
                watchTracker.onLeftPlayer(currentSettings)
                currentPackage = pkg
                activeScene = BilibiliScene.OTHER
                activePlayingTitleNorm = null
                stopAllTrackingAndClear()
                ServiceStatusBus.update {
                    it.copy(activePackage = pkg, scene = BilibiliScene.OTHER, detectedCardsCount = 0, activeBlockedCount = 0)
                }
                app.overlayManager?.syncGlobalPill(
                    settings = currentSettings,
                    inTarget = false,
                    blockedCount = 0
                )
            }
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (isGuarded(currentPackage) && !currentSettings.isCurrentlyPaused()) {
                    // Clicking "评论" / "条回复" on a video/question detail page switches into comments -> immediately re-verify scene & clear veils!
                    if (activeScene == BilibiliScene.VIDEO_PLAYER && isClickIntoComments(event)) {
                        clearVeilsKeepWatchTracker()
                        lastFullSceneCheckMs = 0L
                        scheduleFullDiscovery(delayMs = 40L)
                        return
                    }
                    recordPotentialBlockedCardClick(event)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val isSystemTransient = pkg.isBlank() ||
                    pkg == "android" ||
                    pkg == "com.android.systemui" ||
                    pkg.contains("inputmethod", ignoreCase = true)

                if (!isSystemTransient && pkg != currentPackage) {
                    val wasGuarded = isGuarded(currentPackage)
                    val nowGuarded = isGuarded(pkg)
                    currentPackage = pkg
                    ServiceStatusBus.update { it.copy(activePackage = pkg) }

                    if (!nowGuarded) {
                        if (wasGuarded) watchTracker.onLeftPlayer(currentSettings)
                        activeScene = BilibiliScene.OTHER
                        activePlayingTitleNorm = null
                        stopAllTrackingAndClear()
                        ServiceStatusBus.update {
                            it.copy(scene = BilibiliScene.OTHER, detectedCardsCount = 0, activeBlockedCount = 0)
                        }
                    } else if (wasGuarded) {
                        // Switched directly between two guarded apps (e.g. Bilibili <-> Zhihu)
                        watchTracker.onLeftPlayer(currentSettings)
                        activeScene = BilibiliScene.OTHER
                        activePlayingTitleNorm = null
                        stopAllTrackingAndClear()
                    }
                    app.overlayManager?.syncGlobalPill(
                        settings = currentSettings,
                        inTarget = nowGuarded,
                        blockedCount = if (nowGuarded) ServiceStatusBus.status.value.activeBlockedCount else 0
                    )
                }

                val cls = event.className?.toString().orEmpty()
                val activeParser = activeParserFor(currentPackage)
                if (cls.contains('.')) {
                    val activityChanged = cls != currentActivityClass
                    currentActivityClass = cls
                    if (activityChanged) {
                        // Zero-delay instant clear on page transition (eliminates frozen feed veils hovering over video launch zoom!)
                        clearVeilsKeepWatchTracker()
                        app.overlayManager?.resetSceneHeightMemory()
                    }
                    if (activeParser != null &&
                        !currentSettings.isCurrentlyPaused() &&
                        activeParser.isDetailActivityClass(cls)
                    ) {
                        // Only bounce on genuine Feed -> Detail activity switch right after tapping a verified blocked card!
                        if (lastBlockedClickFromScene == BilibiliScene.FEED && cls != lastBlockedClickFromActivity) {
                            if (maybeBounceBlockedVideoEntry(playingTitle = null, enteredDetailActivity = true)) return
                        }
                    }
                }
                if (activeParser != null) {
                    scheduleFullDiscovery(delayMs = 28L)
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (!isGuarded(currentPackage) && isGuarded(pkg)) {
                    currentPackage = pkg
                    ServiceStatusBus.update { it.copy(activePackage = pkg) }
                }
                if (isGuarded(currentPackage) && !currentSettings.isCurrentlyPaused()) {
                    val now = SystemClock.uptimeMillis()
                    lastViewScrolledAtMs = now
                    // Stage 1: Dedicated URGENT VeilTrackThread (~7ms multi-anchor rigid-body tracking)
                    kickPositionSyncLoop(durationMs = 520L)
                    // Stage 2: Separate VeilDiscoverThread shallow scan every 90ms mid-scroll (prefetch + instant cached masks!)
                    if (now - lastInScrollDiscoverAtMs >= 90L) {
                        lastInScrollDiscoverAtMs = now
                        discoverHandler?.removeCallbacks(inScrollDiscoverRunnable)
                        discoverHandler?.post(inScrollDiscoverRunnable)
                    }
                    scheduleFastDiscover(delayMs = 35L)
                    scheduleSettleReconcile(delayMs = 180L)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val now = SystemClock.uptimeMillis()
                val isOtherUserApp = pkg.isNotBlank() &&
                    !isGuarded(pkg) &&
                    pkg != "android" &&
                    pkg != "com.android.systemui" &&
                    !pkg.contains("inputmethod", ignoreCase = true)

                // Zero Binder IPC on Main Thread! Offload window/player verification to VeilDiscoverThread
                if (isOtherUserApp) {
                    if (now - lastOtherAppCheckAtMs >= 100L) {
                        lastOtherAppCheckAtMs = now
                        discoverHandler?.post {
                            if (findBestTargetWindow() == null) {
                                currentPackage = pkg
                                activeScene = BilibiliScene.OTHER
                                activePlayingTitleNorm = null
                                stopAllTrackingAndClear()
                            }
                        }
                    }
                    return
                }

                // If system UI changed (e.g. Notification Shade pulled down or Volume/Power sheet), verify target window!
                if (pkg == "com.android.systemui" && isGuarded(currentPackage)) {
                    if (now - lastOtherAppCheckAtMs >= 90L) {
                        lastOtherAppCheckAtMs = now
                        discoverHandler?.post {
                            if (findBestTargetWindow() == null) {
                                clearVeilsKeepWatchTracker()
                            }
                        }
                    }
                    return
                }

                if (isGuarded(currentPackage)) {
                    // Do NOT call quickHasDetailMarker on FEED! Auto-playing feed cards contain video_player / danmaku_view
                    // and previously caused false GLOBAL_ACTION_BACK kicks while scrolling home feed or related videos!

                    // Probe for non-RecyclerView motion (e.g. AppBarLayout search-bar collapse/expand or sheet drag!)
                    if (!positionSyncRunning && trackedVeilsSnapshot.isNotEmpty() && now - lastMotionProbeAtMs >= 22L) {
                        lastMotionProbeAtMs = now
                        trackHandler?.removeCallbacks(motionProbeRunnable)
                        trackHandler?.post(motionProbeRunnable)
                    }

                    val inScroll = now < positionSyncUntilMs - 90L
                    if (!inScroll) {
                        if (feedContainerNode != null && now - lastFullSceneCheckMs < 1800L) {
                            scheduleFastDiscover(delayMs = 45L)
                        } else {
                            scheduleFullDiscovery(delayMs = 75L)
                        }
                    }
                } else if (isGuarded(pkg)) {
                    if (now - lastOtherAppCheckAtMs >= 100L) {
                        lastOtherAppCheckAtMs = now
                        discoverHandler?.post {
                            if (findBestTargetWindow() != null) {
                                currentPackage = pkg
                                scheduleFullDiscovery(delayMs = 60L)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun kickPositionSyncLoop(durationMs: Long) {
        positionSyncUntilMs = SystemClock.uptimeMillis() + durationMs
        if (!positionSyncRunning) {
            positionSyncRunning = true
            trackHandler?.removeCallbacks(positionRefreshRunnable)
            trackHandler?.post(positionRefreshRunnable)
        }
    }

    /**
     * 截止期封顶节流（Deadline-Capped Throttle）：
     * 绝不被高频 TYPE_WINDOW_CONTENT_CHANGED（自动播放/弹幕动画）反复取消推迟导致数秒「罢工」；
     * 若新请求要求更早执行（如 LLM 返回结果时 delayMs=0），则立即提前触发！
     */
    private fun scheduleFastDiscover(delayMs: Long) {
        val now = SystemClock.uptimeMillis()
        val safeDelay = delayMs.coerceAtLeast(0L)
        val targetAt = now + safeDelay
        val pending = fastDiscoverScheduledAtMs
        if (pending > now && pending <= targetAt) {
            return
        }
        fastDiscoverScheduledAtMs = targetAt
        discoverHandler?.removeCallbacks(fastDiscoverRunnable)
        discoverHandler?.postDelayed(fastDiscoverRunnable, safeDelay)
    }

    private fun scheduleSettleReconcile(delayMs: Long) {
        trackHandler?.removeCallbacks(settleReconcileRunnable)
        trackHandler?.postDelayed(settleReconcileRunnable, delayMs)
    }

    private fun clearVeilsKeepWatchTracker() {
        positionSyncUntilMs = 0L
        positionSyncRunning = false
        fastDiscoverScheduledAtMs = 0L
        trackHandler?.removeCallbacks(positionRefreshRunnable)
        trackHandler?.removeCallbacks(settleReconcileRunnable)
        trackHandler?.removeCallbacks(motionProbeRunnable)
        trackHandler?.post { clearTrackStateOnTrackThread() }
        discoverHandler?.removeCallbacks(fastDiscoverRunnable)
        discoverHandler?.removeCallbacks(inScrollDiscoverRunnable)
        latestVisibleCards = emptyList()
        feedContainerNode = null
        app.overlayManager?.hideVeilsImmediate()
    }

    private fun stopAllTrackingAndClear() {
        discoveryJob?.cancel()
        fullDiscoveryScheduledAtMs = 0L
        fullDiscoveryNeedsRerun = false
        clearVeilsKeepWatchTracker()
    }

    override fun onInterrupt() {
        stopAllTrackingAndClear()
    }

    override fun onDestroy() {
        watchTracker.onLeftPlayer(currentSettings)
        driftMonitorJob?.cancel()
        focusDriftMonitor.reset()
        app.overlayManager?.hideFocusDriftReminder()
        stopAllTrackingAndClear()
        app.overlayManager?.attachAccessibilityService(null)
        trackHandler?.removeCallbacksAndMessages(null)
        trackThread?.quitSafely()
        trackThread = null
        trackHandler = null
        discoverHandler?.removeCallbacksAndMessages(null)
        discoverThread?.quitSafely()
        discoverThread = null
        discoverHandler = null
        ServiceStatusBus.update { it.copy(isConnected = false) }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun scheduleFullDiscovery(delayMs: Long) {
        if (fullDiscoveryInFlight) {
            fullDiscoveryNeedsRerun = true
            return
        }
        val now = SystemClock.uptimeMillis()
        val safeDelay = delayMs.coerceAtLeast(0L)
        val targetAt = now + safeDelay
        val pending = fullDiscoveryScheduledAtMs
        if (pending > now && pending <= targetAt) {
            return
        }
        fullDiscoveryScheduledAtMs = targetAt
        discoveryJob?.cancel()
        discoveryJob = serviceScope.launch {
            try {
                if (safeDelay > 0L) delay(safeDelay)
            } finally {
                fullDiscoveryScheduledAtMs = 0L
            }
            runFullDiscoveryNow()
        }
    }

    private suspend fun runFullDiscoveryNow() {
        if (fullDiscoveryInFlight) {
            fullDiscoveryNeedsRerun = true
            return
        }
        fullDiscoveryInFlight = true
        try {
            withContext(Dispatchers.Default) {
                runFullDiscoveryInternal()
            }
        } catch (t: Throwable) {
            ServiceStatusBus.update { it.copy(lastError = "扫描异常兜底: ${t.message}") }
        } finally {
            fullDiscoveryInFlight = false
            if (fullDiscoveryNeedsRerun && isGuarded(currentPackage) && !currentSettings.isCurrentlyPaused()) {
                fullDiscoveryNeedsRerun = false
                scheduleFullDiscovery(delayMs = 30L)
            } else {
                fullDiscoveryNeedsRerun = false
            }
        }
    }

    private suspend fun runFullDiscoveryInternal() {
        val targetMatch = findBestTargetWindow()
        if (targetMatch == null) {
            stopAllTrackingAndClear()
            return
        }

        val rootNode = targetMatch.root
        activeTargetWindowId = targetMatch.windowId
        activeTargetWindowBounds = targetMatch.bounds
        val pkg = rootNode.packageName?.toString().orEmpty()
        currentPackage = pkg

        val parser = activeParserFor(pkg)
        if (parser == null) {
            stopAllTrackingAndClear()
            return
        }

        val startMs = System.currentTimeMillis()
        val snapshot = wrapNode(rootNode, maxDepth = 26)
        lastFullSceneCheckMs = SystemClock.uptimeMillis()

        if (findBestTargetWindow() == null) {
            stopAllTrackingAndClear()
            return
        }

        val (screenW, screenH) = screenSizePx()
        val density = resources.displayMetrics.density

        val prevScene = activeScene
        val scene = parser.detectScene(
            root = snapshot,
            activityClassName = currentActivityClass,
            screenWidth = screenW,
            screenHeight = screenH
        )
        if (scene != prevScene) {
            app.overlayManager?.resetSceneHeightMemory()
        }
        activeScene = scene

        val extraction: FeedExtractionResult
        if (scene == BilibiliScene.OTHER) {
            watchTracker.onLeftPlayer(currentSettings)
            activePlayingTitleNorm = null
            activePlayingTitleRaw = null
            clearVeilsKeepWatchTracker()
            ServiceStatusBus.update {
                it.copy(activePackage = pkg, scene = scene, detectedCardsCount = 0, activeBlockedCount = 0)
            }
            app.overlayManager?.syncGlobalPill(currentSettings, inTarget = true, blockedCount = 0)
            return
        } else if (scene == BilibiliScene.VIDEO_PLAYER) {
            val playing = parser.extractDetailContent(snapshot, screenW, screenH)
            if (!currentSettings.isCurrentlyPaused() &&
                maybeBounceBlockedVideoEntry(playingTitle = playing?.title, enteredDetailActivity = prevScene == BilibiliScene.FEED)
            ) {
                return
            }
            playing?.let { watchTracker.onVideoVisible(it, currentSettings) }
            activePlayingTitleRaw = playing?.title
            activePlayingTitleNorm = playing?.title?.let { normalizeTitle(it) }

            if (currentSettings.isCurrentlyPaused()) {
                clearVeilsKeepWatchTracker()
                return
            }

            // Guard related/recommended videos or questions underneath the currently opened content!
            extraction = parser.extractDetailRecommendations(
                root = snapshot,
                playingTitle = playing?.title,
                screenWidth = screenW,
                screenHeight = screenH,
                density = density
            )
            if (extraction.items.isEmpty()) {
                // On comments tab or pure long-form reading with no recommendation cards -> clear veils cleanly while keeping watchTracker alive!
                clearVeilsKeepWatchTracker()
                ServiceStatusBus.update {
                    it.copy(activePackage = pkg, scene = scene, detectedCardsCount = 0, activeBlockedCount = 0)
                }
                app.overlayManager?.syncGlobalPill(currentSettings, inTarget = true, blockedCount = 0)
                return
            }
        } else {
            watchTracker.onLeftPlayer(currentSettings)
            activePlayingTitleNorm = null
            activePlayingTitleRaw = null
            extraction = parser.extractFeedWithNodes(
                root = snapshot,
                screenWidth = screenW,
                screenHeight = screenH,
                density = density
            )
        }

        val cards = extraction.items.map { it.snapshot }
        val rawNodeByKey = extraction.items.associate { it.snapshot.cardKey to (it.rawNodeRef as? AccessibilityNodeInfo) }
        latestVisibleCards = cards
        feedContainerNode = extraction.feedContainerRef as? AccessibilityNodeInfo

        val fcBounds = extraction.feedContainerBounds
        val maxHeaderInset = if (scene == BilibiliScene.VIDEO_PLAYER) (screenH * 0.45f).toInt() else (52f * density).toInt()
        val computedHeaderInset = if (fcBounds != null) {
            (extraction.viewportClipTop - fcBounds.top).coerceIn(0, maxHeaderInset)
        } else 0
        val computedFooterInset = if (fcBounds != null) {
            (fcBounds.bottom - extraction.viewportClipBottom).coerceIn(0, (120f * density).toInt())
        } else 0

        val diag = BilibiliNodeParser.buildDiagnosticSummary(snapshot, pkg, currentActivityClass, cards)
        val rawTexts = if (currentSettings.debugModeEnabled) {
            BilibiliNodeParser.collectRawVisibleTexts(snapshot, limit = 80)
        } else {
            emptyList()
        }

        if (currentSettings.isCurrentlyPaused()) {
            clearVeilsKeepWatchTracker()
            return
        }

        if (cards.isEmpty()) {
            val inScroll = SystemClock.uptimeMillis() < positionSyncUntilMs
            if (!inScroll) {
                app.overlayManager?.clearAllVeils()
            }
            DebugTraceStore.recordScan(
                ScreenScanTrace(
                    packageName = pkg,
                    activityClass = currentActivityClass,
                    sceneLabel = "${parser.app.shortLabel} · ${scene.label}",
                    rawTexts = rawTexts,
                    extractedCards = emptyList(),
                    blockedCount = 0,
                    scanLatencyMs = System.currentTimeMillis() - startMs
                )
            )
            return
        }

        val (immediateVerdicts, needLlm) = app.pipeline.evaluateImmediate(
            cards = cards,
            settings = currentSettings,
            calibrations = currentCalibrations,
            recordEvents = true
        )

        if (findBestTargetWindow() == null) {
            stopAllTrackingAndClear()
            return
        }

        val blockedCandidates = ArrayList<DiscoveredBlockedCandidate>(cards.size)
        val fallbackPool = ArrayList<Pair<Int, AccessibilityNodeInfo>>(6)
        val midY = (extraction.viewportClipTop + extraction.viewportClipBottom) / 2
        val rTop = fcBounds?.top ?: extraction.viewportClipTop
        val rBot = fcBounds?.bottom ?: extraction.viewportClipBottom

        for (card in cards) {
            val rawNode = rawNodeByKey[card.cardKey]
            val isTwoCol = card.width < screenW * 0.60f
            val v = immediateVerdicts[card.cardKey]
            if (v != null && v.shouldBlock && !app.pipeline.isUnveiledInSession(card.cardKey)) {
                blockedCandidates.add(
                    DiscoveredBlockedCandidate(
                        snapshot = card,
                        verdict = v,
                        node = rawNode,
                        isTwoCol = isTwoCol
                    )
                )
            } else if (rawNode != null) {
                val unclipped = card.boundsTop > rTop + 14 && card.boundsBottom < rBot - 14
                if (unclipped) {
                    fallbackPool.add(abs((card.boundsTop + card.boundsBottom) / 2 - midY) to rawNode)
                }
            }
        }
        val bestFallbacks = fallbackPool
            .sortedBy { it.first }
            .take(3)
            .map { it.second }

        val scanLatency = System.currentTimeMillis() - startMs
        DebugTraceStore.recordScan(
            ScreenScanTrace(
                packageName = pkg,
                activityClass = currentActivityClass,
                sceneLabel = "${parser.app.shortLabel} · ${scene.label}",
                rawTexts = rawTexts,
                extractedCards = cards.map { "${it.title} ${if (it.author.isNotBlank()) "· ${it.author}" else ""} [${it.boundsLeft},${it.boundsTop},${it.boundsRight},${it.boundsBottom}]" },
                blockedCount = blockedCandidates.size,
                scanLatencyMs = scanLatency
            )
        )

        ServiceStatusBus.update {
            it.copy(
                activePackage = pkg,
                scene = scene,
                detectedCardsCount = cards.size,
                activeBlockedCount = blockedCandidates.size,
                lastScanLatencyMs = scanLatency,
                lastDiagnostic = diag
            )
        }

        val mergeReq = MergeDiscoveredRequest(
            blockedCandidates = blockedCandidates,
            fallbackAnchorNodes = bestFallbacks,
            totalVisibleCount = cards.size,
            clipTopHint = extraction.viewportClipTop,
            clipBottomHint = extraction.viewportClipBottom,
            updateInsets = true,
            headerInsetFromFcTop = computedHeaderInset,
            footerInsetFromFcBottom = computedFooterInset,
            headerAnchorNode = extraction.headerAnchorRef as? AccessibilityNodeInfo,
            headerAnchorOffsetPx = extraction.headerAnchorOffsetPx,
            footerAnchorNode = extraction.footerAnchorRef as? AccessibilityNodeInfo,
            footerAnchorOffsetPx = extraction.footerAnchorOffsetPx,
            subHeaderGuardNode = extraction.subHeaderGuardRef as? AccessibilityNodeInfo,
            subHeaderGuardOffsetPx = extraction.subHeaderGuardOffsetPx,
            isSettledReconcile = SystemClock.uptimeMillis() >= positionSyncUntilMs,
            isDetailScene = scene == BilibiliScene.VIDEO_PLAYER
        )
        trackHandler?.post { applyMergeOnTrackThread(mergeReq) }

        if (needLlm.isNotEmpty()) {
            evaluateLlmBatchParallel(needLlm.toList())
        }
    }

    private fun evaluateUncachedParallel(uncached: List<CardSnapshot>) {
        val settingsSnap = currentSettings
        val calSnap = currentCalibrations
        serviceScope.launch {
            val (immediate, needLlm) = app.pipeline.evaluateImmediate(
                cards = uncached,
                settings = settingsSnap,
                calibrations = calSnap,
                recordEvents = true
            )
            if (immediate.values.any { it.shouldBlock } && isGuarded(currentPackage)) {
                scheduleFastDiscover(delayMs = 0L)
            }
            if (needLlm.isNotEmpty()) {
                evaluateLlmBatchParallel(needLlm)
            }
        }
    }

    private fun evaluateLlmBatchParallel(cards: List<CardSnapshot>) {
        val settingsSnap = currentSettings
        val calSnap = currentCalibrations
        serviceScope.launch {
            val llmVerdicts = app.pipeline.evaluateWithLlmBatches(
                cards = cards,
                settings = settingsSnap,
                calibrations = calSnap,
                recordEvents = true
            )
            if (llmVerdicts.isNotEmpty() && isGuarded(currentPackage)) {
                scheduleFastDiscover(delayMs = 0L)
            }
        }
    }

    /**
     * 浅层极速扫描内层 RecyclerView（运行在独立 VeilDiscoverThread）：
     * - B 站首页：完整双列卡 + 顶部/底部半截入屏卡片 + 全宽精选卡；
     * - B 站播放页相关推荐（同时支持单列横排与新版竖屏双列网格！）& 知乎信息流/详情推荐；
     * - 边缘预热（prefetchOnly）：对刚露边/即将入屏的 RecyclerView 预绑定子项提前触发 LLM 精判，
     *   大幅削减新卡片滑入视口后的遮挡等待延迟！
     */
    private fun extractCardsShallowFromRecycler(
        recycler: AccessibilityNodeInfo,
        parser: ContentPlatformParser,
        isDetailScene: Boolean,
        excludeNormTitle: String?,
        screenWidth: Int,
        screenHeight: Int,
        clipTop: Int,
        clipBottom: Int,
        recyclerClipTop: Int,
        recyclerClipBottom: Int,
        density: Float
    ): FastDiscoverBatch? {
        val twoCol = ArrayList<FastCardResult>(12)
        val singleCol = ArrayList<FastCardResult>(8)
        val prefetchOnly = ArrayList<CardSnapshot>(6)
        val rect = Rect()
        val prefetchMargin = (screenHeight * 0.32f).toInt()
        var commentSignalCount = 0

        fun inspectCandidate(node: AccessibilityNodeInfo, depth: Int): Boolean {
            val rawId = node.viewIdResourceName?.lowercase().orEmpty()
            val entryId = rawId.substringAfter(":id/", rawId)
            if (isDetailScene && (entryId.contains("comment") || entryId.contains("reply") || entryId.contains("floor"))) {
                commentSignalCount++
                return false
            }
            if (entryId.contains("danmaku") || entryId.contains("barrage") ||
                entryId.contains("video_surface") || entryId.contains("media_player") ||
                (isDetailScene && (
                    entryId.contains("action_bar") || entryId.contains("owner") ||
                        entryId.contains("up_info") || entryId.contains("tag") ||
                        entryId.contains("desc_tv") || entryId.contains("detail_desc") ||
                        entryId.contains("intro") || entryId.contains("goods") || entryId.contains("shop")
                    ))
            ) {
                return false
            }
            try {
                node.getBoundsInScreen(rect)
            } catch (_: Throwable) {
                return false
            }
            if (rect.bottom <= clipTop - prefetchMargin || rect.top >= clipBottom + prefetchMargin) return false
            val w = rect.width()
            val h = rect.height()
            if (w < 80 || h < 20) return false

            val insideVisualViewport = rect.bottom > clipTop && rect.top < clipBottom
            val (baseTwo, isSpan) = parser.isFastCardGeometry(w, h, screenWidth, screenHeight, isDetailScene)
            val isTwo = baseTwo || (
                parser.app == SupportedApp.BILIBILI &&
                    depth <= 2 &&
                    BilibiliNodeParser.isClippedTwoColCardGeometry(
                        w, h, rect.top, rect.bottom, recyclerClipTop, recyclerClipBottom, screenWidth, screenHeight, density
                    )
                )

            // Recurse into full-width row wrappers when they hold two-column cards
            if (!isTwo && w > screenWidth * 0.72f && depth < 3) {
                var childMatched = false
                val count = node.childCount.coerceAtMost(10)
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    if (inspectCandidate(child, depth + 1)) {
                        childMatched = true
                    }
                }
                if (childMatched) return true
            }

            // Barely entering / offscreen pre-bound card -> prefetch LLM verdict ONLY (do not render yet!)
            val looksLikePreEntryCard = !insideVisualViewport || h < 52
            if (!isTwo && !isSpan) {
                val preTwoW = parser.app == SupportedApp.BILIBILI && w.toFloat() / screenWidth.toFloat() in 0.36f..0.55f
                if (looksLikePreEntryCard && preTwoW && prefetchOnly.size < 6) {
                    val parsedRes = readCardTextFast(node, parser, isDetailScene, screenWidth)
                    if (!parsedRes.isComment) {
                        val parsed = parsedRes.card
                        if (parsed != null) {
                            val key = parser.buildCardKey(parsed.title, parsed.author)
                            prefetchOnly.add(
                                CardSnapshot(
                                    cardKey = key,
                                    title = parsed.title,
                                    author = parsed.author,
                                    metaText = parsed.metaText,
                                    boundsLeft = rect.left.coerceAtLeast(0),
                                    boundsTop = rect.top,
                                    boundsRight = rect.right.coerceAtMost(screenWidth),
                                    boundsBottom = rect.bottom
                                )
                            )
                        }
                    }
                }
                return false
            }

            val parsedRes = readCardTextFast(node, parser, isDetailScene, screenWidth)
            if (parsedRes.isComment) {
                commentSignalCount++
                return false
            }
            val parsed = parsedRes.card ?: return false
            if (excludeNormTitle != null && excludeNormTitle.length >= 4) {
                val normCard = normalizeTitle(parsed.title)
                if (normCard == excludeNormTitle ||
                    (normCard.length >= 8 && excludeNormTitle.contains(normCard.take(12))) ||
                    (excludeNormTitle.length >= 8 && normCard.contains(excludeNormTitle.take(12)))
                ) {
                    return false
                }
            }

            val key = parser.buildCardKey(parsed.title, parsed.author)
            val snap = CardSnapshot(
                cardKey = key,
                title = parsed.title,
                author = parsed.author,
                metaText = parsed.metaText,
                boundsLeft = rect.left.coerceAtLeast(0),
                boundsTop = rect.top,
                boundsRight = rect.right.coerceAtMost(screenWidth),
                boundsBottom = rect.bottom
            )
            if (!insideVisualViewport) {
                if (prefetchOnly.size < 6) prefetchOnly.add(snap)
                return false
            }
            val item = FastCardResult(snap, node, isTwoCol = isTwo)
            if (isTwo) twoCol.add(item) else singleCol.add(item)
            return true
        }

        val childCount = try {
            recycler.childCount.coerceAtMost(22)
        } catch (_: Throwable) {
            0
        }
        for (i in 0 until childCount) {
            val child = try {
                recycler.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            inspectCandidate(child, 0)
        }

        if (isDetailScene && commentSignalCount >= 2) {
            return null
        }

        val combined = if (twoCol.isNotEmpty()) {
            val nonOverlappingSpan = singleCol.filter { sc ->
                twoCol.none { tc -> rectsOverlap(sc.snapshot, tc.snapshot, 0.25) }
            }
            twoCol + nonOverlappingSpan
        } else {
            singleCol.filter { sc ->
                if (isDetailScene || parser.app == SupportedApp.ZHIHU) {
                    true
                } else {
                    val hRatio = sc.snapshot.height.toFloat() / screenHeight.toFloat()
                    hRatio >= 0.18f || sc.snapshot.metaText.isNotBlank()
                }
            }
        }

        val dedup = ArrayList<FastCardResult>(combined.size)
        val seenKeys = HashSet<String>(combined.size * 2)
        for (c in combined) {
            if (seenKeys.add(c.snapshot.cardKey) && dedup.none { rectsOverlap(it.snapshot, c.snapshot, 0.35) }) {
                dedup.add(c)
            }
        }
        val cleanPrefetch = prefetchOnly.filter { it.cardKey !in seenKeys }
        return FastDiscoverBatch(visible = dedup, prefetchOnly = cleanPrefetch)
    }

    private data class FastReadOutcome(
        val card: BilibiliNodeParser.ParsedCardText?,
        val isComment: Boolean = false
    )

    private fun readCardTextFast(
        node: AccessibilityNodeInfo,
        parser: ContentPlatformParser,
        isDetailScene: Boolean,
        screenWidth: Int
    ): FastReadOutcome {
        val tokens = ArrayList<String>(16)
        var preferredTitle: String? = null
        var hasLandscapeCoverImg = false
        val imgRect = Rect()

        fun collect(n: AccessibilityNodeInfo, depth: Int) {
            if (tokens.size >= 16 || depth > 10) return
            val cls = n.className?.toString().orEmpty()
            if (cls.endsWith("ProgressBar")) return
            val rawId = n.viewIdResourceName?.lowercase().orEmpty()
            val entryId = rawId.substringAfter(":id/", rawId)
            if (entryId.contains("danmaku") || entryId.contains("barrage")) return

            if (cls.contains("Image", ignoreCase = true) || cls.contains("Drawee", ignoreCase = true)) {
                if (isDetailScene && !hasLandscapeCoverImg) {
                    try {
                        n.getBoundsInScreen(imgRect)
                        // Strict 16:10 landscape video cover check (rejects 1:1 comment avatars!)
                        if (imgRect.width() >= (screenWidth * 0.22f).toInt().coerceAtLeast(180) &&
                            imgRect.height() >= 80 &&
                            imgRect.width() >= (imgRect.height() * 1.25f).toInt()
                        ) {
                            hasLandscapeCoverImg = true
                        }
                    } catch (_: Throwable) {
                    }
                }
                val imgDesc = n.contentDescription?.toString()?.trim().orEmpty()
                if (imgDesc.isNotEmpty() && tokens.size < 16) tokens.add(imgDesc)
                return
            }

            val textStr = n.text?.toString()?.trim().orEmpty()
            if (textStr.isNotEmpty()) {
                tokens.add(textStr)
                val idIsBadTitle = entryId.contains("ad_") || entryId.contains("up_") ||
                    entryId.contains("owner") || entryId.contains("badge") ||
                    entryId.contains("goods") || entryId.contains("shop") || entryId.contains("desc_tv")
                if (preferredTitle == null &&
                    !idIsBadTitle &&
                    (entryId.contains("title") || entryId.contains("desc") || entryId.contains("question") || entryId.contains("headline")) &&
                    !BilibiliNodeParser.isNoiseOrMetaForTitle(textStr)
                ) {
                    preferredTitle = BilibiliNodeParser.sanitizeContentTitle(textStr)
                }
            }
            val descStr = n.contentDescription?.toString()?.trim().orEmpty()
            if (descStr.isNotEmpty() && descStr != textStr) {
                tokens.add(descStr)
            }
            val cnt = n.childCount.coerceAtMost(10)
            for (i in 0 until cnt) {
                if (tokens.size >= 16) return
                val c = n.getChild(i) ?: continue
                collect(c, depth + 1)
            }
        }
        try {
            collect(node, 0)
        } catch (_: Throwable) {
        }

        if (isDetailScene) {
            if (tokens.any { raw ->
                    val t = raw.trim()
                    t == "回复" || t == "热评" || t == "置顶" || t.contains("IP 属地") || BilibiliNodeParser.isCommentSignalText(t)
                }
            ) {
                return FastReadOutcome(card = null, isComment = true)
            }
            val biliActionHits = listOf("点赞", "投币", "收藏", "转发", "不喜欢").count { act -> tokens.any { it.contains(act) } }
            if (biliActionHits >= 2) return FastReadOutcome(null)
            if (tokens.any { raw ->
                    val t = raw.trim()
                    t == "写回答" || t == "邀请回答" || t == "关注问题" ||
                        t == "+ 关注" || t == "已关注" || t == "简介" ||
                        t.contains("未经作者授权") || t.contains("禁止转载") ||
                        t.contains("点击进入空间页") || t.contains("视频同款") ||
                        t.contains("立即购买") || ContentUrlHelper.extractBvid(t) != null
                }
            ) {
                return FastReadOutcome(null)
            }
        }

        val parsed = parser.parseFastCardTexts(tokens, preferredTitle = preferredTitle) ?: return FastReadOutcome(null)
        if (isDetailScene && parser.app == SupportedApp.BILIBILI &&
            !BilibiliNodeParser.hasStrictVideoPlaybackMeta(tokens) &&
            !hasLandscapeCoverImg
        ) {
            return FastReadOutcome(null)
        }
        return FastReadOutcome(card = parsed, isComment = false)
    }

    private fun isClickIntoComments(event: AccessibilityEvent): Boolean {
        val texts = mutableListOf<String>()
        event.text?.forEach { if (!it.isNullOrBlank()) texts.add(it.toString().trim()) }
        event.contentDescription?.takeIf { it.isNotBlank() }?.let { texts.add(it.toString().trim()) }
        try {
            event.source?.let { src ->
                val id = src.viewIdResourceName?.lowercase().orEmpty()
                if (id.contains("comment") || id.contains("reply")) return true
                collectShallowTexts(src, texts, depth = 2, limit = 6)
            }
        } catch (_: Throwable) {
        }
        return texts.any { t ->
            t == "评论" || t.startsWith("评论 ") || Regex("^评论\\d+").matches(t) ||
                t.contains("条回复") || t.contains("全部评论") || t.contains("评论区")
        }
    }

    private fun rectsOverlap(a: CardSnapshot, b: CardSnapshot, threshold: Double): Boolean {
        val iw = (minOf(a.boundsRight, b.boundsRight) - maxOf(a.boundsLeft, b.boundsLeft)).coerceAtLeast(0)
        val ih = (minOf(a.boundsBottom, b.boundsBottom) - maxOf(a.boundsTop, b.boundsTop)).coerceAtLeast(0)
        val inter = iw.toLong() * ih.toLong()
        val minArea = minOf(
            a.width.toLong() * a.height.toLong(),
            b.width.toLong() * b.height.toLong()
        ).coerceAtLeast(1L)
        return inter > minArea * threshold
    }

    private fun normalizeTitle(raw: String): String = raw.trim()
        .lowercase()
        .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…]+"), "")

    private fun recordPotentialBlockedCardClick(event: AccessibilityEvent) {
        val (screenW, screenH) = screenSizePx()
        try {
            event.source?.let { src ->
                val r = Rect()
                src.getBoundsInScreen(r)
                // Ignore oversized container/RecyclerView clicks so scrolling or tapping row wrappers NEVER triggers false BACK!
                val isReasonableCardOrChild = r.width() in 24..(screenW * 0.96f).toInt() &&
                    r.height() in 24..(screenH * 0.45f).toInt() &&
                    !(r.width() > screenW * 0.85f && r.height() > screenH * 0.35f)
                if (isReasonableCardOrChild) {
                    val cx = r.centerX()
                    val cy = r.centerY()
                    val hit = trackedVeilsSnapshot.firstOrNull { card ->
                        !app.pipeline.isUnveiledInSession(card.cardKey) &&
                            cx in (card.boundsLeft + 4)..(card.boundsRight - 4) &&
                            cy in (card.boundsTop + 4)..(card.boundsBottom - 4)
                    }
                    if (hit != null) {
                        lastBlockedClickCardKey = hit.cardKey
                        lastBlockedClickTitleNorm = normalizeTitle(hit.title)
                        lastBlockedClickFromScene = activeScene
                        lastBlockedClickFromActivity = currentActivityClass
                        lastBlockedClickFromPlayingNorm = activePlayingTitleNorm
                        lastBlockedClickAtMs = SystemClock.uptimeMillis()
                        return
                    }
                }
            }
        } catch (_: Throwable) {
        }

        val blockedMap = blockedCardTitlesOnScreen
        if (blockedMap.isEmpty()) return

        val texts = mutableListOf<String>()
        event.text?.forEach { if (!it.isNullOrBlank()) texts.add(it.toString()) }
        event.contentDescription?.takeIf { it.isNotBlank() }?.let { texts.add(it.toString()) }
        try {
            event.source?.let { src -> collectShallowTexts(src, texts, depth = 3, limit = 14) }
        } catch (_: Throwable) {
        }
        if (texts.isEmpty()) return

        val joined = normalizeTitle(texts.joinToString(" "))
        if (joined.length < 4) return
        val matchedEntry = blockedMap.entries.firstOrNull { (key, normTitle) ->
            !app.pipeline.isUnveiledInSession(key) &&
                normTitle.length >= 5 &&
                (joined.contains(normTitle.take(14)) || normTitle.contains(joined.take(14)))
        }

        if (matchedEntry != null) {
            lastBlockedClickCardKey = matchedEntry.key
            lastBlockedClickTitleNorm = matchedEntry.value
            lastBlockedClickFromScene = activeScene
            lastBlockedClickFromActivity = currentActivityClass
            lastBlockedClickFromPlayingNorm = activePlayingTitleNorm
            lastBlockedClickAtMs = SystemClock.uptimeMillis()
        }
    }

    /**
     * 严密校验点开屏蔽内容后的强制退出逻辑：
     * - 仅在真正发生了「从主页点开屏蔽卡片进入详情页」或「在详情页点开新的屏蔽相关视频且播放标题确实切换为该屏蔽视频」时才返回；
     * - 绝对杜绝翻推荐流、自动播放卡、或正在观看合规视频翻看下方推荐时误触 GLOBAL_ACTION_BACK 返回主页！
     */
    private fun maybeBounceBlockedVideoEntry(
        playingTitle: String?,
        enteredDetailActivity: Boolean = false
    ): Boolean {
        if (!currentSettings.autoExitBlockedVideo) return false
        val now = SystemClock.uptimeMillis()
        if (now - lastAutoBackAtMs < 1200L) return false

        val clickedKey = lastBlockedClickCardKey
        val clickFresh = clickedKey != null &&
            (now - lastBlockedClickAtMs) < 1400L &&
            !app.pipeline.isUnveiledInSession(clickedKey)

        var matchedKey: String? = null
        val normPlaying = playingTitle?.let { normalizeTitle(it) }?.takeIf { it.length >= 5 }

        if (normPlaying != null) {
            // If we already know the playing video's title, require POSITIVE title match (never bounce an allowed video!)
            val isNewVideo = normPlaying != activePlayingTitleNorm && normPlaying != lastBlockedClickFromPlayingNorm
            if (isNewVideo) {
                val clickTitle = lastBlockedClickTitleNorm
                val matchesClicked = clickFresh &&
                    clickTitle.length >= 5 &&
                    (normPlaying.contains(clickTitle.take(12)) || clickTitle.contains(normPlaying.take(12)))
                if (matchesClicked) {
                    matchedKey = clickedKey
                } else if (enteredDetailActivity) {
                    matchedKey = blockedCardTitlesOnScreen.entries.firstOrNull { (key, normTitle) ->
                        !app.pipeline.isUnveiledInSession(key) &&
                            normTitle.length >= 5 &&
                            (normPlaying.contains(normTitle.take(12)) || normTitle.contains(normPlaying.take(12)))
                    }?.key
                }
            }
        } else if (enteredDetailActivity && clickFresh && lastBlockedClickFromScene == BilibiliScene.FEED) {
            // Immediate Activity transition right after tapping a blocked Feed card before title renders
            matchedKey = clickedKey
        }

        if (matchedKey != null) {
            lastAutoBackAtMs = now
            lastBlockedClickAtMs = 0L
            lastBlockedClickCardKey = null
            lastBlockedClickTitleNorm = ""
            performGlobalAction(GLOBAL_ACTION_BACK)
            Haptics.softBlock(this)
            val keyToPulse = matchedKey
            serviceScope.launch {
                delay(240L)
                app.overlayManager?.pulseCardHint(keyToPulse)
            }
            return true
        }
        return false
    }

    /**
     * 全系统专注模式偏离监测循环（每 3 秒低功耗检查一次）：
     * 无论用户当前在哪个 App，若开启了严格专注模式与温和提醒开关，且持续在做与目标无关的事情超过 20 秒，
     * 就在悬浮胶囊旁柔和滑出一行提示文字。
     */
    private fun startCrossAppFocusDriftLoop() {
        driftMonitorJob?.cancel()
        driftMonitorJob = serviceScope.launch(Dispatchers.Default) {
            while (true) {
                delay(3_000L)
                try {
                    checkCrossAppFocusDriftOnce()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun resolveForegroundAppForDrift(): Pair<String, AccessibilityNodeInfo?> {
        val active = try { rootInActiveWindow } catch (_: Throwable) { null }
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && activePkg.isNotBlank() &&
            activePkg != packageName &&
            activePkg != "android" &&
            activePkg != "com.android.systemui" &&
            !activePkg.contains("inputmethod", ignoreCase = true)
        ) {
            return activePkg to active
        }

        // Fallback 1: Inspect interactive windows (handles apps where floating pill or IME briefly holds activeWindow)
        try {
            val allWins = windows
            if (!allWins.isNullOrEmpty()) {
                val (screenW, screenH) = screenSizePx()
                val appWin = allWins
                    .filter { w ->
                        if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@filter false
                        val r = w.root ?: return@filter false
                        val p = r.packageName?.toString().orEmpty()
                        if (p.isBlank() || p == packageName || p.contains("hiboard", ignoreCase = true) || p.contains("inputmethod", ignoreCase = true)) {
                            return@filter false
                        }
                        val b = Rect()
                        w.getBoundsInScreen(b)
                        b.width() >= screenW * 0.45f && b.height() >= screenH * 0.45f
                    }
                    .sortedByDescending { it.layer }
                    .firstOrNull()
                if (appWin != null) {
                    val r = appWin.root
                    val p = r?.packageName?.toString().orEmpty()
                    if (p.isNotBlank()) return p to r
                }
            }
        } catch (_: Throwable) {
        }

        // Fallback 2: Use latest known foreground package from TYPE_WINDOW_STATE_CHANGED (handles games/non-a11y views)
        return currentPackage to null
    }

    private suspend fun checkCrossAppFocusDriftOnce() {
        val settings = currentSettings
        if (!settings.guardEnabled ||
            !settings.gentleDriftReminderEnabled ||
            !settings.isStrictModeActive ||
            settings.isCurrentlyPaused()
        ) {
            focusDriftMonitor.reset()
            app.overlayManager?.hideFocusDriftReminder()
            return
        }

        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) {
            focusDriftMonitor.reset()
            return
        }

        val (pkg, root) = resolveForegroundAppForDrift()
        if (pkg.isBlank()) return
        if (focusDriftMonitor.isExemptPackage(pkg)) {
            focusDriftMonitor.reset()
            app.overlayManager?.hideFocusDriftReminder()
            return
        }

        val now = SystemClock.uptimeMillis()
        if (focusDriftMonitor.isSnoozed(pkg, now)) {
            return
        }

        // While browsing shielded home feed (where veils already mask off-focus cards), pause drift timer;
        // once user opens an off-focus video/Zhihu answer OR switches to ANY other app, monitor continuously!
        if (isGuarded(pkg) && activeScene == BilibiliScene.FEED) {
            focusDriftMonitor.reset()
            return
        }

        val appLabel = resolveAppLabel(pkg)
        val snippets = ArrayList<String>(16)
        if (isGuarded(pkg) && activeScene == BilibiliScene.VIDEO_PLAYER) {
            activePlayingTitleRaw?.takeIf { it.isNotBlank() }?.let { snippets.add(it) }
        }
        if (root != null) {
            collectSafeScreenSnippets(root, snippets, limit = 14)
        }

        val quick = focusDriftMonitor.quickPrecheckOffFocus(pkg, appLabel, snippets, settings)
        val (isOffFocus, reason) = if (quick != null) {
            quick
        } else {
            evaluateDriftActivitySemantic(pkg, appLabel, snippets, settings, now)
        }

        val reminder = focusDriftMonitor.recordObservation(
            nowMs = now,
            pkg = pkg,
            appLabel = appLabel,
            isOffFocus = isOffFocus,
            reason = reason,
            modeName = settings.activeMode.name
        )
        if (reminder != null) {
            app.overlayManager?.showFocusDriftReminder(
                modeName = reminder.modeName,
                appLabel = reminder.appLabel,
                reason = reminder.reason,
                driftedSeconds = reminder.driftedSeconds,
                onSnoozeApp = {
                    focusDriftMonitor.snoozePackage(reminder.packageName, SystemClock.uptimeMillis())
                }
            )
        }
    }

    private suspend fun evaluateDriftActivitySemantic(
        pkg: String,
        appLabel: String,
        snippets: List<String>,
        settings: GuardSettings,
        nowMs: Long
    ): Pair<Boolean, String> {
        val snap = focusDriftMonitor.buildActivitySnapshot(pkg, appLabel, snippets)
        val cacheKey = "${snap.cardKey}|${settings.policyFingerprint()}"
        val cached = driftDecisionCache[cacheKey]
        if (cached != null && nowMs - cached.first < 120_000L) {
            return cached.second
        }

        val verdict = if (settings.hasValidApiConfig) {
            val llmMap = try {
                app.llmBackend.classifyBatch(listOf(snap), settings, currentCalibrations)
            } catch (_: Throwable) {
                emptyMap()
            }
            llmMap[snap.cardKey] ?: focusDriftMonitor.evaluateFallbackLocal(snap, settings, currentCalibrations)
        } else {
            focusDriftMonitor.evaluateFallbackLocal(snap, settings, currentCalibrations)
        }

        val outcome = verdict.shouldBlock to verdict.reason
        if (driftDecisionCache.size > 160) driftDecisionCache.clear()
        driftDecisionCache[cacheKey] = nowMs to outcome
        return outcome
    }

    private fun resolveAppLabel(pkg: String): String {
        appLabelCache[pkg]?.let { return it }
        val resolved = try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info)?.toString()?.trim().orEmpty()
        } catch (_: PackageManager.NameNotFoundException) {
            ""
        } catch (_: Throwable) {
            ""
        }.ifBlank { pkg.substringAfterLast('.') }
        appLabelCache[pkg] = resolved
        return resolved
    }

    private fun collectSafeScreenSnippets(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        limit: Int,
        depth: Int = 0
    ) {
        if (out.size >= limit || depth > 12) return
        if (node.isPassword) return
        val txt = node.text?.toString()?.trim().orEmpty()
        if (txt.length in 3..64 && !txt.matches(Regex("^[\\d:.,/+%-]+$"))) {
            out.add(txt)
        }
        val count = node.childCount.coerceAtMost(12)
        for (i in 0 until count) {
            if (out.size >= limit) return
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            collectSafeScreenSnippets(c, out, limit, depth + 1)
        }
    }

    private fun collectShallowTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int, limit: Int) {
        if (out.size >= limit || depth < 0) return
        node.text?.takeIf { it.isNotBlank() }?.let { out.add(it.toString()) }
        node.contentDescription?.takeIf { it.isNotBlank() }?.let { out.add(it.toString()) }
        if (depth == 0) return
        val count = node.childCount.coerceAtMost(10)
        for (i in 0 until count) {
            val c = node.getChild(i) ?: continue
            collectShallowTexts(c, out, depth - 1, limit)
        }
    }

    private fun hasOccludingSystemWindow(allWindows: List<AccessibilityWindowInfo>?, screenW: Int, screenH: Int): Boolean {
        if (allWindows.isNullOrEmpty() || screenH <= 0) return false
        val b = Rect()
        for (w in allWindows) {
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            try {
                w.getBoundsInScreen(b)
            } catch (_: Throwable) {
                continue
            }
            if (b.height() <= screenH * 0.30f || b.width() <= screenW * 0.45f) continue
            val title = w.title?.toString().orEmpty()
            val isInteractivePanel = w.isFocused || w.isActive ||
                title.contains("通知", ignoreCase = true) ||
                title.contains("控制中心", ignoreCase = true) ||
                title.contains("Notification", ignoreCase = true) ||
                title.contains("Shade", ignoreCase = true) ||
                title.contains("最近", ignoreCase = true) ||
                title.contains("音量", ignoreCase = true)
            if (isInteractivePanel) return true
        }
        return false
    }

    private fun findBestTargetWindow(): TargetWindowMatch? {
        val (screenW, screenH) = screenSizePx()
        val allWindows = try { windows } catch (_: Throwable) { null }
        if (hasOccludingSystemWindow(allWindows, screenW, screenH)) {
            return null
        }

        val active = try { rootInActiveWindow } catch (_: Throwable) { null }
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && activePkg.isNotBlank()) {
            if (isGuarded(activePkg)) {
                val rect = Rect(0, 0, screenW, screenH)
                try {
                    allWindows?.firstOrNull { it.id == active.windowId }?.getBoundsInScreen(rect)
                } catch (_: Throwable) {
                }
                return TargetWindowMatch(active, active.windowId, rect)
            }
            val isSystemOrSelf = activePkg == packageName ||
                activePkg == "android" ||
                activePkg == "com.android.systemui" ||
                activePkg.contains("inputmethod", ignoreCase = true)
            if (!isSystemOrSelf) {
                return null
            }
        }

        try {
            if (!allWindows.isNullOrEmpty()) {
                val visibleAppWindows = allWindows
                    .filter { w ->
                        if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@filter false
                        val r = w.root ?: return@filter false
                        val p = r.packageName?.toString().orEmpty()
                        if (p.contains("hiboard", ignoreCase = true)) return@filter false
                        val b = Rect()
                        w.getBoundsInScreen(b)
                        b.width() >= screenW * 0.45f && b.height() >= screenH * 0.45f
                    }
                    .sortedByDescending { it.layer }

                val topmost = visibleAppWindows.firstOrNull { it.isActive } ?: visibleAppWindows.firstOrNull()
                val topRoot = topmost?.root
                if (topmost != null && topRoot != null) {
                    val topPkg = topRoot.packageName?.toString()
                    if (!isGuarded(topPkg)) return null
                    val rect = Rect()
                    topmost.getBoundsInScreen(rect)
                    return TargetWindowMatch(topRoot, topmost.id, rect)
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun quickHasDetailMarker(root: AccessibilityNodeInfo): Boolean {
        var visited = 0
        fun walk(n: AccessibilityNodeInfo, depth: Int): Boolean {
            if (visited++ > 75 || depth > 10) return false
            val rawId = n.viewIdResourceName?.lowercase().orEmpty()
            val entryId = rawId.substringAfter(":id/", rawId)
            if (entryId.contains("video_player") ||
                entryId.contains("player_container") ||
                entryId.contains("danmaku_view") ||
                entryId.contains("detail_title") ||
                entryId.contains("story_video") ||
                entryId.contains("comment_input") ||
                entryId.contains("question_title") ||
                entryId.contains("answer_pager")
            ) return true
            val t = n.text?.toString().orEmpty()
            if (t.contains("发条友善的评论") || t.contains("点我发弹幕") || t.contains("弹幕礼仪") ||
                t.contains("写回答") || t.contains("邀请回答")
            ) return true
            val cnt = n.childCount.coerceAtMost(12)
            for (i in 0 until cnt) {
                val c = n.getChild(i) ?: continue
                if (walk(c, depth + 1)) return true
            }
            return false
        }
        return try {
            walk(root, 0)
        } catch (_: Throwable) {
            false
        }
    }

    private fun performScrollPassthrough(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long) {
        val dm = resources.displayMetrics
        val minX = 48f
        val maxX = (dm.widthPixels - 48).toFloat().coerceAtLeast(minX + 40f)
        val minY = (feedClipTop + 42).coerceIn(80, dm.heightPixels / 2).toFloat()
        val maxY = (if (feedClipBottom > minY + 180) feedClipBottom - 42 else dm.heightPixels - 140)
            .coerceIn((minY + 160).toInt(), dm.heightPixels - 80).toFloat()

        val spanY = (maxY - minY).coerceAtLeast(160f)
        val clampedDy = (endY - startY).coerceIn(-spanY * 0.78f, spanY * 0.78f)
        val clampedDx = (endX - startX).coerceIn(-(maxX - minX) * 0.65f, (maxX - minX) * 0.65f)

        var sx = startX.coerceIn(minX, maxX)
        var sy = startY.coerceIn(minY, maxY)
        var ex = sx + clampedDx
        var ey = sy + clampedDy

        if (ey < minY) {
            val shift = minY - ey
            sy = (sy + shift).coerceAtMost(maxY)
            ey = minY
        } else if (ey > maxY) {
            val shift = ey - maxY
            sy = (sy - shift).coerceAtLeast(minY)
            ey = maxY
        }
        if (ex < minX) {
            val shift = minX - ex
            sx = (sx + shift).coerceAtMost(maxX)
            ex = minX
        } else if (ex > maxX) {
            val shift = ex - maxX
            sx = (sx - shift).coerceAtLeast(minX)
            ex = maxX
        }

        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val scrollDown = ey < sy
        val beforeScrollMs = lastViewScrolledAtMs
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(75L, 260L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                serviceScope.launch {
                    delay(170L)
                    if (lastViewScrolledAtMs == beforeScrollMs) {
                        performNodeScrollFallback(scrollDown)
                    }
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                performNodeScrollFallback(scrollDown)
            }
        }

        val dispatched = try {
            dispatchGesture(gesture, callback, null)
        } catch (_: Throwable) {
            false
        }
        if (!dispatched) {
            performNodeScrollFallback(scrollDown)
        }
    }

    private fun performNodeScrollFallback(scrollDown: Boolean) {
        val action = if (scrollDown) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        var scrolled = false
        feedContainerNode?.let { fc ->
            try {
                if (fc.refresh() && fc.isScrollable) {
                    scrolled = fc.performAction(action)
                }
            } catch (_: Throwable) {
            }
        }
        if (scrolled) {
            lastViewScrolledAtMs = SystemClock.uptimeMillis()
            kickPositionSyncLoop(durationMs = 460L)
            scheduleFastDiscover(delayMs = 90L)
        }
    }

    private fun wrapNode(node: AccessibilityNodeInfo, maxDepth: Int): UiNodeSnapshot {
        val r = Rect()
        node.getBoundsInScreen(r)
        val childSnapshots = if (maxDepth > 0) {
            val count = node.childCount.coerceAtMost(64)
            buildList(count) {
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    add(wrapNode(child, maxDepth - 1))
                }
            }
        } else {
            emptyList()
        }
        return AndroidUiNodeSnapshot(
            className = node.className?.toString().orEmpty(),
            viewId = node.viewIdResourceName.orEmpty(),
            text = node.text?.toString().orEmpty(),
            contentDescription = node.contentDescription?.toString().orEmpty(),
            bounds = NodeRect(r.left, r.top, r.right, r.bottom),
            isClickable = node.isClickable,
            isScrollable = node.isScrollable,
            children = childSnapshots,
            rawRef = node
        )
    }

    private data class AndroidUiNodeSnapshot(
        override val className: String,
        override val viewId: String,
        override val text: String,
        override val contentDescription: String,
        override val bounds: NodeRect,
        override val isClickable: Boolean,
        override val isScrollable: Boolean,
        override val children: List<UiNodeSnapshot>,
        override val rawRef: Any?
    ) : UiNodeSnapshot
}
