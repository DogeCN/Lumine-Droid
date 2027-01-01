package mobile

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net"
	"sync"
	"testing"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
)

const probeTestName = "probe.test"

// flight is what the server saw of the client's opening ClientHello.
type flight struct {
	serverName string
	records    [][]byte // handshake record payloads that carry the ClientHello
	msgLen     int      // declared ClientHello length
	parseErr   error
}

type captureConn struct {
	net.Conn
	mu  sync.Mutex
	buf []byte
}

func (c *captureConn) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	c.mu.Lock()
	c.buf = append(c.buf, b[:n]...)
	c.mu.Unlock()
	return n, err
}

func (c *captureConn) snapshot() []byte {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]byte(nil), c.buf...)
}

// clientHelloRecords splits the captured bytes into the TLS records that
// carry the ClientHello handshake message.
func clientHelloRecords(raw []byte) (records [][]byte, msgLen int, err error) {
	var got int
	for len(raw) >= 5 {
		if raw[0] != 0x16 {
			break
		}
		n := int(binary.BigEndian.Uint16(raw[3:5]))
		if len(raw) < 5+n {
			return records, msgLen, fmt.Errorf("truncated record: have %d, need %d", len(raw)-5, n)
		}
		payload := raw[5 : 5+n]
		records = append(records, payload)
		got += n
		raw = raw[5+n:]
		if len(records) == 1 {
			if payload[0] != 0x01 {
				return records, msgLen, fmt.Errorf("first handshake message is type %d, not ClientHello", payload[0])
			}
			msgLen = int(payload[1])<<16 | int(payload[2])<<8 | int(payload[3])
		}
		if got >= msgLen+4 {
			break
		}
	}
	return records, msgLen, nil
}

func startProbeServer(t *testing.T) (addr string, roots *x509.CertPool, flights chan flight) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: probeTestName},
		DNSNames:     []string{probeTestName},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	leaf, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	roots = x509.NewCertPool()
	roots.AddCert(leaf)

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	flights = make(chan flight, 8)
	go func() {
		for {
			raw, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				cc := &captureConn{Conn: raw}
				name := make(chan string, 1)
				srv := tls.Server(cc, &tls.Config{
					Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key}},
					GetConfigForClient: func(h *tls.ClientHelloInfo) (*tls.Config, error) {
						name <- h.ServerName
						return nil, nil
					},
				})
				_ = raw.SetDeadline(time.Now().Add(5 * time.Second))
				_ = srv.Handshake()
				var sni string
				select {
				case sni = <-name:
				default:
				}
				var f flight
				f.serverName = sni
				if snap := cc.snapshot(); len(snap) >= 5 && snap[0] == 0x16 {
					f.records, f.msgLen, f.parseErr = clientHelloRecords(snap)
				}
				flights <- f
				srv.Close()
			}()
		}
	}()
	return ln.Addr().String(), roots, flights
}

func testProber(roots *x509.CertPool) *nat64Prober {
	return &nat64Prober{
		dialer:  newNAT64Dialer(2 * time.Second),
		policy:  lumine.NAT64DefaultFragmentPolicy(),
		logger:  lumine.NewSessionLogger("[test]"),
		roots:   roots,
		dialTO:  2 * time.Second,
		shakeTO: 2 * time.Second,
	}
}

func nextFlight(t *testing.T, flights chan flight) flight {
	t.Helper()
	select {
	case f := <-flights:
		if f.parseErr != nil {
			t.Fatalf("captured flight: %v", f.parseErr)
		}
		return f
	case <-time.After(5 * time.Second):
		t.Fatal("server saw no handshake")
		return flight{}
	}
}

func TestNAT64ProbeSendsFragmentedClientHello(t *testing.T) {
	addr, roots, flights := startProbeServer(t)
	rtt, err := testProber(roots).probeOnce(nat64ModeFragmented, addr, probeTestName)
	if err != nil {
		t.Fatalf("policy probe: %v", err)
	}
	if rtt <= 0 {
		t.Fatalf("rtt = %v", rtt)
	}
	f := nextFlight(t, flights)
	if f.serverName != probeTestName {
		t.Fatalf("server decoded SNI %q, want %q", f.serverName, probeTestName)
	}
	if len(f.records) < 2 {
		t.Fatalf("ClientHello arrived in %d record(s); the probe must never send it whole", len(f.records))
	}
	if len(f.records[0]) >= f.msgLen+4 {
		t.Fatalf("first record (%d bytes) carries the whole ClientHello (%d bytes)", len(f.records[0]), f.msgLen+4)
	}
	for i, payload := range f.records {
		if bytes.Contains(payload, []byte(probeTestName)) {
			t.Fatalf("record %d carries the SNI in plaintext", i)
		}
	}
}

