(ns cloview.examples.tasks
  "Babashka task implementations for cloview-examples' bb.edn (run from the repo root).

  The CLR and Flutter helpers are cloview-core's (cloview.tasks), loaded from the sibling
  checkout ../cloview-core (bb.edn :paths); this namespace adds the apps' folders and the
  benchmark checkers. Nothing here writes into the cloview-core checkout: the WPF host is
  built from a copy of its template under target/.

  The PowerShell harness (verify/run-windows-checks.ps1) implements the same steps
  without requiring babashka; keep the two in sync (source dirs, paths)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def core-root
  "The cloview-core checkout: a sibling of this repository (README, \"Getting started\")."
  "../cloview-core")

(when-not (fs/exists? (fs/path core-root "verify" "bb" "cloview" "tasks.clj"))
  (throw (ex-info (str "cloview-core not found at " (fs/absolutize core-root) ". Clone it next to "
                       "this repository: git clone https://github.com/echojustus/cloview-core ../cloview-core")
                  {:core-root core-root})))

(require '[cloview.tasks :as t])

;; ---------------------------------------------------------------------------
;; CLR: staging and the host

(def app-clr-dirs
  "The apps' CLR sources (shared code, its tests, WPF entry points)."
  ["apps/fitness/shared/src" "apps/fitness/shared/test" "apps/fitness/wpf/src"
   "apps/quant/shared/src" "apps/quant/shared/test" "apps/quant/wpf/src"
   "apps/analytics/shared/src" "apps/analytics/shared/test" "apps/analytics/wpf/src"
   "apps/fund/shared/src" "apps/fund/shared/test" "apps/fund/wpf/src"
   "apps/netledger/shared/src" "apps/netledger/shared/test" "apps/netledger/wpf/src"])

(def clr-source-dirs
  "Everything CloViewHost needs: cloview-core's module sources and verification helpers
  (its CLR source folders without tests and examples), then the apps'. Keep in sync with
  $sourceDirs in verify/run-windows-checks.ps1."
  (vec (concat (for [d t/clr-source-dirs
                     :when (not (or (str/starts-with? d "examples/") (str/ends-with? d "/test")))]
                 (str core-root "/" d))
               app-clr-dirs)))

(defn wpf-sync! [] (t/wpf-sync! clr-source-dirs))

(def host-project-dir "target/clr-host-project")

(defn wpf-build!
  "Copy cloview-core's CloViewHost template (CloViewHost.csproj, Program.cs) to
  target/clr-host-project and build it into target/clr-host, bundling target/clr-src."
  []
  (fs/create-dirs host-project-dir)
  (doseq [f ["CloViewHost.csproj" "Program.cs"]]
    (fs/copy (fs/path core-root "modules" "wpf" "host-template" f) (fs/path host-project-dir f)
             {:replace-existing true}))
  (t/wpf-build! (str (fs/path host-project-dir "CloViewHost.csproj"))
                (str "-p:CloViewSrcDir=" (fs/absolutize t/clr-src))))

(defn wpf-run! [& args] (apply t/wpf-run! args))

(defn extract-backend-opt
  "Strip `--backend <r|scicloj|python>` or `--backend=<r|scicloj|python>` from `args`,
  returning `{:backend <string-or-nil> :extra-env <map-or-nil> :args <remaining-vec>}` so
  both `clojure` and `CloViewHost.exe` receive `CLOVIEW_BACKEND` in their environment
  without passing unknown CLI flags to `CloViewHost.exe`."
  [args]
  (loop [xs (seq args)
         found nil
         kept []]
    (if-some [[a & more] xs]
      (let [s (str a)]
        (cond
          (and (= "--backend" s) (seq more))
          (recur (rest more) (str (first more)) kept)

          (str/starts-with? s "--backend=")
          (recur more (subs s (count "--backend=")) kept)

          :else
          (recur more found (conj kept s))))
      {:backend found
       :extra-env (when (seq found) {"CLOVIEW_BACKEND" found})
       :args kept})))

(defn- wpf-run-backend-ns!
  "Launch `main-ns` in `CloViewHost`, translating `--backend <id>` into
  `CLOVIEW_BACKEND` and forwarding remaining host flags (such as `--repl 5555`)."
  [main-ns raw-args]
  (let [{:keys [extra-env args]} (extract-backend-opt raw-args)
        exe (str (fs/path t/host-out (if t/windows? "CloViewHost.exe" "CloViewHost")))
        cmd (if (fs/exists? exe) [exe] ["dotnet" (str (fs/path t/host-out "CloViewHost.dll"))])
        full-cmd (concat cmd ["--src" (str (fs/absolutize t/clr-src)) "--ns" main-ns] args)]
    (if (seq extra-env)
      (apply p/shell {:extra-env extra-env} full-cmd)
      (apply p/shell full-cmd))))

(defn wpf-run-analytics!
  "Launch `analytics.wpf.main` in `CloViewHost`, translating `--backend <id>` into
  `CLOVIEW_BACKEND` and forwarding remaining host flags (such as `--repl 5555`)."
  [& raw-args]
  (wpf-run-backend-ns! "analytics.wpf.main" raw-args))

(defn wpf-run-fund!
  "Launch `fund.wpf.main` in `CloViewHost`, translating `--backend <id>` into
  `CLOVIEW_BACKEND` and forwarding remaining host flags (such as `--repl 5555`)."
  [& raw-args]
  (wpf-run-backend-ns! "fund.wpf.main" raw-args))

;; ---------------------------------------------------------------------------
;; Go (Stage 4A NetLedger zero-CGO Mode B daemon)

(defn- resolve-go-env
  "Build a clean Go toolchain environment map:
    - dynamically repairs stale GOROOT when `<GOROOT>/pkg/tool` does not exist by deriving
      the parent of `bin/go[.exe]` on PATH;
    - enforces `CGO_ENABLED=0`;
    - isolates GOPATH and GOCACHE under `V:\\Packages\\Golang` when present on Windows."
  [go-bin]
  (let [cur-goroot (System/getenv "GOROOT")
        valid-goroot? (and (not (str/blank? cur-goroot))
                           (fs/exists? (fs/path cur-goroot "pkg" "tool")))
        derived-goroot (when-not valid-goroot?
                         (some-> go-bin fs/real-path fs/parent fs/parent str))
        v-pkg-root "V:\\Packages\\Golang"
        has-v-pkg? (and t/windows? (fs/exists? v-pkg-root))]
    (cond-> {"CGO_ENABLED" "0"}
      (seq derived-goroot) (assoc "GOROOT" derived-goroot)
      has-v-pkg? (assoc "GOPATH" v-pkg-root
                        "GOCACHE" (str v-pkg-root "\\cache")))))

(defn netledger-backend-build!
  "Compile `apps/netledger/backend/go/cmd/netledgerd` with `CGO_ENABLED=0` into
  `apps/netledger/backend/out/netledgerd.exe` on Windows (`netledgerd` on POSIX).
  When `run-go-tests?` is true, runs `go test ./...` first."
  ([] (netledger-backend-build! false))
  ([run-go-tests?]
   (let [go-bin (or (some-> (fs/which "go") str)
                    (when (and t/windows? (fs/exists? "C:\\Program Files\\Go\\bin\\go.exe"))
                      "C:\\Program Files\\Go\\bin\\go.exe"))]
     (when-not go-bin
       (throw (ex-info "Go toolchain (`go`) not found on PATH. Install Go 1.22+ to build netledgerd." {})))
     (let [go-dir (str (fs/absolutize "apps/netledger/backend/go"))
           out-dir (fs/absolutize "apps/netledger/backend/out")
           _ (fs/create-dirs out-dir)
           bin-name (if t/windows? "netledgerd.exe" "netledgerd")
           out-bin (str (fs/path out-dir bin-name))
           extra-env (resolve-go-env go-bin)]
       (when run-go-tests?
         (p/shell {:dir go-dir :extra-env extra-env} go-bin "test" "./..."))
       (p/shell {:dir go-dir :extra-env extra-env} go-bin "build" "-o" out-bin "./cmd/netledgerd")
       out-bin))))

;; ---------------------------------------------------------------------------
;; Flutter

(def flutter-apps
  "Flutter projects of the apps (the shared tests are copied into test/: cljd test only
  discovers namespaces inside the project folder)."
  {"fitness" {:example "apps/fitness/flutter" :dir "target/flutter-fitness"
              :extra-tests ["apps/fitness/shared/test"]}
   "quant" {:example "apps/quant/flutter" :dir "target/flutter-quant"
            :extra-tests ["apps/quant/shared/test"]}})

