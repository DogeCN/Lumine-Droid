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
