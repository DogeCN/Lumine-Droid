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

// Learned egress escalation (network layer).
//
// Destinations that fail at dial time (SYN refused/timed out:
// IP-level blocking) or mid-transfer (injected reset) are remembered
// at an escalated egress level; the ladder direct -> NAT64 -> WARP
// is climbed within the flow. Evidence is kept under two keys: the
// target IP (stage-1 evidence generalizes across domains sharing an
// IP) and the recovered domain (stage-2/3 evidence is per-domain).
// Fragmentation mode can also shift (tls-rf -> ttl-d) per domain on
// repeated pre-response resets; wins shift it back.
//
// Time here is connection time, not wall clock: expiry counts flows
// (learnMaxSeq) and downgrade probes become due after a few flows
// actually used the entry, so a day of learning survives a night in
// a pocket untouched. Entries persist across restarts in the
// working dir (exit_learn.json). Learning only fills in where no
// user rule matched (plan.RuleMatched): a matched rule ends the
// discussion, including its explicit NAT64 marks.
type exitLevel int

const (
	levelDirect exitLevel = iota
	levelNAT64
	levelWarp
)

const (
	learnMaxSeq   = 100_000 // flows of silence before an entry expires
	learnWallMax  = 30 * 24 * time.Hour
	learnProbeAge = 3 // same-key flows before a hedged probe is due
	learnFileName = "exit_learn.json"
)

type learnEntry struct {
	Level      exitLevel `json:"level"`
	FailStreak int       `json:"fail_streak"`
	SuccStreak int       `json:"succ_streak"`
	ModeShift  bool      `json:"mode_shift"`
	ModeFail   int       `json:"mode_fail"`
	ModeWins   int       `json:"mode_wins"`
	Uses       int       `json:"uses"`
	// ProbeUses counts flows since the last probe/refresh; Uses is
	// cumulative for display. Kept separate so the monitor counter
	// never visibly resets.
	ProbeUses int `json:"probe_uses,omitempty"`
	Seq        int64     `json:"seq"`
	UpdatedAt  int64     `json:"updated_at"` // unix seconds (legacy backstop)
	// LastStrongAt gates recordStrongFail: parallel flows to the
	// same target failing together are one outage, not independent
	// evidence — without the cooldown two concurrent flows jump
	// DIRECT->WARP in 200ms.
	LastStrongAt int64 `json:"last_strong_at,omitempty"`
}

var learnState = struct {
	sync.Mutex
	loaded  bool
	seq     int64
	entries map[string]learnEntry
	// graceUntilUnix is set by learnEngineStarted at every engine
	// start: fails recorded in the first seconds are mostly local
	// startup congestion (DNS bootstrap, WARP not yet ready), and
	// learning from them pins healthy destinations to the wrong
	// egress within seconds of boot.
	graceUntilUnix int64
}{entries: make(map[string]learnEntry)}

// learnEngineStarted opens the post-start grace window during
// which failure evidence is not recorded. Wins still record.
func learnEngineStarted() {
	learnState.Lock()
	defer learnState.Unlock()
	learnState.graceUntilUnix = time.Now().Add(15 * time.Second).Unix()
}

func learnInGraceLocked() bool {
	return learnState.graceUntilUnix > 0 && time.Now().Unix() < learnState.graceUntilUnix
}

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

