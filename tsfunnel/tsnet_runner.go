package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/tsnet"
)

// TSStatus captures the live state of the embedded Tailscale node for the
// Android app's Home screen (via /control/status).
type TSStatus struct {
	Mode             string   `json:"mode"`
	BackendState     string   `json:"backend_state"`
	AuthURL          string   `json:"auth_url,omitempty"`
	DNSName          string   `json:"dns_name,omitempty"`
	MCPURL           string   `json:"mcp_url,omitempty"`
	Error            string   `json:"error,omitempty"`
	TLSReady         bool     `json:"tls_ready"`
	CertValid        bool     `json:"cert_valid"`
	CertWarming      bool     `json:"cert_warming"`
	CertDomains      []string `json:"cert_domains,omitempty"`
	TLSError         string   `json:"funnel_tls_error,omitempty"`
	FunnelReady      bool     `json:"funnel_ready"`
	FunnelProbeAt    int64    `json:"funnel_probe_at,omitempty"`
	FunnelProbeError string   `json:"funnel_probe_error,omitempty"`
}

// TSRunner manages an embedded tailscale.com/tsnet node supporting both
// Public Funnel (HTTPS :443 public) and Tailnet Only (HTTPS :443 private).
type TSRunner struct {
	mu                 sync.RWMutex
	status             TSStatus
	mode               string
	hostname           string
	stateDir           string
	server             *tsnet.Server
	listenErr          string // terminal listener error; pollStatus must never clear it
	tlsErr             string // last GetCertificate / warm-up error
	warmingDomain      string
	certWarmOKDomain   string // fallback if CertStatus is unsupported
	certWarming        bool
	funnelProbedOK     bool
	funnelProbedDomain string
	funnelProbeAt      int64
	funnelProbeErr     string
	probeNowCh         chan struct{}
	probeFunc          func(ctx context.Context, dns string) error
}

func NewTSRunner(mode, hostname, stateDir string) *TSRunner {
	if hostname == "" {
		hostname = "browsai"
	}
	if stateDir == "" {
		stateDir = filepath.Join(".", "tsnet-state")
	}
	return &TSRunner{
		mode:       mode,
		hostname:   hostname,
		stateDir:   stateDir,
		probeNowCh: make(chan struct{}, 1),
		probeFunc:  probePublicFunnel,
		status: TSStatus{
			Mode:         mode,
			BackendState: "Starting",
		},
	}
}

func (r *TSRunner) Status() TSStatus {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.status
}

func (r *TSRunner) setStatus(fn func(*TSStatus)) {
	r.mu.Lock()
	defer r.mu.Unlock()
	fn(&r.status)
}

// computeReadiness computes truthful TLS and Funnel readiness flags.
// CertDomains from the NetMap is deliberately NOT accepted as proof of TLS;
// certValid must come from a real cached certificate check (CertStatus) or a
// completed CertPair call in this process.
func computeReadiness(mode, backendState, listenErr, tlsErr string, certValid, funnelProbedOK bool) (tlsReady, funnelReady bool) {
	tlsReady = listenErr == "" && tlsErr == "" && backendState == "Running" && certValid
	if mode == "funnel" {
		funnelReady = tlsReady && funnelProbedOK
	} else {
		funnelReady = tlsReady
	}
	return tlsReady, funnelReady
}

// isPublicProbeIP reports whether ip is a globally routable public IP suitable
// for verifying public Tailscale Funnel ingress (rejecting private, loopback,
// link-local, and Tailscale CGNAT 100.64.0.0/10 addresses).
func isPublicProbeIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	return !isBlockedHost(ip.String())
}

// TriggerFunnelProbe requests an immediate public Funnel self-probe.
func (r *TSRunner) TriggerFunnelProbe() {
	if r.probeNowCh == nil {
		return
	}
	select {
	case r.probeNowCh <- struct{}{}:
	default:
	}
}

func (r *TSRunner) isCertWarmOK(domain string) bool {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return domain != "" && r.certWarmOKDomain == domain
}

// setListenError records a terminal listener failure. Unlike the old code,
// pollStatus preserves this instead of overwriting it with "Running" on the
// next tick, which made the UI claim LIVE while the Funnel listener was dead.
func (r *TSRunner) setListenError(err error) {
	r.mu.Lock()
	r.listenErr = err.Error()
	r.status.BackendState = "Error"
	r.status.Error = err.Error()
	r.status.TLSReady = false
	r.status.FunnelReady = false
	r.mu.Unlock()
	log.Printf("tsnet listen error: %v", err)
}

