package mobile

import (
	"context"
	"net"
	"testing"
	"time"
)

func raceTestListener(t *testing.T) (string, func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	return ln.Addr().String(), func() { ln.Close() }
}

func TestRaceDialCandidatesPicksLiveListener(t *testing.T) {
	good, closeGood := raceTestListener(t)
	defer closeGood()
	dead, closeDead := raceTestListener(t)
	closeDead() // nothing listening on this port anymore

	dialer := &net.Dialer{Timeout: 2 * time.Second}
	conn, err := raceDialCandidates(context.Background(), dialer, []string{dead, good}, nil, nil)
	if err != nil {
		t.Fatalf("race dial against one live candidate: %v", err)
	}
	defer conn.Close()
}

func TestRaceDialCandidatesAllFail(t *testing.T) {
	a, closeA := raceTestListener(t)
	closeA()
	b, closeB := raceTestListener(t)
	closeB()

	dialer := &net.Dialer{Timeout: 2 * time.Second}
	if _, err := raceDialCandidates(context.Background(), dialer, []string{a, b}, nil, nil); err == nil {
		t.Fatal("expected an error when every candidate is dead")
	}
}
