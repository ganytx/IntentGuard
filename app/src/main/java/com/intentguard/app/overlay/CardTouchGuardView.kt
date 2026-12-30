package com.intentguard.app.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import kotlin.math.hypot

/**
 * 透明单卡触摸守卫（v2.6 修复 ACTION_CANCEL 吞滑 Bug）：
 * 关键根因修复：
 * 此前在 ACTION_MOVE 阶段就把窗口改成 FLAG_NOT_TOUCHABLE，导致 Android 输入系统立刻发来 ACTION_CANCEL
 * 强行终止本次触摸，根本收不到 ACTION_UP，因此从来没有触发过滚动透传！
 * 现在改为：ACTION_MOVE 全程保持追踪手指位移（绝不在 MOVE 阶段改窗口 Flag），
 * 等到 ACTION_UP（或被系统中断且已有明显位移的 ACTION_CANCEL）时再**先同步切为透传、24ms 后注入平滑滚动/甩动手势**！
 */
@SuppressLint("ViewConstructor")
class CardTouchGuardView(
    context: Context,
    var card: CardSnapshot,
    var verdict: CardVerdict,
    private var holdDurationMs: Long,
    private val onTapBlocked: (String) -> Unit,
    private val onHoldProgress: (String, Float) -> Unit,
    private val onUnveiled: (CardSnapshot, CardVerdict) -> Unit,
    private val onDragStartFadeOut: () -> Unit,
    private val onSwipeRelease: (startX: Float, startY: Float, endX: Float, endY: Float, gestureDurationMs: Long) -> Unit
) : View(context) {

    private val dragThreshold = (ViewConfiguration.get(context).scaledTouchSlop * 0.72f).coerceAtLeast(10f)
    private val handler = Handler(Looper.getMainLooper())

    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var downTimeMs = 0L
    private var isTracking = false
    private var isDragging = false
    private var isHolding = false
    private var holdCompleted = false
    private var halfTickFired = false
    private var holdAnimator: ValueAnimator? = null

    private val startHoldRunnable = Runnable {
        if (!isTracking || isDragging) return@Runnable
        isHolding = true
        holdCompleted = false
        halfTickFired = false
        Haptics.tick(context)
        holdAnimator?.cancel()
        holdAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = holdDurationMs.coerceIn(600L, 2500L)
            interpolator = DecelerateInterpolator(1.05f)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                onHoldProgress(card.cardKey, p)
                if (!halfTickFired && p >= 0.5f) {
                    halfTickFired = true
                    Haptics.tick(context)
                }
                if (p >= 0.999f && !holdCompleted) {
                    holdCompleted = true
                    isHolding = false
                    Haptics.unveilSuccess(context)
                    onHoldProgress(card.cardKey, 0f)
                    onUnveiled(card, verdict)
                }
            }
            start()
        }
    }

    fun updateMeta(newCard: CardSnapshot, newVerdict: CardVerdict, newHoldMs: Long) {
        card = newCard
        verdict = newVerdict
        holdDurationMs = newHoldMs
    }

    override fun onDetachedFromWindow() {
        cancelHold()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                downTimeMs = SystemClock.uptimeMillis()
                isTracking = true
                isDragging = false
                holdCompleted = false
                handler.removeCallbacks(startHoldRunnable)
                handler.postDelayed(startHoldRunnable, 120L)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                lastRawX = event.rawX
                lastRawY = event.rawY
                val dist = hypot(lastRawX - downRawX, lastRawY - downRawY)
                if (dist > dragThreshold && !isDragging) {
                    isDragging = true
                    cancelHold()
                    onDragStartFadeOut()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                lastRawX = event.rawX
                lastRawY = event.rawY
                val wasDragging = isDragging
                val wasCompleted = holdCompleted
                val wasHolding = isHolding
                cancelHold()
                isTracking = false
                isDragging = false

                if (wasCompleted) return true

                if (wasDragging) {
                    forwardSwipe(downRawX, downRawY, lastRawX, lastRawY, downTimeMs)
                    return true
                }

                if (!wasHolding) {
                    Haptics.softBlock(context)
                    onTapBlocked(card.cardKey)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                val wasDragging = isDragging
                cancelHold()
                isTracking = false
                isDragging = false
                if (wasDragging) {
                    forwardSwipe(downRawX, downRawY, lastRawX, lastRawY, downTimeMs)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun forwardSwipe(sx: Float, sy: Float, ex: Float, ey: Float, startTimeMs: Long) {
        val dx = ex - sx
        val dy = ey - sy
        if (hypot(dx, dy) <= dragThreshold) return

        // Compute natural proportional swipe/fling stroke above Bilibili RecyclerView touch slop
        val elapsed = (SystemClock.uptimeMillis() - startTimeMs).coerceIn(40L, 650L)
        val isQuickFlick = elapsed < 260L
        val boost = if (isQuickFlick) 1.9f else 1.4f
        val gestureDur = if (isQuickFlick) 95L else 155L
        var vecX = dx * boost
        var vecY = dy * boost
        val mag = hypot(vecX, vecY)
        val minSwipePx = 180f
        if (mag in 1f..minSwipePx) {
            val scale = minSwipePx / mag
            vecX *= scale
            vecY *= scale
        }
        val targetX = sx + vecX
        val targetY = sy + vecY

        // Hand off directly to OverlayManager so it can destroy touch guards immediately & schedule gesture injection
        onSwipeRelease(sx, sy, targetX, targetY, gestureDur)
    }

    private fun cancelHold() {
        handler.removeCallbacks(startHoldRunnable)
        holdAnimator?.cancel()
        if (isHolding) {
            isHolding = false
            onHoldProgress(card.cardKey, 0f)
        }
    }
}
