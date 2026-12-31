package core

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	E "github.com/lzpls/enimul/internal/errors"
	"github.com/lzpls/enimul/internal/freelru"
	"github.com/lzpls/enimul/internal/singleflight"
	"github.com/quic-go/quic-go"
	"golang.org/x/net/proxy"

	"github.com/miekg/dns"
)

type DNSClient interface {
	Exchange(*dns.Msg, string) (*dns.Msg, time.Duration, error)
}

var (
	dnsAddr          string
	dnsClient        DNSClient
	httpClient       *http.Client
	dnsExchange      func(req *dns.Msg) (resp *dns.Msg, err error)
	dnsExchanges     []func(req *dns.Msg) (resp *dns.Msg, err error)
	dnsExchangeIdx   atomic.Int64
	dnsCache         *freelru.ShardedLRU[string, string] // short-lived bootstrap host cache
	dnsResolveCache  *freelru.ShardedLRU[string, dnsResolveCacheEntry]
	dnsPacketCache   *freelru.ShardedLRU[string, dnsPacketCacheEntry]
	dnsResolveGroup  *singleflight.Group[string, dnsResolveResult]
	dnsPacketGroup   *singleflight.Group[string, *dns.Msg]
	dnsRefreshes     sync.Map
	edns0SubnetOpt   *dns.OPT
	lastDNSConfig    DNSConfig
	dnsCacheMinTTL   time.Duration
	dnsCacheStaleTTL time.Duration
)

var runtimeStateMu sync.RWMutex

type DNSUpstream struct {
	Type        string `json:"type"`
	Addr        string `json:"addr"`
	BootstrapIP string `json:"bootstrap_ip,omitempty"`
	// ViaWarp routes this upstream's connection through the platform
	// WARP tunnel (registered via SetWarpDialer). Opt-in per node;
	// the default remains direct/policy dialing. Not supported for
	// quic (DoQ) upstreams.
	ViaWarp bool `json:"via_warp,omitempty"`
}

type DNSConfig struct {
	Type          string        `json:"type"`
	Addr          string        `json:"addr"`
	Resolvers     []string      `json:"resolvers,omitempty"`
	Upstreams     []DNSUpstream `json:"upstreams,omitempty"`
	SingleFlight  bool          `json:"singleflight"`
	DisableCache  bool          `json:"disable_cache"`
	CacheCapacity uint32        `json:"cache_capacity"`
	CacheMinTTL   string        `json:"cache_min_ttl,omitempty"`
	CacheStaleTTL string        `json:"cache_stale_ttl,omitempty"`
	EDNS0Subnet   string        `json:"edns0_subnet"`

	UDPSize       uint16 `json:"udp_size"`
	ClientTimeout string `json:"client_timeout"`
	WaitTimeout   string `json:"wait_timeout"`
	MinRTT        string `json:"min_rtt"`

	DoHSocks5Addr string `json:"doh_socks5_addr"`

	// NAT64Enabled is the failover switch: nil/true = try every pool
	// candidate in order; false = first candidate only.
	NAT64Enabled *bool `json:"nat64_enabled,omitempty"`
	// Nat64LoadBalance is the load-balancing switch (independent):
	// it shuffles the candidate order before dialing. Combined with
	// failover it yields randomized-order failover; without failover
	// it picks one random candidate instead of the first.
	Nat64LoadBalance *bool `json:"nat64_load_balance,omitempty"`
}

func exchangeUpstream(req *dns.Msg) (*dns.Msg, error) {
	runtimeStateMu.RLock()
	single := dnsExchange
	runtimeStateMu.RUnlock()
	if single == nil {
		return nil, E.New("no dns upstream configured")
	}
	return single(req)
}

func exchangeMsg(req *dns.Msg) (*dns.Msg, error) {
	runtimeStateMu.RLock()
	exchanges, single := dnsExchanges, dnsExchange
	runtimeStateMu.RUnlock()
	if len(exchanges) == 0 {
		if single == nil {
			return nil, E.New("no dns upstream configured")
		}
		return single(req)
	}

	// Race all configured resolvers: one stalled or unreachable endpoint must
	// not hold up every lookup. Configured production nodes use authenticated
	// encrypted transports; each provider sees the query, and the first valid
	// DNS response wins.
	start := int(dnsExchangeIdx.Load()) % len(exchanges)
	type result struct {
		index int
		resp  *dns.Msg
		err   error
	}
	results := make(chan result, len(exchanges))
	for offset := range exchanges {
		index := (start + offset) % len(exchanges)
		exchange := exchanges[index]
		query := req.Copy()
		go func() {
			response, err := exchange(query)
			if err == nil && response == nil {
				err = E.New("DNS upstream returned an empty response")
			}
			if err == nil && (response.Rcode == dns.RcodeServerFailure || response.Rcode == dns.RcodeRefused) {
				err = E.New("DNS upstream returned rcode: " + dns.RcodeToString[response.Rcode])
			}
			if err == nil && response.Id != req.Id {
				err = E.New("DNS upstream returned a mismatched transaction ID")
			}
			if err == nil && len(response.Question) != len(req.Question) {
				err = E.New("DNS upstream returned a mismatched question")
			}
			if err == nil && len(req.Question) > 0 && response.Question[0] != req.Question[0] {
				err = E.New("DNS upstream returned a mismatched question")
			}
			results <- result{index: index, resp: response, err: err}
		}()
	}

	var lastErr error
	for range exchanges {
		result := <-results
		if result.err == nil {
			dnsExchangeIdx.Store(int64(result.index))
			return result.resp, nil
		}
		lastErr = result.err
	}
	dnsExchangeIdx.Store(0)
	return nil, lastErr
}

