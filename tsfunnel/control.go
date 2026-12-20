package main

import (
	"crypto/subtle"
	"encoding/json"
	"net/http"
)

// ControlServer exposes the sealed local control plane (127.0.0.1:19788) used
// by the Android app UI (Home | Settings) to inspect state, pause/resume,
// rotate the pairing code, revoke all clients, and update traffic policy.
type ControlServer struct {
	Secret string
	Mode   string
	OAuth  *OAuthServer
	MCP    *MCPServer
	TS     *TSRunner
}

func (c *ControlServer) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/control/status", c.withSecret(c.handleStatus))
	mux.HandleFunc("/control/pause", c.withSecret(c.handlePause))
	mux.HandleFunc("/control/revoke-all", c.withSecret(c.handleRevokeAll))
	mux.HandleFunc("/control/rotate-code", c.withSecret(c.handleRotateCode))
	mux.HandleFunc("/control/policy", c.withSecret(c.handlePolicy))
	mux.HandleFunc("/control/recheck-funnel", c.withSecret(c.handleRecheckFunnel))
	return mux
}

func (c *ControlServer) withSecret(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if c.Secret != "" {
			got := r.Header.Get(rpcSecretHeader)
			if subtle.ConstantTimeCompare([]byte(got), []byte(c.Secret)) != 1 {
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
		}
		next(w, r)
	}
}

func (c *ControlServer) handleStatus(w http.ResponseWriter, r *http.Request) {
	pgLocked, pgRetryAfter, pgFailCount := c.OAuth.PairingGuardStatus()
	resp := map[string]any{
		"mode":         c.Mode,
		"paused":       c.MCP.IsPaused(),
		"pairing_code": c.OAuth.PairingCode(),
		"clients":      c.OAuth.ActiveClients(),
		"policy_mode":  c.MCP.GetPolicy().Mode,
		"blocklist":    c.MCP.GetPolicy().Blocklist,
		"allowlist":    c.MCP.GetPolicy().Allowlist,
		"pairing_guard": map[string]any{
			"locked":      pgLocked,
			"retry_after": pgRetryAfter,
			"fail_count":  pgFailCount,
		},
	}
	if c.TS != nil {
		st := c.TS.Status()
		resp["backend_state"] = st.BackendState
		resp["auth_url"] = st.AuthURL
		resp["dns_name"] = st.DNSName
		resp["mcp_url"] = st.MCPURL
		resp["ts_error"] = st.Error
		resp["tls_ready"] = st.TLSReady
		resp["cert_valid"] = st.CertValid
		resp["cert_warming"] = st.CertWarming
		resp["cert_domains"] = st.CertDomains
		resp["funnel_tls_error"] = st.TLSError
		resp["funnel_ready"] = st.FunnelReady
		resp["funnel_probe_at"] = st.FunnelProbeAt
		resp["funnel_probe_error"] = st.FunnelProbeError
	}
	writeJSON(w, http.StatusOK, resp)
}

func (c *ControlServer) handleRecheckFunnel(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	if c.TS != nil {
		c.TS.TriggerFunnelProbe()
	}
	writeJSON(w, http.StatusOK, map[string]any{"triggered": true})
}

func (c *ControlServer) handlePause(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req struct {
		Paused bool `json:"paused"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_json"})
		return
	}
	c.MCP.SetPaused(req.Paused)
	writeJSON(w, http.StatusOK, map[string]any{"paused": req.Paused})
}

func (c *ControlServer) handleRevokeAll(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	revoked := c.OAuth.RevokeAll()
	newCode := c.OAuth.RotatePairingCode()
	writeJSON(w, http.StatusOK, map[string]any{"revoked": revoked, "pairing_code": newCode})
}

func (c *ControlServer) handleRotateCode(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"pairing_code": c.OAuth.RotatePairingCode()})
}

func (c *ControlServer) handlePolicy(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req struct {
		Mode      PolicyMode `json:"mode"`
		Blocklist []string   `json:"blocklist"`
		Allowlist []string   `json:"allowlist"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_json"})
		return
	}
	if req.Mode != PolicyOpenWithGuard && req.Mode != PolicyAllowlistOnly {
		req.Mode = PolicyOpenWithGuard
	}
	p := TrafficPolicy{
		Mode:            req.Mode,
		Blocklist:       req.Blocklist,
		Allowlist:       req.Allowlist,
		BlockPrivateIPs: true,
	}
	c.MCP.SetPolicy(p)
	writeJSON(w, http.StatusOK, map[string]any{"policy_mode": p.Mode, "blocklist": p.Blocklist, "allowlist": p.Allowlist})
}
