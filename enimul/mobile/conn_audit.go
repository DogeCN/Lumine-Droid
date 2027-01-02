package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"strings"
	"sync"
	"syscall"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
)

// Connection audit: a bounded, in-memory trail of every flow Lumine decided
// about, for the connection-tracking page. Each entry answers "which app
// opened this flow, which rule/learned entry/list decided its exit, which
// exit it took, and how it ended", and flags the flows nothing decided
// (漏网). The audit is strictly observational: nothing on the dial path
// reads it, owner lookups run on their own workers, and a full or missing
// resolver only leaves the app name empty.

const (
	connAuditCap          = 2000
	connAuditErrMax       = 96
	connAuditOwnerQueue   = 512
	connAuditOwnerWorkers = 2
	connAuditOwnerRetry   = 150 * time.Millisecond
)

// Decision sources (connAuditEntry.Src).
const (
	auditSrcRule    = "rule"    // a user rule matched
	auditSrcApp     = "app"     // explicit per-app route
	auditSrcLearned = "learned" // a learned entry shaped the exit
	auditSrcGFW     = "gfw"     // built-in GFW list fallback
	auditSrcPlain   = "plain"   // no rule, not on the list: plain direct fallback
	auditSrcLocal   = "local"   // LAN / loopback / CGNAT noise
	auditSrcBlock   = "block"   // blocked by a rule
	auditSrcDefault = "default" // nothing decided: default policy
)

// Exits (connAuditEntry.Egress).
const (
	auditEgressDirect = "direct"
	auditEgressNAT64  = "nat64"
	auditEgressWarp   = "warp"
	// No exit was selected (owner resolution or planning failed). This is
	// deliberately different from direct: the flow was refused, not sent
	// through an unselected fallback.
	auditEgressUnknown = "unknown"
)

// Flow states (connAuditEntry.State).
const (
	auditPending  = "pending"  // decided or starting, not connected yet
	auditOK       = "ok"       // connected / flow active
	auditAnswered = "answered" // first response bytes arrived
	auditReset    = "reset"    // reset before any response
	auditFail     = "fail"     // dial or plan failed
	auditBlocked  = "blocked"  // blocked by a rule
	auditDropped  = "dropped"  // UDP/443 dropped by policy
)

type connAuditEntry struct {
	ID     int64  `json:"id"`
	Rev    int64  `json:"rev"`
	TS     int64  `json:"ts"`
	Proto  string `json:"proto"`
	App    string `json:"app,omitempty"`
	Host   string `json:"host"`
	Port   int    `json:"port"`
	Src    string `json:"src,omitempty"`
	Rule   string `json:"rule,omitempty"`
	Mode   string `json:"mode,omitempty"`
	Egress string `json:"egress,omitempty"`
	Target string `json:"target,omitempty"`
	State  string `json:"state"`
	Err    string `json:"err,omitempty"`
	ErrK   string `json:"errk,omitempty"`
	Leak   bool   `json:"leak,omitempty"`
	Drops  int    `json:"drops,omitempty"`
}

// connAuditStore is a fixed ring addressed by entry id. Entries keep
// being mutable after insertion (state, app, exit), and every mutation
// bumps a store-wide revision so a poller can ask for "everything that
// changed since revision N".
type connAuditStore struct {
	mu    sync.Mutex
	ring  [connAuditCap]*connAuditEntry
	next  int64 // id of the newest entry
	floor int64 // entries with id <= floor were cleared
	rev   int64
}

var connAudit = &connAuditStore{}

func (s *connAuditStore) add(e *connAuditEntry) {
	s.mu.Lock()
	s.next++
	e.ID = s.next
	s.rev++
	e.Rev = s.rev
	s.ring[(e.ID-1)%connAuditCap] = e
	s.mu.Unlock()
}

func (s *connAuditStore) touchLocked(e *connAuditEntry) {
	s.rev++
	e.Rev = s.rev
}

// oldestLocked is the id of the oldest entry the store can still hold:
// everything older was evicted by the ring or removed by a clear.
func (s *connAuditStore) oldestLocked() int64 {
	first := s.next - connAuditCap + 1
	if first <= s.floor {
		first = s.floor + 1
	}
	if first < 1 {
		first = 1
	}
	return first
}

// since copies every live entry changed after rev, oldest first, with the
// current revision and the oldest id still held (a poller drops anything
// older from its own copy).
func (s *connAuditStore) since(rev int64) (currentRev, oldest int64, entries []connAuditEntry) {
	s.mu.Lock()
	defer s.mu.Unlock()
	oldest = s.oldestLocked()
	for id := oldest; id <= s.next; id++ {
		e := s.ring[(id-1)%connAuditCap]
		if e != nil && e.ID == id && e.Rev > rev {
			entries = append(entries, *e)
		}
	}
	return s.rev, oldest, entries
}

