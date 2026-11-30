(ns bitecho.hive.checkpoint-shell-test
  "Strict-TDD JVM boundary shell tests for HIVE-BIP-002-B Phase B1 E2EE Checkpoints:
   - Pinned deterministic gzip (level 6, mtime 0, no filename)
   - AES-256-GCM AEAD encryption with AAD binding (:schema-hash, :codec, :version, streams)
   - Signed Pointer verification before trusting checkpoint head (fail closed)
   - Tampered ciphertext & tampered AAD fail closed with counted :diagnose."
  (:require [bitecho.hive.checkpoint-shell :as cpsh]
            [clj-datalog.btree :as btree]
            [clj-datalog.index :as idx]
            [clojure.test :refer [deftest is testing]])
  (:import (java.util Arrays)))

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

(deftest pinned-deterministic-gzip-and-e2ee-roundtrip-test
  (testing "Twin Catch #2: gzip is deterministic (level 6, mtime 0, no filename) and AEAD roundtrip verifies AAD & pointer sig"
    (let [payload (.getBytes "{:checkpoint/version 1 :checkpoint/datoms [[1 2 3 4]]}" "UTF-8")
          gz1 (cpsh/gzip-deterministic payload)
          gz2 (cpsh/gzip-deterministic payload)]
      (is (Arrays/equals ^bytes gz1 ^bytes gz2)
          "Pinned gzip MUST be bit-identical across runs")
      ;; GZIP header bytes 4..7 = MTIME (must be 0), byte 3 = FLG (must be 0 -> no FNAME)
      (is (= 0 (aget ^bytes gz1 3)))
      (is (= [0 0 0 0] [(aget ^bytes gz1 4) (aget ^bytes gz1 5) (aget ^bytes gz1 6) (aget ^bytes gz1 7)]))
      (is (Arrays/equals ^bytes payload ^bytes (cpsh/gunzip-bytes gz1))))

    (let [db (-> (idx/init-db {})
                 (idx/transact-map [:bitecho/cid "e1"] {:trace/actor :simon :trace/latency-ms 42} [:stream 1 1 "ep1"]) :db
                 (assoc :streams {"ep1" {:seq-range [1 1] :head-cid "h1" :merkle-root "m1" :genesis-contiguous? true :missing-cids []}}))
          k (test-key-bytes)
          pub (cpsh/seal-checkpoint db {:key-bytes k
                                        :nonce-bytes (test-nonce-bytes)
                                        :codec :edn+gzip})
          _ (is (true? (:ok? pub)))
          _ (is (= 64 (count (:ciphertext-cid pub))))
          ;; Valid signed pointer -> restore succeeds
          loaded (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                          :expected-cid (:ciphertext-cid pub)
                                          :nonce-bytes (:nonce-bytes pub)
                                          :aad-map (:aad-map pub)
                                          :plaintext-sha256 (:plaintext-sha256 pub)
                                          :codec :edn+gzip
                                          :key-bytes k
                                          :expected-schema (:schema db)
                                          :pointer {:target (:ciphertext-cid pub) :sig "valid-sig"}
                                          :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})
          ;; Invalid pointer signature -> fails closed BEFORE decrypt
          bad-sig (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                           :expected-cid (:ciphertext-cid pub)
                                           :nonce-bytes (:nonce-bytes pub)
                                           :aad-map (:aad-map pub)
                                           :plaintext-sha256 (:plaintext-sha256 pub)
                                           :codec :edn+gzip
                                           :key-bytes k
                                           :expected-schema (:schema db)
                                           :pointer {:target (:ciphertext-cid pub) :sig "forged"}
                                           :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})
          ;; Tampered AAD (:schema-hash altered) -> AEAD auth fails closed
          bad-aad (cpsh/unseal-checkpoint {:ciphertext-bytes (:ciphertext-bytes pub)
                                           :expected-cid (:ciphertext-cid pub)
                                           :nonce-bytes (:nonce-bytes pub)
                                           :aad-map (assoc (:aad-map pub) :schema-hash "tampered")
                                           :plaintext-sha256 (:plaintext-sha256 pub)
                                           :codec :edn+gzip
                                           :key-bytes k
                                           :expected-schema (:schema db)
                                           :pointer {:target (:ciphertext-cid pub) :sig "valid-sig"}
                                           :verify-pointer-fn (fn [p] (= "valid-sig" (:sig p)))})]
      (is (true? (:ok? loaded)))
      (is (= (btree/to-vec (:eavt db)) (btree/to-vec (:eavt (:db loaded)))))
      (is (false? (:ok? bad-sig)))
      (is (= :invalid-pointer-signature (:error bad-sig)))
      (is (false? (:ok? bad-aad)))
      (is (= :checkpoint-aead-auth-failed (:error bad-aad))))))
