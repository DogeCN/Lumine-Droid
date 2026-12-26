package mobile

import (
	"encoding/json"
	"fmt"
	"path/filepath"
	"runtime"
	"strings"
	"sync"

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

	// Log management
	logMu      sync.Mutex
	logRing    [2048]logRecord
	logHead    int
	logCount   int
	logSeq     int64
	logDropped int64
	mainLogger log.Logger
)

func init() {
	mainLogger = lumine.NewSessionLogger("")
}

type logRecord struct {
	Sequence int64  `json:"sequence"`
	Line     string `json:"line"`
}

type logBatch struct {
	Cursor  int64       `json:"cursor"`
	Dropped int64       `json:"dropped"`
	Entries []logRecord `json:"entries"`
}

func pushLog(msg string) {
	msg = strings.TrimRight(msg, "\r\n")
	if msg == "" {
		return
	}
	logMu.Lock()
	defer logMu.Unlock()
	logSeq++
	if logCount == len(logRing) {
		logRing[logHead] = logRecord{Sequence: logSeq, Line: msg}
		logHead = (logHead + 1) % len(logRing)
		logDropped++
		return
	}
	index := (logHead + logCount) % len(logRing)
	logRing[index] = logRecord{Sequence: logSeq, Line: msg}
	logCount++
}

type logWriter struct{}

func (w *logWriter) Write(p []byte) (n int, err error) {
	pushLog(string(p))
	writeSessionLog(p)
	return len(p), nil
}

func GetLogsSince(cursor int64) string {
	logMu.Lock()
	firstSequence := int64(0)
	if logCount > 0 {
		firstSequence = logRing[logHead].Sequence
	}
	batch := logBatch{Cursor: logSeq, Entries: make([]logRecord, 0, min(logCount, 512))}
	if firstSequence > 0 && cursor < firstSequence-1 {
		batch.Dropped = firstSequence - 1 - cursor
		cursor = firstSequence - 1
	}
	for i := 0; i < logCount && len(batch.Entries) < 512; i++ {
		record := logRing[(logHead+i)%len(logRing)]
		if record.Sequence > cursor {
			batch.Entries = append(batch.Entries, record)
		}
	}
	if len(batch.Entries) > 0 {
		batch.Cursor = batch.Entries[len(batch.Entries)-1].Sequence
	}
	logMu.Unlock()
	encoded, err := json.Marshal(batch)
	if err != nil {
		return `{"cursor":0,"dropped":0,"entries":[]}`
	}
	return string(encoded)
}

