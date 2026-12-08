# Quant example: Mode B backend bridge and offline ES256 licensing

**Quant Desk** (`apps/quant/`) is an MIT-licensed reference application demonstrating
cloview's two opt-in desktop modules across **JavaFX, WPF and Flutter** from one shared
`.cljc` codebase:

1. **Mode B polyglot backend (`cloview.bridge`)** — a single-file, dependency-free Java
   11+ engine (`backend/java/QuantBackend.java`) spawned and supervised over JSON-RPC 2.0
   stdio (`cloview-bridge/1`), covering:
   - `:backend/call` (`"quant/compound"` and `"quant/stress-report"`),
   - `:backend/stream` with live `$/progress` updates and `$/stream` batch checkpoints
     (`"quant/monte-carlo"`),
   - `:backend/cancel` (`$/cancel` notification + immediate UI cancellation state),
   - `cloview.bridge.loopback` (`quant.core/backend-contract`) so unit tests and GUI
     smokes run over the exact same wire protocol in-process, verified against the real
     `QuantBackend.java` child process on Clojure/JVM, ClojureCLR and ClojureDart.
2. **Metered trials and offline ES256 feature unlock (`cloview.licensing`)** —
   `wrap-gated-event` around `[:pro/stress-report]` (`{:mode :trial-count :max-uses 3}`),
   HMAC-sealed trial counts persisted via `cloview.fx.storage`, `ui/trial-badge`, the
   canonical `licensing/modal` unlock dialog, offline P-256 (`ES256`) verification, and
   automatic replay of the gated action upon activation.

All monetary values travel as 64-bit integer cents and rates as integer basis points
(`1 bp = 0.01%`), so Java, Clojure/JVM, ClojureCLR and ClojureDart produce identical
outputs without floating-point drift.

## Layout and code sharing

```
apps/quant/
├── backend/
│   ├── backend-manifest.json                 cloview-bridge/1 launch spec (java QuantBackend.java)
│   └── java/QuantBackend.java                single-file Java 11+ JSON-RPC 2.0 worker (419 lines)
├── shared/
│   ├── deps.edn  deps-clr.edn
│   ├── src/quant/core.cljc                   state, events, integer formatting, licensing, view (726 lines)
│   └── test/quant/core_test.cljc             loopback + licensing + Java stdio parity tests (322 lines)
├── javafx/
│   ├── deps.edn
│   └── src/quant/javafx/{main,smoke}.clj     JavaFX entry point (53 lines) + off-screen smoke (227 lines)
├── wpf/
│   ├── deps-clr.edn
│   └── src/quant/wpf/main.cljr               WPF entry point (~60 lines) + off-screen smoke & CLR runner
└── flutter/
    ├── deps.edn
    ├── src/quant/flutter/main.cljd           Flutter entry point (65 lines)
    └── test/quant/flutter/quant_test.cljd    Flutter widget test + Dart->Java stdio parity test (211 lines)
```

Over **80%** of the GUI application code (`726` shared `.cljc` lines vs `53` JavaFX, `~60`
WPF and `65` Flutter runtime entry-point lines) lives in `shared/src/quant/core.cljc`
using canonical tags only (`:ui/native` is not needed).

## Running it

From the root of `cloview-examples` (with `../cloview-core` cloned next to it):

| Host | Unit + Java parity tests | Off-screen GUI smoke | Interactive app |
|---|---|---|---|
| JVM | `bb quant:test` | `bb smoke:quant:javafx` | `bb run:quant:javafx` |
| CLR (Windows) | `bb quant:test:clr` | `bb smoke:quant:wpf` | `bb run:quant:wpf` |
| Flutter (>= 3.35) | `bb quant:flutter` | (widget test inside) | `bb run:quant:flutter` |

Without babashka:

```bash
clj -M:quant-test --out verify/out/quant-jvm-tests.json
clj -M:smoke-quant-javafx verify/out/quant-jvm-smoke.json
clj -M:run-quant-javafx
```

```powershell
# CLR, after staging target\clr-src and building CloViewHost (bb wpf:build or run-windows-checks.ps1):
.\target\clr-host\CloViewHost.exe --src .\target\clr-src --ns quant.wpf.main --run-tests --out verify\out\quant-clr-tests.json
.\target\clr-host\CloViewHost.exe --src .\target\clr-src --ns quant.wpf.main --headless-smoke --out verify\out\quant-clr-wpf-smoke.json
.\target\clr-host\CloViewHost.exe --src .\target\clr-src --ns quant.wpf.main
```

## Trying the Pro unlock

The **Multi-Regime Stress Test Report (Pro)** card allows **3 free trial runs** before
opening the unlock modal. To test offline ES256 activation in the interactive app, click
**Fill Demo Key** in the header (or paste the unbound demo token below into the unlock
dialog) and click **Unlock**:

```
CLV1.eyJhbGciOiJFUzI1NiIsImZlYXR1cmVzIjpbIioiXSwiaWQiOiJMLURFTU8tMDAwMSIsImlzc3VlZCI6IjIwMjYtMTAtMjUiLCJraWQiOiJkZW1vLTEiLCJsaWNlbnNlZSI6IkRlbW8gUXVhbnQgRGVzayIsInByb2R1Y3QiOiJxdWFudC1kZXNrIiwidiI6MX0.ZFQecPgp1oSO3lpgNnlB8s34-q1xBCKrt0xNMc2pZ4zhqz5AQvuoFDLuqNWG74OpN5MSkEUMOXZHiuVflWwxLQ
```

Only the public P-256 verification key (`"demo-1"`) is embedded in `quant.core`; in your
own application, generate a fresh keypair outside the repository with `cloview-core`'s
`clojure -M:license keygen` tool and keep `.private.edn` out of version control.
