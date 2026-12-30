package com.intentguard.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.BlurIntensity
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import java.util.concurrent.ConcurrentHashMap

/**
 * 净流 · 120Hz 刚体防抖瓷白遮罩画布（v4.0）：
 * - 几何与动效由 VeilMotionEngine 单刚体驱动：共享 World Y、无裁切高度重构、零过冲刹车、动静呼吸；
 * - 审美遵循克制的中性瓷白材质（#F5F6F8 + 0.5dp 极细内描边 + 精确贴合 B 站 6.5dp 卡片圆角，零外溢破坏栅格）；
 * - 彻底去除粗糙白色文字外发光（setShadowLayer），改用低对比度单行语义圆点 + 克制排版，
 *   并在滑动瞬间优先隐退文字层，消除视觉游标微颤感。
 */
class MultiCardVeilCanvasView(context: Context) : View(context) {

    private val dm = resources.displayMetrics
    private val density = dm.density
    private val windowLocation = IntArray(2)

    private val engineLock = Any()
    private val motionEngine = VeilMotionEngine(density)

    private val holdProgressMap = ConcurrentHashMap<String, Float>()
    private val tapPulseTimeMs = ConcurrentHashMap<String, Long>()

    @Volatile private var blurIntensity: BlurIntensity = BlurIntensity.STANDARD
    @Volatile private var activeModeName: String = ""
    @Volatile private var explicitOriginX: Int = 0
    @Volatile private var explicitOriginY: Int = 0
    @Volatile private var useExplicitOrigin: Boolean = false
    @Volatile private var passthroughApplied: Boolean = false

