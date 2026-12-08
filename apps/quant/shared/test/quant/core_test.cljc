(ns quant.core-test
  "Portable Quant Desk tests across Clojure/JVM, ClojureCLR and ClojureDart, plus real
  `QuantBackend.java` stdio subprocess parity checks on JVM and CLR."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.bridge.manifest :as manifest]
            [cloview.bridge.process :as process]
            [cloview.core.store :as st]
            [cloview.core.tree :as t]
            [cloview.licensing :as licensing]
            [quant.core :as core]))

(def ^:private loopback-manifest
  {:manifest_version 1
   :id "quant"
   :name "Quant Loopback"
   :protocol "cloview-bridge/1"
   :command {:default ["unused"]}
   :start "on-launch"})

(defn- install-memory-storage!
  "Register an isolated in-memory `:storage/*` effect backed by `disk-atom`."
  [disk-atom]
  (st/reg-fx :storage/put
             (fn [v _]
               (doseq [p (if (map? v) [v] v)]
                 (swap! disk-atom assoc (:key p) (edn/read-string (pr-str (:value p)))))))
  (st/reg-fx :storage/get
             (fn [{:keys [key on-loaded]} {:keys [dispatch!]}]
               (dispatch! (conj on-loaded (get @disk-atom key)))))
  (st/reg-fx :storage/remove
             (fn [{:keys [key on-removed]} {:keys [dispatch!]}]
               (swap! disk-atom dissoc key)
               (when on-removed (dispatch! on-removed)))))

(defn- boot-loopback!
  ([] (boot-loopback! {}))
  ([{:keys [handler db] :or {db (assoc core/initial-db :batch-delay-ms 0)}}]
   (let [disk (atom {})
         _ (core/register! {:machine-id "quant-unit-test-machine"})
         _ (install-memory-storage! disk)
         s (st/create-store {:db db})]
     (bridge/install! {:manifests [loopback-manifest]
                       :transport-fn (loopback/transport-fn (or handler (core/make-backend-contract))
                                                            {:name "quant-loopback"})
                       :dispatch! (fn [ev] (st/dispatch! s ev))
                       :on-status [:quant/backend-status]})
     (st/dispatch! s [:licensing/init])
     {:store s :disk disk})))

(deftest integer-formatting-and-parsing
  (is (= "$25,000.00" (core/format-cents 2500000)))
  (is (= "$0.05" (core/format-cents 5)))
  (is (= "-$1,234.50" (core/format-cents -123450)))
  (is (= "7.50%" (core/format-bps 750)))
  (is (= "-1.50%" (core/format-bps -150)))
  (is (= 25000 (core/parse-nonneg-int "$25,000" 0)))
  (is (= 99 (core/parse-nonneg-int "bad" 99)))
  (is (= 750 (core/parse-bps "7.5" 0)))
  (is (= 750 (core/parse-bps "7.50%" 0)))
  (is (= -225 (core/parse-bps "-2.25" 0))))

