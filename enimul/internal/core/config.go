package core

import (
	"encoding/json"
	"os"
	"sort"
	"strings"
	"sync/atomic"

	"github.com/lzpls/enimul/internal/addrtrie"
	"github.com/lzpls/enimul/internal/dial"
	"github.com/lzpls/enimul/internal/log"

	"github.com/cespare/xxhash/v2"
)

// NAT64Node is one exit prefix in the global NAT64 node pool. Rules that
// opt into NAT64 (Policy.NAT64) dial through the pool in order and fail
// over to the next node when a dial fails.
type NAT64Node struct {
	Name   string `json:"name"`
	Prefix string `json:"prefix"`
}

// globalBlockUDP443 is the top-level UDP/443 drop switch: when on, UDP
// packets to destination port 443 are silently dropped so apps fall
// back to TCP (mirrors v2rayNG's default UDP443 block). Refreshed by
// every LoadConfig, including hot reloads. It starts enabled so a zero
// value Config has the same safe default as the shipped Kotlin model.
var globalBlockUDP443 atomic.Bool

func init() {
	globalBlockUDP443.Store(true)
}

// ShouldBlockUDP443 reports the global UDP/443 drop switch.
func ShouldBlockUDP443() bool { return globalBlockUDP443.Load() }

// warpDisabled is the top-level WARP switch, stored inverted so the zero
// value keeps WARP on: existing configs (no warp_enabled key) behave as
// before. Refreshed by every LoadConfig, including hot reloads.
var warpDisabled atomic.Bool

// WarpEnabled reports the global WARP switch. Off means the WARP tunnel is
// not run and learning never escalates to it.
func WarpEnabled() bool { return !warpDisabled.Load() }

// SetWarpEnabled overrides the WARP switch until the next LoadConfig.
func SetWarpEnabled(on bool) { warpDisabled.Store(!on) }

// BlockUDP443Effective resolves the per-rule UDP/443 override
// against the global switch: an explicit per-rule value wins,
// unset follows the global.
func (p Policy) BlockUDP443Effective(global bool) bool {
	switch p.BlockUDP443 {
	case BoolTrue:
		return true
	case BoolFalse:
		return false
	default:
		return global
	}
}

type Config struct {
	LogLevel         log.Level          `json:"log_level"`
	LogOutput        string             `json:"log_output"`
	Socks5Addr       string             `json:"socks5_address"`
	HttpAddr         string             `json:"http_address"`
	OutboundBinding  dial.BindingOption `json:"outbound_binding"`
	DNSConfig        DNSConfig          `json:"dns"`
	TTLProbingConfig TTLProbingConfig   `json:"ttl_probing"`
	FakeTTLRules     string             `json:"fake_ttl_rules"`
	DNSSingleflight  bool               `json:"dns_singleflight"`
	DNSCacheTTL      int                `json:"dns_cache_ttl"`
	DNSCacheCapacity uint32             `json:"dns_cache_cap"`
	TTLSingleflight  bool               `json:"ttl_singleflight"`
	TTLCacheTTL      int                `json:"ttl_cache_ttl"`
	TTLCacheCapacity uint32             `json:"ttl_cache_cap"`
	IPPools          map[string]*IPPool `json:"ip_pools"`
	Hosts            map[string]string  `json:"hosts"`
	DefaultPolicy    Policy             `json:"default_policy"`
	DomainPolicies   map[string]Policy  `json:"domain_policies"`
	IpPolicies       map[string]Policy  `json:"ip_policies"`
	NAT64Nodes       []NAT64Node        `json:"nat64_nodes,omitempty"`
	BlockUDP443      bool               `json:"block_udp_443,omitempty"`
	WarpEnabled      bool               `json:"warp_enabled"`
}

// UnmarshalJSON gives the top-level UDP/443 and WARP switches a true
// default when the field is absent or null. The alias avoids recursively
// invoking this method while the shadowed pointers distinguish an explicit
// false.
func (c *Config) UnmarshalJSON(data []byte) error {
	type configAlias Config
	aux := struct {
		*configAlias
		BlockUDP443 *bool `json:"block_udp_443"`
		WarpEnabled *bool `json:"warp_enabled"`
	}{configAlias: (*configAlias)(c)}
	if err := json.Unmarshal(data, &aux); err != nil {
		return err
	}
	if aux.BlockUDP443 == nil {
		c.BlockUDP443 = true
	} else {
		c.BlockUDP443 = *aux.BlockUDP443
	}
	if aux.WarpEnabled == nil {
		c.WarpEnabled = true
	} else {
		c.WarpEnabled = *aux.WarpEnabled
	}
	return nil
}

