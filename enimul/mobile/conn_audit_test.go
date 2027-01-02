package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
	"github.com/xjasonlyu/tun2socks/v2/metadata"
)

// wipeConnAudit empties the global store and restarts its ids from 1, under
// the store's own lock so a worker left over from an earlier test cannot race
// it. The revision keeps counting: pollers only ever compare it.
func wipeConnAudit() {
	connAudit.mu.Lock()
	for i := range connAudit.ring {
		connAudit.ring[i] = nil
	}
	connAudit.next, connAudit.floor = 0, 0
	connAudit.rev++
	connAudit.mu.Unlock()
}

// resetConnAudit gives one test an empty audit and no owner resolver, and
// leaves both clean afterwards, so the ids a test sees do not depend on the
// tests (or -count repetitions) that ran before it.
func resetConnAudit(t *testing.T) {
	t.Helper()
	wipeConnAudit()
	SetConnOwnerResolver(nil)
	t.Cleanup(func() {
		SetConnOwnerResolver(nil)
		wipeConnAudit()
	})
}

type auditEnvelope struct {
	Rev     int64            `json:"rev"`
	First   int64            `json:"first"`
	Entries []connAuditEntry `json:"entries"`
}

func pollAudit(t *testing.T, since int64) auditEnvelope {
	t.Helper()
	var env auditEnvelope
	if err := json.Unmarshal([]byte(GetConnAudit(since)), &env); err != nil {
		t.Fatalf("GetConnAudit(%d) is not valid JSON: %v", since, err)
	}
	return env
}

func flowAddrs(srcPort, dstPort uint16) (netip.AddrPort, netip.AddrPort) {
	return netip.AddrPortFrom(netip.MustParseAddr("172.19.0.1"), srcPort),
		netip.AddrPortFrom(netip.MustParseAddr("203.0.113.9"), dstPort)
}

func TestAuditSourceClassification(t *testing.T) {
	publicIP := lumine.DialPlan{OriginHost: "203.0.113.9", TargetHost: "203.0.113.9"}
	domain := lumine.DialPlan{OriginHost: "unknown.example", RecoveredDomain: "unknown.example"}
	with := func(p lumine.DialPlan, f func(*lumine.DialPlan)) lumine.DialPlan {
		f(&p)
		return p
	}
	for _, tc := range []struct {
		name     string
		plan     lumine.DialPlan
		explicit bool
		learned  bool
		wantSrc  string
		wantLeak bool
	}{
		{"blocked", with(domain, func(p *lumine.DialPlan) { p.Blocked, p.RuleMatched = true, true }), false, false, auditSrcBlock, false},
		{"explicit app route", with(domain, func(p *lumine.DialPlan) { p.RuleMatched = true }), true, false, auditSrcApp, false},
		{"plan carries an app route", with(domain, func(p *lumine.DialPlan) { p.AppRoute = lumine.AppRouteWarp }), false, false, auditSrcApp, false},
		{"user rule", with(domain, func(p *lumine.DialPlan) { p.RuleMatched = true }), false, false, auditSrcRule, false},
		{"rule beats learning", with(domain, func(p *lumine.DialPlan) { p.RuleMatched = true }), false, true, auditSrcRule, false},
		{"learned entry", domain, false, true, auditSrcLearned, false},
		{"learned beats the GFW list", with(domain, func(p *lumine.DialPlan) { p.Fallback = lumine.FallbackGFW }), false, true, auditSrcLearned, false},
		{"GFW list", with(domain, func(p *lumine.DialPlan) { p.Fallback = lumine.FallbackGFW }), false, false, auditSrcGFW, false},
		{"plain fallback fell through", with(domain, func(p *lumine.DialPlan) { p.Fallback = lumine.FallbackPlain }), false, false, auditSrcPlain, true},
		{"plain fallback on a LAN name is local", with(domain, func(p *lumine.DialPlan) {
			p.Fallback, p.OriginHost, p.RecoveredDomain = lumine.FallbackPlain, "printer.local", "printer.local"
		}), false, false, auditSrcLocal, false},
		{"LAN flow", lumine.DialPlan{OriginHost: "192.168.1.20", TargetHost: "192.168.1.20"}, false, false, auditSrcLocal, false},
		{"loopback flow", lumine.DialPlan{OriginHost: "127.0.0.1", TargetHost: "127.0.0.1"}, false, false, auditSrcLocal, false},
		{"unknown public IP fell through", publicIP, false, false, auditSrcDefault, true},
		// Where the default policy sends a flow is the egress, not the verdict:
		// a flow no rule claimed stays 漏网 even when the default tunnels it.
		{"default WARP still fell through", with(domain, func(p *lumine.DialPlan) { p.Policy.Mode = lumine.ModeWarp }), false, false, auditSrcDefault, true},
		{"default NAT64 still fell through", with(domain, func(p *lumine.DialPlan) { p.Policy.NAT64 = lumine.BoolTrue }), false, false, auditSrcDefault, true},
	} {
		src, leak := auditSource(tc.plan, tc.explicit, tc.learned)
		if src != tc.wantSrc || leak != tc.wantLeak {
			t.Errorf("%s: source=%q leak=%v, want %q leak=%v", tc.name, src, leak, tc.wantSrc, tc.wantLeak)
		}
	}
}

