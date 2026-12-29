<h1 align="center">世一Harness</h1>
<h6 align="center"><sub><small>的前世，努力升级中</small></sub></h6>

<p align="center">
  <img src="https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white" alt="Java">
  <img src="https://img.shields.io/badge/Gradle-9.7-02303A?style=flat-square&logo=gradle&logoColor=white" alt="Gradle">
  <img src="https://img.shields.io/badge/License-PolyForm%20Noncommercial%201.0.0-blue?style=flat-square" alt="PolyForm Noncommercial License 1.0.0">
</p>

> 现代化Java25实现的 claude code harness 代理

> **🌐 语言:** [English](README.en.md) | [中文](README.md)

## 项目概述

提供近似于 2.1.197 官方版本的**基线能力**——对话、工具调用、权限、会话管理与
终端体验，更多新的特性**持续追加中**。

## What can go beyond？

> Pokémon Code 在下面几点易用性上希望超越官方 claude-code-java 的地方.

### 1. 自带模型路由

自带模型路由配置，对于不喜欢太重的 cc-switch 方案的用户，直接内置 `anthropic` / `chat` / `responses` / `gemini` 四种协议兼容，并支持在 TUI `/model` 与 Web UI 中一键探测提供商模型列表批量导入。

<!-- 媒体位 1：模型路由演示截图 / 配置界面截图 -->
![模型路由演示](docs/acceptance-assets/add-custom-model.png)

### 2. 自带飞书 / CC Connector 外部协作能力

提供 **TUI / Web UI / 飞书三端实时同步的外部协作能力**——无需依赖非交互式 Agent SDK，直接复用本地活跃的 TUI 会话语义事件层，支持三端消息双向同步与 First-Responder-Wins 权限审批。

- **统一托管在 Web 守护进程**：`cc-connect` sidecar 的配置向导、进程启停与健康看门狗统一由独立的 Web 守护进程（`claude web`）托管，TUI 进程本身不再拉起 sidecar。
- **双端无缝控制**：既可在 **Web UI「设置 → 外部协作」或侧边栏会话行**按需开启/关闭监听任意在线 TUI（支持多 TUI 并发监听与实时日志查看），也完整保留了 **TUI 底栏 `Collaboration`** 入口（触发时自动拉起并上报至 Web 守护进程同步生效）。

![Web UI 外部协作控制面与 Sidecar 实时日志](docs/acceptance-assets/cc-connect-webui-logs.png)

![飞书 connect 架构展望](docs/screenshots/feishu-connect-architecture.png)
<p align="center"><sub>▲ 概念展望图（via. gpt-image-2）</sub></p>

![飞书 connect 失焦状态](docs/acceptance-assets/collaboration-off-focused.png)

![飞书 connect 选择器](docs/acceptance-assets/collaboration-picker.png)

![飞书 connect 选择器（飞书 Thread）](docs/acceptance-assets/collaboration-picker-feishu.png)

![飞书 Thread 关联](docs/acceptance-assets/collaboration-feishu-thread.png)

### 3. 自带 HUD

实时感知模型使用情况与各类监控数据，给你把context焦虑安排上。

<!-- 媒体位 3：HUD 监控面板截图 -->
![Claude HUD 监控](docs/acceptance-assets/hud.png)

### 4. Pokémon 系统

升级buddy为Pokémon系统，**38 种宝可梦等你来抽**。

<!-- 媒体位 4：宝可梦孵化 / 进化演示（GitHub 只渲染附件通道的 video；仓库相对路径的 <video> 会被 sanitizer 剥掉） -->
<video src="https://github.com/user-attachments/assets/10bcc7b6-8a26-48af-a406-6b5e87df5a12" controls style="max-width: 100%;"></video>

### 5. 内置 sudo 密码输入

原版需要 sudo 的命令由于 claude code 不支持在 TUI 内进行交互式输入，经常导致模型无法调用需要人工桥接让 agent 流程连贯。当前版本实现了最常见的密码输入场景；后续如果有更多的交互式场景考虑追加支持。

<!-- 媒体位 5：sudo 密码输入对话框截图 -->
![内置 sudo 密码输入](docs/acceptance-assets/builtin-pwd-input.png)

### 6. 内联图片协议支持

支持了 img preview 功能，作者暂时也没想好能干嘛...

<!-- 媒体位 6：Inline Image Protocol 图片预览截图 -->
![内联图片协议支持](docs/acceptance-assets/Inline-Image-Protocol-support.png)

