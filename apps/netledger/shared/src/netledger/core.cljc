;; SPDX-License-Identifier: MIT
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
      filtering the ledger, folded `eTLD+1` new-domain triage inbox, zero-typing domain
      copy / right-click context menu / 1-click Left-Panel Quick-Edit, and trilingual
      (`English` / `繁體中文` / `简体中文`) localization via `cloview.core.i18n`."
  (:require [clojure.string :as str]
            [cloview.bridge.manifest :as manifest]
            [cloview.bridge.plot :as plot]
            [cloview.core.components :as comps]
            [cloview.core.i18n :as i18n]
            [cloview.core.memo :as memo]
            [cloview.core.order :as order]
            [cloview.core.plot :as cplot]
            [cloview.core.store :as st]
            [cloview.core.stream :as stream]
            [cloview.core.text :as text]
            [cloview.core.theme :as theme]
            [cloview.fx.clipboard :as clipboard]
            [netledger.i18n :as nl-i18n]))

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

(def inbox-group-chip-options
  (mapv (fn [g] {:id g :label g}) standard-groups))

(def export-group-options
  (mapv (fn [g] {:value g :label g}) standard-groups))

(defn grade-filter-options-for [loc]
  [{:id "All" :label (nl-i18n/t loc :filters/all)}
   {:id "A"   :label "A"}
   {:id "B"   :label "B"}
   {:id "C"   :label "C"}
   {:id "D"   :label "D"}
   {:id "F"   :label "F"}])

(defn group-filter-options-for [loc]
  (into [{:id "All" :label (nl-i18n/t loc :filters/all)}]
        (map (fn [g] {:id g :label g}))
        standard-groups))

(defn scenario-options-for [loc]
  [{:value "normal"             :label (nl-i18n/t loc :scenario/normal)}
   {:value "edge_hallucination" :label (nl-i18n/t loc :scenario/edge-hallucination)}
   {:value "format_drift_patch" :label (nl-i18n/t loc :scenario/format-drift-patch)}])

(defn model-preset-options-for [loc]
  [{:value "builtin-sim" :label (nl-i18n/t loc :model/builtin-sim)}
   {:value "qwen2.5:3b"  :label (nl-i18n/t loc :model/qwen)}
   {:value "phi4-mini"   :label (nl-i18n/t loc :model/phi4)}])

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

(def ^:private multi-level-public-suffixes
  #{"co.uk" "org.uk" "ac.uk" "gov.uk" "net.uk" "me.uk"
    "com.cn" "edu.cn" "gov.cn" "org.cn" "net.cn" "ac.cn"
    "com.hk" "edu.hk" "gov.hk" "org.hk"
    "com.tw" "edu.tw" "gov.tw" "org.tw"
    "co.jp" "ac.jp" "go.jp" "or.jp" "ne.jp"
    "com.au" "edu.au" "gov.au" "org.au"
    "com.sg" "edu.sg" "gov.sg"
    "co.kr" "ac.kr" "co.nz" "ac.nz" "com.br" "co.in" "ac.in"})

