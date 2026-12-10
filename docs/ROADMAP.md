# Stage 4 Agentic Workbench Roadmap (Stage 4A -> Stage 4B) & AI-Native Engineering Standard

Roadmap and engineering specification for Stage 4 of **`cloview-examples`** (MIT-licensed),
structured as a **two-phase stepping-stone progression (`Stage 4A -> Stage 4B`)** across
native **JavaFX (`Clojure/JVM`)** and **WPF (`ClojureCLR`)** desktop hosts:

- **`Stage 4A` — Precursor Edge-Cloud Desktop Utility (`M0` Specification Landed in [`apps/netledger/`](../apps/netledger))**:
  **`apps/netledger` — Local Network Flow & Plain-Text Domain Ledger Edge-Cloud Watchdog**,
  pairing a shared `.cljc` workbench with a lightweight, zero-CGO **Go (`1.22+`) Mode B
  backend**.
- **`Stage 4B` — Full Knowledge-Base Flagship (Scheduled After Stage 4A)**:
  **`apps/nexus` — Local Research & Workspace Knowledge Agent**, pairing a shared `.cljc`
  workbench with a decoupled **ClojureCLR (`.NET 10`) Mode B engine** over SQLite FTS5 +
  vector RRF hybrid retrieval and a 5-layer `.NET` / `bb` script sandbox.

---

## 1. Gallery Baseline & Stage 4 Vision

### 1.1 Shipped Stage 1-3 Reference Applications

`cloview-examples` today proves Cloview's declarative `.cljc` core, Mode B polyglot stdio
bridge, interactive visualization tiers, and offline licensing across four runnable apps:

| App | Architectural Focus | Desktop Hosts |
|---|---|---|
| **[`apps/fitness`](../apps/fitness)** | Mode A single-process `.cljc` flagship (~90% shared code), 5 warm tabs, `:ui/native` heatmaps/charts, verified against 37 frozen business oracles | JavaFX, WPF (+ frozen Flutter) |
| **[`apps/quant`](../apps/quant)** | Mode B Java JSON-RPC 2.0 backend (`$/progress`, `$/stream`, `:backend/cancel`) + metered 3-use trials and offline ES256 feature unlock (`cloview.licensing`) | JavaFX, WPF (+ frozen Flutter) |
| **[`apps/analytics`](../apps/analytics)** | Live-switchable **R**, **Scicloj**, and **Python 3** Mode B workers (`:backend/stop` single-process discipline), Tier 1 60-120 fps `:ui/interactive-plot` brushing + Tier 2 `:ui/webview` islands | JavaFX, WPF |
| **[`apps/fund`](../apps/fund)** | Zero-lookahead 8-step quant signal desk across **Scicloj**, **R**, and **Python 3**, **3-chart synchronized X-axis date-range zooming**, CN/Global crawlers, and CSV import/export | JavaFX, WPF |

### 1.2 Two-Phase Stepping-Stone Strategy (`Stage 4A -> Stage 4B`)

Rather than coupling brand-new Stage 4 UI primitives (`cloview-core/docs/COMPONENTS.md` §6),
multi-tier Edge-Cloud agent orchestration, and heavy multi-modal knowledge indexing into a
single monolithic leap, Stage 4 advances in two deliberate phases:

| Phase | Application | Mode B Backend | Storage & Domain | Current Status |
|---|---|---|---|---|
| **`Stage 4A` (Stepping-Stone Precursor)** | **[`apps/netledger`](../apps/netledger)** — Local Network Flow & Plain-Text Domain Ledger Edge-Cloud Watchdog | **Go (`1.22+`, zero-CGO)** single-binary daemon (`cloview-bridge/1` stdio) | Git-friendly plain-text TSV (`domain-ledger.tsv`, `inbox-unclassified.tsv`) + Clash/AdGuard-ready `groups/*.txt` + `skills/*.md` | **`M0` 4-layer spec landed** in [`apps/netledger/docs/`](../apps/netledger/docs); ready for `M1 -> M4` build |
| **`Stage 4B` (Full Knowledge-Base Flagship)** | **`apps/nexus`** — Local Research & Workspace Knowledge Agent | **ClojureCLR (`.NET 10`)** worker (`cloview-bridge/1` stdio) | Single-file SQLite (`WAL` + FTS5 BM25 + `bge-m3` float32 RRF), PDF citation graph, `inbox/` watcher, 5-layer `.NET`/`bb` sandbox | Roadmap & 4-layer architecture baseline defined in §3-§6 below (scheduled after Stage 4A) |

**Why `Stage 4A` (`apps/netledger`) comes before `Stage 4B` (`apps/nexus`)**:

