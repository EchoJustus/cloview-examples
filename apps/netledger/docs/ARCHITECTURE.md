# NetLedger 总体架构、端云职责边界与 TUN 零干扰采集体系（Layer 2a — `ARCHITECTURE.md`）

- **所属阶段**：Stage 4A（`apps/netledger` — `M0` 架构设计基线，MIT 许可）
- **架构追踪前缀**：`ARCH-001` .. `ARCH-008`
- **关联文档**：[`PRD.md`](PRD.md) · [`TECH_DESIGN.md`](TECH_DESIGN.md) · [`API_SPEC.md`](API_SPEC.md) · [`CONTEXT_MAP.md`](CONTEXT_MAP.md) · [`TEST_PLAN.md`](TEST_PLAN.md)

---

## 1. 应用端大模型的“三明治架构（Sandwich Architecture）”（`ARCH-001`）

在应用端嵌入式大模型工程中，核心原则是**“确定性代码包夹概率性模型（Deterministic Bread, Probabilistic Filling）”**：凡是可用确定性算法实现 `100%` 精确度的数据采集、算术比较、集合运算与原子落盘，一律禁止交给大模型；大模型只被嵌入在“格式异常弹性诊断、开放域陌生域名语义归类、自然语言简报合成”这三块薄切片中，且每一层模型输出都必须经过下游确定性校验器或人类审批门禁。

```mermaid
flowchart TB
  subgraph TopBread["上层确定性切片（Go 宿主被动采集与上下文编译器）"]
    Cap["零干扰流量侦听器 (Adapter A/B/C) -> window-YYYYMMDD-HHMM.tsv"]
    Pre["确定性结构扫描器 (列数校验 / fake-ip 过滤 / <600 tokens 特征摘要编译)"]
    Cap --> Pre
  end

  subgraph EdgeLayer["中间语义层 1：端侧 3B-4B 小模型（高频定时唤醒，零云端成本）"]
    EdgeAudit["任务 (1) 窗口格式与语义合规核验 (JSON Tool Call)"]
    EdgeSkill["任务 (3)/(4) 新域名分类初筛建议 & 本地 skills/*.md 简报生成"]
  end

  subgraph CloudLayer["中间语义层 2：云端高阶大模型（仅异常升级触发，零信任围栏）"]
    Gate["前置合理性审查门禁 (request_audit: 先审端模型请求是否属幻觉/越界)"]
    Plan["受控异常处置器 (data_repair 脏行隔离 | tool_patch 脚本修订提案)"]
    Gate -- "is_valid=true && terminate=false" --> Plan
    Gate -- "is_valid=false -> REJECT_INVALID_REQUEST" --> Halt["原地熔断终止 + 误报审计落盘"]
  end

  subgraph HITLLayer["人工治理锁（Cloview 原生桌面 HITL 门禁）"]
    Banner[":cloview/approval-banner + :cloview/diff-preview (改脚本必经人工批准)"]
    Triage["Tab 2 待办池归组勾选确认 (模型建议不自动写 groups/*.txt)"]
  end

  subgraph BottomBread["下层确定性切片（预置脚本、单调极值引擎与原子文件系统）"]
    Merge["确定性合入引擎 (O(N) 增量更新 + worst_rtt_ms 单调不减 + tmp->fsync->rename)"]
    Fold["PSL eTLD+1 根域名折叠器 -> inbox-unclassified.tsv"]
    Groups["规则集兼容写盘器 -> groups/*.txt (.bak 快照与一键回滚)"]
  end

  Pre --> EdgeAudit
  EdgeAudit -- "compliant (98%+ 常态)" --> Merge
  EdgeAudit -- "anomaly / tool error (<2%)" --> Gate
  Plan -- "data_repair" --> Merge
  Plan -- "tool_patch (暂存至 scripts/staging/)" --> Banner
  Banner -- "patch/approve" --> Merge
  Merge --> Fold
  Fold --> Triage
  Triage --> Groups
  Merge --> EdgeSkill
```

