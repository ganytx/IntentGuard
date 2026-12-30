package com.intentguard.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.intentguard.app.IntentGuardApplication
import com.intentguard.app.MainActivity
import com.intentguard.app.R
import com.intentguard.app.overlay.Haptics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 净流 · 常驻悬浮胶囊前台服务。
 * 只要用户开启「净流」且授予了悬浮窗权限，即使尚未打开 B 站或尚未授无障碍权限，
 * 悬浮胶囊也会立即优雅地出现在屏幕边缘，并随时监听切换、暂停与重扫。
 */
class OverlayForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundSafe()

        val app = application as IntentGuardApplication
        app.ensureOverlayManager()

        scope.launch {
            app.settingsRepository.settingsFlow.collectLatest { settings ->
                Haptics.enabled = settings.hapticsEnabled
                if (!settings.guardEnabled || !settings.floatingPillEnabled || !Settings.canDrawOverlays(this@OverlayForegroundService)) {
                    app.overlayManager?.hide()
                    stopSelf()
                    return@collectLatest
                }
                val status = ServiceStatusBus.status.value
                app.overlayManager?.syncGlobalPill(
                    settings = settings,
                    inTarget = BilibiliNodeParser.isTargetPackage(status.activePackage),
                    blockedCount = status.activeBlockedCount
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as IntentGuardApplication
        if (intent?.action == ACTION_STOP) {
            app.overlayManager?.hide()
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundSafe()
        app.ensureOverlayManager()
        scope.launch {
            val s = app.latestSettingsSnapshot()
            if (s.guardEnabled && s.floatingPillEnabled && Settings.canDrawOverlays(this@OverlayForegroundService)) {
                val status = ServiceStatusBus.status.value
                app.overlayManager?.syncGlobalPill(
                    settings = s,
                    inTarget = BilibiliNodeParser.isTargetPackage(status.activePackage),
                    blockedCount = status.activeBlockedCount
                )
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val app = application as IntentGuardApplication
        app.overlayManager?.hide()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafe() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Throwable) {
            try {
                startForeground(NOTIF_ID, notification)
            } catch (_: Throwable) {
            }
        }
    }

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "净流常驻守卫",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持净流悬浮胶囊与过滤服务稳定运行"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("净流运行中")
            .setContentText("轻点屏幕边缘胶囊可快速切换专注模式或暂停")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "jingliu_guard_channel"
        private const val NOTIF_ID = 1008
        private const val ACTION_STOP = "com.intentguard.app.ACTION_STOP_OVERLAY"

        fun sync(context: Context, shouldRun: Boolean) {
            if (shouldRun && Settings.canDrawOverlays(context)) {
                val intent = Intent(context, OverlayForegroundService::class.java)
                try {
                    ContextCompat.startForegroundService(context, intent)
                } catch (_: Throwable) {
                }
            } else {
                try {
                    context.stopService(Intent(context, OverlayForegroundService::class.java))
                } catch (_: Throwable) {
                }
            }
        }
    }
}
