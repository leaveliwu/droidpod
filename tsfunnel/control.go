package main

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/http"
	"sort"
	"strings"
	"time"
)

// The control API is how the Android app manages this process: it lists the
// connected clients, revokes them, pauses the server and hands over webhook
// deliveries. It listens on loopback only and accepts nothing but requests
// sealed with the per-launch LOCAL_SECRET (see locallink.go), so nothing
// reachable through the Funnel or the tailnet can call it, and neither can
// another app on the phone.

const defaultControlAddr = "127.0.0.1:18788"

const (
	pausedMessage     = "DroidPod is paused on the device."
	pausedPageMessage = "DroidPod is currently paused on the phone. Open the DroidPod app and tap Resume to allow connections again."
)

type controlClient struct {
	ClientID   string `json:"client_id"`
	ClientName string `json:"client_name"`
	CreatedAt  int64  `json:"created_at"`
}

type controlStatus struct {
	// ClientCount counts the clients that hold a token. Registering is open to
	// anyone who can reach the Funnel, so a registration alone is not access.
	ClientCount     int             `json:"client_count"`
	TokenCount      int             `json:"token_count"`
	RegisteredCount int             `json:"registered_count"`
	Clients         []controlClient `json:"clients"`
	Paused          bool            `json:"paused"`
	// Webhook is the outcome of recent webhook deliveries, for the app's
	// status line. It holds no URL, secret or notification content.
	Webhook webhookStatus `json:"webhook"`
	// Pairing is the state of the wrong-code limiter. The limit is global, so
	// anyone who can reach the consent page can keep it locked; the app shows
	// the lock and lets the owner lift it.
	Pairing controlPairing `json:"pairing"`
	// Tailscale is the live node health (online state, key expiry, runtime
	// auth URL) once tsnet.Up has finished.
	Tailscale *tailscaleHealth `json:"tailscale,omitempty"`
}

type controlPairing struct {
	// Failures is the number of wrong codes counted at the moment.
	Failures int `json:"failures"`
	// LockedForMS is how much longer pairing stays locked; 0 when it is open.
	LockedForMS int64 `json:"locked_for_ms"`
}

func (a *App) isPaused() bool { return a.paused.Load() }

func (a *App) setPaused(paused bool) {
	if a.paused.Swap(paused) != paused {
		log.Printf("[Control] paused=%v", paused)
	}
}

// connectedLocked returns the ids of the clients that hold at least one
// token. The caller holds a.mu.
func (a *App) connectedLocked() map[string]bool {
	ids := make(map[string]bool)
	for _, t := range a.state.Tokens {
		ids[t.ClientID] = true
	}
	return ids
}

func (a *App) controlStatus() controlStatus {
	a.mu.Lock()
	defer a.mu.Unlock()
	st := controlStatus{
		TokenCount:      len(a.state.Tokens),
		RegisteredCount: len(a.state.Clients),
		Clients:         []controlClient{},
		Paused:          a.isPaused(),
		Webhook:         a.webhooks.snapshot(),
	}
	if wd := a.watchdog.Load(); wd != nil {
		st.Tailscale = wd.snapshot()
	}
	st.Pairing = a.pairingStatusLocked()
	for id := range a.connectedLocked() {
		c := controlClient{ClientID: id, ClientName: id}
		if rec, ok := a.state.Clients[id]; ok {
			c.CreatedAt = rec.CreatedAt
			if rec.ClientName != "" {
				c.ClientName = rec.ClientName
			}
		}
		st.Clients = append(st.Clients, c)
	}
	sort.Slice(st.Clients, func(i, j int) bool {
		if st.Clients[i].CreatedAt != st.Clients[j].CreatedAt {
			return st.Clients[i].CreatedAt < st.Clients[j].CreatedAt
		}
		return st.Clients[i].ClientID < st.Clients[j].ClientID
	})
	st.ClientCount = len(st.Clients)
	return st
}

// revokeAll drops every client registration, access and refresh token and
// pending authorization code in one step, so nothing issued before the call
// works after it. It reports how many connected clients and tokens were cut
// off; err is set when the empty state could not be written to disk (the
// in-memory state is cleared either way).
func (a *App) revokeAll() (clients, tokens int, err error) {
	a.mu.Lock()
	clients = len(a.connectedLocked())
	tokens = len(a.state.Tokens)
	a.state.Clients = make(map[string]OAuthClient)
	a.state.Tokens = make(map[string]TokenRecord)
	clear(a.devices)
	a.authCodes = make(map[string]AuthCodeRecord)
	err = a.saveStateLocked()
	a.mu.Unlock()
	if a.lease != nil {
		a.lease.clear()
	}
	return clients, tokens, err
}