### 1.1 四方职责与绝对物理禁区矩阵

| 参与主体 | 唯一合法输入 | 唯一合法输出 | 工程强项定位 | 绝对物理禁区（Hard Red Lines） |
|---|---|---|---|---|
| **1. Go 确定性宿主与预置脚本** | 代理只读遥测流 / 内核 TCP 表、窗口 TSV、用户 RPC 指令、经 Schema 校验的模型 JSON | 窗口 `.tsv`、`< 600` tokens 摘要、原子更新后的 `domain-ledger.tsv`、`inbox-unclassified.tsv`、`.bak` 快照、图表 PNG+`coordmap` | 精确计时、并发安全、`O(N)` 哈希合并、单调极值维护、进程沙盒与超时强杀 | 不硬编码脆弱的开放域业务分类词典；在未收到人工 `patch/approve` 前绝不覆写 `workspace/scripts/` 生产脚本。 |
| **2. 端侧 3B-4B 模型**<br>(`Ollama` / `llama-server` / `Foundry Local`) | Go 编译的窗口结构摘要 + 最多 10 行边界抽样（严格 `< 600` tokens）或聚合指标表 + `skills/*.md` | 受控 JSON 判定（`compliant` / `escalate`）、待办池标签建议 JSON、Markdown 健康简报流 | 零边际成本、隐私不出本机、`1-2 s` 低延迟结构化核验与模板化归纳 | **无权直接读写任何磁盘文件**；无权直接修改脚本；无权绕过宿主直接拼装发往云端模型的 System Prompt。 |
| **3. 云端高阶大模型**<br>(OpenAI 兼容 Frontier API) | 宿主硬编码审查信封 + 被隔离在 `<edge_model_escalation_payload>` 数据标签内的端模型报告与原始样本行 | **首字段必填 `request_audit`**；仅在审查通过时输出 `data_repair` 规则或暂存区 `tool_patch` Unified Diff | 强逻辑推理、跨协议边缘异常甄别、甄别端侧小模型幻觉误报、高质量解析器补丁合成 | **若 `request_audit.terminate == true` 必须立即停止，禁止附带任何修复动作**；输出的脚本补丁无权绕过 `staging/` 与 HITL 直接生效。 |
| **4. 人类用户（HITL）** | 左栏 `:cloview/approval-banner` 风险摘要、Tab 3 `:cloview/diff-preview`、Tab 2 新域名待办列表 | `patch/approve` / `patch/reject`、待办域名归组勾选提交、分流调优后的最差基线重置 | 拥有生产工具脚本变更与最终业务分组规则的**最高且唯一签字权** | 日常 98% 常规窗口无需人工介入值守（零打扰静默运行）。 |

---

## 2. 双进程总体拓扑与控制面 / 数据面分离架构（`ARCH-002`, `ARCH-003`）

### 2.1 Cloview 共享前端 × Go Mode B 独立后台拓扑

NetLedger 严格遵循 Cloview **Mode B 多语言解耦架构**（`cloview-bridge/1` JSON-RPC 2.0 over `stdin`/`stdout`）：

- **前端进程（JavaFX on Clojure/JVM & WPF on ClojureCLR）**：共享同一套 `apps/netledger/shared/src/netledger/*.cljc` 状态机与视图树，仅保留极薄的宿主启动入口（`javafx/` 与 `wpf/`，各约 60 行）。
- **后端进程（`netledgerd`，Go `1.22+` 纯标准库 + 零 CGO 静态单文件二进制）**：负责 7x24 网络元数据采集、30 分钟定时调度、端/云 OpenAI 接口流式通信、纯文本账本原子读写、脚本补丁沙盒预检以及 `:ui/interactive-plot` 双倍高清 PNG + `coordmap` 渲染。

