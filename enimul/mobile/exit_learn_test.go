package mobile

import (
	"testing"
	"time"
)

func resetLearnState(t *testing.T) {
	t.Helper()
	SetWorkingDir(t.TempDir())
	learnState.Lock()
	learnState.loaded = false
	learnState.seq = 0
	learnState.graceUntilUnix = 0
	learnState.entries = make(map[string]learnEntry)
	learnState.Unlock()
}

func TestLearnStrongFailEscalatesAndWinsDecay(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("example.com", "93.184.216.34")
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelNAT64 {
		t.Fatalf("after strong fail level=%d want %d", lvl, levelNAT64)
	}
	// Back-to-back strong fails are one outage (cooldown): no
	// second escalation until the window passes.
	recordStrongFail("example.com", "93.184.216.34")
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelNAT64 {
		t.Fatalf("after cooled-down second strong fail level=%d want %d", lvl, levelNAT64)
	}
	learnState.Lock()
	for _, k := range []string{"example.com", "93.184.216.34"} {
		e := learnState.entries[k]
		e.LastStrongAt = time.Now().Add(-time.Minute).Unix()
		learnState.entries[k] = e
	}
	learnState.Unlock()
	recordStrongFail("example.com", "93.184.216.34")
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelWarp {
		t.Fatalf("after post-cooldown strong fail level=%d want %d", lvl, levelWarp)
	}
	recordWin("example.com", "93.184.216.34", levelDirect)
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelDirect {
		t.Fatalf("after light win level=%d want %d", lvl, levelDirect)
	}
	learnState.Lock()
	for _, k := range []string{"example.com", "93.184.216.34"} {
		e := learnState.entries[k]
		e.LastStrongAt = time.Now().Add(-time.Minute).Unix()
		learnState.entries[k] = e
	}
	learnState.Unlock()
	recordStrongFail("example.com", "93.184.216.34")
	for i := 0; i < 3; i++ {
		recordWin("example.com", "93.184.216.34", levelNAT64)
	}
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelDirect {
		t.Fatalf("after 3 wins at level level=%d want %d", lvl, levelDirect)
	}
}

func TestLearnWeakFailNeedsTwo(t *testing.T) {
	resetLearnState(t)
	recordWeakFail("weak.example")
	if lvl, _ := learnedLevel("weak.example", ""); lvl != levelDirect {
		t.Fatalf("one weak fail level=%d want direct", lvl)
	}
	recordWeakFail("weak.example")
	if lvl, _ := learnedLevel("weak.example", ""); lvl != levelNAT64 {
		t.Fatalf("two weak fails level=%d want NAT64", lvl)
	}
}

func TestLearnProbeDueCountsFlowsNotWallClock(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("probe.example", "")
	// Wall-clock age alone must not make the probe due: jumping the
	// updated-at stamp into the past changes nothing.
	learnState.Lock()
	e := learnState.entries["probe.example"]
	e.UpdatedAt = time.Now().Add(-time.Hour).Unix()
	learnState.entries["probe.example"] = e
	learnState.Unlock()
	if _, due := learnTouch("probe.example", ""); due {
		t.Fatal("probe due before any same-key flow")
	}
	learnTouch("probe.example", "")
	if _, due := learnTouch("probe.example", ""); !due {
		t.Fatal("probe not due after 3 same-key flows")
	}
	// Probe consumed: next touch starts counting again.
	if _, due := learnTouch("probe.example", ""); due {
		t.Fatal("probe due again immediately after consumption")
	}
}

func TestLearnExpiryCountsFlows(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("old.example", "")
	learnState.Lock()
	learnState.seq = learnMaxSeq + 5
	e := learnState.entries["old.example"]
	e.Seq = learnState.seq - learnMaxSeq - 1
	learnState.entries["old.example"] = e
	learnState.Unlock()
	if lvl, _ := learnedLevel("old.example", ""); lvl != levelDirect {
		t.Fatalf("seq-expired entry level=%d want direct", lvl)
	}
	// Legacy entries (seq 0) fall back to the 30-day wall clock.
	learnState.Lock()
	learnState.entries["legacy.example"] = learnEntry{
		Level:     levelWarp,
		UpdatedAt: time.Now().Add(-31 * 24 * time.Hour).Unix(),
	}
	learnState.Unlock()
	if lvl, _ := learnedLevel("legacy.example", ""); lvl != levelDirect {
		t.Fatalf("wall-expired legacy entry level=%d want direct", lvl)
	}
}

func TestLearnModeShift(t *testing.T) {
	resetLearnState(t)
	recordModeFail("mode.example")
	if modeShifted("mode.example") {
		t.Fatal("shifted after one pre-response reset")
	}
	recordModeFail("mode.example")
	if !modeShifted("mode.example") {
		t.Fatal("not shifted after two pre-response resets")
	}
	for i := 0; i < 5; i++ {
		recordModeWin("mode.example")
	}
	if modeShifted("mode.example") {
		t.Fatal("shift did not decay after 5 wins")
	}
}

func TestLearnPersistenceRoundTrip(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("persist.example", "192.0.2.1")
	learnState.Lock()
	learnState.loaded = false
	learnState.entries = make(map[string]learnEntry)
	learnState.Unlock()
	if lvl, _ := learnedLevel("persist.example", ""); lvl != levelNAT64 {
		t.Fatalf("after reload level=%d want NAT64", lvl)
	}
}
