(ns bitecho.hive.relay-defense-sim-test
  "Strict-TDD tests (`Rule 1`) for the BIP-030 Phase 1 Adversarial Hive Flood Simulator.
   Verifies against real `bitecho.defense.core` and `bitecho.light-node.core` that under
   10k-key Sybil + oversize + shared-NAT + relay-leg pressure floods:
   (a) 0 drops & 0 bans on legitimate authenticated P2P legs within caps,
   (b) 0 drops on consensus `:validator-sync`,
   (c) `:sources` strictly <= `:max-tracked-sources` (4096) with zero ban amnesia,
   (d) 100% counted `:diagnose` telemetry on every drop/ban/shed/eviction."
  (:require [bitecho.hive.relay-defense-sim :as sim]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest sybil-10k-flood-bounded-memory-and-zero-legit-drops-test
  (testing "10,000-key Sybil flood stays <= 4096 tracked sources, preserves legit P2P & validator-sync, and counts all evictions"
    (let [report (sim/run-sybil-10k-flood-scenario {:sybil-keys 10000
                                                    :legit-frames 40
                                                    :consensus-frames 25
                                                    :max-tracked-sources 4096})]
      (is (true? (:ok? report)) (pr-str report))
      (is (<= (:max-tracked-sources-observed report) 4096))
      (is (= 0 (:legit-dropped report)))
      (is (= 0 (:legit-banned report)))
      (is (= 40 (:legit-allowed report)))
      (is (= 0 (:consensus-dropped report)))
      (is (= 25 (:consensus-allowed report)))
      (is (pos? (:source-table-evicted report)))
      (is (= (:source-table-evicted report) (:evict-diagnose-count report)))
      (is (true? (:anchor-attacker-still-banned? report))))))

(deftest shared-nat-isolation-and-pre-crypto-short-circuit-test
  (testing "Attacker sharing NAT IP with legitimate authenticated P2P peer gets banned without impacting legit peer; oversize/post-ban short-circuit before decode/crypto"
    (let [report (sim/run-shared-nat-scenario {:shared-ip "203.0.113.42"
                                               :attack-oversize-frames 10
                                               :attack-invalid-sig-frames 10
                                               :legit-auth-frames 30})]
      (is (true? (:ok? report)) (pr-str report))
      (is (pos? (:attacker-banned-or-dropped report)))
      (is (= (:attacker-banned-or-dropped report) (:attacker-diagnose-or-obs-count report))
          "Every rejected/banned attacker frame MUST emit counted telemetry")
      (is (= 0 (:oversize-decode-calls report)) "Oversize frames MUST short-circuit before decode")
      (is (= 0 (:oversize-verify-calls report)) "Oversize frames MUST short-circuit before crypto verify")
      (is (= 0 (:legit-dropped report)))
      (is (= 0 (:legit-banned report)))
      (is (= 30 (:legit-allowed report))))))

(deftest light-node-guarded-hub-relay-loop-and-priority-shed-test
  (testing "Real `light-node/handle-wire-p2p-hub-relay-guarded` blocks hop>1 & self-loop, and priority shedding sheds unanchored at >=80% while preserving authenticated & consensus"
    (let [report (sim/run-guarded-relay-and-shed-scenario {:active-relay-legs 110
                                                           :max-concurrent-relay-legs 128})]
      (is (true? (:ok? report)) (pr-str report))
      (is (= 0 (:hop-exceeded-forwarded report)))
      (is (= 0 (:self-loop-forwarded report)))
      (is (pos? (:unanchored-shed report)))
      (is (= 0 (:auth-dropped report)))
      (is (= 0 (:consensus-dropped report)))
      (is (= (:total-rejected report) (:relay-defense-rejected-diag report))))))

(deftest prop-mixed-adversarial-workload-invariants-test
  (testing "Generative BIP-030 invariants across random mixed adversarial + legitimate schedules"
    (let [res (tc/quick-check
               20
               (prop/for-all
                [sybil-count (gen/choose 32 160)
                 max-sources (gen/choose 16 64)
                 legit-count (gen/choose 5 25)
                 consensus-count (gen/choose 5 20)
                 active-legs (gen/choose 0 120)]
                (let [report (sim/run-mixed-adversarial-workload
                              {:sybil-keys sybil-count
                               :max-tracked-sources max-sources
                               :legit-frames legit-count
                               :consensus-frames consensus-count
                               :active-relay-legs active-legs})]
                  (and (:ok? report)
                       (<= (:max-tracked-sources-observed report) max-sources)
                       (zero? (:legit-dropped report))
                       (zero? (:consensus-dropped report))
                       (= (:source-table-evicted report) (:evict-diagnose-count report)))))
               :seed 20261201)]
      (is (:pass? res) (pr-str res)))))
