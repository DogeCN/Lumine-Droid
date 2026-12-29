package mobile

import (
	"path/filepath"
	"testing"
	"time"
)

func resetLearnState(t *testing.T) {
	t.Helper()
	SetWorkingDir(t.TempDir())
	learnState.Lock()
	learnState.loaded = false
	learnState.entries = make(map[string]learnEntry)
	learnState.Unlock()
}

func TestLearnStrongFailEscalatesAndWinsDecay(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("example.com", "93.184.216.34")
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelNAT64 {
		t.Fatalf("after strong fail level=%d want %d", lvl, levelNAT64)
	}
	recordStrongFail("example.com", "93.184.216.34")
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelWarp {
		t.Fatalf("after second strong fail level=%d want %d", lvl, levelWarp)
	}
	// Win at a lower level (hedged probe) drops straight to it.
	recordWin("example.com", "93.184.216.34", levelDirect)
	if lvl, _ := learnedLevel("example.com", "93.184.216.34"); lvl != levelDirect {
		t.Fatalf("after light win level=%d want %d", lvl, levelDirect)
	}
	// Wins at the remembered level decay one step per 3 wins.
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

func TestLearnExpiryAndProbeDue(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("old.example", "")
	learnState.Lock()
	e := learnState.entries["old.example"]
	e.UpdatedAt = time.Now().Add(-10 * time.Minute).Unix()
	learnState.entries["old.example"] = e
	learnState.Unlock()
	if lvl, due := learnedLevel("old.example", ""); lvl != levelNAT64 || !due {
		t.Fatalf("stale entry level=%d due=%v want NAT64/true", lvl, due)
	}
	learnState.Lock()
	e.UpdatedAt = time.Now().Add(-25 * time.Hour).Unix()
	learnState.entries["old.example"] = e
	learnState.Unlock()
	if lvl, _ := learnedLevel("old.example", ""); lvl != levelDirect {
		t.Fatalf("expired entry level=%d want direct", lvl)
	}
}

func TestLearnPersistenceRoundTrip(t *testing.T) {
	dir := t.TempDir()
	SetWorkingDir(dir)
	learnState.Lock()
	learnState.loaded = false
	learnState.entries = make(map[string]learnEntry)
	learnState.Unlock()
	recordStrongFail("persist.example", "192.0.2.1")
	// Simulate restart: drop memory, keep disk.
	learnState.Lock()
	learnState.loaded = false
	learnState.entries = make(map[string]learnEntry)
	learnState.Unlock()
	if lvl, _ := learnedLevel("persist.example", ""); lvl != levelNAT64 {
		t.Fatalf("after reload level=%d want NAT64 (file in %s)", lvl, filepath.Join(dir, learnFileName))
	}
}
