package core

import (
	"encoding/json"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/lzpls/enimul/internal/freelru"
	"github.com/lzpls/enimul/internal/singleflight"
	"github.com/miekg/dns"
)

func TestDNSUpstreamsLegacyNormalizationAndPrecedence(t *testing.T) {
	var legacy DNSConfig
	if err := json.Unmarshal([]byte(`{"type":"https","addr":"https://primary.test/dns-query","resolvers":["https://backup.test/dns-query"]}`), &legacy); err != nil {
		t.Fatal(err)
	}
	upstreams, err := normalizeDNSUpstreams(legacy)
	if err != nil {
		t.Fatal(err)
	}
	if len(upstreams) != 2 || upstreams[0] != (DNSUpstream{Type: "https", Addr: "https://primary.test/dns-query"}) || upstreams[1] != (DNSUpstream{Type: "https", Addr: "https://backup.test/dns-query"}) {
		t.Fatalf("legacy normalization: %#v", upstreams)
	}

	var mixed DNSConfig
	if err := json.Unmarshal([]byte(`{"type":"udp","addr":"127.0.0.1:53","resolvers":["127.0.0.2:53"],"upstreams":[{"type":"https","addr":"https://new.test/dns-query"},{"type":"tls","addr":"resolver.test:853"}]}`), &mixed); err != nil {
		t.Fatal(err)
	}
	upstreams, err = normalizeDNSUpstreams(mixed)
	if err != nil {
		t.Fatal(err)
	}
	want := []DNSUpstream{{Type: "https", Addr: "https://new.test/dns-query"}, {Type: "tls", Addr: "resolver.test:853"}}
	if len(upstreams) != len(want) || upstreams[0] != want[0] || upstreams[1] != want[1] {
		t.Fatalf("upstreams should override legacy fields: got %#v want %#v", upstreams, want)
	}
}

func TestDNSBootstrapIPValidation(t *testing.T) {
	valid := DNSConfig{Upstreams: []DNSUpstream{{
		Type: "https", Addr: "https://dns.example/dns-query", BootstrapIP: " 2001:4860:4860::8888 ",
	}}}
	upstreams, err := normalizeDNSUpstreams(valid)
	if err != nil {
		t.Fatalf("valid IPv6 bootstrap address rejected: %v", err)
	}
	if got := upstreams[0].BootstrapIP; got != "2001:4860:4860::8888" {
		t.Fatalf("bootstrap address was not normalized: %q", got)
	}

	for _, upstream := range []DNSUpstream{
		{Type: "https", Addr: "https://dns.example/dns-query", BootstrapIP: "not-an-ip"},
		{Type: "udp", Addr: "127.0.0.1:53", BootstrapIP: "1.1.1.1"},
	} {
		if _, err := normalizeDNSUpstreams(DNSConfig{Upstreams: []DNSUpstream{upstream}}); err == nil {
			t.Errorf("invalid bootstrap configuration accepted: %#v", upstream)
		}
	}
}

func TestDNSBuildAcceptsMixedTLSAndUDPNodes(t *testing.T) {
	if _, _, _, err := buildDNSUpstreamExchange(DNSUpstream{Type: "tls", Addr: "public.dns.iij.jp:853"}, DNSConfig{}, time.Second); err != nil {
		t.Fatalf("valid DoT hostname was rejected: %v", err)
	}
	if _, _, _, err := buildDNSUpstreamExchange(DNSUpstream{Type: "tls", Addr: "public.dns.iij.jp"}, DNSConfig{}, time.Second); err != nil {
		t.Fatalf("DoT default port was not applied: %v", err)
	}
	if _, _, _, err := buildDNSUpstreamExchange(DNSUpstream{Type: "udp", Addr: "127.0.0.1:53"}, DNSConfig{}, time.Second); err != nil {
		t.Fatalf("valid UDP endpoint was rejected: %v", err)
	}
}

