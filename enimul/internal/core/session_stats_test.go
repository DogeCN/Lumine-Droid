package core

import (
	"io"
	"net"
	"testing"
	"time"
)

// Regression: ResetStats zeroes the gauges at core (re)start while
// the previous engine's conns close asynchronously afterwards; the
// gauge must floor at zero instead of going negative (the home
// badge showed a negative TCP count).
func TestSessionConnWinRequiresResponseBytes(t *testing.T) {
	t.Run("first response bytes", func(t *testing.T) {
		server, client := net.Pipe()
		defer client.Close()
		wins := 0
		conn := NewSessionConnFull(server, nil, "test", nil, func() { wins++ })
		defer conn.Close()
		_ = server.SetDeadline(time.Now().Add(2 * time.Second))

		writeDone := make(chan error, 1)
		go func() {
			_, err := client.Write([]byte("response"))
			writeDone <- err
		}()
		buf := make([]byte, 16)
		n, err := conn.Read(buf)
		if err != nil || n == 0 {
			t.Fatalf("Read = n %d, err %v; want response bytes", n, err)
		}
		if wins != 1 {
			t.Fatalf("win callbacks=%d, want 1 after first response", wins)
		}
		if err := <-writeDone; err != nil {
			t.Fatal(err)
		}
	})

	t.Run("EOF is not a win", func(t *testing.T) {
		server, client := net.Pipe()
		wins := 0
		conn := NewSessionConnFull(server, nil, "test", nil, func() { wins++ })
		defer conn.Close()
		_ = client.Close()
		buf := make([]byte, 1)
		n, err := conn.Read(buf)
		if n != 0 || err != io.EOF {
			t.Fatalf("Read = n %d, err %v; want EOF", n, err)
		}
		if wins != 0 {
			t.Fatalf("win callbacks=%d after EOF, want 0", wins)
		}
	})
}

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
