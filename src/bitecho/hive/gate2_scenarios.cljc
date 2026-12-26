(ns bitecho.hive.gate2-scenarios
  "Pure Sans-IO (`AGENTS.md` Rules 1, 2, 4, 5) Gate 2 Scenario-Based Soak Evaluators
   and Single-Authority Pin-Persist Lifecycle Reducer (`G2-SIM-1`, `G2-SIM-2`,
   `G2-LIVE-1`, `G2-LIVE-2`, `S-LN-RECYCLE`, `S-INFRA-ROLL`, and `30m`/`>=180`-epoch
   post-roll shadow tail).

   - `0` atoms, `0` I/O, `0` wall-clock calls, `0` unseeded randomness.
   - Replaces passive `>=24h` wall-clock waiting with deterministic + behavioral evidence
     and permanent regression ratchets (`Axiom seq 3184` Simon GO)."
  (:require [bitecho.hive.soak-gate :as sg]
            [clojure.string :as str]))

(def suite-version
  "Canonical identifier for the Gate 2 Scenario-Based Soak Pack."
  "gate2-scenario-pack-v1")

(def shadow-tail-floors
  "Consented post-roll live shadow tail minimums (`Axiom seq 3184`)."
  {:min-elapsed-min 30.0
   :min-elapsed-epochs 180
   :max-unpin-rollback-ms 60000
   :max-epoch-skew 2})

(def required-scenario-ids
  "Ordered canonical IDs of the 6 Gate 2 scenario gates."
  [:g2-sim-1-ttl-unpin-saturation
   :g2-sim-2-alias-and-d5-matrix
   :g2-live-1-persist-and-fault
   :s-ln-recycle
   :g2-live-2-downgrade-probe
   :s-infra-roll-and-shadow-tail])

(defn evaluate-ttl-unpin-and-saturation
  "Pure evaluator for `G2-SIM-1` (Lumen S1 + S3):
   Verifies `10,080`-epoch sliding TTL survival for active peers, clean expiry for idle
   peers, `--envelope-v2-unpin-epoch` emergency kill-switch with `0` post-unpin downgrades,
   Tier A (`<=256`) non-eviction under `>4,096` Tier B flood, Tier B FIFO cap enforcement,
   and exact `:tier-b-order` cardinality."
  [{:keys [ttl-epochs active-peer-survived-ttl? idle-peer-expired-after-ttl?
           unpin-switch-cleared-le-epoch? post-unpin-downgrade-count
           tier-a-before tier-a-after tier-b-max tier-b-count tier-b-order-count]}]
  (let [ttl (long (or ttl-epochs 0))
        ta-pre (long (or tier-a-before 0))
        ta-post (long (or tier-a-after -1))
        tb-cap (long (or tier-b-max 4096))
        tb-cnt (long (or tier-b-count 0))
        tb-ord (long (or tier-b-order-count -1))
        post-dg (long (or post-unpin-downgrade-count -1))
        breaches (cond-> []
                   (< ttl 10080) (conj :ttl-below-10080-epochs)
                   (not (true? active-peer-survived-ttl?)) (conj :active-peer-expired-prematurely)
                   (not (true? idle-peer-expired-after-ttl?)) (conj :idle-peer-did-not-expire)
                   (not (true? unpin-switch-cleared-le-epoch?)) (conj :unpin-switch-failed)
                   (not (zero? post-dg)) (conj :post-unpin-false-downgrade)
                   (or (not (pos? ta-pre)) (not= ta-pre ta-post)) (conj :tier-a-evicted-or-missing)
                   (or (not (pos? tb-cnt)) (> tb-cnt tb-cap)) (conj :tier-b-cap-exceeded)
                   (not= tb-cnt tb-ord) (conj :tier-b-order-desync))]
    {:ok? (empty? breaches)
     :ttl-epochs ttl
     :tier-a-preserved? (= ta-pre ta-post)
     :tier-b-bounded? (<= tb-cnt tb-cap)
     :breaches breaches}))

