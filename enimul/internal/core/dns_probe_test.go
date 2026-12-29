package core

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/miekg/dns"
)

func TestProbeDNSUpstreamPerformsExampleAQuery(t *testing.T) {
	packetConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	gotRequest := make(chan *dns.Msg, 1)
	server := &dns.Server{
		PacketConn: packetConn,
		Handler: dns.HandlerFunc(func(w dns.ResponseWriter, req *dns.Msg) {
			gotRequest <- req.Copy()
			resp := new(dns.Msg)
			resp.SetReply(req)
			resp.AuthenticatedData = false
			resp.Answer = []dns.RR{&dns.A{
				Hdr: dns.RR_Header{Name: "example.com.", Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 30},
				A:   net.ParseIP("93.184.216.34").To4(),
			}}
			_ = w.WriteMsg(resp)
		}),
	}
	go func() { _ = server.ActivateAndServe() }()
	defer server.Shutdown()

	probe, err := ProbeDNSUpstreamDetailed(DNSUpstream{Type: "udp", Addr: packetConn.LocalAddr().String()})
	if err != nil {
		t.Fatalf("DNS probe failed: %v", err)
	}
	if probe.DNSSECAD {
		t.Fatal("probe should report the missing upstream AD marker instead of claiming local DNSSEC validation")
	}
	if len(probe.Answers) != 1 || probe.Answers[0] != "93.184.216.34" {
		t.Fatalf("unexpected probe answers: %v", probe.Answers)
	}
	if probe.RTT < 0 || probe.RTT > 5*time.Second {
		t.Fatalf("unexpected probe RTT: %s", probe.RTT)
	}
	select {
	case request := <-gotRequest:
		if len(request.Question) != 1 || request.Question[0].Name != "example.com." || request.Question[0].Qtype != dns.TypeA || request.Question[0].Qclass != dns.ClassINET {
			t.Fatalf("unexpected probe question: %#v", request.Question)
		}
		if !request.AuthenticatedData {
			t.Fatal("probe must request DNSSEC-authenticated data")
		}
		opt := request.IsEdns0()
		if opt == nil || !opt.Do() {
			t.Fatal("probe must set the DNSSEC OK (DO) bit")
		}
	case <-time.After(time.Second):
		t.Fatal("resolver did not receive the example.com A question")
	}
}

func TestDoHBootstrapPinsDialIPButKeepsURLHostname(t *testing.T) {
	serverName := make(chan string, 1)
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		serverName <- r.TLS.ServerName
		wire, err := base64.RawURLEncoding.DecodeString(r.URL.Query().Get("dns"))
		if err != nil {
			t.Errorf("decode request: %v", err)
			return
		}
		request := new(dns.Msg)
		if err := request.Unpack(wire); err != nil {
			t.Errorf("unpack request: %v", err)
			return
		}
		response := new(dns.Msg)
		response.SetReply(request)
		payload, err := response.Pack()
		if err != nil {
			t.Errorf("pack response: %v", err)
			return
		}
		w.Header().Set("Content-Type", "application/dns-message")
		_, _ = w.Write(payload)
	}))
	defer server.Close()

	_, port, err := net.SplitHostPort(strings.TrimPrefix(server.URL, "https://"))
	if err != nil {
		t.Fatal(err)
	}
	upstream := DNSUpstream{
		Type:        "https",
		Addr:        "https://resolver.example:" + port + "/dns-query",
		BootstrapIP: "127.0.0.1",
	}
	upstreams, err := normalizeDNSUpstreams(DNSConfig{Upstreams: []DNSUpstream{upstream}})
	if err != nil {
		t.Fatal(err)
	}
	exchange, _, client, err := buildDNSUpstreamExchangeWithMode(upstreams[0], DNSConfig{}, time.Second, true)
	if err != nil {
		t.Fatal(err)
	}
	defer client.CloseIdleConnections()
	client.Transport.(*http.Transport).TLSClientConfig = &tls.Config{InsecureSkipVerify: true}

	request := new(dns.Msg)
	request.SetQuestion("example.com.", dns.TypeA)
	if _, err := exchange(request); err != nil {
		t.Fatalf("DoH exchange through bootstrap IP: %v", err)
	}
	select {
	case got := <-serverName:
		if got != "resolver.example" {
			t.Fatalf("TLS SNI = %q, want URL hostname resolver.example", got)
		}
	case <-time.After(time.Second):
		t.Fatal("DoH request did not reach the bootstrap IP")
	}
}

