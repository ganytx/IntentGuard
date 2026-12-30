package com.intentguard.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot

/**
 * 净流 · 单例常驻悬浮胶囊（状态变更去重避免滚动期冗余排版，克制 Apple 风格轻阴影与 0.5dp 描边）。
 */
@SuppressLint("ViewConstructor")
class FloatingPillView(
    context: Context,
    private val onTap: () -> Unit,
    private val onDragStart: () -> Unit,
    private val onDragDelta: (dx: Float, dy: Float) -> Unit,
    private val onDragEnd: (rawX: Float, rawY: Float) -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = Handler(Looper.getMainLooper())

    private val container: LinearLayout
    private val dotView: android.view.View
    private val labelView: TextView

    private var downRawX = 0f
    private var downRawY = 0f
    private var isDragging = false

    // Status deduplication so frequent scroll ticks NEVER cause redundant layout passes
    private var lastPaused: Boolean? = null
    private var lastStudyMode: Boolean? = null
    private var lastBlockedCount: Int = Int.MIN_VALUE
    private var lastInTargetApp: Boolean? = null

    private val idleDimRunnable = Runnable {
        animate().alpha(0.76f).setDuration(350L).start()
    }

    init {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(Color.argb(244, 255, 255, 255))
            setStroke((0.5f * density).toInt().coerceAtLeast(1), Color.argb(18, 0, 0, 0))
        }

        container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            elevation = 4f * density
            setPadding(
                (10f * density).toInt(),
                (6f * density).toInt(),
                (11f * density).toInt(),
                (6f * density).toInt()
            )
        }

        dotView = android.view.View(context).apply {
            val size = (6f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = (6f * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(0, 122, 255))
            }
        }

        labelView = TextView(context).apply {
            text = "净流"
            setTextColor(Color.rgb(28, 28, 30))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            isSingleLine = true
        }

        container.addView(dotView)
        container.addView(labelView)
        addView(container, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        scheduleIdleDim()
    }

    fun updateStatus(paused: Boolean, studyMode: Boolean, blockedCount: Int, inTargetApp: Boolean) {
        if (lastPaused == paused &&
            lastStudyMode == studyMode &&
            lastBlockedCount == blockedCount &&
            lastInTargetApp == inTargetApp
        ) {
            return
        }
        lastPaused = paused
        lastStudyMode = studyMode
        lastBlockedCount = blockedCount
        lastInTargetApp = inTargetApp

        val dotDrawable = dotView.background as? GradientDrawable
        when {
            paused -> {
                dotDrawable?.setColor(Color.rgb(142, 142, 147))
                labelView.text = "已暂停"
                labelView.setTextColor(Color.rgb(142, 142, 147))
            }
            studyMode -> {
                dotDrawable?.setColor(Color.rgb(235, 140, 20))
                labelView.text = if (inTargetApp && blockedCount > 0) "专注 $blockedCount" else "专注"
                labelView.setTextColor(Color.rgb(28, 28, 30))
            }
            else -> {
                dotDrawable?.setColor(Color.rgb(0, 122, 255))
                labelView.text = if (inTargetApp && blockedCount > 0) "净流 $blockedCount" else "净流"
                labelView.setTextColor(Color.rgb(28, 28, 30))
            }
        }
    }

    private fun wake() {
        handler.removeCallbacks(idleDimRunnable)
        animate().alpha(1f).setDuration(100L).start()
    }

    private fun scheduleIdleDim() {
        handler.removeCallbacks(idleDimRunnable)
        handler.postDelayed(idleDimRunnable, 3600L)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(idleDimRunnable)
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                wake()
                downRawX = event.rawX
                downRawY = event.rawY
                isDragging = false
                onDragStart()
                animate().scaleX(0.94f).scaleY(0.94f).setDuration(70L).start()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!isDragging && hypot(dx, dy) > touchSlop) {
                    isDragging = true
                }
                if (isDragging) {
                    onDragDelta(dx, dy)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
                scheduleIdleDim()
                if (isDragging) {
                    onDragEnd(event.rawX, event.rawY)
                } else {
                    Haptics.tick(context)
                    onTap()
                }
                isDragging = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                scheduleIdleDim()
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
