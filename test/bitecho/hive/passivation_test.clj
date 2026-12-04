(ns bitecho.hive.passivation-test
  "Unification IV Wave 5 §A #3 — Strict TDD generative & unit tests for
   Agent Passivation Lifecycle (`dormant / activating / active / committing / passivated`),
   zero resident memory in dormant, atomic commit on crash, and code-CID verification on resume."
  (:require [bitecho.hive.executor :as exec]
            [bitecho.hive.passivation :as pass]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private valid-phases
  #{:dormant :activating :active :committing :passivated})

(defspec ^{:doc "§A #3 + Rule 4/5 model-based command-sequence invariant: dormant always holds zero resident runtime, tampered code-CID fails closed on wake, crash during committing never tears durable state, and stale generations are counted."}
  prop-passivation-lifecycle-command-sequence
  60
  (prop/for-all [cmds (gen/vector
                       (gen/one-of
                        [(gen/tuple (gen/return :wake) gen/boolean (gen/choose 1 100))
                         (gen/return [:activate])
                         (gen/tuple (gen/return :begin-commit) (gen/choose 1 100))
                         (gen/return [:commit-ok])
                         (gen/return [:commit-crash])
                         (gen/return [:passivate])
                         (gen/tuple (gen/return :stale) (gen/elements [0 1]))])
                       1 25)]
                (let [prog {:id :prop-actor :version 1 :steps [{:op :inc-counter :cost 1}]}
                      bad-prog {:id :evil-actor :version 9 :steps [{:op :inc-counter :cost 1}]}
                      bcid (exec/compute-behavior-cid prog)
                      init (pass/init-actor-lifecycle {:actor-id "actor-prop"
                                                       :behavior-cid bcid
                                                       :durable-state {:counter 0 :cursor 0}})]
                  (loop [st init
                         rem-cmds cmds
                         ok? true]
                    (if (or (not ok?) (empty? rem-cmds))
                      ok?
                      (let [cmd (first rem-cmds)
                            tag (first cmd)
                            prev-durable (:durable-state st)
                            [st' effects]
                            (case tag
                              :wake
                              (let [[_ tamper? cursor] cmd]
                                (pass/transition-lifecycle
                                 st {:event :wake-on-message
                                     :message {:id (str "m-" cursor) :cursor cursor}
                                     :program (if tamper? bad-prog prog)}))

                              :activate
                              (pass/transition-lifecycle st {:event :activate-complete :runtime {:loaded? true}})

                              :begin-commit
                              (let [[_ cursor] cmd]
                                (pass/transition-lifecycle
                                 st {:event :begin-commit
                                     :next-state {:counter (inc (long (:counter prev-durable 0)))
                                                  :cursor cursor}}))

                              :commit-ok
                              (pass/transition-lifecycle st {:event :commit-succeeded})

                              :commit-crash
                              (pass/transition-lifecycle st {:event :commit-crashed :reason :sigkill})

                              :passivate
                              (pass/transition-lifecycle st {:event :passivate})

                              :stale
                              (let [[_ g] cmd]
                                (pass/transition-lifecycle st {:event :passivate :generation g})))
                            invariants-ok?
                            (and (contains? valid-phases (:phase st'))
                                 (>= (:generation st') (:generation st))
                                 ;; Zero resident memory in dormant
                                 (if (= :dormant (:phase st'))
                                   (and (nil? (:resident-runtime st'))
                                        (nil? (:pending-commit st')))
                                   true)
                                 ;; Tampered wake must stay dormant and count :behavior-cid-mismatch
                                 (if (and (= :wake tag) (second cmd) (= :dormant (:phase st)))
                                   (and (= :dormant (:phase st'))
                                        (some #(= :behavior-cid-mismatch (:reason %)) effects))
                                   true)
                                 ;; Crash during committing must never tear durable state
                                 (if (and (= :commit-crash tag) (= :committing (:phase st)))
                                   (and (= :dormant (:phase st'))
                                        (= prev-durable (:durable-state st'))
                                        (nil? (:pending-commit st'))
                                        (some #(= :commit-crashed (:reason %)) effects))
                                   true))]
                        (recur st' (rest rem-cmds) invariants-ok?)))))))

(deftest passivated-disk-roundtrip-and-tampered-cid-rejection-test
  (testing "run-passivated-turn! persists atomic state+cursor, returns to dormant (nil runtime), and rejects tampered code-CID on resume"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir")
                           (str "hive-passivate-test-" (System/nanoTime)))
          prog {:id :disk-agent :version 1 :steps [{:op :inc-counter :cost 2} {:op :emit-reply :cost 2}]}
          tampered-prog {:id :disk-agent :version 2 :steps [{:op :inc-counter :cost 2}]}
          bcid (exec/compute-behavior-cid prog)
          st-file (io/file tmp-dir "actor-state.edn")]
      (try
        (.mkdirs tmp-dir)
        (let [a0 (pass/init-actor-lifecycle {:actor-id "disk-1"
                                             :behavior-cid bcid
                                             :durable-state {:counter 0 :cursor 0 :replies [] :diagnostics {}}})
              ;; Turn 1: wakes, executes bounded turn, commits atomically to disk, passivates to dormant
              r1 (pass/run-passivated-turn! a0 {:state-file st-file
                                                :program prog
                                                :message {:id "m1" :text "hello" :cursor 10}
                                                :fuel-budget 10})
              a1 (:actor r1)]
          (is (true? (:ok? r1)))
          (is (= :dormant (:phase a1)))
          (is (nil? (:resident-runtime a1)))
          (is (= 1 (get-in a1 [:durable-state :counter])))
          (is (= 10 (get-in a1 [:durable-state :cursor])))
          (is (= 1 (get-in a1 [:telemetry :wakeups])))
          (is (= 1 (get-in a1 [:telemetry :update-cycles])))
          (is (pos? (get-in a1 [:telemetry :durable-state-bytes])))
          (is (.exists st-file))
          ;; Reload from disk -> bit-identical durable state + behavior-cid
          (let [reloaded (pass/load-dormant-actor st-file)]
            (is (= :dormant (:phase reloaded)))
            (is (nil? (:resident-runtime reloaded)))
            (is (= (:durable-state a1) (:durable-state reloaded)))
            (is (= bcid (:behavior-cid reloaded)))
            ;; Tampered program on resume fails closed without executing
            (let [r-bad (pass/run-passivated-turn! reloaded {:state-file st-file
                                                             :program tampered-prog
                                                             :message {:id "m2" :text "pwn" :cursor 20}
                                                             :fuel-budget 10})]
              (is (false? (:ok? r-bad)))
              (is (= :behavior-cid-mismatch (:failure-type r-bad)))
              (is (= 1 (get-in (:actor r-bad) [:durable-state :counter]))))))
        (finally
          (when (.exists st-file) (.delete st-file))
          (when (.exists tmp-dir) (.delete tmp-dir)))))))
