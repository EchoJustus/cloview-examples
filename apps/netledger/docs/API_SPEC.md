# NetLedger 前后端 JSON-RPC 契约与消息 Schema（Layer 3a — `API_SPEC.md`）

- **所属阶段**：Stage 4A（`apps/netledger` — `M0` 接口契约基线，MIT 许可）
- **协议版本**：`cloview-bridge/1`（NDJSON / JSON-RPC 2.0 over `stdin` & `stdout`）
- **契约追踪前缀**：`RPC-001` .. `RPC-012`
- **关联文档**：[`PRD.md`](PRD.md) · [`ARCHITECTURE.md`](ARCHITECTURE.md) · [`TECH_DESIGN.md`](TECH_DESIGN.md) · [`CONTEXT_MAP.md`](CONTEXT_MAP.md) · [`TEST_PLAN.md`](TEST_PLAN.md)

---

## 1. Go Mode B `backend-manifest.json` 启动契约

`apps/netledger/backend/backend-manifest.json` 严格遵循 `cloview.bridge.manifest` v1 规范，直接拉起零 CGO 静态编译的 `netledgerd` 守护进程（绝不经由 `cmd /c` 或 `sh -c` Shell 包装）：

```json
{
  "manifest_version": 1,
  "id": "netledger",
  "name": "NetLedger Go Edge-Cloud Watchdog",
  "protocol": "cloview-bridge/1",
  "command": {
    "windows": ["${appDir}/backend/bin/windows-amd64/netledgerd.exe", "--workspace", "${dataDir}/netledger/workspace"],
    "macos":   ["${appDir}/backend/bin/darwin-arm64/netledgerd", "--workspace", "${dataDir}/netledger/workspace"],
    "linux":   ["${appDir}/backend/bin/linux-amd64/netledgerd", "--workspace", "${dataDir}/netledger/workspace"],
    "default": ["go", "run", "${appDir}/backend/go/cmd/netledgerd", "--workspace", "${dataDir}/netledger/workspace"]
  },
  "cwd": "${appDir}",
  "env": {
    "NETLEDGER_DATA_DIR": "${dataDir}/netledger",
    "NETLEDGER_TEMP_DIR": "${tempDir}/netledger"
  },
  "start": "on-launch",
  "startup_timeout_ms": 15000,
  "request_timeout_ms": 120000,
  "shutdown_timeout_ms": 3000,
  "restart": {
    "policy": "on-crash",
    "max_restarts": 3,
    "window_ms": 60000
  },
  "max_message_bytes": 16777216
}
```

### 1.1 `cloview-bridge/1` 保留握手与控制消息

1. **`$/initialize`（GUI -> Go，首条请求）**：
   - Request `params`：`{"protocol": "cloview-bridge/1", "app": {"name": "netledger", "version": "0.1.0"}}`
   - Result：`{"protocol": "cloview-bridge/1", "name": "netledgerd", "version": "0.1.0", "methods": ["collector/get-status", "collector/configure", "collector/import-window", "ledger/query", "ledger/reset-worst-baseline", "batch/run-now", "patch/approve", "patch/reject", "patch/rollback", "inbox/list-and-suggest", "groups/apply-tags", "groups/export-ruleset", "skills/run-report", "plot/render"]}`
2. **`$/shutdown`（GUI -> Go）**：停止接收新请求，2 秒内排空正在执行的原子写盘并终止在途 SSE 连接，返回 `null` 后退出；若 `stdin` 出现 `EOF`，立即刷盘退出（零孤儿进程）。
3. **`$/cancel`（GUI -> Go Notification）**：`{"id": 42}`，触发对应请求 `context.CancelFunc()`，在 `< 50 ms` 内中断 HTTP/SSE 套接字。

---

## 2. 应用层 JSON-RPC 2.0 方法全集（`RPC-001` .. `RPC-012`）

> **跨平台数值编码规则**：所有毫秒时延、计数、时间戳或百分比基点均采用整数或 ISO-8601 字符串传输，严禁在 JSON 中拼接非确定性浮点格式字符串。

