package main

// Stage 2 of the Pinky port (see PINKY-PLAN.md): the scrcpy background
// display lifecycle, minimal end to end. The scrcpy server jar ships in
// the APK assets (v5.0.1, the version Pinky bundles; Apache-2.0, its
// LICENSE is in assets next to it); the app extracts it and hands the
// path over the sealed control link. Here it is pushed to
// /data/local/tmp through the selected shell backend (Shizuku when
// ready, else the wadb connection; see shellbackend.go) and run as the
// shell user
// with new_display, which creates a trusted virtual display an ordinary
// app cannot. The video stream is read and discarded (counted) so the
// server never blocks on an unread socket; showing it is stage 5.
// Protocol details (server arguments, socket order, dummy byte, device
// name header, start-app control message, log lines) follow Pinky's
// internal/driver/android/scrcpy at commit 0782f49 and
// internal/driver/android/local/background.go.

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
)

const scrcpyVersion = "5.0.1"
const bgJarDir = "/data/local/tmp"

// bgDisplay is the one background display session, if any.
type bgDisplay struct {
	mu      sync.Mutex
	sess    *bgSession
	lastErr string
	// The start parameters the app pushes on every start and change
	// (op bg_params: jar path, main display metrics, keep_active,
	// mode), so an MCP tool can open the display on its own after any
	// process restart. paramsErr is an app-side failure to produce
	// them (jar extraction), reported as-is by ensure.
	jarPath    string
	keepActive bool
	width      int
	height     int
	dpi        int
	paramsSeen bool
	paramsErr  string
	// mode is the opening mode (bgmode.go); "" means the ondemand
	// default. lastUsed is the last background operation, for the
	// ondemand idle close; idleClosedSeq counts idle closes so the
	// app can report each one as an agent event.
	mode          string
	lastUsed      time.Time
	idleClosedSeq int64
	idleClosedPkg string
	// Injectable for tests; zero values mean the real clock and
	// bgIdleTimeout.
	nowFn       func() time.Time
	idleTimeout time.Duration
	// launchedAt is when an app last landed on the display; reads within
	// the launch grace window carry _launch_grace to the app.
	launchedAt time.Time
	// want/wantPkg are the desired state (stage 4): a session that dies
	// on its own (wireless debugging dropped) is reopened with wantPkg
	// once shell is back; an explicit stop clears want.
	want    bool
	wantPkg string
	// backendName is the shell backend that opened the current (or
	// last) session: "shizuku" or "wadb", for status reporting.
	backendName string
}

type bgSession struct {
	scid      uint32
	displayID int
	pkg       string
	startedAt time.Time

	shell   net.Conn
	video   net.Conn
	control net.Conn

	mu         sync.Mutex
	logs       []string
	videoBytes int64
	packets    int64
	exited     chan struct{}
	closeOnce  sync.Once

	// Video ring for the floating preview (stage 5): recent packets
	// with sequence numbers, polled by the app over the sealed control
	// link. lastConfig/lastKey let a late subscriber start decoding.
	videoW, videoH int
	ring           []bgVideoPacket
	ringBytes      int
	seq            int64
	lastConfig     *bgVideoPacket
}

// bgVideoPacket is one scrcpy video packet (or a session marker).
type bgVideoPacket struct {
	Seq     int64  `json:"seq"`
	PTSUs   int64  `json:"pts_us,omitempty"`
	Config  bool   `json:"config,omitempty"`
	Key     bool   `json:"key,omitempty"`
	Session bool   `json:"session,omitempty"`
	Width   int    `json:"width,omitempty"`
	Height  int    `json:"height,omitempty"`
	DataB64 string `json:"data_b64,omitempty"`
	data    []byte
}

type bgStatus struct {
	Running bool `json:"running"`
	// BgMode is the opening mode: resident, ondemand or off.
	BgMode string `json:"bg_mode"`
	// ParamsReady: the app has pushed start parameters (jar path and
	// metrics), so the display can open without a settings self-check.
	ParamsReady bool `json:"params_ready"`
	// IdleClosedSeq counts ondemand idle closes; the app watchdog
	// watches it to emit one bg_task_status event per close.
	IdleClosedSeq     int64  `json:"idle_closed_seq,omitempty"`
	IdleClosedPackage string `json:"idle_closed_package,omitempty"`
	// ShellBackend is "shizuku" or "wadb": which backend opened (or
	// would reopen) the display.
	ShellBackend string `json:"shell_backend,omitempty"`
	// Recovering: the session died but is wanted; it reopens by itself
	// once wireless debugging / shell returns.
	Recovering bool   `json:"recovering,omitempty"`
	DisplayID  int    `json:"display_id,omitempty"`
	Package    string `json:"package,omitempty"`
	VideoKB    int64  `json:"video_kb,omitempty"`
	Packets    int64  `json:"packets,omitempty"`
	StartedAt  string `json:"started_at,omitempty"`
	LastLog    string `json:"last_log,omitempty"`
	Error      string `json:"error,omitempty"`
}

