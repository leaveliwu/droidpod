# Porting Pinky's hidden second screen to DroidPod

Question: Pinky (DIYgod/pinky, Apache-2.0) can run Android tasks on a hidden
virtual display while the person keeps using the phone. How does it work, and
what would it take to add the same to this DroidPod fork?

One-sentence answer: Pinky pairs with the phone's own Wireless debugging to
obtain a shell-user process, runs the scrcpy server from it to create a
trusted virtual display and start apps there, and reads/taps that display
through its accessibility service by display id — it does not, and cannot,
do this as an ordinary app.

Note: this deviates from upstream DroidPod's stated goal ("No PC / No Cloud
Relay / No Root / No Shizuku", AGENTS.md). The fork accepts a one-time
Wireless-debugging pairing and a shell-privilege helper as the price of a
background display. That is a product decision for the fork owner, recorded
here so it is not made by accident.

## How Pinky does it (verified from source, 2026-12-13 clone)

Sources: `docs/notes/android-wadb.md`, `docs/notes/android-virtual-display.md`,
`internal/driver/android/wadb/`, `internal/driver/android/local/background.go`,
`internal/driver/android/scrcpy/` in the Pinky tree.

1. **Why shell privilege is required.** An ordinary app can create a virtual
   display, but Android refuses to start other apps' activities on it
   (`ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay`: an untrusted
   display requires `allowEmbedded` activities plus `ACTIVITY_EMBEDDING`,
   signature|privileged; `VIRTUAL_DISPLAY_FLAG_TRUSTED` requires the
   signature permission `ADD_TRUSTED_DISPLAY`), and accessibility services
   cannot see private displays at all. Pinky probed this on an Android 16
   emulator (tests T1–T9, C1 in android-virtual-display.md): every ordinary
   -app launch was refused with `SecurityException`; the shell user, which
   holds `INTERNAL_SYSTEM_WINDOW` / `ACTIVITY_EMBEDDING` /
   `ADD_TRUSTED_DISPLAY`, launched Settings onto the same display fine.
2. **Self-pairing Wireless debugging.** `internal/driver/android/wadb`
   (~1,600 lines of Go plus tests) is an adb client that pairs with the
   phone's own adbd: TLS 1.3 + SPAKE2 over edwards25519 pairing-code
   exchange, PeerInfo under HKDF/AES-GCM, then the adb transport over TLS
   (CNXN/STLS/CNXN, OPEN/OKAY/WRTE/CLSE streams). The RSA key is kept in the
   app's private files at 0600. `wadb/manager.go` holds the on/off, paired
   and port state; the connect port is found via DNS-SD
   (`_adb-tls-connect._tcp`, `_adb-tls-pairing._tcp` for pairing) and a
   record is accepted only if its host is one of the phone's own addresses
   and adbd answers on loopback. Pairing code entry is via a notification
   reply box so the person never leaves the pairing dialog.
