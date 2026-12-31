package com.intentguard.app.overlay

import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import kotlin.math.abs
import kotlin.math.exp

/**
 * 纯 Kotlin 刚体追踪、无裁切几何重构与速度自适应视觉引擎（可独立 100% 单元测试）。
 *
 * 核心工程与手感原则：
 * 1. 双裁剪域分离（RecyclerView 几何裁剪 vs 视觉 Chrome 裁剪）：
 *    Android AccessibilityNodeInfo.getBoundsInScreen() 仅在 RecyclerView 边缘发生几何截短。
 *    引擎将几何裁剪判定与视觉 Canvas.clipRect 解耦，并对已完整见过的卡片永久锁定精确高度，
 *    彻底根治贴顶/贴底卡片在进出屏幕时的高度误拉伸、跳变与抖动。
 * 2. 单刚体共享位移（World Y）：所有遮罩共享同一套刚体垂直偏移，滚动中严禁对已锁定卡片做
 *    零碎逐卡纠偏，杜绝多卡相对抖动与拉扯。
 * 3. 低延迟相位补偿 + 零过冲刹停：紧密临界阻尼（tau 4.5~9.5ms）配合有界速度前瞻，
 *    将跟手滑移压至极低；收到 dy==0 或方向反转瞬间归零刹停，绝不回弹晃动。
 * 4. 动静呼吸（Velocity-Adaptive Optical Breathing）：
 *    - 静止与正常浏览：遮罩 100% 稳固贴合；
 *    - 开始滑动时标签文字先柔和隐退，消除文字相对封面的游标微颤；
 *    - 仅在高速甩屏（fling）时柔和淡出，减速瞬间在精准坐标上丝滑浮现。
 */
