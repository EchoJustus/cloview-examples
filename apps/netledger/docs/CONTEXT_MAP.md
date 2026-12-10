# NetLedger AI-Native 上下文地图与渐进实施里程碑（Layer 3b — `CONTEXT_MAP.md`）

> **预算红线**：本文件严格控制在 `<= 15 KB`，作为任何人类开发者或新 AI 编码会话在 **30 秒内无损接手 `apps/netledger` 全部架构状态** 的唯一首读入口（零历史聊天上下文依赖）。

- **当前里程碑状态**：**`M0 -> M4` 全部实现并双宿主验证通过（Stage 4A Implemented & Verified）**
- **应用源码状态**：纯标准库零 CGO Go 守护进程（`apps/netledger/backend/go/` -> `backend/out/netledgerd[.exe]`）与共享 `.cljc` 四区工作台（`shared/`、`javafx/`、`wpf/`）已全部落地并通过 Go 单测/对抗测试、JVM & CLR 真实子进程集成测试与双宿主无头 GUI Smoke
- **许可证**：100% **MIT**（严禁引入 EPL/GPL 文件头，严禁触碰 `cloview-core` 或 `benchmarks/fitness-baseline/` 冻结区）
- **四层规范导航**：[`../README.md`](../README.md) · [`PRD.md`](PRD.md) · [`ARCHITECTURE.md`](ARCHITECTURE.md) · [`TECH_DESIGN.md`](TECH_DESIGN.md) · [`API_SPEC.md`](API_SPEC.md) · [`TEST_PLAN.md`](TEST_PLAN.md)

---

## 1. Stage 4A 核心架构定位（30 秒速览）

**NetLedger (`apps/netledger`)** 是 `cloview-examples` **Stage 4A** 先导端云协同桌面应用（在进入 Stage 4B `apps/nexus` 复杂 PDF/SQLite/向量 RRF 知识库之前，先行在最透明的纯文本域名账本上打通并验证所有 Stage 4 UI 组件与大模型治理闭环）：

1. **双进程拓扑**：共享 `.cljc` 原生桌面前端（**JavaFX** + **ClojureCLR WPF**）<-> `cloview-bridge/1` JSON-RPC 2.0 stdio <-> **Go (`1.22+`，零 CGO 单文件) Mode B 守护进程 (`netledgerd`)**。
2. **三明治职责边界**：
   - **上/下层确定性面包（Go + 预置脚本）**：零干扰被动侦听流量、`O(N)` 增量合并、`worst_rtt_ms` 单调极值维护、`tmp -> fsync -> rename` 原子写盘、PSL `eTLD+1` 子域名风暴折叠。**任何大模型绝不持有 `domain-ledger.tsv` 直接写句柄！**
   - **中层 1（30 分钟定时唤醒端侧 3B-4B 模型）**：在 `< 600` tokens 微上下文内核验窗口 TSV 合规性并触发确定性合入（常态 98%+ 窗口零云端 Token 消耗）。
   - **中层 2（异常升级云端前置合理性审查门禁）**：Go 宿主将端模型输出隔离于 `<edge_model_escalation_payload trust="untrusted">` 内，强制云端模型第一步填写 `request_audit`；若端模型属幻觉误报或二次注入，立即 `terminate=true`（`REJECT_INVALID_REQUEST`）原地熔断！
   - **HITL 脚本修订锁**：云端若提议修改既有工具/脚本（`tool_patch`），强制暂存 `scripts/staging/` 并通过无秘钥沙盒干跑预检，挂起于内联 `:cloview/approval-banner` + `:cloview/diff-preview`，未经人类调用 `patch/approve` 绝不改动生产脚本（批准时自动生成 `.bak` 快照）。

---

## 2. 无时间表渐进实施里程碑（`M0 -> M4`，随空推进，每步独立可用）

`cloview-examples` 不设日历排期；后续开发严格按以下 4 个自包含能力切片推进，每个切片合并时 `main` 均处于 100% 绿灯且具备独立日常使用价值：

