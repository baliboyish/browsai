package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"html"
	"log"
	"math/big"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

type oauthClient struct {
	ClientID     string   `json:"client_id"`
	ClientName   string   `json:"client_name"`
	RedirectURIs []string `json:"redirect_uris"`
	CreatedAt    int64    `json:"created_at"`
}

type authCode struct {
	Code                string
	ClientID            string
	RedirectURI         string
	Scope               string
	CodeChallenge       string
	CodeChallengeMethod string
	ExpiresAt           time.Time
}

// accessToken is stored keyed by hashToken(raw token); the Token field holds
// that same hash, never the bearer secret itself.
type accessToken struct {
	Token     string
	ClientID  string
	Scope     string
	IssuedAt  time.Time
	ExpiresAt time.Time
}

type persistedToken struct {
	Hash      string `json:"hash"`
	ClientID  string `json:"client_id"`
	Scope     string `json:"scope"`
	IssuedAt  int64  `json:"issued_at"`
	ExpiresAt int64  `json:"expires_at"`
}

type persistedOAuth struct {
	Clients       []oauthClient    `json:"clients"`
	Tokens        []persistedToken `json:"tokens"`
	RefreshTokens []persistedToken `json:"refresh_tokens,omitempty"`
}

// Token lifetimes. Access tokens are long-lived enough for a personal
// paired device; refresh tokens rotate on every use (90-day window from
// last refresh) so standards-compliant clients never need the 6-digit
// pairing code again after the first pairing. Revoke All in the app cuts
// both immediately.
const (
	accessTokenTTL  = 30 * 24 * time.Hour
	refreshTokenTTL = 90 * 24 * time.Hour

	// Pairing code hardening (PR fix/pairing-oauth-hardening).
	pairingCodeTTL   = 10 * time.Minute // TTL of the 6-digit pairing code
	pairingMaxFails  = 5                // failed attempts before lockout
	pairingBackoffMax = time.Hour       // maximum lockout backoff
)

func hashToken(raw string) string {
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])
}

// OAuthServer implements lightweight OAuth 2.0 (RFC 7591 DCR + PKCE S256)
// gated by the phone's 6-digit pairing code — matching DroidPod's pairing UX.
type OAuthServer struct {
	mu            sync.Mutex
	baseURL       string
	pairingCode   string
	pairingIssuedAt time.Time // when the current pairing code was issued (TTL enforcement)
	clients       map[string]oauthClient
	codes         map[string]authCode
	tokens        map[string]accessToken // keyed by token hash
	refreshTokens map[string]accessToken // keyed by refresh-token hash
	storePath     string                 // optional JSON persistence (clients + token hashes)

	// pairing brute-force guard
	guardFailCount    int
	guardLockoutUntil time.Time
	guardBackoffLevel int // 0 = none, 1..4 = escalating backoff (1m/2m/4m/1h max)
}

func NewOAuthServer(baseURL string) *OAuthServer {
	s := &OAuthServer{
		baseURL:       strings.TrimRight(baseURL, "/"),
		clients:       make(map[string]oauthClient),
		codes:         make(map[string]authCode),
		tokens:        make(map[string]accessToken),
		refreshTokens: make(map[string]accessToken),
	}
	s.RotatePairingCode()
	return s
}

// SetStorePath enables persistence of registered clients and issued tokens
// (as hashes) to path, loading any existing state. This lets paired clients
// survive app restarts/reboots without re-pairing; pairing codes and
// short-lived authorization codes are deliberately not persisted.
func (s *OAuthServer) SetStorePath(path string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.storePath = path
	if dir := filepath.Dir(path); dir != "" && dir != "." {
		_ = os.MkdirAll(dir, 0o700)
	}
	s.loadLocked()
}

