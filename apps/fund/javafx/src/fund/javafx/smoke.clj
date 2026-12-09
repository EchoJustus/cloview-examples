(ns fund.javafx.smoke
  "Off-screen JavaFX smoke of the Fund Signal & Multi-Chart Sync Desk
  (`bb smoke:fund:javafx`, harness step 02).

  Mounts `fund.core/root` in a hidden JavaFX stage with deterministic loopback manifests
  + temporary PNG and HTML widget fixtures on disk, verifying:
    - Header badges & all 5 quantitative KPI stat cards
    - 2026-01-01..2026-06-30 synchronized X-axis zoom across all 3 Tier 1 charts
      (`plot-fund-nav`, `plot-fund-pct`, `plot-fund-vol`) + `zoom-all` reset
    - Watchlist fund switching (`110011` -> `510300` -> `VFIAX` -> `110011`)
    - Single-process engine switching (`:scicloj` -> `:r` -> `:python` -> `:scicloj`)
    - Dark Mode toggle (verifying dark `Scene.getFill` and dark stylesheet on JavaFX!)
    - Tab 2 WebView bidirectional JS `window.cloview.postMessage` zoom & `:bridge-data`
      `onHostData` round-trip."
  (:require [cljfx.api :as fx]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.bridge.plot :as plot]
            [cloview.core.plot :as cplot]
            [cloview.core.store :as st]
            [cloview.core.theme :as core-theme]
            [cloview.javafx.app :as jvm]
            [cloview.javafx.plot-canvas :as plot-canvas]
            [cloview.javafx.theme :as jfx-theme]
            [cloview.javafx.webview :as webview]
            [cloview.verify.report :as report]
            [fund.core :as core])
  (:import [java.awt Color Graphics2D]
           [java.awt.image BufferedImage]
           [javafx.application Platform]
           [javafx.scene Node Parent]
           [javafx.scene.control ButtonBase Label ScrollPane Slider SplitPane Tab TabPane]
           [javafx.scene.layout BackgroundFill Region StackPane]
           [javafx.stage Stage]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(def ^:private timeout-ms 20000)

(def ^:private loopback-manifests
  [{:manifest_version 1
    :id "scicloj"
    :name "Scicloj Smoke Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-scicloj"]}
    :start "on-demand"}
   {:manifest_version 1
    :id "r"
    :name "R Smoke Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-r"]}
    :start "on-demand"}
   {:manifest_version 1
    :id "python"
    :name "Python Smoke Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-python"]}
    :start "on-demand"}])

(defn- write-fixtures! []
  (let [dir (io/file (System/getProperty "java.io.tmpdir") "cloview-fund-jfx-smoke")
        _ (.mkdirs dir)
        png-file (io/file dir "fixture-fund-plot.png")
        html-file (io/file dir "fixture-fund-3panel.html")
        img (BufferedImage. 1520 520 BufferedImage/TYPE_INT_ARGB)
        ^Graphics2D g (.createGraphics img)]
    (try
      (.setColor g Color/WHITE)
      (.fillRect g 0 0 1520 520)
      (.setColor g (Color. 9 105 218))
      (.fillRect g 136 80 1200 360)
      (ImageIO/write img "png" png-file)
      (finally
        (.dispose g)))
    (spit html-file
          (str "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
               "<script id=\"cloview-widget-bridge\">"
               "(function(){var w=window,c=w.cloview=w.cloview||{};"
               "c._listeners=c._listeners||[];"
               "if(typeof c.onHostData!=='function'){"
               "c.onHostData=function(fn){c._listeners.push(fn);if(c.hostData!==undefined)fn(c.hostData);};"
               "}})();"
               "</script></head>"
               "<body><div id=\"w\">Fund 3-Panel Widget Fixture</div>"
               "<script>"
               "window.__hostZoomCount = 0;"
               "window.__lastZoomStart = '';"
               "window.cloview.onHostData(function(d) {"
               "  if (d && d.zoom_start && d.zoom_end) {"
               "    window.__hostZoomCount++;"
               "    window.__lastZoomStart = String(d.zoom_start);"
               "  }"
               "});"
               "</script></body></html>")
          :encoding "UTF-8")
    {:png-path (.getAbsolutePath png-file)
     :html-path (.getAbsolutePath html-file)}))

(defn- on-fx [f]
  (if (Platform/isFxApplicationThread)
    (f)
    (let [p (promise)]
      (Platform/runLater (fn [] (deliver p (try [nil (f)] (catch Throwable e [e nil])))))
      (let [r (deref p timeout-ms ::timeout)]
        (when (= r ::timeout) (throw (ex-info "FX thread timeout" {})))
        (let [[e v] r] (if e (throw e) v))))))

(defn- settle! [] (dotimes [_ 6] (on-fx (fn [] nil))))

