(ns bitecho.hive.wave5-red-before-green-test
  "Unification IV — Wave 5 Red-before-Green Gate Tests (§A #3, §B #4, §C #6, §D #9).

   Proves that all 4 Wave 5 Agent Runtime items reproduce RED on the pre-Wave-5
   baseline (`alpeware/hive @ 9931e51` + `alpeware/bitecho @ 78bc719`), ready to
   flip 4/4 GREEN as Sequencing (a) lands (#9 + #6 -> #3 -> #4)."
  (:require [bitecho.hive.scenarios.wave5-harness :as w5]
            [clojure.test :refer [deftest is testing]]))

(deftest wave5-red-before-green-d-isolated-fuel-executor-test
  (testing "§D #9: isolated fuel-bounded executor boundary is RED pre-Wave-5"
    (let [r (w5/probe-w5-d-isolated-fuel-executor)]
      (is (false? (:ok? r)) (pr-str r)))))

(deftest wave5-red-before-green-c-code-as-cid-test
  (testing "§C #6: code-as-CID per agent is RED pre-Wave-5"
    (let [r (w5/probe-w5-c-code-as-cid-per-agent)]
      (is (false? (:ok? r)) (pr-str r)))))

(deftest wave5-red-before-green-a-passivation-lifecycle-test
  (testing "§A #3: agent passivation lifecycle is RED pre-Wave-5"
    (let [r (w5/probe-w5-a-agent-passivation-lifecycle)]
      (is (false? (:ok? r)) (pr-str r)))))

(deftest wave5-red-before-green-b-declarative-manifest-test
  (testing "§B #4: declarative Hive manifest is RED pre-Wave-5"
    (let [r (w5/probe-w5-b-declarative-hive-manifest)]
      (is (false? (:ok? r)) (pr-str r)))))

(deftest wave5-red-before-green-aggregate-4-of-4-test
  (testing "Aggregate Wave 5 Gate: 4/4 items RED pre-Wave-5"
    (let [report (w5/run-all-wave5-probes)]
      (is (= 4 (:total report)))
      (is (= 4 (:red-count report)) (pr-str report))
      (is (= 0 (:green-count report)) (pr-str report)))))
