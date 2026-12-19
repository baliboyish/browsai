package main

import (
	"context"
	"crypto/tls"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

// TSStatus captures the live state of the embedded Tailscale node for the
// Android app's Home screen (via /control/status).
type TSStatus struct {
	Mode         string   `json:"mode"`
	BackendState string   `json:"backend_state"`
	AuthURL      string   `json:"auth_url,omitempty"`
	DNSName      string   `json:"dns_name,omitempty"`
	MCPURL       string   `json:"mcp_url,omitempty"`
	Error        string   `json:"error,omitempty"`
	TLSReady     bool     `json:"tls_ready"`
	CertDomains  []string `json:"cert_domains,omitempty"`
	TLSError     string   `json:"funnel_tls_error,omitempty"`
}

// TSRunner manages an embedded tailscale.com/tsnet node supporting both
// Public Funnel (HTTPS :443 public) and Tailnet Only (HTTPS :443 private).
type TSRunner struct {
	mu        sync.RWMutex
	status    TSStatus
	mode      string
	hostname  string
	stateDir  string
	server    *tsnet.Server
	listenErr string // terminal listener error; pollStatus must never clear it
	tlsErr    string // last GetCertificate error reported by the Funnel TLS wrapper
}

func NewTSRunner(mode, hostname, stateDir string) *TSRunner {
	if hostname == "" {
		hostname = "browsai"
	}
	if stateDir == "" {
		stateDir = filepath.Join(".", "tsnet-state")
	}
	return &TSRunner{
		mode:     mode,
		hostname: hostname,
		stateDir: stateDir,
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

// setListenError records a terminal listener failure. Unlike the old code,
// pollStatus preserves this instead of overwriting it with "Running" on the
// next tick, which made the UI claim LIVE while the Funnel listener was dead.
func (r *TSRunner) setListenError(err error) {
	r.mu.Lock()
	r.listenErr = err.Error()
	r.mu.Unlock()
	r.setStatus(func(s *TSStatus) {
		s.BackendState = "Error"
		s.Error = err.Error()
		s.TLSReady = false
	})
	log.Printf("tsnet listen error: %v", err)
}

func (r *TSRunner) setTLSError(msg string) {
	r.mu.Lock()
	r.tlsErr = msg
	r.mu.Unlock()
	r.setStatus(func(s *TSStatus) {
		s.TLSError = msg
		if msg != "" {
			s.TLSReady = false
		}
	})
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

	// Poll LocalClient status to publish AuthURL (NeedsLogin) and DNSName (Running).
	go r.pollStatus(ctx, srv, oauth)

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
			if dns != "" && st.BackendState == "Running" {
				mcpURL = "https://" + dns + "/mcp"
				if oauth != nil {
					oauth.SetBaseURL("https://" + dns)
				}
			}
			certDomains := srv.CertDomains()
			r.mu.RLock()
			listenErr := r.listenErr
			tlsErr := r.tlsErr
			r.mu.RUnlock()
			// TLS is only "ready" when the backend is running, a cert
			// domain was actually issued, no listener failed, and the
			// last cert fetch did not error. BackendState==Running
			// alone caused false LIVE banners while public TLS
			// handshakes were failing with internal_error.
			ready := listenErr == "" && tlsErr == "" && st.BackendState == "Running" && len(certDomains) > 0
			r.setStatus(func(s *TSStatus) {
				if listenErr != "" {
					s.BackendState = "Error"
					s.Error = listenErr
				} else {
					s.BackendState = st.BackendState
					s.Error = ""
				}
				s.AuthURL = st.AuthURL
				s.DNSName = dns
				s.MCPURL = mcpURL
				s.CertDomains = certDomains
				s.TLSReady = ready
				if tlsErr != "" {
					s.TLSError = tlsErr
				} else if ready {
					s.TLSError = ""
				}
			})
		}

		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
