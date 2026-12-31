package com.intentguard.app.ui.guard

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.GuardEventEntity
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.overlay.Haptics
import com.intentguard.app.ui.components.HairlineDivider
import com.intentguard.app.ui.constellation.ConstellationLayoutEngine
import com.intentguard.app.ui.theme.IntentColors
import java.util.Calendar
import kotlin.math.roundToInt

enum class AttentionWindow(val label: String) {
    TODAY("今日"),
    WEEK("近7天")
}

data class DomainAttentionSlice(
    val domain: KnowledgeDomain,
    val totalSeconds: Int,
    val fraction: Float,
    val topTopics: List<String>
)

data class RhythmSlot(
    val label: String,
    val totalSeconds: Int,
    val dominantDomain: KnowledgeDomain?,
    val isCurrentSlot: Boolean
)

data class AttentionSummary(
    val window: AttentionWindow,
    val totalSeconds: Int,
    val blockedCount: Int,
    val topicCount: Int,
    val slices: List<DomainAttentionSlice>,
    val rhythmSlots: List<RhythmSlot>
)

/**
 * 克制、优雅的瑞士/Flighty/Opal 知识域语义色板（浅色瓷白卡片与深邃星图共用清晰辨识度，零荧光塑料感）。
 */
fun KnowledgeDomain.editorialColor(): Color = when (this) {
    KnowledgeDomain.CS_ENGINEERING -> Color(0xFF007AFF)     // Apple Sapphire Blue
    KnowledgeDomain.SCIENCE_MATH -> Color(0xFF0D9488)       // Deep Architectural Teal
    KnowledgeDomain.TECH_DIGITAL -> Color(0xFF2563EB)       // Cobalt Tech Blue
    KnowledgeDomain.POP_SCIENCE -> Color(0xFF0284C7)        // Cerulean Science
    KnowledgeDomain.DESIGN_AESTHETICS -> Color(0xFF5856D6)  // Apple Indigo
    KnowledgeDomain.HUMANITIES -> Color(0xFFD97706)         // Warm Ochre
    KnowledgeDomain.ECONOMICS_SOCIETY -> Color(0xFFBE5A6E)  // Muted Editorial Rose
    KnowledgeDomain.PRODUCTIVITY -> Color(0xFF2E8555)       // Calm Forest Sage
    KnowledgeDomain.ACG_ENTERTAINMENT -> Color(0xFF7C3AED)  // Editorial Violet
    KnowledgeDomain.FOOD_TRAVEL -> Color(0xFFEA580C)        // Warm Terracotta
    KnowledgeDomain.FITNESS_HEALTH -> Color(0xFF16A34A)     // Crisp Emerald
    KnowledgeDomain.LIFE_GROWTH -> Color(0xFF64748B)        // Neutral Slate
}

/**
 * 纯 Kotlin 注意力用时聚合引擎（100% 单元测试覆盖）：
 * 按今日 / 近 7 天汇总注意力分布、主攻主题与时间节律槽位。
 */
object AttentionStatsBuilder {

