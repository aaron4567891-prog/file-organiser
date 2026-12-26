package com.fileorganiser.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.fileorganiser.MainActivity
import com.fileorganiser.R
import com.fileorganiser.core.Target
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Keeps the process alive (and the CPU awake) while conversions run. */
class ConversionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var observing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FileOrganiser:convert")
            .apply { acquire(6 * 60 * 60 * 1000L) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            ConversionManager.cancelAll()
        }
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(ConversionManager.state.value),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (!observing) {
            observing = true
            scope.launch {
                ConversionManager.state.collectLatest { state ->
                    if (!state.running) {
                        ServiceCompat.stopForeground(this@ConversionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        showDoneNotification(state)
                        stopSelf()
                    } else {
                        NotificationManagerCompat.from(this@ConversionService).let { nm ->
                            if (nm.areNotificationsEnabled()) {
                                try {
                                    nm.notify(NOTIFICATION_ID, buildNotification(state))
                                } catch (_: SecurityException) {
                                }
                            }
                        }
                        kotlinx.coroutines.delay(500) // throttle notification updates
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildNotification(state: ConversionState) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_disc)
            .setContentTitle(state.current?.game?.title ?: getString(R.string.app_name))
            .setContentText(
                buildString {
                    append(state.status.ifEmpty { "Working…" })
                    if (state.queued > 0) append(" · ${state.queued} more queued")
                }
            )
            .setProgress(1000, (state.progress * 1000).toInt(), state.current?.kind == Target.M3U)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .addAction(
                0, "Cancel",
                PendingIntent.getService(
                    this, 1, Intent(this, ConversionService::class.java).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

    private fun showDoneNotification(state: ConversionState) {
        val nm = NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled() || state.results.isEmpty()) return
        val failed = state.results.count { !it.success }
        val text = if (failed == 0) "All tasks finished" else "$failed task(s) failed"
        try {
            nm.notify(
                DONE_NOTIFICATION_ID,
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_disc)
                    .setContentTitle(getString(R.string.app_name))
                    .setContentText(text)
                    .setContentIntent(contentIntent())
                    .setAutoCancel(true)
                    .build(),
            )
        } catch (_: SecurityException) {
        }
    }

    companion object {
        private const val CHANNEL_ID = "conversion"
        private const val NOTIFICATION_ID = 1
        private const val DONE_NOTIFICATION_ID = 2
        private const val ACTION_CANCEL = "com.fileorganiser.CANCEL"

        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Conversions", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }
}
