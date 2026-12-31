package core

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

// The shipped seed config carries the full rule table again: rules
// are the primary routing mechanism (host pins, IP redirects and
// desync parameters included), and runtime exit learning is only a
// fallback for traffic no rule matches. Guard the invariants that
// must hold regardless of table edits:
//   - the DNS gateway bootstrap host pin (infrastructure),
//   - the block mark survives and never combines with nat64,
//   - a group never both pins a host and opts into NAT64 (the pin
//     names a concrete endpoint; NAT64 synthesis would rewrite it),
//   - the app-layer refusal marks survive: targets that reject
//     mainland IPs at the HTTP layer (AI services, Meta, Microsoft
//     login, Pixiv) cannot be fixed by L4 learning, because the TCP
//     connection succeeds and the refusal is an HTTP 403. Pixiv
//     joins the list with the plain nat64 mark over real DNS: its
//     origin-IP pins rotted when Pixiv moved behind Cloudflare, and
//     the WARP egress country is refused by its app layer.
func TestSeedConfigShipsFullRuleTable(t *testing.T) {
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
			if policy.Mode == ModeBlock && policy.NAT64.IsTrue() {
				t.Errorf("%s: %q block mark also carries nat64", section, key)
			}
			if policy.NAT64.IsTrue() && policy.Host != "" && policy.Host != unsetString {
				t.Errorf("%s: %q carries both nat64 and host pin %q", section, key, policy.Host)
			}
		}
	}
	check("domain_policies", conf.DomainPolicies)
	check("ip_policies", conf.IPPolicies)
	if len(conf.DomainPolicies) == 0 {
		t.Error("seed domain_policies empty: expected the full shipped rule table")
	}
	if !strings.Contains(string(raw), `"mode": "block"`) && !strings.Contains(string(raw), `"mode":"block"`) {
		t.Error("seed lost its block mark")
	}
	for _, domain := range []string{
		"chatgpt.com", "claude.ai", "openai.com",
		"facebook.com", "fbcdn.net",
		"login.microsoftonline.com", "login.live.com",
		"pixiv.net", "pximg.net",
	} {
		found := false
		for key, policy := range conf.DomainPolicies {
			for _, pattern := range strings.Split(key, ";") {
				if pattern == domain && policy.NAT64.IsTrue() {
					found = true
				}
			}
		}
		if !found {
			t.Errorf("seed lost app-layer nat64 mark for %s", domain)
		}
	}
}