func (s *connAuditStore) clear() {
	s.mu.Lock()
	for i := range s.ring {
		s.ring[i] = nil
	}
	s.floor = s.next
	s.rev++
	s.mu.Unlock()
}

// auditDecision is what the routing decision tells the audit about a flow.
type auditDecision struct {
	Host    string
	Src     string
	Rule    string
	Mode    string
	Egress  string
	Leak    bool
	Blocked bool
}

// decide records the routing decision. It is idempotent: a repeat with the
// same values does not bump the revision (blocked UDP flows re-plan per
// packet).
func (e *connAuditEntry) decide(d auditDecision) {
	if e == nil {
		return
	}
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	changed := false
	set := func(dst *string, v string) {
		if v != "" && *dst != v {
			*dst = v
			changed = true
		}
	}
	// A name the flow was opened with (fake-IP recovery, sniffed SNI) is
	// never replaced by a bare IP from a later plan of the same flow.
	if d.Host != "" && d.Host != e.Host && !(isIPLiteral(d.Host) && e.Host != "" && !isIPLiteral(e.Host)) {
		e.Host = d.Host
		changed = true
	}
	set(&e.Src, d.Src)
	set(&e.Mode, d.Mode)
	set(&e.Egress, d.Egress)
	if e.Rule != d.Rule {
		e.Rule = d.Rule
		changed = true
	}
	if e.Leak != d.Leak {
		e.Leak = d.Leak
		changed = true
	}
	if d.Blocked && e.State != auditBlocked {
		e.State = auditBlocked
		changed = true
	}
	if changed {
		s.touchLocked(e)
	}
}

// connected marks the dial as established on the exit that really carried
// it, which can differ from the planned exit after an escalation.
func (e *connAuditEntry) connected(egress, target string) {
	if e == nil {
		return
	}
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	if egress != "" {
		e.Egress = egress
	}
	e.Target = target
	if e.State == auditPending || e.State == auditFail {
		e.State = auditOK
		e.Err, e.ErrK = "", ""
	}
	s.touchLocked(e)
}

// answered marks the first response bytes.
func (e *connAuditEntry) answered() {
	if e == nil {
		return
	}
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	if e.State == auditOK || e.State == auditPending {
		e.State = auditAnswered
		s.touchLocked(e)
	}
}

// resetBeforeResponse marks a reset/timeout seen before any response bytes:
// the signature of an SNI-based block.
func (e *connAuditEntry) resetBeforeResponse(err error) {
	if e == nil {
		return
	}
	text, _ := auditErrInfo(err)
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	if e.State == auditOK || e.State == auditPending {
		e.State = auditReset
		e.Err, e.ErrK = text, "reset"
		s.touchLocked(e)
	}
}

// planFailed records a routing-plan failure (for example DNS).
func (e *connAuditEntry) planFailed(err error) {
	if e == nil || err == nil {
		return
	}
	text, _ := auditErrInfo(err)
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	e.State, e.Err, e.ErrK = auditFail, text, "plan"
	s.touchLocked(e)
}

// end is deferred around a dial: a non-nil error fails the entry unless a
// rule already blocked it (the block error is expected).
func (e *connAuditEntry) end(err error) {
	if e == nil || err == nil {
		return
	}
	text, kind := auditErrInfo(err)
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	if e.State == auditBlocked {
		return
	}
	// Some failures happen before a DialPlan exists (notably owner
	// resolution and packet-socket creation). Keep the failure useful in
	// the UI/export by supplying honest fallback decision fields instead of
	// leaving Src/Egress blank. Never invent a direct exit for those flows.
	if e.Src == "" {
		e.Src = auditSrcDefault
		if e.Rule == "" {
			e.Leak = true
		}
	}
	if e.Mode == "" {
		e.Mode = "unresolved"
	}
	if e.Egress == "" {
		e.Egress = auditEgressUnknown
	}
	e.State, e.Err = auditFail, text
	if e.ErrK == "" {
		e.ErrK = kind
	}
	s.touchLocked(e)
}

// drop records a UDP/443 packet dropped by policy.
func (e *connAuditEntry) drop() {
	if e == nil {
		return
	}
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	e.State = auditDropped
	e.Drops++
	s.touchLocked(e)
}

func (e *connAuditEntry) setApp(pkg string) {
	if e == nil || pkg == "" {
		return
	}
	s := connAudit
	s.mu.Lock()
	defer s.mu.Unlock()
	if e.App != pkg {
		e.App = pkg
		s.touchLocked(e)
	}
}