3. **scrcpy server as shell.** The scrcpy server jar (v5.0.1, 734 KB,
   embedded in the Go binary) is pushed once to `/data/local/tmp` under a
   content-named path, hard-linked per run (the server deletes its own jar
   on start), and launched with
   `CLASSPATH=<jar> app_process / com.genymobile.scrcpy.Server …` with
   `new_display=<w>x<h>/<dpi>`, `vd_system_decorations=false`,
   `display_ime_policy=local` (IME stays on the background display, off the
   person's screen), `keep_active=true`. Max size 1280, 30 fps, 4 Mbps in
   Pinky's on-phone mode. The display takes the main display's size/dpi so
   apps lay out normally.
4. **Reading and touching by display id.** Reads, taps and SetText go
   through the accessibility service addressed by display id
   (`getWindowsOnAllDisplays`, node `performAction`,
   `GestureDescription.setDisplayId`, `takeScreenshot(displayId)` — all
   API 30+, usable here because the scrcpy display is public and trusted).
   Injected input through scrcpy is used only for keys the accessibility
   service has no action for, because some phones (Xiaomi HyperOS, Pinky
   issue #48) drop injected input on background displays.
5. **Video back to the person.** The scrcpy session's H.264 stream is shown
   in a small floating window (MediaCodec into a SurfaceView) with
   take-over / hand-back / stop. This is a watch-and-intervene affordance,
   not needed for the agent loop itself.
6. **Launch grace.** Right after an app starts on the new display,
   accessibility may not track the display yet; Pinky treats such reads as
   an empty display for 10 s, nudging with a no-op key and a second start
   (`launchGrace` in background.go). Without this the task falls back to
   the main screen permanently.

### What Pinky has and has not verified

- Verified end to end only on an **Android 16 (API 36) emulator**: pairing,
  connect, display open with Settings in 1.3 s, observe/tap/Back on the
  background display while the launcher stayed in front, H.264 at ~40
  packets/s, take-over/hand-back/stop, wireless-debugging off/on recovery.
- **Android 13–15 not run**, although the design floor is 13 (scrcpy
  `new_display` + per-display accessibility reads); Android 14 additionally
  gives a display its own focus. Our target (Mi 10S, Android 13 / API 33,
  MIUI) is exactly the untested floor.
- **No real phone tested** for this feature. Known vendor risk: HyperOS
  drops injected input on background displays (accessibility taps are the
  workaround; take-over touches through scrcpy may not work). Vendors add
  secondary-display restrictions; none was tried.
- Wireless debugging needs Wi-Fi, turns off on reboot and some network
  changes, and its port changes each time. Pinky deliberately does **not**
  grant itself `WRITE_SECURE_SETTINGS` to re-enable it (Mika presumably
  does); after a reboot the person turns it back on, tasks fall back to
  the main screen meanwhile. A helper already running survives until
  reboot.
- Android 17 stops a background display with the screen off (phone must
  stay awake, screen dark); some apps refuse secondary displays and fall
  back to the main one.

## Fit with DroidPod's architecture

DroidPod today: Java Android app (`android-app/`, accessibility service in
`PhoneAccessibilityService.java`, RPC in `RpcDispatcher.java`) plus a Go
binary (`tsfunnel/`, module `github.com/HyunSeob/droidpod/tsfunnel`, Go
1.27.4) shipped as `libtsfunnel.so`, talking over a sealed loopback link.
Pinky's relevant code is Go (module `github.com/DIYgod/pinky`, Go 1.27.3),
so the wadb client, adb transport and scrcpy session management can move
into the Go side with little translation; the Java side needs the
display-aware accessibility work and the setup UI.

Current DroidPod accessibility code is main-display only:
`getWindows()` (line ~416), `getRootInActiveWindow()` (~429),
`dispatchGesture` without a display id (~1249),
`takeScreenshot(Display.DEFAULT_DISPLAY, …)` (~1332). All four have
display-id variants at API 30+, and the target device is API 33.

### New modules needed

Go side (`tsfunnel/`):

1. `wadb` package — pairing (SPAKE2/TLS), adb transport, key storage,
   manager state machine. Port from Pinky `internal/driver/android/wadb`
   plus the parts of `internal/driver/android/adb` it depends on
   (`Client.Direct`, push, shell, forward). Pinky's adb package also
   contains desktop/server-protocol code DroidPod does not need; take the
   direct-connection subset only.
2. `scrcpy` package — jar embed/push/hard-link, server launch arguments
   (`new_display`, `display_ime_policy=local`, …), session/video/control
   sockets, display-id reporting. Port from Pinky
   `internal/driver/android/scrcpy`, minus desktop-only options.
3. Background-display manager — open/close display, start app on it,
   launch-grace handling, fallback to main display, status reporting into
   the existing MCP tool surface (e.g. `phone_status` gains
   `background_display` state; `phone_open_app` gains a display target).
   Modelled on Pinky `internal/driver/android/local/background.go`
   (~600 lines) but re-shaped to DroidPod's RPC, not copied wholesale.

Java side (`android-app/`):

4. Display-aware accessibility: `getWindowsOnAllDisplays()` filtered by
   display id, tree capture per display, `GestureDescription.setDisplayId`,
   `takeScreenshot(displayId)`, SetText/IME handling on the background
   display. Must keep the Sensitive App Guard invariants (AGENTS.md):
   every new read/input path goes through `guardScreen`/`guardPixels`,
   and DroidPod's own UI stays protected. Node ids must not collide
   across displays.
5. Setup UI: a "Background screen" settings card — consent explanation
   (what shell privilege means), links to Developer options / Wireless
   debugging, pairing-code entry (notification reply box as Pinky does,
   plus an in-app field), status line (off / unpaired / wireless debugging
   off / ready / connected), forget-pairing. NSD discovery of
   `_adb-tls-connect._tcp` / `_adb-tls-pairing._tcp` with the same
   own-address + loopback-answer checks Pinky uses.
6. Optional, later: floating preview window (MediaCodec + overlay) with
   take-over/hand-back. Not required for agent operation; skip in v1.

### Reuse and licensing

- Pinky is Apache-2.0. Reusing its Go code in this MIT-licensed fork is
  permitted, with obligations: keep the Apache-2.0 license text for the
  copied parts, preserve copyright/attribution notices in copied files,
  mark changed files, and include a NOTICE file crediting Pinky
  (DIYgod/pinky) if/when binaries are distributed. Practical approach:
  copied packages live in clearly named directories
  (`tsfunnel/third_party/pinky-wadb/` etc.) with their original headers
  plus a `NOTICE` at repo root; do not relicense Pinky code as MIT.
- The scrcpy server jar is Genymobile's, Apache-2.0, with its own LICENSE
  beside it in Pinky's tree (`scrcpy/server/LICENSE`); keep that file with
  the jar and credit scrcpy in NOTICE.
- Mika's flow was Pinky's model; no Mika code is involved. Nothing here
  uses Shizuku.

## Staged plan and verification

Effort assumes one developer (agent) working in focused sessions; ranges
are honest uncertainty, dominated by MIUI/Android-13 unknowns.

- **Stage 0 — decide and de-risk on the real phone (0.5 day).** Before
  writing port code: on the Mi 10S, from a computer, pair Wireless
  debugging once and run scrcpy `--new-display` against it; start the
  calculator and a target app (e.g. Xianyu) on the virtual display and
  confirm they stay there, the IME stays off the main screen, and the
  display survives screen-off/lock behaviour we need. This tests the
  exact untested floor (Android 13 + MIUI) with zero fork code. If apps
  refuse the display or MIUI kills it, stop here — the port cannot fix
  that.
- **Stage 1 — wadb pairing + shell in tsfunnel (2–4 days).** Port wadb/adb
  subset, key storage, manager; Java setup card with pairing flow and NSD
  port discovery. Verify: pair from the phone alone, run `id` as shell,
  survive wireless-debugging off/on (new port rediscovered), reboot
  behaviour documented (feature off until re-enabled), forget-pairing
  deletes the key. Unit tests ported from Pinky's wadb tests.
- **Stage 2 — scrcpy background display lifecycle (2–3 days).** Jar push,
  server launch with `new_display`, display-id handshake, start-app,
  close/cleanup, crash recovery. Verify: calculator opens on the hidden
  display while the main screen is untouched; repeated open/close leaves
  no orphan servers or jars; video stream is received (even if only
  discarded/logged in v1).
- **Stage 3 — display-aware accessibility + MCP surface (3–5 days).**
  Tree/click/type/scroll/screenshot addressed by display id, launch grace,
  Sensitive App Guard on the new paths, `phone_status` reporting, tool
  argument for display selection with main-display default. Verify: full
  calculator sequence (123×456=56088) on the background display via MCP
  batch while the person uses the main screen; guard still blanks
  protected apps on both displays; fallback to main display when wireless
  debugging is off is explicit in status, never silent.
- **Stage 4 — hardening (2–4 days, spread out).** Overnight survival,
  MIUI background-kill behaviour, port-change and Wi-Fi-change recovery,
  screen-off policy, battery cost of NSD discovery, error messages a
  person can act on. Verify: overnight run, reboot drill, Wi-Fi switch
  drill.
- **Stage 5 (optional) — floating preview + take-over (3–5 days).**
  Only if watching/intervening on the phone itself is wanted; the MCP
  client already gets trees and screenshots.

Total to a usable background display: roughly 2–3 weeks of focused work,
with Stage 0 able to kill the project in half a day.

## Risks

- **Android 13 + MIUI is Pinky's untested floor.** Everything above is
  proven on an Android 16 emulator only. MIUI may restrict wireless
  debugging pairing, secondary displays, background start, or kill the
  helper; HyperOS already drops injected input on background displays
  (mitigated by accessibility taps). Stage 0 exists for this.
- **Wireless debugging lifecycle.** Off after reboot and some network
  changes; port rotates; needs Wi-Fi. Without `WRITE_SECURE_SETTINGS`
  self-grant (a deliberate Pinky choice we should keep unless the owner
  decides otherwise), a person must re-enable it after each reboot.
  Fallback to main display must be visible, not silent.
- **Shell privilege is broad.** A shell-user helper can install apps, read
  logs and grant permissions — far beyond the accessibility service.
  DroidPod's security invariants (OAuth-only `/mcp`, sealed loopback,
  Revoke All) must be extended: turning the feature off and Revoke All
  must kill the helper and close the adb connection; the pairing key is a
  credential and gets the same treatment as tokens (private storage,
  never logged, deleted on forget). The consent screen must say this
  plainly.
- **Signing / reinstall.** A fork APK signed with a different key cannot
  update the installed DroidPod in place; uninstall/reinstall loses
  pairing, Tailscale node identity and settings, requiring re-pairing.
  Decide the fork's signing key once, early, and keep it.
- **Upstream drift.** This feature contradicts upstream's no-Shizuku/no-PC
  goal; expect to maintain it as a fork-only divergence and rebase
  carefully. Pinky is also moving; copied code should record the source
  commit.
- **Apps refusing secondary displays** fall back to the main screen; the
  tool surface must report which display an app actually landed on.

## Should the VirtualDisplaySpike still run?

Yes, but demote it: it is now a 10-minute confirmation, not a gate.

The spike asks whether an ordinary app can put third-party apps on its own
virtual display on this Mi 10S. Pinky's emulator probe (T1–T9) plus the
AOSP launch rule already answer that for stock Android: no. The only
remaining unknown is whether MIUI/Android 13 deviates — vendors add
restrictions rather than exceptions, so a "yes" would be surprising, but
it is cheap to check once the fork APK is being built for Stage 1 anyway,
and a surprising yes would delete Stages 1–2 entirely. Do not build an
APK solely for the spike, and do not block Stage 0 on it; run it
opportunistically with the first fork build, record the result in
SPIKE.md, then delete the probe code either way.

## 更正（2026-12-14，用户提醒）

桌面版 Pinky 已在这台 Mi 10S（Android 13）上实际跑通隐藏第二屏：2026-12-06 Pinky 认到手机、USB 调试通、第二屏可用；12-07 闲鱼巡查多次经 Pinky 手机路 list 成功。所以“虚拟屏在 MIUI/Android 13 上能不能用”已由桌面 ADB 路线实证，阶段 0 的 scrcpy 概念验证大体已过。仍未验证的只剩手机 App 自配对无线调试（wadb）这一段在 MIUI 上是否顺畅。

## Stage 1 status (2026-12-14)

Implemented and built, awaiting on-device pairing verification:

- `tsfunnel/wadb/` ports Pinky's pairing + adb transport (conn/key/pair/
  spake2/stream, Apache-2.0 headers + root NOTICE, source commit 0782f49)
  with an adapted manager (no Pinky adb package): on/off, port, pair,
  forget, state, `Shell` over `shell:` streams, key/config at 0600 in
  `$HOME/wadb`, loopback-only dialing, feature off by default, closing the
  switch disconnects immediately, pairing code never logged.
