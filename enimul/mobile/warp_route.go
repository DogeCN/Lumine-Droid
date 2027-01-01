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

	lumine "github.com/lzpls/enimul/internal/core"
	"github.com/lzpls/enimul/mobile/masque"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

func init() {
	// Route MASQUE package logs into the app session log.
	masque.SetLogger(func(format string, args ...any) {
		mainLogger.Info(fmt.Sprintf(format, args...))
	})
}

// AppRouteResolver is implemented by the Android VpnService. It maps an
// original TUN flow back to the app UID using VpnService.getConnectionOwnerUid.
type AppRouteResolver interface {
	// AppRoute returns 1 for WARP, 2 for NAT64 egress, 3 for direct
	// egress, 0 for the normal Lumine route, and -1 when Android could
	// not reliably identify the flow owner.
	AppRoute(protocol int32, localAddress string, localPort int32, remoteAddress string, remotePort int32) int32
}

const warpTunnelMTU = 1280

// warpTunnelDNS are the DNS servers queried through the tunnel for
// SOCKS name resolution (usque's defaults).
var warpTunnelDNS = []netip.Addr{
	netip.MustParseAddr("9.9.9.9"),
	netip.MustParseAddr("149.112.112.112"),
	netip.MustParseAddr("2620:fe::fe"),
	netip.MustParseAddr("2620:fe::9"),
}

type warpRouteState struct {
	// ctx is the route lifecycle context (the same one passed to
	// runMasqueRoute/probeWarpRoute); a pending auto-restart checks
	// it so an explicit stop that landed after the probe decided
	// to restart always wins over resurrection.
	ctx    context.Context
	mu     sync.RWMutex
	socks  string
	server *masque.SOCKS5Server
	tunnel *masque.Tunnel
	cancel context.CancelFunc
	ready  atomic.Bool
	// everReady records that the egress probe succeeded at least
	// once; before that, probe failures stay "starting" (first
	// handshake takes seconds and must not flash red).
	everReady atomic.Bool
	// probeFailures counts consecutive failed egress probes while
	// the tunnel claims to be connected.
	probeFailures atomic.Int32
	// runnerDead is set when the route runner goroutine exits for
	// good (registration failed, netstack setup failed). A dead
	// runner never recovers on its own: the whole route must be
	// restarted with a fresh state.
	runnerDead atomic.Bool
	// downLogged rate-limits the "tunnel down" probe log to once
	// per outage.
	downLogged atomic.Bool
	// restarting single-flights the automatic route restart.
	restarting atomic.Bool
}

func (s *warpRouteState) snapshot() string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.socks
}

// recordProbeFailure applies the sustained-failure rotation policy. The
// return values are (failures, rotate, becamePaused). Rotation is
// deliberately not gated on ready.Swap: after the first rotation ready
// is false, and a second consecutive failure window must rotate again
// instead of leaving the route paused on the same endpoint forever.
func (s *warpRouteState) recordProbeFailure() (failures int32, rotate, becamePaused bool) {
	failures = s.probeFailures.Add(1)
	if failures < warpProbePauseFailures {
		return failures, false, false
	}
	s.probeFailures.Store(0)
	return failures, true, s.ready.Swap(false)
}

func (s *warpRouteState) setServer(server *masque.SOCKS5Server, socks string) {
	s.mu.Lock()
	s.server = server
	s.socks = socks
	s.mu.Unlock()
}

func (s *warpRouteState) setTunnel(t *masque.Tunnel) {
	s.mu.Lock()
	s.tunnel = t
	s.mu.Unlock()
}