    fun build(
        records: List<AttentionRecordEntity>,
        events: List<GuardEventEntity>,
        window: AttentionWindow,
        nowMs: Long = System.currentTimeMillis()
    ): AttentionSummary {
        val todayStart = ConstellationLayoutEngine.startOfDayMs(nowMs)
        val dayMs = 24L * 3_600_000L
        val windowStart = when (window) {
            AttentionWindow.TODAY -> todayStart
            AttentionWindow.WEEK -> todayStart - 6L * dayMs
        }

        val scopedRecords = records.filter { it.createdAt >= windowStart }
        val scopedBlocked = events.count {
            it.createdAt >= windowStart && it.action == GuardEventAction.BLOCKED_SKIPPED.name
        }

        val totalSec = scopedRecords.sumOf { it.durationSeconds.coerceAtLeast(0) }
        val resolvedPairs = scopedRecords.map { rec ->
            val dom = LocalTopicClassifier.resolveDomain(rec.domain, rec.title, rec.topicLabel, rec.author, rec.tagsJson)
            val topic = LocalTopicClassifier.refineSubTopic(rec.topicLabel, rec.title, rec.author, dom, rec.tagsJson)
            Triple(rec, dom, topic)
        }
        val uniqueTopics = resolvedPairs.map { it.third }.distinct().size

        val grouped = resolvedPairs.groupBy { it.second }
        val slices = grouped.entries
            .map { (domain, list) ->
                val sec = list.sumOf { it.first.durationSeconds.coerceAtLeast(0) }
                val topics = list
                    .groupBy { it.third }
                    .entries
                    .sortedByDescending { e -> e.value.sumOf { it.first.durationSeconds } }
                    .map { it.key }
                    .take(3)
                DomainAttentionSlice(
                    domain = domain,
                    totalSeconds = sec,
                    fraction = if (totalSec > 0) sec.toFloat() / totalSec.toFloat() else 0f,
                    topTopics = topics
                )
            }
            .filter { it.totalSeconds > 0 }
            .sortedByDescending { it.totalSeconds }

        val rhythmSlots = when (window) {
            AttentionWindow.TODAY -> buildTodayTwoHourSlots(scopedRecords, nowMs)
            AttentionWindow.WEEK -> buildSevenDaySlots(scopedRecords, todayStart)
        }

        return AttentionSummary(
            window = window,
            totalSeconds = totalSec,
            blockedCount = scopedBlocked,
            topicCount = uniqueTopics,
            slices = slices,
            rhythmSlots = rhythmSlots
        )
    }

    private fun buildTodayTwoHourSlots(
        records: List<AttentionRecordEntity>,
        nowMs: Long
    ): List<RhythmSlot> {
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val currentBucket = (nowCal.get(Calendar.HOUR_OF_DAY) / 2).coerceIn(0, 11)
        val byBucket = Array(12) { mutableListOf<AttentionRecordEntity>() }
        val cal = Calendar.getInstance()
        for (rec in records) {
            cal.timeInMillis = rec.createdAt
            val b = (cal.get(Calendar.HOUR_OF_DAY) / 2).coerceIn(0, 11)
            byBucket[b].add(rec)
        }
        return (0 until 12).map { idx ->
            val list = byBucket[idx]
            val sec = list.sumOf { it.durationSeconds.coerceAtLeast(0) }
            val dom = list.groupBy { LocalTopicClassifier.resolveDomain(it.domain, it.title, it.topicLabel, it.author, it.tagsJson) }
                .maxByOrNull { e -> e.value.sumOf { it.durationSeconds } }
                ?.key
            val tickLabel = when (idx) {
                0 -> "00"
                3 -> "06"
                6 -> "12"
                9 -> "18"
                11 -> "24"
                else -> ""
            }
            RhythmSlot(
                label = tickLabel,
                totalSeconds = sec,
                dominantDomain = dom,
                isCurrentSlot = idx == currentBucket
            )
        }
    }

    private fun buildSevenDaySlots(
        records: List<AttentionRecordEntity>,
        todayStart: Long
    ): List<RhythmSlot> {
        val dayMs = 24L * 3_600_000L
        val cal = Calendar.getInstance()
        val weekNames = arrayOf("", "日", "一", "二", "三", "四", "五", "六")
        return (0 until 7).map { offset ->
            val dayStart = todayStart - (6 - offset) * dayMs
            val dayEnd = dayStart + dayMs
            val list = records.filter { it.createdAt in dayStart until dayEnd }
            val sec = list.sumOf { it.durationSeconds.coerceAtLeast(0) }
            val dom = list.groupBy { LocalTopicClassifier.resolveDomain(it.domain, it.title, it.topicLabel, it.author, it.tagsJson) }
                .maxByOrNull { e -> e.value.sumOf { it.durationSeconds } }
                ?.key
            cal.timeInMillis = dayStart
            val label = if (offset == 6) "今" else weekNames[cal.get(Calendar.DAY_OF_WEEK)]
            RhythmSlot(
                label = label,
                totalSeconds = sec,
                dominantDomain = dom,
                isCurrentSlot = offset == 6
            )
        }
    }

    fun formatCompactDuration(seconds: Int): String {
        if (seconds <= 0) return "0m"
        val mins = (seconds / 60).coerceAtLeast(1)
        val h = mins / 60
        val m = mins % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }
}

