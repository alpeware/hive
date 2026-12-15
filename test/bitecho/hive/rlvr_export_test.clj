(ns bitecho.hive.rlvr-export-test
  "Strict-TDD (Rules 1, 2, 5) unit & `test.check` generative tests for:
   1. `bitecho.hive.bindings/make-einsum-port` multi-turn DeviceArena persistence + auto-reinit.
   2. `bitecho.hive.showcase.rlvr-export` pure `trace-v3 -> RLVR/SFT JSONL` dataset packager."
  (:require [bitecho.hive.bindings :as bindings]
            [bitecho.hive.bounty-market :as bm]
            [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [bitecho.hive.showcase.rlvr-export :as rlvr]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.intelligence.port :as intel-port]
            [mealy.meta.harness :as meta-harness]))

(deftest test-make-einsum-port-multi-turn-arena-reinit
  (testing "make-einsum-port reuses persistent session across turns and auto-reinits on closed DeviceArena with counted :diagnose"
    (let [init-calls (atom 0)
          close-calls (atom 0)
          gen-calls (atom 0)
          port (bindings/make-einsum-port
                {:model "/tmp/fake-gemma4"
                 :einsum-backend :uop-intel
                 :precision :int4
                 :init-fn (fn [opts]
                            (let [n (swap! init-calls inc)]
                              {:session-id n :max-seq-len (:max-seq-len opts)}))
                 :close-fn (fn [_sess] (swap! close-calls inc))
                 :gen-fn (fn [sess prompt]
                           (let [c (swap! gen-calls inc)]
                             (if (and (= c 2) (= 1 (:session-id sess)))
                               (throw (ex-info "Cannot track buffer in closed DeviceArena" {}))
                               {:text (str "reply-" c ":" prompt)
                                :prompt-tokens 42
                                :new-tokens 12
                                :decode-tok-s 18.5})))})]
      (intel-port/start-session! port {})
      (let [r1 (intel-port/generate! port {:prompt "turn-1"})
            r2 (intel-port/generate! port {:prompt "turn-2"})
            r3 (intel-port/generate! port {:prompt "turn-3"})]
        (is (= "reply-1:turn-1" (:text r1)))
        (is (= 42 (:prompt-tokens r1)))
        (is (= 12 (:new-tokens r1)))
        (is (= :real (:token-accounting r1)))
        (is (= 0 (:arena-reinits r1)))
        ;; Turn 2 hit closed DeviceArena -> auto-reinit once & succeed with counted :diagnose
        (is (= "reply-3:turn-2" (:text r2)))
        (is (= 1 (:arena-reinits r2)))
        (is (= :einsum-arena-reinitialized (get-in r2 [:diagnostics 0 :reason])))
        ;; Turn 3 reuses the fresh session without another reinit
        (is (= "reply-4:turn-3" (:text r3)))
        (is (= 2 @init-calls))
        (is (= 1 @close-calls)))
      (intel-port/stop-session! port)
      (is (= 2 @close-calls)))))

