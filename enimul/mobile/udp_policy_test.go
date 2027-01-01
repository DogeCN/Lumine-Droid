package mobile

import (
	"net"
	"testing"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
)

type recordingPacketConn struct {
	writes int
}

func (c *recordingPacketConn) ReadFrom([]byte) (int, net.Addr, error) {
	return 0, nil, net.ErrClosed
}
func (c *recordingPacketConn) WriteTo(p []byte, _ net.Addr) (int, error) {
	c.writes++
	return len(p), nil
}
func (c *recordingPacketConn) Close() error                     { return nil }
func (c *recordingPacketConn) LocalAddr() net.Addr              { return &net.UDPAddr{} }
func (c *recordingPacketConn) SetDeadline(time.Time) error      { return nil }
func (c *recordingPacketConn) SetReadDeadline(time.Time) error  { return nil }
func (c *recordingPacketConn) SetWriteDeadline(time.Time) error { return nil }

func udpPolicyTestConn(policy lumine.Policy) (*luminePacketConn, *recordingPacketConn) {
	recorder := &recordingPacketConn{}
	pc := &luminePacketConn{
		PacketConn: recorder,
		planCache: map[string]cachedUDPPlan{
			"i:192.0.2.80": {plan: lumine.DialPlan{Policy: policy}},
		},
	}
	pc.warpBypass.Store(true)
	return pc, recorder
}

func TestWarpPassthroughUDP443Policy(t *testing.T) {
	addr := &net.UDPAddr{IP: net.ParseIP("192.0.2.80"), Port: 443}
	for _, tc := range []struct {
		name   string
		policy lumine.Policy
		global bool
	}{
		{name: "explicit allow", policy: lumine.Policy{BlockUDP443: lumine.BoolFalse}},
		{name: "explicit block", policy: lumine.Policy{BlockUDP443: lumine.BoolTrue}, global: true},
		{name: "inherit global", policy: lumine.Policy{BlockUDP443: lumine.BoolUnset}, global: lumine.ShouldBlockUDP443()},
	} {
		t.Run(tc.name, func(t *testing.T) {
			pc, recorder := udpPolicyTestConn(tc.policy)
			n, err := pc.WriteTo([]byte("quic"), addr)
			if err != nil || n != 4 {
				t.Fatalf("WriteTo = %d, %v; want consumed packet", n, err)
			}
			wantWrites := 0
			if !tc.global {
				wantWrites = 1
			}
			if recorder.writes != wantWrites {
				t.Fatalf("passthrough writes=%d, want %d (global block=%v)", recorder.writes, wantWrites, tc.global)
			}
		})
	}
}

func TestExplicitAppWarpRetainsUDP443Bypass(t *testing.T) {
	pc, recorder := udpPolicyTestConn(lumine.Policy{BlockUDP443: lumine.BoolTrue})
	pc.warpUDP443Bypass.Store(true)
	n, err := pc.WriteTo([]byte("quic"), &net.UDPAddr{IP: net.ParseIP("192.0.2.80"), Port: 443})
	if err != nil || n != 4 || recorder.writes != 1 {
		t.Fatalf("explicit app WARP WriteTo = %d, %v, writes=%d; want passthrough", n, err, recorder.writes)
	}
}
