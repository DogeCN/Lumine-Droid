package masque

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
	"time"

	connectip "github.com/Diniboy1123/connect-ip-go"
	"golang.zx2c4.com/wireguard/tun"
)

// netBuffer pools packet buffers (capacity MTU + 1 byte headroom for
// the CONNECT-IP context ID varint).
type netBuffer struct {
	capacity int
	pool     sync.Pool
}

func newNetBuffer(capacity int) *netBuffer {
	return &netBuffer{
		capacity: capacity,
		pool: sync.Pool{
			New: func() any {
				b := make([]byte, capacity)
				return &b
			},
		},
	}
}

func (n *netBuffer) get() []byte { return *(n.pool.Get().(*[]byte)) }

func (n *netBuffer) put(buf []byte) {
	if cap(buf) != n.capacity {
		return
	}
	n.pool.Put(&buf)
}

// deviceAdapter wraps a wireguard tun.Device (the gVisor netstack
// device backing the SOCKS server).
type deviceAdapter struct {
	dev           tun.Device
	tunnelBufPool sync.Pool
	tunnelSizes   sync.Pool
}

func newDeviceAdapter(dev tun.Device) *deviceAdapter {
	return &deviceAdapter{
		dev: dev,
		tunnelBufPool: sync.Pool{New: func() any {
			buf := make([][]byte, 1)
			return &buf
		}},
		tunnelSizes: sync.Pool{New: func() any {
			s := make([]int, 1)
			return &s
		}},
	}
}

func (a *deviceAdapter) readPacket(buf []byte) (int, error) {
	bufs := a.tunnelBufPool.Get().(*[][]byte)
	sizes := a.tunnelSizes.Get().(*[]int)
	defer func() {
		(*bufs)[0] = nil
		a.tunnelBufPool.Put(bufs)
		a.tunnelSizes.Put(sizes)
	}()
	(*bufs)[0] = buf
	(*sizes)[0] = 0
	if _, err := a.dev.Read(*bufs, *sizes, 0); err != nil {
		return 0, err
	}
	return (*sizes)[0], nil
}

func (a *deviceAdapter) writePacket(pkt []byte) error {
	bufs := a.tunnelBufPool.Get().(*[][]byte)
	defer func() {
		(*bufs)[0] = nil
		a.tunnelBufPool.Put(bufs)
	}()
	(*bufs)[0] = pkt
	_, err := a.dev.Write(*bufs, 0)
	return err
}

// TunnelConfig configures a Tunnel supervisor.
type TunnelConfig struct {
	TLSConfig         *tls.Config
	Endpoints         []Endpoint
	Device            tun.Device
	MTU               int
	KeepalivePeriod   time.Duration
	InitialPacketSize uint16
	ReconnectDelay    time.Duration // base delay between attempts; grows on repeated failure
	OnConnect         func(endpoint string)
	OnDisconnect      func(endpoint string, err error)
}

// Tunnel supervises one CONNECT-IP connection at a time, rotating
// through the configured endpoints (HTTP/3 first, HTTP/2 fallback)
// whenever a connection fails or is torn down.
type Tunnel struct {
	cfg TunnelConfig
	dev *deviceAdapter

	mu           sync.Mutex
	closeCurrent func()
	connected    atomic.Bool
	endpoint     atomic.Value // string
	readMu       sync.Mutex   // serialize device reads across reconnect cycles
}

func NewTunnel(cfg TunnelConfig) *Tunnel {
	if cfg.MTU <= 0 {
		cfg.MTU = 1280
	}
	if cfg.ReconnectDelay <= 0 {
		cfg.ReconnectDelay = time.Second
	}
	t := &Tunnel{cfg: cfg, dev: newDeviceAdapter(cfg.Device)}
	t.endpoint.Store("")
	return t
}

// Connected reports whether a CONNECT-IP session is currently up.
func (t *Tunnel) Connected() bool { return t.connected.Load() }

// Endpoint returns the label of the current/last endpoint attempt.
func (t *Tunnel) Endpoint() string {
	if v, ok := t.endpoint.Load().(string); ok {
		return v
	}
	return ""
}

// Rotate tears down the current session (if any) so the supervisor
// reconnects to the next endpoint.
func (t *Tunnel) Rotate() {
	t.mu.Lock()
	f := t.closeCurrent
	t.mu.Unlock()
	if f != nil {
		f()
	}
}

const datagramContextIDHeadroom = 1
const pumpShutdownGrace = 2 * time.Second

