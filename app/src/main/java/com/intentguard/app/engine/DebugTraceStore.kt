package com.intentguard.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ScreenScanTrace(
    val timestampMs: Long = System.currentTimeMillis(),
    val packageName: String = "",
    val activityClass: String = "",
    val sceneLabel: String = "",
    val rawTexts: List<String> = emptyList(),
    val extractedCards: List<String> = emptyList(),
    val blockedCount: Int = 0,
    val scanLatencyMs: Long = 0L
)

data class LlmCallTrace(
    val id: Long = System.nanoTime(),
    val timestampMs: Long = System.currentTimeMillis(),
    val endpoint: String,
    val model: String,
    val statusText: String,
    val latencyMs: Long,
    val systemPrompt: String,
    val userPrompt: String,
    val rawResponse: String,
    val parsedSummary: String
)

/**
 * 纯本地内存调试追踪器：实时记录无障碍抓到的原始屏幕文本、提取到的卡片、
 * 以及发送给 LLM 的完整 Prompt 与原始返回结果，便于在调试模式中直观排障。
 */
object DebugTraceStore {
    private val _lastScan = MutableStateFlow<ScreenScanTrace?>(null)
    val lastScan: StateFlow<ScreenScanTrace?> = _lastScan.asStateFlow()

    private val _llmTraces = MutableStateFlow<List<LlmCallTrace>>(emptyList())
    val llmTraces: StateFlow<List<LlmCallTrace>> = _llmTraces.asStateFlow()

    fun recordScan(trace: ScreenScanTrace) {
        _lastScan.value = trace
    }

    fun recordLlmCall(trace: LlmCallTrace) {
        val updated = (listOf(trace) + _llmTraces.value).take(25)
        _llmTraces.value = updated
    }

    fun clear() {
        _lastScan.value = null
        _llmTraces.value = emptyList()
    }
}
