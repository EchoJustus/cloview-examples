# Fund Signal & Multi-Chart Sync Desk (`apps/fund`)

Institutional **Stage 3+ Mode B** desktop quantitative fund and ETF terminal written once
in shared `.cljc` (`fund.core`, `fund.quant`, `fund.crawler`) and rendered natively on
**JavaFX (Clojure/JVM)** and **WPF (ClojureCLR)** while switching live between three
decoupled quantitative & visualization workers over `cloview-bridge/1` JSON-RPC 2.0
(`stdin` / `stdout`):

| Backend ID | Implementation | Quantitative & Crawler RPCs | Tier 1 (`plot/render`) | Tier 2 (`widget/render`) |
|---|---|---|---|---|
| `:scicloj` (default) | [`backend/scicloj/`](backend/scicloj) (`org.scicloj/kindly` `4-beta13` + Java2D + `java.net.http.HttpClient`) | `fund/analyze`, `fund/fetch`, `fund/import-csv`, `fund/export-csv` | Kindly `kind/vega-lite` `vconcat` model + 2x `Graphics2D` PNGs + aligned `[68, W-20]` epoch-day `date` `coordmap` | Offline 3-row (`55% / 22% / 23%`) shared-X SVG/JS widget + embedded Kindly Vega-Lite spec |
| `:r` | [`backend/r/backend.R`](backend/r/backend.R) (`jsonlite`, `ragg`/`png`, `grid`, `curl`) | `fund/analyze`, `fund/fetch`, `fund/import-csv`, `fund/export-csv` | 2x `ragg` + R `grid` PNGs + aligned `[68, W-20]` epoch-day `date` `coordmap` | Offline 3-row (`55% / 22% / 23%`) shared-X SVG/JS widget |
| `:python` | [`backend/python/backend.py`](backend/python/backend.py) (zero-`pip` Python 3 stdlib) | `fund/analyze`, `fund/fetch`, `fund/import-csv`, `fund/export-csv` | Pure-Python 2x `bytearray` rasterizer + 5x7 ASCII font + `zlib`/`struct` PNGs + aligned `date` `coordmap` | Offline 3-row (`55% / 22% / 23%`) shared-X SVG/JS widget |

## Key Capabilities Demonstrated

1. **Zero-lookahead 8-step quantitative signal pipeline** (verified bit-for-bit across
   Scicloj, R, and Python):
   - Daily return `ret[i] = nav[i] / nav[i-1] - 1` and rolling `W`-day compounded return
     `cumW`.
   - Expanding historical percentile `p[i]` computed strictly over past valid `cumW`
     observations (`zero future lookahead`).
   - Unadjusted exponential moving averages `EMA_S` (`20`) and `EMA_L` (`60`) plus rolling
     `W`-day annualized sample volatility (`ddof = 1`, `* sqrt(252)`) gated by
     `vol_thresh = VOL_MULT * median(vol)`.
   - `M_CONFIRM` (`4`) consecutive-day regime confirmation and `HOLD_MIN` (`9`) minimum
     holding period lock producing `"低位"` (`LOW`), `"高位"` (`HIGH`), or `"等待"` (`WAIT`).
2. **3-chart synchronized X-axis date-range zooming (Tier 1 + Tier 2)**:
   - **Tier 1 (`:ui/interactive-plot`)**: three vertically stacked native charts
     (`fund_nav`, `fund_pct`, `fund_vol`) share exact horizontal margins
     (`left = 68 px, right = 20 px`) and integer epoch-day `date` `coordmap` axes so
     `cloview.core.plot/days->iso-date` renders live `"2026-01-01 .. 2026-06-30"` drag
     badges at 60-120 fps. Releasing a horizontal brush on **any** of the three charts
     immediately zooms **all three** charts' X-axes to that date window (slicing strictly
     after full-history indicator calculation), recomputes window KPIs, and pushes
     `:bridge-data` to Tier 2.
   - **Tier 2 (`:ui/webview` + `window.cloview`)**: `fund_3panel` renders a 3-row
     shared-X interactive chart (`55% / 22% / 23%`) with a unified full-height vertical
     spike crosshair (`setVLine`) and multi-metric hover readout across all three rows,
     plus bidirectional X-interval drag-zoom synchronization with the Clojure store.
   - Also supports quick presets (`1M`, `3M`, `6M`, `YTD`, `1Y`), `Zoom Back` history
     stack, `All (Reset)`, explicit `Start / End` ISO date inputs, and one-click
     `Focus +/- 45d Window` buttons from the Signal Ledger tab.