| 里程碑 | 核心交付范围 | 独立可用价值与退场门禁（Exit Gate） |
|---|---|---|
| **`M0`（已完成）** | 完成 `apps/netledger/README.md` + `docs/{PRD,ARCHITECTURE,TECH_DESIGN,API_SPEC,CONTEXT_MAP,TEST_PLAN}.md` 及仓库 `ROADMAP.md` 更新 | 零代码歧义；`PRD-001..016` -> `RPC-001..012` -> `TST-001..018` 全链路双向可追踪；`clojure -M:static-check` 全绿。 |
| **`M1`（已完成）** | 1. 接入 `cloview-core` Stage 4 组件（`:ui/markdown-view`, `:ui/stream-view` + `cloview.core.stream`, `:cloview/task-steps`, `:cloview/approval-banner`, `:cloview/diff-preview`）；<br>2. 实现 Go 三适配器零干扰流量采集器（Adapter A/B/C，穿透 TUN `fake-ip`）+ 确定性 `domain-ledger.tsv` 原子合入 + `plot/render` `A-F` 时延图；<br>3. 实现 JavaFX & WPF `1380x900` 四区共享 `.cljc` 界面。 | **零大模型即可作为轻量桌面域名时延监控台日常使用！**<br>通过 `TST-001..006`、`TST-014..015`、`TST-017..018`。 |
| **`M2`（已完成）** | 1. 接通 30 分钟可配置定时开关与 `[Run Window Now]`；<br>2. 实现 Go 统一 OpenAI 客户端（默认离线确定性 `builtin-sim`，无缝切换 `Ollama` / `Foundry Local` 下的 `Qwen2.5-3B` / `Phi-4-mini`）与 `< 600` tok 窗口合规核验；<br>3. 接通内置 PSL `eTLD+1` 折叠 `inbox-unclassified.tsv` 与非绑定批量归组建议。 | 实现无人值守本地定时账本维护与新域名收件箱清理，常规窗口云端消耗为 `0`。 |
| **`M3`（已完成）** | 1. 实现 `PROMPT-CLOUD-01` 宿主硬编码审查信封（`<edge_model_escalation_payload trust="untrusted">`）与 `request_audit` 原地熔断器（`audit-rejections.jsonl`）；<br>2. 实现 `scripts/staging/` 擦除秘钥沙盒干跑预检、Unified Diff 生成、内联 `:cloview/approval-banner` + `:cloview/diff-preview`、`patch/approve` `.bak` 原子替换与一键回滚。 | 完整打通跨模型零信任防幻觉门禁与受控工具演进闭环；通过 `TST-007..013` 全部对抗测试。 |
| **`M4`（已完成）** | 1. 实现 `workspace/skills/*.md` 模板加载与 `cloview.core.stream` 实时流式简报渲染、切 Tab `:seq` 连续恢复与 `[domain:xxx]` 点击跳转高亮；<br>2. 实现 `groups/export-ruleset` 一键导出 Clash/Mihomo `domain-set`（`+.domain`）与 AdGuard（`||domain^`）规则包。 | Stage 4A 全功能收官，为 Stage 4B `apps/nexus` 奠定成熟的 Stage 4 组件与 Agent 工程底座。 |

---

## 3. 跨文档八大不可违背不变量（Core Architectural Invariants）

后续任何人类或 AI 会话在实现 `M1..M4` 代码时，必须逐条死守以下不变量：

1. **零系统代理与内核干扰（`PRD-001` / `ARCH-004`）**：绝不读写 OS 全局代理设置，绝不安装虚拟网卡或 Npcap/WFP 驱动，绝不安装根证书做 TLS 解密；External-Controller 连接仅限只读 `GET` / `WS`。
2. **严禁将 TUN `fake-ip` 本地环回耗时计入 `rtt_ms`（`PRD-002` / `ARCH-005`）**：检测到 `198.18.0.0/15`、`127.0.0.0/8` 或 `fc00::/18` 时，绝不采信 `< 1 ms` 的本地 Socket 握手 RTT，必须经由 Adapter A 嗅探域名还原与冷却期真实出站首包采样。
3. **会话时长与响应时延物理正交（`PRD-003` / `PRD-004`）**：`A (<80ms) / B (80-250ms) / C (250-800ms) / D (800-2500ms) / F (>2500ms 或 status!=ok)` 唯一取决于 `rtt_ms` 与 `status`，绝不用 `end_ts - start_ts` 评级。
4. **账本极值单调性与崩溃原子落盘（`PRD-005`）**：任何模型无权直接写 `domain-ledger.tsv`；所有写盘必须走 `tmp -> fsync -> atomic rename`，且 `worst_grade` / `worst_rtt_ms` 单调不减（除非用户触发 `ledger/reset-worst-baseline`）。
5. **云端升级强制首字段 `request_audit` 熔断（`PRD-009` / `ADR-004`）**：端模型上报文本必须包裹在 `<edge_model_escalation_payload trust="untrusted">` 内；宿主解析云端响应第一行即检查 `!IsValid || Terminate`，命中立即熔断，禁止执行后续任何字段。
6. **生产脚本修改强制 HITL 签字与 `.bak` 快照（`PRD-010` / `PRD-011`）**：所有 `tool_patch` 只能写 `scripts/staging/` 并通过擦除 API Key 的干跑校验；未经人工触发 `patch/approve`，`workspace/scripts/` 生产文件字节哈希必须 `0` 变化。
7. **WPF `WebView2` 空域安全与控制/数据面分离（`PRD-015` / `ADR-005` / `ADR-006`）**：因工作台含 WebView（`:ui/markdown-view`），审批门禁**必须使用内联 `:cloview/approval-banner`，绝对禁用 `:ui/modal`**；高频 `$/stream` 必须走 `cloview.core.stream`，禁止每块拼入 `app-db`。
8. **Cloview JVM + CLR 桌面可移植性铁律（`CLAUDE.md`）**：`.cljc` 共享代码禁止字面量期望值 `compare-and-set!`、字符串排序统一用 `cloview.core.order`、标识符大小写用 `cloview.core.text`、禁止在 UI 或 JSON 中直接 `(str double-val)`、`.cljr` 结构体局部变量不加类型提示；无 `flutter/` 目录（桌面专属应用）。

