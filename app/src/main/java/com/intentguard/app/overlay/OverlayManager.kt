package com.intentguard.app.overlay

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.intentguard.app.MainActivity
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.platform.AmbientStatusSurface
import com.intentguard.app.service.ServiceStatusBus

/**
 * 净流 · 全局悬浮层调度器（v2.9）：
 * 1. Android 14+ (API 34+) 使用官方 AccessibilityService.attachAccessibilityOverlayToWindow()
 *    + SurfaceControlViewHost 将磨砂遮罩画布直接挂载至 B 站窗口 Surface 层级，
 *    并通过 AttachedSurfaceControl.setTouchableRegion(空区域) 实现 100% 硬件级触摸透传；
 * 2. 仅在每张卡片右下角「长按查看」胶囊处放置极小触摸热区（<7% 面积），
 *    其余 93%+ 卡片面积 100% 原生 120Hz 跟手直滑 B 站，彻底告别「划不动 / 划时不动松手猛跳」；
 * 3. 提供无锁、零 Handler 排队的 120Hz 快速坐标直通接口供 BoundsSync 线程驱动。
 */
class OverlayManager(
    private val context: Context,
    private val onUnveiled: (CardSnapshot, CardVerdict) -> Unit,
    private val onCalibrateAllow: (CardSnapshot, CardVerdict) -> Unit,
    private val onScrollPassthrough: (Float, Float, Float, Float, Long) -> Unit,
    private val onSelectMode: (String) -> Unit,
    private val onTogglePause15m: () -> Unit,
    private val onToggleAutoExitBlocked: () -> Unit,
    private val onRequestRescan: () -> Unit,
    private val onPillPositionSaved: (yFraction: Float, onRight: Boolean) -> Unit
) : AmbientStatusSurface {

    override val surfaceName: String = "ClearStreamGlobalPill"

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var a11yService: AccessibilityService? = null
    private var a11yWm: WindowManager? = null
    private val handler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    @Volatile
    private var veilCanvasView: MultiCardVeilCanvasView? = null
    private var veilCanvasWm: WindowManager? = null
    private var veilCanvasAdded: Boolean = false

    // Android 14+ window-attached SurfaceControlViewHost state
    private var attachedHost: SurfaceControlViewHost? = null
    private var attachedSurfaceControl: SurfaceControl? = null
    private var attachedWindowId: Int = -1
    private var attachedWinW: Int = 0
    private var attachedWinH: Int = 0

    // Tiny corner touch targets ONLY over the bottom-right "长按查看" pills (<7% card area!)
    private val pillTouchGuards = LinkedHashMap<String, Triple<CardTouchGuardView, WindowManager.LayoutParams, WindowManager>>()

    private var pillView: FloatingPillView? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillAddedToWm: Boolean = false
    private var pillDragStartX: Int = 0
    private var pillDragStartY: Int = 0
    private var popoverView: View? = null

    private var latestSettings: GuardSettings = GuardSettings()
    private var lastBlockedEntries: List<Pair<CardSnapshot, CardVerdict>> = emptyList()
    private var lastClipTop: Int = 0
    private var lastClipBottom: Int = 0
    private var inTargetApp: Boolean = false
    private var pillGuardsPausedForScroll: Boolean = false

    // Deduplicate pill Main-Thread posts during rapid tracking
    @Volatile private var lastPillSyncKey: String = ""

    private val restorePillGuardsRunnable = Runnable {
        pillGuardsPausedForScroll = false
        syncPillTouchGuardsNow(lastBlockedEntries, lastClipTop, lastClipBottom)
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun attachAccessibilityService(service: AccessibilityService?) {
        handler.post {
            if (a11yService !== service) {
                clearAllVeilsSync()
                a11yService = service
                a11yWm = service?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            }
        }
    }

    fun screenSizePx(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    fun syncGlobalPill(
        settings: GuardSettings,
        inTarget: Boolean,
        blockedCount: Int
    ) {
        val paused = settings.isCurrentlyPaused()
        val study = settings.isStrictModeActive
        val key = "${settings.guardEnabled}|${settings.floatingPillEnabled}|$paused|$study|$inTarget|$blockedCount"
        if (key == lastPillSyncKey && pillAddedToWm) {
            latestSettings = settings
            inTargetApp = inTarget
            return
        }
        lastPillSyncKey = key
        handler.post {
            latestSettings = settings
            inTargetApp = inTarget
            if (!settings.guardEnabled || !settings.floatingPillEnabled || !canDrawOverlays()) {
                hidePill()
                hidePopover()
                if (!settings.guardEnabled || (!canDrawOverlays() && a11yWm == null)) {
                    clearAllVeilsSync()
                }
                return@post
            }
            ensurePillAttached()
            pillView?.updateStatus(
                paused = paused,
                studyMode = study,
                blockedCount = blockedCount,
                inTargetApp = inTarget
            )
        }
    }

    override fun updateStatus(
        active: Boolean,
        paused: Boolean,
        studyMode: Boolean,
        blockedCount: Int,
        intentLabel: String
    ) {
        syncGlobalPill(
            settings = latestSettings.copy(
                guardEnabled = active,
                studyMode = studyMode,
                currentIntent = intentLabel
            ),
            inTarget = inTargetApp,
            blockedCount = blockedCount
        )
    }

    override fun hide() {
        handler.post {
            clearAllVeilsSync()
            hidePill()
            hidePopover()
        }
    }

    fun refreshBlurBitmaps() {
        veilCanvasView?.refreshBlurBitmaps()
    }

    fun pulseCardHint(cardKey: String) {
        veilCanvasView?.pulseHint(cardKey)
    }

    /**
     * 共享无裁切卡片高度重构器：供 VeilTrackThread 在追踪与合并阶段直接还原贴边卡片完整高度。
     */
    fun reconstructUnclippedBounds(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        cardKey: String,
        isTwoCol: Boolean,
        clipTop: Int,
        clipBottom: Int
    ): VeilMotionEngine.UnclippedRect {
        val canvas = veilCanvasView
        if (canvas != null) {
            return canvas.reconstructUnclippedBounds(
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                cardKey = cardKey,
                isTwoCol = isTwoCol,
                clipTop = clipTop,
                clipBottom = clipBottom
            )
        }
        val rawW = (right - left).coerceAtLeast(0).toFloat()
        val rawH = (bottom - top).coerceAtLeast(0).toFloat()
        val hasClip = clipBottom > clipTop + 80
        val clippedTop = hasClip && top <= clipTop + 12
        val clippedBottom = hasClip && bottom >= clipBottom - 12
        val estH = if (isTwoCol) (rawW * 1.18f).coerceAtLeast(140f * density) else rawH
        return when {
            clippedTop && !clippedBottom && rawH < estH - 8f ->
                VeilMotionEngine.UnclippedRect(left.toFloat(), bottom - estH, right.toFloat(), bottom.toFloat(), true, false)
            clippedBottom && !clippedTop && rawH < estH - 8f ->
                VeilMotionEngine.UnclippedRect(left.toFloat(), top.toFloat(), right.toFloat(), top + estH, false, true)
            else ->
                VeilMotionEngine.UnclippedRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), clippedTop, clippedBottom)
        }
    }

    /**
     * 120Hz 零延迟刚体步进直通接口（由 VeilTrackThread 直接推入，不经过主线程 Handler 排队）。
     */
    fun pushRigidStepFast(
        rigidDy: Float,
        viewportClipTop: Int,
        viewportClipBottom: Int
    ) {
        val canvas = veilCanvasView ?: return
        if (!veilCanvasAdded) return
        lastClipTop = viewportClipTop
        lastClipBottom = viewportClipBottom
        canvas.pushRigidStepFast(
            rigidDy = rigidDy,
            viewportClipTop = viewportClipTop,
            viewportClipBottom = viewportClipBottom
        )
    }

    /**
     * 原子直推帧接口：可直接由 VeilTrackThread 调用，零主线程队列积压；
     * 若画布已挂载则直接原子刷新，未挂载或窗口重建时自动补齐。
     */
    fun pushVeilFrameFast(
        blockedEntries: List<Pair<CardSnapshot, CardVerdict>>,
        settings: GuardSettings,
        viewportClipTop: Int,
        viewportClipBottom: Int,
        isActivelyScrolling: Boolean,
        targetWindowId: Int,
        targetWindowBounds: Rect?,
        allowIndividualCorrection: Boolean = true
    ) {
        val canvas = veilCanvasView
        val hostHealthy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && attachedHost != null) {
            attachedWindowId == targetWindowId &&
                attachedSurfaceControl?.isValid == true &&
                (targetWindowBounds == null || (attachedWinW == targetWindowBounds.width() && attachedWinH == targetWindowBounds.height()))
        } else {
            veilCanvasWm != null
        }

        if (canvas != null && veilCanvasAdded && hostHealthy && !settings.isCurrentlyPaused()) {
            latestSettings = settings
            lastBlockedEntries = blockedEntries
            lastClipTop = viewportClipTop
            lastClipBottom = viewportClipBottom
            // Always update via setFrameAtomic even when empty so exiting cards dissolve smoothly instead of blinking!
            canvas.setFrameAtomic(
                newEntries = blockedEntries,
                intensity = settings.blurIntensity,
                viewportClipTop = viewportClipTop,
                viewportClipBottom = viewportClipBottom,
                modeName = settings.activeMode.name,
                allowIndividualCorrection = allowIndividualCorrection
            )
            if (blockedEntries.isEmpty()) {
                handler.post { removeAllPillTouchGuards() }
                return
            }
            if (!isActivelyScrolling) {
                handler.post {
                    if (!latestSettings.autoExitBlockedVideo) {
                        removeAllPillTouchGuards()
                    } else if (!pillGuardsPausedForScroll && lastBlockedEntries.isNotEmpty()) {
                        syncPillTouchGuardsNow(lastBlockedEntries, lastClipTop, lastClipBottom)
                    }
                }
            }
            return
        }
        renderVeils(
            blockedEntries = blockedEntries,
            settings = settings,
            viewportClipTop = viewportClipTop,
            viewportClipBottom = viewportClipBottom,
            isActivelyScrolling = isActivelyScrolling,
            targetWindowId = targetWindowId,
            targetWindowBounds = targetWindowBounds
        )
    }

    /**
     * 滚动期间只暂时隐藏居中长按触控热区，视觉遮罩层保持紧贴附着，停稳 280ms 后再静默恢复。
     */
    fun pausePillGuardsForScroll(durationMs: Long = 280L) {
        handler.post {
            if (!pillGuardsPausedForScroll) {
                pillGuardsPausedForScroll = true
                removeAllPillTouchGuards()
            }
            handler.removeCallbacks(restorePillGuardsRunnable)
            handler.postDelayed(restorePillGuardsRunnable, durationMs)
        }
    }

    fun renderVeils(
        blockedEntries: List<Pair<CardSnapshot, CardVerdict>>,
        settings: GuardSettings,
        viewportClipTop: Int = 0,
        viewportClipBottom: Int = 0,
        isActivelyScrolling: Boolean = false,
        targetWindowId: Int = -1,
        targetWindowBounds: Rect? = null
    ) {
        handler.post {
            latestSettings = settings
            lastBlockedEntries = blockedEntries
            lastClipTop = viewportClipTop
            lastClipBottom = viewportClipBottom

            if ((!canDrawOverlays() && a11yWm == null) || settings.isCurrentlyPaused()) {
                clearAllVeilsSync()
                return@post
            }

            if (blockedEntries.isEmpty()) {
                // Keep SurfaceControlViewHost warm while in Bilibili to eliminate recreate flicker!
                veilCanvasView?.setFrameAtomic(
                    newEntries = emptyList(),
                    intensity = settings.blurIntensity,
                    viewportClipTop = viewportClipTop,
                    viewportClipBottom = viewportClipBottom,
                    modeName = settings.activeMode.name
                )
                removeAllPillTouchGuards()
                return@post
            }

            ensureVeilCanvasAttached(targetWindowId, targetWindowBounds)
            veilCanvasView?.updateEntries(
                newEntries = blockedEntries,
                intensity = settings.blurIntensity,
                viewportClipTop = viewportClipTop,
                viewportClipBottom = viewportClipBottom,
                modeName = settings.activeMode.name
            )

            if (isActivelyScrolling) {
                if (!pillGuardsPausedForScroll) {
                    pillGuardsPausedForScroll = true
                    removeAllPillTouchGuards()
                }
                handler.removeCallbacks(restorePillGuardsRunnable)
                handler.postDelayed(restorePillGuardsRunnable, 280L)
            } else if (!pillGuardsPausedForScroll) {
                syncPillTouchGuardsNow(blockedEntries, viewportClipTop, viewportClipBottom)
            }
        }
    }

    fun clearAllVeils() {
        handler.post { clearAllVeilsSync() }
    }

    private fun clearAllVeilsSync() {
        handler.removeCallbacks(restorePillGuardsRunnable)
        pillGuardsPausedForScroll = false
        lastBlockedEntries = emptyList()
        detachVeilCanvasSync()
        removeAllPillTouchGuards()
    }

    private fun detachVeilCanvasSync() {
        veilCanvasView?.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            attachedSurfaceControl?.let { sc ->
                try {
                    if (sc.isValid) {
                        SurfaceControl.Transaction().reparent(sc, null).apply()
                    }
                } catch (_: Throwable) {
                }
            }
            attachedHost?.let { host ->
                try {
                    host.release()
                } catch (_: Throwable) {
                }
            }
            attachedSurfaceControl = null
            attachedHost = null
            attachedWindowId = -1
            attachedWinW = 0
            attachedWinH = 0
        }
        veilCanvasWm?.let { ownerWm ->
            veilCanvasView?.let { v -> safeRemove(v, ownerWm) }
        }
        veilCanvasView = null
        veilCanvasWm = null
        veilCanvasAdded = false
    }

    private fun ensureVeilCanvasAttached(targetWindowId: Int, targetWindowBounds: Rect?) {
        val (screenW, screenH) = screenSizePx()
        val winRect = targetWindowBounds?.takeIf { it.width() > 200 && it.height() > 200 }
            ?: Rect(0, 0, screenW, screenH)

        // Preferred API 34+ path: attachAccessibilityOverlayToWindow() via SurfaceControlViewHost!
        val service = a11yService
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            service != null &&
            targetWindowId >= 0
        ) {
            if (veilCanvasAdded &&
                attachedHost != null &&
                attachedWindowId == targetWindowId &&
                attachedWinW == winRect.width() &&
                attachedWinH == winRect.height() &&
                veilCanvasView != null
            ) {
                return
            }

            detachVeilCanvasSync()
            try {
                val dm = service.getSystemService(DisplayManager::class.java)
                val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                if (display != null) {
                    val host = SurfaceControlViewHost(service, display, Binder())
                    val canvasView = MultiCardVeilCanvasView(service).apply {
                        setWindowOrigin(winRect.left, winRect.top, explicit = true)
                    }
                    host.setView(canvasView, winRect.width(), winRect.height())
                    val surfacePkg = host.surfacePackage
                    val sc = surfacePkg?.surfaceControl
                    if (sc != null && sc.isValid) {
                        service.attachAccessibilityOverlayToWindow(targetWindowId, sc)
                        SurfaceControl.Transaction().setVisibility(sc, true).apply()
                        canvasView.enforceEmptyTouchableRegion()
                        attachedHost = host
                        attachedSurfaceControl = sc
                        attachedWindowId = targetWindowId
                        attachedWinW = winRect.width()
                        attachedWinH = winRect.height()
                        veilCanvasView = canvasView
                        veilCanvasWm = null
                        veilCanvasAdded = true
                        return
                    } else {
                        host.release()
                    }
                }
            } catch (_: Throwable) {
                detachVeilCanvasSync()
            }
        }

        // Clean fallback for API 26-33 or if window attachment unavailable: TYPE_ACCESSIBILITY_OVERLAY
        val targetWm = a11yWm ?: wm
        val targetType = if (a11yWm != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val targetAlpha = if (a11yWm != null) 1.0f else 0.79f

        if (veilCanvasAdded && veilCanvasView != null && veilCanvasWm === targetWm && attachedHost == null) return
        detachVeilCanvasSync()

        val canvasView = MultiCardVeilCanvasView(a11yService ?: context).apply {
            setWindowOrigin(0, 0, explicit = false)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            targetType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = targetAlpha
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (safeAdd(canvasView, params, targetWm)) {
            veilCanvasView = canvasView
            veilCanvasWm = targetWm
            veilCanvasAdded = true
        }
    }

    /**
     * 仅在每张卡片右下角「长按查看」胶囊处放置极小触摸热区（~86dp×34dp）：
     * - 其余 93%+ 卡片面积零触摸拦截，手指在遮挡区域任意上下滑动都是 100% 原生 120Hz 跟手体验；
     * - 长按右下角「长按查看」即可平滑融化磨砂并解锁该视频。
     */
    private fun syncPillTouchGuardsNow(
        entries: List<Pair<CardSnapshot, CardVerdict>>,
        clipTop: Int,
        clipBottom: Int
    ) {
        val canvas = veilCanvasView
        // When autoExitBlockedVideo is OFF, ZERO touch guards are attached (100% full native passthrough!)
        if (canvas == null ||
            !latestSettings.autoExitBlockedVideo ||
            (!canDrawOverlays() && a11yWm == null) ||
            latestSettings.isCurrentlyPaused()
        ) {
            removeAllPillTouchGuards()
            return
        }

        val targetWm = a11yWm ?: wm
        val targetType = if (a11yWm != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

        val desiredKeys = HashSet<String>(entries.size)
        for ((card, verdict) in entries) {
            val pillRect = canvas.computeCenterHoldRect(card)
            if (clipBottom > clipTop && (pillRect.bottom <= clipTop || pillRect.top >= clipBottom)) continue
            val visTop = if (clipBottom > clipTop) pillRect.top.coerceAtLeast(clipTop) else pillRect.top
            val visBottom = if (clipBottom > clipTop) pillRect.bottom.coerceAtMost(clipBottom) else pillRect.bottom
            val w = pillRect.width()
            val h = (visBottom - visTop).coerceAtLeast(0)
            if (w < (44 * density).toInt() || h < (26 * density).toInt()) continue

            desiredKeys.add(card.cardKey)
            val adjX = pillRect.left
            val adjY = visTop

            val existing = pillTouchGuards[card.cardKey]
            if (existing != null && existing.third === targetWm) {
                val (view, params, ownerWm) = existing
                view.updateMeta(card, verdict, latestSettings.holdToUnveilMs)
                if (kotlin.math.abs(params.x - adjX) >= 4 ||
                    kotlin.math.abs(params.y - adjY) >= 4 ||
                    kotlin.math.abs(params.width - w) >= 4 ||
                    kotlin.math.abs(params.height - h) >= 4
                ) {
                    params.x = adjX
                    params.y = adjY
                    params.width = w
                    params.height = h
                    safeUpdateLayout(view, params, ownerWm)
                }
            } else {
                if (existing != null) removeSinglePillGuard(card.cardKey)
                val guardView = CardTouchGuardView(
                    context = a11yService ?: context,
                    card = card,
                    verdict = verdict,
                    holdDurationMs = latestSettings.holdToUnveilMs,
                    onTapBlocked = { key -> veilCanvasView?.pulseHint(key) },
                    onHoldProgress = { key, progress -> veilCanvasView?.setHoldProgress(key, progress) },
                    onUnveiled = { c, v ->
                        removeSinglePillGuard(c.cardKey)
                        val remaining = lastBlockedEntries.filter { it.first.cardKey != c.cardKey }
                        lastBlockedEntries = remaining
                        veilCanvasView?.updateEntries(
                            remaining,
                            latestSettings.blurIntensity,
                            lastClipTop,
                            lastClipBottom,
                            latestSettings.activeMode.name
                        )
                        onUnveiled(c, v)
                    },
                    onDragStartFadeOut = {
                        // Keep veils attached during scroll; just drop corner pill touch guard immediately
                    },
                    onSwipeRelease = { sx, sy, ex, ey, durMs ->
                        pillGuardsPausedForScroll = true
                        removeAllPillTouchGuards()
                        handler.removeCallbacks(restorePillGuardsRunnable)
                        handler.postDelayed({
                            onScrollPassthrough(sx, sy, ex, ey, durMs)
                        }, 36L)
                        handler.postDelayed(restorePillGuardsRunnable, 680L)
                    }
                )
                val params = WindowManager.LayoutParams(
                    w,
                    h,
                    targetType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = adjX
                    y = adjY
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                if (safeAdd(guardView, params, targetWm)) {
                    pillTouchGuards[card.cardKey] = Triple(guardView, params, targetWm)
                }
            }
        }

        val toRemove = pillTouchGuards.keys.filter { it !in desiredKeys }
        for (k in toRemove) {
            removeSinglePillGuard(k)
        }
    }

    private fun removeSinglePillGuard(key: String) {
        pillTouchGuards.remove(key)?.let { (v, _, ownerWm) -> safeRemove(v, ownerWm) }
    }

    private fun removeAllPillTouchGuards() {
        pillTouchGuards.values.forEach { (v, _, ownerWm) -> safeRemove(v, ownerWm) }
        pillTouchGuards.clear()
    }

    private fun ensurePillAttached() {
        if (pillAddedToWm && pillView != null) return
        pillView?.let { safeRemove(it) }
        pillView = null
        pillParams = null
        pillAddedToWm = false

        val (screenW, screenH) = screenSizePx()
        val view = FloatingPillView(
            context = context,
            onTap = { togglePopover() },
            onDragStart = {
                val p = pillParams
                if (p != null) {
                    pillDragStartX = p.x
                    pillDragStartY = p.y
                }
            },
            onDragDelta = { dx, dy ->
                val p = pillParams ?: return@FloatingPillView
                val v = pillView ?: return@FloatingPillView
                val maxX = (screenW - viewWidthOrDefault()).coerceAtLeast(0)
                val minY = (48 * density).toInt()
                val maxY = (screenH - (96 * density).toInt()).coerceAtLeast(minY + 100)
                p.x = (pillDragStartX + dx.toInt()).coerceIn(0, maxX)
                p.y = (pillDragStartY + dy.toInt()).coerceIn(minY, maxY)
                safeUpdateLayout(v, p)
            },
            onDragEnd = { _, _ ->
                val p = pillParams ?: return@FloatingPillView
                val onRight = (p.x + viewWidthOrDefault() / 2) >= screenW / 2
                val targetX = if (onRight) {
                    (screenW - viewWidthOrDefault() - (10f * density).toInt()).coerceAtLeast(0)
                } else {
                    (10f * density).toInt()
                }
                val startX = p.x
                ValueAnimator.ofInt(startX, targetX).apply {
                    duration = 200L
                    interpolator = OvershootInterpolator(1.04f)
                    addUpdateListener { anim ->
                        p.x = anim.animatedValue as Int
                        pillView?.let { safeUpdateLayout(it, p) }
                    }
                    start()
                }
                val yFrac = (p.y / screenH.toFloat()).coerceIn(0.08f, 0.85f)
                onPillPositionSaved(yFrac, onRight)
            }
        )

        val estimatedW = (76f * density).toInt()
        val initialX = if (latestSettings.pillOnRight) {
            (screenW - estimatedW - (10f * density).toInt()).coerceAtLeast(0)
        } else {
            (10f * density).toInt()
        }
        val initialY = (screenH * latestSettings.pillYFraction).toInt().coerceAtLeast((56f * density).toInt())

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

        view.alpha = 0f
        view.scaleX = 0.88f
        view.scaleY = 0.88f
        if (safeAdd(view, params)) {
            pillView = view
            pillParams = params
            pillAddedToWm = true
            ServiceStatusBus.update { it.copy(pillAttached = true, lastError = "") }
            view.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(200L)
                .setInterpolator(OvershootInterpolator(1.25f))
                .start()
        }
    }

    private fun viewWidthOrDefault(): Int {
        val w = pillView?.width ?: 0
        return if (w > 0) w else (76f * density).toInt()
    }

    private fun hidePill() {
        lastPillSyncKey = ""
        pillView?.let { safeRemove(it) }
        pillView = null
        pillParams = null
        pillAddedToWm = false
        ServiceStatusBus.update { it.copy(pillAttached = false) }
    }

    private fun togglePopover() {
        if (popoverView != null) hidePopover() else showPopover()
    }

    private fun showPopover() {
        if (!canDrawOverlays()) return
        hidePopover()

        val (screenW, screenH) = screenSizePx()
        val cardW = (screenW * 0.78f).toInt().coerceAtMost((284f * density).toInt())
        val status = ServiceStatusBus.status.value

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 14f * density
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.argb(248, 255, 255, 255))
                setStroke((0.6f * density).toInt().coerceAtLeast(1), Color.argb(24, 0, 0, 0))
            }
            setPadding(0, (6f * density).toInt(), 0, (6f * density).toInt())
        }

        val statusText = when {
            !status.isConnected -> "无障碍未开启"
            inTargetApp -> "${latestSettings.activeMode.name} · 识别 ${status.detectedCardsCount} · 遮挡 ${status.activeBlockedCount}"
            else -> "当前模式：${latestSettings.activeMode.name}"
        }
        root.addView(TextView(context).apply {
            text = statusText
            setTextColor(Color.rgb(110, 110, 115))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            fontFeatureSettings = "tnum"
            setPadding((16f * density).toInt(), (8f * density).toInt(), (16f * density).toInt(), (8f * density).toInt())
        })
        root.addView(menuDivider())

        latestSettings.modes.take(5).forEach { mode ->
            val isCurrent = mode.id == latestSettings.activeModeId
            val label = if (isCurrent) "✓ ${mode.name}" else mode.name
            root.addView(menuRow(label, highlight = isCurrent) {
                Haptics.toggle(context)
                onSelectMode(mode.id)
                hidePopover()
            })
        }
        root.addView(menuDivider())

        root.addView(menuRow(if (latestSettings.isCurrentlyPaused()) "恢复过滤" else "暂停 15 分钟") {
            Haptics.toggle(context)
            onTogglePause15m()
            hidePopover()
        })
        root.addView(
            menuRow(
                label = if (latestSettings.autoExitBlockedVideo) "点开强制退出：开" else "点开强制退出：关",
                highlight = latestSettings.autoExitBlockedVideo
            ) {
                Haptics.toggle(context)
                onToggleAutoExitBlocked()
                hidePopover()
            }
        )
        root.addView(menuRow("重新扫描屏幕") {
            Haptics.tick(context)
            onRequestRescan()
            hidePopover()
        })

        if (lastBlockedEntries.isNotEmpty()) {
            root.addView(menuDivider())
            val scroll = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (126f * density).toInt().coerceAtMost((lastBlockedEntries.size * 44f * density).toInt())
                )
            }
            val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            lastBlockedEntries.take(5).forEach { (card, verdict) ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((16f * density).toInt(), (7f * density).toInt(), (16f * density).toInt(), (7f * density).toInt())
                }
                row.addView(TextView(context).apply {
                    text = card.title
                    setTextColor(Color.rgb(28, 28, 30))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(context).apply {
                    text = "放行"
                    setTextColor(Color.rgb(0, 122, 255))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding((12f * density).toInt(), 0, 0, 0)
                    setOnClickListener {
                        Haptics.unveilSuccess(context)
                        removeSinglePillGuard(card.cardKey)
                        onCalibrateAllow(card, verdict)
                        hidePopover()
                    }
                })
                listCol.addView(row)
            }
            scroll.addView(listCol)
            root.addView(scroll)
        }

        root.addView(menuDivider())
        if (latestSettings.debugModeEnabled) {
            root.addView(menuRow("打开调试检视器", highlight = true) {
                hidePopover()
                context.startActivity(
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(MainActivity.EXTRA_OPEN_DEBUG, true)
                    }
                )
            })
        }
        root.addView(menuRow("打开净流") {
            hidePopover()
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        })
        root.addView(menuRow("收起菜单", muted = true) { hidePopover() })

        val pillY = pillParams?.y ?: (screenH * 0.24f).toInt()
        val popoverY = if (pillY > screenH * 0.56f) {
            (pillY - (240f * density).toInt()).coerceAtLeast((56f * density).toInt())
        } else {
            pillY + (44f * density).toInt()
        }

        val params = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = popoverY
        }

        root.alpha = 0f
        root.scaleX = 0.96f
        root.scaleY = 0.96f
        if (safeAdd(root, params)) {
            popoverView = root
            root.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()
        }
    }

    private fun menuDivider(): View = View(context).apply {
        setBackgroundColor(Color.rgb(229, 229, 234))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (0.6f * density).toInt().coerceAtLeast(1)
        )
    }

    private fun menuRow(
        label: String,
        highlight: Boolean = false,
        muted: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(
            when {
                highlight -> Color.rgb(0, 122, 255)
                muted -> Color.rgb(142, 142, 147)
                else -> Color.rgb(28, 28, 30)
            }
        )
        setPadding((16f * density).toInt(), (11f * density).toInt(), (16f * density).toInt(), (11f * density).toInt())
        setOnClickListener { onClick() }
    }

    private fun hidePopover() {
        popoverView?.let { safeRemove(it) }
        popoverView = null
    }

    private fun safeAdd(view: View, params: WindowManager.LayoutParams, targetWm: WindowManager = wm): Boolean = try {
        targetWm.addView(view, params)
        true
    } catch (t: Throwable) {
        ServiceStatusBus.update { it.copy(lastError = t.message ?: "悬浮层创建失败") }
        false
    }

    private fun safeUpdateLayout(view: View, params: WindowManager.LayoutParams, targetWm: WindowManager = wm) {
        try {
            targetWm.updateViewLayout(view, params)
        } catch (_: Throwable) {
        }
    }

    private fun safeRemove(view: View, targetWm: WindowManager = wm) {
        try {
            targetWm.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }
}
