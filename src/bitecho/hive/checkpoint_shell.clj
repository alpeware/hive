(ns bitecho.hive.checkpoint-shell
  "Boundary I/O & Crypto Shell for `HIVE-BIP-002-B` Phase B1 E2EE Checkpoints (v2 `clj-fressian`):
   - Delegates canonical binary serialization + pure `.cljc` LZ4 compression to `clj-datalog.checkpoint`
     (`alpeware/clj-fressian`), eliminating JVM-only pinned gzip
   - AES-256-GCM AEAD encryption binding canonical Fressian AAD (`cp/encode-aad-bytes`)
   - Signed Pointer verification AND `(= (:target pointer) expected-cid)` binding before decrypt (closes B1 L3)
   - Strict key/nonce length validation & classified AEAD error diagnostics (closes B1 L4)
   - Post-decrypt `expected-aad-map` cross-check inside `cp/restore-checkpoint`."
  (:require [bitecho.hive.devnet-storage :as devnet]
            [clj-datalog.checkpoint :as cp]
            [clojure.string :as str])
  (:import (java.security SecureRandom)
           (javax.crypto AEADBadTagException Cipher)
           (javax.crypto.spec GCMParameterSpec SecretKeySpec)))

(def ^:const GCM-TAG-BITS
  "AES-256-GCM authentication tag size in bits."
  128)

(def ^:const GCM-NONCE-BYTES
  "AES-256-GCM nonce length in bytes."
  12)

(def ^:const AES-256-KEY-BYTES
  "Required AES-256 key length in bytes."
  32)

(defn random-nonce-bytes
  "Generates a fresh 12-byte cryptographic nonce for AES-256-GCM."
  ^bytes []
  (let [n (byte-array GCM-NONCE-BYTES)]
    (.nextBytes (SecureRandom.) n)
    n))

(defn- valid-bytes-len?
  [bs expected-len]
  (and (bytes? bs) (= (alength ^bytes bs) (long expected-len))))

(defn seal-checkpoint
  "Encodes `db` via pure `clj-datalog.checkpoint/encode-checkpoint` (v2 canonical Fressian + LZ4)
   and encrypts with AES-256-GCM binding `cp/encode-aad-bytes`.
   Validates 32-byte key & 12-byte nonce loudly (closes B1 L4)."
  [db {:keys [key-bytes nonce-bytes codec] :or {codec :fressian+lz4}}]
  (cond
    (not (valid-bytes-len? key-bytes AES-256-KEY-BYTES))
    {:ok? false
     :error :invalid-key-length
     :expected AES-256-KEY-BYTES
     :diagnose {:reason :invalid-key-length :fallback :genesis-replay}}

    (and (some? nonce-bytes) (not (valid-bytes-len? nonce-bytes GCM-NONCE-BYTES)))
    {:ok? false
     :error :invalid-nonce-length
     :expected GCM-NONCE-BYTES
     :diagnose {:reason :invalid-nonce-length :fallback :genesis-replay}}

    :else
    (let [enc (cp/encode-checkpoint db {:codec codec})]
      (if-not (:ok? enc)
        enc
        (try
          (let [payload-bytes (:payload-bytes enc)
                nonce (or nonce-bytes (random-nonce-bytes))
                cipher (Cipher/getInstance "AES/GCM/NoPadding")
                spec (GCMParameterSpec. GCM-TAG-BITS ^bytes nonce)
                key-spec (SecretKeySpec. ^bytes key-bytes "AES")]
            (.init cipher Cipher/ENCRYPT_MODE key-spec spec)
            (.updateAAD cipher ^bytes (:aad-bytes enc))
            (let [ct (.doFinal cipher ^bytes payload-bytes)
                  cid (devnet/sha256-bytes ct)]
              {:ok? true
               :ciphertext-bytes ct
               :ciphertext-cid cid
               :nonce-bytes nonce
               :aad-map (:aad-map enc)
               :plaintext-sha256 (:plaintext-sha256 enc)
               :codec codec
               :uncompressed-bytes (alength ^bytes (:canonical-bytes enc))
               :ciphertext-size (alength ct)}))
          (catch Exception e
            {:ok? false
             :error :checkpoint-seal-failed
             :message (.getMessage e)
             :diagnose {:reason :checkpoint-seal-failed :fallback :genesis-replay}}))))))

