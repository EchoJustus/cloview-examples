(ns fund.core
  "Fund Signal & Multi-Chart Sync Desk — institutional quantitative fund/ETF desktop
  terminal shared across JavaFX (Clojure/JVM) and WPF (ClojureCLR).

  Demonstrates:
    - Live switching between three Mode B quantitative & chart workers over `cloview-bridge/1`
      (`:scicloj` [default], `:r`, `:python`) with single-process discipline (`:backend/stop`).
    - Exact 8-step zero-lookahead signal pipeline (`cumW` expanding historical percentile `p`,
      `EMA_S` / `EMA_L`, rolling `W`-day annualized volatility `vol_thresh`, `M_CONFIRM`
      consecutive confirmation, and `HOLD_MIN` minimum holding lock).
    - Synchronized X-axis date-range zooming across 3 stacked Tier 1 `:ui/interactive-plot`
      charts (`fund_nav`, `fund_pct`, `fund_vol` with aligned `left = 68 px, right = 20 px`
      margins and `date` epoch-day coordmaps) and a Tier 2 3-panel shared-X WebView widget
      (`fund_3panel` with unified vertical spike crosshair and bidirectional `window.cloview`).
    - Live domestic (CN Eastmoney `pingzhongdata`/`lsjz`, DayFund, `1234567` `fundgz`) &
      international (Yahoo Finance v8, Stooq) historical + incremental crawlers and
      2-column / 12-column UTF-8 CSV import & export."
  (:require [clojure.string :as str]
            [cloview.bridge.manifest :as manifest]
            [cloview.bridge.plot :as plot]
            [cloview.core.components :as comps]
            [cloview.core.memo :as memo]
            [cloview.core.plot :as cplot]
            [cloview.core.store :as st]
            [cloview.core.text :as text]
            [cloview.core.theme :as theme]
            [fund.crawler :as crawler]
            [fund.quant :as quant]))

;; ---------------------------------------------------------------------------
;; Backend catalog, CLI/env parsing & on-demand manifests (:scicloj default!)

(def backend-order
  [:scicloj :r :python])

(def backend-catalog
  {:scicloj {:id :scicloj
             :label "Scicloj"
             :badge "Engine: Scicloj"
             :detail "Scicloj Kindly Vega-Lite + Java2D"}
   :r       {:id :r
             :label "R"
             :badge "Engine: R"
             :detail "R Quant + ragg/grid + Shared-X SVG"}
   :python  {:id :python
             :label "Python"
             :badge "Engine: Python"
             :detail "Python 3 Stdlib Quant + Raster + SVG"}})

(defn parse-backend
  "Normalize a backend identifier (`:scicloj`, `:r`, `:python`, or string name) to one of
  `#{:scicloj :r :python}`, defaulting to `:scicloj` when nil or unrecognized."
  [x]
  (let [s (when (some? x)
            (text/ascii-lower (str/trim (if (keyword? x) (name x) (str x)))))]
    (case s
      "scicloj" :scicloj
      "r" :r
      ("python" "py") :python
      :scicloj)))

(defn resolve-startup-backend
  "Determine startup backend from CLI args (`--backend <id>` or `--backend=<id>`),
  falling back to `env-backend` (`CLOVIEW_BACKEND`), falling back to `:scicloj`."
  [args env-backend]
  (let [cli-val (loop [xs (seq args)]
                  (when-some [[a & more] xs]
                    (let [s (str a)]
                      (cond
                        (and (= "--backend" s) (seq more))
                        (first more)

                        (str/starts-with? s "--backend=")
                        (subs s (count "--backend="))

                        :else
                        (recur more)))))]
    (parse-backend (or (not-empty (str/trim (str (or cli-val ""))))
                       (not-empty (str/trim (str (or env-backend ""))))
                       "scicloj"))))

(defn make-manifests
  "Build the three `on-demand` Mode B manifests (`:scicloj`, `:r`, `:python`).
  Optional command overrides for test harnesses: `:clojure-cmd`, `:rscript`,
  `:backend-r-script`, `:python-win-cmd`, `:python-default-cmd`, `:workspace-dir`."
  ([] (make-manifests {}))
  ([{:keys [clojure-cmd rscript backend-r-script python-win-cmd python-default-cmd workspace-dir]}]
   (let [ws-dir (or workspace-dir "${dataDir}/funds")
         r-bin (or rscript "Rscript")
         r-script (or backend-r-script "${appDir}/backend/r/backend.R")]
     [(manifest/normalize
       {:manifest_version 1
        :id "scicloj"
        :name "Scicloj Fund Signal Engine"
        :protocol "cloview-bridge/1"
        :command {:default (or clojure-cmd ["clojure" "-M:run"])}
        :cwd "${appDir}/backend/scicloj"
        :env {"CLOVIEW_FUND_APP_DIR" "${appDir}"
              "CLOVIEW_FUND_WORKSPACE_DIR" ws-dir
              "CLOVIEW_FUND_OUT_DIR" "${tempDir}/cloview-fund-scicloj"}
        :start "on-demand"
        :startup_timeout_ms 45000
        :request_timeout_ms 120000})
      (manifest/normalize
       {:manifest_version 1
        :id "r"
        :name "R Fund Signal Engine"
        :protocol "cloview-bridge/1"
        :command {:default [r-bin "--vanilla" r-script]}
        :cwd "${appDir}/backend/r"
        :env {"CLOVIEW_FUND_APP_DIR" "${appDir}"
              "CLOVIEW_FUND_WORKSPACE_DIR" ws-dir
              "CLOVIEW_FUND_OUT_DIR" "${tempDir}/cloview-fund-r"}
        :start "on-demand"
        :startup_timeout_ms 30000
        :request_timeout_ms 120000})
      (manifest/normalize
       {:manifest_version 1
        :id "python"
        :name "Python Fund Signal Engine"
        :protocol "cloview-bridge/1"
        :command {:windows (or python-win-cmd
                               ["python" "-u" "-X" "utf8" "${appDir}/backend/python/backend.py"])
                  :default (or python-default-cmd
                               ["python3" "-u" "-X" "utf8" "${appDir}/backend/python/backend.py"])}
        :env {"CLOVIEW_FUND_APP_DIR" "${appDir}"
              "CLOVIEW_FUND_WORKSPACE_DIR" ws-dir
              "CLOVIEW_FUND_OUT_DIR" "${tempDir}/cloview-fund-python"}
        :start "on-demand"
        :startup_timeout_ms 20000
        :request_timeout_ms 90000})])))

;; ---------------------------------------------------------------------------
;; Default watchlist, fetch sources & chart sizing constants

(def default-watchlist
  [{:code "110011" :name "110011 · CN Quality Growth Hybrid"}
   {:code "510300" :name "510300 · CSI 300 Index ETF"}
   {:code "VFIAX"  :name "VFIAX · Vanguard 500 Index Admiral (USD)"}])

(def fetch-source-options
  [{:value "auto"         :label "Auto (CN 6-Digit / Global Ticker)"}
   {:value "cn-eastmoney" :label "CN Eastmoney (pingzhongdata + lsjz)"}
   {:value "cn-dayfund"   :label "CN DayFund (Pipe NAV + Fallback)"}
   {:value "global-yahoo" :label "Global Yahoo Finance v8 (ETF/Fund)"}
   {:value "global-stooq" :label "Global Stooq Daily CSV (+ Fallback)"}])

(def nav-plot-size {:width 780 :height 245})
(def pct-plot-size {:width 780 :height 145})
(def vol-plot-size {:width 780 :height 145})
(def widget-3panel-size {:width 920 :height 560})

(defn active-fund-name [db]
  (let [code (:fund-code db "110011")]
    (or (some (fn [item] (when (= code (:code item)) (:name item)))
              (:watchlist db default-watchlist))
        code)))

;; ---------------------------------------------------------------------------
;; RPC & Plot/Widget render specification builders

(defn- strategy-rpc-params [db]
  (let [p (quant/normalize-params (:params db))
        est-v (quant/parse-double-safe (:estimate-nav-input db))]
    (cond-> {:fund_code (:fund-code db "110011")
             :fund_name (active-fund-name db)
             :zoom_start (or (:zoom-start db) "")
             :zoom_end (or (:zoom-end db) "")
             :w (:w p)
             :ema_s (:ema_s p)
             :ema_l (:ema_l p)
             :q_low (:q_low p)
             :q_high (:q_high p)
             :vol_mult (:vol_mult p)
             :m_confirm (:m_confirm p)
             :hold_min (:hold_min p)
             :append_estimate (boolean (and (:fetch-intraday? db) est-v (pos? est-v)))}
      (and est-v (pos? est-v)) (assoc :estimate_nav est-v)
      (seq (:workspace-dir db)) (assoc :workspace_dir (:workspace-dir db)))))

(defn- chart-theme-options [db]
  (let [p (theme/palette (:design db :modern) (:theme-mode db :light))]
    {:theme (name (:theme-mode db :light))
     :accent (:accent p)
     :bg (:bg-surface p)
     :fg (:text-primary p)
     :muted (:text-secondary p)
     :grid (:border-subtle p)
     :border (:border-strong p)}))