func (s *OAuthServer) loadLocked() {
	if s.storePath == "" {
		return
	}
	raw, err := os.ReadFile(s.storePath)
	if err != nil {
		if !os.IsNotExist(err) {
			log.Printf("oauth store load %s: %v (starting empty)", s.storePath, err)
		}
		return
	}
	var data persistedOAuth
	if err := json.Unmarshal(raw, &data); err != nil {
		log.Printf("oauth store parse %s: %v (starting empty)", s.storePath, err)
		return
	}
	now := time.Now()
	for _, c := range data.Clients {
		s.clients[c.ClientID] = c
	}
	for _, t := range data.Tokens {
		exp := time.Unix(t.ExpiresAt, 0)
		if now.After(exp) {
			continue
		}
		s.tokens[t.Hash] = accessToken{
			Token:     t.Hash,
			ClientID:  t.ClientID,
			Scope:     t.Scope,
			IssuedAt:  time.Unix(t.IssuedAt, 0),
			ExpiresAt: exp,
		}
	}
	for _, t := range data.RefreshTokens {
		exp := time.Unix(t.ExpiresAt, 0)
		if now.After(exp) {
			continue
		}
		s.refreshTokens[t.Hash] = accessToken{
			Token:     t.Hash,
			ClientID:  t.ClientID,
			Scope:     t.Scope,
			IssuedAt:  time.Unix(t.IssuedAt, 0),
			ExpiresAt: exp,
		}
	}
}

// saveLocked persists clients + token hashes. Caller must hold s.mu.
func (s *OAuthServer) saveLocked() {
	if s.storePath == "" {
		return
	}
	data := persistedOAuth{}
	for _, c := range s.clients {
		data.Clients = append(data.Clients, c)
	}
	sort.Slice(data.Clients, func(i, j int) bool { return data.Clients[i].ClientID < data.Clients[j].ClientID })
	for hash, t := range s.tokens {
		data.Tokens = append(data.Tokens, persistedToken{
			Hash:      hash,
			ClientID:  t.ClientID,
			Scope:     t.Scope,
			IssuedAt:  t.IssuedAt.Unix(),
			ExpiresAt: t.ExpiresAt.Unix(),
		})
	}
	sort.Slice(data.Tokens, func(i, j int) bool { return data.Tokens[i].Hash < data.Tokens[j].Hash })
	for hash, t := range s.refreshTokens {
		data.RefreshTokens = append(data.RefreshTokens, persistedToken{
			Hash:      hash,
			ClientID:  t.ClientID,
			Scope:     t.Scope,
			IssuedAt:  t.IssuedAt.Unix(),
			ExpiresAt: t.ExpiresAt.Unix(),
		})
	}
	sort.Slice(data.RefreshTokens, func(i, j int) bool { return data.RefreshTokens[i].Hash < data.RefreshTokens[j].Hash })
	raw, err := json.MarshalIndent(data, "", "  ")
	if err != nil {
		log.Printf("oauth store marshal: %v", err)
		return
	}
	tmp := s.storePath + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		log.Printf("oauth store write %s: %v", tmp, err)
		return
	}
	_ = os.Chmod(tmp, 0o600)
	if err := os.Rename(tmp, s.storePath); err != nil {
		log.Printf("oauth store rename %s -> %s: %v", tmp, s.storePath, err)
		_ = os.Remove(tmp)
	}
}

func (s *OAuthServer) SetBaseURL(baseURL string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.baseURL = strings.TrimRight(baseURL, "/")
}

func (s *OAuthServer) PairingCode() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.pairingCode
}

func (s *OAuthServer) RotatePairingCode() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.rotatePairingCodeLocked()
	return s.pairingCode
}

// rotatePairingCodeLocked generates a new 6-digit pairing code and marks it
// as freshly issued. Caller must hold s.mu.
func (s *OAuthServer) rotatePairingCodeLocked() {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		s.pairingCode = "000000"
	} else {
		s.pairingCode = fmt.Sprintf("%06d", n.Int64())
	}
	s.pairingIssuedAt = time.Now()
}

// pairingBackoff returns the lockout duration for the given backoff level:
// 1 -> 1m, 2 -> 2m, 3 -> 4m, 4+ -> 1h (max).
func pairingBackoff(level int) time.Duration {
	switch level {
	case 1:
		return time.Minute
	case 2:
		return 2 * time.Minute
	case 3:
		return 4 * time.Minute
	default:
		return pairingBackoffMax
	}
}

