package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
)

// Learned egress escalation.
//
// Destinations that fail at dial time (SYN refused/timed out: IP-level
// blocking) or mid-transfer (injected reset) are remembered at an
// escalated egress level and the ladder direct -> NAT64 -> WARP is
// climbed within the flow. Evidence is kept under two keys: the
// target IP (stage-1 evidence generalizes across domains sharing an
// IP) and the recovered domain (stage-2/3 evidence is per-domain).
// Levels decay on accumulated wins — downgrade probes are hedged
// (light path raced against the remembered egress, first success
// wins) so probing never surfaces as a user-visible failure.
// Entries expire after 24h idle and persist across restarts in the
// working dir (exit_learn.json); they are learning, not config, and
// never override explicit policy (block / warp mode win first).
type exitLevel int

const (
	levelDirect exitLevel = iota
	levelNAT64
	levelWarp
)

const (
	learnExpiry   = 24 * time.Hour
	learnProbeAge = 5 * time.Minute
	learnFileName = "exit_learn.json"
)

type learnEntry struct {
	Level      exitLevel `json:"level"`
	FailStreak int       `json:"fail_streak"`
	SuccStreak int       `json:"succ_streak"`
	UpdatedAt  int64     `json:"updated_at"` // unix seconds
}

var learnState = struct {
	sync.Mutex
	loaded  bool
	entries map[string]learnEntry
}{entries: make(map[string]learnEntry)}

// learnKeysOf derives the evidence keys for a plan. The IP key is
// only meaningful for a real (non-fake, non-synthesized) target.
func learnKeysOf(plan lumine.DialPlan) (domainKey, ipKey string) {
	domainKey = plan.RecoveredDomain
	ipKey = plan.TargetHost
	if len(plan.NAT64Prefixes) > 0 {
		ipKey = "" // TargetHost is a synthesized address here
	}
	if ipKey != "" && (net.ParseIP(ipKey) == nil || lumine.IsFakeIP(ipKey)) {
		ipKey = ""
	}
	return domainKey, ipKey
}

func learnLoadLocked() {
	if learnState.loaded {
		return
	}
	learnState.loaded = true
	dir := getWorkingDir()
	if dir == "" {
		return
	}
	data, err := os.ReadFile(filepath.Join(dir, learnFileName))
	if err != nil {
		return
	}
	var saved map[string]learnEntry
	if json.Unmarshal(data, &saved) == nil {
		now := time.Now()
		for k, e := range saved {
			if now.Sub(time.Unix(e.UpdatedAt, 0)) <= learnExpiry {
				learnState.entries[k] = e
			}
		}
	}
}

func learnSaveLocked() {
	dir := getWorkingDir()
	if dir == "" {
		return
	}
	data, err := json.Marshal(learnState.entries)
	if err != nil {
		return
	}
	tmp := filepath.Join(dir, learnFileName+".tmp")
	if os.WriteFile(tmp, data, 0o644) == nil {
		_ = os.Rename(tmp, filepath.Join(dir, learnFileName))
	}
}

func learnEntryLocked(key string) (learnEntry, bool) {
	if key == "" {
		return learnEntry{}, false
	}
	e, ok := learnState.entries[key]
	if !ok {
		return learnEntry{}, false
	}
	if time.Since(time.Unix(e.UpdatedAt, 0)) > learnExpiry {
		delete(learnState.entries, key)
		return learnEntry{}, false
	}
	return e, true
}

// learnedLevel returns the effective escalation level for a flow and
// whether a hedged downgrade probe is due (the entry providing the
// level has not been refreshed by a failure recently).
func learnedLevel(domainKey, ipKey string) (exitLevel, bool) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	best := levelDirect
	probeDue := false
	for _, key := range []string{domainKey, ipKey} {
		e, ok := learnEntryLocked(key)
		if !ok {
			continue
		}
		if e.Level > best {
			best = e.Level
			probeDue = time.Since(time.Unix(e.UpdatedAt, 0)) > learnProbeAge
		}
	}
	return best, probeDue
}

