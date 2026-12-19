package main

import (
	"net"
	"net/netip"
	"net/url"
	"strings"
)

// PolicyMode defines how BrowsAI filters outbound browser traffic.
// Option A default is PolicyOpenWithGuard: normal web allowed, private/internal
// networks and non-HTTP(S) schemes always blocked, plus owner blocklist.
type PolicyMode string

const (
	PolicyOpenWithGuard PolicyMode = "open_with_guard"
	PolicyAllowlistOnly PolicyMode = "allowlist_only"
)

// TrafficPolicy enforces the MCP traffic sandbox rules for every URL navigated
// or requested inside BrowsAI.
type TrafficPolicy struct {
	Mode              PolicyMode
	Blocklist         []string
	Allowlist         []string
	BlockPrivateIPs   bool
}

// DefaultTrafficPolicy returns Option A: open web + automatic safety guard.
func DefaultTrafficPolicy() TrafficPolicy {
	return TrafficPolicy{
		Mode:            PolicyOpenWithGuard,
		BlockPrivateIPs: true,
	}
}

// Decision describes whether a URL is allowed through the traffic sandbox.
type Decision struct {
	Allowed bool
	Code    string
	Reason  string
}

var (
	privatePrefixes = mustPrefixes(
		"127.0.0.0/8",
		"10.0.0.0/8",
		"172.16.0.0/12",
		"192.168.0.0/16",
		"169.254.0.0/16",
		"100.64.0.0/10", // CGNAT / Tailscale
		"0.0.0.0/8",
		"::1/128",
		"fc00::/7",
		"fe80::/10",
	)

	redactedQueryKeys = map[string]struct{}{
		"token":         {},
		"access_token":  {},
		"refresh_token": {},
		"id_token":      {},
		"api_key":       {},
		"apikey":        {},
		"key":           {},
		"secret":        {},
		"password":      {},
		"passwd":        {},
		"auth":          {},
		"signature":     {},
		"sig":           {},
		"session":       {},
		"session_id":    {},
		"code":          {},
	}

	redactedHeaders = map[string]struct{}{
		"authorization":       {},
		"proxy-authorization": {},
		"cookie":              {},
		"set-cookie":          {},
		"x-api-key":           {},
		"x-browsai-secret":    {},
	}
)

func mustPrefixes(cidrs ...string) []netip.Prefix {
	out := make([]netip.Prefix, 0, len(cidrs))
	for _, c := range cidrs {
		out = append(out, netip.MustParsePrefix(c))
	}
	return out
}

// CheckURL validates a raw URL against the traffic sandbox policy.
func (p TrafficPolicy) CheckURL(raw string) Decision {
	parsed, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || parsed.Scheme == "" || parsed.Host == "" {
		return Decision{
			Allowed: false,
			Code:    "traffic.blocked_scheme",
			Reason:  "only valid http:// and https:// URLs are allowed",
		}
	}

	scheme := strings.ToLower(parsed.Scheme)
	if scheme != "http" && scheme != "https" {
		return Decision{
			Allowed: false,
			Code:    "traffic.blocked_scheme",
			Reason:  "scheme '" + scheme + "' is blocked by the traffic sandbox",
		}
	}

	host := strings.ToLower(strings.TrimSuffix(parsed.Hostname(), "."))
	if p.BlockPrivateIPs {
		if isBlockedHost(host) {
			return Decision{
				Allowed: false,
				Code:    "traffic.blocked_private_ip",
				Reason:  "loopback, private LAN, and Tailscale/internal hosts are blocked",
			}
		}
	}

	for _, pattern := range p.Blocklist {
		if hostMatches(host, pattern) {
			return Decision{
				Allowed: false,
				Code:    "traffic.blocked_domain",
				Reason:  "domain is on the owner blocklist",
			}
		}
	}

	if p.Mode == PolicyAllowlistOnly {
		allowed := false
		for _, pattern := range p.Allowlist {
			if hostMatches(host, pattern) {
				allowed = true
				break
			}
		}
		if !allowed {
			return Decision{
				Allowed: false,
				Code:    "traffic.not_in_allowlist",
				Reason:  "domain is not on the owner allowlist",
			}
		}
	}

	return Decision{Allowed: true}
}

func isBlockedHost(host string) bool {
	if host == "" || host == "localhost" || strings.HasSuffix(host, ".localhost") ||
		strings.HasSuffix(host, ".local") || strings.HasSuffix(host, ".internal") {
		return true
	}

	if addr, err := netip.ParseAddr(host); err == nil {
		addr = addr.Unmap()
		for _, prefix := range privatePrefixes {
			if prefix.Contains(addr) {
				return true
			}
		}
		return false
	}

	// Best-effort guard for dotted IPv4 literals parsed by net.ParseIP
	if ip := net.ParseIP(host); ip != nil {
		if addr, ok := netip.AddrFromSlice(ip); ok {
			addr = addr.Unmap()
			for _, prefix := range privatePrefixes {
				if prefix.Contains(addr) {
					return true
				}
			}
		}
	}

	return false
}

func hostMatches(host, pattern string) bool {
	p := strings.ToLower(strings.TrimSpace(strings.TrimSuffix(pattern, ".")))
	if p == "" {
		return false
	}
	if strings.HasPrefix(p, "*.") {
		base := strings.TrimPrefix(p, "*.")
		return host == base || strings.HasSuffix(host, "."+base)
	}
	return host == p || strings.HasSuffix(host, "."+p)
}

// RedactURL removes sensitive query parameter values before logging or returning URLs over MCP.
func RedactURL(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil {
		return raw
	}
	q := parsed.Query()
	changed := false
	for k := range q {
		if _, sensitive := redactedQueryKeys[strings.ToLower(k)]; sensitive {
			q.Set(k, "REDACTED")
			changed = true
		}
	}
	if changed {
		parsed.RawQuery = q.Encode()
	}
	return parsed.String()
}

// RedactHeaders returns a copy of headers with auth/cookie/secret headers stripped.
func RedactHeaders(headers map[string]string) map[string]string {
	if len(headers) == 0 {
		return nil
	}
	out := make(map[string]string, len(headers))
	for k, v := range headers {
		if _, sensitive := redactedHeaders[strings.ToLower(k)]; sensitive {
			out[k] = "REDACTED"
		} else {
			out[k] = v
		}
	}
	return out
}
