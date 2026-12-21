(ns bitecho.hive.devnet-scenarios-test
  "In-memory Hive verification tests for all 10 overnight devnet scenarios (`S1`–`S10`)."
  (:require [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [clojure.test :refer [deftest is testing]]))

(deftest s1-capability-publish-resolve-test
  (testing "S1: Capability publish + resolve served via BIP-034 derived datalog index"
    (let [r (ds/run-s1-capability-publish-resolve)]
      (is (:ok? r) (pr-str r)))))

(deftest s2-spend-dac-lifecycle-test
  (testing "S2: Spend DAC lifecycle (allowed op PASS, disallowed op & post-revoke FAIL closed)"
    (let [r (ds/run-s2-spend-dac-lifecycle)]
      (is (:ok? r) (pr-str r)))))

(deftest s3-directory-register-cold-lookup-test
  (testing "S3: Directory register + cold lookup & signature verification"
    (let [r (ds/run-s3-directory-register-cold-lookup)]
      (is (:ok? r) (pr-str r)))))

(deftest s4-transfers-test
  (testing "S4: Plain ECH transfer with exact balance & burn conservation"
    (let [r (ds/run-s4-transfers)]
      (is (:ok? r) (pr-str r)))))

(deftest s5-sci-puzzles-test
  (testing "S5: SCI puzzle-hash + puzzle-eval + lock-intent + settle-intent"
    (let [r (ds/run-s5-sci-puzzles)]
      (is (:ok? r) (pr-str r)))))

(deftest s6-subcircles-test
  (testing "S6 (Lock 1 #15): Child subnet isolation GREEN, unauthorized 403 GREEN, authority & anchor-DAC GREEN on Batch 2"
    (let [r (ds/run-s6-subcircles)]
      (is (true? (:ok? r)) (pr-str r))
      (is (true? (get-in r [:checks :s6/broadcast-isolation])) (pr-str r))
      (is (true? (get-in r [:checks :s6/lock1-unauthorized])) (pr-str r))
      (is (true? (get-in r [:checks :s6/lock1-authority])) (pr-str r))
      (is (true? (get-in r [:checks :s6/lock1-dac])) (pr-str r))
      (is (= :not-in-allowlist (get-in r [:evidence :stranger-acl-error])) (pr-str r)))))

(deftest s7-p2p-connections-test
  (testing "S7: Direct P2P leg + zero-burn send + drop & re-establish"
    (let [r (ds/run-s7-p2p-connections)]
      (is (:ok? r) (pr-str r)))))

(deftest s8-bip035-delta-chain-test
  (testing "S8: BIP-035 delta chain (depth 3), cold-restart, cross-node replicate, auto-compaction"
    (let [r (ds/run-s8-bip035-delta-chain)]
      (is (:ok? r) (pr-str r)))))

(deftest s9-artifact-publish-fetch-test
  (testing "S9 (#8): Artifact publish + fetch SHA-256 GREEN; commit-artifact-put-outcome burn envelope GREEN on Batch 2"
    (let [r (ds/run-s9-artifact-publish-fetch)]
      (is (true? (:ok? r)) (pr-str r))
      (is (true? (get-in r [:checks :s9/artifact-roundtrip])) (pr-str r))
      (is (true? (get-in r [:checks :s9/burn-envelope])) (pr-str r)))))

(deftest s10-broadcast-delivery-test
  (testing "S10: Broadcast delivery to all subscribers (BIP-027 no-silent-drop) + isolation"
    (let [r (ds/run-s10-broadcast-delivery)]
      (is (:ok? r) (pr-str r)))))

(deftest s15-bip057-paid-rpc-gateway-test
  (testing "S15 (BIP-057): Paid RPC service gateway — private quote gate, Mode B :datalog-query 100 ECH admission/settlement/idempotent replay, unpaid fail-closed, and browser :paid-mutation scope isolation"
    (let [r (ds/run-s15-bip057-paid-rpc-gateway)]
      (is (true? (:ok? r)) (pr-str r))
      (is (true? (get-in r [:checks :s15/private-quote-gate])) (pr-str r))
      (is (true? (get-in r [:checks :s15/unpaid-fail-closed])) (pr-str r))
      (is (true? (get-in r [:checks :s15/paid-datalog-settlement])) (pr-str r))
      (is (true? (get-in r [:checks :s15/idempotent-replay])) (pr-str r))
      (is (true? (get-in r [:checks :s15/browser-paid-mutation-isolation])) (pr-str r)))))
