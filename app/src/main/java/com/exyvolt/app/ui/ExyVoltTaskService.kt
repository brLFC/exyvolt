package com.exyvolt.app.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import com.exyvolt.app.R

/**
 * Foreground service + partial WakeLock guarding long-running hardware operations (Auto-Sweep,
 * Silicon DNA, Efficiency Map, Power Calibration) against Android App Standby / One UI Freezer.
 * Displays live progress and a one-tap Stop action in the status bar.
 */
class ExyVoltTaskService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ExyVolt:HardwareTask")?.apply {
            setReferenceCounted(false)
            acquire(MAX_WAKELOCK_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_FROM_NOTIF) {
            // Keep the service and wake lock until the engine finishes its cleanup.
            val stop = onStopRequested
            if (stop != null) stop() else stopSelf(startId)
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.app_name)
        val detail = intent?.getStringExtra(EXTRA_DETAIL).orEmpty()
        val pct = intent?.getIntExtra(EXTRA_PCT, -1) ?: -1
        val notif = buildNotification(title, detail, pct)
        runCatching {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }.onFailure {
            runCatching { startForeground(NOTIF_ID, notif) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
        super.onDestroy()
    }

    private fun buildNotification(title: String, detail: String, pct: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ExyVoltTaskService::class.java).apply { action = ACTION_STOP_FROM_NOTIF },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(detail.ifBlank { getString(R.string.notif_task_running) })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, getString(R.string.action_stop), stopIntent).build()
            )
        if (pct in 0..100) {
            builder.setProgress(100, pct, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "exyvolt_hw_task"
        private const val NOTIF_ID = 7001
        private const val MAX_WAKELOCK_MS = 25 * 60 * 1000L
        private const val ACTION_STOP_FROM_NOTIF = "com.exyvolt.app.ACTION_STOP_HW_TASK"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_PCT = "pct"

        @Volatile
        private var active = false

        @Volatile
        private var lastUpdateMs = 0L

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notif_channel_tasks),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }

        fun start(context: Context, title: String, detail: String, progress: Float = -1f, onStop: () -> Unit) {
            onStopRequested = onStop
            active = true
            lastUpdateMs = android.os.SystemClock.elapsedRealtime()
            val intent = Intent(context, ExyVoltTaskService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PCT, if (progress in 0f..1f) (progress * 100f).toInt() else -1)
            }
            runCatching { context.startForegroundService(intent) }.onFailure {
                active = false
                onStopRequested = null
            }
        }

        fun update(context: Context, title: String, detail: String, progress: Float) {
            if (!active) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastUpdateMs < 900L && progress < 0.99f) return
            lastUpdateMs = now
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(context)
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val stopIntent = PendingIntent.getService(
                context,
                1,
                Intent(context, ExyVoltTaskService::class.java).apply { action = ACTION_STOP_FROM_NOTIF },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val pct = (progress * 100f).toInt().coerceIn(0, 100)
            val notif = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(detail)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, false)
                .setContentIntent(openIntent)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.action_stop), stopIntent).build())
                .build()
            runCatching { nm.notify(NOTIF_ID, notif) }
        }

        fun stop(context: Context) {
            active = false
            onStopRequested = null
            runCatching { context.stopService(Intent(context, ExyVoltTaskService::class.java)) }
        }
    }
}
