package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func loadContract(t *testing.T) ([]byte, []byte) {
	t.Helper()
	initRaw, err := os.ReadFile(filepath.Join("..", "contract", "mcp-initialize.json"))
	if err != nil {
		t.Fatalf("read mcp-initialize.json: %v", err)
	}
	toolsRaw, err := os.ReadFile(filepath.Join("..", "contract", "mcp-tools.json"))
	if err != nil {
		t.Fatalf("read mcp-tools.json: %v", err)
	}
	return initRaw, toolsRaw
}

func TestContractInitializeAndToolsList(t *testing.T) {
	initRaw, toolsRaw := loadContract(t)
	srv := NewMCPServer(DefaultTrafficPolicy(), "", "", initRaw, toolsRaw)

	for _, method := range []string{"initialize", "tools/list"} {
		body := `{"jsonrpc":"2.0","id":1,"method":"` + method + `"}`
		req := httptest.NewRequest(http.MethodPost, "/mcp", bytes.NewBufferString(body))
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)

		if rec.Code != http.StatusOK {
			t.Fatalf("%s status = %d, want 200", method, rec.Code)
		}
		var resp map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
			t.Fatalf("%s invalid JSON: %v", method, err)
		}
		if resp["result"] == nil {
			t.Fatalf("%s missing result: %s", method, rec.Body.String())
		}
	}
}

func TestMCPNavigateBlocksPrivateIPBeforeRPC(t *testing.T) {
	initRaw, toolsRaw := loadContract(t)
	called := false
	rpc := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.WriteHeader(http.StatusOK)
	}))
	defer rpc.Close()

	srv := NewMCPServer(DefaultTrafficPolicy(), rpc.URL, "secret", initRaw, toolsRaw)
	body := `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"browser_navigate","arguments":{"url":"http://127.0.0.1:18787/secret"}}}`
	req := httptest.NewRequest(http.MethodPost, "/mcp", bytes.NewBufferString(body))
	rec := httptest.NewRecorder()
	srv.ServeHTTP(rec, req)

	if called {
		t.Fatal("expected traffic sandbox to block loopback URL before calling Android RPC")
	}
	if !bytes.Contains(rec.Body.Bytes(), []byte("traffic.blocked_private_ip")) {
		t.Fatalf("expected traffic.blocked_private_ip in response, got %s", rec.Body.String())
	}
}

func TestMCPNavigateForwardsAllowedURLWithSecret(t *testing.T) {
	initRaw, toolsRaw := loadContract(t)
	var gotSecret string
	rpc := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotSecret = r.Header.Get(rpcSecretHeader)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"outcome":"sent","url":"https://example.com"}`))
	}))
	defer rpc.Close()

	srv := NewMCPServer(DefaultTrafficPolicy(), rpc.URL, "launch-secret", initRaw, toolsRaw)
	body := `{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"browser_navigate","arguments":{"url":"https://example.com"}}}`
	req := httptest.NewRequest(http.MethodPost, "/mcp", bytes.NewBufferString(body))
	rec := httptest.NewRecorder()
	srv.ServeHTTP(rec, req)

	if gotSecret != "launch-secret" {
		t.Fatalf("expected RPC secret header %q, got %q", "launch-secret", gotSecret)
	}
	if !bytes.Contains(rec.Body.Bytes(), []byte(`\"outcome\": \"sent\"`)) && !bytes.Contains(rec.Body.Bytes(), []byte("sent")) {
		t.Fatalf("expected sent outcome in response, got %s", rec.Body.String())
	}
}
