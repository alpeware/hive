(ns bitecho.hive.unification-metrics
  "Deterministic Unification Sweep Metrics & Baseline Ledger Tool (`UNIFICATION IV`).

   Measures all 6 metrics from `plans/unification-sweep-cadence-metrics-2026-12-04.md`
   across the 7 tracked repositories (`bitecho`, `hive`, `mealy`, `clj-einsum`,
   `clj-datachannel`, `clj-datalog`, `clj-web`):
   1. Code removed (net LOC delta vs baseline SHA, excluding generated/bundle artifacts)
      plus deterministic `feat:` / `feat(...):` commit counter (`X = 50` trigger check)
   2. Core primitive count (AST-counted public `.cljc`/core defs: data specs, protocols/types,
      public fns, defmethods + platform-interop audit inside `.cljc`)
   3. Core vs Shell LOC (across all 7 repos + flagship Bitecho shell/core breakdown)
   4. Global node state size (cold-boot `init-light-state` + post-exercise Fressian/EDN size & keys)
   5. Stateful atoms (`atom` / `volatile!` creation sites & mutation call sites via `clj-kondo` AST)
   6. Pure vs side-effecting function ratio (AST impurity + transitive call-graph closure)"
  (:require [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            [bitecho.hive.cli :as cli]
            [bitecho.hub.dispatch :as hub-dispatch]
            [bitecho.hub.persistence :as hub-persistence]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.pprint :as pp]
            [clojure.string :as str])
  (:import (java.io File)))

(def ^:const tracked-repos
  "Canonical ordered list of tracked repositories under the periodic sweep process."
  ["bitecho" "hive" "mealy" "clj-einsum" "clj-datachannel" "clj-datalog" "clj-web"])

(def ^:const default-feat-threshold
  "Consented primary feature-commit trigger threshold (`X = 50`)."
  50)

;; =============================================================================
;; 1. Pure Classification, LOC, Git Parsing, & AST Analyzers
;; =============================================================================

(def ^:private source-extensions
  #{".clj" ".cljc" ".cljs"})

(defn source-file?
  "Returns true if relative path `rel-path` is a tracked Clojure/CLJS source file inside `src/`."
  [rel-path]
  (let [p (str/replace (str (or rel-path "")) "\\" "/")]
    (and (or (str/starts-with? p "src/")
             (= "build.clj" p))
         (some #(str/ends-with? p %) source-extensions)
         (not (str/includes? p "/.cpcache/"))
         (not (str/includes? p "/target/"))
         (not (str/includes? p "/node_modules/"))
         (not (str/includes? p "/dist/")))))

(defn generated-or-bundle-path?
  "Returns true if `rel-path` is a generated artifact, cache, or compiled JS bundle
   excluded from net LOC delta (`Metric 1`)."
  [rel-path]
  (let [p (str/replace (str (or rel-path "")) "\\" "/")]
    (boolean
     (or (str/starts-with? p "dist/")
         (str/starts-with? p "target/")
         (str/starts-with? p ".cpcache/")
         (str/starts-with? p "node_modules/")
         (str/starts-with? p ".shadow-cljs/")
         (str/includes? p "/dist/")
         (str/includes? p "/target/")
         (str/includes? p "/node_modules/")
         (str/ends-with? p ".cjs")
         (str/ends-with? p ".bundle.js")
         (str/ends-with? p ".min.js")
         (str/ends-with? p ".wasm")))))

(def ^:private hive-shell-files
  #{"src/bitecho/hive/agent_runner.clj"
    "src/bitecho/hive/bindings.clj"
    "src/bitecho/hive/browser_storage.cljs"
    "src/bitecho/hive/checkpoint_shell.clj"
    "src/bitecho/hive/devnet_storage.clj"
    "src/bitecho/hive/ingress.clj"
    "src/bitecho/hive/kv.clj"
    "src/bitecho/hive/main.clj"
    "src/bitecho/hive/preflight_worker.clj"
    "src/bitecho/hive/query_cli.clj"
    "src/bitecho/hive/stack.clj"
    "src/bitecho/hive/trace.clj"
    "src/bitecho/hive/trace_viz.clj"
    "src/bitecho/hive/twin_adversarial_shell.clj"
    "src/bitecho/hive/twin_runner.clj"
    "src/bitecho/hive/unification_metrics.clj"
    "src/bitecho/hive/vopr_link.clj"})

(def ^:private clj-web-pure-files
  #{"src/web/acme/jws.clj"
    "src/web/cluster/protocol.clj"
    "src/web/dns/codec.clj"
    "src/web/http/content.clj"
    "src/web/http/ratelimit.clj"
    "src/web/smtp/session.clj"})

