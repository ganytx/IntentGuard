package com.intentguard.app.engine

import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.VerdictSource

/**
 * 专注模式 · 全系统跨应用偏离监测状态机（纯 Kotlin，可 100% 单元测试）：
 * - 仅在开启严格专注模式且未暂停时生效；
 * - 无论用户切到哪个 App（抖音 / 小红书 / 淘宝 / 游戏 / 聊天 / 浏览器 / B站 / 知乎等），
 *   结合应用属性 + 屏幕可见文本（优先命中学习/专业关键词放行，未命中时走缓存/LLM/本地规则判定）；
 * - 连续偏离满 20 秒（DRIFT_THRESHOLD_MS）时触发一次温和侧边提醒，支持 90 秒冷却与单应用 10 分钟「本次忽略」。
 */
data class DriftReminder(
    val modeName: String,
    val appLabel: String,
    val reason: String,
    val driftedSeconds: Int,
    val packageName: String
)

class FocusDriftMonitor {

    companion object {
        const val DRIFT_THRESHOLD_MS = 20_000L
        const val REMINDER_COOLDOWN_MS = 90_000L
        const val SNOOZE_DURATION_MS = 10 * 60_000L

        private val exemptPackageSubstrings = listOf(
            "com.intentguard.app",
            "com.android.systemui",
            "inputmethod",
            "keyboard",
            "sogou",
            "baidu.input",
            "iflytek.inputmethod",
            "launcher",
            "trebuchet",
            "miui.home",
            "com.android.settings",
            "packageinstaller",
            "permissioncontroller",
            "com.android.incallui",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.deskclock",
            "com.hihonor.deskclock",
            "com.android.calculator"
        )

        private val productivityPackageHints = listOf(
            "md.obsidian",
            "notion.id",
            "com.ichi2.anki",
            "com.termux",
            "com.github.android",
            "cn.wps.moffice",
            "com.microsoft.office",
            "com.adobe.reader",
            "com.youdao.dict",
            "com.eusoft.eudic",
            "com.jiongji.andriod.card", // Baicizhan
            "com.shanbay",
            "com.duolingo",
            "com.flomo",
            "com.yinxiang",
            "com.evernote",
            "com.deepseek.chat",
            "com.openai.chatgpt",
            "com.anthropic.claude",
            "com.google.android.apps.bard",
            "com.moonshot.kimichat"
        )

        private val distractionPackageHints = listOf(
            "com.ss.android.ugc.aweme",       // Douyin
            "com.ss.android.ugc.aweme.lite",
            "com.zhiliaoapp.musically",       // TikTok
            "com.smile.gifmaker",             // Kuaishou
            "com.kuaishou.nebula",
            "com.taobao.taobao",              // Taobao
            "com.taobao.idlefish",            // Xianyu
            "com.jingdong.app.mall",          // JD
            "com.xunmeng.pinduoduo",          // PDD
            "com.shizhuang.duapp",            // Dewu
            "com.sina.weibo",                 // Weibo
            "com.baidu.tieba",                // Tieba
            "com.tencent.tmgp.",              // Tencent games
            "com.miHoYo.",                    // Hoyoverse games
            "com.hypergryph.",                // Arknights etc.
            "com.netease.party",              // Eggy Party
            "com.supercell.",
            "com.riotgames.",
            "gamecenter"
        )
    }

    private var driftStartMs: Long = 0L
    private var lastRemindedAtMs: Long = 0L
    private var lastDriftPkg: String = ""
    private val snoozedUntilByPkg = HashMap<String, Long>()

