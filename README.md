<p align="center">
  <img src="docs/assets/droidpod-icon.png" width="96" alt="DroidPod app icon">
</p>

<h1 align="center">DroidPod</h1>

<p align="center"><strong>Give your AI agent a real phone.</strong><br>One APK. No PC. No root.</p>

<p align="center">
  <a href="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml"><img src="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://github.com/HyunSeob/droidpod/releases"><img src="https://img.shields.io/github/v/release/HyunSeob/droidpod?sort=semver" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20%C2%B7%20arm64-3DDC84" alt="Android 9+ arm64">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
</p>

Turn a spare Android phone into a remote MCP server. Your agent can open native apps,
read the screen and reply to notifications.

## This fork

This is a fork of [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) (upstream
README below, badges and release links point upstream). It adds a hidden background
screen so the agent can work without taking over the phone in your hand:

- **Background virtual display.** Screen tools accept `display:"background"` and run
  the app on a hidden virtual display; the main screen stays yours. Setup follows
  [Pinky](https://github.com/DIYgod/pinky)'s route: shell privileges start a scrcpy
  server that creates the display. Since fork.7 the shell backend prefers
  [Shizuku](https://shizuku.rikka.app/): install Shizuku, activate it once through
  Wireless debugging, authorize DroidPod, and after that Wireless debugging can stay
  off — no adb connection to keep alive, no system dialog when it drops, and the
  watchdog never re-enables it behind your back. A reboot needs one Shizuku
  re-activation. When Shizuku is not ready the app falls back to pairing with the
  phone's own Wireless debugging (the original route): Android turns that off on
  reboot/Wi-Fi change, so the app re-enables it itself after a one-time
  `WRITE_SECURE_SETTINGS` grant (the approach Mika uses; revocable in settings) and
  recovers the display and app after a drop. This deliberately departs from
  upstream's "no computer, no extra setup" goal. Since fork.8 the display's opening
  mode is a settings choice — resident (stays open, self-recovers), on-demand
  (default: opens on the first background operation, closes after 2 idle minutes,
  reopens on the next) or off (background operations refused) — and the app hands
  the server its start parameters on every start, so no settings self-check tap is
  needed after a restart. The Background screen master switch remains the shell
  authorization gate under all three modes; pause and Revoke All stop everything.
- **Floating capsule.** A small edge-tucked ball on the main screen shows background
  work; expanding it shows the live background preview, recent agent steps, a message
  box to the agent, and a back-to-conversation picker (presets for Muse, 小豆, Cue,
  Today AI, OpenAI dots, Grok Bot). Design follows Mika's capsule.
- **Long-connection events.** `phone_wait_event` lets the agent hold a call open and
  receive capsule messages and background-display lifecycle events the moment they
  land, instead of polling. No webhook URL is needed for this; the webhook remains
  available as a second delivery path (see [docs/agent-events.md](docs/agent-events.md)).
- **Permissions card.** Settings lists every permission with its purpose and a button
  that deep-links straight to that system switch.
- **Human-like input.** Taps land at randomized points with varied press times,
  swipes follow eased curves, actions are paced with irregular pauses, typing is
  progressive, and a per-app rate guard slows bursts down (settings: off/light/
  standard, default standard). This makes input look less mechanical; it cannot
  hide that an accessibility service is running or that the background display
  is virtual.
- **Auto-unlock (opt-in, default off).** Store the lock PIN in settings
  (Keystore-encrypted, never returned to agents) and `phone_global_action`
  `unlock` wakes the phone and enters it. Three failures wipe the PIN.
  Spare-phone feature: a lost phone with this on has effectively no lock.

Verified on a Mi 10S (Android 13, MIUI) on 2026-12-14: background display, capsule,
back-to-conversation and long-connection message delivery end to end. Overnight
survival is not yet verified. Builds are debug-signed; losing the signing key means
uninstall/reinstall and re-pairing, so keep `android-app/debug.keystore` backed up
(it is git-ignored and never committed).

To enable the background screen: finish the normal pairing below, then in DroidPod
settings open the Background screen card and turn it on. Preferred path: install
Shizuku, enable Developer options → Wireless debugging, activate Shizuku with it
once, tap "请求 Shizuku 授权" in the card and allow DroidPod, then turn Wireless
debugging back off. Fallback path: follow the deep links to Wireless debugging
and enter the pairing code once. After that, agents can open apps with
`display:"background"` — the display opens by itself (on-demand by default;
resident/off are in the same card), and the self-check button is only an
optional verification.

## 三步上手（普通用户）

1. **装 APK**：从本仓库 Release 下载 `droidpod-0.7.1-fork.2.apk` 安装。
   这是 fork 的签名，和上游原版不同；装过原版的先卸载原版再装（配对会丢，需重新配对）。
2. **开权限、配对**：打开 DroidPod，按「权限清单」逐项点按钮直达系统开关开好
   （无障碍、通知读取、电池优化豁免、悬浮窗、通知权限）；再到「后台屏幕」卡
   打开开关。推荐走 Shizuku：装 Shizuku，开开发者选项 → 无线调试，在 Shizuku 里
   用无线调试激活一次，点卡里「请求 Shizuku 授权」允许 DroidPod，
   之后关掉无线调试也不弹窗（重启后重新激活一次即可）。没装 Shizuku 就按引导
   输入无线调试配对码配对一次，自动回退这条通道。不用点自检才能用（自检只是
   可选验证）：开启模式默认「需要时启动」，agent 第一次后台操作自动开屏，
   2 分钟没操作自动关；也可改「常驻」保持开启或「关闭」拒绝后台操作。
   首页出现 MCP URL 和 6 位配对码即就绪。
3. **复制提示词贴给 agent**：点首页「复制给 agent 的提示词」，贴给 Muse、
   小豆、Cue、Today AI 等个人 agent。提示词里带本机 MCP 地址和全部使用约定，
   agent 会自己连上；授权时在 DroidPod 确认页输入配对码，不要把配对码发到聊天里。

悬浮球：后台工作时主屏贴边小球，点开看后台画面、操作步骤，给 agent 发消息，
或点「回到对话」跳回 agent。提示词模板见
[docs/agent-setup-prompt.md](docs/agent-setup-prompt.md)。

已知限制：仅在 Mi 10S（安卓 13，MIUI）真机验过，其他机型未测；锁屏解锁需在设置里
开启自动解锁并存 PIN（默认关）；银行/支付/密码管理器等敏感 App 不碰；过夜保活尚未验证；
拟人优化藏不住无障碍服务存在和虚拟屏标志。

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/install.html"><strong>Install &amp; connect</strong></a> ·
  <a href="https://hyunseob.github.io/droidpod/?scene=apps#stage">Explore all three demos</a> ·
  <a href="#documentation">Documentation</a>
</p>

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/?scene=apps#stage"><img src="docs/assets/booking-demo.gif" width="704" alt="Simulated demo of an agent finding a dinner reservation and sharing the time, address and map in a WhatsApp family chat"></a><br>
  <em>Simulated demo · An agent finds a dinner reservation and shares it in a WhatsApp family chat.</em>
</p>

## What can it do?

Try these prompts with a paired agent. The examples depend on the apps and accounts on your phone.

| Ask your agent | What happens on Android |
| --- | --- |
| “What did I miss while I was away?” | The agent reads recent notifications and summarizes them. |
| “Reply to Mina that I’ll be ten minutes late.” | It uses the notification’s inline reply if the app offers one. |
| “Find tonight’s reservation and send the address to Family.” | It reads the booking, switches to the chat app and sends the details. |
| “Compare the two coupons and show me the total before I order.” | It checks the cart and reports the discounted price. |
| “Which calendar apps are installed?” | It searches the list of launchable apps without opening them. |

For event-driven workflows, a [notification webhook](docs/webhook.md) can forward new alerts
from selected apps to your own endpoint.

## Why DroidPod?

DroidPod runs the MCP server on the phone itself. You can leave the phone on Wi-Fi
and turn off your computer.

| | Desktop agent using ADB over USB | DroidPod |
| --- | --- | --- |
| Where the phone connection runs | On a connected computer | Inside the Android app |
| Setup on the phone | Enable USB debugging and authorize the computer | Grant Accessibility and notification access |
| How the agent connects | Through the computer’s ADB tools | Over HTTPS with MCP and OAuth |
| How to stop access | Disconnect USB or revoke debugging authorization | Tap **Pause** or **Revoke All** |

## Quick start

Use a **spare arm64 phone running Android 9 or newer**, a [Tailscale account](https://tailscale.com)
and a client that supports remote MCP over Streamable HTTP with OAuth.

> **Early release.** So far, device testing covers one POCO X3 Pro running Android 17.
> Review [what an agent can access](#security-and-privacy) before pairing.

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/install.html"><img src="docs/assets/install-qr.png" width="164" alt="Scan on Android to install DroidPod"></a><br>
  <strong>Scan on Android to install</strong> · <a href="https://github.com/HyunSeob/droidpod/releases/latest">GitHub Releases</a>
</p>

1. **Install the APK.** Scan the QR code or open [Install & connect](https://hyunseob.github.io/droidpod/install.html)
   on the phone. You can also [download the APK and checksums](https://github.com/HyunSeob/droidpod/releases/latest).
2. **Complete the in-app checks.** Allow notifications, Accessibility and notification access,
   then exempt DroidPod from battery optimization. On Android 13+, you may need
   **App info → ⋮ → Allow restricted settings** first.
3. **Sign in to Tailscale.** Enable MagicDNS and HTTPS certificates. For a cloud connector,
   also enable **Public Funnel** in your tailnet policy. If the client runs inside your tailnet,
   choose **Tailnet Only** to keep the endpoint private. Wait for **LIVE**.
4. **Pair your agent.** Add the phone’s **MCP URL** to your client as a remote connector.
   Review the requested permissions and enter the six-digit code only on the DroidPod
   consent page at the same HTTPS host as the MCP URL. **Never paste the pairing code into chat.**
5. **Check the connection.** Ask the agent to call `phone_status`. If you granted control,
   unlock the phone and try the following prompt.

> Open Calculator on my phone, calculate 123 × 456 and read back the result.

You should see **56,088**. For Tailscale policy examples, client-specific instructions
and help with blocked callbacks, see the [full setup guide](docs/setup.md).

<details>
<summary>Have your agent walk you through setup</summary>

Paste this into a chat that can read [the agent setup guide](docs/agent-setup.md).

```text
Read https://raw.githubusercontent.com/HyunSeob/droidpod/main/docs/agent-setup.md and guide me through DroidPod setup one step at a time. I’ll enter the pairing code only on the consent page. Verify the connection with phone_status.
```

</details>

**Already connected?** Install the optional [DroidPod skill](SKILL.md) in your agent’s skills directory as `droidpod/SKILL.md` for screen navigation, inline replies and recovery from interrupted actions.

## Screenshots

<p align="center">
  <img src="docs/screenshots/droidpod-live.png" width="240" alt="DroidPod Home: Live status banner, Pause control, 6-digit pairing code, Device and Tailnet labels, MCP URL, prompt buttons, connected clients, Sensitive App Guard and Control indicator">
  &nbsp;&nbsp;
  <img src="docs/screenshots/droidpod-settings.png" width="240" alt="DroidPod Settings: Public Funnel vs Tailnet Only switch, Tailscale hostname, and Notification webhook configuration">
  &nbsp;&nbsp;
  <img src="docs/screenshots/oauth-consent.png" width="240" alt="Browser OAuth consent page asking for the 6-digit pairing code">
</p>

## How it works

```text
Remote MCP client
       │  HTTPS · OAuth 2.0
       ▼
Public Funnel or Tailnet Only
       │
       ▼
Android phone
  ├── Embedded Go server     Tailscale, TLS, OAuth and MCP
  └── Android services       Screen reading, taps, typing and notifications
```

TLS terminates on the phone. The embedded server passes requests to Android over an
authenticated, encrypted local connection. The agent normally reads a compact text tree
and can request a screenshot when it needs visual context.

[See the architecture and build instructions](docs/development.md)

## Security and privacy

- **Use a dedicated phone.** An agent with control access can read messages, operate apps
  and send replies. Keep only accounts you are willing to share with the agent on that device.
  Text in apps and notifications can also mislead an agent.
- **Check the consent page.** Read-only access includes screens and notifications.
  Control access also allows actions such as tapping, typing and sending messages.
- **Choose who can connect.** Public Funnel is the default and exposes the endpoint to the
  internet. Tailnet Only limits connections to your tailnet. Both require OAuth for MCP access.
- **Stop access from the phone.** **Pause** blocks requests across restarts.
  **Revoke All** removes paired clients and invalidates their tokens.
- **Know the guard’s limits.** Sensitive App Guard blocks known banking, authentication
  and password manager apps by default. It cannot identify a banking website in a browser.
- **Webhooks are optional.** Enabling one sends notification content to the destination you configure.

## Documentation

| Guide | Contents |
| --- | --- |
| [Setup and troubleshooting](docs/setup.md) | Permissions, Tailscale policy, client setup and Device Flow |
| [MCP tools](docs/tools.md) | All 15 tools, screen trees, action results and safety checks |
| [Notification webhook](docs/webhook.md) | App filters, payloads and signature verification |
| [Security and privacy](docs/security.md) | OAuth scopes, pairing, token lifetime and data protection |
| [Development](docs/development.md) | Architecture, tests, APK builds, signing and releases |
| [Agent setup guide](docs/agent-setup.md) | Walk a user through pairing and verify the connection |
| [DroidPod skill](SKILL.md) | Operate a connected phone, verify results and recover from errors |

## Known limitations

- DroidPod cannot unlock your phone unless you enable auto-unlock in settings
  (fork, opt-in) and store the lock PIN there. Waking the display depends on the device.
- Screenshots require Android 11 or newer. Android versions below 17 are untested.
- Some manufacturers restrict background services even after battery optimization is disabled.
- Webhook deliveries are not retried.
- Fork: the background display needs Wireless debugging paired once; Android turns it off on reboot or Wi-Fi change and the app re-enables it only if the auto-reenable grant is still in place. Overnight survival on MIUI is not yet verified.

See [tested devices](docs/setup.md#tested-on) and [other limitations](docs/setup.md#known-limitations).

## Contributing

Reports from other phones are especially useful. [Open an issue](https://github.com/HyunSeob/droidpod/issues)
with the device model, Android version, network mode and steps to reproduce the problem.
Remove pairing codes, tokens and private notification content before sharing logs or screenshots.

Please report vulnerabilities through a private GitHub security advisory, as described in [SECURITY.md](SECURITY.md).

MCP Registry: `io.github.HyunSeob/droidpod`

[![HyunSeob/droidpod MCP server](https://glama.ai/mcp/servers/HyunSeob/droidpod/badges/score.svg)](https://glama.ai/mcp/servers/HyunSeob/droidpod)

## License

[MIT](LICENSE) © 2026 HyunSeob. Fork additions that come from Pinky (Apache-2.0) and the bundled scrcpy server keep their own licenses; see [NOTICE](NOTICE).

DroidPod embeds [Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause). It is not affiliated
with or endorsed by Tailscale Inc., Anthropic, OpenAI, Meta, xAI or Kakao. Product names mentioned in this
repository are trademarks of their respective owners.
