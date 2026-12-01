package com.mahirxspencer.pixelvolumemixer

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
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MixerForegroundService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var notificationManager: NotificationManager
    private lateinit var mixerManager: VolumeMixerManager
    private lateinit var overlayController: OverlayController

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mixerManager = VolumeMixerManager.getInstance(applicationContext)
        overlayController = OverlayController(applicationContext)

        createNotificationChannel()
        val initialNotification = buildNotification("Maintaining per-app volume mixer in the background")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    initialNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, initialNotification)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to startForeground", t)
        }

        // Ensure VolumeMixerManager is initialized and connected to Shizuku
        mixerManager.ensureConnected()

        // Observe active apps to reflect current playback in the notification
        serviceScope.launch {
            mixerManager.activeApps.collectLatest { apps ->
                val text = when {
                    apps.isEmpty() -> "Ready • No active audio streams"
                    apps.size == 1 -> "Active: ${apps.first().appName}"
                    else -> "Controlling ${apps.size} apps: " + apps.joinToString(", ") { it.appName }
                }
                updateNotification(text)
            }
        }

        // Host the floating edge handle while the service is alive. Using the service keeps
        // the overlay available across Chrome/YouTube without ever pausing the activity.
        serviceScope.launch {
            mixerManager.isFloatingOverlayEnabled.collectLatest { enabled ->
                if (enabled && Settings.canDrawOverlays(this@MixerForegroundService)) {
                    overlayController.show()
                } else {
                    overlayController.hide()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            stopSelf()
            return START_NOT_STICKY
        }
        mixerManager.ensureConnected()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            overlayController.destroy()
        } catch (t: Throwable) {
            Log.d(TAG, "Overlay cleanup ignored: ${t.message}")
        }
        serviceScope.cancel()
        super.onDestroy()
        Log.d(TAG, "MixerForegroundService destroyed")
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Volume Mixer Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps per-app volume mixer active in the background"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MixerForegroundService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle("Pixel Volume Mixer")
            .setContentText(contentText)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop", stopPendingIntent)
            .build()
    }

    private fun updateNotification(contentText: String) {
        try {
            val notification = buildNotification(contentText)
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (t: Throwable) {
            Log.d(TAG, "Failed to update notification: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "MixerForegroundService"
        const val CHANNEL_ID = "channel_pixel_volume_mixer"
        const val NOTIFICATION_ID = 4040
        const val ACTION_STOP_SERVICE = "com.mahirxspencer.pixelvolumemixer.ACTION_STOP_SERVICE"

        fun start(context: Context) {
            val intent = Intent(context, MixerForegroundService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MixerForegroundService::class.java)
            context.stopService(intent)
        }
    }
}