// keepActiveOrDefault: true until the settings card says otherwise.
func (b *bgDisplay) keepActiveOrDefault() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.jarPath == "" {
		return true
	}
	return b.keepActive
}

func (b *bgDisplay) status() bgStatus {
	b.mu.Lock()
	s := b.sess
	lastErr := b.lastErr
	want, wantPkg := b.want, b.wantPkg
	backendName := b.backendName
	mode, paramsReady := b.modeLocked(), b.jarPath != ""
	idleSeq, idlePkg := b.idleClosedSeq, b.idleClosedPkg
	b.mu.Unlock()
	base := bgStatus{BgMode: mode, ParamsReady: paramsReady,
		IdleClosedSeq: idleSeq, IdleClosedPackage: idlePkg}
	if s == nil {
		st := base
		st.ShellBackend, st.Error = backendName, lastErr
		if want {
			st.Recovering = true
			st.Package = wantPkg
			if st.Error == "" {
				st.Error = "background display interrupted; reopening when shell (Shizuku or wireless debugging) returns"
			}
		}
		return st
	}
	select {
	case <-s.exited:
		st := base
		st.ShellBackend, st.DisplayID, st.Package = backendName, s.displayID, s.pkg
		st.LastLog, st.Error = s.lastLog(), "scrcpy server exited"
		if want {
			st.Recovering = true
			if wantPkg != "" {
				st.Package = wantPkg
			}
			st.Error = "background display interrupted (shell dropped?); reopening automatically when it returns"
		}
		return st
	default:
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st := base
	st.Running = true
	st.ShellBackend = backendName
	st.DisplayID, st.Package = s.displayID, s.pkg
	st.VideoKB, st.Packets = s.videoBytes/1024, s.packets
	st.StartedAt = s.startedAt.Format(time.RFC3339)
	st.LastLog = s.lastLogLocked()
	return st
}

func (s *bgSession) lastLog() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.lastLogLocked()
}

func (s *bgSession) lastLogLocked() string {
	if len(s.logs) == 0 {
		return ""
	}
	return s.logs[len(s.logs)-1]
}

