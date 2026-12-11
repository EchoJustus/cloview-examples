;; SPDX-License-Identifier: MIT
(ns netledger.javafx.smoke
  "Off-screen JavaFX smoke of NetLedger (`bb smoke:netledger:javafx`, harness step 02).

  Mounts `netledger.core/root` at `1380x900` in a hidden JavaFX stage and verifies:
    - Zero button `\"...\"` ellipsis truncation across `:en`, `:zh-Hant`, and `:zh-Hans`
    - Live trilingual switching via `:cloview/locale-switcher` + reactive stage title
    - Header badges, 5 KPI stat cards & 2 `:ui/interactive-plot` charts (`grade_bars` bar
      click filtering the ledger by Grade `D` + `rtt_top_domains`)
    - `:cloview/task-steps` across all 3 scenarios (`normal`, `edge_hallucination` -> Cloud
      audit rejection, and `format_drift_patch` -> inline `:cloview/approval-banner` HITL
      gate with strictly ZERO `:ui/modal` nodes + `:cloview/diff-preview` + Approve & Rollback)
    - `:ui/stream-view` in both `:log` (bottom native TextArea console) and `:markdown`
      (Tab 3 WebView digest stream) + `:ui/markdown-view` archived summary
    - `[domain:dl.acm.org]` citation chip click round-trip in WebView jumping to Tab 1,
      highlighting `dl.acm.org`, and auto-populating the Left-Rail Quick-Edit panel
    - Selectable domain `:ui/text` (`TextField`), right-click `ContextMenu`, 1-click
      clipboard copy (`btn-copy-domain-dl.acm.org`), and live Go `netledgerd` end-to-end
      1-click Quick-Edit group persistence (`btn-pick-domain-dl.acm.org` -> uncheck
      `cat-research` -> `btn-save-domain-groups` -> `workspace/groups/*.txt` updated)"
  (:require [cljfx.api :as fx]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.bridge.plot :as plot]
            [cloview.bridge.process :as process]
            [cloview.core.i18n :as i18n]
            [cloview.core.store :as st]
            [cloview.core.stream :as stream]
            [cloview.core.theme :as core-theme]
            [cloview.core.tree :as t]
            [cloview.fx.clipboard :as clipboard]
            [cloview.javafx.app :as jvm]
            [cloview.javafx.plot-canvas :as plot-canvas]
            [cloview.javafx.stream-view :as stream-view]
            [cloview.javafx.theme :as jfx-theme]
            [cloview.verify.report :as report]
            [netledger.core :as core]
            [netledger.i18n :as nl-i18n]
            [netledger.javafx.main :as main])
  (:import [java.awt Color Graphics2D]
           [java.awt.image BufferedImage]
           [javafx.application Platform]
           [javafx.scene Node Parent]
           [javafx.scene.control ButtonBase ContextMenu Control Label ScrollPane SplitPane
            Tab TabPane TextField TextInputControl]
           [javafx.scene.layout StackPane]
           [javafx.scene.text Text]
           [javafx.stage Stage]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(def ^:private timeout-ms 25000)

(def ^:private loopback-manifests
  [{:manifest_version 1
    :id "netledger"
    :name "NetLedger JavaFX Smoke Loopback"
    :protocol "cloview-bridge/1"
    :command {:default ["unused-netledgerd"]}
    :start "on-launch"}])

(defn- write-png-fixture! []
  (let [dir (io/file (System/getProperty "java.io.tmpdir") "cloview-netledger-jfx-smoke")
        _ (.mkdirs dir)
        png-file (io/file dir "fixture-netledger-plot.png")
        img (BufferedImage. 890 410 BufferedImage/TYPE_INT_ARGB)
        ^Graphics2D g (.createGraphics img)]
    (try
      (.setColor g Color/WHITE)
      (.fillRect g 0 0 890 410)
      (.setColor g (Color. 9 105 218))
      (.fillRect g 92 60 720 280)
      (ImageIO/write img "png" png-file)
      (finally
        (.dispose g)))
    (.getAbsolutePath png-file)))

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

(defn- node-text [^Node n]
  (cond
    (instance? Label n) (.getText ^Label n)
    (instance? TextInputControl n) (.getText ^TextInputControl n)
    :else nil))

(defn- text-of [^Stage stage id]
  (on-fx #(or (node-text (lookup stage id))
              (node-text (lookup stage (str id "/value")))
              (node-text (lookup stage (str id "/text")))
              (node-text (lookup stage (str id "/title")))
              (node-text (lookup stage (str id "/label")))
              (node-text (lookup stage (str id "/summary"))))))