func (r *TSRunner) setTLSError(msg string) {
	r.mu.Lock()
	r.tlsErr = msg
	r.status.TLSError = msg
	if msg != "" {
		r.status.TLSReady = false
		r.status.FunnelReady = false
	}
	r.mu.Unlock()
}

func (r *TSRunner) Start(ctx context.Context, handler http.Handler, oauth *OAuthServer) {
	if r.mode == "local" {
		r.setStatus(func(s *TSStatus) {
			s.BackendState = "LocalOnly"
		})
		return
	}

	if err := os.MkdirAll(r.stateDir, 0o700); err != nil {
		r.setListenError(err)
		log.Printf("tsnet mkdir error: %v", err)
		return
	}

	srv := &tsnet.Server{
		Hostname: r.hostname,
		Dir:      r.stateDir,
		Logf: func(format string, args ...any) {
			log.Printf("tsnet: "+format, args...)
		},
		// Android SELinux denies netlink route lookups, so the default
		// netns-based system dialer fails ("netlinkrib: permission
		// denied"). Supply a plain dialer for host-network connections
		// (control plane etc.); tailnet traffic still goes through the
		// userspace netstack and never touches TUN/VpnService.
		SystemDial: func(ctx context.Context, network, address string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, network, address)
		},
	}
	r.server = srv

	if err := srv.Start(); err != nil {
		r.setListenError(err)
		log.Printf("tsnet start error: %v", err)
		return
	}

	// Poll LocalClient status to publish AuthURL (NeedsLogin), DNSName
	// (Running), real CertStatus, and proactive ACME certificate warm-up.
	go r.pollStatus(ctx, srv, oauth)
	if r.mode == "funnel" {
		go r.probeFunnelLoop(ctx)
	}

	var (
		ln  net.Listener
		err error
	)
	if r.mode == "funnel" {
		log.Printf("tsnet: requesting Funnel listener on :443 (hostname=%s)", r.hostname)
		ln, err = r.listenFunnel(srv)
	} else {
		log.Printf("tsnet: requesting Tailnet TLS listener on :443 (hostname=%s)", r.hostname)
		ln, err = srv.ListenTLS("tcp", ":443")
	}
	if err != nil {
		r.setListenError(err)
		return
	}

	log.Printf("tsnet: serving HTTPS MCP (%s mode)", r.mode)
	if err := http.Serve(ln, handler); err != nil {
		log.Printf("tsnet http serve stopped: %v", err)
		if err != http.ErrServerClosed {
			r.setListenError(fmt.Errorf("serve: %w", err))
		}
	}
}

// listenFunnel creates the Funnel listener with a GetCertificate wrapper that
// surfaces cert provisioning failures (which otherwise only appear to remote
// clients as a TLS internal_error alert during the handshake).
func (r *TSRunner) listenFunnel(srv *tsnet.Server) (net.Listener, error) {
	lc, lcErr := srv.LocalClient()
	if lcErr != nil {
		log.Printf("tsnet funnel LocalClient error: %v; falling back to default TLS config", lcErr)
		return srv.ListenFunnel("tcp", ":443")
	}
	tlsConf := &tls.Config{
		GetCertificate: func(hi *tls.ClientHelloInfo) (*tls.Certificate, error) {
			cert, err := lc.GetCertificate(hi)
			if err != nil {
				r.setTLSError(err.Error())
				log.Printf("tsnet funnel GetCertificate(%s) error: %v", hi.ServerName, err)
				return nil, err
			}
			r.setTLSError("")
			return cert, nil
		},
	}
	return srv.ListenFunnel("tcp", ":443", tsnet.FunnelTLSConfig(tlsConf))
}

func (r *TSRunner) maybeStartWarmCertificate(ctx context.Context, lc *local.Client, domain string) {
	r.mu.Lock()
	if r.warmingDomain == domain || r.certWarming {
		r.mu.Unlock()
		return
	}
	r.warmingDomain = domain
	r.certWarming = true
	r.status.CertWarming = true
	r.mu.Unlock()

	go r.warmCertificate(ctx, lc, domain)
}

