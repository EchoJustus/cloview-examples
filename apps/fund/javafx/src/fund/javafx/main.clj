(ns fund.javafx.main
  "Fund Signal & Multi-Chart Sync Desk on JavaFX, driving switchable Mode B quantitative
  and chart workers (`:scicloj` [default], `:r`, `:python`) over `cloview-bridge/1` stdio.

  Run from the repo root:
    bb run:fund:javafx
    bb run:fund:javafx --backend r
    bb run:fund:javafx --backend python"
  (:require [cloview.bridge :as bridge]
            [cloview.core.store :as st]
            [cloview.javafx.app :as jvm]
            [fund.core :as core]))

(set! *warn-on-reflection* true)

(defn app-dir
  "Resolve `apps/fund` (holding `backend/python/backend.py`) whether launched from the
  repo root, `apps/fund/`, `apps/fund/javafx/` or `-Dcloview.app.dir`."
  [prop cwd]
  (let [has-backend? (fn [d] (.isFile (java.io.File. (str d "/backend/python/backend.py"))))
        dir (cond
              (and (seq prop) (has-backend? prop)) prop
              (has-backend? cwd) cwd
              (has-backend? (str cwd "/apps/fund")) (str cwd "/apps/fund")
              (has-backend? (str cwd "/..")) (str cwd "/..")
              (seq prop) prop
              :else cwd)]
    (.getCanonicalPath (java.io.File. (str dir)))))

(defn start!
  "Register handlers, start the JavaFX desktop window, install the three on-demand Mode B
  manifests, and render with the selected startup backend (default `:scicloj`)."
  [opts]
  (core/register!)
  (let [dir (app-dir (System/getProperty "cloview.app.dir") (System/getProperty "user.dir"))
        startup-backend (:startup-backend opts :scicloj)
        data-dir (str (System/getProperty "user.home") "/.cloview-fund")
        result (jvm/start! (merge {:store core/store
                                   :view core/root
                                   :title "Fund Signal & Multi-Chart Sync Desk - JavaFX"
                                   :width 1320
                                   :height 900
                                   :design :modern
                                   :app-id "fund"}
                                  (dissoc opts :startup-backend)))]
    (bridge/install! {:manifests (core/make-manifests)
                      :vars {:appDir dir
                             :dataDir data-dir
                             :tempDir (System/getProperty "java.io.tmpdir")}
                      :dispatch! (fn [ev] (st/dispatch! core/store ev))
                      :on-status [:fund/backend-status]
                      :on-log (fn [id {:keys [level message]}]
                                (println (str "[" (name id) " " level "] " message)))
                      :app-info {:name "fund-signal-desk"}})
    (st/dispatch! core/store [:fund/init startup-backend])
    result))

(defn -main [& args]
  (let [startup (core/resolve-startup-backend args (System/getenv "CLOVIEW_BACKEND"))]
    (start! {:exit-on-close? true
             :startup-backend startup})))
