package main

import (
	"context"
	"errors"
	"fmt"
	"maps"
	"slices"
	"sync"
	"time"
)

const (
	opPriorityNormal = 0
	opPriorityHigh   = 1

	// defaultSameClientQueueWait 允许同一客户端（如定时热车 + 巡检）并发发起任务时自动排队，避免撞上 Android inputLock 报 busy。
	defaultSameClientQueueWait = 20 * time.Second
	maxQueueWait               = 60 * time.Second
	leasePollInterval          = 100 * time.Millisecond
)

var (
	errQueueBusy      = errors.New("operation queue busy")
	errQueueCancelled = errors.New("request cancelled while waiting in queue")
)

type queueWaiter struct {
	id        uint64
	client    string
	tool      string
	priority  int
	enqueueAt time.Time
	grantCh   chan struct{}
}

type queueActive struct {
	client   string
	tool     string
	priority int
	started  time.Time
}

// opQueue 提供单通道串行排队锁：支持 high/normal 优先级插队（同级 FIFO）及 ctx 取消自动出队。
type opQueue struct {
	mu      sync.Mutex
	now     func() time.Time
	seq     uint64
	active  *queueActive
	waiters []*queueWaiter
}

func newOpQueue(now func() time.Time) *opQueue {
	if now == nil {
		now = time.Now
	}
	return &opQueue{now: now}
}

func priorityLabel(prio int) string {
	if prio >= opPriorityHigh {
		return "high"
	}
	return "normal"
}

// acquire 获取手机操控队列槽位；若当前占用且 wait > 0，则按优先级挂起等待直到轮到或超时/取消。
func (q *opQueue) acquire(ctx context.Context, client, tool string, prio int, wait time.Duration) (func(), int64, error) {
	startedWait := q.now()
	q.mu.Lock()
	if q.active == nil && len(q.waiters) == 0 {
		q.active = &queueActive{client: client, tool: tool, priority: prio, started: startedWait}
		q.mu.Unlock()
		return q.makeRelease(), 0, nil
	}
	if wait <= 0 {
		q.mu.Unlock()
		return nil, 0, errQueueBusy
	}

	q.seq++
	w := &queueWaiter{
		id:        q.seq,
		client:    client,
		tool:      tool,
		priority:  prio,
		enqueueAt: startedWait,
		grantCh:   make(chan struct{}),
	}
	q.insertWaiterLocked(w)
	q.mu.Unlock()

	timer := time.NewTimer(wait)
	defer timer.Stop()

	select {
	case <-w.grantCh:
		waited := q.now().Sub(startedWait).Milliseconds()
		if waited < 0 {
			waited = 0
		}
		return q.makeRelease(), waited, nil
	case <-timer.C:
		if q.cancelOrClaim(w) {
			return q.makeRelease(), q.now().Sub(startedWait).Milliseconds(), nil
		}
		return nil, 0, errQueueBusy
	case <-ctx.Done():
		if q.cancelOrClaim(w) {
			// ctx 已取消但刚好轮到自己：立即释放槽位唤醒下一位，避免泄漏占用
			q.release()
		}
		return nil, 0, errQueueCancelled
	}
}

// insertWaiterLocked 按高优先级优先、同优先级 FIFO 插入等待队列。
func (q *opQueue) insertWaiterLocked(w *queueWaiter) {
	idx := len(q.waiters)
	if w.priority >= opPriorityHigh {
		for i, existing := range q.waiters {
			if existing.priority < w.priority {
				idx = i
				break
			}
		}
	}
	q.waiters = slices.Insert(q.waiters, idx, w)
}

// cancelOrClaim 从等待队列摘除 waiter；若在锁外竞争期间已被授予槽位则返回 true。
func (q *opQueue) cancelOrClaim(w *queueWaiter) bool {
	q.mu.Lock()
	defer q.mu.Unlock()
	for i, cur := range q.waiters {
		if cur == w {
			q.waiters = slices.Delete(q.waiters, i, i+1)
			return false
		}
	}
	select {
	case <-w.grantCh:
		return true
	default:
		return false
	}
}

func (q *opQueue) makeRelease() func() {
	var once sync.Once
	return func() {
		once.Do(q.release)
	}
}

func (q *opQueue) release() {
	q.mu.Lock()
	defer q.mu.Unlock()
	if len(q.waiters) == 0 {
		q.active = nil
		return
	}
	next := q.waiters[0]
	q.waiters = slices.Delete(q.waiters, 0, 1)
	q.active = &queueActive{
		client:   next.client,
		tool:     next.tool,
		priority: next.priority,
		started:  q.now(),
	}
	close(next.grantCh)
}

// snapshot 返回当前排队状态快照，用于写入 phone_status.queue。
func (q *opQueue) snapshot() map[string]any {
	q.mu.Lock()
	defer q.mu.Unlock()

	now := q.now()
	out := map[string]any{
		"waiting":      len(q.waiters),
		"waiting_high": 0,
	}
	if q.active != nil {
		runningMs := now.Sub(q.active.started).Milliseconds()
		if runningMs < 0 {
			runningMs = 0
		}
		out["active"] = map[string]any{
			"tool":       q.active.tool,
			"client":     q.active.client,
			"priority":   priorityLabel(q.active.priority),
			"running_ms": runningMs,
		}
	} else {
		out["active"] = nil
	}

	highCount := 0
	limit := min(len(q.waiters), 10)
	items := make([]map[string]any, 0, limit)
	for i, w := range q.waiters {
		if w.priority >= opPriorityHigh {
			highCount++
		}
		if i < limit {
			items = append(items, map[string]any{
				"position":   i + 1,
				"tool":       w.tool,
				"client":     w.client,
				"priority":   priorityLabel(w.priority),
				"waiting_ms": max(int64(0), now.Sub(w.enqueueAt).Milliseconds()),
			})
		}
	}
	out["waiting_high"] = highCount
	if len(items) > 0 {
		out["items"] = items
	}
	return out
}