func (s *warpRouteState) tunnelHandle() *masque.Tunnel {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.tunnel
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
// is already running or the WARP switch is off).
func EnsureWarpRoute() {
	if !lumine.WarpEnabled() {
		return
	}
	startWarpRoute(getWorkingDir())
}

// applyWarpSwitch reconciles the tunnel with the global WARP switch of the
// config that was just loaded: on starts it (idempotent while a live
// tunnel exists), off tears it down so no tunnel, probe loop or SOCKS
// listener keeps running for a route nobody may use.
func applyWarpSwitch() {
	if lumine.WarpEnabled() {
		startWarpRoute(getWorkingDir())
		return
	}
	if warpRouteRunning() {
		mainLogger.Info("WARP switch is off: stopping the WARP route")
	}
	stopWarpRoute()
	warpRouteFailed.Store(false)
}

func warpRouteRunning() bool {
	warpRouteMu.RLock()
	defer warpRouteMu.RUnlock()
	return warpRoute != nil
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
// retry. Endpoint rotation also runs automatically when probes fail
// sustainedly (see the probe loop); this tap is the manual shortcut.
// A dead runner cannot be fixed by endpoint rotation — restart the
// whole route instead.
func RetryWarpRoute() {
	if !lumine.WarpEnabled() {
		return
	}
	warpRouteMu.RLock()
	state := warpRoute
	warpRouteMu.RUnlock()
	if state != nil {
		if state.runnerDead.Load() {
			mainLogger.Info("WARP route retry requested by user: restarting tunnel")
			restartWarpRoute(state)
			return
		}
		mainLogger.Info("WARP route retry requested by user: rotating endpoint")
		state.probeFailures.Store(0)
		state.ready.Store(false)
		if tunnel := state.tunnelHandle(); tunnel != nil {
			tunnel.Rotate()
		}
		return
	}
	startWarpRoute(getWorkingDir())
}

// restartWarpRoute tears the current route down and brings it up
// fresh (registration load, new netstack, new tunnel supervisor).
// Used when the runner died and neither the probe loop nor endpoint
// rotation can revive it.
func restartWarpRoute(state *warpRouteState) {
	// An explicit stop that landed after the probe loop decided to
	// restart wins: without this guard the supervisor resurrects
	// the tunnel during engine shutdown (the runner-dead exit is
	// indistinguishable from a crash), the engine stop then times
	// out, and the UI flips back to WARP-on after disconnect.
	if state == nil || state.ctx == nil || state.ctx.Err() != nil {
		return
	}
	warpRouteMu.RLock()
	current := warpRoute
	warpRouteMu.RUnlock()
	if current != state {
		return
	}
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
		// A tunnel supervisor is already up (e.g. mid-session
		// ensure after a selection change while running): keep it
		// instead of churning a fresh registration on every
		// settings tweak. A dead runner is the exception: fall
		// through and replace the corpse with a fresh state.
		return
	}

	ctx, cancel := context.WithCancel(context.Background())
	state := &warpRouteState{cancel: cancel, ctx: ctx}
	warpRouteMu.Lock()
	old := warpRoute
	warpRoute = state
	warpRouteMu.Unlock()
	warpRouteFailed.Store(false)
	if old != nil {
		old.cancel()
	}

	mainLogger.Info("WARP route starting (MASQUE over HTTP/3 with HTTP/2 fallback; first connection may take several seconds)")
	go runMasqueRoute(ctx, state, dataDir)
	go probeWarpRoute(ctx, state)
}

// runMasqueRoute owns the tunnel lifecycle: registration (first run
// only), netstack device, loopback SOCKS server, and the MASQUE
// tunnel supervisor. It blocks until ctx is cancelled or bring-up
// fails irrecoverably; cleanup runs here so stopWarpRoute never has
// to wait on it.
func runMasqueRoute(ctx context.Context, state *warpRouteState, dataDir string) {
	defer recoverPanicLog("masque route runner")
	// Registered first, runs last: by the time runnerDead is set,
	// the cleanups below have already executed.
	defer state.runnerDead.Store(true)

	configPath := filepath.Join(dataDir, "warp-masque", "config.json")
	cfg, err := masque.LoadOrRegister(ctx, configPath)
	if err != nil {
		if ctx.Err() == nil {
			mainLogger.Error("WARP MASQUE registration failed: ", err)
			warpRouteFailed.Store(true)
		}
		return
	}
	addresses := cfg.TunnelAddrs()
	if len(addresses) == 0 {
		mainLogger.Error("WARP MASQUE registration has no tunnel addresses")
		warpRouteFailed.Store(true)
		return
	}
	endpoints := cfg.Endpoints()
	if len(endpoints) == 0 {
		mainLogger.Error("WARP MASQUE registration has no endpoints")
		warpRouteFailed.Store(true)
		return
	}

	tunDev, tunNet, err := netstack.CreateNetTUN(addresses, warpTunnelDNS, warpTunnelMTU)
	if err != nil {
		mainLogger.Error("WARP MASQUE netstack creation failed: ", err)
		warpRouteFailed.Store(true)
		return
	}
	defer func() { _ = tunDev.Close() }()

	resolver := &masque.TunnelDNSResolver{
		TunNet:   tunNet,
		DNSAddrs: warpTunnelDNS,
		Timeout:  2 * time.Second,
	}
	server, err := masque.NewSOCKS5Server(masque.SOCKS5Config{
		Addr:       "127.0.0.1:0",
		Resolver:   resolver,
		TunNet:     tunNet,
		UDPTimeout: 60 * time.Second,
	})
	if err != nil {
		mainLogger.Error("WARP MASQUE SOCKS server creation failed: ", err)
		warpRouteFailed.Store(true)
		return
	}
	go func() {
		defer recoverPanicLog("masque socks server")
		if err := server.Start(); err != nil && ctx.Err() == nil {
			mainLogger.Error("WARP MASQUE SOCKS server stopped: ", err)
		}
	}()
	defer stopMasqueServerQuietly(server)

	// Wait for the listener to bind so probe/dial paths see an addr.
	bindDeadline := time.Now().Add(10 * time.Second)
	for server.Addr() == nil {
		if ctx.Err() != nil || time.Now().After(bindDeadline) {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	state.setServer(server, server.Addr().String())

	tlsConfig, err := cfg.ClientTLSConfig()
	if err != nil {
		mainLogger.Error("WARP MASQUE TLS config failed: ", err)
		warpRouteFailed.Store(true)
		return
	}
	tunnel := masque.NewTunnel(masque.TunnelConfig{
		TLSConfig:       tlsConfig,
		Endpoints:       endpoints,
		Device:          tunDev,
		MTU:             warpTunnelMTU,
		KeepalivePeriod: 25 * time.Second,
		ReconnectDelay:  time.Second,
		OnConnect: func(endpoint string) {
			mainLogger.Info("WARP MASQUE tunnel connected via ", endpoint)
		},
		OnDisconnect: func(endpoint string, err error) {
			mainLogger.Error("WARP MASQUE tunnel on ", endpoint, " disconnected: ", err)
		},
	})
	state.setTunnel(tunnel)
	tunnel.Run(ctx)
}

// probeWarpRoute is the health-check loop. While the MASQUE session
// is down it only watches for a dead runner; once connected it
// probes the egress IP through SOCKS and pauses/rotates the route
// on sustained failure.
func probeWarpRoute(ctx context.Context, state *warpRouteState) {
	defer recoverPanicLog("warp route probe loop")
	ticker := time.NewTicker(warpProbeInterval)
	defer ticker.Stop()
	var lastProbeOK time.Time
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}

		socks := state.snapshot()
		if socks == "" {
			continue
		}
		tunnel := state.tunnelHandle()
		if tunnel == nil || !tunnel.Connected() {
			// Session down (connecting/rotating) or never came
			// up: failures here are not egress failures, do not
			// count them toward the pause threshold. Log once
			// per outage; restart the route if the runner died.
			if state.everReady.Load() && state.downLogged.CompareAndSwap(false, true) {
				mainLogger.Error("WARP MASQUE tunnel is down; will reconnect")
			}
			if state.runnerDead.Load() && state.restarting.CompareAndSwap(false, true) {
				mainLogger.Info("WARP route runner is dead; restarting WARP route")
				go restartWarpRoute(state)
			}
			continue
		}

		probeCtx, probeCancel := context.WithTimeout(ctx, 6*time.Second)
		ip, probeErr := probeEgress(probeCtx, socks)
		probeCancel()
		if probeErr == nil {
			lastProbeOK = time.Now()
			state.everReady.Store(true)
			state.downLogged.Store(false)
			warpRouteFailed.Store(false)
			state.probeFailures.Store(0)
			if state.ready.CompareAndSwap(false, true) {
				mainLogger.Info("WARP egress probe succeeded; route enabled (health checks continue), egress ", ip)
			}
			continue
		}

		// Debounce: a few failed egress probes (the HTTPS echo
		// check is fragile on lossy paths) must not pause the
		// route — every new WARP-routed dial hard-fails while
		// ready=false. Only sustained failure pauses it (and
		// then triggers endpoint rotation).
		failures, rotate, becamePaused := state.recordProbeFailure()
		// A flap (success resets the counter) would log "#1" on
		// every single dropped probe; only log the first failure
		// when the route has not had a successful probe recently.
		if failures%10 == 0 || (failures == 1 && (lastProbeOK.IsZero() || time.Since(lastProbeOK) > 30*time.Second)) {
			mainLogger.Error("WARP egress probe failed #", failures, ": ", probeErr)
		}
		if rotate {
			if becamePaused {
				mainLogger.Error("WARP egress probe failed repeatedly; WARP traffic is paused, rotating endpoint")
			} else {
				mainLogger.Error("WARP egress probe failed repeatedly; rotating to another endpoint")
			}
			// A paused route on the same endpoint stays paused until
			// that endpoint revives by luck. Rotate on every sustained
			// failure window, including subsequent windows while ready
			// is already false; probes re-enable the route on success.
			tunnel.Rotate()
		}
	}
}

// probeEgress fetches the Cloudflare trace document through the
// SOCKS server and returns the egress IP it reports.
func probeEgress(ctx context.Context, socks string) (string, error) {
	conn, err := socksConnect(ctx, socks, "www.cloudflare.com:80")
	if err != nil {
		return "", err
	}
	defer func() { _ = conn.Close() }()
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
	}
	if _, err := io.WriteString(conn, "GET /cdn-cgi/trace HTTP/1.1\r\nHost: www.cloudflare.com\r\nConnection: close\r\n\r\n"); err != nil {
		return "", err
	}
	body, err := io.ReadAll(io.LimitReader(conn, 4096))
	if err != nil {
		return "", err
	}
	for line := range strings.SplitSeq(string(body), "\n") {
		if ip, ok := strings.CutPrefix(line, "ip="); ok {
			ip = strings.TrimSpace(ip)
			if ip != "" {
				return ip, nil
			}
		}
	}
	return "", errors.New("egress trace response has no ip= line")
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

// stopMasqueServerQuietly closes a MASQUE SOCKS server, swallowing
// (and logging) any panic from teardown. Safe for nil servers.
func stopMasqueServerQuietly(server *masque.SOCKS5Server) {
	defer recoverPanicLog("masque socks server stop")
	if server == nil {
		return
	}
	_ = server.Close()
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
	// Cancelling ctx unwinds the runner (tunnel supervisor, SOCKS
	// server, netstack device) in its own goroutine; shutdown must
	// not wait for that cleanup.
	state.cancel()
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

// errWarpDisabled is what every WARP dial fails with while the global WARP
// switch is off: immediately, never after the readiness wait below.
var errWarpDisabled = errors.New("WARP is turned off")

func currentWarpRouteWait(ctx context.Context) (*warpRouteState, error) {
	if !lumine.WarpEnabled() {
		return nil, errWarpDisabled
	}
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
	socks := state.snapshot()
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
	socks := state.snapshot()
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
