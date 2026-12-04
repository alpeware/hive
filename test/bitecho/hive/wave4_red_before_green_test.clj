(ns bitecho.hive.wave4-red-before-green-test
  "Unification IV — Wave 4 Red-before-Green Gate Tests (§C Items 7, 8, 9, 10, 12).

   Proves that all 5 in-memory §C behavior items reproduce RED against pre-Wave-4
   `alpeware/bitecho @ 34c2fb6`, ready to flip 5/5 GREEN when Wave 4 lands."
  (:require [bitecho.hive.scenarios.wave4-harness :as w4]
            [clojure.test :refer [deftest is testing]]))

(deftest wave4-red-before-green-c7-rule6-completeness-test
  (testing "§C7: cli/command-specs is incomplete vs supported-cli-verbs on 34c2fb6 (RED)"
    (let [r (w4/probe-c7-rule6-command-specs-completeness)]
      (is (false? (:ok? r)) (pr-str r))
      (is (pos? (get-in r [:evidence :missing-count]))))))

(deftest wave4-red-before-green-c8-protocol-mismatch-test
  (testing "§C8: unknown protocol verb lacks typed :protocol-mismatch record + diagnostic count on 34c2fb6 (RED)"
    (let [r (w4/probe-c8-protocol-mismatch-typed-record)]
      (is (false? (:ok? r)) (pr-str r))
      (is (zero? (get-in r [:evidence :diagnostics-protocol-mismatch]))))))

(deftest wave4-red-before-green-c9-f1-pending-transfer-ttl-test
  (testing "§C9: never-finalizing pending transfer never expires across +100 epochs on 34c2fb6 (RED)"
    (let [r (w4/probe-c9-f1-pending-transfer-ttl-expiry)]
      (is (false? (:ok? r)) (pr-str r))
      (is (= 1 (get-in r [:evidence :seq-after-stale-snap]))))))

(deftest wave4-red-before-green-c10-f3-alias-canonical-keys-test
  (testing "§C10: spend-dac-issue emits parallel spellings max_amount/expires_epoch on 34c2fb6 (RED)"
    (let [r (w4/probe-c10-f3-alias-canonical-keys)]
      (is (false? (:ok? r)) (pr-str r))
      (is (contains? (get-in r [:evidence :built-cmd-map]) "max_amount")))))

(deftest wave4-red-before-green-c12-capability-list-readthrough-test
  (testing "§C12: plan-pointer-readthrough returns {:needed? false} for capability-list on 34c2fb6 (RED)"
    (let [r (w4/probe-c12-capability-list-readthrough-plan)]
      (is (false? (:ok? r)) (pr-str r))
      (is (false? (get-in r [:evidence :plan :needed?]))))))

(deftest wave4-red-before-green-aggregate-5-of-5-test
  (testing "Aggregate Wave 4 Gate: 5/5 §C probes RED on bitecho @ 34c2fb6"
    (let [report (w4/run-all-wave4-probes)]
      (is (= 5 (:total report)))
      (is (= 5 (:red-count report)) (pr-str report))
      (is (= 0 (:green-count report)) (pr-str report)))))
