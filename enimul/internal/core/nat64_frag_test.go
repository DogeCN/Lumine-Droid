package core

import (
	"reflect"
	"testing"
	"time"
)

func withDefaultPolicy(t *testing.T, p Policy) {
	t.Helper()
	orig := defaultPolicy
	defaultPolicy = p
	t.Cleanup(func() { defaultPolicy = orig })
}

func TestNAT64FragmentPolicyAlwaysSplitsClientHello(t *testing.T) {
	bare := Policy{SendInterval: unsetInt}
	configured := Policy{
		NumRecords:   6,
		NumSegments:  2,
		SendInterval: 30 * time.Millisecond,
	}
	configured.MinorVer.Set(4)

	cases := []struct {
		name         string
		def          Policy
		in           Policy
		wantMode     Mode
		wantRecords  int
		wantSegments int
		wantInterval time.Duration
	}{
		{
			name:     "nothing configured falls back to built-in split",
			def:      bare,
			in:       Policy{Mode: ModeDirect, SendInterval: unsetInt},
			wantMode: ModeTLSRF, wantRecords: nat64FallbackRecords,
			wantSegments: nat64FallbackSegments, wantInterval: nat64FallbackInterval,
		},
		{
			name:     "zero value policy (explicit app route) gets the built-in split",
			def:      bare,
			in:       Policy{Mode: ModeDirect},
			wantMode: ModeTLSRF, wantRecords: nat64FallbackRecords,
			wantSegments: nat64FallbackSegments, wantInterval: nat64FallbackInterval,
		},
		{
			name:     "unset parameters inherit default_policy",
			def:      configured,
			in:       Policy{Mode: ModeDirect},
			wantMode: ModeTLSRF, wantRecords: 6, wantSegments: 2, wantInterval: 30 * time.Millisecond,
		},
		{
			name:     "rule parameters win over default_policy",
			def:      configured,
			in:       Policy{Mode: ModeTLSRF, NumRecords: 8, NumSegments: 3},
			wantMode: ModeTLSRF, wantRecords: 8, wantSegments: 3, wantInterval: 30 * time.Millisecond,
		},
		{
			name:     "records-only split is kept",
			def:      bare,
			in:       Policy{Mode: ModeTLSRF, NumRecords: 3, NumSegments: -1, SendInterval: unsetInt},
			wantMode: ModeTLSRF, wantRecords: 3, wantSegments: -1, wantInterval: unsetInt,
		},
		{
			name:     "explicit one record one segment would leak the SNI and is overridden",
			def:      bare,
			in:       Policy{Mode: ModeTLSRF, NumRecords: 1, NumSegments: 1},
			wantMode: ModeTLSRF, wantRecords: nat64FallbackRecords,
			wantSegments: nat64FallbackSegments, wantInterval: nat64FallbackInterval,
		},
		{
			name:     "ttl-d and raw are replaced by tls-rf on a translated leg",
			def:      bare,
			in:       Policy{Mode: ModeTTLD},
			wantMode: ModeTLSRF, wantRecords: nat64FallbackRecords,
			wantSegments: nat64FallbackSegments, wantInterval: nat64FallbackInterval,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			withDefaultPolicy(t, tc.def)
			got := NAT64FragmentPolicy(tc.in)
			if got.Mode != tc.wantMode {
				t.Fatalf("mode = %s, want %s", got.Mode, tc.wantMode)
			}
			if got.NumRecords != tc.wantRecords || got.NumSegments != tc.wantSegments {
				t.Fatalf("records/segments = %d/%d, want %d/%d",
					got.NumRecords, got.NumSegments, tc.wantRecords, tc.wantSegments)
			}
			if got.SendInterval != tc.wantInterval {
				t.Fatalf("send interval = %v, want %v", got.SendInterval, tc.wantInterval)
			}
			if !clientHelloFragmented(&got) {
				t.Fatalf("policy %+v leaves the ClientHello whole", got)
			}
		})
	}
}

