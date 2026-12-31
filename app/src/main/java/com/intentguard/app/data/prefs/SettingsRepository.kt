package com.intentguard.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.intentguard.app.data.model.ApiProviderPreset
import com.intentguard.app.data.model.BlockCategory
import com.intentguard.app.data.model.BlurIntensity
import com.intentguard.app.data.model.BuiltInModes
import com.intentguard.app.data.model.FocusModeProfile
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.model.ManualEdgeOverride
import com.intentguard.app.data.model.SupportedApp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.intentGuardDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "intent_guard_prefs"
)

class SettingsRepository(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private object Keys {
        val GUARD_ENABLED = booleanPreferencesKey("guard_enabled")
        val PAUSED_UNTIL = longPreferencesKey("paused_until_ms")
        val STUDY_MODE = booleanPreferencesKey("study_mode")
        val ACTIVE_MODE_ID = stringPreferencesKey("active_mode_id")
        val MODES_JSON = stringPreferencesKey("modes_json")
        val CURRENT_INTENT = stringPreferencesKey("current_intent")
        val ENABLED_CATEGORIES = stringSetPreferencesKey("enabled_categories")
        val ENABLED_APPS = stringSetPreferencesKey("enabled_apps")
        val CUSTOM_RULES = stringPreferencesKey("custom_rules")
        val CUSTOM_SYSTEM_PROMPT = stringPreferencesKey("custom_system_prompt")
        val BLUR_INTENSITY = stringPreferencesKey("blur_intensity")
        val HOLD_TO_UNVEIL_MS = longPreferencesKey("hold_to_unveil_ms")
        val HAPTICS_ENABLED = booleanPreferencesKey("haptics_enabled")
        val FLOATING_PILL_ENABLED = booleanPreferencesKey("floating_pill_enabled")
        val AUTO_EXIT_BLOCKED = booleanPreferencesKey("auto_exit_blocked_video")
        val GENTLE_DRIFT_REMINDER = booleanPreferencesKey("gentle_drift_reminder_enabled")
        val MIN_WATCH_SEC = intPreferencesKey("min_watch_record_sec")
        val API_PRESET = stringPreferencesKey("api_preset")
        val API_BASE_URL = stringPreferencesKey("api_base_url")
        val API_KEY_ENC = stringPreferencesKey("api_key_enc")
        val API_MODEL = stringPreferencesKey("api_model")
        val SHOW_DEMO_CONSTELLATION = booleanPreferencesKey("show_demo_constellation")
        val SHOW_BLOCKED_DUST = booleanPreferencesKey("show_blocked_dust")
        val DEBUG_MODE = booleanPreferencesKey("debug_mode")
        val PILL_Y_FRACTION = floatPreferencesKey("pill_y_fraction")
        val PILL_ON_RIGHT = booleanPreferencesKey("pill_on_right")
        val MANUAL_EDGE_OVERRIDES_JSON = stringPreferencesKey("manual_edge_overrides_json")
    }

    private val defaultCategories = setOf(
        BlockCategory.EMOTIONAL_POLARIZATION.name,
        BlockCategory.ANXIETY_MONGERING.name,
        BlockCategory.CLICKBAIT_SENSATIONAL.name,
        BlockCategory.LOW_EFFORT_SLOP.name
    )

    private val defaultApps = SupportedApp.defaultEnabled.map { it.name }.toSet()

    val settingsFlow: Flow<GuardSettings> = context.intentGuardDataStore.data.map { prefs ->
        val rawCats = prefs[Keys.ENABLED_CATEGORIES] ?: defaultCategories
        val parsedCats = rawCats.mapNotNull { name ->
            BlockCategory.entries.firstOrNull { it.name == name && it.isUserToggleable }
        }.toSet()

        val rawApps = prefs[Keys.ENABLED_APPS] ?: defaultApps
        val parsedApps = rawApps.mapNotNull { SupportedApp.fromRaw(it) }.toSet()

        val modes = parseModes(prefs[Keys.MODES_JSON])
        val activeModeId = prefs[Keys.ACTIVE_MODE_ID]?.takeIf { id -> modes.any { it.id == id } }
            ?: BuiltInModes.ID_STANDARD

        val preset = ApiProviderPreset.fromRaw(prefs[Keys.API_PRESET])
        GuardSettings(
            guardEnabled = prefs[Keys.GUARD_ENABLED] ?: true,
            pausedUntilEpochMs = prefs[Keys.PAUSED_UNTIL] ?: 0L,
            studyMode = prefs[Keys.STUDY_MODE] ?: false,
            activeModeId = activeModeId,
            modes = modes,
            currentIntent = prefs[Keys.CURRENT_INTENT] ?: "",
            enabledCategories = parsedCats,
            enabledApps = parsedApps,
            customRulesText = prefs[Keys.CUSTOM_RULES] ?: "",
            customSystemPrompt = prefs[Keys.CUSTOM_SYSTEM_PROMPT] ?: "",
            blurIntensity = BlurIntensity.fromRaw(prefs[Keys.BLUR_INTENSITY]),
            holdToUnveilMs = prefs[Keys.HOLD_TO_UNVEIL_MS] ?: 1200L,
            hapticsEnabled = prefs[Keys.HAPTICS_ENABLED] ?: true,
            floatingPillEnabled = prefs[Keys.FLOATING_PILL_ENABLED] ?: true,
            autoExitBlockedVideo = prefs[Keys.AUTO_EXIT_BLOCKED] ?: true,
            gentleDriftReminderEnabled = prefs[Keys.GENTLE_DRIFT_REMINDER] ?: true,
            minWatchRecordSeconds = prefs[Keys.MIN_WATCH_SEC] ?: 10,
            apiPreset = preset,
            apiBaseUrl = prefs[Keys.API_BASE_URL] ?: preset.defaultBaseUrl,
            apiKey = KeystoreCrypto.decrypt(prefs[Keys.API_KEY_ENC] ?: ""),
            apiModel = prefs[Keys.API_MODEL] ?: preset.defaultModel,
            showDemoConstellation = prefs[Keys.SHOW_DEMO_CONSTELLATION] ?: true,
            showBlockedOrbitDust = prefs[Keys.SHOW_BLOCKED_DUST] ?: true,
            debugModeEnabled = prefs[Keys.DEBUG_MODE] ?: false,
            pillYFraction = prefs[Keys.PILL_Y_FRACTION] ?: 0.28f,
            pillOnRight = prefs[Keys.PILL_ON_RIGHT] ?: true,
            manualEdgeOverrides = parseEdgeOverrides(prefs[Keys.MANUAL_EDGE_OVERRIDES_JSON])
        )
    }

    private fun parseEdgeOverrides(raw: String?): List<ManualEdgeOverride> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            json.decodeFromString<List<ManualEdgeOverride>>(raw)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseModes(raw: String?): List<FocusModeProfile> {
        if (raw.isNullOrBlank()) return BuiltInModes.defaults
        return try {
            val decoded = json.decodeFromString<List<FocusModeProfile>>(raw)
            if (decoded.isEmpty()) BuiltInModes.defaults else decoded
        } catch (_: Throwable) {
            BuiltInModes.defaults
        }
    }

    suspend fun setGuardEnabled(enabled: Boolean) {
        context.intentGuardDataStore.edit {
            it[Keys.GUARD_ENABLED] = enabled
            if (enabled) it[Keys.PAUSED_UNTIL] = 0L
        }
    }

    suspend fun pauseForMinutes(minutes: Int) {
        val until = System.currentTimeMillis() + minutes * 60_000L
        context.intentGuardDataStore.edit { it[Keys.PAUSED_UNTIL] = until }
    }

    suspend fun resumeNow() {
        context.intentGuardDataStore.edit {
            it[Keys.GUARD_ENABLED] = true
            it[Keys.PAUSED_UNTIL] = 0L
        }
    }

    suspend fun setStudyMode(enabled: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.STUDY_MODE] = enabled }
    }

    suspend fun setActiveMode(modeId: String) {
        context.intentGuardDataStore.edit { prefs ->
            prefs[Keys.ACTIVE_MODE_ID] = modeId
            val modes = parseModes(prefs[Keys.MODES_JSON])
            val chosen = modes.firstOrNull { it.id == modeId }
            prefs[Keys.STUDY_MODE] = chosen?.strictExclusive == true
        }
    }

    suspend fun upsertMode(profile: FocusModeProfile, activateAfterSave: Boolean = true) {
        context.intentGuardDataStore.edit { prefs ->
            val current = parseModes(prefs[Keys.MODES_JSON]).toMutableList()
            val idx = current.indexOfFirst { it.id == profile.id }
            if (idx >= 0) current[idx] = profile else current.add(profile)
            prefs[Keys.MODES_JSON] = json.encodeToString(current)
            if (activateAfterSave) {
                prefs[Keys.ACTIVE_MODE_ID] = profile.id
                prefs[Keys.STUDY_MODE] = profile.strictExclusive
            }
        }
    }

    suspend fun deleteMode(modeId: String) {
        if (modeId == BuiltInModes.ID_STANDARD) return
        context.intentGuardDataStore.edit { prefs ->
            val current = parseModes(prefs[Keys.MODES_JSON]).filterNot { it.id == modeId }
            prefs[Keys.MODES_JSON] = json.encodeToString(if (current.isEmpty()) BuiltInModes.defaults else current)
            if (prefs[Keys.ACTIVE_MODE_ID] == modeId) {
                prefs[Keys.ACTIVE_MODE_ID] = BuiltInModes.ID_STANDARD
                prefs[Keys.STUDY_MODE] = false
            }
        }
    }

    suspend fun setCurrentIntent(intent: String) {
        context.intentGuardDataStore.edit { it[Keys.CURRENT_INTENT] = intent }
    }

    suspend fun toggleCategory(category: BlockCategory, enabled: Boolean) {
        if (!category.isUserToggleable) return
        context.intentGuardDataStore.edit { prefs ->
            val current = (prefs[Keys.ENABLED_CATEGORIES] ?: defaultCategories).toMutableSet()
            if (enabled) current.add(category.name) else current.remove(category.name)
            prefs[Keys.ENABLED_CATEGORIES] = current
        }
    }

    suspend fun toggleSupportedApp(app: SupportedApp, enabled: Boolean) {
        context.intentGuardDataStore.edit { prefs ->
            val current = (prefs[Keys.ENABLED_APPS] ?: defaultApps).toMutableSet()
            if (enabled) current.add(app.name) else current.remove(app.name)
            prefs[Keys.ENABLED_APPS] = current
        }
    }

    suspend fun setCustomRules(rules: String) {
        context.intentGuardDataStore.edit { it[Keys.CUSTOM_RULES] = rules }
    }

    suspend fun setCustomSystemPrompt(prompt: String) {
        context.intentGuardDataStore.edit { it[Keys.CUSTOM_SYSTEM_PROMPT] = prompt }
    }

    suspend fun setBlurIntensity(intensity: BlurIntensity) {
        context.intentGuardDataStore.edit { it[Keys.BLUR_INTENSITY] = intensity.name }
    }

    suspend fun setHoldToUnveilMs(ms: Long) {
        context.intentGuardDataStore.edit { it[Keys.HOLD_TO_UNVEIL_MS] = ms }
    }

    suspend fun setHapticsEnabled(enabled: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.HAPTICS_ENABLED] = enabled }
    }

    suspend fun setFloatingPillEnabled(enabled: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.FLOATING_PILL_ENABLED] = enabled }
    }

    suspend fun setAutoExitBlockedVideo(enabled: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.AUTO_EXIT_BLOCKED] = enabled }
    }

    suspend fun setGentleDriftReminderEnabled(enabled: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.GENTLE_DRIFT_REMINDER] = enabled }
    }

    suspend fun addManualEdge(keyA: String, keyB: String) {
        if (keyA.isBlank() || keyB.isBlank() || keyA == keyB) return
        val lo = minOf(keyA, keyB)
        val hi = maxOf(keyA, keyB)
        context.intentGuardDataStore.edit { prefs ->
            val current = parseEdgeOverrides(prefs[Keys.MANUAL_EDGE_OVERRIDES_JSON])
                .filterNot { it.matches(lo, hi) }
                .toMutableList()
            current.add(ManualEdgeOverride(fromKey = lo, toKey = hi, removed = false))
            prefs[Keys.MANUAL_EDGE_OVERRIDES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun removeManualOrAutoEdge(keyA: String, keyB: String) {
        if (keyA.isBlank() || keyB.isBlank() || keyA == keyB) return
        val lo = minOf(keyA, keyB)
        val hi = maxOf(keyA, keyB)
        context.intentGuardDataStore.edit { prefs ->
            val current = parseEdgeOverrides(prefs[Keys.MANUAL_EDGE_OVERRIDES_JSON])
                .filterNot { it.matches(lo, hi) }
                .toMutableList()
            current.add(ManualEdgeOverride(fromKey = lo, toKey = hi, removed = true))
            prefs[Keys.MANUAL_EDGE_OVERRIDES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun setApiConfig(
        preset: ApiProviderPreset,
        baseUrl: String,
        apiKey: String,
        model: String
    ) {
        context.intentGuardDataStore.edit { prefs ->
            prefs[Keys.API_PRESET] = preset.name
            prefs[Keys.API_BASE_URL] = baseUrl.trim()
            prefs[Keys.API_KEY_ENC] = KeystoreCrypto.encrypt(apiKey.trim())
            prefs[Keys.API_MODEL] = model.trim()
        }
    }

    suspend fun setShowDemoConstellation(show: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.SHOW_DEMO_CONSTELLATION] = show }
    }

    suspend fun setShowBlockedOrbitDust(show: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.SHOW_BLOCKED_DUST] = show }
    }

    suspend fun setDebugModeEnabled(enabled: Boolean) {
        context.intentGuardDataStore.edit { it[Keys.DEBUG_MODE] = enabled }
    }

    suspend fun setPillPosition(yFraction: Float, onRight: Boolean) {
        context.intentGuardDataStore.edit {
            it[Keys.PILL_Y_FRACTION] = yFraction.coerceIn(0.08f, 0.85f)
            it[Keys.PILL_ON_RIGHT] = onRight
        }
    }
}
