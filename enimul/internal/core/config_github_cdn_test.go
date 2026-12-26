package core

import (
	"encoding/json"
	"os"
	"testing"
)

// GitHub CDN addresses can change with DNS and geographic routing. Keep these
// policies on TLS record fragmentation, but never pin them to one stale IP.
func TestGitHubCDNPoliciesUseDNSInsteadOfFixedHost(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var conf rawDefaultConfig
	if err := json.Unmarshal(raw, &conf); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}
	matcher := buildDomainMatcherFrom(t, &conf)

	for _, domain := range []string{
		"avatars.githubusercontent.com",
		"camo.githubusercontent.com",
		"marketplace-screenshots.githubusercontent.com",
		"objects.githubusercontent.com",
		"release-assets.githubusercontent.com",
	} {
		policy, ok := matcher.Find(domain)
		if !ok {
			t.Errorf("%s: no explicit GitHub CDN policy", domain)
			continue
		}
		if policy.Mode != ModeTLSRF {
			t.Errorf("%s: mode = %s, want tls-rf", domain, policy.Mode)
		}
		if policy.Host != "" && policy.Host != unsetString {
			t.Errorf("%s: pinned host = %q; CDN must follow current DNS", domain, policy.Host)
		}
	}
}
