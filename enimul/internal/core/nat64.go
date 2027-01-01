package core

import (
	"fmt"
	"math/rand"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	E "github.com/lzpls/enimul/internal/errors"
	"github.com/lzpls/enimul/internal/log"
)

// parseNAT64Prefix validates the /96 layout required by mapNAT64Addr.
func parseNAT64Prefix(prefix string) (netip.Prefix, error) {
	prefix = strings.TrimSpace(prefix)
	if !strings.Contains(prefix, "/") {
		prefix += "/96"
	}
	p, err := netip.ParsePrefix(prefix)
	if err != nil || !p.Addr().Is6() || p.Addr().Is4In6() || p.Bits() != 96 || p != p.Masked() {
		return netip.Prefix{}, fmt.Errorf("invalid NAT64 /96 prefix %q", prefix)
	}
	return p, nil
}

func mapNAT64Addr(ipStr string, prefix string) (string, bool) {
	if strings.TrimSpace(prefix) == "" {
		return ipStr, true
	}
	p, err := parseNAT64Prefix(prefix)
	if err != nil {
		return ipStr, false
	}
	parsedIP := net.ParseIP(ipStr)
	if parsedIP == nil {
		return ipStr, true
	}
	ipv4 := parsedIP.To4()
	if ipv4 == nil {
		return ipStr, false
	}
	mapped := p.Addr().As16()
	copy(mapped[12:], ipv4)
	return netip.AddrFrom16(mapped).String(), true
}

// NAT64MapAddress exposes the same strict /96 mapping used by the live
// node pool to mobile diagnostics. The canonical prefix is returned so a
// probe result can be fed back into ReportNAT64DialResult.
func NAT64MapAddress(ipStr, prefix string) (mapped, canonical string, err error) {
	p, err := parseNAT64Prefix(prefix)
	if err != nil {
		return "", "", err
	}
	canonical = p.String()
	mapped, ok := mapNAT64Addr(ipStr, canonical)
	if !ok || mapped == ipStr {
		return "", "", fmt.Errorf("IPv4 address %q cannot be mapped through %s", ipStr, canonical)
	}
	return mapped, canonical, nil
}

// --- Global NAT64 node pool ---
//
// The pool is configured once (Config.NAT64Nodes) and shared by every rule
// that opts into NAT64. Nodes are tried in configured order; repeated dial
// failures put a node into cooldown so subsequent plans (and UDP, which has
// no handshake to fail over on) start from a healthy node. A successful
// dial clears the node's failure count.

const (
	nat64FailureThreshold = 2
	nat64Cooldown         = 60 * time.Second
)

type nat64NodeState struct {
	prefix        string // canonical /96 form, from parseNAT64Prefix
	failures      int
	cooldownUntil time.Time
}

var (
	nat64PoolMu sync.Mutex
	nat64Pool   []nat64NodeState
	// nat64FailoverEnabled: true (default) = try candidates in
	// order; false = first candidate only.
	nat64FailoverEnabled = true
	// nat64LoadBalanceEnabled shuffles the candidate order first.
	nat64LoadBalanceEnabled = false
)

// setNAT64FailoverEnabled installs the dns.nat64_enabled gate (nil = on).
func setNAT64FailoverEnabled(enabled *bool) {
	nat64PoolMu.Lock()
	nat64FailoverEnabled = enabled == nil || *enabled
	nat64PoolMu.Unlock()
}

// setNAT64LoadBalanceEnabled installs the dns.nat64_load_balance gate.
func setNAT64LoadBalanceEnabled(enabled *bool) {
	nat64PoolMu.Lock()
	nat64LoadBalanceEnabled = enabled != nil && *enabled
	nat64PoolMu.Unlock()
}

// setNAT64Nodes installs the configured pool. Invalid prefixes are dropped
// (and logged) and duplicates are removed, preserving configured order.
func setNAT64Nodes(nodes []NAT64Node) {
	pool := make([]nat64NodeState, 0, len(nodes))
	seen := make(map[string]struct{}, len(nodes))
	for _, n := range nodes {
		p, err := parseNAT64Prefix(n.Prefix)
		if err != nil {
			newLogger("[nat64] ").Warn("dropping invalid NAT64 node ", n.Prefix, ": ", err)
			continue
		}
		canonical := p.String()
		if _, dup := seen[canonical]; dup {
			continue
		}
		seen[canonical] = struct{}{}
		pool = append(pool, nat64NodeState{prefix: canonical})
	}
	nat64PoolMu.Lock()
	nat64Pool = pool
	nat64PoolMu.Unlock()
}

// resetNAT64Health clears failure counters and cooldowns; called on network
// change, where a node's failures may have been caused by the old network.
func resetNAT64Health() {
	nat64PoolMu.Lock()
	for i := range nat64Pool {
		nat64Pool[i].failures = 0
		nat64Pool[i].cooldownUntil = time.Time{}
	}
	nat64PoolMu.Unlock()
}

// orderedNAT64Prefixes returns pool prefixes with healthy nodes first (in
// configured order), followed by nodes still in cooldown.
func orderedNAT64Prefixes() []string {
	nat64PoolMu.Lock()
	defer nat64PoolMu.Unlock()
	now := time.Now()
	out := make([]string, 0, len(nat64Pool))
	for i := range nat64Pool {
		if !now.Before(nat64Pool[i].cooldownUntil) {
			out = append(out, nat64Pool[i].prefix)
		}
	}
	for i := range nat64Pool {
		if now.Before(nat64Pool[i].cooldownUntil) {
			out = append(out, nat64Pool[i].prefix)
		}
	}
	return out
}

