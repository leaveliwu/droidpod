// Copyright 2026 DIYgod and contributors (Pinky, https://github.com/DIYgod/pinky)
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//
// This file is adapted from Pinky's internal/driver/android/wadb/manager_test.go
// at commit 0782f49 for DroidPod's manager (no adb client, no change
// callback; Shell exercised instead of Client). See the NOTICE file at
// the repository root.

package wadb

import (
	"context"
	"errors"
	"net"
	"strconv"
	"testing"
	"time"
)

func portOf(t *testing.T, addr string) int {
	t.Helper()
	_, p, err := net.SplitHostPort(addr)
	if err != nil {
		t.Fatal(err)
	}
	n, err := strconv.Atoi(p)
	if err != nil {
		t.Fatal(err)
	}
	return n
}

// testManager is a manager in a fresh directory that uses the shared client
// key instead of making one.
func testManager(t *testing.T) *Manager {
	t.Helper()
	cli, _ := keys(t)
	m := NewManager(t.TempDir(), "droidpod@test")
	m.key = cli
	return m
}

func ctx10(t *testing.T) context.Context {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	t.Cleanup(cancel)
	return ctx
}

func TestManagerOffAndUnpaired(t *testing.T) {
	m := testManager(t)
	if s := m.State(); s.Status != StatusOff || s.On {
		t.Fatalf("new manager: %+v", s)
	}
	if _, err := m.Shell(ctx10(t), "id"); !errors.Is(err, ErrOff) {
		t.Fatalf("shell while off: %v", err)
	}
	if err := m.SetOn(true); err != nil {
		t.Fatal(err)
	}
	if s := m.State(); s.Status != StatusUnpaired || !s.On {
		t.Fatalf("on, not paired: %+v", s)
	}
	if _, err := m.Shell(ctx10(t), "id"); !errors.Is(err, ErrUnpaired) {
		t.Fatalf("shell before pairing: %v", err)
	}
	// The setting outlives the manager.
	if !NewManager(m.dir, "x").On() {
		t.Fatal("On was not saved")
	}
}

func TestManagerPairConnectAndOff(t *testing.T) {
	m := testManager(t)
	cli, srv := keys(t)
	pairAddr, _ := fakePairServer(t, "135790", srv)
	if err := m.Pair(ctx10(t), portOf(t, pairAddr), "135790"); err != nil {
		t.Fatal(err)
	}
	if s := m.State(); s.Status != StatusNoPort || !s.On {
		t.Fatalf("paired, no port: %+v", s)
	}
	if again := NewManager(m.dir, "x"); !again.cfg.Paired || again.cfg.GUID != "adb-FAKE-guid" {
		t.Fatalf("pairing not saved: %+v", again.cfg)
	}
	if _, err := m.Shell(ctx10(t), "id"); !errors.Is(err, ErrNoPort) {
		t.Fatalf("shell without a port: %v", err)
	}

	addr := fakeAdbd(t, srv, cli, 4096)
	if err := m.SetPort(portOf(t, addr)); err != nil {
		t.Fatal(err)
	}
	if s := m.State(); s.Status != StatusReady {
		t.Fatalf("with a port: %+v", s)
	}
	out, err := m.Shell(ctx10(t), "id")
	if err != nil {
		t.Fatal(err)
	}
	if out != "uid=2000(shell) gid=2000(shell)\n" {
		t.Fatalf("shell id: %q", out)
	}
	if s := m.State(); s.Status != StatusConnected {
		t.Fatalf("after Shell: %+v", s)
	}
	c := m.conn
	// The connection is reused, not dialled again (fakeAdbd takes one).
	if _, err := m.Shell(ctx10(t), "id"); err != nil || m.conn != c {
		t.Fatalf("second Shell: %v", err)
	}

	// Off drops the shell at once.
	if err := m.SetOn(false); err != nil {
		t.Fatal(err)
	}
	select {
	case <-c.Done():
	case <-time.After(5 * time.Second):
		t.Fatal("turning off left the connection open")
	}
	if s := m.State(); s.Status != StatusOff {
		t.Fatalf("after off: %+v", s)
	}
	if _, err := m.Shell(ctx10(t), "id"); !errors.Is(err, ErrOff) {
		t.Fatalf("shell after off: %v", err)
	}
}

