package com.intentguard.app

import android.app.Application
import com.intentguard.app.data.db.IntentDatabase
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.prefs.SettingsRepository
import com.intentguard.app.engine.IntentDecisionPipeline
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.engine.OpenAiCompatibleBackend
import com.intentguard.app.overlay.OverlayManager
import com.intentguard.app.platform.InferenceBackend
import com.intentguard.app.service.BilibiliLinkResolver
import com.intentguard.app.service.BilibiliNodeParser
import com.intentguard.app.service.ContentUrlHelper
import com.intentguard.app.service.OverlayForegroundService
import com.intentguard.app.service.ServiceStatusBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class IntentGuardApplication : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var database: IntentDatabase
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var llmBackend: InferenceBackend
        private set
    lateinit var pipeline: IntentDecisionPipeline
        private set

    @Volatile
    var overlayManager: OverlayManager? = null
        private set

    override fun onCreate() {
        super.onCreate()
        database = IntentDatabase.getInstance(this)
        settingsRepository = SettingsRepository(this)
        llmBackend = OpenAiCompatibleBackend()
        pipeline = IntentDecisionPipeline(database, llmBackend)
        sanitizeLegacyRecordsAsync()
    }

    /**
     * 启动时异步执行 3 项数据库自愈维护：
     * 1. 清理历史残留的无意义 UI 文本记录（未写笔记）并去掉伪搜索链接；
     * 2. 自动合并重复视频记录（累加播放时长、保留笔记/精确 BV 直链与全部标签，彻底消灭重复节点）；
     * 3. 温和在后台为缺失直链的 B 站历史记录解析真实 BV 视频直链与官方标签。
     */
    private fun sanitizeLegacyRecordsAsync() {
        appScope.launch(Dispatchers.IO) {
            try {
                val dao = database.attentionRecordDao()
                val all = dao.getAllRealRecords()

                // 1. Purge junk & sanitize titles/fake search URLs
                val cleanSurvivors = mutableListOf<com.intentguard.app.data.db.AttentionRecordEntity>()
                for (rec in all) {
                    val cleanedTitle = BilibiliNodeParser.sanitizeContentTitle(rec.title)
                    if (rec.userNote.isBlank() && BilibiliNodeParser.isInvalidContentTitle(cleanedTitle)) {
                        dao.deleteById(rec.id)
                        continue
                    }
                    val cleanUrl = if (ContentUrlHelper.isSearchFallbackUrl(rec.sourceUrl)) "" else rec.sourceUrl
                    var updated = rec
                    if (cleanedTitle.isNotBlank() && cleanedTitle != rec.title) {
                        dao.updateTitle(rec.id, cleanedTitle.take(86))
                        updated = updated.copy(title = cleanedTitle.take(86))
                    }
                    if (cleanUrl != rec.sourceUrl) {
                        dao.updateSourceUrl(rec.id, cleanUrl)
                        updated = updated.copy(sourceUrl = cleanUrl)
                    }
                    cleanSurvivors.add(updated)
                }

                // 2. Merge duplicate videos (by EITHER same BV ID OR same normalized title — handles old no-BV + new with-BV!)
                val groups = mutableListOf<MutableList<com.intentguard.app.data.db.AttentionRecordEntity>>()
                val bvIdxMap = HashMap<String, Int>()
                val titleIdxMap = HashMap<String, Int>()
                for (rec in cleanSurvivors) {
                    val bv = ContentUrlHelper.extractBvid(rec.sourceUrl)?.lowercase()
                    val normTitle = rec.title.trim().lowercase()
                        .replace(Regex("[\\s\\p{Punct}，。！？、：；“”‘’【】（）《》…]+"), "")
                    val existingIdx = (if (bv != null) bvIdxMap[bv] else null)
                        ?: (if (normTitle.isNotEmpty()) titleIdxMap[normTitle] else null)
                    val targetIdx = if (existingIdx != null) {
                        groups[existingIdx].add(rec)
                        existingIdx
                    } else {
                        groups.add(mutableListOf(rec))
                        groups.lastIndex
                    }
                    if (bv != null) bvIdxMap[bv] = targetIdx
                    if (normTitle.isNotEmpty()) titleIdxMap[normTitle] = targetIdx
                }

                val mergedSurvivors = mutableListOf<com.intentguard.app.data.db.AttentionRecordEntity>()
                for (group in groups) {
                    if (group.size <= 1) {
                        mergedSurvivors.add(group.first())
                        continue
                    }
                    // Keep the richest record (preferring exact URL, userNote, specific topicLabel, latest timestamp)
                    val primary = group.sortedWith(
                        compareByDescending<com.intentguard.app.data.db.AttentionRecordEntity> { it.userNote.isNotBlank() }
                            .thenByDescending { ContentUrlHelper.isExactContentUrl(it.sourceUrl) }
                            .thenByDescending { it.topicLabel !in setOf("生活", "日常", "其他") }
                            .thenByDescending { it.createdAt }
                    ).first()
                    val totalDuration = group.sumOf { it.durationSeconds.coerceAtLeast(10) }
                    val bestUrl = group.firstOrNull { ContentUrlHelper.isExactContentUrl(it.sourceUrl) }?.sourceUrl ?: primary.sourceUrl
                    val bestNote = group.map { it.userNote.trim() }.filter { it.isNotBlank() }.distinct().joinToString("\n")
                    val bestAuthor = group.firstOrNull { it.author.isNotBlank() }?.author.orEmpty()
                    val mergedTags = LinkedHashSet<String>().apply {
                        group.forEach { r ->
                            LocalTopicClassifier.parseTagsJson(r.tagsJson).forEach { add(it) }
                            LocalTopicClassifier.extractFineTags(r.title, r.author, r.topicLabel, r.tagsJson).forEach { add(it) }
                        }
                    }.take(6).toList()
                    val resolvedDomain = LocalTopicClassifier.resolveDomain(
                        primary.domain, primary.title, primary.topicLabel, bestAuthor, Json.encodeToString(mergedTags)
                    )
                    val refinedTopic = LocalTopicClassifier.refineSubTopic(
                        primary.topicLabel, primary.title, bestAuthor, resolvedDomain, pageTags = mergedTags
                    )
                    val latestTs = group.maxOf { it.createdAt }

                    dao.updateMergedRecord(
                        id = primary.id,
                        durationSeconds = totalDuration,
                        sourceUrl = bestUrl,
                        tagsJson = Json.encodeToString(mergedTags.ifEmpty { listOf(refinedTopic) }),
                        author = bestAuthor,
                        domain = resolvedDomain.name,
                        topicLabel = refinedTopic,
                        userNote = bestNote,
                        createdAt = latestTs
                    )
                    for (dup in group) {
                        if (dup.id != primary.id) dao.deleteById(dup.id)
                    }
                    mergedSurvivors.add(
                        primary.copy(
                            durationSeconds = totalDuration,
                            sourceUrl = bestUrl,
                            tagsJson = Json.encodeToString(mergedTags.ifEmpty { listOf(refinedTopic) }),
                            author = bestAuthor,
                            domain = resolvedDomain.name,
                            topicLabel = refinedTopic,
                            userNote = bestNote,
                            createdAt = latestTs
                        )
                    )
                }

                // 3. Gentle background backfill of verified direct BV links + official tags for recent Bilibili records
                val needBackfill = mergedSurvivors
                    .filter { it.sourceApp.contains("bili", ignoreCase = true) && !ContentUrlHelper.isExactContentUrl(it.sourceUrl) }
                    .sortedByDescending { it.createdAt }
                    .take(15)

                for (rec in needBackfill) {
                    val resolved = BilibiliLinkResolver.resolveExactBilibiliVideo(
                        title = rec.title,
                        author = rec.author,
                        fetchOfficialTags = true
                    )
                    if (resolved != null) {
                        val mergedTags = LinkedHashSet<String>().apply {
                            resolved.officialTags.forEach { add(it) }
                            LocalTopicClassifier.parseTagsJson(rec.tagsJson).forEach { add(it) }
                        }.take(6).toList()
                        val resolvedDomain = LocalTopicClassifier.resolveDomain(
                            rec.domain, rec.title, rec.topicLabel, rec.author.ifBlank { resolved.matchedAuthor },
                            Json.encodeToString(mergedTags)
                        )
                        val refinedTopic = LocalTopicClassifier.refineSubTopic(
                            rec.topicLabel, rec.title, rec.author.ifBlank { resolved.matchedAuthor },
                            resolvedDomain, pageTags = mergedTags
                        )
                        dao.updateMergedRecord(
                            id = rec.id,
                            durationSeconds = rec.durationSeconds,
                            sourceUrl = resolved.canonicalUrl,
                            tagsJson = Json.encodeToString(mergedTags.ifEmpty { listOf(refinedTopic) }),
                            author = rec.author.ifBlank { resolved.matchedAuthor },
                            domain = resolvedDomain.name,
                            topicLabel = refinedTopic,
                            userNote = rec.userNote,
                            createdAt = rec.createdAt
                        )
                    }
                    delay(450L)
                }
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun latestSettingsSnapshot(): GuardSettings {
        return try {
            settingsRepository.settingsFlow.first()
        } catch (_: Throwable) {
            GuardSettings()
        }
    }

    @Synchronized
    fun ensureOverlayManager(): OverlayManager {
        overlayManager?.let { return it }
        val mgr = OverlayManager(
            context = this,
            onUnveiled = { card, verdict ->
                pipeline.markUnveiledInSession(card.cardKey)
                appScope.launch {
                    val s = latestSettingsSnapshot()
                    pipeline.recordUserAction(card, verdict, GuardEventAction.UNVEILED_HOLD, s)
                    ServiceStatusBus.rescanRequests.tryEmit(Unit)
                }
            },
            onCalibrateAllow = { card, verdict ->
                appScope.launch {
                    val s = latestSettingsSnapshot()
                    pipeline.calibrateAllowAuthorOrTitle(card)
                    pipeline.recordUserAction(card, verdict, GuardEventAction.CALIBRATED_FALSE_POSITIVE, s)
                    ServiceStatusBus.rescanRequests.tryEmit(Unit)
                }
            },
            onScrollPassthrough = { sx, sy, ex, ey, durMs ->
                ServiceStatusBus.scrollPassthroughRequests.tryEmit(floatArrayOf(sx, sy, ex, ey, durMs.toFloat()))
            },
            onSelectMode = { modeId ->
                appScope.launch {
                    settingsRepository.setActiveMode(modeId)
                }
            },
            onTogglePause15m = {
                appScope.launch {
                    val s = latestSettingsSnapshot()
                    if (s.isCurrentlyPaused()) {
                        settingsRepository.resumeNow()
                    } else {
                        settingsRepository.pauseForMinutes(15)
                    }
                }
            },
            onToggleAutoExitBlocked = {
                appScope.launch {
                    val s = latestSettingsSnapshot()
                    settingsRepository.setAutoExitBlockedVideo(!s.autoExitBlockedVideo)
                }
            },
            onToggleGentleDriftReminder = {
                appScope.launch {
                    val s = latestSettingsSnapshot()
                    settingsRepository.setGentleDriftReminderEnabled(!s.gentleDriftReminderEnabled)
                }
            },
            onRequestRescan = {
                ServiceStatusBus.rescanRequests.tryEmit(Unit)
            },
            onPillPositionSaved = { yFrac, onRight ->
                appScope.launch {
                    settingsRepository.setPillPosition(yFrac, onRight)
                }
            }
        )
        overlayManager = mgr
        return mgr
    }

    fun syncOverlayService(settings: GuardSettings) {
        OverlayForegroundService.sync(
            context = this,
            shouldRun = settings.guardEnabled && settings.floatingPillEnabled
        )
    }
}
