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

func TestIPv6AdmissionCannotRotateAddressesWithinPrefix(t *testing.T) {
	g := New(nil, nil, nil, nil, nil, nil)
	g.MaxConns = 4
	g.MaxPerIP = 2
	if !g.reserve("2001:db8:abcd:1::1") || !g.reserve("2001:db8:abcd:1::2") {
		t.Fatal("two first connections should fit")
	}
	if g.reserve("2001:db8:abcd:1::3") {
		t.Fatal("IPv6 source rotated within the same /64 to bypass admission")
	}
	if !g.reserve("2001:db8:abcd:2::1") {
		t.Fatal("a distinct IPv6 prefix should have its own budget")
	}
	g.release("2001:db8:abcd:1::1")
	g.release("2001:db8:abcd:1::2")
	g.release("2001:db8:abcd:2::1")
	if g.active.Load() != 0 || len(g.perIP) != 0 {
		t.Fatal("IPv6 prefix admission counters leaked")
	}
}
