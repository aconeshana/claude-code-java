# Web UI & TUI 解耦架构与前后端交互 API 全景指南

本文档梳理近期将 `webui/`（前端工程）、`claude-code-gateway`（嵌入式 HTTP+SSE 网关）与 `claude-code-ui`（Lanterna 终端 TUI）彻底解耦后的**模块边界、多进程拓扑、跨进程 IPC 机制，以及前后端全量 HTTP/SSE 交互协议**。

完整的机器可读接口定义同步维护于仓库根目录的 [openapi.yaml](../openapi.yaml)。

---

## 1. 解耦设计核心原则

解耦分**编译期模块隔离**与**运行期进程独立**两个层面落地：

1. **编译期零耦合（Port/Adapter 边界）**：
   - `webui/` 是独立的 React + TypeScript + Vite 单页应用，构建产物作为静态资源打包进 `claude-code-app`，与 Java 终端渲染代码无任何交叉。
   - `claude-code-gateway` 仅依赖 `core`、`runtime`、`api`、`session`，**不依赖 `claude-code-ui`（Lanterna）、`claude-code-tools` 或 `claude-code-services`**。所有宿主能力均通过 `Gateway*Port` 窄接口注入，由 `claude-code-cli` 组合根负责装配。
2. **运行期单实例网关 + 多进程 Worker 拓扑**：
   - **单实例常驻网关（`poco web` / `poco web -d`）**：独占本机固定端口 `19845`（测试可通过 `CLAUDE_WEB_PORT` 覆盖），在 `$CLAUDE_CONFIG_DIR/web-gateway.json` 发布发现记录与一次性启动 Token。即使本机**未打开任何 TUI 终端**，Web UI 也可独立完成新建/恢复无头会话（`CliHeadlessGatewaySessions`）、执行常驻定时任务（`CliWebCronDaemon`）以及充当局域网多协议模型网关（`LanModelProxyHandler`）。
   - **任意数量的独立 TUI 进程**：每个交互式 TUI 启动时通过 `SessionLinkServer.Config.adaptive(...)` 自适应建立本地 IPC 端点——优先绑定私有 Unix Domain Socket（macOS / Linux / 现代 Windows `afunix.sys`），当 Windows 路径超过 100 字节上限或缺失 `afunix.sys` 时自动无缝降级为仅回环 `tcp://127.0.0.1:0` 随机端口，并通过 `OwnerOnlyPermissions`（Unix `0600`/`0700` 或 Windows NTFS 单用户 Owner DACL）将端点与一次性密钥原子注册至 `$CLAUDE_CONFIG_DIR/web-workers/<pid>.json`。网关内的 `RemoteWorkerPool` 每秒扫描该目录并维护长连接，TUI 可随时独立启停而不断开浏览器页面。
3. **前后端读写分离（Command / Mirror Split）**：
   - **写链路（Command）**：前端提交对话轮次时调用 `POST /v1/messages`（携带 `metadata.session_id`），网关受理入队后前端立即关闭该次 POST 响应体，不在 POST 流上做 UI 渲染。
   - **读链路（Query / Mirror）**：前端通过单条全局长连接 `GET /api/events?token=...`（`MirrorHub`）统一接收本机所有活跃 TUI 会话与已打开无头会话的实时流式增量、工具生命周期、权限审批卡片及会话变更通知，并利用环形缓冲区（Ring Journal）与 `Last-Event-ID` 实现断线无损续传。

---

## 2. 全局系统架构图