```mermaid
flowchart LR
  subgraph Frontend["Cloview 共享 .cljc 桌面前端 (JavaFX & ClojureCLR WPF)"]
    Store["cloview.core.store (控制面 app-db:<br/>批次状态 / 审批门禁 / 筛选切片 / KPI)"]
    StreamReg["cloview.core.stream (数据面环形/绳索缓冲:<br/>单调 :seq 快照与 30-60Hz 增量批推送)"]
    Header[":cloview/header-bar (适配器徽章 / 倒计时 / 立即运行)"]
    Rail["左栏: :cloview/task-steps +<br/>:cloview/approval-banner (内联零弹窗) + :cloview/chip-group"]
    Tabs["主区三常驻 Memo 标签页:<br/>Tab1 :ui/interactive-plot + 账本卡<br/>Tab2 待办池工作台<br/>Tab3 :ui/stream-view(:markdown) + :cloview/diff-preview"]
    Drawer["底栏: :cloview/collapsible-drawer +<br/>:ui/stream-view {:format :log} (原生尾部追加)"]

    Store --> Header
    Store --> Rail
    Store --> Tabs
    StreamReg --> Tabs
    StreamReg --> Drawer
  end

  subgraph Backend["Go 1.22+ 零 CGO Mode B 守护进程 (netledgerd over stdio)"]
    RPC["JSON-RPC 2.0 Router +<br/>run-id context.CancelFunc 栅栏"]
    Collector["三适配器零干扰流量采集器<br/>(Adapter A / B / C)"]
    Sched["30min 窗口切分与四步批处理状态机"]
    LLMClient["统一 OpenAI 客户端<br/>(Edge 3B + Cloud 前置审计信封)"]
    LedgerIO["纯文本原子账本引擎 +<br/>PSL eTLD+1 折叠 + staging 沙盒"]
    Plotter["纯 Go 2x PNG + coordmap 绘图器"]

    RPC --> Sched
    RPC --> Collector
    RPC --> LedgerIO
    RPC --> Plotter
    Sched --> LLMClient
    Sched --> LedgerIO
  end

  subgraph External["本机外部服务与磁盘工作区"]
    Mihomo["Clash / Mihomo / Sing-box<br/>External-Controller (只读 GET/WS :9090)"]
    EdgeSrv["本地端侧推理服务<br/>(Ollama :11434 / llama-server :8080 / Foundry Local)"]
    CloudSrv["云端大模型 HTTPS API<br/>(仅异常升级时按需调用)"]
    Disk["workspace/ 纯文本目录<br/>(domain-ledger.tsv / groups/*.txt / scripts/ / skills/)"]
  end

  Store -- ":backend/call, :backend/stream, :backend/cancel" --> RPC
  RPC -- "$/progress (控制面步骤事件)" --> Store
  RPC -- "$/stream (:log 与 :markdown 增量块)" --> StreamReg
  Collector -. "只读订阅 / 零配置修改" .-> Mihomo
  LLMClient --> EdgeSrv
  LLMClient -. "低频异常升级" .-> CloudSrv
  LedgerIO <--> Disk
```

### 2.2 控制面（`cloview.core.store`）与数据面（`cloview.core.stream`）严格解耦（`ARCH-002`）

高频日志追加与大模型流式吐字如果直接每收到一个 Token 就 `swap!` 进全局 `app-db`，会引发每秒数十次全视图 Hiccup 归一化与大字符串 $O(N^2)$ 拷贝。NetLedger 严格实施控制面与数据面双轨分流：

1. **控制面（Control Plane -> `cloview.core.store`）**：
   仅承载低频离散状态跃迁（每秒 `< 2` 次）：当前活跃适配器信息、倒计时秒数、批处理 `run_id`、四步 `:cloview/task-steps` 的状态枚举（`:pending | :in-progress | :awaiting-approval | :done | :failed | :skipped`）、待审批补丁元数据、当前加载的域名台账切片以及绑定的不可变 `:stream-id` 关键字（如 `:batch-20261209-2100/digest` 与 `:daemon/live-log`）。