// The control proves the assertions above are not vacuous: a probe without
// the NAT64 policy does send one record with the SNI in plaintext.
func TestNAT64ProbeControlUnsplitHelloIsDetected(t *testing.T) {
	addr, roots, flights := startProbeServer(t)
	pr := testProber(roots)
	pr.policy = lumine.Policy{Mode: lumine.ModeDirect}
	if _, err := pr.probeOnce(nat64ModeFragmented, addr, probeTestName); err != nil {
		t.Fatalf("probe: %v", err)
	}
	f := nextFlight(t, flights)
	if len(f.records) != 1 || !bytes.Contains(f.records[0], []byte(probeTestName)) {
		t.Fatalf("control expected one record carrying the SNI, got %d record(s)", len(f.records))
	}
}

func TestNAT64ProbeRealPolicyControlsTheSplit(t *testing.T) {
	addr, roots, flights := startProbeServer(t)
	pr := testProber(roots)
	pr.policy = lumine.NAT64FragmentPolicy(lumine.Policy{Mode: lumine.ModeTLSRF, NumRecords: 6, NumSegments: 1})
	if _, err := pr.probeOnce(nat64ModeFragmented, addr, probeTestName); err != nil {
		t.Fatalf("policy probe: %v", err)
	}
	if f := nextFlight(t, flights); len(f.records) != 6 {
		t.Fatalf("ClientHello records = %d, want the policy's 6", len(f.records))
	}
}

func TestNAT64ProbeReferenceModeSendsNoSNI(t *testing.T) {
	addr, roots, flights := startProbeServer(t)
	// The reference probe names the target by IP literal, which Go never
	// sends as SNI; certificates are not checked for it.
	if _, err := testProber(roots).probeOnce(nat64ModeNoSNI, addr, "127.0.0.1"); err != nil {
		t.Fatalf("no-SNI probe: %v", err)
	}
	f := nextFlight(t, flights)
	if f.serverName != "" {
		t.Fatalf("no-SNI probe sent server name %q", f.serverName)
	}
	for i, payload := range f.records {
		if bytes.Contains(payload, []byte(probeTestName)) || bytes.Contains(payload, []byte("127.0.0.1")) {
			t.Fatalf("record %d carries a server name", i)
		}
	}
}

func TestNAT64ProbeSeparatesDialAndHandshakeBudgets(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			// Accept and stay silent: the connect succeeds, the
			// handshake never does.
			go func() { time.Sleep(3 * time.Second); c.Close() }()
		}
	}()

	pr := testProber(nil)
	pr.dialTO = 2 * time.Second
	pr.shakeTO = 150 * time.Millisecond
	started := time.Now()
	_, err = pr.probeOnce(nat64ModeFragmented, ln.Addr().String(), probeTestName)
	if err == nil {
		t.Fatal("silent server must fail the handshake")
	}
	if elapsed := time.Since(started); elapsed > time.Second {
		t.Fatalf("handshake budget not enforced separately: took %v", elapsed)
	}
	if !bytes.HasPrefix([]byte(err.Error()), []byte("handshake:")) {
		t.Fatalf("error %q should name the handshake stage", err)
	}

	// A refused connect is reported as such, not as a handshake failure.
	dead, _ := net.Listen("tcp", "127.0.0.1:0")
	deadAddr := dead.Addr().String()
	dead.Close()
	_, err = pr.probeOnce(nat64ModeFragmented, deadAddr, probeTestName)
	if err == nil || !bytes.HasPrefix([]byte(err.Error()), []byte("connect:")) {
		t.Fatalf("refused connect error = %v, want connect stage", err)
	}
}

