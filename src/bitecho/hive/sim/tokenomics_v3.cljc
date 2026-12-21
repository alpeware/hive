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

(def hard-cap-ech "BIP-058 §2 hard supply cap (42B ECH)." 42000000000)
(def genesis-supply-ech "Genesis 45% allocation (18.9B ECH)." 18900000000)
(def genesis-bootstrap-custody-ech "Genesis Bootstrap 10% custody pool (4.2B ECH)." 4200000000)
(def remaining-emission-pool-ech "Remaining 55% emission pool (23.1B ECH)." 23100000000)
(def min-burn-floor-bps "BIP-049 uniform 25% burn floor in basis points." 2500)
(def chunk-size-bytes "Live storage chunk bound (192 KiB)." (* 192 1024))
(def linear-55-horizon-days "Reference 20-year linear-55 emission horizon in days." (* 20 365))
(def linear-55-daily-cap-ech "Daily cap under 20-year linear-55 schedule." (quot remaining-emission-pool-ech linear-55-horizon-days))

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
   ;; Uniform BIP-049 Burn Floor
   :burn-floor-bps 2500                   ;; 25% burn / 75% operator escrow
   ;; Wash Trading & Colluding Validator Attack
   :wash-fraction-bps 0                   ;; 0, 1000 (10%), 5000 (50%) of organic paid volume
   :validator-stake-bps 5000              ;; colluding validator stake share (0..10000 bps)
   ;; Faucet & Welcome-Subnet Subsidy (funded from 4.2B Genesis Bootstrap custody, NOT new mint)
   :faucet-source :bootstrap-custody      ;; :bootstrap-custody (4.2B pre-minted) | :additive-mint (legacy Sim v1)
   :faucet-claim-rate-bps 100             ;; 1% of users claim/day before sunset
   :faucet-claim-ech 1000
   :faucet-daily-cap-ech 250000           ;; hard daily cap on faucet+welcome subsidy
   :faucet-sunset-day 365                 ;; subsidy sunsets after day 365
   ;; Emission Schedule for Remaining 55% (23.1B ECH)
   :emission-mode :burn-matched-decay     ;; :linear-55 | :burn-matched | :burn-matched-decay
   :alpha-bps 5000                        ;; aligns with live treasury.cljc k <= 0.50 (< 1.0 strictly!)
   :remaining-pool-ech remaining-emission-pool-ech
   :day-index 0})

;; ---------------------------------------------------------------------------
;; Pure Anti-Gaming Wash-Attack Evaluator
;; ---------------------------------------------------------------------------

(defn evaluate-wash-attack
  "Evaluates net PnL of a colluding validator + service-operator generating `wash-volume-ech`.
   - Burned: B_wash = floor(V * burn_floor_bps / 10000)
   - Operator fee recycled to self: V - B_wash
   - Extra emission induced (if burn-matched): delta_I = floor(alpha_bps * B_wash / 10000)
   - Validator capture: floor(validator_stake_bps * delta_I / 10000)
   - Net PnL = -B_wash + validator_capture.
   Strictly negative iff alpha_bps < 10000 (or stake < 100% when alpha = 10000)."
  [{:keys [wash-volume-ech burn-floor-bps alpha-bps validator-stake-bps emission-mode]
    :or {emission-mode :burn-matched alpha-bps 8000 validator-stake-bps 10000}}]
  (let [v (max 0 (long wash-volume-ech))
        b-bps (max 0 (min 10000 (long burn-floor-bps)))
        a-bps (max 0 (long alpha-bps))
        s-bps (max 0 (min 10000 (long validator-stake-bps)))
        wash-burn (quot (* v b-bps) 10000)
        induced-emit (case emission-mode
                       (:burn-matched :burn-matched-decay) (quot (* wash-burn a-bps) 10000)
                       :linear-55 0
                       0)
        validator-capture (quot (* induced-emit s-bps) 10000)
        net-pnl (- validator-capture wash-burn)]
    {:wash-volume-ech v
     :wash-burn-ech wash-burn
     :induced-emission-ech induced-emit
     :validator-capture-ech validator-capture
     :washer-net-pnl-ech net-pnl
     :net-negative? (if (pos? v) (neg? net-pnl) true)}))

;; ---------------------------------------------------------------------------
;; Single-Day & Multi-Day Trajectory Simulation
;; ---------------------------------------------------------------------------

(defn effective-alpha-bps
  "Asymptotic decay of burn-match ratio alpha as the 55% emission pool depletes.
   Always strictly <= alpha-bps (which must be < 10000)."
  [alpha-bps remaining-pool-ech emission-mode]
  (let [a (max 0 (long alpha-bps))]
    (case emission-mode
      :burn-matched a
      :burn-matched-decay (quot (* a (max 0 (long remaining-pool-ech)))
                                remaining-emission-pool-ech)
      :linear-55 0
      0)))