2. **数据面（Data Plane -> `cloview.core.stream`）**：
   Go 进程发出的所有 `$/stream` 增量块（包含实时采集日志行与 Skill 简报 Markdown Token 流）直接写入 `cloview.core.stream` 注册表，为每个块分配严格单调递增的整数序号 `:seq`，并以 **30-60 Hz（16-33 ms）** 合并批次直推宿主控件：
   - 底部日志台采用 `:ui/stream-view {:format :log :max-lines 2000}`，直调原生 `TextArea.appendText`（JavaFX）与 `TextBox.AppendText`（WPF），零 WebView 开销；
   - Tab 3 简报台采用 `:ui/stream-view {:format :markdown :follow-bottom? true}`，在持久化离线 WebView 外壳内执行**块冻结增量 DOM 渲染**（已完成段落冻结不重排，仅尾部活跃块重解析）；
   - **跨 Tab 切换零丢字连续性**：当用户在简报生成中途切回 Tab 1 查看图表、数秒后再切回 Tab 3 时，控件原子读取 `(stream/snapshot reg stream-id)`（截至 `seq = N`）并仅订阅 `seq > N` 的后续增量，保证字节级不丢不重。

### 2.3 进程生命周期、`run-id` 取消栅栏与孤儿进程防护（`ARCH-003`）

- **零孤儿驻留保证**：`netledgerd` 主循环同时监听 `$/shutdown` 请求与 `os.Stdin` `EOF`。一旦前端 GUI 正常退出（触发 `$/shutdown`，2 秒排空落盘后退出）或被操作系统强制杀死（管道关闭产生 `EOF`），Go 守护进程立即刷盘关闭临时句柄并自毁退出，绝不在后台残留僵尸进程。
- **`run-id` 单调栅栏与 `< 50 ms` 瞬时取消**：每一轮批处理或简报流分配唯一单调 `run_id` 与独立 `context.Context`。用户点击 `[Cancel Run]` 触发 `:backend/cancel`（`$/cancel`）后，Go 立即调用对应 `cancelFunc()` 断开正在进行的本地 Ollama 或云端 HTTPS SSE Socket，所有带旧 `run_id` 的在途残余分片全部被栅栏丢弃。

---

## 3. 与 TUN 模式 Clash / Mihomo / Sing-box 100% 零干扰共存的采集架构（`ARCH-004` .. `ARCH-006`）

### 3.1 系统零干扰三条硬红线（`ARCH-004`）

NetLedger 的目标运行环境正是已经开启了复杂代理/TUN 规则的开发者主机，因此采集器从底层设计上死守三条物理红线：

1. **绝不触碰操作系统代理配置**：不写 Windows 注册表 `Internet Settings\ProxyEnable` / `ProxyServer`，不调用 macOS `networksetup -setwebproxy`，不注入全局 `HTTP_PROXY` / `HTTPS_PROXY` 环境变量——从而绝不会把 Clash 系统代理顶掉，更不会在程序崩溃时造成宿主“断网综合症”。
2. **绝不安装虚拟网卡或内核抓包驱动**：不加载 Wintun、`utun`、WFP 内核过滤驱动或 Npcap/WinPcap——彻底消除与 Clash/Mihomo/Sing-box TUN 虚拟网卡抢占默认路由表（`0.0.0.0/1`）的风险，且运行无需管理员/Root 提权。
3. **绝不做 TLS 中间人解密（Zero MitM）**：不生成或安装任何根证书，不破坏浏览器、Git、学术客户端或游戏反作弊程序的证书固定（Certificate Pinning）。

---

### 3.2 深入剖析：TUN 模式 `fake-ip`（`198.18.0.0/15`）测速失真陷阱（`ARCH-005`）

> [!WARNING]
> **为什么在 Clash / Mihomo / Sing-box 开启 TUN + `fake-ip` 时，传统的“本机 Socket 抓包测 TCP 握手 RTT”会 100% 彻底失效？**