    fun isExemptPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank() || pkg == "android") return true
        val low = pkg.lowercase()
        return exemptPackageSubstrings.any { low.contains(it) }
    }

    fun isKnownProductivityApp(pkg: String): Boolean {
        val low = pkg.lowercase()
        return productivityPackageHints.any { low.contains(it) }
    }

    fun isCommonDistractionApp(pkg: String): Boolean {
        val low = pkg.lowercase()
        return distractionPackageHints.any { low.contains(it) }
    }

    fun isSnoozed(pkg: String, nowMs: Long): Boolean {
        val until = snoozedUntilByPkg[pkg] ?: return false
        if (nowMs >= until) {
            snoozedUntilByPkg.remove(pkg)
            return false
        }
        return true
    }

    fun snoozePackage(pkg: String, nowMs: Long, durationMs: Long = SNOOZE_DURATION_MS) {
        if (pkg.isNotBlank()) {
            snoozedUntilByPkg[pkg] = nowMs + durationMs
        }
        if (lastDriftPkg == pkg) {
            driftStartMs = 0L
            lastDriftPkg = ""
        }
    }

    fun reset() {
        driftStartMs = 0L
        lastDriftPkg = ""
    }

    fun currentDriftElapsedMs(nowMs: Long): Long =
        if (driftStartMs > 0L) (nowMs - driftStartMs).coerceAtLeast(0L) else 0L

    /**
     * 快速端侧预判：
     * - 返回 `false`（确定专注，无需调用 LLM）：如工具/学习类 App 或屏幕文本明确命中当前专注关键词；
     * - 返回 `true`（确定偏离，无需浪费 LLM）：如在严格专注模式下刷纯购物/游戏/纯短视频且屏幕完全不含专注词；
     * - 返回 `null`（需要交给 LLM 或 LocalRuleClassifier 结合屏幕文本细判）：如微信/QQ/小红书/浏览器/B站/知乎等混合场景。
     */
    fun quickPrecheckOffFocus(
        pkg: String,
        appLabel: String,
        screenSnippets: List<String>,
        settings: GuardSettings
    ): Pair<Boolean, String>? {
        if (!settings.guardEnabled || !settings.gentleDriftReminderEnabled || !settings.isStrictModeActive || settings.isCurrentlyPaused()) {
            return false to "未开启专注偏离提醒"
        }
        if (isExemptPackage(pkg)) {
            return false to "系统界面"
        }

        val activeMode = settings.activeMode
        val combinedText = ("$appLabel ${screenSnippets.joinToString(" ")}").lowercase()

        // Explicit custom block keyword always counts as off-focus
        val customBlocks = LocalRuleClassifier.parseCustomKeywords(settings.customRulesText)
        val hitCustom = customBlocks.firstOrNull { combinedText.contains(it) }
        if (hitCustom != null) {
            return true to "命中屏蔽词「$hitCustom」"
        }

        // Known learning/productivity tools stay on-focus
        if (isKnownProductivityApp(pkg)) {
            return false to "学习与效率工具"
        }

        // Check if visible screen text matches the active focus mode's allow keywords or current intent
        val allowTokens = buildList {
            addAll(LocalRuleClassifier.parseCustomKeywords(activeMode.allowKeywords))
            if (settings.currentIntent.isNotBlank()) {
                addAll(LocalRuleClassifier.parseCustomKeywords(settings.currentIntent))
            }
        }
        if (allowTokens.any { combinedText.contains(it) }) {
            return false to "正在浏览「${activeMode.name}」相关内容"
        }

        // Pure shopping / gaming / short-video apps with zero focus-keyword hits are immediately off-focus
        if (isCommonDistractionApp(pkg)) {
            return true to "正在使用「${appLabel.ifBlank { pkg }}」，偏离「${activeMode.name}」"
        }

        return null
    }

    /**
     * 构造供 LLM / 本地规则复用的跨应用活动快照（带稳定缓存键，减少 API 调用）。
     */
    fun buildActivitySnapshot(
        pkg: String,
        appLabel: String,
        screenSnippets: List<String>
    ): CardSnapshot {
        val cleanLabel = appLabel.ifBlank { pkg.substringAfterLast('.') }
        val snippetLine = screenSnippets
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.length >= 2 }
            .distinct()
            .take(8)
            .joinToString(" · ")
            .take(96)
        val title = if (snippetLine.isNotBlank()) "[$cleanLabel] $snippetLine" else "正在使用 $cleanLabel"
        val sig = "$pkg|${snippetLine.lowercase().take(48)}".hashCode().toUInt().toString(16)
        return CardSnapshot(
            cardKey = "drift_$sig",
            title = title,
            author = cleanLabel,
            metaText = "跨应用专注检测"
        )
    }

    /**
     * 推进 20 秒偏离状态机：连续偏离 >= 20s 且满足冷却时间时返回一条温和提醒，否则返回 null。
     */
    fun recordObservation(
        nowMs: Long,
        pkg: String,
        appLabel: String,
        isOffFocus: Boolean,
        reason: String,
        modeName: String
    ): DriftReminder? {
        if (!isOffFocus || isExemptPackage(pkg) || isSnoozed(pkg, nowMs)) {
            reset()
            return null
        }

        if (driftStartMs == 0L) {
            driftStartMs = nowMs
        }
        lastDriftPkg = pkg

        val elapsed = nowMs - driftStartMs
        if (elapsed < DRIFT_THRESHOLD_MS) return null
        if (lastRemindedAtMs > 0L && (nowMs - lastRemindedAtMs) < REMINDER_COOLDOWN_MS) return null

        lastRemindedAtMs = nowMs
        return DriftReminder(
            modeName = modeName,
            appLabel = appLabel.ifBlank { pkg.substringAfterLast('.') },
            reason = reason.ifBlank { "当前内容似乎偏离「$modeName」" },
            driftedSeconds = (elapsed / 1000L).toInt().coerceAtLeast(20),
            packageName = pkg
        )
    }

    fun evaluateFallbackLocal(
        snap: CardSnapshot,
        settings: GuardSettings,
        calibrations: List<CalibrationRuleEntity>
    ): CardVerdict = LocalRuleClassifier.classify(snap, settings, calibrations)
}
