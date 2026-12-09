package workerpool

import (
	"errors"
	"sync/atomic"
	"testing"
	"time"
)

func TestBoundedConcurrencyAndOrdering(t *testing.T) {
	inputs := []int{1, 2, 3, 4, 5, 6, 7, 8}
	var active atomic.Int32
	var peak atomic.Int32

	out, err := ProcessAll(3, inputs, func(v int) (int, error) {
		cur := active.Add(1)
		for {
			old := peak.Load()
			if cur <= old || peak.CompareAndSwap(old, cur) {
				break
			}
		}
		time.Sleep(8 * time.Millisecond)
		active.Add(-1)
		return v * 10, nil
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if peak.Load() > 3 {
		t.Fatalf("concurrency exceeded bound: peak=%d", peak.Load())
	}
	for i, v := range inputs {
		if out[i] != v*10 {
			t.Fatalf("index %d mismatch: got %d want %d", i, out[i], v*10)
		}
	}
}

func TestErrorPropagation(t *testing.T) {
	boom := errors.New("boom")
	_, err := ProcessAll(2, []int{1, 2, 3}, func(v int) (int, error) {
		if v == 2 {
			return 0, boom
		}
		return v, nil
	})
	if err == nil {
		t.Fatalf("expected error")
	}
}
