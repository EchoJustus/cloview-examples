(ns analytics.javafx.smoke
  "Off-screen JavaFX smoke of the Polyglot Analytics Workbench
  (`bb smoke:analytics:javafx`, harness step 02).

  Mounts `analytics.core/root` in a hidden JavaFX stage with deterministic loopback
  manifests + temporary PNG and HTML widget fixtures on disk, driving:
    - Header badges & 4 KPI stat cards
    - Single-process engine switching (:r -> :scicloj -> :python -> :r)
    - Live design-system (:fluent -> :modern -> :gnome) and Light/Dark theme toggling
    - Real JavaFX Slider value updates scaling KPIs
    - Tier 1 native `:ui/interactive-plot` Canvas drag-brushing updating KPIs
    - Tier 2 `:ui/webview` bidirectional JS `window.cloview.postMessage` & `:bridge-data`
      `clear_selection` round-trip."
  (:require [analytics.core :as core]
            [cljfx.api :as fx]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.core.store :as st]
            [cloview.core.theme :as core-theme]
            [cloview.javafx.app :as jvm]
            [cloview.javafx.plot-canvas :as plot-canvas]
            [cloview.javafx.theme :as jfx-theme]
            [cloview.javafx.webview :as webview]
            [cloview.verify.report :as report])
  (:import [java.awt Color Graphics2D]
           [java.awt.image BufferedImage]
           [java.io File]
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
    :id "r"
    :name "R Smoke Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-r"]}
    :start "on-demand"}
   {:manifest_version 1
    :id "scicloj"
    :name "Scicloj Smoke Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-scicloj"]}
    :start "on-demand"}
   {:manifest_version 1
    :id "python"
    :name "Python Smoke Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-python"]}
    :start "on-demand"}])

(defn- write-fixtures! []
  (let [dir (io/file (System/getProperty "java.io.tmpdir") "cloview-analytics-jfx-smoke")
        _ (.mkdirs dir)
        png-file (io/file dir "fixture-plot.png")
        html-file (io/file dir "fixture-widget.html")
        img (BufferedImage. 1360 520 BufferedImage/TYPE_INT_ARGB)
        ^Graphics2D g (.createGraphics img)]
    (try
      (.setColor g Color/WHITE)
      (.fillRect g 0 0 1360 520)
      (.setColor g (Color. 15 108 189))
      (.fillRect g 120 120 180 320)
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
               "<body><div id=\"w\">Analytics Widget Fixture</div>"
               "<script>"
               "window.__clearedCount = 0;"
               "window.cloview.onHostData(function(d) {"
               "  if (d && d.clear_selection) window.__clearedCount++;"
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
                                       :title "analytics smoke"
                                       :width 1240
                                       :height 860
                                       :design :fluent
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
        (throw (ex-info "analytics stage was not created" {})))))

