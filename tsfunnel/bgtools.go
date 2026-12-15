package main

// Stage 3 of the Pinky port (see PINKY-PLAN.md): the MCP tools' display
// argument. "main" (or absent) is the existing behaviour; "background"
// targets the scrcpy background display, opening it first from the
// parameters the app pushes on every start (bgmode.go for the opening
// modes). The resolved display id travels
// to the Android app as _display_id; the client-facing display argument
// never reaches the phone RPC.

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"time"
)

// displayTools are the tools that accept the display argument.
var displayTools = map[string]bool{
	"phone_get_tree":   true,
	"phone_screenshot": true,
	"phone_click":      true,
	"phone_type":       true,
	"phone_scroll":     true,
	"phone_wait":       true,
	"phone_open_app":   true,
}

var displayProp = map[string]any{
	"type":        "string",
	"enum":        []string{"main", "background"},
"description": "Which display to act on. Prefer \"background\" for agent work: the hidden virtual display (Background screen in DroidPod settings), where the app runs while the main screen stays the user's and is not disturbed. Do not open or close it yourself; just use it. Its opening mode (phone_status.background_display.bg_mode) decides the lifecycle: \"ondemand\" (default) opens on the first background operation and closes by itself after 2 minutes without one, reopening on the next; \"resident\" stays open and reopens itself after a drop; \"off\" refuses background operations until the user changes the mode in settings. If it cannot be opened the call fails with background_display_unavailable (ask the user to check those settings rather than silently switching to main). Default \"main\" is the phone's own screen; use it only when the task must happen there. If the user is actively using the same app on the main screen, background operations in it are refused with app_in_use_on_main (single-task apps have one task that moves between displays): wait or switch tasks, never fight the user for the app. node_ids and screenshot coordinates belong to the display they came from and do not transfer between displays. Only phone_get_tree, phone_screenshot, phone_click, phone_type, phone_scroll, phone_wait and phone_open_app accept \"background\"; other tools return unsupported_display_action.",
}

// prepareDisplay validates and strips the display argument. It reports
// whether the call targets the background display. A numeric display id
// is also accepted and must name the running background display.
func (a *App) prepareDisplay(name string, args map[string]any) (bool, *phoneError) {
	raw, present := args["display"]
	delete(args, "display")
	delete(args, "_display_id")
	delete(args, "_launch_grace")
	if !present || raw == nil {
		return false, nil
	}
	bg := false
	switch v := raw.(type) {
	case string:
		switch v {
		case "", "main":
		case "background":
			bg = true
		default:
			return false, &phoneError{outcomeNotSent, "invalid_args",
				fmt.Sprintf("display must be \"main\" or \"background\", not %q", v)}
		}
	case float64:
		if v == 0 {
			return false, nil
		}
		st := a.bg.status()
		if !st.Running || int(v) != st.DisplayID {
			return false, &phoneError{outcomeNotSent, "background_display_unavailable",
				fmt.Sprintf("display %d is not the running background display; use display:\"background\"", int(v))}
		}
		bg = true
	default:
		return false, &phoneError{outcomeNotSent, "invalid_args",
			"display must be \"main\" or \"background\""}
	}
	if bg && !displayTools[name] {
		return false, &phoneError{outcomeNotSent, "unsupported_display_action",
			name + " does not support the background display"}
	}
	return bg, nil
}

// ensureBackground opens the background display when needed and stamps
// the resolved display id (and launch grace) into args for the phone RPC.
func (a *App) ensureBackground(ctx context.Context, args map[string]any, pkg string) (bgStatus, *phoneError) {
	ctx, cancel := context.WithTimeout(ctx, 60*time.Second)
	defer cancel()
	// Fresh selection per operation: Shizuku when ready, else wireless
	// debugging (shellbackend.go).
	st, err := a.bg.ensure(ctx, a.selectShellBackend(ctx), pkg)
	if err != nil {
		return st, &phoneError{outcomeNotSent, "background_display_unavailable", err.Error()}
	}
	args["_display_id"] = st.DisplayID
	if a.bg.inLaunchGrace() {
		args["_launch_grace"] = true
	}
	return st, nil
}