1. **Isolates Stage 4 UI & streaming validation from retrieval-engine complexity**:
   `apps/netledger` exercises every core Stage 4 Cloview component — `:ui/markdown-view`,
   `:ui/stream-view` + `cloview.core.stream` (Control-Plane `store` vs Data-Plane `:seq`
   streaming across `:markdown` and native `:log` modes), `:cloview/task-steps`,
   airspace-safe inline `:cloview/approval-banner`, and `:cloview/diff-preview` — over
   transparent, diffable plain-text files before introducing PDF extraction, OpenAlex/arXiv
   citation graphs, SQLite FTS5, and embedding RRF.
2. **Proves disciplined application-side Edge-Cloud LLM governance in miniature**:
   establishes the **"Sandwich Architecture"** (deterministic Go capture & atomic `O(N)` TSV
   merging around a `< 600`-token 30-minute scheduled **3B-4B Edge dispatcher**), a
   **Host-Enforced Cloud Pre-Flight Sanity Gate** (`request_audit` circuit-breaking Edge
   hallucinations or prompt injections with `REJECT_INVALID_REQUEST`), and **mandatory HITL
   diff approval** before any existing parser/merge script can be modified.
3. **Delivers an immediately useful `< 25 MB` everyday desktop utility**:
   coexists at 100% zero interference with TUN-mode Clash / Mihomo / Sing-box (never touching
   OS proxy settings or kernel drivers, and defeating the `198.18.0.0/15` `fake-ip` `< 1 ms`
   loopback RTT trap) and remains 100% functional as a domain RTT monitor even at `M1` with
   zero LLM running.

---

## 2. Stage 4A Specification Summary: `apps/netledger` (`M0` Landed)

The complete 4-layer `M0` engineering suite for **`apps/netledger`** is available under
[`apps/netledger/`](../apps/netledger):

- **Overview & Milestone Index**: [`apps/netledger/README.md`](../apps/netledger/README.md)
- **Layer 1 — Product & App-Side LLM Principles**: [`apps/netledger/docs/PRD.md`](../apps/netledger/docs/PRD.md)
  (`PRD-001` .. `PRD-016`: 5-dimension comparison of embedded application agents vs general
  interactive coding/desktop agents, 30-minute 4-task batch loop, handshake/first-byte
  `rtt_ms` vs session duration, `A-F` latency rubric, and 4-zone JavaFX/WPF UI state matrix)
- **Layer 2a — Architecture & TUN-Safe Capture**: [`apps/netledger/docs/ARCHITECTURE.md`](../apps/netledger/docs/ARCHITECTURE.md)
  (`ARCH-001` .. `ARCH-008`: Sandwich Architecture responsibility boundaries, Control/Data
  plane split, TUN `fake-ip` trap analysis, 3-adapter Go passive collector, and 4-step batch
  state-machine sequence diagrams)
- **Layer 2b — Technical Design, Prompts & ADRs**: [`apps/netledger/docs/TECH_DESIGN.md`](../apps/netledger/docs/TECH_DESIGN.md)
  (`ADR-001` .. `ADR-006`, `PROMPT-EDGE-01`, `PROMPT-CLOUD-01`: TSV/`groups/*.txt` schemas,
  `tmp -> fsync -> rename` atomic merge, PSL `eTLD+1` folding, 3B-4B Edge model guide,
  Host-Enforced Pre-Flight Sanity Envelope, and staged tool-patch dry-run sandbox)
- **Layer 3a — JSON-RPC & Bridge Contracts**: [`apps/netledger/docs/API_SPEC.md`](../apps/netledger/docs/API_SPEC.md)
  (`RPC-001` .. `RPC-012`, `backend-manifest.json`, `$/progress` & `$/stream`, `window.cloview`,
  and `skills/*.md` frontmatter)
- **Layer 3b — `<= 15 KB` AI Context Map**: [`apps/netledger/docs/CONTEXT_MAP.md`](../apps/netledger/docs/CONTEXT_MAP.md)
  (schedule-free `M0 -> M4` slices, 8 immutable invariants, and 30-second session handoff)
- **Layer 4 — Offline Deterministic Test Plan**: [`apps/netledger/docs/TEST_PLAN.md`](../apps/netledger/docs/TEST_PLAN.md)
  (`TST-001` .. `TST-018`: `MockOpenAIServer` recorded replay, TUN `fake-ip` guards, Cloud
  `REJECT_INVALID_REQUEST` circuit-breaker tests, HITL script-lock tests, and full traceability)

---

## 3. Stage 4B Flagship Vision: `apps/nexus` (Scheduled After Stage 4A, MIT-Licensed)

Modern technical knowledge workers — researchers synthesizing dozens of local PDFs and
engineers auditing unfamiliar repositories — face a gap between heavyweight Electron chat
wrappers and cloud-only SaaS notebooks. Building directly on the Stage 4 UI components and
Edge-Cloud HITL patterns proven in Stage 4A (`apps/netledger`), **`apps/nexus` — Local
Research & Workspace Knowledge Agent** bridges that gap as an MIT-licensed reference desktop
application that:

