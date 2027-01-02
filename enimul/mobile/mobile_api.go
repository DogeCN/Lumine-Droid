package mobile

import (
	"encoding/json"
	"fmt"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"time"

	lumine "github.com/lzpls/enimul/internal/core"
	"github.com/lzpls/enimul/internal/dial"
	"github.com/lzpls/enimul/internal/log"

	"github.com/xjasonlyu/tun2socks/v2/engine"
)

var (
	workingDir   string
	workingDirMu sync.RWMutex
	mu           sync.Mutex
	isRunning    bool

	// pendingEngineStop signals completion of the most recent bounded
	// engine stop (StopLumine caps its wait). StartLumine waits for it
	// before touching the engine again, so rapid stop->start toggling
	// cannot race engine teardown.
	pendingEngineStop chan struct{}

	// Log management
	logMu      sync.Mutex
	logEntries []string
	maxLogs    = 500
	mainLogger log.Logger
)

func init() {
	mainLogger = lumine.NewSessionLogger("")
	// DNS upstreams marked via_warp dial through the WARP route.
	lumine.SetWarpDialer(mobileWarpDialer{})
}

func pushLog(msg string) {
	logMu.Lock()
	defer logMu.Unlock()
	logEntries = append(logEntries, msg)
	if len(logEntries) > maxLogs {
		logEntries = logEntries[1:]
	}
}

type LogWriter struct{}

func (w *LogWriter) Write(p []byte) (n int, err error) {
	pushLog(string(p))
	writeSessionLog(p)
	return len(p), nil
}

func GetLogs() string {
	logMu.Lock()
	defer logMu.Unlock()
	if len(logEntries) == 0 {
		return ""
	}
	var builder strings.Builder
	for _, l := range logEntries {
		builder.WriteString(l)
	}
	logEntries = nil
	return builder.String()
}

func clearLogsLocked() {
	logEntries = nil
}

func getWorkingDir() string {
	workingDirMu.RLock()
	defer workingDirMu.RUnlock()
	return workingDir
}

func SetWorkingDir(dir string) {
	workingDirMu.Lock()
	defer workingDirMu.Unlock()
	workingDir = dir
}

// safeConfigNameChars is the allowlist for configName characters (E10).
// Only [A-Za-z0-9_-] is permitted to prevent path traversal via filepath.Join.
const safeConfigNameChars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-"

// isSafeConfigName returns true if name contains only characters from safeConfigNameChars
// and is non-empty.
func isSafeConfigName(name string) bool {
	if len(name) == 0 {
		return false
	}
	for _, r := range name {
		if !strings.ContainsRune(safeConfigNameChars, r) {
			return false
		}
	}
	return true
}

func StartLumine(fd int, configName string) (ret string) {
	mu.Lock()
	defer mu.Unlock()
	defer func() {
		if r := recover(); r != nil {
			ret = fmt.Sprintf("start panic recovered: %v", r)
			mainLogger.Error("StartLumine panic recovered: ", r)
		}
	}()

	if getWorkingDir() == "" {
		return "working directory not set"
	}
	if isRunning {
		return ""
	}
	redirectRuntimeStderr()

	// A previous bounded stop may still be draining the engine in its
	// goroutine (StopLumine caps its wait at 5s). Starting the engine
	// concurrently races that teardown and can abort the process —
	// wait for it (bounded) before touching the engine again.
	if pendingEngineStop != nil {
		select {
		case <-pendingEngineStop:
		case <-time.After(10 * time.Second):
			mainLogger.Error("previous engine stop still pending after 10s; starting anyway")
		}
		pendingEngineStop = nil
	}

	// E10: validate configName to prevent path traversal — only [A-Za-z0-9_-] allowed
	if !isSafeConfigName(configName) {
		return fmt.Sprintf("invalid config name: %q (only [A-Za-z0-9_-] allowed)", configName)
	}

	logMu.Lock()
	clearLogsLocked()
	logMu.Unlock()

	lumine.ResetStats()
	// Every session starts with a fresh connection audit.
	connAudit.clear()

	configPath := filepath.Join(getWorkingDir(), configName+".json")

	_, _, err := lumine.LoadConfig(configPath)
	if err != nil {
		return fmt.Sprintf("load config error: %v", err)
	}

	// LoadConfig sets its configured output (normally stdout), so install the
	// persistent mobile log writer after it has completed.
	lumine.SetLogWriter(&LogWriter{})
	setLogFilesEnabled(true)
	mainLogger.Info("Lumine mobile starting...")

	engine.SetCustomProxy(&LumineProxy{})

	// The passed fd is the VpnService PFD's own fd, owned by the
	// Java side, which closes it exactly once after StopLumine.
	// Go must never close this fd
	// number: raw Go closes bypass fdsan bookkeeping, and when
	// the number is later reused by a tracked allocation fdsan
	// aborts the process with a spurious double-close (the
	// silent death on Stop captured in 66-1 exports). The fork's
	// FD.Close is a no-op for the fd for the same reason.
	mainLogger.Info(fmt.Sprintf("tun fd provenance: engine_fd=%d (Java-owned PFD fd, closed by Java side once)", fd))

	// Install the freeze before the engine can emit its first flow;
	// startup traffic must not race learnEngineStarted.
	learnEngineStarted()

	engine.Insert(&engine.Key{
		Device:   fmt.Sprintf("fd://%d", fd),
		LogLevel: "debug",
		MTU:      1500,
	})
	if err = engine.StartErr(); err != nil {
		engine.ClearCustomProxy()
		return fmt.Sprintf("engine start error: %v", err)
	}
	isRunning = true
	applyWarpSwitch()

	return ""
}

