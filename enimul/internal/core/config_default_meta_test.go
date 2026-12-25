package core

import (
	"encoding/json"
	"os"
	"sort"
	"strings"
	"testing"

	"github.com/lzpls/enimul/internal/addrtrie"
)

const configDefaultPath = "../../../android/app/src/main/assets/config_default.json"

const nat64PrefixUnderTest = "2001:67c:2960:6464::"

type rawDefaultConfig struct {
	BlockUDP443    bool              `json:"block_udp_443"`
	DNS            DNSConfig         `json:"dns"`
	DefaultPolicy  Policy            `json:"default_policy"`
	DomainPolicies map[string]Policy `json:"domain_policies"`
}

// buildDomainMatcherFrom mirrors LoadConfig's domain_policies ingestion
// (pattern expansion, priority ordering, shared-slot overwrite rules)
// without touching any package-level state, so the audit can run against
// the shipped config_default.json in isolation.
func buildDomainMatcherFrom(t *testing.T, conf *rawDefaultConfig) *addrtrie.DomainMatcher[*Policy] {
	t.Helper()

	type entry struct {
		pattern, source string
		policy          Policy
	}
	var entries []entry
	for patterns, policy := range conf.DomainPolicies {
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, pattern := range expandPattern(elem) {
				entries = append(entries, entry{pattern, patterns, policy})
			}
		}
	}
	sort.Slice(entries, func(i, j int) bool {
		a, b := entries[i], entries[j]
		ra, rb := !strings.HasPrefix(a.pattern, "*"), !strings.HasPrefix(b.pattern, "*")
		if ra != rb {
			return !ra
		}
		if len(a.pattern) != len(b.pattern) {
			return len(a.pattern) < len(b.pattern)
		}
		if a.pattern != b.pattern {
			return a.pattern < b.pattern
		}
		return a.source < b.source
	})

	m := addrtrie.NewDomainMatcher[*Policy]()
	for _, e := range entries {
		policy := e.policy
		if err := m.Add(e.pattern, &policy); err != nil {
			t.Fatalf("add pattern %q: %v", e.pattern, err)
		}
	}
	return m
}

// TestConfigDefaultYouTubeVideoAllowsQUIC keeps UDP 443 available for
// YouTube's media CDN even though the global policy blocks it elsewhere.
func TestConfigDefaultYouTubeVideoAllowsQUIC(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}

	oldGlobal := globalBlockUDP443.Load()
	globalBlockUDP443.Store(true)
	defer globalBlockUDP443.Store(oldGlobal)

	matcher := buildDomainMatcherFrom(t, &conf)
	policy, ok := matcher.Find("r1---sn.googlevideo.com")
	if !ok {
		t.Fatal("YouTube media CDN did not match *.googlevideo.com policy")
	}
	if ShouldBlockUDP443(*mergePolicies(policy, &conf.DefaultPolicy)) {
		t.Fatal("YouTube media CDN must allow UDP 443 to support QUIC video streams")
	}
}

// TestConfigDefaultPixivAPIRoute keeps Pixiv's API hostname on the same
// known endpoint as the other Pixiv app and authentication hosts. Without an
// explicit host, app-api.pixiv.net can resolve to a shared CDN IP and inherit
// an unrelated IP-based redirect.
func TestConfigDefaultPixivAPIRoute(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}

	matcher := buildDomainMatcherFrom(t, &conf)
	got, ok := matcher.Find("app-api.pixiv.net")
	if !ok || got.Host != "210.140.139.152" {
		t.Fatalf("app-api.pixiv.net policy = %+v, matched=%v; want host 210.140.139.152", got, ok)
	}
}