// warmCertificate proactively requests the node's ACME TLS certificate once
// the backend is Running. Upstream tsnet's certRefreshLoop only watches
// ServeConfig.Web and TCP.TerminateTLS, not ListenFunnel's AllowFunnel map,
// so fresh Funnel nodes otherwise sit without a certificate until the first
// external HTTPS request times out waiting for cold ACME dns-01 issuance.
func (r *TSRunner) warmCertificate(ctx context.Context, lc *local.Client, domain string) {
	defer func() {
		r.mu.Lock()
		r.certWarming = false
		if r.warmingDomain == domain {
			r.warmingDomain = ""
		}
		r.status.CertWarming = false
		r.mu.Unlock()
	}()

	backoff := []time.Duration{
		5 * time.Second,
		10 * time.Second,
		20 * time.Second,
		40 * time.Second,
		60 * time.Second,
	}
	started := time.Now()
	for attempt := 1; ; attempt++ {
		if ctx.Err() != nil {
			return
		}
		log.Printf("tsnet: warming ACME TLS certificate for %s (attempt %d)…", domain, attempt)
		warmCtx, cancel := context.WithTimeout(ctx, 2*time.Minute)
		_, _, err := lc.CertPair(warmCtx, domain)
		cancel()
		if err == nil {
			log.Printf("tsnet: ACME TLS certificate ready for %s (took %s)", domain, time.Since(started).Round(time.Second))
			r.mu.Lock()
			r.certWarmOKDomain = domain
			r.mu.Unlock()
			r.setTLSError("")
			r.TriggerFunnelProbe()
			return
		}
		log.Printf("tsnet: ACME warm-up attempt %d for %s failed: %v", attempt, domain, err)
		wait := backoff[len(backoff)-1]
		if attempt-1 < len(backoff) {
			wait = backoff[attempt-1]
		}
		if retryAfter, ok := local.RateLimitRetryAfter(err); ok {
			r.setTLSError(err.Error())
			if retryAfter > wait {
				wait = retryAfter
			}
		} else if attempt >= 2 {
			r.setTLSError(err.Error())
		}
		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}
	}
}