func learnedLevelForPlan(plan lumine.DialPlan) exitLevel {
	d, i := learnKeysOf(plan)
	lvl, _ := learnedLevel(d, i)
	return lvl
}

func recordStrongFail(domainKey, ipKey string) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	now := time.Now().Unix()
	for _, key := range []string{domainKey, ipKey} {
		if key == "" {
			continue
		}
		e, ok := learnState.entries[key]
		if !ok || time.Since(time.Unix(e.UpdatedAt, 0)) > learnExpiry {
			e = learnEntry{}
		}
		if e.Level < levelWarp {
			e.Level++
		}
		e.FailStreak = 0
		e.SuccStreak = 0
		e.UpdatedAt = now
		learnState.entries[key] = e
		mainLogger.Info("Learned egress level ", int(e.Level), " for ", key)
	}
	learnSaveLocked()
}

func recordWeakFail(domainKey string) {
	if domainKey == "" {
		return
	}
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	e, ok := learnState.entries[domainKey]
	if !ok || time.Since(time.Unix(e.UpdatedAt, 0)) > learnExpiry {
		e = learnEntry{}
	}
	e.FailStreak++
	if e.FailStreak >= 2 {
		if e.Level < levelWarp {
			e.Level++
		}
		e.FailStreak = 0
		e.SuccStreak = 0
		mainLogger.Info("Learned egress level ", int(e.Level), " for ", domainKey, " (repeated resets)")
	}
	e.UpdatedAt = time.Now().Unix()
	learnState.entries[domainKey] = e
	learnSaveLocked()
}

func recordWin(domainKey, ipKey string, used exitLevel) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	changed := false
	for _, key := range []string{domainKey, ipKey} {
		e, ok := learnEntryLocked(key)
		if !ok {
			continue
		}
		switch {
		case used < e.Level:
			e.Level = used
			e.SuccStreak = 1
		case used == e.Level:
			e.SuccStreak++
			if e.SuccStreak >= 3 && e.Level > levelDirect {
				e.Level--
				e.SuccStreak = 0
			}
		default: // used > e.Level: succeeded above the remembered level
			e.Level = used
			e.SuccStreak = 1
		}
		e.UpdatedAt = time.Now().Unix()
		learnState.entries[key] = e
		changed = true
	}
	if changed {
		learnSaveLocked()
	}
}

// isDialBlockError classifies stage-1 (dial-time) blocking evidence:
// the peer/socket refused or never answered, as opposed to local
// errors (bad address, canceled context) that retrying elsewhere
// cannot fix.
func isDialBlockError(err error) bool {
	if errors.Is(err, syscall.ECONNREFUSED) || errors.Is(err, syscall.ETIMEDOUT) ||
		errors.Is(err, syscall.EHOSTUNREACH) || errors.Is(err, syscall.ENETUNREACH) {
		return true
	}
	s := err.Error()
	return strings.Contains(s, "connection refused") || strings.Contains(s, "i/o timeout") ||
		strings.Contains(s, "network is unreachable") || strings.Contains(s, "no route to host")
}

type dialResult struct {
	conn net.Conn
	addr string
	via  string
	err  error
}

type dialFunc func(ctx context.Context) (net.Conn, string, error)

// raceTwoDials runs light and heavy dials concurrently and returns
// the first success (hedged probing: the loser is canceled/closed
// without surfacing). First error does not lose the race.
func raceTwoDials(parent context.Context, light, heavy dialFunc) (net.Conn, string, string, error) {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	ch := make(chan dialResult, 2)
	launch := func(f dialFunc, via string) {
		go func() {
			conn, addr, err := f(ctx)
			if err == nil && ctx.Err() != nil {
				_ = conn.Close()
				return
			}
			ch <- dialResult{conn: conn, addr: addr, via: via, err: err}
		}()
	}
	launch(light, "light")
	launch(heavy, "heavy")
	var lastErr error
	for i := 0; i < 2; i++ {
		r := <-ch
		if r.err == nil {
			return r.conn, r.addr, r.via, nil
		}
		lastErr = r.err
	}
	return nil, "", "", lastErr
}
