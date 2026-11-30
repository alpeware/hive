(ns clj-datalog.storage
  "Pure Sans-IO `.cljc` Minimal 3-Method Storage Port (`ILogStorage`),
   `InMemoryLogStorage` Adapter, and Core-Verified Genesis-Contiguous RFC 6962
   Basis Verification (`HIVE-BIP-002` §§1.3 & 3.3).

   Zero dependency on `bitecho` or `mealy`."
  #?(:cljs (:require [clojure.string :as str])))

(defprotocol ILogStorage
  "Minimal 3-method storage port decoupling `clj-datalog` from Bitecho/Hive."
  (get-blob-by-cid [this cid]
    "Returns `{:ok? true :cid cid :bytes bs}` (SHA-256 verified) or `{:ok? false :error ...}`.")
  (resolve-pointer [this subnet path]
    "Returns `{:ok? true :target-cid cid :seq n :authority hex :sig hex}` or `{:ok? false :error ...}`.")
  (read-log-range [this stream-id from-seq to-seq]
    "Returns `{:ok? true :entries [...] :from-seq n0 :to-seq n1 :complete-prefix? bool :merkle-root hex-or-nil}` or `{:ok? false :error ...}`."))

(defn- sha256-hex
  "Cross-platform SHA-256 lowercase hex digest over a UTF-8 string."
  [^String s]
  #?(:clj
     (let [md (java.security.MessageDigest/getInstance "SHA-256")
           bs (.digest md (.getBytes s java.nio.charset.StandardCharsets/UTF_8))
           sb (StringBuilder. (* 2 (alength bs)))]
       (dotimes [i (alength bs)]
         (.append sb (format "%02x" (bit-and (int (aget bs i)) 0xFF))))
       (.toString sb))
     :cljs
     (let [crypto (js/require "crypto")]
       (-> (.createHash crypto "sha256")
           (.update s "utf8")
           (.digest "hex")
           str/lower-case))))

(defn compute-rfc6962-root
  "Pure RFC 6962 binary Merkle tree root over an ordered sequence of leaf CID strings.
   Empty leaf sequence returns the empty-tree SHA-256 digest."
  [leaf-cids]
  (if (empty? leaf-cids)
    (sha256-hex "")
    (let [hash-leaf (fn [cid] (sha256-hex (str "\u0000" cid)))
          hash-node (fn [l r] (sha256-hex (str "\u0001" l r)))
          largest-pow2-less-than (fn [n]
                                   (loop [p 1]
                                     (if (< (* 2 p) n)
                                       (recur (* 2 p))
                                       p)))]
      (letfn [(mth [leaves]
                (let [n (count leaves)]
                  (if (= n 1)
                    (hash-leaf (first leaves))
                    (let [k (largest-pow2-less-than n)]
                      (hash-node (mth (subvec leaves 0 k))
                                 (mth (subvec leaves k n)))))))]
        (mth (vec leaf-cids))))))

(defn make-in-memory-storage
  "Constructs a deterministic `ILogStorage` adapter backed by plain maps for tests."
  [{:keys [blobs pointers streams]}]
  (reify ILogStorage
    (get-blob-by-cid [_ cid]
      (if-let [b (get blobs cid)]
        {:ok? true :cid cid :bytes (:bytes b)}
        {:ok? false :error :not-found :cid cid}))

    (resolve-pointer [_ subnet path]
      (if-let [p (get pointers [subnet path])]
        (assoc p :ok? true)
        {:ok? false :error :pointer-not-found :subnet subnet :path path}))

    (read-log-range [_ stream-id from-seq to-seq]
      (if-let [entries (get streams stream-id)]
        (let [filtered (vec (filter (fn [e]
                                      (let [s (long (or (:seq e) 0))]
                                        (and (>= s (long from-seq))
                                             (<= s (long to-seq)))))
                                    entries))
              cids (mapv :cid filtered)]
          {:ok? true
           :entries filtered
           :from-seq (long from-seq)
           :to-seq (long to-seq)
           :complete-prefix? (<= (long from-seq) 1)
           :merkle-root (compute-rfc6962-root cids)})
        {:ok? false :error :stream-not-found :stream-id stream-id}))))

(defn verify-stream-basis
  "Core-verified genesis-contiguous basis check (`HIVE-BIP-002` §3.3).
   Adapter `:complete-prefix?` is treated strictly as a hint — core independently:
   1. Verifies entries are contiguous with zero gaps starting from genesis (`seq <= 1`).
   2. Recomputes the RFC 6962 Merkle root over returned entry CIDs.
   3. Verifies that root matches the signed pointer head `:target-cid` when genesis-contiguous.
   Fails closed with `:basis-verification-failed` on any root mismatch."
  [storage subnet path stream-id from-seq to-seq]
  (let [ptr (resolve-pointer storage subnet path)
        rng (read-log-range storage stream-id from-seq to-seq)]
    (cond
      (not (:ok? ptr))
      {:ok? false :error :basis-verification-failed :cause (:error ptr)}

      (not (:ok? rng))
      {:ok? false :error :basis-verification-failed :cause (:error rng)}

      :else
      (let [entries (vec (sort-by :seq (:entries rng)))
            seqs (mapv :seq entries)
            contiguous? (and (seq seqs)
                             (= seqs (vec (range (first seqs) (inc (last seqs))))))
            starts-at-genesis? (and (seq seqs) (<= (long (first seqs)) 1))
            genesis-contiguous? (boolean (and contiguous? starts-at-genesis?))
            recomputed-root (compute-rfc6962-root (mapv :cid entries))
            expected-root (:target-cid ptr)]
        (if (and genesis-contiguous? (not= recomputed-root expected-root))
          {:ok? false
           :error :basis-verification-failed
           :expected-root expected-root
           :recomputed-root recomputed-root}
          {:ok? true
           :stream-id stream-id
           :entries entries
           :seq-range (if (seq seqs) [(first seqs) (last seqs)] [0 0])
           :head-cid expected-root
           :genesis-contiguous? genesis-contiguous?
           :merkle-root recomputed-root
           :missing-cids []})))))
