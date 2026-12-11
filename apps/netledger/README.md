# NetLedger: Edge-Cloud Network Flow & Plain-Text Domain Ledger Watchdog (`apps/netledger`)

> **Status: Stage 4A `M0 -> M4` Complete & Verified on JavaFX and ClojureCLR WPF (MIT-Licensed).**
> Pairs a shared `.cljc` 4-zone desktop workbench (`JavaFX` + `WPF`) with a zero-CGO Go
> (`1.22+`) Mode B daemon (`netledgerd`), verified offline via Go unit/adversarial tests,
> JVM & ClojureCLR subprocess parity tests, and headless JavaFX & WPF GUI smokes.

**NetLedger** (`apps/netledger/`) is the **Stage 4A** desktop reference application for
`cloview-examples`: a lightweight, always-on local network domain monitor and plain-text
ledger curator pairing one shared `.cljc` desktop UI (**JavaFX** on Clojure/JVM and **WPF**
on ClojureCLR) with a single-binary **Go (`1.22+`, zero-CGO) Mode B backend** over
`cloview-bridge/1` JSON-RPC 2.0 (`stdin`/`stdout`).

Designed as an explicit **stepping-stone precursor to Stage 4B (`apps/nexus`)** and a
hands-on reference manual for **application-side LLM and Agent engineering**, NetLedger
validates every Stage 4 Cloview UI component (`:ui/markdown-view`, `:ui/stream-view` +
`cloview.core.stream`, `:cloview/task-steps`, `:cloview/approval-banner`,
`:cloview/diff-preview`) and Edge-Cloud Human-in-the-Loop governance over transparent
plain-text files before introducing PDF parsing, SQLite FTS5, and vector RRF retrieval.

---

## Architectural Highlights

1. **The "Sandwich Architecture" for Deterministic + Probabilistic Workflows**:
   - **Top & Bottom Bread (100% Deterministic Go & Atomic Scripts)**: passive flow capture,
     TSV pre-validation, `O(N)` incremental ledger merging (`worst_rtt_ms` monotonicity),
     `tmp -> fsync -> rename` atomic disk writes, and `eTLD+1` subdomain folding never rely
     on LLM token generation. Models never hold direct write handles to `domain-ledger.tsv`.
   - **Middle Layer 1 (Scheduled 3B-4B On-Device Edge Dispatcher)**: wakes every 30 minutes
     (configurable, plus manual **Run Window Now**) inside a bounded `< 600`-token
     micro-context (`Ollama`, `llama-server`, or `Foundry Local`) to verify capture window
     schema/semantic hygiene and dispatch deterministic merge tools at zero cloud token cost.
   - **Middle Layer 2 (Host-Enforced Cloud Pre-Flight Sanity Gate)**: when an anomaly
     escalates to a Cloud Frontier API, the Go host isolates the Edge report inside an
     untrusted `<edge_model_escalation_payload>` data block and forces the Cloud model to
     populate `request_audit` **first**. If the Edge escalation is a hallucination, false
     alarm, or out-of-scope request, the Cloud model immediately returns
     `terminate: true` (`REJECT_INVALID_REQUEST`) and halts.
   - **Mandatory HITL Lock on Tool/Script Evolution**: any Cloud proposal that modifies an
     existing parser or merge script (`resolution_kind = "tool_patch"`) is staged under
     `workspace/scripts/staging/`, syntax-checked, and suspended in `:awaiting-approval`
     behind an airspace-safe inline `:cloview/approval-banner` + `:cloview/diff-preview`
     until the human operator explicitly approves the diff.
