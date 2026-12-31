package core

import (
	"context"
	"net"
	"sync"
)

// WarpDialer routes outbound connections through the platform WARP
// tunnel. The core has no WARP stack of its own; the mobile layer
// registers an implementation at startup. It is consulted only for
// DNS upstreams explicitly marked via_warp (see DNSUpstream.ViaWarp) —
// the default remains direct/policy dialing. Implementations must
// fail with a clear error while the tunnel is not ready.
type WarpDialer interface {
	DialTCP(ctx context.Context, target string) (net.Conn, error)
	DialPacketConn() (net.PacketConn, error)
}

var (
	warpDialerMu sync.RWMutex
	warpDialer   WarpDialer
)

// SetWarpDialer installs (or clears, with nil) the WARP dialer used by
// via_warp DNS upstreams.
func SetWarpDialer(d WarpDialer) {
	warpDialerMu.Lock()
	warpDialer = d
	warpDialerMu.Unlock()
}

func currentWarpDialer() WarpDialer {
	warpDialerMu.RLock()
	defer warpDialerMu.RUnlock()
	return warpDialer
}
