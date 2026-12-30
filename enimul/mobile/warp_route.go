package mobile

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"path/filepath"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/SlasshyOverhere/warp-sdk/warp"
)

// AppRouteResolver is implemented by the Android VpnService. It maps an
// original TUN flow back to the app UID using VpnService.getConnectionOwnerUid.
type AppRouteResolver interface {
	// AppRoute returns 1 for WARP, 0 for the normal Lumine route, and -1 when
	// Android could not reliably identify the flow owner.
	AppRoute(protocol int32, localAddress string, localPort int32, remoteAddress string, remotePort int32) int32
}

type warpRouteState struct {
	mu            sync.RWMutex
	client        *warp.Client
	cancel        context.CancelFunc
	ready         atomic.Bool
	everReady     atomic.Bool
	probeFailures atomic.Int32
	recovering    atomic.Bool
	// runnerDead is set when runWarpClient exits for good (tunnel
	// bring-up failed even after the endpoint-scan retry). A dead
	// runner leaves the client unstarted forever: probe-only
	// recovery (endpoint rotation) cannot revive it, the whole
	// route must be restarted with a fresh client.
	runnerDead atomic.Bool
	// downLogged rate-limits the "client not started" probe error
	// to once per outage.
	downLogged atomic.Bool
	// restarting single-flights the automatic route restart.
	restarting atomic.Bool
	socks      string
}

func (s *warpRouteState) snapshot() (*warp.Client, string) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.client, s.socks
}

func (s *warpRouteState) replaceClient(ctx context.Context, client *warp.Client) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ctx.Err() != nil {
		return false
	}
	s.client = client
	s.socks = client.SOCKSAddr().String()
	return true
}

var (
	warpRouteMu      sync.RWMutex
	warpRoute        *warpRouteState
	warpRouteFailed  atomic.Bool
	appRouteResolver AppRouteResolver
)

// SetAppRouteResolver installs the platform callback used to identify the app
// that owns an original packet. It must be set before StartLumine.
func SetAppRouteResolver(resolver AppRouteResolver) {
	warpRouteMu.Lock()
	appRouteResolver = resolver
	warpRouteMu.Unlock()
}

// SetWarpRoutingEnabled is a compatibility no-op: the WARP tunnel is
// no longer tied to the config selection. It always starts with the
// engine (see startWarpRoute in StartLumine) and stops with it, so
// there is nothing to enable or disable here. Kept exported because
// the gomobile bindings (and older Kotlin call sites) reference it.
func SetWarpRoutingEnabled(enabled bool) {
}

// EnsureWarpRoute starts the WARP tunnel if it is not already up.
// The tunnel normally starts with the engine; this remains for
// callers that want to bring it up mid-session (and no-ops when it
// is already running).
func EnsureWarpRoute() {
	startWarpRoute(getWorkingDir())
}

// StopWarpRoute tears the WARP tunnel down mid-session once no WARP
// apps are selected anymore. In-flight WARP flows break; new flows
// take the normal route.
func StopWarpRoute() {
	stopWarpRoute()
}

// WarpRouteStatus reports the WARP tunnel state for UI: "off" (no
// tunnel — engine stopped), "starting" (tunnel up, first probe
// pending), "on" (egress probe succeeded), or "failed"
// (initialization failed, or probes kept failing after the tunnel
// had been up). Startup probe failures stay "starting": the first
// handshake takes several seconds and must not flash red before it
// had a chance.
func WarpRouteStatus() string {
	warpRouteMu.RLock()
	state := warpRoute
	warpRouteMu.RUnlock()
	if state != nil && state.ready.Load() {
		return "on"
	}
	if warpRouteFailed.Load() {
		return "failed"
	}
	if state != nil && state.everReady.Load() &&
		(state.probeFailures.Load() >= warpProbePauseFailures || state.runnerDead.Load()) {
		return "failed"
	}
	if state != nil {
		return "starting"
	}
	return "off"
}