func sleepCtx(ctx context.Context, d time.Duration) error {
	if d <= 0 {
		return ctx.Err()
	}
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

// Run blocks until ctx is cancelled, supervising the tunnel.
func (t *Tunnel) Run(ctx context.Context) {
	if len(t.cfg.Endpoints) == 0 {
		Logf("masque: tunnel has no endpoints")
		return
	}
	pool := newNetBuffer(t.cfg.MTU + datagramContextIDHeadroom)
	idx := 0
	failures := 0
	for ctx.Err() == nil {
		ep := t.cfg.Endpoints[idx%len(t.cfg.Endpoints)]
		idx++
		t.endpoint.Store(ep.Label)

		closeConn, ipConn, rsp, err := ConnectTunnel(
			ctx, t.cfg.TLSConfig,
			DefaultQuicConfig(t.cfg.KeepalivePeriod, t.cfg.InitialPacketSize),
			connectURI, ep.Addr, ep.HTTP2,
		)
		if err == nil && rsp.StatusCode != 200 {
			err = fmt.Errorf("HTTP %s", rsp.Status)
		}
		if err != nil {
			Logf("masque: connect to %s failed: %v", ep.Label, err)
			if ipConn != nil {
				_ = ipConn.Close()
			}
			if closeConn != nil {
				closeConn()
			}
			failures++
			if sleepErr := sleepCtx(ctx, backoff(t.cfg.ReconnectDelay, failures)); sleepErr != nil {
				return
			}
			continue
		}

		failures = 0
		t.connected.Store(true)
		if t.cfg.OnConnect != nil {
			t.cfg.OnConnect(ep.Label)
		}
		runErr := t.pump(ctx, pool, ipConn)
		t.connected.Store(false)
		t.mu.Lock()
		t.closeCurrent = nil
		t.mu.Unlock()
		if t.cfg.OnDisconnect != nil {
			t.cfg.OnDisconnect(ep.Label, runErr)
		}
		_ = ipConn.Close()
		closeConn()
		if ctx.Err() == nil {
			Logf("masque: tunnel on %s lost: %v; reconnecting", ep.Label, runErr)
			if sleepErr := sleepCtx(ctx, t.cfg.ReconnectDelay); sleepErr != nil {
				return
			}
		}
	}
}

func backoff(base time.Duration, failures int) time.Duration {
	d := base
	for range min(failures, 4) {
		d *= 2
	}
	return min(d, 10*time.Second)
}

func (t *Tunnel) pump(ctx context.Context, pool *netBuffer, ipConn *connectip.Conn) error {
	var closeOnce sync.Once
	closeFn := func() { closeOnce.Do(func() { _ = ipConn.Close() }) }
	t.mu.Lock()
	t.closeCurrent = closeFn
	t.mu.Unlock()

	pumpCtx, cancelPumps := context.WithCancel(ctx)
	defer cancelPumps()

	errChan := make(chan error, 2)
	var wg sync.WaitGroup
	wg.Add(2)

	// device -> tunnel
	go func() {
		defer wg.Done()
		for {
			if pumpCtx.Err() != nil {
				return
			}
			buf := pool.get()
			t.readMu.Lock()
			n, err := t.dev.readPacket(buf[datagramContextIDHeadroom:])
			t.readMu.Unlock()
			if err != nil {
				pool.put(buf)
				if pumpCtx.Err() == nil {
					errChan <- fmt.Errorf("read from tunnel device: %w", err)
				}
				return
			}
			if pumpCtx.Err() != nil {
				pool.put(buf)
				return
			}
			icmp, err := ipConn.WritePacketBuffer(buf, datagramContextIDHeadroom, n)
			if err != nil {
				pool.put(buf)
				if errors.As(err, new(*connectip.CloseError)) {
					errChan <- fmt.Errorf("connection closed while writing to tunnel: %w", err)
					return
				}
				Logf("masque: write to tunnel failed, continuing: %v", err)
				continue
			}
			pool.put(buf)
			if len(icmp) > 0 {
				if werr := t.dev.writePacket(icmp); werr != nil && pumpCtx.Err() == nil {
					Logf("masque: write ICMP reply to device failed: %v", werr)
				}
			}
		}
	}()

	// tunnel -> device
	go func() {
		defer wg.Done()
		for {
			packet, err := ipConn.ReadPacketZeroCopy()
			if err != nil {
				if pumpCtx.Err() == nil {
					errChan <- fmt.Errorf("connection closed while reading from tunnel: %w", err)
				}
				return
			}
			if err := t.dev.writePacket(packet); err != nil {
				if pumpCtx.Err() == nil {
					errChan <- fmt.Errorf("write to tunnel device: %w", err)
				}
				return
			}
		}
	}()

	var runErr error
	select {
	case runErr = <-errChan:
	case <-ctx.Done():
		runErr = ctx.Err()
	}
	cancelPumps()
	closeFn()

	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(pumpShutdownGrace):
		Logf("masque: pump shutdown grace expired; a stale device reader may still be parked")
	}
	return runErr
}
