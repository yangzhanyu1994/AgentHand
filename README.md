<p align="center">
  <img src="docs/assets/agenthand-icon.png" width="96" alt="AgentHand app icon">
</p>

<h1 align="center">AgentHand</h1>

<p align="center"><strong>把 Android 手机变成 AI Agent 的「后台独立副屏」与远程 MCP 执行端。</strong><br>单 APK · 无需电脑 · 后台虚拟屏操作 · 支持锁屏唤醒 · 极速批量低延迟</p>

<p align="center">
  <a href="https://github.com/yangzhanyu1994/droidpod-/releases/latest"><img src="https://img.shields.io/github/v/release/yangzhanyu1994/droidpod-?sort=semver" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20(%E8%99%9A%E6%8B%9F%E5%B1%8F%2011%2B)-3DDC84" alt="Android 9+">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
</p>

**AgentHand**（基于 [DroidPod](https://github.com/HyunSeob/droidpod) 深度定制升级）将完整的远程 MCP Server 直接内嵌在 Android 应用内部。接入 **Muse、Claude、ChatGPT、Grok Bot、Dots** 等支持远程 MCP（Streamable HTTP + OAuth 2.0）的客户端后，你的 AI Agent 可以在**完全不抢占手机主屏与焦点**的前提下，于后台独立虚拟屏中自动点单加购、查日程、回消息与处理通知——甚至在手机**熄屏锁屏**时也能照常完成任务。

---

## 我们实现了哪些核心能力？

### 1. 后台虚拟屏 + 左上角画中画（PiP）实时预览
通过 **Shizuku / Root / 一次 ADB 启动** 常驻助手，AgentHand 为 Agent 开辟一块独立的后台虚拟屏，你刷微信、回消息、看视频时完全不被切走前台：
- **主副屏彻底隔离**：通过 `FLAG_OWN_DISPLAY_GROUP` + `FLAG_OWN_FOCUS` + `FLAG_STEAL_TOP_FOCUS_DISABLED`（Android 14+），虚拟屏输入不抢主屏窗口焦点与输入法；对溢出到主屏的任务自动监视并瞬时拉回虚拟屏。
- **左上角画中画（PiP）浮窗**：无需额外「悬浮窗」权限（基于 `TYPE_ACCESSIBILITY_OVERLAY`），默认吸附左上角减少遮挡；等到第一帧画面渲染完成再带图弹出（拒绝黑屏方框），支持拖拽吸边、自适应空闲自动隐藏收起，点击即可一键**接管、返回、静音/取消静音、关闭虚拟屏、暂停 Agent**。
- **按需建屏与孤儿自清**：仅在虚拟屏已活动或调用 `phone_open_app` / `phone_open_url` 时按需建立虚拟屏，只读探针不拉起空屏；打开失败即刻释放；App 覆盖升级或重连助手时自动清理残留孤儿虚拟屏。

### 2. 锁屏后台唤醒与独立运行
- **独立 DisplayGroup 防休眠保活**：在虚拟屏自成独立 DisplayGroup 的前提下，支持 Android 14/15 及三星 AOD 等熄屏锁屏场景的虚拟屏独立唤醒，让 Agent 在手机**主屏保持黑屏不点亮、不泄露周边画面**的同时，照常打开应用并操作界面。
- **主屏与虚拟屏状态分离**：`phone_status` 同时返回虚拟屏逻辑可用状态与主屏物理状态（`main_screen_on`、`main_is_locked`、`virtual_display_trusted`），方便客户端精确判断。
- **音频与剪切板无感隔离**：任务期间可选自动静音指定应用音频并静默注入剪切板输入，任务结束后自动恢复原静音状态与用户原剪切板内容。

### 3. 极速执行引擎与低往返通信
针对移动网络下高频点选/加购场景做了端到端往返与渲染耗时优化：
- **`phone_batch` 批量动作执行**：一次 MCP 请求顺序执行 `1~20` 步已知操作（打开应用、点击、输入、滑动、等待、全局按键、延时 `sleep` 等），自动跳过中间步骤抓树，大幅压低云端往返次数。
- **稳态 `node_id` 复用 + 增量读屏 `screen_diff`**：Android 无障碍端在同应用、同窗口刷新时为未变更控件复用原 `node_id` 并重绑最新节点；`tsfunnel` 服务端按客户端缓存上一屏基线，微变只返回 `screen_diff:` 增量、无变化返回 `(no changes)`（支持传 `full:true` 或调用 `phone_get_tree` 获取全量）。
- **极速模式与硬件直出截屏**：开启「极速执行模式」后在虚拟屏任务期间临时压制窗口/过渡/动画师缩放为 `0`（退出后自动安全还原，绝不覆盖用户手动修改）；截屏直接从 `ImageReader` 内存帧转正输出（耗时 `<20ms`，绕开系统 1 秒截图限频）；动作中升至 30fps 采样并通过亮度网格与结构签名快速收敛等待。

### 4. 完整 18 个 MCP 工具与事件通知 Webhook

| 工具类别 | MCP 工具 | 能力说明 |
| --- | --- | --- |
| **系统状态与发现** | `phone_status` / `phone_list_apps` | 查看电量、网络、权限、主/副屏与最近动作日志；搜索已安装应用包名 |
| **读屏与视觉** | `phone_get_tree` / `phone_find` / `phone_screenshot` / `phone_wait` | 获取紧凑无障碍控件树（或全屏截图），精确查找元素，阻塞等待界面变化 |
| **高效批量与脚本** | `phone_batch` / `phone_read_list` / `phone_script` / `phone_run_script` / `phone_scripts` | 多步单次批量执行；滚动去重采集整页列表；在手机本地运行受审批的 JavaScript 循环脚本 |
| **交互操控** | `phone_open_app` / `phone_open_url` / `phone_click` / `phone_type` / `phone_scroll` / `phone_global_action` | 启动应用、打开链接（需 `allow_deep_link` 才允许自定义 Scheme）、点击、输入、滑动与返回/桌面/唤醒 |
| **通知中心与 Webhook** | `phone_notifications` / `phone_reply_notification` | 无需打开 App 直接读取通知并内联回复（支持 `operation_id` 幂等防重发）；支持配置 [Notification Webhook](docs/webhook.md) 签名推送新通知 |

---

## 安全与隐私设计

把一部真实手机连给远程 AI Agent 属于高敏感授权，AgentHand 在协议层、系统权限层与界面层设计了多层纵深防护：

1. **双网络模式 + 强身份认证（OAuth 2.0 PKCE + 6 位动态配对码）**
   - **仅 Tailnet（私密内网） / Public Funnel（公网 HTTPS）可选**：均采用设备端 Tailscale TLS 加密直连，无任何第三方中转服务器接触手机屏幕或数据。
   - **强制 OAuth 2.0 + PKCE (`S256`)**：不支持无 PKCE 或明文 `plain` 挑战；支持 RFC 8628 Device Flow。
   - **仅本机可见 6 位动态配对码**：只能在设备自有 HTTPS 授权页面输入确认并选择权限范围（`phone:read` 只读 vs `phone:control` 操控），切勿把配对码发进聊天窗口。

2. **敏感应用与自身界面的刚性隔离（Sensitive App Guard）**
   - **Sensitive App Guard** 默认对银行、支付、验证码/身份验证器、密码管理器等敏感应用生效：只要出现在窗口或通知中，立即拒绝读树、禁止截屏与禁止任何点击输入，并返回明确拒止码（`blocked_app` / `blocked_notification`）。
   - **自我保护与凭据脱敏**：禁止远程点击或截图 AgentHand 自身界面（`protected_ui`）；禁止打开自身授权/所有者管理页面；首页配对码、Webhook 密钥与本地活动日志节点在读取时强制脱敏或剔除。

3. **主屏防误触与人工即时接管**
   - **主屏正在使用的应用绝不强抢**：当目标应用已打开在用户主屏前台时，虚拟屏启动会直接拒绝并返回 `app_in_use_on_main`。
   - **一键人工接管**：用户在 PiP 浮窗点击「接管」后，服务端远程写入指令会被即时拒止（`manual_takeover`），由用户直接手动点控虚拟屏。

4. **随时熔断、零内容审计与禁止云备份**
   - **一键暂停（Pause）与全部撤销（Revoke All）**：暂停状态跨重启持久化，所有 MCP/OAuth 入口即刻返回 `503`；点击「全部撤销」立即销毁全部已配对客户端令牌与桌面会话、刷新增量缓存。
   - **无内容审计日志**：首页「最近活动（Recent activity）」仅在本地保存工具名称、时间与执行结果状态，绝不记录屏幕正文、用户输入文本、链接参数或通知详情。
   - **防泄漏配置**：[AndroidManifest.xml](android-app/AndroidManifest.xml) 配置 `android:allowBackup="false"` 与严格数据排除规则，密钥、配对码与客户端哈希不会上传至云端备份或跨机迁移。

5. **特权助手最小化与异常状态自愈**
   - Shizuku/Root/ADB 常驻助手仅开放建屏、隔离启动、指定 `displayId` 注入输入、静音与动画缩放等有限接口，且仅接受与主应用同 UID（及随机一次性 nonce）的连接。
   - 崩溃、强制升级或关闭开关后，主应用重连助手会自动销毁遗留孤儿虚拟屏并还原系统动画缩放、应用静音及用户剪切板（若用户在任务期间手动改过动画缩放，绝不强行覆盖）。

### 安全边界提示
- 建议优先评估使用**专用/副机或小号账号**；带有 `phone:control` 权限的 Agent 理论上可操作手机上未受保护的任意界面与通知回复。
- Sensitive App Guard 按 Android 应用包名识别敏感应用，**无法识别浏览器网页中打开的银行/敏感网站**。
- 第三方消息或网页文本中可能包含恶意指令（Prompt Injection），请勿轻易授权给不可信的外部 Agent。
- AgentHand **不会也无法绕过系统锁屏密码/生物识别**来解锁设备主屏。

---

## 快速开始

1. **安装 APK**：从 [Releases 页面](https://github.com/yangzhanyu1994/droidpod-/releases/latest) 下载最新的 `AgentHand-v1.0.0.apk` 并安装（支持 Android 9+；**后台虚拟屏与画中画浮窗需要 Android 11+**；原测试版用户可直接同包名/同签名无缝覆盖升级，保留已有配对与权限）。
2. **完成权限引导**：依次授予「通知权限」、「无障碍服务（`AgentHand 无障碍`）」、「通知使用权（`AgentHand 通知`）」并将电池用量设为「不受限制」。Android 13+ 需先到「应用信息 -> 右上角更多 -> 允许受限制的设置」。
3. **开启后台虚拟屏与极速模式（强烈推荐）**：进入首页右上角「设置 -> 后台虚拟屏与极速模式」，连接 **Shizuku**（或 Root / 复制一次 ADB 命令启动），打开「后台虚拟屏操作」与「极速执行模式」。
4. **接入 Tailscale 并连接 Agent**：在设置中按需选择 **仅 Tailnet** 或 **Public Funnel**，登录 Tailscale（开启 MagicDNS 与 HTTPS 证书），回到主页等待状态变为 **运行中（LIVE）**；将 **MCP URL** 填入你的 AI 客户端，在浏览器授权页输入手机上的 6 位配对码即可。
5. **批量执行建议**：配合已注册的 `phone_batch` 工具使用时，可提示你的 Agent：「打开目标应用和连贯点击、输入等动作优先合并在 `phone_batch` 内执行」。

---

## 系统架构

```text
Remote MCP Client (Muse / Claude / ChatGPT / ...)
       │  HTTPS · Streamable HTTP · OAuth 2.0 (PKCE S256)
       ▼
Tailscale (Public Funnel 或 仅 Tailnet)
       ▼
Android 手机（单 APK：me.hyunseob.droidpod）
  ├── libtsfunnel.so (Go)     Tailscale 节点、TLS、OAuth 2.0、MCP、screen_diff 增量引擎与批量调度
  ├── AgentHand App (Java)    无障碍控件树与稳态 node_id 复用、通知桥接、PiP 浮窗、敏感应用保护
  └── Shell Helper (Shizuku/Root/ADB)  后台虚拟屏生命周期、隔离启动、独立唤醒、事件注入与动画压制
```

---

## 本地构建与测试

详细工程约定与构建环境见 [开发文档](docs/development.md)：

```bash
# 1. 运行 Go 服务端测试与竞争检测
cd tsfunnel && go vet ./... && go test -race -count=1 ./...

# 2. 交叉编译 Android arm64 引擎库
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o libtsfunnel.so .

# 3. 校验多语言词条与 Android 单元测试（含 Go <-> Java 联调）
cd .. && python3 scripts/check-i18n.py && ./android-app/test.sh

# 4. 打包并签名 APK（需 Android SDK build-tools 与 platform）
./android-app/build.sh
```

---

## 致谢与许可

- 本项目基于 [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) 进行深度二次开发，保留与原始项目一致的包名（`me.hyunseob.droidpod`）以保持本地数据平滑升级兼容性。
- 开源协议：[MIT License](LICENSE)（嵌入式 [Tailscale](https://github.com/tailscale/tailscale) 组件采用 BSD-3-Clause 协议）。