/**
 * Flighty × Opal 风格「注意力仪表盘」主卡：
 * - 第一眼即可看清今日注意力总时长、主要流向哪件事、24h 专注节律以及各主题精确占比；
 * - 全篇遵循 8dp 栅格、等宽数字（tnum）、中性白瓷底色 + 克制数据色、斜线纹理空态槽位。
 */
@Composable
fun AttentionTelemetryCard(
    records: List<AttentionRecordEntity>,
    events: List<GuardEventEntity>,
    isDemoPreview: Boolean,
    demoBlockedCount: Int,
    onOpenConstellation: (KnowledgeDomain?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val now = remember { System.currentTimeMillis() }

    val todaySummary = remember(records, events, now) {
        AttentionStatsBuilder.build(records, events, AttentionWindow.TODAY, now)
    }
    val weekSummary = remember(records, events, now) {
        AttentionStatsBuilder.build(records, events, AttentionWindow.WEEK, now)
    }

    // Default to TODAY; if TODAY is empty while WEEK has real focus records, smoothly offer one-tap jump
    var window by remember { mutableStateOf(AttentionWindow.TODAY) }
    val summary = if (window == AttentionWindow.TODAY) todaySummary else weekSummary
    val effectiveBlocked = if (isDemoPreview) demoBlockedCount else summary.blockedCount

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(IntentColors.Surface)
            .border(0.5.dp, Color(0x0F0F172A), RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        // 1. Instrument header: title + honest demo tag + compact TODAY / WEEK pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (window == AttentionWindow.TODAY) "今日注意力" else "近 7 天注意力",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = IntentColors.InkSecondary
                )
                if (isDemoPreview) {
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(IntentColors.SurfaceField)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "示例",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = IntentColors.InkTertiary
                        )
                    }
                }
            }

            CompactWindowToggle(
                selected = window,
                onSelected = {
                    Haptics.tick(context)
                    window = it
                }
            )
        }

        Spacer(Modifier.height(14.dp))

        // 2. Hero Flighty Telemetry Row: Giant tnum duration + right-side precision metrics
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom
        ) {
            Column(modifier = Modifier.weight(1f)) {
                HeroDurationText(totalSeconds = summary.totalSeconds)
                Spacer(Modifier.height(4.dp))
                val primarySlice = summary.slices.firstOrNull()
                val subtitle = when {
                    primarySlice != null -> {
                        val pct = (primarySlice.fraction * 100f).roundToInt()
                        val topicHint = primarySlice.topTopics.take(2).joinToString(" · ")
                        "主攻 ${primarySlice.domain.displayName} ${pct}% · $topicHint"
                    }
                    window == AttentionWindow.TODAY && weekSummary.totalSeconds > 0 -> {
                        "今日尚未记录，近 7 天累计 ${AttentionStatsBuilder.formatCompactDuration(weekSummary.totalSeconds)}"
                    }
                    else -> "在已守护应用中专注浏览后将自动沉淀"
                }
                Text(
                    text = subtitle,
                    fontSize = 12.5.sp,
                    color = IntentColors.InkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
            }

            Spacer(Modifier.width(12.dp))

            // Flighty-style compact side telemetry column separated by a razor hairline
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(0.5.dp)
                        .height(32.dp)
                        .background(IntentColors.DividerInset)
                )
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "$effectiveBlocked",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = IntentColors.InkPrimary,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                    Text("已过滤", fontSize = 11.sp, color = IntentColors.InkTertiary)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "${summary.topicCount}",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = IntentColors.InkPrimary,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                    Text("主题", fontSize = 11.sp, color = IntentColors.InkTertiary)
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // 3. Opal Segmented Proportional Bar (animated precision segments with crisp gaps)
        OpalSegmentedFocusBar(
            slices = summary.slices,
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
        )

        Spacer(Modifier.height(16.dp))

        // 4. Flighty × Opal Rhythm Chart (Today 24h 2-hour slots / Week 7-day bars)
        FocusRhythmBarChart(
            slots = summary.rhythmSlots,
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
        )

        // 5. Domain & Topic Breakdown Rows (clickable -> jump directly into Star Map filtered to that domain!)
        if (summary.slices.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            HairlineDivider()
            Spacer(Modifier.height(6.dp))

            summary.slices.take(4).forEachIndexed { idx, slice ->
                DomainBreakdownRow(
                    slice = slice,
                    onClick = {
                        Haptics.tick(context)
                        onOpenConstellation(slice.domain)
                    }
                )
                if (idx < summary.slices.take(4).lastIndex) {
                    HairlineDivider(startIndent = 18.dp)
                }
            }
        } else if (window == AttentionWindow.TODAY && weekSummary.totalSeconds > 0) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(IntentColors.SurfaceField)
                    .clickable {
                        Haptics.tick(context)
                        window = AttentionWindow.WEEK
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "切换查看近 7 天分布（${AttentionStatsBuilder.formatCompactDuration(weekSummary.totalSeconds)}）",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = IntentColors.InkPrimary,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    modifier = Modifier.weight(1f)
                )
                Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = IntentColors.InkTertiary, modifier = Modifier.size(16.dp))
            }
        }

        // 6. Clean Flighty footer bridge to Memory Sea
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable {
                    Haptics.tick(context)
                    onOpenConstellation(null)
                }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "进入记忆查看全部内容脉络",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = IntentColors.Accent
            )
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = IntentColors.Accent,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun CompactWindowToggle(
    selected: AttentionWindow,
    onSelected: (AttentionWindow) -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(IntentColors.SurfaceField)
            .padding(2.dp)
    ) {
        AttentionWindow.entries.forEach { w ->
            val active = w == selected
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (active) Color.White else Color.Transparent)
                    .clickable { if (!active) onSelected(w) }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = w.label,
                    fontSize = 11.5.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) IntentColors.InkPrimary else IntentColors.InkSecondary
                )
            }
        }
    }
}

