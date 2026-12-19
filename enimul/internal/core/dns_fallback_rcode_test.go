package core

import (
	"testing"

	"github.com/miekg/dns"
)

func TestExchangeMsgFailsOverOnRetryableRcode(t *testing.T) {
	withDNSExchanges(t, []func(*dns.Msg) (*dns.Msg, error){
		stubExchange(dns.RcodeServerFailure, nil),
		stubExchange(dns.RcodeSuccess, nil),
	})
	dnsExchangeIdx.Store(0)
	request := new(dns.Msg)
	request.SetQuestion("example.com.", dns.TypeA)
	response, err := exchangeMsg(request)
	if err != nil {
		t.Fatalf("expected fallback response, got error: %v", err)
	}
	if response.Rcode != dns.RcodeSuccess {
		t.Fatalf("fallback response rcode = %s, want NOERROR", dns.RcodeToString[response.Rcode])
	}
	if index := dnsExchangeIdx.Load(); index != 1 {
		t.Fatalf("successful fallback index = %d, want 1", index)
	}
}
