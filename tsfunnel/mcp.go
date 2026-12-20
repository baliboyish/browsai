package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	protocolVersion = "2025-03-26"
	rpcSecretHeader = "X-BrowsAI-Secret"
)

// serverVersion is injected at build time via -ldflags (e.g.
// -X github.com/baliboyish/browsai/tsfunnel.serverVersion=0.3.7).
var serverVersion = "0.1.0"

type jsonRPCRequest struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params,omitempty"`
}

type jsonRPCResponse struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  any             `json:"result,omitempty"`
	Error   *jsonRPCError   `json:"error,omitempty"`
}

type jsonRPCError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type toolCallParams struct {
	Name      string         `json:"name"`
	Arguments map[string]any `json:"arguments"`
}

// MCPServer serves Streamable HTTP MCP requests and forwards allowed tool calls
// to the Android app over the sealed loopback RPC endpoint.
type MCPServer struct {
	mu         sync.RWMutex
	Policy     TrafficPolicy
	paused     bool
	OAuth      *OAuthServer
	RPCAddr    string
	RPCSecret  string
	HTTPClient *http.Client
	InitJSON   json.RawMessage
	ToolsJSON  json.RawMessage
}

// NewMCPServer constructs a server backed by the contract JSON payloads.
func NewMCPServer(policy TrafficPolicy, rpcAddr, rpcSecret string, initRaw, toolsRaw []byte) *MCPServer {
	return &MCPServer{
		Policy:    policy,
		RPCAddr:   strings.TrimRight(rpcAddr, "/"),
		RPCSecret: rpcSecret,
		HTTPClient: &http.Client{
			Timeout: 45 * time.Second, // browser_wait bisa berjalan hingga 30s
		},
		InitJSON:  json.RawMessage(initRaw),
		ToolsJSON: json.RawMessage(toolsRaw),
	}
}

func (s *MCPServer) GetPolicy() TrafficPolicy {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.Policy
}

func (s *MCPServer) SetPolicy(p TrafficPolicy) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.Policy = p
}

func (s *MCPServer) IsPaused() bool {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.paused
}

func (s *MCPServer) SetPaused(paused bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.paused = paused
}

func (s *MCPServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/mcp" {
		http.NotFound(w, r)
		return
	}
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var tokenScope string
	if s.OAuth != nil {
		tok, ok := s.OAuth.ValidateBearer(r.Header.Get("Authorization"))
		if !ok {
			metaURL := s.OAuth.baseURLFor(r) + "/.well-known/oauth-protected-resource"
			w.Header().Set("WWW-Authenticate", `Bearer resource_metadata="`+metaURL+`"`)
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		tokenScope = tok.Scope
	}

	var req jsonRPCRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
		writeRPC(w, jsonRPCResponse{
			JSONRPC: "2.0",
			ID:      json.RawMessage("null"),
			Error:   &jsonRPCError{Code: -32700, Message: "invalid JSON"},
		})
		return
	}

	// JSON-RPC notification (tanpa id) tidak mendapat respons JSON-RPC;
	// acknowledge dengan HTTP 202 Accepted tanpa body (MCP Streamable HTTP).
	if len(req.ID) == 0 && strings.HasPrefix(req.Method, "notifications/") {
		w.WriteHeader(http.StatusAccepted)
		return
	}

	switch req.Method {
	case "initialize":
		var doc struct {
			Result json.RawMessage `json:"result"`
		}
		_ = json.Unmarshal(s.InitJSON, &doc)
		var result map[string]any
		_ = json.Unmarshal(doc.Result, &result)
		if info, ok := result["serverInfo"].(map[string]any); ok {
			info["version"] = serverVersion // di-override -ldflags saat build
		}
		out, _ := json.Marshal(result)
		writeRPC(w, jsonRPCResponse{
			JSONRPC: "2.0",
			ID:      req.ID,
			Result:  json.RawMessage(out),
		})

	case "ping":
		writeRPC(w, jsonRPCResponse{JSONRPC: "2.0", ID: req.ID, Result: map[string]any{}})

	case "tools/list":
		var doc struct {
			Result any `json:"result"`
		}
		_ = json.Unmarshal(s.ToolsJSON, &doc)
		writeRPC(w, jsonRPCResponse{JSONRPC: "2.0", ID: req.ID, Result: doc.Result})

	case "tools/call":
		s.handleToolCall(w, r, req, tokenScope)

	default:
		writeRPC(w, jsonRPCResponse{
			JSONRPC: "2.0",
			ID:      req.ID,
			Error:   &jsonRPCError{Code: -32601, Message: "method not found: " + req.Method},
		})
	}
}