(defn- plot-options [db]
  (merge (strategy-rpc-params db)
         (chart-theme-options db)))

(defn nav-plot-spec [db]
  {:id :nav-plot
   :backend (:active-backend db :scicloj)
   :plot "fund_nav"
   :data {}
   :options (plot-options db)
   :width (:width nav-plot-size)
   :height (:height nav-plot-size)
   :scale 2
   :format "png"})

(defn pct-plot-spec [db]
  {:id :pct-plot
   :backend (:active-backend db :scicloj)
   :plot "fund_pct"
   :data {}
   :options (plot-options db)
   :width (:width pct-plot-size)
   :height (:height pct-plot-size)
   :scale 2
   :format "png"})

(defn vol-plot-spec [db]
  {:id :vol-plot
   :backend (:active-backend db :scicloj)
   :plot "fund_vol"
   :data {}
   :options (plot-options db)
   :width (:width vol-plot-size)
   :height (:height vol-plot-size)
   :scale 2
   :format "png"})

(defn widget-3panel-spec [db]
  {:id :fund-3panel
   :backend (:active-backend db :scicloj)
   :widget "fund_3panel"
   :data {}
   :options (plot-options db)
   :background (:bg-surface (theme/palette (:design db :modern) (:theme-mode db :light)))
   :width (:width widget-3panel-size)
   :height (:height widget-3panel-size)})

(defn- analyze-call-spec [db]
  {:backend (:active-backend db :scicloj)
   :method "fund/analyze"
   :params (strategy-rpc-params db)
   :on-success [:fund/analyze-done]
   :on-failure [:fund/rpc-failed "Analyze"]})

(defn- synced-tier1-plots-vec [db]
  [(nav-plot-spec db)
   (pct-plot-spec db)
   (vol-plot-spec db)])

(defn- reset-inflight-slots [db]
  (let [relax (fn [slot-map k]
                (reduce-kv (fn [m id slot]
                             (assoc m id (assoc slot
                                                :status (if (some? (get slot k)) :ready nil)
                                                :pending nil
                                                :error nil)))
                           {}
                           slot-map))]
    (cond-> db
      (map? (:cloview/plots db)) (update :cloview/plots relax :image)
      (map? (:cloview/widgets db)) (update :cloview/widgets relax :widget))))

(defn- full-refresh-fx [db]
  {:backend/call (analyze-call-spec db)
   :plot/render (synced-tier1-plots-vec db)
   :widget/render (widget-3panel-spec db)})

(defn- zoom-only-refresh-fx [db]
  {:backend/call (analyze-call-spec db)
   :plot/render (synced-tier1-plots-vec db)})

;; ---------------------------------------------------------------------------
;; Deterministic pure-.cljc Loopback Contract (for unit tests & GUI smokes)

(defn- build-synthetic-loopback-series [base-nav step-scale]
  (let [start-day (long (cplot/iso-date->days "2024-06-03"))]
    (loop [i 0
           day start-day
           wk-seen 0
           nav (double base-nav)
           acc []]
      (if (>= i 520)
        acc
        (let [;; Skip weekends and periodic market holidays so 520 days reach late Aug 2026
              wd (mod (+ day 3) 7)]
          (cond
            (>= wd 5)
            (recur i (inc day) wk-seen nav acc)

            (and (pos? wk-seen) (zero? (mod wk-seen 9)))
            (recur i (inc day) (inc wk-seen) nav acc)

            :else
            (let [r (cond
                      (<= i 80) (* 0.006 step-scale (if (even? i) 1.15 -1.0))
                      (<= i 135) (* 0.0045 step-scale)
                      (<= i 168) (* -0.0036 step-scale)
                      (<= i 220) (* -0.0062 step-scale (if (zero? (mod i 3)) -0.4 1.3))
                      (<= i 260) (* 0.0050 step-scale)
                      (<= i 364) (* 0.0042 step-scale (if (zero? (mod i 4)) -0.7 1.0))
                      (<= i 402) (* -0.0042 step-scale)
                      (<= i 438) (* -0.0080 step-scale)
                      (<= i 478) (* 0.0056 step-scale)
                      (<= i 490) (* 0.0180 step-scale)
                      :else (* -0.0048 step-scale))
                  next-nav (if (zero? i) nav (* nav (+ 1.0 r)))]
              (recur (inc i)
                     (inc day)
                     (inc wk-seen)
                     next-nav
                     (conj acc {:date (cplot/days->iso-date day)
                                :nav (/ (double (quant/round-long (* next-nav 10000.0))) 10000.0)})))))))))

(def ^:private default-loopback-datasets
  (delay
    {"110011" (build-synthetic-loopback-series 1.3850 1.00)
     "510300" (build-synthetic-loopback-series 3.6420 0.85)
     "VFIAX"  (build-synthetic-loopback-series 502.40 0.78)}))

