package io.github.baliboyish.browsai

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared runtime state linking BridgeService, LocalRpcServer, and MainActivity.
 */
object BridgeHub {
    @Volatile var engine: WebViewEngine? = null
    @Volatile var trafficGuard: TrafficGuard? = null
    @Volatile var launchSecret: String = ""
    @Volatile var serverStatus: String = "Starting…"
    @Volatile var lastServerLine: String = ""
    @Volatile var paused: Boolean = false
    @Volatile var networkMode: String = "funnel" // "funnel" | "tailnet"
    @Volatile var pendingUserReason: String? = null
    @Volatile var onUserHandoff: ((String?) -> Unit)? = null
    @Volatile var tabController: TabController? = null
    /** Re-binds or initializes [engine] in the background; true when recovered. */
    @Volatile var onEngineNeeded: (() -> Boolean)? = null
    /** Recreates an unresponsive active tab WebView; true when recovered. */
    @Volatile var onEngineUnresponsive: (() -> Boolean)? = null

    val consoleLogs = CopyOnWriteArrayList<String>()

    fun recordConsole(level: String, message: String) {
        consoleLogs.add("[$level] ${message.take(300)}")
        while (consoleLogs.size > 200) {
            consoleLogs.removeAt(0)
        }
    }

    private val serverLogBuffer = CopyOnWriteArrayList<String>()

    fun recordServerLine(line: String) {
        val trimmed = line.take(240)
        lastServerLine = trimmed
        serverLogBuffer.add(trimmed)
        while (serverLogBuffer.size > 200) {
            serverLogBuffer.removeAt(0)
        }
    }

    fun serverLogLines(): List<String> = serverLogBuffer.toList()
}

data class TabInfo(
    val tabId: String,
    val active: Boolean,
    val url: String,
    val title: String,
    val desktopMode: Boolean = false,
)

/**
 * Real multi-tab control, implemented by BrowserSessionManager (each tab owns
 * its own WebView + engine; BridgeHub.engine always points at the active tab).
 * Implementations marshal to the Android main thread themselves.
 */
interface TabController {
    fun listTabs(): List<TabInfo>
    /** Opens a new tab (optionally navigating to [url]); returns its tab id, or null on failure. */
    fun openTab(url: String?, desktopMode: Boolean = false): String?
    fun switchTab(tabId: String): Boolean
    fun closeTab(tabId: String): Boolean
    fun setDesktopMode(tabId: String?, enabled: Boolean): Boolean
}

/**
 * Sealed loopback RPC server (127.0.0.1:19787) that accepts JSON tool calls
 * from the embedded Go MCP server only when `X-BrowsAI-Secret` matches.
 */
