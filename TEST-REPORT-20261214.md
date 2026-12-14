# DroidPod fork 后台屏应用兼容性测试报告（2026-12-14 晚）

设备 Mi 10S / Android 13 / MIUI，后台屏 display 6，batch 模式连发。全部操作带 display:"background"，未动主屏。

## 结果总览

| 项 | 结果 | 耗时 | 界面树 | 备注 |
|---|---|---|---|---|
| phone_status | 成功 | 4.4s（init 3.6s） | — | bg display 6 running、paired、shell connected，计算器在后台屏 |
| 打开设置 com.android.settings | 成功 | 10.4s | 17 节点，ime=false | 落屏正常 |
| 打开时钟 com.android.deskclock | 成功 | 3.0s | 24 节点，ime=false | 落屏正常 |
| 打开「备忘录」 | 失败 app_not_found | 0.6s | — | 本机应用名是「笔记」com.miui.notes，名称解析无别名/模糊匹配 |
| 打开相册 com.miui.gallery | 失败 launched=false | 11.6s | 前台变成 com.miui.securitycenter，4 节点 | 疑似安全中心权限弹窗拦截，未落到相册 |
| phone_list_apps ×9 查询 | 成功 | 每查 3.8–5.6s | — | 笔记/文件管理/浏览器/应用商店/闲鱼/微信/QQ 包名均确认；慢 |
| 打开笔记/文件管理/浏览器/应用商店 | 全部失败 background_display_unavailable | 1.4–4.7s | — | 错误：push scrcpy jar: wadb: turn on Wireless debugging |
| 闲鱼/微信/QQ 只读、QQ 我的电脑发消息、备忘录打字、设置滑动、后台截图、快速切换计时 | 未测 | — | — | 后台屏掉线后无法继续 |

## 关键事件：无线调试掉线（最重要）

测试中途无线调试端口消失：phone_status 显示 shell_status=no_port、running=false、error="push scrcpy jar: wadb: turn on Wireless debugging"。20 秒后复查仍未恢复。原因未确认（MIUI 自动关闭无线调试、网络变化或用户手动关闭均有可能），但暴露三个问题：

1. 后台屏随无线调试关闭直接死亡，正在跑的 App 会话丢失。
2. 系统不能自恢复：端口回来之前所有后台操作只报错，不排队、不重试、不通知用户。
3. 错误提示只出现在工具返回值里，用户在手机上看不到发生了什么。

## 其他观察

- 视频流 0 KB 在阶段 2/3 截图中持续出现，本轮未复测；无障碍树能读时视频流是否出帧不影响操作，但悬浮预览（阶段 5）依赖它，需单独查。
- 已打开的设置/时钟界面树完整，ime_visible=false，键盘未抢主屏。
- 敏感应用保护未误伤设置/时钟；相册被安全中心拦截与敏感保护无关，是 MIUI 权限弹窗。
- batch init 每会话 3.6–9.5s 不等，单步稳态约 0.8s 的旧数据本轮未复现（open_app 本身含启动等待）；list_apps 每查约 5s 明显偏慢。

## 优化建议（按优先级）

1. **无线调试掉线恢复**：端口消失时保留会话状态，端口重新发现后自动重开后台屏并恢复 App；同时在 DroidPod 设置卡和通知里明确提示「无线调试已关，点这里重开」，一键直达无线调试设置页。考虑保活无线调试（定期 shell 心跳）是否能阻止 MIUI 自动关闭，需实测。
2. **相册类权限弹窗处理**：open_app 落屏后前台是 securitycenter 时，识别为权限拦截并明确报错（现在只报 launched=false），或引导用户先在主屏授权一次。
3. **应用名别名/模糊解析**：备忘录→笔记、相册→图库等常见别名表；解析失败时返回最接近的候选而不是只报 app_not_found。
4. **list_apps 缓存**：应用列表本地缓存，查询走缓存，5s→毫秒级；open_app 名称解析也受益。
5. **视频流 0 KB 排查**：确认 scrcpy video socket 是否真的出帧，为悬浮预览做准备。
6. **batch 会话复用**：init 3.6–9.5s 波动大，长驻会话或连接预热可削掉。

## 未完成项

闲鱼/微信/QQ 只读打开、QQ 我的电脑自发自收测试、笔记打字、设置滑动、后台截图、快速切换与重复打开计时——均因后台屏掉线未测。无线调试重新打开后可续测。

## 优化项状态（2026-12-14 阶段 4）

1. 无线调试掉线恢复：已实现（45 秒心跳保活、WRITE_SECURE_SETTINGS 自动重开
   无线调试并读回验证、端口重现自动重连、后台屏自动重开恢复 App、失败通知
   带深链、恢复通知），待真机故意关/开无线调试验证。
2. 相册权限弹窗：已实现识别 securitycenter 前台，报 permission_intercepted
   并引导主屏先授权，待真机复测相册。
3. 应用名别名：已实现别名表 + app_not_found 返回候选。
4. list_apps 缓存：已实现 10 分钟缓存，解析失败强制刷新一次。
5. 视频流 0 KB：阶段 5 悬浮窗时排查。
6. batch 会话复用：未做。
