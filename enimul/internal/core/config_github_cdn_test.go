package core

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

// The shipped seed config is app-layer only since the learning
// rebuild: traffic rules for exit/mode selection no longer ship.
// The only seed policies allowed are semantic marks (block) plus
// the DNS gateway bootstrap host pin (infrastructure, not a rule).
func TestSeedConfigIsAppLayerOnly(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf struct {
		DomainPolicies map[string]Policy `json:"domain_policies"`
		IPPolicies     map[string]Policy `json:"ip_policies"`
	}
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}
	check := func(section string, policies map[string]Policy) {
		for key, policy := range policies {
			if key == "xwfpeb16ii.cloudflare-gateway.com" {
				if policy.Host != "cdn.rpnet.cc" {
					t.Errorf("%s: gateway bootstrap host = %q, want cdn.rpnet.cc", section, policy.Host)
				}
				continue
			}
			if policy.Mode != ModeBlock {
				t.Errorf("%s: %q mode = %s, want block-only seed", section, key, policy.Mode)
			}
			if policy.Host != "" && policy.Host != unsetString {
				t.Errorf("%s: %q carries host pin %q", section, key, policy.Host)
			}
			if policy.MapTo != "" && policy.MapTo != unsetString {
				t.Errorf("%s: %q carries map_to %q", section, key, policy.MapTo)
			}
			if policy.NAT64.IsTrue() {
				t.Errorf("%s: %q carries nat64 mark", section, key)
			}
		}
	}
	check("domain_policies", conf.DomainPolicies)
	check("ip_policies", conf.IPPolicies)
	if len(conf.DomainPolicies) == 0 {
		t.Error("seed domain_policies empty: expected block mark + gateway bootstrap")
	}
	if !strings.Contains(string(raw), `"mode": "block"`) && !strings.Contains(string(raw), `"mode":"block"`) {
		t.Error("seed lost its block mark")
	}
}