// revokeClient drops one client's registration, access/refresh tokens, pending
// authorization codes, and active screen lease without disturbing other clients.
func (a *App) revokeClient(clientID string) (found bool, tokens int, err error) {
	a.mu.Lock()
	_, hadClient := a.state.Clients[clientID]
	delete(a.state.Clients, clientID)
	for tok, rec := range a.state.Tokens {
		if rec.ClientID == clientID {
			delete(a.state.Tokens, tok)
			tokens++
		}
	}
	hadCode := false
	for key, g := range a.devices {
		if g.clientID == clientID {
			delete(a.devices, key)
		}
	}
	for code, rec := range a.authCodes {
		if rec.ClientID == clientID {
			delete(a.authCodes, code)
			hadCode = true
		}
	}
	found = hadClient || tokens > 0 || hadCode
	if found {
		err = a.saveStateLocked()
	}
	a.mu.Unlock()
	if a.lease != nil {
		a.lease.clearOwner(clientID)
	}
	return found, tokens, err
}

func writeControlJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (a *App) controlHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/control/status", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		writeControlJSON(w, http.StatusOK, a.controlStatus())
	})
	mux.HandleFunc("/control/revoke", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		var body struct {
			ClientID string `json:"client_id"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 65536)).Decode(&body); err != nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "client_id is required"})
			return
		}
		clientID := strings.TrimSpace(body.ClientID)
		if clientID == "" {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "client_id is required"})
			return
		}
		found, tokens, err := a.revokeClient(clientID)
		if !found {
			writeControlJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "client_not_found"})
			return
		}
		log.Printf("[Control] revoke: client=%s tokens=%d", clientID, tokens)
		if err != nil {
			log.Printf("[Control] revoke could not persist state: %v", err)
			writeControlJSON(w, http.StatusInternalServerError, map[string]any{
				"ok": false, "error": "persist_failed", "client_id": clientID, "revoked_tokens": tokens,
			})
			return
		}
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "client_id": clientID, "revoked_tokens": tokens})
	})
	mux.HandleFunc("/control/revoke_all", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		clients, tokens, err := a.revokeAll()
		// Revoke All cuts every remote access path, the shell included:
		// turn wadb off and drop its connection. The pairing key stays,
		// so turning it back on needs no new pairing code.
		a.bg.stop()
		if a.wadb != nil {
			_ = a.wadb.SetOn(false)
			a.wadb.Close()
		}
		// Revoke All cuts every shell path: destroy the Shizuku
		// UserService too, not just the wireless-debugging connection.
		a.stopShizukuService(r.Context())
		log.Printf("[Control] revoke_all: %d clients, %d tokens", clients, tokens)
		if err != nil {
			log.Printf("[Control] revoke_all could not persist state: %v", err)
			writeControlJSON(w, http.StatusInternalServerError, map[string]any{
				"ok": false, "error": "persist_failed", "revoked_clients": clients, "revoked_tokens": tokens,
			})
			return
		}
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "revoked_clients": clients, "revoked_tokens": tokens})
	})
	mux.HandleFunc("/control/pause", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		var body struct {
			Paused *bool `json:"paused"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&body); err != nil || body.Paused == nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "paused (boolean) is required"})
			return
		}
		a.setPaused(*body.Paused)
		if *body.Paused {
			// Pause is a full stop in every mode, display included.
			a.bg.stop()
		} else if a.bg.resumeResident() {
			a.startResidentBg()
		}
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "paused": a.isPaused()})
	})
	mux.HandleFunc("/control/pairing_unlock", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		failures := a.unlockPairing()
		log.Printf("[Control] pairing unlocked (wrong codes cleared: %d)", failures)
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "cleared_failures": failures})
	})
	mux.HandleFunc("/control/wadb", a.handleControlWadb)
	mux.HandleFunc("/control/webhook", a.handleControlWebhook)
	mux.HandleFunc("/control/network", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		var body struct {
			Ifaces       string `json:"ifaces"`
			DefaultIface string `json:"default_iface"`
			Online       *bool  `json:"online"`
			Reason       string `json:"reason"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&body); err != nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid_json"})
			return
		}
		online := true
		if body.Online != nil {
			online = *body.Online
		}
		rctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
		rebound, err := a.net.applyUpdate(rctx, body.Ifaces, body.DefaultIface, online, strings.TrimSpace(body.Reason))
		cancel()
		if rebound {
			if wd := a.watchdog.Load(); wd != nil {
				wd.recheckSoon()
			}
		}
		resp := map[string]any{
			"ok":      err == nil,
			"online":  online,
			"rebound": rebound,
		}
		if err != nil {
			resp["error"] = err.Error()
			writeControlJSON(w, http.StatusBadGateway, resp)
			return
		}
		writeControlJSON(w, http.StatusOK, resp)
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		writeControlJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "not_found"})
	})

	// Fail closed: only a request sealed with the link secret reaches the mux,
	// and without a configured secret nothing does.
	return a.link.handler(mux)
}

// handleControlWadb drives the connection to this phone's own adbd over
// Wireless debugging (the wadb package). The Android app finds the ports
// with network service discovery and hands them over here; the pairing
// code passes through this one request and is never stored or logged.
// Operational failures (off, unpaired, a wrong code) come back as
// ok:false with the state, so the app can show what to do next.
func (a *App) handleControlWadb(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	if a.wadb == nil {
		writeControlJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "wadb_unavailable"})
		return
	}
	var body struct {
		Op         string `json:"op"`
		Port       int    `json:"port"`
		Code       string `json:"code"`
		JarPath    string `json:"jar_path"`
		Width      int    `json:"width"`
		Height     int    `json:"height"`
		DPI        int    `json:"dpi"`
		Package    string `json:"package"`
		KeepActive *bool  `json:"keep_active"`
		// bg_params: opening mode and an app-side parameter failure.
		Mode        string `json:"mode"`
		ParamsError string `json:"params_error"`
		// bg_paste_text: text for the focused editor on the bg display.
		Text   string `json:"text"`
		Append bool   `json:"append"`
		Submit bool   `json:"submit"`
		// Floating preview (stage 5).
		SinceSeq int64 `json:"since_seq"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 65536)).Decode(&body); err != nil {
		writeControlJSON(w, http.StatusBadRequest, a.wadbResponse(r.Context(), errors.New("invalid_json"), nil, false))
		return
	}
	var err error
	var shellID *string
	var video map[string]any
	var clients []mcpClient
	switch body.Op {
	case "status":
	case "on":
		err = a.wadb.SetOn(true)
		if err == nil && a.bg.resumeResident() {
			a.startResidentBg()
		}
	case "off":
		a.bg.stop()
		err = a.wadb.SetOn(false)
		a.stopShizukuService(r.Context())
	case "port":
		err = a.wadb.SetPort(body.Port)
	case "pair":
		if body.Port == 0 || strings.TrimSpace(body.Code) == "" {
			err = errors.New("port and code are required")
			break
		}
		ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
		err = a.wadb.Pair(ctx, body.Port, body.Code)
		cancel()
	case "forget":
		a.bg.stop()
		err = a.wadb.Forget()
		a.stopShizukuService(r.Context())
	case "bg_params":
		// The app pushes jar path, metrics, keep_active and mode on
		// every start and change, so ensure never depends on the
		// settings self-check having run since the last restart.
		keepActive := body.KeepActive == nil || *body.KeepActive
		var startNow bool
		startNow, err = a.bg.setParams(body.JarPath, body.Width, body.Height, body.DPI,
			keepActive, body.Mode, body.ParamsError)
		if err == nil && (!a.wadb.On() || a.isPaused()) {
			a.bg.clearWant()
			startNow = false
		}
		if err == nil && startNow {
			a.startResidentBg()
		}
	case "bg_start":
		ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
		keepActive := body.KeepActive == nil || *body.KeepActive
		if body.Mode != "" {
			// Keep the stored mode in step even if an earlier
			// bg_params push was missed; off refuses below.
			if _, err = a.bg.setParams(body.JarPath, body.Width, body.Height, body.DPI,
				keepActive, body.Mode, ""); err != nil {
				cancel()
				break
			}
		}
		// Shizuku when ready, else wireless debugging.
		_, err = a.bg.start(ctx, a.selectShellBackend(ctx), body.JarPath, body.Width, body.Height, body.DPI, body.Package, keepActive)
		cancel()
	case "bg_stop":
		a.bg.stop()
	case "bg_status":
	case "grant_secure_settings", "revoke_secure_settings":
		// Mika's approach (stage 4): after pairing, shell grants the app
		// WRITE_SECURE_SETTINGS so it can re-enable wireless debugging
		// itself when the system turns it off. The settings card shows
		// this authorization and offers revoke; revoking goes through
		// shell too, so it needs the connection up.
		ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
		err = a.setSecureSettingsGrant(ctx, body.Op == "grant_secure_settings")
		cancel()
	case "bg_video":
		seq, w, h, pkts, running := a.bg.videoSince(body.SinceSeq)
		video = map[string]any{"seq": seq, "width": w, "height": h,
			"running": running, "packets": pkts}
	case "clients":
		clients = a.clients.list()
	case "bg_paste_text":
		// Clipboard-paste text input for editors with no accessibility
		// node (WeChat). Text itself is never logged.
		if body.Text == "" && !body.Submit {
			err = errors.New("text is required")
			break
		}
		err = a.bg.pasteText(body.Text, !body.Append, body.Submit)
	case "bg_reset_video":
		err = a.bg.resetVideo()
	case "shell_id":
		ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
		var out string
		if backend := a.selectShellBackend(ctx); backend != nil {
			out, err = backend.Shell(ctx, "id")
		} else {
			err = errors.New("background screen is off")
		}
		cancel()
		if err == nil {
			out = strings.TrimRight(out, "\r\n")
			shellID = &out
		}
	default:
		writeControlJSON(w, http.StatusBadRequest, a.wadbResponse(r.Context(), errors.New("unknown_op"), nil, false))
		return
	}
	st := a.wadb.State()
	// The op and the resulting state only: never the pairing code, never
	// shell output.
	if body.Op != "bg_video" {
		log.Printf("[Control] wadb op=%s ok=%v status=%s", body.Op, err == nil, st.Status)
	}
	resp := a.wadbResponse(r.Context(), err, shellID, body.Op != "bg_video")
	if video != nil {
		resp["video"] = video
	}
	if clients != nil {
		resp["clients"] = clients
	}
	writeControlJSON(w, http.StatusOK, resp)
}

