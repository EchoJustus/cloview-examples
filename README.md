# cloview-examples

Example applications and the community showcase for
**[cloview](https://github.com/echojustus/cloview-core)**: one declarative Clojure UI,
written once in `.cljc` and rendered natively on desktop by **JavaFX (cljfx)** on the JVM
and **WPF** on ClojureCLR.

The V1 reference apps (`fitness` and `quant`) also include an opt-in, feature-frozen
**Flutter (ClojureDart)** target kept green on `main`. Early ClojureDart / Flutter work
concludes at V1 parity because ClojureDart diverges substantially from Clojure/JVM and
ClojureCLR in language semantics, macro host-pass evaluation and standard-library
coverage, and Flutter's AOT Dart transpilation and SDK toolchain differ markedly from the
JVM and CLR desktop workflow; see [`docs/FLUTTER_TARGET.md`](docs/FLUTTER_TARGET.md).

**The code in this repository is MIT-licensed: copy what you need into your own
project, commercial or not.** The framework itself, [cloview-core], has its own licence
(see "License" below).

> **Status: early Stage 3, before the first public release**, like cloview-core. The apps
> track cloview-core's `main` branch.

## Gallery

| App | What it shows | Hosts | Evidence |
|---|---|---|---|
| **[Fitness](apps/fitness)** (flagship) | A workout tracker with five tabs (Catalog, Plan Builder, Execution Log, Anatomy & Analytics, Calendar) built as **one shared `.cljc` app** with thin host entry points; about 90% of its code is shared. Keyed lists, multi-select filters, plan editing, heart-rate import, a month calendar, and `:ui/native` renderers for the anatomy heatmap, the radar and the calorie chart. | JavaFX, WPF (+ frozen Flutter) | A frozen acceptance benchmark ([`benchmarks/fitness-baseline`](benchmarks/fitness-baseline)): its 37 business oracles pass on JavaFX and WPF (and on the frozen Flutter target; [`docs/FLUTTER_TARGET.md`](docs/FLUTTER_TARGET.md)). Case-by-case status: [capability map](docs/FITNESS_CAPABILITY_MAP.md). |
| **[Quant](apps/quant)** | **Mode B polyglot backend (`cloview.bridge`)** + **offline ES256 feature unlock (`cloview.licensing`)**: a single-file Java 11+ JSON-RPC 2.0 engine (`QuantBackend.java`) over stdio, deterministic integer/basis-point compound projections, 5-batch Monte Carlo streaming (`$/progress`, `$/stream`) with `:backend/cancel`, and a 3-use metered trial unlocking a multi-regime Pro stress report offline. Over 80% shared `.cljc` using canonical tags and the `:modern` (Primer) Light/Dark design system. | JavaFX, WPF (+ frozen Flutter) | Shared loopback + licensing lifecycle tests, real `QuantBackend.java` child-process parity tests on Clojure/JVM and ClojureCLR (plus frozen ClojureDart), and off-screen GUI smokes on JavaFX and WPF (plus frozen Flutter widget tests). |
| **[Analytics](apps/analytics)** (Stage 3+ polyglot workbench) | **Three live-switchable Mode B visualization workers (`cloview.bridge.plot`)** — **R** (`ggplot2` + `plotly`), **Scicloj** (`Kindly` Vega-Lite + headless Java2D), and **Python 3** (zero-`pip` stdlib) — with single-process discipline (`:backend/stop` on switch), **Tier 1** 60-120 fps native `:ui/interactive-plot` Canvas brushing linked to KPI cards and an OLS regression trend plot, **Tier 2** bidirectional `:ui/webview` HTML widget islands (`window.cloview`), and live `:fluent` / `:gnome` / `:modern` Light & Dark design switching. | JavaFX, WPF | Shared loopback contract tests, live 3-backend (R, Scicloj, Python) stdio subprocess parity tests on both Clojure/JVM and ClojureCLR, and off-screen JavaFX & WPF GUI smokes driving Tier 1 brushing and Tier 2 WebView round-trips. |
| **[Fund](apps/fund)** (Stage 3+ quant signal & synced multi-chart desk) | **Zero-lookahead quantitative fund/ETF signal pipeline + 3-chart synchronized X-axis date-range zooming** across switchable **Scicloj** (default), **R**, and **Python 3** Mode B workers (`cloview-bridge/1`): 3 stacked `:ui/interactive-plot` charts (`fund_nav`, `fund_pct`, `fund_vol`) with aligned `[68, W-20]` margins and epoch-day `date` `coordmap`s, a 3-row shared-X `:ui/webview` subplot widget (`fund_3panel`) with unified vertical spike crosshair, live CN (Eastmoney, DayFund, `1234567` `fundgz`) & Global (Yahoo Finance v8, Stooq) crawlers, incremental `next-date-from-csv`, and 2-col / 12-col UTF-8 CSV import/export. | JavaFX, WPF | Shared quant algorithm oracle, 6-source crawler wire parser & CSV round-trip unit tests, 3-chart synchronized zoom contract tests, live Scicloj/R/Python subprocess parity tests on Clojure/JVM and ClojureCLR, and off-screen JavaFX & WPF GUI smokes. |
| **[NetLedger](apps/netledger)** (Stage 4A Edge-Cloud network domain ledger) | **Zero-CGO Go (`1.22+`) Mode B network flow & plain-text domain ledger watchdog + Stage 4 Agentic UI & Data-Plane streaming (`cloview.core.stream`)**: TUN-safe `198.18.0.0/15` `fake-ip` guard, `A-F` latency grading & clickable `:ui/interactive-plot` charts, `< 600`-token 3B Edge audit, **Host-Enforced Cloud Pre-Flight Sanity Gate** (`request_audit` circuit-breaking Edge hallucinations inside `<edge_model_escalation_payload trust="untrusted">`), airspace-safe inline `:cloview/approval-banner` + `:cloview/diff-preview` HITL script-patch lock (`.bak` backup & rollback), PSL `eTLD+1` folded inbox, Clash/AdGuard ruleset export, and `:ui/stream-view` (`:markdown` `[domain:...]` chips + native `:log` console). | JavaFX, WPF | Pure-stdlib Go unit & adversarial test suites (`TST-001..017` via `MockOpenAIServer`), shared loopback & stream `:seq` continuity tests, live `netledgerd` subprocess parity tests across all 3 scenarios on Clojure/JVM and ClojureCLR, and off-screen JavaFX & WPF GUI smokes. |

More desktop apps will join this table ("Adding an example app" below). Apps built and
hosted elsewhere are listed in the **[community showcase](showcase/README.md)**.

## Getting started

Clone both repositories into the same folder. The apps use cloview-core's modules
through the sibling path `../cloview-core`:

```bash
git clone https://github.com/echojustus/cloview-core
git clone https://github.com/echojustus/cloview-examples
cd cloview-examples
clj -M:fitness                 # fitness unit tests + the 37 business oracles (JVM)
clj -M:run-fitness-javafx      # the fitness app on JavaFX
clj -M:quant-test              # quant unit tests + real Java backend parity (JVM)
clj -M:run-quant-javafx        # the quant app on JavaFX (+ QuantBackend.java)
clj -M:analytics-test          # analytics loopback + live R/Scicloj/Python parity (JVM)
clj -M:run-analytics-javafx    # the analytics workbench on JavaFX (--backend r|scicloj|python)
clj -M:fund-test               # fund quant oracle, crawler parsers, zoom sync & live parity (JVM)
clj -M:run-fund-javafx         # the fund signal desk on JavaFX (--backend scicloj|r|python)
bb netledger:test              # builds zero-CGO Go netledgerd + JVM loopback & 3-scenario parity
bb run:netledger:javafx        # NetLedger Edge-Cloud domain watchdog on JavaFX (+ Go netledgerd)
```

With [babashka](https://babashka.org), `bb tasks` lists every task:

| Host | Tests + business oracles | Off-screen smoke | Interactive |
|---|---|---|---|
| JVM (JavaFX) | `bb fitness:test` · `bb quant:test` · `bb analytics:test` · `bb fund:test` · `bb netledger:test` | `bb smoke:fitness:javafx` · `bb smoke:quant:javafx` · `bb smoke:analytics:javafx` · `bb smoke:fund:javafx` · `bb smoke:netledger:javafx` | `bb run:fitness:javafx` · `bb run:quant:javafx` · `bb run:analytics:javafx` · `bb run:fund:javafx` · `bb run:netledger:javafx` |
| CLR / WPF (Windows) | `bb fitness:test:clr` · `bb quant:test:clr` · `bb analytics:test:clr` · `bb fund:test:clr` · `bb netledger:test:clr` | `bb smoke:fitness:wpf` · `bb smoke:quant:wpf` · `bb smoke:analytics:wpf` · `bb smoke:fund:wpf` · `bb smoke:netledger:wpf` | `bb run:fitness:wpf` · `bb run:quant:wpf` · `bb run:analytics:wpf` · `bb run:fund:wpf` · `bb run:netledger:wpf` |

For the opt-in frozen Flutter commands (`bb fitness:flutter`, `bb quant:flutter`, …), see
[`docs/FLUTTER_TARGET.md`](docs/FLUTTER_TARGET.md).

- `bb fitness:test` also runs the benchmark's own Python checkers (package integrity,
  fixtures, the `--observed` comparison), and `clj -M:static-check` checks every app
  under `apps/` with cloview-core's static checker.
- On Windows, `verify\run-windows-checks.ps1` runs the full verification harness (pass
  `-SkipFlutter` for JVM + CLR desktop runs) and packages the results
  ([VERIFY_ON_WINDOWS.md](VERIFY_ON_WINDOWS.md)).
- Toolchains: those of cloview-core
  ([requirements](https://github.com/echojustus/cloview-core#requirements)), plus
  Python 3.7+ for the benchmark checkers.

## Repository layout

```
cloview-examples/
├── apps/
│   ├── analytics/                 Stage 3+ polyglot analytics workbench: R / Scicloj / Python Mode B workers (javafx + wpf)
│   ├── fitness/                   the flagship app: shared .cljc app + javafx / wpf (+ frozen flutter)
│   ├── fund/                      Stage 3+ quant signal & 3-chart synced zoom desk: Scicloj / R / Python + CN/Global crawlers
│   ├── netledger/                 Stage 4A Edge-Cloud network domain ledger: zero-CGO Go Mode B daemon + JavaFX & WPF
│   └── quant/                     Mode B Java backend (cloview.bridge) + metered trial & ES256 unlock (cloview.licensing)
├── benchmarks/
│   └── fitness-baseline/          the fitness app's frozen acceptance package (docs, oracles, fixtures, tools)
├── docs/
│   ├── FITNESS_CAPABILITY_MAP.md  every benchmark capability: cloview support, status, evidence
│   ├── FLUTTER_TARGET.md          opt-in, feature-frozen Flutter targets (fitness and quant)
│   ├── NATIVE_CONTRACTS.md        the fitness app's :ui/native views
│   └── ROADMAP.md                 Stage 4A (apps/netledger) -> Stage 4B (apps/nexus) roadmap & 4-layer AI-Native standard
├── showcase/                      the community gallery: apps built with cloview elsewhere
├── verify/
│   ├── run-windows-checks.ps1     Windows harness: steps 01–05 and a results zip (-SkipFlutter for JVM+CLR)
│   └── bb/cloview/examples/       babashka tasks, built on cloview-core's verify/bb helpers
├── deps.edn  bb.edn               JVM aliases and babashka tasks (bb tasks lists them)
├── .github/workflows/             CI; it checks out cloview-core next to this repository
├── CLAUDE.md  AGENTS.md           instructions for Claude Code (developer) and operator agents
├── VERIFY_ON_WINDOWS.md
└── LICENSE                        MIT
```

## Adding an example app

1. A folder under `apps/` targeting the desktop hosts: `shared/` holds the app (state,
   events, effects, views, and their tests) in `.cljc`; `javafx/` and `wpf/` hold only
   thin entry points and optional `:ui/native` renderers (no `flutter/` folder is needed;
   `clj -M:static-check` automatically checks apps without `flutter/` on `:clj` and `:cljr`
   only).
2. Its `deps.edn` and `deps-clr.edn` files reach cloview-core with `:local/root` paths
   into `../cloview-core` (copy them from `apps/quant` or `apps/fitness`).
3. Its tests and smokes in `deps.edn`, `bb.edn` and CI. `clj -M:static-check` already
   covers every folder under `apps/`.
4. A `README.md`: what it demonstrates, how to run it, its host-specific code.
5. A row in the gallery above.

New apps are MIT like the rest of the repository, unless an app needs another licence
(see the override convention below).

## Roadmap

Stage 4 advances through a **two-phase stepping-stone progression (`Stage 4A -> Stage 4B`)**
across **JavaFX (`Clojure/JVM`)** and **WPF (`ClojureCLR`)** (MIT-licensed; full specification
in **[`docs/ROADMAP.md`](docs/ROADMAP.md)**):

- **Stage 4A — [`apps/netledger` — Local Network Flow & Plain-Text Domain Ledger Edge-Cloud Watchdog](apps/netledger)**
  (`M0 -> M4` complete & verified on JavaFX and WPF; 4-layer design suite in [`apps/netledger/docs/`](apps/netledger/docs)): pairs a
  shared `.cljc` workbench with a single-binary **Go (`1.22+`, zero-CGO) Mode B backend**.
  Validates every Stage 4 UI component (`:ui/markdown-view`, `:ui/stream-view` +
  `cloview.core.stream`, `:cloview/task-steps`, airspace-safe inline
  `:cloview/approval-banner`, `:cloview/diff-preview`) and disciplined Edge-Cloud governance
  (TUN-Clash safe `A-F` handshake/first-byte RTT capture, plain-text TSV/`groups/*.txt`
  ledger, 30-minute scheduled 3B Edge dispatcher, Host-Enforced Cloud Pre-Flight Sanity Gate,
  mandatory HITL script-patch approval, and `skills/*.md` digests) before adding database or
  vector-index complexity.
- **Stage 4B — [`apps/nexus` — Local Research & Workspace Knowledge Agent](docs/ROADMAP.md)**
  (scheduled after Stage 4A): pairs a shared `.cljc` workbench with a **ClojureCLR (`.NET 10`)
  Mode B backend**, unifying local PDF paper synthesis (OpenAlex / Crossref / arXiv citation
  graphs + watched `inbox/` auto-claiming) and local codebase auditing over one single-file
  SQLite FTS5 + embedding RRF store, async Edge SSE (`Ollama` / `llama-server`), Cloud Frontier
  escalation, `rules/*.md` & `skills/*/SKILL.md` bundles, and a 5-layer lightweight `.NET` /
  `bb` (`Babashka`) script sandbox.
- **Schedule-free, AI-Native engineering standard**: 5 self-contained capability milestones
  (`M0` -> `M4`) governed by a mandatory 4-layer documentation suite (`PRD.md`,
  `ARCHITECTURE.md`, `TECH_DESIGN.md`, `API_SPEC.md`, `CONTEXT_MAP.md`, `TEST_PLAN.md`).

## Working in this repository

Claude Code reads [`CLAUDE.md`](CLAUDE.md); operator agents that run job tickets read
[`AGENTS.md`](AGENTS.md). The development workflow, the job tickets and the decision
record are kept in cloview-core
([DEVELOPMENT_WORKFLOW.md](https://github.com/echojustus/cloview-core/blob/main/docs/DEVELOPMENT_WORKFLOW.md),
[decisions](https://github.com/echojustus/cloview-core/blob/main/docs/STAGE_2_2_DECISIONS.md)),
and so is how a Claude Code session's work becomes commits
([DELIVERY_DESIGN.md](https://github.com/echojustus/cloview-core/blob/main/docs/DELIVERY_DESIGN.md),
[COLLABORATION.md](https://github.com/echojustus/cloview-core/blob/main/docs/COLLABORATION.md)).

- **`benchmarks/fitness-baseline/` is frozen.** Its files are hash-manifested; the only
  edit since delivery is recorded in [`benchmarks/README.md`](benchmarks/README.md).
- **The licences are deliberate.** This repository is MIT; cloview-core is EPL-2.0 OR
  GPL-2.0-or-later. Do not "harmonise" them.

## License

© 2026 EchoJustus (Jiapeng Ji)

The code in this repository is licensed under the [MIT License](LICENSE). That covers
the whole repository, including the fitness app and its acceptance benchmark
(`benchmarks/fitness-baseline/`), except a directory listed under "Exceptions" below.

- **Scope.** The MIT licence covers only the example code in this repository, not
  [cloview-core], which keeps its own licence: EPL-2.0, with GPL-2.0-or-later as a
  Secondary License.
- **Compatible with both routes through cloview-core.** MIT is downward-compatible with
  either route: the examples may be combined with cloview-core under EPL-2.0 (the
  default) or under the GPL Secondary License, and MIT content is absorbed cleanly into
  either.
- **Per-directory overrides.** A single example directory may ship its own `LICENSE`
  (for example EPL-2.0 for a quasi-commercial flagship app), together with a one-line
  note under "Exceptions" below. This is how a risky example gets protected later,
  without ever licensing the whole gallery under a copyleft licence. An override covers
  what is released after it: code already published here under MIT stays available
  under MIT.

### Exceptions

None so far. Format of an entry: `` `apps/<name>/`: <licence>, see `apps/<name>/LICENSE` ``.

### Why MIT

Recorded here so the choice is not "corrected" later:

- People **copy-paste** from an examples repository; that is its only reason to exist.
  Any clause that raises the cost of copying defeats it.
- The patent-worthy assets live in cloview-core (the reconciler, the bridge's process
  management, the licensing module's tamper sealing) and are covered there by EPL-2.0's
  express patent grant and patent-retaliation clause. The examples carry little patent
  value.
- Pure GPL would be counterproductive here. It does **not** prevent someone from
  reselling a re-skinned copy (the GPL permits selling copies with source), it deters
  the enterprise developers who most need onboarding material, and GPL-2.0, unlike
  GPL-3.0, has no express patent grant.

The provenance of the fitness app's reference core is kept as forensic record, not as a
licence condition: the SHA-256 tables in [`apps/fitness/README.md`](apps/fitness/README.md)
and the benchmark's `SOURCE_MAP_PUBLIC.csv` and `MANIFEST_SHA256.csv`.

[cloview-core]: https://github.com/echojustus/cloview-core
