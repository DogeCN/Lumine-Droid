package mobile

import (
	"testing"
	"time"
)

// Failure evidence in the post-start grace window is startup
// congestion, not destination behavior: it must not be recorded.
func TestLearnGraceWindowSkipsFailRecords(t *testing.T) {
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
