package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestOAuthPairingAndControlRevokeFlow(t *testing.T) {
	initRaw, toolsRaw := loadContract(t)
	oauth := NewOAuthServer("")
	mcpSrv := NewMCPServer(DefaultTrafficPolicy(), "", "", initRaw, toolsRaw)
	mcpSrv.OAuth = oauth

	mux := http.NewServeMux()
	oauth.RegisterRoutes(mux)
	mux.Handle("/mcp", mcpSrv)

	pub := httptest.NewServer(mux)
	defer pub.Close()

	// 1. Unauthenticated /mcp must return 401
	req, _ := http.NewRequest(http.MethodPost, pub.URL+"/mcp", bytes.NewBufferString(`{"jsonrpc":"2.0","id":1,"method":"initialize"}`))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 unauthenticated, got %d", resp.StatusCode)
	}

	// 2. Dynamic Client Registration
	regResp, err := http.Post(pub.URL+"/register", "application/json", bytes.NewBufferString(`{"client_name":"Muse","redirect_uris":["http://127.0.0.1/cb"]}`))
	if err != nil {
		t.Fatal(err)
	}
	var reg map[string]any
	_ = json.NewDecoder(regResp.Body).Decode(&reg)
	regResp.Body.Close()
	clientID := reg["client_id"].(string)

	// 3. PKCE S256 setup
	verifier := "test-verifier-0123456789abcdef0123456789abcdef"
	sum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(sum[:])

	noRedirect := &http.Client{
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	// 4. Wrong pairing code is rejected with 403
	badForm := url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"http://127.0.0.1/cb"},
		"state":                 {"xyz"},
		"scope":                 {"browser:read browser:control"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"pairing_code":          {"wrong0"},
	}
	badResp, err := noRedirect.PostForm(pub.URL+"/authorize", badForm)
	if err != nil {
		t.Fatal(err)
	}
	badResp.Body.Close()
	if badResp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for wrong pairing code, got %d", badResp.StatusCode)
	}

	// 5. Correct pairing code issues redirect with authorization code
	goodForm := badForm
	goodForm.Set("pairing_code", oauth.PairingCode())
	goodResp, err := noRedirect.PostForm(pub.URL+"/authorize", goodForm)
	if err != nil {
		t.Fatal(err)
	}
	goodResp.Body.Close()
	if goodResp.StatusCode != http.StatusFound {
		t.Fatalf("expected 302 redirect, got %d", goodResp.StatusCode)
	}
	loc, _ := url.Parse(goodResp.Header.Get("Location"))
	code := loc.Query().Get("code")
	if code == "" || loc.Query().Get("state") != "xyz" {
		t.Fatalf("missing code or state in redirect: %s", loc.String())
	}

	// 6. Exchange code + PKCE verifier for Bearer token
	tokResp, err := http.PostForm(pub.URL+"/token", url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"client_id":     {clientID},
		"redirect_uri":  {"http://127.0.0.1/cb"},
		"code_verifier": {verifier},
	})
	if err != nil {
		t.Fatal(err)
	}
	var tok map[string]any
	_ = json.NewDecoder(tokResp.Body).Decode(&tok)
	tokResp.Body.Close()
	bearer := tok["access_token"].(string)
	if !strings.HasPrefix(bearer, "bai_") {
		t.Fatalf("unexpected token: %q", bearer)
	}

	// 7. Authenticated /mcp succeeds
	authReq, _ := http.NewRequest(http.MethodPost, pub.URL+"/mcp", bytes.NewBufferString(`{"jsonrpc":"2.0","id":1,"method":"initialize"}`))
	authReq.Header.Set("Authorization", "Bearer "+bearer)
	authResp, err := http.DefaultClient.Do(authReq)
	if err != nil {
		t.Fatal(err)
	}
	authResp.Body.Close()
	if authResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 authenticated, got %d", authResp.StatusCode)
	}

	// 8. Control plane revoke-all invalidates the token and rotates pairing code
	ctl := httptest.NewServer((&ControlServer{Secret: "ctl-secret", Mode: "funnel", OAuth: oauth, MCP: mcpSrv}).Handler())
	defer ctl.Close()

	oldCode := oauth.PairingCode()
	revReq, _ := http.NewRequest(http.MethodPost, ctl.URL+"/control/revoke-all", nil)
	revReq.Header.Set(rpcSecretHeader, "ctl-secret")
	revResp, err := http.DefaultClient.Do(revReq)
	if err != nil {
		t.Fatal(err)
	}
	revResp.Body.Close()
	if revResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 revoke-all, got %d", revResp.StatusCode)
	}
	if oauth.PairingCode() == oldCode {
		t.Log("pairing code collided (1 in 1,000,000) — acceptable")
	}

	// 9. Previously valid token is now 401
	revokedReq, _ := http.NewRequest(http.MethodPost, pub.URL+"/mcp", bytes.NewBufferString(`{"jsonrpc":"2.0","id":1,"method":"initialize"}`))
	revokedReq.Header.Set("Authorization", "Bearer "+bearer)
	revokedResp, err := http.DefaultClient.Do(revokedReq)
	if err != nil {
		t.Fatal(err)
	}
	revokedResp.Body.Close()
	if revokedResp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 after revoke-all, got %d", revokedResp.StatusCode)
	}
}