// pairingLockout reports whether /authorize is currently locked due to
// repeated pairing failures. If the lockout window has expired it clears the
// guard state so retries are allowed again. Caller must hold s.mu.
func (s *OAuthServer) pairingLockout() (locked bool, retryAfter time.Duration) {
	if s.guardLockoutUntil.IsZero() {
		return false, 0
	}
	if time.Now().Before(s.guardLockoutUntil) {
		return true, time.Until(s.guardLockoutUntil)
	}
	// lockout window expired: reset guard
	s.guardLockoutUntil = time.Time{}
	s.guardFailCount = 0
	s.guardBackoffLevel = 0
	return false, 0
}

// recordPairingFailLocked increments the failure counter; on reaching the
// threshold it rotates the code and locks /authorize with escalating backoff.
// Caller must hold s.mu.
func (s *OAuthServer) recordPairingFailLocked() {
	s.guardFailCount++
	if s.guardFailCount >= pairingMaxFails {
		s.guardBackoffLevel++
		if s.guardBackoffLevel > 4 {
			s.guardBackoffLevel = 4
		}
		s.guardLockoutUntil = time.Now().Add(pairingBackoff(s.guardBackoffLevel))
		s.rotatePairingCodeLocked()
		s.saveLocked()
	}
}

// recordPairingSuccessLocked resets the guard and rotates the code so the
// just-used pairing code becomes single-use. Caller must hold s.mu.
func (s *OAuthServer) recordPairingSuccessLocked() {
	s.guardFailCount = 0
	s.guardLockoutUntil = time.Time{}
	s.guardBackoffLevel = 0
	s.rotatePairingCodeLocked()
	s.saveLocked()
}

// PairingGuardStatus exposes the current lockout state for the control plane.
func (s *OAuthServer) PairingGuardStatus() (locked bool, retryAfter int, failCount int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	locked, ra := s.pairingLockout()
	return locked, int(ra.Seconds()), s.guardFailCount
}

// clientPairedLocked reports whether the client has at least one issued
// (access or refresh) token, i.e. it has completed pairing at least once.
// Caller must hold s.mu.
func (s *OAuthServer) clientPairedLocked(clientID string) bool {
	for _, t := range s.tokens {
		if t.ClientID == clientID {
			return true
		}
	}
	for _, t := range s.refreshTokens {
		if t.ClientID == clientID {
			return true
		}
	}
	return false
}

func (s *OAuthServer) ActiveClients() []oauthClient {
	s.mu.Lock()
	defer s.mu.Unlock()
	seen := make(map[string]oauthClient)
	now := time.Now()
	changed := false
	for tok, t := range s.tokens {
		if now.After(t.ExpiresAt) {
			delete(s.tokens, tok)
			changed = true
			continue
		}
		if c, ok := s.clients[t.ClientID]; ok {
			seen[c.ClientID] = c
		}
	}
	if changed {
		s.saveLocked()
	}
	out := make([]oauthClient, 0, len(seen))
	for _, c := range seen {
		out = append(out, c)
	}
	return out
}

func (s *OAuthServer) RevokeAll() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	count := len(s.tokens)
	s.codes = make(map[string]authCode)
	s.tokens = make(map[string]accessToken)
	s.refreshTokens = make(map[string]accessToken)
	s.saveLocked()
	return count
}

func (s *OAuthServer) ValidateBearer(authHeader string) (accessToken, bool) {
	if !strings.HasPrefix(authHeader, "Bearer ") {
		return accessToken{}, false
	}
	raw := strings.TrimSpace(strings.TrimPrefix(authHeader, "Bearer "))
	if raw == "" {
		return accessToken{}, false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	hash := hashToken(raw)
	tok, ok := s.tokens[hash]
	if !ok || time.Now().After(tok.ExpiresAt) {
		if ok {
			delete(s.tokens, hash)
			s.saveLocked()
		}
		return accessToken{}, false
	}
	return tok, true
}

func (s *OAuthServer) baseURLFor(r *http.Request) string {
	if s.baseURL != "" {
		return s.baseURL
	}
	scheme := "http"
	if r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") {
		scheme = "https"
	}
	return scheme + "://" + r.Host
}

