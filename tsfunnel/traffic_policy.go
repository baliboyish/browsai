package main

import (
	"net"
	"net/netip"
	"net/url"
	"strconv"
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
		"0.0.0.0/8",
		"10.0.0.0/8",
		"127.0.0.0/8", // loopback
		"169.254.0.0/16", // link-local
		"172.16.0.0/12",
		"192.0.0.0/24", // IANA reserved
		"192.168.0.0/16",
		"198.18.0.0/15", // benchmark testing
		"100.64.0.0/10", // CGNAT / Tailscale
		"224.0.0.0/4",   // multicast
		"240.0.0.0/4",   // reserved
		"255.255.255.255/32", // limited broadcast
		"::1/128",
		"::/128",        // IPv6 unspecified
		"64:ff9b::/96",  // IPv4-IPv6 translation
		"fc00::/7",      // unique local
		"fe80::/10",     // link local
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

// canonicalIPv4 parses an IPv4 literal in WHATWG URL style: decimal,
// octal (leading 0), hex (0x), and 1-4 abbreviated parts where the final
// 1-3 octets are a dword. Returns the canonical 4-byte IP and true, or
// false if the input is not a valid IPv4 literal.
func canonicalIPv4(host string) (net.IP, bool) {
	parts := strings.Split(host, ".")
	// WHATWG: a trailing empty part (e.g. "127.0.0.1.") is dropped.
	if len(parts) > 1 && parts[len(parts)-1] == "" {
		parts = parts[:len(parts)-1]
	}
	if len(parts) < 1 || len(parts) > 4 {
		return nil, false
	}
	nums := make([]uint32, 0, len(parts))
	for _, part := range parts {
		if part == "" {
			return nil, false
		}
		base := 10
		switch {
		case strings.HasPrefix(part, "0x") || strings.HasPrefix(part, "0X"):
			base = 16
			part = part[2:]
		case len(part) > 1 && part[0] == '0':
			base = 8
		}
		n, err := strconv.ParseUint(part, base, 32)
		if err != nil {
			return nil, false
		}
		nums = append(nums, uint32(n))
	}
	var ip uint32
	switch len(nums) {
	case 1:
		ip = nums[0]
	case 2:
		if nums[0] > 0xff || nums[1] > 0xffffff {
			return nil, false
		}
		ip = (nums[0] << 24) | (nums[1] & 0xffffff)
	case 3:
		if nums[0] > 0xff || nums[1] > 0xff || nums[2] > 0xffff {
			return nil, false
		}
		ip = (nums[0] << 24) | (nums[1] << 16) | (nums[2] & 0xffff)
	case 4:
		for _, n := range nums {
			if n > 0xff {
				return nil, false
			}
		}
		ip = (nums[0] << 24) | (nums[1] << 16) | (nums[2] << 8) | nums[3]
	}
	return net.IPv4(byte(ip>>24), byte(ip>>16), byte(ip>>8), byte(ip)), true
}

func isBlockedHost(host string) bool {
	if host == "" || host == "localhost" || strings.HasSuffix(host, ".localhost") ||
		strings.HasSuffix(host, ".local") || strings.HasSuffix(host, ".internal") {
		return true
	}

	// Canonical IPv4 (WHATWG-style): catches decimal/octal/hex and
	// abbreviated forms (e.g. 0x7f.1, 0177.0.0.1, 2130706433) before any
	// prefix match, so obfuscated loopback/private addresses cannot bypass
	// the guard.
	if ip, ok := canonicalIPv4(host); ok {
		addr, _ := netip.AddrFromSlice(ip.To4())
		for _, prefix := range privatePrefixes {
			if prefix.Contains(addr) {
				return true
			}
		}
		return false
	}

	// IPv6 (incl. IPv4-mapped ::ffff:a.b.c.d, which netip unmaps to IPv4)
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