func TestNAT64FragmentPolicyKeepsRefusalsAndOOBEx(t *testing.T) {
	withDefaultPolicy(t, Policy{SendInterval: unsetInt})
	for _, mode := range []Mode{ModeBlock, ModeTLSAlert} {
		in := Policy{Mode: mode}
		if got := NAT64FragmentPolicy(in); !reflect.DeepEqual(got, in) {
			t.Fatalf("%s policy must not be turned into tls-rf: got %+v", mode, got)
		}
	}
	oobex := Policy{Mode: ModeDirect, OOBEx: BoolTrue}
	got := NAT64FragmentPolicy(oobex)
	if got.Mode != ModeTLSRF || got.NumRecords != 0 || got.NumSegments != 0 {
		t.Fatalf("oob-ex already splits the ClientHello and must keep its own counts: %+v", got)
	}
}

func TestNAT64DefaultFragmentPolicyFollowsDefaultPolicy(t *testing.T) {
	withDefaultPolicy(t, Policy{Mode: ModeTLSRF, NumRecords: 5, NumSegments: 1, SendInterval: 20 * time.Millisecond})
	got := NAT64DefaultFragmentPolicy()
	if got.Mode != ModeTLSRF || got.NumRecords != 5 || got.NumSegments != 1 || got.SendInterval != 20*time.Millisecond {
		t.Fatalf("default fragment policy ignores default_policy: %+v", got)
	}

	withDefaultPolicy(t, Policy{})
	got = NAT64DefaultFragmentPolicy()
	if !clientHelloFragmented(&got) || got.Mode != ModeTLSRF {
		t.Fatalf("empty default_policy must still split the ClientHello: %+v", got)
	}
}

func TestNAT64SynthesizeForAcceptsTranslatedAddresses(t *testing.T) {
	const second = "2a01:4f9:c010:3f02:64::"
	setNAT64Nodes([]NAT64Node{
		{Name: "a", Prefix: nat64TestPrefix},
		{Name: "b", Prefix: second},
	})
	defer setNAT64Nodes(nil)

	wantAddrs := []string{nat64TestMapped, "2a01:4f9:c010:3f02:64:0:cb00:7146"}
	wantPrefixes := []string{nat64TestPrefix + "/96", second + "/96"}

	for _, host := range []string{
		"203.0.113.70",                      // IPv4 literal
		"64:ff9b::cb00:7146",                // DNS64 well-known prefix
		nat64TestMapped,                     // already under a pool node
		"2a01:4f9:c010:3f02:64:0:cb00:7146", // under the other pool node
		"::ffff:203.0.113.70",               // IPv4-mapped
	} {
		addrs, prefixes := NAT64SynthesizeFor(host)
		if !reflect.DeepEqual(addrs, wantAddrs) || !reflect.DeepEqual(prefixes, wantPrefixes) {
			t.Fatalf("NAT64SynthesizeFor(%q) = %v %v, want %v %v", host, addrs, prefixes, wantAddrs, wantPrefixes)
		}
	}

	for _, host := range []string{"2a03:2880:1::1", "not-an-ip", "", "[64:ff9b::cb00:7146]"} {
		if addrs, prefixes := NAT64SynthesizeFor(host); len(addrs) != 0 || len(prefixes) != 0 {
			t.Fatalf("NAT64SynthesizeFor(%q) = %v %v, want no candidates", host, addrs, prefixes)
		}
	}
}

func TestNAT64EmbeddedIPv4(t *testing.T) {
	setNAT64Nodes([]NAT64Node{{Name: "a", Prefix: nat64TestPrefix}})
	defer setNAT64Nodes(nil)

	cases := map[string]string{
		"1.2.3.4":                       "1.2.3.4",
		"64:ff9b::7272:7272":            "114.114.114.114",
		"2001:67c:2960:6464::9765:c32a": "151.101.195.42",
		"2001:4860:4860::8888":          "2001:4860:4860::8888",
		"64:ff9b:1::7272:7272":          "64:ff9b:1::7272:7272", // local-use prefix is not /96 well-known
		"hostname.example":              "hostname.example",
	}
	for in, want := range cases {
		if got := nat64EmbeddedIPv4(in); got != want {
			t.Fatalf("nat64EmbeddedIPv4(%q) = %q, want %q", in, got, want)
		}
	}
}
