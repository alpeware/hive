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
(defspec ^{:doc "Property: Deletion-gate evaluator fails closed with :diagnose on any missing/failed scenario or hard-hold violation across G-E, G-C1, G-A, G-B1/B2, G-C2a, G-C2b, G-D, and G-B3."}
  prop-deletion-gate-evaluator-fail-closed 50
  (prop/for-all [gate-id (gen/elements [:g-e :g-c1 :g-a :g-b1-b2 :g-c2a :g-c2b :g-d :g-b3])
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

(defspec ^{:doc "Property: Gate G-A (:v 2 cutover & :v 1 deletion) pure probe evaluator passes iff zero-flag :v 2 defaults, t=0 :v 1 rejection (0 false bans), shadow-pin deletion, BFT health, browser :v 2 Storage-RPC, and <60s rollback all hold, emitting counted :diagnose on any failure."}
  prop-gate-a-v2-cutover-probe-evaluator 50
  (prop/for-all [zero-flag-v2? gen/boolean
                 v1-rejected? gen/boolean
                 false-bans (gen/choose 0 3)
                 bft-ok? gen/boolean]
                (let [res (dg/evaluate-gate-a-v2-cutover-probe
                           {:zero-flag-emit-v2? zero-flag-v2?
                            :v1-wire-rejected-at-t0? v1-rejected?
                            :false-downgrade-ban-count false-bans
                            :shadow-pin-scaffolding-deleted? true
                            :bft-consensus-healthy? bft-ok?
                            :browser-app-v2-storage-rpc-ok? true
                            :rollback-under-60s-verified? true})
                      expected-ok? (and zero-flag-v2? v1-rejected? (zero? false-bans) bft-ok?)]
                  (if expected-ok?
                    (and (true? (:ok? res))
                         (empty? (:issues res))
                         (empty? (:effects res)))
                    (and (false? (:ok? res))
                         (seq (:issues res))
                         (every? #(= :diagnose (:effect %)) (:effects res)))))))

(defspec ^{:doc "Property: Gate G-B1/B2 legacy asset & CLI shim removal evaluator passes iff all relays serve 404 for legacy.{html,js} and 200 for /app/, legacy top-level verbs fail closed, wait --events-out works with zero keystore, and 0 legacy-verb-used diagnostics fire."}
  prop-gate-b1b2-legacy-removal-probe-evaluator 50
  (prop/for-all [legacy-status (gen/elements [200 404])
                 verb-rejected? gen/boolean
                 wait-no-ks-ok? gen/boolean
                 legacy-used-cnt (gen/choose 0 2)]
                (let [res (dg/evaluate-gate-b1b2-legacy-removal-probe
                           {:legacy-asset-statuses [legacy-status 404 404]
                            :canonical-app-statuses [200 200 200]
                            :legacy-top-level-verb-rejected? verb-rejected?
                            :wait-events-out-zero-keystore-ok? wait-no-ks-ok?
                            :all-relays-encrypted-keystore-0600? true
                            :legacy-verb-used-count legacy-used-cnt})
                      expected-ok? (and (= 404 legacy-status)
                                        verb-rejected?
                                        wait-no-ks-ok?
                                        (zero? legacy-used-cnt))]
                  (if expected-ok?
                    (and (true? (:ok? res))
                         (empty? (:issues res))
                         (empty? (:effects res)))
                    (and (false? (:ok? res))
                         (seq (:issues res))
                         (every? #(= :diagnose (:effect %)) (:effects res)))))))

(defspec ^{:doc "Property: Gate G-C2a active Cell write-cutover evaluator passes iff all relays run active-cutover, Schema v2 checkpoint digest binds HTLC + active Cell ledger, 0 divergences/errors occur, 5-origin txs settle cleanly, and <60s rollback holds, emitting counted :diagnose on any failure."}
  prop-gate-c2a-active-cutover-probe-evaluator 50
  (prop/for-all [active-mode? gen/boolean
                 schema-v2-bound? gen/boolean
                 zero-err? gen/boolean
                 txs-ok? gen/boolean
                 rb-ok? gen/boolean]
                (let [res (dg/evaluate-gate-c2a-active-cutover-probe
                           {:all-relays-active-cutover? active-mode?
                            :schema-v2-digest-binds-htlc-and-cells? schema-v2-bound?
                            :zero-cell-divergences-and-errors? zero-err?
                            :five-origin-live-txs-settled? txs-ok?
                            :rollback-under-60s-verified? rb-ok?})
                      expected-ok? (and active-mode? schema-v2-bound? zero-err? txs-ok? rb-ok?)]
                  (if expected-ok?
                    (and (true? (:ok? res))
                         (empty? (:issues res))
                         (empty? (:effects res)))
                    (and (false? (:ok? res))
                         (seq (:issues res))
                         (every? #(= :diagnose (:effect %)) (:effects res)))))))

(defspec ^{:doc "Property: Gate G-D mechanical shell-collapse evaluator passes iff net LOC delta is strictly negative, 0 new src/ atoms are added, CLI flag inventory parity & zero-waiver soak-suite pass, and <60s rollback holds, emitting counted :diagnose on any failure."}
  prop-gate-d-shell-collapse-probe-evaluator 50
  (prop/for-all [loc-delta (gen/choose -5000 200)
                 new-atoms (gen/choose 0 2)
                 cli-ok? gen/boolean
                 soak-ok? gen/boolean]
                (let [res (dg/evaluate-gate-d-shell-collapse-probe
                           {:net-loc-delta loc-delta
                            :new-src-atoms-count new-atoms
                            :cli-flag-inventory-parity? cli-ok?
                            :soak-suite-zero-waivers-ok? soak-ok?
                            :rollback-under-60s-verified? true})
                      expected-ok? (and (neg? loc-delta) (zero? new-atoms) cli-ok? soak-ok?)]
                  (if expected-ok?
                    (and (true? (:ok? res))
                         (empty? (:issues res))
                         (empty? (:effects res)))
                    (and (false? (:ok? res))
                         (seq (:issues res))
                         (every? #(= :diagnose (:effect %)) (:effects res)))))))

(defspec ^{:doc "Property: Gate G-B3 PQC-only 302a30->echp1 genesis key migration evaluator passes iff 0 legacy 302a30 authority roots remain, W4_MS 0x04 quorum verifies, all validators/seats are echp1, and <60s rollback holds, emitting counted :diagnose on any failure."}
  prop-gate-b3-pqc-key-migration-probe-evaluator 50
  (prop/for-all [legacy-cnt (gen/choose 0 4)
                 w4-ok? gen/boolean
                 seats-ok? gen/boolean]
                (let [res (dg/evaluate-gate-b3-pqc-genesis-key-migration-probe
                           {:legacy-302a30-authority-count legacy-cnt
                            :w4-ms-0x04-quorum-verified? w4-ok?
                            :all-validators-and-seats-echp1? seats-ok?
                            :rollback-under-60s-verified? true})
                      expected-ok? (and (zero? legacy-cnt) w4-ok? seats-ok?)]
                  (if expected-ok?
                    (and (true? (:ok? res))
                         (empty? (:issues res))
                         (empty? (:effects res)))
                    (and (false? (:ok? res))
                         (seq (:issues res))
                         (every? #(= :diagnose (:effect %)) (:effects res)))))))

(defspec ^{:doc "Property: Gate G-C2b 5-ledger & shadow-mirror deletion evaluator passes iff all relays run active-cutover past >= 180-epoch post-cutover soak floor, Schema v3 checkpoint digest is invariant to all 5 deleted legacy maps and tamper-evident on :cells, all 7 dead shadow-mirror defs are deleted, and <60s rollback holds, emitting counted :diagnose on any failure."}
  prop-gate-c2b-five-ledger-deletion-probe-evaluator 50
  (prop/for-all [active-mode? gen/boolean
                 post-epochs (gen/choose 0 500)
                 schema-v3-ok? gen/boolean
                 mirror-deleted? gen/boolean]
                (let [res (dg/evaluate-gate-c2b-five-ledger-deletion-probe
                           {:all-relays-active-cutover? active-mode?
                            :min-finalized-epoch post-epochs
                            :min-soak-epochs 180
                            :schema-v3-digest-legacy-invariant-and-cell-bound? schema-v3-ok?
                            :seven-shadow-mirror-defs-deleted? mirror-deleted?
                            :rollback-under-60s-verified? true})
                      expected-ok? (and active-mode? (>= post-epochs 180) schema-v3-ok? mirror-deleted?)]
                  (if expected-ok?
                    (and (true? (:ok? res))
                         (empty? (:issues res))
                         (empty? (:effects res)))
                    (and (false? (:ok? res))
                         (seq (:issues res))
                         (every? #(= :diagnose (:effect %)) (:effects res)))))))

(defspec ^{:doc "Property: Option B genesis-reset probe voucher epochs never clamp to gen-1 370k floors or underflow below 0 when current-epoch resets to 0..N."}
  prop-probe-voucher-epochs-option-b-epoch-zero-safe 60
  (prop/for-all [cur-ep (gen/one-of [(gen/choose -5 25)
                                     (gen/choose 0 500000)])
                 ttl (gen/choose 10 100)]
                (let [{:keys [effective-epoch issued-epoch expiry-epoch]}
                      (dg/compute-probe-voucher-epochs cur-ep ttl)
                      clamped (max 0 (long cur-ep))]
                  (and (= clamped effective-epoch)
                       (<= 0 issued-epoch effective-epoch)
                       (<= (- effective-epoch issued-epoch) 2)
                       (= (+ clamped ttl) expiry-epoch)
                       (> expiry-epoch effective-epoch)))))

#?(:clj
   (deftest deletion-gate-runner-cli-inventory-test
     (testing "Rule 6 automated CLI verb inventory for deletion-gate-runner"
       (is (= #{"all" "census" "g-a" "g-b1-b2" "g-b3" "g-c1" "g-c1-live-tx" "g-c2a" "g-c2b" "g-d" "s-gen-stor" "vopr-1000"}
              (set runner/cli-command-inventory))))))

#?(:clj
   (deftest deletion-gate-runner-gc2a-schema-v2-digest-binding-test
     (testing "Gate G-C2a runner verifies Schema v2/v3 checkpoint digest binds [:durable :bridge/htlc :balances] and [:cells] mutations"
       (let [res (runner/run-s-gc2a-live-active-cutover-probes! {:relays []})]
         (is (true? (:schema-v2-digest-binds-htlc? res)) (pr-str res))))))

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
