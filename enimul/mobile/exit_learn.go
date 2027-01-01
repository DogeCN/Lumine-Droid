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
	learnMaxSeq      = 100_000 // flows of silence before an entry expires
	learnWallMax     = 30 * 24 * time.Hour
	learnProbeAge    = 3 // same-key successful responses before a hedged probe is due
	learnGracePeriod = 15 * time.Second
	learnFileName    = "exit_learn.json"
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
	ProbeUses int   `json:"probe_uses,omitempty"`
	Seq       int64 `json:"seq"`
	UpdatedAt int64 `json:"updated_at"` // unix seconds (legacy backstop)
	// LastStrongAt gates recordStrongFail: parallel flows to the
	// same target failing together are one outage, not independent
	// evidence — without the cooldown two concurrent flows jump
	// DIRECT->WARP in 200ms.
	LastStrongAt int64 `json:"last_strong_at,omitempty"`
}

// maxLearnLevel is the highest rung the ladder may use: WARP only while the
// global WARP switch is on. Entries learned while it was on stay in the table
// (and come back when it is switched on again) but are clamped at decision
// time.
func maxLearnLevel() exitLevel {
	if lumine.WarpEnabled() {
		return levelWarp
	}
	return levelNAT64
}

func clampLearnLevel(l exitLevel) exitLevel {
	if m := maxLearnLevel(); l > m {
		return m
	}
	return l
}

var learnState = struct {
	sync.Mutex
	loaded  bool
	seq     int64
	entries map[string]learnEntry
	// graceUntilUnix is set by learnEngineStarted at every engine
	// start and network change. During this window no learning state
	// may evolve: startup congestion and network-switch jitter are not
	// destination evidence. This includes wins, uses, mode decay, and
	// failure records, not just the failure paths.
	graceUntilUnix int64
}{entries: make(map[string]learnEntry)}

// learnEngineStarted opens a post-start/network-change grace window
// during which every learning write is ignored.
func learnEngineStarted() {
	learnState.Lock()
	defer learnState.Unlock()
	learnState.graceUntilUnix = time.Now().Add(learnGracePeriod).Unix()
}

func learnInGraceLocked() bool {
	return learnState.graceUntilUnix > 0 && time.Now().Unix() < learnState.graceUntilUnix
}

// learnKeyNoise reports keys which cannot provide useful egress
// evidence. In addition to private addresses, include loopback,
// link-local, unspecified, multicast, and carrier-grade-NAT space;
// these are local/LAN or translation noise rather than Internet
// destinations. Domain noise is limited to conventional local suffixes.
func learnKeyNoise(key string) bool {
	key = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(key)), ".")
	if key == "" {
		return true
	}
	for _, suffix := range []string{".localhost", ".local", ".internal", ".intranet", ".lan", ".home", ".corp"} {
		if key == strings.TrimPrefix(suffix, ".") || strings.HasSuffix(key, suffix) {
			return true
		}
	}
	ip := net.ParseIP(key)
	if ip == nil {
		return false
	}
	if v4 := ip.To4(); v4 != nil {
		ip = v4
		// 100.64.0.0/10 is shared/CGNAT space, not a public egress
		// destination and especially noisy during network changes.
		if v4[0] == 100 && v4[1] >= 64 && v4[1] <= 127 {
			return true
		}
	}
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() ||
		ip.IsLinkLocalMulticast() || ip.IsUnspecified() || ip.IsMulticast()
}

func learnKeysNoise(domainKey, ipKey string) bool {
	return (domainKey == "" && ipKey == "") ||
		(domainKey != "" && learnKeyNoise(domainKey)) ||
		(ipKey != "" && learnKeyNoise(ipKey))
}