// auditErrInfo shortens an error and classifies it for the UI.
func auditErrInfo(err error) (text, kind string) {
	if err == nil {
		return "", ""
	}
	text = strings.Join(strings.Fields(err.Error()), " ")
	if r := []rune(text); len(r) > connAuditErrMax {
		text = string(r[:connAuditErrMax]) + "…"
	}
	lower := strings.ToLower(err.Error())
	switch {
	case errors.Is(err, errWarpDisabled) || strings.Contains(lower, "warp"):
		kind = "warp"
	case strings.Contains(lower, "identify app owner"):
		kind = "owner"
	case errors.Is(err, context.Canceled):
		kind = "canceled"
	case errors.Is(err, context.DeadlineExceeded) || errors.Is(err, syscall.ETIMEDOUT) ||
		strings.Contains(lower, "i/o timeout") || strings.Contains(lower, "deadline exceeded") ||
		strings.Contains(lower, "timed out"):
		kind = "timeout"
	case errors.Is(err, syscall.ECONNREFUSED) || strings.Contains(lower, "connection refused"):
		kind = "refused"
	case errors.Is(err, syscall.ECONNRESET) || strings.Contains(lower, "reset by peer"):
		kind = "reset"
	case errors.Is(err, syscall.ENETUNREACH) || errors.Is(err, syscall.EHOSTUNREACH) ||
		strings.Contains(lower, "network is unreachable") || strings.Contains(lower, "no route to host"):
		kind = "unreach"
	default:
		kind = "other"
	}
	return text, kind
}

// auditSource classifies who decided a flow's exit. leak is the 漏网 flag,
// the audit's "fell through every rule": no user rule, app route, learned
// entry or built-in list claimed the flow, so only the engine's plain
// fallback or the default policy carried it. Where the default policy sent it
// is reported separately (the egress).
func auditSource(plan lumine.DialPlan, explicitAppRoute, learned bool) (src string, leak bool) {
	switch {
	case plan.Blocked:
		return auditSrcBlock, false
	case explicitAppRoute || plan.AppRoute != lumine.AppRouteDefault:
		return auditSrcApp, false
	case plan.RuleMatched:
		return auditSrcRule, false
	case learned:
		return auditSrcLearned, false
	case plan.Fallback == lumine.FallbackGFW:
		return auditSrcGFW, false
	case plan.Fallback == lumine.FallbackPlain:
		if learnFlowNoise(plan) {
			return auditSrcLocal, false
		}
		return auditSrcPlain, true
	case learnFlowNoise(plan):
		return auditSrcLocal, false
	}
	return auditSrcDefault, true
}

// auditExpectedEgress is the exit a dial will try first.
func auditExpectedEgress(plan lumine.DialPlan, level exitLevel, forcedNAT64 bool) string {
	switch {
	case plan.Policy.Mode == lumine.ModeWarp || plan.AppRoute == lumine.AppRouteWarp || level == levelWarp:
		return auditEgressWarp
	case forcedNAT64 || level == levelNAT64 || len(plan.NAT64Prefixes) > 0:
		return auditEgressNAT64
	default:
		return auditEgressDirect
	}
}

func auditEgressOfLevel(level exitLevel, viaWarp bool) string {
	switch {
	case viaWarp || level == levelWarp:
		return auditEgressWarp
	case level == levelNAT64:
		return auditEgressNAT64
	default:
		return auditEgressDirect
	}
}

// auditDecisionOf assembles the decision fields shared by TCP and UDP.
func auditDecisionOf(plan lumine.DialPlan, fallbackHost string, explicitAppRoute, learned bool, egress string) auditDecision {
	src, leak := auditSource(plan, explicitAppRoute, learned)
	host := plan.RecoveredDomain
	if host == "" {
		host = fallbackHost
	}
	mode := plan.Policy.Mode.String()
	if plan.Blocked {
		mode = "block"
	}
	return auditDecision{
		Host:    host,
		Src:     src,
		Rule:    lumine.RuleLabel(plan),
		Mode:    mode,
		Egress:  egress,
		Leak:    leak,
		Blocked: plan.Blocked,
	}
}

func isIPLiteral(host string) bool {
	_, err := netip.ParseAddr(host)
	return err == nil
}

func auditHostOf(ip netip.Addr) string {
	if domain, ok := lumine.FakeIPDomain(ip.String()); ok && domain != "" {
		return domain
	}
	return ip.String()
}

func auditStart(proto string, src, dst netip.AddrPort) *connAuditEntry {
	e := &connAuditEntry{
		TS:    time.Now().UnixMilli(),
		Proto: proto,
		Host:  auditHostOf(dst.Addr()),
		Port:  int(dst.Port()),
		State: auditPending,
	}
	connAudit.add(e)
	ipProto := int32(6)
	if proto == "udp" {
		ipProto = 17
	}
	queueOwnerLookup(ownerJob{e: e, proto: ipProto, src: src, dst: dst})
	return e
}

