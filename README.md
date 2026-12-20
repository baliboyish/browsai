# Aibrows

*(Package ID: `io.github.baliboyish.browsai`, formerly BrowsAI)*

Turn an Android phone browser into a remote **MCP server** for **Muse, Claude, ChatGPT, and Gemini** — using **[DroidPod](https://github.com/HyunSeob/droidpod)'s** exact network/MCP protocol architecture, **without** the Android Accessibility sandbox.

> **No Accessibility Service. No Notification Listener. No Restricted Settings.**
> Aibrows runs inside an isolated Android `WebView` + an **MCP Traffic Sandbox**.

## Architecture

```text
Remote MCP client (Muse / Claude / ChatGPT / Gemini)
        │  HTTPS · Streamable HTTP MCP (2025-03-26) · OAuth 2.0
        ▼
Public Funnel or Tailnet Only   (switchable in Settings)
        │
        ▼
Android phone — Aibrows (io.github.baliboyish.browsai)
  ├── tsfunnel/ (Go)        MCP server + TrafficPolicy gate + Tailscale seam
  │     └── 127.0.0.1:19787  sealed with per-launch X-BrowsAI-Secret
  └── android-app/ (Kotlin) WebView + TrafficGuard + SnapshotJs + BridgeService
```

## Traffic Sandbox (Option A Default: Open Web + Safety Guard)

- Allows normal `http://` and `https://` browsing.
- Always blocks non-HTTP(S) schemes (`file://`, `content://`, `intent://`, `javascript:`, `data:`).
- Always blocks loopback, private LAN, link-local/metadata, and Tailscale CGNAT (`100.64.0.0/10`) hosts so a prompt-injected webpage cannot probe your router, tailnet, or local IPC ports.
- Supports owner-defined **blocklist** (and optional strict **allowlist** mode).
- Redacts `Authorization`, `Cookie`, `Set-Cookie`, `X-BrowsAI-Secret`, and sensitive URL query tokens before logging.
- Marks snapshot/console output as untrusted page data and redacts `<input type="password">` values.

See [docs/security.md](docs/security.md) for the full threat model.

## Repo Layout

```text
browsai/
├── contract/
│   ├── mcp-initialize.json   # Server info, instructions, protocol 2025-03-26
│   ├── mcp-tools.json        # 12 v1 MCP tool schemas
│   └── events.txt            # IPC & activity log events
├── tsfunnel/                 # Go MCP server + OAuth 2.0 + control plane + traffic sandbox
│   ├── main.go
│   ├── mcp.go
│   ├── oauth.go              # RFC 7591 DCR + PKCE S256 + 6-digit pairing consent page
│   ├── control.go            # Sealed 127.0.0.1:19788 control API (pause/revoke/policy)
│   ├── traffic_policy.go
│   ├── traffic_policy_test.go
│   ├── oauth_test.go
│   └── contract_test.go
├── android-app/              # Gradle + Kotlin Android app (no Accessibility)
│   └── app/src/main/java/io/github/baliboyish/browsai/
│       ├── BrowserEngine.kt
│       ├── WebViewEngine.kt  # Main-thread WebView actions + JPEG screenshot capture
│       ├── TrafficGuard.kt   # shouldInterceptRequest sandbox + request log
│       ├── SnapshotJs.kt     # Compact DOM/ARIA snapshot + [ref] + password redaction
│       ├── LocalRpcServer.kt # Sealed 127.0.0.1:19787 RPC + BridgeHub
│       ├── BridgeService.kt  # Foreground service supervising the bridge
│       └── MainActivity.kt   # Home | Browser | Settings dark utility UI
├── .github/workflows/ci.yml  # Go vet + race tests
└── docs/
    └── security.md
```

## Quick Test (Go MCP Server)

```bash
cd tsfunnel
go vet ./... && go test -race -v ./...
```

Run locally (with OAuth 2.0 enabled — prints the 6-digit pairing code):

```bash
cd tsfunnel
BROWSAI_MODE=local BROWSAI_LISTEN_ADDR=127.0.0.1:8787 go run .
```

*(Pass `BROWSAI_ALLOW_UNAUTH=1` only for isolated local debugging.)*

## Pairing your AI (easiest path)

1. In the app's **Home** tab, wait for **LIVE** and your MCP URL, then tap **Copy AI pairing prompt**.
2. Paste that prompt into your AI client (Claude / ChatGPT / Gemini connector, Muse, OpenCode, …). It tells the AI to register itself, open the consent page, and **ask you** for the 6-digit code.
3. Read the 6-digit code from the BrowsAI Home screen and give it to the AI (or type it on the consent page yourself). The code is never inside the copied prompt — that step stays manual on purpose.
4. After pairing, ask the AI to call `browser_status` to verify the connection.

Paired clients persist across app restarts (tokens are stored as hashes on-device). Access tokens last 30 days and are renewed by a rotating 90-day refresh token where the client supports it, so pairing is normally a one-time step per client. Tap **Revoke All** in the app to cut access instantly.

## First-Time Funnel Setup

When a brand-new node joins your tailnet in **Public Funnel** mode, Let's Encrypt must issue its first certificate via ACME `dns-01` and Funnel ingress must propagate. This typically takes **1–5 minutes**:

- **`TLS WAIT` (`Preparing TLS certificate…`)** — BrowsAI is proactively requesting the Let's Encrypt certificate in the background. Keep BrowsAI open and **avoid toggling network mode** during this step (restarting the bridge cancels the in-flight ACME order).
- **`FUNNEL WAIT` (`Preparing Public Funnel…`)** — the local TLS certificate is valid on disk; BrowsAI is probing `https://<node>/.well-known/oauth-protected-resource` over public DNS (`1.1.1.1` / `8.8.8.8`) to verify reachability.
- **`LIVE · Public Funnel` (`FUNNEL OK`)** — both TLS and external public Funnel ingress have been verified. If another VPN on the phone later blocks inbound Funnel traffic, the banner automatically drops to **`FUNNEL WARN`**.

## APK Signing & Obtainium Updates

All releases published by `.github/workflows/release.yml` use a single permanent release keystore stored in GitHub Actions Secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`). Run once on your laptop to align local Gradle builds and GitHub Releases:

```bash
./scripts/setup-github-signing.sh
```

> Migrating from an ephemeral debug-signed build (`<= v0.3.8`) requires one final uninstall/reinstall; every release signed with the permanent keystore updates in-place via Obtainium without losing pairing or WebView sessions.

## Status

- **v0.3.9 (current):** MCP contract specs, Go MCP server (OAuth hardening, scopes, ping/notifications, image screenshots, SSRF canonicalization) + `tailscale.com/tsnet` (`libtsfunnel.so`) with proactive ACME cert warm-up, real `CertStatus`, and public Funnel self-probe + Settings recovery controls (**Re-verify Funnel**, **Reset Tailscale Node**) + CI fresh `.so` packaging + deterministic release signing workflow.
- **Next:** Multi-tab support, `browser_read` (Readability extraction), `browser_press_key`/`browser_select`, and policy persistence across restarts.