func LoadConfig(filePath string) (string, string, error) {
	file, err := os.Open(filePath)
	if err != nil {
		return "", "", err
	}
	var conf Config
	if err = json.NewDecoder(file).Decode(&conf); err != nil {
		file.Close()
		return "", "", err
	}
	file.Close()

	if err := setLogOutput(conf.LogOutput); err != nil {
		return "", "", err
	}
	logLevel = conf.LogLevel

	if err = dial.SetLocalAddr(conf.OutboundBinding); err != nil {
		return "", "", err
	}
	dial.SetLogger(newLogger("[dial]"))

	StopIPPools()
	ipPools = conf.IPPools
	for tag, pool := range ipPools {
		pool.Init(newLogger("P[" + tag + "]"))
	}

	defaultPolicy = conf.DefaultPolicy
	warpSelected := conf.DefaultPolicy.Mode == ModeWarp
	for _, p := range conf.DomainPolicies {
		if p.Enabled == BoolFalse {
			continue
		}
		if p.Mode == ModeWarp {
			warpSelected = true
		}
	}
	for _, p := range conf.IpPolicies {
		if p.Enabled == BoolFalse {
			continue
		}
		if p.Mode == ModeWarp {
			warpSelected = true
		}
	}
	warpPolicyActive.Store(warpSelected)
	setNAT64Nodes(conf.NAT64Nodes)
	setNAT64FailoverEnabled(conf.DNSConfig.NAT64Enabled)
	setNAT64LoadBalanceEnabled(conf.DNSConfig.Nat64LoadBalance)

	hosts := addrtrie.NewDomainMatcher[string]()
	for patterns, host := range conf.Hosts {
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, pattern := range expandPattern(elem) {
				hosts.Add(pattern, host)
			}
		}
	}
	hostsMatcher.Store(hosts)

	dm := addrtrie.NewDomainMatcher[*Policy]()
	type entry struct {
		pattern, source string
		policy          Policy
	}
	var entries []entry
	for patterns, policy := range conf.DomainPolicies {
		if policy.Enabled == BoolFalse {
			continue
		}
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, pattern := range expandPattern(elem) {
				entries = append(entries, entry{pattern, patterns, policy})
			}
		}
	}
	// Lower priority inserts first; exact patterns win shared exact slots.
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
	labels := addrtrie.NewDomainMatcher[string]()
	for _, e := range entries {
		name := strings.TrimPrefix(strings.TrimPrefix(e.pattern, "*"), ".")
		kinds := []string{"exact"}
		if strings.HasPrefix(e.pattern, "*.") {
			kinds = []string{"wild"}
		} else if strings.HasPrefix(e.pattern, "*") {
			kinds = []string{"exact", "wild"}
		}
		for _, kind := range kinds {
			slot := kind + ":" + name
			if old, ok := slots[slot]; ok {
				newLogger("[config] ").Warn("domain slot conflict ", slot, ": ", old, " overwritten by ", e.source)
			}
			slots[slot] = e.source
		}
		policy := e.policy
		if err := dm.Add(e.pattern, &policy); err != nil {
			return "", "", err
		}
		_ = labels.Add(e.pattern, e.pattern)
	}

	domainMatcher.Store(dm)
	domainLabelMatcher.Store(labels)

	if err := loadBuiltinGFWList(); err != nil {
		return "", "", err
	}

	ipv4Trie := addrtrie.NewIPv4Trie[*Policy]()
	ipv6Trie := addrtrie.NewIPv6Trie[*Policy]()
	ipv4Labels := addrtrie.NewIPv4Trie[string]()
	ipv6Labels := addrtrie.NewIPv6Trie[string]()
	for patterns, policy := range conf.IpPolicies {
		if policy.Enabled == BoolFalse {
			continue
		}
		for elem := range strings.SplitSeq(patterns, ";") {
			for _, ipOrNet := range expandPattern(elem) {
				if isIPv6(ipOrNet) {
					ipv6Trie.Insert(ipOrNet, &policy)
					_ = ipv6Labels.Insert(ipOrNet, ipOrNet)
				} else {
					ipv4Trie.Insert(ipOrNet, &policy)
					_ = ipv4Labels.Insert(ipOrNet, ipOrNet)
				}
			}
		}
	}
	ipMatcher.Store(ipv4Trie)
	ipv6Matcher.Store(ipv6Trie)
	ipv4LabelMatcher.Store(ipv4Labels)
	ipv6LabelMatcher.Store(ipv6Labels)

	if err = setDNS(conf.DNSConfig); err != nil {
		return "", "", err
	}

	if err = setTTLProbing(conf.TTLProbingConfig); err != nil {
		return "", "", err
	}

	conf.publishSwitches()

	return conf.Socks5Addr, conf.HttpAddr, nil
}

// publishSwitches installs the top-level on/off switches of a freshly
// loaded config (hot reloads included).
func (c *Config) publishSwitches() {
	globalBlockUDP443.Store(c.BlockUDP443)
	warpDisabled.Store(!c.WarpEnabled)
}

// for freelru
func hashStringXXHASH(s string) uint32 {
	return uint32(xxhash.Sum64String(s))
}

func expandPattern(s string) []string {
	left := -1
	for i := range s {
		if s[i] == '(' {
			left = i
			break
		}
	}

	if left == -1 {
		return splitByPipe(s)
	}

	right := -1
	depth := 1
	for i := left + 1; i < len(s); i++ {
		if s[i] == '(' {
			depth++
		} else if s[i] == ')' {
			depth--
			if depth == 0 {
				right = i
				break
			}
		}
	}

	if right == -1 {
		return splitByPipe(s)
	}

	prefix := s[:left]
	inner := s[left+1 : right]
	suffix := s[right+1:]

	parts := splitByPipe(inner)

	suffixResults := expandPattern(suffix)

	result := make([]string, 0, len(parts)*len(suffixResults))
	for _, part := range parts {
		for _, suff := range suffixResults {
			result = append(result, prefix+part+suff)
		}
	}

	return result
}

func splitByPipe(s string) []string {
	if s == "" {
		return []string{""}
	}
	result := []string{}
	curr := ""
	for i := range s {
		if s[i] == '|' {
			result = append(result, curr)
			curr = ""
		} else {
			curr += string(s[i])
		}
	}
	result = append(result, curr)
	return result
}
