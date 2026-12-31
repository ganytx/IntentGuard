package com.intentguard.app

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.GuardEventEntity
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.ui.constellation.ConstellationLayoutEngine
import com.intentguard.app.ui.guard.AttentionStatsBuilder
import com.intentguard.app.ui.guard.AttentionWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttentionStatsBuilderTest {

    @Test
    fun aggregatesTodayDomainsTopicsAndTwoHourRhythmAccurately() {
        val todayStart = ConstellationLayoutEngine.startOfDayMs(1_767_110_400_000L) // deterministic day start
        val nowMs = todayStart + 15 * 3_600_000L // 15:00 local time

        val records = listOf(
            AttentionRecordEntity(
                id = 1, title = "操作系统页表", domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "408", durationSeconds = 1200, createdAt = todayStart + 9 * 3_600_000L
            ),
            AttentionRecordEntity(
                id = 2, title = "Transformer 架构", domain = KnowledgeDomain.CS_ENGINEERING.name,
                topicLabel = "AI", durationSeconds = 600, createdAt = todayStart + 14 * 3_600_000L
            ),
            AttentionRecordEntity(
                id = 3, title = "线性代数谱定理", domain = KnowledgeDomain.SCIENCE_MATH.name,
                topicLabel = "数理", durationSeconds = 600, createdAt = todayStart + 14 * 3_600_000L + 1800_000L
            ),
            // Yesterday record must be excluded from TODAY window
            AttentionRecordEntity(
                id = 4, title = "昨日记录", domain = KnowledgeDomain.HUMANITIES.name,
                topicLabel = "历史", durationSeconds = 3600, createdAt = todayStart - 3_600_000L
            )
        )
        val events = listOf(
            GuardEventEntity(
                cardKey = "k1", title = "标题党", category = "CLICKBAIT_SENSATIONAL",
                reason = "", confidence = 0.9f, action = GuardEventAction.BLOCKED_SKIPPED.name,
                verdictSource = "LLM_API", latencyMs = 300, createdAt = todayStart + 10 * 3_600_000L
            ),
            GuardEventEntity(
                cardKey = "k2", title = "正常内容", category = "PASS",
                reason = "", confidence = 0.9f, action = GuardEventAction.PASSED.name,
                verdictSource = "LLM_API", latencyMs = 200, createdAt = todayStart + 11 * 3_600_000L
            )
        )

        val today = AttentionStatsBuilder.build(records, events, AttentionWindow.TODAY, nowMs)
        assertEquals(2400, today.totalSeconds)
        assertEquals(1, today.blockedCount)
        assertEquals(3, today.topicCount)
        assertEquals(2, today.slices.size)
        assertEquals(KnowledgeDomain.CS_ENGINEERING, today.slices[0].domain)
        assertEquals(0.75f, today.slices[0].fraction, 0.001f)
        assertEquals(listOf("408", "AI"), today.slices[0].topTopics)
        assertEquals(12, today.rhythmSlots.size)
        assertEquals(1200, today.rhythmSlots[4].totalSeconds) // 08:00-10:00 bucket
        assertEquals(1200, today.rhythmSlots[7].totalSeconds) // 14:00-16:00 bucket
        assertTrue(today.rhythmSlots[7].isCurrentSlot)

        val week = AttentionStatsBuilder.build(records, events, AttentionWindow.WEEK, nowMs)
        assertEquals(6000, week.totalSeconds)
        assertEquals(7, week.rhythmSlots.size)
        assertEquals("今", week.rhythmSlots.last().label)
    }

    @Test
    fun formatsCompactDurationCleanly() {
        assertEquals("0m", AttentionStatsBuilder.formatCompactDuration(0))
        assertEquals("23m", AttentionStatsBuilder.formatCompactDuration(23 * 60))
        assertEquals("1h", AttentionStatsBuilder.formatCompactDuration(60 * 60))
        assertEquals("1h 42m", AttentionStatsBuilder.formatCompactDuration(102 * 60))
    }
}