1. Exercises every **Stage 4 component** pre-allocated in `cloview-core/docs/COMPONENTS.md` §6:
   - `:ui/markdown-view` (theme-synchronized hybrid Markdown + sanitized HTML + KaTeX viewer);
   - `:ui/stream-view` + `cloview.core.stream` (Control-Plane / Data-Plane decoupled 50-200
     token/s streaming with monotonic `:seq` continuity and dual `:markdown` / `:log` modes);
   - `:cloview/task-steps` (collapsible multi-state workflow tracker);
   - `:cloview/approval-banner` (airspace-safe inline Human-in-the-Loop confirmation card);
   - Converged `AtlantaFX`/`JMetro` + `iNKORE.UI.WPF.Modern` controls (`:cloview/collapsible-drawer`,
     `:ui/tree-view`, `:ui/file-drop-zone`, `:cloview/citation-chip`, `:cloview/diff-preview`).
2. Pairs a **shared `.cljc` frontend** (`JavaFX` + `WPF`) with a **ClojureCLR (`.NET 10`) Mode B
   worker** uniting on-device Edge LLM inference (`Ollama` / `llama-server`), task-routed Cloud
   Frontier escalation, declarative `rules/*.md` and `skills/*/SKILL.md` bundles, native `.NET
   System.IO` indexing + single-file SQLite hybrid retrieval, and a 5-layer lightweight
   `.NET` / `bb` (`Babashka`) script sandbox.
3. Follows the same **schedule-free, milestone-driven AI-Native engineering standard** (`M0` ->
   `M4`) backed by a mandatory 4-layer documentation suite under `apps/nexus/docs/`.

---

### 3.1 Dual-Domain Product Abstraction (Academic Papers & Software Repositories in One Kernel)

Rather than splitting literature review and codebase auditing into separate storage engines,
`apps/nexus` models both domains over **one unified 4-table single-file SQLite schema**:

1. **`documents`**: canonical artifacts (`doc_id`, `domain` `'paper' | 'code'`, `uri_or_path`,
   `sha256`, `title`, `authors_or_owners_json`, `published_or_mtime`, `external_ids_json`
   holding DOI / arXiv / OpenAlex IDs or Git blob hashes, `status`, `summary_md`).
2. **`chunks`** (+ **`chunks_fts`** FTS5 BM25 virtual table & float32 embedding BLOBs):
   section-aware text or AST/module spans (`chunk_id`, `doc_id`, `ordinal`, `heading_or_symbol`,
   `page_or_lines`, `content`, `token_count`, `embedding_vec`).
3. **`citations`**: directed typed knowledge graph (`src_doc_id`, `dst_doc_id`,
   `dst_external_id`, `edge_kind` `'cites' | 'imports' | 'calls' | 'extends'`, `context_snippet`,
   `resolved_local` `0 | 1`).
4. **`candidate_queue`**: actionable missing references or follow-up artifacts (`cand_id`,
   `external_id`, `title`, `year`, `cited_by_local_count`, `relevance_score`, `oa_url`,
   `state` `'suggested' | 'queued_for_inbox' | 'claimed' | 'dismissed'`).

#### 3.1.1 Domain Mode A — Local Paper Corpus & Literature Synthesis

- **Local PDF ingestion & API-backed citation graph**: extracts structured full text and page
  anchors from local PDFs, detects DOIs and `arXiv:YYMM.NNNNN` identifiers, and enriches
  bibliographic metadata and `citations` edges via **OpenAlex / Crossref / arXiv REST APIs**
  (avoiding brittle regex parsing of multi-column PDF bibliography sections).
- **Hybrid BM25 + Semantic RRF retrieval**: fuses SQLite FTS5 `bm25(chunks_fts)` lexical scores
  with local `bge-m3` cosine similarity using Reciprocal Rank Fusion (`RRF`), keeping exact
  acronyms, theorem names, and equations razor-sharp alongside conceptual recall.
- **Goal-driven cross-paper synthesis & gap discovery**: produces structured Markdown + HTML +
  KaTeX literature reviews where every factual claim carries clickable inline anchors
  (`[doc:p-2026-attention]`, `[ext:arxiv:2405.12345]`), surfacing contradictions and unresolved
  research gaps ranked inside `candidate_queue`.
- **Watched `inbox/` auto-claim loop**: when a paper is paywalled or requires manual browser
  download, the user drops the PDF into `<workspace>/inbox/`. `.NET` `FileSystemWatcher`
  detects file completion, matches its SHA-256 / DOI / title against `candidate_queue`, flips
  `resolved_local = 1` on all inbound `citations` edges, and offers one-click incremental
  re-synthesis of affected review sections.

#### 3.1.2 Domain Mode B — Local Codebase & Project Knowledge Curation

