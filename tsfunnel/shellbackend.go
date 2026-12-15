package main

// Shell backends for the background display (fork.7). The display needs
// shell identity on this phone: to push the scrcpy jar to
// /data/local/tmp, run it with app_process, and connect to its abstract
// sockets. Two ways to hold that identity:
//
//   - Shizuku (preferred): the person installs Shizuku, activates it once
//     through wireless debugging and authorizes DroidPod. After that the
//     app binds a UserService running as shell, and wireless debugging
//     can stay off — no adb connection to keep alive, no system dialog
//     when it drops. Reached through the phone RPC (shizuku_* actions in
//     RpcDispatcher); streams come back as loopback ports bridged by the
//     UserService process.
//   - Wireless debugging (fallback, the original Pinky route): tsfunnel
//     holds an ADB-over-TLS connection to the phone's own adbd (the wadb
//     package). It needs wireless debugging on and paired, and MIUI /
//     the system keep turning that off.
//
// Selection happens fresh before every start/ensure/grant: Shizuku when
// it reports ready, otherwise wadb. The background-screen switch (wadb
// On) gates both, so turning the feature off — or Revoke All — cuts
// shell access entirely whichever backend was in use.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/HyunSeob/droidpod/tsfunnel/wadb"
)

// shellBackend is one way to act as shell on this phone. Open takes an
// adb-style service name ("shell:<cmd>" or "localabstract:<name>") so
// the scrcpy session code does not care which backend serves it.
type shellBackend interface {
	Name() string // "shizuku" or "wadb"
	// Ready reports whether this backend can serve shell right now,
	// without dialling. Recovery waits on it instead of hammering.
	Ready() bool
	Shell(ctx context.Context, cmd string) (string, error)
	Open(ctx context.Context, service string) (net.Conn, error)
	StatSize(ctx context.Context, remote string) (int64, error)
	// PushFile copies a local file (the extracted scrcpy jar) to remote.
	// data is the file's contents, already read by the caller for its
	// hash; backends that copy by path may ignore it.
	PushFile(ctx context.Context, localPath, remote string, data []byte) error
}

// shizukuStatus is the app's answer to the shizuku_status RPC. State is
// one of not_installed / inactive / unauthorized / ready (ShizukuState
// in the app); only ready may serve shell.
type shizukuStatus struct {
	State        string `json:"state"`
	Installed    bool   `json:"installed"`
	Running      bool   `json:"running"`
	Authorized   bool   `json:"authorized"`
	Ready        bool   `json:"ready"`
	Engaged      bool   `json:"engaged"`
	ServiceBound bool   `json:"service_bound"`
	UID          int    `json:"uid,omitempty"`
	Version      int    `json:"version,omitempty"`
}

// shizukuCacheTTL bounds how often the app is asked for Shizuku state:
// the settings card and the watchdog poll /control/wadb every few
// seconds, and backend selection runs before every display operation.
const shizukuCacheTTL = 1500 * time.Millisecond

// queryShizuku asks the app for Shizuku state (cached briefly). A failed
// query reports not-ready with the error, never a stale ready: falling
// back to wireless debugging is always safe, using a dead Shizuku is not.
func (a *App) queryShizuku(ctx context.Context) (shizukuStatus, error) {
	a.shellMu.Lock()
	if !a.shizukuAt.IsZero() && time.Since(a.shizukuAt) < shizukuCacheTTL {
		st := a.shizukuLast
		a.shellMu.Unlock()
		return st, nil
	}
	a.shellMu.Unlock()

	rpc := a.shizukuRPC
	if rpc == nil {
		if a.link == nil {
			return shizukuStatus{State: "unknown"}, errors.New("phone bridge not configured")
		}
		rpc = a.callPhoneRPC
	}
	qctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	raw, err := rpc(qctx, "shizuku_status", nil)
	if err != nil {
		// Cache the failure briefly too, so a down bridge is not
		// dialled on every poll; selection falls back to wadb.
		a.shellMu.Lock()
		a.shizukuLast = shizukuStatus{State: "unknown"}
		a.shizukuAt = time.Now()
		a.shellMu.Unlock()
		return shizukuStatus{State: "unknown"}, err
	}
	var st shizukuStatus
	if err := json.Unmarshal(raw, &st); err != nil {
		return shizukuStatus{State: "unknown"}, fmt.Errorf("shizuku_status: %w", err)
	}
	if st.State == "" {
		st.State = "unknown"
	}
	// Ready is derived, not trusted: only the ready state may serve.
	st.Ready = st.State == "ready"
	a.shellMu.Lock()
	a.shizukuLast = st
	a.shizukuAt = time.Now()
	a.shellMu.Unlock()
	return st, nil
}

// cachedShizuku returns the last queried state without an RPC, for
// phone_status assembly. The watchdog's status poll keeps it fresh.
func (a *App) cachedShizuku() shizukuStatus {
	a.shellMu.Lock()
	defer a.shellMu.Unlock()
	if a.shizukuLast.State == "" {
		return shizukuStatus{State: "unknown"}
	}
	return a.shizukuLast
}

// shellBackendName is the backend that would serve shell now, from the
// cached Shizuku state: shizuku when ready, wadb otherwise.
func (a *App) shellBackendName() string {
	if a.cachedShizuku().Ready {
		return "shizuku"
	}
	return "wadb"
}

// selectShellBackend picks the backend for one operation: Shizuku when
// ready, else wireless debugging. It returns nil when the background
// screen feature is off or DroidPod is paused — the switch and the kill
// switch gate both backends, so Revoke All / pause cut shell entirely.
func (a *App) selectShellBackend(ctx context.Context) shellBackend {
	if a.wadb == nil || !a.wadb.On() || a.isPaused() {
		return nil
	}
	if st, err := a.queryShizuku(ctx); err == nil && st.Ready {
		return &shizukuBackend{app: a}
	}
	return &wadbBackend{m: a.wadb}
}