func setDNS(c DNSConfig) error {
	upstreams, err := normalizeDNSUpstreams(c)
	if err != nil {
		return err
	}
	clientTimeout, err := parseDNSDuration(c.ClientTimeout, 5*time.Second, "dns.client_timeout")
	if err != nil {
		return err
	}
	if clientTimeout <= 0 {
		return E.New("dns.client_timeout must be greater than 0")
	}
	minTTL, err := parseDNSDuration(c.CacheMinTTL, defaultDNSCacheMinTTL, "dns.cache_min_ttl")
	if err != nil || minTTL < 0 {
		if err == nil {
			err = E.New("dns.cache_min_ttl must not be negative")
		}
		return err
	}
	staleTTL, err := parseDNSDuration(c.CacheStaleTTL, defaultDNSCacheStaleTTL, "dns.cache_stale_ttl")
	if err != nil || staleTTL < 0 {
		if err == nil {
			err = E.New("dns.cache_stale_ttl must not be negative")
		}
		return err
	}

	capacity := c.CacheCapacity
	if capacity == 0 {
		capacity = 4096
	}

	exchanges := make([]func(*dns.Msg) (*dns.Msg, error), 0, len(upstreams))
	var primaryClient DNSClient
	var primaryHTTPClient *http.Client
	for i, upstream := range upstreams {
		exchange, client, hClient, buildErr := buildDNSUpstreamExchange(upstream, c, clientTimeout)
		if buildErr != nil {
			return E.WithStr(fmt.Sprintf("dns.upstreams[%d] (%s)", i, upstream.Type), buildErr)
		}
		exchanges = append(exchanges, exchange)
		if i == 0 {
			primaryClient, primaryHTTPClient = client, hClient
		}
	}

	var cache, ipCache *freelru.ShardedLRU[string, string]
	var typedResolveCache *freelru.ShardedLRU[string, dnsResolveCacheEntry]
	var typedPacketCache *freelru.ShardedLRU[string, dnsPacketCacheEntry]
	if !c.DisableCache {
		if cache, err = freelru.NewSharded[string, string](capacity, hashStringXXHASH); err != nil {
			return err
		}
		if ipCache, err = freelru.NewSharded[string, string](capacity, hashStringXXHASH); err != nil {
			return err
		}
		if typedResolveCache, err = freelru.NewSharded[string, dnsResolveCacheEntry](capacity, hashStringXXHASH); err != nil {
			return err
		}
		if typedPacketCache, err = freelru.NewSharded[string, dnsPacketCacheEntry](capacity, hashStringXXHASH); err != nil {
			return err
		}
	}

	var edns0 *dns.OPT
	if c.EDNS0Subnet != "" {
		prefix, parseErr := netip.ParsePrefix(c.EDNS0Subnet)
		if parseErr != nil {
			return fmt.Errorf("invalid edns0_subnet %s: %w", c.EDNS0Subnet, parseErr)
		}
		family := uint16(1)
		if prefix.Addr().Unmap().Is6() {
			family = 2
		}
		edns0Opt := &dns.EDNS0_SUBNET{
			Code:          dns.EDNS0SUBNET,
			Family:        family,
			SourceNetmask: uint8(prefix.Bits()),
			Address:       prefix.Addr().AsSlice(),
		}
		edns0 = &dns.OPT{
			Hdr:    dns.RR_Header{Name: ".", Rrtype: dns.TypeOPT},
			Option: []dns.EDNS0{edns0Opt},
		}
	}

	c.Upstreams = upstreams
	c.Type, c.Addr = upstreams[0].Type, upstreams[0].Addr
	c.Resolvers = nil
	for _, upstream := range upstreams[1:] {
		if upstream.Type == c.Type {
			c.Resolvers = append(c.Resolvers, upstream.Addr)
		}
	}

	runtimeStateMu.Lock()
	lastDNSConfig = c
	dnsAddr = upstreams[0].Addr
	dnsClient = primaryClient
	httpClient = primaryHTTPClient
	dnsExchanges = exchanges
	if len(exchanges) > 0 {
		dnsExchange = exchanges[0]
	} else {
		dnsExchange = nil
	}
	// Coalescing is always enabled; the legacy singleflight flag remains accepted.
	dnsResolveGroup = new(singleflight.Group[string, dnsResolveResult])
	dnsPacketGroup = new(singleflight.Group[string, *dns.Msg])
	dnsCache = cache
	dnsResolveCache = typedResolveCache
	dnsPacketCache = typedPacketCache
	ipDomainCache = ipCache
	dnsCacheMinTTL = minTTL
	dnsCacheStaleTTL = staleTTL
	edns0SubnetOpt = edns0
	runtimeStateMu.Unlock()
	if err != nil {
		return err
	}
	return nil
}

func parseDNSDuration(raw string, fallback time.Duration, field string) (time.Duration, error) {
	if strings.TrimSpace(raw) == "" {
		return fallback, nil
	}
	duration, err := time.ParseDuration(strings.TrimSpace(raw))
	if err != nil {
		return 0, E.WithStr("invalid "+field, err)
	}
	return duration, nil
}

