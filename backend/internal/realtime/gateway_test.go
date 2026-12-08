package realtime

import "testing"

func TestAdmissionLimits(t *testing.T) {
	g := New(nil, nil, nil, nil, nil, nil)
	g.MaxConns = 3
	g.MaxPerIP = 2
	for _, tc := range []struct {
		ip   string
		want bool
	}{{"a", true}, {"a", true}, {"a", false}, {"b", true}, {"c", false}} {
		if g.reserve(tc.ip) != tc.want {
			t.Fatal("limits not enforced")
		}
	}
	g.release("a")
	if !g.reserve("c") {
		t.Fatal("released slot not reusable")
	}
	g.release("a")
	g.release("b")
	g.release("c")
	if g.active.Load() != 0 || len(g.perIP) != 0 {
		t.Fatal("admission leak")
	}
	g.Close()
	if g.reserve("a") {
		t.Fatal("admission after shutdown")
	}
}
