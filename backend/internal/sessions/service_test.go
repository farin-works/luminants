package sessions

import (
	"bytes"
	"testing"
)

func TestGeneratedTokensAreDistinctAndHashable(t *testing.T) {
	a, h, e := generate()
	if e != nil {
		t.Fatal(e)
	}
	b, j, e := generate()
	if e != nil {
		t.Fatal(e)
	}
	if a == b || bytes.Equal(h, j) || !valid(a) || !valid(b) || len(h) != 32 || !bytes.Equal(h, digest(a)) {
		t.Fatal("invalid session token generation")
	}
	if valid("invalid") {
		t.Fatal("accepted malformed token")
	}
}
