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

## Pairing & OAuth Hardening

- **Brute-force pairing guard:** a global 6-digit pairing-code failure counter (the public funnel hides the real client IP). After 5 failures the pairing code rotates and `/authorize` is locked with escalating backoff (1m, 2m, 4m, max 1h), answering HTTP `429` with a `Retry-After` header.
- **Single-use pairing code:** the code rotates after a successful pairing and carries a 10-minute TTL; expired codes are rotated and rejected.
- **Dynamic Client Registration (DCR) limits:** max 20 registered clients (oldest unpaired client evicted when full), `client_name` capped at 64 characters, max 5 `redirect_uris`, rejection of `javascript:`/`data:`/`file:` schemes and fragments, and `http://` allowed only for loopback (`localhost`/`127.0.0.1`/`::1`).
- **Consent page security headers:** `X-Frame-Options: DENY`, `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'`, `Cache-Control: no-store`, `Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`.
- **OAuth scope enforcement:** read-only tools (`browser_status`, `browser_snapshot`, `browser_screenshot`, `browser_network_log`, `browser_console_log`, `browser_wait`, `browser_tabs list`) require `browser:read`; all other tools require `browser:control`.
- **Constant-time secret comparison:** the `X-BrowsAI-Secret` on the sealed loopback RPC is compared with `MessageDigest.isEqual` to prevent timing leaks.

## DNS rebinding & `*.nip.io` limitations

The traffic sandbox blocks loopback, private LAN, link-local, multicast, and reserved IP literals — including obfuscated WHATWG IPv4 forms (hex, octal, dword, abbreviated 1–4 part) — before any URL reaches the WebView. Two residual limitations apply:

- **DNS rebinding:** a public domain whose DNS answer is re-pointed to a private IP after the initial policy check can bypass a URL-string-only guard. BrowsAI re-validates on every navigation, redirect, and subresource, but long-lived connections to a rebinding domain remain a residual risk.
- **`*.nip.io` / wildcard DNS:** `*.nip.io` resolves arbitrary IP addresses through DNS. Because the guard decides on the URL host string at request time, a `*.nip.io` hostname that resolves to a private address is not blocked by hostname alone (the IP is resolved by the connection layer after the policy check). Treat `*.nip.io` and similar wildcard DNS services as untrusted for sensitive contexts.

## Funnel Verification & Release Integrity

- **External Funnel self-probe:** `TSRunner` never treats NetMap `CertDomains` as proof of live TLS. It checks cached X.509 validity via `LocalClient.CertStatus`, warms cold ACME certificates proactively, and probes `https://<dns>/.well-known/oauth-protected-resource` over public DNS (`1.1.1.1` / `8.8.8.8`) while rejecting private/CGNAT (`100.64.0.0/10`) targets so split-DNS or local hairpin routing cannot mask an unreachable Funnel.
- **Consistent APK signing:** CI compiles a fresh `libtsfunnel.so` for `android-app` on every build (never trusting a stale committed binary), and `.github/workflows/release.yml` requires a persistent release keystore so Obtainium upgrades never silently fall back to ephemeral debug keys.
