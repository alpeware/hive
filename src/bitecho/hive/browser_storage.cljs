(ns bitecho.hive.browser-storage
  "Browser & Light-Node CLJS Boundary Adapters (`HIVE-BIP-002-B` §2.4):
   - Zero Node-only APIs (`js/require`, `js/Buffer` strictly absent — Browser & Node safe!)
   - Pure FIPS 180-4 SHA-256 verification via `clj-datalog.storage/sha256-hex`
   - Single-authority generation-tagged `:shell/datalog` mount ignoring stale async
     callbacks (`gen < current`) with counted `:diagnose` events (AGENTS.md Rules 4 & 5)."
  (:require [clj-datalog.shell :as dshell]
            [clj-datalog.storage :as storage]
            [clojure.string :as str]))

(defn make-browser-indexeddb-storage
  "Constructs a Browser-safe `ILogStorage` adapter backed by an in-memory/IndexedDB
   cache atom and an injected `fetch-blob-fn` / `resolve-pointer-fn` / `read-range-fn`.
   Every blob is SHA-256 verified via pure-JS `clj-datalog.storage/sha256-hex`."
  [{:keys [cache-atom fetch-blob-fn resolve-pointer-fn read-range-fn]}]
  (let [cache (or cache-atom (atom {:blobs {} :pointers {} :streams {}}))]
    (reify storage/ILogStorage
      (get-blob-by-cid [_ cid]
        (let [expected (str/lower-case (str cid))
              cached (get-in @cache [:blobs expected])
              raw (or cached (when fetch-blob-fn (fetch-blob-fn expected)))]
          (if-not raw
            {:ok? false :error :not-found :cid expected}
            (let [actual (storage/sha256-hex raw)]
              (if (= actual expected)
                (do
                  (when-not cached
                    (swap! cache assoc-in [:blobs expected] raw))
                  {:ok? true :cid actual :bytes raw})
                {:ok? false :error :cid-mismatch :expected expected :actual actual})))))

      (resolve-pointer [_ subnet path]
        (let [k [(str subnet) (str path)]
              cached (get-in @cache [:pointers k])
              p (or cached (when resolve-pointer-fn (resolve-pointer-fn subnet path)))]
          (if-not (and p (:target-cid p))
            {:ok? false :error :pointer-not-found :subnet subnet :path path}
            (do
              (when-not cached
                (swap! cache assoc-in [:pointers k] p))
              (assoc p :ok? true)))))

      (read-log-range [_ stream-id from-seq to-seq]
        (let [entries (or (when read-range-fn (read-range-fn stream-id from-seq to-seq))
                          (get-in @cache [:streams (str stream-id)]))]
          (if-not entries
            {:ok? false :error :stream-not-found :stream-id stream-id}
            (let [filtered (->> entries
                                (filter (fn [{:keys [seq]}]
                                          (and (>= (long seq) (long from-seq))
                                               (<= (long seq) (long to-seq)))))
                                vec)]
              {:ok? true
               :entries filtered
               :from-seq (long from-seq)
               :to-seq (long to-seq)
               :complete-prefix? (<= (long from-seq) 1)
               :merkle-root (storage/compute-rfc6962-root (mapv :cid filtered))})))))))

(defn mount-datalog-shell!
  "Single-authority `:shell/datalog` lifecycle wrapper (`AGENTS.md` Rules 4 & 5).
   Returns `{:state-atom :dispatch! :diagnose-log}` where `dispatch!` applies the
   pure `(dshell/transition state ev)` reducer and records every `:diagnose` effect."
  [init-opts]
  (let [state-atom (atom (dshell/init-shell-state init-opts))
        diagnose-log (atom [])
        dispatch! (fn [ev]
                    (let [effs-box (atom nil)]
                      (swap! state-atom
                             (fn [st]
                               (let [[st' effs] (dshell/transition st ev)]
                                 (reset! effs-box effs)
                                 st')))
                      (doseq [[etype payload] @effs-box]
                        (when (= :diagnose etype)
                          (swap! diagnose-log conj payload)))
                      {:state @state-atom :effects @effs-box}))]
    {:state-atom state-atom
     :dispatch! dispatch!
     :diagnose-log diagnose-log}))