(defn- wait-for [pred max-ms]
  (let [step 25
        iters (quot max-ms step)]
    (loop [i 0]
      (cond
        (pred) true
        (>= i iters) false
        :else (do (Thread/sleep step)
                  (settle!)
                  (recur (inc i)))))))

(defn- children-of [^Node n]
  (cond-> []
    (instance? ScrollPane n) (conj (.getContent ^ScrollPane n))
    (instance? TabPane n) (into (keep #(.getContent ^Tab %)) (.getTabs ^TabPane n))
    (instance? SplitPane n) (into (.getItems ^SplitPane n))
    (instance? Parent n) (into (.getChildrenUnmodifiable ^Parent n))))

(defn- all-nodes [^Stage stage]
  (when-some [root (some-> stage .getScene .getRoot)]
    (let [seen (java.util.IdentityHashMap.)]
      (letfn [(walk [^Node n]
                (when (and n (not (.containsKey seen n)))
                  (.put seen n true)
                  (cons n (mapcat walk (children-of n)))))]
        (walk root)))))

(defn- lookup ^Node [^Stage stage id]
  (some (fn [^Node n] (when (= id (.getId n)) n)) (all-nodes stage)))

(defn- text-of [^Stage stage id]
  (on-fx #(or (let [n (lookup stage id)] (when (instance? Label n) (.getText ^Label n)))
              (let [n (lookup stage (str id "/value"))] (when (instance? Label n) (.getText ^Label n)))
              (let [n (lookup stage (str id "/text"))] (when (instance? Label n) (.getText ^Label n))))))

(defn- press! [^Stage stage id]
  (on-fx #(let [n (lookup stage id)]
            (when-not (instance? ButtonBase n) (throw (ex-info (str "no button " id) {})))
            (.fire ^ButtonBase n)))
  (settle!))

(defn- set-slider! [^Stage stage id val]
  (on-fx #(let [n (lookup stage id)]
            (when-not (instance? Slider n) (throw (ex-info (str "no slider " id) {})))
            (.setValue ^Slider n (double val))))
  (settle!))

(defn- mount! [store errors]
  (let [stage-p (promise)
        {:keys [mounted]} (jvm/start! {:store store
                                       :view core/root
                                       :title "fund smoke"
                                       :width 1380
                                       :height 900
                                       :design :modern
                                       :showing false
                                       :install-effects? false
                                       :error-handler (fn [^Throwable e]
                                                        (swap! errors conj (str e))
                                                        (.printStackTrace e))
                                       :wrap-desc (fn [desc]
                                                    {:fx/type fx/ext-on-instance-lifecycle
                                                     :on-created #(deliver stage-p %)
                                                     :desc desc})})]
    (deref mounted timeout-ms nil)
    (settle!)
    (or (deref stage-p timeout-ms nil)
        (throw (ex-info "fund stage was not created" {})))))

