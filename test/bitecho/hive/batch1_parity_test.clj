(ns bitecho.hive.batch1-parity-test
  "Batch 1 Hive In-Memory Parity RED Suite Tests (Matrix v2 CID bf2ac92b... + Locks 1-3).
   Strict TDD (AGENTS.md Rule 1): generative `clojure.test.check` invariants +
   deterministic dual-substrate parity tests for S1 (Lock 2), S6 (Lock 1),
   S9 (#8 burn anomaly), S11 (#20 DAC gate), S12 (#17 exploratory greeter),
   and the two-way `:expected-red` parity gate in `path_coverage`."
  (:require [bitecho.hive.path-coverage :as pc]
            [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

;; =============================================================================
;; Generative Invariants (AGENTS.md Rule 1)
;; =============================================================================

(defspec ^{:doc "Verifies two-way :expected-red parity gate fails in both directions and emits counted :diagnose records."}
  prop-two-way-expected-red-gate-strict 60
  (prop/for-all [check-keys (gen/not-empty (gen/set (gen/elements [:s6/lock1-authority
                                                                   :s6/lock1-dac
                                                                   :s6/lock1-unauthorized
                                                                   :s9/burn-envelope
                                                                   :s1/unsubscribed-view
                                                                   :s11/inline-dac])))
                 pass-flags (gen/vector gen/boolean 6)
                 expected-red (gen/set (gen/elements [:s6/lock1-authority
                                                      :s6/lock1-dac
                                                      :s9/burn-envelope
                                                      :s11/inline-dac]))]
                (let [checks (zipmap (sort check-keys) pass-flags)
                      scenarios [{:scenario :S-test :exploratory? false :checks checks}
                     ;; Exploratory scenario must be excluded from parity count
                                 {:scenario :S-exp :exploratory? true :checks {:exp/fail false}}]
                      res (pc/evaluate-parity-gate scenarios expected-red)
                      observed-red (set (keep (fn [[k v]] (when (false? v) k)) checks))
                      relevant-exp (set (filter #(contains? checks %) expected-red))
                      unex-green (set (filter #(true? (get checks %)) relevant-exp))
                      unex-red (set (remove relevant-exp observed-red))
                      expected-ok? (and (empty? unex-green)
                                        (empty? unex-red)
                                        (= relevant-exp expected-red))]
                  (and (= expected-ok? (:ok? res))
                       (= observed-red (:observed-red res))
                       (= unex-green (:unexpected-green res))
                       (= unex-red (:unexpected-red res))
                       (not (contains? (:observed-red res) :exp/fail))
                       (= (+ (count unex-green)
                             (count unex-red)
                             (count (remove #(contains? checks %) expected-red)))
                          (count (:diagnostics res)))
                       (every? #(= :diagnose (:effect %)) (:diagnostics res))))))

(defspec ^{:doc "Verifies subscription-filtered envelope delivery never drops silently and counts stale-generation callbacks."}
  prop-subscribe-filter-zero-silent-drops 50
  (prop/for-all [cmds (gen/vector
                       (gen/one-of
                        [(gen/tuple (gen/return :deliver)
                                    (gen/elements ["bitecho.org/welcome-01" "bitecho.org/lab-01" "global"]))
                         (gen/tuple (gen/return :subscribe)
                                    (gen/elements ["bitecho.org/welcome-01" "bitecho.org/lab-01"]))
                         (gen/tuple (gen/return :unsubscribe)
                                    (gen/elements ["bitecho.org/welcome-01" "bitecho.org/lab-01"]))
                         (gen/tuple (gen/return :stale-callback)
                                    (gen/choose 0 5))])
                       1 25)]
                (let [init {:subscribed #{"global"}
                            :generation 1
                            :delivered 0
                            :dropped 0
                            :stale-ignored 0
                            :diagnostics []}
                      final (reduce (fn [st [op arg]]
                                      (case op
                                        :subscribe
                                        (-> st
                                            (update :subscribed conj arg)
                                            (update :generation inc))

                                        :unsubscribe
                                        (-> st
                                            (update :subscribed disj arg)
                                            (update :generation inc))

                                        :stale-callback
                                        (if (< arg (:generation st))
                                          (-> st
                                              (update :stale-ignored inc)
                                              (update :diagnostics conj {:effect :diagnose
                                                                         :reason :stale-generation-callback
                                                                         :event-gen arg
                                                                         :current-gen (:generation st)}))
                                          st)

                                        :deliver
                                        (let [res (ds/filter-envelopes-by-subscription
                                                   (:subscribed st)
                                                   [{:subnet-id arg :payload :msg}])]
                                          (-> st
                                              (update :delivered + (count (:delivered res)))
                                              (update :dropped + (:dropped res))
                                              (update :diagnostics into (:diagnostics res))))))
                                    init
                                    cmds)
                      not-sub-diags (filter #(= :not-subscribed (:reason %)) (:diagnostics final))
                      stale-diags (filter #(= :stale-generation-callback (:reason %)) (:diagnostics final))]
                  (and (= (:dropped final) (count not-sub-diags))
                       (= (:stale-ignored final) (count stale-diags))
                       (every? #(= :diagnose (:effect %)) (:diagnostics final))))))

;; =============================================================================
;; Deterministic Batch 1 Parity Tests
;; =============================================================================

(deftest batch1-f1-live-measurement-artifact-exists-test
  (testing "Batch 1 F-1 live measurement EDN exists and records no #20 divergence"
    (let [f (io/file "docs/notes/batch1-f1.edn")]
      (is (.isFile f) "docs/notes/batch1-f1.edn must exist (batch1-r3.md precondition)")
      (let [m (edn/read-string (slurp f))]
        (is (= :batch1-f1-inline-dac (:measurement/id m)))
        (is (false? (:divergence? m)))
        (is (= 3 (count (:cases m))))))))

(deftest s1-lock2-subscribe-only-parity-test
  (testing "S1 (Lock 2): unsubscribed node sees 0 capabilities with counted :not-subscribed drops, then resolves after subscribe"
    (let [res (ds/run-s1-capability-publish-resolve)]
      (is (true? (:ok? res)))
      (is (true? (get-in res [:checks :s1/subscribed-resolve])))
      (is (true? (get-in res [:checks :s1/unsubscribed-hidden])))
      (is (true? (get-in res [:checks :s1/post-subscribe-resolve])))
      (is (pos? (get-in res [:evidence :unsubscribed-dropped])))
      (is (= (get-in res [:evidence :unsubscribed-dropped])
             (count (filter #(= :not-subscribed (:reason %))
                            (get-in res [:evidence :unsubscribed-diagnostics]))))))))

(deftest s6-lock1-anchor-acl-parity-red-test
  (testing "S6 (Lock 1 #15): real infra/default-infra-policy rejects unauthorized 403 (GREEN) and reproduces authority + anchor-DAC RED on ab3d7c9"
    (let [res (ds/run-s6-subcircles)]
      (is (true? (get-in res [:checks :s6/broadcast-isolation])))
      (is (true? (get-in res [:checks :s6/lock1-unauthorized])) "Unauthorized third party MUST fail closed (403)")
      (is (false? (get-in res [:checks :s6/lock1-authority])) "Parent authority anchor publish MUST reproduce RED on ab3d7c9")
      (is (false? (get-in res [:checks :s6/lock1-dac])) "Parent-issued anchor-DAC publish MUST reproduce RED on ab3d7c9")
      (is (= :unauthorized-pointer-path (get-in res [:evidence :stranger-acl-error]))
          "M1: stranger rejection must come from ACL, not malformed pointer")
      (is (= :unauthorized-pointer-path (get-in res [:evidence :authority-acl-error]))
          "M1: authority RED must pin :unauthorized-pointer-path")
      (is (= :unauthorized-pointer-path (get-in res [:evidence :dac-acl-error]))
          "M1: anchor-DAC RED must pin :unauthorized-pointer-path"))))

(deftest s9-artifact-put-burn-anomaly-red-test
  (testing "S9 (#8): commit-artifact-put-outcome deducts burn locally with 0 net-envelopes -> reproduces RED on ab3d7c9"
    (let [res (ds/run-s9-artifact-publish-fetch)]
      (is (true? (get-in res [:checks :s9/artifact-roundtrip])))
      (is (false? (get-in res [:checks :s9/burn-envelope]))
          "artifact-put with burn > 0 emits 0 debit envelopes on ab3d7c9 (must reproduce RED)"))))

(deftest s11-anchoring-dac-access-gate-test
  (testing "S11 (#20): uses real bitecho.light-node.cli/build-cmd-map and verifies attach, revoke, --dac-file, inline --dac, and malformed"
    (let [res (ds/run-s11-anchoring-dac-access-gate)]
      (is (true? (:ok? res)))
      (is (true? (get-in res [:checks :s11/attach-revoke])))
      (is (true? (get-in res [:checks :s11/dac-file-wrong-schema])))
      (is (true? (get-in res [:checks :s11/inline-dac-wrong-schema])))
      (is (true? (get-in res [:checks :s11/malformed-dac]))))))

(deftest s12-welcome-greeter-exploratory-test
  (testing "S12 (#17): exploratory welcome-01 greeter + 0-ECH newcomer onboarding passes and is flagged :exploratory? true"
    (let [res (ds/run-s12-welcome-greeter-onboarding)]
      (is (true? (:ok? res)))
      (is (true? (:exploratory? res))))))

(deftest batch1-two-way-expected-red-parity-gate-test
  (testing "Batch 1 parity gate matches exact expected-red set #{:s6/lock1-authority :s6/lock1-dac :s9/burn-envelope} with 0 mismatches"
    (let [all-res (ds/run-all-devnet-scenarios)
          gate (pc/evaluate-parity-gate (:scenarios all-res) pc/expected-red-checks)]
      (is (= #{:s6/lock1-authority :s6/lock1-dac :s9/burn-envelope}
             pc/expected-red-checks))
      (is (true? (:ok? gate)) (str "Parity gate mismatches: " (pr-str gate)))
      (is (empty? (:unexpected-green gate)))
      (is (empty? (:unexpected-red gate)))
      (is (empty? (:diagnostics gate))))))
