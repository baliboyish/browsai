package io.github.baliboyish.browsai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.View
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * WebView-backed implementation of BrowserEngine.
 * All WebView interactions are marshaled safely onto the Android main thread.
 */
class WebViewEngine(
    private val webView: WebView,
    private val trafficGuard: TrafficGuard,
) : BrowserEngine {

    sealed class ScreenshotResult {
        data class Ok(val base64: String) : ScreenshotResult()
        data object BlankFrame : ScreenshotResult()
        data object NoSurface : ScreenshotResult()
    }

    private data class ShotViewState(
        val needsForce: Boolean,
        val attached: Boolean,
        val shown: Boolean,
        val windowVisibility: Int,
        val hasParent: Boolean,
        val width: Int,
        val height: Int,
    )

    private companion object {
        const val SHOT_TAG = "BrowsAI-Shot"
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cachedUrl: String = ""
    @Volatile private var cachedTitle: String = ""
    @Volatile var desktopMode: Boolean = false

    override val currentUrl: String
        get() {
            val live = onMainSyncOrNull(timeoutMs = 3_000) { webView.url ?: "" }
            if (live != null) {
                if (live.isNotEmpty() && live != "about:blank") cachedUrl = live
                return live.ifEmpty { cachedUrl }
            }
            return cachedUrl
        }

    override val currentTitle: String
        get() {
            val live = onMainSyncOrNull(timeoutMs = 3_000) { webView.title ?: "" }
            if (live != null) {
                if (live.isNotBlank()) cachedTitle = live
                return live.ifBlank { cachedTitle }
            }
            return cachedTitle
        }

    override fun navigate(url: String): ActionOutcome {
        val blocked = trafficGuard.checkUrl(url)
        if (blocked != null) {
            return ActionOutcome("not_sent", blocked, "Blocked by Aibrows Traffic Sandbox")
        }
        cachedUrl = url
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
                const editable = (rawEl.querySelector && rawEl.querySelector('[contenteditable="true"],[contenteditable="plaintext-only"],[contenteditable=""],textarea,input,[role="textbox"],[role="searchbox"],[role="combobox"]'))
                  || (rawEl.closest && rawEl.closest('[contenteditable="true"],[contenteditable="plaintext-only"],[contenteditable=""]'));
                if (editable) el = editable;
              }
              if (el.scrollIntoView) el.scrollIntoView({ block: 'center', behavior: 'instant' });
              el.focus();
              const tag = (el.tagName || '').toLowerCase();
              const role = (el.getAttribute && (el.getAttribute('role') || '').toLowerCase()) || '';
              const isField = tag === 'input' || tag === 'textarea';
              const isRich = !isField && (el.isContentEditable || role === 'textbox' || role === 'searchbox' || role === 'combobox');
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
              const isPwd = tag === 'input' && (el.type || '').toLowerCase() === 'password';
              const auto = (el.autocomplete || '').toLowerCase();
              const isSensitive = isPwd ||
                  auto === 'cc-number' ||
                  auto === 'cc-csc' ||
                  auto.startsWith('cc-exp') ||
                  auto === 'one-time-code';
              const resultingValue = isSensitive
                  ? '[REDACTED]'
                  : (isField ? String(el.value == null ? '' : el.value) : String(el.innerText || el.textContent || '').trim()).slice(0, 200);
              return JSON.stringify({ outcome: 'sent', value: resultingValue });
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
                        value = if (json != null && json.has("value") && !json.isNull("value")) {
                            json.optString("value")
                        } else {
                            null
                        },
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
              const movedDist = Math.hypot(window.scrollX - beforeX, window.scrollY - beforeY);
              let moved = movedDist >= Math.min(24, amt * 0.25);
              if (!moved) {
                const el = bestScrollableContainer();
                if (el) {
                  moved = applyScroll(el) || movedDist > 0;
                } else {
                  moved = movedDist > 0;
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
        return when (val res = captureScreenshotResult(maxWidth, quality)) {
            is ScreenshotResult.Ok -> res.base64
            else -> null
        }
    }

    fun captureScreenshotResult(maxWidth: Int = 720, quality: Int = 75): ScreenshotResult {
        // 1. Ensure WebView is resumed and measured BEFORE waiting for load/frames
        //    so Chromium has a real 1080x1920 viewport even when backgrounded.
        val ready = onMainSyncOrNull(timeoutMs = 5_000) {
            webView.onResume()
            webView.resumeTimers()
            ensureMeasuredLocked()
            true
        } ?: return ScreenshotResult.NoSurface
        if (!ready) return ScreenshotResult.NoSurface

        // 2. If a navigation just started, wait briefly for initial paint.
        waitForInitialPageLoad(maxWaitMs = 2_500)

        // Detached (parent removed on destroy) or hidden-window WebViews may
        // never produce a compositor frame in NORMAL mode; escalate per
        // ScreenshotAttemptPolicy instead of repeating the same draw.
        val needsForce = onMainSyncOrNull(timeoutMs = 5_000) {
            ScreenshotAttemptPolicy.needsForcedRendering(
                attachedToWindow = webView.isAttachedToWindow,
                shown = webView.isShown,
                windowVisible = webView.windowVisibility == View.VISIBLE,
                hasParent = webView.parent != null,
            )
        } ?: false

        val retryDelays = longArrayOf(0L, 220L, 380L, 600L)
        var bitmap: Bitmap? = null
        var blank = true

        for (attempt in retryDelays.indices) {
            if (retryDelays[attempt] > 0L) {
                try {
                    Thread.sleep(retryDelays[attempt])
                } catch (_: InterruptedException) {
                    break
                }
            }
            val mode = ScreenshotAttemptPolicy.modeForAttempt(attempt, needsForce)
            val frameReady = if (mode == ShotMode.CAPTURE_PICTURE) {
                true
            } else {
                waitForVisualFrame(timeoutMs = 600)
            }
            val candidate = when (mode) {
                ShotMode.NORMAL -> drawWebViewBitmap(forceSoftwareLayer = false, slowDocument = false)
                ShotMode.SOFTWARE -> drawWebViewBitmap(forceSoftwareLayer = true, slowDocument = false)
                ShotMode.SLOW_DOCUMENT -> drawWebViewBitmap(forceSoftwareLayer = true, slowDocument = true)
                ShotMode.CAPTURE_PICTURE -> drawCapturePictureBitmap()
            } ?: continue
            // capturePicture rasterizes the whole document; viewport-relative
            // canvas compositing would misplace elements there, so skip it.
            if (mode != ShotMode.CAPTURE_PICTURE) {
                compositeVisibleCanvases(candidate)
            }
            blank = isBitmapBlank(candidate)
            Log.d(
                SHOT_TAG,
                "attempt=$attempt mode=$mode needsForce=$needsForce frameReady=$frameReady " +
                    "blank=$blank size=${candidate.width}x${candidate.height} url=$cachedUrl",
            )
            if (!blank) {
                bitmap?.recycle()
                bitmap = candidate
                break
            }
            bitmap?.recycle()
            bitmap = candidate
        }

        val finalBitmap = bitmap ?: return ScreenshotResult.NoSurface
        val curUrl = currentUrl
        if (blank && curUrl.isNotEmpty() && curUrl != "about:blank") {
            finalBitmap.recycle()
            return ScreenshotResult.BlankFrame
        }

        val w = finalBitmap.width
        val h = finalBitmap.height
        val targetW = maxWidth.coerceIn(240, 1080).coerceAtMost(w)
        val scaled = if (targetW < w) {
            val targetH = ((h.toFloat() / w) * targetW).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(finalBitmap, targetW, targetH, true).also {
                if (it != finalBitmap) finalBitmap.recycle()
            }
        } else {
            finalBitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), out)
        scaled.recycle()
        return ScreenshotResult.Ok(Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
    }

    private fun waitForInitialPageLoad(maxWaitMs: Long) {
        if (Looper.myLooper() == Looper.getMainLooper()) return
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val progress = onMainSyncOrNull(timeoutMs = 1_500) { webView.progress } ?: 100
            if (progress >= 100) {
                val readyState = evaluateReadyState(timeoutMs = 800)
                if (readyState == "complete" || readyState == "interactive" || readyState == null) break
            }
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun evaluateReadyState(timeoutMs: Long): String? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<String?>(null)
        main.post {
            try {
                webView.evaluateJavascript("document.readyState") { raw ->
                    ref.set(unescapeJsString(raw))
                    latch.countDown()
                }
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        return if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) ref.get() else null
    }

    /**
     * Composites visible same-origin <canvas> elements (2D & WebGL) onto the
     * software screenshot bitmap when the WebView is detached/backgrounded and
     * GPU-backed canvas layers would otherwise draw empty.
     */
    private fun compositeVisibleCanvases(target: Bitmap) {
        if (Looper.myLooper() == Looper.getMainLooper()) return
        val script = """
            (function() {
              const out = [];
              const vw = window.innerWidth || document.documentElement.clientWidth || 1;
              const vh = window.innerHeight || document.documentElement.clientHeight || 1;
              const roots = [];
              const seen = new Set();
              function walk(r, d) {
                if (!r || seen.has(r) || d > 10) return;
                seen.add(r);
                roots.push(r);
                const all = r.querySelectorAll ? r.querySelectorAll('*') : [];
                for (const n of all) {
                  if (n.shadowRoot) walk(n.shadowRoot, d + 1);
                }
              }
              walk(document, 0);
              for (const r of roots) {
                const list = r.querySelectorAll ? r.querySelectorAll('canvas') : [];
                for (const c of list) {
                  if (out.length >= 6) break;
                  const rect = c.getBoundingClientRect();
                  if (rect.width < 24 || rect.height < 24) continue;
                  if (rect.bottom <= 0 || rect.right <= 0 || rect.top >= vh || rect.left >= vw) continue;
                  try {
                    const dataUrl = c.toDataURL('image/png');
                    if (dataUrl && dataUrl.startsWith('data:image/png;base64,')) {
                      out.push({
                        x: rect.left / vw,
                        y: rect.top / vh,
                        w: rect.width / vw,
                        h: rect.height / vh,
                        b64: dataUrl.slice('data:image/png;base64,'.length)
                      });
                    }
                  } catch (e) {}
                }
              }
              return JSON.stringify(out);
            })();
        """.trimIndent()
        val latch = CountDownLatch(1)
        val rawRef = AtomicReference<String?>(null)
        main.post {
            try {
                webView.evaluateJavascript(script) { raw ->
                    rawRef.set(unescapeJsString(raw))
                    latch.countDown()
                }
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        if (!latch.await(1_500, TimeUnit.MILLISECONDS)) return
        val jsonStr = rawRef.get() ?: return
        val arr = try {
            JSONArray(jsonStr)
        } catch (_: Exception) {
            return
        }
        if (arr.length() == 0) return
        val canvas = Canvas(target)
        val tw = target.width.toFloat()
        val th = target.height.toFloat()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val b64 = obj.optString("b64")
            if (b64.isEmpty()) continue
            val bytes = try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (_: Exception) {
                continue
            }
            val cbmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            try {
                if (!isBitmapBlank(cbmp)) {
                    val left = (obj.optDouble("x", 0.0) * tw).toFloat()
                    val top = (obj.optDouble("y", 0.0) * th).toFloat()
                    val right = left + (obj.optDouble("w", 0.0) * tw).toFloat()
                    val bottom = top + (obj.optDouble("h", 0.0) * th).toFloat()
                    if (right > left && bottom > top) {
                        canvas.drawBitmap(cbmp, null, RectF(left, top, right, bottom), null)
                    }
                }
            } finally {
                cbmp.recycle()
            }
        }
    }

    private fun waitForVisualFrame(timeoutMs: Long): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return true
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
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Must be called on the main thread. Resumes the WebView and, when it is
     * detached or its window is hidden (the background cases), tells Chromium
     * the window is visible, optionally enables slow whole-document draw, and
     * re-lays out to the offscreen target size. Returns the view state seen
     * BEFORE any forcing, for diagnostics.
     */
    private fun prepareForScreenshotLocked(slowDocument: Boolean): ShotViewState {
        webView.onResume()
        webView.resumeTimers()
        webView.setWillNotDraw(false)
        if (webView.visibility != View.VISIBLE) {
            webView.visibility = View.VISIBLE
        }
        val state = ShotViewState(
            needsForce = ScreenshotAttemptPolicy.needsForcedRendering(
                attachedToWindow = webView.isAttachedToWindow,
                shown = webView.isShown,
                windowVisible = webView.windowVisibility == View.VISIBLE,
                hasParent = webView.parent != null,
            ),
            attached = webView.isAttachedToWindow,
            shown = webView.isShown,
            windowVisibility = webView.windowVisibility,
            hasParent = webView.parent != null,
            width = webView.width,
            height = webView.height,
        )
        if (state.needsForce) {
            try {
                webView.dispatchWindowVisibilityChanged(View.VISIBLE)
            } catch (e: Exception) {
                Log.d(SHOT_TAG, "dispatchWindowVisibilityChanged failed: ${e.message}")
            }
        }
        if (slowDocument) {
            try {
                WebView.enableSlowWholeDocumentDraw()
            } catch (e: Throwable) {
                Log.d(SHOT_TAG, "enableSlowWholeDocumentDraw failed: ${e.message}")
            }
        }
        ensureMeasuredLocked(force = state.needsForce)
        return state
    }

    private fun drawWebViewBitmap(forceSoftwareLayer: Boolean, slowDocument: Boolean): Bitmap? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val prevLayer = webView.layerType
            val state = prepareForScreenshotLocked(slowDocument)
            val forced = forceSoftwareLayer || state.needsForce
            if (forced) {
                webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            }
            return try {
                val (w, h) = ensureMeasuredLocked(force = state.needsForce)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                webView.draw(Canvas(bmp))
                bmp
            } finally {
                if (forced) webView.setLayerType(prevLayer, null)
            }
        }

        val prevLayer = AtomicReference(View.LAYER_TYPE_NONE)
        val stateRef = AtomicReference<ShotViewState?>(null)
        val forcedRef = AtomicBoolean(false)
        val ready = CountDownLatch(1)
        main.post {
            try {
                prevLayer.set(webView.layerType)
                val state = prepareForScreenshotLocked(slowDocument)
                stateRef.set(state)
                val forced = forceSoftwareLayer || state.needsForce
                forcedRef.set(forced)
                if (forced) {
                    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    webView.requestLayout()
                    // Nudge scroll by 1px and back to force Chromium software
                    // rasterization on detached background WebViews (plain pages
                    // without <canvas> elements).
                    webView.scrollBy(0, 1)
                    webView.scrollBy(0, -1)
                }
                webView.invalidate()
                // Either signal means a frame/picture was produced; the latch
                // result is checked by the caller path below instead of
                // blindly drawing after a fixed timeout.
                webView.setPictureListener(
                    object : WebView.PictureListener {
                        override fun onNewPicture(view: WebView?, picture: Picture?) {
                            ready.countDown()
                        }
                    },
                )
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
        val frameReady = ready.await(800, TimeUnit.MILLISECONDS)
        onMainSyncOrNull(timeoutMs = 2_000) {
            try {
                webView.setPictureListener(null)
            } catch (_: Exception) {
            }
            true
        }
        val st = stateRef.get()
        Log.d(
            SHOT_TAG,
            "draw force=$forceSoftwareLayer slow=$slowDocument frameReady=$frameReady " +
                "attached=${st?.attached} shown=${st?.shown} windowVis=${st?.windowVisibility} " +
                "hasParent=${st?.hasParent} size=${st?.width}x${st?.height}",
        )
        return onMainSyncOrNull(timeoutMs = 10_000) {
            try {
                val (w, h) = ensureMeasuredLocked(force = st?.needsForce == true)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                webView.draw(canvas)
                bmp
            } finally {
                webView.setLayerType(prevLayer.get(), null)
            }
        }
    }

    /**
     * Last-resort rasterization via the legacy whole-document picture API,
     * which does not depend on a window-attached compositor surface. Must be
     * called on the main thread.
     */
    private fun drawCapturePictureLocked(): Bitmap? {
        return try {
            prepareForScreenshotLocked(slowDocument = true)
            webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            val pic: Picture? = webView.capturePicture()
            val w = pic?.width ?: 0
            val h = pic?.height ?: 0
            Log.d(SHOT_TAG, "capturePicture size=${w}x$h")
            if (w <= 0 || h <= 0 || w > 4096 || h > 8192) {
                null
            } else {
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                pic?.draw(Canvas(bmp))
                bmp
            }
        } catch (e: Throwable) {
            Log.d(SHOT_TAG, "capturePicture failed: ${e.message}")
            null
        }
    }

    private fun drawCapturePictureBitmap(): Bitmap? {
        if (Looper.myLooper() == Looper.getMainLooper()) return drawCapturePictureLocked()
        return onMainSyncOrNull(timeoutMs = 10_000) { drawCapturePictureLocked() }
    }

    private fun ensureMeasuredLocked(force: Boolean = false): Pair<Int, Int> {
        var w = webView.width
        var h = webView.height
        val targetW = if (desktopMode) DesktopModeConfig.DESKTOP_OFFSCREEN_WIDTH else DesktopModeConfig.MOBILE_OFFSCREEN_WIDTH
        val targetH = if (desktopMode) DesktopModeConfig.DESKTOP_OFFSCREEN_HEIGHT else DesktopModeConfig.MOBILE_OFFSCREEN_HEIGHT
        if (force || w <= 0 || h <= 0) {
            w = targetW
            h = targetH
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