// start opens the background display and launches pkg on it. Starting
// while one is already running returns the running session instead of
// stacking a second server.
func (b *bgDisplay) start(ctx context.Context, m shellBackend, jarPath string, width, height, dpi int, pkg string, keepActive bool) (bgStatus, error) {
	b.mu.Lock()
	if b.modeLocked() == bgModeOff {
		b.mu.Unlock()
		return b.fail(errBgModeOff)
	}
	if jarPath != "" {
		b.jarPath, b.width, b.height, b.dpi = jarPath, width, height, dpi
		b.keepActive = keepActive
		b.paramsErr = ""
	} else {
		// Reopen from the remembered parameters (bg_params).
		jarPath, width, height, dpi = b.jarPath, b.width, b.height, b.dpi
	}
	if b.sess != nil {
		select {
		case <-b.sess.exited:
			b.sess = nil
		default:
			sess := b.sess
			b.mu.Unlock()
			if pkg != "" && pkg != sess.pkg {
				if err := sess.startApp(ctx, pkg); err != nil {
					return b.fail(err)
				}
				b.mu.Lock()
				sess.pkg = pkg
				b.want, b.wantPkg = true, pkg
				b.launchedAt = time.Now()
				b.mu.Unlock()
			}
			b.touch()
			return b.status(), nil
		}
	}
	b.mu.Unlock()

	if m == nil {
		return b.fail(errors.New("background display unavailable: turn on Background screen in DroidPod settings first (Shizuku or wireless debugging provides the shell)"))
	}
	if width <= 0 || height <= 0 {
		width, height = 1080, 2340
	}
	if dpi <= 0 {
		dpi = 440
	}
	jar, err := os.ReadFile(jarPath)
	if err != nil {
		return b.fail(fmt.Errorf("read scrcpy jar: %w", err))
	}
	sum := sha256.Sum256(jar)
	tag := scrcpyVersion + "-" + hex.EncodeToString(sum[:6])
	shared := bgJarDir + "/droidpod-scrcpy-" + tag + ".jar"

	// Push the shared jar once; each run hard-links its own name because
	// the server deletes the jar it runs from.
	if size, err := m.StatSize(ctx, shared); err != nil || size != int64(len(jar)) {
		tmp := shared + ".tmp"
		if err := m.PushFile(ctx, jarPath, tmp, jar); err != nil {
			return b.fail(fmt.Errorf("push scrcpy jar: %w", err))
		}
		out, err := m.Shell(ctx, "mv "+tmp+" "+shared+" && echo ok")
		if err != nil || strings.TrimSpace(out) != "ok" {
			return b.fail(fmt.Errorf("install scrcpy jar: %v %s", err, strings.TrimSpace(out)))
		}
	}
	var scidBytes [4]byte
	if _, err := rand.Read(scidBytes[:]); err != nil {
		return b.fail(err)
	}
	scid := binary.BigEndian.Uint32(scidBytes[:]) & 0x7fffffff
	runJar := fmt.Sprintf("%s/droidpod-scrcpy-%s-%08x.jar", bgJarDir, tag, scid)
	out, err := m.Shell(ctx, "ln -f "+shared+" "+runJar+" 2>/dev/null || cp "+shared+" "+runJar+" && echo ok")
	if err != nil || strings.TrimSpace(out) != "ok" {
		return b.fail(fmt.Errorf("link scrcpy jar: %v %s", err, strings.TrimSpace(out)))
	}

	args := []string{
		scrcpyVersion,
		fmt.Sprintf("scid=%08x", scid),
		"log_level=info",
		"audio=false",
		"tunnel_forward=true",
		"clipboard_autosync=false",
		"power_on=false",
		"max_size=1280",
		"max_fps=30",
		"video_bit_rate=4000000",
		fmt.Sprintf("new_display=%dx%d/%d", width, height, dpi),
		"vd_system_decorations=false",
		"display_ime_policy=local",
		fmt.Sprintf("keep_active=%t", keepActive),
	}
	s := &bgSession{scid: scid, pkg: pkg, startedAt: time.Now(), exited: make(chan struct{})}
	cmd := "CLASSPATH=" + runJar + " app_process / com.genymobile.scrcpy.Server " + strings.Join(args, " ")
	s.shell, err = m.Open(ctx, "shell:"+cmd)
	if err != nil {
		_, _ = m.Shell(ctx, "rm -f "+runJar)
		return b.fail(fmt.Errorf("start scrcpy server: %w", err))
	}
	go s.readLogs()

	if err := s.connect(ctx, m); err != nil {
		s.close()
		_, _ = m.Shell(ctx, "rm -f "+runJar)
		return b.fail(err)
	}
	go s.pumpVideo()
	go s.discardControl()

	id, err := s.waitDisplayID(ctx)
	if err != nil {
		s.close()
		return b.fail(err)
	}
	s.displayID = id
	if pkg != "" {
		if err := s.startApp(ctx, pkg); err != nil {
			s.close()
			return b.fail(err)
		}
	}

	b.mu.Lock()
	b.sess = s
	b.backendName = m.Name()
	b.lastErr = ""
	b.want = true
	b.touchLocked()
	if pkg != "" {
		b.wantPkg = pkg
		b.launchedAt = time.Now()
	}
	b.mu.Unlock()
	log.Printf("[BgDisplay] started display=%d pkg=%s backend=%s", id, pkg, m.Name())
	return b.status(), nil
}

func (b *bgDisplay) fail(err error) (bgStatus, error) {
	b.mu.Lock()
	b.lastErr = err.Error()
	b.mu.Unlock()
	log.Printf("[BgDisplay] start failed: %v", err)
	return b.status(), err
}

// ensure returns the running session's status, opening the display
// first when it is closed, from the parameters the app pushes on
// every start (bg_params) — no settings self-check is needed. In
// resident and ondemand mode alike an operation opens it; off mode
// refuses. pkg, when given, is started on the display either way.
// Every call is a background operation, so it refreshes the ondemand
// idle timer.
func (b *bgDisplay) ensure(ctx context.Context, m shellBackend, pkg string) (bgStatus, error) {
	if b.Mode() == bgModeOff {
		return b.status(), errBgModeOff
	}
	b.touch()
	if m == nil {
		return b.status(), errors.New("background display unavailable: turn on Background screen in DroidPod settings first (Shizuku or wireless debugging provides the shell); also check DroidPod is not paused")
	}
	st := b.status()
	if st.Running {
		if pkg == "" || pkg == st.Package {
			return st, nil
		}
		return b.start(ctx, m, "", 0, 0, 0, pkg, b.keepActiveOrDefault())
	}
	b.mu.Lock()
	jarPath, width, height, dpi := b.jarPath, b.width, b.height, b.dpi
	keepActive := b.jarPath == "" || b.keepActive
	paramsErr := b.paramsErr
	b.mu.Unlock()
	if jarPath == "" {
		if paramsErr != "" {
			return st, errors.New("background display start parameters failed in the app: " + paramsErr)
		}
		return st, errors.New("background display start parameters not received from the app yet: open DroidPod once (or wait a few seconds after it starts) and retry; no self-check tap is needed")
	}
	if !m.Ready() {
		return st, errors.New("background display shell is not ready: activate Shizuku and authorize DroidPod, or turn on wireless debugging and pair it, in DroidPod settings")
	}
	return b.start(ctx, m, jarPath, width, height, dpi, pkg, keepActive)
}