func StopLumine() {
	mu.Lock()
	defer mu.Unlock()
	defer func() {
		if r := recover(); r != nil {
			mainLogger.Error("StopLumine panic recovered: ", r)
		}
	}()

	if !isRunning {
		stopWarpRoute()
		SetAppRouteResolver(nil)
		return
	}

	// Detach the WARP route first: its probe/recovery goroutines and
	// SOCKS sessions otherwise keep running (and racing client.Stop)
	// while the engine tears down, which could abort the process
	// mid-shutdown. Then bound the engine stop: tun2socks drains
	// queued connections and can block for many seconds; a stuck
	// stop must never wedge shutdown (callers block on this JNI
	// call, and a wedged stop looks like a frozen then dying app).
	// A panic raised by the engine stop is recovered in its own
	// goroutine instead of killing the process. Trade-off: after a
	// timeout the engine goroutine may still be finishing while the
	// next start proceeds — rare, and far better than a dead stop.
	stopWarpRoute()
	// Clear the proxy override while _engineMu is still free: after
	// the timeout below, the draining engine stop holds that mutex
	// until its netstack empties, so clearing there would block for
	// as long as the drain takes (observed ~117s during a network
	// outage). In-flight dials during the drain fall back to the
	// default dialer, which is fine while shutting down.
	engine.ClearCustomProxy()
	engineStopped := make(chan struct{})
	pendingEngineStop = engineStopped
	go func() {
		defer func() {
			if r := recover(); r != nil {
				msg := fmt.Sprintf("engine stop panic recovered: %v\n%s", r, debug.Stack())
				mainLogger.Error(msg)
				writeSessionLog([]byte(msg + "\n"))
			}
			close(engineStopped)
		}()
		_ = engine.StopErr()
	}()
	select {
	case <-engineStopped:
	case <-time.After(5 * time.Second):
		mainLogger.Error("engine stop did not finish within 5s; proceeding with shutdown")
	}
	SetAppRouteResolver(nil)
	lumine.StopIPPools()
	dial.StopLocalAddrMonitor()
	isRunning = false
	lumine.SetLogWriter(nil)
	closeSessionLog()
}

// ReloadLumine hot-swaps the running core's configuration (policies,
// DNS, NAT64 pool, TTL probing) from the saved config file without
// dropping the TUN interface or established connections. It is a
// no-op when the core is not running. Callers must persist and
// validate the config first (see CheckConfig / repository save paths);
// if the load fails midway the in-core state may be partially applied,
// so surface the error and fall back to a full restart.
func ReloadLumine(configName string) (ret string) {
	mu.Lock()
	defer mu.Unlock()
	defer func() {
		if r := recover(); r != nil {
			ret = fmt.Sprintf("reload panic recovered: %v", r)
			mainLogger.Error("ReloadLumine panic recovered: ", r)
		}
	}()

	if !isRunning {
		return ""
	}
	if !isSafeConfigName(configName) {
		return fmt.Sprintf("invalid config name: %q (only [A-Za-z0-9_-] allowed)", configName)
	}

	configPath := filepath.Join(getWorkingDir(), configName+".json")
	if _, _, err := lumine.LoadConfig(configPath); err != nil {
		return fmt.Sprintf("reload config error: %v", err)
	}
	if err := lumine.ResetRuntimeState(); err != nil {
		return fmt.Sprintf("reload config reset error: %v", err)
	}
	// LoadConfig just reset the core log writer to the config's output
	// (stdout by default) — reinstall the mobile session writer or
	// every hot reload silently freezes the persisted log file for
	// the rest of the session (observed 05:02: the file froze at a
	// mid-session save while traffic kept flowing).
	lumine.SetLogWriter(&LogWriter{})
	setLogFilesEnabled(true)
	applyWarpSwitch()
	mainLogger.Info("config reloaded: ", configName)
	return ""
}