// TestConfigDefaultMetaDomainCoverage audits the Meta ecosystem rules shipped in
// config_default.json — the base of config_custom_ready.json. Every domain
// the meta.ai page depends on (React bundle CDN, login/identity hosts,
// chat backends) must resolve to an explicit rule carrying TLS record
// fragmentation, the NAT64 prefix, and the global block_udp_443 default —
// never fall through to default_policy (which has no nat64_prefix).
func TestConfigDefaultMetaDomainCoverage(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}

	if conf.DefaultPolicy.Nat64Prefix != "" {
		t.Fatalf("default_policy must stay NAT64-free so fallbacks keep working, got %q", conf.DefaultPolicy.Nat64Prefix)
	}
	if !conf.BlockUDP443 {
		t.Fatal("top-level block_udp_443 must be true (covers *.fbcdn.net / *.facebook.com subdomains)")
	}

	oldGlobal := globalBlockUDP443.Load()
	globalBlockUDP443.Store(conf.BlockUDP443)
	defer globalBlockUDP443.Store(oldGlobal)

	matcher := buildDomainMatcherFrom(t, &conf)

	cases := []struct {
		domain    string
		wantNat64 bool
	}{
		// 静态资源 CDN（React JS/CSS，任一卡死即白屏）
		{"static.xx.fbcdn.net", true},
		{"scontent-hkg4-1.xx.fbcdn.net", true},
		{"scontent.xx.fbcdn.net", true},
		// 登录态与身份校验
		{"www.facebook.com", true},
		{"m.facebook.com", true},
		{"connect.facebook.net", true},
		{"www.fb.com", true},
		// 后端对话与配置接口
		{"graph.meta.ai", true},
		{"gateway.meta.ai", true},
		{"www.meta.ai", true},
		{"meta.ai", true},
		// 登录跳转链路
		{"www.meta.com", true},
		{"cdn.fbsbx.com", true},
	}

	for _, tc := range cases {
		rule, ok := matcher.Find(tc.domain)
		if !ok {
			t.Errorf("%s: no domain_policies rule matched (would fall back to default_policy)", tc.domain)
			continue
		}
		merged := mergePolicies(rule, &conf.DefaultPolicy)
		if merged.Mode != ModeTLSRF {
			t.Errorf("%s: mode = %s, want tls-rf (TLS record fragmentation)", tc.domain, merged.Mode)
		}
		if got := merged.Nat64Prefix; tc.wantNat64 && got != nat64PrefixUnderTest {
			t.Errorf("%s: nat64_prefix = %q, want %q", tc.domain, got, nat64PrefixUnderTest)
		}
		if !ShouldBlockUDP443(*merged) {
			t.Errorf("%s: block_udp_443 resolves to false despite global default", tc.domain)
		}
	}
}

// TestConfigDefaultMetaRulePrecedence pins matcher precedence for the
// Meta zone: exact rules beat wildcards and the deepest wildcard wins, so
// no broad pattern (e.g. a hypothetical *.ai) can silently steal
// graph.meta.ai / gateway.meta.ai from *.meta.ai.
func TestConfigDefaultMetaRulePrecedence(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}
	matcher := buildDomainMatcherFrom(t, &conf)

	// Apex meta.ai must take the exact rule (identical fields today, but
	// the lookup must not be answered by a shallower wildcard).
	apex, ok := matcher.Find("meta.ai")
	if !ok || apex.Nat64Prefix != nat64PrefixUnderTest {
		t.Fatalf("meta.ai exact rule not honored: ok=%v policy=%v", ok, apex)
	}
	// Subdomains must be answered by *.meta.ai (deepest wildcard).
	for _, d := range []string{"graph.meta.ai", "gateway.meta.ai", "www.meta.ai"} {
		p, ok := matcher.Find(d)
		if !ok {
			t.Fatalf("%s: no rule", d)
		}
		if p.Nat64Prefix != nat64PrefixUnderTest {
			t.Fatalf("%s: matched rule lost nat64_prefix (stolen by broader pattern?): %q", d, p.Nat64Prefix)
		}
	}
	// connect.facebook.net must land on the facebook.net family, not a
	// shallower wildcard or the default policy.
	p, ok := matcher.Find("connect.facebook.net")
	if !ok {
		t.Fatal("connect.facebook.net: no rule")
	}
	if p.Mode != ModeTLSRF || p.Nat64Prefix != nat64PrefixUnderTest {
		t.Fatalf("connect.facebook.net matched wrong rule: mode=%s nat64=%q", p.Mode, p.Nat64Prefix)
	}
}

// TestConfigDefaultMetaRulesExplicitlyBlockUDP443 verifies that the Meta
// domain-specific overrides remain enabled even if the global switch is off.
func TestConfigDefaultMetaRulesExplicitlyBlockUDP443(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}

	oldGlobal := globalBlockUDP443.Load()
	globalBlockUDP443.Store(false)
	defer globalBlockUDP443.Store(oldGlobal)

	rules := []struct {
		name   string
		domain string
	}{
		{"facebook.com", "facebook.com"}, {"*.facebook.com", "www.facebook.com"},
		{"facebook.net", "facebook.net"}, {"*.facebook.net", "connect.facebook.net"},
		{"fb.com", "fb.com"}, {"*.fb.com", "www.fb.com"},
		{"fbcdn.net", "fbcdn.net"}, {"*.fbcdn.net", "static.xx.fbcdn.net"},
		{"fbsbx.com", "fbsbx.com"}, {"*.fbsbx.com", "cdn.fbsbx.com"},
		{"meta.com", "meta.com"}, {"*.meta.com", "www.meta.com"},
		{"meta.ai", "meta.ai"}, {"*.meta.ai", "graph.meta.ai"},
	}
	matcher := buildDomainMatcherFrom(t, &conf)
	for _, rule := range rules {
		t.Run(rule.name, func(t *testing.T) {
			policy, ok := matcher.Find(rule.domain)
			if !ok {
				t.Fatalf("domain rule %q did not match %q", rule.name, rule.domain)
			}
			if policy.BlockUDP443.IsUnset() || !ShouldBlockUDP443(*policy) {
				t.Fatalf("rule %q must explicitly block UDP 443 when global setting is false", rule.name)
			}
		})
	}
}