func (s *OAuthServer) RegisterRoutes(mux *http.ServeMux) {
	mux.HandleFunc("/.well-known/oauth-protected-resource", s.handleProtectedResource)
	mux.HandleFunc("/.well-known/oauth-authorization-server", s.handleAuthServerMetadata)
	mux.HandleFunc("/register", s.handleRegister)
	mux.HandleFunc("/authorize", s.handleAuthorize)
	mux.HandleFunc("/token", s.handleToken)
	mux.HandleFunc("/revoke", s.handleRevoke)
}

func (s *OAuthServer) handleProtectedResource(w http.ResponseWriter, r *http.Request) {
	base := s.baseURLFor(r)
	writeJSON(w, http.StatusOK, map[string]any{
		"resource":                 base + "/mcp",
		"authorization_servers":    []string{base},
		"scopes_supported":         []string{"browser:read", "browser:control"},
		"bearer_methods_supported": []string{"header"},
	})
}

func (s *OAuthServer) handleAuthServerMetadata(w http.ResponseWriter, r *http.Request) {
	base := s.baseURLFor(r)
	writeJSON(w, http.StatusOK, map[string]any{
		"issuer":                                base,
		"authorization_endpoint":                base + "/authorize",
		"token_endpoint":                        base + "/token",
		"registration_endpoint":                 base + "/register",
		"revocation_endpoint":                   base + "/revoke",
		"response_types_supported":              []string{"code"},
		"grant_types_supported":                 []string{"authorization_code", "refresh_token"},
		"code_challenge_methods_supported":      []string{"S256"},
		"token_endpoint_auth_methods_supported": []string{"none"},
		"scopes_supported":                      []string{"browser:read", "browser:control"},
	})
}

