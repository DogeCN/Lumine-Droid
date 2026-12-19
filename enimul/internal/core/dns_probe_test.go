package core

import (
	"net"
	"testing"
	"time"

	"github.com/miekg/dns"
)

func TestProbeDNSUpstreamPerformsExampleAQuery(t *testing.T) {
	packetConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	gotQuestion := make(chan dns.Question, 1)
	server := &dns.Server{
		PacketConn: packetConn,
		Handler: dns.HandlerFunc(func(w dns.ResponseWriter, req *dns.Msg) {
			if len(req.Question) == 1 {
				gotQuestion <- req.Question[0]
			}
			resp := new(dns.Msg)
			resp.SetReply(req)
			resp.Answer = []dns.RR{&dns.A{
				Hdr: dns.RR_Header{Name: "example.com.", Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 30},
				A:   net.ParseIP("192.0.2.80").To4(),
			}}
			_ = w.WriteMsg(resp)
		}),
	}
	go func() { _ = server.ActivateAndServe() }()
	defer server.Shutdown()

	rtt, err := ProbeDNSUpstream(DNSUpstream{Type: "udp", Addr: packetConn.LocalAddr().String()})
	if err != nil {
		t.Fatalf("DNS probe failed: %v", err)
	}
	if rtt < 0 || rtt > 5*time.Second {
		t.Fatalf("unexpected probe RTT: %s", rtt)
	}
	select {
	case question := <-gotQuestion:
		if question.Name != "example.com." || question.Qtype != dns.TypeA || question.Qclass != dns.ClassINET {
			t.Fatalf("unexpected probe question: %#v", question)
		}
	case <-time.After(time.Second):
		t.Fatal("resolver did not receive the example.com A question")
	}
}
