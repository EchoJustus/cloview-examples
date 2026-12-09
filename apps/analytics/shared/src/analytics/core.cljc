(ns analytics.core
  "Polyglot Analytics Workbench — flagship Stage 3+ Mode B desktop application shared
  across JavaFX (Clojure/JVM) and WPF (ClojureCLR).

  Demonstrates:
    - Live switching between three decoupled visualization engines over `cloview-bridge/1`
      (`:r` ggplot2/plotly, `:scicloj` Kindly/Java2D, `:python` zero-pip Python 3 stdlib)
      with single-process discipline (`:start \"on-demand\"` + `:backend/stop` on switch).
    - Tier 1 native 60-120 fps interactive plot brushing (`:ui/interactive-plot` +
      worker `:coordmap`) linked dynamically to KPI stat cards and a secondary linear
      regression trend plot.
    - Tier 2 bidirectional HTML/JS widget islands (`:ui/webview` + `window.cloview`)
      synchronizing brush/click selections in R plotly, Scicloj Kindly HTML, and Python
      HTML back into the same Clojure store.
    - Live multi-design-system switching (`:fluent`, `:gnome`, `:modern`) in Light and
      Dark modes (`cloview.core.theme`, `cloview.core.components`) plus Stage 3+ desktop
      controls (`:ui/slider`, `:ui/progress`, `:ui/divider`)."
  (:require [clojure.string :as str]
            [cloview.bridge.manifest :as manifest]
            [cloview.bridge.plot :as plot]
            [cloview.bridge.plot-r :as plot-r]
            [cloview.core.components :as comps]
            [cloview.core.memo :as memo]
            [cloview.core.plot :as cplot]
            [cloview.core.store :as st]
            [cloview.core.text :as text]
            [cloview.core.theme :as theme]))

;; ---------------------------------------------------------------------------
;; Backend catalog, CLI/env parsing & on-demand manifests

(def backend-order
  [:r :scicloj :python])

(def backend-catalog
  {:r       {:id :r
             :label "R"
             :badge "Engine: R"
             :engine-detail "R ggplot2 + plotly htmlwidgets"}
   :scicloj {:id :scicloj
             :label "Scicloj"
             :badge "Engine: Scicloj"
             :engine-detail "Scicloj Kindly Vega-Lite + Java2D"}
   :python  {:id :python
             :label "Python"
             :badge "Engine: Python"
             :engine-detail "Python 3 Stdlib Raster + SVG"}})

(defn parse-backend
  "Normalize a backend identifier (`:r`, `:scicloj`, `:python`, or string name) to one of
  `#{:r :scicloj :python}`, defaulting to `:r` when nil or unrecognized."
  [x]
  (let [s (when (some? x)
            (text/ascii-lower (str/trim (if (keyword? x) (name x) (str x)))))]
    (case s
      "r" :r
      "scicloj" :scicloj
      ("python" "py") :python
      :r)))

(defn resolve-startup-backend
  "Determine startup backend from CLI args (`--backend <id>` or `--backend=<id>`),
  falling back to `env-backend` (`CLOVIEW_BACKEND`), falling back to `:r`."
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
                       "r"))))

(defn make-manifests
  "Build the three `on-demand` Mode B visualization manifests (`:r`, `:scicloj`, `:python`).
  Optional overrides: `:rscript`, `:backend-r-script`, `:clojure-cmd`, `:python-win-cmd`,
  `:python-default-cmd`."
  ([] (make-manifests {}))
  ([{:keys [rscript backend-r-script clojure-cmd python-win-cmd python-default-cmd]}]
   [(plot-r/manifest
     {:id :r
      :name "R Analytics Engine"
      :rscript (or rscript "Rscript")
      :backend-script (or backend-r-script
                          "${appDir}/../../../cloview-core/modules/bridge/backends/r/backend.R")
      :plot-files ["${appDir}/backend/r/plots.R"]
      :cwd "${appDir}/backend/r"
      :out-dir "${tempDir}/cloview-analytics-r"
      :start "on-demand"})
    (manifest/normalize
     {:manifest_version 1
      :id "scicloj"
      :name "Scicloj Analytics Engine"
      :protocol "cloview-bridge/1"
      :command {:default (or clojure-cmd ["clojure" "-M:run"])}
      :cwd "${appDir}/backend/scicloj"
      :env {"CLOVIEW_SCICLOJ_OUT" "${tempDir}/cloview-analytics-scicloj"}
      :start "on-demand"
      :startup_timeout_ms 45000
      :request_timeout_ms 120000})
    (manifest/normalize
     {:manifest_version 1
      :id "python"
      :name "Python Analytics Engine"
      :protocol "cloview-bridge/1"
      :command {:windows (or python-win-cmd
                             ["python" "-u" "-X" "utf8" "${appDir}/backend/python/backend.py"])
                :default (or python-default-cmd
                             ["python3" "-u" "-X" "utf8" "${appDir}/backend/python/backend.py"])}
      :env {"CLOVIEW_PY_OUT" "${tempDir}/cloview-analytics-py"}
      :start "on-demand"
      :startup_timeout_ms 20000
      :request_timeout_ms 60000})]))

