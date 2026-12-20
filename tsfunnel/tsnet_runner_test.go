package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestComputeReadinessPreventsFalseLive(t *testing.T) {
	// Regression: Running + CertDomains without a valid cached cert must never
	// claim TLSReady or FunnelReady.
	tlsReady, funnelReady := computeReadiness("funnel", "Running", "", "", false, false)
	if tlsReady || funnelReady {
		t.Fatalf("expected both false when certValid=false, got tls=%v funnel=%v", tlsReady, funnelReady)
	}

	// Valid cert without public probe in funnel mode => TLS ready, Funnel NOT ready.
	tlsReady, funnelReady = computeReadiness("funnel", "Running", "", "", true, false)
	if !tlsReady || funnelReady {
		t.Fatalf("expected tls=true funnel=false before probe, got tls=%v funnel=%v", tlsReady, funnelReady)
	}

	// Valid cert + probe OK in funnel mode => both ready.
	tlsReady, funnelReady = computeReadiness("funnel", "Running", "", "", true, true)
	if !tlsReady || !funnelReady {
		t.Fatalf("expected both true after probe, got tls=%v funnel=%v", tlsReady, funnelReady)
	}

	// Tailnet mode only needs a valid cert (no public Funnel probe).
	tlsReady, funnelReady = computeReadiness("tailnet", "Running", "", "", true, false)
	if !tlsReady || !funnelReady {
		t.Fatalf("expected both true in tailnet mode when certValid=true, got tls=%v funnel=%v", tlsReady, funnelReady)
	}

	// Listener error or TLS error forces both false even if previously probed OK.
	tlsReady, funnelReady = computeReadiness("funnel", "Running", "bind failed", "", true, true)
	if tlsReady || funnelReady {
		t.Fatalf("listenErr must force false, got tls=%v funnel=%v", tlsReady, funnelReady)
	}
	tlsReady, funnelReady = computeReadiness("funnel", "Running", "", "acme failed", true, true)
	if tlsReady || funnelReady {
		t.Fatalf("tlsErr must force false, got tls=%v funnel=%v", tlsReady, funnelReady)
	}
}

func TestIsPublicProbeIP(t *testing.T) {
	cases := []struct {
		ip   string
		want bool
	}{
		{"100.64.0.1", false},
		{"100.100.100.200", false},
		{"127.0.0.1", false},
		{"192.168.1.12", false},
		{"10.0.0.5", false},
		{"169.254.169.254", false},
		{"fd00::1", false},
		{"::1", false},
		{"103.84.155.153", true},
		{"2403:2500:400:20::25a", true},
	}
	for _, tc := range cases {
		got := isPublicProbeIP(net.ParseIP(tc.ip))
		if got != tc.want {
			t.Errorf("isPublicProbeIP(%s) = %v, want %v", tc.ip, got, tc.want)
		}
	}
	if isPublicProbeIP(nil) {
		t.Error("isPublicProbeIP(nil) = true, want false")
	}
}

func TestControlRecheckFunnelAndStatusFields(t *testing.T) {
	ts := NewTSRunner("funnel", "browsai", t.TempDir())
	ts.setStatus(func(s *TSStatus) {
		s.BackendState = "Running"
		s.DNSName = "browsai-2.tailf95756.ts.net"
		s.CertValid = true
		s.CertWarming = false
		s.TLSReady = true
		s.FunnelReady = false
		s.FunnelProbeError = "timeout"
	})

	initRaw, toolsRaw := loadContract(t)
	ctl := (&ControlServer{
		Secret: "s3cr3t",
		Mode:   "funnel",
		OAuth:  NewOAuthServer(""),
		MCP:    NewMCPServer(DefaultTrafficPolicy(), "", "", initRaw, toolsRaw),
		TS:     ts,
	}).Handler()

	// Unauthorized recheck must return 403.
	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, "/control/recheck-funnel", nil)
	ctl.ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 without secret, got %d", rec.Code)
	}

	// Authorized recheck returns 200 and signals probeNowCh.
	rec = httptest.NewRecorder()
	req = httptest.NewRequest(http.MethodPost, "/control/recheck-funnel", nil)
	req.Header.Set(rpcSecretHeader, "s3cr3t")
	ctl.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 with secret, got %d", rec.Code)
	}
	select {
	case <-ts.probeNowCh:
	default:
		t.Fatal("expected TriggerFunnelProbe to signal probeNowCh")
	}

	// /control/status exposes cert/funnel readiness fields.
	rec = httptest.NewRecorder()
	req = httptest.NewRequest(http.MethodGet, "/control/status", nil)
	req.Header.Set(rpcSecretHeader, "s3cr3t")
	ctl.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 on status, got %d", rec.Code)
	}
	var payload map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &payload); err != nil {
		t.Fatalf("decode status: %v", err)
	}
	for _, key := range []string{"cert_valid", "cert_warming", "funnel_ready", "funnel_probe_at", "funnel_probe_error"} {
		if _, ok := payload[key]; !ok {
			t.Errorf("missing %q in /control/status response: %v", key, payload)
		}
	}
	if payload["funnel_ready"] != false || payload["cert_valid"] != true {
		t.Fatalf("unexpected readiness flags: %v", payload)
	}
}

func TestProbeFunnelLoopTransitionsAndDegrades(t *testing.T) {
	ts := NewTSRunner("funnel", "browsai", t.TempDir())
	ts.setStatus(func(s *TSStatus) {
		s.BackendState = "Running"
		s.DNSName = "browsai-2.tailf95756.ts.net"
		s.CertValid = true
		s.TLSReady = true
	})

	probeErrCh := make(chan error, 4)
	doneCh := make(chan struct{}, 4)
	ts.probeFunc = func(_ context.Context, _ string) error {
		err := <-probeErrCh
		doneCh <- struct{}{}
		return err
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	// 1. Initial probe succeeds -> FunnelReady becomes true.
	probeErrCh <- nil
	go ts.probeFunnelLoop(ctx)
	select {
	case <-doneCh:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for first funnel probe")
	}
	// Give loop a moment to write state.
	time.Sleep(25 * time.Millisecond)
	if !ts.Status().FunnelReady {
		t.Fatalf("expected FunnelReady=true after OK probe, got %+v", ts.Status())
	}

	// 2. Subsequent probe fails (e.g. VPN enabled) -> FunnelReady degrades.
	probeErrCh <- errors.New("connection closed")
	ts.TriggerFunnelProbe()
	select {
	case <-doneCh:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for second funnel probe")
	}
	time.Sleep(25 * time.Millisecond)
	st := ts.Status()
	if st.FunnelReady || st.FunnelProbeError != "connection closed" {
		t.Fatalf("expected FunnelReady=false and error='connection closed', got %+v", st)
	}
}
