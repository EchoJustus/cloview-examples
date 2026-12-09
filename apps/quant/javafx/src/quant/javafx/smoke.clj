(ns quant.javafx.smoke
  "Off-screen JavaFX smoke of Quant Desk (`bb smoke:quant:javafx`, harness step 02).

  Mounts `quant.core/root` in a hidden stage with the loopback backend contract and an
  isolated in-memory `:storage/*` effect, drives compound projection, 5-batch Monte Carlo
  streaming, the 3-use metered Stress Report trial, unlock modal open on the 4th press,
  offline ES256 activation with `sample-pro-key`, and automatic resume of the gated event.
  Writes JSON (default `verify/out/quant-jvm-smoke.json`); exits 0 when all checks pass."
  (:require [cljfx.api :as fx]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.core.store :as st]
            [cloview.core.theme :as core-theme]
            [cloview.javafx.app :as jvm]
            [cloview.javafx.theme :as jfx-theme]
            [cloview.verify.report :as report]
            [quant.core :as core])
  (:import [javafx.application Platform]
           [javafx.scene Node Parent]
           [javafx.scene.control ButtonBase Label ScrollPane SplitPane Tab TabPane TextField]
           [javafx.scene.layout BackgroundFill Region]
           [javafx.scene.paint Color]
           [javafx.stage Stage Window]))

(set! *warn-on-reflection* true)

(def ^:private timeout-ms 20000)

(def ^:private loopback-manifest
  {:manifest_version 1
   :id "quant"
   :name "Quant Smoke Loopback"
   :protocol "cloview-bridge/1"
   :command {:default ["unused"]}
   :start "on-launch"})

(defn- install-memory-storage! [disk]
  (st/reg-fx :storage/put
             (fn [v _]
               (doseq [p (if (map? v) [v] v)]
                 (swap! disk assoc (:key p) (edn/read-string (pr-str (:value p)))))))
  (st/reg-fx :storage/get
             (fn [{:keys [key on-loaded]} {:keys [dispatch!]}]
               (dispatch! (conj on-loaded (get @disk key)))))
  (st/reg-fx :storage/remove
             (fn [{:keys [key on-removed]} {:keys [dispatch!]}]
               (swap! disk dissoc key)
               (when on-removed (dispatch! on-removed)))))

(defn- on-fx [f]
  (if (Platform/isFxApplicationThread)
    (f)
    (let [p (promise)]
      (Platform/runLater (fn [] (deliver p (try [nil (f)] (catch Throwable e [e nil])))))
      (let [r (deref p timeout-ms ::timeout)]
        (when (= r ::timeout) (throw (ex-info "FX thread timeout" {})))
        (let [[e v] r] (if e (throw e) v))))))

(defn- settle! [] (dotimes [_ 6] (on-fx (fn [] nil))))

(defn- children-of [^Node n]
  (cond-> []
    (instance? ScrollPane n) (conj (.getContent ^ScrollPane n))
    (instance? TabPane n) (into (keep #(.getContent ^Tab %)) (.getTabs ^TabPane n))
    (instance? SplitPane n) (into (.getItems ^SplitPane n))
    (instance? Parent n) (into (.getChildrenUnmodifiable ^Parent n))))

(defn- stage-nodes [^Stage stage]
  (when-some [root (some-> stage .getScene .getRoot)]
    (let [seen (java.util.IdentityHashMap.)]
      (letfn [(walk [^Node n]
                (when (and n (not (.containsKey seen n)))
                  (.put seen n true)
                  (cons n (mapcat walk (children-of n)))))]
        (walk root)))))

(defn- all-nodes
  "Walk the hidden main stage as well as any open modal Stage in `Window/getWindows`."
  [^Stage main-stage]
  (let [stages (distinct (cons main-stage
                               (keep (fn [^Window w] (when (instance? Stage w) w))
                                     (Window/getWindows))))]
    (mapcat stage-nodes stages)))

(defn- lookup ^Node [^Stage stage id]
  (some (fn [^Node n] (when (= id (.getId n)) n)) (all-nodes stage)))

(defn- text-of [^Stage stage id]
  (on-fx #(let [n (lookup stage id)] (when (instance? Label n) (.getText ^Label n)))))

(defn- press! [^Stage stage id]
  (on-fx #(let [n (lookup stage id)]
            (when-not (instance? ButtonBase n) (throw (ex-info (str "no button " id) {})))
            (.fire ^ButtonBase n)))
  (settle!))

(defn- enter-text! [^Stage stage id text]
  (on-fx #(let [n (lookup stage id)]
            (when-not (instance? TextField n) (throw (ex-info (str "no text-field " id) {})))
            (.setText ^TextField n (str text))
            (.positionCaret ^TextField n (count (str text)))))
  (settle!))

(defn- showing-titles []
  (on-fx #(into [] (keep (fn [^Window w]
                           (when (and (instance? Stage w) (.isShowing w))
                             (.getTitle ^Stage w))))
                (Window/getWindows))))