func TestAuditExpectedAndUsedEgress(t *testing.T) {
	plain := lumine.DialPlan{}
	warpMode := lumine.DialPlan{Policy: lumine.Policy{Mode: lumine.ModeWarp}}
	appWarp := lumine.DialPlan{AppRoute: lumine.AppRouteWarp}
	nat64 := lumine.DialPlan{NAT64Prefixes: []string{"64:ff9b::"}}
	for _, tc := range []struct {
		name   string
		plan   lumine.DialPlan
		level  exitLevel
		forced bool
		want   string
	}{
		{"plain", plain, levelDirect, false, auditEgressDirect},
		{"warp rule", warpMode, levelDirect, false, auditEgressWarp},
		{"app warp route", appWarp, levelDirect, false, auditEgressWarp},
		{"learned warp", plain, levelWarp, false, auditEgressWarp},
		{"learned NAT64", plain, levelNAT64, false, auditEgressNAT64},
		{"forced NAT64", plain, levelNAT64, true, auditEgressNAT64},
		{"rule NAT64 candidates", nat64, levelDirect, false, auditEgressNAT64},
	} {
		if got := auditExpectedEgress(tc.plan, tc.level, tc.forced); got != tc.want {
			t.Errorf("expected egress %s = %q, want %q", tc.name, got, tc.want)
		}
	}
	if got := auditEgressOfLevel(levelWarp, true); got != auditEgressWarp {
		t.Errorf("used warp = %q", got)
	}
	if got := auditEgressOfLevel(levelDirect, true); got != auditEgressWarp {
		t.Errorf("viaWarp must win over the level, got %q", got)
	}
	if got := auditEgressOfLevel(levelNAT64, false); got != auditEgressNAT64 {
		t.Errorf("used nat64 = %q", got)
	}
	if got := auditEgressOfLevel(levelDirect, false); got != auditEgressDirect {
		t.Errorf("used direct = %q", got)
	}
}

