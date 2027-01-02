package core

import (
	"net"
	"strings"

	E "github.com/lzpls/enimul/internal/errors"
	F "github.com/lzpls/enimul/internal/fmt"
	"github.com/lzpls/enimul/internal/log"
)

type RequestSource string

const (
	RequestSourceUnknown RequestSource = ""
	RequestSourceMobile  RequestSource = "mobile_tun"
	RequestSourceSOCKS5  RequestSource = "socks5"
	RequestSourceHTTP    RequestSource = "http"
)

// AppRoute is an explicit per-application egress selection. It is
// deliberately separate from Policy.Mode: explicit Block rules are
// evaluated first, then this choice overrides rules, learning, and the
// default egress for the flow.
type AppRoute uint8

const (
	AppRouteDefault AppRoute = iota
	AppRouteWarp
	AppRouteNAT64
	AppRouteDirect
)

type DomainTargetMode uint8

const (
	ResolveDomainTarget DomainTargetMode = iota
	PreserveDomainTarget
)

type RequestContext struct {
	Source           RequestSource
	Host             string
	Port             int
	DomainTargetMode DomainTargetMode
	AppRoute         AppRoute
}

// RouteFallback names the engine fallback (never a user rule) that shaped a
// plan. It exists for diagnostics: the connection audit tells "the built-in
// GFW list decided" and "a plain domain went out unchanged" apart from "nothing
// knew this flow".
type RouteFallback uint8

const (
	FallbackNone  RouteFallback = iota
	FallbackGFW                 // built-in GFW list: tls-rf
	FallbackPlain               // domain not on the list: raw direct
)

type DialPlan struct {
	Source          RequestSource
	OriginHost      string
	OriginPort      int
	RecoveredDomain string
	AppRoute        AppRoute
	MatchedDomain   bool
	MatchedIP       bool
	// RuleMatched reports that a user rule (domain_policies or
	// ip_policies) matched this flow. It differs from
	// MatchedDomain, which the GFW-list fallback also sets: the
	// fallback is engine synthesis, not a user decision, so
	// learning still applies below it.
	RuleMatched bool
	// Fallback is the engine fallback applied when no user rule matched.
	Fallback   RouteFallback
	TargetHost string
	TargetPort int
	// TargetCandidates lists full host:port dial targets in failover order
	// (NAT64 pool); empty for non-NAT64 plans. NAT64Prefixes is the parallel
	// list of pool prefixes for TargetCandidates, for failure reporting.
	TargetCandidates []string
	NAT64Prefixes    []string
	Policy           Policy
	Blocked          bool
}

func (p DialPlan) TargetAddress() string {
	if p.TargetPort <= 0 {
		return p.TargetHost
	}
	return net.JoinHostPort(p.TargetHost, F.Int(p.TargetPort))
}

func (p DialPlan) OriginAddress() string {
	if p.OriginPort <= 0 {
		return p.OriginHost
	}
	return net.JoinHostPort(p.OriginHost, F.Int(p.OriginPort))
}

// IsFakeIP reports whether ip belongs to a fake-IP range.
func IsFakeIP(ip string) bool { return isFakeIPAddress(ip) }

// FakeIPDomain returns the domain a fake IP was allocated for.
func FakeIPDomain(ip string) (string, bool) { return defaultResolver.LookupDomain(ip) }

func pureDNSMode() DNSMode {
	mode := defaultPolicy.DNSMode
	if mode == DNSModeUnset {
		return DNSModeDefault
	}
	return mode
}

// pureResolveDomain resolves only the original name through the configured
// DNS upstreams. It deliberately does not consult hosts, host pins, map_to,
// IP redirects, NAT64, or a domain policy's routing mode.
func pureResolveDomain(domain string, mode DNSMode) (string, error) {
	if domain == "" {
		return "", E.New("pure DNS domain is empty")
	}
	ip, _, err := dnsResolve(domain, mode, defaultPolicy.DNSCacheTTL)
	if err == nil && ip != "" {
		return ip, nil
	}
	fallback := DNSModePreferIPv6
	if mode == DNSModePreferIPv6 || mode == DNSModeIPv6Only {
		fallback = DNSModePreferIPv4
	}
	if mode == DNSModeIPv4Only {
		if err != nil {
			return "", err
		}
		return "", E.New("pure DNS returned an empty IPv4 address")
	}
	fallbackIP, _, fallbackErr := dnsResolve(domain, fallback, defaultPolicy.DNSCacheTTL)
	if fallbackErr == nil && fallbackIP != "" {
		return fallbackIP, nil
	}
	if err != nil {
		return "", err
	}
	if fallbackErr != nil {
		return "", fallbackErr
	}
	return "", E.New("pure DNS returned an empty address")
}