// DoH probes must work before the VPN has initialized any global policy
// matchers or dialers. The normal DoH transport relies on those globals and
// would panic in an http.Transport goroutine, taking down the whole process.
func TestDoHProbeBeforeEngineInitialization(t *testing.T) {
	oldDomains, oldHosts, oldIP, oldIPv6 := domainMatcher.Load(), hostsMatcher.Load(), ipMatcher.Load(), ipv6Matcher.Load()
	domainMatcher.Store(nil)
	hostsMatcher.Store(nil)
	ipMatcher.Store(nil)
	ipv6Matcher.Store(nil)
	t.Cleanup(func() {
		domainMatcher.Store(oldDomains)
		hostsMatcher.Store(oldHosts)
		ipMatcher.Store(oldIP)
		ipv6Matcher.Store(oldIPv6)
	})

	reached := make(chan struct{}, 1)
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reached <- struct{}{}
		wire, err := base64.RawURLEncoding.DecodeString(r.URL.Query().Get("dns"))
		if err != nil {
			t.Errorf("decode request: %v", err)
			return
		}
		req := new(dns.Msg)
		if err := req.Unpack(wire); err != nil {
			t.Errorf("unpack request: %v", err)
			return
		}
		resp := new(dns.Msg)
		resp.SetReply(req)
		resp.Answer = []dns.RR{&dns.A{Hdr: dns.RR_Header{Name: "example.com.", Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 30}, A: net.IPv4(93, 184, 216, 34)}}
		resp.AuthenticatedData = true
		payload, err := resp.Pack()
		if err != nil {
			t.Errorf("pack response: %v", err)
			return
		}
		_, _ = w.Write(payload)
	}))
	defer server.Close()

	exchange, _, client, err := buildDNSUpstreamExchangeWithMode(
		DNSUpstream{Type: "https", Addr: server.URL}, DNSConfig{}, 5*time.Second, true,
	)
	if err != nil {
		t.Fatal(err)
	}
	defer client.CloseIdleConnections()
	// Trust only this test server; production always verifies TLS normally.
	roots := x509.NewCertPool()
	roots.AddCert(server.Certificate())
	client.Transport.(*http.Transport).TLSClientConfig = &tls.Config{RootCAs: roots}
	req := new(dns.Msg)
	req.SetQuestion("example.com.", dns.TypeA)
	resp, err := exchange(req)
	if err != nil || resp == nil || pickFirstARecord(resp.Answer) == nil {
		t.Fatalf("standalone DoH exchange: response=%v error=%v", resp, err)
	}
	select {
	case <-reached:
	case <-time.After(time.Second):
		t.Fatal("probe did not reach DoH server")
	}
}

func TestDoHProbeInvalidTLSFailsWithoutEngine(t *testing.T) {
	oldDomains, oldHosts, oldIP, oldIPv6 := domainMatcher.Load(), hostsMatcher.Load(), ipMatcher.Load(), ipv6Matcher.Load()
	domainMatcher.Store(nil)
	hostsMatcher.Store(nil)
	ipMatcher.Store(nil)
	ipv6Matcher.Store(nil)
	t.Cleanup(func() {
		domainMatcher.Store(oldDomains)
		hostsMatcher.Store(oldHosts)
		ipMatcher.Store(oldIP)
		ipv6Matcher.Store(oldIPv6)
	})
	server := httptest.NewTLSServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	defer server.Close()
	if _, err := ProbeDNSUpstream(DNSUpstream{Type: "https", Addr: server.URL}); err == nil {
		t.Fatal("untrusted server certificate must fail")
	}
}