func (s *OAuthServer) handleRegister(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req struct {
		ClientName   string   `json:"client_name"`
		RedirectURIs []string `json:"redirect_uris"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_client_metadata"})
		return
	}
	if len(req.RedirectURIs) == 0 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_redirect_uri"})
		return
	}
	if len(req.RedirectURIs) > 5 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_redirect_uri", "error_description": "max 5 redirect_uris allowed"})
		return
	}
	for _, ru := range req.RedirectURIs {
		if err := validRedirectURI(ru); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_redirect_uri", "error_description": err.Error()})
			return
		}
	}
	name := strings.TrimSpace(req.ClientName)
	if name == "" {
		name = "MCP Client"
	}
	if len(name) > 64 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_client_metadata", "error_description": "client_name too long (max 64 characters)"})
		return
	}

	clientID := "cli_" + randomHex(12)
	c := oauthClient{
		ClientID:     clientID,
		ClientName:   name,
		RedirectURIs: req.RedirectURIs,
		CreatedAt:    time.Now().Unix(),
	}
	s.mu.Lock()
	// Max 20 registered clients: evict the oldest unpaired client to make room.
	if len(s.clients) >= 20 {
		var evict string
		var oldest int64 = time.Now().Unix()
		found := false
		for id, cl := range s.clients {
			if !s.clientPairedLocked(id) {
				if !found || cl.CreatedAt < oldest {
					evict = id
					oldest = cl.CreatedAt
					found = true
				}
			}
		}
		if !found {
			s.mu.Unlock()
			writeJSON(w, http.StatusTooManyRequests, map[string]string{"error": "too_many_clients", "error_description": "client limit reached; no unpaired client to evict"})
			return
		}
		delete(s.clients, evict)
	}
	s.clients[clientID] = c
	s.saveLocked()
	s.mu.Unlock()

	writeJSON(w, http.StatusCreated, map[string]any{
		"client_id":                  c.ClientID,
		"client_name":                c.ClientName,
		"redirect_uris":              c.RedirectURIs,
		"grant_types":                []string{"authorization_code", "refresh_token"},
		"response_types":             []string{"code"},
		"token_endpoint_auth_method": "none",
	})
}

// validRedirectURI validates a DCR redirect URI against the pairing hardening
// policy: reject javascript:/data:/file: schemes and fragments; allow http://
// only for loopback (localhost/127.0.0.1/::1); https is always allowed.
func validRedirectURI(uri string) error {
	u, err := url.Parse(uri)
	if err != nil || u.Scheme == "" {
		return fmt.Errorf("invalid redirect_uri")
	}
	switch strings.ToLower(u.Scheme) {
	case "javascript", "data", "file":
		return fmt.Errorf("scheme %q not allowed", u.Scheme)
	case "http":
		host := strings.ToLower(u.Hostname())
		if host != "localhost" && host != "127.0.0.1" && host != "::1" {
			return fmt.Errorf("http:// allowed only for loopback, got %q", u.Hostname())
		}
	case "https":
		// allowed for any host
	default:
		return fmt.Errorf("scheme %q not allowed", u.Scheme)
	}
	if u.Fragment != "" {
		return fmt.Errorf("fragment not allowed in redirect_uri")
	}
	return nil
}

func (s *OAuthServer) handleAuthorize(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		q := r.URL.Query()
		clientID := q.Get("client_id")
		redirectURI := q.Get("redirect_uri")
		if !s.validClientRedirect(clientID, redirectURI) {
			http.Error(w, "invalid client_id or redirect_uri", http.StatusBadRequest)
			return
		}
		// Brute-force guard: reject locked /authorize attempts with 429 + Retry-After.
		s.mu.Lock()
		locked, retryAfter := s.pairingLockout()
		s.mu.Unlock()
		if locked {
			w.Header().Set("Retry-After", fmt.Sprintf("%.0f", retryAfter.Seconds()))
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusTooManyRequests)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"error":             "pairing_locked",
				"error_description": "too many failed pairing attempts; try again later",
				"retry_after":       int(retryAfter.Seconds()),
			})
			return
		}
		if q.Get("code_challenge_method") != "S256" || q.Get("code_challenge") == "" {
			http.Error(w, "PKCE S256 required", http.StatusBadRequest)
			return
		}
		scope := strings.TrimSpace(q.Get("scope"))
		if scope == "" {
			scope = "browser:read browser:control"
		}
		s.renderConsent(w, clientID, redirectURI, q.Get("state"), scope, q.Get("code_challenge"), q.Get("code_challenge_method"), "")
		return
	}

	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	if err := r.ParseForm(); err != nil {
		http.Error(w, "invalid form", http.StatusBadRequest)
		return
	}
	clientID := r.FormValue("client_id")
	redirectURI := r.FormValue("redirect_uri")
	state := r.FormValue("state")
	scope := r.FormValue("scope")
	challenge := r.FormValue("code_challenge")
	method := r.FormValue("code_challenge_method")
	codeInput := strings.TrimSpace(r.FormValue("pairing_code"))

	if !s.validClientRedirect(clientID, redirectURI) || method != "S256" || challenge == "" {
		http.Error(w, "invalid authorization request", http.StatusBadRequest)
		return
	}

	// Brute-force guard: reject locked /authorize attempts with 429 + Retry-After.
	now := time.Now()
	s.mu.Lock()
	locked, retryAfter := s.pairingLockout() // may clear an expired lockout
	if locked {
		s.mu.Unlock()
		w.Header().Set("Retry-After", fmt.Sprintf("%.0f", retryAfter.Seconds()))
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusTooManyRequests)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"error":             "pairing_locked",
			"error_description": "too many failed pairing attempts; try again later",
			"retry_after":       int(retryAfter.Seconds()),
		})
		return
	}
	// Pairing code TTL: 10 minutes. Expired codes are rotated and rejected.
	if now.Sub(s.pairingIssuedAt) > pairingCodeTTL {
		s.rotatePairingCodeLocked()
		s.saveLocked()
		s.mu.Unlock()
		w.WriteHeader(http.StatusForbidden)
		s.renderConsent(w, clientID, redirectURI, state, scope, challenge, method, "Pairing code expired. A new code has been generated; refresh the consent page.")
		return
	}
	expected := s.pairingCode
	s.mu.Unlock()

	if subtle.ConstantTimeCompare([]byte(codeInput), []byte(expected)) != 1 {
		s.mu.Lock()
		s.recordPairingFailLocked() // rotates code + locks after 5 fails
		s.mu.Unlock()
		w.WriteHeader(http.StatusForbidden)
		s.renderConsent(w, clientID, redirectURI, state, scope, challenge, method, "Incorrect pairing code. Check the 6-digit code in Aibrows on your phone.")
		return
	}

	// Success: rotate code so it becomes single-use.
	s.mu.Lock()
	s.recordPairingSuccessLocked()
	s.mu.Unlock()

	issued := "code_" + randomHex(18)
	s.mu.Lock()
	s.codes[issued] = authCode{
		Code:                issued,
		ClientID:            clientID,
		RedirectURI:         redirectURI,
		Scope:               scope,
		CodeChallenge:       challenge,
		CodeChallengeMethod: method,
		ExpiresAt:           time.Now().Add(5 * time.Minute),
	}
	s.mu.Unlock()

	u, _ := url.Parse(redirectURI)
	q := u.Query()
	q.Set("code", issued)
	if state != "" {
		q.Set("state", state)
	}
	u.RawQuery = q.Encode()
	http.Redirect(w, r, u.String(), http.StatusFound)
}

func (s *OAuthServer) handleToken(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	if err := r.ParseForm(); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_request"})
		return
	}
	switch r.FormValue("grant_type") {
	case "authorization_code":
		s.handleAuthCodeGrant(w, r)
	case "refresh_token":
		s.handleRefreshGrant(w, r)
	default:
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "unsupported_grant_type"})
	}
}

// issueTokenPairLocked mints a new access + refresh pair. Caller holds s.mu
// and is responsible for saveLocked afterwards.
func (s *OAuthServer) issueTokenPairLocked(clientID, scope string) (access, refresh string) {
	now := time.Now()
	access = "bai_" + randomHex(24)
	refresh = "bref_" + randomHex(24)
	s.tokens[hashToken(access)] = accessToken{
		Token:     hashToken(access),
		ClientID:  clientID,
		Scope:     scope,
		IssuedAt:  now,
		ExpiresAt: now.Add(accessTokenTTL),
	}
	s.refreshTokens[hashToken(refresh)] = accessToken{
		Token:     hashToken(refresh),
		ClientID:  clientID,
		Scope:     scope,
		IssuedAt:  now,
		ExpiresAt: now.Add(refreshTokenTTL),
	}
	return access, refresh
}

func writeTokenResponse(w http.ResponseWriter, access, refresh, scope string) {
	writeJSON(w, http.StatusOK, map[string]any{
		"access_token":  access,
		"token_type":    "Bearer",
		"expires_in":    int(accessTokenTTL.Seconds()),
		"scope":         scope,
		"refresh_token": refresh,
	})
}

func (s *OAuthServer) handleAuthCodeGrant(w http.ResponseWriter, r *http.Request) {
	codeVal := r.FormValue("code")
	verifier := r.FormValue("code_verifier")
	clientID := r.FormValue("client_id")
	redirectURI := r.FormValue("redirect_uri")

	s.mu.Lock()
	ac, ok := s.codes[codeVal]
	delete(s.codes, codeVal) // single-use
	s.mu.Unlock()

	if !ok || time.Now().After(ac.ExpiresAt) || ac.ClientID != clientID || ac.RedirectURI != redirectURI {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_grant"})
		return
	}

	sum := sha256.Sum256([]byte(verifier))
	computed := base64.RawURLEncoding.EncodeToString(sum[:])
	if subtle.ConstantTimeCompare([]byte(computed), []byte(ac.CodeChallenge)) != 1 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_grant", "error_description": "PKCE verification failed"})
		return
	}

	s.mu.Lock()
	access, refresh := s.issueTokenPairLocked(ac.ClientID, ac.Scope)
	s.saveLocked()
	s.mu.Unlock()

	writeTokenResponse(w, access, refresh, ac.Scope)
}

func (s *OAuthServer) handleRefreshGrant(w http.ResponseWriter, r *http.Request) {
	raw := strings.TrimSpace(r.FormValue("refresh_token"))
	clientID := strings.TrimSpace(r.FormValue("client_id"))

	s.mu.Lock()
	defer s.mu.Unlock()
	rt, ok := s.refreshTokens[hashToken(raw)]
	if !ok || time.Now().After(rt.ExpiresAt) || (clientID != "" && rt.ClientID != clientID) {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_grant"})
		return
	}
	delete(s.refreshTokens, hashToken(raw)) // rotation: refresh tokens are single-use
	access, refresh := s.issueTokenPairLocked(rt.ClientID, rt.Scope)
	s.saveLocked()
	writeTokenResponse(w, access, refresh, rt.Scope)
}

func (s *OAuthServer) handleRevoke(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	_ = r.ParseForm()
	tok := r.FormValue("token")
	if tok != "" {
		s.mu.Lock()
		delete(s.tokens, hashToken(tok))
		delete(s.refreshTokens, hashToken(tok))
		s.saveLocked()
		s.mu.Unlock()
	}
	w.WriteHeader(http.StatusOK)
}

func (s *OAuthServer) validClientRedirect(clientID, redirectURI string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	c, ok := s.clients[clientID]
	if !ok {
		return false
	}
	for _, r := range c.RedirectURIs {
		if r == redirectURI {
			return true
		}
	}
	return false
}

func (s *OAuthServer) renderConsent(w http.ResponseWriter, clientID, redirectURI, state, scope, challenge, method, errMsg string) {
	s.mu.Lock()
	clientName := s.clients[clientID].ClientName
	s.mu.Unlock()
	if clientName == "" {
		clientName = clientID
	}

	errBlock := ""
	if errMsg != "" {
		errBlock = `<div class="err">` + html.EscapeString(errMsg) + `</div>`
	}

	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	// Security headers for the consent page (PR fix/pairing-oauth-hardening).
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	_, _ = fmt.Fprintf(w, `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Aibrows — Approve agent</title>
<style>
  body{margin:0;background:#141619;color:#F1F3F5;font-family:system-ui,-apple-system,sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center;padding:16px}
  .card{background:#1C2026;border:1px solid #2A3038;border-radius:16px;max-width:400px;width:100%%;padding:24px}
  h1{margin:0 0 8px;font-size:20px}
  p{margin:0 0 16px;color:#9AA4B0;font-size:14px;line-height:1.45}
  .meta{background:#141619;border:1px solid #2A3038;border-radius:10px;padding:12px;margin-bottom:16px;font-size:13px;color:#9AA4B0}
  .meta strong{color:#F1F3F5}
  label{display:block;font-size:13px;color:#9AA4B0;margin-bottom:6px}
  input[type=text]{width:100%%;box-sizing:border-box;background:#141619;border:1px solid #353D47;border-radius:10px;color:#F1F3F5;padding:12px;font-size:26px;letter-spacing:0.25em;text-align:center;font-family:ui-monospace,monospace}
  input[type=text]:focus{outline:none;border-color:#56D364}
  button{margin-top:16px;width:100%%;background:#1F7A31;color:#fff;border:0;border-radius:10px;padding:12px;font-size:15px;font-weight:600;cursor:pointer}
  button:hover{background:#196829}
  .err{background:#292014;border:1px solid #543D1D;color:#F0B072;border-radius:10px;padding:10px 12px;margin-bottom:14px;font-size:13px}
</style>
</head>
<body>
  <form class="card" method="post" action="/authorize">
    <h1>Connect to Aibrows</h1>
    <p><strong>%s</strong> wants to access your isolated phone browser through the MCP traffic sandbox.</p>
    <div class="meta">Scopes: <strong>%s</strong><br>No Android Accessibility access is granted.</div>
    %s
    <label for="code">Enter the 6-digit pairing code shown in Aibrows</label>
    <input id="code" name="pairing_code" type="text" inputmode="numeric" maxlength="6" pattern="[0-9]{6}" autocomplete="one-time-code" required autofocus>
    <input type="hidden" name="client_id" value="%s">
    <input type="hidden" name="redirect_uri" value="%s">
    <input type="hidden" name="state" value="%s">
    <input type="hidden" name="scope" value="%s">
    <input type="hidden" name="code_challenge" value="%s">
    <input type="hidden" name="code_challenge_method" value="%s">
    <button type="submit">Approve and connect</button>
  </form>
</body>
</html>`,
		html.EscapeString(clientName),
		html.EscapeString(scope),
		errBlock,
		html.EscapeString(clientID),
		html.EscapeString(redirectURI),
		html.EscapeString(state),
		html.EscapeString(scope),
		html.EscapeString(challenge),
		html.EscapeString(method),
	)
}

func randomHex(nBytes int) string {
	b := make([]byte, nBytes)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