@Composable
private fun HeroDurationText(totalSeconds: Int) {
    val totalMins = if (totalSeconds <= 0) 0 else (totalSeconds / 60).coerceAtLeast(1)
    val hours = totalMins / 60
    val mins = totalMins % 60

    val annotated = buildAnnotatedString {
        if (hours > 0) {
            withStyle(SpanStyle(fontSize = 36.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary, letterSpacing = (-1.2).sp)) {
                append("$hours")
            }
            withStyle(SpanStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, color = IntentColors.InkTertiary)) {
                append("h ")
            }
        }
        withStyle(SpanStyle(fontSize = 36.sp, fontWeight = FontWeight.Bold, color = IntentColors.InkPrimary, letterSpacing = (-1.2).sp)) {
            append("$mins")
        }
        withStyle(SpanStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, color = IntentColors.InkTertiary)) {
            append("m")
        }
    }
    Text(
        text = annotated,
        style = TextStyle(fontFeatureSettings = "tnum")
    )
}

@Composable
private fun OpalSegmentedFocusBar(
    slices: List<DomainAttentionSlice>,
    modifier: Modifier = Modifier
) {
    val animProgress by animateFloatAsState(
        targetValue = if (slices.isEmpty()) 0f else 1f,
        animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessLow),
        label = "focusBarProgress"
    )

    Canvas(modifier = modifier) {
        val h = size.height
        val w = size.width
        val corner = CornerRadius(h / 2f, h / 2f)

        if (slices.isEmpty() || animProgress < 0.01f) {
            // Subtle 45° diagonal hatch inside neutral empty track (de-ai-ui chart craft)
            drawRoundRect(color = Color(0xFFF0F1F4), cornerRadius = corner)
            val clipP = Path().apply {
                addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, w, h, corner))
            }
            clipPath(clipP) {
                val step = 8.dp.toPx()
                var x = -h
                while (x < w + h) {
                    drawLine(
                        color = Color(0xFFDCDFE6),
                        start = Offset(x, h),
                        end = Offset(x + h, 0f),
                        strokeWidth = 1.dp.toPx()
                    )
                    x += step
                }
            }
            return@Canvas
        }

        val gap = 2.5.dp.toPx()
        val usableW = (w - gap * (slices.size - 1).coerceAtLeast(0)).coerceAtLeast(0f)
        var cursorX = 0f
        slices.forEachIndexed { idx, slice ->
            val segW = (usableW * slice.fraction * animProgress).coerceAtLeast(if (slice.fraction > 0f) 4.dp.toPx() else 0f)
            val clampedW = segW.coerceAtMost((w - cursorX).coerceAtLeast(0f))
            if (clampedW > 0.5f) {
                drawRoundRect(
                    color = slice.domain.editorialColor(),
                    topLeft = Offset(cursorX, 0f),
                    size = Size(clampedW, h),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                )
            }
            cursorX += clampedW + gap
            if (idx == slices.lastIndex && cursorX < w - 1f) {
                // Remaining track stays subtly neutral
            }
        }
    }
}

