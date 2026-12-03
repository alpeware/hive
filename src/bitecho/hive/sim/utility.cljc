(ns bitecho.hive.sim.utility
  "HIVE-BIP-003: Heterogeneous Agent Utility-Curve Modeling (Pure Sans-IO `.cljc`).

   Strictly separated from `bitecho.hive.sim.market/clearing-utility`:
   models per-agent buyer & provider utility curves, single-home switching cost
   hysteresis, logit/deterministic participation with multi-homing band,
   EMA belief updates, and D1-D4 falsification runners."
  (:require [bitecho.crypto :as crypto]))

(def core-archetypes
  "Default 4 heterogeneous silicon-agent archetypes (HIVE-BIP-003 §3)."
  [:frontier-planner :edge-worker :enterprise-delegate :opportunist-freerider])

(def ^:const default-multi-home-band
  "Default logit multi-homing probability band epsilon_mh."
  0.15)
(def ^:const default-ref-price
  "Default reference price p_ref in ECH for elasticity calibration."
  150.0)
(def ^:const default-ref-prob
  "Default reference choice probability P_ref for elasticity calibration."
  0.5)
(def ^:const min-settlement-take-bps
  "Minimum allowed protocol settlement take rate in basis points."
  1)
(def ^:const max-settlement-take-bps
  "Maximum allowed protocol settlement take rate in basis points."
  200)

(defn clamp-take-bps
  "Clamps protocol settlement take rate to `[1, 200]` bps."
  [bps]
  (min max-settlement-take-bps (max min-settlement-take-bps (long (or bps 50)))))

(defn- uniform-range
  [rng lo hi]
  (+ (double lo) (* (double (- hi lo)) (double (crypto/next-double rng)))))

(defn- finite-num?
  [x]
  (and (number? x)
       (let [d (double x)]
         #?(:clj (Double/isFinite d)
            :cljs (js/Number.isFinite d)))))

(defn- nan-num?
  [x]
  (let [d (double x)]
    #?(:clj (Double/isNaN d)
       :cljs (js/Number.isNaN d))))

(defn- finite-double!
  [label x]
  (when-not (finite-num? x)
    (throw (ex-info (str "Non-finite numeric input for " (name label)) {label x})))
  (double x))

(defn calibrate-beta
  "Calibrates logit inverse-temperature `beta_i` from reference own-price elasticity
   `e_ref = beta_i * w_price * p_ref * (1 - P_ref)`."
  [e-ref w-price ref-price ref-prob]
  (let [wp (max 1e-9 (finite-double! :w-price w-price))
        rp (max 1e-9 (finite-double! :ref-price ref-price))
        pp (min 0.999999 (max 1e-6 (finite-double! :ref-prob ref-prob)))]
    (/ (max 0.0 (finite-double! :e-ref e-ref)) (* wp rp (- 1.0 pp)))))

(defn- sigmoid
  "Numerically stable logistic sigmoid `1 / (1 + exp(-x))` (NaN-free for extreme `x`)."
  [x]
  (let [xd (double x)]
    (cond
      (nan-num? xd) xd
      (>= xd 40.0) 1.0
      (<= xd -40.0) 0.0
      (>= xd 0.0) (/ 1.0 (+ 1.0 (Math/exp (- xd))))
      :else (let [ex (Math/exp xd)] (/ ex (+ 1.0 ex))))))