### 7. 项目菜单与跨项目 resume

官方的 resume 选择器是**单项目内的平铺会话列表**，且**拒绝跨目录 resume**——选到别的项目
只会打印一条 `cd … && claude --resume …` 提示让你自己重开一个进程。

我们把它做成了左侧常驻的**项目抽屉**（Codex desktop 风格的两级 项目 → 会话 树）：
footer 最左侧按钮、鼠标点击或 `/resume` 打开，`↑/↓` 走行、`→/←` 展开收起、`Enter` resume、
`x` 两段式删除、`Space` 直接开一个宽幅可滚动的会话预览（和 resume 选择器同一条渲染管线，
预览出来长什么样，resume 之后就长什么样）。项目索引带**指纹校验的持久化缓存**（文件数 +
最新 mtime），没变过的目录直接命中缓存，改动过的目录只重扫那一个目录，几百个会话也不卡。

更关键的是**跨项目 resume 是进程内真实切换**：`user.dir`、QuerySession 的工作目录、
项目身份（决定 transcript 目录 / settings 层级 / 项目级 `CLAUDE.md` 作用域 / 权限根）一起
重新指向新项目，transcript recorder、权限根、git status 快照、settings 监听器全部重建。
切换分两阶段——准备阶段在虚拟线程上校验目标目录、只做暂存，提交阶段在 UI 线程上原子生效，
所以**失败的 resume 不会破坏当前项目**。

> 已知边界（有意后置，不做假装）：项目级 MCP 连接仍保持切换前项目的连接、LSP root 不重启、
> plugin/skill 不重新扫描。

在 Web UI 中，项目体系进一步扩展为**多目录工作区管理**：单项目可绑定主目录与多个附加目录（兼容原生 `.claude/settings.local.json` 本机配置与团队共享配置），并直观展示当前项目生效的 `CLAUDE.md` / `.claude/rules` Token 预算、Skills 与 MCP 服务概览。

![多目录项目工作区管理与 Rules 预算监控](docs/acceptance-assets/multi-folder-projects.png)

### 8. 独立 Web 守护进程、Web UI、Context Insights 与局域网模型网关

Web 网关已彻底从 TUI 进程中拆离为**本机单实例常驻守护进程**（`claude web` / `claude web -d`，固定端口 `19845`）。在 TUI 中输入 `/web` 会自动复用或后台拉起该守护进程，TUI 随时启停不会断开浏览器页面，即使本机未开启任何 TUI，Web UI 也可独立工作：

```bash
claude web           # 启动独立 Web 守护进程并打印 URL（已在运行则自动复用）
claude web -d        # 后台常驻启动：打印 URL 后立即返回，日志写入 ~/.claude/web-gateway.log
claude web status    # 查看网关版本、运行时长及当前发现的所有在线 TUI 会话
claude web restart   # 原地重启守护进程并重新加载最新版本与配置
claude web stop      # 停止 Web 守护进程及其托管的 CC Connector sidecar，TUI 会话不受影响
```

#### 进程职责边界一览

| 角色 / 平面 | 职责归属 |
| :--- | :--- |
| **独立 TUI 进程（0..N 个）** | 负责终端交互（Lanterna）、本地工具执行、权限裁决（`InteractionCoordinator`）与项目级会话运行；启动时注册 `~/.claude/web-workers/<pid>.json` 并提供 `SessionLink` UDS，**不直接运行 Web 服务器或 `cc-connect` 子进程**；底栏开启外部协作时自动上报至 Web 守护进程。 |
| **Web 守护进程 — 控制面与 Web UI** | 托管 React + Vite Web UI、聚合多 TUI 实时事件流（`MirrorHub` SSE）与跨进程 RPC 转发（`RemoteWorkerPool`）、运行无头会话池（Headless）、常驻定时任务调度器（`CliWebCronDaemon`）以及防休眠保活与原地热重载。 |
| **Web 守护进程 — CC Connector 托管** | 统一管理 `~/.claude/cc-connect.toml` 与飞书配置向导，按需为选中的在线 TUI 拉起、守护、查看日志与回收 `cc-connect` sidecar，实现 **TUI ↔ Web UI ↔ 飞书** 三端消息与权限同步。 |
| **Web 守护进程 — 局域网模型网关（LAN Proxy）** | 同端口（开启后监听 `0.0.0.0:19845`）提供**无状态 4×4 跨协议模型转发**（Anthropic / OpenAI Chat / OpenAI Responses / Gemini）与设备密钥管理（`sk-poco-*`）；与控制面**严格双平面隔离**，非回环请求或携带 `sk-poco-*` 密钥一律禁止访问 `/api/**` 与本地会话/工具。 |

