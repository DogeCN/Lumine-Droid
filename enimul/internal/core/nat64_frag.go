package core

import (
	"net/netip"
	"time"
)

// Translated (NAT64) legs reset an unsplit, SNI-bearing ClientHello: on
// device the TCP connect succeeds, the handshake carrying the SNI is reset,
// and a no-SNI handshake to the same synthesized address completes. Every
// TLS flow that egresses through a NAT64 node is therefore record
// fragmented, whatever the rule or default_policy says. The values below
// only apply when nothing configured would split the ClientHello.
const (
	nat64FallbackRecords  = 4
	nat64FallbackSegments = 1
	nat64FallbackInterval = 50 * time.Millisecond
)

// clientHelloFragmented reports whether sendRecords splits the ClientHello
// under p: more than one record, more than one TCP segment, or the oob-ex
// prelude. num_records/num_segs of 0 (absent) and 1 both send it whole.
func clientHelloFragmented(p *Policy) bool {
	return p.NumRecords >= 2 || p.NumSegments >= 2 || p.OOBEx.IsTrue()
}

// NAT64FragmentPolicy returns p prepared for a leg that egresses through a
// NAT64 node: tls-rf, with every fragmentation parameter p leaves unset
// taken from default_policy and, when that still would not split the
// ClientHello, from the built-in defaults. Explicit refusals (block,
// tls-alert) outrank the transport protection and are returned unchanged.
func NAT64FragmentPolicy(p Policy) Policy {
	if p.Mode == ModeBlock || p.Mode == ModeTLSAlert {
		return p
	}
	p.Mode = ModeTLSRF
	def := defaultPolicy
	if p.NumRecords <= 0 {
		p.NumRecords = def.NumRecords
	}
	if p.NumSegments == 0 {
		p.NumSegments = def.NumSegments
	}
	if p.MinorVer.IsUnset() {
		p.MinorVer = def.MinorVer
	}
	if p.OOB.IsUnset() {
		p.OOB = def.OOB
	}
	if p.OOBEx.IsUnset() {
		p.OOBEx = def.OOBEx
	}
	if p.WaitForAck.IsUnset() {
		p.WaitForAck = def.WaitForAck
	}
	if p.SendInterval <= 0 && def.SendInterval > 0 {
		p.SendInterval = def.SendInterval
	}
	if !clientHelloFragmented(&p) {
		p.NumRecords = nat64FallbackRecords
		p.NumSegments = nat64FallbackSegments
		if p.SendInterval <= 0 {
			p.SendInterval = nat64FallbackInterval
		}
	}
	return p
}

// NAT64DefaultFragmentPolicy is the policy a NAT64 leg of a rule-less flow
// is sent with. Diagnostics use it so a probe reflects real egress.
func NAT64DefaultFragmentPolicy() Policy {
	return NAT64FragmentPolicy(*mergePolicies(&defaultPolicy))
}

// nat64WellKnownPrefix is the RFC 6052 prefix DNS64 resolvers synthesize
// AAAA answers under.
var nat64WellKnownPrefix = netip.MustParsePrefix("64:ff9b::/96")

// nat64EmbeddedIPv4 returns the IPv4 address carried by an address
// synthesized under the well-known prefix or any pool node prefix. Every
// other host, including native IPv6, is returned unchanged.
func nat64EmbeddedIPv4(host string) string {
	ip, err := netip.ParseAddr(host)
	if err != nil || !ip.Is6() || ip.Is4In6() {
		return host
	}
	embedded := func(p netip.Prefix) (string, bool) {
		if !p.Contains(ip) {
			return "", false
		}
		b := ip.As16()
		return netip.AddrFrom4([4]byte{b[12], b[13], b[14], b[15]}).String(), true
	}
	if v4, ok := embedded(nat64WellKnownPrefix); ok {
		return v4
	}
	nat64PoolMu.Lock()
	defer nat64PoolMu.Unlock()
	for i := range nat64Pool {
		p, err := netip.ParsePrefix(nat64Pool[i].prefix)
		if err != nil {
			continue
		}
		if v4, ok := embedded(p); ok {
			return v4
		}
	}
	return host
}
