package com.modulardiva.ledivabridge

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
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the app process (and so the BLE links and the MQTT
 * connection held by [BoardController]) alive with the screen off or the app in the background.
 *
 * It holds no bridge logic itself. It:
 *  - shows the ongoing notification ("2/3 boards · MQTT connected") with a Stop button
 *  - holds a partial wake lock so MQTT keepalives keep going while the screen is off
 *  - asks Android to restart it if the process is killed, and then resumes the bridge
 */
class BridgeService : Service() {

    companion object {
        private const val TAG = "LEDiva-Service"
        private const val CHANNEL_ID = "bridge"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "com.modulardiva.ledivabridge.STOP"

        @Volatile var isRunning = false
            private set

        fun start(context: Context) {
            if (isRunning) return
            ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var controller: BoardController

    override fun onCreate() {
        super.onCreate()
        controller = BoardController.get(this)
        createChannel()

        try {
            val notification = buildNotification("Starting…")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // E.g. Bluetooth permission missing, or Android refusing a background start.
            Log.w(TAG, "Could not start in the foreground", e)
            controller.log("app", "!", "Background service couldn't start: ${e.message}")
            stopSelf()
            return
        }
        isRunning = true

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LEDivaBridge:bridge")
            .apply { setReferenceCounted(false); acquire() }

        // Keep the notification text in step with the bridge (only when the summary changes).
        scope.launch {
            combine(controller.boards, controller.mqtt) { boards, mqtt ->
                val ready = boards.count { it.state == LinkState.READY }
                val mqttText = when (mqtt.state) {
                    MqttState.CONNECTED -> "MQTT connected"
                    MqttState.CONNECTING -> "MQTT connecting…"
                    MqttState.DISCONNECTED -> if (mqtt.detail != null) "MQTT error" else "MQTT off"
                }
                "$ready/${boards.size} boards connected · $mqttText"
            }
                .distinctUntilChanged()
                .collect { text ->
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(text))
                }
        }
        controller.log("app", "i", "Background service running")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) return START_NOT_STICKY   // onCreate couldn't go foreground
        when {
            intent?.action == ACTION_STOP -> {
                controller.stopBridge()          // also stops this service
                return START_NOT_STICKY
            }
            intent == null -> {
                // Android killed the process and has restarted the service: pick up again.
                controller.log("app", "i", "Restarted by Android, resuming the bridge")
                controller.resumeIfWanted()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Bridge status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows while LEDiva Bridge keeps your boards and the broker connected"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, BridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("LEDiva Bridge")
            .setContentText(text)
            .setContentIntent(openApp)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