2. **100% Zero-Interference Coexistence with TUN-Mode Clash / Mihomo / Sing-box**:
   - Never mutates OS system proxy settings (`ProxyEnable` / PAC), never installs competing
     TUN/WFP/Npcap kernel drivers, and never performs MitM TLS decryption.
   - Explicitly defeats the **`198.18.0.0/15` `fake-ip` `< 1 ms` local virtual-NIC RTT
     trap** via a 3-adapter Go collector (Adapter A: read-only Clash/Mihomo/Sing-box
     External-Controller `ws://` & REST metadata + real outbound RTT probe; Adapter B:
     passive OS DNS + kernel TCP `SmoothedRtt` observer with `fake-ip` guard; Adapter C:
     opt-in localhost `CONNECT` probe & offline `.tsv` window importer).
3. **Git-Friendly Plain-Text Domain Ledger & Ruleset-Ready Group Lists**:
   - Maintains `workspace/domain-ledger.tsv` (domain, latest handshake/first-byte `rtt_ms` +
     `A-F` grade, monotonic historical worst `rtt_ms` + `A-F` grade, observation count, and
     group tags), `workspace/inbox-unclassified.tsv` (`eTLD+1`-folded new domains), and
     line-oriented `workspace/groups/*.txt` lists (`intl-route-needed.txt`,
     `risk-fraud-ads.txt`, `risk-adult.txt`, `cat-work.txt`, `cat-research.txt`,
     `cat-entertainment.txt`, `cat-game.txt`) directly consumable by Clash `domain-set` and
     AdGuard rules, plus `workspace/skills/*.md` periodic health digests.
4. **Zero-Typing Domain Copy / Quick-Edit UX & Trilingual (`English` / `繁體中文` / `简体中文`) Localization**:
   - **Zero-Typing Domain Governance**: every domain in Tab 1 (`Domain Ledger`) and Tab 2
     (`Folded eTLD+1 Inbox`) renders as selectable text (`:selectable? true`) with localized
     desktop right-click `:context-menu` actions and single-click inline `[Copy]` + `[Edit]`
     buttons. Clicking `[Edit]` (or a bar in `Slowest Domains RTT`, or a `[domain:...]` chip
     in Tab 3) immediately populates the Left-Rail **Selected Domain Quick-Edit** panel
     (including one-click `eTLD+1` root switching and `replace: true` group replacement
     across exact and inherited parent-suffix entries in `workspace/groups/*.txt`).
   - **Live Trilingual Switching**: powered by `cloview.core.i18n` and `:cloview/locale-switcher`
     (`English` / `繁體中文` / `简体中文`), dynamically updating all 4 workbench zones,
     context menus, composite controls, and the native JavaFX / WPF window title at `1380px`
     with zero button ellipsis truncation.

---

## 4-Layer `M0` Engineering Specification Index

The six specification documents in [`docs/`](docs) are written in Simplified Chinese paired
with exact English JSON-RPC, Go, Clojure, TSV, YAML, and Mermaid contracts so they serve
directly as an application-side LLM engineering manual:

