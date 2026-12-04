(ns bitecho.hive.wave4-red-before-green-test
  "Unification IV — Wave 4 Green Regression Gate Tests (§C Items 7, 8, 9, 10, 12).

   Proves that all 5 in-memory §C behavior items, which reproduced RED against
   `alpeware/bitecho @ 34c2fb6`, flip 5/5 GREEN on `alpeware/bitecho` Wave 4 (`65b0a73+`)."
  (:require [bitecho.hive.scenarios.wave4-harness :as w4]
            [clojure.test :refer [deftest is testing]]))

(deftest wave4-green-c7-rule6-completeness-test
  (testing "§C7: cli/command-specs covers 100% of supported-cli-verbs (missing-count 0) GREEN"
    (let [r (w4/probe-c7-rule6-command-specs-completeness)]
      (is (true? (:ok? r)) (pr-str r))
      (is (zero? (get-in r [:evidence :missing-count]))))))

(deftest wave4-green-c8-protocol-mismatch-test
  (testing "§C8: unknown protocol verb emits typed :protocol-mismatch record + diagnostic count GREEN"
    (let [r (w4/probe-c8-protocol-mismatch-typed-record)]
      (is (true? (:ok? r)) (pr-str r))
      (is (= 1 (get-in r [:evidence :diagnostics-protocol-mismatch]))))))

(deftest wave4-green-c9-f1-pending-transfer-ttl-test
  (testing "§C9: never-finalizing pending transfer expires across TTL with counted :diagnose GREEN"
    (let [r (w4/probe-c9-f1-pending-transfer-ttl-expiry)]
      (is (true? (:ok? r)) (pr-str r))
      (is (= 0 (get-in r [:evidence :seq-after-stale-snap])))
      (is (= 1 (get-in r [:evidence :diag-expired]))))))

(deftest wave4-green-c10-f3-alias-canonical-keys-test
  (testing "§C10: spend-dac-issue resolves aliases strictly to canonical cap/expiry_epoch without parallel spellings GREEN"
    (let [r (w4/probe-c10-f3-alias-canonical-keys)]
      (is (true? (:ok? r)) (pr-str r))
      (is (not (contains? (get-in r [:evidence :built-cmd-map]) "max_amount")))
      (is (not (contains? (get-in r [:evidence :built-cmd-map]) "expires_epoch"))))))

(deftest wave4-green-c12-capability-list-readthrough-test
  (testing "§C12: plan-pointer-readthrough plans /artifact/v1/list prefix hydration for capability-list GREEN"
    (let [r (w4/probe-c12-capability-list-readthrough-plan)]
      (is (true? (:ok? r)) (pr-str r))
      (is (true? (get-in r [:evidence :plan :needed?])))
      (is (= :capability-list (get-in r [:evidence :plan :kind]))))))

(deftest wave4-green-aggregate-5-of-5-test
  (testing "Aggregate Wave 4 Gate: 5/5 §C probes GREEN on bitecho Wave 4"
    (let [report (w4/run-all-wave4-probes)]
      (is (= 5 (:total report)))
      (is (= 0 (:red-count report)) (pr-str report))
      (is (= 5 (:green-count report)) (pr-str report)))))