;; ---------------------------------------------------------------------------
;; Datasets, deterministic cohort series & KPI derivations

(def dataset-order
  [:saas :biostat :energy])

(def datasets
  {:saas
   {:id :saas
    :label "SaaS Cohorts"
    :button-id "dataset-saas"
    :unit "k ARR"
    :x-label "Customer Cohort"
    :y-label "Net ARR ($k)"
    :step-label "Month (1..12)"
    :cohorts [{:id "C1" :base 118 :slope 4.2 :wave 3.0}
              {:id "C2" :base 142 :slope 5.6 :wave -2.5}
              {:id "C3" :base 165 :slope 6.8 :wave 4.0}
              {:id "C4" :base 128 :slope 3.5 :wave -3.0}
              {:id "C5" :base 184 :slope 7.4 :wave 3.5}
              {:id "C6" :base 152 :slope 5.1 :wave -2.0}]}
   :biostat
   {:id :biostat
    :label "Clinical Cohorts"
    :button-id "dataset-biostat"
    :unit "idx"
    :x-label "Trial Arm Cohort"
    :y-label "Biomarker Response"
    :step-label "Study Week (1..12)"
    :cohorts [{:id "Arm-A" :base 68 :slope 2.8 :wave 1.8}
              {:id "Arm-B" :base 74 :slope 3.9 :wave -1.5}
              {:id "Arm-C" :base 82 :slope 4.6 :wave 2.2}
              {:id "Arm-D" :base 64 :slope 1.9 :wave -1.2}
              {:id "Arm-E" :base 88 :slope 5.2 :wave 2.4}
              {:id "Arm-F" :base 79 :slope 3.4 :wave -1.8}]}
   :energy
   {:id :energy
    :label "Regional Grid"
    :button-id "dataset-energy"
    :unit "MW"
    :x-label "Grid Zone"
    :y-label "Clean Output (MW)"
    :step-label "Dispatch Interval (1..12)"
    :cohorts [{:id "North" :base 210 :slope 6.5 :wave 5.0}
              {:id "East"  :base 175 :slope 4.8 :wave -4.0}
              {:id "South" :base 240 :slope 8.2 :wave 6.0}
              {:id "West"  :base 260 :slope 9.0 :wave -5.0}
              {:id "Metro" :base 195 :slope 5.4 :wave 4.5}
              {:id "Coast" :base 225 :slope 7.1 :wave -3.5}]}})

(def ^:private wave-factors
  [0.0 0.6 1.0 0.5 -0.4 -0.9 -0.5 0.3 0.9 0.7 -0.2 -0.6])

(defn clamp-gain
  "Clamp and snap signal gain percentage into `50..180` (step 10)."
  [v]
  (let [d (if (number? v) (double v) 100.0)
        snapped (* 10 (long (+ (/ d 10.0) 0.5)))]
    (long (max 50 (min 180 snapped)))))

(defn- round-long [x]
  (let [d (double x)]
    (if (neg? d)
      (- (long (+ (- d) 0.5)))
      (long (+ d 0.5)))))

(defn cohort-step-metric
  "Deterministic observation for cohort spec `c` at `step` (1..12) scaled by `gain` (%)."
  [{:keys [base slope wave]} step gain]
  (let [t (dec (long step))
        wf (double (nth wave-factors (mod t (count wave-factors))))
        g-scale (/ (double gain) 100.0)
        raw (+ (double base)
               (* g-scale (+ (* (double slope) (double t))
                             (* (double wave) wf))))]
    (/ (double (round-long (* raw 10.0))) 10.0)))

(defn cohort-terminal-value
  "Integer terminal cohort summary value (step 12) for bar charts and KPI totals."
  [cohort-spec gain]
  (round-long (cohort-step-metric cohort-spec 12 gain)))

