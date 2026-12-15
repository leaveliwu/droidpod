package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"testing"

	"github.com/HyunSeob/droidpod/tsfunnel/wadb"
)

// fakeShizukuRPC answers shizuku_* actions from a script and records calls.
type fakeShizukuRPC struct {
	state   string
	err     error
	calls   []string
	handler func(action string, params map[string]any) (json.RawMessage, error)
}

func (f *fakeShizukuRPC) call(ctx context.Context, action string, params map[string]any) (json.RawMessage, error) {
	f.calls = append(f.calls, action)
	if f.handler != nil {
		return f.handler(action, params)
	}
	if f.err != nil {
		return nil, f.err
	}
	if action == "shizuku_status" {
		return json.Marshal(map[string]any{
			"state": f.state, "ready": f.state == "ready",
			"installed": f.state != "not_installed",
		})
	}
	return json.RawMessage(`{}`), nil
}

func newBackendTestApp(t *testing.T, fake *fakeShizukuRPC, on bool) *App {
	t.Helper()
	app := &App{wadb: wadb.NewManager(t.TempDir(), "DroidPod")}
	if on {
		if err := app.wadb.SetOn(true); err != nil {
			t.Fatal(err)
		}
	}
	if fake != nil {
		app.shizukuRPC = fake.call
	}
	return app
}

// Shizuku ready wins; every other state falls back to wireless debugging.
func TestSelectShellBackend(t *testing.T) {
	for _, state := range []string{"ready", "inactive", "unauthorized", "not_installed", "unknown"} {
		app := newBackendTestApp(t, &fakeShizukuRPC{state: state}, true)
		backend := app.selectShellBackend(context.Background())
		if backend == nil {
			t.Fatalf("state %s: nil backend", state)
		}
		want := "wadb"
		if state == "ready" {
			want = "shizuku"
		}
		if backend.Name() != want {
			t.Errorf("state %s: backend %s, want %s", state, backend.Name(), want)
		}
		if app.shellBackendName() != want {
			t.Errorf("state %s: shellBackendName %s, want %s", state, app.shellBackendName(), want)
		}
	}
}

// A failed status query never selects Shizuku, and is cached briefly so a
// down bridge is not dialled on every poll.
func TestSelectShellBackendQueryFailure(t *testing.T) {
	fake := &fakeShizukuRPC{err: errors.New("bridge unreachable")}
	app := newBackendTestApp(t, fake, true)
	for range 3 {
		if backend := app.selectShellBackend(context.Background()); backend == nil || backend.Name() != "wadb" {
			t.Fatalf("backend = %v, want wadb fallback", backend)
		}
	}
	if len(fake.calls) != 1 {
		t.Fatalf("status queried %d times, want 1 (cached)", len(fake.calls))
	}
	if st := app.cachedShizuku(); st.State != "unknown" || st.Ready {
		t.Fatalf("cached status %+v, want unknown/not ready", st)
	}
}

// The feature switch and pause gate both backends: Revoke All and pause
// cut shell access whichever backend was serving.
func TestSelectShellBackendGated(t *testing.T) {
	off := newBackendTestApp(t, &fakeShizukuRPC{state: "ready"}, false)
	if backend := off.selectShellBackend(context.Background()); backend != nil {
		t.Fatalf("feature off: backend %s, want nil", backend.Name())
	}
	paused := newBackendTestApp(t, &fakeShizukuRPC{state: "ready"}, true)
	paused.setPaused(true)
	if backend := paused.selectShellBackend(context.Background()); backend != nil {
		t.Fatalf("paused: backend %s, want nil", backend.Name())
	}
	if backend := (&App{}).selectShellBackend(context.Background()); backend != nil {
		t.Fatalf("no wadb manager: backend %s, want nil", backend.Name())
	}
}