// inLaunchGrace reports whether an app landed on the display within the
// last 10 seconds, while accessibility may not track it yet.
func (b *bgDisplay) inLaunchGrace() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return !b.launchedAt.IsZero() && time.Since(b.launchedAt) < 10*time.Second
}

// stop closes the session; the server exits when its sockets close and
// the virtual display goes with it.
func (b *bgDisplay) stop() bgStatus {
	b.mu.Lock()
	s := b.sess
	b.sess = nil
	b.want, b.wantPkg = false, ""
	b.mu.Unlock()
	if s != nil {
		s.close()
		log.Printf("[BgDisplay] stopped display=%d", s.displayID)
	}
	return b.status()
}

func (s *bgSession) close() {
	s.closeOnce.Do(func() {
		for _, c := range []net.Conn{s.control, s.video, s.shell} {
			if c != nil {
				c.Close()
			}
		}
	})
}

func (s *bgSession) readLogs() {
	defer close(s.exited)
	sc := bufio.NewScanner(s.shell)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		line := strings.TrimRight(sc.Text(), "\r")
		s.mu.Lock()
		s.logs = append(s.logs, line)
		if len(s.logs) > 40 {
			s.logs = s.logs[len(s.logs)-40:]
		}
		s.mu.Unlock()
	}
}

// connect opens the video then control sockets in the order the server
// accepts them and reads the device-name and codec headers.
func (s *bgSession) connect(ctx context.Context, m shellBackend) error {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	var err error
	s.video, err = s.dialSocket(ctx, m, true)
	if err != nil {
		return err
	}
	s.control, err = s.dialSocket(ctx, m, false)
	if err != nil {
		return err
	}
	_ = s.video.SetReadDeadline(time.Now().Add(10 * time.Second))
	var name [64]byte
	if _, err := io.ReadFull(s.video, name[:]); err != nil {
		return s.startError("read device name", err)
	}
	var codec [4]byte
	if _, err := io.ReadFull(s.video, codec[:]); err != nil {
		return s.startError("read codec", err)
	}
	_ = s.video.SetReadDeadline(time.Time{})
	return nil
}

func (s *bgSession) dialSocket(ctx context.Context, m shellBackend, dummy bool) (net.Conn, error) {
	name := fmt.Sprintf("localabstract:scrcpy_%08x", s.scid)
	var lastErr error
	for {
		conn, err := m.Open(ctx, name)
		if err == nil && dummy {
			_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
			var b [1]byte
			_, err = io.ReadFull(conn, b[:])
			_ = conn.SetReadDeadline(time.Time{})
			if err != nil {
				conn.Close()
			}
		}
		if err == nil {
			return conn, nil
		}
		lastErr = err
		select {
		case <-s.exited:
			return nil, s.startError("server exited", lastErr)
		case <-ctx.Done():
			return nil, s.startError("connect", fmt.Errorf("%w (last error: %v)", ctx.Err(), lastErr))
		case <-time.After(50 * time.Millisecond):
		}
	}
}

func (s *bgSession) startError(what string, err error) error {
	select {
	case <-s.exited:
	case <-time.After(300 * time.Millisecond):
	}
	if last := s.lastLog(); last != "" {
		return fmt.Errorf("scrcpy %s: %w; server log: %s", what, err, last)
	}
	return fmt.Errorf("scrcpy %s: %w", what, err)
}

// Video packet header flags (scrcpy Streamer.java). The first packet is
// a session marker (flagSession, carrying the video size), then a config
// packet (SPS/PPS) and key frames. Stage 2/3 parsed bit 63 as "config"
// and skipped its payload, desyncing the stream at the first packet --
// that is why video_kb stayed 0 on device.
const (
	bgFlagSession  = uint64(1) << 63
	bgFlagConfig   = uint64(1) << 62
	bgFlagKeyFrame = uint64(1) << 61
	bgPTSMask      = bgFlagKeyFrame - 1
	bgMaxPacket    = 64 << 20
	bgRingMaxBytes = 8 << 20
	bgRingMaxPkts  = 600
)

// readVideoPacket reads one packet from the video stream.
func readVideoPacket(r io.Reader) (bgVideoPacket, error) {
	var hdr [12]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return bgVideoPacket{}, err
	}
	ptsFlags := binary.BigEndian.Uint64(hdr[:8])
	if ptsFlags&bgFlagSession != 0 {
		return bgVideoPacket{
			Session: true,
			Width:   int(binary.BigEndian.Uint32(hdr[4:8])),
			Height:  int(binary.BigEndian.Uint32(hdr[8:12])),
		}, nil
	}
	size := binary.BigEndian.Uint32(hdr[8:12])
	if size > bgMaxPacket {
		return bgVideoPacket{}, fmt.Errorf("video packet too large (%d bytes)", size)
	}
	p := bgVideoPacket{data: make([]byte, size)}
	if _, err := io.ReadFull(r, p.data); err != nil {
		return bgVideoPacket{}, err
	}
	if ptsFlags&bgFlagConfig != 0 {
		p.Config = true
	} else {
		p.PTSUs = int64(ptsFlags & bgPTSMask)
		p.Key = ptsFlags&bgFlagKeyFrame != 0
	}
	return p, nil
}

