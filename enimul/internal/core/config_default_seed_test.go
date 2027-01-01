package core

import (
	"encoding/json"
	"os"
	"reflect"
	"sort"
	"strings"
	"testing"

	"github.com/lzpls/enimul/internal/addrtrie"
)

const configDefaultPath = "../../../android/app/src/main/assets/config_default.json"

// shippedNAT64Nodes is the exact default pool shipped in
// config_default.json and docs/config_lean.json: the three well-known
// NAT64 prefixes, in failover order. Rules only opt in or out with
// "nat64": true/false and never name a prefix themselves.
var shippedNAT64Nodes = []NAT64Node{
	{Name: "level66", Prefix: "2001:67c:2960:6464::"},
	{Name: "nat64.net", Prefix: "2a01:4f9:c010:3f02:64::"},
	{Name: "ZTVI", Prefix: "2602:fc59:11:64::"},
}

type rawDefaultConfig struct {
	DNS            DNSConfig         `json:"dns"`
	NAT64Nodes     []NAT64Node       `json:"nat64_nodes"`
	DefaultPolicy  Policy            `json:"default_policy"`
	DomainPolicies map[string]Policy `json:"domain_policies"`
	BlockUDP443    bool              `json:"block_udp_443"`
}

func loadRawDefaultConfig(t *testing.T) *rawDefaultConfig {
	t.Helper()
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}
	return &conf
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

// probeName returns a concrete hostname a pattern should answer for:
// exact patterns probe themselves, "*.suffix" probes a synthetic label.
func probeName(pattern string) (string, bool) {
	switch {
	case pattern == "*":
		return "", false
	case strings.HasPrefix(pattern, "*."):
		rest := pattern[2:]
		if strings.Contains(rest, "*") {
			return "", false
		}
		return "probe." + rest, true
	case strings.Contains(pattern, "*"):
		return "", false
	default:
		return pattern, true
	}
}

// TestConfigDefaultSeedInvariants audits the shipped seed config
// generically, without assuming anything about individual sites:
//
//   - default_policy stays NAT64-unset, so unmatched traffic is never
//     force-routed through the pool;
//   - every rule that opts into NAT64 actually resolves through the
//     matcher (no broader pattern silently steals its patterns) and
//     keeps the opt-in after merging with default_policy;
//   - every host-pinned exact pattern resolves to its own pinned host
//     (CDN-shared IPs would otherwise send the traffic to the wrong
//     endpoint);
//   - the shipped node pool is exactly the three defaults, all valid /96.
func TestConfigDefaultSeedInvariants(t *testing.T) {
	conf := loadRawDefaultConfig(t)

	if !conf.DefaultPolicy.NAT64.IsUnset() {
		t.Fatalf("default_policy nat64 must stay unset so fallbacks keep working, got %v", conf.DefaultPolicy.NAT64)
	}
	if !reflect.DeepEqual(conf.NAT64Nodes, shippedNAT64Nodes) {
		t.Errorf("nat64_nodes = %+v, want shipped defaults %+v", conf.NAT64Nodes, shippedNAT64Nodes)
	}
	for _, n := range conf.NAT64Nodes {
		if _, err := parseNAT64Prefix(n.Prefix); err != nil {
			t.Errorf("nat64 node %q prefix %q invalid: %v", n.Name, n.Prefix, err)
		}
	}

	matcher := buildDomainMatcherFrom(t, conf)
	for patterns, policy := range conf.DomainPolicies {
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, pattern := range expandPattern(elem) {
				probe, ok := probeName(pattern)
				if !ok {
					continue
				}
				got, found := matcher.Find(probe)
				if !found {
					t.Errorf("pattern %q (probe %q) matched no rule", pattern, probe)
					continue
				}
				if policy.NAT64.IsTrue() {
					if merged := mergePolicies(got, &conf.DefaultPolicy); !merged.NAT64.IsTrue() {
						t.Errorf("pattern %q: NAT64 opt-in lost after merge: %v", pattern, merged.NAT64)
					}
				}
				if !strings.Contains(pattern, "*") && policy.Host != unsetString && policy.Host != "" && got.Host != policy.Host {
					t.Errorf("pattern %q: host pin %q resolved to %q", pattern, policy.Host, got.Host)
				}
			}
		}
	}
}

func TestConfigDefaultSeedCriticalRoutes(t *testing.T) {
	conf := loadRawDefaultConfig(t)
	if !conf.BlockUDP443 {
		t.Fatal("global block_udp_443 must remain true")
	}
	matcher := buildDomainMatcherFrom(t, conf)

	for _, host := range []string{
		"pixiv.net", "www.pixiv.net", "imp.pixiv.net", "pximg.net",
		"i.pximg.net", "a.pixiv.org", "d.pixiv.org",
	} {
		policy, found := matcher.Find(host)
		if !found || policy.Mode != ModeWarp {
			t.Errorf("Pixiv host %q policy=%+v found=%v, want explicit WARP", host, policy, found)
		}
	}

	for _, host := range []string{
		"youtube.com", "www.youtube.com", "youtu.be", "ytimg.com",
		"youtubei.googleapis.com", "googlevideo.com", "video.googlevideo.com",
	} {
		policy, found := matcher.Find(host)
		if !found || policy.Mode != ModeWarp || policy.BlockUDP443 != BoolFalse {
			t.Errorf("media host %q policy=%+v found=%v, want WARP with UDP/443 allowed", host, policy, found)
		}
	}

	for _, host := range []string{"arena.ai", "www.arena.ai", "chatgpt.com", "www.openai.com"} {
		policy, found := matcher.Find(host)
		if !found || policy.Mode != ModeTLSRF || !policy.NAT64.IsTrue() {
			t.Errorf("Arena host %q policy=%+v found=%v, want TLS-RF + NAT64", host, policy, found)
		}
	}

	// The exact telemetry Block wins at the apex; the more specific
	// wildcard direct rule remains valid for subdomains only.
	if policy, found := matcher.Find("nav-edge.smartscreen.microsoft.com"); !found || policy.Mode != ModeBlock {
		t.Errorf("Smartscreen apex policy=%+v found=%v, want Block", policy, found)
	}
	if policy, found := matcher.Find("foo.nav-edge.smartscreen.microsoft.com"); !found || policy.Mode != ModeDirect {
		t.Errorf("Smartscreen subdomain policy=%+v found=%v, want direct", policy, found)
	}
}

// TestDomainMatcherPrecedenceSynthetic pins matcher precedence with
// synthetic patterns (Host doubles as the identity marker): exact rules
// beat wildcards, and the deepest wildcard wins.
func TestDomainMatcherPrecedenceSynthetic(t *testing.T) {
	conf := &rawDefaultConfig{
		DomainPolicies: map[string]Policy{
			"example.com":       {Host: "exact"},
			"*.example.com":     {Host: "wild"},
			"*.sub.example.com": {Host: "deep"},
		},
	}
	matcher := buildDomainMatcherFrom(t, conf)

	cases := map[string]string{
		"example.com":       "exact",
		"www.example.com":   "wild",
		"sub.example.com":   "wild",
		"a.sub.example.com": "deep",
	}
	for host, want := range cases {
		got, ok := matcher.Find(host)
		if !ok || got.Host != want {
			t.Fatalf("%s: got %+v ok=%v, want marker %q", host, got, ok, want)
		}
	}
}