func (s *MCPServer) handleToolCall(w http.ResponseWriter, r *http.Request, req jsonRPCRequest, tokenScope string) {
	var params toolCallParams
	if err := json.Unmarshal(req.Params, &params); err != nil || params.Name == "" {
		writeRPC(w, jsonRPCResponse{
			JSONRPC: "2.0",
			ID:      req.ID,
			Error:   &jsonRPCError{Code: -32602, Message: "invalid tools/call params"},
		})
		return
	}

	// OAuth scope enforcement: read-only tools need browser:read;
	// everything else needs browser:control. Hanya diterapkan ketika OAuth
	// aktif (s.OAuth != nil); mode tanpa OAuth melewati semua alat.
	if s.OAuth != nil {
		if required := requiredScopeForTool(params.Name, params.Arguments); required != "" && !scopeContains(tokenScope, required) {
			writeRPC(w, jsonRPCResponse{
				JSONRPC: "2.0",
				ID:      req.ID,
				Error:   &jsonRPCError{Code: -32603, Message: "insufficient_scope: " + required},
			})
			return
		}
	}

	if s.IsPaused() && params.Name != "browser_status" {
		writeToolResult(w, req.ID, map[string]any{
			"outcome":    "not_sent",
			"error_code": "bridge_paused",
			"hint":       "BrowsAI is paused on the phone. Tap Resume in the Home tab.",
		}, true)
		return
	}

	// Enforce the traffic sandbox before any URL reaches Android WebView.
	if params.Name == "browser_navigate" || params.Name == "browser_tabs" {
		if rawURL, ok := params.Arguments["url"].(string); ok && strings.TrimSpace(rawURL) != "" {
			decision := s.GetPolicy().CheckURL(rawURL)
			if !decision.Allowed {
				writeToolResult(w, req.ID, map[string]any{
					"outcome":    "not_sent",
					"error_code": decision.Code,
					"hint":       decision.Reason,
				}, true)
				return
			}
		}
	}

	if s.RPCAddr == "" {
		writeToolResult(w, req.ID, map[string]any{
			"outcome":    "not_sent",
			"error_code": "bridge_disconnected",
			"hint":       "Android WebView bridge is not attached (BROWSAI_RPC_ADDR is empty).",
		}, true)
		return
	}

	payload, _ := json.Marshal(params)
	httpReq, err := http.NewRequestWithContext(r.Context(), http.MethodPost, s.RPCAddr+"/rpc", bytes.NewReader(payload))
	if err != nil {
		writeToolResult(w, req.ID, map[string]any{
			"outcome":    "not_sent",
			"error_code": "rpc_request_error",
			"hint":       err.Error(),
		}, true)
		return
	}
	httpReq.Header.Set("Content-Type", "application/json")
	if s.RPCSecret != "" {
		httpReq.Header.Set(rpcSecretHeader, s.RPCSecret)
	}

	resp, err := s.HTTPClient.Do(httpReq)
	if err != nil {
		writeToolResult(w, req.ID, map[string]any{
			"outcome":    "unknown",
			"error_code": "rpc_unreachable",
			"hint":       "check browser_status before retrying",
		}, true)
		return
	}
	defer resp.Body.Close()

	body, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	var parsed any
	if err := json.Unmarshal(body, &parsed); err != nil {
		parsed = map[string]any{"raw": string(body)}
	}

	// browser_screenshot: kembalikan MCP image content (type/mimeType/data)
	// alih-alih base64 di dalam teks JSON.
	if params.Name == "browser_screenshot" {
		if sm, ok := parsed.(map[string]any); ok {
			if outcome, _ := sm["outcome"].(string); outcome == "sent" {
				writeRPC(w, jsonRPCResponse{
					JSONRPC: "2.0",
					ID:      req.ID,
					Result: map[string]any{
						"content": []map[string]any{
							{
								"type":     "image",
								"mimeType": sm["mime_type"],
								"data":     sm["data_base64"],
							},
						},
						"isError": false,
					},
				})
				return
			}
		}
	}
	writeToolResult(w, req.ID, parsed, resp.StatusCode >= 400)
}

func writeToolResult(w http.ResponseWriter, id json.RawMessage, payload any, isError bool) {
	b, _ := json.MarshalIndent(payload, "", "  ")
	writeRPC(w, jsonRPCResponse{
		JSONRPC: "2.0",
		ID:      id,
		Result: map[string]any{
			"content": []map[string]any{
				{"type": "text", "text": string(b)},
			},
			"isError": isError,
		},
	})
}

func writeRPC(w http.ResponseWriter, resp jsonRPCResponse) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(resp)
}

// requiredScopeForTool returns the OAuth scope required to invoke a tool:
// read-only tools need browser:read, everything else needs browser:control.
func requiredScopeForTool(name string, args map[string]any) string {
	readOnly := map[string]bool{
		"browser_status":      true,
		"browser_snapshot":    true,
		"browser_screenshot":  true,
		"browser_network_log": true,
		"browser_console_log": true,
		"browser_wait":        true,
	}
	if readOnly[name] {
		return "browser:read"
	}
	if name == "browser_tabs" {
		if action, _ := args["action"].(string); action == "" || action == "list" {
			return "browser:read"
		}
		return "browser:control"
	}
	return "browser:control"
}

// scopeContains reports whether the space-separated scope string includes required.
func scopeContains(scope, required string) bool {
	for _, s := range strings.Fields(scope) {
		if s == required {
			return true
		}
	}
	return false
}
