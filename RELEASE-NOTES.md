# DroidPod fork 0.7.1-fork.1

把安卓手机变成个人 agent 的 MCP 服务器，并加上隐藏后台屏：agent 在虚拟屏上
操作 App，不占用你手里的主屏。基于 HyunSeob/droidpod，路线参考 Pinky
（无线调试配对 + scrcpy 虚拟屏）和 Mika（掉线自恢复、悬浮胶囊）。

## 这版有什么

- 后台虚拟屏：屏幕工具传 `display:"background"` 在隐藏屏操作，主屏不受影响
- 悬浮球：贴边小球，点开看后台画面、操作步骤，给 agent 发消息，「回到对话」
  跳回 agent（预设 Muse、小豆、Cue、Today AI、OpenAI dots、Grok Bot）
- 长连接事件：`phone_wait_event` 挂连接等事件，悬浮窗消息秒达，不用轮询，
  不用填 webhook 地址
- 掉线自恢复：无线调试被系统关掉后自动重开、恢复后台屏和 App
- 权限清单：逐项用途说明，按钮直达系统开关
- 一键复制给 agent 的提示词：首页按钮复制完整提示词（带本机 MCP 地址），
  贴给个人 agent 就能连

## 安装（三步）

1. 下载 `droidpod-0.7.1-fork.1.apk` 安装。这是 fork 签名，与上游原版不同；
   装过原版先卸载（配对会丢，需重新配对）。
2. 打开 DroidPod，按「权限清单」逐项开好权限；「后台屏幕」卡打开开关，
   按引导开无线调试并配对一次，跑一次自检。首页出现 MCP URL 即就绪。
3. 点首页「复制给 agent 的提示词」，贴给你的个人 agent。授权时在 DroidPod
   确认页输入 6 位配对码，不要把配对码发到聊天里。

## 校验和

- 文件：`droidpod-0.7.1-fork.1.apk`（24,017,404 字节）
- MD5：`b6666c78a5912211f0ac4cd6a331fd56`
- SHA256：`976a25503ad5e7792ca484dd2a7972b4656a6a0fd6aaa2aa95ec8bef2d76d5bf`

## 已知限制

- 仅在 Mi 10S（安卓 13，MIUI）真机验过，其他机型未测
- 锁屏不能解锁；银行/支付/密码管理器等敏感 App 不碰
- 过夜保活尚未验证；重启后无线调试需靠自动重开恢复
- debug 签名分发，后续版本同签名可覆盖升级
