package main

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// fakeShellBackend stands in for Shizuku/wadb and plays the scrcpy
// server's side of the sockets well enough for bgDisplay.start: the
// jar is already installed, the shell stream prints the new-display
// log line, and the video socket carries the dummy byte, device name
// and codec header.
type fakeShellBackend struct {
	mu     sync.Mutex
	jarLen int64
	starts int
}

func (f *fakeShellBackend) Name() string { return "fake" }
func (f *fakeShellBackend) Ready() bool  { return true }
func (f *fakeShellBackend) Shell(ctx context.Context, cmd string) (string, error) {
	return "ok", nil
}
func (f *fakeShellBackend) StatSize(ctx context.Context, remote string) (int64, error) {
	return f.jarLen, nil
}
func (f *fakeShellBackend) PushFile(ctx context.Context, localPath, remote string, data []byte) error {
	return nil
}
func (f *fakeShellBackend) Open(ctx context.Context, service string) (net.Conn, error) {
	client, server := net.Pipe()
	switch {
	case strings.HasPrefix(service, "shell:"):
		f.mu.Lock()
		f.starts++
		f.mu.Unlock()
		go func() {
			_, _ = server.Write([]byte("[server] INFO: New display: 1080x2340/440 (id=7)\n"))
			// Keep the pipe open until the session closes it.
			buf := make([]byte, 1)
			_, _ = server.Read(buf)
		}()
	case strings.HasPrefix(service, "localabstract:"):
		go func() {
			// Video socket: dummy byte, 64-byte device name, codec.
			// The control socket is opened second and stays silent;
			// writing the header there too is harmless because the
			// client discards control bytes.
			_, _ = server.Write([]byte{0})
			_, _ = server.Write(make([]byte, 64))
			_, _ = server.Write([]byte("h264"))
			buf := make([]byte, 64)
			for {
				if _, err := server.Read(buf); err != nil {
					return
				}
			}
		}()
	}
	return client, nil
}

func (f *fakeShellBackend) startCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.starts
}

// bgTestRig is a bgDisplay with a fake clock, a temp jar and a fake
// backend, as the app would have set it up via bg_params.
type bgTestRig struct {
	b       *bgDisplay
	backend *fakeShellBackend
	jarPath string
	mu      sync.Mutex
	now     time.Time
}

func newBgTestRig(t *testing.T) *bgTestRig {
	t.Helper()
	jar := filepath.Join(t.TempDir(), "scrcpy.jar")
	if err := os.WriteFile(jar, []byte("fake jar"), 0o600); err != nil {
		t.Fatal(err)
	}
	r := &bgTestRig{
		b:       &bgDisplay{},
		backend: &fakeShellBackend{jarLen: int64(len("fake jar"))},
		jarPath: jar,
		now:     time.Unix(1_700_000_000, 0),
	}
	r.b.nowFn = func() time.Time {
		r.mu.Lock()
		defer r.mu.Unlock()
		return r.now
	}
	return r
}

func (r *bgTestRig) advance(d time.Duration) {
	r.mu.Lock()
	r.now = r.now.Add(d)
	r.mu.Unlock()
}

func (r *bgTestRig) setParams(t *testing.T, mode string) bool {
	t.Helper()
	startNow, err := r.b.setParams(r.jarPath, 1080, 2340, 440, true, mode, "")
	if err != nil {
		t.Fatalf("setParams(%s): %v", mode, err)
	}
	return startNow
}

func (r *bgTestRig) ensure(t *testing.T) bgStatus {
	t.Helper()
	st, err := r.b.ensure(context.Background(), r.backend, "")
	if err != nil {
		t.Fatalf("ensure: %v", err)
	}
	if !st.Running {
		t.Fatalf("ensure did not open the display: %+v", st)
	}
	return st
}

// The root-cause fix: parameters pushed once (as the app now does on
// every start) are remembered, so ensure opens the display with no
// settings self-check in between.
func TestBgParamsRememberedEnsureOpens(t *testing.T) {
	r := newBgTestRig(t)
	if startNow := r.setParams(t, bgModeOndemand); startNow {
		t.Fatal("ondemand params asked for an immediate start")
	}
	st := r.ensure(t)
	if st.DisplayID != 7 || st.BgMode != bgModeOndemand || !st.ParamsReady {
		t.Fatalf("status after ensure: %+v", st)
	}
	r.b.stop()
}

// Without parameters the error says so honestly (and never tells the
// agent to tap a self-check); an app-side parameter failure is
// reported as-is.
func TestBgEnsureWithoutParams(t *testing.T) {
	r := newBgTestRig(t)
	_, err := r.b.ensure(context.Background(), r.backend, "")
	if err == nil || !strings.Contains(err.Error(), "not received") {
		t.Fatalf("ensure without params: %v", err)
	}
	if strings.Contains(err.Error(), "test button") {
		t.Fatalf("error still sends the agent to the self-check: %v", err)
	}
	if _, err := r.b.setParams("", 0, 0, 0, true, bgModeOndemand,
		"extract scrcpy jar: no space left on device"); err != nil {
		t.Fatal(err)
	}
	_, err = r.b.ensure(context.Background(), r.backend, "")
	if err == nil || !strings.Contains(err.Error(), "no space left") {
		t.Fatalf("ensure with params error: %v", err)
	}
}

