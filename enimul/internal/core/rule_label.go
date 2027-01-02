package core

import (
	"net"
	"sync/atomic"

	"github.com/lzpls/enimul/internal/addrtrie"
)

// Rule labels answer "which user rule decided this flow" for diagnostics.
// They mirror the policy matchers (same patterns, same insertion order, so
// the same precedence) but store the matched pattern instead of the policy.
// Nothing on the dial path reads them; the connection audit asks once per
// recorded flow.
var (
	domainLabelMatcher atomic.Pointer[addrtrie.DomainMatcher[string]]
	ipv4LabelMatcher   atomic.Pointer[addrtrie.IPv4Trie[string]]
	ipv6LabelMatcher   atomic.Pointer[addrtrie.IPv6Trie[string]]
)

// RuleLabel returns the pattern of the user rule that matched the plan's flow
// (for example "*.youtube.com" or "203.0.113.0/24"), or "" when no rule
// matched or the matcher has not been loaded. The recovered domain is tried
// first, then the origin and target addresses.
func RuleLabel(plan DialPlan) string {
	if !plan.RuleMatched {
		return ""
	}
	domain := plan.RecoveredDomain
	if domain == "" && net.ParseIP(plan.OriginHost) == nil {
		domain = plan.OriginHost
	}
	if domain != "" {
		if m := domainLabelMatcher.Load(); m != nil {
			if label, ok := m.Find(domain); ok {
				return label
			}
		}
	}
	for _, host := range []string{plan.OriginHost, plan.TargetHost} {
		if host == "" || net.ParseIP(host) == nil {
			continue
		}
		if isIPv6(host) {
			if m := ipv6LabelMatcher.Load(); m != nil {
				if label, ok := m.Find(host); ok {
					return label
				}
			}
			continue
		}
		if m := ipv4LabelMatcher.Load(); m != nil {
			if label, ok := m.Find(host); ok {
				return label
			}
		}
	}
	return ""
}
