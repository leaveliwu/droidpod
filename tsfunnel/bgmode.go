package main

// Background-display opening modes (fork.8). The settings card offers
// three, stored in the app's Prefs and pushed here with the start
// parameters (op bg_params) whenever the app or this process starts,
// and on every change:
//
//   - resident: keep the display open; a session that drops is reopened
//     by the recovery supervisor, and switching to resident (or turning
//     the feature / pause back on) opens it right away when shell is
//     ready. An explicit stop (floating card, settings) still closes
//     it until the next background operation or mode change.
//   - ondemand (default, including for upgrades): the first background
//     operation opens it, every background operation refreshes the idle
//     timer, and after bgIdleTimeout with no background operation it
//     closes by itself. The next operation reopens it. No notification;
//     the app turns the idle close into a bg_task_status agent event.
//   - off: background operations are refused with an error naming the
//     mode; switching to off closes a running display at once.
//
// The mode is the display's lifecycle only. The Background screen
// master switch (wadb On) remains the shell authorization gate for
// both backends, and pause / Revoke All stop everything regardless of
// mode, so there is no pair of switches that can contradict each
// other: master off or paused means no shell at all; mode off means
// shell setup stays manageable but the display never opens.

import (
	"errors"
	"fmt"
	"log"
	"time"
)

const (
	bgModeResident = "resident"
	bgModeOndemand = "ondemand"
	bgModeOff      = "off"
)

// bgIdleTimeout is how long an ondemand display may sit without a
// background operation before it closes itself. Fixed, and stated in
// the settings card and the docs.
const bgIdleTimeout = 2 * time.Minute

func validBgMode(mode string) bool {
	return mode == bgModeResident || mode == bgModeOndemand || mode == bgModeOff
}

// errBgModeOff is the refusal every background operation gets in off
// mode: it names the mode and where to change it.
var errBgModeOff = errors.New("background display mode is off in DroidPod settings (Background screen card): " +
	"background operations are refused until the mode is changed to on-demand or resident there")

func (b *bgDisplay) now() time.Time {
	if b.nowFn != nil {
		return b.nowFn()
	}
	return time.Now()
}

func (b *bgDisplay) idleTimeoutOrDefault() time.Duration {
	if b.idleTimeout > 0 {
		return b.idleTimeout
	}
	return bgIdleTimeout
}

// modeLocked is the current mode; the zero value is the default.
func (b *bgDisplay) modeLocked() string {
	if validBgMode(b.mode) {
		return b.mode
	}
	return bgModeOndemand
}

// Mode reports the current opening mode for status answers.
func (b *bgDisplay) Mode() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.modeLocked()
}

// touchLocked records a background operation for the idle timer.
func (b *bgDisplay) touchLocked() {
	b.lastUsed = b.now()
}

func (b *bgDisplay) touch() {
	b.mu.Lock()
	b.touchLocked()
	b.mu.Unlock()
}

// setParams remembers the start parameters the app pushes (jar path,
// main display metrics, keep_active, mode) so ensure can open the
// display on its own after any process restart, with no self-check
// tap needed. paramsErr carries an app-side failure (the jar could
// not be extracted) so ensure reports it as-is instead of a generic
// "not set up". It reports whether the caller should try opening the
// display now (resident was just selected, or these are the first
// parameters this process received in resident mode); repeat pushes
// of the same mode never reopen a display the person stopped.
func (b *bgDisplay) setParams(jarPath string, width, height, dpi int, keepActive bool, mode, paramsErr string) (bool, error) {
	if mode == "" {
		mode = bgModeOndemand
	}
	if !validBgMode(mode) {
		return false, fmt.Errorf("unknown background display mode %q (want resident, ondemand or off)", mode)
	}
	b.mu.Lock()
	prevMode := b.modeLocked()
	firstParams := !b.paramsSeen
	b.paramsSeen = true
	b.mode = mode
	if jarPath != "" {
		b.jarPath, b.width, b.height, b.dpi = jarPath, width, height, dpi
		b.keepActive = keepActive
		b.paramsErr = ""
	} else if paramsErr != "" {
		b.paramsErr = paramsErr
	}
	running := b.sess != nil
	startNow := false
	switch {
	case mode == bgModeOff:
		// Closed below, outside the lock.
	case mode == bgModeResident && (prevMode != bgModeResident || firstParams):
		b.want = true
		startNow = !running
	case mode == bgModeOndemand && prevMode != bgModeOndemand && running:
		// A full idle window from the switch, not from whenever the
		// display last happened to be used as resident.
		b.touchLocked()
	}
	b.mu.Unlock()
	if mode == bgModeOff {
		b.stop()
	}
	log.Printf("[BgDisplay] params received: mode=%s jar=%v", mode, jarPath != "")
	return startNow, nil
}

// clearWant drops the desired state without touching a session:
// used when parameters arrive while the master switch is off or
// DroidPod is paused, so status does not claim to be recovering a
// display that must stay closed. Turning the switch/pause back on
// re-arms resident mode via resumeResident.
func (b *bgDisplay) clearWant() {
	b.mu.Lock()
	b.want, b.wantPkg = false, ""
	b.mu.Unlock()
}

// resumeResident re-arms resident mode after the master switch or the
// pause kill switch comes back on: the display is wanted again and
// should open now when shell is ready. Other modes do nothing.
func (b *bgDisplay) resumeResident() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.modeLocked() != bgModeResident {
		return false
	}
	b.want = true
	return b.sess == nil
}

// closeIfIdle closes an ondemand display that has had no background
// operation for the idle timeout. It reports whether it closed; the
// close is counted (idleClosedSeq) so the app's watchdog can turn it
// into a bg_task_status event through the usual event gate.
func (b *bgDisplay) closeIfIdle() bool {
	b.mu.Lock()
	if b.modeLocked() != bgModeOndemand || b.sess == nil {
		b.mu.Unlock()
		return false
	}
	select {
	case <-b.sess.exited:
		b.mu.Unlock()
		return false
	default:
	}
	if b.lastUsed.IsZero() || b.now().Sub(b.lastUsed) < b.idleTimeoutOrDefault() {
		b.mu.Unlock()
		return false
	}
	pkg := b.sess.pkg
	b.idleClosedSeq++
	b.idleClosedPkg = pkg
	b.mu.Unlock()
	b.stop()
	log.Printf("[BgDisplay] closed after %s without background operations (ondemand idle)", b.idleTimeoutOrDefault())
	return true
}

// expireOndemandWant gives up recovering a dropped ondemand session
// once the idle window has passed since the last background
// operation, so a shell that returns late does not reopen a display
// nobody is using just to idle-close it a tick later.
func (b *bgDisplay) expireOndemandWant() {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.modeLocked() != bgModeOndemand || !b.want || b.sess != nil {
		return
	}
	if b.lastUsed.IsZero() || b.now().Sub(b.lastUsed) < b.idleTimeoutOrDefault() {
		return
	}
	b.want, b.wantPkg = false, ""
}