// openAppBackground implements phone_open_app with display:"background":
// resolve the package on the phone (guard checks included), start it on
// the background display through scrcpy, then report the settled tree.
func (a *App) openAppBackground(ctx context.Context, args map[string]any, caller rpcCaller, leaseTTLMs int64) (json.RawMessage, error) {
	res, err := a.callPhoneRPCWithMeta(ctx, "resolve_app", map[string]any{"app": args["app"]}, caller, 0)
	if err != nil {
		return nil, err
	}
	var resolved struct {
		Package string `json:"package"`
	}
	if err := json.Unmarshal(res, &resolved); err != nil || resolved.Package == "" {
		return nil, &phoneError{outcomeNotSent, "app_not_found", "could not resolve the app"}
	}
	// Main-screen interference guard (fork.10): starting a single-task
	// app on the background display pulls its task out of the user's
	// hands when they are using it on the main screen. Refuse before
	// launching; the phone-side guard covers every later action.
	if stRes, serr := a.callPhoneRPCWithMeta(ctx, "status", map[string]any{}, caller, 0); serr == nil {
		var stt struct {
			Foreground string `json:"foreground_package"`
			ScreenOn   bool   `json:"screen_on"`
			Locked     bool   `json:"is_locked"`
		}
		if json.Unmarshal(stRes, &stt) == nil && stt.ScreenOn && !stt.Locked &&
			stt.Foreground == resolved.Package {
			return nil, &phoneError{outcomeNotSent, "app_in_use_on_main",
				resolved.Package + " is open on the main screen and the user is using it there; " +
					"starting it on the background display would pull it away from them. " +
					"Wait until the user leaves the app, or work on something else."}
		}
	}
	st, perr := a.ensureBackground(ctx, args, resolved.Package)
	if perr != nil {
		return nil, perr
	}
	out := map[string]any{
		"outcome":    outcomeSent,
		"package":    resolved.Package,
		"display":    "background",
		"display_id": st.DisplayID,
		"launched":   true,
	}
	if rt, ok := args["return_tree"].(bool); !ok || rt {
		treeArgs := map[string]any{"_display_id": st.DisplayID, "_launch_grace": true}
		if f, ok := args["format"]; ok {
			treeArgs["format"] = f
		}
		// Wait for the app to be the background display's foreground app,
		// then take the tree; wait also carries the launch grace.
		waitRes, werr := a.callPhoneRPCWithMeta(ctx, "wait", map[string]any{
			"package": resolved.Package, "timeout_ms": 10000,
			"_display_id": st.DisplayID, "_launch_grace": true,
		}, caller, leaseTTLMs)
		if werr == nil {
			var w struct {
				Matched bool            `json:"matched"`
				Screen  json.RawMessage `json:"screen"`
			}
			if json.Unmarshal(waitRes, &w) == nil {
				out["launched"] = w.Matched
				if len(w.Screen) > 0 {
					out["screen"] = w.Screen
					// MIUI permission prompts land in Security Center
					// instead of the target app (Gallery, 2026-12-14):
					// say so plainly instead of a bare launched=false.
					var scr struct {
						Package string `json:"package"`
					}
					if !w.Matched && json.Unmarshal(w.Screen, &scr) == nil &&
						(scr.Package == "com.miui.securitycenter" ||
							scr.Package == "com.lbe.security.miui") {
						out["error_code"] = "permission_intercepted"
						out["error"] = "MIUI Security Center intercepted the launch of " +
							resolved.Package + " (permission prompt on the background display). " +
							"Open it once on the main screen and grant the permission, then retry."
					}
				}
			}
		}
		if _, has := out["screen"]; !has {
			if treeRes, terr := a.callPhoneRPCWithMeta(ctx, "get_tree", treeArgs, caller, leaseTTLMs); terr == nil {
				var t struct {
					Screen json.RawMessage `json:"screen"`
				}
				if json.Unmarshal(treeRes, &t) == nil && len(t.Screen) > 0 {
					out["screen"] = t.Screen
				}
			}
		}
	}
	return json.Marshal(out)
}

// injectBackgroundDisplay adds background_display to a phone_status
// result: running, display_id and the app last started there.
func (a *App) injectBackgroundDisplay(raw json.RawMessage) json.RawMessage {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		return raw
	}
	st := a.bg.status()
	bg := map[string]any{"running": st.Running, "bg_mode": st.BgMode}
	if st.Recovering {
		bg["recovering"] = true
	}
	if st.DisplayID != 0 {
		bg["display_id"] = st.DisplayID
	}
	if st.Package != "" {
		bg["package"] = st.Package
	}
	if st.Error != "" {
		bg["error"] = st.Error
	}
	if a.wadb != nil {
		ws := a.wadb.State()
		bg["enabled"] = ws.On
		bg["paired"] = ws.Paired
		bg["shell_status"] = string(ws.Status)
	}
	// Which shell backend serves (or would serve) the display, and the
	// Shizuku setup state behind it. From the cached query the watchdog
	// poll keeps fresh; "unknown" until the first poll.
	bg["shell_backend"] = a.shellBackendName()
	bg["shizuku_state"] = a.cachedShizuku().State
	m["background_display"] = bg
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}