- Control endpoint `POST /control/wadb` (sealed local link only); Revoke All
  turns wadb off and disconnects but keeps the pairing key.
- Java setup card "Background screen": switch, Chinese status line,
  Developer options / Wireless debugging shortcuts, pairing-code field plus
  notification-reply pairing, shell-id verification button, forget pairing.
  NSD discovery (`WadbDiscovery`) accepts only records whose host is one of
  the phone's own addresses and, for the connect port, only after adbd
  answers on loopback.
- Verified here: `go vet`, `go test ./...` (wadb 17 tests incl. fake-adbd
  pair → `shell:id` → disconnect), race tests, full APK build via
  `./build-local.sh` (23,112,040 bytes).
- Not yet verified: real MIUI adbd pairing, NSD discovery on MIUI,
  wireless-debugging deep link, pairing-dialog behaviour, overnight and
  reboot recovery. Next step is installing this APK and pairing once.

## 阶段 1 真机结果（2026-12-14 20:52，用户截图）

Mi 10S / Android 13 / MIUI：无线调试自配对成功，状态「已连接 · 已配对 · 端口 40737」，验证 shell 身份返回 uid=2000(shell) gid=2000(shell) context=u:r:shell:s0。Pinky wadb 路线在 MIUI 真机成立，阶段 1 完成。下一步阶段 2：scrcpy 虚拟屏生命周期。

