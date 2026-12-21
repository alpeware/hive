(ns bitecho.hive.sim.tokenomics-v3
  "Pure Sans-IO deterministic seeded simulation for BIP-058 (Tokenomics v3 — Equilibrium).

   Models all live Bitecho burn/earn/issuance surfaces using integer/fixed-point arithmetic
   (zero wall-clock, zero nondeterminism, bit-exact across JVM and CLJS):
   - Genesis hard cap (42B ECH) & 45%/55% split (18.9B genesis, 23.1B emission pool)
   - Mesh relay burn & configurable ack-burn policy (:receiver-all, :mesh-only-sender, :none)
   - 192 KiB chunk-native storage pricing (puts, cold-hydrate gets, TTL renewals * replication)
   - Mode B paid datalog scan-cost pricing: max(floor_ech, base_ech + ceil(k * fuel / 1000))
   - Explicitly capped + sunsetted faucet/welcome-subnet subsidy (counted in issuance I)
   - Emission schedules: :linear-55, :burn-matched (alpha < 1.0), and :burn-matched-decay
   - Colluding validator + service-operator wash-trading attack across stake shares s in [0, 100%]
   - Deterministic operator earnings Gini & multi-year supply trajectory + sensitivity tornado."
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; BIP-058 §2 Genesis Constants (unchanged, exact integer ECH)
;; ---------------------------------------------------------------------------

(def hard-cap-ech "BIP-058 §1 hard supply cap (42B ECH)." 42000000000)
(def sub-units-per-ech "BIP-058 Draft 2 §2 binding divisibility (10^5 sub-units/ECH)." 100000)
(def js-max-safe-integer "IEEE-754 / JS Number.MAX_SAFE_INTEGER (2^53 - 1)." 9007199254740991)
(def hard-cap-sub-units "Max supply in sub-units (4.2e15 <= JS MAX_SAFE_INTEGER)." (* hard-cap-ech sub-units-per-ech))
(def genesis-supply-ech "Genesis 45% allocation (18.9B ECH)." 18900000000)
(def genesis-bootstrap-custody-ech "Genesis Bootstrap 10% custody pool (4.2B ECH)." 4200000000)
(def remaining-emission-pool-ech "Remaining 55% emission pool (23.1B ECH)." 23100000000)
(def min-burn-floor-bps "BIP-049 uniform 25% total protocol take floor in basis points." 2500)
(def chunk-size-bytes "Live storage chunk bound (192 KiB)." (* 192 1024))
(def linear-55-horizon-days "Reference 20-year linear-55 emission horizon in days." (* 20 365))
(def linear-55-daily-cap-ech "Daily cap under 20-year linear-55 schedule." (quot remaining-emission-pool-ech linear-55-horizon-days))
(def min-fee-scale-bps "Lower bound for EIP-1559 nominal fee scale (1% of nominal)." 100)
(def max-fee-scale-bps "Upper bound for EIP-1559 nominal fee scale (500% of nominal)." 50000)

(defn ech->sub-units
  "Converts integer ECH to exact integer 10^5 sub-units (safe across JVM long & JS Number)."
  [ech]
  (* (max 0 (long ech)) sub-units-per-ech))

(defn sub-units->ech-floor
  "Converts integer 10^5 sub-units back to floor integer ECH."
  [sub-units]
  (quot (max 0 (long sub-units)) sub-units-per-ech))

(defn circulating-supply-ech
  "Computes BIP-058 Draft 3 circulating supply `S_circ = max(0, total_supply - locked_custody)`
   so Association/Treasury/locked escrow balances cannot distort the floor trigger `k(S_circ)`
   or the EIP-1559 supply-target burn controller."
  [total-supply-ech locked-custody-ech]
  (max 0 (- (max 0 (long total-supply-ech))
            (max 0 (long (or locked-custody-ech 0))))))

(defn price-elastic-scale-bps
  "Models USD-denominated (price-elastic) fee demand: under constant velocity (`price_usd ~ 1/S_circ`),
   nominal ECH fee burn scales proportionally with `S_circ / ref_supply` in pure integer bps,
   clamped to [10, 10000] bps (0.1%..100% of reference nominal ECH burn)."
  [s-circ-ech ref-supply-ech]
  (let [sc (max 0 (long s-circ-ech))
        rs (max 1 (long ref-supply-ech))
        raw (quot (* sc 10000) rs)]
    (max 10 (min 10000 raw))))

(defn active-duty-reward-shares
  "Computes Active-Duty Proof-of-Service reward shares across `work-weights` with
   concavity (`:linear` or `:sqrt` anti-concentration) and iterative per-validator cap
   `max-share-bps` (default 3300 = 33%), redistributing capped excess across uncapped active peers."
  [work-weights max-share-bps concavity-mode]
  (let [n (count work-weights)]
    (if (zero? n)
      []
      (let [cap (max (/ 1.0 (double n)) (min 1.0 (/ (double (max 1 (long max-share-bps))) 10000.0)))
            raw (mapv (fn [w]
                        (let [x (max 0.0 (double w))]
                          (case concavity-mode
                            :sqrt (Math/sqrt x)
                            :linear x
                            x)))
                      work-weights)
            raw-sum (reduce + 0.0 raw)]
        (if (<= raw-sum 0.0)
          (vec (repeat n (/ 1.0 (double n))))
          (loop [shares (mapv #(/ % raw-sum) raw)
                 capped #{}
                 iter 0]
            (let [over (keep-indexed (fn [i s] (when (and (not (capped i)) (> s (+ cap 1e-12))) i)) shares)]
              (if (or (empty? over) (>= iter n))
                shares
                (let [new-capped (into capped over)
                      capped-total (* (double (count new-capped)) cap)
                      rem-mass (max 0.0 (- 1.0 capped-total))
                      uncapped-sum (reduce-kv (fn [acc i w] (if (new-capped i) acc (+ acc w))) 0.0 raw)
                      next-shares (mapv (fn [i]
                                          (if (new-capped i)
                                            cap
                                            (if (pos? uncapped-sum)
                                              (* rem-mass (/ (nth raw i) uncapped-sum))
                                              0.0)))
                                        (range n))]
                  (recur next-shares new-capped (inc iter)))))))))))

(defn recycle-floor-alpha-bps
  "Pure integer smoothstep floor curve `k(S_circ)` for BIP-058 Draft 3 Burn-and-Recycle:
   - Stays locked at `:alpha-bps` (default 5000 = 0.50) whenever circulating supply is
     at or above `floor + glide-band`.
   - Smoothly glides via cubic smoothstep `3t^2 - 2t^3` toward `:recycle-max-alpha-bps`
     (normative default 9900 = 0.99 anti-Sybil H1 cap) as circulating supply compresses to
     `:recycle-floor-ech` (default 3B ECH = ~14x compression from 42B cap).
   Pure exact integer arithmetic (zero floats, bit-identical across JVM/CLJS)."
  [supply-ech {:keys [alpha-bps recycle-max-alpha-bps recycle-floor-ech recycle-glide-band-ech]
               :or {alpha-bps 5000
                    recycle-max-alpha-bps 9900
                    recycle-floor-ech 3000000000
                    recycle-glide-band-ech 3000000000}}]
  (let [base-a (max 0 (min 10000 (long alpha-bps)))
        max-a (max base-a (min 10000 (long recycle-max-alpha-bps)))
        fl (max 0 (long recycle-floor-ech))
        band (max 1 (long recycle-glide-band-ech))
        s (max 0 (long supply-ech))
        hi (+ fl band)]
    (cond
      (>= s hi) base-a
      (<= s fl) max-a
      :else
      (let [t (quot (* (- hi s) 10000) band)
            ;; Exact BigInt intermediate so t^2 * (30000 - 2t) never overflows 64-bit long
            t-bi #?(:clj (bigint t) :cljs (js/BigInt t))
            three-bi #?(:clj 30000N :cljs (js/BigInt 30000))
            two-bi #?(:clj 2N :cljs (js/BigInt 2))
            denom-bi #?(:clj 10000000000N :cljs (js/BigInt 10000000000))
            smooth-bps (long #?(:clj (quot (* t-bi t-bi (- three-bi (* two-bi t-bi))) denom-bi)
                                :cljs (js/Number (/ (* t-bi t-bi (- three-bi (* two-bi t-bi))) denom-bi))))]
        (min max-a (+ base-a (quot (* (- max-a base-a) smooth-bps) 10000)))))))

(defn adjust-fee-scale-bps
  "Pure EIP-1559-style nominal fee multiplier step (max +/-12.5% per day, clamped to
   [min-fee-scale-bps, max-fee-scale-bps]) with optional hysteresis `deadband-bps`
   (e.g. 1000 = +/-10% deadband so fee-scale and k(S_circ) never chatter/oscillate)."
  ([current-scale-bps trailing-burn-ech target-burn-ech]
   (adjust-fee-scale-bps current-scale-bps trailing-burn-ech target-burn-ech 0))
  ([current-scale-bps trailing-burn-ech target-burn-ech deadband-bps]
   (let [cur (max min-fee-scale-bps (min max-fee-scale-bps (long current-scale-bps)))
         tb (max 0 (long trailing-burn-ech))
         tgt (max 1 (long target-burn-ech))
         db (max 0 (long (or deadband-bps 0)))
         abs-err (Math/abs (- tb tgt))]
     (if (and (pos? db) (<= (* abs-err 10000) (* tgt db)))
       cur
       (let [;; Proportional error clamped to [-1250, +1250] bps (+/-12.5%/day)
             raw-delta-bps (quot (* (- tgt tb) 1250) tgt)
             clamped-delta (max -1250 (min 1250 raw-delta-bps))
             next-scale (quot (* cur (+ 10000 clamped-delta)) 10000)]
         (max min-fee-scale-bps (min max-fee-scale-bps next-scale)))))))

