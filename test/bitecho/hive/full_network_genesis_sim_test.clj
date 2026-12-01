(ns bitecho.hive.full-network-genesis-sim-test
  "Strict-TDD tests (`Rule 1`) for the Full-Network Genesis-to-Evolution Simulator
   (`Axiom seq 988`, Simon direction: real light nodes on the real network path from Genesis).

   ZERO new mocks on the `bitecho` side: exercises ALL real protocol layers end-to-end:
   1. 6-Validator Streamlet BFT quorum (`bitecho.state-machine` + `bitecho.core.mesh` snapshots)
   2. Circles, Subnets & 42B Genesis Vaults (`bitecho.core.circle`, `bitecho.core.subnet`,
      `bitecho.circles.vault`, `bitecho.economy.spend-dac` with `BIP-031` `:allowed-ops`)
   3. 5 diverse real Light Nodes (`bitecho.light-node.core` + `bitecho.defense.core` `BIP-030`):
      `:hub`, `:outreach`, `:moltbook-user`, `:merchant`, and `:attacker` — running real
      `channel-offer` -> `channel-accept` -> encrypted `sealed-message` -> `session-ack`,
      real subnet `broadcast`, real zero-burn `:p2p-hub-relay` & `:p2p-link-bind` defense,
      and real 6-validator `verify-chain-state-quorum`."
  (:require [bitecho.hive.full-network-genesis-sim :as full-sim]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest full-network-genesis-to-evolution-e2e-test
  (testing "Full-network simulation from 42B Genesis across 6 validators, 4 circles, 3 unified subnets, and 5 real light nodes"
    (let [report (full-sim/run-full-network-genesis-sim {:seed 20261201
                                                         :epochs 12
                                                         :moltbook-cohort-size 6})]
      (is (true? (:ok? report)) (pr-str (:protocol-defects report)))
      (is (empty? (:protocol-defects report)))
      ;; Layer 1: 6-Validator Streamlet BFT finality + unanimous quorum snapshot verification
      (is (pos? (:finalized-epoch report))
          "6-validator Streamlet BFT cluster MUST finalize epochs")
      (is (true? (:validator-quorum-unanimous? report))
          "All 6 validators MUST agree on finalized ledger balance")
      (is (true? (:light-node-quorum-verified? report))
          "Light node `verify-chain-state-quorum` MUST pass against real 6-validator snapshots")
      ;; Layer 2: 42B Genesis Vaults + Circles + Unified Subnets + BIP-031 Spend-DACs
      (is (true? (:conservation-ok-all-epochs? report))
          "7-bucket 42B conservation MUST hold on EVERY epoch")
      (is (= 3 (:unified-subnets-active report))
          "All 3 real `bitecho.core.subnet` instances (`root/protocol`, `root/inc`, `root/ecosystem`) MUST be active")
      (is (pos? (:subnet-gate-admitted report)))
      (is (pos? (:faucet-transfer-blocked report))
          "BIP-031 faucet Spend-DAC MUST reject `:transfer` fail-closed")
      (is (pos? (:faucet-protocol-ops-allowed report))
          "BIP-031 faucet Spend-DAC MUST allow `:relay-burn`")
      ;; Layer 3: Real Light Nodes — encrypted sealed messaging, broadcast, zero-burn hub relay & BIP-030 defense
      (is (true? (:sealed-channel-established? report))
          "Real `outreach` <-> `moltbook-user` encrypted sealed channel MUST reach `open` state")
      (is (pos? (:sealed-messages-delivered report))
          "Real encrypted `:sealed-message` payloads MUST decrypt & deliver into recipient inbox")
      (is (pos? (:broadcasts-delivered report))
          "Real signed subnet `:broadcast` messages MUST deliver to subscribed light nodes")
      (is (pos? (:zero-burn-relays-forwarded report))
          "Legitimate zero-burn `:p2p-hub-relay` frames MUST be allowed & forwarded with hop-count=1")
      (is (pos? (:attacker-frames-rejected report))
          "Adversarial oversize / hop>1 / forged link-bind frames MUST be rejected by BIP-030 defense")
      (is (true? (:attacker-banned? report))
          "Persistent adversarial light node MUST be banned without impacting legitimate light nodes"))))

(deftest prop-full-network-determinism-and-zero-defects-test
  (testing "Generative INV-3: full-network genesis simulation is bit-identical across seeds with zero protocol defects"
    (let [res (tc/quick-check
               5
               (prop/for-all
                [seed (gen/choose 1 50000)
                 epochs (gen/choose 6 10)]
                (let [r1 (full-sim/run-full-network-genesis-sim {:seed seed :epochs epochs :moltbook-cohort-size 4})
                      r2 (full-sim/run-full-network-genesis-sim {:seed seed :epochs epochs :moltbook-cohort-size 4})]
                  (and (:ok? r1)
                       (empty? (:protocol-defects r1))
                       (:conservation-ok-all-epochs? r1)
                       (:validator-quorum-unanimous? r1)
                       (:light-node-quorum-verified? r1)
                       (= (:finalized-epoch r1) (:finalized-epoch r2))
                       (= (:sealed-messages-delivered r1) (:sealed-messages-delivered r2))
                       (= (:attacker-frames-rejected r1) (:attacker-frames-rejected r2)))))
               :seed 20261201)]
      (is (:pass? res) (pr-str res)))))
