package core

import (
	"net"
	"testing"

	"github.com/lzpls/enimul/internal/addrtrie"
	"github.com/miekg/dns"
)

var testLogger = newLogger("[test] ")

func withDialPlanFixtures(t *testing.T) {
	t.Helper()
	origDomainMatcher := domainMatcher.Load()
	origHostsMatcher := hostsMatcher.Load()
	origIPMatcher := ipMatcher.Load()
	origIPv6Matcher := ipv6Matcher.Load()
	origDefaultPolicy := defaultPolicy
	origGFWMatcher := gfwDomainMatcher.Load()
	origGFWBypass := gfwBypassMatcher.Load()
	origV4 := defaultFakeIPv4Store
	origV6 := defaultFakeIPv6Store
	origExchange := dnsExchange
	t.Cleanup(func() {
		domainMatcher.Store(origDomainMatcher)
		hostsMatcher.Store(origHostsMatcher)
		ipMatcher.Store(origIPMatcher)
		ipv6Matcher.Store(origIPv6Matcher)
		defaultPolicy = origDefaultPolicy
		gfwDomainMatcher.Store(origGFWMatcher)
		gfwBypassMatcher.Store(origGFWBypass)
		defaultFakeIPv4Store = origV4
		defaultFakeIPv6Store = origV6
		dnsExchange = origExchange
	})

	domainMatcher.Store(addrtrie.NewDomainMatcher[*Policy]())
	hostsMatcher.Store(addrtrie.NewDomainMatcher[string]())
	ipMatcher.Store(addrtrie.NewIPv4Trie[*Policy]())
	ipv6Matcher.Store(addrtrie.NewIPv6Trie[*Policy]())
	gfwDomainMatcher.Store(addrtrie.NewDomainMatcher[struct{}]())
	gfwBypassMatcher.Store(addrtrie.NewDomainMatcher[struct{}]())
	defaultFakeIPv4Store = mustNewFakeIPStore(fakeIPv4CIDR)
	defaultFakeIPv6Store = mustNewFakeIPStore(fakeIPv6CIDR)
	defaultPolicy = Policy{Mode: ModeDirect, DNSMode: DNSModeDefault, Host: unsetString, MapTo: unsetString, Port: unsetInt}
}

func stubDNSExchangeA(ip net.IP) {
	dnsExchange = func(req *dns.Msg) (*dns.Msg, error) {
		resp := new(dns.Msg)
		resp.SetReply(req)
		if len(req.Question) == 1 && req.Question[0].Qtype == dns.TypeA {
			resp.Answer = []dns.RR{&dns.A{
				Hdr: dns.RR_Header{Name: req.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60},
				A:   ip,
			}}
		}
		return resp, nil
	}
}

// TestPlanRequestPreserveDomainTargetWithoutHostsEntry exercises exactly the
// spot flagged as highest-risk during the port: genPolicy's
// domainNotFound=true return comes with a nil *Policy and an empty dstHost
// (it deliberately stops short of resolving), which is NOT the same shape
// as lumine's old PreserveDomainTarget behavior (which always kept the
// original domain as dstHost). PlanRequest must special-case this itself.
func TestPlanRequestPreserveDomainTargetWithoutHostsEntry(t *testing.T) {
	withDialPlanFixtures(t)

	plan, err := PlanRequest(RequestContext{
		Source:           RequestSourceHTTP,
		Host:             "connect.example.com",
		Port:             443,
		DomainTargetMode: PreserveDomainTarget,
	}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.Blocked {
		t.Fatal("expected plan not to be blocked")
	}
	if plan.TargetHost != "connect.example.com" {
		t.Fatalf("expected target host to fall back to the origin domain, got %q", plan.TargetHost)
	}
	if plan.TargetAddress() != "connect.example.com:443" {
		t.Fatalf("unexpected target address: %s", plan.TargetAddress())
	}
}

func TestPlanRequestAppliesGFWFallbackForUnmatchedListedDomain(t *testing.T) {
	withDialPlanFixtures(t)
	gfwDomainMatcher.Load().Add("*blocked.example", struct{}{})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 50))

	plan, err := PlanRequest(RequestContext{Host: "blocked.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if !plan.MatchedDomain {
		t.Fatal("expected GFW-list match to count as MatchedDomain")
	}
	if plan.Policy.Mode != ModeTLSRF {
		t.Fatalf("expected gfwFallbackPolicy mode tls-rf, got %s", plan.Policy.Mode)
	}
}

