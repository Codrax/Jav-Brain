package jav.brain.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat

/**
 * Release build: Android requires a notification while a foreground service runs, so this is the smallest
 * allowed one: silent, minimum importance (no status-bar icon), no details.
 */
object NotificationLook {
    private const val CHANNEL = "brain_min"

    fun build(context: Context, stop: PendingIntent): Notification {
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Assistant brain", NotificationManager.IMPORTANCE_MIN))
        return NotificationCompat.Builder(context, CHANNEL)
            .setContentTitle("Jav")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }
}