```mermaid
flowchart TB
    subgraph BrowserPlane["浏览器前端平面 (webui/ React + Vite)"]
        UI_Chat["对话流 · Todo 看板 · Composer<br/>(/ / @ 补全 · 思考强度滑块 · 附件上传)"]
        UI_Left["左侧导航栏<br/>(多项目会话树 · 会话搜索与重命名/分叉/归档)"]
        UI_Right["右侧多标签停靠栏 (ui-dockkit)<br/>(Guide · 工作区文件树/预览 · Review Diff · Subagent · Shell)"]
        UI_Settings["设置与观测面板<br/>(通用 · 权限 · 模型发现 · 定时任务 · 插件 · 协作 · 局域网网关 · Context · Trajectory)"]
        UI_Client["API 层 (client.ts + events.ts)<br/>Bearer Launch Token + EventSource(/api/events)"]
        UI_Chat & UI_Left & UI_Right & UI_Settings --> UI_Client
    end

    subgraph LanClients["局域网跨设备客户端平面 (Windows / Linux / 其它 JCC / Codex / Gemini CLI)"]
        LAN_Peer["外部 LLM 客户端<br/>持 sk-poco-* 设备密钥访问 0.0.0.0:19845"]
    end

    subgraph GatewayProcess["Web 网关宿主进程 (claude-code-gateway @ :19845)"]
        AuthGate["双平面安全门禁 (GatewayServer.route)<br/>1. 非回环 IP 或带 sk-poco-* 强制分流至 LanModelProxyHandler<br/>2. 回环请求校验 Launch Token + DNS Rebinding 防护"]

        subgraph ControlAndMirror["Web UI 控制面与镜像中心"]
            StaticSrv["GatewayStaticFiles<br/>(/, /webui/**)"]
            Mirror["MirrorHub + ContextTimelineLedger<br/>(GET /api/events 环形重放日志 + 瞬态 Delta 广播)"]
            TurnEntry["三协议会话轮次入口<br/>(POST /v1/messages · /v1/chat/completions · /v1/responses)"]
            RestHandlers["领域 REST Handlers<br/>(Sessions · Subagents · Shells · Workspace · Diff ·<br/>Settings · Models · Schedule · Runtime · Permissions · LAN Admin)"]
        end

        subgraph LanDataPlane["无状态局域网模型代理平面 (严禁触碰 SessionHost / 本地工具)"]
            LanProxy["LanModelProxyHandler + ProtocolWireCodec<br/>(Anthropic ↔ Chat ↔ Responses ↔ Gemini 4x4 双向流式互转)"]
        end

        subgraph InProcessEngines["网关进程内执行引擎 (无 TUI 时亦可独立运行)"]
            HeadlessPool["CliHeadlessGatewaySessions<br/>(按需装配 QuerySession 无头会话池)"]
            CronDaemon["CliWebCronDaemon<br/>(常驻 Cron 调度器 + macOS 通知)"]
            CCManager["CliCcConnectManager<br/>(统一托管 cc-connect sidecar 与飞书向导)"]
        end

        RemotePool["RemoteWorkerPool<br/>(每秒扫描 web-workers/*.json · 维护 RemoteWorkerFeed)"]
    end

    subgraph CcConnectSidecars["Web 守护进程托管的 CC Connector 子进程群 (按需启停)"]
        CC1["cc-connect (绑定 TUI #1)"]
        CCN["cc-connect (绑定 TUI #N)"]
    end

    subgraph TuiProcesses["独立终端进程群 (0..N 个并行 TUI 实例，不再自启 cc-connect)"]
        TUI1["poco TUI 进程 #1 (项目 A)<br/>Lanterna UI + SessionLinkServer + WebGatewayCollaborationBridge"]
        TUIN["poco TUI 进程 #N (项目 B)<br/>Lanterna UI + SessionLinkServer + WebGatewayCollaborationBridge"]
    end

    subgraph StorageAndUpstreams["共享本地持久化层 ($CLAUDE_CONFIG_DIR) 与上游大模型"]
        DiskState["~/.claude/<br/>├── web-gateway.json (网关单实例锁与 URL)<br/>├── web-workers/&lt;pid&gt;.json (TUI UDS / tcp://127.0.0.1 注册表)<br/>├── projects/&lt;cwd&gt;/&lt;sessionId&gt;.jsonl (主会话与 Subagent 记录)<br/>├── settings.json · model.json · scheduled_tasks.json<br/>└── gateway.json (0600 / NTFS Owner-Only 局域网网关配置与密钥)"]
        Upstreams["上游模型提供商 (CustomModelRoutingClient)<br/>Anthropic · OpenAI Chat · OpenAI Responses · Google Gemini"]
    end

    UI_Client -- "HTTP REST + SSE (127.0.0.1:19845)" --> AuthGate
    LAN_Peer -- "HTTP+SSE (/v1/*, /v1beta/*)" --> AuthGate

    AuthGate -- "回环 + Launch Token" --> StaticSrv & Mirror & TurnEntry & RestHandlers
    AuthGate -- "外部 IP 或 sk-poco-* 密钥" --> LanProxy

    TurnEntry & RestHandlers -- "本地无头会话" --> HeadlessPool
    RestHandlers -- "定时任务管理/立即运行" --> CronDaemon
    RestHandlers -- "CC Connector 启停/日志/飞书向导" --> CCManager
    CCManager -- "spawn / supervise / stop" --> CC1 & CCN
    CC1 -- "UDS SessionLink (直连)" --> TUI1
    CCN -- "UDS SessionLink (直连)" --> TUIN
    TUI1 -. "底栏开启/关闭外部协作上报" .-> AuthGate
    CronDaemon -- "触发轮次" --> HeadlessPool
    TurnEntry & RestHandlers -- "远端 TUI 拥有的会话" --> RemotePool
    RemotePool -- "UDS 或 tcp://127.0.0.1:0 双模 IPC<br/>(SessionLink NDJSON RPC + 实时事件流)" --> TUI1 & TUIN
    TUI1 & TUIN -- "语义事件上行" --> Mirror
    HeadlessPool -- "语义事件上行" --> Mirror

    RestHandlers & HeadlessPool & TUI1 & TUIN & LanProxy --> DiskState
    HeadlessPool & TUI1 & TUIN & LanProxy --> Upstreams
```