(defn- press! [^Stage stage id]
  (on-fx #(let [n (lookup stage id)]
            (when-not (instance? ButtonBase n) (throw (ex-info (str "no button " id) {})))
            (.fire ^ButtonBase n)))
  (settle!))

(defn- modal-count [db]
  (count (filter #(= :ui/modal (:tag %)) (t/node-seq (t/normalize (core/root db))))))

(defn- ellipsized-buttons [^Stage stage]
  (on-fx
   (fn []
     (when-some [^Parent root (some-> stage .getScene .getRoot)]
       (.resize root 1380.0 900.0)
       (.applyCss root)
       (.layout root))
     (into []
           (keep (fn [^Node n]
                   (when (instance? ButtonBase n)
                     (let [^ButtonBase b n
                           logical (str (.getText b))
                           skin-texts (let [seen (java.util.IdentityHashMap.)]
                                        (letfn [(w [^Node x]
                                                  (when (and x (not (.containsKey seen x)))
                                                    (.put seen x true)
                                                    (cons x (when (instance? Parent x)
                                                              (mapcat w (.getChildrenUnmodifiable ^Parent x))))))]
                                          (keep (fn [^Node sn]
                                                  (when (instance? Text sn)
                                                    (str (.getText ^Text sn))))
                                                (w b))))]
                       (when (or (str/includes? logical "...")
                                 (str/includes? logical "\u2026")
                                 (some #(or (str/ends-with? % "...")
                                            (str/ends-with? % "\u2026"))
                                       skin-texts))
                         {:id (.getId b) :logical logical :skin (vec skin-texts)})))))
           (all-nodes stage)))))

(defn- mount! [store errors]
  (let [stage-p (promise)
        {:keys [mounted]} (jvm/start! {:store store
                                       :view core/root
                                       :title (nl-i18n/window-title :en "JavaFX")
                                       :title-fn (fn [db] (nl-i18n/window-title (i18n/locale db) "JavaFX"))
                                       :width 1380
                                       :height 900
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
        (throw (ex-info "netledger stage was not created" {})))))

(defn- checks! [rep]
  (let [errors (atom [])
        png-path (write-png-fixture!)
        _ (core/register!)
        _ (clipboard/reset-memory-clipboard!)
        _ (stream/reset-stream! core/live-log-stream-id)
        _ (stream/reset-stream! core/digest-stream-id)
        store (st/create-store {:db core/initial-db})
        _ (bridge/install! {:manifests loopback-manifests
                            :transport-fn (loopback/transport-fn
                                           (core/make-loopback-contract {:png-path png-path})
                                           {:name "netledger-jfx-smoke"})
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:netledger/backend-status]})
        _ (st/dispatch! store [:netledger/init {}])
        ^Stage stage (mount! store errors)]
    (try
      ;; 1. Header, 5 KPI cards, zero button "..." ellipsis, and 2 interactive plots
      (report/check! rep "shell/title" "NetLedger" (text-of stage "netledger-title"))
      (report/check! rep "shell/window-title-en"
                     "NetLedger Edge-Cloud Domain Ledger Watchdog - JavaFX"
                     (on-fx #(.getTitle stage)))
      (report/check! rep "shell/fakeip-guard" "Fake-IP Guard" (text-of stage "badge-fakeip-guard"))
      (report/check! rep "shell/no-button-ellipsis-en" [] (ellipsized-buttons stage))
      (report/check! rep "kpi/total-domains" "13" (text-of stage "kpi-total-domains"))
      (report/check! rep "kpi/slow-df" "4" (text-of stage "kpi-slow-df"))
      (report/check! rep "kpi/inbox-roots" "2" (text-of stage "kpi-inbox-roots"))
      (report/check! rep "kpi/audit-rejects-0" "0" (text-of stage "kpi-audit-rejections"))
      (report/check! rep "kpi/active-adapter" "Adapter C" (text-of stage "kpi-active-adapter"))
      (report/check! rep "rail/task-steps-present" true (on-fx #(some? (lookup stage "task-steps-batch"))))

      ;; 2. Interactive plot bar click filters ledger by Grade D, clicking again clears to All
      (let [^StackPane grade-sp (on-fx #(lookup stage "plot-grade-bars"))
            ^StackPane top-sp (on-fx #(lookup stage "plot-rtt-top"))
            _ (wait-for #(on-fx (fn []
                                  (and (:image-loaded? ((:state (plot-canvas/driver grade-sp))))
                                       (:image-loaded? ((:state (plot-canvas/driver top-sp)))))))
                        5000)
            cm (get-in (plot/plot-state (st/db store) :grade-bars) [:image :coordmap])
            d-item (some #(when (= "D" (:label %)) %) (get-in cm [:panels 0 :items]))
            cx (* 0.5 (+ (double (get-in d-item [:bbox :left])) (double (get-in d-item [:bbox :right]))))
            cy (* 0.5 (+ (double (get-in d-item [:bbox :top])) (double (get-in d-item [:bbox :bottom]))))]
        (report/check! rep "plots/both-loaded" [true true]
                       [(on-fx #(:image-loaded? ((:state (plot-canvas/driver grade-sp)))))
                        (on-fx #(:image-loaded? ((:state (plot-canvas/driver top-sp)))))])
        (on-fx #((:click! (plot-canvas/driver grade-sp)) cx cy))
        (settle!)
        (report/check! rep "plots/click-grade-d-filters-ledger" #{"D"} (:selected-grades (st/db store)))
        (on-fx #((:click! (plot-canvas/driver grade-sp)) cx cy))
        (settle!)
        (report/check! rep "plots/second-click-clears-grade-filter" #{"All"} (:selected-grades (st/db store))))

      ;; 3. Scenario 1 ("normal"): Run Window Now -> :log & :markdown :ui/stream-view populated!
      (press! stage "btn-run-window-now")
      (let [^StackPane log-sp (on-fx #(lookup stage "stream-live-log"))
            log-st (on-fx #(stream-view/stream-view-state log-sp))]
        (report/check! rep "stream/log-console-subscribed" true (:subscribed? log-st))
        (report/check! rep "stream/log-console-has-batch-lines" true
                       (str/includes? (str (:text log-st)) "Merged window into domain-ledger.tsv"))
        (report/check! rep "stream/digest-registry-has-domain-chips" true
                       (str/includes? (:text (stream/snapshot core/digest-stream-id)) "[domain:dl.acm.org]")))

      ;; 4. Tab 3 :ui/stream-view {:format :markdown} & [domain:dl.acm.org] citation click round-trip!
      (st/dispatch! store [:netledger/set-tab :digest])
      (settle!)
      (let [^StackPane md-stream-sp (on-fx #(lookup stage "stream-skill-digest"))
            ^StackPane md-arch-sp (on-fx #(lookup stage "markdown-archived-summary"))
            ready? (wait-for #(on-fx (fn []
                                       (and (:web-ready? (stream-view/stream-view-state md-stream-sp))
                                            (:loaded-ok? (stream-view/markdown-view-state md-arch-sp)))))
                             8000)]
        (report/check! rep "digest/markdown-webviews-ready" true ready?)
        ;; Click the rendered [domain:dl.acm.org] .cv-chip button inside the live stream WebView!
        (on-fx #(stream-view/eval-stream-js!
                 md-stream-sp
                 "(function(){ var btn = document.querySelector('button.cv-chip[data-id=\"dl.acm.org\"]'); if(btn){ btn.click(); return true; } return false; })();"))
        (wait-for #(and (= :ledger (:tab (st/db store)))
                        (= "dl.acm.org" (:highlighted-domain (st/db store))))
                  4000)
        (report/check! rep "digest/citation-click-jumps-to-ledger-and-populates-quick-edit"
                       [:ledger "dl.acm.org" "dl.acm.org"]
                       [(:tab (st/db store))
                        (:highlighted-domain (st/db store))
                        (:editing-domain (st/db store))]))

      ;; 5. Scenario 2 ("edge_hallucination"): Cloud Pre-Flight Gate terminates false alarm
      (st/dispatch! store [:netledger/set-scenario "edge_hallucination"])
      (settle!)
      (press! stage "btn-run-window-now")
      (report/check! rep "cloud-gate/audit-rejection-incremented" "1" (text-of stage "kpi-audit-rejections"))
      (report/check! rep "cloud-gate/no-hitl-banner-on-audit-reject" nil (on-fx #(lookup stage "banner-hitl-patch")))

      ;; 6. Scenario 3 ("format_drift_patch"): Inline :cloview/approval-banner (0 :ui/modal!) + Diff + Approve + Rollback
      (st/dispatch! store [:netledger/set-scenario "format_drift_patch"])
      (settle!)
      (press! stage "btn-run-window-now")
      (report/check! rep "hitl/inline-approval-banner-mounted" true (on-fx #(some? (lookup stage "banner-hitl-patch"))))
      (report/check! rep "hitl/zero-ui-modal-airspace-safe" 0 (modal-count (st/db store)))
      (report/check! rep "hitl/no-button-ellipsis-with-banner" [] (ellipsized-buttons stage))
      (report/check! rep "hitl/diff-preview-mounted" true (on-fx #(some? (lookup stage "diff-preview-patch"))))
      (press! stage "banner-hitl-patch/approve")
      (report/check! rep "hitl/banner-dismissed-after-approve" nil (on-fx #(lookup stage "banner-hitl-patch")))
      (report/check! rep "hitl/backup-flag-enabled" true (:has-backup? (st/db store)))
      (st/dispatch! store [:netledger/set-tab :digest])
      (settle!)
      (press! stage "btn-rollback-patch")
      (report/check! rep "hitl/rollback-notice-confirmed" true
                     (str/includes? (str (get-in (st/db store) [:notice :text])) "Rolled back"))

      ;; 7. Tab 2 Folded eTLD+1 Inbox: Suggest Categories -> Commit Selected Groups & Ruleset Export
      (st/dispatch! store [:netledger/set-tab :inbox])
      (settle!)
      (let [before-roots (count (:inbox (st/db store)))]
        (press! stage "btn-suggest-categories")
        (report/check! rep "inbox/suggestions-prechecked-without-committing"
                       [true before-roots]
                       [(pos? (count (:inbox-selections (st/db store))))
                        (count (:inbox (st/db store)))])
        (press! stage "btn-commit-groups")
        (report/check! rep "inbox/commit-clears-classified-roots" 0 (count (:inbox (st/db store)))))
      (press! stage "btn-export-ruleset")
      (report/check! rep "groups/ruleset-exported" true
                     (str/includes? (str (get-in (st/db store) [:notice :text])) "Exported"))

      ;; 8. Design systems & Dark Mode toggle (verifying Scene.getFill & stylesheet!)
      (press! stage "design-fluent")
      (report/check! rep "design/fluent" :fluent (:design (st/db store)))
      (press! stage "design-gnome")
      (report/check! rep "design/gnome" :gnome (:design (st/db store)))
      (press! stage "design-modern")
      (report/check! rep "design/modern" :modern (:design (st/db store)))
      (let [light-sheets (on-fx #(vec (.getStylesheets (.getScene stage))))]
        (press! stage "toggle-theme")
        (report/check! rep "theme/dark" :dark (:theme-mode (st/db store)))
        (let [dark-pal (core-theme/palette :modern :dark)
              expected-fill (javafx.scene.paint.Color/web ^String (:bg-canvas dark-pal))
              actual-fill (on-fx #(.getFill (.getScene stage)))
              dark-sheets (on-fx #(vec (.getStylesheets (.getScene stage))))]
          (report/check! rep "theme/dark-scene-fill" expected-fill actual-fill)
          (report/check! rep "theme/dark-stylesheet-switched"
                         [true [(jfx-theme/stylesheet-uri :modern :dark)]]
                         [(not= light-sheets dark-sheets) dark-sheets])))
      (press! stage "toggle-theme")
      (report/check! rep "theme/light-restored" :light (:theme-mode (st/db store)))

      ;; 9. Live Go netledgerd End-to-End Quick-Edit, Selectable Text, ContextMenu, Clipboard & Trilingual UX
      (let [dir (main/app-dir (System/getProperty "cloview.app.dir") (System/getProperty "user.dir"))
            win? (= "windows" (process/platform))
            bin-file (io/file dir "backend" "out" (if win? "netledgerd.exe" "netledgerd"))
            bin-path (.getAbsolutePath bin-file)
            ws-root (io/file (System/getProperty "java.io.tmpdir")
                             (str "cloview-netledger-jfx-live-" (System/currentTimeMillis)))
            ws-dir (.getAbsolutePath (io/file ws-root "workspace"))]
        (report/check! rep "live-go/binary-present" true (.isFile bin-file))
        (when (.isFile bin-file)
          (.mkdirs (io/file ws-dir))
          (bridge/shutdown-all! 0)
          (st/dispatch! store [:netledger/set-tab :ledger])
          (st/dispatch! store [:netledger/set-editing-domain ""])
          (st/dispatch! store [:netledger/clear-editing-groups])
          (bridge/install! {:manifests (core/make-manifests {:workspace-dir ws-dir
                                                             :win-cmd [bin-path "--workspace" ws-dir]
                                                             :default-cmd [bin-path "--workspace" ws-dir]})
                            :vars {:appDir dir
                                   :dataDir (.getAbsolutePath ws-root)
                                   :tempDir (.getAbsolutePath ws-root)}
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:netledger/backend-status]})
          (st/dispatch! store [:netledger/init {}])
          (report/check! rep "live-go/workspace-seeded"
                         true
                         (wait-for #(>= (count (:rows (st/db store))) 24) 15000))

          ;; Selectable domain TextField & right-click ContextMenu on both TextField and Card
          (let [dom-info (on-fx
                          (fn []
                            (let [dn (lookup stage "ledger-domain-dl.acm.org")
                                  cn (lookup stage "ledger-card-dl.acm.org")]
                              {:is-textfield? (instance? TextField dn)
                               :read-only? (and (instance? TextField dn) (not (.isEditable ^TextField dn)))
                               :text (when (instance? TextField dn) (.getText ^TextField dn))
                               :dom-menu-items (if (and (instance? Control dn)
                                                        (some? (.getContextMenu ^Control dn)))
                                                 (.size (.getItems ^ContextMenu (.getContextMenu ^Control dn)))
                                                 0)
                               :card-has-menu? (and (some? cn)
                                                    (some? (.getOnContextMenuRequested ^Node cn)))})))]
            (report/check! rep "ux/selectable-domain-and-context-menu"
                           {:is-textfield? true
                            :read-only? true
                            :text "dl.acm.org"
                            :dom-menu-items 5
                            :card-has-menu? true}
                           dom-info))

          ;; 1-click Copy button -> clipboard
          (clipboard/reset-memory-clipboard!)
          (press! stage "btn-copy-domain-dl.acm.org")
          (report/check! rep "ux/copy-domain-clipboard" "dl.acm.org" (clipboard/last-copied-text))

          ;; 1-click Pick/Edit -> populates Left Rail Quick-Edit -> uncheck cat-research -> Save Groups -> Go disk updated!
          (press! stage "btn-pick-domain-dl.acm.org")
          (report/check! rep "ux/pick-domain-populates-left-rail"
                         ["dl.acm.org" "acm.org" #{"cat-research" "intl-route-needed"} true]
                         [(text-of stage "input-target-domain")
                          (:editing-root-domain (st/db store))
                          (:editing-groups (st/db store))
                          (on-fx #(some? (lookup stage "btn-use-root-domain")))])
          (press! stage "chip-edit-domain-groups/cat-research")
          (report/check! rep "ux/uncheck-inherited-group"
                         #{"intl-route-needed"}
                         (:editing-groups (st/db store)))
          (press! stage "btn-save-domain-groups")
          (report/check! rep "live-go/quick-edit-persisted-to-snapshot"
                         true
                         (wait-for
                          #(= ["intl-route-needed"]
                              (:groups (some (fn [r] (when (= "dl.acm.org" (:domain r)) r))
                                             (:rows (st/db store)))))
                          10000))
          (let [cat-res-txt (slurp (io/file ws-dir "groups" "cat-research.txt") :encoding "UTF-8")
                intl-txt (slurp (io/file ws-dir "groups" "intl-route-needed.txt") :encoding "UTF-8")]
            (report/check! rep "live-go/groups-txt-updated-on-disk"
                           [false true]
                           [(str/includes? cat-res-txt "\nacm.org\n")
                            (str/includes? intl-txt "acm.org")]))

          ;; Live Trilingual Switching (:en -> :zh-Hant -> :zh-Hans -> :en) + 0 "..." truncations!
          (press! stage "locale-switcher/zh-Hant")
          (report/check! rep "i18n/zh-Hant-locale-and-title"
                         [:zh-Hant
                          "NetLedger 端雲協同網絡流與域名台賬巡檢台 - JavaFX"
                          "選定域名快速編輯"
                          "已追蹤域名"]
                         [(:cloview/locale (st/db store))
                          (on-fx #(.getTitle stage))
                          (text-of stage "card-quick-domain-edit")
                          (text-of stage "kpi-total-domains/label")])
          (report/check! rep "i18n/no-button-ellipsis-zh-Hant" [] (ellipsized-buttons stage))

          (press! stage "locale-switcher/zh-Hans")
          (report/check! rep "i18n/zh-Hans-locale-and-title"
                         [:zh-Hans
                          "NetLedger 端云协同网络流与域名台账巡检台 - JavaFX"
                          "选定域名快速编辑"
                          "已追踪域名"]
                         [(:cloview/locale (st/db store))
                          (on-fx #(.getTitle stage))
                          (text-of stage "card-quick-domain-edit")
                          (text-of stage "kpi-total-domains/label")])
          (report/check! rep "i18n/no-button-ellipsis-zh-Hans" [] (ellipsized-buttons stage))

          (press! stage "locale-switcher/en")
          (report/check! rep "i18n/en-restored-and-no-ellipsis"
                         [:en
                          "NetLedger Edge-Cloud Domain Ledger Watchdog - JavaFX"
                          []]
                         [(:cloview/locale (st/db store))
                          (on-fx #(.getTitle stage))
                          (ellipsized-buttons stage)])))

      (report/check! rep "render-errors" [] @errors)
      (finally
        (bridge/shutdown-all! 3000)
        (on-fx #(.close stage))))))

(defn run-smoke! [out]
  (let [started (report/now-ms)
        rep (report/new-report "netledger-jvm-smoke" "jvm/javafx")]
    (swap! rep assoc :env (report/host-info))
    (try
      (checks! rep)
      (catch Throwable e (report/error! rep "netledger" e) (.printStackTrace e)))
    (let [final (report/finish rep started (report/now-ms))]
      (report/write-json! out final)
      (println (str "netledger jvm smoke: " (if (:ok final) "OK" "FAILED")
                    " (" (:checks_passed final) "/" (:checks_total final) " checks) -> " out))
      (if (:ok final) 0 1))))

(defn -main [& [out]]
  (let [code (run-smoke! (or out "verify/out/netledger-jvm-smoke.json"))]
    (shutdown-agents)
    (Platform/exit)
    (System/exit code)))