func (r *TSRunner) pollStatus(ctx context.Context, srv *tsnet.Server, oauth *OAuthServer) {
	lc, err := srv.LocalClient()
	if err != nil {
		r.setStatus(func(s *TSStatus) { s.Error = err.Error() })
		return
	}
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()

	for {
		st, err := lc.Status(ctx)
		if err == nil && st != nil {
			dns := ""
			if st.Self != nil {
				dns = strings.TrimSuffix(st.Self.DNSName, ".")
			}
			mcpURL := ""
			certValid := false
			if dns != "" && st.BackendState == "Running" {
				mcpURL = "https://" + dns + "/mcp"
				if oauth != nil {
					oauth.SetBaseURL("https://" + dns)
				}
				csCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
				info, csErr := lc.CertStatus(csCtx, dns)
				cancel()
				if csErr == nil && info != nil {
					certValid = info.Valid
				} else if errors.Is(csErr, local.ErrCertStatusUnsupported) {
					certValid = r.isCertWarmOK(dns)
				}
				if !certValid {
					r.maybeStartWarmCertificate(ctx, lc, dns)
				}
			}
			certDomains := srv.CertDomains()
			r.mu.Lock()
			if dns != r.funnelProbedDomain {
				r.funnelProbedDomain = dns
				r.funnelProbedOK = false
				r.funnelProbeAt = 0
				r.funnelProbeErr = ""
			}
			listenErr := r.listenErr
			tlsErr := r.tlsErr
			certWarming := r.certWarming
			funnelProbedOK := r.funnelProbedOK
			funnelProbeAt := r.funnelProbeAt
			funnelProbeErr := r.funnelProbeErr
			if certValid && tlsErr != "" {
				// A valid certificate is now on disk; clear stale warm-up errors.
				r.tlsErr = ""
				tlsErr = ""
			}
			tlsReady, funnelReady := computeReadiness(r.mode, st.BackendState, listenErr, tlsErr, certValid, funnelProbedOK)
			if listenErr != "" {
				r.status.BackendState = "Error"
				r.status.Error = listenErr
			} else {
				r.status.BackendState = st.BackendState
				r.status.Error = ""
			}
			r.status.AuthURL = st.AuthURL
			r.status.DNSName = dns
			r.status.MCPURL = mcpURL
			r.status.CertDomains = certDomains
			r.status.CertValid = certValid
			r.status.CertWarming = certWarming
			r.status.TLSReady = tlsReady
			r.status.FunnelReady = funnelReady
			r.status.FunnelProbeAt = funnelProbeAt
			r.status.FunnelProbeError = funnelProbeErr
			if tlsErr != "" {
				r.status.TLSError = tlsErr
			} else if tlsReady {
				r.status.TLSError = ""
			}
			r.mu.Unlock()
		}

		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (r *TSRunner) probeFunnelLoop(ctx context.Context) {
	lastLoggedErr := ""
	wasOK := false
	for {
		st := r.Status()
		var wait time.Duration
		switch {
		case st.BackendState == "Running" && st.TLSReady && !st.FunnelReady:
			wait = 5 * time.Second
		case st.FunnelReady:
			wait = 60 * time.Second
		default:
			wait = 3 * time.Second
		}

		if st.BackendState == "Running" && st.DNSName != "" && st.TLSReady {
			probeFn := r.probeFunc
			if probeFn == nil {
				probeFn = probePublicFunnel
			}
			pCtx, cancel := context.WithTimeout(ctx, 8*time.Second)
			err := probeFn(pCtx, st.DNSName)
			cancel()

			now := time.Now().Unix()
			r.mu.Lock()
			if r.status.DNSName == st.DNSName {
				r.funnelProbeAt = now
				if err == nil {
					r.funnelProbedOK = true
					r.funnelProbeErr = ""
				} else {
					r.funnelProbedOK = false
					r.funnelProbeErr = err.Error()
				}
				tlsReady, funnelReady := computeReadiness(r.mode, r.status.BackendState, r.listenErr, r.tlsErr, r.status.CertValid, r.funnelProbedOK)
				r.status.TLSReady = tlsReady
				r.status.FunnelReady = funnelReady
				r.status.FunnelProbeAt = r.funnelProbeAt
				r.status.FunnelProbeError = r.funnelProbeErr
			}
			r.mu.Unlock()

			if err == nil {
				if !wasOK {
					log.Printf("tsnet: public Funnel verified for %s", st.DNSName)
				}
				wasOK = true
				lastLoggedErr = ""
			} else {
				msg := err.Error()
				if wasOK || msg != lastLoggedErr {
					log.Printf("tsnet: public Funnel probe failed for %s: %s", st.DNSName, msg)
					lastLoggedErr = msg
				}
				wasOK = false
			}
			wait = 5 * time.Second
			if err == nil {
				wait = 60 * time.Second
			}
		}

		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-r.probeNowCh:
			timer.Stop()
		case <-timer.C:
		}
	}
}

// probePublicFunnel resolves dns using public DNS (1.1.1.1 / 8.8.8.8), rejects
// any non-public / CGNAT address (so local MagicDNS or split-DNS cannot cause
// a false positive), and performs an end-to-end HTTPS GET to
// /.well-known/oauth-protected-resource.
func probePublicFunnel(ctx context.Context, dns string) error {
	resolver := &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
			d := net.Dialer{Timeout: 3 * time.Second}
			var lastErr error
			for _, proto := range []string{"udp", "tcp"} {
				for _, server := range []string{"1.1.1.1:53", "8.8.8.8:53"} {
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

	ips, err := resolver.LookupIPAddr(ctx, dns)
	if err != nil {
		return fmt.Errorf("public DNS lookup failed: %w", err)
	}
	var publicIP net.IP
	var firstIP net.IP
	for _, entry := range ips {
		if firstIP == nil {
			firstIP = entry.IP
		}
		if isPublicProbeIP(entry.IP) {
			publicIP = entry.IP
			break
		}
	}
	if publicIP == nil {
		if firstIP != nil {
			return fmt.Errorf("Funnel DNS resolved to non-public IP (%s); disable conflicting VPN/MagicDNS", firstIP.String())
		}
		return errors.New("Funnel DNS returned no IP addresses")
	}

	tr := &http.Transport{
		DisableKeepAlives:   true,
		TLSHandshakeTimeout: 6 * time.Second,
		TLSClientConfig: &tls.Config{
			ServerName: dns,
			MinVersion: tls.VersionTLS12,
		},
		DialContext: func(dCtx context.Context, network, _ string) (net.Conn, error) {
			var d net.Dialer
			d.Timeout = 5 * time.Second
			return d.DialContext(dCtx, network, net.JoinHostPort(publicIP.String(), "443"))
		},
	}
	defer tr.CloseIdleConnections()

	client := &http.Client{Transport: tr, Timeout: 8 * time.Second}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "https://"+dns+"/.well-known/oauth-protected-resource", nil)
	if err != nil {
		return err
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	body, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("unexpected HTTP %d from public Funnel", resp.StatusCode)
	}
	if !strings.Contains(string(body), "/mcp") {
		return errors.New("public Funnel returned unexpected metadata body")
	}
	return nil
}