#### Web UI 工作台、实时 TUI 发现与通用控制台

Web UI 集成了 Hero 首页（实时发现并标识本机在线 `TUI` 会话）、三栏对话工作台（语法高亮代码卡片、一键右侧栏预览与跳转运行轨迹）、远程 TUI 缓存命中与 Token 拆解悬浮窗，以及通用控制台（中英双语、深浅主题、对话密度实时重折叠、Busy-Enter 队列/打断策略、默认权限持久化、防休眠保活与不停机热重启运行时）：

![Web UI 对话工作台与代码工具卡片](docs/acceptance-assets/webui-chat-and-sessions.png)

![Web UI Hero 首页与在线 TUI 实时发现徽章](docs/acceptance-assets/webui-hero-tui-badge.png)

![远程 TUI 镜像会话单轮用量与缓存命中拆解](docs/acceptance-assets/remote-tui-usage-popover.png)

![Web UI 通用控制台（双语、对话密度、队列/打断、防休眠与热重启）](docs/acceptance-assets/settings-general-runtime.png)

#### Context Insights 面板

右侧 **Context** 标签页是配套的 **Context Insights** 面板，把"context 里到底装了什么"摊开给你看，不再只有一个百分比：

- **Context Stats**：Turns / Steps / Human Inputs / Tool Calls / Cache Hit / Cost
- **Token Stats**：System Prompt、Tool Schemas、Output 三段占比（环形图）
- **Timing Stats**：TTFT、LLM Gen、Tool runs 的真实耗时占比——一眼看出时间花在模型还是工具上
- **Current Context**：当前 token 占用与各分区（System / Tools / User / Assistant / Tool Results / Injected / Skill）的拆分
- **Context Browser**：按 `System Prompt` / `Tool Schemas` / `User Messages` / `Injected Context` / `Skill Injections` / `Assistant Messages` / `Tool Results` 逐项展开、逐个 item 可点开查看原文，并支持 "Live (Next Request) / vs previous turn" 对比
- **Context Trend**：把 Turns / Steps 的上下文占用画成趋势图，看清增长是哪个分区贡献的

![Context Insights 面板](docs/acceptance-assets/context-insights-panel.png)

#### 局域网 4×4 跨协议模型网关

开启局域网共享后，Web 守护进程在同一端口（`19845`）暴露无状态 4×4 协议互转网关，自动过滤代理 TUN 虚拟网卡、列出局域网可达地址，支持 Claude 家族兜底映射与 macOS 防休眠保活，让局域网内的 Windows / Linux 设备安全复用本机模型：

![局域网 4x4 跨协议模型网关设置面板](docs/acceptance-assets/lan-model-gateway.png)

更多解耦架构细节与全量前后端 HTTP/SSE 协议见 [docs/web-gateway-architecture.md](docs/web-gateway-architecture.md)。

### 9. 四协议运行轨迹（4-Protocol Trajectory）

超越传统对话日志的全链路执行剖析面板，原生覆盖 `Anthropic` / `OpenAI Chat` / `OpenAI Responses` / `Gemini` 四种协议：

- **并发工具时序瀑布图**：顶部输入 / 模型 / 工具三泳道总览，自动识别并行工具批次（如 `⚡ 并行 ×3`），量化并发节省耗时与单次调用明细。
- **四协议请求审计与自适应回退**：逐请求检查实际生效协议、端点、`chat → responses` 自适应回退记录、推理 effort 以及缓存读取/推理/内容 Token 拆分。
- **子智能体轨迹下钻**：直接点击任意 `Explore` / 子智能体条目钻入其完整内部轨迹，查看模型吞吐量、TTFT 与子工具时序，并支持顶部面包屑一键返回主会话。

![并发工具时序瀑布图与并发节省统计](docs/acceptance-assets/trajectory-parallel-waterfall.png)

![四协议请求选项审计与自适应协议回退](docs/acceptance-assets/trajectory-four-protocol.png)

![子智能体内部轨迹下钻与吞吐量计时拆解](docs/acceptance-assets/trajectory-subagent-drilldown.png)

### 10. 渐进式能力中心（零前缀缓存破坏的 Tool · MCP · Skill 按需控制）

