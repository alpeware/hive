(ns bitecho.hive.preflight-worker
  "Boundary I/O Shell & CLI for the `hive.twin-preflight.v1` network capability
   (`AGENTS.md` Rules 2, 4, 5, 6):
   - Fetches & SHA-256 verifies `:proposal-cid` via `BitechoDevnetStorage` (`ILogStorage`)
   - Invokes `bitecho.hive.twin-runner/run-live-run-1!` (`:transport :in-memory`, bounded rounds <= 3)
   - Publishes Trace v2 & Summary EDN via `ctl artifact-put` and returns canonical `:advisory-only? true` receipt."
  (:gen-class)
  (:require [bitecho.hive.devnet-storage :as devnet]
            [bitecho.hive.preflight-capability :as cap]
            [bitecho.hive.twin-runner :as tr]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [datalog.storage :as storage])
  (:import (java.io RandomAccessFile)
           (java.nio.charset StandardCharsets)))

(def cli-flag-inventory
  "Authoritative CLI flag inventory verified by `bitecho.hive.preflight-capability-test` (Rule 6)."
  ["--proposal-cid"
   "--run-id"
   "--blind-round1"
   "--no-blind-round1"
   "--max-review-rounds"
   "--seed"
   "--state-dir"
   "--out-dir"
   "--describe"
   "--help"])

(defn help-text
  "Returns CLI usage documentation listing every flag in `cli-flag-inventory`."
  []
  (str "Bitecho Hive Twin Pre-Flight Capability (`" cap/CAPABILITY-ID "`)\n"
       "Usage: clojure -M:preflight-cap [options]\n\n"
       "Options:\n"
       "  --proposal-cid <sha256>    SHA-256 CID of proposal blob on Bitecho (required)\n"
       "  --run-id <slug>            Run identifier slug (required)\n"
       "  --blind-round1             Enable blind Round 1 isolation (default: true)\n"
       "  --no-blind-round1          Disable blind Round 1 isolation\n"
       "  --max-review-rounds <1-3>  Max review rounds (hard cap: 3)\n"
       "  --seed <int>               Deterministic seed (default: 20261130)\n"
       "  --state-dir <path>         Bitecho light-node state directory\n"
       "  --out-dir <path>           Output directory for Trace v2 & Summary EDN\n"
       "  --describe                 Print machine-readable capability descriptor EDN\n"
       "  --help                     Print this help message\n"))

(defn parse-cli-args
  "Parses CLI arguments strictly against `cli-flag-inventory`. Unknown flags throw loudly."
  [args]
  (loop [opts {:proposal-cid nil
               :run-id nil
               :blind-round1? true
               :max-review-rounds cap/MAX-REVIEW-ROUNDS-CAP
               :seed 20261130
               :state-dir nil
               :out-dir nil
               :describe? false
               :help? false}
         rem args]
    (if (empty? rem)
      opts
      (let [[k v & more] rem]
        (case k
          "--proposal-cid" (recur (assoc opts :proposal-cid (str v)) more)
          "--run-id" (recur (assoc opts :run-id (str v)) more)
          "--blind-round1" (recur (assoc opts :blind-round1? true) (rest rem))
          "--no-blind-round1" (recur (assoc opts :blind-round1? false) (rest rem))
          "--max-review-rounds" (recur (assoc opts :max-review-rounds (Long/parseLong (str v))) more)
          "--seed" (recur (assoc opts :seed (Long/parseLong (str v))) more)
          "--state-dir" (recur (assoc opts :state-dir (str v)) more)
          "--out-dir" (recur (assoc opts :out-dir (str v)) more)
          "--describe" (recur (assoc opts :describe? true) (rest rem))
          "--help" (recur (assoc opts :help? true) (rest rem))
          (throw (ex-info (str "Unknown flag: " k) {:flag k :inventory cli-flag-inventory})))))))