## Stage 2 status (2026-12-14)

Implemented and built, awaiting on-device verification:

- scrcpy server v5.0.1 jar (733,930 bytes, same version Pinky bundles,
  taken from Pinky's tree at commit 0782f49) ships in APK assets with its
  Apache-2.0 LICENSE beside it; NOTICE credits Genymobile/scrcpy and
  Pinky. build.sh now passes `-A android-app/assets` to aapt2 link.
- `tsfunnel/wadb/sync.go` adds adb sync PUSH/STAT (adapted from Pinky's
  adb/sync.go, Apache-2.0 header) and `Manager.Open` for arbitrary
  service streams.
- `tsfunnel/bgdisplay.go`: one background session at a time (repeat
  start returns the running one). Pushes the jar once to a
  content-named path in /data/local/tmp, hard-links a per-run name (the
  server deletes the jar it runs from), launches it as shell via
  app_process with new_display=<main size/dpi>,
  vd_system_decorations=false, display_ime_policy=local,
  keep_active=true, max_size=1280, 30 fps, 4 Mbps. Connects video then
  control sockets (dummy byte, device-name + codec headers), waits for
  the "New display: … (id=N)" log line, starts the app via the scrcpy
  start-app control message and checks it landed on that display.
  Video packets are parsed, counted and discarded so the server never
  blocks on an unread socket; server exit is detected via the shell
  stream ending and reported in status.
- Control ops bg_start / bg_stop / bg_status on POST /control/wadb;
  turning the feature off, forget-pairing and Revoke All all stop the
  session first.
- Settings card gains 测试后台屏幕 / 关闭后台屏幕 buttons. Test extracts
  the jar from assets to private storage, sends the main display's real
  metrics, opens the display with com.miui.calculator, then probes
  accessibility (getWindowsOnAllDisplays, counts only, no node text)
  once a second for up to 10 s (launch grace) and shows display id,
  video bytes received, window/node counts and whether the calculator
  is on that display.
- Verified here: go vet, go test ./... (incl. new bgdisplay log-parse
  tests), full APK build via ./build-local.sh (23,853,564 bytes, assets
  present in the APK).
- Not yet verified on device: jar push to /data/local/tmp on MIUI,
  scrcpy server start as shell via wadb, virtual display creation,
  calculator landing on it, accessibility seeing the display,
  close/reopen leaving no orphan server, screen-off behaviour.

## 阶段 2 真机结果（2026-12-14 21:14，用户截图）

后台屏幕已开：display 4，计算器已启动到该屏，主屏不受影响；scrcpy server 运行中（视频流已收 0 KB，静态画面或未出帧，待观察）；无障碍读到 display 4：1 个窗口、约 102 个节点，计算器在该屏上。阶段 2 完成。下一步阶段 3：无障碍按 display id 改造 + MCP 工具面，让 Muse 能在后台屏上读/点/打字。

## Stage 3 status (2026-12-14)

Implemented and built, awaiting on-device verification:

- Java accessibility is display-aware: windows/root/foreground/sensitive
  checks, tree capture, node resolution (generations carry their display
  id, so node_ids cannot cross displays), selector search, gestures
  (`GestureDescription.setDisplayId`, API 30+), screenshot
  (`takeScreenshot(displayId)`), type (ACTION_SET_TEXT; the accessibility
  IME state is main-display only, so background submit relies on
  ACTION_IME_ENTER), scroll and wait all take a display id. Main-display
  behaviour is unchanged (display 0 everywhere by default); the cursor
  overlay stays on the main display and background actions skip it.
  Background input does not require the main screen on/unlocked.
  Sensitive App Guard runs per display on every read/input/pixel path.
- MCP surface: phone_get_tree, phone_screenshot, phone_click, phone_type,
  phone_scroll, phone_wait and phone_open_app accept
  `display:"main"|"background"` (a numeric running display id also
  works). Background calls auto-open the display when the settings card
  has started it once (start parameters are remembered in tsfunnel);
  otherwise they fail with background_display_unavailable and tell the
  user what to do. phone_open_app background resolves the package on the
  phone (guard included), starts it via scrcpy start-app, waits for it
  to be the background foreground app and returns its tree.
  phone_status gains background_display {running, display_id, package,
  enabled, paired, shell_status}. Global actions and open_url refuse the
  background display explicitly.
- Launch grace: the first read after an app lands on the background
  display waits up to 10 s for accessibility to track it
  (_launch_grace from tsfunnel; capture and selector search).
- Settings card test button is now a full self-check （自检后台屏幕）:
  opens the background display with the calculator, reads its tree,
  taps clear, 1, 2, 3, ×, 4, 5, 6, = by res_id performAction, reads the
  result back and shows pass/fail (expected 56088) on the card.
- Verified here: go vet, go test ./... (incl. new bgtools tests and
  updated contract recordings), full APK build via ./build-local.sh.
  android-app/test.sh fails in this environment at the LocalLink JVM
  test (read timed out) on unmodified HEAD too, so it is pre-existing
  here, not a stage 3 regression.
- Not yet verified on device: background tree/click/type/scroll/
  screenshot through MCP, calculator self-check result, IME on the
  background display, guard blanking a protected app there, auto-open
  after close, main-screen-off background work.

## 阶段 3 真机结果（2026-12-14 21:27，用户截图）

自检通过：后台屏 display 6 计算器 123×456 = 56088，主屏未被占用。无障碍读到 47 个节点。MCP 工具 display:"background" 待 Muse 重新配对后实测（旧 Tailscale 节点已失效，公网入口空回复，需 fork 新节点 MCP 地址）。

## Stage 4 status (2026-12-14, hardening + Mika auto-reenable)

Implemented and built, awaiting on-device verification:

- Keepalive: while Background screen is on and paired, tsfunnel holds
  the wadb connection and heartbeats it every 45 s (`shell:true`),
  connecting proactively and reconnecting at once when the port
  reappears (SetPort wakes the loop). Off/forget/revoke stop it and
  drop the connection immediately. `phone_status` background_display
  and the control state carry heartbeat counts.
- Self-recovery: bgDisplay remembers the desired session + app; a
  supervisor (bgrecover.go) reopens the display and restores the app
  once shell returns, with 5 s → 60 s backoff. Status reports
  `recovering` instead of a bare failure.
- Mika's WRITE_SECURE_SETTINGS: manifest declares it; after pairing
  (or from the permissions card) shell runs
  `pm grant me.hyunseob.droidpod android.permission.WRITE_SECURE_SETTINGS`
  and verifies via dumpsys. A Java watchdog in BridgeService polls
  status every 10 s: on drop it writes `adb_wifi_enabled=1` and reads
  it back (MIUI refusal is reported, never hidden), waits for the
  port, and notifies only when auto-recovery fails (deep link to the
  wireless-debugging toggle) or succeeds. Revoke in the permissions
  card sets an opt-out so it is not auto-granted again. This is the
  deliberate divergence from Pinky, which leaves the switch to the
  person; the fork owner chose Mika's behaviour, and the settings card
  says so plainly with a revoke button.
- Permissions card: accessibility, notification access, battery
  exemption, overlay, notifications, wireless debugging, developer
  options, WRITE_SECURE_SETTINGS — live state, purpose, and a button
  deep-linking straight to each switch (package-scoped intents /
  fragment-args where Android allows), falling back to App info plus
  the text path on MIUI. The Background screen status line names what
  is missing and where to open it.
- Small fixes from TEST-REPORT-20261214: app-name aliases
  （备忘录→笔记， 图库/照片→相册， …) with candidates on app_not_found;
  launchable-app list cached 10 min (was ~5 s per list_apps);
  MIUI Security Center interception reported as
  `permission_intercepted` with grant guidance, main and background.
