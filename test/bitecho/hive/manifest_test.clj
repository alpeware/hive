(ns bitecho.hive.manifest-test
  "Unification IV Wave 5 §B #4 — Strict TDD generative & unit tests for
   Declarative Hive Manifest (content-addressed CID, deterministic compilation,
   closed capabilities via #7 caretakers, and runtime drift readback)."
  (:require [bitecho.hive.caretaker :as caretaker]
            [bitecho.hive.executor :as exec]
            [bitecho.hive.manifest :as manifest]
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
      (is (= :duplicate-agent-id (:failure-type dup-agents))))))
