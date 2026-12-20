package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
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

func TestPairingLockoutAnd429(t *testing.T) {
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

	noRedirect := &http.Client{CheckRedirect: func(req *http.Request, via []*http.Request) error { return http.ErrUseLastResponse }}

	form := url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"http://127.0.0.1/cb"},
		"state":                 {"xyz"},
		"scope":                 {"browser:read browser:control"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"pairing_code":          {"wrong"},
	}

	// 5x salah: 4 gagal pertama berupa 403, kegagalan ke-5 memicu lockout
	for i := 0; i < 5; i++ {
		resp, _ := noRedirect.PostForm(pub.URL+"/authorize", form)
		resp.Body.Close()
		if resp.StatusCode != http.StatusForbidden {
			t.Fatalf("percobaan %d: expected 403, got %d", i+1, resp.StatusCode)
		}
	}

	// Percobaan ke-6: terkunci -> 429 + Retry-After
	resp, _ := noRedirect.PostForm(pub.URL+"/authorize", form)
	resp.Body.Close()
	if resp.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("expected 429 after lockout, got %d", resp.StatusCode)
	}
	if ra := resp.Header.Get("Retry-After"); ra == "" {
		t.Fatal("expected Retry-After header on 429")
	} else if n, _ := strconv.Atoi(ra); n <= 0 {
		t.Fatalf("expected positive Retry-After, got %q", ra)
	}

	// Setelah masa klutedi berlalu (pairingLockout membersihkan guard), percobaan
	// baru boleh melalui kembali (kode sudah di-rotate oleh kegagalan ke-5).
	oauth.mu.Lock()
	oauth.guardLockoutUntil = time.Time{}
	oauth.guardFailCount = 0
	oauth.guardBackoffLevel = 0
	oauth.mu.Unlock()

	resp, _ = noRedirect.PostForm(pub.URL+"/authorize", form)
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("after lockout cleared: expected 403 (wrong code), got %d", resp.StatusCode)
	}
}

func TestPairingCodeSingleUseAndTTL(t *testing.T) {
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

	noRedirect := &http.Client{CheckRedirect: func(req *http.Request, via []*http.Request) error { return http.ErrUseLastResponse }}

	authorize := func(code string) *http.Response {
		resp, _ := noRedirect.PostForm(pub.URL+"/authorize", url.Values{
			"client_id":             {clientID},
			"redirect_uri":          {"http://127.0.0.1/cb"},
			"state":                 {"xyz"},
			"scope":                 {"browser:read browser:control"},
			"code_challenge":        {challenge},
			"code_challenge_method": {"S256"},
			"pairing_code":          {code},
		})
		return resp
	}

	// Single-use: kode yang sama tidak boleh dipakai dua kali.
	firstCode := oauth.PairingCode()
	r1 := authorize(firstCode)
	if r1.StatusCode != http.StatusFound {
		t.Fatalf("first authorize: expected 302, got %d", r1.StatusCode)
	}
	r1.Body.Close()
	if oauth.PairingCode() == firstCode {
		t.Fatal("expected pairing code to rotate after successful pairing (single-use)")
	}

	secondCode := oauth.PairingCode()
	r2 := authorize(firstCode) // kode lama harus ditolak
	r2.Body.Close()
	if r2.StatusCode != http.StatusForbidden {
		t.Fatalf("reuse of pairing code: expected 403, got %d", r2.StatusCode)
	}

	r3 := authorize(secondCode) // kode baru harus diterima
	if r3.StatusCode != http.StatusFound {
		t.Fatalf("second authorize: expected 302, got %d", r3.StatusCode)
	}
	r3.Body.Close()

	// TTL 10 menit: backdate pairingIssuedAt, kode kedaluwarsa harus ditolak + di-rotate.
	thirdCode := oauth.PairingCode()
	oauth.mu.Lock()
	oauth.pairingIssuedAt = time.Now().Add(-11 * time.Minute)
	oauth.mu.Unlock()
	r4 := authorize(thirdCode)
	r4.Body.Close()
	if r4.StatusCode != http.StatusForbidden {
		t.Fatalf("expired pairing code: expected 403, got %d", r4.StatusCode)
	}
	if oauth.PairingCode() == thirdCode {
		t.Fatal("expected pairing code to rotate after TTL expiry")
	}
}