- Verified here: go vet, go test ./... incl. -race wadb keepalive test
  (heartbeat, port-loss, auto-reconnect, off stops), recovery policy
  tests, WadbRecovery JVM test (14 checks), full APK build
  (23,935,484 bytes). android-app/test.sh still fails at the
  pre-existing LocalLink JVM timeout in this environment.
- Not yet verified on device: pm grant on MIUI, adb_wifi_enabled write
  + readback, deliberate wireless-debugging off/on drill, overnight
  keepalive, notification deep link landing on the toggle.

## Stage 5 status (2026-12-14, floating capsule + live preview)

Implemented and built, awaiting on-device verification:

- Video 0 KB root cause found: the first scrcpy packet is a session
  marker (flag bit 63, carrying video size); stage 2/3 treated bit 63
  as "config" and skipped its payload, desyncing the stream at the
  first packet. Parser fixed (session/config/keyframe/PTS), unit
  tested with the exact stream shape. Static-screen-no-frames was not
  the cause.
- tsfunnel keeps a video packet ring (8 MiB / 600 packets, sequence
  numbers, last config retained). The app polls packets over the
  sealed control link (`bg_video`, ~8/s while expanded; a fresh or
  behind subscriber gets session + config + latest key frame on).
  `bg_reset_video` asks scrcpy for a fresh config/key frame on expand.
