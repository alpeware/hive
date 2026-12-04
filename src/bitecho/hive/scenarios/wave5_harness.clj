(ns bitecho.hive.scenarios.wave5-harness
  "Unification IV — Wave 5 Red-before-Green Harness (§A #3, §B #4, §C #6, §D #9).

   Proves deterministically that all 4 Wave 5 Agent Runtime items reproduce RED on
   the pre-Wave-5 baseline (`alpeware/hive @ 9931e51` + `alpeware/bitecho @ 78bc719`)
   and flip 4/4 GREEN once Wave 5 lands:
   - W5-D (#9): Isolated fuel-bounded executor boundary (`:fuel-exhausted`, zero store-write authority, tx trace replay).
   - W5-C (#6): Code-as-CID per agent (deterministic behavior CID + fail-closed resume on tampered CID).
   - W5-A (#3): Agent passivation lifecycle (`dormant/activating/active/committing/passivated`, zero resident memory in dormant, atomic commit on crash).
   - W5-B (#4): Declarative Hive manifest (CID-addressed, deterministic compilation, negative-space undeclared grant denial, drift readback)."
  (:require [clojure.string :as str]))

(defn- try-resolve
  [sym]
  (try
    (requiring-resolve sym)
    (catch Throwable _ nil)))

(defn probe-w5-d-isolated-fuel-executor
  "§D #9: Isolated fuel-bounded executor boundary — evaluates `(behavior-cid, state, msg)`
   with fuel budget, emits `:fuel-exhausted` with zero commits on exhaustion, rejects
   store-write attempts with `:store-write-denied`, and supports deterministic tx trace replay."
  []
  (let [exec-fn (try-resolve 'bitecho.hive.executor/execute-bounded-turn)
        cid-fn (try-resolve 'bitecho.hive.executor/compute-behavior-cid)
        replay-fn (try-resolve 'bitecho.hive.executor/replay-tx-trace)]
    (if-not (and exec-fn cid-fn replay-fn)
      {:item :W5-D
       :ok? false
       :evidence {:reason :executor-namespace-missing}}
      (let [prog {:id :echo-agent :version 1 :steps [{:op :inc-counter :cost 2} {:op :emit-reply :cost 2}]}
            bcid (cid-fn prog)
            st0 {:counter 0 :replies [] :diagnostics {}}
            ;; 1. Healthy bounded turn
            ok-res (exec-fn {:behavior-cid bcid
                             :program prog
                             :state st0
                             :message {:id "m1" :text "ping"}
                             :fuel-budget 10})
            ;; 2. Fuel exhaustion -> fails closed with :fuel-exhausted, zero commit
            low-res (exec-fn {:behavior-cid bcid
                              :program prog
                              :state st0
                              :message {:id "m2" :text "exhaust"}
                              :fuel-budget 1})
            ;; 3. Attempted direct store write -> fails closed with :store-write-denied
            bad-prog {:id :rogue-agent :version 1 :steps [{:op :write-store :cost 1}]}
            rogue-res (exec-fn {:behavior-cid (cid-fn bad-prog)
                                :program bad-prog
                                :state st0
                                :message {:id "m3" :text "write"}
                                :fuel-budget 10})
            ;; 4. Stretch: deterministic tx trace replay reproduces identical committed state
            replayed (when (:ok? ok-res)
                       (replay-fn st0 prog (:tx-trace ok-res)))]
        {:item :W5-D
         :ok? (boolean
               (and (:ok? ok-res)
                    (= 1 (get-in ok-res [:proposal :state :counter]))
                    (false? (:ok? low-res))
                    (= :fuel-exhausted (:failure-type low-res))
                    (nil? (:proposal low-res))
                    (false? (:ok? rogue-res))
                    (= :store-write-denied (:failure-type rogue-res))
                    (= (get-in ok-res [:proposal :state]) (:state replayed))))
         :evidence {:ok-turn (:ok? ok-res)
                    :low-fuel-type (:failure-type low-res)
                    :rogue-write-type (:failure-type rogue-res)
                    :trace-replay-match? (= (get-in ok-res [:proposal :state]) (:state replayed))}}))))

(defn probe-w5-c-code-as-cid-per-agent
  "§C #6: Deterministic per-agent behavior CID, distinguishable across programs,
   and fail-closed resume verification on tampered CID."
  []
  (let [cid-fn (try-resolve 'bitecho.hive.executor/compute-behavior-cid)
        verify-fn (try-resolve 'bitecho.hive.executor/verify-behavior-cid)]
    (if-not (and cid-fn verify-fn)
      {:item :W5-C
       :ok? false
       :evidence {:reason :code-cid-fns-missing}}
      (let [p1 {:id :agent-alpha :version 1 :steps [{:op :inc-counter :cost 1}]}
            p2 {:id :agent-beta :version 1 :steps [{:op :emit-reply :cost 1}]}
            c1a (cid-fn p1)
            c1b (cid-fn p1)
            c2 (cid-fn p2)
            v-ok (verify-fn c1a p1)
            v-tampered (verify-fn (str/replace c1a #"^." (if (str/starts-with? c1a "0") "1" "0")) p1)]
        {:item :W5-C
         :ok? (boolean
               (and (string? c1a)
                    (= 64 (count c1a))
                    (= c1a c1b)
                    (not= c1a c2)
                    (:ok? v-ok)
                    (false? (:ok? v-tampered))
                    (= :behavior-cid-mismatch (:failure-type v-tampered))))
         :evidence {:cid-p1 c1a
                    :cid-p2 c2
                    :deterministic? (= c1a c1b)
                    :distinct? (not= c1a c2)
                    :tampered-failure (:failure-type v-tampered)}}))))

(defn probe-w5-a-agent-passivation-lifecycle
  "§A #3: Explicit lifecycle `dormant/activating/active/committing/passivated`,
   zero resident memory in `dormant`, bit-identical state across passivate/wake,
   and atomic commit (old or new state, never torn) on crash during `committing`."
  []
  (let [init-fn (try-resolve 'bitecho.hive.passivation/init-actor-lifecycle)
        step-fn (try-resolve 'bitecho.hive.passivation/transition-lifecycle)
        cid-fn (try-resolve 'bitecho.hive.executor/compute-behavior-cid)]
    (if-not (and init-fn step-fn cid-fn)
      {:item :W5-A
       :ok? false
       :evidence {:reason :passivation-namespace-missing}}
      (let [prog {:id :passivate-agent :version 1 :steps [{:op :inc-counter :cost 1}]}
            bcid (cid-fn prog)
            a0 (init-fn {:actor-id "actor-w5"
                         :behavior-cid bcid
                         :durable-state {:counter 0 :cursor 0}})
            ;; dormant -> activating -> active
            [a1 _] (step-fn a0 {:event :wake-on-message :message {:id "m1" :cursor 10} :program prog})
            [a2 _] (step-fn a1 {:event :activate-complete :runtime {:loaded? true}})
            ;; active -> committing -> passivated -> dormant
            [a3 _] (step-fn a2 {:event :begin-commit :next-state {:counter 1 :cursor 10}})
            [a4 _] (step-fn a3 {:event :commit-succeeded})
            [a5 _] (step-fn a4 {:event :passivate})
            ;; Crash during committing on turn 2 must preserve old committed state (counter 1, cursor 10), never torn
            [b1 _] (step-fn a5 {:event :wake-on-message :message {:id "m2" :cursor 20} :program prog})
            [b2 _] (step-fn b1 {:event :activate-complete :runtime {:loaded? true}})
            [b3 _] (step-fn b2 {:event :begin-commit :next-state {:counter 2 :cursor 20}})
            [b4 _] (step-fn b3 {:event :commit-crashed :reason :sigkill})]
        {:item :W5-A
         :ok? (boolean
               (and (= :dormant (:phase a0))
                    (nil? (:resident-runtime a0))
                    (= :activating (:phase a1))
                    (= :active (:phase a2))
                    (= :committing (:phase a3))
                    (= :passivated (:phase a4))
                    (= :dormant (:phase a5))
                    (nil? (:resident-runtime a5))
                    (= {:counter 1 :cursor 10} (:durable-state a5))
                    (= 2 (get-in b4 [:telemetry :wakeups]))
                    (= :dormant (:phase b4))
                    (= {:counter 1 :cursor 10} (:durable-state b4))
                    (nil? (:pending-commit b4))))
         :evidence {:phase-after-passivate (:phase a5)
                    :resident-in-dormant (:resident-runtime a5)
                    :durable-after-commit (:durable-state a5)
                    :durable-after-crash (:durable-state b4)
                    :wakeups (get-in b4 [:telemetry :wakeups])}}))))

(defn probe-w5-b-declarative-hive-manifest
  "§B #4: Content-addressed declarative Hive manifest compiling deterministically
   to initial swarm graph, enforcing closed capabilities (negative-space denial),
   and detecting runtime drift on readback."
  []
  (let [cid-fn (try-resolve 'bitecho.hive.manifest/compute-manifest-cid)
        compile-fn (try-resolve 'bitecho.hive.manifest/compile-manifest)
        diff-fn (try-resolve 'bitecho.hive.manifest/diff-running-vs-manifest)]
    (if-not (and cid-fn compile-fn diff-fn)
      {:item :W5-B
       :ok? false
       :evidence {:reason :manifest-namespace-missing}}
      (let [manifest {:schema-version "hive.manifest/v1"
                      :swarm-id "lab-01-swarm"
                      :agents [{:agent-id "agent-a"
                                :behavior-cid "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                :subscriptions ["bitecho.org/lab-01"]
                                :capabilities {:allowed-verbs ["status" "broadcast"]
                                               :allowed-subnets ["bitecho.org/lab-01"]
                                               :max-calls 5}}]}
            mcid1 (cid-fn manifest)
            mcid2 (cid-fn manifest)
            compiled1 (compile-fn manifest)
            compiled2 (compile-fn manifest)
            agent-ct (get-in compiled1 [:agents "agent-a" :caretaker-state])
            ;; Undeclared verb ("transfer") must fail closed
            auth-fn (try-resolve 'bitecho.hive.caretaker/authorize-caretaker-call)
            [_ denied _] (when (and auth-fn agent-ct)
                           (auth-fn agent-ct {"cmd" "transfer" "amount" 10} 100))
            ;; Drift detection: zero drift on clean compiled graph, non-empty drift on mutated graph
            clean-diff (diff-fn manifest compiled1)
            drifted (assoc-in compiled1 [:agents "agent-a" :subscriptions] #{"global"})
            dirty-diff (diff-fn manifest drifted)]
        {:item :W5-B
         :ok? (boolean
               (and (string? mcid1)
                    (= 64 (count mcid1))
                    (= mcid1 mcid2)
                    (= (:agents compiled1) (:agents compiled2))
                    (false? (:allow? denied))
                    (= :capability-denied (get-in denied [:response :failure_type]))
                    (empty? (:drifts clean-diff))
                    (seq (:drifts dirty-diff))))
         :evidence {:manifest-cid mcid1
                    :deterministic? (= (:agents compiled1) (:agents compiled2))
                    :undeclared-denied? (false? (:allow? denied))
                    :clean-drifts (count (:drifts clean-diff))
                    :dirty-drifts (count (:drifts dirty-diff))}}))))

(defn run-all-wave5-probes
  "Runs all 4 Wave 5 Red-before-Green probes (§A #3, §B #4, §C #6, §D #9)."
  []
  (let [probes [(probe-w5-d-isolated-fuel-executor)
                (probe-w5-c-code-as-cid-per-agent)
                (probe-w5-a-agent-passivation-lifecycle)
                (probe-w5-b-declarative-hive-manifest)]
        red-count (count (remove :ok? probes))
        green-count (count (filter :ok? probes))]
    {:total (count probes)
     :red-count red-count
     :green-count green-count
     :probes probes}))
