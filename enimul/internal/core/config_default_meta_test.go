package core

import (
	"encoding/json"
	"os"
	"testing"
)

func TestDefaultMetaPoliciesExplicitlyBlockUDP443(t *testing.T) {
	data, err := os.ReadFile("../../../android/app/src/main/assets/config_default.json")
	if err != nil {
		t.Fatalf("read default config: %v", err)
	}

	var config Config
	if err := json.Unmarshal(data, &config); err != nil {
		t.Fatalf("parse default config: %v", err)
	}

	oldGlobal := globalBlockUDP443.Load()
	globalBlockUDP443.Store(false)
	defer globalBlockUDP443.Store(oldGlobal)

	rules := []string{
		"facebook.com", "*.facebook.com",
		"facebook.net", "*.facebook.net",
		"fb.com", "*.fb.com",
		"fbcdn.net", "*.fbcdn.net",
		"fbsbx.com", "*.fbsbx.com",
		"meta.com", "*.meta.com",
		"meta.ai", "*.meta.ai",
	}
	for _, rule := range rules {
		t.Run(rule, func(t *testing.T) {
			policy, ok := config.DomainPolicies[rule]
			if !ok {
				t.Fatalf("domain rule %q missing from default config", rule)
			}
			if policy.BlockUDP443.IsUnset() || !ShouldBlockUDP443(policy) {
				t.Fatalf("rule %q must explicitly block UDP 443 even when global setting is false", rule)
			}
		})
	}
}