// Ready is derived from the state string, not trusted from the wire.
func TestQueryShizukuDerivesReady(t *testing.T) {
	fake := &fakeShizukuRPC{handler: func(action string, params map[string]any) (json.RawMessage, error) {
		return json.RawMessage(`{"state":"inactive","ready":true}`), nil
	}}
	app := newBackendTestApp(t, fake, true)
	st, err := app.queryShizuku(context.Background())
	if err != nil || st.Ready {
		t.Fatalf("status %+v err %v, want inactive/not ready", st, err)
	}
}

// The Shizuku backend speaks the shizuku_* RPCs: shell output, stat size,
// copy byte count, and stream ports bridged over loopback.
func TestShizukuBackendOps(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		_, _ = conn.Write([]byte("hello"))
		_, _ = io.Copy(io.Discard, conn)
	}()
	port := ln.Addr().(*net.TCPAddr).Port

	fake := &fakeShizukuRPC{handler: func(action string, params map[string]any) (json.RawMessage, error) {
		switch action {
		case "shizuku_status":
			return json.RawMessage(`{"state":"ready","ready":true}`), nil
		case "shizuku_shell":
			if params["cmd"] == "stat -c %s /data/local/tmp/x.jar 2>/dev/null || echo -1" {
				return json.RawMessage(`{"exit":0,"output":"1234\n"}`), nil
			}
			return json.RawMessage(`{"exit":0,"output":"uid=2000(shell)\n"}`), nil
		case "shizuku_copy":
			return json.RawMessage(`{"bytes":4}`), nil
		case "shizuku_stream":
			if params["kind"] != "abstract" || params["arg"] != "scrcpy_00000001" {
				t.Errorf("stream params %v", params)
			}
			return json.Marshal(map[string]any{"port": port})
		}
		return nil, errors.New("unexpected action " + action)
	}}
	app := newBackendTestApp(t, fake, true)
	backend := app.selectShellBackend(context.Background())
	if backend == nil || backend.Name() != "shizuku" || !backend.Ready() {
		t.Fatalf("backend %v, want ready shizuku", backend)
	}
	ctx := context.Background()
	out, err := backend.Shell(ctx, "id")
	if err != nil || out != "uid=2000(shell)\n" {
		t.Fatalf("shell out %q err %v", out, err)
	}
	size, err := backend.StatSize(ctx, "/data/local/tmp/x.jar")
	if err != nil || size != 1234 {
		t.Fatalf("stat size %d err %v", size, err)
	}
	if err := backend.PushFile(ctx, "/data/app/jar", "/data/local/tmp/x.jar", []byte("1234")); err != nil {
		t.Fatalf("push: %v", err)
	}
	if err := backend.PushFile(ctx, "/data/app/jar", "/data/local/tmp/x.jar", []byte("12345")); err == nil {
		t.Fatal("push with short copy count succeeded")
	}
	conn, err := backend.Open(ctx, "localabstract:scrcpy_00000001")
	if err != nil {
		t.Fatalf("open abstract: %v", err)
	}
	defer conn.Close()
	buf := make([]byte, 5)
	if _, err := io.ReadFull(conn, buf); err != nil || string(buf) != "hello" {
		t.Fatalf("stream read %q err %v", buf, err)
	}
	if _, err := backend.Open(ctx, "tcp:1234"); err == nil {
		t.Fatal("unsupported service opened")
	}
}

// phone_status carries shell_backend and shizuku_state in background_display.
func TestInjectBackgroundDisplayShellBackend(t *testing.T) {
	app := newBackendTestApp(t, &fakeShizukuRPC{state: "ready"}, true)
	_, _ = app.queryShizuku(context.Background())
	out := app.injectBackgroundDisplay(json.RawMessage(`{"screen_on":true}`))
	var m map[string]any
	if err := json.Unmarshal(out, &m); err != nil {
		t.Fatal(err)
	}
	bg, ok := m["background_display"].(map[string]any)
	if !ok || bg["shell_backend"] != "shizuku" || bg["shizuku_state"] != "ready" {
		t.Fatalf("background_display = %v", m["background_display"])
	}
}