// ReportNAT64DialResult records the outcome of a dial through a pool prefix
// so later plans can fail over around unhealthy nodes. Prefixes that are
// not in the pool are ignored. It is called
// from the mobile dial path; safe for concurrent use.
func ReportNAT64DialResult(prefix string, ok bool) {
	p, err := parseNAT64Prefix(prefix)
	if err != nil {
		return
	}
	canonical := p.String()
	nat64PoolMu.Lock()
	defer nat64PoolMu.Unlock()
	for i := range nat64Pool {
		if nat64Pool[i].prefix != canonical {
			continue
		}
		if ok {
			nat64Pool[i].failures = 0
			nat64Pool[i].cooldownUntil = time.Time{}
		} else {
			nat64Pool[i].failures++
			if nat64Pool[i].failures >= nat64FailureThreshold {
				nat64Pool[i].cooldownUntil = time.Now().Add(nat64Cooldown)
			}
		}
		return
	}
}

// isNAT64Enabled reports whether NAT64 synthesis applies to p after
// merging: only an explicit nat64=true (on the rule itself or inherited
// from default_policy) enables it; nat64=false always stays direct.
func isNAT64Enabled(p *Policy) bool {
	return p != nil && p.NAT64.IsTrue()
}

// dnsModeForPolicy returns the DNS resolution mode used for host lookups
// under p. NAT64 synthesis is defined over A records only, so NAT64
// policies always resolve with DNSModeIPv4Only: a dns_mode of
// prefer_ipv6/ipv6_only — or prefer_ipv4's AAAA fallback when the domain
// has no A record — must never surface a native AAAA address, which could
// otherwise bypass the NAT64 egress (or hard-fail the dial in
// mapNAT64Addr).
func dnsModeForPolicy(p *Policy) DNSMode {
	if isNAT64Enabled(p) {
		return DNSModeIPv4Only
	}
	return p.DNSMode
}

// nat64CandidatePrefixes resolves the ordered pool prefixes to try for
// p (healthy nodes first). Policies that did not opt into NAT64 get nil.
func nat64CandidatePrefixes(p *Policy) []string {
	if !isNAT64Enabled(p) {
		return nil
	}
	prefixes := orderedNAT64Prefixes()
	nat64PoolMu.Lock()
	failover := nat64FailoverEnabled
	loadBalance := nat64LoadBalanceEnabled
	nat64PoolMu.Unlock()
	if loadBalance {
		rand.Shuffle(len(prefixes), func(i, j int) {
			prefixes[i], prefixes[j] = prefixes[j], prefixes[i]
		})
	}
	if !failover && len(prefixes) > 1 {
		prefixes = prefixes[:1]
	}
	return prefixes
}

func resolveForNAT64(logger log.Logger, host string, p *Policy) (string, error) {
	if net.ParseIP(host) != nil {
		return host, nil
	}
	ip, cached, err := dnsResolve(host, dnsModeForPolicy(p), p.DNSCacheTTL)
	if err != nil {
		return "", E.WithStr("nat64 resolve "+host, err)
	}
	if cached {
		logger.Info("DNS (cached): ", host, " -> ", ip)
	} else {
		logger.Info("DNS: ", host, " -> ", ip)
	}
	return ip, nil
}

// planNat64Candidates resolves host (A-only under NAT64) and synthesizes
// one IPv6 target per candidate prefix, in failover order. When NAT64 is
// requested but no prefix is available (empty pool), it falls back to the resolved IPv4 address (direct dial).
func planNat64Candidates(logger log.Logger, host string, p *Policy) (mapped []string, prefixes []string, err error) {
	prefixes = nat64CandidatePrefixes(p)
	dstHost, err := resolveForNAT64(logger, host, p)
	if err != nil {
		return nil, nil, err
	}
	if len(prefixes) == 0 {
		return []string{dstHost}, prefixes, nil
	}
	mapped = make([]string, 0, len(prefixes))
	used := make([]string, 0, len(prefixes))
	for _, prefix := range prefixes {
		m, ok := mapNAT64Addr(dstHost, prefix)
		if !ok {
			continue
		}
		mapped = append(mapped, m)
		used = append(used, prefix)
		if m != dstHost {
			logger.Info("NAT64: ", dstHost, " -> ", m, " via ", prefix)
		}
	}
	if len(mapped) == 0 {
		return nil, nil, fmt.Errorf("native IPv6 %s excluded under NAT64 mode", dstHost)
	}
	return mapped, used, nil
}

// NAT64SynthesizeFor maps host across the healthy pool in effective
// trial order (health, load-balance shuffle and the failover gate all
// applied), for dialers that reached NAT64 egress by learning rather
// than by policy opt-in. host is an IPv4 literal, or an address a DNS64
// resolver already synthesized under the well-known or a pool prefix,
// whose embedded IPv4 is re-mapped. The returned prefixes parallel
// addrs for ReportNAT64DialResult.
func NAT64SynthesizeFor(host string) (addrs []string, prefixes []string) {
	host = nat64EmbeddedIPv4(host)
	for _, prefix := range nat64CandidatePrefixes(&Policy{NAT64: BoolTrue}) {
		if m, ok := mapNAT64Addr(host, prefix); ok && m != host {
			addrs = append(addrs, m)
			prefixes = append(prefixes, prefix)
		}
	}
	return addrs, prefixes
}

func planNat64(logger log.Logger, host string, p *Policy) (string, error) {
	if !isNAT64Enabled(p) {
		return host, nil
	}
	mapped, _, err := planNat64Candidates(logger, host, p)
	if err != nil {
		return "", err
	}
	return mapped[0], nil
}