(defn- default-publish-artifact!
  [{:keys [state-dir node-bin light-node-js]} subnet path file-path]
  (let [nbin (or node-bin (System/getenv "BITECHO_NODE_BIN") "node")
        lnjs (or light-node-js
                 (System/getenv "BITECHO_LIGHT_NODE_JS")
                 (let [sib "../bitecho/dist/bitecho-light-node.cjs"
                       inst (str (System/getProperty "user.home") "/.local/share/bitecho/bitecho-light-node.cjs")]
                   (if (.isFile (io/file sib)) sib inst)))
        {:keys [exit out err]} (sh/sh nbin lnjs "ctl" "--state-dir" (str state-dir)
                                      "artifact-put" "--subnet" (str subnet)
                                      "--path" (str path) "--file" (str file-path))]
    (if (zero? (long (or exit -1)))
      (let [d (json/read-str (str/trim (str out)) :key-fn keyword)]
        (if (:ok d)
          {:ok? true :cid (:cid d)}
          {:ok? false :error :artifact-put-failed :detail d}))
      {:ok? false :error :artifact-put-failed :stderr (str/trim (str err))})))

(defn- try-acquire-process-lock!
  "Attempts a non-blocking OS file lock (`FileChannel/tryLock`) on `lock-path` to enforce
   concurrency cap = 1 across separate CLI invocations (Axiom M1 + L9 guarded open).
   Returns `{:ok? true :release! fn}` or `{:ok? false :error :worker-busy|:lock-open-failed}`."
  [lock-path]
  (try
    (let [f (io/file lock-path)]
      (when-let [parent (.getParentFile f)]
        (.mkdirs parent))
      (let [raf (RandomAccessFile. f "rw")
            ch (.getChannel raf)
            lock (try (.tryLock ch) (catch Exception _ nil))]
        (if lock
          {:ok? true
           :release! (fn []
                       (try (.release lock) (catch Exception _ nil))
                       (try (.close ch) (catch Exception _ nil))
                       (try (.close raf) (catch Exception _ nil)))}
          (do
            (try (.close ch) (catch Exception _ nil))
            (try (.close raf) (catch Exception _ nil))
            {:ok? false :error :worker-busy}))))
    (catch Exception e
      {:ok? false :error :lock-open-failed :message (.getMessage e)})))