---

## 3. 核心交互时序：读写分离、跨进程 TUI 转发与双端权限抢答

```mermaid
sequenceDiagram
    autonumber
    participant Web as "Web UI (Browser)"
    participant GW as "GatewayServer (:19845)"
    participant Hub as "MirrorHub (/api/events)"
    participant Pool as "RemoteWorkerPool (UDS / Loopback TCP Client)"
    participant TUI as "独立 TUI 进程 (SessionLinkServer)"

    Note over Web,TUI: 阶段一：页面初始化与跨进程会话发现
    TUI->>GW: 启动时原子写入 ~/.claude/web-workers/<pid>.json (UDS 路径或 tcp://127.0.0.1:<port> + token)
    Pool->>TUI: 扫描发现并连接 SessionLink 端点 (UDS 主选 / 回环 TCP 自动降级)，订阅实时事件流
    Web->>GW: GET /api/events?token=... (建立长连接，支持 Last-Event-ID 续传)
    GW-->>Web: SSE 连接就绪
    Web->>GW: GET /api/sessions?per_project=5
    GW->>Pool: 合并磁盘 JSONL 历史目录 + 所有在线 TUI / Headless 活跃状态
    GW-->>Web: 返回分组项目树 projects[] (标记 active / running / remote / headless_open)

    Note over Web,TUI: 阶段二：从 Web UI 向正在运行的远端 TUI 会话发消息（或 Steer 插话）
    Web->>GW: POST /v1/messages (Bearer Token, metadata.session_id = TUI 会话 ID)
    GW->>Pool: submit(sessionId, prompt + base64 图片/文档附件)
    Pool->>TUI: SessionLinkFrame (turn.submit)
    GW-->>Web: 200 OK (Web 端立即 response.body.cancel() 释放写连接)
    TUI-->>Pool: 产生 turn.started / output.thinking.delta / output.text.delta
    Pool-->>Hub: 汇聚并打上 session_id (瞬态帧 id=0，定稿帧写入环形日志 id=N)
    Hub-->>Web: SSE 实时推送增量与工具状态，TUI 终端与 Web 页面同步滚动

    Note over Web,TUI: 阶段三：工具权限审批（First-Responder-Wins 双端同步）
    TUI-->>Pool: InteractionCoordinator 挂起Bash/Edit，发出 permission.asked(request_id)
    Pool-->>Hub: 广播 permission.asked 帧
    Hub-->>Web: Web UI 弹出权限审批卡片（终端 TUI 同时显示内联确认框）
    Web->>GW: POST /api/permissions/respond { request_id, session_id, behavior: "allow" }
    GW->>Pool: respondInteraction(sessionId, payload)
    Pool->>TUI: 唤醒挂起的工具执行线程并消掉终端确认框
    TUI-->>Hub: 发出 permission.resolved(request_id) + tool.started
    Hub-->>Web: 自动收起已处理的权限卡片并继续渲染工具输出
```

---

## 4. 双平面安全隔离与 API 契约源

全量 HTTP 路由与 `MirrorFrame` SSE 事件 Schema 由根目录 [openapi.yaml](../openapi.yaml) 定义，并由 `GatewayOpenApiContractTest` 与 `GatewayServer` / `MirrorHub` 源码做 1:1 自动化契约校验。