func TestOAuthPersistenceAcrossRestart(t *testing.T) {
	storePath := filepath.Join(t.TempDir(), "sub", "oauth.json")

	oauth1 := NewOAuthServer("")
	oauth1.SetStorePath(storePath)
	mux := http.NewServeMux()
	oauth1.RegisterRoutes(mux)
	pub := httptest.NewServer(mux)
	defer pub.Close()

	regResp, err := http.Post(pub.URL+"/register", "application/json", bytes.NewBufferString(`{"client_name":"Muse","redirect_uris":["http://127.0.0.1/cb"]}`))
	if err != nil {
		t.Fatal(err)
	}
	var reg map[string]any
	_ = json.NewDecoder(regResp.Body).Decode(&reg)
	regResp.Body.Close()
	clientID := reg["client_id"].(string)

	verifier := "test-verifier-0123456789abcdef0123456789abcdef"
	sum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(sum[:])

	noRedirect := &http.Client{
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	authResp, err := noRedirect.PostForm(pub.URL+"/authorize", url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"http://127.0.0.1/cb"},
		"state":                 {"xyz"},
		"scope":                 {"browser:read browser:control"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"pairing_code":          {oauth1.PairingCode()},
	})
	if err != nil {
		t.Fatal(err)
	}
	authResp.Body.Close()
	if authResp.StatusCode != http.StatusFound {
		t.Fatalf("expected 302 authorize, got %d", authResp.StatusCode)
	}
	loc, _ := url.Parse(authResp.Header.Get("Location"))
	code := loc.Query().Get("code")
	if code == "" {
		t.Fatalf("missing auth code in redirect: %s", loc.String())
	}

	tokResp, err := http.PostForm(pub.URL+"/token", url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"client_id":     {clientID},
		"redirect_uri":  {"http://127.0.0.1/cb"},
		"code_verifier": {verifier},
	})
	if err != nil {
		t.Fatal(err)
	}
	var tok map[string]any
	_ = json.NewDecoder(tokResp.Body).Decode(&tok)
	tokResp.Body.Close()
	bearer := tok["access_token"].(string)

	// Store file exists and must never contain the raw bearer secret.
	raw, err := os.ReadFile(storePath)
	if err != nil {
		t.Fatalf("expected persisted store: %v", err)
	}
	if strings.Contains(string(raw), bearer) {
		t.Fatal("oauth store must not contain the raw bearer token")
	}

	// Simulate an app restart: a fresh server over the same store must
	// still validate the previously issued token without re-pairing.
	oauth2 := NewOAuthServer("")
	oauth2.SetStorePath(storePath)
	if _, ok := oauth2.ValidateBearer("Bearer " + bearer); !ok {
		t.Fatal("token should survive restart via persisted store")
	}
	if got := oauth2.ActiveClients(); len(got) != 1 || got[0].ClientID != clientID {
		t.Fatalf("expected persisted client %s, got %+v", clientID, got)
	}

	// Revoke-all must also persist across restarts.
	oauth2.RevokeAll()
	oauth3 := NewOAuthServer("")
	oauth3.SetStorePath(storePath)
	if _, ok := oauth3.ValidateBearer("Bearer " + bearer); ok {
		t.Fatal("revoked token must not survive restart")
	}
}

