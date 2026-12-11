;; SPDX-License-Identifier: MIT
(ns netledger.core-test
  "NetLedger shared .cljc automated test suite across Clojure/JVM and ClojureCLR:
    1. Test 1 — Grading Oracle, Canonical View Tree Validity & Airspace-Safe HITL Check:
       exact A-F latency boundaries, `t/problems == []` across all tabs, locales & HITL
       states, and strict proof that `:ui/modal` appears 0 times even during `:awaiting-approval`.
    2. Test 2 — Loopback State Machine & Data-Plane `cloview.core.stream` Continuity:
       `$/stream` chunks on `\"log\"` and `\"markdown\"` bypass `app-db` token concatenation,
       `snapshot(N) + subscribe(> N)` preserves exact byte-for-byte continuity across tab
       switches, and `[domain:...]` citation click jumps to Tab 1, highlights the domain,
       and auto-populates the Left-Rail Quick-Edit panel.
    3. Test 3 — Live Go `netledgerd` Subprocess Integration Across All 3 Scenarios & Quick-Edit:
       spawns the real compiled `apps/netledger/backend/out/netledgerd[.exe]` binary over
       `cloview-bridge/1` JSON-RPC 2.0 stdio in an isolated temp workspace, proving all 3
       scenarios plus `replace: true` Quick-Edit inherited group removal & clear.
    4. Test 4 — Zero-Typing Domain Copy/Quick-Edit UX & Trilingual (`:en` / `:zh-Hant` / `:zh-Hans`)
       Localization: verifies 1-click pick, root-domain switch, group toggle + `:replace true`
       save, clipboard copy, domain filter/clear, selectable text + context menus, and complete
       localization across Header, Left Rail, Tabs 1/2/3, and built-in Cloview composites."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.bridge.plot :as plot]
            [cloview.bridge.process :as process]
            [cloview.core.i18n :as i18n]
            [cloview.core.store :as st]
            [cloview.core.stream :as stream]
            [cloview.core.tree :as t]
            [cloview.fx.clipboard :as clipboard]
            [netledger.core :as core]
            [netledger.i18n :as nl-i18n]))

;; ---------------------------------------------------------------------------
;; Cross-host file & process helpers (JVM + ClojureCLR)

(defn- file-exists? [path]
  (when (seq (str (or path "")))
    #?(:clj (.isFile (java.io.File. (str path)))
       :cljr (System.IO.File/Exists (str path)))))

(defn- dir-exists? [path]
  (when (seq (str (or path "")))
    #?(:clj (.isDirectory (java.io.File. (str path)))
       :cljr (System.IO.Directory/Exists (str path)))))

(defn- make-dir! [path]
  #?(:clj (.mkdirs (java.io.File. (str path)))
     :cljr (System.IO.Directory/CreateDirectory (str path))))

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

(defn- find-netledger-app-dir []
  (let [cwd #?(:clj (System/getProperty "user.dir")
               :cljr System.Environment/CurrentDirectory)
        lp (or (env-var "CLOJURE_LOAD_PATH") "")
        starts (into [cwd] (remove str/blank?) (str/split lp #"[;:](?![\\/])"))]
    (some (fn [start]
            (loop [d start n 0]
              (when (and d (< n 7))
                (cond
                  (file-exists? (str d "/backend/backend-manifest.json"))
                  #?(:clj (.getCanonicalPath (java.io.File. (str d)))
                     :cljr (System.IO.Path/GetFullPath (str d)))

                  (file-exists? (str d "/apps/netledger/backend/backend-manifest.json"))
                  #?(:clj (.getCanonicalPath (java.io.File. (str d "/apps/netledger")))
                     :cljr (System.IO.Path/GetFullPath (str d "/apps/netledger")))

                  :else
                  (let [p (parent-dir d)]
                    (when (not= p d) (recur p (inc n))))))))
          starts)))

(defn- wait-until [pred timeout-ms]
  (let [step 30
        max-iters (quot timeout-ms step)]
    (loop [i 0]
      (cond
        (pred) true
        (>= i max-iters) false
        :else (do #?(:clj (Thread/sleep step)
                     :cljr (System.Threading.Thread/Sleep (int step)))
                  (recur (inc i)))))))

