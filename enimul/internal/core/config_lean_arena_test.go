package core

import (
	"encoding/json"
	"net"
	"os"
	"testing"
)

const docsLeanConfigPath = "../../../docs/config_lean.json"

// arenaNAT64Prefix is the NAT64 /96 the arena.ai rules must carry: arena
// actively blocks China-region source addresses (the device's own IPv4
// gets the Cloudflare block page or fails to connect), while the NAT64
// gateway egress is accepted. mode tls-rf (TLS record fragmentation) stays
// on the same rules to survive GFW SNI interference.
const arenaNAT64Prefix = "2001:67c:2960:6464::"

// leanAuditConfig reads only the fields these audits care about from the
// shipped JSON files.
type leanAuditConfig struct {
	BlockUDP443    bool              `json:"block_udp_443"`
	DomainPolicies map[string]Policy `json:"domain_policies"`
	IPPolicies     map[string]Policy `json:"ip_policies"`
}

// TestConfigDefaultArenaAiRulesKeepNAT64Bypass pins the device-verified
// arena.ai setup: NAT64 egress bypasses arena's active blocking of
// China-region IPs (removing it made the site unreachable on device), and
// tls-rf survives GFW SNI resets. cdn.rpnet.cc is a Cloudflare anycast
// optimization domain — the ip_policies redirect only changes which edge
// node is dialed, never the source IP — so that redirect stays too.
func TestConfigDefaultArenaAiRulesKeepNAT64Bypass(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf leanAuditConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}
	for _, key := range []string{"arena.ai", "*.arena.ai"} {
		policy, ok := conf.DomainPolicies[key]
		if !ok {
			t.Fatalf("domain rule %q missing from default config", key)
		}
		if policy.Nat64Prefix != arenaNAT64Prefix {
			t.Errorf("rule %q must keep nat64_prefix %q (NAT64 egress is the verified bypass for arena's China-region block), got %q", key, arenaNAT64Prefix, policy.Nat64Prefix)
		}
		if policy.Mode != ModeTLSRF {
			t.Errorf("rule %q mode = %s, want tls-rf (TLS record fragmentation)", key, policy.Mode)
		}
	}
}

// TestPlanRequestArenaAiRidesNAT64Egress pins the full routing decision
// for arena.ai under the shipped rules: resolve the Cloudflare edge,
// keep the cdn.rpnet.cc optimization redirect, then synthesize the dial
// target through the NAT64 prefix so the connection originates from the
// gateway egress instead of the blocked device address.
func TestPlanRequestArenaAiRidesNAT64Egress(t *testing.T) {
	withDialPlanFixtures(t)
	ipMatcher.Insert("104.16.0.0/13", &Policy{
		Mode:  ModeTLSRF,
		MapTo: "cdn.rpnet.cc",
		Host:  unsetString,
		Port:  unsetInt,
	})
	domainMatcher.Add("arena.ai", &Policy{
		Mode:        ModeTLSRF,
		Nat64Prefix: arenaNAT64Prefix,
		Host:        unsetString,
		MapTo:       unsetString,
		Port:        unsetInt,
	})
	// The stub resolves every name to the same Cloudflare edge address, so
	// the redirect target and the NAT64 input coincide.
	stubDNSExchangeA(net.IPv4(104, 18, 14, 206))

	plan, err := PlanRequest(RequestContext{Host: "arena.ai", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.Blocked {
		t.Fatal("expected plan not to be blocked")
	}
	if !plan.MatchedDomain {
		t.Fatal("expected explicit domain_policies match for arena.ai")
	}
	if plan.Policy.Nat64Prefix != arenaNAT64Prefix {
		t.Fatalf("arena.ai plan must ride the NAT64 egress, nat64_prefix = %q", plan.Policy.Nat64Prefix)
	}
	// NAT64 synthesis of the (redirected) edge address 104.18.14.206
	// under 2001:67c:2960:6464::/96.
	if plan.TargetHost != "2001:67c:2960:6464::6812:ece" {
		t.Fatalf("TargetHost = %q, want %q (NAT64-synthesized dial target)", plan.TargetHost, "2001:67c:2960:6464::6812:ece")
	}
}

// TestDocsLeanConfigStaysMinimal keeps docs/config_lean.json usable as
// the lag-isolation config: it must decode with the core config model
// and keep the rule set tiny so a device A/B against the 777-rule
// default isolates rule volume/structure as the variable. Its arena
// rules must match the default config (nat64 kept).
func TestDocsLeanConfigStaysMinimal(t *testing.T) {
	raw, err := os.ReadFile(docsLeanConfigPath)
	if err != nil {
		t.Fatalf("read %s: %v", docsLeanConfigPath, err)
	}
	var conf Config
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", docsLeanConfigPath, err)
	}
	if len(conf.DomainPolicies) > 8 || len(conf.IpPolicies) > 8 {
		t.Fatalf("lean config must stay minimal, got %d domain / %d ip rules",
			len(conf.DomainPolicies), len(conf.IpPolicies))
	}
	if !conf.BlockUDP443 {
		t.Fatal("lean config must keep block_udp_443 = true (same as default)")
	}
	for _, key := range []string{"arena.ai", "*.arena.ai"} {
		policy, ok := conf.DomainPolicies[key]
		if !ok {
			t.Fatalf("lean config missing arena rule %q", key)
		}
		if policy.Nat64Prefix != arenaNAT64Prefix {
			t.Errorf("lean arena rule %q must match the default: nat64_prefix %q, got %q", key, arenaNAT64Prefix, policy.Nat64Prefix)
		}
		if policy.Mode != ModeTLSRF {
			t.Errorf("lean arena rule %q mode = %s, want tls-rf", key, policy.Mode)
		}
	}
}