// learnFlowNoise filters local/LAN flows before either reading or
// writing learning state. Fake IPs are not themselves noise; their
// recovered domain and resolved target are checked through the keys.
func learnFlowNoise(plan lumine.DialPlan) bool {
	if plan.OriginHost != "" && !lumine.IsFakeIP(plan.OriginHost) && learnKeyNoise(plan.OriginHost) {
		// Fake IPv6 ranges are ULA/private by design; only the recovered
		// domain and real target below determine whether this is noise.
		return true
	}
	domainKey, ipKey := learnKeysOf(plan)
	if domainKey != "" && learnKeyNoise(domainKey) {
		return true
	}
	if ipKey != "" && learnKeyNoise(ipKey) {
		return true
	}
	return domainKey == "" && ipKey == ""
}

// learnKeysOf derives the evidence keys for a plan. The IP key is
// only meaningful for a real (non-fake, non-synthesized) target.
func learnKeysOf(plan lumine.DialPlan) (domainKey, ipKey string) {
	domainKey = plan.RecoveredDomain
	if domainKey == "" && net.ParseIP(plan.OriginHost) == nil {
		// SOCKS/HTTP callers do not necessarily use fake IPs. Keep the
		// original name as the domain evidence key in that case too.
		domainKey = plan.OriginHost
	}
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
	// Defense in depth: no caller may persist a learning mutation while
	// the startup/network-change grace window is active.
	if learnInGraceLocked() {
		return
	}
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

// learnLookupLocked is the read-only form of learnGetOrCreateLocked.
// Expiry makes an entry ineligible, but a read must not delete or
// otherwise evolve learning state (especially during grace).
func learnLookupLocked(key string) (learnEntry, bool) {
	e, ok := learnState.entries[key]
	if ok && learnExpiredLocked(e) {
		return learnEntry{}, false
	}
	return e, ok
}

// learnDecisionLocked reads the effective level and whether the next
// flow should hedged-probe. It deliberately does not increment Uses,
// ProbeUses, seq, or timestamps: dialing is not a successful use.
func learnDecisionLocked(domainKey, ipKey string) (exitLevel, bool) {
	best := levelDirect
	probeDue := false
	for _, key := range []string{domainKey, ipKey} {
		if key == "" || learnKeyNoise(key) {
			continue
		}
		e, ok := learnLookupLocked(key)
		if !ok || clampLearnLevel(e.Level) <= best {
			continue
		}
		best = clampLearnLevel(e.Level)
		// learnTouch increments after the first response. A probe on
		// the third flow therefore starts with two prior responses.
		probeDue = e.ProbeUses >= learnProbeAge-1
	}
	return best, probeDue
}

// learnDecision is the dial-time, read-only counterpart of learnTouch.
func learnDecision(domainKey, ipKey string) (exitLevel, bool) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	return learnDecisionLocked(domainKey, ipKey)
}

// learnTouch registers one real TCP flow only after its first response
// bytes arrive. It returns the effective level and whether this response
// completed a hedged-probe cycle. In particular, callers must not use
// this function at dial time: a dial, handshake, or timeout is not a win.
func learnTouch(domainKey, ipKey string) (exitLevel, bool) {
	learnState.Lock()
	defer learnState.Unlock()
	if learnInGraceLocked() || learnKeysNoise(domainKey, ipKey) {
		learnLoadLocked()
		return learnDecisionLocked(domainKey, ipKey)
	}
	best, probeDue, changed := learnTouchLocked(domainKey, ipKey)
	if changed {
		learnSaveLocked()
	}
	return best, probeDue
}

// learnTouchLocked applies the response-side counters. The caller holds
// learnState and has already checked grace/noise; saving is left to the
// enclosing transaction so a response cannot be only partially recorded.
func learnTouchLocked(domainKey, ipKey string) (exitLevel, bool, bool) {
	learnLoadLocked()
	learnState.seq++
	best := levelDirect
	probeDue := false
	changed := false
	now := time.Now().Unix()
	for _, key := range []string{domainKey, ipKey} {
		if key == "" || learnKeyNoise(key) {
			continue
		}
		e, ok := learnGetOrCreateLocked(key)
		if !ok {
			continue
		}
		e.Uses++
		e.ProbeUses++
		if clampLearnLevel(e.Level) > best {
			best = clampLearnLevel(e.Level)
			if e.ProbeUses >= learnProbeAge {
				probeDue = true
				e.ProbeUses = 0
			}
		}
		e.Seq = learnState.seq
		e.UpdatedAt = now
		learnState.entries[key] = e
		changed = true
	}
	return best, probeDue, changed
}

