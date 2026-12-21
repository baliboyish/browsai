package io.github.baliboyish.browsai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.io.FileDescriptor
import java.io.PrintWriter
import java.net.Inet4Address
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastSelfTestReport: String = ""
    @Volatile private var selfTestRunning: Boolean = false

    override fun onCreate() {
        super.onCreate()
        // Promote to foreground immediately BEFORE heavy WebView / process init
        // so Android 14-17 never raises ForegroundServiceDidNotStartInTimeException.
        createChannel()
        startForegroundSafe("MCP bridge starting · no Accessibility used")

        val secret = generateSecret()
        BridgeHub.launchSecret = secret

        BrowserSessionManager.registerBridgeCallbacks(applicationContext)
        rpcServer = LocalRpcServer(RPC_PORT, secret).also { it.start() }
        val contractDir = copyContractAssets()
        startTsfunnel(secret, contractDir)

        // Restore tabs + active WebView asynchronously on the main looper so
        // Service.onCreate() stays fast while LocalRpcServer can still recover
        // synchronously on demand via BridgeHub.onEngineNeeded.
        mainHandler.post {
            BrowserSessionManager.ensureInitialized(applicationContext)
        }
        startForegroundSafe("MCP bridge live · no Accessibility used")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe("MCP bridge live · no Accessibility used")
        BrowserSessionManager.registerBridgeCallbacks(applicationContext)
        if (rpcServer == null) {
            val secret = BridgeHub.launchSecret.ifEmpty { generateSecret().also { BridgeHub.launchSecret = it } }
            rpcServer = LocalRpcServer(RPC_PORT, secret).also { it.start() }
        }
        if (tsfunnelProcess?.isAlive != true) {
            val secret = BridgeHub.launchSecret.ifEmpty { generateSecret().also { BridgeHub.launchSecret = it } }
            startTsfunnel(secret, copyContractAssets())
        }
        mainHandler.post {
            BrowserSessionManager.ensureInitialized(applicationContext)
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        BridgeHub.serverStatus = "Foreground service timeout reached; stopping cleanly"
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        BridgeHub.serverStatus = "Foreground service timeout ($fgsType); stopping cleanly"
        stopSelf(startId)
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

    private fun startForegroundSafe(text: String) {
        try {
            startForeground(NOTIFICATION_ID, buildNotification(text))
        } catch (e: Exception) {
            // On Android 12+ sticky background restarts may disallow FGS promotion;
            // keep running gracefully instead of crashing with ForegroundServiceStartNotAllowedException.
            BridgeHub.recordServerLine("startForeground deferred: ${e.javaClass.simpleName}")
        }
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        val out = writer ?: return
        val tabs = BrowserSessionManager.listTabs()
        out.println("Aibrows BridgeService Diagnostics")
        out.println("  engine_ready=${BridgeHub.engine != null}")
        out.println("  ui_attached=${BrowserSessionManager.isUiHostAttached()}")
        out.println("  tsfunnel_alive=${tsfunnelProcess?.isAlive == true}")
        out.println("  network_mode=${BridgeHub.networkMode}")
        out.println("  paused=${BridgeHub.paused}")
        out.println("  server_status=${BridgeHub.serverStatus}")
        out.println("  tab_count=${tabs.size}")
        out.println("  active_tab_id=${tabs.firstOrNull { it.active }?.tabId ?: "null"}")
        for (t in tabs) {
            val safeUrl = BrowserTabStore.sanitizeUrlForPersistence(t.url).ifEmpty { "(blank)" }
            out.println("  tab[${t.tabId}] active=${t.active} url=$safeUrl title=${t.title.take(40)}")
        }
        if (args?.any { it == "--self-test" } == true) {
            if (!selfTestRunning) {
                selfTestRunning = true
                lastSelfTestReport = "RUNNING"
                Thread({
                    val sw = java.io.StringWriter()
                    val pw = PrintWriter(sw)
                    try {
                        runIsolatedSelfTest(pw)
                    } catch (e: Exception) {
                        pw.println("SELF_TEST_ERROR: ${e.javaClass.simpleName}: ${e.message}")
                    } finally {
                        pw.flush()
                        lastSelfTestReport = sw.toString()
                        selfTestRunning = false
                    }
                }, "aibrows-selftest").apply {
                    isDaemon = true
                    start()
                }
            }
            out.println("  self_test_started=true")
        }
        if (lastSelfTestReport.isNotEmpty()) {
            out.println("  self_test_running=$selfTestRunning")
            out.println(lastSelfTestReport)
        }
    }

    private fun runIsolatedSelfTest(out: PrintWriter) {
        out.println("=== UNIVERSAL TAB BROWSER SELF-TEST ===")
        val prevActiveId = BrowserSessionManager.activeTabId()
        val initialCount = BrowserSessionManager.listTabs().size
        var tempTabId: String? = null
        try {
            // 1. Open isolated temp tab (tests multi-tab open in foreground or background)
            tempTabId = BrowserSessionManager.openTab("https://example.com/")
            out.println("1.open_tab: ok=${tempTabId != null} tab_id=$tempTabId count=${BrowserSessionManager.listTabs().size} (was $initialCount)")
            if (tempTabId == null) return

            // 2. Post-navigation screenshot on real HTTPS page
            val shot1 = BridgeHub.engine?.captureScreenshotResult(480, 70)
            val shot1Ok = shot1 is WebViewEngine.ScreenshotResult.Ok && shot1.base64.length > 500
            out.println("2.post_nav_screenshot: ok=$shot1Ok result=${shot1?.javaClass?.simpleName} b64_len=${(shot1 as? WebViewEngine.ScreenshotResult.Ok)?.base64?.length ?: 0}")

            // 3. Inject isolated SPA fixture (open Shadow DOM + inner scroll container + canvas + contenteditable)
            val fixtureJs = """
                (function() {
                  document.body.innerHTML = '';
                  document.body.style.margin = '0';
                  document.body.style.background = '#10151c';
                  const host = document.createElement('div');
                  host.id = 'shadow-host';
                  const sr = host.attachShadow({ mode: 'open' });
                  sr.innerHTML = '<button id="shadow-btn" style="padding:12px;font-size:18px">ShadowActionBtn</button>';
                  document.body.appendChild(host);

                  const scroller = document.createElement('div');
                  scroller.id = 'spa-scroller';
                  scroller.style.cssText = 'height:220px;overflow-y:auto;border:2px solid #22c55e;background:#151a21;color:#fff;';
                  scroller.innerHTML = '<div style="height:1200px;padding:12px">SPA Scrollable Content</div>';
                  document.body.appendChild(scroller);

                  const editor = document.createElement('div');
                  editor.id = 'rich-editor';
                  editor.setAttribute('contenteditable', 'plaintext-only');
                  editor.setAttribute('role', 'textbox');
                  editor.style.cssText = 'min-height:48px;padding:8px;background:#1c232d;color:#fff;';
                  editor.textContent = 'initial';
                  document.body.appendChild(editor);

                  const cv = document.createElement('canvas');
                  cv.width = 320; cv.height = 180;
                  cv.style.cssText = 'display:block;width:320px;height:180px;margin:8px;';
                  const ctx = cv.getContext('2d');
                  ctx.fillStyle = '#0b0e12'; ctx.fillRect(0, 0, 320, 180);
                  ctx.strokeStyle = '#34d399'; ctx.lineWidth = 6;
                  ctx.beginPath(); ctx.moveTo(10, 150); ctx.lineTo(120, 40); ctx.lineTo(220, 120); ctx.lineTo(310, 20); ctx.stroke();
                  document.body.appendChild(cv);
                  return 'ok';
                })();
            """.trimIndent()
            evalJsSync(fixtureJs)

            // 4. Verify open Shadow DOM + rich-text snapshot
            val snapLatch = CountDownLatch(1)
            val snapRef = AtomicReference<String>("")
            BridgeHub.engine?.snapshot(onlyInteractive = true, maxNodes = 600, offset = 0, viewportOnly = false) {
                snapRef.set(it)
                snapLatch.countDown()
            }
            snapLatch.await(5, TimeUnit.SECONDS)
            val snapStr = snapRef.get()
            val hasShadowBtn = snapStr.contains("ShadowActionBtn")
            val editorRef = try {
                val nodes = JSONObject(snapStr).optJSONArray("nodes")
                var found: String? = null
                if (nodes != null) {
                    for (i in 0 until nodes.length()) {
                        val n = nodes.optJSONObject(i) ?: continue
                        if (n.optString("role") == "textbox") {
                            found = n.optString("ref")
                            break
                        }
                    }
                }
                found
            } catch (_: Exception) {
                null
            }
            out.println("3.shadow_dom_snapshot: ok=${hasShadowBtn && editorRef != null} shadow_btn=$hasShadowBtn editor_ref=$editorRef")

            // 5. Verify inner SPA container scroll
            val scrollLatch = CountDownLatch(1)
            val scrollRef = AtomicReference<ActionOutcome?>(null)
            BridgeHub.engine?.scroll("down", 400, null) {
                scrollRef.set(it)
                scrollLatch.countDown()
            }
            scrollLatch.await(5, TimeUnit.SECONDS)
            val scrollTop = evalJsSync("String(document.getElementById('spa-scroller')?.scrollTop || 0)")
            out.println("4.inner_spa_scroll: ok=${(scrollTop.toDoubleOrNull() ?: 0.0) > 0.0} outcome=${scrollRef.get()?.outcome} scrollTop=$scrollTop")

            // 6. Verify rich-text contenteditable="plaintext-only" typing
            var typedText = ""
            if (editorRef != null) {
                val typeLatch = CountDownLatch(1)
                BridgeHub.engine?.type(editorRef, "AibrowsUniversalOK", clear = true, submit = false) {
                    typeLatch.countDown()
                }
                typeLatch.await(5, TimeUnit.SECONDS)
                typedText = evalJsSync("document.getElementById('rich-editor')?.textContent || ''")
            }
            out.println("5.rich_text_type: ok=${typedText.contains("AibrowsUniversalOK")} text_len=${typedText.length}")

            // 7. Verify canvas screenshot non-blank (works in foreground & background)
            val shot2 = BridgeHub.engine?.captureScreenshotResult(480, 70)
            val shot2Ok = shot2 is WebViewEngine.ScreenshotResult.Ok && shot2.base64.length > 500
            out.println("6.canvas_screenshot: ok=$shot2Ok result=${shot2?.javaClass?.simpleName} b64_len=${(shot2 as? WebViewEngine.ScreenshotResult.Ok)?.base64?.length ?: 0}")

            // 8. Verify opaque URI redaction in TrafficGuard does NOT crash
            val opaqueBlocked = BrowserSessionManager.trafficGuard.checkUrl("about:blank")
            val opaqueRedacted = UrlRedactor.redact("javascript:alert('secret')")
            out.println("7.opaque_uri_guard: ok=${opaqueBlocked != null && opaqueRedacted == "javascript:[REDACTED]"} blocked=$opaqueBlocked redacted=$opaqueRedacted")

            // 9. Verify auto-recovery on temp tab without UI
            val recOk = BrowserSessionManager.recoverActiveTab()
            out.println("8.auto_recovery: ok=${recOk && BridgeHub.engine != null} engine_ready=${BridgeHub.engine != null}")
        } finally {
            if (tempTabId != null) {
                val closed = BrowserSessionManager.closeTab(tempTabId)
                if (prevActiveId.isNotEmpty() && prevActiveId != tempTabId) {
                    BrowserSessionManager.switchTab(prevActiveId)
                }
                out.println("9.cleanup_temp_tab: closed=$closed active_restored=${BrowserSessionManager.activeTabId() == prevActiveId} final_count=${BrowserSessionManager.listTabs().size}")
            }
        }
    }

    private fun evalJsSync(script: String): String {
        val tab = BrowserSessionManager.activeTabSnapshot() ?: return ""
        val latch = CountDownLatch(1)
        val res = AtomicReference("")
        mainHandler.post {
            try {
                tab.webView.evaluateJavascript(script) { raw ->
                    val cleaned = raw?.trim()?.trim('"') ?: ""
                    res.set(cleaned)
                    latch.countDown()
                }
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return res.get()
    }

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
