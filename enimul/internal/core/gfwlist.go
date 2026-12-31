package core

import (
	_ "embed"
	"encoding/base64"
	"net"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"sync/atomic"
	"unicode"

	"github.com/lzpls/enimul/internal/addrtrie"
	E "github.com/lzpls/enimul/internal/errors"
)

//go:embed gfwlist.txt
var embeddedGFWList string

var (
	gfwDomainMatcher atomic.Pointer[addrtrie.DomainMatcher[struct{}]]
	gfwBypassMatcher atomic.Pointer[addrtrie.DomainMatcher[struct{}]]

	gfwHostRegexp = regexp.MustCompile(`([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+)`)
)

func loadBuiltinGFWList() error {
	blocked, bypass, err := parseEmbeddedGFWList(embeddedGFWList)
	if err != nil {
		return err
	}

	dm := addrtrie.NewDomainMatcher[struct{}]()
	for _, pattern := range blocked {
		if err := dm.Add(pattern, struct{}{}); err != nil {
			return err
		}
	}

	bm := addrtrie.NewDomainMatcher[struct{}]()
	for _, pattern := range bypass {
		if err := bm.Add(pattern, struct{}{}); err != nil {
			return err
		}
	}

	// Publish only fully-built matchers (see policy.go globals).
	gfwDomainMatcher.Store(dm)
	gfwBypassMatcher.Store(bm)

	return nil
}

func parseEmbeddedGFWList(raw string) (blocked []string, bypass []string, err error) {
	payload := strings.Map(func(r rune) rune {
		if unicode.IsSpace(r) {
			return -1
		}
		return r
	}, raw)

	decoded, err := base64.StdEncoding.DecodeString(payload)
	if err != nil {
		return nil, nil, E.WithStr("decode embedded gfwlist", err)
	}

	blockedSet := make(map[string]struct{})
	bypassSet := make(map[string]struct{})
	for _, line := range strings.Split(string(decoded), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "!") || strings.HasPrefix(line, "[") {
			continue
		}

		targetSet := blockedSet
		if strings.HasPrefix(line, "@@") {
			targetSet = bypassSet
			line = strings.TrimPrefix(line, "@@")
		}

		pattern, ok := normalizeGFWListRule(line)
		if !ok {
			continue
		}
		targetSet[pattern] = struct{}{}
	}

	blocked = mapKeysSorted(blockedSet)
	bypass = mapKeysSorted(bypassSet)
	return blocked, bypass, nil
}

func normalizeGFWListRule(rule string) (string, bool) {
	rule = strings.TrimSpace(rule)
	if rule == "" || strings.HasPrefix(rule, "/") || strings.HasPrefix(rule, "||^") {
		return "", false
	}

	host, ok := extractGFWListHost(rule)
	if !ok {
		return "", false
	}

	return "*" + host, true
}

func extractGFWListHost(rule string) (string, bool) {
	rule = strings.TrimSpace(rule)
	if rule == "" {
		return "", false
	}

	if idx := strings.IndexAny(rule, "^$"); idx >= 0 {
		rule = rule[:idx]
	}

	rule = strings.TrimLeft(rule, "|.")
	if rule == "" {
		return "", false
	}

	if strings.Contains(rule, "://") {
		u, err := url.Parse(rule)
		if err == nil && u.Host != "" {
			rule = u.Host
		}
	}

	rule = strings.Trim(rule, "*./")
	if host, _, err := net.SplitHostPort(rule); err == nil {
		rule = host
	}

	match := gfwHostRegexp.FindString(strings.ToLower(rule))
	if match == "" || net.ParseIP(match) != nil {
		return "", false
	}
	return strings.Trim(match, "."), true
}

func mapKeysSorted(m map[string]struct{}) []string {
	items := make([]string, 0, len(m))
	for key := range m {
		items = append(items, key)
	}
	sort.Strings(items)
	return items
}

func isGFWDomain(domain string) bool {
	if domain == "" {
		return false
	}
	m := gfwDomainMatcher.Load()
	if m == nil {
		return false
	}
	domain = strings.ToLower(domain)
	if bm := gfwBypassMatcher.Load(); bm != nil {
		if _, bypass := bm.Find(domain); bypass {
			return false
		}
	}
	_, matched := m.Find(domain)
	return matched
}

type domainRouteClass uint8

const (
	domainRoutePlain domainRouteClass = iota
	domainRouteRule
	domainRouteGFW
)

var (
	plainFallbackPolicy = Policy{Mode: ModeRaw}
	gfwFallbackPolicy   = Policy{Mode: ModeTLSRF}
)

func classifyDomainRoute(domain string) domainRouteClass {
	domain = strings.ToLower(domain)
	if domain == "" {
		return domainRoutePlain
	}
	if _, found := findDomainPolicy(domain); found {
		return domainRouteRule
	}
	if isGFWDomain(domain) {
		return domainRouteGFW
	}
	return domainRoutePlain
}

func shouldUseFakeIP(domain string) bool {
	switch classifyDomainRoute(domain) {
	case domainRouteRule, domainRouteGFW:
		return true
	default:
		return false
	}
}
