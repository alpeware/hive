(ns bitecho.hive.full-network-genesis-sim-test
  "Strict-TDD tests (`Rule 1`) for the Full-Network Genesis-to-Evolution Simulator v2
   (`Axiom seq 988/992`, closes M1–M5, L1–L4, L7, L8).

   ZERO new mocks on the `bitecho` side: exercises ALL 3 real protocol layers end-to-end
   with Layer-1 validator fault injection + BIP-029 self-heal, Layer-2 viral-wave + steady-state
   42B vaults + permissioned outsider rejection + dynamic child-circle evolution, and Layer-3
   6 real light nodes (including dynamic `:late-joiner`, fresh-source `hop=2` `:relay-loop-or-ttl`,
   default `:ban-threshold 10` ban, and post-ban legit zero-burn relay)."
  (:require [bitecho.hive.full-network-genesis-sim :as full-sim]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest full-network-genesis-to-evolution-e2e-test
  (testing "Full-network simulation v2 (viral-wave + validator fault injection + dynamic evolution + post-ban liveness)"
    (let [report (full-sim/run-full-network-genesis-sim {:seed 20261201
                                                         :epochs 12
                                                         :moltbook-cohort-size 6
                                                         :demand-regime :viral-wave})]
      (is (true? (:ok? report)) (pr-str (:protocol-defects report)))
      (is (empty? (:protocol-defects report)))
      ;; Layer 1: 6-Validator Streamlet BFT + `:ns1` offline fault injection + BIP-029 self-heal (M1)
      (is (pos? (:finalized-epoch report)))
      (is (true? (:validator-quorum-unanimous? report)))
      (is (= 9997000 (:validator-fault-healed-balance report))
          "All 6 validators including restarted `:ns1` MUST converge to exact post-burn balance 9,997,000")
      (is (true? (:light-node-quorum-verified? report)))
      ;; Layer 2: 42B Genesis Vaults (viral-wave, M2) + Subnets (L3) + Dynamic Circle Evolution (M3)
      (is (true? (:conservation-ok-all-epochs? report)))
      (is (= 3 (:unified-subnets-active report)))
      (is (= 3 (:subnet-gate-admitted report)) "Non-cold allowlisted member MUST be admitted on all 3 subnets (L3)")
      (is (= 2 (:subnet-outsiders-rejected report)) "Outsider MUST be rejected on both permissioned subnets (L3)")
      (is (true? (:dynamic-circle-verified? report)) "Dynamic child circle MUST verify mid-evolution (M3)")
      (is (= 12 (:faucet-transfer-blocked report)))
      (is (= 12 (:faucet-protocol-ops-allowed report)))
      ;; Layer 3: Exact-count deliveries (L2), fresh-source hop=2 (M4), default ban=10 (L7), post-ban relay (M5)
      (is (true? (:sealed-channel-established? report)))
      (is (= 2 (:sealed-messages-delivered report)))
      (is (= 3 (:broadcasts-delivered report)) "All 3 peers including dynamic `:late-joiner` MUST receive broadcast")
      (is (= 2 (:zero-burn-relays-forwarded report)) "Both pre-ban AND post-ban legit relays MUST forward")
      (is (true? (:post-ban-legit-relay-ok? report)) "Post-ban legit relay MUST succeed with zero impact (M5)")
      (is (true? (:hop2-loop-reason-verified? report)) "Fresh-source hop=2 MUST return exact :relay-loop-or-ttl (M4)")
      (is (= 5 (:attacker-frames-rejected report)))
      (is (true? (:attacker-banned? report))))))

(deftest prop-full-network-determinism-and-zero-defects-test
  (testing "Generative INV-3 (Axiom L1): full-report bit-identical determinism across BOTH steady-state and viral-wave regimes with explicit seed"
    (let [res (tc/quick-check
               4
               (prop/for-all
                [seed (gen/choose 1 50000)
                 epochs (gen/choose 6 10)
                 regime (gen/elements [:steady-state :viral-wave])]
                (let [opts {:seed seed :epochs epochs :moltbook-cohort-size 4 :demand-regime regime}
                      r1 (full-sim/run-full-network-genesis-sim opts)
                      r2 (full-sim/run-full-network-genesis-sim opts)]
                  (and (:ok? r1)
                       (empty? (:protocol-defects r1))
                       (= r1 r2))))
               :seed 20261201)]
      (is (:pass? res) (pr-str res)))))
