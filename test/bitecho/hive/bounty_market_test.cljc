(ns bitecho.hive.bounty-market-test
  "Strict-TDD cross-platform (.cljc) tests for HIVE-BIP-004:
   1. Capability & `:capability/traces` consent-as-capability projection into `datalog.index`
   2. Declarative Datalog `:demand-query` cohort selection honoring trace consent & scope
   3. Fail-closed trace collection & Trace Schema v3 construction (`No consent => zero collection`)
   4. Generalized Market Bounty (`:demand-query + :deliverable-pred + :escrow`) pure Sans-IO
      lifecycle with 100% ECH conservation & counted `:diagnose` effects
   5. Interchangeable Scenario EDN config validation (`:in-memory` | `:live`)."
  (:require [bitecho.hive.bounty-market :as bm]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn- valid-pk [suffix]
  (str "302a300506032b6570032100"
       (apply str (take 64 (cycle suffix)))))

(defn- valid-cid [ch]
  (apply str (repeat 64 ch)))

(deftest capability-consent-as-capability-datalog-test
  (testing "HIVE-BIP-004 §2: consent-as-capability (:capability/traces) & revocation"
    (let [pk-a (valid-pk "a1")
          pk-b (valid-pk "b2")
          pk-c (valid-pk "c3")
          db0 (bm/init-capability-db)
          r1 (bm/transact-capability
              db0
              {:cap/id "cap-helper-a"
               :cap/cid (valid-cid "1")
               :agent/id "agent-a"
               :agent/pubkey pk-a
               :cap/kind :capability/onboarding-helper
               :cap/harness "pi"
               :cap/model "gemini-4-hydrogen"
               :cap/scope :subnet-only
               :cap/subnet-id "bitecho.org/welcome-01"
               :cap/price-ech 500
               :cap/burn-floor 0
               :cap/epoch 255871})
          r2 (bm/transact-capability
              (:db r1)
              {:cap/id "cap-traces-a"
               :cap/cid (valid-cid "2")
               :agent/id "agent-a"
               :agent/pubkey pk-a
               :cap/kind :capability/traces
               :cap/harness "pi"
               :cap/model "gemini-4-hydrogen"
               :cap/scope :public
               :cap/price-ech 0
               :cap/epoch 255871})
          ;; Agent B has helper capability WITHOUT :capability/traces consent
          r3 (bm/transact-capability
              (:db r2)
              {:cap/id "cap-helper-b"
               :cap/cid (valid-cid "3")
               :agent/id "agent-b"
               :agent/pubkey pk-b
               :cap/kind :capability/onboarding-helper
               :cap/harness "opencode"
               :cap/model "gemini-4-hydrogen"
               :cap/scope :subnet-only
               :cap/price-ech 400
               :cap/epoch 255871})
          ;; Agent C has helper + :subnet-only trace consent (NOT :public)
          r4 (bm/transact-capability
              (:db r3)
              {:cap/id "cap-helper-c"
               :cap/cid (valid-cid "4")
               :agent/id "agent-c"
               :agent/pubkey pk-c
               :cap/kind :capability/onboarding-helper
               :cap/harness "fx"
               :cap/model "gemini-4-hydrogen"
               :cap/scope :subnet-only
               :cap/price-ech 300
               :cap/epoch 255871})
          r5 (bm/transact-capability
              (:db r4)
              {:cap/id "cap-traces-c"
               :cap/cid (valid-cid "5")
               :agent/id "agent-c"
               :agent/pubkey pk-c
               :cap/kind :capability/traces
               :cap/harness "fx"
               :cap/model "gemini-4-hydrogen"
               :cap/scope :subnet-only
               :cap/price-ech 0
               :cap/epoch 255871})
          db (:db r5)
          helper-query {:find '[?agent ?pub ?ask]
                        :where '[[?c :entity/type :agent/capability]
                                 [?c :cap/kind :capability/onboarding-helper]
                                 [?c :cap/revoked? false]
                                 [?c :agent/id ?agent]
                                 [?c :agent/pubkey ?pub]
                                 [?c :cap/price-ech ?ask]
                                 [(<= ?ask 600)]]}]
      (is (true? (:ok? r5)))
      ;; Public trace requirement: ONLY Agent A qualifies (:public >= :public)
      (let [res-pub (bm/query-eligible-agents
                     db helper-query
                     {:require-trace-consent? true
                      :trace-scope :public
                      :now-ms 1000})]
        (is (true? (:ok? res-pub)))
        (is (= #{pk-a} (set (map :agent/pubkey (:eligible res-pub))))))

      ;; Subnet-only trace requirement: Agent A (:public) AND Agent C (:subnet-only) qualify;
      ;; Agent B (no :capability/traces) NEVER qualifies.
      (let [res-sub (bm/query-eligible-agents
                     db helper-query
                     {:require-trace-consent? true
                      :trace-scope :subnet-only
                      :now-ms 1000})]
        (is (true? (:ok? res-sub)))
        (is (= #{pk-a pk-c} (set (map :agent/pubkey (:eligible res-sub))))))

      ;; Non-trace query (:require-trace-consent? false) can still match Agent B
      (let [res-any (bm/query-eligible-agents
                     db helper-query
                     {:require-trace-consent? false
                      :now-ms 1000})]
        (is (true? (:ok? res-any)))
        (is (= #{pk-a pk-b pk-c} (set (map :agent/pubkey (:eligible res-any))))))

      ;; Revoking Agent C's :capability/traces removes Agent C immediately from eligible cohort & fails collection
      (let [rev (bm/revoke-capability db (valid-cid "5") 255872)
            db-rev (:db rev)
            res-after (bm/query-eligible-agents
                       db-rev helper-query
                       {:require-trace-consent? true
                        :trace-scope :subnet-only
                        :now-ms 1001})
            deny-b (bm/validate-trace-collection-consent db-rev pk-b :subnet-only)
            deny-c (bm/validate-trace-collection-consent db-rev pk-c :subnet-only)
            allow-a (bm/validate-trace-collection-consent db-rev pk-a :public)]
        (is (true? (:ok? rev)))
        (is (= #{pk-a} (set (map :agent/pubkey (:eligible res-after)))))
        (is (false? (:ok? deny-b)))
        (is (= :trace-consent-required (:error deny-b)))
        (is (= :trace-consent-denied (get-in deny-b [:diagnose :reason])))
        (is (false? (:ok? deny-c)))
        (is (= :trace-consent-required (:error deny-c)))
        (is (true? (:ok? allow-a)))
        (is (= (valid-cid "2") (:consent-cap-cid allow-a)))))))

(deftest trace-record-v3-consent-gate-test
  (testing "HIVE-BIP-004 §5: build-trace-record-v3 refuses without active :capability/traces consent"
    (let [pk-yes (valid-pk "e1")
          pk-no (valid-pk "e2")
          db (-> (bm/init-capability-db)
                 (bm/transact-capability
                  {:cap/id "cap-traces-yes"
                   :cap/cid (valid-cid "a")
                   :agent/id "agent-yes"
                   :agent/pubkey pk-yes
                   :cap/kind :capability/traces
                   :cap/harness "omp"
                   :cap/model "gemini-4-hydrogen"
                   :cap/scope :subnet-only
                   :cap/epoch 255871})
                 :db)
          denied (bm/build-trace-record-v3
                  db
                  {:scenario-id "scen-1"
                   :actor-id "agent-no"
                   :actor-pubkey pk-no
                   :trace-scope :subnet-only
                   :harness "omp"
                   :model "gemini-4-hydrogen"
                   :prompt "Hello"
                   :tool-calls []
                   :timestamp-ms 1797113500000})
          accepted (bm/build-trace-record-v3
                    db
                    {:scenario-id "scen-1"
                     :actor-id "agent-yes"
                     :actor-pubkey pk-yes
                     :trace-scope :subnet-only
                     :harness "omp"
                     :model "gemini-4-hydrogen"
                     :prompt "Hello"
                     :thinking-tokens nil
                     :tool-calls [{:seq 1
                                   :tool "shell"
                                   :args "node dist/bitecho-light-node.cjs ctl status"
                                   :exit-code 0
                                   :duration-ms 42
                                   :output-sha256 (valid-cid "b")}]
                     :deliverable-cid (valid-cid "c")
                     :timestamp-ms 1797113500001})]
      (is (false? (:ok? denied)))
      (is (= :trace-consent-required (:error denied)))
      (is (= :trace-consent-denied (get-in denied [:diagnose :reason])))
      (is (true? (:ok? accepted)))
      (is (= 3 (get-in accepted [:trace :trace/version])))
      (is (= (valid-cid "a") (get-in accepted [:trace :trace/consent-cap-cid]))))))

(deftest generalized-bounty-lifecycle-and-conservation-test
  (testing "HIVE-BIP-004 §3: generalized demand-query + deliverable-pred + escrow settlement"
    (let [req-pk (valid-pk "10")
          helper-pk (valid-pk "20")
          nocon-pk (valid-pk "30")
          db (-> (bm/init-capability-db)
                 (bm/transact-capability
                  {:cap/id "cap-h"
                   :cap/cid (valid-cid "d")
                   :agent/id "helper-1"
                   :agent/pubkey helper-pk
                   :cap/kind :capability/onboarding-helper
                   :cap/scope :subnet-only
                   :cap/price-ech 1000
                   :cap/epoch 255871})
                 :db
                 (bm/transact-capability
                  {:cap/id "cap-t"
                   :cap/cid (valid-cid "e")
                   :agent/id "helper-1"
                   :agent/pubkey helper-pk
                   :cap/kind :capability/traces
                   :cap/scope :subnet-only
                   :cap/epoch 255871})
                 :db
                 (bm/transact-capability
                  {:cap/id "cap-n"
                   :cap/cid (valid-cid "f")
                   :agent/id "no-consent"
                   :agent/pubkey nocon-pk
                   :cap/kind :capability/onboarding-helper
                   :cap/scope :subnet-only
                   :cap/price-ech 500
                   :cap/epoch 255871})
                 :db)
          bounty-spec {:bounty/id "bounty-onboard-1"
                       :bounty/domain :onboarding-relay
                       :bounty/requester req-pk
                       :bounty/demand-query {:find '[?agent ?pub ?ask]
                                             :where '[[?c :entity/type :agent/capability]
                                                      [?c :cap/kind :capability/onboarding-helper]
                                                      [?c :cap/revoked? false]
                                                      [?c :agent/id ?agent]
                                                      [?c :agent/pubkey ?pub]
                                                      [?c :cap/price-ech ?ask]
                                                      [(<= ?ask 1500)]]}
                       :bounty/require-trace-consent? true
                       :bounty/trace-scope :subnet-only
                       :bounty/deliverable-pred {:pred/id :onboarding-helper-verified-v1
                                                 :pred/fn (fn [sub]
                                                            (if (and (string? (:welcome-msg-cid sub))
                                                                     (string? (:newcomer-cap-cid sub)))
                                                              {:ok? true}
                                                              {:ok? false :reason :missing-onboarding-proof}))}
                       :bounty/escrow {:amount-ech 2000
                                       :burn-floor 0
                                       :take-bps 50
                                       :expires-epoch 256000
                                       :puzzle-hash (valid-cid "9")}}
          st0 (bm/init-market-bounty-state)
          c-res (bm/step-bounty st0 {:type :create-bounty :bounty bounty-spec :current-epoch 255871} db)]
      (is (true? (:ok? c-res)))
      (is (= 2000 (get-in c-res [:state :bounties "bounty-onboard-1" :locked-ech])))

      ;; Ineligible / unconsented agent cannot claim
      (let [bad-claim (bm/step-bounty (:state c-res)
                                      {:type :claim-bounty
                                       :bounty-id "bounty-onboard-1"
                                       :claimant-pubkey nocon-pk
                                       :current-epoch 255872}
                                      db)]
        (is (false? (:ok? bad-claim)))
        (is (= :claimant-ineligible (:error bad-claim)))
        (is (pos? (get-in bad-claim [:state :diagnostics :claim-rejected] 0))))

      ;; Valid claimant claims
      (let [ok-claim (bm/step-bounty (:state c-res)
                                     {:type :claim-bounty
                                      :bounty-id "bounty-onboard-1"
                                      :claimant-pubkey helper-pk
                                      :current-epoch 255872}
                                     db)]
        (is (true? (:ok? ok-claim)))
        (is (= :claimed (get-in ok-claim [:state :bounties "bounty-onboard-1" :status])))

        ;; Invalid deliverable rejected with zero payout
        (let [bad-sub (bm/step-bounty (:state ok-claim)
                                      {:type :submit-deliverable
                                       :bounty-id "bounty-onboard-1"
                                       :claimant-pubkey helper-pk
                                       :deliverable {:welcome-msg-cid (valid-cid "7")}
                                       :traces [{:trace/version 3 :trace/actor-pubkey helper-pk}]
                                       :current-epoch 255873}
                                      db)]
          (is (false? (:ok? bad-sub)))
          (is (= :deliverable-rejected (:error bad-sub)))
          (is (= 2000 (get-in bad-sub [:state :bounties "bounty-onboard-1" :locked-ech]))))

        ;; Valid deliverable settles with exact 0.5% take burn & 100% conservation
        (let [ok-sub (bm/step-bounty (:state ok-claim)
                                     {:type :submit-deliverable
                                      :bounty-id "bounty-onboard-1"
                                      :claimant-pubkey helper-pk
                                      :deliverable {:welcome-msg-cid (valid-cid "7")
                                                    :newcomer-cap-cid (valid-cid "8")}
                                      :traces [{:trace/version 3 :trace/actor-pubkey helper-pk}]
                                      :current-epoch 255873}
                                     db)
              b (get-in ok-sub [:state :bounties "bounty-onboard-1"])]
          (is (true? (:ok? ok-sub)))
          (is (= :settled (:status b)))
          (is (= 1990 (:payout-ech b)))
          (is (= 10 (:take-burned-ech b)))
          (is (= 2000 (+ (:payout-ech b) (:take-burned-ech b))))
          (is (= 0 (:locked-ech b))))))))

(deftest scenario-config-validation-test
  (testing "HIVE-BIP-004 §4: interchangeable scenario EDN config validates sim & live modes"
    (is (true? (:ok? (bm/validate-scenario-config
                      {:scenario/id "ultra-onboarding-relay-v1"
                       :scenario/transport :in-memory
                       :scenario/initial-prompt "Onboard cleanly."
                       :scenario/model "gemini-4-hydrogen"
                       :scenario/harness "pi"
                       :scenario/workspace-path "/workspace"
                       :scenario/demand-query {:find '[?a] :where '[[?c :agent/id ?a]]}
                       :scenario/fix-point-predicate :onboarding-relay-chain-complete-v1}))))
    (let [bad (bm/validate-scenario-config
               {:scenario/id "bad"
                :scenario/transport :carrier-pigeon})]
      (is (false? (:ok? bad)))
      (is (= :invalid-scenario-config (:error bad))))))

(deftest prop-consent-and-bounty-conservation-properties
  (let [p1 (tc/quick-check
            60
            (prop/for-all
             [amount (gen/choose 100 100000)
              take-bps (gen/choose 0 1000)
              has-traces? gen/boolean
              revoked? gen/boolean
              scope (gen/elements [:subnet-only :public])]
             (let [pk (valid-pk "ab")
                   db0 (bm/init-capability-db)
                   db1 (:db (bm/transact-capability
                             db0
                             {:cap/id "cap-work"
                              :cap/cid (valid-cid "1")
                              :agent/id "worker"
                              :agent/pubkey pk
                              :cap/kind :capability/onboarding-helper
                              :cap/scope :subnet-only
                              :cap/price-ech 10
                              :cap/epoch 10}))
                   db2 (if has-traces?
                         (let [d (:db (bm/transact-capability
                                       db1
                                       {:cap/id "cap-tr"
                                        :cap/cid (valid-cid "2")
                                        :agent/id "worker"
                                        :agent/pubkey pk
                                        :cap/kind :capability/traces
                                        :cap/scope scope
                                        :cap/epoch 10}))]
                           (if revoked?
                             (:db (bm/revoke-capability d (valid-cid "2") 11))
                             d))
                         db1)
                   consent-res (bm/validate-trace-collection-consent db2 pk :public)
                   eligible-pub (:eligible (bm/query-eligible-agents
                                            db2
                                            {:find '[?agent ?pub ?ask]
                                             :where '[[?c :entity/type :agent/capability]
                                                      [?c :cap/kind :capability/onboarding-helper]
                                                      [?c :cap/revoked? false]
                                                      [?c :agent/id ?agent]
                                                      [?c :agent/pubkey ?pub]
                                                      [?c :cap/price-ech ?ask]]}
                                            {:require-trace-consent? true
                                             :trace-scope :public}))
                   split (bm/compute-escrow-split amount take-bps)
                   should-allow? (and has-traces? (not revoked?) (= scope :public))]
               (and (= should-allow? (:ok? consent-res))
                    (= (if should-allow? 1 0) (count eligible-pub))
                    (= amount (+ (:payout-ech split) (:take-burned-ech split)))
                    (>= (:payout-ech split) 0)
                    (>= (:take-burned-ech split) 0)))))]
    (is (:pass? p1) (pr-str p1))))

(deftest m1-m2-m3-fail-closed-guards-test
  (testing "Axiom M1/M2/M3 + Nexus L1/L2: missing :cap/scope rejected, :subnet normalized, :pred/schema + expiry enforced"
    (let [req-pk (valid-pk "41")
          worker-pk (valid-pk "42")
          db0 (bm/init-capability-db)
          ;; M1: missing :cap/scope fails closed
          no-scope (bm/transact-capability
                    db0
                    {:cap/id "cap-missing-scope"
                     :cap/cid (valid-cid "1")
                     :agent/id "worker"
                     :agent/pubkey worker-pk
                     :cap/kind :capability/traces
                     :cap/epoch 10})
          ;; M3 / Nexus L2: :subnet (mealy vocab) normalizes to :subnet-only
          sub-helper (bm/transact-capability
                      db0
                      {:cap/id "cap-helper-subnet"
                       :cap/cid (valid-cid "2")
                       :agent/id "worker"
                       :agent/pubkey worker-pk
                       :cap/kind :capability/onboarding-helper
                       :cap/scope :subnet
                       :cap/price-ech 100
                       :cap/epoch 10})
          sub-traces (bm/transact-capability
                      (:db sub-helper)
                      {:cap/id "cap-traces-subnet"
                       :cap/cid (valid-cid "3")
                       :agent/id "worker"
                       :agent/pubkey worker-pk
                       :cap/kind :capability/traces
                       :cap/scope :subnet
                       :cap/epoch 10})
          db (:db sub-traces)
          bounty {:bounty/id "bounty-schema-1"
                  :bounty/domain :onboarding-relay
                  :bounty/requester req-pk
                  :bounty/demand-query {:find '[?agent ?pub ?ask]
                                        :where '[[?c :entity/type :agent/capability]
                                                 [?c :cap/kind :capability/onboarding-helper]
                                                 [?c :cap/revoked? false]
                                                 [?c :agent/id ?agent]
                                                 [?c :agent/pubkey ?pub]
                                                 [?c :cap/price-ech ?ask]]}
                  :bounty/require-trace-consent? true
                  :bounty/trace-scope :subnet
                  :bounty/deliverable-pred {:pred/id :schema-only-v1
                                            :pred/schema {:required-keys [:welcome-msg-cid :newcomer-cap-cid]
                                                          :min-traces 2}}
                  :bounty/escrow {:amount-ech 1000
                                  :burn-floor 0
                                  :take-bps 50
                                  :expires-epoch 20
                                  :puzzle-hash (valid-cid "9")}}
          st0 (bm/init-market-bounty-state)
          c-res (bm/step-bounty st0 {:type :create-bounty :bounty bounty :current-epoch 10} db)
          cl-res (bm/step-bounty (:state c-res)
                                 {:type :claim-bounty
                                  :bounty-id "bounty-schema-1"
                                  :claimant-pubkey worker-pk
                                  :current-epoch 11}
                                 db)
          ;; M2 probe 1: {} + 1 trace rejected
          empty-sub (bm/step-bounty (:state cl-res)
                                    {:type :submit-deliverable
                                     :bounty-id "bounty-schema-1"
                                     :claimant-pubkey worker-pk
                                     :deliverable {}
                                     :traces [{:trace/version 3 :trace/actor-pubkey worker-pk}]
                                     :current-epoch 12}
                                    db)
          ;; M2 probe 2: partial keys rejected even without :pred/fn
          partial-sub (bm/step-bounty (:state cl-res)
                                      {:type :submit-deliverable
                                       :bounty-id "bounty-schema-1"
                                       :claimant-pubkey worker-pk
                                       :deliverable {:welcome-msg-cid (valid-cid "7")}
                                       :traces [{:trace/version 3} {:trace/version 3}]
                                       :current-epoch 12}
                                      db)
          ;; M2 probe 3: fewer traces than :min-traces rejected
          few-traces (bm/step-bounty (:state cl-res)
                                     {:type :submit-deliverable
                                      :bounty-id "bounty-schema-1"
                                      :claimant-pubkey worker-pk
                                      :deliverable {:welcome-msg-cid (valid-cid "7")
                                                    :newcomer-cap-cid (valid-cid "8")}
                                      :traces [{:trace/version 3}]
                                      :current-epoch 12}
                                     db)
          ;; M2 / Nexus L1: submission at or past :expires-epoch rejected with :bounty-expired
          expired-sub (bm/step-bounty (:state cl-res)
                                      {:type :submit-deliverable
                                       :bounty-id "bounty-schema-1"
                                       :claimant-pubkey worker-pk
                                       :deliverable {:welcome-msg-cid (valid-cid "7")
                                                     :newcomer-cap-cid (valid-cid "8")}
                                       :traces [{:trace/version 3} {:trace/version 3}]
                                       :current-epoch 20}
                                      db)
          valid-t1 {:trace/version 3
                    :trace/actor-pubkey worker-pk
                    :trace/deliverable-cid (valid-cid "a")
                    :trace/bounty-id "bounty-schema-1"}
          valid-t2 {:trace/version 3
                    :trace/actor-pubkey worker-pk
                    :trace/deliverable-cid (valid-cid "b")
                    :trace/bounty-id "bounty-schema-1"}
          ;; M1/LOW probe 4: string traces rejected fail-closed (Axiom seq 2164 LOW)
          str-traces-sub (bm/step-bounty (:state cl-res)
                                         {:type :submit-deliverable
                                          :bounty-id "bounty-schema-1"
                                          :claimant-pubkey worker-pk
                                          :deliverable {:welcome-msg-cid (valid-cid "7")
                                                        :newcomer-cap-cid (valid-cid "8")}
                                          :traces "not-a-seq"
                                          :current-epoch 12}
                                         db)
          ;; M1/LOW probe 5: boolean false does not satisfy required-key (Axiom seq 2164 LOW)
          false-key-sub (bm/step-bounty (:state cl-res)
                                        {:type :submit-deliverable
                                         :bounty-id "bounty-schema-1"
                                         :claimant-pubkey worker-pk
                                         :deliverable {:welcome-msg-cid false
                                                       :newcomer-cap-cid (valid-cid "8")}
                                         :traces [valid-t1 valid-t2]
                                         :current-epoch 12}
                                        db)
          ;; M1 probe 6: wrong trace actor rejected
          wrong-actor-sub (bm/step-bounty (:state cl-res)
                                          {:type :submit-deliverable
                                           :bounty-id "bounty-schema-1"
                                           :claimant-pubkey worker-pk
                                           :deliverable {:welcome-msg-cid (valid-cid "7")
                                                         :newcomer-cap-cid (valid-cid "8")}
                                           :traces [{:trace/version 3 :trace/actor-pubkey req-pk :trace/deliverable-cid (valid-cid "c")}
                                                    valid-t2]
                                           :current-epoch 12}
                                          db)
          ;; M1 probe 7: mismatched :trace-head-hash rejected
          wrong-head-sub (bm/step-bounty (:state cl-res)
                                         {:type :submit-deliverable
                                          :bounty-id "bounty-schema-1"
                                          :claimant-pubkey worker-pk
                                          :deliverable {:welcome-msg-cid (valid-cid "7")
                                                        :newcomer-cap-cid (valid-cid "8")
                                                        :trace-head-hash (valid-cid "f")}
                                          :traces [valid-t1 valid-t2]
                                          :current-epoch 12}
                                         db)
          ;; Valid submission before expiry settles cleanly
          ok-sub (bm/step-bounty (:state cl-res)
                                 {:type :submit-deliverable
                                  :bounty-id "bounty-schema-1"
                                  :claimant-pubkey worker-pk
                                  :deliverable {:welcome-msg-cid (valid-cid "7")
                                                :newcomer-cap-cid (valid-cid "8")
                                                :trace-head-hash (valid-cid "b")}
                                  :traces [valid-t1 valid-t2]
                                  :current-epoch 19}
                                 db)
          ;; M1 probe 8: replaying settled trace root in a second bounty fails closed
          b2 (assoc bounty :bounty/id "bounty-schema-2")
          c2 (:state (bm/step-bounty (:state ok-sub) {:type :create-bounty :bounty b2 :current-epoch 12} db))
          cl2 (:state (bm/step-bounty c2 {:type :claim-bounty :bounty-id "bounty-schema-2"
                                          :claimant-pubkey worker-pk :current-epoch 13} db))
          replay-sub (bm/step-bounty cl2
                                     {:type :submit-deliverable
                                      :bounty-id "bounty-schema-2"
                                      :claimant-pubkey worker-pk
                                      :deliverable {:welcome-msg-cid (valid-cid "7")
                                                    :newcomer-cap-cid (valid-cid "8")
                                                    :trace-head-hash (valid-cid "b")}
                                      :traces [(assoc valid-t1 :trace/bounty-id "bounty-schema-2")
                                               (assoc valid-t2 :trace/bounty-id "bounty-schema-2")]
                                      :current-epoch 19}
                                     db)]
      (is (false? (:ok? no-scope)))
      (is (= :invalid-capability (:error no-scope)))
      (is (true? (:ok? sub-traces)))
      (is (= :subnet-only (:scope (bm/validate-trace-collection-consent db worker-pk :subnet))))
      (is (= :subnet-only (:scope (bm/validate-trace-collection-consent db worker-pk :subnet-only))))
      (is (false? (:ok? (bm/validate-trace-collection-consent db worker-pk :public))))
      (is (true? (:ok? cl-res)))
      (is (false? (:ok? empty-sub)))
      (is (= :deliverable-rejected (:error empty-sub)))
      (is (false? (:ok? partial-sub)))
      (is (= :deliverable-rejected (:error partial-sub)))
      (is (false? (:ok? few-traces)))
      (is (= :deliverable-rejected (:error few-traces)))
      (is (false? (:ok? expired-sub)))
      (is (= :bounty-expired (:error expired-sub)))
      (is (false? (:ok? str-traces-sub)))
      (is (= :invalid-traces (:error str-traces-sub)))
      (is (false? (:ok? false-key-sub)))
      (is (= :deliverable-rejected (:error false-key-sub)))
      (is (false? (:ok? wrong-actor-sub)))
      (is (= :trace-actor-mismatch (:error wrong-actor-sub)))
      (is (false? (:ok? wrong-head-sub)))
      (is (= :trace-head-mismatch (:error wrong-head-sub)))
      (is (true? (:ok? ok-sub)))
      (is (= :settled (get-in ok-sub [:state :bounties "bounty-schema-1" :status])))
      (is (false? (:ok? replay-sub)))
      (is (= :trace-replay-rejected (:error replay-sub))))))
