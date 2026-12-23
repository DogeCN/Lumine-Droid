package mobile

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWriteSessionLogRotatesAndRetainsHistory(t *testing.T) {
	oldDir := getWorkingDir()
	oldEnabled := logToFile
	closeSessionLog()
	t.Cleanup(func() {
		closeSessionLog()
		SetWorkingDir(oldDir)
		setLogFilesEnabled(oldEnabled)
	})

	SetWorkingDir(t.TempDir())
	setLogFilesEnabled(true)

	first := strings.Repeat("a", maxLogFileBytes)
	writeSessionLog([]byte(first))
	writeSessionLog([]byte("new-session-line\n"))

	current, err := os.ReadFile(filepath.Join(getWorkingDir(), "logs", "lumine.log"))
	if err != nil {
		t.Fatalf("read current log: %v", err)
	}
	if string(current) != "new-session-line\n" {
		t.Fatalf("current log = %q, want new session line", current)
	}

	rotated, err := os.ReadFile(filepath.Join(getWorkingDir(), "logs", "lumine.1.log"))
	if err != nil {
		t.Fatalf("read rotated log: %v", err)
	}
	if len(rotated) != len(first) || rotated[0] != 'a' || rotated[len(rotated)-1] != 'a' {
		t.Fatalf("rotated log length/content mismatch: len=%d", len(rotated))
	}
}
