package core

import (
	"os"
	"path/filepath"
	"testing"
)

// withLoadConfigFixtures isolates a test that calls LoadConfig: the dial-plan
// fixtures plus the DNS runtime state and rule-label matchers LoadConfig
// republishes, all restored afterwards so later tests keep their stubs.
func withLoadConfigFixtures(t *testing.T) {
	t.Helper()
	withDialPlanFixtures(t)
	// LoadConfig also republishes DNS runtime state; snapshot and
	// restore it so later tests keep their stubbed exchange.
	runtimeStateMu.Lock()
	savedAddr, savedClient, savedHTTP := dnsAddr, dnsClient, httpClient
	savedExchange, savedExchanges := dnsExchange, dnsExchanges
	savedCache, savedResolve, savedPacket := dnsCache, dnsResolveCache, dnsPacketCache
	savedResolveGrp, savedPacketGrp := dnsResolveGroup, dnsPacketGroup
	savedIPCache, savedMinTTL, savedStaleTTL := ipDomainCache, dnsCacheMinTTL, dnsCacheStaleTTL
	savedEDNS0, savedLast := edns0SubnetOpt, lastDNSConfig
	runtimeStateMu.Unlock()
	t.Cleanup(func() {
		runtimeStateMu.Lock()
		defer runtimeStateMu.Unlock()
		dnsAddr, dnsClient, httpClient = savedAddr, savedClient, savedHTTP
		dnsExchange, dnsExchanges = savedExchange, savedExchanges
		dnsCache, dnsResolveCache, dnsPacketCache = savedCache, savedResolve, savedPacket
		dnsResolveGroup, dnsPacketGroup = savedResolveGrp, savedPacketGrp
		ipDomainCache, dnsCacheMinTTL, dnsCacheStaleTTL = savedIPCache, savedMinTTL, savedStaleTTL
		edns0SubnetOpt, lastDNSConfig = savedEDNS0, savedLast
	})
	savedDomainLabels := domainLabelMatcher.Load()
	savedV4Labels, savedV6Labels := ipv4LabelMatcher.Load(), ipv6LabelMatcher.Load()
	t.Cleanup(func() {
		domainLabelMatcher.Store(savedDomainLabels)
		ipv4LabelMatcher.Store(savedV4Labels)
		ipv6LabelMatcher.Store(savedV6Labels)
	})
}

// A rule with enabled=false stays in the config file (so the editor
// can round-trip it) but must not enter any matcher: the engine
// falls through to the default policy instead.
func TestLoadConfigSkipsDisabledRules(t *testing.T) {
	withLoadConfigFixtures(t)
	path := filepath.Join(t.TempDir(), "config.json")
	body := `{
		"dns": {"upstreams": [{"type": "udp", "addr": "127.0.0.1:53"}]},
		"default_policy": {"mode": "direct"},
		"ip_policies": {
			"203.0.113.0/24": {"mode": "block", "enabled": false},
			"198.51.100.0/24": {"mode": "block"}
		},
		"domain_policies": {
			"off.example": {"mode": "block", "enabled": false}
		}
	}`
	if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, _, err := LoadConfig(path); err != nil {
		t.Fatal(err)
	}
	if _, found := getIPPolicy("203.0.113.9"); found {
		t.Error("disabled IP rule entered the matcher")
	}
	pol, found := getIPPolicy("198.51.100.9")
	if !found {
		t.Fatal("enabled IP rule missing from the matcher")
	}
	if pol.Mode != ModeBlock {
		t.Errorf("enabled IP rule mode = %v, want block", pol.Mode)
	}
	if _, found := domainMatcher.Load().Find("off.example"); found {
		t.Error("disabled domain rule entered the matcher")
	}
}