func TestSummarizeNAT64Probe(t *testing.T) {
	jobs := []nat64Job{
		{mode: nat64ModeFragmented, addr: "a"}, {mode: nat64ModeNoSNI, addr: "a"},
		{mode: nat64ModeFragmented, addr: "b"}, {mode: nat64ModeNoSNI, addr: "b"},
		{mode: nat64ModeFragmented, addr: "c"}, {mode: nat64ModeNoSNI, addr: "c"},
	}
	ok := func(ms int) nat64Outcome { return nat64Outcome{rtt: time.Duration(ms) * time.Millisecond} }
	fail := func(msg string) nat64Outcome { return nat64Outcome{err: errors.New(msg)} }

	t.Run("policy probe passes with the best rtt", func(t *testing.T) {
		got := summarizeNAT64Probe(jobs, []nat64Outcome{
			ok(300), ok(250), fail("handshake: reset"), ok(200), ok(180), fail("connect: timeout"),
		})
		if !got.OK || got.RTTMS != 180 || got.Error != "" || got.Hint != "" || got.Mode != nat64ModeFragmented {
			t.Fatalf("%+v", got)
		}
		if !got.Modes[nat64ModeNoSNI].OK || got.Modes[nat64ModeNoSNI].RTTMS != 200 {
			t.Fatalf("reference mode = %+v", got.Modes[nat64ModeNoSNI])
		}
	})

	t.Run("sni filtered: only the reference passes", func(t *testing.T) {
		got := summarizeNAT64Probe(jobs, []nat64Outcome{
			fail("handshake: read tcp: connection reset by peer"), ok(210),
			fail("handshake: EOF"), ok(190),
			fail("handshake: EOF"), ok(230),
		})
		if got.OK || got.Hint != nat64HintSNIFiltered {
			t.Fatalf("%+v", got)
		}
		if got.Error != "handshake: read tcp: connection reset by peer" {
			t.Fatalf("headline error = %q, want the first target's policy error", got.Error)
		}
	})

	t.Run("node down: both modes fail, no hint", func(t *testing.T) {
		got := summarizeNAT64Probe(jobs, []nat64Outcome{
			fail("connect: i/o timeout"), fail("connect: i/o timeout"),
			fail("connect: i/o timeout"), fail("connect: i/o timeout"),
			fail("connect: i/o timeout"), fail("connect: i/o timeout"),
		})
		if got.OK || got.Hint != "" || got.Error != "connect: i/o timeout" {
			t.Fatalf("%+v", got)
		}
	})

	t.Run("json shape", func(t *testing.T) {
		got := summarizeNAT64Probe(jobs, []nat64Outcome{
			ok(300), ok(250), ok(320), ok(240), ok(310), ok(260),
		})
		raw, err := json.Marshal(got)
		if err != nil {
			t.Fatal(err)
		}
		var decoded struct {
			OK    bool   `json:"ok"`
			RTTMS int64  `json:"rtt_ms"`
			Mode  string `json:"mode"`
			Modes map[string]struct {
				OK    bool  `json:"ok"`
				RTTMS int64 `json:"rtt_ms"`
			} `json:"modes"`
		}
		if err := json.Unmarshal(raw, &decoded); err != nil {
			t.Fatal(err)
		}
		if !decoded.OK || decoded.RTTMS != 300 || decoded.Mode != "tls-rf" ||
			!decoded.Modes["tls-rf"].OK || decoded.Modes["tls-rf"].RTTMS != 300 ||
			!decoded.Modes["no_sni"].OK || decoded.Modes["no_sni"].RTTMS != 240 {
			t.Fatalf("unexpected JSON %s", raw)
		}
	})
}

func TestTestNAT64NodeRejectsBadPrefixWithoutTouchingTheNetwork(t *testing.T) {
	var decoded struct {
		OK    bool   `json:"ok"`
		Error string `json:"error"`
		Mode  string `json:"mode"`
	}
	if err := json.Unmarshal([]byte(TestNAT64Node("not-a-prefix")), &decoded); err != nil {
		t.Fatal(err)
	}
	if decoded.OK || decoded.Error == "" || decoded.Mode != "tls-rf" {
		t.Fatalf("%+v", decoded)
	}
}

func TestNAT64ProberUsesTheCurrentFragmentPolicy(t *testing.T) {
	p := newNAT64Prober().policy
	if p.Mode != lumine.ModeTLSRF || (p.NumRecords < 2 && p.NumSegments < 2) {
		t.Fatalf("probe policy does not split the ClientHello: %+v", p)
	}
}
