package core

import (
	"testing"
)

func boolPtr(v bool) *bool { return &v }

// Two independent switches drive candidate generation:
//   - failover off + load-balance off: first candidate only
//   - failover off + load-balance on:  one random candidate
//   - failover on  + load-balance off: pool in pool order
//   - failover on  + load-balance on:  pool in shuffled order
func TestNAT64CandidateModes(t *testing.T) {
	t.Cleanup(func() {
		setNAT64Nodes(nil)
		setNAT64FailoverEnabled(nil)
		setNAT64LoadBalanceEnabled(nil)
	})
	setNAT64Nodes([]NAT64Node{
		{Prefix: "64:ff9b::/96"},
		{Prefix: "2001:67c:2960:6464::/96"},
		{Prefix: "2a01:4f9:c010:3f02:64::/96"},
	})
	p := &Policy{NAT64: BoolTrue}

	// Both off: exactly the first candidate.
	setNAT64FailoverEnabled(boolPtr(false))
	setNAT64LoadBalanceEnabled(boolPtr(false))
	got := nat64CandidatePrefixes(p)
	if len(got) != 1 || got[0] != "64:ff9b::/96" {
		t.Fatalf("both off: expected [64:ff9b::/96], got %v", got)
	}

	// Load-balance only: a single candidate, varying across calls.
	setNAT64LoadBalanceEnabled(boolPtr(true))
	seen := map[string]bool{}
	for i := 0; i < 40; i++ {
		got = nat64CandidatePrefixes(p)
		if len(got) != 1 {
			t.Fatalf("load-balance only: expected 1 candidate, got %v", got)
		}
		seen[got[0]] = true
	}
	if len(seen) < 2 {
		t.Fatalf("load-balance only: expected varying picks, always got %v", seen)
	}

	// Failover only: full pool in configured order.
	setNAT64FailoverEnabled(boolPtr(true))
	setNAT64LoadBalanceEnabled(boolPtr(false))
	got = nat64CandidatePrefixes(p)
	want := []string{"64:ff9b::/96", "2001:67c:2960:6464::/96", "2a01:4f9:c010:3f02:64::/96"}
	if len(got) != len(want) {
		t.Fatalf("failover only: expected %v, got %v", want, got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("failover only: expected order %v, got %v", want, got)
		}
	}

	// Both on: full pool, order randomized over repeated calls.
	setNAT64LoadBalanceEnabled(boolPtr(true))
	shuffled := false
	for i := 0; i < 40 && !shuffled; i++ {
		got = nat64CandidatePrefixes(p)
		if len(got) != len(want) {
			t.Fatalf("both on: expected %d candidates, got %v", len(want), got)
		}
		for j := range want {
			if got[j] != want[j] {
				shuffled = true
				break
			}
		}
	}
	if !shuffled {
		t.Fatal("both on: order never shuffled in 40 draws")
	}
}
