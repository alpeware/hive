(ns bitecho.hive.checkpoint-shell-test
  "Strict-TDD JVM boundary shell tests for HIVE-BIP-002-B Phase B1 E2EE Checkpoints (v2 `clj-fressian`):
   - Canonical Fressian + pure `.cljc` LZ4 deterministic compression (zero pinned gzip)
   - AES-256-GCM AEAD encryption binding canonical Fressian AAD
   - Signed Pointer verification AND pointer `:target` == `expected-cid` binding (closes B1 L3)
   - Key/nonce length validation & classified AEAD error diagnostics (closes B1 L4)."
  (:require [bitecho.hive.checkpoint-shell :as cpsh]
            [clj-datalog.btree :as btree]
            [clj-datalog.compare :as cmp]
            [clj-datalog.index :as idx]
            [clojure.test :refer [deftest is testing]]))

(defn- test-key-bytes
  ^bytes []
  (let [k (byte-array 32)]
    (dotimes [i 32] (aset-byte k i (unchecked-byte (+ i 7))))
    k))

(defn- test-nonce-bytes
  ^bytes []
  (let [n (byte-array 12)]
    (dotimes [i 12] (aset-byte n i (unchecked-byte (+ i 1))))
    n))

(deftest fressian-v2-e2ee-roundtrip-and-l3-l4-guards-test
  (testing "v2 Fressian+LZ4 AEAD roundtrip verifies pointer sig, pointer target binding (L3), key length (L4), and AAD"
    (let [db (-> (idx/init-db {})
                 (idx/transact-map [:bitecho/cid "e1"]
                                   {:trace/actor :simon :trace/latency-ms 42 :trace/raw (byte-array [1 2 3 4])}
                                   [:stream 1 1 "ep1"]) :db
                 (assoc :streams {"ep1" {:seq-range [1 1] :head-cid "h1" :merkle-root "m1" :genesis-contiguous? true :missing-cids []}}))
          k (test-key-bytes)
          pub (cpsh/seal-checkpoint db {:key-bytes k
                                        :nonce-bytes (test-nonce-bytes)
                                        :codec :fressian+lz4})
          _ (is (true? (:ok? pub)))
          _ (is (= 64 (count (:ciphertext-cid pub))))
          ;; Valid signed pointer + matching target -> restore succeeds
          loaded (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                          :expected-cid (:ciphertext-cid pub)
                                          :nonce-bytes (:nonce-bytes pub)
                                          :aad-map (:aad-map pub)
                                          :plaintext-sha256 (:plaintext-sha256 pub)
                                          :codec :fressian+lz4
                                          :key-bytes k
                                          :expected-schema (:schema db)
                                          :pointer {:target (:ciphertext-cid pub) :sig "valid-sig"}
                                          :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})
          ;; L3 (restored): invalid pointer signature -> fails closed BEFORE decrypt
          bad-sig (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                           :expected-cid (:ciphertext-cid pub)
                                           :nonce-bytes (:nonce-bytes pub)
                                           :aad-map (:aad-map pub)
                                           :plaintext-sha256 (:plaintext-sha256 pub)
                                           :codec :fressian+lz4
                                           :key-bytes k
                                           :expected-schema (:schema db)
                                           :pointer {:target (:ciphertext-cid pub) :sig "forged"}
                                           :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})
          ;; L3: pointer :target != expected-cid -> fails closed BEFORE decrypt
          bad-target (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                              :expected-cid (:ciphertext-cid pub)
                                              :nonce-bytes (:nonce-bytes pub)
                                              :aad-map (:aad-map pub)
                                              :plaintext-sha256 (:plaintext-sha256 pub)
                                              :codec :fressian+lz4
                                              :key-bytes k
                                              :expected-schema (:schema db)
                                              :pointer {:target "other-cid" :sig "valid-sig"}
                                              :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})
          ;; L3: nil expected-cid -> fails closed
          nil-cid (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                           :expected-cid nil
                                           :nonce-bytes (:nonce-bytes pub)
                                           :aad-map (:aad-map pub)
                                           :plaintext-sha256 (:plaintext-sha256 pub)
                                           :codec :fressian+lz4
                                           :key-bytes k
                                           :expected-schema (:schema db)
                                           :pointer {:target (:ciphertext-cid pub) :sig "valid-sig"}
                                           :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})
          ;; L4: wrong key length on seal -> returns {:ok? false :error :invalid-key-length} instead of throwing raw
          bad-key-seal (cpsh/seal-checkpoint db {:key-bytes (byte-array 16) :codec :fressian+lz4})
          ;; Tampered AAD (:schema-hash altered) -> AEADBadTagException -> :checkpoint-aead-auth-failed
          bad-aad (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                           :expected-cid (:ciphertext-cid pub)
                                           :nonce-bytes (:nonce-bytes pub)
                                           :aad-map (assoc (:aad-map pub) :schema-hash "tampered")
                                           :plaintext-sha256 (:plaintext-sha256 pub)
                                           :codec :fressian+lz4
                                           :key-bytes k
                                           :expected-schema (:schema db)
                                           :pointer {:target (:ciphertext-cid pub) :sig "valid-sig"}
                                           :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})]
      (is (true? (:ok? loaded)))
      (is (= (count (btree/to-vec (:eavt db))) (count (btree/to-vec (:eavt (:db loaded))))))
      (is (zero? (cmp/compare-values (idx/lookup-val db [:bitecho/cid "e1"] :trace/raw)
                                     (idx/lookup-val (:db loaded) [:bitecho/cid "e1"] :trace/raw)))
          "Shell-level native byte-array roundtrip MUST match via compare-values")
      (is (= :invalid-pointer-signature (:error bad-sig)))
      (is (= :pointer-target-mismatch (:error bad-target)))
      (is (= :missing-expected-cid (:error nil-cid)))
      (is (= :invalid-key-length (:error bad-key-seal)))
      (is (= :checkpoint-aead-auth-failed (:error bad-aad))))))
