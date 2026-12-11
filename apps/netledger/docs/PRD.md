# NetLedger 产品需求与大模型应用工程思考（Layer 1 — `PRD.md`）

- **所属阶段**：Stage 4A（先导轻量端云协同桌面工具，MIT 许可）
- **当前基线**：`M0`（编码前完整四层规范基线，零应用源码抢跑）
- **需求追踪前缀**：`PRD-001` .. `PRD-016`
- **关联文档**：[`../README.md`](../README.md) · [`ARCHITECTURE.md`](ARCHITECTURE.md) · [`TECH_DESIGN.md`](TECH_DESIGN.md) · [`API_SPEC.md`](API_SPEC.md) · [`CONTEXT_MAP.md`](CONTEXT_MAP.md) · [`TEST_PLAN.md`](TEST_PLAN.md)

---

## 1. 产品定位与第一性原理思考

### 1.1 为什么一个常驻桌面、每 30 分钟巡检一次网络流量的工具必须极度轻量化？

在开启 Clash / Mihomo / Sing-box 等分流工具或处于复杂跨网办公科研环境的个人电脑上，用户每天会无意间触达数百乃至上千个域名：有些是核心生产力与学术站点，有些是跨洋直连极慢急需纳入国际分流名单的海外页面，还有大量是在后台静默发起遥测、广告追踪甚至欺诈试探的陌生域名。

要长期摸清并治理这本“本机网络访问账本”，工具必须满足两条第一性原理约束：

1. **运行时极度轻量（零浏览器套壳常驻）**：
   一个 7x24 小时驻留后台、默认每 **30 分钟**唤醒巡检一轮的桌面守护程序，绝不能为了画几个界面就常驻一套空载占用 400-800 MB 内存的 Electron/Chromium 实例。NetLedger 采用 **Cloview 共享 `.cljc` 声明式原生桌面前端（JavaFX / ClojureCLR WPF，可随时关闭界面窗口仅留后台或按需呼出） + 单文件纯静态编译 Go (`1.22+`，零 CGO) Mode B 后台进程**：后台采集态常驻内存控制在 `< 25 MB`、平均 CPU 占用 `< 0.2%`，与宿主系统的代理内核和日常工作负载零争抢。
2. **数据资产极度透明（纯文本账本优先于黑盒数据库）**：
   域名历史时延册与分组标注名单在数学本质上就是**键值有序表**与**集合名单**。拒绝把用户积累数月的网络知识锁进专有二进制格式，NetLedger 全部采用 UTF-8 纯文本（`domain-ledger.tsv`、`inbox-unclassified.tsv` 与一行一域名的 `groups/*.txt`）：用户随时可以用文本编辑器检视、用 `git diff` 审计每一轮变更，并把生成的分组文件零转换挂载为 Clash `domain-set` 或 AdGuard 规则集。

---

### 1.2 深度对比专题：为什么不用 WorkBuddy / Claude Code 等通用交互式 Agent 包办，以及应用端大模型开发到底在开发什么？

> [!IMPORTANT]
> **本节是 Stage 4A 最核心的工程认知锚点。**
> 许多刚接触大模型开发的工程师会产生一个直觉疑问：“既然今天已经有 WorkBuddy、Claude Code 等能力很强的通用桌面/编程 Agent，我直接开一个后台会话或者写条定时提示词让通用 Agent 每半小时帮我读日志、改域名册、写简报不就行了吗？专门做‘应用端大模型工程（Application-Side LLM Engineering）’到底在开发什么？”

答案是：**通用交互式 Agent 解决的是“人在场、低频次、开放式探索”的单次任务；而嵌入式应用端 Agent 解决的是“无人值守、高频次、零数据损坏容忍、成本可控、资产可演进”的生产级业务闭环。** 两者在工程架构上存在五个维度的本质鸿沟：

| 对比维度 | 通用交互式 Agent 包办（如 WorkBuddy / Claude Code） | 应用端嵌入式大模型工程（NetLedger 架构范式） |
|---|---|---|
| **1. 无人值守高频调度的 Token 经济学** | 每次唤醒携带庞大通用 System Prompt、数十个通用工具 Schema 与历史对话上下文（单轮动辄 `15,000 - 40,000` tokens）；一天 48 轮（每 30 分钟一次）空转巡检即消耗百万级云端 Token，成本高昂且推理耗时数十秒。 | **端云分层 + `< 600` Token 微上下文（Micro-Context）**：98% 正常窗口由 Go 宿主生成高密度统计摘要交由本机 **3B-4B 端侧小模型**在 `1-2 s` 内完成核验并触发本地脚本，**云端 API Token 消耗为 `0`**；仅在 `< 2%` 真异常窗口才按需升级云端。 |
| **2. 状态账本防幻觉破坏的物理权限边界** | 通用 Agent 持有通用 `write_file` / `edit_file` / `bash` 全权限。一旦模型注意力漂移、输出截断或理解偏差，极易将积累半年的 `10,000` 行 `domain-ledger.tsv` 覆写截断，或算错历史极值 `worst_rtt_ms`。 | **爆炸半径物理隔离（Blast-Radius Isolation）**：**任何大模型均不持有 `domain-ledger.tsv` 的直接写文件句柄！** 模型只能输出受 Schema 约束的调度意图；`worst_rtt_ms = max(old, new)` 单调不减法则与 `tmp -> fsync -> rename` 原子写盘 100% 由确定性代码焊死。 |
| **3. 端侧小模型与云端大模型之间的零信任防呆** | 缺乏跨模型分级审计概念；若让小模型直接驱动大模型或串联多步提示词，上游小模型的幻觉（如把合法 Punycode 域名误判为乱码，或被恶意域名字符串注入指令）会被下游大模型当成“既定事实”盲目放大。 | **宿主硬编码“云端前置合理性审查门禁（Host-Enforced Pre-Flight Sanity Gate）”**：云端大模型被强制要求**第一步先审查端模型发来的升级请求是否合理**（端模型输出被包裹在不可信数据标签内）；若属端模型幻觉误报，云端立即返回 `REJECT_INVALID_REQUEST` 原地熔断终止！ |
| **4. 确定性脚本沉淀与受控演进（HITL 锁）** | 倾向于每轮即兴拼装一次性 Shell/Python 命令或静默改写本地脚本，缺乏严格的暂存区、静态语法预检、快照备份与强制人工签字机制，第二天坏了都不知道哪一轮被改坏。 | **常态走脚本，改脚本必过 HITL 锁**：日常增量合入 100% 走经过验证的确定性工具/脚本；当云端模型判断确需修订既有工具/脚本时，补丁强制落入 `scripts/staging/`，必须在 GUI 弹出 Unified Diff 经**人工点击确认（HITL）**后才备份原脚本并原子替换。 |
| **5. 领域专用原生 GUI vs 滚屏聊天框** | 交互界面是线性滚屏的聊天气泡。用户要查看时延分布、快速勾选 30 个新域名归入分流组、或比对脚本补丁时，被迫在冗长的自然语言对话流里翻找和打字交互。 | **大模型隐形化 + 高密度领域工作台**：大模型退居后台成为流水线内部节点；前端呈现四步状态卡（`:cloview/task-steps`）、`A-F` 时延交互分布图（`:ui/interactive-plot`）、一键归组待办池与内联补丁审批条（`:cloview/approval-banner`）。 |

