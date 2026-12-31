package core

import (
	"encoding/json"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/lzpls/enimul/internal/log"
)

type sessionStatsState struct {
	down     atomic.Uint64
	up       atomic.Uint64
	blocked  atomic.Uint64
	tcpConns atomic.Uint64
	udpConns atomic.Uint64
	// Live gauges: incremented when a session conn is wrapped,
	// decremented once when it is closed, floored at zero —
	// ResetStats zeroes them at core (re)start while the previous
	// engine's conns may still close asynchronously afterwards,
	// which used to drive the gauge negative.
	tcpActive atomic.Int64
	udpActive atomic.Int64
	started   atomic.Int64
}

var sessionStats sessionStatsState

type StatsSnapshot struct {
	Down                  uint64 `json:"down"`
	Up                    uint64 `json:"up"`
	Blocked               uint64 `json:"blocked"`
	TCPConns              uint64 `json:"tcp_conns"`
	UDPConns              uint64 `json:"udp_conns"`
	TCPActive             int64  `json:"tcp_active"`
	UDPActive             int64  `json:"udp_active"`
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
	sessionStats.tcpActive.Store(0)
	sessionStats.udpActive.Store(0)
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
		TCPActive:             clampNonNegative(sessionStats.tcpActive.Load()),
		UDPActive:             clampNonNegative(sessionStats.udpActive.Load()),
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
	// errLog, when set, records the first mid-transfer transport
	// error (e.g. a reset injected after the dial succeeded) into
	// the session log, where the in-app log search can find it.
	// The tun2socks copy loop otherwise swallows these at DEBUG
	// into a diagnostic file the log screen never reads.
	errLog    log.Logger
	target    string
	errLogged atomic.Bool
	onErr     func(error)
	onWin     func()
	winLogged atomic.Bool
	closeOnce sync.Once
}

// Close decrements the live-TCP gauge exactly once; tun2socks may
// close through several paths.
func decActiveGauge(g *atomic.Int64) {
	for {
		v := g.Load()
		if v <= 0 {
			return
		}
		if g.CompareAndSwap(v, v-1) {
			return
		}
	}
}

func clampNonNegative(v int64) int64 {
	if v < 0 {
		return 0
	}
	return v
}

func (c *sessionConn) Close() error {
	err := c.Conn.Close()
	c.closeOnce.Do(func() { decActiveGauge(&sessionStats.tcpActive) })
	return err
}

func wrapSessionConn(c *sessionConn) net.Conn {
	sessionStats.tcpActive.Add(1)
	return c
}

func (c *sessionConn) noteErr(op string, err error) {
	if c.errLog == nil || err == nil || errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed) {
		return
	}
	if strings.Contains(err.Error(), "use of closed network connection") {
		return
	}
	if c.errLogged.CompareAndSwap(false, true) {
		c.errLog.Error("Connection lost during transfer: ", c.target, " ", op, ": ", err)
		if c.onErr != nil {
			c.onErr(err)
		}
	}
}

func (c *sessionConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	AddRxBytes(n)
	if n > 0 && c.onWin != nil && c.winLogged.CompareAndSwap(false, true) {
		// First response bytes: the full path (dial, handshake,
		// first record) works at the level this conn used.
		c.onWin()
	}
	c.noteErr("read", err)
	return n, err
}

func (c *sessionConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	AddTxBytes(n)
	c.noteErr("write", err)
	return n, err
}

func NewSessionConn(conn net.Conn) net.Conn {
	return wrapSessionConn(&sessionConn{Conn: conn})
}

// NewSessionConnLogged is NewSessionConn plus one-time mid-transfer
// error logging under the given session logger.
func NewSessionConnLogged(conn net.Conn, logger log.Logger, target string) net.Conn {
	return wrapSessionConn(&sessionConn{Conn: conn, errLog: logger, target: target})
}

// NewSessionConnLoggedOnErr additionally invokes onErr with the first
// mid-transfer transport error (after it has been logged), letting
// the caller learn from it (e.g. record a route affinity).
func NewSessionConnLoggedOnErr(conn net.Conn, logger log.Logger, target string, onErr func(error)) net.Conn {
	return wrapSessionConn(&sessionConn{Conn: conn, errLog: logger, target: target, onErr: onErr})
}

// NewSessionConnFull is NewSessionConnLoggedOnErr plus onWin, invoked
// once with no arguments when the first response bytes arrive.
func NewSessionConnFull(conn net.Conn, logger log.Logger, target string, onErr func(error), onWin func()) net.Conn {
	return wrapSessionConn(&sessionConn{Conn: conn, errLog: logger, target: target, onErr: onErr, onWin: onWin})
}

type sessionPacketConn struct {
	net.PacketConn
	closeOnce sync.Once
}

// Close decrements the live-UDP gauge exactly once.
func (c *sessionPacketConn) Close() error {
	err := c.PacketConn.Close()
	c.closeOnce.Do(func() { decActiveGauge(&sessionStats.udpActive) })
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
	sessionStats.udpActive.Add(1)
	return &sessionPacketConn{PacketConn: pc}
}