(defn- mount! [store errors]
  (let [stage-p (promise)
        {:keys [mounted]} (jvm/start! {:store store
                                       :view core/root
                                       :title "quant smoke"
                                       :width 1040
                                       :height 860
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
        (throw (ex-info "quant stage was not created" {})))))

(defn- checks! [rep]
  (let [errors (atom [])
        disk (atom {})
        _ (core/register! {:machine-id "quant-javafx-smoke-machine"})
        _ (install-memory-storage! disk)
        store (st/create-store {:db (assoc core/initial-db :batch-delay-ms 0)})
        _ (bridge/install! {:manifests [loopback-manifest]
                            :transport-fn (loopback/transport-fn (core/make-backend-contract)
                                                                 {:name "quant-smoke"})
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:quant/backend-status]})
        _ (st/dispatch! store [:licensing/init])
        ^Stage stage (mount! store errors)]
    (try
      (report/check! rep "shell/title" "Quant Desk" (text-of stage "quant-title"))
      (report/check! rep "shell/backend-ready" "Backend: ready" (text-of stage "backend-status"))
      (report/check! rep "licensing/initial-trial" "Licence: Trial (3 free left)"
                     (text-of stage "license-status"))

      ;; 0. Runtime Dark/Light theme toggle syncs Scene fill, stylesheet & secondary button surface
      (let [light-sheets (on-fx #(vec (.getStylesheets (.getScene stage))))]
        (press! stage "toggle-theme")
        (let [dark-pal (core-theme/palette :modern :dark)
              expected-fill (Color/web ^String (:bg-canvas dark-pal))
              expected-btn-bg (Color/web "#21262D")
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
          (report/check! rep "theme/dark-mode" :dark (:theme-mode (st/db store)))
          (report/check! rep "theme/dark-scene-fill" expected-fill actual-fill)
          (report/check! rep "theme/dark-stylesheet-switched"
                         [true [(jfx-theme/stylesheet-uri :modern :dark)]]
                         [(not= light-sheets dark-sheets) dark-sheets])
          (report/check! rep "theme/dark-secondary-button-surface"
                         [true expected-btn-bg true]
                         [blank-inline?
                          btn-fill
                          (and (some? btn-fill) (not= Color/WHITE btn-fill))]))
        (press! stage "toggle-theme")
        (report/check! rep "theme/light-restored" :light (:theme-mode (st/db store))))

      ;; 1. Compound projection
      (press! stage "run-compound")
      (let [expected-comp (core/format-cents (get-in (st/db store) [:compound :result :final_cents]))]
        (report/check! rep "compound/final-rendered" expected-comp (text-of stage "compound-final"))
        (report/check! rep "compound/contributed-rendered" "$85,000.00"
                       (text-of stage "compound-contributed"))

        ;; 2. Monte Carlo 5-batch stream
        (press! stage "run-mc")
        (report/check! rep "mc/progress-complete" "500 / 500 paths (100%)"
                       (text-of stage "mc-progress-text"))
        (report/check! rep "mc/batch-5-mounted" true
                       (on-fx #(instance? Label (lookup stage "mc-batch-5"))))
        (report/check! rep "mc/p50-rendered"
                       (core/format-cents (get-in (st/db store) [:mc :result :p50_cents]))
                       (text-of stage "mc-p50"))

        ;; 3. Metered trial (3 free runs)
        (press! stage "run-stress")
        (report/check! rep "stress/base-matches-compound" expected-comp
                       (text-of stage "stress-final-base"))
        (report/check! rep "licensing/after-use-1" "Licence: Trial (2 free left)"
                       (text-of stage "license-status"))

        (press! stage "run-stress")
        (report/check! rep "licensing/after-use-2" "Licence: Trial (1 free left)"
                       (text-of stage "license-status"))

        (press! stage "run-stress")
        (report/check! rep "licensing/after-use-3" "Licence: Trial (0 free left)"
                       (text-of stage "license-status"))

        ;; Switch preset before the 4th press so auto-resume visibly updates the table
        (press! stage "preset-growth")
        (press! stage "run-stress")
        (report/check! rep "licensing/modal-shown" true
                       (boolean (some #{"Unlock Quant Desk Pro"} (showing-titles))))
        (report/check! rep "licensing/modal-reason"
                       "You have used all free tries of this feature."
                       (text-of stage "license-reason"))
        (report/check! rep "stress/blocked-before-unlock" expected-comp
                       (text-of stage "stress-final-base"))

        ;; 4. Offline ES256 unlock + automatic resume of held gated event
        (enter-text! stage "license-key" core/sample-pro-key)
        (press! stage "license-activate")
        (report/check! rep "licensing/modal-closed" false
                       (boolean (some #{"Unlock Quant Desk Pro"} (showing-titles))))
        (report/check! rep "licensing/pro-unlocked" "Licence: Pro (Demo Quant Desk)"
                       (text-of stage "license-status"))
        (let [growth-base (core/format-cents
                           (:final_cents (first (get-in (st/db store) [:stress :result :scenarios]))))]
          (report/check! rep "stress/resumed-with-growth-preset" true
                         (and (not= expected-comp growth-base)
                              (= growth-base (text-of stage "stress-final-base"))))))

      (report/check! rep "render-errors" [] @errors)
      (finally
        (bridge/stop! :quant)
        (on-fx #(doseq [^Window w (vec (Window/getWindows))]
                  (when (instance? Stage w) (.close ^Stage w))))
        (on-fx #(.close stage))))))

(defn run-smoke! [out]
  (let [started (report/now-ms)
        rep (report/new-report "quant-jvm-smoke" "jvm/javafx")]
    (swap! rep assoc :env (report/host-info))
    (try
      (checks! rep)
      (catch Throwable e (report/error! rep "quant" e) (.printStackTrace e)))
    (let [final (report/finish rep started (report/now-ms))]
      (report/write-json! out final)
      (println (str "quant jvm smoke: " (if (:ok final) "OK" "FAILED")
                    " (" (:checks_passed final) "/" (:checks_total final) " checks) -> " out))
      (if (:ok final) 0 1))))

(defn -main [& [out]]
  (let [code (run-smoke! (or out "verify/out/quant-jvm-smoke.json"))]
    (shutdown-agents)
    (Platform/exit)
    (System/exit code)))
