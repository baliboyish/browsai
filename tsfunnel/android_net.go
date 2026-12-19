package main

import (
	"context"
	"crypto/x509"
	"log"
	"net"
	"net/http"
	"os"
	"runtime"
	"strings"
	"time"

	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
)

func init() {
	// Tailscale omits ipn/localapi/cert.go on GOOS=android; register the ACME cert
	// handler so tsnet.ListenFunnel / ListenTLS can provision Let's Encrypt certs.
	if runtime.GOOS != "android" {
		return
	}
	localapi.Register("cert/", func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		if !h.PermitWrite && !h.PermitCert {
			http.Error(w, "cert access denied", http.StatusForbidden)
			return
		}
		domain, ok := strings.CutPrefix(r.URL.Path, "/localapi/v0/cert/")
		if !ok || domain == "" {
			http.Error(w, "invalid cert domain", http.StatusBadRequest)
			return
		}
		var minValidity time.Duration
		if s := r.URL.Query().Get("min_validity"); s != "" {
			if d, err := time.ParseDuration(s); err == nil {
				minValidity = d
			}
		}
		pair, err := h.LocalBackend().GetCertPEMWithValidity(r.Context(), domain, minValidity)
		if err != nil {
			log.Printf("tsnet ACME cert(%s) error: %v", domain, err)
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "text/plain")
		switch r.URL.Query().Get("type") {
		case "", "crt", "cert":
			_, _ = w.Write(pair.CertPEM)
		case "key":
			_, _ = w.Write(pair.KeyPEM)
		case "pair":
			_, _ = w.Write(pair.KeyPEM)
			_, _ = w.Write(pair.CertPEM)
		default:
			http.Error(w, "invalid type", http.StatusBadRequest)
		}
	})
}

// setupAndroidNetworkEnv fixes three Android API 30+ GOOS=android issues:
//  1. Missing /etc/resolv.conf → pure-Go DNS resolver using ANDROID_DNS + public fallback.
//  2. CA cert paths → point SSL_CERT_DIR to Conscrypt/system cacerts.
//  3. SELinux blocks netlink_route_socket → register a fallback interface getter
//     with netmon so tsnet never hits "route ip+net: netlinkrib: permission denied".
func setupAndroidNetworkEnv() {
	if runtime.GOOS != "android" {
		return
	}

	// 1. DNS resolver (Android has no /etc/resolv.conf)
	dnsServers := parseDNSServers(os.Getenv("ANDROID_DNS"))
	if len(dnsServers) == 0 {
		dnsServers = []string{"1.1.1.1:53", "8.8.8.8:53"}
	}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			d := net.Dialer{Timeout: 3 * time.Second}
			var lastErr error
			for _, server := range dnsServers {
				conn, err := d.DialContext(ctx, "udp", server)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}

	// 2. Android system / Conscrypt CA roots
	if os.Getenv("SSL_CERT_DIR") == "" {
		candidates := []string{
			"/apex/com.android.conscrypt/cacerts",
			"/system/etc/security/cacerts",
		}
		var found []string
		for _, dir := range candidates {
			if st, err := os.Stat(dir); err == nil && st.IsDir() {
				found = append(found, dir)
			}
		}
		if len(found) > 0 {
			_ = os.Setenv("SSL_CERT_DIR", strings.Join(found, ":"))
		}
	}
	if pool, err := x509.SystemCertPool(); err != nil || pool == nil {
		log.Printf("WARN: SystemCertPool init failed: %v", err)
	}

	// 3. Avoid netlink_route_socket SELinux denials on Android API 30+
	defaultIface := strings.TrimSpace(os.Getenv("ANDROID_DEFAULT_IFACE"))
	if defaultIface == "" {
		defaultIface = "wlan0"
	}
	setDefaultRouteInterface(defaultIface)
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		_, ipNet, _ := net.ParseCIDR("192.0.2.2/24")
		ipNet.IP = net.ParseIP("192.0.2.2")
		return []netmon.Interface{{
			Interface: &net.Interface{
				Index: 1,
				MTU:   1500,
				Name:  defaultIface,
				Flags: net.FlagUp | net.FlagBroadcast | net.FlagMulticast,
			},
			AltAddrs: []net.Addr{ipNet},
		}}, nil
	})
}

func parseDNSServers(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	var out []string
	for _, part := range strings.Split(raw, ",") {
		p := strings.TrimSpace(part)
		if p == "" {
			continue
		}
		if _, _, err := net.SplitHostPort(p); err != nil {
			p = net.JoinHostPort(p, "53")
		}
		out = append(out, p)
	}
	return out
}