// pumpVideo reads and counts the video stream so the server never
// blocks on an unread socket, keeping recent packets for the floating
// preview to poll.
func (s *bgSession) pumpVideo() {
	r := bufio.NewReaderSize(s.video, 256<<10)
	for {
		p, err := readVideoPacket(r)
		if err != nil {
			return
		}
		s.mu.Lock()
		s.seq++
		p.Seq = s.seq
		s.packets++
		s.videoBytes += 12 + int64(len(p.data))
		if p.Session {
			s.videoW, s.videoH = p.Width, p.Height
		}
		if p.Config {
			cp := p
			s.lastConfig = &cp
		}
		s.ring = append(s.ring, p)
		s.ringBytes += len(p.data)
		for len(s.ring) > bgRingMaxPkts || s.ringBytes > bgRingMaxBytes {
			s.ringBytes -= len(s.ring[0].data)
			s.ring = s.ring[1:]
		}
		s.mu.Unlock()
	}
}

// videoSince returns packets after sinceSeq for the preview poller. A
// fresh or fallen-behind subscriber (sinceSeq 0, or older than the
// ring) gets the session size, the config packet and from the latest
// key frame on, so its decoder can start immediately.
func (s *bgSession) videoSince(sinceSeq int64) (int64, int, int, []bgVideoPacket) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []bgVideoPacket
	behind := sinceSeq == 0 || (len(s.ring) > 0 && sinceSeq < s.ring[0].Seq-1)
	if behind {
		out = append(out, bgVideoPacket{Seq: s.seq, Session: true,
			Width: s.videoW, Height: s.videoH})
		if s.lastConfig != nil {
			out = append(out, *s.lastConfig)
		}
		start := 0
		for i, p := range s.ring {
			if p.Key {
				start = i
			}
		}
		out = append(out, s.ring[start:]...)
	} else {
		for _, p := range s.ring {
			if p.Seq > sinceSeq {
				out = append(out, p)
			}
		}
	}
	// Cap one poll at ~1 MiB of payload; the next poll continues.
	total := 0
	cut := len(out)
	for i, p := range out {
		total += len(p.data)
		if total > 1<<20 && i > 0 {
			cut = i
			break
		}
	}
	out = out[:cut]
	for i := range out {
		if len(out[i].data) > 0 {
			out[i].DataB64 = base64.StdEncoding.EncodeToString(out[i].data)
		}
		out[i].data = nil
	}
	return s.seq, s.videoW, s.videoH, out
}

// resetVideo asks the server for a fresh config + key frame, so a
// preview that just expanded can start decoding at once.
func (s *bgSession) resetVideo() error {
	_ = s.control.SetWriteDeadline(time.Now().Add(5 * time.Second))
	_, err := s.control.Write([]byte{17}) // TypeResetVideo
	return err
}

func (s *bgSession) discardControl() {
	_, _ = io.Copy(io.Discard, s.control)
}

var bgNewDisplayRE = regexp.MustCompile(`New display: .*\(id=(-?\d+)\)`)
var bgStartedRE = regexp.MustCompile(`Starting app "(.*)" \[([^\]]+)\] on display (-?\d+)`)

func (s *bgSession) logCount() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.logs)
}

func (s *bgSession) waitLog(ctx context.Context, match func(string) bool) (string, error) {
	return s.waitLogFrom(ctx, 0, match)
}

// waitLogFrom only considers log lines from index from on, so a repeated
// start-app does not match the previous launch's line.
func (s *bgSession) waitLogFrom(ctx context.Context, from int, match func(string) bool) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	for {
		s.mu.Lock()
		logs := s.logs
		if from > len(logs) {
			from = len(logs)
		}
		for _, l := range logs[from:] {
			if match(l) {
				s.mu.Unlock()
				return l, nil
			}
		}
		s.mu.Unlock()
		select {
		case <-s.exited:
			return "", s.startError("server exited waiting for log", errors.New("exited"))
		case <-ctx.Done():
			return "", s.startError("wait log", ctx.Err())
		case <-time.After(100 * time.Millisecond):
		}
	}
}

