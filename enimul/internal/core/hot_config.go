package core

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/lzpls/enimul/internal/addrtrie"
	"github.com/lzpls/enimul/internal/log"
)

var (
	routingSnapshot atomic.Pointer[RoutingSnapshot]
	hotConfigMu     sync.RWMutex
	hotConfigApply  sync.Mutex
	loadedConfig    []byte
	logLevelAtomic  atomic.Int32
)

// RoutingSnapshot is an immutable, precompiled policy view. Existing flows may
// retain the old view while new flows start using the atomically published one.
type RoutingSnapshot struct {
	DefaultPolicy Policy
	DomainMatcher *addrtrie.DomainMatcher[*Policy]
	IPMatcher     *addrtrie.IPv4Trie[*Policy]
	IPv6Matcher   *addrtrie.IPv6Trie[*Policy]
	HostsMatcher  *addrtrie.DomainMatcher[string]
	LogLevel      log.Level
}

var (
	ErrHotReloadRequiresTunnel = errors.New("rebuild_required: configuration changes require rebuilding the VPN tunnel")
	ErrCoreRestartRequired     = errors.New("restart_required: configuration changes require restarting the core")
)

// EnableHotReload publishes the configuration loaded during StartLumine as the
// initial immutable runtime snapshot. It must be called after LoadConfig.
func EnableHotReload() {
	snapshot := &RoutingSnapshot{
		DefaultPolicy: defaultPolicy,
		DomainMatcher: domainMatcher,
		IPMatcher:     ipMatcher,
		IPv6Matcher:   ipv6Matcher,
		HostsMatcher:  hostsMatcher,
		LogLevel:      logLevel,
	}
	logLevelAtomic.Store(int32(snapshot.LogLevel))
	routingSnapshot.Store(snapshot)
}

// DisableHotReload is called after the core has fully stopped. The next start
// will install a fresh snapshot from the selected config file.
func DisableHotReload() {
	routingSnapshot.Store(nil)
}

// CurrentRoutingSnapshot returns one coherent policy snapshot for a request.
// Before the mobile runtime enables hot reload, it reflects the legacy globals
// used by desktop startup and package tests.
func CurrentRoutingSnapshot() *RoutingSnapshot {
	if snapshot := routingSnapshot.Load(); snapshot != nil {
		return snapshot
	}
	return &RoutingSnapshot{
		DefaultPolicy: defaultPolicy,
		DomainMatcher: domainMatcher,
		IPMatcher:     ipMatcher,
		IPv6Matcher:   ipv6Matcher,
		HostsMatcher:  hostsMatcher,
		LogLevel:      logLevel,
	}
}

// ApplyHotConfigJSON validates and applies only fields that are safe to swap
// without changing the Android TUN. DNS upstreams are prepared and swapped by
// setDNS; routing tables are compiled off-path and then atomically published.
func ApplyHotConfigJSON(content string) error {
	hotConfigApply.Lock()
	defer hotConfigApply.Unlock()

	var next Config
	if err := json.Unmarshal([]byte(content), &next); err != nil {
		return fmt.Errorf("invalid config: %w", err)
	}

	hotConfigMu.RLock()
	previousRaw := bytes.Clone(loadedConfig)
	hotConfigMu.RUnlock()
	if len(previousRaw) == 0 {
		return errors.New("hot reload is unavailable until a config has been loaded")
	}
	previousNonHot, err := nonHotConfigJSON(previousRaw)
	if err != nil {
		return fmt.Errorf("read active config: %w", err)
	}
	nextNonHot, err := nonHotConfigJSON([]byte(content))
	if err != nil {
		return fmt.Errorf("read candidate config: %w", err)
	}
	if !bytes.Equal(previousNonHot, nextNonHot) {
		previousRoutes, routeErr := tunRouteConfigJSON(previousRaw)
		if routeErr != nil {
			return fmt.Errorf("read active TUN routing: %w", routeErr)
		}
		nextRoutes, routeErr := tunRouteConfigJSON([]byte(content))
		if routeErr != nil {
			return fmt.Errorf("read candidate TUN routing: %w", routeErr)
		}
		if !bytes.Equal(previousRoutes, nextRoutes) {
			return ErrHotReloadRequiresTunnel
		}
		return ErrCoreRestartRequired
	}

	nextRouting, err := compileRoutingSnapshot(next)
	if err != nil {
		return fmt.Errorf("compile routing config: %w", err)
	}

	// setDNS validates/builds all clients before swapping its runtime tables. If
	// validation fails, the active routing snapshot remains untouched.
	if err := setDNSWithRouting(next.DNSConfig, nextRouting); err != nil {
		return fmt.Errorf("apply DNS config: %w", err)
	}
	logLevelAtomic.Store(int32(next.LogLevel))
	routingSnapshot.Store(nextRouting)
	hotConfigMu.Lock()
	loadedConfig = bytes.Clone([]byte(content))
	hotConfigMu.Unlock()
	return nil
}