- **Module & documentation indexing**: scans source trees (`.clj`, `.cljc`, `.cljr`, `.cs`,
  `.java`, `.py`, `.R`, `.md`), chunking by namespace/class/function boundaries and extracting
  `imports` / `requires` / cross-file symbol edges into `citations`.
- **Architectural review & risk reporting**: generates dependency fan-in/fan-out maps,
  portability or boundary audits, and evidence-linked risk reports (`[doc:mod-bridge-client#L102]`)
  using the exact same hybrid retrieval, `:cloview/task-steps` pipeline, and `:ui/markdown-view`
  citation bridge.

---

## 4. Stage 4B Architecture: Cloview Shared Frontend (`JavaFX` + `ClojureCLR WPF`) × ClojureCLR (`.NET 10`) Mode B Backend

```mermaid
flowchart LR
  subgraph GUI["Shared .cljc Frontend (JavaFX & ClojureCLR WPF)"]
    Store["cloview.core.store (Control Plane: lifecycle, steps, gates)"]
    Stream["cloview.core.stream (Data Plane: monotonic :seq ring/rope)"]
    Left["Left Rail (~32%): Corpus Chips/Cards + :cloview/task-steps + :cloview/approval-banner"]
    Main["Main Island (~68%): :ui/stream-view (:markdown) / :ui/markdown-view + :ui/interactive-plot"]
    Log["Bottom Drawer: :ui/stream-view (:log) Native Tail-Append"]
    Store --> Left
    Store --> Main
    Stream --> Main
    Stream --> Log
  end

  subgraph CLR["Mode B Worker: ClojureCLR (.NET 10) over cloview-bridge/1 stdio"]
    RPC["JSON-RPC 2.0 Router + run-id CancellationToken Fencing"]
    Edge["Edge Model Client (HttpClient SSE -> Ollama / llama-server / bge-m3)"]
    Cloud["Cloud Frontier Router (Token Pre-Flight + HITL Escalation)"]
    Skills["Local Rules (rules/*.md) & Skills (skills/*/SKILL.md) Loader"]
    IO[".NET System.IO + FileSystemWatcher (inbox/) + Microsoft.Data.Sqlite (FTS5 + RRF)"]
    Sbx["5-Layer Lightweight Script Sandbox (.NET / ClojureCLR & bb / babashka.fs)"]
    RPC --> Edge
    RPC --> Cloud
    RPC --> Skills
    RPC --> IO
    RPC --> Sbx
  end

  Store -- ":backend/call, :backend/stream, :backend/cancel" --> RPC
  RPC -- "$/progress (Control) & $/stream (Data chunks)" --> GUI
```

### 4.1 Frontend Workbench (`apps/nexus/shared/*.cljc` -> `javafx/` & `wpf/`)

The desktop window is organized into a responsive three-zone workbench wrapped in slice-keyed
`cloview.core.memo/memo-view` boundaries:

1. **Left Rail (~32% width inside `:ui/split-view`)**:
   - Domain & tag filter `:cloview/chip-group`s + `:ui/file-drop-zone` above a scrollable
     corpus list of `:cloview/card` items (`:shadow :none` for smooth 60-120 fps scrolling over
     hundreds of papers/files on WPF);
   - **`:cloview/task-steps`** collapsible multi-state workflow card (`Worked for 4m > 3/5 steps`)
     rendering non-color-only state cues (`:done`, `:in-progress`, `:awaiting-approval`,
     `:pending`, `:failed`) with click-to-inspect step binding;
   - **`:cloview/approval-banner`** (`hitl-gate-card`): airspace-safe inline confirmation card
     mounted directly in the rail/header — never using `:ui/modal`, guaranteeing zero Win32
     `WebView2` HWND airspace occlusion on Windows WPF.
2. **Right Main Synthesis & Document Island (~68% upper pane)**:
   - Persistent **`:ui/stream-view {:format :markdown}`** / **`:ui/markdown-view`** synchronized
     with `cloview.core.theme/palette` (`:root` CSS variables across `:fluent`, `:gnome`, and
     `:modern` Light & Dark), rendering hybrid Markdown + sanitized HTML + KaTeX math + syntax
     highlighting with **block-frozen incremental DOM streaming** and `< 24 px` Smart
     Follow-Bottom;
   - Clicking any `[doc:id]` or `[ext:arxiv:...]` anchor calls `window.cloview.postMessage`,
     highlighting the local document card or opening its candidate enrichment drawer;
   - Companion tab mounting **`:ui/interactive-plot`** (`cloview.bridge.plot/interactive-plot-view`)
     for publication-year distributions, citation fan-in histograms, and cluster brushing.
3. **Bottom Collapsible Console (`:cloview/collapsible-drawer`)**:
   - Zero-WebView **`:ui/stream-view {:format :log}`** backed by native `TextBox.AppendText`
     (WPF) and `TextArea.appendText` (JavaFX), tailing PDF/code indexing progress, Edge/Cloud
     token/s throughput, and sandbox `stdout`/`stderr`.

