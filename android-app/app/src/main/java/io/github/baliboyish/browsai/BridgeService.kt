package io.github.baliboyish.browsai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import java.io.File
import java.net.Inet4Address
import java.security.SecureRandom

/**
 * Foreground service that generates a per-launch RPC secret, starts the sealed
 * LocalRpcServer on 127.0.0.1:19787, copies contract assets, and launches the
 * embedded Go MCP server (`libtsfunnel.so`) via ProcessBuilder.
 */
class BridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "browsai_bridge"
        const val NOTIFICATION_ID = 1001
        const val RPC_PORT = 19787
        const val CONTROL_PORT = 19788
        const val MCP_PORT = 8797
    }

    private data class ActiveNet(
        val dnsCsv: String,
        val iface: String,
        val gateway: String,
        val ifaceIp: String,
    )

    private var rpcServer: LocalRpcServer? = null
    private var tsfunnelProcess: Process? = null

    override fun onCreate() {
        super.onCreate()
        val secret = generateSecret()
        BridgeHub.launchSecret = secret

        BrowserSessionManager.ensureInitialized(applicationContext)
        rpcServer = LocalRpcServer(RPC_PORT, secret).also { it.start() }
        val contractDir = copyContractAssets()
        startTsfunnel(secret, contractDir)

        createChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification("MCP bridge live · no Accessibility used"),
        )
    }

    override fun onDestroy() {
        try {
            tsfunnelProcess?.destroy()
        } catch (_: Exception) {
        }
        tsfunnelProcess = null
        rpcServer?.stop()
        rpcServer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startTsfunnel(secret: String, contractDir: File) {
        val bin = File(applicationInfo.nativeLibraryDir, "libtsfunnel.so")
        if (!bin.exists()) {
            BridgeHub.serverStatus = "Embedded binary missing (${bin.name})"
            return
        }
        try {
            val pb = ProcessBuilder(bin.absolutePath)
                .directory(filesDir)
                .redirectErrorStream(true)
            val stateDir = File(filesDir, "tsnet-state").apply { mkdirs() }
            val tmpDir = File(cacheDir, "tmp").apply { mkdirs() }
            val activeNet = readActiveNetworkInfo()
            pb.environment().apply {
                put("HOME", filesDir.absolutePath)
                put("TMPDIR", tmpDir.absolutePath)
                put("XDG_STATE_HOME", stateDir.absolutePath)
                put("ANDROID_DNS", activeNet.dnsCsv)
                put("ANDROID_DEFAULT_IFACE", activeNet.iface)
                put("ANDROID_GATEWAY", activeNet.gateway)
                put("ANDROID_IFACE_IP", activeNet.ifaceIp)
                put("BROWSAI_MODE", BridgeHub.networkMode)
                put("BROWSAI_HOSTNAME", "browsai")
                put("BROWSAI_STATE_DIR", stateDir.absolutePath)
                put("BROWSAI_LISTEN_ADDR", "127.0.0.1:$MCP_PORT")
                put("BROWSAI_RPC_ADDR", "http://127.0.0.1:$RPC_PORT")
                put("BROWSAI_CONTROL_ADDR", "127.0.0.1:$CONTROL_PORT")
                put("BROWSAI_SECRET", secret)
                put("BROWSAI_CONTRACT_DIR", contractDir.absolutePath)
            }
            val proc = pb.start()
            tsfunnelProcess = proc
            BridgeHub.serverStatus = "Starting Tailscale (${BridgeHub.networkMode})…"
            Thread({
                try {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotBlank()) {
                                BridgeHub.recordServerLine(line)
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                val code = try {
                    proc.waitFor()
                } catch (_: Exception) {
                    -1
                }
                if (tsfunnelProcess === proc) {
                    BridgeHub.serverStatus = "Server exited (code $code)"
                }
            }, "tsfunnel-log").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            BridgeHub.serverStatus = "Failed to start server: ${e.message}"
            BridgeHub.lastServerLine = e.message ?: "exec failed"
        }
    }

    private fun copyContractAssets(): File {
        val dir = File(filesDir, "contract").apply { mkdirs() }
        val files = listOf("mcp-initialize.json", "mcp-tools.json", "events.txt")
        for (name in files) {
            try {
                assets.open("contract/$name").use { input ->
                    File(dir, name).outputStream().use { output -> input.copyTo(output) }
                }
            } catch (_: Exception) {
                // Skip if missing in asset bundle
            }
        }
        return dir
    }

    private fun readActiveNetworkInfo(): ActiveNet {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java)
                ?: return ActiveNet("", "wlan0", "", "")
            val net = cm.activeNetwork ?: return ActiveNet("", "wlan0", "", "")
            val lp = cm.getLinkProperties(net) ?: return ActiveNet("", "wlan0", "", "")
            val dns = lp.dnsServers.mapNotNull { it.hostAddress }.joinToString(",")
            val iface = lp.interfaceName?.takeIf { it.isNotBlank() } ?: "wlan0"
            val gateway = lp.routes.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress.orEmpty()
            val ifaceIp = lp.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
                ?: lp.linkAddresses.firstOrNull()?.address?.hostAddress.orEmpty()
            ActiveNet(dns, iface, gateway, ifaceIp)
        } catch (_: Exception) {
            ActiveNet("", "wlan0", "", "")
        }
    }

    private fun generateSecret(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Aibrows MCP Bridge",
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
            .setContentTitle("Aibrows")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_aibrows)
            .setOngoing(true)
            .build()
    }
}
