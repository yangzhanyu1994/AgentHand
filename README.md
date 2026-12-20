<p align="center">
  <img src="docs/assets/agenthand-icon.png" width="96" alt="AgentHand app icon">
</p>

<h1 align="center">AgentHand</h1>

<p align="center">
  <strong>把主力 Android 手机变成 AI Agent 的后台独立副屏、极速 MCP 执行端与 AI 实时语音电话助手</strong>
</p>

<p align="center">
  单 APK · 无需电脑常驻 · 后台虚拟屏不打扰主屏 · AI 实时语音代接/外呼 · 26 个 MCP 工具
</p>

<p align="center">
  <a href="https://github.com/yangzhanyu1994/AgentHand/releases/latest"><img src="https://img.shields.io/github/v/release/yangzhanyu1994/AgentHand?sort=semver" alt="Latest Release"></a>
  <a href="LICENSE-MITNC"><img src="https://img.shields.io/badge/license-MIT%20%2F%20NO%20CLAUDE%20(MITNC--1.0)-red.svg" alt="License: MIT / MITNC-1.0 (NO CLAUDE)"></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20(%E8%99%9A%E6%8B%9F%E5%B1%8F%2011%2B)-3DDC84" alt="Android 9+">
  <img src="https://img.shields.io/badge/MCP-26%20Tools%20%C2%B7%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
  <a href="https://x.com/Yangzhanyucfoz"><img src="https://img.shields.io/badge/X-@Yangzhanyucfoz-000000?logo=x&logoColor=white" alt="Follow @Yangzhanyucfoz on X"></a>
</p>

---

## 简介

**AgentHand** 是一款运行在单台 Android 手机上的远程 **MCP（Model Context Protocol）** 执行端与 **AI 实时语音电话助手**。