### `RPC-001` — `collector/get-status`

查询当前零干扰流量侦听适配器状态、定时器倒计时、端/云模型连通性以及是否存在待人工审批的脚本补丁。

- **Params**：`{}`
- **Result**：
  ```json
  {
    "active_adapter": "adapter_a",
    "adapter_detail": "Mihomo External-Controller Readonly (ws://127.0.0.1:9090)",
    "system_proxy_untouched": true,
    "fake_ip_guard_active": true,
    "window_interval_sec": 1800,
    "next_batch_in_sec": 862,
    "active_window_flows": 184,
    "active_window_unique_domains": 47,
    "edge_llm": {
      "provider": "ollama",
      "base_url": "http://127.0.0.1:11434/v1",
      "model": "qwen2.5:3b-instruct",
      "online": true
    },
    "cloud_llm": {
      "configured": true,
      "model": "gpt-4.1",
      "pre_flight_audit_enforced": true
    },
    "pending_hitl_patch": null
  }
  ```

### `RPC-002` — `collector/configure`

运行时热更新侦听器参数、批处理周期及端/云 OpenAI 兼容端点配置（绝不修改操作系统代理）。

- **Params**：
  ```json
  {
    "preferred_adapter": "auto",
    "controller_url": "http://127.0.0.1:9090",
    "controller_secret": "",
    "mixed_proxy_probe_url": "http://127.0.0.1:7890",
    "window_interval_sec": 1800,
    "edge_base_url": "http://127.0.0.1:11434/v1",
    "edge_model": "qwen2.5:3b-instruct",
    "cloud_base_url": "https://api.openai.com/v1",
    "cloud_model": "gpt-4.1",
    "auto_run_skill": "window-health-digest"
  }
  ```
- **Result**：同 `RPC-001` 最新状态快照。

### `RPC-003` — `collector/import-window`

导入离线或测试构造的 `window-*.tsv` 文件作为待处理窗口（用于历史回放、故障注入演示与 100% 离线确定性测试）。

- **Params**：`{"source_tsv_path": "captures/window-20261209-2100.tsv", "trigger_batch": false}`
- **Result**：`{"window_id": "20261209-2100", "row_count": 342, "staged_path": "captures/window-20261209-2100.tsv"}`

### `RPC-004` — `ledger/query`

按评级、最慢评级、分组标签、搜索词及时间范围查询 `domain-ledger.tsv` 及顶部 KPI 汇总。

- **Params**：
  ```json
  {
    "search": "",
    "last_grades": ["A", "B", "C", "D", "F"],
    "worst_grades": ["D", "F"],
    "groups": ["intl-route-needed", "-"],
    "sort_by": "worst_rtt_desc",
    "offset": 0,
    "limit": 200
  }
  ```
- **Result**：
  ```json
  {
    "kpis": {
      "total_domains": 1428,
      "slow_df_domains": 64,
      "intl_group_count": 182,
      "unclassified_inbox_roots": 12
    },
    "total_matched": 64,
    "rows": [
      {
        "domain": "dl.acm.org",
        "root_domain": "acm.org",
        "first_seen_ts": "2026-11-15T14:20:11+08:00",
        "last_seen_ts": "2026-12-09T20:38:41+08:00",
        "last_rtt_ms": 1845,
        "last_grade": "D",
        "worst_rtt_ms": 2890,
        "worst_grade": "F",
        "sample_count": 19,
        "fail_count": 4,
        "last_route": "DIRECT",
        "groups": ["cat-research", "intl-route-needed"]
      }
    ]
  }
  ```

### `RPC-005` — `ledger/reset-worst-baseline`

当用户优化代理分流规则后，显式将指定域名（或整组）的 `worst_rtt_ms` / `worst_grade` 重置为当前 `last_rtt_ms` / `last_grade`，以观测新分流规则效果。

- **Params**：`{"domains": ["dl.acm.org"], "group": null}`
- **Result**：`{"reset_count": 1, "ledger_updated_ts": "2026-12-09T21:10:00+08:00"}`

