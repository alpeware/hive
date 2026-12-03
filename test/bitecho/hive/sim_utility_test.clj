(ns bitecho.hive.sim-utility-test
  "Strict-TDD generative (`clojure.test.check`) and D1-D4 falsification tests for HIVE-BIP-003."
  (:require [bitecho.crypto :as crypto]
            [bitecho.economy.account :as account]
            [bitecho.hive.scorer :as scorer]
            [bitecho.hive.sim.fabric :as fabric]
            [bitecho.hive.sim.lifecycle :as lifecycle]
            [bitecho.hive.sim.market :as market]
            [bitecho.hive.sim.utility :as utility]
            [bitecho.state-machine :as state-machine]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private gen-pos-double
  (gen/double* {:min 1.0 :max 500.0 :NaN? false :infinite? false}))

;; =============================================================================
;; §7 Generative Invariants
;; =============================================================================

(defspec ^{:doc "Buyer utility U_i^buy is strictly decreasing in price, burn, and latency above L_0, and increasing in subsidy."}
  buyer-utility-monotonicity 40
  (prop/for-all [arch (gen/elements utility/core-archetypes)
                 seed (gen/choose 1 100000)
                 p-lo (gen/double* {:min 10.0 :max 200.0 :NaN? false :infinite? false})
                 dp (gen/double* {:min 1.0 :max 150.0 :NaN? false :infinite? false})
                 db (gen/double* {:min 1.0 :max 50.0 :NaN? false :infinite? false})
                 dlat (gen/double* {:min 100.0 :max 2000.0 :NaN? false :infinite? false})
                 dsub (gen/double* {:min 1.0 :max 50.0 :NaN? false :infinite? false})]
                (let [rng (crypto/make-random seed)
                      prof (utility/sample-agent-utility-profile arch rng)
                      l0 (:l0-ms prof)
                      base {:attested-sla-bps 9600 :price-ech p-lo :burn-ech 2.0 :subsidy-ech 0.0
                            :lat-ms (+ l0 50.0) :n-active 25 :rho 0.5}
                      u-base (utility/evaluate-agent-utility prof {} base :buy)
                      u-hi-price (utility/evaluate-agent-utility prof {} (assoc base :price-ech (+ p-lo dp)) :buy)
                      u-hi-burn (utility/evaluate-agent-utility prof {} (assoc base :burn-ech (+ 2.0 db)) :buy)
                      u-hi-lat (utility/evaluate-agent-utility prof {} (assoc base :lat-ms (+ l0 50.0 dlat)) :buy)
                      u-hi-sub (utility/evaluate-agent-utility prof {} (assoc base :subsidy-ech dsub) :buy)]
                  (and (< u-hi-price u-base)
                       (< u-hi-burn u-base)
                       (< u-hi-lat u-base)
                       (> u-hi-sub u-base)))))

(defspec ^{:doc "f_net decreases strictly past rho_crit and turns negative past explicit zero-crossing rho_0."}
  network-congestion-inversion-property 40
  (prop/for-all [n-active (gen/choose 1 500)
                 rho-crit (gen/double* {:min 0.5 :max 0.95 :NaN? false :infinite? false})
                 d1 (gen/double* {:min 0.05 :max 0.5 :NaN? false :infinite? false})
                 d2 (gen/double* {:min 0.05 :max 0.5 :NaN? false :infinite? false})]
                (let [opts {:alpha-liq 1.0 :alpha-cong 2.5 :rho-crit rho-crit}
                      r1 (+ rho-crit d1)
                      r2 (+ r1 d2)
                      rho0 (utility/congestion-zero-crossing n-active opts)
                      f1 (utility/network-effect n-active r1 opts)
                      f2 (utility/network-effect n-active r2 opts)
                      f-past (utility/network-effect n-active (+ rho0 0.05) opts)]
                  (and (< f2 f1)
                       (< f-past 0.0)))))

(defspec ^{:doc "Single-home kappa_i hysteresis: nonzero on :stay vs :churn, zero double-count, and :diagnose only on transitions."}
  single-home-switching-hysteresis 40
  (prop/for-all [arch (gen/elements utility/core-archetypes)
                 seed (gen/choose 1 100000)
                 u-alt (gen/double* {:min 0.0 :max 12.0 :NaN? false :infinite? false})]
                (let [rng (crypto/make-random seed)
                      prof (utility/sample-agent-utility-profile arch rng)
                      obs {:attested-sla-bps 9600 :price-ech 140.0 :burn-ech 1.0 :lat-ms 300.0 :n-active 20 :rho 0.5}
                      d-alt (utility/decide-participation prof {} :alt obs u-alt rng {:choice-mode :logit})
                      d-mh (utility/decide-participation prof {} :multi-home obs u-alt rng {:choice-mode :logit})
                      d-bit (utility/decide-participation prof {} :bitecho obs u-alt rng {:choice-mode :logit})
                      stay-res (utility/decide-participation prof {} :bitecho obs -100.0 rng {:choice-mode :deterministic})
                      churn-res (utility/decide-participation prof {} :bitecho obs 1000.0 rng {:choice-mode :deterministic})
                      h (:horizon-tasks prof)
                      expected-alt-gap (/ (:kappa-base prof) h)
                      expected-bit-gap (/ (+ (:kappa-base prof) (* (:kappa-rep prof) (:attested-rep prof))) h)]
                  (and (> (:delta-u d-bit) (:delta-u d-mh))
                       (> (:delta-u d-mh) (:delta-u d-alt))
                       (< (Math/abs (- (- (:delta-u d-mh) (:delta-u d-alt)) expected-alt-gap)) 1e-9)
                       (< (Math/abs (- (- (:delta-u d-bit) (:delta-u d-mh)) expected-bit-gap)) 1e-9)
                       (= :stay (:decision stay-res))
                       (empty? (:effects stay-res))
                       (= :churn (:decision churn-res))
                       (= :diagnose (:effect (first (:effects churn-res))))))))

(defspec ^{:doc "Deterministic mode is strictly NaN-free including at exact Delta U = 0 and extreme values."}
  deterministic-mode-nan-free 40
  (prop/for-all [arch (gen/elements utility/core-archetypes)
                 seed (gen/choose 1 100000)
                 du-offset (gen/elements [-1e6 -1.0 0.0 1.0 1e6])]
                (let [rng (crypto/make-random seed)
                      prof (utility/sample-agent-utility-profile arch rng)
                      obs {:attested-sla-bps 9500 :price-ech 150.0 :burn-ech 0.75 :lat-ms 400.0 :n-active 10 :rho 0.4}
                      u-b (utility/evaluate-agent-utility prof {} obs :buy)
                      res (utility/decide-participation prof {} :multi-home obs (- u-b du-offset) rng {:choice-mode :deterministic})]
                  (and (not (Double/isNaN (:p-bitecho res)))
                       (not (Double/isNaN (:bitecho-share res)))
                       (not (Double/isNaN (:delta-u res)))
                       (contains? #{:enter :stay :churn} (:decision res))
                       (not= :multi-home (:decision res))))))

(defspec ^{:doc "CRN reproducibility: identical seeds produce identical profiles, decisions, and belief updates."}
  crn-reproducibility 30
  (prop/for-all [arch (gen/elements utility/core-archetypes)
                 seed (gen/choose 1 100000)]
                (let [run-once (fn []
                                 (let [r1 (crypto/fork-random (crypto/make-random seed) "p")
                                       r2 (crypto/fork-random (crypto/make-random seed) "d")
                                       prof (utility/sample-agent-utility-profile arch r1)
                                       obs {:attested-sla-bps 9500 :price-ech 150.0 :burn-ech 0.75 :lat-ms 500.0 :n-active 15 :rho 0.5}
                                       dec-res (utility/decide-participation prof {} :alt obs nil r2 {:choice-mode :logit})
                                       b1 (utility/update-agent-beliefs {} {:outcome :timeout :lat-ms 900.0 :cost-ech 10.0 :rho 0.85} {:hysteresis? true})]
                                   [prof dec-res b1]))]
                  (= (run-once) (run-once)))))

(defspec ^{:doc "market/clearing-utility remains 100% invariant to max-wtp-ech = 10^9 and claimed-sla-bps."}
  clearing-utility-invariance 30
  (prop/for-all [sla (gen/choose 5000 10000)
                 price gen-pos-double
                 ref-p (gen/choose 50 500)
                 c1 (gen/choose 0 10000)
                 c2 (gen/choose 0 10000)]
                (let [o1 {:attested-sla-bps sla :unit-price-ech (long price) :claimed-sla-bps c1 :max-wtp-ech 100}
                      o2 {:attested-sla-bps sla :unit-price-ech (long price) :claimed-sla-bps c2 :max-wtp-ech 1000000000}]
                  (= (market/clearing-utility o1 ref-p)
                     (market/clearing-utility o2 ref-p)))))

(defspec ^{:doc "scorer/score-agent-payoffs is complete across arbitrary agent/market maps and fallback cashflows."}
  score-agent-payoffs-completeness 30
  (prop/for-all [rev (gen/choose 0 10000)
                 spend (gen/choose 0 5000)
                 faucet (gen/choose 0 2000)
                 burn (gen/choose 0 500)
                 ru (gen/double* {:min -50.0 :max 50.0 :NaN? false :infinite? false})]
                (let [ts {:market {:per-provider-earned-revenue-ech {:p1 rev}
                                   :per-provider-protocol-burns-ech {:p1 burn}
                                   :per-buyer-spend-ech {:b1 spend}
                                   :per-buyer-faucet-replenished-ech {:b1 faucet}
                                   :offers {"o1" {:provider-id :p1 :attested-sla-bps 9600 :status :active}}}
                          :agent-states {:b1 {:home :bitecho :ever-entered? true :beliefs {:ema-sla 0.95}}
                                         :b2 {:home :alt :ever-entered? false :beliefs {:ema-sla 0.90}}}}
                      payoffs (scorer/score-agent-payoffs ts {:b1 ru :p1 ru})]
                  (and (= #{:p1 :b1 :b2} (set (keys payoffs)))
                       (= (- rev burn) (get-in payoffs [:p1 :net-ech]))
                       (= (- faucet spend) (get-in payoffs [:b1 :net-ech]))
                       (false? (get-in payoffs [:b2 :churned?]))
                       (every? #(and (number? (:realized-utility %))
                                     (integer? (:net-ech %))
                                     (boolean? (:survival? %))
                                     (integer? (:sla-bps %))
                                     (boolean? (:churned? %)))
                               (vals payoffs))))))

;; =============================================================================
;; Domain Guards, Belief Hysteresis, D1-D4 Falsification & Scorer Payoffs
;; =============================================================================

(deftest domain-guards-and-belief-hysteresis-test
  (testing "Domain guards reject L_0 <= 0, non-integer lat-power, NaN, and unknown enums; :abstain vs :churn"
    (is (thrown? clojure.lang.ExceptionInfo
                 (utility/latency-disutility {:w-lat 1.0 :l0-ms 0.0 :lat-power 2} 100.0)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (utility/latency-disutility {:w-lat 1.0 :l0-ms 100.0 :lat-power 1.5} 100.0)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (utility/sample-agent-utility-profile :unknown-arch (crypto/make-random 1))))
    (let [prof (utility/sample-agent-utility-profile :edge-worker (crypto/make-random 7))
          obs {:attested-sla-bps 9600 :price-ech 150.0 :burn-ech 0.0 :lat-ms 400.0 :n-active 20 :rho 0.5}
          abstain (utility/decide-participation prof {} :alt obs 1000.0 nil {:choice-mode :deterministic})
          enter (utility/decide-participation prof {} :alt obs -100.0 nil {:choice-mode :deterministic})
          mh (utility/decide-participation prof {} :bitecho obs
                                           (+ (utility/evaluate-agent-utility prof {} obs :buy)
                                              (/ (+ (:kappa-base prof) (:kappa-rep prof)) (:horizon-tasks prof)))
                                           nil {:choice-mode :logit})
          nan-res (utility/decide-participation prof {} :bitecho obs Double/NaN nil {:choice-mode :logit})]
      (is (= :abstain (:decision abstain)))
      (is (empty? (:effects abstain)))
      (is (= :agent-entered (:reason (first (:effects enter)))))
      (is (= :agent-multi-homed (:reason (first (:effects mh)))))
      (is (= :invalid-utility-input (:reason (first (:effects nan-res)))))
      (is (= 500.0 (utility/derive-market-lat-ms {:fault-policy {:min-latency-epochs 1 :max-latency-epochs 3}} :standard)))))
  (testing "Fast-drop / slow-recovery hysteresis drops EMA SLA faster on timeout and drives Hook 1 utility"
    (let [prof (utility/sample-agent-utility-profile :enterprise-delegate (crypto/make-random 9))
          b0 {:ema-sla 0.95 :ema-lat-ms 400.0 :ema-cost 150.0 :ema-rho 0.5 :obs-count 1}
          b-drop (utility/update-agent-beliefs b0 {:outcome :timeout :lat-ms 400.0 :cost-ech 0.0 :rho 0.5} {:hysteresis? true})
          b-rec (utility/update-agent-beliefs b-drop {:outcome :settled :lat-ms 400.0 :cost-ech 150.0 :rho 0.5} {:hysteresis? true})
          obs {:attested-sla-bps 9600 :price-ech 150.0 :burn-ech 0.0 :lat-ms 400.0 :n-active 20 :rho 0.5 :use-beliefs? true}]
      (is (> (- (:ema-sla b0) (:ema-sla b-drop))
             (- (:ema-sla b-rec) (:ema-sla b-drop))))
      (is (< (utility/evaluate-agent-utility prof b-drop obs :buy)
             (utility/evaluate-agent-utility prof b0 obs :buy))))))

(deftest d1-to-d4-falsification-suite-test
  (testing "D1 Cold-Start Adoption Cliff"
    (let [d1 (utility/run-d1-cold-start {:seed 20261202})]
      (is (= :d1-cold-start (:scenario d1)))
      (is (true? (:crosses-n-star-with-subsidy? d1)))
      (is (true? (:fails-without-subsidy? d1)))))
  (testing "D2 Elasticity & Take-Rate Stress (e_ref=2 vs 10, take in [1,200] bps, Laffer peak & churn knee)"
    (let [d2 (utility/run-d2-elasticity-stress {:seed 20261202})]
      (is (= :d2-elasticity-stress (:scenario d2)))
      (is (true? (:high-elasticity-steeper-drop? d2)))
      (is (some? (:laffer-peak-take-bps d2)))
      (is (some? (:churn-knee-take-bps d2)))
      (is (> (utility/provider-min-price-floor 100.0 200)
             (utility/provider-min-price-floor 100.0 50)))))
  (testing "D3 Multi-Homing Rival (:edge-worker multi-homes/defects, :enterprise-delegate retains share)"
    (let [d3 (utility/run-d3-multihoming-rival {:seed 20261202})]
      (is (= :d3-multihoming-rival (:scenario d3)))
      (is (true? (:lock-in-verified? d3)))
      (is (> (:enterprise-share d3) (:edge-share d3)))))
  (testing "D4 Congestion Inversion (Sybil defense ON vs OFF)"
    (let [d4 (utility/run-d4-congestion-inversion {:seed 20261202})]
      (is (= :d4-congestion-inversion (:scenario d4)))
      (is (true? (:inversion-churn-verified? d4)))
      (is (neg? (get-in d4 [:defense-off :f-net])))
      (is (> (get-in d4 [:defense-off :churn-rate])
             (get-in d4 [:defense-on :churn-rate]))))))

(deftest lifecycle-hooks-and-scorer-payoffs-test
  (testing "Non-empty settle-cleared-batches cashflow identity across take-bps in [1, 120, 200] + precedence & mismatch"
    (let [rng0 (crypto/make-random 42)
          b-pk (:pubkey-hex (fabric/derive-keypair rng0 "test/buyer"))
          p-pk (:pubkey-hex (fabric/derive-keypair rng0 "test/prov"))
          init-bal 100000
          make-fab (fn [cfg-bps]
                     (let [st0 (-> (state-machine/init-state [p-pk] p-pk)
                                   (assoc :reconciled-epoch-burns 0 :reconciled-epoch-takes 0)
                                   (assoc-in [:config :settlement-take-bps] cfg-bps)
                                   (assoc-in [:ledger b-pk] (account/map->AccountState {:balance init-bal :seq 0 :deps []}))
                                   (assoc-in [:ledger p-pk] (account/map->AccountState {:balance init-bal :seq 0 :deps []})))]
                       {:master-rng (crypto/make-random 42)
                        :network-genesis-cid "genesis-test"
                        :light-nodes {:builder-larg-1 {:pubkey-hex p-pk} :builder-larg-2 {:pubkey-hex b-pk}}
                        :state st0
                        :diagnostics {}}))]
      (doseq [tbps [1 120 200]]
        (let [fab0 (make-fab tbps)
              m0 (-> (market/init-market-state {:subnet-fee-bps 0})
                     (market/register-offer {:offer-id "o1" :capability-type :llm-inference :unit-price-ech 200
                                             :marginal-cost-ech 80 :capacity-units-per-epoch 10 :provider-id :builder-larg-1
                                             :provider-pubkey p-pk :subnet-id "root/markets/larg-tac"
                                             :attested-sla-bps 9600 :true-delivery-prob 1.0}))
              cleared [{:offer-id "o1" :buyer-id :builder-larg-2 :buyer-pubkey b-pk :provider-id :builder-larg-1
                        :provider-pubkey p-pk :subnet-id "root/markets/larg-tac" :capability-type :llm-inference
                        :units 5 :gross-ech 10000}]
              res (market/settle-cleared-batches fab0 m0 cleared {:epoch 1})
              cf (market/compute-builder-cashflow (:fabric res) (:market res)
                                                  [:builder-larg-1 :builder-larg-2]
                                                  {:builder-larg-1 init-bal :builder-larg-2 init-bal})
              out1 (first (:settled-outcomes res))]
          (is (= tbps (:take-bps out1)))
          (is (= 5 (:task-units out1)))
          (is (= 0 (get-in cf [:builder-larg-1 :identity-delta-ech])))
          (is (= 0 (get-in cf [:builder-larg-2 :identity-delta-ech])))))
      (let [mm-res (market/settle-cleared-batches (make-fab 50) (market/init-market-state {}) []
                                                  {:epoch 1 :settlement-take-bps 175})
            fallback-payoffs (scorer/score-agent-payoffs
                              {:builder-cashflow {:builder-larg-1 {:earned-ech 5000 :replenished-ech 200
                                                                   :buyer-spend-ech 1000 :subnet-fees-paid-ech 50
                                                                   :protocol-burns-paid-ech 60}}}
                              {})
            ep-score (scorer/score-episode {:status :fixed-point-2 :turn-order [:a :b] :turns []
                                            :chaos-results {:all-green? true}})]
        (is (= 175 (get-in mm-res [:fabric :state :config :settlement-take-bps])))
        (is (= 1 (get-in mm-res [:market :diagnostics :settlement-take-mismatch])))
        (is (= 4090 (get-in fallback-payoffs [:builder-larg-1 :net-ech])))
        (is (= 1.0 (:team-reward ep-score)))
        (is (= 120 (:settlement-take-bps (lifecycle/scale-full-lifecycle-config {:settlement-take-bps 120} 72))))))))

(deftest a11-end-to-end-trial-and-sweep-test
  (testing "A-11: run-full-network-trial, score-agent-payoffs, high-u-alt churn, and run-scenario-sweep :utility-grid"
    (let [opts {:seed 42
                :scenario :base
                :epochs 15
                :time-compression-factor 36
                :theta {:settlement-take-bps 120 :burn-fee-ech 5 :relay-fee-ech 2}
                :utility-opts {:u-alt 0.35 :deterministic? false}}
          tr1 (lifecycle/run-full-network-trial opts)
          tr1-dup (lifecycle/run-full-network-trial opts)
          payoffs1 (scorer/score-agent-payoffs tr1 (:realized-utilities tr1))
          payoffs1-dup (scorer/score-agent-payoffs tr1-dup (:realized-utilities tr1-dup))
          tr-churn (lifecycle/run-full-network-trial (assoc-in opts [:utility-opts :u-alt] 5000.0))
          payoffs-churn (scorer/score-agent-payoffs tr-churn (:realized-utilities tr-churn))
          sweep (lifecycle/run-scenario-sweep
                 {:scenarios [:base :fee-shock]
                  :seeds [101]
                  :epochs 10
                  :time-compression-factor 36
                  :theta {:settlement-take-bps 120}
                  :utility-grid [{:u-alt 0.25 :deterministic? true}
                                 {:u-alt 0.50 :deterministic? false}]})]
      (is (true? (get-in tr1 [:final-conservation :ok?])))
      (is (= 42000000000 (+ (get-in tr1 [:final-conservation :vault-check :total-supply])
                            (get-in tr1 [:final-conservation :unminted-conditional]))))
      (is (true? (:all-epochs-conserved? tr1)))
      (is (nil? (get-in tr1 [:diagnostics :settlement-take-mismatch])))
      (is (= (:realized-utilities tr1) (:realized-utilities tr1-dup)))
      (is (= payoffs1 payoffs1-dup))
      (is (pos? (count payoffs1)))
      (is (true? (get-in tr-churn [:final-conservation :ok?])))
      (is (true? (:all-epochs-conserved? tr-churn)))
      (is (pos? (get-in tr-churn [:diagnostics :agent-churned] 0)))
      (is (pos? (count (filter (comp :churned? val) payoffs-churn))))
      (is (= 4 (count (:results sweep))))
      (is (true? (:all-conserved? sweep)))
      (is (true? (:robustness-pass? sweep)))
      (is (every? #(pos? (count (scorer/score-agent-payoffs % (:realized-utilities %)))) (:results sweep))))))
