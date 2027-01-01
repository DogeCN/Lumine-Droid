package mobile

import "testing"

// A panic in a background WARP goroutine must be recovered and
// logged, never propagate and kill the process. This was the
// observed "tap Stop -> app vanishes to the launcher" failure:
// background cleanup goroutines must never be unguarded.
func TestRecoverPanicLogSwallowsPanic(t *testing.T) {
	func() {
		defer recoverPanicLog("test background goroutine")
		panic("simulated masque teardown panic")
	}()
}

func TestStopMasqueServerQuietlyNilSafe(t *testing.T) {
	stopMasqueServerQuietly(nil) // must not panic
}

// The status badge must not flip to failed on a handful of probe
// flakes: only the sustained-failure pause threshold (or a dead
// runner) reports failed.
func TestWarpProbeFailureRotatesEverySustainedWindow(t *testing.T) {
	state := &warpRouteState{}
	state.ready.Store(true)

	for i := 0; i < warpProbePauseFailures-1; i++ {
		_, rotate, _ := state.recordProbeFailure()
		if rotate {
			t.Fatalf("rotated before threshold at failure %d", i+1)
		}
	}
	_, rotate, becamePaused := state.recordProbeFailure()
	if !rotate || !becamePaused {
		t.Fatalf("first sustained failure window = rotate %v paused %v", rotate, becamePaused)
	}

	// ready is false now. A second window must still rotate; gating the
	// operation on ready.Swap(false) would incorrectly stop here.
	for i := 0; i < warpProbePauseFailures; i++ {
		_, rotate, becamePaused = state.recordProbeFailure()
	}
	if !rotate || becamePaused {
		t.Fatalf("second sustained failure window = rotate %v paused %v", rotate, becamePaused)
	}
}

func TestWarpRouteStatusProbeThreshold(t *testing.T) {
	warpRouteMu.Lock()
	old := warpRoute
	state := &warpRouteState{}
	state.everReady.Store(true)
	warpRoute = state
	warpRouteMu.Unlock()
	warpRouteFailed.Store(false)
	defer func() {
		warpRouteMu.Lock()
		warpRoute = old
		warpRouteMu.Unlock()
		warpRouteFailed.Store(false)
	}()

	state.probeFailures.Store(warpProbePauseFailures - 1)
	if got := WarpRouteStatus(); got == "failed" {
		t.Errorf("status = %q at %d probe failures, want not failed yet", got, warpProbePauseFailures-1)
	}
	state.probeFailures.Store(warpProbePauseFailures)
	if got := WarpRouteStatus(); got != "failed" {
		t.Errorf("status = %q at %d probe failures, want failed", got, warpProbePauseFailures)
	}

	state.probeFailures.Store(0)
	state.runnerDead.Store(true)
	if got := WarpRouteStatus(); got != "failed" {
		t.Errorf("status = %q with dead runner, want failed", got)
	}
}
