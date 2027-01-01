package mobile

import (
	"context"
	"errors"
	"net"
	"reflect"
	"sync"
	"testing"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
	"golang.org/x/sys/unix"
)

func connMSS(t *testing.T, c net.Conn) int {
	t.Helper()
	raw, err := c.(*net.TCPConn).SyscallConn()
	if err != nil {
		t.Fatalf("SyscallConn: %v", err)
	}
	var mss int
	var serr error
	if err := raw.Control(func(fd uintptr) {
		mss, serr = unix.GetsockoptInt(int(fd), unix.IPPROTO_TCP, unix.TCP_MAXSEG)
	}); err != nil {
		t.Fatalf("Control: %v", err)
	}
	if serr != nil {
		t.Fatalf("getsockopt TCP_MAXSEG: %v", serr)
	}
	return mss
}

func TestNAT64DialerClampsMSS(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { time.Sleep(500 * time.Millisecond); c.Close() }()
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	clamped, err := newNAT64Dialer(time.Second).DialContext(ctx, "tcp", ln.Addr().String())
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer clamped.Close()
	if mss := connMSS(t, clamped); mss <= 0 || mss > nat64MSS {
		t.Fatalf("NAT64 dialer MSS = %d, want 1..%d", mss, nat64MSS)
	}

	// Control: an ordinary dial on loopback negotiates a much larger MSS,
	// so the assertion above measures the clamp and not the environment.
	plain, err := (&net.Dialer{Timeout: time.Second}).DialContext(ctx, "tcp", ln.Addr().String())
	if err != nil {
		t.Fatalf("plain dial: %v", err)
	}
	defer plain.Close()
	if mss := connMSS(t, plain); mss <= nat64MSS {
		t.Logf("control MSS %d is not above the clamp on this host", mss)
	}
}

func TestNAT64MSSIsTheDocumentedValue(t *testing.T) {
	if nat64MSS != 1220 {
		t.Fatalf("nat64MSS = %d, want 1220", nat64MSS)
	}
}

type fakeDialer struct {
	mu    sync.Mutex
	calls []string
	fn    func(ctx context.Context, addr string) (net.Conn, error)
}

func (f *fakeDialer) DialContext(ctx context.Context, _, addr string) (net.Conn, error) {
	f.mu.Lock()
	f.calls = append(f.calls, addr)
	f.mu.Unlock()
	return f.fn(ctx, addr)
}

func (f *fakeDialer) called() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.calls...)
}

type healthReport struct {
	prefix string
	ok     bool
}

func okConn(context.Context, string) (net.Conn, error) {
	c, _ := net.Pipe()
	return c, nil
}

func failWith(err error) func(context.Context, string) (net.Conn, error) {
	return func(context.Context, string) (net.Conn, error) { return nil, err }
}

func blackhole(ctx context.Context, _ string) (net.Conn, error) {
	<-ctx.Done()
	return nil, ctx.Err()
}

func TestDialCandidatesFailsOverAndChargesOnlyRelativeFailures(t *testing.T) {
	logger := lumine.NewSessionLogger("[test]")
	targets := []string{"[n0]:443", "[n1]:443", "[n2]:443"}
	prefixes := []string{"p0", "p1", "p2"}

	var reports []healthReport
	report := func(prefix string, ok bool) { reports = append(reports, healthReport{prefix, ok}) }

	direct := &fakeDialer{fn: failWith(errors.New("direct must not be used for NAT64 nodes"))}
	nat64 := &fakeDialer{fn: func(ctx context.Context, addr string) (net.Conn, error) {
		if addr == "[n1]:443" {
			return okConn(ctx, addr)
		}
		return nil, errors.New("i/o timeout")
	}}
	conn, addr, err := dialCandidates(context.Background(), logger, targets, prefixes, direct, nat64, report)
	if err != nil {
		t.Fatalf("dialCandidates: %v", err)
	}
	conn.Close()
	if addr != "[n1]:443" {
		t.Fatalf("connected to %q, want the second node", addr)
	}
	if got := nat64.called(); !reflect.DeepEqual(got, []string{"[n0]:443", "[n1]:443"}) {
		t.Fatalf("NAT64 dialer calls = %v", got)
	}
	if len(direct.called()) != 0 {
		t.Fatalf("direct dialer used for NAT64 nodes: %v", direct.called())
	}
	want := []healthReport{{"p0", false}, {"p1", true}}
	if !reflect.DeepEqual(reports, want) {
		t.Fatalf("health reports = %v, want %v", reports, want)
	}
}

