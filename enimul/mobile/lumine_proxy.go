package mobile

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
	F "github.com/lzpls/enimul/internal/fmt"
	"github.com/lzpls/enimul/internal/log"
	"github.com/miekg/dns"
	"github.com/xjasonlyu/tun2socks/v2/metadata"
	"github.com/xjasonlyu/tun2socks/v2/proxy/proto"
)

type LumineProxy struct{}

const (
	appRouteUnknown int32 = -1
	appRouteDefault int32 = 0
	appRouteWarp    int32 = 1
	appRouteNAT64   int32 = 2
	appRouteDirect  int32 = 3
)

func coreAppRoute(route int32) lumine.AppRoute {
	switch route {
	case appRouteWarp:
		return lumine.AppRouteWarp
	case appRouteNAT64:
		return lumine.AppRouteNAT64
	case appRouteDirect:
		return lumine.AppRouteDirect
	default:
		return lumine.AppRouteDefault
	}
}

var tcpDialID, udpDialID lumine.Counter

func (p *LumineProxy) Addr() string {
	return "lumine"
}

func (p *LumineProxy) Proto() proto.Proto {
	return proto.Direct
}

func (p *LumineProxy) DialContext(ctx context.Context, m *metadata.Metadata) (retConn net.Conn, retErr error) {
	// aud is the connection-audit entry of this flow (nil until the flow
	// is known to be worth auditing; every method is nil-safe). It is
	// finalized after the recover below has turned a panic into retErr.
	var aud *connAuditEntry
	defer func() { aud.end(retErr) }()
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

	aud = auditStart("tcp", netip.AddrPortFrom(m.SrcIP, m.SrcPort), netip.AddrPortFrom(m.DstIP, m.DstPort))
	route := appRoute(6, m.SrcIP, m.SrcPort, m.DstIP, m.DstPort)
	if route == appRouteUnknown {
		logger.Error("Cannot identify app owner for explicit app routing; refusing fallback: ", m.SourceAddress(), " -> ", m.DestinationAddress())
		aud.decide(auditRouteFailureDecision(auditHostOf(m.DstIP), route))
		return nil, fmt.Errorf("cannot identify app owner for explicit app routing; refusing fallback")
	}

	plan, err := lumine.PlanRequest(lumine.RequestContext{
		Source:   lumine.RequestSourceMobile,
		Host:     originHost,
		Port:     int(m.DstPort),
		AppRoute: coreAppRoute(route),
	}, logger)
	if err != nil {
		logger.Error("Build dial plan:", err)
		aud.decide(auditRouteFailureDecision(auditHostOf(m.DstIP), route))
		aud.planFailed(err)
		return nil, err
	}
	if plan.Blocked {
		lumine.AddBlockedConn()
		logger.Info("Connection blocked:", originHost)
		aud.decide(auditDecisionOf(plan, auditHostOf(m.DstIP), route != appRouteDefault, false, ""))
		return nil, fmt.Errorf("blocked by policy: %s", originHost)
	}
	// Learned egress escalation (see exit_learn.go) fills the exit
	// choice only where no user rule matched: a matched rule is the
	// user's explicit decision for this flow, so learning stays out
	// of it entirely (no read, touch, escalation, or win/fail records).
	// Dialing only reads the saved decision. The response transaction
	// below performs the learnTouch counters, never before a dial succeeds.
	domainKey, ipKey := learnKeysOf(plan)
	explicitAppRoute := route != appRouteDefault
	learningEligible := learningEligibleForPlan(plan, explicitAppRoute)
	level, probeDue := levelDirect, false
	// Per-app NAT64 egress is an explicit user choice: force synthesis
	// regardless of rules/learning, and never record it as learning
	// evidence for other apps. Direct and WARP likewise suppress learning.
	forcedNAT64 := route == appRouteNAT64
	if forcedNAT64 {
		level = levelNAT64
		logger.Info("App route: NAT64 forced for ", domainKey)
	} else if learningEligible {
		level, probeDue = learnDecision(domainKey, ipKey)
	}
	// Learned fragmentation shift applies only on top of the default
	// tls-rf behavior, never over an explicit rule's mode or app route.
	// GFW fallback is not an explicit rule, so learning may still apply.
	learnedMode := false
	if learningEligible && plan.Policy.Mode == lumine.ModeTLSRF && modeShifted(domainKey) {
		plan.Policy.Mode = lumine.ModeTTLD
		learnedMode = true
		logger.Info("Learned fragmentation: ttl-d for ", domainKey)
	}
	aud.decide(auditDecisionOf(plan, auditHostOf(m.DstIP), explicitAppRoute,
		learningEligible && (level > levelDirect || learnedMode),
		auditExpectedEgress(plan, level, forcedNAT64)))
	recordDialFailure := func(err error) {
		if !learningEligible || !isDialBlockError(err) || isNetworkTransitionError(err) {
			return
		}
		recordStrongFail(domainKey, ipKey)
	}
	target := plan.TargetAddress()
	targetPort := plan.TargetPort
	if targetPort <= 0 {
		targetPort = int(m.DstPort)
	}
	dialer := &net.Dialer{Timeout: lumine.DefaultDialTimeout(plan.Policy)}
	// Every NAT64 candidate dials through the MSS-clamped dialer shared
	// with the node probe (see nat64_dial.go).
	nat64Dialer := newNAT64Dialer(lumine.DefaultDialTimeout(plan.Policy))

	// realHost is the underlying real IP behind a fake or
	// NAT64-synthesized plan target.
	realHost := func() string {
		host := originHost
		if lumine.IsFakeIP(originHost) {
			if pure, ok := lumine.PureResolveForWarp(originHost); ok {
				host = pure
			} else {
				logger.Error("WARP route: fake-ip destination has no pure resolution: ", originHost)
			}
		}
		return host
	}
	warpTargetOf := func() string {
		// An explicit app WARP plan has already performed pure DNS
		// resolution and ignores host/map_to. Use that exact target.
		if plan.AppRoute == lumine.AppRouteWarp {
			return net.JoinHostPort(plan.TargetHost, fmt.Sprintf("%d", targetPort))
		}
		// Every other WARP-egress dial (explicit warp mode, learned
		// level, fallback) connects to the pure-resolved origin:
		// rules decide whether to use WARP, never the relay target.
		return net.JoinHostPort(realHost(), fmt.Sprintf("%d", int(m.DstPort)))
	}

	finish := func(conn net.Conn, usedLevel exitLevel, viaWarp bool, dialTarget string) (net.Conn, error) {
		lumine.IncTCPConn()
		logDialPlan(logger, "TCP", plan, dialTarget)
		aud.connected(auditEgressOfLevel(usedLevel, viaWarp), dialTarget)
		var winSeen atomic.Bool
		sc := lumine.NewSessionConnFull(conn, logger, dialTarget, func(terr error) {
			if !winSeen.Load() && isTransferFailureError(terr) {
				aud.resetBeforeResponse(terr)
			}
			if !learningEligible || !isTransferFailureError(terr) {
				return
			}
			if winSeen.Load() {
				recordWeakFail(domainKey)
				logger.Info("Learned: mid-transfer reset for ", domainKey, ", escalating")
			} else {
				// No response has arrived: this is mode-failure evidence,
				// never a successful learnTouch/Uses event.
				recordModeFail(domainKey)
				logger.Info("Learned: pre-response reset for ", domainKey)
			}
		}, func() {
			winSeen.Store(true)
			aud.answered()
			if !learningEligible {
				return
			}
			// NewSessionConnFull invokes this only for n>0 response
			// bytes, after dial and any proxy handshake have succeeded.
			recordResponse(domainKey, ipKey, usedLevel)
		})
		// Translated legs get reset on an unfragmented, SNI-bearing
		// ClientHello (probe: handshake reset with SNI, success
		// without), so every leg that egressed through a NAT64 node is
		// record fragmented, explicit per-app NAT64 routes included.
		wrapPlan, passthrough := legWrapPlan(plan, usedLevel, viaWarp, explicitAppRoute)
		if passthrough {
			// WrapTCPConn still performs the explicit SNI block check,
			// but ModeDirect/ModeWarp writes the record unchanged. This
			// keeps Block ahead of an app/WARP exit without applying
			// lower-priority routing or desync transforms.
			return lumine.WrapTCPConn(sc, plan, logger), nil
		}
		switch wrapPlan.Policy.Mode {
		case lumine.ModeTTLD:
			if !learnedMode {
				logger.Info("Downgrading ttl-d to raw in direct bridge for stability")
				return sc, nil
			}
			return lumine.WrapTCPConn(sc, wrapPlan, logger), nil
		default:
			return lumine.WrapTCPConn(sc, wrapPlan, logger), nil
		}
	}

	dialPlanTargets := func(ctx context.Context) (net.Conn, string, error) {
		targets := plan.TargetCandidates
		if len(targets) == 0 {
			targets = []string{target}
		}
		conn, addr, err := dialCandidates(ctx, logger, targets, plan.NAT64Prefixes,
			dialer, nat64Dialer, lumine.ReportNAT64DialResult)
		if err != nil {
			return nil, target, err
		}
		return conn, addr, nil
	}

	dialSynth := func(ctx context.Context) (net.Conn, string, error) {
		targets := plan.TargetCandidates
		prefixes := plan.NAT64Prefixes
		if len(targets) == 0 {
			host := plan.TargetHost
			if net.ParseIP(host) == nil {
				return nil, "", fmt.Errorf("learned NAT64: target host %q is not an IP", host)
			}
			mapped, mappedPrefixes := lumine.NAT64SynthesizeFor(host)
			for _, candidate := range mapped {
				targets = append(targets, net.JoinHostPort(candidate, fmt.Sprintf("%d", targetPort)))
			}
			prefixes = mappedPrefixes
		}
		if len(targets) == 0 {
			return nil, "", fmt.Errorf("NAT64: no candidates for %s", plan.TargetHost)
		}
		// An empty pool deliberately falls back to the resolved IPv4
		// target (an ordinary, unclamped dial) rather than dropping the
		// flow; candidates beyond the node list use the plain dialer.
		return dialCandidates(ctx, logger, targets, prefixes,
			dialer, nat64Dialer, lumine.ReportNAT64DialResult)
	}

	dialWarp := func(ctx context.Context) (net.Conn, string, error) {
		wt := warpTargetOf()
		c, err := dialWarpTCP(ctx, wt)
		return c, wt, err
	}

	// stageCtx gives an escalation retry its own dial budget. The
	// caller's ctx typically carries one deadline for the whole
	// flow, which the first dial consumes entirely — retries then
	// fail instantly on the expired ctx without ever dialing
	// (observed: synth+warp retries failing in the same ms).
	stageCtx := func() (context.Context, context.CancelFunc) {
		return context.WithTimeout(
			context.WithoutCancel(ctx),
			lumine.DefaultDialTimeout(plan.Policy),
		)
	}

	// Explicit warp mode wins over learning.
	if plan.Policy.Mode == lumine.ModeWarp {
		wt := warpTargetOf()
		logger.Info("Policy route: WARP ->", wt)
		wconn, werr := dialWarpTCP(ctx, wt)
		if werr != nil {
			logger.Error("Connection failed:", werr)
			return nil, werr
		}
		return finish(wconn, levelWarp, true, wt)
	}

	// Hedged downgrade probe: a stale escalated entry races the
	// light path against the remembered egress; first success wins
	// and the loser is canceled invisibly.
	if level > levelDirect && probeDue {
		var heavy dialFunc
		heavyLevel := level
		if level == levelWarp {
			heavy = dialWarp
		} else {
			heavy = dialSynth
		}
		conn, addr, via, rerr := raceTwoDials(ctx, dialPlanTargets, heavy)
		if rerr != nil {
			recordDialFailure(rerr)
			logger.Error("Connection failed:", rerr, " (hedged probe exhausted)")
			return nil, rerr
		}
		used := heavyLevel
		viaWarp := level == levelWarp
		if via == "light" {
			used = levelDirect
			viaWarp = false
			if len(plan.NAT64Prefixes) > 0 {
				used = levelNAT64
			}
		}
		logger.Info("Hedged probe for ", domainKey, " won via ", via)
		return finish(conn, used, viaWarp, addr)
	}

	switch level {
	case levelWarp:
		wt := warpTargetOf()
		logger.Info("Affinity route: WARP (learned) ->", wt)
		wconn, werr := dialWarpTCP(ctx, wt)
		if werr == nil {
			return finish(wconn, levelWarp, true, wt)
		}
		// Learned affinity is a preference, not a commitment: a
		// down/paused WARP route must not stall this flow until
		// the dial timeout while the plan's own targets would
		// work. Fall through to them (a win there also records
		// the downgrade immediately).
		logger.Error("Learned WARP failed:", werr, " (falling back to plan targets for ", domainKey, ")")
		fctx, fcancel := stageCtx()
		conn, addr, derr := dialPlanTargets(fctx)
		fcancel()
		if derr != nil {
			logger.Error("Connection failed:", derr)
			return nil, werr
		}
		used := levelDirect
		if len(plan.NAT64Prefixes) > 0 {
			used = levelNAT64
		}
		return finish(conn, used, false, addr)
	case levelNAT64:
		conn, addr, serr := dialSynth(ctx)
		if serr == nil {
			return finish(conn, levelNAT64, false, addr)
		}
		if forcedNAT64 {
			// Explicit per-app choice: fall back to the plan's own
			// targets instead of escalating, and record nothing.
			logger.Error("App NAT64 failed:", serr, " (falling back to plan targets)")
			fctx, fcancel := stageCtx()
			conn, addr, derr := dialPlanTargets(fctx)
			fcancel()
			if derr == nil {
				// The plan's own targets are the NAT64 candidates of
				// this route: the leg is still a translated one and
				// keeps its ClientHello fragmentation.
				used := levelDirect
				if len(plan.NAT64Prefixes) > 0 {
					used = levelNAT64
				}
				return finish(conn, used, false, addr)
			}
			return nil, serr
		}
		recordDialFailure(serr)
		if !lumine.WarpEnabled() {
			logger.Error("Learned NAT64 failed:", serr, " (WARP is off for ", domainKey, ")")
			return nil, serr
		}
		logger.Error("Learned NAT64 failed:", serr, " (escalating to WARP for ", domainKey, ")")
		wt := warpTargetOf()
		fctx, fcancel := stageCtx()
		wconn, werr := dialWarpTCP(fctx, wt)
		fcancel()
		if werr == nil {
			return finish(wconn, levelWarp, true, wt)
		}
		logger.Error("WARP fallback failed:", werr)
		return nil, serr
	default:
		conn, addr, derr := dialPlanTargets(ctx)
		if derr == nil {
			used := levelDirect
			if len(plan.NAT64Prefixes) > 0 {
				used = levelNAT64
			}
			return finish(conn, used, false, addr)
		}
		if learningEligible && isDialBlockError(derr) && !isNetworkTransitionError(derr) {
			recordDialFailure(derr)
			logger.Error("Connection failed:", derr, " (dial-blocked for ", domainKey, "; escalating)")
			sctx, scancel := stageCtx()
			conn2, addr2, err2 := dialSynth(sctx)
			scancel()
			if err2 == nil {
				return finish(conn2, levelNAT64, false, addr2)
			}
			if lumine.WarpEnabled() {
				wt := warpTargetOf()
				fctx, fcancel := stageCtx()
				wconn, werr := dialWarpTCP(fctx, wt)
				fcancel()
				if werr == nil {
					return finish(wconn, levelWarp, true, wt)
				}
				logger.Error("WARP fallback failed:", werr)
			}
		}
		logger.Error("Connection failed:", derr)
		return nil, derr
	}
}