3. **Domestic (CN) & International (Global) live crawlers + CSV desk**:
   - **CN sources**: Eastmoney `pingzhongdata/{code}.js` (UTC+8 Beijing trading date +
     official fund name), Eastmoney `f10/lsjz` JSONP paged range history, DayFund
     pipe-delimited NAV with automatic Eastmoney fallback, and Tiantian `1234567`
     `jsonpgz(...)` intraday estimate (`gsz` / `gztime`, gracefully ignoring HTML 404).
   - **Global sources**: Yahoo Finance v8 Chart API (`query1` with automatic `query2`
     fallback, exchange `gmtoffset` date alignment for US mutual funds/ETFs `VFIAX`/`SPY`,
     UK UCITS `VWRA.L`, HK `2800.HK`) and Stooq daily CSV fallback.
   - **Incremental sync & CSV import/export**: `next-date-from-csv` preserves
     `yyyy/MM/dd` vs `yyyy-MM-dd`; flexible CSV import accepts `date,nav`, `FSRQ,DWJZ`,
     or `Date,Close`; UTF-8 CSV export writes either 2-column `nav` or the full 12-column
     `date,nav,ret,cumW,p,ema_s,ema_l,vol,raw_sig,low_run,high_run,signal_final` table.
   - **Immutable bundled datasets**: three 520-trading-day offline CSVs (`110011.csv`,
     `510300.csv`, `VFIAX.csv`) under `data/` are seeded into `${dataDir}/funds/` on
     launch so crawls and imports never mutate git-tracked files.

## Running the Desk

From the `cloview-examples` repository root:

```bash
# JavaFX (Clojure/JVM)
bb run:fund:javafx                       # defaults to --backend scicloj
bb run:fund:javafx --backend r           # start with R engine
bb run:fund:javafx --backend python      # start with zero-pip Python 3 engine

# WPF (ClojureCLR on Windows)
bb run:fund:wpf                          # defaults to --backend scicloj
bb run:fund:wpf --backend r
bb run:fund:wpf --backend python
```

You can also select the startup backend via `CLOVIEW_BACKEND=scicloj|r|python` or run
directly with `clj`:

```bash
clj -M:run-fund-javafx --backend python
```

## Running Tests & Off-Screen GUI Smokes

```bash
# JVM: quant oracle, crawler wire parsers, multi-chart zoom sync & live Scicloj/R/Python parity
bb fund:test
# or: clj -M:fund-test

# Off-screen JavaFX smoke (5 KPIs, 3-chart synced zoom, engine/fund/theme switches, WebView)
bb smoke:fund:javafx

# ClojureCLR unit tests + live 3-backend subprocess parity (Windows)
bb fund:test:clr

# Off-screen WPF smoke (Windows)
bb smoke:fund:wpf
```

## Directory Layout

```
apps/fund/
|-- data/
|   `-- {110011,510300,VFIAX}.csv                Bundled 520-day deterministic sample CSVs
|-- backend/
|   |-- scicloj/deps.edn                         Scicloj Kindly 4-beta13 worker deps
|   |-- scicloj/src/fund/scicloj_backend.clj     Kindly Vega-Lite + Java2D + HttpClient crawler
|   |-- r/backend.R                              R quant + ragg/grid + curl crawler + 3-panel HTML
|   `-- python/backend.py                        Zero-pip Python 3 stdlib quant + raster + crawler
|-- shared/
|   |-- deps.edn
|   |-- src/fund/{quant,crawler,core}.cljc       Pure quant pipeline, wire parsers, state & views
|   `-- test/fund/core_test.cljc                 Tests 1-4 (JVM & ClojureCLR)
|-- javafx/
|   |-- deps.edn
|   `-- src/fund/javafx/{main,smoke}.clj         Thin JavaFX entry point & off-screen smoke
`-- wpf/
    |-- deps-clr.edn
    `-- src/fund/wpf/main.cljr                   Thin WPF entry point, smoke & CLR test runner
```