(defn classify-file-role
  "Deterministically classifies `rel-path` in `repo-name` as `:core` or `:shell`.
   Enforces strict classification: platform entrypoints, `.cljs` mains, `shell/` dirs,
   JVM runtime/IO wrappers, and Hive runners/scenarios count as `:shell`."
  [repo-name rel-path]
  (let [p (str/replace (str (or rel-path "")) "\\" "/")]
    (cond
      (= "build.clj" p) :shell
      (str/ends-with? p ".cljs") :shell
      (str/includes? p "/shell/")
      (if (str/ends-with? p ".cljc")
        ;; Pure state machines placed under shell/ (e.g. bitecho.shell.browser)
        :core
        :shell)

      (contains? #{"src/bitecho/node_main.cljs"
                   "src/bitecho/full_node_main.cljs"
                   "src/bitecho/browser_main.cljs"
                   "src/bitecho/main.clj"} p)
      :shell

      (= repo-name "hive")
      (if (or (contains? hive-shell-files p)
              (str/starts-with? p "src/bitecho/hive/scenarios/"))
        :shell
        :core)

      (= repo-name "mealy")
      (if (or (str/starts-with? p "src/mealy/runtime/jvm/")
              (= p "src/mealy/sandbox/bwrap.clj"))
        :shell
        :core)

      (= repo-name "clj-datachannel")
      (if (= p "src/datachannel/nio.clj") :shell :core)

      (= repo-name "clj-web")
      (if (contains? clj-web-pure-files p) :core :shell)

      (= repo-name "clj-einsum")
      (if (or (str/starts-with? p "src/tools/")
              (str/starts-with? p "src/experiments/")
              (str/includes? p "/runtime/")
              (str/ends-with? p "/runner.clj")
              (str/ends-with? p "isolated_runner.clj"))
        :shell
        :core)

      (str/ends-with? p ".cljc") :core
      :else :shell)))

(defn count-lines-in-text
  "Counts physical lines in string `s` matching `wc -l` semantics."
  [^String s]
  (if (empty? s)
    0
    (let [n (count s)
          nl-count (loop [i 0 acc 0]
                     (if (< i n)
                       (recur (inc i) (if (= \newline (.charAt s i)) (inc acc) acc))
                       acc))]
      (if (= \newline (.charAt s (dec n)))
        nl-count
        (inc nl-count)))))

