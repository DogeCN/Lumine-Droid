package mobile

import (
	"testing"
	"time"
)

// Failure evidence in the post-start grace window is startup
// congestion, not destination behavior: it must not be recorded.
func TestLearnGraceWindowSkipsFailRecords(t *testing.T) {
	resetLearnState(t)
	learnState.Lock()
	saved := learnState.graceUntilUnix
	learnState.graceUntilUnix = time.Now().Add(time.Minute).Unix()
	learnState.Unlock()
	t.Cleanup(func() {
		learnState.Lock()
		learnState.graceUntilUnix = saved
		learnState.Unlock()
	})

	const key = "grace-probe.example"
	learnState.Lock()
	delete(learnState.entries, key)
	learnState.Unlock()

	recordStrongFail(key, "")
	recordWeakFail(key)
	recordModeFail(key)

	lvl, _ := learnedLevel(key, "")
	if lvl != levelDirect {
		t.Errorf("grace-window fails escalated %q to level %d, want direct", key, lvl)
	}

	// After the window closes the same evidence records again.
	learnState.Lock()
	learnState.graceUntilUnix = time.Now().Add(-time.Minute).Unix()
	learnState.Unlock()
	recordStrongFail(key, "")
	if lvl, _ = learnedLevel(key, ""); lvl != levelNAT64 {
		t.Errorf("post-grace strong fail: level=%d, want NAT64", lvl)
	}
}

// Parallel flows failing together are one outage: the second
// strong fail inside the cooldown window must not escalate again.
func TestLearnStrongFailCooldown(t *testing.T) {
	resetLearnState(t)
	learnState.Lock()
	learnState.graceUntilUnix = 0
	const key = "cooldown-probe.example"
	delete(learnState.entries, key)
	learnState.Unlock()
	t.Cleanup(func() {
		learnState.Lock()
		delete(learnState.entries, key)
		learnState.Unlock()
	})

	recordStrongFail(key, "")
	recordStrongFail(key, "")
	if lvl, _ := learnedLevel(key, ""); lvl != levelNAT64 {
		t.Fatalf("after back-to-back strong fails: level=%d, want NAT64 (cooldown)", lvl)
	}

	// Past the cooldown the next strong fail escalates again.
	learnState.Lock()
	e := learnState.entries[key]
	e.LastStrongAt = time.Now().Add(-time.Minute).Unix()
	learnState.entries[key] = e
	learnState.Unlock()
	recordStrongFail(key, "")
	if lvl, _ := learnedLevel(key, ""); lvl != levelWarp {
		t.Errorf("after cooldown expiry: level=%d, want WARP", lvl)
	}
}