func normalizeDNSUpstreams(c DNSConfig) ([]DNSUpstream, error) {
	var upstreams []DNSUpstream
	if len(c.Upstreams) > 0 {
		upstreams = append(upstreams, c.Upstreams...)
	} else {
		legacyType := strings.ToLower(strings.TrimSpace(c.Type))
		if legacyType == "" {
			legacyType = "udp"
		}
		primaryAddr := strings.TrimSpace(c.Addr)
		if primaryAddr != "" {
			upstreams = append(upstreams, DNSUpstream{Type: legacyType, Addr: primaryAddr})
		}
		for _, addr := range c.Resolvers {
			addr = strings.TrimSpace(addr)
			if addr != "" && addr != primaryAddr {
				upstreams = append(upstreams, DNSUpstream{Type: legacyType, Addr: addr})
			}
		}
	}
	if len(upstreams) == 0 {
		return nil, E.New("dns.addr cannot be empty")
	}
	for i := range upstreams {
		upstreams[i].Type = strings.ToLower(strings.TrimSpace(upstreams[i].Type))
		upstreams[i].Addr = strings.TrimSpace(upstreams[i].Addr)
		if upstreams[i].Type == "" {
			upstreams[i].Type = strings.ToLower(strings.TrimSpace(c.Type))
		}
		if upstreams[i].Type == "" {
			upstreams[i].Type = "udp"
		}
		if upstreams[i].Addr == "" {
			return nil, E.New(fmt.Sprintf("dns.upstreams[%d].addr cannot be empty", i))
		}
		upstreams[i].BootstrapIP = strings.TrimSpace(upstreams[i].BootstrapIP)
		if upstreams[i].BootstrapIP != "" {
			if upstreams[i].Type != "https" {
				return nil, E.New(fmt.Sprintf("dns.upstreams[%d].bootstrap_ip is supported only for HTTPS/DoH", i))
			}
			ip, parseErr := netip.ParseAddr(upstreams[i].BootstrapIP)
			if parseErr != nil {
				return nil, E.WithStr(fmt.Sprintf("invalid dns.upstreams[%d].bootstrap_ip", i), parseErr)
			}
			upstreams[i].BootstrapIP = ip.String()
		}
	}
	return upstreams, nil
}

// buildWarpTCPExchange serves a tcp (tlsCfg == nil) or tls (DoT)
// upstream through the WARP dialer using DNS-over-TCP length framing.
// miekg's Client only accepts a *net.Dialer, which cannot inject the
// WARP dialer, hence the manual exchange.
func buildWarpTCPExchange(addr string, timeout time.Duration, tlsCfg *tls.Config) (func(*dns.Msg) (*dns.Msg, error), DNSClient, *http.Client, error) {
	exchange := func(req *dns.Msg) (*dns.Msg, error) {
		wd := currentWarpDialer()
		if wd == nil {
			return nil, E.New("dns via_warp: warp dialer not registered")
		}
		ctx, cancel := context.WithTimeout(context.Background(), timeout)
		defer cancel()
		conn, err := wd.DialTCP(ctx, addr)
		if err != nil {
			return nil, err
		}
		defer conn.Close()
		if tlsCfg != nil {
			tconn := tls.Client(conn, tlsCfg)
			if err := tconn.HandshakeContext(ctx); err != nil {
				return nil, err
			}
			conn = tconn
		}
		_ = conn.SetDeadline(time.Now().Add(timeout))
		wire, err := req.Pack()
		if err != nil {
			return nil, err
		}
		var lenBuf [2]byte
		binary.BigEndian.PutUint16(lenBuf[:], uint16(len(wire)))
		if _, err := conn.Write(lenBuf[:]); err != nil {
			return nil, err
		}
		if _, err := conn.Write(wire); err != nil {
			return nil, err
		}
		if _, err := io.ReadFull(conn, lenBuf[:]); err != nil {
			return nil, err
		}
		respWire := make([]byte, binary.BigEndian.Uint16(lenBuf[:]))
		if _, err := io.ReadFull(conn, respWire); err != nil {
			return nil, err
		}
		resp := new(dns.Msg)
		if err := resp.Unpack(respWire); err != nil {
			return nil, err
		}
		return resp, nil
	}
	return exchange, nil, nil, nil
}

// buildWarpUDPExchange serves a UDP upstream through the WARP packet
// tunnel, mirroring antiHijackDNSClient's wait-window richest-answer
// semantics over a PacketConn (miekg's Client only speaks net.Conn).
func buildWarpUDPExchange(addr string, c DNSConfig, timeout time.Duration) (func(*dns.Msg) (*dns.Msg, error), DNSClient, *http.Client, error) {
	if _, err := netip.ParseAddrPort(addr); err != nil {
		return nil, nil, nil, E.WithStr("invalid UDP dns address", err)
	}
	target, err := net.ResolveUDPAddr("udp", addr)
	if err != nil {
		return nil, nil, nil, E.WithStr("resolve via_warp dns target", err)
	}
	var waitTimeout, minRTT time.Duration
	if c.WaitTimeout != "" || c.MinRTT != "" {
		var perr error
		if waitTimeout, perr = parseDNSDuration(c.WaitTimeout, 0, "dns.wait_timeout"); perr != nil {
			return nil, nil, nil, perr
		}
		if minRTT, perr = parseDNSDuration(c.MinRTT, 0, "dns.min_rtt"); perr != nil {
			return nil, nil, nil, perr
		}
		if waitTimeout < 0 || minRTT < 0 {
			return nil, nil, nil, E.New("dns.wait_timeout and dns.min_rtt must not be negative")
		}
	}
	bufSize := int(c.UDPSize)
	if bufSize < 4096 {
		bufSize = 4096
	}
	exchange := func(req *dns.Msg) (*dns.Msg, error) {
		wd := currentWarpDialer()
		if wd == nil {
			return nil, E.New("dns via_warp: warp dialer not registered")
		}
		pc, err := wd.DialPacketConn()
		if err != nil {
			return nil, err
		}
		defer pc.Close()
		wire, err := req.Pack()
		if err != nil {
			return nil, err
		}
		start := time.Now()
		_ = pc.SetWriteDeadline(start.Add(timeout))
		readWindow := timeout
		if waitTimeout > 0 && waitTimeout < readWindow {
			readWindow = waitTimeout
		}
		_ = pc.SetReadDeadline(start.Add(readWindow))
		if _, err := pc.WriteTo(wire, target); err != nil {
			return nil, err
		}
		runtimeStateMu.RLock()
		edns0 := edns0SubnetOpt
		runtimeStateMu.RUnlock()
		buf := make([]byte, bufSize)
		var best *dns.Msg
		bestCount := -1
		for {
			n, _, rerr := pc.ReadFrom(buf)
			if rerr != nil {
				break
			}
			rtt := time.Since(start)
			if minRTT > 0 && rtt < minRTT {
				continue
			}
			resp := new(dns.Msg)
			if err := resp.Unpack(buf[:n]); err != nil {
				continue
			}
			if resp.Id != req.Id {
				continue
			}
			if waitTimeout <= 0 || (edns0 != nil && hasEDNS0Subnet(resp)) {
				return resp, nil
			}
			if cnt := len(resp.Answer) + len(resp.Ns) + len(resp.Extra); cnt >= bestCount {
				best, bestCount = resp, cnt
			}
			if rtt >= waitTimeout {
				break
			}
		}
		if best != nil {
			return best, nil
		}
		return nil, E.New("dns via_warp: no response")
	}
	return exchange, nil, nil, nil
}