func TestDCRLimitsAndRedirectValidation(t *testing.T) {
	oauth := NewOAuthServer("")
	mux := http.NewServeMux()
	oauth.RegisterRoutes(mux)
	pub := httptest.NewServer(mux)
	defer pub.Close()

	postRegister := func(body string) *http.Response {
		resp, err := http.Post(pub.URL+"/register", "application/json", bytes.NewBufferString(body))
		if err != nil {
			t.Fatal(err)
		}
		return resp
	}

	// client_name > 64 karakter ditolak
	longName := strings.Repeat("a", 65)
	resp := postRegister(fmt.Sprintf(`{"client_name":"%s","redirect_uris":["http://127.0.0.1/cb"]}`, longName))
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("long client_name: expected 400, got %d", resp.StatusCode)
	}

	// > 5 redirect_uris ditolak
	manyURIs := strings.Repeat(`"http://127.0.0.1/cb",`, 6)
	resp = postRegister(`{"client_name":"Muse","redirect_uris":[` + strings.TrimRight(manyURIs, ",") + `]}`)
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("many redirect_uris: expected 400, got %d", resp.StatusCode)
	}

	// skema dilarang
	for _, uri := range []string{
		"javascript:alert(1)",
		"data:text/html,<h1>x</h1>",
		"file:///etc/passwd",
		"https://example.com/cb#fragment",
		"http://evil.example.com/cb", // http non-loopback
	} {
		resp = postRegister(fmt.Sprintf(`{"client_name":"Muse","redirect_uris":["%s"]}`, uri))
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("redirect_uri %q: expected 400, got %d", uri, resp.StatusCode)
		}
	}

	// http:// loopback dan https:// bebas diterima
	for _, uri := range []string{
		"http://localhost/cb",
		"http://127.0.0.1/cb",
		"http://[::1]/cb",
		"https://example.com/cb",
	} {
		resp = postRegister(fmt.Sprintf(`{"client_name":"Muse","redirect_uris":["%s"]}`, uri))
		resp.Body.Close()
		if resp.StatusCode != http.StatusCreated {
			t.Fatalf("redirect_uri %q: expected 201, got %d", uri, resp.StatusCode)
		}
	}

	// Max 20 klien: daftar 20 klien (tanpa token = unpaired), kemudian klien
	// ke-21 harus mengusung unpaid tertama (tidak ada error too_many_clients).
	for i := 0; i < 20; i++ {
		resp = postRegister(fmt.Sprintf(`{"client_name":"client-%d","redirect_uris":["http://127.0.0.1/cb"]}`, i))
		if resp.StatusCode != http.StatusCreated {
			t.Fatalf("register client %d: expected 201, got %d", i, resp.StatusCode)
		}
		resp.Body.Close()
	}
	resp = postRegister(`{"client_name":"client-21","redirect_uris":["http://127.0.0.1/cb"]}`)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("register 21st client: expected 201 (evict oldest unpaired), got %d", resp.StatusCode)
	}
	resp.Body.Close()
}

func TestConsentSecurityHeaders(t *testing.T) {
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

	req, _ := http.NewRequest(http.MethodGet, pub.URL+"/authorize?"+url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"http://127.0.0.1/cb"},
		"state":                 {"xyz"},
		"scope":                 {"browser:read"},
		"code_challenge":        {"abc"},
		"code_challenge_method": {"S256"},
	}.Encode(), nil)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 consent page, got %d", resp.StatusCode)
	}

	check := func(key, want string) {
		got := resp.Header.Get(key)
		if got != want {
			t.Fatalf("header %s: expected %q, got %q", key, want, got)
		}
	}
	check("X-Frame-Options", "DENY")
	check("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'")
	check("Cache-Control", "no-store")
	check("Referrer-Policy", "no-referrer")
	check("X-Content-Type-Options", "nosniff")
}

func TestMCPToolScopeEnforcement(t *testing.T) {
	initRaw, toolsRaw := loadContract(t)
	oauth := NewOAuthServer("")
	mcpSrv := NewMCPServer(DefaultTrafficPolicy(), "", "", initRaw, toolsRaw)
	mcpSrv.OAuth = oauth

	mux := http.NewServeMux()
	oauth.RegisterRoutes(mux)
	mux.Handle("/mcp", mcpSrv)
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

	noRedirect := &http.Client{CheckRedirect: func(req *http.Request, via []*http.Request) error { return http.ErrUseLastResponse }}

	authCode := func(scope string) string {
		resp, err := noRedirect.PostForm(pub.URL+"/authorize", url.Values{
			"client_id":             {clientID},
			"redirect_uri":          {"http://127.0.0.1/cb"},
			"state":                 {"xyz"},
			"scope":                 {scope},
			"code_challenge":        {challenge},
			"code_challenge_method": {"S256"},
			"pairing_code":          {oauth.PairingCode()},
		})
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusFound {
			t.Fatalf("authorize scope=%q: expected 302, got %d", scope, resp.StatusCode)
		}
		loc, _ := url.Parse(resp.Header.Get("Location"))
		code := loc.Query().Get("code")
		if code == "" {
			t.Fatalf("missing auth code in redirect for scope %q", scope)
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
		defer tokResp.Body.Close()
		var tok map[string]any
		_ = json.NewDecoder(tokResp.Body).Decode(&tok)
		return tok["access_token"].(string)
	}

	mcpCall := func(bearer, tool string, args string) *http.Response {
		body := fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"%s","arguments":%s}}`, tool, args)
		req, _ := http.NewRequest(http.MethodPost, pub.URL+"/mcp", bytes.NewBufferString(body))
		req.Header.Set("Authorization", "Bearer "+bearer)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		return resp
	}

	// Token dengan scope browser:read: browser_snapshot (read) diizinkan,
	// browser_navigate (control) ditolak dengan insufficient_scope.
	readToken := authCode("browser:read")

	resp := mcpCall(readToken, "browser_snapshot", `{}`)
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("browser_snapshot with browser:read: expected 200, got %d", resp.StatusCode)
	}

	resp = mcpCall(readToken, "browser_navigate", `{"url":"https://example.com"}`)
	defer resp.Body.Close()
	var body map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&body)
	if errObj, _ := body["error"].(map[string]any); errObj == nil || errObj["code"] != float64(-32603) {
		t.Fatalf("browser_navigate with browser:read: expected insufficient_scope error, got %v", body)
	}

	// Token dengan scope browser:control: browser_navigate diizinkan.
	controlToken := authCode("browser:read browser:control")
	resp = mcpCall(controlToken, "browser_navigate", `{"url":"https://example.com"}`)
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("browser_navigate with browser:control: expected 200, got %d", resp.StatusCode)
	}
}
