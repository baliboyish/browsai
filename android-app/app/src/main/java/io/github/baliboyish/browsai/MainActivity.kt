package io.github.baliboyish.browsai

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * BrowsAI main shell with Home | Browser | Settings tabs styled with
 * DroidPod's dark utility palette (#141619 ground, #1C2026 cards, #1F7A31 green).
 */
class MainActivity : AppCompatActivity() {

    private val colBg = Color.parseColor("#141619")
    private val colSurface = Color.parseColor("#1C2026")
    private val colSurfaceAlt = Color.parseColor("#1E2227")
    private val colStroke = Color.parseColor("#2A3038")
    private val colText = Color.parseColor("#F1F3F5")
    private val colDim = Color.parseColor("#9AA4B0")
    private val colGreen = Color.parseColor("#1F7A31")
    private val colGreenSurface = Color.parseColor("#16281E")
    private val colGreenStroke = Color.parseColor("#274835")
    private val colGreenText = Color.parseColor("#56D364")
    private val colAmberSurface = Color.parseColor("#292014")
    private val colAmberStroke = Color.parseColor("#543D1D")
    private val colAmberText = Color.parseColor("#F0B072")

    private lateinit var webView: WebView
    private val trafficGuard = TrafficGuard()
    private lateinit var engine: WebViewEngine

    private lateinit var homeView: View
    private lateinit var browserView: View
    private lateinit var settingsView: View

    private lateinit var tabHome: Button
    private lateinit var tabBrowser: Button
    private lateinit var tabSettings: Button