func buildDNSUpstreamExchange(upstream DNSUpstream, c DNSConfig, timeout time.Duration) (func(*dns.Msg) (*dns.Msg, error), DNSClient, *http.Client, error) {
	return buildDNSUpstreamExchangeWithMode(upstream, c, timeout, false)
}

// A standalone probe must not depend on the engine's global policy matchers
// or dialers: they do not exist before the VPN starts and can be reconfigured.
func buildDNSUpstreamExchangeWithMode(upstream DNSUpstream, c DNSConfig, timeout time.Duration, standalone bool) (func(*dns.Msg) (*dns.Msg, error), DNSClient, *http.Client, error) {
	addr := upstream.Addr
	switch upstream.Type {
	case "", "udp":
		if upstream.ViaWarp {
			return buildWarpUDPExchange(addr, c, timeout)
		}
		if _, err := netip.ParseAddrPort(addr); err != nil {
			return nil, nil, nil, E.WithStr("invalid UDP dns address", err)
		}
		cli := &dns.Client{Timeout: timeout}
		if c.UDPSize > 0 {
			cli.UDPSize = c.UDPSize
		}
		var exClient DNSClient = cli
		if c.WaitTimeout != "" || c.MinRTT != "" {
			var waitTimeout, minRTT time.Duration
			var err error
			if waitTimeout, err = parseDNSDuration(c.WaitTimeout, 0, "dns.wait_timeout"); err != nil {
				return nil, nil, nil, err
			}
			if minRTT, err = parseDNSDuration(c.MinRTT, 0, "dns.min_rtt"); err != nil {
				return nil, nil, nil, err
			}
			if waitTimeout < 0 || minRTT < 0 {
				return nil, nil, nil, E.New("dns.wait_timeout and dns.min_rtt must not be negative")
			}
			exClient = &antiHijackDNSClient{Client: *cli, waitTimeout: waitTimeout, minRTT: minRTT}
		}
		return func(req *dns.Msg) (*dns.Msg, error) {
			resp, _, err := exClient.Exchange(req, addr)
			return resp, err
		}, exClient, nil, nil

	case "tcp":
		if _, err := netip.ParseAddrPort(addr); err != nil {
			return nil, nil, nil, E.WithStr("invalid TCP DNS address (expected IP:port)", err)
		}
		if upstream.ViaWarp {
			return buildWarpTCPExchange(addr, timeout, nil)
		}
		cli := &dns.Client{Net: "tcp", Timeout: timeout}
		return func(req *dns.Msg) (*dns.Msg, error) {
			resp, _, err := cli.Exchange(req, addr)
			return resp, err
		}, cli, nil, nil

	case "tls":
		host, port, err := net.SplitHostPort(addr)
		if err != nil {
			bareHost := strings.Trim(addr, "[]")
			if strings.Contains(bareHost, ":") && net.ParseIP(bareHost) == nil {
				return nil, nil, nil, E.New("invalid TLS DNS address (expected hostname[:port] or IP[:port])")
			}
			host, port = bareHost, "853"
			addr = net.JoinHostPort(host, port)
		}
		if strings.TrimSpace(host) == "" {
			return nil, nil, nil, E.New("invalid TLS DNS address (expected hostname[:port] or IP[:port])")
		}
		portNumber, err := strconv.Atoi(port)
		if err != nil || portNumber < 1 || portNumber > 65535 {
			return nil, nil, nil, E.New("invalid TLS DNS port")
		}
		serverName := strings.Trim(host, "[]")
		tlsCfg := &tls.Config{ServerName: serverName, MinVersion: tls.VersionTLS12}
		if upstream.ViaWarp {
			return buildWarpTCPExchange(addr, timeout, tlsCfg)
		}
		cli := &dns.Client{Net: "tcp-tls", Timeout: timeout, TLSConfig: tlsCfg}
		return func(req *dns.Msg) (*dns.Msg, error) {
			resp, _, err := cli.Exchange(req, addr)
			return resp, err
		}, cli, nil, nil

	case "https":
		if !isValidHTTPSURL(addr) {
			return nil, nil, nil, E.New("invalid DoH URL")
		}
		transport := http.DefaultTransport.(*http.Transport).Clone()
		if upstream.ViaWarp {
			transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
				wd := currentWarpDialer()
				if wd == nil {
					return nil, E.New("dns via_warp: warp dialer not registered")
				}
				return wd.DialTCP(ctx, address)
			}
		} else if c.DoHSocks5Addr != "" {
			dialer, err := proxy.SOCKS5("tcp", c.DoHSocks5Addr, nil, proxy.Direct)
			if err != nil {
				return nil, nil, nil, E.WithStr("create DoH SOCKS5 dialer", err)
			}
			bootstrapIP := upstream.BootstrapIP
			transport.DialContext = func(_ context.Context, network, target string) (net.Conn, error) {
				if bootstrapIP != "" {
					_, port, err := net.SplitHostPort(target)
					if err != nil {
						return nil, E.WithStr("parse DoH endpoint", err)
					}
					target = net.JoinHostPort(bootstrapIP, port)
				}
				return dialer.Dial(network, target)
			}
		} else if upstream.BootstrapIP != "" {
			bootstrapIP := upstream.BootstrapIP
			dialer := &net.Dialer{Timeout: timeout}
			transport.DialContext = func(ctx context.Context, network, endpoint string) (net.Conn, error) {
				_, port, err := net.SplitHostPort(endpoint)
				if err != nil {
					return nil, E.WithStr("parse DoH endpoint", err)
				}
				return dialer.DialContext(ctx, network, net.JoinHostPort(bootstrapIP, port))
			}
		} else if standalone {
			transport.DialContext = (&net.Dialer{Timeout: timeout}).DialContext
		} else {
			endpointURL := addr
			transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
				dial, err := genDoHDialFuncFor(endpointURL)
				if err != nil {
					return nil, E.WithStr("generate DoH dial function", err)
				}
				return dial(ctx, network, address)
			}
		}
		hc := &http.Client{Transport: transport, Timeout: timeout}
		endpoint := addr
		doOnce := func(req *dns.Msg) (*dns.Msg, error) {
			wire, err := req.Pack()
			if err != nil {
				return nil, E.WithStr("pack DNS request", err)
			}
			separator := "?"
			if strings.Contains(endpoint, "?") {
				separator = "&"
			}
			queryURL := endpoint + separator + "dns=" + base64.RawURLEncoding.EncodeToString(wire)
			httpReq, err := http.NewRequest(http.MethodGet, queryURL, nil)
			if err != nil {
				return nil, E.WithStr("build DoH request", err)
			}
			httpReq.Header.Set("Accept", "application/dns-message")
			httpResp, err := hc.Do(httpReq)
			if err != nil {
				return nil, E.WithStr("DoH request", err)
			}
			defer httpResp.Body.Close()
			if httpResp.StatusCode != http.StatusOK {
				return nil, E.New("bad DoH status: " + httpResp.Status)
			}
			respWire, err := io.ReadAll(httpResp.Body)
			if err != nil {
				return nil, E.WithStr("read DoH response", err)
			}
			resp := new(dns.Msg)
			if err := resp.Unpack(respWire); err != nil {
				return nil, E.WithStr("unpack DoH response", err)
			}
			return resp, nil
		}
		exchange := func(req *dns.Msg) (*dns.Msg, error) {
			resp, err := doOnce(req)
			if err != nil {
				// One retry: a single DoH gateway blip (observed:
				// dns-query deadline exceeded against the pinned
				// gateway) must not fail the whole lookup when a
				// second attempt usually lands.
				if resp2, err2 := doOnce(req); err2 == nil {
					return resp2, nil
				}
			}
			return resp, err
		}
		return exchange, nil, hc, nil

	case "quic":
		if upstream.ViaWarp {
			return nil, nil, nil, E.New("dns via_warp is not supported for quic (DoQ) upstreams")
		}
		endpoint := addr
		if _, _, err := net.SplitHostPort(endpoint); err != nil {
			endpoint = net.JoinHostPort(endpoint, "853")
		}
		client := newDoQClient(endpoint)
		return func(req *dns.Msg) (*dns.Msg, error) { return client.exchange(req) }, nil, nil, nil

	default:
		return nil, nil, nil, E.New("unknown dns.type: " + upstream.Type)
	}
}

