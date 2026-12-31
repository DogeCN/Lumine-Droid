package core

import (
	"net"
	"testing"
)

// Regression: ResetStats zeroes the gauges at core (re)start while
// the previous engine's conns close asynchronously afterwards; the
// gauge must floor at zero instead of going negative (the home
// badge showed a negative TCP count).
func TestActiveGaugeFloorsAtZeroAfterReset(t *testing.T) {
	ResetStats()
	a, b := net.Pipe()
	defer b.Close()
	conn := NewSessionConn(a)
	if got := SnapshotStats().TCPActive; got != 1 {
		t.Fatalf("after wrap: tcp_active=%d, want 1", got)
	}
	ResetStats()
	if err := conn.Close(); err != nil {
		t.Fatal(err)
	}
	if got := SnapshotStats().TCPActive; got != 0 {
		t.Fatalf("after reset+close: tcp_active=%d, want 0", got)
	}
	// Double close must not decrement twice either.
	if err := conn.Close(); err != nil {
		t.Fatal(err)
	}
	if got := SnapshotStats().TCPActive; got != 0 {
		t.Fatalf("after double close: tcp_active=%d, want 0", got)
	}
}