(defn unseal-checkpoint
  "Verifies signed Pointer + `(= (:target pointer) expected-cid)` (closes B1 L3) ->
   verifies `SHA-256(ciphertext) == expected-cid` -> validates key/nonce lengths (closes B1 L4) ->
   decrypts AES-256-GCM with canonical Fressian AAD -> restores & cross-checks AAD via pure
   `clj-datalog.checkpoint/restore-checkpoint`. Fails closed with counted `:diagnose`."
  [{:keys [ciphertext-bytes expected-cid nonce-bytes aad-map plaintext-sha256
           codec key-bytes expected-schema db-opts pointer verify-pointer-fn
           max-decompressed-bytes]
    :or {codec :fressian+lz4}}]
  (cond
    (or (nil? verify-pointer-fn) (not (verify-pointer-fn pointer)))
    {:ok? false
     :error :invalid-pointer-signature
     :diagnose {:reason :invalid-pointer-signature :fallback :genesis-replay}}

    (str/blank? (str expected-cid))
    {:ok? false
     :error :missing-expected-cid
     :diagnose {:reason :missing-expected-cid :fallback :genesis-replay}}

    (not= (str/lower-case (str (:target pointer))) (str/lower-case (str expected-cid)))
    {:ok? false
     :error :pointer-target-mismatch
     :pointer-target (:target pointer)
     :expected-cid expected-cid
     :diagnose {:reason :pointer-target-mismatch :fallback :genesis-replay}}

    (not (bytes? ciphertext-bytes))
    {:ok? false
     :error :invalid-ciphertext
     :diagnose {:reason :invalid-ciphertext :fallback :genesis-replay}}

    (not= (devnet/sha256-bytes ciphertext-bytes) (str/lower-case (str expected-cid)))
    {:ok? false
     :error :cid-mismatch
     :expected expected-cid
     :actual (devnet/sha256-bytes ciphertext-bytes)
     :diagnose {:reason :cid-mismatch :fallback :genesis-replay}}

    (not (valid-bytes-len? key-bytes AES-256-KEY-BYTES))
    {:ok? false
     :error :invalid-key-length
     :expected AES-256-KEY-BYTES
     :diagnose {:reason :invalid-key-length :fallback :genesis-replay}}

    (not (valid-bytes-len? nonce-bytes GCM-NONCE-BYTES))
    {:ok? false
     :error :invalid-nonce-length
     :expected GCM-NONCE-BYTES
     :diagnose {:reason :invalid-nonce-length :fallback :genesis-replay}}

    (not (contains? cp/SUPPORTED-CODECS codec))
    {:ok? false
     :error :unsupported-checkpoint-codec
     :codec codec
     :diagnose {:reason :unsupported-checkpoint-codec :fallback :genesis-replay}}

    :else
    (try
      (let [cipher (Cipher/getInstance "AES/GCM/NoPadding")
            spec (GCMParameterSpec. GCM-TAG-BITS ^bytes nonce-bytes)
            key-spec (SecretKeySpec. ^bytes key-bytes "AES")
            aad-bytes (cp/encode-aad-bytes aad-map)]
        (.init cipher Cipher/DECRYPT_MODE key-spec spec)
        (.updateAAD cipher ^bytes aad-bytes)
        (let [decrypted (.doFinal cipher ^bytes ciphertext-bytes)]
          (cp/restore-checkpoint {:payload-bytes decrypted
                                  :codec codec
                                  :expected-plaintext-sha256 plaintext-sha256
                                  :expected-schema expected-schema
                                  :expected-aad-map aad-map
                                  :db-opts db-opts
                                  :max-decompressed-bytes max-decompressed-bytes})))
      (catch AEADBadTagException e
        {:ok? false
         :error :checkpoint-aead-auth-failed
         :message (.getMessage e)
         :diagnose {:reason :checkpoint-aead-auth-failed :fallback :genesis-replay}})
      (catch Exception e
        {:ok? false
         :error :checkpoint-unseal-failed
         :message (.getMessage e)
         :diagnose {:reason :checkpoint-unseal-failed :fallback :genesis-replay}}))))
