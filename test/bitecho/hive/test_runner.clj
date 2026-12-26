(ns bitecho.hive.test-runner
  "Test runner for Bitecho Hive (`alpeware/hive`)."
  (:require [bitecho.hive.agent-runner-test]
            [bitecho.hive.arena-bounty-test]
            [bitecho.hive.bip059-live-integration-test]
            [bitecho.hive.bounty-market-test]
            [bitecho.hive.caretaker-test]
            [bitecho.hive.cli-test]
            [bitecho.hive.core-test]
            [bitecho.hive.deletion-gates-test]
            [bitecho.hive.devnet-scenarios-test]
            [bitecho.hive.executor-test]
            [bitecho.hive.fidelity-harness-test]
            [bitecho.hive.full-network-genesis-sim-test]
            [bitecho.hive.gate2-scenarios-test]
            [bitecho.hive.genesis-test]
            [bitecho.hive.harness-bench-test]
            [bitecho.hive.headless-invite-test]
            [bitecho.hive.live-integration-test]
            [bitecho.hive.manifest-test]
            [bitecho.hive.mealy-bip002-hive-test]
            [bitecho.hive.onboarding-bounty-e2e-test]
            [bitecho.hive.org-evolution-test]
            [bitecho.hive.passivation-test]
            [bitecho.hive.path-coverage-test]
            [bitecho.hive.real-cli-showcase-test]
            [bitecho.hive.relay-defense-sim-test]
            [bitecho.hive.rl-env-test]
            [bitecho.hive.rlvr-export-test]
            [bitecho.hive.rolling-upgrade-sim-test]
            [bitecho.hive.seed-to-round-test]
            [bitecho.hive.showcase-matrix-test]
            [bitecho.hive.sim-fabric-test]
            [bitecho.hive.sim-lifecycle-test]
            [bitecho.hive.sim-market-test]
            [bitecho.hive.sim-utility-test]
            [bitecho.hive.soak-gate-test]
            [bitecho.hive.soak-suite-v1-test]
            [bitecho.hive.top-loop-test]
            [bitecho.hive.trace-viz-test]
            [bitecho.hive.turn-delta-amendment-test]
            [bitecho.hive.twin-coordinator-test]
            [bitecho.hive.twin-stage1-test]
            [bitecho.hive.unification-metrics-test]
            [bitecho.hive.vcs-sim-test]
            [bitecho.hive.wave4-red-before-green-test]
            [bitecho.hive.wave5-red-before-green-test]
            [bitecho.hive.ws3-circle-sim-test]
            [clojure.test :as t]))

(def ^:private all-test-namespaces
  ['bitecho.hive.agent-runner-test
   'bitecho.hive.bounty-market-test
   'bitecho.hive.caretaker-test
   'bitecho.hive.cli-test
   'bitecho.hive.core-test
   'bitecho.hive.deletion-gates-test
   'bitecho.hive.devnet-scenarios-test
   'bitecho.hive.executor-test
   'bitecho.hive.fidelity-harness-test
   'bitecho.hive.harness-bench-test
   'bitecho.hive.headless-invite-test
   'bitecho.hive.manifest-test
   'bitecho.hive.mealy-bip002-hive-test
   'bitecho.hive.onboarding-bounty-e2e-test
   'bitecho.hive.org-evolution-test
   'bitecho.hive.passivation-test
   'bitecho.hive.path-coverage-test
   'bitecho.hive.real-cli-showcase-test
   'bitecho.hive.showcase-matrix-test
   'bitecho.hive.arena-bounty-test
   'bitecho.hive.relay-defense-sim-test
   'bitecho.hive.rl-env-test
   'bitecho.hive.rlvr-export-test
   'bitecho.hive.rolling-upgrade-sim-test
   'bitecho.hive.top-loop-test
   'bitecho.hive.genesis-test
   'bitecho.hive.full-network-genesis-sim-test
   'bitecho.hive.seed-to-round-test
   'bitecho.hive.sim-fabric-test
   'bitecho.hive.sim-lifecycle-test
   'bitecho.hive.sim-market-test
   'bitecho.hive.sim-utility-test
   'bitecho.hive.soak-gate-test
   'bitecho.hive.soak-suite-v1-test
   'bitecho.hive.gate2-scenarios-test
   'bitecho.hive.live-integration-test
   'bitecho.hive.bip059-live-integration-test
   'bitecho.hive.trace-viz-test
   'bitecho.hive.turn-delta-amendment-test
   'bitecho.hive.twin-coordinator-test
   'bitecho.hive.twin-stage1-test
   'bitecho.hive.unification-metrics-test
   'bitecho.hive.vcs-sim-test
   'bitecho.hive.wave4-red-before-green-test
   'bitecho.hive.wave5-red-before-green-test
   'bitecho.hive.ws3-circle-sim-test])

(defn- parse-selected-namespaces
  [args]
  (loop [xs (seq args)
         acc []]
    (if-not xs
      (if (seq acc) acc all-test-namespaces)
      (if (= "-n" (first xs))
        (recur (nnext xs) (if (second xs) (conj acc (symbol (second xs))) acc))
        (recur (next xs) acc)))))

(defn -main
  "Runs the Bitecho Hive test suite (or selected `-n <ns>` namespaces) and exits non-zero on failure."
  [& args]
  (let [nses (parse-selected-namespaces args)
        summary (apply t/run-tests nses)]
    (shutdown-agents)
    (when (pos? (+ (:fail summary 0) (:error summary 0)))
      (System/exit 1))))