    private val cardRect = RectF()
    private val borderRect = RectF()
    private val barRect = RectF()

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, dm)

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val hairlineBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (0.5f * density).coerceAtLeast(1f)
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = sp(11.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.015f
        textAlign = Paint.Align.LEFT
    }

    private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(218, 222, 228)
    }

    private val progressFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(0, 122, 255)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        enforceEmptyTouchableRegion()
    }

    fun setWindowOrigin(originX: Int, originY: Int, explicit: Boolean) {
        explicitOriginX = originX
        explicitOriginY = originY
        useExplicitOrigin = explicit
    }

    fun enforceEmptyTouchableRegion() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                rootSurfaceControl?.let { asc ->
                    asc.setTouchableRegion(Region())
                    passthroughApplied = true
                }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 与追踪线程共享同一套标准高度表，保证裁切边缘卡片还原 100% 一致。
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
        return synchronized(engineLock) {
            motionEngine.reconstructUnclippedBounds(
                left = left.toFloat(),
                top = top.toFloat(),
                right = right.toFloat(),
                bottom = bottom.toFloat(),
                cardKey = cardKey,
                isTwoCol = isTwoCol,
                clipTop = clipTop,
                clipBottom = clipBottom
            )
        }
    }

    /**
     * 120Hz 单刚体极速步进（由专用 VeilTrackThread 直接推入，零队列积压）。
     */
    fun pushRigidStepFast(
        rigidDy: Float,
        viewportClipTop: Int,
        viewportClipBottom: Int
    ) {
        val now = SystemClock.uptimeMillis()
        synchronized(engineLock) {
            motionEngine.applyRigidStep(rigidDy, viewportClipTop, viewportClipBottom, now)
        }
        postInvalidateOnAnimation()
    }

    /**
     * 原子同步全量遮罩列表（追踪线程已完成同帧对齐与无裁切重构）。
     */
    fun setFrameAtomic(
        newEntries: List<Pair<CardSnapshot, CardVerdict>>,
        intensity: BlurIntensity,
        viewportClipTop: Int,
        viewportClipBottom: Int,
        modeName: String = "",
        allowIndividualCorrection: Boolean = true
    ) {
        val now = SystemClock.uptimeMillis()
        blurIntensity = intensity
        activeModeName = modeName
        synchronized(engineLock) {
            motionEngine.syncCardsAtomic(
                newEntries = newEntries,
                viewportClipTop = viewportClipTop,
                viewportClipBottom = viewportClipBottom,
                nowMs = now,
                allowIndividualCorrection = allowIndividualCorrection
            )
        }
        postInvalidateOnAnimation()
    }

    fun updateEntries(
        newEntries: List<Pair<CardSnapshot, CardVerdict>>,
        intensity: BlurIntensity,
        viewportClipTop: Int,
        viewportClipBottom: Int,
        modeName: String = ""
    ) {
        setFrameAtomic(
            newEntries = newEntries,
            intensity = intensity,
            viewportClipTop = viewportClipTop,
            viewportClipBottom = viewportClipBottom,
            modeName = modeName,
            allowIndividualCorrection = true
        )
    }

    /**
     * 与视觉光学中心对齐的紧凑长按热区（约 84dp × 34dp，占卡片面积 ~8%，其余 92% 为 100% 原生直滑透传）。
     */
    fun computeCenterHoldRect(card: CardSnapshot): Rect {
        val cx = (card.boundsLeft + card.boundsRight) / 2f
        val cy = card.boundsTop + card.height * 0.48f
        val halfW = ((card.width * 0.28f).coerceAtMost(46f * density)).coerceAtLeast(36f * density)
        val halfH = ((card.height * 0.11f).coerceAtMost(19f * density)).coerceAtLeast(15f * density)
        return Rect(
            (cx - halfW).toInt().coerceAtLeast(card.boundsLeft),
            (cy - halfH).toInt().coerceAtLeast(card.boundsTop),
            (cx + halfW).toInt().coerceAtMost(card.boundsRight),
            (cy + halfH).toInt().coerceAtMost(card.boundsBottom)
        )
    }

    fun refreshBlurBitmaps() {
        postInvalidateOnAnimation()
    }

    fun setHoldProgress(cardKey: String, progress: Float) {
        if (progress <= 0.001f) {
            holdProgressMap.remove(cardKey)
        } else {
            holdProgressMap[cardKey] = progress.coerceIn(0f, 1f)
        }
        postInvalidateOnAnimation()
    }

    fun pulseHint(cardKey: String) {
        tapPulseTimeMs[cardKey] = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    fun clear() {
        synchronized(engineLock) {
            motionEngine.clear()
        }
        holdProgressMap.clear()
        tapPulseTimeMs.clear()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!passthroughApplied) enforceEmptyTouchableRegion()

        val now = SystemClock.uptimeMillis()
        val frame = synchronized(engineLock) {
            if (!motionEngine.hasActiveEntries()) return
            motionEngine.stepFrame(now)
        }

        if (frame.cards.isEmpty()) {
            if (frame.needsNextFrame) postInvalidateOnAnimation()
            return
        }

        val offX: Float
        val offY: Float
        if (useExplicitOrigin) {
            offX = explicitOriginX.toFloat()
            offY = explicitOriginY.toFloat()
        } else {
            getLocationOnScreen(windowLocation)
            offX = windowLocation[0].toFloat()
            offY = windowLocation[1].toFloat()
        }

        val saveViewport = canvas.save()
        if (frame.clipBottom > frame.clipTop) {
            canvas.clipRect(
                0f,
                (frame.clipTop - offY).coerceAtLeast(0f),
                width.toFloat(),
                (frame.clipBottom - offY).coerceAtMost(height.toFloat())
            )
        }

        // Exact card fit (+0.5dp subpixel anti-alias only) — preserves Bilibili's clean #F1F2F3 grid gutters!
        val fitPad = 0.5f * density
        val radius = 6.5f * density
        val halfStroke = hairlineBorderPaint.strokeWidth * 0.5f
        val dotRadius = 2.25f * density
        val dotGap = 6f * density
        var needsNextFrame = frame.needsNextFrame

        val baseSurfaceOpacity = when (blurIntensity) {
            BlurIntensity.SOFT -> 0.78f
            BlurIntensity.STANDARD -> 0.89f
            BlurIntensity.DEEP -> 0.96f
        }

        for (rc in frame.cards) {
            val left = (rc.left - offX - fitPad).coerceAtLeast(0f)
            val top = rc.top - offY - fitPad
            val right = (rc.right - offX + fitPad).coerceAtMost(width.toFloat())
            val bottom = rc.bottom - offY + fitPad
            val w = right - left
            val h = bottom - top
            if (w < 60f * density || h < 54f * density) continue

            val holdProgress = holdProgressMap[rc.cardKey] ?: 0f
            val melt = (1f - holdProgress * 0.94f).coerceIn(0f, 1f)
            val surfaceAlpha = (rc.surfaceAlpha * melt).coerceIn(0f, 1f)
            if (surfaceAlpha <= 0.008f && holdProgress <= 0.01f) continue

            val pulseAge = tapPulseTimeMs[rc.cardKey]?.let { now - it } ?: 9999L
            val pulseActive = pulseAge < 1200L
            if (pulseActive) needsNextFrame = true
            val pulseWeight = when {
                !pulseActive -> 0f
                pulseAge < 140L -> pulseAge / 140f
                pulseAge > 920L -> ((1200L - pulseAge) / 280f).coerceIn(0f, 1f)
                else -> 1f
            }

            // 1. Calm neutral porcelain surface (#F5F6F8 — blends naturally with Bilibili's light feed)
            cardRect.set(left, top, right, bottom)
            val fillAlphaInt = (255f * baseSurfaceOpacity * surfaceAlpha).toInt().coerceIn(0, 255)
            surfacePaint.color = Color.argb(fillAlphaInt, 245, 246, 248)
            canvas.drawRoundRect(cardRect, radius, radius, surfacePaint)

            // 2. Whisper-thin architectural inner hairline (5.5% alpha max — crisp without "border cage")
            val borderAlphaInt = (14f * rc.borderAlpha * melt).toInt().coerceIn(0, 255)
            if (borderAlphaInt > 1) {
                borderRect.set(left + halfStroke, top + halfStroke, right - halfStroke, bottom - halfStroke)
                hairlineBorderPaint.color = Color.argb(borderAlphaInt, 15, 23, 42)
                canvas.drawRoundRect(borderRect, (radius - halfStroke).coerceAtLeast(1f), (radius - halfStroke).coerceAtLeast(1f), hairlineBorderPaint)
            }

            // 3. Restrained caption + subtle semantic dot (dissolves smoothly first during scrolling)
            val effectiveLabelAlpha = if (holdProgress > 0.01f) {
                (1f - holdProgress * 0.25f).coerceIn(0f, 1f)
            } else {
                (rc.labelAlpha * (0.86f + 0.14f * pulseWeight)).coerceIn(0f, 1f)
            }

            if (effectiveLabelAlpha > 0.02f) {
                val rawLabel = when {
                    holdProgress > 0.02f -> "正在解锁"
                    pulseWeight > 0.35f -> "长按解锁"
                    rc.verdict.category == BlockCategory.OFF_STUDY_INTENT &&
                        activeModeName.isNotBlank() &&
                        activeModeName != "常规过滤" &&
                        activeModeName != "常规" -> "偏离 · $activeModeName"
                    else -> rc.verdict.category.displayName
                }

                val showDot = holdProgress <= 0.02f && pulseWeight <= 0.35f
                val dotSpace = if (showDot) (dotRadius * 2f + dotGap) else 0f
                val maxLabelW = (w - 28f * density - dotSpace).coerceAtLeast(44f * density)
                val labelText = TextUtils.ellipsize(rawLabel, labelPaint, maxLabelW, TextUtils.TruncateAt.END).toString()
                val textW = labelPaint.measureText(labelText)
                val totalW = dotSpace + textW

                val cx = cardRect.centerX()
                // Optical center (48% of unclipped card height)
                val cy = top + h * 0.48f
                val startX = cx - totalW / 2f

                if (showDot) {
                    val baseDotColor = mutedCategoryDotColor(rc.verdict.category)
                    val dotAlpha = (178f * effectiveLabelAlpha).toInt().coerceIn(0, 255)
                    dotPaint.color = Color.argb(
                        dotAlpha,
                        Color.red(baseDotColor),
                        Color.green(baseDotColor),
                        Color.blue(baseDotColor)
                    )
                    canvas.drawCircle(startX + dotRadius, cy, dotRadius, dotPaint)
                }

                val inkRgb = if (pulseWeight > 0.35f || holdProgress > 0.02f) {
                    Color.rgb(55, 65, 81)
                } else {
                    Color.rgb(107, 114, 128)
                }
                val textAlphaInt = (255f * effectiveLabelAlpha).toInt().coerceIn(0, 255)
                labelPaint.color = Color.argb(textAlphaInt, Color.red(inkRgb), Color.green(inkRgb), Color.blue(inkRgb))
                val baseline = cy - (labelPaint.descent() + labelPaint.ascent()) / 2f
                canvas.drawText(labelText, startX + dotSpace, baseline, labelPaint)

                if (holdProgress > 0.01f) {
                    val barW = 44f * density
                    val barH = 2.5f * density
                    val barTop = cy + 13f * density
                    barRect.set(cx - barW / 2f, barTop, cx + barW / 2f, barTop + barH)
                    canvas.drawRoundRect(barRect, barH / 2f, barH / 2f, progressTrackPaint)
                    barRect.set(cx - barW / 2f, barTop, cx - barW / 2f + barW * holdProgress, barTop + barH)
                    canvas.drawRoundRect(barRect, barH / 2f, barH / 2f, progressFillPaint)
                }
            }
        }

        canvas.restoreToCount(saveViewport)

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    private fun mutedCategoryDotColor(category: BlockCategory): Int = when (category) {
        BlockCategory.OFF_STUDY_INTENT -> Color.rgb(74, 122, 184)
        BlockCategory.EMOTIONAL_POLARIZATION -> Color.rgb(176, 92, 92)
        BlockCategory.ANXIETY_MONGERING -> Color.rgb(184, 128, 66)
        BlockCategory.CLICKBAIT_SENSATIONAL -> Color.rgb(122, 108, 150)
        BlockCategory.LOW_EFFORT_SLOP -> Color.rgb(134, 140, 150)
        BlockCategory.CUSTOM_RULE -> Color.rgb(108, 114, 124)
        BlockCategory.PASS -> Color.rgb(72, 158, 98)
    }
}
