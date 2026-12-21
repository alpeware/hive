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

(deftest deterministic-sweep-and-bip058-gates-test
  (testing "BIP-058 seeded sweep is bit-reproducible and evaluates equilibrium + anti-gaming gates"
    (let [r1 (tok/run-bip058-sweep {:seed 58})
          r2 (tok/run-bip058-sweep {:seed 58})]
      (is (= r1 r2))
      (is (= 12 (count (:matrix r1))))
      (is (every? :wash-net-negative? (:matrix r1)))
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