当代理内核启用 `tun.enable: true` 且 `dns.enhanced-mode: fake-ip` 时，网络栈的真实时序如下：

```mermaid
sequenceDiagram
  participant App as 本机浏览器 / 科研客户端
  participant TUN as 本机 TUN 虚拟网卡 (Clash/Mihomo 内核)
  participant Remote as 海外慢速源站 (如 dl.acm.org, 真实跨洋直连 1850ms)

  App->>TUN: 1. DNS 查询 A 记录: dl.acm.org
  TUN-->>App: 2. 立即分配虚拟 Fake-IP: 198.18.0.42 (本地内存映射, 耗时 0.2 ms)
  App->>TUN: 3. TCP SYN -> 198.18.0.42:443
  TUN-->>App: 4. 本机虚拟网卡内核栈本地代答 SYN-ACK! (伪握手 RTT = 0.3 ms!)
  Note over App,TUN: 陷阱: 此时 OS TCP 表记录的握手 RTT 仅为 0.3 ms,<br/>且远端 IP 是无意义的 198.18.0.42!
  App->>TUN: 5. 发送 TLS ClientHello (携带 SNI = dl.acm.org)
  TUN->>Remote: 6. 内核嗅探 SNI 并匹配分流规则 (若未命中代理规则误走 DIRECT)<br/>向真实远端 IP 发起跨洋 TCP + TLS 建连...
  Remote-->>TUN: 7. 跨洋高丢包响应 TLS ServerHello (真实耗时 1,850 ms!)
  TUN-->>App: 8. 转发首包字节给浏览器
```

如果流量监控工具盲目读取操作系统本地 Socket 连接表：
1. **域名丢失**：只能看到远端 IP 是 `198.18.0.42`（RFC 2544 基准测试保留地址段 `198.18.0.0/15` 或 IPv6 `fc00::/18`），反查不到真实域名 `dl.acm.org`；
2. **时延彻底失真**：会把高达 `1,850 ms`（`D` 级慢站）甚至连接超时（`F` 级阻断站）的跨洋访问，全部误测为本机虚拟网卡环回的 **`0.3 ms`（`A` 级极速）**！这会使“识别国外访问困难域名”这一核心业务价值完全归零。

---

### 3.3 Go 三适配器无感采集体系（`ARCH-006`）

为彻底攻克上述难题并同时覆盖“开 TUN 代理”与“纯直连无代理”两类桌面环境，Go 后台实现了统一 `FlowCollector` 接口下的**三适配器自动探测与无损降级体系**：

```go
// Go 采集层核心抽象契约（M0 设计规范，M1 落地实现）
type FlowSample struct {
    Domain      string    // 规范化小写域名 (已剥离端口与末尾点，绝不含裸 fake-ip)
    StartTS     time.Time // 会话发起时间戳
    EndTS       time.Time // 会话结束或窗口切分快照时间戳
    RTTMs       int       // 真实远端建连/首包响应时延 (毫秒; 失败/超时固定为 -1)
    Status      string    // "ok" | "timeout" | "reset" | "dns_fail"
    RouteMode   string    // "DIRECT" | "PROXY:<chain>" | "LOCAL_PROBE"
    AdapterID   string    // "adapter_a_controller" | "adapter_b_os_estats" | "adapter_c_probe"
}
```

#### Adapter A — Clash / Mihomo / Sing-box External-Controller 只读旁路订阅器（TUN 环境推荐主力）