(deftest view-tree-normalizes-cleanly-across-states
  (let [{:keys [store]} (boot-loopback!)]
    (testing "initial state and live Primer Light/Dark theme toggle"
      (let [tree (t/normalize (core/root (st/db store)))]
        (is (empty? (t/problems tree)))
        (is (= "Quant Desk" (get-in (t/find-by-test-id tree "quant-title") [:props :text])))
        (is (= "Backend: ready" (get-in (t/find-by-test-id tree "backend-status") [:props :text])))
        (is (= "Dark Mode" (get-in (t/find-by-test-id tree "toggle-theme") [:props :label]))))
      (st/dispatch! store [:quant/toggle-theme])
      (let [dark-tree (t/normalize (core/root (st/db store)))]
        (is (= :dark (:theme-mode (st/db store))))
        (is (empty? (t/problems dark-tree)))
        (is (= "Light Mode" (get-in (t/find-by-test-id dark-tree "toggle-theme") [:props :label]))))
      (st/dispatch! store [:quant/toggle-theme])
      (is (= :light (:theme-mode (st/db store)))))
    (testing "busy streaming state"
      (let [busy-db (-> (st/db store)
                        (assoc-in [:mc :busy?] true)
                        (assoc-in [:mc :progress] {:done 200 :total 500})
                        (assoc-in [:mc :batches] [{:batch 1 :done 100 :total 500 :sample_terminal_cents 14000000}
                                                  {:batch 2 :done 200 :total 500 :sample_terminal_cents 15200000}]))
            tree (t/normalize (core/root busy-db))]
        (is (empty? (t/problems tree)))
        (is (true? (get-in (t/find-by-test-id tree "run-mc") [:props :disabled?])))
        (is (false? (get-in (t/find-by-test-id tree "cancel-mc") [:props :disabled?])))
        (is (= "200 / 500 paths (40%)" (get-in (t/find-by-test-id tree "mc-progress-text") [:props :text])))))
    (testing "trial-exhausted modal open and Pro-unlocked states"
      (dotimes [_ 4] (st/dispatch! store [:pro/stress-report]))
      (let [modal-tree (t/normalize (core/root (st/db store)))]
        (is (empty? (t/problems modal-tree)))
        (is (= "You have used all free tries of this feature."
               (get-in (t/find-by-test-id modal-tree "license-reason") [:props :text]))))
      (st/dispatch! store [:quant/fill-demo-key])
      (st/dispatch! store [:licensing/activate])
      (let [pro-tree (t/normalize (core/root (st/db store)))]
        (is (empty? (t/problems pro-tree)))
        (is (= "Licence: Pro (Demo Quant Desk)"
               (get-in (t/find-by-test-id pro-tree "license-status") [:props :text])))
        (is (some? (t/find-by-test-id pro-tree "deactivate-license")))))
    (bridge/stop! :quant)))

(deftest compound-and-monte-carlo-via-loopback
  (let [{:keys [store]} (boot-loopback!)]
    (st/dispatch! store [:quant/run-compound])
    (let [comp (get-in (st/db store) [:compound :result])]
      (is (false? (get-in (st/db store) [:compound :busy?])))
      (is (= 8500000 (:contributed_cents comp)))
      (is (> (:final_cents comp) (:contributed_cents comp)))
      (is (= (- (:final_cents comp) (:contributed_cents comp)) (:gain_cents comp)))
      (is (= 10 (count (:yearly comp)))))
    (st/dispatch! store [:quant/run-monte-carlo])
    (let [mc (:mc (st/db store))
          res (:result mc)]
      (is (false? (:busy? mc)))
      (is (= {:done 500 :total 500} (:progress mc)))
      (is (= 5 (count (:batches mc))))
      (is (= [1 2 3 4 5] (mapv :batch (:batches mc))))
      (is (= 500 (:paths res)))
      (is (<= (:p10_cents res) (:p50_cents res) (:p90_cents res))))
    (bridge/stop! :quant)))

