package com.intentguard.app

import com.intentguard.app.data.model.FocusModeProfile
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.engine.FocusDriftMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusDriftMonitorTest {

    private fun csStrictSettings(): GuardSettings {
        val csMode = FocusModeProfile(
            id = "mode_cs",
            name = "学计算机",
            description = "仅放行计算机与编程相关内容",
            strictExclusive = true,
            allowKeywords = "计算机,操作系统,Linux,算法,编程,Kotlin,Android,网络,大模型,单片机"
        )
        return GuardSettings(
            guardEnabled = true,
            activeModeId = csMode.id,
            modes = listOf(csMode)
        )
    }

    @Test
    fun precheckAllowsProductivityAppsAndFocusKeywordScreensAcrossAnyApp() {
        val monitor = FocusDriftMonitor()
        val settings = csStrictSettings()

        val obsidian = monitor.quickPrecheckOffFocus("md.obsidian", "Obsidian", listOf("日常笔记"), settings)
        assertNotNull(obsidian)
        assertFalse("Productivity app must stay on-focus", obsidian!!.first)

        val xhsCoding = monitor.quickPrecheckOffFocus(
            "com.xingin.xhs",
            "小红书",
            listOf("Linux 内核页表原理总结", "操作系统面试题"),
            settings
        )
        assertNotNull(xhsCoding)
        assertFalse("Searching CS content in Xiaohongshu should stay on-focus", xhsCoding!!.first)

        val douyin = monitor.quickPrecheckOffFocus(
            "com.ss.android.ugc.aweme",
            "抖音",
            listOf("搞笑合集", "探店美食"),
            settings
        )
        assertNotNull(douyin)
        assertTrue("Short-video app without focus keywords should flag off-focus", douyin!!.first)
    }

    @Test
    fun triggersGentleReminderAfterTwentySecondsWithCooldownAndSnooze() {
        val monitor = FocusDriftMonitor()
        var t = 100_000L

        // 0s -> starts timer, no reminder yet
        assertNull(monitor.recordObservation(t, "com.taobao.taobao", "淘宝", isOffFocus = true, reason = "购物", modeName = "学计算机"))
        // 16s -> still under 20s threshold
        t += 16_000L
        assertNull(monitor.recordObservation(t, "com.taobao.taobao", "淘宝", isOffFocus = true, reason = "购物", modeName = "学计算机"))
        // 20s -> triggers gentle reminder!
        t += 4_000L
        val reminder = monitor.recordObservation(t, "com.taobao.taobao", "淘宝", isOffFocus = true, reason = "购物", modeName = "学计算机")
        assertNotNull(reminder)
        assertEquals("淘宝", reminder!!.appLabel)
        assertEquals("学计算机", reminder.modeName)
        assertTrue(reminder.driftedSeconds >= 20)

        // Within 90s cooldown -> does NOT nag repeatedly
        t += 30_000L
        assertNull(monitor.recordObservation(t, "com.taobao.taobao", "淘宝", isOffFocus = true, reason = "购物", modeName = "学计算机"))

        // After snoozing Taobao -> suppressed for 10 minutes
        monitor.snoozePackage("com.taobao.taobao", t)
        t += 120_000L
        assertNull(monitor.recordObservation(t, "com.taobao.taobao", "淘宝", isOffFocus = true, reason = "购物", modeName = "学计算机"))
    }

    @Test
    fun returningToFocusResetsTwentySecondTimer() {
        val monitor = FocusDriftMonitor()
        var t = 200_000L

        assertNull(monitor.recordObservation(t, "com.sina.weibo", "微博", isOffFocus = true, reason = "热搜", modeName = "学计算机"))
        t += 15_000L
        // User returns to on-focus content -> resets drift timer!
        assertNull(monitor.recordObservation(t, "md.obsidian", "Obsidian", isOffFocus = false, reason = "学习", modeName = "学计算机"))
        assertEquals(0L, monitor.currentDriftElapsedMs(t))

        // Drifting again starts fresh 20s countdown
        t += 2_000L
        assertNull(monitor.recordObservation(t, "com.sina.weibo", "微博", isOffFocus = true, reason = "热搜", modeName = "学计算机"))
        t += 12_000L
        assertNull(monitor.recordObservation(t, "com.sina.weibo", "微博", isOffFocus = true, reason = "热搜", modeName = "学计算机"))
        t += 8_000L
        assertNotNull(monitor.recordObservation(t, "com.sina.weibo", "微博", isOffFocus = true, reason = "热搜", modeName = "学计算机"))
    }

    @Test
    fun disablingGentleDriftReminderSwitchSuppressesPrecheck() {
        val monitor = FocusDriftMonitor()
        val disabledSettings = csStrictSettings().copy(gentleDriftReminderEnabled = false)

        val douyin = monitor.quickPrecheckOffFocus(
            "com.ss.android.ugc.aweme",
            "抖音",
            listOf("搞笑合集", "探店美食"),
            disabledSettings
        )
        assertNotNull(douyin)
        assertFalse("Disabled gentle drift reminder switch must never flag off-focus", douyin!!.first)
    }
}