func TestAuditRingPollsChangesWrapsAndClears(t *testing.T) {
	resetConnAudit(t)
	var first *connAuditEntry
	for i := 0; i < connAuditCap+50; i++ {
		src, dst := flowAddrs(uint16(10000+i%50000), 443)
		e := auditStart("tcp", src, dst)
		if i == 0 {
			first = e
		}
	}
	env := pollAudit(t, 0)
	if len(env.Entries) != connAuditCap {
		t.Fatalf("ring holds %d entries, want %d", len(env.Entries), connAuditCap)
	}
	if env.Entries[0].ID != 51 || env.Entries[len(env.Entries)-1].ID != int64(connAuditCap+50) {
		t.Fatalf("ring ids %d..%d, want 51..%d", env.Entries[0].ID, env.Entries[len(env.Entries)-1].ID, connAuditCap+50)
	}
	if env.First != 51 {
		t.Fatalf("first = %d, want 51: the oldest id the ring still holds", env.First)
	}
	for i := 1; i < len(env.Entries); i++ {
		if env.Entries[i].ID != env.Entries[i-1].ID+1 {
			t.Fatalf("entries are not contiguous and oldest first at %d", i)
		}
	}

	// A late update of an evicted entry must neither panic nor reappear.
	first.answered()
	first.end(errors.New("late"))
	if after := pollAudit(t, env.Rev); len(after.Entries) != 0 {
		t.Fatalf("an evicted entry resurfaced: %+v", after.Entries)
	}

	// Polling returns exactly what changed.
	target := env.Entries[100]
	connAudit.mu.Lock()
	live := connAudit.ring[(target.ID-1)%connAuditCap]
	connAudit.mu.Unlock()
	live.connected(auditEgressWarp, "203.0.113.9:443")
	live.answered()
	delta := pollAudit(t, env.Rev)
	if len(delta.Entries) != 1 || delta.Entries[0].ID != target.ID {
		t.Fatalf("delta = %+v, want only entry %d", delta.Entries, target.ID)
	}
	if got := delta.Entries[0]; got.State != auditAnswered || got.Egress != auditEgressWarp || got.Target != "203.0.113.9:443" {
		t.Fatalf("delta entry = %+v", got)
	}
	if delta.Rev <= env.Rev {
		t.Fatalf("revision did not advance: %d -> %d", env.Rev, delta.Rev)
	}
	if again := pollAudit(t, delta.Rev); len(again.Entries) != 0 {
		t.Fatalf("a second poll at the same revision returned %d entries", len(again.Entries))
	}

	ClearConnAudit()
	cleared := pollAudit(t, 0)
	if len(cleared.Entries) != 0 {
		t.Fatalf("clear left %d entries", len(cleared.Entries))
	}
	if cleared.First != int64(connAuditCap+51) {
		t.Fatalf("after a clear first = %d, want %d so a poller drops its stale copy", cleared.First, connAuditCap+51)
	}
	src, dst := flowAddrs(20000, 80)
	auditStart("tcp", src, dst)
	next := pollAudit(t, 0)
	if len(next.Entries) != 1 || next.Entries[0].ID != int64(connAuditCap+51) || next.First != next.Entries[0].ID {
		t.Fatalf("ids must keep increasing after a clear: first=%d %+v", next.First, next.Entries)
	}
}

func TestAuditEmptyJSONShape(t *testing.T) {
	resetConnAudit(t)
	raw := GetConnAudit(0)
	if !strings.Contains(raw, `"entries":[]`) || !strings.Contains(raw, `"first":`) {
		t.Fatalf("an empty audit must serialize entries as [] and carry first, got %s", raw)
	}
}

