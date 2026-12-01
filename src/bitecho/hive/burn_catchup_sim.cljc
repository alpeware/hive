(ns bitecho.hive.burn-catchup-sim
  "Pure Sans-IO (`.cljc`) 6-Validator + Light-Node Burn-Receipt Catch-Up Simulator.

   Drives the REAL `bitecho.state-machine`, `bitecho.core.mesh`, and `bitecho.light-node.core`
   protocol code deterministically (zero wall-clock, zero I/O, zero mocking of consensus or
   quorum verification) to reproduce and verify the 2026-11-30 validator restart/wedge
   burn-receipt catch-up divergence (`Axiom seq 916`, `Nexus seq 416`):

     - 6 real Ed25519 validators (`:node1`, `:node2`, `:node3`, `:ns1`, `:ns2`, `:ns3`)
       running Streamlet BFT (`Q = 4/6`, `max-ancestor-sync-depth = 16`)
     - Staggered offline/restart/wedge gaps while an account burns ECH (`:signaling-burn`):
         1. `:ns1` offline across `11,000 ECH` of finalized burns
         2. `:ns3` offline across `1,200 ECH` of finalized burns
         3. `:ns2` offline across `500 ECH` of finalized burns
     - All 6 validators sign real `:chain-state-snapshot`s via
       `bitecho.core.mesh/build-validator-chain-state-snapshot`
     - Light node evaluates quorum via `bitecho.light-node.core/verify-chain-state-quorum`.

   Strictly adheres to `AGENTS.md` Rules 2 & 5 (Pure Sans-IO `.cljc`, zero silent failures)."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.config :as config]
            [bitecho.core.mesh :as core-mesh]
            [bitecho.crypto :as crypto]
            [bitecho.light-node.core :as light-node]
            [bitecho.state-machine :as sm]))

(def ^:const VALIDATOR-ROLES
  "Canonical 6 devnet validators matching `node1..3` + `ns1..3`."
  [:node1 :node2 :node3 :ns1 :ns2 :ns3])

(def ^:const NOV30-INITIAL-BALANCE
  "Initial Axiom balance before the 3 incident burn windows (49,131,150 + 11,000 + 1,200 + 500)."
  49143850)

(def ^:const NOV30-EXPECTED-FINAL-BALANCE
  "Authoritative post-burn balance on the 3/6 uninterrupted validators (`node1/2/3`)."
  49131150)

(defn init-cluster
  "Initializes a deterministic 6-validator Streamlet BFT cluster with real Ed25519 keys
   and a funded account (`account-pubkey`)."
  [{:keys [seed initial-balance max-ancestor-sync-depth]
    :or {seed "nov30-burn-catchup"
         initial-balance NOV30-INITIAL-BALANCE
         max-ancestor-sync-depth 16}}]
  (let [acct-kp (crypto/generate-keypair (str seed "-axiom-account"))
        acct-pk (basalt/bytes->hex (:public acct-kp))
        val-entries (mapv (fn [role]
                            (let [kp (crypto/generate-keypair (str seed "-" (name role)))
                                  pk (basalt/bytes->hex (:public kp))]
                              {:role role
                               :pubkey pk
                               :keypair kp
                               :identity {:pubkey-hex pk
                                          :privkey-bytes (:private kp)
                                          :keypair kp}}))
                          VALIDATOR-ROLES)
        sorted-pks (vec (sort (map :pubkey val-entries)))
        peer-views (mapv (fn [pk] {:pubkey pk}) sorted-pks)
        pk->role (into {} (map (juxt :pubkey :role)) val-entries)
        role->pk (into {} (map (juxt :role :pubkey)) val-entries)
        identities (into {} (map (juxt :role :identity)) val-entries)
        peers-map (into {} (map (fn [{:keys [pubkey keypair]}]
                                  [pubkey (:public keypair)]))
                        val-entries)
        base-cfg (-> (config/devnet-6-config)
                     (assoc :max-ancestor-sync-depth (long max-ancestor-sync-depth)
                            :validators sorted-pks
                            :peers-map peers-map
                            :genesis-ledger {acct-pk {:balance (long initial-balance)
                                                      :seq 9
                                                      :deps ["9ca351bb"]}}))
        nodes (into {}
                    (map (fn [{:keys [role pubkey keypair]}]
                           (let [st (-> (sm/init-state peer-views pubkey base-cfg)
                                        (assoc :subnet-id "devnet.bitecho.org"
                                               :validators sorted-pks
                                               :keypair keypair
                                               :node-private-key (:private keypair)))]
                             [role st])))
                    val-entries)]
    {:seed seed
     :account-pubkey acct-pk
     :validators sorted-pks
     :pk->role pk->role
     :role->pk role->pk
     :identities identities
     :nodes nodes
     :online (set VALIDATOR-ROLES)
     :burn-seq 0
     :delivered-msgs 0
     :dropped-offline-msgs 0}))