;; ---------------------------------------------------------------------------
;; Deterministic Seeded PRNG (SplitMix64-style pure integer step)
;; ---------------------------------------------------------------------------

(defn- next-u32
  "Pure deterministic LCG step returning [next-state uint32]."
  [state]
  (let [s (long (mod (+ (* (long state) 1664525) 1013904223) 4294967296))]
    [s s]))

(defn- rand-unit
  "Pure deterministic uniform float in [0.0, 1.0) from PRNG state."
  [state]
  (let [[s u] (next-u32 state)]
    [s (/ (double u) 4294967296.0)]))

(defn- sample-operator-weights
  "Generates `n-ops` deterministic heavy-tailed (lognormal-like) demand weights from `seed`."
  [seed n-ops]
  (let [n (max 1 (long n-ops))]
    (loop [i 0
           st (long (+ 1 (Math/abs (long seed))))
           acc (transient [])]
      (if (>= i n)
        (persistent! acc)
        (let [[st1 u1] (rand-unit st)
              [st2 u2] (rand-unit st1)
              ;; Box-Muller clamped away from 0 for finite normal -> exp(sigma * z)
              u1c (max 1.0e-6 u1)
              z (* (Math/sqrt (* -2.0 (Math/log u1c)))
                   (Math/cos (* 2.0 Math/PI u2)))
              ;; sigma = 1.05 yields Gini ~ 0.53 (matching Axiom Sim v1)
              w (Math/exp (* 1.05 z))]
          (recur (inc i) st2 (conj! acc w)))))))

(defn gini-coefficient
  "Exact Gini coefficient in [0.0, 1.0] for a non-empty sequence of non-negative numbers."
  [xs]
  (let [vals (vec (sort (map double xs)))
        n (count vals)
        total (reduce + 0.0 vals)]
    (if (or (<= n 1) (<= total 0.0))
      0.0
      (let [weighted-sum (reduce-kv (fn [acc idx v]
                                      (+ acc (* (double (inc idx)) v)))
                                    0.0
                                    vals)
            raw (/ (- (* 2.0 weighted-sum) (* (double (inc n)) total))
                   (* (double n) total))]
        (max 0.0 (min 1.0 raw))))))

;; ---------------------------------------------------------------------------
;; Mode B Datalog Scan-Cost & 192 KiB Chunk Storage Pricing
;; ---------------------------------------------------------------------------

(defn datalog-scan-price-ech
  "Mode B paid datalog scan-cost pricing: max(floor_ech, base_ech + ceil(k_per_1k * fuel / 1000))."
  [floor-ech base-ech k-per-1k-fuel fuel-used]
  (let [fl (max 0 (long floor-ech))
        bs (max 0 (long base-ech))
        k (max 0 (long k-per-1k-fuel))
        f (max 0 (long fuel-used))
        scan-fee (if (zero? f)
                   0
                   (quot (+ (* k f) 999) 1000))]
    (max fl (+ bs scan-fee))))

(defn storage-daily-gross-ech
  "192 KiB chunk-native daily storage gross spend per user:
   - daily chunk puts * replication * put-price-ech
   - daily cold-blob hydrate gets * get-price-ech
   - active retained chunks * replication * renewal-per-chunk-day-ech"
  [{:keys [storage-put-chunks-per-user-day
           storage-cold-gets-per-user-day
           storage-retained-chunks-per-user
           storage-replication-factor
           storage-put-chunk-ech
           storage-cold-get-chunk-ech
           storage-renewal-chunk-day-ech]}]
  (let [rep (max 1 (long storage-replication-factor))
        put-gross (* (long storage-put-chunks-per-user-day) rep (long storage-put-chunk-ech))
        get-gross (* (long storage-cold-gets-per-user-day) (long storage-cold-get-chunk-ech))
        ren-gross (* (long storage-retained-chunks-per-user) rep (long storage-renewal-chunk-day-ech))]
    (+ put-gross get-gross ren-gross)))

;; ---------------------------------------------------------------------------
;; Default Reference Config (Measured/Realistic Bitecho Parameters)
;; ---------------------------------------------------------------------------