(defn execute-preflight-capability!
  "Executes a single validated `hive.twin-preflight.v1` request through the single-authority
   generation-tagged reducer (`cap/transition`):
   1. Validates request & acquires in-process single-concurrency slot (plus optional OS file lock `:lock-path` for cross-process CLI invocations — Axiom M1)
   2. Fetches & SHA-256 verifies `:proposal-cid` via `ILogStorage` (fails closed on mismatch)
   3. Runs in-memory twin pre-flight (`runner-fn`)
   4. Publishes Trace v2 + Summary EDN (`publish-fn`) and returns canonical `:advisory-only? true` receipt."
  [{:keys [worker-atom request storage-adapter runner-fn publish-fn state-dir out-dir subnet-id lock-path]
    :or {subnet-id "bitecho.org/dev"}}]
  (let [w-atom (or worker-atom (atom (cap/init-worker-state)))
        eff-state-dir (or state-dir (str (System/getProperty "user.home") "/.bitecho/light-node"))
        store (or storage-adapter (devnet/make-devnet-storage {:state-dir eff-state-dir}))
        submit-effs (atom nil)
        _ (swap! w-atom (fn [st]
                          (let [[st' effs] (cap/transition st {:event/type :submit-request :request request})]
                            (reset! submit-effs effs)
                            st')))
        run-eff (some (fn [[etype payload]] (when (= :run-preflight etype) payload)) @submit-effs)]
    (if-not run-eff
      (or (some (fn [[etype payload]] (when (= :emit etype) payload)) @submit-effs)
          (cap/build-preflight-receipt {:ok? false :run-id (or (:run-id request) "unknown") :error :rejected}))
      (let [gen (:generation run-eff)
            norm-req (:request run-eff)
            eff-out (or out-dir (str "/tmp/" (:run-id norm-req)))
            finish! (fn [ev]
                      (let [effs-box (atom nil)]
                        (swap! w-atom (fn [st]
                                        (let [[st' effs] (cap/transition st ev)]
                                          (reset! effs-box effs)
                                          st')))
                        (some (fn [[etype payload]] (when (= :emit etype) payload)) @effs-box)))
            lock-res (when lock-path (try-acquire-process-lock! lock-path))]
        (if (and lock-path (not (:ok? lock-res)))
          (finish! {:event/type :preflight-failed :generation gen :error (or (:error lock-res) :worker-busy)})
          (try
            (let [blob (storage/get-blob-by-cid store (:proposal-cid norm-req))]
              (if-not (:ok? blob)
                (finish! {:event/type :preflight-failed :generation gen :error (:error blob)})
                (let [proposal-text (String. ^bytes (:bytes blob) StandardCharsets/UTF_8)
                      run-fn (or runner-fn
                                 (fn [opts]
                                   (tr/run-live-run-1!
                                    {:transport :in-memory
                                     :blind-round1? (:blind-round1? opts)
                                     :seed (:seed opts)
                                     :run-id (:run-id opts)
                                     :proposal-id (str "CAP-" (:run-id opts))
                                     :proposal-text proposal-text
                                     :state-dir eff-state-dir
                                     :out-dir eff-out
                                     :max-review-rounds (:max-review-rounds opts)})))
                      run-res (run-fn (assoc norm-req :proposal-text proposal-text :out-dir eff-out))
                      pub-fn (or publish-fn (partial default-publish-artifact! {:state-dir eff-state-dir}))
                      trace-path (or (:trace-path run-res) (str eff-out "/" (:run-id norm-req) "-trace.jsonl"))
                      summary-path (or (:summary-path run-res) (str eff-out "/" (:run-id norm-req) "-trace.edn"))
                      pub-trace (pub-fn subnet-id (str "traces/" (:run-id norm-req) "-trace.jsonl") trace-path)
                      pub-sum (pub-fn subnet-id (str "traces/" (:run-id norm-req) "-summary.edn") summary-path)]
                  (if (and (:ok? pub-trace) (:ok? pub-sum))
                    (finish! {:event/type :preflight-completed
                              :generation gen
                              :result {:status (:status run-res)
                                       :rounds (or (:rounds-executed run-res) (:rounds run-res) 0)
                                       :turns (or (:total-turns run-res) (:turns run-res) 0)
                                       :merkle-root (:merkle-root run-res)
                                       :trace-cid (:cid pub-trace)
                                       :summary-cid (:cid pub-sum)}})
                    (let [fail-rec (finish! {:event/type :preflight-failed
                                             :generation gen
                                             :error :artifact-publish-failed})]
                      (assoc fail-rec :publish-detail {:trace pub-trace :summary pub-sum}))))))
            (catch Exception e
              (finish! {:event/type :preflight-failed :generation gen :error (or (:error (ex-data e)) (.getMessage e))}))
            (finally
              (when-let [rel (:release! lock-res)]
                (rel)))))))))

(defn -main
  "CLI entrypoint for `clojure -M:preflight-cap`. Enforces cross-process concurrency cap = 1
   via OS file lock `<state-dir>/hive-twin-preflight.lock` (Axiom M1)."
  [& args]
  (try
    (let [opts (parse-cli-args args)]
      (cond
        (:help? opts) (println (help-text))
        (:describe? opts) (prn cap/capability-descriptor)
        :else
        (let [eff-state-dir (or (:state-dir opts) (str (System/getProperty "user.home") "/.bitecho/light-node"))
              receipt (execute-preflight-capability!
                       {:request (select-keys opts [:proposal-cid :run-id :blind-round1? :max-review-rounds :seed])
                        :state-dir eff-state-dir
                        :out-dir (:out-dir opts)
                        :lock-path (str eff-state-dir "/hive-twin-preflight.lock")})]
          (prn receipt)
          (when-not (:ok? receipt)
            (System/exit 1)))))
    (finally
      (shutdown-agents))))
