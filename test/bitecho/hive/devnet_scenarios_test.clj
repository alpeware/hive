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
  (testing "S6 (Lock 1 #15): Child subnet isolation GREEN, unauthorized 403 GREEN, authority & anchor-DAC RED on ab3d7c9"
    (let [r (ds/run-s6-subcircles)]
      (is (true? (get-in r [:checks :s6/broadcast-isolation])) (pr-str r))
      (is (true? (get-in r [:checks :s6/lock1-unauthorized])) (pr-str r))
      (is (false? (get-in r [:checks :s6/lock1-authority])) (pr-str r))
      (is (false? (get-in r [:checks :s6/lock1-dac])) (pr-str r))
      (is (= :unauthorized-pointer-path (get-in r [:evidence :authority-acl-error])) (pr-str r))
      (is (= :unauthorized-pointer-path (get-in r [:evidence :dac-acl-error])) (pr-str r)))))

(deftest s7-p2p-connections-test
  (testing "S7: Direct P2P leg + zero-burn send + drop & re-establish"
    (let [r (ds/run-s7-p2p-connections)]
      (is (:ok? r) (pr-str r)))))

(deftest s8-bip035-delta-chain-test
  (testing "S8: BIP-035 delta chain (depth 3), cold-restart, cross-node replicate, auto-compaction"
    (let [r (ds/run-s8-bip035-delta-chain)]
      (is (:ok? r) (pr-str r)))))

(deftest s9-artifact-publish-fetch-test
  (testing "S9 (#8): Artifact publish + fetch SHA-256 GREEN; commit-artifact-put-outcome burn envelope RED on ab3d7c9"
    (let [r (ds/run-s9-artifact-publish-fetch)]
      (is (true? (get-in r [:checks :s9/artifact-roundtrip])) (pr-str r))
      (is (false? (get-in r [:checks :s9/burn-envelope])) (pr-str r)))))

(deftest s10-broadcast-delivery-test
  (testing "S10: Broadcast delivery to all subscribers (BIP-027 no-silent-drop) + isolation"
    (let [r (ds/run-s10-broadcast-delivery)]
      (is (:ok? r) (pr-str r)))))
