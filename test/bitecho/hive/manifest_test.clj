(ns bitecho.hive.manifest-test
  "Unification IV Wave 5 §B #4 — Strict TDD generative & unit tests for
   Declarative Hive Manifest (content-addressed CID, deterministic compilation,
   closed capabilities via #7 caretakers, and runtime drift readback)."
  (:require [bitecho.hive.caretaker :as caretaker]
            [bitecho.hive.executor :as exec]
            [bitecho.hive.manifest :as manifest]
            [bitecho.hive.passivation :as passivation]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private gen-agent-spec
  (gen/fmap
   (fn [[aid verbs subs max-calls]]
     (let [prog {:id (keyword aid) :version 1 :steps [{:op :inc-counter :cost 1}]}]
       {:agent-id aid
        :behavior-cid (exec/compute-behavior-cid prog)
        :subscriptions (vec (distinct subs))
        :capabilities {:allowed-verbs (vec (distinct verbs))
                       :allowed-subnets (vec (distinct subs))
                       :max-calls max-calls}}))
   (gen/tuple
    (gen/elements ["agent-a" "agent-b" "agent-c"])
    (gen/vector (gen/elements ["status" "broadcast" "send"]) 1 3)
    (gen/vector (gen/elements ["bitecho.org/lab-01" "hive/poc"]) 1 2)
    (gen/choose 1 10))))

(defspec ^{:doc "§B #4 generative invariant: manifest CID and compilation are deterministic, undeclared capabilities fail closed via #7 caretakers, and freshly compiled graphs have zero drift."}
  prop-manifest-cid-and-compilation-deterministic
  50
  (prop/for-all [specs (gen/vector gen-agent-spec 1 3)]
                (let [dedup-specs (vec (vals (into {} (map (fn [s] [(:agent-id s) s]) specs))))
                      m {:schema-version "hive.manifest/v1"
                         :swarm-id "prop-swarm"
                         :agents dedup-specs}
                      c1 (manifest/compute-manifest-cid m)
                      c2 (manifest/compute-manifest-cid (assoc m :agents (vec (reverse dedup-specs))))
                      comp1 (manifest/compile-manifest m)
                      comp2 (manifest/compile-manifest m)
                      diff (manifest/diff-running-vs-manifest m comp1)
                      ;; Undeclared verb ("transfer") must fail closed on every compiled agent's caretaker
                      all-transfer-denied?
                      (every? (fn [[_ a]]
                                (let [[_ res _] (caretaker/authorize-caretaker-call
                                                 (:caretaker-state a)
                                                 {"cmd" "transfer" "amount" 10}
                                                 100)]
                                  (and (false? (:allow? res))
                                       (= :capability-denied (get-in res [:response :failure_type])))))
                              (:agents comp1))]
                  (and (string? c1)
                       (= 64 (count c1))
                       (= c1 c2)
                       (:ok? comp1)
                       (= (:agents comp1) (:agents comp2))
                       (empty? (:drifts diff))
                       all-transfer-denied?))))

(deftest manifest-drift-detection-and-negative-space-validation-test
  (testing "diff-running-vs-manifest detects subscription, behavior-cid, capability, and missing-agent drift"
    (let [prog {:id :lab-agent :version 1 :steps [{:op :inc-counter :cost 1}]}
          bcid (exec/compute-behavior-cid prog)
          m {:schema-version "hive.manifest/v1"
             :swarm-id "lab-01"
             :agents [{:agent-id "vec-1"
                       :behavior-cid bcid
                       :subscriptions ["bitecho.org/lab-01"]
                       :capabilities {:allowed-verbs ["status" "broadcast"]
                                      :allowed-subnets ["bitecho.org/lab-01"]
                                      :max-calls 5}}]}
          compiled (manifest/compile-manifest m)
          drifted-sub (assoc-in compiled [:agents "vec-1" :subscriptions] #{"global"})
          drifted-cid (assoc-in compiled [:agents "vec-1" :actor :behavior-cid]
                                "0000000000000000000000000000000000000000000000000000000000000000")
          drifted-cap (assoc-in compiled [:agents "vec-1" :caretaker-state :allowed-verbs] #{"status" "transfer"})]
      (is (empty? (:drifts (manifest/diff-running-vs-manifest m compiled))))
      (is (= :subscriptions-drift (:kind (first (:drifts (manifest/diff-running-vs-manifest m drifted-sub))))))
      (is (= :behavior-cid-drift (:kind (first (:drifts (manifest/diff-running-vs-manifest m drifted-cid))))))
      (is (= :capabilities-drift (:kind (first (:drifts (manifest/diff-running-vs-manifest m drifted-cap))))))))

  (testing "compile-manifest fails closed on invalid schema-version or duplicate agent-id"
    (let [bad-schema (manifest/compile-manifest {:schema-version "wrong/v0" :swarm-id "s" :agents []})
          dup-agents (manifest/compile-manifest {:schema-version "hive.manifest/v1"
                                                 :swarm-id "s"
                                                 :agents [{:agent-id "a1" :behavior-cid (apply str (repeat 64 "a"))}
                                                          {:agent-id "a1" :behavior-cid (apply str (repeat 64 "b"))}]})]
      (is (false? (:ok? bad-schema)))
      (is (= :invalid-manifest-schema (:failure-type bad-schema)))
      (is (false? (:ok? dup-agents)))
      (is (= :duplicate-agent-id (:failure-type dup-agents))))
    (let [blank-id (manifest/compile-manifest {:schema-version "hive.manifest/v1"
                                               :swarm-id "s"
                                               :agents [{:agent-id "  " :behavior-cid (apply str (repeat 64 "a"))}]})]
      (is (false? (:ok? blank-id)))
      (is (= :invalid-agent-id (:failure-type blank-id)))))

  (testing "Axiom M3 + L4: compiled lab-01 manifest matches hand-built setup by state equality, denies undeclared subnet, and detects :max-calls drift"
    (let [prog {:id :lab-01-mealy :version 1 :steps [{:op :inc-counter :cost 1} {:op :emit-reply :cost 1}]}
          bcid (exec/compute-behavior-cid prog)
          lab-manifest {:schema-version "hive.manifest/v1"
                        :swarm-id "bitecho.org/lab-01"
                        :agents [{:agent-id "vector-mealy-1"
                                  :behavior-cid bcid
                                  :subscriptions ["bitecho.org/lab-01"]
                                  :capabilities {:allowed-verbs ["status" "broadcast" "send"]
                                                 :allowed-subnets ["bitecho.org/lab-01"]
                                                 :max-calls 20}}]}
          compiled (manifest/compile-manifest lab-manifest)
          hand-built {"vector-mealy-1"
                      {:agent-id "vector-mealy-1"
                       :behavior-cid bcid
                       :subscriptions #{"bitecho.org/lab-01"}
                       :actor (passivation/init-actor-lifecycle
                               {:actor-id "vector-mealy-1"
                                :behavior-cid bcid
                                :durable-state {:cursor 0}})
                       :caretaker-state (caretaker/make-caretaker-state
                                         {:caretaker-id "bitecho.org/lab-01/vector-mealy-1"
                                          :allowed-verbs #{"status" "broadcast" "send"}
                                          :allowed-subnets #{"bitecho.org/lab-01"}
                                          :max-calls 20})}}
          ct (get-in compiled [:agents "vector-mealy-1" :caretaker-state])
          [_ sub-denied _] (caretaker/authorize-caretaker-call
                            ct {"cmd" "broadcast" "subnet_id" "global" "message" "leak"} 100)
          drifted-budget (assoc-in compiled [:agents "vector-mealy-1" :caretaker-state :max-calls] 999)]
      ;; M3: exact state equality between manifest-compiled and hand-built lab-01 graph
      (is (= hand-built (:agents compiled)))
      ;; L4: undeclared subnet fails closed
      (is (false? (:allow? sub-denied)))
      (is (= "subnet-not-allowed" (get-in sub-denied [:response :error])))
      ;; L4: :max-calls drift detected
      (is (= :capabilities-drift (:kind (first (:drifts (manifest/diff-running-vs-manifest lab-manifest drifted-budget)))))))))

(deftest wave6-a4-hive-l2-max-calls-validation-test
  (testing "A4-hive L2: validate-manifest rejects negative or non-integer :max-calls and non-positive :expires-ms fail-closed"
    (let [bcid (apply str (repeat 64 "a"))
          base (fn [caps]
                 {:schema-version "hive.manifest/v1"
                  :swarm-id "s1"
                  :agents [{:agent-id "a1" :behavior-cid bcid :capabilities caps}]})
          r-neg (manifest/compile-manifest (base {:allowed-verbs ["status"] :max-calls -1}))
          r-str (manifest/compile-manifest (base {:allowed-verbs ["status"] :max-calls "5"}))
          r-zero (manifest/compile-manifest (base {:allowed-verbs ["status"] :max-calls 0}))
          r-bad-exp (manifest/compile-manifest (base {:allowed-verbs ["status"] :expires-ms 0}))]
      (is (false? (:ok? r-neg)))
      (is (= :invalid-max-calls (:failure-type r-neg)))
      (is (false? (:ok? r-str)))
      (is (= :invalid-max-calls (:failure-type r-str)))
      (is (true? (:ok? r-zero)))
      (is (false? (:ok? r-bad-exp)))
      (is (= :invalid-expires-ms (:failure-type r-bad-exp))))))