#### 工程认知提炼：应用端大模型开发到底在开发什么？

通过 NetLedger 的设计可以清晰看到，应用端大模型开发**绝不是“套一层聊天 API 转发用户文字”**，而是在构建以下四项核心工程资产：

1. **“三明治”边界切分器**：精准识别业务流中哪些环节**绝对不能碰大模型**（网络包时间戳采集、`O(N)` 哈希合入、极值比较、原子写盘），哪些环节**恰好处在规则写死太脆弱、小模型语义判断刚刚好**的甜点区（异常采样识别、新陌生域名的业务性质初筛、自然语言健康简报）。
2. **上下文压缩编译器（Context Compiler）**：不把原始几万行日志整包塞给模型，而是用确定性代码先提炼出结构化特征摘要 + 边界异常样本，把模型输入严格压进 `< 600` tokens 的高信噪比窗口，让 3B 端侧模型发挥出媲美大模型的稳定准确率。
3. **跨层级零信任状态机（Zero-Trust State Machine）**：承认“3B 端模型一定会犯错、云端大模型也可能给出危险变更”这一客观事实，在宿主代码中建立**端模型输出 Schema 校验 -> 云端前置合理性审计熔断 -> 脚本修订 staging 沙盒与 HITL 人工审批**的多级防波堤。
4. **领域原生交互映射（Agentic UI Projection）**：把后台异步运行的状态步进、流式分析输出和待决审批事件，映射为不抢焦点、不遮挡空域、一眼可读的原生桌面控件，而不是强迫用户陪模型聊天。

---

## 2. 核心用户画像、场景与四大定时批处理任务闭环

### 2.1 目标用户画像

- **P1 跨网研发与科研重度用户**：本机常驻 Clash / Mihomo / Sing-box（常开 TUN 模式），每日高频访问 GitHub、arXiv、海外技术文档、AI API 与国内办公站点；苦恼于部分小众国外学术/技术网未命中现有代理规则导致直连卡死（`> 2000 ms` 或超时），希望自动沉淀一套精准的 `intl-route-needed.txt` 域名集。
- **P2 桌面隐私与流量秩序关注者**：希望看清本机各种软件在后台偷偷连接了哪些域名，将广告遥测、可疑欺诈域名归入 `risk-fraud-ads.txt` 予以拦截，并对办公、科研、游戏、娱乐流量建立长期清晰的纯文本台账。
- **P3 应用端大模型架构学习与实践者**：希望在一个逻辑真实、文件透明、无需复杂向量库前置负担的桌面工具里，亲手打磨并验证“端侧 3B 定时巡检 + 云端前置合理性审计 + 改脚本强制 HITL 确认 + 本地 Skill 简报”的完整工程闭环。

### 2.2 后台持续零干扰流量侦听与纯文本双层资产

1. **后台持续零干扰侦听（Continuous Passive Listening）**：
   Go 后台守护进程启动后，在不修改系统代理、不安装冲突虚拟网卡、不解密 HTTPS 载荷的前提下（详见 [`ARCHITECTURE.md` §3](ARCHITECTURE.md)），持续侦听本机发起的域名连接流，按固定时间窗口（默认 **30 分钟**，支持配置 `5 / 15 / 30 / 60` 分钟）滚动切分落地为纯文本窗口文件 `workspace/captures/window-YYYYMMDD-HHMM.tsv`，每条记录包含：
   - 访问域名（`domain`，标准化小写 ASCII / Punycode，剥离端口与末尾点号）；
   - 会话发出时间戳（`start_ts`，RFC3339 毫秒级）；
   - 会话截止时间戳（`end_ts`，RFC3339 毫秒级）；
   - **建连/首包响应时延（`rtt_ms`，整数毫秒，超时/失败记 `-1`）** 与状态码（`ok | timeout | reset | dns_fail`）；
   - 观测出口模式（`route_mode`：`DIRECT | PROXY:<group> | LOCAL_SOCKET`）与采集适配器来源。