(defn- loopback-date-coordmap [sliced-rows plot-name vol-thresh width height]
  (let [left 68.0
        right (- (double width) 20.0)
        top 26.0
        bottom (- (double height) 26.0)
        days (mapv #(long (cplot/iso-date->days (:date %))) sliced-rows)
        d0 (if (seq days) (first days) 20454)
        d1 (if (seq days) (peek days) 20634)
        [x0 x1] (if (= d0 d1) [(- (double d0) 0.5) (+ (double d1) 0.5)] [(double d0) (double d1)])
        y-fn (case plot-name
               "fund_nav" :nav
               "fund_pct" :p
               "fund_vol" :vol)
        ys (keep y-fn sliced-rows)
        [y0 y1] (case plot-name
                  "fund_pct" [0.0 1.0]
                  "fund_vol" [0.0 (max 0.05 (* 1.1 (reduce max (double vol-thresh) ys)))]
                  (if (seq ys)
                    [(* 0.95 (double (reduce min ys))) (* 1.05 (double (reduce max ys)))]
                    [0.0 2.0]))
        map-x (fn [xv] (if (<= (- x1 x0) 1.0e-9)
                         left
                         (+ left (* (/ (- (double xv) x0) (- x1 x0)) (- right left)))))
        map-y (fn [yv] (if (<= (- y1 y0) 1.0e-9)
                         bottom
                         (- bottom (* (/ (- (double yv) y0) (- y1 y0)) (- bottom top)))))
        x-ticks (if (seq sliced-rows)
                  [{:pos d0 :label (:date (first sliced-rows))}
                   {:pos d1 :label (:date (peek sliced-rows))}]
                  [])
        items (into []
                    (keep-indexed
                     (fn [idx r]
                       (let [yv (y-fn r)]
                         (when (quant/finite-num? yv)
                           (let [xd (nth days idx)]
                             {:index (inc idx)
                              :kind "point"
                              :x xd
                              :y (double yv)
                              :px (map-x xd)
                              :py (map-y yv)
                              :label (:date r)})))))
                    sliced-rows)]
    {:width (long width)
     :height (long height)
     :panels [{:panel 1
               :bbox {:left left :right right :top top :bottom bottom}
               :domain {:x [x0 x1] :y [y0 y1]}
               :axes {:x {:kind "date" :ticks x-ticks}
                      :y {:kind "continuous"
                          :ticks [{:pos y0 :label (quant/format-fixed-pad y0 2)}
                                  {:pos y1 :label (quant/format-fixed-pad y1 2)}]}}
               :items items}]}))

(defn make-loopback-contract
  "Pure .cljc loopback handler implementing `fund/analyze`, `fund/fetch`, `fund/import-csv`,
  `fund/export-csv`, `plot/list`, `widget/list`, `plot/render`, and `widget/render` for
  deterministic unit tests and off-screen JavaFX/WPF GUI smokes."
  ([] (make-loopback-contract {}))
  ([{:keys [png-path html-path datasets on-call]}]
   (let [p-path (or png-path "/tmp/fund-loopback.png")
         w-path (or html-path "/tmp/fund-loopback.html")
         state (atom {:datasets (merge @default-loopback-datasets (or datasets {}))
                      :watchlist default-watchlist})]
     (fn [{:keys [method params]} {:keys [respond! fail!]}]
       (when on-call (on-call method params))
       (case method
         "plot/list"
         (respond! ["fund_nav" "fund_pct" "fund_vol"])

         "widget/list"
         (respond! ["fund_3panel"])

         "fund/analyze"
         (let [code (or (not-empty (str/trim (str (or (:fund_code params) "")))) "110011")
               rows (get-in @state [:datasets code] (get @default-loopback-datasets "110011"))
               wl (:watchlist @state)
               fname (or (:fund_name params)
                         (some #(when (= code (:code %)) (:name %)) wl)
                         code)
               summary (quant/analyze-series rows (assoc params :fund_code code :fund_name fname))]
           (respond! (assoc summary :watchlist wl)))

         "fund/fetch"
         (let [code (str/trim (str (or (:code params) (:fund_code params) "")))]
           (if (str/blank? code)
             (fail! -32602 "fund/fetch requires code")
             (let [existing (get-in @state [:datasets code] [])
                   seed (if (seq existing)
                          existing
                          (build-synthetic-loopback-series 2.1500 0.90))
                   last-d (if (seq seed) (:date (peek seed)) "2026-08-31")
                   next-d (or (quant/offset-iso-date last-d 1) "2026-09-01")
                   last-v (double (if (seq seed) (:nav (peek seed)) 2.15))
                   merged (crawler/merge-nav-rows seed [{:date next-d :nav (* last-v 1.004)}])
                   nm (str code " · Synced Fund")
                   wl (let [cur (:watchlist @state)]
                        (if (some #(= code (:code %)) cur)
                          cur
                          (conj cur {:code code :name nm})))]
               (swap! state assoc :watchlist wl)
               (swap! state assoc-in [:datasets code] merged)
               (respond! {:code code
                          :name nm
                          :source_used "loopback-mock"
                          :added_rows (- (count merged) (count existing))
                          :total_rows (count merged)
                          :start_date (:date (first merged))
                          :end_date (:date (peek merged))
                          :intraday_appended (boolean (:fetch_intraday params))
                          :csv_path (str "/tmp/" code ".csv")
                          :watchlist wl}))))

         "fund/import-csv"
         (let [code (or (not-empty (str/trim (str (or (:code params) "")))) "IMPORTED")
               rows (if (seq (:csv_text params))
                      (crawler/parse-flexible-nav-csv (:csv_text params))
                      (get @default-loopback-datasets "510300"))
               nm (str code " · Imported CSV")
               wl (conj (filterv #(not= code (:code %)) (:watchlist @state))
                        {:code code :name nm})]
           (swap! state assoc :watchlist wl)
           (swap! state assoc-in [:datasets code] rows)
           (respond! {:code code
                      :name nm
                      :total_rows (count rows)
                      :start_date (:date (first rows))
                      :end_date (:date (peek rows))
                      :csv_path (str "/tmp/" code ".csv")
                      :watchlist wl}))

         "fund/export-csv"
         (let [code (or (:fund_code params) "110011")
               mode (if (= "nav" (:mode params)) "nav" "signals")
               rows (get-in @state [:datasets code] (get @default-loopback-datasets "110011"))]
           (respond! {:path (or (:target_path params) (str "/tmp/" code "-" mode ".csv"))
                      :rows (count rows)
                      :mode mode}))

         "plot/render"
         (let [pname (:plot params)
               opts (or (:options params) {})
               code (or (not-empty (str/trim (str (or (:fund_code opts) "")))) "110011")
               raw-rows (get-in @state [:datasets code] (get @default-loopback-datasets "110011"))
               {:keys [rows vol_thresh]} (quant/compute-signals raw-rows opts)
               {:keys [sliced]} (quant/slice-window rows (:zoom_start opts) (:zoom_end opts))
               w (long (or (:width params) 760))
               h (long (or (:height params) 220))
               sc (long (or (:scale params) 2))]
           (if (contains? #{"fund_nav" "fund_pct" "fund_vol"} pname)
             (respond! {:path p-path
                        :width_px (* w sc)
                        :height_px (* h sc)
                        :format "png"
                        :ms 2
                        :coordmap (loopback-date-coordmap sliced pname vol_thresh w h)})
             (fail! -32602 (str "unknown plot '" pname "'"))))

         "widget/render"
         (let [wname (:widget params)]
           (if (= "fund_3panel" wname)
             (respond! {:path w-path
                        :widget wname
                        :format "html"
                        :width (long (or (:width params) 780))
                        :height (long (or (:height params) 540))
                        :ms 2})
             (fail! -32602 (str "unknown widget '" wname "'"))))

         (fail! -32601 (str "unknown method " method)))))))

;; ---------------------------------------------------------------------------
;; Initial Store State & Event Handlers

(def initial-db
  {:active-backend :scicloj
   :backends {:scicloj {:status :idle :info nil}
              :r {:status :idle :info nil}
              :python {:status :idle :info nil}}
   :design :modern
   :theme-mode :light
   :tab :tier1-synced
   :split-ratio 0.25
   :workspace-dir nil
   :fund-code "110011"
   :watchlist default-watchlist
   :params quant/default-params
   ;; Synchronized multi-chart X-axis window
   :full-start "2024-06-03"
   :full-end "2026-08-31"
   :zoom-start ""
   :zoom-end ""
   :input-zoom-start "2024-06-03"
   :input-zoom-end "2026-08-31"
   :zoom-stack []
   :zoom-source nil
   ;; Crawler & CSV controls
   :fetch-code-input "110011"
   :fetch-source "auto"
   :fetch-start-input ""
   :fetch-end-input ""
   :estimate-nav-input ""
   :fetch-intraday? false
   :busy? false
   :data-status {:tone :neutral
                 :title "Workspace Seeded"
                 :text "3 offline 520-day funds ready. Crawl live CN/Global tickers or import CSV anytime."}
   ;; Latest analyze KPIs & ledger
   :analysis {:fund_code "110011"
              :fund_name "110011 · CN Quality Growth Hybrid"
              :row_count 520
              :full_start "2024-06-03"
              :full_end "2026-08-31"
              :zoom_start "2024-06-03"
              :zoom_end "2026-08-31"
              :window_day_count 520
              :latest_date "2026-08-31"
              :latest_nav 1.5068
              :latest_signal quant/sig-low
              :vol_thresh 0.1504
              :window_return_pct 0.0
              :max_drawdown_pct 0.0
              :low_signal_count 0
              :high_signal_count 0
              :recent_signals []
              :tail_rows []}
   ;; WebView bridge synchronization
   :widget-sync-seq 0
   :widget-bridge-data nil})

(defonce store (st/create-store {:db initial-db}))

(defn- clamp-iso-to-bounds [iso lo hi]
  (cond
    (and (seq lo) (neg? (compare iso lo))) lo
    (and (seq hi) (pos? (compare iso hi))) hi
    :else iso))

(defn- current-effective-window [db]
  [(or (not-empty (:zoom-start db)) (not-empty (:full-start db)) "2024-06-03")
   (or (not-empty (:zoom-end db)) (not-empty (:full-end db)) "2026-08-31")])

(defn- apply-zoom-transition
  "Update synchronized `[zoom-start .. zoom-end]` across all 3 Tier 1 plots, push
  `:widget-bridge-data` to the Tier 2 WebView, and trigger `fund/analyze` window KPI
  recomputation."
  [db raw-start raw-end {:keys [push-history? source reset-all?]}]
  (let [f-start (or (not-empty (:full-start db)) "2024-06-03")
        f-end (or (not-empty (:full-end db)) "2026-08-31")
        [cur-s cur-e] (current-effective-window db)
        s0 (if reset-all? f-start (or (crawler/normalize-date-str raw-start) f-start))
        e0 (if reset-all? f-end (or (crawler/normalize-date-str raw-end) f-end))
        [s1 e1] (if (<= (compare s0 e0) 0) [s0 e0] [e0 s0])
        s-clamped (if reset-all? f-start (clamp-iso-to-bounds s1 f-start f-end))
        e-clamped (if reset-all? f-end (clamp-iso-to-bounds e1 f-start f-end))
        [final-s final-e] (if (<= (compare s-clamped e-clamped) 0)
                            [s-clamped e-clamped]
                            [f-start f-end])
        full? (and (= final-s f-start) (= final-e f-end))
        next-seq (inc (long (:widget-sync-seq db 0)))
        next-stack (cond
                     reset-all? []
                     (and push-history? (not= [cur-s cur-e] [final-s final-e]))
                     (conj (vec (:zoom-stack db)) [cur-s cur-e])
                     :else (vec (:zoom-stack db)))
        db' (assoc db
                   :zoom-start (if full? "" final-s)
                   :zoom-end (if full? "" final-e)
                   :input-zoom-start final-s
                   :input-zoom-end final-e
                   :zoom-stack next-stack
                   :zoom-source source
                   :widget-sync-seq next-seq
                   :widget-bridge-data {:zoom_start final-s
                                        :zoom_end final-e
                                        :seq next-seq})]
    (merge {:db db'} (zoom-only-refresh-fx db'))))

(defn- brush->iso-pair [brush-map]
  (when (map? brush-map)
    (let [s-direct (or (crawler/normalize-date-str (:start brush-map))
                       (crawler/normalize-date-str (:x-min-label brush-map)))
          e-direct (or (crawler/normalize-date-str (:end brush-map))
                       (crawler/normalize-date-str (:x-max-label brush-map)))]
      (if (and s-direct e-direct)
        [s-direct e-direct]
        (let [xr (:x-range brush-map)]
          (when (and (sequential? xr) (= 2 (count xr))
                     (number? (first xr)) (number? (second xr)))
            [(cplot/days->iso-date (quant/round-long (min (double (first xr)) (double (second xr)))))
             (cplot/days->iso-date (quant/round-long (max (double (first xr)) (double (second xr)))))]))))))

(def handlers
  {:events-db
   {:fund/backend-status
    (fn [db [_ backend-id status info]]
      (assoc-in db [:backends (parse-backend backend-id)] {:status status :info info}))

    :fund/set-tab
    (fn [db [_ tab-id]]
      (if (contains? #{:tier1-synced :tier2-plotly :data-ledger} tab-id)
        (assoc db :tab tab-id)
        db))

    :fund/set-split
    (fn [db [_ ratio]]
      (if (number? ratio)
        (assoc db :split-ratio (cplot/clamp ratio 0.18 0.45))
        db))

    :fund/set-zoom-start-input
    (fn [db [_ s]] (assoc db :input-zoom-start (str s)))

    :fund/set-zoom-end-input
    (fn [db [_ s]] (assoc db :input-zoom-end (str s)))

    :fund/set-fetch-code
    (fn [db [_ s]] (assoc db :fetch-code-input (str s)))

    :fund/set-fetch-source
    (fn [db [_ v]] (assoc db :fetch-source (str (or v "auto"))))

    :fund/set-fetch-start
    (fn [db [_ s]] (assoc db :fetch-start-input (str s)))

    :fund/set-fetch-end
    (fn [db [_ s]] (assoc db :fetch-end-input (str s)))

    :fund/set-estimate-nav-input
    (fn [db [_ s]] (assoc db :estimate-nav-input (str s)))

    :fund/analyze-done
    (fn [db [_ res]]
      (if-not (map? res)
        db
        (let [fs (or (not-empty (:full_start res)) (:full-start db))
              fe (or (not-empty (:full_end res)) (:full-end db))
              zs (or (not-empty (:zoom_start res)) fs)
              ze (or (not-empty (:zoom_end res)) fe)
              wl (if (seq (:watchlist res)) (vec (:watchlist res)) (:watchlist db))]
          (cond-> (assoc db
                         :analysis res
                         :watchlist wl
                         :full-start fs
                         :full-end fe)
            (str/blank? (:zoom-start db))
            (assoc :input-zoom-start zs :input-zoom-end ze)))))

    :fund/rpc-failed
    (fn [db [_ op-label failure]]
      (assoc db
             :busy? false
             :data-status {:tone :danger
                           :title (str op-label " Error")
                           :text (str (or (:error failure) (:reason failure) failure))}))

    :fund/import-cancelled
    (fn [db _] db)

    :fund/export-done
    (fn [db [_ res]]
      (assoc db
             :busy? false
             :data-status {:tone :success
                           :title (str "Exported " (text/ascii-upper (str (:mode res "csv"))) " CSV")
                           :text (str (:rows res 0) " rows written to " (:path res))}))}

   :events-fx
   {:fund/init
    (fn [{:keys [db]} [_ startup-backend opts]]
      (let [target (parse-backend (or startup-backend (:active-backend db) :scicloj))
            ws-dir (:workspace-dir opts (:workspace-dir db))
            db' (-> db
                    (assoc :active-backend target
                           :workspace-dir ws-dir)
                    reset-inflight-slots)]
        (merge {:db db'} (full-refresh-fx db'))))

    :fund/select-backend
    (fn [{:keys [db]} [_ target-raw]]
      (let [target (parse-backend target-raw)
            prev (:active-backend db :scicloj)]
        (if (= target prev)
          {:db db}
          (let [db' (-> db
                        (assoc :active-backend target)
                        reset-inflight-slots)]
            (merge {:db db'
                    :backend/stop {:backend prev}}
                   (full-refresh-fx db'))))))

    :fund/select-fund
    (fn [{:keys [db]} [_ code-raw]]
      (let [code (str/trim (str (or code-raw "")))]
        (if (or (str/blank? code) (= code (:fund-code db)))
          {:db db}
          (let [next-seq (inc (long (:widget-sync-seq db 0)))
                db' (-> db
                        (assoc :fund-code code
                               :fetch-code-input code
                               :zoom-start ""
                               :zoom-end ""
                               :zoom-stack []
                               :zoom-source nil
                               :widget-sync-seq next-seq
                               :widget-bridge-data nil)
                        reset-inflight-slots)]
            (merge {:db db'} (full-refresh-fx db'))))))

    :fund/set-design
    (fn [{:keys [db]} [_ design-id]]
      (let [d (theme/normalize-design design-id)]
        (if (= d (:design db))
          {:db db}
          (let [db' (assoc db :design d)]
            (merge {:db db'} (full-refresh-fx db'))))))

    :fund/toggle-theme
    (fn [{:keys [db]} _]
      (let [next-mode (if (= :dark (:theme-mode db)) :light :dark)
            db' (assoc db :theme-mode next-mode)]
        (merge {:db db'} (full-refresh-fx db'))))

    ;; Strategy parameter sliders & intraday toggle
    :fund/set-param
    (fn [{:keys [db]} [_ k raw-val]]
      (let [next-params (quant/normalize-params (assoc (:params db) k raw-val))]
        (if (= next-params (:params db))
          {:db db}
          (let [db' (assoc db :params next-params)]
            (merge {:db db'} (full-refresh-fx db'))))))

    :fund/toggle-intraday
    (fn [{:keys [db]} [_ checked?]]
      (let [db' (assoc db :fetch-intraday? (boolean checked?))]
        (merge {:db db'} (full-refresh-fx db'))))

    :fund/recompute
    (fn [{:keys [db]} _]
      (merge {:db db} (full-refresh-fx db)))

    ;; Multi-chart synchronized X-axis zoom events
    :fund/on-brush
    (fn [{:keys [db]} ev]
      (let [[chart-id brush-map] (if (= 2 (count ev))
                                   [:nav-plot (second ev)]
                                   [(nth ev 1) (nth ev 2)])]
        (if (nil? brush-map)
          (if (and (str/blank? (:zoom-start db)) (str/blank? (:zoom-end db)))
            {:db db}
            (apply-zoom-transition db nil nil {:reset-all? true :source :brush-clear}))
          (if-some [[s e] (brush->iso-pair brush-map)]
            (apply-zoom-transition db s e {:push-history? true
                                           :source (keyword (str "brush-" (name (or chart-id :plot))))})
            {:db db}))))

    :fund/on-widget-message
    (fn [{:keys [db]} [_ msg]]
      (if-not (map? msg)
        {:db db}
        (let [kind (str (:kind msg ""))
              src (keyword (str "widget-" (or (:source msg) "html")))]
          (cond
            (contains? #{"zoom-all" "clear" "zoom-reset"} kind)
            (apply-zoom-transition db nil nil {:reset-all? true :source src})

            (= "zoom" kind)
            (if-some [[s e] (brush->iso-pair msg)]
              (apply-zoom-transition db s e {:push-history? true :source src})
              {:db db})

            :else {:db db}))))

    :fund/apply-zoom-range
    (fn [{:keys [db]} _]
      (let [s (crawler/normalize-date-str (:input-zoom-start db))
            e (crawler/normalize-date-str (:input-zoom-end db))]
        (if (and s e)
          (apply-zoom-transition db s e {:push-history? true :source :date-input})
          {:db (assoc db :data-status {:tone :warning
                                       :title "Invalid Zoom Date Format"
                                       :text "Enter Start and End dates as YYYY-MM-DD (or YYYY/MM/DD)."})})))

    :fund/zoom-preset
    (fn [{:keys [db]} [_ preset]]
      (let [fe (or (not-empty (:full-end db)) "2026-08-31")
            s (case preset
                :1m (quant/offset-iso-date fe -31)
                :3m (quant/offset-iso-date fe -92)
                :6m (quant/offset-iso-date fe -183)
                :ytd (str (subs fe 0 4) "-01-01")
                :1y (quant/offset-iso-date fe -365)
                (:full-start db))]
        (apply-zoom-transition db s fe {:push-history? true :source preset})))

    :fund/zoom-back
    (fn [{:keys [db]} _]
      (let [stack (vec (:zoom-stack db))]
        (if (empty? stack)
          (apply-zoom-transition db nil nil {:reset-all? true :source :zoom-back})
          (let [[prev-s prev-e] (peek stack)
                db-popped (assoc db :zoom-stack (pop stack))]
            (apply-zoom-transition db-popped prev-s prev-e {:push-history? false
                                                            :source :zoom-back})))))

    :fund/zoom-all
    (fn [{:keys [db]} _]
      (apply-zoom-transition db nil nil {:reset-all? true :source :zoom-all}))

    :fund/focus-signal-window
    (fn [{:keys [db]} [_ center-date]]
      (if-some [iso (crawler/normalize-date-str center-date)]
        (let [s (or (quant/offset-iso-date iso -45) iso)
              e (or (quant/offset-iso-date iso 45) iso)
              res (apply-zoom-transition db s e {:push-history? true :source :signal-focus})]
          (assoc-in res [:db :tab] :tier1-synced))
        {:db db}))

    ;; Live Crawler & Incremental Sync
    :fund/fetch
    (fn [{:keys [db]} [_ mode]]
      (let [code (str/trim (str (or (not-empty (:fetch-code-input db)) (:fund-code db))))
            b (:active-backend db :scicloj)
            params (cond-> {:code code
                            :source (:fetch-source db "auto")
                            :mode (if (= :incremental mode) "incremental" "full")
                            :fetch_intraday (boolean (:fetch-intraday? db))}
                     (seq (str/trim (:fetch-start-input db "")))
                     (assoc :start_date (str/trim (:fetch-start-input db)))
                     (seq (str/trim (:fetch-end-input db "")))
                     (assoc :end_date (str/trim (:fetch-end-input db)))
                     (seq (:workspace-dir db))
                     (assoc :workspace_dir (:workspace-dir db)))]
        {:db (assoc db
                    :busy? true
                    :data-status {:tone :accent
                                  :title (if (= :incremental mode) "Incremental Sync Running..." "Crawling Historical NAV...")
                                  :text (str "Querying " (:fetch-source db "auto") " for " code "...")})
         :backend/call {:backend b
                        :method "fund/fetch"
                        :params params
                        :on-success [:fund/fetch-done]
                        :on-failure [:fund/rpc-failed "Crawler"]}}))

    :fund/fetch-done
    (fn [{:keys [db]} [_ res]]
      (let [code (or (:code res) (:fund-code db))
            wl (if (seq (:watchlist res)) (vec (:watchlist res)) (:watchlist db))
            db' (-> db
                    (assoc :busy? false
                           :fund-code code
                           :fetch-code-input code
                           :watchlist wl
                           :zoom-start ""
                           :zoom-end ""
                           :zoom-stack []
                           :data-status {:tone :success
                                         :title (str "Synced " code " (" (:source_used res) ")")
                                         :text (str "+" (:added_rows res 0) " rows (total "
                                                    (:total_rows res 0) ": " (:start_date res)
                                                    " .. " (:end_date res) ")"
                                                    (when (:intraday_appended res) " + intraday fundgz"))})
                    reset-inflight-slots)]
        (merge {:db db'} (full-refresh-fx db'))))

    ;; CSV Import & Export
    :fund/pick-import-csv
    (fn [{:keys [db]} _]
      {:db db
       :file/pick {:title "Import Fund / ETF Historical NAV CSV"
                   :extensions ["csv" "txt"]
                   :multiple? false
                   :on-picked [:fund/import-csv-picked]
                   :on-cancel [:fund/import-cancelled]}})

    :fund/import-csv-picked
    (fn [{:keys [db]} [_ paths]]
      (let [p (first paths)]
        (if (str/blank? (str p))
          {:db db}
          {:db (assoc db
                      :busy? true
                      :data-status {:tone :accent
                                    :title "Importing CSV..."
                                    :text (str p)})
           :backend/call {:backend (:active-backend db :scicloj)
                          :method "fund/import-csv"
                          :params (cond-> {:source_path (str p)}
                                    (seq (:workspace-dir db))
                                    (assoc :workspace_dir (:workspace-dir db)))
                          :on-success [:fund/import-csv-done]
                          :on-failure [:fund/rpc-failed "CSV Import"]}})))

    :fund/import-csv-done
    (fn [{:keys [db]} [_ res]]
      (let [code (or (:code res) (:fund-code db))
            wl (if (seq (:watchlist res)) (vec (:watchlist res)) (:watchlist db))
            db' (-> db
                    (assoc :busy? false
                           :fund-code code
                           :fetch-code-input code
                           :watchlist wl
                           :zoom-start ""
                           :zoom-end ""
                           :zoom-stack []
                           :data-status {:tone :success
                                         :title (str "Imported " code)
                                         :text (str (:total_rows res 0) " ascending rows ("
                                                    (:start_date res) " .. " (:end_date res) ")")})
                    reset-inflight-slots)]
        (merge {:db db'} (full-refresh-fx db'))))

    :fund/export-csv
    (fn [{:keys [db]} [_ mode target-override]]
      (let [m-str (if (= :nav mode) "nav" "signals")
            params (cond-> (assoc (strategy-rpc-params db) :mode m-str)
                     (seq (str (or target-override "")))
                     (assoc :target_path (str target-override)))]
        {:db (assoc db :busy? true)
         :backend/call {:backend (:active-backend db :scicloj)
                        :method "fund/export-csv"
                        :params params
                        :on-success [:fund/export-done]
                        :on-failure [:fund/rpc-failed "CSV Export"]}}))}})

(defn register!
  "Register composite UI components, `cloview.bridge.plot` (defaulting to `:scicloj`), and
  Fund Signal Desk store handlers."
  []
  (comps/register!)
  (plot/install! {:backend :scicloj})
  (st/register-handlers! handlers)
  :registered)

;; ---------------------------------------------------------------------------
;; Declarative Stage 3+ Institutional Quant Terminal View (`db -> hiccup`)

(defn- status-tone [status]
  (case status
    :ready :success
    (:starting :restarting) :accent
    :crashed :danger
    :neutral))

(def ^:private top-header*
  (memo/memo-view
   (fn [design mode fund-code active-b bstatus]
     (let [p (theme/palette design mode)
           bmeta (get backend-catalog active-b (:scicloj backend-catalog))]
       [:cloview/header-bar
        {:design design
         :theme p
         :test-id "fund-header"
         :leading
         [:ui/row {:gap 8 :align :center}
          [:ui/text {:key :brand
                     :test-id "fund-title"
                     :text "Fund Signal & Multi-Chart Sync Desk"
                     :style (assoc (theme/text-style p :subheading) :font-weight :bold)}]
          [:cloview/badge {:key :fund-badge
                           :test-id "active-fund-badge"
                           :tone :neutral
                           :design design
                           :theme p
                           :text (str "Fund: " fund-code)}]]
         :center
         [:ui/row {:gap 8 :align :center}
          [:cloview/badge {:key :engine-badge
                           :test-id "active-backend-badge"
                           :tone :accent
                           :design design
                           :theme p
                           :text (:badge bmeta)}]
          [:ui/row {:key :engine-btns :gap 5 :align :center}
           (for [bid backend-order
                 :let [entry (get backend-catalog bid)
                       active? (= bid active-b)]]
             [:ui/button {:key bid
                          :test-id (str "backend-select-" (name bid))
                          :label (:label entry)
                          :design design
                          :variant (if active? :primary :secondary)
                          :style {:padding [4 10]}
                          :on-press [:fund/select-backend bid]}])]
          [:cloview/badge {:key :status-badge
                           :test-id "backend-status"
                           :tone (status-tone bstatus)
                           :design design
                           :theme p
                           :text (str "Worker: " (name bstatus))}]]
         :trailing
         [:ui/row {:gap 8 :align :center}
          [:ui/row {:key :design-row :gap 5 :align :center}
           (for [[did dlabel] [[:fluent "Fluent"] [:gnome "GNOME"] [:modern "Modern"]]
                 :let [active? (= did design)]]
             [:ui/button {:key did
                          :test-id (str "design-" (name did))
                          :label dlabel
                          :design design
                          :variant (if active? :primary :secondary)
                          :style {:padding [4 10]}
                          :on-press [:fund/set-design did]}])]
          [:ui/button {:key :theme-btn
                       :test-id "toggle-theme"
                       :label (if (= :dark mode) "Light Mode" "Dark Mode")
                       :design design
                       :variant :secondary
                       :on-press [:fund/toggle-theme]}]]}]))))

(def ^:private zoom-range-bar*
  (memo/memo-view
   (fn [design mode ana full-start full-end zoom-start zoom-end zoom-stack-empty?
        input-zoom-start input-zoom-end]
     (let [p (theme/palette design mode)
           fs (or (not-empty (:full_start ana)) full-start)
           fe (or (not-empty (:full_end ana)) full-end)
           zs (or (not-empty zoom-start) (not-empty (:zoom_start ana)) fs)
           ze (or (not-empty zoom-end) (not-empty (:zoom_end ana)) fe)
           days-n (:window_day_count ana (:row_count ana 0))
           zoomed? (or (not (str/blank? (str zoom-start)))
                       (not (str/blank? (str zoom-end))))
           label-txt (if zoomed?
                       (str "Synced X-Axis Window: " zs " to " ze " (" days-n " trading days)")
                       (str "Full History: " fs " to " fe " (" (:row_count ana days-n) " trading days)"))]
       [:ui/box {:style {:background (:bg-surface p)
                         :border {:width 1 :color (:border-subtle p)}
                         :radius 8
                         :padding [10 14]}}
        [:ui/column {:gap 8}
         [:ui/row {:key :zrow1 :gap 8 :align :center}
          [:ui/text {:key :zlabel
                     :test-id "zoom-range-label"
                     :text label-txt
                     :wrap? true
                     :style (assoc (theme/text-style p :body) :font-weight :semibold)}]
          [:ui/spacer {:key :zsp}]
          (for [[pid tid lbl] [[:1m "zoom-1m" "1M"]
                               [:3m "zoom-3m" "3M"]
                               [:6m "zoom-6m" "6M"]
                               [:ytd "zoom-ytd" "YTD"]
                               [:1y "zoom-1y" "1Y"]]]
            [:ui/button {:key pid
                         :test-id tid
                         :label lbl
                         :design design
                         :variant :secondary
                         :style {:padding [5 12]}
                         :on-press [:fund/zoom-preset pid]}])
          [:ui/button {:key :zback
                       :test-id "zoom-back"
                       :label "Zoom Back"
                       :design design
                       :variant :secondary
                       :style {:padding [5 14]}
                       :disabled? (and zoom-stack-empty? (not zoomed?))
                       :on-press [:fund/zoom-back]}]
          [:ui/button {:key :zall
                       :test-id "zoom-all"
                       :label "All (Reset)"
                       :design design
                       :variant :secondary
                       :style {:padding [5 14]}
                       :on-press [:fund/zoom-all]}]]
         [:ui/wrap {:key :zrow2 :gap 8 :run-gap 6}
          [:ui/text {:key :zcustom-lbl
                     :text "Custom Date Window:"
                     :style (assoc (theme/text-style p :caption) :font-weight :semibold)}]
          [:ui/text-input {:key :zstart
                           :test-id "input-zoom-start"
                           :value (or input-zoom-start "")
                           :placeholder "YYYY-MM-DD"
                           :style {:width 122}
                           :on-change [:fund/set-zoom-start-input]
                           :on-submit [:fund/apply-zoom-range]}]
          [:ui/text {:key :zsep :text "to" :style (theme/text-style p :caption)}]
          [:ui/text-input {:key :zend
                           :test-id "input-zoom-end"
                           :value (or input-zoom-end "")
                           :placeholder "YYYY-MM-DD"
                           :style {:width 122}
                           :on-change [:fund/set-zoom-end-input]
                           :on-submit [:fund/apply-zoom-range]}]
          [:ui/button {:key :zapply
                       :test-id "apply-zoom-range"
                       :label "Apply Range"
                       :design design
                       :variant :primary
                       :style {:padding [5 16]}
                       :on-press [:fund/apply-zoom-range]}]
          [:ui/text {:key :ztip
                     :text "Drag horizontally on any subplot below to zoom all 3 X-axes in lockstep"
                     :style (theme/text-style p :caption)}]]]]))))

(defn- param-slider-row [p test-id val-test-id label-str val-str lo hi step cur-val param-kw]
  [:ui/column {:key param-kw :gap 3}
   [:ui/row {:gap 6 :align :center}
    [:ui/text {:text label-str :style (theme/text-style p :caption)}]
    [:ui/spacer]
    [:ui/text {:test-id val-test-id
               :text val-str
               :style (assoc (theme/text-style p :caption) :font-weight :bold)}]]
   [:ui/slider {:test-id test-id
                :min lo
                :max hi
                :step step
                :value cur-val
                :on-change [:fund/set-param param-kw]}]])

(def ^:private watchlist-card*
  (memo/memo-view
   (fn [design mode watchlist cur-code]
     (let [p (theme/palette design mode)]
       [:cloview/card {:key :card-watchlist
                       :title "Watchlist & Datasets"
                       :subtitle "Seeded 520-day series + crawled/imported funds"
                       :design design
                       :theme p
                       :gap 6}
        [:ui/column {:gap 5}
         (for [{:keys [code name]} (or watchlist default-watchlist)
               :let [active? (= code cur-code)]]
           [:ui/button {:key code
                        :test-id (str "fund-select-" code)
                        :label (or name code)
                        :design design
                        :variant (if active? :primary :secondary)
                        :on-press [:fund/select-fund code]}])]]))))

(def ^:private crawler-card*
  (memo/memo-view
   (fn [design mode fetch-code fetch-source fetch-start fetch-end
        fetch-intraday? estimate-nav busy? dstatus]
     (let [p (theme/palette design mode)]
       [:cloview/card {:key :card-crawler
                       :title "Live Fund & ETF Crawler"
                       :subtitle "CN Eastmoney/DayFund/1234567 & Global Yahoo/Stooq"
                       :design design
                       :theme p
                       :gap 7}
        [:ui/text-input {:test-id "input-fetch-code"
                         :value (or fetch-code "")
                         :placeholder "e.g. 110011, 510300, VFIAX, SPY, VWRA.L"
                         :on-change [:fund/set-fetch-code]}]
        [:ui/select {:test-id "select-fetch-source"
                     :options fetch-source-options
                     :value (or fetch-source "auto")
                     :on-select [:fund/set-fetch-source]}]
        [:ui/row {:gap 6}
         [:ui/text-input {:key :fstart
                          :test-id "input-fetch-start"
                          :value (or fetch-start "")
                          :placeholder "Start YYYY-MM-DD (opt)"
                          :on-change [:fund/set-fetch-start]}]
         [:ui/text-input {:key :fend
                          :test-id "input-fetch-end"
                          :value (or fetch-end "")
                          :placeholder "End YYYY-MM-DD (opt)"
                          :on-change [:fund/set-fetch-end]}]]
        [:ui/row {:gap 6 :align :center}
         [:ui/checkbox {:key :chk-intra
                        :test-id "chk-fetch-intraday"
                        :label "Intraday / Est."
                        :checked (boolean fetch-intraday?)
                        :on-toggle [:fund/toggle-intraday]}]
         [:ui/text-input {:key :est-nav
                          :test-id "input-estimate-nav"
                          :value (or estimate-nav "")
                          :placeholder "Est. NAV (opt)"
                          :on-change [:fund/set-estimate-nav-input]}]]
        [:ui/row {:gap 6}
         [:ui/button {:key :bfull
                      :test-id "btn-fetch-full"
                      :label "Crawl History"
                      :design design
                      :variant :primary
                      :disabled? (boolean busy?)
                      :on-press [:fund/fetch :full]}]
         [:ui/button {:key :binc
                      :test-id "btn-fetch-incremental"
                      :label "Incremental Sync"
                      :design design
                      :variant :secondary
                      :disabled? (boolean busy?)
                      :on-press [:fund/fetch :incremental]}]]
        [:cloview/callout {:test-id "data-status-callout"
                           :tone (:tone dstatus :neutral)
                           :title (:title dstatus)
                           :text (:text dstatus)
                           :design design
                           :theme p}]]))))

(def ^:private csv-card*
  (memo/memo-view
   (fn [design mode]
     (let [p (theme/palette design mode)]
       [:cloview/card {:key :card-csv
                       :title "CSV Import & Export"
                       :subtitle "Flexible date,nav / FSRQ,DWJZ / Date,Close & 12-col table"
                       :design design
                       :theme p
                       :gap 6}
        [:ui/button {:test-id "btn-import-csv"
                     :label "Import CSV..."
                     :design design
                     :variant :secondary
                     :on-press [:fund/pick-import-csv]}]
        [:ui/wrap {:gap 6 :run-gap 6}
         [:ui/button {:key :ex-nav
                      :test-id "btn-export-nav"
                      :label "Export NAV CSV"
                      :design design
                      :variant :secondary
                      :on-press [:fund/export-csv :nav]}]
         [:ui/button {:key :ex-sig
                      :test-id "btn-export-signals"
                      :label "Export 12-Col Signals CSV"
                      :design design
                      :variant :secondary
                      :on-press [:fund/export-csv :signals]}]]]))))

(def ^:private params-card*
  (memo/memo-view
   (fn [design mode raw-params]
     (let [p (theme/palette design mode)
           params (quant/normalize-params raw-params)]
       [:cloview/card {:key :card-params
                       :title "Signal Strategy Parameters"
                       :subtitle "Zero-lookahead expanding percentile + confirm + hold lock"
                       :design design
                       :theme p
                       :gap 7}
        (param-slider-row p "slider-w" "val-w" "Rolling Window W (days)"
                          (str (:w params)) 5 60 1 (:w params) :w)
        (param-slider-row p "slider-ema-s" "val-ema-s" "Short EMA Span (EMA_S)"
                          (str (:ema_s params)) 5 60 1 (:ema_s params) :ema_s)
        (param-slider-row p "slider-ema-l" "val-ema-l" "Long EMA Span (EMA_L)"
                          (str (:ema_l params)) 20 180 5 (:ema_l params) :ema_l)
        (param-slider-row p "slider-vol-mult" "val-vol-mult" "Vol Threshold Multiplier"
                          (str (quant/format-fixed-pad (:vol_mult params) 1) "x")
                          0.6 2.4 0.1 (:vol_mult params) :vol_mult)
        (param-slider-row p "slider-confirm" "val-confirm" "Consecutive Confirm (M_CONFIRM)"
                          (str (:m_confirm params) "d") 1 10 1 (:m_confirm params) :m_confirm)
        (param-slider-row p "slider-hold" "val-hold" "Minimum Hold Lock (HOLD_MIN)"
                          (str (:hold_min params) "d") 1 30 1 (:hold_min params) :hold_min)
        [:ui/button {:test-id "btn-recompute-signals"
                     :label "Recompute Signals"
                     :design design
                     :variant :secondary
                     :on-press [:fund/recompute]}]]))))

(def ^:private left-rail*
  (memo/memo-view
   (fn [design mode watchlist cur-code fetch-code fetch-source fetch-start fetch-end
        fetch-intraday? estimate-nav busy? dstatus raw-params]
     (let [p (theme/palette design mode)]
       [:ui/scroll {:direction :vertical
                    :test-id "fund-rail-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 10 :style {:padding 10 :background (:bg-canvas p)}}
         (watchlist-card* design mode watchlist cur-code)
         (crawler-card* design mode fetch-code fetch-source fetch-start fetch-end
                        fetch-intraday? estimate-nav busy? dstatus)
         (csv-card* design mode)
         (params-card* design mode raw-params)]]))))

(def ^:private kpi-row*
  (memo/memo-view
   (fn [design mode ana raw-params]
     (let [p (theme/palette design mode)
           params (quant/normalize-params raw-params)
           latest-nav (double (:latest_nav ana 0.0))
           nav-dec (if (> latest-nav 25.0) 2 4)
           latest-sig (:latest_signal ana quant/sig-wait)
           win-ret (:window_return_pct ana 0.0)
           max-dd (:max_drawdown_pct ana 0.0)
           low-c (:low_signal_count ana 0)
           high-c (:high_signal_count ana 0)
           vt (:vol_thresh ana 0.0)]
       [:ui/grid {:columns [{:fr 1} {:fr 1} {:fr 1} {:fr 1} {:fr 1}] :gap 10}
        [:cloview/stat-card {:key :k-nav :grid/row 0 :grid/col 0
                             :test-id "kpi-latest-nav"
                             :label "Latest NAV"
                             :value (quant/format-fixed-pad latest-nav nav-dec)
                             :hint (str "As of " (or (not-empty (:latest_date ana)) "--"))
                             :style {:min-height 86}
                             :design design :theme p}]
        [:cloview/stat-card {:key :k-reg :grid/row 0 :grid/col 1
                             :test-id "kpi-regime"
                             :label "Current Final Signal"
                             :value (quant/signal->display latest-sig)
                             :tone (quant/signal->tone latest-sig)
                             :hint (str "M=" (:m_confirm params) "d confirm, Hold=" (:hold_min params) "d")
                             :style {:min-height 86}
                             :design design :theme p}]
        [:cloview/stat-card {:key :k-ret :grid/row 0 :grid/col 2
                             :test-id "kpi-window-ret"
                             :label "Synced Window Return"
                             :value (quant/format-signed-pct win-ret 2)
                             :tone (cond (pos? (double win-ret)) :success
                                         (neg? (double win-ret)) :danger
                                         :else :neutral)
                             :hint (str (:window_day_count ana 0) " trading days in view")
                             :style {:min-height 86}
                             :design design :theme p}]
        [:cloview/stat-card {:key :k-dd :grid/row 0 :grid/col 3
                             :test-id "kpi-max-dd"
                             :label "Window Max Drawdown"
                             :value (str (quant/format-fixed-pad max-dd 2) "%")
                             :tone (if (< (double max-dd) -10.0) :warning :neutral)
                             :hint "Peak-to-trough in active window"
                             :style {:min-height 86}
                             :design design :theme p}]
        [:cloview/stat-card {:key :k-sig :grid/row 0 :grid/col 4
                             :test-id "kpi-signals"
                             :label "Window Signals (LOW / HIGH)"
                             :value (str low-c " LOW / " high-c " HIGH")
                             :hint (str "vol_thresh = " (quant/format-fixed-pad vt 3))
                             :style {:min-height 86}
                             :design design :theme p}]]))))

(defn- telemetry-kv-row [p k label-txt val-txt]
  [:ui/row {:key k :gap 6 :align :center}
   [:ui/text {:text label-txt :style (theme/text-style p :caption)}]
   [:ui/spacer]
   [:ui/text {:text val-txt
              :style {:font-family "Consolas"
                      :font-size 11.5
                      :font-weight :bold
                      :color (:text-primary p)}}]])

(defn- tier1-telemetry-panel [design p raw-params ana]
  (let [params (quant/normalize-params raw-params)
        latest-sig (:latest_signal ana quant/sig-wait)
        latest-nav (double (:latest_nav ana 0.0))
        nav-dec (if (> latest-nav 25.0) 2 4)
        vt (:vol_thresh ana 0.0)
        recent (vec (take 5 (:recent_signals ana [])))]
    [:ui/column {:grid/row 0 :grid/col 1
                 :test-id "tier1-signal-telemetry"
                 :gap 8
                 :style {:background (:bg-subtle p)
                         :border {:width 1 :color (:border-subtle p)}
                         :radius 8
                         :padding 12}}
     [:ui/text {:text "Live Signal & Threshold Telemetry"
                :wrap? true
                :style (assoc (theme/text-style p :body) :font-weight :bold)}]
     [:ui/row {:gap 6 :align :center}
      [:ui/text {:text "Regime:" :style (theme/text-style p :caption)}]
      [:cloview/badge {:tone (quant/signal->tone latest-sig)
                       :design design
                       :theme p
                       :text (quant/signal->display latest-sig)}]]
     [:ui/column {:gap 5
                  :style {:background (:bg-surface p)
                          :border {:width 1 :color (:border-subtle p)}
                          :radius 6
                          :padding [8 10]}}
      (telemetry-kv-row p :ema "EMA_S / EMA_L"
                        (str (:ema_s params) "d / " (:ema_l params) "d"))
      (telemetry-kv-row p :pct "Percentile Q"
                        (str (quant/format-fixed-pad (:q_low params) 2)
                             " .. "
                             (quant/format-fixed-pad (:q_high params) 2)))
      (telemetry-kv-row p :vol "Vol Thresh"
                        (str (quant/format-fixed-pad vt 3)
                             " (" (quant/format-fixed-pad (:vol_mult params) 1) "x)"))
      (telemetry-kv-row p :lock "Confirm / Hold"
                        (str (:m_confirm params) "d / " (:hold_min params) "d"))
      (telemetry-kv-row p :win "Window Days"
                        (str (:window_day_count ana 0) " / " (:row_count ana 0)))]
     [:ui/divider {}]
     [:ui/text {:text "Recent Confirmed Signals"
                :style (assoc (theme/text-style p :caption) :font-weight :bold)}]
     (if (empty? recent)
       [:ui/text {:text "No confirmed LOW / HIGH transitions under active parameters."
                  :wrap? true
                  :style (theme/text-style p :caption)}]
       [:ui/column {:gap 6}
        (map-indexed
         (fn [idx ev]
           [:ui/column {:key (str (:date ev) "-q-" idx)
                        :gap 4
                        :style {:background (:bg-surface p)
                                :border {:width 1 :color (:border-subtle p)}
                                :radius 6
                                :padding [6 8]}}
            [:ui/row {:gap 6 :align :center}
             [:cloview/badge {:tone (quant/signal->tone (:signal ev))
                              :design design
                              :theme p
                              :text (quant/signal->display (:signal ev))}]
             [:ui/spacer]
             [:ui/button {:test-id (str "quick-focus-signal-" idx)
                          :label "Focus"
                          :design design
                          :variant :secondary
                          :style {:padding [2 10]}
                          :on-press [:fund/focus-signal-window (:date ev)]}]]
            [:ui/text {:text (str (:date ev)
                                  " · NAV " (quant/format-fixed-pad (:nav ev) nav-dec)
                                  " · p=" (quant/format-fixed-pad (:p ev) 2))
                       :wrap? true
                       :style {:font-family "Consolas"
                               :font-size 11
                               :color (:text-secondary p)}}]])
         recent)])]))

(def ^:private tier1-synced-tab*
  (memo/memo-view
   (fn [design mode fund-title nav-slot pct-slot vol-slot raw-params ana]
     (let [p (theme/palette design mode)
           plots-db {:cloview/plots {:nav-plot nav-slot
                                     :pct-plot pct-slot
                                     :vol-plot vol-slot}}]
       [:ui/scroll {:direction :vertical
                    :test-id "tier1-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 6 :style {:padding 8 :background (:bg-canvas p)}}
         [:cloview/card {:key :c-stack
                         :title (str fund-title " - 3-Chart Synchronized X-Axis Canvas")
                         :subtitle "Drag horizontally across ANY of the 3 charts to zoom all 3 horizontal X-axes simultaneously (double-click or All to reset)"
                         :design design
                         :theme p
                         :gap 8}
          [:ui/grid {:columns [:auto {:fr 1}] :gap 14}
           [:ui/column {:grid/row 0 :grid/col 0 :gap 6}
            (plot/interactive-plot-view plots-db :nav-plot
                                        {:test-id "plot-fund-nav"
                                         :brush :x
                                         :selection nil
                                         :design design
                                         :theme mode
                                         :on-brush [:fund/on-brush :nav-plot]
                                         :empty-text "Rendering NAV + EMA + Confirmed Signals..."})
            (plot/interactive-plot-view plots-db :pct-plot
                                        {:test-id "plot-fund-pct"
                                         :brush :x
                                         :selection nil
                                         :design design
                                         :theme mode
                                         :on-brush [:fund/on-brush :pct-plot]
                                         :empty-text "Rendering cumW Expanding Percentile..."})
            (plot/interactive-plot-view plots-db :vol-plot
                                        {:test-id "plot-fund-vol"
                                         :brush :x
                                         :selection nil
                                         :design design
                                         :theme mode
                                         :on-brush [:fund/on-brush :vol-plot]
                                         :empty-text "Rendering Annualized Volatility..."})]
           (tier1-telemetry-panel design p raw-params ana)]]]]))))

(def ^:private tier2-webview-tab*
  (memo/memo-view
   (fn [design mode fund-title widget-slot widget-bridge-data]
     (let [p (theme/palette design mode)
           widgets-db {:cloview/widgets {:fund-3panel widget-slot}}]
       [:ui/column {:gap 8 :style {:padding 8 :background (:bg-canvas p)}}
        [:cloview/card {:title (str fund-title " - Shared-X Interactive 3-Panel Widget")
                        :subtitle "Unified vertical crosshair across all 3 rows (55% / 22% / 23%) + bidirectional X-zoom sync with Clojure Store"
                        :design design
                        :theme p
                        :gap 8}
         (plot/widget-view widgets-db :fund-3panel
                           {:test-id "widget-fund-3panel"
                            :fill-width? true
                            :style {:height 560 :background (:bg-surface p)}
                            :bridge-data widget-bridge-data
                            :on-message [:fund/on-widget-message]
                            :empty-text "Rendering 3-panel interactive HTML widget..."})]]))))

(def ^:private ledger-tab*
  (memo/memo-view
   (fn [design mode ana]
     (let [p (theme/palette design mode)
           transitions (:recent_signals ana [])
           tail-rows (:tail_rows ana [])
           mono {:font-family "Consolas" :font-size 11.5 :color (:text-primary p)}
           hdr-style {:font-size 11 :font-weight :bold :color (:text-secondary p)}]
       [:ui/scroll {:direction :vertical
                    :test-id "ledger-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 10 :style {:padding 8 :background (:bg-canvas p)}}
         [:cloview/card {:key :sig-events
                         :title "Confirmed Regime Transitions (LOW / HIGH)"
                         :subtitle "Click 'Focus +/- 45d Window' to zoom all 3 charts around a historical signal entry"
                         :design design
                         :theme p
                         :gap 6}
          (if (empty? transitions)
            [:ui/text {:text "No confirmed LOW/HIGH regime transitions under current parameters."
                       :style (theme/text-style p :caption)}]
            [:ui/column {:gap 5}
             (map-indexed
              (fn [idx ev]
                [:ui/row {:key (str (:date ev) "-" idx) :gap 10 :align :center
                          :style {:padding [4 8]
                                  :background (:bg-subtle p)
                                  :radius 6}}
                 [:cloview/badge {:key :b
                                  :tone (quant/signal->tone (:signal ev))
                                  :design design :theme p
                                  :text (quant/signal->display (:signal ev))}]
                 [:ui/text {:key :dt :text (str (:date ev)) :style (assoc mono :font-weight :bold)}]
                 [:ui/text {:key :nv :text (str "NAV " (quant/format-fixed-pad (:nav ev) 4)) :style mono}]
                 [:ui/text {:key :pv :text (str "p=" (quant/format-fixed-pad (:p ev) 3)
                                                "  vol=" (quant/format-fixed-pad (:vol ev) 3))
                            :style (theme/text-style p :caption)}]
                 [:ui/spacer {:key :sp}]
                 [:ui/button {:key :btn
                              :test-id (str "focus-signal-" idx)
                              :label "Focus +/- 45d Window"
                              :design design
                              :variant :secondary
                              :on-press [:fund/focus-signal-window (:date ev)]}]])
              transitions)])]

         [:cloview/card {:key :tail-ledger
                         :title "12-Column Quantitative Signal Ledger (Active Window Tail)"
                         :subtitle "date | nav | ret | cumW | p | ema_s | ema_l | vol | signal_final"
                         :design design
                         :theme p
                         :gap 4}
          [:ui/grid {:columns [96 76 74 74 64 76 76 68 {:fr 1}] :gap 6}
           [:ui/text {:key :h0 :grid/row 0 :grid/col 0 :text "Date" :style hdr-style}]
           [:ui/text {:key :h1 :grid/row 0 :grid/col 1 :text "NAV" :style hdr-style}]
           [:ui/text {:key :h2 :grid/row 0 :grid/col 2 :text "Ret %" :style hdr-style}]
           [:ui/text {:key :h3 :grid/row 0 :grid/col 3 :text "cumW %" :style hdr-style}]
           [:ui/text {:key :h4 :grid/row 0 :grid/col 4 :text "Pct p" :style hdr-style}]
           [:ui/text {:key :h5 :grid/row 0 :grid/col 5 :text "EMA_S" :style hdr-style}]
           [:ui/text {:key :h6 :grid/row 0 :grid/col 6 :text "EMA_L" :style hdr-style}]
           [:ui/text {:key :h7 :grid/row 0 :grid/col 7 :text "Ann Vol" :style hdr-style}]
           [:ui/text {:key :h8 :grid/row 0 :grid/col 8 :text "Final Signal" :style hdr-style}]
           (map-indexed
            (fn [i r]
              (let [row-idx (inc i)
                    ret-v (:ret r)
                    cw-v (:cumW r)]
                (list
                 [:ui/text {:key (str "d" i) :grid/row row-idx :grid/col 0 :text (str (:date r)) :style mono}]
                 [:ui/text {:key (str "n" i) :grid/row row-idx :grid/col 1 :text (quant/format-fixed-pad (:nav r) 4) :style mono}]
                 [:ui/text {:key (str "r" i) :grid/row row-idx :grid/col 2
                            :text (if (quant/finite-num? ret-v) (quant/format-signed-pct (* 100.0 (double ret-v)) 2) "--")
                            :style mono}]
                 [:ui/text {:key (str "c" i) :grid/row row-idx :grid/col 3
                            :text (if (quant/finite-num? cw-v) (quant/format-signed-pct (* 100.0 (double cw-v)) 2) "--")
                            :style mono}]
                 [:ui/text {:key (str "p" i) :grid/row row-idx :grid/col 4
                            :text (if (quant/finite-num? (:p r)) (quant/format-fixed-pad (:p r) 3) "--")
                            :style mono}]
                 [:ui/text {:key (str "es" i) :grid/row row-idx :grid/col 5 :text (quant/format-fixed-pad (:ema_s r) 4) :style mono}]
                 [:ui/text {:key (str "el" i) :grid/row row-idx :grid/col 6 :text (quant/format-fixed-pad (:ema_l r) 4) :style mono}]
                 [:ui/text {:key (str "v" i) :grid/row row-idx :grid/col 7
                            :text (if (quant/finite-num? (:vol r)) (quant/format-fixed-pad (:vol r) 3) "--")
                            :style mono}]
                 [:ui/text {:key (str "s" i) :grid/row row-idx :grid/col 8
                            :text (quant/signal->display (:signal_final r))
                            :style (assoc mono :font-weight :bold)}])))
            (reverse tail-rows))]]]]))))

(defn- right-desk [db p]
  (let [design (:design db :modern)
        mode (:theme-mode db :light)
        ana (:analysis db)
        fund-title (active-fund-name db)]
    [:ui/column {:gap 10 :style {:padding 10 :background (:bg-canvas p)}}
     (kpi-row* design mode ana (:params db))
     (zoom-range-bar* design
                      mode
                      ana
                      (:full-start db)
                      (:full-end db)
                      (:zoom-start db)
                      (:zoom-end db)
                      (empty? (:zoom-stack db))
                      (:input-zoom-start db "")
                      (:input-zoom-end db ""))
     [:ui/tabs {:test-id "fund-tabs"
                :selected (:tab db :tier1-synced)
                :on-select [:fund/set-tab]}
      [:ui/tab {:id :tier1-synced :label "Tier 1: 3-Chart Native Synced Canvas"}
       (tier1-synced-tab* design
                          mode
                          fund-title
                          (plot/plot-state db :nav-plot)
                          (plot/plot-state db :pct-plot)
                          (plot/plot-state db :vol-plot)
                          (:params db)
                          ana)]
      [:ui/tab {:id :tier2-plotly :label "Tier 2: Shared-X Interactive Subplot Widget"}
       (tier2-webview-tab* design
                           mode
                           fund-title
                           (plot/widget-state db :fund-3panel)
                           (:widget-bridge-data db))]
      [:ui/tab {:id :data-ledger :label "Signal & NAV Data Ledger"}
       (ledger-tab* design mode ana)]]]))

(defn root
  "Root declarative view (`db -> hiccup`) for the Fund Signal & Multi-Chart Sync Desk."
  [db]
  (let [design (:design db :modern)
        mode (:theme-mode db :light)
        p (theme/palette design mode)
        active-b (:active-backend db :scicloj)
        bstatus (get-in db [:backends active-b :status] :idle)]
    [:ui/column {:test-id "fund-root"
                 :gap 0
                 :style {:background (:bg-canvas p)}}
     (top-header* design mode (:fund-code db "110011") active-b bstatus)
     [:ui/divider {:key :hdr-div}]
     [:ui/split-view {:key :main-split
                      :test-id "fund-split"
                      :orientation :horizontal
                      :ratio (:split-ratio db 0.25)
                      :on-resize [:fund/set-split]}
      (left-rail* design
                  mode
                  (:watchlist db default-watchlist)
                  (:fund-code db "110011")
                  (:fetch-code-input db "")
                  (:fetch-source db "auto")
                  (:fetch-start-input db "")
                  (:fetch-end-input db "")
                  (:fetch-intraday? db)
                  (:estimate-nav-input db "")
                  (:busy? db false)
                  (:data-status db)
                  (:params db))
      (right-desk db p)]]))