func (s *bgSession) waitDisplayID(ctx context.Context) (int, error) {
	line, err := s.waitLog(ctx, func(l string) bool { return bgNewDisplayRE.MatchString(l) })
	if err != nil {
		return 0, err
	}
	return strconv.Atoi(bgNewDisplayRE.FindStringSubmatch(line)[1])
}

// startApp sends the scrcpy start-app control message (type 16) and
// waits for the server to report which display the app landed on.
func (s *bgSession) startApp(ctx context.Context, pkg string) error {
	if len(pkg) > 255 {
		return fmt.Errorf("package name too long")
	}
	from := s.logCount()
	msg := make([]byte, 2+len(pkg))
	msg[0] = 16 // TypeStartApp
	msg[1] = byte(len(pkg))
	copy(msg[2:], pkg)
	_ = s.control.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if _, err := s.control.Write(msg); err != nil {
		return fmt.Errorf("start app %s: %w", pkg, err)
	}
	line, err := s.waitLogFrom(ctx, from, func(l string) bool {
		return bgStartedRE.MatchString(l) ||
			strings.Contains(l, "No app found") ||
			strings.Contains(l, "Could not start")
	})
	if err != nil {
		return err
	}
	m := bgStartedRE.FindStringSubmatch(line)
	if m == nil {
		return fmt.Errorf("start app %s: %s", pkg, line)
	}
	if d, _ := strconv.Atoi(m[3]); d != s.displayID {
		return fmt.Errorf("%s landed on display %d, not the background display %d", pkg, d, s.displayID)
	}
	return nil
}

// desired reports whether a background session is wanted (it was running
// and nobody stopped it) and which app to restore.
func (b *bgDisplay) desired() (bool, string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.want, b.wantPkg
}

// videoSince proxies the running session's video ring.
func (b *bgDisplay) videoSince(sinceSeq int64) (int64, int, int, []bgVideoPacket, bool) {
	b.mu.Lock()
	s := b.sess
	b.mu.Unlock()
	if s == nil {
		return 0, 0, 0, nil, false
	}
	select {
	case <-s.exited:
		return 0, 0, 0, nil, false
	default:
	}
	seq, w, h, pkts := s.videoSince(sinceSeq)
	return seq, w, h, pkts, true
}

func (b *bgDisplay) resetVideo() error {
	b.mu.Lock()
	s := b.sess
	b.mu.Unlock()
	if s == nil {
		return errors.New("background display is not running")
	}
	return s.resetVideo()
}

// --- Text input without an IME (fork.6) ----------------------------------
// Apps like WeChat expose an empty accessibility tree on the background
// display, so ACTION_SET_TEXT has no node to write to. The scrcpy control
// channel can set the device clipboard (as the shell user) and paste it
// into the focused editor on the virtual display: SET_CLIPBOARD writes
// the clipboard and an injected Ctrl+V pastes it there (fork.9 split
// the two steps for pacing; see pasteText). That carries any
// Unicode (Chinese included), needs no IME switch, and never touches the
// main display's input method. The one side effect is the shared device
// clipboard ends up holding the last pasted chunk.

const (
	ctrlInjectKeycode = 0
	ctrlSetClipboard  = 9
	keycodeA          = 29
	keycodeV          = 47
	keycodeEnter      = 66
	metaCtrlOn        = 0x1000 // KeyEvent.META_CTRL_ON
)

// Paste pacing (fork.9). The clipboard is shared, single-slot state and
// Ctrl+V is delivered to the app asynchronously: the editor reads the
// clipboard when it handles the key event, not when we inject it. If the
// next chunk overwrites the clipboard before that read, the app pastes
// the newer chunk twice and the older one is lost whole; if the editor
// is still applying the previous insert (selection/cursor update, text
// watchers) when the next paste lands, single characters can drop.
// fork.6 pasted 1-4 runes every 87-198ms with the clipboard write and
// the Ctrl+V fused into one server-side step, which maximised both
// races (observed: "hello world" -> "hllo" on the first paste). So:
// fewer, larger chunks; the clipboard write and the Ctrl+V are separate
// steps with a settle between them; a hard floor under the gap after
// each paste before the clipboard may be overwritten again; and extra
// settling around the first chunk, whose editor path is cold and which
// may also have to replace a Ctrl+A selection.
const (
	pasteSelectSettle    = 300 * time.Millisecond // Ctrl+A -> first clipboard write
	pasteClipboardSettle = 70 * time.Millisecond  // clipboard write -> Ctrl+V
	pasteFirstSettle     = 140 * time.Millisecond // same, first chunk
	pasteChunkFloor      = 240 * time.Millisecond // min gap after a paste
	pasteFirstExtra      = 180 * time.Millisecond // extra gap after chunk 1
	pasteSubmitSettle    = 300 * time.Millisecond // last paste -> Enter
)

