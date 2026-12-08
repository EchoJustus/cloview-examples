(ns quant.javafx.main
  "Quant Desk on JavaFX, talking to `backend/java/QuantBackend.java` over stdio.
  Run: `bb run:quant:javafx` (from the repo root) or `clj -M:run` (in `apps/quant/javafx`)."
  (:require [cloview.bridge :as bridge]
            [cloview.bridge.manifest :as manifest]
            [cloview.core.store :as st]
            [cloview.javafx.app :as jvm]
            [quant.core :as core]))

(set! *warn-on-reflection* true)

(defn app-dir
  "Resolve `apps/quant` (the folder holding `backend/backend-manifest.json`) whether
  launched from the repo root, `apps/quant/`, `apps/quant/javafx/` or `-Dcloview.app.dir`."
  [prop cwd]
  (let [has-backend? (fn [d] (.isFile (java.io.File. (str d "/backend/backend-manifest.json"))))
        dir (cond
              (and (seq prop) (has-backend? prop)) prop
              (has-backend? cwd) cwd
              (has-backend? (str cwd "/apps/quant")) (str cwd "/apps/quant")
              (has-backend? (str cwd "/..")) (str cwd "/..")
              (seq prop) prop
              :else cwd)]
    (.getCanonicalPath (java.io.File. (str dir)))))

(defn start!
  "Register handlers, start the JavaFX shell, spawn the Mode B Java backend, and load
  stored licensing state."
  [opts]
  (core/register!)
  (let [dir (app-dir (System/getProperty "cloview.app.dir") (System/getProperty "user.dir"))
        result (jvm/start! (merge {:store core/store
                                   :view core/root
                                   :title "Quant Desk - JavaFX"
                                   :width 1040
                                   :height 820
                                   :design :modern
                                   :app-id "quant"}
                                  opts))]
    (bridge/install! {:manifests [(manifest/parse (slurp (str dir "/backend/backend-manifest.json")
                                                         :encoding "UTF-8"))]
                      :vars {:appDir dir
                             :dataDir (str (System/getProperty "user.home") "/.cloview-quant")
                             :tempDir (System/getProperty "java.io.tmpdir")}
                      :dispatch! (fn [ev] (st/dispatch! core/store ev))
                      :on-status [:quant/backend-status]
                      :on-log (fn [id {:keys [level message]}]
                                (println (str "[" (name id) " " level "] " message)))
                      :app-info {:name "quant-desk"}})
    (st/dispatch! core/store [:licensing/init])
    result))

(defn -main [& _]
  (start! {:exit-on-close? true}))
