(ns analytics.core-test
  "Polyglot Analytics Workbench tests across Clojure/JVM and ClojureCLR:
    1. Deterministic loopback contract tests: startup parsing, initial render requests,
       dataset & gain slider updates, single-process live backend switching (:r -> :scicloj ->
       :python emitting :backend/stop for the previous worker), Tier 1 :analytics/on-brush
       filtering KPIs & refitting :trend-fit, Tier 2 :analytics/on-widget-message filtering
       KPIs across plotly/scicloj/python widget payloads, and :analytics/clear-selection.
    2. Live 3-backend subprocess parity test: sequentially spawns real R (backend.R +
       plots.R), real Scicloj (clojure -M:run), and real Python (backend.py) over stdio via
       cloview.bridge, verifying plot/list, widget/list, plot/render (valid 8-byte PNG header
       89 50 4E 47 + valid coordmap panels/items + brush hit-testing), widget/render (HTML
       bundle on disk with cloview bridge wiring), and single-process shutdown discipline."
  (:require [analytics.core :as core]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.bridge.plot :as plot]
            [cloview.bridge.process :as process]
            [cloview.core.plot :as cplot]
            [cloview.core.store :as st]
            [cloview.core.tree :as t]))

;; ---------------------------------------------------------------------------
;; Loopback test harness

(def ^:private loopback-manifests
  [{:manifest_version 1
    :id "r"
    :name "R Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-r"]}
    :start "on-demand"}
   {:manifest_version 1
    :id "scicloj"
    :name "Scicloj Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-scicloj"]}
    :start "on-demand"}
   {:manifest_version 1
    :id "python"
    :name "Python Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-python"]}
    :start "on-demand"}])

(defn- boot-loopback! []
  (let [calls (atom [])
        _ (core/register!)
        store (st/create-store {:db core/initial-db})
        base-fn (loopback/transport-fn
                 (core/make-loopback-contract
                  {:png-path "/tmp/analytics-test.png"
                   :html-path "/tmp/analytics-test.html"})
                 {:name "analytics-loopback"})
        transport-fn (fn [launch-spec callbacks]
                       (let [bid (:id launch-spec)]
                         (base-fn launch-spec
                                  (update callbacks :on-line
                                          (fn [orig]
                                            (fn [line]
                                              (swap! calls conj {:backend bid :line line})
                                              (orig line)))))))]
    (bridge/install! {:manifests loopback-manifests
                      :transport-fn transport-fn
                      :dispatch! (fn [ev] (st/dispatch! store ev))
                      :on-status [:analytics/backend-status]})
    {:store store :calls calls}))

;; ---------------------------------------------------------------------------
;; 1. Deterministic unit & loopback contract tests (JVM & CLR)

