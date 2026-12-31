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
	// The shipped default stays the author-maintained Cloudflare
	// Gateway endpoint: it is the known-reachable encrypted upstream
	// in the target networks. Other nodes (including via_warp ones)
	// are user-configured; see TestDNSViaWarp* for the opt-in path.
	want := []struct{ addr, typ, bootstrap string }{
		{"https://xwfpeb16ii.cloudflare-gateway.com/dns-query", "https", ""},
	}
	if len(upstreams) != len(want) {
		t.Fatalf("default upstream count = %d, want %d", len(upstreams), len(want))
	}
	for i, upstream := range upstreams {
		if upstream.Type != want[i].typ {
			t.Errorf("upstream %q type = %q, want %q", upstream.Addr, upstream.Type, want[i].typ)
		}
		if i >= len(want) || upstream.Addr != want[i].addr {
			t.Errorf("upstream[%d] = %q, want %q", i, upstream.Addr, want[i].addr)
		}
		if upstream.BootstrapIP != want[i].bootstrap {
			t.Errorf("upstream %q bootstrap IP = %q, want %q", upstream.Addr, upstream.BootstrapIP, want[i].bootstrap)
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

	// Rules are the primary routing mechanism again (learning is
	// only a fallback for unmatched traffic), so the full shipped
	// rule table is back in the seed. The Google family groups used
	// to pin to a vetted relay host, but device logs show the relay
	// transfers timing out mid-stream and QUIC to the relay IP
	// blackholing (the global UDP/443 block drops the app's first
	// flight), so they now ride the WARP exit like googlevideo
	// (block_udp_443 off so QUIC passes through the tunnel). The
	// exact mtalk.google.com rule must still win over the wildcard
	// so FCM push (TCP 5228) stays direct with DNS resolution.
	googlePolicy, ok := matcher.Find("www.google.com")
	if !ok {
		t.Fatal("www.google.com has no domain policy")
	}
	if googlePolicy.Mode != ModeWarp {
		t.Errorf("www.google.com mode = %q, want warp", googlePolicy.Mode)
	}
	if googlePolicy.Host != "" && googlePolicy.Host != unsetString {
		t.Errorf("www.google.com host = %q, want no relay pin", googlePolicy.Host)
	}
	if googlePolicy.BlockUDP443.IsTrue() {
		t.Errorf("www.google.com block_udp_443 = %v, want false (QUIC via WARP)", googlePolicy.BlockUDP443)
	}
	if merged := mergePolicies(googlePolicy, &conf.DefaultPolicy); merged.Mode != ModeWarp {
		t.Errorf("www.google.com merged mode = %q, want warp", merged.Mode)
	}

	mtalkPolicy, ok := matcher.Find("mtalk.google.com")
	if !ok {
		t.Fatal("mtalk.google.com has no explicit policy")
	}
	if mtalkPolicy.Mode != ModeDirect {
		t.Errorf("mtalk.google.com mode = %q, want direct", mtalkPolicy.Mode)
	}
	if mtalkPolicy.Host != unsetString && mtalkPolicy.Host != "" {
		t.Errorf("mtalk.google.com is still pinned to host %q", mtalkPolicy.Host)
	}
	if mtalkPolicy.HttpStatus == 302 {
		t.Errorf("mtalk.google.com still carries the wildcard HTTP redirect")
	}
}