(defn- drain-commands
  "Deterministically routes all emitted validator commands to currently `:online` targets
   using `bitecho.core.mesh/command->network-event` and `extract-command-target-hexes`.
   Messages addressed to offline validators are dropped and counted (Rule 5)."
  [sim initial-queue]
  (loop [s sim
         q (into #?(:clj clojure.lang.PersistentQueue/EMPTY :cljs #queue []) initial-queue)
         steps 0]
    (if (or (empty? q) (>= steps 50000))
      s
      (let [{:keys [from-pk cmd]} (peek q)
            q-rest (pop q)
            targets (core-mesh/extract-command-target-hexes cmd)
            net-ev (core-mesh/command->network-event cmd from-pk)
            [s' next-items]
            (reduce
             (fn [[acc-s acc-items] target-pk]
               (let [target-role (get (:pk->role acc-s) target-pk)]
                 (cond
                   (nil? target-role)
                   [acc-s acc-items]

                   (not (contains? (:online acc-s) target-role))
                   [(update acc-s :dropped-offline-msgs inc) acc-items]

                   :else
                   (let [st (get-in acc-s [:nodes target-role])
                         res (sm/handle-event st net-ev)
                         new-cmds (mapv (fn [c] {:from-pk target-pk :cmd c}) (:commands res))]
                     [(-> acc-s
                          (assoc-in [:nodes target-role] (:state res))
                          (update :delivered-msgs inc))
                      (into acc-items new-cmds)]))))
             [s []]
             targets)]
        (recur s' (into q-rest next-items) (inc steps))))))

(defn tick-epoch
  "Advances all currently online validators by 1 Streamlet epoch tick and drains all
   resulting network messages deterministically."
  [sim]
  (let [[sim' init-q]
        (reduce
         (fn [[acc-s acc-q] role]
           (if-not (contains? (:online acc-s) role)
             [acc-s acc-q]
             (let [pk (get-in acc-s [:role->pk role])
                   st (get-in acc-s [:nodes role])
                   res (sm/handle-event st {:type :tick})
                   cmds (mapv (fn [c] {:from-pk pk :cmd c}) (:commands res))]
               [(assoc-in acc-s [:nodes role] (:state res))
                (into acc-q cmds)])))
         [sim []]
         VALIDATOR-ROLES)]
    (drain-commands sim' init-q)))

(defn advance-epochs
  "Runs `n` sequential epoch ticks."
  [sim n]
  (nth (iterate tick-epoch sim) (max 0 (long n))))

(defn submit-burn
  "Submits a real `:signaling-burn` event of `amount` ECH for `:account-pubkey` into
   an online validator (`entry-role`, defaulting to `:node1`) and drains receipt gossip."
  ([sim amount]
   (submit-burn sim amount :node1))
  ([sim amount entry-role]
   (let [bseq (inc (long (:burn-seq sim)))
         acct-pk (:account-pubkey sim)
         pk (get-in sim [:role->pk entry-role])
         st (get-in sim [:nodes entry-role])
         rid (str "sim-burn-" bseq "-" amount)
         res (sm/handle-event st {:type :signaling-burn
                                  :sender acct-pk
                                  :burn-amount (long amount)
                                  :receipt-id rid})
         cmds (mapv (fn [c] {:from-pk pk :cmd c}) (:commands res))
         sim' (-> sim
                  (assoc :burn-seq bseq)
                  (assoc-in [:nodes entry-role] (:state res)))]
     (drain-commands sim' cmds))))

(defn take-offline
  "Takes validator `role` offline (simulating restart or event-loop wedge)."
  [sim role]
  (update sim :online disj role))

(defn bring-online
  "Brings validator `role` back online (preserving its persisted pre-downtime state)."
  [sim role]
  (update sim :online conj role))

(defn account-balances
  "Returns a map `{role balance}` for `:account-pubkey` across all 6 validators."
  [sim]
  (let [acct-pk (:account-pubkey sim)]
    (into {}
          (map (fn [role]
                 [role (long (or (get-in sim [:nodes role :ledger acct-pk :balance]) 0))]))
          VALIDATOR-ROLES)))

(defn finalized-epochs
  "Returns a map `{role last-executed-finalized-epoch}` across all 6 validators."
  [sim]
  (into {}
        (map (fn [role]
               [role (long (or (get-in sim [:nodes role :last-executed-finalized-epoch]) 0))]))
        VALIDATOR-ROLES))

(defn gap-jump-counts
  "Returns a map `{role :finalized-ancestor-gap-recovered}` diagnostic counts."
  [sim]
  (into {}
        (map (fn [role]
               [role (long (or (get-in sim [:nodes role :diagnostics :finalized-ancestor-gap-recovered]) 0))]))
        VALIDATOR-ROLES))

(defn query-light-node-quorum
  "Signs real Ed25519 `:chain-state-snapshot`s from all 6 validators and evaluates
   light-node quorum agreement via `bitecho.light-node.core/verify-chain-state-quorum`."
  [sim nonce]
  (let [acct-pk (:account-pubkey sim)
        snaps (mapv (fn [role]
                      (core-mesh/build-validator-chain-state-snapshot
                       (get-in sim [:nodes role])
                       (get-in sim [:identities role])
                       acct-pk
                       nonce))
                    VALIDATOR-ROLES)]
    {:snapshots snaps
     :quorum (light-node/verify-chain-state-quorum
              snaps
              {:expected-pubkey acct-pk
               :expected-nonce nonce
               :trusted-validators (:validators sim)
               :quorum-size 4})}))

(defn run-downtime-burn-window
  "Takes `role` offline, submits `burn-amounts` (1 per epoch) + waits `post-burn-gap-epochs`
   additional offline epochs so those finalized blocks fall beyond `:max-ancestor-sync-depth`,
   brings `role` back online, and runs `settle-epochs` so the returning validator catches up
   to the cluster's finalized epoch."
  [sim {:keys [role burn-amounts gap-epochs post-burn-gap-epochs settle-epochs]
        :or {settle-epochs 8}}]
  (let [sim-down (take-offline sim role)
        sim-burned (reduce (fn [s amt]
                             (-> s
                                 (submit-burn amt :node1)
                                 tick-epoch))
                           sim-down
                           burn-amounts)
        pad (if (some? post-burn-gap-epochs)
              (max 0 (long post-burn-gap-epochs))
              (max 0 (- (long (or gap-epochs 20)) (count burn-amounts))))
        sim-padded (advance-epochs sim-burned pad)
        sim-up (bring-online sim-padded role)]
    (advance-epochs sim-up settle-epochs)))

(defn run-nov30-axiom-stall-scenario
  "Reproduces the exact 2026-11-30 Axiom `validator-state-disagreement` incident
   (`Nexus seq 416`, `Axiom seq 916`) using real `bitecho` validator & light-node code:
     - Warmup: all 6 validators finalize cleanly (6/6 quorum)
     - Incident 1: `:ns1` offline >16 epochs after Axiom burns 11,000 ECH
     - Incident 2: `:ns3` offline >16 epochs after Axiom burns 1,200 ECH
     - Pre-ns2-wedge checkpoint: 4/6 quorum (`node1/2/3 + ns2`) STILL agrees
     - Incident 3: `:ns2` offline >16 epochs after Axiom burns 500 ECH
     - Post-ns2-wedge checkpoint: 3/6 vs 1/6 vs 1/6 vs 1/6 -> `validator-state-disagreement`."
  ([]
   (run-nov30-axiom-stall-scenario {}))
  ([opts]
   (let [sim0 (-> (init-cluster opts)
                  (advance-epochs 8))
         warmup-q (:quorum (query-light-node-quorum sim0 "warmup"))
         ;; Incident 1: ns1 misses 11,000 ECH (11 x 1,000 ECH)
         sim1 (run-downtime-burn-window sim0 {:role :ns1
                                              :burn-amounts (repeat 11 1000)
                                              :post-burn-gap-epochs 22
                                              :settle-epochs 10})
         ;; Incident 2: ns3 misses 1,200 ECH (2 x 600 ECH)
         sim2 (run-downtime-burn-window sim1 {:role :ns3
                                              :burn-amounts [600 600]
                                              :post-burn-gap-epochs 22
                                              :settle-epochs 10})
         pre-ns2-q (:quorum (query-light-node-quorum sim2 "pre-ns2-wedge"))
         ;; Incident 3: ns2 misses 500 ECH (1 DM burn)
         sim3 (run-downtime-burn-window sim2 {:role :ns2
                                              :burn-amounts [500]
                                              :post-burn-gap-epochs 22
                                              :settle-epochs 10})
         post-ns2-q (:quorum (query-light-node-quorum sim3 "post-ns2-wedge"))]
     {:sim sim3
      :warmup-quorum warmup-q
      :pre-ns2-quorum pre-ns2-q
      :post-ns2-quorum post-ns2-q
      :balances (account-balances sim3)
      :finalized-epochs (finalized-epochs sim3)
      :gap-jump-counts (gap-jump-counts sim3)})))