    private lateinit var statusBanner: LinearLayout
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var pauseBtn: Button
    private lateinit var handoffBanner: LinearLayout
    private lateinit var handoffText: TextView
    private lateinit var urlInput: EditText
    private lateinit var blocklistInput: EditText
    private lateinit var modeFunnelBtn: Button
    private lateinit var modeTailnetBtn: Button

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            webViewClient = trafficGuard
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                    if (msg != null) {
                        BridgeHub.recordConsole(msg.messageLevel().name, msg.message())
                    }
                    return super.onConsoleMessage(msg)
                }
            }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.safeBrowsingEnabled = true
        }

        engine = WebViewEngine(webView, trafficGuard)
        BridgeHub.engine = engine
        BridgeHub.trafficGuard = trafficGuard
        BridgeHub.onUserHandoff = { reason ->
            runOnUiThread {
                handoffText.text = reason ?: "Agent paused for manual action."
                handoffBanner.visibility = View.VISIBLE
                showTab(1)
                updateStatusBanner()
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        root.addView(buildTopBar())
        homeView = buildHomeTab()
        browserView = buildBrowserTab()
        settingsView = buildSettingsTab()
        root.addView(homeView)
        root.addView(browserView)
        root.addView(settingsView)
        setContentView(root)

        showTab(0)
        updateStatusBanner()
        updateModeButtons()

        val serviceIntent = Intent(this, BridgeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        if (savedInstanceState == null) {
            webView.loadUrl("https://example.com")
        }
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        val title = TextView(this).apply {
            text = "BrowsAI"
            textSize = 20f
            setTextColor(colText)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(title)

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundRect(colSurfaceAlt, colStroke, dp(10))
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        tabHome = tabButton("Home") { showTab(0) }
        tabBrowser = tabButton("Browser") { showTab(1) }
        tabSettings = tabButton("Settings") { showTab(2) }
        tabs.addView(tabHome)
        tabs.addView(tabBrowser)
        tabs.addView(tabSettings)
        bar.addView(tabs)
        return bar
    }

    private fun buildHomeTab(): View {
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }

        statusBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundRect(colGreenSurface, colGreenStroke, dp(14))
        }
        val statusTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusTitle = TextView(this).apply {
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colGreenText)
        }
        statusSub = TextView(this).apply {
            textSize = 12f
            setTextColor(colDim)
        }
        statusTextCol.addView(statusTitle)
        statusTextCol.addView(statusSub)
        pauseBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(colText)
            background = roundRect(colSurface, colStroke, dp(8))
            setOnClickListener {
                BridgeHub.paused = !BridgeHub.paused
                if (!BridgeHub.paused) {
                    BridgeHub.pendingUserReason = null
                    handoffBanner.visibility = View.GONE
                }
                updateStatusBanner()
            }
        }
        statusBanner.addView(statusTextCol)
        statusBanner.addView(pauseBtn)
        col.addView(statusBanner)

        val infoCard = card().apply {
            addView(sectionHeading("MCP Traffic Sandbox"))
            addView(
                bodyText(
                    "Open web + automatic safety guard.\n" +
                        "• Blocks file://, content://, intent://, javascript:, data:\n" +
                        "• Blocks localhost, home LAN, and Tailscale internal IPs\n" +
                        "• Zero Android Accessibility permissions required",
                ),
            )
            val openBtn = Button(this@MainActivity).apply {
                text = "Open live Browser tab"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = roundRect(colGreen, colGreen, dp(10))
                setOnClickListener { showTab(1) }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) }
            }
            addView(openBtn)
        }
        col.addView(infoCard)
        scroll.addView(col)
        return scroll
    }

    private fun buildBrowserTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        handoffBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundRect(colAmberSurface, colAmberStroke, 0)
            visibility = View.GONE
        }
        handoffText = TextView(this).apply {
            setTextColor(colAmberText)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val resumeBtn = Button(this).apply {
            text = "Resume Agent"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundRect(colGreen, colGreen, dp(8))
            setOnClickListener {
                BridgeHub.pendingUserReason = null
                BridgeHub.paused = false
                handoffBanner.visibility = View.GONE
                updateStatusBanner()
            }
        }
        handoffBanner.addView(handoffText)
        handoffBanner.addView(resumeBtn)
        col.addView(handoffBanner)

        val urlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(colSurface)
        }
        urlInput = EditText(this).apply {
            hint = "https://example.com"
            setHintTextColor(colDim)
            setTextColor(colText)
            textSize = 13f
            isSingleLine = true
            setBackgroundColor(colBg)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val goBtn = Button(this).apply {
            text = "Go"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundRect(colGreen, colGreen, dp(8))
            setOnClickListener {
                val target = urlInput.text.toString().trim()
                if (target.isNotEmpty()) engine.navigate(target)
            }
        }
        urlBar.addView(urlInput)
        urlBar.addView(goBtn)
        col.addView(urlBar)
        col.addView(webView)
        return col
    }

    private fun buildSettingsTab(): View {
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }

        val networkCard = card().apply {
            addView(sectionHeading("Network mode (Tailscale)"))
            addView(bodyText("Switch between Public Funnel (for cloud agents) and Tailnet Only (private network)."))
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) }
            }
            modeFunnelBtn = Button(this@MainActivity).apply {
                text = "Public Funnel"
                isAllCaps = false
                setOnClickListener {
                    BridgeHub.networkMode = "funnel"
                    updateModeButtons()
                    updateStatusBanner()
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { rightMargin = dp(6) }
            }
            modeTailnetBtn = Button(this@MainActivity).apply {
                text = "Tailnet Only"
                isAllCaps = false
                setOnClickListener {
                    BridgeHub.networkMode = "tailnet"
                    updateModeButtons()
                    updateStatusBanner()
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { leftMargin = dp(6) }
            }
            row.addView(modeFunnelBtn)
            row.addView(modeTailnetBtn)
            addView(row)
        }
        col.addView(networkCard)

        val blockCard = card().apply {
            addView(sectionHeading("Owner domain blocklist"))
            addView(bodyText("Comma-separated domains the AI may never visit (e.g. mybank.com, *.internal.co)."))
            blocklistInput = EditText(this@MainActivity).apply {
                hint = "mybank.com, *.example.org"
                setHintTextColor(colDim)
                setTextColor(colText)
                textSize = 13f
                background = roundRect(colBg, colStroke, dp(8))
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) }
            }
            val saveBtn = Button(this@MainActivity).apply {
                text = "Save blocklist"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = roundRect(colGreen, colGreen, dp(10))
                setOnClickListener {
                    trafficGuard.blocklist = blocklistInput.text.toString()
                        .split(",")
                        .map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() }
                        .toSet()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) }
            }
            addView(blocklistInput)
            addView(saveBtn)
        }
        col.addView(blockCard)

        scroll.addView(col)
        return scroll
    }

    private fun showTab(index: Int) {
        homeView.visibility = if (index == 0) View.VISIBLE else View.GONE
        browserView.visibility = if (index == 1) View.VISIBLE else View.GONE
        settingsView.visibility = if (index == 2) View.VISIBLE else View.GONE
        listOf(tabHome, tabBrowser, tabSettings).forEachIndexed { i, btn ->
            btn.setTextColor(if (i == index) colText else colDim)
            btn.background = if (i == index) roundRect(colSurface, colStroke, dp(8)) else null
        }
    }

    private fun updateStatusBanner() {
        val paused = BridgeHub.paused
        val modeLabel = if (BridgeHub.networkMode == "funnel") "Public Funnel" else "Tailnet Only"
        if (paused) {
            statusBanner.background = roundRect(colAmberSurface, colAmberStroke, dp(14))
            statusTitle.setTextColor(colAmberText)
            statusTitle.text = "Paused"
            statusSub.text = "Agent actions are blocked until you resume"
            pauseBtn.text = "Resume"
        } else {
            statusBanner.background = roundRect(colGreenSurface, colGreenStroke, dp(14))
            statusTitle.setTextColor(colGreenText)
            statusTitle.text = "Live · $modeLabel"
            statusSub.text = "Loopback RPC 127.0.0.1:${BridgeService.RPC_PORT}"
            pauseBtn.text = "Pause"
        }
    }

    private fun updateModeButtons() {
        val funnel = BridgeHub.networkMode == "funnel"
        modeFunnelBtn.setTextColor(if (funnel) Color.WHITE else colDim)
        modeFunnelBtn.background = roundRect(if (funnel) colGreen else colBg, colStroke, dp(8))
        modeTailnetBtn.setTextColor(if (!funnel) Color.WHITE else colDim)
        modeTailnetBtn.background = roundRect(if (!funnel) colGreen else colBg, colStroke, dp(8))
    }

    private fun tabButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            minHeight = dp(32)
            minimumHeight = dp(32)
            minWidth = dp(64)
            minimumWidth = dp(64)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { onClick() }
        }
    }

    private fun card(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundRect(colSurface, colStroke, dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
    }

    private fun sectionHeading(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colText)
        }
    }

    private fun bodyText(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(colDim)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(6), 0, 0)
        }
    }

    private fun roundRect(fill: Int, stroke: Int, radius: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = radius.toFloat()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        BridgeHub.onUserHandoff = null
        BridgeHub.engine = null
        webView.destroy()
        super.onDestroy()
    }
}