class LocalRpcServer(
    private val port: Int,
    private val secret: String,
) {
    private var socket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                val ss = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
                socket = ss
                while (running) {
                    val client = ss.accept()
                    pool.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                // Socket closed on stop()
            }
        }
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    private fun handleClient(client: Socket) {
        client.use { s ->
            s.soTimeout = 15_000
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())
            val headers = mutableMapOf<String, String>()
            val requestLine = readLine(input) ?: return
            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    headers[k] = v
                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                }
            }

            if (!requestLine.startsWith("POST /rpc ")) {
                writeHttp(output, 404, JSONObject().put("error", "not_found").toString())
                return
            }
            if (!MessageDigest.isEqual((headers["x-browsai-secret"] ?: "").toByteArray(Charsets.UTF_8), secret.toByteArray(Charsets.UTF_8))) {
                writeHttp(output, 403, JSONObject().put("error", "forbidden").toString())
                return
            }

            val bodyBytes = ByteArray(contentLength.coerceIn(0, 1_048_576))
            var read = 0
            while (read < bodyBytes.size) {
                val n = input.read(bodyBytes, read, bodyBytes.size - read)
                if (n < 0) break
                read += n
            }

            val req = try {
                JSONObject(String(bodyBytes, 0, read))
            } catch (_: Exception) {
                writeHttp(output, 400, JSONObject().put("error", "invalid_json").toString())
                return
            }

            val result = dispatch(req.optString("name"), req.optJSONObject("arguments") ?: JSONObject())
            writeHttp(output, 200, result.toString())
        }
    }

    private fun dispatch(name: String, args: JSONObject): JSONObject {
        var engineRef = BridgeHub.engine
        val guard = BridgeHub.trafficGuard

        if (name == "browser_status") {
            if (engineRef == null) {
                try {
                    BridgeHub.onEngineNeeded?.invoke()
                } catch (_: Exception) {
                }
                engineRef = BridgeHub.engine
            }
            val tabs = BridgeHub.tabController?.listTabs()
            val activeTab = tabs?.firstOrNull { it.active }
            return JSONObject()
                .put("outcome", "sent")
                .put("mode", BridgeHub.networkMode)
                .put("paused", BridgeHub.paused)
                .put("url", engineRef?.currentUrl ?: "")
                .put("title", engineRef?.currentTitle ?: "")
                .put("engine_ready", engineRef != null)
                .put("desktop_mode", activeTab?.desktopMode ?: (engineRef?.desktopMode == true))
                .put("tab_count", tabs?.size ?: if (engineRef != null) 1 else 0)
                .put("active_tab_id", activeTab?.tabId ?: JSONObject.NULL)
                .put("pending_user_reason", BridgeHub.pendingUserReason ?: JSONObject.NULL)
                .put("policy_mode", guard?.mode?.name?.lowercase() ?: "open_with_guard")
        }

        if (BridgeHub.paused) {
            return JSONObject()
                .put("outcome", "not_sent")
                .put("error_code", "bridge_paused")
                .put("hint", "Aibrows is paused on the phone.")
        }

        if (engineRef == null) {
            // Recover automatically via BrowserSessionManager (even without
            // MainActivity open) before giving up.
            val recovered = try {
                BridgeHub.onEngineNeeded?.invoke() == true
            } catch (_: Exception) {
                false
            }
            engineRef = BridgeHub.engine
            if (!recovered || engineRef == null) {
                return JSONObject()
                    .put("outcome", "not_sent")
                    .put("error_code", "engine_not_ready")
                    .put("hint", "Reopen Aibrows once; tabs and engine are restored automatically.")
            }
        }
        val engine = engineRef ?: return JSONObject()
            .put("outcome", "not_sent")
            .put("error_code", "engine_not_ready")
            .put("hint", "Reopen Aibrows once; tabs and engine are restored automatically.")

        return when (name) {
            "browser_navigate" -> {
                val action = args.optString("action", "goto")
                val out = when (action) {
                    "back" -> engine.goBack()
                    "forward" -> engine.goForward()
                    "reload" -> engine.reload()
                    else -> engine.navigate(args.optString("url"))
                }
                outcomeJson(out)
            }
            "browser_snapshot" -> {
                val snap = awaitString { cb ->
                    engine.snapshot(
                        onlyInteractive = args.optBoolean("only_interactive", true),
                        maxNodes = args.optInt("max_nodes", 120),
                        offset = args.optInt("offset", 0),
                        viewportOnly = args.optBoolean("viewport_only", false),
                        onResult = cb,
                    )
                }
                if (snap == null) {
                    handleEngineTimeout()
                } else {
                    try {
                        JSONObject(snap)
                    } catch (_: Exception) {
                        JSONObject().put("raw", snap)
                    }
                }
            }
            "browser_click" -> {
                val res = awaitOutcome { cb -> engine.click(args.optString("ref"), cb) }
                if (res == null) handleEngineTimeout() else outcomeJson(res)
            }
            "browser_type" -> {
                val res = awaitOutcome { cb ->
                    engine.type(
                        ref = args.optString("ref"),
                        text = args.optString("text"),
                        clear = args.optBoolean("clear", true),
                        submit = args.optBoolean("submit", false),
                        onResult = cb,
                    )
                }
                if (res == null) handleEngineTimeout() else outcomeJson(res)
            }
            "browser_scroll" -> {
                val res = awaitOutcome { cb ->
                    engine.scroll(
                        direction = args.optString("direction", "down"),
                        amount = args.optInt("amount", 500),
                        ref = args.optString("ref").takeIf { it.isNotBlank() },
                        onResult = cb,
                    )
                }
                if (res == null) handleEngineTimeout() else outcomeJson(res)
            }
            "browser_screenshot" -> {
                when (val shot = engine.captureScreenshotResult(args.optInt("max_width", 720), args.optInt("quality", 75))) {
                    is WebViewEngine.ScreenshotResult.Ok ->
                        JSONObject().put("outcome", "sent").put("mime_type", "image/jpeg").put("data_base64", shot.base64)
                    is WebViewEngine.ScreenshotResult.BlankFrame ->
                        JSONObject()
                            .put("outcome", "not_sent")
                            .put("error_code", "blank_frame")
                            .put("hint", "WebView rendered a uniform blank frame after retries; wait briefly for the page to finish painting and retry.")
                    is WebViewEngine.ScreenshotResult.NoSurface ->
                        JSONObject()
                            .put("outcome", "not_sent")
                            .put("error_code", "no_surface")
                            .put("hint", "WebView could not draw yet; retry after the page finishes loading.")
                }
            }
            "browser_network_log" -> {
                val arr = JSONArray()
                guard?.recentLogs(args.optInt("limit", 50), args.optBoolean("only_blocked", false))?.forEach {
                    arr.put(
                        JSONObject()
                            .put("ts", it.timestampMs)
                            .put("method", it.method)
                            .put("url", it.url)
                            .put("blocked_reason", it.blockedReason ?: JSONObject.NULL),
                    )
                }
                JSONObject().put("outcome", "sent").put("entries", arr)
            }
            "browser_console_log" -> {
                val arr = JSONArray()
                BridgeHub.consoleLogs.takeLast(args.optInt("limit", 50).coerceIn(1, 200)).forEach { arr.put(it) }
                JSONObject().put("outcome", "sent").put("untrusted_page_data", true).put("entries", arr)
            }
            "browser_tabs" -> {
                val action = args.optString("action", "list")
                if (BridgeHub.tabController == null) {
                    try {
                        BridgeHub.onEngineNeeded?.invoke()
                    } catch (_: Exception) {
                    }
                }
                val controller = BridgeHub.tabController
                fun tabsJson(): JSONArray {
                    val arr = JSONArray()
                    val list = controller?.listTabs() ?: listOf(
                        TabInfo("tab_1", true, engine.currentUrl, engine.currentTitle, engine.desktopMode),
                    )
                    for (t in list) {
                        arr.put(
                            JSONObject()
                                .put("tab_id", t.tabId)
                                .put("active", t.active)
                                .put("url", t.url)
                                .put("title", t.title)
                                .put("desktop_mode", t.desktopMode),
                        )
                    }
                    return arr
                }
                when (action) {
                    "new" -> {
                        val url = args.optString("url")
                        val desktopMode = args.optBoolean("desktop_mode", false)
                        if (url.isNotEmpty()) {
                            // New-tab URLs go through the same Traffic Sandbox
                            // check as any other navigation.
                            val blocked = guard?.checkUrl(url)
                            if (blocked != null) {
                                return JSONObject()
                                    .put("outcome", "not_sent")
                                    .put("error_code", blocked)
                                    .put("hint", "Blocked by Aibrows Traffic Sandbox")
                            }
                        }
                        val tabId = controller?.openTab(url.ifEmpty { null }, desktopMode)
                        if (tabId == null) {
                            JSONObject()
                                .put("outcome", "not_sent")
                                .put("error_code", "tab_open_failed")
                                .put("hint", "Could not open a new tab.")
                        } else {
                            JSONObject().put("outcome", "sent").put("tab_id", tabId).put("tabs", tabsJson())
                        }
                    }
                    "switch" -> {
                        val tabId = args.optString("tab_id")
                        if (controller?.switchTab(tabId) == true) {
                            JSONObject().put("outcome", "sent").put("tab_id", tabId).put("tabs", tabsJson())
                        } else {
                            JSONObject()
                                .put("outcome", "not_sent")
                                .put("error_code", "tab_not_found")
                                .put("hint", "No tab with id '$tabId'. Call browser_tabs list first.")
                        }
                    }
                    "close" -> {
                        val tabId = args.optString("tab_id")
                        if (controller?.closeTab(tabId) == true) {
                            JSONObject().put("outcome", "sent").put("tab_id", tabId).put("tabs", tabsJson())
                        } else {
                            JSONObject()
                                .put("outcome", "not_sent")
                                .put("error_code", "tab_not_found")
                                .put("hint", "No tab with id '$tabId'. Call browser_tabs list first.")
                        }
                    }
                    "desktop_mode" -> {
                        val tabId = args.optString("tab_id").takeIf { it.isNotBlank() }
                        val enabled = args.optBoolean("desktop_mode", true)
                        if (controller?.setDesktopMode(tabId, enabled) == true) {
                            JSONObject()
                                .put("outcome", "sent")
                                .put("desktop_mode", enabled)
                                .put("tabs", tabsJson())
                        } else {
                            JSONObject()
                                .put("outcome", "not_sent")
                                .put("error_code", "tab_not_found")
                                .put("hint", "Target tab not found. Call browser_tabs list first.")
                        }
                    }
                    else -> JSONObject().put("outcome", "sent").put("tabs", tabsJson())
                }
            }
            "browser_wait" -> {
                val targetText = args.optString("text")
                val urlContains = args.optString("url_contains")
                val timeoutMs = args.optInt("timeout_ms", 8000).coerceIn(200, 30000)
                val deadline = System.currentTimeMillis() + timeoutMs
                var matched = false
                while (System.currentTimeMillis() < deadline) {
                    val curUrl = engine.currentUrl
                    val urlOk = urlContains.isEmpty() || curUrl.contains(urlContains, ignoreCase = true)
                    val textOk = if (targetText.isEmpty()) {
                        true
                    } else {
                        val snap = awaitString { cb -> engine.snapshot(onlyInteractive = false, maxNodes = 200, onResult = cb) }
                        snap?.contains(targetText, ignoreCase = true) == true
                    }
                    if (urlOk && textOk) {
                        matched = true
                        break
                    }
                    Thread.sleep(300)
                }
                if (matched) {
                    JSONObject().put("outcome", "sent").put("matched", true).put("url", engine.currentUrl)
                } else {
                    JSONObject().put("outcome", "not_sent").put("error_code", "wait_timeout").put("hint", "Condition not met before timeout.")
                }
            }
            "browser_request_user" -> {
                val reason = args.optString("reason", "Manual action required in Browser tab.")
                BridgeHub.pendingUserReason = reason
                BridgeHub.paused = true
                BridgeHub.onUserHandoff?.invoke(reason)
                JSONObject().put("outcome", "sent").put("reason", reason)
            }
            else -> JSONObject()
                .put("outcome", "not_sent")
                .put("error_code", "unknown_tool")
                .put("hint", "Tool '$name' is not implemented on this build yet.")
        }
    }

    private fun handleEngineTimeout(): JSONObject {
        val shouldRecover = BrowserSessionManager.recoveryPolicy.recordTimeout(System.currentTimeMillis())
        if (shouldRecover) {
            val recovered = try {
                BridgeHub.onEngineUnresponsive?.invoke() == true
            } catch (_: Exception) {
                false
            }
            if (recovered) {
                return JSONObject()
                    .put("outcome", "unknown")
                    .put("error_code", "engine_recovered_reloading")
                    .put("hint", "Active tab became unresponsive and was recreated automatically; retry after a moment.")
            }
        }
        return JSONObject()
            .put("outcome", "unknown")
            .put("error_code", "timeout")
            .put("hint", "WebView did not respond in time; retry or check browser_status.")
    }

    private fun outcomeJson(o: ActionOutcome): JSONObject {
        return JSONObject()
            .put("outcome", o.outcome)
            .apply {
                if (o.errorCode != null) put("error_code", o.errorCode)
                if (o.hint != null) put("hint", o.hint)
                if (o.value != null) put("value", o.value)
            }
    }

    private fun awaitString(block: ((String) -> Unit) -> Unit): String? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<String?>(null)
        block {
            ref.set(it)
            latch.countDown()
        }
        val completed = latch.await(10, TimeUnit.SECONDS)
        if (!completed) return null
        BrowserSessionManager.recoveryPolicy.recordSuccess()
        return ref.get() ?: "{}"
    }

    private fun awaitOutcome(block: ((ActionOutcome) -> Unit) -> Unit): ActionOutcome? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<ActionOutcome?>(null)
        block {
            ref.set(it)
            latch.countDown()
        }
        val completed = latch.await(10, TimeUnit.SECONDS)
        if (!completed) return null
        BrowserSessionManager.recoveryPolicy.recordSuccess()
        return ref.get() ?: ActionOutcome("unknown", "empty_response", "WebView returned no result.")
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun writeHttp(output: BufferedOutputStream, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "OK"
        }
        output.write(
            ("HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.US_ASCII),
        )
        output.write(bytes)
        output.flush()
    }
}