(defn flutter-prepare! [app]
  (t/flutter-prepare! (or (get flutter-apps app)
                          (throw (ex-info (str "unknown Flutter app " app) {:apps (keys flutter-apps)})))))

(defn check-flutter! [] (t/check-flutter!))

;; ---------------------------------------------------------------------------
;; Fitness benchmark: Python oracle checks (benchmarks/fitness-baseline/tools)

(def fitness-baseline "benchmarks/fitness-baseline")

(defn fitness-check!
  "Run the baseline's own tools: package integrity, fixture consistency and, for every
  envelope given (paths relative to the repo root), the --observed comparison.
  Returns false when a check failed; prints why when Python is missing."
  [& envelopes]
  (if-some [py (t/python)]
    (let [run (fn [& args]
                ;; -X utf8: under -I Python ignores PYTHONUTF8 / PYTHONIOENCODING
                (zero? (:exit (apply p/shell {:dir fitness-baseline :continue true}
                                     (concat py ["-I" "-X" "utf8"] args)))))
          base-ok (and (run "tools/check_package.py") (run "tools/check_fixtures.py"))
          observed-ok (every? (fn [e] (run "tools/check_fixtures.py" "--observed"
                                           (str (fs/absolutize e))))
                              envelopes)]
      (and base-ok observed-ok))
    (do (println "Python 3.7+ not found: skipping benchmarks/fitness-baseline/tools checks"
                 "(the Clojure oracle comparison above still ran).")
        true)))
