(ns bitecho.hive.fidelity-harness-test
  "Unification IV — Wave 3 Green Fidelity Regression Gate Tests.

   Proves that the upgraded Hive in-memory fidelity harness (`D-A`..`D-D`), which
   reproduced ALL 5 live-devnet bugs (`F1`–`F5`) RED on `alpeware/bitecho @ a1d67b2`,
   flips 5/5 GREEN on `alpeware/bitecho` Wave 2/3 (`dfacab1+`), while the 5 healthy
   live scenarios (`S5`, `S6`, `S7`, `S9`, `S10`) remain GREEN."
  (:require [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [bitecho.hive.scenarios.fidelity-harness :as fh]
            [clojure.test :refer [deftest is testing]]))

(deftest wave3-green-f1-autosync-seq-clobber-test
  (testing "F1 (Class D-D): 1-epoch lagged mempool + trigger-auto-sync! preserves monotonic [:account :seq] GREEN"
    (let [r (fh/repro-f1-autosync-seq-clobber)]
      (is (true? (:ok? r)) (str "Expected F1 GREEN on Wave 2/3: " (pr-str r)))
      (is (= 2 (get-in r [:evidence :seq-after-autosync]))
          "apply-verified-chain-state-snapshot preserves pending [:account :seq] = 2")
      (is (empty? (get-in r [:evidence :rejected-txs]))
          "All 3 back-to-back transfers finalize with zero replay rejections"))))

(deftest wave3-green-f2-capability-publish-admission-test
  (testing "F2 (Class D-C): real core/infra + core/subnet admission accepts capability blob/pointer HTTP 200 GREEN"
    (let [r (fh/repro-f2-capability-publish-403)]
      (is (true? (:ok? r)) (str "Expected F2 GREEN on Wave 2/3: " (pr-str r)))
      (is (= 200 (get-in r [:evidence :replication-outcome :status]))
          "Real core/subnet/reduce-subnet admits capability blob/pointer with 200"))))

(deftest wave3-green-f3-spend-dac-cli-flags-test
  (testing "F3 (Class D-A): real cli/build-cmd-map argv entry preserves spend-dac-issue flags GREEN"
    (let [r (fh/repro-f3-spend-dac-cli-flags)]
      (is (true? (:ok? r)) (str "Expected F3 GREEN on Wave 2/3: " (pr-str r)))
      (is (= "s20261204-dac-f3" (get-in r [:evidence :built-cmd-map "dac_id"]))
          "cli/build-cmd-map preserves spend-dac-issue flags")
      (is (true? (get-in r [:evidence :response "ok"]))))))

(deftest wave3-green-f4-directory-register-cold-lookup-test
  (testing "F4 (Class D-B/D-C): zero-cheat effect interpreter propagates /directory/v1/ registration for cold lookup GREEN"
    (let [r (fh/repro-f4-directory-register-cold-lookup)]
      (is (true? (:ok? r)) (str "Expected F4 GREEN on Wave 2/3: " (pr-str r)))
      (is (true? (get-in r [:evidence :server-has-descriptor?])))
      (is (nil? (get-in r [:evidence :cold-lookup-error]))))))

(deftest wave3-green-f5-storage-put-text-and-negative-space-test
  (testing "F5 (Class D-A + Negative Space): storage-put --text roundtrips payload & missing payload fails closed GREEN"
    (let [r (fh/repro-f5-storage-put-text-and-negative-space)]
      (is (true? (:ok? r)) (str "Expected F5 GREEN on Wave 2/3: " (pr-str r)))
      (is (= "hello-bip035" (get-in r [:evidence :text-get-data]))
          "--text roundtrips exact payload \"hello-bip035\"")
      (is (true? (get-in r [:evidence :empty-put-rejected?]))
          "Missing payload fails closed (ok: false)"))))

(deftest wave3-green-aggregate-5-of-5-and-healthy-5-of-5-test
  (testing "Aggregate Wave 3 Gate: 5/5 live bugs GREEN on Wave 2/3 AND 5/5 healthy live scenarios (S5, S6, S7, S9, S10) GREEN"
    (let [report (fh/run-all-red-before-green-probes)]
      (is (= 5 (:total report)))
      (is (= 0 (:red-count report)) (pr-str report))
      (is (= 5 (:green-count report)) (pr-str report)))
    (doseq [res [(ds/run-s5-sci-puzzles)
                 (ds/run-s6-subcircles)
                 (ds/run-s7-p2p-connections)
                 (ds/run-s9-artifact-publish-fetch)
                 (ds/run-s10-broadcast-delivery)]]
      (is (:ok? res) (pr-str res)))))
