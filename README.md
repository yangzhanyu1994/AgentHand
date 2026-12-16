<p align="center">
  <img src="docs/assets/agenthand-icon.png" width="96" alt="AgentHand app icon">
</p>

<h1 align="center">AgentHand</h1>

<p align="center"><strong>把主力 Android 手机变成 AI Agent 的「后台独立副屏」与极速远程 MCP 执行端。</strong><br>单 APK · 无需电脑 · 后台虚拟屏不打扰主屏 · 支持锁屏唤醒 · 批量低往返协议</p>

<p align="center">
  <a href="https://github.com/yangzhanyu1994/AgentHand/releases/latest"><img src="https://img.shields.io/github/v/release/yangzhanyu1994/AgentHand?sort=semver" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20(%E8%99%9A%E6%8B%9F%E5%B1%8F%2011%2B)-3DDC84" alt="Android 9+">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
</p>

**AgentHand** 借鉴并基于开源项目 [DroidPod](https://github.com/HyunSeob/droidpod) 的单机底层架构，针对**日常主力机共存、锁屏无人值守、高频电商/应用连贯操作延迟过高**等真实痛点进行了系统级重构与协议级创新。接入 **Muse、Claude、ChatGPT、Grok Bot、Dots** 等远程 MCP 客户端后，AI Agent 可以在**完全不抢占主屏前台与输入焦点**的情况下，于后台独立虚拟屏中自动点单加购、控车、查信息并处理通知。

---

## 源起与创新：借鉴 DroidPod，我们做了哪些突破？

### 我们借鉴了 DroidPod 的哪些优秀底层逻辑？
我们保留并继承了 [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) 经过实战检验的单机安全与通讯骨架：
- **单 APK 零电脑架构**：把 Go 服务端（内置 Tailscale `tsnet` + TLS 终止 + OAuth 2.0 + MCP HTTP Server）直接编入 `libtsfunnel.so`，通过经本地密钥鉴权的环回链路与 Android 进程通信。
- **结构化读屏与操作回执语义**：精简无障碍控件树格式，每次控制严格区分 `sent` / `not_sent` / `unknown` 三态回执并记录近邻操作流水，防止 AI 盲目重试。
- **纵深安全基础**：OAuth 2.0 PKCE (`S256`) + 6 位动态配对码、Sensitive App Guard 敏感应用拦截、通知内联回复与 `allowBackup="false"` 防凭据泄露机制。

### 在此之上，AgentHand 实现了哪些原创与更优秀的功能？

| 能力维度 | 原版 DroidPod | AgentHand（本项目） |
| --- | --- | --- |
| **运行位置与防打扰** | 直接操作设备主屏，更适合闲置备用机；一调起应用就会把用户当前画面顶掉 | **后台独立虚拟屏**（Android 11+）：通过 Shizuku / Root / ADB 助手隔离启动与输入，你在主屏刷微信、看视频完全不被打断 |
| **实时可视化与人类接管** | 无后台实时画中画预览；接管只能直接切回或暂停 | **左上角画中画（PiP）实时浮窗**：基于 `TYPE_ACCESSIBILITY_OVERLAY` 免额外悬浮窗权限，首帧就绪再显（零黑屏），支持拖拽吸边、空闲自适应隐藏、点击一键**接管 / 返回 / 静音 / 关闭 / 暂停** |
| **锁屏后台运行能力** | 手机息屏或锁屏后交互类工具直接拒绝执行（`screen_off` / `device_locked`） | **锁屏独立唤醒保活**：使用独立 `DisplayGroup` 与唤醒状态维护，适配 Android 14/15 及三星 AOD 等场景，**主屏保持黑屏不点亮**的同时在虚拟屏照常读屏与操控 |
| **多步执行与往返延迟** | 每点一下、输一行都要云端往返一次 MCP 并等待重传整棵界面树，长流程极其缓慢 | **原创 `phone_batch` 批量执行工具**：单次请求顺序执行 `1~20` 步已知操作并自动跳过中间抓树，大幅压低移动网络往返次数 |
| **读屏体积与 Token 开销** | 每次动作刷新后重新生成全量 `generation * 1000 + seq` 节点编号与整页控件文本 | **Android 稳态 `node_id` 复用 + `tsfunnel` 增量 `screen_diff`**：未变节点保留原 ID 并重绑新节点，微变仅返回增量行、无变化返回 `(no changes)` |
| **画面采集与动画速度** | 受系统默认过渡动画拖慢与 Android 1 秒截图限频限制 | **极速模式 + 内存直出截屏**：任务期间自动压制 3 项系统动画缩放并在结束/异常后安全还原；直接读取 `ImageReader` 内存帧转正（`<20ms`，绕开 1s 限频）+ 30fps 帧采样收敛等待 |
| **边界冲突与异常自愈** | 依赖人工盯屏发现问题后手动处理 | **多重冲突防护与自愈**：主屏在用应用拒抢（`app_in_use_on_main`）、溢出任务瞬时拉回、只读探针按需建屏（绝不拉起空屏）、升级/断连自动清理孤儿虚拟屏并还原音频静音与剪切板 |

---

## 核心技术详解

### 1. 后台虚拟屏与左上角 PiP 浮窗
- **独立焦点与不抢前台**：借助 `FLAG_OWN_DISPLAY_GROUP`、`FLAG_OWN_FOCUS` 与 `FLAG_STEAL_TOP_FOCUS_DISABLED`（Android 14+），虚拟屏内的所有输入事件和输入法（`IME_POLICY_LOCAL`）全部留在虚拟屏内部。
- **零黑屏首帧就绪机制**：只有存在活跃虚拟屏，或本次调用为 `phone_open_app` / `phone_open_url` 时才按需创建虚拟屏；启动失败立即销毁空屏；等到 `ImageReader` 首帧渲染完毕后才通过 `showWithFrame` 带图弹出 PiP 浮窗（默认停靠左上角避开底部常用交互区）。
- **无感音频与剪切板隔离**：在虚拟屏打开应用时可自动静音其音频输出，并采用静默剪切板注入与事后还原机制，不影响用户主屏体验。

### 2. 极速引擎与低往返协议
- **`phone_batch` 批量动作**：支持在一次 MCP 调用中串联 `open_app`、`open_url`、`click`、`type`、`scroll`、`wait`、`global_action`、`get_tree`、`read_list` 与 `sleep`，支持 `stop_on_error`、`return_tree`、`full` 控制，同时保持与单步调用一致的只读权限拦截与三态执行结果语义。
- **`screen_diff` 增量读屏**：Android 无障碍引擎在同一 App 同窗口刷新时，根据节点签名与边界匹配复用上一代 `node_id` 并重绑最新 `AccessibilityNodeInfo`；`tsfunnel` 为每个已连接客户端独立维护上一次紧凑树基线，在增删改动不大时直接返回 `screen_diff:` 增量文本（`+` 新增 / `-` 消失 / 无变化返回 `(no changes)`），传 `full: true` 或单独调用 `phone_get_tree` 仍随时获取完整控件树。

### 3. 完整 18 个 MCP 工具 + 通知 Webhook

| 工具类别 | MCP 工具 | 能力说明 |
| --- | --- | --- |
| **系统状态与发现** | `phone_status` / `phone_list_apps` | 查看电量、网络、权限、主/副屏分离状态与最近动作日志；搜索已安装应用包名 |
| **读屏与视觉** | `phone_get_tree` / `phone_find` / `phone_screenshot` / `phone_wait` | 获取紧凑无障碍控件树（默认全量，支持增量）、精确查找控件、`ImageReader` 快速截图、条件变化等待 |
| **高效批量与脚本** | `phone_batch` / `phone_read_list` / `phone_script` / `phone_run_script` / `phone_scripts` | 单次 1~20 步批量执行；滚动去重采集整页列表；本地运行受审批的 JavaScript 循环脚本 |
| **交互操控** | `phone_open_app` / `phone_open_url` / `phone_click` / `phone_type` / `phone_scroll` / `phone_global_action` | 启动应用、打开链接（非 HTTP(S) 需 `allow_deep_link`）、点按、输入、滑动与返回/桌面/唤醒 |
| **通知中心与 Webhook** | `phone_notifications` / `phone_reply_notification` | 免开 App 读取通知与内联回复（支持 `operation_id` 幂等防重发）；支持 [Notification Webhook](docs/webhook.md) 签名推送 |

---

## 安全与隐私设计

把主力或日常手机连接给远程 AI Agent 需要严格的安全边界，AgentHand 在协议层、系统权限层与界面层设计了多层纵深防护：

1. **双网络模式 + 强身份认证（OAuth 2.0 PKCE + 6 位动态配对码）**
   - **仅 Tailnet（私密内网） / Public Funnel（公网 HTTPS）可选**：均采用设备端 Tailscale TLS 加密直连，没有任何第三方服务器经手手机画面与通知数据。
   - **强制 OAuth 2.0 + PKCE (`S256`)**：拒绝无 PKCE 或明文 `plain` 挑战；支持 RFC 8628 Device Flow。
   - **仅本机可见 6 位动态配对码**：只能在设备自有 HTTPS 授权页输入确认并分别授权只读（`phone:read`）或控制（`phone:control`）权限，切勿将配对码发进聊天窗。

2. **敏感应用与自身界面的刚性隔离（Sensitive App Guard）**
   - **Sensitive App Guard** 默认拦截银行、支付、身份验证器、密码管理器等敏感应用及锁屏敏感通知内容，阻止读树、截屏和任何点控，并返回明确拒止码（`blocked_app` / `blocked_notification`）。
   - **自我保护与凭据脱敏**：禁止远程点击或截图 AgentHand 自身界面（`protected_ui`）；禁止打开自身授权/所有者管理页面；首页配对码、Webhook 密钥与本地活动日志节点在读屏时强制抹除或剔除。

3. **主屏防误触与人工即时接管**
   - **主屏正在使用的应用绝不强抢**：若目标应用正打开在主屏前台，虚拟屏启动会立即拒绝并返回 `app_in_use_on_main`。
   - **一键人工接管**：用户在左上角 PiP 浮窗点击「接管」后，服务端所有远程写入操作会立即返回 `manual_takeover`，将控制权完全还给人类。

4. **随时熔断、无内容审计与禁止云备份**
   - **一键暂停（Pause）与全部撤销（Revoke All）**：暂停状态跨重启持久化，立即切断全部 MCP/OAuth 入口；点击「全部撤销」立刻吊销全部客户端令牌、清除所有者会话与读屏增量缓存。
   - **无内容审计日志**：首页「最近活动（Recent activity）」仅记录调用工具名、时间戳与状态码，绝不保存屏幕内容、输入文本、应用参数或链接正文。
   - **防泄漏配置**：[AndroidManifest.xml](android-app/AndroidManifest.xml) 配置 `android:allowBackup="false"` 与严格的数据排除规则，密钥、配对码与客户端令牌哈希不会进入系统云备份或跨机迁移。

5. **特权助手最小化与异常自愈**
   - Shizuku / Root / ADB 常驻助手仅提供建屏、隔离启动、指定 `displayId` 注入事件、静音与动画缩放接口，且通过调用方 UID 与随机一次性 nonce 双向校验。
   - 应用崩溃、强制停止、覆盖升级重连或手动关闭虚拟屏开关时，自动清理孤儿虚拟屏并还原系统动画缩放、应用静音与用户剪切板（绝不覆盖用户在任务期间手动改过的动画设置）。

### 安全边界提示
- 若手机存放高敏感资产或高度私密账号，仍建议使用**专用设备或隔离工作资料**；获取 `phone:control` 权限的 Agent 理论上能操作未受保护的常规应用。
- Sensitive App Guard 按应用包名拦截，**无法识别浏览器网页里打开的敏感网站**。
- 来自外部聊天软件或网页的文本可能含恶意提示词注入（Prompt Injection），请勿连接不可信来源的第三方 Agent。
- AgentHand **不会也无法绕过系统锁屏密码/生物识别**去解锁设备物理主屏。

---

## 快速上手

1. **安装 APK**：前往 [Releases 页面](https://github.com/yangzhanyu1994/AgentHand/releases/latest) 下载最新版 `AgentHand-v1.0.1.apk` 并安装（支持 Android 9+；**后台虚拟屏、锁屏唤醒与 PiP 浮窗需 Android 11+**；基于原版保留包名与本地签名，所有测试版可无缝覆盖升级并保留原有配对与权限）。
   - *小提示*：由于覆盖升级保留了底层包名，若三星 One UI 等桌面启动器短暂缓存了旧图标名称，可把桌面快捷方式删除后从应用抽屉重新拖出即可立刻刷新为 `AgentHand`。
2. **完成权限引导**：依次打开「通知权限」、「无障碍服务（`AgentHand 无障碍`）」、「通知使用权（`AgentHand 通知`）」，并将电池用量设为「不受限制」（Android 13+ 需先在「应用信息 -> 右上角菜单」开启「允许受限制的设置」）。
3. **开启后台虚拟屏与极速模式（强烈推荐）**：进入首页右上角「设置 -> 后台虚拟屏与极速模式」，连接 **Shizuku**（或 Root / 复制一次 ADB 命令），启用「后台虚拟屏操作」与「极速执行模式」。
4. **联网与客户端配对**：在设置中按需选择 **仅 Tailnet** 或 **Public Funnel** 并登录 Tailscale（开启 MagicDNS 与 HTTPS 证书），回到主页等待状态变为 **运行中（LIVE）**；将 **MCP URL** 添加到 Muse / Claude 等客户端并在授权页面输入手机端 6 位配对码。
5. **开启极速批量执行**：覆盖安装后建议在客户端刷新一次 MCP 工具列表以加载 `phone_batch`，可提示 Agent：「打开应用和连续点击/输入等步骤优先合并使用 `phone_batch` 执行」。

---

## 系统架构

```text
Remote MCP Client (Muse / Claude / ChatGPT / ...)
       │  HTTPS · Streamable HTTP · OAuth 2.0 (PKCE S256)
       ▼
Tailscale (Public Funnel 或 仅 Tailnet)
       ▼
Android 手机（单 APK：me.hyunseob.droidpod）
  ├── libtsfunnel.so (Go)     Tailscale 节点、TLS、OAuth 2.0、MCP、screen_diff 引擎与 phone_batch 调度
  ├── AgentHand App (Java)    无障碍控件树与稳态 node_id 复用、通知桥接、左上角 PiP 浮窗、敏感应用防护
  └── Shell Helper (Shizuku/Root/ADB)  后台虚拟屏生命周期、隔离启动、独立唤醒、事件注入与动画压制
```

---

## 本地构建与测试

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

- 本项目深度借鉴并基于 [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) 的单机 MCP 架构与安全隔离思想，保留 `me.hyunseob.droidpod` 包名以保证平滑升级与现有生态工具链兼容。
- 开源协议：[MIT License](LICENSE)（嵌入式 [Tailscale](https://github.com/tailscale/tailscale) 组件采用 BSD-3-Clause 协议）。
