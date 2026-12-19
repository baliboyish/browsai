//go:build android

package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"net/http"
	"strings"
	"time"

	"tailscale.com/ipn/localapi"
	"tailscale.com/tsweb"
)

// Upstream tsnet excludes ipn/localapi/cert.go on GOOS=android
// (//go:build !ios && !android && !js && !ts_omit_acme), so the localapi
// "cert/" endpoint that tsnet's own GetCertificate/CertPair client calls is
// not registered in Android builds. The result is a 404 from CertPair and a
// TLS internal_error alert on every Funnel/Tailnet-TLS handshake. Register
// the same handlers upstream would (mirroring serveCert/serveCertStatus)
// using the exported Handler.LocalBackend accessor. This file is
// android-only, so there is no duplicate registration on other platforms.
func init() {
	localapi.Register("cert/", func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		if !h.PermitWrite && !h.PermitCert {
			http.Error(w, "cert access denied", http.StatusForbidden)
			return
		}
		domain, ok := strings.CutPrefix(r.URL.Path, "/localapi/v0/cert/")
		if !ok || domain == "" {
			http.Error(w, "internal handler config wired wrong", http.StatusInternalServerError)
			return
		}
		var minValidity time.Duration
		if s := r.URL.Query().Get("min_validity"); s != "" {
			d, err := time.ParseDuration(s)
			if err != nil {
				http.Error(w, fmt.Sprintf("invalid validity parameter: %v", err), http.StatusBadRequest)
				return
			}
			minValidity = d
		}
		pair, err := h.LocalBackend().GetCertPEMWithValidity(r.Context(), domain, minValidity)
		if err != nil {
			if hs, ok := errors.AsType[tsweb.HTTPStatuser](err); ok {
				resp := hs.HTTPStatus()
				maps.Copy(w.Header(), resp.Header)
				http.Error(w, resp.Msg, resp.Code)
				return
			}
			http.Error(w, fmt.Sprint(err), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "text/plain")
		switch r.URL.Query().Get("type") {
		case "", "crt", "cert":
			_, _ = w.Write(pair.CertPEM)
		case "key":
			_, _ = w.Write(pair.KeyPEM)
		case "pair":
			_, _ = w.Write(pair.KeyPEM)
			_, _ = w.Write(pair.CertPEM)
		default:
			http.Error(w, `invalid type; want "cert" (default), "key", or "pair"`, http.StatusBadRequest)
		}
	})

	localapi.Register("cert-status/", func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		if !h.PermitRead {
			http.Error(w, "cert status access denied", http.StatusForbidden)
			return
		}
		domain, ok := strings.CutPrefix(r.URL.Path, "/localapi/v0/cert-status/")
		if !ok || domain == "" {
			http.Error(w, "internal handler config wired wrong", http.StatusInternalServerError)
			return
		}
		info, err := h.LocalBackend().CertStatus(domain)
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(info)
	})
}
