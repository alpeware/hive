(ns bitecho.hive.executor-test
  "Unification IV Wave 5 §C #6 & §D #9 — Strict TDD generative & unit tests for
   isolated fuel-bounded executor boundary, code-as-CID verification, zero store-write
   authority, `:fuel-exhausted` fail-closed semantics, and deterministic tx trace replay."
  (:require [bitecho.core.executor :as core-exec]
            [bitecho.economy.puzzle-ops :as puzzle-ops]
            [bitecho.hive.executor :as exec]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private gen-step
  (gen/hash-map
   :op (gen/elements [:inc-counter :emit-reply :noop :write-store])
   :cost (gen/choose 1 4)))

(defspec ^{:doc "§C #6 generative invariant: compute-behavior-cid is 64-hex deterministic and verify-behavior-cid fails closed on any tampered CID."}
  prop-code-as-cid-deterministic-and-tamper-evident
  50
  (prop/for-all [prog-id (gen/elements [:agent-a :agent-b :agent-c])
                 version (gen/choose 1 5)
                 steps (gen/vector gen-step 1 6)]
                (let [p1 {:id prog-id :version version :steps steps}
                      p2 {:steps steps :version version :id prog-id}
                      p-other {:id prog-id :version (inc version) :steps steps}
                      c1 (exec/compute-behavior-cid p1)
                      c2 (exec/compute-behavior-cid p2)
                      c-other (exec/compute-behavior-cid p-other)
                      tampered (str (if (= \0 (first c1)) "1" "0") (subs c1 1))
                      v-ok (exec/verify-behavior-cid c1 p1)
                      v-bad (exec/verify-behavior-cid tampered p1)]
                  (and (string? c1)
                       (= 64 (count c1))
                       (= c1 c2)
                       (= c1 (core-exec/compute-behavior-cid p1))
                       (not= c1 c-other)
                       (:ok? v-ok)
                       (false? (:ok? v-bad))
                       (= :behavior-cid-mismatch (:failure-type v-bad))
                       (= :diagnose (get-in v-bad [:diagnose :effect]))))))

(defspec ^{:doc "§D #9 generative invariant: fuel budgets bound execution, :fuel-exhausted & :store-write-denied commit nothing and emit counted :diagnose, and successful tx traces replay bit-identically."}
  prop-fuel-bounded-executor-invariants
  60
  (prop/for-all [steps (gen/vector gen-step 1 8)
                 budget (gen/choose 0 20)]
                (let [prog {:id :prop-agent :version 1 :steps steps}
                      bcid (exec/compute-behavior-cid prog)
                      st0 {:counter 0 :replies [] :diagnostics {}}
                      res (exec/execute-bounded-turn
                           {:behavior-cid bcid
                            :program prog
                            :state st0
                            :message {:id "m-prop" :text "hello"}
                            :fuel-budget budget})
                      ;; Simulate expected outcome step-by-step
                      expected (loop [rem steps
                                      spent 0]
                                 (if (empty? rem)
                                   {:outcome :ok :spent spent}
                                   (let [{:keys [op cost]} (first rem)
                                         next-spent (+ spent cost)]
                                     (cond
                                       (> next-spent budget) {:outcome :fuel-exhausted}
                                       (= :write-store op) {:outcome :store-write-denied}
                                       :else (recur (rest rem) next-spent)))))]
                  (case (:outcome expected)
                    :ok
                    (let [replayed (exec/replay-tx-trace st0 prog (:tx-trace res))]
                      (and (true? (:ok? res))
                           (= (:spent expected) (:fuel-used res))
                           (<= (:fuel-used res) budget)
                           (true? (:ok? replayed))
                           (= (get-in res [:proposal :state]) (:state replayed))))

                    :fuel-exhausted
                    (and (false? (:ok? res))
                         (= :fuel-exhausted (:failure-type res))
                         (nil? (:proposal res))
                         (= :fuel-exhausted (get-in res [:diagnose :reason])))

                    :store-write-denied
                    (and (false? (:ok? res))
                         (= :store-write-denied (:failure-type res))
                         (nil? (:proposal res))
                         (= :store-write-denied (get-in res [:diagnose :reason])))))))

(deftest commit-executor-outcome-zero-commit-on-failure-test
  (testing "commit-executor-outcome commits proposal on ok and preserves state + counts :diagnostics on failure"
    (let [prog {:id :echo :version 1 :steps [{:op :inc-counter :cost 2} {:op :emit-reply :cost 2}]}
          bcid (exec/compute-behavior-cid prog)
          st0 {:counter 5 :replies [] :diagnostics {}}
          fail-out (exec/execute-bounded-turn {:behavior-cid bcid
                                               :program prog
                                               :state st0
                                               :message {:id "m1" :text "hi"}
                                               :fuel-budget 1})
          [st-fail diag-fail] (exec/commit-executor-outcome st0 fail-out)
          ok-out (exec/execute-bounded-turn {:behavior-cid bcid
                                             :program prog
                                             :state st0
                                             :message {:id "m2" :text "hi"}
                                             :fuel-budget 10})
          [st-ok effects-ok] (exec/commit-executor-outcome st0 ok-out)]
      ;; Failure commits nothing to :counter / :replies and counts :fuel-exhausted
      (is (= 5 (:counter st-fail)))
      (is (empty? (:replies st-fail)))
      (is (= 1 (get-in st-fail [:diagnostics :fuel-exhausted])))
      (is (= :fuel-exhausted (:reason (first diag-fail))))
      ;; Success commits proposal cleanly and returns declared :net/reply effect
      (is (= 6 (:counter st-ok)))
      (is (= 1 (count (:replies st-ok))))
      (is (= 1 (get-in st-ok [:diagnostics :executor-ok])))
      (is (= :net/reply (:effect (first effects-ok))))))

  (testing "Axiom L2: unknown step op fails closed with :unknown-step-op and nil proposal"
    (let [prog {:id :bad-op :version 1 :steps [{:op :bogus-op :cost 1}]}
          bcid (exec/compute-behavior-cid prog)
          res (exec/execute-bounded-turn {:behavior-cid bcid
                                          :program prog
                                          :state {:counter 0}
                                          :message {:id "m-bad" :text "x"}
                                          :fuel-budget 10})]
      (is (false? (:ok? res)))
      (is (= :unknown-step-op (:failure-type res)))
      (is (nil? (:proposal res))))))

(deftest wave6-a4-hive-l1-l3-alignment-and-trace-reconciliation-test
  (testing "A4-hive L1: default fuel budget aligns with bitecho.core.executor/default-fuel-budget and commit-executor-outcome-map matches bitecho map shape"
    (let [prog {:id :default-fuel :version 1 :steps [{:op :inc-counter :cost 2}]}
          bcid (exec/compute-behavior-cid prog)
          res (exec/execute-bounded-turn {:behavior-cid bcid
                                          :program prog
                                          :state {:counter 0}
                                          :message {:id "m-df" :text "ok"}})
          committed (exec/commit-executor-outcome-map {:counter 0} res)]
      (is (= puzzle-ops/default-max-steps (+ (:fuel-used res) (:fuel-remaining res))))
      (is (true? (:committed? committed)))
      (is (= 1 (get-in committed [:state :counter])))
      (is (= 1 (get-in committed [:state :diagnostics :executor-ok])))))

  (testing "A4-hive L3: replay-tx-trace rejects reordered ops against program steps and verifies :outcome-cid fail-closed"
    (let [prog {:id :ordered :version 1 :steps [{:op :inc-counter :cost 1} {:op :emit-reply :cost 1}]}
          bcid (exec/compute-behavior-cid prog)
          st0 {:counter 0 :replies [] :diagnostics {}}
          res (exec/execute-bounded-turn {:behavior-cid bcid
                                          :program prog
                                          :state st0
                                          :message {:id "m-ord" :text "hi"}
                                          :fuel-budget 10})
          good-replay (exec/replay-tx-trace st0 prog (:tx-trace res) (:outcome-cid res))
          reordered-trace (vec (reverse (:tx-trace res)))
          bad-order (exec/replay-tx-trace st0 prog reordered-trace (:outcome-cid res))
          bad-cid (exec/replay-tx-trace st0 prog (:tx-trace res) (apply str (repeat 64 "0")))]
      (is (string? (:outcome-cid res)))
      (is (= 64 (count (:outcome-cid res))))
      (is (true? (:ok? good-replay)))
      (is (true? (:trace-verified? good-replay)))
      (is (false? (:ok? bad-order)))
      (is (= :trace-op-mismatch (:failure-type bad-order)))
      (is (false? (:ok? bad-cid)))
      (is (= :trace-cid-mismatch (:failure-type bad-cid))))))
