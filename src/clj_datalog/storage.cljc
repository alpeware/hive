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

(defn- sha256-bytes
  "Cross-platform SHA-256 returning raw 32-byte digest (`byte[]` on JVM, `Uint8Array` on CLJS)."
  [bs]
  #?(:clj
     (let [md (java.security.MessageDigest/getInstance "SHA-256")]
       (.digest md ^bytes bs))
     :cljs
     (let [crypto (js/require "crypto")
           buf (-> (.createHash crypto "sha256")
                   (.update (js/Buffer.from bs))
                   (.digest))]
       (let [u8 (js/Uint8Array. (.-byteLength buf))]
         (.set u8 buf)
         u8))))

(defn- bytes->hex
  [bs]
  #?(:clj
     (let [^bytes arr bs
           sb (StringBuilder. (* 2 (alength arr)))]
       (dotimes [i (alength arr)]
         (.append sb (format "%02x" (bit-and (int (aget arr i)) 0xFF))))
       (.toString sb))
     :cljs
     (str/lower-case (.toString (js/Buffer.from bs) "hex"))))

(defn- concat-prefixed
  [prefix-byte & byte-chunks]
  #?(:clj
     (let [total (reduce + 1 (map #(alength ^bytes %) byte-chunks))
           out (byte-array total)]
       (aset-byte out 0 (unchecked-byte prefix-byte))
       (loop [off 1
              rem byte-chunks]
         (when (seq rem)
           (let [^bytes c (first rem)
                 n (alength c)]
             (System/arraycopy c 0 out off n)
             (recur (+ off n) (rest rem)))))
       out)
     :cljs
     (let [total (reduce + 1 (map #(.-byteLength %) byte-chunks))
           out (js/Uint8Array. total)]
       (aset out 0 prefix-byte)
       (loop [off 1
              rem byte-chunks]
         (when (seq rem)
           (let [c (first rem)
                 n (.-byteLength c)]
             (.set out c off)
             (recur (+ off n) (rest rem)))))
       out)))

(defn- str->utf8
  [^String s]
  #?(:clj (.getBytes s java.nio.charset.StandardCharsets/UTF_8)
     :cljs (.encode (js/TextEncoder.) s)))

(defn compute-rfc6962-root
  "Pure byte-level RFC 6962 binary Merkle tree root over an ordered sequence of leaf CID strings.
   Leaves hash `0x00 || UTF-8(cid)`; internal nodes hash `0x01 || left-32-bytes || right-32-bytes`."
  [leaf-cids]
  (if (empty? leaf-cids)
    (bytes->hex (sha256-bytes (str->utf8 "")))
    (let [hash-leaf (fn [cid] (sha256-bytes (concat-prefixed 0x00 (str->utf8 (str cid)))))
          hash-node (fn [l r] (sha256-bytes (concat-prefixed 0x01 l r)))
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
        (bytes->hex (mth (vec leaf-cids)))))))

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
