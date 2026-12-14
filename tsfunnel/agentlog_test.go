package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestAgentLogWaitTimeoutAndCursor(t *testing.T) {
	log := newAgentEventLog()
	events, cursor, gap, timedOut := log.wait(context.Background(), 0, nil, 30*time.Millisecond)
	if len(events) != 0 || !timedOut || gap || cursor != 0 {
		t.Fatalf("empty wait = %v cursor %d gap %v timedOut %v", events, cursor, gap, timedOut)
	}
	log.publish(webhookAgentEvent{Type: "bg_display_dropped", Timestamp: 1})
	log.publish(webhookAgentEvent{Type: "bg_user_message", Timestamp: 2, Message: "hi"})
	events, cursor, _, timedOut = log.wait(context.Background(), 0, nil, time.Second)
	if timedOut || len(events) != 2 || events[0].Seq != 1 || events[1].Message != "hi" || cursor != 2 {
		t.Fatalf("backlog wait = %+v cursor %d timedOut %v", events, cursor, timedOut)
	}
	// The cursor never repeats what was already returned.
	events, cursor, _, timedOut = log.wait(context.Background(), cursor, nil, 30*time.Millisecond)
	if len(events) != 0 || !timedOut || cursor != 2 {
		t.Fatalf("cursor wait = %v cursor %d timedOut %v", events, cursor, timedOut)
	}
}

func TestAgentLogWaitWakesOnPublish(t *testing.T) {
	log := newAgentEventLog()
	done := make(chan []agentLogEntry, 1)
	go func() {
		events, _, _, _ := log.wait(context.Background(), 0, nil, 5*time.Second)
		done <- events
	}()
	time.Sleep(50 * time.Millisecond)
	started := time.Now()
	log.publish(webhookAgentEvent{Type: "bg_user_message", Message: "now"})
	select {
	case events := <-done:
		if len(events) != 1 || events[0].Message != "now" {
			t.Fatalf("woken with %+v", events)
		}
		if time.Since(started) > time.Second {
			t.Fatalf("wake took %v", time.Since(started))
		}
	case <-time.After(2 * time.Second):
		t.Fatal("waiter was not woken by publish")
	}
}

func TestAgentLogTypeFilterAdvancesCursor(t *testing.T) {
	log := newAgentEventLog()
	log.publish(webhookAgentEvent{Type: "bg_display_dropped"})
	log.publish(webhookAgentEvent{Type: "bg_user_message", Message: "only this"})
	only := map[string]bool{"bg_user_message": true}
	events, cursor, _, _ := log.wait(context.Background(), 0, only, time.Second)
	if len(events) != 1 || events[0].Type != "bg_user_message" || cursor != 2 {
		t.Fatalf("filtered wait = %+v cursor %d", events, cursor)
	}
	// A filtered-out event alone does not end the wait early, but the
	// cursor still moves past it on timeout.
	log.publish(webhookAgentEvent{Type: "bg_display_recovered"})
	events, cursor, _, timedOut := log.wait(context.Background(), cursor, only, 30*time.Millisecond)
	if len(events) != 0 || !timedOut || cursor != 3 {
		t.Fatalf("filtered timeout = %v cursor %d timedOut %v", events, cursor, timedOut)
	}
}

func TestAgentLogGap(t *testing.T) {
	log := newAgentEventLog()
	for i := 0; i < agentLogCap+5; i++ {
		log.publish(webhookAgentEvent{Type: "bg_task_status"})
	}
	events, cursor, gap, timedOut := log.wait(context.Background(), 1, nil, time.Second)
	if !gap || timedOut || len(events) == 0 || cursor != events[len(events)-1].Seq {
		t.Fatalf("gap wait = %d events cursor %d gap %v timedOut %v", len(events), cursor, gap, timedOut)
	}
}

