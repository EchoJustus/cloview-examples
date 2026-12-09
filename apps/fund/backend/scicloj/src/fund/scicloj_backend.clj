(ns fund.scicloj-backend
  "Mode B Scicloj quantitative signal, live fund crawler, and multi-chart visualization
  worker speaking protocol \"cloview-bridge/1\" over UTF-8 stdin/stdout.

  Implements:
    - \"fund/analyze\"    8-step zero-lookahead signal pipeline + [zoom_start..zoom_end] KPIs
    - \"fund/fetch\"      live CN (Eastmoney lsjz/pingzhongdata, DayFund, 1234567 fundgz) &
                        Global (Yahoo Finance v8 query1/query2, Stooq) HTTP crawlers
    - \"fund/import-csv\" flexible external CSV import + watchlist registration
    - \"fund/export-csv\" 2-col NAV and 12-col signal table UTF-8 CSV export
    - \"plot/render\"     \"fund_nav\", \"fund_pct\", \"fund_vol\" 2x Java2D PNGs + aligned
                        [left=68, right=width-20] epoch-day date coordmaps
    - \"widget/render\"   \"fund_3panel\" Scicloj Kindly 3-row shared-X interactive HTML widget
                        with unified vertical spike crosshair & bidirectional zoom sync"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloview.core.plot :as cplot]
            [cloview.core.text :as text]
            [cloview.fx.codec :as codec]
            [fund.crawler :as crawler]
            [fund.quant :as quant]
            [scicloj.kindly.v4.kind :as kind])
  (:import [java.awt BasicStroke Color Font FontMetrics Graphics2D RenderingHints]
           [java.awt.geom Ellipse2D$Double Line2D$Double Path2D$Double Rectangle2D$Double]
           [java.awt.image BufferedImage]
           [java.io BufferedReader BufferedWriter File InputStreamReader OutputStreamWriter]
           [java.lang ProcessHandle]
           [java.net URI URLEncoder]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files StandardCopyOption CopyOption]
           [java.time Duration LocalDate ZoneOffset]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(def protocol-version "cloview-bridge/1")
(def server-version "0.1.0")
(def plot-names ["fund_nav" "fund_pct" "fund_vol"])
(def widget-names ["fund_3panel"])

(def default-watchlist
  [{:code "110011" :name "110011 · CN Quality Growth Hybrid"}
   {:code "510300" :name "510300 · CSI 300 Index ETF"}
   {:code "VFIAX"  :name "VFIAX · Vanguard 500 Index Admiral (USD)"}])

;; ---------------------------------------------------------------------------
;; Workspace seeding, watchlist persistence & signal cache

(defn- app-dir ^File []
  (let [env (System/getenv "CLOVIEW_FUND_APP_DIR")
        cwd (System/getProperty "user.dir")
        cands (cond-> []
                (seq env) (conj (io/file env))
                true (conj (io/file cwd)
                           (io/file cwd "../..")
                           (io/file cwd "apps/fund")))]
    (or (some (fn [^File d]
                (when (.isDirectory (io/file d "data"))
                  (.getCanonicalFile d)))
              cands)
        (.getCanonicalFile (io/file cwd)))))

(defn- default-workspace-dir ^File []
  (let [raw (or (not-empty (System/getenv "CLOVIEW_FUND_WORKSPACE_DIR"))
                (str (System/getProperty "user.home") "/.cloview-fund/funds"))
        d (io/file raw)]
    (.mkdirs d)
    (.getCanonicalFile d)))

(defn- out-dir ^File []
  (let [raw (or (not-empty (System/getenv "CLOVIEW_FUND_OUT_DIR"))
                (str (System/getProperty "java.io.tmpdir") "/cloview-fund-scicloj"))
        d (io/file raw)]
    (.mkdirs d)
    (.getCanonicalFile d)))

(defn- forward-slashes ^String [^File f]
  (str/replace (.getAbsolutePath f) "\\" "/"))

(defn- ensure-workspace-seeded! ^File [ws-override]
  (let [ws (if (and (string? ws-override) (not (str/blank? ws-override)))
             (doto (io/file ws-override) (.mkdirs))
             (default-workspace-dir))
        data-dir (io/file (app-dir) "data")
        wl-file (io/file ws "watchlist.json")]
    (doseq [{:keys [code]} default-watchlist]
      (let [src (io/file data-dir (str code ".csv"))
            dst (io/file ws (str code ".csv"))]
        (when (and (.isFile src) (not (.isFile dst)))
          (Files/copy (.toPath src) (.toPath dst)
                      ^"[Ljava.nio.file.CopyOption;"
                      (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING])))))
    (when-not (.isFile wl-file)
      (spit wl-file (codec/write-json default-watchlist) :encoding "UTF-8"))
    (.getCanonicalFile ws)))