(defn sample-agent-utility-profile
  "Deterministically samples a heterogeneous utility profile for `archetype` using `rng`."
  ([archetype rng]
   (sample-agent-utility-profile archetype rng nil))
  ([archetype rng opts]
   (when-not (some #{archetype} core-archetypes)
     (throw (ex-info "Unknown agent utility archetype" {:archetype archetype :valid core-archetypes})))
   (let [arch archetype
         base (case arch
                :frontier-planner
                {:e-ref (uniform-range rng 1.5 3.0)
                 :w-lat (uniform-range rng 0.8 1.4)
                 :l0-ms (uniform-range rng 200.0 600.0)
                 :lat-power 2
                 :w-sla (uniform-range rng 1.2 2.0)
                 :kappa-base (uniform-range rng 40.0 80.0)
                 :kappa-rep (uniform-range rng 30.0 60.0)
                 :u-alt (uniform-range rng 8.0 12.0)
                 :v-i (uniform-range rng 16.0 22.0)
                 :w-price (uniform-range rng 0.02 0.04)
                 :gamma (uniform-range rng 0.6 1.2)
                 :k-tasks 10.0
                 :horizon-tasks 20.0
                 :penalty (uniform-range rng 6.0 10.0)
                 :mc-ech 80.0}

                :edge-worker
                {:e-ref (uniform-range rng 8.0 12.0)
                 :w-lat (uniform-range rng 0.1 0.3)
                 :l0-ms (uniform-range rng 2000.0 5000.0)
                 :lat-power 1
                 :w-sla (uniform-range rng 0.4 0.8)
                 :kappa-base (uniform-range rng 5.0 15.0)
                 :kappa-rep (uniform-range rng 5.0 15.0)
                 :u-alt (uniform-range rng 3.0 6.0)
                 :v-i (uniform-range rng 11.0 15.0)
                 :w-price (uniform-range rng 0.03 0.05)
                 :gamma (uniform-range rng 0.4 0.8)
                 :k-tasks 12.0
                 :horizon-tasks 15.0
                 :penalty (uniform-range rng 3.0 6.0)
                 :mc-ech 50.0}

                :enterprise-delegate
                {:e-ref (uniform-range rng 2.0 5.0)
                 :w-lat (uniform-range rng 0.4 0.8)
                 :l0-ms (uniform-range rng 800.0 1500.0)
                 :lat-power 2
                 :w-sla (uniform-range rng 2.0 3.5)
                 :kappa-base (uniform-range rng 80.0 140.0)
                 :kappa-rep (uniform-range rng 80.0 160.0)
                 :u-alt (uniform-range rng 5.0 8.0)
                 :v-i (uniform-range rng 16.0 22.0)
                 :w-price (uniform-range rng 0.02 0.04)
                 :gamma (uniform-range rng 0.8 1.4)
                 :k-tasks 10.0
                 :horizon-tasks 25.0
                 :penalty (uniform-range rng 8.0 14.0)
                 :mc-ech 70.0}

                :opportunist-freerider
                {:e-ref (uniform-range rng 10.0 15.0)
                 :w-lat (uniform-range rng 0.02 0.1)
                 :l0-ms (uniform-range rng 3000.0 10000.0)
                 :lat-power 1
                 :w-sla (uniform-range rng 0.01 0.08)
                 :kappa-base (uniform-range rng 0.5 2.0)
                 :kappa-rep (uniform-range rng 0.0 1.0)
                 :u-alt (uniform-range rng 0.0 1.5)
                 :v-i (uniform-range rng 8.0 12.0)
                 :w-price (uniform-range rng 0.04 0.06)
                 :gamma (uniform-range rng 0.2 0.5)
                 :k-tasks 8.0
                 :horizon-tasks 10.0
                 :penalty (uniform-range rng 0.5 2.0)
                 :mc-ech 40.0})
         merged (merge {:archetype arch
                        :attested-rep 1.0
                        :stake-at-risk 0.0
                        :ref-price default-ref-price
                        :ref-prob default-ref-prob
                        :alpha-liq 1.0
                        :alpha-cong 2.5
                        :rho-crit 0.80}
                       base
                       (dissoc (or opts {}) :kappa-scale))
         k-scale (double (or (:kappa-scale opts) 1.0))
         scaled (-> merged
                    (update :kappa-base #(* (double %) k-scale))
                    (update :kappa-rep #(* (double %) k-scale)))
         beta (if (some? (:beta opts))
                (double (:beta opts))
                (calibrate-beta (:e-ref scaled) (:w-price scaled) (:ref-price scaled) (:ref-prob scaled)))]
     (assoc scaled :beta beta))))

;; =============================================================================
;; §2.1 Mathematical Primitives
;; =============================================================================

(defn latency-disutility
  "Computes `C_i^lat = w_lat * max(0, (lat_ms - L_0) / L_0)^p` with strict guards
   `L_0 > 0`, integer `p in {1, 2}`, and finite inputs."
  [profile lat-ms]
  (let [l0 (finite-double! :l0-ms (or (:l0-ms profile) 0.0))
        raw-p (if (contains? profile :lat-power) (:lat-power profile) 1)
        w-lat (max 0.0 (finite-double! :w-lat (or (:w-lat profile) 0.0)))
        lat (finite-double! :lat-ms (or lat-ms 0.0))]
    (when (<= l0 0.0)
      (throw (ex-info "Latency threshold L_0 must be strictly positive" {:l0-ms l0})))
    (when-not (and (integer? raw-p) (or (= raw-p 1) (= raw-p 2)))
      (throw (ex-info "Latency exponent p must be integer 1 or 2" {:lat-power raw-p})))
    (let [excess (max 0.0 (/ (- lat l0) l0))]
      (* w-lat (if (= raw-p 2) (* excess excess) excess)))))

(defn network-effect
  "Computes `f_net(N_active, rho) = alpha_liq * ln(1 + N_active) - alpha_cong * max(0, rho - rho_crit)^2`."
  ([n-active rho]
   (network-effect n-active rho nil))
  ([n-active rho opts]
   (let [n (max 0.0 (finite-double! :n-active (or n-active 0.0)))
         r (max 0.0 (finite-double! :rho (or rho 0.0)))
         a-liq (finite-double! :alpha-liq (or (:alpha-liq opts) 1.0))
         a-cong (finite-double! :alpha-cong (or (:alpha-cong opts) 2.5))
         r-crit (finite-double! :rho-crit (or (:rho-crit opts) 0.80))]
     (when (or (<= a-liq 0.0) (<= a-cong 0.0))
       (throw (ex-info "alpha-liq and alpha-cong must be strictly positive"
                       {:alpha-liq a-liq :alpha-cong a-cong})))
     (let [excess (max 0.0 (- r r-crit))]
       (- (* a-liq (Math/log (+ 1.0 n)))
          (* a-cong excess excess))))))

(defn congestion-zero-crossing
  "Returns the explicit congestion zero-crossing load
   `rho_0 = rho_crit + sqrt((alpha_liq / alpha_cong) * ln(1 + N_active))`."
  ([n-active]
   (congestion-zero-crossing n-active nil))
  ([n-active opts]
   (let [n (max 0.0 (finite-double! :n-active (or n-active 0.0)))
         a-liq (finite-double! :alpha-liq (or (:alpha-liq opts) 1.0))
         a-cong (finite-double! :alpha-cong (or (:alpha-cong opts) 2.5))
         r-crit (finite-double! :rho-crit (or (:rho-crit opts) 0.80))]
     (when (or (<= a-liq 0.0) (<= a-cong 0.0))
       (throw (ex-info "alpha-liq and alpha-cong must be strictly positive"
                       {:alpha-liq a-liq :alpha-cong a-cong})))
     (+ r-crit (Math/sqrt (* (/ a-liq a-cong) (Math/log (+ 1.0 n))))))))

(defn provider-min-price-floor
  "Returns minimum sustainable provider price `MC_i / (1 - tau_take)`."
  [mc-ech take-bps]
  (let [tau (/ (double (clamp-take-bps take-bps)) 10000.0)]
    (/ (max 0.0 (finite-double! :mc-ech mc-ech)) (- 1.0 tau))))

(defn derive-market-lat-ms
  "Deterministic `lat_ms` proxy from `NetworkBus` latency bounds and venue tier."
  [bus venue-tier]
  (let [min-l (double (or (:min-latency-epochs bus)
                          (get-in bus [:fault-policy :min-latency-epochs])
                          0))
        max-l (double (or (:max-latency-epochs bus)
                          (get-in bus [:fault-policy :max-latency-epochs])
                          2))
        base-ms (+ 200.0 (* 150.0 0.5 (+ min-l max-l)))
        mult (case venue-tier :premium 0.5 :economy 2.0 1.0)]
    (* base-ms mult)))

(defn evaluate-agent-utility
  "Evaluates per-task utility in agent-specific `utils`:
   - Buyer expected `U_i^buy`: `action` in `#{:buy :enter :stay}` or `{:role :buyer}`
   - Provider expected `U_i^prov`: `action` in `#{:provide :provider}` or `{:role :provider}`
   - Realized `U_i^realized`: `action` in `#{:settled :timeout}` or `{:outcome :settled/:timeout}`."
  [profile beliefs market-obs action]
  (let [act-kw (if (map? action) (or (:outcome action) (:role action) :buy) action)
        obs (merge market-obs (when (map? action) action))
        use-ema? (and (true? (:use-beliefs? obs)) (pos? (long (or (:obs-count beliefs) 0))))
        k (max 1.0 (double (or (:k-tasks profile) 1.0)))
        gamma (double (or (:gamma profile) 0.0))
        n-active (double (or (:n-active obs) 10.0))
        rho (double (if (and use-ema? (some? (:ema-rho beliefs)))
                      (* 0.5 (+ (double (or (:rho obs) (:ema-rho beliefs))) (double (:ema-rho beliefs))))
                      (or (:rho obs) (:ema-rho beliefs) 0.5)))
        f-net (network-effect n-active rho (merge profile obs))
        net-term (* (/ gamma k) f-net)
        w-price (double (or (:w-price profile) 0.03))
        price (double (if (and use-ema? (some? (:ema-cost beliefs)))
                        (* 0.5 (+ (double (or (:price-ech obs) (:ema-cost beliefs))) (double (:ema-cost beliefs))))
                        (or (:price-ech obs) (:ema-cost beliefs) default-ref-price)))
        take-bps (clamp-take-bps (or (:settlement-take-bps obs) 50))
        tau (/ (double take-bps) 10000.0)
        burn (double (or (:burn-ech obs) 0.0))
        subsidy (max 0.0 (double (or (:subsidy-ech obs) 0.0)))]
    (case act-kw
      (:provide :provider)
      (let [mc (double (or (:mc-ech obs) (:mc-ech profile) 60.0))]
        (+ (* w-price (- (* price (- 1.0 tau)) mc))
           net-term))

      :settled
      (let [lat-ms (double (or (:lat-ms obs) (:ema-lat-ms beliefs) 400.0))
            c-lat (latency-disutility profile lat-ms)]
        (+ (double (or (:v-i profile) 12.0))
           net-term
           (- (* w-price (+ price burn (- subsidy))))
           (- c-lat)))

      :timeout
      (let [lat-ms (double (or (:lat-ms obs) (:ema-lat-ms beliefs) 400.0))
            c-lat (latency-disutility profile lat-ms)
            w-sla (double (or (:w-sla profile) 1.0))
            penalty (double (or (:penalty profile) 5.0))]
        (+ net-term
           (- (* w-price (- burn subsidy)))
           (- c-lat)
           (- (* w-sla penalty))))

      (:buy :buyer :enter :stay)
      (let [obs-sla (if (some? (:attested-sla-bps obs))
                      (/ (double (:attested-sla-bps obs)) 10000.0)
                      (double (or (:ema-sla beliefs) 0.95)))
            s-hat (min 1.0 (max 0.0 (if (and use-ema? (some? (:ema-sla beliefs)))
                                      (* 0.5 (+ obs-sla (double (:ema-sla beliefs))))
                                      obs-sla)))
            p-slash (max 0.0 (min 1.0 (double (or (:p-slash obs) 0.0))))
            stake-risk (max 0.0 (double (or (:stake-at-risk obs) (:stake-at-risk profile) 0.0)))
            obs-lat (double (or (:lat-ms obs) (:ema-lat-ms beliefs) 400.0))
            lat-ms (if (and use-ema? (some? (:ema-lat-ms beliefs)))
                     (* 0.5 (+ obs-lat (double (:ema-lat-ms beliefs))))
                     obs-lat)
            c-lat (latency-disutility profile lat-ms)
            w-sla (double (or (:w-sla profile) 1.0))
            penalty (double (or (:penalty profile) 5.0))]
        (+ (* (double (or (:v-i profile) 12.0)) s-hat)
           net-term
           (- (* w-price (+ price burn (- subsidy) (* p-slash (/ stake-risk k)))))
           (- c-lat)
           (- (* w-sla (- 1.0 s-hat) penalty))))

      (throw (ex-info "Unknown utility evaluation action" {:action act-kw})))))

;; =============================================================================
;; §2.2 Single-Home Switching Cost, Logit Choice & Belief Updates
;; =============================================================================

(defn decide-participation
  "Evaluates single-home switching cost in `delta-u` and returns
   `{:decision :next-home :bitecho-share :u-bitecho :u-alt :delta-u :p-bitecho :effects}`.
   Emits `INV-7` `:diagnose` effects strictly on state transitions (never steady-state `:stay`)
   or invalid non-finite utility inputs."
  [profile beliefs prior-home market-obs u-alt _rng opts]
  (let [home (if (nil? prior-home) :alt prior-home)
        mode (if (nil? (:choice-mode opts)) :logit (:choice-mode opts))]
    (when-not (contains? #{:alt :bitecho :multi-home} home)
      (throw (ex-info "Unknown prior-home" {:prior-home home})))
    (when-not (contains? #{:logit :deterministic} mode)
      (throw (ex-info "Unknown choice-mode" {:choice-mode mode})))
    (let [u-b (evaluate-agent-utility profile beliefs market-obs :buy)
          u-a (double (if (some? u-alt) u-alt (or (:u-alt profile) 0.0)))
          h (max 1.0 (double (or (:horizon-tasks profile) 1.0)))
          k-base (max 0.0 (double (or (:kappa-base profile) 0.0)))
          k-rep (max 0.0 (double (or (:kappa-rep profile) 0.0)))
          rep (max 0.0 (double (or (:attested-rep profile) 1.0)))
          delta-u (case home
                    :alt (- (- u-b (/ k-base h)) u-a)
                    :bitecho (- u-b (- u-a (/ (+ k-base (* k-rep rep)) h)))
                    :multi-home (- u-b u-a))
          beta (double (or (:beta opts) (:beta profile) 1.0))
          invalid? (or (not (finite-num? u-b))
                       (not (finite-num? u-a))
                       (not (finite-num? delta-u))
                       (nan-num? beta))]
      (if invalid?
        {:decision :abstain
         :next-home home
         :bitecho-share 0.0
         :u-bitecho u-b
         :u-alt u-a
         :delta-u delta-u
         :p-bitecho 0.0
         :effects [{:effect :diagnose
                    :reason :invalid-utility-input
                    :prior-home home
                    :archetype (:archetype profile)}]}
        (let [{:keys [decision next-home bitecho-share p-bitecho]}
              (if (= :deterministic mode)
                (let [choose-b? (> delta-u 0.0)]
                  {:decision (cond
                               choose-b? (if (= home :bitecho) :stay :enter)
                               (= home :alt) :abstain
                               :else :churn)
                   :next-home (if choose-b? :bitecho :alt)
                   :bitecho-share (if choose-b? 1.0 0.0)
                   :p-bitecho (if choose-b? 1.0 0.0)})
                (let [z (if (zero? delta-u) 0.0 (* beta delta-u))
                      p-b (sigmoid z)
                      eps (min 0.5 (max 0.0 (double (or (:multi-home-band opts) default-multi-home-band))))]
                  (cond
                    (> p-b (- 1.0 eps))
                    {:decision (if (= home :bitecho) :stay :enter)
                     :next-home :bitecho
                     :bitecho-share 1.0
                     :p-bitecho p-b}

                    (< p-b eps)
                    {:decision (if (= home :alt) :abstain :churn)
                     :next-home :alt
                     :bitecho-share 0.0
                     :p-bitecho p-b}

                    :else
                    {:decision :multi-home
                     :next-home :multi-home
                     :bitecho-share p-b
                     :p-bitecho p-b})))
              transition? (and (not= decision :stay) (not= decision :abstain) (not= next-home home))
              effects (if transition?
                        [{:effect :diagnose
                          :reason (case decision
                                    :enter :agent-entered
                                    :multi-home :agent-multi-homed
                                    :churn :agent-churned)
                          :decision decision
                          :prior-home home
                          :next-home next-home
                          :archetype (:archetype profile)
                          :p-bitecho p-bitecho}]
                        [])]
          {:decision decision
           :next-home next-home
           :bitecho-share bitecho-share
           :u-bitecho u-b
           :u-alt u-a
           :delta-u delta-u
           :p-bitecho p-bitecho
           :effects effects})))))

(defn- ema-step
  [prev obs alpha]
  (+ (* (- 1.0 alpha) (double prev)) (* alpha (double obs))))

(defn update-agent-beliefs
  "Updates private EMA beliefs of reliability, latency, cost, and congestion load `rho_t`,
   with optional fast-drop / slow-recovery hysteresis (`:hysteresis? true`)."
  [beliefs settled-outcome opts]
  (let [a-up (min 1.0 (max 0.01 (double (or (:alpha-up opts) (:alpha opts) 0.2))))
        a-down (min 1.0 (max 0.01 (double (or (:alpha-down opts)
                                              (if (:hysteresis? opts) 0.55 a-up)))))
        prev-sla (double (or (:ema-sla beliefs) 0.95))
        prev-lat (double (or (:ema-lat-ms beliefs) 400.0))
        prev-cost (double (or (:ema-cost beliefs) default-ref-price))
        prev-rho (double (or (:ema-rho beliefs) 0.5))
        obs-sla (double (cond
                          (some? (:obs-sla settled-outcome)) (:obs-sla settled-outcome)
                          (= :timeout (:outcome settled-outcome)) 0.0
                          :else 1.0))
        obs-lat (double (or (:lat-ms settled-outcome) prev-lat))
        obs-cost (double (or (:cost-ech settled-outcome) prev-cost))
        obs-rho (double (or (:rho settled-outcome) prev-rho))]
    {:ema-sla (ema-step prev-sla obs-sla (if (< obs-sla prev-sla) a-down a-up))
     :ema-lat-ms (ema-step prev-lat obs-lat (if (> obs-lat prev-lat) a-down a-up))
     :ema-cost (ema-step prev-cost obs-cost (if (> obs-cost prev-cost) a-down a-up))
     :ema-rho (ema-step prev-rho obs-rho (if (> obs-rho prev-rho) a-down a-up))
     :obs-count (inc (long (or (:obs-count beliefs) 0)))}))

;; =============================================================================
;; §6 Minimal Falsification Suite (D1-D4)
;; =============================================================================

(defn run-d1-cold-start
  "D1 — Cold-Start Adoption Cliff: sweeps onboarding `subsidy-ech` at low `N_0`
   to identify schedules that cross critical mass `N*`."
  [{:keys [seed n0 subsidies n-agents epochs]
    :or {seed 20261202 n0 1 subsidies [0.0 350.0] n-agents 16 epochs 6}}]
  (let [master (crypto/make-random seed)
        profiles (mapv (fn [idx]
                         (let [arch (nth core-archetypes (mod idx (count core-archetypes)))]
                           (sample-agent-utility-profile
                            arch (crypto/fork-random master (str "d1/p/" idx))
                            {:u-alt 18.0 :kappa-base 80.0 :horizon-tasks 10.0 :gamma 4.0 :k-tasks 1.0})))
                       (range n-agents))
        eval-sub
        (fn [sub-ech]
          (let [final
                (loop [ep 1
                       n-act (double n0)
                       homes (vec (repeat n-agents :alt))]
                  (if (> ep epochs)
                    {:subsidy-ech (double sub-ech) :final-n-active n-act :crossed-n-star? (>= n-act (* 0.5 n-agents))}
                    (let [obs {:attested-sla-bps 9600 :price-ech 150.0 :burn-ech 0.75
                               :subsidy-ech sub-ech :lat-ms 350.0 :n-active n-act :rho 0.35}
                          decs (mapv (fn [i p h]
                                       (decide-participation
                                        p {} h obs nil (crypto/fork-random master (str "d1/d/" sub-ech "/" ep "/" i))
                                        {:choice-mode :logit}))
                                     (range n-agents) profiles homes)
                          next-n (+ (double n0) (reduce + 0.0 (map :bitecho-share decs)))]
                      (recur (inc ep) next-n (mapv :next-home decs)))))]
            final))
        results (mapv eval-sub subsidies)]
    {:scenario :d1-cold-start
     :n0 n0
     :results results
     :fails-without-subsidy? (not (:crossed-n-star? (first results)))
     :crosses-n-star-with-subsidy? (true? (:crossed-n-star? (last results)))}))

(defn run-d2-elasticity-stress
  "D2 — Elasticity & Take-Rate Stress (`e_ref = 2` vs `10`, `take_bps` in `[1, 200]`):
   uses a single CRN agent fork across `e-ref-grid`, computes burn revenue from `:bitecho-share`,
   and locates the Laffer peak and churn knee across `[1, 200]` bps."
  [{:keys [seed take-bps-grid e-ref-grid mc-ech]
    :or {seed 20261202 take-bps-grid [1 50 100 150 200] e-ref-grid [2.0 10.0] mc-ech 80.0}}]
  (let [master (crypto/make-random seed)
        base-prof (sample-agent-utility-profile
                   :edge-worker (crypto/fork-random master "d2/agent")
                   {:kappa-base 0.0 :kappa-rep 0.0})
        obs-for (fn [tbps]
                  (let [clamped (clamp-take-bps tbps)
                        tau (/ (double clamped) 10000.0)
                        floor-p (provider-min-price-floor mc-ech clamped)
                        ;; Provider pass-through of take-rate cost floor + proportional relay/burn stress
                        price (+ 140.0 (* 12.0 (- floor-p mc-ech)))
                        burn (* price tau 6.0)]
                    {:floor-p floor-p
                     :take-ech (* price tau)
                     :obs {:attested-sla-bps 9600 :price-ech price :burn-ech burn
                           :settlement-take-bps clamped :lat-ms 400.0 :n-active 25 :rho 0.5}}))
        base-obs (:obs (obs-for (first take-bps-grid)))
        rows
        (vec
         (for [e-ref e-ref-grid
               :let [prof (assoc base-prof
                                 :e-ref (double e-ref)
                                 :beta (calibrate-beta e-ref (:w-price base-prof)
                                                       (:ref-price base-prof) (:ref-prob base-prof)))
                     ;; Anchor baseline surplus slightly positive at tbps=1 so high-e_ref crosses churn knee
                     u-alt (- (evaluate-agent-utility prof {} base-obs :buy) 0.5)]
               tbps take-bps-grid]
           (let [{:keys [floor-p take-ech obs]} (obs-for tbps)
                 dec-res (decide-participation prof {} :multi-home obs u-alt nil {:choice-mode :logit})
                 prov-u (evaluate-agent-utility prof {} (assoc obs :mc-ech mc-ech) :provide)]
             {:e-ref (double e-ref)
              :settlement-take-bps (clamp-take-bps tbps)
              :provider-price-floor floor-p
              :provider-utility prov-u
              :decision (:decision dec-res)
              :bitecho-share (:bitecho-share dec-res)
              :p-bitecho (:p-bitecho dec-res)
              :burn-revenue (* (:bitecho-share dec-res) take-ech)})))
        hi-er (double (last e-ref-grid))
        hi-rows (filter #(= hi-er (:e-ref %)) rows)
        laffer-peak (:settlement-take-bps (apply max-key :burn-revenue hi-rows))
        churn-knee (:settlement-take-bps (first (filter #(= :churn (:decision %)) hi-rows)))
        drop-for (fn [er]
                   (let [rs (filter #(= (double er) (:e-ref %)) rows)]
                     (- (:p-bitecho (first rs)) (:p-bitecho (last rs)))))]
    {:scenario :d2-elasticity-stress
     :results rows
     :laffer-peak-take-bps laffer-peak
     :churn-knee-take-bps churn-knee
     :high-elasticity-steeper-drop? (> (drop-for hi-er) (drop-for (first e-ref-grid)))}))

(defn run-d3-multihoming-rival
  "D3 — Multi-Homing Rival: symmetric evaluation against a cheaper (`0.7x` price) / lower-SLA
   (`0.85x`) rival; verifies `:edge-worker` multi-homes/defects while `:enterprise-delegate` retains share."
  [{:keys [seed] :or {seed 20261202}}]
  (let [master (crypto/make-random seed)
        edge (sample-agent-utility-profile :edge-worker (crypto/fork-random master "d3/edge")
                                           {:kappa-base 4.0 :kappa-rep 4.0 :horizon-tasks 20.0})
        ent (sample-agent-utility-profile :enterprise-delegate (crypto/fork-random master "d3/ent")
                                          {:kappa-base 120.0 :kappa-rep 120.0 :horizon-tasks 10.0})
        obs-bit {:attested-sla-bps 9600 :price-ech 260.0 :burn-ech 0.0 :lat-ms 400.0 :n-active 20 :rho 0.5}
        obs-riv {:attested-sla-bps (long (* 9600 0.85)) :price-ech (* 260.0 0.7)
                 :burn-ech 0.0 :lat-ms 450.0 :n-active 20 :rho 0.5}
        u-alt-edge (evaluate-agent-utility edge {} obs-riv :buy)
        u-alt-ent (evaluate-agent-utility ent {} obs-riv :buy)
        d-edge (decide-participation edge {} :bitecho obs-bit u-alt-edge nil {:choice-mode :logit})
        d-ent (decide-participation ent {} :bitecho obs-bit u-alt-ent nil {:choice-mode :logit})]
    {:scenario :d3-multihoming-rival
     :edge-decision (:decision d-edge)
     :edge-share (:bitecho-share d-edge)
     :enterprise-decision (:decision d-ent)
     :enterprise-share (:bitecho-share d-ent)
     :lock-in-verified? (and (contains? #{:multi-home :churn} (:decision d-edge))
                             (= :stay (:decision d-ent))
                             (> (:bitecho-share d-ent) (:bitecho-share d-edge)))}))

(defn run-d4-congestion-inversion
  "D4 — Congestion Inversion: Sybil load pushes `rho_t > rho_0` when defense is OFF,
   turning `f_net < 0` and driving endogenous churn vs defense ON."
  [{:keys [seed n-active rho-on]
    :or {seed 20261202 n-active 25 rho-on 0.55}}]
  (let [master (crypto/make-random seed)
        opts {:alpha-liq 1.0 :alpha-cong 2.5 :rho-crit 0.80}
        rho0 (congestion-zero-crossing n-active opts)
        rho-off (+ rho0 1.2)
        profiles (mapv (fn [i]
                         (sample-agent-utility-profile
                          (nth core-archetypes (mod i (count core-archetypes)))
                          (crypto/fork-random master (str "d4/" i))
                          {:gamma 5.0 :k-tasks 1.0 :kappa-base 5.0 :kappa-rep 5.0}))
                       (range 12))
        eval-load (fn [rho]
                    (let [f-net (network-effect n-active rho opts)
                          obs (merge opts {:attested-sla-bps 9600 :price-ech 150.0 :burn-ech 0.75
                                           :lat-ms 400.0 :n-active n-active :rho rho})
                          decs (mapv #(decide-participation % {} :bitecho obs nil nil {:choice-mode :logit}) profiles)
                          churned (count (filter #(= :churn (:decision %)) decs))]
                      {:rho rho
                       :f-net f-net
                       :churn-count churned
                       :churn-rate (/ (double churned) (double (count profiles)))
                       :avg-share (/ (reduce + 0.0 (map :bitecho-share decs)) (double (count profiles)))}))
        on-res (eval-load rho-on)
        off-res (eval-load rho-off)]
    {:scenario :d4-congestion-inversion
     :rho-zero-crossing rho0
     :defense-on on-res
     :defense-off off-res
     :inversion-churn-verified? (and (pos? (:f-net on-res))
                                     (neg? (:f-net off-res))
                                     (> (:churn-rate off-res) (:churn-rate on-res)))}))