- **工作原理**：
  Clash、Mihomo 与开启 Clash API 兼容层的 Sing-box 均默认在本地回环开放 `external-controller`（常见 `127.0.0.1:9090`）。Adapter A 通过**纯只读** WebSocket `ws://127.0.0.1:9090/connections?interval=1000`（支持可选 `Authorization: Bearer <secret>`，绝不发送任何 `PUT/POST/PATCH/DELETE` 控制指令）实时订阅活动连接快照：
  - **100% 穿透 `fake-ip` 还原真实域名**：直接读取内核 `metadata.sniffHost`（TLS SNI / HTTP Host 嗅探结果）与 `metadata.host`（Fake-IP 映射表精确还原域名），连纯 IP 直连后被嗅探出 SNI 的流量也能精准捕获；
  - **精确记录会话起止与实际分流链路**：读取每条连接 `id` 的首次出现时间 `metadata.start` 与消失关闭时间，以及内核实际命中的 `rule` 与 `chains`（例如 `["DIRECT"]` 或 `["US-IPLC-01", "GLOBAL"]`）。
- **真实远端 `rtt_ms` 非侵入测量机制（带冷却缓存与令牌桶限流）**：
  由于 Clash `/connections` 流仅上报字节吞吐与存活时间而不直接携带单连接首包耗时，Adapter A 内置一个**轻量级真实链路首包采样器（Cooldown RTT Sampler）**：
  - 对窗口内观测到的唯一域名 `domain`：若距上次有效测速未满冷却期（默认 `15 分钟`），直接复用缓存实测值（零额外网络请求）；
  - 若需采样（令牌桶严格限速 `<= 2 次/秒`，并发上限 `2`，超时上限 `3,500 ms`）：
    - 当该域名在 `chains` 中走的是 `DIRECT`：Go 直接绑定物理出站接口或绕开 Fake-IP 解析真实公网 IP，向 `domain:port` 发起一次无状态 **TCP + TLS `ClientHello` -> 收到 `ServerHello` 首字节即刻计时并优雅关闭**（零业务路径请求、零 Cookie 携带），精确测得真实直连建连/首包 `rtt_ms`（若超时 `> 3,500 ms` 或被 RST，则如实记 `rtt_ms = -1, status = timeout | reset` -> **`F` 级**！）；
    - 当该域名在 `chains` 中走的是 `PROXY:<node>`：优先经由本机代理 Mixed 端口（如只读探测到的 `127.0.0.1:7890`）发起 `CONNECT domain:443` + TLS `ServerHello` 首包端到端计时，精准反映该域名经由当前代理节点到达目标源站的**真实全链路体感 `rtt_ms`**（若本地代理端口未开放则回退读取 `/proxies/<node>` 最近一次 `history.delay` 并加注估算标记）。

#### Adapter B — 被动式系统 DNS + 内核 TCP EStats 观察器（无代理纯直连环境零配置默认）

- **工作原理**：当本机未运行 Clash/Sing-box 时自动启用。无需管理员权限，在用户态周期性（每 `2 s`）读取本机 DNS 解析缓存表（映射 `RemoteIP -> Domain`）与活动 TCP 连接表及内核已计算好的路径 RTT（Windows 调用 `iphlpapi.dll` `GetExtendedTcpTable` + `GetPerTcpConnectionEStats` 读取内核 `SmoothedRtt`；Linux 通过 Netlink `INET_DIAG` 读取 `tcp_info.tcpi_rtt`；macOS 读取 Socket 统计信息）。
- **内置 `fake-ip` 防误判护栏**：Adapter B 对每一条目标 IP 强制执行 `isFakeOrLoopbackProxy(ip)` 检查（覆盖 `198.18.0.0/15`、`127.0.0.0/8`、`::1`、`fc00::/18`）。一旦命中，**严禁将其 `< 1 ms` 的本地环回内核 RTT 写入窗口文件**，而是自动触发 Adapter A 端口探测并在 GUI 顶栏提示用户当前处于 TUN 接管环境。

#### Adapter C — 按需本地显式端口透明 `CONNECT` 探针与离线窗口导入器

- **显式端口探针（`127.0.0.1:18080`，默认关闭，按需开启）**：供用户在特定调试浏览器或 CLI 工具中显式指定 `--proxy 127.0.0.1:18080`（绝不改系统全局代理），在 `HTTP CONNECT host:port` 握手至收到上游首个 TLS 响应包之间做微秒级精确计时后纯透明转发字节流。
- **离线窗口文件导入器（Offline TSV Replay）**：允许加载历史或测试构造的 `window-*.tsv` 直接驱动后续四步端云状态机，支撑 `100%` 离线确定性验收测试。