func clearLogsLocked() {
	logHead = 0
	logCount = 0
	logSeq = 0
	logDropped = 0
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

func StartLumine(fd int, configName string) string {
	mu.Lock()
	defer mu.Unlock()

	if getWorkingDir() == "" {
		return "working directory not set"
	}
	if isRunning {
		return ""
	}

	// E10: validate configName to prevent path traversal — only [A-Za-z0-9_-] allowed
	if !isSafeConfigName(configName) {
		return fmt.Sprintf("invalid config name: %q (only [A-Za-z0-9_-] allowed)", configName)
	}

	logMu.Lock()
	clearLogsLocked()
	logMu.Unlock()

	lumine.ResetStats()

	configPath := filepath.Join(getWorkingDir(), configName+".json")

	_, _, err := lumine.LoadConfig(configPath)
	if err != nil {
		return fmt.Sprintf("load config error: %v", err)
	}

	// LoadConfig sets its configured output (normally stdout), so install the
	// persistent mobile log writer after it has completed.
	lumine.EnableHotReload()
	lumine.SetLogWriter(&logWriter{})
	mainLogger.Info("Lumine mobile starting...")

	engine.SetCustomProxy(&lumineProxy{})

	// The engine's fdbased device takes the raw fd and closes it with a raw
	// close(2), which bypasses Android's fdsan ownership bookkeeping. Passing
	// the VpnService fd directly would leave a stale ownership tag that trips
	// fdsan later when the fd number is reused. Duplicate the fd first so the
	// engine owns an untagged copy; the original is closed by the Java side.
	tunFd, err := dupFd(fd)
	if err != nil {
		lumine.SetLogWriter(nil)
		lumine.DisableHotReload()
		closeSessionLog()
		return fmt.Sprintf("dup tun fd error: %v", err)
	}
	mainLogger.Info(fmt.Sprintf("tun fd provenance: original=%d engine_dup=%d (untagged, closed by engine on stop)", fd, tunFd))

	engine.Insert(&engine.Key{
		Device:   fmt.Sprintf("fd://%d", tunFd),
		LogLevel: "debug",
		MTU:      1500,
	})
	if err = engine.StartErr(); err != nil {
		engine.ClearCustomProxy()
		_ = closeFd(tunFd)
		lumine.SetLogWriter(nil)
		lumine.DisableHotReload()
		closeSessionLog()
		return fmt.Sprintf("engine start error: %v", err)
	}
	isRunning = true
	startWarpRoute(getWorkingDir())

	return ""
}

func StopLumine() {
	mu.Lock()
	defer mu.Unlock()

	if !isRunning {
		stopWarpRoute()
		SetAppRouteResolver(nil)
		SetWarpRoutingEnabled(false)
		return
	}

	_ = engine.StopErr()
	engine.ClearCustomProxy()
	stopWarpRoute()
	SetAppRouteResolver(nil)
	SetWarpRoutingEnabled(false)
	lumine.StopIPPools()
	dial.StopLocalAddrMonitor()
	isRunning = false
	lumine.SetLogWriter(nil)
	closeSessionLog()
	lumine.DisableHotReload()
}

func IsRunning() bool {
	mu.Lock()
	defer mu.Unlock()
	return isRunning
}

// ApplyConfig validates and atomically applies rules, default policy, DNS
// upstreams, NAT64 policy fields, and log level without touching the TUN.
// Non-empty results distinguish rebuild_required: (recreate Android TUN routes)
// from restart_required: (restart only the Go core while keeping the TUN open).
func ApplyConfig(jsonContent string) string {
	mu.Lock()
	defer mu.Unlock()
	if !isRunning {
		return "core_not_running: start the VPN before applying a live config"
	}
	if err := lumine.ApplyHotConfigJSON(jsonContent); err != nil {
		return err.Error()
	}
	return ""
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

// GetTelemetry returns one compact JSON snapshot for Android UI sampling.
func GetTelemetry() string {
	stats := json.RawMessage(lumine.SnapshotStats().JSON())
	logMu.Lock()
	cursor, dropped := logSeq, logDropped
	logMu.Unlock()
	payload := struct {
		Stats       json.RawMessage `json:"stats"`
		LogCursor   int64           `json:"log_cursor"`
		LogsDropped int64           `json:"logs_dropped"`
	}{Stats: stats, LogCursor: cursor, LogsDropped: dropped}
	encoded, err := json.Marshal(payload)
	if err != nil {
		return `{"stats":{},"log_cursor":0,"logs_dropped":0}`
	}
	return string(encoded)
}

// TestDNSUpstream queries a signed known-answer domain using the selected transport.
func TestDNSUpstream(upstreamType, addr string) string {
	return TestDNSUpstreamWithBootstrap(upstreamType, addr, "")
}

// TestDNSUpstreamWithBootstrap additionally pins DoH dialing to a bootstrap IP
// without changing the endpoint hostname used for TLS verification.
func TestDNSUpstreamWithBootstrap(upstreamType, addr, bootstrapIP string) string {
	result := struct {
		OK       bool     `json:"ok"`
		RTTMS    int64    `json:"rtt_ms"`
		Answers  []string `json:"answers,omitempty"`
		DNSSECAD bool     `json:"dnssec_ad"`
		Error    string   `json:"error,omitempty"`
	}{}
	probe, err := lumine.ProbeDNSUpstreamDetailed(lumine.DNSUpstream{
		Type:        upstreamType,
		Addr:        addr,
		BootstrapIP: bootstrapIP,
	})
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