func tunRouteConfigJSON(content []byte) ([]byte, error) {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(content, &fields); err != nil {
		return nil, err
	}
	routes := make(map[string]json.RawMessage)
	for _, key := range []string{
		"tun", "tun_routes", "routes", "ipv4_routes", "ipv6_routes", "app_routing",
		"included_apps", "excluded_apps", "include_packages", "exclude_packages",
		"included_applications", "excluded_applications", "allowed_apps", "disallowed_apps",
	} {
		if value, exists := fields[key]; exists {
			routes[key] = value
		}
	}
	return json.Marshal(routes)
}

func nonHotConfigJSON(content []byte) ([]byte, error) {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(content, &fields); err != nil {
		return nil, err
	}
	for _, key := range []string{"log_level", "dns", "default_policy", "domain_policies", "ip_policies"} {
		delete(fields, key)
	}
	return json.Marshal(fields)
}

func compileRoutingSnapshot(conf Config) (*RoutingSnapshot, error) {
	hosts := addrtrie.NewDomainMatcher[string]()
	for patterns, host := range conf.Hosts {
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, pattern := range expandPattern(elem) {
				hosts.Add(pattern, host)
			}
		}
	}

	domains := addrtrie.NewDomainMatcher[*Policy]()
	type entry struct {
		pattern string
		source  string
		policy  Policy
	}
	var entries []entry
	for patterns, policy := range conf.DomainPolicies {
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, pattern := range expandPattern(elem) {
				entries = append(entries, entry{pattern: pattern, source: patterns, policy: policy})
			}
		}
	}
	sort.Slice(entries, func(i, j int) bool {
		a, b := entries[i], entries[j]
		ra, rb := !strings.HasPrefix(a.pattern, "*"), !strings.HasPrefix(b.pattern, "*")
		if ra != rb {
			return !ra
		}
		if len(a.pattern) != len(b.pattern) {
			return len(a.pattern) < len(b.pattern)
		}
		if a.pattern != b.pattern {
			return a.pattern < b.pattern
		}
		return a.source < b.source
	})
	slots := make(map[string]string)
	for _, item := range entries {
		name := strings.TrimPrefix(strings.TrimPrefix(item.pattern, "*"), ".")
		kinds := []string{"exact"}
		if strings.HasPrefix(item.pattern, "*.") {
			kinds = []string{"wild"}
		} else if strings.HasPrefix(item.pattern, "*") {
			kinds = []string{"exact", "wild"}
		}
		for _, kind := range kinds {
			slot := kind + ":" + name
			if old, ok := slots[slot]; ok {
				newLogger("[config] ").Warn("domain slot conflict ", slot, ": ", old, " overwritten by ", item.source)
			}
			slots[slot] = item.source
		}
		policy := item.policy
		if err := domains.Add(item.pattern, &policy); err != nil {
			return nil, err
		}
	}

	ipv4 := addrtrie.NewIPv4Trie[*Policy]()
	ipv6 := addrtrie.NewIPv6Trie[*Policy]()
	for patterns, policy := range conf.IpPolicies {
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, prefix := range expandPattern(elem) {
				copyPolicy := policy
				if isIPv6(prefix) {
					ipv6.Insert(prefix, &copyPolicy)
				} else {
					ipv4.Insert(prefix, &copyPolicy)
				}
			}
		}
	}

	return &RoutingSnapshot{
		DefaultPolicy: conf.DefaultPolicy,
		DomainMatcher: domains,
		IPMatcher:     ipv4,
		IPv6Matcher:   ipv6,
		HostsMatcher:  hosts,
		LogLevel:      conf.LogLevel,
	}, nil
}