func TestSetDNSFallsBackAcrossHTTPSAndUDP(t *testing.T) {
	packetConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := &dns.Server{
		PacketConn: packetConn,
		Handler: dns.HandlerFunc(func(w dns.ResponseWriter, req *dns.Msg) {
			resp := new(dns.Msg)
			resp.SetReply(req)
			resp.Answer = []dns.RR{&dns.A{
				Hdr: dns.RR_Header{Name: req.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60},
				A:   net.ParseIP("192.0.2.77").To4(),
			}}
			_ = w.WriteMsg(resp)
		}),
	}
	go func() { _ = server.ActivateAndServe() }()
	defer server.Shutdown()

	oldConfig := lastDNSConfig
	oldAddr, oldClient, oldHTTP := dnsAddr, dnsClient, httpClient
	oldExchange, oldExchanges, oldIndex := dnsExchange, dnsExchanges, dnsExchangeIdx.Load()
	oldBootstrap, oldResolve, oldPacket := dnsCache, dnsResolveCache, dnsPacketCache
	oldIPDomain := ipDomainCache
	oldResolveGroup, oldPacketGroup := dnsResolveGroup, dnsPacketGroup
	oldEDNS, oldMin, oldStale := edns0SubnetOpt, dnsCacheMinTTL, dnsCacheStaleTTL
	t.Cleanup(func() {
		runtimeStateMu.Lock()
		lastDNSConfig, dnsAddr, dnsClient, httpClient = oldConfig, oldAddr, oldClient, oldHTTP
		dnsExchange, dnsExchanges = oldExchange, oldExchanges
		dnsExchangeIdx.Store(oldIndex)
		dnsCache, dnsResolveCache, dnsPacketCache = oldBootstrap, oldResolve, oldPacket
		ipDomainCache = oldIPDomain
		dnsResolveGroup, dnsPacketGroup = oldResolveGroup, oldPacketGroup
		edns0SubnetOpt, dnsCacheMinTTL, dnsCacheStaleTTL = oldEDNS, oldMin, oldStale
		runtimeStateMu.Unlock()
	})

	address := packetConn.LocalAddr().String()
	if err := setDNS(DNSConfig{
		ClientTimeout: "250ms",
		DoHSocks5Addr: "127.0.0.1:1",
		DisableCache:  true,
		Upstreams: []DNSUpstream{
			{Type: "https", Addr: "https://127.0.0.1:1/dns-query"},
			{Type: "udp", Addr: address},
		},
	}); err != nil {
		t.Fatal(err)
	}
	dnsExchangeIdx.Store(0)
	request := new(dns.Msg)
	request.SetQuestion("example.com.", dns.TypeA)
	resp, err := exchangeMsg(request)
	if err != nil {
		t.Fatalf("mixed protocol failover failed: %v", err)
	}
	if ip := pickFirstARecord(resp.Answer); ip == nil || ip.String() != "192.0.2.77" {
		t.Fatalf("unexpected failover answer: %v", resp.Answer)
	}
	if dnsExchangeIdx.Load() != 1 {
		t.Fatalf("healthy UDP backup was not selected; sticky index=%d", dnsExchangeIdx.Load())
	}
}

func withDNSResolveCache(t *testing.T, capacity uint32, minTTL, staleTTL time.Duration) {
	t.Helper()
	oldCache, oldGroup, oldMin, oldStale := dnsResolveCache, dnsResolveGroup, dnsCacheMinTTL, dnsCacheStaleTTL
	cache, err := freelru.NewSharded[string, dnsResolveCacheEntry](capacity, hashStringXXHASH)
	if err != nil {
		t.Fatal(err)
	}
	dnsResolveCache = cache
	dnsResolveGroup = new(singleflight.Group[string, dnsResolveResult])
	dnsCacheMinTTL, dnsCacheStaleTTL = minTTL, staleTTL
	resetDNSCacheStats()
	t.Cleanup(func() {
		dnsResolveCache, dnsResolveGroup = oldCache, oldGroup
		dnsCacheMinTTL, dnsCacheStaleTTL = oldMin, oldStale
	})
}

func TestDNSAnswerTTLHonorsZeroTTLRecords(t *testing.T) {
	resp := new(dns.Msg)
	resp.Answer = []dns.RR{
		&dns.A{Hdr: dns.RR_Header{Name: "zero.example.", Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 0}, A: net.ParseIP("192.0.2.4").To4()},
		&dns.A{Hdr: dns.RR_Header{Name: "later.example.", Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60}, A: net.ParseIP("192.0.2.5").To4()},
	}
	if ttl := dnsAnswerTTL(resp); ttl != 0 {
		t.Fatalf("minimum answer TTL = %s, want zero", ttl)
	}
}

