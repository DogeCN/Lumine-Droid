package core

import (
	"encoding/json"
	"testing"
)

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

func TestConfigBlockUDP443DefaultTrue(t *testing.T) {
	for _, tc := range []struct {
		name string
		json string
		want bool
	}{
		{"missing", `{}`, true},
		{"null", `{"block_udp_443":null}`, true},
		{"explicit false", `{"block_udp_443":false}`, false},
		{"explicit true", `{"block_udp_443":true}`, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var conf Config
			if err := json.Unmarshal([]byte(tc.json), &conf); err != nil {
				t.Fatal(err)
			}
			if conf.BlockUDP443 != tc.want {
				t.Fatalf("BlockUDP443 = %v, want %v", conf.BlockUDP443, tc.want)
			}
		})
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

func TestConfigWarpEnabledDefaultTrue(t *testing.T) {
	for _, tc := range []struct {
		name string
		json string
		want bool
	}{
		{"missing", `{}`, true},
		{"null", `{"warp_enabled":null}`, true},
		{"explicit false", `{"warp_enabled":false}`, false},
		{"explicit true", `{"warp_enabled":true}`, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var conf Config
			if err := json.Unmarshal([]byte(tc.json), &conf); err != nil {
				t.Fatal(err)
			}
			if conf.WarpEnabled != tc.want {
				t.Fatalf("WarpEnabled = %v, want %v", conf.WarpEnabled, tc.want)
			}
		})
	}
}

func TestWarpSwitchFollowsLoadedConfig(t *testing.T) {
	old := warpDisabled.Load()
	defer warpDisabled.Store(old)
	load := func(body string) {
		t.Helper()
		var conf Config
		if err := json.Unmarshal([]byte(body), &conf); err != nil {
			t.Fatal(err)
		}
		conf.publishSwitches()
	}
	load(`{"warp_enabled": false}`)
	if WarpEnabled() {
		t.Fatal("warp_enabled=false must turn the global WARP switch off")
	}
	load(`{}`)
	if !WarpEnabled() {
		t.Fatal("an absent warp_enabled must keep WARP on")
	}
}