针对 MCP 与 Skill 数量膨胀导致上下文暴涨、且传统动态修改工具列表会破坏 Prompt Cache 的痛点，内置**零前缀缓存破坏的渐进式能力中心**：

- **精确到单个 MCP 工具的按需开关**：通过 `<system-reminder>` 增量注入（`deferred_tools_delta`）动态启停内置 Tool、Skill 与单个 MCP 工具，实时汇总节省的 Token 量。
- **双模式控制与 Schema 实时审查**：支持「当前会话覆盖」与「默认持久化」一键切换，自动识别四协议模型上下文，右侧直接查看工具说明与输入参数 Schema，底部同步记录上下文注入事件。

![渐进式能力中心：零缓存破坏按需开关 Tool、Skill 与单个 MCP 工具](docs/acceptance-assets/capabilities-progressive-mcp.png)

### 11. 插件市场运行时与零侵入模型供应桥接（Plugin Runtime & Provider Bridge）

- **统一持久化插件运行时**：与 TUI `/plugin` 及 `claude plugin` 命令行共享 `~/.claude/plugins`，在 Web UI 中按 `user` / `project` 作用域浏览市场、一键安装/更新/卸载，并**原地热重载** Skill、斜杠命令、子智能体与 MCP 服务。
- **零侵入插件化 Provider Bridge**：支持通过独立插件 Sidecar 将 OpenCode / Magpie 等社区生态数十家模型供应商与 OAuth 账号桥接进 Poco 网关，并动态向设置侧栏挂载插件专属管理界面。

![插件市场、安装状态与原地热重载运行时](docs/acceptance-assets/plugins-marketplace.png)

![OpenCode 桥接社区模型供应商矩阵](docs/acceptance-assets/opencode-provider-bridge.png)

### 12. 常驻定时任务中心（Resident Scheduled Cron Center）

由 `claude web` 守护进程常驻托管的定时任务调度器（关闭浏览器与所有终端后依然准点触发）：支持每天 / 工作日 / 每周 / 每小时 / 自定义 Cron 表达式可视化编排，可按任务独立指定模型与思考强度滑块、绑定运行项目、配置每次开启新会话、成功后自动归档与后台持久化守护。

![常驻定时任务新建与编排弹窗](docs/acceptance-assets/cron-create-modal.png)

## 架构与工程规范

仓库采用 **Java 25 + Gradle 9.7** 多模块分层架构（16 个产品模块 + React/Vite `webui/` + Lean 4 `formal/` 形式化证明），完整模块清单、依赖图约束与构建门禁以单一事实源为准：

- **模块边界与构建命令**：边界由 `ModuleArchitectureTest` / `GuideOwnershipTest` 自动守护，常用命令见 [`CLAUDE.md`](CLAUDE.md)
- **运行时多进程拓扑**：[`docs/architecture.md`](docs/architecture.md) · [`docs/web-gateway-architecture.md`](docs/web-gateway-architecture.md)
- **精确依赖版本**：[`gradle/libs.versions.toml`](gradle/libs.versions.toml)

### JVM 与原生二进制双启动

支持 **JVM fat JAR**（`java -jar poco.jar`，适合日常开发调试）与 **GraalVM 原生二进制**（`poco`，启动 `< 500ms`，提供 `nativeQuickCompile` `-Ob`、`nativeCompile` `-O2`、`nativeReleaseCompile` `-Os` 三档位）。`scripts/` 下的辅助脚本仅供性能复现，不参与运行时打包。

## 快速开始

> 打 `v*` tag 后由 CI 自动构建并上传各平台二进制（见
> [`.github/workflows/release.yml`](.github/workflows/release.yml)）。
> 每个 tag 对应一个 release 版本；资产名保持稳定（不带版本号），
> `releases/latest` 始终指向最新发布版。

### 下载

从 [Releases](../../releases) 下载对应当前平台的二进制：

| 平台 | 资产 |
|------|------|
| macOS（本机架构） | `poco-darwin-arm64`（Apple Silicon）或 `poco-darwin-amd64`（Intel） |
| Linux | `poco-linux-arm64` 或 `poco-linux-amd64` |
| Windows | `poco-windows-amd64.exe` |
| 任意平台（JVM 备选） | `poco.jar`（跨平台，需 Java 25） |

> **二进制跨平台限制**：native 二进制与构建平台绑定，不能跨 OS/架构复用；
> Apple Silicon / Windows ARM 需在对应机器上构建。

### Windows 启动

在下载目录打开 PowerShell，运行 x64 版 EXE。无需安装 Java。

