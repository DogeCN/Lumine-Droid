package core

import (
	"bufio"
	"io"
	"net"
	"testing"
	"time"

	"github.com/lzpls/enimul/internal/dial"
)

func init() {
	// handleTLS dials through the package-level dialer, which LoadConfig
	// normally initializes; tests never load a config.
	_ = dial.SetLocalAddr(dial.BindingOption{})
	dial.SetLogger(newLogger("[dial-test] "))
}

// startLoopbackTarget accepts one connection and captures whatever the
// tunnel forwards to it.
func startLoopbackTarget(t *testing.T) (addr string, received func() []byte, cleanup func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	got := make(chan []byte, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			got <- nil
			return
		}
		defer conn.Close()
		data, _ := io.ReadAll(conn)
		got <- data
	}()
	done := func() []byte {
		select {
		case data := <-got:
			return data
		case <-time.After(5 * time.Second):
			return nil
		}
	}
	return ln.Addr().String(), done, func() { ln.Close() }
}

func TestHandleTLSGarbageRecordPassthrough(t *testing.T) {
	target, received, cleanup := startLoopbackTarget(t)
	defer cleanup()

	cli, server := net.Pipe()
	defer cli.Close()
	defer server.Close()

	// Valid TLS record framing, but the payload is not a ClientHello:
	// sniffing must forward the bytes untouched instead of dropping
	// the connection.
	record := append([]byte{0x16, 0x03, 0x01, 0x00, 0x05}, []byte("hello")...)
	go func() {
		_, _ = cli.Write(record)
	}()

	br := bufio.NewReader(server)
	p := &Policy{ConnectTimeout: 2 * time.Second}
	dstConn, ok := handleTLS(testLogger, len(record), p, "127.0.0.1", target, target, "443", br, server, nil)
	if !ok {
		t.Fatal("handleTLS must pass through unparseable records, got ok=false")
	}
	if dstConn == nil {
		t.Fatal("handleTLS passthrough returned nil conn")
	}
	dstConn.Close()
	cli.Close()

	if data := received(); string(data) != string(record) {
		t.Fatalf("target received %q, want the original record %q", data, record)
	}
}

func TestHandleTLSPartialRecordPassthrough(t *testing.T) {
	target, received, cleanup := startLoopbackTarget(t)
	defer cleanup()

	cli, server := net.Pipe()
	defer server.Close()

	// Header declares 100 payload bytes; only 5 arrive before EOF.
	partial := append([]byte{0x16, 0x03, 0x01, 0x00, 0x64}, []byte("hello")...)
	go func() {
		_, _ = cli.Write(partial)
		cli.Close()
	}()

	br := bufio.NewReader(server)
	p := &Policy{ConnectTimeout: 2 * time.Second}
	dstConn, ok := handleTLS(testLogger, len(partial)+95, p, "127.0.0.1", target, target, "443", br, server, nil)
	if !ok {
		t.Fatal("handleTLS must pass through partial records, got ok=false")
	}
	dstConn.Close()

	if data := received(); string(data) != string(partial) {
		t.Fatalf("target received %q, want the partial record %q", data, partial)
	}
}

func TestHandleTLSValidRecordStillForwarded(t *testing.T) {
	target, received, cleanup := startLoopbackTarget(t)
	defer cleanup()

	// Raw ClientHello handshake (same builder the QUIC tests use),
	// framed as a TLS record like the TCP path receives it.
	hs := buildClientHelloRecordForSniff("example.com")
	record := append([]byte{0x16, 0x03, 0x01, byte(len(hs) >> 8), byte(len(hs))}, hs...)

	cli, server := net.Pipe()
	defer cli.Close()
	defer server.Close()
	go func() {
		_, _ = cli.Write(record)
	}()

	br := bufio.NewReader(server)
	p := &Policy{Mode: ModeDirect, ConnectTimeout: 2 * time.Second}
	dstConn, ok := handleTLS(testLogger, len(record), p, "127.0.0.1", target, target, "443", br, server, nil)
	if !ok || dstConn == nil {
		t.Fatalf("handleTLS(valid) = (%v, %v), want (conn, true)", dstConn, ok)
	}
	dstConn.Close()
	cli.Close()

	if data := received(); string(data) != string(record) {
		t.Fatalf("target received %q, want the ClientHello record %q", data, record)
	}
}