项目借鉴并基于开源项目 [DroidPod](https://github.com/HyunSeob/droidpod) 的单机安全通讯骨架，面向**主力机日常共存、锁屏无人值守、高频应用低延迟操控、AI 自动代接/预约外呼**等真实场景进行了系统级重构与协议级扩展。

将 AgentHand 接入 **Muse、Claude、ChatGPT、Grok Bot、Dots** 等支持远程 MCP 的客户端后，AI Agent 可以：

- 在**后台独立虚拟屏**中自动操作各类 App（点单、查信息、控车、处理消息），不抢占主屏前台与输入焦点；
- 在**锁屏黑屏**状态下持续执行任务，并通过左上角画中画浮窗随时供机主一键接管；
- 自动**代接来电、按场景回复外卖/快递/营销电话、执行预约外呼任务**，并将双方逐字稿与摘要通过轻量长轮询接口实时回传给云端 Agent。

---

## 核心特性

### 1. 后台独立虚拟屏与画中画浮窗（Android 11+）
- **主屏零打扰**：借助 Shizuku / Root / ADB 助手创建独立 `DisplayGroup` 与本地输入法作用域（`IME_POLICY_LOCAL`），主屏刷微信、看视频与后台 AI 操作互不干扰。
- **左上角 PiP 实时浮窗**：基于 `TYPE_ACCESSIBILITY_OVERLAY` 免额外悬浮窗权限，首帧渲染就绪后弹出（零黑屏），支持拖拽吸边、空闲隐藏以及一键**接管 / 返回 / 静音 / 关闭 / 暂停**。
- **锁屏独立唤醒与助手版本自检**：适配 Android 14/15 及三星 AOD 等环境，主屏保持熄屏不点亮的同时后台虚拟屏照常读屏与交互；长任务期间支持 `wakeDisplay` 按需重唤醒、活跃窗口防误拆屏与心跳保活；内置 Shizuku 助手协议版本自检（`PROTOCOL_VERSION`），升级 App 后若内存仍驻留旧助手会亮琥珀色提示并支持一键「重连更新 Shizuku」。
- **冲突保护与异常自愈**：主屏正在使用的应用绝不强抢（返回 `app_in_use_on_main`）；应用退出、升级或断连时自动清理孤儿虚拟屏并还原系统动画缩放、应用静音与剪切板。

### 2. 极速引擎与低往返 MCP 协议
- **`phone_batch` 批量执行**：单次 MCP 请求顺序执行 `1~20` 步动作（启动应用、点击、输入、滑动、等待、采集列表等），大幅减少移动网络往返耗时。
- **稳态 `node_id` 复用 + `screen_diff` 增量读屏**：无障碍树刷新时对未变化控件复用原 ID，服务端按客户端维护基线，仅下发增量变更行（无变化返回 `(no changes)`），显著降低 Token 与流量开销。
- **极速模式与内存直出截屏**：任务期间自动压制系统过渡动画并在结束后安全还原；直接读取 `ImageReader` 内存帧（`<20ms`，绕过 Android 1s 截屏限频）。

### 3. AI 实时语音电话助手
- **端到端实时语音代接与外呼**：结合系统 `InCallService`、三线程有界异步通话音频管线（防背压断连）与火山端到端实时语音模型，支持**全部来电 / 指定联系人 / 响铃超时**三种自动代接模式、即时/预约外呼与开场白单次播报门控。
- **分场景来电回复规则**：内置并支持自定义 **普通来电（默认回复）、外卖来电、快递来电、营销/推销电话** 4 类应答策略与独立开关，通话开始后由模型按来电内容实时识别执行。
- **来电接听任务 & 预约外呼任务管理（双卡可选）**：支持在 App 内或由云端 Agent 通过 `call_tasks` 远程新建、停用/恢复、修改、取消专项来电接听任务与预约外呼任务；预约时间支持秒级精度解析（`HH:mm:ss` / 中文带秒 / `at_ms`）；支持配置全局默认外呼 SIM 卡（卡 1 / 卡 2 / 跟随系统）及单次外呼按 `sim_slot` 指定拨号卡。
- **逐字稿落盘与 `call_summaries` 长轮询回传**：仅记录 AI 实际参与过的通话（自动排除机主手动接听、拒接或未接通的普通来电）；挂断时确定性生成单行结论 `summary_brief` 与结构化槽位 `extracted`（`outcome`、`pickup_codes`、`times`、`phone_numbers`），并支持无声/静默/超长自动挂断兜底；`call_status` 恒定输出 `detail` 字段；轻量 `call_summaries` 工具支持 `unread_only`、`ack_ids`（默认立即返回，支持可选 `wait_after_ack`）与最高 `55000ms` 的 `wait_ms` 长轮询。
- **人工随时接管**：通话中机主手动取消静音或接听时自动触发 `user_takeover`，AI 立即退场让出通道，并自动避免开场白逐字稿重复落盘。

### 4. 仪表板主页与折叠配置中心
- **主页运行仪表板**：顶部总控横幅 + **2×2 核心子系统运行态势**（MCP 通道 / AI 电话 / 伴侣与虚拟屏 / 保护与推送，点击直达对应设置）+ **电话任务卡片**（首页横向单行预览，点击弹窗查看详情并修改/停用/取消）+ **最近 AI 通话卡片**（按全部 / 呼入 / 呼出 / 计划任务分类，横向单行展示，点击查看完整双方逐字稿，支持单条删除或一键清除本地记录）+ **运行动态**（单行已连接客户端运行状态 + 中文化最近活动，显示中文应用名与成功/失败状态）。
- **设置手风琴分组**：按「核心连接」「能力模块」「安全与高级」「关于与更新」四大分区默认折叠收拢，减少长页滚动；「配对与客户端」（配对码、MCP URL 与客户端撤销）统一收拢在「设置 → 核心连接」；AI 电话内置 2×2 绿色状态灯卡与在线凭据连通性测试；支持一键检查 GitHub 最新版本更新。

---

## 与原版 DroidPod 的演进对比

AgentHand 完整保留了 [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) 经过验证的单机 MCP 与安全设计，并在此基础上实现了以下关键扩展：

| 能力维度 | 原版 DroidPod | AgentHand |
| --- | --- | --- |
| **运行方式** | 直接操作设备主屏，适合闲置备用机 | **后台独立虚拟屏 + 左上角 PiP 浮窗**，主力机日常共存不打扰 |
| **锁屏执行** | 熄屏/锁屏后交互类工具拒绝执行 | **锁屏独立唤醒保活**，主屏黑屏不亮、后台照常执行 |
| **执行效率** | 单步往返 + 全量控件树重传 | **`phone_batch` 1~20 步批量执行** + 稳态 `node_id` + **`screen_diff` 增量读屏** + 内存直出截屏 |
| **AI 电话能力** | 无 | **实时语音代接 / 预约外呼 / 4 类分场景回复 / 专项任务管理 / `call_summaries` 长轮询摘要** |
| **信息架构与交互** | 单列长页平铺展示 | **仪表板主页 + 四分区手风琴设置中心 + 内置检查更新**（支持中/英/韩/西 4 语种） |

---

## MCP 工具列表（共 26 个）

AgentHand 暴露标准 Streamable HTTP MCP 服务端（详见 [contract/tool-actions.txt](contract/tool-actions.txt) 与 [docs/tools.md](docs/tools.md)）：

| 类别 | MCP 工具 | 说明 |
| --- | --- | --- |
| **系统与模式** | `phone_status`, `phone_list_apps`, `phone_set_execution_mode` | 查看设备电量/网络/权限/虚拟屏状态、搜索已安装应用包名、切换后台虚拟屏或主屏模式 |
| **读屏与视觉** | `phone_get_tree`, `phone_screenshot`, `phone_wait` | 获取紧凑无障碍控件树（支持增量 diff）、快速截屏、等待界面变化 |
| **交互操控** | `phone_open_app`, `phone_close_app`, `phone_open_url`, `phone_click`, `phone_type`, `phone_scroll`, `phone_global_action` | 启动/关闭应用、打开链接（非 HTTP(S) 需 `allow_deep_link`）、点击、输入、滑动及系统导航键 |
| **批量与脚本** | `phone_batch`, `phone_read_list`, `phone_script`, `phone_run_script`, `phone_scripts` | 单次 `1~20` 步批量执行、滚动去重采集列表、本地运行受审批的自动化脚本（含 `closeApp` 收尾，模板见 [docs/script-recipes.md](docs/script-recipes.md)） |
| **通知与推送** | `phone_notifications`, `phone_reply_notification` | 免开 App 读取通知与内联回复（支持 `operation_id` 幂等）；支持 [Notification Webhook](docs/webhook.md) 签名推送 |
| **AI 电话与摘要** | `call_status`, `call_summaries`, `call_tasks`, `call_dial`, `call_answer`, `call_hangup` | 查询电话状态与可用 SIM 卡、轻量长轮询拉取未读摘要并 `ack_ids` 确认、远程增删改停来电与预约外呼任务、指定 SIM 卡即时/预约外呼、远程接听与挂断 |

---

## 系统架构

```text
Remote MCP Client (Muse / Claude / ChatGPT / ...)
       │  HTTPS · Streamable HTTP · OAuth 2.0 (PKCE S256)
       ▼
Tailscale (仅 Tailnet 私网 或 Public Funnel)
       ▼
Android 手机（单 APK：me.hyunseob.droidpod）
  ├── libtsfunnel.so (Go)
  │     Tailscale tsnet 节点 · TLS · OAuth 2.0 · MCP 服务端 · screen_diff 与 phone_batch 调度
  ├── AgentHand App (Java)
  │     ├── 无障碍引擎（稳态 node_id · 敏感应用隔离 · 通知桥接 · PiP 浮窗）
  │     └── AI 电话引擎（InCallService · 音频桥接 · 分场景回复 · 来电/外呼任务调度 · 逐字稿与摘要队列）
  └── Shell Helper (Shizuku / Root / ADB)
        后台虚拟屏生命周期 · 隔离启动 · 独立唤醒 · displayId 事件注入 · 通话音频通路
       │
       ▼ (仅在启用 AI 电话时按需建连)
Volcengine 端到端实时语音模型 (WebSocket)
```

---

## 快速开始

### 1. 下载安装
前往 [Releases 页面](https://github.com/yangzhanyu1994/AgentHand/releases/latest) 下载最新 `AgentHand-v*.apk` 安装：
- **系统要求**：Android 9+；后台虚拟屏、锁屏唤醒与画中画浮窗需要 **Android 11+**。
- **平滑升级**：保持统一包名与签名，后续版本可直接在 App 内「检查更新」或下载最新 `AgentHand-v*.apk` 覆盖安装，完整保留配对客户端、凭据与全部设置。

### 2. 基础权限与联网配对
1. 打开应用按引导依次开启：**通知权限**、**无障碍服务（`AgentHand 无障碍`）**、**通知使用权（`AgentHand 通知`）**、**电池不受限制**（Android 13+ 需先在「应用信息 → 右上角菜单」开启「允许受限制的设置」）。
2. 进入「设置 → 核心连接 → 网络」，按需选择 **仅 Tailnet（推荐私网）** 或 **Public Funnel** 并完成 Tailscale 登录（确保 Tailscale 控制台已开启 MagicDNS 与 HTTPS 证书）。
3. 回到主页确认顶部横幅变为 **在线（LIVE）**，进入「设置 → 核心连接 → 配对与客户端」（或直接点击主页运行动态条）复制 **MCP URL** 填入你的 AI 客户端，并在设备授权页输入手机端 6 位动态配对码完成授权。

### 3. 开启后台虚拟屏与极速模式（推荐）
进入「设置 → 能力模块 → 后台虚拟屏与极速模式」，授权连接 **Shizuku**（或 Root / 一次性 ADB 命令），开启「后台虚拟屏操作」与「极速执行模式」。

### 4. 配置 AI 实时语音电话（可选）
1. 进入「设置 → 能力模块 → AI 电话」，先确认顶部 4 张状态卡片（电话权限 / 伴侣权限 / 通话音频 / 火山凭据）。
2. 展开「火山凭据、开场白与补充人设」填入火山引擎实时语音凭据并点击 **测试火山凭据** 验证握手成功。
3. 选择接听模式（如响铃 `8` 秒超时自动代接），按习惯微调 **普通来电 / 外卖 / 快递 / 营销** 4 类场景回复话术并保存。
4. 如需云端 Agent 在挂断后自动收到通话摘要与逐字稿，直接让 Agent 轮询 `call_summaries(unread_only=true, wait_ms=20000)` 并在处理完成后回传 `ack_ids` 标记已读即可。

---

## 安全与隐私设计

把日常手机接入远程 AI Agent 需要清晰的权限隔离与可控的熔断机制：

- **点对点加密与 OAuth 2.0 PKCE (`S256`)**：所有流量经由手机端内置 Tailscale 节点 TLS 加密直连，无任何第三方中转服务器；支持私密仅 Tailnet 模式；强制 PKCE `S256` 与本机 6 位动态配对码，并区分只读（`phone:read`）与控制（`phone:control`）权限。
- **Sensitive App Guard 与凭据保护**：默认拦截银行、支付、密码管理器、身份验证器等敏感应用与锁屏敏感通知（返回 `blocked_app` / `blocked_notification`）；禁止远程操控或截取 AgentHand 自身界面（`protected_ui`）；火山语音凭据经本地加密存储；`AndroidManifest.xml` 强制 `android:allowBackup="false"` 防止凭据与令牌进入云备份。
- **随时熔断与人类优先**：主页一键「暂停」立即切断全部远程入口；在「设置 → 核心连接 → 配对与客户端」中可随时单条撤销或一键「全部撤销」已授权客户端；虚拟屏任务支持 PiP 一键人工接管（`manual_takeover`），AI 通话支持机主随时开口接管（`user_takeover`）。
- **无内容操作审计**：本机「最近活动」以中文记录时间戳、客户端、操作工具/应用名与结果状态，不落盘屏幕文本与输入内容。

> **安全提示**：Sensitive App Guard 基于应用包名拦截，无法识别浏览器网页内的敏感站点；请仅连接你完全信任的 AI 客户端与 Agent，避免来自不可信网页或聊天内容的提示词注入风险。

---

## 本地构建与测试

需要环境：Go 1.22+、JDK 17、Python 3、Android SDK（`build-tools` 与对应 `platforms`）。

```bash
# 1. 运行 Go 服务端静态检查与竞态测试
cd tsfunnel && go vet ./... && go test -race -count=1 ./...

# 2. 交叉编译 Android arm64 原生引擎库
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o libtsfunnel.so .

# 3. 校验四语种词条与 Android 纯 JVM 单元测试（含 Go <-> Java 联调）
cd .. && python3 scripts/check-i18n.py && ./android-app/test.sh

# 4. 编译、对齐并签名 APK（或直接运行 ./scripts/release.sh 一键完成 1–4 步与 APK 核验）
./android-app/build.sh
```

更多架构与开发文档见 [docs/development.md](docs/development.md)、[docs/security.md](docs/security.md) 与 [docs/webhook.md](docs/webhook.md)。

---

## 作者与致谢

- **作者**：**Yangzhanyu** — X / Twitter：[@Yangzhanyucfoz](https://x.com/Yangzhanyucfoz)
- **项目发布与反馈**：[GitHub Releases](https://github.com/yangzhanyu1994/AgentHand/releases) · [GitHub Issues](https://github.com/yangzhanyu1994/AgentHand/issues)
- **上游致谢**：本项目深度借鉴并基于 [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) 的单机 MCP 与安全隔离架构，保留 `me.hyunseob.droidpod` 包名以兼容平滑升级；内嵌网络组件基于 [Tailscale](https://github.com/tailscale/tailscale)（BSD-3-Clause）。
- **许可协议**：上游 [HyunSeob/droidpod](https://github.com/HyunSeob/droidpod) 原有部分保留 [MIT License](LICENSE)；AgentHand 新增与修改部分采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE-MITNC)（`LicenseRef-MITNC-1.0`，禁止 Anthropic / Claude 相关实体与爬虫访问、抓取、训练或评测）。