// RetryWarpRoute is the explicit, user-triggered recovery path: the
// UI shows the route as failed (red badge) and the user taps to
// retry. Endpoint scanning also runs automatically when probes
// fail sustainedly (see the probe loop); this tap is the manual
// shortcut. A dead runner (client never started) cannot be fixed
// by endpoint rotation — restart the whole route instead.
func RetryWarpRoute() {
	warpRouteMu.RLock()
	state := warpRoute
	warpRouteMu.RUnlock()
	if state != nil {
		if state.runnerDead.Load() {
			mainLogger.Info("WARP route retry requested by user: restarting tunnel client")
			restartWarpRoute()
			return
		}
		if state.recovering.CompareAndSwap(false, true) {
			mainLogger.Info("WARP route retry requested by user")
			go recoverWarpEndpoint(context.Background(), state)
		}
		return
	}
	startWarpRoute(getWorkingDir())
}

// restartWarpRoute tears the current route down and brings it up
// fresh (new client, endpoint scan on failure). Used when the
// runner died and neither the probe loop nor endpoint recovery
// can revive an unstarted client.
func restartWarpRoute() {
	stopWarpRoute()
	startWarpRoute(getWorkingDir())
}

func appRoute(protocol int32, srcIP netip.Addr, srcPort uint16, dstIP netip.Addr, dstPort uint16) int32 {
	warpRouteMu.RLock()
	resolver := appRouteResolver
	warpRouteMu.RUnlock()
	if resolver == nil || !srcIP.IsValid() || !dstIP.IsValid() {
		return 0
	}
	// The resolver itself returns 0 immediately when no app is
	// selected for WARP, so the normal route pays no owner lookup.
	return resolver.AppRoute(protocol, srcIP.String(), int32(srcPort), dstIP.String(), int32(dstPort))
}

func startWarpRoute(dataDir string) {
	warpRouteMu.RLock()
	existing := warpRoute
	warpRouteMu.RUnlock()
	if existing != nil && !existing.runnerDead.Load() {
		// A tunnel is already up (e.g. mid-session ensure after a
		// selection change while running): keep it instead of
		// churning a fresh client on every settings tweak. A dead
		// runner is the exception: fall through and replace the
		// corpse with a fresh client below.
		return
	}

	addr, err := netip.ParseAddrPort("127.0.0.1:0")
	if err != nil {
		warpRouteFailed.Store(true)
		return
	}
	client, err := newWarpClient(dataDir, addr, nil, nil)
	if err != nil {
		warpRouteFailed.Store(true)
		mainLogger.Error("WARP initialization failed: ", err)
		return
	}

	ctx, cancel := context.WithCancel(context.Background())
	state := &warpRouteState{client: client, cancel: cancel, socks: client.SOCKSAddr().String()}
	warpRouteMu.Lock()
	old := warpRoute
	warpRoute = state
	warpRouteMu.Unlock()
	warpRouteFailed.Store(false)
	if old != nil {
		old.cancel()
		oldClient, _ := old.snapshot()
		// Async: client.Stop drains live SOCKS connections for up
		// to ten seconds; route (re)starts must not wait for it.
		go stopWarpClientQuietly(oldClient)
	}

	mainLogger.Info("WARP route starting (WireGuard UDP; first connection may take several seconds)")
	go runWarpClient(ctx, state, client, dataDir, addr)
	go func() {
		defer recoverPanicLog("warp route probe loop")
		ticker := time.NewTicker(warpProbeInterval)
		defer ticker.Stop()
		var lastProbeOK time.Time
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				current, _ := state.snapshot()
				if current == nil {
					continue
				}
				probeCtx, probeCancel := context.WithTimeout(ctx, 6*time.Second)
				ip, probeErr := current.EgressIP(probeCtx)
				probeCancel()
				if probeErr == nil {
					lastProbeOK = time.Now()
					state.everReady.Store(true)
					state.downLogged.Store(false)
					warpRouteFailed.Store(false)
					state.probeFailures.Store(0)
					if state.ready.CompareAndSwap(false, true) {
						mainLogger.Info("WARP egress probe succeeded; route enabled (health checks continue), egress ", ip.String())
					}
					continue
				}
				if strings.Contains(probeErr.Error(), "client not started") {
					// The client is not started: either the first
					// bring-up is still running (handshake, then
					// endpoint scan — takes seconds; wait) or the
					// runner already gave up for good. A dead
					// runner never recovers on its own and neither
					// endpoint rotation nor EnsureWarpRoute can
					// revive an unstarted client, so restart the
					// whole route. Log once per outage, don't
					// count toward the pause threshold.
					if state.downLogged.CompareAndSwap(false, true) {
						mainLogger.Error("WARP egress probe: client not started (WARP route down)")
					}
					if state.runnerDead.Load() && state.restarting.CompareAndSwap(false, true) {
						mainLogger.Info("WARP client runner is dead; restarting WARP route")
						go restartWarpRoute()
					}
					continue
				}
				// Debounce: a few failed egress probes (the HTTPS echo
				// check is fragile on lossy paths) must not pause the
				// route — every new WARP-routed dial hard-fails while
				// ready=false. Only sustained failure pauses it (and
				// then triggers endpoint rotation, see below).
				failures := state.probeFailures.Add(1)
				// A flap (success resets the counter) would log
				// "#1" on every single dropped probe; only log
				// the first failure when the route has not had a
				// successful probe recently.
				if failures%10 == 0 || (failures == 1 && (lastProbeOK.IsZero() || time.Since(lastProbeOK) > 30*time.Second)) {
					mainLogger.Error("WARP egress probe failed #", failures, ": ", probeErr)
				}
				if failures >= warpProbePauseFailures && state.ready.Swap(false) {
					mainLogger.Error("WARP egress probe failed repeatedly; WARP traffic is paused, rotating endpoint")
					// A paused route on the same endpoint stays
					// paused until that endpoint revives by luck.
					// Rotate to a scanned alternate in the
					// background; probes keep running meanwhile
					// and re-enable the route on first success.
					if state.recovering.CompareAndSwap(false, true) {
						go recoverWarpEndpoint(ctx, state)
					}
				}
			}
		}
	}()
}

