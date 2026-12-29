package mobile

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
	F "github.com/lzpls/enimul/internal/fmt"
	"github.com/lzpls/enimul/internal/log"
	"github.com/miekg/dns"
	"github.com/xjasonlyu/tun2socks/v2/metadata"
	"github.com/xjasonlyu/tun2socks/v2/proxy/proto"
)

// warpAffinity remembers destinations whose direct path failed at
// dial time (refused/timeout: IP-level blocking) or mid-transfer
// (injected reset), so the next flows to them go straight via the
// WARP tunnel instead of paying the failure first. Entries expire
// after warpAffinityTTL; this is a learned shortcut, never a
// config change — blocked rules still apply before it.
var warpAffinityState = struct {
	sync.Mutex
	expiry map[string]time.Time
}{expiry: make(map[string]time.Time)}

const warpAffinityTTL = 10 * time.Minute

func affinityKeyOf(plan lumine.DialPlan) string {
	if plan.RecoveredDomain != "" {
		return plan.RecoveredDomain
	}
	if plan.TargetHost != "" {
		return plan.TargetHost
	}
	return plan.OriginHost
}

func warpAffinityHit(key string) bool {
	if key == "" {
		return false
	}
	warpAffinityState.Lock()
	defer warpAffinityState.Unlock()
	exp, ok := warpAffinityState.expiry[key]
	if !ok {
		return false
	}
	if time.Now().After(exp) {
		delete(warpAffinityState.expiry, key)
		return false
	}
	return true
}

func learnWarpAffinity(key string) {
	if key == "" {
		return
	}
	warpAffinityState.Lock()
	defer warpAffinityState.Unlock()
	if len(warpAffinityState.expiry) > 512 {
		warpAffinityState.expiry = make(map[string]time.Time)
	}
	warpAffinityState.expiry[key] = time.Now().Add(warpAffinityTTL)
}

// isDialBlockError classifies stage-1 (dial-time) blocking evidence:
// the peer/socket refused or never answered, as opposed to local
// errors (bad address, canceled context) that retrying elsewhere
// cannot fix.
func isDialBlockError(err error) bool {
	if errors.Is(err, syscall.ECONNREFUSED) || errors.Is(err, syscall.ETIMEDOUT) ||
		errors.Is(err, syscall.EHOSTUNREACH) || errors.Is(err, syscall.ENETUNREACH) {
		return true
	}
	s := err.Error()
	return strings.Contains(s, "connection refused") || strings.Contains(s, "i/o timeout") ||
		strings.Contains(s, "network is unreachable") || strings.Contains(s, "no route to host")
}

type LumineProxy struct{}

var tcpDialID, udpDialID lumine.Counter

func (p *LumineProxy) Addr() string {
	return "lumine"
}

func (p *LumineProxy) Proto() proto.Proto {
	return proto.Direct
}

