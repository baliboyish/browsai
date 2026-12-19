package io.github.baliboyish.browsai

/**
 * Compact DOM/ARIA snapshotter injected into the active WebView.
 * Emits ephemeral [ref] IDs bound to a generation counter so stale refs
 * return `stale_ref` instead of clicking the wrong element.
 * Password input values are never included.
 */
object SnapshotJs {
    fun buildSnapshotScript(onlyInteractive: Boolean = true, maxNodes: Int = 120): String {
        val limit = maxNodes.coerceIn(10, 300)
        return """
            (function() {
              const gen = (window.__browsaiGen || 0) + 1;
              window.__browsaiGen = gen;
              window.__browsaiRefs = {};
              const selector = ${if (onlyInteractive) "'a,button,input,textarea,select,[role=button],[role=link],[tabindex]'" else "'*'"};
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
                const label = (el.getAttribute('aria-label') || el.innerText || el.placeholder || el.value || '').trim().slice(0, 80);
                nodes.push({
                  ref,
                  tag,
                  role: el.getAttribute('role') || undefined,
                  type: el.type || undefined,
                  text: isPwd ? '[REDACTED_PASSWORD]' : label,
                  href: tag === 'a' ? (el.getAttribute('href') || undefined) : undefined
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
              el.click();
              return JSON.stringify({ outcome: 'sent' });
            })();
        """.trimIndent()
    }
}
