package io.github.baliboyish.browsai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.security.SecureRandom

/**
 * Foreground service that generates a per-launch RPC secret, starts the sealed
 * LocalRpcServer on 127.0.0.1:18787, and is ready to supervise libtsfunnel.so.
 */
class BridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "browsai_bridge"
        const val NOTIFICATION_ID = 1001
        const val RPC_PORT = 18787
        const val CONTROL_PORT = 18788
    }

    private var launchSecret: String = ""
    private var rpcServer: LocalRpcServer? = null

    override fun onCreate() {
        super.onCreate()
        launchSecret = generateSecret()
        rpcServer = LocalRpcServer(RPC_PORT, launchSecret).also { it.start() }
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("MCP bridge listening on 127.0.0.1:$RPC_PORT"))
    }

    override fun onDestroy() {
        rpcServer?.stop()
        rpcServer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun generateSecret(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BrowsAI MCP Bridge",
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("BrowsAI")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
    }
}