(defn- read-watchlist [^File ws]
  (let [wl-file (io/file ws "watchlist.json")
        stored (when (.isFile wl-file)
                 (try (codec/read-json (slurp wl-file :encoding "UTF-8") {:keywordize? true})
                      (catch Throwable _ nil)))
        base (if (and (sequential? stored) (seq stored))
               (vec stored)
               default-watchlist)
        known (into #{} (map :code) base)
        extra (for [^File f (sort-by #(.getName ^File %) (.listFiles ws))
                    :let [nm (.getName f)]
                    :when (and (.isFile f) (str/ends-with? (text/ascii-lower nm) ".csv"))
                    :let [code (subs nm 0 (- (count nm) 4))]
                    :when (and (seq code) (not (contains? known code)))]
                {:code code :name code})]
    (into base extra)))

(defn- upsert-watchlist! [^File ws code fund-name]
  (let [cur (read-watchlist ws)
        c (str/trim (str code))
        nm (let [s (str/trim (str (or fund-name "")))]
             (if (seq s)
               (if (str/starts-with? s c) s (str c " · " s))
               c))
        exists? (some #(= c (:code %)) cur)
        updated (if exists?
                  (mapv (fn [item]
                          (if (= c (:code item))
                            {:code c :name (if (and (seq fund-name) (not= fund-name c)) nm (:name item))}
                            item))
                        cur)
                  (conj cur {:code c :name nm}))]
    (spit (io/file ws "watchlist.json") (codec/write-json updated) :encoding "UTF-8")
    updated))

(defn- resolve-fund-name [^File ws code explicit-name]
  (let [s (str/trim (str (or explicit-name "")))]
    (if (seq s)
      s
      (or (some (fn [item] (when (= (str code) (:code item)) (:name item)))
                (read-watchlist ws))
          (str code)))))

(defn- resolve-csv-file ^File [params]
  (let [explicit (:csv_path params)]
    (if (and (string? explicit) (not (str/blank? explicit)) (.isFile (io/file explicit)))
      (.getCanonicalFile (io/file explicit))
      (let [ws (ensure-workspace-seeded! (:workspace_dir params))
            code (let [c (str/trim (str (or (:fund_code params) (:code params) "110011")))]
                   (if (seq c) c "110011"))]
        (io/file ws (str code ".csv"))))))

(def ^:private signal-cache (atom {}))

(defn- today-iso-str []
  (str (LocalDate/now ZoneOffset/UTC)))

(defn- load-and-compute-signals [params]
  (let [^File f (resolve-csv-file params)]
    (when-not (.isFile f)
      (throw (ex-info (str "Fund CSV not found: " (forward-slashes f)) {:code -32004})))
    (let [mtime (.lastModified f)
          norm-p (quant/normalize-params params)
          est? (boolean (:append_estimate params))
          est-v (quant/parse-double-safe (:estimate_nav params))
          t-iso (or (not-empty (str/trim (str (or (:today_iso params) ""))))
                    (today-iso-str))
          cache-key [(forward-slashes f) mtime norm-p est? est-v t-iso]]
      (if-some [hit (get @signal-cache cache-key)]
        hit
        (let [raw-rows (crawler/parse-flexible-nav-csv (slurp f :encoding "UTF-8"))
              computed (quant/compute-signals raw-rows (assoc params :today_iso t-iso))
              entry (assoc computed :csv-file f :raw-rows raw-rows :today-iso t-iso)]
          (when (> (count @signal-cache) 16)
            (reset! signal-cache {}))
          (swap! signal-cache assoc cache-key entry)
          entry)))))

;; ---------------------------------------------------------------------------
;; Live HTTP Crawlers (CN Eastmoney, DayFund, 1234567 fundgz; Global Yahoo v8, Stooq)

(def ^:private http-client
  (delay
    (-> (HttpClient/newBuilder)
        (.connectTimeout (Duration/ofSeconds 8))
        (.followRedirects HttpClient$Redirect/NORMAL)
        (.build))))

(def ^:private browser-ua
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")

(defn- http-get-str ^String [^String url headers]
  (let [b (-> (HttpRequest/newBuilder (URI/create url))
              (.timeout (Duration/ofSeconds 8))
              (.header "User-Agent" browser-ua)
              (.GET))]
    (doseq [[k v] headers]
      (.header b (str k) (str v)))
    (let [resp (.send ^HttpClient @http-client (.build b)
                      (HttpResponse$BodyHandlers/ofString StandardCharsets/UTF_8))
          code (.statusCode resp)]
      (if (<= 200 code 299)
        (.body resp)
        (throw (ex-info (str "HTTP " code " from " url) {:status code :url url}))))))

(defn- url-enc ^String [s]
  (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(defn- filter-date-range [rows start-iso end-iso]
  (filterv (fn [{:keys [date]}]
             (and (or (str/blank? start-iso) (>= (compare date start-iso) 0))
                  (or (str/blank? end-iso) (<= (compare date end-iso) 0))))
           rows))

(defn- fetch-eastmoney-pingzhong [code start-iso end-iso]
  (let [url (str "https://fund.eastmoney.com/pingzhongdata/" (url-enc code) ".js?v=" (System/currentTimeMillis))
        body (http-get-str url {"Referer" "https://fund.eastmoney.com/"})
        {:keys [name rows]} (crawler/parse-eastmoney-pingzhongdata body)
        filtered (filter-date-range rows start-iso end-iso)]
    (when (seq filtered)
      {:name name
       :rows filtered
       :source "cn-eastmoney-pingzhongdata"})))

(defn- fetch-eastmoney-lsjz [code start-iso end-iso]
  (let [s-arg (or start-iso "")
        e-arg (or end-iso "")
        fetch-page (fn [page]
                     (let [ms (System/currentTimeMillis)
                           url (str "https://api.fund.eastmoney.com/f10/lsjz?callback=undefined"
                                    "&fundCode=" (url-enc code)
                                    "&pageIndex=" page
                                    "&pageSize=200"
                                    "&startDate=" (url-enc s-arg)
                                    "&endDate=" (url-enc e-arg)
                                    "&_=" ms)
                           headers {"Referer" "https://fundf10.eastmoney.com/"
                                    "Cookie" (str "st_asi=delete; nid_create_time=" ms "; gvi_create_time=" ms)}
                           body (http-get-str url headers)]
                       (crawler/parse-eastmoney-lsjz body)))
        first-p (fetch-page 1)
        tot (:total-count first-p)
        all-rows (loop [page 2
                        acc (:rows first-p)]
                   (if (or (<= tot (* (dec page) 200)) (> page 40))
                     acc
                     (let [nxt (fetch-page page)]
                       (if (empty? (:rows nxt))
                         acc
                         (recur (inc page) (crawler/merge-nav-rows acc (:rows nxt)))))))]
    (when (seq all-rows)
      {:name nil
       :rows (filter-date-range all-rows start-iso end-iso)
       :source "cn-eastmoney-lsjz"})))

(defn- fetch-dayfund [code start-iso end-iso]
  (let [url (str "https://m.dayfund.cn/ajs/ajaxdata.shtml?showtype=getfundvalue&fundcode=" (url-enc code))
        body (http-get-str url {"Referer" "https://m.dayfund.cn/"})
        {:keys [rows]} (crawler/parse-dayfund-pipe body)
        filtered (filter-date-range rows start-iso end-iso)]
    (when (seq filtered)
      {:name nil
       :rows filtered
       :source "cn-dayfund"})))

(defn- fetch-tiantian-intraday [code]
  (try
    (let [url (str "https://fundgz.1234567.com.cn/js/" (url-enc code) ".js?rt=" (System/currentTimeMillis))
          body (http-get-str url {"Referer" "https://fund.eastmoney.com/"})]
      (crawler/parse-tiantian-fundgz body))
    (catch Throwable _ nil)))

(defn- iso->epoch-sec [iso-str fallback-sec]
  (if-some [days (cplot/iso-date->days iso-str)]
    (* (long days) 86400)
    (long fallback-sec)))

(defn- fetch-yahoo-v8 [code start-iso end-iso]
  (let [now-sec (quot (System/currentTimeMillis) 1000)
        p1 (if (seq start-iso)
             (- (iso->epoch-sec start-iso (- now-sec (* 1000 86400))) 86400)
             (- now-sec (* 1100 86400)))
        p2 (if (seq end-iso)
             (+ (iso->epoch-sec end-iso now-sec) 86400)
             (+ now-sec 86400))
        try-host (fn [host]
                   (let [url (str "https://" host "/v8/finance/chart/" (url-enc code)
                                  "?period1=" p1 "&period2=" p2 "&interval=1d")
                         body (http-get-str url {"Accept" "application/json"})
                         parsed (crawler/parse-yahoo-chart body)]
                     (when (seq (:rows parsed))
                       {:name (:name parsed)
                        :rows (filter-date-range (:rows parsed) start-iso end-iso)
                        :source (str "global-yahoo (" host ")")})))
        res (or (try (try-host "query1.finance.yahoo.com") (catch Throwable _ nil))
                (try-host "query2.finance.yahoo.com"))]
    (when (and res (seq (:rows res)))
      res)))

(defn- fetch-stooq [code start-iso end-iso]
  (let [sym (crawler/stooq-symbol code)
        d1 (str/replace (or (not-empty start-iso) "2023-01-01") "-" "")
        d2 (str/replace (or (not-empty end-iso) (today-iso-str)) "-" "")
        url (str "https://stooq.com/q/d/l/?s=" (url-enc sym) "&d1=" d1 "&d2=" d2 "&i=d")
        body (http-get-str url {})
        {:keys [rows]} (crawler/parse-stooq-csv body)
        filtered (filter-date-range rows start-iso end-iso)]
    (when (seq filtered)
      {:name code
       :rows filtered
       :source "global-stooq"})))

(defn- crawl-fund! [code source start-iso end-iso incremental?]
  (let [src (text/ascii-lower (str/trim (str (or source "auto"))))
        cn? (crawler/cn-fund-code? code)
        attempts
        (case src
          "cn-eastmoney"
          (if incremental?
            [#(fetch-eastmoney-lsjz code start-iso end-iso)
             #(fetch-eastmoney-pingzhong code start-iso end-iso)]
            [#(fetch-eastmoney-pingzhong code start-iso end-iso)
             #(fetch-eastmoney-lsjz code start-iso end-iso)])

          "cn-dayfund"
          [#(fetch-dayfund code start-iso end-iso)
           #(fetch-eastmoney-lsjz code start-iso end-iso)
           #(fetch-eastmoney-pingzhong code start-iso end-iso)]

          "global-yahoo"
          [#(fetch-yahoo-v8 code start-iso end-iso)]

          "global-stooq"
          [#(fetch-stooq code start-iso end-iso)
           #(fetch-yahoo-v8 code start-iso end-iso)]

          ;; "auto"
          (if cn?
            (if incremental?
              [#(fetch-eastmoney-lsjz code start-iso end-iso)
               #(fetch-eastmoney-pingzhong code start-iso end-iso)
               #(fetch-dayfund code start-iso end-iso)]
              [#(fetch-eastmoney-pingzhong code start-iso end-iso)
               #(fetch-eastmoney-lsjz code start-iso end-iso)
               #(fetch-dayfund code start-iso end-iso)])
            [#(fetch-yahoo-v8 code start-iso end-iso)
             #(fetch-stooq code start-iso end-iso)]))
        errors (atom [])]
    (or (some (fn [f]
                (try (f)
                     (catch Throwable e
                       (swap! errors conj (or (.getMessage e) (str e)))
                       nil)))
              attempts)
        (throw (ex-info (str "All live data sources failed for '" code "': "
                             (str/join "; " @errors))
                        {:code -32010 :fund code :errors @errors})))))

;; ---------------------------------------------------------------------------
;; File management & colour/axis helpers for Tier 1 & Tier 2 charts

(def ^:private counter (atom 0))
(def ^:private recent-files (atom {}))

(defn- current-pid ^long []
  (try (.pid (ProcessHandle/current))
       (catch Throwable _ 0)))

(defn- sanitize-stem [tag fallback]
  (let [base (str/replace (str (or (not-empty (str tag)) fallback)) #"-[0-9]+$" "")]
    (str/replace base #"[^A-Za-z0-9_-]" "_")))

(defn- forget-old-files! [stem ^String path]
  (swap! recent-files update stem
         (fn [xs]
           (let [v (conj (vec xs) path)]
             (if (> (count v) 2)
               (do (doseq [^String old (subvec v 0 (- (count v) 2))]
                     (try (.delete (io/file old)) (catch Throwable _ nil)))
                   (subvec v (- (count v) 2)))
               v)))))

(defn- parse-hex-color
  (^Color [hex] (parse-hex-color hex 255))
  (^Color [hex alpha]
   (let [s (str/replace (str (or hex "#0969DA")) #"^#" "")
         full (if (= 3 (count s))
                (apply str (mapcat (fn [ch] [ch ch]) s))
                (if (= 6 (count s)) s "0969DA"))
         r (Integer/parseInt (subs full 0 2) 16)
         g (Integer/parseInt (subs full 2 4) 16)
         b (Integer/parseInt (subs full 4 6) 16)]
     (Color. (int r) (int g) (int b) (int (max 0 (min 255 alpha)))))))

(defn- opt-hex [options k fallback]
  (let [v (get options k)]
    (if (and (string? v) (not (str/blank? v)))
      (str/trim v)
      fallback)))

(defn- theme-tokens [options]
  (let [dark? (= "dark" (str (:theme options "light")))
        bg-hex (opt-hex options :bg (if dark? "#0D1117" "#FFFFFF"))
        fg-hex (opt-hex options :fg (if dark? "#E6EDF3" "#1F2328"))
        muted-hex (opt-hex options :muted (if dark? "#8B949E" "#57606A"))
        grid-hex (opt-hex options :grid (if dark? "#21262D" "#EAEEF2"))
        border-hex (opt-hex options :border (if dark? "#30363D" "#D0D7DE"))
        accent-hex (opt-hex options :accent (if dark? "#58A6FF" "#0969DA"))
        nav-hex (if dark? "#E6EDF3" "#0F172A")
        ema-s-hex (if dark? "#58A6FF" "#2563EB")
        ema-l-hex (if dark? "#F59E0B" "#D97706")
        low-hex (if dark? "#3FB950" "#16A34A")
        high-hex (if dark? "#F85149" "#DC2626")
        pct-hex (if dark? "#A371F7" "#7C3AED")
        vol-hex (if dark? "#F59E0B" "#B45309")]
    {:dark? dark?
     :bg-hex bg-hex :fg-hex fg-hex :muted-hex muted-hex
     :grid-hex grid-hex :border-hex border-hex :accent-hex accent-hex
     :nav-hex nav-hex :ema-s-hex ema-s-hex :ema-l-hex ema-l-hex
     :low-hex low-hex :high-hex high-hex :pct-hex pct-hex :vol-hex vol-hex
     :bg (parse-hex-color bg-hex)
     :fg (parse-hex-color fg-hex)
     :muted (parse-hex-color muted-hex)
     :grid (parse-hex-color grid-hex)
     :axis (parse-hex-color border-hex)
     :nav (parse-hex-color nav-hex)
     :ema-s (parse-hex-color ema-s-hex)
     :ema-l (parse-hex-color ema-l-hex)
     :low (parse-hex-color low-hex)
     :high (parse-hex-color high-hex)
     :pct (parse-hex-color pct-hex)
     :vol (parse-hex-color vol-hex)}))

(defn- nice-step ^double [^double span ^long target-ticks]
  (let [s (if (<= span 0.0) 1.0 span)
        raw (/ s (double (max 2 target-ticks)))
        mag (Math/pow 10.0 (Math/floor (Math/log10 raw)))
        norm (/ raw mag)
        mult (cond
               (<= norm 1.5) 1.0
               (<= norm 3.0) 2.0
               (<= norm 7.0) 5.0
               :else 10.0)]
    (* mult mag)))

(defn- fmt-axis-num ^String [^double v ^double span]
  (let [decimals (cond
                   (>= span 100.0) 0
                   (>= span 10.0) 1
                   (>= span 1.0) 2
                   :else 3)]
    (quant/format-fixed-pad v decimals)))

(defn- continuous-y-axis [^double raw-min ^double raw-max zero-floor?]
  (let [lo0 (if zero-floor? (min 0.0 raw-min) raw-min)
        hi0 (if (<= (- raw-max lo0) 1.0e-9) (+ lo0 1.0) raw-max)
        span (- hi0 lo0)
        step (nice-step span 4)
        d0 (if (and zero-floor? (>= lo0 0.0))
             0.0
             (* step (Math/floor (/ (- lo0 (* 0.05 span)) step))))
        d1 (* step (Math/ceil (/ (+ hi0 (* 0.07 span)) step)))
        d1 (if (<= d1 d0) (+ d0 step) d1)
        ticks (loop [v d0 acc []]
                (if (> v (+ d1 (* 1.0e-9 step)))
                  acc
                  (let [clean (if (< (Math/abs v) (* 1.0e-9 step)) 0.0 v)]
                    (recur (+ v step)
                           (conj acc {:pos clean :label (fmt-axis-num clean (- d1 d0))})))))]
    {:domain [d0 d1]
     :ticks ticks}))

(defn- build-date-ticks [sliced-rows]
  (let [m (count sliced-rows)]
    (if (zero? m)
      {:domain [20000.0 20001.0] :ticks []}
      (let [days (mapv #(long (cplot/iso-date->days (:date %))) sliced-rows)
            d-min (first days)
            d-max (peek days)
            [x0 x1] (if (= d-min d-max)
                      [(- (double d-min) 0.5) (+ (double d-max) 0.5)]
                      [(double d-min) (double d-max)])
            tick-count (min 6 m)
            idxs (if (<= m 1)
                   [0]
                   (distinct
                    (mapv (fn [k]
                            (long (Math/round (* (/ (double k) (double (dec tick-count)))
                                                 (double (dec m))))))
                          (range tick-count))))
            ticks (mapv (fn [idx]
                          {:pos (nth days idx)
                           :label (:date (nth sliced-rows idx))})
                        idxs)]
        {:domain [x0 x1]
         :ticks ticks
         :days days}))))

(defn kindly-3panel-spec
  "Build an official Scicloj Kindly `kind/vega-lite` `vconcat` 3-panel specification."
  [sliced-rows options width height]
  (let [tok (theme-tokens options)
        vals (mapv (fn [r]
                     {:date (:date r)
                      :nav (:nav r)
                      :ema_s (:ema_s r)
                      :ema_l (:ema_l r)
                      :p (:p r)
                      :vol (:vol r)
                      :signal (quant/signal->code (:signal_final r))})
                   sliced-rows)]
    (kind/vega-lite
     {:$schema "https://vega.github.io/schema/vega-lite/v5.json"
      :description "Scicloj Kindly 3-panel synchronized quantitative fund chart"
      :background (:bg-hex tok)
      :data {:values vals}
      :vconcat [{:width width :height (long (* 0.52 height))
                 :mark {:type "line" :color (:nav-hex tok)}
                 :encoding {:x {:field "date" :type "temporal"}
                            :y {:field "nav" :type "quantitative"}}}
                {:width width :height (long (* 0.21 height))
                 :mark {:type "line" :color (:pct-hex tok)}
                 :encoding {:x {:field "date" :type "temporal"}
                            :y {:field "p" :type "quantitative" :scale {:domain [0 1]}}}}
                {:width width :height (long (* 0.21 height))
                 :mark {:type "line" :color (:vol-hex tok)}
                 :encoding {:x {:field "date" :type "temporal"}
                            :y {:field "vol" :type "quantitative"}}}]})))

;; ---------------------------------------------------------------------------
;; Java2D 2x PNG + aligned [left=68, right=width-20] epoch-day coordmap renderer

(defn- configure-g2d! [^Graphics2D g ^double scale]
  (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
  (.setRenderingHint g RenderingHints/KEY_TEXT_ANTIALIASING RenderingHints/VALUE_TEXT_ANTIALIAS_ON)
  (.setRenderingHint g RenderingHints/KEY_STROKE_CONTROL RenderingHints/VALUE_STROKE_PURE)
  (.setRenderingHint g RenderingHints/KEY_FRACTIONALMETRICS RenderingHints/VALUE_FRACTIONALMETRICS_ON)
  (.scale g scale scale))

(defn- draw-triangle! [^Graphics2D g cx cy r up? ^Color col]
  (let [cx (double cx)
        cy (double cy)
        r (double r)
        p (Path2D$Double.)]
    (if up?
      (do (.moveTo p cx (- cy r))
          (.lineTo p (- cx (* 0.88 r)) (+ cy (* 0.78 r)))
          (.lineTo p (+ cx (* 0.88 r)) (+ cy (* 0.78 r))))
      (do (.moveTo p cx (+ cy r))
          (.lineTo p (- cx (* 0.88 r)) (- cy (* 0.78 r)))
          (.lineTo p (+ cx (* 0.88 r)) (- cy (* 0.78 r)))))
    (.closePath p)
    (.setColor g col)
    (.fill g p)))

(defn- draw-series-path! [^Graphics2D g xs ys map-x map-y ^Color col stroke-w]
  (let [n (min (count xs) (count ys))
        path (Path2D$Double.)]
    (loop [i 0 started? false]
      (when (< i n)
        (let [yv (nth ys i)]
          (if (quant/finite-num? yv)
            (let [px (double (map-x (double (nth xs i))))
                  py (double (map-y (double yv)))]
              (if started?
                (.lineTo path px py)
                (.moveTo path px py))
              (recur (inc i) true))
            (recur (inc i) false)))))
    (.setColor g col)
    (.setStroke g (BasicStroke. (float (double stroke-w)) BasicStroke/CAP_ROUND BasicStroke/JOIN_ROUND))
    (.draw g path)))

(defn- sample-item-indices [rows max-pts]
  (let [m (count rows)]
    (if (<= m max-pts)
      (vec (range m))
      (let [step (/ (double (dec m)) (double (dec max-pts)))
            base (into #{}
                       (map #(long (Math/round (* (double %) step))))
                       (range max-pts))
            sigs (into base
                       (keep-indexed (fn [idx r]
                                       (when (not= quant/sig-wait (:signal_final r)) idx)))
                       rows)]
        (vec (sort (conj sigs 0 (dec m))))))))

(defn- draw-fund-axes!
  [^Graphics2D g tok {:keys [width height left right top bottom title-str x-ticks y-ticks map-x map-y]}]
  (let [width (double width)
        height (double height)
        left (double left)
        right (double right)
        top (double top)
        bottom (double bottom)]
    (.setColor g ^Color (:bg tok))
    (.fill g (Rectangle2D$Double. 0.0 0.0 width height))

    (.setFont g (Font. "SansSerif" Font/BOLD 11))
    (.setColor g ^Color (:fg tok))
    (.drawString g (str title-str) (float left) (float 16.0))

    (.setFont g (Font. "SansSerif" Font/PLAIN 10))
    (let [^FontMetrics fm (.getFontMetrics g)]
      (.setStroke g (BasicStroke. (float 1.0)))
      (doseq [{:keys [pos label]} y-ticks]
        (let [py (double (map-y (double pos)))]
          (when (<= (- top 0.5) py (+ bottom 0.5))
            (.setColor g ^Color (:grid tok))
            (.draw g (Line2D$Double. left py right py))
            (.setColor g ^Color (:muted tok))
            (let [lbl (str label)
                  tw (.stringWidth fm lbl)]
              (.drawString g lbl (float (- left tw 6.0)) (float (+ py 3.5)))))))

      (doseq [{:keys [pos label]} x-ticks]
        (let [px (double (map-x (double pos)))
              lbl (str label)
              tw (.stringWidth fm lbl)]
          (.setColor g ^Color (:grid tok))
          (.draw g (Line2D$Double. px top px bottom))
          (.setColor g ^Color (:muted tok))
          (.drawString g lbl
                       (float (max left (min (- right tw) (- px (* 0.5 tw)))))
                       (float (+ bottom 15.0))))))

    (.setColor g ^Color (:axis tok))
    (.setStroke g (BasicStroke. (float 1.0)))
    (.draw g (Line2D$Double. left bottom right bottom))
    (.draw g (Line2D$Double. left top left bottom))))

(defn- draw-fund-layers!
  [^Graphics2D g plot-name tok {:keys [sliced days params vol_thresh left right top bottom map-x map-y]}]
  (let [left (double left)
        right (double right)
        top (double top)
        bottom (double bottom)
        dashed-stroke (BasicStroke. (float 1.25) BasicStroke/CAP_BUTT BasicStroke/JOIN_MITER
                                    (float 10.0) (float-array [5.0 4.0]) (float 0.0))]
    (cond
      (= "fund_nav" plot-name)
      (do
        (draw-series-path! g days (mapv :ema_l sliced) map-x map-y (:ema-l tok) 1.45)
        (draw-series-path! g days (mapv :ema_s sliced) map-x map-y (:ema-s tok) 1.55)
        (draw-series-path! g days (mapv :nav sliced) map-x map-y (:nav tok) 1.95)
        (doseq [idx (range (count sliced))
                :let [r (nth sliced idx)
                      sf (:signal_final r)]
                :when (not= sf quant/sig-wait)]
          (let [px (double (map-x (double (nth days idx))))
                py (double (map-y (double (:nav r))))]
            (if (= sf quant/sig-low)
              (draw-triangle! g px (+ py 5.0) 4.6 true (:low tok))
              (draw-triangle! g px (- py 5.0) 4.6 false (:high tok))))))

      (= "fund_pct" plot-name)
      (let [py-low (double (map-y (double (:q_low params))))
            py-high (double (map-y (double (:q_high params))))]
        (.setStroke g dashed-stroke)
        (.setColor g ^Color (:low tok))
        (.draw g (Line2D$Double. left py-low right py-low))
        (.setColor g ^Color (:high tok))
        (.draw g (Line2D$Double. left py-high right py-high))
        (draw-series-path! g days (mapv :p sliced) map-x map-y (:pct tok) 1.75))

      :else
      (let [py-vt (double (map-y (double vol_thresh)))]
        (when (<= top py-vt bottom)
          (.setStroke g dashed-stroke)
          (.setColor g ^Color (:high tok))
          (.draw g (Line2D$Double. left py-vt right py-vt)))
        (draw-series-path! g days (mapv :vol sliced) map-x map-y (:vol tok) 1.75)))))

(defn- render-fund-plot! [^File file plot-name options width height scale]
  (let [width (double width)
        height (double height)
        scale (double scale)
        {:keys [rows vol_thresh params]} (load-and-compute-signals options)
        {:keys [sliced]} (quant/slice-window rows (:zoom_start options) (:zoom_end options))
        _ (when (empty? sliced)
            (throw (ex-info "No fund rows available to plot" {:code -32050})))
        _vl (kindly-3panel-spec sliced options (long width) (long height))
        tok (theme-tokens options)
        left 68.0
        right (- width 20.0)
        top 26.0
        bottom (- height 26.0)
        bbox {:left left :right right :top top :bottom bottom}
        {:keys [domain ticks days]} (build-date-ticks sliced)
        x0 (double (first domain))
        x1 (double (second domain))
        x-ticks ticks
        y-spec (cond
                 (= "fund_nav" plot-name)
                 (let [all-y (concat (keep :nav sliced) (keep :ema_s sliced) (keep :ema_l sliced))]
                   (continuous-y-axis (double (reduce min all-y)) (double (reduce max all-y)) false))

                 (= "fund_pct" plot-name)
                 {:domain [0.0 1.0]
                  :ticks [{:pos 0.0 :label "0.00"}
                          {:pos 0.2 :label "0.20"}
                          {:pos 0.5 :label "0.50"}
                          {:pos 0.8 :label "0.80"}
                          {:pos 1.0 :label "1.00"}]}

                 :else
                 (let [vs (conj (vec (keep :vol sliced)) (double vol_thresh) 0.02)]
                   (continuous-y-axis 0.0 (double (reduce max vs)) true)))
        y0 (double (first (:domain y-spec)))
        y1 (double (second (:domain y-spec)))
        y-ticks (:ticks y-spec)
        map-x (fn [xv]
                (let [xv (double xv)]
                  (if (<= (Math/abs (- x1 x0)) 1.0e-9)
                    left
                    (+ left (* (/ (- xv x0) (- x1 x0)) (- right left))))))
        map-y (fn [yv]
                (let [yv (double yv)]
                  (if (<= (Math/abs (- y1 y0)) 1.0e-9)
                    bottom
                    (- bottom (* (/ (- yv y0) (- y1 y0)) (- bottom top))))))
        px-w (long (Math/round (* width scale)))
        px-h (long (Math/round (* height scale)))
        img (BufferedImage. (int px-w) (int px-h) BufferedImage/TYPE_INT_ARGB)
        ^Graphics2D g (.createGraphics img)
        title-str (or (not-empty (str (:title options "")))
                      (cond
                        (= "fund_nav" plot-name)
                        (str "NAV + EMA" (:ema_s params) "/EMA" (:ema_l params) " + Confirmed LOW/HIGH Signals")
                        (= "fund_pct" plot-name)
                        (str "cum" (:w params) " Expanding Percentile (p) [Q_LOW="
                             (quant/format-fixed-pad (:q_low params) 2)
                             ", Q_HIGH=" (quant/format-fixed-pad (:q_high params) 2) "]")
                        :else
                        (str "Rolling " (:w params) "d Annualized Volatility [vol_thresh="
                             (quant/format-fixed-pad vol_thresh 3) "]")))]
    (try
      (configure-g2d! g scale)
      (draw-fund-axes! g tok {:width width :height height :left left :right right :top top :bottom bottom
                              :title-str title-str :x-ticks x-ticks :y-ticks y-ticks
                              :map-x map-x :map-y map-y})
      (draw-fund-layers! g plot-name tok {:sliced sliced :days days :params params :vol_thresh vol_thresh
                                          :left left :right right :top top :bottom bottom
                                          :map-x map-x :map-y map-y})
      (let [y-fn (cond
                   (= "fund_nav" plot-name) :nav
                   (= "fund_pct" plot-name) :p
                   :else :vol)
            picked-idxs (sample-item-indices sliced 300)
            items (into []
                        (keep-indexed
                         (fn [k idx]
                           (let [r (nth sliced idx)
                                 yv (y-fn r)]
                             (when (quant/finite-num? yv)
                               (let [xd (nth days idx)]
                                 {:index (inc k)
                                  :kind "point"
                                  :x xd
                                  :y (double yv)
                                  :px (double (map-x xd))
                                  :py (double (map-y yv))
                                  :label (:date r)})))))
                        picked-idxs)]
        (ImageIO/write img "png" file)
        {:width-px px-w
         :height-px px-h
         :coordmap {:width (long (Math/round width))
                    :height (long (Math/round height))
                    :panels [{:panel 1
                              :bbox bbox
                              :domain {:x [x0 x1] :y [y0 y1]}
                              :axes {:x {:kind "date" :ticks x-ticks}
                                     :y {:kind "continuous" :ticks y-ticks}}
                              :items items}]}})
      (finally
        (.dispose g)))))

;; ---------------------------------------------------------------------------
;; Tier 2: 3-Row Shared-X Interactive HTML Widget (`fund_3panel`)

(defn- escape-html ^String [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn- render-3panel-widget-html ^String [options ^long width ^long height]
  (let [{:keys [rows vol_thresh params]} (load-and-compute-signals options)
        _ (when (empty? rows)
            (throw (ex-info "No fund rows available for fund_3panel widget" {:code -32050})))
        {:keys [zoom-start zoom-end]} (quant/slice-window rows (:zoom_start options) (:zoom_end options))
        tok (theme-tokens options)
        vl-spec (kindly-3panel-spec rows options width height)
        spec-json (codec/write-json (assoc vl-spec :cloview_kind ":kind/vega-lite"))
        payload-json (codec/write-json
                      {:source "scicloj"
                       :title (str (or (:fund_name options) (:fund_code options) "Fund")
                                   " - 3-Panel Shared-X Synced Signal Explorer")
                       :heights [0.55 0.22 0.23]
                       :zoom_start zoom-start
                       :zoom_end zoom-end
                       :q_low (:q_low params)
                       :q_high (:q_high params)
                       :vol_thresh vol_thresh
                       :ema_s_span (:ema_s params)
                       :ema_l_span (:ema_l params)
                       :w_span (:w params)
                       :dates (mapv :date rows)
                       :nav (mapv :nav rows)
                       :ema_s (mapv :ema_s rows)
                       :ema_l (mapv :ema_l rows)
                       :p (mapv :p rows)
                       :vol (mapv :vol rows)
                       :sig (mapv #(quant/signal->code (:signal_final %)) rows)
                       :theme {:dark (:dark? tok)
                               :bg (:bg-hex tok)
                               :fg (:fg-hex tok)
                               :muted (:muted-hex tok)
                               :grid (:grid-hex tok)
                               :border (:border-hex tok)
                               :accent (:accent-hex tok)
                               :nav (:nav-hex tok)
                               :ema_s (:ema-s-hex tok)
                               :ema_l (:ema-l-hex tok)
                               :low (:low-hex tok)
                               :high (:high-hex tok)
                               :pct (:pct-hex tok)
                               :vol (:vol-hex tok)}})]
    (str
     "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n"
     "<title>" (escape-html (or (:title options) "Fund 3-Panel Shared-X Widget")) "</title>\n"
     "<style>\n"
     "html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; "
     "font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; "
     "background: " (:bg-hex tok) "; color: " (:fg-hex tok) "; user-select: none; }\n"
     "#wrap { display: flex; flex-direction: column; width: 100%; height: 100%; box-sizing: border-box; padding: 6px 10px; }\n"
     "#bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 4px; font-size: 11.5px; flex-wrap: wrap; }\n"
     ".ttl { font-weight: 700; font-size: 12.5px; }\n"
     "#readout { font-family: ui-monospace, Consolas, monospace; font-size: 11px; color: " (:muted-hex tok) "; }\n"
     ".ctrls { display: flex; align-items: center; gap: 6px; }\n"
     ".pill { padding: 2px 8px; border-radius: 999px; font-size: 10.5px; font-weight: 600; "
     "border: 1px solid " (:border-hex tok) "; color: " (:muted-hex tok) "; }\n"
     "button.rst { cursor: pointer; padding: 2px 9px; border-radius: 5px; font-size: 11px; font-weight: 600; "
     "border: 1px solid " (:border-hex tok) "; background: transparent; color: " (:fg-hex tok) "; }\n"
     "#stage { position: relative; flex: 1; min-height: 260px; }\n"
     "svg { width: 100%; height: 100%; display: block; cursor: crosshair; }\n"
     "</style>\n"
     "<script id=\"cloview-widget-bridge\">\n"
     "(function(){var w=window,q=w.__cloviewQueue=w.__cloviewQueue||[],c=w.cloview=w.cloview||{};"
     "c._listeners=Array.isArray(c._listeners)?c._listeners:[];"
     "if(typeof c.postMessage!=='function'){c.postMessage=function(p){var j=JSON.stringify(p===undefined?null:p);"
     "if(w.__cloviewHost&&typeof w.__cloviewHost.postMessage==='function'){w.__cloviewHost.postMessage(j);}"
     "else if(w.chrome&&w.chrome.webview&&typeof w.chrome.webview.postMessage==='function'){w.chrome.webview.postMessage(j);}"
     "else{q.push(j);}};}"
     "if(typeof c.onHostData!=='function'){c.onHostData=function(fn){if(typeof fn==='function'){c._listeners.push(fn);"
     "if(c.hostData!==undefined){try{fn(c.hostData);}catch(e){}}}}};}"
     "if(typeof c._deliverHostData!=='function'){c._deliverHostData=function(d){c.hostData=d;"
     "var ls=c._listeners?c._listeners.slice():[];for(var i=0;i<ls.length;i++){try{ls[i](d);}catch(e){}}};}})();\n"
     "</script>\n"
     "<script type=\"application/vnd.vegalite.v5+json\" id=\"scicloj-kindly-spec\">" spec-json "</script>\n"
     "</head>\n<body>\n"
     "<div id=\"wrap\">\n"
     "  <div id=\"bar\">\n"
     "    <span class=\"ttl\" id=\"w-title\"></span>\n"
     "    <span id=\"readout\">Hover any panel for unified 3-row crosshair readout; drag X-range to zoom all 3 panels</span>\n"
     "    <div class=\"ctrls\">\n"
     "      <span class=\"pill\" id=\"range-pill\"></span>\n"
     "      <span class=\"pill\">Scicloj Kindly 3-Panel</span>\n"
     "      <button class=\"rst\" id=\"reset-btn\" type=\"button\">Reset All</button>\n"
     "    </div>\n"
     "  </div>\n"
     "  <div id=\"stage\"><svg id=\"svg\" xmlns=\"http://www.w3.org/2000/svg\"></svg></div>\n"
     "</div>\n"
     "<script>\n"
     "(function(){\n"
     "  var CFG = " payload-json ";\n"
     "  var dates = CFG.dates || [], n = dates.length;\n"
     "  var T = CFG.theme || {};\n"
     "  var zStart = CFG.zoom_start || dates[0], zEnd = CFG.zoom_end || dates[n - 1];\n"
     "  var hoverIdx = null, dragX0 = null, dragX1 = null, geom = null;\n"
     "  var svg = document.getElementById('svg'), vlineEl = null;\n"
     "  var readout = document.getElementById('readout'), rangePill = document.getElementById('range-pill');\n"
     "  document.getElementById('w-title').textContent = CFG.title;\n"
     "  window.__hostZoomSeq = 0;\n"
     "  function mk(tag, a){ var e = document.createElementNS('http://www.w3.org/2000/svg', tag); for(var k in a) e.setAttribute(k, String(a[k])); return e; }\n"
     "  function sliceIndices(){\n"
     "    var i0 = 0, i1 = n - 1;\n"
     "    while (i0 < n - 1 && dates[i0] < zStart) i0++;\n"
     "    while (i1 > i0 && dates[i1] > zEnd) i1--;\n"
     "    if (i1 <= i0) { i0 = 0; i1 = n - 1; }\n"
     "    return [i0, i1];\n"
     "  }\n"
     "  function setVLine(px, idx){\n"
     "    if (!vlineEl || !geom) return;\n"
     "    if (px === null || idx === null) { vlineEl.setAttribute('display', 'none'); return; }\n"
     "    vlineEl.setAttribute('x1', String(px)); vlineEl.setAttribute('x2', String(px));\n"
     "    vlineEl.setAttribute('y1', String(geom.top)); vlineEl.setAttribute('y2', String(geom.bottom));\n"
     "    vlineEl.setAttribute('display', 'inline');\n"
     "    var pv = CFG.p[idx], vv = CFG.vol[idx];\n"
     "    readout.textContent = dates[idx] + ' | NAV ' + Number(CFG.nav[idx]).toFixed(4)"
     " + ' | EMA' + CFG.ema_s_span + ' ' + Number(CFG.ema_s[idx]).toFixed(4)"
     " + ' | EMA' + CFG.ema_l_span + ' ' + Number(CFG.ema_l[idx]).toFixed(4)"
     " + ' | p ' + (pv == null ? '--' : Number(pv).toFixed(3))"
     " + ' | Vol ' + (vv == null ? '--' : Number(vv).toFixed(3))"
     " + ' | ' + CFG.sig[idx];\n"
     "  }\n"
     "  function draw(){\n"
     "    var r = svg.getBoundingClientRect();\n"
     "    var W = Math.max(380, r.width || " width "), H = Math.max(260, r.height || " (- height 36) ");\n"
     "    while (svg.firstChild) svg.removeChild(svg.firstChild);\n"
     "    if (!n) return;\n"
     "    var ij = sliceIndices(), i0 = ij[0], i1 = ij[1], cnt = Math.max(1, i1 - i0);\n"
     "    window.__zoomRange = [dates[i0], dates[i1]];\n"
     "    rangePill.textContent = dates[i0] + ' .. ' + dates[i1] + ' (' + (i1 - i0 + 1) + 'd)';\n"
     "    var left = 68, right = W - 20, topPad = 10, botPad = 24, gap = 14;\n"
     "    var availH = H - topPad - botPad - 2 * gap;\n"
     "    var h1 = availH * 0.55, h2 = availH * 0.22, h3 = availH * 0.23;\n"
     "    var p1 = {t: topPad, b: topPad + h1};\n"
     "    var p2 = {t: p1.b + gap, b: p1.b + gap + h2};\n"
     "    var p3 = {t: p2.b + gap, b: p2.b + gap + h3};\n"
     "    geom = {left: left, right: right, top: p1.t, bottom: p3.b, i0: i0, i1: i1, panels: [p1, p2, p3]};\n"
     "    function mx(i){ return left + ((i - i0) / cnt) * (right - left); }\n"
     "    function drawPanelFrame(pn, yMin, yMax, ticks, title){\n"
     "      svg.appendChild(mk('rect', {x: left, y: pn.t, width: right - left, height: pn.b - pn.t, fill: 'none', stroke: T.border}));\n"
     "      var tl = mk('text', {x: left + 6, y: pn.t + 13, fill: T.muted, 'font-size': 10.5, 'font-weight': '600'});\n"
     "      tl.textContent = title; svg.appendChild(tl);\n"
     "      for (var k = 0; k < ticks.length; k++) {\n"
     "        var tv = ticks[k], py = pn.b - ((tv - yMin) / Math.max(1e-9, yMax - yMin)) * (pn.b - pn.t);\n"
     "        svg.appendChild(mk('line', {x1: left, y1: py, x2: right, y2: py, stroke: T.grid, 'stroke-width': 1}));\n"
     "        var lb = mk('text', {x: left - 6, y: py + 3.5, 'text-anchor': 'end', fill: T.muted, 'font-size': 9.5});\n"
     "        lb.textContent = Number(tv).toFixed(yMax >= 50 ? 1 : (yMax > 2 ? 3 : 2)); svg.appendChild(lb);\n"
     "      }\n"
     "    }\n"
     "    function drawPath(arr, pn, yMin, yMax, col, sw){\n"
     "      var d = '';\n"
     "      for (var i = i0; i <= i1; i++) {\n"
     "        var v = arr[i]; if (v == null || isNaN(v)) continue;\n"
     "        var px = mx(i), py = pn.b - ((v - yMin) / Math.max(1e-9, yMax - yMin)) * (pn.b - pn.t);\n"
     "        d += (d ? ' L ' : 'M ') + px.toFixed(1) + ' ' + py.toFixed(1);\n"
     "      }\n"
     "      if (d) svg.appendChild(mk('path', {d: d, fill: 'none', stroke: col, 'stroke-width': sw}));\n"
     "    }\n"
     "    var nMin = Infinity, nMax = -Infinity, vMax = CFG.vol_thresh || 0.05;\n"
     "    for (var i = i0; i <= i1; i++) {\n"
     "      var a = CFG.nav[i], b = CFG.ema_s[i], c = CFG.ema_l[i], vl = CFG.vol[i];\n"
     "      if (a != null) { if (a < nMin) nMin = a; if (a > nMax) nMax = a; }\n"
     "      if (b != null) { if (b < nMin) nMin = b; if (b > nMax) nMax = b; }\n"
     "      if (c != null) { if (c < nMin) nMin = c; if (c > nMax) nMax = c; }\n"
     "      if (vl != null && vl > vMax) vMax = vl;\n"
     "    }\n"
     "    var pad = Math.max(0.001, (nMax - nMin) * 0.07); nMin -= pad; nMax += pad; vMax *= 1.10;\n"
     "    drawPanelFrame(p1, nMin, nMax, [nMin + (nMax-nMin)*0.15, (nMin+nMax)*0.5, nMin + (nMax-nMin)*0.85], 'Row 1 (55%): NAV + EMA' + CFG.ema_s_span + ' + EMA' + CFG.ema_l_span + ' + LOW/HIGH Signals');\n"
     "    drawPath(CFG.ema_l, p1, nMin, nMax, T.ema_l, 1.4);\n"
     "    drawPath(CFG.ema_s, p1, nMin, nMax, T.ema_s, 1.5);\n"
     "    drawPath(CFG.nav, p1, nMin, nMax, T.nav, 1.9);\n"
     "    for (var j = i0; j <= i1; j++) {\n"
     "      if (CFG.sig[j] === 'LOW' || CFG.sig[j] === 'HIGH') {\n"
     "        var sx = mx(j), sy = p1.b - ((CFG.nav[j] - nMin) / Math.max(1e-9, nMax - nMin)) * (p1.b - p1.t);\n"
     "        var pts = CFG.sig[j] === 'LOW' ? (sx+','+(sy+1)+' '+(sx-4)+','+(sy+9)+' '+(sx+4)+','+(sy+9)) : (sx+','+(sy-1)+' '+(sx-4)+','+(sy-9)+' '+(sx+4)+','+(sy-9));\n"
     "        svg.appendChild(mk('polygon', {points: pts, fill: CFG.sig[j] === 'LOW' ? T.low : T.high}));\n"
     "      }\n"
     "    }\n"
     "    drawPanelFrame(p2, 0, 1, [0.2, 0.5, 0.8], 'Row 2 (22%): cum' + CFG.w_span + ' Expanding Percentile (p)');\n"
     "    var qly = p2.b - CFG.q_low * (p2.b - p2.t), qhy = p2.b - CFG.q_high * (p2.b - p2.t);\n"
     "    svg.appendChild(mk('line', {x1: left, y1: qly, x2: right, y2: qly, stroke: T.low, 'stroke-dasharray': '5,4', 'stroke-width': 1.2}));\n"
     "    svg.appendChild(mk('line', {x1: left, y1: qhy, x2: right, y2: qhy, stroke: T.high, 'stroke-dasharray': '5,4', 'stroke-width': 1.2}));\n"
     "    drawPath(CFG.p, p2, 0, 1, T.pct, 1.65);\n"
     "    drawPanelFrame(p3, 0, vMax, [0, CFG.vol_thresh, vMax * 0.85], 'Row 3 (23%): Annualized Volatility & Threshold');\n"
     "    var vty = p3.b - (CFG.vol_thresh / Math.max(1e-9, vMax)) * (p3.b - p3.t);\n"
     "    svg.appendChild(mk('line', {x1: left, y1: vty, x2: right, y2: vty, stroke: T.high, 'stroke-dasharray': '5,4', 'stroke-width': 1.2}));\n"
     "    drawPath(CFG.vol, p3, 0, vMax, T.vol, 1.65);\n"
     "    var ticksN = Math.min(6, i1 - i0 + 1);\n"
     "    for (var ti = 0; ti < ticksN; ti++) {\n"
     "      var di = Math.round(i0 + (ti / Math.max(1, ticksN - 1)) * (i1 - i0));\n"
     "      var tx = mx(di);\n"
     "      var xl = mk('text', {x: tx, y: p3.b + 15, 'text-anchor': ti === 0 ? 'start' : (ti === ticksN - 1 ? 'end' : 'middle'), fill: T.muted, 'font-size': 10});\n"
     "      xl.textContent = dates[di]; svg.appendChild(xl);\n"
     "    }\n"
     "    if (dragX0 !== null && dragX1 !== null && Math.abs(dragX1 - dragX0) >= 5) {\n"
     "      var rx = Math.max(left, Math.min(dragX0, dragX1)), rw = Math.min(right, Math.max(dragX0, dragX1)) - rx;\n"
     "      for (var pi = 0; pi < geom.panels.length; pi++) {\n"
     "        var gp = geom.panels[pi];\n"
     "        svg.appendChild(mk('rect', {x: rx, y: gp.t, width: rw, height: gp.b - gp.t, fill: T.accent, 'fill-opacity': 0.15, stroke: T.accent, 'stroke-width': 1.1}));\n"
     "      }\n"
     "    }\n"
     "    vlineEl = mk('line', {x1: left, y1: p1.t, x2: left, y2: p3.b, stroke: T.fg, 'stroke-opacity': 0.55, 'stroke-dasharray': '3,3', 'stroke-width': 1.2, display: 'none'});\n"
     "    svg.appendChild(vlineEl);\n"
     "    if (hoverIdx !== null && hoverIdx >= i0 && hoverIdx <= i1) setVLine(mx(hoverIdx), hoverIdx);\n"
     "  }\n"
     "  function pxToIdx(px){\n"
     "    if (!geom) return 0;\n"
     "    var t = Math.max(0, Math.min(1, (px - geom.left) / Math.max(1, geom.right - geom.left)));\n"
     "    return Math.round(geom.i0 + t * (geom.i1 - geom.i0));\n"
     "  }\n"
     "  function localX(ev){ return ev.clientX - svg.getBoundingClientRect().left; }\n"
     "  svg.addEventListener('mousedown', function(ev){ if (ev.button === 0) { dragX0 = localX(ev); dragX1 = dragX0; } });\n"
     "  window.addEventListener('mousemove', function(ev){\n"
     "    if (!geom) return;\n"
     "    var x = localX(ev);\n"
     "    if (dragX0 !== null) { dragX1 = x; draw(); return; }\n"
     "    if (x >= geom.left && x <= geom.right) {\n"
     "      hoverIdx = pxToIdx(x);\n"
     "      var px = geom.left + ((hoverIdx - geom.i0) / Math.max(1, geom.i1 - geom.i0)) * (geom.right - geom.left);\n"
     "      setVLine(px, hoverIdx);\n"
     "    }\n"
     "  });\n"
     "  window.addEventListener('mouseup', function(ev){\n"
     "    if (dragX0 === null || !geom) return;\n"
     "    var x1 = localX(ev), a = Math.min(dragX0, x1), b = Math.max(dragX0, x1);\n"
     "    dragX0 = null; dragX1 = null;\n"
     "    if (b - a >= 6) {\n"
     "      var ia = pxToIdx(a), ib = pxToIdx(b);\n"
     "      if (ib > ia) {\n"
     "        zStart = dates[ia]; zEnd = dates[ib]; draw();\n"
     "        window.cloview.postMessage({source: 'scicloj', kind: 'zoom', start: zStart, end: zEnd});\n"
     "        return;\n"
     "      }\n"
     "    }\n"
     "    draw();\n"
     "  });\n"
     "  function resetAll(){\n"
     "    zStart = dates[0]; zEnd = dates[n - 1]; draw();\n"
     "    window.cloview.postMessage({source: 'scicloj', kind: 'zoom-all', start: zStart, end: zEnd});\n"
     "  }\n"
     "  svg.addEventListener('dblclick', resetAll);\n"
     "  document.getElementById('reset-btn').addEventListener('click', resetAll);\n"
     "  window.addEventListener('resize', draw);\n"
     "  window.cloview.onHostData(function(d){\n"
     "    if (d && d.zoom_start && d.zoom_end) {\n"
     "      window.__hostZoomSeq = d.seq || (window.__hostZoomSeq + 1);\n"
     "      zStart = String(d.zoom_start); zEnd = String(d.zoom_end); draw();\n"
     "    }\n"
     "  });\n"
     "  window.__fundZoomTo = function(s, e){\n"
     "    zStart = String(s); zEnd = String(e); draw();\n"
     "    window.cloview.postMessage({source: 'scicloj', kind: 'zoom', start: zStart, end: zEnd});\n"
     "  };\n"
     "  draw();\n"
     "})();\n"
     "</script>\n</body>\n</html>\n")))

;; ---------------------------------------------------------------------------
;; JSON-RPC 2.0 handlers (`cloview-bridge/1`)

(defn- result-msg [id res]
  {:jsonrpc "2.0" :id id :result res})

(defn- error-msg
  ([id code message]
   {:jsonrpc "2.0" :id id :error {:code code :message (str message)}})
  ([id code message data]
   {:jsonrpc "2.0" :id id :error {:code code :message (str message) :data data}}))

(defn- handle-fund-analyze [id params]
  (try
    (let [ws (ensure-workspace-seeded! (:workspace_dir params))
          code (let [c (str/trim (str (or (:fund_code params) "110011")))]
                 (if (seq c) c "110011"))
          fname (resolve-fund-name ws code (:fund_name params))
          {:keys [raw-rows today-iso]} (load-and-compute-signals (assoc params :fund_code code))
          summary (quant/analyze-series raw-rows (assoc params
                                                        :fund_code code
                                                        :fund_name fname
                                                        :today_iso today-iso))]
      (result-msg id (assoc summary :watchlist (read-watchlist ws))))
    (catch clojure.lang.ExceptionInfo e
      (error-msg id (or (:code (ex-data e)) -32020) (ex-message e)))
    (catch Throwable e
      (error-msg id -32020 (or (.getMessage e) (str e))))))

(defn- handle-fund-fetch [id params]
  (try
    (let [code (str/trim (str (or (:code params) (:fund_code params) "")))]
      (if (str/blank? code)
        (error-msg id -32602 "fund/fetch requires a non-empty code or ticker")
        (let [ws (ensure-workspace-seeded! (:workspace_dir params))
              csv-f (io/file ws (str code ".csv"))
              existing-text (when (.isFile csv-f) (slurp csv-f :encoding "UTF-8"))
              existing-rows (if existing-text (crawler/parse-flexible-nav-csv existing-text) [])
              incremental? (= "incremental" (text/ascii-lower (str (:mode params "full"))))
              auto-next (when (and incremental? existing-text)
                          (some-> (crawler/next-date-from-csv existing-text)
                                  crawler/normalize-date-str))
              start-iso (or (crawler/normalize-date-str (str (or (:start_date params) "")))
                            auto-next)
              end-iso (or (crawler/normalize-date-str (str (or (:end_date params) "")))
                          (when incremental? (today-iso-str)))
              crawled (if (and incremental? start-iso end-iso (pos? (compare start-iso end-iso)))
                        {:name nil :rows [] :source "up-to-date"}
                        (crawl-fund! code (:source params) start-iso end-iso incremental?))
              merged0 (crawler/merge-nav-rows existing-rows (:rows crawled))
              last-d (if (seq merged0) (:date (peek merged0)) "")
              intraday (when (and (boolean (:fetch_intraday params))
                                  (crawler/cn-fund-code? code))
                         (fetch-tiantian-intraday code))
              intraday-added? (boolean (and intraday
                                            (pos? (compare (:gzdate intraday) last-d))))
              merged (if intraday-added?
                       (crawler/merge-nav-rows merged0 [{:date (:gzdate intraday)
                                                         :nav (:gsz intraday)}])
                       merged0)
              decimals (if (and (seq merged) (> (double (:nav (peek merged))) 25.0)) 2 4)
              _ (spit csv-f (crawler/format-nav-csv merged decimals) :encoding "UTF-8")
              _ (reset! signal-cache {})
              resolved-name (or (:name crawled) (:name intraday) (resolve-fund-name ws code nil))
              wl (upsert-watchlist! ws code resolved-name)]
          (result-msg id {:code code
                          :name (resolve-fund-name ws code resolved-name)
                          :source_used (:source crawled)
                          :added_rows (max 0 (- (count merged) (count existing-rows)))
                          :total_rows (count merged)
                          :start_date (if (seq merged) (:date (first merged)) "")
                          :end_date (if (seq merged) (:date (peek merged)) "")
                          :intraday_appended intraday-added?
                          :csv_path (forward-slashes csv-f)
                          :watchlist wl}))))
    (catch clojure.lang.ExceptionInfo e
      (error-msg id (or (:code (ex-data e)) -32010) (ex-message e)))
    (catch Throwable e
      (error-msg id -32010 (or (.getMessage e) (str e))))))

(defn- handle-fund-import-csv [id params]
  (try
    (let [src-path (str/trim (str (or (:source_path params) (:path params) "")))]
      (if (or (str/blank? src-path) (not (.isFile (io/file src-path))))
        (error-msg id -32602 (str "CSV file does not exist: " src-path))
        (let [src-f (io/file src-path)
              raw-stem (let [nm (.getName src-f)
                             dot (.lastIndexOf nm ".")]
                         (if (pos? dot) (subs nm 0 dot) nm))
              code (let [c (str/trim (str (or (:code params) "")))]
                     (if (seq c)
                       (str/replace c #"[^A-Za-z0-9._-]" "_")
                       (str/replace raw-stem #"[^A-Za-z0-9._-]" "_")))
              rows (crawler/parse-flexible-nav-csv (slurp src-f :encoding "UTF-8"))]
          (if (empty? rows)
            (error-msg id -32015 "Imported CSV contains no valid (date, nav) rows")
            (let [ws (ensure-workspace-seeded! (:workspace_dir params))
                  dst-f (io/file ws (str code ".csv"))
                  decimals (if (> (double (:nav (peek rows))) 25.0) 2 4)
                  _ (spit dst-f (crawler/format-nav-csv rows decimals) :encoding "UTF-8")
                  _ (reset! signal-cache {})
                  wl (upsert-watchlist! ws code (or (:name params) code))]
              (result-msg id {:code code
                              :name (resolve-fund-name ws code (:name params))
                              :total_rows (count rows)
                              :start_date (:date (first rows))
                              :end_date (:date (peek rows))
                              :csv_path (forward-slashes dst-f)
                              :watchlist wl}))))))
    (catch Throwable e
      (error-msg id -32015 (or (.getMessage e) (str e))))))

(defn- handle-fund-export-csv [id params]
  (try
    (let [mode (let [m (text/ascii-lower (str/trim (str (or (:mode params) "signals"))))]
                 (if (= "nav" m) "nav" "signals"))
          code (let [c (str/trim (str (or (:fund_code params) "110011")))]
                 (if (seq c) c "110011"))
          ws (ensure-workspace-seeded! (:workspace_dir params))
          target (let [tp (str/trim (str (or (:target_path params) (:path params) "")))]
                   (if (seq tp)
                     (io/file tp)
                     (io/file ws "exports" (str code "-" mode ".csv"))))
          _ (some-> (.getParentFile target) (.mkdirs))
          {:keys [rows raw-rows]} (load-and-compute-signals (assoc params :fund_code code))]
      (if (= "nav" mode)
        (let [clean (quant/prepare-nav-rows raw-rows params)
              decimals (if (and (seq clean) (> (double (:nav (peek clean))) 25.0)) 2 4)]
          (spit target (crawler/format-nav-csv clean decimals) :encoding "UTF-8")
          (result-msg id {:path (forward-slashes target)
                          :rows (count clean)
                          :mode "nav"}))
        (do
          (spit target (crawler/format-signals-csv rows) :encoding "UTF-8")
          (result-msg id {:path (forward-slashes target)
                          :rows (count rows)
                          :mode "signals"}))))
    (catch Throwable e
      (error-msg id -32016 (or (.getMessage e) (str e))))))

(defn- handle-plot-render [id params]
  (let [plot-name (:plot params)]
    (cond
      (not (map? params))
      (error-msg id -32602 "params must be an object")

      (not (contains? (set plot-names) plot-name))
      (error-msg id -32602 (str "unknown plot '" plot-name "'") {:plots plot-names})

      :else
      (let [width (double (or (:width params) 760))
            height (double (or (:height params) 220))
            scale (double (or (:scale params) 2))
            stem (sanitize-stem (:tag params) plot-name)
            n (swap! counter inc)
            out (io/file (out-dir) (str stem "-" (current-pid) "-" n ".png"))
            t0 (System/nanoTime)]
        (try
          (let [{:keys [width-px height-px coordmap]}
                (render-fund-plot! out plot-name (or (:options params) {}) width height scale)
                ms (long (Math/round (/ (- (System/nanoTime) t0) 1000000.0)))
                path (forward-slashes out)]
            (forget-old-files! stem path)
            (result-msg id {:path path
                            :width_px width-px
                            :height_px height-px
                            :format "png"
                            :ms ms
                            :coordmap coordmap}))
          (catch clojure.lang.ExceptionInfo e
            (.delete out)
            (error-msg id (or (:code (ex-data e)) -32050) (ex-message e) {:plot plot-name}))
          (catch Throwable e
            (.delete out)
            (error-msg id -32050 (or (.getMessage e) (str e)) {:plot plot-name})))))))

(defn- handle-widget-render [id params]
  (let [wname (:widget params)]
    (cond
      (not (map? params))
      (error-msg id -32602 "params must be an object")

      (not (contains? (set widget-names) wname))
      (error-msg id -32602 (str "unknown widget '" wname "'") {:widgets widget-names})

      :else
      (let [width (long (Math/round (double (or (:width params) 780))))
            height (long (Math/round (double (or (:height params) 540))))
            stem (sanitize-stem (:tag params) wname)
            n (swap! counter inc)
            out (io/file (out-dir) (str "widget-" stem "-" (current-pid) "-" n ".html"))
            t0 (System/nanoTime)]
        (try
          (spit out (render-3panel-widget-html (or (:options params) {}) width height)
                :encoding "UTF-8")
          (let [ms (long (Math/round (/ (- (System/nanoTime) t0) 1000000.0)))
                path (forward-slashes out)]
            (forget-old-files! (str "widget-" stem) path)
            (result-msg id {:path path
                            :widget wname
                            :format "html"
                            :width width
                            :height height
                            :ms ms}))
          (catch Throwable e
            (.delete out)
            (error-msg id -32050 (or (.getMessage e) (str e)) {:widget wname})))))))

(defn -main [& _args]
  (let [in (BufferedReader. (InputStreamReader. System/in StandardCharsets/UTF_8))
        out (BufferedWriter. (OutputStreamWriter. System/out StandardCharsets/UTF_8))
        send! (fn [msg]
                (.write out ^String (codec/write-json msg))
                (.newLine out)
                (.flush out))]
    (loop []
      (when-some [raw (.readLine in)]
        (let [line (str/trim raw)]
          (if (str/blank? line)
            (recur)
            (let [parsed (try {:ok (codec/read-json line {:keywordize? true})}
                              (catch Throwable _ {:err true}))]
              (if (:err parsed)
                (do (send! (error-msg nil -32700 "parse error"))
                    (recur))
                (let [msg (:ok parsed)
                      method (:method msg)
                      id (:id msg)
                      params (or (:params msg) {})]
                  (cond
                    (or (nil? method) (nil? id))
                    (recur)

                    (= "$/initialize" method)
                    (do (send! (result-msg id {:protocol protocol-version
                                               :name "cloview-fund-scicloj"
                                               :version server-version
                                               :methods ["fund/analyze"
                                                         "fund/fetch"
                                                         "fund/import-csv"
                                                         "fund/export-csv"
                                                         "plot/render"
                                                         "plot/list"
                                                         "widget/render"
                                                         "widget/list"]
                                               :clojure (clojure-version)
                                               :engine "Scicloj Kindly Vega-Lite + Java2D"}))
                        (recur))

                    (= "$/ping" method)
                    (do (send! (result-msg id "pong"))
                        (recur))

                    (= "$/shutdown" method)
                    (do (send! (result-msg id nil))
                        nil)

                    (= "plot/list" method)
                    (do (send! (result-msg id plot-names))
                        (recur))

                    (= "widget/list" method)
                    (do (send! (result-msg id widget-names))
                        (recur))

                    (= "fund/analyze" method)
                    (do (send! (handle-fund-analyze id params))
                        (recur))

                    (= "fund/fetch" method)
                    (do (send! (handle-fund-fetch id params))
                        (recur))

                    (= "fund/import-csv" method)
                    (do (send! (handle-fund-import-csv id params))
                        (recur))

                    (= "fund/export-csv" method)
                    (do (send! (handle-fund-export-csv id params))
                        (recur))

                    (= "plot/render" method)
                    (do (send! (handle-plot-render id params))
                        (recur))

                    (= "widget/render" method)
                    (do (send! (handle-widget-render id params))
                        (recur))

                    :else
                    (do (send! (error-msg id -32601 (str "unknown method " method)))
                        (recur))))))))))))