func newWarpClient(dataDir string, socks netip.AddrPort, id *warp.Identity, endpoints []string) (*warp.Client, error) {
	return warp.NewClient(warp.Config{
		DataDir:   filepath.Join(dataDir, "warp"),
		Identity:  id,
		SOCKS:     &socks,
		Endpoints: endpoints,
		OnSOCKSDial: func(target string, dialErr error, took time.Duration) {
			if dialErr != nil {
				mainLogger.Error("WARP connect ", target, ": ", dialErr)
			}
		},
	})
}

func recoverWarpEndpoint(ctx context.Context, state *warpRouteState) {
	defer recoverPanicLog("warp endpoint recovery")
	defer state.recovering.Store(false)
	state.probeFailures.Store(0)
	client, _ := state.snapshot()
	if client == nil || ctx.Err() != nil {
		return
	}

	currentEndpoint := client.Stats().Endpoint
	mainLogger.Error("WARP route retry: scanning for a new endpoint")
	scanCtx, scanCancel := context.WithTimeout(ctx, 25*time.Second)
	endpoints, err := client.Endpoints(scanCtx)
	scanCancel()
	if err != nil {
		if ctx.Err() == nil {
			mainLogger.Error("WARP recovery endpoint scan failed: ", err)
		}
		return
	}

	for _, endpoint := range endpoints {
		if ctx.Err() != nil {
			return
		}
		if !endpoint.AddrPort.IsValid() || endpoint.AddrPort == currentEndpoint {
			continue
		}
		if err := client.SetEndpoint(endpoint); err != nil {
			mainLogger.Error("WARP recovery endpoint ", endpoint.AddrPort, " failed: ", err)
			continue
		}
		mainLogger.Info("WARP recovery switched to endpoint ", endpoint.AddrPort)
		return
	}
	mainLogger.Error("WARP recovery found no alternate reachable endpoint")
}

