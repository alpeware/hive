(ns bitecho.hive.deletion-gates
  "Pure Sans-IO (`AGENTS.md` Rules 2, 4, 5) Scenario-Based Deletion Gate Registry,
   Cell-Shadow Cross-Node Parity & Hard-Hold Verifier, and Single-Authority
   Generation-Tagged Lifecycle Reducer (`G-E`, `G-C1`, `G-A`, `G-B1/B2`).

   - `0` atoms, `0` I/O, `0` wall-clock calls, `0` unseeded randomness.
   - Every ignored stale-generation callback, injected fault, parity divergence,
     or hard-hold breach emits a counted `:diagnose` effect."
  (:require [clojure.string :as str]))

(def gate-registry
  "Canonical scenario requirements for Simon's approved Deletion Gate sequence
   (`Axiom 3253`: `G-E`, `G-C1`, `G-A`, `G-B1/B2`)."
  {:g-e {:id :g-e
         :title "Pre-Deletion Integrity Hardening (signed manifest-cid, 785 L1 vault edge parity, 780 L1 P2P link-bind)"
         :required-scenarios [:s-ge-1 :s-ge-2 :s-ge-3]}
   :g-c1 {:id :g-c1
          :title "Live & Model-Based Cell-Shadow Multi-Ledger Stress/Fault Matrix (read-only, write cutover OFF)"
          :required-scenarios [:s-gc-1 :s-gc-2 :s-gc-3]}
   :g-a {:id :g-a
         :title "Wave 49b :v 1 & Shadow-Pin Deletion + Unconditional :v 2 Code Defaults"
         :required-scenarios [:s-ga-1 :s-ga-2 :s-ga-3 :s-ga-4 :s-ga-5 :s-ga-6]}
   :g-b1-b2 {:id :g-b1-b2
             :title "Legacy Web Assets (legacy.{html,js}) & Pre-13-Verb CLI / Keystore Shims Deletion"
             :required-scenarios [:s-gb-1 :s-gb-2 :s-gb-3]}
   :g-c2a {:id :g-c2a
           :title "Active Cell Write Cutover + Option B Storage-Preserving Genesis Reset (Axiom 3276/3277)"
           :required-scenarios [:s-gc2a-1 :s-gc2a-2 :s-gc2a-3 :s-gen-stor-1 :s-gen-stor-2 :s-gen-stor-3 :s-gen-stor-4]}
   :g-c2b {:id :g-c2b
           :title "Five Legacy Ledger Deletion Post-Active-Cutover Soak (Axiom 3276)"
           :required-scenarios [:s-gc2b-1 :s-gc2b-2 :s-gc2b-3]}
   :g-d {:id :g-d
         :title "Mechanical Shell Collapse (Zero New Atoms, Net Negative LOC, CLI & Soak Parity — Axiom 3276)"
         :required-scenarios [:s-gd-1 :s-gd-2 :s-gd-3]}
   :g-b3 {:id :g-b3
          :title "PQC-Only Genesis Key Migration (302a30 -> echp1 across Genesis/Quorum/Validators — Axiom 3278)"
          :required-scenarios [:s-gb3-1 :s-gb3-2 :s-gb3-3]}})