func TestManagerRefusedAndForget(t *testing.T) {
	m := testManager(t)
	_, srv := keys(t)
	m.cfg = config{On: true, Paired: true}
	// The phone forgot the key: it trusts only its own.
	addr := fakeAdbd(t, srv, srv, 4096)
	if err := m.SetPort(portOf(t, addr)); err != nil {
		t.Fatal(err)
	}
	_, err := m.Shell(ctx10(t), "id")
	if !errors.Is(err, ErrUnauthorized) || !errors.Is(err, ErrUnpaired) {
		t.Fatalf("shell with a forgotten key: %v", err)
	}
	if s := m.State(); s.Status != StatusRefused || s.Error == "" {
		t.Fatalf("refused: %+v", s)
	}
	if err := m.Forget(); err != nil {
		t.Fatal(err)
	}
	if s := m.State(); s.Status != StatusUnpaired || s.Error != "" {
		t.Fatalf("after Forget: %+v", s)
	}
	if m.key != nil {
		t.Fatal("Forget kept the key")
	}
}

func TestManagerNotesADroppedConnection(t *testing.T) {
	m := testManager(t)
	// Keep the keepalive loop from reconnecting during this test: it
	// beats once at start, then not again for an hour.
	m.heartbeatEvery = time.Hour
	cli, srv := keys(t)
	m.cfg = config{On: true, Paired: true}
	if err := m.SetPort(portOf(t, fakeAdbd(t, srv, cli, 4096))); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(5 * time.Second)
	for m.State().Heartbeats < 1 {
		if time.Now().After(deadline) {
			t.Fatalf("first heartbeat never landed: %+v", m.State())
		}
		time.Sleep(5 * time.Millisecond)
	}
	if _, err := m.Shell(ctx10(t), "id"); err != nil {
		t.Fatal(err)
	}
	gone := errors.New("wireless debugging went off")
	m.conn.fail(gone)
	deadline = time.Now().Add(5 * time.Second)
	for m.State().Status != StatusFailed {
		if time.Now().After(deadline) {
			t.Fatalf("drop not noted: %+v", m.State())
		}
		time.Sleep(10 * time.Millisecond)
	}
	if s := m.State(); s.Error != gone.Error() {
		t.Fatalf("error %q", s.Error)
	}
	// Losing the port (the app saw the service go) clears the old error.
	if err := m.SetPort(0); err != nil {
		t.Fatal(err)
	}
	if s := m.State(); s.Status != StatusNoPort || s.Error != "" {
		t.Fatalf("no port: %+v", s)
	}
}

// Stage 4: while the feature is on and paired, the keepalive loop holds
// the connection and heartbeats it without any task asking; turning the
// feature off stops the loop and drops the connection at once. A port
// that appears later reconnects without waiting for a task.
func TestManagerKeepalive(t *testing.T) {
	m := testManager(t)
	m.heartbeatEvery = 20 * time.Millisecond
	cli, srv := keys(t)
	m.cfg = config{On: true, Paired: true}
	addr := fakeAdbd(t, srv, cli, 4096)
	if err := m.SetPort(portOf(t, addr)); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(5 * time.Second)
	for m.State().Heartbeats < 3 {
		if time.Now().After(deadline) {
			t.Fatalf("keepalive did not heartbeat: %+v", m.State())
		}
		time.Sleep(5 * time.Millisecond)
	}
	if s := m.State(); s.Status != StatusConnected || s.LastHeartbeat == 0 {
		t.Fatalf("keepalive state: %+v", s)
	}
	// Port gone: connection drops, loop keeps trying but cannot connect.
	if err := m.SetPort(0); err != nil {
		t.Fatal(err)
	}
	if s := m.State(); s.Status != StatusNoPort {
		t.Fatalf("port gone: %+v", s)
	}
	beats := m.State().Heartbeats
	// Port back (same fake adbd): reconnects on its own.
	if err := m.SetPort(portOf(t, addr)); err != nil {
		t.Fatal(err)
	}
	deadline = time.Now().Add(5 * time.Second)
	for m.State().Heartbeats <= beats || m.State().Status != StatusConnected {
		if time.Now().After(deadline) {
			t.Fatalf("keepalive did not reconnect: %+v", m.State())
		}
		time.Sleep(5 * time.Millisecond)
	}
	// Off: loop stops, connection drops, no more heartbeats.
	if err := m.SetOn(false); err != nil {
		t.Fatal(err)
	}
	beats = m.State().Heartbeats
	time.Sleep(120 * time.Millisecond)
	if got := m.State().Heartbeats; got != beats {
		t.Fatalf("heartbeats continued after off: %d -> %d", beats, got)
	}
	if s := m.State(); s.Status != StatusOff {
		t.Fatalf("after off: %+v", s)
	}
}
