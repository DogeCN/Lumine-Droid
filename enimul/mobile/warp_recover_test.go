package mobile

import "testing"

// A panic in a background WARP goroutine must be recovered and
// logged, never propagate and kill the process. This was the
// observed "tap Stop -> app vanishes to the launcher" failure:
// stopWarpRoute spawned client.Stop() in an unguarded goroutine.
func TestRecoverPanicLogSwallowsPanic(t *testing.T) {
	func() {
		defer recoverPanicLog("test background goroutine")
		panic("simulated warp-sdk teardown panic")
	}()
}

func TestStopWarpClientQuietlyNilSafe(t *testing.T) {
	stopWarpClientQuietly(nil) // must not panic
}

// The status badge must not flip to failed on a handful of probe
// flakes: only the sustained-failure pause threshold (or a dead
// runner) reports failed.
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