func IsRunning() bool {
	mu.Lock()
	defer mu.Unlock()
	return isRunning
}

func CheckConfig(jsonContent string) string {
	var conf lumine.Config
	if err := json.Unmarshal([]byte(jsonContent), &conf); err != nil {
		return fmt.Sprintf("invalid json: %v", err)
	}
	return ""
}

func GetVersion() string {
	return "enimul-" + lumine.Version + "-android"
}

func HelloSplice() string {
	if runtime.GOOS == "linux" {
		return "Splice is available on Linux/Android"
	}
	return "Splice is NOT available on " + runtime.GOOS
}

func GetStats() string {
	return lumine.SnapshotStats().JSON()
}

// GetLearnedEntries returns the learned-egress table as a JSON
// array (see LearnedEntryExport) for the monitor screen.
func GetLearnedEntries() string {
	entries := LearnedEntriesSnapshot()
	if entries == nil {
		return "[]"
	}
	b, err := json.Marshal(entries)
	if err != nil {
		return "[]"
	}
	return string(b)
}

// TestDNSUpstream queries a signed known-answer domain using the selected transport.
func TestDNSUpstream(upstreamType, addr string) string {
	return TestDNSUpstreamWithBootstrap(upstreamType, addr, "")
}

// TestDNSUpstreamWithBootstrap additionally pins DoH dialing to a bootstrap IP
// without changing the endpoint hostname used for TLS verification.
func TestDNSUpstreamWithBootstrap(upstreamType, addr, bootstrapIP string) string {
	return probeDNSUpstreamJSON(lumine.DNSUpstream{
		Type:        upstreamType,
		Addr:        addr,
		BootstrapIP: bootstrapIP,
	})
}

// TestDNSUpstreamViaWarp probes like TestDNSUpstreamWithBootstrap but
// the connection goes through the WARP tunnel, matching how a
// via_warp-configured node is actually used.
func TestDNSUpstreamViaWarp(upstreamType, addr, bootstrapIP string) string {
	return probeDNSUpstreamJSON(lumine.DNSUpstream{
		Type:        upstreamType,
		Addr:        addr,
		BootstrapIP: bootstrapIP,
		ViaWarp:     true,
	})
}

func probeDNSUpstreamJSON(upstream lumine.DNSUpstream) (ret string) {
	defer func() {
		if r := recover(); r != nil {
			ret = `{"ok":false,"error":"probe panic recovered"}`
			mainLogger.Error("DNS probe panic recovered: ", r)
		}
	}()
	result := struct {
		OK       bool     `json:"ok"`
		RTTMS    int64    `json:"rtt_ms"`
		Answers  []string `json:"answers,omitempty"`
		DNSSECAD bool     `json:"dnssec_ad"`
		Error    string   `json:"error,omitempty"`
	}{}
	probe, err := lumine.ProbeDNSUpstreamDetailed(upstream)
	if err != nil {
		result.Error = err.Error()
	} else {
		result.OK = true
		result.RTTMS = probe.RTT.Milliseconds()
		result.Answers = probe.Answers
		result.DNSSECAD = probe.DNSSECAD
	}
	data, marshalErr := json.Marshal(result)
	if marshalErr != nil {
		return `{"ok":false,"error":"failed to serialize probe result"}`
	}
	return string(data)
}

func OnNetworkChanged() string {
	// A network transition can invalidate in-flight dials and WARP
	// readiness. Freeze all learning writes while those errors settle.
	learnEngineStarted()
	return onNetworkChanged(lumine.ResetRuntimeState)
}

func onNetworkChanged(reset func() error) string {
	if err := reset(); err != nil {
		mainLogger.Error("network changed: reset runtime state: ", err)
		return fmt.Sprintf("network changed: reset runtime state: %v", err)
	}
	mainLogger.Info("network changed: runtime caches cleared")
	return ""
}

func SetLogFileEnabled(enabled bool) {
	setLogFilesEnabled(enabled)
}

func LogFilePath() string {
	dir := getWorkingDir()
	if dir == "" {
		return ""
	}
	return filepath.Join(dir, "logs")
}
