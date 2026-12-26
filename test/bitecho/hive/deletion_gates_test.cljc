(ns bitecho.hive.deletion-gates-test
  "Strict-TDD generative (`clojure.test.check`) and model-based lifecycle tests for
   `bitecho.hive.deletion-gates` and `bitecho.hive.scenarios.deletion-gate-runner`
   (`AGENTS.md` Rules 1, 2, 4, 5 — `G-E`, `G-C1`, `G-A`, `G-B1/B2`)."
  (:require [bitecho.hive.deletion-gates :as dg]
            #?(:clj [bitecho.hive.scenarios.deletion-gate-runner :as runner])
            #?(:clj [clojure.test :refer [deftest is testing]])
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private gen-nonneg-amt
  (gen/choose 0 5000000))

(def ^:private gen-epoch
  (gen/choose 1000 500000))

(def ^:private gen-converged-relay-sample
  (gen/let [ep gen-epoch
            skew (gen/choose 0 1)
            esc gen-nonneg-amt
            bnt gen-nonneg-amt
            vlt gen-nonneg-amt
            vc gen-nonneg-amt]
    (let [mk (fn [relay ep-n]
               {:relay relay
                :ok? true
                :finalized-epoch ep-n
                :keystore-tier "encrypted-keystore-0600"
                :cell-shadow {"mode" "shadow-read-only"
                              "healthy" true
                              "active_cells" 7
                              "divergence_count" 0
                              "conservation_error_count" 0
                              "puzzle_cid_drift_count" 0
                              "mirror_error_count" 0
                              "totals_by_origin" {"escrow" esc
                                                  "bounty_escrow" bnt
                                                  "vault" vlt
                                                  "voucher_channel" vc}
                              "totals_by_custody" {"bootstrap" 0
                                                   "team" 0
                                                   "partners" 0
                                                   "ecosystem" vlt
                                                   "commercial" (+ esc bnt vc)}}})]
      [(mk "https://ns1.bitecho.org" ep)
       (mk "https://ns2.bitecho.org" ep)
       (mk "https://ns3.bitecho.org" (+ ep skew))])))

;; 1. Invariant: Converged shadow-read-only fleet samples pass with 0 diagnostics;
;;    any injected divergence, conservation error, or forbidden write-cutover mode fails closed
;;    with a counted :diagnose effect (Rules 2 & 5).
(defspec ^{:doc "Property: Cell-Shadow fleet parity passes converged samples and fails closed with counted :diagnose on divergence or write-cutover hold violations."}
  prop-cell-shadow-fleet-parity-and-hold-guard 50
  (prop/for-all [samples gen-converged-relay-sample
                 err-field (gen/elements ["divergence_count"
                                          "conservation_error_count"
                                          "puzzle_cid_drift_count"
                                          "mirror_error_count"])
                 held-mode (gen/elements ["genesis-reserved" "active-cutover"])]
                (let [clean (dg/evaluate-cell-shadow-fleet-snapshot samples {:max-skew 1})
                      diverged-samples (assoc-in samples [1 :cell-shadow err-field] 1)
                      div-res (dg/evaluate-cell-shadow-fleet-snapshot diverged-samples {:max-skew 1})
                      held-samples (assoc-in samples [2 :cell-shadow "mode"] held-mode)
                      held-res (dg/evaluate-cell-shadow-fleet-snapshot held-samples {:max-skew 1})
                      origin-drift-samples (update-in samples [0 :cell-shadow "totals_by_origin" "vault"] + 100)]
                  (and (true? (:ok? clean))
                       (empty? (:hard-hold-violations clean))
                       (empty? (:effects clean))
                       (false? (:ok? div-res))
                       (seq (:effects div-res))
                       (every? #(= :diagnose (:effect %)) (:effects div-res))
                       (false? (:ok? held-res))
                       (seq (:hard-hold-violations held-res))
                       (some #(= :cell-write-cutover-hold-violated (:reason %)) (:effects held-res))
                       (false? (:ok? (dg/evaluate-cell-shadow-fleet-snapshot
                                      (assoc-in origin-drift-samples [2 :finalized-epoch]
                                                (:finalized-epoch (first origin-drift-samples)))
                                      {:max-skew 1})))))))

;; 2. Model-based command-sequence test on single-authority shell gate lifecycle state
;;    with stale-generation callbacks and failure injection (AGENTS.md Rules 1, 4, 5).
(def ^:private gen-lifecycle-cmd
  (gen/one-of
   [(gen/return {:type :start-run :gate :g-c1})
    (gen/let [gen-delta (gen/choose -2 1)
              sid (gen/elements [:s-gc-1 :s-gc-2 :s-gc-3])
              ok? gen/boolean]
      {:type :scenario-result
       :gen-delta gen-delta
       :scenario-id sid
       :status (if ok? :pass :fail)})
    (gen/let [gen-delta (gen/choose -2 0)
              reason (gen/elements [:relay-timeout :leader-failover-injected :corrupt-frame])]
      {:type :fault-injected
       :gen-delta gen-delta
       :reason reason})
    (gen/let [gen-delta (gen/choose -1 0)]
      {:type :complete-run :gen-delta gen-delta})]))

(defspec ^{:doc "Property: Single-authority gate lifecycle ignores stale generations with counted :diagnose and tracks fault injections without silent drops."}
  prop-single-authority-gate-lifecycle-stale-gen-and-zero-silent-failures 60
  (prop/for-all [cmds (gen/vector gen-lifecycle-cmd 1 30)]
                (let [[final-conn all-effects]
                      (reduce
                       (fn [[conn acc-fx] raw-cmd]
                         (let [cur-gen (:generation conn)
                               cmd (if (contains? raw-cmd :gen-delta)
                                     (-> raw-cmd
                                         (dissoc :gen-delta)
                                         (assoc :generation (max 0 (+ cur-gen (:gen-delta raw-cmd)))))
                                     raw-cmd)
                               [conn' fx] (dg/transition-gate-lifecycle conn cmd)]
               ;; Stale callback (< cur-gen) MUST NOT mutate active results AND MUST emit counted :diagnose
                           (when (and (contains? cmd :generation) (< (:generation cmd) cur-gen))
                             (assert (= (:results conn) (:results conn')) "Stale callback mutated active results!")
                             (assert (some #(= :stale-generation-callback-ignored (:reason %)) fx)
                                     "Stale callback dropped silently without :diagnose!"))
                           [conn' (into acc-fx fx)]))
                       [(dg/init-gate-lifecycle) []]
                       cmds)
                      diag-state (:diagnostics final-conn)
                      stale-fx-cnt (count (filter #(= :stale-generation-callback-ignored (:reason %)) all-effects))
                      fault-fx-cnt (count (filter #(= :fault-injected (:reason %)) all-effects))]
                  (and (contains? #{:idle :running :completed :failed} (:phase diag-state))
                       (= (:generation final-conn) (:generation diag-state))
                       (= stale-fx-cnt (long (get-in diag-state [:dropped :stale-generation] 0)))
                       (= fault-fx-cnt (long (get-in diag-state [:dropped :fault-injected] 0)))))))

;; 3. Gate verdict evaluator requires all registered scenarios for G-E, G-C1, G-A, G-B1-B2
;;    and fails closed on any missing/failed scenario or hard-hold violation.
(defspec ^{:doc "Property: Deletion-gate evaluator fails closed with :diagnose on any missing/failed scenario or hard-hold violation across G-E, G-C1, G-A, and G-B1/B2."}
  prop-deletion-gate-evaluator-fail-closed 50
  (prop/for-all [gate-id (gen/elements [:g-e :g-c1 :g-a :g-b1-b2])
                 drop-one? gen/boolean
                 inject-hold? gen/boolean]
                (let [req-ids (dg/required-scenarios-for-gate gate-id)
                      full-pass (into {} (map (fn [sid] [sid {:status :pass :behavioral? true}]) req-ids))
                      scen-map (if (and drop-one? (seq req-ids))
                                 (dissoc full-pass (first req-ids))
                                 full-pass)
                      holds (if inject-hold? [:cell-write-cutover-enabled] [])
                      verdict (dg/evaluate-deletion-gate {:gate gate-id
                                                          :scenario-results scen-map
                                                          :hard-hold-violations holds})]
                  (if (or drop-one? inject-hold?)
                    (and (false? (:ok? verdict))
                         (seq (:effects verdict)))
                    (and (true? (:ok? verdict))
                         (empty? (:missing verdict))
                         (empty? (:failed verdict))
                         (empty? (:hard-hold-violations verdict)))))))

(defspec ^{:doc "Property: Option B storage-preserving genesis reset evaluator passes iff 100% of CAS blobs & signed pointers match byte-for-byte, chain epoch resets to 0 under a fresh genesis CID, light-node chain cache clears while preserving identity/petnames/keyboxes, and fails closed with counted :diagnose on any dropped pointer or stale epoch leak."}
  prop-option-b-storage-preserving-genesis-reset-evaluator 50
  (prop/for-all [blob-cnt (gen/choose 10 5000)
                 ptr-cnt (gen/choose 5 200)
                 drop-ptr? gen/boolean
                 leak-old-epoch? gen/boolean]
                (let [res (dg/evaluate-storage-preserving-genesis-reset
                           {:pre-blobs-count blob-cnt
                            :post-blobs-count blob-cnt
                            :pre-pointers-digest "aaaa1111"
                            :post-pointers-digest (if drop-ptr? "bbbb2222" "aaaa1111")
                            :pointers-verified-count ptr-cnt
                            :pre-genesis-cid "00001111"
                            :post-genesis-cid "22223333"
                            :post-chain-epoch (if leak-old-epoch? 369400 0)
                            :light-node-chain-cache-cleared? (not leak-old-epoch?)
                            :light-node-identity-and-keyboxes-preserved? true
                            :post-reset-tx-seq0-accepted? true
                            :rollback-under-60s-verified? true})]
                  (if (or drop-ptr? leak-old-epoch?)
                    (and (false? (:ok? res))
                         (seq (:effects res))
                         (every? #(= :diagnose (:effect %)) (:effects res)))
                    (and (true? (:ok? res))
                         (empty? (:issues res))
                         (empty? (:effects res)))))))

#?(:clj
   (deftest g-c1-in-memory-500-op-multi-ledger-gauntlet-test
     (testing "S-GC-3: 500-op multi-ledger Cell-Shadow gauntlet (escrows, bounties, vaults + puzzle rotation + bootstrap sunset, rollup voucher channels, mid-run snapshot re-hydration, bit-identical checkpoint digests)"
       (let [res (runner/run-s-gc-3-model-based-gauntlet! {:seed 20261226 :ops 200})
             vopr (runner/run-s-gc-3-vopr-multi-seed! {:base-seed 20261226 :seeds 12 :ops-per-seed 60})]
         (is (= :pass (:status res)) (pr-str res))
         (is (true? (:behavioral? res)))
         (is (zero? (get-in res [:summary :divergences] -1)))
         (is (zero? (get-in res [:summary :digest-mismatches] -1)))
         (is (pos? (get-in res [:summary :rehydrations] 0)))
         (is (= :pass (:status vopr)) (pr-str vopr))
         (is (= 12 (get-in vopr [:summary :seeds-executed])))
         (is (zero? (get-in vopr [:summary :total-divergences] -1)))
         (is (zero? (get-in vopr [:summary :total-digest-mismatches] -1)))))))