(def forbidden-cell-shadow-modes
  "Write-cutover modes strictly HELD OFF until explicit Simon Paramount GO (`G-C2a`)."
  #{"genesis-reserved" "active-cutover"})

(defn required-scenarios-for-gate
  "Returns deterministic sorted vector of required scenario IDs for `gate-id`."
  [gate-id]
  (vec (sort (get-in gate-registry [gate-id :required-scenarios] []))))

(defn- str-or-kw-get
  [m k-str k-kw default-val]
  (cond
    (not (map? m)) default-val
    (contains? m k-str) (get m k-str)
    (contains? m k-kw) (get m k-kw)
    :else default-val))

(defn- long0
  [v]
  (if (number? v) (long v) 0))

(defn- normalize-totals-map
  [m ks]
  (into {}
        (map (fn [[k-str k-kw]]
               [k-str (long0 (str-or-kw-get m k-str k-kw 0))]))
        ks))

(def ^:private origin-total-keys
  [["escrow" :escrow]
   ["bounty_escrow" :bounty-escrow]
   ["vault" :vault]
   ["htlc" :htlc]
   ["voucher_channel" :voucher-channel]])

(def ^:private custody-total-keys
  [["bootstrap" :bootstrap]
   ["team" :team]
   ["partners" :partners]
   ["ecosystem" :ecosystem]
   ["commercial" :commercial]])

(defn evaluate-cell-shadow-fleet-snapshot
  "Purely verifies cross-relay `cell_shadow` parity, zero error counters, and strict
   enforcement of the Cell-Shadow mode (`mode == \"shadow-read-only\"` by default, or
   explicit `allowed-modes` when `G-C2a` active write cutover is authorized).
   Returns `{:ok? bool :hard-hold-violations [...] :issues [...] :effects [...]}`."
  ([samples]
   (evaluate-cell-shadow-fleet-snapshot samples nil))
  ([samples {:keys [max-skew require-shadow-read-only? allowed-modes]
             :or {max-skew 1 require-shadow-read-only? true}}]
   (if (empty? samples)
     {:ok? false
      :hard-hold-violations []
      :issues [:empty-fleet-samples]
      :effects [{:effect :diagnose :reason :cell-shadow-empty-fleet-samples}]}
     (let [explicit-allowed (when (seq allowed-modes)
                              (into #{} (map #(-> (str %) str/trim str/lower-case)) allowed-modes))
           per-node
           (mapv (fn [s]
                   (let [relay (str (or (:relay s) "unknown-relay"))
                         ok? (true? (:ok? s))
                         ep (long0 (:finalized-epoch s))
                         cs (:cell-shadow s)
                         mode (-> (str (or (str-or-kw-get cs "mode" :mode "") ""))
                                  str/trim
                                  str/lower-case)
                         healthy? (boolean (str-or-kw-get cs "healthy" :healthy? false))
                         div (long0 (str-or-kw-get cs "divergence_count" :divergence-count 0))
                         cons-err (long0 (str-or-kw-get cs "conservation_error_count" :conservation-error-count 0))
                         drift (long0 (str-or-kw-get cs "puzzle_cid_drift_count" :puzzle-cid-drift-count 0))
                         merr (long0 (str-or-kw-get cs "mirror_error_count" :mirror-error-count 0))
                         origins (normalize-totals-map
                                  (str-or-kw-get cs "totals_by_origin" :totals-by-origin {})
                                  origin-total-keys)
                         custody (normalize-totals-map
                                  (str-or-kw-get cs "totals_by_custody" :totals-by-custody {})
                                  custody-total-keys)]
                     {:relay relay
                      :ok? ok?
                      :epoch ep
                      :mode mode
                      :healthy? healthy?
                      :divergence-count div
                      :conservation-error-count cons-err
                      :puzzle-cid-drift-count drift
                      :mirror-error-count merr
                      :error-sum (+ div cons-err drift merr)
                      :origins origins
                      :custody custody}))
                 samples)
           epochs (mapv :epoch per-node)
           skew (if (seq epochs) (- (apply max epochs) (apply min epochs)) 0)
           skew-exceeded? (> skew (long max-skew))
           same-epoch? (zero? skew)
           hold-breaches
           (if explicit-allowed
             []
             (vec (keep (fn [n]
                          (when (contains? forbidden-cell-shadow-modes (:mode n))
                            {:relay (:relay n) :mode (:mode n)}))
                        per-node)))
           unhealthy (vec (remove #(and (:ok? %)
                                        (:healthy? %)
                                        (zero? (:error-sum %))
                                        (cond
                                          explicit-allowed (contains? explicit-allowed (:mode %))
                                          require-shadow-read-only? (= "shadow-read-only" (:mode %))
                                          :else true))
                                  per-node))
           distinct-origins (distinct (map :origins per-node))
           distinct-custody (distinct (map :custody per-node))
           cross-node-drift? (and same-epoch?
                                  (or (> (count distinct-origins) 1)
                                      (> (count distinct-custody) 1)))
           effects
           (cond-> []
             (seq hold-breaches)
             (conj {:effect :diagnose
                    :reason :cell-write-cutover-hold-violated
                    :breaches hold-breaches})

             (seq unhealthy)
             (into (map (fn [n]
                          {:effect :diagnose
                           :reason :cell-shadow-node-unhealthy
                           :relay (:relay n)
                           :mode (:mode n)
                           :error-sum (:error-sum n)})
                        unhealthy))

             skew-exceeded?
             (conj {:effect :diagnose
                    :reason :cell-shadow-epoch-skew-exceeded
                    :skew skew
                    :max-skew max-skew})

             cross-node-drift?
             (conj {:effect :diagnose
                    :reason :cell-shadow-cross-node-totals-drift
                    :origins (vec distinct-origins)
                    :custody (vec distinct-custody)}))
           issues (mapv :reason effects)]
       {:ok? (and (empty? hold-breaches)
                  (empty? unhealthy)
                  (not skew-exceeded?)
                  (not cross-node-drift?))
        :epoch-skew skew
        :hard-hold-violations hold-breaches
        :issues issues
        :effects effects
        :nodes per-node}))))

;; =============================================================================
;; Single-Authority Generation-Tagged Shell Gate Lifecycle Reducer (Rules 4 & 5)
;; =============================================================================

(defn init-gate-lifecycle
  "Initializes single-authority generation-tagged gate runner state (`Rule 4`)."
  []
  {:phase :idle
   :generation 0
   :gate nil
   :results {}
   :diagnostics {:phase :idle
                 :generation 0
                 :last-error nil
                 :dropped {:stale-generation 0
                           :fault-injected 0
                           :unknown-event 0}}})

(defn- sync-diag-header
  [conn phase last-err]
  (-> conn
      (assoc :phase phase)
      (assoc-in [:diagnostics :phase] phase)
      (assoc-in [:diagnostics :generation] (:generation conn))
      (cond-> (some? last-err)
        (assoc-in [:diagnostics :last-error] last-err))))

(defn transition-gate-lifecycle
  "Pure `(transition conn event) -> [new-conn effects]` reducer (`AGENTS.md` Rules 4 & 5).
   Ignores stale callbacks (`(:generation event) < (:generation conn)`) while emitting a
   counted `:diagnose` effect surfaced in `:diagnostics`."
  [conn event]
  (let [cur-gen (long0 (:generation conn))
        ev-type (:type event)
        ev-gen (:generation event)]
    (if (and (some? ev-gen) (< (long ev-gen) cur-gen))
      (let [conn' (-> conn
                      (update-in [:diagnostics :dropped :stale-generation] (fnil inc 0))
                      (assoc-in [:diagnostics :last-error] :stale-generation-callback-ignored))]
        [conn' [{:effect :diagnose
                 :reason :stale-generation-callback-ignored
                 :event-type ev-type
                 :event-generation (long ev-gen)
                 :current-generation cur-gen}]])
      (case ev-type
        :start-run
        (let [next-gen (inc cur-gen)
              conn' (-> conn
                        (assoc :generation next-gen
                               :gate (:gate event)
                               :results {})
                        (sync-diag-header :running nil))]
          [conn' [{:effect :emit
                   :event :gate-run-started
                   :gate (:gate event)
                   :generation next-gen}]])

        :scenario-result
        (let [sid (:scenario-id event)
              st (or (:status event) :fail)
              conn1 (assoc-in conn [:results sid] {:status st :generation cur-gen})
              conn2 (if (= :fail st)
                      (sync-diag-header conn1 (:phase conn1) :scenario-failed)
                      conn1)
              fx (if (= :fail st)
                   [{:effect :diagnose
                     :reason :scenario-failed
                     :scenario-id sid
                     :generation cur-gen}]
                   [])]
          [conn2 fx])

        :fault-injected
        (let [rsn (or (:reason event) :injected-fault)
              conn' (-> conn
                        (update-in [:diagnostics :dropped :fault-injected] (fnil inc 0))
                        (sync-diag-header :failed rsn))]
          [conn' [{:effect :diagnose
                   :reason :fault-injected
                   :fault rsn
                   :generation cur-gen}]])

        :complete-run
        (let [any-fail? (some #(= :fail (:status (val %))) (:results conn))
              next-phase (if (or (= :failed (:phase conn)) any-fail?) :failed :completed)
              conn' (sync-diag-header conn next-phase nil)]
          [conn' [{:effect :emit
                   :event :gate-run-completed
                   :phase next-phase
                   :generation cur-gen}]])

        (let [conn' (-> conn
                        (update-in [:diagnostics :dropped :unknown-event] (fnil inc 0))
                        (assoc-in [:diagnostics :last-error] :unknown-lifecycle-event))]
          [conn' [{:effect :diagnose
                   :reason :unknown-lifecycle-event
                   :event-type ev-type
                   :generation cur-gen}]])))))