func (p *LumineProxy) DialContext(ctx context.Context, m *metadata.Metadata) (retConn net.Conn, retErr error) {
	defer func() {
		if r := recover(); r != nil {
			recoverPanicLog("TCP DialContext")
			retConn, retErr = nil, fmt.Errorf("tcp dial panic: %v", r)
		}
	}()
	if m == nil || !m.DstIP.IsValid() {
		return nil, fmt.Errorf("invalid tcp metadata: %+v", m)
	}

	originHost := m.DstIP.String()
	logger := lumine.NewSessionLogger(F.ConnIDToHex5('T', tcpDialID.Next()))
	if lumine.IsVPNDNSAddress(originHost, int(m.DstPort)) {
		logger.Debug("Hijacking TCP DNS for", net.JoinHostPort(originHost, fmt.Sprintf("%d", m.DstPort)))
		return newLocalDNSTCPConn(logger)
	}

	route := appRoute(6, m.SrcIP, m.SrcPort, m.DstIP, m.DstPort)
	if route == 1 {
		// App-level WARP egress bypasses routing rules entirely: no
		// policy blocking, host pinning, NAT64 synthesis, or mode
		// wrapping. Fake-IP destinations are resolved back to real
		// IPs only (the WARP SOCKS egress cannot route fake ranges).
		target := net.JoinHostPort(originHost, fmt.Sprintf("%d", m.DstPort))
		if lumine.IsFakeIP(originHost) {
			if pure, ok := lumine.PureResolveForWarp(originHost); ok {
				target = net.JoinHostPort(pure, fmt.Sprintf("%d", m.DstPort))
			} else {
				logger.Error("WARP app route: fake-ip destination has no pure resolution: ", originHost)
			}
		}
		logger.Info("App route: WARP bypass ->", target)
		conn, err := dialWarpTCP(ctx, target)
		if err != nil {
			logger.Error("Connection failed:", err)
			return nil, err
		}
		lumine.IncTCPConn()
		return lumine.NewSessionConnLogged(conn, logger, target), nil
	}

	plan, err := lumine.PlanRequest(lumine.RequestContext{
		Source: lumine.RequestSourceMobile,
		Host:   originHost,
		Port:   int(m.DstPort),
	}, logger)
	if err != nil {
		logger.Error("Build dial plan:", err)
		return nil, err
	}
	if plan.Blocked {
		lumine.AddBlockedConn()
		logger.Info("Connection blocked:", originHost)
		return nil, fmt.Errorf("blocked by policy: %s", originHost)
	}

	affinityKey := affinityKeyOf(plan)
	viaAffinity := plan.Policy.Mode != lumine.ModeWarp && warpAffinityHit(affinityKey)

	// Policy-selected (or learned-affinity) WARP egress: rules stay
	// in charge (blocking above already applied), but the
	// connection itself leaves via the WARP tunnel instead of a
	// direct/NAT64 dial, with no desync wrapping. Fake-IP targets
	// go back to pure resolutions.
	if plan.Policy.Mode == lumine.ModeWarp || viaAffinity {
		warpTarget := plan.TargetAddress()
		if lumine.IsFakeIP(originHost) {
			if pure, ok := lumine.PureResolveForWarp(originHost); ok {
				warpTarget = net.JoinHostPort(pure, fmt.Sprintf("%d", m.DstPort))
			} else {
				logger.Error("Policy WARP route: fake-ip destination has no pure resolution: ", originHost)
			}
		}
		if viaAffinity {
			logger.Info("Affinity route: WARP (learned) ->", warpTarget)
		} else {
			logger.Info("Policy route: WARP ->", warpTarget)
		}
		wconn, werr := dialWarpTCP(ctx, warpTarget)
		if werr != nil {
			logger.Error("Connection failed:", werr)
			return nil, werr
		}
		lumine.IncTCPConn()
		logDialPlan(logger, "TCP", plan, warpTarget)
		return lumine.NewSessionConnLogged(wconn, logger, warpTarget), nil
	}

	target := plan.TargetAddress()
	var conn net.Conn
	switch route {
	case -1:
		// Owner identification failed (already retried resolver-side):
		// refuse the flow rather than leak it out via a direct exit
		// nobody selected for this app. A failed flow is recoverable;
		// a silently mis-exited one is the Block bug. Keep the log
		// loud — this line is the diagnosis trail.
		logger.Error("Cannot identify app owner for WARP app routing; refusing direct fallback: ", m.SourceAddress(), " -> ", m.DestinationAddress())
		return nil, fmt.Errorf("cannot identify app owner for WARP app routing; refusing direct fallback")
	default:
		dialer := &net.Dialer{Timeout: lumine.DefaultDialTimeout(plan.Policy)}
		targets := plan.TargetCandidates
		if len(targets) == 0 {
			targets = []string{target}
		}
		for i, candidate := range targets {
			conn, err = dialer.DialContext(ctx, "tcp", candidate)
			if err == nil {
				if i < len(plan.NAT64Prefixes) {
					lumine.ReportNAT64DialResult(plan.NAT64Prefixes[i], true)
				}
				break
			}
			if i < len(plan.NAT64Prefixes) {
				lumine.ReportNAT64DialResult(plan.NAT64Prefixes[i], false)
				logger.Info("NAT64 node failed, trying next: ", plan.NAT64Prefixes[i], ": ", err)
			}
		}
	}
	if err != nil && route == 0 && isDialBlockError(err) {
		// Stage-1 blocking (SYN refused/timed out): remember this
		// destination prefers the WARP egress and retry once over
		// the tunnel right away, instead of failing the flow.
		learnWarpAffinity(affinityKey)
		logger.Error("Connection failed:", err, " (dial-blocked; learned WARP affinity for ", affinityKey, ", retrying via WARP)")
		warpTarget := plan.TargetAddress()
		if len(plan.NAT64Prefixes) > 0 || lumine.IsFakeIP(plan.TargetHost) {
			host := originHost
			if lumine.IsFakeIP(originHost) {
				if pure, ok := lumine.PureResolveForWarp(originHost); ok {
					host = pure
				}
			}
			warpTarget = net.JoinHostPort(host, fmt.Sprintf("%d", m.DstPort))
		}
		if wconn, werr := dialWarpTCP(ctx, warpTarget); werr == nil {
			lumine.IncTCPConn()
			logDialPlan(logger, "TCP", plan, warpTarget)
			return lumine.NewSessionConnLogged(wconn, logger, warpTarget), nil
		} else {
			logger.Error("WARP fallback failed:", werr)
		}
		return nil, err
	}
	if err != nil {
		logger.Error("Connection failed:", err)
		return nil, err
	}
	lumine.IncTCPConn()
	conn = lumine.NewSessionConnLoggedOnErr(conn, logger, target, func(terr error) {
		if strings.Contains(terr.Error(), "reset by peer") {
			learnWarpAffinity(affinityKey)
			logger.Info("WARP affinity learned for ", affinityKey, ": mid-transfer reset")
		}
	})

	logDialPlan(logger, "TCP", plan, target)
	switch plan.Policy.Mode {
	case lumine.ModeTTLD:
		logger.Info("Downgrading ttl-d to raw in direct bridge for stability")
		return conn, nil
	default:
		return lumine.WrapTCPConn(conn, plan, logger), nil
	}
}

