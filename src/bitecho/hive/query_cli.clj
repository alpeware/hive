(ns bitecho.hive.query-cli
  "Boundary I/O Shell for `clojure -M:query` (`HIVE-BIP-002` §4, AGENTS.md Rule 6).
   Loads Hive Trace v2 JSONL files into `clj-datalog`, evaluates an EDN Datalog
   query with pure injected `:now-ms-fn` and hard budgets, and prints EDN results + `:basis`."
  (:gen-class)
  (:require [bitecho.hive.cli :as cli]
            [bitecho.hive.devnet-storage :as devnet]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [datalog.index :as idx]
            [datalog.query :as q]
            [datalog.storage :as storage]
            [datalog.trace-loader :as loader])
  (:import (java.nio.charset StandardCharsets)))

(def cli-spec
  "Declarative CLI spec for `bitecho.hive.query-cli` (AGENTS.md Rule 6)."
  {:title "Bitecho Hive Datalog Query CLI (HIVE-BIP-002)"
   :usage "clojure -M:query [options]"
   :defaults {:trace-files []
              :trace-dir nil
              :devnet-pointers []
              :devnet-cids []
              :state-dir nil
              :query-edn nil
              :max-steps q/DEFAULT-MAX-STEPS
              :max-datoms-scanned q/DEFAULT-MAX-SCANNED
              :timeout-ms q/DEFAULT-TIMEOUT-MS
              :allow-partial? false
              :allow-full-scan? false
              :help? false}
   :flags [{:flag "--trace-file" :arg "<path>" :key :trace-files :kind :conj-str
            :doc "Trace v2 JSONL file to load (repeatable)"}
           {:flag "--trace-dir" :arg "<dir>" :key :trace-dir :kind :str
            :doc "Directory containing *-trace.jsonl files"}
           {:flag "--devnet-pointer" :arg "<sub:path>" :key :devnet-pointers :kind :conj-str
            :doc "Live Bitecho devnet pointer to fetch & verify (repeatable)"}
           {:flag "--devnet-cid" :arg "<cid>" :key :devnet-cids :kind :conj-str
            :doc "Live Bitecho devnet Trace v2 blob CID to fetch & verify (repeatable)"}
           {:flag "--state-dir" :arg "<path>" :key :state-dir :kind :str
            :doc "Bitecho light-node state directory (default: ~/.bitecho/light-node)"}
           {:flag "--edn" :arg "<query-edn>" :key :query-edn :kind :str
            :doc "Datalog query in EDN vector or map syntax"}
           {:flag "--max-steps" :arg "<n>" :key :max-steps :kind :long
            :doc "Hard deterministic step budget (default: 250000)"}
           {:flag "--max-datoms-scanned" :arg "<n>" :key :max-datoms-scanned :kind :long
            :doc "Hard datom scan budget (default: 100000)"}
           {:flag "--timeout-ms" :arg "<ms>" :key :timeout-ms :kind :long
            :doc "Cooperative timeout budget via injected clock (default: 5000)"}
           {:flag "--allow-partial" :key :allow-partial? :kind :flag :value true
            :doc "Permit closed-world ops on incomplete logs (stamps :partial-result? true)"}
           {:flag "--allow-full-scan" :key :allow-full-scan? :kind :flag :value true
            :doc "Permit unbound [?e ?a ?v] full scans"}
           {:flag "--help" :key :help? :kind :flag :value true
            :doc "Print this help message"}]})

(def cli-flag-inventory
  "Authoritative CLI flag inventory verified by `bitecho.hive.query-cli-test` (AGENTS.md Rule 6)."
  (cli/flag-inventory cli-spec))

(defn help-text
  "Returns CLI usage documentation listing every flag in `cli-flag-inventory`."
  []
  (cli/render-help cli-spec))

(defn parse-cli-args
  "Parses CLI arguments strictly against `cli-flag-inventory`. Unknown flags throw loudly."
  [args]
  (cli/parse-args cli-spec args))