(defn evaluate-deletion-gate
  "Pure mechanical deletion-gate verdict evaluator for `:g-e`, `:g-c1`, `:g-a`, `:g-b1-b2`."
  [{:keys [gate scenario-results hard-hold-violations]}]
  (let [req-ids (required-scenarios-for-gate gate)
        res-map (or scenario-results {})
        holds (vec (or hard-hold-violations []))
        unknown-gate? (not (contains? gate-registry gate))
        missing (vec (remove #(contains? res-map %) req-ids))
        failed (vec (filter #(and (contains? res-map %)
                                  (not= :pass (get-in res-map [% :status])))
                            req-ids))
        passed (vec (filter #(= :pass (get-in res-map [% :status])) req-ids))
        effects (cond-> []
                  unknown-gate?
                  (conj {:effect :diagnose :reason :unknown-deletion-gate :gate gate})
                  (seq holds)
                  (conj {:effect :diagnose :reason :hard-hold-violation :violations holds})
                  (seq missing)
                  (conj {:effect :diagnose :reason :missing-gate-scenarios :gate gate :missing missing})
                  (seq failed)
                  (conj {:effect :diagnose :reason :failed-gate-scenarios :gate gate :failed failed}))]
    {:gate gate
     :ok? (and (not unknown-gate?)
               (empty? holds)
               (empty? missing)
               (empty? failed))
     :required req-ids
     :passed passed
     :failed failed
     :missing missing
     :hard-hold-violations holds
     :effects effects}))

(defn evaluate-storage-preserving-genesis-reset
  "Pure Sans-IO evaluator for Option B (`S-GEN-STOR-1..4` — `Axiom 3257`, `Vector 2019/2020`, `Lumen 795`):
   Verifies that a Storage-Preserving Genesis Reset preserves 100% of CAS blobs (`post >= pre > 0`)
   and signed pointer manifest digests, domain-separates `post-genesis-cid != pre-genesis-cid`,
   resets consensus `post-chain-epoch == 0`, clears light-node cached chain fields while preserving
   `identity/`, `petnames`, `env2` pins & E2EE keyboxes, accepts `tx` at `seq 0`, and verifies
   `<60s` rollback. Emits counted `:diagnose` effects on any violation (Rules 2 & 5)."
  [{:keys [pre-blobs-count post-blobs-count pre-pointers-digest post-pointers-digest
           pointers-verified-count pre-genesis-cid post-genesis-cid post-chain-epoch
           light-node-chain-cache-cleared? light-node-identity-and-keyboxes-preserved?
           post-reset-tx-seq0-accepted? rollback-under-60s-verified?]}]
  (let [pre-b (long0 pre-blobs-count)
        post-b (long0 post-blobs-count)
        ptr-cnt (long0 pointers-verified-count)
        post-ep (long (if (integer? post-chain-epoch) post-chain-epoch -1))
        blobs-lost? (or (<= pre-b 0) (< post-b pre-b))
        ptr-mismatch? (or (str/blank? (str pre-pointers-digest))
                          (not= (str pre-pointers-digest) (str post-pointers-digest))
                          (<= ptr-cnt 0))
        same-genesis? (or (str/blank? (str post-genesis-cid))
                          (= (str pre-genesis-cid) (str post-genesis-cid)))
        bad-epoch? (not= 0 post-ep)
        effects (cond-> []
                  blobs-lost?
                  (conj {:effect :diagnose :reason :genesis-reset-cas-blobs-lost :pre pre-b :post post-b})
                  ptr-mismatch?
                  (conj {:effect :diagnose :reason :genesis-reset-pointers-digest-mismatch
                         :pre pre-pointers-digest :post post-pointers-digest :count ptr-cnt})
                  same-genesis?
                  (conj {:effect :diagnose :reason :genesis-reset-missing-new-genesis-cid})
                  bad-epoch?
                  (conj {:effect :diagnose :reason :genesis-reset-chain-epoch-not-zero :epoch post-ep})
                  (not (true? light-node-chain-cache-cleared?))
                  (conj {:effect :diagnose :reason :light-node-stale-chain-cache-not-cleared})
                  (not (true? light-node-identity-and-keyboxes-preserved?))
                  (conj {:effect :diagnose :reason :light-node-identity-or-keybox-lost})
                  (not (true? post-reset-tx-seq0-accepted?))
                  (conj {:effect :diagnose :reason :post-reset-tx-seq0-rejected})
                  (not (true? rollback-under-60s-verified?))
                  (conj {:effect :diagnose :reason :genesis-reset-rollback-unverified}))]
    {:ok? (empty? effects)
     :issues (mapv :reason effects)
     :effects effects}))

(defn evaluate-gate-a-v2-cutover-probe
  "Pure Sans-IO evaluator for Gate `G-A` (`Wave 49b` `S-GA-1..6` — `Axiom 3253`, `3263`):
   Verifies zero-flag `:v 2` defaults at `t=0`, unconditional `:v 1` wire retirement with
   `0` false downgrade bans, shadow-pin scaffolding deletion, 6-validator BFT mesh health,
   headless-browser `/app/` `:v 2` `getArtifact` + `principal_id`/`sig_alg` status verification,
   and `<60s` rollback. Emits counted `:diagnose` effects on any failure (Rules 2 & 5)."
  [{:keys [zero-flag-emit-v2? v1-wire-rejected-at-t0? false-downgrade-ban-count
           shadow-pin-scaffolding-deleted? bft-consensus-healthy?
           browser-app-v2-storage-rpc-ok? rollback-under-60s-verified?]}]
  (let [bans (long0 false-downgrade-ban-count)
        effects (cond-> []
                  (not (true? zero-flag-emit-v2?))
                  (conj {:effect :diagnose :reason :gate-a-zero-flag-not-emitting-v2})
                  (not (true? v1-wire-rejected-at-t0?))
                  (conj {:effect :diagnose :reason :gate-a-v1-wire-not-rejected-at-t0})
                  (pos? bans)
                  (conj {:effect :diagnose :reason :gate-a-false-downgrade-bans-detected :count bans})
                  (not (true? shadow-pin-scaffolding-deleted?))
                  (conj {:effect :diagnose :reason :gate-a-shadow-pin-scaffolding-present})
                  (not (true? bft-consensus-healthy?))
                  (conj {:effect :diagnose :reason :gate-a-bft-consensus-unhealthy})
                  (not (true? browser-app-v2-storage-rpc-ok?))
                  (conj {:effect :diagnose :reason :gate-a-browser-v2-storage-rpc-failed})
                  (not (true? rollback-under-60s-verified?))
                  (conj {:effect :diagnose :reason :gate-a-rollback-unverified}))]
    {:ok? (empty? effects)
     :issues (mapv :reason effects)
     :effects effects}))

(defn evaluate-gate-b1b2-legacy-removal-probe
  "Pure Sans-IO evaluator for Gate `G-B1/B2` (`S-GB-1..3` — `Axiom 3253`, `Lumen 793`):
   Verifies every relay serves `404` for `/app/legacy.{html,js}` and `200` for `/app/`,
   removed legacy top-level `argv[0]` verbs fail closed, `wait --events-out <file>` succeeds
   with zero keystore load, all relays run `encrypted-keystore-0600`, and `0` `:legacy-verb-used`
   diagnostics occur. Emits counted `:diagnose` effects on any failure (Rules 2 & 5)."
  [{:keys [legacy-asset-statuses canonical-app-statuses legacy-top-level-verb-rejected?
           wait-events-out-zero-keystore-ok? all-relays-encrypted-keystore-0600?
           legacy-verb-used-count]}]
  (let [leg-st (vec (or legacy-asset-statuses []))
        app-st (vec (or canonical-app-statuses []))
        leg-used (long0 legacy-verb-used-count)
        legacy-not-404? (or (empty? leg-st) (not (every? #(= 404 (long0 %)) leg-st)))
        app-not-200? (or (empty? app-st) (not (every? #(= 200 (long0 %)) app-st)))
        effects (cond-> []
                  legacy-not-404?
                  (conj {:effect :diagnose :reason :gate-b1-legacy-assets-still-served :statuses leg-st})
                  app-not-200?
                  (conj {:effect :diagnose :reason :gate-b1-canonical-app-unhealthy :statuses app-st})
                  (not (true? legacy-top-level-verb-rejected?))
                  (conj {:effect :diagnose :reason :gate-b2-legacy-top-level-verb-accepted})
                  (not (true? wait-events-out-zero-keystore-ok?))
                  (conj {:effect :diagnose :reason :gate-b2-wait-events-out-zero-keystore-failed})
                  (not (true? all-relays-encrypted-keystore-0600?))
                  (conj {:effect :diagnose :reason :gate-b2-non-encrypted-keystore-tier})
                  (pos? leg-used)
                  (conj {:effect :diagnose :reason :gate-b2-legacy-verb-used-nonzero :count leg-used}))]
    {:ok? (empty? effects)
     :issues (mapv :reason effects)
     :effects effects}))

(defn evaluate-gate-c2a-active-cutover-probe
  "Pure Sans-IO evaluator for Gate `G-C2a` (`Axiom 3276/3277`, `Lumen 821`):
   Verifies `3/3` relays run `:active-cutover` / `:genesis-reserved`, Schema v2 checkpoint
   digest binds `[:durable :bridge/htlc]` + active Cell ledger, `0` Cell divergences/errors
   occur, 5-origin live transactions settle cleanly, and `<60s` rollback holds.
   Emits counted `:diagnose` effects on any failure (Rules 2 & 5)."
  [{:keys [all-relays-active-cutover? schema-v2-digest-binds-htlc-and-cells?
           zero-cell-divergences-and-errors? five-origin-live-txs-settled?
           rollback-under-60s-verified?]}]
  (let [effects (cond-> []
                  (not (true? all-relays-active-cutover?))
                  (conj {:effect :diagnose :reason :gate-c2a-relays-not-in-active-cutover})
                  (not (true? schema-v2-digest-binds-htlc-and-cells?))
                  (conj {:effect :diagnose :reason :gate-c2a-schema-v2-checkpoint-digest-unbound})
                  (not (true? zero-cell-divergences-and-errors?))
                  (conj {:effect :diagnose :reason :gate-c2a-cell-divergences-or-errors-nonzero})
                  (not (true? five-origin-live-txs-settled?))
                  (conj {:effect :diagnose :reason :gate-c2a-five-origin-live-txs-unverified})
                  (not (true? rollback-under-60s-verified?))
                  (conj {:effect :diagnose :reason :gate-c2a-rollback-unverified}))]
    {:ok? (empty? effects)
     :issues (mapv :reason effects)
     :effects effects}))

(defn evaluate-gate-d-shell-collapse-probe
  "Pure Sans-IO evaluator for Gate `G-D` (`Axiom 3276` Mechanical Shell Collapse):
   Verifies strictly negative net `src/` LOC delta, `0` new `src/` atoms (`Rule 4`),
   `100%` CLI flag inventory parity (`Rule 6`), zero-waiver `soak-suite` pass, and
   `<60s` rollback. Emits counted `:diagnose` effects on any failure (Rules 2 & 5)."
  [{:keys [net-loc-delta new-src-atoms-count cli-flag-inventory-parity?
           soak-suite-zero-waivers-ok? rollback-under-60s-verified?]}]
  (let [loc (long (if (integer? net-loc-delta) net-loc-delta 0))
        atoms (long0 new-src-atoms-count)
        effects (cond-> []
                  (not (neg? loc))
                  (conj {:effect :diagnose :reason :gate-d-net-loc-not-negative :net-loc-delta loc})
                  (not (zero? atoms))
                  (conj {:effect :diagnose :reason :gate-d-new-src-atoms-introduced :count atoms})
                  (not (true? cli-flag-inventory-parity?))
                  (conj {:effect :diagnose :reason :gate-d-cli-flag-inventory-drift})
                  (not (true? soak-suite-zero-waivers-ok?))
                  (conj {:effect :diagnose :reason :gate-d-soak-suite-failed})
                  (not (true? rollback-under-60s-verified?))
                  (conj {:effect :diagnose :reason :gate-d-rollback-unverified}))]
    {:ok? (empty? effects)
     :issues (mapv :reason effects)
     :effects effects}))

(defn compute-probe-voucher-epochs
  "Pure Sans-IO Option B epoch-0-safe voucher window calculator for live probes.
   Clamps `cur-ep` at `>= 0` (never clamping to gen-1 `370k` epoch floors) and ensures
   `0 <= issued-epoch <= effective-epoch < expiry-epoch` even immediately after an
   Option B genesis reset (`epoch == 0..2`)."
  ([cur-ep]
   (compute-probe-voucher-epochs cur-ep 40))
  ([cur-ep ttl-epochs]
   (let [ep (max 0 (long (if (integer? cur-ep) cur-ep 0)))
         ttl (max 1 (long (if (integer? ttl-epochs) ttl-epochs 40)))]
     {:effective-epoch ep
      :issued-epoch (max 0 (- ep 2))
      :expiry-epoch (+ ep ttl)})))

(defn evaluate-gate-b3-pqc-genesis-key-migration-probe
  "Pure Sans-IO evaluator for Gate `G-B3` (`Axiom 3278` PQC-Only `302a30 -> echp1` Key Migration):
   Verifies `0` unmigrated legacy `302a30...` genesis/quorum/validator authority roots remain,
   `2-of-3 W4_MS` `0x04` ML-DSA-65 quorum pointer co-sign & verification holds, all validators &
   Circle seats verify under `echp1...`, and `<60s` rollback holds.
   Emits counted `:diagnose` effects on any failure (Rules 2 & 5)."
  [{:keys [legacy-302a30-authority-count w4-ms-0x04-quorum-verified?
           all-validators-and-seats-echp1? rollback-under-60s-verified?]}]
  (let [leg (long0 legacy-302a30-authority-count)
        effects (cond-> []
                  (pos? leg)
                  (conj {:effect :diagnose :reason :gate-b3-legacy-302a30-authorities-remain :count leg})
                  (not (true? w4-ms-0x04-quorum-verified?))
                  (conj {:effect :diagnose :reason :gate-b3-w4-ms-0x04-quorum-unverified})
                  (not (true? all-validators-and-seats-echp1?))
                  (conj {:effect :diagnose :reason :gate-b3-validators-or-seats-not-echp1})
                  (not (true? rollback-under-60s-verified?))
                  (conj {:effect :diagnose :reason :gate-b3-rollback-unverified}))]
    {:ok? (empty? effects)
     :issues (mapv :reason effects)
     :effects effects}))

(defn evaluate-gate-c2b-five-ledger-deletion-probe
  "Pure Sans-IO evaluator for Gate `G-C2b` (`Axiom 3276` Five Legacy Ledger & Shadow-Mirror Deletion):
   Verifies `3/3` relays run `:active-cutover` past the `>= min-soak-epochs` (`180`) post-cutover
   soak floor, Schema v3 checkpoint digest (`\"bitecho-state-checkpoint-v3\"`) is invariant to all 5
   deleted legacy maps while remaining tamper-evident on `:cells`, all 7 dead shadow-mirror/dual-write
   defs are deleted, and `<60s` rollback holds. Emits counted `:diagnose` effects on any failure (Rules 2 & 5)."
  [{:keys [all-relays-active-cutover? min-finalized-epoch min-soak-epochs
           schema-v3-digest-legacy-invariant-and-cell-bound?
           seven-shadow-mirror-defs-deleted? rollback-under-60s-verified?]
    :or {min-soak-epochs 180}}]
  (let [fin-ep (long0 min-finalized-epoch)
        floor-ep (max 1 (long0 min-soak-epochs))
        effects (cond-> []
                  (not (true? all-relays-active-cutover?))
                  (conj {:effect :diagnose :reason :gate-c2b-relays-not-in-active-cutover})
                  (< fin-ep floor-ep)
                  (conj {:effect :diagnose :reason :gate-c2b-post-cutover-soak-floor-unmet
                         :min-finalized-epoch fin-ep :min-soak-epochs floor-ep})
                  (not (true? schema-v3-digest-legacy-invariant-and-cell-bound?))
                  (conj {:effect :diagnose :reason :gate-c2b-schema-v3-digest-invalid})
                  (not (true? seven-shadow-mirror-defs-deleted?))
                  (conj {:effect :diagnose :reason :gate-c2b-shadow-mirror-defs-still-present})
                  (not (true? rollback-under-60s-verified?))
                  (conj {:effect :diagnose :reason :gate-c2b-rollback-unverified}))]
    {:ok? (empty? effects)
     :issues (mapv :reason effects)
     :effects effects}))
