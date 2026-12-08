# Polyglot Analytics Workbench (`apps/analytics`)

Flagship Stage 3+ **Mode B** desktop application demonstrating one shared `.cljc` UI
(`analytics.core`) rendered natively on **JavaFX (Clojure/JVM)** and **WPF (ClojureCLR)**
while switching live between three decoupled visualization workers over
`cloview-bridge/1` JSON-RPC 2.0 (`stdin` / `stdout`):

| Backend ID | Implementation | Tier 1 (`plot/render`) | Tier 2 (`widget/render`) |
|---|---|---|---|
| `:r` (default) | `cloview-core` `backend.R` + [`backend/r/plots.R`](backend/r/plots.R) | `ggplot2` + `ragg` 2x PNG + automatic `coordmap` | `plotly::plot_ly` (or `ggiraph::girafe`) HTML bundle + injected `window.cloview` bridge |
| `:scicloj` | [`backend/scicloj/`](backend/scicloj) (`org.scicloj/kindly` `4-beta13` + headless Java2D) | Kindly `kind/vega-lite` model + 2x `BufferedImage`/`Graphics2D` PNG + logical-pixel `coordmap` | Self-contained offline interactive SVG/JS HTML widget + embedded Kindly Vega-Lite specification |
| `:python` | [`backend/python/backend.py`](backend/python/backend.py) (zero-`pip` Python 3 stdlib) | Pure-Python 2x `bytearray` rasterizer + built-in 5x7 ASCII font + `zlib`/`struct` PNG + `coordmap` | Self-contained offline interactive SVG/JS HTML widget |

## Key Capabilities Demonstrated

1. **Single-process polyglot discipline**: all three manifests declare `"start": "on-demand"`.
   Only the selected engine launches on startup, and clicking **R**, **Scicloj**, or
   **Python** in the header bar dispatches `{:backend/stop {:backend prev-id}}` so at most
   one visualization worker subprocess runs at any moment.
2. **Tier 1 native 60-120 fps interactive plot canvas (`:ui/interactive-plot`)**:
   drag-brushing or clicking bars on `cohort_bars` highlights matched bars locally at
   display refresh rate, dynamically updates the four KPI `stat-card`s (`Active Cohorts`,
   `Filtered Total`, `Cohort Mean`, `Trend Growth`), and immediately re-requests the linked
   `trend_fit` longitudinal trajectory and ordinary least-squares regression line.
3. **Tier 2 bidirectional WebView widget island (`:ui/webview` + `window.cloview`)**:
   selecting or box-brushing bars inside the rendered HTML widget dispatches
   `window.cloview.postMessage(...)` back into the Clojure store (`:analytics/on-widget-message`),
   updating the same four native KPI cards, while **Clear Selection** pushes
   `:bridge-data {:clear_selection true :seq n}` into `window.cloview.onHostData`.
4. **Universal desktop design systems & Stage 3+ controls**: live switching across
   `:fluent`, `:gnome`, and `:modern` palettes in both Light and Dark modes
   (`cloview.core.theme`, `cloview.core.components`), alongside `:ui/slider`,
   `:ui/progress`, `:ui/divider`, `:ui/split-view`, and `:ui/tabs`.

## Running the Workbench

From the `cloview-examples` repository root:

```bash
# JavaFX (Clojure/JVM)
bb run:analytics:javafx                       # defaults to --backend r
bb run:analytics:javafx --backend scicloj     # start with Scicloj Kindly + Java2D
bb run:analytics:javafx --backend python      # start with zero-pip Python 3 stdlib

# WPF (ClojureCLR on Windows)
bb run:analytics:wpf                          # defaults to --backend r
bb run:analytics:wpf --backend scicloj
bb run:analytics:wpf --backend python
```

You can also select the startup backend via the `CLOVIEW_BACKEND` environment variable
(`r`, `scicloj`, or `python`) or directly with `clj`:

```bash
clj -M:run-analytics-javafx --backend python
```

## Running Tests & Off-Screen GUI Smokes

```bash
# JVM unit tests + live 3-backend (R, Scicloj, Python) subprocess parity
bb analytics:test
# or: clj -M:analytics-test

# Off-screen JavaFX smoke (Tier 1 Canvas brush + Tier 2 WebView JS round-trip)
bb smoke:analytics:javafx

# ClojureCLR unit tests + live 3-backend subprocess parity (Windows)
bb analytics:test:clr

# Off-screen WPF smoke (Windows)
bb smoke:analytics:wpf
```

## Directory Layout

```
apps/analytics/
├── backend/
│   ├── r/plots.R                                    ggplot2 plots + plotly/ggiraph htmlwidget
│   ├── scicloj/deps.edn                             Scicloj Kindly 4-beta13 worker deps
│   ├── scicloj/src/analytics/scicloj_backend.clj    Kindly Vega-Lite + Java2D PNG + offline HTML
│   └── python/backend.py                            Zero-pip Python 3 stdlib PNG + offline HTML
├── shared/
│   ├── deps.edn
│   ├── src/analytics/core.cljc                      Shared state, manifests, events, KPIs, views
│   └── test/analytics/core_test.cljc                Loopback + live 3-backend subprocess parity
├── javafx/
│   ├── deps.edn
│   └── src/analytics/javafx/{main,smoke}.clj        Thin JavaFX entry point & off-screen smoke
└── wpf/
    ├── deps-clr.edn
    └── src/analytics/wpf/main.cljr                  Thin WPF entry point, smoke & CLR test runner
```