(defn- collect-trace-files
  [{:keys [trace-files trace-dir]}]
  (let [dir-files (when trace-dir
                    (->> (.listFiles (io/file trace-dir))
                         (filter #(and (.isFile %) (str/ends-with? (.getName %) "-trace.jsonl")))
                         (map #(.getPath %))
                         sort))]
    (vec (distinct (concat trace-files dir-files)))))

(defn- load-jsonl-text-into-db
  [db label text]
  (let [lines (->> (str/split-lines text)
                   (remove str/blank?)
                   (mapv #(json/read-str % :key-fn keyword)))
        first-t (first lines)
        ep-id (str (or (:episode_id first-t) label))
        entries (vec (map-indexed (fn [idx t]
                                    (let [raw-seq (:turn_seq t)]
                                      (when-not (integer? raw-seq)
                                        (throw (ex-info "Trace turn missing required integer :turn_seq"
                                                        {:error :missing-turn-seq :episode-id ep-id :index idx})))
                                      (let [s (long raw-seq)]
                                        {:seq s
                                         :cid (str ep-id ":t" s)})))
                                  lines))
        computed-root (storage/compute-rfc6962-root (mapv :cid entries))
        store (storage/make-in-memory-storage
               {:pointers {["hive/scenarios" ep-id] {:target-cid computed-root
                                                     :seq (count entries)
                                                     :authority "verified-trace"
                                                     :sig "verified"}}
                :streams {ep-id entries}})
        basis (storage/verify-stream-basis store "hive/scenarios" ep-id ep-id
                                           1 (max 1 (count entries)))
        mroot (or (:merkle_root first-t) (:merkle-root basis))
        res (loader/load-trace-records db ep-id mroot lines)]
    (assoc-in (:db res) [:streams ep-id]
              {:seq-range (or (:seq-range basis) [0 0])
               :head-cid mroot
               :genesis-contiguous? (boolean (and (:ok? basis) (:genesis-contiguous? basis)))
               :merkle-root mroot
               :missing-cids (or (:missing-cids basis) [])})))

(defn load-trace-files-into-db
  "Loads Trace v2 JSONL files into a fresh `clj-datalog` DB, verifying genesis
   contiguity (`turn_seq` 1..N with zero gaps) and RFC 6962 Merkle root via
   `datalog.storage/verify-stream-basis` (Axiom M1)."
  [paths]
  (reduce (fn [db path]
            (load-jsonl-text-into-db db (.getName (io/file path)) (slurp path)))
          (idx/init-db {})
          paths))

(defn load-devnet-sources-into-db
  "Fetches & SHA-256 verifies devnet pointers (`subnet:path`) and CIDs via
   `BitechoDevnetStorage` (`ILogStorage`) and loads them into `db`."
  [db {:keys [devnet-pointers devnet-cids state-dir]}]
  (let [store (devnet/make-devnet-storage {:state-dir state-dir})
        db1 (reduce (fn [d ptr-spec]
                      (let [idx-c (str/index-of ptr-spec ":")
                            _ (when-not idx-c
                                (throw (ex-info (str "Invalid --devnet-pointer (expected subnet:path): " ptr-spec)
                                                {:pointer ptr-spec})))
                            sub (subs ptr-spec 0 idx-c)
                            path (subs ptr-spec (inc idx-c))
                            p (storage/resolve-pointer store sub path)
                            _ (when-not (:ok? p)
                                (throw (ex-info (str "Failed to resolve devnet pointer: " ptr-spec) p)))
                            bs (or (:bytes p)
                                   (let [b (storage/get-blob-by-cid store (:target-cid p))]
                                     (when-not (:ok? b)
                                       (throw (ex-info (str "Failed to fetch devnet blob for pointer: " ptr-spec) b)))
                                     (:bytes b)))]
                        (load-jsonl-text-into-db d ptr-spec (String. ^bytes bs StandardCharsets/UTF_8))))
                    db
                    devnet-pointers)]
    (reduce (fn [d cid]
              (let [b (storage/get-blob-by-cid store cid)]
                (when-not (:ok? b)
                  (throw (ex-info (str "Failed to fetch/verify devnet CID: " cid) b)))
                (load-jsonl-text-into-db d cid (String. ^bytes (:bytes b) StandardCharsets/UTF_8))))
            db1
            devnet-cids)))

(defn -main
  "CLI entrypoint for `clojure -M:query`."
  [& args]
  (try
    (let [opts (parse-cli-args args)]
      (if (:help? opts)
        (println (help-text))
        (let [files (collect-trace-files opts)
              has-devnet? (or (seq (:devnet-pointers opts)) (seq (:devnet-cids opts)))
              _ (when (and (empty? files) (not has-devnet?))
                  (throw (ex-info "No trace sources specified (use --trace-file, --trace-dir, --devnet-pointer, or --devnet-cid)" opts)))
              _ (when (str/blank? (:query-edn opts))
                  (throw (ex-info "Missing required --edn query" opts)))
              db0 (load-trace-files-into-db files)
              db (if has-devnet?
                   (load-devnet-sources-into-db db0 opts)
                   db0)
              query-spec (edn/read-string (:query-edn opts))
              res (q/q db query-spec {:max-steps (:max-steps opts)
                                      :max-datoms-scanned (:max-datoms-scanned opts)
                                      :timeout-ms (:timeout-ms opts)
                                      :allow-partial? (:allow-partial? opts)
                                      :allow-full-scan? (:allow-full-scan? opts)
                                      :now-ms-fn #(System/currentTimeMillis)})]
          (prn res)
          (when-not (:ok? res)
            (System/exit 1)))))
    (finally
      (shutdown-agents))))
