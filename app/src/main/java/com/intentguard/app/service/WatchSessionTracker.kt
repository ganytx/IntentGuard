package com.intentguard.app.service

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.IntentDatabase
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.platform.InferenceBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 静默记录用户在 B 站观看超过阈值的优质视频会话，
 * 并通过 LLM（或本地主题分类器兜底）写入真实注意力数据库，点亮注意力星图。
 */
class WatchSessionTracker(
    private val db: IntentDatabase,
    private val llmBackend: InferenceBackend,
    private val scope: CoroutineScope
) {
    private var activeVideo: PlayingVideoInfo? = null
    private var startedAtMs: Long = 0L

    fun onVideoVisible(info: PlayingVideoInfo, settings: GuardSettings) {
        val current = activeVideo
        if (current != null && current.title == info.title) {
            return
        }
        // Flush previous session before switching
        flush(settings)
        activeVideo = info
        startedAtMs = System.currentTimeMillis()
    }

    fun onLeftPlayer(settings: GuardSettings) {
        flush(settings)
    }

    private fun flush(settings: GuardSettings) {
        val video = activeVideo ?: return
        val elapsedSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt()
        activeVideo = null
        startedAtMs = 0L

        if (elapsedSec < settings.minWatchRecordSeconds.coerceAtLeast(5)) return
        if (video.title.length < 4) return

        scope.launch(Dispatchers.IO) {
            val insight = llmBackend.classifyWatchedVideo(
                title = video.title,
                author = video.author,
                durationSec = elapsedSec,
                settings = settings
            ) ?: LocalTopicClassifier.classify(video.title, video.author)

            val tagsJson = Json.encodeToString(insight.tags)
            db.attentionRecordDao().insert(
                AttentionRecordEntity(
                    title = video.title,
                    author = video.author,
                    sourceApp = "Bilibili",
                    domain = insight.domain.name,
                    topicLabel = insight.topicLabel,
                    tagsJson = tagsJson,
                    durationSeconds = elapsedSec,
                    userNote = "",
                    isDemo = false,
                    createdAt = System.currentTimeMillis()
                )
            )
        }
    }
}
