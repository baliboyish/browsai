package main

import "testing"

func TestTrafficPolicyDefaultOpenWithGuard(t *testing.T) {
	p := DefaultTrafficPolicy()
	p.Blocklist = []string{"bank.example.com", "*.internal-corp.com"}

	cases := []struct {
		name    string
		url     string
		allowed bool
		code    string
	}{
		{"public https", "https://example.com/search?q=hello", true, ""},
		{"public http", "http://news.ycombinator.com/", true, ""},
		{"file scheme", "file:///etc/passwd", false, "traffic.blocked_scheme"},
		{"javascript scheme", "javascript:alert(1)", false, "traffic.blocked_scheme"},
		{"intent scheme", "intent://scan/#Intent;scheme=zxing;end", false, "traffic.blocked_scheme"},
		{"data scheme", "data:text/html,<h1>hi</h1>", false, "traffic.blocked_scheme"},
		{"localhost", "http://localhost:18787/rpc", false, "traffic.blocked_private_ip"},
		{"loopback ipv4", "http://127.0.0.1:18787/rpc", false, "traffic.blocked_private_ip"},
		{"loopback ipv6", "http://[::1]:18787/rpc", false, "traffic.blocked_private_ip"},
		{"lan 192.168", "http://192.168.1.1/", false, "traffic.blocked_private_ip"},
		{"lan 10.x", "http://10.0.0.1/", false, "traffic.blocked_private_ip"},
		{"metadata ip", "http://169.254.169.254/latest/meta-data/", false, "traffic.blocked_private_ip"},
		{"tailscale cgnat", "http://100.100.100.100/", false, "traffic.blocked_private_ip"},
		{"owner blocklist exact", "https://bank.example.com/login", false, "traffic.blocked_domain"},
		{"owner blocklist subdomain", "https://m.bank.example.com/", false, "traffic.blocked_domain"},
		{"owner blocklist wildcard", "https://app.internal-corp.com/", false, "traffic.blocked_domain"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := p.CheckURL(tc.url)
			if got.Allowed != tc.allowed || got.Code != tc.code {
				t.Fatalf("CheckURL(%q) = %+v, want allowed=%v code=%q", tc.url, got, tc.allowed, tc.code)
			}
		})
	}
}

func TestTrafficPolicyAllowlistOnly(t *testing.T) {
	p := TrafficPolicy{
		Mode:            PolicyAllowlistOnly,
		BlockPrivateIPs: true,
		Allowlist:       []string{"example.org", "*.wikipedia.org"},
	}

	if got := p.CheckURL("https://en.wikipedia.org/wiki/MCP"); !got.Allowed {
		t.Fatalf("expected wikipedia allowed, got %+v", got)
	}
	if got := p.CheckURL("https://evil.example.com/"); got.Allowed || got.Code != "traffic.not_in_allowlist" {
		t.Fatalf("expected not_in_allowlist, got %+v", got)
	}
}

func TestRedactURLAndHeaders(t *testing.T) {
	raw := "https://example.com/cb?q=ok&access_token=secret123&api_key=abc"
	redacted := RedactURL(raw)
	if redacted == raw || !contains(redacted, "access_token=REDACTED") || !contains(redacted, "api_key=REDACTED") || !contains(redacted, "q=ok") {
		t.Fatalf("unexpected RedactURL result: %s", redacted)
	}

	headers := RedactHeaders(map[string]string{
		"Authorization":    "Bearer topsecret",
		"Cookie":           "sid=xyz",
		"X-BrowsAI-Secret": "launchsecret",
		"Content-Type":     "application/json",
	})
	if headers["Authorization"] != "REDACTED" || headers["Cookie"] != "REDACTED" || headers["X-BrowsAI-Secret"] != "REDACTED" {
		t.Fatalf("expected sensitive headers redacted: %+v", headers)
	}
	if headers["Content-Type"] != "application/json" {
		t.Fatalf("expected Content-Type preserved: %+v", headers)
	}
}

func contains(s, sub string) bool {
	return len(s) >= len(sub) && (s == sub || len(sub) == 0 || indexString(s, sub) >= 0)
}

func indexString(s, sub string) int {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return i
		}
	}
	return -1
}
