package main

import (
	"context"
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
	Mode         string `json:"mode"`
	BackendState string `json:"backend_state"`
	AuthURL      string `json:"auth_url,omitempty"`
	DNSName      string `json:"dns_name,omitempty"`
	MCPURL       string `json:"mcp_url,omitempty"`
	Error        string `json:"error,omitempty"`
}

// TSRunner manages an embedded tailscale.com/tsnet node supporting both
// Public Funnel (HTTPS :443 public) and Tailnet Only (HTTPS :443 private).
type TSRunner struct {
	mu       sync.RWMutex
	status   TSStatus
	mode     string
	hostname string
	stateDir string
	server   *tsnet.Server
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

func (r *TSRunner) Start(ctx context.Context, handler http.Handler, oauth *OAuthServer) {
	if r.mode == "local" {
		r.setStatus(func(s *TSStatus) {
			s.BackendState = "LocalOnly"
		})
		return
	}

	if err := os.MkdirAll(r.stateDir, 0o700); err != nil {
		r.setStatus(func(s *TSStatus) {
			s.BackendState = "Error"
			s.Error = err.Error()
		})
		log.Printf("tsnet mkdir error: %v", err)
		return
	}

	srv := &tsnet.Server{
		Hostname: r.hostname,
		Dir:      r.stateDir,
		Logf: func(format string, args ...any) {
			log.Printf("tsnet: "+format, args...)
		},
	}
	r.server = srv

	if err := srv.Start(); err != nil {
		r.setStatus(func(s *TSStatus) {
			s.BackendState = "Error"
			s.Error = err.Error()
		})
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
		ln, err = srv.ListenFunnel("tcp", ":443")
	} else {
		log.Printf("tsnet: requesting Tailnet TLS listener on :443 (hostname=%s)", r.hostname)
		ln, err = srv.ListenTLS("tcp", ":443")
	}
	if err != nil {
		r.setStatus(func(s *TSStatus) {
			s.BackendState = "Error"
			s.Error = err.Error()
		})
		log.Printf("tsnet listen (%s) error: %v", r.mode, err)
		return
	}

	log.Printf("tsnet: serving HTTPS MCP (%s mode)", r.mode)
	if err := http.Serve(ln, handler); err != nil {
		log.Printf("tsnet http serve stopped: %v", err)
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
			if dns != "" && st.BackendState == "Running" {
				mcpURL = "https://" + dns + "/mcp"
				if oauth != nil {
					oauth.SetBaseURL("https://" + dns)
				}
			}
			r.setStatus(func(s *TSStatus) {
				s.BackendState = st.BackendState
				s.AuthURL = st.AuthURL
				s.DNSName = dns
				s.MCPURL = mcpURL
				s.Error = ""
			})
		}

		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
