package core

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"sort"
	"strings"
	"testing"
)

// TestDefaultConfigRuleGroupingPreservesPolicyMap guards the storage/UI-size
// optimization: semicolon grouping must preserve every original pattern and
// its exact JSON policy. The fingerprints cover the shipped grouped config;
// intentional policy corrections require an explicit fixture update.
func TestDefaultConfigRuleGroupingPreservesPolicyMap(t *testing.T) {
	raw, err := os.ReadFile(configDefaultPath)
	if err != nil {
		t.Fatalf("read %s: %v", configDefaultPath, err)
	}
	var document map[string]json.RawMessage
	if err := json.Unmarshal(raw, &document); err != nil {
		t.Fatalf("parse %s: %v", configDefaultPath, err)
	}

	tests := []struct {
		section         string
		groups          int
		patterns        int
		maxKeyBytes     int
		wantFingerprint string
	}{
		{"domain_policies", 5, 49, 400, "3b9d4c6c3413588f6ada6b9e68182bb03e4135cea01c577b4929d7777f13d0c8"},
		{"ip_policies", 0, 0, 1400, "01ba4719c80b6fe911b091a7c05124b64eeece964e09c058ef8f9805daca546b"},
	}

	for _, tc := range tests {
		t.Run(tc.section, func(t *testing.T) {
			var groups map[string]json.RawMessage
			if err := json.Unmarshal(document[tc.section], &groups); err != nil {
				t.Fatalf("parse %s: %v", tc.section, err)
			}
			if len(groups) != tc.groups {
				t.Fatalf("stored %s groups = %d, want %d", tc.section, len(groups), tc.groups)
			}

			seen := make(map[string]struct{}, tc.patterns)
			entries := make([]string, 0, tc.patterns)
			for groupedKey, rawPolicy := range groups {
				if len(groupedKey) > tc.maxKeyBytes {
					t.Errorf("grouped key is %d bytes, max is %d", len(groupedKey), tc.maxKeyBytes)
				}
				var policy any
				if err := json.Unmarshal(rawPolicy, &policy); err != nil {
					t.Fatalf("parse policy for %q: %v", groupedKey, err)
				}
				canonicalPolicy, err := json.Marshal(policy)
				if err != nil {
					t.Fatalf("canonicalize policy for %q: %v", groupedKey, err)
				}
				for _, pattern := range strings.Split(groupedKey, ";") {
					if pattern == "" {
						t.Fatalf("empty pattern in grouped key %q", groupedKey)
					}
					if _, exists := seen[pattern]; exists {
						t.Fatalf("pattern %q appears in multiple groups", pattern)
					}
					seen[pattern] = struct{}{}
					entries = append(entries, tc.section+"\x00"+pattern+"\x00"+string(canonicalPolicy))
				}
			}
			if len(seen) != tc.patterns {
				t.Fatalf("expanded %s patterns = %d, want %d", tc.section, len(seen), tc.patterns)
			}
			sort.Strings(entries)
			sum := sha256.Sum256([]byte(strings.Join(entries, "\n") + "\n"))
			got := hex.EncodeToString(sum[:])
			if got != tc.wantFingerprint {
				t.Fatalf("%s expanded policy fingerprint = %s, want %s", tc.section, got, tc.wantFingerprint)
			}
		})
	}
}