**Strict Control-Plane vs Data-Plane Separation**:
`app-db` (`cloview.core.store`) stores only low-frequency control metadata (`run-id`, step
states, corpus summaries, active `:stream-id`, HITL prompt). High-frequency `$/stream` token
and log deltas route directly into `cloview.core.stream` at 30-60 Hz coalesced batches,
eliminating per-token hiccup normalization and keeping UI input latency under `1 ms`.

### 4.2 Backend Engine (`apps/nexus/backend/clr/` — `.NET 10` / ClojureCLR Mode B Worker)

Communicates with both the JavaFX and WPF frontends over `cloview-bridge/1` JSON-RPC 2.0
(`stdin`/`stdout`), keeping heavy I/O, SQLite, and model streaming 100% isolated from the GUI:

1. **On-Device / Edge Model Client**:
   - Asynchronous `System.Net.Http.HttpClient` (`ResponseHeadersRead` SSE streaming) targeting
     OpenAI-compatible local servers (`Ollama` at `http://127.0.0.1:11434/v1`, `llama.cpp`
     `llama-server` at `http://127.0.0.1:8080/v1`, and local `bge-m3` / `nomic-embed-text`
     `/v1/embeddings`);
   - **Controlled 4-stage Plan-and-Execute state machine** (`Retrieve -> Plan JSON -> Execute
     Steps -> Synthesize`) constrained by JSON schemas and hard context-window token budgets
     (designed for 7B-14B local models, with automatic single-step RAG fallback if structured
     planning fails validation);
   - **Instant cancellation & `run-id` fencing**: every active run owns a linked
     `System.Threading.CancellationTokenSource`; `agent/cancel-run` (or `$/cancel`) aborts the
     in-flight HTTP socket and child tasks within `< 50 ms`, and monotonic `run-id` / `step-id`
     fencing drops any late chunks in transit.
2. **Cloud Frontier API Router**:
   - Task-routed escalation (`edge-only`, `hybrid-escalate`, or `cloud-synthesis`) sending
     long-horizon cross-paper synthesis and gap discovery to OpenAI-compatible or frontier
     cloud endpoints;
   - Mandatory pre-flight token count and context manifest previewed through
     `:cloview/approval-banner` before any local chunk leaves the machine when privacy gate
     mode is enabled.
3. **Local Rules & Skills Engine**:
   - Discovers workspace and user `rules/*.md` (citation discipline, domain terminology, output
     tone) and `skills/*/SKILL.md` bundles;
   - Uses **progressive disclosure**: injects only compact skill names and 1-line descriptions
     into the planner system prompt, loading full `SKILL.md` instructions and tool schemas only
     when a step activates that skill.
4. **Native `.NET System.IO` File Engine & Single-File SQLite Store**:
   - High-throughput recursive scanning via `Directory.EnumerateFiles` with `EnumerationOptions`
     (`IgnoreInaccessible = true`, `.gitignore` / hidden-dir pruning);
   - Zero-polling `System.IO.FileSystemWatcher` on `<workspace>/inbox/` with write-settle
     debouncing (waiting until file lock releases before PDF/file ingestion) and safe archival
     or Windows Recycle Bin deletion when requested;
   - Single-file `<workspace>/.nexus/knowledge.sqlite` accessed via `Microsoft.Data.Sqlite` in
     `WAL` mode (`PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON;`).
5. **5-Layer Lightweight Script & CLI Execution Sandbox**:
   Executes model- or skill-invoked helper scripts — prioritizing **`.NET` / ClojureCLR
   scripts** and cross-platform **`bb` (`Babashka` + `babashka.fs`)** tasks (plus allowlisted
   read-only CLIs such as `git`, `rg`, `pdfinfo`, or an optional restricted in-process
   `Microsoft.PowerShell.SDK` Runspace strictly for explicit Windows administrative skills) —
   inside five mandatory defense-in-depth layers:
   1. **Canonicalized Path Jail (`SBX-001`)**: resolves real paths (`Path.GetFullPath` +
      reparse-point / symlink target verification), mounting `<workspace>` read-only by default,
      restricting unapproved writes strictly to `<workspace>/.nexus/sandbox/scratch/`, and
      rejecting `..` traversal or symlink escapes outside the jail;
   2. **Per-Skill Command & Script Allowlist (`SBX-002`)**: child processes are spawned via
      `ProcessStartInfo.ArgumentList` (never `cmd /c` or `sh -c`), matching the executable and
      script path against the active `SKILL.md` frontmatter allowlist;
   3. **Environment Variable Scrubbing (`SBX-003`)**: clears inherited process environment
      variables and reconstructs a minimal safe allowlist (`PATH`, `TEMP` pointed at `scratch/`,
      `DOTNET_CLI_HOME`, `BABASHKA_CLASSPATH`), stripping Cloud LLM API keys, tokens, and user
      credentials before spawning any script;
   4. **Wall-Clock Timeout, OS Process-Tree Kill & Output Quota (`SBX-004`)**: enforces a
      per-step `CancellationToken` deadline (default `30 s`), terminates the entire process tree
      on timeout or cancel (Windows Job Objects / `Process.Kill(entireProcessTree: true)` and
      POSIX process groups), and caps `stdout`/`stderr` at a configurable byte quota (default
      `512 KB`) streamed live to `:ui/stream-view {:format :log}`;
   5. **Mandatory Inline HITL Gate (`SBX-005`)**: any skill requesting writes outside
      `scratch/`, outbound network fetches, or workspace mutations suspends the step in
      `:awaiting-approval` and awaits explicit `agent/approve-step` confirmation from
      `:cloview/approval-banner`.