func TestDNSCacheMinimumTTLUsesAuthoritativeTTLAndFloor(t *testing.T) {
	withDNSResolveCache(t, 32, 30*time.Second, time.Minute)
	var calls atomic.Int32
	withDNSExchanges(t, []func(*dns.Msg) (*dns.Msg, error){func(req *dns.Msg) (*dns.Msg, error) {
		calls.Add(1)
		resp := new(dns.Msg)
		resp.SetReply(req)
		resp.Answer = []dns.RR{&dns.A{
			Hdr: dns.RR_Header{Name: req.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 5},
			A:   net.ParseIP("192.0.2.10").To4(),
		}}
		return resp, nil
	}})

	ip, cached, err := dnsResolve("short-ttl.example", DNSModeIPv4Only, time.Minute)
	if err != nil || ip != "192.0.2.10" || cached {
		t.Fatalf("first lookup: ip=%s cached=%v err=%v", ip, cached, err)
	}
	entry, ok := dnsResolveCache.Get(dnsResolveCacheKey("short-ttl.example", DNSModeIPv4Only, time.Minute))
	if !ok || entry.FreshTill.Sub(entry.FetchedAt) < 30*time.Second {
		t.Fatalf("minimum TTL floor was not applied: entry=%+v ok=%v", entry, ok)
	}
	ip, cached, err = dnsResolve("short-ttl.example", DNSModeIPv4Only, time.Minute)
	if err != nil || ip != "192.0.2.10" || !cached || calls.Load() != 1 {
		t.Fatalf("fresh cache lookup: ip=%s cached=%v calls=%d err=%v", ip, cached, calls.Load(), err)
	}
}

func TestDNSCacheServesStaleAndRefreshesInBackground(t *testing.T) {
	withDNSResolveCache(t, 32, time.Second, time.Minute)
	key := dnsResolveCacheKey("stale.example", DNSModeIPv4Only, time.Minute)
	now := time.Now()
	dnsResolveCache.AddWithLifetime(key, dnsResolveCacheEntry{
		IP: "192.0.2.1", FetchedAt: now.Add(-time.Minute), FreshTill: now.Add(-time.Second), ExpiresAt: now.Add(time.Minute),
	}, time.Minute)
	started := make(chan struct{}, 1)
	release := make(chan struct{})
	withDNSExchanges(t, []func(*dns.Msg) (*dns.Msg, error){func(req *dns.Msg) (*dns.Msg, error) {
		select {
		case started <- struct{}{}:
		default:
		}
		<-release
		resp := new(dns.Msg)
		resp.SetReply(req)
		resp.Answer = []dns.RR{&dns.A{
			Hdr: dns.RR_Header{Name: req.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60},
			A:   net.ParseIP("192.0.2.2").To4(),
		}}
		return resp, nil
	}})

	ip, cached, err := dnsResolve("stale.example", DNSModeIPv4Only, time.Minute)
	if err != nil || ip != "192.0.2.1" || !cached {
		t.Fatalf("stale response not served immediately: ip=%s cached=%v err=%v", ip, cached, err)
	}
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("background refresh did not start")
	}
	close(release)
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		entry, ok := dnsResolveCache.Get(key)
		if ok && entry.IP == "192.0.2.2" {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("background refresh did not replace stale cache entry")
}

func TestDNSConcurrentMissesAreCoalesced(t *testing.T) {
	withDNSResolveCache(t, 32, time.Second, time.Minute)
	var calls atomic.Int32
	started := make(chan struct{}, 1)
	release := make(chan struct{})
	withDNSExchanges(t, []func(*dns.Msg) (*dns.Msg, error){func(req *dns.Msg) (*dns.Msg, error) {
		calls.Add(1)
		select {
		case started <- struct{}{}:
		default:
		}
		<-release
		resp := new(dns.Msg)
		resp.SetReply(req)
		resp.Answer = []dns.RR{&dns.A{
			Hdr: dns.RR_Header{Name: req.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60},
			A:   net.ParseIP("192.0.2.3").To4(),
		}}
		return resp, nil
	}})

	const requests = 12
	var wg sync.WaitGroup
	wg.Add(requests)
	for range requests {
		go func() {
			defer wg.Done()
			if _, _, err := dnsResolve("parallel.example", DNSModeIPv4Only, time.Minute); err != nil {
				t.Errorf("dnsResolve: %v", err)
			}
		}()
	}
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("upstream request did not start")
	}
	time.Sleep(25 * time.Millisecond)
	close(release)
	wg.Wait()
	if calls.Load() != 1 {
		t.Fatalf("same-key concurrent requests made %d upstream calls, want 1", calls.Load())
	}
}