func isValidHTTPSURL(s string) bool {
	u, err := url.Parse(s)
	return err == nil && u.Scheme == "https" && u.Host != ""
}

type DNSProbeResult struct {
	RTT      time.Duration
	Answers  []string
	DNSSECAD bool
}

// ProbeDNSUpstream performs one real example.com A lookup against one node.
// The returned AD bit is reported as a resolver signal, not required for a
// successful transport check: some otherwise healthy resolvers omit it.
func ProbeDNSUpstream(upstream DNSUpstream) (time.Duration, error) {
	result, err := ProbeDNSUpstreamDetailed(upstream)
	return result.RTT, err
}

func ProbeDNSUpstreamDetailed(upstream DNSUpstream) (DNSProbeResult, error) {
	upstreams, err := normalizeDNSUpstreams(DNSConfig{Upstreams: []DNSUpstream{upstream}})
	if err != nil {
		return DNSProbeResult{}, err
	}
	timeout := 5 * time.Second
	// Probe the path production queries actually take: the running
	// DNS config (wait window, min RTT) and, for https nodes, policy
	// dialing once matchers exist. via_warp nodes always go through
	// the WARP dialer so the measurement reflects the real tunnel.
	runtimeStateMu.RLock()
	probeConf := lastDNSConfig
	runtimeStateMu.RUnlock()
	if probeConf.UDPSize == 0 {
		probeConf.UDPSize = 1232
	}
	standalone := domainMatcher.Load() == nil && !upstreams[0].ViaWarp
	exchange, _, httpClient, err := buildDNSUpstreamExchangeWithMode(upstreams[0], probeConf, timeout, standalone)
	if err != nil {
		return DNSProbeResult{}, err
	}
	if httpClient != nil {
		defer httpClient.CloseIdleConnections()
	}
	request := new(dns.Msg)
	request.SetQuestion("example.com.", dns.TypeA)
	request.AuthenticatedData = true
	request.SetEdns0(1232, true)
	started := time.Now()
	response, err := exchange(request)
	if err != nil {
		return DNSProbeResult{}, err
	}
	if response == nil {
		return DNSProbeResult{}, E.New("DNS probe returned an empty response")
	}
	if response.Id != request.Id || len(response.Question) != 1 || response.Question[0] != request.Question[0] {
		return DNSProbeResult{}, E.New("DNS probe returned a mismatched response")
	}
	if response.Rcode != dns.RcodeSuccess {
		return DNSProbeResult{}, E.New("DNS probe returned rcode: " + dns.RcodeToString[response.Rcode])
	}
	var answers []string
	for _, record := range response.Answer {
		if answer, ok := record.(*dns.A); ok && strings.EqualFold(answer.Hdr.Name, "example.com.") {
			answers = append(answers, answer.A.String())
		}
	}
	if len(answers) == 0 {
		return DNSProbeResult{}, E.New("DNS probe returned no example.com A answer")
	}
	return DNSProbeResult{
		RTT:      time.Since(started),
		Answers:  answers,
		DNSSECAD: response.AuthenticatedData,
	}, nil
}