// wadbResponse is the /control/wadb answer: the state after the op, plus
// the error when the op failed and the shell output for shell_id. It
// also carries the shell backend selection (Shizuku preferred, wireless
// debugging fallback) and the Shizuku setup state for the settings
// card. refreshShizuku re-queries the app (briefly cached); the video
// poll passes false so preview frames never wait on it.
func (a *App) wadbResponse(ctx context.Context, err error, shellID *string, refreshShizuku bool) map[string]any {
	st := a.wadb.State()
	if refreshShizuku {
		_, _ = a.queryShizuku(ctx)
	}
	resp := map[string]any{
		"ok":            err == nil,
		"on":            st.On,
		"paired":        st.Paired,
		"port":          st.Port,
		"status":        string(st.Status),
		"shell_backend": a.shellBackendName(),
		"shizuku":       a.cachedShizuku(),
	}
	if err != nil {
		resp["error"] = err.Error()
	} else if st.Error != "" {
		resp["error"] = st.Error
	}
	if shellID != nil {
		resp["shell_id"] = *shellID
	}
	resp["bg"] = a.bg.status()
	return resp
}

// loopbackAddr rejects a control address that would be reachable from
// anywhere but this device.
func loopbackAddr(addr string) error {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return err
	}
	if ip := net.ParseIP(host); ip == nil || !ip.IsLoopback() {
		return errors.New("LOCAL_CONTROL_ADDR must be a loopback IP address, got " + host)
	}
	return nil
}

