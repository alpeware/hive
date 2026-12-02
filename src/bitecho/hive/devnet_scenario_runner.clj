(ns bitecho.hive.devnet-scenario-runner
  "Live Devnet Mealy Agent Scenario Runner (Simon Overnight Commission, `Axiom seq 1035`).

   Executes S1–S5 LIVE against a running Bitecho light-node daemon using real
   `alpeware/mealy` declarative agent graphs bound to Hive's `:net/bitecho`
   adapter (`bitecho.hive.bindings/make-bitecho-ctl-handler`), zero mocks,
   and emits a structured EDN receipt + defect log."
  (:gen-class)
  (:require [bitecho.hive.bindings :as bindings]
            [bitecho.hive.devnet-scenarios :as ds]
            [clojure.pprint :as pp]
            [mealy.graph.binder :as binder]
            [mealy.graph.runtime :as runtime]))

(defn run-live-mealy-scenarios!
  "Runs the S1–S5 live devnet Mealy agent scenario suite against `state-dir`
   (a live Bitecho light-node daemon with `control.json`), plus the real-protocol
   pure verifiers (`S1` fractal tree, `S2` custom sub-currency, `S3` SCI puzzle,
   `S4` vaults + BIP-031 spend-DAC) and live escrow/bounty/DAC probes."
  [{:keys [state-dir run-id peer-pubkey]
    :or {state-dir (str (System/getProperty "user.home") "/.bitecho/light-node")
         run-id "night-shift-20261202"}}]
  (let [ctl-fn (fn [cmd-map]
                 (bindings/run-bitecho-ctl-json! {:state-dir state-dir :timeout-ms 15000} cmd-map))
        handler (bindings/make-bitecho-ctl-handler {:state-dir state-dir
                                                    :ctl-json-fn ctl-fn})
        fractal-levels (ds/build-fractal-subnet-paths run-id 3)
        subcurrency-sid (str "subcurrency.night-shift." run-id)
        cap-id (str "night-shift/mealy-verifier-" run-id)
        ;; 1. Execute real Mealy declarative agent graph over :net/bitecho (S1, S2, S3, S5)
        graph (ds/build-mealy-scenario-graph {:run-id run-id
                                              :fractal-levels fractal-levels
                                              :subcurrency-subnet subcurrency-sid
                                              :capability-id cap-id
                                              :puzzle-source ds/default-night-shift-puzzle-source})
        dev-ast [:device {:id :vector-live-devnet-device}
                 [:cap {:id :storage-cas :type :storage/cas}]
                 [:cap {:id :bitecho-net
                        :type :net/bitecho
                        :subnet-id (first fractal-levels)
                        :min-balance bindings/DEFAULT-MIN-BALANCE
                        :balance 400000
                        :handler-fn handler}]]
        dev-inst (binder/compile-device dev-ast)
        bound (binder/bind-agent graph dev-inst {})
        mealy-res (-> bound
                      (runtime/enqueue-input :start-in {:run-id run-id})
                      runtime/run-graph!)
        mealy-report (first (get-in mealy-res [:outbox :report-out]))
        mealy-steps (vec (:results mealy-report))
        status-resp (:response (first (filter #(= :status (:step %)) mealy-steps)))
        self-pk (or (:pubkey status-resp) (get status-resp "pubkey"))
        cur-epoch (long (or (:epoch status-resp)
                            (get-in status-resp [:account :epoch])
                            168100))
        target-pk (or peer-pubkey self-pk)
        ;; 2. Live S1 scoped broadcasts across fractal depths (root -> L1 -> L2 -> L3)
        sub-res (ctl-fn {"cmd" "subscribe-subnets"
                         "subnets" (conj fractal-levels subcurrency-sid)})
        bcast-results (mapv (fn [[idx sid]]
                              {:depth idx
                               :subnet-id sid
                               :response (ctl-fn {"cmd" "broadcast"
                                                  "subnet_id" sid
                                                  "message" (str "[Vector Mealy S1 L" idx "] fractal depth=" idx " run=" run-id)
                                                  "min_balance" bindings/DEFAULT-MIN-BALANCE})})
                            (map-indexed vector fractal-levels))
        ;; 3. Live S3 escrow lock-intent + adversarial wrong-solution release-intent + happy-path release-intent
        ph-resp (:response (first (filter #(= :s3-puzzle-hash (:step %)) mealy-steps)))
        p-hash (or (:puzzle_hash ph-resp) (get ph-resp "puzzle_hash"))
        escrow-id (str "esc-" run-id "-1")
        lock-res (ctl-fn {"cmd" "lock-intent"
                          "intent_id" escrow-id
                          "receiver" target-pk
                          "amount" 500
                          "puzzle_hash" p-hash
                          "puzzle_source" ds/default-night-shift-puzzle-source
                          "timeout_epoch" (+ cur-epoch 50)
                          "min_balance" bindings/DEFAULT-MIN-BALANCE})
        wrong-rel-res (ctl-fn {"cmd" "release-intent"
                               "intent_id" escrow-id
                               "solution" {"preimage" "wrong-secret"}})
        ok-rel-res (ctl-fn {"cmd" "release-intent"
                            "intent_id" escrow-id
                            "solution" {"preimage" "night-shift-preimage"}})
        escrows-res (ctl-fn {"cmd" "escrows"})
        ;; 4. Live S3 bounty-create + bounties listing
        bounty-id (str "bounty-" run-id "-1")
        bounty-create-res (ctl-fn {"cmd" "bounty-create"
                                   "bounty_id" bounty-id
                                   "subnet_id" (first fractal-levels)
                                   "amount" 500
                                   "timeout_epoch" (+ cur-epoch 50)
                                   "puzzle_hash" p-hash
                                   "puzzle_source" ds/default-night-shift-puzzle-source
                                   "min_balance" bindings/DEFAULT-MIN-BALANCE})
        bounties-res (ctl-fn {"cmd" "bounties"})
        ;; 5. Live S4 CLI surface probe (verify whether vault/spend-dac verbs exist on ctl)
        vault-cli-probe (ctl-fn {"cmd" "vault-list"})
        spend-dac-cli-probe (ctl-fn {"cmd" "spend-dac-list"})
        ;; 6. Live S5 capability-resolve on our newly published capability
        cap-resolve-res (ctl-fn {"cmd" "capability-resolve"
                                 "subnet_id" (first fractal-levels)
                                 "capability_id" cap-id})
        ;; 7. Real-protocol pure verifiers (zero mocks) for S1-S4
        pure-s1 (ds/run-s1-fractal-subnets-pure {:seed 20261202 :run-id run-id :depth 3})
        pure-s2 (ds/run-s2-subcurrency-pure {:seed 20261202 :run-id run-id})
        pure-s3 (ds/run-s3-sci-puzzle-pure {:seed 20261202})
        pure-s4 (ds/run-s4-vault-spend-dac-pure {:seed 20261202})
        ;; 8. Collect any live protocol/CLI defects surfaced
        mealy-failed-steps (vec (for [s mealy-steps
                                      :let [ok-v (get-in s [:response :ok])]
                                      :when (and (not= :s3-puzzle-eval-bad (:step s))
                                                 (not (true? ok-v)))]
                                  s))
        defects (cond-> []
                  (seq mealy-failed-steps)
                  (conj {:area :mealy-live-steps :failed mealy-failed-steps})
                  (not (:ok lock-res))
                  (conj {:area :s3-live-lock-intent :response lock-res})
                  (:ok wrong-rel-res)
                  (conj {:area :s3-live-wrong-solution-should-fail :response wrong-rel-res})
                  (not (:ok ok-rel-res))
                  (conj {:area :s3-live-release-intent :response ok-rel-res})
                  (not (:ok bounty-create-res))
                  (conj {:area :s3-live-bounty-create :response bounty-create-res})
                  (not (:ok cap-resolve-res))
                  (conj {:area :s5-live-capability-resolve :response cap-resolve-res})
                  (not (:ok vault-cli-probe))
                  (conj {:area :s4-cli-surface-gap-vault :note "No vault-* verb on light-node ctl yet" :response vault-cli-probe})
                  (not (:ok spend-dac-cli-probe))
                  (conj {:area :s4-cli-surface-gap-spend-dac :note "No spend-dac-* verb on light-node ctl yet" :response spend-dac-cli-probe}))]
    {:run-id run-id
     :self-pubkey self-pk
     :epoch cur-epoch
     :fractal-levels fractal-levels
     :subcurrency-subnet subcurrency-sid
     :capability-id cap-id
     :mealy-event-log-len (count (:event-log mealy-res))
     :mealy-prev-hash (:prev-hash mealy-res)
     :mealy-steps mealy-steps
     :s1-subscribe sub-res
     :s1-broadcasts bcast-results
     :s3-live {:lock-intent lock-res
               :wrong-release-intent wrong-rel-res
               :ok-release-intent ok-rel-res
               :escrows-count (count (or (:escrows escrows-res) []))
               :bounty-create bounty-create-res
               :bounties-count (count (or (:bounties bounties-res) []))}
     :s4-cli-probes {:vault vault-cli-probe
                     :spend-dac spend-dac-cli-probe}
     :s5-capability-resolve cap-resolve-res
     :pure-verifiers {:s1-ok? (:ok? pure-s1)
                      :s2-ok? (:ok? pure-s2)
                      :s3-ok? (:ok? pure-s3)
                      :s4-ok? (:ok? pure-s4)}
     :defects defects}))

(defn -main
  "CLI entrypoint executing S1–S5 live devnet Mealy agent scenarios."
  [& args]
  (let [run-id (or (first args) (str "night-shift-" (System/currentTimeMillis)))
        peer-pk (second args)
        report (run-live-mealy-scenarios! {:run-id run-id :peer-pubkey peer-pk})]
    (pp/pprint report)))