### `RPC-006` — `batch/run-now`（流式方法 `:backend/stream`）

立即冻结当前活动窗口（或指定导入窗口）并运行四步批处理状态机。执行期间通过 `$/progress` 推送步骤状态跃迁，通过 `$/stream` 推送控制台日志与 Step 4 简报 Markdown 流。

- **Params**：`{"window_id": "active", "skill_name": "window-health-digest"}`
- **Result（流结束或挂起 HITL 时返回）**：
  ```json
  {
    "run_id": "run-20261209-210002",
    "window_id": "20261209-2100",
    "final_state": "completed",
    "cloud_api_called": false,
    "cloud_audit_verdict": "NOT_INVOKED",
    "merged_domains": 89,
    "new_inbox_roots": 12,
    "pending_patch": null,
    "report_path": "reports/digest-20261209-2100.md"
  }
  ```
  *(注：若在 Step 2 触发脚本修订等待人工确认，则 `final_state` 返回 `"awaiting_hitl_approval"`，并填充 `pending_patch` 对象供 `:cloview/approval-banner` 与 `:cloview/diff-preview` 渲染。)*

### `RPC-007` — `batch/cancel`

显式取消指定 `run_id` 的进行中批处理或 Skill 流生成（与桥接层 `:backend/cancel` / `$/cancel` 幂等互通）。

- **Params**：`{"run_id": "run-20261209-210002"}`
- **Result**：`{"cancelled": true, "run_id": "run-20261209-210002"}`

### `RPC-008` — `patch/approve`（HITL 人工批准脚本修订）

人类用户在 GUI 审阅 `:cloview/diff-preview` 后点击「批准应用修订」触发。宿主验证基线哈希一致后生成 `.bak` 快照、原子替换脚本并重放窗口合入。

- **Params**：
  ```json
  {
    "gate_id": "patch-0042",
    "target_script": "scripts/merge_window.bb",
    "expected_base_sha256": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
  }
  ```
- **Result**：
  ```json
  {
    "applied": true,
    "gate_id": "patch-0042",
    "backup_path": "scripts/backups/merge_window.bb.20261209-210412.9f86d081.bak",
    "new_sha256": "4b227777d4dd1fc61c6f884f48641d02b4d121d3fd328cb08b5531fcacdabf8a",
    "replay_merged_domains": 89
  }
  ```

### `RPC-009` — `patch/reject` 与 `patch/rollback`

- **`patch/reject` Params**：`{"gate_id": "patch-0042", "quarantine_bad_rows": true}`
  - **Result**：`{"rejected": true, "staging_purged": true, "original_script_intact": true}`
- **`patch/rollback` Params**：`{"target_script": "scripts/merge_window.bb", "backup_path": "latest"}`
  - **Result**：`{"rolled_back": true, "restored_from": "scripts/backups/merge_window.bb.20261209-210412.9f86d081.bak"}`

### `RPC-010` — `inbox/list-and-suggest`

读取 `inbox-unclassified.tsv` 折叠待办列表；当 `suggest_tier` 为 `"edge"` 或 `"cloud"` 时，请求模型返回**非绑定式预填建议**（绝不自动落盘 `groups/*.txt`）。

- **Params**：`{"suggest_tier": "edge", "limit": 50}`（常规仅查看传 `"none"`）
- **Result**：
  ```json
  {
    "items": [
      {
        "root_domain": "semanticscholar.org",
        "sub_count": 2,
        "sample_subdomains": ["api.semanticscholar.org", "pdfs.semanticscholar.org"],
        "last_rtt_ms": 1420,
        "worst_rtt_ms": 1960,
        "worst_grade": "D",
        "hints": ["[candidate:intl-route]"],
        "suggested_groups": ["cat-research", "intl-route-needed"],
        "suggestion_reason": "Academic literature service with >1.4s DIRECT latency."
      }
    ]
  }
  ```

