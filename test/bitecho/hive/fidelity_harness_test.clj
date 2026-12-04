(ns bitecho.hive.fidelity-harness-test
  "Unification IV — Wave 1 Red-before-Green Fidelity Gate Tests.

   Proves that the upgraded Hive in-memory fidelity harness (`D-A`..`D-D`)
   reproduces ALL 5 live-devnet bugs (`F1`–`F5`) deterministically RED against
   unmodified `alpeware/bitecho @ a1d67b2`, while the 5 healthy live scenarios
   (`S5`, `S6`, `S7`, `S9`, `S10`) remain GREEN."
  (:require [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [bitecho.hive.scenarios.fidelity-harness :as fh]
            [clojure.test :refer [deftest is testing]]))

(deftest wave1-red-before-green-f1-autosync-seq-clobber-test
  (testing "F1 (Class D-D): 1-epoch lagged mempool + trigger-auto-sync! reproduces seq regression RED on a1d67b2"
    (let [r (fh/repro-f1-autosync-seq-clobber)]
      (is (false? (:ok? r)) (str "Expected F1 to reproduce RED on a1d67b2: " (pr-str r)))
      (is (= 0 (get-in r [:evidence :seq-after-autosync]))
          "apply-account-sync regresses local [:account :seq] from 2 back to 0")
      (is (seq (get-in r [:evidence :rejected-txs]))
          "Transfer #3 signed duplicate seq 1 and was rejected as replay"))))

(deftest wave1-red-before-green-f2-capability-publish-403-test
  (testing "F2 (Class D-C): real core/infra + core/subnet admission reproduces HTTP 403 RED on a1d67b2"
    (let [r (fh/repro-f2-capability-publish-403)]
      (is (false? (:ok? r)) (str "Expected F2 to reproduce RED on a1d67b2: " (pr-str r)))
      (is (= 403 (get-in r [:evidence :replication-outcome :status]))
          "Real core/subnet/reduce-subnet rejects capability blob/pointer with 403"))))

(deftest wave1-red-before-green-f3-spend-dac-cli-flags-test
  (testing "F3 (Class D-A): real cli/build-cmd-map argv entry reproduces spend-dac-issue missing-dac-id RED on a1d67b2"
    (let [r (fh/repro-f3-spend-dac-cli-flags)]
      (is (false? (:ok? r)) (str "Expected F3 to reproduce RED on a1d67b2: " (pr-str r)))
      (is (= {"cmd" "spend-dac-issue"} (get-in r [:evidence :built-cmd-map]))
          "cli/build-cmd-map drops all spend-dac-issue flags")
      (is (= "missing-dac-id" (get-in r [:evidence :response "error"]))))))

(deftest wave1-red-before-green-f4-directory-register-cold-lookup-test
  (testing "F4 (Class D-B/D-C): zero-cheat effect interpreter reproduces cold directory-entry-not-found RED on a1d67b2"
    (let [r (fh/repro-f4-directory-register-cold-lookup)]
      (is (false? (:ok? r)) (str "Expected F4 to reproduce RED on a1d67b2: " (pr-str r)))
      (is (false? (get-in r [:evidence :server-has-descriptor?])))
      (is (= "directory-entry-not-found" (get-in r [:evidence :cold-lookup-error]))))))

(deftest wave1-red-before-green-f5-storage-put-text-and-negative-space-test
  (testing "F5 (Class D-A + Negative Space): storage-put --text encrypts nil & missing payload does not fail closed on a1d67b2"
    (let [r (fh/repro-f5-storage-put-text-and-negative-space)]
      (is (false? (:ok? r)) (str "Expected F5 to reproduce RED on a1d67b2: " (pr-str r)))
      (is (nil? (get-in r [:evidence :text-get-data]))
          "--text silently encrypted nil instead of \"hello-bip035\"")
      (is (false? (get-in r [:evidence :empty-put-rejected?]))
          "Missing payload was NOT rejected fail-closed"))))

(deftest wave1-red-before-green-aggregate-5-of-5-and-healthy-5-of-5-test
  (testing "Aggregate Wave 1 Gate: 5/5 live bugs RED on a1d67b2 AND 5/5 healthy live scenarios (S5, S6, S7, S9, S10) GREEN"
    (let [report (fh/run-all-red-before-green-probes)]
      (is (= 5 (:total report)))
      (is (= 5 (:red-count report)) (pr-str report))
      (is (= 0 (:green-count report)) (pr-str report)))
    (doseq [res [(ds/run-s5-sci-puzzles)
                 (ds/run-s6-subcircles)
                 (ds/run-s7-p2p-connections)
                 (ds/run-s9-artifact-publish-fetch)
                 (ds/run-s10-broadcast-delivery)]]
      (is (:ok? res) (pr-str res)))))
