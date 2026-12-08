package netpolicy

import (
	"net/http/httptest"
	"testing"
)

func TestTrustedProxyBoundary(t *testing.T) {
	proxies, err := ParseTrustedProxies("10.0.0.0/24,192.0.2.10/32")
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ peer, forward, want string }{
		{"198.51.100.1:1234", "203.0.113.1", "198.51.100.1"},
		{"10.0.0.3:1234", "203.0.113.1,198.51.100.2,192.0.2.10", "198.51.100.2"},
		{"10.0.0.3:1234", "garbage", "10.0.0.3"},
		{"[::ffff:198.51.100.1]:1234", "203.0.113.1", "198.51.100.1"},
	} {
		r := httptest.NewRequest("GET", "/", nil)
		r.RemoteAddr = tc.peer
		r.Header.Set("X-Forwarded-For", tc.forward)
		if got := ClientIP(r, proxies); got != tc.want {
			t.Fatalf("got %s, want %s", got, tc.want)
		}
	}
	for _, v := range []string{"0.0.0.0/0", "::/0", "invalid"} {
		if _, err := ParseTrustedProxies(v); err == nil {
			t.Fatalf("accepted %q", v)
		}
	}
}

func FuzzClientIP(f *testing.F) {
	f.Add("198.51.100.2:1234", "127.0.0.1")
	f.Fuzz(func(t *testing.T, peer, forward string) {
		r := httptest.NewRequest("GET", "/", nil)
		r.RemoteAddr = peer
		r.Header.Set("X-Forwarded-For", forward)
		_ = ClientIP(r, nil)
	})
}
