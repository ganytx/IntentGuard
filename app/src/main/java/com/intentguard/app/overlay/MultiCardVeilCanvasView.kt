package com.intentguard.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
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
 * 净流 · 120Hz 刚体防抖瓷白遮罩画布（v4.9）：
 * - 全屏显示坐标系（TYPE_ACCESSIBILITY_OVERLAY，0px 原点偏移），彻底消除窗口切换与半屏弹窗导致的横纵向错位；
 * - 几何与动效由 VeilMotionEngine 单刚体驱动：多锚点中位数步进、双裁剪域分离、低延迟相位补偿、零过冲刹车；
 * - 瓷白哑光微梯度材质（#F8F9FB → #F3F5F8，零每帧堆分配 Matrix 复写）+ 8dp 贴合圆角 + 0.5dp 极细内描边，
 *   有效压住高饱和标题党封面透底，同时保持极简、宁静的生产级质感。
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
    private val shaderMatrix = Matrix()

    // Reusable unit-height neutral porcelain vertical gradient (zero per-frame allocation at 120Hz!)
    private val ceramicGradient = LinearGradient(
        0f, 0f, 0f, 1f,
        Color.rgb(248, 249, 251),
        Color.rgb(242, 244, 248),
        Shader.TileMode.CLAMP
    )

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, dm)

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = ceramicGradient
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

    fun resetHeightMemory() {
        synchronized(engineLock) {
            motionEngine.resetHeightMemory()
        }
    }

    fun hasKnownCanonicalHeight(cardKey: String): Boolean = synchronized(engineLock) {
        motionEngine.hasKnownCanonicalHeight(cardKey)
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
        clipBottom: Int,
        recyclerClipTop: Int = clipTop,
        recyclerClipBottom: Int = clipBottom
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
                clipBottom = clipBottom,
                recyclerClipTop = recyclerClipTop,
                recyclerClipBottom = recyclerClipBottom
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
        allowIndividualCorrection: Boolean = true,
        isActivelyScrolling: Boolean = false,
        windowClipLeft: Int = 0,
        windowClipRight: Int = 0
    ) {
        val now = SystemClock.uptimeMillis()
        blurIntensity = intensity
        activeModeName = modeName
        synchronized(engineLock) {
            motionEngine.setHorizontalClip(windowClipLeft, windowClipRight)
            motionEngine.syncCardsAtomic(
                newEntries = newEntries,
                viewportClipTop = viewportClipTop,
                viewportClipBottom = viewportClipBottom,
                nowMs = now,
                allowIndividualCorrection = allowIndividualCorrection,
                isActivelyScrolling = isActivelyScrolling
            )
        }
        postInvalidateOnAnimation()
    }

    fun updateEntries(
        newEntries: List<Pair<CardSnapshot, CardVerdict>>,
        intensity: BlurIntensity,
        viewportClipTop: Int,
        viewportClipBottom: Int,
        modeName: String = "",
        isActivelyScrolling: Boolean = false,
        windowClipLeft: Int = 0,
        windowClipRight: Int = 0
    ) {
        setFrameAtomic(
            newEntries = newEntries,
            intensity = intensity,
            viewportClipTop = viewportClipTop,
            viewportClipBottom = viewportClipBottom,
            modeName = modeName,
            allowIndividualCorrection = true,
            isActivelyScrolling = isActivelyScrolling,
            windowClipLeft = windowClipLeft,
            windowClipRight = windowClipRight
        )
    }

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
        val clipL = if (frame.clipRight > frame.clipLeft) (frame.clipLeft - offX).coerceAtLeast(0f) else 0f
        val clipR = if (frame.clipRight > frame.clipLeft) (frame.clipRight - offX).coerceAtMost(width.toFloat()) else width.toFloat()
        if (frame.clipBottom > frame.clipTop) {
            canvas.clipRect(
                clipL,
                (frame.clipTop - offY).coerceAtLeast(0f),
                clipR,
                (frame.clipBottom - offY).coerceAtMost(height.toFloat())
            )
        } else if (clipR > clipL) {
            canvas.clipRect(clipL, 0f, clipR, height.toFloat())
        }

        // Exact card fit (+0.5dp anti-alias edge only) — preserves clean feed gutters!
        val fitPad = 0.5f * density
        val radius = 8f * density
        val halfStroke = hairlineBorderPaint.strokeWidth * 0.5f
        val dotRadius = 2.4f * density
        val dotGap = 6f * density
        var needsNextFrame = frame.needsNextFrame

        // Calibrated ceramic opacity: blocks distracting clickbait text cleanly without harsh pure-white slabs
        val baseSurfaceOpacity = when (blurIntensity) {
            BlurIntensity.SOFT -> 0.84f
            BlurIntensity.STANDARD -> 0.945f
            BlurIntensity.DEEP -> 0.985f
        }

        for (rc in frame.cards) {
            val left = (rc.left - offX - fitPad).coerceAtLeast(0f)
            val top = rc.top - offY - fitPad
            val right = (rc.right - offX + fitPad).coerceAtMost(width.toFloat())
            val bottom = rc.bottom - offY + fitPad
            val w = right - left
            val h = bottom - top
            if (w < 60f * density || h < 50f * density) continue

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

            // 1. Calm matte ceramic surface (#F8F9FB -> #F2F4F8 subtle top-to-bottom tone, zero heap allocs)
            cardRect.set(left, top, right, bottom)
            shaderMatrix.reset()
            shaderMatrix.setScale(1f, h.coerceAtLeast(1f))
            shaderMatrix.postTranslate(0f, top)
            ceramicGradient.setLocalMatrix(shaderMatrix)
            surfacePaint.alpha = (255f * baseSurfaceOpacity * surfaceAlpha).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(cardRect, radius, radius, surfacePaint)

            // 2. Whisper-thin architectural inner hairline (<= 4.7% alpha — crisp without border cage)
            val borderAlphaInt = (12f * rc.borderAlpha * melt).toInt().coerceIn(0, 255)
            if (borderAlphaInt > 1) {
                borderRect.set(left + halfStroke, top + halfStroke, right - halfStroke, bottom - halfStroke)
                hairlineBorderPaint.color = Color.argb(borderAlphaInt, 15, 23, 42)
                canvas.drawRoundRect(
                    borderRect,
                    (radius - halfStroke).coerceAtLeast(1f),
                    (radius - halfStroke).coerceAtLeast(1f),
                    hairlineBorderPaint
                )
            }

            // 3. Restrained caption + subtle semantic dot
            val effectiveLabelAlpha = (rc.labelAlpha * (0.86f + 0.14f * pulseWeight)).coerceIn(0f, 1f)

            if (effectiveLabelAlpha > 0.02f) {
                val rawLabel = when {
                    pulseWeight > 0.35f -> "已过滤"
                    rc.verdict.category == BlockCategory.OFF_STUDY_INTENT &&
                        activeModeName.isNotBlank() &&
                        activeModeName != "常规过滤" &&
                        activeModeName != "常规" -> "偏离 · $activeModeName"
                    else -> rc.verdict.category.displayName
                }

                val showDot = pulseWeight <= 0.35f
                val dotSpace = if (showDot) (dotRadius * 2f + dotGap) else 0f
                val maxLabelW = (w - 28f * density - dotSpace).coerceAtLeast(44f * density)
                val labelText = TextUtils.ellipsize(rawLabel, labelPaint, maxLabelW, TextUtils.TruncateAt.END).toString()
                val textW = labelPaint.measureText(labelText)
                val totalW = dotSpace + textW

                // Optically center label within the VISIBLE clipped portion of the card if tall enough,
                // otherwise stick to card's true center so labels never slide weirdly against card edges.
                val cx = cardRect.centerX()
                val cy = top + h * 0.48f
                val startX = cx - totalW / 2f

                if (showDot) {
                    val baseDotColor = mutedCategoryDotColor(rc.verdict.category)
                    val dotAlpha = (188f * effectiveLabelAlpha).toInt().coerceIn(0, 255)
                    dotPaint.color = Color.argb(
                        dotAlpha,
                        Color.red(baseDotColor),
                        Color.green(baseDotColor),
                        Color.blue(baseDotColor)
                    )
                    canvas.drawCircle(startX + dotRadius, cy, dotRadius, dotPaint)
                }

                val inkRgb = if (pulseWeight > 0.35f) {
                    Color.rgb(51, 65, 85)
                } else {
                    Color.rgb(100, 116, 139)
                }
                val textAlphaInt = (255f * effectiveLabelAlpha).toInt().coerceIn(0, 255)
                labelPaint.color = Color.argb(textAlphaInt, Color.red(inkRgb), Color.green(inkRgb), Color.blue(inkRgb))
                val baseline = cy - (labelPaint.descent() + labelPaint.ascent()) / 2f
                canvas.drawText(labelText, startX + dotSpace, baseline, labelPaint)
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
