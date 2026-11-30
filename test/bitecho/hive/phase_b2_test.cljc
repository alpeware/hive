(ns bitecho.hive.phase-b2-test
  "Strict-TDD cross-platform (.cljc) tests for HIVE-BIP-002-B Phase B2:
   1. Memento shell-decrypted entry projection + multi-hop recursive recall + pull
   2. Rolodex transitive trust + revocation exclusion (500-peer 3-hop trust path)
   3. Generative `test.check` BIP-016 grow-only revocation property: NO LWW sequence can un-revoke
   4. CLJS Browser IndexedDB `ILogStorage` adapter (SHA-256 verified, zero Node APIs) + stale-gen shell."
  (:require #?(:cljs [bitecho.hive.browser-storage :as bstore])
            [bitecho.hive.memento-rolodex :as mr]
            [clj-datalog.index :as idx]
            [clj-datalog.query :as q]
            #?(:cljs [clj-datalog.storage :as storage])
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest memento-multi-hop-recall-and-pull-test
  (testing "HIVE-BIP-002-B §2.4: Memento shell-decrypted entries support multi-hop B0 recall + pull"
    (let [entries [{:entry-id "m1" :topic "bip-028" :tags ["memory" "v8"] :refs ["m2"] :summary "ns1 leak root cause" :tx-seq 1}
                   {:entry-id "m2" :topic "bip-028" :tags ["fix"] :refs ["m3"] :summary "splice-sockets let swap fix" :tx-seq 2}
                   {:entry-id "m3" :topic "bip-028" :tags ["canary"] :refs [] :summary "ns1 flat at 1.23 MiB" :tx-seq 3}]
          res (mr/project-memento-entries (mr/init-memento-rolodex-db) "memento-s1" entries)
          db (assoc (:db res) :streams {"memento-s1" {:seq-range [1 3] :head-cid "hm" :merkle-root "mm" :genesis-contiguous? true :missing-cids []}})
          q-res (q/q db {:find '[?target-id ?summary]
                         :in '[$ % ?src]
                         :where '[(memento-linked ?src ?t)
                                  [?t :memento/id ?target-id]
                                  [?t :memento/summary ?summary]]}
                     {:inputs [mr/memento-recall-rules [:bitecho/cid "m1"]]})
          pulled (q/pull db [:memento/topic :memento/summary] [:bitecho/cid "m3"])]
      (is (= 3 (:entries-loaded res)))
      (is (true? (:ok? q-res)))
      (is (= #{["m2" "splice-sockets let swap fix"]
               ["m3" "ns1 flat at 1.23 MiB"]}
             (set (:results q-res))))
      (is (= {:memento/topic "bip-028" :memento/summary "ns1 flat at 1.23 MiB"} pulled)))))

(deftest prop-bip016-grow-only-revocation-never-unrevokes-test
  (testing "Twin Catch #3 & F4: generative property proving NO LWW event sequence can ever un-revoke a peer"
    (let [gen-ev (gen/one-of
                  [(gen/fmap (fn [[p seq-n rev?]]
                               {:event/type :peer-upsert :peer-id p :petname (str "name-" seq-n) :revoked? rev? :tx-seq seq-n})
                             (gen/tuple (gen/elements ["p1" "p2" "p3"]) (gen/choose 1 100) (gen/elements [false false nil true])))
                   (gen/fmap (fn [[p seq-n]]
                               {:event/type :revoke-peer :peer-id p :tx-seq seq-n})
                             (gen/tuple (gen/elements ["p1" "p2" "p3"]) (gen/choose 1 100)))
                   (gen/fmap (fn [[p t seq-n]]
                               {:event/type :trust-assert :peer-id p :target-peer t :tx-seq seq-n})
                             (gen/tuple (gen/elements ["p1" "p2" "p3"]) (gen/elements ["p1" "p2" "p3"]) (gen/choose 1 100)))])
          res (tc/quick-check
               50
               (prop/for-all [evs (gen/vector gen-ev 1 40)]
                             (let [ever-revoked (set (keep (fn [e]
                                                             (when (or (= :revoke-peer (:event/type e))
                                                                       (and (= :peer-upsert (:event/type e))
                                                                            (true? (:revoked? e))))
                                                               (:peer-id e)))
                                                           evs))
                                   proj (mr/project-rolodex-events (mr/init-memento-rolodex-db) "rolodex" evs)
                                   db (:db proj)]
                               (every? (fn [pid]
                                         (true? (idx/lookup-val db [:bitecho/cid pid] :rolodex/revoked?)))
                                       ever-revoked))))]
      (is (:pass? res) (pr-str res)))))

(deftest rolodex-500-peer-3-hop-trust-test
  (testing "Twin Catch #3: 500-peer Rolodex graph excludes revoked bridge and finds 3-hop trust path"
    (let [peer-evs (mapv (fn [i] {:event/type :peer-upsert :peer-id (str "p" i) :petname (str "peer-" i) :tx-seq (inc i)})
                         (range 500))
          ;; Good 3-hop path: p0 -> p1 -> p2 -> p3; revoked path: p0 -> p10 -> p11 (p10 revoked)
          trust-evs [{:event/type :trust-assert :peer-id "p0" :target-peer "p1" :tx-seq 600}
                     {:event/type :trust-assert :peer-id "p1" :target-peer "p2" :tx-seq 601}
                     {:event/type :trust-assert :peer-id "p2" :target-peer "p3" :tx-seq 602}
                     {:event/type :trust-assert :peer-id "p0" :target-peer "p10" :tx-seq 603}
                     {:event/type :trust-assert :peer-id "p10" :target-peer "p11" :tx-seq 604}
                     {:event/type :revoke-peer :peer-id "p10" :tx-seq 605}
                     ;; Attempt to un-revoke p10 at higher tx_seq -> MUST be rejected!
                     {:event/type :peer-upsert :peer-id "p10" :revoked? false :tx-seq 606}]
          proj (mr/project-rolodex-events (mr/init-memento-rolodex-db) "rolodex-500" (concat peer-evs trust-evs))
          db (assoc (:db proj) :streams {"rolodex-500" {:seq-range [1 606] :head-cid "hr" :merkle-root "mr" :genesis-contiguous? true :missing-cids []}})
          q-res (q/q db {:find '[?petname]
                         :in '[$ % ?src]
                         :where '[(trusted-peer ?src ?t)
                                  [?t :rolodex/petname ?petname]]}
                     {:inputs [mr/rolodex-trust-rules [:bitecho/cid "p0"]]})]
      (is (true? (:ok? q-res)))
      (is (= #{["peer-1"] ["peer-2"] ["peer-3"]} (set (:results q-res))))
      (is (some #(= :bip016-grow-only-revocation-preserved (:reason %)) (:diagnostics proj))))))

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
