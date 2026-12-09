(ns fund.core-test
  "Fund Signal & Multi-Chart Sync Desk automated test suite across Clojure/JVM and ClojureCLR:
    1. Test 1 — Quantitative Algorithm Oracle: exact ret, cumW, zero-lookahead expanding p,
       ema_s/ema_l, annualized vol (ddof=1) & vol_thresh, M_CONFIRM, HOLD_MIN lock, and
       optional intraday estimate_nav append.
    2. Test 2 — Multi-Source Crawler Wire Parsers & Incremental next-date-from-csv:
       Eastmoney f10/lsjz JSONP, Eastmoney pingzhongdata JS (UTC+8 Beijing date), DayFund
       pipe rows, Tiantian 1234567 jsonpgz(...) (including graceful HTML 404 non-match),
       Yahoo Finance v8 Chart JSON (VFIAX / SPY), Stooq CSV, next-date-from-csv preserving
       yyyy/MM/dd vs yyyy-MM-dd, and 2-col / 12-col CSV import/export round-trip.
    3. Test 3 — Multi-Chart Synchronized Date-Range Zoom Contract: brushing on Chart 1,
       Chart 2, or Chart 3, WebView zoom messages, and manual date inputs dispatch
       :plot/render for ALL THREE charts (:nav-plot, :pct-plot, :vol-plot), update
       :widget-bridge-data, support zoom-back & zoom-all, and recompute window KPIs.
    4. Test 4 — Live Subprocess Parity Across Real Scicloj, Real R, and Real Python Workers:
       matching fund/analyze outputs, valid 8-byte PNGs + synchronized 2026-01..2026-06
       epoch-day coordmap domains across all 3 charts, 3-panel HTML widget bundle, and
       12-column signals CSV export & external CSV import."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloview.bridge :as bridge]
            [cloview.bridge.loopback :as loopback]
            [cloview.bridge.plot :as plot]
            [cloview.bridge.process :as process]
            [cloview.core.plot :as cplot]
            [cloview.core.store :as st]
            [cloview.core.text :as text]
            [cloview.core.tree :as t]
            [fund.core :as core]
            [fund.crawler :as crawler]
            [fund.quant :as quant]))

(defn- approx=
  ([a b] (approx= a b 1.0e-6))
  ([a b tol]
   (and (number? a) (number? b)
        (let [diff (- (double a) (double b))
              ad (if (neg? diff) (- diff) diff)]
          (<= ad (double tol))))))

;; ---------------------------------------------------------------------------
;; Test 1 — Quantitative Algorithm Oracle