type DNSMode uint8

const (
	DNSModeUnset DNSMode = iota
	DNSModePreferIPv4
	DNSModePreferIPv6
	DNSModeIPv4Only
	DNSModeIPv6Only
	DNSModeDefault = DNSModePreferIPv4
)

const (
	DNSModeNamePreferIPv4 = "prefer_ipv4"
	DNSModeNamePreferIPv6 = "prefer_ipv6"
	DNSModeNameIPv4Only   = "ipv4_only"
	DNSModeNameIPv6Only   = "ipv6_only"
)

func (m DNSMode) String() string {
	switch m {
	case DNSModePreferIPv4:
		return DNSModeNamePreferIPv4
	case DNSModePreferIPv6:
		return DNSModeNamePreferIPv6
	case DNSModeIPv4Only:
		return DNSModeNameIPv4Only
	case DNSModeIPv6Only:
		return DNSModeNameIPv6Only
	}
	return "unknown"
}

func (m *DNSMode) UnmarshalJSON(data []byte) error {
	var s string
	if err := json.Unmarshal(data, &s); err != nil {
		return err
	}
	switch s {
	case DNSModeNamePreferIPv4:
		*m = DNSModePreferIPv4
	case DNSModeNamePreferIPv6:
		*m = DNSModePreferIPv6
	case DNSModeNameIPv4Only:
		*m = DNSModeIPv4Only
	case DNSModeNameIPv6Only:
		*m = DNSModeIPv6Only
	default:
		return E.New("invalid dns_mode: " + s)
	}
	return nil
}

func dnsClientExchange(req *dns.Msg) (resp *dns.Msg, err error) {
	runtimeStateMu.RLock()
	client, addr := dnsClient, dnsAddr
	runtimeStateMu.RUnlock()
	if client == nil {
		return nil, E.New("no dns client configured")
	}
	resp, _, err = client.Exchange(req, addr)
	return resp, err
}

func dohExchange(req *dns.Msg) (resp *dns.Msg, err error) {
	runtimeStateMu.RLock()
	addr, hc := dnsAddr, httpClient
	runtimeStateMu.RUnlock()
	if hc == nil {
		return nil, E.New("no doh client configured")
	}
	wire, err := req.Pack()
	if err != nil {
		return nil, E.WithStr("pack dns request", err)
	}
	url := addr + "?dns=" + base64.RawURLEncoding.EncodeToString(wire)
	httpReq, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return nil, E.WithStr("build http request", err)
	}
	httpReq.Header.Set("Accept", "application/dns-message")
	httpResp, err := hc.Do(httpReq)
	if err != nil {
		return nil, E.WithStr("http request", err)
	}
	defer httpResp.Body.Close()
	if httpResp.StatusCode != http.StatusOK {
		return nil, E.New("bad http status: " + httpResp.Status)
	}
	respWire, err := io.ReadAll(httpResp.Body)
	if err != nil {
		return nil, E.WithStr("read http body", err)
	}
	resp = new(dns.Msg)
	if err = resp.Unpack(respWire); err != nil {
		return nil, E.WithStr("unpack dns response", err)
	}
	return
}

func pickFirstARecord(answer []dns.RR) net.IP {
	for _, ans := range answer {
		if record, ok := ans.(*dns.A); ok {
			return record.A
		}
	}
	return nil
}

func pickFirstAAAARecord(answer []dns.RR) net.IP {
	for _, ans := range answer {
		if record, ok := ans.(*dns.AAAA); ok {
			return record.AAAA
		}
	}
	return nil
}

func doDNSResolve(domain string, mode DNSMode) (string, time.Duration, error) {
	var firstType, secondType uint16
	switch mode {
	case DNSModePreferIPv4:
		firstType, secondType = dns.TypeA, dns.TypeAAAA
	case DNSModeIPv4Only:
		firstType = dns.TypeA
	case DNSModePreferIPv6:
		firstType, secondType = dns.TypeAAAA, dns.TypeA
	case DNSModeIPv6Only:
		firstType = dns.TypeAAAA
	default:
		return "", 0, E.New("unsupported DNS resolution mode")
	}

	runtimeStateMu.RLock()
	edns0 := edns0SubnetOpt
	runtimeStateMu.RUnlock()
	query := func(qtype uint16) (*dns.Msg, error) {
		msg := new(dns.Msg)
		msg.SetQuestion(dns.Fqdn(domain), qtype)
		if edns0 != nil {
			msg.Extra = []dns.RR{edns0}
		}
		resp, err := exchangeMsg(msg)
		if err != nil {
			return nil, E.WithStr("dns exchange", err)
		}
		if resp.Rcode != dns.RcodeSuccess {
			return nil, E.New("bad rcode: " + dns.RcodeToString[resp.Rcode])
		}
		return resp, nil
	}

	resp, err := query(firstType)
	if err != nil {
		return "", 0, err
	}
	var ip net.IP
	if firstType == dns.TypeA {
		ip = pickFirstARecord(resp.Answer)
	} else {
		ip = pickFirstAAAARecord(resp.Answer)
	}
	if ip == nil && secondType != 0 {
		resp, err = query(secondType)
		if err != nil {
			return "", 0, err
		}
		if secondType == dns.TypeA {
			ip = pickFirstARecord(resp.Answer)
		} else {
			ip = pickFirstAAAARecord(resp.Answer)
		}
	}
	if ip == nil {
		return "", 0, E.New("DNS record not found")
	}
	return ip.String(), dnsAnswerTTL(resp), nil
}

