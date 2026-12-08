(ns quant.core
  "Quant Desk — Mode B polyglot backend (cloview.bridge) + metered trial and offline
  ES256 feature unlock (cloview.licensing), shared across JavaFX, WPF and Flutter.

  All monetary amounts travel as integer cents and rates as integer basis points
  (1 bp = 0.01%), so the single-file Java engine (`backend/java/QuantBackend.java`)
  and the pure .cljc loopback stand-in (`backend-contract`) produce identical results
  on Clojure/JVM, ClojureCLR and ClojureDart without floating-point drift."
  (:require [clojure.string :as str]
            [cloview.bridge.protocol :as p]
            [cloview.core.components :as comps]
            [cloview.core.store :as st]
            [cloview.core.theme :as theme]
            [cloview.licensing :as licensing]
            [cloview.licensing.ui :as ui]))

;; ---------------------------------------------------------------------------
;; Licensing constants (public key only; private key never shipped or stored)

(def product-id "quant-desk")

(def trial-secret "quant-desk-trial-v1")

(def demo-public-key
  "ES256 P-256 uncompressed public point (base64url, 65 bytes) for key id \"demo-1\"."
  "BMWIrB3PkldbowU1oNRQAiJF8Xox8hWsQwm0PEF3cLxjYUNnDnXIZJdB60woUx31zEKg3XGREDrAMYJjyZRs6Dw")

(def public-keys
  {"demo-1" demo-public-key})

(def sample-pro-key
  "Unbound, non-expiring demo Pro key verified offline with `demo-public-key`."
  (str "CLV1.eyJhbGciOiJFUzI1NiIsImZlYXR1cmVzIjpbIioiXSwiaWQiOiJMLURFTU8tMDAwMSIsImlz"
       "c3VlZCI6IjIwMjYtMTAtMjUiLCJraWQiOiJkZW1vLTEiLCJsaWNlbnNlZSI6IkRlbW8gUXVhbnQg"
       "RGVzayIsInByb2R1Y3QiOiJxdWFudC1kZXNrIiwidiI6MX0.ZFQecPgp1oSO3lpgNnlB8s34-q1x"
       "BCKrt0xNMc2pZ4zhqz5AQvuoFDLuqNWG74OpN5MSkEUMOXZHiuVflWwxLQ"))

(def stress-feature :pro/stress-report)

(def stress-gate
  "Three free runs of the multi-regime stress report before requiring a Pro key."
  {:mode :trial-count :max-uses 3})

;; ---------------------------------------------------------------------------
;; Deterministic integer parsing & formatting (never `str` a double)

(def ^:private digit-val
  {"0" 0 "1" 1 "2" 2 "3" 3 "4" 4 "5" 5 "6" 6 "7" 7 "8" 8 "9" 9})

(defn clamp [v lo hi]
  (max lo (min hi v)))

