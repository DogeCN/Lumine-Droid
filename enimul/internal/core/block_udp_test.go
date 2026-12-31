package core

import "testing"

// The global UDP/443 drop switch follows the top-level config value
// loaded by LoadConfig (covered by the seed test); here we pin the
// accessor semantics: off unless explicitly enabled.
func TestBlockUDP443GlobalSwitch(t *testing.T) {
	old := globalBlockUDP443.Load()
	defer globalBlockUDP443.Store(old)

	globalBlockUDP443.Store(false)
	if ShouldBlockUDP443() {
		t.Fatal("expected UDP/443 allowed when the global switch is off")
	}
	globalBlockUDP443.Store(true)
	if !ShouldBlockUDP443() {
		t.Fatal("expected UDP/443 blocked when the global switch is on")
	}
}

func TestPolicyBlockUDP443Effective(t *testing.T) {
	cases := []struct {
		name   string
		policy Policy
		global bool
		want   bool
	}{
		{"unset follows global on", Policy{}, true, true},
		{"unset follows global off", Policy{}, false, false},
		{"explicit block wins over global off", Policy{BlockUDP443: BoolTrue}, false, true},
		{"explicit allow wins over global on", Policy{BlockUDP443: BoolFalse}, true, false},
	}
	for _, tc := range cases {
		if got := tc.policy.BlockUDP443Effective(tc.global); got != tc.want {
			t.Errorf("%s: got %v, want %v", tc.name, got, tc.want)
		}
	}
}