(defn parse-git-numstat
  "Parses `git diff --numstat` output lines into `{:added :removed :net-removed :files}`,
   filtering out binary (`-`) and generated/bundle paths."
  [numstat-output]
  (reduce
   (fn [acc line]
     (let [trimmed (str/trim (str line))]
       (if (str/blank? trimmed)
         acc
         (let [[add-s del-s & rest-parts] (str/split trimmed #"\t")
               path (str/join "\t" rest-parts)]
           (if (or (str/blank? path)
                   (generated-or-bundle-path? path)
                   (= "-" add-s)
                   (= "-" del-s))
             acc
             (let [a (parse-long add-s)
                   d (parse-long del-s)]
               (if (and a d)
                 (-> acc
                     (update :added + a)
                     (update :removed + d)
                     (update :net-removed + (- d a))
                     (update :files inc))
                 acc)))))))
   {:added 0 :removed 0 :net-removed 0 :files 0}
   (str/split-lines (or numstat-output ""))))

(def ^:private fn-defined-by-names
  #{"defn" "defn-" "defmethod"})

(def ^:private protocol-type-defined-by-names
  #{"defprotocol" "defrecord" "deftype" "defmulti"})

(def ^:private data-def-defined-by-names
  #{"def" "defonce"})

(def ^:private impure-core-names
  #{"atom" "volatile!" "swap!" "reset!" "vreset!" "vswap!"
    "alter" "commute" "ref-set" "send" "send-off" "send-via"
    "deliver" "promise" "future" "future-call" "agent"
    "spit" "slurp" "println" "prn" "print" "printf" "flush"
    "shutdown-agents" "read-line" "load-file" "require" "alter-var-root"})

(def ^:private impure-target-namespaces
  #{"clojure.java.io"
    "clojure.java.shell"
    "clojure.core.async"
    "cljs.core.async"})

(def ^:private impure-java-class-prefixes
  ["java.io."
   "java.nio.file."
   "java.net."
   "java.lang.System"
   "java.lang.Runtime"
   "java.lang.ProcessBuilder"
   "java.util.concurrent."
   "javax.net."])

(def ^:private impure-interop-names
  #{"js/require" "js/fetch" "js/setTimeout" "js/clearTimeout"
    "js/setInterval" "js/clearInterval" "js/process" "js/console"
    "js/Buffer" "js/WebSocket" "js/XMLHttpRequest" "js/localStorage"
    "System/currentTimeMillis" "System/nanoTime" "System/getenv"
    "System/exit" "System/setProperty" "Thread/sleep"
    "Files/readAllBytes" "Files/write" "Files/createDirectories"
    "Files/exists" "Files/deleteIfExists" "Files/move"
    "Math/random" "js/Math.random" "js/Date.now"})

(defn- defined-by-kind
  [vdef]
  (let [db (some-> (:defined-by vdef) name)]
    (cond
      (contains? fn-defined-by-names db) :fn
      (contains? protocol-type-defined-by-names db) :protocol-or-type
      (contains? data-def-defined-by-names db) :data-def
      :else :other)))

(defn- direct-impure-usage?
  [usage]
  (let [to-ns (some-> (:to usage) str)
        nm (some-> (:name usage) str)
        full-nm (when (:name usage) (str (:name usage)))]
    (or (and (contains? #{"clojure.core" "cljs.core"} to-ns)
             (contains? impure-core-names nm))
        (contains? impure-target-namespaces to-ns)
        (contains? impure-interop-names full-nm)
        (contains? impure-interop-names nm)
        (and (some-> (:name usage) namespace (= "js"))
             (or (str/includes? nm "console")
                 (str/includes? nm "process")
                 (str/includes? nm "fs")
                 (str/includes? nm "http")
                 (str/includes? nm "Date")))
        (some #(str/starts-with? (str to-ns ".") %) impure-java-class-prefixes))))

(defn- impure-java-class?
  [jusage]
  (let [cls (str (or (:class jusage) ""))]
    (boolean (some #(str/starts-with? cls %) impure-java-class-prefixes))))

(defn analyze-ast-metrics
  "Pure analyzer over a `clj-kondo.core/run!` `:analysis` map + `file->role` (`{abs-path :core|:shell}`).
   Computes exact AST counts for:
   - Metric 2 (`:primitives`): public core abstractions + `.cljc` core interop audit
   - Metric 5 (`:atoms`): `atom`/`volatile!` creation sites & mutation call sites (`core` vs `shell`)
   - Metric 6 (`:purity`): pure vs side-effecting functions via direct impurity + call-graph closure"
  [analysis file->role]
  (let [vdefs (vec (keep (fn [d]
                           (when-let [role (get file->role (:filename d))]
                             (assoc d :role role :kind (defined-by-kind d))))
                         (:var-definitions analysis)))
        vusages (vec (filter #(contains? file->role (:filename %))
                             (:var-usages analysis)))
        jusages (vec (filter #(contains? file->role (:filename %))
                             (:java-class-usages analysis)))
        ;; Deduplicate .cljc var-definitions across :clj / :cljs analysis passes by [ns name filename row]
        unique-defs (->> vdefs
                         (group-by (fn [d] [(:ns d) (:name d) (:filename d) (:row d)]))
                         (vals)
                         (mapv first))
        ;; Atom / volatile! creation sites (ast var-usages where name in #{atom volatile!})
        atom-usages (->> vusages
                         (filter (fn [u]
                                   (and (contains? #{"atom" "volatile!"} (some-> (:name u) name))
                                        (contains? #{"clojure.core" "cljs.core"} (some-> (:to u) str)))))
                         ;; Dedupe .cljc dual-pass usages by [filename row col]
                         (group-by (fn [u] [(:filename u) (:row u) (:col u)]))
                         (vals)
                         (mapv first))
        atom-mutations (->> vusages
                            (filter (fn [u]
                                      (and (contains? #{"swap!" "reset!" "vreset!" "vswap!"} (some-> (:name u) name))
                                           (contains? #{"clojure.core" "cljs.core"} (some-> (:to u) str)))))
                            (group-by (fn [u] [(:filename u) (:row u) (:col u)]))
                            (vals)
                            (mapv first))
        atoms-by-role (frequencies (map #(get file->role (:filename %)) atom-usages))
        ;; Core primitive inventory (public defs inside :core files)
        public-core-defs (filterv (fn [d] (and (= :core (:role d)) (not (:private d)))) unique-defs)
        core-kinds (frequencies (map :kind public-core-defs))
        core-namespaces (count (set (map :ns (filter #(= :core (:role %)) unique-defs))))
        ;; Function purity classification with transitive call-graph fixed point
        fn-defs (filterv #(= :fn (:kind %)) unique-defs)
        fn-by-key (into {} (map (fn [d] [[(:ns d) (:name d)] d])) fn-defs)
        ;; Map enclosing fn ranges for java-class-usages lacking :from-var
        fn-ranges-by-file (group-by :filename fn-defs)
        enclosing-fn (fn [filename row]
                       (some (fn [d]
                               (when (and (<= (long (or (:row d) 0)) (long (or row -1)))
                                          (<= (long (or row -1)) (long (or (:end-row d) 0))))
                                 [(:ns d) (:name d)]))
                             (get fn-ranges-by-file filename)))
        usages-by-caller (group-by (fn [u] [(:from u) (:from-var u)]) vusages)
        direct-impure-java-fns
        (into #{}
              (keep (fn [ju]
                      (when (impure-java-class? ju)
                        (enclosing-fn (:filename ju) (:row ju)))))
              jusages)
        seed-impure-fns
        (into direct-impure-java-fns
              (keep (fn [[k d]]
                      (let [us (get usages-by-caller k)]
                        (when (or (str/ends-with? (name (:name d)) "!")
                                  (some direct-impure-usage? us))
                          k))))
              fn-by-key)
        edges-by-callee
        (reduce (fn [m u]
                  (let [caller [(:from u) (:from-var u)]
                        callee [(:to u) (:name u)]]
                    (if (and (contains? fn-by-key caller)
                             (contains? fn-by-key callee)
                             (not= caller callee))
                      (update m callee (fnil conj #{}) caller)
                      m)))
                {}
                vusages)
        impure-fns
        (loop [impure seed-impure-fns
               frontier (vec seed-impure-fns)]
          (if (empty? frontier)
            impure
            (let [cur (peek frontier)
                  callers (remove impure (get edges-by-callee cur))]
              (recur (into impure callers)
                     (into (pop frontier) callers)))))
        core-cljc-interop-fns
        (->> fn-defs
             (filter (fn [d]
                       (and (= :core (:role d))
                            (str/ends-with? (str (:filename d)) ".cljc")
                            (contains? impure-fns [(:ns d) (:name d)]))))
             (count))
        shell-fn-defs
        (->> fn-defs
             (filter (fn [d]
                       (let [nm (name (:name d))]
                         (and (= :shell (:role d))
                              (not= "-main" nm)
                              (not (str/starts-with? nm "->"))
                              (not (str/starts-with? nm "map->")))))))
        shell-dup-clusters
        (->> shell-fn-defs
             (group-by (comp name :name))
             (keep (fn [[fn-name defs]]
                     (let [distinct-files (set (map :filename defs))]
                       (when (>= (count distinct-files) 2)
                         (let [locs (map (fn [d]
                                           (let [r (long (or (:row d) 0))
                                                 er (long (or (:end-row d) r))]
                                             (max 1 (inc (- er r)))))
                                         defs)
                               tot-loc (reduce + 0 locs)
                               min-loc (apply min locs)
                               rel-files (->> defs
                                              (map #(let [p (str (:filename %))]
                                                      (last (str/split p #"/src/"))))
                                              (distinct)
                                              (sort)
                                              (vec))]
                           {:fn-name fn-name
                            :occurrences (count distinct-files)
                            :def-instances (count defs)
                            :total-loc tot-loc
                            :redundant-loc (max 0 (- tot-loc min-loc))
                            :files rel-files})))))
             (sort-by (juxt (comp - :redundant-loc) (comp - :occurrences) :fn-name))
             (vec))
        shell-diet-debt
        {:duplicate-fn-names (count shell-dup-clusters)
         :duplicate-def-instances (reduce + 0 (map :def-instances shell-dup-clusters))
         :redundant-def-instances (reduce + 0 (map #(max 0 (dec (long (:occurrences %)))) shell-dup-clusters))
         :duplicate-total-loc (reduce + 0 (map :total-loc shell-dup-clusters))
         :redundant-loc-estimate (reduce + 0 (map :redundant-loc shell-dup-clusters))
         :top-duplicates (vec (take 15 shell-dup-clusters))}
        tally-purity
        (fn [defs]
          (let [tot (count defs)
                eff (count (filter #(contains? impure-fns [(:ns %) (:name %)]) defs))
                pure (- tot eff)]
            {:total-fns tot
             :pure-fns pure
             :effecting-fns eff
             :pure-pct (if (pos? tot)
                         (/ (Math/round (* 1000.0 (/ (double pure) tot))) 10.0)
                         100.0)}))]
    {:primitives {:total-public-core-defs (count public-core-defs)
                  :core-namespaces core-namespaces
                  :public-fns (long (get core-kinds :fn 0))
                  :data-defs (long (get core-kinds :data-def 0))
                  :protocols-types (long (get core-kinds :protocol-or-type 0))
                  :other-defs (long (+ (get core-kinds :other 0)))
                  :core-cljc-interop-flagged-fns core-cljc-interop-fns}
     :atoms {:total (count atom-usages)
             :core (long (get atoms-by-role :core 0))
             :shell (long (get atoms-by-role :shell 0))
             :mutation-sites (count atom-mutations)}
     :purity {:all (tally-purity fn-defs)
              :core (tally-purity (filterv #(= :core (:role %)) fn-defs))
              :shell (tally-purity (filterv #(= :shell (:role %)) fn-defs))}
     :shell-diet-debt shell-diet-debt}))

;; =============================================================================
;; 2. Repo Git & File Scanners
;; =============================================================================

(defn- sh-in
  [dir & args]
  (apply sh/sh (concat args [:dir (str dir)])))

(defn- collect-source-files
  [repo-dir repo-name]
  (let [root (.toPath (io/file repo-dir))]
    (->> (file-seq (io/file repo-dir))
         (filter #(.isFile ^File %))
         (keep (fn [^File f]
                 (let [rel (str/replace (str (.relativize root (.toPath f))) "\\" "/")]
                   (when (source-file? rel)
                     {:abs-path (.getAbsolutePath f)
                      :rel-path rel
                      :role (classify-file-role repo-name rel)
                      :loc (count-lines-in-text (slurp f))}))))
         (sort-by :rel-path)
         (vec))))

(defn- collect-git-metrics
  [repo-dir baseline-sha]
  (let [head-r (sh-in repo-dir "git" "rev-parse" "HEAD")
        branch-r (sh-in repo-dir "git" "rev-parse" "--abbrev-ref" "HEAD")
        head-sha (when (zero? (:exit head-r)) (str/trim (:out head-r)))
        branch (when (zero? (:exit branch-r)) (str/trim (:out branch-r)))
        dirty? (not (str/blank? (:out (sh-in repo-dir "git" "status" "--porcelain"))))]
    (cond-> {:head-sha head-sha
             :branch branch
             :dirty? dirty?}
      (and baseline-sha head-sha)
      (merge
       (let [feat-r (sh-in repo-dir "git" "rev-list" "--count" "--extended-regexp"
                           "--grep=^feat(\\([^)]+\\))?:" (str baseline-sha ".." head-sha))
             diff-r (sh-in repo-dir "git" "diff" "--numstat" (str baseline-sha ".." head-sha))
             feat-cnt (if (zero? (:exit feat-r))
                        (or (parse-long (str/trim (:out feat-r))) 0)
                        0)
             numstat (if (zero? (:exit diff-r))
                       (parse-git-numstat (:out diff-r))
                       {:added 0 :removed 0 :net-removed 0 :files 0})]
         {:baseline-sha baseline-sha
          :feat-commits feat-cnt
          :code-delta numstat})))))

(defn analyze-repo
  "Measures all static code + AST + git metrics for `repo-name` rooted at `repo-dir`."
  [repo-dir repo-name & [{:keys [baseline-sha]}]]
  (let [dir-f (io/file repo-dir)]
    (if-not (.isDirectory dir-f)
      {:repo repo-name :present? false :error "repo-directory-not-found"}
      (let [files (collect-source-files dir-f repo-name)
            file->role (into {} (map (juxt :abs-path :role)) files)
            src-dir (io/file dir-f "src")
            lint-targets (cond-> []
                           (.isDirectory src-dir) (conj (.getAbsolutePath src-dir))
                           (.isFile (io/file dir-f "build.clj")) (conj (.getAbsolutePath (io/file dir-f "build.clj"))))
            kondo-run! (when (seq lint-targets)
                         (or (requiring-resolve 'clj-kondo.core/run!)
                             (throw (ex-info "clj-kondo.core/run! not found on classpath; run with -M:metrics" {}))))
            kondo-res (when (seq lint-targets)
                        (kondo-run! {:lint lint-targets
                                     :config {:output {:analysis {:var-usages true
                                                                  :var-definitions true
                                                                  :java-class-usages true
                                                                  :namespaces true}}}}))
            ast (analyze-ast-metrics (:analysis kondo-res) file->role)
            core-loc (reduce + 0 (map :loc (filter #(= :core (:role %)) files)))
            shell-loc (reduce + 0 (map :loc (filter #(= :shell (:role %)) files)))
            git-info (collect-git-metrics dir-f baseline-sha)
            flagship (when (= repo-name "bitecho")
                       (let [by-rel (into {} (map (juxt :rel-path :loc)) files)
                             nm (get by-rel "src/bitecho/node_main.cljs" 0)
                             fnm (get by-rel "src/bitecho/full_node_main.cljs" 0)
                             jln (get by-rel "src/bitecho/shell/light_node.clj" 0)
                             lcore (get by-rel "src/bitecho/light_node/core.cljc" 0)]
                         {:node-main-loc nm
                          :full-node-main-loc fnm
                          :jvm-light-node-loc jln
                          :flagship-shells-loc (+ nm fnm jln)
                          :light-core-loc lcore}))]
        (cond-> {:repo repo-name
                 :present? true
                 :git git-info
                 :loc {:core core-loc
                       :shell shell-loc
                       :total (+ core-loc shell-loc)
                       :shell-to-core-ratio (if (pos? core-loc)
                                              (/ (Math/round (* 100.0 (/ (double shell-loc) core-loc))) 100.0)
                                              0.0)}
                 :file-count (count files)
                 :primitives (:primitives ast)
                 :atoms (:atoms ast)
                 :purity (:purity ast)
                 :shell-diet-debt (:shell-diet-debt ast)}
          flagship (assoc :flagship flagship))))))

;; =============================================================================
;; 3. Metric 4: Global Node State Size (Cold-Boot + Post-Exercise Steady State)
;; =============================================================================

(defn summarize-state-size
  "Measures Fressian-encoded size, EDN size, and top-level keys of a Bitecho light-node state map."
  [st]
  (let [fressian-bytes (alength ^bytes (fressian/encode-wire st))
        edn-bytes (count (.getBytes (pr-str st) "UTF-8"))
        top-keys (vec (sort (map str (keys st))))
        per-key (->> st
                     (map (fn [[k v]]
                            [(str k) (alength ^bytes (fressian/encode-wire v))]))
                     (sort-by (comp - second))
                     (take 10)
                     (mapv (fn [[k sz]] {:key k :fressian-bytes sz})))]
    {:fressian-bytes fressian-bytes
     :edn-bytes edn-bytes
     :top-level-key-count (count top-keys)
     :top-level-keys top-keys
     :largest-keys per-key}))

(defn- run-exercise-workload
  [init-st privkey]
  (let [cmds [{"cmd" "status"}
              {"cmd" "broadcast" "subnet_id" "bitecho.org/lab-01" "text" "metrics-bcast" "burn" 0}
              {"cmd" "artifact-put" "subnet_id" "bitecho.org/dev" "path" "lab/metrics.txt"
               "hex" (fressian/bytes->hex (.getBytes "metrics-payload" "UTF-8")) "seq" 1}
              {"cmd" "storage-put" "subnet_id" "bitecho.org/lab-01" "slot" "metrics-slot"
               "mode" "reset" "local_only" true "data" {:v 1}}
              {"cmd" "storage-put" "subnet_id" "bitecho.org/lab-01" "slot" "metrics-slot"
               "mode" "swap" "local_only" true "data" {:v 2}}
              {"cmd" "capability-publish" "subnet_id" "bitecho.org/lab-01"
               "capability_id" "metrics-cap" "capability_type" "echo" "seq" 1}
              {"cmd" "spend-dac-issue" "dac_id" "metrics-dac" "cap" 5000 "burn" 0}
              {"cmd" "directory-register" "nickname" "metrics-node" "domain" "bitecho.org"}]]
    (reduce (fn [st cmd]
              (let [res (hub-dispatch/handle-command st cmd privkey)]
                (or (:state res) st)))
            init-st
            cmds)))

(defn measure-global-state-size
  "Measures Metric 4 at both cold-boot (`init-light-state`) and post-exercise steady-state
   (after deterministic multi-command exercise + `S1–S10` scenarios if available on classpath)."
  []
  (let [kp (crypto/generate-keypair "unification-metrics-seed")
        pub-hex (str/lower-case (fressian/bytes->hex (:public kp)))
        cold-st (-> (hub-persistence/init-light-state {:pubkey pub-hex}
                                                      {:subnet-id "bitecho.org/lab-01"
                                                       :subscribed-subnets #{"bitecho.org/lab-01" "bitecho.org/dev" "global"}
                                                       :epoch 10})
                    (assoc :account {:balance 100000 :spendable 100000 :nonce 0 :seq 0}))
        cold-summary (summarize-state-size cold-st)
        warm-st (run-exercise-workload cold-st (:private kp))
        warm-summary (summarize-state-size warm-st)
        s1-10-summary (when-let [run-fn (try (requiring-resolve 'bitecho.hive.scenarios.devnet-scenarios/run-all-devnet-scenarios)
                                             (catch Exception _ nil))]
                        (let [r (run-fn)]
                          {:ok? (:ok? r) :passed (:passed r) :total (:total r)}))]
    (cond-> {:cold-boot cold-summary
             :post-exercise (assoc warm-summary
                                   :delta-fressian-bytes (- (:fressian-bytes warm-summary)
                                                            (:fressian-bytes cold-summary))
                                   :delta-keys (- (:top-level-key-count warm-summary)
                                                  (:top-level-key-count cold-summary)))}
      s1-10-summary (assoc :devnet-scenarios-summary s1-10-summary))))

;; =============================================================================
;; 4. Aggregate Ledger & Report Formatting
;; =============================================================================

(defn collect-ledger
  "Collects the full 7-repo + global-state Unification Sweep ledger map."
  [{:keys [repos-root baseline feat-threshold]
    :or {repos-root ".."
         feat-threshold default-feat-threshold}}]
  (let [base-repos (:repos baseline)
        repo-results (mapv (fn [r]
                             (let [b-sha (get-in base-repos [r :git :head-sha])]
                               (analyze-repo (io/file repos-root r) r {:baseline-sha b-sha})))
                           tracked-repos)
        present-repos (filterv :present? repo-results)
        tot-core-loc (reduce + 0 (map #(get-in % [:loc :core] 0) present-repos))
        tot-shell-loc (reduce + 0 (map #(get-in % [:loc :shell] 0) present-repos))
        tot-atoms (reduce + 0 (map #(get-in % [:atoms :total] 0) present-repos))
        tot-core-atoms (reduce + 0 (map #(get-in % [:atoms :core] 0) present-repos))
        tot-shell-atoms (reduce + 0 (map #(get-in % [:atoms :shell] 0) present-repos))
        tot-prims (reduce + 0 (map #(get-in % [:primitives :total-public-core-defs] 0) present-repos))
        tot-core-ns (reduce + 0 (map #(get-in % [:primitives :core-namespaces] 0) present-repos))
        tot-interop-cljc (reduce + 0 (map #(get-in % [:primitives :core-cljc-interop-flagged-fns] 0) present-repos))
        tot-fns (reduce + 0 (map #(get-in % [:purity :all :total-fns] 0) present-repos))
        tot-pure (reduce + 0 (map #(get-in % [:purity :all :pure-fns] 0) present-repos))
        tot-eff (reduce + 0 (map #(get-in % [:purity :all :effecting-fns] 0) present-repos))
        tot-feat (when baseline (reduce + 0 (map #(or (get-in % [:git :feat-commits]) 0) present-repos)))
        tot-added (when baseline (reduce + 0 (map #(or (get-in % [:git :code-delta :added]) 0) present-repos)))
        tot-removed (when baseline (reduce + 0 (map #(or (get-in % [:git :code-delta :removed]) 0) present-repos)))
        tot-dup-fns (reduce + 0 (map #(get-in % [:shell-diet-debt :duplicate-fn-names] 0) present-repos))
        tot-dup-redundant-loc (reduce + 0 (map #(get-in % [:shell-diet-debt :redundant-loc-estimate] 0) present-repos))
        state-size (measure-global-state-size)]
    {:schema-version 1
     :repos-root (.getCanonicalPath (io/file repos-root))
     :repos (into (sorted-map) (map (juxt :repo identity)) repo-results)
     :totals (cond-> {:core-loc tot-core-loc
                      :shell-loc tot-shell-loc
                      :total-loc (+ tot-core-loc tot-shell-loc)
                      :shell-to-core-ratio (if (pos? tot-core-loc)
                                             (/ (Math/round (* 100.0 (/ (double tot-shell-loc) tot-core-loc))) 100.0)
                                             0.0)
                      :core-public-abstractions tot-prims
                      :core-namespaces tot-core-ns
                      :core-cljc-interop-flagged-fns tot-interop-cljc
                      :atoms {:total tot-atoms :core tot-core-atoms :shell tot-shell-atoms}
                      :purity {:total-fns tot-fns
                               :pure-fns tot-pure
                               :effecting-fns tot-eff
                               :pure-pct (if (pos? tot-fns)
                                           (/ (Math/round (* 1000.0 (/ (double tot-pure) tot-fns))) 10.0)
                                           100.0)}
                      :shell-diet-debt {:duplicate-fn-names tot-dup-fns
                                        :redundant-loc-estimate tot-dup-redundant-loc}}
               baseline (assoc :since-baseline
                               {:feat-commits tot-feat
                                :feat-threshold feat-threshold
                                :threshold-reached? (>= tot-feat feat-threshold)
                                :added-loc tot-added
                                :removed-loc tot-removed
                                :net-code-removed (- tot-removed tot-added)}))
     :global-state-size state-size}))

(defn render-markdown-ledger
  "Renders a concise, deterministic Markdown summary table of all 6 sweep metrics."
  [ledger]
  (let [t (:totals ledger)
        gs (:global-state-size ledger)
        cold (:cold-boot gs)
        warm (:post-exercise gs)
        b-flag (get-in ledger [:repos "bitecho" :flagship])
        b-debt (get-in ledger [:repos "bitecho" :shell-diet-debt])
        sb (:since-baseline t)]
    (str/join
     "\n"
     (concat
      ["# Unification Sweep Metrics Ledger"
       ""
       "## 1. Tracked Repos & Baseline HEAD SHAs"
       "| Repo | Branch | HEAD SHA | Core LOC | Shell LOC | Shell:Core | Atoms (C/S) | Core Public Defs | Pure / Eff Fns |"
       "|---|---|---|---:|---:|---:|---:|---:|---:|"]
      (for [r tracked-repos
            :let [m (get-in ledger [:repos r])
                  g (:git m)
                  l (:loc m)
                  a (:atoms m)
                  pr (:primitives m)
                  pu (get-in m [:purity :all])]]
        (if-not (:present? m)
          (format "| `%s` | - | MISSING | - | - | - | - | - | - |" r)
          (format "| `%s` | `%s` | `%s` | %d | %d | %.2fx | %d (%d/%d) | %d (%d ns) | %d / %d (%.1f%% pure) |"
                  r
                  (or (:branch g) "-")
                  (subs (or (:head-sha g) "--------") 0 (min 12 (count (or (:head-sha g) ""))))
                  (:core l) (:shell l) (double (:shell-to-core-ratio l))
                  (:total a) (:core a) (:shell a)
                  (:total-public-core-defs pr) (:core-namespaces pr)
                  (:pure-fns pu) (:effecting-fns pu) (double (:pure-pct pu)))))
      [""
       (format "**7-Repo Totals:** Core **%d LOC**, Shell **%d LOC** (`%.2fx` shell:core), **%d** atoms (core %d / shell %d), **%d** public core abstractions across %d namespaces (`%d` `.cljc` fns w/ platform-interop calls), **%d** pure / **%d** effecting fns (**%.1f%%** pure)."
               (:core-loc t) (:shell-loc t) (double (:shell-to-core-ratio t))
               (get-in t [:atoms :total]) (get-in t [:atoms :core]) (get-in t [:atoms :shell])
               (:core-public-abstractions t) (:core-namespaces t) (:core-cljc-interop-flagged-fns t)
               (get-in t [:purity :pure-fns]) (get-in t [:purity :effecting-fns]) (double (get-in t [:purity :pure-pct])))
       ""
       (when b-flag
         (format "**Bitecho Flagship Shells Check:** `node_main.cljs` %d + `full_node_main.cljs` %d + `shell/light_node.clj` %d = **%d LOC** vs `light_node/core.cljc` **%d LOC**."
                 (:node-main-loc b-flag) (:full-node-main-loc b-flag) (:jvm-light-node-loc b-flag)
                 (:flagship-shells-loc b-flag) (:light-core-loc b-flag)))
       (when b-debt
         (format "**§A4 Cross-Shell Diet Debt (`bitecho`):** **%d** duplicated fn names across `>=2` shell files (**%d** redundant instances, **~%d** redundant LOC; 7-repo total **%d** duplicated names / **~%d** redundant LOC). Top clusters: %s."
                 (:duplicate-fn-names b-debt)
                 (:redundant-def-instances b-debt)
                 (:redundant-loc-estimate b-debt)
                 (get-in t [:shell-diet-debt :duplicate-fn-names] 0)
                 (get-in t [:shell-diet-debt :redundant-loc-estimate] 0)
                 (str/join ", " (map #(format "`%s` (%dx/%dL)" (:fn-name %) (:occurrences %) (:redundant-loc %))
                                     (take 6 (:top-duplicates b-debt))))))
       (format "**Metric 4 — Global State Size:** Cold boot = **%d B** Fressian (**%d** keys, %d B EDN); Post-exercise = **%d B** Fressian (**%d** keys, +%d B delta)."
               (:fressian-bytes cold) (:top-level-key-count cold) (:edn-bytes cold)
               (:fressian-bytes warm) (:top-level-key-count warm) (:delta-fressian-bytes warm))
       (when sb
         (format "**Metric 1 — Delta Since Baseline:** `feat:` commits = **%d / %d** (`threshold_reached? %s`), lines added = %d, removed = %d, **net code removed = %d**."
                 (:feat-commits sb) (:feat-threshold sb) (boolean (:threshold-reached? sb))
                 (:added-loc sb) (:removed-loc sb) (:net-code-removed sb)))]))))

;; =============================================================================
;; 5. CLI Entrypoint
;; =============================================================================

(def cli-spec
  "Declarative CLI spec for `bitecho.hive.unification-metrics`."
  {:title "Bitecho Unification Sweep Metrics Tool (BIP-037)"
   :usage "clojure -M:metrics [options]"
   :unknown-mode :ignore
   :defaults {:repos-root ".."
              :feat-threshold default-feat-threshold}
   :flags [{:flag "--repos-root" :arg "<dir>" :key :repos-root :kind :raw-str :doc "Parent directory of tracked repos"}
           {:flag "--baseline" :arg "<file>" :key :baseline-path :kind :raw-str :doc "Baseline ledger EDN path"}
           {:flag "--out-edn" :arg "<file>" :key :out-edn :kind :raw-str :doc "Output EDN ledger path"}
           {:flag "--out-md" :arg "<file>" :key :out-md :kind :raw-str :doc "Output markdown summary path"}
           {:flag "--feat-threshold" :arg "<n>" :key :feat-threshold :kind :opt-long-or-default :default-val default-feat-threshold :doc "Feature-commit sweep threshold"}]})

(defn parse-cli-args
  "Parses CLI arguments (`--repos-root`, `--baseline`, `--out-edn`, `--out-md`, `--feat-threshold`)."
  [args]
  (cli/parse-args cli-spec args))

(defn -main
  "CLI entrypoint for collecting and printing/writing the 7-repo Unification Sweep ledger."
  [& args]
  (let [opts (parse-cli-args args)
        baseline (when-let [bp (:baseline-path opts)]
                   (when (.exists (io/file bp))
                     (edn/read-string (slurp bp))))
        ledger (collect-ledger (assoc opts :baseline baseline))
        md (render-markdown-ledger ledger)]
    (when-let [out-edn (:out-edn opts)]
      (io/make-parents out-edn)
      (spit out-edn (with-out-str (pp/pprint ledger))))
    (when-let [out-md (:out-md opts)]
      (io/make-parents out-md)
      (spit out-md (str md "\n")))
    (println md)
    (shutdown-agents)))
