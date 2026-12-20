package io.github.baliboyish.browsai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * WebView-backed implementation of BrowserEngine.
 * All WebView interactions are marshaled safely onto the Android main thread.
 */
class WebViewEngine(
    private val webView: WebView,
    private val trafficGuard: TrafficGuard,
) : BrowserEngine {

    private val main = Handler(Looper.getMainLooper())

    override val currentUrl: String
        get() = onMainSyncOrNull { webView.url ?: "" } ?: ""

    override val currentTitle: String
        get() = onMainSyncOrNull { webView.title ?: "" } ?: ""

    override fun navigate(url: String): ActionOutcome {
        val blocked = trafficGuard.checkUrl(url)
        if (blocked != null) {
            return ActionOutcome("not_sent", blocked, "Blocked by BrowsAI Traffic Sandbox")
        }
        main.post { webView.loadUrl(url) }
        return ActionOutcome("sent")
    }

    override fun goBack(): ActionOutcome {
        val canGo = onMainSyncOrNull { webView.canGoBack() } ?: false
        if (!canGo) return ActionOutcome("not_sent", "no_history", "No previous page in history.")
        main.post { webView.goBack() }
        return ActionOutcome("sent")
    }

    override fun goForward(): ActionOutcome {
        val canGo = onMainSyncOrNull { webView.canGoForward() } ?: false
        if (!canGo) return ActionOutcome("not_sent", "no_history", "No forward page in history.")
        main.post { webView.goForward() }
        return ActionOutcome("sent")
    }

    override fun reload(): ActionOutcome {
        main.post { webView.reload() }
        return ActionOutcome("sent")
    }

    override fun snapshot(onlyInteractive: Boolean, maxNodes: Int, onResult: (String) -> Unit) {
        val script = SnapshotJs.buildSnapshotScript(onlyInteractive, maxNodes)
        main.post {
            webView.evaluateJavascript(script) { raw ->
                onResult(unescapeJsString(raw))
            }
        }
    }

    override fun click(ref: String, onResult: (ActionOutcome) -> Unit) {
        val script = SnapshotJs.buildClickScript(ref)
        main.post {
            webView.evaluateJavascript(script) { raw ->
                val json = try {
                    JSONObject(unescapeJsString(raw))
                } catch (_: Exception) {
                    null
                }
                onResult(
                    ActionOutcome(
                        outcome = json?.optString("outcome", "unknown") ?: "unknown",
                        errorCode = json?.optString("error_code")?.takeIf { it.isNotEmpty() },
                        hint = json?.optString("hint")?.takeIf { it.isNotEmpty() },
                    ),
                )
            }
        }
    }

    override fun type(ref: String, text: String, clear: Boolean, submit: Boolean, onResult: (ActionOutcome) -> Unit) {
        val safeRef = JSONObject.quote(ref)
        val safeText = JSONObject.quote(text)
        val newValue = if (clear) safeText else "(el.value || '') + $safeText"
        val script = """
            (function() {
              const el = window.__browsaiRefs && window.__browsaiRefs[$safeRef];
              if (!el) return JSON.stringify({ outcome: 'not_sent', error_code: 'stale_ref', hint: 'Call browser_snapshot again.' });
              el.focus();
              const proto = Object.getPrototypeOf(el);
              const descriptor = Object.getOwnPropertyDescriptor(proto, 'value');
              const setter = descriptor?.set;
              if (setter) {
                setter.call(el, $newValue);
              } else {
                el.value = $newValue;
              }
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              if ($submit && el.form) {
                el.form.requestSubmit ? el.form.requestSubmit() : el.form.submit();
              }
              return JSON.stringify({ outcome: 'sent' });
            })();
        """.trimIndent()
        main.post {
            webView.evaluateJavascript(script) { raw ->
                val json = try {
                    JSONObject(unescapeJsString(raw))
                } catch (_: Exception) {
                    null
                }
                onResult(
                    ActionOutcome(
                        outcome = json?.optString("outcome", "unknown") ?: "unknown",
                        errorCode = json?.optString("error_code")?.takeIf { it.isNotEmpty() },
                        hint = json?.optString("hint")?.takeIf { it.isNotEmpty() },
                    ),
                )
            }
        }
    }

    override fun scroll(direction: String, amount: Int, onResult: (ActionOutcome) -> Unit) {
        val amt = amount.coerceIn(50, 2000)
        val js = when (direction.lowercase()) {
            "up" -> "window.scrollBy(0, -$amt);"
            "left" -> "window.scrollBy(-$amt, 0);"
            "right" -> "window.scrollBy($amt, 0);"
            "top" -> "window.scrollTo(0, 0);"
            "bottom" -> "window.scrollTo(0, document.body.scrollHeight);"
            else -> "window.scrollBy(0, $amt);"
        }
        main.post {
            webView.evaluateJavascript(js) {
                onResult(ActionOutcome("sent"))
            }
        }
    }

    fun captureScreenshotBase64(maxWidth: Int = 720, quality: Int = 75): String? {
        return onMainSyncOrNull {
            val w = webView.width
            val h = webView.height
            if (w <= 0 || h <= 0) return@onMainSyncOrNull null
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            webView.draw(canvas)
            val targetW = maxWidth.coerceIn(240, 1080).coerceAtMost(w)
            val scaled = if (targetW < w) {
                val targetH = ((h.toFloat() / w) * targetW).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, targetW, targetH, true).also {
                    if (it != bitmap) bitmap.recycle()
                }
            } else {
                bitmap
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), out)
            scaled.recycle()
            return@onMainSyncOrNull Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } ?: null
    }

    /**
     * Runs `block` on the main thread, returning its result, or `null` if the
     * main thread does not respond within the timeout (no NPE / blocking hang).
     */
    private fun <T> onMainSyncOrNull(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val ref = AtomicReference<T?>()
        main.post {
            try {
                ref.set(block())
            } finally {
                latch.countDown()
            }
        }
        return if (latch.await(5, TimeUnit.SECONDS)) ref.get() else null
    }

    private fun unescapeJsString(raw: String?): String {
        if (raw == null || raw == "null") return "{}"
        return try {
            JSONObject("{\"v\":$raw}").getString("v")
        } catch (_: Exception) {
            raw
        }
    }
}
