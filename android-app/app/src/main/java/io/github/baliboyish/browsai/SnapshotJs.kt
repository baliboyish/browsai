package io.github.baliboyish.browsai

/**
 * Compact DOM/ARIA snapshotter injected into the active WebView.
 * Emits ephemeral [ref] IDs bound to a generation counter so stale refs
 * return `stale_ref` instead of clicking the wrong element.
 * Sensitive input values (password, credit card, OTP) are never included.
 */
object SnapshotJs {
    fun buildSnapshotScript(onlyInteractive: Boolean = true, maxNodes: Int = 120): String {
        val limit = maxNodes.coerceIn(10, 300)
        return """
            (function() {
              const gen = (window.__browsaiGen || 0) + 1;
              window.__browsaiGen = gen;
              window.__browsaiRefs = {};
              const selector = ${if (onlyInteractive) "'a,button,input,textarea,select,[role=button],[role=link],[role=textbox],[contenteditable=\"true\"],[contenteditable=\"\"],[tabindex]'" else "'*'"};
              const nodes = [];
              let i = 0;
              for (const el of document.querySelectorAll(selector)) {
                if (nodes.length >= $limit) break;
                const rect = el.getBoundingClientRect();
                if (rect.width <= 0 || rect.height <= 0) continue;
                const ref = 'g' + gen + '_' + (++i);
                window.__browsaiRefs[ref] = el;
                const tag = el.tagName.toLowerCase();
                const isPwd = tag === 'input' && (el.type || '').toLowerCase() === 'password';
                const auto = (el.autocomplete || '').toLowerCase();
                const isSensitive = isPwd ||
                    auto === 'cc-number' ||
                    auto === 'cc-csc' ||
                    auto.startsWith('cc-exp') ||
                    auto === 'one-time-code';
                const viewportHeight = window.innerHeight || document.documentElement.clientHeight;
                const viewportWidth = window.innerWidth || document.documentElement.clientWidth;
                const inViewport = rect.bottom > 0 && rect.right > 0 &&
                    rect.top < viewportHeight && rect.left < viewportWidth;
                const label = isSensitive ? '[REDACTED]' : (el.getAttribute('aria-label') || el.innerText || el.placeholder || el.getAttribute('data-placeholder') || el.value || '').trim().slice(0, 80);
                nodes.push({
                  ref,
                  tag,
                  role: el.getAttribute('role') || undefined,
                  type: el.type || undefined,
                  text: label,
                  href: tag === 'a' ? (el.getAttribute('href') || undefined) : undefined,
                  in_viewport: inViewport,
                  checked: el.checked || undefined,
                  selected: el.selected || undefined,
                });
              }
              return JSON.stringify({
                gen,
                untrusted_page_data: true,
                url: location.href,
                title: document.title,
                nodes
              });
            })();
        """.trimIndent()
    }

    fun buildClickScript(ref: String): String {
        val safe = ref.replace("'", "")
        return """
            (function() {
              const el = window.__browsaiRefs && window.__browsaiRefs['$safe'];
              if (!el) return JSON.stringify({ outcome: 'not_sent', error_code: 'stale_ref', hint: 'Call browser_snapshot again.' });
              el.scrollIntoView({ block: 'center', behavior: 'instant' });
              el.click();
              return JSON.stringify({ outcome: 'sent' });
            })();
        """.trimIndent()
    }
}