(defn- checks! [rep]
  (let [errors (atom [])
        {:keys [png-path html-path]} (write-fixtures!)
        _ (core/register!)
        store (st/create-store {:db core/initial-db})
        _ (bridge/install! {:manifests loopback-manifests
                            :transport-fn (loopback/transport-fn
                                           (core/make-loopback-contract {:png-path png-path
                                                                         :html-path html-path})
                                           {:name "analytics-jfx-smoke"})
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:analytics/backend-status]})
        _ (st/dispatch! store [:analytics/init :r])
        ^Stage stage (mount! store errors)]
    (try
      ;; 1. Header & initial 4 KPIs
      (report/check! rep "shell/title" "Polyglot Analytics Workbench" (text-of stage "analytics-title"))
      (report/check! rep "shell/engine-r" "Engine: R" (text-of stage "active-backend-badge"))
      (report/check! rep "shell/worker-ready" "Worker: ready" (text-of stage "backend-status"))
      (let [k0 (core/compute-kpis (st/db store))]
        (report/check! rep "kpi/initial-cohorts" "6 / 6" (text-of stage "kpi-cohorts"))
        (report/check! rep "kpi/initial-total" (:total-text k0) (text-of stage "kpi-total"))
        (report/check! rep "kpi/initial-mean" (:mean-text k0) (text-of stage "kpi-mean"))
        (report/check! rep "kpi/initial-slope" (:slope-text k0) (text-of stage "kpi-slope")))

      ;; 2. Single-process engine switching (:r -> :scicloj -> :python -> :r)
      (press! stage "backend-select-scicloj")
      (report/check! rep "engine/switch-scicloj-badge" "Engine: Scicloj" (text-of stage "active-backend-badge"))
      (report/check! rep "engine/r-stopped-on-scicloj" :stopped (bridge/status :r))
      (report/check! rep "engine/scicloj-ready" :ready (bridge/status :scicloj))

      (press! stage "backend-select-python")
      (report/check! rep "engine/switch-python-badge" "Engine: Python" (text-of stage "active-backend-badge"))
      (report/check! rep "engine/scicloj-stopped-on-python" :stopped (bridge/status :scicloj))
      (report/check! rep "engine/python-ready" :ready (bridge/status :python))

      (press! stage "backend-select-r")
      (report/check! rep "engine/switch-back-r" "Engine: R" (text-of stage "active-backend-badge"))
      (report/check! rep "engine/python-stopped-on-r" :stopped (bridge/status :python))

      ;; 3. Design systems & Dark/Light theme toggle (including Scene fill, stylesheet & button surface)
      (press! stage "design-modern")
      (report/check! rep "design/modern" :modern (:design (st/db store)))
      (press! stage "design-gnome")
      (report/check! rep "design/gnome" :gnome (:design (st/db store)))
      (press! stage "design-fluent")
      (report/check! rep "design/fluent" :fluent (:design (st/db store)))
      (let [light-sheets (on-fx #(vec (.getStylesheets (.getScene stage))))]
        (press! stage "toggle-theme")
        (report/check! rep "theme/dark" :dark (:theme-mode (st/db store)))
        (let [dark-pal (core-theme/palette :fluent :dark)
              expected-fill (javafx.scene.paint.Color/web ^String (:bg-canvas dark-pal))
              expected-btn-bg (javafx.scene.paint.Color/web ^String (:bg-surface dark-pal))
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
          (report/check! rep "theme/dark-scene-fill-not-white"
                         true
                         (not= javafx.scene.paint.Color/WHITE actual-fill))
          (report/check! rep "theme/dark-stylesheet-switched"
                         [true [(jfx-theme/stylesheet-uri :fluent :dark)]]
                         [(not= light-sheets dark-sheets) dark-sheets])
          (report/check! rep "theme/dark-secondary-button-surface"
                         [true expected-btn-bg true]
                         [blank-inline?
                          btn-fill
                          (and (some? btn-fill)
                               (not= javafx.scene.paint.Color/WHITE btn-fill))])))
      (press! stage "toggle-theme")
      (report/check! rep "theme/light" :light (:theme-mode (st/db store)))

      ;; 4. Gain slider interaction
      (set-slider! stage "gain-slider" 140)
      (report/check! rep "slider/gain-140-label" "140%" (text-of stage "gain-value"))
      (set-slider! stage "gain-slider" 100)
      (report/check! rep "slider/gain-100-reset" "100%" (text-of stage "gain-value"))

      ;; 5. Tier 1 native :ui/interactive-plot Canvas range brush -> updates KPIs
      (let [^StackPane plot-sp (on-fx #(lookup stage "plot-cohort-bars"))
            _ (wait-for #(on-fx (fn [] (:image-loaded? ((:state (plot-canvas/driver plot-sp)))))) 5000)
            cm (get-in (st/db store) [:cloview/plots :cohort-bars :image :coordmap])
            items (get-in cm [:panels 0 :items])
            b2 (:bbox (nth items 1))
            b3 (:bbox (nth items 2))
            sx (* 0.5 (+ (double (:left b2)) (double (:right b2))))
            sy (* 0.5 (+ (double (:top b2)) (double (:bottom b2))))
            ex (* 0.5 (+ (double (:left b3)) (double (:right b3))))]
        (report/check! rep "tier1/plot-image-loaded" true
                       (on-fx #(:image-loaded? ((:state (plot-canvas/driver plot-sp))))))
        (on-fx #((:brush! (plot-canvas/driver plot-sp)) [sx sy] [ex sy]))
        (settle!)
        (report/check! rep "tier1/brush-selected-cohorts" ["C2" "C3"]
                       (:selected-cohorts (st/db store)))
        (report/check! rep "tier1/brush-updates-kpi-cohorts" "2 / 6"
                       (text-of stage "kpi-cohorts"))
        (report/check! rep "tier1/brush-updates-kpi-total"
                       (:total-text (core/compute-kpis (st/db store)))
                       (text-of stage "kpi-total")))

      ;; 6. Tier 2 :ui/webview bidirectional JS message & :bridge-data clear_selection
      (st/dispatch! store [:analytics/set-tab :webview-widget])
      (settle!)
      (let [^StackPane wv-sp (on-fx #(lookup stage "widget-cohort"))
            loaded? (wait-for #(on-fx (fn [] (:loaded-ok? (webview/webview-state wv-sp)))) 8000)]
        (report/check! rep "tier2/webview-loaded" true loaded?)
        (on-fx #(webview/eval-js!
                 wv-sp
                 "window.cloview.postMessage({source:'scicloj',kind:'select',keys:['C1','C4','C5']});"))
        (wait-for #(= ["C1" "C4" "C5"] (:selected-cohorts (st/db store))) 4000)
        (report/check! rep "tier2/js-message-updates-kpis" "3 / 6"
                       (text-of stage "kpi-cohorts"))
        (press! stage "clear-selection")
        (report/check! rep "tier2/clear-resets-kpis" "6 / 6"
                       (text-of stage "kpi-cohorts"))
        (report/check! rep "tier2/host-data-delivered-to-js" true
                       (pos? (long (or (on-fx #(webview/eval-js! wv-sp "window.__clearedCount || 0")) 0)))))

      (report/check! rep "render-errors" [] @errors)
      (finally
        (bridge/shutdown-all! 0)
        (on-fx #(.close stage))))))

(defn run-smoke! [out]
  (let [started (report/now-ms)
        rep (report/new-report "analytics-jvm-smoke" "jvm/javafx")]
    (swap! rep assoc :env (report/host-info))
    (try
      (checks! rep)
      (catch Throwable e (report/error! rep "analytics" e) (.printStackTrace e)))
    (let [final (report/finish rep started (report/now-ms))]
      (report/write-json! out final)
      (println (str "analytics jvm smoke: " (if (:ok final) "OK" "FAILED")
                    " (" (:checks_passed final) "/" (:checks_total final) " checks) -> " out))
      (if (:ok final) 0 1))))

(defn -main [& [out]]
  (let [code (run-smoke! (or out "verify/out/analytics-jvm-smoke.json"))]
    (shutdown-agents)
    (Platform/exit)
    (System/exit code)))