---

## 4. 30 分钟批处理四步状态机与“云端前置审计 + 改工具 HITL 锁”时序图（`ARCH-007`, `ARCH-008`）

### 4.1 四步批处理状态机转换图（`ARCH-007`）

```mermaid
stateDiagram-v2
  [*] --> IdleListening : Daemon 启动 / 上轮结束
  IdleListening --> FreezeWindow : 30min 定时器触发 或 点击 [Run Window Now]

  FreezeWindow --> Step1_EdgeAudit : 原子切分 window-YYYYMMDD-HHMM.tsv 并编译 <600 tok 摘要
  Step1_EdgeAudit --> Step1_DeterministicMerge : 端模型判定 compliant (或无模型降级语法校验通过)
  Step1_EdgeAudit --> Step2_CloudPreFlightAudit : 端模型上报 anomaly 或 合入脚本返回非零错误

  Step2_CloudPreFlightAudit --> Step2_CircuitBroken : 云端 request_audit 判定端模型幻觉/不合理 (terminate=true)
  Step2_CircuitBroken --> Step1_SafeFallbackMerge : 记录误报日志 + 隔离坏行后执行宿主内置安全合入

  Step2_CloudPreFlightAudit --> Step2_DataRepair : request_audit 通过 && resolution_kind == "data_repair"
  Step2_DataRepair --> Step1_DeterministicMerge : 隔离当次脏行至 quarantine/ 后继续合入

  Step2_CloudPreFlightAudit --> Step2_AwaitingHITL : request_audit 通过 && resolution_kind == "tool_patch"
  Step2_AwaitingHITL --> Step2_ApplyPatchWithBackup : 用户在 :cloview/approval-banner 点击 [Approve Patch]
  Step2_AwaitingHITL --> Step1_SafeFallbackMerge : 用户点击 [Reject Patch] (销毁 staging 补丁，保护原脚本)
  Step2_ApplyPatchWithBackup --> Step1_DeterministicMerge : 生成 .bak 快照 -> 原子替换脚本 -> 重放合入

  Step1_DeterministicMerge --> Step3_FoldUnclassifiedInbox : O(N) 原子更新 domain-ledger.tsv
  Step1_SafeFallbackMerge --> Step3_FoldUnclassifiedInbox

  Step3_FoldUnclassifiedInbox --> Step4_SkillDigest : PSL eTLD+1 折叠写入 inbox-unclassified.tsv
  Step4_SkillDigest --> IdleListening : 按预设 skills/*.md 流式生成简报并归档 (可选开启/跳过)
```

### 4.2 正常路径、云端前置审计熔断路径与脚本修订 HITL 锁完整时序图（`ARCH-008`）

以下时序图完整刻画了 NetLedger 如何通过宿主硬编码信封与人工审批门禁，将端侧 3B 小模型与云端大模型驯服在绝对可控的工程轨道内：

