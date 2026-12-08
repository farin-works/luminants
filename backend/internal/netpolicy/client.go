// Package netpolicy provides a single, explicit trusted-proxy boundary.
package netpolicy

import (
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"strings"
)

// ParseTrustedProxies accepts only explicit non-default CIDRs.
func ParseTrustedProxies(value string) ([]netip.Prefix, error) {
	if strings.TrimSpace(value) == "" {
		return nil, nil
	}
	parts := strings.Split(value, ",")
	if len(parts) > 32 {
		return nil, fmt.Errorf("too many trusted proxy CIDRs")
	}
	result := make([]netip.Prefix, 0, len(parts))
	for _, part := range parts {
		p, err := netip.ParsePrefix(strings.TrimSpace(part))
		if err != nil || p.Bits() == 0 || p.Addr().Is4In6() {
			return nil, fmt.Errorf("invalid TRUSTED_PROXY_CIDRS")
		}
		result = append(result, p.Masked())
	}
	return result, nil
}

func trusted(addr netip.Addr, proxies []netip.Prefix) bool {
	for _, p := range proxies {
		if p.Contains(addr) {
			return true
		}
	}
	return false
}

// ClientIP ignores all forwarded headers unless the direct peer is trusted.
// Walk the chain from the trusted right edge; never trust client-supplied
// entries left of the first untrusted hop. Malformed input fails closed.
func ClientIP(r *http.Request, proxies []netip.Prefix) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return "unknown"
	}
	addr = addr.Unmap()
	fallback := addr.String()
	if !trusted(addr, proxies) {
		return fallback
	}
	chain := strings.Split(strings.Join(r.Header.Values("X-Forwarded-For"), ","), ",")
	if len(chain) > 32 {
		return fallback
	}
	for i := len(chain) - 1; i >= 0; i-- {
		hop, err := netip.ParseAddr(strings.TrimSpace(chain[i]))
		if err != nil || hop.Zone() != "" {
			return fallback
		}
		hop = hop.Unmap()
		if !trusted(hop, proxies) {
			return hop.String()
		}
	}
	return fallback
}

// BudgetKey groups IPv6 sources by their commonly routed /64 prefix so a
// client cannot evade admission and rate limits by rotating interface IDs.
// IPv4 sources retain their individual address. This is only a budget key;
// callers requiring the actual client address should use ClientIP.
func BudgetKey(source string) string {
	addr, err := netip.ParseAddr(source)
	if err != nil || addr.Zone() != "" {
		return source
	}
	addr = addr.Unmap()
	if addr.Is6() {
		return netip.PrefixFrom(addr, 64).Masked().String()
	}
	return addr.String()
}
