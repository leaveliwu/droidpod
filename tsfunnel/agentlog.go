package main

import (
	"context"
	"sync"
	"time"
)

// Agent event log: the long-connection half of the stage 6 event bridge.
//
// The app hands every agent event to POST /control/webhook. Besides the
// optional webhook delivery, each event is appended here with a sequence
// number, and phone_wait_event long-polls this log: the agent holds one
// MCP call open and the phone answers the moment an event lands, so a
// capsule message reaches the agent in about a second with no polling,
// no relay and no webhook URL to fill in. The log is memory-only and
// bounded; the on-phone user-message queue stays the source of truth
// for messages, so a tsfunnel restart loses events, never messages.

const (
	agentLogCap        = 200
	waitEventDefaultS  = 50
	waitEventMaxS      = 120
	waitEventMaxReturn = 50
)

// agentLogEntry is one event with its sequence number. The event fields
// match the webhook payload (see docs/agent-events.md).
type agentLogEntry struct {
	Seq int64 `json:"seq"`
	webhookAgentEvent
}

type agentEventLog struct {
	mu      sync.Mutex
	entries []agentLogEntry // oldest first, at most agentLogCap
	nextSeq int64
	// changed is closed and replaced on every publish, waking all waiters.
	changed chan struct{}
}

func newAgentEventLog() *agentEventLog {
	return &agentEventLog{nextSeq: 1, changed: make(chan struct{})}
}

// publish appends one sanitized event and wakes every waiter.
func (l *agentEventLog) publish(ev webhookAgentEvent) int64 {
	l.mu.Lock()
	defer l.mu.Unlock()
	seq := l.nextSeq
	l.nextSeq++
	l.entries = append(l.entries, agentLogEntry{Seq: seq, webhookAgentEvent: ev})
	if len(l.entries) > agentLogCap {
		l.entries = append([]agentLogEntry(nil), l.entries[len(l.entries)-agentLogCap:]...)
	}
	close(l.changed)
	l.changed = make(chan struct{})
	return seq
}

// snapshot returns the entries after since that match types (empty types
// matches all), plus the cursor to pass next time. The cursor advances
// past filtered-out entries too, so a filtered wait never rescans them.
// gap is true when since names entries that already fell out of the log:
// the caller missed events and should resync (e.g. phone_status for
// user_messages) instead of trusting the stream.
func (l *agentEventLog) snapshot(since int64, types map[string]bool) (out []agentLogEntry, cursor int64, gap bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	cursor = since
	if len(l.entries) > 0 && since > 0 && since < l.entries[0].Seq-1 {
		gap = true
	}
	for _, e := range l.entries {
		if e.Seq <= since {
			continue
		}
		cursor = e.Seq
		if len(types) == 0 || types[e.Type] {
			out = append(out, e)
			if len(out) >= waitEventMaxReturn {
				break
			}
		}
	}
	return out, cursor, gap
}

// wait blocks until a matching event exists after since, the timeout
// runs out, or ctx ends. timedOut distinguishes an empty answer because
// nothing happened from one cut short by the caller going away.
func (l *agentEventLog) wait(ctx context.Context, since int64, types map[string]bool, timeout time.Duration) (out []agentLogEntry, cursor int64, gap, timedOut bool) {
	deadline := time.NewTimer(timeout)
	defer deadline.Stop()
	for {
		out, cursor, gap = l.snapshot(since, types)
		if len(out) > 0 || gap {
			return out, cursor, gap, false
		}
		l.mu.Lock()
		changed := l.changed
		l.mu.Unlock()
		select {
		case <-changed:
		case <-deadline.C:
			out, cursor, gap = l.snapshot(since, types)
			return out, cursor, gap, len(out) == 0 && !gap
		case <-ctx.Done():
			return nil, since, false, false
		}
	}
}

// latestSeq is the cursor a new waiter starts from to hear only future
// events.
func (l *agentEventLog) latestSeq() int64 {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.nextSeq - 1
}

// eventLog returns the app's event log, creating it on first use
// (tests build App values directly).
func (a *App) eventLog() *agentEventLog {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.agentEvents == nil {
		a.agentEvents = newAgentEventLog()
	}
	return a.agentEvents
}

// agentEventTypes is every type the app can emit (docs/agent-events.md).
var agentEventTypes = map[string]bool{
	"bg_display_dropped":         true,
	"bg_display_recovered":       true,
	"bg_display_recovery_failed": true,
	"bg_takeover_needed":         true,
	"bg_task_status":             true,
	"bg_user_message":            true,
}

// waitEvent runs phone_wait_event inside tsfunnel: the events are
// already here, so no phone RPC and no screen lease are involved, and a
// held wait never blocks other tools.
func (a *App) waitEvent(ctx context.Context, args map[string]any) (map[string]any, *phoneError) {
	timeout := waitEventDefaultS
	if raw, ok := args["timeout_s"]; ok && raw != nil {
		f, ok := raw.(float64)
		if !ok || f < 0 {
			return nil, &phoneError{outcomeNotSent, "invalid_args", "timeout_s must be a number of seconds"}
		}
		timeout = int(f)
		if timeout > waitEventMaxS {
			timeout = waitEventMaxS
		}
	}
	var since int64
	if raw, ok := args["since"]; ok && raw != nil {
		f, ok := raw.(float64)
		if !ok || f < 0 {
			return nil, &phoneError{outcomeNotSent, "invalid_args", "since must be a cursor from an earlier phone_wait_event"}
		}
		since = int64(f)
	}
	var types map[string]bool
	if raw, ok := args["types"]; ok && raw != nil {
		list, ok := raw.([]any)
		if !ok {
			return nil, &phoneError{outcomeNotSent, "invalid_args", "types must be an array of event type names"}
		}
		types = map[string]bool{}
		for _, item := range list {
			name, ok := item.(string)
			if !ok || !agentEventTypes[name] {
				return nil, &phoneError{outcomeNotSent, "invalid_args",
					"unknown event type; use bg_user_message, bg_display_dropped, bg_display_recovered, bg_display_recovery_failed, bg_takeover_needed or bg_task_status"}
			}
			types[name] = true
		}
	}
	started := time.Now()
	events, cursor, gap, timedOut := a.eventLog().wait(ctx, since, types,
		time.Duration(timeout)*time.Second)
	if events == nil {
		events = []agentLogEntry{}
	}
	res := map[string]any{
		"events":    events,
		"cursor":    cursor,
		"timed_out": timedOut,
		"waited_ms": time.Since(started).Milliseconds(),
	}
	if gap {
		res["gap"] = true
		res["note"] = "events before the oldest kept entry were missed; resync with phone_status (user_messages) and continue from cursor"
	}
	return res, nil
}
