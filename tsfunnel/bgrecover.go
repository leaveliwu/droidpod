package main

// Stage 4 hardening: background-display self-recovery. When shell
// drops (wireless debugging turned off, or Shizuku stopped), the scrcpy
// session dies with it; the desired state (bgDisplay.want/wantPkg)
// survives, and this supervisor reopens the display with the same app
// once a shell backend is ready again. Backend selection prefers
// Shizuku and falls back to wireless debugging (shellbackend.go); when
// neither is ready the loop only waits — it never retries a start
// against a dead backend, and the Java watchdog does not pop the
// wireless-debugging dialog for a Shizuku user. The Java side
// re-enables wireless debugging itself (WRITE_SECURE_SETTINGS, Mika's
// approach) only for the fallback path and notifies the person only
// when that fails; this loop is the Go half: reopen, restore, with
// backoff so a flapping connection is not hammered. The same tick
// drives the ondemand idle close (bgmode.go).

import (
	"context"
	"log"
	"time"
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

// decideRecovery: shellReady is whether the selected backend (Shizuku
// when ready, else wireless debugging) can serve shell right now. When
// it cannot — Shizuku inactive after a reboot, wireless debugging off —
// the supervisor waits quietly; the settings card and one notification
// tell the person to re-activate, nothing retries in a loop.
func decideRecovery(want, running, shellReady, due bool) recoveryAction {
	if !want || running {
		return recoveryIdle
	}
	if shellReady && due {
		return recoveryReopen
	}
	return recoveryWaitShell
}

// startBgRecovery runs the supervisor for the life of the process.
func (a *App) startBgRecovery() {
	go func() {
		var backoff recoveryBackoff
		ticker := time.NewTicker(3 * time.Second)
		defer ticker.Stop()
		for now := range ticker.C {
			// Ondemand lifecycle first: close after the idle window,
			// and stop wanting a dropped session once it has passed.
			// The app watchdog turns the counted close into a
			// bg_task_status event; no notification is posted.
			a.bg.closeIfIdle()
			a.bg.expireOndemandWant()
			if a.wadb == nil {
				continue
			}
			want, pkg := a.bg.desired()
			st := a.bg.status()
			if st.Running {
				backoff.reset()
				continue
			}
			if !want {
				backoff.reset()
				continue
			}
			// Fresh backend selection each tick: Shizuku coming back
			// (re-activated after a reboot) is picked up within seconds,
			// and a dead Shizuku falls back to wireless debugging.
			selCtx, selCancel := context.WithTimeout(context.Background(), 5*time.Second)
			backend := a.selectShellBackend(selCtx)
			selCancel()
			shellReady := backend != nil && backend.Ready()
			switch decideRecovery(want, st.Running, shellReady, backoff.due(now)) {
			case recoveryReopen:
				ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
				_, err := a.bg.ensure(ctx, backend, pkg)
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

// startResidentBg opens the display now when resident mode was just
// selected (or the feature/pause came back on) and shell is already
// ready. When shell is not ready it does nothing: want is set, so the
// recovery supervisor opens it as soon as a backend returns.
func (a *App) startResidentBg() {
	go func() {
		selCtx, selCancel := context.WithTimeout(context.Background(), 5*time.Second)
		backend := a.selectShellBackend(selCtx)
		selCancel()
		if backend == nil || !backend.Ready() {
			return
		}
		_, pkg := a.bg.desired()
		ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
		defer cancel()
		if _, err := a.bg.ensure(ctx, backend, pkg); err != nil {
			log.Printf("[BgDisplay] resident start failed (recovery will retry): %v", err)
		}
	}()
}
