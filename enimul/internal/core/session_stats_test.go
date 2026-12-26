package core

import (
	"net"
	"testing"
)

func TestSessionConnectionStatsTrackOpenAndClose(t *testing.T) {
	tcpBefore := SnapshotStats().ActiveTCPConns
	left, right := net.Pipe()
	wrappedTCP := NewSessionConn(left)
	if got := SnapshotStats().ActiveTCPConns; got != tcpBefore+1 {
		t.Fatalf("active TCP connections after open = %d, want %d", got, tcpBefore+1)
	}
	if err := wrappedTCP.Close(); err != nil {
		t.Fatalf("close wrapped TCP connection: %v", err)
	}
	_ = wrappedTCP.Close()
	_ = right.Close()
	if got := SnapshotStats().ActiveTCPConns; got != tcpBefore {
		t.Fatalf("active TCP connections after close = %d, want %d", got, tcpBefore)
	}

	udpBefore := SnapshotStats().ActiveUDPConns
	packet, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen for UDP stats test: %v", err)
	}
	wrappedUDP := NewSessionPacketConn(packet)
	if got := SnapshotStats().ActiveUDPConns; got != udpBefore+1 {
		t.Fatalf("active UDP connections after open = %d, want %d", got, udpBefore+1)
	}
	if err := wrappedUDP.Close(); err != nil {
		t.Fatalf("close wrapped UDP connection: %v", err)
	}
	_ = wrappedUDP.Close()
	if got := SnapshotStats().ActiveUDPConns; got != udpBefore {
		t.Fatalf("active UDP connections after close = %d, want %d", got, udpBefore)
	}
}