func TestPlanRequestAppliesPlainFallbackForUnlistedDomain(t *testing.T) {
	withDialPlanFixtures(t)
	stubDNSExchangeA(net.IPv4(203, 0, 113, 51))

	plan, err := PlanRequest(RequestContext{Host: "plain.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.MatchedDomain {
		t.Fatal("expected an unlisted domain to not count as MatchedDomain")
	}
	if plan.Policy.Mode != ModeRaw {
		t.Fatalf("expected plainFallbackPolicy mode raw, got %s", plan.Policy.Mode)
	}
}

// RuleMatched is the learning gate: a user-rule hit must set it,
// the GFW-list fallback synthesis must not (even though the
// fallback also flips MatchedDomain), and plain fallback neither.
func TestPlanRequestRuleMatched(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("rule.example", &Policy{Mode: ModeDirect, Host: unsetString, MapTo: unsetString, Port: unsetInt})
	gfwDomainMatcher.Load().Add("*blocked.example", struct{}{})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 60))

	plan, err := PlanRequest(RequestContext{Host: "rule.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest(rule.example) returned error: %v", err)
	}
	if !plan.RuleMatched {
		t.Error("user domain rule hit must set RuleMatched")
	}

	plan, err = PlanRequest(RequestContext{Host: "blocked.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest(blocked.example) returned error: %v", err)
	}
	if !plan.MatchedDomain {
		t.Error("GFW fallback should still count as MatchedDomain")
	}
	if plan.RuleMatched {
		t.Error("GFW fallback synthesis must not set RuleMatched")
	}

	plan, err = PlanRequest(RequestContext{Host: "plain.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest(plain.example) returned error: %v", err)
	}
	if plan.RuleMatched {
		t.Error("unmatched domain must not set RuleMatched")
	}
}