// graphemeClusters splits text into user-perceived characters, a subset
// of UAX #29 covering what a paste boundary must not cut: combining
// marks (incl. variation selectors and keycaps), emoji skin-tone
// modifiers, ZWJ sequences, regional-indicator flag pairs, tag
// characters (subdivision flags), Hangul jamo sequences and CRLF. A
// boundary inside one of these shows the editor a different character
// than the final text (a lone combining mark, half a flag), which some
// editors then normalise or drop instead of recomposing.
func graphemeClusters(text string) []string {
	runes := []rune(text)
	var clusters []string
	start := 0
	riRun := 0 // consecutive regional indicators ending at i-1
	for i := 1; i < len(runes); i++ {
		prev, cur := runes[i-1], runes[i]
		if isRegionalIndicator(prev) {
			riRun++
		} else {
			riRun = 0
		}
		if graphemeBreak(prev, cur, riRun) {
			clusters = append(clusters, string(runes[start:i]))
			start = i
		}
	}
	if start < len(runes) {
		clusters = append(clusters, string(runes[start:]))
	}
	return clusters
}

func isRegionalIndicator(r rune) bool { return r >= 0x1F1E6 && r <= 0x1F1FF }

func graphemeBreak(prev, cur rune, riRun int) bool {
	switch {
	case prev == '\r' && cur == '\n':
		return false
	case cur == 0x200D || prev == 0x200D: // ZWJ joins both sides
		return false
	case cur == 0x200C: // ZWNJ is Extend in GCB
		return false
	case unicode.Is(unicode.Mn, cur) || unicode.Is(unicode.Me, cur) ||
		unicode.Is(unicode.Mc, cur):
		return false // combining / spacing marks, VS, keycap
	case cur >= 0x1F3FB && cur <= 0x1F3FF: // emoji skin-tone modifier
		return false
	case cur >= 0xE0020 && cur <= 0xE007F: // tag characters
		return false
	case isRegionalIndicator(prev) && isRegionalIndicator(cur):
		return riRun%2 == 0 // flags are RI pairs
	case hangulNoBreak(prev, cur):
		return false
	}
	return true
}

// hangulNoBreak implements UAX #29 GB6-GB8 for jamo sequences.
func hangulNoBreak(prev, cur rune) bool {
	class := func(r rune) byte {
		switch {
		case r >= 0x1100 && r <= 0x115F || r >= 0xA960 && r <= 0xA97C:
			return 'L'
		case r >= 0x1160 && r <= 0x11A7 || r >= 0xD7B0 && r <= 0xD7C6:
			return 'V'
		case r >= 0x11A8 && r <= 0x11FF || r >= 0xD7FB && r <= 0xD7FF:
			return 'T'
		case r >= 0xAC00 && r <= 0xD7A3:
			if (r-0xAC00)%28 == 0 {
				return 'A' // LV syllable
			}
			return 'B' // LVT syllable
		}
		return 0
	}
	p, c := class(prev), class(cur)
	switch p {
	case 'L':
		return c == 'L' || c == 'V' || c == 'A' || c == 'B'
	case 'A', 'V':
		return c == 'V' || c == 'T'
	case 'B', 'T':
		return c == 'T'
	}
	return false
}

// pasteTextChunks splits text into human-sized chunks of whole grapheme
// clusters so a paste does not land as one instant block, but each
// chunk is big enough that the number of clipboard overwrites (the
// loss race above) stays low: 3-6 clusters for short text, growing
// with length so a long paste does not take minutes. Text no longer
// than one chunk goes in a single paste, the most reliable case.
// Boundaries never leave trailing whitespace at a chunk end (editors
// may trim a pasted trailing space) and never start a chunk with
// closing punctuation. Chunk sizes are a deterministic hash of the
// content, so the same text always chunks the same way. The chunks
// reassemble to the input byte for byte: nothing here inserts spaces
// between scripts or folds fullwidth punctuation; if the sent message
// shows those, the app did it after the paste.
func pasteTextChunks(text string) []string {
	clusters := graphemeClusters(text)
	if len(clusters) == 0 {
		return nil
	}
	minSize, maxSize := 3, 6
	switch {
	case len(clusters) > 240:
		minSize, maxSize = 8, 14
	case len(clusters) > 48:
		minSize, maxSize = 5, 9
	}
	if len(clusters) <= maxSize {
		return []string{text}
	}
	var chunks []string
	for i := 0; i < len(clusters); {
		seed := uint32(i+1) * 2654435761
		for _, r := range clusters[i] {
			seed = seed*31 + uint32(r)
		}
		n := minSize + int(seed>>16)%(maxSize-minSize+1)
		if i+n > len(clusters) {
			n = len(clusters) - i
		}
		// Never leave a 1-2 cluster tail chunk behind; absorb it.
		if rem := len(clusters) - (i + n); rem > 0 && rem <= 2 {
			n += rem
		}
		// Keep the boundary clean, extending by a cluster or two.
		for i+n < len(clusters) && n < maxSize+3 &&
			(isSpaceCluster(clusters[i+n-1]) || isClosingPunct(clusters[i+n]) ||
				isOpeningPunct(clusters[i+n-1])) {
			n++
		}
		chunks = append(chunks, strings.Join(clusters[i:i+n], ""))
		i += n
	}
	return chunks
}