func (p *LumineProxy) DialUDP(m *metadata.Metadata) (retPC net.PacketConn, retErr error) {
	defer func() {
		if r := recover(); r != nil {
			recoverPanicLog("UDP DialUDP")
			retPC, retErr = nil, fmt.Errorf("udp dial panic: %v", r)
		}
	}()
	logger := lumine.NewSessionLogger(F.ConnIDToHex5('U', udpDialID.Next()))
	if m == nil || !m.DstIP.IsValid() {
		logger.Error("Invalid UDP metadata:", m)
		return nil, fmt.Errorf("invalid udp metadata: %+v", m)
	}
	var packetConn net.PacketConn
	var err error
	route := int32(0)
	if !lumine.IsVPNDNSAddress(m.DstIP.String(), int(m.DstPort)) {
		route = appRoute(17, m.SrcIP, m.SrcPort, m.DstIP, m.DstPort)
	}
	switch route {
	case 1:
		logger.Info("App route: WARP UDP ->", m.DestinationAddress())
		packetConn, err = newWarpPacketConn()
	case -1:
		logger.Error("Cannot identify app owner for WARP app routing; refusing direct fallback: ", m.SourceAddress(), " -> ", m.DestinationAddress())
		return nil, fmt.Errorf("cannot identify app owner for WARP app routing; refusing direct fallback")
	default:
		if lumine.WarpPolicyActive() {
			// A policy may select the WARP egress for this
			// destination (fake-IP domain recovery included);
			// plan once now so the flow can take the WARP
			// passthrough. Blocked plans stay on the direct
			// conn so WriteTo enforces the block per packet.
			if plan, perr := lumine.PlanRequest(lumine.RequestContext{
				Source: lumine.RequestSourceMobile,
				Host:   m.DstIP.String(),
				Port:   int(m.DstPort),
			}, logger); perr == nil && !plan.Blocked && (plan.Policy.Mode == lumine.ModeWarp || warpAffinityHit(affinityKeyOf(plan))) {
				logger.Info("Policy route: WARP UDP ->", m.DestinationAddress())
				route = 1
				packetConn, err = newWarpPacketConn()
			} else {
				packetConn, err = lumine.NewDirectPacketConn(30 * time.Second)
			}
		} else {
			packetConn, err = lumine.NewDirectPacketConn(30 * time.Second)
		}
	}
	if err != nil {
		logger.Error("Open UDP packet conn:", err)
		return nil, err
	}
	lumine.IncUDPConn()
	logger.Debug("UDP relay ready for", m.DestinationAddress())
	queued := newQueuedPacketConn(lumine.NewSessionPacketConn(packetConn))
	lpc := &luminePacketConn{
		PacketConn: queued,
		queued:     queued,
		logger:     logger,
	}
	lpc.warpBypass.Store(route == 1)
	return lpc, nil
}