func runWarpClient(ctx context.Context, state *warpRouteState, client *warp.Client, dataDir string, socks netip.AddrPort) {
	defer recoverPanicLog("warp client runner")
	defer state.runnerDead.Store(true)
	fallbackAttempted := false
	for {
		err := client.Start(ctx)
		if ctx.Err() != nil {
			return
		}
		if err == nil {
			return
		}
		if fallbackAttempted {
			mainLogger.Error("WARP tunnel failed after alternate endpoints: ", err)
			return
		}

		id := client.Identity()
		if id == nil {
			mainLogger.Error("WARP tunnel failed and no registered identity is available for endpoint recovery: ", err)
			return
		}
		mainLogger.Error("WARP initial endpoint failed; scanning for reachable endpoints: ", err)
		scanCtx, scanCancel := context.WithTimeout(ctx, 25*time.Second)
		endpoints, scanErr := client.Endpoints(scanCtx)
		scanCancel()
		_ = client.Stop()
		if ctx.Err() != nil {
			return
		}
		if scanErr != nil {
			mainLogger.Error("WARP endpoint scan failed: ", scanErr)
			return
		}

		oldEndpoint, _ := netip.ParseAddrPort(id.Endpoint)
		candidates := make([]string, 0, 4)
		seen := make(map[netip.AddrPort]struct{}, 4)
		for _, endpoint := range endpoints {
			ap := endpoint.AddrPort
			if !ap.IsValid() || ap == oldEndpoint {
				continue
			}
			if _, ok := seen[ap]; ok {
				continue
			}
			seen[ap] = struct{}{}
			candidates = append(candidates, ap.String())
			if len(candidates) == cap(candidates) {
				break
			}
		}
		if len(candidates) == 0 {
			mainLogger.Error("WARP endpoint scan found no alternate reachable endpoints")
			return
		}
		mainLogger.Info("WARP endpoint scan found ", len(candidates), " alternate endpoint(s); retrying")
		next, err := newWarpClient(dataDir, socks, id, candidates)
		if err != nil {
			mainLogger.Error("WARP retry initialization failed: ", err)
			return
		}
		if !state.replaceClient(ctx, next) {
			_ = next.Stop()
			return
		}
		client = next
		fallbackAttempted = true
	}
}

// recoverPanicLog converts a panic in a background WARP goroutine
// into a log line. An unrecovered panic in any goroutine kills the
// whole app process (observed: tapping Stop made the app vanish to
// the launcher with no trace in lumine.log and no crash_ file in
// exports — the panic stack goes to stderr/logcat only, and only
// the pid change across fd snapshots betrayed the process death).
// Background cleanup/probe work must never be fatal.
func recoverPanicLog(where string) {
	if r := recover(); r != nil {
		msg := fmt.Sprintf("recovered panic in %s: %v\n%s", where, r, debug.Stack())
		mainLogger.Error(msg)
		// StopLumine detaches the session writer before background
		// cleanup finishes; append directly so the line reaches
		// lumine.log even when the panic lands after the close.
		writeSessionLog([]byte(msg + "\n"))
	}
}

// stopWarpClientQuietly stops a WARP client, swallowing (and
// logging) any panic from SDK teardown. Safe for fire-and-forget
// stops and nil clients.
func stopWarpClientQuietly(client *warp.Client) {
	defer recoverPanicLog("warp client stop")
	if client == nil {
		return
	}
	_ = client.Stop()
}

func stopWarpRoute() {
	warpRouteMu.Lock()
	state := warpRoute
	warpRoute = nil
	warpRouteMu.Unlock()
	if state == nil {
		return
	}
	state.ready.Store(false)
	state.cancel()
	client, _ := state.snapshot()
	if client != nil {
		// warp-sdk drains active SOCKS connections for up to ten seconds in
		// Stop. Do not make VPN shutdown wait for that grace period; the
		// canceled route is already detached and can finish cleanup safely.
		go stopWarpClientQuietly(client)
	}
	mainLogger.Info("WARP route stopped; tunnel cleanup continues in background")
}

