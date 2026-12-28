package core

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestMapNAT64Addr(t *testing.T) {
	cases := []struct {
		name   string
		ip     string
		prefix string
		want   string
		ok     bool
	}{
		{"empty prefix passthrough", "151.101.195.42", "", "151.101.195.42", true},
		{"unparsable ip passthrough", "not-an-ip", "2001:67c:2960:6464::", "not-an-ip", true},
		{"native ipv6 excluded", "2001:4860:4860::8888", "2001:67c:2960:6464::", "2001:4860:4860::8888", false},
		{"bare prefix maps ipv4", "151.101.195.42", "2001:67c:2960:6464::", "2001:67c:2960:6464::9765:c32a", true},
		{"cidr prefix maps ipv4", "151.101.195.42", "2001:67c:2960:6464::/96", "2001:67c:2960:6464::9765:c32a", true},
		{"microsoft edge", "13.107.42.13", "2a01:4f9:c010:3f02:64::", "2a01:4f9:c010:3f02:64:0:d6b:2a0d", true},
		{"invalid prefix rejected", "151.101.195.42", "not-a-prefix", "151.101.195.42", false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, ok := mapNAT64Addr(tc.ip, tc.prefix)
			if got != tc.want || ok != tc.ok {
				t.Fatalf("mapNAT64Addr(%q, %q) = (%q, %v), want (%q, %v)",
					tc.ip, tc.prefix, got, ok, tc.want, tc.ok)
			}
		})
	}
}

func TestIsNAT64Enabled(t *testing.T) {
	if isNAT64Enabled(nil) {
		t.Fatal("nil policy must not enable NAT64")
	}
	if isNAT64Enabled(&Policy{}) {
		t.Fatal("unset nat64 must not enable NAT64")
	}
	if isNAT64Enabled(&Policy{NAT64: BoolFalse}) {
		t.Fatal("nat64=false must not enable NAT64")
	}
	if !isNAT64Enabled(&Policy{NAT64: BoolTrue}) {
		t.Fatal("nat64=true must enable NAT64")
	}
}

func TestPlanNat64DisabledOrPassthrough(t *testing.T) {
	logger := newLogger("[test]")
	p := &Policy{}
	got, err := planNat64(logger, "151.101.195.42", p)
	if err != nil {
		t.Fatalf("planNat64 disabled returned error: %v", err)
	}
	if got != "151.101.195.42" {
		t.Fatalf("planNat64 disabled changed host to %q", got)
	}

	setNAT64Nodes([]NAT64Node{{Name: "test", Prefix: "2001:67c:2960:6464::"}})
	defer setNAT64Nodes(nil)
	p = &Policy{NAT64: BoolTrue}
	got, err = planNat64(logger, "151.101.195.42", p)
	if err != nil {
		t.Fatalf("planNat64 mapping returned error: %v", err)
	}
	if got != "2001:67c:2960:6464::9765:c32a" {
		t.Fatalf("planNat64 mapped to %q", got)
	}

	if _, err = planNat64(logger, "2001:4860:4860::8888", p); err == nil {
		t.Fatal("planNat64 must reject native IPv6 under NAT64 mode")
	}
}

func TestPolicyNAT64JSON(t *testing.T) {
	unmarshal := func(raw string) (*Policy, error) {
		var p Policy
		err := json.Unmarshal([]byte(raw), &p)
		return &p, err
	}

	p, err := unmarshal(`{"mode":"tls-rf","nat64":true}`)
	if err != nil {
		t.Fatalf("unmarshal failed: %v", err)
	}
	if !p.NAT64.IsTrue() {
		t.Fatalf("nat64=true not parsed, got %v", p.NAT64)
	}
	if p.Mode != ModeTLSRF {
		t.Fatalf("mode not parsed alongside nat64: %v", p.Mode)
	}

	p, err = unmarshal(`{"nat64":false}`)
	if err != nil {
		t.Fatalf("unmarshal nat64=false failed: %v", err)
	}
	if p.NAT64 != BoolFalse {
		t.Fatalf("nat64=false not parsed, got %v", p.NAT64)
	}

	p, err = unmarshal(`{}`)
	if err != nil {
		t.Fatalf("unmarshal empty policy failed: %v", err)
	}
	if !p.NAT64.IsUnset() {
		t.Fatalf("absent nat64 must stay unset, got %v", p.NAT64)
	}

	// The legacy per-rule prefix field is gone: configs still carrying it
	// must neither enable NAT64 nor break decoding.
	p, err = unmarshal(`{"nat64_prefix":"2001:67c:2960:6464::"}`)
	if err != nil {
		t.Fatalf("unmarshal legacy nat64_prefix failed: %v", err)
	}
	if !p.NAT64.IsUnset() {
		t.Fatalf("legacy nat64_prefix must not enable NAT64, got %v", p.NAT64)
	}
}

func TestMergePoliciesNat64(t *testing.T) {
	domain := Policy{NAT64: BoolTrue}
	base := Policy{}
	merged := mergePolicies(&domain, &base)
	if !merged.NAT64.IsTrue() {
		t.Fatalf("domain nat64=true lost after merge: %v", merged.NAT64)
	}

	domain = Policy{}
	base = Policy{NAT64: BoolTrue}
	merged = mergePolicies(&domain, &base)
	if !merged.NAT64.IsTrue() {
		t.Fatalf("default nat64=true not inherited after merge: %v", merged.NAT64)
	}

	domain = Policy{NAT64: BoolFalse}
	base = Policy{NAT64: BoolTrue}
	merged = mergePolicies(&domain, &base)
	if merged.NAT64 != BoolFalse {
		t.Fatalf("explicit nat64=false must win over default true: %v", merged.NAT64)
	}
}

func TestPolicyStringNat64(t *testing.T) {
	tru := Policy{NAT64: BoolTrue, Mode: ModeTLSRF}
	if s := tru.String(); !strings.Contains(s, "nat64=pool") {
		t.Fatalf("policy string missing nat64=pool: %s", s)
	}
	off := Policy{NAT64: BoolFalse}
	if s := off.String(); !strings.Contains(s, "nat64=off") {
		t.Fatalf("policy string missing nat64=off: %s", s)
	}
}

func TestNAT64PrefixStrictBoundaries(t *testing.T) {
	for _, prefix := range []string{"2001:67c:2960:6464::", "64:ff9b::/96"} {
		if _, err := parseNAT64Prefix(prefix); err != nil {
			t.Errorf("valid %q: %v", prefix, err)
		}
	}
	for _, prefix := range []string{"2001:db8::1", "2001:db8::/64", "::ffff:192.0.2.0/96", "not-an-ip"} {
		if _, err := parseNAT64Prefix(prefix); err == nil {
			t.Errorf("invalid prefix accepted: %q", prefix)
		}
		if _, ok := mapNAT64Addr("192.0.2.1", prefix); ok {
			t.Errorf("invalid prefix failed open: %q", prefix)
		}
	}
}
