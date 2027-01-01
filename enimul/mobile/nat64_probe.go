package mobile

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"net"
	"strconv"
	"sync"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
	"github.com/lzpls/enimul/internal/log"
)

// A NAT64 node is probed the way traffic reaches it: through the same
// MSS-clamped dialer as live flows, with the ClientHello sent under the
// policy a NAT64 leg really gets (record fragmentation, never an unsplit
// plaintext-SNI hello, which translated paths reset). Each target is also
// probed without SNI as a reference, so a failure can be told apart: the
// node is down, or only the SNI is being filtered.
const (
	nat64ProbeDialTimeout      = 3 * time.Second
	nat64ProbeHandshakeTimeout = 3 * time.Second

	// nat64ModeFragmented is the headline mode: the result of a probe is
	// its availability under the current policy.
	nat64ModeFragmented = "tls-rf"
	nat64ModeNoSNI      = "no_sni"

	nat64HintSNIFiltered = "sni_filtered"
)

var nat64ProbeTargets = []struct {
	ip         string
	serverName string
}{
	{ip: "1.1.1.1", serverName: "one.one.one.one"},
	{ip: "8.8.8.8", serverName: "dns.google"},
	{ip: "9.9.9.9", serverName: "dns.quad9.net"},
}

type nat64ModeResult struct {
	OK    bool   `json:"ok"`
	RTTMS int64  `json:"rtt_ms,omitempty"`
	Error string `json:"error,omitempty"`
}

// nat64ProbeResult is the JSON returned to the UI. ok, rtt_ms and error
// are the headline mode's result (the policy probe); modes adds every
// mode for comparison.
type nat64ProbeResult struct {
	OK    bool                       `json:"ok"`
	RTTMS int64                      `json:"rtt_ms,omitempty"`
	Error string                     `json:"error,omitempty"`
	Mode  string                     `json:"mode"`
	Modes map[string]nat64ModeResult `json:"modes,omitempty"`
	Hint  string                     `json:"hint,omitempty"`
}

// nat64Prober holds everything a probe depends on, so tests can point it at
// a local listener.
type nat64Prober struct {
	dialer  contextDialer
	policy  lumine.Policy
	logger  log.Logger
	roots   *x509.CertPool // nil: system roots
	dialTO  time.Duration
	shakeTO time.Duration
}

func newNAT64Prober() *nat64Prober {
	return &nat64Prober{
		dialer:  newNAT64Dialer(nat64ProbeDialTimeout),
		policy:  lumine.NAT64DefaultFragmentPolicy(),
		logger:  lumine.NewSessionLogger("[nat64-probe]"),
		dialTO:  nat64ProbeDialTimeout,
		shakeTO: nat64ProbeHandshakeTimeout,
	}
}

// probeOnce dials addr and completes a TLS handshake under mode. Dialing and
// handshaking have separate budgets, so a slow connect cannot starve the
// handshake that follows it.
func (p *nat64Prober) probeOnce(mode, addr, serverName string) (time.Duration, error) {
	started := time.Now()
	dialCtx, cancelDial := context.WithTimeout(context.Background(), p.dialTO)
	conn, err := p.dialer.DialContext(dialCtx, "tcp", addr)
	cancelDial()
	if err != nil {
		return 0, fmt.Errorf("connect: %w", err)
	}
	defer conn.Close()

	cfg := &tls.Config{ServerName: serverName, MinVersion: tls.VersionTLS12, RootCAs: p.roots}
	var wire net.Conn = conn
	switch mode {
	case nat64ModeFragmented:
		host, port, _ := net.SplitHostPort(addr)
		portNum, _ := strconv.Atoi(port)
		wire = lumine.WrapTCPConn(conn, lumine.DialPlan{
			OriginHost: serverName,
			TargetHost: host,
			TargetPort: portNum,
			Policy:     p.policy,
		}, p.logger)
	case nat64ModeNoSNI:
		// A server name that is an IP literal is never sent as SNI.
		// Reachability only: no application data is exchanged.
		cfg.InsecureSkipVerify = true
	default:
		return 0, fmt.Errorf("unknown probe mode %q", mode)
	}

	shakeCtx, cancelShake := context.WithTimeout(context.Background(), p.shakeTO)
	defer cancelShake()
	if err := tls.Client(wire, cfg).HandshakeContext(shakeCtx); err != nil {
		return 0, fmt.Errorf("handshake: %w", err)
	}
	return time.Since(started), nil
}

