package core

import (
	"encoding/json"
	"net"
	"sync"
	"sync/atomic"
	"time"
)

type sessionStatsState struct {
	down           atomic.Uint64
	up             atomic.Uint64
	blocked        atomic.Uint64
	tcpConns       atomic.Uint64
	udpConns       atomic.Uint64
	activeTCPConns atomic.Int64
	activeUDPConns atomic.Int64
	started        atomic.Int64
}

var sessionStats sessionStatsState

type StatsSnapshot struct {
	Down                  uint64 `json:"down"`
	Up                    uint64 `json:"up"`
	Blocked               uint64 `json:"blocked"`
	TCPConns              uint64 `json:"tcp_conns"`
	UDPConns              uint64 `json:"udp_conns"`
	ActiveTCPConns        int64  `json:"active_tcp_conns"`
	ActiveUDPConns        int64  `json:"active_udp_conns"`
	UptimeMs              int64  `json:"uptime_ms"`
	DNSCacheHits          uint64 `json:"dns_cache_hits"`
	DNSCacheStale         uint64 `json:"dns_cache_stale_hits"`
	DNSCacheMiss          uint64 `json:"dns_cache_misses"`
	DNSCacheRefreshes     uint64 `json:"dns_cache_refreshes"`
	DNSCacheRefreshErrors uint64 `json:"dns_cache_refresh_errors"`
	DNSCacheCoalesced     uint64 `json:"dns_cache_coalesced"`
}

func ResetStats() {
	sessionStats.down.Store(0)
	sessionStats.up.Store(0)
	sessionStats.blocked.Store(0)
	sessionStats.tcpConns.Store(0)
	sessionStats.udpConns.Store(0)
	resetDNSCacheStats()
	sessionStats.started.Store(time.Now().UnixMilli())
}

func AddRxBytes(n int) {
	if n > 0 {
		sessionStats.down.Add(uint64(n))
	}
}

func AddTxBytes(n int) {
	if n > 0 {
		sessionStats.up.Add(uint64(n))
	}
}

func AddBlockedConn() {
	sessionStats.blocked.Add(1)
}

func IncTCPConn() {
	sessionStats.tcpConns.Add(1)
}

func IncUDPConn() {
	sessionStats.udpConns.Add(1)
}

func SnapshotStats() StatsSnapshot {
	started := sessionStats.started.Load()
	uptime := int64(0)
	if started > 0 {
		uptime = time.Now().UnixMilli() - started
	}
	dnsCache := DNSCacheStatsSnapshot()
	return StatsSnapshot{
		Down:                  sessionStats.down.Load(),
		Up:                    sessionStats.up.Load(),
		Blocked:               sessionStats.blocked.Load(),
		TCPConns:              sessionStats.tcpConns.Load(),
		UDPConns:              sessionStats.udpConns.Load(),
		ActiveTCPConns:        sessionStats.activeTCPConns.Load(),
		ActiveUDPConns:        sessionStats.activeUDPConns.Load(),
		UptimeMs:              uptime,
		DNSCacheHits:          dnsCache.Hits,
		DNSCacheStale:         dnsCache.StaleHits,
		DNSCacheMiss:          dnsCache.Misses,
		DNSCacheRefreshes:     dnsCache.Refreshes,
		DNSCacheRefreshErrors: dnsCache.RefreshErrors,
		DNSCacheCoalesced:     dnsCache.Coalesced,
	}
}

func (s StatsSnapshot) JSON() string {
	data, err := json.Marshal(s)
	if err != nil {
		return "{}"
	}
	return string(data)
}

type sessionConn struct {
	net.Conn
	closeOnce sync.Once
}

func (c *sessionConn) Close() error {
	err := c.Conn.Close()
	c.closeOnce.Do(func() { sessionStats.activeTCPConns.Add(-1) })
	return err
}

func (c *sessionConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	AddRxBytes(n)
	return n, err
}

func (c *sessionConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	AddTxBytes(n)
	return n, err
}

func NewSessionConn(conn net.Conn) net.Conn {
	sessionStats.activeTCPConns.Add(1)
	return &sessionConn{Conn: conn}
}

type sessionPacketConn struct {
	net.PacketConn
	closeOnce sync.Once
}

func (c *sessionPacketConn) Close() error {
	err := c.PacketConn.Close()
	c.closeOnce.Do(func() { sessionStats.activeUDPConns.Add(-1) })
	return err
}

func (c *sessionPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, addr, err := c.PacketConn.ReadFrom(p)
	AddRxBytes(n)
	return n, addr, err
}

func (c *sessionPacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	n, err := c.PacketConn.WriteTo(p, addr)
	AddTxBytes(n)
	return n, err
}

func NewSessionPacketConn(pc net.PacketConn) net.PacketConn {
	sessionStats.activeUDPConns.Add(1)
	return &sessionPacketConn{PacketConn: pc}
}
