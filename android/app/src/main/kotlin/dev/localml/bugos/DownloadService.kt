package dev.localml.bugos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.localml.bugos.core.DownloadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Keeps model downloads running, with a progress notification, while BugOS is in the background. */
class DownloadService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, notification("Preparing…", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        scope.launch {
            (application as BugOSApp).transfers.collectLatest { all ->
                val active = all.values.filter { it.status != DownloadStatus.Failed }
                if (active.isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return@collectLatest }
                val d = active.first()
                val title = if (d.status == DownloadStatus.Verifying) "Checking ${d.name}" else "Downloading ${d.name}"
                manager.notify(ID, notification(title, (d.fraction * 100).toInt(), d.status == DownloadStatus.Verifying))
            }
        }
    }

    private fun notification(title: String, percent: Int, indeterminate: Boolean): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(if (indeterminate) null else "$percent%")
            .setProgress(100, percent, indeterminate)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 1
        fun start(context: Context) { runCatching { context.startForegroundService(Intent(context, DownloadService::class.java)) } }
    }
}
