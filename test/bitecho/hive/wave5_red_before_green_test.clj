(ns bitecho.hive.wave5-red-before-green-test
  "Unification IV — Wave 5 Green Gate Tests (§A #3, §B #4, §C #6, §D #9).

   Proves that all 4 Wave 5 Agent Runtime items, which reproduced 4/4 RED on
   `alpeware/hive @ 171bbf4` (pre-Wave-5), flip 4/4 GREEN once Sequencing (a)
   (#9 + #6 -> #3 -> #4) lands."
  (:require [bitecho.hive.scenarios.wave5-harness :as w5]
            [clojure.test :refer [deftest is testing]]))

(deftest wave5-green-d-isolated-fuel-executor-test
  (testing "§D #9: isolated fuel-bounded executor boundary is GREEN"
    (let [r (w5/probe-w5-d-isolated-fuel-executor)]
      (is (true? (:ok? r)) (pr-str r)))))

(deftest wave5-green-c-code-as-cid-test
  (testing "§C #6: code-as-CID per agent is GREEN"
    (let [r (w5/probe-w5-c-code-as-cid-per-agent)]
      (is (true? (:ok? r)) (pr-str r)))))

(deftest wave5-green-a-passivation-lifecycle-test
  (testing "§A #3: agent passivation lifecycle is GREEN"
    (let [r (w5/probe-w5-a-agent-passivation-lifecycle)]
      (is (true? (:ok? r)) (pr-str r)))))

(deftest wave5-green-b-declarative-manifest-test
  (testing "§B #4: declarative Hive manifest is GREEN"
    (let [r (w5/probe-w5-b-declarative-hive-manifest)]
      (is (true? (:ok? r)) (pr-str r)))))

(deftest wave5-green-aggregate-4-of-4-test
  (testing "Aggregate Wave 5 Gate: 4/4 items GREEN"
    (let [report (w5/run-all-wave5-probes)]
      (is (= 4 (:total report)))
      (is (= 0 (:red-count report)) (pr-str report))
      (is (= 4 (:green-count report)) (pr-str report)))))
