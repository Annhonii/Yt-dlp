package com.annhonii.dhaara

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/** Keeps the process alive while there is something to download. */
class DownloadService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    private val tick = object : Runnable {
        override fun run() {
            if (!Downloads.hasWork()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            Downloads.schedule()
            getSystemService(NotificationManager::class.java).notify(1, notification())
            wakeLock?.acquire(60_000)
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("downloads", "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dhaara:download")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_NOT_STICKY
    }

    // Android 15+ limits data-sync services; pause cleanly instead of being killed.
    override fun onTimeout(startId: Int, fgsType: Int) {
        Downloads.pauseAll()
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val active = Downloads.tasks.value.filter { it.status == Status.RUNNING }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val first = active.firstOrNull()
        return Notification.Builder(this, "downloads")
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(if (active.size > 1) "${active.size} downloads" else first?.title ?: "Waiting to download")
            .setContentText(first?.let { "${it.stage} ${size(it.speed)}/s" } ?: "")
            .setProgress(100, first.percent(), first == null || first.total <= 0)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun Task?.percent() = if (this == null || total <= 0) 0 else (done * 100 / total).toInt()
}

fun size(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    else -> "${bytes / 1024} KB"
}