(defn active-cohort-specs
  "Vector of active cohort maps for `db` (filtered to `:selected-cohorts` when non-empty,
  preserving dataset order; otherwise all 6 cohorts)."
  [db]
  (let [ds (get datasets (:dataset db) (:saas datasets))
        all-cs (:cohorts ds)
        sel (set (:selected-cohorts db))]
    (if (seq sel)
      (let [filtered (filterv #(contains? sel (:id %)) all-cs)]
        (if (seq filtered) filtered all-cs))
      all-cs)))

(defn cohort-bars-data
  "Column-oriented `:data` map `{:category [...] :value [...]}` for `cohort_bars` and
  `cohort_interactive`."
  [db]
  (let [ds (get datasets (:dataset db) (:saas datasets))
        gain (clamp-gain (:gain db 100))
        cs (:cohorts ds)]
    {:category (mapv :id cs)
     :value (mapv #(cohort-terminal-value % gain) cs)}))

(defn trend-fit-data
  "Column-oriented `:data` map `{:step [...] :metric [...] :cohort [...]}` across the
  currently selected/active cohorts (12 steps per active cohort)."
  [db]
  (let [gain (clamp-gain (:gain db 100))
        active (active-cohort-specs db)
        rows (for [c active
                   step (range 1 13)]
               {:step step
                :metric (cohort-step-metric c step gain)
                :cohort (:id c)})]
    {:step (mapv :step rows)
     :metric (mapv :metric rows)
     :cohort (mapv :cohort rows)}))

(defn- ols-slope [steps metrics]
  (let [n (min (count steps) (count metrics))]
    (if (< n 2)
      0.0
      (let [mx (/ (reduce + 0.0 (map double (take n steps))) (double n))
            my (/ (reduce + 0.0 (map double (take n metrics))) (double n))
            sxx (reduce + 0.0 (map (fn [x] (let [dx (- (double x) mx)] (* dx dx))) (take n steps)))
            sxy (reduce + 0.0 (map (fn [x y] (* (- (double x) mx) (- (double y) my)))
                                   (take n steps) (take n metrics)))]
        (if (> sxx 1.0e-12) (/ sxy sxx) 0.0)))))

(defn compute-kpis
  "Derive the 4 linked KPI metrics for `db` without `(str double)` host formatting drift."
  [db]
  (let [ds (get datasets (:dataset db) (:saas datasets))
        gain (clamp-gain (:gain db 100))
        all-cs (:cohorts ds)
        active (active-cohort-specs db)
        vals (mapv #(cohort-terminal-value % gain) active)
        total (reduce + 0 vals)
        mean (if (seq vals) (/ (double total) (double (count vals))) 0.0)
        {:keys [step metric]} (trend-fit-data db)
        slope (ols-slope step metric)
        slope-str (cplot/format-fixed slope 1)]
    {:active-count (count active)
     :total-count (count all-cs)
     :cohorts-text (str (count active) " / " (count all-cs))
     :total-val total
     :total-text (str total " " (:unit ds))
     :mean-text (str (cplot/format-fixed mean 1) " " (:unit ds))
     :slope-text (str (when (pos? slope) "+") slope-str " / step")}))

;; ---------------------------------------------------------------------------
;; Plot / Widget render request builders

(def cohort-plot-size {:width 680 :height 260})
(def trend-plot-size {:width 680 :height 240})
(def cohort-widget-size {:width 700 :height 380})

(defn- chart-options [db title x-label y-label subtitle]
  (let [p (theme/palette (:design db :fluent) (:theme-mode db :light))]
    (cond-> {:accent (:accent p)
             :theme (name (:theme-mode db :light))
             :bg (:bg-surface p)
             :fg (:text-primary p)
             :muted (:text-secondary p)
             :grid (:border-subtle p)
             :title title
             :x_label x-label
             :y_label y-label}
      (seq subtitle) (assoc :subtitle subtitle))))

(defn cohort-bars-spec [db]
  (let [ds (get datasets (:dataset db) (:saas datasets))
        gain (clamp-gain (:gain db 100))
        b (:active-backend db :r)]
    {:id :cohort-bars
     :backend b
     :plot "cohort_bars"
     :data (cohort-bars-data db)
     :options (chart-options db
                             (str (:label ds) " - Terminal Output (Gain " gain "%)")
                             (:x-label ds)
                             (:y-label ds)
                             "Drag horizontally across bars to brush cohorts, or click a bar to filter")
     :width (:width cohort-plot-size)
     :height (:height cohort-plot-size)
     :scale 2
     :format "png"}))

(defn trend-fit-spec [db]
  (let [ds (get datasets (:dataset db) (:saas datasets))
        active (mapv :id (active-cohort-specs db))
        all-n (count (:cohorts ds))
        sub (if (= (count active) all-n)
              "All 6 cohorts active - dashed line shows ordinary least-squares fit"
              (str "Filtered cohorts (" (str/join ", " active) ") - dashed line shows OLS fit"))
        b (:active-backend db :r)]
    {:id :trend-fit
     :backend b
     :plot "trend_fit"
     :data (trend-fit-data db)
     :options (chart-options db
                             (str (:label ds) " - Trajectory & Linear Fit")
                             (:step-label ds)
                             (:y-label ds)
                             sub)
     :width (:width trend-plot-size)
     :height (:height trend-plot-size)
     :scale 2
     :format "png"}))

(defn cohort-widget-spec [db]
  (let [ds (get datasets (:dataset db) (:saas datasets))
        gain (clamp-gain (:gain db 100))
        b (:active-backend db :r)]
    {:id :cohort-widget
     :backend b
     :widget "cohort_interactive"
     :data (cohort-bars-data db)
     :options (chart-options db
                             (str (:label ds) " - Interactive Widget (Gain " gain "%)")
                             (:x-label ds)
                             (:y-label ds)
                             nil)
     :background (:bg-surface (theme/palette (:design db :fluent) (:theme-mode db :light)))
     :width (:width cohort-widget-size)
     :height (:height cohort-widget-size)}))

(defn- reset-inflight-slots
  "Clear `:rendering` / `:pending` state when switching engines so new requests dispatch
  immediately to the newly selected backend while keeping any previous image/widget mounted."
  [db]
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

(defn- all-render-fx [db]
  {:plot/render [(cohort-bars-spec db)
                 (trend-fit-spec db)]
   :widget/render (cohort-widget-spec db)})

;; ---------------------------------------------------------------------------
;; Deterministic loopback contract (for unit tests & fast GUI smokes)

(defn- loopback-bars-coordmap [data width height]
  (let [cats (mapv str (or (:category data) []))
        vals (mapv double (or (:value data) []))
        n (max 1 (min (count cats) (count vals)))
        left 58.0
        right (- (double width) 18.0)
        top 40.0
        bottom (- (double height) 42.0)
        x0 0.4
        x1 (+ (double n) 0.6)
        y0 0.0
        y1 (* 1.1 (double (reduce max 10.0 vals)))
        map-x (fn [xv] (+ left (* (/ (- (double xv) x0) (- x1 x0)) (- right left))))
        map-y (fn [yv] (- bottom (* (/ (- (double yv) y0) (- y1 y0)) (- bottom top))))]
    {:width (long width)
     :height (long height)
     :panels [{:panel 1
               :bbox {:left left :right right :top top :bottom bottom}
               :domain {:x [x0 x1] :y [y0 y1]}
               :axes {:x {:kind "discrete"
                          :ticks (mapv (fn [i c] {:pos (inc i) :label c}) (range n) cats)}
                      :y {:kind "continuous"
                          :ticks [{:pos 0 :label "0"}
                                  {:pos (round-long (* 0.5 y1)) :label (str (round-long (* 0.5 y1)))}
                                  {:pos (round-long y1) :label (str (round-long y1))}]}}
               :items (mapv (fn [i c v]
                              (let [cx (double (inc i))
                                    xmin (- cx 0.33)
                                    xmax (+ cx 0.33)
                                    bl (min (map-x xmin) (map-x xmax))
                                    br (max (map-x xmin) (map-x xmax))
                                    bt (min (map-y 0.0) (map-y v))
                                    bb (max (map-y 0.0) (map-y v))]
                                {:index (inc i)
                                 :kind "bar"
                                 :x (inc i)
                                 :y (round-long v)
                                 :xmin xmin
                                 :xmax xmax
                                 :ymin 0.0
                                 :ymax v
                                 :bbox {:left bl :right br :top bt :bottom bb}
                                 :label c}))
                            (range n) cats vals)}]}))

(defn- loopback-trend-coordmap [data width height]
  (let [steps (mapv double (or (:step data) [1.0 2.0]))
        metrics (mapv double (or (:metric data) [100.0 110.0]))
        n (max 1 (min (count steps) (count metrics)))
        left 58.0
        right (- (double width) 18.0)
        top 40.0
        bottom (- (double height) 42.0)
        x0 0.6
        x1 12.4
        y0 (- (double (reduce min 0.0 metrics)) 5.0)
        y1 (+ (double (reduce max 10.0 metrics)) 5.0)
        map-x (fn [xv] (+ left (* (/ (- (double xv) x0) (- x1 x0)) (- right left))))
        map-y (fn [yv] (- bottom (* (/ (- (double yv) y0) (- y1 y0)) (- bottom top))))]
    {:width (long width)
     :height (long height)
     :panels [{:panel 1
               :bbox {:left left :right right :top top :bottom bottom}
               :domain {:x [x0 x1] :y [y0 y1]}
               :axes {:x {:kind "continuous"
                          :ticks (mapv (fn [s] {:pos s :label (str s)}) [1 3 6 9 12])}
                      :y {:kind "continuous"
                          :ticks [{:pos (round-long y0) :label (str (round-long y0))}
                                  {:pos (round-long y1) :label (str (round-long y1))}]}}
               :items (mapv (fn [i xv yv]
                              {:index (inc i)
                               :kind "point"
                               :x (round-long xv)
                               :y yv
                               :px (map-x xv)
                               :py (map-y yv)
                               :label (str (round-long xv))})
                            (range n) steps metrics)}]}))

(defn make-loopback-contract
  "Pure .cljc loopback handler implementing `plot/list`, `widget/list`, `plot/render`, and
  `widget/render` for deterministic tests and off-screen GUI smokes."
  ([] (make-loopback-contract {}))
  ([{:keys [png-path html-path on-call]}]
   (let [p-path (or png-path "/tmp/analytics-loopback.png")
         w-path (or html-path "/tmp/analytics-loopback.html")]
     (fn [{:keys [method params]} {:keys [respond! fail!]}]
       (when on-call (on-call method params))
       (case method
         "plot/list"
         (respond! ["cohort_bars" "trend_fit"])

         "widget/list"
         (respond! ["cohort_interactive"])

         "plot/render"
         (let [pname (:plot params)
               w (long (or (:width params) 680))
               h (long (or (:height params) 260))
               sc (long (or (:scale params) 2))]
           (case pname
             "cohort_bars"
             (respond! {:path p-path
                        :width_px (* w sc)
                        :height_px (* h sc)
                        :format "png"
                        :ms 2
                        :coordmap (loopback-bars-coordmap (:data params) w h)})
             "trend_fit"
             (respond! {:path p-path
                        :width_px (* w sc)
                        :height_px (* h sc)
                        :format "png"
                        :ms 2
                        :coordmap (loopback-trend-coordmap (:data params) w h)})
             (fail! -32602 (str "unknown plot '" pname "'"))))

         "widget/render"
         (let [wname (:widget params)]
           (if (= "cohort_interactive" wname)
             (respond! {:path w-path
                        :widget wname
                        :format "html"
                        :width (long (or (:width params) 700))
                        :height (long (or (:height params) 380))
                        :ms 2})
             (fail! -32602 (str "unknown widget '" wname "'"))))

         (fail! -32601 (str "unknown method " method)))))))

;; ---------------------------------------------------------------------------
;; Store state & event handlers

(def initial-db
  {:active-backend :r
   :backends {:r {:status :idle :info nil}
              :scicloj {:status :idle :info nil}
              :python {:status :idle :info nil}}
   :design :fluent
   :theme-mode :light
   :dataset :saas
   :gain 100
   :tab :native-canvas
   :split-ratio 0.28
   :selected-cohorts []
   :brush-selection nil
   :selection-source nil
   :widget-clear-seq 0
   :widget-bridge-data nil})

(defonce store (st/create-store {:db initial-db}))

(defn- valid-cohort-labels [db candidates]
  (let [ds (get datasets (:dataset db) (:saas datasets))
        allowed (mapv :id (:cohorts ds))
        wanted (into #{} (map str) candidates)]
    (filterv #(contains? wanted %) allowed)))

(def handlers
  {:events-db
   {:analytics/backend-status
    (fn [db [_ backend-id status info]]
      (let [bid (parse-backend backend-id)]
        (assoc-in db [:backends bid] {:status status :info info})))

    :analytics/set-tab
    (fn [db [_ tab-id]]
      (if (contains? #{:native-canvas :webview-widget} tab-id)
        (assoc db :tab tab-id)
        db))

    :analytics/set-split
    (fn [db [_ ratio]]
      (if (number? ratio)
        (assoc db :split-ratio (cplot/clamp ratio 0.18 0.50))
        db))}

   :events-fx
   {:analytics/init
    (fn [{:keys [db]} [_ startup-backend]]
      (let [target (parse-backend (or startup-backend (:active-backend db) :r))
            db' (-> db
                    (assoc :active-backend target)
                    reset-inflight-slots)]
        (merge {:db db'} (all-render-fx db'))))

    :analytics/select-backend
    (fn [{:keys [db]} [_ target-raw]]
      (let [target (parse-backend target-raw)
            prev (:active-backend db :r)]
        (if (= target prev)
          {:db db}
          (let [db' (-> db
                        (assoc :active-backend target)
                        reset-inflight-slots)]
            (merge {:db db'
                    :backend/stop {:backend prev}}
                   (all-render-fx db'))))))

    :analytics/select-dataset
    (fn [{:keys [db]} [_ ds-id]]
      (if-not (contains? datasets ds-id)
        {:db db}
        (let [next-seq (inc (long (:widget-clear-seq db 0)))
              db' (assoc db
                         :dataset ds-id
                         :selected-cohorts []
                         :brush-selection nil
                         :selection-source nil
                         :widget-clear-seq next-seq
                         :widget-bridge-data {:clear_selection true :seq next-seq})]
          (merge {:db db'} (all-render-fx db')))))

    :analytics/set-gain
    (fn [{:keys [db]} [_ raw-val]]
      (let [g (clamp-gain raw-val)]
        (if (= g (:gain db))
          {:db db}
          (let [db' (assoc db :gain g)]
            (merge {:db db'} (all-render-fx db'))))))

    :analytics/set-design
    (fn [{:keys [db]} [_ design-id]]
      (let [d (theme/normalize-design design-id)]
        (if (= d (:design db))
          {:db db}
          (let [db' (assoc db :design d)]
            (merge {:db db'} (all-render-fx db'))))))

    :analytics/toggle-theme
    (fn [{:keys [db]} _]
      (let [next-mode (if (= :dark (:theme-mode db)) :light :dark)
            db' (assoc db :theme-mode next-mode)]
        (merge {:db db'} (all-render-fx db'))))

    :analytics/on-brush
    (fn [{:keys [db]} [_ brush-map]]
      (if (nil? brush-map)
        (if (and (empty? (:selected-cohorts db)) (nil? (:brush-selection db)))
          {:db db}
          (let [db' (assoc db
                           :selected-cohorts []
                           :brush-selection nil
                           :selection-source nil)]
            {:db db'
             :plot/render (trend-fit-spec db')}))
        (let [matched (valid-cohort-labels db (:x-labels brush-map))
              sel (when (seq matched)
                    (cond-> {:x-labels matched}
                      (seq (:x-range brush-map)) (assoc :x-range (:x-range brush-map))))
              db' (assoc db
                         :selected-cohorts matched
                         :brush-selection sel
                         :selection-source (when (seq matched) :native-brush))]
          {:db db'
           :plot/render (trend-fit-spec db')})))

    :analytics/on-plot-click
    (fn [{:keys [db]} [_ payload]]
      (let [clicked (or (get-in payload [:item :label]) (:x-label payload))
            matched (valid-cohort-labels db (when clicked [clicked]))]
        (if (empty? matched)
          {:db db}
          (let [cur (:selected-cohorts db)
                next-sel (if (= cur matched) [] matched)
                db' (assoc db
                           :selected-cohorts next-sel
                           :brush-selection (when (seq next-sel) {:x-labels next-sel})
                           :selection-source (when (seq next-sel) :native-click))]
            {:db db'
             :plot/render (trend-fit-spec db')}))))

    :analytics/on-widget-message
    (fn [{:keys [db]} [_ msg]]
      (if-not (map? msg)
        {:db db}
        (let [kind (str (:kind msg ""))
              raw-keys (or (:keys msg) (:selected msg) [])
              matched (if (= "clear" kind) [] (valid-cohort-labels db raw-keys))
              src (keyword (str "widget-" (or (:source msg) "html")))
              db' (assoc db
                         :selected-cohorts matched
                         :brush-selection (when (seq matched) {:x-labels matched})
                         :selection-source (when (seq matched) src))]
          {:db db'
           :plot/render (trend-fit-spec db')})))

    :analytics/clear-selection
    (fn [{:keys [db]} _]
      (let [next-seq (inc (long (:widget-clear-seq db 0)))
            db' (assoc db
                       :selected-cohorts []
                       :brush-selection nil
                       :selection-source nil
                       :widget-clear-seq next-seq
                       :widget-bridge-data {:clear_selection true :seq next-seq})]
        {:db db'
         :plot/render (trend-fit-spec db')}))}})

(defn register!
  "Register composite UI components, `cloview.bridge.plot` (defaulting to `:r`), and
  Analytics Workbench store handlers."
  []
  (comps/register!)
  (plot/install! {:backend :r})
  (st/register-handlers! handlers)
  :registered)

;; ---------------------------------------------------------------------------
;; Declarative Stage 3+ Desktop View (`db -> hiccup`)

(defn- status-tone [status]
  (case status
    :ready :success
    (:starting :restarting) :accent
    (:crashed) :danger
    :neutral))

(defn- selection-summary-text [cur-ds sel src]
  (let [ds (get datasets cur-ds (:saas datasets))
        all-n (count (:cohorts ds))]
    (if (seq sel)
      (str "Selected " (count sel) " of " all-n " cohorts (" (str/join ", " sel) ")"
           (when src (str " via " (name src))))
      (str "All " all-n " cohorts active. Brush bars in Tier 1 or select bars in Tier 2 to filter KPIs and refit the trend."))))

(def ^:private top-header*
  (memo/memo-view
   (fn [design mode active-b bstatus]
     (let [p (theme/palette design mode)
           bmeta (get backend-catalog active-b (:r backend-catalog))]
       [:cloview/header-bar
        {:design design
         :theme p
         :test-id "analytics-header"
         :leading
         [[:ui/text {:key :brand
                     :test-id "analytics-title"
                     :text "Polyglot Analytics Workbench"
                     :style (assoc (theme/text-style p :heading) :font-weight :bold)}]
          [:cloview/badge {:key :engine-badge
                           :test-id "active-backend-badge"
                           :tone :accent
                           :design design
                           :theme p
                           :text (:badge bmeta)}]
          [:cloview/badge {:key :status-badge
                           :test-id "backend-status"
                           :tone (status-tone bstatus)
                           :design design
                           :theme p
                           :text (str "Worker: " (name bstatus))}]]
         :center
         [:ui/row {:gap 6 :align :center}
          [:ui/text {:text "Engine:" :style (theme/text-style p :label)}]
          (for [bid backend-order
                :let [entry (get backend-catalog bid)
                      active? (= bid active-b)]]
            [:ui/button {:key bid
                         :test-id (str "backend-select-" (name bid))
                         :label (:label entry)
                         :design design
                         :variant (if active? :primary :secondary)
                         :on-press [:analytics/select-backend bid]}])]
         :trailing
         [[:ui/row {:key :design-row :gap 4 :align :center}
           (for [[did dlabel] [[:fluent "Fluent"] [:gnome "GNOME"] [:modern "Modern"]]
                 :let [active? (= did design)]]
             [:ui/button {:key did
                          :test-id (str "design-" (name did))
                          :label dlabel
                          :design design
                          :variant (if active? :primary :secondary)
                          :on-press [:analytics/set-design did]}])]
          [:ui/button {:key :theme-btn
                       :test-id "toggle-theme"
                       :label (if (= :dark mode) "Light Mode" "Dark Mode")
                       :design design
                       :variant :secondary
                       :on-press [:analytics/toggle-theme]}]]}]))))

(def ^:private control-rail*
  (memo/memo-view
   (fn [design mode cur-ds raw-gain selected-cohorts selection-source active-b kpis]
     (let [p (theme/palette design mode)
           gain (clamp-gain raw-gain)
           has-sel? (boolean (seq selected-cohorts))
           coverage (/ (double (:active-count kpis))
                       (double (max 1 (:total-count kpis))))
           bmeta (get backend-catalog active-b (:r backend-catalog))]
       [:ui/scroll {:direction :vertical
                    :test-id "analytics-rail-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 12 :style {:padding 12 :background (:bg-canvas p)}}
         [:cloview/card {:title "Dataset Preset"
                         :subtitle "6 cohorts x 12 longitudinal observations"
                         :design design
                         :theme p
                         :gap 8}
          [:ui/column {:gap 6}
           (for [ds-id dataset-order
                 :let [ds (get datasets ds-id)
                       active? (= ds-id cur-ds)]]
             [:ui/button {:key ds-id
                          :test-id (:button-id ds)
                          :label (:label ds)
                          :design design
                          :variant (if active? :primary :secondary)
                          :on-press [:analytics/select-dataset ds-id]}])]]

         [:cloview/card {:title "Signal Gain & Coverage"
                         :subtitle "Coalesced live re-render across active worker"
                         :design design
                         :theme p
                         :gap 8}
          [:ui/row {:gap 8 :align :center}
           [:ui/text {:text "Growth Gain" :style (theme/text-style p :label)}]
           [:ui/spacer]
           [:ui/text {:test-id "gain-value"
                      :text (str gain "%")
                      :style (assoc (theme/text-style p :body) :font-weight :bold)}]]
          [:ui/slider {:test-id "gain-slider"
                       :min 50
                       :max 180
                       :step 10
                       :value gain
                       :on-change [:analytics/set-gain]}]
          [:ui/divider {}]
          [:ui/row {:gap 8 :align :center}
           [:ui/text {:text "Cohort Coverage" :style (theme/text-style p :caption)}]
           [:ui/spacer]
           [:ui/text {:text (:cohorts-text kpis) :style (theme/text-style p :caption)}]]
          [:ui/progress {:test-id "cohort-coverage-progress"
                         :value coverage}]]

         [:cloview/card {:title "Brush & Widget Filter"
                         :subtitle (:engine-detail bmeta)
                         :design design
                         :theme p
                         :gap 8}
          [:cloview/callout {:test-id "selection-summary"
                             :tone (if has-sel? :accent :neutral)
                             :design design
                             :theme p
                             :title (if has-sel? "Filtered Subset" "Full Cohort Scope")
                             :text (selection-summary-text cur-ds selected-cohorts selection-source)}]
          [:ui/button {:test-id "clear-selection"
                       :label "Clear Selection"
                       :design design
                       :variant :secondary
                       :disabled? (not has-sel?)
                       :on-press [:analytics/clear-selection]}]]]]))))

(def ^:private kpi-row*
  (memo/memo-view
   (fn [design mode has-sel? kpis]
     (let [p (theme/palette design mode)]
       [:ui/wrap {:gap 12 :run-gap 10 :test-id "analytics-kpi-row"}
        [:cloview/stat-card {:key :kpi-cohorts
                             :test-id "kpi-cohorts"
                             :label "Active Cohorts"
                             :value (:cohorts-text kpis)
                             :hint (if has-sel? "Filtered subset" "All cohorts included")
                             :tone (if has-sel? :accent :neutral)
                             :design design
                             :theme p
                             :style {:min-width 155}}]
        [:cloview/stat-card {:key :kpi-total
                             :test-id "kpi-total"
                             :label "Filtered Total"
                             :value (:total-text kpis)
                             :hint "Terminal step sum"
                             :tone :neutral
                             :design design
                             :theme p
                             :style {:min-width 165}}]
        [:cloview/stat-card {:key :kpi-mean
                             :test-id "kpi-mean"
                             :label "Cohort Mean"
                             :value (:mean-text kpis)
                             :hint "Average per active cohort"
                             :tone :neutral
                             :design design
                             :theme p
                             :style {:min-width 165}}]
        [:cloview/stat-card {:key :kpi-slope
                             :test-id "kpi-slope"
                             :label "Trend Growth"
                             :value (:slope-text kpis)
                             :hint "OLS linear regression slope"
                             :tone :success
                             :design design
                             :theme p
                             :style {:min-width 165}}]]))))

(def ^:private tier1-canvas-tab*
  (memo/memo-view
   (fn [design mode bars-slot trend-slot brush-sel]
     (let [p (theme/palette design mode)
           plots-db {:cloview/plots {:cohort-bars bars-slot
                                     :trend-fit trend-slot}}]
       [:ui/scroll {:direction :vertical :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 12 :style {:padding 8 :background (:bg-canvas p)}}
         [:cloview/card {:title "Cohort Output (Drag to Brush X-Range or Click Bar)"
                         :subtitle "60-120 fps native Canvas overlay backed by worker PNG + coordmap"
                         :design design
                         :theme p
                         :gap 8}
          (plot/interactive-plot-view
           plots-db
           :cohort-bars
           {:test-id "plot-cohort-bars"
            :style {:background (:bg-surface p)}
            :brush :x
            :selection brush-sel
            :design design
            :theme mode
            :on-brush [:analytics/on-brush]
            :on-click [:analytics/on-plot-click]
            :empty-text "Waiting for active engine to render cohort_bars..."})]
         [:cloview/card {:title "Linked Longitudinal Trajectory & OLS Regression Fit"
                         :subtitle "Automatically recomputed for the currently brushed cohorts"
                         :design design
                         :theme p
                         :gap 8}
          (plot/interactive-plot-view
           plots-db
           :trend-fit
           {:test-id "plot-trend-fit"
            :style {:background (:bg-surface p)}
            :brush :none
            :design design
            :theme mode
            :empty-text "Waiting for active engine to render trend_fit..."})]]]))))

(def ^:private tier2-widget-tab*
  (memo/memo-view
   (fn [design mode widget-slot widget-bridge-data]
     (let [p (theme/palette design mode)
           widgets-db {:cloview/widgets {:cohort-widget widget-slot}}]
       [:ui/scroll {:direction :vertical :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 12 :style {:padding 8 :background (:bg-canvas p)}}
         [:cloview/card {:title "Interactive HTML/JS Widget Island (window.cloview Bridge)"
                         :subtitle "Select or box-brush bars inside R plotly, Scicloj Kindly HTML, or Python HTML to drive native Clojure KPIs"
                         :design design
                         :theme p
                         :gap 8}
          (plot/widget-view
           widgets-db
           :cohort-widget
           {:test-id "widget-cohort"
            :style {:background (:bg-surface p)}
            :bridge-data widget-bridge-data
            :on-message [:analytics/on-widget-message]
            :empty-text "Waiting for active engine to render cohort_interactive..."})]]]))))

(defn- analytics-canvas [db p kpis]
  (let [design (:design db :fluent)
        mode (:theme-mode db :light)
        has-sel? (boolean (seq (:selected-cohorts db)))]
    [:ui/column {:gap 12 :style {:padding 12 :background (:bg-canvas p)}}
     (kpi-row* design mode has-sel? kpis)
     [:ui/tabs {:test-id "analytics-tabs"
                :selected (:tab db :native-canvas)
                :on-select [:analytics/set-tab]}
      [:ui/tab {:id :native-canvas
                :label "Tier 1: Native Interactive Canvas"
                :test-id "tab-native-canvas"}
       (tier1-canvas-tab* design
                          mode
                          (plot/plot-state db :cohort-bars)
                          (plot/plot-state db :trend-fit)
                          (:brush-selection db))]

      [:ui/tab {:id :webview-widget
                :label "Tier 2: WebView Widget Bridge"
                :test-id "tab-webview-widget"}
       (tier2-widget-tab* design
                          mode
                          (plot/widget-state db :cohort-widget)
                          (:widget-bridge-data db))]]]))

(defn root
  "Root declarative view (`db -> hiccup`) for the Polyglot Analytics Workbench."
  [db]
  (let [design (:design db :fluent)
        mode (:theme-mode db :light)
        p (theme/palette design mode)
        kpis (compute-kpis db)
        active-b (:active-backend db :r)
        bstatus (get-in db [:backends active-b :status] :idle)]
    [:ui/column {:gap 0
                 :test-id "analytics-root"
                 :style {:background (:bg-canvas p)}}
     (top-header* design mode active-b bstatus)
     [:ui/split-view {:test-id "analytics-split"
                      :ratio (:split-ratio db 0.28)
                      :on-resize [:analytics/set-split]}
      (control-rail* design
                     mode
                     (:dataset db :saas)
                     (:gain db 100)
                     (:selected-cohorts db)
                     (:selection-source db)
                     active-b
                     kpis)
      (analytics-canvas db p kpis)]]))
