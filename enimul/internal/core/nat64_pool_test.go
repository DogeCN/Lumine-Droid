package core

import (
	"reflect"
	"testing"
)

// The pool tests below pin the user-facing NAT64 model: rules only opt in
// or out (Policy.NAT64), the configured node pool supplies the actual
// prefixes in order, and dial failures move unhealthy nodes behind
// healthy ones for subsequent plans.

func TestNat64CandidatePrefixesPoolOrder(t *testing.T) {
	setNAT64Nodes([]NAT64Node{
		{Name: "level66", Prefix: nat64TestPrefix},
		{Name: "public", Prefix: "64:ff9b::/96"},
	})
	defer setNAT64Nodes(nil)

	got := orderedNAT64Prefixes()
	want := []string{nat64TestPrefix + "/96", "64:ff9b::/96"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("orderedNAT64Prefixes = %v, want %v", got, want)
	}
}

func TestPlanNat64CandidatesFailoverOrder(t *testing.T) {
	withDialPlanFixtures(t)
	stubDualStackDNS()
	setNAT64Nodes([]NAT64Node{
		{Name: "level66", Prefix: nat64TestPrefix},
		{Name: "public", Prefix: "64:ff9b::/96"},
	})
	defer setNAT64Nodes(nil)

	p := &Policy{NAT64: BoolTrue, DNSMode: DNSModePreferIPv6}
	mapped, prefixes, err := planNat64Candidates(testLogger, "graph.meta.example", p)
	if err != nil {
		t.Fatalf("planNat64Candidates: %v", err)
	}
	wantPrefixes := []string{nat64TestPrefix + "/96", "64:ff9b::/96"}
	if !reflect.DeepEqual(prefixes, wantPrefixes) {
		t.Fatalf("prefixes = %v, want %v", prefixes, wantPrefixes)
	}
	wantMapped := []string{nat64TestMapped, "64:ff9b::cb00:7146"}
	if !reflect.DeepEqual(mapped, wantMapped) {
		t.Fatalf("mapped = %v, want %v", mapped, wantMapped)
	}
}

func TestNat64ExplicitFalseDisables(t *testing.T) {
	p := &Policy{NAT64: BoolFalse, DNSMode: DNSModePreferIPv6}
	if isNAT64Enabled(p) {
		t.Fatal("nat64=false must disable NAT64")
	}
	if got := nat64CandidatePrefixes(p); got != nil {
		t.Fatalf("nat64CandidatePrefixes = %v, want nil", got)
	}
	if got := dnsModeForPolicy(p); got != DNSModePreferIPv6 {
		t.Fatalf("dnsModeForPolicy = %s, want the policy's own dns_mode %s", got, DNSModePreferIPv6)
	}
}

func TestNat64PoolHealthReordersAfterFailures(t *testing.T) {
	setNAT64Nodes([]NAT64Node{
		{Name: "level66", Prefix: nat64TestPrefix},
		{Name: "public", Prefix: "64:ff9b::/96"},
	})
	defer setNAT64Nodes(nil)

	first := nat64TestPrefix + "/96"
	// Two consecutive failures put the first node into cooldown; plans
	// must then start from the healthy node.
	ReportNAT64DialResult(first, false)
	ReportNAT64DialResult(first, false)
	got := orderedNAT64Prefixes()
	want := []string{"64:ff9b::/96", first}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("after failures orderedNAT64Prefixes = %v, want %v", got, want)
	}
	// A success clears the cooldown and restores configured order.
	ReportNAT64DialResult(first, true)
	got = orderedNAT64Prefixes()
	want = []string{first, "64:ff9b::/96"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("after success orderedNAT64Prefixes = %v, want %v", got, want)
	}
}

func TestNat64TrueWithEmptyPoolFallsBackToDirectIPv4(t *testing.T) {
	withDialPlanFixtures(t)
	stubDualStackDNS()
	setNAT64Nodes(nil)
	defer setNAT64Nodes(nil)

	p := &Policy{NAT64: BoolTrue, DNSMode: DNSModePreferIPv6}
	mapped, prefixes, err := planNat64Candidates(testLogger, "graph.meta.example", p)
	if err != nil {
		t.Fatalf("planNat64Candidates with empty pool: %v", err)
	}
	if len(prefixes) != 0 {
		t.Fatalf("prefixes = %v, want empty", prefixes)
	}
	if !reflect.DeepEqual(mapped, []string{"203.0.113.70"}) {
		t.Fatalf("mapped = %v, want direct A-record IPv4 fallback", mapped)
	}
}

func TestSetNAT64NodesDropsInvalidAndDuplicates(t *testing.T) {
	setNAT64Nodes([]NAT64Node{
		{Name: "level66", Prefix: nat64TestPrefix},
		{Name: "dup", Prefix: nat64TestPrefix + "/96"},
		{Name: "bad", Prefix: "not-a-prefix"},
		{Name: "public", Prefix: "64:ff9b::/96"},
	})
	defer setNAT64Nodes(nil)

	got := orderedNAT64Prefixes()
	want := []string{nat64TestPrefix + "/96", "64:ff9b::/96"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("orderedNAT64Prefixes = %v, want %v", got, want)
	}
}