2. **纯文本全量域名册（`workspace/domain-ledger.tsv`）**：
   系统唯一权威的历史聚合总账，一行对应一个唯一域名，核心字段包含：
   - `domain`：规范化域名（如 `api.semanticscholar.org`）；
   - `first_seen_ts` / `last_seen_ts`：首次与最近一次观测时间；
   - `last_rtt_ms` 与 `last_grade`：最近一次有效观测的响应时延及 `A-F` 五级评级；
   - `worst_rtt_ms` 与 `worst_grade`：**历史最慢访问响应时延及对应最差 `A-F` 评级**（满足单调不劣于历史最差值的不变量，支持人工在优化分流规则后显式重置基线）；
   - `sample_count` / `fail_count`：累计采样次数与超时/失败次数；
   - `last_route`：最近一次出口模式；
   - `groups`：当前已归属的分组标签列表（逗号分隔，未归组记 `-`）。

3. **多套纯文本分组标注名单（`workspace/groups/*.txt`）**：
   按用途拆分为独立单列纯文本文件（支持 `#` 行注释，每行一个根域名或精确域名，按 ASCII 字典序去重排序，可直接作为外部代理或防火墙规则源）：
   - **链路可达性治理组**：
     - `intl-route-needed.txt`：国外网页直连访问困难、高丢包高时延或被阻断，需配置国际代理/分流链路的域名；
   - **安全与内容风险组**：
     - `risk-adult.txt`：涉及成人/NSFW 内容的域名；
     - `risk-fraud-ads.txt`：欺诈钓鱼、恶意软件分发、纯广告联盟或高频隐私追踪遥测域名；
   - **日常业务属性分类组**：
     - `cat-work.txt`：企业办公、协作通讯、云基础设施生产力工具；
     - `cat-research.txt`：学术文献库、开源代码托管、技术文档、大模型与科研服务；
     - `cat-game.txt`：游戏平台、联机匹配服、补丁分发 CDN；
     - `cat-entertainment.txt`：音视频流媒体、社交论坛、资讯阅读与泛娱乐站点；
     - 用户可在 `workspace/groups/` 下按 `cat-<slug>.txt` 约定自由新增自定义分组文件，系统自动发现并加载至 UI 筛选器。

---

### 2.3 定时唤醒后的四大核心批处理任务闭环

每当 **30 分钟定时器**到期（或用户在顶栏点击 **「立即执行一轮（Run Window Now）」** 按钮），Go 后台冻结当前采集窗口文件，唤醒四步状态机流水线（实时投射至左栏 `:cloview/task-steps`）：

#### 任务 (1)：窗口合规性检查与全量域名册确定性增量更新

- Go 宿主先对冻结的 `window-YYYYMMDD-HHMM.tsv` 执行毫秒级基础结构扫描（行数、列数异常行号、非法字符样本、疑似 `fake-ip` 残留样本），组装出 `< 600` tokens 的结构化巡检包发往**本机端侧 3B-4B 模型**。
- 端侧模型综合检查窗口格式规范性与语义合理性（例如：确认域名列未混入裸内网脏字符串、时间戳无未来时间漂移、时延分布无采集器假死全零故障）。
- **合规路径（常态 98%+ 窗口）**：端侧模型输出结构化工具调用指令 `invoke_merge_tool`，由宿主执行预置确定性增量更新工具/脚本，一次性完成 `domain-ledger.tsv` 的读取、最新时延刷新、历史最慢时延单调更新与原子写盘落库。全程不触碰云端 API。

#### 任务 (2)：不合规异常升级云端 API ——「强制前置合理性审查」+「改工具强制 HITL 人工确认」

当端侧模型判定窗口数据存在格式损坏、新型采集边缘异常，或预置合入工具执行返回非零退出码时，状态机进入异常升级分支，向配置的**云端高阶大模型 API** 发起请求。此分支受两道物理铁律约束：

1. **铁律一：云端大模型开头强制审查端模型请求合理性（Pre-Flight Sanity Gate）**
   - 宿主构造云端请求时，将端模型的异常报告与原始窗口抽样行严格封装在不可信数据围栏内，并在云端 System Prompt 与输出 JSON Schema 的**首个必填字段 `request_audit`** 中硬性规定：
     > **云端大模型在构思任何修复动作之前，第一步必须独立核查端模型发来的升级请求是否真实、合理、有原始证据支撑且属于 NetLedger 账本维护职责范围。**
   - **若判定不合理或属端模型错误请求**（例如：端模型发生幻觉把合法的 Punycode 国际化域名 `xn--...` 误报为乱码损坏；或端模型输出格式错乱、被恶意字符串诱导发出了与窗口修复无关的越界请求）：
     - 云端大模型**立即设置 `request_audit.is_valid = false, request_audit.terminate = true`** 并给出简明驳回原因，**禁止输出后续任何修复指令或代码补丁**！
     - Go 宿主收到 `terminate = true` 后立即触发**审计熔断（`REJECT_INVALID_REQUEST`）**：记录端模型误报审计日志；若宿主确定性校验确认原始 TSV 本身其实完全符合严格语法规范，则直接降级执行确定性安全合入（或将疑似脏行隔离至 `captures/quarantine/`），彻底阻断级联幻觉。