(deftest monte-carlo-cancellation-via-loopback
  (let [wire-log (atom [])
        ;; Hold the streaming call in flight so [:quant/cancel-monte-carlo] cancels an active job
        holding-handler (fn [{:keys [id method]} {:keys [notify!]}]
                          (when (= method "quant/monte-carlo")
                            (notify! "$/progress" {:id id :value {:done 100 :total 500}})))
        _ (core/register! {:machine-id "quant-unit-test-machine"})
        disk (atom {})
        _ (install-memory-storage! disk)
        store (st/create-store {:db core/initial-db})]
    (bridge/install! {:manifests [loopback-manifest]
                      :transport-fn (loopback/transport-fn holding-handler {:log wire-log})
                      :dispatch! (fn [ev] (st/dispatch! store ev))
                      :on-status [:quant/backend-status]})
    (st/dispatch! store [:licensing/init])
    (st/dispatch! store [:quant/run-monte-carlo])
    (is (true? (get-in (st/db store) [:mc :busy?])))
    (is (= {:done 100 :total 500} (get-in (st/db store) [:mc :progress])))
    (st/dispatch! store [:quant/cancel-monte-carlo])
    (is (false? (get-in (st/db store) [:mc :busy?])))
    (is (true? (get-in (st/db store) [:mc :cancelled?])))
    (is (nil? (get-in (st/db store) [:mc :error])))
    (is (some #(and (= :out (first %)) (str/includes? (second %) "\"method\":\"$/cancel\"")) @wire-log))
    (bridge/stop! :quant)))

(deftest metered-trial-and-offline-es256-unlock-lifecycle
  (let [backend-calls (atom 0)
        base-handler (core/make-backend-contract)
        counting-handler (fn [msg replies]
                           (when (= "quant/stress-report" (:method msg))
                             (swap! backend-calls inc))
                           (base-handler msg replies))
        {:keys [store]} (boot-loopback! {:handler counting-handler})
        status (fn [] (licensing/status (st/db store) core/stress-feature core/stress-gate))]
    (is (= {:licensed? false :remaining 3 :reason nil} (status)))

    ;; 3 free metered trial runs succeed and decrement remaining uses: 3 -> 2 -> 1 -> 0
    (st/dispatch! store [:pro/stress-report])
    (is (= {:licensed? false :remaining 2 :reason nil} (status)))
    (is (= 1 @backend-calls))
    (is (= 4 (count (get-in (st/db store) [:stress :result :scenarios]))))

    (st/dispatch! store [:pro/stress-report])
    (is (= {:licensed? false :remaining 1 :reason nil} (status)))
    (is (= 2 @backend-calls))

    (st/dispatch! store [:pro/stress-report])
    (is (= {:licensed? false :remaining 0 :reason :trial-exhausted} (status)))
    (is (= 3 @backend-calls))

    ;; 4th run is blocked by the gate and opens the unlock prompt without calling the backend
    (st/dispatch! store [:pro/stress-report])
    (is (= 3 @backend-calls))
    (is (= :trial-exhausted (get-in (st/db store) [:cloview/licensing :prompt :reason])))

    ;; Invalid key shows an explanation and keeps the gate closed
    (st/dispatch! store [:licensing/key-input "CLV1.invalid-demo-key"])
    (st/dispatch! store [:licensing/activate])
    (is (string? (get-in (st/db store) [:cloview/licensing :error])))
    (is (nil? (get-in (st/db store) [:cloview/licensing :license])))
    (is (= 3 @backend-calls))

    ;; Valid ES256 demo key unlocks Pro, closes the modal, and automatically resumes the held 4th run
    (st/dispatch! store [:quant/fill-demo-key])
    (is (= core/sample-pro-key (get-in (st/db store) [:cloview/licensing :key-input])))
    (st/dispatch! store [:licensing/activate])
    (is (true? (:licensed? (status))))
    (is (nil? (get-in (st/db store) [:cloview/licensing :prompt])))
    (is (= "Demo Quant Desk" (get-in (st/db store) [:cloview/licensing :license :licensee])))
    (is (= 4 @backend-calls) "held [:pro/stress-report] resumed automatically after unlock")

    ;; Deactivating clears the licence while keeping the trial exhausted (0 remaining)
    (st/dispatch! store [:licensing/deactivate])
    (is (= {:licensed? false :remaining 0 :reason :trial-exhausted} (status)))
    (bridge/stop! :quant)))

;; ---------------------------------------------------------------------------
;; Real QuantBackend.java subprocess parity test (JVM & CLR)

#?(:cljd nil
   :default
   (do
     (defn- file-exists? [path]
       #?(:cljd nil
          :clj (.isFile (java.io.File. (str path)))
          :cljr (System.IO.File/Exists (str path))))

     (defn- parent-dir [path]
       #?(:cljd nil
          :clj (.getParent (java.io.File. (str path)))
          :cljr (some-> (System.IO.Directory/GetParent (str path)) (.FullName))))

     (defn- env-var [k]
       #?(:cljd nil
          :clj (System/getenv k)
          :cljr (System.Environment/GetEnvironmentVariable k)))

     (defn- find-quant-app-dir []
       (let [cwd #?(:cljd nil
                    :clj (System/getProperty "user.dir")
                    :cljr System.Environment/CurrentDirectory)
             lp (or (env-var "CLOJURE_LOAD_PATH") "")
             starts (into [cwd] (remove str/blank?) (str/split lp #"[;:](?![\\/])"))]
         (some (fn [start]
                 (loop [d start n 0]
                   (when (and d (< n 7))
                     (cond
                       (file-exists? (str d "/backend/backend-manifest.json")) d
                       (file-exists? (str d "/apps/quant/backend/backend-manifest.json")) (str d "/apps/quant")
                       :else (let [p (parent-dir d)]
                               (when (not= p d) (recur p (inc n))))))))
               starts)))

     (defn- java-available? []
       #?(:cljd false
          :clj true
          :cljr (let [win? (= "windows" (process/platform))
                      raw (or (env-var "PATH") (env-var "Path") "")
                      sep (if win? #";" #":")
                      names (if win? ["java.exe"] ["java"])]
                  (boolean
                   (some (fn [dir]
                           (let [d (str/replace dir #"^\"|\"$" "")]
                             (when-not (str/blank? d)
                               (some #(file-exists? (str d "/" %)) names))))
                         (str/split raw sep))))))

     (defn- read-utf8 [path]
       #?(:cljd nil
          :clj (slurp path :encoding "UTF-8")
          :cljr (System.IO.File/ReadAllText (str path) System.Text.Encoding/UTF8)))

     (defn- wait-until [pred timeout-ms]
       (let [step 25
             max-iters (quot timeout-ms step)]
         (loop [i 0]
           (cond
             (pred) true
             (>= i max-iters) false
             :else (do #?(:cljd nil
                          :clj (Thread/sleep step)
                          :cljr (System.Threading.Thread/Sleep (int step)))
                       (recur (inc i)))))))

     (deftest java-backend-parity-over-stdio
       (if-not (java-available?)
         (is true "java not on PATH: skipped")
         (let [app-dir (find-quant-app-dir)]
           (is (some? app-dir) "apps/quant directory located")
           (when app-dir
             (let [disk (atom {})
                   _ (core/register! {:machine-id "quant-java-parity-machine"})
                   _ (install-memory-storage! disk)
                   store (st/create-store {:db (assoc core/initial-db :batch-delay-ms 0)})
                   m (manifest/parse (read-utf8 (str app-dir "/backend/backend-manifest.json")))]
               (try
                 (bridge/install! {:manifests [m]
                                   :vars {:appDir app-dir}
                                   :dispatch! (fn [ev] (st/dispatch! store ev))
                                   :on-status [:quant/backend-status]})
                 (st/dispatch! store [:licensing/init])
                 (is (true? (wait-until #(= :ready (:status (:backend (st/db store)))) 30000))
                     "QuantBackend.java reached :ready")
                 (st/dispatch! store [:quant/run-compound])
                 (st/dispatch! store [:quant/run-monte-carlo])
                 (st/dispatch! store [:pro/stress-report])
                 (is (true? (wait-until #(and (some? (get-in (st/db store) [:compound :result]))
                                              (some? (get-in (st/db store) [:mc :result]))
                                              (some? (get-in (st/db store) [:stress :result])))
                                        20000))
                     "all three Java RPC calls completed")
                 (let [in (:inputs (st/db store))
                       c-params {:principal_cents (:principal-cents in)
                                 :monthly_cents (:monthly-cents in)
                                 :rate_bps (:rate-bps in)
                                 :years (:years in)}
                       mc-params {:principal_cents (:principal-cents in)
                                  :monthly_cents (:monthly-cents in)
                                  :mean_bps (:rate-bps in)
                                  :vol_bps (:vol-bps in)
                                  :years (:years in)
                                  :paths (:paths in)
                                  :batch_delay_ms 0
                                  :seed 42}
                       expected-compound (core/compute-compound c-params)
                       expected-stress (core/compute-stress-report c-params)
                       expected-batches (atom [])
                       expected-mc (core/run-monte-carlo-contract
                                    mc-params
                                    (constantly false)
                                    (fn [b done total sample]
                                      (swap! expected-batches conj {:batch b
                                                                    :done done
                                                                    :total total
                                                                    :sample_terminal_cents sample})))]
                   (is (= expected-compound (get-in (st/db store) [:compound :result])))
                   (is (= expected-mc (get-in (st/db store) [:mc :result])))
                   (is (= @expected-batches (get-in (st/db store) [:mc :batches])))
                   (is (= expected-stress (get-in (st/db store) [:stress :result])))
                   ;; Base Case in stress report equals compound projection final_cents
                   (is (= (:final_cents expected-compound)
                          (:final_cents (first (:scenarios expected-stress))))))
                 (finally
                   (bridge/shutdown-all! 3000))))))))))