func TestDialCandidatesDoesNotCoolNodesWhenEverythingFails(t *testing.T) {
	// A dead target (poisoned DNS answer, filtered service) fails through
	// every node alike: that says nothing about any node.
	logger := lumine.NewSessionLogger("[test]")
	var reports []healthReport
	report := func(prefix string, ok bool) { reports = append(reports, healthReport{prefix, ok}) }
	timeout := errors.New("i/o timeout")
	nat64 := &fakeDialer{fn: failWith(timeout)}
	_, _, err := dialCandidates(context.Background(), logger,
		[]string{"[n0]:443", "[n1]:443"}, []string{"p0", "p1"},
		&fakeDialer{fn: failWith(timeout)}, nat64, report)
	if !errors.Is(err, timeout) {
		t.Fatalf("err = %v, want the last dial error", err)
	}
	if len(reports) != 0 {
		t.Fatalf("health reports for a flow where every candidate failed: %v", reports)
	}
	if len(nat64.called()) != 2 {
		t.Fatalf("every node must be tried, calls = %v", nat64.called())
	}
}

func TestDialCandidatesNeverChargesNodesForAnEndedContext(t *testing.T) {
	logger := lumine.NewSessionLogger("[test]")
	var reports []healthReport
	report := func(prefix string, ok bool) { reports = append(reports, healthReport{prefix, ok}) }

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	nat64 := &fakeDialer{fn: okConn}
	_, _, err := dialCandidates(ctx, logger, []string{"[n0]:443", "[n1]:443"}, []string{"p0", "p1"},
		&fakeDialer{fn: okConn}, nat64, report)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v, want context.Canceled", err)
	}
	if len(nat64.called()) != 0 || len(reports) != 0 {
		t.Fatalf("dialed %v / reported %v under a canceled context", nat64.called(), reports)
	}

	// The context expiring while the last node is dialing is not a node
	// failure either.
	ctx, cancel = context.WithTimeout(context.Background(), 40*time.Millisecond)
	defer cancel()
	reports = nil
	_, _, err = dialCandidates(ctx, logger, []string{"[n0]:443"}, []string{"p0"},
		&fakeDialer{fn: okConn}, &fakeDialer{fn: blackhole}, report)
	if err == nil {
		t.Fatal("black-holed dial must fail")
	}
	if len(reports) != 0 {
		t.Fatalf("flow deadline charged to the node: %v", reports)
	}
}

func TestDialCandidatesBlackholedNodeYieldsToNextNode(t *testing.T) {
	old := nat64NodeDialCap
	nat64NodeDialCap = 40 * time.Millisecond
	defer func() { nat64NodeDialCap = old }()

	logger := lumine.NewSessionLogger("[test]")
	var reports []healthReport
	report := func(prefix string, ok bool) { reports = append(reports, healthReport{prefix, ok}) }
	nat64 := &fakeDialer{fn: func(ctx context.Context, addr string) (net.Conn, error) {
		if addr == "[n0]:443" {
			return blackhole(ctx, addr)
		}
		return okConn(ctx, addr)
	}}

	// The flow budget is far larger than the node cap: without the cap the
	// first node would eat all of it and the second would never be dialed.
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	started := time.Now()
	conn, addr, err := dialCandidates(ctx, logger, []string{"[n0]:443", "[n1]:443"}, []string{"p0", "p1"},
		&fakeDialer{fn: okConn}, nat64, report)
	if err != nil {
		t.Fatalf("dialCandidates: %v", err)
	}
	conn.Close()
	if addr != "[n1]:443" || time.Since(started) > 2*time.Second {
		t.Fatalf("addr=%q after %v, want the second node promptly", addr, time.Since(started))
	}
	want := []healthReport{{"p0", false}, {"p1", true}}
	if !reflect.DeepEqual(reports, want) {
		t.Fatalf("health reports = %v, want %v", reports, want)
	}
}

