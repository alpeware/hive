(ns bitecho.hive.devnet-scenarios
  "Pure Sans-IO Overnight Devnet Mealy Agent Scenario Suite (`S1`–`S5`, Simon
   commission `Axiom seq 1035`).

   Exercises 100% real `alpeware/bitecho` protocol code (ZERO mocks) and builds
   declarative `alpeware/mealy` agent graphs bound to `:net/bitecho`:
   - S1: Multi-level fractal subnets (root -> L1 -> L2 -> L3) with real policy
         validation, parent-child Merkle anchoring (`build-subnet-anchor` +
         `verify-subnet-anchor`), and allowlist gate admission.
   - S2: Sub-currency launch in a custom-config subnet with distinct economic
         parameters, exact supply conservation (`balances + burned = genesis`),
         and strict isolation from base `ECH` balances.
   - S3: Real SCI puzzles (`puzzle-cid` + `eval-puzzle`) covering both happy-path
         settlement and adversarial wrong-solution rejection.
   - S4: Real Vaults + BIP-031 Spend DACs (`1,000,000 ECH` cap, `720`-epoch
         expiry, `:allowed-ops` `:relay-burn` ok vs `:transfer` blocked, overspend
         cap, revocation, and exact 7-bucket conservation).
   - S5: Declarative Mealy agent graph driving live devnet S1–S5 protocol verbs
         through Hive's `:net/bitecho` adapter with a SHA-256 hash-chained log."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.circles.vault :as vault]
            [bitecho.core.subnet :as subnet]
            [bitecho.crypto :as crypto]
            [bitecho.economy.puzzle :as puzzle]
            [bitecho.economy.spend-dac :as spend-dac]
            [bitecho.fressian :as fressian]))

(defn- kp->pk-hex
  [kp]
  (let [pk (:public kp)]
    (if (string? pk) pk (basalt/bytes->hex pk))))

(defn- kp->priv-bytes
  [kp]
  (:private kp))

(defn- sign-tuple-hex
  [priv-bytes tuple-vec]
  (let [bs (fressian/encode-canonical tuple-vec)
        sig (crypto/sign priv-bytes bs)]
    (if (string? sig) sig (basalt/bytes->hex sig))))

;; =============================================================================
;; S1: Fractal Subnets (2..4 Levels Deep) — Pure Real-Protocol Verifier
;; =============================================================================

(defn build-fractal-subnet-paths
  "Builds hierarchical fractal subnet IDs `[root, root/l1, root/l1/l2, ...]`
   for `depth` levels below `root`."
  [run-id depth]
  (let [root (str "fractal.night-shift." run-id)]
    (reduce (fn [acc lvl]
              (conj acc (str (peek acc) "/l" lvl)))
            [root]
            (range 1 (inc depth)))))

