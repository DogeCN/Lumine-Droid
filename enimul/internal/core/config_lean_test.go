package core

import (
	"encoding/json"
	"net"
	"os"
	"reflect"
	"testing"
)

const docsLeanConfigPath = "../../../docs/config_lean.json"

// TestDocsLeanConfigStaysMinimal keeps docs/config_lean.json usable as
// the lag-isolation config: it must decode with the core config model,
// keep the rule set tiny so a device A/B against the full seed isolates
// rule volume/structure as a variable, and back every NAT64 opt-in with
// the shipped default node pool.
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
	if !reflect.DeepEqual(conf.NAT64Nodes, shippedNAT64Nodes) {
		t.Errorf("lean nat64_nodes = %+v, want shipped defaults %+v", conf.NAT64Nodes, shippedNAT64Nodes)
	}
	for key, policy := range conf.DomainPolicies {
		if policy.NAT64.IsTrue() && len(conf.NAT64Nodes) == 0 {
			t.Errorf("lean rule %q opts into NAT64 but the pool is empty", key)
		}
	}
}

// TestPlanRequestNat64RidesPoolEgress exercises the full routing decision
// for a synthetic NAT64-opted domain: resolve the edge address, keep the
// IP-based redirect, then synthesize the dial target through the first
// pool node so the connection originates from the NAT64 gateway egress.
func TestPlanRequestNat64RidesPoolEgress(t *testing.T) {
	withDialPlanFixtures(t)
	ipMatcher.Load().Insert("104.16.0.0/13", &Policy{
		Mode:  ModeTLSRF,
		MapTo: "edge.example",
		Host:  unsetString,
		Port:  unsetInt,
	})
	setNAT64Nodes([]NAT64Node{{Name: "test", Prefix: "2001:67c:2960:6464::"}})
	defer setNAT64Nodes(nil)
	domainMatcher.Load().Add("nat64.example", &Policy{
		Mode:  ModeTLSRF,
		NAT64: BoolTrue,
		Host:  unsetString,
		MapTo: unsetString,
		Port:  unsetInt,
	})
	// The stub resolves every name to the same edge address, so the
	// redirect target and the NAT64 input coincide.
	stubDNSExchangeA(net.IPv4(104, 18, 14, 206))

	plan, err := PlanRequest(RequestContext{Host: "nat64.example", Port: 443}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.Blocked {
		t.Fatal("expected plan not to be blocked")
	}
	if !plan.MatchedDomain {
		t.Fatal("expected explicit domain_policies match for nat64.example")
	}
	if !plan.Policy.NAT64.IsTrue() || len(plan.NAT64Prefixes) == 0 || plan.NAT64Prefixes[0] != "2001:67c:2960:6464::/96" {
		t.Fatalf("plan must ride the NAT64 pool, nat64=%v prefixes=%v", plan.Policy.NAT64, plan.NAT64Prefixes)
	}
	// NAT64 synthesis of the (redirected) edge address 104.18.14.206
	// under 2001:67c:2960:6464::/96.
	if plan.TargetHost != "2001:67c:2960:6464::6812:ece" {
		t.Fatalf("TargetHost = %q, want %q (NAT64-synthesized dial target)", plan.TargetHost, "2001:67c:2960:6464::6812:ece")
	}
}
