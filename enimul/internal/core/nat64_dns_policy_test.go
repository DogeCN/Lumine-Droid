package core

import (
	"net"
	"testing"

	"github.com/miekg/dns"
)

// stubDualStackDNS answers every question with both families: A queries
// get a fixed IPv4, AAAA queries get a native IPv6. It simulates
// the real upstream on a dual-stack network,
// where a non-forced resolver can hand back native AAAA records.
func stubDualStackDNS() {
	dnsExchange = func(req *dns.Msg) (*dns.Msg, error) {
		resp := new(dns.Msg)
		resp.SetReply(req)
		if len(req.Question) != 1 {
			return resp, nil
		}
		q := req.Question[0]
		switch q.Qtype {
		case dns.TypeA:
			resp.Answer = append(resp.Answer, &dns.A{
				Hdr: dns.RR_Header{Name: q.Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60},
				A:   net.IPv4(203, 0, 113, 70),
			})
		case dns.TypeAAAA:
			resp.Answer = append(resp.Answer, &dns.AAAA{
				Hdr:  dns.RR_Header{Name: q.Name, Rrtype: dns.TypeAAAA, Class: dns.ClassINET, Ttl: 60},
				AAAA: net.ParseIP("2a03:2880:1::1"),
			})
		}
		return resp, nil
	}
}

const (
	nat64TestPrefix = "2001:67c:2960:6464::"
	// 203.0.113.70 synthesized under nat64TestPrefix.
	nat64TestMapped = "2001:67c:2960:6464::cb00:7146"
)

// TestPlanNat64AlwaysSynthesizesFromARecords guards the core invariant of
// NAT64 mode: even when the policy's dns_mode prefers IPv6 (or the
// upstream would answer AAAA), planNat64 must resolve A-only and map the
// IPv4 result — never return a native AAAA address and never fail with
// "native IPv6 excluded".
func TestPlanNat64AlwaysSynthesizesFromARecords(t *testing.T) {
	withDialPlanFixtures(t)
	stubDualStackDNS()
	setNAT64Nodes([]NAT64Node{{Name: "test", Prefix: nat64TestPrefix}})
	defer setNAT64Nodes(nil)

	for _, mode := range []DNSMode{DNSModePreferIPv4, DNSModePreferIPv6, DNSModeIPv6Only} {
		p := &Policy{NAT64: BoolTrue, DNSMode: mode}
		got, err := planNat64(testLogger, "graph.meta.example", p)
		if err != nil {
			t.Fatalf("dns_mode=%s: planNat64 returned error: %v", mode, err)
		}
		if got != nat64TestMapped {
			t.Fatalf("dns_mode=%s: planNat64 = %q, want %q (A-record NAT64 synthesis)", mode, got, nat64TestMapped)
		}
	}
}

// TestPlanNat64NeverReturnsNativeAAAAWhenARecordMissing pins the
// fail-closed behavior for AAAA-only domains under a NAT64 policy: the
// resolver must not fall back to AAAA, so the dial errors instead of
// leaking a native IPv6 target.
func TestPlanNat64NeverReturnsNativeAAAAWhenARecordMissing(t *testing.T) {
	withDialPlanFixtures(t)
	setNAT64Nodes([]NAT64Node{{Name: "test", Prefix: nat64TestPrefix}})
	defer setNAT64Nodes(nil)
	dnsExchange = func(req *dns.Msg) (*dns.Msg, error) {
		resp := new(dns.Msg)
		resp.SetReply(req)
		if len(req.Question) == 1 && req.Question[0].Qtype == dns.TypeAAAA {
			resp.Answer = append(resp.Answer, &dns.AAAA{
				Hdr:  dns.RR_Header{Name: req.Question[0].Name, Rrtype: dns.TypeAAAA, Class: dns.ClassINET, Ttl: 60},
				AAAA: net.ParseIP("2a03:2880:1::1"),
			})
		}
		// A queries get an empty (NODATA) answer.
		return resp, nil
	}

	p := &Policy{NAT64: BoolTrue, DNSMode: DNSModePreferIPv4}
	got, err := planNat64(testLogger, "aaaaonly.meta.example", p)
	if err == nil {
		t.Fatalf("AAAA-only domain under NAT64 must fail closed, got target %q", got)
	}
	if got != "" {
		t.Fatalf("planNat64 must not return a target on failure, got %q", got)
	}
}

// TestPlanRequestNat64DomainNeverTargetsNativeAAAA exercises the full
// PlanRequest path with a NAT64-opted rule whose dns_mode prefers IPv6
// while the upstream serves native AAAA — the dual-stack scenario.
// The plan must carry the synthesized NAT64 address.
func TestPlanRequestNat64DomainNeverTargetsNativeAAAA(t *testing.T) {
	withDialPlanFixtures(t)
	stubDualStackDNS()
	setNAT64Nodes([]NAT64Node{{Name: "test", Prefix: nat64TestPrefix}})
	defer setNAT64Nodes(nil)
	domainMatcher.Load().Add("nat64.example", &Policy{
		Mode:    ModeTLSRF,
		NAT64:   BoolTrue,
		DNSMode: DNSModePreferIPv6,
		Host:    unsetString,
		MapTo:   unsetString,
		Port:    unsetInt,
	})

	plan, err := PlanRequest(RequestContext{Host: "nat64.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest must succeed for a NAT64 domain despite native AAAA: %v", err)
	}
	if plan.TargetHost != nat64TestMapped {
		t.Fatalf("TargetHost = %q, want NAT64-synthesized %q", plan.TargetHost, nat64TestMapped)
	}
	if !plan.Policy.NAT64.IsTrue() {
		t.Fatalf("plan lost NAT64 opt-in: %v", plan.Policy.NAT64)
	}
	if len(plan.NAT64Prefixes) == 0 || plan.NAT64Prefixes[0] != nat64TestPrefix+"/96" {
		t.Fatalf("plan must carry the pool prefix, got %v", plan.NAT64Prefixes)
	}
}

// TestPlanRequestNativeAAAALiteralFailsClosedUnderNAT64IPPolicy documents
// the IP-literal path: a native AAAA matched by an ip_policies rule that
// opts into NAT64 must be rejected (fail closed) instead of being
// dialed directly and bypassing the NAT64 egress. Browsers then fall
// back to the A record via Happy Eyeballs, which is NAT64-mapped.
func TestPlanRequestNativeAAAALiteralFailsClosedUnderNAT64IPPolicy(t *testing.T) {
	withDialPlanFixtures(t)
	setNAT64Nodes([]NAT64Node{{Name: "test", Prefix: nat64TestPrefix}})
	defer setNAT64Nodes(nil)
	ipv6Matcher.Load().Insert("2a03:2880::/32", &Policy{
		NAT64: BoolTrue,
		Host:  unsetString,
		MapTo: unsetString,
		Port:  unsetInt,
	})

	_, err := PlanRequest(RequestContext{Host: "2a03:2880:1::1", Port: 443}, testLogger)
	if err == nil {
		t.Fatal("native AAAA literal under a NAT64 ip_policy must fail closed, not bypass NAT64")
	}
}