// PureResolveForWarp resolves the domain behind a fake IP to a real IP
// without applying any routing-rule destination transforms.
func PureResolveForWarp(fakeIP string) (string, bool) {
	domain, ok := defaultResolver.LookupDomain(fakeIP)
	if !ok || domain == "" {
		return "", false
	}
	ip, err := pureResolveDomain(domain, pureDNSMode())
	return ip, err == nil && ip != ""
}

// planAppRoute builds a clean plan for an explicit per-app egress. Block
// rules are checked before the app choice; host/map_to/NAT64 transforms and
// learning are not allowed to rewrite the selected original destination.
func planAppRoute(
	req RequestContext,
	recoveredDomain, planningHost string,
	isIP, matchedDomain, matchedIP bool,
	logger log.Logger,
) (DialPlan, error) {
	base := DialPlan{
		Source:          req.Source,
		OriginHost:      req.Host,
		OriginPort:      req.Port,
		RecoveredDomain: recoveredDomain,
		AppRoute:        req.AppRoute,
		MatchedDomain:   matchedDomain,
		MatchedIP:       matchedIP,
		RuleMatched:     matchedDomain || matchedIP,
		TargetPort:      req.Port,
	}
	blocked := func() (DialPlan, error) {
		base.Blocked = true
		return base, nil
	}

	// A domain or IP block is an explicit user decision and has priority
	// over every app-level egress, including WARP and direct.
	if matchedDomain {
		if policy, found := findDomainPolicy(planningHost); found && policy.Mode == ModeBlock {
			return blocked()
		}
	}
	if matchedIP {
		if policy, found := getIPPolicy(planningHost); found && policy.Mode == ModeBlock {
			return blocked()
		}
	}
	// Recovery through the reverse DNS cache can turn an IP request into a
	// domain request. Still check the literal IP's own block rule as well.
	if net.ParseIP(req.Host) != nil {
		if policy, found := getIPPolicy(req.Host); found && policy.Mode == ModeBlock {
			return blocked()
		}
	}

	domain := recoveredDomain
	if domain == "" && !isIP {
		domain = planningHost
	}
	targetHost := req.Host
	originalIP := net.ParseIP(req.Host)
	if domain != "" && (originalIP == nil || isFakeIPAddress(req.Host) || req.AppRoute == AppRouteWarp) {
		mode := pureDNSMode()
		if req.AppRoute == AppRouteNAT64 {
			mode = DNSModeIPv4Only
		}
		resolved, err := pureResolveDomain(domain, mode)
		if err != nil {
			return DialPlan{}, err
		}
		targetHost = resolved
	}
	if targetHost == "" {
		return DialPlan{}, E.New("app route has no target")
	}
	if isFakeIPAddress(req.Host) && targetHost == req.Host {
		return DialPlan{}, E.New("fake IP has no recoverable original domain")
	}

	policy := Policy{
		Host:        unsetString,
		MapTo:       unsetString,
		Port:        unsetInt,
		DNSMode:     DNSModeDefault,
		NAT64:       BoolFalse,
		BlockUDP443: BoolUnset,
	}
	switch req.AppRoute {
	case AppRouteDirect:
		policy.Mode = ModeDirect
	case AppRouteWarp:
		policy.Mode = ModeWarp
	case AppRouteNAT64:
		policy.Mode = ModeDirect
		policy.NAT64 = BoolTrue
	default:
		return DialPlan{}, E.New("invalid app route")
	}
	base.Policy = policy
	base.TargetHost = targetHost

	if ip := net.ParseIP(targetHost); ip != nil {
		if policy, found := getIPPolicy(targetHost); found {
			base.MatchedIP = true
			base.RuleMatched = true
			if policy.Mode == ModeBlock {
				return blocked()
			}
		}
	}

	if req.AppRoute == AppRouteNAT64 {
		mapped, prefixes, err := planNat64Candidates(logger, targetHost, &policy)
		if err != nil {
			return DialPlan{}, err
		}
		if len(mapped) == 0 {
			return DialPlan{}, E.New("NAT64 app route has no candidates")
		}
		base.TargetCandidates = make([]string, 0, len(mapped))
		base.NAT64Prefixes = prefixes
		for _, candidate := range mapped {
			if ipPolicy, found := getIPPolicy(candidate); found && ipPolicy.Mode == ModeBlock {
				return blocked()
			}
			base.TargetCandidates = append(base.TargetCandidates, net.JoinHostPort(candidate, F.Int(req.Port)))
		}
	}
	return base, nil
}