(defn extract-etld+1
  "Pure .cljc registrable root domain extractor matching Go `ledger.ExtractETLDPlusOne`."
  [domain]
  (let [d (-> (str (or domain ""))
              str/trim
              text/ascii-lower
              (str/replace #"\.+$" ""))]
    (if (str/blank? d)
      ""
      (let [parts (vec (remove str/blank? (str/split d #"\.")))
            n (count parts)]
        (if (<= n 2)
          d
          (let [last-two (str (nth parts (- n 2)) "." (nth parts (dec n)))]
            (if (contains? multi-level-public-suffixes last-two)
              (if (>= n 3)
                (str (nth parts (- n 3)) "." last-two)
                d)
              last-two)))))))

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

(defn- step-title-key [step-id]
  (case step-id
    :step-1 :step-1/title
    :step-2 :step-2/title
    :step-3 :step-3/title
    :step-4 :step-4/title
    :step-1/title))

(defn default-task-steps
  ([] (default-task-steps :en))
  ([loc]
   [{:id :step-1
     :title (nl-i18n/t loc :step-1/title)
     :subtitle (nl-i18n/t loc :step-1/default-sub)
     :sub-key :step-1/default-sub
     :status :pending}
    {:id :step-2
     :title (nl-i18n/t loc :step-2/title)
     :subtitle (nl-i18n/t loc :step-2/default-sub)
     :sub-key :step-2/default-sub
     :status :pending}
    {:id :step-3
     :title (nl-i18n/t loc :step-3/title)
     :subtitle (nl-i18n/t loc :step-3/default-sub)
     :sub-key :step-3/default-sub
     :status :pending}
    {:id :step-4
     :title (nl-i18n/t loc :step-4/title)
     :subtitle (nl-i18n/t loc :step-4/default-sub)
     :sub-key :step-4/default-sub
     :status :pending}]))

(defn- localize-steps [loc steps]
  (mapv (fn [{:keys [id sub-key sub-params subtitle] :as st-item}]
          (assoc st-item
                 :title (nl-i18n/t loc (step-title-key id))
                 :subtitle (if sub-key
                             (nl-i18n/t loc sub-key sub-params)
                             subtitle)))
        steps))

(defn- make-notice
  ([db tone i18n-k]
   (make-notice db tone i18n-k nil))
  ([db tone i18n-k params]
   (let [loc (i18n/locale db)]
     {:tone tone
      :i18n-key i18n-k
      :params (or params {})
      :text (nl-i18n/t loc i18n-k params)})))

(defn- resolve-notice-text [loc notice]
  (if (and (map? notice) (:i18n-key notice))
    (nl-i18n/t loc (:i18n-key notice) (:params notice))
    (str (:text notice ""))))

(defn- assoc-batch-summary
  ([db i18n-k]
   (assoc-batch-summary db i18n-k nil))
  ([db i18n-k params]
   (let [loc (i18n/locale db)]
     (assoc db
            :batch-summary-spec {:key i18n-k :params (or params {})}
            :batch-summary (nl-i18n/t loc i18n-k params)))))

(defn- resolve-batch-summary [loc summary-spec fallback-str]
  (if (and (map? summary-spec) (:key summary-spec))
    (nl-i18n/t loc (:key summary-spec) (:params summary-spec))
    (str (or fallback-str ""))))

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
  (mapv (fn [r] (assoc r :root_domain (extract-etld+1 (:domain r))))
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
          :last_route "DIRECT" :groups ["risk-fraud-ads"]}]))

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

(defn- apply-loopback-assignment [rows inbox {:keys [domain groups replace]}]
  (let [d (text/ascii-lower (str/trim (str (or domain ""))))
        clean-gs (vec (order/sort-strings
                       (distinct (remove #(or (str/blank? (str %)) (= "-" (str %)))
                                         (map #(str/replace (str/trim (str %)) #"\.txt$" "")
                                              (or groups []))))))]
    (if (str/blank? d)
      [rows inbox 0]
      (let [matches-row? (fn [r]
                           (let [rd (text/ascii-lower (str (:domain r "")))]
                             (or (= rd d)
                                 (str/ends-with? rd (str "." d)))))
            rows' (mapv (fn [r]
                          (if (matches-row? r)
                            (if replace
                              (assoc r :groups clean-gs)
                              (update r :groups #(vec (order/sort-strings (distinct (into (vec %) clean-gs))))))
                            r))
                        rows)
            inbox' (if (seq clean-gs)
                     (filterv (fn [it]
                                (let [ir (text/ascii-lower (str (:root_domain it "")))]
                                  (not (or (= ir d)
                                           (str/ends-with? d (str "." ir))))))
                              inbox)
                     inbox)]
        [rows' inbox' (- (count inbox) (count inbox'))]))))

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
           (let [assigns (vec (or (seq (:assignments params))
                                  (when (:domain params)
                                    [{:domain (:domain params)
                                      :groups (:groups params)
                                      :replace (boolean (:replace params))}])))]
             (let [removed-atom (atom 0)
                   touched-files (into #{}
                                       (mapcat (fn [a]
                                                 (let [gs (seq (:groups a))]
                                                   (if (seq gs)
                                                     (map #(str (str/replace (str %) #"\.txt$" "") ".txt") gs)
                                                     ["cat-research.txt" "intl-route-needed.txt"]))))
                                       assigns)]
               (swap! st (fn [s]
                           (let [[rows' inbox' rem-cnt]
                                 (reduce (fn [[rs inb acc] a]
                                           (let [[rs2 inb2 cnt] (apply-loopback-assignment rs inb a)]
                                             [rs2 inb2 (+ acc cnt)]))
                                         [(:rows s) (:inbox s) 0]
                                         assigns)]
                             (reset! removed-atom rem-cnt)
                             (assoc s :rows rows' :inbox inbox'))))
               (respond! {:updated_group_files (vec (order/sort-strings touched-files))
                          :removed_from_inbox @removed-atom})))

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
  {:cloview/locale :en
   :cloview/title (nl-i18n/window-title :en)
   :backend-status :idle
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
   :batch-summary-spec {:key :pipeline/ready :params {}}
   :batch-summary (nl-i18n/t :en :pipeline/ready)
   :task-steps (default-task-steps :en)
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

   ;; Left Rail Quick Domain Editor & Export Target
   :editing-domain ""
   :editing-root-domain ""
   :editing-groups #{}
   :export-group "intl-route-needed"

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
   :archived-digest-welcome? true
   :archived-digest-md (nl-i18n/t :en :digest/welcome-md)
   :pending-patch nil
   :latest-diff ""
   :latest-diff-path "scripts/merge_window.go"
   :has-backup? false

   ;; Status banner / export notice
   :notice {:tone :neutral
            :i18n-key :notice/ready
            :params {}
            :text (nl-i18n/t :en :notice/ready)}})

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

(defn- update-step-entry
  ([steps step-kw status title subtitle elapsed-ms]
   (update-step-entry steps step-kw status title subtitle elapsed-ms nil nil))
  ([steps step-kw status title subtitle elapsed-ms sub-key sub-params]
   (mapv (fn [st-item]
           (if (= step-kw (:id st-item))
             (cond-> (-> st-item
                         (assoc :status status)
                         (dissoc :sub-key :sub-params))
               (seq (str title)) (assoc :title (str title))
               (some? subtitle) (assoc :subtitle (str subtitle))
               sub-key (assoc :sub-key sub-key :sub-params (or sub-params {}))
               (and (number? elapsed-ms) (>= (long elapsed-ms) 0))
               (assoc :duration-text (str (long elapsed-ms) "ms")))
             st-item))
         steps)))

(defn- populate-quick-edit
  "Populate `:editing-domain`, `:editing-root-domain`, `:editing-groups`, and `:export-group`
  from explicit args or by looking up `dom` in `(:rows db)`."
  [db dom explicit-grps explicit-root]
  (let [d (text/ascii-lower (str/trim (str (or dom ""))))]
    (if (str/blank? d)
      db
      (let [matched-row (some #(when (= d (text/ascii-lower (str (:domain % "")))) %)
                              (:rows db []))
            eff-grps (set (remove str/blank?
                                  (map str
                                       (if (some? explicit-grps)
                                         explicit-grps
                                         (:groups matched-row [])))))
            raw-root (text/ascii-lower
                      (str/trim (str (or (not-empty (str (or explicit-root "")))
                                         (not-empty (str (:root_domain matched-row "")))
                                         ""))))
            eff-root (if (seq raw-root) raw-root (extract-etld+1 d))
            pref-exp (or (when (contains? eff-grps "intl-route-needed") "intl-route-needed")
                         (some #(when (contains? eff-grps %) %) standard-groups)
                         (:export-group db "intl-route-needed"))]
        (assoc db
               :editing-domain d
               :editing-root-domain eff-root
               :editing-groups eff-grps
               :export-group pref-exp)))))

(defn- sync-db-locale [db raw-loc]
  (let [norm (i18n/normalize-locale raw-loc)
        db1 (-> (i18n/set-locale-in-db db norm)
                (assoc :cloview/title (nl-i18n/window-title norm))
                (update :task-steps #(localize-steps norm %)))
        db2 (if-some [spec (:batch-summary-spec db1)]
              (assoc db1 :batch-summary (resolve-batch-summary norm spec (:batch-summary db1)))
              db1)
        db3 (if (and (map? (:notice db2)) (:i18n-key (:notice db2)))
              (assoc-in db2 [:notice :text] (resolve-notice-text norm (:notice db2)))
              db2)]
    (if (:archived-digest-welcome? db3)
      (assoc db3 :archived-digest-md (nl-i18n/t norm :digest/welcome-md))
      db3)))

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
   {:netledger/set-locale
    (fn [db [_ loc]]
      (sync-db-locale db loc))

    :netledger/on-locale-changed
    (fn [db [_ loc]]
      (sync-db-locale db loc))

    :netledger/backend-status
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

    :netledger/set-export-group
    (fn [db [_ grp]]
      (let [g (str/trim (str (or grp "")))]
        (assoc db :export-group (if (seq g) g "intl-route-needed"))))

    :netledger/pick-domain
    (fn [db [_ dom grps root-dom]]
      (let [db' (populate-quick-edit db dom grps root-dom)
            d (:editing-domain db')]
        (if (str/blank? d)
          db
          (assoc db'
                 :highlighted-domain d
                 :notice (make-notice db' :accent :notice/picked-domain
                                      {:domain d
                                       :count (count (:editing-groups db'))})))))

    :netledger/set-editing-domain
    (fn [db [_ raw-dom]]
      (let [raw-s (str (or raw-dom ""))
            norm-d (text/ascii-lower (str/trim raw-s))]
        (if (str/blank? norm-d)
          (assoc db
                 :editing-domain ""
                 :editing-root-domain "")
          (let [matched-row (some #(when (= norm-d (text/ascii-lower (str (:domain % "")))) %)
                                  (:rows db []))
                eff-root (or (not-empty (str (:root_domain matched-row "")))
                             (extract-etld+1 norm-d))]
            (cond-> (assoc db
                           :editing-domain raw-s
                           :editing-root-domain eff-root)
              matched-row
              (assoc :editing-groups (set (:groups matched-row []))))))))

    :netledger/use-editing-root-domain
    (fn [db _]
      (let [root-d (text/ascii-lower (str/trim (str (:editing-root-domain db ""))))]
        (if (str/blank? root-d)
          db
          (assoc db
                 :editing-domain root-d
                 :editing-root-domain root-d))))

    :netledger/toggle-editing-group
    (fn [db [_ group-id checked?]]
      (let [cur (set (:editing-groups db #{}))
            next-s (if checked? (conj cur group-id) (disj cur group-id))]
        (cond-> (assoc db :editing-groups next-s)
          (and checked? (seq (str group-id)))
          (assoc :export-group (str group-id)))))

    :netledger/clear-editing-groups
    (fn [db _]
      (assoc db :editing-groups #{}))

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
        (let [rows-v (mapv (fn [r]
                             (if (seq (str (:root_domain r "")))
                               r
                               (assoc r :root_domain (extract-etld+1 (:domain r)))))
                           (:rows res []))
              inbox-items (vec (:inbox res []))
              skills-list (if (seq (:skills res)) (vec (:skills res)) (:skills db))
              pending (:pending_patch res)]
          (cond-> (assoc db
                         :kpis (merge (:kpis db) (:kpis res))
                         :rows rows-v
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
               :notice (make-notice db :accent :notice/suggestions-loaded))))

    :netledger/export-done
    (fn [db [_ res]]
      (let [paths (str (:clash_path res (:exported_path res))
                       (when (seq (str (:adguard_path res "")))
                         (str " & " (:adguard_path res))))]
        (assoc db
               :notice (make-notice db :success :notice/exported-ruleset
                                    {:count (:rule_count res 0)
                                     :paths paths}))))

    :netledger/rpc-failed
    (fn [db [_ label failure]]
      (assoc db
             :batch-running? false
             :notice (make-notice db :danger :notice/rpc-error
                                  {:label (str label)
                                   :detail (str (or (:error failure) (:reason failure) failure))})))}

   :events-fx
   {:netledger/init
    (fn [{:keys [db]} [_ opts]]
      (let [loc (i18n/locale db)
            db' (cond-> (sync-db-locale db loc)
                  (:scenario opts) (assoc :scenario (:scenario opts)))]
        (merge {:db db'
                :netledger/stream [{:op :open :stream-id live-log-stream-id :max-chunks 2000}
                                   {:op :open :stream-id digest-stream-id :max-chunks 4000}
                                   {:op :append
                                    :stream-id live-log-stream-id
                                    :delta "[INFO] NetLedger Watchdog UI attached (Control/Data plane decoupled).\n"}]}
               (refresh-all-fx db'))))

    ;; Zero-typing clipboard copy & Quick-Edit save / filter
    :netledger/copy-domain
    (fn [{:keys [db]} [_ dom]]
      (let [d (str/trim (str (or dom "")))]
        (if (str/blank? d)
          {:db db}
          {:db (assoc db :notice (make-notice db :success :notice/copied-domain {:domain d}))
           :clipboard/copy d})))

    :netledger/filter-by-domain
    (fn [{:keys [db]} [_ dom]]
      (let [d (str/trim (str (or dom "")))]
        (if (str/blank? d)
          {:db db}
          (let [had-grade-filter? (not= #{"All"} (:selected-grades db #{"All"}))
                db' (assoc db
                           :tab :ledger
                           :search d
                           :selected-grades #{"All"}
                           :selected-groups #{"All"}
                           :highlighted-domain (text/ascii-lower d)
                           :notice (make-notice db :accent :notice/filtered-domain {:domain d}))]
            (cond-> {:db db'}
              had-grade-filter? (assoc :plot/render (plot-refresh-vec db')))))))

    :netledger/save-editing-groups
    (fn [{:keys [db]} _]
      (let [dom (text/ascii-lower (str/trim (str (:editing-domain db ""))))]
        (if (str/blank? dom)
          {:db db}
          (let [sorted-grps (vec (order/sort-strings (seq (:editing-groups db #{}))))]
            {:db db
             :backend/call {:backend :netledger
                            :method "ledger/classify"
                            :params {:domain dom
                                     :groups sorted-grps
                                     :replace true}
                            :on-success [:netledger/editing-groups-saved dom sorted-grps]
                            :on-failure [:netledger/rpc-failed "Save Groups"]}}))))

    :netledger/editing-groups-saved
    (fn [{:keys [db]} [_ dom sorted-grps res]]
      (let [files-str (let [fs (:updated_group_files res [])]
                        (if (seq fs) (str/join ", " fs) "groups/*.txt"))
            notice (if (seq sorted-grps)
                     (make-notice db :success :notice/saved-domain-groups
                                  {:domain dom
                                   :groups (str/join ", " sorted-grps)
                                   :files files-str})
                     (make-notice db :success :notice/cleared-domain-groups
                                  {:domain dom
                                   :files files-str}))
            db' (cond-> (assoc db
                               :editing-domain dom
                               :editing-groups (set sorted-grps)
                               :highlighted-domain dom
                               :notice notice)
                  (seq sorted-grps)
                  (assoc :export-group (first sorted-grps)))]
        (merge {:db db'
                :netledger/stream [{:op :append
                                    :stream-id live-log-stream-id
                                    :delta (str "[INFO] Quick-Edit updated groups for " dom
                                                " -> [" (str/join ", " sorted-grps) "] ("
                                                files-str ")\n")}]}
               (refresh-all-fx db'))))

    ;; Data-Plane $/stream router: zero app-db token concatenation!
    :netledger/on-stream-item
    (fn [_ [_ item]]
      (if-not (map? item)
        {}
        (let [ch (str (:channel item ""))
              delta (str (:delta item ""))]
          (cond
            (zero? (count delta))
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
        (let [loc (i18n/locale db)
              skw (step-index->kw (:step_index val))
              st-kw (normalize-step-status (:status val))
              gate (:approval_gate val)
              steps' (update-step-entry (:task-steps db)
                                        skw
                                        st-kw
                                        (nl-i18n/t loc (step-title-key skw))
                                        (:subtitle val)
                                        (:elapsed_ms val))
              db1 (assoc db :task-steps steps')
              db2 (if (= st-kw :awaiting-approval)
                    (assoc-batch-summary db1 :pipeline/paused-hitl)
                    (assoc-batch-summary db1 :pipeline/running-progress
                                         {:window (or (:window_id val) "window")
                                          :ms (long (:elapsed_ms val 0))}))
              db' (cond-> db2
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
        (let [loc (i18n/locale db)
              scen (:scenario db "normal")
              skill (:selected-skill db "latency-health-diagnosis")
              fresh-steps (-> (default-task-steps loc)
                              (assoc-in [0 :status] :in-progress)
                              (assoc-in [0 :sub-key] :step-1/auditing-sub)
                              (assoc-in [0 :sub-params] {:scenario scen})
                              (assoc-in [0 :subtitle] (nl-i18n/t loc :step-1/auditing-sub {:scenario scen})))
              db' (-> db
                      (assoc :batch-running? true
                             :task-steps fresh-steps)
                      (assoc-batch-summary :pipeline/running {:scenario scen}))]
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
      {:db (-> db
               (assoc :batch-running? false)
               (assoc-batch-summary :pipeline/cancelled))
       :backend/cancel {:backend :netledger :id :netledger/active-batch}})

    :netledger/batch-finished
    (fn [{:keys [db]} [_ res]]
      (let [state-str (str (:final_state res "completed"))
            awaiting? (= state-str "awaiting_hitl_approval")
            verdict (str (:cloud_audit_verdict res "NOT_INVOKED"))
            snap-md (:text (stream/snapshot digest-stream-id))
            new-md (or (not-empty (str (:markdown res "")))
                       (not-empty snap-md))
            arch-md (or new-md (:archived-digest-md db))
            db1 (cond
                  awaiting?
                  (assoc-batch-summary db :pipeline/paused-step2)

                  (= verdict "REJECT_EDGE_HALLUCINATION")
                  (assoc-batch-summary db :pipeline/completed-audit-reject)

                  :else
                  (assoc-batch-summary db :pipeline/completed-normal
                                       {:merged (:merged_domains res 0)
                                        :roots (:new_inbox_roots res 0)}))
            notice (cond
                     awaiting?
                     (make-notice db1 :warning :notice/hitl-awaiting)

                     (= verdict "REJECT_EDGE_HALLUCINATION")
                     (make-notice db1 :warning :notice/audit-rejected)

                     :else
                     (make-notice db1 :success :notice/window-merged
                                  {:roots (:new_inbox_roots res 0)}))
            db' (cond-> (assoc db1
                               :batch-running? false
                               :archived-digest-welcome? (if (some? new-md) false (:archived-digest-welcome? db1))
                               :archived-digest-md arch-md
                               :notice notice)
                  (map? (:pending_patch res))
                  (assoc :pending-patch (:pending_patch res)
                         :latest-diff (str (get-in res [:pending_patch :unified_diff] ""))
                         :latest-diff-path (str (get-in res [:pending_patch :target_script] "scripts/merge_window.go"))))]
        (merge {:db db'} (refresh-all-fx db'))))

    :netledger/batch-failed
    (fn [{:keys [db]} [_ failure]]
      (let [cancelled? (= :cancelled (:reason failure))
            db1 (if cancelled?
                  (assoc-batch-summary db :pipeline/cancelled)
                  (assoc-batch-summary db :pipeline/halted-error))]
        {:db (assoc db1
                    :batch-running? false
                    :notice (if cancelled?
                              (make-notice db1 :neutral :notice/stream-cancelled)
                              (make-notice db1 :danger :notice/batch-error
                                           {:detail (str (or (:error failure) (:reason failure)))})))}))

    ;; HITL Patch Governance (Approve / Reject / Rollback)
    :netledger/approve-patch
    (fn [{:keys [db]} [_ gate-id-arg]]
      (let [patch (:pending-patch db)
            gid (or gate-id-arg (:gate_id patch))]
        (if (str/blank? (str gid))
          {:db db}
          {:db (assoc db :notice (make-notice db :accent :notice/approving-patch {:gate (str gid)}))
           :backend/call {:backend :netledger
                          :method "patch/approve"
                          :params {:gate_id (str gid)
                                   :target_script (or (:target_script patch) "scripts/merge_window.go")
                                   :expected_base_sha256 (or (:expected_base_sha256 patch) "")}
                          :on-success [:netledger/patch-approved]
                          :on-failure [:netledger/rpc-failed "Patch Approve"]}})))

    :netledger/patch-approved
    (fn [{:keys [db]} [_ res]]
      (let [loc (i18n/locale db)
            gid (str (:gate_id res))
            steps' (-> (:task-steps db)
                       (update-step-entry :step-2 :done
                                          (nl-i18n/t loc :step-2/title)
                                          (nl-i18n/t loc :step-2/approved-sub {:gate gid})
                                          nil
                                          :step-2/approved-sub {:gate gid})
                       (update-step-entry :step-3 :done
                                          (nl-i18n/t loc :step-3/title)
                                          (nl-i18n/t loc :step-3/replayed-sub)
                                          nil
                                          :step-3/replayed-sub {}))
            cnt (:replay_merged_domains res 0)
            db' (-> db
                    (assoc :pending-patch nil
                           :has-backup? true
                           :task-steps steps'
                           :notice (make-notice db :success :notice/patch-approved
                                                {:gate gid
                                                 :backup (str (:backup_path res))
                                                 :count cnt}))
                    (assoc-batch-summary :pipeline/patch-applied {:count cnt}))]
        (merge {:db db'
                :netledger/stream [{:op :append
                                    :stream-id live-log-stream-id
                                    :delta (str "[INFO] HITL approved " gid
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
      (let [loc (i18n/locale db)
            steps' (update-step-entry (:task-steps db) :step-2 :failed
                                      (nl-i18n/t loc :step-2/title)
                                      (nl-i18n/t loc :step-2/rejected-sub)
                                      nil
                                      :step-2/rejected-sub {})
            db' (-> db
                    (assoc :pending-patch nil
                           :task-steps steps'
                           :notice (make-notice db :warning :notice/patch-rejected
                                                {:count (:quarantined_rows res 0)}))
                    (assoc-batch-summary :pipeline/patch-rejected))]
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
                       :notice (make-notice db :success :notice/patch-rolled-back
                                            {:from (str (:restored_from res))
                                             :sha (short-sha (:restored_sha256 res))}))]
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
      (let [next-grps (toggle-filter-set (:selected-groups db) group-id checked?)
            clean (disj next-grps "All")]
        {:db (cond-> (assoc db :selected-groups next-grps)
               (= 1 (count clean))
               (assoc :export-group (first clean)))}))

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
          (let [db' (-> db
                        (populate-quick-edit dom nil nil)
                        (assoc :highlighted-domain dom))]
            {:db (assoc db'
                        :notice (make-notice db' :accent :notice/picked-domain
                                             {:domain dom
                                              :count (count (:editing-groups db'))}))}))))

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
                db1 (-> db
                        (populate-quick-edit target nil nil)
                        (assoc :tab :ledger
                               :selected-grades #{"All"}
                               :selected-groups #{"All"}
                               :search ""
                               :highlighted-domain target))
                db' (assoc db1 :notice (make-notice db1 :accent :notice/citation-jump {:domain target}))]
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
                       :notice (make-notice db :success :notice/baseline-reset {:domain (str domain)}))]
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
          {:db (assoc db :notice (make-notice db :warning :notice/select-group-first))}
          {:db db
           :backend/call {:backend :netledger
                          :method "ledger/classify"
                          :params {:assignments assignments}
                          :on-success [:netledger/commit-groups-done (count assignments)]
                          :on-failure [:netledger/rpc-failed "Commit Groups"]}})))

    :netledger/commit-groups-done
    (fn [{:keys [db]} [_ cnt res]]
      (let [files-str (str/join ", " (:updated_group_files res []))
            db' (assoc db
                       :inbox-selections {}
                       :notice (make-notice db :success :notice/committed-inbox
                                            {:count cnt :files files-str}))]
        (merge {:db db'
                :netledger/stream [{:op :append
                                    :stream-id live-log-stream-id
                                    :delta (str "[INFO] Updated groups/*.txt: " files-str "\n")}]}
               (refresh-all-fx db'))))

    ;; Tab 3 On-Demand Skill Digest Stream
    :netledger/run-skill-digest
    (fn [{:keys [db]} _]
      (let [sname (:selected-skill db "latency-health-diagnosis")]
        {:db (assoc db :notice (make-notice db :accent :notice/streaming-skill {:skill sname}))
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
            new-md (or (not-empty (str (:markdown res "")))
                       (not-empty snap-md))
            md (or new-md (:archived-digest-md db))]
        {:db (assoc db
                    :archived-digest-welcome? (if (some? new-md) false (:archived-digest-welcome? db))
                    :archived-digest-md md
                    :notice (make-notice db :success :notice/skill-archived
                                         {:path (str (:saved_path res "reports/"))}))}))

    ;; Ruleset Export
    :netledger/export-ruleset
    (fn [{:keys [db]} _]
      (let [explicit-grp (str/trim (str (:export-group db "")))
            sel-grps (disj (set (:selected-groups db #{"All"})) "All")
            target-grp (cond
                         (seq explicit-grp) explicit-grp
                         (= 1 (count sel-grps)) (first sel-grps)
                         :else "intl-route-needed")]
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
  "Register Cloview composite components, `cloview.core.i18n`, `cloview.fx.clipboard`,
  `cloview.bridge.plot`, Data-Plane stream effect, and NetLedger store handlers."
  []
  (comps/register!)
  (i18n/register! {:on-change [:netledger/on-locale-changed]})
  (clipboard/install!)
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

(defn- adapter-short-label [loc adapter-id]
  (case (str (or adapter-id "adapter_c"))
    "adapter_a" (nl-i18n/t loc :header/adapter-a)
    "adapter_b" (nl-i18n/t loc :header/adapter-b)
    (nl-i18n/t loc :header/adapter-c)))

(defn- kpi-adapter-value [loc adapter-id]
  (case (str (or adapter-id "adapter_c"))
    "adapter_a" (nl-i18n/t loc :kpi/adapter-a)
    "adapter_b" (nl-i18n/t loc :kpi/adapter-b)
    (nl-i18n/t loc :kpi/adapter-c)))

(defn- localized-skill-label [loc s]
  (let [sname (str (:name s ""))]
    (case sname
      "latency-health-diagnosis" (nl-i18n/t loc :skill/latency-health-diagnosis)
      "browsing-focus-digest"    (nl-i18n/t loc :skill/browsing-focus-digest)
      "unknown-domain-triage"    (nl-i18n/t loc :skill/unknown-domain-triage)
      (or (:title s) sname))))

(def ^:private top-header*
  (memo/memo-view
   (fn [locale design mode bstatus collector scenario auto-schedule? batch-running? model-preset]
     (let [p (theme/palette design mode)
           tr (nl-i18n/tr locale)
           ad-id (:active_adapter collector "adapter_c")]
       [:cloview/header-bar
        {:design design
         :theme p
         :style {:padding [6 10]}
         :test-id "netledger-header"
         :leading
         [:ui/row {:gap 5 :align :center}
          [:ui/text {:key :brand
                     :test-id "netledger-title"
                     :text (tr :header/brand)
                     :style (assoc (theme/text-style p :subheading) :font-weight :bold)}]
          [:cloview/badge {:key :adapter
                           :test-id "badge-adapter-status"
                           :tone (if (= bstatus :ready) :success :neutral)
                           :design design
                           :theme p
                           :text (adapter-short-label locale ad-id)}]
          [:cloview/badge {:key :fakeip
                           :test-id "badge-fakeip-guard"
                           :tone :accent
                           :design design
                           :theme p
                           :text (tr :header/fakeip-guard)}]
          [:ui/select {:key :model-sel
                       :test-id "select-model-preset"
                       :options (model-preset-options-for locale)
                       :value (or model-preset "builtin-sim")
                       :style {:width 108}
                       :on-select [:netledger/set-model-preset]}]]
         :center
         [:ui/row {:gap 6 :align :center}
          [:ui/select {:key :scen
                       :test-id "select-scenario"
                       :options (scenario-options-for locale)
                       :value (or scenario "normal")
                       :style {:width 188}
                       :on-select [:netledger/set-scenario]}]
          (if batch-running?
            [:ui/button {:key :cancel-btn
                         :test-id "btn-cancel-batch"
                         :label (tr :header/cancel-run)
                         :design design
                         :variant :danger
                         :style {:padding [4 10]}
                         :on-press [:netledger/cancel-batch]}]
            [:ui/button {:key :run-btn
                         :test-id "btn-run-window-now"
                         :label (tr :header/run-now)
                         :design design
                         :variant :primary
                         :style {:padding [4 10]}
                         :on-press [:netledger/run-window-now]}])
          [:ui/toggle {:key :sched
                       :test-id "toggle-auto-schedule"
                       :label (tr :header/auto-30m)
                       :checked (boolean auto-schedule?)
                       :style {:padding [4 8]}
                       :on-toggle [:netledger/toggle-auto-schedule]}]]
         :trailing
         [:ui/row {:gap 5 :align :center}
          [:cloview/locale-switcher
           {:key :loc-sw
            :locales i18n/default-locale-options
            :selected locale
            :on-select [:netledger/set-locale]
            :mode :pills
            :design design
            :theme p
            :test-id "locale-switcher"}]
          (for [[did dkey] [[:fluent :design/fluent]
                            [:gnome :design/gnome]
                            [:modern :design/modern]]
                :let [active? (= did design)]]
            [:ui/button {:key did
                         :test-id (str "design-" (name did))
                         :label (tr dkey)
                         :design design
                         :variant (if active? :primary :secondary)
                         :style {:padding [4 8]}
                         :on-press [:netledger/set-design did]}])
          [:ui/button {:key :theme-btn
                       :test-id "toggle-theme"
                       :label (if (= :dark mode) (tr :header/light-mode) (tr :header/dark-mode))
                       :design design
                       :variant :secondary
                       :style {:padding [4 8]}
                       :on-press [:netledger/toggle-theme]}]]}]))))

(def ^:private left-rail*
  (memo/memo-view
   (fn [locale design mode batch-summary-spec batch-summary task-steps selected-step-id
        pending-patch editing-domain editing-root-domain editing-groups
        search selected-grades selected-groups export-group notice]
     (let [p (theme/palette design mode)
           tr (nl-i18n/tr locale)
           eff-summary (resolve-batch-summary locale batch-summary-spec batch-summary)
           eff-steps (localize-steps locale task-steps)
           norm-edit-dom (text/ascii-lower (str/trim (str (or editing-domain ""))))
           blank-edit? (str/blank? norm-edit-dom)
           show-use-root? (and (not blank-edit?)
                               (seq (str (or editing-root-domain "")))
                               (not= editing-root-domain norm-edit-dom))]
       [:ui/scroll {:direction :vertical
                    :test-id "netledger-rail-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 10 :style {:padding 10 :background (:bg-canvas p)}}
         ;; 1. 4-Step Batch Pipeline Progress Card
         [:cloview/task-steps
          {:key :steps
           :test-id "task-steps-batch"
           :summary eff-summary
           :expanded? true
           :steps eff-steps
           :selected-step-id selected-step-id
           :on-select-step [:netledger/select-step]
           :locale locale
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
             :title (tr :hitl/title)
             :description (or (:rationale pending-patch)
                              (tr :hitl/default-desc))
             :details [{:label (tr :hitl/target)
                        :value (or (:target_script pending-patch) "scripts/merge_window.go")}
                       {:label (tr :hitl/base-sha)
                        :value (short-sha (:expected_base_sha256 pending-patch))}
                       {:label (tr :hitl/dry-run)
                        :value (or (:dryrun_summary pending-patch) (tr :hitl/verified))}]
             :approve-label (tr :hitl/approve)
             :reject-label (tr :hitl/reject)
             :extra-action {:label (tr :hitl/view-diff)
                            :test-id "btn-view-staged-diff"
                            :on-press [:netledger/set-tab :digest]}
             :on-approve [:netledger/approve-patch]
             :on-reject [:netledger/reject-patch]
             :locale locale
             :design design
             :theme p}])

         ;; 3. Card A — Selected Domain Quick-Edit (1-click zero-typing group governance)
         [:cloview/card
          {:key :quick-edit
           :test-id "card-quick-domain-edit"
           :title (tr :quick-edit/title)
           :subtitle (tr :quick-edit/subtitle)
           :shadow :none
           :design design
           :theme p
           :gap 8}
          [:ui/row {:key :target-row :gap 6 :align :center}
           [:ui/text-input {:key :target-in
                            :test-id "input-target-domain"
                            :grow 1
                            :value (or editing-domain "")
                            :placeholder (tr :quick-edit/placeholder)
                            :on-change [:netledger/set-editing-domain]}]
           [:ui/button {:key :copy-target
                        :test-id "btn-copy-target-domain"
                        :label (tr :quick-edit/copy)
                        :design design
                        :variant :secondary
                        :style {:padding [4 8]}
                        :disabled? blank-edit?
                        :on-press [:netledger/copy-domain editing-domain]}]
           [:ui/button {:key :filter-target
                        :test-id "btn-filter-target-domain"
                        :label (tr :quick-edit/filter)
                        :design design
                        :variant :secondary
                        :style {:padding [4 8]}
                        :disabled? blank-edit?
                        :on-press [:netledger/filter-by-domain editing-domain]}]]
          (when show-use-root?
            [:ui/row {:key :root-row :gap 6 :align :center}
             [:ui/button {:key :use-root
                          :test-id "btn-use-root-domain"
                          :label (tr :quick-edit/use-root {:root editing-root-domain})
                          :design design
                          :variant :subtle
                          :style {:padding [3 8]}
                          :on-press [:netledger/use-editing-root-domain]}]])
          [:ui/text {:key :edit-glbl
                     :text (tr :quick-edit/groups-label)
                     :style (theme/text-style p :label)}]
          [:cloview/chip-group {:key :edit-chips
                                :test-id "chip-edit-domain-groups"
                                :options inbox-group-chip-options
                                :selected editing-groups
                                :locale locale
                                :on-toggle [:netledger/toggle-editing-group]}]
          [:ui/row {:key :edit-actions :gap 8 :align :center}
           [:ui/button {:key :save-grps
                        :test-id "btn-save-domain-groups"
                        :label (tr :quick-edit/save)
                        :design design
                        :variant :primary
                        :disabled? blank-edit?
                        :on-press [:netledger/save-editing-groups]}]
           [:ui/button {:key :clear-grps
                        :test-id "btn-clear-editing-groups"
                        :label (tr :quick-edit/clear)
                        :design design
                        :variant :secondary
                        :disabled? (empty? editing-groups)
                        :on-press [:netledger/clear-editing-groups]}]]]

         ;; 4. Card B — Ledger Filters & Ruleset Export
         [:cloview/card
          {:key :filters
           :test-id "card-filters-ruleset"
           :title (tr :filters/title)
           :subtitle (tr :filters/subtitle)
           :shadow :none
           :design design
           :theme p
           :gap 8}
          [:ui/row {:key :search-row :gap 6 :align :center}
           [:ui/text-input {:key :search
                            :test-id "input-domain-search"
                            :grow 1
                            :value (or search "")
                            :placeholder (tr :filters/search-placeholder)
                            :on-change [:netledger/set-search]}]
           [:ui/button {:key :clear-search
                        :test-id "btn-clear-search"
                        :label (tr :filters/clear-search)
                        :design design
                        :variant :secondary
                        :style {:padding [4 8]}
                        :disabled? (str/blank? (str (or search "")))
                        :on-press [:netledger/set-search ""]}]]
          [:ui/text {:key :glbl
                     :text (tr :filters/grade-label)
                     :style (theme/text-style p :label)}]
          [:cloview/chip-group {:key :gchips
                                :test-id "chip-grade-filter"
                                :options (grade-filter-options-for locale)
                                :selected selected-grades
                                :locale locale
                                :on-toggle [:netledger/toggle-grade-filter]}]
          [:ui/text {:key :grplbl
                     :text (tr :filters/group-label)
                     :style (theme/text-style p :label)}]
          [:cloview/chip-group {:key :grpchips
                                :test-id "chip-group-filter"
                                :options (group-filter-options-for locale)
                                :selected selected-groups
                                :locale locale
                                :on-toggle [:netledger/toggle-group-filter]}]
          [:ui/text {:key :explbl
                     :text (tr :filters/export-label)
                     :style (theme/text-style p :label)}]
          [:ui/row {:key :exp-row :gap 6 :align :center}
           [:ui/select {:key :exp-sel
                        :test-id "select-export-group"
                        :grow 1
                        :options export-group-options
                        :value (or (not-empty (str export-group)) "intl-route-needed")
                        :on-select [:netledger/set-export-group]}]
           [:ui/button {:key :exp-btn
                        :test-id "btn-export-ruleset"
                        :label (tr :filters/export-btn)
                        :design design
                        :variant :secondary
                        :style {:padding [4 10]}
                        :on-press [:netledger/export-ruleset]}]]]

         ;; 5. Live Governance Notice Callout
         (when (map? notice)
           [:cloview/callout
            {:key :notice
             :test-id "governance-notice"
             :tone (:tone notice :neutral)
             :text (resolve-notice-text locale notice)
             :design design
             :theme p}])]]))))

(def ^:private ledger-tab*
  (memo/memo-view
   (fn [locale design mode kpis rows search selected-grades selected-groups
        highlighted-domain editing-domain grade-plot-slot top-plot-slot]
     (let [p (theme/palette design mode)
           tr (nl-i18n/tr locale)
           filtered (filter-ledger-rows* rows search selected-grades selected-groups)
           plots-db {:cloview/plots {:grade-bars grade-plot-slot
                                     :rtt-top top-plot-slot}}
           ad-short (kpi-adapter-value locale (:active_adapter kpis "adapter_c"))
           norm-edit (text/ascii-lower (str/trim (str (or editing-domain ""))))]
       [:ui/column {:gap 8 :style {:padding 8 :background (:bg-canvas p)}}
        ;; 5 Equal 20% {:fr 1} KPI Stat Cards
        [:ui/grid {:key :kpis
                   :columns [{:fr 1} {:fr 1} {:fr 1} {:fr 1} {:fr 1}]
                   :gap 8}
         [:cloview/stat-card {:key :k1 :grid/row 0 :grid/col 0
                              :test-id "kpi-total-domains"
                              :label (tr :kpi/total-label)
                              :value (str (long (:total_domains kpis 0)))
                              :hint (tr :kpi/total-hint {:count (count filtered)})
                              :design design :theme p}]
         [:cloview/stat-card {:key :k2 :grid/row 0 :grid/col 1
                              :test-id "kpi-slow-df"
                              :label (tr :kpi/slow-label)
                              :value (str (long (:slow_df_domains kpis 0)))
                              :tone (if (pos? (long (:slow_df_domains kpis 0))) :warning :success)
                              :hint (tr :kpi/slow-hint)
                              :design design :theme p}]
         [:cloview/stat-card {:key :k3 :grid/row 0 :grid/col 2
                              :test-id "kpi-inbox-roots"
                              :label (tr :kpi/inbox-label)
                              :value (str (long (:unclassified_inbox_roots kpis 0)))
                              :tone (if (pos? (long (:unclassified_inbox_roots kpis 0))) :accent :neutral)
                              :hint (tr :kpi/inbox-hint)
                              :design design :theme p}]
         [:cloview/stat-card {:key :k4 :grid/row 0 :grid/col 3
                              :test-id "kpi-audit-rejections"
                              :label (tr :kpi/audit-label)
                              :value (str (long (:audit_rejections_count kpis 0)))
                              :tone (if (pos? (long (:audit_rejections_count kpis 0))) :warning :neutral)
                              :hint (tr :kpi/audit-hint)
                              :design design :theme p}]
         [:cloview/stat-card {:key :k5 :grid/row 0 :grid/col 4
                              :test-id "kpi-active-adapter"
                              :label (tr :kpi/adapter-label)
                              :value ad-short
                              :tone :success
                              :hint (tr :kpi/adapter-hint)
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
                                       :empty-text (tr :plot/grade-empty)})]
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
                                       :empty-text (tr :plot/top-empty)})]]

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
             [:ui/text {:text (tr :ledger/empty)
                        :style (theme/text-style p :caption)}]]
            (for [r filtered
                  :let [dom (:domain r)
                        root-dom (or (not-empty (str (:root_domain r "")))
                                     (extract-etld+1 dom))
                        grps (vec (:groups r []))
                        editing? (= dom norm-edit)
                        hi? (or (= dom highlighted-domain) editing?)
                        sample-cnt (long (:sample_count r 1))
                        fail-cnt (long (:fail_count r 0))
                        samples-txt (if (pos? fail-cnt)
                                      (tr :ledger/samples-fail {:count sample-cnt :fails fail-cnt})
                                      (tr :ledger/samples {:count sample-cnt}))
                        row-ctx-menu [{:key :copy
                                       :label (tr :ctx/copy-domain {:domain dom})
                                       :on-press [:netledger/copy-domain dom]}
                                      {:key :pick
                                       :label (tr :ctx/pick-edit)
                                       :on-press [:netledger/pick-domain dom grps root-dom]}
                                      {:key :filter
                                       :label (tr :ctx/filter-domain)
                                       :on-press [:netledger/filter-by-domain dom]}
                                      {:divider? true}
                                      {:key :reset
                                       :label (tr :ctx/reset-baseline)
                                       :on-press [:netledger/reset-domain-baseline dom]}]]]
              [:cloview/card
               {:key dom
                :test-id (str "ledger-card-" dom)
                :context-menu row-ctx-menu
                :shadow :none
                :padding [8 12]
                :gap 6
                :design design
                :theme p
                :style (when hi?
                         {:border {:width 2 :color (:accent p)}
                          :background (:accent-bg p)})}
               [:ui/row {:gap 6 :align :center}
                (when hi?
                  [:cloview/badge {:key :hi-mark
                                   :tone :accent
                                   :design design :theme p
                                   :text ">"}])
                [:ui/text {:key :dom
                           :test-id (str "ledger-domain-" dom)
                           :text (str dom)
                           :selectable? true
                           :context-menu row-ctx-menu
                           :style {:font-family "Consolas"
                                   :font-size 13
                                   :font-weight :bold
                                   :color (:text-primary p)}}]
                [:cloview/badge {:key :last
                                 :tone (grade->tone (:last_grade r))
                                 :design design :theme p
                                 :text (tr :ledger/last-badge
                                           {:val (format-rtt-badge (:last_rtt_ms r) (:last_grade r))})}]
                [:cloview/badge {:key :worst
                                 :tone (grade->tone (:worst_grade r))
                                 :design design :theme p
                                 :text (tr :ledger/worst-badge
                                           {:val (format-rtt-badge (:worst_rtt_ms r) (:worst_grade r))})}]
                [:cloview/badge {:key :route
                                 :tone :neutral
                                 :design design :theme p
                                 :text (str (:last_route r "DIRECT"))}]
                [:ui/spacer {:key :sp}]
                [:ui/text {:key :samples
                           :text samples-txt
                           :style (theme/text-style p :caption)}]
                [:ui/button {:key :copy
                             :test-id (str "btn-copy-domain-" dom)
                             :label (tr :row/copy)
                             :design design
                             :variant :secondary
                             :style {:padding [3 8]}
                             :on-press [:netledger/copy-domain dom]}]
                [:ui/button {:key :pick
                             :test-id (str "btn-pick-domain-" dom)
                             :label (tr :row/pick-edit)
                             :design design
                             :variant (if editing? :primary :secondary)
                             :style {:padding [3 8]}
                             :on-press [:netledger/pick-domain dom grps root-dom]}]
                [:ui/button {:key :reset
                             :test-id (str "btn-reset-baseline-" dom)
                             :label (tr :row/reset-baseline)
                             :design design
                             :variant :secondary
                             :style {:padding [3 10]}
                             :on-press [:netledger/reset-domain-baseline dom]}]]
               [:ui/row {:gap 6 :align :center}
                [:ui/text {:key :gl
                           :text (tr :ledger/groups)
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
                             :text (tr :ledger/unclassified)
                             :style (theme/text-style p :caption)}])
                (when (and (seq root-dom) (not= root-dom dom))
                  [:ui/spacer {:key :sp-root}])
                (when (and (seq root-dom) (not= root-dom dom))
                  [:ui/text {:key :root-hint
                             :text (tr :ledger/root-pill {:root root-dom})
                             :style (theme/text-style p :caption)}])]]))]]]))))

(def ^:private inbox-tab*
  (memo/memo-view
   (fn [locale design mode inbox inbox-selections editing-domain]
     (let [p (theme/palette design mode)
           tr (nl-i18n/tr locale)
           norm-edit (text/ascii-lower (str/trim (str (or editing-domain ""))))]
       [:ui/column {:gap 8 :style {:padding 8 :background (:bg-canvas p)}}
        [:cloview/card
         {:key :inbox-toolbar
          :title (tr :inbox/title {:count (count inbox)})
          :subtitle (tr :inbox/subtitle)
          :shadow :none
          :design design
          :theme p
          :trailing
          [:ui/row {:gap 8 :align :center}
           [:ui/button {:key :sug
                        :test-id "btn-suggest-categories"
                        :label (tr :inbox/suggest-btn)
                        :design design
                        :variant :secondary
                        :on-press [:netledger/suggest-inbox-categories]}]
           [:ui/button {:key :commit
                        :test-id "btn-commit-groups"
                        :label (tr :inbox/commit-btn)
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
             [:ui/text {:text (tr :inbox/empty)
                        :style (theme/text-style p :body)}]]
            (for [it inbox
                  :let [root (:root_domain it)
                        sel (get inbox-selections root #{})
                        sel-vec (vec (order/sort-strings (seq sel)))
                        editing? (= root norm-edit)
                        hints (:hints it [])
                        samples (:sample_subdomains it [])
                        reason (:suggestion_reason it)
                        inbox-ctx-menu [{:key :copy
                                         :label (tr :ctx/copy-root {:domain root})
                                         :on-press [:netledger/copy-domain root]}
                                        {:key :pick
                                         :label (tr :ctx/pick-edit)
                                         :on-press [:netledger/pick-domain root sel-vec root]}
                                        {:key :filter
                                         :label (tr :ctx/filter-root)
                                         :on-press [:netledger/filter-by-domain root]}]]]
              [:cloview/card
               {:key root
                :test-id (str "inbox-card-" root)
                :context-menu inbox-ctx-menu
                :shadow :none
                :design design
                :theme p
                :gap 8}
               [:ui/row {:gap 8 :align :center}
                [:ui/text {:key :rdom
                           :test-id (str "inbox-domain-" root)
                           :text (str root)
                           :selectable? true
                           :context-menu inbox-ctx-menu
                           :style {:font-family "Consolas"
                                   :font-size 14
                                   :font-weight :bold
                                   :color (:text-primary p)}}]
                [:cloview/badge {:key :subc
                                 :tone :accent
                                 :design design :theme p
                                 :text (tr :inbox/subdomains-folded {:count (:sub_count it 1)})}]
                [:cloview/badge {:key :wgrade
                                 :tone (grade->tone (:worst_grade it))
                                 :design design :theme p
                                 :text (tr :ledger/worst-badge
                                           {:val (format-rtt-badge (:worst_rtt_ms it) (:worst_grade it))})}]
                (for [h hints]
                  [:cloview/badge {:key h
                                   :tone :warning
                                   :design design :theme p
                                   :text h}])
                [:ui/spacer {:key :sp}]
                [:ui/button {:key :copy
                             :test-id (str "btn-copy-inbox-" root)
                             :label (tr :row/copy)
                             :design design
                             :variant :secondary
                             :style {:padding [3 8]}
                             :on-press [:netledger/copy-domain root]}]
                [:ui/button {:key :pick
                             :test-id (str "btn-pick-inbox-" root)
                             :label (tr :row/pick-edit)
                             :design design
                             :variant (if editing? :primary :secondary)
                             :style {:padding [3 8]}
                             :on-press [:netledger/pick-domain root sel-vec root]}]]
               (when (seq samples)
                 [:ui/text {:key :samps
                            :test-id (str "inbox-samples-" root)
                            :text (tr :inbox/sample-hosts {:hosts (str/join ", " samples)})
                            :selectable? true
                            :wrap? true
                            :style {:font-family "Consolas"
                                    :font-size 11.5
                                    :color (:text-secondary p)}}])
               (when (seq (str reason))
                 [:ui/text {:key :reason
                            :text (tr :inbox/suggested-prefix {:reason reason})
                            :wrap? true
                            :style (assoc (theme/text-style p :caption) :color (:accent p))}])
               [:cloview/chip-group
                {:key :chips
                 :test-id (str "inbox-chips-" root)
                 :options inbox-group-chip-options
                 :selected sel
                 :locale locale
                 :on-toggle [:netledger/toggle-inbox-group root]}]]))]]]))))

(def ^:private digest-tab*
  (memo/memo-view
   (fn [locale design mode skills-list selected-skill archived-welcome? archived-md
        latest-diff latest-diff-path has-backup?]
     (let [p (theme/palette design mode)
           tr (nl-i18n/tr locale)
           skill-opts (mapv (fn [s]
                              {:value (:name s)
                               :label (localized-skill-label locale s)})
                            (if (seq skills-list) skills-list default-skills))
           eff-archived-md (if archived-welcome?
                             (tr :digest/welcome-md)
                             (or archived-md ""))]
       [:ui/scroll {:direction :vertical
                    :test-id "digest-scroll"
                    :style {:background (:bg-canvas p)}}
        [:ui/column {:gap 10 :style {:padding 8 :background (:bg-canvas p)}}
         ;; 1. Live Streaming Skill Digest Card (:ui/stream-view {:format :markdown})
         [:cloview/card
          {:key :live-digest
           :title (tr :digest/live-title)
           :subtitle (tr :digest/live-subtitle)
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
                        :label (tr :digest/generate-btn)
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
           :title (tr :digest/archived-title)
           :subtitle (tr :digest/archived-subtitle)
           :shadow :none
           :design design
           :theme p
           :gap 6}
          [:ui/markdown-view
           {:key :md-view
            :test-id "markdown-archived-summary"
            :markdown eff-archived-md
            :design design
            :theme mode
            :height 155
            :style {:height 155}
            :on-citation-click [:netledger/on-citation-click]}]]

         ;; 3. Staged or Recently Applied Script Unified Diff (:cloview/diff-preview + Rollback .bak)
         [:cloview/card
          {:key :script-diff
           :title (tr :diff/title)
           :subtitle (tr :diff/subtitle)
           :shadow :none
           :design design
           :theme p
           :trailing
           [:ui/button {:key :rb-btn
                        :test-id "btn-rollback-patch"
                        :label (tr :diff/rollback-btn)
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
                    (tr :diff/empty-placeholder))
            :max-height 180
            :locale locale
            :design design
            :theme p}]]]]))))

(def ^:private bottom-console*
  (memo/memo-view
   (fn [locale design mode drawer-open?]
     (let [p (theme/palette design mode)
           tr (nl-i18n/tr locale)]
       [:cloview/collapsible-drawer
        {:test-id "drawer-live-log"
         :title (tr :console/title)
         :subtitle (tr :console/subtitle)
         :expanded? (boolean drawer-open?)
         :on-toggle [:netledger/toggle-drawer]
         :locale locale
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
  (let [locale (i18n/locale db)
        tr (nl-i18n/tr locale)
        design (:design db :modern)
        mode (:theme-mode db :light)
        p (theme/palette design mode)
        inbox-cnt (count (:inbox db []))]
    (binding [i18n/*locale* locale]
      [:ui/column {:test-id "netledger-root"
                   :gap 0
                   :style {:background (:bg-canvas p)}}
       (top-header* locale
                    design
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
        (left-rail* locale
                    design
                    mode
                    (:batch-summary-spec db)
                    (:batch-summary db "")
                    (:task-steps db)
                    (:selected-step-id db :step-1)
                    (:pending-patch db)
                    (:editing-domain db "")
                    (:editing-root-domain db "")
                    (:editing-groups db #{})
                    (:search db "")
                    (:selected-grades db #{"All"})
                    (:selected-groups db #{"All"})
                    (:export-group db "intl-route-needed")
                    (:notice db))
        [:ui/tabs {:test-id "netledger-tabs"
                   :selected (:tab db :ledger)
                   :on-select [:netledger/set-tab]}
         [:ui/tab {:id :ledger :label (tr :tab/ledger)}
          (ledger-tab* locale
                       design
                       mode
                       (:kpis db)
                       (:rows db [])
                       (:search db "")
                       (:selected-grades db #{"All"})
                       (:selected-groups db #{"All"})
                       (:highlighted-domain db)
                       (:editing-domain db "")
                       (plot/plot-state db :grade-bars)
                       (plot/plot-state db :rtt-top))]
         [:ui/tab {:id :inbox :label (tr :tab/inbox {:count inbox-cnt})}
          (inbox-tab* locale
                      design
                      mode
                      (:inbox db [])
                      (:inbox-selections db {})
                      (:editing-domain db ""))]
         [:ui/tab {:id :digest :label (tr :tab/digest)}
          (digest-tab* locale
                       design
                       mode
                       (:skills db default-skills)
                       (:selected-skill db "latency-health-diagnosis")
                       (:archived-digest-welcome? db false)
                       (:archived-digest-md db "")
                       (:latest-diff db "")
                       (:latest-diff-path db "scripts/merge_window.go")
                       (:has-backup? db false))]]]
       (bottom-console* locale design mode (:drawer-open? db true))])))
