package core

import (
	"encoding/json"
	"net"
	"os"
	"testing"
)

const docsLeanConfigPath = "../../../docs/config_lean.json"

// leanAuditConfig reads only the fields these audits care about from the
// shipped JSON files.
type leanAuditConfig struct {
	BlockUDP443    bool              `json:"block_udp_443"`
	DomainPolicies map[string]Policy `json:"domain_policies"`
	IPPolicies     map[string]Policy `json:"ip_policies"`
}

// TestConfigDefaultArenaAiRulesStayOffNAT64Egress guards the arena.ai
// Cloudflare block fix: arena's WAF rejected the connection when the
// dial rode the NAT64 gateway egress ("you have been blocked"), while
// the device's own address is accepted. cdn.rpnet.cc is a Cloudflare
// anycast optimization domain — the ip_policies redirect only changes
// which edge node is dialed, never the source IP — so that redirect
// stays; only nat64_prefix must not come back on the arena.ai rules.
func TestConfigDefaultArenaAiRulesStayOffNAT64Egress(t *testing.T) {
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
		if policy.Nat64Prefix != "" {
			t.Errorf("rule %q must not carry nat64_prefix (NAT64 egress gets Cloudflare-blocked), got %q", key, policy.Nat64Prefix)
		}
		if policy.Mode != ModeTLSRF {
			t.Errorf("rule %q mode = %s, want tls-rf (TLS record fragmentation)", key, policy.Mode)
		}
	}
}

// TestPlanRequestArenaAiDialsNativeEgress pins the full routing decision
// for arena.ai under the shipped rules: resolve the Cloudflare edge,
// keep the cdn.rpnet.cc optimization redirect, and — crucially — plan
// without nat64_prefix so the connection originates from the device's
// own address instead of a NAT64 gateway that arena's WAF blocks.
func TestPlanRequestArenaAiDialsNativeEgress(t *testing.T) {
	withDialPlanFixtures(t)
	ipMatcher.Insert("104.16.0.0/13", &Policy{
		Mode:  ModeTLSRF,
		MapTo: "cdn.rpnet.cc",
		Host:  unsetString,
		Port:  unsetInt,
	})
	domainMatcher.Add("arena.ai", &Policy{
		Mode:  ModeTLSRF,
		Host:  unsetString,
		MapTo: unsetString,
		Port:  unsetInt,
	})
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
	if plan.Policy.Nat64Prefix != "" {
		t.Fatalf("arena.ai plan must stay off NAT64 egress, nat64_prefix = %q", plan.Policy.Nat64Prefix)
	}
	// ip_policies still rewrites the Cloudflare edge to the optimized
	// cdn.rpnet.cc anycast domain; that redirect never changes the
	// source address, so it is intentionally kept.
	if plan.TargetHost != "cdn.rpnet.cc" {
		t.Fatalf("TargetHost = %q, want %q (Cloudflare optimization redirect)", plan.TargetHost, "cdn.rpnet.cc")
	}
}

// TestDocsLeanConfigStaysMinimal keeps docs/config_lean.json usable as
// the lag-isolation config: it must decode with the core config model
// and keep the rule set tiny so a device A/B against the 777-rule
// default isolates rule volume/structure as the variable.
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
		if policy.Nat64Prefix != "" {
			t.Errorf("lean arena rule %q must match the fixed default: no nat64_prefix, got %q", key, policy.Nat64Prefix)
		}
		if policy.Mode != ModeTLSRF {
			t.Errorf("lean arena rule %q mode = %s, want tls-rf", key, policy.Mode)
		}
	}
}
