(ns netledger.core
  "NetLedger: Edge-Cloud Network Flow & Plain-Text Domain Ledger Watchdog (Stage 4A).
  Shared .cljc desktop workbench rendered natively on JavaFX (Clojure/JVM) and WPF
  (ClojureCLR), driving the zero-CGO Go Mode B daemon (`netledgerd`) over `cloview-bridge/1`
  JSON-RPC 2.0 stdio.

  Architectural invariants demonstrated:
    - Control Plane (`cloview.core.store`) vs Data Plane (`cloview.core.stream`) physical
      separation: `$/stream` chunks on `\"log\"` and `\"markdown\"` channels route directly
      into `cloview.core.stream/append!` (`:netledger/live-log` and `:netledger/digest-stream`)
      without concatenating tokens in `app-db`.
    - Airspace-safe inline Human-in-the-Loop governance: staged `tool_patch` script updates
      render inside `:cloview/approval-banner` + `:cloview/diff-preview` with zero `:ui/modal`
      overlays (eliminating Win32 `WebView2` HWND airspace occlusion on Windows WPF).
    - Clickable `A-F` latency bar chart (`:ui/interactive-plot` via `cloview.bridge.plot`)
      filtering the ledger, folded `eTLD+1` new-domain triage inbox, and `[domain:<name>]`
      citation chips inside `:ui/stream-view` / `:ui/markdown-view` jumping back to Tab 1."
  (:require [clojure.string :as str]
            [cloview.bridge.manifest :as manifest]
            [cloview.bridge.plot :as plot]
            [cloview.core.components :as comps]
            [cloview.core.memo :as memo]
            [cloview.core.order :as order]
            [cloview.core.plot :as cplot]
            [cloview.core.store :as st]
            [cloview.core.stream :as stream]
            [cloview.core.text :as text]
            [cloview.core.theme :as theme]))

;; ---------------------------------------------------------------------------
;; Constants, options & Mode B manifest builder

(def live-log-stream-id :netledger/live-log)
(def digest-stream-id :netledger/digest-stream)

(def standard-groups
  ["intl-route-needed"
   "risk-fraud-ads"
   "risk-adult"
   "cat-work"
   "cat-research"
   "cat-game"
   "cat-entertainment"])

(def grade-filter-options
  [{:id "All" :label "All"}
   {:id "A"   :label "A"}
   {:id "B"   :label "B"}
   {:id "C"   :label "C"}
   {:id "D"   :label "D"}
   {:id "F"   :label "F"}])

(def group-filter-options
  (into [{:id "All" :label "All"}]
        (map (fn [g] {:id g :label g}))
        standard-groups))

(def inbox-group-chip-options
  (mapv (fn [g] {:id g :label g}) standard-groups))

(def scenario-options
  [{:value "normal"             :label "Normal Window"}
   {:value "edge_hallucination" :label "Edge Hallucination -> Reject"}
   {:value "format_drift_patch" :label "Format Drift -> Patch HITL"}])

(def model-preset-options
  [{:value "builtin-sim" :label "builtin-sim"}
   {:value "qwen2.5:3b"  :label "Qwen2.5-3B"}
   {:value "phi4-mini"   :label "Phi-4-mini"}])

(def default-skills
  [{:name "latency-health-diagnosis"
    :title "30-Min Latency Health & International Route Diagnosis"
    :schedule_default true}
   {:name "browsing-focus-digest"
    :title "Work / Research / Entertainment Focus & Drift Digest"
    :schedule_default false}
   {:name "unknown-domain-triage"
    :title "Folded eTLD+1 Inbox & Tracker Risk Triage"
    :schedule_default false}])

(def plot-grade-size {:width 445 :height 205})
(def plot-top-size   {:width 445 :height 205})

(defn make-manifests
  "Build the Mode B manifest for `netledgerd` (`apps/netledger/backend/out/netledgerd[.exe]`).
  Supports `:workspace-dir`, `:win-cmd`, and `:default-cmd` overrides for tests."
  ([] (make-manifests {}))
  ([{:keys [workspace-dir win-cmd default-cmd start-mode]}]
   (let [ws (or workspace-dir "${dataDir}/netledger/workspace")]
     [(manifest/normalize
       {:manifest_version 1
        :id "netledger"
        :name "NetLedger Go Edge-Cloud Watchdog"
        :protocol "cloview-bridge/1"
        :command {:windows (or win-cmd
                               ["${appDir}/backend/out/netledgerd.exe" "--workspace" ws])
                  :default (or default-cmd
                               ["${appDir}/backend/out/netledgerd" "--workspace" ws])}
        :cwd "${appDir}"
        :env {"NETLEDGER_DATA_DIR" "${dataDir}/netledger"
              "NETLEDGER_TEMP_DIR" "${tempDir}/netledger"
              "NETLEDGER_WORKSPACE_DIR" ws}
        :start (or start-mode "on-launch")
        :startup_timeout_ms 15000
        :request_timeout_ms 120000
        :shutdown_timeout_ms 3000
        :restart {:policy "on-crash" :max_restarts 3 :window_ms 60000}
        :max_message_bytes 16777216})])))

;; ---------------------------------------------------------------------------
;; Pure formatting & grading helpers (100% JVM + CLR portable, zero (str double))

(defn grade-rtt
  "Latency grading rubric orthogonal to session duration (`end_ts - start_ts`)."
  [rtt-ms status]
  (let [r (long (or rtt-ms -1))
        st (str (or status "ok"))]
    (cond
      (or (not= st "ok") (neg? r) (> r 2500)) "F"
      (< r 80) "A"
      (<= r 250) "B"
      (<= r 800) "C"
      :else "D")))

(defn grade-rank [g]
  (case (text/ascii-upper (str (or g "F")))
    "A" 1
    "B" 2
    "C" 3
    "D" 4
    5))

(defn grade->tone [g]
  (case (text/ascii-upper (str (or g "")))
    "A" :success
    "B" :accent
    "C" :neutral
    "D" :warning
    "F" :danger
    :neutral))

(defn format-rtt-badge [rtt-ms grade]
  (let [r (long (or rtt-ms -1))
        g (text/ascii-upper (str (or grade "F")))]
    (if (neg? r)
      (str "FAIL [" g "]")
      (str r " ms [" g "]"))))

(defn short-sha [sha]
  (let [s (str (or sha ""))]
    (if (> (count s) 12) (subs s 0 12) s)))

(defn default-task-steps []
  [{:id :step-1
    :title "1. Window Format Audit & Merge"
    :subtitle "Ready (< 600 tok Edge micro-context)"
    :status :pending}
   {:id :step-2
    :title "2. Cloud Pre-Flight Gate & Patch"
    :subtitle "Standby (untrusted tag fence + HITL lock)"
    :status :pending}
   {:id :step-3
    :title "3. eTLD+1 Inbox Folding"
    :subtitle "Standby (PSL subdomain storm folding)"
    :status :pending}
   {:id :step-4
    :title "4. Local Skill Health Digest"
    :subtitle "Standby (Data-Plane stream)"
    :status :pending}])

(defn- selected-single-grade [grade-set]
  (let [clean (disj (set grade-set) "All")]
    (if (= 1 (count clean))
      (first clean)
      "ALL")))