func TestPlanRequestExplicitDomainRuleSkipsFallback(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("rule.example", &Policy{Mode: ModeDirect, Host: unsetString, MapTo: unsetString, Port: unsetInt})
	gfwDomainMatcher.Load().Add("*rule.example", struct{}{}) // also GFW-listed; explicit rule must win
	stubDNSExchangeA(net.IPv4(203, 0, 113, 52))

	plan, err := PlanRequest(RequestContext{Host: "rule.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if !plan.MatchedDomain {
		t.Fatal("expected explicit domain_policies match")
	}
	if plan.Policy.Mode != ModeDirect {
		t.Fatalf("expected explicit rule's mode (direct) to win over GFW fallback, got %s", plan.Policy.Mode)
	}
}

// TestPlanRequestBlockedDomainDoesNotPanic guards against a nil-pointer
// dereference: genPolicy returns a nil *Policy whenever blocked=true, and
// naively dereferencing it (e.g. for MatchedDomain/MatchedIP bookkeeping)
// would crash the mobile proxy on every single blocked connection.
func TestPlanRequestBlockedDomainDoesNotPanic(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("blocked-rule.example", &Policy{Mode: ModeBlock, Host: unsetString, MapTo: unsetString, Port: unsetInt})

	plan, err := PlanRequest(RequestContext{Host: "blocked-rule.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if !plan.Blocked {
		t.Fatal("expected plan to be blocked")
	}
}

func TestPlanRequestDirectIPTargetMatchesIPPolicy(t *testing.T) {
	withDialPlanFixtures(t)
	ipMatcher.Load().Insert("203.0.113.0/24", &Policy{Mode: ModeDirect, Host: unsetString, MapTo: unsetString, Port: unsetInt})

	plan, err := PlanRequest(RequestContext{Host: "203.0.113.9", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if !plan.MatchedIP {
		t.Fatal("expected ip_policies match for a direct IP target")
	}
	if plan.TargetHost != "203.0.113.9" {
		t.Fatalf("unexpected target host: %s", plan.TargetHost)
	}
}

func TestPlanRequestRecoversFakeIPToDomain(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("app.example", &Policy{Mode: ModeDirect, Host: unsetString, MapTo: unsetString, Port: unsetInt})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 60))

	fakeIP, err := defaultFakeIPv4Store.Allocate("app.example", 0)
	if err != nil {
		t.Fatalf("allocate fake ip: %v", err)
	}

	plan, err := PlanRequest(RequestContext{
		Source: RequestSourceMobile,
		Host:   fakeIP,
		Port:   443,
	}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.RecoveredDomain != "app.example" {
		t.Fatalf("expected recovered domain app.example, got %q", plan.RecoveredDomain)
	}
	if !plan.MatchedDomain {
		t.Fatal("expected the recovered domain's explicit rule to be reflected in MatchedDomain")
	}
}

func TestPlanAddressIsShorthandForPlanRequest(t *testing.T) {
	withDialPlanFixtures(t)
	stubDNSExchangeA(net.IPv4(203, 0, 113, 53))

	plan, err := PlanAddress("plain.example", testLogger)
	if err != nil {
		t.Fatalf("PlanAddress returned error: %v", err)
	}
	if plan.OriginHost != "plain.example" {
		t.Fatalf("unexpected origin host: %s", plan.OriginHost)
	}
}

// A comma-separated host pin ("ip1,ip2") is a failover list: the plan
// target stays the first entry (legacy single-value consumers dial
// it), and TargetCandidates carries the whole list in order for the
// dial loop, mirroring NAT64 pool failover.
func TestPlanRequestPinnedHostListCandidates(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("relay.example", &Policy{
		Mode: ModeDirect, Host: "203.0.113.1,203.0.113.2", MapTo: unsetString, Port: unsetInt,
	})

	plan, err := PlanRequest(RequestContext{
		Source: RequestSourceMobile,
		Host:   "relay.example",
		Port:   443,
	}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if !plan.RuleMatched {
		t.Error("RuleMatched = false, want true for an explicit pinned rule")
	}
	if plan.TargetHost != "203.0.113.1" {
		t.Errorf("TargetHost = %q, want first pin entry 203.0.113.1", plan.TargetHost)
	}
	want := []string{"203.0.113.1:443", "203.0.113.2:443"}
	if len(plan.TargetCandidates) != len(want) {
		t.Fatalf("TargetCandidates = %v, want %v", plan.TargetCandidates, want)
	}
	for i := range want {
		if plan.TargetCandidates[i] != want[i] {
			t.Errorf("TargetCandidates[%d] = %q, want %q", i, plan.TargetCandidates[i], want[i])
		}
	}
}

func TestSplitHostList(t *testing.T) {
	cases := []struct {
		in   string
		want []string
	}{
		{"8.137.102.117", []string{"8.137.102.117"}},
		{"8.137.102.117,47.102.115.14", []string{"8.137.102.117", "47.102.115.14"}},
		{"8.137.102.117, 47.102.115.14 ", []string{"8.137.102.117", "47.102.115.14"}},
		{"self", []string{"self"}},
		{"", []string{""}},
	}
	for _, tc := range cases {
		got := splitHostList(tc.in)
		if len(got) != len(tc.want) {
			t.Fatalf("splitHostList(%q) = %v, want %v", tc.in, got, tc.want)
		}
		for i := range got {
			if got[i] != tc.want[i] {
				t.Errorf("splitHostList(%q)[%d] = %q, want %q", tc.in, i, got[i], tc.want[i])
			}
		}
		if firstHostEntry(tc.in) != tc.want[0] {
			t.Errorf("firstHostEntry(%q) = %q, want %q", tc.in, firstHostEntry(tc.in), tc.want[0])
		}
	}
}
