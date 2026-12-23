package mobile

import (
	"os"
	"path/filepath"
	"testing"
)

func TestWriteSessionLogAppendsAcrossReopenWithoutTruncating(t *testing.T) {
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

	path := filepath.Join(getWorkingDir(), "logs", "lumine.log")
	first := "first session log line\n"
	writeSessionLog([]byte(first))
	closeSessionLog() // Simulate the app/service stopping and reopening later.
	writeSessionLog([]byte("after restart\n"))
	closeSessionLog()

	got, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read persistent log: %v", err)
	}
	want := first + "after restart\n"
	if string(got) != want {
		t.Fatalf("persistent log = %q, want %q", got, want)
	}
	if _, err := os.Stat(filepath.Join(getWorkingDir(), "logs", "lumine.1.log")); !os.IsNotExist(err) {
		t.Fatalf("unexpected rotated log file, stat err = %v", err)
	}
}
