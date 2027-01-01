package core

import (
	"net"
	"testing"
)

func TestPlanRequestRecoveredIPRuleRemainsExplicit(t *testing.T) {
	withDialPlanFixtures(t)
	fakeIP, err := defaultFakeIPv4Store.Allocate("ip-rule.example", 0)
	if err != nil {
		t.Fatal(err)
	}
	ipMatcher.Load().Insert(fakeIP, &Policy{Mode: ModeDirect, Host: unsetString, MapTo: unsetString, Port: unsetInt})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 80))

	plan, err := PlanRequest(RequestContext{Host: fakeIP, Port: 443, AppRoute: AppRouteDirect}, testLogger)
	if err != nil {
		t.Fatal(err)
	}
	if !plan.RuleMatched || !plan.MatchedIP {
		t.Fatalf("recovered IP rule was lost: %+v", plan)
	}
}

func TestPlanRequestRecoveredIPBlockPrecedesAppRoute(t *testing.T) {
	withDialPlanFixtures(t)
	fakeIP, err := defaultFakeIPv4Store.Allocate("ip-block.example", 0)
	if err != nil {
		t.Fatal(err)
	}
	ipMatcher.Load().Insert(fakeIP, &Policy{Mode: ModeBlock, Host: unsetString, MapTo: unsetString, Port: unsetInt})

	plan, err := PlanRequest(RequestContext{Host: fakeIP, Port: 443, AppRoute: AppRouteWarp}, testLogger)
	if err != nil {
		t.Fatal(err)
	}
	if !plan.Blocked || !plan.RuleMatched {
		t.Fatalf("recovered IP Block was bypassed: %+v", plan)
	}
}

func TestPlanRequestAppRouteMarksResolvedIPRule(t *testing.T) {
	withDialPlanFixtures(t)
	const target = "203.0.113.90"
	ipMatcher.Load().Insert(target, &Policy{Mode: ModeDirect, Host: unsetString, MapTo: unsetString, Port: unsetInt})
	stubDNSExchangeA(net.ParseIP(target))

	plan, err := PlanRequest(RequestContext{Host: "resolved-ip.example", Port: 443, AppRoute: AppRouteDirect}, testLogger)
	if err != nil {
		t.Fatal(err)
	}
	if !plan.RuleMatched || !plan.MatchedIP {
		t.Fatalf("resolved IP rule was lost: %+v", plan)
	}
}

func TestPlanRequestExplicitBlockPrecedesAppRoute(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("blocked-app.example", &Policy{
		Mode: ModeBlock, Host: unsetString, MapTo: unsetString, Port: unsetInt,
	})

	for _, route := range []AppRoute{AppRouteDirect, AppRouteNAT64, AppRouteWarp} {
		plan, err := PlanRequest(RequestContext{
			Host: "blocked-app.example", Port: 443, AppRoute: route,
		}, testLogger)
		if err != nil {
			t.Fatalf("route %v returned error: %v", route, err)
		}
		if !plan.Blocked {
			t.Errorf("route %v bypassed explicit Block", route)
		}
	}
}

func TestPlanRequestAppRouteWarpIgnoresRuleDestinationTransforms(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("warp-app.example", &Policy{
		Mode: ModeWarp, Host: "203.0.113.99", MapTo: "198.51.100.99",
		NAT64: BoolTrue, Port: 8443,
	})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 10))

	fakeIP, err := defaultFakeIPv4Store.Allocate("warp-app.example", 0)
	if err != nil {
		t.Fatal(err)
	}
	plan, err := PlanRequest(RequestContext{
		Host: fakeIP, Port: 443, AppRoute: AppRouteWarp,
	}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.Blocked {
		t.Fatal("unexpected block")
	}
	if plan.TargetHost != "203.0.113.10" {
		t.Fatalf("TargetHost = %q, want pure DNS answer, not pin/map_to", plan.TargetHost)
	}
	if plan.TargetPort != 443 {
		t.Fatalf("TargetPort = %d, app route must retain original port", plan.TargetPort)
	}
	if plan.Policy.Mode != ModeWarp || plan.Policy.NAT64.IsTrue() {
		t.Fatalf("unexpected WARP policy: mode=%v nat64=%v", plan.Policy.Mode, plan.Policy.NAT64)
	}
	if len(plan.TargetCandidates) != 0 {
		t.Fatalf("WARP plan must not carry pin/NAT64 candidates: %v", plan.TargetCandidates)
	}
}

func TestPlanRequestAppRouteDirectOverridesRuleEgress(t *testing.T) {
	withDialPlanFixtures(t)
	domainMatcher.Load().Add("direct-app.example", &Policy{
		Mode: ModeWarp, Host: "203.0.113.99", MapTo: "198.51.100.99",
	})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 11))

	plan, err := PlanRequest(RequestContext{
		Host: "direct-app.example", Port: 443, AppRoute: AppRouteDirect,
	}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.TargetHost != "203.0.113.11" || plan.Policy.Mode != ModeDirect {
		t.Fatalf("direct app plan = %+v, want clean direct target", plan)
	}
	if plan.Policy.NAT64.IsTrue() || len(plan.TargetCandidates) != 0 {
		t.Fatalf("direct app plan retained NAT64/pin candidates: %+v", plan)
	}
}

func TestPlanRequestAppRouteNAT64UsesOriginalIPv4AndPool(t *testing.T) {
	withDialPlanFixtures(t)
	const prefix = "2001:67c:2960:6464::"
	setNAT64Nodes([]NAT64Node{{Name: "test", Prefix: prefix}})
	t.Cleanup(func() { setNAT64Nodes(nil) })
	domainMatcher.Load().Add("nat64-app.example", &Policy{
		Mode: ModeWarp, Host: "203.0.113.99", MapTo: "198.51.100.99",
	})
	stubDNSExchangeA(net.IPv4(203, 0, 113, 70))

	plan, err := PlanRequest(RequestContext{
		Host: "nat64-app.example", Port: 443, AppRoute: AppRouteNAT64,
	}, testLogger)
	if err != nil {
		t.Fatalf("PlanRequest returned error: %v", err)
	}
	if plan.TargetHost != "203.0.113.70" {
		t.Fatalf("TargetHost = %q, want original resolved IPv4", plan.TargetHost)
	}
	if !plan.Policy.NAT64.IsTrue() {
		t.Fatal("NAT64 app route did not opt into the pool")
	}
	if len(plan.TargetCandidates) != 1 || plan.TargetCandidates[0] != "[2001:67c:2960:6464::cb00:7146]:443" {
		t.Fatalf("TargetCandidates = %v", plan.TargetCandidates)
	}
	if len(plan.NAT64Prefixes) != 1 || plan.NAT64Prefixes[0] != prefix+"/96" {
		t.Fatalf("NAT64Prefixes = %v", plan.NAT64Prefixes)
	}
}