// serveControl keeps the control API up for the life of the process. The
// port can still be held for a moment by the instance this one replaces, so
// a failed bind is retried instead of being fatal.
func (a *App) serveControl(addr string) {
	if err := loopbackAddr(addr); err != nil {
		log.Printf("[Control] disabled: %v", err)
		return
	}
	srv := &http.Server{Handler: a.controlHandler(), ReadHeaderTimeout: 5 * time.Second}
	lastErr := ""
	for {
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			if msg := err.Error(); msg != lastErr {
				lastErr = msg
				log.Printf("[Control] listen %s failed, retrying: %v", addr, err)
			}
			time.Sleep(2 * time.Second)
			continue
		}
		emit("CONTROL_LISTENING=%s", addr)
		err = srv.Serve(ln)
		log.Printf("[Control] stopped: %v", err)
		lastErr = ""
		time.Sleep(time.Second)
	}
}

// secureSettingsPermission is what lets the app write adb_wifi_enabled
// back to 1 after the system turns wireless debugging off.
const secureSettingsPermission = "android.permission.WRITE_SECURE_SETTINGS"
const appPackage = "me.hyunseob.droidpod"

// setSecureSettingsGrant grants or revokes WRITE_SECURE_SETTINGS for
// this app through the selected shell backend (Shizuku when ready, else
// wireless debugging), then verifies the result from dumpsys instead
// of trusting pm's silence.
func (a *App) setSecureSettingsGrant(ctx context.Context, grant bool) error {
	verb := "revoke"
	if grant {
		verb = "grant"
	}
	backend := a.selectShellBackend(ctx)
	if backend == nil {
		return errors.New("background screen is off")
	}
	out, err := backend.Shell(ctx, "pm "+verb+" "+appPackage+" "+secureSettingsPermission)
	if err != nil {
		return err
	}
	if strings.Contains(out, "Exception") || strings.Contains(out, "Error") {
		return errors.New("pm " + verb + " failed: " + strings.TrimSpace(out))
	}
	dump, err := backend.Shell(ctx, "dumpsys package "+appPackage+" | grep -i WRITE_SECURE_SETTINGS")
	if err != nil {
		return err
	}
	granted := strings.Contains(dump, "granted=true")
	if granted != grant {
		return errors.New("pm " + verb + " did not take effect (dumpsys: " +
			strings.TrimSpace(dump) + ")")
	}
	log.Printf("[Control] WRITE_SECURE_SETTINGS grant=%v verified", grant)
	return nil
}