- OverlayBubble: capsule over the main screen while the background
  display runs/recovers ("后台工作中 · <app>"), draggable, tap expands
  a preview window (MediaCodec H.264 -> SurfaceView), collapse and
  close-background-display buttons, tap-to-take-over touch injection
  via scrcpy control messages with an honest MIUI-may-drop warning.
  Settings switch in the Background screen card; SYSTEM_ALERT_WINDOW
  guided from the permissions card. Overlay excluded from
  accessibility (NO_HIDE_DESCENDANTS) so agents do not read/tap it.
- Verified here: go test incl. packet parser, full APK build.
- Not yet verified on device: capsule appearance, preview decoding
  (csd-0 from config packet, surface validity timing), touch
  injection landing on MIUI background display, video_kb now nonzero.

## Stage 6 status (2026-12-14, agent event bridge)

Implemented and built, awaiting on-device verification:

- New webhook event `agent` over the existing channel (same URL,
  signing secret, target rules, pause gate; tsfunnel refuses agent
  events while paused as a second layer). Payload: type, timestamp,
  display, package, short fixed detail. No screen/notification
  content ever leaves in an agent event.
- Types: bg_display_dropped, bg_display_recovered,
  bg_display_recovery_failed (emitted by the watchdog),
  bg_takeover_needed (accessibility keyword scan every ~30 s while
  the background display runs; login/captcha/payment/password
  category only, one per app+category per 10 min), bg_task_status
  (reserved).
- Settings card "Agent 事件桥": master switch default off + per-type
  switches; webhook address stays in the Notification webhook card.
- docs/agent-events.md: event list, payload, Muse-side receiver
  example (stdlib Python, signature verify, forward to chat/QQ).
  Receiver itself is the parent agent's to run; no real address or
  secret in the repo.
- Verified here: go test incl. agent webhook body, full APK build
  (md5 22a1e0a3d46f3b4f5b68eb90770035e6, 23,935,484 bytes).
