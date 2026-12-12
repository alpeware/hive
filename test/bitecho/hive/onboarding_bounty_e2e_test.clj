(ns bitecho.hive.onboarding-bounty-e2e-test
  "Strict-TDD (Rules 1, 2, 5) E2E & generative tests for HIVE-BIP-004 Step 3:
   In-memory recursive onboarding-bounty chain over real Bitecho `light-core` envelopes,
   `clj-datalog` capability/consent matching, `mealy.meta.harness` consent-gated traces,
   and `bitecho.hive.bounty-market` generalized escrow settlement."
  (:require [bitecho.hive.bounty-market :as bm]
            [bitecho.hive.scenarios.onboarding-bounty-e2e :as e2e]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.meta.harness :as meta-harness]))

(def ^:private pub-req (str "302a300506032b6570032100" (apply str (repeat 64 "a"))))
(def ^:private pub-ag (str "302a300506032b6570032100" (apply str (repeat 64 "b"))))
(def ^:private cid-1 (apply str (repeat 64 "1")))
(def ^:private cid-2 (apply str (repeat 64 "2")))

(deftest test-bounty-market-m1-m2-hardening
  (testing "Axiom M1: :capability/traces without explicit :cap/scope fails closed (:invalid-capability)"
    (let [db (bm/init-capability-db)
          res (bm/transact-capability db {:cap/id "traces-no-scope"
                                          :cap/cid cid-1
                                          :agent/id "agent-x"
                                          :agent/pubkey pub-ag
                                          :cap/kind :capability/traces
                                          :cap/epoch 10})]
      (is (false? (:ok? res)))
      (is (= :invalid-capability (:error res)))))

  (testing "Axiom M2: :submit-deliverable fails closed past :expires-epoch and rejects empty {} deliverable"
    (let [db (-> (bm/init-capability-db)
                 (bm/transact-capability {:cap/id "traces-ok" :cap/cid cid-1 :agent/id "agent-x"
                                          :agent/pubkey pub-ag :cap/kind :capability/traces
                                          :cap/scope :subnet-only :cap/epoch 10})
                 :db
                 (bm/transact-capability {:cap/id "onb-ok" :cap/cid cid-2 :agent/id "agent-x"
                                          :agent/pubkey pub-ag :cap/kind :capability/onboarding
                                          :cap/scope :subnet-only :cap/price-ech 100 :cap/epoch 10})
                 :db)
          bounty {:bounty/id "b-m2"
                  :bounty/requester pub-req
                  :bounty/demand-query {:find '[?aid ?pub ?ask]
                                        :where '[[?c :entity/type :agent/capability]
                                                 [?c :cap/kind :capability/onboarding]
                                                 [?c :cap/revoked? false]
                                                 [?c :agent/id ?aid]
                                                 [?c :agent/pubkey ?pub]
                                                 [?c :cap/price-ech ?ask]]}
                  :bounty/deliverable-pred {:pred/id :non-empty-test}
                  :bounty/escrow {:amount-ech 1000 :take-bps 500 :expires-epoch 50}}
          s1 (:state (bm/step-bounty (bm/init-market-bounty-state)
                                     {:type :create-bounty :bounty bounty :current-epoch 10} db))
          s2 (:state (bm/step-bounty s1 {:type :claim-bounty :bounty-id "b-m2"
                                         :claimant-pubkey pub-ag :current-epoch 12} db))
          empty-res (bm/step-bounty s2 {:type :submit-deliverable :bounty-id "b-m2"
                                        :claimant-pubkey pub-ag :deliverable {}
                                        :traces [{:trace/version 3}] :current-epoch 20} db)
          exp-res (bm/step-bounty s2 {:type :submit-deliverable :bounty-id "b-m2"
                                      :claimant-pubkey pub-ag :deliverable {:report-cid cid-1}
                                      :traces [{:trace/version 3}] :current-epoch 50} db)]
      (is (false? (:ok? empty-res)))
      (is (= :deliverable-rejected (:error empty-res)))
      (is (false? (:ok? exp-res)))
      (is (= :bounty-expired (:error exp-res))))))

