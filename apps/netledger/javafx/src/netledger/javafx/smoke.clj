(ns netledger.javafx.smoke
  "Off-screen JavaFX smoke of NetLedger (`bb smoke:netledger:javafx`, harness step 02).

  Mounts `netledger.core/root` at `1380x900` in a hidden JavaFX stage with deterministic
  loopback manifests + temporary PNG fixture on disk, verifying:
    - Zero button `\"...\"` ellipsis truncation across every button in the scene
    - Header badges, 5 KPI stat cards & 2 `:ui/interactive-plot` charts (`grade_bars` bar
      click filtering the ledger by Grade `D` + `rtt_top_domains`)
    - `:cloview/task-steps` across all 3 scenarios (`normal`, `edge_hallucination` -> Cloud
      audit rejection, and `format_drift_patch` -> inline `:cloview/approval-banner` HITL
      gate with strictly ZERO `:ui/modal` nodes + `:cloview/diff-preview` + Approve & Rollback)
    - `:ui/stream-view` in both `:log` (bottom native TextArea console) and `:markdown`
      (Tab 3 WebView digest stream) + `:ui/markdown-view` archived summary
    - `[domain:dl.acm.org]` citation chip click round-trip in WebView jumping to Tab 1
      and highlighting `dl.acm.org`
    - Tab 2 folded `eTLD+1` Inbox `[Suggest Categories]` & `[Commit Selected Groups]`
    - Design systems (`:fluent`, `:gnome`, `:modern`) & Dark Mode `Scene.getFill` + stylesheet"
  (:require [cljfx.api :as fx]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.bridge.plot :as plot]
            [cloview.core.store :as st]
            [cloview.core.stream :as stream]
            [cloview.core.theme :as core-theme]
            [cloview.core.tree :as t]
            [cloview.javafx.app :as jvm]
            [cloview.javafx.plot-canvas :as plot-canvas]
            [cloview.javafx.stream-view :as stream-view]
            [cloview.javafx.theme :as jfx-theme]
            [cloview.verify.report :as report]
            [netledger.core :as core])
  (:import [java.awt Color Graphics2D]
           [java.awt.image BufferedImage]
           [javafx.application Platform]
           [javafx.scene Node Parent]
           [javafx.scene.control ButtonBase Label ScrollPane SplitPane Tab TabPane]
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

(defn- text-of [^Stage stage id]
  (on-fx #(or (let [n (lookup stage id)] (when (instance? Label n) (.getText ^Label n)))
              (let [n (lookup stage (str id "/value"))] (when (instance? Label n) (.getText ^Label n)))
              (let [n (lookup stage (str id "/text"))] (when (instance? Label n) (.getText ^Label n)))
              (let [n (lookup stage (str id "/summary"))] (when (instance? Label n) (.getText ^Label n))))))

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
                                       :title "netledger smoke"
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
      (report/check! rep "shell/fakeip-guard" "Fake-IP Guard" (text-of stage "badge-fakeip-guard"))
      (report/check! rep "shell/no-button-ellipsis" [] (ellipsized-buttons stage))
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
        (report/check! rep "digest/citation-click-jumps-to-ledger-and-highlights"
                       [:ledger "dl.acm.org"]
                       [(:tab (st/db store)) (:highlighted-domain (st/db store))]))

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

      (report/check! rep "render-errors" [] @errors)
      (finally
        (bridge/shutdown-all! 0)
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
