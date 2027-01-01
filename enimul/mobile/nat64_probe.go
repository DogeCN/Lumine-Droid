package mobile

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"net"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
)

// TestNAT64Node probes the same NAT64 mapping used by the running node
// pool. The prefix comes from LumineConfig.nat64_nodes in the Android UI;
// this function deliberately does not keep a second node registry.
func TestNAT64Node(prefix string) (ret string) {
	result := struct {
		OK    bool   `json:"ok"`
		RTTMS int64  `json:"rtt_ms,omitempty"`
		Error string `json:"error,omitempty"`
	}{}
	defer func() {
		if r := recover(); r != nil {
			result.OK = false
			result.RTTMS = 0
			result.Error = fmt.Sprintf("NAT64 probe panic: %v", r)
			mainLogger.Error("NAT64 probe panic: ", r)
		}
		data, err := json.Marshal(result)
		if err != nil {
			ret = `{"ok":false,"error":"failed to serialize NAT64 probe"}`
			return
		}
		ret = string(data)
	}()

	targets := []struct {
		ip         string
		serverName string
	}{
		{ip: "1.1.1.1", serverName: "one.one.one.one"},
		{ip: "8.8.8.8", serverName: "dns.google"},
		{ip: "9.9.9.9", serverName: "dns.quad9.net"},
	}
	var bestRTT int64 = -1
	var canonical string
	var lastErr error
	for _, target := range targets {
		mapped, nodePrefix, err := lumine.NAT64MapAddress(target.ip, prefix)
		if err != nil {
			lastErr = err
			break
		}
		if canonical == "" {
			canonical = nodePrefix
		}
		rtt, err := probeNAT64TLS(mapped, target.serverName)
		if err != nil {
			lastErr = err
			continue
		}
		ms := rtt.Milliseconds()
		if bestRTT < 0 || ms < bestRTT {
			bestRTT = ms
		}
	}

	result.OK = bestRTT >= 0
	if result.OK {
		result.RTTMS = bestRTT
	} else if lastErr != nil {
		result.Error = lastErr.Error()
	} else {
		result.Error = "no NAT64 candidates"
	}
	if canonical != "" {
		lumine.ReportNAT64DialResult(canonical, result.OK)
	}
	return ""
}

func probeNAT64TLS(mappedIP, serverName string) (time.Duration, error) {
	started := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	dialer := &net.Dialer{}
	conn, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(mappedIP, "443"))
	if err != nil {
		return 0, err
	}
	tlsConn := tls.Client(conn, &tls.Config{ServerName: serverName, MinVersion: tls.VersionTLS12})
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		_ = tlsConn.Close()
		return 0, err
	}
	_ = tlsConn.Close()
	return time.Since(started), nil
}