func TestDialCandidatesLastNodeKeepsTheWholeBudget(t *testing.T) {
	old := nat64NodeDialCap
	nat64NodeDialCap = 20 * time.Millisecond
	defer func() { nat64NodeDialCap = old }()

	slow := &fakeDialer{fn: func(ctx context.Context, addr string) (net.Conn, error) {
		select {
		case <-time.After(150 * time.Millisecond):
			return okConn(ctx, addr)
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}}
	conn, _, err := dialCandidates(context.Background(), lumine.NewSessionLogger("[test]"),
		[]string{"[only]:443"}, []string{"p0"}, &fakeDialer{fn: okConn}, slow, func(string, bool) {})
	if err != nil {
		t.Fatalf("a single-node pool must not be capped: %v", err)
	}
	conn.Close()
}

func TestDialCandidatesUsesPlainDialerBeyondNodes(t *testing.T) {
	logger := lumine.NewSessionLogger("[test]")
	var reports []healthReport
	report := func(prefix string, ok bool) { reports = append(reports, healthReport{prefix, ok}) }
	direct := &fakeDialer{fn: okConn}
	nat64 := &fakeDialer{fn: failWith(errors.New("refused"))}
	conn, addr, err := dialCandidates(context.Background(), logger,
		[]string{"[n0]:443", "203.0.113.7:443"}, []string{"p0"}, direct, nat64, report)
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	if addr != "203.0.113.7:443" || !reflect.DeepEqual(direct.called(), []string{"203.0.113.7:443"}) {
		t.Fatalf("addr=%q direct calls=%v", addr, direct.called())
	}
	if !reflect.DeepEqual(reports, []healthReport{{"p0", false}}) {
		t.Fatalf("health reports = %v", reports)
	}
}

func TestLegWrapPlanFragmentsEveryNAT64Leg(t *testing.T) {
	merged := lumine.DialPlan{Policy: lumine.Policy{Mode: lumine.ModeTLSRF}}
	direct := lumine.DialPlan{Policy: lumine.Policy{Mode: lumine.ModeDirect}}
	raw := lumine.DialPlan{Policy: lumine.Policy{Mode: lumine.ModeRaw}}
	block := lumine.DialPlan{Policy: lumine.Policy{Mode: lumine.ModeBlock}}

	fragmented := func(t *testing.T, plan lumine.DialPlan) {
		t.Helper()
		p := plan.Policy
		if p.Mode != lumine.ModeTLSRF || (p.NumRecords < 2 && p.NumSegments < 2) {
			t.Fatalf("NAT64 leg is not fragmented: mode=%s records=%d segments=%d", p.Mode, p.NumRecords, p.NumSegments)
		}
	}

	t.Run("learned or policy NAT64 without any configured split", func(t *testing.T) {
		wrap, pass := legWrapPlan(merged, levelNAT64, false, false)
		if pass {
			t.Fatal("NAT64 leg must not be passthrough")
		}
		fragmented(t, wrap)
	})
	t.Run("rule mode raw is replaced on a translated leg", func(t *testing.T) {
		wrap, pass := legWrapPlan(raw, levelNAT64, false, false)
		if pass {
			t.Fatal("NAT64 leg must not be passthrough")
		}
		fragmented(t, wrap)
	})
	t.Run("explicit per-app NAT64 route", func(t *testing.T) {
		wrap, pass := legWrapPlan(direct, levelNAT64, false, true)
		if pass {
			t.Fatal("explicit NAT64 leg must not be passthrough")
		}
		fragmented(t, wrap)
	})
	t.Run("explicit per-app direct route stays untouched", func(t *testing.T) {
		wrap, pass := legWrapPlan(direct, levelDirect, false, true)
		if !pass || wrap.Policy.Mode != lumine.ModeDirect {
			t.Fatalf("explicit direct leg changed: pass=%v mode=%s", pass, wrap.Policy.Mode)
		}
	})
	t.Run("WARP legs stay untouched", func(t *testing.T) {
		if _, pass := legWrapPlan(direct, levelWarp, true, true); !pass {
			t.Fatal("WARP leg must stay passthrough")
		}
		if _, pass := legWrapPlan(merged, levelWarp, true, false); !pass {
			t.Fatal("WARP leg must stay passthrough")
		}
	})
	t.Run("direct legs keep their planned mode", func(t *testing.T) {
		wrap, pass := legWrapPlan(raw, levelDirect, false, false)
		if pass || wrap.Policy.Mode != lumine.ModeRaw {
			t.Fatalf("direct leg changed: pass=%v mode=%s", pass, wrap.Policy.Mode)
		}
	})
	t.Run("a block outranks NAT64 protection", func(t *testing.T) {
		wrap, _ := legWrapPlan(block, levelNAT64, false, false)
		if wrap.Policy.Mode != lumine.ModeBlock {
			t.Fatalf("block rule turned into %s", wrap.Policy.Mode)
		}
	})
}