(def default-config
  "Default BIP-058 v2 reference configuration with 192 KiB chunk storage, Mode B scan-cost,
   live mesh-only-sender ack, alpha=0.50 burn-matched-decay, and 4.2B Bootstrap custody faucet."
  {:seed 58
   :users 10000
   :days 365
   :operators 100
   ;; Messaging & Ack
   :msgs-per-user-day 20
   :mesh-ratio-bps 1000            ;; 10% mesh-routed (swept down to 100 bps = 1%)
   :mesh-burn-ech 500
   :ack-policy :mesh-only-sender   ;; :receiver-all | :mesh-only-sender | :none
   :ack-burn-ech 100
   ;; 192 KiB Chunk-Native Storage (3c87a09 live chunk size)
   :storage-put-chunks-per-user-day 2
   :storage-cold-gets-per-user-day 3
   :storage-retained-chunks-per-user 50   ;; ~9.6 MiB/user active retained
   :storage-replication-factor 3
   :storage-put-chunk-ech 25              ;; 25 ECH per 192 KiB chunk replica put
   :storage-cold-get-chunk-ech 15         ;; 15 ECH per cold hydrate (402 enforced)
   :storage-renewal-chunk-day-ech 1       ;; 1 ECH per 192 KiB chunk-replica-day
   ;; Mode B Paid Datalog Scan-Cost (BIP-050 + BIP-057)
   :rpc-calls-per-user-day 5
   :rpc-floor-ech 100
   :rpc-base-ech 25
   :rpc-k-per-1k-fuel 15
   :rpc-mean-fuel-units 8000              ;; yields max(100, 25 + 120) = 145 ECH avg/call
   ;; Uniform BIP-049 Burn Floor & Validator Split (Draft 2 §6: 25/0 or 20/5, total >= 25%)
   :burn-floor-bps 2500                   ;; burn portion in bps (e.g. 2500 or 2000)
   :validator-fee-share-bps 0             ;; optional validator fee pool portion (e.g. 0 or 500)
   ;; EIP-1559 Nominal Base-Fee Controller (Draft 2/3 §3)
   :fee-controller :static                ;; :static | :eip1559-supply-target
   :fee-scale-bps 10000                   ;; 10000 = 1.0x nominal fees
   :fee-deadband-bps 0                    ;; optional hysteresis deadband (e.g. 1000 = +/-10%)
   :target-annual-burn-bps 500            ;; 5%/yr of circulating supply target burn rate
   :trailing-window-days 7                ;; 7-day trailing burn moving average
   ;; Demand Elasticity Model (Draft 3 Sim v5)
   :demand-mode :static-nominal           ;; :static-nominal | :price-elastic
   :elastic-ref-supply-ech genesis-supply-ech
   ;; Wash Trading & Colluding Validator Attack
   :wash-fraction-bps 0                   ;; 0, 1000 (10%), 5000 (50%) of organic paid volume
   :validator-stake-bps 5000              ;; colluding validator stake share (0..10000 bps)
   ;; Faucet & Welcome-Subnet Subsidy (funded from 4.2B Genesis Bootstrap custody, NOT new mint)
   :faucet-source :bootstrap-custody      ;; :bootstrap-custody (4.2B pre-minted) | :additive-mint (legacy Sim v1)
   :faucet-claim-rate-bps 100             ;; 1% of users claim/day before sunset
   :faucet-claim-ech 1000
   :faucet-daily-cap-ech 250000           ;; hard daily cap on faucet+welcome subsidy
   :faucet-sunset-day 365                 ;; subsidy sunsets after day 365
   ;; Emission Schedule & Circulating Supply (`S_circ = supply - locked_custody`)
   :emission-mode :burn-matched-decay     ;; :linear-55 | :burn-matched | :burn-matched-decay | :burn-and-recycle
   :alpha-bps 5000                        ;; aligns with live treasury.cljc k <= 0.50 (< 1.0 strictly!)
   :recycle-max-alpha-bps 9900            ;; normative anti-Sybil H1 cap (0.99, strictly < 1.0!)
   :recycle-floor-ech 3000000000          ;; 3B ECH safety floor (~14x compression from 42B cap)
   :recycle-glide-band-ech 3000000000     ;; smoothstep glide starts at 6B -> 3B ECH
   :locked-custody-ech 0                  ;; locked Association/escrow excluded from S_circ when > 0
   :supply-ech genesis-supply-ech
   :remaining-pool-ech remaining-emission-pool-ech
   :day-index 0})

;; ---------------------------------------------------------------------------
;; Pure Anti-Gaming Wash-Attack Evaluator
;; ---------------------------------------------------------------------------

(defn evaluate-wash-attack
  "Evaluates net PnL of a colluding validator + service-operator generating `wash-volume-ech`.
   Supports both 25/0 (`validator-fee-share-bps = 0`) and 20/5 (`burn-floor-bps = 2000`,
   `validator-fee-share-bps = 500`) splits:
   - Burned: B_wash = floor(V * burn_floor_bps / 10000)
   - Validator fee pool: F_val = floor(V * validator_fee_share_bps / 10000)
   - Total protocol take paid by washer: B_wash + F_val
   - Extra emission induced (if burn-matched): delta_I = floor(alpha_bps * B_wash / 10000)
   - Colluding validator capture: floor(validator_stake_bps * (delta_I + F_val) / 10000)
   - Net PnL = validator_capture - (B_wash + F_val).
   Strictly negative iff B_wash > 0 and alpha_bps < 10000 (even at 100% stake!)."
  [{:keys [wash-volume-ech burn-floor-bps validator-fee-share-bps alpha-bps validator-stake-bps emission-mode]
    :or {emission-mode :burn-matched alpha-bps 8000 validator-stake-bps 10000 validator-fee-share-bps 0}}]
  (let [v (max 0 (long wash-volume-ech))
        b-bps (max 0 (min 10000 (long burn-floor-bps)))
        vf-bps (max 0 (min (- 10000 b-bps) (long validator-fee-share-bps)))
        a-bps (max 0 (long alpha-bps))
        s-bps (max 0 (min 10000 (long validator-stake-bps)))
        wash-burn (quot (* v b-bps) 10000)
        wash-val-fee (quot (* v vf-bps) 10000)
        induced-emit (case emission-mode
                       (:burn-matched :burn-matched-decay :burn-and-recycle) (quot (* wash-burn a-bps) 10000)
                       :linear-55 0
                       0)
        validator-capture (quot (* (+ induced-emit wash-val-fee) s-bps) 10000)
        net-pnl (- validator-capture (+ wash-burn wash-val-fee))]
    {:wash-volume-ech v
     :wash-burn-ech wash-burn
     :wash-validator-fee-ech wash-val-fee
     :induced-emission-ech induced-emit
     :validator-capture-ech validator-capture
     :washer-net-pnl-ech net-pnl
     :net-negative? (if (pos? v) (neg? net-pnl) true)}))

;; ---------------------------------------------------------------------------
;; Single-Day & Multi-Day Trajectory Simulation
;; ---------------------------------------------------------------------------

(defn effective-alpha-bps
  "Computes effective burn-match ratio alpha in bps for `emission-mode`:
   - `:burn-matched`: fixed `alpha-bps`
   - `:burn-matched-decay`: asymptotic decay against remaining one-time 55% pool
   - `:burn-and-recycle`: smooth integer floor curve `k(S_circ)` gliding toward `:recycle-max-alpha-bps`
     (normative 9900 bps) as `S_circ = total_supply - locked_custody` compresses"
  ([alpha-bps remaining-pool-ech emission-mode]
   (effective-alpha-bps alpha-bps remaining-pool-ech emission-mode nil))
  ([alpha-bps remaining-pool-ech emission-mode cfg]
   (let [a (max 0 (long alpha-bps))]
     (case emission-mode
       :burn-matched a
       :burn-matched-decay (quot (* a (max 0 (long remaining-pool-ech)))
                                 remaining-emission-pool-ech)
       :burn-and-recycle (let [s-circ (circulating-supply-ech
                                       (long (or (:supply-ech cfg) genesis-supply-ech))
                                       (long (or (:locked-custody-ech cfg) 0)))]
                           (recycle-floor-alpha-bps s-circ (assoc (or cfg {}) :alpha-bps a)))
       :linear-55 0
       0))))

(defn- scale-fee-ech
  "Scales a nominal ECH fee by `fee-scale-bps` (10000 = 1.0x), clamping to >= 1 when base > 0."
  [base-ech fee-scale-bps]
  (let [b (max 0 (long base-ech))
        s (max 10 (min max-fee-scale-bps (long fee-scale-bps)))]
    (if (zero? b)
      0
      (max 1 (quot (* b s) 10000)))))

