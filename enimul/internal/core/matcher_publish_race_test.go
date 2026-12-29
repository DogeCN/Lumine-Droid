package core

import (
	"sync"
	"testing"
)

// Regression: LoadConfig used to publish matchers to the globals
// before filling them (assign, then Add), racing concurrent Find
// calls from DNS handling into a runtime fatal (concurrent map
// read and map write, captured in a 2026-12-29 export). Matchers
// are now built locally and published with a single atomic Store;
// readers only ever see complete tries. Hammer both sides; run
// with -race.
func TestMatcherPublishRace(t *testing.T) {
	if err := loadBuiltinGFWList(); err != nil {
		t.Fatal(err)
	}
	stop := make(chan struct{})
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				select {
				case <-stop:
					return
				default:
				}
				_ = isGFWDomain("www.google.com")
				_ = classifyDomainRoute("www.example.com")
			}
		}()
	}
	for i := 0; i < 25; i++ {
		if err := loadBuiltinGFWList(); err != nil {
			t.Fatal(err)
		}
	}
	close(stop)
	wg.Wait()
}
