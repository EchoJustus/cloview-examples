(ns fund.crawler
  "Portable wire-format parsers for domestic (CN) and international (Global) fund/ETF
  crawlers, incremental CSV `next-date-from-csv`, and 2-column / 12-column CSV import &
  export codecs (shared across Clojure/JVM and ClojureCLR)."
  (:require [clojure.string :as str]
            [cloview.core.plot :as cplot]
            [cloview.core.text :as text]
            [cloview.fx.codec :as codec]
            [fund.quant :as quant]))

;; ---------------------------------------------------------------------------
;; Date normalization & epoch time conversion helpers

(defn- floor-div-long [a b]
  (let [a (long a)
        b (long b)
        r (mod a b)]
    (quot (- a r) b)))

(defn- pad2 [s]
  (if (= 1 (count s)) (str "0" s) s))

(defn detect-date-token
  "Inspect raw date string `raw` (e.g. `\"2026-06-30\"`, `\"2026/06/30\"`,
  `\"2026-08-31 14:55\"`), returning `{:iso \"YYYY-MM-DD\" :sep \"-\"|\"/\"}` when valid,
  else nil."
  [raw]
  (when (string? raw)
    (let [s (str/trim raw)]
      (when-some [[_ y sep1 m sep2 d]
                  (re-find #"^(\d{4})([-/.])(\d{1,2})([-/.])(\d{1,2})(?:\b|\s|T|$)" s)]
        (when (= sep1 sep2)
          (let [iso (str y "-" (pad2 m) "-" (pad2 d))]
            (when (some? (cplot/iso-date->days iso))
              {:iso iso
               :sep (if (= "/" sep1) "/" "-")})))))))

(defn normalize-date-str
  "Normalize `YYYY-MM-DD` or `YYYY/MM/DD` (or timestamp prefix) to `\"YYYY-MM-DD\"`, or nil."
  [raw]
  (:iso (detect-date-token raw)))

(defn epoch-ms-beijing->iso-date
  "Convert epoch milliseconds `ms` to Beijing trading date (`UTC+8`, `+28800000` ms)."
  [ms]
  (let [shifted (+ (long ms) 28800000)
        days (floor-div-long shifted 86400000)]
    (cplot/days->iso-date days)))

(defn epoch-sec-with-offset->iso-date
  "Convert epoch seconds `sec` shifted by exchange `gmtoffset` (seconds) to `\"YYYY-MM-DD\"`."
  [sec gmtoffset]
  (let [shifted (+ (long sec) (long (or gmtoffset 0)))
        days (floor-div-long shifted 86400)]
    (cplot/days->iso-date days)))

(defn cn-fund-code?
  "True when `code` is a 6-digit domestic CN mutual fund or exchange ETF code."
  [code]
  (boolean (and (string? code) (re-matches #"^\d{6}$" (str/trim code)))))

(defn stooq-symbol
  "Convert a global ticker into Stooq's market-suffixed query symbol
  (e.g. `\"SPY\"` -> `\"spy.us\"`, `\"VFIAX\"` -> `\"vfiax.us\"`, `\"VWRA.L\"` -> `\"vwra.uk\"`,
  `\"2800.HK\"` -> `\"2800.hk\"`)."
  [symbol-str]
  (let [s (text/ascii-lower (str/trim (str symbol-str)))]
    (cond
      (str/ends-with? s ".l") (str (subs s 0 (- (count s) 2)) ".uk")
      (str/includes? s ".") s
      :else (str s ".us"))))

;; ---------------------------------------------------------------------------
;; Row deduplication, flexible CSV import, next-date-from-csv & CSV export

(defn merge-nav-rows
  "Merge one or more sequences of `{:date :nav}` maps: normalizes dates to `\"YYYY-MM-DD\"`,
  keeps positive finite `:nav`, deduplicates by date (later entry wins), and sorts ascending."
  [& row-seqs]
  (let [by-date (reduce (fn [acc {:keys [date nav]}]
                          (let [iso (normalize-date-str (str (or date "")))
                                v (quant/parse-double-safe nav)]
                            (if (and iso v (pos? v))
                              (assoc acc iso v)
                              acc)))
                        {}
                        (apply concat row-seqs))]
    (mapv (fn [d] {:date d :nav (get by-date d)})
          (sort (keys by-date)))))

(defn- find-col-idx [headers candidates]
  (let [norm-headers (mapv #(text/ascii-lower (str/trim (str %))) headers)
        cand-set (set candidates)]
    (first (keep-indexed (fn [idx h] (when (contains? cand-set h) idx)) norm-headers))))

(defn- extract-csv-dated-entries
  "Internal helper extracting `{:iso :sep :nav}` records from flexible CSV text."
  [csv-text]
  (let [raw-rows (try (codec/read-csv (str (or csv-text "")))
                      (catch #?(:clj Exception :cljr System.Exception) _ []))]
    (if (empty? raw-rows)
      []
      (let [first-row (first raw-rows)
            first-tok (detect-date-token (first first-row))
            header? (nil? first-tok)
            date-idx (if header?
                       (or (find-col-idx first-row ["date" "fsrq" "jzrq" "nav_date" "trading_date"]) 0)
                       0)
            nav-idx (if header?
                      (or (find-col-idx first-row ["nav" "dwjz" "close" "adj close" "adj_close" "unit_nav" "value"]) 1)
                      1)
            data-rows (if header? (rest raw-rows) raw-rows)]
        (into []
              (keep (fn [r]
                      (when (and (< date-idx (count r)) (< nav-idx (count r)))
                        (let [dt (detect-date-token (nth r date-idx))
                              nv (quant/parse-double-safe (nth r nav-idx))]
                          (when (and dt nv (pos? nv))
                            {:iso (:iso dt)
                             :sep (:sep dt)
                             :nav nv})))))
              data-rows)))))

(defn parse-flexible-nav-csv
  "Parse external CSV text (`date,nav`, `FSRQ,DWJZ`, `Date,Close`, `Date,Open,High,Low,Close,Volume`,
  or headerless 2-column rows) accepting `YYYY-MM-DD` and `YYYY/MM/DD`, returning ascending
  deduplicated `[{:date \"YYYY-MM-DD\" :nav <double>} ...]`."
  [csv-text]
  (let [entries (extract-csv-dated-entries csv-text)]
    (merge-nav-rows (map (fn [{:keys [iso nav]}] {:date iso :nav nav}) entries))))

(defn next-date-from-csv
  "Compute the next calendar date (`max_date + 1 day`) from `csv-text` for incremental
  syncing, preserving the CSV's date separator style (`\"yyyy/MM/dd\"` vs `\"yyyy-MM-dd\"`).
  Returns nil when `csv-text` has no valid dated rows."
  [csv-text]
  (let [entries (extract-csv-dated-entries csv-text)]
    (when (seq entries)
      (let [latest (reduce (fn [best cur]
                             (if (>= (compare (:iso cur) (:iso best)) 0) cur best))
                           (first entries)
                           (rest entries))
            next-iso (quant/offset-iso-date (:iso latest) 1)]
        (when next-iso
          (if (= "/" (:sep latest))
            (str/replace next-iso "-" "/")
            next-iso))))))

(defn- fmt-csv-num [v decimals]
  (if (quant/finite-num? v)
    (quant/format-fixed-pad v decimals)
    ""))

(defn format-nav-csv
  "Serialize `(date, nav)` rows to canonical 2-column UTF-8 CSV text (`date,nav`)."
  ([rows] (format-nav-csv rows 4))
  ([rows decimals]
   (let [clean (merge-nav-rows rows)
         lines (into ["date,nav"]
                     (map (fn [{:keys [date nav]}]
                            (str date "," (fmt-csv-num nav decimals))))
                     clean)]
     (str (str/join "\n" lines) "\n"))))

(def signals-csv-header
  "date,nav,ret,cumW,p,ema_s,ema_l,vol,raw_sig,low_run,high_run,signal_final")

(defn format-signals-csv
  "Serialize 12-column quantitative signal rows to UTF-8 CSV text matching the reference
  schema (`date,nav,ret,cumW,p,ema_s,ema_l,vol,raw_sig,low_run,high_run,signal_final`)."
  [signal-rows]
  (let [lines (into [signals-csv-header]
                    (map (fn [r]
                           (str (:date r) ","
                                (fmt-csv-num (:nav r) 4) ","
                                (fmt-csv-num (:ret r) 6) ","
                                (fmt-csv-num (:cumW r) 6) ","
                                (fmt-csv-num (:p r) 6) ","
                                (fmt-csv-num (:ema_s r) 6) ","
                                (fmt-csv-num (:ema_l r) 6) ","
                                (fmt-csv-num (:vol r) 6) ","
                                (or (:raw_sig r) quant/sig-wait) ","
                                (long (or (:low_run r) 0)) ","
                                (long (or (:high_run r) 0)) ","
                                (or (:signal_final r) quant/sig-wait))))
                    signal-rows)]
    (str (str/join "\n" lines) "\n")))

(defn parse-signals-csv
  "Parse a 12-column signals CSV back into a vector of maps for round-trip verification."
  [csv-text]
  (let [rows (codec/read-csv (str (or csv-text "")))]
    (if (<= (count rows) 1)
      []
      (mapv (fn [cols]
              (let [g (fn [idx] (when (< idx (count cols)) (nth cols idx)))]
                {:date (normalize-date-str (g 0))
                 :nav (quant/parse-double-safe (g 1))
                 :ret (quant/parse-double-safe (g 2))
                 :cumW (quant/parse-double-safe (g 3))
                 :p (quant/parse-double-safe (g 4))
                 :ema_s (quant/parse-double-safe (g 5))
                 :ema_l (quant/parse-double-safe (g 6))
                 :vol (quant/parse-double-safe (g 7))
                 :raw_sig (or (not-empty (str/trim (str (g 8)))) quant/sig-wait)
                 :low_run (long (or (some-> (quant/parse-double-safe (g 9)) quant/round-long) 0))
                 :high_run (long (or (some-> (quant/parse-double-safe (g 10)) quant/round-long) 0))
                 :signal_final (or (not-empty (str/trim (str (g 11)))) quant/sig-wait)}))
            (rest rows)))))

;; ---------------------------------------------------------------------------
;; Multi-source crawler wire-format parsers (CN & Global)

(defn- strip-jsonp-wrapper [raw]
  (let [s (str/trim (str (or raw "")))]
    (if-some [[_ inner] (re-matches #"^[A-Za-z0-9_$.]+\s*\(\s*([\s\S]*)\s*\)\s*;?\s*$" s)]
      (str/trim inner)
      s)))

(defn parse-eastmoney-lsjz
  "Parse Eastmoney `f10/lsjz` JSONP (`undefined({...})`) or JSON response into
  `{:rows [{:date :nav} ...] :total-count <long>}`."
  [raw-text]
  (let [json-str (strip-jsonp-wrapper raw-text)]
    (if (str/blank? json-str)
      {:rows [] :total-count 0}
      (try
        (let [doc (codec/read-json json-str {:keywordize? true})
              lsjz (get-in doc [:Data :LSJZList] [])
              tot (long (or (:TotalCount doc) (count lsjz) 0))
              rows (merge-nav-rows
                    (keep (fn [item]
                            (let [d (normalize-date-str (str (or (:FSRQ item) "")))
                                  v (quant/parse-double-safe (:DWJZ item))]
                              (when (and d v (pos? v))
                                {:date d :nav v})))
                          lsjz))]
          {:rows rows
           :total-count tot})
        (catch #?(:clj Exception :cljr System.Exception) _
          {:rows [] :total-count 0})))))

(defn parse-eastmoney-pingzhongdata
  "Parse Eastmoney `pingzhongdata/{code}.js` payload: extracts `fS_name` and
  `Data_netWorthTrend` (`[{\"x\": <epoch_ms>, \"y\": <nav>}, ...]`), converting `x` ms to
  UTC+8 Beijing trading date `\"YYYY-MM-DD\"`."
  [js-text]
  (let [s (str (or js-text ""))
        fund-name (some-> (second (re-find #"fS_name\s*=\s*\"([^\"]*)\"" s)) str/trim not-empty)
        arr-json (second (re-find #"Data_netWorthTrend\s*=\s*(\[[\s\S]*?\])\s*;" s))]
    (if (str/blank? arr-json)
      {:name fund-name :rows []}
      (try
        (let [items (codec/read-json arr-json {:keywordize? true})
              rows (merge-nav-rows
                    (keep (fn [it]
                            (let [x (:x it)
                                  y (quant/parse-double-safe (:y it))]
                              (when (and (number? x) y (pos? y))
                                {:date (epoch-ms-beijing->iso-date (long x))
                                 :nav y})))
                          items))]
          {:name fund-name
           :rows rows})
        (catch #?(:clj Exception :cljr System.Exception) _
          {:name fund-name :rows []})))))

(defn parse-dayfund-pipe
  "Parse DayFund pipe-delimited response (`date|dwjz|ljjz|...`) into `{:rows [...]}`."
  [raw-text]
  (let [lines (str/split-lines (str (or raw-text "")))
        rows (merge-nav-rows
              (keep (fn [line]
                      (let [trimmed (str/trim line)]
                        (when (and (seq trimmed) (str/includes? trimmed "|"))
                          (let [parts (str/split trimmed #"\|")
                                d (when (seq parts) (normalize-date-str (first parts)))
                                v (when (>= (count parts) 2)
                                    (quant/parse-double-safe (second parts)))]
                            (when (and d v (pos? v))
                              {:date d :nav v})))))
                    lines))]
    {:rows rows}))

(defn parse-tiantian-fundgz
  "Parse Tiantian `1234567` intraday estimate `jsonpgz({...});`.
  Gracefully returns `nil` on HTML 404 pages, empty `jsonpgz();`, or invalid `gsz`."
  [raw-text]
  (let [s (str/trim (str (or raw-text "")))]
    (when-some [[_ json-body] (re-matches #"^jsonpgz\(\s*(\{[\s\S]*\})\s*\);?$" s)]
      (try
        (let [obj (codec/read-json json-body {:keywordize? true})
              gsz (quant/parse-double-safe (:gsz obj))
              gztime (some-> (:gztime obj) str str/trim not-empty)
              gzdate (normalize-date-str (or gztime (:jzrq obj) ""))]
          (when (and gsz (pos? gsz) gzdate)
            {:code (some-> (:fundcode obj) str str/trim)
             :name (some-> (:name obj) str str/trim not-empty)
             :gsz gsz
             :gztime (or gztime gzdate)
             :gzdate gzdate}))
        (catch #?(:clj Exception :cljr System.Exception) _ nil)))))

(defn parse-yahoo-chart
  "Parse Yahoo Finance v8 Chart API JSON (`chart.result[0]`): extracts `meta.longName` /
  `meta.shortName`, `meta.currency`, `meta.instrumentType`, `meta.gmtoffset`, and pairs
  `timestamp[]` (converted in exchange `gmtoffset`) with `indicators.quote[0].close[]`
  (or `indicators.adjclose[0].adjclose[]` when `:use-adjclose?` is true)."
  ([json-text] (parse-yahoo-chart json-text {}))
  ([json-text {:keys [use-adjclose?]}]
   (try
     (let [doc (codec/read-json (str (or json-text "")) {:keywordize? true})
           res (first (get-in doc [:chart :result]))]
       (if-not (map? res)
         {:name nil :currency nil :instrument-type nil :rows []}
         (let [meta-m (or (:meta res) {})
               sym (some-> (:symbol meta-m) str str/trim not-empty)
               nm (or (some-> (:longName meta-m) str str/trim not-empty)
                      (some-> (:shortName meta-m) str str/trim not-empty)
                      sym)
               gmt (long (or (:gmtoffset meta-m) 0))
               ts-vec (vec (or (:timestamp res) []))
               adj-closes (get-in res [:indicators :adjclose 0 :adjclose])
               raw-closes (get-in res [:indicators :quote 0 :close])
               closes (vec (or (if (and use-adjclose? (sequential? adj-closes))
                                 adj-closes
                                 raw-closes)
                               []))
               m (min (count ts-vec) (count closes))
               rows (merge-nav-rows
                     (keep (fn [i]
                             (let [ts (nth ts-vec i)
                                   cl (quant/parse-double-safe (nth closes i))]
                               (when (and (number? ts) cl (pos? cl))
                                 {:date (epoch-sec-with-offset->iso-date (long ts) gmt)
                                  :nav cl})))
                           (range m)))]
           {:name nm
            :symbol sym
            :currency (some-> (:currency meta-m) str str/trim not-empty)
            :instrument-type (some-> (:instrumentType meta-m) str str/trim not-empty)
            :rows rows})))
     (catch #?(:clj Exception :cljr System.Exception) _
       {:name nil :currency nil :instrument-type nil :rows []}))))

(defn parse-stooq-csv
  "Parse Stooq historical daily CSV (`Date,Open,High,Low,Close,Volume`) into `{:rows [...]}`."
  [csv-text]
  (let [s (str/trim (str (or csv-text "")))]
    (if (or (str/blank? s) (str/starts-with? (text/ascii-lower s) "no data"))
      {:rows []}
      {:rows (parse-flexible-nav-csv s)})))
