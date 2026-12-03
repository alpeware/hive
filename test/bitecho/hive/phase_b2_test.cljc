(ns bitecho.hive.phase-b2-test
  "Cross-platform (.cljc) tests for HIVE-BIP-002-B Phase B2 browser storage adapter:
   - CLJS Browser IndexedDB `ILogStorage` adapter (SHA-256 verified, zero Node APIs) + stale-gen shell.
   (Unwired schema-diverged `bitecho.hive.memento-rolodex` prototype removed in BIP-034 Phase 0.)"
  #?(:cljs
     (:require [bitecho.hive.browser-storage :as bstore]
               [clojure.test :refer [deftest is testing]]
               [datalog.storage :as storage])))

#?(:cljs
   (deftest browser-indexeddb-storage-and-shell-mount-test
     (testing "Browser-safe ILogStorage SHA-256 verification and single-authority stale-gen :shell/datalog mount"
       (let [payload "hello-browser-memento"
             cid (storage/sha256-hex payload)
             store (bstore/make-browser-indexeddb-storage
                    {:fetch-blob-fn (fn [c] (when (= c cid) payload))
                     :resolve-pointer-fn (fn [_ _] {:target-cid cid :seq 1 :authority "a" :sig "s"})})
             ok-b (storage/get-blob-by-cid store cid)
             bad-b (storage/get-blob-by-cid store "0000000000000000000000000000000000000000000000000000000000000000")
             {:keys [dispatch! diagnose-log]} (bstore/mount-datalog-shell! {})]
         (is (true? (:ok? ok-b)))
         (is (= cid (:cid ok-b)))
         (is (false? (:ok? bad-b)))
         (dispatch! {:event/type :mount :stream-id "m1"})
         (dispatch! {:event/type :adapter-error :generation 0 :error :stale-net})
         (is (some #(= :stale-generation-callback (:reason %)) @diagnose-log))))))
