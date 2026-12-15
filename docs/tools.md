[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# MCP tools

15 tools. Results are compact text: a one-line JSON verdict, then (for anything that shows the screen) one
line per node. `phone_screenshot` is the exception: it returns a standard MCP `image` content block
(base64 JPEG by default) first, then a one-line JSON meta block; clients that only render text will
see just the dimensions, so image-capable clients should read the image block.

| Tool | What it does |
| --- | --- |
| `phone_status` | Screen / lock / keyboard state, `screen_size`, `foreground_package`, top windows, service health (`battery_optimization_ignored`, `post_notifications_granted`, `issues[]` when setup needs attention), `sensitive_app_active`, `screen_lease`, `background_display`, `last_actions` (the 5 most recent inputs with their outcome), and unread `user_messages` from the floating capsule |
| `phone_get_tree` | One display's current screen as a compact tree (`format: "json"` for one object per node). `only_interactive`, `max_nodes`, `display` |
| `phone_screenshot` | Visual fallback for canvases, WebViews, images and no-node apps: a standard MCP image content block (JPEG ~720px wide by default, a few hundred KB; `max_width`/`quality`/`format:"png"` adjustable) plus dimensions, `display_id`, `foreground_package` as text and `structuredContent`. Android 11+. `display` |
| `phone_wait` | Wait up to 10 s for `text`, `text_gone` (optional `exact: true`) and/or `package` on one display, then return the screen. Use instead of polling. `display` |
| `phone_click` | Click by `node_id`, `text`, `res_id`, or `x`/`y` (`coord_space: "screenshot"` for image pixels); `long_click`, `display`. Never delivered twice |
| `phone_type` | Set the text of the focused field or of `node_id` (any Unicode); `append`, `submit` (the field's IME action), `display` |
| `phone_scroll` | Scroll by `direction`, keep going `until_text` is visible (optional `exact: true`), or swipe between coordinates. `display` |
| `phone_global_action` | Main display only: `back`, `home`, `recents`, `notifications`, `wake`, `unlock` (auto-unlock with the PIN stored in settings; opt-in, default off) |
| `phone_list_apps` | Installed launchable apps, optionally filtered by `query` (10-minute cache; aliases such as 备忘录/`notes` resolve to the phone's label) |
| `phone_open_app` | Launch by package or display name; `launched` reports whether it reached the foreground of the chosen display. `display` |
| `phone_open_url` | Main display only: open an `http(s)` URL (app schemes need `allow_deep_link: true`; `intent:`, `file:`, `content:` are refused) |
| `phone_notifications` | Notifications captured in real time, screen on or off; `package_filter`, `only_replyable`; replyable ones carry a `reply_key` |
| `phone_reply_notification` | Answer through a notification's inline reply without opening the app; `operation_id`, `allow_duplicate` |
| `phone_ack_messages` | Mark capsule `user_messages` read after acting on them (`ids`, or omit to ack all); clears the unread badge |
| `phone_wait_event` | Long-poll agent events instead of polling `phone_status`: hold the call open, loop with `since=cursor` |

## The `display` parameter: background first

Seven tools accept `display`: `phone_get_tree`, `phone_screenshot`, `phone_click`, `phone_type`,
`phone_scroll`, `phone_wait` and `phone_open_app`.

- `display: "background"` is the hidden virtual display (Background screen in DroidPod settings). The app
  runs there while the main screen stays the user's, so agents should prefer it for screen work and use
  the main screen only when the task must happen there. Agents never open or close it themselves: the
  opening mode in settings (`phone_status.background_display.bg_mode`) governs its lifecycle —
  `ondemand` (default) opens on the first background operation, closes by itself after 2 minutes
  without one (a `bg_task_status` event with an `idle_timeout` detail), and reopens on the next;
  `resident` stays open and reopens itself after a drop; `off` refuses background operations until
  the user changes the mode. No settings self-check tap is needed after a restart: the app pushes
  the start parameters to the server on every start. `phone_status.background_display` also reports
  `running`, `display_id`, the package
  last started there, `enabled`/`paired`/`shell_status`, and the shell backend: `shell_backend`
  (`shizuku` preferred, `wadb` = wireless-debugging fallback) with `shizuku_state`
  (`not_installed`/`inactive`/`unauthorized`/`ready`).
- `display: "main"` (the default) is the phone's own screen.
- `phone_global_action` and `phone_open_url` are main-only: passing `display: "background"` to them (or to
  any other tool without the parameter) returns `not_sent` / `unsupported_display_action`. To browse in
  the background, open the browser with `phone_open_app` + `display: "background"` and navigate there.
- If the background display cannot be opened, the call fails with `background_display_unavailable` and
  nothing ran there. The fix is on the phone (Background screen switch on; shell from Shizuku — install
  Shizuku, activate it once through wireless debugging, authorize DroidPod, after which wireless
  debugging can stay off — or from wireless debugging on and paired as fallback; opening mode not
  `off`); agents should ask the user rather than silently taking over the main screen. After a reboot
  Shizuku needs one re-activation; `shizuku_state: inactive` says so.
- Main-screen interference guard (fork.10): single-task apps (WeChat is the observed case) have one
  task that moves between displays. If the user is actively using the same app on the main screen
  (screen on, unlocked, that app in the foreground), background operations in it — including
  `phone_open_app`, which would pull the task away from the user — are refused with
  `app_in_use_on_main`. Wait until the user leaves the app or switch tasks; never fight the user
  for one app. If the background display or its window disappears mid-work (idle close, drop, task
  moved), the action aborts with `background_display_gone` instead of landing on whatever window
  the task migrated to.
- `node_id`s and screenshot coordinates belong to the display they came from. A `node_id` is valid only
  for the latest tree **of that display**; an older or cross-display id fails with `stale_node` plus a
  fresh tree.

## Long connection and capsule messages

`phone_wait_event` replaces polling. Hold the call open (default 50 s, max 120 s); it returns the moment
an event lands, with `events[]`, `cursor`, `timed_out` and `waited_ms`. Loop by calling again with
`since=cursor`; on `timed_out` with no events, just call again. `since=0` replays the kept backlog, and
`types` filters which events are returned (the cursor still advances past filtered-out events). A held
wait does not block other tools. Events flow only while the Agent event bridge switch is on in the phone
settings; no webhook URL is needed for this tool.

| Event | Meaning | What the agent should do |
| --- | --- | --- |
| `bg_user_message` | The person typed a message for the agent in the floating capsule; carries `message` | Act on it, then ack with `phone_ack_messages` |
| `bg_display_dropped` | The background display / shell backend dropped | Wait for recovery or check `phone_status.background_display` |
| `bg_display_recovered` | Shell backend back (Shizuku ready or wireless debugging reconnected); background display reopening | Re-read the background screen before acting (`node_id`s from before are stale) |
| `bg_display_recovery_failed` | Auto-recovery was refused/timed out, or Shizuku needs re-activation | Ask the user to re-activate Shizuku, or re-enable wireless debugging |
| `bg_takeover_needed` | Background app shows a login / captcha / payment / password screen | Ask the user to take over; do not enter credentials or solve captchas |
| `bg_task_status` | The user stopped the background task from the floating card, or the ondemand display idle-closed (`idle_timeout` detail) | Stopped by user: stop working on it. Idle timeout: nothing to do; the next background operation reopens the display |

`gap: true` means events were missed (log overflow or server restart): resync `user_messages` via
`phone_status`, then continue from `cursor`. Unread capsule messages also appear in
`phone_status.user_messages` (oldest first); reading status does not mark them read.
`phone_ack_messages` with `ids` acks only those, without `ids` acks all unread, and returns the `acked`
count plus the remaining unread messages. Ack only messages that have actually been handled.

## The outcome contract

Every tool that changes something on the phone returns one of three outcomes:

| `outcome` | Meaning | What the agent should do |
| --- | --- | --- |
| `sent` | Delivered exactly once | Continue; the settled screen is attached |
| `not_sent` | Rejected before anything reached the phone; comes with `error_code` and `hint` | Fix the cause, then retry safely |
| `unknown` | May have been delivered (cancelled gesture, slow app, lost connection) | Inspect the screen or `phone_status.last_actions` first. Never resend blindly |

Only one input runs at a time; a concurrent one gets `not_sent` / `busy` at once instead of queueing behind it.

## The screen tree

```
screen: package=com.android.settings screen_on=true is_locked=false ime_visible=false truncated=false nodes=12
windows: system com.android.systemui [0,0,1080,91] | app com.android.settings "Settings" [0,0,1080,2400] active
[7001] LinearLayout "Search settings" #search_action_bar click [41,112,1039,297]
[7002] ScrollView #main_content_scrollable_container scroll [0,318,1080,2318]
[7004] LinearLayout "Network & internet | Mobile, Wi-Fi, hotspot" click [0,568,1080,766]
```

- One line per node: `[node_id] Class "text" desc="…" hint="…" #res_id flags [left,top,right,bottom]`.
  Labels inside a clickable row are folded into the row (`a | b`).
- `phone_click`, `phone_type`, `phone_scroll`, `phone_open_app`, `phone_open_url` and `phone_global_action`
  wait for the screen to settle and return the new tree with `window_changed` / `app_changed`
  (`return_tree: false` skips both), so there is no need to call `phone_get_tree` after them.
- A `node_id` embeds the generation of the tree it came from and is valid only for the latest tree of its
  display. An older id, an id from the other display, a node that left the active window, or a recycled
  list row fails with `not_sent` / `stale_node` plus a fresh tree.
- Hint text is reported as `hint`, never as content.
- If an allowed input lands in a protected app (a tap on its launcher icon, a link), the input is still
  `sent`, but the screen comes back empty with `error=blocked_app`.

## Safety behaviors and main error codes

- **Click:** several distinct targets for one `text` → `ambiguous_selector` with `candidates[]` instead of
  a guess. A coordinate tap under a heads-up notification, the status bar or another overlay → `obscured`.
  Locked phone → `device_locked`; no tool can unlock the phone, and `wake` only turns the screen on.
- **Type:** only the focused field or an explicit `node_id`; otherwise `no_focused_field` with candidates.
  Existing text is replaced and returned as `value_before`. `submit` runs only a real IME action; a
  multiline chat box answers `submit_sent: false`, `submit_reason: "no_ime_action"` rather than inserting a
  newline, so the agent clicks the app's send button instead.
- **Open app:** name resolution never guesses. Several matches → `ambiguous_app` with
  `candidates[].package`; no match → `app_not_found`, with the closest `candidates[]` when any exist (then
  check `phone_list_apps`). Common aliases resolve to the phone's actual label (备忘录/`notes` → 笔记,
  `gallery` → 相册, `settings` → 设置). The app list behind this is cached for 10 minutes; a failed lookup
  forces one refresh, so a just-installed app is found on retry. If a MIUI permission prompt intercepts
  the launch, `launched: false` comes with `permission_intercepted`: the user opens the app once on the
  main screen and grants the permission, then the agent retries.
- **Notification reply:** the `reply_key` is bound to the conversation and re-checked against the live
  notification before sending (`notification_changed` / `notification_gone`). The same message to the same
  conversation within 60 s is refused (`duplicate_suspected`) unless `allow_duplicate`; `operation_id`
  makes retries idempotent, belongs to the client that chose it and stands for one message (another
  message under the same id is refused with `operation_id_conflict`); `app_acknowledged` says whether the app updated its notification within 2 s.
- **Protections:** `blocked_app` and `blocked_notification` (Sensitive App Guard, on the main and the
  background display alike), `protected_ui` (DroidPod's own screen) and, over
  HTTP, `503 server_paused` are refusals by design. Each `hint` says how to move on; none of them can be
  switched off through MCP, and agents must not try another capture or input method to bypass them.

## Human-like input and auto-unlock (fork)

Input is shaped on the phone to look less mechanical (settings card
「拟人优化与自动解锁」: off / light / standard, default standard): tap points
randomized inside the element, press times 60-160 ms, curved eased swipes with
jittered endpoints, irregular pauses between actions (300-1200 ms standard,
occasional longer think-pause), progressive chunked typing, and a per-app rate
guard that slows actions past 40/minute in one app (`phone_status.rate_guard`
reports it; `phone_status.humanize_level` shows the level). Agents should not
add their own fixed delays on top.

Honest limits: this cannot hide that an accessibility service is enabled
(apps can enumerate it) or that the background display is virtual (apps can
check which display they are on). It only removes the mechanical timing and
geometry fingerprints.

Auto-unlock is opt-in and off by default. The user stores the lock PIN in
settings; it is Keystore-encrypted, never logged or returned to agents, and
wiped after three failed unlocks or when the switch is turned off.
`phone_global_action` `unlock` wakes the phone, swipes up and taps the
keypad / fills the password field. `auto_unlock_off` means only the user can
unlock; `unlock_failed` must not be retried in a loop. Treat it as a
spare-phone feature: a lost phone with auto-unlock on has effectively no lock.

## No-node apps (WeChat and friends)

Some apps expose no accessibility nodes at all (WeChat's main window is one full-screen
container). That is the app, not a broken channel: use the visual path end to end —
`phone_screenshot` to see the screen, `phone_click` with `coord_space:"screenshot"` to tap
what you see, click the input field first and `phone_type` (clipboard paste on the background
display), then screenshot again to verify the recipient and the typed text before tapping send.
Never tap coordinates blind from memory, and never fall back to the main screen because the
tree is empty.

## Text input without an IME (background display)

Some apps (WeChat is the known case) expose an empty accessibility tree
on the background display, so `phone_type` has no node for
`ACTION_SET_TEXT`. The fallback chain on the background display is:

1. `ACTION_SET_TEXT` on the focused/`node_id` field (humanized chunks).
2. Accessibility input-connection commit (main display only in practice).
3. **Clipboard paste** (`method:"clipboard_paste"`): the scrcpy server,
   running as shell, sets the device clipboard and injects Ctrl+V into
   the focused editor on the virtual display, chunk by chunk. Replace
   mode sends Ctrl+A first. `value_matches` is null because the field
   cannot be read back on this path; click the field first so focus is
   right, and verify with `phone_screenshot`. Since fork.9 the pacing
   is loss-averse: chunks are 3-6 grapheme clusters (more for long
   text, one paste for short text; never split inside a combining
   sequence, ZWJ emoji, flag or CRLF), the clipboard write and the
   Ctrl+V are separate steps with a settle between them, and at least
   240ms passes after each paste before the clipboard is overwritten
   again — the editor reads the clipboard when it handles Ctrl+V, so
   overwriting it sooner loses whole chunks. The pasted bytes are
   exactly the requested text; spacing inserted between Chinese and
   Latin characters, or fullwidth punctuation shown halfwidth in a
   sent message, is the app's own rendering/normalisation after the
   paste, not something this path does.

Why this one: it carries any Unicode (Chinese included), needs no IME
switch, and never touches the main display's input method. The side
effect is the shared device clipboard ends up holding the last pasted
chunk.

Rejected alternatives:

- Shell `input text` / `cmd input`: key-event based, effectively
  ASCII-only; Chinese does not survive it.
- An ADB keyboard IME: switching the default IME is global per user,
  so it hijacks typing on the main screen too.
- A bundled IME only for the background display: Android 13 selects
  one IME per user; `display_ime_policy=local` only decides which
  display the IME window shows on, not which IME is selected. A
  per-display IME selection is not available to us.
- scrcpy UHID virtual keyboard: HID keys are ASCII; Chinese would
  still need clipboard paste, so it adds nothing over step 3.
- App-side clipboard + accessibility paste action: background apps
  cannot reliably set the clipboard, and with an empty tree there is
  no node to paste into. The shell-side scrcpy route avoids both.
