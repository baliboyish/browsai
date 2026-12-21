package io.github.baliboyish.browsai

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Application/Service-scoped owner of all browser tabs, WebView instances,
 * TrafficGuard, and tab persistence.
 *
 * Keeping WebView ownership here instead of inside MainActivity prevents
 * MainActivity.onDestroy() (background LMK, config change, or swipe-close
 * while BridgeService stays alive) from wiping BridgeHub.engine or leaving
 * MCP callers stuck in permanent `engine_not_ready`.
 */
object BrowserSessionManager : TabController {

    private const val TAB_PREFS = "browser_tabs"
    private const val MAX_RESTORED_TABS = 12

    interface UiHost {
        fun onTabsChanged()
        fun onActiveTabChanged(tab: BrowserTab)
        fun onFileChooserRequested(
            callback: ValueCallback<Array<Uri>>,
            params: WebChromeClient.FileChooserParams,
        ): Boolean
    }

    class BrowserTab(
        val id: String,
        val contextWrapper: MutableContextWrapper,
        var webView: WebView,
        var engine: WebViewEngine,
    ) {
        var lastKnownUrl: String = ""
        var lastKnownTitle: String = ""
        var needsInitialLoad: Boolean = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    val trafficGuard: TrafficGuard = TrafficGuard()
    val recoveryPolicy: EngineRecoveryPolicy = EngineRecoveryPolicy()

    private val browserTabs = mutableListOf<BrowserTab>()
    private var activeBrowserTabId: String = ""
    private var nextBrowserTabSeq = 1
    private var appContext: Context? = null
    @Volatile private var uiHost: UiHost? = null
    @Volatile private var hostContext: Context? = null
    @Volatile private var initialized = false
    @Volatile private var wholeDocDrawEnabled = false
    @Volatile private var cachedTabs: List<TabInfo> = emptyList()

    fun isUiHostAttached(): Boolean = uiHost != null

    /**
     * Immediately binds BridgeHub callbacks without blocking Service.onCreate().
     */
    fun registerBridgeCallbacks(context: Context) {
        appContext = context.applicationContext
        BridgeHub.trafficGuard = trafficGuard
        BridgeHub.tabController = this
        BridgeHub.onEngineNeeded = { ensureEngineReady() }
        BridgeHub.onEngineUnresponsive = { recoverActiveTab() }
    }

    fun ensureInitialized(context: Context): Boolean {
        val app = context.applicationContext
        registerBridgeCallbacks(app)

        var ok = false
        runOnMainBlocking(timeoutMs = 8_000) {
            if (!initialized || browserTabs.isEmpty()) {
                val restored = restoreTabsLocked(app)
                if (!restored) {
                    val first = createTabLocked(app)
                    browserTabs.add(first)
                    activeBrowserTabId = first.id
                    BridgeHub.engine = first.engine
                    first.webView.loadUrl("https://example.com")
                    first.lastKnownUrl = "https://example.com"
                }
                initialized = true
            }
            val active = activeTabOrNullLocked()
            if (active != null) {
                if (active.needsInitialLoad && active.lastKnownUrl.isNotEmpty() && trafficGuard.checkUrl(active.lastKnownUrl) == null) {
                    active.needsInitialLoad = false
                    active.webView.loadUrl(active.lastKnownUrl)
                }
                if (uiHost == null) {
                    preMeasureOffscreenLocked(active.webView)
                }
                active.webView.onResume()
                active.webView.resumeTimers()
                BridgeHub.engine = active.engine
                ok = true
            }
            refreshCachedTabsLocked()
        }
        return ok
    }

    fun attachUiHost(activityContext: Context, host: UiHost) {
        hostContext = activityContext
        uiHost = host
        ensureInitialized(activityContext)
        runOnMainBlocking {
            for (tab in browserTabs) {
                tab.contextWrapper.baseContext = activityContext
                tab.webView.onResume()
            }
            activeTabOrNullLocked()?.let {
                it.webView.resumeTimers()
                BridgeHub.engine = it.engine
                host.onActiveTabChanged(it)
            }
            host.onTabsChanged()
        }
    }

    fun detachUiHost(host: UiHost) {
        if (uiHost !== host) return
        uiHost = null
        hostContext = null
        val app = appContext ?: return
        runOnMainBlocking {
            persistTabsLocked()
            for (tab in browserTabs) {
                (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
                tab.contextWrapper.baseContext = app
            }
            // Keep active tab WebView timers/rendering alive for background MCP calls.
            activeTabOrNullLocked()?.let {
                preMeasureOffscreenLocked(it.webView)
                it.webView.onResume()
                it.webView.resumeTimers()
                BridgeHub.engine = it.engine
            }
            refreshCachedTabsLocked()
        }
    }

    fun activeTabSnapshot(): BrowserTab? {
        var result: BrowserTab? = null
        runOnMainBlocking { result = activeTabOrNullLocked() }
        return result
    }

    fun allTabsSnapshot(): List<BrowserTab> {
        var result: List<BrowserTab> = emptyList()
        runOnMainBlocking { result = browserTabs.toList() }
        return result
    }

    fun activeTabId(): String {
        var id = ""
        runOnMainBlocking { id = activeBrowserTabId }
        return id
    }

    fun activateTabById(tabId: String): Boolean = switchTab(tabId)

    fun persistNow() {
        runOnMainBlocking { persistTabsLocked() }
    }

    fun recordUserNavigation(url: String) {
        runOnMainBlocking {
            activeTabOrNullLocked()?.let { tab ->
                tab.lastKnownUrl = url
                persistTabsLocked()
            }
        }
    }

    /**
     * Called by LocalRpcServer when BridgeHub.engine is null.
     * Can restore tabs + WebView completely in the background without an Activity.
     */
    fun ensureEngineReady(): Boolean {
        val app = appContext ?: return false
        return ensureInitialized(app)
    }

    /**
     * Recreates the active tab's WebView cleanly (e.g. after renderer crash or
     * watchdog timeout) and reloads its last safe URL so MCP calls recover
     * without manual user intervention.
     */
    fun recoverActiveTab(): Boolean {
        val app = appContext ?: return false
        var recovered = false
        runOnMainBlocking {
            val active = activeTabOrNullLocked()
            if (active == null) {
                val fresh = createTabLocked(app)
                browserTabs.add(fresh)
                activeBrowserTabId = fresh.id
                BridgeHub.engine = fresh.engine
                recovered = true
            } else {
                recreateTabWebViewLocked(active, reloadLastUrl = true)
                BridgeHub.engine = active.engine
                uiHost?.onActiveTabChanged(active)
                uiHost?.onTabsChanged()
                recovered = true
            }
            recoveryPolicy.markRecovered(System.currentTimeMillis())
        }
        return recovered
    }

    // --- TabController (MCP browser_tabs) ---

    override fun listTabs(): List<TabInfo> {
        val app = appContext
        if (!initialized && app != null) {
            ensureInitialized(app)
        }
        val completed = runOnMainBlocking(timeoutMs = 4_000) {
            refreshCachedTabsLocked()
        }
        return if (completed) cachedTabs else cachedTabs
    }

    override fun openTab(url: String?): String? {
        val app = appContext ?: return null
        if (!initialized) {
            ensureInitialized(app)
        }
        var id: String? = null
        runOnMainBlocking(timeoutMs = 8_000) {
            try {
                val tab = createTabLocked(app)
                if (!url.isNullOrEmpty()) tab.lastKnownUrl = url
                browserTabs.add(tab)
                activateTabLocked(tab)
                if (!url.isNullOrEmpty()) {
                    tab.engine.navigate(url)
                }
                refreshCachedTabsLocked()
                id = tab.id
            } catch (e: Exception) {
                BridgeHub.recordConsole("ERROR", "openTab failed: ${e.message}")
            }
        }
        return id
    }

    override fun switchTab(tabId: String): Boolean {
        var ok = false
        runOnMainBlocking {
            val tab = browserTabs.firstOrNull { it.id == tabId }
            if (tab != null) {
                activateTabLocked(tab)
                ok = true
            }
        }
        return ok
    }

    override fun closeTab(tabId: String): Boolean {
        val app = appContext ?: return false
        var ok = false
        runOnMainBlocking {
            val tab = browserTabs.firstOrNull { it.id == tabId } ?: return@runOnMainBlocking
            browserTabs.remove(tab)
            (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
            try {
                tab.webView.destroy()
            } catch (_: Exception) {
            }
            if (browserTabs.isEmpty()) {
                val fresh = createTabLocked(app)
                browserTabs.add(fresh)
                activateTabLocked(fresh)
            } else if (activeBrowserTabId == tabId) {
                activateTabLocked(browserTabs.last())
            } else {
                uiHost?.onTabsChanged()
            }
            persistTabsLocked()
            ok = true
        }
        return ok
    }

    // --- Main-thread internals ---

    private fun activeTabOrNullLocked(): BrowserTab? =
        browserTabs.firstOrNull { it.id == activeBrowserTabId } ?: browserTabs.firstOrNull()

    private fun activateTabLocked(tab: BrowserTab) {
        activeBrowserTabId = tab.id
        if (tab.needsInitialLoad && tab.lastKnownUrl.isNotEmpty()) {
            tab.needsInitialLoad = false
            if (trafficGuard.checkUrl(tab.lastKnownUrl) == null) {
                tab.webView.loadUrl(tab.lastKnownUrl)
            }
        }
        if (uiHost == null) {
            preMeasureOffscreenLocked(tab.webView)
        }
        tab.webView.onResume()
        tab.webView.resumeTimers()
        BridgeHub.engine = tab.engine
        refreshCachedTabsLocked()
        uiHost?.onActiveTabChanged(tab)
        uiHost?.onTabsChanged()
        persistTabsLocked()
    }

    private fun createTabLocked(app: Context, restoredId: String? = null): BrowserTab {
        if (!wholeDocDrawEnabled) {
            wholeDocDrawEnabled = true
            try {
                WebView.enableSlowWholeDocumentDraw()
            } catch (_: Throwable) {
            }
        }
        val tabId = restoredId?.takeIf { it.isNotBlank() } ?: "tab_${nextBrowserTabSeq}"
        tabId.removePrefix("tab_").toIntOrNull()?.let { seq ->
            if (seq >= nextBrowserTabSeq) nextBrowserTabSeq = seq + 1
        }
        val wrapper = MutableContextWrapper(hostContext ?: app)
        lateinit var tabRef: BrowserTab
        val webView = buildWebViewLocked(wrapper) { tabRef }
        if (uiHost == null) {
            preMeasureOffscreenLocked(webView)
        }
        tabRef = BrowserTab(tabId, wrapper, webView, WebViewEngine(webView, trafficGuard))
        return tabRef
    }

    private fun preMeasureOffscreenLocked(webView: WebView) {
        if (webView.width <= 0 || webView.height <= 0) {
            val w = 1080
            val h = 1920
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            webView.layout(0, 0, w, h)
        }
    }

    private fun refreshCachedTabsLocked() {
        cachedTabs = browserTabs.map { tab ->
            TabInfo(
                tabId = tab.id,
                active = tab.id == activeBrowserTabId,
                url = tab.webView.url?.takeIf { it.isNotEmpty() && it != "about:blank" }
                    ?: tab.lastKnownUrl,
                title = tab.webView.title?.takeIf { it.isNotBlank() } ?: tab.lastKnownTitle,
            )
        }
    }

    private fun recreateTabWebViewLocked(tab: BrowserTab, reloadLastUrl: Boolean) {
        val oldView = tab.webView
        val savedUrl = oldView.url?.takeIf { it.isNotEmpty() && it != "about:blank" }
            ?: tab.lastKnownUrl
        if (savedUrl.isNotEmpty()) tab.lastKnownUrl = savedUrl
        (oldView.parent as? ViewGroup)?.removeView(oldView)
        try {
            oldView.destroy()
        } catch (_: Exception) {
        }
        val newWebView = buildWebViewLocked(tab.contextWrapper) { tab }
        tab.webView = newWebView
        tab.engine = WebViewEngine(newWebView, trafficGuard)
        newWebView.onResume()
        newWebView.resumeTimers()
        if (reloadLastUrl) {
            val clean = BrowserTabStore.sanitizeUrlForPersistence(tab.lastKnownUrl)
            if (clean.isNotEmpty() && trafficGuard.checkUrl(clean) == null) {
                newWebView.loadUrl(clean)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebViewLocked(
        wrapper: MutableContextWrapper,
        tabProvider: () -> BrowserTab,
    ): WebView {
        return WebView(wrapper).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            isNestedScrollingEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean = trafficGuard.shouldOverrideUrlLoading(view, request)

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? = trafficGuard.shouldInterceptRequest(view, request)

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    if (!url.isNullOrEmpty() && url != "about:blank") {
                        tabProvider().lastKnownUrl = url
                        refreshCachedTabsLocked()
                        persistTabsLocked()
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val tab = tabProvider()
                    if (!url.isNullOrEmpty() && url != "about:blank") {
                        tab.lastKnownUrl = url
                    }
                    tab.lastKnownTitle = view?.title ?: tab.lastKnownTitle
                    refreshCachedTabsLocked()
                    persistTabsLocked()
                    uiHost?.onTabsChanged()
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    val tab = tabProvider()
                    val crashed = detail?.didCrash() == true
                    BridgeHub.recordConsole(
                        "ERROR",
                        "WebView renderer gone on ${tab.id} (didCrash=$crashed); recreating tab automatically.",
                    )
                    recreateTabWebViewLocked(tab, reloadLastUrl = true)
                    if (tab.id == activeBrowserTabId) {
                        BridgeHub.engine = tab.engine
                        uiHost?.onActiveTabChanged(tab)
                    }
                    uiHost?.onTabsChanged()
                    recoveryPolicy.markRecovered(System.currentTimeMillis())
                    // Return true so Android does NOT kill the whole Aibrows process.
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView?, title: String?) {
                    super.onReceivedTitle(view, title)
                    if (!title.isNullOrBlank()) {
                        tabProvider().lastKnownTitle = title
                        uiHost?.onTabsChanged()
                    }
                }

                override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                    if (msg != null) {
                        BridgeHub.recordConsole(msg.messageLevel().name, msg.message())
                    }
                    return super.onConsoleMessage(msg)
                }

                override fun onShowFileChooser(
                    view: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?,
                ): Boolean {
                    if (filePathCallback == null || fileChooserParams == null) return false
                    val host = uiHost
                    if (host == null) {
                        filePathCallback.onReceiveValue(null)
                        return false
                    }
                    return host.onFileChooserRequested(filePathCallback, fileChooserParams)
                }
            }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.safeBrowsingEnabled = true
        }
    }

    private fun persistTabsLocked() {
        val app = appContext ?: return
        if (browserTabs.isEmpty()) return
        try {
            val arr = JSONArray()
            for (tab in browserTabs) {
                val rawUrl = tab.webView.url?.takeIf { it.isNotEmpty() && it != "about:blank" }
                    ?: tab.lastKnownUrl
                arr.put(
                    JSONObject()
                        .put("id", tab.id)
                        .put("url", BrowserTabStore.sanitizeUrlForPersistence(rawUrl))
                        .put("title", tab.webView.title?.takeIf { it.isNotBlank() } ?: tab.lastKnownTitle),
                )
            }
            app.getSharedPreferences(TAB_PREFS, Context.MODE_PRIVATE).edit()
                .putString("tabs", arr.toString())
                .putString("active", activeBrowserTabId)
                .putInt("next_seq", nextBrowserTabSeq)
                .apply()
        } catch (_: Exception) {
            // Persistence is best-effort; never crash browsing over it.
        }
    }

    private fun restoreTabsLocked(app: Context): Boolean {
        val prefs = app.getSharedPreferences(TAB_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString("tabs", null) ?: return false
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return false
        }
        if (arr.length() == 0) return false
        nextBrowserTabSeq = prefs.getInt("next_seq", 1).coerceAtLeast(1)
        val savedActiveId = prefs.getString("active", null)
        var restoredActive: BrowserTab? = null
        for (i in 0 until minOf(arr.length(), MAX_RESTORED_TABS)) {
            val obj = arr.optJSONObject(i) ?: continue
            val savedId = obj.optString("id")
            val tab = createTabLocked(app, savedId.takeIf { id -> browserTabs.none { it.id == id } })
            tab.lastKnownTitle = obj.optString("title")
            val url = BrowserTabStore.sanitizeUrlForPersistence(obj.optString("url"))
            tab.lastKnownUrl = url
            tab.needsInitialLoad = url.isNotEmpty()
            browserTabs.add(tab)
            if (tab.id == savedActiveId) restoredActive = tab
        }
        if (browserTabs.isEmpty()) return false
        val active = restoredActive ?: browserTabs.first()
        activeBrowserTabId = active.id
        BridgeHub.engine = active.engine
        if (active.needsInitialLoad && active.lastKnownUrl.isNotEmpty() && trafficGuard.checkUrl(active.lastKnownUrl) == null) {
            active.needsInitialLoad = false
            active.webView.loadUrl(active.lastKnownUrl)
        }
        refreshCachedTabsLocked()
        return true
    }

    private fun runOnMainBlocking(timeoutMs: Long = 5_000, block: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return true
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }
}
