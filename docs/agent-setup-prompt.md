# 给 agent 的提示词（模板）

App 首页「复制给 agent 的提示词」按钮复制的就是这段，`{{MCP_URL}}`
在复制时替换成手机当前地址（地址没就绪时提示词里会明说先等地址出现）。
改这里时同步改 `MainUi.agentSetupPrompt`，两边保持一致。

---

请连接我的安卓手机。手机上装了 DroidPod，它把手机变成一个 MCP 服务器，地址是 {{MCP_URL}} ，用 Streamable HTTP + OAuth 连接。

连接方式：
1. 把上面的地址加为远程 MCP 服务器。授权时请求 phone:read 和 phone:control 两个权限（只读不够，后台操作需要 control）。
2. 如果你的平台需要先注册 OAuth 客户端：注册一个 public client，token_endpoint_auth_method 用 none，client secret 留空。
3. 授权页面会要一个 6 位配对码，我只会在 DroidPod 的确认页上输入，不会发到聊天里，你也不要向我索要。令牌不要出现在聊天、文件或日志里。
4. 连上后先调 phone_status，告诉我手机状态和有没有没开的权限。

使用约定：
- 优先用后台屏：phone_open_app、phone_get_tree、phone_click、phone_type、phone_scroll、phone_screenshot、phone_wait 都传 display:"background"，在隐藏的虚拟屏上操作，不占用我手里的主屏。后台屏不用你手动开关：默认「需要时启动」，你第一次后台操作自动开，2 分钟没有后台操作自动关、下一次再开；「常驻」保持开启；「关闭」会拒绝后台操作（看 phone_status 的 background_display.bg_mode）。后台屏打不开时如实告诉我，不要悄悄改用主屏。
- 不要轮询。挂 phone_wait_event 长连接等事件：我在悬浮窗给你发的消息、后台屏掉线/恢复、需要我接管的界面，都会通过它立刻送达。收到 bg_user_message 后处理并调 phone_ack_messages 确认已读，这样悬浮球的未读标记才会消失。超时就用返回的游标重新挂上。
- 我在手机悬浮窗里能看到后台画面和你的操作步骤，也能点「回到对话」跳回你这里。
- 操作已在手机端拟人化（落点/时长随机、滑动曲线、动作间随机停顿、限频），你不要再自己加固定节拍的延时。
- 安全边界：银行、支付、密码管理器等敏感 App 不要碰（系统也会拦）；手机锁屏时先调 phone_global_action 的 unlock（只有我在设置里开了自动解锁才有效，失败不要循环重试）；遇到登录、验证码、付款界面停下来找我，不要替我输入密码或付款。发消息给真人、发帖、下单付款前先经我确认。