type luminePacketConn struct {
	net.PacketConn
	logger log.Logger

	// planCache memoizes the dial plan per destination IP. Without it,
	// every UDP packet pays a full PlanRequest plus a logDialPlan line
	// (string formatting + locked session-log file write); at QUIC
	// media packet rates that stalls the flow. Misses still plan and
	// log exactly as before, once per destination per conn.
	planMu    sync.Mutex
	planCache map[string]cachedUDPPlan

	// QUIC SNI sniffing state: Initial packets are buffered until the
	// ClientHello SNI is recovered (or sniffing gives up), so the whole
	// flow—including the handshake—uses the domain plan instead of
	// leaking out via the IP-only plan.
	sniffMu     sync.Mutex
	sniffDone   bool
	sniffDomain string
	// sniffForce mirrors SniffOverrideAlways: use the sniffed domain's
	// plan even when no explicit domain rule matched.
	sniffForce bool
	sniffBuf   [][]byte

	queued *queuedPacketConn

	// warpBypass marks WARP-egress flows (app-level selection, a
	// warp-mode plan known at dial time, or a sniffed-domain warp
	// plan that switched the egress mid-flow): packets go to the
	// WARP PacketConn with no rule transforms (no sniffing, no
	// global UDP443 drop, no plan-based destination rewriting).
	// Fake-IP destinations are resolved to real IPs once (warpDst).
	warpBypass atomic.Bool
	warpDst      *net.UDPAddr
	warpDstTried bool
}

// cachedUDPPlan memoizes one flow's dial plan (resolved destination
// plus the full plan, whose Policy carries sniff_override for the
// QUIC path).
type cachedUDPPlan struct {
	dst  *net.UDPAddr
	plan lumine.DialPlan
}

func (pc *luminePacketConn) WriteTo(b []byte, addr net.Addr) (written int, err error) {
	defer func() {
		if r := recover(); r != nil {
			recoverPanicLog("UDP WriteTo")
			written, err = 0, fmt.Errorf("udp write panic: %v", r)
		}
	}()
	udpAddr, ok := addr.(*net.UDPAddr)
	if !ok {
		var err error
		udpAddr, err = net.ResolveUDPAddr("udp", addr.String())
		if err != nil {
			return 0, err
		}
	}

	dstIP := udpAddr.IP
	if addrPort, err := netip.ParseAddrPort(addr.String()); err == nil {
		dstIP = net.IP(addrPort.Addr().AsSlice())
	}
	if len(dstIP) == 0 {
		return 0, fmt.Errorf("invalid udp destination: %v", addr)
	}

	if lumine.IsVPNDNSAddress(dstIP.String(), udpAddr.Port) {
		return pc.handleDNSQuery(b, udpAddr)
	}

	if pc.warpBypass.Load() {
		return pc.writeWarpPassthrough(b, udpAddr)
	}

	// Global UDP/443 drop (top-level config switch): swallow QUIC
	// packets so apps fall back to TCP, whose path is fully planned.
	if udpAddr.Port == 443 && lumine.ShouldBlockUDP443() {
		pc.logger.Info("Drop UDP 443 (global): ", addr.String())
		return len(b), nil
	}

	if handled, err := pc.sniffStep(b, dstIP.String(), udpAddr.Port); handled {
		if err != nil {
			return 0, err
		}
		return len(b), nil
	}
	return pc.writePlanned(b, dstIP.String(), udpAddr.Port)
}