func TestWaitEventToolArgs(t *testing.T) {
	app := &App{}
	if _, perr := app.waitEvent(context.Background(), map[string]any{"types": []any{"nope"}}); perr == nil {
		t.Fatal("unknown type accepted")
	}
	if _, perr := app.waitEvent(context.Background(), map[string]any{"timeout_s": "soon"}); perr == nil {
		t.Fatal("string timeout accepted")
	}
	res, perr := app.waitEvent(context.Background(), map[string]any{"timeout_s": float64(0)})
	if perr != nil || res["timed_out"] != true {
		t.Fatalf("zero timeout = %v %v", res, perr)
	}
}

// An agent event with no webhook URL is long-connection only: accepted,
// logged with a sequence number, and nothing is delivered anywhere.
func TestAgentEventLogOnlyWithoutURL(t *testing.T) {
	rig := newHookRig(t)
	status, res := rig.post(t, map[string]any{
		"event": "agent",
		"agent": map[string]any{"type": "bg_user_message", "message": "hello agent"},
	})
	if status != http.StatusAccepted || res["ok"] != true || res["queued"] != false {
		t.Fatalf("log-only post = %d %v", status, res)
	}
	events, cursor, _, _ := rig.app.eventLog().wait(context.Background(), 0, nil, time.Second)
	if len(events) != 1 || events[0].Message != "hello agent" || cursor != 1 {
		t.Fatalf("log after post = %+v cursor %d", events, cursor)
	}
	if calls, _, _ := rig.counts(); calls != 0 {
		t.Fatalf("log-only event was delivered %d times", calls)
	}
}

// With a URL the event is both delivered and logged, and message text is
// stripped from every type but bg_user_message in both places.
func TestAgentEventWithURLDeliversAndLogs(t *testing.T) {
	rig := newHookRig(t)
	status, _ := rig.post(t, map[string]any{
		"url":   "http://hooks.example/hook",
		"event": "agent",
		"agent": map[string]any{"type": "bg_takeover_needed", "message": "must not leave"},
	})
	if status != http.StatusAccepted {
		t.Fatalf("post = %d", status)
	}
	call := rig.wait(t)
	if strings.Contains(string(call.body), "must not leave") {
		t.Fatalf("webhook body carried message text: %s", call.body)
	}
	events, _, _, _ := rig.app.eventLog().wait(context.Background(), 0, nil, time.Second)
	if len(events) != 1 || events[0].Message != "" {
		t.Fatalf("log entry = %+v", events)
	}
}

// The tool itself, through handleRPC: a held call returns as soon as an
// event is published, with cursor and events in the result text.
func TestWaitEventThroughRPC(t *testing.T) {
	app, _, _ := newTestApp(t)
	done := make(chan map[string]any, 1)
	go func() {
		done <- app.handleRPC(context.Background(), map[string]any{
			"jsonrpc": "2.0", "id": 7, "method": "tools/call",
			"params": map[string]any{
				"name":      "phone_wait_event",
				"arguments": map[string]any{"timeout_s": float64(5)},
			},
		})
	}()
	time.Sleep(50 * time.Millisecond)
	app.eventLog().publish(webhookAgentEvent{Type: "bg_user_message", Message: "ping"})
	select {
	case resp := <-done:
		result, _ := resp["result"].(map[string]any)
		content, _ := result["content"].([]map[string]any)
		if len(content) != 1 {
			t.Fatalf("result = %v", resp)
		}
		var out struct {
			Events []struct {
				Seq     int64  `json:"seq"`
				Type    string `json:"type"`
				Message string `json:"message"`
			} `json:"events"`
			Cursor   int64 `json:"cursor"`
			TimedOut bool  `json:"timed_out"`
		}
		if err := json.Unmarshal([]byte(content[0]["text"].(string)), &out); err != nil {
			t.Fatal(err)
		}
		if len(out.Events) != 1 || out.Events[0].Message != "ping" || out.Cursor != 1 || out.TimedOut {
			t.Fatalf("wait result = %+v", out)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("phone_wait_event did not return after publish")
	}
}