### `RPC-011` — `ledger/classify`（别名 `groups/apply-tags`）与 `groups/export-ruleset`

- **`ledger/classify` / `groups/apply-tags` Params**：
  支持批量 `assignments` 或单域名快速编辑参数 `{"domain": "dl.acm.org", "groups": ["intl-route-needed"], "replace": true}`。当 `replace: true` 时，对于未包含在 `groups` 中的分组，宿主会同时移除 `groups/*.txt` 中该精确域名及其匹配的父级后缀（如 `acm.org`），从而支持在左栏快速编辑面板中一键取消子域名继承的分组或将 `groups` 清空为 `[]`。
  ```json
  {
    "assignments": [
      { "domain": "semanticscholar.org", "groups": ["cat-research", "intl-route-needed"] },
      { "domain": "dl.acm.org", "groups": ["intl-route-needed"], "replace": true }
    ]
  }
  ```
  - **Result**：`{"updated_group_files": ["cat-research.txt", "intl-route-needed.txt", "risk-fraud-ads.txt"], "removed_from_inbox": 2}`
- **`groups/export-ruleset` Params**：`{"group": "intl-route-needed", "format": "mihomo-domain-yaml", "output_path": "exports/intl-route-needed.yaml"}`
  - **Result**：`{"exported_path": "exports/intl-route-needed.yaml", "rule_count": 183}`

### `RPC-012` — `skills/run-report` 与 `plot/render`

- **`skills/run-report`（`:backend/stream`）Params**：`{"skill_name": "tracker-and-risk-audit", "tier": "edge", "window_scope": "last_24h"}`
  - 通过 `$/stream` (`channel: "markdown"`) 流式返回简报正文，结束返回 `{"stream_id": "report-091", "saved_path": "reports/tracker-and-risk-audit-20261209.md"}`。
- **`plot/render`（完全兼容 `cloview.bridge.plot` 契约）Params**：
  ```json
  {
    "spec": { "kind": "grade-and-timeline", "grade_filter": null, "window_limit": 48 },
    "width": 720,
    "height": 260,
    "scale": 2,
    "design": "modern",
    "theme": "dark"
  }
  ```
  - **Result**：返回双倍像素 PNG 临时文件路径 `:path` 及含 `"discrete"`（左面板 `A..F` 柱状命中框）与 `"datetime"`（右面板 P50/P95 窗口时间轴）的双面板 `:coordmap`。

---

## 3. NDJSON 异步通知契约（`$/progress` 控制面 vs `$/stream` 数据面）

严格对齐 `cloview-bridge/1` 线协议包装格式：

### 3.1 `$/progress`（路由至 `cloview.core.store` 更新 `:cloview/task-steps` 与 `:cloview/approval-banner`）

```json
{
  "jsonrpc": "2.0",
  "method": "$/progress",
  "params": {
    "id": 17,
    "value": {
      "run_id": "run-20261209-210002",
      "step_index": 2,
      "step_id": "cloud-audit-and-hitl",
      "status": "awaiting-approval",
      "title": "Step 2: Cloud Audit & Script Patch Gate",
      "subtitle": "Patch staged in scripts/staging/patch-0042 (dry-run passed)",
      "elapsed_ms": 2410,
      "approval_gate": {
        "gate_id": "patch-0042",
        "kind": "tool-patch",
        "target_script": "scripts/merge_window.bb",
        "expected_base_sha256": "9f86d081...",
        "rationale": "Accept optional IPv6 zone-id suffix stripped in new Mihomo metadata column.",
        "dryrun_summary": "342/342 rows merged cleanly; 0 historical worst_rtt regressions.",
        "unified_diff": "--- a/scripts/merge_window.bb\n+++ b/scripts/merge_window.bb\n@@ -42,3 +42,4 @@\n..."
      }
    }
  }
}
```

### 3.2 `$/stream`（旁路 `app-db`，直通 `cloview.core.stream` 30-60 Hz 合并队列）