2. **铁律二：凡涉及对既有工具/脚本的改动，必须经人工确认（HITL）后才接受修订**
   - 仅当云端前置审查通过（`is_valid = true && terminate = false`）时，云端模型才可在受控分类中选择处置方案：
     - **分支 2A（一次性窗口脏行隔离/数据清洗建议 `data_repair`）**：不触碰任何既有脚本工具，仅给出针对当前窗口坏行的隔离规则（坏行移入 `quarantine/`，其余合法行继续走原脚本合入）；
     - **分支 2B（既有解析/合入工具或脚本逻辑补丁 `tool_patch`）**：例如外部 Mihomo/Sing-box 升级新增了某种元数据后缀导致既有脚本解析失败，云端模型给出了对 `workspace/scripts/` 下既有工具/脚本的修订版与 Unified Diff。
   - 对于**分支 2B（任何既有工具/脚本改动）**：
     - Go 宿主**严禁直接写入生产脚本目录**！补丁文件一律暂存至 `workspace/scripts/staging/<patch-id>/`，自动运行语法/沙盒干跑预检（Dry-Run Check）；
     - 状态机将该步骤置为 `:awaiting-approval`，并在桌面 GUI 左栏弹出醒目的 **`:cloview/approval-banner` 内联审批横幅**，在主视图展示修改前后完整 Unified Diff（`:cloview/diff-preview`）；
     - **只有当人类用户亲自审阅 Diff 并点击「批准应用修订（Approve Patch）」后**，宿主才先将原脚本备份为 `backups/<script>.<timestamp>.bak`，再原子替换生效并重放当前窗口合入；若用户点击「驳回（Reject）」，暂存补丁立即销毁，原脚本纹丝不动。

#### 任务 (3)：未归组新域名按根域名折叠入池与人机协同标注

- 合入完成后，宿主将本轮出现的所有域名与 `workspace/groups/*.txt` 现有全集做差集匹配。
- 对尚未归入任何分组名单的新域名，使用内置 Public Suffix List（PSL）提取注册根域名（`eTLD+1`，例如将 `r4---sn-i3b7kn7d.googlevideo.com` 与 `r1---sn-a5mekn6z.googlevideo.com` 折叠为根域名 `googlevideo.com` 并保留观测子域名计数与样本），避免 CDN 随机子域名风暴淹没人类视线。
- 结合时延特征自动附加启发式候选提示：例如某未归组域名在 `DIRECT` 直连模式下出现 `D` 级（`>= 800 ms`）或 `F` 级（`> 2500 ms` / 超时失败），自动打上 `[candidate:intl-route]` 提示标记，增量写入预设待办池 `workspace/inbox-unclassified.tsv`。
- 用户可在主窗口 **Tab 2「待标注新域名」** 中一键点选标签完成归组；也可点击 **「端/云模型辅助批量分类建议」**，由模型对陌生域名给出建议分类标签与一句理由（如“知名广告追踪域名 -> 建议 `risk-fraud-ads`”或“海外学术期刊源站且直连 1950ms -> 建议 `cat-research` + `intl-route-needed`”），**模型建议仅在界面预勾选高亮，最终写入 `groups/*.txt` 仍由用户点击确认提交**。

#### 任务 (4)：基于本地预设 Skill 模板（`skills/*.md`）生成周期网络健康简报

- 系统支持从 `workspace/skills/*.md` 加载本地可编辑的分析模板（类似轻量化 `Skill` 定义，含 YAML Frontmatter 与分析维度指令，用户可随时自行增删改模板文件）。
- 出厂预置三套高频实用模板：
  1. `window-health-digest.md`（**30 分钟窗口链路健康快报**：汇总本轮总访问域名数、`D/F` 慢站与超时失败 Top 榜、疑似需加入国际链路的站点清单）；
  2. `tracker-and-risk-audit.md`（**后台静默连接与风险域名巡检**：聚焦非浏览器主动交互时段高频连接的新陌生域名、疑似广告遥测与风险站点）；
  3. `daily-browsing-profile.md`（**办公/科研/娱乐流量结构与劣化对比简报**：统计各业务分组占比及今日相比历史基线显著变慢的域名）。
- 端侧模型（或用户显式指定云端模型）严格依据模板约束与宿主提供的结构化统计表生成简洁、无废话的 Markdown 报告，经由 `cloview.core.stream` 实时流式呈现在 **Tab 3「Skill 分析简报」**（`:ui/stream-view {:format :markdown}` / `:ui/markdown-view`）并自动归档至 `workspace/reports/`。

---

## 3. 时延口径辨析与规范五级评级体系（`A / B / C / D / F`）

### 3.1 关键工程辨析：建连/首包响应时延（`rtt_ms`） vs 会话驻留时长（`end_ts - start_ts`）

在桌面网络流量采集中，最容易犯的致命设计错误就是把 `end_ts - start_ts` 当作“网站访问时延”：

- 在 HTTP/2 多路复用、HTTP/3 (QUIC) 空闲保活以及 WebSocket / SSE 长连接普及的今天，一个 `35 ms` 秒开的飞书或 GitHub 页面，其底层连接会话往往保持打开 `120,000 ms - 600,000 ms`；若用会话总时长评级，所有现代高频快站都会被荒谬地判为最慢级。
- 反之，一个在 Clash TUN `fake-ip`（`198.18.0.0/15`）模式下被本地虚拟网卡瞬间应答 `SYN-ACK` 的跨洋慢网站，其本机 Socket 握手耗时仅有 `< 1 ms`，但真实远端首包返回却高达 `2,100 ms` 甚至超时断开。

因此，NetLedger 建立严格分离的双指标口径（详见 [`ARCHITECTURE.md` §3.2](ARCHITECTURE.md) 采集实现）：

| 指标字段 | 物理定义 | 用途边界 |
|---|---|---|
| `start_ts` / `end_ts` | 网络流会话首次建连时间戳与连接关闭（或窗口切分快照）时间戳 | 仅用于刻画“何时访问、会话持续多久、活跃时间窗分布”，**绝不参与 `A-F` 快慢评级**。 |
| `rtt_ms` + `status` | **真实远端建连/TLS 首包响应往返时延**（毫秒整数；超时、RST 或 DNS 阻断失败统一记 `rtt_ms = -1` 并标记 `status = timeout \| reset \| dns_fail`） | **唯一决定 `A-F` 五级体验评级的权威指标**。严禁使用未穿透 `fake-ip` 的本地环回伪延迟。 |

