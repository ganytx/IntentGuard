package com.intentguard.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.intentguard.app.IntentGuardApplication
import com.intentguard.app.data.db.AttentionRecordEntity
import com.intentguard.app.data.db.CalibrationRuleEntity
import com.intentguard.app.data.db.GuardEventEntity
import com.intentguard.app.data.model.ApiProviderPreset
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.BlurIntensity
import com.intentguard.app.data.model.CardSnapshot
import com.intentguard.app.data.model.CardVerdict
import com.intentguard.app.data.model.ConnectionTestResult
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.KnowledgeDomain
import com.intentguard.app.data.model.SupportedApp
import com.intentguard.app.engine.LocalTopicClassifier
import com.intentguard.app.service.LiveServiceStatus
import com.intentguard.app.service.ServiceStatusBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as IntentGuardApplication
    val db = app.database
    val settingsRepo = app.settingsRepository
    val pipeline = app.pipeline
    val llmBackend = app.llmBackend

    val settings: StateFlow<GuardSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GuardSettings())

    val realRecords: StateFlow<List<AttentionRecordEntity>> = db.attentionRecordDao()
        .observeRealRecords()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentEvents: StateFlow<List<GuardEventEntity>> = db.guardEventDao()
        .observeRecent(120)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val calibrationRules: StateFlow<List<CalibrationRuleEntity>> = db.calibrationRuleDao()
        .observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val serviceStatus: StateFlow<LiveServiceStatus> = ServiceStatusBus.status

    private val _apiTestResult = MutableStateFlow<ConnectionTestResult?>(null)
    val apiTestResult: StateFlow<ConnectionTestResult?> = _apiTestResult.asStateFlow()

    private val _isTestingApi = MutableStateFlow(false)
    val isTestingApi: StateFlow<Boolean> = _isTestingApi.asStateFlow()

    private val _dailyReflection = MutableStateFlow<String?>(null)
    val dailyReflection: StateFlow<String?> = _dailyReflection.asStateFlow()

    private val _isGeneratingReflection = MutableStateFlow(false)
    val isGeneratingReflection: StateFlow<Boolean> = _isGeneratingReflection.asStateFlow()

    // Settings mutators
    fun setGuardEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepo.setGuardEnabled(enabled) }
    fun pauseForMinutes(min: Int) = viewModelScope.launch { settingsRepo.pauseForMinutes(min) }
    fun resumeNow() = viewModelScope.launch { settingsRepo.resumeNow() }
    fun setStudyMode(enabled: Boolean) = viewModelScope.launch { settingsRepo.setStudyMode(enabled) }
    fun setCurrentIntent(intent: String) = viewModelScope.launch { settingsRepo.setCurrentIntent(intent) }
    fun toggleCategory(cat: BlockCategory, enabled: Boolean) = viewModelScope.launch { settingsRepo.toggleCategory(cat, enabled) }
    fun toggleSupportedApp(app: SupportedApp, enabled: Boolean) = viewModelScope.launch { settingsRepo.toggleSupportedApp(app, enabled) }
    fun setCustomRules(rules: String) = viewModelScope.launch { settingsRepo.setCustomRules(rules) }
    fun setBlurIntensity(intensity: BlurIntensity) = viewModelScope.launch { settingsRepo.setBlurIntensity(intensity) }
    fun setHoldToUnveilMs(ms: Long) = viewModelScope.launch { settingsRepo.setHoldToUnveilMs(ms) }
    fun setHapticsEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepo.setHapticsEnabled(enabled) }
    fun setFloatingPillEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepo.setFloatingPillEnabled(enabled) }
    fun setAutoExitBlockedVideo(enabled: Boolean) = viewModelScope.launch { settingsRepo.setAutoExitBlockedVideo(enabled) }
    fun setGentleDriftReminderEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepo.setGentleDriftReminderEnabled(enabled) }
    fun connectMemoryStars(keyA: String, keyB: String) = viewModelScope.launch { settingsRepo.addManualEdge(keyA, keyB) }
    fun disconnectMemoryStars(keyA: String, keyB: String) = viewModelScope.launch { settingsRepo.removeManualOrAutoEdge(keyA, keyB) }
    fun setShowDemoConstellation(show: Boolean) = viewModelScope.launch { settingsRepo.setShowDemoConstellation(show) }
    fun setShowBlockedOrbitDust(show: Boolean) = viewModelScope.launch { settingsRepo.setShowBlockedOrbitDust(show) }
    fun setDebugModeEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepo.setDebugModeEnabled(enabled) }

    fun setActiveMode(modeId: String) = viewModelScope.launch {
        settingsRepo.setActiveMode(modeId)
        pipeline.clearAllCaches()
    }

    fun saveCustomMode(profile: com.intentguard.app.data.model.FocusModeProfile) = viewModelScope.launch {
        settingsRepo.upsertMode(profile, activateAfterSave = true)
        pipeline.clearAllCaches()
    }

    fun deleteCustomMode(modeId: String) = viewModelScope.launch {
        settingsRepo.deleteMode(modeId)
        pipeline.clearAllCaches()
    }

    fun saveCustomSystemPrompt(prompt: String) = viewModelScope.launch {
        settingsRepo.setCustomSystemPrompt(prompt.trim())
        pipeline.clearAllCaches()
    }

    fun saveApiConfig(preset: ApiProviderPreset, baseUrl: String, apiKey: String, model: String) {
        viewModelScope.launch {
            settingsRepo.setApiConfig(preset, baseUrl, apiKey, model)
            pipeline.clearAllCaches()
            _apiTestResult.value = null
        }
    }

    fun testApiConnection(preset: ApiProviderPreset, baseUrl: String, apiKey: String, model: String) {
        viewModelScope.launch {
            _isTestingApi.value = true
            _apiTestResult.value = null
            val probeSettings = settings.value.copy(
                apiPreset = preset,
                apiBaseUrl = baseUrl.trim(),
                apiKey = apiKey.trim(),
                apiModel = model.trim()
            )
            _apiTestResult.value = llmBackend.testConnection(probeSettings)
            _isTestingApi.value = false
        }
    }

    // Attention Records CRUD
    fun addManualAttentionRecord(
        title: String,
        author: String,
        domain: KnowledgeDomain,
        topicLabel: String,
        durationMinutes: Int,
        note: String,
        sourceUrl: String = "",
        tagsRaw: String = ""
    ) {
        viewModelScope.launch {
            val cleanTitle = title.trim()
            if (cleanTitle.isEmpty()) return@launch
            val parsedUserTags = tagsRaw.split(',', '，', '、', ' ', '#')
                .map { LocalTopicClassifier.cleanTag(it) }
                .filter { LocalTopicClassifier.isUsefulTag(it) }
                .distinct()
            val cleanTopic = topicLabel.trim().ifBlank {
                parsedUserTags.firstOrNull()
                    ?: LocalTopicClassifier.refineSubTopic("", cleanTitle, author, domain)
            }
            val finalTags = LinkedHashSet<String>().apply {
                add(cleanTopic)
                addAll(parsedUserTags)
                addAll(LocalTopicClassifier.extractFineTags(cleanTitle, author, cleanTopic))
            }.take(6).toList()

            db.attentionRecordDao().insert(
                AttentionRecordEntity(
                    title = cleanTitle,
                    author = author.trim(),
                    sourceApp = "手动记录",
                    sourceUrl = sourceUrl.trim(),
                    domain = domain.name,
                    topicLabel = cleanTopic,
                    tagsJson = Json.encodeToString(finalTags),
                    durationSeconds = durationMinutes.coerceIn(1, 480) * 60,
                    userNote = note.trim(),
                    isDemo = false,
                    createdAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun updateRecordNote(recordId: Long, note: String) {
        if (recordId < 0) return // Demo records are immutable in-memory samples
        viewModelScope.launch {
            db.attentionRecordDao().updateNote(recordId, note.trim())
        }
    }

    fun updateRecordUrl(recordId: Long, url: String) {
        if (recordId < 0) return
        viewModelScope.launch {
            db.attentionRecordDao().updateSourceUrl(recordId, url.trim())
        }
    }

    fun deleteRecord(recordId: Long) {
        if (recordId < 0) return
        viewModelScope.launch {
            db.attentionRecordDao().deleteById(recordId)
        }
    }

    // Event feedback & calibration
    fun markEventFalsePositive(event: GuardEventEntity) {
        viewModelScope.launch {
            db.guardEventDao().updateAction(event.id, GuardEventAction.CALIBRATED_FALSE_POSITIVE.name)
            pipeline.calibrateAllowAuthorOrTitle(
                CardSnapshot(cardKey = event.cardKey, title = event.title, author = event.author)
            )
        }
    }

    fun markEventConfirmed(event: GuardEventEntity) {
        viewModelScope.launch {
            db.guardEventDao().updateAction(event.id, GuardEventAction.CALIBRATED_CONFIRMED.name)
        }
    }

    fun deleteCalibrationRule(id: Long) {
        viewModelScope.launch {
            db.calibrationRuleDao().deleteById(id)
            pipeline.clearAllCaches()
        }
    }

    // Daily AI Reflection
    fun requestDailyReflection(records: List<AttentionRecordEntity>, blockedCount: Int) {
        viewModelScope.launch {
            _isGeneratingReflection.value = true
            val result = llmBackend.generateDailyReflection(records, blockedCount, settings.value)
            _dailyReflection.value = result ?: if (!settings.value.hasValidApiConfig) {
                "本地统计：累计专注 ${records.sumOf { it.durationSeconds } / 60} 分钟，过滤 $blockedCount 条噪声。配置模型密钥后可生成文字回顾。"
            } else {
                "暂无法生成回顾，请检查模型连接。"
            }
            _isGeneratingReflection.value = false
        }
    }

    // Maintenance
    fun clearCaches() {
        viewModelScope.launch {
            db.verdictCacheDao().deleteAll()
            pipeline.clearAllCaches()
        }
    }

    fun clearAllLocalData() {
        viewModelScope.launch {
            db.attentionRecordDao().deleteAll()
            db.guardEventDao().deleteAll()
            db.calibrationRuleDao().deleteAll()
            db.verdictCacheDao().deleteAll()
            pipeline.clearAllCaches()
            _dailyReflection.value = null
        }
    }
}
