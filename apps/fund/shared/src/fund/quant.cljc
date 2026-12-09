(ns fund.quant
  "Portable quantitative fund/ETF signal pipeline and window KPI analytics shared across
  Clojure/JVM and ClojureCLR.

  Implements the exact 8-step zero-lookahead signal algorithm:
    1. Daily simple return `ret[i] = nav[i] / nav[i-1] - 1.0` (`ret[0] = nil`)
    2. Rolling W-day compounded return `cumW[i] = prod_{k=i-W+1..i} (1 + ret[k]) - 1`
    3. Expanding historical percentile `p[i]` with zero future lookahead
    4. Unadjusted exponential moving averages `ema_s` and `ema_l` (`alpha = 2 / (span + 1)`)
    5. Rolling W-day annualized sample volatility (`ddof = 1`, `* sqrt(252)`) and
       `vol_thresh = VOL_MULT * median(valid vol)`
    6. Raw regime `raw_sig` (`\"低位\"`, `\"高位\"`, `\"等待\"`)
    7. Consecutive run confirmation `low_run`, `high_run`, `signal` (`>= M_CONFIRM`)
    8. Minimum holding period lock `signal_final` (`HOLD_MIN`)"
  (:require [clojure.string :as str]
            [cloview.core.plot :as cplot]))

;; ---------------------------------------------------------------------------
;; Portable scalar math & deterministic fixed-point formatting

(defn sqrt-d
  "Portable square root across Clojure/JVM and ClojureCLR."
  [x]
  #?(:clj (Math/sqrt (double x))
     :cljr (System.Math/Sqrt (double x))))

(defn finite-num?
  "True when `x` is a finite real number."
  [x]
  (and (number? x)
       #?(:clj (Double/isFinite (double x))
          :cljr (System.Double/IsFinite (double x)))))

