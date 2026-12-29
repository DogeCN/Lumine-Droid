package core

import "testing"

// Pure WARP resolution must fail closed for fake IPs that were never
// allocated (e.g. after a restart flushed the store) and the fake-IP
// classifier must match the allocated ranges only.
func TestPureResolveForWarpMiss(t *testing.T) {
	if _, ok := PureResolveForWarp("198.18.23.45"); ok {
		t.Fatal("unallocated fake IPv4 must not resolve")
	}
	if _, ok := PureResolveForWarp("fd66:6c75:6d69:100::99"); ok {
		t.Fatal("unallocated fake IPv6 must not resolve")
	}
}

func TestIsFakeIPRanges(t *testing.T) {
	for _, ip := range []string{"198.18.0.1", "198.19.255.254", "fd66:6c75:6d69:100::1"} {
		if !IsFakeIP(ip) {
			t.Fatalf("%s should be classified fake", ip)
		}
	}
	for _, ip := range []string{"8.8.8.8", "1.1.1.1", "2001:4860:4860::8888", "not-an-ip"} {
		if IsFakeIP(ip) {
			t.Fatalf("%s should not be classified fake", ip)
		}
	}
}
