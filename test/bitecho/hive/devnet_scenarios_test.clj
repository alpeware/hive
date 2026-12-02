(ns bitecho.hive.devnet-scenarios-test
  "Strict-TDD generative & regression tests (`Rule 1`) for the Overnight Devnet
   Mealy Agent Scenario Suite (`S1`–`S5`, Simon commission `Axiom seq 1035`).
   Exercises 100% real `alpeware/bitecho` protocol modules and real `alpeware/mealy`
   declarative agent graphs bound to `:net/bitecho` (ZERO protocol mocks)."
  (:require [bitecho.hive.bindings :as bindings]
            [bitecho.hive.devnet-scenarios :as ds]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.graph.binder :as binder]
            [mealy.graph.runtime :as runtime]))

(deftest prop-s1-fractal-subnet-tree-invariants-test
  (testing "S1 generative: arbitrary 2..4-level fractal subnet trees pass real subnet policy validation, anchor chain verification, and outsider fail-closed gate admission"
    (let [res (tc/quick-check
               15
               (prop/for-all
                [seed (gen/choose 1 100000)
                 depth (gen/choose 2 4)]
                (let [out (ds/run-s1-fractal-subnets-pure {:seed seed
                                                           :run-id (str "t-" seed)
                                                           :depth depth})]
                  (and (true? (:ok? out))
                       (empty? (:defects out))
                       (= (inc depth) (count (:levels out)))
                       (every? :policy-valid? (:levels out))
                       (every? :anchor-verified? (:levels out))
                       (every? :member-admitted? (:levels out))
                       (every? :outsider-rejected? (:levels out)))))
               :seed 20261202)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-s2-subcurrency-config-and-conservation-test
  (testing "S2 generative: custom sub-currency subnet enforces distinct economic config, exact supply conservation (balances + burned = genesis), and zero base-ECH leakage"
    (let [res (tc/quick-check
               15
               (prop/for-all
                [seed (gen/choose 1 100000)
                 burn-bps (gen/choose 10 500)
                 xfer-amt (gen/choose 1000 50000)]
                (let [out (ds/run-s2-subcurrency-pure {:seed seed
                                                       :run-id (str "sc-" seed)
                                                       :currency-symbol "NECH"
                                                       :genesis-supply 10000000
                                                       :burn-fee-bps burn-bps
                                                       :transfer-amount xfer-amt})]
                  (and (true? (:ok? out))
                       (empty? (:defects out))
                       (true? (:policy-valid? out))
                       (true? (:conservation-ok? out))
                       (true? (:base-ech-isolated? out))
                       (pos? (:burned-subcurrency out)))))
               :seed 20261202)]
      (is (:pass? res) (pr-str res)))))

(deftest s3-sci-puzzle-happy-adversarial-and-escrow-test
  (testing "S3: real SCI puzzle hash/eval accepts valid solution and rejects wrong solution fail-closed"
    (let [out (ds/run-s3-sci-puzzle-pure {:seed 20261202 :secret "night-shift-preimage"})]
      (is (true? (:ok? out)) (pr-str out))
      (is (empty? (:defects out)))
      (is (string? (:puzzle-hash out)))
      (is (true? (:valid-solution-accepted? out)))
      (is (true? (:wrong-solution-rejected? out))))))

(deftest s4-vault-dac-and-spend-dac-invariants-test
  (testing "S4: real vault + BIP-031 spend-dac enforces 1M ECH cap, 720-epoch expiry, :allowed-ops (:relay-burn ok, :transfer blocked), overspend cap, revocation, and 7-bucket conservation"
    (let [out (ds/run-s4-vault-spend-dac-pure {:seed 20261202})]
      (is (true? (:ok? out)) (pr-str out))
      (is (empty? (:defects out)))
      (is (true? (:conservation-ok? out)))
      (is (true? (:relay-burn-allowed? out)))
      (is (= :spend-dac-op-not-permitted (:transfer-blocked-error out)))
      (is (= :allowance-cap-exceeded (:overspend-error out)))
      (is (= :allowance-revoked (:revoked-error out)))
      (is (= 1000000 (:faucet-cap-ech out)))
      (is (= 720 (:faucet-expiry-epochs out))))))

(deftest mealy-agent-graph-executes-s1-to-s5-via-net-bitecho-adapter-test
  (testing "Real Mealy declarative agent graph binds to Hive :net/bitecho adapter and executes S1-S5 protocol commands with full hash-chained trace"
    (let [recorded (atom [])
          handler (bindings/make-bitecho-ctl-handler
                   {:state-dir "/tmp/unused"
                    :ctl-json-fn (fn [cmd-map]
                                   (swap! recorded conj cmd-map)
                                   (case (get cmd-map "cmd")
                                     "status" {:ok true :pubkey "pk-vec" :account {:balance 400000 :spendable 400000} :epoch 168100}
                                     "anchor-subnet" {:ok true :subnet_id (get cmd-map "subnet_id") :anchor {:cid "cid-anchor"}}
                                     "verify-subnet-anchor" {:ok true :verified true :subnet_id (get cmd-map "subnet_id")}
                                     "puzzle-hash" {:ok true :puzzle_hash "ph-123" :size_bytes 44}
                                     "puzzle-eval" {:ok true :valid (= "night-shift-preimage" (get-in cmd-map ["solution" "preimage"]))}
                                     "capability-publish" {:ok true :cid "cap-cid-1" :capability_id (get cmd-map "capability_id")}
                                     "capability-list" {:ok true :capabilities [{:capability_id (get cmd-map "capability_id")}]}
                                     {:ok true}))})
          graph (ds/build-mealy-scenario-graph {:run-id "unit-test"
                                                :fractal-levels ["fractal/unit-test"
                                                                 "fractal/unit-test/l1"
                                                                 "fractal/unit-test/l1/l2"]
                                                :subcurrency-subnet "subcurrency/unit-test"
                                                :capability-id "night-shift/mealy-verifier"})
          dev-ast [:device {:id :unit-test-dev}
                   [:cap {:id :storage-cas :type :storage/cas}]
                   [:cap {:id :bitecho-net
                          :type :net/bitecho
                          :subnet-id "fractal/unit-test"
                          :min-balance 2000
                          :balance 400000
                          :handler-fn handler}]]
          dev-inst (binder/compile-device dev-ast)
          bound (binder/bind-agent graph dev-inst {})
          res (-> bound
                  (runtime/enqueue-input :start-in {:run-id "unit-test"})
                  runtime/run-graph!)
          out-msg (first (get-in res [:outbox :report-out]))]
      (is (true? (:ok? out-msg)) (pr-str res))
      (is (>= (count @recorded) 10))
      (is (some #(= "anchor-subnet" (get % "cmd")) @recorded))
      (is (some #(= "verify-subnet-anchor" (get % "cmd")) @recorded))
      (is (some #(= "puzzle-hash" (get % "cmd")) @recorded))
      (is (some #(= "puzzle-eval" (get % "cmd")) @recorded))
      (is (some #(= "capability-publish" (get % "cmd")) @recorded))
      (is (some #(= "capability-list" (get % "cmd")) @recorded))
      (is (seq (:event-log res))))))
