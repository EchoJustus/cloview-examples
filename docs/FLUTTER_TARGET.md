# Flutter (ClojureDart) targets in cloview-examples: opt-in, feature-frozen baseline

Both V1 reference applications in this repository — **[Fitness](../apps/fitness)** and
**[Quant](../apps/quant)** — include working, verified Flutter (ClojureDart) targets under
`apps/fitness/flutter/` and `apps/quant/flutter/`.

Starting in Stage 3, **JavaFX (Clojure/JVM)** and **WPF (ClojureCLR)** are cloview's
active primary desktop targets, while ClojureDart / Flutter support is preserved on `main`
as an **opt-in, feature-frozen baseline**. For the full framework-side reference,
requirements and decision record (item 108), see `cloview-core`'s
[`docs/FLUTTER_TARGET.md`](https://github.com/echojustus/cloview-core/blob/main/docs/FLUTTER_TARGET.md)
(`../cloview-core/docs/FLUTTER_TARGET.md` in a side-by-side checkout).

## 1. Why early Flutter work concludes here

Early ClojureDart / Flutter parity reached full green verification across `fitness` (47
Dart tests + 37/37 frozen business oracles) and `quant` (widget test + Dart-to-Java
JSON-RPC 2.0 child-process parity). Further feature work focuses on JVM (JavaFX) and CLR
(WPF) because:

- **Language and macro host-pass divergence:** ClojureDart evaluates `.cljc` macros on a
  JVM host pass with `#{:cljd :cljd/clj-host :clj}` active simultaneously (requiring
  `:cljd` first in reader conditionals), ignores top-level side effects, equates `2` and
  `2.0`, and represents characters as 1-character strings.
- **Standard-library coverage:** ClojureDart (`cljd.*`) omits common JVM/CLR utilities
  (`format`, `slurp`, `spit`, `locking`, `with-redefs`, etc.), constraining shared `.cljc`
  application and test code.
- **Toolchain and AOT transpilation workflow:** Flutter requires Dart transpilation
  (`clj -M:cljd compile`), a generated Flutter project scaffold, explicit `flutter pub add`
  steps, Windows Developer Mode for plugin symlinks and Visual Studio C++ desktop
  workloads — markedly different from the direct JVM and CLR desktop loop.

## 2. Policy for existing and new example apps

- **`apps/fitness/flutter/` and `apps/quant/flutter/` stay intact and green on `main`.**
  Unless needed to fix a regression in the frozen V1 baseline, no new Flutter features or
  capabilities will be added.
- **New example applications target JavaFX and WPF only.** A new app under `apps/<name>/`
  contains `shared/`, `javafx/` and `wpf/` (plus optional `backend/`), without a
  `flutter/` folder.
- **Automatic `static-check` scoping:** `clojure -M:static-check` continues to run `:cljd`,
  `:cljd-host-pass` and `:cljd-coverage` on every app under `apps/` that carries a
  `flutter/` directory (`fitness` and `quant`), and automatically exempts desktop-only
  apps that omit `flutter/` so they can use `#?(:clj ... :cljr ...)` and full JVM/CLR
  standard libraries.

## 3. Prerequisites

- Side-by-side `../cloview-core` checkout (`README.md`, "Getting started").
- **Flutter SDK >= 3.35** (`3.47.x` stable recommended) and `git` on `PATH` for the pinned
  **ClojureDart `0.9.20261002`** dependency.
- On Windows, **Windows Developer Mode** (`start ms-settings:developers`) for plugin
  symlinks and Visual Studio 2022 (*Desktop development with C++*) when launching
  interactive desktop windows (`bb run:fitness:flutter`, `bb run:quant:flutter`). Widget
  and unit tests (`bb fitness:flutter`, `bb quant:flutter`) run without plugin symlinks or
  Visual Studio.

## 4. Running the frozen Flutter targets

From the `cloview-examples` root (with [babashka](https://babashka.org)):

| Task | What it runs |
|---|---|
| `bb flutter:check` | Verify Flutter >= 3.35 is on `PATH` |
| `bb fitness:flutter` | Stage `target/flutter-fitness`, run its widget test, shared unit tests and 37 DOM-001 business oracles on Dart, then run `check_fixtures.py --observed` |
| `bb run:fitness:flutter` | Launch Fitness on Flutter with hot reload (default `-d windows`; pass `-d <device>` for other targets) |
| `bb quant:flutter` | Stage `target/flutter-quant`, run its widget test, shared tests and Dart-to-Java `QuantBackend.java` parity test |
| `bb run:quant:flutter` | Launch Quant Desk on Flutter with hot reload (default `-d windows`) |
| `bb diag:flutter [fitness\|quant]` | Recompile `target/flutter-<app>` printing the full exception cause chain |

### Windows verification harness

`verify\run-windows-checks.ps1` runs the Dart / Flutter step as step 04. Pass
`-SkipFlutter` when running JVM (JavaFX) and CLR (WPF) desktop verification only:

```powershell
powershell -ExecutionPolicy Bypass -File .\verify\run-windows-checks.ps1 -SkipFlutter
# or with babashka:
bb verify -SkipFlutter
```