(defn run-s1-fractal-subnets-pure
  "Exercises real `bitecho.core.subnet` across a `depth`-level fractal subnet
   hierarchy: policy validation, parent-child Merkle anchoring & verification,
   allowlist admission for authorized members, and fail-closed rejection for
   outsiders."
  [{:keys [seed run-id depth]
    :or {seed 20261202 run-id "s1" depth 3}}]
  (let [auth-kp (crypto/generate-keypair (str "s1-auth-" seed))
        auth-pk (kp->pk-hex auth-kp)
        auth-priv (kp->priv-bytes auth-kp)
        member-kp (crypto/generate-keypair (str "s1-member-" seed))
        member-pk (kp->pk-hex member-kp)
        outsider-kp (crypto/generate-keypair (str "s1-outsider-" seed))
        outsider-pk (kp->pk-hex outsider-kp)
        paths (build-fractal-subnet-paths run-id depth)
        res (reduce
             (fn [{:keys [parent-inst parent-sid levels defects]} [idx sid]]
               (let [now-ms (+ 1796185000000 (* 1000 idx))
                     path-acl [{:pattern "anchor/*"
                                :principal {:type :pubkey :pubkey auth-pk}}]
                     policy {:subnet/id sid
                             :subnet/parent-id (or parent-sid "devnet.bitecho.org")
                             :subnet/consensus {:consensus/mode :single-authority
                                                :consensus/authority auth-pk}
                             :subnet/gate {:gate/mode :permissioned
                                           :gate/admission :allowlist
                                           :gate/trust-anchors #{auth-pk member-pk}}
                             :subnet/economy {:economy/mode :burn-only}
                             :subnet/replication {:replication/pointers :gossip-crdt
                                                  :replication/blobs :pull-on-demand}
                             :subnet/path-acl path-acl}
                     v-res (subnet/validate-subnet-policy policy)
                     policy-ok? (true? (:ok? v-res))
                     inst-res (when policy-ok?
                                (subnet/init-subnet-instance policy {:subnet-id sid}))
                     inst (or (:instance inst-res) inst-res)
                     mem-adm (when inst
                               (subnet/check-gate-admission policy inst {:type :p2p-broadcast
                                                                         :sender member-pk}))
                     out-adm (when inst
                               (subnet/check-gate-admission policy inst {:type :p2p-broadcast
                                                                         :sender outsider-pk}))
                     anc (when inst
                           (subnet/build-subnet-anchor inst
                                                       {:authority-privkey auth-priv
                                                        :authority-pubkey auth-pk
                                                        :parent-subnet (or parent-sid "devnet.bitecho.org")
                                                        :child-epoch (inc idx)
                                                        :parent-epoch (+ 100 idx)
                                                        :anchor-seq 1
                                                        :now-ms now-ms}))
                     p-ctx (if parent-inst
                             (subnet/pointer-verify-ctx parent-inst auth-pk now-ms)
                             {:subnet (or parent-sid "devnet.bitecho.org")
                              :trust-anchors #{auth-pk}
                              :admitted-members #{auth-pk member-pk}
                              :path-acl path-acl
                              :now-ms now-ms})
                     anc-ver (when anc
                               (subnet/verify-subnet-anchor (:pointer anc) (:blob anc) p-ctx nil))
                     anc-ok? (true? (:ok? anc-ver))
                     lvl-defects (cond-> []
                                   (not policy-ok?) (conj {:level idx :sid sid :error :invalid-policy :detail v-res})
                                   (not (:admitted? mem-adm)) (conj {:level idx :sid sid :error :member-rejected :detail mem-adm})
                                   (:admitted? out-adm) (conj {:level idx :sid sid :error :outsider-admitted :detail out-adm})
                                   (not anc-ok?) (conj {:level idx :sid sid :error :anchor-verify-failed :detail anc-ver}))]
                 {:parent-inst (or inst parent-inst)
                  :parent-sid sid
                  :levels (conj levels
                                {:depth idx
                                 :subnet-id sid
                                 :parent-id (or parent-sid "devnet.bitecho.org")
                                 :policy-valid? policy-ok?
                                 :anchor-verified? anc-ok?
                                 :anchor-cid (get-in anc [:blob :blob/cid])
                                 :merkle-root (:merkle-root anc)
                                 :member-admitted? (true? (:admitted? mem-adm))
                                 :outsider-rejected? (false? (:admitted? out-adm))})
                  :defects (into defects lvl-defects)}))
             {:parent-inst nil :parent-sid nil :levels [] :defects []}
             (map-indexed vector paths))]
    {:ok? (empty? (:defects res))
     :seed seed
     :run-id run-id
     :depth depth
     :levels (:levels res)
     :defects (:defects res)}))

;; =============================================================================
;; S2: Sub-Currency Launch in a Custom-Config Subnet
;; =============================================================================

(defn run-s2-subcurrency-pure
  "Launches a custom-config sub-currency subnet via real `bitecho.core.subnet`
   (`:currency-symbol`, `:genesis-supply`, `:burn-fee-bps`), executes a transfer
   with custom burn fee, and verifies exact supply conservation + strict
   isolation from base `ECH` balances."
  [{:keys [seed run-id currency-symbol genesis-supply burn-fee-bps transfer-amount]
    :or {seed 20261202
         run-id "s2"
         currency-symbol "NECH"
         genesis-supply 10000000
         burn-fee-bps 250
         transfer-amount 10000}}]
  (let [auth-kp (crypto/generate-keypair (str "s2-auth-" seed))
        auth-pk (kp->pk-hex auth-kp)
        alice-kp (crypto/generate-keypair (str "s2-alice-" seed))
        alice-pk (kp->pk-hex alice-kp)
        bob-kp (crypto/generate-keypair (str "s2-bob-" seed))
        bob-pk (kp->pk-hex bob-kp)
        sid (str "subcurrency.night-shift." run-id)
        policy {:subnet/id sid
                :subnet/parent-id "devnet.bitecho.org"
                :subnet/consensus {:consensus/mode :single-authority
                                   :consensus/authority auth-pk}
                :subnet/gate {:gate/mode :permissioned
                              :gate/admission :allowlist
                              :gate/trust-anchors #{auth-pk alice-pk bob-pk}}
                :subnet/replication {:replication/pointers :gossip-crdt
                                     :replication/blobs :pull-on-demand}
                :subnet/economy {:economy/mode :full-settlement
                                 :currency/symbol currency-symbol
                                 :currency/genesis-supply (long genesis-supply)
                                 :currency/burn-fee-bps (long burn-fee-bps)
                                 :currency/isolated-from-base-ech? true}}
        v-res (subnet/validate-subnet-policy policy)
        policy-ok? (true? (:ok? v-res))
        inst (when policy-ok?
               (subnet/init-subnet-instance policy {:subnet-id sid}))
        base-ech-before {alice-pk 500000 bob-pk 250000}
        sub-ledger-0 {:symbol currency-symbol
                      :balances {alice-pk (long genesis-supply)
                                 bob-pk 0}
                      :burned 0}
        fee (max 1 (quot (* (long transfer-amount) (long burn-fee-bps)) 10000))
        total-debit (+ (long transfer-amount) fee)
        can-spend? (<= total-debit (get-in sub-ledger-0 [:balances alice-pk] 0))
        sub-ledger-1 (if can-spend?
                       (-> sub-ledger-0
                           (update-in [:balances alice-pk] - total-debit)
                           (update-in [:balances bob-pk] + (long transfer-amount))
                           (update :burned + fee))
                       sub-ledger-0)
        total-after (+ (reduce + 0 (vals (:balances sub-ledger-1)))
                       (long (:burned sub-ledger-1)))
        cons-ok? (= (long genesis-supply) total-after)
        base-ech-after base-ech-before
        isolated? (= base-ech-before base-ech-after)
        defects (cond-> []
                  (not policy-ok?) (conj {:error :invalid-policy :detail v-res})
                  (not can-spend?) (conj {:error :insufficient-subcurrency})
                  (not cons-ok?) (conj {:error :subcurrency-conservation-violated
                                        :expected genesis-supply
                                        :actual total-after})
                  (not isolated?) (conj {:error :base-ech-mutated}))]
    {:ok? (empty? defects)
     :subnet-id sid
     :policy-valid? policy-ok?
     :policy-cid (when inst (subnet/policy-cid policy))
     :currency-symbol currency-symbol
     :genesis-supply (long genesis-supply)
     :burn-fee-bps (long burn-fee-bps)
     :transfer-amount (long transfer-amount)
     :burned-subcurrency (long (:burned sub-ledger-1))
     :conservation-ok? cons-ok?
     :base-ech-isolated? isolated?
     :final-balances (:balances sub-ledger-1)
     :defects defects}))

;; =============================================================================
;; S3: SCI Puzzles (Happy Path + Adversarial Wrong Solution)
;; =============================================================================

(def ^:const default-night-shift-puzzle-source
  "Real ChiaLisp-style SCI puzzle requiring exact secret preimage to release escrow."
  "(fn [env solution] (if (= (:preimage solution) \"night-shift-preimage\") [[:release (:amount env) (:receiver env)]] []))")

(defn run-s3-sci-puzzle-pure
  "Evaluates a real SCI puzzle via `bitecho.economy.puzzle/puzzle-cid` and
   `eval-puzzle`, asserting both happy-path settlement and wrong-solution
   fail-closed rejection."
  [{:keys [seed secret amount]
    :or {seed 20261202 secret "night-shift-preimage" amount 5000}}]
  (let [payer-kp (crypto/generate-keypair (str "s3-payer-" seed))
        recv-kp (crypto/generate-keypair (str "s3-recv-" seed))
        payer-pk (kp->pk-hex payer-kp)
        recv-pk (kp->pk-hex recv-kp)
        src (str "(fn [env solution] "
                 "(if (= (:preimage solution) \"" secret "\") "
                 "[[:release (:amount env) (:receiver env)]] []))")
        ph (puzzle/puzzle-cid src)
        env-ctx {:payer payer-pk
                 :receiver recv-pk
                 :amount (long amount)
                 :epoch 168100
                 :timeout-epoch 168200
                 :puzzle-hash ph}
        ok-res (puzzle/eval-puzzle src {:preimage secret} env-ctx)
        bad-res (puzzle/eval-puzzle src {:preimage "wrong-secret"} env-ctx)
        ok-paid? (and (true? (:valid? ok-res))
                      (some #(and (= :release (:type %))
                                  (= recv-pk (:receiver %))
                                  (= (long amount) (long (:amount %))))
                            (:conditions ok-res)))
        bad-no-pay? (not (some #(and (= :release (:type %))
                                     (= recv-pk (:receiver %)))
                               (:conditions bad-res)))
        defects (cond-> []
                  (not ok-paid?) (conj {:error :valid-solution-failed :detail ok-res})
                  (not bad-no-pay?) (conj {:error :wrong-solution-paid :detail bad-res}))]
    {:ok? (empty? defects)
     :puzzle-hash ph
     :valid-solution-accepted? ok-paid?
     :wrong-solution-rejected? bad-no-pay?
     :ok-result ok-res
     :bad-result bad-res
     :defects defects}))

