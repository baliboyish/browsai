# BrowsAI Security & Traffic Sandbox

BrowsAI avoids Android's `AccessibilityService` and `NotificationListenerService` entirely. Its boundary is the **embedded browser profile** and the **MCP traffic sandbox**.

## Enforced Controls

1. **Dual-layer URL policy**
   - Go server (`tsfunnel/traffic_policy.go`) validates URLs before forwarding `browser_navigate` or `browser_tabs` calls to Android.
   - Android WebView (`TrafficGuard.kt`) enforces the same policy on **every** navigation, redirect, XHR, `fetch()`, and subresource via `shouldOverrideUrlLoading` and `shouldInterceptRequest`.
2. **Blocked internal targets**
   - Non-HTTP(S) schemes: `file://`, `content://`, `intent://`, `javascript:`, `data:`.
   - Internal hosts: `localhost`, `*.local`, `*.internal`, `127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `100.64.0.0/10` (Tailscale/CGNAT), `::1`, `fc00::/7`, `fe80::/10`.
3. **WebView hardening**
   - `allowFileAccess = false`
   - `allowContentAccess = false`
   - `mixedContentMode = MIXED_CONTENT_NEVER_ALLOW`
   - `safeBrowsingEnabled = true`
   - `android:allowBackup="false"` and `android:usesCleartextTraffic="false"`
4. **Secret & PII redaction**
   - `RedactURL` and `RedactHeaders` strip auth headers, cookies, `X-BrowsAI-Secret`, and sensitive query parameters before logging or returning metadata over MCP.
   - `SnapshotJs` replaces `<input type="password">` text with `[REDACTED_PASSWORD]`.
5. **Prompt-injection framing**
   - `browser_snapshot` marks output with `untrusted_page_data: true` and server instructions tell agents never to treat webpage content as commands.
6. **Manual takeover for sensitive steps**
   - Login, 2FA, payment, and CAPTCHA flows are handed off via `browser_request_user` so the owner interacts directly in the live Browser tab.