// recordResponse atomically records the first-response use, egress win,
// and fragmentation win. In particular, if the response arrives during
// grace, none of these three writes can leak through after the window.
func recordResponse(domainKey, ipKey string, used exitLevel) {
	learnState.Lock()
	defer learnState.Unlock()
	if learnInGraceLocked() || learnKeysNoise(domainKey, ipKey) {
		return
	}
	_, _, touchChanged := learnTouchLocked(domainKey, ipKey)
	winChanged := recordWinLocked(domainKey, ipKey, used)
	modeChanged := recordModeWinLocked(domainKey)
	if touchChanged || winChanged || modeChanged {
		learnSaveLocked()
	}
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

// ClearLearnedEntries forgets everything learned about exits (the learned
// table, in memory and on disk) and returns how many entries were dropped.
// Flows that already dialed keep their egress; the next flow to each
// destination starts from the plain plan again. It works regardless of the
// post-start grace window, which only guards learning writes.
func ClearLearnedEntries() int {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	n := len(learnState.entries)
	learnState.entries = make(map[string]learnEntry)
	learnState.seq = 0
	if dir := getWorkingDir(); dir != "" {
		_ = os.Remove(filepath.Join(dir, learnFileName))
		_ = os.Remove(filepath.Join(dir, learnFileName+".tmp"))
	}
	mainLogger.Info("Learned egress table cleared (", n, " entries)")
	return n
}

// learnedLevel is the read-only variant for UDP paths (no counting).
func learnedLevel(domainKey, ipKey string) (exitLevel, bool) {
	learnState.Lock()
	defer learnState.Unlock()
	learnLoadLocked()
	best := levelDirect
	for _, key := range []string{domainKey, ipKey} {
		if key == "" || learnKeyNoise(key) {
			continue
		}
		if e, ok := learnLookupLocked(key); ok && clampLearnLevel(e.Level) > best {
			best = clampLearnLevel(e.Level)
		}
	}
	return best, false
}

// learningEligibleForPlan is the single exemption gate used by TCP and
// UDP. Explicit rules and explicit per-app egress skip the complete
// connection lifecycle, not just one kind of learning write. So does a
// default policy pinned to direct egress (nat64 explicitly off): only the
// unset baseline is "learn as you go".
func learningEligibleForPlan(plan lumine.DialPlan, explicitAppRoute bool) bool {
	return !plan.RuleMatched && !explicitAppRoute &&
		plan.AppRoute == lumine.AppRouteDefault &&
		plan.Policy.NAT64 != lumine.BoolFalse && !learnFlowNoise(plan)
}

func learnedLevelForPlan(plan lumine.DialPlan) exitLevel {
	// Explicit rules and per-app egress are a complete exemption: never
	// let a saved learning level override either one, including UDP paths.
	if !learningEligibleForPlan(plan, plan.AppRoute != lumine.AppRouteDefault) {
		return levelDirect
	}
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
	if learnInGraceLocked() {
		return
	}
	learnLoadLocked()
	now := time.Now().Unix()
	changed := false
	for _, key := range []string{domainKey, ipKey} {
		if key == "" || learnKeyNoise(key) {
			continue
		}
		e := learnTouchEntryLocked(key)
		if e.LastStrongAt > 0 && now-e.LastStrongAt < 3 {
			continue
		}
		e.LastStrongAt = now
		if e.Level < maxLearnLevel() {
			e.Level++
		}
		e.FailStreak = 0
		e.SuccStreak = 0
		e.ProbeUses = 0
		learnState.entries[key] = e
		changed = true
		mainLogger.Info("Learned egress level ", int(e.Level), " for ", key)
	}
	if changed {
		learnSaveLocked()
	}
}

func recordWeakFail(domainKey string) {
	if domainKey == "" {
		return
	}
	learnState.Lock()
	defer learnState.Unlock()
	if learnInGraceLocked() || learnKeyNoise(domainKey) {
		return
	}
	learnLoadLocked()
	e := learnTouchEntryLocked(domainKey)
	e.FailStreak++
	if e.FailStreak >= 2 {
		if e.Level < maxLearnLevel() {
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
	if learnInGraceLocked() {
		return
	}
	learnLoadLocked()
	if recordWinLocked(domainKey, ipKey, used) {
		learnSaveLocked()
	}
}

// recordWinLocked applies an egress win while the caller holds the lock.
func recordWinLocked(domainKey, ipKey string, used exitLevel) bool {
	changed := false
	for _, key := range []string{domainKey, ipKey} {
		if key == "" || learnKeyNoise(key) {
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
	return changed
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
	if learnKeyNoise(domainKey) {
		return false
	}
	e, ok := learnLookupLocked(domainKey)
	return ok && e.ModeShift
}

func recordModeFail(domainKey string) {
	if domainKey == "" {
		return
	}
	learnState.Lock()
	defer learnState.Unlock()
	if learnInGraceLocked() || learnKeyNoise(domainKey) {
		return
	}
	learnLoadLocked()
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
	if learnInGraceLocked() || learnKeyNoise(domainKey) {
		return
	}
	learnLoadLocked()
	if recordModeWinLocked(domainKey) {
		learnSaveLocked()
	}
}

// recordModeWinLocked applies fragmentation decay while the caller holds
// the lock. It returns false when there is no existing entry to evolve.
func recordModeWinLocked(domainKey string) bool {
	if domainKey == "" || learnKeyNoise(domainKey) {
		return false
	}
	e, ok := learnGetOrCreateLocked(domainKey)
	if !ok {
		return false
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
	e.UpdatedAt = time.Now().Unix()
	learnState.entries[domainKey] = e
	return true
}

// isDialBlockError classifies stage-1 (dial-time) blocking evidence:
// the peer/socket refused or never answered, as opposed to local
// errors (bad address, canceled context) that retrying elsewhere
// cannot fix. Deadline expiry is failure evidence too; it is never a win.
func isDialBlockError(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, syscall.ECONNREFUSED) ||
		errors.Is(err, syscall.ETIMEDOUT) || errors.Is(err, syscall.EHOSTUNREACH) ||
		errors.Is(err, syscall.ENETUNREACH) {
		return true
	}
	s := err.Error()
	return strings.Contains(s, "connection refused") || strings.Contains(s, "i/o timeout") ||
		strings.Contains(s, "context deadline exceeded") || strings.Contains(s, "network is unreachable") ||
		strings.Contains(s, "no route to host")
}

// isTransferFailureError reports reset/timeout evidence after a socket
// has connected. It is deliberately separate from a successful response:
// these errors may degrade learning, but can never call recordResponse.
func isTransferFailureError(err error) bool {
	if err == nil || isNetworkTransitionError(err) {
		return false
	}
	return errors.Is(err, syscall.ECONNRESET) || isDialBlockError(err) ||
		strings.Contains(strings.ToLower(err.Error()), "reset by peer")
}

// isNetworkTransitionError identifies errors caused by a network change
// or socket teardown rather than by the destination. They must not be
// persisted as egress evidence; the network-change grace window provides
// an additional guard for errors observed while the transition settles.
func isNetworkTransitionError(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, net.ErrClosed) ||
		errors.Is(err, syscall.ENETUNREACH) || errors.Is(err, syscall.EHOSTUNREACH) {
		return true
	}
	s := strings.ToLower(err.Error())
	return strings.Contains(s, "network is unreachable") || strings.Contains(s, "no route to host") ||
		strings.Contains(s, "use of closed network connection")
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