// ConnOwnerResolver is implemented by the Android app. It maps an original
// TUN flow to the package that owns it (ConnectivityManager
// .getConnectionOwnerUid) and returns "" when the owner is unknown. Unlike
// AppRouteResolver it is never cleared by StopLumine and is only ever
// called from the audit's own workers.
type ConnOwnerResolver interface {
	Owner(protocol int32, localAddress string, localPort int32, remoteAddress string, remotePort int32) string
}

type ownerJob struct {
	e        *connAuditEntry
	proto    int32
	src, dst netip.AddrPort
	retried  bool
}

var (
	ownerMu       sync.RWMutex
	ownerResolver ConnOwnerResolver
	ownerOnce     sync.Once
	ownerJobs     = make(chan ownerJob, connAuditOwnerQueue)
)

// SetConnOwnerResolver installs (or with nil removes) the owner resolver.
func SetConnOwnerResolver(resolver ConnOwnerResolver) {
	ownerMu.Lock()
	ownerResolver = resolver
	ownerMu.Unlock()
}

func currentOwnerResolver() ConnOwnerResolver {
	ownerMu.RLock()
	defer ownerMu.RUnlock()
	return ownerResolver
}

// queueOwnerLookup never blocks: when the queue is full the app simply stays
// unknown.
func queueOwnerLookup(j ownerJob) {
	if currentOwnerResolver() == nil || !j.src.IsValid() || !j.dst.IsValid() {
		return
	}
	ownerOnce.Do(func() {
		for range connAuditOwnerWorkers {
			go func() {
				for job := range ownerJobs {
					resolveOwner(job)
				}
			}()
		}
	})
	select {
	case ownerJobs <- j:
	default:
	}
}

func resolveOwner(j ownerJob) {
	defer recoverPanicLog("connection owner lookup")
	resolver := currentOwnerResolver()
	if resolver == nil {
		return
	}
	pkg := resolver.Owner(
		j.proto,
		j.src.Addr().Unmap().String(), int32(j.src.Port()),
		j.dst.Addr().Unmap().String(), int32(j.dst.Port()),
	)
	if pkg != "" {
		j.e.setApp(pkg)
		return
	}
	if !j.retried {
		// Kernel socket registration can lag the first packet: one retry
		// off the worker, exactly like the app-route resolver.
		j.retried = true
		time.AfterFunc(connAuditOwnerRetry, func() { queueOwnerLookup(j) })
	}
}

// GetConnAudit returns the entries changed since sinceRev as JSON:
// {"rev":N,"first":M,"entries":[...]} with entries oldest first. Pass the
// returned rev back to receive only later changes (0 returns the whole ring);
// first is the oldest id still held, so a poller can drop evicted or cleared
// entries from its own copy.
func GetConnAudit(sinceRev int64) string {
	rev, first, entries := connAudit.since(sinceRev)
	if entries == nil {
		entries = []connAuditEntry{}
	}
	data, err := json.Marshal(struct {
		Rev     int64            `json:"rev"`
		First   int64            `json:"first"`
		Entries []connAuditEntry `json:"entries"`
	}{rev, first, entries})
	if err != nil {
		return `{"rev":0,"first":1,"entries":[]}`
	}
	return string(data)
}

// ClearConnAudit empties the ring (revisions and ids keep increasing).
func ClearConnAudit() {
	connAudit.clear()
}

// ConnAuditText renders the ring as greppable text for diagnostic exports.
func ConnAuditText() string {
	_, _, entries := connAudit.since(0)
	var b strings.Builder
	fmt.Fprintf(&b, "Connection-Audit: %d entries (oldest first, ring %d)\n", len(entries), connAuditCap)
	dash := func(s string) string {
		if s == "" {
			return "-"
		}
		return s
	}
	for _, e := range entries {
		fmt.Fprintf(&b, "%s #%d %s app=%s dst=%s:%d src=%s rule=%s egress=%s mode=%s state=%s leak=%t target=%s",
			time.UnixMilli(e.TS).Format("2006-01-02 15:04:05.000"), e.ID, e.Proto,
			dash(e.App), e.Host, e.Port, dash(e.Src), dash(e.Rule), dash(e.Egress),
			dash(e.Mode), e.State, e.Leak, dash(e.Target))
		if e.Drops > 0 {
			fmt.Fprintf(&b, " drops=%d", e.Drops)
		}
		if e.Err != "" {
			fmt.Fprintf(&b, " err=%q", e.Err)
		}
		b.WriteByte('\n')
	}
	return b.String()
}
