(ns bitecho.hive.org-evolution-test
  "Overnight Org-Structure Evolution (2026-12-04, Brief CID 44c762a6...) — Strict TDD
   generative & unit tests for O1 (Genesis + 42B Conservation), O2 (Circle Governance),
   O3 (Pooled-Vault Faucet Steady + Viral), O4 (Twin Capability Contributions), and
   O5 (Fast-Time Accumulation Watch: Gini, Top-Share, Burn Sinks, Vault Trajectory)."
  (:require [bitecho.hive.org-evolution :as org]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn- load-canonical-genesis
  []
  (edn/read-string (slurp (io/resource "genesis/org-genesis-v1.edn"))))

(deftest o1-genesis-instantiation-and-capability-coverage-test
  (testing "O1: canonical org-genesis-v1.edn instantiates with exact 42B conservation and 100% subnet capability coverage"
    (let [cfg (load-canonical-genesis)
          st (org/instantiate-genesis cfg)
          cov (org/verify-capability-coverage cfg)]
      (is (true? (:ok? cov)) (pr-str cov))
      (is (empty? (:uncovered-capabilities cov)))
      (is (true? (org/conservation-holds? st)))
      (is (= 42000000000 (org/total-ech st)))
      (is (= 0 (:burned-cumulative st)))
      (is (= :nested-4-circle-pooled (:topology st)))
      (is (= #{:root :treasury :outreach :incubation :infrastructure}
             (set (keys (:circles st)))))
      (is (= 4200000000 (get-in st [:buckets :ecosystem-vault]))))))

(deftest prop-o1-42b-conservation-across-random-org-ops-test
  (testing "O1 (Rule 1): exact 42B conservation and non-negative balances hold across arbitrary sequences of faucet claims, relay burns, transfers, and capability invocations"
    (let [cfg (load-canonical-genesis)
          base-st (org/instantiate-genesis cfg)
          gen-op (gen/one-of
                  [(gen/tuple (gen/return :faucet-claim)
                              (gen/elements [:vector-twin :nexus-twin :lumen-twin :axiom-twin :user-newcomer-1])
                              (gen/choose 10000 400000))
                   (gen/tuple (gen/return :spend-dac)
                              (gen/elements [:vector-twin :nexus-twin :lumen-twin :axiom-twin :user-newcomer-1])
                              (gen/elements [:relay-burn :transfer])
                              (gen/choose 500 50000))
                   (gen/tuple (gen/return :capability-invoke)
                              (gen/elements [:vector-twin :nexus-twin :lumen-twin :axiom-twin])
                              (gen/elements [:vector-twin :nexus-twin :lumen-twin])
                              (gen/choose 1000 25000)
                              (gen/choose 100 2000))
                   (gen/tuple (gen/return :advance-epoch)
                              (gen/choose 1 10))])
          res (tc/quick-check
               40
               (prop/for-all [ops (gen/vector gen-op 1 25)]
                             (let [final-st
                                   (reduce
                                    (fn [st op]
                                      (let [[st' _]
                                            (case (first op)
                                              :faucet-claim
                                              (let [[_ nid amt] op]
                                                (org/issue-faucet-dac st nid amt))
                                              :spend-dac
                                              (let [[_ nid op-kind amt] op]
                                                (org/spend-faucet-dac st nid op-kind amt))
                                              :capability-invoke
                                              (let [[_ buyer provider price burn] op]
                                                (org/settle-capability-invocation st buyer provider :capability-publish price burn))
                                              :advance-epoch
                                              (let [[_ delta] op]
                                                (org/advance-epochs st delta)))]
                                        (if (org/conservation-holds? st')
                                          st'
                                          (reduced ::conservation-violated))))
                                    base-st
                                    ops)]
                               (and (not= final-st ::conservation-violated)
                                    (org/conservation-holds? final-st)
                                    (= 42000000000 (org/total-ech final-st))))))]
      (is (:pass? res) (pr-str res)))))

(deftest o2-circle-governance-consent-and-paramount-objection-test
  (testing "O2: circle consent round moves pointer on quorum without paramount objection, and fails closed on paramount objection or non-member signer"
    (let [st0 (org/instantiate-genesis (load-canonical-genesis))
          new-cid "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          ;; 1. Paramount objection blocks pointer move and emits counted :diagnose
          [st-obj eff-obj] (org/run-circle-consent-round
                            st0 :incubation
                            {:proposal-id "prop-inc-1"
                             :target-cid new-cid
                             :consents [:simon-twin :vector-twin]
                             :objections [{:member :nexus-twin :reason "scope-exceeds-circle-mandate"}]})
          ;; 2. Non-member signer rejected fail-closed
          [st-non eff-non] (org/run-circle-consent-round
                            st0 :incubation
                            {:proposal-id "prop-inc-2"
                             :target-cid new-cid
                             :consents [:lumen-twin :axiom-twin]
                             :objections []})
          ;; 3. Valid quorum with zero paramount objections moves pointer monotonically
          [st-ok eff-ok] (org/run-circle-consent-round
                          st0 :incubation
                          {:proposal-id "prop-inc-3"
                           :target-cid new-cid
                           :consents [:simon-twin :vector-twin :nexus-twin]
                           :objections []})]
      (is (= 0 (get-in st-obj [:circles :incubation :pointer-seq])))
      (is (some #(= :paramount-objection-blocked (:reason (second %))) eff-obj))
      (is (= 0 (get-in st-non [:circles :incubation :pointer-seq])))
      (is (some #(= :invalid-circle-quorum (:reason (second %))) eff-non))
      (is (= 1 (get-in st-ok [:circles :incubation :pointer-seq])))
      (is (= new-cid (get-in st-ok [:circles :incubation :pointer-cid])))
      (is (some #(= :circle-pointer-moved (first %)) eff-ok))
      (is (org/conservation-holds? st-ok)))))

(deftest o3-pooled-vault-faucet-steady-and-viral-test
  (testing "O3: faucet enforces 400 bps epoch cap, 1M per-agent cap, 720-epoch expiry, and INC-001 :allowed-ops #{:relay-burn} under steady + viral sweeps"
    (let [cfg (load-canonical-genesis)
          st0 (org/instantiate-genesis cfg)
          ;; Direct INC-001 enforcement check: :transfer rejected, :relay-burn succeeds
          [st1 _] (org/issue-faucet-dac st0 :user-newcomer-1 500000)
          [st-bad eff-bad] (org/spend-faucet-dac st1 :user-newcomer-1 :transfer 10000)
          [st-ok _] (org/spend-faucet-dac st-bad :user-newcomer-1 :relay-burn 10000)
          ;; Expiry check: advance 721 epochs -> unused DAC returns to ecosystem-vault
          [st-exp _] (org/advance-epochs st-ok 721)
          [_st-exp-spend eff-exp] (org/spend-faucet-dac st-exp :user-newcomer-1 :relay-burn 1000)
          ;; Steady + Viral sweeps
          steady (org/run-o3-faucet-sweep cfg {:profile :steady-state :epochs 60 :seed 42})
          viral (org/run-o3-faucet-sweep cfg {:profile :viral-wave :epochs 60 :seed 42})]
      (is (some #(= :spend-dac-op-denied (:reason (second %))) eff-bad))
      (is (= 10000 (:burned-cumulative st-ok)))
      (is (some #(= :spend-dac-expired (:reason (second %))) eff-exp))
      (is (= 4199990000 (get-in st-exp [:buckets :ecosystem-vault])))
      (is (org/conservation-holds? st-exp))
      (is (true? (:conservation-ok? steady)))
      (is (true? (:conservation-ok? viral)))
      (is (<= (:max-agent-claimed steady) 1000000))
      (is (<= (:max-agent-claimed viral) 1000000))
      (is (> (:throttled-claims viral) 0) "Viral burst must trigger 400 bps epoch cap or 1M agent cap"))))

(deftest o4-twin-capability-contributions-and-o5-accumulation-watch-test
  (testing "O4 & O5: twin capability contributions settle via HIVE-BIP-003 utility curves and O5 produces full Gini/top-share/burn/vault readout"
    (let [cfg (load-canonical-genesis)
          o4 (org/run-o4-twin-contributions cfg {:rounds 24 :seed 1337})
          o5-steady (org/run-o5-accumulation-watch cfg {:profile :steady-state :epochs 120 :seed 2026})
          o5-viral (org/run-o5-accumulation-watch cfg {:profile :viral-wave :epochs 120 :seed 2026})]
      (is (true? (:conservation-ok? o4)))
      (is (> (:settled-invocations o4) 0))
      (is (> (:burned-cumulative o4) 0))
      (is (true? (:conservation-ok? o5-steady)))
      (is (true? (:conservation-ok? o5-viral)))
      (is (<= 0.0 (double (:final-gini o5-steady)) 1.0))
      (is (<= 0.0 (double (:final-gini o5-viral)) 1.0))
      (is (<= 0.0 (double (:top1-share o5-steady)) 1.0))
      (is (#{:utopia :watch :dystopia} (:regime o5-steady)))
      (is (#{:utopia :watch :dystopia} (:regime o5-viral)))
      (is (= 121 (count (:epoch-series o5-steady))))))

  (testing "O5 v2 counterfactual: endogenous congestion pricing + 4-circle offers + buyer recycling strictly reduces long-horizon Gini while conserving 42B"
    (let [cfg (load-canonical-genesis)
          v1 (org/run-o5-accumulation-watch cfg {:profile :viral-wave :epochs 750 :seed 2026})
          v2 (org/run-o5-endogenous-counterfactual cfg {:profile :viral-wave :epochs 750 :seed 2026})]
      (is (true? (:conservation-ok? v1)))
      (is (true? (:conservation-ok? v2)))
      (is (= 42000000000 (:total-ech v2)))
      (is (< (double (:final-gini v2)) (double (:final-gini v1)))
          (str "Expected v2 endogenous Gini < v1 static Gini: " (:final-gini v2) " vs " (:final-gini v1)))
      (is (pos? (get-in v2 [:circle-revenues :outreach] 0))
          "Outreach circle earns non-zero capability revenue in v2"))))
