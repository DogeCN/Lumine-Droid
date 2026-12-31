package masque

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"time"

	"golang.zx2c4.com/wireguard/tun/netstack"
)

// TunnelDNSResolver resolves names by querying DNS servers through
// the MASQUE tunnel (never the host resolver, so lookups neither
// leak nor depend on the underlay).
type TunnelDNSResolver struct {
	TunNet   *netstack.Net
	DNSAddrs []netip.Addr
	Timeout  time.Duration
}

// Resolve returns the first address for name from any configured
// server; all servers are queried concurrently.
func (r TunnelDNSResolver) Resolve(ctx context.Context, name string) (net.IP, error) {
	if r.TunNet == nil {
		return nil, fmt.Errorf("masque resolver: no tunnel netstack")
	}
	if len(r.DNSAddrs) == 0 {
		return nil, fmt.Errorf("masque resolver: no DNS servers configured")
	}
	queryCtx := ctx
	var cancel context.CancelFunc
	if r.Timeout > 0 {
		queryCtx, cancel = context.WithTimeout(ctx, r.Timeout)
		defer cancel()
	}

	type result struct {
		ip  net.IP
		err error
	}
	results := make(chan result, len(r.DNSAddrs))
	for _, dnsAddr := range r.DNSAddrs {
		dnsHost := net.JoinHostPort(dnsAddr.String(), "53")
		go func() {
			resolver := &net.Resolver{
				PreferGo: true,
				Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
					return r.TunNet.DialContext(ctx, "udp", dnsHost)
				},
			}
			ips, err := resolver.LookupIP(queryCtx, "ip", name)
			if err == nil && len(ips) > 0 {
				results <- result{ip: ips[0]}
			} else {
				results <- result{err: err}
			}
		}()
	}

	var lastErr error
	for range len(r.DNSAddrs) {
		res := <-results
		if res.err == nil && res.ip != nil {
			return res.ip, nil
		}
		lastErr = res.err
	}
	return nil, fmt.Errorf("masque resolver: all DNS servers failed for %q: %v", name, lastErr)
}
