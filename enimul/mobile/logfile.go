package mobile

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"
)

var (
	logFileMu      sync.Mutex
	logFile        *os.File
	logToFile      = true
	lastLogWriteOK time.Time
	lastLogErrAt   time.Time
)

// reportLogFileErrorLocked surfaces file-logging failures in the
// in-memory UI log stream (throttled to one line per minute) so a
// dead file writer is diagnosable from the next export instead of
// silently freezing the persisted log. Caller must hold logFileMu.
func reportLogFileErrorLocked(err error) {
	now := time.Now()
	if now.Sub(lastLogErrAt) < time.Minute {
		return
	}
	lastLogErrAt = now
	pushLog(fmt.Sprintf("session log file error (retrying): %v\n", err))
}

func setLogFilesEnabled(enabled bool) {
	logFileMu.Lock()
	defer logFileMu.Unlock()
	logToFile = enabled
	if !enabled {
		closeLogFileLocked()
	}
}

func closeLogFileLocked() {
	if logFile != nil {
		_ = logFile.Close()
		logFile = nil
	}
}

func ensureLogDirLocked() (string, error) {
	dir := getWorkingDir()
	if dir == "" {
		return "", fmt.Errorf("working directory not set")
	}
	dir = filepath.Join(dir, "logs")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	return dir, nil
}

func openLogFileLocked(dir string) error {
	f, err := os.OpenFile(filepath.Join(dir, "lumine.log"), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		return err
	}
	logFile = f
	return nil
}

// writeSessionLog appends every record to one installation-local file. There
// is deliberately no size limit or rotation: diagnostics remain available
// across VPN/app restarts until the user clears app data or uninstalls.
func writeSessionLog(b []byte) {
	logFileMu.Lock()
	defer logFileMu.Unlock()
	if !logToFile || len(b) == 0 {
		return
	}
	// Heal a stale handle (replaced/unlinked file, wedged fd): if the
	// last successful write is old, reopen from scratch. Append mode
	// makes a healthy reopen harmless.
	if logFile != nil && !lastLogWriteOK.IsZero() && time.Since(lastLogWriteOK) > 30*time.Second {
		closeLogFileLocked()
	}
	if logFile == nil {
		dir, err := ensureLogDirLocked()
		if err != nil {
			reportLogFileErrorLocked(err)
			return
		}
		if err := openLogFileLocked(dir); err != nil {
			reportLogFileErrorLocked(err)
			return
		}
	}
	if _, err := logFile.Write(b); err != nil {
		_ = logFile.Close()
		logFile = nil
		reportLogFileErrorLocked(err)
		return
	}
	lastLogWriteOK = time.Now()
}

func closeSessionLog() {
	logFileMu.Lock()
	defer logFileMu.Unlock()
	closeLogFileLocked()
}