func TestAuditDecisionLifecycle(t *testing.T) {
	resetConnAudit(t)
	src, dst := flowAddrs(30001, 443)
	e := auditStart("tcp", src, dst)
	if env := pollAudit(t, 0); env.Entries[0].State != auditPending || env.Entries[0].Host != "203.0.113.9" || env.Entries[0].Port != 443 || env.Entries[0].Proto != "tcp" {
		t.Fatalf("fresh entry = %+v", env.Entries[0])
	}

	e.decide(auditDecision{Host: "video.example", Src: auditSrcRule, Rule: "*.example", Mode: "warp", Egress: auditEgressWarp})
	rev := pollAudit(t, 0).Rev
	e.decide(auditDecision{Host: "video.example", Src: auditSrcRule, Rule: "*.example", Mode: "warp", Egress: auditEgressWarp})
	if pollAudit(t, rev).Rev != rev {
		t.Fatal("repeating an identical decision must not bump the revision")
	}

	e.connected(auditEgressNAT64, "[64:ff9b::cb00:7109]:443")
	e.answered()
	got := pollAudit(t, 0).Entries[0]
	if got.State != auditAnswered || got.Egress != auditEgressNAT64 || got.Src != auditSrcRule || got.Rule != "*.example" || got.Host != "video.example" {
		t.Fatalf("after connect+answer: %+v", got)
	}

	// A reset after a response is not a pre-response block.
	e.resetBeforeResponse(syscall.ECONNRESET)
	if got := pollAudit(t, 0).Entries[0]; got.State != auditAnswered {
		t.Fatalf("a late reset changed the state to %s", got.State)
	}
	// A dial error after success must not rewrite the outcome either way:
	// end only fails flows that never connected.
	e.end(nil)
	if got := pollAudit(t, 0).Entries[0]; got.State != auditAnswered || got.Err != "" {
		t.Fatalf("end(nil) changed the entry: %+v", got)
	}

	src2, dst2 := flowAddrs(30002, 443)
	r := auditStart("tcp", src2, dst2)
	r.connected(auditEgressDirect, "203.0.113.9:443")
	r.resetBeforeResponse(syscall.ECONNRESET)
	if got := pollAudit(t, 0).Entries[1]; got.State != auditReset || got.ErrK != "reset" || got.Err == "" {
		t.Fatalf("pre-response reset = %+v", got)
	}

	src3, dst3 := flowAddrs(30003, 443)
	f := auditStart("tcp", src3, dst3)
	f.end(&net.OpError{Op: "dial", Net: "tcp", Err: syscall.ECONNREFUSED})
	if got := pollAudit(t, 0).Entries[2]; got.State != auditFail || got.ErrK != "refused" {
		t.Fatalf("dial failure = %+v", got)
	}

	src4, dst4 := flowAddrs(30004, 443)
	b := auditStart("tcp", src4, dst4)
	b.decide(auditDecision{Src: auditSrcBlock, Blocked: true, Rule: "ads.example"})
	b.end(errors.New("blocked by policy: ads.example"))
	if got := pollAudit(t, 0).Entries[3]; got.State != auditBlocked || got.Err != "" || got.Src != auditSrcBlock {
		t.Fatalf("blocked flow must stay blocked, got %+v", got)
	}

	src5, dst5 := flowAddrs(30005, 443)
	p := auditStart("tcp", src5, dst5)
	p.planFailed(errors.New("failed to resolve dial plan"))
	p.end(errors.New("failed to resolve dial plan"))
	if got := pollAudit(t, 0).Entries[4]; got.State != auditFail || got.ErrK != "plan" {
		t.Fatalf("plan failure = %+v", got)
	}
}

func TestAuditHostKeepsTheNameOverALaterBareIP(t *testing.T) {
	resetConnAudit(t)
	s, d := flowAddrs(30100, 443)
	e := auditStart("udp", s, d)
	// Opened by bare IP: a recovered/sniffed name upgrades it...
	e.decide(auditDecision{Host: "quic.example", Src: auditSrcRule})
	// ...and the plan that finally carries the packets (planned by IP) must
	// not downgrade it back, though its decision still applies.
	e.decide(auditDecision{Host: "203.0.113.9", Src: auditSrcDefault, Leak: true})
	got := pollAudit(t, 0).Entries[0]
	if got.Host != "quic.example" || got.Src != auditSrcDefault || !got.Leak {
		t.Fatalf("entry = %+v", got)
	}
}

func TestAuditErrInfoClassifiesAndShortens(t *testing.T) {
	for _, tc := range []struct {
		err  error
		want string
	}{
		{context.DeadlineExceeded, "timeout"},
		{&net.OpError{Op: "dial", Err: syscall.ETIMEDOUT}, "timeout"},
		{errors.New("read tcp 1.2.3.4:1->5.6.7.8:443: i/o timeout"), "timeout"},
		{&net.OpError{Op: "dial", Err: syscall.ECONNREFUSED}, "refused"},
		{&net.OpError{Op: "read", Err: syscall.ECONNRESET}, "reset"},
		{errors.New("connection reset by peer"), "reset"},
		{errors.New("dial tcp: network is unreachable"), "unreach"},
		{context.Canceled, "canceled"},
		{errWarpDisabled, "warp"},
		{fmt.Errorf("dial warp: %w", errors.New("SOCKS5 proxy is unavailable")), "warp"},
		{errors.New("cannot identify app owner for explicit app routing; refusing fallback"), "owner"},
		{errors.New("something else entirely"), "other"},
	} {
		if _, kind := auditErrInfo(tc.err); kind != tc.want {
			t.Errorf("auditErrInfo(%v) kind = %q, want %q", tc.err, kind, tc.want)
		}
	}
	text, _ := auditErrInfo(errors.New("line one\n  line\ttwo " + strings.Repeat("长", 200)))
	if strings.ContainsAny(text, "\n\t") || len([]rune(text)) > connAuditErrMax+1 {
		t.Errorf("error text not normalized/shortened: %q (%d runes)", text, len([]rune(text)))
	}
	if text, kind := auditErrInfo(nil); text != "" || kind != "" {
		t.Errorf("nil error = %q/%q", text, kind)
	}
}