```mermaid
sequenceDiagram
  autonumber
  participant GUI as Cloview 前端 (.cljc JavaFX/WPF)
  participant Host as Go 宿主状态机 (netledgerd)
  participant Edge as 端侧 3B-4B 模型 (Ollama/Foundry)
  participant Cloud as 云端高阶大模型 API
  participant FS as workspace/ 纯文本与脚本沙盒

  Note over GUI,FS: 30 分钟窗口到期（或用户点击 Run Window Now）
  Host->>FS: 冻结切分 captures/window-20261209-2100.tsv + 编译 <600 tokens 特征摘要
  Host-->>GUI: $/progress {step: 1, status: "in-progress", title: "Edge Window Audit"}
  Host->>Edge: POST /v1/chat/completions (摘要 + 抽样行, response_format: json_schema)
  Edge-->>Host: JSON 判定结果

  alt 分支 A (98%+ 常态): 端模型判定 compliant
    Host->>FS: 调用预置确定性合入引擎 (O(N) 刷新 last_rtt, 单调更新 worst_rtt, tmp->fsync->rename)
    Host-->>GUI: $/progress {step: 1, status: "done"} & {step: 2, status: "skipped"}

  else 分支 B (端模型幻觉误报 / 越界请求升级): 云端前置审计原地熔断
    Host-->>GUI: $/progress {step: 2, status: "in-progress", title: "Cloud Pre-Flight Sanity Audit"}
    Host->>Cloud: 发送硬编码审查信封 (将端模型输出隔离于 <edge_model_escalation_payload> 数据标签内)
    Note over Cloud: 第一步强制执行 request_audit:<br/>核查原始 TSV 样本发现端模型把合法 xn-- 域名误判为损坏
    Cloud-->>Host: {request_audit: {is_valid: false, terminate: true, reject_reason: "Valid IDNA punycode..."}}
    Host->>FS: 写入 logs/audit-rejections.jsonl (零脚本变更，云端后续步骤 0 执行)
    Host->>FS: 宿主确定性语法校验通过 -> 安全合入 domain-ledger.tsv
    Host-->>GUI: $/progress {step: 2, status: "done", subtitle: "[AUDIT-TERMINATED] Edge false alarm blocked"}

  else 分支 C (真实新型格式变动，需修订既有解析/合入脚本): 强制 HITL 人工审批锁
    Host->>Cloud: 发送硬编码审查信封 + 异常采样行 + 当前脚本只读快照
    Cloud-->>Host: {request_audit: {is_valid: true, terminate: false}, resolution_kind: "tool_patch", patch_content: "..."}
    Host->>FS: 写入 scripts/staging/patch-0042/ (绝不触碰生产脚本!) + 执行静态语法与沙盒干跑预检
    Host-->>GUI: $/progress {step: 2, status: "awaiting-approval", gate_id: "patch-0042", unified_diff: "..."}
    Note over GUI: 左栏展开内联 :cloview/approval-banner (零 :ui/modal 空域冲突)<br/>Tab 3 :cloview/diff-preview 呈现完整 Unified Diff

    alt 人类审阅 Diff 后点击 [Approve Patch]
      GUI->>Host: JSON-RPC "patch/approve" {gate_id: "patch-0042"}
      Host->>FS: 备份原脚本至 scripts/backups/*.bak -> 原子替换生产脚本 -> 重放本轮合入
      Host-->>GUI: $/progress {step: 2, status: "done", subtitle: "Patch approved & applied (.bak saved)"}
    else 人类审阅后点击 [Reject Patch]
      GUI->>Host: JSON-RPC "patch/reject" {gate_id: "patch-0042"}
      Host->>FS: 删除 scripts/staging/patch-0042/ -> 隔离问题行至 quarantine/ -> 其余合法行照常合入
      Host-->>GUI: $/progress {step: 2, status: "failed", subtitle: "Patch rejected by operator; raw script intact"}
    end
  end

  Note over GUI,FS: 进入任务 (3) 新域名折叠待办池 & 任务 (4) 本地 Skill 简报
  Host->>FS: 差集比对 groups/*.txt -> PSL eTLD+1 折叠 -> 原子更新 inbox-unclassified.tsv
  Host-->>GUI: $/progress {step: 3, status: "done", new_roots: 12}
  Host->>Edge: 加载 workspace/skills/window-health-digest.md + 聚合指标表 (stream: true)
  loop 30-60 Hz 数据面流式批推送
    Edge-->>Host: SSE Markdown token delta
    Host-->>GUI: $/stream {stream_id: "digest-20261209-2100", seq: k, channel: "markdown", delta: "..."}
  end
  Host->>FS: 归档报告至 reports/digest-20261209-2100.md
  Host-->>GUI: $/progress {step: 4, status: "done"}
```
