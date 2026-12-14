# Virtual display spike

Question: can DroidPod, an ordinary unprivileged app, create a virtual
display and run a third-party app on it, so the phone's real screen stays
free for the user?

Short answer from research: **almost certainly not without shell-level
privilege.** This branch contains a probe (`VirtualDisplaySpike.java`, run
from the settings screen) to confirm that on the actual device (Mi 10S,
Android 13 / API 33) before any larger work is planned. Nothing here has
been run on a device yet.

## What the platform allows

Creating a virtual display is easy; putting activities on it is the gated
part.

- `DisplayManager.createVirtualDisplay(...)` with
  `VIRTUAL_DISPLAY_FLAG_PRESENTATION | VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY`
  succeeds for an ordinary app, no permission or consent dialog. The result
  is a private presentation display owned by the creating app. Adding
  `VIRTUAL_DISPLAY_FLAG_PUBLIC` without `OWN_CONTENT_ONLY` makes it an
  auto-mirroring (screen-sharing) display and requires
  `CAPTURE_VIDEO_OUTPUT` / `CAPTURE_SECURE_VIDEO_OUTPUT` or a MediaProjection
  token. Source: Android API reference for `DisplayManager`
  (https://developer.android.com/reference/android/hardware/display/DisplayManager.html).
- A private display belongs to its owner: only the owner and apps already on
  it may place windows there (same source).
- Activity launches onto a non-system virtual display are restricted to
  prevent an app reading another app's sensitive content off a surface it
  controls. AOSP's activity-launch policy says apps can launch their own
  activities only on a virtual display of their creation (Android 10
  wording), system components with `INTERNAL_SYSTEM_WINDOW` can launch
  anywhere, and callers with `ACTIVITY_EMBEDDING` can launch other apps'
  activities that declare `FLAG_ALLOW_EMBEDDED`. Private-display launches
  are allowed only for the owner or activities already present.
  Source: https://source.android.com/docs/core/display/multi_display/activity-launch
  and https://source.android.com/docs/core/display/multi_display/recommended-practices
  ("if the virtual display isn't owned by the system, only activities with
  `allowEmbedded` are permitted and the caller should have the
  `ACTIVITY_EMBEDDING` permission").
- In practice it is stricter than the Android 10 wording. A probe run on a
  live Android 15 (API 35) device by the go-xrkit project found that
  launching Settings onto an app-created virtual display throws
  `SecurityException: Permission Denial: starting Intent ... with
  launchDisplayId=2`, launching the app's **own** activity is refused the
  same way, and `VIRTUAL_DISPLAY_FLAG_TRUSTED` requires the signature
  permission `ADD_TRUSTED_DISPLAY`. A `Presentation` (a dialog, not an
  activity start) on the same display works. The trusted flag is what gates
  activity launches, and an ordinary app cannot get it.
  Source: https://socket.dev/go/package/github.com/go-xrkit/android
- `ActivityManager.isActivityStartAllowedOnDisplay(context, displayId,
  intent)` (API 29+) answers the launch question without trying; the probe
  records it for both the calculator and DroidPod itself.

Whether MIUI on Android 13 behaves exactly like stock Android 15 here is
the one thing only the device can answer. That is what the probe is for.
Expectation: display creation succeeds, `start_allowed_on_display` is
false, launch is refused with `SecurityException`.

## If the launch worked: accessibility across displays

These are not the blocker. All three APIs arrived in API 30 (Android 11),
and the target phone runs API 33:

- `AccessibilityService.getWindowsOnAllDisplays()` — windows keyed by
  display id (API 30).
- `GestureDescription.Builder.setDisplayId(int)` — dispatch gestures to a
  chosen display (API 30).
- `AccessibilityService.takeScreenshot(displayId, executor, callback)` —
  already parameterized in `PhoneAccessibilityService`, currently always
  called with `Display.DEFAULT_DISPLAY` (API 30).

Node `performAction` calls act on nodes from whichever display's tree they
came from, so tree reading and clicking would mostly need display-id
plumbing, not new mechanisms. Input focus and the IME on a virtual display
are untested and would be the next unknowns.

## If the launch is refused: shell privilege

The known way to run apps on a virtual display without root is to borrow
the `shell` identity, which is how scrcpy's `--new-display` works: its
server runs via `app_process` as shell, creates a public virtual display
with hidden-API flags, launches apps onto it, and injects input with a
display id. Shell holds the permissions an app lacks.

Options, in order of invasiveness:

1. **scrcpy from the laptop** (no DroidPod change): `scrcpy
   --new-display=1080x2340 --start-app=<package>` over USB or wireless
   debugging. Proven mechanism, but the laptop must be awake and connected,
   and control is a desktop window, not MCP tools. Good for verifying the
   concept on this phone before building anything.
2. **Shizuku**: a separate app the user starts once per boot (via wireless
   debugging pairing on Android 11+, no PC needed after setup) that lends
   shell-identity binder calls to apps that ask. DroidPod could then create
   the virtual display and launch apps through Shizuku's privileged
   process. Costs: a second app to install and keep alive, a pairing step
   after every reboot, MIUI may kill it in the background, and it breaks
   this project's stated "No PC / No Root / No Shizuku, one APK" design
   goal (see AGENTS.md) — a fork decision, not an upstreamable change.
3. **Wireless debugging directly**: DroidPod speaks the ADB protocol itself
   after a one-time pairing, like Shizuku does internally. No second app,
   but a large amount of protocol and key-management code to own, and the
   same per-reboot re-pairing problem.

Any of these also changes the security story: shell identity can do far
more than create displays, so the fork would need to keep that capability
behind the same OAuth pairing and Sensitive App Guard rules, and never
expose a general shell.

## What is in this branch

- `android-app/src/me/hyunseob/droidpod/VirtualDisplaySpike.java` — the
  probe. Tries three flag combinations, records creation result, display
  flags, `isActivityStartAllowedOnDisplay` for the calculator and for
  DroidPod, the launch outcome and exception, and what the accessibility
  service sees on that display. Writes `vd-spike-result.json` to the app's
  files dir and logs under tag `DroidPodVdSpike`. It only ever targets the
  virtual display it created, so the user's screen is untouched either way.
- `MainActivity.java` — a "Virtual display spike" card in Settings with a
  Run button and the result summary.
- `RpcDispatcher.java` — a `vd_spike` action. The Go side does not forward
  it, so it is not reachable as an MCP tool; it exists so wiring it up
  later is one step.

## Build status

Not built. The machine this was written on has no JDK, no Android SDK and
no Go toolchain, so neither `./android-app/build.sh` nor the test scripts
could run. The Java was reviewed by hand against the APIs above; expect
possible compile fixes on first build. Building needs: JDK 17+, Android
SDK (platform + build-tools with aapt2/d8/zipalign/apksigner), and Go for
`tsfunnel/libtsfunnel.so` (arm64), per AGENTS.md. A debug-signed build
installs over the existing app only if the existing install was also
debug-signed with the same key; otherwise it must be uninstalled first,
which loses the pairing and Tailscale node identity. Check before
installing.

## Tomorrow's device test

1. Build the APK (laptop or any machine with the toolchain above).
2. Decide the install route given the signing-key note above; re-pairing
   is a few minutes if a reinstall is needed.
3. On the phone: DroidPod → Settings → "Run spike". Read the summary.
4. Report the verdict line and any exception text. That decides between
   "plumbing work in the fork" and "shell-privilege architecture".

## 真机结果（2026-12-14 17:18，Mi 10S / Android 13 / MIUI，用户实测截图）

Fork APK 装机成功，System checks 5/5 ready。Run spike 结果与预期一致：
- public_presentation_own_content：display 2 建成，start_allowed=false，启动计算器被拒 SecurityException Permission Denial (launchDisplayId=2)。
- private_presentation_own_content：display 3 建成，同样被拒。
- public_presentation：建屏即失败，Requires CAPTURE_VIDEO_OUTPUT / MediaProjection token。

结论：MIUI 无例外，普通 App 路线确认走不通，必须走 Pinky 的无线调试 shell 权限路线（见 PINKY-PLAN.md）。原版已卸载，fork 版 debug 签名装机，旧配对与 Tailscale 身份已丢，需重新配对。
