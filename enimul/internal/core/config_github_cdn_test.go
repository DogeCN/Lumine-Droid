package core

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

// The shipped seed config is app-layer only since the learning
// rebuild: traffic rules for exit/mode selection no longer ship.
// Allowed seed policies are semantic marks only:
//   - block marks (ad/tracker domains),
//   - nat64 marks for app-layer refusals — targets that reject
//     mainland IPs at the HTTP layer (AI services, Meta, Microsoft
//     login, Pixiv) cannot be fixed by L4 learning, because the TCP
//     connection succeeds and the refusal is an HTTP 403. The
//     Microsoft group also keeps its direct mode (no ClientHello
//     fragmentation needed there); the group-level nat64 mark is
//     what carries the app-layer meaning.
// plus the DNS gateway bootstrap host pin (infrastructure).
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
			isBlock := policy.Mode == ModeBlock
			isNat64Mark := policy.NAT64.IsTrue() &&
				(policy.Mode == ModeUnset || policy.Mode == ModeDirect)
			if !isBlock && !isNat64Mark {
				t.Errorf("%s: %q mode = %s nat64 = %v, want block mark or nat64 app-layer mark",
					section, key, policy.Mode, policy.NAT64.IsTrue())
			}
			if isBlock && policy.NAT64.IsTrue() {
				t.Errorf("%s: %q block mark also carries nat64", section, key)
			}
			if policy.Host != "" && policy.Host != unsetString {
				t.Errorf("%s: %q carries host pin %q", section, key, policy.Host)
			}
			if policy.MapTo != "" && policy.MapTo != unsetString {
				t.Errorf("%s: %q carries map_to %q", section, key, policy.MapTo)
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
	// The app-layer refusal marks must survive seed edits: these
	// targets reject mainland IPs over HTTP, which L4 learning can
	// never observe.
	for _, domain := range []string{
		"pixiv.net", "pximg.net",
		"chatgpt.com", "claude.ai", "openai.com",
		"facebook.com", "fbcdn.net",
		"login.microsoftonline.com", "login.live.com",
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
