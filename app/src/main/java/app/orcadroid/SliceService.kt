package app.orcadroid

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

/**
 * Keeps the app process in the foreground while a slice runs, so Android does not stop it when the user switches apps.
 * The slice itself runs in MainActivity; this only holds the notification with its progress.
 */
class SliceService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = notification(this, intent?.getIntExtra(EXTRA_PERCENT, 0) ?: 0, intent?.getStringExtra(EXTRA_TEXT).orEmpty())
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, n)
        return START_NOT_STICKY
    }

    companion object {
        private const val ID = 1
        private const val CHANNEL = "slicing"
        private const val EXTRA_PERCENT = "percent"
        private const val EXTRA_TEXT = "text"

        fun start(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Slicing", NotificationManager.IMPORTANCE_LOW))
            runCatching { context.startForegroundService(Intent(context, SliceService::class.java)) }
        }

        /** Progress in the notification (NotificationManager updates the shown one in place). */
        fun update(context: Context, percent: Int, text: String) {
            runCatching { context.getSystemService(NotificationManager::class.java).notify(ID, notification(context, percent, text)) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SliceService::class.java))
        }

        private fun notification(context: Context, percent: Int, text: String): Notification {
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Slicing")
                .setContentText(text.ifEmpty { "Starting" })
                .setProgress(100, percent, false)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(open)
                .build()
        }
    }
}
