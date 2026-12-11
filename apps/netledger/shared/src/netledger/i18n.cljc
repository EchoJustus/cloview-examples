;; SPDX-License-Identifier: MIT
(ns netledger.i18n
  "Trilingual (`English` / `繁體中文` / `简体中文`) localization catalog and translation
  helpers for NetLedger, powered by `cloview.core.i18n`."
  (:require [cloview.core.i18n :as i18n]))

(def catalog
  (i18n/make-catalog
   {;; Window titles
    :window/title
    {:en "NetLedger Edge-Cloud Domain Ledger Watchdog"
     :zh-Hant "NetLedger 端雲協同網絡流與域名台賬巡檢台"
     :zh-Hans "NetLedger 端云协同网络流与域名台账巡检台"}

    :window/title-host
    {:en "NetLedger Edge-Cloud Domain Ledger Watchdog - {host}"
     :zh-Hant "NetLedger 端雲協同網絡流與域名台賬巡檢台 - {host}"
     :zh-Hans "NetLedger 端云协同网络流与域名台账巡检台 - {host}"}

    ;; Top header bar
    :header/brand
    {:en "NetLedger"
     :zh-Hant "NetLedger"
     :zh-Hans "NetLedger"}

    :header/adapter-a
    {:en "Adapter A: Mihomo"
     :zh-Hant "適配器 A：Mihomo"
     :zh-Hans "适配器 A：Mihomo"}

    :header/adapter-b
    {:en "Adapter B: Socket"
     :zh-Hant "適配器 B：Socket"
     :zh-Hans "适配器 B：Socket"}

    :header/adapter-c
    {:en "Adapter C: Replay"
     :zh-Hant "適配器 C：回放"
     :zh-Hans "适配器 C：回放"}

    :header/fakeip-guard
    {:en "Fake-IP Guard"
     :zh-Hant "Fake-IP 防護"
     :zh-Hans "Fake-IP 防护"}

    :scenario/normal
    {:en "Normal Window"
     :zh-Hant "常規巡檢窗口"
     :zh-Hans "常规巡检窗口"}

    :scenario/edge-hallucination
    {:en "Edge Hallucination -> Reject"
     :zh-Hant "端側幻覺 -> 雲端熔斷"
     :zh-Hans "端侧幻觉 -> 云端熔断"}

    :scenario/format-drift-patch
    {:en "Format Drift -> Patch HITL"
     :zh-Hant "格式漂移 -> 補丁人工審批"
     :zh-Hans "格式漂移 -> 补丁人工审批"}

    :header/run-now
    {:en "Run Window Now"
     :zh-Hant "立即執行窗口"
     :zh-Hans "立即执行窗口"}

    :header/cancel-run
    {:en "Cancel Run"
     :zh-Hant "取消執行"
     :zh-Hans "取消执行"}

    :header/auto-30m
    {:en "30m Auto"
     :zh-Hant "30分自動"
     :zh-Hans "30分自动"}

    :model/builtin-sim
    {:en "builtin-sim"
     :zh-Hant "內置模擬"
     :zh-Hans "内置模拟"}

    :model/qwen
    {:en "Qwen2.5-3B"
     :zh-Hant "Qwen2.5-3B"
     :zh-Hans "Qwen2.5-3B"}

    :model/phi4
    {:en "Phi-4-mini"
     :zh-Hant "Phi-4-mini"
     :zh-Hans "Phi-4-mini"}

    :design/fluent
    {:en "Fluent"
     :zh-Hant "Fluent"
     :zh-Hans "Fluent"}

    :design/gnome
    {:en "GNOME"
     :zh-Hant "GNOME"
     :zh-Hans "GNOME"}

    :design/modern
    {:en "Modern"
     :zh-Hant "Modern"
     :zh-Hans "Modern"}

    :header/light-mode
    {:en "Light"
     :zh-Hant "淺色"
     :zh-Hans "浅色"}

    :header/dark-mode
    {:en "Dark"
     :zh-Hant "深色"
     :zh-Hans "深色"}

    ;; Left Rail — 4-step pipeline
    :pipeline/ready
    {:en "Ready · 30m Passive Watchdog"
     :zh-Hant "就緒 · 30 分鐘被動巡檢"
     :zh-Hans "就绪 · 30 分钟被动巡检"}

    :pipeline/running
    {:en "Running batch ({scenario})..."
     :zh-Hant "正在執行批處理（{scenario}）..."
     :zh-Hans "正在执行批处理（{scenario}）..."}

    :pipeline/running-progress
    {:en "Running {window} · {ms}ms"
     :zh-Hant "正在處理 {window} · {ms}ms"
     :zh-Hans "正在处理 {window} · {ms}ms"}

    :pipeline/paused-hitl
    {:en "Paused: Awaiting HITL Patch Sign-Off"
     :zh-Hant "已暫停：等待補丁人工審批"
     :zh-Hans "已暂停：等待补丁人工审批"}

    :pipeline/paused-step2
    {:en "Paused at Step 2 · Staged Patch Awaiting HITL"
     :zh-Hant "暫停於步驟 2 · 暫存補丁待人工審批"
     :zh-Hans "暂停于步骤 2 · 暂存补丁待人工审批"}

    :pipeline/completed-audit-reject
    {:en "Completed · Cloud Gate Terminated False Alarm"
     :zh-Hant "已完成 · 雲端門禁已熔斷誤報"
     :zh-Hans "已完成 · 云端门禁已熔断误报"}

    :pipeline/completed-normal
    {:en "Completed · +{merged} domains, +{roots} inbox roots"
     :zh-Hant "已完成 · 合入 +{merged} 個域名，+{roots} 個待歸類根域名"
     :zh-Hans "已完成 · 合入 +{merged} 个域名，+{roots} 个待归类根域名"}

    :pipeline/cancelled
    {:en "Batch cancelled by operator"
     :zh-Hant "已由操作員取消批處理"
     :zh-Hans "已由操作员取消批处理"}

    :pipeline/halted-error
    {:en "Batch halted on error"
     :zh-Hant "批處理因錯誤中止"
     :zh-Hans "批处理因错误中止"}

    :pipeline/patch-applied
    {:en "Patch Applied (.bak saved) · {count} domains merged"
     :zh-Hant "補丁已套用（已存 .bak）· 合入 {count} 個域名"
     :zh-Hans "补丁已应用（已存 .bak）· 合入 {count} 个域名"}

    :pipeline/patch-rejected
    {:en "Patch Rejected · Production Script Untouched"
     :zh-Hant "已拒絕補丁 · 生產腳本原封未動"
     :zh-Hans "已拒绝补丁 · 生产脚本原封未动"}

    :step-1/title
    {:en "1. Window Format Audit & Merge"
     :zh-Hant "1. 窗口格式核驗與增量合入"
     :zh-Hans "1. 窗口格式核验与增量合入"}

    :step-1/default-sub
    {:en "Ready (< 600 tok Edge micro-context)"
     :zh-Hant "就緒（< 600 tok 端側微上下文）"
     :zh-Hans "就绪（< 600 tok 端侧微上下文）"}

    :step-1/auditing-sub
    {:en "Auditing {scenario} window"
     :zh-Hant "正在核驗 {scenario} 窗口"
     :zh-Hans "正在核验 {scenario} 窗口"}

    :step-2/title
    {:en "2. Cloud Pre-Flight Gate & Patch"
     :zh-Hant "2. 雲端前置門禁與腳本補丁"
     :zh-Hans "2. 云端前置门禁与脚本补丁"}

    :step-2/default-sub
    {:en "Standby (untrusted tag fence + HITL lock)"
     :zh-Hant "待命（不可信圍欄 + 人工審批鎖）"
     :zh-Hans "待命（不可信围栏 + 人工审批锁）"}

    :step-2/approved-sub
    {:en "Approved & backed up ({gate})"
     :zh-Hant "已批准並建立備份（{gate}）"
     :zh-Hans "已批准并创建备份（{gate}）"}

    :step-2/rejected-sub
    {:en "Rejected by operator (production script intact)"
     :zh-Hant "操作員已拒絕（生產腳本完好無損）"
     :zh-Hans "操作员已拒绝（生产脚本完好无损）"}

    :step-3/title
    {:en "3. eTLD+1 Inbox Folding"
     :zh-Hant "3. eTLD+1 待歸類收件匣摺疊"
     :zh-Hans "3. eTLD+1 待归类收件箱折叠"}

    :step-3/default-sub
    {:en "Standby (PSL subdomain storm folding)"
     :zh-Hant "待命（PSL 子域名風暴摺疊）"
     :zh-Hans "待命（PSL 子域名风暴折叠）"}

    :step-3/replayed-sub
    {:en "Replayed v2 window merge"
     :zh-Hant "已重放 v2 窗口合入"
     :zh-Hans "已重放 v2 窗口合入"}

    :step-4/title
    {:en "4. Local Skill Health Digest"
     :zh-Hant "4. 本地 Skill 網絡健康簡報"
     :zh-Hans "4. 本地 Skill 网络健康简报"}

    :step-4/default-sub
    {:en "Standby (Data-Plane stream)"
     :zh-Hant "待命（資料平面即時串流）"
     :zh-Hans "待命（数据平面实时流）"}

    ;; Inline HITL Approval Banner
    :hitl/title
    {:en "Script Patch Awaiting HITL Sign-Off"
     :zh-Hant "腳本補丁待人工審批"
     :zh-Hans "脚本补丁待人工审批"}

    :hitl/default-desc
    {:en "Cloud proposed a parser update staged in scripts/staging/."
     :zh-Hant "雲端建議的解析器更新已暫存於 scripts/staging/。"
     :zh-Hans "云端建议的解析器更新已暂存于 scripts/staging/。"}

    :hitl/target
    {:en "Target"
     :zh-Hant "目標腳本"
     :zh-Hans "目标脚本"}

    :hitl/base-sha
    {:en "Base SHA"
     :zh-Hant "基線 SHA"
     :zh-Hans "基线 SHA"}

    :hitl/dry-run
    {:en "Dry-Run"
     :zh-Hant "沙盒預檢"
     :zh-Hans "沙盒预检"}

    :hitl/verified
    {:en "Verified"
     :zh-Hant "已通過"
     :zh-Hans "已通过"}

    :hitl/approve
    {:en "Approve & Backup .bak"
     :zh-Hant "批准並備份 .bak"
     :zh-Hans "批准并备份 .bak"}

    :hitl/reject
    {:en "Reject Patch"
     :zh-Hant "拒絕補丁"
     :zh-Hans "拒绝补丁"}

    :hitl/view-diff
    {:en "View Diff"
     :zh-Hant "查看差異"
     :zh-Hans "查看差异"}

    ;; Left Rail Card A — Selected Domain Quick-Edit
    :quick-edit/title
    {:en "Selected Domain Quick-Edit"
     :zh-Hant "選定域名快速編輯"
     :zh-Hans "选定域名快速编辑"}

    :quick-edit/subtitle
    {:en "Click Edit on any right-hand domain row (or type below) to update groups/*.txt"
     :zh-Hant "點擊右側任意域名的「選入編輯」（或直接輸入）以更新分流規則分組"
     :zh-Hans "点击右侧任意域名的“选入编辑”（或直接输入）以更新分流规则分组"}

    :quick-edit/placeholder
    {:en "Pick a domain on the right or enter domain..."
     :zh-Hant "從右側選入域名或手動輸入..."
     :zh-Hans "从右侧选入域名或手动输入..."}

    :quick-edit/copy
    {:en "Copy"
     :zh-Hant "複製"
     :zh-Hans "复制"}

    :quick-edit/filter
    {:en "Filter"
     :zh-Hant "篩選"
     :zh-Hans "筛选"}

    :quick-edit/use-root
    {:en "Use Root: {root}"
     :zh-Hant "改用根域名：{root}"
     :zh-Hans "改用根域名：{root}"}

    :quick-edit/groups-label
    {:en "Assigned Groups (workspace/groups/*.txt):"
     :zh-Hant "所屬分組（workspace/groups/*.txt）："
     :zh-Hans "所属分组（workspace/groups/*.txt）："}

    :quick-edit/save
    {:en "Save Groups"
     :zh-Hant "儲存分組"
     :zh-Hans "保存分组"}

    :quick-edit/clear
    {:en "Clear"
     :zh-Hant "清空"
     :zh-Hans "清空"}

    ;; Left Rail Card B — Ledger Filters & Ruleset Export
    :filters/title
    {:en "Ledger Filters & Ruleset Export"
     :zh-Hant "域名台賬篩選與分流規則匯出"
     :zh-Hans "域名台账筛选与分流规则导出"}

    :filters/subtitle
    {:en "Filter by latency grade, plain-text group, or domain substring"
     :zh-Hant "按延遲等級、純文字分組或域名關鍵字篩選軟件網絡流"
     :zh-Hans "按延迟等级、纯文本分组或域名关键字筛选软件网络流"}

    :filters/search-placeholder
    {:en "Search domain (e.g. acm.org, github)"
     :zh-Hant "搜尋域名（如 acm.org、github）"
     :zh-Hans "搜索域名（如 acm.org、github）"}

    :filters/clear-search
    {:en "Clear"
     :zh-Hant "清除"
     :zh-Hans "清除"}

    :filters/grade-label
    {:en "Latency Grade (A-F):"
     :zh-Hant "延遲等級（A-F）："
     :zh-Hans "延迟等级（A-F）："}

    :filters/all
    {:en "All"
     :zh-Hant "全部"
     :zh-Hans "全部"}

    :filters/group-label
    {:en "Domain Governance Group (groups/*.txt):"
     :zh-Hant "域名治理分組（groups/*.txt）："
     :zh-Hans "域名治理分组（groups/*.txt）："}

    :filters/export-label
    {:en "Export Target Group:"
     :zh-Hant "匯出目標分組："
     :zh-Hans "导出目标分组："}

    :filters/export-btn
    {:en "Export Clash / AdGuard"
     :zh-Hant "匯出 Clash / AdGuard"
     :zh-Hans "导出 Clash / AdGuard"}

    ;; Tabs
    :tab/ledger
    {:en "Domain Ledger & A-F Plots"
     :zh-Hant "域名台賬與 A-F 圖表"
     :zh-Hans "域名台账与 A-F 图表"}

    :tab/inbox
    {:en "Folded eTLD+1 Inbox ({count})"
     :zh-Hant "待歸類收件匣 ({count})"
     :zh-Hans "待归类收件箱 ({count})"}

    :tab/digest
    {:en "Skill Digest & Script Diff"
     :zh-Hant "Skill 簡報與腳本差異"
     :zh-Hans "Skill 简报与脚本差异"}

    ;; Tab 1 — KPI Stat Cards & Plots
    :kpi/total-label
    {:en "Tracked Domains"
     :zh-Hant "已追蹤域名"
     :zh-Hans "已追踪域名"}

    :kpi/total-hint
    {:en "{count} matching view"
     :zh-Hant "{count} 項符合篩選"
     :zh-Hans "{count} 项符合筛选"}

    :kpi/slow-label
    {:en "D/F Slow or Blocked"
     :zh-Hant "D/F 慢速或受阻"
     :zh-Hans "D/F 慢速或受阻"}

    :kpi/slow-hint
    {:en ">= 800ms or timeout"
     :zh-Hant ">= 800ms 或逾時"
     :zh-Hans ">= 800ms 或超时"}

    :kpi/inbox-label
    {:en "Unclassified Roots"
     :zh-Hant "待歸類根域名"
     :zh-Hans "待归类根域名"}

    :kpi/inbox-hint
    {:en "Folded by PSL eTLD+1"
     :zh-Hant "按 PSL eTLD+1 摺疊"
     :zh-Hans "按 PSL eTLD+1 折叠"}

    :kpi/audit-label
    {:en "Cloud Audit Rejects"
     :zh-Hant "雲端審計攔截"
     :zh-Hans "云端审计拦截"}

    :kpi/audit-hint
    {:en "Edge hallucinations halted"
     :zh-Hant "已熔斷端側幻覺誤報"
     :zh-Hans "已熔断端侧幻觉误报"}

    :kpi/adapter-label
    {:en "Active Collector"
     :zh-Hant "當前採集器"
     :zh-Hans "当前采集器"}

    :kpi/adapter-a
    {:en "Adapter A"
     :zh-Hant "適配器 A"
     :zh-Hans "适配器 A"}

    :kpi/adapter-b
    {:en "Adapter B"
     :zh-Hant "適配器 B"
     :zh-Hans "适配器 B"}

    :kpi/adapter-c
    {:en "Adapter C"
     :zh-Hant "適配器 C"
     :zh-Hans "适配器 C"}

    :kpi/adapter-hint
    {:en "OS proxy untouched · low RAM"
     :zh-Hant "預設零改代理 · 低記憶體"
     :zh-Hans "默认零改代理 · 低内存"}

    :plot/grade-empty
    {:en "Rendering A-F grade bar chart..."
     :zh-Hant "正在繪製 A-F 延遲等級圖表..."
     :zh-Hans "正在绘制 A-F 延迟等级图表..."}

    :plot/top-empty
    {:en "Rendering slowest domains RTT chart..."
     :zh-Hant "正在繪製最慢域名 RTT 圖表..."
     :zh-Hans "正在绘制最慢域名 RTT 图表..."}

    ;; Tab 1 — Domain rows, buttons & context menu
    :ledger/empty
    {:en "No domains match the active grade / group / search filters."
     :zh-Hant "沒有符合當前延遲等級、分組或搜尋條件的域名。"
     :zh-Hans "没有符合当前延迟等级、分组或搜索条件的域名。"}

    :ledger/last-badge
    {:en "Last: {val}"
     :zh-Hant "最近：{val}"
     :zh-Hans "最近：{val}"}

    :ledger/worst-badge
    {:en "Worst: {val}"
     :zh-Hant "最慢：{val}"
     :zh-Hans "最慢：{val}"}

    :ledger/samples
    {:en "{count} samples"
     :zh-Hant "{count} 次採樣"
     :zh-Hans "{count} 次采样"}

    :ledger/samples-fail
    {:en "{count} samples ({fails} fail)"
     :zh-Hant "{count} 次採樣（{fails} 失敗）"
     :zh-Hans "{count} 次采样（{fails} 失败）"}

    :ledger/groups
    {:en "Groups:"
     :zh-Hant "分組："
     :zh-Hans "分组："}

    :ledger/unclassified
    {:en "unclassified (-)"
     :zh-Hant "未歸類 (-)"
     :zh-Hans "未归类 (-)"}

    :ledger/root-pill
    {:en "root: {root}"
     :zh-Hant "根域名：{root}"
     :zh-Hans "根域名：{root}"}

    :row/copy
    {:en "Copy"
     :zh-Hant "複製"
     :zh-Hans "复制"}

    :row/pick-edit
    {:en "Edit"
     :zh-Hant "選入編輯"
     :zh-Hans "选入编辑"}

    :row/reset-baseline
    {:en "Reset Baseline"
     :zh-Hant "重置最慢基線"
     :zh-Hans "重置最慢基线"}

    :ctx/copy-domain
    {:en "Copy Domain ({domain})"
     :zh-Hant "複製域名至剪貼簿 ({domain})"
     :zh-Hans "复制域名至剪贴板 ({domain})"}

    :ctx/copy-root
    {:en "Copy Root Domain ({domain})"
     :zh-Hant "複製根域名至剪貼簿 ({domain})"
     :zh-Hans "复制根域名至剪贴板 ({domain})"}

    :ctx/pick-edit
    {:en "Pick & Edit Groups in Left Panel"
     :zh-Hant "選入左側面板編輯分組"
     :zh-Hans "选入左侧面板编辑分组"}

    :ctx/filter-domain
    {:en "Filter Ledger by This Domain"
     :zh-Hant "以此域名篩選台賬"
     :zh-Hans "以此域名筛选台账"}

    :ctx/filter-root
    {:en "Filter Ledger by This Root"
     :zh-Hant "以此根域名篩選台賬"
     :zh-Hans "以此根域名筛选台账"}

    :ctx/reset-baseline
    {:en "Reset Worst Baseline"
     :zh-Hant "重置最慢基線"
     :zh-Hans "重置最慢基线"}

    ;; Tab 2 — Folded eTLD+1 Inbox
    :inbox/title
    {:en "Folded eTLD+1 New-Domain Triage Inbox ({count} roots)"
     :zh-Hant "摺疊 eTLD+1 待歸類收件匣（{count} 個根域名）"
     :zh-Hans "折叠 eTLD+1 待归类收件箱（{count} 个根域名）"}

    :inbox/subtitle
    {:en "CDN subdomain storms are collapsed to registrable PSL roots; model suggestions never auto-write disk without human Commit"
     :zh-Hant "支援將 CDN 子域名風暴摺疊為 PSL 根域名；模型建議絕不自動寫盤，須經人工確認提交"
     :zh-Hans "支持将 CDN 子域名风暴折叠为 PSL 根域名；模型建议绝不自动写盘，须经人工确认提交"}

    :inbox/suggest-btn
    {:en "Suggest Categories"
     :zh-Hant "模型分類建議"
     :zh-Hans "模型分类建议"}

    :inbox/commit-btn
    {:en "Commit Selected Groups"
     :zh-Hant "提交所選分組"
     :zh-Hans "提交所选分组"}

    :inbox/empty
    {:en "Inbox clean: all observed root domains are classified in workspace/groups/*.txt."
     :zh-Hant "待歸類收件匣已清空：所有觀測根域名均已歸入 workspace/groups/*.txt。"
     :zh-Hans "待归类收件箱已清空：所有观测根域名均已归入 workspace/groups/*.txt。"}

    :inbox/subdomains-folded
    {:en "{count} subdomain(s) folded"
     :zh-Hant "已摺疊 {count} 個子域名"
     :zh-Hans "已折叠 {count} 个子域名"}

    :inbox/sample-hosts
    {:en "Sample hosts: {hosts}"
     :zh-Hant "子域名樣本：{hosts}"
     :zh-Hans "子域名样本：{hosts}"}

    :inbox/suggested-prefix
    {:en "[Suggested] {reason}"
     :zh-Hant "[建議] {reason}"
     :zh-Hans "[建议] {reason}"}

    ;; Tab 3 — Skill Digest & Script Diff
    :digest/live-title
    {:en "Local Skill Health Digest (Live Data-Plane Stream)"
     :zh-Hant "本地 Skill 健康簡報（即時資料平面串流）"
     :zh-Hans "本地 Skill 健康简报（实时数据平面流）"}

    :digest/live-subtitle
    {:en "Click any [domain:...] chip in the report to jump directly to that domain in Tab 1"
     :zh-Hant "點擊報告中任意 [domain:...] 標籤即可跳轉至域名台賬並選入編輯"
     :zh-Hans "点击报告中任意 [domain:...] 标签即可跳转至域名台账并选入编辑"}

    :digest/generate-btn
    {:en "Generate Skill Digest"
     :zh-Hant "生成 Skill 簡報"
     :zh-Hans "生成 Skill 简报"}

    :skill/latency-health-diagnosis
    {:en "30-Min Latency Health & International Route Diagnosis"
     :zh-Hant "30 分鐘延遲健康度與國際分流診斷"
     :zh-Hans "30 分钟延迟健康度与国际分流诊断"}

    :skill/browsing-focus-digest
    {:en "Work / Research / Entertainment Focus & Drift Digest"
     :zh-Hant "辦公 / 科研 / 娛樂流量結構與劣化簡報"
     :zh-Hans "办公 / 科研 / 娱乐流量结构与劣化简报"}

    :skill/unknown-domain-triage
    {:en "Folded eTLD+1 Inbox & Tracker Risk Triage"
     :zh-Hant "摺疊 eTLD+1 待歸類收件匣與追蹤風險初篩"
     :zh-Hans "折叠 eTLD+1 待归类收件箱与追踪风险初筛"}

    :digest/archived-title
    {:en "Archived Report Snapshot"
     :zh-Hant "已歸檔簡報快照"
     :zh-Hans "已归档简报快照"}

    :digest/archived-subtitle
    {:en "Latest completed workspace/reports/*.md snapshot"
     :zh-Hant "最近完成的 workspace/reports/*.md 報告快照"
     :zh-Hans "最近完成的 workspace/reports/*.md 报告快照"}

    :digest/welcome-md
    {:en (str "## NetLedger Edge-Cloud Governance Ready\n\n"
              "Click **Run Window Now** in the top header (or **Generate Skill Digest** above) "
              "to stream a grounded latency health report with interactive `[domain:...]` chips.")
     :zh-Hant (str "## NetLedger 端雲協同治理就緒\n\n"
                   "點擊頂部工具列的 **立即執行窗口**（或上方的 **生成 Skill 簡報**），"
                   "即可串流輸出附帶可點擊 `[domain:...]` 標籤的網絡延遲健康度報告。")
     :zh-Hans (str "## NetLedger 端云协同治理就绪\n\n"
                   "点击顶部工具栏的 **立即执行窗口**（或上方的 **生成 Skill 简报**），"
                   "即可流式输出附带可点击 `[domain:...]` 标签的网络延迟健康度报告。")}

    :diff/title
    {:en "Staged / Applied Script Unified Diff"
     :zh-Hant "暫存 / 已套用腳本 Unified Diff"
     :zh-Hans "暂存 / 已应用脚本 Unified Diff"}

    :diff/subtitle
    {:en "Scrubbed-env dry-run sandbox & atomic .bak backup protection"
     :zh-Hant "淨化環境沙盒預檢與原子 .bak 回滾備份保護"
     :zh-Hans "净化环境沙盒预检与原子 .bak 回滚备份保护"}

    :diff/rollback-btn
    {:en "Rollback .bak"
     :zh-Hant "回滾備份 .bak"
     :zh-Hans "回滚备份 .bak"}

    :diff/empty-placeholder
    {:en "--- a/scripts/merge_window.go\n+++ b/scripts/merge_window.go\n@@ -1,1 +1,1 @@\n // No staged or modified script diff yet (run Format Drift scenario to preview HITL lock)"
     :zh-Hant "--- a/scripts/merge_window.go\n+++ b/scripts/merge_window.go\n@@ -1,1 +1,1 @@\n // 尚無暫存或已修改的腳本差異（可執行「格式漂移 -> 補丁人工審批」場景預覽）"
     :zh-Hans "--- a/scripts/merge_window.go\n+++ b/scripts/merge_window.go\n@@ -1,1 +1,1 @@\n // 尚无暂存或已修改的脚本差异（可执行“格式漂移 -> 补丁人工审批”场景预览）"}

    ;; Bottom Console Drawer
    :console/title
    {:en "Live Daemon & Batch Pipeline Console"
     :zh-Hant "守護進程與批處理流水線即時主控台"
     :zh-Hans "守护进程与批处理流水线实时控制台"}

    :console/subtitle
    {:en "Zero-WebView native :ui/stream-view {:format :log :max-lines 2000}"
     :zh-Hant "零 WebView 原生低記憶體日誌串流 (:ui/stream-view {:format :log :max-lines 2000})"
     :zh-Hans "零 WebView 原生低内存日志流 (:ui/stream-view {:format :log :max-lines 2000})"}

    ;; Governance Notices
    :notice/ready
    {:en "Zero-interference mode active: OS system proxy untouched; 198.18.0.0/15 fake-ip guard enabled."
     :zh-Hant "預設零干擾模式已啟用：絕不修改系統代理軟件設定，198.18.0.0/15 Fake-IP 防護生效中。"
     :zh-Hans "默认零干扰模式已启用：绝不修改系统代理软件设置，198.18.0.0/15 Fake-IP 防护生效中。"}

    :notice/copied-domain
    {:en "Copied domain [{domain}] to clipboard."
     :zh-Hant "已將域名 [{domain}] 複製至剪貼簿。"
     :zh-Hans "已将域名 [{domain}] 复制至剪贴板。"}

    :notice/picked-domain
    {:en "Loaded [{domain}] into Quick-Edit panel ({count} group(s) selected)."
     :zh-Hant "已將 [{domain}] 選入左側快速編輯面板（當前 {count} 個分組）。"
     :zh-Hans "已将 [{domain}] 选入左侧快速编辑面板（当前 {count} 个分组）。"}

    :notice/filtered-domain
    {:en "Filtered Domain Ledger by [{domain}]."
     :zh-Hant "已按 [{domain}] 篩選域名台賬。"
     :zh-Hans "已按 [{domain}] 筛选域名台账。"}

    :notice/saved-domain-groups
    {:en "Saved groups for [{domain}] -> {groups} ({files})."
     :zh-Hant "已儲存 [{domain}] 的分組 -> {groups}（{files}）。"
     :zh-Hans "已保存 [{domain}] 的分组 -> {groups}（{files}）。"}

    :notice/cleared-domain-groups
    {:en "Cleared all groups for [{domain}] ({files})."
     :zh-Hant "已清空 [{domain}] 的所有分組（{files}）。"
     :zh-Hans "已清空 [{domain}] 的所有分组（{files}）。"}

    :notice/suggestions-loaded
    {:en "Model category suggestions pre-checked in Inbox (not written to groups/*.txt until Commit)."
     :zh-Hant "模型分類建議已於待歸類收件匣預勾選（人工點擊提交前不會寫入 groups/*.txt）。"
     :zh-Hans "模型分类建议已于待归类收件箱预勾选（人工点击提交前不会写入 groups/*.txt）。"}

    :notice/exported-ruleset
    {:en "Exported {count} rules -> {paths}"
     :zh-Hant "已匯出 {count} 條分流規則 -> {paths}"
     :zh-Hans "已导出 {count} 条分流规则 -> {paths}"}

    :notice/rpc-error
    {:en "{label} error: {detail}"
     :zh-Hant "{label} 錯誤：{detail}"
     :zh-Hans "{label} 错误：{detail}"}

    :notice/hitl-awaiting
    {:en "Cloud tool_patch staged in scripts/staging/ (production script 0 bytes changed). Review diff & approve or reject."
     :zh-Hant "雲端 tool_patch 已暫存於 scripts/staging/（生產腳本 0 位元組變更），請審閱差異並進行人工審批。"
     :zh-Hans "云端 tool_patch 已暂存于 scripts/staging/（生产脚本 0 字节变更），请审阅差异并进行人工审批。"}

    :notice/audit-rejected
    {:en "REJECT_INVALID_REQUEST: Cloud pre-flight audit circuit-broke Edge Punycode hallucination & logged to audit-rejections.jsonl."
     :zh-Hant "REJECT_INVALID_REQUEST：雲端前置審計已熔斷端側 Punycode 幻覺誤報，並記錄至 audit-rejections.jsonl。"
     :zh-Hans "REJECT_INVALID_REQUEST：云端前置审计已熔断端侧 Punycode 幻觉误报，并记录至 audit-rejections.jsonl。"}

    :notice/window-merged
    {:en "Window merged atomically (0 Cloud calls, +{roots} folded eTLD+1 roots)."
     :zh-Hant "窗口已原子合入（0 次雲端呼叫，新增 +{roots} 個摺疊 eTLD+1 根域名）。"
     :zh-Hans "窗口已原子合入（0 次云端调用，新增 +{roots} 个折叠 eTLD+1 根域名）。"}

    :notice/stream-cancelled
    {:en "Active stream cancelled cleanly (< 50ms)."
     :zh-Hant "活動串流已安全取消（< 50ms）。"
     :zh-Hans "活动流已安全取消（< 50ms）。"}

    :notice/batch-error
    {:en "Batch error: {detail}"
     :zh-Hant "批處理錯誤：{detail}"
     :zh-Hans "批处理错误：{detail}"}

    :notice/approving-patch
    {:en "Approving {gate} & creating .bak backup..."
     :zh-Hant "正在批准 {gate} 並建立 .bak 回滾備份..."
     :zh-Hans "正在批准 {gate} 并创建 .bak 回滚备份..."}

    :notice/patch-approved
    {:en "Approved {gate} -> saved {backup} and replayed {count} domains."
     :zh-Hant "已批准 {gate} -> 備份至 {backup} 並重放合入 {count} 個域名。"
     :zh-Hans "已批准 {gate} -> 备份至 {backup} 并重放合入 {count} 个域名。"}

    :notice/patch-rejected
    {:en "Staging purged; production script 100% intact ({count} rows quarantined)."
     :zh-Hant "暫存區已清理，生產腳本 100% 完好（已隔離 {count} 行異常記錄）。"
     :zh-Hans "暂存区已清理，生产脚本 100% 完好（已隔离 {count} 行异常记录）。"}

    :notice/patch-rolled-back
    {:en "Rolled back production script from {from} (SHA {sha})."
     :zh-Hant "已從 {from} 回滾備份生產腳本（SHA {sha}）。"
     :zh-Hans "已从 {from} 回滚备份生产脚本（SHA {sha}）。"}

    :notice/citation-jump
    {:en "Jumped from Skill Digest citation to domain [{domain}]."
     :zh-Hant "已從 Skill 簡報引用跳轉至域名 [{domain}] 並選入編輯。"
     :zh-Hans "已从 Skill 简报引用跳转至域名 [{domain}] 并选入编辑。"}

    :notice/baseline-reset
    {:en "Reset historical worst RTT baseline for {domain} to current RTT."
     :zh-Hant "已將 {domain} 的歷史最慢基線重置為當前 RTT。"
     :zh-Hans "已将 {domain} 的历史最慢基线重置为当前 RTT。"}

    :notice/select-group-first
    {:en "Select at least one group chip (or click Suggest Categories) before committing."
     :zh-Hant "提交前請先勾選至少一個分組標籤（或點擊「模型分類建議」）。"
     :zh-Hans "提交前请先勾选至少一个分组标签（或点击“模型分类建议”）。"}

    :notice/committed-inbox
    {:en "Committed {count} root domain(s) into {files}"
     :zh-Hant "已將 {count} 個根域名提交寫入 {files}"
     :zh-Hans "已将 {count} 个根域名提交写入 {files}"}

    :notice/streaming-skill
    {:en "Streaming skill digest: {skill}..."
     :zh-Hant "正在串流生成 Skill 簡報：{skill}..."
     :zh-Hans "正在流式生成 Skill 简报：{skill}..."}

    :notice/skill-archived
    {:en "Skill digest archived to {path}"
     :zh-Hant "Skill 簡報已歸檔至 {path}"
     :zh-Hans "Skill 简报已归档至 {path}"}}))

(defn t
  "Translate NetLedger key `k` under `loc` (or dynamic `i18n/*locale*`)."
  ([k] (i18n/t catalog i18n/*locale* k nil))
  ([loc k] (i18n/t catalog loc k nil))
  ([loc k params] (i18n/t catalog loc k params)))

(defn tr
  "Return a translator `(fn ([k]) ([k params]))` bound to `loc`."
  ([] (i18n/tr catalog))
  ([loc] (i18n/tr catalog loc)))

(defn window-title
  "Localized NetLedger window title (optionally suffixed with `host`, e.g. `\"JavaFX\"` or `\"WPF\"`)."
  ([loc]
   (t loc :window/title))
  ([loc host]
   (if (seq (str (or host "")))
     (t loc :window/title-host {:host (str host)})
     (t loc :window/title))))