// switchToWarpEgress moves this flow's egress to the WARP tunnel:
// the queued conn's base is swapped (its read pump follows), so
// packets already buffered by sniffing flush over WARP and later
// packets take the passthrough. Used when a warp-mode plan only
// becomes certain after dial time — a sniffed QUIC domain, or a
// hot-reloaded config. Safe to call repeatedly.
func (pc *luminePacketConn) switchToWarpEgress() error {
	if pc.warpBypass.Load() {
		return nil
	}
	pc.planMu.Lock()
	defer pc.planMu.Unlock()
	if pc.warpBypass.Load() {
		return nil
	}
	wpc, err := newWarpPacketConn()
	if err != nil {
		pc.logger.Error("Policy WARP UDP switch failed: ", err)
		return err
	}
	pc.queued.replaceBase(lumine.NewSessionPacketConn(wpc))
	pc.warpBypass.Store(true)
	return nil
}

// writeWarpPassthrough forwards packets for app-level WARP flows
// with no routing-rule transforms. The destination is used as-is,
// except fake-IP destinations, which resolve (once per conn) to
// real IPs because the WARP SOCKS egress cannot route fake ranges.
func (pc *luminePacketConn) writeWarpPassthrough(b []byte, udpAddr *net.UDPAddr) (int, error) {
	dst := udpAddr
	if lumine.IsFakeIP(udpAddr.IP.String()) {
		pc.planMu.Lock()
		if !pc.warpDstTried {
			pc.warpDstTried = true
			if pure, ok := lumine.PureResolveForWarp(udpAddr.IP.String()); ok {
				if ip := net.ParseIP(pure); ip != nil {
					pc.warpDst = &net.UDPAddr{IP: ip, Port: udpAddr.Port, Zone: udpAddr.Zone}
				}
			}
			if pc.warpDst == nil {
				pc.logger.Error("WARP UDP: fake-ip destination has no pure resolution: ", udpAddr.String())
			}
		}
		dst = pc.warpDst
		pc.planMu.Unlock()
		if dst == nil {
			dst = udpAddr
		}
	}
	return pc.PacketConn.WriteTo(b, dst)
}

// sniffStep buffers QUIC Initial packets until the domain can be
// recovered from the ClientHello SNI, then flushes them through the
// domain plan. It reports handled=true when the packet was consumed
// (buffered or flushed here); handled=false means "proceed normally".
func (pc *luminePacketConn) sniffStep(payload []byte, dstIP string, port int) (bool, error) {
	pc.sniffMu.Lock()
	if pc.sniffDone {
		pc.sniffMu.Unlock()
		return false, nil
	}
	if port != 443 || !lumine.LooksLikeQUICInitial(payload) {
		pc.sniffDone = true
		pc.sniffMu.Unlock()
		return false, nil
	}
	pc.sniffBuf = append(pc.sniffBuf, append([]byte(nil), payload...))
	sni, ok := lumine.ExtractQUICSNI(pc.sniffBuf)
	if !ok && len(pc.sniffBuf) < 6 {
		pc.sniffMu.Unlock()
		return true, nil // buffered; awaiting more Initial packets
	}
	pc.sniffDone = true
	buffered := pc.sniffBuf
	pc.sniffBuf = nil
	pc.sniffMu.Unlock()

	if ok {
		// Honor the same sniff_override semantics as the TCP path:
		// the base (IP) plan's policy decides whether the sniffed
		// domain may override routing. Unset/Off keeps IP routing.
		// Done outside sniffMu: planning may resolve over the network.
		mode := lumine.SniffOverrideUnset
		if _, basePlan, perr := pc.planOf("i:"+dstIP, dstIP, port); perr == nil {
			mode = basePlan.Policy.SniffOverrideMode
		}
		pc.sniffMu.Lock()
		switch mode {
		case lumine.SniffOverrideAlways:
			pc.sniffDomain = sni
			pc.sniffForce = true
		case lumine.SniffOverridePolicyExists, lumine.SniffOverrideRouteOnly:
			pc.sniffDomain = sni
		}
		pc.sniffMu.Unlock()
	}

	for _, pkt := range buffered {
		if _, err := pc.writePlanned(pkt, dstIP, port); err != nil {
			return true, err
		}
	}
	return true, nil
}