(defn simulate-day
  "Pure single-day simulation returning exact integer ECH burn, issuance, operator earnings,
   washer PnL, and equilibrium metrics."
  [cfg]
  (let [{:keys [users msgs-per-user-day mesh-ratio-bps mesh-burn-ech
                ack-policy ack-burn-ech
                rpc-calls-per-user-day rpc-floor-ech rpc-base-ech rpc-k-per-1k-fuel rpc-mean-fuel-units
                burn-floor-bps wash-fraction-bps validator-stake-bps
                faucet-claim-rate-bps faucet-claim-ech faucet-daily-cap-ech faucet-sunset-day
                emission-mode alpha-bps remaining-pool-ech day-index]} (merge default-config cfg)
        u (max 0 (long users))
        b-bps (max min-burn-floor-bps (min 10000 (long burn-floor-bps)))
        total-msgs (* u (long msgs-per-user-day))
        mesh-msgs (quot (* total-msgs (long mesh-ratio-bps)) 10000)
        b-mesh (* mesh-msgs (long mesh-burn-ech))
        b-ack (case ack-policy
                :receiver-all (* total-msgs (long ack-burn-ech))
                :mesh-only-sender (* mesh-msgs (long ack-burn-ech))
                :none 0
                0)
        ;; Storage (192 KiB chunk-native)
        storage-gross (* u (storage-daily-gross-ech (merge default-config cfg)))
        b-storage (quot (* storage-gross b-bps) 10000)
        op-storage (- storage-gross b-storage)
        ;; Mode B Paid Datalog RPC (scan-cost)
        avg-rpc-price (datalog-scan-price-ech rpc-floor-ech rpc-base-ech rpc-k-per-1k-fuel rpc-mean-fuel-units)
        rpc-gross (* u (long rpc-calls-per-user-day) avg-rpc-price)
        b-rpc (quot (* rpc-gross b-bps) 10000)
        op-rpc (- rpc-gross b-rpc)
        ;; Organic paid volume & wash attack
        organic-paid-gross (+ storage-gross rpc-gross)
        wash-volume (quot (* organic-paid-gross (long wash-fraction-bps)) 10000)
        eff-alpha (effective-alpha-bps alpha-bps remaining-pool-ech emission-mode)
        wash-res (evaluate-wash-attack {:wash-volume-ech wash-volume
                                        :burn-floor-bps b-bps
                                        :alpha-bps eff-alpha
                                        :validator-stake-bps validator-stake-bps
                                        :emission-mode emission-mode})
        b-wash (:wash-burn-ech wash-res)
        total-burn (+ b-mesh b-ack b-storage b-rpc b-wash)
        ;; Faucet / welcome-subnet subsidy (explicit cap + sunset)
        raw-faucet (if (< (long day-index) (long faucet-sunset-day))
                     (* (quot (* u (long faucet-claim-rate-bps)) 10000) (long faucet-claim-ech))
                     0)
        i-faucet (min (long faucet-daily-cap-ech) raw-faucet)
        ;; Emission
        pool-avail (max 0 (long remaining-pool-ech))
        raw-emit (case emission-mode
                   :linear-55 linear-55-daily-cap-ech
                   (:burn-matched :burn-matched-decay)
                   (min linear-55-daily-cap-ech (quot (* total-burn eff-alpha) 10000))
                   0)
        i-emit (min pool-avail raw-emit)
        total-issuance (+ i-emit i-faucet)
        net-bi (- total-burn total-issuance)
        op-earn-organic (+ op-storage op-rpc)]
    {:users u
     :day-index (long day-index)
     :burn-mesh-ech b-mesh
     :burn-ack-ech b-ack
     :burn-storage-ech b-storage
     :burn-rpc-ech b-rpc
     :burn-wash-ech b-wash
     :total-burn-ech total-burn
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
   and 23.1B emission pool cap at every step."
  [cfg]
  (let [c (merge default-config cfg)
        days (max 1 (long (:days c)))
        weights (sample-operator-weights (:seed c) (:operators c))
        w-sum (reduce + 0.0 weights)
        op-gini (gini-coefficient weights)]
    (loop [d 0
           supply (long genesis-supply-ech)
           rem-pool (long remaining-emission-pool-ech)
           rem-bootstrap (long genesis-bootstrap-custody-ech)
           cum-emit 0
           cum-faucet 0
           cum-burn 0
           cum-op-earn 0
           first-eq-day nil
           last-day nil]
      (if (>= d days)
        (let [total-minted (+ genesis-supply-ech
                              cum-emit
                              (if (= :additive-mint (:faucet-source c)) cum-faucet 0))
              ann-burn (quot (* cum-burn 365) days)
              starvation? (or (zero? supply) (> (* ann-burn 10) supply))]
          {:config c
           :operator-gini op-gini
           :operator-top1-share (if (pos? w-sum) (/ (apply max weights) w-sum) 0.0)
           :time-to-equilibrium-day first-eq-day
           :last-day last-day
           :final {:days-simulated days
                   :supply-ech supply
                   :total-minted-ech total-minted
                   :remaining-emission-pool-ech rem-pool
                   :remaining-bootstrap-custody-ech rem-bootstrap
                   :cumulative-emitted-ech cum-emit
                   :cumulative-faucet-ech cum-faucet
                   :cumulative-burned-ech cum-burn
                   :cumulative-operator-earn-ech cum-op-earn
                   :annualized-burn-ech ann-burn
                   :deflationary-starvation-warning? starvation?
                   :net-annualized-bi-ech (quot (* (- cum-burn (+ cum-emit cum-faucet)) 365) days)}})
        (let [day-res (simulate-day (assoc c :day-index d :remaining-pool-ech rem-pool))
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
              next-rem-pool (max 0 (- rem-pool eff-emit))
              next-rem-boot (if (= :bootstrap-custody (:faucet-source c))
                              (max 0 (- rem-bootstrap eff-faucet))
                              rem-bootstrap)
              eq-day (or first-eq-day (when (>= day-burn (+ eff-emit eff-faucet)) d))]
          (recur (inc d)
                 next-supply
                 next-rem-pool
                 next-rem-boot
                 (+ cum-emit eff-emit)
                 (+ cum-faucet eff-faucet)
                 (+ cum-burn day-burn)
                 (+ cum-op-earn (:operator-earn-ech day-res))
                 eq-day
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
        traj-1y-100k (simulate-trajectory (assoc c :users 100000 :days 365))]
    {:seed (:seed c)
     :matrix (vec matrix)
     :sensitivity sensitivity
     :trajectory-5y-10k traj-5y
     :trajectory-1y-100k traj-1y-100k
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
  "Formats a BIP-058 sweep result as a concise markdown report for team/artifact publishing."
  [sweep]
  (let [t (:trajectory-5y-10k sweep)
        f (:final t)
        t100k (get-in sweep [:trajectory-1y-100k :final])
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
        lines (concat
               [(str "# BIP-058 Tokenomics v3 — Hive Sans-IO Deterministic Sweep v2 (Seed " (:seed sweep) ")")
                ""
                "- **Status:** Draft + Sim evidence ONLY (NO ratification)."
                "- **Model:** `alpeware/hive` `bitecho.hive.sim.tokenomics-v3` (pure Sans-IO `.cljc`, integer ECH, `192 KiB` chunk storage matching `ns1` `99.66% <= 64 KiB`, Mode B `max(floor, base + k*fuel)` scan-cost, live `mesh-only-sender` ack, `burn-matched-decay` `alpha = 0.50` aligning with `treasury.cljc`, colluding `100%` validator+washer stress, `4.2B` Bootstrap custody faucet)."
                ""
                "## 1. Core Matrix (`mesh-only-sender` ack, `10%` mesh, `burn-matched-decay alpha=0.50`, colluding `s=100%` validator)"
                ""
                "| Users | Wash % | Total Burn/day | Storage+RPC Burn/day | Op Earn/day | Issuance (Emit+Faucet)/day | Net (B-I)/day | Washer PnL/day (`s=100%`) | Eq? |"
                "|---:|---:|---:|---:|---:|---:|---:|---:|:---:|"]
               matrix-rows
               [""
                "## 2. Sensitivity Tornado (10k & 1k Users, Wash 0%)"
                ""
                "| Scenario | Burn/day | Issuance/day | Net (B-I)/day | Eq? |"
                "|---|---:|---:|---:|:---:|"]
               sens-rows
               [""
                "## 3. Multi-Year Trajectory & Deflationary Starvation Check (Seed 58)"
                ""
                (str "- **Operator Earnings Gini (`100` ops):** `" (fmt-fixed (:operator-gini t) 3)
                     "` (top-1 share: `" (fmt-fixed (* 100.0 (:operator-top1-share t)) 1) "%`)")
                (str "- **10k-User 5-Year Supply:** `" (:supply-ech f) "` ECH (Hard Cap: `" hard-cap-ech
                     "` ECH — **NEVER BREACHED**; `deflationary-starvation-warning? = " (:deflationary-starvation-warning? f) "`)")
                (str "- **10k-User 5-Year Cumulative Emitted / Burned / Faucet:** `"
                     (:cumulative-emitted-ech f) "` / `" (:cumulative-burned-ech f) "` / `" (:cumulative-faucet-ech f) "` ECH")
                (str "- **100k-User 1-Year Annualized Burn (static nominal floors):** `"
                     (:annualized-burn-ech t100k) "` ECH/yr -> Year-1 Supply `" (:supply-ech t100k)
                     "` ECH (`deflationary-starvation-warning? = " (:deflationary-starvation-warning? t100k) "`)")
                (str "- **Time to Equilibrium:** Day `" (:time-to-equilibrium-day t) "`")
                (str "- **Gate Summary:** `all-wash-negative? = " (:all-wash-negative? sweep)
                     "`, `eq-at-10k-baseline? = " (:eq-at-10k-baseline? sweep)
                     "`, `eq-at-10k-p2p-99pct? = " (:eq-at-10k-p2p-99pct? sweep) "`")])]
    (str/join "\n" lines)))