class VeilMotionEngine(
    private val density: Float
) {
    data class UnclippedRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val clippedTop: Boolean,
        val clippedBottom: Boolean
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    data class RenderCard(
        val cardKey: String,
        val card: CardSnapshot,
        val verdict: CardVerdict,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val surfaceAlpha: Float,
        val labelAlpha: Float,
        val borderAlpha: Float,
        val isExiting: Boolean
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    data class FrameOutput(
        val cards: List<RenderCard>,
        val clipTop: Float,
        val clipBottom: Float,
        val clipLeft: Float = 0f,
        val clipRight: Float = 0f,
        val speedDpPerSec: Float,
        val needsNextFrame: Boolean
    )

    private class CardTrackEntry(
        var card: CardSnapshot,
        var verdict: CardVerdict,
        var baseLeft: Float,
        var baseTop: Float,
        var baseRight: Float,
        var baseBottom: Float,
        var corrLeft: Float = 0f,
        var corrTop: Float = 0f,
        var corrRight: Float = 0f,
        var corrBottom: Float = 0f,
        val enterStartMs: Long,
        var exitStartMs: Long = -1L,
        var exitBaseAlpha: Float = 1f
    )

    private val entries = LinkedHashMap<String, CardTrackEntry>()
    private val canonicalHeightsByKey = LinkedHashMap<String, Float>()
    private val recentTwoColHeights = ArrayDeque<Float>(16)

    // Rigid-body vertical world coordinate (all cards move identically with this offset)
    private var targetWorldY: Float = 0f
    private var renderWorldY: Float = 0f
    private var smoothVelocityPxPerMs: Float = 0f
    private var lastNonZeroSampleMs: Long = 0L
    private var lastSampleMs: Long = 0L
    private var emaStepIntervalMs: Float = 14f
    private var consecutiveZeroTicks: Int = 0
    private var consecutiveSameSignSteps: Int = 0
    private var lastSlowEnoughSinceMs: Long = 0L

    // Dynamic viewport clip bounds (tracks collapsing/expanding top search bar & target window horizontally)
    private var targetClipTop: Float = 0f
    private var targetClipBottom: Float = 0f
    private var renderClipTop: Float = 0f
    private var renderClipBottom: Float = 0f
    private var clipLeftPx: Float = 0f
    private var clipRightPx: Float = 0f
    private var clipInitialized: Boolean = false

    // Optical breathing envelopes
    private var labelBreath: Float = 1f
    private var veilBreath: Float = 1f
    private var lastStepMs: Long = 0L

    // Tuned optical & motion constants
    private val enterDurationMs = 130f
    private val exitDurationMs = 110f
    private val labelFadeStartDpPerSec = 130f
    private val labelFadeEndDpPerSec = 340f
    private val flingFadeStartDpPerSec = 760f
    private val flingFadeEndDpPerSec = 1480f
    private val maxExtrapolatePx = 7.2f * (density / 3.5f).coerceIn(0.6f, 1.35f) * 1f
    private val clipEdgeTolerancePx = 12f

    fun currentWorldY(): Float = targetWorldY

    fun hasKnownCanonicalHeight(cardKey: String): Boolean = canonicalHeightsByKey.containsKey(cardKey)

    fun resetHeightMemory() {
        canonicalHeightsByKey.clear()
        recentTwoColHeights.clear()
    }

    fun setHorizontalClip(left: Int, right: Int) {
        if (right > left) {
            clipLeftPx = left.toFloat()
            clipRightPx = right.toFloat()
        } else {
            clipLeftPx = 0f
            clipRightPx = 0f
        }
    }

    fun canonicalTwoColHeight(fallbackWidthPx: Float): Float {
        if (recentTwoColHeights.isEmpty()) {
            return (fallbackWidthPx * 1.18f).coerceAtLeast(140f * density)
        }
        val sorted = recentTwoColHeights.sorted()
        return sorted[sorted.size / 2]
    }

    /**
     * 将被 RecyclerView 上下边裁切的矩形还原为完整未裁切卡片矩形。
     * 注意：recyclerClipTop / recyclerClipBottom 用于判断节点是否真正被 RecyclerView 裁短，
     * 避免视觉 Chrome 裁剪线位于 RecyclerView 下方时误判未裁切卡片为“已裁切”而错误拉伸高度！
     */
    fun reconstructUnclippedBounds(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cardKey: String,
        isTwoCol: Boolean,
        clipTop: Int,
        clipBottom: Int,
        recyclerClipTop: Int = clipTop,
        recyclerClipBottom: Int = clipBottom
    ): UnclippedRect {
        val rawW = (right - left).coerceAtLeast(0f)
        val rawH = (bottom - top).coerceAtLeast(0f)
        val effTop = if (recyclerClipBottom > recyclerClipTop + 80) recyclerClipTop else clipTop
        val effBottom = if (recyclerClipBottom > recyclerClipTop + 80) recyclerClipBottom else clipBottom
        val hasClip = effBottom > effTop + 80
        val clippedTop = hasClip && top <= effTop + clipEdgeTolerancePx
        val clippedBottom = hasClip && bottom >= effBottom - clipEdgeTolerancePx

        if (!clippedTop && !clippedBottom) {
            if (rawH >= 75f * density) {
                canonicalHeightsByKey[cardKey] = rawH
                if (canonicalHeightsByKey.size > 160) {
                    val firstKey = canonicalHeightsByKey.keys.firstOrNull()
                    if (firstKey != null) canonicalHeightsByKey.remove(firstKey)
                }
                if (isTwoCol) {
                    if (recentTwoColHeights.size >= 15) recentTwoColHeights.removeFirst()
                    recentTwoColHeights.addLast(rawH)
                }
            }
            return UnclippedRect(left, top, right, bottom, clippedTop = false, clippedBottom = false)
        }

        val knownExactH = canonicalHeightsByKey[cardKey]
        val expectedH = knownExactH
            ?: if (isTwoCol) canonicalTwoColHeight(rawW) else rawH

        if (clippedTop && !clippedBottom && rawH < expectedH - 6f) {
            return UnclippedRect(
                left = left,
                top = bottom - expectedH,
                right = right,
                bottom = bottom,
                clippedTop = true,
                clippedBottom = false
            )
        }

        if (clippedBottom && !clippedTop && rawH < expectedH - 6f) {
            return UnclippedRect(
                left = left,
                top = top,
                right = right,
                bottom = top + expectedH,
                clippedTop = false,
                clippedBottom = true
            )
        }

        return UnclippedRect(left, top, right, bottom, clippedTop = clippedTop, clippedBottom = clippedBottom)
    }

    /**
     * 刚体步进：由专用追踪线程以 ~120Hz 推入多锚点中位数测得的 Δy 与实时视口裁剪线。
     * 所有卡片同步按同一 worldY 平移，零相对错位。
     */
    fun applyRigidStep(
        rigidDy: Float,
        viewportClipTop: Int,
        viewportClipBottom: Int,
        nowMs: Long
    ) {
        updateClipTarget(viewportClipTop, viewportClipBottom)
        lastSampleMs = nowMs

        if (abs(rigidDy) > 0.01f) {
            val dt = if (lastNonZeroSampleMs > 0L) {
                (nowMs - lastNonZeroSampleMs).coerceIn(6L, 65L).toFloat()
            } else {
                14f
            }
            emaStepIntervalMs = (emaStepIntervalMs * 0.72f + dt * 0.28f).coerceIn(7f, 42f)
            val instVel = rigidDy / dt
            val wasIdle = lastNonZeroSampleMs == 0L || (nowMs - lastNonZeroSampleMs) > stopTimeoutMs()
            // Instant zeroing on sign reversal prevents ANY reverse bounce!
            if (instVel * smoothVelocityPxPerMs < 0f) {
                smoothVelocityPxPerMs = 0f
                consecutiveSameSignSteps = 0
            } else if (wasIdle) {
                smoothVelocityPxPerMs = instVel * 0.65f
                consecutiveSameSignSteps = 1
            } else {
                smoothVelocityPxPerMs = smoothVelocityPxPerMs * 0.42f + instVel * 0.58f
                consecutiveSameSignSteps = (consecutiveSameSignSteps + 1).coerceAtMost(20)
            }
            targetWorldY += rigidDy
            lastNonZeroSampleMs = nowMs
            consecutiveZeroTicks = 0
        } else {
            consecutiveZeroTicks = (consecutiveZeroTicks + 1).coerceAtMost(30)
            if (lastNonZeroSampleMs > 0L && (nowMs - lastNonZeroSampleMs) > stopTimeoutMs()) {
                smoothVelocityPxPerMs = 0f
                consecutiveSameSignSteps = 0
            }
        }
    }

    private fun stopTimeoutMs(): Float = (emaStepIntervalMs * 1.45f + 10f).coerceIn(24f, 64f)

    /**
     * 原子同步可见遮罩集合（已由追踪线程统一对齐至同一时刻 t_now，且已还原无裁切边界）。
     */
    fun syncCardsAtomic(
        newEntries: List<Pair<CardSnapshot, CardVerdict>>,
        viewportClipTop: Int,
        viewportClipBottom: Int,
        nowMs: Long,
        allowIndividualCorrection: Boolean = true,
        isActivelyScrolling: Boolean = false
    ) {
        updateClipTarget(viewportClipTop, viewportClipBottom)

        val accepted = ArrayList<CardSnapshot>(newEntries.size)
        val activeKeys = HashSet<String>(newEntries.size * 2)

        for ((card, verdict) in newEntries) {
            val overlaps = accepted.any { prev ->
                val iw = (minOf(prev.boundsRight, card.boundsRight) - maxOf(prev.boundsLeft, card.boundsLeft)).coerceAtLeast(0)
                val ih = (minOf(prev.boundsBottom, card.boundsBottom) - maxOf(prev.boundsTop, card.boundsTop)).coerceAtLeast(0)
                val inter = iw.toLong() * ih.toLong()
                val minArea = minOf(
                    prev.width.toLong() * prev.height.toLong(),
                    card.width.toLong() * card.height.toLong()
                ).coerceAtLeast(1L)
                inter > minArea * 0.35
            }
            if (overlaps) continue
            accepted.add(card)
            activeKeys.add(card.cardKey)

            val nl = card.boundsLeft.toFloat()
            val nt = card.boundsTop.toFloat()
            val nr = card.boundsRight.toFloat()
            val nb = card.boundsBottom.toFloat()

            val existing = entries[card.cardKey]
            if (existing == null) {
                entries[card.cardKey] = CardTrackEntry(
                    card = card,
                    verdict = verdict,
                    baseLeft = nl,
                    baseTop = nt - targetWorldY,
                    baseRight = nr,
                    baseBottom = nb - targetWorldY,
                    enterStartMs = nowMs
                )
            } else {
                existing.card = card
                existing.verdict = verdict
                if (existing.exitStartMs >= 0L) {
                    existing.exitStartMs = -1L
                }
                if (allowIndividualCorrection) {
                    val curScreenLeft = existing.baseLeft + existing.corrLeft
                    val curScreenTop = existing.baseTop + renderWorldY + existing.corrTop
                    val curScreenRight = existing.baseRight + existing.corrRight
                    val curScreenBottom = existing.baseBottom + renderWorldY + existing.corrBottom

                    val newBaseTop = nt - targetWorldY
                    val newBaseBottom = nb - targetWorldY
                    val targetScreenTop = newBaseTop + renderWorldY
                    val targetScreenBottom = newBaseBottom + renderWorldY

                    val diffTop = abs(targetScreenTop - curScreenTop)
                    val diffBot = abs(targetScreenBottom - curScreenBottom)
                    val diffLeft = abs(nl - curScreenLeft)
                    val diffRight = abs(nr - curScreenRight)

                    // During active scrolling, keep rigid-body lockstep and ignore small <12px IPC jitter
                    // so individual cards NEVER twitch relative to each other!
                    val minNoise = when {
                        isActivelyScrolling -> 12f
                        abs(smoothVelocityPxPerMs) < 0.04f -> 2.0f
                        else -> 4.0f
                    }
                    if (diffTop >= minNoise || diffBot >= minNoise || diffLeft >= 3.5f || diffRight >= 3.5f) {
                        existing.baseLeft = nl
                        existing.baseTop = newBaseTop
                        existing.baseRight = nr
                        existing.baseBottom = newBaseBottom

                        if (diffTop < 150f && diffBot < 150f && diffLeft < 80f && diffRight < 80f) {
                            existing.corrLeft = (curScreenLeft - nl).coerceIn(-48f, 48f)
                            existing.corrTop = (curScreenTop - targetScreenTop).coerceIn(-72f, 72f)
                            existing.corrRight = (curScreenRight - nr).coerceIn(-48f, 48f)
                            existing.corrBottom = (curScreenBottom - targetScreenBottom).coerceIn(-72f, 72f)
                        } else {
                            // Large layout jump (e.g. pull-to-refresh or sheet expand): teleport directly
                            existing.corrLeft = 0f
                            existing.corrTop = 0f
                            existing.corrRight = 0f
                            existing.corrBottom = 0f
                        }
                    }
                }
            }
        }

        // Start graceful exit dissolve for removed cards instead of abrupt 1-frame pop-out
        for ((key, entry) in entries) {
            if (key !in activeKeys && entry.exitStartMs < 0L) {
                val enterProgress = ((nowMs - entry.enterStartMs) / enterDurationMs).coerceIn(0f, 1f)
                entry.exitBaseAlpha = easeOutCubic(enterProgress)
                entry.exitStartMs = nowMs
            }
        }
    }

    fun clear() {
        entries.clear()
        targetWorldY = 0f
        renderWorldY = 0f
        smoothVelocityPxPerMs = 0f
        lastNonZeroSampleMs = 0L
        lastSampleMs = 0L
        consecutiveZeroTicks = 0
        consecutiveSameSignSteps = 0
        labelBreath = 1f
        veilBreath = 1f
        lastStepMs = 0L
        clipInitialized = false
        clipLeftPx = 0f
        clipRightPx = 0f
    }

    fun hasActiveEntries(): Boolean = entries.isNotEmpty()

    /**
     * 每 VSync 帧步进物理与视觉呼吸状态，输出当前帧所有待绘制卡片的精准坐标与透明度。
     */
    fun stepFrame(nowMs: Long): FrameOutput {
        val dtMs = if (lastStepMs == 0L) {
            8.33f
        } else {
            (nowMs - lastStepMs).coerceIn(1L, 42L).toFloat()
        }
        lastStepMs = nowMs

        var needsNextFrame = false

        // 1. Decay velocity promptly once elapsed time exceeds real step interval
        val sampleAgeMs = if (lastNonZeroSampleMs > 0L) (nowMs - lastNonZeroSampleMs).coerceAtLeast(0L).toFloat() else 9999f
        val staleThresholdMs = stopTimeoutMs()
        if (sampleAgeMs > staleThresholdMs) {
            smoothVelocityPxPerMs *= exp((-dtMs / 13f).toDouble()).toFloat()
            if (abs(smoothVelocityPxPerMs) < 0.025f) {
                smoothVelocityPxPerMs = 0f
                consecutiveSameSignSteps = 0
            } else {
                needsNextFrame = true
            }
        }

        // 2. Bounded phase-compensated inter-sample lead (strictly <= 7.2px on 3.5x so sudden stops NEVER overshoot > 8px!)
        val maxLeadAgeMs = (emaStepIntervalMs * 0.50f).coerceIn(4f, 12f)
        val clampedLeadAge = sampleAgeMs.coerceAtMost(maxLeadAgeMs)
        val leadGain = if (consecutiveSameSignSteps >= 2) 0.48f else 0.25f
        val leadPx = if (abs(smoothVelocityPxPerMs) > 0.10f) {
            (smoothVelocityPxPerMs * clampedLeadAge * leadGain).coerceIn(-maxExtrapolatePx, maxExtrapolatePx)
        } else {
            0f
        }
        val desiredWorldY = targetWorldY + leadPx

        // 3. Tight critically-damped tracking (4.5..9.5ms adaptive tau — cuts visual drag lag dramatically!)
        val dyToDesired = desiredWorldY - renderWorldY
        if (abs(dyToDesired) > 720f * density / 3f) {
            renderWorldY = targetWorldY
        } else if (abs(dyToDesired) > 0.25f) {
            val tauMs = if (smoothVelocityPxPerMs == 0f) {
                6.5f
            } else {
                (emaStepIntervalMs * 0.38f).coerceIn(4.5f, 9.5f)
            }
            val alpha = (1f - exp((-dtMs / tauMs).toDouble()).toFloat()).coerceIn(0.24f, 0.96f)
            renderWorldY += dyToDesired * alpha
            needsNextFrame = true
        } else {
            renderWorldY = desiredWorldY
        }

        if (abs(targetWorldY - renderWorldY) > 0.25f || abs(smoothVelocityPxPerMs) > 0.025f) {
            needsNextFrame = true
        }

        // 4. Crisp live viewport clip (follows collapsing/expanding top bar in near real time)
        if (clipInitialized) {
            val dClipTop = targetClipTop - renderClipTop
            val dClipBot = targetClipBottom - renderClipBottom
            if (abs(dClipTop) > 0.5f || abs(dClipBot) > 0.5f) {
                val clipAlpha = (1f - exp((-dtMs / 6.5f).toDouble()).toFloat()).coerceIn(0.38f, 0.96f)
                renderClipTop = if (abs(dClipTop) > 0.5f) renderClipTop + dClipTop * clipAlpha else targetClipTop
                renderClipBottom = if (abs(dClipBot) > 0.5f) renderClipBottom + dClipBot * clipAlpha else targetClipBottom
                needsNextFrame = true
            } else {
                renderClipTop = targetClipTop
                renderClipBottom = targetClipBottom
            }
        }

        // 5. Velocity-Adaptive Optical Breathing
        val speedDpPerSec = (abs(smoothVelocityPxPerMs) * 1000f) / density.coerceAtLeast(1f)

        val targetLabelBreath = if (speedDpPerSec <= labelFadeStartDpPerSec) {
            if (lastSlowEnoughSinceMs == 0L) lastSlowEnoughSinceMs = nowMs
            if (nowMs - lastSlowEnoughSinceMs >= 75L) 1f else labelBreath
        } else {
            lastSlowEnoughSinceMs = 0L
            val t = ((speedDpPerSec - labelFadeStartDpPerSec) / (labelFadeEndDpPerSec - labelFadeStartDpPerSec)).coerceIn(0f, 1f)
            1f - smoothstep(t)
        }

        val labelTau = if (targetLabelBreath < labelBreath) 34f else 82f
        val dLabel = targetLabelBreath - labelBreath
        if (abs(dLabel) > 0.008f) {
            labelBreath += dLabel * (1f - exp((-dtMs / labelTau).toDouble()).toFloat())
            needsNextFrame = true
        } else {
            labelBreath = targetLabelBreath
        }

        val targetVeilBreath = if (speedDpPerSec <= flingFadeStartDpPerSec) {
            1f
        } else {
            val t = ((speedDpPerSec - flingFadeStartDpPerSec) / (flingFadeEndDpPerSec - flingFadeStartDpPerSec)).coerceIn(0f, 1f)
            1f - smoothstep(t)
        }
        val veilTau = if (targetVeilBreath < veilBreath) 50f else 64f
        val dVeil = targetVeilBreath - veilBreath
        if (abs(dVeil) > 0.008f) {
            veilBreath += dVeil * (1f - exp((-dtMs / veilTau).toDouble()).toFloat())
            needsNextFrame = true
        } else {
            veilBreath = targetVeilBreath
        }

        // 6. Emit cards & decay micro-corrections + enter/exit envelopes
        val corrDecay = exp((-dtMs / 36f).toDouble()).toFloat()
        val out = ArrayList<RenderCard>(entries.size)
        val toRemove = ArrayList<String>()

        for ((key, entry) in entries) {
            if (abs(entry.corrLeft) > 0.25f || abs(entry.corrTop) > 0.25f ||
                abs(entry.corrRight) > 0.25f || abs(entry.corrBottom) > 0.25f
            ) {
                entry.corrLeft *= corrDecay
                entry.corrTop *= corrDecay
                entry.corrRight *= corrDecay
                entry.corrBottom *= corrDecay
                needsNextFrame = true
            } else {
                entry.corrLeft = 0f
                entry.corrTop = 0f
                entry.corrRight = 0f
                entry.corrBottom = 0f
            }

            val lifecycleAlpha: Float
            val isExiting = entry.exitStartMs >= 0L
            if (isExiting) {
                val exitProgress = ((nowMs - entry.exitStartMs) / exitDurationMs).coerceIn(0f, 1f)
                lifecycleAlpha = entry.exitBaseAlpha * (1f - easeOutCubic(exitProgress))
                if (exitProgress >= 1f) {
                    toRemove.add(key)
                    continue
                } else {
                    needsNextFrame = true
                }
            } else {
                val enterProgress = ((nowMs - entry.enterStartMs) / enterDurationMs).coerceIn(0f, 1f)
                if (enterProgress < 1f) needsNextFrame = true
                lifecycleAlpha = easeOutCubic(enterProgress)
            }

            val screenLeft = entry.baseLeft + entry.corrLeft
            val screenTop = entry.baseTop + renderWorldY + entry.corrTop
            val screenRight = entry.baseRight + entry.corrRight
            val screenBottom = entry.baseBottom + renderWorldY + entry.corrBottom

            if (clipInitialized && renderClipBottom > renderClipTop) {
                if (screenBottom <= renderClipTop - 8f || screenTop >= renderClipBottom + 8f) {
                    if (isExiting) toRemove.add(key)
                    continue
                }
            }

            val surfaceAlpha = (lifecycleAlpha * veilBreath).coerceIn(0f, 1f)
            val labelAlpha = (lifecycleAlpha * labelBreath * veilBreath).coerceIn(0f, 1f)
            val borderAlpha = (lifecycleAlpha * veilBreath * (0.45f + 0.55f * labelBreath)).coerceIn(0f, 1f)

            out.add(
                RenderCard(
                    cardKey = key,
                    card = entry.card,
                    verdict = entry.verdict,
                    left = screenLeft,
                    top = screenTop,
                    right = screenRight,
                    bottom = screenBottom,
                    surfaceAlpha = surfaceAlpha,
                    labelAlpha = labelAlpha,
                    borderAlpha = borderAlpha,
                    isExiting = isExiting
                )
            )
        }

        for (k in toRemove) {
            entries.remove(k)
        }

        if (lastSlowEnoughSinceMs > 0L && nowMs - lastSlowEnoughSinceMs < 75L && labelBreath < 0.99f) {
            needsNextFrame = true
        }

        return FrameOutput(
            cards = out,
            clipTop = renderClipTop,
            clipBottom = renderClipBottom,
            clipLeft = clipLeftPx,
            clipRight = clipRightPx,
            speedDpPerSec = speedDpPerSec,
            needsNextFrame = needsNextFrame
        )
    }

    private fun updateClipTarget(viewportClipTop: Int, viewportClipBottom: Int) {
        if (viewportClipBottom <= viewportClipTop) return
        targetClipTop = viewportClipTop.toFloat()
        targetClipBottom = viewportClipBottom.toFloat()
        if (!clipInitialized) {
            renderClipTop = targetClipTop
            renderClipBottom = targetClipBottom
            clipInitialized = true
        }
    }

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }

    private fun smoothstep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }
}