(defn- collect-visible-strings
  "Collect every visible text, label, placeholder, and context-menu label across a
  normalized canonical view tree."
  [norm-root]
  (into []
        (mapcat (fn [{:keys [props]}]
                  (concat
                   (keep (fn [k]
                           (let [v (get props k)]
                             (when (and (string? v) (seq v)) v)))
                         [:text :label :placeholder :empty-text])
                   (keep :label (:options props))
                   (keep :label (:context-menu props)))))
        (t/node-seq norm-root)))

;; ---------------------------------------------------------------------------
;; Test 1 — Grading Oracle, Canonical Tree Validity & Airspace-Safe HITL Banner

(deftest test-1-grading-oracle-and-airspace-safe-view-trees
  (core/register!)
  (testing "A-F RTT grading boundaries and eTLD+1 extraction"
    (is (= "A" (core/grade-rtt 0 "ok")))
    (is (= "A" (core/grade-rtt 79 "ok")))
    (is (= "B" (core/grade-rtt 80 "ok")))
    (is (= "B" (core/grade-rtt 250 "ok")))
    (is (= "C" (core/grade-rtt 251 "ok")))
    (is (= "C" (core/grade-rtt 800 "ok")))
    (is (= "D" (core/grade-rtt 801 "ok")))
    (is (= "D" (core/grade-rtt 2500 "ok")))
    (is (= "F" (core/grade-rtt 2501 "ok")))
    (is (= "F" (core/grade-rtt -1 "timeout")))
    (is (= "F" (core/grade-rtt 15 "reset")))
    (is (= "acm.org" (core/extract-etld+1 "dl.acm.org")))
    (is (= "ox.ac.uk" (core/extract-etld+1 "a.ox.ac.uk")))
    (is (= "tsinghua.edu.cn" (core/extract-etld+1 "portal.tsinghua.edu.cn"))))

  (testing "All 3 tabs, all 3 locales, and HITL approval banner normalize with 0 tree problems and 0 :ui/modal nodes"
    (doseq [loc [:en :zh-Hant :zh-Hans]
            tab-id [:ledger :inbox :digest]
            with-patch? [false true]
            mode [:light :dark]]
      (let [db (cond-> (assoc core/initial-db
                              :cloview/locale loc
                              :tab tab-id
                              :theme-mode mode
                              :editing-domain "dl.acm.org"
                              :editing-root-domain "acm.org"
                              :editing-groups #{"cat-research" "intl-route-needed"})
                 with-patch?
                 (assoc :pending-patch {:gate_id "patch-0001"
                                        :target_script "scripts/merge_window.go"
                                        :expected_base_sha256 "9f86d081884c"
                                        :rationale "Support 8-column v2 proxy window"
                                        :dryrun_summary "Verified"
                                        :unified_diff "--- a/scripts/merge_window.go\n+++ b/scripts/merge_window.go\n+AcceptedColumns = \"7,8\""}))
            norm (t/normalize (core/root db))
            probs (t/problems norm)
            modals (filter #(= :ui/modal (:tag %)) (t/node-seq norm))]
        (is (= [] probs) (str "0 tree problems for loc=" loc " tab=" tab-id " patch=" with-patch?))
        (is (= 0 (count modals)) "strictly 0 :ui/modal nodes for WebView2 airspace safety")
        (when with-patch?
          (is (some? (t/find-by-test-id norm "banner-hitl-patch"))
              "inline :cloview/approval-banner present when patch awaits HITL"))))))

;; ---------------------------------------------------------------------------
;; Test 2 — Loopback Workflow, Data-Plane Stream Continuity & Citation Click

(deftest test-2-loopback-workflow-and-stream-seq-continuity
  (core/register!)
  (stream/reset-stream! core/live-log-stream-id)
  (stream/reset-stream! core/digest-stream-id)

  (testing "Atomic snapshot(N) + subscribe(> N) stream continuity across simulated tab switch"
    (let [reg (stream/create-registry)
          sid :test/tab-switch-md
          _ (stream/open! reg sid {:reset? true})
          expected (apply str (map #(str "chunk-" % "\n") (range 1 61)))]
      (doseq [i (range 1 26)]
        (stream/append! reg sid (str "chunk-" i "\n")))
      ;; Simulate mounting Tab 3 mid-stream at chunk 25
      (let [assembled (atom "")
            {:keys [snapshot unsubscribe!]}
            (stream/subscribe! reg sid :tab3-listener
                               (fn [batch]
                                 (swap! assembled str (:text batch ""))))]
        (reset! assembled (:text snapshot ""))
        (doseq [i (range 26 61)]
          (stream/append! reg sid (str "chunk-" i "\n")))
        (unsubscribe!)
        (is (= expected @assembled) "0 dropped and 0 duplicated characters across mid-stream subscribe"))))

  (testing "Loopback contract across Normal, Edge Hallucination, and Format Drift HITL scenarios"
    (let [store (st/create-store {:db core/initial-db})
          manifests [{:manifest_version 1
                      :id "netledger"
                      :name "Loopback NetLedger"
                      :protocol "cloview-bridge/1"
                      :command {:default ["unused"]}
                      :start "on-launch"}]]
      (try
        (bridge/install! {:manifests manifests
                          :transport-fn (loopback/transport-fn
                                         (core/make-loopback-contract)
                                         {:name "netledger-loopback"})
                          :dispatch! (fn [ev] (st/dispatch! store ev))
                          :on-status [:netledger/backend-status]})
        (st/dispatch! store [:netledger/init {}])
        (is (= 13 (count (:rows (st/db store)))))

        ;; Scenario 1: Normal window
        (st/dispatch! store [:netledger/run-window-now])
        (is (str/includes? (:text (stream/snapshot core/digest-stream-id)) "[domain:dl.acm.org]"))
        (is (str/includes? (:text (stream/snapshot core/live-log-stream-id)) "Merged window"))

        ;; Citation click jumps to Tab 1, highlights dl.acm.org, AND populates Left-Rail Quick-Edit
        (st/dispatch! store [:netledger/set-tab :digest])
        (st/dispatch! store [:netledger/on-citation-click {:kind :domain :id "dl.acm.org"}])
        (is (= :ledger (:tab (st/db store))))
        (is (= "dl.acm.org" (:highlighted-domain (st/db store))))
        (is (= "dl.acm.org" (:editing-domain (st/db store))))
        (is (= "acm.org" (:editing-root-domain (st/db store))))
        (is (= #{"cat-research" "intl-route-needed"} (:editing-groups (st/db store))))

        ;; Scenario 2: Edge hallucination -> Cloud audit circuit-break
        (st/dispatch! store [:netledger/set-scenario "edge_hallucination"])
        (st/dispatch! store [:netledger/run-window-now])
        (is (= 1 (get-in (st/db store) [:kpis :audit_rejections_count])))
        (is (nil? (:pending-patch (st/db store))))

        ;; Scenario 3: Format drift -> HITL gate -> Approve -> Rollback
        (st/dispatch! store [:netledger/set-scenario "format_drift_patch"])
        (st/dispatch! store [:netledger/run-window-now])
        (is (some? (:pending-patch (st/db store))))
        (st/dispatch! store [:netledger/approve-patch])
        (is (nil? (:pending-patch (st/db store))))
        (is (true? (:has-backup? (st/db store))))
        (st/dispatch! store [:netledger/rollback-patch])
        (is (str/includes? (get-in (st/db store) [:notice :text]) "Rolled back"))
        (finally
          (bridge/shutdown-all! 0))))))

;; ---------------------------------------------------------------------------
;; Test 3 — Live Go `netledgerd` Subprocess Integration & All-3-Scenario Parity

(deftest test-3-live-go-netledgerd-subprocess-all-scenarios
  (let [app-dir (find-netledger-app-dir)
        win? (= "windows" (process/platform))
        bin-path (when app-dir
                   (str app-dir "/backend/out/" (if win? "netledgerd.exe" "netledgerd")))
        stamp #?(:clj (System/currentTimeMillis)
                 :cljr (System.Environment/TickCount64))
        ws-root (str (str/replace (temp-dir) "\\" "/") "/cloview-netledger-live-" stamp)
        ws-dir (str ws-root "/workspace")]
    (is (some? app-dir) "apps/netledger directory located")
    (is (file-exists? bin-path) (str "compiled Go binary exists at " bin-path))
    (when (and app-dir (file-exists? bin-path))
      (make-dir! ws-dir)
      (core/register!)
      (stream/reset-stream! core/live-log-stream-id)
      (stream/reset-stream! core/digest-stream-id)
      (let [store (st/create-store {:db core/initial-db})
            manifests (core/make-manifests {:workspace-dir ws-dir
                                            :win-cmd [bin-path "--workspace" ws-dir]
                                            :default-cmd [bin-path "--workspace" ws-dir]})]
        (try
          (bridge/install! {:manifests manifests
                            :vars {:appDir app-dir
                                   :dataDir ws-root
                                   :tempDir ws-root}
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:netledger/backend-status]})
          (st/dispatch! store [:netledger/init {}])

          ;; 1. Wait for seeded workspace snapshot (>= 24 domains) + 2 rendered 2x PNG plots
          (is (true? (wait-until
                      #(let [db (st/db store)]
                         (and (>= (count (:rows db)) 24)
                              (= :ready (:status (plot/plot-state db :grade-bars)))
                              (= :ready (:status (plot/plot-state db :rtt-top)))))
                      20000))
              "netledgerd seeded workspace and rendered both latency PNG charts")

          (let [db0 (st/db store)
                g-im (:image (plot/plot-state db0 :grade-bars))
                t-im (:image (plot/plot-state db0 :rtt-top))
                acm-row (some #(when (= "dl.acm.org" (:domain %)) %) (:rows db0))]
            (is (png-header-valid? (:path g-im)) "grade_bars valid 8-byte PNG")
            (is (png-header-valid? (:path t-im)) "rtt_top_domains valid 8-byte PNG")
            (is (= 5 (count (get-in g-im [:coordmap :panels 0 :items]))))
            (is (= "acm.org" (:root_domain acm-row)) "Go snapshot exposes computed eTLD+1 root_domain"))

          ;; 2. Scenario 1 ("normal"): <600-tok Edge audit, 0 Cloud calls, folded eTLD+1 roots, streamed digest
          (st/dispatch! store [:netledger/run-window-now])
          (is (true? (wait-until
                      #(let [db (st/db store)]
                         (and (not (:batch-running? db))
                              (some (fn [it] (= "googlevideo.com" (:root_domain it))) (:inbox db))
                              (some (fn [it] (= "ox.ac.uk" (:root_domain it))) (:inbox db))))
                      20000))
              "normal window merged and folded googlevideo.com & ox.ac.uk into inbox")

          (is (str/includes? (:text (stream/snapshot core/digest-stream-id)) "[domain:")
              "Data-Plane digest stream received interactive [domain:...] chips from netledgerd")
          (is (str/includes? (:text (stream/snapshot core/live-log-stream-id)) "Merged")
              "Data-Plane live-log stream received daemon batch logs")

          ;; Verify monotonic worst_rtt_ms on dl.acm.org (seeded 2890ms [F] preserved after 1790ms [D] sample!)
          ;; and explicit ledger/reset-worst-baseline!
          (let [acm-before (some #(when (= "dl.acm.org" (:domain %)) %) (:rows (st/db store)))]
            (is (= 1790 (:last_rtt_ms acm-before)))
            (is (= 2890 (:worst_rtt_ms acm-before)) "worst_rtt_ms preserved monotonically across normal merge")
            (st/dispatch! store [:netledger/reset-domain-baseline "dl.acm.org"])
            (is (true? (wait-until
                        #(= 1790 (:worst_rtt_ms (some (fn [r] (when (= "dl.acm.org" (:domain r)) r))
                                                      (:rows (st/db store)))))
                        10000))
                "Reset Worst Baseline updated dl.acm.org worst_rtt_ms to 1790"))

          ;; Verify Quick-Edit replace:true removes inherited cat-research from dl.acm.org on live Go netledgerd!
          (st/dispatch! store [:netledger/pick-domain "dl.acm.org"])
          (is (= #{"cat-research" "intl-route-needed"} (:editing-groups (st/db store))))
          (st/dispatch! store [:netledger/toggle-editing-group "cat-research" false])
          (st/dispatch! store [:netledger/save-editing-groups])
          (is (true? (wait-until
                      #(= ["intl-route-needed"]
                          (:groups (some (fn [r] (when (= "dl.acm.org" (:domain r)) r))
                                         (:rows (st/db store)))))
                      10000))
              "Quick-Edit save-editing-groups with replace:true removed inherited cat-research via Go netledgerd")

          ;; Verify non-binding inbox/suggest-categories (0 disk changes to groups/intl-route-needed.txt)
          ;; followed by Commit Selected Groups + Export Ruleset!
          (let [intl-file (str ws-dir "/groups/intl-route-needed.txt")
                before-intl-txt (read-utf8 intl-file)]
            (st/dispatch! store [:netledger/suggest-inbox-categories])
            (is (true? (wait-until #(pos? (count (:inbox-selections (st/db store)))) 10000)))
            (is (= before-intl-txt (read-utf8 intl-file))
                "Suggest Categories MUST NOT mutate groups/*.txt on disk before human Commit")

            (st/dispatch! store [:netledger/commit-inbox-groups])
            (is (true? (wait-until #(empty? (:inbox (st/db store))) 10000))
                "Commit Selected Groups classified all inbox roots and cleared inbox")
            (is (str/includes? (read-utf8 intl-file) "ox.ac.uk")
                "ox.ac.uk written to groups/intl-route-needed.txt after Commit")

            (st/dispatch! store [:netledger/set-export-group "intl-route-needed"])
            (st/dispatch! store [:netledger/export-ruleset])
            (is (true? (wait-until #(file-exists? (str ws-dir "/exports/intl-route-needed-clash.yaml")) 10000)))
            (is (str/includes? (read-utf8 (str ws-dir "/exports/intl-route-needed-clash.yaml")) "+.ox.ac.uk"))
            (is (str/includes? (read-utf8 (str ws-dir "/exports/intl-route-needed-adguard.txt")) "||ox.ac.uk^")))

          ;; 3. Scenario 2 ("edge_hallucination"): Cloud request_audit REJECT_EDGE_HALLUCINATION circuit-break!
          (st/dispatch! store [:netledger/set-scenario "edge_hallucination"])
          (is (true? (wait-until #(= "edge_hallucination" (get-in (st/db store) [:collector :active_scenario])) 10000)))
          (st/dispatch! store [:netledger/run-window-now])
          (is (true? (wait-until
                      #(and (not (:batch-running? (st/db store)))
                            (= 1 (get-in (st/db store) [:kpis :audit_rejections_count])))
                      15000))
              "Cloud pre-flight gate circuit-broke Edge Punycode false alarm")
          (is (file-exists? (str ws-dir "/logs/audit-rejections.jsonl")))
          (is (str/includes? (read-utf8 (str ws-dir "/logs/audit-rejections.jsonl")) "REJECT_EDGE_HALLUCINATION"))

          ;; 4. Scenario 3 ("format_drift_patch"): Script immutability before approve -> .bak swap -> rollback!
          (let [script-file (str ws-dir "/scripts/merge_window.go")
                initial-script (read-utf8 script-file)]
            (st/dispatch! store [:netledger/set-scenario "format_drift_patch"])
            (is (true? (wait-until #(= "format_drift_patch" (get-in (st/db store) [:collector :active_scenario])) 10000)))
            (st/dispatch! store [:netledger/run-window-now])
            (is (true? (wait-until #(some? (:pending-patch (st/db store))) 15000))
                "format_drift_patch suspended Step 2 in awaiting_hitl_approval")
            (is (= initial-script (read-utf8 script-file))
                "PRD-010: production scripts/merge_window.go 0 bytes changed before patch/approve!")

            ;; Human approves patch -> creates .bak & replays 8-col window merge (cloudflare-ipfs.com)
            (st/dispatch! store [:netledger/approve-patch])
            (is (true? (wait-until
                        #(and (nil? (:pending-patch (st/db store)))
                              (:has-backup? (st/db store))
                              (some (fn [r] (= "cdn1.cloudflare-ipfs.com" (:domain r)))
                                    (:rows (st/db store))))
                        15000))
                "patch/approve backed up .bak, swapped v2 script, and replayed 8-column merge")
            (is (not= initial-script (read-utf8 script-file)))
            (is (dir-exists? (str ws-dir "/scripts/backups")))

            ;; Human clicks Rollback .bak -> restores exact initial production script!
            (st/dispatch! store [:netledger/rollback-patch])
            (is (true? (wait-until #(= initial-script (read-utf8 script-file)) 10000))
                "patch/rollback restored exact initial production script bytes"))
          (finally
            (bridge/shutdown-all! 3000)
            (wait-until #(contains? #{nil :idle :stopped} (bridge/status :netledger)) 5000)))))))

;; ---------------------------------------------------------------------------
;; Test 4 — Zero-Typing Domain Copy/Quick-Edit UX & Trilingual Localization

(deftest test-4-zero-typing-domain-ux-and-trilingual-i18n
  (core/register!)
  (clipboard/reset-memory-clipboard!)
  (let [rpc-calls (atom [])
        store (st/create-store {:db core/initial-db})
        manifests [{:manifest_version 1
                    :id "netledger"
                    :name "Loopback UX & i18n"
                    :protocol "cloview-bridge/1"
                    :command {:default ["unused"]}
                    :start "on-launch"}]]
    (try
      (bridge/install! {:manifests manifests
                        :transport-fn (loopback/transport-fn
                                       (core/make-loopback-contract
                                        {:on-call (fn [m p] (swap! rpc-calls conj [m p]))})
                                       {:name "netledger-ux-i18n"})
                        :dispatch! (fn [ev] (st/dispatch! store ev))
                        :on-status [:netledger/backend-status]})
      (st/dispatch! store [:netledger/init {}])

      (testing "1-click Pick/Edit, Use Root, Toggle Groups, and Save with :replace true"
        (st/dispatch! store [:netledger/pick-domain "dl.acm.org"])
        (let [db (st/db store)]
          (is (= "dl.acm.org" (:editing-domain db)))
          (is (= "acm.org" (:editing-root-domain db)))
          (is (= #{"cat-research" "intl-route-needed"} (:editing-groups db)))
          (is (= "intl-route-needed" (:export-group db))))

        ;; Top slow domain bar click also populates Quick-Edit
        (st/dispatch! store [:netledger/on-top-domain-click {:item {:label "api.github.com"}}])
        (is (= "api.github.com" (:editing-domain (st/db store))))
        (is (= "github.com" (:editing-root-domain (st/db store))))
        (is (= #{"cat-research" "cat-work"} (:editing-groups (st/db store))))

        ;; Switch back to dl.acm.org, remove cat-research, add cat-work, and save
        (st/dispatch! store [:netledger/pick-domain "dl.acm.org"])
        (st/dispatch! store [:netledger/toggle-editing-group "cat-research" false])
        (st/dispatch! store [:netledger/toggle-editing-group "cat-work" true])
        (is (= #{"cat-work" "intl-route-needed"} (:editing-groups (st/db store))))
        (is (= "cat-work" (:export-group (st/db store))))

        (reset! rpc-calls [])
        (st/dispatch! store [:netledger/save-editing-groups])
        (let [classify-call (some #(when (= "ledger/classify" (first %)) (second %)) @rpc-calls)
              updated-row (some #(when (= "dl.acm.org" (:domain %)) %) (:rows (st/db store)))]
          (is (= {:domain "dl.acm.org"
                  :groups ["cat-work" "intl-route-needed"]
                  :replace true}
                 classify-call))
          (is (= ["cat-work" "intl-route-needed"] (:groups updated-row))))

        ;; Use Root Domain helper switches target from dl.acm.org -> acm.org
        (st/dispatch! store [:netledger/use-editing-root-domain])
        (is (= "acm.org" (:editing-domain (st/db store))))

        ;; Clear groups -> Save unclassifies cleanly
        (st/dispatch! store [:netledger/pick-domain "dl.acm.org"])
        (st/dispatch! store [:netledger/clear-editing-groups])
        (is (= #{} (:editing-groups (st/db store))))
        (st/dispatch! store [:netledger/save-editing-groups])
        (is (= [] (:groups (some #(when (= "dl.acm.org" (:domain %)) %) (:rows (st/db store)))))))

      (testing "1-click Copy Domain to clipboard & Filter / Clear Search"
        (st/dispatch! store [:netledger/copy-domain "dl.acm.org"])
        (is (= "dl.acm.org" (clipboard/last-copied-text)))
        (is (str/includes? (get-in (st/db store) [:notice :text]) "dl.acm.org"))

        (st/dispatch! store [:netledger/filter-by-domain "dl.acm.org"])
        (is (= "dl.acm.org" (:search (st/db store))))
        (st/dispatch! store [:netledger/set-search ""])
        (is (= "" (:search (st/db store)))))

      (testing "Selectable domain text & desktop right-click context menus in Tab 1 and Tab 2"
        (let [norm-t1 (t/normalize (core/root (assoc (st/db store) :tab :ledger)))
              dom-node (t/find-by-test-id norm-t1 "ledger-domain-dl.acm.org")
              card-node (t/find-by-test-id norm-t1 "ledger-card-dl.acm.org")
              norm-t2 (t/normalize (core/root (assoc (st/db store) :tab :inbox)))
              inb-dom (t/find-by-test-id norm-t2 "inbox-domain-ox.ac.uk")
              inb-samp (t/find-by-test-id norm-t2 "inbox-samples-ox.ac.uk")
              inb-card (t/find-by-test-id norm-t2 "inbox-card-ox.ac.uk")]
          (is (true? (get-in dom-node [:props :selectable?])))
          (is (= 5 (count (get-in dom-node [:props :context-menu]))))
          (is (= 5 (count (get-in card-node [:props :context-menu]))))
          (is (true? (get-in inb-dom [:props :selectable?])))
          (is (true? (get-in inb-samp [:props :selectable?])))
          (is (= 3 (count (get-in inb-dom [:props :context-menu]))))
          (is (= 3 (count (get-in inb-card [:props :context-menu]))))))

      (testing "Trilingual switching (:en -> :zh-Hant -> :zh-Hans) across all tabs, composites, and neutral labels"
        ;; Locale switcher strictly uses neutral self-named script labels with 0 region suffixes
        (is (= [{:id :en :label "English"}
                {:id :zh-Hant :label "繁體中文"}
                {:id :zh-Hans :label "简体中文"}]
               i18n/default-locale-options))

        ;; Switch to :zh-Hant via :netledger/set-locale
        (st/dispatch! store [:netledger/set-locale :zh-Hant])
        (is (= :zh-Hant (:cloview/locale (st/db store))))
        (is (= (nl-i18n/window-title :zh-Hant) (:cloview/title (st/db store))))
        (doseq [tab-id [:ledger :inbox :digest]]
          (let [norm (t/normalize (core/root (assoc (st/db store) :tab tab-id)))
                all-strs (collect-visible-strings norm)
                joined (str/join "\n" all-strs)]
            (is (not (re-find #"\[[a-z-]+/[a-z0-9-]+\]" joined))
                (str "0 missing-key placeholders in :zh-Hant on tab " tab-id))
            (is (not (str/includes? joined "(香港)")))
            (is (not (str/includes? joined "(中国)")))
            (when (= tab-id :ledger)
              (is (str/includes? joined "已完成 0/4 步") "built-in task-steps localized in :zh-Hant")
              (is (str/includes? joined "[-] 收起") "built-in collapsible-drawer localized in :zh-Hant")
              (is (str/includes? joined "選定域名快速編輯"))
              (is (str/includes? joined "儲存分組"))
              (is (str/includes? joined "域名台賬"))
              (is (str/includes? joined "複製域名至剪貼簿")))))

        ;; Switch to :zh-Hans via :cloview/set-locale (verifying i18n/register! on-change hook)
        (st/dispatch! store [:cloview/set-locale :zh-Hans])
        (is (= :zh-Hans (:cloview/locale (st/db store))))
        (is (= (nl-i18n/window-title :zh-Hans) (:cloview/title (st/db store))))
        (doseq [tab-id [:ledger :inbox :digest]]
          (let [norm (t/normalize (core/root (assoc (st/db store) :tab tab-id)))
                all-strs (collect-visible-strings norm)
                joined (str/join "\n" all-strs)]
            (is (not (re-find #"\[[a-z-]+/[a-z0-9-]+\]" joined))
                (str "0 missing-key placeholders in :zh-Hans on tab " tab-id))
            (is (not (str/includes? joined "(香港)")))
            (is (not (str/includes? joined "(中国)")))
            (when (= tab-id :ledger)
              (is (str/includes? joined "已完成 0/4 步") "built-in task-steps localized in :zh-Hans")
              (is (str/includes? joined "[-] 收起") "built-in collapsible-drawer localized in :zh-Hans")
              (is (str/includes? joined "选定域名快速编辑"))
              (is (str/includes? joined "保存分组"))
              (is (str/includes? joined "域名台账"))
              (is (str/includes? joined "复制域名至剪贴板")))))

        ;; Restore :en
        (st/dispatch! store [:netledger/set-locale :en])
        (is (= :en (:cloview/locale (st/db store))))
        (is (= (nl-i18n/window-title :en) (:cloview/title (st/db store)))))
      (finally
        (bridge/shutdown-all! 0)))))