func currentWarpRoute() (*warpRouteState, error) {
	warpRouteMu.RLock()
	state := warpRoute
	warpRouteMu.RUnlock()
	if state == nil || !state.ready.Load() {
		return nil, errors.New("WARP route is not ready")
	}
	return state, nil
}

// warpReadyWait bounds how long a dial waits for the route to become
// ready instead of failing instantly during a transient probe gap.
const warpReadyWait = 2 * time.Second

// warpProbeInterval is the health-check cadence. The probe itself
// can take up to its 6s context on a failing path, so this is a
// floor on the effective period, not an exact rate.
const warpProbeInterval = 3 * time.Second

// warpProbePauseFailures is the sustained-failure count that pauses
// the route (ready=false) and triggers automatic endpoint rotation.
// At the probe cadence above this is roughly half a minute of
// consecutive failure — long enough to ride out trace-endpoint
// flakes that killed the route every few minutes at a threshold
// of 3, short enough to fast-fail rather than hang dials on a
// genuinely dead endpoint.
const warpProbePauseFailures = 6

func currentWarpRouteWait(ctx context.Context) (*warpRouteState, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	deadline := time.Now().Add(warpReadyWait)
	for {
		state, err := currentWarpRoute()
		if err == nil {
			return state, nil
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if time.Now().After(deadline) {
			return nil, err
		}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(100 * time.Millisecond):
		}
	}
}

// mobileWarpDialer adapts the WARP route to core.WarpDialer so DNS
// upstreams marked via_warp can egress through the tunnel. Both
// helpers already wait briefly for route readiness.
type mobileWarpDialer struct{}

func (mobileWarpDialer) DialTCP(ctx context.Context, target string) (net.Conn, error) {
	return dialWarpTCP(ctx, target)
}

func (mobileWarpDialer) DialPacketConn() (net.PacketConn, error) {
	return newWarpPacketConn()
}

func dialWarpTCP(ctx context.Context, target string) (net.Conn, error) {
	state, err := currentWarpRouteWait(ctx)
	if err != nil {
		return nil, err
	}
	_, socks := state.snapshot()
	if socks == "" {
		return nil, errors.New("WARP SOCKS5 proxy is unavailable")
	}
	return socksConnect(ctx, socks, target)
}

func newWarpPacketConn() (net.PacketConn, error) {
	state, err := currentWarpRouteWait(context.Background())
	if err != nil {
		return nil, err
	}
	_, socks := state.snapshot()
	if socks == "" {
		return nil, errors.New("WARP SOCKS5 proxy is unavailable")
	}
	return openSocksUDP(socks)
}

func socksConnect(ctx context.Context, proxyAddr, target string) (net.Conn, error) {
	d := net.Dialer{Timeout: 20 * time.Second}
	conn, err := d.DialContext(ctx, "tcp", proxyAddr)
	if err != nil {
		return nil, err
	}
	fail := func(err error) (net.Conn, error) { _ = conn.Close(); return nil, err }
	_ = conn.SetDeadline(time.Now().Add(25 * time.Second))
	if _, err = conn.Write([]byte{5, 1, 0}); err != nil {
		return fail(err)
	}
	var method [2]byte
	if _, err = io.ReadFull(conn, method[:]); err != nil || method != [2]byte{5, 0} {
		if err == nil {
			err = errors.New("WARP SOCKS5 proxy rejected no-auth method")
		}
		return fail(err)
	}
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		return fail(err)
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil {
		return fail(err)
	}
	request := []byte{5, 1, 0}
	request, err = appendSocksAddress(request, host)
	if err != nil {
		return fail(err)
	}
	request = binary.BigEndian.AppendUint16(request, uint16(port))
	if _, err = conn.Write(request); err != nil {
		return fail(err)
	}
	reply, err := readSocksReply(conn)
	if err != nil {
		return fail(err)
	}
	if reply != 0 {
		return fail(fmt.Errorf("WARP SOCKS5 CONNECT failed with status %d", reply))
	}
	_ = conn.SetDeadline(time.Time{})
	return conn, nil
}

