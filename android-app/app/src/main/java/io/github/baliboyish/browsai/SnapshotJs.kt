package io.github.baliboyish.browsai

/**
 * Compact DOM/ARIA snapshotter injected into the active WebView.
 * Emits ephemeral [ref] IDs bound to a generation counter so stale refs
 * return `stale_ref` instead of clicking the wrong element.
 * Sensitive input values (password, credit card, OTP) are never included.
 */
object SnapshotJs {
    const val MIN_NODES = 10
    const val MAX_NODES = 600

    fun buildSnapshotScript(
        onlyInteractive: Boolean = true,
        maxNodes: Int = 120,
        offset: Int = 0,
        viewportOnly: Boolean = false,
    ): String {
        val limit = maxNodes.coerceIn(MIN_NODES, MAX_NODES)
        val startOffset = offset.coerceAtLeast(0)
        val selector = if (onlyInteractive) {
            "'a,button,input,textarea,select,[role=button],[role=link],[role=textbox],[role=searchbox],[role=combobox],[role=tab],[role=menuitem],[role=option],[role=switch],[role=checkbox],[role=radio],[contenteditable=\"true\"],[contenteditable=\"plaintext-only\"],[contenteditable=\"\"],[tabindex]'"
        } else {
            "'*'"
        }
        return """
            (function() {
              const gen = (window.__browsaiGen || 0) + 1;
              window.__browsaiGen = gen;
              window.__browsaiRefs = {};
              const selector = $selector;
              const limit = $limit;
              const startOffset = $startOffset;
              const viewportOnly = $viewportOnly;
              const viewportHeight = window.innerHeight || document.documentElement.clientHeight;
              const viewportWidth = window.innerWidth || document.documentElement.clientWidth;

              // Traverse document + open Shadow DOM roots (depth-bounded).
              const roots = [];
              const seenRoots = new Set();
              function collectRoots(root, depth) {
                if (!root || seenRoots.has(root) || depth > 12) return;
                seenRoots.add(root);
                roots.push(root);
                const all = root.querySelectorAll ? root.querySelectorAll('*') : [];
                for (const node of all) {
                  if (node.shadowRoot) collectRoots(node.shadowRoot, depth + 1);
                }
              }
              collectRoots(document, 0);

              const seenEls = new Set();
              const nodes = [];
              let matched = 0;
              let refSeq = 0;
              for (const root of roots) {
                const list = root.querySelectorAll ? root.querySelectorAll(selector) : [];
                for (const el of list) {
                  if (seenEls.has(el)) continue;
                  seenEls.add(el);
                  const rect = el.getBoundingClientRect();
                  if (rect.width <= 0 || rect.height <= 0) continue;
                  const inViewport = rect.bottom > 0 && rect.right > 0 &&
                      rect.top < viewportHeight && rect.left < viewportWidth;
                  if (viewportOnly && !inViewport) continue;
                  matched++;
                  if (matched <= startOffset) continue;
                  if (nodes.length >= limit) continue;
                  const ref = 'g' + gen + '_' + (++refSeq);
                  window.__browsaiRefs[ref] = el;
                  const tag = el.tagName.toLowerCase();
                  const role = (el.getAttribute('role') || '').toLowerCase();
                  const isPwd = tag === 'input' && (el.type || '').toLowerCase() === 'password';
                  const auto = (el.autocomplete || '').toLowerCase();
                  const isSensitive = isPwd ||
                      auto === 'cc-number' ||
                      auto === 'cc-csc' ||
                      auto.startsWith('cc-exp') ||
                      auto === 'one-time-code';
                  const isContentEditable = el.isContentEditable === true ||
                      el.getAttribute('contenteditable') === '' ||
                      el.getAttribute('contenteditable') === 'true' ||
                      el.getAttribute('contenteditable') === 'plaintext-only';
                  const isFormField = tag === 'input' || tag === 'textarea' || tag === 'select';
                  const isEditable = isFormField || isContentEditable ||
                      role === 'textbox' || role === 'searchbox' || role === 'combobox';
                  let currentValue = undefined;
                  if (isEditable) {
                    if (isSensitive) {
                      currentValue = '[REDACTED]';
                    } else if (tag === 'select') {
                      const opt = el.options && el.selectedIndex >= 0 ? el.options[el.selectedIndex] : null;
                      currentValue = (opt ? (opt.text || opt.value) : (el.value || '')).trim().slice(0, 200);
                    } else if (isFormField) {
                      currentValue = String(el.value == null ? '' : el.value).slice(0, 200);
                    } else {
                      currentValue = String(el.innerText || el.textContent || '').trim().slice(0, 200);
                    }
                  }
                  const label = isSensitive ? '[REDACTED]' : (el.getAttribute('aria-label') || el.innerText || el.placeholder || el.getAttribute('data-placeholder') || el.value || '').trim().slice(0, 80);
                  nodes.push({
                    ref,
                    tag,
                    role: el.getAttribute('role') || undefined,
                    type: el.type || undefined,
                    text: label,
                    value: currentValue,
                    href: tag === 'a' ? (el.getAttribute('href') || undefined) : undefined,
                    in_viewport: inViewport,
                    checked: el.checked || undefined,
                    selected: el.selected || undefined,
                  });
                }
              }
              const nextOffset = startOffset + nodes.length;
              const hasMore = matched > nextOffset;
              return JSON.stringify({
                gen,
                untrusted_page_data: true,
                url: location.href,
                title: document.title,
                total_matched: matched,
                offset: startOffset,
                returned: nodes.length,
                has_more: hasMore,
                next_offset: hasMore ? nextOffset : null,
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
              if (!el || !el.isConnected) return JSON.stringify({ outcome: 'not_sent', error_code: 'stale_ref', hint: 'Call browser_snapshot again.' });
              el.scrollIntoView({ block: 'center', behavior: 'instant' });
              el.click();
              return JSON.stringify({ outcome: 'sent' });
            })();
        """.trimIndent()
    }
}