type fakeOwnerResolver struct {
	mu      sync.Mutex
	calls   map[int32]int
	answers map[int32]string // by local port; "" = unknown
	lateOK  map[int32]string // becomes known on the second lookup
	panicOn int32
}

func (f *fakeOwnerResolver) Owner(protocol int32, localAddress string, localPort int32, remoteAddress string, remotePort int32) string {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.calls == nil {
		f.calls = map[int32]int{}
	}
	f.calls[localPort]++
	if localPort == f.panicOn {
		panic("resolver exploded")
	}
	if pkg := f.answers[localPort]; pkg != "" {
		return pkg
	}
	if pkg := f.lateOK[localPort]; pkg != "" && f.calls[localPort] >= 2 {
		return pkg
	}
	return ""
}

func waitForApp(t *testing.T, id int64, want string) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		for _, e := range pollAudit(t, 0).Entries {
			if e.ID == id && e.App == want {
				return
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("entry %d never got app %q: %+v", id, want, pollAudit(t, 0).Entries)
}

func TestAuditOwnerResolverFillsAppOffThePath(t *testing.T) {
	resetConnAudit(t)
	resolver := &fakeOwnerResolver{
		answers: map[int32]string{40001: "com.example.browser"},
		lateOK:  map[int32]string{40002: "com.example.late"},
		panicOn: 40003,
	}
	SetConnOwnerResolver(resolver)

	s1, d1 := flowAddrs(40001, 443)
	e1 := auditStart("tcp", s1, d1)
	s2, d2 := flowAddrs(40002, 443)
	e2 := auditStart("udp", s2, d2)
	s3, d3 := flowAddrs(40003, 443)
	e3 := auditStart("tcp", s3, d3)

	// The start call returns before any lookup is guaranteed to have run.
	waitForApp(t, e1.ID, "com.example.browser")
	// The first lookup of 40002 is empty; the single retry resolves it.
	waitForApp(t, e2.ID, "com.example.late")

	// A panicking resolver must not take the workers down.
	time.Sleep(50 * time.Millisecond)
	s4, d4 := flowAddrs(40004, 443)
	resolver.mu.Lock()
	resolver.answers[40004] = "com.example.after.panic"
	resolver.mu.Unlock()
	e4 := auditStart("tcp", s4, d4)
	waitForApp(t, e4.ID, "com.example.after.panic")
	for _, e := range pollAudit(t, 0).Entries {
		if e.ID == e3.ID && e.App != "" {
			t.Fatalf("the panicking lookup still produced an app: %+v", e)
		}
	}

	resolver.mu.Lock()
	first := resolver.calls[40001]
	resolver.mu.Unlock()
	if first != 1 {
		t.Fatalf("a resolved flow must be looked up once, got %d", first)
	}
}

func TestAuditWithoutResolverLeavesAppEmpty(t *testing.T) {
	resetConnAudit(t)
	s, d := flowAddrs(41000, 443)
	e := auditStart("tcp", s, d)
	time.Sleep(30 * time.Millisecond)
	if got := pollAudit(t, 0).Entries[0]; got.ID != e.ID || got.App != "" {
		t.Fatalf("entry = %+v, want no app without a resolver", got)
	}
	// StopLumine clears the app-route resolver; the owner resolver is a
	// separate holder and must survive it.
	SetConnOwnerResolver(&fakeOwnerResolver{answers: map[int32]string{41001: "com.example.kept"}})
	SetAppRouteResolver(nil)
	s2, d2 := flowAddrs(41001, 443)
	e2 := auditStart("tcp", s2, d2)
	waitForApp(t, e2.ID, "com.example.kept")
}

func TestConnAuditTextIsGreppable(t *testing.T) {
	resetConnAudit(t)
	s, d := flowAddrs(42000, 443)
	e := auditStart("tcp", s, d)
	e.decide(auditDecision{Host: "a.example", Src: auditSrcDefault, Mode: "tls-rf", Egress: auditEgressDirect, Leak: true})
	e.end(&net.OpError{Op: "dial", Err: syscall.ECONNREFUSED})
	e.setApp("com.example.app")
	text := ConnAuditText()
	for _, want := range []string{
		"Connection-Audit: 1 entries",
		"tcp app=com.example.app dst=a.example:443 src=default rule=- egress=direct mode=tls-rf state=fail leak=true",
		`err="`,
	} {
		if !strings.Contains(text, want) {
			t.Errorf("audit text missing %q:\n%s", want, text)
		}
	}
}

func TestAuditRecordsUDPFlowDecisionAndDrops(t *testing.T) {
	resetConnAudit(t)
	s, d := flowAddrs(43000, 443)
	aud := auditStart("udp", s, d)
	recorder := &recordingPacketConn{}
	pc := &luminePacketConn{PacketConn: recorder, logger: lumine.NewSessionLogger("TAUD"), aud: aud}

	// QUIC to an unknown IP: global UDP/443 drop applies, the flow is a
	// 漏网 flow and the drop is visible on its entry.
	if n, err := pc.WriteTo([]byte("not-quic"), &net.UDPAddr{IP: net.ParseIP("203.0.113.9"), Port: 443}); err != nil || n != 8 {
		t.Fatalf("WriteTo = %d, %v", n, err)
	}
	if recorder.writes != 0 {
		t.Fatalf("UDP/443 must be dropped, wrote %d", recorder.writes)
	}
	got := pollAudit(t, 0).Entries[0]
	if got.State != auditDropped || got.Drops != 1 || got.Src != auditSrcDefault || !got.Leak || got.Egress != auditEgressDirect {
		t.Fatalf("dropped UDP flow = %+v", got)
	}

	// A second packet counts another drop without touching the decision.
	_, _ = pc.WriteTo([]byte("again"), &net.UDPAddr{IP: net.ParseIP("203.0.113.9"), Port: 443})
	if got := pollAudit(t, 0).Entries[0]; got.Drops != 2 {
		t.Fatalf("drops = %d, want 2", got.Drops)
	}

	// Another port is simply planned and marked live with its target.
	s2, d2 := flowAddrs(43001, 3478)
	aud2 := auditStart("udp", s2, d2)
	recorder2 := &recordingPacketConn{}
	pc2 := &luminePacketConn{PacketConn: recorder2, logger: lumine.NewSessionLogger("TAUD"), aud: aud2}
	if _, err := pc2.WriteTo([]byte("stun"), &net.UDPAddr{IP: net.ParseIP("203.0.113.9"), Port: 3478}); err != nil {
		t.Fatal(err)
	}
	if recorder2.writes != 1 {
		t.Fatalf("writes = %d, want 1", recorder2.writes)
	}
	got2 := pollAudit(t, 0).Entries[1]
	if got2.State != auditOK || got2.Target != "203.0.113.9:3478" || got2.Src != auditSrcDefault {
		t.Fatalf("live UDP flow = %+v", got2)
	}

	// A conn without an audit entry keeps working exactly as before.
	bare := &luminePacketConn{PacketConn: &recordingPacketConn{}, logger: lumine.NewSessionLogger("TAUD")}
	if _, err := bare.WriteTo([]byte("x"), &net.UDPAddr{IP: net.ParseIP("203.0.113.9"), Port: 3478}); err != nil {
		t.Fatal(err)
	}
}

func TestDialContextAuditsConnectAnswerAndFailure(t *testing.T) {
	resetConnAudit(t)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Skipf("no loopback listener: %v", err)
	}
	defer ln.Close()
	serverDone := make(chan struct{})
	go func() {
		defer close(serverDone)
		c, err := ln.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		_, _ = c.Write([]byte("hello"))
		time.Sleep(200 * time.Millisecond)
	}()

	port := uint16(ln.Addr().(*net.TCPAddr).Port)
	md := &metadata.Metadata{
		SrcIP: netip.MustParseAddr("172.19.0.1"), SrcPort: 50123,
		DstIP: netip.MustParseAddr("127.0.0.1"), DstPort: port,
	}
	proxy := &LumineProxy{}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := proxy.DialContext(ctx, md)
	if err != nil {
		t.Fatalf("DialContext: %v", err)
	}
	defer conn.Close()

	got := pollAudit(t, 0).Entries[0]
	if got.Proto != "tcp" || got.Host != "127.0.0.1" || got.Port != int(port) || got.State != auditOK ||
		got.Egress != auditEgressDirect || got.Src != auditSrcLocal || got.Leak ||
		got.Target != fmt.Sprintf("127.0.0.1:%d", port) {
		t.Fatalf("connected entry = %+v", got)
	}

	buf := make([]byte, 5)
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := conn.Read(buf); err != nil {
		t.Fatalf("read: %v", err)
	}
	if got := pollAudit(t, 0).Entries[0]; got.State != auditAnswered {
		t.Fatalf("after the first response the state is %s, want answered", got.State)
	}
	<-serverDone

	// A refused dial fails the entry with a classified error.
	dead, _ := net.Listen("tcp", "127.0.0.1:0")
	deadPort := uint16(dead.Addr().(*net.TCPAddr).Port)
	dead.Close()
	md2 := &metadata.Metadata{
		SrcIP: netip.MustParseAddr("172.19.0.1"), SrcPort: 50124,
		DstIP: netip.MustParseAddr("127.0.0.1"), DstPort: deadPort,
	}
	if _, err := proxy.DialContext(ctx, md2); err == nil {
		t.Fatal("dialing a closed port must fail")
	}
	failed := pollAudit(t, 0).Entries[1]
	if failed.State != auditFail || failed.ErrK != "refused" || failed.Err == "" || failed.Port != int(deadPort) {
		t.Fatalf("failed entry = %+v", failed)
	}
}

