package masque

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestStripEndpointPort(t *testing.T) {
	cases := map[string]string{
		"162.159.192.1:2408":          "162.159.192.1",
		"[2606:4700:d0::101]:2408":    "2606:4700:d0::101",
		"162.159.192.1":               "162.159.192.1",
		"2606:4700:d0::101":           "2606:4700:d0::101",
		"":                            "",
		"  [2606:4700:d0::102]:2408 ": "2606:4700:d0::102",
	}
	for in, want := range cases {
		if got := stripEndpointPort(in); got != want {
			t.Errorf("stripEndpointPort(%q) = %q, want %q", in, got, want)
		}
	}
}

func testConfig() *Config {
	return &Config{
		PrivateKey:     "dGVzdA==",
		EndpointV4:     "162.159.198.1",
		EndpointV6:     "2606:4700:d0::101",
		EndpointH2V4:   "162.159.198.2",
		EndpointPubKey: "-----BEGIN PUBLIC KEY-----\\n-----END PUBLIC KEY-----\\n",
		ID:             "device-1",
		AccessToken:    "token-1",
		IPv4:           "172.16.0.2",
		IPv6:           "2606:4700:110:8f43:79bb:71d8:f5d9:8f60",
	}
}

func TestConfigSaveLoadRoundTrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "warp-masque", "config.json")
	cfg := testConfig()
	if err := cfg.saveConfig(path); err != nil {
		t.Fatalf("saveConfig: %v", err)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if perm := info.Mode().Perm(); perm != 0o600 {
		t.Errorf("config file perm = %o, want 600 (holds private key)", perm)
	}
	loaded, err := loadConfig(path)
	if err != nil {
		t.Fatalf("loadConfig: %v", err)
	}
	if *loaded != *cfg {
		t.Errorf("round trip mismatch:\\n got %+v\\nwant %+v", loaded, cfg)
	}
	// LoadOrRegister must reuse the valid file without network.
	again, err := LoadOrRegister(context.Background(), path)
	if err != nil {
		t.Fatalf("LoadOrRegister(valid): %v", err)
	}
	if *again != *cfg {
		t.Errorf("LoadOrRegister mismatch: %+v", again)
	}
}

func TestEndpointsOrderAndFallback(t *testing.T) {
	cfg := testConfig()
	cfg.EndpointH2V4 = "" // exercise the default H2 endpoint
	eps := cfg.Endpoints()
	if len(eps) != 3 {
		t.Fatalf("Endpoints() = %d candidates, want 3 (h3 v4, h3 v6, h2 default): %v", len(eps), eps)
	}
	if eps[0].HTTP2 || eps[0].Addr.String() != "162.159.198.1:443" {
		t.Errorf("first candidate = %v (h2=%v), want h3 UDP 162.159.198.1:443", eps[0].Addr, eps[0].HTTP2)
	}
	if eps[1].HTTP2 || eps[1].Addr.String() != "[2606:4700:d0::101]:443" {
		t.Errorf("second candidate = %v (h2=%v), want h3 UDP [v6]:443", eps[1].Addr, eps[1].HTTP2)
	}
	if !eps[2].HTTP2 || eps[2].Addr.String() != "162.159.198.2:443" {
		t.Errorf("third candidate = %v (h2=%v), want h2 TCP 162.159.198.2:443 (default)", eps[2].Addr, eps[2].HTTP2)
	}
}

func TestSOCKS5ServerTCPConnect(t *testing.T) {
	// Upstream echo server standing in for "the tunnel".
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = echoLn.Close() }()
	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				_, _ = io.Copy(c, c)
			}(c)
		}
	}()

	server, err := NewSOCKS5Server(SOCKS5Config{
		Addr:    "127.0.0.1:0",
		TCPOnly: true,
		DialTCP: func(ctx context.Context, network, address string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, network, address)
		},
	})
	if err != nil {
		t.Fatalf("NewSOCKS5Server: %v", err)
	}
	go func() { _ = server.Start() }()
	defer func() { _ = server.Close() }()

	deadline := time.Now().Add(5 * time.Second)
	for server.Addr() == nil {
		if time.Now().After(deadline) {
			t.Fatal("socks server did not start listening")
		}
		time.Sleep(10 * time.Millisecond)
	}

	conn, err := (&net.Dialer{Timeout: 5 * time.Second}).Dial("tcp", server.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))

	// Greeting: version 5, one method, no-auth.
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		t.Fatal(err)
	}
	var method [2]byte
	if _, err := io.ReadFull(conn, method[:]); err != nil || method != [2]byte{5, 0} {
		t.Fatalf("greeting reply = %v, err %v", method, err)
	}
	// CONNECT to the echo server.
	echoAddr := echoLn.Addr().(*net.TCPAddr)
	req := []byte{5, 1, 0, 1}
	req = binary.BigEndian.AppendUint32(req, binary.BigEndian.Uint32(echoAddr.IP.To4()))
	req = binary.BigEndian.AppendUint16(req, uint16(echoAddr.Port))
	if _, err := conn.Write(req); err != nil {
		t.Fatal(err)
	}
	var head [4]byte
	if _, err := io.ReadFull(conn, head[:]); err != nil {
		t.Fatal(err)
	}
	if head[1] != 0 {
		t.Fatalf("CONNECT reply status = %d, want 0", head[1])
	}
	// Drain the bound-address tail (IPv4 + port).
	tail := make([]byte, 6)
	if _, err := io.ReadFull(conn, tail); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4)
	if _, err := io.ReadFull(conn, buf); err != nil {
		t.Fatal(err)
	}
	if string(buf) != "ping" {
		t.Fatalf("echo = %q, want %q", buf, "ping")
	}
}