// PlanRequest resolves a routing decision for a single outbound request,
// unifying what the HTTP, SOCKS5, and mobile-tun code paths all need:
// fake-IP domain recovery, explicit domain_policies/ip_policies matching
// (genPolicy already applies these), and a built-in GFW-list fallback for
// domains with no explicit rule (genPolicy has no such fallback concept).
func PlanRequest(req RequestContext, logger log.Logger) (DialPlan, error) {
	if req.Host == "" {
		return DialPlan{}, E.New("request host is empty")
	}

	recoveredDomain := ""
	planningHost := req.Host
	isIP := net.ParseIP(req.Host) != nil
	if isIP {
		recoveredDomain, _ = defaultResolver.LookupDomain(req.Host)
		if recoveredDomain != "" {
			if logger != nil {
				logger.Info("Plan fake-ip recover: ", req.Host, " -> ", recoveredDomain)
			}
			planningHost = recoveredDomain
			isIP = false
		} else if logger != nil && isFakeIPAddress(req.Host) {
			// A fake-IP we cannot map back to a domain silently changes
			// this flow's egress (domain policy -> default). Surface it
			// loudly; this used to be the root cause of "sometimes the
			// domain rule applies, sometimes it does not" reports.
			logger.Error("Plan fake-ip miss (domain policy not applied): ", req.Host)
		}
	}

	// genPolicy doesn't expose whether a domain_policies/ip_policies rule
	// matched, only the final merged Policy - derive it ourselves so
	// DialPlan.MatchedDomain/MatchedIP can drive caller-side log verbosity,
	// and so we know whether the GFW-list fallback below should apply.
	matchedDomain, matchedIP := false, false
	if isIP {
		_, matchedIP = getIPPolicy(planningHost)
	} else {
		_, matchedDomain = findDomainPolicy(planningHost)
	}
	// A fake/recovered IP can still carry an explicit IP rule. Preserve
	// that match (and enforce Block) even after planning switches to the
	// recovered domain; otherwise RuleMatched and block priority depend on
	// which address form the app happened to use.
	if originalIP := net.ParseIP(req.Host); originalIP != nil {
		if policy, found := getIPPolicy(req.Host); found {
			matchedIP = true
			if policy.Mode == ModeBlock {
				return DialPlan{
					Source: req.Source, OriginHost: req.Host, OriginPort: req.Port,
					RecoveredDomain: recoveredDomain, AppRoute: req.AppRoute,
					MatchedDomain: matchedDomain, MatchedIP: true,
					RuleMatched: true, Blocked: true,
				}, nil
			}
		}
	}
	ruleMatched := matchedDomain || matchedIP

	if req.AppRoute != AppRouteDefault {
		return planAppRoute(req, recoveredDomain, planningHost, isIP, matchedDomain, matchedIP, logger)
	}

	returnWhenDomainNotFound := req.DomainTargetMode == PreserveDomainTarget
	dstHost, policy, failed, blocked, domainNotFound := genPolicy(logger, planningHost, isIP, returnWhenDomainNotFound)
	if failed {
		return DialPlan{}, E.New("failed to resolve dial plan")
	}
	if blocked {
		return DialPlan{
			Source:          req.Source,
			OriginHost:      req.Host,
			OriginPort:      req.Port,
			RecoveredDomain: recoveredDomain,
			MatchedDomain:   matchedDomain,
			MatchedIP:       matchedIP,
			RuleMatched:     ruleMatched,
			Blocked:         true,
		}, nil
	}
	if domainNotFound {
		// genPolicy returns a nil Policy and an empty dstHost here (it
		// stopped short of resolving, per PreserveDomainTarget); keep the
		// request's own host as the target and fall back to defaultPolicy.
		dstHost = planningHost
		policy = &defaultPolicy
	}

	fallback := FallbackNone
	if !isIP && !matchedDomain && defaultPolicy.Mode != ModeWarp {
		switch classifyDomainRoute(planningHost) {
		case domainRouteGFW:
			policy = mergePolicies(&gfwFallbackPolicy, &defaultPolicy)
			matchedDomain = true
			fallback = FallbackGFW
		case domainRoutePlain:
			policy = mergePolicies(&plainFallbackPolicy, &defaultPolicy)
			fallback = FallbackPlain
		}
	}

	if !matchedIP && dstHost != "" && net.ParseIP(dstHost) != nil {
		if _, found := getIPPolicy(dstHost); found {
			matchedIP = true
		}
	}
	ruleMatched = ruleMatched || matchedIP

	targetPort := req.Port
	if policy.Port > 0 {
		targetPort = policy.Port
	}

	var nat64Prefixes []string
	var targetCandidates []string
	if isNAT64Enabled(policy) && policy.Mode != ModeWarp && (recoveredDomain != "" || !isFakeIPAddress(dstHost)) {
		mapped, prefixes, err := planNat64Candidates(logger, dstHost, policy)
		if err != nil {
			if logger != nil {
				logger.Error("NAT64 plan:", err)
			}
			return DialPlan{}, err
		}
		dstHost = mapped[0]
		nat64Prefixes = prefixes
		for _, m := range mapped {
			targetCandidates = append(targetCandidates, net.JoinHostPort(m, F.Int(targetPort)))
		}
	} else if !isIP {
		// Pinned-host failover list ("ip1,ip2,..." in the rule's host
		// field): genPolicy already selected the first entry as the
		// plan target; expose the whole list as dial candidates in
		// order so a dead relay falls through to the next entry,
		// mirroring NAT64 pool failover. The first-entry equality
		// guard ensures the pin really came from this rule as-is
		// (not hosts-file fallback, resolve/pool forms, or an
		// ip_policies remap, which rewrite dstHost).
		pinHost := policy.Host
		if strings.HasPrefix(pinHost, noRedirectPrefix) {
			pinHost = pinHost[1:]
		}
		if entries := splitHostList(pinHost); len(entries) > 1 && entries[0] == dstHost {
			for _, entry := range entries {
				targetCandidates = append(targetCandidates, net.JoinHostPort(entry, F.Int(targetPort)))
			}
		}
	}

	plan := DialPlan{
		Source:           req.Source,
		OriginHost:       req.Host,
		OriginPort:       req.Port,
		RecoveredDomain:  recoveredDomain,
		AppRoute:         req.AppRoute,
		MatchedDomain:    matchedDomain,
		MatchedIP:        matchedIP,
		RuleMatched:      ruleMatched,
		Fallback:         fallback,
		TargetHost:       dstHost,
		TargetPort:       targetPort,
		TargetCandidates: targetCandidates,
		NAT64Prefixes:    nat64Prefixes,
		Policy:           *policy,
		Blocked:          false,
	}
	if logger != nil && recoveredDomain != "" {
		logger.Info(
			"Plan target: domain=", recoveredDomain,
			" target=", plan.TargetAddress(),
			" mode=", plan.Policy.Mode.String(),
			" matched_domain=", plan.MatchedDomain,
			" matched_ip=", plan.MatchedIP,
		)
	}
	return plan, nil
}

func PlanAddress(originHost string, logger log.Logger) (DialPlan, error) {
	return PlanRequest(RequestContext{Host: originHost}, logger)
}
