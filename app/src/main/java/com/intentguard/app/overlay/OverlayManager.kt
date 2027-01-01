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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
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
 * 净流 · 全局悬浮层调度器（v4.9）：
 * 1. 遮罩画布使用全屏 Display 坐标系受信 TYPE_ACCESSIBILITY_OVERLAY（FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS），
 *    与 AccessibilityNodeInfo.getBoundsInScreen() 严格 1:1 像素对齐，彻底根治 B 站竖屏简介弹窗/过渡动画中
 *    attachAccessibilityOverlayToWindow 造成的 (-111px, -120px) 全局偏移与页面切换闪烁！
 * 2. 100% 硬件级全屏触摸透传（零卡片触摸拦截热区），原 App 保持原生 120Hz 跟手滑动；
 * 3. 悬浮胶囊与弹出菜单在无障碍连接时同样运行于受信无障碍图层且始终排在遮罩画布之上，永不被遮罩盖住；
 * 4. 遮罩窗口在停用时以 View.GONE 静默保活，零窗口重建抖动，零后台绘制开销。
 */
class OverlayManager(
    private val context: Context,
    private val onUnveiled: (CardSnapshot, CardVerdict) -> Unit,
    private val onCalibrateAllow: (CardSnapshot, CardVerdict) -> Unit,
    private val onScrollPassthrough: (Float, Float, Float, Float, Long) -> Unit,
    private val onSelectMode: (String) -> Unit,
    private val onTogglePause15m: () -> Unit,
    private val onToggleAutoExitBlocked: () -> Unit,
    private val onToggleGentleDriftReminder: () -> Unit = {},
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
    @Volatile
    private var veilCanvasAdded: Boolean = false

    private var pillView: FloatingPillView? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillOwnerWm: WindowManager? = null
    private var pillAddedToWm: Boolean = false
    private var pillDragStartX: Int = 0
    private var pillDragStartY: Int = 0

    private var popoverView: View? = null
    private var popoverOwnerWm: WindowManager? = null

    // Gentle side whisper reminder for 20s cross-app focus drift (stays visible until manually tapped to close)
    private var driftWhisperView: TextView? = null
    private var driftWhisperParams: WindowManager.LayoutParams? = null
    private var driftWhisperOwnerWm: WindowManager? = null

    private var latestSettings: GuardSettings = GuardSettings()
    private var lastBlockedEntries: List<Pair<CardSnapshot, CardVerdict>> = emptyList()
    private var lastClipTop: Int = 0
    private var lastClipBottom: Int = 0
    private var inTargetApp: Boolean = false

    @Volatile private var lastPillSyncKey: String = ""

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun attachAccessibilityService(service: AccessibilityService?) {
        handler.post {
            if (a11yService !== service) {
                detachVeilCanvasSync()
                val hadPill = pillAddedToWm
                if (hadPill) hidePill()
                hidePopover()
                a11yService = service
                a11yWm = service?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                if (hadPill && latestSettings.guardEnabled && latestSettings.floatingPillEnabled) {
                    ensurePillAttached(animateIn = false)
                }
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
            val canAttachPill = a11yWm != null || canDrawOverlays()
            if (!settings.guardEnabled || !settings.floatingPillEnabled || !canAttachPill) {
                hidePill()
                hidePopover()
                if (!settings.guardEnabled || !canAttachPill) {
                    clearAllVeilsSync()
                }
                return@post
            }
            ensurePillAttached(animateIn = !pillAddedToWm)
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
            detachVeilCanvasSync()
            hidePill()
            hidePopover()
            hideFocusDriftReminderSync()
        }
    }

    /**
     * 专注模式偏离 >20s 时的温和侧边纯文字轻提醒：
     * 直接在悬浮胶囊旁滑出一行柔和文字（无卡片、无边框按钮干扰），不手动轻点关闭则会一直保持显示；
     * 轻点关闭后暂缓当前应用 10 分钟。
     */
    fun showFocusDriftReminder(
        modeName: String,
        appLabel: String,
        reason: String,
        driftedSeconds: Int,
        onSnoozeApp: () -> Unit
    ) {
        handler.post {
            val targetWm = a11yWm ?: wm
            val targetType = if (a11yWm != null) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            }
            if (a11yWm == null && !canDrawOverlays()) return@post

            val whisperText = if (modeName.isNotBlank()) {
                "似乎偏离「$modeName」已 ${driftedSeconds}s  ×"
            } else {
                "似乎偏离当前专注已 ${driftedSeconds}s  ×"
            }

            // If already visible, update text and dismiss callback in-place without blinking!
            val existing = driftWhisperView
            if (existing != null && driftWhisperOwnerWm === targetWm) {
                existing.text = whisperText
                existing.setOnClickListener {
                    Haptics.tick(context)
                    onSnoozeApp()
                    hideFocusDriftReminderSync()
                }
                repositionDriftWhisperBesidePill()
                return@post
            }

            hideFocusDriftReminderSync()
            val (screenW, screenH) = screenSizePx()
            val hostCtx = a11yService ?: context
            val pillW = viewWidthOrDefault()
            val curPillParams = pillParams
            val onRight = curPillParams?.let { (it.x + pillW / 2) >= screenW / 2 } ?: latestSettings.pillOnRight

            val tv = TextView(hostCtx).apply {
                text = whisperText
                setTextColor(Color.rgb(30, 41, 59))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                isSingleLine = true
                // Subtle soft white halo so plain text stays crisp over both light and dark apps without any card!
                setShadowLayer(4.5f * density, 0f, 0.5f * density, Color.argb(235, 255, 255, 255))
                setPadding(
                    (6f * density).toInt(),
                    (4f * density).toInt(),
                    (6f * density).toInt(),
                    (4f * density).toInt()
                )
                setOnClickListener {
                    Haptics.tick(context)
                    onSnoozeApp()
                    hideFocusDriftReminderSync()
                }
            }

            val pillY = curPillParams?.y ?: (screenH * latestSettings.pillYFraction).toInt().coerceAtLeast((56f * density).toInt())
            val pillH = (pillView?.height ?: 0).takeIf { it > 0 } ?: (30f * density).toInt()
            val yPos = (pillY + (pillH - (24f * density).toInt()) / 2).coerceIn(
                (52f * density).toInt(),
                (screenH - (84f * density).toInt()).coerceAtLeast((60f * density).toInt())
            )
            // Anchor right beside the floating pill's actual screen position (inner side, 8dp gap)
            val gapPx = (8f * density).toInt()
            val sideOffset = if (pillAddedToWm && curPillParams != null) {
                if (onRight) {
                    ((screenW - curPillParams.x) + gapPx).coerceIn(pillW + gapPx, screenW / 2)
                } else {
                    (curPillParams.x + pillW + gapPx).coerceIn(pillW + gapPx, screenW / 2)
                }
            } else {
                (14f * density).toInt()
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                targetType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = if (onRight) (Gravity.TOP or Gravity.END) else (Gravity.TOP or Gravity.START)
                x = sideOffset
                y = yPos
            }

            val slideFrom = if (onRight) 14f * density else -14f * density
            tv.alpha = 0f
            tv.translationX = slideFrom
            if (safeAdd(tv, params, targetWm)) {
                driftWhisperView = tv
                driftWhisperParams = params
                driftWhisperOwnerWm = targetWm
                Haptics.tick(context)
                tv.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setDuration(240L)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .start()
            }
        }
    }

    private fun repositionDriftWhisperBesidePill() {
        val tv = driftWhisperView ?: return
        val wp = driftWhisperParams ?: return
        val owner = driftWhisperOwnerWm ?: return
        val (screenW, screenH) = screenSizePx()
        val pillW = viewWidthOrDefault()
        val curPillParams = pillParams
        val onRight = curPillParams?.let { (it.x + pillW / 2) >= screenW / 2 } ?: latestSettings.pillOnRight
        val pillY = curPillParams?.y ?: (screenH * latestSettings.pillYFraction).toInt().coerceAtLeast((56f * density).toInt())
        val pillH = (pillView?.height ?: 0).takeIf { it > 0 } ?: (30f * density).toInt()
        val gapPx = (8f * density).toInt()
        wp.gravity = if (onRight) (Gravity.TOP or Gravity.END) else (Gravity.TOP or Gravity.START)
        wp.x = if (pillAddedToWm && curPillParams != null) {
            if (onRight) {
                ((screenW - curPillParams.x) + gapPx).coerceIn(pillW + gapPx, screenW / 2)
            } else {
                (curPillParams.x + pillW + gapPx).coerceIn(pillW + gapPx, screenW / 2)
            }
        } else {
            (14f * density).toInt()
        }
        wp.y = (pillY + (pillH - (24f * density).toInt()) / 2).coerceIn(
            (52f * density).toInt(),
            (screenH - (84f * density).toInt()).coerceAtLeast((60f * density).toInt())
        )
        safeUpdateLayout(tv, wp, owner)
    }

    fun hideFocusDriftReminder() {
        handler.post { hideFocusDriftReminderSync() }
    }

    private fun hideFocusDriftReminderSync() {
        driftWhisperView?.let { v -> safeRemove(v, driftWhisperOwnerWm ?: wm) }
        driftWhisperView = null
        driftWhisperParams = null
        driftWhisperOwnerWm = null
    }

    fun refreshBlurBitmaps() {
        veilCanvasView?.refreshBlurBitmaps()
    }

    fun pulseCardHint(cardKey: String) {
        veilCanvasView?.pulseHint(cardKey)
    }

    fun resetSceneHeightMemory() {
        veilCanvasView?.resetHeightMemory()
    }

    fun hasKnownCanonicalHeight(cardKey: String): Boolean =
        veilCanvasView?.hasKnownCanonicalHeight(cardKey) == true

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
        clipBottom: Int,
        recyclerClipTop: Int = clipTop,
        recyclerClipBottom: Int = clipBottom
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
                clipBottom = clipBottom,
                recyclerClipTop = recyclerClipTop,
                recyclerClipBottom = recyclerClipBottom
            )
        }
        val rawW = (right - left).coerceAtLeast(0).toFloat()
        val rawH = (bottom - top).coerceAtLeast(0).toFloat()
        val effTop = if (recyclerClipBottom > recyclerClipTop + 80) recyclerClipTop else clipTop
        val effBottom = if (recyclerClipBottom > recyclerClipTop + 80) recyclerClipBottom else clipBottom
        val hasClip = effBottom > effTop + 80
        val clippedTop = hasClip && top <= effTop + 12
        val clippedBottom = hasClip && bottom >= effBottom - 12
        val estH = if (isTwoCol) (rawW * 1.18f).coerceAtLeast(140f * density) else rawH
        return when {
            clippedTop && !clippedBottom && rawH < estH - 6f ->
                VeilMotionEngine.UnclippedRect(left.toFloat(), bottom - estH, right.toFloat(), bottom.toFloat(), true, false)
            clippedBottom && !clippedTop && rawH < estH - 6f ->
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
     * 零延迟瞬清遮罩（用于页面跳转、切换 App、拉下通知栏）：
     * 同步清空物理引擎并立即触发重绘，杜绝旧页面遮罩在过渡动画上残留 150ms！
     */
    fun hideVeilsImmediate() {
        veilCanvasView?.clear()
        handler.post {
            lastBlockedEntries = emptyList()
            veilCanvasView?.let { v ->
                v.clear()
                if (v.visibility != View.GONE) v.visibility = View.GONE
            }
        }
    }

    /**
     * 原子直推帧接口：可直接由 VeilTrackThread 调用，零主线程队列积压；
     * 若画布已挂载且可见则直接原子刷新，未挂载或隐藏时自动补齐。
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
        val (screenW, _) = screenSizePx()
        val (winL, winR) = computeHorizontalWindowClip(targetWindowBounds, screenW)

        if (canvas != null && veilCanvasAdded && !settings.isCurrentlyPaused()) {
            latestSettings = settings
            lastBlockedEntries = blockedEntries
            lastClipTop = viewportClipTop
            lastClipBottom = viewportClipBottom
            if (blockedEntries.isNotEmpty() && canvas.visibility != View.VISIBLE) {
                handler.post {
                    veilCanvasView?.visibility = View.VISIBLE
                }
            }
            canvas.setFrameAtomic(
                newEntries = blockedEntries,
                intensity = settings.blurIntensity,
                viewportClipTop = viewportClipTop,
                viewportClipBottom = viewportClipBottom,
                modeName = settings.activeMode.name,
                allowIndividualCorrection = allowIndividualCorrection,
                isActivelyScrolling = isActivelyScrolling,
                windowClipLeft = winL,
                windowClipRight = winR
            )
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

    fun pausePillGuardsForScroll(durationMs: Long = 280L) {
        // 100% hardware touch passthrough — no per-card touch guards exist anymore.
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

            val (screenW, _) = screenSizePx()
            val (winL, winR) = computeHorizontalWindowClip(targetWindowBounds, screenW)

            if (blockedEntries.isEmpty()) {
                veilCanvasView?.setFrameAtomic(
                    newEntries = emptyList(),
                    intensity = settings.blurIntensity,
                    viewportClipTop = viewportClipTop,
                    viewportClipBottom = viewportClipBottom,
                    modeName = settings.activeMode.name,
                    isActivelyScrolling = isActivelyScrolling,
                    windowClipLeft = winL,
                    windowClipRight = winR
                )
                return@post
            }

            ensureVeilCanvasAttached()
            veilCanvasView?.let { v ->
                if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
                v.updateEntries(
                    newEntries = blockedEntries,
                    intensity = settings.blurIntensity,
                    viewportClipTop = viewportClipTop,
                    viewportClipBottom = viewportClipBottom,
                    modeName = settings.activeMode.name,
                    isActivelyScrolling = isActivelyScrolling,
                    windowClipLeft = winL,
                    windowClipRight = winR
                )
            }
        }
    }

    fun clearAllVeils() {
        hideVeilsImmediate()
    }

    private fun clearAllVeilsSync() {
        lastBlockedEntries = emptyList()
        veilCanvasView?.let { v ->
            v.clear()
            if (v.visibility != View.GONE) v.visibility = View.GONE
        }
    }

    private fun detachVeilCanvasSync() {
        veilCanvasView?.clear()
        veilCanvasWm?.let { ownerWm ->
            veilCanvasView?.let { v -> safeRemove(v, ownerWm) }
        }
        veilCanvasView = null
        veilCanvasWm = null
        veilCanvasAdded = false
    }

    private fun computeHorizontalWindowClip(bounds: Rect?, screenW: Int): Pair<Int, Int> {
        if (bounds == null || screenW <= 0) return 0 to 0
        // Only apply horizontal clip when target app is genuinely narrower than display (split-screen / freeform),
        // NEVER on transient animation bounds that are almost full width!
        val isSplitOrFreeform = bounds.width() in 260..(screenW * 0.90f).toInt()
        return if (isSplitOrFreeform) {
            bounds.left.coerceAtLeast(0) to bounds.right.coerceAtMost(screenW)
        } else {
            0 to 0
        }
    }

    /**
     * 挂载全屏 Display 坐标系受信遮罩画布（零原点偏差 + 零窗口切换重建闪烁）。
     * 若悬浮胶囊已提前挂载在同一 WindowManager，则同步将其提层至遮罩上方。
     */
    private fun ensureVeilCanvasAttached() {
        val targetWm = a11yWm ?: wm
        val targetType = if (a11yWm != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val targetAlpha = if (a11yWm != null) 1.0f else 0.79f

        if (veilCanvasAdded && veilCanvasView != null && veilCanvasWm === targetWm) return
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
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = targetAlpha
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }
        if (safeAdd(canvasView, params, targetWm)) {
            veilCanvasView = canvasView
            veilCanvasWm = targetWm
            veilCanvasAdded = true
            // Guarantee FloatingPillView & Popover always remain ABOVE VeilCanvas in WindowManager z-order!
            if (pillAddedToWm && pillOwnerWm === targetWm) {
                reElevatePillAboveVeil()
            }
        }
    }

    private fun reElevatePillAboveVeil() {
        val v = pillView ?: return
        val p = pillParams ?: return
        val owner = pillOwnerWm ?: return
        safeRemove(v, owner)
        if (!safeAdd(v, p, owner)) {
            pillView = null
            pillParams = null
            pillOwnerWm = null
            pillAddedToWm = false
        }
    }

    private fun ensurePillAttached(animateIn: Boolean = true) {
        val targetWm = a11yWm ?: wm
        val targetType = if (a11yWm != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        if (pillAddedToWm && pillView != null && pillOwnerWm === targetWm) return
        hidePill()

        val (screenW, screenH) = screenSizePx()
        val view = FloatingPillView(
            context = a11yService ?: context,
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
                val owner = pillOwnerWm ?: return@FloatingPillView
                val maxX = (screenW - viewWidthOrDefault()).coerceAtLeast(0)
                val minY = (48 * density).toInt()
                val maxY = (screenH - (96 * density).toInt()).coerceAtLeast(minY + 100)
                p.x = (pillDragStartX + dx.toInt()).coerceIn(0, maxX)
                p.y = (pillDragStartY + dy.toInt()).coerceIn(minY, maxY)
                safeUpdateLayout(v, p, owner)
                repositionDriftWhisperBesidePill()
            },
            onDragEnd = { _, _ ->
                val p = pillParams ?: return@FloatingPillView
                val owner = pillOwnerWm ?: return@FloatingPillView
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
                        pillView?.let { safeUpdateLayout(it, p, owner) }
                        repositionDriftWhisperBesidePill()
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
            targetType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

        if (animateIn) {
            view.alpha = 0f
            view.scaleX = 0.88f
            view.scaleY = 0.88f
        }
        if (safeAdd(view, params, targetWm)) {
            pillView = view
            pillParams = params
            pillOwnerWm = targetWm
            pillAddedToWm = true
            ServiceStatusBus.update { it.copy(pillAttached = true, lastError = "") }
            if (animateIn) {
                view.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(200L)
                    .setInterpolator(OvershootInterpolator(1.25f))
                    .start()
            }
        }
    }

    private fun viewWidthOrDefault(): Int {
        val w = pillView?.width ?: 0
        return if (w > 0) w else (76f * density).toInt()
    }

    private fun hidePill() {
        lastPillSyncKey = ""
        pillView?.let { v -> safeRemove(v, pillOwnerWm ?: wm) }
        pillView = null
        pillParams = null
        pillOwnerWm = null
        pillAddedToWm = false
        ServiceStatusBus.update { it.copy(pillAttached = false) }
    }

    private fun togglePopover() {
        if (popoverView != null) hidePopover() else showPopover()
    }

    private fun showPopover() {
        val targetWm = a11yWm ?: wm
        val targetType = if (a11yWm != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        if (a11yWm == null && !canDrawOverlays()) return
        hidePopover()

        val (screenW, screenH) = screenSizePx()
        val cardW = (screenW * 0.78f).toInt().coerceAtMost((284f * density).toInt())
        val status = ServiceStatusBus.status.value
        val hostCtx = a11yService ?: context

        val root = LinearLayout(hostCtx).apply {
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
        root.addView(TextView(hostCtx).apply {
            text = statusText
            setTextColor(Color.rgb(110, 110, 115))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            fontFeatureSettings = "tnum"
            setPadding((16f * density).toInt(), (8f * density).toInt(), (16f * density).toInt(), (8f * density).toInt())
        })
        root.addView(menuDivider(hostCtx))

        latestSettings.modes.take(5).forEach { mode ->
            val isCurrent = mode.id == latestSettings.activeModeId
            val label = if (isCurrent) "✓ ${mode.name}" else mode.name
            root.addView(menuRow(hostCtx, label, highlight = isCurrent) {
                Haptics.toggle(context)
                onSelectMode(mode.id)
                hidePopover()
            })
        }
        root.addView(menuDivider(hostCtx))

        root.addView(menuRow(hostCtx, if (latestSettings.isCurrentlyPaused()) "恢复过滤" else "暂停 15 分钟") {
            Haptics.toggle(context)
            onTogglePause15m()
            hidePopover()
        })
        root.addView(
            menuRow(
                hostCtx = hostCtx,
                label = if (latestSettings.autoExitBlockedVideo) "点开强制退出：开" else "点开强制退出：关",
                highlight = latestSettings.autoExitBlockedVideo
            ) {
                Haptics.toggle(context)
                onToggleAutoExitBlocked()
                hidePopover()
            }
        )
        root.addView(
            menuRow(
                hostCtx = hostCtx,
                label = if (latestSettings.gentleDriftReminderEnabled) "偏离温和提醒：开" else "偏离温和提醒：关",
                highlight = latestSettings.gentleDriftReminderEnabled
            ) {
                Haptics.toggle(context)
                onToggleGentleDriftReminder()
                hidePopover()
            }
        )
        root.addView(menuRow(hostCtx, "重新扫描屏幕") {
            Haptics.tick(context)
            onRequestRescan()
            hidePopover()
        })

        if (lastBlockedEntries.isNotEmpty()) {
            root.addView(menuDivider(hostCtx))
            val scroll = ScrollView(hostCtx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (126f * density).toInt().coerceAtMost((lastBlockedEntries.size * 44f * density).toInt())
                )
            }
            val listCol = LinearLayout(hostCtx).apply { orientation = LinearLayout.VERTICAL }
            lastBlockedEntries.take(5).forEach { (card, verdict) ->
                val row = LinearLayout(hostCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((16f * density).toInt(), (7f * density).toInt(), (16f * density).toInt(), (7f * density).toInt())
                }
                row.addView(TextView(hostCtx).apply {
                    text = card.title
                    setTextColor(Color.rgb(28, 28, 30))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(hostCtx).apply {
                    text = "放行"
                    setTextColor(Color.rgb(0, 122, 255))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding((12f * density).toInt(), 0, 0, 0)
                    setOnClickListener {
                        Haptics.unveilSuccess(context)
                        onCalibrateAllow(card, verdict)
                        hidePopover()
                    }
                })
                listCol.addView(row)
            }
            scroll.addView(listCol)
            root.addView(scroll)
        }

        root.addView(menuDivider(hostCtx))
        if (latestSettings.debugModeEnabled) {
            root.addView(menuRow(hostCtx, "打开调试检视器", highlight = true) {
                hidePopover()
                context.startActivity(
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(MainActivity.EXTRA_OPEN_DEBUG, true)
                    }
                )
            })
        }
        root.addView(menuRow(hostCtx, "打开净流") {
            hidePopover()
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        })
        root.addView(menuRow(hostCtx, "收起菜单", muted = true) { hidePopover() })

        val pillY = pillParams?.y ?: (screenH * 0.24f).toInt()
        val popoverY = if (pillY > screenH * 0.56f) {
            (pillY - (240f * density).toInt()).coerceAtLeast((56f * density).toInt())
        } else {
            pillY + (44f * density).toInt()
        }

        val params = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            targetType,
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
        if (safeAdd(root, params, targetWm)) {
            popoverView = root
            popoverOwnerWm = targetWm
            root.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()
        }
    }

    private fun menuDivider(hostCtx: Context): View = View(hostCtx).apply {
        setBackgroundColor(Color.rgb(229, 229, 234))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (0.6f * density).toInt().coerceAtLeast(1)
        )
    }

    private fun menuRow(
        hostCtx: Context,
        label: String,
        highlight: Boolean = false,
        muted: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(hostCtx).apply {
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
        popoverView?.let { v -> safeRemove(v, popoverOwnerWm ?: wm) }
        popoverView = null
        popoverOwnerWm = null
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