(defn- checks! [rep]
  (let [errors (atom [])
        {:keys [png-path html-path]} (write-fixtures!)
        _ (core/register!)
        store (st/create-store {:db core/initial-db})
        _ (bridge/install! {:manifests loopback-manifests
                            :transport-fn (loopback/transport-fn
                                           (core/make-loopback-contract {:png-path png-path
                                                                         :html-path html-path})
                                           {:name "fund-jfx-smoke"})
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:fund/backend-status]})
        _ (st/dispatch! store [:fund/init :scicloj])
        ^Stage stage (mount! store errors)]
    (try
      ;; 1. Header & initial 5 KPIs (:scicloj default!)
      (report/check! rep "shell/title" "Fund Signal & Multi-Chart Sync Desk" (text-of stage "fund-title"))
      (report/check! rep "shell/fund-110011" "Fund: 110011" (text-of stage "active-fund-badge"))
      (report/check! rep "shell/engine-scicloj" "Engine: Scicloj" (text-of stage "active-backend-badge"))
      (report/check! rep "shell/worker-ready" "Worker: ready" (text-of stage "backend-status"))
      (report/check! rep "kpi/latest-nav-present" true (not (str/blank? (str (text-of stage "kpi-latest-nav")))))
      (report/check! rep "kpi/regime-present" true
                     (contains? #{"LOW / 低位" "HIGH / 高位" "WAIT / 等待"} (text-of stage "kpi-regime")))
      (report/check! rep "kpi/window-ret-present" true (str/ends-with? (str (text-of stage "kpi-window-ret")) "%"))
      (report/check! rep "kpi/max-dd-present" true (str/ends-with? (str (text-of stage "kpi-max-dd")) "%"))
      (report/check! rep "kpi/signals-present" true (str/includes? (str (text-of stage "kpi-signals")) "LOW /"))
      (report/check! rep "tier1/signal-telemetry-side-panel" true
                     (on-fx #(some? (lookup stage "tier1-signal-telemetry"))))

      ;; 2. Synchronized 2026-01-01..2026-06-30 X-axis zoom across ALL 3 Tier 1 charts + zoom-all reset
      (let [^StackPane nav-sp (on-fx #(lookup stage "plot-fund-nav"))
            ^StackPane pct-sp (on-fx #(lookup stage "plot-fund-pct"))
            ^StackPane vol-sp (on-fx #(lookup stage "plot-fund-vol"))
            _ (wait-for #(on-fx (fn []
                                  (and (:image-loaded? ((:state (plot-canvas/driver nav-sp))))
                                       (:image-loaded? ((:state (plot-canvas/driver pct-sp))))
                                       (:image-loaded? ((:state (plot-canvas/driver vol-sp)))))))
                        5000)
            cm0 (get-in (plot/plot-state (st/db store) :nav-plot) [:image :coordmap])
            panel0 (first (:panels cm0))
            [sx sy] (cplot/data->px panel0 (cplot/iso-date->days "2026-01-01") 1.5)
            [ex _] (cplot/data->px panel0 (cplot/iso-date->days "2026-06-30") 1.5)]
        (report/check! rep "tier1/all-3-plots-loaded" [true true true]
                       [(on-fx #(:image-loaded? ((:state (plot-canvas/driver nav-sp)))))
                        (on-fx #(:image-loaded? ((:state (plot-canvas/driver pct-sp)))))
                        (on-fx #(:image-loaded? ((:state (plot-canvas/driver vol-sp)))))])
        (on-fx #((:brush! (plot-canvas/driver nav-sp)) [sx sy] [ex sy]))
        (settle!)
        (let [db1 (st/db store)
              nav-dom (get-in (plot/plot-state db1 :nav-plot) [:image :coordmap :panels 0 :domain :x])
              pct-dom (get-in (plot/plot-state db1 :pct-plot) [:image :coordmap :panels 0 :domain :x])
              vol-dom (get-in (plot/plot-state db1 :vol-plot) [:image :coordmap :panels 0 :domain :x])]
          (report/check! rep "zoom/brush-updates-zoom-label" true
                         (str/starts-with? (str (text-of stage "zoom-range-label")) "Synced X-Axis Window: 2026-01"))
          (report/check! rep "zoom/all-3-domains-synchronized" true
                         (and (= nav-dom pct-dom) (= pct-dom vol-dom)))
          (report/check! rep "zoom/domain-in-2026-h1" [true true]
                         [(str/starts-with? (cplot/days->iso-date (long (first nav-dom))) "2026-01")
                          (str/starts-with? (cplot/days->iso-date (long (second nav-dom))) "2026-06")]))
        (press! stage "zoom-all")
        (report/check! rep "zoom/reset-all-restores-full-history" true
                       (str/starts-with? (str (text-of stage "zoom-range-label")) "Full History:")))

      ;; 3. Watchlist fund switching
      (press! stage "fund-select-510300")
      (report/check! rep "fund/switch-510300" "Fund: 510300" (text-of stage "active-fund-badge"))
      (press! stage "fund-select-VFIAX")
      (report/check! rep "fund/switch-vfiax" "Fund: VFIAX" (text-of stage "active-fund-badge"))
      (press! stage "fund-select-110011")
      (report/check! rep "fund/switch-back-110011" "Fund: 110011" (text-of stage "active-fund-badge"))

      ;; 4. Single-process engine switching (:scicloj -> :r -> :python -> :scicloj)
      (press! stage "backend-select-r")
      (report/check! rep "engine/switch-r-badge" "Engine: R" (text-of stage "active-backend-badge"))
      (report/check! rep "engine/scicloj-stopped-on-r" :stopped (bridge/status :scicloj))
      (report/check! rep "engine/r-ready" :ready (bridge/status :r))

      (press! stage "backend-select-python")
      (report/check! rep "engine/switch-python-badge" "Engine: Python" (text-of stage "active-backend-badge"))
      (report/check! rep "engine/r-stopped-on-python" :stopped (bridge/status :r))
      (report/check! rep "engine/python-ready" :ready (bridge/status :python))

      (press! stage "backend-select-scicloj")
      (report/check! rep "engine/switch-back-scicloj" "Engine: Scicloj" (text-of stage "active-backend-badge"))
      (report/check! rep "engine/python-stopped-on-scicloj" :stopped (bridge/status :python))

      ;; 5. Design systems & Dark/Light theme toggle (verifying Scene.getFill & dark stylesheet!)
      (press! stage "design-fluent")
      (report/check! rep "design/fluent" :fluent (:design (st/db store)))
      (press! stage "design-gnome")
      (report/check! rep "design/gnome" :gnome (:design (st/db store)))
      (press! stage "design-modern")
      (report/check! rep "design/modern" :modern (:design (st/db store)))
      (let [light-sheets (on-fx #(vec (.getStylesheets (.getScene stage))))]
        (press! stage "toggle-theme")
        (report/check! rep "theme/dark" :dark (:theme-mode (st/db store)))
        (let [dark-pal (core-theme/palette :modern :dark)
              expected-fill (javafx.scene.paint.Color/web ^String (:bg-canvas dark-pal))
              expected-btn-bg (javafx.scene.paint.Color/web "#21262D")
              actual-fill (on-fx #(.getFill (.getScene stage)))
              dark-sheets (on-fx #(vec (.getStylesheets (.getScene stage))))
              {:keys [blank-inline? btn-fill]}
              (on-fx #(let [root (.getRoot (.getScene stage))
                            _ (.applyCss root)
                            ^Region btn (lookup stage "toggle-theme")
                            _ (.applyCss btn)
                            fills (some-> (.getBackground btn) .getFills)]
                        {:blank-inline? (str/blank? (str (.getStyle btn)))
                         :btn-fill (when (and fills (pos? (.size fills)))
                                     (.getFill ^BackgroundFill (.get fills 0)))}))]
          (report/check! rep "theme/dark-scene-fill" expected-fill actual-fill)
          (report/check! rep "theme/dark-scene-fill-not-white" true
                         (not= javafx.scene.paint.Color/WHITE actual-fill))
          (report/check! rep "theme/dark-stylesheet-switched"
                         [true [(jfx-theme/stylesheet-uri :modern :dark)]]
                         [(not= light-sheets dark-sheets) dark-sheets])
          (report/check! rep "theme/dark-secondary-button-surface"
                         [true expected-btn-bg true]
                         [blank-inline?
                          btn-fill
                          (and (some? btn-fill)
                               (not= javafx.scene.paint.Color/WHITE btn-fill))])))
      (press! stage "toggle-theme")
      (report/check! rep "theme/light" :light (:theme-mode (st/db store)))

      ;; 6. Strategy parameter slider interaction
      (set-slider! stage "slider-w" 30)
      (report/check! rep "slider/w-30-label" "30" (text-of stage "val-w"))
      (set-slider! stage "slider-w" 20)
      (report/check! rep "slider/w-20-reset" "20" (text-of stage "val-w"))

      ;; 7. Tab 2 :ui/webview bidirectional JS zoom message & :bridge-data round-trip
      (st/dispatch! store [:fund/set-tab :tier2-plotly])
      (settle!)
      (let [^StackPane wv-sp (on-fx #(lookup stage "widget-fund-3panel"))
            loaded? (wait-for #(on-fx (fn [] (:loaded-ok? (webview/webview-state wv-sp)))) 8000)]
        (report/check! rep "tier2/webview-loaded" true loaded?)
        (on-fx #(webview/eval-js!
                 wv-sp
                 "window.cloview.postMessage({source:'scicloj',kind:'zoom',start:'2026-01-01',end:'2026-06-30'});"))
        (wait-for #(= "2026-01-01" (:zoom-start (st/db store))) 4000)
        (report/check! rep "tier2/js-zoom-syncs-all-3-plots"
                       ["2026-01-01" "2026-06-30"]
                       [(get-in (plot/plot-state (st/db store) :pct-plot) [:spec :options :zoom_start])
                        (get-in (plot/plot-state (st/db store) :vol-plot) [:spec :options :zoom_end])])
        (press! stage "zoom-all")
        (report/check! rep "tier2/host-data-delivered-to-js" true
                       (pos? (long (or (on-fx #(webview/eval-js! wv-sp "window.__hostZoomCount || 0")) 0)))))

      (report/check! rep "render-errors" [] @errors)
      (finally
        (bridge/shutdown-all! 0)
        (on-fx #(.close stage))))))

(defn run-smoke! [out]
  (let [started (report/now-ms)
        rep (report/new-report "fund-jvm-smoke" "jvm/javafx")]
    (swap! rep assoc :env (report/host-info))
    (try
      (checks! rep)
      (catch Throwable e (report/error! rep "fund" e) (.printStackTrace e)))
    (let [final (report/finish rep started (report/now-ms))]
      (report/write-json! out final)
      (println (str "fund jvm smoke: " (if (:ok final) "OK" "FAILED")
                    " (" (:checks_passed final) "/" (:checks_total final) " checks) -> " out))
      (if (:ok final) 0 1))))

(defn -main [& [out]]
  (let [code (run-smoke! (or out "verify/out/fund-jvm-smoke.json"))]
    (shutdown-agents)
    (Platform/exit)
    (System/exit code)))