### 3.2 规范五级时延评级标准（`A / B / C / D / F`）

| 评级代码 | 判定条件（`status` 与 `rtt_ms`） | 体感语义定义 | 典型网络特征与分流治理指引 |
|---|---|---|---|
| **`A`** | `status == ok` 且 `0 <= rtt_ms < 80` | **极速（Excellent）** | 同城/国内骨干优质 CDN、局域网服务或极低延迟专线节点；点击即开，零感知等待。 |
| **`B`** | `status == ok` 且 `80 <= rtt_ms < 250` | **良好（Good）** | 国内跨运营商常规站点，或经由香港/日本/新加坡等亚太优质国际链路访问海外站点；浏览顺畅。 |
| **`C`** | `status == ok` 且 `250 <= rtt_ms < 800` | **一般（Fair）** | 美西/欧洲远距离正常链路或高峰期轻度拥塞节点；页面首屏有轻微停顿但仍可正常交互。 |
| **`D`** | `status == ok` 且 `800 <= rtt_ms <= 2500` | **缓慢（Slow）** | 跨洋高丢包直连、国际出口拥塞或重度限速站点；网页加载明显卡顿转圈。若 `route_mode == DIRECT`，自动标记为 **`[candidate:intl-route]`** 重点候选。 |
| **`F`** | `status != ok`（`rtt_ms < 0` 超时/连接重置/DNS 失败）或 `rtt_ms > 2500` | **极差/不可达（Failing）** | 直连黑洞超时、TCP RST 阻断、死节点或响应超过 2.5 秒的瘫痪服务；强烈提示需切换国际分流链路或排查失效/恶意域名。 |

### 3.3 全量域名册的“最近时延 + 历史最慢时延”更新法则

设域名 $d$ 在 `domain-ledger.tsv` 中的既有记录为 $(r_{\text{last}}, g_{\text{last}}, r_{\text{worst}}, g_{\text{worst}})$，本轮新观测样本的劣化序定义为：评级序 $A < B < C < D < F$；同为有效正数时延（`A..D` 及 `> 2500 ms` 的慢成功 `F`）按 `rtt_ms` 数值越大越慢；而连接失败/超时（`status != ok, rtt_ms = -1`）在劣化序中视为最严重等级 `F`（在账本中记录 `worst_grade = F`，且保留历史观测到的最大超时阈值或最大正耗时并在 `fail_count` 中累加）。每次增量合入严格保证：

1. **即时水位刷新**：`last_rtt_ms`、`last_grade`、`last_seen_ts`、`last_route` 总是更新为本窗口该域名最新一次采样的真实状态；
2. **最差水位单调不减**：`worst_grade` 永远等于 `max_severity(old_worst_grade, window_worst_grade)`，`worst_rtt_ms` 单调保留历史最高有效耗时（若仅发生过失败超时则记 `-1` 配合 `worst_grade = F`），绝不会因为后续某次缓存命中变快而掩盖该域名曾发生过严重卡顿的历史事实；
3. **规则调优后的受控基线重置**：当用户将某 `D/F` 级海外域名加入 `intl-route-needed.txt` 并启用代理分流后，可在 UI 对该域名（或整组）点击「重置历史最差基线（Reset Worst Baseline）」，以便从下一窗口起干净地检验新分流规则是否彻底消除了 `D/F` 级慢响应。

---

## 4. 桌面 UI 四区布局（Cloview JavaFX & ClojureCLR WPF 共享 `.cljc`）与完整 UI 状态矩阵

### 4.1 桌面工作台四区线框布局

NetLedger 前端 ~90% 代码编写于单一跨平台 `shared/src/netledger/core.cljc` 中，同时原生渲染于 **JavaFX (Clojure/JVM)** 与 **WPF (ClojureCLR)**，全面采用无障碍“非纯颜色指示（文本评级码 `[A]..[F]` + 语义徽章）”与切片记忆化（`cloview.core.memo/memo-view`）：

```text
+--------------------------------------------------------------------------------------------------+
| [:cloview/header-bar] NetLedger Watchdog                                                         |
| [Adapter A: Mihomo Readonly :9090] [Next Batch: 14:22 | Run Window Now] [Edge: Qwen-3B] [Theme]  |
+-------------------------------+------------------------------------------------------------------+
| Left Rail (~30% width)        | Right Main Workbench (~70% width, [:ui/tabs] 3 warm memo tabs)   |
|                               |                                                                  |
| 1. [:cloview/task-steps]      | [Tab 1: Domain Ledger] [Tab 2: New Inbox (12)] [Tab 3: Reports]  |
|    Window 20261209-2100       | ---------------------------------------------------------------- |
|    [DONE] 1. Edge TSV Audit   | KPI Row: [Total: 1,428] [Slow D/F: 64] [Intl: 182] [Inbox: 12]   |
|    [WAIT] 2. Cloud Gate/HITL  |                                                                  |
|    [PEND] 3. Inbox eTLD+1     | [:ui/interactive-plot] (Tier 1 60-120fps Canvas Overlay)         |
|    [PEND] 4. Skill Digest     |  - Left panel: A / B / C / D / F Grade Distribution Bars         |
|                               |  - Right panel: Window P50 / P95 RTT Timeline (brush to filter)  |
| 2. [:cloview/approval-banner] | ---------------------------------------------------------------- |
|    (Airspace-safe inline!     | Domain Ledger List ([:cloview/card {:shadow :none}] + search):   |
|     Shown ONLY when a script  |  github.com          Last:  92ms [B] | Worst:  410ms [C] | work  |
|     patch awaits HITL signoff)|  dl.acm.org          Last: 1840ms[D] | Worst: 3120ms [F] | intl  |
|    [View Diff] [Approve] [No] |  telemetry.foo.example Last: 145ms[B]| Worst:  290ms [C] | risk  |
|                               |                                                                  |
| 3. [:cloview/chip-group]      | (Tab 2 mounts eTLD+1 Inbox batch tagger & LLM suggestion review; |
|    Grades: [A][B][C][D][F]    |  Tab 3 mounts :ui/stream-view/:ui/markdown-view & :diff-preview) |
|    Groups: [intl][risk][work] |                                                                  |
|            [research][game]   |                                                                  |
+-------------------------------+------------------------------------------------------------------+
| [:cloview/collapsible-drawer] Live Capture & Batch Pipeline Console                              |
| [:ui/stream-view {:format :log :max-lines 2000}] (Zero-WebView native TextArea/TextBox tailing)  |
| 21:00:02 [INFO] Frozen window-20261209-2100.tsv (342 flows, 89 unique domains, 0 fake-ip leaks)  |
+--------------------------------------------------------------------------------------------------+
```