(defn parse-double-safe
  "Parse string or number `x` to a finite double, or nil on blank/malformed input."
  [x]
  (cond
    (finite-num? x) (double x)
    (string? x)
    (let [s (str/trim x)]
      (when (seq s)
        (try
          (let [d #?(:clj (Double/parseDouble s)
                     :cljr (System.Double/Parse s System.Globalization.CultureInfo/InvariantCulture))]
            (when (finite-num? d) (double d)))
          (catch #?(:clj Exception :cljr System.Exception) _ nil))))
    :else nil))

(defn round-long
  "Round half away from zero to a long."
  [x]
  (let [d (double x)]
    (if (neg? d)
      (- (long (+ (- d) 0.5)))
      (long (+ d 0.5)))))

(defn- pow10 [n]
  (loop [i (long n) acc 1]
    (if (<= i 0) acc (recur (dec i) (* acc 10)))))

(defn- pad-left-zeros [s width]
  (let [missing (- (long width) (count s))]
    (if (pos? missing)
      (str (apply str (repeat missing "0")) s)
      s)))

(defn format-fixed-pad
  "Deterministic fixed-decimal string with exact `decimals` (0..8) digits after the
  decimal point (preserving trailing zeros, e.g. `1.4500`)."
  [v decimals]
  (if-not (finite-num? v)
    ""
    (let [dec-n (long (max 0 (min 8 (long decimals))))
          scale (pow10 dec-n)
          scaled (round-long (* (double v) (double scale)))
          is-neg? (neg? scaled)
          mag (if is-neg? (- scaled) scaled)
          sign (if is-neg? "-" "")]
      (if (zero? dec-n)
        (str sign mag)
        (let [whole (quot mag scale)
              frac (rem mag scale)]
          (str sign whole "." (pad-left-zeros (str frac) dec-n)))))))

(defn format-signed-pct
  "Format percentage `pct` (e.g. `12.34` -> `\"+12.34%\"`, `-5.1` -> `\"-5.10%\"`)."
  [pct decimals]
  (if-not (finite-num? pct)
    "0.00%"
    (let [d (double pct)
          s (format-fixed-pad d decimals)]
      (if (and (pos? d) (not (str/starts-with? s "+")) (not (str/starts-with? s "-")))
        (str "+" s "%")
        (str s "%")))))

;; ---------------------------------------------------------------------------
;; Signal constants & display mapping

(def sig-low "低位")
(def sig-high "高位")
(def sig-wait "等待")

(defn signal->code
  "Convert Chinese signal value to ASCII chart/badge code (`\"LOW\"`, `\"HIGH\"`, `\"WAIT\"`)."
  [sig]
  (case (str sig)
    ("低位" "LOW") "LOW"
    ("高位" "HIGH") "HIGH"
    "WAIT"))

(defn signal->display
  "Bilingual regime badge text for KPI cards and tables."
  [sig]
  (case (signal->code sig)
    "LOW" "LOW / 低位"
    "HIGH" "HIGH / 高位"
    "WAIT / 等待"))

(defn signal->tone
  "Semantic theme tone for a signal (`:success` for LOW accumulation, `:danger` for HIGH,
  `:neutral` for WAIT)."
  [sig]
  (case (signal->code sig)
    "LOW" :success
    "HIGH" :danger
    :neutral))

;; ---------------------------------------------------------------------------
;; Strategy parameters

(def default-params
  {:w 20
   :ema_s 20
   :ema_l 60
   :q_low 0.20
   :q_high 0.80
   :vol_mult 1.2
   :m_confirm 4
   :hold_min 9})

(defn- clamp-int [v lo hi fallback]
  (let [n (or (some-> (parse-double-safe v) round-long) (long fallback))]
    (long (max (long lo) (min (long hi) n)))))

(defn- clamp-float [v lo hi fallback]
  (let [d (or (parse-double-safe v) (double fallback))]
    (double (max (double lo) (min (double hi) d)))))

(defn normalize-params
  "Normalize and clamp strategy parameters into valid bounds."
  [raw]
  (let [m (merge default-params (or raw {}))]
    {:w (clamp-int (:w m) 5 60 20)
     :ema_s (clamp-int (:ema_s m) 5 60 20)
     :ema_l (clamp-int (:ema_l m) 20 180 60)
     :q_low (clamp-float (:q_low m) 0.05 0.45 0.20)
     :q_high (clamp-float (:q_high m) 0.55 0.95 0.80)
     :vol_mult (clamp-float (:vol_mult m) 0.5 3.0 1.2)
     :m_confirm (clamp-int (:m_confirm m) 1 10 4)
     :hold_min (clamp-int (:hold_min m) 1 30 9)}))

;; ---------------------------------------------------------------------------
;; Core 8-step quantitative signal algorithm

(defn median-of
  "Sample median of a non-empty collection of numbers, or nil when empty."
  [xs]
  (let [sorted (vec (sort (map double xs)))
        m (count sorted)]
    (when (pos? m)
      (if (odd? m)
        (nth sorted (quot m 2))
        (* 0.5 (+ (nth sorted (dec (quot m 2)))
                  (nth sorted (quot m 2))))))))

(defn prepare-nav-rows
  "Deduplicate by `:date`, filter positive `:nav`, sort ascending by `:date`, and
  optionally append `[today_iso, estimate_nav]` when `append-estimate?` is true,
  `estimate-nav` is positive, and `last_date < today_iso`."
  ([rows] (prepare-nav-rows rows {}))
  ([rows {:keys [append_estimate estimate_nav today_iso]}]
   (let [by-date (reduce (fn [acc {:keys [date nav]}]
                           (let [d (some-> date str str/trim)
                                 v (parse-double-safe nav)]
                             (if (and (seq d) (= 10 (count d)) v (pos? v))
                               (assoc acc d v)
                               acc)))
                         {}
                         rows)
         sorted-dates (sort (keys by-date))
         base (mapv (fn [d] {:date d :nav (get by-date d)}) sorted-dates)
         est-v (parse-double-safe estimate_nav)
         t-iso (some-> today_iso str str/trim)]
     (if (and (boolean append_estimate)
              est-v (pos? est-v)
              (seq t-iso) (= 10 (count t-iso))
              (or (empty? base) (neg? (compare (:date (peek base)) t-iso))))
       (conj base {:date t-iso :nav est-v})
       base))))

(defn compute-signals
  "Run the exact 8-step quantitative signal pipeline over ascending `(date, nav)` rows.
  Returns `{:rows [12-col maps ...] :vol_med :vol_thresh :params}`."
  ([raw-rows] (compute-signals raw-rows {}))
  ([raw-rows raw-opts]
   (let [params (normalize-params raw-opts)
         {:keys [w ema_s ema_l q_low q_high vol_mult m_confirm hold_min]} params
         clean (prepare-nav-rows raw-rows raw-opts)
         n (count clean)]
     (if (zero? n)
       {:rows [] :vol_med 0.0 :vol_thresh 0.0 :params params}
       (let [dates (mapv :date clean)
             navs (mapv #(double (:nav %)) clean)
             ;; Step 1: simple daily return
             rets (into [nil]
                        (map (fn [i]
                               (- (/ (nth navs i) (nth navs (dec i))) 1.0)))
                        (range 1 n))
             ;; Step 2: cumW rolling W-day compounded return
             cum-w (mapv (fn [i]
                           (if (< i w)
                             nil
                             (loop [k (inc (- i w))
                                    prod 1.0]
                               (if (> k i)
                                 (- prod 1.0)
                                 (recur (inc k) (* prod (+ 1.0 (double (nth rets k)))))))))
                         (range n))
             ;; Step 3: expanding historical percentile p (zero future lookahead)
             p-vec (:out
                    (reduce (fn [{:keys [seen out]} cw]
                              (if (nil? cw)
                                {:seen seen :out (conj out nil)}
                                (let [cw-d (double cw)
                                      cnt (inc (reduce (fn [c x]
                                                         (if (<= (double x) cw-d) (inc c) c))
                                                       0
                                                       seen))
                                      tot (inc (count seen))]
                                  {:seen (conj seen cw-d)
                                   :out (conj out (/ (double cnt) (double tot)))})))
                            {:seen [] :out []}
                            cum-w))
             ;; Step 4: unadjusted EMAs (adjust = False)
             build-ema (fn [span]
                         (let [alpha (/ 2.0 (+ (double span) 1.0))
                               one-minus (- 1.0 alpha)]
                           (loop [i 1
                                  prev (nth navs 0)
                                  acc [prev]]
                             (if (>= i n)
                               acc
                               (let [cur (+ (* alpha (nth navs i)) (* one-minus prev))]
                                 (recur (inc i) cur (conj acc cur)))))))
             ema-s-vec (build-ema ema_s)
             ema-l-vec (build-ema ema_l)
             ;; Step 5: rolling W-day annualized sample volatility (ddof = 1)
             ann-factor (sqrt-d 252.0)
             vol-vec (mapv (fn [i]
                             (if (< i w)
                               nil
                               (let [win (subvec rets (inc (- i w)) (inc i))
                                     mean-w (/ (reduce + 0.0 win) (double w))
                                     ss (reduce (fn [acc r]
                                                  (let [d (- (double r) mean-w)]
                                                    (+ acc (* d d))))
                                                0.0
                                                win)
                                     var-w (if (> w 1) (/ ss (double (dec w))) 0.0)]
                                 (* (sqrt-d var-w) ann-factor))))
                           (range n))
             valid-vols (filterv some? vol-vec)
             vol-med (double (or (median-of valid-vols) 0.0))
             vol-thresh (* (double vol_mult) vol-med)
             ;; Step 6: raw_sig
             raw-sigs (mapv (fn [i]
                              (let [pi (nth p-vec i)
                                    vi (nth vol-vec i)
                                    es (nth ema-s-vec i)
                                    el (nth ema-l-vec i)]
                                (if (and (some? pi) (some? vi))
                                  (cond
                                    (and (<= (double pi) q_low)
                                         (> (double es) (double el))
                                         (<= (double vi) vol-thresh))
                                    sig-low

                                    (and (>= (double pi) q_high)
                                         (< (double es) (double el))
                                         (<= (double vi) vol-thresh))
                                    sig-high

                                    :else sig-wait)
                                  sig-wait)))
                            (range n))
             ;; Step 7: consecutive confirmation runs
             runs-and-sig (loop [i 0
                                 prev-lr 0
                                 prev-hr 0
                                 lrs []
                                 hrs []
                                 sigs []]
                            (if (>= i n)
                              {:low-runs lrs :high-runs hrs :signals sigs}
                              (let [rs (nth raw-sigs i)
                                    lr (if (= rs sig-low) (inc prev-lr) 0)
                                    hr (if (= rs sig-high) (inc prev-hr) 0)
                                    s (cond
                                        (>= lr m_confirm) sig-low
                                        (>= hr m_confirm) sig-high
                                        :else sig-wait)]
                                (recur (inc i) lr hr
                                       (conj lrs lr)
                                       (conj hrs hr)
                                       (conj sigs s)))))
             low-runs (:low-runs runs-and-sig)
             high-runs (:high-runs runs-and-sig)
             signals (:signals runs-and-sig)
             ;; Step 8: minimum holding period lock (exact reference loop)
             finals (let [s0 (nth signals 0)]
                      (loop [i 1
                             last-s s0
                             hold 1
                             acc [s0]]
                        (if (>= i n)
                          acc
                          (let [si (nth signals i)
                                [next-last next-hold candidate]
                                (if (not= si last-s)
                                  [si 1 si]
                                  [last-s (inc hold) last-s])
                                fi (if (< next-hold hold_min)
                                     (nth acc (dec i))
                                     candidate)]
                            (recur (inc i) next-last next-hold (conj acc fi))))))
             out-rows (mapv (fn [i]
                              {:date (nth dates i)
                               :nav (nth navs i)
                               :ret (nth rets i)
                               :cumW (nth cum-w i)
                               :p (nth p-vec i)
                               :ema_s (nth ema-s-vec i)
                               :ema_l (nth ema-l-vec i)
                               :vol (nth vol-vec i)
                               :raw_sig (nth raw-sigs i)
                               :low_run (nth low-runs i)
                               :high_run (nth high-runs i)
                               :signal_final (nth finals i)})
                            (range n))]
         {:rows out-rows
          :vol_med vol-med
          :vol_thresh vol-thresh
          :params params})))))

;; ---------------------------------------------------------------------------
;; Window slicing (strictly AFTER full-history indicator calculation) & KPIs

(defn slice-window
  "Slice full indicator `rows` strictly to `[zoom-start .. zoom-end]` (falling back to all
  rows if bounds are nil/blank or yield an empty slice so charts never crash on out-of-range
  manual dates)."
  [rows zoom-start zoom-end]
  (if (empty? rows)
    {:sliced [] :zoom-start "" :zoom-end ""}
    (let [full-start (:date (first rows))
          full-end (:date (peek rows))
          zs0 (let [s (str/trim (str (or zoom-start "")))]
                (if (seq s) s full-start))
          ze0 (let [s (str/trim (str (or zoom-end "")))]
                (if (seq s) s full-end))
          [zs ze] (if (<= (compare zs0 ze0) 0) [zs0 ze0] [ze0 zs0])
          matched (filterv (fn [{:keys [date]}]
                             (and (>= (compare date zs) 0)
                                  (<= (compare date ze) 0)))
                           rows)
          final-rows (if (seq matched) matched rows)]
      {:sliced final-rows
       :zoom-start (:date (first final-rows))
       :zoom-end (:date (peek final-rows))})))

(defn compute-window-metrics
  "Compute return %, max drawdown %, and confirmed signal day counts over `window-rows`."
  [window-rows]
  (let [m (count window-rows)]
    (if (zero? m)
      {:window_day_count 0
       :window_return_pct 0.0
       :max_drawdown_pct 0.0
       :low_signal_count 0
       :high_signal_count 0}
      (let [first-nav (double (:nav (first window-rows)))
            last-nav (double (:nav (peek window-rows)))
            win-ret (if (and (>= m 2) (pos? first-nav))
                      (* 100.0 (- (/ last-nav first-nav) 1.0))
                      0.0)
            max-dd (:max-dd
                    (reduce (fn [{:keys [peak max-dd]} {:keys [nav]}]
                              (let [v (double nav)
                                    pk (if (> v peak) v peak)
                                    dd (if (pos? pk) (* 100.0 (- (/ v pk) 1.0)) 0.0)]
                                {:peak pk :max-dd (if (< dd max-dd) dd max-dd)}))
                            {:peak first-nav :max-dd 0.0}
                            window-rows))
            low-cnt (reduce (fn [c r] (if (= sig-low (:signal_final r)) (inc c) c)) 0 window-rows)
            high-cnt (reduce (fn [c r] (if (= sig-high (:signal_final r)) (inc c) c)) 0 window-rows)]
        {:window_day_count m
         :window_return_pct win-ret
         :max_drawdown_pct max-dd
         :low_signal_count low-cnt
         :high_signal_count high-cnt}))))

(defn extract-signal-transitions
  "Extract confirmed regime entry events (`signal_final` entering `\"低位\"` or `\"高位\"`)
  across the full history, newest first (up to `limit` items)."
  ([rows] (extract-signal-transitions rows 14))
  ([rows limit]
   (let [n (count rows)
         events (loop [i 0
                       prev sig-wait
                       acc []]
                  (if (>= i n)
                    acc
                    (let [r (nth rows i)
                          cur (:signal_final r)]
                      (if (and (not= cur prev)
                               (or (= cur sig-low) (= cur sig-high)))
                        (recur (inc i) cur
                               (conj acc {:date (:date r)
                                          :nav (:nav r)
                                          :signal cur
                                          :signal_code (signal->code cur)
                                          :p (:p r)
                                          :vol (:vol r)}))
                        (recur (inc i) cur acc)))))]
     (vec (take limit (reverse events))))))

(defn analyze-series
  "Full `\"fund/analyze\"` summary result map + computed rows for `(date, nav)` series."
  [raw-rows {:keys [fund_code fund_name zoom_start zoom_end] :as opts}]
  (let [{:keys [rows vol_thresh params]} (compute-signals raw-rows opts)
        n (count rows)]
    (if (zero? n)
      {:fund_code (str (or fund_code ""))
       :fund_name (str (or fund_name fund_code ""))
       :row_count 0
       :full_start ""
       :full_end ""
       :zoom_start ""
       :zoom_end ""
       :window_day_count 0
       :latest_date ""
       :latest_nav 0.0
       :latest_signal sig-wait
       :vol_thresh 0.0
       :window_return_pct 0.0
       :max_drawdown_pct 0.0
       :low_signal_count 0
       :high_signal_count 0
       :recent_signals []
       :tail_rows []
       :params params}
      (let [full-start (:date (first rows))
            full-end (:date (peek rows))
            latest (peek rows)
            {:keys [sliced] :as win} (slice-window rows zoom_start zoom_end)
            metrics (compute-window-metrics sliced)
            recent-sigs (extract-signal-transitions rows 14)
            tail-n (min 25 (count sliced))
            tail-rows (subvec sliced (- (count sliced) tail-n))]
        (merge
         {:fund_code (str (or fund_code ""))
          :fund_name (str (or fund_name fund_code ""))
          :row_count n
          :full_start full-start
          :full_end full-end
          :zoom_start (:zoom-start win)
          :zoom_end (:zoom-end win)
          :latest_date (:date latest)
          :latest_nav (:nav latest)
          :latest_signal (:signal_final latest)
          :vol_thresh vol_thresh
          :recent_signals recent-sigs
          :tail_rows tail-rows
          :params params}
         metrics)))))

(defn offset-iso-date
  "Shift ISO date `\"YYYY-MM-DD\"` by `delta-days` (positive or negative) using
  `cloview.core.plot/iso-date->days` and `days->iso-date`."
  [iso-str delta-days]
  (when-some [d (cplot/iso-date->days iso-str)]
    (cplot/days->iso-date (+ (long d) (long delta-days)))))