---

## 5. Agile, Disciplined, AI-Native Project Management Standard (Schedule-Free, Milestone-Driven)

### 5.1 Schedule-Free, Capability-Gated Milestones (`M0` -> `M4`)

`cloview-examples` operates with **zero calendar deadlines** ("no fixed schedule; advance
whenever time permits"). Work is partitioned into **five self-contained, shippable milestones**
(`M0` through `M4`). Every milestone has objective exit gates and leaves `main` 100% green and
immediately usable on its own:

| Milestone | Deliverable Scope | Standalone Value & Exit Gate |
|---|---|---|
| **`M0` — 4-Layer Spec & Deterministic Harness** | Author `apps/nexus/docs/{PRD,ARCHITECTURE,TECH_DESIGN,API_SPEC,TEST_PLAN,CONTEXT_MAP}.md`, sample 5-paper + 1-repo fixture corpus, and deterministic `MockSseServer` / loopback fixtures. | Zero ambiguity before code; 100% ID traceability across all 4 doc layers. |
| **`M1` — Stage 4 UI + Offline Corpus & Citation Kernel** | Implement `:ui/markdown-view`, `:ui/stream-view` (fixture-driven), `:cloview/task-steps` in `cloview-core`; build CLR SQLite FTS5 store, `.NET` `FileSystemWatcher` `inbox/` ingestion, and OpenAlex/arXiv metadata enrichment. | **100% useful offline with zero LLM running**: instant local paper/code search, citation graph inspection, and theme-synced Markdown+HTML+KaTeX viewer on JavaFX & WPF. |
| **`M2` — Edge Model SSE, Rules/Skills & Plan-and-Execute** | Connect async `HttpClient` SSE (`Ollama` / `llama-server` + `bge-m3`), `rules/*.md` + `SKILL.md` progressive loader, 4-stage Plan-and-Execute loop, `agent/cancel-run` fencing, and tab-switch `:seq` stream continuity. | Full private on-device research & code Q&A with live multi-step streaming and zero-drop tab/step switching. |
| **`M3` — 5-Layer `.NET` / `bb` Script Sandbox & HITL Gate** | Add the lightweight `.NET` / ClojureCLR & `bb` (`babashka.fs`) script runner with all 5 sandbox guardrails (`SBX-001..005`), bottom `:log` drawer, and airspace-safe `:cloview/approval-banner`. | Safe, auditable local tool & script execution with live console tailing and human approval gates. |
| **`M4` — Cloud Frontier Router & Closed-Loop Discovery** | Add pre-flight token estimator + Cloud Frontier escalation router, clickable `[doc:id]` / `[ext:arxiv]` WebView-to-Store citation navigation, `candidate_queue` ranking, and `inbox/` auto-claim incremental re-synthesis. | Complete closed-loop hybrid Edge + Cloud literature synthesis and codebase architecture desk. |

### 5.2 AI-Native Engineering Practices

Because development proceeds opportunistically across weeks or months with intermittent human
and AI coding sessions, `apps/nexus` enforces four practices that eliminate context rot:

1. **Context-Budgeted `CONTEXT_MAP.md` (`<= 15 KB` hard ceiling)**:
   Single entry-point file recording current milestone state (`M0..M4`), module map, active
   invariants, and exact verification commands so any human developer or fresh AI session
   recovers 100% of architectural state in under 30 seconds with **zero reliance on prior chat
   history**.
2. **End-to-End Traceability IDs (`PRD` -> `ARCH` -> `RPC` / `SBX` -> `TST`)**:
   Every requirement, architectural boundary, JSON-RPC contract, sandbox rule, and automated
   test carries a stable ASCII identifier (`PRD-001`, `ARCH-002`, `RPC-004`, `SBX-001`,
   `TST-004`), preventing silent requirement drift or untested surface area.
3. **In-Repo Lightweight `ADR-NNN` Log**:
   Key trade-offs (for example `ADR-001` Control/Data plane split, `ADR-002` `.NET System.IO` +
   `bb` over external shell scripts, `ADR-003` inline `:cloview/approval-banner` over
   `:ui/modal` for WebView2 airspace safety) are recorded as concise 10-line entries inside
   `TECH_DESIGN.md`.
4. **Offline-First Deterministic Verification**:
   Every SSE stream, OpenAlex response, and sandbox run is tested first against deterministic
   in-process loopback / `MockSseServer` fixtures and `clj -M:static-check` before launching a
   live GUI or local LLM daemon.

---

## 6. Mandatory 4-Layer Documentation Specification for `apps/nexus/docs/` (Stage 4B)

Before `M1` application code begins, `apps/nexus/docs/` must populate the four documentation
layers below:

```text
apps/nexus/docs/
├── PRD.md              # Layer 1: Product requirements, personas, workflows, UI state matrix
├── ARCHITECTURE.md     # Layer 2a: Process/thread boundaries, Control vs Data plane, diagrams
├── TECH_DESIGN.md      # Layer 2b: SQLite DDL, HTML/KaTeX sync, 5-layer sandbox, ADR-NNN log
├── API_SPEC.md         # Layer 3a: cloview-bridge/1 RPCs, window.cloview, SKILL.md, LLM SSE
├── CONTEXT_MAP.md      # Layer 3b: <= 15 KB AI-Native session entry map & handoff protocol
└── TEST_PLAN.md        # Layer 4: Traceability matrix, Mock-SSE, sandbox security & GUI smokes
```

### 6.1 Layer 1 — Product Layer (`apps/nexus/docs/PRD.md`)

Required sections and checklists:

- **Personas & Dual-Domain Jobs-to-be-Done**:
  - *P1 Academic / Applied Researcher*: curating 20-500 local PDFs, tracing citation lineages,
    identifying cross-paper contradictions and missing references.
  - *P2 Principal Engineer / Maintainer*: auditing multi-module repositories, dependency graphs,
    portability risks, and architectural invariants.
- **Closed-Loop Core Workflows**:
  1. Workspace creation -> drag-and-drop / folder scan -> offline BM25 + semantic search;
  2. Goal-driven synthesis prompt -> Plan-and-Execute `:cloview/task-steps` -> live
     `:ui/stream-view` report with clickable `[doc:id]` citations;
  3. Gap discovery -> `candidate_queue` recommendation -> manual PDF drop into `inbox/` ->
     auto-claim notification -> incremental re-synthesis.
- **Explicit Non-Goals**: no automated paywall/CAPTCHA scraping, no cloud lock-in (must remain
  useful offline at `M1` and Edge-only at `M2`), no arbitrary unrestricted shell execution.
- **Exhaustive UI State Matrix**: exact visual and control behavior across `Empty Workspace`,
  `Indexing / Enriching`, `Streaming Synthesis`, `Awaiting HITL Approval`, `Cancelled Mid-Run`,
  and `Recoverable Backend / Model Error`.
- **Numbered Acceptance Criteria (`PRD-001` .. `PRD-020`)**: measurable pass/fail criteria
  referenced directly by `TEST_PLAN.md`.

### 6.2 Layer 2 — Technical Layer (`apps/nexus/docs/ARCHITECTURE.md` & `TECH_DESIGN.md`)

Required sections and schemas:

- **`ARCHITECTURE.md`**:
  - Process and thread topology (UI thread vs `cloview.core.stream` 30-60 Hz coalescer vs CLR
    worker async task pool vs child sandbox Job Objects);
  - Control-Plane (`cloview.core.store`) vs Data-Plane (`cloview.core.stream`) sequence
    diagrams covering live streaming, tab/step switching (`snapshot` at `seq N` + `seq > N`
    subscription), and mid-stream cancellation (`run-id` fencing).
- **`TECH_DESIGN.md`**:
  - **Complete SQLite DDL**: exact `CREATE TABLE` / `CREATE VIRTUAL TABLE chunks_fts USING fts5`
    statements, indexes, `WAL` pragmas, and Reciprocal Rank Fusion (`RRF`) scoring SQL/CLR logic;
  - **Hybrid Markdown + HTML Sanitization & Theme CSS Variable Spec**: `:root` CSS custom
    property mapping from `cloview.core.theme/palette` (`--cv-bg-surface`, `--cv-text-primary`,
    `--cv-accent`, `--cv-code-bg`, etc.), allowed HTML tag/attribute matrix, offline ES2018
    bundle layout (OpenJFX WebKit + Chromium `WebView2` compatible), KaTeX font packaging, and
    block-frozen incremental DOM algorithm;
  - **5-Layer `.NET` / `bb` Sandbox Design**: path canonicalization & reparse-point checks,
    scrubbed environment builder, Windows `CreateJobObject` (`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`)
    / POSIX `setsid` lifecycle, and byte-quota ring buffer;
  - **Edge / Cloud Router State Machine**: structured JSON plan schema, token budget estimator,
    retry/fallback transitions, and **`ADR-NNN` Architecture Decision Record table**.

### 6.3 Layer 3 — Collaboration & Contract Layer (`apps/nexus/docs/API_SPEC.md` & `CONTEXT_MAP.md`)

Required contracts and schemas:

- **`API_SPEC.md`**:
  - **`cloview-bridge/1` JSON-RPC 2.0 Method Catalog (`RPC-001` .. `RPC-015`)**:
    - `corpus/scan`, `corpus/watch-inbox`, `corpus/search`, `corpus/get-document`,
      `corpus/list-candidates`, `corpus/claim-candidate`;
    - `agent/start-run`, `agent/cancel-run`, `agent/approve-step`, `agent/list-skills`;
    - `sandbox/exec-preview`;
    - `plot/render` (for `:ui/interactive-plot` corpus analytics);
  - **NDJSON Notification Payloads**:
    - `$/progress`: `{:run_id :step_id :status :elapsed_ms :completed_steps :total_steps :tokens_per_sec}`;
    - `$/stream`: `{:stream_id :run_id :step_id :seq :channel "markdown"|"log" :delta "..." :done false}`;
  - **WebView `window.cloview` Bidirectional Message Schema**:
    - Inbound `:bridge-data`: `{:type "theme"|"stream-batch"|"stream-reset" :palette {...} :seq n :chunks [...]}`;
    - Outbound `postMessage`: `{:type "citation-click"|"link-click"|"copy-code"|"follow-state" :doc_id "..." :href "..."}`;
  - **`SKILL.md` Frontmatter & Permission Schema**:
    ```yaml
    ---
    name: literature-gap-matrix
    description: Compare methodology, datasets, and limitations across selected papers.
    domain: paper
    runner: bb                  # none | clr | bb | cli | pwsh-restricted
    allow_commands: ["bb scripts/extract_tables.clj"]
    write_scope: scratch        # none | scratch | workspace-hitl
    network: none               # none | hitl-required
    timeout_ms: 20000
    ---
    ```
  - **OpenAI-Compatible Edge & Cloud Adapter Contract**: `/v1/chat/completions` (`stream: true`)
    and `/v1/embeddings` request/response normalization and error taxonomy.
- **`CONTEXT_MAP.md` (`<= 15 KB`)**:
  - Current milestone badge & checklist, directory-to-namespace ownership table, immutable
    portability/airspace rules, and a 5-step **Session Start / Session Handoff Protocol** for
    developers and AI agents.

### 6.4 Layer 4 — Verification & Testing Layer (`apps/nexus/docs/TEST_PLAN.md`)

Required verification suites and matrices:

1. **Cross-Layer Traceability Matrix**: table mapping every `PRD-xxx` -> `ARCH-xxx` ->
   `RPC-xxx` / `SBX-xxx` -> automated test var (`TST-xxx`) and GUI `:test-id`.
2. **Offline `MockSseServer` & Loopback Replay Tests**: deterministic tests replaying multi-step
   SSE token chunks, malformed JSON plan recovery, mid-token `agent/cancel-run` fencing, and
   OpenAlex/arXiv fixture enrichment without network access or a running LLM.
3. **5-Layer Sandbox Security Suite (`TST-SBX-*`)**: automated adversarial tests asserting
   rejection of `../` path traversal and symlink escapes (`SBX-001`), unallowlisted binaries
   (`SBX-002`), secret environment leakage (`OPENAI_API_KEY` / `ANTHROPIC_API_KEY` absent in
   child env, `SBX-003`), infinite-loop process-tree termination & output-flood truncation
   (`SBX-004`), and blocked workspace writes until `agent/approve-step` (`SBX-005`).
4. **Hybrid Markdown+HTML Fidelity & Citation Round-Trip Checks**: verifying raw HTML
   sanitization (`<script>`/`onerror` stripped while `<details>`, `<table>`, `<kbd>`, and KaTeX
   render cleanly), `:fluent`/`:gnome`/`:modern` Light & Dark CSS variable sync, and `[doc:id]`
   click -> Clojure store selection round-trips.
5. **`cloview.core.stream` Property & Continuity Tests**: randomized chunk-burst tests proving
   `snapshot(N)` + `subscribe(> N)` across rapid tab and step switches yields the exact byte-for-byte
   concatenated output with bounded memory and zero UI-thread stalls.
6. **Off-Screen JavaFX & WPF GUI Smokes (`bb smoke:nexus:javafx`, `bb smoke:nexus:wpf`)**:
   end-to-end headless desktop smokes verifying the 3-zone layout, `:cloview/task-steps`
   transitions, inline `:cloview/approval-banner` (confirming zero `:ui/modal` over WebView2),
   `:ui/stream-view` `:markdown` and `:log` rendering, and clean Mode B worker shutdown.