(defn grade-bars-plot-spec [db]
  {:id :grade-bars
   :backend :netledger
   :plot "grade_bars"
   :data {}
   :options {:theme (name (:theme-mode db :light))
             :selected_grade (selected-single-grade (:selected-grades db #{"All"}))}
   :width (:width plot-grade-size)
   :height (:height plot-grade-size)
   :scale 2
   :format "png"})

(defn rtt-top-plot-spec [db]
  {:id :rtt-top
   :backend :netledger
   :plot "rtt_top_domains"
   :data {}
   :options {:theme (name (:theme-mode db :light))
             :selected_grade (selected-single-grade (:selected-grades db #{"All"}))}
   :width (:width plot-top-size)
   :height (:height plot-top-size)
   :scale 2
   :format "png"})

(defn- plot-refresh-vec [db]
  [(grade-bars-plot-spec db)
   (rtt-top-plot-spec db)])

(defn- snapshot-call-spec []
  {:backend :netledger
   :method "ledger/snapshot"
   :params {}
   :on-success [:netledger/snapshot-loaded]
   :on-failure [:netledger/rpc-failed "Snapshot"]})

;; ---------------------------------------------------------------------------
;; Deterministic Pure-.cljc Loopback Contract (for unit tests & off-screen GUI smokes)

(def ^:private loopback-initial-rows
  [{:domain "api.github.com" :first_seen_ts "2026-11-02T08:15:00Z" :last_seen_ts "2026-12-09T20:55:00Z"
    :last_rtt_ms 132 :last_grade "B" :worst_rtt_ms 420 :worst_grade "C" :sample_count 318 :fail_count 1
    :last_route "PROXY:HK-IPLC" :groups ["cat-research" "cat-work"]}
   {:domain "api.semanticscholar.org" :first_seen_ts "2026-11-10T11:20:00Z" :last_seen_ts "2026-12-09T20:42:00Z"
    :last_rtt_ms 1480 :last_grade "D" :worst_rtt_ms 2640 :worst_grade "F" :sample_count 44 :fail_count 5
    :last_route "DIRECT" :groups ["cat-research" "intl-route-needed"]}
   {:domain "archive.blocked-research.org" :first_seen_ts "2026-12-08T14:05:00Z" :last_seen_ts "2026-12-09T20:48:00Z"
    :last_rtt_ms -1 :last_grade "F" :worst_rtt_ms -1 :worst_grade "F" :sample_count 9 :fail_count 9
    :last_route "DIRECT" :groups []}
   {:domain "arxiv.org" :first_seen_ts "2026-11-01T09:00:00Z" :last_seen_ts "2026-12-09T20:51:00Z"
    :last_rtt_ms 168 :last_grade "B" :worst_rtt_ms 1920 :worst_grade "D" :sample_count 127 :fail_count 2
    :last_route "PROXY:SG-Academic" :groups ["cat-research" "intl-route-needed"]}
   {:domain "cdn.steamstatic.com" :first_seen_ts "2026-11-05T21:00:00Z" :last_seen_ts "2026-12-09T19:40:00Z"
    :last_rtt_ms 48 :last_grade "A" :worst_rtt_ms 185 :worst_grade "B" :sample_count 92 :fail_count 0
    :last_route "DIRECT" :groups ["cat-game"]}
   {:domain "clojure.org" :first_seen_ts "2026-11-04T10:12:00Z" :last_seen_ts "2026-12-09T20:30:00Z"
    :last_rtt_ms 195 :last_grade "B" :worst_rtt_ms 540 :worst_grade "C" :sample_count 64 :fail_count 0
    :last_route "PROXY:JP-Edge" :groups ["cat-research"]}
   {:domain "dl.acm.org" :first_seen_ts "2026-11-12T15:10:00Z" :last_seen_ts "2026-12-09T20:38:00Z"
    :last_rtt_ms 1845 :last_grade "D" :worst_rtt_ms 2890 :worst_grade "F" :sample_count 28 :fail_count 4
    :last_route "DIRECT" :groups ["cat-research" "intl-route-needed"]}
   {:domain "doubleclick.net" :first_seen_ts "2026-11-08T12:00:00Z" :last_seen_ts "2026-12-09T20:18:00Z"
    :last_rtt_ms -1 :last_grade "F" :worst_rtt_ms 2750 :worst_grade "F" :sample_count 73 :fail_count 61
    :last_route "DIRECT" :groups ["risk-fraud-ads"]}
   {:domain "feishu.cn" :first_seen_ts "2026-11-01T08:00:00Z" :last_seen_ts "2026-12-09T20:59:00Z"
    :last_rtt_ms 24 :last_grade "A" :worst_rtt_ms 92 :worst_grade "B" :sample_count 840 :fail_count 0
    :last_route "DIRECT" :groups ["cat-work"]}
   {:domain "github.com" :first_seen_ts "2026-11-01T08:10:00Z" :last_seen_ts "2026-12-09T20:56:00Z"
    :last_rtt_ms 118 :last_grade "B" :worst_rtt_ms 390 :worst_grade "C" :sample_count 512 :fail_count 1
    :last_route "PROXY:HK-IPLC" :groups ["cat-research" "cat-work"]}
   {:domain "nature.com" :first_seen_ts "2026-11-18T13:20:00Z" :last_seen_ts "2026-12-09T18:45:00Z"
    :last_rtt_ms 485 :last_grade "C" :worst_rtt_ms 890 :worst_grade "D" :sample_count 19 :fail_count 0
    :last_route "DIRECT" :groups ["cat-research"]}
   {:domain "pkg.go.dev" :first_seen_ts "2026-11-02T09:40:00Z" :last_seen_ts "2026-12-09T20:52:00Z"
    :last_rtt_ms 96 :last_grade "B" :worst_rtt_ms 245 :worst_grade "B" :sample_count 145 :fail_count 0
    :last_route "PROXY:HK-IPLC" :groups ["cat-research" "cat-work"]}
   {:domain "telemetry.example-ads.net" :first_seen_ts "2026-11-11T06:15:00Z" :last_seen_ts "2026-12-09T20:49:00Z"
    :last_rtt_ms 295 :last_grade "C" :worst_rtt_ms 670 :worst_grade "C" :sample_count 112 :fail_count 0
    :last_route "DIRECT" :groups ["risk-fraud-ads"]}])

(def ^:private loopback-initial-inbox
  [{:root_domain "blocked-research.org"
    :first_seen_ts "2026-12-08T14:05:00Z"
    :sub_count 1
    :sample_subdomains ["archive.blocked-research.org"]
    :last_rtt_ms -1
    :worst_rtt_ms -1
    :worst_grade "F"
    :hints ["[candidate:intl-route]"]}
   {:root_domain "ox.ac.uk"
    :first_seen_ts "2026-12-10T10:27:00Z"
    :sub_count 2
    :sample_subdomains ["a.ox.ac.uk" "b.ox.ac.uk"]
    :last_rtt_ms 1640
    :worst_rtt_ms 1640
    :worst_grade "D"
    :hints ["[candidate:intl-route]"]}])

(def ^:private loopback-sample-diff
  (str "--- a/scripts/merge_window.go\n"
       "+++ b/scripts/merge_window.go\n"
       "@@ -1,11 +1,11 @@\n"
       " package main\n"
       "-\tAcceptedColumns          = \"7\"\n"
       "-\tStripTrailingRulePayload = false\n"
       "+\tAcceptedColumns          = \"7,8\"\n"
       "+\tStripTrailingRulePayload = true\n"
       " \tMonotonicWorst           = true"))

(defn- loopback-grade-coordmap [rows w h]
  (let [left 46.0
        right (- (double w) 16.0)
        top 30.0
        bottom (- (double h) 34.0)
        grades ["A" "B" "C" "D" "F"]
        counts (reduce (fn [m r]
                         (let [g (text/ascii-upper (str (:last_grade r "F")))]
                           (update m g (fnil inc 0))))
                       {"A" 0 "B" 0 "C" 0 "D" 0 "F" 0}
                       rows)
        max-c (max 4 (reduce max 0 (vals counts)))
        y-top (* 1.18 (double max-c))
        x-min 0.4
        x-max 5.6
        map-x (fn [xv] (+ left (* (/ (- (double xv) x-min) (- x-max x-min)) (- right left))))
        map-y (fn [yv] (- bottom (* (/ (double yv) y-top) (- bottom top))))
        items (into []
                    (map-indexed
                     (fn [idx g]
                       (let [pos (double (inc idx))
                             cnt (long (get counts g 0))
                             bx0 (map-x (- pos 0.32))
                             bx1 (map-x (+ pos 0.32))
                             by1 (map-y 0.0)
                             by0 (if (pos? cnt) (map-y cnt) (+ top (* 0.65 (- bottom top))))]
                         {:index (inc idx)
                          :kind "bar"
                          :x pos
                          :y cnt
                          :xmin (- pos 0.32)
                          :xmax (+ pos 0.32)
                          :ymin 0
                          :ymax cnt
                          :bbox {:left bx0 :right bx1 :top by0 :bottom by1}
                          :label g})))
                    grades)]
    {:width (long w)
     :height (long h)
     :panels [{:panel 1
               :bbox {:left left :right right :top top :bottom bottom}
               :domain {:x [x-min x-max] :y [0.0 y-top]}
               :axes {:x {:kind "discrete"
                          :ticks (into []
                                       (map-indexed (fn [idx g] {:pos (inc idx) :label g}))
                                       grades)}
                      :y {:kind "continuous"
                          :ticks [{:pos 0 :label "0"}
                                  {:pos max-c :label (str max-c)}]}}
               :items items}]}))

(defn- loopback-top-coordmap [rows w h]
  (let [left 54.0
        right (- (double w) 16.0)
        top 30.0
        bottom (- (double h) 36.0)
        eff-rtt (fn [r] (let [v (long (:last_rtt_ms r -1))] (if (neg? v) 3000 v)))
        top-rows (vec (take 5 (reverse (order/stable-sort-by eff-rtt rows))))
        n (max 1 (count top-rows))
        x-min 0.4
        x-max (+ (double n) 0.6)
        max-y (max 1000 (reduce max 1000 (map eff-rtt top-rows)))
        y-top (* 1.15 (double max-y))
        map-x (fn [xv] (+ left (* (/ (- (double xv) x-min) (- x-max x-min)) (- right left))))
        map-y (fn [yv] (- bottom (* (/ (double yv) y-top) (- bottom top))))
        items (into []
                    (map-indexed
                     (fn [idx r]
                       (let [pos (double (inc idx))
                             yv (eff-rtt r)
                             bx0 (map-x (- pos 0.30))
                             bx1 (map-x (+ pos 0.30))
                             by1 (map-y 0.0)
                             by0 (map-y yv)]
                         {:index (inc idx)
                          :kind "bar"
                          :x pos
                          :y yv
                          :xmin (- pos 0.30)
                          :xmax (+ pos 0.30)
                          :ymin 0
                          :ymax yv
                          :bbox {:left bx0 :right bx1 :top by0 :bottom by1}
                          :label (:domain r)})))
                    top-rows)]
    {:width (long w)
     :height (long h)
     :panels [{:panel 1
               :bbox {:left left :right right :top top :bottom bottom}
               :domain {:x [x-min x-max] :y [0.0 y-top]}
               :axes {:x {:kind "discrete"
                          :ticks (into []
                                       (map-indexed (fn [idx r] {:pos (inc idx) :label (:domain r)}))
                                       top-rows)}
                      :y {:kind "continuous"
                          :ticks [{:pos 0 :label "0"} {:pos 800 :label "800"} {:pos 2500 :label "2500"}]}}
               :items items}]}))

(defn make-loopback-contract
  "Pure .cljc loopback handler implementing NetLedger's JSON-RPC 2.0 contract across all
  3 scenarios (`\"normal\"`, `\"edge_hallucination\"`, `\"format_drift_patch\"`) for fast
  deterministic unit tests and off-screen JavaFX / WPF GUI smokes."
  ([] (make-loopback-contract {}))
  ([{:keys [png-path on-call]}]
   (let [p-path (or png-path "/tmp/netledger-loopback.png")
         st (atom {:rows loopback-initial-rows
                   :inbox loopback-initial-inbox
                   :scenario "normal"
                   :auto-schedule true
                   :edge-provider "builtin-sim"
                   :edge-model "qwen2.5:3b-instruct"
                   :audit-rejections 0
                   :pending-patch nil
                   :latest-diff ""
                   :latest-diff-path ""
                   :has-backup false
                   :script-sha "v1-sha256-9f86d081884c"
                   :seq 0})
         next-seq! (fn [] (:seq (swap! st update :seq inc)))
         collector-view (fn [s]
                          {:active_adapter "adapter_c"
                           :adapter_detail "Adapter C: Replay Ready (Proxy Untouched)"
                           :system_proxy_untouched true
                           :fake_ip_guard_active true
                           :fake_ip_blocked_count 2
                           :window_interval_sec 1800
                           :auto_schedule (:auto-schedule s)
                           :next_batch_in_sec 1800
                           :active_scenario (:scenario s)
                           :audit_rejections_count (:audit-rejections s)
                           :has_backup (:has-backup s)
                           :production_script_sha256 (:script-sha s)
                           :pending_hitl_patch (:pending-patch s)
                           :edge_llm {:provider (:edge-provider s)
                                      :model (:edge-model s)
                                      :online true}
                           :cloud_llm {:provider "builtin-sim"
                                       :configured true
                                       :model "gpt-4.1"
                                       :pre_flight_audit_enforced true}})
         snapshot-view (fn [s]
                         (let [rows (:rows s)
                               slow-df (count (filter #(or (= "D" (:last_grade %))
                                                           (= "F" (:last_grade %))
                                                           (= "F" (:worst_grade %)))
                                                      rows))]
                           {:kpis {:total_domains (count rows)
                                   :slow_df_domains slow-df
                                   :intl_group_count 5
                                   :unclassified_inbox_roots (count (:inbox s))
                                   :audit_rejections_count (:audit-rejections s)
                                   :active_adapter "adapter_c"}
                            :total_matched (count rows)
                            :rows rows
                            :inbox (:inbox s)
                            :groups standard-groups
                            :skills default-skills
                            :pending_patch (:pending-patch s)
                            :latest_diff (if (:pending-patch s)
                                           (get-in s [:pending-patch :unified_diff])
                                           (:latest-diff s))
                            :latest_diff_path (if (:pending-patch s)
                                                (get-in s [:pending-patch :target_script])
                                                (:latest-diff-path s))
                            :has_backup (:has-backup s)
                            :collector (collector-view s)}))]
     (fn [{:keys [id method params]} {:keys [respond! fail! notify!]}]
       (when on-call (on-call method params))
       (let [emit-progress! (fn [val] (notify! "$/progress" {:id id :value val}))
             emit-stream! (fn [sid channel delta done?]
                            (notify! "$/stream" {:id id
                                                 :item {:stream_id sid
                                                        :run_id "run-loopback"
                                                        :seq (next-seq!)
                                                        :channel channel
                                                        :delta delta
                                                        :done (boolean done?)}}))]
         (case method
           ("collector/status" "collector/get-status")
           (respond! (collector-view @st))

           "collector/configure"
           (do
             (swap! st (fn [s]
                         (cond-> s
                           (some? (:active_scenario params)) (assoc :scenario (str (:active_scenario params)))
                           (some? (:auto_schedule params)) (assoc :auto-schedule (boolean (:auto_schedule params)))
                           (some? (:edge_provider params)) (assoc :edge-provider (str (:edge_provider params)))
                           (some? (:edge_model params)) (assoc :edge-model (str (:edge_model params))))))
             (respond! (collector-view @st)))

           "batch/set-schedule"
           (do
             (swap! st assoc :auto-schedule (boolean (or (:enabled params) (:auto_schedule params))))
             (respond! (collector-view @st)))

           ("ledger/snapshot" "ledger/query")
           (respond! (snapshot-view @st))

           "skills/list"
           (respond! {:skills default-skills})

           ("inbox/suggest-categories" "inbox/list-and-suggest")
           (let [items (mapv (fn [it]
                               (assoc it
                                      :suggested_groups ["cat-research" "intl-route-needed"]
                                      :suggestion_reason "Overseas academic/research root with DIRECT D/F latency."))
                             (:inbox @st))]
             (respond! {:items items}))

           ("ledger/classify" "groups/apply-tags")
           (let [assigns (or (:assignments params)
                             (when (:domain params)
                               [{:domain (:domain params) :groups (:groups params)}]))
                 assigned-map (into {}
                                    (keep (fn [a]
                                            (let [d (text/ascii-lower (str/trim (str (:domain a ""))))
                                                  gs (vec (:groups a))]
                                              (when (and (seq d) (seq gs)) [d gs]))))
                                    assigns)]
             (swap! st (fn [s]
                         (-> s
                             (update :inbox (fn [inb]
                                              (filterv #(not (contains? assigned-map (:root_domain %))) inb)))
                             (update :rows (fn [rs]
                                             (mapv (fn [r]
                                                     (if-some [gs (some (fn [[root gvec]]
                                                                          (when (or (= (:domain r) root)
                                                                                    (str/ends-with? (:domain r) (str "." root)))
                                                                            gvec))
                                                                        assigned-map)]
                                                       (update r :groups #(order/sort-strings (distinct (into (vec %) gs))))
                                                       r))
                                                   rs))))))
             (respond! {:updated_group_files ["cat-research.txt" "intl-route-needed.txt"]
                        :removed_from_inbox (count assigned-map)}))

           "ledger/reset-worst-baseline"
           (let [targets (set (map #(text/ascii-lower (str %))
                                   (or (:domains params)
                                       (when (:domain params) [(:domain params)]))))]
             (swap! st update :rows
                    (fn [rs]
                      (mapv (fn [r]
                              (if (or (empty? targets) (contains? targets (:domain r)))
                                (assoc r
                                       :worst_rtt_ms (:last_rtt_ms r)
                                       :worst_grade (:last_grade r))
                                r))
                            rs)))
             (respond! {:reset_count (max 1 (count targets))
                        :ledger_updated_ts "2026-12-10T12:00:00Z"}))

           "groups/export-ruleset"
           (let [grp (or (not-empty (str (:group params ""))) "intl-route-needed")]
             (respond! {:group grp
                        :format "both"
                        :exported_path (str "exports/" grp "-clash.yaml")
                        :clash_path (str "exports/" grp "-clash.yaml")
                        :adguard_path (str "exports/" grp "-adguard.txt")
                        :rule_count 6
                        :files [(str "exports/" grp "-clash.yaml")
                                (str "exports/" grp "-adguard.txt")]}))

           "batch/run-now"
           (let [scen (or (not-empty (str (:scenario params ""))) (:scenario @st "normal"))]
             (emit-stream! "live-log" "log" (str "12:00:01 [INFO] Frozen capture window (" scen ")\n") false)
             (case scen
               "edge_hallucination"
               (do
                 (swap! st update :audit-rejections inc)
                 (emit-progress! {:run_id "run-loopback" :step_index 1 :status "failed"
                                  :title "1. Window Format Audit & Merge"
                                  :subtitle "Escalated to Cloud Gate (CORRUPT_DOMAIN_ENCODING)"})
                 (emit-progress! {:run_id "run-loopback" :step_index 2 :status "done"
                                  :title "2. Cloud Pre-Flight Gate & Patch"
                                  :subtitle "[AUDIT-TERMINATED] REJECT_EDGE_HALLUCINATION"})
                 (emit-progress! {:run_id "run-loopback" :step_index 3 :status "done"
                                  :title "3. eTLD+1 Inbox Folding"
                                  :subtitle "2 roots in inbox"})
                 (emit-progress! {:run_id "run-loopback" :step_index 4 :status "done"
                                  :title "4. Local Skill Health Digest"
                                  :subtitle "Archived digest-hallucination.md"})
                 (emit-stream! "live-log" "log"
                               "12:00:02 [WARN] REJECT_INVALID_REQUEST: Cloud circuit-broke Edge false alarm on xn--fiqs8s.cn\n"
                               true)
                 (let [md (str "## Pre-Flight Sanity Gate Report\n\n"
                               "> [!WARNING]\n> Cloud `request_audit` returned `REJECT_EDGE_HALLUCINATION` (`terminate=true`).\n\n"
                               " Ground-truth Punycode rows merged safely; review [domain:dl.acm.org] and [domain:api.semanticscholar.org].\n")]
                   (emit-stream! "digest-loopback" "markdown" md true)
                   (respond! {:run_id "run-loopback"
                              :window_id "punycode-false-alarm"
                              :final_state "completed"
                              :cloud_api_called true
                              :cloud_audit_verdict "REJECT_EDGE_HALLUCINATION"
                              :merged_domains 4
                              :new_inbox_roots 0
                              :pending_patch nil
                              :report_path "reports/digest-hallucination.md"
                              :markdown md})))

               "format_drift_patch"
               (let [patch {:gate_id "patch-0001"
                            :kind "tool-patch"
                            :target_script "scripts/merge_window.go"
                            :expected_base_sha256 (:script-sha @st)
                            :rationale "Support upstream proxy v2 8-column trailing rule_payload metadata while preserving worst_rtt_ms monotonicity."
                            :dryrun_summary "Scrubbed-env dry-run passed: 4 domains merged, 0 worst_rtt_ms regressions."
                            :unified_diff loopback-sample-diff}]
                 (swap! st assoc :pending-patch patch)
                 (emit-progress! {:run_id "run-loopback" :step_index 1 :status "failed"
                                  :title "1. Window Format Audit & Merge"
                                  :subtitle "Escalated to Cloud Gate (COLUMN_MISMATCH)"})
                 (emit-progress! {:run_id "run-loopback" :step_index 2 :status "awaiting-approval"
                                  :title "2. Cloud Pre-Flight Gate & Patch"
                                  :subtitle "Awaiting HITL sign-off (patch-0001)"
                                  :approval_gate patch})
                 (emit-stream! "live-log" "log"
                               "12:00:02 [WARN] Staged tool_patch patch-0001 in scripts/staging/ (0 bytes changed in scripts/)\n"
                               true)
                 (respond! {:run_id "run-loopback"
                            :window_id "v2-extra-col"
                            :final_state "awaiting_hitl_approval"
                            :cloud_api_called true
                            :cloud_audit_verdict "VALID_ANOMALY"
                            :merged_domains 0
                            :new_inbox_roots 0
                            :pending_patch patch
                            :report_path ""}))

               ;; Default "normal" scenario
               (let [md (str "## 30-Min Latency Health & International Route Diagnosis\n\n"
                             "> [!TIP]\n> Zero-Cloud Deterministic Path: `< 600` Edge tokens, `0` Cloud calls.\n\n"
                             "- Slow DIRECT academic endpoints: [domain:dl.acm.org] (`1845 ms [D]`) and [domain:api.semanticscholar.org] (`1480 ms [D]`).\n"
                             "- Healthy work baseline: [domain:feishu.cn] (`24 ms [A]`, 29-min session orthogonal to RTT).\n")]
                 (swap! st update :inbox
                        (fn [inb]
                          (if (some #(= "googlevideo.com" (:root_domain %)) inb)
                            inb
                            (conj inb {:root_domain "googlevideo.com"
                                       :first_seen_ts "2026-12-10T10:11:00Z"
                                       :sub_count 8
                                       :sample_subdomains ["r1---sn-a5mekn6z.googlevideo.com"]
                                       :last_rtt_ms 148
                                       :worst_rtt_ms 167
                                       :worst_grade "B"
                                       :hints []}))))
                 (emit-progress! {:run_id "run-loopback" :step_index 1 :status "done"
                                  :title "1. Window Format Audit & Merge"
                                  :subtitle "Compliant (18 flows, 312 tok < 600)"})
                 (emit-progress! {:run_id "run-loopback" :step_index 2 :status "skipped"
                                  :title "2. Cloud Pre-Flight Gate & Patch"
                                  :subtitle "0 Cloud calls needed"})
                 (emit-progress! {:run_id "run-loopback" :step_index 3 :status "done"
                                  :title "3. eTLD+1 Inbox Folding"
                                  :subtitle "3 roots in inbox (+1 new)"})
                 (emit-progress! {:run_id "run-loopback" :step_index 4 :status "done"
                                  :title "4. Local Skill Health Digest"
                                  :subtitle "Archived latency-health-diagnosis.md"})
                 (emit-stream! "digest-loopback" "markdown" (subs md 0 96) false)
                 (emit-stream! "digest-loopback" "markdown" (subs md 96) true)
                 (emit-stream! "live-log" "log"
                               "12:00:02 [INFO] Merged window into domain-ledger.tsv (0 Cloud calls)\n"
                               true)
                 (respond! {:run_id "run-loopback"
                            :window_id "20261210-normal"
                            :final_state "completed"
                            :cloud_api_called false
                            :cloud_audit_verdict "NOT_INVOKED"
                            :merged_domains 6
                            :new_inbox_roots 1
                            :pending_patch nil
                            :report_path "reports/latency-health-diagnosis.md"
                            :markdown md}))))

           "patch/approve"
           (let [p (:pending-patch @st)]
             (if (nil? p)
               (fail! -32602 "no pending patch")
               (do
                 (swap! st assoc
                        :pending-patch nil
                        :has-backup true
                        :latest-diff (:unified_diff p)
                        :latest-diff-path (:target_script p)
                        :script-sha "v2-sha256-4b227777d4dd")
                 (respond! {:applied true
                            :gate_id (:gate_id p)
                            :backup_path "scripts/backups/merge_window.go.20261210.9f86d081.bak"
                            :new_sha256 "v2-sha256-4b227777d4dd"
                            :replay_merged_domains 4}))))

           "patch/reject"
           (do
             (swap! st assoc :pending-patch nil)
             (respond! {:rejected true
                        :staging_purged true
                        :original_script_intact true
                        :quarantined_rows 4}))

           "patch/rollback"
           (do
             (swap! st assoc :script-sha "v1-sha256-9f86d081884c")
             (respond! {:rolled_back true
                        :restored_from "scripts/backups/merge_window.go.20261210.9f86d081.bak"
                        :restored_sha256 "v1-sha256-9f86d081884c"}))

           ("skills/run" "skills/run-report")
           (let [sname (or (not-empty (str (:skill_name params ""))) "latency-health-diagnosis")
                 md (str "## Skill Digest: `" sname "`\n\n"
                         "- Primary slow DIRECT candidate: [domain:dl.acm.org] (`1845 ms [D]`).\n"
                         "- Secondary candidate: [domain:api.semanticscholar.org] (`1480 ms [D]`).\n")]
             (emit-stream! "live-log" "log" (str "12:01:00 [INFO] Streaming skill " sname "\n") false)
             (emit-stream! "digest-skill" "markdown" md true)
             (emit-stream! "live-log" "log" (str "12:01:01 [INFO] Saved report for " sname "\n") true)
             (respond! {:stream_id "digest-skill"
                        :skill_name sname
                        :saved_path (str "reports/" sname ".md")
                        :markdown md}))

           "plot/list"
           (respond! ["grade_bars" "rtt_top_domains"])

           "plot/render"
           (let [pname (or (not-empty (str (:plot params ""))) "grade_bars")
                 w (long (or (:width params) 445))
                 h (long (or (:height params) 205))
                 sc (long (or (:scale params) 2))
                 cm (if (= pname "rtt_top_domains")
                      (loopback-top-coordmap (:rows @st) w h)
                      (loopback-grade-coordmap (:rows @st) w h))]
             (respond! {:path p-path
                        :width_px (* w sc)
                        :height_px (* h sc)
                        :format "png"
                        :ms 2
                        :coordmap cm}))

           (fail! -32601 (str "unknown method " method))))))))

;; ---------------------------------------------------------------------------
;; Initial Store State (Control Plane) & Data-Plane Stream Effect

(def initial-db
  {:backend-status :idle
   :backend-info nil
   :design :modern
   :theme-mode :light
   :tab :ledger
   :split-ratio 0.29
   :drawer-open? true

   ;; Header & Batch controls
   :scenario "normal"
   :auto-schedule? true
   :model-preset "builtin-sim"
   :batch-running? false
   :batch-summary "Ready · 30m Passive Watchdog"
   :task-steps (default-task-steps)
   :selected-step-id :step-1

   ;; Collector & KPI snapshot
   :collector {:active_adapter "adapter_c"
               :adapter_detail "Adapter C: Replay & Passive Watchdog"
               :system_proxy_untouched true
               :fake_ip_guard_active true
               :fake_ip_blocked_count 0
               :edge_llm {:provider "builtin-sim" :model "qwen2.5:3b-instruct" :online true}
               :cloud_llm {:provider "builtin-sim" :model "gpt-4.1" :pre_flight_audit_enforced true}}
   :kpis {:total_domains 0
          :slow_df_domains 0
          :intl_group_count 0
          :unclassified_inbox_roots 0
          :audit_rejections_count 0
          :active_adapter "adapter_c"}

   ;; Tab 1: Domain Ledger & Filters
   :rows []
   :search ""
   :selected-grades #{"All"}
   :selected-groups #{"All"}
   :highlighted-domain nil

   ;; Tab 2: Folded eTLD+1 Inbox & non-binding tag selections
   :inbox []
   :inbox-selections {}

   ;; Tab 3: Skills, archived summary & HITL staged patch / diff
   :skills default-skills
   :selected-skill "latency-health-diagnosis"
   :archived-digest-md (str "## NetLedger Edge-Cloud Governance Ready\n\n"
                            "Click **Run Window Now** in the top header (or **Generate Skill Digest** above) "
                            "to stream a grounded latency health report with interactive `[domain:...]` chips.")
   :pending-patch nil
   :latest-diff ""
   :latest-diff-path "scripts/merge_window.go"
   :has-backup? false

   ;; Status banner / export notice
   :notice {:tone :neutral
            :text "Zero-interference mode active: OS system proxy untouched; 198.18.0.0/15 fake-ip guard enabled."}})

(defonce store (st/create-store {:db initial-db}))

(defn- toggle-filter-set
  "Multi-select chip-group helper keeping `\"All\"` mutually exclusive with specific pills."
  [cur-set id checked?]
  (let [s (set (or cur-set #{"All"}))]
    (if (= id "All")
      #{"All"}
      (let [without-all (disj s "All")
            next-s (if checked?
                     (conj without-all id)
                     (disj without-all id))]
        (if (empty? next-s) #{"All"} next-s)))))

(defn- step-index->kw [idx]
  (case (long (or idx 1))
    1 :step-1
    2 :step-2
    3 :step-3
    4 :step-4
    :step-1))

(defn- normalize-step-status [s]
  (case (str (or s "pending"))
    "done" :done
    "in-progress" :in-progress
    "awaiting-approval" :awaiting-approval
    "failed" :failed
    "skipped" :skipped
    "paused" :paused
    :pending))

(defn- update-step-entry [steps step-kw status title subtitle elapsed-ms]
  (mapv (fn [st-item]
          (if (= step-kw (:id st-item))
            (cond-> (assoc st-item :status status)
              (seq (str title)) (assoc :title (str title))
              (some? subtitle) (assoc :subtitle (str subtitle))
              (and (number? elapsed-ms) (>= (long elapsed-ms) 0))
              (assoc :duration-text (str (long elapsed-ms) "ms")))
            st-item))
        steps))

(defn- refresh-all-fx [db]
  {:backend/call [(snapshot-call-spec)
                  {:backend :netledger
                   :method "collector/status"
                   :params {}
                   :on-success [:netledger/status-loaded]
                   :on-failure [:netledger/rpc-failed "Collector Status"]}]
   :plot/render (plot-refresh-vec db)})

(def handlers
  {:events-db
   {:netledger/backend-status
    (fn [db [_ _backend-id status info]]
      (assoc db :backend-status status :backend-info info))

    :netledger/set-tab
    (fn [db [_ tab-id]]
      (if (contains? #{:ledger :inbox :digest} tab-id)
        (assoc db :tab tab-id)
        db))

    :netledger/set-split
    (fn [db [_ ratio]]
      (if (number? ratio)
        (assoc db :split-ratio (cplot/clamp ratio 0.22 0.42))
        db))

    :netledger/toggle-drawer
    (fn [db [_ open?]]
      (assoc db :drawer-open? (boolean open?)))

    :netledger/set-search
    (fn [db [_ q]]
      (assoc db :search (str (or q ""))))

    :netledger/select-skill
    (fn [db [_ sname]]
      (assoc db :selected-skill (str (or sname "latency-health-diagnosis"))))

    :netledger/select-step
    (fn [db [_ step-id]]
      (assoc db
             :selected-step-id step-id
             :tab (if (= step-id :step-3) :inbox :digest)))

    :netledger/toggle-inbox-group
    (fn [db [_ root-domain group-id checked?]]
      (let [cur (set (get-in db [:inbox-selections root-domain] #{}))
            next-s (if checked? (conj cur group-id) (disj cur group-id))]
        (assoc-in db [:inbox-selections root-domain] next-s)))

    :netledger/status-loaded
    (fn [db [_ res]]
      (if-not (map? res)
        db
        (cond-> (assoc db :collector res)
          (some? (:pending_hitl_patch res))
          (assoc :pending-patch (:pending_hitl_patch res))
          (contains? res :has_backup)
          (assoc :has-backup? (boolean (:has_backup res)))
          (number? (:audit_rejections_count res))
          (assoc-in [:kpis :audit_rejections_count] (long (:audit_rejections_count res))))))

    :netledger/snapshot-loaded
    (fn [db [_ res]]
      (if-not (map? res)
        db
        (let [inbox-items (vec (:inbox res []))
              skills-list (if (seq (:skills res)) (vec (:skills res)) (:skills db))
              pending (:pending_patch res)]
          (cond-> (assoc db
                         :kpis (merge (:kpis db) (:kpis res))
                         :rows (vec (:rows res []))
                         :inbox inbox-items
                         :skills skills-list
                         :pending-patch pending
                         :has-backup? (boolean (:has_backup res)))
            (map? (:collector res))
            (assoc :collector (:collector res))
            (seq (str (:latest_diff res "")))
            (assoc :latest-diff (str (:latest_diff res))
                   :latest-diff-path (or (not-empty (str (:latest_diff_path res "")))
                                         "scripts/merge_window.go"))))))

    :netledger/suggestions-loaded
    (fn [db [_ res]]
      (let [items (vec (:items res []))
            prechecked (reduce (fn [m it]
                                 (let [gs (set (:suggested_groups it []))]
                                   (if (seq gs)
                                     (assoc m (:root_domain it) gs)
                                     m)))
                               (:inbox-selections db)
                               items)]
        (assoc db
               :inbox items
               :inbox-selections prechecked
               :notice {:tone :accent
                        :text "Model category suggestions pre-checked in Inbox (not written to groups/*.txt until Commit)."})))

    :netledger/export-done
    (fn [db [_ res]]
      (assoc db
             :notice {:tone :success
                      :text (str "Exported " (:rule_count res 0) " rules -> "
                                 (:clash_path res (:exported_path res))
                                 (when (seq (str (:adguard_path res "")))
                                   (str " & " (:adguard_path res))))}))

    :netledger/rpc-failed
    (fn [db [_ label failure]]
      (assoc db
             :batch-running? false
             :notice {:tone :danger
                      :text (str label " error: " (or (:error failure) (:reason failure) failure))}))}

   :events-fx
   {:netledger/init
    (fn [{:keys [db]} [_ opts]]
      (let [db' (cond-> db
                  (:scenario opts) (assoc :scenario (:scenario opts)))]
        (merge {:db db'
                :netledger/stream [{:op :open :stream-id live-log-stream-id :max-chunks 2000}
                                   {:op :open :stream-id digest-stream-id :max-chunks 4000}
                                   {:op :append
                                    :stream-id live-log-stream-id
                                    :delta "[INFO] NetLedger Watchdog UI attached (Control/Data plane decoupled).\n"}]}
               (refresh-all-fx db'))))

    ;; Data-Plane $/stream router: zero app-db token concatenation!
    :netledger/on-stream-item
    (fn [_ [_ item]]
      (if-not (map? item)
        {}
        (let [ch (str (:channel item ""))
              delta (str (:delta item ""))]
          (cond
            (or (zero? (count delta)))
            {}

            (= ch "log")
            {:netledger/stream [{:op :append :stream-id live-log-stream-id :delta delta}]}

            (= ch "markdown")
            {:netledger/stream [{:op :append :stream-id digest-stream-id :delta delta}]}

            :else {}))))

    ;; Control-Plane $/progress router: updates :cloview/task-steps & inline HITL approval-banner
    :netledger/on-batch-progress
    (fn [{:keys [db]} [_ val]]
      (if-not (map? val)
        {:db db}
        (let [skw (step-index->kw (:step_index val))
              st-kw (normalize-step-status (:status val))
              gate (:approval_gate val)
              steps' (update-step-entry (:task-steps db)
                                        skw
                                        st-kw
                                        (:title val)
                                        (:subtitle val)
                                        (:elapsed_ms val))
              db' (cond-> (assoc db
                                 :task-steps steps'
                                 :batch-summary (if (= st-kw :awaiting-approval)
                                                  "Paused: Awaiting HITL Patch Sign-Off"
                                                  (str "Running " (or (:window_id val) "window") " · "
                                                       (long (:elapsed_ms val 0)) "ms")))
                    (map? gate)
                    (assoc :pending-patch gate
                           :latest-diff (str (:unified_diff gate ""))
                           :latest-diff-path (str (:target_script gate "scripts/merge_window.go"))))]
          {:db db'})))

    :netledger/set-scenario
    (fn [{:keys [db]} [_ scen]]
      (let [s (str (or scen "normal"))
            db' (assoc db :scenario s)]
        {:db db'
         :backend/call {:backend :netledger
                        :method "collector/configure"
                        :params {:active_scenario s}
                        :on-success [:netledger/status-loaded]
                        :on-failure [:netledger/rpc-failed "Set Scenario"]}}))

    :netledger/toggle-auto-schedule
    (fn [{:keys [db]} [_ enabled?]]
      (let [on? (boolean enabled?)
            db' (assoc db :auto-schedule? on?)]
        {:db db'
         :backend/call {:backend :netledger
                        :method "batch/set-schedule"
                        :params {:enabled on? :window_interval_sec 1800}
                        :on-success [:netledger/status-loaded]
                        :on-failure [:netledger/rpc-failed "Schedule"]}}))

    :netledger/set-model-preset
    (fn [{:keys [db]} [_ preset]]
      (let [v (str (or preset "builtin-sim"))
            params (case v
                     "qwen2.5:3b" {:edge_provider "ollama"
                                   :edge_base_url "http://127.0.0.1:11434/v1"
                                   :edge_model "qwen2.5:3b-instruct"}
                     "phi4-mini"  {:edge_provider "ollama"
                                   :edge_base_url "http://127.0.0.1:5272/v1"
                                   :edge_model "phi4-mini"}
                     {:edge_provider "builtin-sim"
                      :edge_model "qwen2.5:3b-instruct"})
            db' (assoc db :model-preset v)]
        {:db db'
         :backend/call {:backend :netledger
                        :method "collector/configure"
                        :params params
                        :on-success [:netledger/status-loaded]
                        :on-failure [:netledger/rpc-failed "Model Preset"]}}))

    :netledger/run-window-now
    (fn [{:keys [db]} _]
      (if (:batch-running? db)
        {:db db}
        (let [scen (:scenario db "normal")
              skill (:selected-skill db "latency-health-diagnosis")
              fresh-steps (-> (default-task-steps)
                              (assoc-in [0 :status] :in-progress)
                              (assoc-in [0 :subtitle] (str "Auditing " scen " window...")))
              db' (assoc db
                         :batch-running? true
                         :batch-summary (str "Running batch (" scen ")...")
                         :task-steps fresh-steps)]
          {:db db'
           :netledger/stream [{:op :reset :stream-id digest-stream-id}]
           :backend/stream {:backend :netledger
                            :id :netledger/active-batch
                            :method "batch/run-now"
                            :params {:scenario scen
                                     :skill_name skill}
                            :on-progress [:netledger/on-batch-progress]
                            :on-item [:netledger/on-stream-item]
                            :on-success [:netledger/batch-finished]
                            :on-failure [:netledger/batch-failed]}})))

    :netledger/cancel-batch
    (fn [{:keys [db]} _]
      {:db (assoc db
                  :batch-running? false
                  :batch-summary "Batch cancelled by operator")
       :backend/cancel {:backend :netledger :id :netledger/active-batch}})

    :netledger/batch-finished
    (fn [{:keys [db]} [_ res]]
      (let [state-str (str (:final_state res "completed"))
            awaiting? (= state-str "awaiting_hitl_approval")
            verdict (str (:cloud_audit_verdict res "NOT_INVOKED"))
            snap-md (:text (stream/snapshot digest-stream-id))
            arch-md (or (not-empty (str (:markdown res "")))
                        (not-empty snap-md)
                        (:archived-digest-md db))
            summary-txt (cond
                          awaiting? "Paused at Step 2 · Staged Patch Awaiting HITL"
                          (= verdict "REJECT_EDGE_HALLUCINATION") "Completed · Cloud Gate Terminated False Alarm"
                          :else (str "Completed · +" (:merged_domains res 0) " domains, +"
                                     (:new_inbox_roots res 0) " inbox roots"))
            notice (cond
                     awaiting?
                     {:tone :warning
                      :text "Cloud tool_patch staged in scripts/staging/ (production script 0 bytes changed). Review diff & approve or reject."}

                     (= verdict "REJECT_EDGE_HALLUCINATION")
                     {:tone :warning
                      :text "REJECT_INVALID_REQUEST: Cloud pre-flight audit circuit-broke Edge Punycode hallucination & logged to audit-rejections.jsonl."}

                     :else
                     {:tone :success
                      :text (str "Window merged atomically (0 Cloud calls, +" (:new_inbox_roots res 0) " folded eTLD+1 roots).")})
            db' (cond-> (assoc db
                               :batch-running? false
                               :batch-summary summary-txt
                               :archived-digest-md arch-md
                               :notice notice)
                  (map? (:pending_patch res))
                  (assoc :pending-patch (:pending_patch res)
                         :latest-diff (str (get-in res [:pending_patch :unified_diff] ""))
                         :latest-diff-path (str (get-in res [:pending_patch :target_script] "scripts/merge_window.go"))))]
        (merge {:db db'} (refresh-all-fx db'))))

    :netledger/batch-failed
    (fn [{:keys [db]} [_ failure]]
      (let [cancelled? (= :cancelled (:reason failure))]
        {:db (assoc db
                    :batch-running? false
                    :batch-summary (if cancelled? "Cancelled" "Batch halted on error")
                    :notice {:tone (if cancelled? :neutral :danger)
                             :text (if cancelled?
                                     "Active stream cancelled cleanly (< 50ms)."
                                     (str "Batch error: " (or (:error failure) (:reason failure))))})}))

    ;; HITL Patch Governance (Approve / Reject / Rollback)
    :netledger/approve-patch
    (fn [{:keys [db]} [_ gate-id-arg]]
      (let [patch (:pending-patch db)
            gid (or gate-id-arg (:gate_id patch))]
        (if (str/blank? (str gid))
          {:db db}
          {:db (assoc db :notice {:tone :accent :text (str "Approving " gid " & creating .bak backup...")})
           :backend/call {:backend :netledger
                          :method "patch/approve"
                          :params {:gate_id (str gid)
                                   :target_script (or (:target_script patch) "scripts/merge_window.go")
                                   :expected_base_sha256 (or (:expected_base_sha256 patch) "")}
                          :on-success [:netledger/patch-approved]
                          :on-failure [:netledger/rpc-failed "Patch Approve"]}})))

    :netledger/patch-approved
    (fn [{:keys [db]} [_ res]]
      (let [steps' (-> (:task-steps db)
                       (update-step-entry :step-2 :done "2. Cloud Pre-Flight Gate & Patch"
                                          (str "Approved & backed up (" (:gate_id res) ")") nil)
                       (update-step-entry :step-3 :done "3. eTLD+1 Inbox Folding"
                                          "Replayed v2 window merge" nil))
            db' (assoc db
                       :pending-patch nil
                       :has-backup? true
                       :task-steps steps'
                       :batch-summary (str "Patch Applied (.bak saved) · " (:replay_merged_domains res 0) " domains merged")
                       :notice {:tone :success
                                :text (str "Approved " (:gate_id res) " -> saved " (:backup_path res)
                                           " and replayed " (:replay_merged_domains res 0) " domains.")})]
        (merge {:db db'
                :netledger/stream [{:op :append
                                    :stream-id live-log-stream-id
                                    :delta (str "[INFO] HITL approved " (:gate_id res)
                                                "; backup saved to " (:backup_path res) "\n")}]}
               (refresh-all-fx db'))))

    :netledger/reject-patch
    (fn [{:keys [db]} [_ gate-id-arg]]
      (let [gid (or gate-id-arg (get-in db [:pending-patch :gate_id]))]
        (if (str/blank? (str gid))
          {:db db}
          {:db db
           :backend/call {:backend :netledger
                          :method "patch/reject"
                          :params {:gate_id (str gid) :quarantine_bad_rows true}
                          :on-success [:netledger/patch-rejected]
                          :on-failure [:netledger/rpc-failed "Patch Reject"]}})))

    :netledger/patch-rejected
    (fn [{:keys [db]} [_ res]]
      (let [steps' (update-step-entry (:task-steps db) :step-2 :failed
                                      "2. Cloud Pre-Flight Gate & Patch"
                                      "Rejected by operator (production script intact)" nil)
            db' (assoc db
                       :pending-patch nil
                       :task-steps steps'
                       :batch-summary "Patch Rejected · Production Script Untouched"
                       :notice {:tone :warning
                                :text (str "Staging purged; production script 100% intact ("
                                           (:quarantined_rows res 0) " rows quarantined).")})]
        (merge {:db db'
                :netledger/stream [{:op :append
                                    :stream-id live-log-stream-id
                                    :delta "[WARN] Operator rejected staged patch; workspace/scripts/ untouched.\n"}]}
               (refresh-all-fx db'))))

    :netledger/rollback-patch
    (fn [{:keys [db]} _]
      {:db db
       :backend/call {:backend :netledger
                      :method "patch/rollback"
                      :params {:target_script "scripts/merge_window.go"
                               :backup_path "latest"}
                      :on-success [:netledger/patch-rolled-back]
                      :on-failure [:netledger/rpc-failed "Patch Rollback"]}})

    :netledger/patch-rolled-back
    (fn [{:keys [db]} [_ res]]
      (let [db' (assoc db
                       :notice {:tone :success
                                :text (str "Rolled back production script from " (:restored_from res)
                                           " (SHA " (short-sha (:restored_sha256 res)) ").")})]
        (merge {:db db'
                :netledger/stream [{:op :append
                                    :stream-id live-log-stream-id
                                    :delta (str "[INFO] Restored production script from " (:restored_from res) "\n")}]}
               (refresh-all-fx db'))))

    ;; Filters, Plot Interactions & Domain Citations
    :netledger/toggle-grade-filter
    (fn [{:keys [db]} [_ grade-id checked?]]
      (let [next-grades (toggle-filter-set (:selected-grades db) grade-id checked?)
            db' (assoc db :selected-grades next-grades)]
        {:db db'
         :plot/render (plot-refresh-vec db')}))

    :netledger/toggle-group-filter
    (fn [{:keys [db]} [_ group-id checked?]]
      {:db (assoc db :selected-groups (toggle-filter-set (:selected-groups db) group-id checked?))})

    :netledger/on-grade-bar-click
    (fn [{:keys [db]} [_ hit]]
      (let [lbl (text/ascii-upper (str (or (get-in hit [:item :label]) (:x-label hit) "")))]
        (if-not (contains? #{"A" "B" "C" "D" "F"} lbl)
          {:db db}
          (let [cur (:selected-grades db #{"All"})
                next-grades (if (= cur #{lbl}) #{"All"} #{lbl})
                db' (assoc db :selected-grades next-grades)]
            {:db db'
             :plot/render (plot-refresh-vec db')}))))

    :netledger/on-top-domain-click
    (fn [{:keys [db]} [_ hit]]
      (let [dom (text/ascii-lower (str (or (get-in hit [:item :label]) (:x-label hit) "")))]
        (if (str/blank? dom)
          {:db db}
          {:db (assoc db :highlighted-domain dom)})))

    :netledger/on-citation-click
    (fn [{:keys [db]} [_ payload]]
      (let [raw-id (text/ascii-lower (str/trim (str (:id payload ""))))]
        (if (str/blank? raw-id)
          {:db db}
          (let [rows (:rows db [])
                exact? (some #(= raw-id (:domain %)) rows)
                target (or (when exact? raw-id)
                           (some (fn [r]
                                   (when (or (str/ends-with? raw-id (str "." (:domain r)))
                                             (str/ends-with? (:domain r) (str "." raw-id)))
                                     (:domain r)))
                                 rows)
                           raw-id)
                db' (assoc db
                           :tab :ledger
                           :selected-grades #{"All"}
                           :selected-groups #{"All"}
                           :search ""
                           :highlighted-domain target
                           :notice {:tone :accent
                                    :text (str "Jumped from Skill Digest citation to domain [" target "].")})]
            {:db db'
             :plot/render (plot-refresh-vec db')}))))

    :netledger/reset-domain-baseline
    (fn [{:keys [db]} [_ domain]]
      {:db db
       :backend/call {:backend :netledger
                      :method "ledger/reset-worst-baseline"
                      :params {:domains [(str domain)]}
                      :on-success [:netledger/baseline-reset-done domain]
                      :on-failure [:netledger/rpc-failed "Reset Baseline"]}})

    :netledger/baseline-reset-done
    (fn [{:keys [db]} [_ domain _res]]
      (let [db' (assoc db
                       :notice {:tone :success
                                :text (str "Reset historical worst RTT baseline for " domain " to current RTT.")})]
        (merge {:db db'} (refresh-all-fx db'))))

    ;; Tab 2 Inbox Suggest & Commit
    :netledger/suggest-inbox-categories
    (fn [{:keys [db]} _]
      {:db db
       :backend/call {:backend :netledger
                      :method "inbox/suggest-categories"
                      :params {:suggest_tier "edge" :limit 50}
                      :on-success [:netledger/suggestions-loaded]
                      :on-failure [:netledger/rpc-failed "Suggest Categories"]}})

    :netledger/commit-inbox-groups
    (fn [{:keys [db]} _]
      (let [assignments (into []
                              (keep (fn [[root gset]]
                                      (let [gs (order/sort-strings (seq gset))]
                                        (when (seq gs)
                                          {:domain root :groups gs}))))
                              (:inbox-selections db))]
        (if (empty? assignments)
          {:db (assoc db :notice {:tone :warning
                                  :text "Select at least one group chip (or click Suggest Categories) before committing."})}
          {:db db
           :backend/call {:backend :netledger
                          :method "ledger/classify"
                          :params {:assignments assignments}
                          :on-success [:netledger/commit-groups-done (count assignments)]
                          :on-failure [:netledger/rpc-failed "Commit Groups"]}})))

    :netledger/commit-groups-done
    (fn [{:keys [db]} [_ cnt res]]
      (let [db' (assoc db
                       :inbox-selections {}
                       :notice {:tone :success
                                :text (str "Committed " cnt " root domain(s) into "
                                           (str/join ", " (:updated_group_files res [])))})]
        (merge {:db db'
                :netledger/stream [{:op :append
                                    :stream-id live-log-stream-id
                                    :delta (str "[INFO] Updated groups/*.txt: "
                                                (str/join ", " (:updated_group_files res [])) "\n")}]}
               (refresh-all-fx db'))))

    ;; Tab 3 On-Demand Skill Digest Stream
    :netledger/run-skill-digest
    (fn [{:keys [db]} _]
      (let [sname (:selected-skill db "latency-health-diagnosis")]
        {:db (assoc db :notice {:tone :accent :text (str "Streaming skill digest: " sname "...")})
         :netledger/stream [{:op :reset :stream-id digest-stream-id}]
         :backend/stream {:backend :netledger
                          :id :netledger/active-skill
                          :method "skills/run"
                          :params {:skill_name sname}
                          :on-item [:netledger/on-stream-item]
                          :on-success [:netledger/skill-digest-done]
                          :on-failure [:netledger/rpc-failed "Skill Digest"]}}))

    :netledger/skill-digest-done
    (fn [{:keys [db]} [_ res]]
      (let [snap-md (:text (stream/snapshot digest-stream-id))
            md (or (not-empty (str (:markdown res "")))
                   (not-empty snap-md)
                   (:archived-digest-md db))]
        {:db (assoc db
                    :archived-digest-md md
                    :notice {:tone :success
                             :text (str "Skill digest archived to " (:saved_path res "reports/"))})}))

    ;; Ruleset Export
    :netledger/export-ruleset
    (fn [{:keys [db]} _]
      (let [sel-grps (disj (set (:selected-groups db #{"All"})) "All")
            target-grp (if (= 1 (count sel-grps)) (first sel-grps) "intl-route-needed")]
        {:db db
         :backend/call {:backend :netledger
                        :method "groups/export-ruleset"
                        :params {:group target-grp :format "both"}
                        :on-success [:netledger/export-done]
                        :on-failure [:netledger/rpc-failed "Export Ruleset"]}}))

    ;; Design & Theme Switching
    :netledger/set-design
    (fn [{:keys [db]} [_ design-id]]
      (let [d (theme/normalize-design design-id)]
        (if (= d (:design db))
          {:db db}
          (let [db' (assoc db :design d)]
            {:db db' :plot/render (plot-refresh-vec db')}))))

    :netledger/toggle-theme
    (fn [{:keys [db]} _]
      (let [next-mode (if (= :dark (:theme-mode db)) :light :dark)
            db' (assoc db :theme-mode next-mode)]
        {:db db' :plot/render (plot-refresh-vec db')}))}})

(defn- execute-stream-ops! [ops _]
  (doseq [{:keys [op stream-id delta max-chunks]} ops]
    (case op
      :open   (stream/open! stream-id {:max-chunks (or max-chunks 4000)})
      :reset  (stream/reset-stream! stream-id)
      :append (stream/append! stream-id delta)
      :close  (stream/close! stream-id)
      nil)))

(defn register!
  "Register Cloview composite components, `cloview.bridge.plot`, Data-Plane stream effect,
  and NetLedger store handlers."
  []
  (comps/register!)
  (plot/install! {:backend :netledger})
  (st/reg-fx :netledger/stream execute-stream-ops!)
  (st/register-handlers! handlers)
  :registered)

;; ---------------------------------------------------------------------------
;; Memoized Derived Filter & 4-Zone Desktop Workbench Views (`1380x900`)

(def ^:private filter-ledger-rows*
  (memo/memo-last
   (fn [rows search selected-grades selected-groups]
     (let [q (text/ascii-lower (str/trim (str (or search ""))))
           all-grades? (or (empty? selected-grades) (contains? selected-grades "All"))
           all-groups? (or (empty? selected-groups) (contains? selected-groups "All"))]
       (into []
             (filter (fn [r]
                       (and (or (str/blank? q)
                                (str/includes? (text/ascii-lower (str (:domain r ""))) q))
                            (or all-grades?
                                (contains? selected-grades (:last_grade r))
                                (contains? selected-grades (:worst_grade r)))
                            (or all-groups?
                                (some #(contains? selected-groups %) (:groups r []))))))
             rows)))))

(defn- adapter-short-label [adapter-id]
  (case (str (or adapter-id "adapter_c"))
    "adapter_a" "Adapter A: Mihomo"
    "adapter_b" "Adapter B: Socket"
    "Adapter C: Replay"))

(def ^:private top-header*
  (memo/memo-view
   (fn [design mode bstatus collector scenario auto-schedule? batch-running? model-preset]
     (let [p (theme/palette design mode)
           ad-id (:active_adapter collector "adapter_c")
           edge-p (get-in collector [:edge_llm :provider] "builtin-sim")]
       [:cloview/header-bar
        {:design design
         :theme p
         :test-id "netledger-header"
         :leading
         [:ui/row {:gap 6 :align :center}
          [:ui/text {:key :brand
                     :test-id "netledger-title"
                     :text "NetLedger"
                     :style (assoc (theme/text-style p :subheading) :font-weight :bold)}]
          [:cloview/badge {:key :adapter
                           :test-id "badge-adapter-status"
                           :tone (if (= bstatus :ready) :success :neutral)
                           :design design
                           :theme p
                           :text (adapter-short-label ad-id)}]
          [:cloview/badge {:key :fakeip
                           :test-id "badge-fakeip-guard"
                           :tone :accent
                           :design design
                           :theme p
                           :text "Fake-IP Guard"}]
          [:cloview/badge {:key :model-badge
                           :test-id "badge-model-tier"
                           :tone :neutral
                           :design design
                           :theme p
                           :text (str "Edge: " edge-p)}]]
         :center
         [:ui/row {:gap 8 :align :center}
          [:ui/select {:key :scen
                       :test-id "select-scenario"
                       :options scenario-options
                       :value (or scenario "normal")
                       :style {:width 212}
                       :on-select [:netledger/set-scenario]}]
          (if batch-running?
            [:ui/button {:key :cancel-btn
                         :test-id "btn-cancel-batch"
                         :label "Cancel Run"
                         :design design
                         :variant :danger
                         :on-press [:netledger/cancel-batch]}]
            [:ui/button {:key :run-btn
                         :test-id "btn-run-window-now"
                         :label "Run Window Now"
                         :design design
                         :variant :primary
                         :on-press [:netledger/run-window-now]}])
          [:ui/toggle {:key :sched
                       :test-id "toggle-auto-schedule"
                       :label "30m Auto"
                       :checked (boolean auto-schedule?)
                       :style {:padding [4 10]}
                       :on-toggle [:netledger/toggle-auto-schedule]}]]
         :trailing
         [:ui/row {:gap 6 :align :center}
          [:ui/select {:key :model-sel
                       :test-id "select-model-preset"
                       :options model-preset-options
                       :value (or model-preset "builtin-sim")
                       :style {:width 118}
                       :on-select [:netledger/set-model-preset]}]
          (for [[did dlabel] [[:fluent "Fluent"] [:gnome "GNOME"] [:modern "Modern"]]
                :let [active? (= did design)]]
            [:ui/button {:key did
                         :test-id (str "design-" (name did))
                         :label dlabel
                         :design design
                         :variant (if active? :primary :secondary)
                         :style {:padding [4 8]}
                         :on-press [:netledger/set-design did]}])
          [:ui/button {:key :theme-btn
                       :test-id "toggle-theme"
                       :label (if (= :dark mode) "Light Mode" "Dark Mode")
                       :design design
                       :variant :secondary
                       :style {:padding [4 10]}
                       :on-press [:netledger/toggle-theme]}]]}]))))

(def ^:private left-rail*
  (memo/memo-view
   (fn [design mode batch-summary task-steps selected-step-id pending-patch
        search selected-grades selected-groups notice]
     (let [p (theme/palette design mode)]
       [:ui/scroll {:direction :vertical
                    :test-id "netledger-rail-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 10 :style {:padding 10 :background (:bg-canvas p)}}
         ;; 1. 4-Step Batch Pipeline Progress Card
         [:cloview/task-steps
          {:key :steps
           :test-id "task-steps-batch"
           :summary batch-summary
           :expanded? true
           :steps task-steps
           :selected-step-id selected-step-id
           :on-select-step [:netledger/select-step]
           :design design
           :theme p}]

         ;; 2. Airspace-Safe Inline HITL Approval Banner (NEVER :ui/modal!)
         (when (map? pending-patch)
           [:cloview/approval-banner
            {:key :hitl-banner
             :test-id "banner-hitl-patch"
             :gate-id (:gate_id pending-patch)
             :kind "tool-patch"
             :tone :warning
             :title "Script Patch Awaiting HITL Sign-Off"
             :description (or (:rationale pending-patch)
                              "Cloud proposed a parser update staged in scripts/staging/.")
             :details [{:label "Target" :value (or (:target_script pending-patch) "scripts/merge_window.go")}
                       {:label "Base SHA" :value (short-sha (:expected_base_sha256 pending-patch))}
                       {:label "Dry-Run" :value (or (:dryrun_summary pending-patch) "Verified")}]
             :approve-label "Approve & Backup .bak"
             :reject-label "Reject Patch"
             :extra-action {:label "View Diff"
                            :test-id "btn-view-staged-diff"
                            :on-press [:netledger/set-tab :digest]}
             :on-approve [:netledger/approve-patch]
             :on-reject [:netledger/reject-patch]
             :design design
             :theme p}])

         ;; 3. Grade & Group Governance Filters + Ruleset Export
         [:cloview/card
          {:key :filters
           :title "Ledger Filters & Ruleset Export"
           :subtitle "Filter by latency grade, plain-text group, or domain substring"
           :shadow :none
           :design design
           :theme p
           :gap 8}
          [:ui/text-input {:key :search
                           :test-id "input-domain-search"
                           :value (or search "")
                           :placeholder "Search domain (e.g. acm.org, github)"
                           :on-change [:netledger/set-search]}]
          [:ui/text {:key :glbl
                     :text "Latency Grade (A-F):"
                     :style (theme/text-style p :label)}]
          [:cloview/chip-group {:key :gchips
                                :test-id "chip-grade-filter"
                                :options grade-filter-options
                                :selected selected-grades
                                :on-toggle [:netledger/toggle-grade-filter]}]
          [:ui/text {:key :grplbl
                     :text "Domain Governance Group (groups/*.txt):"
                     :style (theme/text-style p :label)}]
          [:cloview/chip-group {:key :grpchips
                                :test-id "chip-group-filter"
                                :options group-filter-options
                                :selected selected-groups
                                :on-toggle [:netledger/toggle-group-filter]}]
          [:ui/button {:key :exp-btn
                       :test-id "btn-export-ruleset"
                       :label "Export Clash / AdGuard Ruleset"
                       :design design
                       :variant :secondary
                       :on-press [:netledger/export-ruleset]}]]

         ;; 4. Live Governance Notice Callout
         (when (map? notice)
           [:cloview/callout
            {:key :notice
             :test-id "governance-notice"
             :tone (:tone notice :neutral)
             :text (:text notice)
             :design design
             :theme p}])]]))))

(def ^:private ledger-tab*
  (memo/memo-view
   (fn [design mode kpis rows search selected-grades selected-groups
        highlighted-domain grade-plot-slot top-plot-slot]
     (let [p (theme/palette design mode)
           filtered (filter-ledger-rows* rows search selected-grades selected-groups)
           plots-db {:cloview/plots {:grade-bars grade-plot-slot
                                     :rtt-top top-plot-slot}}
           ad-short (case (str (:active_adapter kpis "adapter_c"))
                      "adapter_a" "Adapter A"
                      "adapter_b" "Adapter B"
                      "Adapter C")]
       [:ui/column {:gap 8 :style {:padding 8 :background (:bg-canvas p)}}
        ;; 5 Equal 20% {:fr 1} KPI Stat Cards
        [:ui/grid {:key :kpis
                   :columns [{:fr 1} {:fr 1} {:fr 1} {:fr 1} {:fr 1}]
                   :gap 8}
         [:cloview/stat-card {:key :k1 :grid/row 0 :grid/col 0
                              :test-id "kpi-total-domains"
                              :label "Tracked Domains"
                              :value (str (long (:total_domains kpis 0)))
                              :hint (str (count filtered) " matching view")
                              :design design :theme p}]
         [:cloview/stat-card {:key :k2 :grid/row 0 :grid/col 1
                              :test-id "kpi-slow-df"
                              :label "D/F Slow or Blocked"
                              :value (str (long (:slow_df_domains kpis 0)))
                              :tone (if (pos? (long (:slow_df_domains kpis 0))) :warning :success)
                              :hint ">= 800ms or timeout"
                              :design design :theme p}]
         [:cloview/stat-card {:key :k3 :grid/row 0 :grid/col 2
                              :test-id "kpi-inbox-roots"
                              :label "Unclassified Roots"
                              :value (str (long (:unclassified_inbox_roots kpis 0)))
                              :tone (if (pos? (long (:unclassified_inbox_roots kpis 0))) :accent :neutral)
                              :hint "Folded by PSL eTLD+1"
                              :design design :theme p}]
         [:cloview/stat-card {:key :k4 :grid/row 0 :grid/col 3
                              :test-id "kpi-audit-rejections"
                              :label "Cloud Audit Rejects"
                              :value (str (long (:audit_rejections_count kpis 0)))
                              :tone (if (pos? (long (:audit_rejections_count kpis 0))) :warning :neutral)
                              :hint "Edge hallucinations halted"
                              :design design :theme p}]
         [:cloview/stat-card {:key :k5 :grid/row 0 :grid/col 4
                              :test-id "kpi-active-adapter"
                              :label "Active Collector"
                              :value ad-short
                              :tone :success
                              :hint "OS proxy untouched"
                              :design design :theme p}]]

        ;; 2 Interactive Tier-1 Latency Charts
        [:ui/grid {:key :charts :columns [{:fr 1} {:fr 1}] :gap 10}
         [:cloview/card {:key :c-grade
                         :grid/row 0 :grid/col 0
                         :shadow :none
                         :padding 8
                         :design design :theme p}
          (plot/interactive-plot-view plots-db :grade-bars
                                      {:test-id "plot-grade-bars"
                                       :brush :none
                                       :design design
                                       :theme mode
                                       :on-click [:netledger/on-grade-bar-click]
                                       :empty-text "Rendering A-F grade bar chart..."})]
         [:cloview/card {:key :c-top
                         :grid/row 0 :grid/col 1
                         :shadow :none
                         :padding 8
                         :design design :theme p}
          (plot/interactive-plot-view plots-db :rtt-top
                                      {:test-id "plot-rtt-top"
                                       :brush :none
                                       :design design
                                       :theme mode
                                       :on-click [:netledger/on-top-domain-click]
                                       :empty-text "Rendering slowest domains RTT chart..."})]]

        ;; Scrollable :shadow :none Domain Ledger Cards
        [:ui/scroll {:key :list-scroll
                     :direction :vertical
                     :test-id "ledger-scroll"
                     :style {:background (:bg-canvas p)}}
         [:ui/column {:test-id "ledger-list"
                      :gap 6
                      :style {:padding [2 4] :background (:bg-canvas p)}}
          (if (empty? filtered)
            [:cloview/card {:key :empty :shadow :none :design design :theme p}
             [:ui/text {:text "No domains match the active grade / group / search filters."
                        :style (theme/text-style p :caption)}]]
            (for [r filtered
                  :let [dom (:domain r)
                        hi? (= dom highlighted-domain)
                        grps (:groups r [])]]
              [:cloview/card
               {:key dom
                :test-id (str "ledger-card-" dom)
                :shadow :none
                :padding [8 12]
                :gap 6
                :design design
                :theme p
                :style (when hi?
                         {:border {:width 2 :color (:accent p)}
                          :background (:accent-bg p)})}
               [:ui/row {:gap 8 :align :center}
                [:ui/text {:key :dom
                           :text (str (when hi? "> ") dom)
                           :style {:font-family "Consolas"
                                   :font-size 13
                                   :font-weight :bold
                                   :color (:text-primary p)}}]
                [:cloview/badge {:key :last
                                 :tone (grade->tone (:last_grade r))
                                 :design design :theme p
                                 :text (str "Last: " (format-rtt-badge (:last_rtt_ms r) (:last_grade r)))}]
                [:cloview/badge {:key :worst
                                 :tone (grade->tone (:worst_grade r))
                                 :design design :theme p
                                 :text (str "Worst: " (format-rtt-badge (:worst_rtt_ms r) (:worst_grade r)))}]
                [:cloview/badge {:key :route
                                 :tone :neutral
                                 :design design :theme p
                                 :text (str (:last_route r "DIRECT"))}]
                [:ui/spacer {:key :sp}]
                [:ui/text {:key :samples
                           :text (str (:sample_count r 1) " samples"
                                      (when (pos? (long (:fail_count r 0)))
                                        (str " (" (:fail_count r) " fail)")))
                           :style (theme/text-style p :caption)}]
                [:ui/button {:key :reset
                             :test-id (str "btn-reset-baseline-" dom)
                             :label "Reset Baseline"
                             :design design
                             :variant :secondary
                             :style {:padding [3 10]}
                             :on-press [:netledger/reset-domain-baseline dom]}]]
               [:ui/row {:gap 6 :align :center}
                [:ui/text {:key :gl
                           :text "Groups:"
                           :style (theme/text-style p :caption)}]
                (if (seq grps)
                  [:ui/wrap {:key :gw :gap 5}
                   (for [g grps]
                     [:cloview/badge {:key g
                                      :tone (cond
                                              (= g "intl-route-needed") :warning
                                              (str/starts-with? g "risk-") :danger
                                              :else :neutral)
                                      :design design :theme p
                                      :text g}])]
                  [:ui/text {:key :gun
                             :text "unclassified (-)"
                             :style (theme/text-style p :caption)}])]]))]]]))))

(def ^:private inbox-tab*
  (memo/memo-view
   (fn [design mode inbox inbox-selections]
     (let [p (theme/palette design mode)]
       [:ui/column {:gap 8 :style {:padding 8 :background (:bg-canvas p)}}
        [:cloview/card
         {:key :inbox-toolbar
          :title (str "Folded eTLD+1 New-Domain Triage Inbox (" (count inbox) " roots)")
          :subtitle "CDN subdomain storms are collapsed to registrable PSL roots; model suggestions never auto-write disk without human Commit"
          :shadow :none
          :design design
          :theme p
          :trailing
          [:ui/row {:gap 8 :align :center}
           [:ui/button {:key :sug
                        :test-id "btn-suggest-categories"
                        :label "Suggest Categories"
                        :design design
                        :variant :secondary
                        :on-press [:netledger/suggest-inbox-categories]}]
           [:ui/button {:key :commit
                        :test-id "btn-commit-groups"
                        :label "Commit Selected Groups"
                        :design design
                        :variant :primary
                        :on-press [:netledger/commit-inbox-groups]}]]}]

        [:ui/scroll {:key :inbox-scroll
                     :direction :vertical
                     :test-id "inbox-scroll"
                     :style {:background (:bg-canvas p)}}
         [:ui/column {:test-id "inbox-list"
                      :gap 8
                      :style {:padding [2 4] :background (:bg-canvas p)}}
          (if (empty? inbox)
            [:cloview/card {:key :empty-inb :shadow :none :design design :theme p}
             [:ui/text {:text "Inbox clean: all observed root domains are classified in workspace/groups/*.txt."
                        :style (theme/text-style p :body)}]]
            (for [it inbox
                  :let [root (:root_domain it)
                        sel (get inbox-selections root #{})
                        hints (:hints it [])
                        samples (:sample_subdomains it [])
                        reason (:suggestion_reason it)]]
              [:cloview/card
               {:key root
                :test-id (str "inbox-card-" root)
                :shadow :none
                :design design
                :theme p
                :gap 8}
               [:ui/row {:gap 8 :align :center}
                [:ui/text {:key :rdom
                           :text (str root)
                           :style {:font-family "Consolas"
                                   :font-size 14
                                   :font-weight :bold
                                   :color (:text-primary p)}}]
                [:cloview/badge {:key :subc
                                 :tone :accent
                                 :design design :theme p
                                 :text (str (:sub_count it 1) " subdomain(s) folded")}]
                [:cloview/badge {:key :wgrade
                                 :tone (grade->tone (:worst_grade it))
                                 :design design :theme p
                                 :text (str "Worst: " (format-rtt-badge (:worst_rtt_ms it) (:worst_grade it)))}]
                (for [h hints]
                  [:cloview/badge {:key h
                                   :tone :warning
                                   :design design :theme p
                                   :text h}])]
               (when (seq samples)
                 [:ui/text {:key :samps
                            :text (str "Sample hosts: " (str/join ", " samples))
                            :wrap? true
                            :style {:font-family "Consolas"
                                    :font-size 11.5
                                    :color (:text-secondary p)}}])
               (when (seq (str reason))
                 [:ui/text {:key :reason
                            :text (str "[Suggested] " reason)
                            :wrap? true
                            :style (assoc (theme/text-style p :caption) :color (:accent p))}])
               [:cloview/chip-group
                {:key :chips
                 :test-id (str "inbox-chips-" root)
                 :options inbox-group-chip-options
                 :selected sel
                 :on-toggle [:netledger/toggle-inbox-group root]}]]))]]]))))

(def ^:private digest-tab*
  (memo/memo-view
   (fn [design mode skills-list selected-skill archived-md latest-diff latest-diff-path has-backup?]
     (let [p (theme/palette design mode)
           skill-opts (mapv (fn [s]
                              {:value (:name s)
                               :label (or (:title s) (:name s))})
                            (if (seq skills-list) skills-list default-skills))]
       [:ui/scroll {:direction :vertical
                    :test-id "digest-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 10 :style {:padding 8 :background (:bg-canvas p)}}
         ;; 1. Live Streaming Skill Digest Card (:ui/stream-view {:format :markdown})
         [:cloview/card
          {:key :live-digest
           :title "Local Skill Health Digest (Live Data-Plane Stream)"
           :subtitle "Click any [domain:...] chip in the report to jump directly to that domain in Tab 1"
           :shadow :none
           :design design
           :theme p
           :gap 8}
          [:ui/row {:gap 8 :align :center}
           [:ui/select {:key :sel-skill
                        :test-id "select-skill-template"
                        :options skill-opts
                        :value (or selected-skill "latency-health-diagnosis")
                        :on-select [:netledger/select-skill]}]
           [:ui/button {:key :gen-btn
                        :test-id "btn-generate-digest"
                        :label "Generate Skill Digest"
                        :design design
                        :variant :primary
                        :on-press [:netledger/run-skill-digest]}]]
          [:ui/stream-view
           {:key :md-stream
            :test-id "stream-skill-digest"
            :stream-id digest-stream-id
            :format :markdown
            :follow-bottom? true
            :design design
            :theme mode
            :height 225
            :style {:height 225}
            :on-citation-click [:netledger/on-citation-click]}]]

         ;; 2. Archived Markdown Summary Card (:ui/markdown-view)
         [:cloview/card
          {:key :archived-digest
           :title "Archived Report Snapshot"
           :subtitle "Latest completed workspace/reports/*.md snapshot"
           :shadow :none
           :design design
           :theme p
           :gap 6}
          [:ui/markdown-view
           {:key :md-view
            :test-id "markdown-archived-summary"
            :markdown (or archived-md "")
            :design design
            :theme mode
            :height 155
            :style {:height 155}
            :on-citation-click [:netledger/on-citation-click]}]]

         ;; 3. Staged or Recently Applied Script Unified Diff (:cloview/diff-preview + Rollback .bak)
         [:cloview/card
          {:key :script-diff
           :title "Staged / Applied Script Unified Diff"
           :subtitle "Scrubbed-env dry-run sandbox & atomic .bak backup protection"
           :shadow :none
           :design design
           :theme p
           :trailing
           [:ui/button {:key :rb-btn
                        :test-id "btn-rollback-patch"
                        :label "Rollback .bak"
                        :design design
                        :variant :secondary
                        :disabled? (not has-backup?)
                        :on-press [:netledger/rollback-patch]}]
           :gap 8}
          [:cloview/diff-preview
           {:key :diff
            :test-id "diff-preview-patch"
            :path (or (not-empty latest-diff-path) "scripts/merge_window.go")
            :diff (if (seq (str latest-diff))
                    latest-diff
                    "--- a/scripts/merge_window.go\n+++ b/scripts/merge_window.go\n@@ -1,1 +1,1 @@\n // No staged or modified script diff yet (run Format Drift scenario to preview HITL lock)")
            :max-height 180
            :design design
            :theme p}]]]]))))

(def ^:private bottom-console*
  (memo/memo-view
   (fn [design mode drawer-open?]
     (let [p (theme/palette design mode)]
       [:cloview/collapsible-drawer
        {:test-id "drawer-live-log"
         :title "Live Daemon & Batch Pipeline Console"
         :subtitle "Zero-WebView native :ui/stream-view {:format :log :max-lines 2000}"
         :expanded? (boolean drawer-open?)
         :on-toggle [:netledger/toggle-drawer]
         :design design
         :theme p}
        [:ui/stream-view
         {:key :log-stream
          :test-id "stream-live-log"
          :stream-id live-log-stream-id
          :format :log
          :max-lines 2000
          :follow-bottom? true
          :design design
          :theme mode
          :height 125
          :style {:height 125}}]]))))

(defn root
  "Root 4-zone `1380x900` desktop view (`db -> hiccup`) for NetLedger."
  [db]
  (let [design (:design db :modern)
        mode (:theme-mode db :light)
        p (theme/palette design mode)
        inbox-cnt (count (:inbox db []))]
    [:ui/column {:test-id "netledger-root"
                 :gap 0
                 :style {:background (:bg-canvas p)}}
     (top-header* design
                  mode
                  (:backend-status db :idle)
                  (:collector db)
                  (:scenario db "normal")
                  (:auto-schedule? db true)
                  (:batch-running? db false)
                  (:model-preset db "builtin-sim"))
     [:ui/divider {:key :top-div}]
     [:ui/split-view {:key :main-split
                      :test-id "netledger-split"
                      :orientation :horizontal
                      :ratio (:split-ratio db 0.29)
                      :on-resize [:netledger/set-split]}
      (left-rail* design
                  mode
                  (:batch-summary db "Ready")
                  (:task-steps db)
                  (:selected-step-id db :step-1)
                  (:pending-patch db)
                  (:search db "")
                  (:selected-grades db #{"All"})
                  (:selected-groups db #{"All"})
                  (:notice db))
      [:ui/tabs {:test-id "netledger-tabs"
                 :selected (:tab db :ledger)
                 :on-select [:netledger/set-tab]}
       [:ui/tab {:id :ledger :label "Domain Ledger & A-F Plots"}
        (ledger-tab* design
                     mode
                     (:kpis db)
                     (:rows db [])
                     (:search db "")
                     (:selected-grades db #{"All"})
                     (:selected-groups db #{"All"})
                     (:highlighted-domain db)
                     (plot/plot-state db :grade-bars)
                     (plot/plot-state db :rtt-top))]
       [:ui/tab {:id :inbox :label (str "Folded eTLD+1 Inbox (" inbox-cnt ")")}
        (inbox-tab* design
                    mode
                    (:inbox db [])
                    (:inbox-selections db {}))]
       [:ui/tab {:id :digest :label "Skill Digest & Script Diff"}
        (digest-tab* design
                     mode
                     (:skills db default-skills)
                     (:selected-skill db "latency-health-diagnosis")
                     (:archived-digest-md db "")
                     (:latest-diff db "")
                     (:latest-diff-path db "scripts/merge_window.go")
                     (:has-backup? db false))]]]
     (bottom-console* design mode (:drawer-open? db true))]))