func dnsModeCacheKey(domain string, mode DNSMode) string {
	return fmt.Sprintf("mode:%d:%s", mode, strings.ToLower(strings.TrimSuffix(domain, ".")))
}

func dnsResolve(domain string, mode DNSMode, cacheTTL time.Duration) (ip string, cached bool, err error) {
	key := dnsResolveCacheKey(domain, mode, cacheTTL)
	runtimeStateMu.RLock()
	cache, group := dnsResolveCache, dnsResolveGroup
	minTTL, staleTTL := dnsCacheMinTTL, dnsCacheStaleTTL
	runtimeStateMu.RUnlock()
	now := time.Now()
	if cache != nil {
		if entry, ok := cache.Get(key); ok {
			if entry.FreshTill.After(now) {
				dnsCacheMetrics.hits.Add(1)
				return entry.IP, true, nil
			}
			if entry.ExpiresAt.After(now) {
				dnsCacheMetrics.staleHits.Add(1)
				triggerDNSResolveRefresh(key, domain, mode, cacheTTL, group, cache, minTTL, staleTTL)
				return entry.IP, true, nil
			}
		}
	}

	dnsCacheMetrics.misses.Add(1)
	if group == nil {
		group = new(singleflight.Group[string, dnsResolveResult])
	}
	result, err, shared := group.Do(key, func() (dnsResolveResult, error) {
		return resolveAndCacheDNS(key, domain, mode, cacheTTL, cache, minTTL, staleTTL)
	})
	if shared {
		dnsCacheMetrics.coalesced.Add(1)
	}
	return result.IP, false, err
}

func resolveAndCacheDNS(key, domain string, mode DNSMode, policyTTL time.Duration, cache *freelru.ShardedLRU[string, dnsResolveCacheEntry], minTTL, staleTTL time.Duration) (dnsResolveResult, error) {
	ip, recordTTL, err := doDNSResolve(domain, mode)
	if err != nil {
		return dnsResolveResult{}, err
	}
	result := dnsResolveResult{IP: ip, TTL: recordTTL}
	lifetime := effectiveDNSCacheTTL(recordTTL, policyTTL, minTTL)
	if cache != nil && lifetime > 0 {
		now := time.Now()
		entry := dnsResolveCacheEntry{
			IP:        ip,
			FetchedAt: now,
			FreshTill: now.Add(lifetime),
			ExpiresAt: now.Add(lifetime + staleTTL),
		}
		cache.AddWithLifetime(key, entry, lifetime+staleTTL)
	}
	return result, nil
}

func triggerDNSResolveRefresh(key, domain string, mode DNSMode, policyTTL time.Duration, group *singleflight.Group[string, dnsResolveResult], cache *freelru.ShardedLRU[string, dnsResolveCacheEntry], minTTL, staleTTL time.Duration) {
	if group == nil {
		return
	}
	if _, loaded := dnsRefreshes.LoadOrStore("resolve:"+key, struct{}{}); loaded {
		return
	}
	go func() {
		defer dnsRefreshes.Delete("resolve:" + key)
		dnsCacheMetrics.refreshes.Add(1)
		_, err, _ := group.Do(key, func() (dnsResolveResult, error) {
			return resolveAndCacheDNS(key, domain, mode, policyTTL, cache, minTTL, staleTTL)
		})
		if err != nil {
			dnsCacheMetrics.refreshErrors.Add(1)
			newLogger("[DNS] ").Warn("stale refresh failed: ", domain, " mode=", mode.String(), ": ", err)
		}
	}()
}

// Modified from github.com/miekg/dns.Client
type antiHijackDNSClient struct {
	dns.Client
	waitTimeout, minRTT time.Duration
}

const dnsRWTimeout = 2 * time.Second

func (c *antiHijackDNSClient) readTimeout() time.Duration {
	if c.Timeout != 0 {
		return c.Timeout
	}
	if c.ReadTimeout != 0 {
		return c.ReadTimeout
	}
	return dnsRWTimeout
}

func (c *antiHijackDNSClient) writeTimeout() time.Duration {
	if c.Timeout != 0 {
		return c.Timeout
	}
	if c.WriteTimeout != 0 {
		return c.WriteTimeout
	}
	return dnsRWTimeout
}

func (c *antiHijackDNSClient) getTimeoutForRequest(timeout time.Duration) time.Duration {
	var requestTimeout time.Duration
	if c.Timeout != 0 {
		requestTimeout = c.Timeout
	} else {
		requestTimeout = timeout
	}
	if c.Dialer != nil && c.Dialer.Timeout != 0 {
		if c.Dialer.Timeout < requestTimeout {
			requestTimeout = c.Dialer.Timeout
		}
	}
	return requestTimeout
}