func TestBgModeOffRefusesAndStops(t *testing.T) {
	r := newBgTestRig(t)
	r.setParams(t, bgModeOndemand)
	r.ensure(t)

	// Switching to off closes the running display at once.
	r.setParams(t, bgModeOff)
	if st := r.b.status(); st.Running || st.BgMode != bgModeOff {
		t.Fatalf("after switching off: %+v", st)
	}
	// Agent operations and explicit starts are refused, naming the mode.
	if _, err := r.b.ensure(context.Background(), r.backend, ""); err == nil ||
		!strings.Contains(err.Error(), "mode is off") {
		t.Fatalf("ensure in off mode: %v", err)
	}
	if _, err := r.b.start(context.Background(), r.backend, r.jarPath, 1080, 2340, 440, "", true); err == nil ||
		!strings.Contains(err.Error(), "mode is off") {
		t.Fatalf("start in off mode: %v", err)
	}
	if r.backend.startCount() != 1 {
		t.Fatalf("off mode started the server again: %d starts", r.backend.startCount())
	}
	// Back to ondemand: the next operation opens it again.
	r.setParams(t, bgModeOndemand)
	r.ensure(t)
	r.b.stop()
}

func TestBgOndemandIdleClose(t *testing.T) {
	r := newBgTestRig(t)
	r.setParams(t, bgModeOndemand)
	r.ensure(t)

	// Activity refreshes the timer: 1m, operate, 1m59s more is fine.
	r.advance(time.Minute)
	r.ensure(t)
	r.advance(bgIdleTimeout - time.Second)
	if r.b.closeIfIdle() {
		t.Fatal("closed before the idle timeout")
	}
	// Past 2 minutes without an operation it closes itself, once,
	// and stops wanting recovery.
	r.advance(2 * time.Second)
	if !r.b.closeIfIdle() {
		t.Fatal("did not close after the idle timeout")
	}
	st := r.b.status()
	if st.Running || st.IdleClosedSeq != 1 {
		t.Fatalf("after idle close: %+v", st)
	}
	if want, _ := r.b.desired(); want {
		t.Fatal("idle close kept the desired state; recovery would reopen it")
	}
	if r.b.closeIfIdle() {
		t.Fatal("idle close fired twice")
	}
	// The next background operation reopens it.
	r.ensure(t)
	if r.backend.startCount() != 2 {
		t.Fatalf("starts = %d, want 2", r.backend.startCount())
	}
	r.b.stop()
}

func TestBgResidentParamsStartNow(t *testing.T) {
	r := newBgTestRig(t)
	// First parameters in resident mode: open right away.
	if !r.setParams(t, bgModeResident) {
		t.Fatal("first resident params did not ask to start")
	}
	r.ensure(t)
	// Repeat pushes (every app start / sync) never reopen or restart.
	if r.setParams(t, bgModeResident) {
		t.Fatal("repeat resident params asked to start again")
	}
	r.b.stop()
	if r.setParams(t, bgModeResident) {
		t.Fatal("repeat resident params reopened a display the person stopped")
	}
	// Switching into resident does ask.
	r.setParams(t, bgModeOndemand)
	if !r.setParams(t, bgModeResident) {
		t.Fatal("switching to resident did not ask to start")
	}
	// Resident never idle-closes.
	r.ensure(t)
	r.advance(10 * time.Minute)
	if r.b.closeIfIdle() {
		t.Fatal("resident display idle-closed")
	}
	// Switching resident -> ondemand grants a full idle window.
	r.setParams(t, bgModeOndemand)
	if r.b.closeIfIdle() {
		t.Fatal("closed immediately after switching to ondemand")
	}
	r.advance(bgIdleTimeout + time.Second)
	if !r.b.closeIfIdle() {
		t.Fatal("did not idle-close after switching to ondemand")
	}
}

func TestBgExpireOndemandWant(t *testing.T) {
	r := newBgTestRig(t)
	r.setParams(t, bgModeOndemand)
	r.ensure(t)
	// Session drops; recovery wants it back, but only within the
	// idle window since the last operation.
	r.b.mu.Lock()
	r.b.sess = nil
	r.b.mu.Unlock()
	r.advance(time.Minute)
	r.b.expireOndemandWant()
	if want, _ := r.b.desired(); !want {
		t.Fatal("want expired inside the idle window")
	}
	r.advance(bgIdleTimeout)
	r.b.expireOndemandWant()
	if want, _ := r.b.desired(); want {
		t.Fatal("want kept past the idle window")
	}
}

func TestBgModeInvalidAndDefault(t *testing.T) {
	r := newBgTestRig(t)
	if _, err := r.b.setParams(r.jarPath, 1080, 2340, 440, true, "sometimes", ""); err == nil {
		t.Fatal("unknown mode accepted")
	}
	if got := r.b.Mode(); got != bgModeOndemand {
		t.Fatalf("default mode = %q, want ondemand", got)
	}
	// phone_status carries the mode even before any params arrive.
	app := &App{}
	out := app.injectBackgroundDisplay(json.RawMessage(`{"screen_on":true}`))
	var m map[string]any
	if err := json.Unmarshal(out, &m); err != nil {
		t.Fatal(err)
	}
	bg := m["background_display"].(map[string]any)
	if bg["bg_mode"] != bgModeOndemand {
		t.Fatalf("background_display.bg_mode = %v", bg["bg_mode"])
	}
}
