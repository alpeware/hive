(ns bitecho.hive.gate2-scenarios-test
  "Strict TDD generative & model-based command-sequence tests (`AGENTS.md` Rules 1, 2, 4, 5, 6)
   for the Gate 2 Scenario-Based Soak Pack (`G2-SIM-1`, `G2-SIM-2`, `G2-LIVE-1`, `G2-LIVE-2`,
   `S-LN-RECYCLE`, `S-INFRA-ROLL`, and `30m`/`>=180`-epoch post-roll shadow tail)."
  (:require [bitecho.hive.gate2-scenarios :as g2]
            #?(:clj [bitecho.hive.scenarios.gate2-pin-soak :as runner])
            #?(:clj [bitecho.hive.soak-gate :as sg])
            #?(:clj [clojure.set :as set])
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

#?(:clj
   (deftest sc1-gate2-scenarios-purity-test
     (testing "SC-1: src/bitecho/hive/gate2_scenarios.cljc has 0 atoms, 0 wall-clock calls, 0 unseeded rand calls"
       (let [src (slurp "src/bitecho/hive/gate2_scenarios.cljc")]
         (is (not (re-find #"\(\s*atom\b|\(\s*swap!\b|\(\s*reset!\b" src)))
         (is (not (re-find #"System/currentTimeMillis|System/nanoTime|js/Date\.now|\.now\s+js/Date" src)))
         (is (not (re-find #"\(\s*rand\b|\(\s*rand-int\b|\(\s*rand-nth\b" src)))))))

(deftest prop-g2-sim-1-ttl-unpin-and-tier-saturation-test
  (testing "G2-SIM-1: Sliding 10,080-epoch TTL, --envelope-v2-unpin-epoch kill-switch, and Tier A (<=256) / Tier B (<=4,096) saturation invariants"
    (let [mostly-true (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
          mostly-zero (gen/frequency [[4 (gen/return 0)] [1 (gen/choose 1 3)]])
          res (tc/quick-check
               80
               (prop/for-all [active-survived? mostly-true
                              idle-expired? mostly-true
                              unpin-cleared? mostly-true
                              post-unpin-downgrades mostly-zero
                              tier-a-before (gen/choose 1 32)
                              tier-a-evicted? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
                              tier-b-cap (gen/return 4096)
                              tier-b-after (gen/frequency [[4 (gen/return 4096)] [1 (gen/choose 4097 4105)]])
                              order-drift mostly-zero]
                             (let [tier-a-after (if tier-a-evicted? (dec tier-a-before) tier-a-before)
                                   ev (g2/evaluate-ttl-unpin-and-saturation
                                       {:ttl-epochs 10080
                                        :active-peer-survived-ttl? active-survived?
                                        :idle-peer-expired-after-ttl? idle-expired?
                                        :unpin-switch-cleared-le-epoch? unpin-cleared?
                                        :post-unpin-downgrade-count post-unpin-downgrades
                                        :tier-a-before tier-a-before
                                        :tier-a-after tier-a-after
                                        :tier-b-max tier-b-cap
                                        :tier-b-count tier-b-after
                                        :tier-b-order-count (+ tier-b-after order-drift)})
                                   expected-ok? (and active-survived?
                                                     idle-expired?
                                                     unpin-cleared?
                                                     (zero? post-unpin-downgrades)
                                                     (= tier-a-before tier-a-after)
                                                     (<= tier-b-after tier-b-cap)
                                                     (zero? order-drift))]
                               (= expected-ok? (:ok? ev))))
               :seed 2026122510)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-g2-sim-2-alias-and-d5-matrix-test
  (testing "G2-SIM-2 (Wave 49 post-D5 deletion): Findings A (full-node/light-node/browser rotated alias correlation) + D5 hard-deletion (BOTH v1 gossip and v1 unicast from pinned v2 peer trigger downgrade detection; mixed_subnet_v1_gossip_allowed == 0) + Authenticate-Before-Pin"
    (let [res (tc/quick-check
               80
               (prop/for-all [unauth-v2-pins (gen/frequency [[3 (gen/return 0)] [1 (gen/return 1)]])
                              unauth-v1-downgrades (gen/frequency [[3 (gen/return 0)] [1 (gen/return 1)]])
                              fn-unicast-dg (gen/frequency [[3 (gen/choose 1 2)] [1 (gen/return 0)]])
                              ln-unicast-dg (gen/frequency [[3 (gen/choose 1 2)] [1 (gen/return 0)]])
                              br-unicast-dg (gen/frequency [[3 (gen/choose 1 2)] [1 (gen/return 0)]])
                              d5-gossip-dg (gen/frequency [[3 (gen/choose 1 2)] [1 (gen/return 0)]])
                              d5-gossip-counted (gen/frequency [[3 (gen/return 0)] [1 (gen/choose 1 2)]])]
                             (let [ev (g2/evaluate-alias-and-d5-matrix
                                       {:unauth-v2-pins unauth-v2-pins
                                        :unauth-v1-downgrades unauth-v1-downgrades
                                        :shells {:full-node {:rotated-unicast-downgrades fn-unicast-dg
                                                             :d5-mixed-gossip-downgrades d5-gossip-dg
                                                             :d5-mixed-gossip-observed d5-gossip-counted}
                                                 :light-node {:rotated-unicast-downgrades ln-unicast-dg
                                                              :d5-mixed-gossip-downgrades d5-gossip-dg
                                                              :d5-mixed-gossip-observed d5-gossip-counted}
                                                 :browser {:rotated-unicast-downgrades br-unicast-dg
                                                           :d5-mixed-gossip-downgrades d5-gossip-dg
                                                           :d5-mixed-gossip-observed d5-gossip-counted}}})
                                   expected-ok? (and (zero? unauth-v2-pins)
                                                     (zero? unauth-v1-downgrades)
                                                     (pos? fn-unicast-dg)
                                                     (pos? ln-unicast-dg)
                                                     (pos? br-unicast-dg)
                                                     (pos? d5-gossip-dg)
                                                     (zero? d5-gossip-counted))]
                               (= expected-ok? (:ok? ev))))
               :seed 2026122511)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-g2-live-1-persist-fault-and-ln-recycle-command-sequence-test
  (testing "Rule 1 + Rule 4 + Rule 5 model-based command-sequence test for G2-LIVE-1 + S-LN-RECYCLE (incl. stale-generation callbacks, corrupt disk files, fsync failure injection, M1 flip-off non-resurrection, and P-UPD-1 hot swap)"
    (let [cmd-gen (gen/one-of
                   [(gen/fmap (fn [p] {:type :pin-peer :peer p}) (gen/elements ["echp1-a" "echp1-b" "echp1-c" "echp1-d"]))
                    (gen/return {:type :flush-persist-ok})
                    (gen/return {:type :flush-persist-fail :error "enospc-injected"})
                    (gen/fmap (fn [delta] {:type :persist-ack :gen-delta delta}) (gen/elements [-2 -1 0]))
                    (gen/return {:type :clean-restart})
                    (gen/return {:type :corrupt-file-restart})
                    (gen/return {:type :flip-off-restart})
                    (gen/return {:type :flip-on-restart})
                    (gen/return {:type :ln-container-recycle})
                    (gen/return {:type :p-upd-1-hot-swap})])
          res (tc/quick-check
               80
               (prop/for-all [cmds (gen/not-empty (gen/vector cmd-gen 1 25))]
                             (let [s0 (g2/init-pin-persist-shell {:pin-persist? true})
                                   final
                                   (reduce
                                    (fn [{:keys [st model-disk model-pins pin-on? gen stale-expected err-expected ok?]} raw-cmd]
                                      (if-not ok?
                                        {:ok? false}
                                        (let [cmd (if (= :persist-ack (:type raw-cmd))
                                                    {:type :persist-ack
                                                     :generation (max 0 (+ gen (:gen-delta raw-cmd)))
                                                     :pins model-pins}
                                                    (assoc raw-cmd :generation gen))
                                              [st' fx] (g2/transition-pin-persist-shell st cmd)
                                              diag-codes (set (keep #(when (= :diagnose (:effect %)) (:reason %)) fx))]
                                          (case (:type cmd)
                                            :pin-peer
                                            (let [exp-pins (if pin-on? (conj model-pins (:peer cmd)) model-pins)]
                                              {:st st' :model-disk model-disk :model-pins exp-pins :pin-on? pin-on?
                                               :gen (:generation st') :stale-expected stale-expected :err-expected err-expected
                                               :ok? (= exp-pins (:pins st'))})

                                            :flush-persist-ok
                                            (let [exp-disk (if pin-on? model-pins model-disk)]
                                              {:st st' :model-disk exp-disk :model-pins model-pins :pin-on? pin-on?
                                               :gen (:generation st') :stale-expected stale-expected :err-expected err-expected
                                               :ok? (= exp-disk (:persisted st'))})

                                            :flush-persist-fail
                                            {:st st' :model-disk model-disk :model-pins model-pins :pin-on? pin-on?
                                             :gen (:generation st') :stale-expected stale-expected :err-expected (inc err-expected)
                                             :ok? (and (= model-disk (:persisted st'))
                                                       (contains? diag-codes :shadow-pin-persist-failed))}

                                            :persist-ack
                                            (let [stale? (< (:generation cmd) gen)]
                                              {:st st'
                                               :model-disk (if (and (not stale?) pin-on?) (:pins cmd) model-disk)
                                               :model-pins model-pins
                                               :pin-on? pin-on?
                                               :gen (:generation st')
                                               :stale-expected (if stale? (inc stale-expected) stale-expected)
                                               :err-expected err-expected
                                               :ok? (if stale?
                                                      (and (= (dissoc st :diagnostics) (dissoc st' :diagnostics))
                                                           (contains? diag-codes :ignored-stale))
                                                      true)})

                                            :clean-restart
                                            (let [hydrated (if pin-on? model-disk #{})]
                                              {:st st' :model-disk model-disk :model-pins hydrated :pin-on? pin-on?
                                               :gen (:generation st') :stale-expected stale-expected :err-expected err-expected
                                               :ok? (and (> (:generation st') gen)
                                                         (= hydrated (:pins st')))})

                                            :corrupt-file-restart
                                            {:st st' :model-disk #{} :model-pins #{} :pin-on? pin-on?
                                             :gen (:generation st') :stale-expected stale-expected :err-expected (inc err-expected)
                                             :ok? (and (> (:generation st') gen)
                                                       (empty? (:pins st'))
                                                       (= :running (:phase st'))
                                                       (contains? diag-codes :shadow-pin-corrupt-hydrated-empty))}

                                            :flip-off-restart
                                            {:st st' :model-disk model-disk :model-pins #{} :pin-on? false
                                             :gen (:generation st') :stale-expected stale-expected :err-expected err-expected
                                             :ok? (and (> (:generation st') gen)
                                                       (empty? (:pins st'))
                                                       (false? (:pin-persist? st')))}

                                            :flip-on-restart
                                            {:st st' :model-disk model-disk :model-pins model-disk :pin-on? true
                                             :gen (:generation st') :stale-expected stale-expected :err-expected err-expected
                                             :ok? (and (> (:generation st') gen)
                                                       (= model-disk (:pins st'))
                                                       (true? (:pin-persist? st')))}

                                            (:ln-container-recycle :p-upd-1-hot-swap)
                                            (let [exp-disk (if pin-on? model-pins model-disk)
                                                  hydrated (if pin-on? exp-disk #{})]
                                              {:st st' :model-disk exp-disk :model-pins hydrated :pin-on? pin-on?
                                               :gen (:generation st') :stale-expected stale-expected :err-expected err-expected
                                               :ok? (and (> (:generation st') gen)
                                                         (= hydrated (:pins st')))})))))
                                    {:st s0 :model-disk #{} :model-pins #{} :pin-on? true :gen 1 :stale-expected 0 :err-expected 0 :ok? true}
                                    cmds)]
                               (and (true? (:ok? final))
                                    (= (:stale-expected final)
                                       (long (get-in final [:st :diagnostics :ignored-stale] 0))))))
               :seed 2026122512)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-g2-live-2-positive-and-negative-downgrade-probe-test
  (testing "G2-LIVE-2 (Wave 49 post-D5 deletion): Ephemeral rotated probe must trigger >= +1 downgrade on BOTH v1 gossip and v1 unicast with matching 16-char hash, and 0 unexpected downgrades on real peers"
    (let [res (tc/quick-check
               80
               (prop/for-all [rx-v2-delta (gen/frequency [[3 (gen/choose 1 3)] [1 (gen/return 0)]])
                              d5-gossip-dg-delta (gen/frequency [[3 (gen/choose 1 2)] [1 (gen/return 0)]])
                              unicast-dg-delta (gen/frequency [[3 (gen/choose 1 2)] [1 (gen/return 0)]])
                              hash-matches? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                              legit-peer-dg (gen/frequency [[3 (gen/return 0)] [1 (gen/return 1)]])]
                             (let [exp-hash "0123456789abcdef"
                                   got-hash (if hash-matches? exp-hash "fedcba9876543210")
                                   ev (g2/evaluate-live-downgrade-probe
                                       {:ephemeral-v2-rx-delta rx-v2-delta
                                        :ephemeral-d5-gossip-downgrade-delta d5-gossip-dg-delta
                                        :ephemeral-unicast-downgrade-delta unicast-dg-delta
                                        :expected-peer-hash exp-hash
                                        :observed-last-downgrade-peer-hash got-hash
                                        :legitimate-peers-downgrade-delta legit-peer-dg})
                                   expected-ok? (and (pos? rx-v2-delta)
                                                     (pos? d5-gossip-dg-delta)
                                                     (pos? unicast-dg-delta)
                                                     hash-matches?
                                                     (zero? legit-peer-dg))]
                               (= expected-ok? (:ok? ev))))
               :seed 2026122513)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-s-infra-roll-and-30m-shadow-tail-test
  (testing "S-INFRA-ROLL + 30m/>=180-epoch post-roll shadow tail"
    (let [res (tc/quick-check
               80
               (prop/for-all [persisted-before (gen/choose 2 8)
                              lost-pin? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
                              skew (gen/frequency [[4 (gen/choose 0 2)] [1 (gen/choose 3 5)]])
                              http-5xx (gen/frequency [[4 (gen/return 0)] [1 (gen/return 1)]])
                              unpin-ms (gen/frequency [[4 (gen/choose 500 59000)] [1 (gen/choose 60001 75000)]])
                              unpin-cleared? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
                              elapsed-min (gen/frequency [[4 (gen/choose 30 45)] [1 (gen/choose 10 29)]])
                              elapsed-epochs (gen/frequency [[4 (gen/choose 180 260)] [1 (gen/choose 60 179)]])
                              legit-dg (gen/frequency [[4 (gen/return 0)] [1 (gen/return 1)]])
                              lag-p95 (gen/frequency [[4 (gen/choose 10 95)] [1 (gen/choose 101 140)]])
                              pin-enforce? (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]])
                              cell-active? (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]])]
                             (let [persisted-after (if lost-pin? (dec persisted-before) persisted-before)
                                   ev (g2/evaluate-infra-roll-and-shadow-tail
                                       {:persisted-before-restart persisted-before
                                        :persisted-after-restart persisted-after
                                        :epoch-skew skew
                                        :http-5xx-count http-5xx
                                        :unpin-rollback-elapsed-ms unpin-ms
                                        :unpin-rollback-cleared? unpin-cleared?
                                        :tail-elapsed-min elapsed-min
                                        :tail-elapsed-epochs elapsed-epochs
                                        :tail-legitimate-downgrades legit-dg
                                        :telemetry {:state-save-p95-ms 12.0
                                                    :event-loop-lag-p95-ms (double lag-p95)
                                                    :heap-used-mib 96.0
                                                    :sc4-errors 0
                                                    :halt-errors 0
                                                    :unhandled-restarts 0
                                                    :stalled? false
                                                    :cell-shadow-active? cell-active?}
                                        :pin-enforce-enabled? pin-enforce?})
                                   expected-ok? (and (>= persisted-after persisted-before)
                                                     (<= skew 2)
                                                     (zero? http-5xx)
                                                     (<= unpin-ms 60000)
                                                     unpin-cleared?
                                                     (>= elapsed-min 30)
                                                     (>= elapsed-epochs 180)
                                                     (zero? legit-dg)
                                                     (<= lag-p95 100)
                                                     (not pin-enforce?)
                                                     (not cell-active?))]
                               (= expected-ok? (:ok? ev))))
               :seed 2026122514)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-gate2-exit-readiness-test
  (testing "evaluate-gate2-exit-readiness passes iff all 6 Gate 2 scenarios pass with 0 hard-hold violations, and ALWAYS keeps :simon-go-still-required? true"
    (let [res (tc/quick-check
               60
               (prop/for-all [drop-sid (gen/one-of [(gen/return nil) (gen/elements g2/required-scenario-ids)])
                              fail-sid (gen/one-of [(gen/return nil) (gen/elements g2/required-scenario-ids)])
                              hold-viol? gen/boolean]
                             (let [base (into {} (map (fn [k] [k {:status :pass}]) g2/required-scenario-ids))
                                   scen (cond-> base
                                          fail-sid (assoc fail-sid {:status :fail})
                                          drop-sid (dissoc drop-sid))
                                   holds (if hold-viol? [:hard-hold-pin-enforce-enabled] [])
                                   ev (g2/evaluate-gate2-exit-readiness
                                       {:candidate-sha "abc1234"
                                        :scenario-results scen
                                        :hard-hold-violations holds})
                                   expected-ready? (and (nil? drop-sid) (nil? fail-sid) (not hold-viol?))]
                               (and (= expected-ready? (:ready-for-gate3-review? ev))
                                    (true? (:simon-go-still-required? ev)))))
               :seed 2026122515)]
      (is (:pass? res) (pr-str res)))))

#?(:clj
   (deftest behavioral-g2-sim1-sim2-live1-and-flag-inventory-test
     (testing "Live behavioral G2-SIM-1, G2-SIM-2 (Findings A+B + frozen build-gossip-envelope + :bitecho/type shadowing across 3 shells, 24 scenarios in soak_gate), and G2-LIVE-1 + S-LN-RECYCLE execute GREEN against Wave 45 bitecho"
       (let [r-sim1 (runner/run-g2-sim-1-ttl-unpin-saturation!)
             r-sim2 (runner/run-g2-sim-2-alias-and-d5-matrix!)
             r-live1 (runner/run-g2-live-1-persist-fault-and-ln-recycle!)]
         (is (= 24 (count sg/scenario-registry)))
         (is (contains? sg/scenario-registry :s-g2-sim-2-alias-and-d5-matrix))
         (is (contains? sg/scenario-registry :s-idle-cpu-lag-regression))
         (is (= :pass (:status r-sim1)) (pr-str r-sim1))
         (is (= :pass (:status r-sim2)) (pr-str r-sim2))
         (is (true? (:ok? r-live1)) (pr-str r-live1))
         (is (= :pass (get-in r-live1 [:g2-live-1 :status])))
         (is (= :pass (get-in r-live1 [:s-ln-recycle :status])))))

     (testing "Rule 6 CLI flag-inventory: every flag in cli-flag-inventory parses cleanly and unknown flags fail closed"
       (let [ok-res (runner/parse-cli-args ["--candidate-sha" "072f0c9"
                                            "--live-probe-relay-url" "https://ns3.bitecho.org"
                                            "--tail-elapsed-min" "32.5"
                                            "--tail-elapsed-epochs" "195"
                                            "--unpin-drill-ms" "4200"
                                            "--unpin-drill-cleared"
                                            "--persisted-before-restart" "5"
                                            "--persisted-after-restart" "5"
                                            "--out" "/tmp/g2-report.edn"])
             bad-res (runner/parse-cli-args ["--unknown-bogus-flag"])
             missing-val (runner/parse-cli-args ["--tail-elapsed-min" "--out"])]
         (is (= 9 (count runner/cli-flag-inventory)))
         (is (true? (:ok? ok-res)) (pr-str ok-res))
         (is (= "072f0c9" (get-in ok-res [:opts :candidate-sha])))
         (is (= "https://ns3.bitecho.org" (get-in ok-res [:opts :live-probe-relay-url])))
         (is (= 195 (get-in ok-res [:opts :tail-elapsed-epochs])))
         (is (false? (:ok? bad-res)))
         (is (= :unknown-cli-flag (:error bad-res)))
         (is (false? (:ok? missing-val)))
         (is (= :missing-cli-flag-value (:error missing-val)))
         (let [runner-src (slurp "src/bitecho/hive/scenarios/gate2_pin_soak.clj")
               src-flags (set (map second (re-seq #"\"(--[a-z][a-z0-9-]*)\"" runner-src)))]
           (is (= (set runner/cli-flag-inventory) src-flags)
               (str "Uninventoried flags: " (set/difference src-flags (set runner/cli-flag-inventory)))))))))