(deftest startup-backend-resolution-and-manifests
  (is (= :r (core/resolve-startup-backend [] nil)))
  (is (= :scicloj (core/resolve-startup-backend [] "scicloj")))
  (is (= :python (core/resolve-startup-backend ["--backend" "python"] "r")))
  (is (= :scicloj (core/resolve-startup-backend ["--other" "1" "--backend=SCICLOJ"] "python")))
  (is (= :r (core/resolve-startup-backend ["--backend" "unknown"] nil)))
  (let [ms (core/make-manifests)]
    (is (= ["r" "scicloj" "python"] (mapv :id ms)))
    (is (every? #(= "on-demand" (:start %)) ms)
        "all 3 manifests use on-demand start so only the selected backend launches")))

(deftest view-tree-normalizes-across-designs-themes-and-tabs
  (let [{:keys [store]} (boot-loopback!)]
    (try
      (st/dispatch! store [:analytics/init :r])
      (doseq [d [:fluent :gnome :modern]
              m [:light :dark]
              tab [:native-canvas :webview-widget]]
        (let [db (assoc (st/db store) :design d :theme-mode m :tab tab)
              tree (t/normalize (core/root db))]
          (is (empty? (t/problems tree)) (str "tree clean for " [d m tab]))
          (is (= "Polyglot Analytics Workbench"
                 (get-in (t/find-by-test-id tree "analytics-title") [:props :text])))))
      (finally
        (bridge/shutdown-all! 0)))))

(deftest live-backend-switching-stops-previous-engine
  (let [{:keys [store]} (boot-loopback!)]
    (try
      ;; Before init, all on-demand backends are idle (nil)
      (is (nil? (bridge/status :r)))
      (is (nil? (bridge/status :scicloj)))
      (is (nil? (bridge/status :python)))

      ;; Init launches only :r
      (st/dispatch! store [:analytics/init :r])
      (is (= :r (:active-backend (st/db store))))
      (is (= :ready (bridge/status :r)))
      (is (nil? (bridge/status :scicloj)))
      (is (nil? (bridge/status :python)))
      (is (= :ready (:status (plot/plot-state (st/db store) :cohort-bars))))
      (is (= :ready (:status (plot/plot-state (st/db store) :trend-fit))))
      (is (= :ready (:status (plot/widget-state (st/db store) :cohort-widget))))

      ;; Switch :r -> :scicloj stops :r and starts :scicloj
      (st/dispatch! store [:analytics/select-backend :scicloj])
      (is (= :scicloj (:active-backend (st/db store))))
      (is (= :stopped (bridge/status :r)) "previous backend :r shut down")
      (is (= :ready (bridge/status :scicloj)) "new backend :scicloj active")
      (is (nil? (bridge/status :python)) "unselected backend :python still unstarted")
      (is (= :scicloj (get-in (plot/plot-state (st/db store) :cohort-bars) [:spec :backend])))
      (is (= :scicloj (get-in (plot/widget-state (st/db store) :cohort-widget) [:spec :backend])))

      ;; Switch :scicloj -> :python stops :scicloj and starts :python
      (st/dispatch! store [:analytics/select-backend :python])
      (is (= :python (:active-backend (st/db store))))
      (is (= :stopped (bridge/status :r)))
      (is (= :stopped (bridge/status :scicloj)) "previous backend :scicloj shut down")
      (is (= :ready (bridge/status :python)) "new backend :python active")
      (is (= :python (get-in (plot/plot-state (st/db store) :trend-fit) [:spec :backend])))
      (finally
        (bridge/shutdown-all! 0)))))

(deftest dataset-gain-tier1-brush-tier2-widget-and-clear-selection
  (let [{:keys [store]} (boot-loopback!)]
    (try
      (st/dispatch! store [:analytics/init :r])
      (let [k0 (core/compute-kpis (st/db store))]
        (is (= "6 / 6" (:cohorts-text k0)))
        (is (= 72 (count (get-in (plot/plot-state (st/db store) :trend-fit) [:spec :data :step])))
            "6 cohorts x 12 steps = 72 observations initially")

        ;; 1. Slider gain scaling increases total KPI and re-renders
        (st/dispatch! store [:analytics/set-gain 150])
        (let [k150 (core/compute-kpis (st/db store))]
          (is (= 150 (:gain (st/db store))))
          (is (> (:total-val k150) (:total-val k0))))

        ;; Reset gain back to 100
        (st/dispatch! store [:analytics/set-gain 100])
        (is (= (:total-val k0) (:total-val (core/compute-kpis (st/db store)))))

        ;; 2. Tier 1 :analytics/on-brush filters KPIs & refits :trend-fit over selected cohorts
        (st/dispatch! store [:analytics/on-brush {:x-labels ["C2" "C3"] :x-range [1.5 3.5]}])
        (let [kb (core/compute-kpis (st/db store))]
          (is (= ["C2" "C3"] (:selected-cohorts (st/db store))))
          (is (= {:x-labels ["C2" "C3"] :x-range [1.5 3.5]} (:brush-selection (st/db store))))
          (is (= "2 / 6" (:cohorts-text kb)))
          (is (< (:total-val kb) (:total-val k0)))
          (is (= 24 (count (get-in (plot/plot-state (st/db store) :trend-fit) [:spec :data :step])))
              "2 brushed cohorts x 12 steps = 24 observations in trend-fit"))

        ;; 3. Tier 2 :analytics/on-widget-message from R plotly, Scicloj, and Python widgets
        (st/dispatch! store [:analytics/on-widget-message
                             {:source "plotly" :kind "brush" :keys ["C1" "C4" "C6"]}])
        (is (= ["C1" "C4" "C6"] (:selected-cohorts (st/db store))))
        (is (= "3 / 6" (:cohorts-text (core/compute-kpis (st/db store)))))
        (is (= 36 (count (get-in (plot/plot-state (st/db store) :trend-fit) [:spec :data :step]))))

        (st/dispatch! store [:analytics/on-widget-message
                             {:source "scicloj" :kind "select" :keys ["C5"]}])
        (is (= ["C5"] (:selected-cohorts (st/db store))))
        (is (= "1 / 6" (:cohorts-text (core/compute-kpis (st/db store)))))
        (is (= 12 (count (get-in (plot/plot-state (st/db store) :trend-fit) [:spec :data :step]))))

        ;; 4. Clear Selection resets state and increments :widget-bridge-data :clear_selection seq
        (let [prev-seq (:widget-clear-seq (st/db store))]
          (st/dispatch! store [:analytics/clear-selection])
          (is (= [] (:selected-cohorts (st/db store))))
          (is (nil? (:brush-selection (st/db store))))
          (is (= "6 / 6" (:cohorts-text (core/compute-kpis (st/db store)))))
          (is (= {:clear_selection true :seq (inc prev-seq)}
                 (:widget-bridge-data (st/db store)))))

        ;; 5. Dataset preset switch updates cohort labels and resets selection
        (st/dispatch! store [:analytics/select-dataset :biostat])
        (is (= :biostat (:dataset (st/db store))))
        (is (= ["Arm-A" "Arm-B" "Arm-C" "Arm-D" "Arm-E" "Arm-F"]
               (get-in (plot/plot-state (st/db store) :cohort-bars) [:spec :data :category]))))
      (finally
        (bridge/shutdown-all! 0)))))

;; ---------------------------------------------------------------------------
;; 2. Live 3-Backend Subprocess Parity Test (R, Scicloj, Python on JVM & CLR)

(defn- file-exists? [path]
  (when (and path (not (str/blank? (str path))))
    #?(:clj (.isFile (java.io.File. (str path)))
       :cljr (System.IO.File/Exists (str path)))))