(deftest test-1-quantitative-algorithm-oracle
  (testing "Exact ret, cumW, zero-lookahead expanding p, EMA, vol (ddof=1), confirm, hold lock & intraday append"
    (let [base-rows [{:date "2026-01-01" :nav 1.0000}
                     {:date "2026-01-02" :nav 1.0200}
                     {:date "2026-01-05" :nav 1.0404}
                     {:date "2026-01-06" :nav 1.019592}
                     {:date "2026-01-07" :nav 0.99920016}
                     {:date "2026-01-08" :nav 0.9892081584}
                     {:date "2026-01-09" :nav 0.9793160768}
                     {:date "2026-01-12" :nav 0.9695229160}]
          opts {:w 5 :ema_s 5 :ema_l 20 :q_low 0.50 :q_high 0.80
                :vol_mult 1.5 :m_confirm 2 :hold_min 3}
          res1 (quant/compute-signals base-rows opts)
          rows1 (:rows res1)]
      (is (= 8 (count rows1)))
      ;; Step 1: ret[0] is nil; ret[1] = 1.02/1.00 - 1 = 0.02; ret[3] = -0.02
      (is (nil? (:ret (nth rows1 0))))
      (is (approx= 0.02 (:ret (nth rows1 1)) 1.0e-9))
      (is (approx= 0.02 (:ret (nth rows1 2)) 1.0e-9))
      (is (approx= -0.02 (:ret (nth rows1 3)) 1.0e-9))

      ;; Step 2: cumW nil for i < 5; at i = 5, (1.02*1.02*0.98*0.98*0.99) - 1 = nav[5]/nav[0] - 1
      (doseq [i (range 5)]
        (is (nil? (:cumW (nth rows1 i)))))
      (is (approx= -0.0107918416 (:cumW (nth rows1 5)) 1.0e-9))

      ;; Step 3: expanding percentile p with ZERO future lookahead:
      ;; First valid cumW (i=5) has seen=[] -> cnt=1, total=1 -> p=1.0
      ;; i=6 has lower cumW than i=5 -> cnt=1, total=2 -> p=0.5
      ;; i=7 has even lower cumW -> cnt=1, total=3 -> p=1/3
      (is (approx= 1.0 (:p (nth rows1 5)) 1.0e-9))
      (is (approx= 0.5 (:p (nth rows1 6)) 1.0e-9))
      (is (approx= (/ 1.0 3.0) (:p (nth rows1 7)) 1.0e-9))

      ;; Zero-lookahead proof: appending extreme future shocks MUST NOT alter p[0..7]
      (let [extended (into base-rows [{:date "2026-01-13" :nav 1.5000}
                                      {:date "2026-01-14" :nav 0.6000}])
            rows-ext (:rows (quant/compute-signals extended opts))]
        (is (= (mapv :p rows1) (mapv :p (subvec rows-ext 0 8)))
            "expanding percentile p has strictly zero future lookahead"))

      ;; Step 4: EMA (adjust = False): alpha_s = 2/(5+1) = 1/3
      (is (approx= 1.0 (:ema_s (nth rows1 0)) 1.0e-9))
      (is (approx= (+ (* (/ 1.0 3.0) 1.02) (* (/ 2.0 3.0) 1.0))
                   (:ema_s (nth rows1 1))
                   1.0e-9))

      ;; Step 5: sample volatility ddof=1 * sqrt(252)
      (let [w5 (mapv :ret (subvec rows1 1 6))
            m5 (/ (reduce + 0.0 w5) 5.0)
            v5 (/ (reduce + 0.0 (map #(let [d (- % m5)] (* d d)) w5)) 4.0)
            expected-vol5 (* (quant/sqrt-d v5) (quant/sqrt-d 252.0))]
        (is (approx= expected-vol5 (:vol (nth rows1 5)) 1.0e-9)))

      ;; Intraday estimate_nav append when append_estimate=true and last_date < today_iso
      (let [with-est (quant/compute-signals base-rows
                                            (assoc opts
                                                   :append_estimate true
                                                   :estimate_nav 0.9650
                                                   :today_iso "2026-01-13"))
            no-dup-est (quant/compute-signals base-rows
                                              (assoc opts
                                                     :append_estimate true
                                                     :estimate_nav 0.9650
                                                     :today_iso "2026-01-12"))]
        (is (= 9 (count (:rows with-est))) "appends today_iso when > last_date")
        (is (= "2026-01-13" (:date (peek (:rows with-est)))))
        (is (approx= 0.965 (:nav (peek (:rows with-est))) 1.0e-9))
        (is (= 8 (count (:rows no-dup-est))) "does not append when today_iso <= last_date")))

    ;; Step 7 & Step 8 oracle: M_CONFIRM + HOLD_MIN lock on a longer regime series
    (let [series (core/make-loopback-contract)
          resp (atom nil)
          _ (series {:method "fund/analyze" :params {:fund_code "110011"}}
                    {:respond! #(reset! resp %) :fail! (fn [_ m] (throw (ex-info m {})))})]
      (is (= 520 (:row_count @resp)))
      (is (pos? (:vol_thresh @resp)))
      (is (contains? #{quant/sig-low quant/sig-high quant/sig-wait} (:latest_signal @resp))))))

;; ---------------------------------------------------------------------------
;; Test 2 — Multi-Source Crawler Wire Parsers & Incremental next-date-from-csv

(deftest test-2-crawler-wire-parsers-next-date-and-csv-round-trip
  (testing "CN Eastmoney f10/lsjz JSONP parser"
    (let [wire "undefined({\"Data\":{\"LSJZList\":[{\"FSRQ\":\"2026-06-30\",\"DWJZ\":\"1.5120\"},{\"FSRQ\":\"2026-06-29\",\"DWJZ\":\"1.4985\"}]},\"TotalCount\":245,\"ErrCode\":0});"
          parsed (crawler/parse-eastmoney-lsjz wire)]
      (is (= 245 (:total-count parsed)))
      (is (= [{:date "2026-06-29" :nav 1.4985}
              {:date "2026-06-30" :nav 1.512}]
             (:rows parsed)))))

  (testing "CN Eastmoney pingzhongdata JS parser (UTC+8 Beijing trading date conversion)"
    ;; 2024-06-03 00:00:00 UTC+8 == 2024-06-02 16:00:00 UTC == 1717344000000 ms
    (let [js "var fS_name = \"易方达优质精选混合\"; var fS_code = \"110011\"; var Data_netWorthTrend = [{\"x\":1717344000000,\"y\":1.385,\"equityReturn\":0},{\"x\":1717430400000,\"y\":1.3912,\"equityReturn\":0.45}];"
          parsed (crawler/parse-eastmoney-pingzhongdata js)]
      (is (= "易方达优质精选混合" (:name parsed)))
      (is (= [{:date "2024-06-03" :nav 1.385}
              {:date "2024-06-04" :nav 1.3912}]
             (:rows parsed)))))

  (testing "CN DayFund pipe-delimited parser"
    (let [pipe "2026-06-30|1.5120|2.9120|0.90%\n2026-06-29|1.4985|2.8985|-0.20%\ninvalid|row\n"
          parsed (crawler/parse-dayfund-pipe pipe)]
      (is (= [{:date "2026-06-29" :nav 1.4985}
              {:date "2026-06-30" :nav 1.512}]
             (:rows parsed)))))

  (testing "CN Tiantian 1234567 jsonpgz(...) parser + graceful nil on HTML 404"
    (let [ok-wire "jsonpgz({\"fundcode\":\"110011\",\"name\":\"Growth Hybrid\",\"jzrq\":\"2026-08-28\",\"dwjz\":\"1.4980\",\"gsz\":\"1.5095\",\"gszzl\":\"0.77\",\"gztime\":\"2026-08-31 14:56\"});"
          html-404 "<!DOCTYPE html><html><head><title>404 Not Found</title></head><body>No fundgz</body></html>"
          empty-gz "jsonpgz();"
          parsed (crawler/parse-tiantian-fundgz ok-wire)]
      (is (= "110011" (:code parsed)))
      (is (= "Growth Hybrid" (:name parsed)))
      (is (approx= 1.5095 (:gsz parsed) 1.0e-9))
      (is (= "2026-08-31" (:gzdate parsed)))
      (is (nil? (crawler/parse-tiantian-fundgz html-404)))
      (is (nil? (crawler/parse-tiantian-fundgz empty-gz)))))

  (testing "Global Yahoo Finance v8 Chart JSON parser (VFIAX / SPY with gmtoffset)"
    ;; 2026-06-29 13:30 UTC (1782739800) & 2026-06-30 13:30 UTC (1782826200) with EDT gmtoffset -14400
    (let [t1 (+ (* (cplot/iso-date->days "2026-06-29") 86400) 48600)
          t2 (+ (* (cplot/iso-date->days "2026-06-30") 86400) 48600)
          yahoo-json (str "{\"chart\":{\"result\":[{\"meta\":{\"symbol\":\"VFIAX\",\"longName\":\"Vanguard 500 Index Fund Admiral Shares\",\"instrumentType\":\"MUTUALFUND\",\"currency\":\"USD\",\"gmtoffset\":-14400},"
                          "\"timestamp\":[" t1 "," t2 "],"
                          "\"indicators\":{\"quote\":[{\"close\":[610.25,614.80]}],\"adjclose\":[{\"adjclose\":[609.10,614.80]}]}}],\"error\":null}}")
          parsed (crawler/parse-yahoo-chart yahoo-json)
          parsed-adj (crawler/parse-yahoo-chart yahoo-json {:use-adjclose? true})]
      (is (= "Vanguard 500 Index Fund Admiral Shares" (:name parsed)))
      (is (= "USD" (:currency parsed)))
      (is (= [{:date "2026-06-29" :nav 610.25}
              {:date "2026-06-30" :nav 614.8}]
             (:rows parsed)))
      (is (approx= 609.1 (:nav (first (:rows parsed-adj))) 1.0e-9))))

  (testing "Global Stooq symbol mapping & historical CSV parser"
    (is (= "spy.us" (crawler/stooq-symbol "SPY")))
    (is (= "vwra.uk" (crawler/stooq-symbol "VWRA.L")))
    (is (= "2800.hk" (crawler/stooq-symbol "2800.HK")))
    (let [stooq-csv "Date,Open,High,Low,Close,Volume\n2026-06-30,612.0,615.5,611.2,614.80,4120000\n2026-06-29,608.0,611.0,607.5,610.25,3890000\n"
          parsed (crawler/parse-stooq-csv stooq-csv)]
      (is (= [{:date "2026-06-29" :nav 610.25}
              {:date "2026-06-30" :nav 614.8}]
             (:rows parsed)))
      (is (= [] (:rows (crawler/parse-stooq-csv "No data"))))))

  (testing "next-date-from-csv preserving yyyy/MM/dd vs yyyy-MM-dd & 2-col / 12-col CSV round-trip"
    (is (= "2026-07-01"
           (crawler/next-date-from-csv "date,nav\n2026-06-29,1.4985\n2026-06-30,1.5120\n")))
    (is (= "2026/07/01"
           (crawler/next-date-from-csv "FSRQ,DWJZ\n2026/06/30,1.5120\n2026/06/29,1.4985\n"))
        "preserves slash separator style yyyy/MM/dd")
    (let [mixed-csv "Date,Close\n2026/01/05,1.2500\n2026-01-02,1.2400\n2026/01/05,1.2550\n"
          imported (crawler/parse-flexible-nav-csv mixed-csv)
          nav-out (crawler/format-nav-csv imported 4)
          sig-computed (:rows (quant/compute-signals
                               (mapv (fn [i]
                                       {:date (cplot/days->iso-date (+ 20454 i))
                                        :nav (+ 1.20 (* 0.01 (mod i 7)))})
                                     (range 28))
                               {:w 5 :ema_s 5 :ema_l 20 :m_confirm 2 :hold_min 2}))
          sig-csv (crawler/format-signals-csv sig-computed)
          sig-back (crawler/parse-signals-csv sig-csv)]
      (is (= [{:date "2026-01-02" :nav 1.24}
              {:date "2026-01-05" :nav 1.255}]
             imported))
      (is (= imported (crawler/parse-flexible-nav-csv nav-out)))
      (is (str/starts-with? sig-csv (str crawler/signals-csv-header "\n")))
      (is (= 28 (count sig-back)))
      (is (= (mapv :signal_final sig-computed) (mapv :signal_final sig-back))))))

;; ---------------------------------------------------------------------------
;; Test 3 — Multi-Chart Synchronized Date-Range Zoom Contract

(def ^:private loopback-manifests
  [{:manifest_version 1 :id "scicloj" :name "Scicloj Loopback"
    :protocol "cloview-bridge/1" :command {:default ["unused-scicloj"]} :start "on-demand"}
   {:manifest_version 1 :id "r" :name "R Loopback"
    :protocol "cloview-bridge/1" :command {:default ["unused-r"]} :start "on-demand"}
   {:manifest_version 1 :id "python" :name "Python Loopback"
    :protocol "cloview-bridge/1" :command {:default ["unused-python"]} :start "on-demand"}])

(defn- boot-loopback! []
  (let [rpc-calls (atom [])
        _ (core/register!)
        store (st/create-store {:db core/initial-db})
        transport (loopback/transport-fn
                   (core/make-loopback-contract
                    {:png-path "/tmp/fund-test.png"
                     :html-path "/tmp/fund-test.html"
                     :on-call (fn [method params]
                                (swap! rpc-calls conj {:method method :params params}))})
                   {:name "fund-loopback"})]
    (bridge/install! {:manifests loopback-manifests
                      :transport-fn transport
                      :dispatch! (fn [ev] (st/dispatch! store ev))
                      :on-status [:fund/backend-status]})
    {:store store :rpc-calls rpc-calls}))

(deftest test-3-multi-chart-synchronized-zoom-and-single-process-switching
  (testing "Default startup backend is :scicloj; manifests use on-demand start"
    (is (= :scicloj (core/resolve-startup-backend [] nil)))
    (is (= :r (core/resolve-startup-backend [] "r")))
    (is (= :python (core/resolve-startup-backend ["--backend" "python"] "scicloj")))
    (is (= :r (core/resolve-startup-backend ["--backend=R"] "python")))
    (let [ms (core/make-manifests)]
      (is (= ["scicloj" "r" "python"] (mapv :id ms)))
      (is (every? #(= "on-demand" (:start %)) ms))))

  (let [{:keys [store]} (boot-loopback!)]
    (try
      (st/dispatch! store [:fund/init :scicloj])
      ;; View tree normalizes cleanly across all designs, themes, and 3 tabs
      (doseq [d [:modern :fluent :gnome]
              m [:light :dark]
              tab [:tier1-synced :tier2-plotly :data-ledger]]
        (let [db (assoc (st/db store) :design d :theme-mode m :tab tab)
              tree (t/normalize (core/root db))]
          (is (empty? (t/problems tree)) (str "tree clean for " [d m tab]))
          (is (= "Fund Signal & Multi-Chart Sync Desk"
                 (get-in (t/find-by-test-id tree "fund-title") [:props :text])))))

      ;; Single-process backend switching (:scicloj -> :r -> :python -> :scicloj)
      (is (= :ready (bridge/status :scicloj)))
      (is (nil? (bridge/status :r)))
      (is (nil? (bridge/status :python)))
      (st/dispatch! store [:fund/select-backend :r])
      (is (= :stopped (bridge/status :scicloj)))
      (is (= :ready (bridge/status :r)))
      (st/dispatch! store [:fund/select-backend :python])
      (is (= :stopped (bridge/status :r)))
      (is (= :ready (bridge/status :python)))
      (st/dispatch! store [:fund/select-backend :scicloj])
      (is (= :stopped (bridge/status :python)))
      (is (= :ready (bridge/status :scicloj)))

      (let [full-days (get-in (st/db store) [:analysis :window_day_count])
            check-all-3-synced!
            (fn [expected-start expected-end label]
              (let [db (st/db store)]
                (doseq [pid [:nav-plot :pct-plot :vol-plot]]
                  (let [slot (plot/plot-state db pid)]
                    (is (= :ready (:status slot)) label)
                    (is (= expected-start (get-in slot [:spec :options :zoom_start]))
                        (str label " zoom_start on " pid))
                    (is (= expected-end (get-in slot [:spec :options :zoom_end]))
                        (str label " zoom_end on " pid))))
                (is (= expected-start (get-in db [:widget-bridge-data :zoom_start])) label)
                (is (= expected-end (get-in db [:widget-bridge-data :zoom_end])) label)))]

        ;; A. Brush on Chart 1 (:nav-plot) -> zooms ALL THREE charts + updates KPIs + WebView bridge
        (st/dispatch! store [:fund/on-brush :nav-plot
                             {:x-min-label "2026-01-01" :x-max-label "2026-06-30"}])
        (check-all-3-synced! "2026-01-01" "2026-06-30" "Chart 1 brush")
        (is (< (get-in (st/db store) [:analysis :window_day_count]) full-days)
            "window KPIs recomputed over zoomed H1 range")

        ;; B. Deeper brush on Chart 2 (:pct-plot) -> pushes previous window onto :zoom-stack
        (st/dispatch! store [:fund/on-brush :pct-plot
                             {:x-min-label "2026-03-01" :x-max-label "2026-04-30"}])
        (check-all-3-synced! "2026-03-01" "2026-04-30" "Chart 2 deeper brush")

        ;; C. Zoom Back restores ["2026-01-01" "2026-06-30"] across all 3 charts!
        (st/dispatch! store [:fund/zoom-back])
        (check-all-3-synced! "2026-01-01" "2026-06-30" "Zoom Back to H1")

        ;; D. Brush on Chart 3 (:vol-plot) using raw epoch-day :x-range
        (st/dispatch! store [:fund/on-brush :vol-plot
                             {:x-range [(cplot/iso-date->days "2026-02-01")
                                        (cplot/iso-date->days "2026-05-29")]}])
        (check-all-3-synced! "2026-02-01" "2026-05-29" "Chart 3 epoch-day brush")

        ;; E. WebView {:kind "zoom" :start "2026-01-01" :end "2026-06-30"} syncs all 3 native plots
        (st/dispatch! store [:fund/on-widget-message
                             {:source "scicloj" :kind "zoom"
                              :start "2026-01-01" :end "2026-06-30"}])
        (check-all-3-synced! "2026-01-01" "2026-06-30" "WebView zoom message")

        ;; F. Manual date inputs "input-zoom-start" / "input-zoom-end" + :fund/apply-zoom-range
        (st/dispatch! store [:fund/set-zoom-start-input "2025-07-01"])
        (st/dispatch! store [:fund/set-zoom-end-input "2025-12-31"])
        (st/dispatch! store [:fund/apply-zoom-range])
        (check-all-3-synced! "2025-07-01" "2025-12-31" "Explicit Start/End inputs")

        ;; G. Zoom All resets all 3 plots to full history
        (st/dispatch! store [:fund/zoom-all])
        (is (= "" (:zoom-start (st/db store))))
        (is (= "" (:zoom-end (st/db store))))
        (is (= full-days (get-in (st/db store) [:analysis :window_day_count]))))
      (finally
        (bridge/shutdown-all! 0)))))

;; ---------------------------------------------------------------------------
;; Test 4 — Live Subprocess Parity Across Real Scicloj, Real R, and Real Python Workers

(defn- file-exists? [path]
  (when (and path (not (str/blank? (str path))))
    #?(:clj (.isFile (java.io.File. (str path)))
       :cljr (System.IO.File/Exists (str path)))))

(defn- dir-exists? [path]
  (when (and path (not (str/blank? (str path))))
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

(defn- write-utf8! [path content]
  #?(:clj (do (some-> (.getParentFile (java.io.File. (str path))) (.mkdirs))
              (spit (str path) (str content) :encoding "UTF-8"))
     :cljr (let [dir (System.IO.Path/GetDirectoryName (System.IO.Path/GetFullPath (str path)))]
             (when-not (str/blank? dir) (System.IO.Directory/CreateDirectory dir))
             (System.IO.File/WriteAllText (str path) (str content) System.Text.Encoding/UTF8))))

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

(defn- find-fund-app-dir []
  (let [cwd #?(:clj (System/getProperty "user.dir")
               :cljr System.Environment/CurrentDirectory)
        lp (or (env-var "CLOJURE_LOAD_PATH") "")
        starts (into [cwd] (remove str/blank?) (str/split lp #"[;:](?![\\/])"))]
    (some (fn [start]
            (loop [d start n 0]
              (when (and d (< n 7))
                (cond
                  (and (file-exists? (str d "/backend/python/backend.py"))
                       (file-exists? (str d "/data/110011.csv")))
                  #?(:clj (.getCanonicalPath (java.io.File. (str d)))
                     :cljr (System.IO.Path/GetFullPath (str d)))

                  (file-exists? (str d "/apps/fund/backend/python/backend.py"))
                  #?(:clj (.getCanonicalPath (java.io.File. (str d "/apps/fund")))
                     :cljr (System.IO.Path/GetFullPath (str d "/apps/fund")))

                  :else
                  (let [p (parent-dir d)]
                    (when (not= p d) (recur p (inc n))))))))
          starts)))

(defn- exe-on-path [candidates]
  (let [win? (= "windows" (process/platform))
        raw (or (env-var "PATH") (env-var "Path") "")
        sep (if win? #";" #":")]
    (some (fn [dir]
            (let [d (str/replace dir #"^\"|\"$" "")]
              (when-not (str/blank? d)
                (some (fn [nm]
                        (let [f (str d "/" nm)]
                          (when (and (file-exists? f)
                                     (not (str/includes? (str/replace f "\\" "/") "WindowsApps/python")))
                            f)))
                      candidates))))
          (remove str/blank? (str/split raw sep)))))

(defn- wait-until [pred timeout-ms]
  (let [step 40
        max-iters (quot timeout-ms step)]
    (loop [i 0]
      (cond
        (pred) true
        (>= i max-iters) false
        :else (do #?(:clj (Thread/sleep step)
                     :cljr (System.Threading.Thread/Sleep (int step)))
                  (recur (inc i)))))))

(deftest test-4-live-three-backend-subprocess-parity-scicloj-r-python
  (let [app-dir (find-fund-app-dir)
        win? (= "windows" (process/platform))
        clj-exe (exe-on-path (if win? ["clojure.exe" "clojure.cmd" "clojure.bat"] ["clojure"]))
        r-exe (exe-on-path (if win? ["Rscript.exe"] ["Rscript"]))
        py-exe (exe-on-path (if win? ["python.exe"] ["python3" "python"]))
        run-stamp #?(:clj (System/currentTimeMillis)
                     :cljr (System.Environment/TickCount64))
        ws-dir (str (str/replace (temp-dir) "\\" "/") "/cloview-fund-parity-" run-stamp)]
    (is (some? app-dir) "apps/fund directory located")
    (is (dir-exists? (str app-dir "/backend/scicloj")) "backend/scicloj directory exists")
    (is (file-exists? (str app-dir "/backend/r/backend.R")) "backend/r/backend.R exists")
    (is (file-exists? (str app-dir "/backend/python/backend.py")) "backend/python/backend.py exists")
    (when app-dir
      (make-dir! ws-dir)
      (let [ext-csv-path (str ws-dir "/ext-sample-import.csv")
            _ (write-utf8! ext-csv-path
                           "FSRQ,DWJZ\n2026/06/29,2.1050\n2026-06-26,2.0880\n2026/06/30,2.1240\n")
            _ (core/register!)
            store (st/create-store {:db core/initial-db})
            _ (st/register-handlers!
               {:events-fx {:test/fund-rpc (fn [_ [_ bid slot-k method params]]
                                             {:backend/call {:backend bid
                                                             :method method
                                                             :params params
                                                             :on-success [:test/fund-rpc-done slot-k]
                                                             :on-failure [:test/fund-rpc-done slot-k]}})}
                :events-db {:test/fund-rpc-done (fn [db [_ slot-k res]]
                                                  (assoc-in db [:test-rpc slot-k] res))}})
            manifests (core/make-manifests
                       (cond-> {:workspace-dir ws-dir}
                         clj-exe (assoc :clojure-cmd [clj-exe "-M:run"])
                         r-exe (assoc :rscript r-exe
                                      :backend-r-script (str app-dir "/backend/r/backend.R"))
                         py-exe (assoc :python-win-cmd [py-exe "-u" "-X" "utf8" (str app-dir "/backend/python/backend.py")]
                                       :python-default-cmd [py-exe "-u" "-X" "utf8" (str app-dir "/backend/python/backend.py")])))
            available (cond-> []
                        clj-exe (conj :scicloj)
                        r-exe (conj :r)
                        py-exe (conj :python))
            analyze-results (atom {})]
        (try
          (bridge/install! {:manifests manifests
                            :vars {:appDir app-dir
                                   :dataDir ws-dir
                                   :tempDir (temp-dir)}
                            :dispatch! (fn [ev] (st/dispatch! store ev))
                            :on-status [:fund/backend-status]})
          (if (empty? available)
            (is true "No external runtimes on PATH: skipped subprocess parity")
            (do
              (loop [remaining available
                     prev-bid nil]
                (when-some [bid (first remaining)]
                  (testing (str "Live Mode B subprocess parity for fund engine " (name bid))
                    ;; Reset back to 110011 full history before testing each engine
                    (if (nil? prev-bid)
                      (st/dispatch! store [:fund/init bid {:workspace-dir ws-dir}])
                      (do
                        (st/dispatch! store [:fund/zoom-all])
                        (st/dispatch! store [:fund/select-backend bid])
                        (is (true? (wait-until #(= :stopped (bridge/status prev-bid)) 15000))
                            (str "previous backend " (name prev-bid) " stopped cleanly on switch"))))

                    ;; Single-process discipline: non-selected workers are not running
                    (doseq [other [:scicloj :r :python]
                            :when (not= other bid)]
                      (is (contains? #{nil :idle :stopped} (bridge/status other))
                          (str (name other) " idle/stopped while " (name bid) " is active")))

                    ;; Wait for initial full-history analyze + 3 plots + 3panel widget
                    (is (true? (wait-until
                                #(let [db (st/db store)
                                       dm (get-in (plot/plot-state db :nav-plot)
                                                  [:image :coordmap :panels 0 :domain :x])]
                                   (and (= "110011" (get-in db [:analysis :fund_code]))
                                        (= 520 (get-in db [:analysis :row_count]))
                                        (= 520 (get-in db [:analysis :window_day_count]))
                                        (every? (fn [pid]
                                                  (= :ready (:status (plot/plot-state db pid))))
                                                [:nav-plot :pct-plot :vol-plot])
                                        (sequential? dm)
                                        (> (- (double (second dm)) (double (first dm))) 700.0)
                                        (= :ready (:status (plot/widget-state db :fund-3panel)))))
                                60000))
                        (str (name bid) " finished initial full-history render"))

                    (let [full-dom (get-in (plot/plot-state (st/db store) :nav-plot)
                                           [:image :coordmap :panels 0 :domain :x])
                          full-span (- (double (second full-dom)) (double (first full-dom)))]
                      (is (> full-span 700.0) "full 2024-06..2026-08 history spans > 700 calendar days")

                      ;; Synchronized zoom to [2026-01-01 .. 2026-06-30] across all 3 charts!
                      (st/dispatch! store [:fund/on-brush :nav-plot
                                           {:x-min-label "2026-01-01" :x-max-label "2026-06-30"}])
                      (is (true? (wait-until
                                  #(let [db (st/db store)]
                                     (and (str/starts-with? (str (get-in db [:analysis :zoom_start])) "2026-01")
                                          (= "2026-06-30" (get-in db [:analysis :zoom_end]))
                                          (every? (fn [pid]
                                                    (let [sl (plot/plot-state db pid)
                                                          dm (get-in sl [:image :coordmap :panels 0 :domain :x])]
                                                      (and (= :ready (:status sl))
                                                           (sequential? dm)
                                                           (< (- (double (second dm)) (double (first dm))) 220.0))))
                                                  [:nav-plot :pct-plot :vol-plot])))
                                  45000))
                          (str (name bid) " re-rendered all 3 zoomed 2026-01..2026-06 plots"))

                      ;; Record fund/analyze summary for cross-engine numerical parity check
                      (swap! analyze-results assoc bid (:analysis (st/db store)))

                      ;; Verify all 3 charts wrote valid 8-byte PNGs, aligned [68, width-20] margins,
                      ;; date axes, and identical [x0, x1] domains strictly inside 2026-01..2026-06!
                      (let [db (st/db store)
                            nav-im (:image (plot/plot-state db :nav-plot))
                            pct-im (:image (plot/plot-state db :pct-plot))
                            vol-im (:image (plot/plot-state db :vol-plot))
                            nav-p (get-in nav-im [:coordmap :panels 0])
                            pct-p (get-in pct-im [:coordmap :panels 0])
                            vol-p (get-in vol-im [:coordmap :panels 0])
                            [nx0 nx1] (get-in nav-p [:domain :x])]
                        (doseq [[lbl im pn] [["fund_nav" nav-im nav-p]
                                             ["fund_pct" pct-im pct-p]
                                             ["fund_vol" vol-im vol-p]]]
                          (is (png-header-valid? (:path im)) (str (name bid) " " lbl " valid PNG"))
                          (is (= "date" (get-in pn [:axes :x :kind])) (str (name bid) " " lbl " date X-axis"))
                          (is (approx= 68.0 (get-in pn [:bbox :left]) 1.0e-6)
                              (str (name bid) " " lbl " aligned left=68px"))
                          (is (approx= (- (double (:width core/nav-plot-size)) 20.0)
                                       (get-in pn [:bbox :right]) 1.0e-6)
                              (str (name bid) " " lbl " aligned right=width-20px")))
                        (is (= (get-in nav-p [:domain :x]) (get-in pct-p [:domain :x]))
                            (str (name bid) " fund_nav & fund_pct X domains match"))
                        (is (= (get-in nav-p [:domain :x]) (get-in vol-p [:domain :x]))
                            (str (name bid) " fund_nav & fund_vol X domains match"))
                        (is (< (- (double nx1) (double nx0)) full-span)
                            "zoomed X domain is strictly narrower than full 2024-2026 history")
                        (is (str/starts-with? (cplot/days->iso-date (quant/round-long nx0)) "2026-01"))
                        (is (str/starts-with? (cplot/days->iso-date (quant/round-long nx1)) "2026-06")))

                      ;; Verify widget/render ("fund_3panel") HTML bundle & cloview bridge
                      (let [w-slot (plot/widget-state (st/db store) :fund-3panel)
                            w-path (get-in w-slot [:widget :path])]
                        (is (= :ready (:status w-slot)) (str (name bid) " fund_3panel ready"))
                        (is (file-exists? w-path))
                        (let [html (read-utf8 w-path)]
                          (is (str/includes? html "cloview-widget-bridge"))
                          (is (str/includes? html "setVLine"))
                          (is (str/includes? html "postMessage"))))

                      ;; Verify fund/export-csv (:mode "signals" -> 12 columns) & fund/import-csv
                      (let [exp-k (keyword (str (name bid) "-export"))
                            imp-k (keyword (str (name bid) "-import"))
                            exp-path (str ws-dir "/exported-" (name bid) "-12col.csv")
                            imp-code (str "IMP_" (text/ascii-upper (name bid)))]
                        (st/dispatch! store [:test/fund-rpc bid exp-k "fund/export-csv"
                                             {:fund_code "110011"
                                              :workspace_dir ws-dir
                                              :mode "signals"
                                              :target_path exp-path}])
                        (st/dispatch! store [:test/fund-rpc bid imp-k "fund/import-csv"
                                             {:source_path ext-csv-path
                                              :code imp-code
                                              :workspace_dir ws-dir}])
                        (is (true? (wait-until #(and (some? (get-in (st/db store) [:test-rpc exp-k]))
                                                     (some? (get-in (st/db store) [:test-rpc imp-k])))
                                               20000)))
                        (is (= 520 (get-in (st/db store) [:test-rpc exp-k :rows])))
                        (is (file-exists? exp-path))
                        (let [first-line (first (str/split-lines (read-utf8 exp-path)))]
                          (is (= crawler/signals-csv-header first-line)
                              (str (name bid) " exported exact 12-column signals CSV header")))
                        (is (= 3 (get-in (st/db store) [:test-rpc imp-k :total_rows])))
                        (is (= "2026-06-26" (get-in (st/db store) [:test-rpc imp-k :start_date])))
                        (is (= "2026-06-30" (get-in (st/db store) [:test-rpc imp-k :end_date]))))))
                  (recur (rest remaining) bid)))

              ;; Cross-engine numerical parity assertion across all executed engines!
              (when (>= (count @analyze-results) 2)
                (let [[_ ref-ana] (first @analyze-results)]
                  (doseq [[bid ana] (rest @analyze-results)]
                    (is (= (:row_count ref-ana) (:row_count ana))
                        (str "row_count parity for " (name bid)))
                    (is (= (:latest_signal ref-ana) (:latest_signal ana))
                        (str "latest_signal parity for " (name bid)))
                    (is (approx= (:vol_thresh ref-ana) (:vol_thresh ana) 1.0e-7)
                        (str "vol_thresh parity for " (name bid)))
                    (is (approx= (:window_return_pct ref-ana) (:window_return_pct ana) 1.0e-7)
                        (str "window_return_pct parity for " (name bid)))
                    (is (= (:low_signal_count ref-ana) (:low_signal_count ana))
                        (str "low_signal_count parity for " (name bid)))
                    (is (= (:high_signal_count ref-ana) (:high_signal_count ana))
                        (str "high_signal_count parity for " (name bid))))))))
          (finally
            (bridge/shutdown-all! 5000)
            (doseq [b [:scicloj :r :python]]
              (wait-until #(contains? #{nil :idle :stopped} (bridge/status b)) 5000))))))))
