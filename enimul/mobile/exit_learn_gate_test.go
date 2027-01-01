package mobile

import (
	"context"
	"reflect"
	"syscall"
	"testing"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
)

func cloneLearnEntries(entries map[string]learnEntry) map[string]learnEntry {
	out := make(map[string]learnEntry, len(entries))
	for key, entry := range entries {
		out[key] = entry
	}
	return out
}

func TestLearnDecisionIsReadOnlyUntilResponse(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("decision.example", "203.0.113.10")

	learnState.Lock()
	beforeEntries := cloneLearnEntries(learnState.entries)
	beforeSeq := learnState.seq
	learnState.Unlock()

	level, _ := learnDecision("decision.example", "203.0.113.10")
	if level != levelNAT64 {
		t.Fatalf("decision level=%d, want NAT64", level)
	}
	learnState.Lock()
	if learnState.seq != beforeSeq || !reflect.DeepEqual(learnState.entries, beforeEntries) {
		learnState.Unlock()
		t.Fatalf("dial-time decision evolved learning state: seq %d -> %d", beforeSeq, learnState.seq)
	}
	learnState.Unlock()

	learnTouch("decision.example", "203.0.113.10")
	learnState.Lock()
	defer learnState.Unlock()
	if learnState.seq != beforeSeq+1 {
		t.Fatalf("first response did not advance exactly once: seq=%d, want %d", learnState.seq, beforeSeq+1)
	}
	entry := learnState.entries["decision.example"]
	if entry.Uses != 1 || entry.ProbeUses != 1 {
		t.Fatalf("first response counters = uses %d probe %d, want 1/1", entry.Uses, entry.ProbeUses)
	}
}

func TestLearnGraceFreezesEveryStateWrite(t *testing.T) {
	resetLearnState(t)
	learnState.Lock()
	learnState.loaded = true
	learnState.seq = 7
	learnState.entries["grace-all.example"] = learnEntry{
		Level: levelWarp, ModeShift: true, ModeWins: 2, Uses: 9,
		ProbeUses: 2, Seq: 7, UpdatedAt: time.Now().Unix(),
	}
	learnState.graceUntilUnix = time.Now().Add(time.Minute).Unix()
	beforeEntries := cloneLearnEntries(learnState.entries)
	beforeSeq := learnState.seq
	learnState.Unlock()

	learnTouch("grace-all.example", "203.0.113.30")
	recordStrongFail("grace-all.example", "203.0.113.30")
	recordWeakFail("grace-all.example")
	recordModeFail("grace-all.example")
	recordWin("grace-all.example", "203.0.113.30", levelDirect)
	recordModeWin("grace-all.example")
	recordResponse("grace-all.example", "203.0.113.30", levelDirect)

	learnState.Lock()
	defer learnState.Unlock()
	if learnState.seq != beforeSeq || !reflect.DeepEqual(learnState.entries, beforeEntries) {
		t.Fatalf("grace window allowed learning evolution: seq %d -> %d, entries=%+v", beforeSeq, learnState.seq, learnState.entries)
	}
}

func TestLearningExplicitRuleAndAppRouteExemptions(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("explicit.example", "203.0.113.40")
	plan := lumine.DialPlan{
		OriginHost: "explicit.example", RecoveredDomain: "explicit.example",
		TargetHost: "203.0.113.40",
	}
	if !learningEligibleForPlan(plan, false) {
		t.Fatal("ordinary public flow should be learning-eligible")
	}
	if got := learnedLevelForPlan(plan); got != levelNAT64 {
		t.Fatalf("ordinary learned level=%d, want NAT64", got)
	}

	plan.RuleMatched = true
	if learningEligibleForPlan(plan, false) || learnedLevelForPlan(plan) != levelDirect {
		t.Fatal("explicit RuleMatched must skip the complete learning lifecycle")
	}
	plan.RuleMatched = false
	for _, route := range []lumine.AppRoute{lumine.AppRouteDirect, lumine.AppRouteNAT64, lumine.AppRouteWarp} {
		plan.AppRoute = route
		if learningEligibleForPlan(plan, true) || learnedLevelForPlan(plan) != levelDirect {
			t.Fatalf("app route %v must skip the complete learning lifecycle", route)
		}
	}
}

