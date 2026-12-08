package auth

import (
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestHasJoined(t *testing.T) {
	for _, tc := range []struct {
		name   string
		status int
		body   string
		ok     bool
	}{
		{"verified", 200, `{"id":"123456781234123412341234567890ab","name":"Steve"}`, true},
		{"no proof", 204, "", false},
		{"wrong account", 200, `{"id":"123456781234123412341234567890ab","name":"Alex"}`, false},
		{"invalid uuid", 200, `{"id":"bad","name":"Steve"}`, false},
		{"malformed", 200, `{"id":`, false},
		{"upstream failure", 503, "", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != "GET" || r.URL.Query().Get("username") != "Steve" || r.URL.Query().Get("serverId") != "abc" {
					t.Error("incorrect proof request")
				}
				w.WriteHeader(tc.status)
				_, _ = fmt.Fprint(w, tc.body)
			}))
			t.Cleanup(server.Close)
			profile, err := NewElyClient(server.URL, server.Client()).HasJoined(t.Context(), "Steve", "abc")
			if tc.ok {
				if err != nil || profile.Name != "Steve" {
					t.Fatalf("profile=%+v error=%v", profile, err)
				}
			} else if err == nil {
				t.Fatal("accepted invalid proof")
			} else if tc.status != 503 && !errors.Is(err, ErrProofRejected) {
				t.Fatalf("unexpected error %v", err)
			}
		})
	}
}
