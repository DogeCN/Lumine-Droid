package mobile

import (
	"context"
	"errors"
	"testing"
	"time"
)

func installFakeWarpRoute(t *testing.T) (cancelled func() bool) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	state := &warpRouteState{ctx: ctx, cancel: cancel}
	warpRouteMu.Lock()
	prev := warpRoute
	warpRoute = state
	warpRouteMu.Unlock()
	t.Cleanup(func() {
		cancel()
		warpRouteMu.Lock()
		warpRoute = prev
		warpRouteMu.Unlock()
	})
	return func() bool { return ctx.Err() != nil }
}

func TestWarpSwitchOffStopsTheRouteAndFailsDialsFast(t *testing.T) {
	cancelled := installFakeWarpRoute(t)
	setWarpSwitchForTest(t, false)

	applyWarpSwitch()
	if !cancelled() {
		t.Fatal("switching WARP off must cancel the running tunnel")
	}
	if warpRouteRunning() {
		t.Fatal("the route state must be gone once WARP is off")
	}
	if got := WarpRouteStatus(); got != "off" {
		t.Fatalf("WarpRouteStatus = %q, want off", got)
	}

	started := time.Now()
	_, err := currentWarpRouteWait(context.Background())
	if !errors.Is(err, errWarpDisabled) {
		t.Fatalf("dial error = %v, want errWarpDisabled", err)
	}
	if time.Since(started) > 500*time.Millisecond {
		t.Fatalf("a disabled WARP route must fail at once, took %v (the readiness wait is %v)",
			time.Since(started), warpReadyWait)
	}

	// Manual retry and ensure are no-ops while the switch is off.
	RetryWarpRoute()
	EnsureWarpRoute()
	if warpRouteRunning() {
		t.Fatal("retry/ensure must not start a tunnel while WARP is off")
	}
}

func TestWarpSwitchOnKeepsALiveRoute(t *testing.T) {
	cancelled := installFakeWarpRoute(t)
	setWarpSwitchForTest(t, true)
	applyWarpSwitch()
	if cancelled() || !warpRouteRunning() {
		t.Fatal("a live tunnel must survive a reload with WARP on")
	}
}
