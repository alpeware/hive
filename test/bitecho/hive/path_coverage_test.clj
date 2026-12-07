(ns bitecho.hive.path-coverage-test
  "Testnet Path Coverage (Brief CID de4fc3f8...) — Strict TDD generative & unit tests for:
   1. Canonical brainstorm path inventory (14 families, 24 concrete user/agent paths),
   2. Dual-substrate scenario trace builder (`:in-memory` + `:live`),
   3. BIP-034 derived `clj-datalog` AVET How-To index queryable by capability, verb, and family."
  (:require [bitecho.hive.path-coverage :as pc]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest brainstorm-inventory-and-coverage-matrix-skeleton-test
  (testing "Testnet path inventory covers all 14 verb families (9 seed + 5 Lumen extended) and builds a deterministic coverage matrix skeleton"
    (let [inv (pc/all-testnet-paths)
          families (set (map :path/family inv))
          matrix (pc/build-coverage-matrix inv {})]
      (is (>= (count inv) 24))
      (is (every? families [:identity-status :messaging :artifacts-storage :capabilities
                            :economy :directory :governance :subnets-circles :onboarding
                            :bounties :rendezvous-homeset :anchoring-dac :portability-rolodex
                            :vault-control]))
      (is (= (count inv) (count (:rows matrix))))
      (is (every? #(and (keyword? (:path/id %))
                        (seq (:path/capabilities %))
                        (seq (:path/verbs %)))
                  inv)))))

(deftest prop-derived-datalog-howto-index-queryable-by-capability-and-verb-test
  (testing "Rule 1 + BIP-034: every indexed how-to artifact is deterministically queryable via derived clj-datalog AVET by capability, verb, and family"
    (let [gen-entry (gen/let [idx (gen/choose 1 50)
                              fam (gen/elements [:economy :capabilities :onboarding :messaging :artifacts-storage :directory])
                              cap (gen/elements [:spend-dac-issue :capability-publish :invite-claim :artifact-put :puzzle-eval :directory-register])
                              verb (gen/elements ["spend-dac-issue" "capability-publish" "release-intent" "artifact-put" "puzzle-eval" "directory-register"])
                              sub (gen/elements [:in-memory :live])]
                      {:howto/id (keyword (str "howto-" idx))
                       :howto/path-id (keyword (str "path-" idx))
                       :howto/family fam
                       :howto/capabilities #{cap}
                       :howto/verbs #{verb}
                       :howto/substrates #{sub}
                       :howto/howto-cid (format "%064x" idx)
                       :howto/trace-cid (format "%064x" (+ 1000 idx))
                       :howto/title (str "How-To #" idx)})
          res (tc/quick-check
               35
               (prop/for-all [entries (gen/vector gen-entry 1 12)]
                             (let [deduped (vals (into {} (map (juxt :howto/id identity) entries)))
                                   idx (pc/build-howto-datalog-index deduped)]
                               (every?
                                (fn [e]
                                  (let [cap (first (:howto/capabilities e))
                                        verb (first (:howto/verbs e))
                                        by-cap (set (map :howto/id (pc/query-howtos idx {:capability cap})))
                                        by-verb (set (map :howto/id (pc/query-howtos idx {:verb verb})))
                                        by-fam (set (map :howto/id (pc/query-howtos idx {:family (:howto/family e)})))]
                                    (and (contains? by-cap (:howto/id e))
                                         (contains? by-verb (:howto/id e))
                                         (contains? by-fam (:howto/id e)))))
                                deduped))))]
      (is (:pass? res) (pr-str res)))))

(deftest dual-substrate-trace-and-live-query-verification-test
  (testing "Dual-substrate runner captures canonical in-memory traces (S1..S10) and derived datalog index answers 'show me how to do X' with how-to CID + trace CID"
    (let [s1-trace (pc/capture-in-memory-trace :path/capability-publish-resolve)
          s2-trace (pc/capture-in-memory-trace :path/spend-dac-lifecycle)
          sample-howtos [{:howto/id :howto/welcome-onboarding
                          :howto/path-id :path/onboarding-welcome-invite
                          :howto/family :onboarding
                          :howto/capabilities #{:invite-claim :broadcast-coord :capability-publish}
                          :howto/verbs #{"serve" "release-intent" "broadcast" "directory-register" "artifact-put" "capability-publish"}
                          :howto/substrates #{:live}
                          :howto/howto-cid "1111111111111111111111111111111111111111111111111111111111111111"
                          :howto/trace-cid "a95f273d3bb58f3b2df44c5c7880216035fab6dca179ed67d848670aa94515bf"
                          :howto/title "How to Join bitecho.org/welcome-01 & Claim Your Starter Invite"}
                         {:howto/id :howto/capability-publish
                          :howto/path-id :path/capability-publish-resolve
                          :howto/family :capabilities
                          :howto/capabilities #{:capability-publish :capability-resolve}
                          :howto/verbs #{"capability-publish" "capability-resolve"}
                          :howto/substrates #{:in-memory :live}
                          :howto/howto-cid "2222222222222222222222222222222222222222222222222222222222222222"
                          :howto/trace-cid (:trace/cid s1-trace)
                          :howto/title "How to Publish & Resolve a Capability"}]
          idx (pc/build-howto-datalog-index sample-howtos)
          res-cap (pc/query-howtos idx {:capability :invite-claim})
          res-verb (pc/query-howtos idx {:verb "capability-publish"})]
      (is (true? (:ok? s1-trace)) (pr-str s1-trace))
      (is (= 64 (count (:trace/cid s1-trace))))
      (is (true? (:ok? s2-trace)) (pr-str s2-trace))
      (is (= [:howto/welcome-onboarding] (mapv :howto/id res-cap)))
      (is (= "a95f273d3bb58f3b2df44c5c7880216035fab6dca179ed67d848670aa94515bf"
             (:howto/trace-cid (first res-cap))))
      (is (= #{:howto/welcome-onboarding :howto/capability-publish}
             (set (map :howto/id res-verb)))))))
