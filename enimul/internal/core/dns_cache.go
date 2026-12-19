package core

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strings"
	"sync/atomic"
	"time"

	"github.com/miekg/dns"
)

const (
	defaultDNSCacheMinTTL   = 30 * time.Second
	defaultDNSCacheStaleTTL = 2 * time.Minute
)

type dnsResolveCacheEntry struct {
	IP        string
	FetchedAt time.Time
	FreshTill time.Time
	ExpiresAt time.Time
}

type dnsPacketCacheEntry struct {
	Message   *dns.Msg
	FetchedAt time.Time
	FreshTill time.Time
	ExpiresAt time.Time
}

type dnsResolveResult struct {
	IP  string
	TTL time.Duration
}

type dnsCacheCounters struct {
	hits          atomic.Uint64
	staleHits     atomic.Uint64
	misses        atomic.Uint64
	refreshes     atomic.Uint64
	refreshErrors atomic.Uint64
	coalesced     atomic.Uint64
}

var dnsCacheMetrics dnsCacheCounters

type DNSCacheStats struct {
	Hits          uint64 `json:"hits"`
	StaleHits     uint64 `json:"stale_hits"`
	Misses        uint64 `json:"misses"`
	Refreshes     uint64 `json:"refreshes"`
	RefreshErrors uint64 `json:"refresh_errors"`
	Coalesced     uint64 `json:"coalesced"`
}

func DNSCacheStatsSnapshot() DNSCacheStats {
	return DNSCacheStats{
		Hits:          dnsCacheMetrics.hits.Load(),
		StaleHits:     dnsCacheMetrics.staleHits.Load(),
		Misses:        dnsCacheMetrics.misses.Load(),
		Refreshes:     dnsCacheMetrics.refreshes.Load(),
		RefreshErrors: dnsCacheMetrics.refreshErrors.Load(),
		Coalesced:     dnsCacheMetrics.coalesced.Load(),
	}
}

func resetDNSCacheStats() {
	dnsCacheMetrics.hits.Store(0)
	dnsCacheMetrics.staleHits.Store(0)
	dnsCacheMetrics.misses.Store(0)
	dnsCacheMetrics.refreshes.Store(0)
	dnsCacheMetrics.refreshErrors.Store(0)
	dnsCacheMetrics.coalesced.Store(0)
}

func effectiveDNSCacheTTL(ttl, policyCap, minTTL time.Duration) time.Duration {
	if ttl <= 0 || policyCap == 0 {
		return 0
	}
	if policyCap > 0 && (ttl <= 0 || policyCap < ttl) {
		ttl = policyCap
	}
	if minTTL > ttl {
		ttl = minTTL
	}
	return ttl
}

func dnsAnswerTTL(resp *dns.Msg) time.Duration {
	if resp == nil || len(resp.Answer) == 0 {
		return 0
	}
	var minTTL uint32
	found := false
	for _, rr := range resp.Answer {
		if rr == nil || rr.Header() == nil {
			continue
		}
		ttl := rr.Header().Ttl
		if !found || ttl < minTTL {
			minTTL = ttl
			found = true
		}
	}
	return time.Duration(minTTL) * time.Second
}

func dnsPacketCacheKey(req *dns.Msg) (string, bool) {
	if req == nil || req.Opcode != dns.OpcodeQuery || len(req.Question) != 1 {
		return "", false
	}
	q := req.Copy()
	question := q.Question[0]
	if question.Qclass != dns.ClassINET || (question.Qtype != dns.TypeA && question.Qtype != dns.TypeAAAA) {
		return "", false
	}
	q.Id = 0
	for i := range q.Question {
		q.Question[i].Name = strings.ToLower(q.Question[i].Name)
	}
	wire, err := q.Pack()
	if err != nil {
		return "", false
	}
	sum := sha256.Sum256(wire)
	return "packet:" + hex.EncodeToString(sum[:]), true
}

func copyCachedDNSMessage(entry dnsPacketCacheEntry, request *dns.Msg, now time.Time, stale bool) *dns.Msg {
	if entry.Message == nil {
		return nil
	}
	resp := entry.Message.Copy()
	if request != nil {
		resp.Id = request.Id
		resp.Question = append(resp.Question[:0], request.Question...)
	}
	elapsed := uint32(0)
	if now.After(entry.FetchedAt) {
		elapsed = uint32(now.Sub(entry.FetchedAt) / time.Second)
	}
	remainingFresh := uint32(0)
	if entry.FreshTill.After(now) {
		remainingFresh = uint32(entry.FreshTill.Sub(now) / time.Second)
	}
	for _, section := range [][]dns.RR{resp.Answer, resp.Ns, resp.Extra} {
		for _, rr := range section {
			header := rr.Header()
			if header == nil || header.Rrtype == dns.TypeOPT {
				continue
			}
			if stale {
				header.Ttl = 0
				continue
			}
			remaining := uint32(0)
			if header.Ttl > elapsed {
				remaining = header.Ttl - elapsed
			}
			if remaining < remainingFresh {
				remaining = remainingFresh
			}
			header.Ttl = remaining
		}
	}
	return resp
}

func dnsResolveCacheKey(domain string, mode DNSMode, policyTTL time.Duration) string {
	return fmt.Sprintf("%s:ttl:%d", dnsModeCacheKey(domain, mode), int64(policyTTL))
}
