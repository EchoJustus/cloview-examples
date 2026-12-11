;; SPDX-License-Identifier: MIT
(ns netledger.javafx.main
  "NetLedger Edge-Cloud Network Flow & Plain-Text Domain Ledger Watchdog on JavaFX,
  communicating with the zero-CGO Go `netledgerd` Mode B daemon over `cloview-bridge/1`
  JSON-RPC 2.0 stdio.

  Run from the repo root:
    bb run:netledger:javafx"
  (:require [cloview.bridge :as bridge]
            [cloview.core.i18n :as i18n]
            [cloview.core.store :as st]
            [cloview.javafx.app :as jvm]
            [netledger.core :as core]
            [netledger.i18n :as nl-i18n]))

(set! *warn-on-reflection* true)

(defn app-dir
  "Resolve `apps/netledger` (holding `backend/backend-manifest.json`) whether launched
  from the repo root, `apps/netledger/`, `apps/netledger/javafx/`, or `-Dcloview.app.dir`."
  [prop cwd]
  (let [has-backend? (fn [d] (.isFile (java.io.File. (str d "/backend/backend-manifest.json"))))
        dir (cond
              (and (seq prop) (has-backend? prop)) prop
              (has-backend? cwd) cwd
              (has-backend? (str cwd "/apps/netledger")) (str cwd "/apps/netledger")
              (has-backend? (str cwd "/..")) (str cwd "/..")
              (seq prop) prop
              :else cwd)]
    (.getCanonicalPath (java.io.File. (str dir)))))

(defn start!
  "Register handlers, mount the 1380x900 JavaFX desktop window, launch `netledgerd`,
  and initialize the NetLedger store and Data-Plane streams."
  [opts]
  (core/register!)
  (let [dir (app-dir (System/getProperty "cloview.app.dir") (System/getProperty "user.dir"))
        data-dir (str (System/getProperty "user.home") "/.cloview-netledger")
        result (jvm/start! (merge {:store core/store
                                   :view core/root
                                   :title (nl-i18n/window-title :en "JavaFX")
                                   :title-fn (fn [db] (nl-i18n/window-title (i18n/locale db) "JavaFX"))
                                   :width 1380
                                   :height 900
                                   :design :modern
                                   :app-id "netledger"}
                                  opts))]
    (bridge/install! {:manifests (core/make-manifests)
                      :vars {:appDir dir
                             :dataDir data-dir
                             :tempDir (System/getProperty "java.io.tmpdir")}
                      :dispatch! (fn [ev] (st/dispatch! core/store ev))
                      :on-status [:netledger/backend-status]
                      :on-log (fn [id {:keys [level message]}]
                                (println (str "[" (name id) " " level "] " message)))
                      :app-info {:name "netledger" :version "0.1.0"}})
    (st/dispatch! core/store [:netledger/init {}])
    result))

(defn -main [& _args]
  (start! {:exit-on-close? true}))
