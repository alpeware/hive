(ns bitecho.hive.burn-catchup-sim-test
  "Strict-TDD Hive simulator test suite for the 2026-11-30 validator restart/wedge
   burn-receipt catch-up divergence (`Axiom seq 916`, `Nexus seq 416`).

   Contains:
   1. `nov30-burn-catchup-invariant-test` — asserts the REQUIRED post-fix protocol invariant
      (all 6 validators converge to identical balance 49,131,150 ECH and 6/6 light-node quorum
      succeeds after staggered >16-epoch restarts). **INTENTIONALLY RED** on `bitecho @ f77a7f2`
      to prove the bug first; turns GREEN once Nexus's Step 2 catch-up fix lands.
   2. `nov30-burn-catchup-reproducer-telemetry-test` — verifies simulator determinism, warmup
      6/6 quorum, pre-ns2-wedge 4/6 quorum, and generative `test.check` burn/gap invariance."
  (:require [bitecho.hive.burn-catchup-sim :as sim]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest nov30-burn-catchup-invariant-test
  (testing "POST-FIX PROTOCOL INVARIANT (RED on bitecho @ f77a7f2 -> GREEN after Step 2 patch):
            Staggered >16-epoch validator restarts during ECH burns MUST NOT cause permanent
            balance divergence or light-node `validator-state-disagreement`"
    (let [{:keys [warmup-quorum pre-ns2-quorum post-ns2-quorum
                  balances finalized-epochs gap-jump-counts]}
          (sim/run-nov30-axiom-stall-scenario)]
      (is (true? (:ok? warmup-quorum))
          (str "Warmup 6/6 quorum should succeed: " (pr-str warmup-quorum)))
      (is (= 6 (:quorum-count warmup-quorum)))
      (is (true? (:ok? pre-ns2-quorum))
          (str "Pre-ns2-wedge 4/6 quorum should succeed: " (pr-str pre-ns2-quorum)))
      ;; All 6 validators catch up to the same finalized epoch window
      (is (<= (- (apply max (vals finalized-epochs))
                 (apply min (vals finalized-epochs)))
              2)
          (str "All 6 validators should catch up to the same finalized epoch: " (pr-str finalized-epochs)))
      ;; Uninterrupted 3/6 validators always have exact expected balance
      (doseq [r [:node1 :node2 :node3]]
        (is (= sim/NOV30-EXPECTED-FINAL-BALANCE (get balances r))
            (str "Uninterrupted validator " r " balance mismatch: " (pr-str balances))))
      ;; THE BUG: on f77a7f2, ns1 (+11,000), ns3 (+1,200), ns2 (+500) diverge permanently,
      ;; dropping agreeing validators from 4/6 -> 3/6 and triggering validator-state-disagreement!
      (is (= sim/NOV30-EXPECTED-FINAL-BALANCE (:ns1 balances))
          (str "ns1 drifted by +" (- (:ns1 balances) sim/NOV30-EXPECTED-FINAL-BALANCE)
               " ECH (gap-jumps=" (:ns1 gap-jump-counts) ")"))
      (is (= sim/NOV30-EXPECTED-FINAL-BALANCE (:ns3 balances))
          (str "ns3 drifted by +" (- (:ns3 balances) sim/NOV30-EXPECTED-FINAL-BALANCE)
               " ECH (gap-jumps=" (:ns3 gap-jump-counts) ")"))
      (is (= sim/NOV30-EXPECTED-FINAL-BALANCE (:ns2 balances))
          (str "ns2 drifted by +" (- (:ns2 balances) sim/NOV30-EXPECTED-FINAL-BALANCE)
               " ECH (gap-jumps=" (:ns2 gap-jump-counts) ")"))
      (is (true? (:ok? post-ns2-quorum))
          (str "Post-ns2-wedge light-node quorum MUST succeed (got " (pr-str post-ns2-quorum)
               ", balances=" (pr-str balances) ")")))

    (testing "Axiom M1/M2: already-split 3-vs-1-vs-1-vs-1 fleet fails closed without repair,
            then heals automatically to 6/6 once 1 drifted validator (:ns2) is repaired to canonical"
      (let [{:keys [unrepaired-quorum unrepaired-balances
                    repaired-quorum repaired-balances]}
            (sim/run-already-split-nov30-repair-scenario)]
      ;; M1 proof: under 3/6 agreeing validators, reconcile MUST fail closed (no silent drift or fake heal)
        (is (false? (:ok? unrepaired-quorum)))
        (is (= "validator-state-disagreement" (:error unrepaired-quorum)))
        (is (= (+ sim/NOV30-EXPECTED-FINAL-BALANCE 11000) (:ns1 unrepaired-balances)))
        (is (= (+ sim/NOV30-EXPECTED-FINAL-BALANCE 1200) (:ns3 unrepaired-balances)))
        (is (= (+ sim/NOV30-EXPECTED-FINAL-BALANCE 500) (:ns2 unrepaired-balances)))
      ;; Post-M1-repair proof (RED on f77a7f2 -> GREEN with d59): after repairing :ns2 (restoring 4/6),
      ;; :ns1 and :ns3 self-heal automatically to canonical 49,131,150 and quorum hits 6/6!
        (is (= sim/NOV30-EXPECTED-FINAL-BALANCE (:ns1 repaired-balances))
            (str "ns1 should self-heal after ns2 repair restores 4/6 quorum: " (pr-str repaired-balances)))
        (is (= sim/NOV30-EXPECTED-FINAL-BALANCE (:ns3 repaired-balances))
            (str "ns3 should self-heal after ns2 repair restores 4/6 quorum: " (pr-str repaired-balances)))
        (is (true? (:ok? repaired-quorum)))
        (is (= 6 (:quorum-count repaired-quorum)))))))

(deftest nov30-burn-catchup-harness-and-generative-test
  (testing "Deterministic replay: identical seeds produce identical balances, epochs & quorum results"
    (let [r1 (sim/run-nov30-axiom-stall-scenario {:seed "det-seed-1"})
          r2 (sim/run-nov30-axiom-stall-scenario {:seed "det-seed-1"})]
      (is (= (:balances r1) (:balances r2)))
      (is (= (:finalized-epochs r1) (:finalized-epochs r2)))
      (is (= (:post-ns2-quorum r1) (:post-ns2-quorum r2)))))

  (testing "Generative test.check: short outages (<= max-ancestor-sync-depth) NEVER lose burn receipts"
    (let [res (tc/quick-check
               10
               (prop/for-all
                [burn-amt (gen/choose 100 2000)
                 short-gap (gen/choose 2 6)]
                (let [sim0 (-> (sim/init-cluster {:seed (str "short-" burn-amt "-" short-gap)
                                                  :initial-balance 1000000
                                                  :max-ancestor-sync-depth 16})
                               (sim/advance-epochs 6))
                      sim1 (sim/run-downtime-burn-window sim0 {:role :ns2
                                                               :burn-amounts [burn-amt]
                                                               :gap-epochs short-gap
                                                               :settle-epochs 8})
                      bals (sim/account-balances sim1)
                      q (:quorum (sim/query-light-node-quorum sim1 "short-gap-q"))]
                  (and (= 1 (count (distinct (vals bals))))
                       (= (- 1000000 burn-amt) (:node1 bals))
                       (true? (:ok? q))
                       (= 6 (:quorum-count q))))))]
      (is (:pass? res) (pr-str res)))))