- Not yet verified on device: end-to-end delivery, takeover scan
  false-positive rate on real apps.

### Floating size pass (2026-12-14, after on-device screenshot)

User: capsule and expanded window both too big; study Mika first.
Mika numbers (read from source, design only, no code copied): ball
40dp circle / pill 40dp tall, max 60% screen width, 13.5sp text,
12dp edge margin, idle opacity 40%, edge-tucked sliver 20dp wide,
220ms snap-to-edge, 260ms morph; expanded card 322dp wide (max
screen-24dp), max height 58% of screen, radius 22dp, padding 12dp;
in-card virtual-screen mini preview 104dp wide, zoomed preview
300dp / max 72% screen width, screen radius 14dp, buttons 40dp.
Ours before: capsule wrap-content ~150dp wide; expanded preview
240dp wide x ~520dp tall plus status/hint/buttons (~620dp total).
Ours after: capsule short label ("后台 · <app>"), 12sp, max 150dp,
tighter padding, snap to nearer edge (220ms); expanded preview
184dp wide, capped at 52% screen width / 50% screen height,
one-line hint, 36dp buttons. Preview-only window, so deliberately
smaller than Mika's chat card; larger than its 104dp mini so
take-over taps stay usable. Awaiting on-device check.

### Capsule status + message to agent (2026-12-14)

User asked for Mika's expanded-card functions: see what it is doing,
and message the agent. Mika study (source read only): expanded card
shows one thing — task card = mini virtual-screen preview + step
list (latest step last, elapsed time ticking every second) or
take-over/question/result content; bottom input row is a one-line
hint until tapped (only then does the overlay become
keyboard-capable), send key on the right / IME send, unsent draft
kept across collapse; while working, the message steers the current
task (or queues as next), with a stop key beside the input.

Ours: expanded window gains a status detail (app + working/
recovering/disconnected, last journal action, run time from bg
started_at, unread count; refreshed every second while expanded)
and a message input row at the bottom. Expanded window is focusable
with SOFT_INPUT_STATE_HIDDEN + ADJUST_RESIZE (keyboard only when the
field is tapped; hidden on send/collapse; draft kept). Capsule stays
NOT_FOCUSABLE and shows an unread ✉n badge. Sent messages queue on
the phone (UserMessages, persisted, cap 50/2000 chars):
phone_status.user_messages lists unread (read does not mark),
phone_ack_messages acks by ids or all. With the event bridge on, the
same text also goes out as bg_user_message — the only agent event
allowed to carry text; tsfunnel strips message from other types.
Settings card notes the exception. Awaiting on-device check:
expanded status, typing without disturbing the main screen, send,
then agent reads via phone_status and acks.

### Overlay redo after Mika (2026-12-14, user: "copy Mika")

User feedback: ball still glaring, expanded proportions bad,
tap-to-take-over invites mis-taps, steps not shown, chat box should
sit beside the preview, not under it.

Mika metrics read from source: ball 40dp in a 56dp window
(BALL_DP=40+16 shadow room), edge margin 12dp, tucked sliver 20dp
(SLIVER_DP), snap 220ms; CapsuleFade: idle 3s -> alpha 0.4, touch
or state change wakes; card 322dp wide, max height 58% of screen
(CardDocking.SHARE=0.58), radius 22dp, padding 12dp; in-card mini
preview 104dp wide.

Ours now: collapsed = 40dp dark circle, status dot only (green
working / amber recovering), unread badge; after 3s idle fades to
40% and tucks to the edge leaving a 20dp sliver; state change
(app/unread/last action) or touch untucks and wakes; tap on sliver
only untucks, second tap expands. Expanded = 322dp card (max
screen-24dp, height min(360dp, 58% screen)), side-by-side: left
104dp preview (view-only; take-over only after tapping the 接管
button, which flips to 交还, reset on collapse), right column =
status, run time/unread, step list (journal, latest last,
auto-scroll, HH:mm:ss + tool + summary + outcome mark; journal
kept 20), message input + send, collapse / close buttons.
Awaiting on-device check.

### Overlay outside-tap collapse + glass visuals (2026-12-14)

User feedback: expanded card was modal (blank area dead, only the
collapse button worked), visuals lacked Mika's rounded/glass detail,
unread badge too loud.

Mika visuals read from source: glass = surface (dark 0x1A1A1D) at
95% alpha + 0.5dp glassEdge hairline (white 8%) + 8dp float shadow
(ambient 25% / spot 30%); no backdrop blur over other apps. Card
radius 22, preview ScreenShape radius 14 + 1dp glassEdge + black
behind; input radius 14, ink-5% fill, focused accent-50% border;
small button 32dp radius 16 semibold caption, secondary fill +
hairline, send = accent pill; badge = min 15dp accent fill with
surface ring, not red.