func TestDialContextAuditsDNSHijackAsNothing(t *testing.T) {
	resetConnAudit(t)
	dns := lumine.VPNDNSIPv4()
	ip, err := netip.ParseAddr(dns)
	if err != nil {
		t.Skipf("no VPN DNS address: %v", err)
	}
	md := &metadata.Metadata{
		SrcIP: netip.MustParseAddr("172.19.0.1"), SrcPort: 50200,
		DstIP: ip, DstPort: 53,
	}
	conn, err := (&LumineProxy{}).DialContext(context.Background(), md)
	if err == nil && conn != nil {
		conn.Close()
	}
	if env := pollAudit(t, 0); len(env.Entries) != 0 {
		t.Fatalf("hijacked DNS must not be audited, got %+v", env.Entries)
	}
}


func TestAuditFailureBackfillsDecisionFields(t *testing.T) {
	resetConnAudit(t)
	src, dst := flowAddrs(44000, 443)
	e := auditStart("tcp", src, dst)
	e.end(errors.New("owner lookup failed before planning"))
	got := pollAudit(t, 0).Entries[0]
	if got.State != auditFail || got.Src == "" || got.Mode == "" || got.Egress == "" {
		t.Fatalf("early failure lacks decision fields: %+v", got)
	}
	if got.Src != auditSrcDefault || got.Egress != auditEgressUnknown || !got.Leak {
		t.Fatalf("early failure invented a routing decision: %+v", got)
	}
}

func TestAuditRouteFailureDecision(t *testing.T) {
	for _, tc := range []struct {
		name       string
		route      int32
		wantSrc    string
		wantEgress string
		wantLeak   bool
	}{
		{"unknown owner", appRouteUnknown, auditSrcApp, auditEgressUnknown, false},
		{"default planning failure", appRouteDefault, auditSrcDefault, auditEgressUnknown, true},
		{"explicit NAT64 planning failure", appRouteNAT64, auditSrcApp, auditEgressNAT64, false},
		{"explicit WARP planning failure", appRouteWarp, auditSrcApp, auditEgressWarp, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got := auditRouteFailureDecision("example.com", tc.route)
			if got.Host != "example.com" || got.Src != tc.wantSrc || got.Egress != tc.wantEgress || got.Leak != tc.wantLeak || got.Mode == "" {
				t.Fatalf("decision = %+v, want src=%q egress=%q leak=%v", got, tc.wantSrc, tc.wantEgress, tc.wantLeak)
			}
		})
	}
}
