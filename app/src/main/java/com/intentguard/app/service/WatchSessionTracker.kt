package com.intentguard.app.service

import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.IntentDatabase
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.platform.InferenceBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 跨应用静默注意力沉淀引擎（支持 B 站视频、知乎问答/专栏等）：
 * 1. 严格拦截「继续播放 / 视频同款 立即购买 / up主xxx，多少粉丝」等 UI 垃圾文本；
 * 2. 观看/阅读超过 10 秒阈值后立即实时落库，并后台解析 B 站真实 BV 直链与官方视频 Tag（绝不用搜索链接糊弄）；
 * 3. 全局按 BV 号或归一化标题去重：重复观看同一视频自动累加时长、融合标签与直链，绝不生成重复节点！
 */
class WatchSessionTracker(
    private val db: IntentDatabase,
    private val llmBackend: InferenceBackend,
    private val scope: CoroutineScope
) {
    private val stateLock = Any()
    private val dbMutex = Mutex()

    private var activeVideo: PlayingVideoInfo? = null
    private var startedAtMs: Long = 0L
    private var committedRecordId: Long? = null
    private var lastCommittedElapsedSec: Int = 0
    private var commitTimerJob: Job? = null
    private var sessionToken: Long = 0L

    fun onVideoVisible(rawInfo: PlayingVideoInfo, settings: GuardSettings) {
        val cleanTitle = BilibiliNodeParser.sanitizeContentTitle(rawInfo.title)
        if (BilibiliNodeParser.isInvalidContentTitle(cleanTitle)) {
            return
        }
        val info = rawInfo.copy(title = cleanTitle.take(86))

        var previousToFlush: FlushPayload? = null
        var newSessionToken = 0L
        val thresholdSec = settings.minWatchRecordSeconds.coerceAtLeast(10)

        synchronized(stateLock) {
            val current = activeVideo
            if (current != null &&
                normalizeForDedup(current.title) == normalizeForDedup(info.title) &&
                current.sourceApp == info.sourceApp
            ) {
                val mergedTags = LinkedHashSet<String>().apply {
                    addAll(current.tags)
                    addAll(info.tags)
                }.take(10).toList()
                val upgradedUrl = when {
                    ContentUrlHelper.isExactContentUrl(info.sourceUrl) -> info.sourceUrl
                    current.sourceUrl.isBlank() && ContentUrlHelper.isExactContentUrl(info.sourceUrl) -> info.sourceUrl
                    else -> current.sourceUrl
                }
                val upgradedAuthor = current.author.ifBlank { info.author }
                activeVideo = current.copy(
                    author = upgradedAuthor,
                    sourceUrl = upgradedUrl,
                    tags = mergedTags
                )
                return
            }

            if (current != null) {
                previousToFlush = FlushPayload(
                    video = current,
                    totalElapsedSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt(),
                    alreadyAccountedSec = lastCommittedElapsedSec,
                    existingRecordId = committedRecordId,
                    token = sessionToken
                )
            }

            commitTimerJob?.cancel()
            sessionToken++
            newSessionToken = sessionToken
            activeVideo = info
            startedAtMs = System.currentTimeMillis()
            committedRecordId = null
            lastCommittedElapsedSec = 0
        }

        previousToFlush?.let { payload ->
            scope.launch(Dispatchers.IO) {
                persistPayload(payload, settings)
            }
        }

        val scheduledJob = scope.launch(Dispatchers.IO) {
            delay(thresholdSec * 1000L)
            val livePayload = synchronized(stateLock) {
                val cur = activeVideo
                if (cur == null || sessionToken != newSessionToken || committedRecordId != null) {
                    null
                } else {
                    val elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceAtLeast(thresholdSec)
                    FlushPayload(
                        video = cur,
                        totalElapsedSec = elapsed,
                        alreadyAccountedSec = 0,
                        existingRecordId = null,
                        token = newSessionToken
                    )
                }
            } ?: return@launch

            val insertedId = persistPayload(livePayload, settings)
            if (insertedId != null) {
                synchronized(stateLock) {
                    if (sessionToken == newSessionToken) {
                        committedRecordId = insertedId
                        lastCommittedElapsedSec = livePayload.totalElapsedSec
                    }
                }
            }
        }
        synchronized(stateLock) {
            if (sessionToken == newSessionToken) {
                commitTimerJob = scheduledJob
            } else {
                scheduledJob.cancel()
            }
        }
    }

    fun onLeftPlayer(settings: GuardSettings) {
        val payload = synchronized(stateLock) {
            val cur = activeVideo ?: return
            val elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt()
            val p = FlushPayload(
                video = cur,
                totalElapsedSec = elapsed,
                alreadyAccountedSec = lastCommittedElapsedSec,
                existingRecordId = committedRecordId,
                token = sessionToken
            )
            commitTimerJob?.cancel()
            commitTimerJob = null
            activeVideo = null
            startedAtMs = 0L
            committedRecordId = null
            lastCommittedElapsedSec = 0
            p
        }

        scope.launch(Dispatchers.IO) {
            persistPayload(payload, settings)
        }
    }

    private data class FlushPayload(
        val video: PlayingVideoInfo,
        val totalElapsedSec: Int,
        val alreadyAccountedSec: Int,
        val existingRecordId: Long?,
        val token: Long
    )

    private suspend fun persistPayload(payload: FlushPayload, settings: GuardSettings): Long? = dbMutex.withLock {
        val thresholdSec = settings.minWatchRecordSeconds.coerceAtLeast(10)
        if (payload.totalElapsedSec < thresholdSec) return@withLock null
        val cleanTitle = BilibiliNodeParser.sanitizeContentTitle(payload.video.title)
        if (BilibiliNodeParser.isInvalidContentTitle(cleanTitle)) return@withLock null

        val sourceApp = payload.video.sourceApp.ifBlank { "Bilibili" }
        var resolvedUrl = ContentUrlHelper.resolveDisplayUrl(
            sourceUrl = payload.video.sourceUrl,
            sourceApp = sourceApp,
            title = cleanTitle,
            author = payload.video.author
        )
        var resolvedAuthor = payload.video.author
        val officialTags = LinkedHashSet<String>()

        // Resolve verified direct BV link & official Bilibili tags!
        if (sourceApp.contains("bili", ignoreCase = true)) {
            val existingBv = ContentUrlHelper.extractBvid(resolvedUrl)
            if (existingBv != null) {
                BilibiliLinkResolver.fetchOfficialVideoTags(existingBv).forEach { officialTags.add(it) }
            } else {
                val resolved = BilibiliLinkResolver.resolveExactBilibiliVideo(
                    title = cleanTitle,
                    author = resolvedAuthor,
                    fetchOfficialTags = true
                )
                if (resolved != null) {
                    resolvedUrl = resolved.canonicalUrl
                    if (resolvedAuthor.isBlank()) resolvedAuthor = resolved.matchedAuthor
                    officialTags.addAll(resolved.officialTags)
                }
            }
        }

        val allPageTags = LinkedHashSet<String>().apply {
            officialTags.forEach { add(it) }
            payload.video.tags.map { LocalTopicClassifier.cleanTag(it) }
                .filter { LocalTopicClassifier.isUsefulTag(it) }
                .forEach { add(it) }
        }.take(8).toList()

        val deltaSec = (payload.totalElapsedSec - payload.alreadyAccountedSec).coerceAtLeast(0)
        val dao = db.attentionRecordDao()
        val allExisting = dao.getAllRealRecords()
        val normTitle = normalizeForDedup(cleanTitle)
        val targetBv = ContentUrlHelper.extractBvid(resolvedUrl)

        // Global deduplication across ENTIRE database: match by existingRecordId, exact BV ID, or normalized title!
        val matchedExisting = allExisting.firstOrNull { it.id == payload.existingRecordId }
            ?: allExisting.firstOrNull { rec ->
                val recBv = ContentUrlHelper.extractBvid(rec.sourceUrl)
                (targetBv != null && recBv != null && targetBv.equals(recBv, ignoreCase = true)) ||
                    normalizeForDedup(BilibiliNodeParser.sanitizeContentTitle(rec.title)) == normTitle
            }

        if (matchedExisting != null) {
            val upgradedUrl = when {
                ContentUrlHelper.isExactContentUrl(resolvedUrl) -> resolvedUrl
                ContentUrlHelper.isExactContentUrl(matchedExisting.sourceUrl) -> matchedExisting.sourceUrl
                else -> matchedExisting.sourceUrl.takeIf { !ContentUrlHelper.isSearchFallbackUrl(it) }.orEmpty()
            }
            val mergedTags = LinkedHashSet<String>().apply {
                allPageTags.forEach { add(it) }
                LocalTopicClassifier.parseTagsJson(matchedExisting.tagsJson).forEach { add(it) }
                LocalTopicClassifier.classify(cleanTitle, resolvedAuthor, allPageTags).tags.forEach { add(it) }
            }.take(6).toList()

            val nextDuration = if (matchedExisting.id == payload.existingRecordId) {
                matchedExisting.durationSeconds + deltaSec
            } else {
                // Re-watching an earlier saved video -> accumulate watch time cleanly!
                matchedExisting.durationSeconds + deltaSec.coerceAtLeast(payload.totalElapsedSec)
            }
            val resolvedDomain = LocalTopicClassifier.resolveDomain(
                matchedExisting.domain, cleanTitle, matchedExisting.topicLabel, resolvedAuthor,
                Json.encodeToString(mergedTags)
            )
            val refinedTopic = LocalTopicClassifier.refineSubTopic(
                matchedExisting.topicLabel, cleanTitle, resolvedAuthor, resolvedDomain,
                pageTags = mergedTags
            )

            dao.updateMergedRecord(
                id = matchedExisting.id,
                durationSeconds = nextDuration,
                sourceUrl = upgradedUrl,
                tagsJson = Json.encodeToString(mergedTags.ifEmpty { listOf(refinedTopic) }),
                author = matchedExisting.author.ifBlank { resolvedAuthor },
                domain = resolvedDomain.name,
                topicLabel = refinedTopic,
                userNote = matchedExisting.userNote,
                createdAt = System.currentTimeMillis()
            )
            return@withLock matchedExisting.id
        }

        val llmInsight = llmBackend.classifyWatchedVideo(
            title = cleanTitle,
            author = resolvedAuthor,
            durationSec = payload.totalElapsedSec,
            settings = settings,
            sourceApp = sourceApp,
            pageTags = allPageTags
        )
        val fallbackInsight = LocalTopicClassifier.classify(
            title = cleanTitle,
            author = resolvedAuthor,
            pageTags = allPageTags
        )
        val insight = llmInsight ?: fallbackInsight

        val combinedTags = LinkedHashSet<String>().apply {
            allPageTags.forEach { add(it) }
            insight.tags.map { LocalTopicClassifier.cleanTag(it) }
                .filter { LocalTopicClassifier.isUsefulTag(it) }
                .forEach { add(it) }
            fallbackInsight.tags.forEach { add(it) }
        }.take(6).toList()

        val refinedTopic = LocalTopicClassifier.refineSubTopic(
            rawTopic = insight.topicLabel,
            title = cleanTitle,
            author = resolvedAuthor,
            resolvedDomain = insight.domain,
            pageTags = combinedTags
        )

        return@withLock dao.insert(
            AttentionRecordEntity(
                title = cleanTitle.take(86),
                author = resolvedAuthor,
                sourceApp = sourceApp,
                sourceUrl = resolvedUrl,
                domain = insight.domain.name,
                topicLabel = refinedTopic,
                tagsJson = Json.encodeToString(if (combinedTags.isNotEmpty()) combinedTags else listOf(refinedTopic)),
                durationSeconds = payload.totalElapsedSec,
                userNote = "",
                isDemo = false,
                createdAt = System.currentTimeMillis()
            )
        )
    }

    private fun normalizeForDedup(raw: String): String = raw.trim()
        .lowercase()
        .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…]+"), "")
}