| Layer | Document | Scope & Key Artifacts | Traceability IDs |
|---|---|---|---|
| **Layer 1: Product** | [`docs/PRD.md`](docs/PRD.md) | First-principles positioning, 5-dimension deep dive on *Embedded App Agent vs General Coding/Desktop Agent (WorkBuddy / Claude Code)*, 30-min 4-task loop, handshake/first-byte `rtt_ms` vs session duration, `A-F` grading rubric, 4-zone UI matrix, non-goals, and acceptance criteria | `PRD-001` .. `PRD-016` |
| **Layer 2a: Architecture** | [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Sandwich Architecture responsibility matrix, Cloview Control-Plane (`store`) vs Data-Plane (`cloview.core.stream`) split, Go Mode B worker topology, TUN `fake-ip` trap analysis & 3-adapter passive collector, and 4-step batch state-machine sequence diagrams | `ARCH-001` .. `ARCH-008` |
| **Layer 2b: Technical Design** | [`docs/TECH_DESIGN.md`](docs/TECH_DESIGN.md) | Exact TSV & `groups/*.txt` file schemas, atomic write & `eTLD+1` folding algorithms, 3B-4B Edge model selection matrix (`Qwen2.5-3B` / `Qwen3-4B` / `Phi-4-mini` / `Gemma-3-4B`), unified OpenAI client, **Host-Enforced Pre-Flight Sanity Envelope** prompts & JSON schemas, script staging/diff/rollback sandbox, and `ADR-001..006` | `ADR-001` .. `ADR-006`, `PROMPT-EDGE-01`, `PROMPT-CLOUD-01` |
| **Layer 3a: Contracts** | [`docs/API_SPEC.md`](docs/API_SPEC.md) | Go `backend-manifest.json`, complete `cloview-bridge/1` JSON-RPC 2.0 catalog (`RPC-001` .. `RPC-012`), `$/progress` & `$/stream` NDJSON payloads, `:ui/markdown-view` `window.cloview` bridge messages, and `skills/*.md` YAML frontmatter schema | `RPC-001` .. `RPC-012` |
| **Layer 3b: AI Context Map** | [`docs/CONTEXT_MAP.md`](docs/CONTEXT_MAP.md) | `<= 15 KB` single-file session entry map, schedule-free `M0 -> M4` implementation slices, cross-document invariant checklist, and 30-second AI/developer handoff protocol | `M0` .. `M4` |
| **Layer 4: Verification** | [`docs/TEST_PLAN.md`](docs/TEST_PLAN.md) | 100% offline deterministic LLM testing strategy (Mock OpenAI SSE server + recorded fixtures), 5 mandatory adversarial & functional test suites (TUN `fake-ip`, `O(N)` monotonic merge, Cloud `REJECT_INVALID_REQUEST` circuit breaker, HITL script-patch lock, `eTLD+1` storm folding), and full traceability matrix | `TST-001` .. `TST-018` |

---

## Quick Start & Verification Commands

Run from the `cloview-examples` repository root:

```bash
bb netledger:backend:build --test   # go test ./... + zero-CGO go build -> apps/netledger/backend/out/netledgerd[.exe]
bb netledger:test                   # JVM loopback, stream continuity & live Go netledgerd 3-scenario parity
bb smoke:netledger:javafx           # Off-screen JavaFX smoke (zero button ellipsis, inline HITL, citation click, dark mode)
bb run:netledger:javafx             # Interactive 1380x900 JavaFX workbench + Go netledgerd daemon

bb netledger:test:clr               # ClojureCLR loopback, stream continuity & live Go netledgerd 3-scenario parity
bb smoke:netledger:wpf              # Off-screen WPF smoke (airspace-safe inline HITL, WebView2/TextBox streams, plots)
bb run:netledger:wpf                # Interactive 1380x900 WPF workbench + Go netledgerd daemon
```

### Three Built-In One-Click Offline Scenarios

NetLedger seeds a rich 26-domain `workspace/domain-ledger.tsv`, 7 `groups/*.txt` lists,
3 `skills/*.md` templates, `scripts/merge_window.go`, and 3 replayable capture windows selectable
from the header bar (`builtin-sim` works 100% offline out-of-the-box, while `Qwen2.5-3B` /
`Phi-4-mini` connect to live local `Ollama` / `Foundry Local` `/v1/chat/completions`):

1. **`Normal Window`** (`window-normal.tsv`): `< 600`-token Edge compliance check -> `0` Cloud
   API calls -> deterministic `O(N)` atomic merge preserving monotonic `worst_rtt_ms` -> PSL
   `eTLD+1` CDN subdomain storm folding (`googlevideo.com`, `huggingface.co`, `ox.ac.uk`) ->
   live `$/stream` Markdown health digest with clickable `[domain:...]` chips.
2. **`Edge Hallucination -> Cloud Reject`** (`window-punycode-false-alarm.tsv`): valid IDNA
   Punycode (`xn--*`) domains trigger a simulated 3B Edge false alarm -> wrapped inside
   `<edge_model_escalation_payload trust="untrusted">` -> Cloud `request_audit` returns
   `is_valid=false, terminate=true` (`REJECT_EDGE_HALLUCINATION`), logs to
   `logs/audit-rejections.jsonl`, circuit-breaks immediately, and merges valid rows safely.
3. **`Format Drift -> Tool Patch HITL`** (`window-v2-extra-col.tsv`): 8-column proxy v2 capture
   window fails strict 7-column parser -> Cloud proposes `tool_patch` -> staged in
   `scripts/staging/<gate-id>/`, verified in a scrubbed-env dry-run sandbox, and suspended in
   `:awaiting-approval` behind an inline `:cloview/approval-banner` + `:cloview/diff-preview`
   (`0` bytes modified in `workspace/scripts/` until human `Approve & Backup .bak`, with
   one-click `Rollback .bak`).

---

## Directory Layout (`M0 -> M4`)

```text
apps/netledger/
|-- README.md                                    English architectural overview, quick start & doc index
|-- docs/
|   |-- PRD.md                                   Layer 1: Product requirements & App-LLM engineering principles
|   |-- ARCHITECTURE.md                          Layer 2a: Sandwich architecture, TUN-safe capture & state machine
|   |-- TECH_DESIGN.md                           Layer 2b: Plain-text schemas, 3B model guide, prompts & ADRs
|   |-- API_SPEC.md                              Layer 3a: cloview-bridge/1 JSON-RPC 2.0 & skill schemas
|   |-- CONTEXT_MAP.md                           Layer 3b: <= 15 KB AI-Native context map & M0->M4 milestones
|   `-- TEST_PLAN.md                             Layer 4: Offline deterministic LLM harness & traceability matrix
|-- backend/                                     Go 1.22+ zero-CGO pure-stdlib Mode B daemon
|   |-- backend-manifest.json
|   `-- go/
|       |-- go.mod                               0 external require dependencies
|       |-- cmd/netledgerd/main.go
|       `-- internal/{collector,ledger,llm,staging,plot,skills,rpc}/
|-- shared/                                      Shared .cljc state, i18n catalog, stream fx, 4-zone views & parity tests
|   |-- deps.edn
|   |-- src/netledger/{core,i18n}.cljc
|   `-- test/netledger/core_test.cljc
|-- javafx/                                      Thin Clojure/JVM JavaFX entry point & headless off-screen smoke
|   |-- deps.edn
|   `-- src/netledger/javafx/{main,smoke}.clj
`-- wpf/                                         Thin ClojureCLR WPF entry point, test runner & headless off-screen smoke
    |-- deps-clr.edn
    `-- src/netledger/wpf/main.cljr
```

---

## Capability-Gated Milestones (Schedule-Free)

| Milestone | Scope | Status |
|---|---|---|
| **`M0`** | Complete 4-layer engineering specification (`docs/*.md`) & roadmap integration | **Verified** |
| **`M1`** | Stage 4 Cloview UI components + Go passive flow adapters (`A/B/C`) + deterministic TSV ledger & `:ui/interactive-plot` | **Verified** |
| **`M2`** | 30-min scheduler + 3B-4B Edge model client (`builtin-sim` / `Ollama` / `llama-server` / `Foundry Local`) + PSL `eTLD+1` `inbox-unclassified.tsv` | **Verified** |
| **`M3`** | Cloud Frontier escalation with **Host-Enforced Pre-Flight Sanity Gate** + staged tool-patch Unified Diff + `:cloview/approval-banner` HITL lock | **Verified** |
| **`M4`** | Local `skills/*.md` periodic network health digests (`:ui/stream-view` / `:ui/markdown-view` `[domain:...]` chips) + Clash/AdGuard ruleset export | **Verified** |

---

## License

MIT License, matching the root [`LICENSE`](../../LICENSE) of `cloview-examples`.
