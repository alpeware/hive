(ns clj-datalog.phase-a0-test
  "Strict-TDD cross-platform (.cljc) tests for HIVE-BIP-002 Phase A0:
   1. Canonical numeric projection & bit-identical JVM/CLJS total comparator (golden vectors + test.check)
   2. Pure persistent B-tree sorted set (branching factor 32) oracle equivalence
   3. Covering EAVT/AEVT/AVET indexes, LWW :db.cardinality/one, reserved :bitecho/* guard, DB bounds
   4. Two-entity Hive Trace v2 projector (:trace/episode + :trace/turn linked by :trace/episode-ref)."
  (:require [clj-datalog.btree :as btree]
            [clj-datalog.compare :as cmp]
            [clj-datalog.index :as idx]
            [clj-datalog.storage :as storage]
            [clj-datalog.trace-loader :as loader]
            #?(:clj [clojure.edn :as edn])
            #?(:clj [clojure.java.io :as io])
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn- make-bytes
  [bs]
  #?(:clj (byte-array (map unchecked-byte bs))
     :cljs (js/Uint8Array. (clj->js bs))))

(def ^:private golden-ordered-values
  "Strictly ascending canonical values covering all 8 type ranks + UTF-8/unsigned-byte edge cases."
  [nil
   false
   true
   -9007199254740992
   -1.5
   0
   1
   1.5
   9007199254740992
   ""
   "A"
   "a"
   "\uE000"
   "\uD83D\uDE00"
   :a
   :a/a
   :a/b
   :z/a
   'a
   'a/b
   (make-bytes [])
   (make-bytes [0])
   (make-bytes [127])
   (make-bytes [128])
   (make-bytes [255])
   []
   [:pointer 1 "aa"]
   [:pointer 2 "aa"]
   [:stream 1 1 "aa"]
   [:stream 1 2 "aa"]
   [:stream 2 1 "aa"]])

(deftest comparator-golden-vector-and-canonical-number-test
  (testing "HIVE-BIP-002 §2.1: canonicalize-number normalizes safe integrals and rejects non-canonical numbers"
    (is (= {:ok? true :value 1} (cmp/canonicalize-number 1)))
    (is (= {:ok? true :value 1} (cmp/canonicalize-number 1.0)))
    (is (= {:ok? true :value 0} (cmp/canonicalize-number -0.0)))
    (is (= {:ok? true :value 1.5} (cmp/canonicalize-number 1.5)))
    (is (= {:ok? true :value cmp/MAX-SAFE-INTEGER} (cmp/canonicalize-number cmp/MAX-SAFE-INTEGER)))
    (is (= {:ok? true :value cmp/MIN-SAFE-INTEGER} (cmp/canonicalize-number cmp/MIN-SAFE-INTEGER)))
    (let [nan-v #?(:clj Double/NaN :cljs js/NaN)
          inf-v #?(:clj Double/POSITIVE_INFINITY :cljs js/Infinity)
          ninf-v #?(:clj Double/NEGATIVE_INFINITY :cljs (- js/Infinity))]
      (is (= :non-canonical-number (:error (cmp/canonicalize-number nan-v))))
      (is (= :non-canonical-number (:error (cmp/canonicalize-number inf-v))))
      (is (= :non-canonical-number (:error (cmp/canonicalize-number ninf-v))))
      #?(:clj
         (do
           (is (= :non-canonical-number (:error (cmp/canonicalize-number 9007199254740993))))
           (is (= :non-canonical-number (:error (cmp/canonicalize-number -9007199254740993))))))))

  (testing "HIVE-BIP-002 §2.1: golden vectors sort in exact bit-identical order across all 8 type ranks"
    (let [reversed (vec (reverse golden-ordered-values))
          sorted (vec (sort cmp/compare-values reversed))]
      (is (= (count golden-ordered-values) (count sorted)))
      (doseq [i (range (count golden-ordered-values))]
        (is (zero? (cmp/compare-values (nth golden-ordered-values i) (nth sorted i)))
            (str "Mismatch at index " i)))
      (doseq [i (range (dec (count golden-ordered-values)))]
        (is (neg? (cmp/compare-values (nth golden-ordered-values i)
                                      (nth golden-ordered-values (inc i))))
            (str "Expected strict < at index " i))))
    #?(:clj
       (let [fixture (edn/read-string (slurp (io/resource "clj_datalog/comparator_golden_vectors.edn")))
             strict-vals (->> fixture
                              (remove :canonical-equal-to)
                              (mapv (fn [entry]
                                      (if (contains? entry :bytes)
                                        (make-bytes (:bytes entry))
                                        (:val entry)))))]
         (is (= (count golden-ordered-values) (count strict-vals))
             "Axiom L1: JVM golden-vector EDN resource MUST stay in exact sync with cross-platform test vector")
         (is (some #(= "num-neg-zero" (:label %)) fixture)
             "Axiom L1: golden-vector EDN fixture MUST include -0.0")))))

(def ^:private gen-mixed-value
  (gen/one-of [(gen/return nil)
               gen/boolean
               (gen/choose -10000 10000)
               (gen/fmap #(/ (double %) 4.0) (gen/choose -400 400))
               gen/string-ascii
               (gen/elements [:a :b :x/a :x/b :y/a])
               (gen/fmap make-bytes (gen/vector (gen/choose 0 255) 0 6))
               (gen/tuple (gen/elements [:pointer :stream]) (gen/choose 0 5) (gen/elements ["a" "b"]))]))

(deftest prop-comparator-total-order-test
  (testing "Generative: compare-values is reflexive, antisymmetric, and transitive across mixed types"
    (let [res (tc/quick-check
               60
               (prop/for-all [a gen-mixed-value
                              b gen-mixed-value
                              c gen-mixed-value]
                             (let [ab (cmp/compare-values a b)
                                   ba (cmp/compare-values b a)
                                   bc (cmp/compare-values b c)
                                   ac (cmp/compare-values a c)]
                               (and (zero? (cmp/compare-values a a))
                                    (= ab (- ba))
                                    (if (and (<= ab 0) (<= bc 0)) (<= ac 0) true)
                                    (if (and (>= ab 0) (>= bc 0)) (>= ac 0) true)))))]
      (is (:pass? res) (pr-str res)))))

(deftest prop-btree-oracle-equivalence-test
  (testing "Generative: persistent B-tree insert/remove/range-slice matches sorted-vector oracle"
    (let [res (tc/quick-check
               40
               (prop/for-all [ops (gen/vector
                                   (gen/tuple (gen/elements [:add :del])
                                              (gen/choose -200 200))
                                   1 120)
                              lo (gen/choose -220 100)
                              hi (gen/choose -100 220)]
                             (let [[tree ref-set]
                                   (reduce (fn [[t s] [op k]]
                                             (case op
                                               :add [(btree/insert t k cmp/compare-values) (conj s k)]
                                               :del [(btree/remove-key t k cmp/compare-values) (disj s k)]))
                                           [(btree/empty-tree) #{}]
                                           ops)
                                   expected (vec (sort cmp/compare-values ref-set))
                                   actual (btree/to-vec tree)
                                   lo' (min lo hi)
                                   hi' (max lo hi)
                                   exp-range (vec (filter #(and (<= lo' %) (<= % hi')) expected))
                                   act-range (btree/range-slice tree lo' hi' cmp/compare-values)]
                               (and (= expected actual)
                                    (= (count expected) (btree/tree-count tree))
                                    (= exp-range act-range)))))]
      (is (:pass? res) (pr-str res)))))

(deftest index-and-trace-loader-test
  (testing "Covering EAVT/AEVT/AVET indexes, LWW tie-breaking, reserved :bitecho/* guard, and DB bounds"
    (let [db0 (idx/init-db {:max-datoms 10})
          r-bad (idx/transact-map db0 [:bitecho/cid "e1"] {:bitecho/cid "spoof"} [:stream 1 1 "a1"])
          db1 (:db r-bad)
          r1 (idx/transact-map db1 [:bitecho/cid "e1"] {:trace/actor :simon :trace/latency-ms 100.0} [:stream 1 1 "a1"])
          r2 (idx/transact-map (:db r1) [:bitecho/cid "e1"] {:trace/latency-ms 200} [:stream 1 2 "a1"])
          db2 (:db r2)]
      (is (= 1 (get-in db1 [:diagnostics :reserved-attr-rejected])))
      (is (= 200 (idx/lookup-val db2 [:bitecho/cid "e1"] :trace/latency-ms))
          "Higher causal tx MUST win LWW for :db.cardinality/one")
      (is (= 1 (count (idx/avet-lookup db2 :trace/actor :simon))))
      (is (= (idx/datom-count db2) (btree/tree-count (:eavt db2))))
      (is (= (idx/datom-count db2) (btree/tree-count (:aevt db2))))
      (is (= (idx/datom-count db2) (btree/tree-count (:avet db2))))
      (let [attr (idx/db-memory-attribution db2)]
        (is (= 2 (:datom-count attr)))
        (is (pos? (:index-bytes-est attr))))))

  (testing "Two-entity Trace v2 loader projects :trace/episode and :trace/turn linked by :trace/episode-ref"
    (let [sample-turns [{:episode_id "ep-1" :merkle_root "mroot-1" :turn_seq 1 :round 1
                         :stage "consent-round" :agent_id "axiom" :model_selector "gemini-4-argon-high"
                         :latency_ms 1234.0 :simulation true :terminal_team_reward 1.0
                         :action_structured {:verb "consent"}}
                        {:episode_id "ep-1" :merkle_root "mroot-1" :turn_seq 2 :round 1
                         :stage "consent-round" :agent_id "simon" :model_selector "claude-opus-5-5-high"
                         :latency_ms 2345.0 :simulation true :terminal_team_reward 1.0
                         :action_structured {:verb "paramount-objection"}}]
          res (loader/load-trace-records (idx/init-db {}) "ep-1" "hcid-1" sample-turns)
          db (:db res)]
      (is (= 1 (count (idx/avet-lookup db :entity/type :trace/episode))))
      (is (= 2 (count (idx/avet-lookup db :entity/type :trace/turn))))
      (is (= 1 (count (idx/avet-lookup db :trace/verb :paramount-objection))))
      (is (= 2 (count (idx/avet-lookup db :trace/episode-ref [:bitecho/cid "hcid-1"]))))))

  (testing "Axiom L2: UTF-8 byte cap (not char count), :max-shred-depth 8, and :max-datoms-per-blob 4096"
    (let [db0 (idx/init-db {})
          ;; 6000 3-byte UTF-8 chars = 18,000 UTF-8 bytes (> 16,384 bytes despite < 16,384 chars!)
          utf8-over (apply str (repeat 6000 "\uE000"))
          r-utf8 (idx/assert-datom db0 [:bitecho/cid "e1"] :a utf8-over [:stream 1 1 "s"])
          ;; Depth 9 nested vector (> :max-shred-depth 8)
          deep-vec [[[[[[[[[1]]]]]]]]]
          r-deep (idx/assert-datom db0 [:bitecho/cid "e1"] :a deep-vec [:stream 1 1 "s"])
          ;; Map with 4097 keys (> :max-datoms-per-blob 4096)
          huge-map (into {} (map (fn [i] [(keyword (str "k" i)) i]) (range 4097)))
          r-blob (idx/transact-map db0 [:bitecho/cid "e1"] huge-map [:stream 1 1 "s"])]
      (is (= :projection-blob-rejected (:error r-utf8)))
      (is (= :projection-blob-rejected (:error r-deep)))
      (is (= :projection-blob-rejected (:error (first (:rejected r-blob))))))))

(deftest sha256-known-answer-vectors-test
  (testing "Axiom M1: FIPS 180-4 SHA-256 known-answer vectors verified on both JVM and pure-JS CLJS"
    (is (= "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
           (storage/sha256-hex ""))
        "SHA-256(\"\") MUST match FIPS 180-4 empty-string vector")
    (is (= "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
           (storage/sha256-hex "abc"))
        "SHA-256(\"abc\") MUST match FIPS 180-4 single-block vector")
    (is (= "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
           (storage/sha256-hex "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"))
        "SHA-256(448-bit boundary) MUST match FIPS 180-4 multi-block vector")
    (is (= (storage/sha256-hex (make-bytes [0x00 0x61 0x62 0x63]))
           (storage/compute-rfc6962-root ["abc"]))
        "RFC 6962 single-leaf root MUST equal SHA-256(0x00 || leaf-bytes)")))