---

## 4. 模块与目录职责规划表（`M1 -> M4` 目标结构）

| 路径 | 语言 / 运行时 | 单一职责边界 |
|---|---|---|
| `apps/netledger/shared/src/netledger/core.cljc` | Clojure (`.cljc`, JVM+CLR) | 控制面 `app-db` 状态归一化、JSON-RPC effect 编排、四区声明式视图（`memo-view` 切片）、`cloview.bridge.loopback` 契约桩 |
| `apps/netledger/shared/test/netledger/core_test.cljc` | Clojure (`.cljc`) | Loopback 状态机单测 + 真实 `netledgerd` 子进程 + `MockOpenAIServer` 离线确定性端到端回归 |
| `apps/netledger/javafx/src/netledger/javafx/{main,smoke}.clj` | Clojure/JVM | 极薄 JavaFX 窗口挂载入口（~55 行）与无头离屏 GUI Smoke |
| `apps/netledger/wpf/src/netledger/wpf/main.cljr` | ClojureCLR (`.NET`) | 极薄 WPF 窗口挂载入口、CLR 测试入口与无头离屏 WPF Smoke |
| `apps/netledger/backend/backend-manifest.json` | JSON (`cloview-bridge/1`) | Go Mode B 守护进程启动清单（指向 `backend/out/netledgerd[.exe]`，`bb clean` 自动清理） |
| `apps/netledger/backend/go/internal/collector/` | Go `1.22+` (零 CGO) | Adapter A (Mihomo 只读 `GET /connections` + 首包探针)、Adapter B (Fake-IP 护栏)、Adapter C (`CONNECT` 探针 + 工作区种子与三场景夹具) |
| `apps/netledger/backend/go/internal/ledger/` | Go `1.22+` | TSV 严格解析、`GradeRTT`、`O(N)` 单调极值合入、原子写盘、内置 PSL `eTLD+1` 待办折叠、`groups/*.txt` 同步与规则导出 |
| `apps/netledger/backend/go/internal/llm/` | Go `1.22+` | 统一零 SDK OpenAI HTTP/SSE 客户端（含离线 `builtin-sim`）、`< 600` tok `PROMPT-EDGE-01`、`PROMPT-CLOUD-01` 前置审计熔断 |
| `apps/netledger/backend/go/internal/staging/` | Go `1.22+` | `scripts/staging/` 隔离、擦除秘钥干跑沙盒、Unified Diff 生成、`.bak` 备份与原子回滚 |
| `apps/netledger/backend/go/internal/plot/` | Go `1.22+` | 纯 Go 渲染 2x 高清 PNG + `coordmap`（`grade_bars` `A-F` 分布柱状图 + `rtt_top_domains` 最慢域名图） |
| `apps/netledger/backend/go/internal/skills/` | Go `1.22+` | 解析 `workspace/skills/*.md` YAML Frontmatter 并流式推送带 `[domain:...]` 锚点的 GFM 健康简报 |
| `apps/netledger/backend/go/internal/rpc/` | Go `1.22+` | `cloview-bridge/1` JSON-RPC 2.0 路由器、四步批处理状态机、`$/progress` / `$/stream` / `$/cancel` 栅栏 |

---

## 5. 新会话 30 秒接手与交付核查清单（Session Handoff Protocol）

1. **只读确认基线**：阅读本 `CONTEXT_MAP.md`，再按当前目标切片查阅对应的 `API_SPEC.md` / `TECH_DESIGN.md` 章节；确认不触碰 `../cloview-core`（除非当前会话专门获授权开发 `cloview-core` Stage 4 组件）及任何 `fitness` 冻结路径。
2. **离线桩先行（Mock-First）**：开发任何模型相关功能前，先在 `TEST_PLAN.md` 定义的离线 `MockOpenAIServer` Fixture 下跑通确定性断言，绝不依赖本机真实运行 Ollama 或外网 API Key 才能跑单测。
3. **必跑验证门禁**：
   - `clojure -M:static-check`（确保 `apps/` 下全量可移植性与调用元数检查 `0` 问题）；
   - `python3 -I benchmarks/fitness-baseline/tools/check_package.py`（确认冻结基准包完好）；
   - `M1+` 落地后：`bb netledger:test`、`bb netledger:test:clr`、`bb smoke:netledger:javafx`、`bb smoke:netledger:wpf`。
4. **文档同步更新**：每完成一个里程碑（如 `M1`），同步更新本文件顶部的「当前里程碑状态」并保持文件总体积 `<= 15 KB`，且全仓零 Emoji、零 AI 署名、不执行任何 `git commit / push`。