// stopShizukuService asks the app to unbind and destroy the Shizuku
// UserService (feature off / Revoke All). Best effort: the service is
// daemon=false, so it also dies with the app process.
func (a *App) stopShizukuService(ctx context.Context) {
	rpc := a.shizukuRPC
	if rpc == nil {
		if a.link == nil {
			return
		}
		rpc = a.callPhoneRPC
	}
	qctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	_, _ = rpc(qctx, "shizuku_stop", nil)
	a.shellMu.Lock()
	a.shizukuAt = time.Time{}
	a.shellMu.Unlock()
}

// ---- Wireless-debugging backend -------------------------------------------

type wadbBackend struct{ m *wadb.Manager }

func (b *wadbBackend) Name() string { return "wadb" }

func (b *wadbBackend) Ready() bool {
	st := b.m.State()
	return st.On && st.Paired &&
		(st.Status == wadb.StatusConnected || st.Status == wadb.StatusReady)
}

func (b *wadbBackend) Shell(ctx context.Context, cmd string) (string, error) {
	return b.m.Shell(ctx, cmd)
}

func (b *wadbBackend) Open(ctx context.Context, service string) (net.Conn, error) {
	return b.m.Open(ctx, service)
}

func (b *wadbBackend) StatSize(ctx context.Context, remote string) (int64, error) {
	return b.m.StatSize(ctx, remote)
}

func (b *wadbBackend) PushFile(ctx context.Context, localPath, remote string, data []byte) error {
	if data == nil {
		var err error
		data, err = os.ReadFile(localPath)
		if err != nil {
			return err
		}
	}
	return b.m.Push(ctx, remote, data)
}

// ---- Shizuku backend --------------------------------------------------------

type shizukuBackend struct{ app *App }

func (b *shizukuBackend) Name() string { return "shizuku" }

// Ready is true by construction: this backend is only selected when the
// app just reported Shizuku ready. If it dies mid-operation the RPC
// fails with shizuku_<state> and the next selection falls back.
func (b *shizukuBackend) Ready() bool { return true }

func (b *shizukuBackend) rpc(ctx context.Context, action string, params map[string]any) (json.RawMessage, error) {
	rpc := b.app.shizukuRPC
	if rpc == nil {
		rpc = b.app.callPhoneRPC
	}
	return rpc(ctx, action, params)
}

func (b *shizukuBackend) Shell(ctx context.Context, cmd string) (string, error) {
	raw, err := b.rpc(ctx, "shizuku_shell", map[string]any{"cmd": cmd})
	if err != nil {
		return "", err
	}
	var res struct {
		Exit   int    `json:"exit"`
		Output string `json:"output"`
	}
	if err := json.Unmarshal(raw, &res); err != nil {
		return "", fmt.Errorf("shizuku_shell: %w", err)
	}
	// Match the wadb shell contract: output is returned and callers
	// check it; a non-zero exit alone is not an error here either,
	// because adbd's shell: service does not report one.
	return res.Output, nil
}

func (b *shizukuBackend) Open(ctx context.Context, service string) (net.Conn, error) {
	var kind, arg string
	switch {
	case strings.HasPrefix(service, "shell:"):
		kind, arg = "exec", strings.TrimPrefix(service, "shell:")
	case strings.HasPrefix(service, "localabstract:"):
		kind, arg = "abstract", strings.TrimPrefix(service, "localabstract:")
	default:
		return nil, fmt.Errorf("shizuku backend: unsupported service %q", service)
	}
	raw, err := b.rpc(ctx, "shizuku_stream", map[string]any{"kind": kind, "arg": arg})
	if err != nil {
		return nil, err
	}
	var res struct {
		Port int `json:"port"`
	}
	if err := json.Unmarshal(raw, &res); err != nil || res.Port <= 0 || res.Port > 65535 {
		return nil, fmt.Errorf("shizuku_stream: bad port in %s", raw)
	}
	// The UserService bridges this loopback port to the process or
	// abstract socket; closing the connection tears that side down.
	d := net.Dialer{Timeout: 5 * time.Second}
	conn, err := d.DialContext(ctx, "tcp", "127.0.0.1:"+strconv.Itoa(res.Port))
	if err != nil {
		return nil, fmt.Errorf("shizuku stream dial: %w", err)
	}
	return conn, nil
}

func (b *shizukuBackend) StatSize(ctx context.Context, remote string) (int64, error) {
	// stat -c %s is toybox; -1 when the file is missing, like wadb.
	out, err := b.Shell(ctx, "stat -c %s "+remote+" 2>/dev/null || echo -1")
	if err != nil {
		return -1, err
	}
	n, err := strconv.ParseInt(strings.TrimSpace(out), 10, 64)
	if err != nil {
		return -1, fmt.Errorf("stat %s: unexpected output %q", remote, strings.TrimSpace(out))
	}
	return n, nil
}

func (b *shizukuBackend) PushFile(ctx context.Context, localPath, remote string, data []byte) error {
	// The app stages the file somewhere shell can read when the direct
	// copy from app-private storage is refused (ShizukuShell.copy).
	raw, err := b.rpc(ctx, "shizuku_copy", map[string]any{"src": localPath, "dst": remote})
	if err != nil {
		return err
	}
	var res struct {
		Bytes int64 `json:"bytes"`
	}
	if err := json.Unmarshal(raw, &res); err != nil {
		return fmt.Errorf("shizuku_copy: %w", err)
	}
	if data != nil && res.Bytes != int64(len(data)) {
		return fmt.Errorf("shizuku_copy: copied %d of %d bytes", res.Bytes, len(data))
	}
	return nil
}