### 4.2 四区核心 Cloview 组件映射规范

1. **顶栏（`:cloview/header-bar`）**：
   - 左侧（`:leading`）：当前激活流量侦听适配器徽章（`:cloview/badge`）、`Fake-IP` 防护徽章与端侧模型预设选择器；
   - 中部（`:center`）：三套回放/在线场景选择器 + **「立即执行窗口（Run Window Now）」** 主按钮 / 「取消执行（Cancel Run）」按钮 + 30 分钟自动巡检开关；
   - 右侧（`:trailing`）：中性自名三语切换器 `:cloview/locale-switcher`（`English` / `繁體中文` / `简体中文`，同步更新全界面与原生窗口标题，1380px 宽度下零按钮省略号截断），以及 `:fluent` / `:gnome` / `:modern` 与亮暗主题即时切换器。
2. **左栏（`:ui/split-view` 左侧约 `30%`）**：
   - **`:cloview/task-steps`**：折叠式四步批处理追踪器，严格遵循非纯颜色状态标识（`[DONE]` `:done`、`[RUN]` `:in-progress`、`[WAIT-HITL]` `:awaiting-approval`、`[REJECTED]` `:failed`、`[SKIP]` `:skipped`），点击任意步骤即可将右侧 Tab 3 切换至该步对应的审计报告或流输出；
   - **`:cloview/approval-banner`**：**严禁使用 `:ui/modal` 弹窗！** 因为右侧 Tab 3 挂载了基于原生 `WebView2` / JavaFX `WebView` 的 `:ui/markdown-view`，在 Windows WPF 下 Win32 `CoreWebView2` 子窗口具有独立 HWND 空域（Airspace），会遮挡同窗口内的 WPF 矢量模态遮罩层。采用左栏/主区顶部内联 `:cloview/approval-banner` 可 100% 规避 HWND 遮挡，并允许用户一边自由上下滚动审阅右侧脚本 Diff，一边点击「批准修订」或「驳回丢弃」；
   - **选定域名快速编辑卡（Selected Domain Quick-Edit）**：零手动输入体验——点击右侧 Tab 1 / Tab 2 任意域名行的「选入编辑（Edit）」按钮、右键上下文菜单、慢域名 RTT 柱条或 Tab 3 `[domain:...]` 引用标签，即可一键带入目标域名与现有分组（子域名还支持一键切换为 `eTLD+1` 根域名），通过 7 组标签开关与 `replace: true` 原子增删/清空 `workspace/groups/*.txt`（含解除父级根域名继承的分组）；
   - **多维筛选与规则导出面板（`:cloview/chip-group` + `:ui/text-input` + `:ui/select`）**：支持按最近评级、历史最慢评级、所属 `groups/*.txt` 分组以及域名子串即时过滤（附一键清除按钮与显式导出目标分组选择器，配合 `memo/memo-last` 派生缓存）。
3. **右主工作台（`:ui/split-view` 右侧约 `70%`，三个常驻 `memo-view` 标签页）**：
   - **Tab 1 `Domain Ledger`（全量域名册与时延可视化）**：顶部 4 张 `:cloview/stat-card` KPI 卡片；中部挂载 `cloview.bridge.plot/interactive-plot-view`（`:ui/interactive-plot`），左半幅绘制 `A/B/C/D/F` 域名数量分布柱状图（点击任一柱直接按该评级筛选），右半幅绘制近期各 30 分钟窗口的 P50/P95 时延轨迹（水平框选时间段即可查看该时段劣化域名）；下部为高性能 `:cloview/card {:shadow :none}` 域名台账列表（显式关闭 WPF 阴影渲染以保障千级条目 60-120 fps 顺滑滚动）。
   - **Tab 2 `Unclassified Inbox`（新域名折叠待办池）**：展示 `inbox-unclassified.tsv` 中按 `eTLD+1` 折叠后的待归组根域名卡片（含子域名折叠数、代表样本、最慢时延评级、`[candidate:intl-route]` 自动提示徽章），每行提供分组快捷开关（`intl` / `work` / `research` / `game` / `ent` / `ads-fraud` / `adult`），顶部提供「提交已选归组（原子写入 `groups/*.txt`）」与「请求大模型批量分类建议（预填待审）」按钮。
   - **Tab 3 `Skill Reports & Diff`（分析简报与脚本补丁审阅台）**：上方模板选择器（枚举 `workspace/skills/*.md`）与「生成简报」按钮；主区域在流式生成期间挂载 `:ui/stream-view {:format :markdown :follow-bottom? true}`，归档态挂载 `:ui/markdown-view`（同步当前亮暗主题 CSS 变量）；当处于 `:awaiting-approval` 状态时，切换或分栏显示 `:cloview/diff-preview` 呈现待审脚本的完整 Unified Diff、静态预检退出码及回滚路径说明。
