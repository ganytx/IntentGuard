package com.intentguard.app

import android.app.Application
import com.intentguard.app.data.db.IntentDatabase
import com.intentguard.app.data.model.GuardEventAction
import com.intentguard.app.data.model.GuardSettings
import com.intentguard.app.data.prefs.SettingsRepository
import com.intentguard.app.engine.IntentDecisionPipeline
import com.intentguard.app.engine.OpenAiCompatibleBackend
import com.intentguard.app.overlay.OverlayManager
import com.intentguard.app.platform.InferenceBackend
import com.intentguard.app.service.OverlayForegroundService
import com.intentguard.app.service.ServiceStatusBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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