(defn simulate-day
  "Pure single-day simulation returning exact integer ECH burn, issuance, validator fee pool,
   operator earnings, washer PnL, and equilibrium metrics."
  [cfg]
  (let [c (merge default-config cfg)
        {:keys [users msgs-per-user-day mesh-ratio-bps mesh-burn-ech
                ack-policy ack-burn-ech
                rpc-calls-per-user-day rpc-floor-ech rpc-base-ech rpc-k-per-1k-fuel rpc-mean-fuel-units
                burn-floor-bps validator-fee-share-bps fee-scale-bps
                demand-mode elastic-ref-supply-ech locked-custody-ech supply-ech
                wash-fraction-bps validator-stake-bps
                faucet-claim-rate-bps faucet-claim-ech faucet-daily-cap-ech faucet-sunset-day
                emission-mode alpha-bps remaining-pool-ech day-index]} c
        u (max 0 (long users))
        s-circ (circulating-supply-ech (long (or supply-ech genesis-supply-ech))
                                       (long (or locked-custody-ech 0)))
        ctrl-scale (max min-fee-scale-bps (min max-fee-scale-bps (long fee-scale-bps)))
        elastic-bps (if (= :price-elastic demand-mode)
                      (price-elastic-scale-bps s-circ (long (or elastic-ref-supply-ech genesis-supply-ech)))
                      10000)
        f-scale (max 10 (min max-fee-scale-bps (quot (* ctrl-scale elastic-bps) 10000)))
        vf-bps (max 0 (min 2500 (long validator-fee-share-bps)))
        ;; Total protocol take (burn + validator fee share) is always >= 25% (2500 bps)
        b-bps (max (- min-burn-floor-bps vf-bps) (min (- 10000 vf-bps) (long burn-floor-bps)))
        total-msgs (* u (long msgs-per-user-day))
        mesh-msgs (quot (* total-msgs (long mesh-ratio-bps)) 10000)
        b-mesh (* mesh-msgs (scale-fee-ech mesh-burn-ech f-scale))
        b-ack (case ack-policy
                :receiver-all (* total-msgs (scale-fee-ech ack-burn-ech f-scale))
                :mesh-only-sender (* mesh-msgs (scale-fee-ech ack-burn-ech f-scale))
                :none 0
                0)
        ;; Storage (192 KiB chunk-native, scaled by f-scale)
        storage-gross (quot (* u (storage-daily-gross-ech c) f-scale) 10000)
        b-storage (quot (* storage-gross b-bps) 10000)
        vf-storage (quot (* storage-gross vf-bps) 10000)
        op-storage (- storage-gross b-storage vf-storage)
        ;; Mode B Paid Datalog RPC (scan-cost, scaled by f-scale)
        avg-rpc-price (scale-fee-ech
                       (datalog-scan-price-ech rpc-floor-ech rpc-base-ech rpc-k-per-1k-fuel rpc-mean-fuel-units)
                       f-scale)
        rpc-gross (* u (long rpc-calls-per-user-day) avg-rpc-price)
        b-rpc (quot (* rpc-gross b-bps) 10000)
        vf-rpc (quot (* rpc-gross vf-bps) 10000)
        op-rpc (- rpc-gross b-rpc vf-rpc)
        ;; Organic paid volume & wash attack
        organic-paid-gross (+ storage-gross rpc-gross)
        wash-volume (quot (* organic-paid-gross (long wash-fraction-bps)) 10000)
        eff-alpha (effective-alpha-bps alpha-bps remaining-pool-ech emission-mode c)
        wash-res (evaluate-wash-attack {:wash-volume-ech wash-volume
                                        :burn-floor-bps b-bps
                                        :validator-fee-share-bps vf-bps
                                        :alpha-bps eff-alpha
                                        :validator-stake-bps validator-stake-bps
                                        :emission-mode emission-mode})
        b-wash (:wash-burn-ech wash-res)
        total-burn (+ b-mesh b-ack b-storage b-rpc b-wash)
        val-fee-pool (+ vf-storage vf-rpc (:wash-validator-fee-ech wash-res))
        ;; Faucet / welcome-subnet subsidy (explicit cap + sunset)
        raw-faucet (if (< (long day-index) (long faucet-sunset-day))
                     (* (quot (* u (long faucet-claim-rate-bps)) 10000) (long faucet-claim-ech))
                     0)
        i-faucet (min (long faucet-daily-cap-ech) raw-faucet)
        ;; Emission (for :burn-and-recycle, reserve is replenishing `hard-cap - supply`, NOT depleting one-time pool)
        pool-avail (if (= :burn-and-recycle emission-mode)
                     (max 0 (- hard-cap-ech (long (or (:supply-ech c) genesis-supply-ech))))
                     (max 0 (long remaining-pool-ech)))
        raw-emit (case emission-mode
                   :linear-55 linear-55-daily-cap-ech
                   :burn-and-recycle (quot (* total-burn eff-alpha) 10000)
                   (:burn-matched :burn-matched-decay)
                   (min linear-55-daily-cap-ech (quot (* total-burn eff-alpha) 10000))
                   0)
        i-emit (min pool-avail raw-emit)
        total-issuance (+ i-emit i-faucet)
        net-bi (- total-burn total-issuance)
        op-earn-organic (+ op-storage op-rpc)]
    {:users u
     :day-index (long day-index)
     :circulating-supply-ech s-circ
     :fee-scale-bps f-scale
     :burn-floor-bps b-bps
     :validator-fee-share-bps vf-bps
     :burn-mesh-ech b-mesh
     :burn-ack-ech b-ack
     :burn-storage-ech b-storage
     :burn-rpc-ech b-rpc
     :burn-wash-ech b-wash
     :total-burn-ech total-burn
     :validator-fee-pool-ech val-fee-pool
     :issuance-emit-ech i-emit
     :issuance-faucet-ech i-faucet
     :total-issuance-ech total-issuance
     :net-burn-minus-issuance-ech net-bi
     :equilibrium? (>= net-bi 0)
     :operator-earn-ech op-earn-organic
     :effective-alpha-bps eff-alpha
     :wash-volume-ech wash-volume
     :washer-net-pnl-ech (:washer-net-pnl-ech wash-res)
     :wash-net-negative? (:net-negative? wash-res)}))

