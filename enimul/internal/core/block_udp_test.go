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
