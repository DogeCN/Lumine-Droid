package mobile

import (
	"net"
	"testing"
)

func TestParseSocksUDPAddressIPv4(t *testing.T) {
	frame := []byte{0, 0, 0, 1, 192, 0, 2, 10, 1, 187, 'o', 'k'}
	addr, offset, err := parseSocksUDPAddress(frame)
	if err != nil {
		t.Fatal(err)
	}
	if got, want := addr.String(), "192.0.2.10:443"; got != want {
		t.Fatalf("address = %q, want %q", got, want)
	}
	if got := string(frame[offset:]); got != "ok" {
		t.Fatalf("payload = %q, want %q", got, "ok")
	}
}

func TestParseSocksUDPAddressDomain(t *testing.T) {
	frame := []byte{0, 0, 0, 3, 11, 'e', 'x', 'a', 'm', 'p', 'l', 'e', '.', 'c', 'o', 'm', 0, 53, 1, 2}
	addr, offset, err := parseSocksUDPAddress(frame)
	if err != nil {
		t.Fatal(err)
	}
	udpAddr, ok := addr.(*net.UDPAddr)
	if !ok || udpAddr.Port != 53 {
		t.Fatalf("address = %#v, want UDP address on port 53", addr)
	}
	if got := string(frame[offset:]); got != string([]byte{1, 2}) {
		t.Fatalf("payload = %v, want [1 2]", []byte(got))
	}
}

func TestParseSocksUDPAddressRejectsMalformedFrame(t *testing.T) {
	for _, frame := range [][]byte{
		{},
		{0, 0, 1, 1, 127, 0, 0, 1, 0, 53},
		{0, 0, 0, 4, 1, 2},
	} {
		if _, _, err := parseSocksUDPAddress(frame); err == nil {
			t.Errorf("frame %v unexpectedly parsed", frame)
		}
	}
}
