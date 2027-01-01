package mobile

import (
	"context"
	"net"
	"syscall"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
	"github.com/lzpls/enimul/internal/log"
	"golang.org/x/sys/unix"
)

const (
	// nat64MSS is the TCP MSS every NAT64 leg is clamped to. Public
	// translators have a smaller effective MTU and filter PMTUD: TCP
	// connects but large TLS flights blackhole (observed on device:
	// connect answered, handshake dies). The clamp is applied before
	// connect, so the SYN advertises it and the server's flights fit too.
	nat64MSS = 1220
)

// nat64NodeDialCap bounds one NAT64 candidate that is not the last, so a
// black-holed node yields to the next pool node instead of consuming the
// whole flow budget. The last candidate keeps everything that is left.
var nat64NodeDialCap = 4 * time.Second

// nat64ClampMSS is a net.Dialer.Control hook that clamps the MSS. A failure
// to clamp never blocks the dial.
func nat64ClampMSS(_, _ string, c syscall.RawConn) error {
	_ = c.Control(func(fd uintptr) {
		_ = unix.SetsockoptInt(int(fd), unix.IPPROTO_TCP, unix.TCP_MAXSEG, nat64MSS)
	})
	return nil
}

// newNAT64Dialer is the only way a NAT64 leg is dialed: live flows and the
// node probe share it, so what the probe measures is what traffic gets.
func newNAT64Dialer(timeout time.Duration) *net.Dialer {
	return &net.Dialer{Timeout: timeout, Control: nat64ClampMSS}
}

type contextDialer interface {
	DialContext(ctx context.Context, network, address string) (net.Conn, error)
}

// dialCandidates dials targets in order. The first len(prefixes) targets are
// NAT64 nodes (prefixes[i] is the pool node of targets[i]) and use the
// MSS-clamped dialer; the rest are ordinary targets.
//
// A node is judged relative to its siblings: failures are charged to the
// pool only once a later candidate connected, so a dead target, or a flow
// context that ran out, never cools healthy nodes. Candidates never dialed
// because the context ended are not failures either.
func dialCandidates(
	ctx context.Context,
	logger log.Logger,
	targets, prefixes []string,
	direct, nat64 contextDialer,
	report func(prefix string, ok bool),
) (net.Conn, string, error) {
	var (
		lastErr error
		failed  []string
	)
	for i, cand := range targets {
		if ctx.Err() != nil {
			if lastErr == nil {
				lastErr = ctx.Err()
			}
			break
		}
		isNode := i < len(prefixes)
		d, dctx := direct, ctx
		cancel := func() {}
		if isNode {
			d = nat64
			if i < len(targets)-1 {
				dctx, cancel = context.WithTimeout(ctx, nat64NodeDialCap)
			}
		}
		c, err := d.DialContext(dctx, "tcp", cand)
		cancel()
		if err == nil {
			for _, prefix := range failed {
				report(prefix, false)
			}
			if isNode {
				report(prefixes[i], true)
			}
			return c, cand, nil
		}
		lastErr = err
		switch {
		case isNode:
			if ctx.Err() == nil {
				failed = append(failed, prefixes[i])
			}
			logger.Info("NAT64 node failed, trying next: ", prefixes[i], ": ", err)
		case len(targets) > 1 && i+1 < len(targets):
			logger.Info("pinned host failed, trying next: ", cand, ": ", err)
		}
	}
	return nil, "", lastErr
}

// legWrapPlan decides how finish wraps a dialed leg. passthrough means the
// bridge only enforces explicit SNI blocks and writes the ClientHello
// unchanged: WARP legs, and explicit per-app legs that did not use a NAT64
// node. Every leg that did egress through a NAT64 node, including an
// explicit per-app NAT64 route, is record fragmented (see
// lumine.NAT64FragmentPolicy).
func legWrapPlan(plan lumine.DialPlan, usedLevel exitLevel, viaWarp, explicitAppRoute bool) (wrap lumine.DialPlan, passthrough bool) {
	if viaWarp {
		return plan, true
	}
	if usedLevel == levelNAT64 {
		plan.Policy = lumine.NAT64FragmentPolicy(plan.Policy)
		return plan, false
	}
	return plan, explicitAppRoute
}
