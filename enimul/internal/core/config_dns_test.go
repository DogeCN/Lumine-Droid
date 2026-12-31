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
	// rule table is back in the seed. The Google family groups pin
	// to the vetted relay host with TLS 1.3-only and an
	// HTTP->HTTPS 302, except the YouTube family, which rides the
	// WARP exit (block_udp_443 off so QUIC passes through the
	// tunnel): device logs show the app's youtubei API transfers
	// timing out mid-stream on the relay while the same domains
	// over WARP play fine. The exact youtubei.googleapis.com
	// pattern must win over the *.googleapis.com wildcard in the
	// pinned group; the exact mtalk.google.com rule must likewise
	// win so FCM push (TCP 5228) stays direct, never pinned/warped.
	googlePolicy, ok := matcher.Find("www.google.com")
	if !ok {
		t.Fatal("www.google.com has no domain policy")
	}
	if googlePolicy.Host != "8.137.102.117,47.102.115.14" {
		t.Errorf("www.google.com pinned host = %q, want the relay host", googlePolicy.Host)
	}
	if !googlePolicy.TLS13Only.IsTrue() {
		t.Errorf("www.google.com tls13_only = %v, want true", googlePolicy.TLS13Only)
	}
	if googlePolicy.HttpStatus != 302 {
		t.Errorf("www.google.com http_status = %d, want 302", googlePolicy.HttpStatus)
	}
	if merged := mergePolicies(googlePolicy, &conf.DefaultPolicy); merged.Mode != ModeTLSRF {
		t.Errorf("www.google.com mode = %q, want inherited tls-rf", merged.Mode)
	}

	youtubePolicy, ok := matcher.Find("www.youtube.com")
	if !ok {
		t.Fatal("www.youtube.com has no domain policy")
	}
	if youtubePolicy.Mode != ModeWarp {
		t.Errorf("www.youtube.com mode = %q, want warp", youtubePolicy.Mode)
	}
	if youtubePolicy.BlockUDP443.IsTrue() {
		t.Errorf("www.youtube.com block_udp_443 = %v, want false (QUIC via WARP)", youtubePolicy.BlockUDP443)
	}
	youtubeiPolicy, ok := matcher.Find("youtubei.googleapis.com")
	if !ok {
		t.Fatal("youtubei.googleapis.com has no domain policy")
	}
	if youtubeiPolicy.Mode != ModeWarp {
		t.Errorf("youtubei.googleapis.com mode = %q, want warp (exact pattern must beat the googleapis wildcard pin)", youtubeiPolicy.Mode)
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
