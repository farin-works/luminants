package transport

import (
	"github.com/farin-works/luminants/backend/internal/config"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestStrictBoundedDecode(t *testing.T) {
	for _, tc := range []struct {
		body   string
		status int
		ok     bool
	}{
		{`{"name":"ok"}`, 200, true}, {`{"name":"ok","extra":true}`, 400, false}, {`{"name":"ok"} {}`, 400, false}, {`{"name":"` + strings.Repeat("a", 17000) + `"}`, 413, false},
	} {
		r := httptest.NewRequest("POST", "/", strings.NewReader(tc.body))
		w := httptest.NewRecorder()
		var v struct {
			Name string `json:"name"`
		}
		if got := Decode(w, r, &v); got != tc.ok || w.Code != tc.status {
			t.Fatalf("decode: %t %d, want %t %d", got, w.Code, tc.ok, tc.status)
		}
	}
}
func TestProductionMetrics(t *testing.T) {
	h := &Handler{Config: config.Config{AppEnv: "production"}}
	r := httptest.NewRequest("GET", "/metrics", nil)
	w := httptest.NewRecorder()
	h.metrics(w, r)
	if w.Code != 404 {
		t.Fatal(w.Code)
	}
	h.Config.MetricsToken = "synthetic-metrics-only-test"
	w = httptest.NewRecorder()
	h.metrics(w, r)
	if w.Code != 401 {
		t.Fatal(w.Code)
	}
	r.Header.Set("Authorization", "Bearer "+h.Config.MetricsToken)
	w = httptest.NewRecorder()
	h.metrics(w, r)
	if w.Code != 200 {
		t.Fatal(w.Code)
	}
}

func TestDevEndpointRejectsExternalAndWrongCredential(t *testing.T) {
	dev := &DevAPI{Token: "distinct-operator-development-token-012345"}
	handler := dev.authorize(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	for _, tc := range []struct {
		addr, token string
		want        int
	}{
		{"192.168.0.3:42000", dev.Token, 403},
		{"127.0.0.1:42000", "", 401},
		{"127.0.0.1:42000", "wrong", 401},
		{"127.0.0.1:42000", dev.Token, 204},
	} {
		req := httptest.NewRequest("POST", "/v1/test-bots", nil)
		req.RemoteAddr = tc.addr
		req.Header.Set("Authorization", "Bearer "+tc.token)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != tc.want {
			t.Fatalf("%s: %d want %d", tc.addr, rec.Code, tc.want)
		}
	}
}
func FuzzDecode(f *testing.F) {
	f.Add(`{"name":"ok"}`)
	f.Add(`null`)
	f.Fuzz(func(t *testing.T, s string) {
		if len(s) > 20000 {
			return
		}
		r := httptest.NewRequest("POST", "/", strings.NewReader(s))
		w := httptest.NewRecorder()
		var v struct {
			Name string `json:"name"`
		}
		_ = Decode(w, r, &v)
	})
}