@Composable
private fun FocusRhythmBarChart(
    slots: List<RhythmSlot>,
    modifier: Modifier = Modifier
) {
    val maxSec = remember(slots) { (slots.maxOfOrNull { it.totalSeconds } ?: 0).coerceAtLeast(300) }

    Column(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            if (slots.isEmpty()) return@Canvas
            val count = slots.size
            val gap = (if (count <= 7) 10.dp else 5.dp).toPx()
            val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(4f)
            val maxH = size.height
            val minActiveH = 5.dp.toPx()
            val emptyH = 3.dp.toPx()
            val radius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx())

            // Whisper-thin horizontal reference hairline at 50%
            drawLine(
                color = Color(0x0D0F172A),
                start = Offset(0f, maxH * 0.45f),
                end = Offset(size.width, maxH * 0.45f),
                strokeWidth = 0.75.dp.toPx()
            )

            slots.forEachIndexed { idx, slot ->
                val x = idx * (barW + gap)
                if (slot.totalSeconds > 0) {
                    val ratio = (slot.totalSeconds.toFloat() / maxSec.toFloat()).coerceIn(0.12f, 1f)
                    val h = (maxH * ratio).coerceAtLeast(minActiveH)
                    val baseColor = slot.dominantDomain?.editorialColor() ?: IntentColors.Accent
                    val alpha = if (slot.isCurrentSlot) 1f else 0.78f
                    drawRoundRect(
                        color = baseColor.copy(alpha = alpha),
                        topLeft = Offset(x, maxH - h),
                        size = Size(barW, h),
                        cornerRadius = radius
                    )
                } else {
                    drawRoundRect(
                        color = if (slot.isCurrentSlot) Color(0xFFD5DAE2) else Color(0xFFECEEF2),
                        topLeft = Offset(x, maxH - emptyH),
                        size = Size(barW, emptyH),
                        cornerRadius = CornerRadius(emptyH / 2f, emptyH / 2f)
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (slots.size <= 7) {
                slots.forEach { slot ->
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            text = slot.label,
                            fontSize = 10.5.sp,
                            fontWeight = if (slot.isCurrentSlot) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (slot.isCurrentSlot) IntentColors.InkPrimary else IntentColors.InkTertiary,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                    }
                }
            } else {
                listOf("00:00", "06:00", "12:00", "18:00", "24:00").forEach { tick ->
                    Text(
                        text = tick,
                        fontSize = 10.sp,
                        color = IntentColors.InkTertiary,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                }
            }
        }
    }
}

@Composable
private fun DomainBreakdownRow(
    slice: DomainAttentionSlice,
    onClick: () -> Unit
) {
    val pct = (slice.fraction * 100f).roundToInt().coerceIn(1, 100)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(slice.domain.editorialColor())
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = slice.domain.displayName,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = IntentColors.InkPrimary,
                maxLines = 1
            )
            if (slice.topTopics.isNotEmpty()) {
                Text(
                    text = slice.topTopics.joinToString(" · "),
                    fontSize = 12.sp,
                    color = IntentColors.InkTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = AttentionStatsBuilder.formatCompactDuration(slice.totalSeconds),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = IntentColors.InkPrimary,
                style = TextStyle(fontFeatureSettings = "tnum")
            )
            Text(
                text = "${pct}%",
                fontSize = 11.5.sp,
                color = IntentColors.InkTertiary,
                style = TextStyle(fontFeatureSettings = "tnum")
            )
        }
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = Icons.Outlined.ChevronRight,
            contentDescription = null,
            tint = Color(0xFFC7C7CC),
            modifier = Modifier.size(16.dp)
        )
    }
}
