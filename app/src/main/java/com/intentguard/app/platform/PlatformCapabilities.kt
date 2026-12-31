package com.intentguard.app.platform

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.ConnectionTestResult
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.WatchedVideoInsight

/**
 * 面向未来 OPPO ColorOS 迁移的平台抽象层（对应大赛附件二《可支持能力清单》）。
 * 标准 Android 版本默认使用云端/本地快筛 + WindowManager 悬浮胶囊 + 系统分享面板；
 * 迁移至 ColorOS 时只需替换实现类，无需改动上层 UI 与业务编排逻辑。
 */
interface InferenceBackend {
    val backendName: String

    suspend fun classifyBatch(
        cards: List<CardSnapshot>,
        settings: GuardSettings,
        recentCalibrations: List<CalibrationRuleEntity>
    ): Map<String, CardVerdict>

    suspend fun classifyWatchedVideo(
        title: String,
        author: String,
        durationSec: Int,
        settings: GuardSettings,
        sourceApp: String = "Bilibili",
        pageTags: List<String> = emptyList()
    ): WatchedVideoInsight?

    suspend fun generateDailyReflection(
        records: List<AttentionRecordEntity>,
        blockedCount: Int,
        settings: GuardSettings
    ): String?

    suspend fun testConnection(settings: GuardSettings): ConnectionTestResult
}

/**
 * 环境状态入口抽象：
 * - 当前实现：StandardFloatingPillSurface（标准 Android 悬浮灵动胶囊）
 * - 未来扩展：ColorOsFluidCloudSurface（OPPO ColorOS 流体云 / 侧边栏状态胶囊）
 */
interface AmbientStatusSurface {
    val surfaceName: String
    fun updateStatus(
        active: Boolean,
        paused: Boolean,
        studyMode: Boolean,
        blockedCount: Int,
        intentLabel: String
    )
    fun hide()
}

/**
 * 星图与验证报告跨端分享抽象：
 * - 当前实现：AndroidShareSheetBridge
 * - 未来扩展：OppoSuperTapShareBridge（超级碰一碰 NFC 互传）/ OppoInterconnectBridge（互联开放能力）
 */
interface ConstellationShareBridge {
    val bridgeName: String
    fun shareMarkdownReport(title: String, markdown: String)
}