func openSocksUDP(proxyAddr string) (net.PacketConn, error) {
	control, err := net.DialTimeout("tcp", proxyAddr, 10*time.Second)
	if err != nil {
		return nil, err
	}
	fail := func(err error) (net.PacketConn, error) { _ = control.Close(); return nil, err }
	_ = control.SetDeadline(time.Now().Add(12 * time.Second))
	if _, err = control.Write([]byte{5, 1, 0}); err != nil {
		return fail(err)
	}
	var method [2]byte
	if _, err = io.ReadFull(control, method[:]); err != nil || method != [2]byte{5, 0} {
		if err == nil {
			err = errors.New("WARP SOCKS5 proxy rejected UDP no-auth method")
		}
		return fail(err)
	}
	request := []byte{5, 3, 0, 1, 0, 0, 0, 0, 0, 0}
	if _, err = control.Write(request); err != nil {
		return fail(err)
	}
	addr, reply, err := readSocksBoundAddress(control)
	if err != nil {
		return fail(err)
	}
	if reply != 0 {
		return fail(fmt.Errorf("WARP SOCKS5 UDP ASSOCIATE failed with status %d", reply))
	}
	if !addr.Addr().IsValid() || addr.Addr().IsUnspecified() {
		addr = netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), addr.Port())
	}
	udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return fail(err)
	}
	_ = control.SetDeadline(time.Time{})
	return &socksUDPConn{control: control, udp: udp, relay: addr}, nil
}

type socksUDPConn struct {
	control   net.Conn
	udp       *net.UDPConn
	relay     netip.AddrPort
	closeOnce sync.Once
	closeErr  error
}

func (c *socksUDPConn) WriteTo(payload []byte, target net.Addr) (int, error) {
	host, portText, err := net.SplitHostPort(target.String())
	if err != nil {
		return 0, err
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil {
		return 0, err
	}
	frame := []byte{0, 0, 0}
	frame, err = appendSocksAddress(frame, host)
	if err != nil {
		return 0, err
	}
	frame = binary.BigEndian.AppendUint16(frame, uint16(port))
	frame = append(frame, payload...)
	_, err = c.udp.WriteToUDPAddrPort(frame, c.relay)
	if err != nil {
		return 0, err
	}
	return len(payload), nil
}

func (c *socksUDPConn) ReadFrom(b []byte) (int, net.Addr, error) {
	frame := make([]byte, 65535)
	n, _, err := c.udp.ReadFromUDPAddrPort(frame)
	if err != nil {
		return 0, nil, err
	}
	addr, offset, err := parseSocksUDPAddress(frame[:n])
	if err != nil {
		return 0, nil, err
	}
	payload := frame[offset:]
	copyN := copy(b, payload)
	if copyN != len(payload) {
		return copyN, addr, io.ErrShortBuffer
	}
	return copyN, addr, nil
}

func (c *socksUDPConn) Close() error {
	// Engine stop can race per-session cleanup; close underlying
	// sockets exactly once and share the result.
	c.closeOnce.Do(func() {
		udpErr := c.udp.Close()
		controlErr := c.control.Close()
		if udpErr != nil {
			c.closeErr = udpErr
		} else {
			c.closeErr = controlErr
		}
	})
	return c.closeErr
}
func (c *socksUDPConn) LocalAddr() net.Addr                { return c.udp.LocalAddr() }
func (c *socksUDPConn) SetDeadline(t time.Time) error      { return c.udp.SetDeadline(t) }
func (c *socksUDPConn) SetReadDeadline(t time.Time) error  { return c.udp.SetReadDeadline(t) }
func (c *socksUDPConn) SetWriteDeadline(t time.Time) error { return c.udp.SetWriteDeadline(t) }

func appendSocksAddress(dst []byte, host string) ([]byte, error) {
	if ip, err := netip.ParseAddr(strings.Trim(host, "[]")); err == nil {
		if ip.Is4() {
			a := ip.As4()
			return append(append(dst, 1), a[:]...), nil
		}
		a := ip.As16()
		return append(append(dst, 4), a[:]...), nil
	}
	if len(host) == 0 || len(host) > 255 {
		return nil, fmt.Errorf("invalid SOCKS5 host %q", host)
	}
	dst = append(dst, 3, byte(len(host)))
	return append(dst, host...), nil
}

func readSocksReply(r io.Reader) (byte, error) {
	var head [4]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return 0, err
	}
	if head[0] != 5 {
		return 0, errors.New("invalid WARP SOCKS5 response")
	}
	if _, _, err := readSocksAddressTail(r, head[3]); err != nil {
		return 0, err
	}
	return head[1], nil
}