// extractQueueOptions 解析并剥离可选的 priority 和 wait_ms 参数，避免透传给 Android RPC。
func extractQueueOptions(args map[string]any) (clean map[string]any, prio int, waitMs int64, hasWaitMs bool, errMsg string) {
	if args == nil {
		return map[string]any{}, opPriorityNormal, 0, false, ""
	}
	clean = maps.Clone(args)
	if rawPrio, ok := clean["priority"]; ok {
		delete(clean, "priority")
		s, isStr := rawPrio.(string)
		if !isStr {
			return nil, 0, 0, false, "priority must be \"normal\" or \"high\""
		}
		switch s {
		case "normal", "":
			prio = opPriorityNormal
		case "high":
			prio = opPriorityHigh
		default:
			return nil, 0, 0, false, "priority must be \"normal\" or \"high\""
		}
	}
	if rawWait, ok := clean["wait_ms"]; ok {
		delete(clean, "wait_ms")
		v, isNum := asInt64(rawWait)
		if !isNum || v < 0 || v > maxQueueWait.Milliseconds() {
			return nil, 0, 0, false, fmt.Sprintf("wait_ms must be 0..%d", maxQueueWait.Milliseconds())
		}
		waitMs = v
		hasWaitMs = true
	}
	return clean, prio, waitMs, hasWaitMs, ""
}

// acquireScreenAndQueue 统一协调跨客户端屏幕租约与单通道优先级排队：
// - 跨客户端冲突在未传 wait_ms > 0 时维持既有立即 busy 契约（保证 lease_test/hardening_test 兼容）；
// - 同客户端并发请求（或显式传 wait_ms > 0）进入优先级排队锁，避免直接撞上 Android inputLock 失败。
func (a *App) acquireScreenAndQueue(
	ctx context.Context,
	id any,
	caller rpcCaller,
	hasCaller bool,
	tool string,
	use screenUse,
	mutating bool,
	prio int,
	waitMs int64,
	hasWaitMs bool,
) (release func(), ttlMs int64, errResp map[string]any) {
	started := a.now()
	leaseRelease := func() {}

	if a.lease != nil && hasCaller && use != screenNone {
		deadline := started
		if hasWaitMs && waitMs > 0 {
			deadline = started.Add(time.Duration(waitMs) * time.Millisecond)
		}
		for {
			rel, ttl, conflict := a.lease.acquire(caller, tool, use)
			if conflict == nil {
				leaseRelease = rel
				ttlMs = ttl.Milliseconds()
				break
			}
			if !hasWaitMs || waitMs <= 0 || !a.now().Before(deadline) {
				return nil, 0, leaseBusyResult(id, mutating, conflict)
			}
			if a.isPaused() {
				return nil, 0, errorResult(id, mutating, &phoneError{outcomeNotSent, "paused", pausedMessage})
			}
			if revokedContext(ctx) || a.callerRevoked(caller) {
				return nil, 0, errorResult(id, mutating, &phoneError{outcomeNotSent, "revoked", errAccessRevoked.Error()})
			}
			rem := deadline.Sub(a.now())
			sleepDur := min(rem, leasePollInterval)
			if sleepDur <= 0 {
				return nil, 0, leaseBusyResult(id, mutating, conflict)
			}
			timer := time.NewTimer(sleepDur)
			select {
			case <-ctx.Done():
				timer.Stop()
				if revokedContext(ctx) || a.callerRevoked(caller) {
					return nil, 0, errorResult(id, mutating, &phoneError{outcomeNotSent, "revoked", errAccessRevoked.Error()})
				}
				return nil, 0, errorResult(id, mutating, &phoneError{outcomeNotSent, "request_cancelled", "request was cancelled"})
			case <-timer.C:
			}
		}
	}

	if a.queue == nil || use != screenControl {
		return leaseRelease, ttlMs, nil
	}

	queueBudget := defaultSameClientQueueWait
	if hasWaitMs {
		elapsed := a.now().Sub(started)
		queueBudget = time.Duration(waitMs)*time.Millisecond - elapsed
		if queueBudget < 0 {
			queueBudget = 0
		}
	}
	clientLabel := caller.displayName()
	if clientLabel == "" {
		clientLabel = "local"
	}
	qRelease, _, err := a.queue.acquire(ctx, clientLabel, tool, prio, queueBudget)
	if err != nil {
		leaseRelease()
		if errors.Is(err, errQueueBusy) {
			snap := a.queue.snapshot()
			hint := "Another phone operation is currently running; retry shortly or increase wait_ms / priority.\"high\"."
			if act, ok := snap["active"].(map[string]any); ok && act["tool"] != nil {
				hint = fmt.Sprintf("Queue busy with %s (%s); retry shortly or raise wait_ms.", act["tool"], act["client"])
			}
			return nil, 0, errorResult(id, mutating, &phoneError{outcomeNotSent, "busy", hint})
		}
		if revokedContext(ctx) || a.callerRevoked(caller) {
			return nil, 0, errorResult(id, mutating, &phoneError{outcomeNotSent, "revoked", errAccessRevoked.Error()})
		}
		return nil, 0, errorResult(id, mutating, &phoneError{outcomeNotSent, "request_cancelled", "request was cancelled while queued"})
	}

	return func() {
		qRelease()
		leaseRelease()
	}, ttlMs, nil
}
