package mobile

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
)

// setWarpSwitchForTest flips the global WARP switch and restores the
// previous value when the test ends.
func setWarpSwitchForTest(t *testing.T, on bool) {
	t.Helper()
	prev := lumine.WarpEnabled()
	lumine.SetWarpEnabled(on)
	t.Cleanup(func() { lumine.SetWarpEnabled(prev) })
}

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

func TestClearLearnedEntriesForgetsTableAndFile(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("example.com", "93.184.216.34")
	if lvl, _ := learnedLevel("example.com", ""); lvl != levelNAT64 {
		t.Fatalf("setup: level=%d want NAT64", lvl)
	}
	file := filepath.Join(getWorkingDir(), learnFileName)
	if _, err := os.Stat(file); err != nil {
		t.Fatalf("learning table was not persisted: %v", err)
	}

	if n := ClearLearnedEntries(); n != 2 {
		t.Fatalf("ClearLearnedEntries() = %d, want the 2 entries (domain and ip)", n)
	}
	if got := LearnedEntriesSnapshot(); len(got) != 0 {
		t.Fatalf("entries after clear: %+v", got)
	}
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelDirect {
		t.Fatalf("level after clear = %d, want direct", lvl)
	}
	if _, err := os.Stat(file); !os.IsNotExist(err) {
		t.Fatalf("learning file still on disk after clear: %v", err)
	}
	if n := ClearLearnedEntries(); n != 0 {
		t.Fatalf("second clear dropped %d entries", n)
	}
}

func TestClearLearnedEntriesWorksInsideGraceWindow(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("grace.example", "")
	learnEngineStarted() // a restart or network change freezes learning writes
	if n := ClearLearnedEntries(); n != 1 {
		t.Fatalf("ClearLearnedEntries() = %d, want 1", n)
	}
	if _, err := os.Stat(filepath.Join(getWorkingDir(), learnFileName)); !os.IsNotExist(err) {
		t.Fatalf("clear must also remove the file during grace: %v", err)
	}
	// The next process start must not resurrect the cleared table.
	learnState.Lock()
	learnState.loaded = false
	learnState.Unlock()
	if got := LearnedEntriesSnapshot(); len(got) != 0 {
		t.Fatalf("cleared entries came back from disk: %+v", got)
	}
}

func TestWarpSwitchOffCapsTheLearningLadder(t *testing.T) {
	resetLearnState(t)
	// Learn up to WARP while the switch is on.
	recordStrongFail("cap.example", "")
	learnState.Lock()
	e := learnState.entries["cap.example"]
	e.LastStrongAt = time.Now().Add(-time.Minute).Unix()
	learnState.entries["cap.example"] = e
	learnState.Unlock()
	recordStrongFail("cap.example", "")
	if lvl, _ := learnedLevel("cap.example", ""); lvl != levelWarp {
		t.Fatalf("setup: level=%d want WARP", lvl)
	}

	setWarpSwitchForTest(t, false)
	if lvl, _ := learnedLevel("cap.example", ""); lvl != levelNAT64 {
		t.Fatalf("WARP off: level=%d, want the ladder capped at NAT64", lvl)
	}
	if lvl, _ := learnDecision("cap.example", ""); lvl != levelNAT64 {
		t.Fatalf("WARP off: decision level=%d, want NAT64", lvl)
	}

	// A new strong failure must not climb past NAT64 either.
	recordStrongFail("fresh.example", "")
	learnState.Lock()
	f := learnState.entries["fresh.example"]
	f.LastStrongAt = time.Now().Add(-time.Minute).Unix()
	learnState.entries["fresh.example"] = f
	learnState.Unlock()
	recordStrongFail("fresh.example", "")
	learnState.Lock()
	stored := learnState.entries["fresh.example"].Level
	learnState.Unlock()
	if stored != levelNAT64 {
		t.Fatalf("WARP off: stored level=%d, want NAT64", stored)
	}

	// Switching WARP back on restores what was learned.
	setWarpSwitchForTest(t, true)
	if lvl, _ := learnedLevel("cap.example", ""); lvl != levelWarp {
		t.Fatalf("WARP on again: level=%d want WARP", lvl)
	}
}
