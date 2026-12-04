package com.openradar.app.engine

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
import androidx.core.app.NotificationCompat
import com.openradar.app.MainActivity
import com.openradar.app.OpenRadarApp
import com.openradar.app.R

/**
 * Foreground location service keeping the shared [RadarEngineController] alive
 * across split-screen multitasking, floating HUD overlays, and Android Auto projection.
 */
class RadarEngineService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            (application as OpenRadarApp).engineController.stopSensors()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        (application as OpenRadarApp).engineController.startSensors()
        return START_STICKY
    }

    override fun onDestroy() {
        (application as OpenRadarApp).engineController.stopSensors()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "OpenRadar Live Engine",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps high-rate GPS, radar detector, and alert feeds active."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenRadar Active")
            .setContentText("60 FPS Tactical HUD & High-Rate GPS running")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "openradar_engine"
        private const val NOTIF_ID = 4101
        const val ACTION_START = "com.openradar.app.action.START_ENGINE"
        const val ACTION_STOP = "com.openradar.app.action.STOP_ENGINE"

        fun start(context: Context) {
            val intent = Intent(context, RadarEngineService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context, RadarEngineService::class.java).setAction(ACTION_STOP)
                context.startService(intent)
            }
        }
    }
}
