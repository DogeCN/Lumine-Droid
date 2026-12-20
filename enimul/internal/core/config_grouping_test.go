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
// its exact JSON policy. The fingerprints are from the ungrouped config at
// a05b1c2; changing a rule or its policy requires an intentional fixture update.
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
		section       string
		groups        int
		patterns      int
		maxKeyBytes   int
		wantFingerprint string
	}{
		{"domain_policies", 94, 612, 400, "db50f840e04abb3611387d46a73beeb39144be8619ba172477e91b7cda9c41db"},
		{"ip_policies", 7, 165, 1400, "a7bc4592397645674bacc6d389c39bdc51e126825607b05de7d17eb56fcdb0a5"},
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