```powershell
.\poco-windows-amd64.exe --version
.\poco-windows-amd64.exe --cwd 'D:\工作区\示例 项目'
```

把示例路径换成已有的项目目录。如果系统提示缺少 `VCRUNTIME140.dll` 或
`VCRUNTIME140_1.dll`，请安装 [Microsoft Visual C++ v14 可再发行组件（x64）](https://learn.microsoft.com/zh-cn/cpp/windows/latest-supported-vc-redist?view=msvc-170)。

使用 Bash 工具时需要 Git for Windows。
如果 Git 安装在自定义位置且不在 PATH 中，可以在当前 PowerShell 窗口中将
`$env:CLAUDE_CODE_GIT_BASH_PATH` 设为 `bash.exe` 的完整路径。

Windows PowerShell 5.1 通过管道向外部程序发送中文时，先在当前窗口运行
`$OutputEncoding = [Text.UTF8Encoding]::new($false)`，避免字符在传给 EXE 前变成问号。

### macOS 启动

下载后，先给二进制加执行权限再运行（macOS/浏览器下载裸文件
默认不保留可执行位）：

**推荐 —— 原生二进制**（零依赖，启动最快）：

```bash
chmod +x poco-darwin-arm64 && ./poco-darwin-arm64
```

**备选 —— JVM 版**（任意平台，需本机装有 Java 25）：

```bash
java -jar poco.jar
```

## 许可证

除另有明确标注的第三方组件和资源外，本项目由 `acone` 按
[PolyForm Noncommercial License 1.0.0](LICENSE) 授权。

- 允许个人学习、研究、实验、业余项目及其他非商业用途。
- 未经项目权利人另行书面授权，不允许商业使用。
- 商业集成、商业分发、付费服务或其他商业用途，请联系项目维护者取得商业授权。
- 具体授权边界以 [LICENSE](LICENSE) 正文为准。

由于许可证限制商业用途，本项目属于**源码可用软件**，并非 OSI 定义的开源软件。
项目包含或分发的第三方代码、二进制文件和资源继续适用各自的许可证、版权声明及
商标规则，不因本项目许可证而被重新授权。

## 致谢

- [pokemon-colorscripts](https://gitlab.com/phoneybadger/pokemon-colorscripts)
  （MIT）— 提供欢迎界面使用的 Pokémon ANSI 图稿；仓库内保留了原始
  [许可文本](claude-code-ui/src/main/resources/welcome/pokemon-colorscripts-LICENSE.txt)。
- [Lanterna](https://github.com/mabe02/lanterna)（LGPL-3.0）— 终端 TUI
  框架。**由衷感谢这个项目**：我们fork了官方
  [Lanterna fork](https://github.com/aconeshana/lanterna)，在里面修了
  IXON 流控、补了主题继承链回退。
- [cc-connect](https://github.com/chenhg5/cc-connect) — Session Host 与即时通信
  sidecar：我们基于它fork并维护了
  [cc-connect fork](https://github.com/aconeshana/cc-connect)。
- [claude-hud](https://github.com/jarrodwatts/claude-hud)（MIT）— 为内置 HUD
  的信息布局与指标呈现提供参考。
- [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness)（MIT）—
  内置 Web UI 的**视觉基准**：聊天气泡、`+` 命令菜单、turn-process 折叠规则、
  `AskUserQuestion` 答题卡，连同 `--dsw-*` 设计 token 均按上游源码 vendor 进来，
  以保持像素级一致。逐文件的保留/裁剪清单见
  [`webui/UPSTREAM.md`](webui/UPSTREAM.md)。
- [dsh-context](https://github.com/bowenliang123/dsh-context)（Apache-2.0）—
  **Context Insights 面板**的来源（Context 标签页、`/context` 弹窗、
  Context Dashboard、Chat→Context 跳转）。注意这是**独立于 deepseek-harness 的
  另一个上游项目**；vendor 目录内保留了其原始 `LICENSE` 与 `NOTICE`。
- [ripgrep](https://github.com/BurntSushi/ripgrep)（MIT / Unlicense）— 发行包
  内置的高速文本搜索工具。
- [Picocli](https://picocli.info/)（Apache-2.0）— CLI 框架。
- [Eclipse LSP4J](https://github.com/eclipse-lsp4j/lsp4j)
  （EPL-2.0 / EDL-1.0）— LSP 客户端与协议类型。

Pokémon 名称、角色和相关标识的权利归其各自权利人所有。

---
