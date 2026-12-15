package main

import (
	"testing"
	"time"
)

func TestDecideRecovery(t *testing.T) {
	// shellReady is the selected backend's readiness: Shizuku ready, or
	// wireless debugging connected/ready. Neither ready (Shizuku
	// inactive after reboot, wireless debugging off) waits quietly.
	cases := []struct {
		want, running bool
		shellReady    bool
		due           bool
		wantAction    recoveryAction
	}{
		{false, false, true, true, recoveryIdle},
		{true, true, true, true, recoveryIdle},
		{true, false, true, true, recoveryReopen},
		{true, false, true, false, recoveryWaitShell},
		{true, false, false, true, recoveryWaitShell},
		{false, false, false, true, recoveryIdle},
	}
	for i, c := range cases {
		if got := decideRecovery(c.want, c.running, c.shellReady, c.due); got != c.wantAction {
			t.Errorf("case %d: got %d want %d", i, got, c.wantAction)
		}
	}
}

func TestRecoveryBackoff(t *testing.T) {
	var r recoveryBackoff
	now := time.Unix(1000, 0)
	if !r.due(now) {
		t.Fatal("fresh backoff should be due")
	}
	r.failed(now)
	if r.due(now.Add(4 * time.Second)) {
		t.Fatal("due too early after first failure")
	}
	if !r.due(now.Add(5 * time.Second)) {
		t.Fatal("not due after 5s")
	}
	for range 10 {
		r.failed(now)
	}
	if r.delay != 60*time.Second {
		t.Fatalf("delay capped at %s, want 60s", r.delay)
	}
	r.reset()
	if !r.due(now) || r.delay != 0 {
		t.Fatal("reset did not clear backoff")
	}
}

// A session that dies while wanted reports recovering with the app to
// restore; an explicit stop clears the desired state.
func TestBgDesiredState(t *testing.T) {
	var b bgDisplay
	b.want, b.wantPkg = true, "com.miui.calculator"
	st := b.status()
	if st.Running || !st.Recovering || st.Package != "com.miui.calculator" {
		t.Fatalf("interrupted status: %+v", st)
	}
	if want, pkg := b.desired(); !want || pkg != "com.miui.calculator" {
		t.Fatalf("desired: %v %q", want, pkg)
	}
	b.stop()
	st = b.status()
	if st.Recovering {
		t.Fatalf("explicit stop still recovering: %+v", st)
	}
	if want, _ := b.desired(); want {
		t.Fatal("explicit stop kept desired state")
	}
}
