package main

import (
	"net/http"
	"testing"

	"github.com/HyunSeob/droidpod/tsfunnel/wadb"
)

// The wadb control endpoint drives the manager through the sealed link
// and answers with the state after each op. Pairing and shell against a
// real adbd are covered by the wadb package tests with a fake adbd; here
// the phone side is absent, so shell_id must fail cleanly while off.
func TestControlWadb(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.wadb = wadb.NewManager(t.TempDir(), "DroidPod")
	ctl := newControlServer(t, app)

	status, out := control(t, ctl, "secret", "POST", "/control/wadb", `{"op":"status"}`)
	if status != http.StatusOK || out["ok"] != true || out["on"] != false ||
		out["paired"] != false || out["status"] != "off" {
		t.Fatalf("status: %d %v", status, out)
	}

	// shell_id while off: an operational failure, not a 500.
	status, out = control(t, ctl, "secret", "POST", "/control/wadb", `{"op":"shell_id"}`)
	if status != http.StatusOK || out["ok"] != false || out["error"] == nil || out["shell_id"] != nil {
		t.Fatalf("shell_id while off: %d %v", status, out)
	}

	status, out = control(t, ctl, "secret", "POST", "/control/wadb", `{"op":"on"}`)
	if status != http.StatusOK || out["ok"] != true || out["on"] != true || out["status"] != "unpaired" {
		t.Fatalf("on: %d %v", status, out)
	}

	status, out = control(t, ctl, "secret", "POST", "/control/wadb", `{"op":"port","port":37123}`)
	if status != http.StatusOK || out["ok"] != true || out["port"] != float64(37123) {
		t.Fatalf("port: %d %v", status, out)
	}

	// Pairing without a code is refused before anything is dialled, and
	// the answer never echoes a code back.
	status, out = control(t, ctl, "secret", "POST", "/control/wadb", `{"op":"pair","port":37124}`)
	if status != http.StatusOK || out["ok"] != false || out["paired"] != false {
		t.Fatalf("pair without code: %d %v", status, out)
	}

	status, out = control(t, ctl, "secret", "POST", "/control/wadb", `{"op":"bogus"}`)
	if status != http.StatusBadRequest || out["ok"] != false {
		t.Fatalf("unknown op: %d %v", status, out)
	}

	// Revoke All turns wadb off too.
	status, _ = control(t, ctl, "secret", "POST", "/control/revoke_all", `{}`)
	if status != http.StatusOK {
		t.Fatalf("revoke_all: %d", status)
	}
	status, out = control(t, ctl, "secret", "POST", "/control/wadb", `{"op":"status"}`)
	if status != http.StatusOK || out["on"] != false || out["status"] != "off" {
		t.Fatalf("after revoke_all: %d %v", status, out)
	}

	// Without the sealed link nothing reaches the endpoint.
	status, _ = control(t, ctl, "wrong", "POST", "/control/wadb", `{"op":"on"}`)
	if status != http.StatusUnauthorized {
		t.Fatalf("wrong secret: %d", status)
	}
	if app.wadb.On() {
		t.Fatal("an unauthenticated request turned wadb on")
	}
}