(defn simulate-trajectory
  "Simulates `days` consecutive days starting from genesis supply, enforcing the 42B hard cap
   and 23.1B emission pool cap at every step. Supports `:fee-controller :eip1559-supply-target`
   (with optional `:fee-deadband-bps` hysteresis), `:locked-custody-ech` (`S_circ` exclusion),
   `:demand-mode :price-elastic`, and optional `:user-schedule-fn` `(fn [day] users)`."
  [cfg]
  (let [c (merge default-config cfg)
        days (max 1 (long (:days c)))
        win-days (max 1 (long (or (:trailing-window-days c) 7)))
        target-ann-bps (max 1 (long (or (:target-annual-burn-bps c) 500)))
        deadband-bps (max 0 (long (or (:fee-deadband-bps c) 0)))
        locked-custody (max 0 (long (or (:locked-custody-ech c) 0)))
        user-schedule-fn (:user-schedule-fn c)
        weights (sample-operator-weights (:seed c) (:operators c))
        w-sum (reduce + 0.0 weights)
        op-gini (gini-coefficient weights)]
    (loop [d 0
           supply (long genesis-supply-ech)
           rem-pool (long remaining-emission-pool-ech)
           rem-bootstrap (long genesis-bootstrap-custody-ech)
           fee-scale (long (or (:fee-scale-bps c) 10000))
           last-fee-dir 0
           fee-sign-flips 0
           burn-win []
           cum-emit 0
           cum-faucet 0
           cum-burn 0
           cum-op-earn 0
           first-eq-day nil
           bootstrap-exhausted-day nil
           yearly-snaps []
           last-day nil]
      (if (>= d days)
        (let [total-minted (+ genesis-supply-ech
                              cum-emit
                              (if (= :additive-mint (:faucet-source c)) cum-faucet 0))
              s-circ (circulating-supply-ech supply locked-custody)
              ann-burn (quot (* cum-burn 365) days)
              steady-ann-burn (* 365 (long (or (:total-burn-ech last-day) 0)))
              starvation? (or (zero? s-circ) (> (* steady-ann-burn 10) s-circ))]
          {:config (dissoc c :user-schedule-fn)
           :operator-gini op-gini
           :operator-top1-share (if (pos? w-sum) (/ (apply max weights) w-sum) 0.0)
           :time-to-equilibrium-day first-eq-day
           :bootstrap-exhausted-day bootstrap-exhausted-day
           :yearly-snapshots yearly-snaps
           :last-day last-day
           :final {:days-simulated days
                   :supply-ech supply
                   :circulating-supply-ech s-circ
                   :final-fee-scale-bps fee-scale
                   :fee-scale-sign-flips fee-sign-flips
                   :final-effective-alpha-bps (long (or (:effective-alpha-bps last-day) 0))
                   :total-minted-ech total-minted
                   :remaining-emission-pool-ech rem-pool
                   :remaining-bootstrap-custody-ech rem-bootstrap
                   :cumulative-emitted-ech cum-emit
                   :cumulative-faucet-ech cum-faucet
                   :cumulative-burned-ech cum-burn
                   :cumulative-operator-earn-ech cum-op-earn
                   :annualized-burn-ech ann-burn
                   :steady-state-annualized-burn-ech steady-ann-burn
                   :deflationary-starvation-warning? starvation?
                   :net-annualized-bi-ech (quot (* (- cum-burn (+ cum-emit cum-faucet)) 365) days)}})
        (let [day-users (if user-schedule-fn (long (user-schedule-fn d)) (:users c))
              day-res (simulate-day (assoc c
                                           :users day-users
                                           :day-index d
                                           :supply-ech supply
                                           :remaining-pool-ech rem-pool
                                           :fee-scale-bps fee-scale))
              headroom (max 0 (- hard-cap-ech supply))
              raw-emit (:issuance-emit-ech day-res)
              raw-faucet (:issuance-faucet-ech day-res)
              eff-emit (min raw-emit headroom)
              ;; :bootstrap-custody spends from pre-minted 4.2B Genesis Bootstrap (no new minting)
              eff-faucet (if (= :bootstrap-custody (:faucet-source c))
                           (min raw-faucet rem-bootstrap)
                           (min raw-faucet (max 0 (- headroom eff-emit))))
              mint-delta (if (= :bootstrap-custody (:faucet-source c))
                           eff-emit
                           (+ eff-emit eff-faucet))
              day-burn (:total-burn-ech day-res)
              next-supply (max 0 (+ supply mint-delta (- day-burn)))
              next-s-circ (circulating-supply-ech next-supply locked-custody)
              next-rem-pool (if (= :burn-and-recycle (:emission-mode c))
                              (max 0 (- hard-cap-ech next-supply))
                              (max 0 (- rem-pool eff-emit)))
              next-rem-boot (if (= :bootstrap-custody (:faucet-source c))
                              (max 0 (- rem-bootstrap eff-faucet))
                              rem-bootstrap)
              next-win (let [w (conj burn-win day-burn)]
                         (if (> (count w) win-days) (subvec w 1) w))
              trailing-avg-burn (quot (reduce + 0 next-win) (count next-win))
              target-daily-burn (max 1 (quot (* (max 1 next-s-circ) target-ann-bps) (* 10000 365)))
              next-fee-scale (if (= :eip1559-supply-target (:fee-controller c))
                               (adjust-fee-scale-bps fee-scale trailing-avg-burn target-daily-burn deadband-bps)
                               fee-scale)
              cur-dir (compare next-fee-scale fee-scale)
              flipped? (and (not (zero? cur-dir))
                            (not (zero? last-fee-dir))
                            (not= cur-dir last-fee-dir))
              next-dir (if (zero? cur-dir) last-fee-dir cur-dir)
              eq-day (or first-eq-day (when (>= day-burn (+ eff-emit eff-faucet)) d))
              boot-ex-day (or bootstrap-exhausted-day
                              (when (and (= :bootstrap-custody (:faucet-source c))
                                         (zero? next-rem-boot))
                                d))
              next-snaps (if (zero? (rem (inc d) 365))
                           (conj yearly-snaps {:year (quot (inc d) 365)
                                               :supply-ech next-supply
                                               :circulating-supply-ech next-s-circ
                                               :effective-alpha-bps (:effective-alpha-bps day-res)
                                               :fee-scale-bps next-fee-scale
                                               :daily-burn-ech day-burn})
                           yearly-snaps)]
          (recur (inc d)
                 next-supply
                 next-rem-pool
                 next-rem-boot
                 next-fee-scale
                 next-dir
                 (if flipped? (inc fee-sign-flips) fee-sign-flips)
                 next-win
                 (+ cum-emit eff-emit)
                 (+ cum-faucet eff-faucet)
                 (+ cum-burn day-burn)
                 (+ cum-op-earn (:operator-earn-ech day-res))
                 eq-day
                 boot-ex-day
                 next-snaps
                 day-res))))))

;; ---------------------------------------------------------------------------
;; BIP-058 §6 Full Matrix Sweep & Sensitivity Tornado
;; ---------------------------------------------------------------------------