### 4.1 鉴权模型与双平面安全隔离

网关在同一个监听端口上严格划分两个互不穿透的安全平面：

| 访问平面 | 触发条件 | 鉴权方式 | 允许访问的路由范围 |
| :--- | :--- | :--- | :--- |
| **Web UI 管理与会话平面** | 源地址为本机直连回环（`127.0.0.1` / `::1`，且无代理转发头）且未携带 `sk-poco-*` 密钥 | `Authorization: Bearer <launch-token>`（SSE 订阅允许 `?token=<launch-token>`），配合 `Host` 头 DNS Rebinding 校验 | `/api/**`、静态页面 `/` & `/webui/**`、以及驱动本地/TUI 会话的 `POST /v1/{messages,chat/completions,responses}` |
| **局域网无状态模型代理平面** | 源地址非本机回环，**或**任意请求头/参数携带 `sk-poco-*` 密钥 | `Authorization: Bearer sk-poco-*`、`x-api-key: sk-poco-*`、`x-goog-api-key: sk-poco-*` 或 `?key=sk-poco-*`（外加可选 CIDR 白名单与 Key 级模型白名单） | **仅限无状态 LLM 转发路由**（`/v1`、`/v1/models`、`/v1beta/models`、`/v1/messages`、`/v1/chat/completions`、`/v1/responses`、`/v1beta/models/{m}:*`）；访问任何 `/api/**` 或 `/webui/**` 一律返回 `403 Forbidden`，且绝不触发宿主 `SessionHost` 或本地工具 |

### 4.2 SSE 事件流分帧规则（`GET /api/events`）

- **单调递增 `id > 0` 的环形日志可重放帧**（支持 `Last-Event-ID` 断线无损续传）：定稿轮次、文本/思考块、工具启停与进度、权限/sudo 审批请求与消卡、会话激活/空闲/错误与任务看板帧。
- **瞬态帧（`id = 0`，仅实时广播不入环）**：`connection.ready`、`output.text.delta`、`output.thinking.delta`、`sessions.changed`、`cc_connect.changed`。

---

## 5. 网关对「远端 TUI 会话 vs 本地无头/历史会话」的路由分流矩阵

由于 Web 工程与 TUI 工程已解耦为独立进程，当 Web UI 操作任意 `session_id` 时，`GatewayServer` 按下表自动决定走**跨进程 Unix Socket 转发（`RemoteWorkerPool`）**还是**网关本地处理**：

| 操作类型 | 当 `session_id` 属于某个正在运行的外部 TUI 进程时 | 当 `session_id` 属于网关无头会话或冷历史记录时 |
| :--- | :--- | :--- |
| **提交消息 / Steer（`POST /v1/messages`）** | 经 Unix Domain Socket `SessionLink` RPC 投递给该 TUI 进程执行 | 投递给网关进程内 `CliHeadlessGatewaySessions`（若尚未打开可先 `open`） |
| **实时流式输出与工具事件（`GET /api/events`）** | `RemoteWorkerFeed` 订阅该 TUI 的 `SessionLink` 事件流并汇聚进 `MirrorHub` | 本地 `SessionEventHub` 直接推入 `MirrorHub` |
| **中断轮次（`POST /api/session/cancel`）** | 经 Unix Socket 触发该 TUI 会话的 `cancelTurn` | 调用本地无头 `QuerySession` 的取消控制器 |
| **读写模型 / 思考强度 / 权限模式** | 经 Unix Socket 实时读写该 TUI 内存态（终端底栏即时同步变化） | 读写网关进程内会话状态或回退至持久化设置 |
| **权限卡片 / AskUserQuestion 应答** | 经 Unix Socket `respondInteraction` 唤醒该 TUI 内挂起的 `InteractionCoordinator` | 唤醒网关进程内的 `InteractionCoordinator` |
| **历史快照 / 重命名 / Fork / 归档 / 删除** | 网关直接读写共享的 `~/.claude/projects/<cwd>/<id>.jsonl`（带文件锁安全序列化） | 网关直接读写共享的 `~/.claude/projects/<cwd>/<id>.jsonl` |
| **工作区文件树 / 文件预览 / Git Diff** | `RemoteWorkspaceFilePort` 解析该 TUI 注册的工作目录（`workDir`）后受限读取 | 按本地会话记录的 `cwd` 受限读取 |