(defn- dir-exists? [path]
  (when (and path (not (str/blank? (str path))))
    #?(:clj (.isDirectory (java.io.File. (str path)))
       :cljr (System.IO.Directory/Exists (str path)))))

(defn- parent-dir [path]
  #?(:clj (.getParent (java.io.File. (str path)))
     :cljr (some-> (System.IO.Directory/GetParent (str path)) (.FullName))))

(defn- env-var [k]
  #?(:clj (System/getenv k)
     :cljr (System.Environment/GetEnvironmentVariable k)))

(defn- temp-dir []
  #?(:clj (System/getProperty "java.io.tmpdir")
     :cljr (System.IO.Path/GetTempPath)))

(defn- read-utf8 [path]
  #?(:clj (slurp (str path) :encoding "UTF-8")
     :cljr (System.IO.File/ReadAllText (str path) System.Text.Encoding/UTF8)))

(defn- png-header-valid? [path]
  (and (file-exists? path)
       (let [expected [137 80 78 71 13 10 26 10]
             actual #?(:clj (with-open [in (java.io.FileInputStream. (java.io.File. (str path)))]
                              (let [buf (byte-array 8)
                                    n (.read in buf)]
                                (when (= 8 n)
                                  (mapv #(bit-and (int %) 0xFF) buf))))
                       :cljr (let [bytes (System.IO.File/ReadAllBytes (str path))]
                               (when (>= (.Length bytes) 8)
                                 (mapv #(int (aget bytes %)) (range 8)))))]
         (= expected actual))))

(defn- find-analytics-app-dir []
  (let [cwd #?(:clj (System/getProperty "user.dir")
               :cljr System.Environment/CurrentDirectory)
        lp (or (env-var "CLOJURE_LOAD_PATH") "")
        starts (into [cwd] (remove str/blank?) (str/split lp #"[;:](?![\\/])"))]
    (some (fn [start]
            (loop [d start n 0]
              (when (and d (< n 7))
                (cond
                  (file-exists? (str d "/backend/python/backend.py"))
                  #?(:clj (.getCanonicalPath (java.io.File. (str d)))
                     :cljr (System.IO.Path/GetFullPath (str d)))

                  (file-exists? (str d "/apps/analytics/backend/python/backend.py"))
                  #?(:clj (.getCanonicalPath (java.io.File. (str d "/apps/analytics")))
                     :cljr (System.IO.Path/GetFullPath (str d "/apps/analytics")))

                  :else
                  (let [p (parent-dir d)]
                    (when (not= p d) (recur p (inc n))))))))
          starts)))

(defn- find-core-backend-r [app-dir]
  (when app-dir
    (let [cand (str app-dir "/../../../cloview-core/modules/bridge/backends/r/backend.R")]
      (when (file-exists? cand)
        #?(:clj (.getCanonicalPath (java.io.File. cand))
           :cljr (System.IO.Path/GetFullPath cand))))))

(defn- exe-on-path [candidates]
  (let [win? (= "windows" (process/platform))
        raw (or (env-var "PATH") (env-var "Path") "")
        sep (if win? #";" #":")]
    (some (fn [dir]
            (let [d (str/replace dir #"^\"|\"$" "")]
              (when-not (str/blank? d)
                (some (fn [nm]
                        (let [f (str d "/" nm)]
                          (when (and (file-exists? f)
                                     (not (str/includes? (str/replace f "\\" "/") "WindowsApps/python")))
                            f)))
                      candidates))))
          (remove str/blank? (str/split raw sep)))))

(defn- wait-until [pred timeout-ms]
  (let [step 40
        max-iters (quot timeout-ms step)]
    (loop [i 0]
      (cond
        (pred) true
        (>= i max-iters) false
        :else (do #?(:clj (Thread/sleep step)
                     :cljr (System.Threading.Thread/Sleep (int step)))
                  (recur (inc i)))))))

(deftest live-three-backend-subprocess-parity-over-stdio
  (let [app-dir (find-analytics-app-dir)
        backend-r (find-core-backend-r app-dir)
        win? (= "windows" (process/platform))
        r-exe (exe-on-path (if win? ["Rscript.exe"] ["Rscript"]))
        clj-exe (exe-on-path (if win? ["clojure.exe" "clojure.cmd" "clojure.bat"] ["clojure"]))
        py-exe (exe-on-path (if win? ["python.exe"] ["python3" "python"]))]
    (is (some? app-dir) "apps/analytics directory located")
    (is (dir-exists? (str app-dir "/backend/scicloj")) "backend/scicloj directory exists")
    (when app-dir
      (let [_ (core/register!)
            store (st/create-store {:db core/initial-db})
            _ (st/register-handlers!
               {:events-fx {:test/rpc (fn [_ [_ bid slot-k method params]]
                                        {:backend/call {:backend bid
                                                        :method method
                                                        :params params
                                                        :on-success [:test/rpc-done slot-k]
                                                        :on-failure [:test/rpc-done slot-k]}})}
                :events-db {:test/rpc-done (fn [db [_ slot-k res]]
                                             (assoc-in db [:test-rpc slot-k] res))}})
            manifests (core/make-manifests
                       (cond-> {}
                         r-exe (assoc :rscript r-exe)
                         backend-r (assoc :backend-r-script backend-r)
                         clj-exe (assoc :clojure-cmd [clj-exe "-M:run"])
                         py-exe (assoc :python-win-cmd [py-exe "-u" "-X" "utf8" "${appDir}/backend/python/backend.py"]
                                       :python-default-cmd [py-exe "-u" "-X" "utf8" "${appDir}/backend/python/backend.py"])))
            available (cond-> []
                        (and r-exe backend-r) (conj :r)
                        clj-exe (conj :scicloj)
                        py-exe (conj :python))]
        (try
          (bridge/install! {:manifests manifests
                            :vars {:appDir app-dir
                                   :tempDir (temp-dir)}
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:analytics/backend-status]})
          (if (empty? available)
            (is true "No external runtimes on PATH: skipped subprocess parity")
            (loop [remaining available
                   prev-bid nil]
              (when-some [bid (first remaining)]
                (testing (str "Live Mode B subprocess parity for backend " (name bid))
                  ;; Trigger initial launch or live in-app switch (which stops prev-bid)
                  (if (nil? prev-bid)
                    (st/dispatch! store [:analytics/init bid])
                    (do
                      (st/dispatch! store [:analytics/select-backend bid])
                      (is (true? (wait-until #(= :stopped (bridge/status prev-bid)) 15000))
                          (str "previous backend " (name prev-bid) " stopped cleanly on switch"))))

                  ;; Verify other backends are not running (single-process discipline)
                  (doseq [other [:r :scicloj :python]
                          :when (not= other bid)]
                    (is (contains? #{nil :idle :stopped} (bridge/status other))
                        (str "non-selected backend " (name other) " is not running while " (name bid) " runs")))

                  ;; Wait for plot/render (:cohort-bars & :trend-fit) and widget/render (:cohort-widget)
                  (is (true? (wait-until
                              #(let [db (st/db store)
                                     b1 (:status (plot/plot-state db :cohort-bars))
                                     b2 (:status (plot/plot-state db :trend-fit))
                                     w1 (:status (plot/widget-state db :cohort-widget))]
                                 (and (contains? #{:ready :failed} b1)
                                      (contains? #{:ready :failed} b2)
                                      (contains? #{:ready :failed} w1)))
                              60000))
                      (str (name bid) " finished rendering plots and widget"))

                  ;; Verify plot/list and widget/list RPCs
                  (let [pk (keyword (str (name bid) "-plots"))
                        wk (keyword (str (name bid) "-widgets"))]
                    (st/dispatch! store [:test/rpc bid pk "plot/list" {}])
                    (st/dispatch! store [:test/rpc bid wk "widget/list" {}])
                    (is (true? (wait-until #(and (some? (get-in (st/db store) [:test-rpc pk]))
                                                 (some? (get-in (st/db store) [:test-rpc wk])))
                                           15000)))
                    (is (= ["cohort_bars" "trend_fit"] (get-in (st/db store) [:test-rpc pk])))
                    (is (= ["cohort_interactive"] (get-in (st/db store) [:test-rpc wk]))))

                  ;; Verify cohort_bars PNG header, coordmap & X-range brush hit-testing
                  (let [bars-slot (plot/plot-state (st/db store) :cohort-bars)
                        bars-img (:image bars-slot)
                        bars-cm (:coordmap bars-img)
                        bars-panel (first (:panels bars-cm))
                        bars-items (:items bars-panel)]
                    (is (= :ready (:status bars-slot)) (str (name bid) " cohort_bars: " (:error bars-slot)))
                    (is (png-header-valid? (:path bars-img))
                        (str (name bid) " cohort_bars wrote valid 8-byte PNG signature"))
                    (is (= [1360 520] [(:width-px bars-img) (:height-px bars-img)]))
                    (is (= "discrete" (get-in bars-panel [:axes :x :kind])))
                    (is (= 6 (count bars-items)))
                    (is (= ["C1" "C2" "C3" "C4" "C5" "C6"] (mapv :label bars-items)))
                    (let [b2 (:bbox (nth bars-items 1))
                          b3 (:bbox (nth bars-items 2))
                          c2x (* 0.5 (+ (double (:left b2)) (double (:right b2))))
                          c2y (* 0.5 (+ (double (:top b2)) (double (:bottom b2))))
                          c3x (* 0.5 (+ (double (:left b3)) (double (:right b3))))
                          brushed (cplot/compute-brush bars-cm [c2x c2y] [c3x c2y] :x)]
                      (is (= ["C2" "C3"] (:x-labels brushed))
                          (str (name bid) " coordmap supports native X-range brushing across C2..C3"))))

                  ;; Verify trend_fit PNG header & continuous point coordmap
                  (let [trend-slot (plot/plot-state (st/db store) :trend-fit)
                        trend-img (:image trend-slot)
                        trend-cm (:coordmap trend-img)
                        trend-panel (first (:panels trend-cm))]
                    (is (= :ready (:status trend-slot)) (str (name bid) " trend_fit: " (:error trend-slot)))
                    (is (png-header-valid? (:path trend-img))
                        (str (name bid) " trend_fit wrote valid 8-byte PNG signature"))
                    (is (= "continuous" (get-in trend-panel [:axes :x :kind])))
                    (is (pos? (count (:items trend-panel)))))

                  ;; Verify cohort_interactive HTML bundle & window.cloview bridge script
                  (let [w-slot (plot/widget-state (st/db store) :cohort-widget)
                        w-info (:widget w-slot)]
                    (is (= :ready (:status w-slot)) (str (name bid) " cohort_interactive: " (:error w-slot)))
                    (is (file-exists? (:path w-info))
                        (str (name bid) " widget HTML file exists on disk"))
                    (let [html (read-utf8 (:path w-info))]
                      (is (str/includes? html "cloview-widget-bridge")
                          (str (name bid) " widget HTML embeds cloview-widget-bridge"))
                      (is (str/includes? html "postMessage")
                          (str (name bid) " widget HTML wires postMessage")))))
                (recur (rest remaining) bid))))
          (finally
            (bridge/shutdown-all! 5000)
            (doseq [b [:r :scicloj :python]]
              (wait-until #(contains? #{nil :idle :stopped} (bridge/status b)) 5000))))))))