type nat64Job struct {
	mode       string
	addr       string
	serverName string
}

type nat64Outcome struct {
	rtt time.Duration
	err error
}

// probeNode probes every target in every mode concurrently (each bounded by
// its own dial and handshake budgets) and folds the outcomes. canonical is
// the node's pool prefix, for health reporting.
func (p *nat64Prober) probeNode(prefix string) (result nat64ProbeResult, canonical string) {
	result.Mode = nat64ModeFragmented
	var jobs []nat64Job
	for _, target := range nat64ProbeTargets {
		mapped, nodePrefix, err := lumine.NAT64MapAddress(target.ip, prefix)
		if err != nil {
			result.Error = err.Error()
			return result, canonical
		}
		canonical = nodePrefix
		addr := net.JoinHostPort(mapped, "443")
		jobs = append(jobs,
			nat64Job{mode: nat64ModeFragmented, addr: addr, serverName: target.serverName},
			nat64Job{mode: nat64ModeNoSNI, addr: addr, serverName: target.ip},
		)
	}

	outcomes := make([]nat64Outcome, len(jobs))
	var wg sync.WaitGroup
	for i, job := range jobs {
		wg.Add(1)
		go func() {
			defer wg.Done()
			defer func() {
				if r := recover(); r != nil {
					outcomes[i] = nat64Outcome{err: fmt.Errorf("NAT64 probe panic: %v", r)}
					mainLogger.Error("NAT64 probe panic: ", r)
				}
			}()
			rtt, err := p.probeOnce(job.mode, job.addr, job.serverName)
			outcomes[i] = nat64Outcome{rtt: rtt, err: err}
		}()
	}
	wg.Wait()

	return summarizeNAT64Probe(jobs, outcomes), canonical
}

// summarizeNAT64Probe builds the UI result: the headline is the policy
// probe; the hint marks a node that answers without SNI only.
func summarizeNAT64Probe(jobs []nat64Job, outcomes []nat64Outcome) nat64ProbeResult {
	result := nat64ProbeResult{Mode: nat64ModeFragmented, Modes: foldNAT64Outcomes(jobs, outcomes)}
	headline := result.Modes[nat64ModeFragmented]
	result.OK, result.RTTMS, result.Error = headline.OK, headline.RTTMS, headline.Error
	if !result.OK && result.Modes[nat64ModeNoSNI].OK {
		result.Hint = nat64HintSNIFiltered
	}
	return result
}

// foldNAT64Outcomes reduces per-target outcomes to one result per mode: a
// mode passes when any target completed, with the best RTT; otherwise it
// reports the first target's error, in probe-target order.
func foldNAT64Outcomes(jobs []nat64Job, outcomes []nat64Outcome) map[string]nat64ModeResult {
	byMode := map[string]nat64ModeResult{}
	for i := range jobs {
		mode, out := jobs[i].mode, outcomes[i]
		cur, seen := byMode[mode]
		switch {
		case out.err == nil:
			ms := out.rtt.Milliseconds()
			if !cur.OK || ms < cur.RTTMS {
				cur = nat64ModeResult{OK: true, RTTMS: ms}
			}
		case !seen:
			cur = nat64ModeResult{Error: out.err.Error()}
		}
		byMode[mode] = cur
	}
	return byMode
}

// TestNAT64Node probes the NAT64 node with the given prefix (from
// LumineConfig.nat64_nodes) and returns a JSON nat64ProbeResult. Only the
// headline policy probe feeds the node pool's health; the reference probe is
// diagnostic. It deliberately does not keep a second node registry.
func TestNAT64Node(prefix string) (ret string) {
	result := nat64ProbeResult{Mode: nat64ModeFragmented}
	defer func() {
		if r := recover(); r != nil {
			result = nat64ProbeResult{
				Mode:  nat64ModeFragmented,
				Error: fmt.Sprintf("NAT64 probe panic: %v", r),
			}
			mainLogger.Error("NAT64 probe panic: ", r)
		}
		data, err := json.Marshal(result)
		if err != nil {
			ret = `{"ok":false,"error":"failed to serialize NAT64 probe"}`
			return
		}
		ret = string(data)
	}()

	res, canonical := newNAT64Prober().probeNode(prefix)
	result = res
	if !result.OK && result.Error == "" {
		result.Error = "no NAT64 candidates"
	}
	if canonical != "" {
		lumine.ReportNAT64DialResult(canonical, result.OK)
	}
	return ""
}
