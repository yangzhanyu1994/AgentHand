package main

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"
)

func TestOpQueuePriorityAndFIFO(t *testing.T) {
	q := newOpQueue(nil)

	rel1, waited1, err := q.acquire(context.Background(), "muse", "phone_click", opPriorityNormal, time.Second)
	if err != nil || waited1 != 0 {
		t.Fatalf("first acquire unexpected: waited=%d err=%v", waited1, err)
	}

	var mu sync.Mutex
	var order []string
	var wg sync.WaitGroup
	readyCh := make(chan struct{}, 3)

	startWaiter := func(name string, prio int) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			readyCh <- struct{}{}
			rel, _, err := q.acquire(context.Background(), "muse", name, prio, 3*time.Second)
			if err != nil {
				t.Errorf("%s acquire failed: %v", name, err)
				return
			}
			mu.Lock()
			order = append(order, name)
			mu.Unlock()
			rel()
		}()
	}

	// 按顺序放入 normal-1 -> high-1 -> normal-2，预期出队顺序：high-1 优先于两个 normal
	startWaiter("normal-1", opPriorityNormal)
	<-readyCh
	waitForQueueLen(t, q, 1)

	startWaiter("high-1", opPriorityHigh)
	<-readyCh
	waitForQueueLen(t, q, 2)

	startWaiter("normal-2", opPriorityNormal)
	<-readyCh
	waitForQueueLen(t, q, 3)

	snap := q.snapshot()
	if snap["waiting"] != 3 || snap["waiting_high"] != 1 {
		t.Fatalf("unexpected queue snapshot: %+v", snap)
	}
	act := snap["active"].(map[string]any)
	if act["tool"] != "phone_click" || act["client"] != "muse" {
		t.Fatalf("unexpected active snapshot: %+v", act)
	}

	rel1()
	wg.Wait()

	want := []string{"high-1", "normal-1", "normal-2"}
	if len(order) != len(want) {
		t.Fatalf("got order=%v want=%v", order, want)
	}
	for i := range want {
		if order[i] != want[i] {
			t.Fatalf("got order=%v want=%v", order, want)
		}
	}
	if snap := q.snapshot(); snap["active"] != nil || snap["waiting"] != 0 {
		t.Fatalf("queue should be idle after drain: %+v", snap)
	}
}

func TestOpQueueCancelAndTimeout(t *testing.T) {
	q := newOpQueue(nil)
	rel, _, err := q.acquire(context.Background(), "muse", "phone_batch", opPriorityNormal, time.Second)
	if err != nil {
		t.Fatalf("initial acquire failed: %v", err)
	}
	defer rel()

	// 零等待直接报 busy
	if _, _, err := q.acquire(context.Background(), "muse", "phone_click", opPriorityNormal, 0); !errors.Is(err, errQueueBusy) {
		t.Fatalf("expected errQueueBusy with zero wait, got %v", err)
	}

	// 短超时报 busy 并干净出队
	if _, _, err := q.acquire(context.Background(), "muse", "phone_click", opPriorityNormal, 20*time.Millisecond); !errors.Is(err, errQueueBusy) {
		t.Fatalf("expected errQueueBusy after timeout, got %v", err)
	}

	// ctx 取消后干净出队
	ctx, cancel := context.WithCancel(context.Background())
	errCh := make(chan error, 1)
	go func() {
		_, _, e := q.acquire(ctx, "muse", "phone_scroll", opPriorityHigh, 2*time.Second)
		errCh <- e
	}()
	waitForQueueLen(t, q, 1)
	cancel()
	if e := <-errCh; !errors.Is(e, errQueueCancelled) {
		t.Fatalf("expected errQueueCancelled, got %v", e)
	}
	if snap := q.snapshot(); snap["waiting"] != 0 {
		t.Fatalf("cancelled waiter leaked in queue: %+v", snap)
	}
}

func TestSameClientConcurrentOpsQueueAndStatusSnapshot(t *testing.T) {
	firstStarted := make(chan struct{})
	releaseFirst := make(chan struct{})
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "status" {
			return map[string]any{"screen_on": true, "accessibility_enabled": true}
		}
		if req.Action == "click" && req.Params["text"] == "Hold" {
			close(firstStarted)
			<-releaseFirst
		}
		return map[string]any{"outcome": "sent"}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "muse_id", ClientName: "Muse"})

	errCh := make(chan bool, 2)
	go func() {
		_, isErr := callTool(t, app, ctx, "phone_click", map[string]any{"text": "Hold"})
		errCh <- isErr
	}()
	<-firstStarted

	// 同一客户端并发第二条高优操作不应再报 busy，应进入队列并在 status.queue 中可见
	go func() {
		_, isErr := callTool(t, app, ctx, "phone_click", map[string]any{"text": "WarmCar", "priority": "high"})
		errCh <- isErr
	}()

	deadline := time.Now().Add(time.Second)
	sawQueued := false
	for time.Now().Before(deadline) {
		txt, isErr := callTool(t, app, ctx, "phone_status", map[string]any{})
		if !isErr {
			m := decode(t, txt)
			if q, ok := m["queue"].(map[string]any); ok && q["waiting"] == float64(1) && q["waiting_high"] == float64(1) {
				sawQueued = true
				break
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	if !sawQueued {
		close(releaseFirst)
		t.Fatalf("expected phone_status.queue to show 1 high-priority queued operation")
	}

	close(releaseFirst)
	if <-errCh || <-errCh {
		t.Fatalf("expected both concurrent same-client operations to succeed cleanly without busy")
	}
}

func TestExtractQueueOptions(t *testing.T) {
	clean, prio, waitMs, hasWait, errMsg := extractQueueOptions(map[string]any{
		"app":      "audi",
		"priority": "high",
		"wait_ms":  float64(1500),
	})
	if errMsg != "" || prio != opPriorityHigh || waitMs != 1500 || !hasWait {
		t.Fatalf("unexpected parse: prio=%d wait=%d has=%v err=%q", prio, waitMs, hasWait, errMsg)
	}
	if _, exists := clean["priority"]; exists {
		t.Fatalf("priority leaked into clean args")
	}
	if _, exists := clean["wait_ms"]; exists {
		t.Fatalf("wait_ms leaked into clean args")
	}
	if clean["app"] != "audi" {
		t.Fatalf("original arg missing: %+v", clean)
	}

	if _, _, _, _, errMsg := extractQueueOptions(map[string]any{"priority": "urgent"}); errMsg == "" {
		t.Fatalf("invalid priority should fail")
	}
	if _, _, _, _, errMsg := extractQueueOptions(map[string]any{"wait_ms": -5}); errMsg == "" {
		t.Fatalf("negative wait_ms should fail")
	}
}

func waitForQueueLen(t *testing.T, q *opQueue, want int) {
	t.Helper()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		if snap := q.snapshot(); snap["waiting"] == want {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for queue len %d, got %+v", want, q.snapshot())
}