```json
{
  "jsonrpc": "2.0",
  "method": "$/stream",
  "params": {
    "id": 17,
    "item": {
      "stream_id": "digest-20261209-2100",
      "run_id": "run-20261209-210002",
      "seq": 14,
      "channel": "markdown",
      "delta": "- **dl.acm.org** (`DIRECT`, `1845 ms` `[D]`, 历史最慢 `2890 ms` `[F]`)：建议确认国际学术分流规则。\n",
      "done": false
    }
  }
}
```
*(当 `channel == "log"` 时，路由至底部抽屉 `:ui/stream-view {:format :log}`，原生追加单行日志。)*

---

## 4. 错误码规范（Standard + Bridge + NetLedger Domain Codes）

| 错误码 | 符号标识 | 触发条件与前端处理策略 |
|---|---|---|
| `-32700` .. `-32603` | 标准 JSON-RPC 错误 | 协议解析、方法不存在或参数 Schema 校验失败 |
| `-32001` .. `-32006` | `cloview.bridge` 标准码 | `:cancelled` (`-32001`), `:timeout` (`-32002`), `:not-running` (`-32003`), `:crashed` (`-32004`) |
| `-32101` | `ERR_BATCH_ALREADY_RUNNING` | 上一轮批处理仍在执行或处于待审批态，拒绝并发重入 |
| `-32102` | `ERR_CLOUD_AUDIT_REJECTED` | 云端前置合理性审查判定端模型请求属幻觉或注入（`terminate=true`），已自动熔断 |
| `-32103` | `ERR_PATCH_HASH_CONFLICT` | `patch/approve` 时生产脚本磁盘 SHA-256 已偏离 `expected_base_sha256`，拒绝盲目覆盖 |
| `-32104` | `ERR_PATCH_DRYRUN_FAILED` | 暂存脚本未通过无网络沙盒干跑或破坏了账本 `worst_rtt_ms` 单调性 |
| `-32105` | `ERR_FAKE_IP_UNRESOLVED` | 检测到 `198.18.0.0/15` TUN 环境但无法连接 External-Controller 还原真实域名 |
| `-32106` | `ERR_PATH_OUTSIDE_WORKSPACE` | 导入、导出或脚本路径试图逃逸 `workspace/` 沙盒根目录 |

---

## 5. `:ui/markdown-view` `window.cloview` 交互契约与 `skills/*.md` Schema

### 5.1 WebView `window.cloview` 双向消息契约

- **Clojure -> JS（`:bridge-data`）**：
  ```json
  {
    "type": "theme-and-stream",
    "design": "modern",
    "theme": "dark",
    "css_vars": {
      "--cv-bg-surface": "#0d1117",
      "--cv-text-primary": "#e6edf3",
      "--cv-accent": "#2f81f7",
      "--cv-warning": "#d29922",
      "--cv-danger": "#f85149"
    },
    "seq": 14,
    "chunks": ["..."]
  }
  ```
- **JS -> Clojure（`window.cloview.postMessage` -> `:on-message`）**：
  - 点击简报内嵌域名锚点（如 `[domain:dl.acm.org]`）：`{"type": "domain-click", "domain": "dl.acm.org"}` -> 自动切至 Tab 1 并定位高亮该域名卡片；
  - 点击一键归组建议锚点：`{"type": "triage-jump", "root_domain": "semanticscholar.org"}` -> 自动切至 Tab 2 待办项；
  - 智能滚底状态变更：`{"type": "follow-state", "following": false}`。

### 5.2 `workspace/skills/*.md` Frontmatter Schema

```yaml
---
name: window-health-digest          # 必填: 唯一 ASCII kebab-case 标识符
title: "30 分钟窗口链路健康与慢站快报" # 必填: UI 下拉选择器显示标题
schedule_default: true              # 选填: 是否作为每轮定时批处理 Step 4 默认执行模板
preferred_tier: edge                # 必填: edge | cloud
input_scope: current_window         # 必填: current_window | last_24h | full_ledger_summary
max_output_tokens: 512              # 必填: 128..2048，防止简报冗长失控
---
```