4. **底部可折叠日志抽屉（`:cloview/collapsible-drawer`）**：
   - 内置零 WebView 的原生 `:ui/stream-view {:format :log :max-lines 2000}`，通过 `cloview.core.stream` 30-60 Hz 批量合并追加后台采集摘要、端模型 JSON 判定耗时、云端 `request_audit` 审查回执及脚本子进程日志，零 `app-db` 字符串拼接抖动。

### 4.3 完整 UI 状态矩阵（Exhaustive UI State Matrix）

| 运行状态 | 顶栏指示与可执行操作 | 左栏 `:cloview/task-steps` 与审批条 | 右主工作台三标签页行为 | 底部 `:log` 抽屉 |
|---|---|---|---|---|
| **S1. 被动侦听待命态**<br>`Passive Listening` | 适配器绿标在线；倒计时每秒递减；`[Run Window Now]` 可点击 | 展示上一轮完成摘要（如 `Last batch 18m ago · 4/4 done`）；无审批条 | Tab 1/2/3 全部自由浏览、筛选、手动归组与重置最差基线 | 低频输出窗口采样计数心跳 |
| **S2. 端模型定检与脚本合入态**<br>`Step 1 Running` | 显示 `Running Batch #N...`；切换为 `[Cancel Run]` 按钮 | Step 1 `:in-progress`（显示端模型推理耗时）；Step 2 `skipped/pending` | Tab 1 保持旧快照无闪烁可读；合入落盘瞬间平滑刷新 KPI、图表与列表 | 实时打印窗口预检统计、端模型判定 JSON 与合入行数 |
| **S3. 云端前置审查熔断态**<br>`Step 2 Circuit-Broken` | 云端徽章短暂闪烁提示 `Audit Rejected (1)`；恢复待命倒计时 | Step 1 `:failed`（端模型上报异常）-> Step 2 `:done` 附带醒目 `[AUDIT-TERMINATED]` 警告副标题；**不弹出脚本审批条** | 点击 Step 2 在 Tab 3 展示云端 `request_audit` 驳回报告（说明为何端模型属误报/幻觉）及宿主降级安全处置结果 | 记录 `[WARN] Cloud pre-flight audit terminated invalid edge escalation` |
| **S4. 待人工审批脚本补丁态**<br>`Step 2 Awaiting HITL` | 顶栏显示 `:warning` 徽章 `1 Patch Pending HITL`；新批次自动排队不覆盖暂存补丁 | Step 2 锁定为 `:awaiting-approval`；**左栏展开内联 `:cloview/approval-banner`**（绝不用 `:ui/modal`） | 自动高亮或引导至 Tab 3 `:cloview/diff-preview`，完整展示脚本修改前后行级 Diff、修改理由及干跑测试结果 | 打印 `staging/` 暂存路径与静态语法检查结果 |
| **S5. 待办池协同标注态**<br>`Inbox Triage` | 正常倒计时 | 显示当前待办计数 | Tab 2 支持手动勾选或点击「模型辅助分类建议」（建议项带 `[Suggested]` 虚线框标记，未点提交前不改 `groups/*.txt`） | 记录归组写入的精确文件名与增删行数 |
| **S6. Skill 简报流式生成态**<br>`Step 4 Streaming` | `[Cancel Run]` 可随时中断生成（`< 50 ms` 断开推理流） | Step 4 `:in-progress`（显示实时 `tok/s`） | Tab 3 `:ui/stream-view {:format :markdown}` 块冻结增量渲染，用户上滚阅读时 `< 24 px` 智能暂停自动滚底 | 输出所选 `skills/*.md` 名称与上下文 Token 统计 |
| **S7. 无模型离线降级态**<br>`Model-Offline Fallback` | 端/云徽章显示 `Offline (Deterministic Mode)`；无报错弹窗骚扰 | Step 1 自动走 Go 内置严格 TSV 语法校验 + 确定性合入；Step 2/4 标记 `:skipped` | **Tab 1 全量域名册、时延图表与 Tab 2 手动折叠归组 100% 正常可用**；仅禁用模型建议与自动文字简报按钮 | 提示当前处于纯确定性无模型模式 |

---

## 5. 明确非目标（Explicit Non-Goals）与可追踪验收标准（`PRD-001` .. `PRD-016`）

### 5.1 明确非目标（Non-Goals）

1. **绝不充当代理转发内核或防火墙驱动**：NetLedger 是只读流量观察员与纯文本规则册维护台，不接管数据包转发，不安装 TUN 虚拟网卡、WFP 内核过滤驱动或 Npcap 抓包驱动，不修改操作系统全局系统代理。
2. **绝不解密 HTTPS/TLS 业务载荷或抓取网页正文**：仅采集域名级连接元数据（`domain`、起止时间、`rtt_ms`、出口模式），绝不安装自签名根证书劫持解密用户的请求 URL 路径、Header、Cookie 或正文。
3. **绝不赋予任何大模型直接覆写全量账本或静默热更脚本的权力**：杜绝一切未经宿主状态机校验与人工确认的自修改代码（Self-Modifying Code without HITL）行为。
4. **绝不绑定任何专有云账号或闭源云端存储**：所有数据 100% 存储在本地工作区纯文本目录中；端侧与云端模型均通过标准 OpenAI 兼容接口可插拔配置，且在零大模型离线环境下核心采集与域名册功能完整可用。

### 5.2 可追踪验收标准清单（`PRD-001` .. `PRD-016`）