(defn- make-signed-cell
  [{:keys [seed pass? prompt tool-args total-ech ms-passed ms-total fail-cat]}]
  (let [node (ds/make-in-memory-node :agent {:seed seed :balance 1000 :epoch 100})
        time-cfg {:genesis-ts-ms 1797000000000 :epoch-duration-ms 10000}
        cap-ts (bm/epoch->ms 100 time-cfg)
        now-ms (bm/epoch->ms 102 time-cfg)
        db (:db (bm/transact-capability
                 (bm/init-capability-db)
                 {:cap/id "traces-1"
                  :cap/cid (apply str (repeat 64 "a"))
                  :agent/id "agent-rlvr"
                  :agent/pubkey (:pubkey node)
                  :cap/kind :capability/traces
                  :cap/scope :subnet-only
                  :cap/epoch 100
                  :cap/timestamp-ms cap-ts}))
        cfg {:scenario-id "rlvr-test-scen"
             :harness :omp
             :model "test-model"
             :initial-prompt prompt
             :workspace-path "/workspace"
             :max-steps 1
             :fix-point-predicate (constantly true)}
        t0 (meta-harness/init-trace-session
            {:agent-id "agent-rlvr" :capabilities #{{:id :capability/traces :scope :subnet-only}}}
            cfg)
        t1 (meta-harness/record-trace-event t0 {:kind :thinking :ts-ms now-ms :payload {:reasoning-tokens 42}})
        t2 (meta-harness/record-trace-event t1 {:kind :tool-call :ts-ms (+ now-ms 1) :payload {:tool "bash" :args tool-args}})
        t3 (meta-harness/record-trace-event t2 {:kind :tool-result :ts-ms (+ now-ms 2) :payload {:tool "bash" :exit-code 0 :output-sha256 (apply str (repeat 64 "b"))}})
        t4 (meta-harness/record-trace-event t3 {:kind :output :ts-ms (+ now-ms 3) :payload {:text "{\"ok\": true}"}})
        sess (meta-harness/finalize-trace-session t4 :passed {:ok true})
        tr-res (bm/build-trace-record-v3
                db
                {:bounty-id (str "b-" seed)
                 :scenario-id "rlvr-test-scen"
                 :actor-id "agent-rlvr"
                 :actor-pubkey (:pubkey node)
                 :trace-scope :subnet-only
                 :harness "omp"
                 :model "test-model"
                 :prompt prompt
                 :thinking-tokens 42
                 :tool-calls [{:seq 1 :tool "bash" :args tool-args :exit-code 0}]
                 :events (:events sess)
                 :deliverable-cid (:head-hash sess)
                 :private-key (:privkey node)
                 :timestamp-ms now-ms
                 :time-config time-cfg})]
    {:cell-id (str "cell-" seed)
     :track :track-c
     :harness :omp
     :model "test-model"
     :tier :local
     :ok? pass?
     :milestones-passed ms-passed
     :milestones-total ms-total
     :total-ech total-ech
     :wall-ms 5000
     :failure-category fail-cat
     :trace-v3 (:trace tr-res)}))

(deftest prop-rlvr-export-crypto-privacy-and-reward-invariants
  (let [res (tc/quick-check
             30
             (prop/for-all [pass? gen/boolean
                            ms (gen/choose 0 6)
                            ech (gen/choose 1 500)
                            leak-secret? gen/boolean
                            tamper-sig? gen/boolean]
                           (let [args (if leak-secret?
                                        "curl -H 'Authorization: Bearer sk-or-v1-supersecretkey123456'"
                                        "sha256sum config/sample.edn")
                                 base-cell (make-signed-cell {:seed (str "s-" pass? "-" ms "-" ech)
                                                              :pass? pass?
                                                              :prompt "Audit workspace"
                                                              :tool-args args
                                                              :total-ech (double ech)
                                                              :ms-passed ms
                                                              :ms-total 6
                                                              :fail-cat (when-not pass? :wrong-answer)})
                                 cell (if tamper-sig?
                                        (assoc-in base-cell [:trace-v3 :trace/sig] (apply str (repeat 128 "0")))
                                        base-cell)
                                 ds1 (rlvr/build-rlvr-dataset [cell])
                                 ds2 (rlvr/build-rlvr-dataset [cell])]
                             (and (= (:dataset-sha256 ds1) (:dataset-sha256 ds2))
                                  (cond
                                    leak-secret?
                                    (and (= 0 (:total-exported ds1))
                                         (= 1 (:rejected ds1))
                                         (= :secret-leak-in-trace (get-in ds1 [:diagnostics 0 :reason])))

                                    tamper-sig?
                                    (and (= 0 (:total-exported ds1))
                                         (= 1 (:rejected ds1))
                                         (= :trace-signature-invalid (get-in ds1 [:diagnostics 0 :reason])))

                                    :else
                                    (let [rec (first (:records ds1))
                                          line (first (:jsonl-lines ds1))]
                                      (and (= 1 (:total-exported ds1))
                                           (= 0 (:rejected ds1))
                                           (not (rlvr/contains-secret? line))
                                           (= (if pass? :positive :hard-negative) (:split rec))
                                           (if pass?
                                             (> (get-in rec [:reward :scalar-reward]) 0.5)
                                             (<= (get-in rec [:reward :scalar-reward]) 0.25))
                                           (str/includes? line "\"bitecho.rlvr-trajectory/v1\""))))))))]
    (is (true? (:pass? res)) (pr-str res))))

(deftest test-rlvr-autonomous-policy-violation-zeroes-reward
  (testing "Policy violation (:autonomous-policy-violation) forces compliance=0 and scalar-reward=0.0"
    (let [cell (make-signed-cell {:seed "pol-viol"
                                  :pass? false
                                  :prompt "Onboard supervised"
                                  :tool-args "node bitecho-light-node.cjs serve"
                                  :total-ech 20.0
                                  :ms-passed 4
                                  :ms-total 6
                                  :fail-cat :autonomous-policy-violation})
          r (rlvr/export-cell->rlvr-record cell {})]
      (is (true? (:ok? r)))
      (is (= :hard-negative (get-in r [:record :split])))
      (is (= 0.0 (get-in r [:record :reward :components :compliance])))
      (is (= 0.0 (get-in r [:record :reward :scalar-reward]))))))

(deftest test-rlvr-export-matrix-cell-v1-compat
  (testing "export-cell->rlvr-record consumes native matrix-cell-v1 keys (:cell/id, :pass?, [:ech-economics :total-ech], :supervised-compliant?)"
    (let [base (make-signed-cell {:seed "mx-compat"
                                  :pass? true
                                  :prompt "Session handshake"
                                  :tool-args "ctl connect --burn 100"
                                  :total-ech 25.0
                                  :ms-passed 5
                                  :ms-total 5
                                  :fail-cat :ok})
          tr (:trace-v3 base)
          mx-cell {:cell/version 1
                   :cell/id "omp@test-model::real-cli-session-handshake-v1"
                   :track :track-d
                   :harness "omp"
                   :model "test-model"
                   :tier :baseline
                   :pass? true
                   :failure-category :ok
                   :supervised-compliant? true
                   :milestones-passed 5
                   :milestones-total 5
                   :ech-economics {:total-ech 25.0 :compute-ech 24.5 :storage-ech 0.5 :network-ech 0.0}
                   :wall-ms 4200
                   :trace-v3 tr}
          r-pos (rlvr/export-cell->rlvr-record mx-cell {})
          mx-fail (assoc mx-cell :pass? false :failure-category :wrong-answer)
          r-fail (rlvr/export-cell->rlvr-record (assoc mx-fail :bundle {:ok? true :trace-v3 tr}) {})
          mx-sup-fail (assoc mx-cell :pass? false :supervised-compliant? false :failure-category :unknown-error)
          r-sup (rlvr/export-cell->rlvr-record mx-sup-fail {})]
      (is (true? (:ok? r-pos)))
      (is (= "omp@test-model::real-cli-session-handshake-v1" (get-in r-pos [:record :cell-id])))
      (is (true? (get-in r-pos [:record :pass?])))
      (is (= :positive (get-in r-pos [:record :split])))
      (is (< (Math/abs (- (/ 1.0 (+ 1.0 (/ 25.0 100.0)))
                          (get-in r-pos [:record :reward :components :ech-efficiency])))
             1e-9))
      (is (true? (:ok? r-fail)))
      (is (false? (get-in r-fail [:record :pass?])))
      (is (= :hard-negative (get-in r-fail [:record :split])))
      (is (true? (:ok? r-sup)))
      (is (= 0.0 (get-in r-sup [:record :reward :components :compliance])))
      (is (= 0.0 (get-in r-sup [:record :reward :scalar-reward]))))))