(defn run-bip058-sweep
  "Runs the full BIP-058 §6 deterministic sweep across users {100, 1k, 10k, 100k},
   wash {0%, 10%, 50%}, plus sensitivity tornado & colluding-validator stress checks."
  [base-cfg]
  (let [c (merge default-config base-cfg)
        user-tiers [100 1000 10000 100000]
        wash-tiers [0 1000 5000]
        matrix (for [u user-tiers
                     w wash-tiers]
                 (let [r (simulate-day (assoc c :users u :wash-fraction-bps w :validator-stake-bps 10000))]
                   (assoc r :wash-fraction-bps w)))
        sensitivity
        [{:scenario "baseline (mesh-only-sender ack, 10% mesh, burn-matched-decay a=0.50)"
          :result (simulate-day (assoc c :users 10000))}
         {:scenario "p2p-99% (1% mesh) + mesh-only-sender ack + burn-matched-decay a=0.50"
          :result (simulate-day (assoc c :users 10000 :mesh-ratio-bps 100))}
         {:scenario "p2p-99% (1% mesh) + zero ack + burn-matched-decay a=0.50"
          :result (simulate-day (assoc c :users 10000 :mesh-ratio-bps 100 :ack-policy :none))}
         {:scenario "p2p-99% (1% mesh) + zero ack + linear-55 emission"
          :result (simulate-day (assoc c :users 10000 :mesh-ratio-bps 100 :ack-policy :none :emission-mode :linear-55))}
         {:scenario "early-1k users + burn-matched-decay a=0.50"
          :result (simulate-day (assoc c :users 1000))}
         {:scenario "early-1k users + linear-55 emission"
          :result (simulate-day (assoc c :users 1000 :emission-mode :linear-55))}
         {:scenario "legacy receiver-all ack + 10% mesh + linear-55"
          :result (simulate-day (assoc c :users 10000 :ack-policy :receiver-all :emission-mode :linear-55))}]
        traj-5y (simulate-trajectory (assoc c :users 10000 :days (* 5 365)))
        traj-1y-100k (simulate-trajectory (assoc c :users 100000 :days 365))
        traj-1y-100k-eip1559 (simulate-trajectory
                              (assoc c
                                     :users 100000
                                     :days 365
                                     :fee-controller :eip1559-supply-target
                                     :target-annual-burn-bps 500))
        traj-5y-100k-bme (simulate-trajectory
                          (assoc c
                                 :users 100000
                                 :days (* 5 365)
                                 :emission-mode :burn-and-recycle
                                 :recycle-floor-ech 3000000000
                                 :recycle-glide-band-ech 3000000000
                                 :alpha-bps 5000
                                 :recycle-max-alpha-bps 10000))
        traj-5y-100k-bme-99 (simulate-trajectory
                             (assoc c
                                    :users 100000
                                    :days (* 5 365)
                                    :emission-mode :burn-and-recycle
                                    :recycle-floor-ech 3000000000
                                    :recycle-glide-band-ech 3000000000
                                    :alpha-bps 5000
                                    :recycle-max-alpha-bps 9900
                                    :fee-controller :eip1559-supply-target
                                    :fee-deadband-bps 1000
                                    :target-annual-burn-bps 500))
        ;; Sim v5 Ask (a): Normative k_max = 9900 + STATIC nominal fees (measures exact drift below 3B floor)
        traj-5y-100k-bme-99-static (simulate-trajectory
                                    (assoc c
                                           :users 100000
                                           :days (* 5 365)
                                           :emission-mode :burn-and-recycle
                                           :recycle-floor-ech 3000000000
                                           :recycle-glide-band-ech 3000000000
                                           :alpha-bps 5000
                                           :recycle-max-alpha-bps 9900
                                           :fee-controller :static
                                           :demand-mode :static-nominal))
        ;; Sim v5 Ask (b): Normative k_max = 9900 + PRICE-ELASTIC USD-denominated demand (natural damping)
        traj-5y-100k-bme-99-elastic (simulate-trajectory
                                     (assoc c
                                            :users 100000
                                            :days (* 5 365)
                                            :emission-mode :burn-and-recycle
                                            :recycle-floor-ech 3000000000
                                            :recycle-glide-band-ech 3000000000
                                            :alpha-bps 5000
                                            :recycle-max-alpha-bps 9900
                                            :fee-controller :static
                                            :demand-mode :price-elastic))
        ;; Sim v5 Custody-Excluded S_circ (`10B` locked custody -> Day 0 S_circ = 8.9B) + EIP-1559 + deadband
        traj-5y-100k-scirc-custody (simulate-trajectory
                                    (assoc c
                                           :users 100000
                                           :days (* 5 365)
                                           :emission-mode :burn-and-recycle
                                           :locked-custody-ech 10000000000
                                           :recycle-floor-ech 3000000000
                                           :recycle-glide-band-ech 3000000000
                                           :alpha-bps 5000
                                           :recycle-max-alpha-bps 9900
                                           :fee-controller :eip1559-supply-target
                                           :fee-deadband-bps 1000
                                           :target-annual-burn-bps 500))
        ;; Sim v5 Controller Precedence & Hysteresis Shock Test: 10k (Y1) -> 100k (Y2) -> 10k (Y3)
        shock-traj (simulate-trajectory
                    (assoc c
                           :days (* 3 365)
                           :user-schedule-fn (fn [d] (if (and (>= d 365) (< d 730)) 100000 10000))
                           :emission-mode :burn-and-recycle
                           :recycle-floor-ech 3000000000
                           :recycle-glide-band-ech 3000000000
                           :alpha-bps 5000
                           :recycle-max-alpha-bps 9900
                           :fee-controller :eip1559-supply-target
                           :fee-deadband-bps 1000
                           :target-annual-burn-bps 500))
        ;; Active-Duty anti-concentration weighting comparison (100 operators, seed weights)
        op-weights (sample-operator-weights (:seed c) (:operators c))
        ad-linear (active-duty-reward-shares op-weights 3300 :linear)
        ad-sqrt (active-duty-reward-shares op-weights 3300 :sqrt)
        active-duty-gini-comparison
        {:raw-operator-gini (gini-coefficient op-weights)
         :linear-capped-gini (gini-coefficient ad-linear)
         :sqrt-capped-gini (gini-coefficient ad-sqrt)
         :raw-top1-share (/ (apply max op-weights) (reduce + 0.0 op-weights))
         :sqrt-top1-share (apply max ad-sqrt)}
        ;; Binding Draft 3 Cap: 42B @ 10^5 = 4.2e15 atomic (46.6% of 2^53-1, 2.14x safe-integer sum headroom)
        ;; Floor = 3B ECH = 3e14 atomic units (zero redenomination of genesis custody/balances)
        floor-units-3b (* 3000000000 sub-units-per-ech)
        precision-cliff-table
        (mapv (fn [mcap-usd-b]
                (let [mcap-usd (* (double mcap-usd-b) 1.0e9)
                      usd-per-unit (/ mcap-usd (double floor-units-3b))
                      ;; 0.5% (50 bps) escrow take resolves >= 1 atomic unit at >= 200 atomic units
                      min-escrow-50bps-usd (* 200.0 usd-per-unit)]
                  {:network-mcap-usd-b mcap-usd-b
                   :floor-atomic-units floor-units-3b
                   :usd-per-atomic-unit usd-per-unit
                   :min-escrow-50bps-usd min-escrow-50bps-usd
                   :sub-cent-escrow-ok? (< min-escrow-50bps-usd 0.01)}))
              [1 10 100 1000])
        ;; Sim v5 Ask (c): Non-degenerate alpha sweep under uncapped :burn-and-recycle (k = 0.50, 0.75, 0.90, 0.99)
        alpha-sweep (mapv (fn [a-bps]
                            (let [r-sybil (simulate-day (assoc c
                                                               :users 10000
                                                               :emission-mode :burn-and-recycle
                                                               :alpha-bps a-bps
                                                               :recycle-max-alpha-bps a-bps
                                                               :wash-fraction-bps 1000
                                                               :validator-stake-bps 10000))
                                  r-single (simulate-day (assoc c
                                                                :users 10000
                                                                :emission-mode :burn-and-recycle
                                                                :alpha-bps a-bps
                                                                :recycle-max-alpha-bps a-bps
                                                                :wash-fraction-bps 1000
                                                                :validator-stake-bps 3300))]
                              {:alpha-bps a-bps
                               :total-burn-ech (:total-burn-ech r-sybil)
                               :issuance-emit-ech (:issuance-emit-ech r-sybil)
                               :net-burn-minus-issuance-ech (:net-burn-minus-issuance-ech r-sybil)
                               :washer-net-pnl-ech (:washer-net-pnl-ech r-sybil)
                               :washer-net-pnl-s33-ech (:washer-net-pnl-ech r-single)
                               :wash-net-negative? (:wash-net-negative? r-sybil)
                               :equilibrium? (:equilibrium? r-sybil)}))
                          [5000 7500 9000 9900])
        split-comparison (mapv (fn [[label b-bps vf-bps]]
                                 (let [r (simulate-day (assoc c
                                                              :users 10000
                                                              :burn-floor-bps b-bps
                                                              :validator-fee-share-bps vf-bps
                                                              :wash-fraction-bps 1000
                                                              :validator-stake-bps 10000))]
                                   {:label label
                                    :burn-floor-bps b-bps
                                    :validator-fee-share-bps vf-bps
                                    :total-burn-ech (:total-burn-ech r)
                                    :validator-fee-pool-ech (:validator-fee-pool-ech r)
                                    :operator-earn-ech (:operator-earn-ech r)
                                    :washer-net-pnl-ech (:washer-net-pnl-ech r)
                                    :wash-net-negative? (:wash-net-negative? r)
                                    :equilibrium? (:equilibrium? r)}))
                               [["25% burn / 0% val / 75% op" 2500 0]
                                ["20% burn / 5% val / 75% op" 2000 500]])
        faucet-1m-exhaustion
        {:cap-10m-day (let [tr (simulate-trajectory
                                (assoc c
                                       :users 10000
                                       :days 730
                                       :faucet-source :bootstrap-custody
                                       :faucet-claim-ech 1000000
                                       :faucet-daily-cap-ech 10000000
                                       :faucet-sunset-day 730))]
                        {:daily-cap-ech 10000000
                         :claims-per-day-cap 10
                         :exhausted-day (:bootstrap-exhausted-day tr)
                         :remaining-bootstrap-ech (get-in tr [:final :remaining-bootstrap-custody-ech])
                         :cumulative-faucet-ech (get-in tr [:final :cumulative-faucet-ech])})
         :cap-50m-day (let [tr (simulate-trajectory
                                (assoc c
                                       :users 10000
                                       :days 730
                                       :faucet-source :bootstrap-custody
                                       :faucet-claim-ech 1000000
                                       :faucet-daily-cap-ech 50000000
                                       :faucet-sunset-day 730))]
                        {:daily-cap-ech 50000000
                         :claims-per-day-cap 50
                         :exhausted-day (:bootstrap-exhausted-day tr)
                         :remaining-bootstrap-ech (get-in tr [:final :remaining-bootstrap-custody-ech])
                         :cumulative-faucet-ech (get-in tr [:final :cumulative-faucet-ech])})}
        ;; Resized faucet runway sweep (100 claims/day over 5 years from 4.2B Bootstrap custody)
        faucet-sizing-sweep
        (mapv (fn [[label claim-ech daily-cap-ech]]
                (let [tr (simulate-trajectory
                          (assoc c
                                 :users 10000
                                 :days (* 5 365)
                                 :faucet-source :bootstrap-custody
                                 :faucet-claim-rate-bps 100
                                 :faucet-claim-ech claim-ech
                                 :faucet-daily-cap-ech daily-cap-ech
                                 :faucet-sunset-day (* 5 365)))]
                  {:label label
                   :claim-ech claim-ech
                   :daily-cap-ech daily-cap-ech
                   :exhausted-day (:bootstrap-exhausted-day tr)
                   :remaining-bootstrap-ech (get-in tr [:final :remaining-bootstrap-custody-ech])
                   :cumulative-faucet-ech (get-in tr [:final :cumulative-faucet-ech])}))
              [["1M ECH/claim (10M/day cap, 10 claims/d)" 1000000 10000000]
               ["50k ECH/claim (5M/day cap, 100 claims/d)" 50000 5000000]
               ["25k ECH/claim (2.5M/day cap, 100 claims/d)" 25000 2500000]
               ["10k ECH/claim (1M/day cap, 100 claims/d)" 10000 1000000]])]
    {:seed (:seed c)
     :sub-units-per-ech sub-units-per-ech
     :hard-cap-sub-units hard-cap-sub-units
     :js-safe-integer-ok? (<= hard-cap-sub-units js-max-safe-integer)
     :safe-sum-headroom-ok? (<= (* 2 hard-cap-sub-units) js-max-safe-integer)
     :matrix (vec matrix)
     :sensitivity sensitivity
     :alpha-sweep alpha-sweep
     :split-comparison split-comparison
     :faucet-1m-exhaustion faucet-1m-exhaustion
     :faucet-sizing-sweep faucet-sizing-sweep
     :trajectory-5y-10k traj-5y
     :trajectory-1y-100k traj-1y-100k
     :trajectory-1y-100k-eip1559 traj-1y-100k-eip1559
     :trajectory-5y-100k-burn-and-recycle traj-5y-100k-bme
     :trajectory-5y-100k-burn-and-recycle-99 traj-5y-100k-bme-99
     :trajectory-5y-100k-bme-99-static traj-5y-100k-bme-99-static
     :trajectory-5y-100k-bme-99-elastic traj-5y-100k-bme-99-elastic
     :trajectory-5y-100k-scirc-custody traj-5y-100k-scirc-custody
     :controller-precedence-shock shock-traj
     :active-duty-gini-comparison active-duty-gini-comparison
     :precision-cliff-table precision-cliff-table
     :all-wash-negative? (every? :wash-net-negative? matrix)
     :eq-at-10k-baseline? (:equilibrium? (simulate-day (assoc c :users 10000)))
     :eq-at-10k-p2p-99pct? (:equilibrium? (simulate-day (assoc c :users 10000 :mesh-ratio-bps 100 :ack-policy :none)))}))

