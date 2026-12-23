package mobile

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"
)

var (
	logFileMu sync.Mutex
	logFile   *os.File
	logToFile = true
)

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
	if logFile == nil {
		dir, err := ensureLogDirLocked()
		if err != nil {
			return
		}
		if err := openLogFileLocked(dir); err != nil {
			return
		}
	}
	if _, err := logFile.Write(b); err != nil {
		_ = logFile.Close()
		logFile = nil
	}
}

func closeSessionLog() {
	logFileMu.Lock()
	defer logFileMu.Unlock()
	closeLogFileLocked()
}
