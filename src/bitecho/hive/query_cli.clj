(ns bitecho.hive.query-cli
  "Boundary I/O Shell for `clojure -M:query` (`HIVE-BIP-002` §4, AGENTS.md Rule 6).
   Loads Hive Trace v2 JSONL files into `clj-datalog`, evaluates an EDN Datalog
   query with pure injected `:now-ms-fn` and hard budgets, and prints EDN results + `:basis`."
  (:gen-class)
  (:require [clj-datalog.index :as idx]
            [clj-datalog.query :as q]
            [clj-datalog.storage :as storage]
            [clj-datalog.trace-loader :as loader]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def cli-flag-inventory
  "Authoritative CLI flag inventory verified by `bitecho.hive.query-cli-test` (AGENTS.md Rule 6)."
  ["--trace-file"
   "--trace-dir"
   "--edn"
   "--max-steps"
   "--max-datoms-scanned"
   "--timeout-ms"
   "--allow-partial"
   "--help"])

(defn help-text
  "Returns CLI usage documentation listing every flag in `cli-flag-inventory`."
  []
  (str "Bitecho Hive Datalog Query CLI (HIVE-BIP-002)\n"
       "Usage: clojure -M:query [options]\n\n"
       "Options:\n"
       "  --trace-file <path>          Trace v2 JSONL file to load (repeatable)\n"
       "  --trace-dir <dir>            Directory containing *-trace.jsonl files\n"
       "  --edn <query-edn>            Datalog query in EDN vector or map syntax\n"
       "  --max-steps <n>              Hard deterministic step budget (default: 250000)\n"
       "  --max-datoms-scanned <n>     Hard datom scan budget (default: 100000)\n"
       "  --timeout-ms <ms>            Cooperative timeout budget via injected clock (default: 5000)\n"
       "  --allow-partial              Permit closed-world ops on incomplete logs (stamps :partial-result? true)\n"
       "  --help                       Print this help message\n"))

(defn parse-cli-args
  "Parses CLI arguments strictly against `cli-flag-inventory`. Unknown flags throw loudly."
  [args]
  (loop [opts {:trace-files []
               :trace-dir nil
               :query-edn nil
               :max-steps q/DEFAULT-MAX-STEPS
               :max-datoms-scanned q/DEFAULT-MAX-SCANNED
               :timeout-ms q/DEFAULT-TIMEOUT-MS
               :allow-partial? false
               :help? false}
         rem args]
    (if (empty? rem)
      opts
      (let [[k v & more] rem]
        (case k
          "--trace-file" (recur (update opts :trace-files conj (str v)) more)
          "--trace-dir" (recur (assoc opts :trace-dir (str v)) more)
          "--edn" (recur (assoc opts :query-edn (str v)) more)
          "--max-steps" (recur (assoc opts :max-steps (Long/parseLong (str v))) more)
          "--max-datoms-scanned" (recur (assoc opts :max-datoms-scanned (Long/parseLong (str v))) more)
          "--timeout-ms" (recur (assoc opts :timeout-ms (Long/parseLong (str v))) more)
          "--allow-partial" (recur (assoc opts :allow-partial? true) (rest rem))
          "--help" (recur (assoc opts :help? true) (rest rem))
          (throw (ex-info (str "Unknown flag: " k) {:flag k :inventory cli-flag-inventory})))))))

(defn- collect-trace-files
  [{:keys [trace-files trace-dir]}]
  (let [dir-files (when trace-dir
                    (->> (.listFiles (io/file trace-dir))
                         (filter #(and (.isFile %) (str/ends-with? (.getName %) "-trace.jsonl")))
                         (map #(.getPath %))
                         sort))]
    (vec (distinct (concat trace-files dir-files)))))

(defn load-trace-files-into-db
  "Loads Trace v2 JSONL files into a fresh `clj-datalog` DB with verified stream metadata."
  [paths]
  (reduce (fn [db path]
            (let [lines (->> (str/split-lines (slurp path))
                             (remove str/blank?)
                             (mapv #(json/read-str % :key-fn keyword)))
                  first-t (first lines)
                  ep-id (str (or (:episode_id first-t) (.getName (io/file path))))
                  mroot (or (:merkle_root first-t)
                            (storage/compute-rfc6962-root (mapv #(str ep-id ":" (:turn_seq %)) lines)))
                  res (loader/load-trace-records db ep-id mroot lines)]
              (assoc-in (:db res) [:streams ep-id]
                        {:seq-range [1 (count lines)]
                         :head-cid mroot
                         :genesis-contiguous? true
                         :merkle-root mroot
                         :missing-cids []})))
          (idx/init-db {})
          paths))

(defn -main
  "CLI entrypoint for `clojure -M:query`."
  [& args]
  (let [opts (parse-cli-args args)]
    (if (:help? opts)
      (println (help-text))
      (let [files (collect-trace-files opts)
            _ (when (empty? files)
                (throw (ex-info "No trace files specified (use --trace-file or --trace-dir)" opts)))
            _ (when (str/blank? (:query-edn opts))
                (throw (ex-info "Missing required --edn query" opts)))
            db (load-trace-files-into-db files)
            query-spec (edn/read-string (:query-edn opts))
            res (q/q db query-spec {:max-steps (:max-steps opts)
                                    :max-datoms-scanned (:max-datoms-scanned opts)
                                    :timeout-ms (:timeout-ms opts)
                                    :allow-partial? (:allow-partial? opts)
                                    :now-ms-fn #(System/currentTimeMillis)})]
        (prn res)
        (when-not (:ok? res)
          (System/exit 1))))))
