package main

// Stage 4 hardening: background-display self-recovery. When wireless
// debugging drops, the scrcpy session dies with it; the desired state
// (bgDisplay.want/wantPkg) survives, and this supervisor reopens the
// display with the same app once shell is reachable again. The Java
// side re-enables wireless debugging itself (WRITE_SECURE_SETTINGS,
// Mika's approach) and notifies the person only when that fails; this
// loop is the Go half: reconnect, reopen, restore, with backoff so a
// flapping connection is not hammered.

import (
	"context"
	"log"
	"time"

	"github.com/HyunSeob/droidpod/tsfunnel/wadb"
)

// recoveryBackoff spaces reopen attempts: 5 s doubling to a 60 s cap,
// reset by success or by the session running again.
type recoveryBackoff struct {
	next  time.Time
	delay time.Duration
}

func (r *recoveryBackoff) due(now time.Time) bool {
	return !now.Before(r.next)
}

func (r *recoveryBackoff) failed(now time.Time) {
	if r.delay < 5*time.Second {
		r.delay = 5 * time.Second
	} else if r.delay < 60*time.Second {
		r.delay *= 2
		if r.delay > 60*time.Second {
			r.delay = 60 * time.Second
		}
	}
	r.next = now.Add(r.delay)
}

func (r *recoveryBackoff) reset() {
	r.next = time.Time{}
	r.delay = 0
}

// recoveryAction is what one supervisor tick decided; split out so the
// policy is unit-testable without a phone.
type recoveryAction int

const (
	recoveryIdle recoveryAction = iota
	recoveryWaitShell
	recoveryReopen
)

func decideRecovery(want, running bool, shell wadb.Status, due bool) recoveryAction {
	if !want || running {
		return recoveryIdle
	}
	switch shell {
	case wadb.StatusConnected, wadb.StatusReady:
		if due {
			return recoveryReopen
		}
		return recoveryWaitShell
	default:
		// off / unpaired / no_port / refused / failed: shell cannot be
		// reached yet. The Java watchdog re-enables wireless debugging
		// or asks the person to; reopening waits for the port.
		return recoveryWaitShell
	}
}

// startBgRecovery runs the supervisor for the life of the process.
func (a *App) startBgRecovery() {
	go func() {
		var backoff recoveryBackoff
		ticker := time.NewTicker(3 * time.Second)
		defer ticker.Stop()
		for now := range ticker.C {
			if a.wadb == nil {
				continue
			}
			want, pkg := a.bg.desired()
			st := a.bg.status()
			if st.Running {
				backoff.reset()
				continue
			}
			switch decideRecovery(want, st.Running, a.wadb.State().Status, backoff.due(now)) {
			case recoveryReopen:
				ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
				_, err := a.bg.ensure(ctx, a.wadb, pkg)
				cancel()
				if err != nil {
					backoff.failed(time.Now())
					log.Printf("[BgDisplay] reopen failed, backing off %s: %v", backoff.delay, err)
				} else {
					backoff.reset()
					log.Printf("[BgDisplay] reopened after interruption, restored %s", pkg)
				}
			case recoveryIdle:
				backoff.reset()
			}
		}
	}()
}
