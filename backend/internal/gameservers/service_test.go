package gameservers

import (
	"bytes"
	"encoding/base64"
	"errors"
	"github.com/google/uuid"
	"testing"
)

func TestCredentialGeneration(t *testing.T) {
	seen := map[string]bool{}
	for range 100 {
		v, e := credential()
		if e != nil {
			t.Fatal(e)
		}
		b, e := base64.RawURLEncoding.DecodeString(v)
		if e != nil || len(b) != 32 || seen[v] {
			t.Fatal("invalid or repeated credential")
		}
		seen[v] = true
		if len(hash(v)) != 32 || bytes.Equal(hash(v), b) || !bytes.Equal(hash(v), hash(v)) {
			t.Fatal("invalid hash")
		}
	}
}
func TestMalformedCredentialRejectedWithoutDatabase(t *testing.T) {
	s := New(nil)
	for _, v := range []string{"", "abc", "invalid!", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"} {
		id, e := s.Authenticate(t.Context(), v)
		if id != uuid.Nil || !errors.Is(e, ErrUnauthorized) {
			t.Fatalf("unexpected result %s %v", id, e)
		}
	}
}