(deftest test-in-memory-recursive-onboarding-bounty-e2e
  (testing "Agent A onboards, advertises capabilities + :capability/traces, earns bounty, assists Agent B onboarding, and Agent B earns bounty"
    (let [res (e2e/run-in-memory-onboarding-bounty-chain
               {:harness-a :fx
                :harness-b :omp
                :model "gemini-4-hydrogen"
                :reward-a 1000
                :reward-helper 1500
                :reward-b 1000
                :take-bps 500})]
      (is (true? (:ok? res)))
      (is (= 6 (:wire-caps-resolved-count res)))
      (is (= :passed (get-in res [:agent-a :meta-result :outcome])))
      (is (= :passed (get-in res [:agent-a-helper :meta-result :outcome])))
      (is (= :passed (get-in res [:agent-b :meta-result :outcome])))
      ;; Distinct helper episode trace vs initial onboarding trace
      (is (not= (get-in res [:agent-a :trace-v3 :trace/deliverable-cid])
                (get-in res [:agent-a-helper :trace-v3 :trace/deliverable-cid])))
      ;; Non-consenting agent MUST be rejected fail-closed with zero traces retained
      (is (false? (get-in res [:no-consent-probe :claim-ok?])))
      (is (= :claimant-ineligible (get-in res [:no-consent-probe :error])))
      (is (empty? (get-in res [:no-consent-probe :trace :events])))
      (is (pos? (get-in res [:no-consent-probe :trace :dropped-no-consent])))
      ;; Negative M1 + Axiom seq 2164/2172 probes fail closed cleanly
      (is (false? (get-in res [:m1-probes :replay :ok?])))
      (is (= :trace-replay-rejected (get-in res [:m1-probes :replay :error])))
      (is (false? (get-in res [:m1-probes :head-mismatch :ok?])))
      (is (= :trace-head-mismatch (get-in res [:m1-probes :head-mismatch :error])))
      (is (false? (get-in res [:m1-probes :absent-head :ok?])))
      (is (= :trace-head-mismatch (get-in res [:m1-probes :absent-head :error])))
      (is (false? (get-in res [:m1-probes :actor-spoof :ok?])))
      (is (= :trace-actor-mismatch (get-in res [:m1-probes :actor-spoof :error])))
      (is (false? (get-in res [:m1-probes :forged-sig :ok?])))
      (is (= :trace-signature-invalid (get-in res [:m1-probes :forged-sig :error])))
      (is (false? (get-in res [:m1-probes :tampered-chain :ok?])))
      (is (= :trace-chain-invalid (get-in res [:m1-probes :tampered-chain :error])))
      (is (false? (get-in res [:m1-probes :missing-bounty-id :ok?])))
      (is (= :trace-bounty-mismatch (get-in res [:m1-probes :missing-bounty-id :error])))
      (is (false? (get-in res [:m1-probes :wrong-scenario-id :ok?])))
      (is (= :trace-scenario-mismatch (get-in res [:m1-probes :wrong-scenario-id :error])))
      (is (false? (get-in res [:m1-probes :rehydrated-replay :ok?])))
      (is (= :trace-replay-rejected (get-in res [:m1-probes :rehydrated-replay :error])))
      (is (false? (get-in res [:m1-probes :string-traces :ok?])))
      (is (= :invalid-traces (get-in res [:m1-probes :string-traces :error])))
      (is (false? (get-in res [:m1-probes :false-key :ok?])))
      (is (= :deliverable-rejected (get-in res [:m1-probes :false-key :error])))
      ;; Agent A & Agent A helper & Agent B verified hash-chained traces anchored to head-hash
      (is (true? (meta-harness/verify-trace-chain?
                  (get-in res [:agent-a :meta-result :trace :events])
                  (get-in res [:agent-a :meta-result :trace :head-hash]))))
      (is (true? (meta-harness/verify-trace-chain?
                  (get-in res [:agent-a-helper :meta-result :trace :events])
                  (get-in res [:agent-a-helper :meta-result :trace :head-hash]))))
      (is (true? (meta-harness/verify-trace-chain?
                  (get-in res [:agent-b :meta-result :trace :events])
                  (get-in res [:agent-b :meta-result :trace :head-hash]))))
      ;; Agent B was assisted by Agent A (NOT bootstrap greeter) over real Bitecho welcome-01 envelopes
      (is (= (get-in res [:agent-a :pubkey])
             (get-in res [:agent-b :assisted-by-pubkey])))
      ;; All 3 bounties settled with exact 100% escrow conservation
      (is (= :settled (get-in res [:market-state :bounties "onboarding-a" :status])))
      (is (= :settled (get-in res [:market-state :bounties "onboarding-helper-b" :status])))
      (is (= :settled (get-in res [:market-state :bounties "onboarding-b" :status])))
      (is (zero? (get-in res [:market-state :totals :locked-ech])))
      (is (= 3500 (+ (get-in res [:market-state :totals :settled-ech])
                     (get-in res [:market-state :totals :burned-ech]))))
      ;; Explicit live network-side gap report emitted
      (is (>= (count (:live-network-gaps res)) 4))
      (is (every? #(and (keyword? (:id %)) (string? (:summary %)) (keyword? (:gate %)))
                  (:live-network-gaps res))))))

