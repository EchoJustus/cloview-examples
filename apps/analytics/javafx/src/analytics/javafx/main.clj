(ns analytics.javafx.main
  "Polyglot Analytics Workbench on JavaFX, driving switchable Mode B visualization workers
  (`:r`, `:scicloj`, `:python`) over `cloview-bridge/1` stdio.

  Run from the repo root:
    bb run:analytics:javafx
    bb run:analytics:javafx --backend scicloj
    bb run:analytics:javafx --backend python"
  (:require [analytics.core :as core]
            [cloview.bridge :as bridge]
            [cloview.core.store :as st]
            [cloview.javafx.app :as jvm]))

(set! *warn-on-reflection* true)

(defn app-dir
  "Resolve `apps/analytics` (holding `backend/python/backend.py`) whether launched from
  the repo root, `apps/analytics/`, `apps/analytics/javafx/` or `-Dcloview.app.dir`."
  [prop cwd]
  (let [has-backend? (fn [d] (.isFile (java.io.File. (str d "/backend/python/backend.py"))))
        dir (cond
              (and (seq prop) (has-backend? prop)) prop
              (has-backend? cwd) cwd
              (has-backend? (str cwd "/apps/analytics")) (str cwd "/apps/analytics")
              (has-backend? (str cwd "/..")) (str cwd "/..")
              (seq prop) prop
              :else cwd)]
    (.getCanonicalPath (java.io.File. (str dir)))))

(defn start!
  "Register handlers, start the JavaFX desktop window, install the three on-demand Mode B
  manifests, and render with the selected startup backend."
  [opts]
  (core/register!)
  (let [dir (app-dir (System/getProperty "cloview.app.dir") (System/getProperty "user.dir"))
        startup-backend (:startup-backend opts :r)
        result (jvm/start! (merge {:store core/store
                                   :view core/root
                                   :title "Polyglot Analytics Workbench - JavaFX"
                                   :width 1240
                                   :height 840
                                   :design :fluent
                                   :app-id "analytics"}
                                  (dissoc opts :startup-backend)))]
    (bridge/install! {:manifests (core/make-manifests)
                      :vars {:appDir dir
                             :dataDir (str (System/getProperty "user.home") "/.cloview-analytics")
                             :tempDir (System/getProperty "java.io.tmpdir")}
                      :dispatch! (fn [ev] (st/dispatch! core/store ev))
                      :on-status [:analytics/backend-status]
                      :on-log (fn [id {:keys [level message]}]
                                (println (str "[" (name id) " " level "] " message)))
                      :app-info {:name "polyglot-analytics"}})
    (st/dispatch! core/store [:analytics/init startup-backend])
    result))

(defn -main [& args]
  (let [startup (core/resolve-startup-backend args (System/getenv "CLOVIEW_BACKEND"))]
    (start! {:exit-on-close? true
             :startup-backend startup})))
