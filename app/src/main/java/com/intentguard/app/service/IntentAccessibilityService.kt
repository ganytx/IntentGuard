package com.intentguard.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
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
import com.intentguard.app.engine.DebugTraceStore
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
 * 净流 · v4.0 双线程零错帧刚体追踪引擎：
 * 1. 专用高优线程 VeilTrackThread（URGENT_DISPLAY）：严禁执行树遍历，每帧仅做 1 次锚点 + 1 次容器刷新（~1.2ms），
 *    驱动单刚体 World Y 步进与顶部搜索栏动态折叠裁剪，彻底根治树遍历阻塞导致的卡顿与错位；
 * 2. 独立发现线程 VeilDiscoverThread：浅层直扫 RecyclerView 命中 0.05ms 内存缓存，支持视口边缘半截入屏卡片识别，
 *    将新发现节点交由 VeilTrackThread 在同 1ms 窗口内与锚点原子融合——从数学上杜绝双倍偏移（Double-Shift）；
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
        val fallbackAnchorNode: AccessibilityNodeInfo?,
        val totalVisibleCount: Int,
        val clipTopHint: Int,
        val clipBottomHint: Int,
        val updateInsets: Boolean,
        val headerInsetFromFcTop: Int,
        val footerInsetFromFcBottom: Int,
        val isSettledReconcile: Boolean
    )

    private data class FastCardResult(
        val snapshot: CardSnapshot,
        val node: AccessibilityNodeInfo,
        val isTwoCol: Boolean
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

    @Volatile private var currentSettings: GuardSettings = GuardSettings()
    @Volatile private var currentCalibrations: List<CalibrationRuleEntity> = emptyList()
    @Volatile private var currentPackage: String = ""
    @Volatile private var currentActivityClass: String = ""

    private var discoveryJob: Job? = null

    @Volatile private var fullDiscoveryInFlight: Boolean = false
    @Volatile private var positionSyncUntilMs: Long = 0L
    @Volatile private var positionSyncRunning: Boolean = false
    @Volatile private var lastFullSceneCheckMs: Long = 0L

    // Owned & mutated ONLY on VeilTrackThread (published as immutable snapshot for click-guard reads)
    private var trackNodes: MutableList<TrackedVeilNode> = ArrayList()
    private var trackFallbackAnchor: FallbackAnchorNode? = null
    private var headerInsetFromFcTop: Int = 0
    private var footerInsetFromFcBottom: Int = 0

    @Volatile private var trackedVeilsSnapshot: List<CardSnapshot> = emptyList()
    @Volatile private var latestVisibleCards: List<CardSnapshot> = emptyList()
    @Volatile private var feedContainerNode: AccessibilityNodeInfo? = null
    @Volatile private var feedClipTop: Int = 0
    @Volatile private var feedClipBottom: Int = 0
    @Volatile private var activeTargetWindowId: Int = -1
    @Volatile private var activeTargetWindowBounds: Rect? = null
    @Volatile private var lastViewScrolledAtMs: Long = 0L
    @Volatile private var lastInScrollDiscoverAtMs: Long = 0L
    @Volatile private var lastFastDiscoverCount: Int = 0
    @Volatile private var lastOtherAppCheckAtMs: Long = 0L

    // Accidental tap-through guard
    @Volatile private var blockedCardTitlesOnScreen: Map<String, String> = emptyMap()
    @Volatile private var lastBlockedClickCardKey: String? = null
    @Volatile private var lastBlockedClickAtMs: Long = 0L
    @Volatile private var lastAutoBackAtMs: Long = 0L

    private val trackRect = Rect()
    private val fcTrackRect = Rect()

    /**
     * 阶段 1（仅运行在 VeilTrackThread）：~1.2ms 单锚点刚体步进 + 实时动态视口裁剪追踪。
     */
    private val positionRefreshRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val settings = currentSettings

            if (!BilibiliNodeParser.isTargetPackage(currentPackage) || settings.isCurrentlyPaused()) {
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
     * 停稳微调（仅运行在 VeilTrackThread）：滑动停止约 190ms 后对屏幕可见遮罩做一次无裁切精确校准，
     * 消除极微小的累积误差，由 VeilMotionEngine 40ms 柔和吸收，绝不跳变。
     */
    private val settleReconcileRunnable = Runnable {
        val settings = currentSettings
        if (!BilibiliNodeParser.isTargetPackage(currentPackage) || settings.isCurrentlyPaused()) return@Runnable
        if (SystemClock.uptimeMillis() < positionSyncUntilMs - 140L) return@Runnable
        if (trackNodes.isEmpty()) return@Runnable

        val (screenW, screenH) = screenSizePx()
        refreshLiveViewportClipOnTrackThread(screenW, screenH)
        val clipTop = feedClipTop
        val clipBottom = feedClipBottom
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
                        if (rect.width() >= 60 && rect.height() >= 48) {
                            val unclipped = overlayMgr.reconstructUnclippedBounds(
                                left = rect.left.coerceAtLeast(0),
                                top = rect.top,
                                right = rect.right.coerceAtMost(screenW),
                                bottom = rect.bottom,
                                cardKey = item.card.cardKey,
                                isTwoCol = item.isTwoCol,
                                clipTop = clipTop,
                                clipBottom = clipBottom
                            )
                            val newTop = unclipped.top.toInt()
                            val newBottom = unclipped.bottom.toInt()
                            // Reject ViewHolder recycle jumps
                            if (abs(newTop - item.unclippedTop) < screenH * 0.25f) {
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
     * 浅层扫描 RecyclerView 卡片，0.05ms 命中内存缓存，并提交给 VeilTrackThread 做同帧原子融合。
     */
    private val fastDiscoverRunnable = Runnable {
        val settings = currentSettings
        if (!BilibiliNodeParser.isTargetPackage(currentPackage) || settings.isCurrentlyPaused()) return@Runnable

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
        if (fcRect.width() < screenW * 0.65f || fcRect.height() < screenH * 0.25f) {
            stopAllTrackingAndClear()
            scheduleFullDiscovery(delayMs = 30L)
            return@Runnable
        }

        val density = resources.displayMetrics.density
        val minSafeTop = (36f * density).toInt()
        val liveClipTop = (fcRect.top + headerInsetFromFcTop).coerceIn(minSafeTop, (screenH * 0.35f).toInt())
        val liveClipBottom = (fcRect.bottom - footerInsetFromFcBottom).coerceIn(liveClipTop + (120f * density).toInt(), screenH)

        val fastCards = extractCardsShallowFromRecycler(fc, screenW, screenH, liveClipTop, liveClipBottom, density)
        lastFastDiscoverCount = fastCards.size
        if (fastCards.isEmpty()) {
            scheduleFullDiscovery(delayMs = 40L)
            return@Runnable
        }

        val snapshots = fastCards.map { it.snapshot }
        latestVisibleCards = snapshots

        val blockedCandidates = ArrayList<DiscoveredBlockedCandidate>(fastCards.size)
        val uncachedCards = ArrayList<CardSnapshot>()
        var bestFallbackAnchor: AccessibilityNodeInfo? = null
        var bestFallbackDist = Int.MAX_VALUE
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
                    // Pick an unclipped unblocked card near viewport center as rigid-body fallback anchor
                    val unclipped = scannedCard.boundsTop > liveClipTop + 16 && scannedCard.boundsBottom < liveClipBottom - 16
                    if (unclipped) {
                        val dist = abs((scannedCard.boundsTop + scannedCard.boundsBottom) / 2 - midY)
                        if (dist < bestFallbackDist) {
                            bestFallbackDist = dist
                            bestFallbackAnchor = fcItem.node
                        }
                    }
                }
            } else {
                uncachedCards.add(scannedCard)
                val unclipped = scannedCard.boundsTop > liveClipTop + 16 && scannedCard.boundsBottom < liveClipBottom - 16
                if (unclipped) {
                    val dist = abs((scannedCard.boundsTop + scannedCard.boundsBottom) / 2 - midY)
                    if (dist < bestFallbackDist) {
                        bestFallbackDist = dist
                        bestFallbackAnchor = fcItem.node
                    }
                }
            }
        }

        val req = MergeDiscoveredRequest(
            blockedCandidates = blockedCandidates,
            fallbackAnchorNode = bestFallbackAnchor,
            totalVisibleCount = snapshots.size,
            clipTopHint = liveClipTop,
            clipBottomHint = liveClipBottom,
            updateInsets = false,
            headerInsetFromFcTop = headerInsetFromFcTop,
            footerInsetFromFcBottom = footerInsetFromFcBottom,
            isSettledReconcile = false
        )
        trackHandler?.post { applyMergeOnTrackThread(req) }

        if (uncachedCards.isNotEmpty()) {
            evaluateUncachedParallel(uncachedCards)
        }

        val now = SystemClock.uptimeMillis()
        val stillScrolling = now < positionSyncUntilMs - 110L
        if (!stillScrolling && now - lastFullSceneCheckMs > 2400L) {
            scheduleFullDiscovery(delayMs = 140L)
        }
    }

    private val inScrollDiscoverRunnable = Runnable {
        fastDiscoverRunnable.run()
    }

    /**
     * 刷新 feedContainerNode 实时上下边界，跟随 B 站顶部搜索栏折叠/展开，彻底消除单向 maxOf 卡死 Bug。
     */
    private fun refreshLiveViewportClipOnTrackThread(screenW: Int, screenH: Int): Boolean {
        val fc = feedContainerNode ?: return false
        val density = resources.displayMetrics.density
        return try {
            if (!fc.refresh()) return false
            fc.getBoundsInScreen(fcTrackRect)
            if (fcTrackRect.width() < screenW * 0.65f || fcTrackRect.height() < screenH * 0.25f) {
                return false
            }
            val minSafeTop = (36f * density).toInt()
            val newTop = (fcTrackRect.top + headerInsetFromFcTop).coerceIn(minSafeTop, (screenH * 0.36f).toInt())
            val newBottom = (fcTrackRect.bottom - footerInsetFromFcBottom).coerceIn(newTop + (120f * density).toInt(), screenH)
            val changed = abs(newTop - feedClipTop) >= 1 || abs(newBottom - feedClipBottom) >= 1
            feedClipTop = newTop
            feedClipBottom = newBottom
            changed
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 在 VeilTrackThread 上读取单一最可靠锚点（优先未裁切卡片，其次使用贴边卡的未裁切边），
     * 同步平移所有已追踪遮罩并推入刚体步进。
     */
    private fun advanceTrackedByLiveAnchorOnTrackThread(pushStep: Boolean): Int {
        val (screenW, screenH) = screenSizePx()
        refreshLiveViewportClipOnTrackThread(screenW, screenH)
        val clipTop = feedClipTop
        val clipBottom = feedClipBottom
        val midScreenY = (clipTop + clipBottom) / 2

        val measuredDy = measureAnchorDyOnTrackThread(screenH, clipTop, clipBottom, midScreenY)
        val rigidDy = measuredDy ?: 0

        if (rigidDy != 0) {
            val updated = ArrayList<TrackedVeilNode>(trackNodes.size)
            for (item in trackNodes) {
                if (app.pipeline.isUnveiledInSession(item.card.cardKey)) continue
                val newTop = item.unclippedTop + rigidDy
                val newBottom = item.unclippedBottom + rigidDy
                // Keep small offscreen margin during scroll so cards scrolling slightly past edge stay alive
                if (clipBottom > clipTop && (newBottom <= clipTop - 160 || newTop >= clipBottom + 160)) {
                    continue
                }
                val updatedCard = item.card.copy(boundsTop = newTop, boundsBottom = newBottom)
                updated.add(
                    item.copy(
                        card = updatedCard,
                        unclippedTop = newTop,
                        unclippedBottom = newBottom,
                        wasClippedTop = clipBottom > clipTop && newTop < clipTop + 10,
                        wasClippedBottom = clipBottom > clipTop && newBottom > clipBottom - 10
                    )
                )
            }
            trackNodes = updated
            trackedVeilsSnapshot = updated.map { it.card }
            trackFallbackAnchor?.let { fb ->
                trackFallbackAnchor = fb.copy(
                    unclippedTop = fb.unclippedTop + rigidDy,
                    unclippedBottom = fb.unclippedBottom + rigidDy
                )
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

    private fun measureAnchorDyOnTrackThread(
        screenH: Int,
        clipTop: Int,
        clipBottom: Int,
        midScreenY: Int
    ): Int? {
        val maxReasonableDy = (screenH * 0.42f).toInt()
        val hasClip = clipBottom > clipTop + 80

        // Priority 1: Unclipped tracked card closest to viewport vertical center
        val unclippedTracked = trackNodes
            .filter { it.node != null && !it.wasClippedTop && !it.wasClippedBottom && !app.pipeline.isUnveiledInSession(it.card.cardKey) }
            .sortedBy { abs((it.unclippedTop + it.unclippedBottom) / 2 - midScreenY) }

        for (anchor in unclippedTracked) {
            val dy = readNodeDy(
                node = anchor.node!!,
                prevUnclippedTop = anchor.unclippedTop,
                prevUnclippedBottom = anchor.unclippedBottom,
                wasClippedTop = false,
                wasClippedBottom = false,
                clipTop = clipTop,
                clipBottom = clipBottom,
                hasClip = hasClip,
                maxReasonableDy = maxReasonableDy
            )
            if (dy != null) return dy
        }

        // Priority 2: Unclipped fallback (unblocked) card in the same RecyclerView
        trackFallbackAnchor?.let { fb ->
            val dy = readNodeDy(
                node = fb.node,
                prevUnclippedTop = fb.unclippedTop,
                prevUnclippedBottom = fb.unclippedBottom,
                wasClippedTop = false,
                wasClippedBottom = false,
                clipTop = clipTop,
                clipBottom = clipBottom,
                hasClip = hasClip,
                maxReasonableDy = maxReasonableDy
            )
            if (dy != null) return dy
        }

        // Priority 3: Edge-clipped tracked card using ONLY its guaranteed UNCLIPPED edge!
        val clippedTracked = trackNodes
            .filter { it.node != null && (it.wasClippedTop xor it.wasClippedBottom) && !app.pipeline.isUnveiledInSession(it.card.cardKey) }
            .sortedBy { abs((it.unclippedTop + it.unclippedBottom) / 2 - midScreenY) }

        for (anchor in clippedTracked) {
            val dy = readNodeDy(
                node = anchor.node!!,
                prevUnclippedTop = anchor.unclippedTop,
                prevUnclippedBottom = anchor.unclippedBottom,
                wasClippedTop = anchor.wasClippedTop,
                wasClippedBottom = anchor.wasClippedBottom,
                clipTop = clipTop,
                clipBottom = clipBottom,
                hasClip = hasClip,
                maxReasonableDy = maxReasonableDy
            )
            if (dy != null) return dy
        }

        return null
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
            if (trackRect.width() < 60 || trackRect.height() < 40) return null

            val nowClippedTop = hasClip && trackRect.top <= clipTop + 12
            val nowClippedBottom = hasClip && trackRect.bottom >= clipBottom - 12

            val topEdgeExact = !wasClippedTop && !nowClippedTop
            val bottomEdgeExact = !wasClippedBottom && !nowClippedBottom

            val dy = when {
                topEdgeExact && bottomEdgeExact -> {
                    val dTop = trackRect.top - prevUnclippedTop
                    val dBot = trackRect.bottom - prevUnclippedBottom
                    // Guard against recycled ViewHolder height mismatch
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
     * 1. 先按实时锚点把所有已有卡片推到 t_now；
     * 2. 紧接着在同一毫秒窗口内刷新新发现卡片并重构完整未裁切高度；
     * 3. 统一推送至画布——所有卡片严格处于同一时间戳 t_now，彻底杜绝双倍偏移（Double-Shift）！
     */
    private fun applyMergeOnTrackThread(req: MergeDiscoveredRequest) {
        val settings = currentSettings
        if (!BilibiliNodeParser.isTargetPackage(currentPackage) || settings.isCurrentlyPaused()) return
        val overlayMgr = app.overlayManager ?: return

        val (screenW, screenH) = screenSizePx()
        if (req.updateInsets) {
            headerInsetFromFcTop = req.headerInsetFromFcTop
            footerInsetFromFcBottom = req.footerInsetFromFcBottom
        }
        if (!refreshLiveViewportClipOnTrackThread(screenW, screenH)) {
            if (req.clipBottomHint > req.clipTopHint) {
                feedClipTop = req.clipTopHint
                feedClipBottom = req.clipBottomHint
            }
        }
        val clipTop = feedClipTop
        val clipBottom = feedClipBottom

        // Step 1: Advance existing tracked cards to t_now FIRST so existing & new share exact same instant!
        if (trackNodes.isNotEmpty()) {
            advanceTrackedByLiveAnchorOnTrackThread(pushStep = true)
        }

        val now = SystemClock.uptimeMillis()
        val stillScrolling = now < positionSyncUntilMs - 110L
        val existingByKey = trackNodes.associateBy { it.card.cardKey }

        val nextTracked = ArrayList<TrackedVeilNode>(req.blockedCandidates.size + 2)
        val seenKeys = HashSet<String>(req.blockedCandidates.size * 2)
        val liveEntries = ArrayList<Pair<CardSnapshot, CardVerdict>>(req.blockedCandidates.size + 2)
        val titleMap = HashMap<String, String>(req.blockedCandidates.size * 2)
        val rect = Rect()

        // Step 2: Merge newly discovered / cached blocked cards at exact t_now
        for (cand in req.blockedCandidates) {
            val key = cand.snapshot.cardKey
            if (app.pipeline.isUnveiledInSession(key)) continue
            if (!seenKeys.add(key)) continue

            val existing = existingByKey[key]
            val keepRigidDuringScroll = existing != null &&
                stillScrolling &&
                !existing.wasClippedTop &&
                !existing.wasClippedBottom

            val resolvedNode: TrackedVeilNode = if (keepRigidDuringScroll && existing != null) {
                // Already synced to t_now in Step 1 with canonical unclipped height -> just update node ref!
                existing.copy(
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
                            if (rect.width() >= 60 && rect.height() >= 48) {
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
                    clipBottom = clipBottom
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

        // Brief 1-pass anti-flicker grace during active scrolling if a visible card transiently missed shallow scan
        if (stillScrolling) {
            for (prev in trackNodes) {
                val key = prev.card.cardKey
                if (key in seenKeys || app.pipeline.isUnveiledInSession(key)) continue
                if (prev.missedMergeCount >= 1) continue
                if (clipBottom > clipTop && (prev.unclippedBottom <= clipTop + 8 || prev.unclippedTop >= clipBottom - 8)) {
                    continue
                }
                val carried = prev.copy(missedMergeCount = prev.missedMergeCount + 1)
                seenKeys.add(key)
                nextTracked.add(carried)
                liveEntries.add(carried.card to carried.verdict)
                titleMap[key] = normalizeTitle(carried.card.title)
            }
        }

        // Step 3: Refresh fallback anchor at exact same t_now
        req.fallbackAnchorNode?.let { fbNode ->
            try {
                if (fbNode.refresh()) {
                    fbNode.getBoundsInScreen(rect)
                    if (rect.width() >= 60 && rect.height() >= 80 &&
                        (clipBottom <= clipTop || (rect.top > clipTop + 14 && rect.bottom < clipBottom - 14))
                    ) {
                        trackFallbackAnchor = FallbackAnchorNode(fbNode, rect.top, rect.bottom)
                    }
                }
            } catch (_: Throwable) {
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
        trackFallbackAnchor = null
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

        serviceScope.launch {
            app.settingsRepository.settingsFlow.collectLatest { settings ->
                currentSettings = settings
                Haptics.enabled = settings.hapticsEnabled
                OverlayForegroundService.sync(
                    this@IntentAccessibilityService,
                    settings.guardEnabled && settings.floatingPillEnabled
                )
                val inBili = BilibiliNodeParser.isTargetPackage(currentPackage)
                app.overlayManager?.syncGlobalPill(
                    settings = settings,
                    inTarget = inBili,
                    blockedCount = ServiceStatusBus.status.value.activeBlockedCount
                )
                if (inBili) {
                    if (settings.isCurrentlyPaused()) {
                        stopAllTrackingAndClear()
                    } else {
                        scheduleFullDiscovery(delayMs = 50L)
                    }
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
        if (pkg == packageName) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (BilibiliNodeParser.isTargetPackage(currentPackage) && !currentSettings.isCurrentlyPaused()) {
                    recordPotentialBlockedCardClick(event)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val isSystemTransient = pkg.isBlank() ||
                    pkg == "android" ||
                    pkg == "com.android.systemui" ||
                    pkg.contains("inputmethod", ignoreCase = true)

                if (!isSystemTransient && pkg != currentPackage) {
                    val wasInBili = BilibiliNodeParser.isTargetPackage(currentPackage)
                    val nowInBili = BilibiliNodeParser.isTargetPackage(pkg)
                    currentPackage = pkg
                    ServiceStatusBus.update { it.copy(activePackage = pkg) }

                    if (!nowInBili) {
                        if (wasInBili) watchTracker.onLeftPlayer(currentSettings)
                        stopAllTrackingAndClear()
                        ServiceStatusBus.update {
                            it.copy(scene = BilibiliScene.OTHER, detectedCardsCount = 0, activeBlockedCount = 0)
                        }
                    }
                    app.overlayManager?.syncGlobalPill(
                        settings = currentSettings,
                        inTarget = nowInBili,
                        blockedCount = if (nowInBili) ServiceStatusBus.status.value.activeBlockedCount else 0
                    )
                }

                val cls = event.className?.toString().orEmpty()
                if (cls.contains('.')) {
                    currentActivityClass = cls
                    val clsLow = cls.lowercase()
                    if (BilibiliNodeParser.isTargetPackage(currentPackage) &&
                        !currentSettings.isCurrentlyPaused() &&
                        (clsLow.contains("videodetail") || clsLow.contains("unitedvideodetail") || clsLow.contains("playeractivity") || clsLow.contains("story"))
                    ) {
                        if (maybeBounceBlockedVideoEntry(playingTitle = null)) return
                    }
                }
                if (BilibiliNodeParser.isTargetPackage(currentPackage)) {
                    scheduleFullDiscovery(delayMs = 55L)
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (BilibiliNodeParser.isTargetPackage(currentPackage) && !currentSettings.isCurrentlyPaused()) {
                    val now = SystemClock.uptimeMillis()
                    lastViewScrolledAtMs = now
                    app.overlayManager?.pausePillGuardsForScroll(280L)
                    // Stage 1: Dedicated URGENT VeilTrackThread (~7ms rigid-body anchor tracking)
                    kickPositionSyncLoop(durationMs = 480L)
                    // Stage 2: Separate VeilDiscoverThread shallow scan every 180ms mid-scroll (NEVER blocks tracking!)
                    if (now - lastInScrollDiscoverAtMs >= 180L) {
                        lastInScrollDiscoverAtMs = now
                        discoverHandler?.removeCallbacks(inScrollDiscoverRunnable)
                        discoverHandler?.post(inScrollDiscoverRunnable)
                    }
                    scheduleFastDiscover(delayMs = 75L)
                    scheduleSettleReconcile(delayMs = 200L)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val now = SystemClock.uptimeMillis()
                val isOtherUserApp = pkg.isNotBlank() &&
                    !BilibiliNodeParser.isTargetPackage(pkg) &&
                    pkg != "android" &&
                    pkg != "com.android.systemui" &&
                    !pkg.contains("inputmethod", ignoreCase = true)

                // Zero Binder IPC on Main Thread! Offload window/player verification to VeilDiscoverThread
                if (isOtherUserApp) {
                    if (now - lastOtherAppCheckAtMs >= 120L) {
                        lastOtherAppCheckAtMs = now
                        discoverHandler?.post {
                            if (findBestTargetWindow() == null) {
                                currentPackage = pkg
                                stopAllTrackingAndClear()
                            }
                        }
                    }
                    return
                }

                if (BilibiliNodeParser.isTargetPackage(currentPackage)) {
                    val clickAge = now - lastBlockedClickAtMs
                    if (clickAge in 0L..1600L && lastBlockedClickCardKey != null && !currentSettings.isCurrentlyPaused()) {
                        discoverHandler?.post {
                            val activeRoot = findBestTargetWindow()?.root
                            if (activeRoot != null && quickHasPlayerOrCommentMarker(activeRoot)) {
                                maybeBounceBlockedVideoEntry(playingTitle = null)
                            }
                        }
                    }

                    val inScroll = now < positionSyncUntilMs - 110L
                    if (!inScroll) {
                        if (feedContainerNode != null && now - lastFullSceneCheckMs < 1600L) {
                            scheduleFastDiscover(delayMs = 85L)
                        } else {
                            scheduleFullDiscovery(delayMs = 110L)
                        }
                    }
                } else if (BilibiliNodeParser.isTargetPackage(pkg)) {
                    if (now - lastOtherAppCheckAtMs >= 120L) {
                        lastOtherAppCheckAtMs = now
                        discoverHandler?.post {
                            if (findBestTargetWindow() != null) {
                                currentPackage = pkg
                                scheduleFullDiscovery(delayMs = 70L)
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

    private fun scheduleFastDiscover(delayMs: Long) {
        discoverHandler?.removeCallbacks(fastDiscoverRunnable)
        discoverHandler?.postDelayed(fastDiscoverRunnable, delayMs)
    }

    private fun scheduleSettleReconcile(delayMs: Long) {
        trackHandler?.removeCallbacks(settleReconcileRunnable)
        trackHandler?.postDelayed(settleReconcileRunnable, delayMs)
    }

    private fun stopAllTrackingAndClear() {
        discoveryJob?.cancel()
        positionSyncUntilMs = 0L
        positionSyncRunning = false
        trackHandler?.removeCallbacks(positionRefreshRunnable)
        trackHandler?.removeCallbacks(settleReconcileRunnable)
        trackHandler?.post { clearTrackStateOnTrackThread() }
        discoverHandler?.removeCallbacks(fastDiscoverRunnable)
        discoverHandler?.removeCallbacks(inScrollDiscoverRunnable)
        latestVisibleCards = emptyList()
        feedContainerNode = null
        app.overlayManager?.clearAllVeils()
    }

    override fun onInterrupt() {
        stopAllTrackingAndClear()
    }

    override fun onDestroy() {
        watchTracker.onLeftPlayer(currentSettings)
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
        discoveryJob?.cancel()
        discoveryJob = serviceScope.launch {
            delay(delayMs)
            runFullDiscoveryNow()
        }
    }

    private suspend fun runFullDiscoveryNow() {
        if (fullDiscoveryInFlight) return
        fullDiscoveryInFlight = true
        try {
            withContext(Dispatchers.Default) {
                runFullDiscoveryInternal()
            }
        } catch (t: Throwable) {
            ServiceStatusBus.update { it.copy(lastError = "扫描异常兜底: ${t.message}") }
        } finally {
            fullDiscoveryInFlight = false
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

        val startMs = System.currentTimeMillis()
        val snapshot = wrapNode(rootNode, maxDepth = 26)
        lastFullSceneCheckMs = SystemClock.uptimeMillis()

        if (findBestTargetWindow() == null) {
            stopAllTrackingAndClear()
            return
        }

        val (screenW, screenH) = screenSizePx()
        val density = resources.displayMetrics.density

        val scene = BilibiliNodeParser.detectScene(
            root = snapshot,
            activityClassName = currentActivityClass,
            screenWidth = screenW,
            screenHeight = screenH
        )

        if (scene != BilibiliScene.FEED) {
            if (scene == BilibiliScene.VIDEO_PLAYER) {
                val playing = BilibiliNodeParser.extractPlayingVideo(snapshot)
                if (!currentSettings.isCurrentlyPaused() && maybeBounceBlockedVideoEntry(playing?.title)) {
                    return
                }
                stopAllTrackingAndClear()
                playing?.let { watchTracker.onVideoVisible(it, currentSettings) }
            } else {
                watchTracker.onLeftPlayer(currentSettings)
                stopAllTrackingAndClear()
            }
            ServiceStatusBus.update {
                it.copy(activePackage = pkg, scene = scene, detectedCardsCount = 0, activeBlockedCount = 0)
            }
            app.overlayManager?.syncGlobalPill(currentSettings, inTarget = true, blockedCount = 0)
            return
        }

        watchTracker.onLeftPlayer(currentSettings)

        val extraction = BilibiliNodeParser.extractFeedWithNodes(
            root = snapshot,
            screenWidth = screenW,
            screenHeight = screenH,
            density = density
        )
        val cards = extraction.items.map { it.snapshot }
        val rawNodeByKey = extraction.items.associate { it.snapshot.cardKey to (it.rawNodeRef as? AccessibilityNodeInfo) }
        latestVisibleCards = cards
        feedContainerNode = extraction.feedContainerRef as? AccessibilityNodeInfo

        // Compute exact header/footer insets relative to RecyclerView bounds so collapsing search bar tracks 1:1!
        val fcBounds = extraction.feedContainerBounds
        val computedHeaderInset = if (fcBounds != null) {
            (extraction.viewportClipTop - fcBounds.top).coerceIn(0, (72f * density).toInt())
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
            stopAllTrackingAndClear()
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
                    sceneLabel = scene.label,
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
        var bestFallbackAnchor: AccessibilityNodeInfo? = null
        var bestFallbackDist = Int.MAX_VALUE
        val midY = (extraction.viewportClipTop + extraction.viewportClipBottom) / 2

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
                val unclipped = card.boundsTop > extraction.viewportClipTop + 16 &&
                    card.boundsBottom < extraction.viewportClipBottom - 16
                if (unclipped) {
                    val dist = abs((card.boundsTop + card.boundsBottom) / 2 - midY)
                    if (dist < bestFallbackDist) {
                        bestFallbackDist = dist
                        bestFallbackAnchor = rawNode
                    }
                }
            }
        }

        val scanLatency = System.currentTimeMillis() - startMs
        DebugTraceStore.recordScan(
            ScreenScanTrace(
                packageName = pkg,
                activityClass = currentActivityClass,
                sceneLabel = scene.label,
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

        // Route ALL updates through VeilTrackThread atomic merge so we NEVER clash with live scroll coords!
        val mergeReq = MergeDiscoveredRequest(
            blockedCandidates = blockedCandidates,
            fallbackAnchorNode = bestFallbackAnchor,
            totalVisibleCount = cards.size,
            clipTopHint = extraction.viewportClipTop,
            clipBottomHint = extraction.viewportClipBottom,
            updateInsets = true,
            headerInsetFromFcTop = computedHeaderInset,
            footerInsetFromFcBottom = computedFooterInset,
            isSettledReconcile = SystemClock.uptimeMillis() >= positionSyncUntilMs
        )
        trackHandler?.post { applyMergeOnTrackThread(mergeReq) }

        if (needLlm.isNotEmpty()) {
            evaluateLlmBatchParallel(needLlm.toList())
        }
    }

    /**
     * 无全局串行锁的并发评估：同时允许多个新屏并发发往 LLM（inFlightKeys 按单卡去重）。
     */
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
            if (immediate.values.any { it.shouldBlock } && BilibiliNodeParser.isTargetPackage(currentPackage)) {
                scheduleFastDiscover(delayMs = 10L)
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
            if (llmVerdicts.isNotEmpty() && BilibiliNodeParser.isTargetPackage(currentPackage)) {
                scheduleFastDiscover(delayMs = 10L)
            }
        }
    }

    /**
     * 浅层极速扫描内层 RecyclerView（运行在独立 VeilDiscoverThread）：
     * - 支持完整双列卡 + 顶部/底部半截入屏卡片 + 全宽精选卡，入屏第一时间命中缓存！
     */
    private fun extractCardsShallowFromRecycler(
        recycler: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int,
        clipTop: Int,
        clipBottom: Int,
        density: Float
    ): List<FastCardResult> {
        val twoCol = ArrayList<FastCardResult>(12)
        val singleCol = ArrayList<FastCardResult>(4)
        val rect = Rect()

        fun inspectCandidate(node: AccessibilityNodeInfo, depth: Int): Boolean {
            val rawId = node.viewIdResourceName?.lowercase().orEmpty()
            val entryId = rawId.substringAfter(":id/", rawId)
            if (entryId.contains("danmaku") || entryId.contains("barrage") || entryId.contains("video_surface") || entryId.contains("media_player")) {
                return false
            }
            try {
                node.getBoundsInScreen(rect)
            } catch (_: Throwable) {
                return false
            }
            if (rect.bottom <= clipTop || rect.top >= clipBottom) return false
            val w = rect.width()
            val h = rect.height()
            if (w < 80 || h < 60) return false

            val isTwo = BilibiliNodeParser.isTwoColCardGeometry(w, h, screenWidth, screenHeight) ||
                (depth <= 2 && BilibiliNodeParser.isClippedTwoColCardGeometry(w, h, rect.top, rect.bottom, clipTop, clipBottom, screenWidth, screenHeight, density))
            val isSpan = BilibiliNodeParser.isSpanningCardGeometry(w, h, screenWidth, screenHeight)

            // Unwrap full-width wrapper containers (row wrappers / ViewPager banner containers) cleanly up to depth 3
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

            if (!isTwo && !isSpan) return false

            val parsed = readCardTextFast(node) ?: return false
            val key = BilibiliNodeParser.buildCardKey(parsed.title, parsed.author)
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
            val item = FastCardResult(snap, node, isTwoCol = isTwo)
            if (isTwo) twoCol.add(item) else singleCol.add(item)
            return true
        }

        val childCount = try {
            recycler.childCount.coerceAtMost(18)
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

        val combined = if (twoCol.isNotEmpty()) {
            val nonOverlappingSpan = singleCol.filter { sc ->
                twoCol.none { tc -> rectsOverlap(sc.snapshot, tc.snapshot, 0.25) }
            }
            twoCol + nonOverlappingSpan
        } else {
            singleCol.filter { sc ->
                val hRatio = sc.snapshot.height.toFloat() / screenHeight.toFloat()
                hRatio >= 0.18f || sc.snapshot.metaText.isNotBlank()
            }
        }

        val dedup = ArrayList<FastCardResult>(combined.size)
        val seenKeys = HashSet<String>(combined.size * 2)
        for (c in combined) {
            if (seenKeys.add(c.snapshot.cardKey) && dedup.none { rectsOverlap(it.snapshot, c.snapshot, 0.35) }) {
                dedup.add(c)
            }
        }
        return dedup
    }

    /**
     * 与 BilibiliNodeParser.collectValidLeafCards 保持 100% 一致的标题优先策略（优先 id/title，支持深度 10），
     * 杜绝全量扫描与极速扫描生成不同 cardKey/cacheKey 导致的缓存误失！
     */
    private fun readCardTextFast(node: AccessibilityNodeInfo): BilibiliNodeParser.ParsedCardText? {
        val tokens = ArrayList<String>(14)
        var preferredTitle: String? = null

        fun collect(n: AccessibilityNodeInfo, depth: Int) {
            if (tokens.size >= 16 || depth > 10) return
            val cls = n.className?.toString().orEmpty()
            if (cls.endsWith("ProgressBar")) return
            val rawId = n.viewIdResourceName?.lowercase().orEmpty()
            val entryId = rawId.substringAfter(":id/", rawId)
            if (entryId.contains("danmaku") || entryId.contains("barrage")) return

            val textStr = n.text?.toString()?.trim().orEmpty()
            if (textStr.isNotEmpty()) {
                tokens.add(textStr)
                if (preferredTitle == null && textStr.length >= 4 && (entryId.contains("title") || entryId.contains("desc"))) {
                    preferredTitle = textStr
                }
            }
            val descStr = n.contentDescription?.toString()?.trim().orEmpty()
            if (descStr.isNotEmpty() && descStr != textStr) {
                tokens.add(descStr)
            }
            if (cls.endsWith("ImageView")) return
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
        return BilibiliNodeParser.parseCardTextsPublic(tokens, preferredTitle = preferredTitle)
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
        try {
            event.source?.let { src ->
                val r = Rect()
                src.getBoundsInScreen(r)
                if (r.width() > 16 && r.height() > 16) {
                    val cx = r.centerX()
                    val cy = r.centerY()
                    val hit = trackedVeilsSnapshot.firstOrNull { card ->
                        !app.pipeline.isUnveiledInSession(card.cardKey) &&
                            cx in (card.boundsLeft - 12)..(card.boundsRight + 12) &&
                            cy in (card.boundsTop - 12)..(card.boundsBottom + 12)
                    }
                    if (hit != null) {
                        lastBlockedClickCardKey = hit.cardKey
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
        val matchedKey = blockedMap.entries.firstOrNull { (key, normTitle) ->
            !app.pipeline.isUnveiledInSession(key) &&
                normTitle.length >= 4 &&
                (joined.contains(normTitle.take(14)) || normTitle.contains(joined.take(14)))
        }?.key

        if (matchedKey != null) {
            lastBlockedClickCardKey = matchedKey
            lastBlockedClickAtMs = SystemClock.uptimeMillis()
        }
    }

    private fun maybeBounceBlockedVideoEntry(playingTitle: String?): Boolean {
        if (!currentSettings.autoExitBlockedVideo) return false
        val now = SystemClock.uptimeMillis()
        if (now - lastAutoBackAtMs < 900L) return false

        var matchedKey: String? = null
        val clickedKey = lastBlockedClickCardKey
        if (clickedKey != null && (now - lastBlockedClickAtMs) < 1700L && !app.pipeline.isUnveiledInSession(clickedKey)) {
            matchedKey = clickedKey
        } else if (!playingTitle.isNullOrBlank()) {
            val normPlaying = normalizeTitle(playingTitle)
            matchedKey = blockedCardTitlesOnScreen.entries.firstOrNull { (key, normTitle) ->
                !app.pipeline.isUnveiledInSession(key) &&
                    normTitle.length >= 5 &&
                    (normPlaying.contains(normTitle.take(12)) || normTitle.contains(normPlaying.take(12)))
            }?.key
        }

        if (matchedKey != null) {
            lastAutoBackAtMs = now
            lastBlockedClickAtMs = 0L
            lastBlockedClickCardKey = null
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

    private fun findBestTargetWindow(): TargetWindowMatch? {
        val (screenW, screenH) = screenSizePx()

        val active = try { rootInActiveWindow } catch (_: Throwable) { null }
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && activePkg.isNotBlank()) {
            if (BilibiliNodeParser.isTargetPackage(activePkg)) {
                val rect = Rect(0, 0, screenW, screenH)
                try {
                    windows?.firstOrNull { it.id == active.windowId }?.getBoundsInScreen(rect)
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
            val allWindows = windows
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
                    if (!BilibiliNodeParser.isTargetPackage(topPkg)) return null
                    val rect = Rect()
                    topmost.getBoundsInScreen(rect)
                    return TargetWindowMatch(topRoot, topmost.id, rect)
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun quickHasPlayerOrCommentMarker(root: AccessibilityNodeInfo): Boolean {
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
                entryId.contains("comment_input")
            ) return true
            val t = n.text?.toString().orEmpty()
            if (t.contains("发条友善的评论") || t.contains("点我发弹幕") || t.contains("弹幕礼仪")) return true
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