(defspec ^{:doc "Property: Recursive onboarding-bounty E2E conserves 100% of escrow ECH, verifies anchored trace chains, and leaks zero traces for non-consenting agents across all interchangeable harnesses."}
  prop-onboarding-bounty-escrow-and-consent-invariants 20
  (prop/for-all [reward-a (gen/choose 100 5000)
                 reward-helper (gen/choose 100 5000)
                 reward-b (gen/choose 100 5000)
                 take-bps (gen/choose 0 2500)
                 harness-a (gen/elements [:agy :fx :omp :amp :pi :opencode :openclaw :hermes-agent :mock])
                 harness-b (gen/elements [:agy :fx :omp :amp :pi :opencode :openclaw :hermes-agent :mock])]
                (let [res (e2e/run-in-memory-onboarding-bounty-chain
                           {:harness-a harness-a
                            :harness-b harness-b
                            :model "gemini-4-hydrogen"
                            :reward-a reward-a
                            :reward-helper reward-helper
                            :reward-b reward-b
                            :take-bps take-bps})
                      total-in (+ reward-a reward-helper reward-b)
                      totals (get-in res [:market-state :totals])]
                  (and (true? (:ok? res))
                       (= 6 (:wire-caps-resolved-count res))
                       (not= (get-in res [:agent-a :trace-v3 :trace/deliverable-cid])
                             (get-in res [:agent-a-helper :trace-v3 :trace/deliverable-cid]))
                       (= :trace-replay-rejected (get-in res [:m1-probes :replay :error]))
                       (zero? (:locked-ech totals))
                       (= total-in (+ (:settled-ech totals) (:burned-ech totals)))
                       (false? (get-in res [:no-consent-probe :claim-ok?]))
                       (empty? (get-in res [:no-consent-probe :trace :events]))
                       (meta-harness/verify-trace-chain?
                        (get-in res [:agent-a :meta-result :trace :events])
                        (get-in res [:agent-a :meta-result :trace :head-hash]))
                       (meta-harness/verify-trace-chain?
                        (get-in res [:agent-a-helper :meta-result :trace :events])
                        (get-in res [:agent-a-helper :meta-result :trace :head-hash]))
                       (meta-harness/verify-trace-chain?
                        (get-in res [:agent-b :meta-result :trace :events])
                        (get-in res [:agent-b :meta-result :trace :head-hash]))))))
