package core

import (
	"net"
	"os"
	"path/filepath"
	"testing"

	"github.com/lzpls/enimul/internal/addrtrie"
)

func TestRuleLabelFollowsMatcherPrecedence(t *testing.T) {
	savedDomain := domainLabelMatcher.Load()
	saved4, saved6 := ipv4LabelMatcher.Load(), ipv6LabelMatcher.Load()
	t.Cleanup(func() {
		domainLabelMatcher.Store(savedDomain)
		ipv4LabelMatcher.Store(saved4)
		ipv6LabelMatcher.Store(saved6)
	})

	dm := addrtrie.NewDomainMatcher[string]()
	for _, p := range []string{"*.example.com", "example.com", "*.sub.example.com"} {
		if err := dm.Add(p, p); err != nil {
			t.Fatal(err)
		}
	}
	domainLabelMatcher.Store(dm)
	v4 := addrtrie.NewIPv4Trie[string]()
	if err := v4.Insert("198.51.100.0/24", "198.51.100.0/24"); err != nil {
		t.Fatal(err)
	}
	ipv4LabelMatcher.Store(v4)
	v6 := addrtrie.NewIPv6Trie[string]()
	if err := v6.Insert("2001:db8::/32", "2001:db8::/32"); err != nil {
		t.Fatal(err)
	}
	ipv6LabelMatcher.Store(v6)

	cases := []struct {
		name string
		plan DialPlan
		want string
	}{
		{"exact beats wildcard", DialPlan{RuleMatched: true, RecoveredDomain: "example.com"}, "example.com"},
		{"wildcard", DialPlan{RuleMatched: true, RecoveredDomain: "www.example.com"}, "*.example.com"},
		{"deepest wildcard", DialPlan{RuleMatched: true, RecoveredDomain: "a.sub.example.com"}, "*.sub.example.com"},
		{"plain domain origin", DialPlan{RuleMatched: true, OriginHost: "www.example.com"}, "*.example.com"},
		{"ipv4 rule", DialPlan{RuleMatched: true, OriginHost: "198.51.100.9"}, "198.51.100.0/24"},
		{"ipv4 rule via target", DialPlan{RuleMatched: true, OriginHost: "10.0.0.1", TargetHost: "198.51.100.77"}, "198.51.100.0/24"},
		{"ipv6 rule", DialPlan{RuleMatched: true, OriginHost: "2001:db8::1"}, "2001:db8::/32"},
		{"no rule matched", DialPlan{RecoveredDomain: "www.example.com"}, ""},
		{"rule without label", DialPlan{RuleMatched: true, RecoveredDomain: "other.example"}, ""},
	}
	for _, tc := range cases {
		if got := RuleLabel(tc.plan); got != tc.want {
			t.Errorf("%s: RuleLabel = %q, want %q", tc.name, got, tc.want)
		}
	}
}

// A hot reload republishes the labels together with the policies, and
// disabled rules never get one.
func TestLoadConfigPublishesRuleLabels(t *testing.T) {
	withLoadConfigFixtures(t)
	path := filepath.Join(t.TempDir(), "config.json")
	body := `{
		"dns": {"upstreams": [{"type": "udp", "addr": "127.0.0.1:53"}]},
		"default_policy": {"mode": "direct"},
		"ip_policies": {
			"198.51.100.0/24;2001:db8::/32": {"mode": "block"},
			"203.0.113.0/24": {"mode": "block", "enabled": false}
		},
		"domain_policies": {
			"*.pixiv.net;pixiv.net": {"mode": "warp"},
			"off.example": {"mode": "block", "enabled": false}
		}
	}`
	if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, _, err := LoadConfig(path); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		plan DialPlan
		want string
	}{
		{DialPlan{RuleMatched: true, RecoveredDomain: "www.pixiv.net"}, "*.pixiv.net"},
		{DialPlan{RuleMatched: true, RecoveredDomain: "pixiv.net"}, "pixiv.net"},
		{DialPlan{RuleMatched: true, OriginHost: "198.51.100.9"}, "198.51.100.0/24"},
		{DialPlan{RuleMatched: true, OriginHost: "2001:db8::5"}, "2001:db8::/32"},
		{DialPlan{RuleMatched: true, RecoveredDomain: "off.example"}, ""},
		{DialPlan{RuleMatched: true, OriginHost: "203.0.113.9"}, ""},
	} {
		if got := RuleLabel(tc.plan); got != tc.want {
			t.Errorf("RuleLabel(%+v) = %q, want %q", tc.plan, got, tc.want)
		}
	}
}

// Fallback tells the built-in list, the plain-domain default and a user
// rule apart; IP-only flows carry none.
func TestPlanRequestReportsFallbackKind(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("rule.example", &Policy{Mode: ModeDirect, Host: unsetString, MapTo: unsetString, Port: unsetInt})
	gfwDomainMatcher.Load().Add("*blocked.example", struct{}{})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 70))

	for _, tc := range []struct {
		host string
		want RouteFallback
	}{
		{"rule.example", FallbackNone},
		{"blocked.example", FallbackGFW},
		{"plain.example", FallbackPlain},
		{"203.0.113.9", FallbackNone},
	} {
		plan, err := PlanRequest(RequestContext{Host: tc.host, Port: 443}, testLogger)
		if err != nil {
			t.Fatalf("PlanRequest(%s): %v", tc.host, err)
		}
		if plan.Fallback != tc.want {
			t.Errorf("%s: Fallback = %d, want %d", tc.host, plan.Fallback, tc.want)
		}
	}
}