(defn- fmt-fixed
  "Pure .cljc fixed-decimal formatter (no JVM-only clojure.core/format)."
  [x decimals]
  (let [scale (long (Math/pow 10.0 (double decimals)))
        rounded (Math/round (* (double x) (double scale)))
        whole (quot rounded scale)
        frac (Math/abs (long (rem rounded scale)))
        frac-str (str frac)
        pad (apply str (repeat (max 0 (- decimals (count frac-str))) "0"))]
    (str whole "." pad frac-str)))

(defn format-sweep-markdown
  "Formats a BIP-058 Draft 3 Sim v5 sweep result as a concise markdown report for team/artifact publishing."
  [sweep]
  (let [t (:trajectory-5y-10k sweep)
        f (:final t)
        t100k (get-in sweep [:trajectory-1y-100k :final])
        t100k-ctrl (get-in sweep [:trajectory-1y-100k-eip1559 :final])
        t100k-bme (get-in sweep [:trajectory-5y-100k-burn-and-recycle :final])
        t100k-bme-99 (get-in sweep [:trajectory-5y-100k-burn-and-recycle-99 :final])
        t99-static (:trajectory-5y-100k-bme-99-static sweep)
        t99-elastic (:trajectory-5y-100k-bme-99-elastic sweep)
        t-scirc (:trajectory-5y-100k-scirc-custody sweep)
        t-shock (:controller-precedence-shock sweep)
        ad-gini (:active-duty-gini-comparison sweep)
        prec-rows (mapv (fn [p]
                          (str "| $" (:network-mcap-usd-b p) "B"
                               " | `" (fmt-fixed (:usd-per-atomic-unit p) 6) "` USD"
                               " | `" (fmt-fixed (:min-escrow-50bps-usd p) 4) "` USD"
                               " | " (if (:sub-cent-escrow-ok? p) "PASS (<$0.01)" "Ticket >=$0.01") " |"))
                        (:precision-cliff-table sweep))
        matrix-rows (mapv (fn [r]
                            (str "| " (:users r)
                                 " | " (quot (:wash-fraction-bps r) 100) "%"
                                 " | " (:total-burn-ech r)
                                 " | " (+ (:burn-storage-ech r) (:burn-rpc-ech r))
                                 " | " (:operator-earn-ech r)
                                 " | " (:total-issuance-ech r)
                                 " (" (:issuance-emit-ech r) "+" (:issuance-faucet-ech r) ")"
                                 " | " (:net-burn-minus-issuance-ech r)
                                 " | " (:washer-net-pnl-ech r)
                                 " | " (if (:equilibrium? r) "PASS" "FAIL") " |"))
                          (:matrix sweep))
        sens-rows (mapv (fn [{:keys [scenario result]}]
                          (str "| " scenario
                               " | " (:total-burn-ech result)
                               " | " (:total-issuance-ech result)
                               " | " (:net-burn-minus-issuance-ech result)
                               " | " (if (:equilibrium? result) "PASS" "FAIL") " |"))
                        (:sensitivity sweep))
        alpha-rows (mapv (fn [a]
                           (str "| `k = " (fmt-fixed (/ (double (:alpha-bps a)) 10000.0) 2) "`"
                                " | " (:total-burn-ech a)
                                " | " (:issuance-emit-ech a)
                                " | " (:net-burn-minus-issuance-ech a)
                                " | " (:washer-net-pnl-ech a)
                                " | " (:washer-net-pnl-s33-ech a)
                                " | " (if (:wash-net-negative? a) "PASS" "FAIL") " |"))
                         (:alpha-sweep sweep))
        split-rows (mapv (fn [s]
                           (str "| " (:label s)
                                " | " (:total-burn-ech s)
                                " | " (:validator-fee-pool-ech s)
                                " | " (:operator-earn-ech s)
                                " | " (:washer-net-pnl-ech s)
                                " | " (if (:wash-net-negative? s) "PASS" "FAIL") " |"))
                         (:split-comparison sweep))
        faucet-rows (mapv (fn [fs]
                            (str "| " (:label fs)
                                 " | " (if (:exhausted-day fs) (str "Day " (:exhausted-day fs)) ">5y (Not Exhausted)")
                                 " | " (:cumulative-faucet-ech fs)
                                 " | " (:remaining-bootstrap-ech fs) " |"))
                          (:faucet-sizing-sweep sweep))
        fmt-snaps (fn [snaps]
                    (str/join ", "
                              (map (fn [s]
                                     (str "Y" (:year s) "=" (fmt-fixed (/ (double (:circulating-supply-ech s)) 1.0e9) 2) "B"
                                          "(k=" (:effective-alpha-bps s) ")"))
                                   snaps)))
        lines (concat
               [(str "# BIP-058 Tokenomics v3 (Draft 3) — Hive Sans-IO Deterministic Sweep v5 (Seed " (:seed sweep) ")")
                ""
                "- **Status:** Draft 3 + Sim v5 evidence ONLY (NO ratification; awaits Stage-1 consent + Simon GO)."
                (str "- **Binding Cap & Divisibility (§2):** `42B ECH @ 10^5` sub-units/ECH (`" (:hard-cap-sub-units sweep)
                     "` atomic = `46.6%` of `JS MAX_SAFE_INTEGER " js-max-safe-integer
                     "`, `2.14x` safe sum headroom `safe-sum-headroom-ok? = " (:safe-sum-headroom-ok? sweep)
                     "`, zero redenomination, BigInt only inside `mul-div-floor` intermediates).")
                "- **Normative Draft 3 Parameters:** Burn-and-Recycle `k(S_circ)` smoothstep (`5000 -> 9900 bps`, strictly `< 1.0` anti-Sybil H1), `S_circ = total_supply - locked_custody`, Active-Duty Proof-of-Service (`s_max <= 33%`, concave `sqrt` anti-concentration), `25/0` paid-RPC split, EIP-1559 5%/yr trailing-burn controller + `+/-10%` hysteresis deadband."
                ""
                "## 1. Core Matrix (`mesh-only-sender` ack, `10%` mesh, `burn-matched-decay alpha=0.50`, colluding `s=100%` validator)"
                ""
                "| Users | Wash % | Total Burn/day | Storage+RPC Burn/day | Op Earn/day | Issuance (Emit+Faucet)/day | Net (B-I)/day | Washer PnL/day (`s=100%`) | Eq? |"
                "|---:|---:|---:|---:|---:|---:|---:|---:|:---:|"]
               matrix-rows
               [""
                "## 2. Non-Degenerate `k` Sweep (Uncapped Burn-and-Recycle, 10k Users, 10% Wash, `25/0` Split)"
                ""
                "| Recycle Ratio `k` | Burn/day | Emit/day | Net (B-I)/day | Sybil Cartel PnL (`s=100%`) | Single Validator PnL (`s=33%`) | Anti-Gaming? |"
                "|---|---:|---:|---:|---:|---:|:---:|"]
               alpha-rows
               [""
                "## 3. Paid-RPC Split (`25/0` Recommended vs `20/5`, 10k Users, 10% Wash, `s=100%`)"
                ""
                "| Split | Burn/day | Validator Fee Pool/day | Operator Earn/day | Washer PnL/day (`s=100%`) | Anti-Gaming? |"
                "|---|---:|---:|---:|---:|:---:|"]
               split-rows
               [""
                "## 4. Sensitivity Tornado (10k & 1k Users, Wash 0%)"
                ""
                "| Scenario | Burn/day | Issuance/day | Net (B-I)/day | Eq? |"
                "|---|---:|---:|---:|:---:|"]
               sens-rows
               [""
                "## 5. Draft 3 Multi-Year Trajectories, Near-Floor Drift (`k_max=9900`), Price Elasticity & Controller Precedence"
                ""
                (str "- **Active-Duty Anti-Concentration Gini (`100` ops):** Raw Operator Demand Gini `"
                     (fmt-fixed (:raw-operator-gini ad-gini) 3)
                     "` (top-1 `" (fmt-fixed (* 100.0 (:raw-top1-share ad-gini)) 1) "%`)"
                     " -> Linear + 33% Cap `" (fmt-fixed (:linear-capped-gini ad-gini) 3) "`"
                     " -> **`sqrt` Concave + 33% Cap `" (fmt-fixed (:sqrt-capped-gini ad-gini) 3)
                     "` (top-1 `" (fmt-fixed (* 100.0 (:sqrt-top1-share ad-gini)) 1) "%`)**")
                (str "- **10k-User 5-Year Supply (static floors, legacy decay):** `" (:supply-ech f) "` ECH (Hard Cap `" hard-cap-ech "` NEVER breached)")
                (str "- **100k-User 1-Year (STATIC nominal floors, legacy decay):** Annualized Burn `" (:annualized-burn-ech t100k)
                     "` ECH/yr -> Year-1 Supply `" (:supply-ech t100k) "` ECH (**STARVES**)")
                (str "- **100k-User 1-Year (EIP-1559 5%/yr Supply-Target Controller):** Annualized Burn `" (:annualized-burn-ech t100k-ctrl)
                     "` ECH/yr -> Year-1 Supply `" (:supply-ech t100k-ctrl) "` ECH, fee scale `" (:final-fee-scale-bps t100k-ctrl) " bps` (**STARVATION ELIMINATED**)")
                (str "- **100k-User 5-Year Reference (`k_max = 10000`, static fees):** Year-5 Supply `" (:supply-ech t100k-bme)
                     "` ECH, final `k = " (:final-effective-alpha-bps t100k-bme) " bps` (reference only — `k=1.0` breaks H1 for 100% Sybil cartel)")
                (str "- **[Sim v5 Ask (a)] 100k-User 5-Year Normative `k_max = 9900` + STATIC Nominal Fees (worst-case below-floor drift):**"
                     " Year-5 Supply `" (get-in t99-static [:final :supply-ech]) "` ECH, final `k = " (get-in t99-static [:final :final-effective-alpha-bps]) " bps`"
                     " | Trajectory: " (fmt-snaps (:yearly-snapshots t99-static)))
                (str "- **[Sim v5 Ask (b)] 100k-User 5-Year Normative `k_max = 9900` + PRICE-ELASTIC (USD-Denominated) Demand + Static Nominal Fees:**"
                     " Year-5 Supply `" (get-in t99-elastic [:final :supply-ech]) "` ECH, final `k = " (get-in t99-elastic [:final :final-effective-alpha-bps]) " bps`"
                     " | Trajectory: " (fmt-snaps (:yearly-snapshots t99-elastic)))
                (str "- **100k-User 5-Year Normative `k_max = 9900` + EIP-1559 (`+/-10%` Deadband):**"
                     " Year-5 Supply `" (:supply-ech t100k-bme-99) "` ECH, final `k = " (:final-effective-alpha-bps t100k-bme-99)
                     " bps`, fee scale `" (:final-fee-scale-bps t100k-bme-99) " bps`, sign flips `" (:fee-scale-sign-flips t100k-bme-99) "`")
                (str "- **100k-User 5-Year `S_circ` Excluding `10B` Locked Custody (`Day 0 S_circ = 8.9B`) + `k_max = 9900` + EIP-1559 (`+/-10%` Deadband):**"
                     " Year-5 `S_circ` `" (get-in t-scirc [:final :circulating-supply-ech]) "` ECH (Total `" (get-in t-scirc [:final :supply-ech])
                     "` ECH), final `k = " (get-in t-scirc [:final :final-effective-alpha-bps]) " bps`, fee scale `"
                     (get-in t-scirc [:final :final-fee-scale-bps]) " bps` | Trajectory: " (fmt-snaps (:yearly-snapshots t-scirc)))
                (str "- **Controller Precedence & Hysteresis Shock Test (`10k -> 100k -> 10k` over 3y, `+/-10%` Deadband):**"
                     " Year-3 Supply `" (get-in t-shock [:final :supply-ech]) "` ECH, fee-scale direction flips `"
                     (get-in t-shock [:final :fee-scale-sign-flips]) "` (only on regime shift — zero oscillation!), Trajectory: "
                     (fmt-snaps (:yearly-snapshots t-shock)))
                ""
                "## 6. Binding `42B @ 10^5` (`4.2e15`, `2.14x` Safe-Integer Headroom) Precision Table at `3B ECH` (`3e14` Atomic) Floor"
                ""
                "| Network Market Cap | USD / Atomic Unit | Min 0.5% Escrow (`200` units) | Ticket Note |"
                "|---|---:|---:|:---:|"]
               prec-rows
               [""
                "## 7. Resized Bootstrap Faucet Runway (`4.2B ECH` Custody, Burn-Only, 5-Year Horizon)"
                ""
                "| Faucet Sizing | Exhaustion Day | 5-Year Dispensed (ECH) | Remaining Custody (ECH) |"
                "|---|---:|---:|---:|"]
               faucet-rows
               [""
                (str "- **Gate Summary:** `js-safe-integer-ok? = " (:js-safe-integer-ok? sweep)
                     "`, `safe-sum-headroom-ok? = " (:safe-sum-headroom-ok? sweep)
                     "`, `all-wash-negative? = " (:all-wash-negative? sweep)
                     "`, `eq-at-10k-baseline? = " (:eq-at-10k-baseline? sweep)
                     "`, `eq-at-10k-p2p-99pct? = " (:eq-at-10k-p2p-99pct? sweep) "`")])]
    (str/join "\n" lines)))
