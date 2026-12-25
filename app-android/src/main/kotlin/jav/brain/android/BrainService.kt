package jav.brain.android

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Keeps the brain (HTTP server + language model) running so the VPU can reach it. */
class BrainService : Service() {

    override fun onCreate() {
        super.onCreate()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), type)
        BrainHolder.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        BrainHolder.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, BrainService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        // Debug: detailed, tap opens the debug UI. Release: minimal and silent (src/debug vs src/release).
        return NotificationLook.build(this, stop)
    }

    companion object {
        private const val NOTIFICATION_ID = 7740
        private const val ACTION_STOP = "jav.brain.STOP"

        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, BrainService::class.java))
        fun stop(context: Context) = context.stopService(Intent(context, BrainService::class.java))
    }
}