(defn parse-nonneg-int
  "Parse a non-negative integer string (optional spaces, `$` or `,` stripped), or `fallback`."
  [s fallback]
  (let [clean (str/replace (str s) #"[\s$,]" "")]
    (if (re-matches #"\d{1,12}" clean)
      (reduce (fn [acc i] (+ (* acc 10) (get digit-val (subs clean i (inc i)) 0)))
              0
              (range (count clean)))
      fallback)))

(defn parse-bps
  "Parse a percentage string such as \"7.5\", \"7.50%\" or \"-2.25\" into integer basis
  points (750, -225), or `fallback` when blank/invalid."
  [s fallback]
  (let [clean (str/replace (str s) #"[\s%,]" "")
        neg? (str/starts-with? clean "-")
        unsigned (if (or neg? (str/starts-with? clean "+")) (subs clean 1) clean)]
    (if-some [[_ whole-s frac-s] (re-matches #"(\d{1,3})(?:\.(\d{0,2})\d*)?" unsigned)]
      (let [whole (parse-nonneg-int whole-s 0)
            fpad (subs (str (or (not-empty frac-s) "") "00") 0 2)
            frac (parse-nonneg-int fpad 0)
            bps (+ (* whole 100) frac)]
        (if neg? (- bps) bps))
      fallback)))

(defn format-int
  "Format a signed integer with thousands commas (e.g. 12450 -> \"12,450\")."
  [n]
  (let [v (long (or n 0))
        neg? (neg? v)
        digits (str (if neg? (- v) v))
        len (count digits)
        rem0 (rem len 3)
        head (when (pos? rem0) [(subs digits 0 rem0)])
        groups (for [i (range rem0 len 3)] (subs digits i (+ i 3)))]
    (str (when neg? "-") (str/join "," (concat head groups)))))

(defn format-cents
  "Format integer cents as USD text (e.g. 2500000 -> \"$25,000.00\", -5025 -> \"-$50.25\")."
  [cents]
  (let [c (long (or cents 0))
        neg? (neg? c)
        ac (if neg? (- c) c)
        dollars (quot ac 100)
        rem-c (rem ac 100)
        cents-str (if (< rem-c 10) (str "0" rem-c) (str rem-c))]
    (str (when neg? "-") "$" (format-int dollars) "." cents-str)))

(defn format-bps
  "Format integer basis points as percentage text (e.g. 750 -> \"7.50%\", -150 -> \"-1.50%\")."
  [bps]
  (let [b (long (or bps 0))
        neg? (neg? b)
        ab (if neg? (- b) b)
        whole (quot ab 100)
        frac (rem ab 100)
        frac-str (if (< frac 10) (str "0" frac) (str frac))]
    (str (when neg? "-") whole "." frac-str "%")))

;; ---------------------------------------------------------------------------
;; Pure .cljc backend contract (exact parity with QuantBackend.java)

(defn- long-param [params k default-val]
  (let [v (get params k)]
    (if (number? v) (long v) default-val)))

(defn compound-balance
  "Monthly compounding in integer cents over `months` months."
  [principal-cents monthly-cents rate-bps months]
  (loop [m 0
         balance (max 0 (long principal-cents))]
    (if (< m months)
      (let [interest (quot (* balance rate-bps) 120000)
            next-bal (max 0 (+ balance interest monthly-cents))]
        (recur (inc m) next-bal))
      balance)))

(defn compute-compound [params]
  (let [principal (max 0 (long-param params :principal_cents 2500000))
        monthly (max 0 (long-param params :monthly_cents 50000))
        rate-bps (clamp (long-param params :rate_bps 750) -9500 10000)
        years (clamp (long-param params :years 10) 1 50)]
    (loop [y 1
           balance principal
           contributed principal
           yearly []]
      (if (<= y years)
        (let [[bal2 contrib2]
              (loop [m 0 b balance c contributed]
                (if (< m 12)
                  (let [interest (quot (* b rate-bps) 120000)]
                    (recur (inc m) (max 0 (+ b interest monthly)) (+ c monthly)))
                  [b c]))]
          (recur (inc y)
                 bal2
                 contrib2
                 (conj yearly {:year y :balance_cents bal2 :contributed_cents contrib2})))
        {:final_cents balance
         :contributed_cents contributed
         :gain_cents (- balance contributed)
         :yearly yearly}))))

(defn compute-stress-report [params]
  (let [principal (max 0 (long-param params :principal_cents 2500000))
        monthly (max 0 (long-param params :monthly_cents 50000))
        rate-bps (clamp (long-param params :rate_bps 750) -9500 10000)
        years (clamp (long-param params :years 10) 1 50)
        months (* years 12)
        regimes [["base" "Base Case" 0 0]
                 ["stagflation" "Stagflation Shock" -300 1500]
                 ["rate-spike" "Rate Spike" -150 2200]
                 ["recession" "Deep Recession" -450 3500]]
        scenarios (mapv (fn [[sid label rate-delta dd]]
                          (let [scen-rate (max -9500 (+ rate-bps rate-delta))
                                shocked-principal (quot (* principal (- 10000 dd)) 10000)
                                final-cents (compound-balance shocked-principal monthly scen-rate months)]
                            {:id sid
                             :label label
                             :rate_bps scen-rate
                             :drawdown_bps dd
                             :final_cents final-cents}))
                        regimes)]
    {:contributed_cents (+ principal (* months monthly))
     :scenarios scenarios}))

(defn- lcg-step [state]
  (rem (* state 48271) 2147483647))

(defn- simulate-mc-path [principal monthly mean-bps vol-bps years init-state]
  (loop [y 0
         balance principal
         s init-state]
    (if (< y years)
      (let [s1 (lcg-step s)
            u1 (- (rem s1 2001) 1000)
            s2 (lcg-step s1)
            u2 (- (rem s2 2001) 1000)
            s3 (lcg-step s2)
            u3 (- (rem s3 2001) 1000)
            z (+ u1 u2 u3)
            annual-bps (max -9500 (+ mean-bps (quot (* vol-bps z) 1000)))
            bal2 (compound-balance balance monthly annual-bps 12)]
        (recur (inc y) bal2 s3))
      [balance s])))

(defn run-monte-carlo-contract
  "Run the seeded 5-batch Monte Carlo simulation, calling `(on-batch! batch-num done total sample)`
  and checking `(cancelled?)` before each batch. Returns `{:cancelled true}` or the summary map."
  [params cancelled? on-batch!]
  (let [principal (max 0 (long-param params :principal_cents 2500000))
        monthly (max 0 (long-param params :monthly_cents 50000))
        mean-bps (clamp (long-param params :mean_bps 750) -9500 10000)
        vol-bps (clamp (long-param params :vol_bps 1600) 0 10000)
        years (clamp (long-param params :years 10) 1 50)
        paths (clamp (long-param params :paths 500) 10 5000)
        seed (long-param params :seed 42)
        rem0 (rem seed 2147483646)
        rem-pos (if (neg? rem0) (+ rem0 2147483646) rem0)
        init-state (inc rem-pos)
        batches 5]
    (loop [b 1
           state init-state
           terminals []]
      (cond
        (cancelled?)
        {:cancelled true}

        (<= b batches)
        (let [start-idx (quot (* paths (dec b)) batches)
              end-idx (quot (* paths b) batches)
              [terms2 state2 last-term]
              (loop [idx start-idx
                     s state
                     acc terminals
                     last-t principal]
                (if (< idx end-idx)
                  (let [[term s-next] (simulate-mc-path principal monthly mean-bps vol-bps years s)]
                    (recur (inc idx) s-next (conj acc term) term))
                  [acc s last-t]))]
          (on-batch! b end-idx paths last-term)
          (recur (inc b) state2 terms2))

        :else
        (let [sorted (vec (sort terminals))
              contributed (+ principal (* 12 years monthly))
              losses (count (filter #(< % contributed) sorted))
              loss-prob-bps (quot (* losses 10000) paths)
              n (count sorted)
              p10 (nth sorted (quot (* n 10) 100))
              p50 (nth sorted (quot (* n 50) 100))
              p90 (nth sorted (min (dec n) (quot (* n 90) 100)))]
          {:paths paths
           :contributed_cents contributed
           :p10_cents p10
           :p50_cents p50
           :p90_cents p90
           :loss_prob_bps loss-prob-bps})))))

(defn make-backend-contract
  "Stateful loopback handler supporting `$/cancel` notifications as well as all three
  Quant Desk methods."
  []
  (let [cancelled-ids (atom #{})]
    (fn [{:keys [id method params]} {:keys [respond! fail! notify!]}]
      (case method
        "$/cancel"
        (do (swap! cancelled-ids conj (str (:id params))) nil)

        "quant/compound"
        (respond! (compute-compound params))

        "quant/stress-report"
        (respond! (compute-stress-report params))

        "quant/monte-carlo"
        (let [id-str (str id)
              cancelled? (fn []
                           (if (contains? @cancelled-ids id-str)
                             (do (swap! cancelled-ids disj id-str) true)
                             false))
              res (run-monte-carlo-contract
                   params
                   cancelled?
                   (fn [b done total sample]
                     (notify! p/progress-method {:id id :value {:done done :total total}})
                     (notify! p/stream-method {:id id :item {:batch b
                                                             :done done
                                                             :total total
                                                             :sample_terminal_cents sample}})))]
          (if (:cancelled res)
            (fail! -32001 "cancelled")
            (respond! res)))

        (fail! -32601 (str "method not found: " method))))))

(def backend-contract
  "Default stateless/in-process backend contract function for `cloview.bridge.loopback`."
  (make-backend-contract))

;; ---------------------------------------------------------------------------
;; Application state & events

(def presets
  {:balanced {:label "Balanced 60/40"
              :principal-input "25000" :monthly-input "500"
              :rate-input "7.50" :vol-input "16.00"
              :years-input "10" :paths-input "500"
              :principal-cents 2500000 :monthly-cents 50000
              :rate-bps 750 :vol-bps 1600 :years 10 :paths 500}
   :conservative {:label "Income Treasury"
                  :principal-input "50000" :monthly-input "750"
                  :rate-input "4.50" :vol-input "6.50"
                  :years-input "15" :paths-input "500"
                  :principal-cents 5000000 :monthly-cents 75000
                  :rate-bps 450 :vol-bps 650 :years 15 :paths 500}
   :growth {:label "Global Equity"
            :principal-input "15000" :monthly-input "1000"
            :rate-input "9.50" :vol-input "22.00"
            :years-input "20" :paths-input "1000"
            :principal-cents 1500000 :monthly-cents 100000
            :rate-bps 950 :vol-bps 2200 :years 20 :paths 1000}})

(def initial-db
  {:preset :balanced
   :theme-mode :light
   :inputs (:balanced presets)
   :seed 42
   :batch-delay-ms 60
   :backend {:status :idle :info nil}
   :compound {:busy? false :result nil :error nil}
   :mc {:busy? false
        :cancelled? false
        :req-seq 0
        :active-id nil
        :progress {:done 0 :total 500}
        :batches []
        :result nil
        :error nil}
   :stress {:busy? false :result nil :error nil}})

(defonce store (st/create-store {:db initial-db}))

(defn- apply-input [inputs field raw]
  (case field
    :principal (let [dollars (clamp (parse-nonneg-int raw 0) 0 100000000)]
                 (assoc inputs :principal-input raw :principal-cents (* dollars 100)))
    :monthly (let [dollars (clamp (parse-nonneg-int raw 0) 0 10000000)]
               (assoc inputs :monthly-input raw :monthly-cents (* dollars 100)))
    :rate (assoc inputs :rate-input raw :rate-bps (clamp (parse-bps raw (:rate-bps inputs)) -9500 10000))
    :vol (assoc inputs :vol-input raw :vol-bps (clamp (parse-bps raw (:vol-bps inputs)) 0 10000))
    :years (assoc inputs :years-input raw :years (clamp (parse-nonneg-int raw (:years inputs)) 1 50))
    :paths (assoc inputs :paths-input raw :paths (clamp (parse-nonneg-int raw (:paths inputs)) 10 5000))
    inputs))

(def handlers
  {:events-db
   {:quant/preset
    (fn [db [_ preset-id]]
      (if-some [p (get presets preset-id)]
        (assoc db :preset preset-id :inputs p)
        db))

    :quant/toggle-theme
    (fn [db _]
      (assoc db :theme-mode (if (= :dark (:theme-mode db)) :light :dark)))

    :quant/input
    (fn [db [_ field raw]]
      (update db :inputs apply-input field (str raw)))

    :quant/backend-status
    (fn [db [_ _id status info]]
      (assoc db :backend {:status status :info info}))

    :quant/compound-done
    (fn [db [_ result]]
      (assoc db :compound {:busy? false :result result :error nil}))

    :quant/compound-failed
    (fn [db [_ failure]]
      (assoc db :compound {:busy? false :result nil :error (:error failure)}))

    :quant/mc-progress
    (fn [db [_ req-id progress]]
      (if (= req-id (get-in db [:mc :active-id]))
        (assoc-in db [:mc :progress] {:done (long (:done progress 0))
                                      :total (long (:total progress 0))})
        db))

    :quant/mc-batch
    (fn [db [_ req-id item]]
      (if (= req-id (get-in db [:mc :active-id]))
        (update-in db [:mc :batches] conj item)
        db))

    :quant/mc-done
    (fn [db [_ req-id result]]
      (if (= req-id (get-in db [:mc :active-id]))
        (update db :mc merge {:busy? false
                              :cancelled? false
                              :active-id nil
                              :progress {:done (long (:paths result 0))
                                         :total (long (:paths result 0))}
                              :result result
                              :error nil})
        db))

    :quant/mc-failed
    (fn [db [_ req-id failure]]
      (if (= req-id (get-in db [:mc :active-id]))
        (let [cancelled? (= :cancelled (:reason failure))]
          (update db :mc merge {:busy? false
                                :cancelled? cancelled?
                                :active-id nil
                                :error (when-not cancelled? (:error failure))}))
        db))

    :quant/stress-done
    (fn [db [_ result]]
      (assoc db :stress {:busy? false :result result :error nil}))

    :quant/stress-failed
    (fn [db [_ failure]]
      (assoc db :stress {:busy? false :result nil :error (:error failure)}))}

   :events-fx
   {:quant/run-compound
    (fn [{:keys [db]} _]
      (let [{:keys [principal-cents monthly-cents rate-bps years]} (:inputs db)]
        {:db (assoc db :compound {:busy? true :result (:result (:compound db)) :error nil})
         :backend/call {:method "quant/compound"
                        :params {:principal_cents principal-cents
                                 :monthly_cents monthly-cents
                                 :rate_bps rate-bps
                                 :years years}
                        :on-success [:quant/compound-done]
                        :on-failure [:quant/compound-failed]}}))

    :quant/run-monte-carlo
    (fn [{:keys [db]} _]
      (let [{:keys [principal-cents monthly-cents rate-bps vol-bps years paths]} (:inputs db)
            next-seq (inc (get-in db [:mc :req-seq] 0))
            req-id (keyword (str "mc-job-" next-seq))]
        {:db (assoc db :mc {:busy? true
                            :cancelled? false
                            :req-seq next-seq
                            :active-id req-id
                            :progress {:done 0 :total paths}
                            :batches []
                            :result nil
                            :error nil})
         :backend/stream {:method "quant/monte-carlo"
                          :id req-id
                          :params {:principal_cents principal-cents
                                   :monthly_cents monthly-cents
                                   :mean_bps rate-bps
                                   :vol_bps vol-bps
                                   :years years
                                   :paths paths
                                   :batch_delay_ms (:batch-delay-ms db 60)
                                   :seed (:seed db 42)}
                          :on-progress [:quant/mc-progress req-id]
                          :on-item [:quant/mc-batch req-id]
                          :on-success [:quant/mc-done req-id]
                          :on-failure [:quant/mc-failed req-id]}}))

    :quant/cancel-monte-carlo
    (fn [{:keys [db]} _]
      (if-some [req-id (and (get-in db [:mc :busy?]) (get-in db [:mc :active-id]))]
        {:backend/cancel {:id req-id}}
        {}))

    :pro/stress-report
    (licensing/wrap-gated-event
     stress-feature
     stress-gate
     (fn [{:keys [db]} _]
       (let [{:keys [principal-cents monthly-cents rate-bps years]} (:inputs db)]
         {:db (assoc db :stress {:busy? true :result (:result (:stress db)) :error nil})
          :backend/call {:method "quant/stress-report"
                         :params {:principal_cents principal-cents
                                  :monthly_cents monthly-cents
                                  :rate_bps rate-bps
                                  :years years}
                         :on-success [:quant/stress-done]
                         :on-failure [:quant/stress-failed]}})))

    :quant/fill-demo-key
    (fn [{:keys [db]} _]
      (if (some? (get-in db [:cloview/licensing :prompt]))
        {:dispatch [:licensing/key-input sample-pro-key]}
        {:dispatch-n [[:licensing/prompt stress-feature]
                      [:licensing/key-input sample-pro-key]]}))}})

(defn install-licensing!
  "Install `cloview.licensing` for Quant Desk. Optional `opts` overrides (e.g. `:machine-id`
  in unit tests) merge onto the app's public key configuration."
  ([] (install-licensing! {}))
  ([opts]
   (licensing/install! (merge {:product product-id
                               :public-keys public-keys
                               :trial-secret trial-secret}
                              opts))))

(defn register!
  "Idempotently install licensing, composite components, and Quant Desk event handlers."
  ([] (register! {}))
  ([licensing-opts]
   (comps/register!)
   (install-licensing! licensing-opts)
   (st/register-handlers! handlers)))

;; ---------------------------------------------------------------------------
;; Declarative canonical view (:modern GitHub Primer financial terminal, db -> hiccup)

(defn- quant-palette [db]
  (theme/palette {:design :modern :mode (:theme-mode db :light)}))

(defn- section-card-style [p]
  {:background (:bg-surface p)
   :border {:width 1 :color (:border-subtle p)}
   :radius 10
   :padding 16
   :shadow :sm})

(defn- stat-pill [p label value test-id]
  [:ui/box {:style {:background (:bg-subtle p)
                    :border {:width 1 :color (:border-subtle p)}
                    :radius 8
                    :padding [10 14]
                    :min-width 150}}
   [:ui/column {:gap 3}
    [:ui/text {:text label
               :style {:font-size 11 :font-weight :semibold :color (:text-secondary p)}}]
    [:ui/text {:test-id test-id
               :text value
               :style {:font-size 16 :font-weight :bold :color (:text-primary p)}}]]])

(defn- labeled-field [p label test-id value field]
  [:ui/column {:gap 4 :style {:width 144}}
   [:ui/text {:text label
              :style {:font-size 11 :font-weight :semibold :color (:text-secondary p)}}]
   [:ui/text-input {:test-id test-id
                    :value (str value)
                    :style (theme/input-style {:design :modern :theme p})
                    :on-change [:quant/input field]}]])

(defn- progress-bar [p done total]
  (let [track-w 280
        pct (if (pos? total) (clamp (quot (* done 100) total) 0 100) 0)
        fill-w (quot (* track-w pct) 100)]
    [:ui/box {:style {:width track-w
                      :height 10
                      :background (:bg-subtle p)
                      :border {:width 1 :color (:border-subtle p)}
                      :radius 5}}
     [:ui/align {:align :left}
      [:ui/box {:style {:width fill-w :height 8 :background (:accent p) :radius 4}}
       [:ui/spacer]]]]))

(defn- status-pill [p tone test-id text]
  (let [{:keys [fg bg border]} (theme/tone-tokens p tone)]
    [:ui/box {:style {:background bg
                      :border {:width 1 :color border}
                      :radius 6
                      :padding [4 10]}}
     [:ui/text (cond-> {:text text
                        :style {:font-size 12 :font-weight :semibold :color fg}}
                 test-id (assoc :test-id test-id))]]))

(defn- header-bar [db p]
  (let [raw-status (get-in db [:backend :status] :idle)
        bstatus (name raw-status)
        btone (case raw-status :ready :success :crashed :danger :neutral)
        {:keys [licensed? remaining]} (licensing/status db stress-feature stress-gate)
        licensee (get-in db [:cloview/licensing :license :licensee])
        lic-label (cond
                    licensed? (str "Licence: Pro (" (or licensee "Unlocked") ")")
                    (some? remaining) (str "Licence: Trial (" remaining " free left)")
                    :else "Licence: Loading")
        dark? (= :dark (:mode p))]
    [:ui/box {:style {:background (:bg-surface p)
                      :border {:width 1 :color (:border-subtle p)}
                      :padding [12 18]}}
     [:ui/column {:gap 6}
      [:ui/wrap {:gap 10 :run-gap 8}
       [:ui/text {:test-id "quant-title"
                  :text "Quant Desk"
                  :style {:font-size 20 :font-weight :bold :color (:text-primary p)}}]
       (status-pill p btone "backend-status" (str "Backend: " bstatus))
       (status-pill p (if licensed? :success :accent) "license-status" lic-label)
       (if licensed?
         [:ui/button {:key :deactivate
                      :test-id "deactivate-license"
                      :label "Deactivate"
                      :design :modern
                      :variant :danger
                      :on-press [:licensing/deactivate]}]
         (list
          [:ui/button {:key :fill-demo
                       :test-id "fill-demo-key"
                       :label "Fill Demo Key"
                       :design :modern
                       :variant :secondary
                       :on-press [:quant/fill-demo-key]}]
          [:ui/button {:key :open-lic
                       :test-id "open-license"
                       :label "Unlock Pro..."
                       :design :modern
                       :variant :primary
                       :on-press [:licensing/prompt stress-feature]}]))
       [:ui/button {:key :toggle-theme
                    :test-id "toggle-theme"
                    :label (if dark? "Light Mode" "Dark Mode")
                    :design :modern
                    :variant :secondary
                    :on-press [:quant/toggle-theme]}]]
      [:ui/text {:text "Mode B Java Engine + Offline ES256 Licensing (Primer Financial Terminal)"
                 :wrap? true
                 :style {:font-size 12 :color (:text-secondary p)}}]]]))

(defn- inputs-card [db p]
  (let [in (:inputs db)
        cur-preset (:preset db)]
    [:ui/box {:style (section-card-style p)}
     [:ui/column {:gap 12}
      [:ui/wrap {:gap 8 :run-gap 6}
       [:ui/text {:text "Portfolio Parameters"
                  :style {:font-size 15 :font-weight :bold :color (:text-primary p)}}]
       (for [[pid pmap] [[:balanced (:balanced presets)]
                         [:conservative (:conservative presets)]
                         [:growth (:growth presets)]]
             :let [active? (= pid cur-preset)]]
         [:ui/button {:key pid
                      :test-id (str "preset-" (name pid))
                      :label (if active? (str "[" (:label pmap) "]") (:label pmap))
                      :design :modern
                      :variant (if active? :primary :secondary)
                      :on-press [:quant/preset pid]}])]
      [:ui/wrap {:gap 12 :run-gap 10}
       (labeled-field p "Principal ($)" "input-principal" (:principal-input in) :principal)
       (labeled-field p "Monthly ($)" "input-monthly" (:monthly-input in) :monthly)
       (labeled-field p "Annual Return (%)" "input-rate" (:rate-input in) :rate)
       (labeled-field p "Volatility (%)" "input-vol" (:vol-input in) :vol)
       (labeled-field p "Horizon (years)" "input-years" (:years-input in) :years)
       (labeled-field p "MC Paths" "input-paths" (:paths-input in) :paths)]]]))

(defn- compound-card [db p]
  (let [{:keys [busy? result error]} (:compound db)
        yearly (take-last 5 (:yearly result))]
    [:ui/box {:style (section-card-style p)}
     [:ui/column {:gap 12}
      [:ui/wrap {:gap 10 :run-gap 6}
       [:ui/text {:text "1. Deterministic Compound Projection"
                  :style {:font-size 15 :font-weight :bold :color (:text-primary p)}}]
       [:ui/text {:text "(:backend/call -> quant/compound)"
                  :style {:font-size 11 :color (:text-muted p)}}]
       [:ui/button {:test-id "run-compound"
                    :label (if busy? "Running..." "Run Compound")
                    :design :modern
                    :variant :primary
                    :disabled? busy?
                    :on-press [:quant/run-compound]}]]
      (when error
        [:ui/text {:key :compound-error :test-id "compound-error"
                   :text error :wrap? true :style {:color (:danger p)}}])
      [:ui/wrap {:gap 12 :run-gap 8}
       (stat-pill p "Final Balance" (if result (format-cents (:final_cents result)) "--") "compound-final")
       (stat-pill p "Total Contributed" (if result (format-cents (:contributed_cents result)) "--") "compound-contributed")
       (stat-pill p "Net Compound Gain" (if result (format-cents (:gain_cents result)) "--") "compound-gain")]
      (when (seq yearly)
        [:ui/box {:key :compound-yearly
                  :style {:background (:bg-subtle p)
                          :border {:width 1 :color (:border-subtle p)}
                          :radius 8
                          :padding [10 12]}}
         [:ui/column {:gap 4}
          [:ui/text {:text "Trailing Annual Checkpoints:"
                     :style {:font-size 11 :font-weight :bold :color (:text-secondary p)}}]
          (for [row yearly]
            [:ui/wrap {:key (:year row) :gap 12 :run-gap 4}
             [:ui/text {:text (str "Year " (:year row))
                        :style {:width 70 :font-size 12 :color (:text-secondary p)}}]
             [:ui/text {:text (str "Balance: " (format-cents (:balance_cents row)))
                        :style {:font-size 12 :font-weight :semibold :color (:text-primary p)}}]
             [:ui/text {:text (str "Contributed: " (format-cents (:contributed_cents row)))
                        :style {:font-size 12 :color (:text-muted p)}}]])]])]]))

(defn- monte-carlo-card [db p]
  (let [{:keys [busy? cancelled? progress batches result error]} (:mc db)
        done (:done progress 0)
        total (:total progress 0)
        pct (if (pos? total) (clamp (quot (* done 100) total) 0 100) 0)
        status-text (cond
                      cancelled? (str "Cancelled at " done " / " total " paths (" pct "%)")
                      :else (str done " / " total " paths (" pct "%)"))]
    [:ui/box {:style (section-card-style p)}
     [:ui/column {:gap 12}
      [:ui/wrap {:gap 10 :run-gap 6}
       [:ui/text {:text "2. Seeded Monte Carlo Simulation"
                  :style {:font-size 15 :font-weight :bold :color (:text-primary p)}}]
       [:ui/text {:text "(:backend/stream + :backend/cancel)"
                  :style {:font-size 11 :color (:text-muted p)}}]
       [:ui/button {:test-id "run-mc"
                    :label (if busy? "Simulating..." "Run Monte Carlo")
                    :design :modern
                    :variant :primary
                    :disabled? busy?
                    :on-press [:quant/run-monte-carlo]}]
       [:ui/button {:test-id "cancel-mc"
                    :label "Cancel"
                    :design :modern
                    :variant :danger
                    :disabled? (not busy?)
                    :on-press [:quant/cancel-monte-carlo]}]]
      [:ui/wrap {:gap 12 :run-gap 6}
       (progress-bar p done total)
       [:ui/text {:test-id "mc-progress-text"
                  :text status-text
                  :style {:font-size 12 :font-weight :semibold :color (:text-secondary p)}}]]
      (when error
        [:ui/text {:key :mc-error :test-id "mc-error"
                   :text error :wrap? true :style {:color (:danger p)}}])
      [:ui/wrap {:gap 12 :run-gap 8}
       (stat-pill p "P10 (Bear)" (if result (format-cents (:p10_cents result)) "--") "mc-p10")
       (stat-pill p "P50 (Median)" (if result (format-cents (:p50_cents result)) "--") "mc-p50")
       (stat-pill p "P90 (Bull)" (if result (format-cents (:p90_cents result)) "--") "mc-p90")
       (stat-pill p "Loss Prob (< Principal+Contrib)"
                  (if result (format-bps (:loss_prob_bps result)) "--")
                  "mc-loss-prob")]
      (when (seq batches)
        [:ui/box {:key :mc-batches
                  :style {:background (:bg-subtle p)
                          :border {:width 1 :color (:border-subtle p)}
                          :radius 8
                          :padding [10 12]}}
         [:ui/column {:gap 3}
          [:ui/text {:text "Streamed Batch Checkpoints:"
                     :style {:font-size 11 :font-weight :bold :color (:text-secondary p)}}]
          (for [item batches]
            [:ui/text {:key (:batch item)
                       :test-id (str "mc-batch-" (:batch item))
                       :wrap? true
                       :text (str "Batch " (:batch item) " (" (:done item) "/" (:total item)
                                  " paths) - sample terminal: "
                                  (format-cents (:sample_terminal_cents item)))
                       :style {:font-size 12 :color (:text-primary p)}}])]])]]))

(defn- stress-card [db p]
  (let [{:keys [busy? result error]} (:stress db)
        scenarios (:scenarios result)]
    [:ui/box {:style (section-card-style p)}
     [:ui/column {:gap 12}
      [:ui/wrap {:gap 10 :run-gap 6}
       [:ui/text {:text "3. Multi-Regime Stress Test Report (Pro)"
                  :style {:font-size 15 :font-weight :bold :color (:text-primary p)}}]
       (ui/trial-badge db stress-feature stress-gate)
       [:ui/button {:test-id "run-stress"
                    :label (if busy? "Analyzing..." "Run Stress Report (Pro)")
                    :design :modern
                    :variant :primary
                    :disabled? busy?
                    :on-press [:pro/stress-report]}]]
      (when error
        [:ui/text {:key :stress-error :test-id "stress-error"
                   :text error :wrap? true :style {:color (:danger p)}}])
      (if (seq scenarios)
        [:ui/column {:key :stress-table :gap 6}
         (for [s scenarios]
           [:ui/box {:key (:id s)
                     :style {:background (:bg-subtle p)
                             :border {:width 1 :color (:border-subtle p)}
                             :radius 8
                             :padding [10 14]}}
            [:ui/wrap {:gap 12 :run-gap 4}
             [:ui/text {:text (:label s)
                        :style {:width 150 :font-size 13 :font-weight :bold :color (:text-primary p)}}]
             [:ui/text {:text (str "Rate: " (format-bps (:rate_bps s)))
                        :style {:width 110 :font-size 12 :color (:text-secondary p)}}]
             [:ui/text {:text (str "Initial Shock: -" (format-bps (:drawdown_bps s)))
                        :style {:width 150 :font-size 12 :color (:text-secondary p)}}]
             [:ui/text {:test-id (str "stress-final-" (:id s))
                        :text (format-cents (:final_cents s))
                        :style {:font-size 14 :font-weight :bold :color (:text-primary p)}}]]])]
        [:ui/text {:key :stress-empty
                   :test-id "stress-empty"
                   :text "Run the Pro Stress Report to evaluate Base Case, Stagflation Shock, Rate Spike and Deep Recession regimes."
                   :wrap? true
                   :style {:font-size 12 :color (:text-muted p)}}])]]))

(defn root
  "Root declarative view: db -> canonical hiccup."
  [db]
  (let [p (quant-palette db)]
    [:ui/column {:gap 0 :style {:background (:bg-canvas p)} :test-id "quant-root"}
     (header-bar db p)
     [:ui/scroll {:test-id "quant-scroll" :style {:background (:bg-canvas p)}}
      [:ui/column {:gap 14 :style {:padding 16 :background (:bg-canvas p)}}
       (inputs-card db p)
       (compound-card db p)
       (monte-carlo-card db p)
       (stress-card db p)]]
     (licensing/modal db {:product-name "Quant Desk Pro"})]))