(defn evaluate-alias-and-d5-matrix
  "Pure evaluator for `G2-SIM-2` (Wave 49 post-D5 deletion):
   Verifies across all 3 shells (`:full-node`, `:light-node`, `:browser`):
   - Authenticate-Before-Pin: `unauth-v2-pins == 0` and `unauth-v1-downgrades == 0`;
   - Finding A: rotated ML-DSA-65 (`echp1...`) `:v 2` pin + rotated/classical (`302a30...` /
     `64-hex` / `ech1`) unicast/control `:v 1` frame positively increments downgrade count (`> 0`);
   - Wave 49 `D5` hard-deletion: `:v 1` gossip/broadcast from a pinned `:v 2` peer ALSO positively
     increments downgrade count (`> 0`) while `mixed_subnet_v1_gossip_allowed_count` remains `0`."
  [{:keys [unauth-v2-pins unauth-v1-downgrades shells]}]
  (let [u-v2 (long (or unauth-v2-pins -1))
        u-v1 (long (or unauth-v1-downgrades -1))
        req-shells [:full-node :light-node :browser]
        sh-map (if (map? shells) shells {})
        per-shell
        (into {}
              (map (fn [sk]
                     (let [m (get sh-map sk)
                           uni-dg (long (or (:rotated-unicast-downgrades m) 0))
                           d5-dg (long (or (:d5-mixed-gossip-downgrades m) 0))
                           d5-obs (long (or (:d5-mixed-gossip-observed m) -1))
                           issues (cond-> []
                                    (not (map? m)) (conj :missing-shell-sample)
                                    (<= uni-dg 0) (conj :finding-a-rotated-unicast-downgrade-missed)
                                    (<= d5-dg 0) (conj :wave49-d5-gossip-downgrade-missed)
                                    (not (zero? d5-obs)) (conj :wave49-d5-mixed-gossip-exemption-not-deleted))]
                       [sk {:ok? (empty? issues)
                            :issues issues}]))
                   req-shells))
        breaches (cond-> []
                   (not (zero? u-v2)) (conj :unauthenticated-v2-pinned)
                   (not (zero? u-v1)) (conj :unauthenticated-v1-spoofed-downgrade)
                   (some #(not (:ok? (val %))) per-shell) (conj :shell-alias-or-d5-breach))]
    {:ok? (empty? breaches)
     :per-shell per-shell
     :breaches breaches}))

(defn- diag-effect
  [reason detail]
  (merge {:effect :diagnose :reason reason} detail))

(defn- bump-diag
  [st k]
  (update-in st [:diagnostics k] (fnil inc 0)))

(defn init-pin-persist-shell
  "Initializes a single-authority generation-tagged pin-persistence lifecycle state (`Rule 4`)."
  [{:keys [pin-persist?] :or {pin-persist? true}}]
  {:generation 1
   :phase :running
   :pin-persist? (boolean pin-persist?)
   :pins #{}
   :persisted #{}
   :last-error nil
   :diagnostics {:ignored-stale 0}})

(defn transition-pin-persist-shell
  "Pure `(transition state event) -> [new-state effects]` reducer (`AGENTS.md` Rules 4 & 5)
   modeling `G2-LIVE-1` disk persistence, fsync/corruption fault injection, `M1` flip-off
   non-resurrection, stale-generation callback rejection, and `S-LN-RECYCLE` container
   recycle / `P-UPD-1` hot binary swap."
  [state {:keys [type generation peer pins error]}]
  (let [cur-gen (long (or (:generation state) 1))
        ev-gen (when (some? generation) (long generation))]
    (if (and (some? ev-gen) (< ev-gen cur-gen))
      [(bump-diag state :ignored-stale)
       [(diag-effect :ignored-stale {:event-type type :generation ev-gen :current cur-gen})]]
      (case type
        :pin-peer
        (if (and (:pin-persist? state) (string? peer) (not (str/blank? peer)))
          [(update state :pins (fnil conj #{}) peer) []]
          [state []])

        :flush-persist-ok
        (if (:pin-persist? state)
          [(assoc state :persisted (set (:pins state)) :last-error nil)
           [{:effect :persist-disk :mode "0600" :count (count (:pins state))}]]
          [state []])

        :flush-persist-fail
        (let [err-msg (str (or error "persist-failed"))]
          [(-> state
               (assoc :last-error err-msg)
               (bump-diag :shadow-pin-persist-failed))
           [(diag-effect :shadow-pin-persist-failed {:error err-msg :generation cur-gen})]])

        :persist-ack
        (if (:pin-persist? state)
          [(assoc state :persisted (set (or pins (:pins state))) :last-error nil) []]
          [state []])

        :clean-restart
        (let [next-gen (inc cur-gen)
              hydrated (if (:pin-persist? state) (set (:persisted state)) #{})]
          [(assoc state
                  :generation next-gen
                  :phase :running
                  :pins hydrated
                  :last-error nil)
           [{:effect :hydrate-disk :generation next-gen :count (count hydrated)}]])

        :corrupt-file-restart
        (let [next-gen (inc cur-gen)]
          [(-> state
               (assoc :generation next-gen
                      :phase :running
                      :pins #{}
                      :persisted #{}
                      :last-error "corrupt-shadow-pin-file")
               (bump-diag :shadow-pin-corrupt-hydrated-empty))
           [(diag-effect :shadow-pin-corrupt-hydrated-empty {:generation next-gen})]])

        :flip-off-restart
        (let [next-gen (inc cur-gen)]
          [(assoc state
                  :generation next-gen
                  :phase :running
                  :pin-persist? false
                  :pins #{}
                  :last-error nil)
           [{:effect :hydrate-skipped-disabled :generation next-gen}]])

        :flip-on-restart
        (let [next-gen (inc cur-gen)
              hydrated (set (:persisted state))]
          [(assoc state
                  :generation next-gen
                  :phase :running
                  :pin-persist? true
                  :pins hydrated
                  :last-error nil)
           [{:effect :hydrate-disk :generation next-gen :count (count hydrated)}]])

        (:ln-container-recycle :p-upd-1-hot-swap)
        (let [next-gen (inc cur-gen)
              saved (if (:pin-persist? state) (set (:pins state)) (set (:persisted state)))
              hydrated (if (:pin-persist? state) saved #{})]
          [(assoc state
                  :generation next-gen
                  :phase :running
                  :persisted saved
                  :pins hydrated
                  :last-error nil)
           [{:effect :recycle-or-swap-complete :kind type :generation next-gen :count (count hydrated)}]])

        [(bump-diag state :unknown-lifecycle-event)
         [(diag-effect :unknown-lifecycle-event {:event-type type})]]))))

(defn evaluate-live-downgrade-probe
  "Pure evaluator for `G2-LIVE-2` (Wave 49 post-D5 deletion):
   Requires ephemeral throwaway rotated test keypair to prove:
   - `:v 2` pin reception (`ephemeral-v2-rx-delta > 0`),
   - positive `>= +1` downgrade detection on `:v 1` gossip (`ephemeral-d5-gossip-downgrade-delta > 0`),
   - positive `>= +1` downgrade detection on rotated-alias unicast `:v 1`
     (`ephemeral-unicast-downgrade-delta > 0`) with 16-char `observed-last-downgrade-peer-hash`
     matching `expected-peer-hash`, AND
   - `0` unexpected downgrades across all real Circle seats, Greeter, N-1 peer, and Browser."
  [{:keys [ephemeral-v2-rx-delta ephemeral-d5-gossip-downgrade-delta
           ephemeral-unicast-downgrade-delta expected-peer-hash
           observed-last-downgrade-peer-hash legitimate-peers-downgrade-delta]}]
  (let [rx-d (long (or ephemeral-v2-rx-delta 0))
        d5-d (long (or ephemeral-d5-gossip-downgrade-delta 0))
        uni-d (long (or ephemeral-unicast-downgrade-delta 0))
        leg-d (long (or legitimate-peers-downgrade-delta -1))
        exp-h (when (string? expected-peer-hash) (str/lower-case (str/trim expected-peer-hash)))
        obs-h (when (string? observed-last-downgrade-peer-hash)
                (str/lower-case (str/trim observed-last-downgrade-peer-hash)))
        hash-ok? (boolean (and exp-h (= 16 (count exp-h)) (= exp-h obs-h)))
        breaches (cond-> []
                   (<= rx-d 0) (conj :ephemeral-v2-pin-not-observed)
                   (<= d5-d 0) (conj :ephemeral-d5-gossip-downgrade-not-detected)
                   (<= uni-d 0) (conj :ephemeral-unicast-downgrade-not-detected)
                   (not hash-ok?) (conj :downgrade-peer-hash-mismatch)
                   (not (zero? leg-d)) (conj :legitimate-peer-false-downgrade))]
    {:ok? (empty? breaches)
     :hash-matched? hash-ok?
     :breaches breaches}))

(defn evaluate-infra-roll-and-shadow-tail
  "Pure evaluator for `S-INFRA-ROLL` + `30m`/`>=180`-epoch post-roll live shadow tail:
   Verifies follower `ns3` restart pin survival, `epoch-skew <= 2`, `0` HTTP 5xx drops,
   `<60s` `--envelope-v2-unpin-epoch` emergency rollback drill, `>=30m` & `>=180`-epoch
   clean post-roll tail with `0` legitimate downgrades, §7.2 telemetry ceilings green,
   and Hard Holds (`pin_enforce=false`, `cell_shadow=false`) strictly OFF."
  [{:keys [persisted-before-restart persisted-after-restart epoch-skew http-5xx-count
           unpin-rollback-elapsed-ms unpin-rollback-cleared?
           tail-elapsed-min tail-elapsed-epochs tail-legitimate-downgrades
           telemetry pin-enforce-enabled?]}]
  (let [p-pre (long (or persisted-before-restart 0))
        p-post (long (or persisted-after-restart -1))
        skew (long (or epoch-skew 999))
        err-5xx (long (or http-5xx-count -1))
        unpin-ms (long (or unpin-rollback-elapsed-ms 999999))
        t-min (double (or tail-elapsed-min 0.0))
        t-ep (long (or tail-elapsed-epochs 0))
        leg-dg (long (or tail-legitimate-downgrades -1))
        tel-breaches (sg/check-telemetry-ceilings telemetry)
        cell-on? (true? (:cell-shadow-active? telemetry))
        pin-enf? (true? pin-enforce-enabled?)
        breaches (cond-> []
                   (or (not (pos? p-pre)) (< p-post p-pre)) (conj :restart-lost-persisted-pins)
                   (> skew (:max-epoch-skew shadow-tail-floors)) (conj :epoch-skew-exceeded)
                   (not (zero? err-5xx)) (conj :http-5xx-during-infra-roll)
                   (> unpin-ms (:max-unpin-rollback-ms shadow-tail-floors)) (conj :unpin-rollback-exceeded-60s)
                   (not (true? unpin-rollback-cleared?)) (conj :unpin-rollback-did-not-clear)
                   (< t-min (:min-elapsed-min shadow-tail-floors)) (conj :shadow-tail-minutes-below-30m)
                   (< t-ep (:min-elapsed-epochs shadow-tail-floors)) (conj :shadow-tail-epochs-below-180)
                   (not (zero? leg-dg)) (conj :shadow-tail-legitimate-downgrades-nonzero)
                   (seq tel-breaches) (conj :telemetry-ceiling-breach)
                   pin-enf? (conj :hard-hold-pin-enforce-enabled)
                   cell-on? (conj :hard-hold-cell-shadow-enabled))]
    {:ok? (empty? breaches)
     :telemetry-breaches tel-breaches
     :breaches breaches}))

(defn evaluate-gate2-exit-readiness
  "Aggregates all 6 Gate 2 scenarios (`G2-SIM-1`, `G2-SIM-2`, `G2-LIVE-1`, `S-LN-RECYCLE`,
   `G2-LIVE-2`, `S-INFRA-ROLL` + `30m`/`>=180`-epoch tail) into a deterministic Gate 2 exit
   verdict. Note: Gate 3 (`env2_pin_enforce=true`) STILL requires explicit Simon GO."
  [{:keys [candidate-sha scenario-results hard-hold-violations]}]
  (let [res (if (map? scenario-results) scenario-results {})
        holds (vec (distinct (or hard-hold-violations [])))
        missing (vec (remove #(contains? res %) required-scenario-ids))
        failed (vec (filter #(and (contains? res %)
                                  (not= :pass (:status (get res %))))
                            required-scenario-ids))
        passed (vec (filter #(= :pass (:status (get res %))) required-scenario-ids))
        block-reasons (cond-> []
                        (seq missing) (conj :missing-gate2-scenarios)
                        (seq failed) (conj :failed-gate2-scenarios)
                        (seq holds) (conj :hard-hold-violation))]
    {:suite-version suite-version
     :candidate-sha (str (or candidate-sha "unknown"))
     :ready-for-gate3-review? (empty? block-reasons)
     :simon-go-still-required? true
     :passed-count (count passed)
     :total-count (count required-scenario-ids)
     :passed passed
     :missing missing
     :failed failed
     :hard-hold-violations holds
     :block-reasons block-reasons
     :scenario-results res}))