// writePlanned sends payload using the cached (or freshly built) plan
// for this flow: the sniffed domain when one was recovered and
// accepted (see sniffStep), otherwise the destination IP.
func (pc *luminePacketConn) writePlanned(payload []byte, dstIP string, port int) (int, error) {
	pc.sniffMu.Lock()
	domain := pc.sniffDomain
	force := pc.sniffForce
	pc.sniffMu.Unlock()

	if domain != "" {
		dst, plan, err := pc.planOf("d:"+domain, domain, port)
		if err != nil {
			if pc.logger != nil {
				pc.logger.Error("UDP sniffed-domain plan failed, falling back to IP: ", err)
			}
		} else if plan.Blocked && (plan.MatchedDomain || force) {
			lumine.AddBlockedConn()
			return 0, fmt.Errorf("blocked by policy: %s", domain)
		} else if plan.MatchedDomain || force {
			if plan.Policy.Mode == lumine.ModeWarp {
				if err := pc.switchToWarpEgress(); err != nil {
					return 0, err
				}
				pc.logger.Info("Policy route: WARP UDP (sniffed domain) -> ", dst)
			}
			return pc.PacketConn.WriteTo(payload, dst)
		}
		// Sniffed name (e.g. an ECH public name) matched no domain rule
		// and force is off: routing by re-resolving it would change the
		// destination the app chose. Drop the domain for good.
		pc.sniffMu.Lock()
		pc.sniffDomain = ""
		pc.sniffForce = false
		pc.sniffMu.Unlock()
	}

	dst, plan, err := pc.planOf("i:"+dstIP, dstIP, port)
	if err != nil {
		return 0, err
	}
	if plan.Blocked {
		lumine.AddBlockedConn()
		return 0, fmt.Errorf("blocked by policy: %s", dstIP)
	}
	if plan.Policy.Mode == lumine.ModeWarp && !pc.warpBypass.Load() {
		// The dial-time plan did not select WARP (e.g. the config
		// changed mid-flow); switch now and send via passthrough
		// semantics so fake-IP destinations resolve purely.
		if err := pc.switchToWarpEgress(); err != nil {
			return 0, err
		}
		dstIPAddr := net.ParseIP(dstIP)
		if dstIPAddr != nil {
			return pc.writeWarpPassthrough(payload, &net.UDPAddr{IP: dstIPAddr, Port: port})
		}
	}
	return pc.PacketConn.WriteTo(payload, dst)
}

// planOf returns the cached dial destination for cacheKey, planning
// (and logging) on first use. Blocked plans are returned without a
// cached destination; resolving failures are returned as errors.
func (pc *luminePacketConn) planOf(cacheKey, host string, port int) (*net.UDPAddr, lumine.DialPlan, error) {
	pc.planMu.Lock()
	if pc.planCache == nil {
		pc.planCache = make(map[string]cachedUDPPlan)
	}
	cached, hit := pc.planCache[cacheKey]
	pc.planMu.Unlock()
	if hit {
		return cached.dst, cached.plan, nil
	}

	plan, err := lumine.PlanRequest(lumine.RequestContext{
		Source: lumine.RequestSourceMobile,
		Host:   host,
		Port:   port,
	}, pc.logger)
	if err != nil {
		return nil, plan, err
	}
	if plan.Blocked {
		return nil, plan, nil
	}
	targetAddr := plan.TargetAddress()
	if len(plan.TargetCandidates) > 0 {
		targetAddr = plan.TargetCandidates[0]
	}
	dst, err := net.ResolveUDPAddr("udp", targetAddr)
	if err != nil {
		return nil, plan, err
	}
	logDialPlan(pc.logger, "UDP", plan, dst.String())

	pc.planMu.Lock()
	if len(pc.planCache) >= 64 {
		pc.planCache = make(map[string]cachedUDPPlan)
	}
	pc.planCache[cacheKey] = cachedUDPPlan{dst: dst, plan: plan}
	pc.planMu.Unlock()

	return dst, plan, nil
}