func (p *LumineProxy) DialUDP(m *metadata.Metadata) (retPC net.PacketConn, retErr error) {
	// Connection-audit entry of this flow; see DialContext.
	var aud *connAuditEntry
	defer func() { aud.end(retErr) }()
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
	route := appRouteDefault
	isDNS := lumine.IsVPNDNSAddress(m.DstIP.String(), int(m.DstPort))
	if !isDNS {
		// Hijacked DNS queries are plumbing, not connections worth auditing.
		aud = auditStart("udp", netip.AddrPortFrom(m.SrcIP, m.SrcPort), netip.AddrPortFrom(m.DstIP, m.DstPort))
		route = appRoute(17, m.SrcIP, m.SrcPort, m.DstIP, m.DstPort)
	}
	if route == appRouteUnknown {
		logger.Error("Cannot identify app owner for explicit UDP routing; refusing fallback: ", m.SourceAddress(), " -> ", m.DestinationAddress())
		aud.decide(auditRouteFailureDecision(auditHostOf(m.DstIP), route))
		return nil, fmt.Errorf("cannot identify app owner for explicit UDP routing; refusing fallback")
	}
	appRouteChoice := route
	if appRouteChoice != appRouteDefault && !isDNS {
		// Explicit app egress never bypasses an explicit Block rule.
		// Planning also resolves fake IPs to their original domain so
		// domain blocks are visible before WARP passthrough begins.
		plan, planErr := lumine.PlanRequest(lumine.RequestContext{
			Source:   lumine.RequestSourceMobile,
			Host:     m.DstIP.String(),
			Port:     int(m.DstPort),
			AppRoute: coreAppRoute(appRouteChoice),
		}, logger)
		if planErr != nil {
			aud.decide(auditRouteFailureDecision(auditHostOf(m.DstIP), appRouteChoice))
			aud.planFailed(planErr)
			return nil, planErr
		}
		if plan.Blocked {
			lumine.AddBlockedConn()
			aud.decide(auditDecisionOf(plan, auditHostOf(m.DstIP), true, false, ""))
			return nil, fmt.Errorf("blocked by policy: %s", m.DstIP.String())
		}
		// Explicit app egress never plans again on the packet path for a
		// WARP passthrough, so the decision is complete right here.
		aud.decide(auditDecisionOf(plan, auditHostOf(m.DstIP), true, false, auditEgressOfRoute(appRouteChoice)))
		aud.connected(auditEgressOfRoute(appRouteChoice), "")
	}

	switch route {
	case appRouteWarp:
		logger.Info("App route: WARP UDP ->", m.DestinationAddress())
		packetConn, err = newWarpPacketConn()
	case appRouteNAT64, appRouteDirect:
		// Both choices stay on a direct packet socket at this stage;
		// planOf applies the selected NAT64/direct target per packet.
		packetConn, err = lumine.NewDirectPacketConn(30 * time.Second)
	default:
		if !isDNS && lumine.WarpPolicyActive() {
			// A policy may select the WARP egress for this
			// destination (fake-IP domain recovery included);
			// plan once now so the flow can take the WARP
			// passthrough. Blocked plans stay on the direct
			// conn so WriteTo enforces the block per packet.
			if plan, perr := lumine.PlanRequest(lumine.RequestContext{
				Source: lumine.RequestSourceMobile,
				Host:   m.DstIP.String(),
				Port:   int(m.DstPort),
			}, logger); perr == nil && !plan.Blocked && (plan.Policy.Mode == lumine.ModeWarp || (!plan.RuleMatched && learnedLevelForPlan(plan) >= levelWarp)) {
				logger.Info("Policy route: WARP UDP ->", m.DestinationAddress())
				route = appRouteWarp
				aud.decide(auditDecisionOf(plan, auditHostOf(m.DstIP), false,
					!plan.RuleMatched && plan.Policy.Mode != lumine.ModeWarp, auditEgressWarp))
				aud.connected(auditEgressWarp, "")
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
		appRoute:   appRouteChoice,
		forceNAT64: appRouteChoice == appRouteNAT64,
		aud:        aud,
	}
	lpc.warpBypass.Store(route == appRouteWarp)
	// Only an explicit per-app WARP choice bypasses the default UDP/443
	// drop. Policy/learned WARP flows must still honor their rule's
	// block_udp_443 value (including the global default).
	lpc.warpUDP443Bypass.Store(appRouteChoice == appRouteWarp)
	return lpc, nil
}

type luminePacketConn struct {
	net.PacketConn
	logger log.Logger

	// appRoute is the explicit per-app choice captured when this UDP
	// flow was opened. It is distinct from a policy-driven WARP switch.
	appRoute int32

	// forceNAT64 is the per-app NAT64 egress choice (route 2):
	// planOf synthesizes NAT64 candidates for every destination.
	forceNAT64 bool

	// aud is this flow's connection-audit entry (nil-safe). planOf fills in
	// the routing decision the first time a destination is planned.
	aud *connAuditEntry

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
	// warpUDP443Bypass is true only for an explicit per-app WARP route.
	// Policy/learned WARP routes use warpUDP443Policy before passthrough.
	warpUDP443Bypass atomic.Bool
	warpDst          *net.UDPAddr
	warpDstTried     bool
}

// cachedUDPPlan memoizes one flow's dial plan (resolved destination
// plus the full plan, whose Policy carries sniff_override for the
// QUIC path).
type cachedUDPPlan struct {
	dst  *net.UDPAddr
	plan lumine.DialPlan
	// audited is set once the plan's decision reached the audit entry.
	audited bool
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
		if !pc.warpUDP443Bypass.Load() && udpAddr.Port == 443 {
			if blocked, scope := pc.warpUDP443Policy(udpAddr); blocked {
				if pc.logger != nil {
					pc.logger.Info("Drop UDP 443 (", scope, "): ", udpAddr)
				}
				pc.aud.drop()
				return len(b), nil
			}
		}
		return pc.writeWarpPassthrough(b, udpAddr)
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
	pc.warpUDP443Bypass.Store(pc.appRoute == appRouteWarp)
	return nil
}

// warpUDP443Policy resolves the UDP/443 decision for a WARP passthrough
// flow without changing its destination. The sniffed domain, when present,
// is the policy key; otherwise the original fake/real IP is used.
func (pc *luminePacketConn) warpUDP443Policy(udpAddr *net.UDPAddr) (bool, string) {
	host := udpAddr.IP.String()
	cacheKey := "i:" + host
	pc.sniffMu.Lock()
	domain := pc.sniffDomain
	pc.sniffMu.Unlock()
	if domain != "" {
		host = domain
		cacheKey = "d:" + domain
	}
	_, plan, err := pc.planOf(cacheKey, host, udpAddr.Port)
	if err != nil {
		return lumine.ShouldBlockUDP443(), "global"
	}
	if plan.Blocked {
		return true, "rule"
	}
	return pc.udp443Blocked(plan, udpAddr.Port)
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
		// The IP plan only supplies sniff_override here; the flow is audited
		// by the plan that actually carries its packets.
		if _, basePlan, perr := pc.planOfAudit("i:"+dstIP, dstIP, port, false); perr == nil {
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
// udp443Blocked reports whether this packet must be swallowed by
// the UDP/443 policy: the matched rule's explicit override wins,
// otherwise the global switch applies. The returned scope labels
// the decision source for logging.
func (pc *luminePacketConn) udp443Blocked(plan lumine.DialPlan, port int) (bool, string) {
	if port != 443 {
		return false, ""
	}
	scope := "global"
	if plan.Policy.BlockUDP443 != lumine.BoolUnset {
		scope = "policy"
	}
	return plan.Policy.BlockUDP443Effective(lumine.ShouldBlockUDP443()), scope
}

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
			if blocked, scope := pc.udp443Blocked(plan, port); blocked {
				pc.logger.Info("Drop UDP 443 (", scope, "): ", domain)
				pc.aud.drop()
				return len(payload), nil
			}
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
	if blocked, scope := pc.udp443Blocked(plan, port); blocked {
		pc.logger.Info("Drop UDP 443 (", scope, "): ", dstIP)
		pc.aud.drop()
		return len(payload), nil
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
	return pc.planOfAudit(cacheKey, host, port, true)
}

// planOfAudit is planOf with control over whether the plan feeds the
// connection audit (false for lookups that only read a policy value).
func (pc *luminePacketConn) planOfAudit(cacheKey, host string, port int, audit bool) (*net.UDPAddr, lumine.DialPlan, error) {
	pc.planMu.Lock()
	if pc.planCache == nil {
		pc.planCache = make(map[string]cachedUDPPlan)
	}
	cached, hit := pc.planCache[cacheKey]
	pc.planMu.Unlock()
	if hit {
		if audit && !cached.audited {
			pc.auditPlanned(host, cached.dst, cached.plan)
			pc.planMu.Lock()
			if c, ok := pc.planCache[cacheKey]; ok {
				c.audited = true
				pc.planCache[cacheKey] = c
			}
			pc.planMu.Unlock()
		}
		return cached.dst, cached.plan, nil
	}

	plan, err := lumine.PlanRequest(lumine.RequestContext{
		Source:   lumine.RequestSourceMobile,
		Host:     host,
		Port:     port,
		AppRoute: coreAppRoute(pc.appRoute),
	}, pc.logger)
	if err != nil {
		if audit {
			pc.aud.decide(auditRouteFailureDecision(host, pc.appRoute))
			pc.aud.planFailed(err)
		}
		return nil, plan, err
	}
	if plan.Blocked {
		if audit {
			pc.auditPlanned(host, nil, plan)
		}
		return nil, plan, nil
	}
	targetAddr := plan.TargetAddress()
	if plan.Policy.Mode == lumine.ModeWarp {
		real := plan.OriginHost
		if lumine.IsFakeIP(real) {
			if pure, ok := lumine.PureResolveForWarp(real); ok {
				real = pure
			}
		}
		targetAddr = net.JoinHostPort(real, F.Int(port))
	} else if len(plan.TargetCandidates) > 0 {
		targetAddr = plan.TargetCandidates[0]
	} else if pc.forceNAT64 || (pc.appRoute == appRouteDefault && !plan.RuleMatched && learnedLevelForPlan(plan) == levelNAT64) {
		if mapped, _ := lumine.NAT64SynthesizeFor(plan.TargetHost); len(mapped) > 0 {
			targetAddr = net.JoinHostPort(mapped[0], F.Int(port))
		}
	}
	dst, err := net.ResolveUDPAddr("udp", targetAddr)
	if err != nil {
		if audit {
			explicit := pc.appRoute != appRouteDefault
			learned := !explicit && learnedLevelForPlan(plan) > levelDirect
			pc.aud.decide(auditDecisionOf(plan, host, explicit, learned, auditEgressUnknown))
			pc.aud.planFailed(err)
		}
		return nil, plan, err
	}
	logDialPlan(pc.logger, "UDP", plan, dst.String())

	if audit {
		pc.auditPlanned(host, dst, plan)
	}
	pc.planMu.Lock()
	if len(pc.planCache) >= 64 {
		pc.planCache = make(map[string]cachedUDPPlan)
	}
	pc.planCache[cacheKey] = cachedUDPPlan{dst: dst, plan: plan, audited: audit}
	pc.planMu.Unlock()

	return dst, plan, nil
}

// auditPlanned hands a freshly built (or first-used) destination plan to
// the flow's audit entry: who decided, which exit, and that the flow is live.
func (pc *luminePacketConn) auditPlanned(host string, dst *net.UDPAddr, plan lumine.DialPlan) {
	if pc.aud == nil {
		return
	}
	explicit := pc.appRoute != appRouteDefault
	learned := false
	if !plan.Blocked && !explicit {
		learned = learnedLevelForPlan(plan) > levelDirect
	}
	egress := ""
	if !plan.Blocked {
		egress = pc.udpEgress(plan)
	}
	pc.aud.decide(auditDecisionOf(plan, host, explicit, learned, egress))
	if !plan.Blocked {
		target := ""
		if dst != nil {
			target = dst.String()
		}
		pc.aud.connected(egress, target)
	}
}

// udpEgress is the exit a planned UDP destination uses (mirrors planOf's
// target choice).
func (pc *luminePacketConn) udpEgress(plan lumine.DialPlan) string {
	switch {
	case pc.warpBypass.Load() || plan.Policy.Mode == lumine.ModeWarp:
		return auditEgressWarp
	case pc.forceNAT64 || len(plan.NAT64Prefixes) > 0 ||
		(pc.appRoute == appRouteDefault && !plan.RuleMatched && learnedLevelForPlan(plan) == levelNAT64):
		return auditEgressNAT64
	default:
		return auditEgressDirect
	}
}

func auditEgressOfRoute(route int32) string {
	switch route {
	case appRouteWarp:
		return auditEgressWarp
	case appRouteNAT64:
		return auditEgressNAT64
	default:
		return auditEgressDirect
	}
}

// auditRouteFailureDecision describes a flow for which no complete DialPlan
// was produced. An explicit app route still identifies the decision source
// and requested exit; an unknown owner or default-route planning failure has
// no truthful exit to report.
func auditRouteFailureDecision(host string, route int32) auditDecision {
	d := auditDecision{
		Host:   host,
		Src:    auditSrcDefault,
		Mode:   "unresolved",
		Egress: auditEgressUnknown,
		Leak:   true,
	}
	if route == appRouteUnknown {
		d.Src = auditSrcApp
		d.Leak = false
		return d
	}
	if route != appRouteDefault {
		d.Src = auditSrcApp
		d.Egress = auditEgressOfRoute(route)
		d.Leak = false
	}
	return d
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