func learnExpiredLocked(e learnEntry) bool {
	if e.Seq > 0 {
		return learnState.seq-e.Seq > learnMaxSeq
	}
	return time.Since(time.Unix(e.UpdatedAt, 0)) > learnWallMax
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
		for k, e := range saved {
			if !learnExpiredLocked(e) {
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

func learnGetOrCreateLocked(key string) (learnEntry, bool) {
	e, ok := learnState.entries[key]
	if ok && learnExpiredLocked(e) {
		delete(learnState.entries, key)
		ok = false
	}
	return e, ok
}

// learnTouch registers one real TCP flow against the keys and
// returns the effective level plus whether a hedged downgrade probe
// is due (this entry has served a few flows since it was last
// refreshed by a failure).
func learnTouch(domainKey, ipKey string) (exitLevel, bool) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	learnState.seq++
	best := levelDirect
	probeDue := false
	for _, key := range []string{domainKey, ipKey} {
		if key == "" {
			continue
		}
		e, ok := learnGetOrCreateLocked(key)
		if !ok {
			continue
		}
		e.Uses++
		e.ProbeUses++
		if e.Level > best {
			best = e.Level
			probeDue = e.ProbeUses >= learnProbeAge
			if probeDue {
				e.ProbeUses = 0
			}
		}
		learnState.entries[key] = e
	}
	return best, probeDue
}

// LearnedEntryExport is the JSON shape consumed by the Android
// learning-monitor screen (mobile.GetLearnedEntries). Level uses
// the internal ladder: 0=direct, 1=NAT64, 2=WARP.
type LearnedEntryExport struct {
	Key        string `json:"key"`
	Level      int    `json:"level"`
	FailStreak int    `json:"fail_streak"`
	SuccStreak int    `json:"succ_streak"`
	ModeShift  bool   `json:"mode_shift"`
	Uses       int    `json:"uses"`
	UpdatedAt  int64  `json:"updated_at"`
}

// LearnedEntriesSnapshot copies the current learning table for
// display. Expired entries are included; the UI decides what to
// show. Keys are domains and/or target IPs (the two evidence keys).
func LearnedEntriesSnapshot() []LearnedEntryExport {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	out := make([]LearnedEntryExport, 0, len(learnState.entries))
	for key, e := range learnState.entries {
		out = append(out, LearnedEntryExport{
			Key:        key,
			Level:      int(e.Level),
			FailStreak: e.FailStreak,
			SuccStreak: e.SuccStreak,
			ModeShift:  e.ModeShift,
			Uses:       e.Uses,
			UpdatedAt:  e.UpdatedAt,
		})
	}
	return out
}

// learnedLevel is the read-only variant for UDP paths (no counting).
func learnedLevel(domainKey, ipKey string) (exitLevel, bool) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	best := levelDirect
	for _, key := range []string{domainKey, ipKey} {
		if e, ok := learnGetOrCreateLocked(key); ok && e.Level > best {
			best = e.Level
		}
	}
	return best, false
}

func learnedLevelForPlan(plan lumine.DialPlan) exitLevel {
	d, i := learnKeysOf(plan)
	lvl, _ := learnedLevel(d, i)
	return lvl
}

func learnTouchEntryLocked(key string) learnEntry {
	e, ok := learnGetOrCreateLocked(key)
	if !ok {
		e = learnEntry{}
	}
	e.Seq = learnState.seq
	e.UpdatedAt = time.Now().Unix()
	return e
}

func recordStrongFail(domainKey, ipKey string) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	if learnInGraceLocked() {
		return
	}
	now := time.Now().Unix()
	for _, key := range []string{domainKey, ipKey} {
		if key == "" {
			continue
		}
		e := learnTouchEntryLocked(key)
		if e.LastStrongAt > 0 && now-e.LastStrongAt < 3 {
			continue
		}
		e.LastStrongAt = now
		if e.Level < levelWarp {
			e.Level++
		}
		e.FailStreak = 0
		e.SuccStreak = 0
		e.ProbeUses = 0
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
	if learnInGraceLocked() {
		return
	}
	e := learnTouchEntryLocked(domainKey)
	e.FailStreak++
	if e.FailStreak >= 2 {
		if e.Level < levelWarp {
			e.Level++
		}
		e.FailStreak = 0
		e.SuccStreak = 0
		e.ProbeUses = 0
		mainLogger.Info("Learned egress level ", int(e.Level), " for ", domainKey, " (repeated resets)")
	}
	learnState.entries[domainKey] = e
	learnSaveLocked()
}

func recordWin(domainKey, ipKey string, used exitLevel) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	changed := false
	for _, key := range []string{domainKey, ipKey} {
		if key == "" {
			continue
		}
		e, ok := learnGetOrCreateLocked(key)
		if !ok {
			continue
		}
		switch {
		case used < e.Level:
			e.Level = used
			e.SuccStreak = 1
			e.ProbeUses = 0
		case used == e.Level:
			e.SuccStreak++
			if e.SuccStreak >= 3 && e.Level > levelDirect {
				e.Level--
				e.SuccStreak = 0
				e.ProbeUses = 0
			}
		default: // used > e.Level: succeeded above the remembered level
			e.Level = used
			e.SuccStreak = 1
			e.ProbeUses = 0
		}
		e.Seq = learnState.seq
		e.UpdatedAt = time.Now().Unix()
		learnState.entries[key] = e
		changed = true
	}
	if changed {
		learnSaveLocked()
	}
}

// modeShifted reports whether fragmentation for this domain should
// shift from the default (tls-rf) to ttl-d based on repeated
// pre-response resets.
func modeShifted(domainKey string) bool {
	if domainKey == "" {
		return false
	}
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	e, ok := learnGetOrCreateLocked(domainKey)
	return ok && e.ModeShift
}

func recordModeFail(domainKey string) {
	if domainKey == "" {
		return
	}
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	if learnInGraceLocked() {
		return
	}
	e := learnTouchEntryLocked(domainKey)
	e.ModeFail++
	if e.ModeFail >= 2 && !e.ModeShift {
		e.ModeShift = true
		e.ModeFail = 0
		e.ModeWins = 0
		mainLogger.Info("Learned fragmentation shift (ttl-d) for ", domainKey)
	}
	learnState.entries[domainKey] = e
	learnSaveLocked()
}

func recordModeWin(domainKey string) {
	if domainKey == "" {
		return
	}
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	e, ok := learnGetOrCreateLocked(domainKey)
	if !ok {
		return
	}
	if e.ModeShift {
		e.ModeWins++
		if e.ModeWins >= 5 {
			e.ModeShift = false
			e.ModeWins = 0
			e.ModeFail = 0
			mainLogger.Info("Fragmentation shift decayed for ", domainKey)
		}
	} else {
		e.ModeFail = 0
	}
	e.Seq = learnState.seq
	learnState.entries[domainKey] = e
	learnSaveLocked()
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