func (pc *luminePacketConn) handleDNSQuery(payload []byte, addr *net.UDPAddr) (int, error) {
	pc.logger.Debug("DNS hijack recv:", summarizeDNSPacket(payload))
	resp, err := lumine.HandleDNSQueryPacket(payload)
	if err != nil {
		pc.logger.Error("Handle hijacked DNS query:", err)
		return 0, err
	}

	queue, ok := pc.PacketConn.(*queuedPacketConn)
	if !ok {
		return 0, fmt.Errorf("queued packet conn unavailable")
	}
	if err := queue.EnqueuePacket(resp, addr); err != nil {
		return 0, err
	}

	pc.logger.Debug("DNS hijack resp:", summarizeDNSPacket(resp), "to", addr.String())
	return len(payload), nil
}

func logDialPlan(logger log.Logger, network string, plan lumine.DialPlan, target string) {
	if !plan.MatchedDomain && !plan.MatchedIP && !plan.Blocked {
		return
	}

	message := joinPlanLogMessage(network, plan, target)
	switch plan.Policy.Mode {
	case lumine.ModeDirect, lumine.ModeRaw:
		logger.Debug(message)
	default:
		logger.Info(message)
	}
}

func joinPlanLogMessage(network string, plan lumine.DialPlan, target string) string {
	origin := plan.OriginAddress()
	if plan.RecoveredDomain != "" {
		origin = plan.RecoveredDomain
		if plan.OriginPort > 0 {
			origin = net.JoinHostPort(origin, fmt.Sprintf("%d", plan.OriginPort))
		}
	}
	return fmt.Sprintf("%s %s -> %s mode=%s", network, origin, target, plan.Policy.Mode)
}

func summarizeDNSPacket(payload []byte) string {
	msg := new(dns.Msg)
	if err := msg.Unpack(payload); err != nil {
		return fmt.Sprintf("unpack_failed bytes=%d err=%v", len(payload), err)
	}
	if len(msg.Question) == 0 {
		return fmt.Sprintf(
			"id=%d questions=0 answers=%d rcode=%s%s",
			msg.Id,
			len(msg.Answer),
			dns.RcodeToString[msg.Rcode],
			summarizeDNSAnswers(msg.Answer),
		)
	}

	q := msg.Question[0]
	qtype := dns.TypeToString[q.Qtype]
	if qtype == "" {
		qtype = fmt.Sprintf("TYPE%d", q.Qtype)
	}
	return fmt.Sprintf(
		"id=%d q=%s type=%s answers=%d rcode=%s%s",
		msg.Id,
		q.Name,
		qtype,
		len(msg.Answer),
		dns.RcodeToString[msg.Rcode],
		summarizeDNSAnswers(msg.Answer),
	)
}

func summarizeDNSAnswers(answers []dns.RR) string {
	if len(answers) == 0 {
		return ""
	}

	limit := min(len(answers), 3)

	parts := make([]string, 0, limit)
	for i := range limit {
		switch rr := answers[i].(type) {
		case *dns.A:
			parts = append(parts, "A="+rr.A.String())
		case *dns.AAAA:
			parts = append(parts, "AAAA="+rr.AAAA.String())
		case *dns.CNAME:
			parts = append(parts, "CNAME="+rr.Target)
		case *dns.HTTPS:
			parts = append(parts, "HTTPS")
		case *dns.SVCB:
			parts = append(parts, "SVCB")
		default:
			rrType := dns.TypeToString[answers[i].Header().Rrtype]
			if rrType == "" {
				rrType = fmt.Sprintf("TYPE%d", answers[i].Header().Rrtype)
			}
			parts = append(parts, rrType)
		}
	}

	summary := " [" + joinAnswerParts(parts) + "]"
	if len(answers) > limit {
		summary += fmt.Sprintf(" +%d", len(answers)-limit)
	}
	return summary
}

func joinAnswerParts(parts []string) string {
	if len(parts) == 0 {
		return ""
	}
	result := parts[0]
	for i := 1; i < len(parts); i++ {
		result += ", " + parts[i]
	}
	return result
}

