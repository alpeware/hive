(ns bitecho.hive.soak-gate-test
  "Strict TDD generative tests (`AGENTS.md` Rules 1, 2, 5) for `bitecho.hive.soak-gate`
   (Scenario-Driven Soak Gate, Diff-Mapped Coverage Floor, §7.2 Telemetry Ceilings,
    and Hillclimb Velocity @ Six-Nines SLA Scorecard)."
  (:require [bitecho.hive.soak-gate :as sg]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private healthy-telemetry
  {:state-save-p95-ms 12
   :event-loop-lag-p95-ms 8
   :heap-used-mib 48.0
   :sc4-errors 0
   :halt-errors 0
   :unhandled-restarts 0
   :stalled? false})

(def ^:private all-passing-results
  (into {} (map (fn [sid] [sid {:status :pass :duration-ms 120}])
                (keys sg/scenario-registry))))

#?(:clj
   (deftest sc1-soak-gate-purity-test
     (testing "SC-1: src/bitecho/hive/soak_gate.cljc has 0 atoms, 0 wall-clock calls, 0 unseeded rand calls"
       (let [src (slurp "src/bitecho/hive/soak_gate.cljc")]
         (is (not (re-find #"\(\s*atom\b|\(\s*swap!\b|\(\s*reset!\b" src)))
         (is (not (re-find #"System/currentTimeMillis|js/Date\.now|\.now\s+js/Date" src)))
         (is (not (re-find #"\(\s*rand\b|\(\s*rand-int\b|\(\s*rand-nth\b" src)))))))

(deftest prop-soak-floor-never-below-real-min-test
  (testing "Coverage-weighted soak floor is always bounded in [T_min_real, T_base] across devnet & prod"
    (let [res (tc/quick-check
               50
               (prop/for-all [mode (gen/elements [:devnet :prod])
                              paths (gen/vector
                                     (gen/elements ["src/bitecho/light_node/args.cljc"
                                                    "src/bitecho/full_node_main.cljs"
                                                    "src/bitecho/node_main.cljs"
                                                    "src/bitecho/shell/browser_shell.cljs"
                                                    "src/bitecho/unknown_uncovered.cljc"])
                                     1 5)
                              pass-all? gen/boolean]
                             (let [results (if pass-all? all-passing-results {})
                                   dec (sg/evaluate-soak-gate
                                        {:mode mode
                                         :touched-paths paths
                                         :scenario-results results
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 60
                                         :elapsed-epochs 300})
                                   {:keys [t-min-real t-base]} (get sg/mode-floors mode)]
                               (and (>= (:soak-floor-min dec) t-min-real)
                                    (<= (:soak-floor-min dec) t-base)
                                    (<= 0.0 (:diff-coverage dec) 1.0))))
               :seed 20261219)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-failed-required-scenario-blocks-promotion-test
  (testing "Non-vacuity: mutating any diff-mapped required scenario to :fail blocks promotion"
    (let [res (tc/quick-check
               40
               (prop/for-all [path (gen/elements ["src/bitecho/light_node/args.cljc"
                                                  "src/bitecho/full_node_main.cljs"
                                                  "src/bitecho/node_main.cljs"
                                                  "src/bitecho/hub/dispatch.cljc"
                                                  "src/bitecho/shell/browser_shell.cljs"
                                                  "resources/public/chat.js"])]
                             (let [req-ids (sg/required-scenarios-for-paths [path])
                                   target-id (first req-ids)
                                   pass-dec (sg/evaluate-soak-gate
                                             {:mode :devnet
                                              :touched-paths [path]
                                              :scenario-results all-passing-results
                                              :twin-review {:status :pass :personas 3}
                                              :telemetry healthy-telemetry
                                              :elapsed-min 20
                                              :elapsed-epochs 120})
                                   fail-dec (sg/evaluate-soak-gate
                                             {:mode :devnet
                                              :touched-paths [path]
                                              :scenario-results (assoc all-passing-results target-id {:status :fail :error :injected})
                                              :twin-review {:status :pass :personas 3}
                                              :telemetry healthy-telemetry
                                              :elapsed-min 120
                                              :elapsed-epochs 600})]
                               (and (seq req-ids)
                                    (true? (:promote? pass-dec))
                                    (= 15 (:soak-floor-min pass-dec))
                                    (false? (:promote? fail-dec))
                                    (some #{target-id} (:failed-scenarios fail-dec)))))
               :seed 20261219)]
      (is (:pass? res) (pr-str res)))))

(deftest bip059-cell-shadow-and-envelope-v2-gate-ratchet-test
  (testing "BIP-059-CELL-SHADOW & S5 diff-mapping + fail-closed telemetry ceilings"
    (is (some #{:s-cell-shadow-parity}
              (sg/required-scenarios-for-paths ["src/bitecho/economy/cell_shadow.cljc"])))
    (is (some #{:s-envelope-v2-mixed}
              (sg/required-scenarios-for-paths ["src/bitecho/rpc/envelope_v2.cljc"])))
    ;; Active shadow with missing telemetry MUST fail closed
    (is (some #{:cell-shadow-telemetry-missing}
              (sg/check-telemetry-ceilings (assoc healthy-telemetry :cell-shadow-active? true))))
    ;; Active shadow with zero-error counters passes cleanly
    (is (empty?
         (sg/check-telemetry-ceilings
          (assoc healthy-telemetry
                 :cell-shadow-active? true
                 :cell-shadow-divergences 0
                 :cell-shadow-conservation-errors 0
                 :cell-shadow-puzzle-cid-drifts 0
                 :cell-shadow-mirror-errors 0))))
    ;; Any nonzero divergence / conservation breach / SCI contamination blocks promotion
    (is (some #{:cell-shadow-divergence-nonzero}
              (sg/check-telemetry-ceilings (assoc healthy-telemetry :cell-shadow-divergences 1))))
    (is (some #{:cell-shadow-conservation-breach}
              (sg/check-telemetry-ceilings (assoc healthy-telemetry :cell-shadow-conservation-errors 1))))
    (is (some #{:browser-sci-split-violated}
              (sg/check-telemetry-ceilings (assoc healthy-telemetry :browser-sci-bundle-contaminated? true))))))

(deftest bip059-s6-wave4-hubs-and-ishell-diff-mapping-test
  (testing "BIP-059-S6 Wave 4 pure hubs and IShell shared modules map cleanly to soak scenarios (diff-coverage == 1.0)"
    (let [wave4-paths ["src/bitecho/hub/common.cljc"
                       "src/bitecho/hub/storage.cljc"
                       "src/bitecho/hub/messaging.cljc"
                       "src/bitecho/hub/sync.cljc"
                       "src/bitecho/shell/runtime_adapter.cljc"
                       "src/bitecho/shell/bootstrap_codec.cljc"
                       "src/bitecho/shell/identity_shared.cljc"
                       "src/bitecho/light_node/runtime.cljc"]
          dec (sg/evaluate-soak-gate
               {:mode :devnet
                :touched-paths wave4-paths
                :scenario-results all-passing-results
                :twin-review {:status :pass :personas 3}
                :telemetry healthy-telemetry
                :elapsed-min 20
                :elapsed-epochs 120})]
      (is (some #{:s-storage-sync} (sg/required-scenarios-for-paths ["src/bitecho/hub/storage.cljc"])))
      (is (some #{:s-e2ee-browser} (sg/required-scenarios-for-paths ["src/bitecho/hub/messaging.cljc"])))
      (is (some #{:s-validator-sc4} (sg/required-scenarios-for-paths ["src/bitecho/hub/sync.cljc"])))
      (is (some #{:s-validator-sc4} (sg/required-scenarios-for-paths ["src/bitecho/shell/runtime_adapter.cljc"])))
      (is (some #{:s-storage-sync} (sg/required-scenarios-for-paths ["src/bitecho/shell/bootstrap_codec.cljc"])))
      (is (some #{:s-validator-sc4} (sg/required-scenarios-for-paths ["src/bitecho/shell/identity_shared.cljc"])))
      (is (= 1.0 (:diff-coverage dec)))
      (is (true? (:promote? dec))))))

(deftest bip059-s6-wave5-hubs-diff-mapping-test
  (testing "BIP-059-S6-5 Wave 5 pure hubs (economy, identity, ops) map cleanly to soak scenarios (diff-coverage == 1.0)"
    (let [wave5-paths ["src/bitecho/hub/economy.cljc"
                       "src/bitecho/hub/identity.cljc"
                       "src/bitecho/hub/ops.cljc"]
          dec (sg/evaluate-soak-gate
               {:mode :devnet
                :touched-paths wave5-paths
                :scenario-results all-passing-results
                :twin-review {:status :pass :personas 3}
                :telemetry healthy-telemetry
                :elapsed-min 20
                :elapsed-epochs 120})]
      (is (some #{:s-cell-shadow-parity} (sg/required-scenarios-for-paths ["src/bitecho/hub/economy.cljc"])))
      (is (some #{:s-storage-sync} (sg/required-scenarios-for-paths ["src/bitecho/hub/identity.cljc"])))
      (is (some #{:s-cli-strict} (sg/required-scenarios-for-paths ["src/bitecho/hub/ops.cljc"])))
      (is (= 1.0 (:diff-coverage dec)))
      (is (true? (:promote? dec))))))

(deftest prop-telemetry-ceiling-breach-blocks-promotion-and-recommends-rollback-test
  (testing "Any BIP-048 §7.2 telemetry ceiling breach blocks promotion and triggers rollback recommendation"
    (let [res (tc/quick-check
               50
               (prop/for-all [breach (gen/elements [{:state-save-p95-ms 251}
                                                    {:event-loop-lag-p95-ms 101}
                                                    {:heap-used-mib 385.0}
                                                    {:sc4-errors 1}
                                                    {:halt-errors 1}
                                                    {:unhandled-restarts 1}
                                                    {:stalled? true}])]
                             (let [dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths ["src/bitecho/light_node/args.cljc"]
                                         :scenario-results all-passing-results
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry (merge healthy-telemetry breach)
                                         :elapsed-min 120
                                         :elapsed-epochs 600})]
                               (and (false? (:promote? dec))
                                    (true? (:rollback-recommended? dec))
                                    (seq (:ceiling-breaches dec)))))
               :seed 20261219)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-uncovered-path-holds-longer-floor-and-twin-review-required-test
  (testing "Uncovered touched path prevents floor reduction to 15m; failed twin review blocks promotion"
    (let [uncovered-dec (sg/evaluate-soak-gate
                         {:mode :devnet
                          :touched-paths ["src/bitecho/brand_new_unmapped_ns.cljc"]
                          :scenario-results all-passing-results
                          :twin-review {:status :pass :personas 3}
                          :telemetry healthy-telemetry
                          :elapsed-min 20
                          :elapsed-epochs 120})
          twin-fail-dec (sg/evaluate-soak-gate
                         {:mode :devnet
                          :touched-paths ["src/bitecho/light_node/args.cljc"]
                          :scenario-results all-passing-results
                          :twin-review {:status :fail :findings ["regression"]}
                          :telemetry healthy-telemetry
                          :elapsed-min 60
                          :elapsed-epochs 300})]
      (is (= 0.0 (:diff-coverage uncovered-dec)))
      (is (= 60 (:soak-floor-min uncovered-dec)))
      (is (false? (:promote? uncovered-dec)))
      (is (false? (:promote? twin-fail-dec)))
      (is (some #{:twin-review-not-passed} (:block-reasons twin-fail-dec))))))

(deftest prop-velocity-and-six-nines-sla-scorecard-test
  (testing "Velocity & six-nines SLA scorecard computes exact latencies and error-budget accounting"
    (let [res (tc/quick-check
               30
               (prop/for-all [cycle-ms (gen/choose 60000 3600000)
                              total-probes (gen/choose 100 10000)
                              failed-probes (gen/choose 0 5)]
                             (let [sc (sg/compute-velocity-sla-scorecard
                                       [{:item-id "lumen-0196" :open-ms 1000 :active-ms (+ 1000 cycle-ms)}]
                                       {:total-probes total-probes
                                        :failed-probes failed-probes})
                                   expected-avail (/ (double (- total-probes failed-probes))
                                                     (double total-probes))]
                               (and (= cycle-ms (:median-cycle-ms sc))
                                    (< (Math/abs (- expected-avail (:availability sc))) 1e-9)
                                    (= (zero? failed-probes) (:meets-six-nines? sc)))))
               :seed 20261219)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-shrinkage-ratchet-enforces-strict-subtraction-test
  (testing "BIP-048 §5.2 shrinkage ratchet accepts strict LOC/atom reduction and blocks neutral or regressive deltas"
    (let [res (tc/quick-check
               50
               (prop/for-all [base-loc (gen/choose 5000 50000)
                              base-atoms (gen/choose 10 400)
                              d-loc (gen/choose -500 500)
                              d-atoms (gen/choose -10 10)]
                             (let [baseline {:shell-loc base-loc :shell-atoms base-atoms}
                                   current {:shell-loc (+ base-loc d-loc) :shell-atoms (+ base-atoms d-atoms)}
                                   chk (sg/verify-shrinkage-delta baseline current)
                                   expected-ok? (and (<= d-loc 0)
                                                     (<= d-atoms 0)
                                                     (or (neg? d-loc) (neg? d-atoms)))
                                   gate (sg/evaluate-soak-gate
                                         {:mode :devnet
                                          :touched-paths ["src/bitecho/light_node/args.cljc"]
                                          :scenario-results all-passing-results
                                          :twin-review {:status :pass :personas 3}
                                          :telemetry healthy-telemetry
                                          :shrinkage-delta chk
                                          :elapsed-min 20
                                          :elapsed-epochs 120})]
                               (and (= d-loc (:shell-loc-delta chk))
                                    (= d-atoms (:shell-atoms-delta chk))
                                    (= expected-ok? (:ok? chk))
                                    (= expected-ok? (:promote? gate))
                                    (if expected-ok?
                                      (empty? (:block-reasons gate))
                                      (some #{:shrinkage-ratchet-failed} (:block-reasons gate))))))
               :seed 20261219)]
      (is (:pass? res) (pr-str res)))
    (testing "v1.4 Axiom L1/M1: missing/negative metrics fail closed; :require-shrinkage? true rejects nil delta; :behavioral? false prevents floor shortening"
      (let [missing-cur (sg/verify-shrinkage-delta {:shell-loc 1000 :shell-atoms 50} {})
            neg-metric (sg/verify-shrinkage-delta {:shell-loc 1000 :shell-atoms 50} {:shell-loc -1 :shell-atoms 40})
            req-nil (sg/evaluate-soak-gate
                     {:mode :devnet
                      :touched-paths ["src/bitecho/full_node_main.cljs"]
                      :scenario-results all-passing-results
                      :twin-review {:status :pass :personas 3}
                      :telemetry healthy-telemetry
                      :require-shrinkage? true
                      :elapsed-min 20
                      :elapsed-epochs 120})
            non-beh (sg/evaluate-soak-gate
                     {:mode :devnet
                      :touched-paths ["src/bitecho/light_node/args.cljc"]
                      :scenario-results (assoc all-passing-results
                                               :s-storage-sync {:status :pass :behavioral? false})
                      :twin-review {:status :pass :personas 3}
                      :telemetry healthy-telemetry
                      :elapsed-min 20
                      :elapsed-epochs 120})]
        (is (false? (:ok? missing-cur)))
        (is (= :invalid-metrics (:reason missing-cur)))
        (is (false? (:ok? neg-metric)))
        (is (= :invalid-metrics (:reason neg-metric)))
        (is (false? (:promote? req-nil)))
        (is (some #{:shrinkage-delta-missing} (:block-reasons req-nil)))
        (is (false? (:promote? non-beh)))
        (is (= 60 (:soak-floor-min non-beh)))
        (is (some #{:s-storage-sync} (:non-behavioral-scenarios non-beh)))))))

(deftest prop-v15-explicit-behavioral-and-wave1a-memory-ceiling
  (testing "v1.5 Axiom L1: :require-explicit-behavioral? true rejects omitted :behavioral? as :non-behavioral-scenarios"
    (let [dec-omitted (sg/evaluate-soak-gate
                       {:mode :devnet
                        :touched-paths ["src/bitecho/light_node/args.cljc"]
                        :scenario-results {:s-cli-strict {:status :pass}}
                        :twin-review {:status :pass}
                        :telemetry {:state-save-p95-ms 0.0 :event-loop-lag-p95-ms 1.0 :heap-used-mib 40.0}
                        :require-explicit-behavioral? true
                        :elapsed-min 60
                        :elapsed-epochs 360})]
      (is (false? (:promote? dec-omitted)))
      (is (some #{:non-behavioral-scenarios} (:block-reasons dec-omitted)))
      (is (some #{:s-cli-strict} (:non-behavioral-scenarios dec-omitted)))))

  (testing "v1.5 BIP-050 Wave 1a memory/latency/fuel-parity ceiling generative property"
    (let [prop-fn
          (prop/for-all
           [node-mib (gen/choose 0 500)
            jvm-mib (gen/choose 0 500)
            save-ms (gen/choose 0 40)
            lag-ms (gen/choose 0 80)
            ab-pct (gen/choose 0 10)
            jvm-t (gen/choose 0 20000)
            node-t (gen/choose 0 20000)]
           (let [r (sg/verify-wave1a-memory-ceiling
                    {:node-heap-used-mib node-mib
                     :jvm-heap-used-mib jvm-mib
                     :save-p95-ms save-ms
                     :lag-p95-ms lag-ms
                     :unattributed-ab-pct ab-pct
                     :jvm-tuples-scanned jvm-t
                     :node-tuples-scanned node-t})
                 expected-ok? (and (<= node-mib 384)
                                   (<= jvm-mib 384)
                                   (<= save-ms 25)
                                   (<= lag-ms 50)
                                   (<= ab-pct 5)
                                   (= jvm-t node-t))]
             (= expected-ok? (boolean (:ok? r)))))
          res (tc/quick-check 60 prop-fn)]
      (is (:pass? res) (pr-str res))
      (is (= [:invalid-calibration-metrics]
             (:breaches (sg/verify-wave1a-memory-ceiling {:node-heap-used-mib -1})))))))

(deftest prop-wave6-hub-paths-diff-coverage-test
  (testing "BIP-059 Wave 6 hub paths (session/airgap/ops) achieve 1.0 diff-coverage in soak-gate"
    (let [wave6-paths ["src/bitecho/hub/session.cljc"
                       "src/bitecho/hub/airgap.cljc"
                       "src/bitecho/hub/ops.cljc"
                       "src/bitecho/hub/common.cljc"
                       "src/bitecho/kernel.cljc"
                       "src/bitecho/schema.cljc"
                       "src/bitecho/light_node/core.cljc"]
          res (tc/quick-check
               30
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements wave6-paths) 1 7))]
                             (let [dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths (vec (distinct subset))
                                         :scenario-results all-passing-results
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (= 1.0 (:diff-coverage dec))
                                    (true? (:promote? dec))
                                    (empty? (:uncovered-paths dec)))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave7-paths-diff-coverage-test
  (testing "BIP-059 Wave 7 paths (status/core, hub/federation, streamlet/core, core/mesh) achieve 1.0 diff-coverage"
    (let [wave7-paths ["src/bitecho/streamlet/core.cljc"
                       "src/bitecho/core/mesh.cljc"
                       "src/bitecho/status/core.cljc"
                       "src/bitecho/full_node_main.cljs"
                       "src/bitecho/hub/session.cljc"
                       "src/bitecho/hub/airgap.cljc"
                       "src/bitecho/hub/federation.cljc"
                       "src/bitecho/kernel.cljc"]
          res (tc/quick-check
               30
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements wave7-paths) 1 8))]
                             (let [dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths (vec (distinct subset))
                                         :scenario-results all-passing-results
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (= 1.0 (:diff-coverage dec))
                                    (true? (:promote? dec))
                                    (empty? (:uncovered-paths dec)))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave8-paths-diff-coverage-test
  (testing "BIP-059 Wave 8 paths (hub/wire_ingress, hub/persistence, hub/federation, kernel, streamlet/core) achieve 1.0 diff-coverage"
    (let [wave8-paths ["src/bitecho/hub/wire_ingress.cljc"
                       "src/bitecho/hub/persistence.cljc"
                       "src/bitecho/hub/federation.cljc"
                       "src/bitecho/kernel.cljc"
                       "src/bitecho/light_node/core.cljc"
                       "src/bitecho/streamlet/core.cljc"]
          res (tc/quick-check
               30
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements wave8-paths) 1 6))]
                             (let [dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths (vec (distinct subset))
                                         :scenario-results all-passing-results
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (= 1.0 (:diff-coverage dec))
                                    (true? (:promote? dec))
                                    (empty? (:uncovered-paths dec)))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave15b-two-sample-lag-gate-suppresses-blip-but-fails-sustained-breach-test
  (testing "Wave 15B 2-sample lag gate suppresses isolated single-tick blips while ALWAYS failing sustained breaches and missing rechecks (Axiom 2971)"
    (let [ceiling (:max-event-loop-lag-p95-ms sg/telemetry-ceilings)
          res (tc/quick-check
               80
               (prop/for-all [s1 (gen/choose 0 600)
                              s2 (gen/one-of [(gen/return nil) (gen/choose 0 600)])]
                             (let [r (sg/resolve-two-sample-lag-ms s1 s2 ceiling)
                                   s1-breach? (> (double s1) ceiling)
                                   s2-breach? (and (some? s2) (> (double s2) ceiling))
                                   dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths ["src/bitecho/full_node_main.cljs"]
                                         :scenario-results all-passing-results
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry (assoc healthy-telemetry
                                                           :event-loop-lag-p95-ms (:effective-lag-ms r))
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (cond
                                 ;; Nominal first sample: no recheck needed, passes gate
                                 (not s1-breach?)
                                 (and (false? (:recheck-needed? r))
                                      (false? (:sustained-breach? r))
                                      (false? (:blip-suppressed? r))
                                      (= (double s1) (:effective-lag-ms r))
                                      (true? (:promote? dec)))

                                 ;; Breach without recheck sample: MUST fail closed
                                 (nil? s2)
                                 (and (true? (:recheck-needed? r))
                                      (true? (:sustained-breach? r))
                                      (false? (:blip-suppressed? r))
                                      (= (double s1) (:effective-lag-ms r))
                                      (false? (:promote? dec))
                                      (some #{:event-loop-lag-p95-exceeded} (:ceiling-breaches dec)))

                                 ;; Sustained breach (both > ceiling): MUST NEVER mask stall
                                 s2-breach?
                                 (and (false? (:recheck-needed? r))
                                      (true? (:sustained-breach? r))
                                      (false? (:blip-suppressed? r))
                                      (= (double (max s1 s2)) (:effective-lag-ms r))
                                      (false? (:promote? dec))
                                      (some #{:event-loop-lag-p95-exceeded} (:ceiling-breaches dec)))

                                 ;; Single-tick blip cleared on confirmation poll: suppressed & counted
                                 :else
                                 (and (false? (:recheck-needed? r))
                                      (false? (:sustained-breach? r))
                                      (true? (:blip-suppressed? r))
                                      (= (double s1) (:initial-blip-ms r))
                                      (= (double s2) (:effective-lag-ms r))
                                      (true? (:promote? dec))))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave16b-bip058-cutover-conservation-fail-closed-test
  (testing "Wave 16B pure BIP-058 cutover conservation evaluator passes iff balances, supply, escrows, and all node digests are identical"
    (let [res (tc/quick-check
               60
               (prop/for-all [b1 (gen/choose 1 1000000)
                              b2 (gen/choose 1 1000000)
                              esc (gen/choose 0 50000)
                              bal-delta (gen/elements [0 0 1 -1])
                              sup-delta (gen/elements [0 0 1])
                              esc-delta (gen/elements [0 0 1])
                              skew? (gen/elements [false false true])]
                             (let [pre-bal {"a" b1 "b" b2}
                                   post-bal (if (zero? bal-delta) pre-bal (update pre-bal "a" + bal-delta))
                                   pre-sup (+ b1 b2)
                                   post-sup (+ pre-sup sup-delta)
                                   pre-esc {"e1" esc}
                                   post-esc (if (zero? esc-delta) pre-esc {"e1" (+ esc esc-delta)})
                                   digs (if skew? ["h1" "h1" "h2"] ["h1" "h1" "h1"])
                                   ev (sg/evaluate-bip058-cutover-conservation
                                       {:pre-balances pre-bal
                                        :post-balances post-bal
                                        :pre-supply pre-sup
                                        :post-supply post-sup
                                        :pre-escrows pre-esc
                                        :post-escrows post-esc
                                        :node-digests digs})
                                   clean? (and (zero? bal-delta)
                                               (zero? sup-delta)
                                               (zero? esc-delta)
                                               (not skew?))]
                               (and (= clean? (:ok? ev))
                                    (= (zero? bal-delta) (:zero-balance-loss? ev))
                                    (= (zero? sup-delta) (:zero-supply-drift? ev))
                                    (= (zero? esc-delta) (:zero-escrow-loss? ev))
                                    (= (not skew?) (:zero-multi-node-skew? ev)))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave17b-s6-atom-ceiling-evaluator-test
  (testing "Wave 17B pure S6 atom & thin-shim ceiling evaluator passes iff full_node_main atoms <= 5 and light_node/core defns == 0 (or file deleted)"
    (let [res (tc/quick-check
               60
               (prop/for-all [n-atoms (gen/choose 0 12)
                              n-defns (gen/choose 0 5)
                              deleted? gen/boolean]
                             (let [fn-src (apply str
                                                 ";; comment (atom 0) should be ignored\n"
                                                 (repeat n-atoms "(defonce s (atom {}))\n"))
                                   core-src (when-not deleted?
                                              (str "(ns bitecho.light-node.core)\n"
                                                   "(def alias-a identity)\n"
                                                   (apply str (repeat n-defns "(defn f [x] x)\n"))))
                                   ev (sg/evaluate-s6-atom-ceiling
                                       {:full-node-src fn-src
                                        :light-node-core-src core-src
                                        :max-full-node-atoms 5
                                        :max-light-node-core-defns 0})
                                   eff-defns (if deleted? 0 n-defns)
                                   expect-ok? (and (<= n-atoms 5) (zero? eff-defns))]
                               (and (= expect-ok? (:ok? ev))
                                    (= n-atoms (:full-node-atoms ev))
                                    (= eff-defns (:light-node-core-defns ev))
                                    (= deleted? (:light-node-core-deleted? ev)))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res))))
  (testing "Wave 17B scenario-registry includes :s-envelope-v2-real-wire, :s-relay-auth-ratelimit, and :s-s6-atom-ceiling"
    (is (contains? sg/scenario-registry :s-envelope-v2-real-wire))
    (is (contains? sg/scenario-registry :s-relay-auth-ratelimit))
    (is (contains? sg/scenario-registry :s-s6-atom-ceiling))))

(deftest prop-wave18b-dtls-no-zombie-and-light-core-deleted-test
  (testing "Wave 18B pure DTLS no-zombie invariant fails iff connect is open + silent drop without auth-before-drop"
    (let [res (tc/quick-check
               60
               (prop/for-all [conn-act (gen/elements [:allow :drop :ban])
                              frame-act (gen/elements [:allow :drop :ban])
                              auth-first? gen/boolean
                              close-on-drop? gen/boolean]
                             (let [ev (sg/evaluate-dtls-no-zombie-invariant
                                       {:connect-action conn-act
                                        :frame-action frame-act
                                        :auth-before-drop? auth-first?
                                        :closed-on-drop? close-on-drop?})
                                   deadlock? (and (= :allow conn-act)
                                                  (= :drop frame-act)
                                                  (not close-on-drop?)
                                                  (not auth-first?))]
                               (and (= (not deadlock?) (:ok? ev))
                                    (= deadlock? (:zombie-deadlock? ev)))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res))))
  (testing "Wave 18B light-core-deleted & env2-all-shells-wire evaluators fail closed"
    (is (true? (:ok? (sg/evaluate-light-core-deleted {:light-node-core-exists? false :src-light-core-requires 0 :test-light-core-requires 0}))))
    (is (false? (:ok? (sg/evaluate-light-core-deleted {:light-node-core-exists? true :src-light-core-requires 0 :test-light-core-requires 0}))))
    (is (false? (:ok? (sg/evaluate-light-core-deleted {:light-node-core-exists? false :src-light-core-requires 1 :test-light-core-requires 0}))))
    (is (true? (:ok? (sg/evaluate-env2-all-shells-wire {:shell-sources {"a" "(core-mesh/encode-agent-envelope-wire env) (fressian/encode-wire query-env) (fressian/encode-wire clean-state) (fressian/encode-wire q-env)"}}))))
    (is (false? (:ok? (sg/evaluate-env2-all-shells-wire {:shell-sources {"a" "(core-mesh/encode-agent-envelope-wire env) (fressian/encode-wire payload)"}}))))
    (is (false? (:ok? (sg/evaluate-env2-all-shells-wire {:shell-sources {"a" "(core-mesh/encode-agent-envelope-wire env) (fressian/encode-wire bind-env)"}}))))
    (is (false? (:ok? (sg/evaluate-env2-all-shells-wire {:shell-sources {"a" "(core-mesh/encode-agent-envelope-wire env) (fressian/encode-wire signed-env)"}}))))
    (is (false? (:ok? (sg/evaluate-env2-all-shells-wire {:shell-sources {"a" "(fressian/encode-wire env)"}}))))
    (is (contains? sg/scenario-registry :s-dtls-drop-no-zombie))
    (is (contains? sg/scenario-registry :s-light-core-deleted))
    (is (contains? sg/scenario-registry :s-env2-all-shells-wire))
    (is (contains? sg/scenario-registry :s-northstar-scorecard))))

(deftest prop-wave20b-northstar-scorecard-evaluator-test
  (testing "Wave 20B Overnight Northstar scorecard computes exact deltas and enforces atom & LOC non-regression"
    (let [res (tc/quick-check
               60
               (prop/for-all [d-loc (gen/choose -500 500)
                              d-atoms (gen/choose -10 10)
                              d-dups (gen/choose -20 10)
                              allow-inc? gen/boolean]
                             (let [base sg/northstar-wave19-baseline
                                   cur-loc (+ (:total-src-loc base) d-loc)
                                   cur-sh (+ (:shell-loc base) d-loc)
                                   cur-atoms (+ (:shell-atoms base) d-atoms)
                                   cur-dups (+ (:dup-shell-defns base) d-dups)
                                   ev (sg/evaluate-northstar-scorecard
                                       {:total-src-loc cur-loc
                                        :shell-loc cur-sh
                                        :shell-atoms cur-atoms
                                        :dup-shell-defns cur-dups
                                        :allow-net-increase? allow-inc?})
                                   expect-ok? (and (<= d-atoms 0)
                                                   (or allow-inc? (<= d-loc 0)))]
                               (and (= expect-ok? (:ok? ev))
                                    (= d-loc (get-in ev [:deltas :total-src-loc]))
                                    (= d-atoms (get-in ev [:deltas :shell-atoms]))
                                    (= d-dups (get-in ev [:deltas :dup-shell-defns])))))
               :seed 20261223)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave39-diff-paths-mapped-and-non-vacuous-test
  (testing "Wave 39 Gate 1 paths (circle.cljc, protocol/dns.cljc, shell/blob_fs.clj) map cleanly with diff-coverage == 1.0 and block on failure"
    (let [w39-paths ["src/bitecho/core/circle.cljc"
                     "src/bitecho/core/protocol/dns.cljc"
                     "src/bitecho/shell/blob_fs.clj"
                     "src/bitecho/full_node_main.cljs"
                     "src/bitecho/shell/server_shared.cljc"
                     "src/bitecho/rpc/envelope_v2.cljc"]
          res (tc/quick-check
               30
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements w39-paths)))
                              inject-fail? gen/boolean]
                             (let [req-ids (sg/required-scenarios-for-paths subset)
                                   target-id (first req-ids)
                                   scen-res (if (and inject-fail? target-id)
                                              (assoc all-passing-results target-id {:status :fail :error :injected})
                                              all-passing-results)
                                   dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths subset
                                         :scenario-results scen-res
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (seq req-ids)
                                    (if inject-fail?
                                      (and (false? (:promote? dec))
                                           (boolean (some #{target-id} (:failed-scenarios dec))))
                                      (and (= 1.0 (:diff-coverage dec))
                                           (true? (:promote? dec)))))))
               :seed 20261225)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave40-diff-paths-mapped-and-non-vacuous-test
  (testing "Wave 40 diff paths (spend_dac, core/record, bridge/fx, crypto/pqc, memento/*, rpc/pipeline, statusz_dashboard) map cleanly with diff-coverage == 1.0 and block on failure"
    (let [w40-paths ["src/bitecho/bridge/fx.cljc"
                     "src/bitecho/browser_main.cljs"
                     "src/bitecho/config.cljc"
                     "src/bitecho/core/data.cljc"
                     "src/bitecho/core/mesh.cljc"
                     "src/bitecho/core/record.cljc"
                     "src/bitecho/core/record_codec.cljc"
                     "src/bitecho/crypto/pqc.cljc"
                     "src/bitecho/economy/cell_shadow.cljc"
                     "src/bitecho/economy/spend_dac.cljc"
                     "src/bitecho/hub/federation.cljc"
                     "src/bitecho/index/datalog.cljc"
                     "src/bitecho/index/statusz_dashboard.cljc"
                     "src/bitecho/light_node/runtime.cljc"
                     "src/bitecho/memento/circles.cljc"
                     "src/bitecho/memento/rolodex.cljc"
                     "src/bitecho/observability/core.cljc"
                     "src/bitecho/rpc/pipeline.cljc"
                     "src/bitecho/shell/browser.cljc"
                     "src/bitecho/shell/light_node_shared.cljc"
                     "src/bitecho/transport/rpc.cljc"]
          res (tc/quick-check
               40
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements w40-paths)))
                              inject-fail? gen/boolean]
                             (let [req-ids (sg/required-scenarios-for-paths subset)
                                   target-id (first req-ids)
                                   scen-res (if (and inject-fail? target-id)
                                              (assoc all-passing-results target-id {:status :fail :error :injected})
                                              all-passing-results)
                                   dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths subset
                                         :scenario-results scen-res
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (seq req-ids)
                                    (if inject-fail?
                                      (and (false? (:promote? dec))
                                           (boolean (some #{target-id} (:failed-scenarios dec))))
                                      (and (= 1.0 (:diff-coverage dec))
                                           (true? (:promote? dec)))))))
               :seed 2026122502)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave41-diff-paths-mapped-and-non-vacuous-test
  (testing "Wave 41 diff paths (cache/core, economy/attestation, economy/rollup, index/tracker, physics/receipt, relay, envelope_v2) map cleanly with diff-coverage == 1.0 and block on failure"
    (let [w41-paths ["src/bitecho/browser_main.cljs"
                     "src/bitecho/cache/core.cljc"
                     "src/bitecho/config/flags.cljc"
                     "src/bitecho/core/protocol/relay.cljc"
                     "src/bitecho/economy/attestation.cljc"
                     "src/bitecho/economy/rollup.cljc"
                     "src/bitecho/full_node_main.cljs"
                     "src/bitecho/index/tracker.cljc"
                     "src/bitecho/node_main.cljs"
                     "src/bitecho/physics/receipt.cljc"
                     "src/bitecho/rpc/envelope_v2.cljc"
                     "src/bitecho/shell/browser.cljc"
                     "src/bitecho/shell/light_node.clj"
                     "src/bitecho/shell/light_node_shared.cljc"
                     "src/bitecho/transport/peer_rpc.cljc"]
          res (tc/quick-check
               40
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements w41-paths)))
                              inject-fail? gen/boolean]
                             (let [req-ids (sg/required-scenarios-for-paths subset)
                                   target-id (first req-ids)
                                   scen-res (if (and inject-fail? target-id)
                                              (assoc all-passing-results target-id {:status :fail :error :injected})
                                              all-passing-results)
                                   dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths subset
                                         :scenario-results scen-res
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (seq req-ids)
                                    (if inject-fail?
                                      (and (false? (:promote? dec))
                                           (boolean (some #{target-id} (:failed-scenarios dec))))
                                      (and (= 1.0 (:diff-coverage dec))
                                           (true? (:promote? dec)))))))
               :seed 2026122503)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-wave42-diff-paths-mapped-and-non-vacuous-test
  (testing "Wave 42 diff paths (crypto, governance/integrity, index/entity_envelope, rpc/service_gateway, webauthn, bootstrap_codec, discovery) map cleanly with diff-coverage == 1.0 and block on failure"
    (let [w42-paths ["src/bitecho/browser_main.cljs"
                     "src/bitecho/core/infra.cljc"
                     "src/bitecho/crypto.cljc"
                     "src/bitecho/deploy/core.cljc"
                     "src/bitecho/governance/integrity.cljc"
                     "src/bitecho/index/entity_envelope.cljc"
                     "src/bitecho/rpc/service_gateway.cljc"
                     "src/bitecho/shell/bootstrap_codec.cljc"
                     "src/bitecho/shell/browser.cljc"
                     "src/bitecho/shell/discovery.clj"
                     "src/bitecho/webauthn.cljc"]
          res (tc/quick-check
               40
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements w42-paths)))
                              inject-fail? gen/boolean]
                             (let [req-ids (sg/required-scenarios-for-paths subset)
                                   target-id (first req-ids)
                                   scen-res (if (and inject-fail? target-id)
                                              (assoc all-passing-results target-id {:status :fail :error :injected})
                                              all-passing-results)
                                   dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths subset
                                         :scenario-results scen-res
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (seq req-ids)
                                    (if inject-fail?
                                      (and (false? (:promote? dec))
                                           (boolean (some #{target-id} (:failed-scenarios dec))))
                                      (and (= 1.0 (:diff-coverage dec))
                                           (true? (:promote? dec)))))))
               :seed 2026122504)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-gate-a-wave49b-and-c1b-live-paths-diff-coverage-test
  (testing "Batched Gate G-A (Wave 49b) + GATE-C1B-LIVE src paths (including shell/agent_sim.clj) map cleanly with diff-coverage == 1.0 and block on failure"
    (let [ga-paths ["src/bitecho/bridge/htlc.cljc"
                    "src/bitecho/browser_cli.cljc"
                    "src/bitecho/browser_main.cljs"
                    "src/bitecho/config/flags.cljc"
                    "src/bitecho/core/data.cljc"
                    "src/bitecho/core/infra.cljc"
                    "src/bitecho/core/mesh.cljc"
                    "src/bitecho/core/protocol/faucet.cljc"
                    "src/bitecho/core/protocol/relay.cljc"
                    "src/bitecho/economy/cell_shadow.cljc"
                    "src/bitecho/fressian.cljc"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/hub/dispatch.cljc"
                    "src/bitecho/hub/economy.cljc"
                    "src/bitecho/hub/ops.cljc"
                    "src/bitecho/hub/persistence.cljc"
                    "src/bitecho/hub/sync.cljc"
                    "src/bitecho/hub/wire_ingress.cljc"
                    "src/bitecho/kernel.cljc"
                    "src/bitecho/light_node/args.cljc"
                    "src/bitecho/light_node/cli.cljc"
                    "src/bitecho/light_node/runtime.cljc"
                    "src/bitecho/node_main.cljs"
                    "src/bitecho/rpc/envelope_v2.cljc"
                    "src/bitecho/schema.cljc"
                    "src/bitecho/shell/agent_sim.clj"
                    "src/bitecho/shell/browser.cljc"
                    "src/bitecho/shell/http.clj"
                    "src/bitecho/shell/identity.clj"
                    "src/bitecho/shell/identity_shared.cljc"
                    "src/bitecho/shell/light_node.clj"
                    "src/bitecho/shell/light_node_shared.cljc"
                    "src/bitecho/shell/mesh.clj"
                    "src/bitecho/shell/server_shared.cljc"
                    "src/bitecho/state_machine.cljc"
                    "src/bitecho/status/core.cljc"
                    "src/bitecho/transport/rpc.cljc"]
          res (tc/quick-check
               50
               (prop/for-all [subset (gen/not-empty (gen/vector (gen/elements ga-paths)))
                              inject-fail? gen/boolean]
                             (let [req-ids (sg/required-scenarios-for-paths subset)
                                   target-id (first req-ids)
                                   scen-res (if (and inject-fail? target-id)
                                              (assoc all-passing-results target-id {:status :fail :error :injected})
                                              all-passing-results)
                                   dec (sg/evaluate-soak-gate
                                        {:mode :devnet
                                         :touched-paths subset
                                         :scenario-results scen-res
                                         :twin-review {:status :pass :personas 3}
                                         :telemetry healthy-telemetry
                                         :elapsed-min 20
                                         :elapsed-epochs 120})]
                               (and (seq req-ids)
                                    (if inject-fail?
                                      (and (false? (:promote? dec))
                                           (boolean (some #{target-id} (:failed-scenarios dec))))
                                      (and (= 1.0 (:diff-coverage dec))
                                           (true? (:promote? dec)))))))
               :seed 2026122605)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-gate0-9-bucket-cell-conservation-and-mode-safety-test
  (testing "Safety Gate 0 (N1/N2/N3a): 9-bucket Cell conservation (incl. :htlc ECHO) passes iff lhs == rhs, mode is :active-cutover when cells > 0, and cap/conservation errors == 0"
    (let [res (tc/quick-check
               60
               (prop/for-all [liquid (gen/choose 0 500000)
                              escrows (gen/choose 0 200000)
                              bounties (gen/choose 0 200000)
                              vaults (gen/choose 0 1000000)
                              rollup (gen/choose 0 200000)
                              htlc (gen/choose 1 200000)
                              root-unalloc (gen/choose 0 500000)
                              burned (gen/choose 0 100000)
                              sunset-burned (gen/choose 0 50000)
                              active-cells (gen/choose 1 64)
                              fault (gen/elements [:none
                                                   :omit-htlc-drift
                                                   :disabled-with-nonempty-cells
                                                   :conservation-error-nonzero
                                                   :divergence-nonzero
                                                   :unhealthy])]
                             (let [total (+ liquid escrows bounties vaults rollup htlc root-unalloc burned sunset-burned)
                                   base {:mode :active-cutover
                                         :healthy? true
                                         :active-cells active-cells
                                         :divergence-count 0
                                         :conservation-error-count 0
                                         :buckets {:liquid liquid
                                                   :escrows escrows
                                                   :bounties bounties
                                                   :vaults vaults
                                                   :rollup-escrows rollup
                                                   :htlc htlc
                                                   :root-unallocated root-unalloc
                                                   :total-burned burned
                                                   :sunset-custody-burned sunset-burned}
                                         :genesis-plus-minted total}
                                   sample (case fault
                                            :none base
                                            :omit-htlc-drift (assoc-in base [:buckets :htlc] 0)
                                            :disabled-with-nonempty-cells (assoc base :mode :disabled)
                                            :conservation-error-nonzero (assoc base :conservation-error-count 1)
                                            :divergence-nonzero (assoc base :divergence-count 1)
                                            :unhealthy (assoc base :healthy? false))
                                   ev (sg/evaluate-gate0-cell-conservation sample)]
                               (if (= :none fault)
                                 (and (true? (:ok? ev))
                                      (empty? (:breaches ev))
                                      (= total (:lhs ev) (:rhs ev)))
                                 (and (false? (:ok? ev))
                                      (seq (:breaches ev))))))
               :seed 2026122701)]
      (is (:pass? res) (pr-str res))))
  (testing "check-telemetry-ceilings fails closed when :cell-shadow-mode is :disabled while :cell-shadow-active-cells > 0 (N1)"
    (is (some #{:cell-mode-disabled-with-live-cells}
              (sg/check-telemetry-ceilings
               (assoc healthy-telemetry
                      :cell-shadow-mode "disabled"
                      :cell-shadow-active-cells 13))))
    (is (empty?
         (sg/check-telemetry-ceilings
          (assoc healthy-telemetry
                 :cell-shadow-active? true
                 :cell-shadow-mode "active-cutover"
                 :cell-shadow-active-cells 13
                 :cell-shadow-divergences 0
                 :cell-shadow-conservation-errors 0
                 :cell-shadow-puzzle-cid-drifts 0
                 :cell-shadow-mirror-errors 0))))))

(deftest prop-bip081-sc6-idle-cpu-lag-regression-guard-test
  (testing "BIP-081 §6 SC-6 pure idle-CPU & event-loop-lag regression evaluator passes iff non-empty, all reachable, numeric, CPU <= 25%, and lag p95 <= 50ms"
    (let [sample-gen (gen/let [ok? (gen/elements [true true true false])
                               cpu (gen/elements [5.0 12.5 24.9 25.0 25.1 84.9 92.5 nil])
                               lag (gen/elements [1.0 18.0 49.9 50.0 50.1 2993.0 3234.0 nil])
                               relay (gen/elements ["https://ns1.bitecho.org"
                                                    "https://ns2.bitecho.org"
                                                    "https://ns3.bitecho.org"])]
                       {:relay relay
                        :ok? ok?
                        :cpu-usage-pct cpu
                        :event-loop-lag-p95-ms lag})
          res (tc/quick-check
               100
               (prop/for-all [samples (gen/vector sample-gen 0 4)]
                             (let [ev (sg/evaluate-idle-cpu-lag-regression {:samples samples})
                                   max-cpu (:max-cpu-usage-pct sg/idle-cpu-lag-ceilings)
                                   max-lag (:max-event-loop-lag-p95-ms sg/idle-cpu-lag-ceilings)
                                   sample-ok? (fn [s]
                                                (and (true? (:ok? s))
                                                     (number? (:cpu-usage-pct s))
                                                     (number? (:event-loop-lag-p95-ms s))
                                                     (<= (double (:cpu-usage-pct s)) max-cpu)
                                                     (<= (double (:event-loop-lag-p95-ms s)) max-lag)))
                                   expect-ok? (boolean (and (seq samples) (every? sample-ok? samples)))]
                               (and (= expect-ok? (:ok? ev))
                                    (= (not expect-ok?) (boolean (seq (:breaches ev)))))))
               :seed 2027010101)]
      (is (:pass? res) (pr-str res))))

  (testing "Reproduces BIP-081 W6/W7 82-93% idle-CPU / ~3000ms lag regression (FAIL) vs clean W4/W5 baseline (PASS)"
    (let [w6-regression (sg/evaluate-idle-cpu-lag-regression
                         {:samples [{:relay "https://ns1.bitecho.org" :ok? true :cpu-usage-pct 92.5 :event-loop-lag-p95-ms 3234.0}
                                    {:relay "https://ns2.bitecho.org" :ok? true :cpu-usage-pct 81.5 :event-loop-lag-p95-ms 2995.0}
                                    {:relay "https://ns3.bitecho.org" :ok? true :cpu-usage-pct 84.9 :event-loop-lag-p95-ms 2993.0}]})
          w5-clean (sg/evaluate-idle-cpu-lag-regression
                    {:samples [{:relay "https://ns1.bitecho.org" :ok? true :cpu-usage-pct 12.0 :event-loop-lag-p95-ms 25.0}
                               {:relay "https://ns2.bitecho.org" :ok? true :cpu-usage-pct 11.0 :event-loop-lag-p95-ms 17.0}
                               {:relay "https://ns3.bitecho.org" :ok? true :cpu-usage-pct 10.0 :event-loop-lag-p95-ms 15.0}]})]
      (is (false? (:ok? w6-regression)))
      (is (some #{:idle-cpu-exceeded} (:breaches w6-regression)))
      (is (some #{:idle-lag-p95-exceeded} (:breaches w6-regression)))
      (is (= 3 (count (:offenders w6-regression))))
      (is (true? (:ok? w5-clean)))
      (is (empty? (:breaches w5-clean)))
      (is (empty? (:offenders w5-clean)))))

  (testing "check-telemetry-ceilings fails closed when :cpu-usage-pct > 25.0 and scenario-registry includes :s-idle-cpu-lag-regression"
    (is (some #{:idle-cpu-usage-exceeded}
              (sg/check-telemetry-ceilings (assoc healthy-telemetry :cpu-usage-pct 82.0))))
    (is (empty?
         (sg/check-telemetry-ceilings (assoc healthy-telemetry :cpu-usage-pct 18.0))))
    (is (contains? sg/scenario-registry :s-idle-cpu-lag-regression))))
