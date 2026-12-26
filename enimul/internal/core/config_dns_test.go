package core

import (
	"encoding/json"
	"os"
	"testing"
	"time"
)

func TestDefaultDNSUpstreamsAndMicroGDomainPolicy(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}

	upstreams, err := normalizeDNSUpstreams(conf.DNS)
	if err != nil {
		t.Fatalf("normalize default DNS upstreams: %v", err)
	}
	want := []string{
		"https://xwfpeb16ii.cloudflare-gateway.com/dns-query",
	}
	if len(upstreams) != len(want) {
		t.Fatalf("default upstream count = %d, want %d", len(upstreams), len(want))
	}
	for i, upstream := range upstreams {
		if upstream.Type != "https" {
			t.Errorf("upstream %q type = %q, want https", upstream.Addr, upstream.Type)
		}
		if i >= len(want) || upstream.Addr != want[i] {
			t.Errorf("upstream[%d] = %q, want %q", i, upstream.Addr, want[i])
		}
		if upstream.BootstrapIP != "" {
			t.Errorf("upstream %q unexpectedly pins bootstrap IP %q", upstream.Addr, upstream.BootstrapIP)
		}
		_, _, client, buildErr := buildDNSUpstreamExchange(upstream, conf.DNS, time.Second)
		if buildErr != nil {
			t.Errorf("build DoH upstream %q: %v", upstream.Addr, buildErr)
		}
		if client != nil {
			client.CloseIdleConnections()
		}
	}

	matcher := buildDomainMatcherFrom(t, &conf)
	gatewayPolicy, ok := matcher.Find("xwfpeb16ii.cloudflare-gateway.com")
	if !ok {
		t.Fatal("Cloudflare Gateway DoH endpoint has no domain policy")
	}
	if gatewayPolicy.Host != "cdn.rpnet.cc" {
		t.Errorf("Cloudflare Gateway preferred host = %q, want cdn.rpnet.cc", gatewayPolicy.Host)
	}
	if merged := mergePolicies(gatewayPolicy, &conf.DefaultPolicy); merged.Mode != ModeTLSRF {
		t.Errorf("Cloudflare Gateway DoH mode = %q, want inherited tls-rf", merged.Mode)
	}

	policy, ok := matcher.Find("mtalk.google.com")
	if !ok {
		t.Fatal("mtalk.google.com has no explicit policy")
	}
	if policy.Mode != ModeDirect {
		t.Errorf("mtalk.google.com mode = %q, want direct", policy.Mode)
	}
	if policy.Host != unsetString && policy.Host != "" {
		t.Errorf("mtalk.google.com is still pinned to host %q", policy.Host)
	}
	if policy.HttpStatus != unsetInt && policy.HttpStatus != 0 {
		t.Errorf("mtalk.google.com has unexpected HTTP redirect status %d", policy.HttpStatus)
	}
}