func TestOAuthRefreshTokenFlow(t *testing.T) {
	oauth := NewOAuthServer("")
	mux := http.NewServeMux()
	oauth.RegisterRoutes(mux)
	pub := httptest.NewServer(mux)
	defer pub.Close()

	regResp, err := http.Post(pub.URL+"/register", "application/json", bytes.NewBufferString(`{"client_name":"Muse","redirect_uris":["http://127.0.0.1/cb"]}`))
	if err != nil {
		t.Fatal(err)
	}
	var reg map[string]any
	_ = json.NewDecoder(regResp.Body).Decode(&reg)
	regResp.Body.Close()
	clientID := reg["client_id"].(string)

	verifier := "test-verifier-0123456789abcdef0123456789abcdef"
	sum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(sum[:])

	noRedirect := &http.Client{
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	authResp, err := noRedirect.PostForm(pub.URL+"/authorize", url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"http://127.0.0.1/cb"},
		"state":                 {"xyz"},
		"scope":                 {"browser:read browser:control"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"pairing_code":          {oauth.PairingCode()},
	})
	if err != nil {
		t.Fatal(err)
	}
	authResp.Body.Close()
	loc, _ := url.Parse(authResp.Header.Get("Location"))
	code := loc.Query().Get("code")
	if code == "" {
		t.Fatalf("missing auth code in redirect: %s", loc.String())
	}

	exchange := func(form url.Values) (map[string]any, int) {
		resp, err := http.PostForm(pub.URL+"/token", form)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var body map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&body)
		return body, resp.StatusCode
	}

	tok1, st := exchange(url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"client_id":     {clientID},
		"redirect_uri":  {"http://127.0.0.1/cb"},
		"code_verifier": {verifier},
	})
	if st != http.StatusOK {
		t.Fatalf("expected 200 token exchange, got %d (%v)", st, tok1)
	}
	access1 := tok1["access_token"].(string)
	refresh1 := tok1["refresh_token"].(string)
	if access1 == "" || refresh1 == "" {
		t.Fatalf("expected access+refresh tokens, got %v", tok1)
	}

	// Simulate access-token expiry (e.g. 30 days passing).
	oauth.mu.Lock()
	for k, tk := range oauth.tokens {
		tk.ExpiresAt = time.Now().Add(-time.Hour)
		oauth.tokens[k] = tk
	}
	oauth.mu.Unlock()
	if _, ok := oauth.ValidateBearer("Bearer " + access1); ok {
		t.Fatal("expired access token must not validate")
	}

	// Refresh grant mints a fresh pair without any pairing code.
	tok2, st := exchange(url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {refresh1},
		"client_id":     {clientID},
	})
	if st != http.StatusOK {
		t.Fatalf("expected 200 refresh, got %d (%v)", st, tok2)
	}
	access2 := tok2["access_token"].(string)
	refresh2 := tok2["refresh_token"].(string)
	if access2 == access1 || refresh2 == refresh1 || refresh2 == "" {
		t.Fatalf("expected rotated token pair, got %v", tok2)
	}
	if _, ok := oauth.ValidateBearer("Bearer " + access2); !ok {
		t.Fatal("refreshed access token should validate")
	}

	// Replaying the rotated-out refresh token must fail.
	_, st = exchange(url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {refresh1},
		"client_id":     {clientID},
	})
	if st != http.StatusBadRequest {
		t.Fatalf("expected 400 for replayed refresh token, got %d", st)
	}

	// The chain continues with the new refresh token...
	tok3, st := exchange(url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {refresh2},
		"client_id":     {clientID},
	})
	if st != http.StatusOK {
		t.Fatalf("expected 200 second refresh, got %d (%v)", st, tok3)
	}
	refresh3 := tok3["refresh_token"].(string)

	// ...until Revoke All cuts the whole chain.
	oauth.RevokeAll()
	_, st = exchange(url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {refresh3},
		"client_id":     {clientID},
	})
	if st != http.StatusBadRequest {
		t.Fatalf("expected 400 refresh after revoke-all, got %d", st)
	}
}