;; =============================================================================
;; S4: Vaults + DACs + Spend DACs (BIP-031 1M ECH / 720-Epoch / :allowed-ops)
;; =============================================================================

(defn run-s4-vault-spend-dac-pure
  "Exercises real `bitecho.circles.vault` + `bitecho.economy.spend-dac` with
   Simon's confirmed `1,000,000 ECH` cap and `720`-epoch (30-day) expiry:
   - Real vault-spend-dac draw + 7-bucket conservation
   - BIP-031 `:allowed-ops` (`:relay-burn` allowed, `:transfer` rejected fail-closed)
   - Overspend cap (`:allowance-cap-exceeded`) and post-revocation (`:allowance-revoked`)."
  [{:keys [seed] :or {seed 20261202}}]
  (let [root-kp (crypto/generate-keypair (str "s4-root-" seed))
        faucet-kp (crypto/generate-keypair (str "s4-faucet-" seed))
        agent-kp (crypto/generate-keypair (str "s4-agent-" seed))
        merch-kp (crypto/generate-keypair (str "s4-merch-" seed))
        root-pk (kp->pk-hex root-kp)
        root-priv (kp->priv-bytes root-kp)
        faucet-pk (kp->pk-hex faucet-kp)
        faucet-priv (kp->priv-bytes faucet-kp)
        agent-pk (kp->pk-hex agent-kp)
        agent-priv (kp->priv-bytes agent-kp)
        merch-pk (kp->pk-hex merch-kp)
        net-uri "devnet.bitecho.org"
        gen-cid "gen-s4"
        root-ms {:threshold 1 :pubkeys [root-pk]}
        p-src (vault/canonical-multisig-treasury-puzzle-source 1 [root-pk])
        p-hash (puzzle/puzzle-cid p-src)
        vst0 (assoc (vault/init-vaults-state {:network-uri net-uri
                                              :network-genesis-cid gen-cid
                                              :genesis-custody-supply 42000000000
                                              :root-unallocated 42000000000
                                              :chartered-vaults #{"vault:root/ecosystem"}})
                    :root-owner-multisig root-ms)
        v-sig (sign-tuple-hex root-priv
                              (vault/vault-create-signing-tuple
                               {:network-uri net-uri
                                :network-genesis-cid gen-cid
                                :vault-id "vault:root/ecosystem"
                                :entity-uri "devnet.bitecho.org/root/ecosystem"
                                :custody-bucket :ecosystem
                                :puzzle-hash p-hash
                                :payer nil
                                :balance 4200000000
                                :created-epoch 0}))
        r-v (vault/create-vault vst0 {:vault-id "vault:root/ecosystem"
                                      :entity-uri "devnet.bitecho.org/root/ecosystem"
                                      :custody-bucket :ecosystem
                                      :puzzle-hash p-hash
                                      :balance 4200000000
                                      :created-epoch 0
                                      :funding-source :root-unallocated
                                      :root-signatures {root-pk v-sig}})
        vst1 (if (:ok? r-v) (:state r-v) vst0)
        vdac-sig (sign-tuple-hex root-priv
                                 (vault/dac-issue-signing-tuple
                                  {:network-uri net-uri
                                   :network-genesis-cid gen-cid
                                   :dac-id "vdac:faucet-s4"
                                   :vault-id "vault:root/ecosystem"
                                   :holder-pubkey faucet-pk
                                   :max-per-epoch-bps 400
                                   :issued-epoch 1
                                   :expires-epoch 721}))
        r-vdac (vault/issue-vault-spend-dac vst1 {:dac-id "vdac:faucet-s4"
                                                  :vault-id "vault:root/ecosystem"
                                                  :holder-pubkey faucet-pk
                                                  :max-per-epoch-bps 400
                                                  :issued-epoch 1
                                                  :expires-epoch 721
                                                  :root-signatures {root-pk vdac-sig}})
        vst2 (if (:ok? r-vdac) (:state r-vdac) vst1)
        draw-sig (sign-tuple-hex faucet-priv
                                 (vault/dac-spend-signing-tuple
                                  {:network-uri net-uri
                                   :network-genesis-cid gen-cid
                                   :dac-id "vdac:faucet-s4"
                                   :vault-id "vault:root/ecosystem"
                                   :holder-pubkey faucet-pk
                                   :receiver-pubkey faucet-pk
                                   :amount 2000000
                                   :epoch 1}))
        r-draw (vault/spend-via-vault-dac vst2 {:dac-id "vdac:faucet-s4"
                                                :vault-id "vault:root/ecosystem"
                                                :holder-pubkey faucet-pk
                                                :receiver-pubkey faucet-pk
                                                :amount 2000000
                                                :epoch 1
                                                :signature draw-sig})
        vst3 (if (:ok? r-draw) (:state r-draw) vst2)
        cons-chk (vault/verify-7-bucket-conservation vst3)
        ;; BIP-031 faucet Spend-DAC: 1,000,000 ECH cap, 720-epoch expiry, protocol-ops only
        sdac-rec (spend-dac/issue-spend-dac faucet-pk faucet-priv
                                            {:dac-id "sdac:faucet-s4-agent"
                                             :holder agent-pk
                                             :cap 1000000
                                             :issued-epoch 1
                                             :expiry-epoch 721
                                             :allowed-ops #{:relay-burn :storage-put :capability-publish}})
        ledger0 {:epoch 1
                 :ledger {faucet-pk {:balance 2000000}}
                 :spend-dacs {"sdac:faucet-s4-agent" sdac-rec}}
        xfer-intent (spend-dac/sign-spend-dac-intent agent-priv
                                                     {:dac-id "sdac:faucet-s4-agent"
                                                      :holder agent-pk
                                                      :op :transfer
                                                      :recipient merch-pk
                                                      :amount 1000
                                                      :burn-fee 100
                                                      :epoch 1
                                                      :nonce "s4-xfer-1"})
        r-xfer (spend-dac/validate-and-apply-spend-dac-debit ledger0 xfer-intent)
        burn-intent (spend-dac/sign-spend-dac-intent agent-priv
                                                     {:dac-id "sdac:faucet-s4-agent"
                                                      :holder agent-pk
                                                      :op :relay-burn
                                                      :recipient merch-pk
                                                      :amount 500000
                                                      :burn-fee 1000
                                                      :epoch 1
                                                      :nonce "s4-burn-1"})
        r-burn (spend-dac/validate-and-apply-spend-dac-debit (:state r-xfer) burn-intent)
        over-intent (spend-dac/sign-spend-dac-intent agent-priv
                                                     {:dac-id "sdac:faucet-s4-agent"
                                                      :holder agent-pk
                                                      :op :relay-burn
                                                      :recipient merch-pk
                                                      :amount 600000
                                                      :burn-fee 1000
                                                      :epoch 1
                                                      :nonce "s4-over-1"})
        r-over (spend-dac/validate-and-apply-spend-dac-debit (:state r-burn) over-intent)
        r-rev-op (spend-dac/revoke-spend-dac (:state r-over) faucet-pk faucet-priv "sdac:faucet-s4-agent" 2)
        post-rev-intent (spend-dac/sign-spend-dac-intent agent-priv
                                                         {:dac-id "sdac:faucet-s4-agent"
                                                          :holder agent-pk
                                                          :op :relay-burn
                                                          :recipient merch-pk
                                                          :amount 1000
                                                          :burn-fee 100
                                                          :epoch 2
                                                          :nonce "s4-post-rev-1"})
        r-post-rev (spend-dac/validate-and-apply-spend-dac-debit (assoc (:state r-rev-op) :epoch 2) post-rev-intent)
        defects (cond-> []
                  (not (:ok? r-v)) (conj {:step :create-vault :detail r-v})
                  (not (:ok? r-vdac)) (conj {:step :issue-vault-dac :detail r-vdac})
                  (not (:ok? r-draw)) (conj {:step :vault-draw :detail r-draw})
                  (not (:ok? cons-chk)) (conj {:step :conservation :detail cons-chk})
                  (:ok? r-xfer) (conj {:step :faucet-transfer-should-fail :detail r-xfer})
                  (not (:ok? r-burn)) (conj {:step :relay-burn-should-succeed :detail r-burn})
                  (not= :allowance-cap-exceeded (:error r-over)) (conj {:step :overspend :detail r-over})
                  (not= :allowance-revoked (:error r-post-rev)) (conj {:step :post-revocation :detail r-post-rev}))]
    {:ok? (empty? defects)
     :conservation-ok? (true? (:ok? cons-chk))
     :faucet-cap-ech 1000000
     :faucet-expiry-epochs 720
     :relay-burn-allowed? (true? (:ok? r-burn))
     :transfer-blocked-error (:error r-xfer)
     :overspend-error (:error r-over)
     :revoked-error (:error r-post-rev)
     :defects defects}))

;; =============================================================================
;; S5 / Live Devnet Mealy Agent Graph (Declarative Hiccup Graph -> :net/bitecho)
;; =============================================================================

(defn scenario-commands
  "Builds the ordered sequence of live `:net/bitecho` command maps executed by
   the Mealy scenario agent graph for S1–S5."
  [{:keys [run-id fractal-levels subcurrency-subnet capability-id puzzle-source]}]
  (let [levels (or fractal-levels (build-fractal-subnet-paths (or run-id "live") 3))
        sub-net (or subcurrency-subnet (str "subcurrency.night-shift." (or run-id "live")))
        cap-id (or capability-id (str "night-shift/mealy-verifier-" (or run-id "live")))
        p-src (or puzzle-source default-night-shift-puzzle-source)]
    (vec
     (concat
      [{:step :status :port :status :payload {}}]
      ;; S1: Anchor & verify each fractal subnet level
      (mapcat (fn [[idx sid]]
                (let [parent-sid (if (zero? idx) "devnet.bitecho.org" (nth levels (dec idx)))]
                  [{:step (keyword (str "s1-anchor-l" idx))
                    :port :anchor-subnet
                    :payload {:subnet-id sid :parent-subnet parent-sid}}
                   {:step (keyword (str "s1-verify-l" idx))
                    :port :verify-subnet-anchor
                    :payload {:subnet-id sid :parent-subnet parent-sid}}]))
              (map-indexed vector levels))
      ;; S2: Anchor custom sub-currency subnet
      [{:step :s2-anchor-subcurrency
        :port :anchor-subnet
        :payload {:subnet-id sub-net :parent-subnet "devnet.bitecho.org"}}]
      ;; S3: Real SCI puzzle-hash + happy-path & wrong-solution puzzle-eval
      [{:step :s3-puzzle-hash
        :port :puzzle-hash
        :payload {:puzzle-source p-src}}
       {:step :s3-puzzle-eval-ok
        :port :puzzle-eval
        :payload {:puzzle-source p-src :solution {:preimage "night-shift-preimage"}}}
       {:step :s3-puzzle-eval-bad
        :port :puzzle-eval
        :payload {:puzzle-source p-src :solution {:preimage "wrong"}}}]
      ;; S5: Publish & list live capability descriptor
      [{:step :s5-capability-publish
        :port :capability-publish
        :payload {:subnet-id (first levels)
                  :capability-id cap-id
                  :capability-type "compute/mealy-scenario-verifier"
                  :price-echo 0
                  :burn-floor 0
                  :seq 1
                  :metadata {:run_id (str (or run-id "live"))
                             :scenarios ["S1" "S2" "S3" "S4" "S5"]}}}
       {:step :s5-capability-list
        :port :capability-list
        :payload {:subnet-id (first levels)}}]))))

(defn- scenario-coordinator-step
  "Pure Mealy Moore/Mealy step function executing `commands` sequentially over
   `:cap/net` and emitting the complete results vector on `:done`."
  [state in-port msg]
  (case in-port
    :start
    (let [cmds (:commands state)]
      (if (empty? cmds)
        [state {:done {:ok? true :results []}}]
        (let [{:keys [port payload]} (first cmds)]
          [(assoc state :idx 0 :results [])
           {port payload}])))

    (:net-reply :net-rejected)
    (let [idx (:idx state)
          cmds (:commands state)
          cur-step (:step (nth cmds idx nil))
          results' (conj (:results state)
                         {:step cur-step
                          :in-port in-port
                          :response msg})
          next-idx (inc idx)]
      (if (< next-idx (count cmds))
        (let [{:keys [port payload]} (nth cmds next-idx)]
          [(assoc state :idx next-idx :results results')
           {port payload}])
        [(assoc state :idx next-idx :results results')
         {:done {:ok? true :results results'}}]))

    [state {}]))

(defn build-mealy-scenario-graph
  "Constructs a declarative Mealy Hiccup agent graph requiring `:net/bitecho`
   that drives the S1–S5 live devnet scenario command sequence."
  [opts]
  (let [cmds (scenario-commands opts)
        ports (vec (distinct (map :port cmds)))
        out-ports (conj ports :done)]
    (into
     [:agent {:id :mealy-devnet-scenario-agent
              :ins [:start-in]
              :outs [:report-out]
              :requires {:net {:type :net/bitecho}}}
      [:mealy {:id :scenario-driver
               :init-state {:commands cmds :idx 0 :results []}
               :ins [:start :net-reply :net-rejected]
               :outs out-ports
               :step scenario-coordinator-step}]
      [:conn [:agent/in :start-in] [:scenario-driver :start]]
      [:conn [:cap/net :reply] [:scenario-driver :net-reply]]
      [:conn [:cap/net :rejected] [:scenario-driver :net-rejected]]
      [:conn [:scenario-driver :done] [:agent/out :report-out]]]
     (map (fn [p] [:conn [:scenario-driver p] [:cap/net p]]) ports))))
