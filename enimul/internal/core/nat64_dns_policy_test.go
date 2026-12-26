package core

import (
	"net"
	"testing"

	"github.com/miekg/dns"
)

// stubDualStackDNS answers every question with both families: A queries
// get a fixed IPv4, AAAA queries get a native Meta-style IPv6. It
// simulates the real upstream for Meta domains on a dual-stack network,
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

	for _, mode := range []DNSMode{DNSModePreferIPv4, DNSModePreferIPv6, DNSModeIPv6Only} {
		p := &Policy{Nat64Prefix: nat64TestPrefix, DNSMode: mode}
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

	p := &Policy{Nat64Prefix: nat64TestPrefix, DNSMode: DNSModePreferIPv4}
	got, err := planNat64(testLogger, "aaaaonly.meta.example", p)
	if err == nil {
		t.Fatalf("AAAA-only domain under NAT64 must fail closed, got target %q", got)
	}
	if got != "" {
		t.Fatalf("planNat64 must not return a target on failure, got %q", got)
	}
}

// TestPlanRequestNat64DomainNeverTargetsNativeAAAA exercises the full
// PlanRequest path with a nat64_prefix rule whose dns_mode prefers IPv6
// while the upstream serves native AAAA — the exact dual-stack Meta
// scenario. The plan must carry the synthesized NAT64 address.
func TestPlanRequestNat64DomainNeverTargetsNativeAAAA(t *testing.T) {
	withDialPlanFixtures(t)
	stubDualStackDNS()
	domainMatcher.Add("nat64.example", &Policy{
		Mode:        ModeTLSRF,
		Nat64Prefix: nat64TestPrefix,
		DNSMode:     DNSModePreferIPv6,
		Host:        unsetString,
		MapTo:       unsetString,
		Port:        unsetInt,
	})

	plan, err := PlanRequest(RequestContext{Host: "nat64.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest must succeed for a NAT64 domain despite native AAAA: %v", err)
	}
	if plan.TargetHost != nat64TestMapped {
		t.Fatalf("TargetHost = %q, want NAT64-synthesized %q", plan.TargetHost, nat64TestMapped)
	}
	if plan.Policy.Nat64Prefix != nat64TestPrefix {
		t.Fatalf("plan lost nat64_prefix: %q", plan.Policy.Nat64Prefix)
	}
}

func TestPlanRequestNat64InheritOverrideAndExplicitDisable(t *testing.T) {
	cases := []struct {
		name       string
		rulePrefix string
		wantPrefix string
		wantTarget string
	}{
		{
			name:       "inherit default",
			wantPrefix: nat64TestPrefix,
			wantTarget: "2001:67c:2960:6464::c000:201",
		},
		{
			name:       "rule override",
			rulePrefix: "64:ff9b::/96",
			wantPrefix: "64:ff9b::/96",
			wantTarget: "64:ff9b::c000:201",
		},
		{
			name:       "explicit disable",
			rulePrefix: "off",
			wantPrefix: "off",
			wantTarget: "192.0.2.1",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			withDialPlanFixtures(t)
			defaultPolicy.Nat64Prefix = nat64TestPrefix
			ipMatcher.Insert("192.0.2.1/32", &Policy{
				Mode:        ModeDirect,
				Nat64Prefix: tc.rulePrefix,
				Host:        unsetString,
				MapTo:       unsetString,
				Port:        unsetInt,
			})

			plan, err := PlanRequest(RequestContext{Host: "192.0.2.1", Port: 443}, testLogger)
			if err != nil {
				t.Fatalf("PlanRequest failed: %v", err)
			}
			if plan.TargetHost != tc.wantTarget {
				t.Fatalf("TargetHost = %q, want %q", plan.TargetHost, tc.wantTarget)
			}
			if plan.Policy.Nat64Prefix != tc.wantPrefix {
				t.Fatalf("merged nat64_prefix = %q, want %q", plan.Policy.Nat64Prefix, tc.wantPrefix)
			}
		})
	}
}

// TestPlanRequestNativeAAAALiteralFailsClosedUnderNAT64IPPolicy documents
// the IP-literal path: a native AAAA matched by an ip_policies rule that
// carries nat64_prefix must be rejected (fail closed) instead of being
// dialed directly and bypassing the NAT64 egress. Browsers then fall
// back to the A record via Happy Eyeballs, which is NAT64-mapped.
func TestPlanRequestNativeAAAALiteralFailsClosedUnderNAT64IPPolicy(t *testing.T) {
	withDialPlanFixtures(t)
	ipv6Matcher.Insert("2a03:2880::/32", &Policy{
		Nat64Prefix: nat64TestPrefix,
		Host:        unsetString,
		MapTo:       unsetString,
		Port:        unsetInt,
	})

	_, err := PlanRequest(RequestContext{Host: "2a03:2880:1::1", Port: 443}, testLogger)
	if err == nil {
		t.Fatal("native AAAA literal under a NAT64 ip_policy must fail closed, not bypass NAT64")
	}
}