func readSocksBoundAddress(r io.Reader) (netip.AddrPort, byte, error) {
	var head [4]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return netip.AddrPort{}, 0, err
	}
	if head[0] != 5 {
		return netip.AddrPort{}, 0, errors.New("invalid WARP SOCKS5 response")
	}
	addr, port, err := readSocksAddressTail(r, head[3])
	if err != nil {
		return netip.AddrPort{}, 0, err
	}
	return netip.AddrPortFrom(addr, port), head[1], nil
}

func readSocksAddressTail(r io.Reader, atyp byte) (netip.Addr, uint16, error) {
	var ip netip.Addr
	switch atyp {
	case 1:
		var b [4]byte
		if _, err := io.ReadFull(r, b[:]); err != nil {
			return ip, 0, err
		}
		ip = netip.AddrFrom4(b)
	case 4:
		var b [16]byte
		if _, err := io.ReadFull(r, b[:]); err != nil {
			return ip, 0, err
		}
		ip = netip.AddrFrom16(b)
	case 3:
		var l [1]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return ip, 0, err
		}
		if _, err := io.CopyN(io.Discard, r, int64(l[0])); err != nil {
			return ip, 0, err
		}
	default:
		return ip, 0, fmt.Errorf("unsupported SOCKS5 address type %d", atyp)
	}
	var p [2]byte
	if _, err := io.ReadFull(r, p[:]); err != nil {
		return ip, 0, err
	}
	return ip, binary.BigEndian.Uint16(p[:]), nil
}

func parseSocksUDPAddress(frame []byte) (net.Addr, int, error) {
	if len(frame) < 4 || frame[0] != 0 || frame[1] != 0 || frame[2] != 0 {
		return nil, 0, errors.New("invalid WARP SOCKS5 UDP frame")
	}
	pos := 3
	atyp := frame[pos]
	pos++
	var host string
	switch atyp {
	case 1:
		if len(frame) < pos+4+2 {
			return nil, 0, io.ErrUnexpectedEOF
		}
		host = netip.AddrFrom4([4]byte{frame[pos], frame[pos+1], frame[pos+2], frame[pos+3]}).String()
		pos += 4
	case 4:
		if len(frame) < pos+16+2 {
			return nil, 0, io.ErrUnexpectedEOF
		}
		var raw [16]byte
		copy(raw[:], frame[pos:pos+16])
		host = netip.AddrFrom16(raw).String()
		pos += 16
	case 3:
		if len(frame) < pos+1 {
			return nil, 0, io.ErrUnexpectedEOF
		}
		nameLen := int(frame[pos])
		pos++
		if len(frame) < pos+nameLen+2 {
			return nil, 0, io.ErrUnexpectedEOF
		}
		host = string(frame[pos : pos+nameLen])
		pos += nameLen
	default:
		return nil, 0, fmt.Errorf("unsupported WARP SOCKS5 UDP address type %d", atyp)
	}
	port := binary.BigEndian.Uint16(frame[pos : pos+2])
	pos += 2
	if ip, err := netip.ParseAddr(host); err == nil {
		return &net.UDPAddr{IP: net.IP(ip.AsSlice()), Port: int(port)}, pos, nil
	}
	return &net.UDPAddr{IP: net.ParseIP(host), Port: int(port)}, pos, nil
}
