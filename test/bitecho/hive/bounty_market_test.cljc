(ns bitecho.hive.bounty-market-test
  "Strict-TDD cross-platform (.cljc) tests for HIVE-BIP-004:
   1. Capability & `:capability/traces` consent-as-capability projection into `datalog.index`
   2. Declarative Datalog `:demand-query` cohort selection honoring trace consent & scope
   3. Fail-closed trace collection & Trace Schema v3 construction (`No consent => zero collection`)
   4. Generalized Market Bounty (`:demand-query + :deliverable-pred + :escrow`) pure Sans-IO
      lifecycle with 100% ECH conservation & counted `:diagnose` effects
   5. Interchangeable Scenario EDN config validation (`:in-memory` | `:live`)."
  (:require [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            [bitecho.hive.bounty-market :as bm]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.meta.harness :as meta-harness]))

(defn- valid-pk [suffix]
  (str "302a300506032b6570032100"
       (apply str (take 64 (cycle suffix)))))

(defn- valid-cid [ch]
  (apply str (repeat 64 ch)))

(defn- make-chained-events
  [scenario-id tag]
  (let [sess (-> (meta-harness/init-trace-session
                  {:agent-id "test-agent"
                   :capabilities #{{:id :capability/traces :scope :subnet}}}
                  {:scenario-id scenario-id
                   :harness :mock
                   :model "gemini-4-hydrogen"})
                 (meta-harness/record-trace-event {:kind :thinking :payload {:tag tag :step 1} :ts-ms 1001})
                 (meta-harness/record-trace-event {:kind :output :payload {:tag tag :done true} :ts-ms 1002})
                 (meta-harness/finalize-trace-session :passed {:ok true}))]
    {:events (:events sess)
     :head-hash (:head-hash sess)}))

(defn- make-signed-trace
  [db {:keys [bounty-id scenario-id actor-id kp trace-scope tag ts-ms]
       :or {scenario-id "scen-default"
            actor-id "worker"
            trace-scope :subnet-only
            tag "run-1"
            ts-ms 100000}}]
  (let [pub-hex (str/lower-case (fressian/bytes->hex (:public kp)))
        {:keys [events head-hash]} (make-chained-events scenario-id tag)
        built (bm/build-trace-record-v3 db {:scenario-id scenario-id
                                            :bounty-id bounty-id
                                            :actor-id actor-id
                                            :actor-pubkey pub-hex
                                            :trace-scope trace-scope
                                            :harness "mock"
                                            :model "gemini-4-hydrogen"
                                            :prompt "Execute bounty"
                                            :deliverable-cid head-hash
                                            :events events
                                            :private-key (:private kp)
                                            :timestamp-ms ts-ms})]
    (when-not (:ok? built)
      (throw (ex-info "make-signed-trace failed" built)))
    (:trace built)))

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
          helper-kp (crypto/generate-keypair "bounty-helper-1")
          helper-pk (str/lower-case (fressian/bytes->hex (:public helper-kp)))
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
                       :bounty/scenario-id "scen-onboard-1"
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
          helper-trace (make-signed-trace db {:bounty-id "bounty-onboard-1"
                                              :scenario-id "scen-onboard-1"
                                              :actor-id "helper-1"
                                              :kp helper-kp
                                              :tag "helper-ok"
                                              :ts-ms 255873000})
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
                                       :deliverable {:welcome-msg-cid (valid-cid "7")
                                                     :trace-head-hash (:trace/deliverable-cid helper-trace)}
                                       :traces [helper-trace]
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
                                                    :newcomer-cap-cid (valid-cid "8")
                                                    :trace-head-hash (:trace/deliverable-cid helper-trace)}
                                      :traces [helper-trace]
                                      :current-epoch 255873}
                                     db)
              b (get-in ok-sub [:state :bounties "bounty-onboard-1"])]
          (is (true? (:ok? ok-sub)))
          (is (= :settled (:status b)))
          (is (= 1990 (:payout-ech b)))
          (is (= 10 (:take-burned-ech b)))
          (is (= 2000 (+ (:payout-ech b) (:take-burned-ech b))))
          (is (= 0 (:locked-ech b)))
          (is (some #(= :persist-used-trace-roots (:effect %)) (:effects ok-sub))))))))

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
  (testing "Axiom M1/M2/M3 + seq 2172 invariants: signed trace-chain verification, mandatory head hash, explicit bounty/scenario binding, and rehydrated anti-replay"
    (let [req-pk (valid-pk "41")
          worker-kp (crypto/generate-keypair "worker-schema-1")
          other-kp (crypto/generate-keypair "other-signer-2")
          worker-pk (str/lower-case (fressian/bytes->hex (:public worker-kp)))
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
                  :bounty/scenario-id "scen-schema-1"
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
          valid-t1 (make-signed-trace db {:bounty-id "bounty-schema-1"
                                          :scenario-id "scen-schema-1"
                                          :actor-id "worker"
                                          :kp worker-kp
                                          :tag "schema-run-1"
                                          :ts-ms 11500})
          valid-t2 (make-signed-trace db {:bounty-id "bounty-schema-1"
                                          :scenario-id "scen-schema-1"
                                          :actor-id "worker"
                                          :kp worker-kp
                                          :tag "schema-run-2"
                                          :ts-ms 11501})
          head1 (:trace/deliverable-cid valid-t1)
          head2 (:trace/deliverable-cid valid-t2)
          ;; L4 probe: build-trace-record-v3 refuses chained :events without :private-key unless :allow-unsigned? true
          unsigned-build-res (bm/build-trace-record-v3 db {:scenario-id "scen-schema-1"
                                                           :bounty-id "bounty-schema-1"
                                                           :actor-id "worker"
                                                           :actor-pubkey worker-pk
                                                           :trace-scope :subnet-only
                                                           :events (:trace/events valid-t1)
                                                           :deliverable-cid head1
                                                           :timestamp-ms 11500})
          ;; M2 probe 1: {} + 1 trace rejected
          empty-sub (bm/step-bounty (:state cl-res)
                                    {:type :submit-deliverable
                                     :bounty-id "bounty-schema-1"
                                     :claimant-pubkey worker-pk
                                     :deliverable {}
                                     :traces [valid-t1]
                                     :current-epoch 12}
                                    db)
          ;; M2 probe 2: partial keys rejected even without :pred/fn
          partial-sub (bm/step-bounty (:state cl-res)
                                      {:type :submit-deliverable
                                       :bounty-id "bounty-schema-1"
                                       :claimant-pubkey worker-pk
                                       :deliverable {:welcome-msg-cid (valid-cid "7")}
                                       :traces [valid-t1 valid-t2]
                                       :current-epoch 12}
                                      db)
          ;; M2 probe 3: fewer traces than :min-traces rejected
          few-traces (bm/step-bounty (:state cl-res)
                                     {:type :submit-deliverable
                                      :bounty-id "bounty-schema-1"
                                      :claimant-pubkey worker-pk
                                      :deliverable {:welcome-msg-cid (valid-cid "7")
                                                    :newcomer-cap-cid (valid-cid "8")
                                                    :trace-head-hash head1}
                                      :traces [valid-t1]
                                      :current-epoch 12}
                                     db)
          ;; Axiom 44d1d516 M1: duplicate trace in one submission cannot satisfy :min-traces 2
          dup-in-sub (bm/step-bounty (:state cl-res)
                                     {:type :submit-deliverable
                                      :bounty-id "bounty-schema-1"
                                      :claimant-pubkey worker-pk
                                      :deliverable {:welcome-msg-cid (valid-cid "7")
                                                    :newcomer-cap-cid (valid-cid "8")
                                                    :trace-head-hash head1}
                                      :traces [valid-t1 valid-t1]
                                      :current-epoch 12}
                                     db)
          ;; M2 / Nexus L1: submission at or past :expires-epoch rejected with :bounty-expired
          expired-sub (bm/step-bounty (:state cl-res)
                                      {:type :submit-deliverable
                                       :bounty-id "bounty-schema-1"
                                       :claimant-pubkey worker-pk
                                       :deliverable {:welcome-msg-cid (valid-cid "7")
                                                     :newcomer-cap-cid (valid-cid "8")
                                                     :trace-head-hash head2}
                                       :traces [valid-t1 valid-t2]
                                       :current-epoch 20}
                                      db)
          ;; M1/LOW probe 4: string traces rejected fail-closed (Axiom seq 2164 LOW)
          str-traces-sub (bm/step-bounty (:state cl-res)
                                         {:type :submit-deliverable
                                          :bounty-id "bounty-schema-1"
                                          :claimant-pubkey worker-pk
                                          :deliverable {:welcome-msg-cid (valid-cid "7")
                                                        :newcomer-cap-cid (valid-cid "8")
                                                        :trace-head-hash head2}
                                          :traces "not-a-seq"
                                          :current-epoch 12}
                                         db)
          ;; M1/LOW probe 5: boolean false does not satisfy required-key (Axiom seq 2164 LOW)
          false-key-sub (bm/step-bounty (:state cl-res)
                                        {:type :submit-deliverable
                                         :bounty-id "bounty-schema-1"
                                         :claimant-pubkey worker-pk
                                         :deliverable {:welcome-msg-cid false
                                                       :newcomer-cap-cid (valid-cid "8")
                                                       :trace-head-hash head2}
                                         :traces [valid-t1 valid-t2]
                                         :current-epoch 12}
                                        db)
          ;; M1 probe 6: wrong trace actor rejected
          wrong-actor-sub (bm/step-bounty (:state cl-res)
                                          {:type :submit-deliverable
                                           :bounty-id "bounty-schema-1"
                                           :claimant-pubkey worker-pk
                                           :deliverable {:welcome-msg-cid (valid-cid "7")
                                                         :newcomer-cap-cid (valid-cid "8")
                                                         :trace-head-hash head2}
                                           :traces [(assoc valid-t1 :trace/actor-pubkey req-pk)
                                                    valid-t2]
                                           :current-epoch 12}
                                          db)
          ;; M1 probe 7: absent :trace-head-hash rejected even when not in :required-keys (Axiom seq 2172 M1)
          absent-head-sub (bm/step-bounty (:state cl-res)
                                          {:type :submit-deliverable
                                           :bounty-id "bounty-schema-1"
                                           :claimant-pubkey worker-pk
                                           :deliverable {:welcome-msg-cid (valid-cid "7")
                                                         :newcomer-cap-cid (valid-cid "8")}
                                           :traces [valid-t1 valid-t2]
                                           :current-epoch 12}
                                          db)
          ;; M1 probe 8: mismatched :trace-head-hash rejected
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
          ;; M1 probe 9: tampered trace event hash chain fails closed (`:trace-chain-invalid`)
          tampered-chain-sub (bm/step-bounty (:state cl-res)
                                             {:type :submit-deliverable
                                              :bounty-id "bounty-schema-1"
                                              :claimant-pubkey worker-pk
                                              :deliverable {:welcome-msg-cid (valid-cid "7")
                                                            :newcomer-cap-cid (valid-cid "8")
                                                            :trace-head-hash head2}
                                              :traces [valid-t1
                                                       (update valid-t2 :trace/events
                                                               #(assoc-in % [0 :payload :forged] true))]
                                              :current-epoch 12}
                                             db)
          ;; M1 probe 10: empty :trace/events fails closed (`:trace-chain-invalid`, never vacuous pass)
          empty-events-sub (bm/step-bounty (:state cl-res)
                                           {:type :submit-deliverable
                                            :bounty-id "bounty-schema-1"
                                            :claimant-pubkey worker-pk
                                            :deliverable {:welcome-msg-cid (valid-cid "7")
                                                          :newcomer-cap-cid (valid-cid "8")
                                                          :trace-head-hash head2}
                                            :traces [valid-t1 (assoc valid-t2 :trace/events [])]
                                            :current-epoch 12}
                                           db)
          ;; M1 probe 11: forged/wrong-key Ed25519 signature fails closed (`:trace-signature-invalid`)
          wrong-signer-t2 (:trace (bm/sign-trace-record-v3 valid-t2 (:private other-kp)))
          wrong-signer-sub (bm/step-bounty (:state cl-res)
                                           {:type :submit-deliverable
                                            :bounty-id "bounty-schema-1"
                                            :claimant-pubkey worker-pk
                                            :deliverable {:welcome-msg-cid (valid-cid "7")
                                                          :newcomer-cap-cid (valid-cid "8")
                                                          :trace-head-hash head2}
                                            :traces [valid-t1 wrong-signer-t2]
                                            :current-epoch 12}
                                           db)
          unsigned-sub (bm/step-bounty (:state cl-res)
                                       {:type :submit-deliverable
                                        :bounty-id "bounty-schema-1"
                                        :claimant-pubkey worker-pk
                                        :deliverable {:welcome-msg-cid (valid-cid "7")
                                                      :newcomer-cap-cid (valid-cid "8")
                                                      :trace-head-hash head2}
                                        :traces [valid-t1 (dissoc valid-t2 :trace/sig)]
                                        :current-epoch 12}
                                       db)
          ;; Axiom 44d1d516 L1: post-signing tamper on harness/prompt/tool-calls rejects `:trace-signature-invalid`
          tampered-meta-sub (bm/step-bounty (:state cl-res)
                                            {:type :submit-deliverable
                                             :bounty-id "bounty-schema-1"
                                             :claimant-pubkey worker-pk
                                             :deliverable {:welcome-msg-cid (valid-cid "7")
                                                           :newcomer-cap-cid (valid-cid "8")
                                                           :trace-head-hash head2}
                                             :traces [valid-t1 (assoc valid-t2 :trace/harness "forged-harness")]
                                             :current-epoch 12}
                                            db)
          ;; Axiom 44d1d516 L2: future timestamp (> submit epoch*1000) & retroactive consent fail closed
          future-t2 (make-signed-trace db {:bounty-id "bounty-schema-1"
                                           :scenario-id "scen-schema-1"
                                           :actor-id "worker"
                                           :kp worker-kp
                                           :tag "schema-future"
                                           :ts-ms 15000})
          future-ts-sub (bm/step-bounty (:state cl-res)
                                        {:type :submit-deliverable
                                         :bounty-id "bounty-schema-1"
                                         :claimant-pubkey worker-pk
                                         :deliverable {:welcome-msg-cid (valid-cid "7")
                                                       :newcomer-cap-cid (valid-cid "8")
                                                       :trace-head-hash (:trace/deliverable-cid future-t2)}
                                         :traces [valid-t1 future-t2]
                                         :current-epoch 12}
                                        db)
          db-late-cap (:db (bm/transact-capability
                            db
                            {:cap/id "cap-traces-late"
                             :cap/cid (valid-cid "4")
                             :agent/id "worker"
                             :agent/pubkey worker-pk
                             :cap/kind :capability/traces
                             :cap/scope :subnet-only
                             :cap/epoch 15}))
          retro-t2 (:trace (bm/sign-trace-record-v3
                            (assoc valid-t2 :trace/consent-cap-cid (valid-cid "4"))
                            (:private worker-kp)))
          retroactive-consent-sub (bm/step-bounty (:state cl-res)
                                                  {:type :submit-deliverable
                                                   :bounty-id "bounty-schema-1"
                                                   :claimant-pubkey worker-pk
                                                   :deliverable {:welcome-msg-cid (valid-cid "7")
                                                                 :newcomer-cap-cid (valid-cid "8")
                                                                 :trace-head-hash head2}
                                                   :traces [valid-t1 retro-t2]
                                                   :current-epoch 19}
                                                  db-late-cap)
          ;; L3 probe 12: missing :trace/bounty-id & wrong :trace/scenario-id fail closed (Axiom seq 2172 L3)
          missing-bounty-sub (bm/step-bounty (:state cl-res)
                                             {:type :submit-deliverable
                                              :bounty-id "bounty-schema-1"
                                              :claimant-pubkey worker-pk
                                              :deliverable {:welcome-msg-cid (valid-cid "7")
                                                            :newcomer-cap-cid (valid-cid "8")
                                                            :trace-head-hash head2}
                                              :traces [valid-t1 (dissoc valid-t2 :trace/bounty-id)]
                                              :current-epoch 12}
                                             db)
          wrong-scenario-sub (bm/step-bounty (:state cl-res)
                                             {:type :submit-deliverable
                                              :bounty-id "bounty-schema-1"
                                              :claimant-pubkey worker-pk
                                              :deliverable {:welcome-msg-cid (valid-cid "7")
                                                            :newcomer-cap-cid (valid-cid "8")
                                                            :trace-head-hash head2}
                                              :traces [valid-t1 (assoc valid-t2 :trace/scenario-id "wrong-scen")]
                                              :current-epoch 12}
                                             db)
          ;; Valid submission before expiry settles cleanly
          ok-sub (bm/step-bounty (:state cl-res)
                                 {:type :submit-deliverable
                                  :bounty-id "bounty-schema-1"
                                  :claimant-pubkey worker-pk
                                  :deliverable {:welcome-msg-cid (valid-cid "7")
                                                :newcomer-cap-cid (valid-cid "8")
                                                :trace-head-hash head2}
                                  :traces [valid-t1 valid-t2]
                                  :current-epoch 19}
                                 db)
          ;; M1 probe 13: replaying settled trace root (even re-signed for new bounty) fails closed
          b2 (assoc bounty :bounty/id "bounty-schema-2")
          c2 (:state (bm/step-bounty (:state ok-sub) {:type :create-bounty :bounty b2 :current-epoch 12} db))
          cl2 (:state (bm/step-bounty c2 {:type :claim-bounty :bounty-id "bounty-schema-2"
                                          :claimant-pubkey worker-pk :current-epoch 13} db))
          resigned-t1 (:trace (bm/sign-trace-record-v3 (assoc valid-t1 :trace/bounty-id "bounty-schema-2")
                                                       (:private worker-kp)))
          resigned-t2 (:trace (bm/sign-trace-record-v3 (assoc valid-t2 :trace/bounty-id "bounty-schema-2")
                                                       (:private worker-kp)))
          replay-sub (bm/step-bounty cl2
                                     {:type :submit-deliverable
                                      :bounty-id "bounty-schema-2"
                                      :claimant-pubkey worker-pk
                                      :deliverable {:welcome-msg-cid (valid-cid "7")
                                                    :newcomer-cap-cid (valid-cid "8")
                                                    :trace-head-hash head2}
                                      :traces [resigned-t1 resigned-t2]
                                      :current-epoch 19}
                                     db)
          ;; L1 probe 14: rehydrated state preserves :used-trace-roots across restart
          st-restarted (bm/init-market-bounty-state {:used-trace-roots (get-in ok-sub [:state :used-trace-roots])})
          cr (:state (bm/step-bounty st-restarted {:type :create-bounty :bounty b2 :current-epoch 12} db))
          clr (:state (bm/step-bounty cr {:type :claim-bounty :bounty-id "bounty-schema-2"
                                          :claimant-pubkey worker-pk :current-epoch 13} db))
          rehydrated-replay-sub (bm/step-bounty clr
                                                {:type :submit-deliverable
                                                 :bounty-id "bounty-schema-2"
                                                 :claimant-pubkey worker-pk
                                                 :deliverable {:welcome-msg-cid (valid-cid "7")
                                                               :newcomer-cap-cid (valid-cid "8")
                                                               :trace-head-hash head2}
                                                 :traces [resigned-t1 resigned-t2]
                                                 :current-epoch 19}
                                                db)]
      (is (false? (:ok? no-scope)))
      (is (= :invalid-capability (:error no-scope)))
      (is (true? (:ok? sub-traces)))
      (is (= :subnet-only (:scope (bm/validate-trace-collection-consent db worker-pk :subnet))))
      (is (= :subnet-only (:scope (bm/validate-trace-collection-consent db worker-pk :subnet-only))))
      (is (false? (:ok? (bm/validate-trace-collection-consent db worker-pk :public))))
      (is (true? (:ok? cl-res)))
      (is (false? (:ok? unsigned-build-res)))
      (is (= :invalid-trace-signature-input (:error unsigned-build-res)))
      (is (false? (:ok? empty-sub)))
      (is (= :deliverable-rejected (:error empty-sub)))
      (is (false? (:ok? partial-sub)))
      (is (= :deliverable-rejected (:error partial-sub)))
      (is (false? (:ok? few-traces)))
      (is (= :deliverable-rejected (:error few-traces)))
      (is (false? (:ok? dup-in-sub)))
      (is (= :trace-replay-rejected (:error dup-in-sub)))
      (is (= :duplicate-trace-in-submission (get-in dup-in-sub [:effects 0 :reason])))
      (is (false? (:ok? expired-sub)))
      (is (= :bounty-expired (:error expired-sub)))
      (is (false? (:ok? str-traces-sub)))
      (is (= :invalid-traces (:error str-traces-sub)))
      (is (false? (:ok? false-key-sub)))
      (is (= :deliverable-rejected (:error false-key-sub)))
      (is (false? (:ok? wrong-actor-sub)))
      (is (= :trace-actor-mismatch (:error wrong-actor-sub)))
      (is (false? (:ok? absent-head-sub)))
      (is (= :trace-head-mismatch (:error absent-head-sub)))
      (is (false? (:ok? wrong-head-sub)))
      (is (= :trace-head-mismatch (:error wrong-head-sub)))
      (is (false? (:ok? tampered-chain-sub)))
      (is (= :trace-chain-invalid (:error tampered-chain-sub)))
      (is (false? (:ok? empty-events-sub)))
      (is (= :trace-chain-invalid (:error empty-events-sub)))
      (is (false? (:ok? wrong-signer-sub)))
      (is (= :trace-signature-invalid (:error wrong-signer-sub)))
      (is (false? (:ok? unsigned-sub)))
      (is (= :trace-signature-invalid (:error unsigned-sub)))
      (is (false? (:ok? tampered-meta-sub)))
      (is (= :trace-signature-invalid (:error tampered-meta-sub)))
      (is (false? (:ok? future-ts-sub)))
      (is (= :trace-timestamp-invalid (:error future-ts-sub)))
      (is (false? (:ok? retroactive-consent-sub)))
      (is (= :trace-consent-required (:error retroactive-consent-sub)))
      (is (false? (:ok? missing-bounty-sub)))
      (is (= :trace-bounty-mismatch (:error missing-bounty-sub)))
      (is (false? (:ok? wrong-scenario-sub)))
      (is (= :trace-scenario-mismatch (:error wrong-scenario-sub)))
      (is (true? (:ok? ok-sub)))
      (is (= :settled (get-in ok-sub [:state :bounties "bounty-schema-1" :status])))
      (is (false? (:ok? replay-sub)))
      (is (= :trace-replay-rejected (:error replay-sub)))
      (is (false? (:ok? rehydrated-replay-sub)))
      (is (= :trace-replay-rejected (:error rehydrated-replay-sub))))))

(deftest live-epoch-mapping-strict-types-and-wire-projection-test
  (testing "Axiom 360145d8 M1 + L1 + L2: live ~10s epoch/wall-clock bounds, strict trace field types, and reusable project-resolved-capability"
    (let [req-pk (valid-pk "61")
          worker-kp (crypto/generate-keypair "worker-live-clock-1")
          worker-pk (str/lower-case (fressian/bytes->hex (:public worker-kp)))
          ;; Live ~10s epoch model (~256k epochs) with genesis wall-clock base
          time-cfg {:genesis-ts-ms 1794560000000 :epoch-duration-ms 10000}
          cap-epoch 256000
          cap-wall-ms (bm/epoch->ms cap-epoch time-cfg)
          submit-epoch 256010
          submit-wall-ms (bm/epoch->ms submit-epoch time-cfg)
          trace-wall-ms (+ cap-wall-ms 50000)
          wire-traces-resp {"ok" true
                            "cid" (valid-cid "a")
                            "capability" {:capability/id "cap-live-traces"
                                          :capability/provider worker-pk
                                          :capability/type :capability/traces
                                          :capability/price-echo 0
                                          :capability/burn-floor 5
                                          :capability/subnet "bitecho.org/welcome-01"
                                          :capability/metadata {:cap/scope :subnet-only
                                                                :agent/id "live-worker"}}}
          wire-helper-resp {"ok" true
                            "cid" (valid-cid "b")
                            "capability" {:capability/id "cap-live-helper"
                                          :capability/provider worker-pk
                                          :capability/type :capability/onboarding-helper
                                          :capability/price-echo 500
                                          :capability/burn-floor 10
                                          :capability/subnet "bitecho.org/welcome-01"
                                          :capability/metadata (pr-str {:cap/scope :subnet-only
                                                                        :agent/id "live-worker"})}}
          ;; L2 negative check: burn-floor mismatch rejected fail-closed
          burn-mismatch (bm/project-resolved-capability
                         (bm/init-capability-db)
                         wire-traces-resp
                         {:epoch cap-epoch
                          :timestamp-ms cap-wall-ms
                          :expected {:cap/id "cap-live-traces"
                                     :agent/pubkey worker-pk
                                     :cap/kind :capability/traces
                                     :cap/scope :subnet-only
                                     :cap/subnet-id "bitecho.org/welcome-01"
                                     :cap/price-ech 0
                                     :cap/burn-floor 0}})
          p1 (bm/project-resolved-capability
              (bm/init-capability-db)
              wire-traces-resp
              {:epoch cap-epoch
               :timestamp-ms cap-wall-ms
               :expected {:cap/id "cap-live-traces"
                          :agent/pubkey worker-pk
                          :cap/kind :capability/traces
                          :cap/scope :subnet-only
                          :cap/subnet-id "bitecho.org/welcome-01"
                          :cap/price-ech 0
                          :cap/burn-floor 5
                          :agent/id "live-worker"}})
          p2 (bm/project-resolved-capability
              (:db p1)
              wire-helper-resp
              {:epoch cap-epoch
               :timestamp-ms cap-wall-ms
               :expected {:cap/id "cap-live-helper"
                          :agent/pubkey worker-pk
                          :cap/kind :capability/onboarding-helper
                          :cap/scope :subnet-only
                          :cap/subnet-id "bitecho.org/welcome-01"
                          :cap/price-ech 500
                          :cap/burn-floor 10
                          :agent/id "live-worker"}})
          db (:db p2)
          bounty {:bounty/id "bounty-live-clock-1"
                  :bounty/scenario-id "scen-live-1"
                  :bounty/requester req-pk
                  :bounty/demand-query {:find '[?aid ?pub ?ask]
                                        :where '[[?c :entity/type :agent/capability]
                                                 [?c :cap/kind :capability/onboarding-helper]
                                                 [?c :cap/revoked? false]
                                                 [?c :agent/id ?aid]
                                                 [?c :agent/pubkey ?pub]
                                                 [?c :cap/price-ech ?ask]]}
                  :bounty/deliverable-pred {:pred/id :live-pred
                                            :pred/schema {:required-keys [:proof] :min-traces 1}}
                  :bounty/escrow {:amount-ech 1000 :take-bps 100 :expires-epoch (+ submit-epoch 50)}
                  :bounty/require-trace-consent? true
                  :bounty/trace-scope :subnet-only}
          live-tr (make-signed-trace db {:bounty-id "bounty-live-clock-1"
                                         :scenario-id "scen-live-1"
                                         :actor-id "live-worker"
                                         :kp worker-kp
                                         :tag "live-wall-clock"
                                         :ts-ms trace-wall-ms})
          future-live-tr (make-signed-trace db {:bounty-id "bounty-live-clock-1"
                                                :scenario-id "scen-live-1"
                                                :actor-id "live-worker"
                                                :kp worker-kp
                                                :tag "live-future"
                                                :ts-ms (+ submit-wall-ms 5000)})
          early-live-tr (:trace (bm/sign-trace-record-v3
                                 (assoc live-tr :trace/timestamp-ms (- cap-wall-ms 1000))
                                 (:private worker-kp)))
          st0 (bm/init-market-bounty-state)
          st1 (:state (bm/step-bounty st0 {:type :create-bounty :bounty bounty :current-epoch cap-epoch} db))
          st2 (:state (bm/step-bounty st1 {:type :claim-bounty
                                           :bounty-id "bounty-live-clock-1"
                                           :claimant-pubkey worker-pk
                                           :current-epoch (+ cap-epoch 1)
                                           :now-ms (+ cap-wall-ms 10000)
                                           :time-config time-cfg} db))
          ;; L1 probes: nil scope & blank harness fail strict typing
          nil-scope-res (bm/step-bounty st2 {:type :submit-deliverable
                                             :bounty-id "bounty-live-clock-1"
                                             :claimant-pubkey worker-pk
                                             :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                             :traces [(assoc live-tr :trace/scope nil)]
                                             :current-epoch submit-epoch
                                             :time-config time-cfg} db)
          blank-harness-res (bm/step-bounty st2 {:type :submit-deliverable
                                                 :bounty-id "bounty-live-clock-1"
                                                 :claimant-pubkey worker-pk
                                                 :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                                 :traces [(assoc live-tr :trace/harness "   ")]
                                                 :current-epoch submit-epoch
                                                 :time-config time-cfg} db)
          ;; M1 negative bounds under live 10s epoch->ms mapping
          retro-live-res (bm/step-bounty st2 {:type :submit-deliverable
                                              :bounty-id "bounty-live-clock-1"
                                              :claimant-pubkey worker-pk
                                              :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid early-live-tr)}
                                              :traces [early-live-tr]
                                              :current-epoch submit-epoch
                                              :time-config time-cfg} db)
          future-live-res (bm/step-bounty st2 {:type :submit-deliverable
                                               :bounty-id "bounty-live-clock-1"
                                               :claimant-pubkey worker-pk
                                               :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid future-live-tr)}
                                               :traces [future-live-tr]
                                               :current-epoch submit-epoch
                                               :now-ms submit-wall-ms
                                               :time-config time-cfg} db)
          ;; M1 positive check: live ~256k epoch + wall-clock trace settles cleanly
          ok-live-res (bm/step-bounty st2 {:type :submit-deliverable
                                           :bounty-id "bounty-live-clock-1"
                                           :claimant-pubkey worker-pk
                                           :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                           :traces [live-tr]
                                           :current-epoch submit-epoch
                                           :now-ms submit-wall-ms
                                           :time-config time-cfg} db)
          ;; Axiom 527d920e M1 fail-closed host time-config/now-ms/epoch probes (never vacuous or throwing)
          dur0-res (bm/step-bounty st2 {:type :submit-deliverable
                                        :bounty-id "bounty-live-clock-1"
                                        :claimant-pubkey worker-pk
                                        :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid early-live-tr)}
                                        :traces [early-live-tr]
                                        :current-epoch submit-epoch
                                        :time-config {:genesis-ts-ms 0 :epoch-duration-ms 0}} db)
          str-dur-res (bm/step-bounty st2 {:type :submit-deliverable
                                           :bounty-id "bounty-live-clock-1"
                                           :claimant-pubkey worker-pk
                                           :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                           :traces [live-tr]
                                           :current-epoch submit-epoch
                                           :time-config {:epoch-duration-ms "1000"}} db)
          float-dur-res (bm/step-bounty st2 {:type :submit-deliverable
                                             :bounty-id "bounty-live-clock-1"
                                             :claimant-pubkey worker-pk
                                             :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                             :traces [live-tr]
                                             :current-epoch submit-epoch
                                             :time-config {:epoch-duration-ms 1.5}} db)
          overflow-ep-res (bm/step-bounty st2 {:type :submit-deliverable
                                               :bounty-id "bounty-live-clock-1"
                                               :claimant-pubkey worker-pk
                                               :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                               :traces [live-tr]
                                               :current-epoch 9223372036854775807
                                               :time-config time-cfg} db)
          bad-now-res (bm/step-bounty st2 {:type :submit-deliverable
                                           :bounty-id "bounty-live-clock-1"
                                           :claimant-pubkey worker-pk
                                           :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                           :traces [live-tr]
                                           :current-epoch submit-epoch
                                           :now-ms "not-an-int"} db)
          bad-ep-res (bm/step-bounty st2 {:type :submit-deliverable
                                          :bounty-id "bounty-live-clock-1"
                                          :claimant-pubkey worker-pk
                                          :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                          :traces [live-tr]
                                          :current-epoch "256010"} db)
          verify-nil-now (bm/verify-trace-record-v3 db live-tr
                                                    {:bounty-id "bounty-live-clock-1"
                                                     :actor-pubkey worker-pk
                                                     :required-scope :subnet-only
                                                     :consent-cap-cids #{(valid-cid "a")}})
          ;; Axiom 527d920e L1 strict typing residuals
          neg-tok-res (bm/step-bounty st2 {:type :submit-deliverable
                                           :bounty-id "bounty-live-clock-1"
                                           :claimant-pubkey worker-pk
                                           :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                           :traces [(assoc live-tr :trace/thinking-tokens -5)]
                                           :current-epoch submit-epoch
                                           :now-ms submit-wall-ms
                                           :time-config time-cfg} db)
          bad-tc-res (bm/step-bounty st2 {:type :submit-deliverable
                                          :bounty-id "bounty-live-clock-1"
                                          :claimant-pubkey worker-pk
                                          :deliverable {:proof "ok" :trace-head-hash (:trace/deliverable-cid live-tr)}
                                          :traces [(assoc live-tr :trace/tool-calls ["bad-string"])]
                                          :current-epoch submit-epoch
                                          :now-ms submit-wall-ms
                                          :time-config time-cfg} db)
          bad-build-res (bm/build-trace-record-v3 db {:scenario-id "scen-live-1"
                                                      :actor-id "live-worker"
                                                      :actor-pubkey worker-pk
                                                      :harness 123
                                                      :timestamp-ms trace-wall-ms})
          ;; Axiom 527d920e L2 project-resolved-capability non-integer host arg checks
          bad-proj-ep (bm/project-resolved-capability (bm/init-capability-db) wire-traces-resp {:epoch "bad"})
          bad-proj-exp (bm/project-resolved-capability (bm/init-capability-db) wire-traces-resp
                                                       {:epoch 10 :expected {:cap/burn-floor "0"}})
          ;; Axiom 527d920e L3 future-dated cap excluded from consent & claim eligibility
          db-fut (:db (bm/transact-capability
                       (bm/init-capability-db)
                       {:cap/id "cap-fut-tr" :cap/cid (valid-cid "c") :agent/id "live-worker"
                        :agent/pubkey worker-pk :cap/kind :capability/traces
                        :cap/scope :subnet-only :cap/epoch 256000
                        :cap/timestamp-ms (+ submit-wall-ms 60000)}))
          fut-consent (bm/validate-trace-collection-consent db-fut worker-pk :subnet-only
                                                            {:now-ms submit-wall-ms :time-config time-cfg})]
      (is (false? (:ok? burn-mismatch)))
      (is (= :wire-capability-mismatch (:error burn-mismatch)))
      (is (true? (:ok? p1)))
      (is (true? (:ok? p2)))
      (is (false? (:ok? nil-scope-res)))
      (is (= :invalid-traces (:error nil-scope-res)))
      (is (false? (:ok? blank-harness-res)))
      (is (= :invalid-traces (:error blank-harness-res)))
      (is (false? (:ok? retro-live-res)))
      (is (= :trace-consent-required (:error retro-live-res)))
      (is (false? (:ok? future-live-res)))
      (is (= :trace-timestamp-invalid (:error future-live-res)))
      (is (true? (:ok? ok-live-res)))
      (is (= :settled (get-in ok-live-res [:state :bounties "bounty-live-clock-1" :status])))
      (is (false? (:ok? dur0-res)))
      (is (= :invalid-time-config (:error dur0-res)))
      (is (false? (:ok? str-dur-res)))
      (is (= :invalid-time-config (:error str-dur-res)))
      (is (false? (:ok? float-dur-res)))
      (is (= :invalid-time-config (:error float-dur-res)))
      (is (false? (:ok? overflow-ep-res)))
      (is (= :invalid-time-config (:error overflow-ep-res)))
      (is (false? (:ok? bad-now-res)))
      (is (= :invalid-now-ms (:error bad-now-res)))
      (is (false? (:ok? bad-ep-res)))
      (is (= :invalid-epoch (:error bad-ep-res)))
      (is (false? (:ok? verify-nil-now)))
      (is (= :invalid-now-ms (:error verify-nil-now)))
      (is (false? (:ok? neg-tok-res)))
      (is (= :invalid-traces (:error neg-tok-res)))
      (is (false? (:ok? bad-tc-res)))
      (is (= :invalid-traces (:error bad-tc-res)))
      (is (false? (:ok? bad-build-res)))
      (is (= :invalid-trace-record (:error bad-build-res)))
      (is (false? (:ok? bad-proj-ep)))
      (is (= :invalid-epoch (:error bad-proj-ep)))
      (is (false? (:ok? bad-proj-exp)))
      (is (= :invalid-expected-capability (:error bad-proj-exp)))
      (is (false? (:ok? fut-consent)))
      (is (= :trace-consent-required (:error fut-consent))))))