// A default policy pinned to direct egress (nat64 explicitly off) is a
// decision too: the unset baseline learns, the direct baseline does not.
func TestLearningDirectBaselineIsExempt(t *testing.T) {
	resetLearnState(t)
	recordStrongFail("baseline.example", "203.0.113.50")
	plan := lumine.DialPlan{
		OriginHost: "baseline.example", RecoveredDomain: "baseline.example",
		TargetHost: "203.0.113.50",
	}
	for _, tc := range []struct {
		name  string
		nat64 lumine.TriBool
		want  bool
	}{
		{"unset baseline learns", lumine.BoolUnset, true},
		{"nat64 baseline learns", lumine.BoolTrue, true},
		{"direct baseline is exempt", lumine.BoolFalse, false},
	} {
		plan.Policy.NAT64 = tc.nat64
		if got := learningEligibleForPlan(plan, false); got != tc.want {
			t.Fatalf("%s: eligible=%v want %v", tc.name, got, tc.want)
		}
		wantLevel := levelDirect
		if tc.want {
			wantLevel = levelNAT64
		}
		if got := learnedLevelForPlan(plan); got != wantLevel {
			t.Fatalf("%s: learned level=%d want %d", tc.name, got, wantLevel)
		}
	}
}

func TestLearnFakeIPRecoveryIsNotLocalNoise(t *testing.T) {
	plan := lumine.DialPlan{
		OriginHost:      "fd66:6c75:6d69:100::1",
		RecoveredDomain: "public.example",
		TargetHost:      "93.184.216.34",
	}
	if !lumine.IsFakeIP(plan.OriginHost) {
		t.Fatal("test address must be in the fake-IPv6 range")
	}
	if learnFlowNoise(plan) {
		t.Fatal("fake-IPv6 origin must be judged by its recovered public domain/target")
	}
}

func TestLearnLocalAndNetworkNoiseIsIgnored(t *testing.T) {
	resetLearnState(t)
	for _, key := range []string{
		"127.0.0.1", "10.0.0.8", "192.168.1.20", "169.254.1.1",
		"100.64.0.8", "::1", "fc00::1", "printer.local", "localhost",
	} {
		if !learnKeyNoise(key) {
			t.Errorf("%q was not filtered as local/noise", key)
		}
	}
	for _, key := range []string{"example.com", "93.184.216.34", "2001:4860:4860::8888"} {
		if learnKeyNoise(key) {
			t.Errorf("%q was incorrectly filtered", key)
		}
	}

	recordStrongFail("127.0.0.1", "")
	recordWeakFail("printer.local")
	recordModeFail("localhost")
	learnTouch("192.168.1.20", "")
	learnState.Lock()
	defer learnState.Unlock()
	if len(learnState.entries) != 0 || learnState.seq != 0 {
		t.Fatalf("local/noise traffic evolved learning state: %+v seq=%d", learnState.entries, learnState.seq)
	}

	if !isNetworkTransitionError(syscall.ENETUNREACH) || !isNetworkTransitionError(context.Canceled) {
		t.Fatal("network transition errors must be filtered")
	}
	if isNetworkTransitionError(syscall.ECONNREFUSED) || !isDialBlockError(context.DeadlineExceeded) {
		t.Fatal("dial refusal/timeout classification changed unexpectedly")
	}
	if !isTransferFailureError(context.DeadlineExceeded) || !isTransferFailureError(syscall.ECONNRESET) {
		t.Fatal("handshake timeout/reset must remain failure evidence")
	}
	if isTransferFailureError(context.Canceled) {
		t.Fatal("canceled socket teardown must not become transfer evidence")
	}
}