每一条需求在 [`API_SPEC.md`](API_SPEC.md) 与 [`TEST_PLAN.md`](TEST_PLAN.md) 中均具有双向追踪映射：

| 需求 ID | 类别 | 可量化验收判据（Pass / Fail Oracle） |
|---|---|---|
| **`PRD-001`** | 零干扰共存 | 在 Windows/macOS/Linux 开启 Clash/Mihomo/Sing-box TUN 模式期间启动、运行及退出 NetLedger，操作系统代理注册表/设置项、路由表、虚拟网卡列表与系统根证书库前后 `diff` 必须为 **0 变更**。 |
| **`PRD-002`** | 防 `fake-ip` 失真 | 当宿主处于 TUN `fake-ip`（`198.18.0.0/15`）环境时，采集器绝不将本机虚拟网卡 `< 1 ms` 的环回握手耗时记为海外站点真实 `rtt_ms`，且落入窗口 TSV 的记录必须还原为真实嗅探域名（非裸 `198.18.x.x`）。 |
| **`PRD-003`** | 时延与会话分离 | 窗口 TSV 与账本严格区分会话起止时间戳（`start_ts`, `end_ts`）与建连/首包响应时延（`rtt_ms`）；长连接保活数分钟但首包响应 `< 80 ms` 的站点必须被评为 **`A` 级**而非 `F` 级。 |
| **`PRD-004`** | 五级评级准确性 | 给定任意 `rtt_ms` 与 `status` 样本，评级函数必须 100% 精确映射至 `A (<80ms)`、`B (80-250ms)`、`C (250-800ms)`、`D (800-2500ms)`、`F (>2500ms 或 status!=ok)` 边界值无歧义。 |
| **`PRD-005`** | 账本单调与原子性 | `domain-ledger.tsv` 增量合入满足时间复杂度 $O(N + M)$，对任意域名其 `worst_grade` 与历史最大有效 `worst_rtt_ms` 满足**单调不减**（除非用户显式执行重置基线）；写盘采用临时文件 `fsync + rename`，中途断电或强杀进程绝不产生半截损坏文件。 |
| **`PRD-006`** | 纯文本分组兼容 | `workspace/groups/*.txt` 涵盖国际链路、成人风险、欺诈广告及办公/科研/游戏/娱乐分类，严格保持 UTF-8 单行单域名 + `#` 注释格式，去重有序，可直接被 Clash `domain-set` / AdGuard 规则加载器零报错解析。 |
| **`PRD-007`** | 定时与手动双触发 | 支持默认 30 分钟可配置定时批处理调度，且顶栏 `[Run Window Now]` 按钮可立即冻结当前窗口并触发完整四步状态机；正在运行时再次点击不会并发重入写坏账本。 |
| **`PRD-008`** | 端模型零云耗巡检 | 对于格式与语义合规的常规采集窗口，端侧 3B-4B 模型在 `< 600` input tokens 预算内完成检查并触发预置确定性合入脚本，**云端大模型 API 请求次数严格等于 `0`**。 |
| **`PRD-009`** | **云端前置合理性熔断** | 当端模型因幻觉、误判或恶意域名注入而向云端发起不合理/错误升级请求时，云端大模型在响应开头的 `request_audit` 阶段必须识别并返回 `is_valid=false, terminate=true`，宿主立即终止升级流程（`REJECT_INVALID_REQUEST`），不执行任何后续修复或脚本生成。 |
| **`PRD-010`** | **改脚本强制 HITL 锁** | 当云端模型通过前置审查并提出需要修改既有解析/合入脚本或工具（`resolution_kind="tool_patch"`）时，未经用户在 GUI 点击批准（`patch/approve`），`workspace/scripts/` 下所有生产脚本文件的 SHA-256 哈希必须保持 **100% 不变**。 |
| **`PRD-011`** | 补丁备份与回滚 | 用户批准脚本补丁后，宿主必须在替换前生成时间戳 `.bak` 备份并在干跑校验通过后原子切换；若新脚本首次实战运行失败或用户点击一键回滚，可秒级恢复至上一 `.bak` 版本。 |
| **`PRD-012`** | `eTLD+1` 折叠待办池 | 未在任何 `groups/*.txt` 中出现的新域名必须按 Public Suffix List `eTLD+1` 根域名折叠进入 `inbox-unclassified.tsv`（例如 100 个随机 CDN 子域名折叠为 1 条根域名待办项），且直连 `D/F` 级域名自动携带 `[candidate:intl-route]` 提示。 |
| **`PRD-013`** | 待办归组人工确认 | 无论是人工勾选还是调用大模型批量分类建议，只有用户显式点击提交确认后才写入 `groups/*.txt` 并从 `inbox-unclassified.tsv` 移除，同步刷新 `domain-ledger.tsv` 的 `groups` 列。 |
| **`PRD-014`** | 本地 Skill 简报 | 宿主自动扫描 `workspace/skills/*.md` 模板，生成简洁准确的周期网络健康 Markdown 简报，流式投递至前端并归档落盘。 |
| **`PRD-015`** | 跨宿主 UI 与空域安全 | 同一份 `shared/*.cljc` 视图在 **JavaFX** 与 **ClojureCLR WPF** 上均正常渲染四区界面；HITL 审批必须采用内联 `:cloview/approval-banner`，在含 WebView 的页面上 **0 次使用 `:ui/modal`**，彻底杜绝 WPF `WebView2` HWND 空域遮挡。 |
| **`PRD-016`** | 无模型离线优雅降级 | 当端侧模型服务（如 Ollama）未启动且未配置云端 API Key 时，NetLedger 不崩溃、不阻塞，自动降级为“Go 严格语法校验 + 确定性账本合入 + 图表展示 + 手动归组”的完整轻量监控模式。 |