func isSpaceCluster(c string) bool {
	r := []rune(c)
	return len(r) == 1 && unicode.IsSpace(r[0])
}

func isClosingPunct(c string) bool {
	return len([]rune(c)) == 1 && strings.ContainsRune("，。！？；：、,.!?;:%)）】」』〉》", []rune(c)[0])
}

func isOpeningPunct(c string) bool {
	return len([]rune(c)) == 1 && strings.ContainsRune("（【「『〈《([{", []rune(c)[0])
}

// pasteDelayAfter is the wait after pasting chunk index before the
// clipboard may be overwritten: a floor plus per-cluster time plus
// deterministic jitter, with extra room after the first chunk.
func pasteDelayAfter(chunk string, index int) time.Duration {
	n := len(graphemeClusters(chunk))
	seed := uint32(index+1) * 2246822519
	for _, r := range chunk {
		seed = seed*33 + uint32(r)
	}
	d := pasteChunkFloor + time.Duration(n)*20*time.Millisecond +
		time.Duration(seed>>16%90)*time.Millisecond
	if index == 0 {
		d += pasteFirstExtra
	}
	return d
}

func setClipboardMsg(seq int64, text string, paste bool) []byte {
	msg := make([]byte, 1+8+1+4+len(text))
	msg[0] = ctrlSetClipboard
	binary.BigEndian.PutUint64(msg[1:9], uint64(seq))
	if paste {
		msg[9] = 1 // paste after setting
	}
	binary.BigEndian.PutUint32(msg[10:14], uint32(len(text)))
	copy(msg[14:], text)
	return msg
}

func injectKeycodeMsg(action byte, keycode, meta int32) []byte {
	msg := make([]byte, 1+1+4+4+4)
	msg[0] = ctrlInjectKeycode
	msg[1] = action
	binary.BigEndian.PutUint32(msg[2:6], uint32(keycode))
	binary.BigEndian.PutUint32(msg[6:10], 0) // repeat
	binary.BigEndian.PutUint32(msg[10:14], uint32(meta))
	return msg
}

func (s *bgSession) writeControl(msgs ...[]byte) error {
	_ = s.control.SetWriteDeadline(time.Now().Add(5 * time.Second))
	for _, m := range msgs {
		if _, err := s.control.Write(m); err != nil {
			return err
		}
	}
	return nil
}

// pasteText pastes text into the focused editor on the background
// display, chunk by chunk with irregular delays. With replace, Ctrl+A
// first selects the existing content so the paste overwrites it. With
// submit, Enter is injected afterwards (chat boxes may turn it into a
// newline; the caller reports that honestly). The clipboard write and
// the Ctrl+V are separate steps (the server's fused paste flag fires
// Ctrl+V immediately, before the clipboard write has necessarily
// settled through the clipboard service to the focused app).
func (s *bgSession) pasteText(text string, replace, submit bool) error {
	if replace {
		if err := s.writeControl(
			injectKeycodeMsg(0, keycodeA, metaCtrlOn),
			injectKeycodeMsg(1, keycodeA, metaCtrlOn),
		); err != nil {
			return err
		}
		time.Sleep(pasteSelectSettle)
	}
	chunks := pasteTextChunks(text)
	for i, chunk := range chunks {
		if err := s.writeControl(setClipboardMsg(int64(i+1), chunk, false)); err != nil {
			return err
		}
		if i == 0 {
			time.Sleep(pasteFirstSettle)
		} else {
			time.Sleep(pasteClipboardSettle)
		}
		if err := s.writeControl(
			injectKeycodeMsg(0, keycodeV, metaCtrlOn),
			injectKeycodeMsg(1, keycodeV, metaCtrlOn),
		); err != nil {
			return err
		}
		if i < len(chunks)-1 {
			time.Sleep(pasteDelayAfter(chunk, i))
		}
	}
	if submit {
		time.Sleep(pasteSubmitSettle)
		if err := s.writeControl(
			injectKeycodeMsg(0, keycodeEnter, 0),
			injectKeycodeMsg(1, keycodeEnter, 0),
		); err != nil {
			return err
		}
	}
	return nil
}

func (b *bgDisplay) pasteText(text string, replace, submit bool) error {
	b.touch()
	b.mu.Lock()
	s := b.sess
	b.mu.Unlock()
	if s == nil {
		return errors.New("background display is not running")
	}
	return s.pasteText(text, replace, submit)
}
