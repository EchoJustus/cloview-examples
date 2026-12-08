(ns analytics.scicloj-backend
  "Mode B Scicloj visualization worker speaking protocol \"cloview-bridge/1\" over UTF-8
  stdin/stdout.

  Models chart specifications in official Scicloj Kindly format (`scicloj.kindly.v4.kind/vega-lite`),
  renders crisp 2x anti-aliased PNG charts + exact logical-pixel coordmaps via headless
  Java2D (`BufferedImage` + `Graphics2D`), and emits 100% offline self-contained interactive
  HTML/SVG/JS widgets wired to `window.cloview`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloview.fx.codec :as codec]
            [scicloj.kindly.v4.kind :as kind])
  (:import [java.awt BasicStroke Color Font FontMetrics Graphics2D RenderingHints]
           [java.awt.geom Ellipse2D$Double Line2D$Double Path2D$Double Rectangle2D$Double]
           [java.awt.image BufferedImage]
           [java.io BufferedReader BufferedWriter File InputStreamReader OutputStreamWriter]
           [java.lang ProcessHandle]
           [java.nio.charset StandardCharsets]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(def protocol-version "cloview-bridge/1")
(def server-version "0.1.0")
(def plot-names ["cohort_bars" "trend_fit"])
(def widget-names ["cohort_interactive"])

;; ---------------------------------------------------------------------------
;; File management & colour helpers

(defn- out-dir ^File []
  (let [raw (or (not-empty (System/getenv "CLOVIEW_SCICLOJ_OUT"))
                (str (System/getProperty "java.io.tmpdir") "/cloview-analytics-scicloj"))
        d (io/file raw)]
    (.mkdirs d)
    (.getCanonicalFile d)))

(def ^:private counter (atom 0))
(def ^:private recent-files (atom {}))

(defn- current-pid ^long []
  (try (.pid (ProcessHandle/current))
       (catch Throwable _ 0)))

(defn- sanitize-stem [tag fallback]
  (let [base (str/replace (str (or (not-empty (str tag)) fallback)) #"-[0-9]+$" "")]
    (str/replace base #"[^A-Za-z0-9_-]" "_")))

(defn- forget-old-files! [stem ^String path]
  (let [updated (swap! recent-files update stem
                       (fn [xs]
                         (let [v (conj (vec xs) path)]
                           (if (> (count v) 2)
                             (do (doseq [^String old (subvec v 0 (- (count v) 2))]
                                   (try (.delete (io/file old)) (catch Throwable _ nil)))
                                 (subvec v (- (count v) 2)))
                             v))))]
    (get updated stem)))

(defn- forward-slashes ^String [^File f]
  (str/replace (.getAbsolutePath f) "\\" "/"))

(defn- parse-hex-color
  (^Color [hex] (parse-hex-color hex 255))
  (^Color [hex alpha]
   (let [s (str/replace (str (or hex "#0F6CBD")) #"^#" "")
         full (if (= 3 (count s))
                (apply str (mapcat (fn [ch] [ch ch]) s))
                (if (= 6 (count s)) s "0F6CBD"))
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
        bg-hex (opt-hex options :bg (if dark? "#161B22" "#FFFFFF"))
        fg-hex (opt-hex options :fg (if dark? "#E6EDF3" "#1F2328"))
        muted-hex (opt-hex options :muted (if dark? "#8B949E" "#57606A"))
        grid-hex (opt-hex options :grid (if dark? "#30363D" "#EAEEF2"))
        border-hex (opt-hex options :border (if dark? "#484F58" "#D0D7DE"))
        axis-hex (if dark? border-hex "#AFB8C1")
        accent (opt-hex options :accent (if dark? "#479EF5" "#0F6CBD"))
        fit-col (opt-hex options :fit_colour (if dark? "#F5B747" "#D97706"))]
    {:dark? dark?
     :bg-hex bg-hex
     :fg-hex fg-hex
     :muted-hex muted-hex
     :grid-hex grid-hex
     :border-hex border-hex
     :accent-hex accent
     :fit-hex fit-col
     :bg (parse-hex-color bg-hex)
     :fg (parse-hex-color fg-hex)
     :muted (parse-hex-color muted-hex)
     :grid (parse-hex-color grid-hex)
     :axis (parse-hex-color axis-hex)
     :accent (parse-hex-color accent)
     :accent-soft (parse-hex-color accent (if dark? 96 92))
     :fit (parse-hex-color fit-col)}))

;; ---------------------------------------------------------------------------
;; Numeric & statistical helpers

(defn- fmt-num ^String [v]
  (let [d (double v)
        ad (Math/abs d)
        scaled (cond
                 (>= ad 100.0) (double (Math/round d))
                 (>= ad 10.0) (/ (double (Math/round (* d 10.0))) 10.0)
                 :else (/ (double (Math/round (* d 100.0))) 100.0))]
    (if (== scaled (Math/rint scaled))
      (str (long (Math/rint scaled)))
      (str scaled))))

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

(defn- continuous-axis [^double raw-min ^double raw-max zero-floor?]
  (let [lo0 (if zero-floor? (min 0.0 raw-min) raw-min)
        hi0 (if (== lo0 raw-max) (+ lo0 10.0) raw-max)
        span (- hi0 lo0)
        step (nice-step span 5)
        d0 (if (and zero-floor? (>= lo0 0.0))
             0.0
             (* step (Math/floor (/ (- lo0 (* 0.04 span)) step))))
        d1 (* step (Math/ceil (/ (+ hi0 (* 0.06 span)) step)))
        d1 (if (<= d1 d0) (+ d0 step) d1)
        ticks (loop [v d0 acc []]
                (if (> v (+ d1 (* 1.0e-9 step)))
                  acc
                  (let [clean (if (< (Math/abs v) (* 1.0e-9 step)) 0.0 v)]
                    (recur (+ v step)
                           (conj acc {:pos clean :label (fmt-num clean)})))))]
    {:domain [d0 d1]
     :ticks ticks}))

(defn- ols-fit
  "Ordinary least-squares linear regression `{:intercept a :slope b}` across `[x y]` pairs,
  or nil when fewer than 2 distinct X positions exist."
  [pts]
  (let [n (count pts)]
    (when (>= n 2)
      (let [sx (reduce + 0.0 (map first pts))
            sy (reduce + 0.0 (map second pts))
            mx (/ sx (double n))
            my (/ sy (double n))
            sxx (reduce + 0.0 (map (fn [[x _]] (let [dx (- (double x) mx)] (* dx dx))) pts))
            sxy (reduce + 0.0 (map (fn [[x y]] (* (- (double x) mx) (- (double y) my))) pts))]
        (when (> sxx 1.0e-12)
          (let [slope (/ sxy sxx)
                intercept (- my (* slope mx))]
            {:intercept intercept :slope slope}))))))

;; ---------------------------------------------------------------------------
;; Scicloj Kindly Vega-Lite specification builders

(defn kindly-cohort-spec
  "Build an official Scicloj Kindly `kind/vega-lite` specification map for cohort bars."
  [cats vals options width height]
  (let [tok (theme-tokens options)
        rows (mapv (fn [c v] {:category (str c) :value (double v)}) cats vals)]
    (kind/vega-lite
     {:$schema "https://vega.github.io/schema/vega-lite/v5.json"
      :description "Scicloj Kindly Vega-Lite cohort bar specification"
      :title (str (:title options "Cohort Performance"))
      :width width
      :height height
      :background (:bg-hex tok)
      :data {:values rows}
      :params [{:name "cohort_brush"
                :select {:type "interval" :encodings ["x"]}}]
      :mark {:type "bar" :color (:accent-hex tok) :cornerRadiusTopLeft 3 :cornerRadiusTopRight 3}
      :encoding {:x {:field "category" :type "ordinal" :sort nil
                     :title (str (:x_label options "Cohort"))}
                 :y {:field "value" :type "quantitative"
                     :title (str (:y_label options "Value"))}}})))

(defn kindly-trend-spec
  "Build an official Scicloj Kindly `kind/vega-lite` specification map for trend + linear fit."
  [steps metrics cohorts options width height]
  (let [tok (theme-tokens options)
        rows (mapv (fn [s m c] {:step (double s) :metric (double m) :cohort (str c)})
                   steps metrics cohorts)]
    (kind/vega-lite
     {:$schema "https://vega.github.io/schema/vega-lite/v5.json"
      :description "Scicloj Kindly Vega-Lite trend and linear regression specification"
      :title (str (:title options "Selected Cohort Trend"))
      :width width
      :height height
      :background (:bg-hex tok)
      :data {:values rows}
      :layer [{:mark {:type "line" :point true :color (:accent-hex tok)}
               :encoding {:x {:field "step" :type "quantitative"}
                          :y {:field "metric" :type "quantitative"}
                          :detail {:field "cohort" :type "nominal"}}}
              {:transform [{:regression "metric" :on "step"}]
               :mark {:type "line" :color (:fit-hex tok) :strokeDash [6 4]}}]})))

;; ---------------------------------------------------------------------------
;; Java2D 2x PNG + exact logical-pixel coordmap renderers

(defn- configure-g2d! [^Graphics2D g ^double scale]
  (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
  (.setRenderingHint g RenderingHints/KEY_TEXT_ANTIALIASING RenderingHints/VALUE_TEXT_ANTIALIAS_ON)
  (.setRenderingHint g RenderingHints/KEY_STROKE_CONTROL RenderingHints/VALUE_STROKE_PURE)
  (.setRenderingHint g RenderingHints/KEY_FRACTIONALMETRICS RenderingHints/VALUE_FRACTIONALMETRICS_ON)
  (.scale g scale scale))

(defn- draw-frame!
  [^Graphics2D g tok width height
   {:keys [left right top bottom]} y-ticks map-y title subtitle x-label y-label]
  (let [width (double width)
        height (double height)
        left (double left)
        right (double right)
        top (double top)
        bottom (double bottom)]
    (.setColor g ^Color (:bg tok))
    (.fill g (Rectangle2D$Double. 0.0 0.0 width height))

    (when (seq (str title))
      (.setFont g (Font. "SansSerif" Font/BOLD 13))
      (.setColor g ^Color (:fg tok))
      (.drawString g (str title) (float left) (float 18.0)))

    (when (seq (str subtitle))
      (.setFont g (Font. "SansSerif" Font/PLAIN 10))
      (.setColor g ^Color (:muted tok))
      (.drawString g (str subtitle) (float left) (float 31.0)))

    ;; Horizontal gridlines + Y tick labels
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
              (.drawString g lbl (float (- left tw 7.0)) (float (+ py 3.5))))))))

    ;; Bottom baseline
    (.setColor g ^Color (:axis tok))
    (.setStroke g (BasicStroke. (float 1.0)))
    (.draw g (Line2D$Double. left bottom right bottom))

    (when (seq (str x-label))
      (.setFont g (Font. "SansSerif" Font/PLAIN 10))
      (let [^FontMetrics fm (.getFontMetrics g)
            s (str x-label)
            tw (.stringWidth fm s)]
        (.setColor g ^Color (:muted tok))
        (.drawString g s (float (- (* 0.5 (+ left right)) (* 0.5 tw))) (float (- height 6.0)))))

    (when (seq (str y-label))
      (.setFont g (Font. "SansSerif" Font/PLAIN 10))
      (.setColor g ^Color (:muted tok))
      (.drawString g (str y-label) (float 8.0) (float (- top 6.0))))))

(defn- extract-col [data primary fallback-idx]
  (cond
    (contains? data primary) (get data primary)
    (contains? data (name primary)) (get data (name primary))
    :else (let [ks (vec (keys data))]
            (when (< fallback-idx (count ks))
              (get data (nth ks fallback-idx))))))

(defn- render-cohort-bars! [^File file data options width height scale]
  (let [width (double width)
        height (double height)
        scale (double scale)
        cats (mapv str (or (extract-col data :category 0) []))
        vals (mapv #(double (or % 0.0)) (or (extract-col data :value 1) []))
        n (min (count cats) (count vals))]
    (when (zero? n)
      (throw (ex-info "cohort_bars requires non-empty category and value columns" {:code -32050})))
    (let [cats (subvec cats 0 n)
          vals (subvec vals 0 n)
          ;; Build Kindly Vega-Lite model (verifying Kindly metadata)
          _vl (kindly-cohort-spec cats vals options width height)
          tok (theme-tokens options)
          has-sub? (boolean (seq (str (:subtitle options ""))))
          left 58.0
          right (- width 18.0)
          top (if has-sub? 40.0 28.0)
          bottom (- height (if (seq (str (:x_label options ""))) 42.0 32.0))
          bbox {:left left :right right :top top :bottom bottom}
          x0 0.4
          x1 (+ (double n) 0.6)
          {:keys [domain ticks]} (continuous-axis (reduce min 0.0 vals) (reduce max 1.0 vals) true)
          [y0 y1] domain
          map-x (fn ^double [^double xv]
                  (+ left (* (/ (- xv x0) (- x1 x0)) (- right left))))
          map-y (fn ^double [^double yv]
                  (- bottom (* (/ (- yv y0) (- y1 y0)) (- bottom top))))
          px-w (long (Math/round (* width scale)))
          px-h (long (Math/round (* height scale)))
          img (BufferedImage. (int px-w) (int px-h) BufferedImage/TYPE_INT_ARGB)
          ^Graphics2D g (.createGraphics img)]
      (try
        (configure-g2d! g scale)
        (draw-frame! g tok width height bbox ticks map-y
                     (:title options) (:subtitle options) (:x_label options) (:y_label options))
        (.setFont g (Font. "SansSerif" Font/PLAIN 10))
        (let [^FontMetrics fm (.getFontMetrics g)
              x-ticks (mapv (fn [idx cat] {:pos (inc idx) :label cat}) (range n) cats)
              items (mapv (fn [idx cat v]
                            (let [cx (double (inc idx))
                                  xmin (- cx 0.33)
                                  xmax (+ cx 0.33)
                                  ymin 0.0
                                  ymax (double v)
                                  bl (min (map-x xmin) (map-x xmax))
                                  br (max (map-x xmin) (map-x xmax))
                                  bt (min (map-y ymin) (map-y ymax))
                                  bb (max (map-y ymin) (map-y ymax))]
                              (.setColor g ^Color (:accent tok))
                              (.fill g (Rectangle2D$Double. bl bt (max 1.0 (- br bl)) (max 1.0 (- bb bt))))
                              (.setColor g ^Color (:fg tok))
                              (let [tw (.stringWidth fm cat)]
                                (.drawString g ^String cat
                                             (float (- (map-x cx) (* 0.5 tw)))
                                             (float (+ bottom 15.0))))
                              {:index (inc idx)
                               :kind "bar"
                               :x (inc idx)
                               :y (if (== ymax (Math/rint ymax)) (long (Math/rint ymax)) ymax)
                               :xmin xmin
                               :xmax xmax
                               :ymin ymin
                               :ymax ymax
                               :bbox {:left bl :right br :top bt :bottom bb}
                               :label cat}))
                          (range n) cats vals)]
          (ImageIO/write img "png" file)
          {:width-px px-w
           :height-px px-h
           :coordmap {:width (long (Math/round width))
                      :height (long (Math/round height))
                      :panels [{:panel 1
                                :bbox bbox
                                :domain {:x [x0 x1] :y [y0 y1]}
                                :axes {:x {:kind "discrete" :ticks x-ticks}
                                       :y {:kind "continuous" :ticks ticks}}
                                :items items}]}})
        (finally
          (.dispose g))))))

(defn- render-trend-fit! [^File file data options width height scale]
  (let [width (double width)
        height (double height)
        scale (double scale)
        steps (mapv #(double (or % 0.0)) (or (extract-col data :step 0) []))
        metrics (mapv #(double (or % 0.0)) (or (extract-col data :metric 1) []))
        n (min (count steps) (count metrics))]
    (when (zero? n)
      (throw (ex-info "trend_fit requires non-empty step and metric columns" {:code -32050})))
    (let [steps (subvec steps 0 n)
          metrics (subvec metrics 0 n)
          raw-cohorts (or (:cohort data) (get data "cohort"))
          cohorts (if (and (sequential? raw-cohorts) (>= (count raw-cohorts) n))
                    (mapv str (take n raw-cohorts))
                    (vec (repeat n "All")))
          _vl (kindly-trend-spec steps metrics cohorts options width height)
          tok (theme-tokens options)
          has-sub? (boolean (seq (str (:subtitle options ""))))
          left 58.0
          right (- width 18.0)
          top (if has-sub? 40.0 28.0)
          bottom (- height (if (seq (str (:x_label options ""))) 42.0 32.0))
          bbox {:left left :right right :top top :bottom bottom}
          min-x (reduce min steps)
          max-x (reduce max steps)
          x-pad (max 0.35 (* 0.04 (max 1.0 (- max-x min-x))))
          x0 (- min-x x-pad)
          x1 (+ max-x x-pad)
          x-axis (continuous-axis min-x max-x false)
          x-ticks (filterv #(<= x0 (double (:pos %)) x1) (:ticks x-axis))
          y-axis (continuous-axis (reduce min metrics) (reduce max metrics) false)
          [y0 y1] (:domain y-axis)
          y-ticks (:ticks y-axis)
          map-x (fn ^double [^double xv]
                  (+ left (* (/ (- xv x0) (- x1 x0)) (- right left))))
          map-y (fn ^double [^double yv]
                  (- bottom (* (/ (- yv y0) (- y1 y0)) (- bottom top))))
          px-w (long (Math/round (* width scale)))
          px-h (long (Math/round (* height scale)))
          img (BufferedImage. (int px-w) (int px-h) BufferedImage/TYPE_INT_ARGB)
          ^Graphics2D g (.createGraphics img)
          pts (mapv vector steps metrics)
          fit (ols-fit pts)
          grouped (vals (group-by first (map vector cohorts steps metrics)))]
      (try
        (configure-g2d! g scale)
        (draw-frame! g tok width height bbox y-ticks map-y
                     (:title options) (:subtitle options)
                     (or (:x_label options) "Step")
                     (or (:y_label options) "Metric"))

        ;; X gridlines and tick labels
        (.setFont g (Font. "SansSerif" Font/PLAIN 10))
        (let [^FontMetrics fm (.getFontMetrics g)]
          (doseq [{:keys [pos label]} x-ticks]
            (let [px (map-x (double pos))
                  lbl (str label)
                  tw (.stringWidth fm lbl)]
              (.setColor g ^Color (:grid tok))
              (.draw g (Line2D$Double. px top px bottom))
              (.setColor g ^Color (:fg tok))
              (.drawString g lbl (float (- px (* 0.5 tw))) (float (+ bottom 15.0))))))

        ;; Cohort trajectory lines
        (let [multi? (> (count grouped) 1)]
          (.setColor g ^Color (if multi? (:accent-soft tok) (:accent tok)))
          (.setStroke g (BasicStroke. (float (if multi? 1.35 2.0))
                                      BasicStroke/CAP_ROUND BasicStroke/JOIN_ROUND))
          (doseq [rows grouped]
            (let [sorted-rows (sort-by second rows)]
              (when (>= (count sorted-rows) 2)
                (let [path (Path2D$Double.)
                      [_ sx0 sy0] (first sorted-rows)]
                  (.moveTo path (map-x (double sx0)) (map-y (double sy0)))
                  (doseq [[_ sx sy] (rest sorted-rows)]
                    (.lineTo path (map-x (double sx)) (map-y (double sy))))
                  (.draw g path))))))

        ;; OLS regression line
        (when fit
          (let [{:keys [intercept slope]} fit
                fx0 min-x
                fx1 max-x
                fy0 (+ (double intercept) (* (double slope) fx0))
                fy1 (+ (double intercept) (* (double slope) fx1))]
            (.setColor g ^Color (:fit tok))
            (.setStroke g (BasicStroke. (float 2.1) BasicStroke/CAP_ROUND BasicStroke/JOIN_ROUND
                                        (float 10.0) (float-array [6.0 4.0]) (float 0.0)))
            (.draw g (Line2D$Double. (map-x fx0) (map-y fy0) (map-x fx1) (map-y fy1)))))

        ;; Deduplicated point items + circle markers
        (.setStroke g (BasicStroke. (float 1.2)))
        (let [{:keys [items]}
              (reduce (fn [{:keys [seen items]} [xv yv]]
                        (let [k [(fmt-num xv) (fmt-num yv)]]
                          (if (contains? seen k)
                            {:seen seen :items items}
                            (let [px (map-x xv)
                                  py (map-y yv)
                                  idx (inc (count items))]
                              (.setColor g ^Color (:accent tok))
                              (.fill g (Ellipse2D$Double. (- px 3.2) (- py 3.2) 6.4 6.4))
                              {:seen (conj seen k)
                               :items (conj items {:index idx
                                                   :kind "point"
                                                   :x (if (== xv (Math/rint xv)) (long (Math/rint xv)) xv)
                                                   :y yv
                                                   :px px
                                                   :py py
                                                   :label (fmt-num xv)})}))))
                      {:seen #{} :items []}
                      pts)]
          (ImageIO/write img "png" file)
          {:width-px px-w
           :height-px px-h
           :coordmap {:width (long (Math/round width))
                      :height (long (Math/round height))
                      :panels [{:panel 1
                                :bbox bbox
                                :domain {:x [x0 x1] :y [y0 y1]}
                                :axes {:x {:kind "continuous" :ticks x-ticks}
                                       :y {:kind "continuous" :ticks y-ticks}}
                                :items items}]}})
        (finally
          (.dispose g))))))

;; ---------------------------------------------------------------------------
;; Tier 2: Offline self-contained Scicloj Kindly HTML/SVG widget

(defn- escape-html ^String [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn- render-cohort-widget-html ^String [data options ^long width ^long height]
  (let [cats (mapv str (or (extract-col data :category 0) []))
        vals (mapv #(double (or % 0.0)) (or (extract-col data :value 1) []))
        n (min (count cats) (count vals))]
    (when (zero? n)
      (throw (ex-info "cohort_interactive requires non-empty category and value columns" {:code -32050})))
    (let [cats (subvec cats 0 n)
          vals (subvec vals 0 n)
          tok (theme-tokens options)
          vl-spec (kindly-cohort-spec cats vals options width height)
          kind-kw (or (:kindly/kind (meta vl-spec)) :kind/vega-lite)
          spec-json (codec/write-json (assoc vl-spec :cloview_kind (str kind-kw)))
          payload-json (codec/write-json {:categories cats
                                          :values vals
                                          :title (str (:title options "Cohort Interactive Explorer"))
                                          :x_label (str (:x_label options "Cohort"))
                                          :y_label (str (:y_label options "Value"))
                                          :theme (select-keys tok [:dark? :bg-hex :fg-hex :muted-hex
                                                                   :grid-hex :border-hex :accent-hex :fit-hex])})]
      (str
       "<!DOCTYPE html>\n"
       "<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n"
       "<title>" (escape-html (:title options "Scicloj Kindly Widget")) "</title>\n"
       "<style>\n"
       "html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; "
       "font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; "
       "background: " (:bg-hex tok) "; color: " (:fg-hex tok) "; user-select: none; }\n"
       "#wrap { display: flex; flex-direction: column; width: 100%; height: 100%; box-sizing: border-box; padding: 8px 12px; }\n"
       "#toolbar { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 4px; font-size: 12px; }\n"
       ".title { font-weight: 600; font-size: 13px; }\n"
       ".badges { display: flex; align-items: center; gap: 6px; }\n"
       ".pill { padding: 2px 8px; border-radius: 999px; font-size: 11px; font-weight: 600; "
       "border: 1px solid " (:border-hex tok) "; background: " (if (:dark? tok) "#21262D" "#F6F8FA") "; color: " (:muted-hex tok) "; }\n"
       "button.act { cursor: pointer; padding: 2px 9px; border-radius: 6px; font-size: 11px; font-weight: 600; "
       "border: 1px solid " (:border-hex tok) "; background: " (if (:dark? tok) "#21262D" "#FFFFFF") "; color: " (:fg-hex tok) "; }\n"
       "button.act:hover { border-color: " (:accent-hex tok) "; }\n"
       "#stage { position: relative; flex: 1; min-height: 180px; }\n"
       "svg { width: 100%; height: 100%; display: block; cursor: crosshair; }\n"
       "#tip { position: absolute; pointer-events: none; display: none; padding: 5px 9px; border-radius: 6px; "
       "font-size: 11px; font-weight: 600; background: " (if (:dark? tok) "#E6EDF3" "#1F2328") "; "
       "color: " (if (:dark? tok) "#0D1117" "#FFFFFF") "; box-shadow: 0 2px 8px rgba(0,0,0,0.22); }\n"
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
       "<script type=\"application/vnd.vegalite.v5+json\" id=\"scicloj-kindly-spec\">"
       spec-json
       "</script>\n"
       "</head>\n<body>\n"
       "<div id=\"wrap\">\n"
       "  <div id=\"toolbar\">\n"
       "    <span class=\"title\" id=\"chart-title\"></span>\n"
       "    <div class=\"badges\">\n"
       "      <span class=\"pill\" id=\"sel-pill\">All cohorts</span>\n"
       "      <span class=\"pill\">Scicloj Kindly (" (escape-html (str kind-kw)) ")</span>\n"
       "      <button class=\"act\" id=\"clear-btn\" type=\"button\">Reset</button>\n"
       "    </div>\n"
       "  </div>\n"
       "  <div id=\"stage\">\n"
       "    <svg id=\"chart\" xmlns=\"http://www.w3.org/2000/svg\"></svg>\n"
       "    <div id=\"tip\"></div>\n"
       "  </div>\n"
       "</div>\n"
       "<script>\n"
       "(function() {\n"
       "  var CFG = " payload-json ";\n"
       "  var cats = CFG.categories || [];\n"
       "  var vals = CFG.values || [];\n"
       "  var tok = CFG.theme || {};\n"
       "  var selected = {};\n"
       "  var dragStart = null;\n"
       "  var dragCur = null;\n"
       "  var barRects = [];\n"
       "  var svg = document.getElementById('chart');\n"
       "  var tip = document.getElementById('tip');\n"
       "  var selPill = document.getElementById('sel-pill');\n"
       "  document.getElementById('chart-title').textContent = CFG.title || 'Cohort Explorer';\n"
       "  function selectedKeys() {\n"
       "    var out = [];\n"
       "    for (var i = 0; i < cats.length; i++) { if (selected[cats[i]]) out.push(cats[i]); }\n"
       "    return out;\n"
       "  }\n"
       "  function emit(kind) {\n"
       "    var keys = selectedKeys();\n"
       "    selPill.textContent = keys.length ? (keys.length + ' / ' + cats.length + ' selected') : 'All cohorts';\n"
       "    if (window.cloview && typeof window.cloview.postMessage === 'function') {\n"
       "      window.cloview.postMessage({source: 'scicloj', kind: keys.length ? kind : 'clear', keys: keys});\n"
       "    }\n"
       "  }\n"
       "  function mk(tag, attrs) {\n"
       "    var el = document.createElementNS('http://www.w3.org/2000/svg', tag);\n"
       "    for (var k in attrs) el.setAttribute(k, String(attrs[k]));\n"
       "    return el;\n"
       "  }\n"
       "  function draw() {\n"
       "    var r = svg.getBoundingClientRect();\n"
       "    var W = Math.max(320, r.width || " width ");\n"
       "    var H = Math.max(180, r.height || " (- height 42) ");\n"
       "    while (svg.firstChild) svg.removeChild(svg.firstChild);\n"
       "    var left = 52, right = W - 16, top = 14, bottom = H - 30;\n"
       "    var maxV = 1;\n"
       "    for (var i = 0; i < vals.length; i++) if (vals[i] > maxV) maxV = vals[i];\n"
       "    maxV = maxV * 1.08;\n"
       "    for (var t = 0; t <= 4; t++) {\n"
       "      var v = (maxV * t) / 4;\n"
       "      var py = bottom - (t / 4) * (bottom - top);\n"
       "      svg.appendChild(mk('line', {x1: left, y1: py, x2: right, y2: py, stroke: tok['grid-hex'] || '#EAEEF2', 'stroke-width': 1}));\n"
       "      var lbl = mk('text', {x: left - 7, y: py + 4, 'text-anchor': 'end', fill: tok['muted-hex'] || '#57606A', 'font-size': 10});\n"
       "      lbl.textContent = String(Math.round(v));\n"
       "      svg.appendChild(lbl);\n"
       "    }\n"
       "    var anySel = selectedKeys().length > 0;\n"
       "    var slotW = (right - left) / Math.max(1, cats.length);\n"
       "    barRects = [];\n"
       "    for (var j = 0; j < cats.length; j++) {\n"
       "      var bw = Math.max(10, slotW * 0.64);\n"
       "      var bx = left + j * slotW + (slotW - bw) * 0.5;\n"
       "      var bh = Math.max(2, (vals[j] / maxV) * (bottom - top));\n"
       "      var by = bottom - bh;\n"
       "      var isSel = !!selected[cats[j]];\n"
       "      var bar = mk('rect', {\n"
       "        x: bx, y: by, width: bw, height: bh, rx: 3,\n"
       "        fill: tok['accent-hex'] || '#0F6CBD',\n"
       "        'fill-opacity': (!anySel || isSel) ? '0.94' : '0.28',\n"
       "        stroke: isSel ? (tok['fg-hex'] || '#1F2328') : 'none',\n"
       "        'stroke-width': isSel ? 1.6 : 0,\n"
       "        'data-key': cats[j]\n"
       "      });\n"
       "      svg.appendChild(bar);\n"
       "      barRects.push({key: cats[j], val: vals[j], left: bx, right: bx + bw, top: by, bottom: bottom});\n"
       "      var xl = mk('text', {x: bx + bw * 0.5, y: bottom + 15, 'text-anchor': 'middle', fill: tok['fg-hex'] || '#1F2328', 'font-size': 10.5});\n"
       "      xl.textContent = cats[j];\n"
       "      svg.appendChild(xl);\n"
       "    }\n"
       "    if (dragStart !== null && dragCur !== null && Math.abs(dragCur - dragStart) >= 4) {\n"
       "      var rx = Math.max(left, Math.min(dragStart, dragCur));\n"
       "      var rw = Math.min(right, Math.max(dragStart, dragCur)) - rx;\n"
       "      svg.appendChild(mk('rect', {x: rx, y: top, width: rw, height: bottom - top, fill: tok['accent-hex'] || '#0F6CBD', 'fill-opacity': 0.14, stroke: tok['accent-hex'] || '#0F6CBD', 'stroke-width': 1.2}));\n"
       "    }\n"
       "  }\n"
       "  function localPos(ev) {\n"
       "    var r = svg.getBoundingClientRect();\n"
       "    return {x: ev.clientX - r.left, y: ev.clientY - r.top};\n"
       "  }\n"
       "  function hitBar(px, py) {\n"
       "    for (var i = 0; i < barRects.length; i++) {\n"
       "      var b = barRects[i];\n"
       "      if (px >= b.left && px <= b.right && py >= b.top && py <= b.bottom) return b;\n"
       "    }\n"
       "    return null;\n"
       "  }\n"
       "  svg.addEventListener('mousedown', function(ev) {\n"
       "    if (ev.button !== 0) return;\n"
       "    var p = localPos(ev);\n"
       "    dragStart = p.x;\n"
       "    dragCur = p.x;\n"
       "  });\n"
       "  window.addEventListener('mousemove', function(ev) {\n"
       "    var p = localPos(ev);\n"
       "    if (dragStart !== null) { dragCur = p.x; draw(); return; }\n"
       "    var h = hitBar(p.x, p.y);\n"
       "    if (h) {\n"
       "      tip.style.display = 'block';\n"
       "      tip.textContent = h.key + ': ' + Math.round(h.val * 10) / 10;\n"
       "      tip.style.left = Math.min(svg.clientWidth - 110, Math.max(4, p.x + 10)) + 'px';\n"
       "      tip.style.top = Math.max(4, p.y - 28) + 'px';\n"
       "    } else {\n"
       "      tip.style.display = 'none';\n"
       "    }\n"
       "  });\n"
       "  window.addEventListener('mouseup', function(ev) {\n"
       "    if (dragStart === null) return;\n"
       "    var p = localPos(ev);\n"
       "    var x0 = Math.min(dragStart, p.x), x1 = Math.max(dragStart, p.x);\n"
       "    var dragged = (x1 - x0) >= 6;\n"
       "    dragStart = null; dragCur = null;\n"
       "    if (dragged) {\n"
       "      selected = {};\n"
       "      for (var i = 0; i < barRects.length; i++) {\n"
       "        var b = barRects[i];\n"
       "        if (b.right >= x0 && b.left <= x1) selected[b.key] = true;\n"
       "      }\n"
       "      draw();\n"
       "      emit('brush');\n"
       "    } else {\n"
       "      var h = hitBar(p.x, p.y);\n"
       "      if (h) {\n"
       "        if (selected[h.key]) delete selected[h.key]; else selected[h.key] = true;\n"
       "        draw();\n"
       "        emit('select');\n"
       "      } else if (selectedKeys().length > 0) {\n"
       "        selected = {};\n"
       "        draw();\n"
       "        emit('clear');\n"
       "      }\n"
       "    }\n"
       "  });\n"
       "  document.getElementById('clear-btn').addEventListener('click', function() {\n"
       "    selected = {};\n"
       "    draw();\n"
       "    emit('clear');\n"
       "  });\n"
       "  window.addEventListener('resize', draw);\n"
       "  window.cloview.onHostData(function(d) {\n"
       "    if (d && d.clear_selection) {\n"
       "      selected = {};\n"
       "      selPill.textContent = 'All cohorts';\n"
       "      draw();\n"
       "    }\n"
       "  });\n"
       "  window.__sciclojSelectKeys = function(keys, kind) {\n"
       "    selected = {};\n"
       "    for (var i = 0; i < (keys || []).length; i++) selected[keys[i]] = true;\n"
       "    draw();\n"
       "    emit(kind || 'select');\n"
       "  };\n"
       "  draw();\n"
       "})();\n"
       "</script>\n</body>\n</html>\n"))))

;; ---------------------------------------------------------------------------
;; JSON-RPC 2.0 protocol handlers

(defn- result-msg [id res]
  {:jsonrpc "2.0" :id id :result res})

(defn- error-msg
  ([id code message]
   {:jsonrpc "2.0" :id id :error {:code code :message (str message)}})
  ([id code message data]
   {:jsonrpc "2.0" :id id :error {:code code :message (str message) :data data}}))

(defn- pos-num? [x]
  (and (number? x) (pos? (double x))))

(defn- handle-plot-render [id params]
  (cond
    (not (map? params))
    (error-msg id -32602 "params must be an object")

    (not (and (string? (:plot params)) (not (str/blank? (:plot params)))))
    (error-msg id -32602 "params.plot must be the name of a plot (a string)")

    (not (contains? (set plot-names) (:plot params)))
    (error-msg id -32602 (str "unknown plot '" (:plot params) "'") {:plots plot-names})

    (some (fn [k] (and (some? (get params k)) (not (pos-num? (get params k)))))
          [:width :height :scale])
    (error-msg id -32602 "params.width, params.height and params.scale must be positive numbers")

    (and (some? (:format params)) (not= "png" (:format params)))
    (error-msg id -32602 "Scicloj backend supports format \"png\"")

    :else
    (let [plot-name (:plot params)
          width (double (or (:width params) 640))
          height (double (or (:height params) 360))
          scale (double (or (:scale params) 2))
          stem (sanitize-stem (:tag params) plot-name)
          n (swap! counter inc)
          out (io/file (out-dir) (str stem "-" (current-pid) "-" n ".png"))
          t0 (System/nanoTime)]
      (try
        (let [{:keys [width-px height-px coordmap]}
              (case plot-name
                "cohort_bars" (render-cohort-bars! out (or (:data params) {}) (or (:options params) {})
                                                   width height scale)
                "trend_fit" (render-trend-fit! out (or (:data params) {}) (or (:options params) {})
                                               width height scale))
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
          (error-msg id -32050 (or (.getMessage e) (str e)) {:plot plot-name}))))))

(defn- handle-widget-render [id params]
  (cond
    (not (map? params))
    (error-msg id -32602 "params must be an object")

    (not (and (string? (:widget params)) (not (str/blank? (:widget params)))))
    (error-msg id -32602 "params.widget must be the name of a widget (a string)")

    (not (contains? (set widget-names) (:widget params)))
    (error-msg id -32602 (str "unknown widget '" (:widget params) "'") {:widgets widget-names})

    (some (fn [k] (and (some? (get params k)) (not (pos-num? (get params k)))))
          [:width :height])
    (error-msg id -32602 "params.width and params.height must be positive numbers")

    :else
    (let [wname (:widget params)
          width (long (Math/round (double (or (:width params) 640))))
          height (long (Math/round (double (or (:height params) 360))))
          stem (str "widget-" (sanitize-stem (:tag params) wname))
          n (swap! counter inc)
          out (io/file (out-dir) (str stem "-" (current-pid) "-" n ".html"))
          t0 (System/nanoTime)]
      (try
        (let [html (render-cohort-widget-html (or (:data params) {}) (or (:options params) {}) width height)
              _ (spit out html :encoding "UTF-8")
              ms (long (Math/round (/ (- (System/nanoTime) t0) 1000000.0)))
              path (forward-slashes out)]
          (forget-old-files! stem path)
          (result-msg id {:path path
                          :widget wname
                          :format "html"
                          :width width
                          :height height
                          :ms ms}))
        (catch clojure.lang.ExceptionInfo e
          (.delete out)
          (error-msg id (or (:code (ex-data e)) -32050) (ex-message e) {:widget wname}))
        (catch Throwable e
          (.delete out)
          (error-msg id -32050 (or (.getMessage e) (str e)) {:widget wname}))))))

(defn -main [& _]
  (let [utf8 StandardCharsets/UTF_8
        in-rdr (BufferedReader. (InputStreamReader. System/in utf8))
        out-wr (BufferedWriter. (OutputStreamWriter. System/out utf8))
        send! (fn [msg]
                (let [^String line (codec/write-json msg)]
                  (.write out-wr line)
                  (.write out-wr "\n")
                  (.flush out-wr)))]
    (binding [*out* *err*]
      (loop []
        (when-some [raw-line (.readLine in-rdr)]
          (let [line (str/trim raw-line)]
            (if (str/blank? line)
              (recur)
              (let [parsed (try [::ok (codec/read-json line {:keywordize? true})]
                                (catch Throwable _ [::err nil]))]
                (if (= ::err (first parsed))
                  (do (send! (error-msg nil -32700 "parse error"))
                      (recur))
                  (let [msg (second parsed)
                        method (:method msg)
                        id (:id msg)
                        params (if (contains? msg :params) (:params msg) {})]
                    (cond
                      (or (nil? method) (nil? id))
                      (recur)

                      (= "$/initialize" method)
                      (do (send! (result-msg id {:protocol protocol-version
                                                 :name "analytics-scicloj"
                                                 :version server-version
                                                 :methods ["plot/render" "plot/list" "widget/render" "widget/list"]
                                                 :engine "Scicloj Kindly + Java2D"}))
                          (recur))

                      (= "$/ping" method)
                      (do (send! (result-msg id "pong"))
                          (recur))

                      (= "$/shutdown" method)
                      (do (send! (result-msg id nil))
                          (System/exit 0))

                      (= "plot/list" method)
                      (do (send! (result-msg id plot-names))
                          (recur))

                      (= "widget/list" method)
                      (do (send! (result-msg id widget-names))
                          (recur))

                      (= "plot/render" method)
                      (do (send! (handle-plot-render id params))
                          (recur))

                      (= "widget/render" method)
                      (do (send! (handle-widget-render id params))
                          (recur))

                      :else
                      (do (send! (error-msg id -32601 (str "unknown method " method)))
                          (recur)))))))))))))
