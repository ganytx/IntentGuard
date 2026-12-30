package com.intentguard.app.video

/**
 * 预留给后续迭代的「一键省流 & 观点审视」接口契约。
 * 优先级设计（已与需求对齐）：
 * 1. PublicSubtitleSource        — B 站公开 CC 字幕接口（无需登录态）
 * 2. OptionalCookieAiSubtitleSource — 可选用户自填 Cookie 解锁全量 AI 字幕
 * 3. AccessibilityFallbackSource — 无字幕时回退到无障碍节点读取标题/简介/置顶评论
 *
 * 首版（v1.0）仅保留接口与模块边界，不侵入播放页交互，确保主路径极致克制与稳定。
 */
enum class SubtitleSourceTier(val label: String) {
    PUBLIC_CC("公开 CC 字幕"),
    COOKIE_AI("AI 字幕（可选 Cookie）"),
    ACCESSIBILITY_FALLBACK("无障碍界面兜底")
}

data class SubtitlePayload(
    val videoId: String,
    val title: String,
    val transcript: String,
    val tier: SubtitleSourceTier
)

data class VideoCriticalReview(
    val summaryBullets: List<String>,
    val worthWatchingVerdict: String,
    val potentialFallacies: List<String>,
    val counterPerspective: String,
    val sourceTier: SubtitleSourceTier
)

interface SubtitleProvider {
    val tier: SubtitleSourceTier
    suspend fun fetchSubtitle(videoId: String, fallbackTitle: String): SubtitlePayload?
}

interface VideoAnalyzerContract {
    suspend fun analyze(videoId: String, fallbackTitle: String): VideoCriticalReview?
}