func (c *antiHijackDNSClient) Exchange(m *dns.Msg, address string) (r *dns.Msg, rtt time.Duration, err error) {
	co, err := c.Dial(address)
	if err != nil {
		return nil, 0, err
	}
	defer co.Close()
	return c.ExchangeWithConn(m, co)
}

func (c *antiHijackDNSClient) ExchangeWithConn(m *dns.Msg, conn *dns.Conn) (r *dns.Msg, rtt time.Duration, err error) {
	return c.ExchangeWithConnContext(context.Background(), m, conn)
}

func (c *antiHijackDNSClient) ExchangeWithConnContext(ctx context.Context, m *dns.Msg, co *dns.Conn) (r *dns.Msg, rtt time.Duration, err error) {
	opt := m.IsEdns0()
	if opt != nil && opt.UDPSize() >= dns.MinMsgSize {
		co.UDPSize = opt.UDPSize()
	}
	if opt == nil && c.UDPSize >= dns.MinMsgSize {
		co.UDPSize = c.UDPSize
	}

	t := time.Now()
	writeDeadline := t.Add(c.getTimeoutForRequest(c.writeTimeout()))
	readDeadline := t.Add(c.getTimeoutForRequest(c.readTimeout()))

	if deadline, ok := ctx.Deadline(); ok && !deadline.IsZero() {
		if deadline.Before(writeDeadline) {
			writeDeadline = deadline
		}
		if deadline.Before(readDeadline) {
			readDeadline = deadline
		}
	}
	co.SetWriteDeadline(writeDeadline)

	if c.waitTimeout != 0 {
		if waitDeadline := t.Add(c.waitTimeout); waitDeadline.Before(readDeadline) {
			readDeadline = waitDeadline
		}
	}
	co.SetReadDeadline(readDeadline)

	co.TsigSecret, co.TsigProvider = c.TsigSecret, c.TsigProvider

	if err = co.WriteMsg(m); err != nil {
		return nil, 0, err
	}

	var (
		bestR           *dns.Msg
		bestRecordCount int
		bestRTT         time.Duration
		lastErr         error
	)

	for {
		r, err = co.ReadMsg()
		curRTT := time.Since(t)

		if err != nil {
			lastErr = err
			break
		}

		if c.minRTT != 0 && curRTT < c.minRTT {
			continue
		}

		if r.Id == m.Id {
			runtimeStateMu.RLock()
			edns0 := edns0SubnetOpt
			runtimeStateMu.RUnlock()
			if c.waitTimeout <= 0 || (edns0 != nil && hasEDNS0Subnet(r)) {
				return r, curRTT, nil
			}

			recordCount := len(r.Answer) + len(r.Ns) + len(r.Extra)
			if recordCount >= bestRecordCount {
				bestR = r
				bestRecordCount = recordCount
				bestRTT = curRTT
			}
		}

		if c.waitTimeout > 0 && curRTT >= c.waitTimeout {
			break
		}
	}

	if bestR != nil {
		return bestR, bestRTT, nil
	}

	return r, time.Since(t), lastErr
}

func hasEDNS0Subnet(resp *dns.Msg) bool {
	for _, rr := range resp.Extra {
		opt, ok := rr.(*dns.OPT)
		if !ok {
			continue
		}
		for _, o := range opt.Option {
			if o.Option() == dns.EDNS0SUBNET {
				return true
			}
		}
	}
	return false
}

type doQClient struct {
	endpoint string
	server   string
	timeout  time.Duration
	mu       sync.Mutex
	conn     *quic.Conn
}

func newDoQClient(endpoint string) *doQClient {
	host, _, err := net.SplitHostPort(endpoint)
	if err != nil {
		host = endpoint
	}
	return &doQClient{
		endpoint: endpoint,
		server:   host,
		timeout:  6 * time.Second,
	}
}

func (q *doQClient) dial(ctx context.Context) (*quic.Conn, error) {
	tlsConf := &tls.Config{
		ServerName: q.server,
		NextProtos: []string{"doq"},
		MinVersion: tls.VersionTLS13,
	}
	conf := &quic.Config{HandshakeIdleTimeout: q.timeout}
	return quic.DialAddr(ctx, q.endpoint, tlsConf, conf)
}

func (q *doQClient) exchange(req *dns.Msg) (resp *dns.Msg, err error) {
	wire, err := req.Pack()
	if err != nil {
		return nil, E.WithStr("pack dns request", err)
	}

	q.mu.Lock()
	defer q.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), q.timeout)
	defer cancel()

	if q.conn == nil {
		q.conn, err = q.dial(ctx)
		if err != nil {
			return nil, E.WithStr("quic dial", err)
		}
	}

	stream, err := q.conn.OpenStreamSync(ctx)
	if err != nil {
		_ = q.conn.CloseWithError(0, "stream open failed")
		q.conn = nil
		q.conn, err = q.dial(ctx)
		if err != nil {
			return nil, E.WithStr("quic redial", err)
		}
		stream, err = q.conn.OpenStreamSync(ctx)
		if err != nil {
			return nil, E.WithStr("quic open stream", err)
		}
	}

	if _, err = stream.Write(wire); err != nil {
		_ = q.conn.CloseWithError(0, "write failed")
		q.conn = nil
		return nil, E.WithStr("quic write", err)
	}
	if err = stream.Close(); err != nil {
		return nil, E.WithStr("quic close write", err)
	}
	respWire, err := io.ReadAll(stream)
	if err != nil {
		_ = q.conn.CloseWithError(0, "read failed")
		q.conn = nil
		return nil, E.WithStr("quic read", err)
	}
	resp = new(dns.Msg)
	if err = resp.Unpack(respWire); err != nil {
		return nil, E.WithStr("unpack dns response", err)
	}
	return resp, nil
}
