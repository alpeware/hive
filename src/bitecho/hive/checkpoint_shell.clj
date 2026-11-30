(ns bitecho.hive.checkpoint-shell
  "Boundary I/O & Crypto Shell for `HIVE-BIP-002-B` Phase B1 E2EE Checkpoints:
   - Pinned deterministic gzip (level 6, mtime 0, no filename — Twin Catch #2)
   - AES-256-GCM AEAD encryption binding canonical AAD (`:version`, `:codec`,
     `:schema-hash`, `:stream-ids`, `:seq-ranges`, `:merkle-roots`)
   - Signed Pointer verification before trusting checkpoint head (fail closed)
   - Zero crypto/keys inside `clj-datalog.checkpoint` pure core (`AGENTS.md` Rule 2)."
  (:require [bitecho.hive.devnet-storage :as devnet]
            [clj-datalog.checkpoint :as cp])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.nio.charset StandardCharsets)
           (java.security SecureRandom)
           (java.util.zip GZIPInputStream GZIPOutputStream)
           (javax.crypto Cipher)
           (javax.crypto.spec GCMParameterSpec SecretKeySpec)))

(def ^:const GCM-TAG-BITS
  "AES-256-GCM authentication tag size in bits."
  128)

(def ^:const GCM-NONCE-BYTES
  "AES-256-GCM nonce length in bytes."
  12)

(defn gzip-deterministic
  "Compresses `bs` using pinned deterministic GZIP (level 6, MTIME=0, FLG=0 no filename, OS=0xFF)
   so identical canonical EDN yields bit-identical compressed bytes (Twin Catch #2)."
  ^bytes [^bytes bs]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [gz (proxy [GZIPOutputStream] [baos]
                     (finish []
                       (proxy-super finish)))]
      ;; GZIPOutputStream defaults to Deflater/DEFAULT_COMPRESSION (level 6)
      (.write gz bs))
    (let [out (.toByteArray baos)]
      ;; Pin standard 10-byte GZIP header: FLG=0 (no FNAME/FEXTRA), MTIME=0 (bytes 4..7), OS=0xFF
      (when (>= (alength out) 10)
        (aset-byte out 3 (unchecked-byte 0))
        (aset-byte out 4 (unchecked-byte 0))
        (aset-byte out 5 (unchecked-byte 0))
        (aset-byte out 6 (unchecked-byte 0))
        (aset-byte out 7 (unchecked-byte 0))
        (aset-byte out 9 (unchecked-byte 0xFF)))
      out)))

(defn gunzip-bytes
  "Decompresses GZIP byte array `bs`."
  ^bytes [^bytes bs]
  (let [baos (ByteArrayOutputStream.)
        buf (byte-array 8192)]
    (with-open [gz (GZIPInputStream. (ByteArrayInputStream. bs))]
      (loop []
        (let [n (.read gz buf)]
          (when (pos? n)
            (.write baos buf 0 n)
            (recur)))))
    (.toByteArray baos)))

(defn- aad-map->bytes
  ^bytes [aad-map]
  (.getBytes (pr-str (into (sorted-map) aad-map)) StandardCharsets/UTF_8))

(defn random-nonce-bytes
  "Generates a fresh 12-byte cryptographic nonce for AES-256-GCM."
  ^bytes []
  (let [n (byte-array GCM-NONCE-BYTES)]
    (.nextBytes (SecureRandom.) n)
    n))

(defn seal-checkpoint
  "Encodes `db` via pure `clj-datalog.checkpoint/encode-checkpoint`, optionally compresses
   with pinned deterministic gzip (`:edn+gzip`), and encrypts with AES-256-GCM binding `aad-map`.
   Returns `{:ok? true :ciphertext-bytes :ciphertext-cid :nonce-bytes :aad-map :plaintext-sha256 :codec}`."
  [db {:keys [key-bytes nonce-bytes codec] :or {codec :edn+gzip}}]
  (let [enc (cp/encode-checkpoint db {:codec codec})]
    (if-not (:ok? enc)
      enc
      (let [plain-bytes (.getBytes ^String (:canonical-edn enc) StandardCharsets/UTF_8)
            payload-bytes (case codec
                            :edn plain-bytes
                            :edn+gzip (gzip-deterministic plain-bytes))
            nonce (or nonce-bytes (random-nonce-bytes))
            cipher (Cipher/getInstance "AES/GCM/NoPadding")
            spec (GCMParameterSpec. GCM-TAG-BITS ^bytes nonce)
            key-spec (SecretKeySpec. ^bytes key-bytes "AES")]
        (.init cipher Cipher/ENCRYPT_MODE key-spec spec)
        (.updateAAD cipher (aad-map->bytes (:aad-map enc)))
        (let [ct (.doFinal cipher payload-bytes)
              cid (devnet/sha256-bytes ct)]
          {:ok? true
           :ciphertext-bytes ct
           :ciphertext-cid cid
           :nonce-bytes nonce
           :aad-map (:aad-map enc)
           :plaintext-sha256 (:plaintext-sha256 enc)
           :codec codec
           :uncompressed-bytes (alength plain-bytes)
           :ciphertext-size (alength ct)})))))

(defn unseal-checkpoint
  "Verifies signed Pointer -> verifies `SHA-256(ciphertext) == expected-cid` ->
   decrypts AES-256-GCM with AAD -> optional gunzip -> restores via pure
   `clj-datalog.checkpoint/restore-checkpoint`. Fails closed with counted `:diagnose`."
  [{:keys [ciphertext-bytes expected-cid nonce-bytes aad-map plaintext-sha256
           codec key-bytes expected-schema db-opts pointer verify-pointer-fn]}]
  (cond
    (or (nil? verify-pointer-fn) (not (verify-pointer-fn pointer)))
    {:ok? false
     :error :invalid-pointer-signature
     :diagnose {:reason :invalid-pointer-signature :fallback :genesis-replay}}

    (and expected-cid (not= (devnet/sha256-bytes ciphertext-bytes) expected-cid))
    {:ok? false
     :error :cid-mismatch
     :expected expected-cid
     :actual (devnet/sha256-bytes ciphertext-bytes)
     :diagnose {:reason :cid-mismatch :fallback :genesis-replay}}

    (not (contains? cp/SUPPORTED-CODECS codec))
    {:ok? false
     :error :unsupported-checkpoint-codec
     :codec codec
     :diagnose {:reason :unsupported-checkpoint-codec :fallback :genesis-replay}}

    :else
    (try
      (let [cipher (Cipher/getInstance "AES/GCM/NoPadding")
            spec (GCMParameterSpec. GCM-TAG-BITS ^bytes nonce-bytes)
            key-spec (SecretKeySpec. ^bytes key-bytes "AES")]
        (.init cipher Cipher/DECRYPT_MODE key-spec spec)
        (.updateAAD cipher (aad-map->bytes aad-map))
        (let [decrypted (.doFinal cipher ^bytes ciphertext-bytes)
              plain-bytes (case codec
                            :edn decrypted
                            :edn+gzip (gunzip-bytes decrypted))
              canonical-edn (String. ^bytes plain-bytes StandardCharsets/UTF_8)]
          (cp/restore-checkpoint {:canonical-edn canonical-edn
                                  :expected-plaintext-sha256 plaintext-sha256
                                  :expected-schema expected-schema
                                  :db-opts db-opts})))
      (catch Exception e
        {:ok? false
         :error :checkpoint-aead-auth-failed
         :message (.getMessage e)
         :diagnose {:reason :checkpoint-aead-auth-failed :fallback :genesis-replay}}))))