Ours now: expanded window is a transparent full-screen root with the
card anchored to the ball's side; tap outside collapses to the ball
(draft kept, keyboard hidden) and is consumed, so it never mis-taps
the app underneath (chosen over FLAG_NOT_TOUCH_MODAL +
ACTION_OUTSIDE, which would let that first tap through). Card,
preview, steps, input, buttons and ball restyled to the Mika glass
tokens above, with rounded outline + elevation shadow and a short
fade/grow entrance. Badge is now the small accent pill with ring.
Awaiting on-device check.

## Long-connection events (2026-12-14, user chose this over a relay)

Muse VM's Tailscale accepts no inbound connections, so the phone
cannot POST events to the agent; a 2-minute polling cron was tried
and the user rejected it. Instead: new MCP tool `phone_wait_event`
(long-poll, timeout_s default 50 max 120, since cursor, types
filter). tsfunnel keeps a bounded in-memory agent-event log (200,
seq-numbered); every agent event the app hands to /control/webhook
is logged there, and a held wait returns the moment one lands.
Design choice: the long connection respects the Agent 事件桥 master
+ per-type switches (the user's consent gate for events leaving the
app) but needs no webhook URL; with a URL set the same event is
also delivered by webhook. Pause still blocks everything. Tool
descriptions/instructions updated (wait instead of polling, ack
after acting); settings card explains no URL is needed. Muse side:
resident waiter service loops phone_wait_event, appends to
events.jsonl, existing hook wakes the chat (ack clears the badge).
Go tests cover wait/timeout/cursor/filter/gap/log-only vs webhook.
Awaiting on-device check: install, send a capsule message, chat
should receive it within seconds.

## Floating card round 2 + back-to-conversation (2026-12-14)

User: take-over is useless, remove it; redo the card closer to Mika;
add Mika's back-to-conversation with a choice of agent, since
several personal-agent products may connect (Muse, 小豆, Cue,
Today AI, OpenAI dots, Grok Bot).

- Take-over removed entirely: button, mode, preview touch listener,
  overlay sendTouch, control op bg_touch, tsfunnel injectTouch.
  Preview is view-only. (bg_takeover_needed event stays; that is
  the login/captcha alert, a different thing.)
- Card re-laid out in Mika order: title row (state dot + app/state
  14.5sp semibold, run-time sub 12sp right), mini preview 104dp
  with Mika-style "后台屏" label chip beside the step list (no box;
  done steps ink2, current step ink + bold, 13sp), full-width
  one-line input (42dp, radius 14, ink-5% fill, accent border on
  focus, circular 34dp accent send key with up arrow), bottom row
  回到对话 / 收起 / 关闭后台屏.
- Back-to-conversation: tsfunnel records MCP initialize clientInfo
  names + last-seen (clients.go, in-memory, cap 16); control op
  "clients" serves the list to the card. One client jumps straight,
  several show a chooser sheet with product names, none says so.
- AgentPresets.java is the preset table (product, clientInfo
  keywords, verified packages, sources in comments): Muse
  com.facebook.aura (observed on the Mi 10S), 小豆
  com.larus.doubaom, Cue ai.manus.agents, Today AI
  ai.today.android.app.cn / ai.today.android.app, OpenAI dots ->
  ChatGPT com.openai.chatgpt, Grok Bot -> ai.x.grok. Packages
  checked against store/APK-index listings 2026-12-14; unrecognized
  clients fall back to installed-app label matching, failures are
  reported on the card, never faked.
- go vet + go test ./... pass; APK built. Awaiting on-device check:
  card proportions, steps hierarchy, 回到对话 with Muse connected
  (should jump to the Muse app), chooser with a second client.

## Final status (2026-12-14 night, on-device verified)

Verified end to end on the user's Mi 10S (Android 13, MIUI) on
2026-12-14 evening: stage 4 keepalive/self-recovery code paths,
stage 5 floating capsule (Mika-style ball, side-by-side card, steps,
message input, tap-outside collapse), stage 6 agent event bridge,
long-connection `phone_wait_event` message delivery in seconds with
ack clearing the badge, and back-to-conversation jumping to the Muse
app. Take-over was removed at the user's request; the preview is
view-only.

Still unverified: overnight survival of the fork + background display
(check scheduled 2026-12-15 morning), reboot recovery (Wireless
debugging is off after reboot by design), deliberate
wireless-debugging off/on recovery drill, multi-agent chooser with a
second client, clientInfo names other products actually report.

Open decisions for the user: back up `android-app/debug.keystore` if
it becomes the permanent signing key (losing it forces
uninstall/reinstall + re-pairing); push the branch to the GitHub fork
(nothing pushed yet, main untouched).
