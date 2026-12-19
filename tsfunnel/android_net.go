package main

import (
	"context"
	"crypto/x509"
	"log"
	"net"
	"os"
	"runtime"
	"strings"
	"time"

	"tailscale.com/net/netmon"
)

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
			// Some carrier/mobile networks block UDP/53 to public
			// resolvers; fall back to TCP/53 before giving up.
			for _, proto := range []string{"udp", "tcp"} {
				for _, server := range dnsServers {
					conn, err := d.DialContext(ctx, proto, server)
					if err == nil {
						return conn, nil
					}
					lastErr = err
				}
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
	if gw := strings.TrimSpace(os.Getenv("ANDROID_GATEWAY")); gw != "" {
		setDefaultRouteGateway(gw)
	}
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		ipNet := ifaceIPNet()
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

// ifaceIPNet returns the address reported for the default interface. The
// Android app passes the active network's real address (ANDROID_IFACE_IP);
// the previous code hardcoded the TEST-NET-1 documentation address
// 192.0.2.2, which can confuse netmon/magicsock viability checks.
func ifaceIPNet() *net.IPNet {
	if raw := strings.TrimSpace(os.Getenv("ANDROID_IFACE_IP")); raw != "" {
		if ip := net.ParseIP(raw); ip != nil {
			if ip4 := ip.To4(); ip4 != nil {
				return &net.IPNet{IP: ip4, Mask: net.CIDRMask(24, 32)}
			}
			return &net.IPNet{IP: ip, Mask: net.CIDRMask(64, 128)}
		}
	}
	_, ipNet, _ := net.ParseCIDR("192.0.2.2/24")
	ipNet.IP = net.ParseIP("192.0.2.2")
	return ipNet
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
