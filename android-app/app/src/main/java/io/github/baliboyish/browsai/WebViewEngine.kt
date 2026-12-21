package io.github.baliboyish.browsai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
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
            return ActionOutcome("not_sent", blocked, "Blocked by Aibrows Traffic Sandbox")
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
        // Rich-text editors (contenteditable / role=textbox, e.g. the Google
        // Flow prompt box) have no `value`; frameworks only react to real
        // editing events. insertText via execCommand fires beforeinput/input
        // exactly like physical typing. Plain input/textarea keep the native
        // setter path so React-style controlled components still update.
        val script = """
            (function() {
              const el = window.__browsaiRefs && window.__browsaiRefs[$safeRef];
              if (!el) return JSON.stringify({ outcome: 'not_sent', error_code: 'stale_ref', hint: 'Call browser_snapshot again.' });
              el.focus();
              const tag = (el.tagName || '').toLowerCase();
              const isField = tag === 'input' || tag === 'textarea';
              const isRich = !isField && (el.isContentEditable || el.getAttribute('role') === 'textbox');
              if (!isField && !isRich) {
                return JSON.stringify({ outcome: 'not_sent', error_code: 'not_editable', hint: 'Element is not an input, textarea, or contenteditable editor.' });
              }
              if (isRich) {
                const sel = window.getSelection();
                const range = document.createRange();
                range.selectNodeContents(el);
                if ($clear) {
                  sel.removeAllRanges();
                  sel.addRange(range);
                } else {
                  range.collapse(false);
                  sel.removeAllRanges();
                  sel.addRange(range);
                }
                let ok = false;
                try { ok = document.execCommand('insertText', false, $safeText); } catch (e) { ok = false; }
                if (!ok) {
                  if ($clear) el.textContent = '';
                  el.textContent = (el.textContent || '') + $safeText;
                  el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: $safeText }));
                }
              } else {
                const newValue = $clear ? $safeText : (el.value || '') + $safeText;
                const proto = Object.getPrototypeOf(el);
                const descriptor = Object.getOwnPropertyDescriptor(proto, 'value');
                const setter = descriptor?.set;
                if (setter) {
                  setter.call(el, newValue);
                } else {
                  el.value = newValue;
                }
                el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: $safeText }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
              }
              if ($submit) {
                if (el.form) {
                  el.form.requestSubmit ? el.form.requestSubmit() : el.form.submit();
                } else {
                  for (const type of ['keydown', 'keypress', 'keyup']) {
                    el.dispatchEvent(new KeyboardEvent(type, { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                  }
                }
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
        val dir = direction.lowercase()
        // Heavy SPAs (e.g. Google Flow) scroll an inner container, not the
        // window. Try the window first; if it did not move, scroll the
        // largest scrollable element on the page instead.
        val script = """
            (function() {
              const dir = ${JSONObject.quote(dir)};
              const amt = $amt;
              function largestScrollable() {
                let best = null;
                let bestArea = 0;
                for (const el of document.querySelectorAll('*')) {
                  const st = getComputedStyle(el);
                  const oy = st.overflowY;
                  const ox = st.overflowX;
                  const canY = (oy === 'auto' || oy === 'scroll') && el.scrollHeight > el.clientHeight + 4;
                  const canX = (ox === 'auto' || ox === 'scroll') && el.scrollWidth > el.clientWidth + 4;
                  if (!canY && !canX) continue;
                  const area = el.clientWidth * el.clientHeight;
                  if (area > bestArea) { bestArea = area; best = el; }
                }
                return best;
              }
              const beforeX = window.scrollX;
              const beforeY = window.scrollY;
              if (dir === 'top') window.scrollTo(0, 0);
              else if (dir === 'bottom') window.scrollTo(0, document.documentElement.scrollHeight);
              else if (dir === 'up') window.scrollBy(0, -amt);
              else if (dir === 'left') window.scrollBy(-amt, 0);
              else if (dir === 'right') window.scrollBy(amt, 0);
              else window.scrollBy(0, amt);
              const windowMoved = window.scrollX !== beforeX || window.scrollY !== beforeY;
              if (!windowMoved) {
                const el = largestScrollable();
                if (el) {
                  if (dir === 'top') el.scrollTop = 0;
                  else if (dir === 'bottom') el.scrollTop = el.scrollHeight;
                  else if (dir === 'up') el.scrollBy(0, -amt);
                  else if (dir === 'left') el.scrollBy(-amt, 0);
                  else if (dir === 'right') el.scrollBy(amt, 0);
                  else el.scrollBy(0, amt);
                }
              }
              return JSON.stringify({ outcome: 'sent' });
            })();
        """.trimIndent()
        main.post {
            webView.evaluateJavascript(script) {
                onResult(ActionOutcome("sent"))
            }
        }
    }

    fun captureScreenshotBase64(maxWidth: Int = 720, quality: Int = 75): String? {
        return onMainSyncOrNull(timeoutMs = 10_000) {
            var w = webView.width
            var h = webView.height
            if (w <= 0 || h <= 0) {
                // No surface yet: the Browser UI tab is hidden, the app is
                // backgrounded, or this tab was never attached. Measure and
                // lay the WebView out offscreen so it can still draw,
                // instead of failing every screenshot with no_surface.
                // Attaching it later re-layouts at MATCH_PARENT as usual.
                w = 1080
                h = 1920
                webView.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                )
                webView.layout(0, 0, w, h)
            }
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
    private fun <T> onMainSyncOrNull(timeoutMs: Long = 5_000, block: () -> T): T? {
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
        return if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) ref.get() else null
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
