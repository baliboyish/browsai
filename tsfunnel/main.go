package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
)

func main() {
	setupAndroidNetworkEnv()
	listenAddr := envOr("BROWSAI_LISTEN_ADDR", "127.0.0.1:8797")
	controlAddr := envOr("BROWSAI_CONTROL_ADDR", "127.0.0.1:19788")
	rpcAddr := os.Getenv("BROWSAI_RPC_ADDR")
	rpcSecret := os.Getenv("BROWSAI_SECRET")
	contractDir := envOr("BROWSAI_CONTRACT_DIR", "../contract")
	mode := envOr("BROWSAI_MODE", "funnel") // funnel | tailnet | local
	hostname := envOr("BROWSAI_HOSTNAME", "browsai")
	stateDir := envOr("BROWSAI_STATE_DIR", "./tsnet-state")
	publicURL := strings.TrimSpace(os.Getenv("BROWSAI_PUBLIC_URL"))
	allowUnauth := os.Getenv("BROWSAI_ALLOW_UNAUTH") == "1"

	initRaw, err := os.ReadFile(filepath.Join(contractDir, "mcp-initialize.json"))
	if err != nil {
		log.Fatalf("load mcp-initialize.json: %v", err)
	}
	toolsRaw, err := os.ReadFile(filepath.Join(contractDir, "mcp-tools.json"))
	if err != nil {
		log.Fatalf("load mcp-tools.json: %v", err)
	}

	policy := DefaultTrafficPolicy()
	if block := strings.TrimSpace(os.Getenv("BROWSAI_BLOCKLIST")); block != "" {
		policy.Blocklist = splitCSV(block)
	}
	if allow := strings.TrimSpace(os.Getenv("BROWSAI_ALLOWLIST")); allow != "" {
		policy.Mode = PolicyAllowlistOnly
		policy.Allowlist = splitCSV(allow)
	}

	oauth := NewOAuthServer(publicURL)
	oauth.SetStorePath(filepath.Join(stateDir, "oauth-clients.json"))
	srv := NewMCPServer(policy, rpcAddr, rpcSecret, initRaw, toolsRaw)
	if !allowUnauth {
		srv.OAuth = oauth
	}

	mux := http.NewServeMux()
	oauth.RegisterRoutes(mux)
	mux.Handle("/mcp", srv)

	ts := NewTSRunner(mode, hostname, stateDir)
	ctl := &ControlServer{
		Secret: rpcSecret,
		Mode:   mode,
		OAuth:  oauth,
		MCP:    srv,
		TS:     ts,
	}

	go func() {
		log.Printf("BrowsAI control plane listening on http://%s", controlAddr)
		if err := http.ListenAndServe(controlAddr, ctl.Handler()); err != nil {
			log.Printf("control plane stopped: %v", err)
		}
	}()

	if mode == "funnel" || mode == "tailnet" {
		go ts.Start(context.Background(), mux, oauth)
	}

	log.Printf("BrowsAI MCP server (%s) mode=%s oauth=%v listening on http://%s/mcp",
		serverVersion, mode, !allowUnauth, listenAddr)
	log.Fatal(http.ListenAndServe(listenAddr, mux))
}

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func splitCSV(s string) []string {
	parts := strings.Split(s, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if trimmed := strings.TrimSpace(p); trimmed != "" {
			out = append(out, trimmed)
		}
	}
	return out
}
