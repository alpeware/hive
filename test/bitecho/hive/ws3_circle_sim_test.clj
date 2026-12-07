(ns bitecho.hive.ws3-circle-sim-test
  "Strict-TDD tests (`Rule 1`) for the WS3 Circle, Vault & Spend-DAC Allocation Simulator
   (`Axiom seq 974 / 985 / 991`). Runs 100% real `alpeware/bitecho` protocol code (ZERO new mocks):
   - Ratified 42B genesis split (45% genesis: 10% Bootstrap / 15% Team / 10% Genesis Partners / 10% Ecosystem Grants; 55% unallocated)
   - Real `bitecho.core.circle` entity descriptors & signature verification
   - Real `bitecho.circles.vault` vaults, `issue-vault-spend-dac`, `spend-via-vault-dac`,
     and 7-bucket `verify-7-bucket-conservation` at every epoch
   - Real `bitecho.economy.spend-dac` agent-to-agent delegation (Moltbook outreach cohorts)
   - Candidate WS3 circle structure & §11 allocation sweep across `:steady-state`,
     `:viral-wave`, and `:extended-surge` regimes."
  (:require [bitecho.hive.ws3-circle-sim :as ws3]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest genesis-42b-split-and-circle-hierarchy-test
  (testing "Real 42B genesis split + WS3 circle descriptors + 7-bucket conservation hold on init"
    (let [sim0 (ws3/init-ws3-network {:seed 20261201
                                      :topology :nested-4-circle
                                      :allocation-profile :balanced-growth})]
      (is (true? (:ok? sim0)) (pr-str (:protocol-defects sim0)))
      (is (empty? (:protocol-defects sim0)))
      (is (= 42000000000 (:genesis-supply-ech sim0)))
      (is (= 23100000000 (get-in sim0 [:vault-state :root-unallocated])))
      (is (true? (:ok? (:conservation sim0))))
      (is (>= (count (:circles sim0)) 4))
      (is (every? :verified? (vals (:circles sim0)))))))

(deftest agent-to-agent-delegation-and-moltbook-cohort-test
  (testing "Lead outreach agent receives real vault-spend-dac, funds Moltbook cohort, and enforces Spend-DAC caps & revocation fail-closed"
    (let [report (ws3/run-ws3-trial {:seed 20261201
                                     :topology :nested-4-circle
                                     :allocation-profile :balanced-growth
                                     :epochs 24
                                     :moltbook-cohort-size 12
                                     :faucet-agents-per-epoch 4
                                     :fx-bridge-volume-per-epoch 500000})]
      (is (true? (:ok? report)) (pr-str report))
      (is (empty? (:protocol-defects report)))
      (is (true? (:conservation-ok-all-epochs? report)))
      (is (pos? (:moltbook-agents-onboarded report)))
      (is (pos? (:agent-subdelegations-executed report)))
      (is (pos? (:overspend-attempts-rejected report))
          "Real Spend-DAC MUST reject overspend attempts fail-closed")
      (is (pos? (:revoked-dac-attempts-rejected report))
          "Real Spend-DAC MUST reject debits after revocation fail-closed")
      (is (= 24 (:faucet-transfer-blocked report))
          "Real BIP-031 faucet Spend-DAC MUST reject :transfer fail-closed")
      (is (= 24 (:faucet-protocol-ops-allowed report))
          "Real BIP-031 faucet Spend-DAC MUST allow :relay-burn")
      (is (pos? (:faucet-drips-settled report)))
      (is (pos? (:fx-bridge-settlements report))))))

(deftest ws3-topology-and-allocation-sweep-test
  (testing "Sweeps all candidate WS3 circle topologies x allocation profiles deterministically and ranks optimal configuration"
    (let [sweep (ws3/run-ws3-allocation-sweep {:seed 20261201
                                               :epochs 18
                                               :moltbook-cohort-size 10})]
      (is (true? (:ok? sweep)) (pr-str (:protocol-defects sweep)))
      (is (empty? (:protocol-defects sweep)))
      (is (= (* (count ws3/candidate-topologies)
                (count ws3/candidate-allocation-profiles))
             (count (:results sweep))))
      (is (every? :conservation-ok-all-epochs? (:results sweep)))
      (is (some? (:recommended sweep)))
      (is (number? (get-in sweep [:recommended :composite-score])))))

  (testing "Viral-wave stress regime cleanly separates §11 allocation profiles while preserving 7-bucket conservation"
    (let [vw (ws3/run-ws3-viral-wave-sweep {:seed 20261201 :epochs 24 :moltbook-cohort-size 12})
          by-prof (into {} (for [r (:results vw)
                                 :when (= :nested-4-circle (:topology r))]
                             [(:allocation-profile r) r]))]
      (is (true? (:ok? vw)) (pr-str (:protocol-defects vw)))
      (is (empty? (:protocol-defects vw)))
      (is (every? :conservation-ok-all-epochs? (:results vw)))
      (is (pos? (:vault-cap-throttles (:conservative-custody by-prof)))
          ":conservative-custody MUST throttle under viral-wave surge")
      (is (> (:composite-score (:viral-ready-tiered by-prof))
             (:composite-score (:conservative-custody by-prof)))
          ":viral-ready-tiered MUST outperform :conservative-custody under viral-wave surge")
      (is (contains? #{:nested-4-circle-pooled :flat-3-circle} (get-in vw [:recommended :topology]))
          "Pooled 4.2B ecosystem vault topology MUST rank #1 under planned 100M/50M/50M viral surge")
      (is (<= (get-in vw [:recommended :vault-cap-throttles]) 2)
          "Pooled optimal config MUST stay within <= 2 throttles across 13-epoch 100M/50M/50M surge")
      (is (= 17 (get-in vw [:recommended :first-throttle-epoch]))
          "Exact throttle boundary epoch MUST be 17 under 100M/50M/50M surge (Axiom M2/N2)"))))

(deftest extended-surge-boundary-and-artifact-pin-test
  (testing "Extended 24-epoch surge exercises exact throttle boundary at epoch 17 and matches committed CRN artifact (Axiom M1/M4/N2)"
    (let [ext (ws3/run-ws3-allocation-sweep {:seed 20261201
                                             :epochs 40
                                             :moltbook-cohort-size 24
                                             :demand-regime :extended-surge})
          rec (:recommended ext)
          art-file (io/file "docs/research/ws3-allocation-sweep-results.edn")]
      (is (true? (:ok? ext)) (pr-str (:protocol-defects ext)))
      (is (empty? (:protocol-defects ext)))
      (is (= 17 (:first-throttle-epoch rec))
          "Pooled 4.2B ecosystem vault MUST hit first :vault-dac-epoch-cap-exceeded throttle at exact epoch 17")
      (is (= 15 (:vault-cap-throttles rec)))
      (is (.exists art-file) "Committed CRN artifact MUST exist")
      (let [art (edn/read-string (slurp art-file))]
        (is (= "bitecho.hive.ws3-allocation-sweep/v4" (:schema art)))
        (is (= 20261201 (:seed art)))
        (is (= 24 (:moltbook-cohort-size art)))
        (is (= 24 (count (:steady-state-baseline art))))
        (is (= 24 (count (:viral-wave-13ep art))))
        (is (= 24 (count (:extended-surge-24ep art))))
        (is (= (:composite-score rec)
               (:composite-score (first (:extended-surge-24ep art))))
            "Live extended-surge top composite score MUST match committed CRN artifact bit-for-bit")
        (is (= :conservative-custody
               (:allocation-profile (first (:steady-state-baseline art))))
            "Under steady-state, split conservative profile wins on the measured blast term (Axiom M1)")))))

(deftest prop-ws3-conservation-and-determinism-test
  (testing "Generative invariant (Axiom L2 / INV-3): across steady-state AND viral-wave regimes with explicit seed, 7-bucket conservation and bit-identical determinism hold with zero protocol defects"
    (let [res (tc/quick-check
               12
               (prop/for-all
                [seed (gen/choose 1 100000)
                 topo (gen/elements ws3/candidate-topologies)
                 prof (gen/elements ws3/candidate-allocation-profiles)
                 regime (gen/elements [:steady-state :viral-wave])
                 cohort (gen/choose 4 12)]
                (let [opts {:seed seed
                            :topology topo
                            :allocation-profile prof
                            :demand-regime regime
                            :epochs 12
                            :moltbook-cohort-size cohort}
                      r1 (ws3/run-ws3-trial opts)
                      r2 (ws3/run-ws3-trial opts)]
                  (and (:ok? r1)
                       (empty? (:protocol-defects r1))
                       (:conservation-ok-all-epochs? r1)
                       (= (:final-vault-balances r1) (:final-vault-balances r2))
                       (= (:composite-score r1) (:composite-score r2)))))
               :seed 20261201)]
      (is (:pass? res) (pr-str res)))))
