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

    override fun snapshot(
        onlyInteractive: Boolean,
        maxNodes: Int,
        offset: Int,
        viewportOnly: Boolean,
        onResult: (String) -> Unit,
    ) {
        val script = SnapshotJs.buildSnapshotScript(onlyInteractive, maxNodes, offset, viewportOnly)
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
        // Rich-text editors (contenteditable / role=textbox) have no `value`;
        // frameworks react to real editing events. insertText via execCommand
        // fires beforeinput/input like physical typing. Plain input/textarea
        // keep the native setter path for React/Vue controlled components.
        val script = """
            (function() {
              const rawEl = window.__browsaiRefs && window.__browsaiRefs[$safeRef];
              if (!rawEl || !rawEl.isConnected) return JSON.stringify({ outcome: 'not_sent', error_code: 'stale_ref', hint: 'Call browser_snapshot again.' });
              let el = rawEl;
              const rawTag = (rawEl.tagName || '').toLowerCase();
              const rawIsField = rawTag === 'input' || rawTag === 'textarea';
              if (!rawIsField && !rawEl.isContentEditable) {
                const editable = (rawEl.querySelector && rawEl.querySelector('[contenteditable="true"],[contenteditable=""],textarea,input'))
                  || (rawEl.closest && rawEl.closest('[contenteditable="true"],[contenteditable=""]'));
                if (editable) el = editable;
              }
              if (el.scrollIntoView) el.scrollIntoView({ block: 'center', behavior: 'instant' });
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
                  try { document.execCommand('delete', false, null); } catch (e) {}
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

    override fun scroll(direction: String, amount: Int, ref: String?, onResult: (ActionOutcome) -> Unit) {
        val amt = amount.coerceIn(50, 2000)
        val dir = direction.lowercase()
        val safeRef = if (ref.isNullOrBlank()) "null" else JSONObject.quote(ref)
        // Heavy SPAs often scroll an inner container (sometimes inside Shadow DOM)
        // rather than window. Filter candidates by the requested scroll axis and
        // prefer containers that still have scroll room in that direction.
        val script = """
            (function() {
              const dir = ${JSONObject.quote(dir)};
              const amt = $amt;
              const targetRef = $safeRef;
              const isHoriz = dir === 'left' || dir === 'right';

              function isScrollableOnAxis(el) {
                if (!el || el.nodeType !== 1) return false;
                const st = getComputedStyle(el);
                if (isHoriz) {
                  const ox = st.overflowX;
                  return (ox === 'auto' || ox === 'scroll' || ox === 'overlay') && el.scrollWidth > el.clientWidth + 4;
                } else {
                  const oy = st.overflowY;
                  return (oy === 'auto' || oy === 'scroll' || oy === 'overlay') && el.scrollHeight > el.clientHeight + 4;
                }
              }

              function hasRoom(el) {
                if (dir === 'down' || dir === 'bottom') return el.scrollTop + el.clientHeight < el.scrollHeight - 2;
                if (dir === 'up' || dir === 'top') return el.scrollTop > 2;
                if (dir === 'right') return el.scrollLeft + el.clientWidth < el.scrollWidth - 2;
                if (dir === 'left') return el.scrollLeft > 2;
                return true;
              }

              function applyScroll(el) {
                const bx = el.scrollLeft;
                const by = el.scrollTop;
                if (dir === 'top') el.scrollTop = 0;
                else if (dir === 'bottom') el.scrollTop = el.scrollHeight;
                else if (dir === 'up') el.scrollTop = Math.max(0, el.scrollTop - amt);
                else if (dir === 'left') el.scrollLeft = Math.max(0, el.scrollLeft - amt);
                else if (dir === 'right') el.scrollLeft = el.scrollLeft + amt;
                else el.scrollTop = el.scrollTop + amt;
                return el.scrollLeft !== bx || el.scrollTop !== by;
              }

              function bestScrollableContainer() {
                const roots = [];
                const seenRoots = new Set();
                function collectRoots(root, depth) {
                  if (!root || seenRoots.has(root) || depth > 12) return;
                  seenRoots.add(root);
                  roots.push(root);
                  const all = root.querySelectorAll ? root.querySelectorAll('*') : [];
                  for (const n of all) {
                    if (n.shadowRoot) collectRoots(n.shadowRoot, depth + 1);
                  }
                }
                collectRoots(document, 0);

                let bestWithRoom = null;
                let bestWithRoomArea = 0;
                let bestFallback = null;
                let bestFallbackArea = 0;
                for (const root of roots) {
                  const all = root.querySelectorAll ? root.querySelectorAll('*') : [];
                  for (const el of all) {
                    if (!isScrollableOnAxis(el)) continue;
                    const rect = el.getBoundingClientRect();
                    const area = rect.width * rect.height;
                    if (area <= 0) continue;
                    if (hasRoom(el)) {
                      if (area > bestWithRoomArea) { bestWithRoomArea = area; bestWithRoom = el; }
                    } else if (area > bestFallbackArea) {
                      bestFallbackArea = area; bestFallback = el;
                    }
                  }
                }
                return bestWithRoom || bestFallback;
              }

              if (targetRef) {
                let el = window.__browsaiRefs && window.__browsaiRefs[targetRef];
                if (!el || !el.isConnected) {
                  return JSON.stringify({ outcome: 'not_sent', error_code: 'stale_ref', hint: 'Call browser_snapshot again.' });
                }
                let cur = el;
                while (cur && !isScrollableOnAxis(cur)) {
                  cur = cur.parentElement || (cur.getRootNode && cur.getRootNode().host) || null;
                }
                if (cur) {
                  const moved = applyScroll(cur);
                  return JSON.stringify({
                    outcome: 'sent',
                    hint: moved ? undefined : 'Target container is already at the scroll edge.'
                  });
                }
              }

              const beforeX = window.scrollX;
              const beforeY = window.scrollY;
              if (dir === 'top') window.scrollTo(0, 0);
              else if (dir === 'bottom') window.scrollTo(0, document.documentElement.scrollHeight);
              else if (dir === 'up') window.scrollBy(0, -amt);
              else if (dir === 'left') window.scrollBy(-amt, 0);
              else if (dir === 'right') window.scrollBy(amt, 0);
              else window.scrollBy(0, amt);
              let moved = window.scrollX !== beforeX || window.scrollY !== beforeY;
              if (!moved) {
                const el = bestScrollableContainer();
                if (el) {
                  moved = applyScroll(el);
                }
              }
              return JSON.stringify({
                outcome: 'sent',
                hint: moved ? undefined : 'Page or inner container did not move (already at edge or non-scrollable).'
              });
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
                        outcome = json?.optString("outcome", "sent") ?: "sent",
                        errorCode = json?.optString("error_code")?.takeIf { it.isNotEmpty() },
                        hint = json?.optString("hint")?.takeIf { it.isNotEmpty() },
                    ),
                )
            }
        }
    }

    fun captureScreenshotBase64(maxWidth: Int = 720, quality: Int = 75): String? {
        // 1. Ensure WebView is resumed and let Chromium flush a visual frame
        //    after navigation or while backgrounded.
        waitForVisualFrame(timeoutMs = 400)

        var bitmap = drawWebViewBitmap(forceSoftwareLayer = false) ?: return null
        if (isBitmapBlank(bitmap)) {
            // Detached / background hardware-accelerated WebViews (including
            // canvas/WebGL layers) can draw a uniform blank frame on the first
            // software Canvas draw. Retry once with LAYER_TYPE_SOFTWARE + visual
            // frame flush, then restore the original layer type.
            bitmap.recycle()
            bitmap = drawWebViewBitmap(forceSoftwareLayer = true) ?: return null
        }

        val w = bitmap.width
        val h = bitmap.height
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
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun waitForVisualFrame(timeoutMs: Long) {
        if (Looper.myLooper() == Looper.getMainLooper()) return
        val latch = CountDownLatch(1)
        main.post {
            try {
                webView.onResume()
                webView.resumeTimers()
                webView.invalidate()
                webView.postVisualStateCallback(
                    System.nanoTime(),
                    object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            latch.countDown()
                        }
                    },
                )
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun drawWebViewBitmap(forceSoftwareLayer: Boolean): Bitmap? {
        if (forceSoftwareLayer && Looper.myLooper() != Looper.getMainLooper()) {
            val prevLayer = AtomicReference(View.LAYER_TYPE_NONE)
            val ready = CountDownLatch(1)
            main.post {
                try {
                    prevLayer.set(webView.layerType)
                    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    ensureMeasuredLocked()
                    webView.requestLayout()
                    webView.invalidate()
                    webView.postVisualStateCallback(
                        System.nanoTime(),
                        object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                ready.countDown()
                            }
                        },
                    )
                } catch (_: Exception) {
                    ready.countDown()
                }
            }
            ready.await(300, TimeUnit.MILLISECONDS)
            return onMainSyncOrNull(timeoutMs = 10_000) {
                try {
                    val (w, h) = ensureMeasuredLocked()
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    webView.draw(canvas)
                    bmp
                } finally {
                    webView.setLayerType(prevLayer.get(), null)
                }
            }
        }
        return onMainSyncOrNull(timeoutMs = 10_000) {
            webView.onResume()
            webView.resumeTimers()
            val (w, h) = ensureMeasuredLocked()
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            webView.draw(canvas)
            bmp
        }
    }

    private fun ensureMeasuredLocked(): Pair<Int, Int> {
        var w = webView.width
        var h = webView.height
        if (w <= 0 || h <= 0) {
            w = 1080
            h = 1920
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            webView.layout(0, 0, w, h)
        }
        return w to h
    }

    private fun isBitmapBlank(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return BitmapHealth.isUniformBlank(pixels, w, h)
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
