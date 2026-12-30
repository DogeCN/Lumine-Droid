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
}

type DialPlan struct {
	Source          RequestSource
	OriginHost      string
	OriginPort      int
	RecoveredDomain string
	MatchedDomain   bool
	MatchedIP       bool
	// RuleMatched reports that a user rule (domain_policies or
	// ip_policies) matched this flow. It differs from
	// MatchedDomain, which the GFW-list fallback also sets: the
	// fallback is engine synthesis, not a user decision, so
	// learning still applies below it.
	RuleMatched bool
	TargetHost  string
	TargetPort  int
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

// PureResolveForWarp resolves the domain behind a fake IP to a real
// IP with no routing-rule transforms: no host pinning, no NAT64
// synthesis, no blocking. It exists for app-level WARP egress,
// where routing rules must not constrain the destination. The
// domain policy's dns_mode preference is honored, with the other
// address family as fallback.
func PureResolveForWarp(fakeIP string) (string, bool) {
	domain, ok := defaultResolver.LookupDomain(fakeIP)
	if !ok || domain == "" {
		return "", false
	}
	policy := &defaultPolicy
	if domainPolicy, found := findDomainPolicy(domain); found {
		policy = mergePolicies(domainPolicy, &defaultPolicy)
	}
	mode := dnsModeForPolicy(policy)
	if ip, _, err := dnsResolve(domain, mode, policy.DNSCacheTTL); err == nil && ip != "" {
		return ip, true
	}
	fallback := DNSModePreferIPv6
	if mode == DNSModePreferIPv6 {
		fallback = DNSModePreferIPv4
	}
	if ip, _, err := dnsResolve(domain, fallback, policy.DNSCacheTTL); err == nil && ip != "" {
		return ip, true
	}
	return "", false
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
	ruleMatched := matchedDomain || matchedIP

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

	if !isIP && !matchedDomain && defaultPolicy.Mode != ModeWarp {
		switch classifyDomainRoute(planningHost) {
		case domainRouteGFW:
			policy = mergePolicies(&gfwFallbackPolicy, &defaultPolicy)
			matchedDomain = true
		case domainRoutePlain:
			policy = mergePolicies(&plainFallbackPolicy, &defaultPolicy)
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
		MatchedDomain:    matchedDomain,
		MatchedIP:        matchedIP,
		RuleMatched:      ruleMatched,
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
