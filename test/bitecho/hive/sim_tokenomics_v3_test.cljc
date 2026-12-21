(ns bitecho.hive.sim-tokenomics-v3-test
  (:require [bitecho.hive.sim.tokenomics-v3 :as tok]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest prop-hard-cap-and-supply-conservation
  (testing "Hard cap (42B ECH), 55% emission pool cap, and exact supply conservation hold for all generated workloads"
    (let [gen-cfg (gen/hash-map
                   :seed (gen/choose 1 10000)
                   :users (gen/elements [100 1000 10000 100000])
                   :days (gen/choose 1 730)
                   :emission-mode (gen/elements [:linear-55 :burn-matched :burn-matched-decay])
                   :alpha-bps (gen/choose 0 9500)
                   :ack-policy (gen/elements [:receiver-all :mesh-only-sender :none])
                   :mesh-ratio-bps (gen/choose 100 2000)
                   :burn-floor-bps (gen/choose 2500 5000)
                   :wash-fraction-bps (gen/elements [0 1000 5000])
                   :faucet-source (gen/elements [:bootstrap-custody :additive-mint])
                   :faucet-daily-cap-ech (gen/choose 0 500000)
                   :faucet-sunset-day (gen/choose 30 365))
          res (tc/quick-check
               60
               (prop/for-all [cfg gen-cfg]
                             (let [traj (tok/simulate-trajectory (merge tok/default-config cfg))
                                   final-st (:final traj)
                                   faucet-mint (if (= :additive-mint (:faucet-source cfg))
                                                 (:cumulative-faucet-ech final-st)
                                                 0)]
                               (and (<= (:supply-ech final-st) tok/hard-cap-ech)
                                    (<= (:total-minted-ech final-st) tok/hard-cap-ech)
                                    (>= (:supply-ech final-st) 0)
                                    (<= (:cumulative-emitted-ech final-st) tok/remaining-emission-pool-ech)
                                    (= (:supply-ech final-st)
                                       (max 0
                                            (+ tok/genesis-supply-ech
                                               (:cumulative-emitted-ech final-st)
                                               faucet-mint
                                               (- (:cumulative-burned-ech final-st)))))))))]
      (is (:pass? res) (pr-str res)))))

(deftest prop-colluding-validator-washer-strictly-lossy
  (testing "Under burn-floor >= 25% and alpha < 1.0, wash trading is strictly net-negative even at 100% validator stake"
    (let [res (tc/quick-check
               100
               (prop/for-all [wash-vol (gen/choose 1000 10000000)
                              burn-bps (gen/choose 2500 9000)
                              alpha-bps (gen/choose 0 9500)
                              stake-bps (gen/choose 0 10000)]
                             (let [pnl (tok/evaluate-wash-attack
                                        {:wash-volume-ech wash-vol
                                         :burn-floor-bps burn-bps
                                         :alpha-bps alpha-bps
                                         :validator-stake-bps stake-bps
                                         :emission-mode :burn-matched})]
                               (and (< (:washer-net-pnl-ech pnl) 0)
                                    (pos? (:wash-burn-ech pnl))
                                    (:net-negative? pnl)))))]
      (is (:pass? res) (pr-str res))))
  (testing "Boundary proof: alpha >= 10000 (1.0) with 100% validator stake breaks anti-gaming (non-negative PnL)"
    (let [pnl (tok/evaluate-wash-attack
               {:wash-volume-ech 1000000
                :burn-floor-bps 2500
                :alpha-bps 10000
                :validator-stake-bps 10000
                :emission-mode :burn-matched})]
      (is (not (:net-negative? pnl)))
      (is (>= (:washer-net-pnl-ech pnl) 0)))))

(deftest prop-datalog-scan-cost-monotonic-and-floored
  (testing "Mode B datalog scan pricing obeys floor and is monotonically non-decreasing in fuel"
    (let [res (tc/quick-check
               100
               (prop/for-all [floor-ech (gen/choose 10 500)
                              base-ech (gen/choose 0 200)
                              k-per-1k (gen/choose 1 100)
                              fuel-a (gen/choose 0 100000)
                              fuel-b (gen/choose 0 100000)]
                             (let [[lo hi] (if (<= fuel-a fuel-b) [fuel-a fuel-b] [fuel-b fuel-a])
                                   p-lo (tok/datalog-scan-price-ech floor-ech base-ech k-per-1k lo)
                                   p-hi (tok/datalog-scan-price-ech floor-ech base-ech k-per-1k hi)]
                               (and (>= p-lo floor-ech)
                                    (>= p-hi p-lo)))))]
      (is (:pass? res) (pr-str res)))))

(deftest prop-operator-gini-bounds
  (testing "Operator Gini is always in [0.0, 1.0] and 0.0 for uniform earnings"
    (let [res (tc/quick-check
               80
               (prop/for-all [earnings (gen/not-empty (gen/vector (gen/choose 0 1000000) 1 50))]
                             (let [g (tok/gini-coefficient earnings)]
                               (and (>= g 0.0) (<= g 1.0)))))]
      (is (:pass? res) (pr-str res)))
    (is (< (Math/abs (- 0.0 (tok/gini-coefficient [100 100 100 100 100]))) 1e-9))))

(deftest prop-sub-units-js-safe-integer-bound
  (testing "BIP-058 Draft 2 §2: 10^5 sub-units/ECH keeps 42B hard cap strictly <= JS MAX_SAFE_INTEGER (9.007e15)"
    (is (= 100000 tok/sub-units-per-ech))
    (is (= 4200000000000000 tok/hard-cap-sub-units))
    (is (<= tok/hard-cap-sub-units tok/js-max-safe-integer))
    (let [res (tc/quick-check
               100
               (prop/for-all [ech (gen/choose 0 tok/hard-cap-ech)]
                             (let [su (tok/ech->sub-units ech)]
                               (and (>= su 0)
                                    (<= su tok/js-max-safe-integer)
                                    (= ech (tok/sub-units->ech-floor su))))))]
      (is (:pass? res) (pr-str res)))))

(deftest prop-20-5-split-colluding-validator-still-strictly-lossy
  (testing "BIP-058 Draft 2 §6: 20% burn / 5% validator / 75% operator split remains strictly net-negative for s=100% colluding validator+washer whenever burn-part > 0 and alpha < 1.0"
    (let [res (tc/quick-check
               100
               (prop/for-all [wash-vol (gen/choose 10000 10000000)
                              alpha-bps (gen/choose 0 9500)
                              stake-bps (gen/choose 0 10000)
                              val-fee-bps (gen/elements [0 500 1000])]
                             (let [burn-bps (- 2500 val-fee-bps)
                                   pnl (tok/evaluate-wash-attack
                                        {:wash-volume-ech wash-vol
                                         :burn-floor-bps burn-bps
                                         :validator-fee-share-bps val-fee-bps
                                         :alpha-bps alpha-bps
                                         :validator-stake-bps stake-bps
                                         :emission-mode :burn-matched})]
                               (and (< (:washer-net-pnl-ech pnl) 0)
                                    (pos? (:wash-burn-ech pnl))
                                    (:net-negative? pnl)))))]
      (is (:pass? res) (pr-str res)))))

(deftest prop-eip1559-fee-controller-prevents-starvation
  (testing "BIP-058 Draft 2 §3: EIP-1559 trailing-burn nominal base-fee controller stays bounded and prevents 100k-user deflationary starvation"
    (let [res (tc/quick-check
               80
               (prop/for-all [scale-bps (gen/choose 100 50000)
                              trailing-burn (gen/choose 0 500000000)
                              target-burn (gen/choose 1000 50000000)]
                             (let [next-scale (tok/adjust-fee-scale-bps scale-bps trailing-burn target-burn)]
                               (and (>= next-scale tok/min-fee-scale-bps)
                                    (<= next-scale tok/max-fee-scale-bps)
                                    (if (> trailing-burn target-burn)
                                      (<= next-scale scale-bps)
                                      (>= next-scale scale-bps))))))]
      (is (:pass? res) (pr-str res)))
    ;; Concrete 100k-user 1-year trajectory with EIP-1559 controller does NOT starve!
    (let [traj-ctrl (tok/simulate-trajectory
                     (assoc tok/default-config
                            :users 100000
                            :days 365
                            :fee-controller :eip1559-supply-target))
          final-st (:final traj-ctrl)]
      (is (pos? (:supply-ech final-st)))
      (is (false? (:deflationary-starvation-warning? final-st))
          (str "Expected EIP-1559 controller to prevent 100k-user starvation: " (pr-str final-st))))))

(deftest prop-burn-and-recycle-floor-curve-invariants
  (testing "BIP-058 Draft 3: Smooth integer k(S_circ) floor curve is bounded, monotonic non-increasing in supply, and guarantees circulating supply stays in [floor, hard-cap]"
    (let [res (tc/quick-check
               100
               (prop/for-all [s-a (gen/choose 0 tok/hard-cap-ech)
                              s-b (gen/choose 0 tok/hard-cap-ech)]
                             (let [[lo hi] (if (<= s-a s-b) [s-a s-b] [s-b s-a])
                                   k-lo (tok/recycle-floor-alpha-bps lo {})
                                   k-hi (tok/recycle-floor-alpha-bps hi {})]
                               (and (>= k-lo 5000) (<= k-lo 10000)
                                    (>= k-hi 5000) (<= k-hi 10000)
                                    (>= k-lo k-hi)))))]
      (is (:pass? res) (pr-str res)))
    ;; 100k-user 5-year trajectory under :burn-and-recycle compresses gracefully to ~3B floor
    ;; and NEVER starves to 0 or breaches 42B hard cap!
    (let [traj (tok/simulate-trajectory
                (assoc tok/default-config
                       :users 100000
                       :days (* 5 365)
                       :emission-mode :burn-and-recycle
                       :recycle-floor-ech 3000000000
                       :recycle-glide-band-ech 3000000000
                       :alpha-bps 5000
                       :recycle-max-alpha-bps 10000))
          f (:final traj)]
      (is (>= (:supply-ech f) 2800000000) (str "Expected supply to stabilize near 3B floor: " (pr-str f)))
      (is (<= (:supply-ech f) tok/hard-cap-ech))
      (is (= 10000 (:final-effective-alpha-bps f)) "Expected k(S_circ) to glide to 1.000 BME at floor"))))

(deftest prop-active-duty-stake-saturation-keeps-bme-floor-anti-gaming
  (testing "BIP-058 Draft 3 Guardrail #3: Even at k=1.000 (BME supply floor), per-validator stake saturation s <= 33% keeps wash attacks strictly net-negative"
    (let [res (tc/quick-check
               100
               (prop/for-all [wash-vol (gen/choose 10000 10000000)
                              stake-bps (gen/choose 0 3300)
                              val-fee-bps (gen/elements [0 500])]
                             (let [burn-bps (- 2500 val-fee-bps)
                                   pnl (tok/evaluate-wash-attack
                                        {:wash-volume-ech wash-vol
                                         :burn-floor-bps burn-bps
                                         :validator-fee-share-bps val-fee-bps
                                         :alpha-bps 10000
                                         :validator-stake-bps stake-bps
                                         :emission-mode :burn-and-recycle})]
                               (and (< (:washer-net-pnl-ech pnl) 0)
                                    (:net-negative? pnl)))))]
      (is (:pass? res) (pr-str res)))))

(deftest deterministic-sweep-and-bip058-gates-test
  (testing "BIP-058 seeded sweep is bit-reproducible and evaluates equilibrium + anti-gaming + Draft 2/3 gates"
    (let [r1 (tok/run-bip058-sweep {:seed 58})
          r2 (tok/run-bip058-sweep {:seed 58})]
      (is (= r1 r2))
      (is (= 12 (count (:matrix r1))))
      (is (every? :wash-net-negative? (:matrix r1)))
      (is (= 3 (count (:alpha-sweep r1))))
      (is (= 2 (count (:split-comparison r1))))
      (is (every? :wash-net-negative? (:split-comparison r1)))
      (is (false? (get-in r1 [:trajectory-1y-100k-eip1559 :final :deflationary-starvation-warning?])))
      (is (>= (get-in r1 [:trajectory-5y-100k-burn-and-recycle :final :supply-ech]) 2800000000))
      (is (some? (:precision-cliff-table r1)))
      (is (some? (:faucet-1m-exhaustion r1)))
      ;; Burn-matched (alpha=0.80) + chunk/scan pricing achieves equilibrium at <= 10k users
      ;; even with ack-policy :mesh-only-sender and 1% mesh collapse!
      (let [p2p-1pct-10k (tok/simulate-day
                          (assoc tok/default-config
                                 :users 10000
                                 :ack-policy :mesh-only-sender
                                 :mesh-ratio-bps 100
                                 :emission-mode :burn-matched
                                 :alpha-bps 8000))]
        (is (>= (:net-burn-minus-issuance-ech p2p-1pct-10k) 0)
            (str "Expected equilibrium at 10k users under 1% mesh + burn-matched: " (pr-str p2p-1pct-10k)))))))
