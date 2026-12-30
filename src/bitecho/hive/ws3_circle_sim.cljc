(ns bitecho.hive.ws3-circle-sim
  "WS3 Circle, Vault & Spend-DAC Allocation Simulator (`Axiom seq 974/985`, `Rule 2` Pure Sans-IO).

   Runs 100% real `alpeware/bitecho` protocol code (ZERO new mocks on the `bitecho` side):
   - Ratified 42B genesis split (45% allocated at genesis: 10% Bootstrap / 15% Team /
     10% Genesis Partners / 10% Ecosystem Grants; 55% `23.1B` `root-unallocated`)
   - Real `bitecho.core.circle/create-entity-descriptor` + `verify-entity-descriptor`
   - Real `bitecho.circles.account/init-vaults-state`, `create-vault`, `issue-vault-spend-dac`,
     `spend-via-vault-dac`, and exact 7-bucket `verify-7-bucket-conservation` at EVERY epoch
   - Real `bitecho.economy.spend-dac/issue-spend-dac`, `sign-spend-dac-intent`,
     `validate-and-apply-spend-dac-debit` (including BIP-031 `:allowed-ops`), and `revoke-spend-dac`
     for multi-agent-per-epoch Moltbook guerrilla-outreach cohorts
   - Sweeps candidate WS3 circle topologies x §11 allocation profiles across `:steady-state`,
     `:viral-wave` (13-epoch surge), and `:extended-surge` (24-epoch surge) regimes with a
     measured compromise-exposure blast-radius term."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.circles.vault :as vault]
            [bitecho.core.circle :as circle]
            [bitecho.crypto :as crypto]
            [bitecho.economy.account :as account]
            [bitecho.economy.cell-shadow :as cell-shadow]
            [bitecho.economy.puzzle :as puzzle]
            [bitecho.economy.spend-dac :as spend-dac]))

(def ^:const GENESIS-SUPPLY-ECH "Total ratified genesis supply (42B ECH)." 42000000000)
(def ^:const BOOTSTRAP-GENESIS-ECH "Ratified 10% Bootstrap genesis allocation (4.2B ECH)." 4200000000)
(def ^:const TEAM-GENESIS-ECH "Ratified 15% Team genesis allocation (6.3B ECH)." 6300000000)
(def ^:const PARTNERS-GENESIS-ECH "Ratified 10% Genesis Partners allocation (4.2B ECH)." 4200000000)
(def ^:const ECOSYSTEM-GENESIS-ECH "Ratified 10% Ecosystem Grants genesis allocation (4.2B ECH)." 4200000000)

(def candidate-topologies
  "Candidate WS3 circle/subnet hierarchies to compare."
  [:flat-3-circle
   :nested-4-circle
   :nested-4-circle-pooled
   :domain-5-circle])

(def candidate-allocation-profiles
  "Candidate WS3 §11 circle-level allocation & Spend-DAC velocity profiles."
  [:conservative-custody
   :balanced-growth
   :high-velocity-outreach
   :inc-heavy-fx-liquidity
   :viral-ready-tiered
   :pooled-viral-optimal])

(def ^:private profile-params
  {:conservative-custody   {:outreach-bps 100 :faucet-bps 100 :fx-bps 150 :outreach-share 0.35 :inc-share 0.45}
   :balanced-growth        {:outreach-bps 250 :faucet-bps 200 :fx-bps 300 :outreach-share 0.50 :inc-share 0.50}
   :high-velocity-outreach {:outreach-bps 450 :faucet-bps 350 :fx-bps 300 :outreach-share 0.65 :inc-share 0.45}
   :inc-heavy-fx-liquidity {:outreach-bps 200 :faucet-bps 200 :fx-bps 500 :outreach-share 0.40 :inc-share 0.65}
   :viral-ready-tiered     {:outreach-bps 250 :faucet-bps 400 :fx-bps 400 :outreach-share 0.40 :inc-share 0.55}
   :pooled-viral-optimal   {:outreach-bps 250 :faucet-bps 400 :fx-bps 500 :outreach-share 0.50 :inc-share 0.60}})

(def ^:private topology-circles
  {:flat-3-circle
   [{:id :root :path "root" :parent-path nil :kind :circle :custody-bucket :bootstrap}
    {:id :protocol :path "root/protocol" :parent-path "root" :kind :circle :custody-bucket :bootstrap}
    {:id :inc :path "root/inc" :parent-path "root" :kind :circle :custody-bucket :team}]
   :nested-4-circle
   [{:id :root :path "root" :parent-path nil :kind :circle :custody-bucket :bootstrap}
    {:id :protocol :path "root/protocol" :parent-path "root" :kind :circle :custody-bucket :bootstrap}
    {:id :inc :path "root/inc" :parent-path "root" :kind :circle :custody-bucket :team}
    {:id :ecosystem :path "root/ecosystem" :parent-path "root" :kind :circle :custody-bucket :ecosystem}]
   :nested-4-circle-pooled
   [{:id :root :path "root" :parent-path nil :kind :circle :custody-bucket :bootstrap}
    {:id :protocol :path "root/protocol" :parent-path "root" :kind :circle :custody-bucket :bootstrap}
    {:id :inc :path "root/inc" :parent-path "root" :kind :circle :custody-bucket :team}
    {:id :ecosystem :path "root/ecosystem" :parent-path "root" :kind :circle :custody-bucket :ecosystem}]
   :domain-5-circle
   [{:id :root :path "root" :parent-path nil :kind :circle :custody-bucket :bootstrap}
    {:id :protocol :path "root/protocol" :parent-path "root" :kind :circle :custody-bucket :bootstrap}
    {:id :ops :path "root/protocol/ops" :parent-path "root/protocol" :kind :circle :custody-bucket :bootstrap}
    {:id :inc :path "root/inc" :parent-path "root" :kind :circle :custody-bucket :team}
    {:id :ecosystem :path "root/ecosystem" :parent-path "root" :kind :circle :custody-bucket :ecosystem}]})

(defn- gen-kp
  [master-rng label]
  (let [kp (crypto/generate-keypair (crypto/fork-random master-rng label))
        pk-hex (circle/normalize-spki-pubkey (basalt/bytes->hex (:public kp)))]
    {:pubkey pk-hex
     :privkey (:private kp)
     :kp kp}))

(defn- sign-tuple-hex
  [privkey tuple]
  (let [sig (crypto/sign-canonical privkey tuple)]
    (if (string? sig) sig (basalt/bytes->hex sig))))

(defn- make-purpose-cid
  [label]
  (basalt/bytes->hex (crypto/sha256 (.getBytes (str "ws3-purpose:" label) "UTF-8"))))

(defn init-ws3-network
  "Initializes a full WS3 circle hierarchy + ratified 42B genesis vault split using
   100% real `bitecho.core.circle` and `bitecho.circles.vault` primitives."
  [{:keys [seed topology allocation-profile]
    :or {seed 20261201
         topology :nested-4-circle
         allocation-profile :balanced-growth}}]
  (let [master-rng (crypto/make-random (long seed))
        net-uri "ws3.bitecho.org"
        gen-cid "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        root-signer (gen-kp master-rng "ws3-root-steward")
        outreach-lead (gen-kp master-rng "ws3-outreach-lead")
        faucet-steward (gen-kp master-rng "ws3-faucet-steward")
        fx-steward (gen-kp master-rng "ws3-fx-steward")
        root-ms {:threshold 1 :pubkeys [(:pubkey root-signer)]}
        p-src (vault/canonical-multisig-treasury-puzzle-source 1 [(:pubkey root-signer)])
        p-hash (puzzle/puzzle-cid p-src)
        circle-specs (get topology-circles topology (:nested-4-circle topology-circles))
        prof (get profile-params allocation-profile (:balanced-growth profile-params))
        ;; Build & verify real `bitecho.core.circle` descriptors
        [circles defects-1]
        (reduce
         (fn [[c-acc defs] {:keys [id path parent-path kind custody-bucket]}]
           (let [parent-desc (when parent-path
                               (some #(when (= parent-path (:path %)) (:descriptor %)) (vals c-acc)))
                 desc (circle/create-entity-descriptor
                       {:network-uri net-uri
                        :network-genesis-cid gen-cid
                        :entity-kind kind
                        :visibility :public
                        :path path
                        :parent-path parent-path
                        :owner-multisig root-ms
                        :members {(:pubkey root-signer) #{:steward :delegate}}
                        :purpose-cid (make-purpose-cid (name id))
                        :consent-round-cid (make-purpose-cid (str "consent-" (name id)))
                        :retention-policy {:max-entries 256 :max-bytes 4194304 :rotate-every-entries 64 :ttl-epochs 26280}
                        :storage-accounting {:bytes-at-rest 2048 :cache-incentive :free-self-hosted :payer-pubkey (:pubkey root-signer) :fee-ech 0}
                        :custody-bucket custody-bucket
                        :issued-epoch 0
                        :expires-epoch 26280}
                       [root-signer]
                       (when parent-desc {:parent-signers [root-signer]}))
                 v-res (circle/verify-entity-descriptor
                        desc
                        {:network-uri net-uri
                         :network-genesis-cid gen-cid
                         :current-epoch 0
                         :parent-descriptor parent-desc})
                 ok? (boolean (or (:ok? v-res) (:valid? v-res)))]
             [(assoc c-acc id {:id id :path path :descriptor desc :verified? ok?})
              (if ok?
                defs
                (conj defs {:stage :circle-descriptor :circle id :error (:error v-res)}))]))
         [{} []]
         circle-specs)
        ;; Compute circle-level genesis vault allocations summing strictly to 45% (18.9B ECH)
        ;; Leaving 55% (23.1B ECH) in `:root-unallocated`
        has-eco? (contains? circles :ecosystem)
        pooled-eco? (= topology :nested-4-circle-pooled)
        has-ops? (contains? circles :ops)
        inc-boot (long (* BOOTSTRAP-GENESIS-ECH (:inc-share prof)))
        proto-boot (- BOOTSTRAP-GENESIS-ECH inc-boot)
        ops-boot (if has-ops? (quot proto-boot 3) 0)
        proto-core-boot (- proto-boot ops-boot)
        outreach-eco (long (* ECOSYSTEM-GENESIS-ECH (:outreach-share prof)))
        faucet-eco (- ECOSYSTEM-GENESIS-ECH outreach-eco)
        vault-specs
        (cond-> [{:vault-id "vault:root/protocol" :entity-uri (str net-uri "/root/protocol") :custody-bucket :bootstrap :balance proto-core-boot}
                 {:vault-id "vault:root/inc-ops" :entity-uri (str net-uri "/root/inc") :custody-bucket :bootstrap :balance inc-boot}
                 {:vault-id "vault:root/team" :entity-uri (str net-uri "/root/inc") :custody-bucket :team :balance TEAM-GENESIS-ECH}
                 {:vault-id "vault:root/partners" :entity-uri (str net-uri "/root") :custody-bucket :partners :balance PARTNERS-GENESIS-ECH}]
          has-ops? (conj {:vault-id "vault:root/protocol/ops" :entity-uri (str net-uri "/root/protocol/ops") :custody-bucket :bootstrap :balance ops-boot})
          (and has-eco? pooled-eco?) (conj {:vault-id "vault:root/ecosystem" :entity-uri (str net-uri "/root/ecosystem") :custody-bucket :ecosystem :balance ECOSYSTEM-GENESIS-ECH})
          (and has-eco? (not pooled-eco?)) (into [{:vault-id "vault:root/ecosystem/outreach" :entity-uri (str net-uri "/root/ecosystem") :custody-bucket :ecosystem :balance outreach-eco}
                                                  {:vault-id "vault:root/ecosystem/faucet" :entity-uri (str net-uri "/root/ecosystem") :custody-bucket :ecosystem :balance faucet-eco}])
          (not has-eco?) (conj {:vault-id "vault:root/ecosystem-shared" :entity-uri (str net-uri "/root") :custody-bucket :ecosystem :balance ECOSYSTEM-GENESIS-ECH}))
        chartered (set (map :vault-id vault-specs))
        vst0 (assoc (account/init-vaults-state {:network-uri net-uri
                                                :network-genesis-cid gen-cid
                                                :genesis-custody-supply GENESIS-SUPPLY-ECH
                                                :root-unallocated GENESIS-SUPPLY-ECH
                                                :chartered-vaults chartered})
                    :root-owner-multisig root-ms)
        ;; Create all genesis vaults via real `vault/create-vault` with Ed25519 root signatures
        [vst1 defects-2]
        (reduce
         (fn [[vs defs] {:keys [vault-id entity-uri custody-bucket balance]}]
           (let [tuple (account/vault-create-signing-tuple
                        {:network-uri net-uri
                         :network-genesis-cid gen-cid
                         :vault-id vault-id
                         :entity-uri entity-uri
                         :custody-bucket custody-bucket
                         :puzzle-hash p-hash
                         :payer nil
                         :balance balance
                         :created-epoch 0})
                 sig-hex (sign-tuple-hex (:privkey root-signer) tuple)
                 res (vault/create-vault vs
                                         {:vault-id vault-id
                                          :entity-uri entity-uri
                                          :custody-bucket custody-bucket
                                          :puzzle-hash p-hash
                                          :balance balance
                                          :created-epoch 0
                                          :funding-source :root-unallocated
                                          :root-signatures {(:pubkey root-signer) sig-hex}})]
             (if (:ok? res)
               [(:state res) defs]
               [vs (conj defs {:stage :create-vault :vault-id vault-id :error (:error res)})])))
         [vst0 defects-1]
         vault-specs)
        ;; Issue real vault-spend-dacs for Outreach Lead, Faucet Steward, and Inc FX Steward
        outreach-vid (cond
                       (and has-eco? pooled-eco?) "vault:root/ecosystem"
                       has-eco? "vault:root/ecosystem/outreach"
                       :else "vault:root/ecosystem-shared")
        faucet-vid (cond
                     (and has-eco? pooled-eco?) "vault:root/ecosystem"
                     has-eco? "vault:root/ecosystem/faucet"
                     :else "vault:root/ecosystem-shared")
        fx-vid "vault:root/inc-ops"
        dac-specs [{:dac-id "dac:outreach-lead" :vault-id outreach-vid :holder outreach-lead :bps (:outreach-bps prof)}
                   {:dac-id "dac:faucet-inc001" :vault-id faucet-vid :holder faucet-steward :bps (:faucet-bps prof)}
                   {:dac-id "dac:fx-inc002" :vault-id fx-vid :holder fx-steward :bps (:fx-bps prof)}]
        [vst2 defects-3]
        (reduce
         (fn [[vs defs] {:keys [dac-id vault-id holder bps]}]
           (let [tuple (account/dac-issue-signing-tuple
                        {:network-uri net-uri
                         :network-genesis-cid gen-cid
                         :dac-id dac-id
                         :vault-id vault-id
                         :holder-pubkey (:pubkey holder)
                         :max-per-epoch-bps bps
                         :issued-epoch 0
                         :expires-epoch 10000})
                 sig-hex (sign-tuple-hex (:privkey root-signer) tuple)
                 res (vault/issue-vault-spend-dac vs
                                                  {:dac-id dac-id
                                                   :vault-id vault-id
                                                   :holder-pubkey (:pubkey holder)
                                                   :max-per-epoch-bps bps
                                                   :issued-epoch 0
                                                   :expires-epoch 10000
                                                   :root-signatures {(:pubkey root-signer) sig-hex}})]
             (if (:ok? res)
               [(:state res) defs]
               [vs (conj defs {:stage :issue-vault-dac :dac-id dac-id :error (:error res)})])))
         [vst1 defects-2]
         dac-specs)
        cons-res (account/verify-7-bucket-conservation vst2)]
    {:ok? (and (empty? defects-3) (true? (:ok? cons-res)))
     :seed seed
     :topology topology
     :allocation-profile allocation-profile
     :network-uri net-uri
     :network-genesis-cid gen-cid
     :genesis-supply-ech GENESIS-SUPPLY-ECH
     :master-rng master-rng
     :actors {:root-signer root-signer
              :outreach-lead outreach-lead
              :faucet-steward faucet-steward
              :fx-steward fx-steward}
     :vault-ids {:outreach outreach-vid :faucet faucet-vid :fx fx-vid}
     :circles circles
     :vault-state vst2
     :conservation cons-res
     :protocol-defects defects-3}))

(defn- exec-vault-dac-spend
  [vst {:keys [net-uri gen-cid dac-id vault-id holder receiver amount epoch]}]
  (let [tuple (account/dac-spend-signing-tuple
               {:network-uri net-uri
                :network-genesis-cid gen-cid
                :dac-id dac-id
                :vault-id vault-id
                :receiver receiver
                :amount amount
                :epoch epoch})
        sig-hex (sign-tuple-hex (:privkey holder) tuple)]
    (vault/spend-via-vault-dac vst {:dac-id dac-id
                                    :receiver receiver
                                    :amount amount
                                    :epoch epoch
                                    :signature sig-hex})))

(defn run-ws3-trial
  "Runs a circle/vault/spend-dac WS3 trial over `epochs` epochs exercising:
   1. Moltbook guerrilla-outreach agent-to-agent delegation (real `vault/spend-via-vault-dac`
      funding Lead Outreach Agent -> real `spend-dac/issue-spend-dac` + `validate-and-apply-spend-dac-debit`
      to onboarded Moltbook external agents, including overspend & post-revocation fail-closed checks),
   2. `INC-001` Faucet cohort drips from Ecosystem/Faucet vault,
   3. `INC-002` FX Bridge liquidity settlements from BitEcho Inc operating vault,
   4. Exact 7-bucket `vault/verify-7-bucket-conservation` checked on EVERY epoch."
  [{:keys [seed topology allocation-profile epochs moltbook-cohort-size
           faucet-agents-per-epoch fx-bridge-volume-per-epoch lead-draw-per-epoch demand-regime]
    :or {seed 20261201
         topology :nested-4-circle
         allocation-profile :balanced-growth
         epochs 24
         moltbook-cohort-size 12
         faucet-agents-per-epoch 4
         fx-bridge-volume-per-epoch 500000
         lead-draw-per-epoch 2000000
         demand-regime :steady-state}}]
  (let [init (init-ws3-network {:seed seed
                                :topology topology
                                :allocation-profile allocation-profile})]
    (if-not (:ok? init)
      (assoc init :conservation-ok-all-epochs? false :composite-score 0.0)
      (let [{:keys [master-rng network-uri network-genesis-cid actors vault-ids]} init
            {:keys [outreach-lead faucet-steward fx-steward]} actors
            ;; Generate deterministic Moltbook external agent keypairs
            moltbook-agents (vec (for [i (range moltbook-cohort-size)]
                                   (gen-kp master-rng (str "moltbook-agent-" i))))
            faucet-pool-pk (:pubkey (gen-kp master-rng "faucet-user-sink"))
            fx-pool-pk (:pubkey (gen-kp master-rng "fx-bridge-sink"))
            merchant-pk (:pubkey (gen-kp master-rng "capability-merchant"))
            ;; Seed initial Moltbook Spend-DAC ledger state (real `bitecho.economy.spend-dac`)
            init-loop
            {:vst (:vault-state init)
             :sdac-ledger {:epoch 0 :ledger {(:pubkey outreach-lead) {:balance 0} (:pubkey faucet-steward) {:balance 0}} :spend-dacs {} :diagnostics {}}
             :defects (:protocol-defects init)
             :conservation-all? true
             :moltbook-onboarded 0
             :subdelegations 0
             :overspend-rejected 0
             :revoked-rejected 0
             :faucet-transfer-blocked 0
             :faucet-protocol-ops-allowed 0
             :faucet-settled 0
             :faucet-demand 0
             :fx-settled 0
             :fx-demand 0
             :vault-cap-throttles 0
             :first-throttle-epoch nil}
            final
            (reduce
             (fn [acc ep]
               (let [viral-peak? (case demand-regime
                                   :viral-wave (<= 6 ep 18)
                                   :extended-surge (<= 6 ep 29)
                                   false)
                     ;; 1. Planned volumes (`Axiom seq 985 M3`):
                     ;;    100M ECH/epoch INC-001 faucet (capped at 100M Option A cap),
                     ;;    50M ECH/epoch Moltbook outreach (multi-agent-per-epoch burst),
                     ;;    50M ECH/epoch INC-002 FX bridge
                     lead-draw (if viral-peak? 50000000 (long lead-draw-per-epoch))
                     ep-faucet-users (if viral-peak? 100 (long faucet-agents-per-epoch))
                     ep-fx-vol (if viral-peak? 50000000 (long fx-bridge-volume-per-epoch))
                     burst-agents-this-ep (if viral-peak? 5 1)
                     r-lead (exec-vault-dac-spend (:vst acc)
                                                  {:net-uri network-uri
                                                   :gen-cid network-genesis-cid
                                                   :dac-id "dac:outreach-lead"
                                                   :vault-id (:outreach vault-ids)
                                                   :holder outreach-lead
                                                   :receiver (:pubkey outreach-lead)
                                                   :amount lead-draw
                                                   :epoch ep})
                     vst1 (if (:ok? r-lead) (:state r-lead) (:vst acc))
                     lead-funded? (true? (:ok? r-lead))
                     ;; Mirror lead's newly received ECH into the real `spend-dac` ledger for agent-to-agent sub-delegation
                     sdac0 (-> (:sdac-ledger acc)
                               (assoc :epoch ep)
                               (update-in [:ledger (:pubkey outreach-lead) :balance] (fnil + 0) (if lead-funded? lead-draw 0)))
                     ;; 2. Agent-to-agent delegation: multi-agent-per-epoch burst during viral peak (M3)
                     agent-idx (mod (dec ep) (max 1 (count moltbook-agents)))
                     agent (nth moltbook-agents agent-idx)
                     [sdac-after-burst ok-burst-cnt]
                     (reduce
                      (fn [[s-acc ok-c] b-idx]
                        (let [b-agent (nth moltbook-agents (mod (+ agent-idx b-idx) (max 1 (count moltbook-agents))))
                              b-dac-id (str "moltbook-sdac-" ep "-" b-idx)
                              b-rec (spend-dac/issue-spend-dac (:pubkey outreach-lead)
                                                               (:privkey outreach-lead)
                                                               {:dac-id b-dac-id
                                                                :holder (:pubkey b-agent)
                                                                :cap 100000
                                                                :issued-epoch ep
                                                                :expiry-epoch (+ ep 10)})
                              s1 (assoc-in s-acc [:spend-dacs b-dac-id] b-rec)
                              b-intent (spend-dac/sign-spend-dac-intent
                                        (:privkey b-agent)
                                        {:dac-id b-dac-id
                                         :holder (:pubkey b-agent)
                                         :op :transfer
                                         :recipient merchant-pk
                                         :amount 60000
                                         :burn-fee 1000
                                         :epoch ep
                                         :nonce (str "n-ok-" ep "-" b-idx)})
                              res (spend-dac/validate-and-apply-spend-dac-debit s1 b-intent)]
                          (if (:ok? res)
                            [(:state res) (inc ok-c)]
                            [s1 ok-c])))
                      [sdac0 0]
                      (range burst-agents-this-ep))
                     dac-id (str "moltbook-sdac-" ep "-0")
                     ;; Overspend attempt (> remaining cap) MUST fail closed with :allowance-cap-exceeded (L1)
                     over-intent (spend-dac/sign-spend-dac-intent
                                  (:privkey agent)
                                  {:dac-id dac-id
                                   :holder (:pubkey agent)
                                   :op :transfer
                                   :recipient merchant-pk
                                   :amount 80000
                                   :burn-fee 1000
                                   :epoch ep
                                   :nonce (str "n-over-" ep)})
                     d-over (spend-dac/validate-and-apply-spend-dac-debit sdac-after-burst over-intent)
                     sdac3 (:state d-over)
                     ;; Revoke DAC & attempt post-revocation spend -> MUST fail closed with :allowance-revoked (L1)
                     rev-res (spend-dac/revoke-spend-dac sdac3 (:pubkey outreach-lead) (:privkey outreach-lead) dac-id ep)
                     sdac4 (if (:ok? rev-res) (:state rev-res) sdac3)
                     post-rev-intent (spend-dac/sign-spend-dac-intent
                                      (:privkey agent)
                                      {:dac-id dac-id
                                       :holder (:pubkey agent)
                                       :op :transfer
                                       :recipient merchant-pk
                                       :amount 5000
                                       :burn-fee 100
                                       :epoch ep
                                       :nonce (str "n-rev-" ep)})
                     d-rev (spend-dac/validate-and-apply-spend-dac-debit sdac4 post-rev-intent)
                     sdac5 (:state d-rev)
                     ;; 3. INC-001 Faucet drips from Ecosystem/Faucet vault (1,000,000 ECH Option A per user,
                     ;;    strictly capped at 100,000,000 ECH/epoch Option A ceiling, M3)
                     faucet-amt (min 100000000 (* ep-faucet-users 1000000))
                     r-faucet (exec-vault-dac-spend vst1
                                                    {:net-uri network-uri
                                                     :gen-cid network-genesis-cid
                                                     :dac-id "dac:faucet-inc001"
                                                     :vault-id (:faucet vault-ids)
                                                     :holder faucet-steward
                                                     :receiver faucet-pool-pk
                                                     :amount faucet-amt
                                                     :epoch ep})
                     vst2 (if (:ok? r-faucet) (:state r-faucet) vst1)
                     f-dac-id (str "faucet-bip031-" ep)
                     f-sdac (spend-dac/issue-spend-dac (:pubkey faucet-steward)
                                                       (:privkey faucet-steward)
                                                       {:dac-id f-dac-id
                                                        :holder (:pubkey agent)
                                                        :cap 1000000
                                                        :issued-epoch ep
                                                        :expiry-epoch (+ ep 720)
                                                        :allowed-ops spend-dac/default-faucet-allowed-ops})
                     sdac-f0 (-> sdac5
                                 (update-in [:ledger (:pubkey faucet-steward) :balance] (fnil + 0) (if (:ok? r-faucet) faucet-amt 0))
                                 (assoc-in [:spend-dacs f-dac-id] f-sdac))
                     f-xfer-intent (spend-dac/sign-spend-dac-intent
                                    (:privkey agent)
                                    {:dac-id f-dac-id
                                     :holder (:pubkey agent)
                                     :op :transfer
                                     :recipient merchant-pk
                                     :amount 10000
                                     :burn-fee 100
                                     :epoch ep
                                     :nonce (str "f-xfer-" ep)})
                     f-xfer-res (spend-dac/validate-and-apply-spend-dac-debit sdac-f0 f-xfer-intent)
                     f-proto-intent (spend-dac/sign-spend-dac-intent
                                     (:privkey agent)
                                     {:dac-id f-dac-id
                                      :holder (:pubkey agent)
                                      :op :relay-burn
                                      :recipient merchant-pk
                                      :amount 1000
                                      :burn-fee 100
                                      :epoch ep
                                      :nonce (str "f-proto-" ep)})
                     f-proto-res (spend-dac/validate-and-apply-spend-dac-debit (:state f-xfer-res) f-proto-intent)
                     sdac6 (if (:ok? f-proto-res) (:state f-proto-res) (:state f-xfer-res))
                     ;; 4. INC-002 FX Bridge liquidity settlement from Inc vault
                     r-fx (exec-vault-dac-spend vst2
                                                {:net-uri network-uri
                                                 :gen-cid network-genesis-cid
                                                 :dac-id "dac:fx-inc002"
                                                 :vault-id (:fx vault-ids)
                                                 :holder fx-steward
                                                 :receiver fx-pool-pk
                                                 :amount ep-fx-vol
                                                 :epoch ep})
                     vst3 (if (:ok? r-fx) (:state r-fx) vst2)
                     ;; 5. Verify 7-bucket conservation at end of EVERY epoch
                     cons-ep (account/verify-7-bucket-conservation vst3)
                     cap-exceeded? (fn [r]
                                     (and (not (:ok? r))
                                          (= :vault-dac-epoch-cap-exceeded (:error r))))
                     unexpected-spend-errs (vec (for [[label r] [[:lead r-lead] [:faucet r-faucet] [:fx r-fx]]
                                                      :when (and (not (:ok? r))
                                                                 (not= :vault-dac-epoch-cap-exceeded (:error r)))]
                                                  {:stage :vault-dac-spend :role label :epoch ep :error (:error r)}))
                     ep-throttles (+ (if (cap-exceeded? r-lead) 1 0)
                                     (if (cap-exceeded? r-faucet) 1 0)
                                     (if (cap-exceeded? r-fx) 1 0))]
                 (-> acc
                     (assoc :vst vst3
                            :sdac-ledger sdac6
                            :conservation-all? (and (:conservation-all? acc) (true? (:ok? cons-ep)))
                            :first-throttle-epoch (or (:first-throttle-epoch acc)
                                                      (when (pos? ep-throttles) ep)))
                     (cond-> (not (:ok? cons-ep))
                       (update :defects conj {:stage :conservation :epoch ep :detail cons-ep}))
                     (cond-> (seq unexpected-spend-errs)
                       (update :defects into unexpected-spend-errs))
                     (update :moltbook-onboarded #(min moltbook-cohort-size (+ % ok-burst-cnt)))
                     (update :subdelegations + ok-burst-cnt)
                     (update :overspend-rejected + (if (and (not (:ok? d-over))
                                                            (= :allowance-cap-exceeded (:error d-over)))
                                                     1 0))
                     (update :revoked-rejected + (if (and (not (:ok? d-rev))
                                                          (= :allowance-revoked (:error d-rev)))
                                                   1 0))
                     (update :faucet-transfer-blocked + (if (and (not (:ok? f-xfer-res))
                                                                 (= :spend-dac-op-not-permitted (:error f-xfer-res)))
                                                          1 0))
                     (update :faucet-protocol-ops-allowed + (if (:ok? f-proto-res) 1 0))
                     (update :faucet-settled + (if (:ok? r-faucet) ep-faucet-users 0))
                     (update :faucet-demand + ep-faucet-users)
                     (update :fx-settled + (if (:ok? r-fx) 1 0))
                     (update :fx-demand inc)
                     (update :vault-cap-throttles + ep-throttles))))
             init-loop
             (range 1 (inc epochs)))
            final-balances (into (sorted-map)
                                 (map (fn [[vid v]] [vid (:balance v)])
                                      (cell-shadow/all-vaults (:vst final))))
            ;; Composite score: onboarding fill (17.5%) + faucet fill (17.5%) + FX fill (25%) + treasury preservation (25%) + blast-radius isolation (15%)
            faucet-fill (if (pos? (:faucet-demand final))
                          (/ (double (:faucet-settled final)) (double (:faucet-demand final)))
                          1.0)
            fx-fill (if (pos? (:fx-demand final))
                      (/ (double (:fx-settled final)) (double (:fx-demand final)))
                      1.0)
            onboard-fill (/ (double (:moltbook-onboarded final)) (double (max 1 moltbook-cohort-size)))
            total-rem (double (reduce + 0 (vals final-balances)))
            treasury-pres (min 1.0 (/ total-rem (double (+ BOOTSTRAP-GENESIS-ECH TEAM-GENESIS-ECH PARTNERS-GENESIS-ECH ECOSYSTEM-GENESIS-ECH))))
            ;; Measured compromise-exposure blast-radius term (Axiom seq 985 M5):
            ;; Max single-epoch loss if `dac:faucet-inc001` is compromised as a fraction of ECOSYSTEM-GENESIS-ECH
            faucet-vault-init-bal (long (or (:balance (cell-shadow/get-vault (:vault-state init) (:faucet vault-ids))) 0))
            faucet-dac-bps (long (get-in init [:vault-state :vault-spend-dacs "dac:faucet-inc001" :max-per-epoch-bps] 500))
            max-faucet-compromise-ech (quot (* faucet-vault-init-bal faucet-dac-bps) 10000)
            faucet-exposure-frac (/ (double max-faucet-compromise-ech) (double ECOSYSTEM-GENESIS-ECH))
            ;; Higher exposure (e.g. 4% pooled vs 2.4% split) reduces blast-radius score transparently
            blast-radius-score (max 0.0 (- 1.0 (* 5.0 faucet-exposure-frac)))
            composite (+ (* 0.175 (+ onboard-fill faucet-fill))
                         (* 0.25 fx-fill)
                         (* 0.25 treasury-pres)
                         (* 0.15 blast-radius-score))]
        {:ok? (and (empty? (:defects final)) (true? (:conservation-all? final)))
         :seed seed
         :topology topology
         :allocation-profile allocation-profile
         :demand-regime demand-regime
         :epochs epochs
         :conservation-ok-all-epochs? (:conservation-all? final)
         :moltbook-agents-onboarded (:moltbook-onboarded final)
         :agent-subdelegations-executed (:subdelegations final)
         :overspend-attempts-rejected (:overspend-rejected final)
         :revoked-dac-attempts-rejected (:revoked-rejected final)
         :faucet-transfer-blocked (:faucet-transfer-blocked final)
         :faucet-protocol-ops-allowed (:faucet-protocol-ops-allowed final)
         :faucet-drips-settled (:faucet-settled final)
         :faucet-fill-rate faucet-fill
         :fx-bridge-settlements (:fx-settled final)
         :fx-fill-rate fx-fill
         :vault-cap-throttles (:vault-cap-throttles final)
         :first-throttle-epoch (:first-throttle-epoch final)
         :max-faucet-compromise-ech max-faucet-compromise-ech
         :blast-radius-score blast-radius-score
         :final-vault-balances final-balances
         :composite-score composite
         :protocol-defects (:defects final)}))))

(defn run-ws3-allocation-sweep
  "Sweeps all `candidate-topologies` x `candidate-allocation-profiles` deterministically
   under `:demand-regime` (`:steady-state`, `:viral-wave`, or `:extended-surge`) and returns ranked results + `:recommended`."
  [{:keys [seed epochs moltbook-cohort-size demand-regime]
    :or {seed 20261201
         epochs 24
         moltbook-cohort-size 12
         demand-regime :steady-state}}]
  (let [results (vec (for [topo candidate-topologies
                           prof candidate-allocation-profiles]
                       (run-ws3-trial {:seed seed
                                       :topology topo
                                       :allocation-profile prof
                                       :epochs epochs
                                       :moltbook-cohort-size moltbook-cohort-size
                                       :demand-regime demand-regime})))
        ranked (vec (sort-by (fn [r] [(- (double (:composite-score r)))
                                      (name (:topology r))
                                      (name (:allocation-profile r))])
                             results))
        defects (vec (mapcat :protocol-defects results))]
    {:ok? (and (every? :ok? results) (empty? defects))
     :demand-regime demand-regime
     :results ranked
     :recommended (first ranked)
     :protocol-defects defects}))

(defn run-ws3-viral-wave-sweep
  "Runs the WS3 topology x allocation sweep under the planned viral Moltbook (50M ECH/epoch)
   + INC-001 faucet (100M ECH/epoch) + INC-002 FX bridge (50M ECH/epoch) surge regime."
  [{:keys [seed epochs moltbook-cohort-size]
    :or {seed 20261201
         epochs 36
         moltbook-cohort-size 24}}]
  (run-ws3-allocation-sweep {:seed seed
                             :epochs epochs
                             :moltbook-cohort-size moltbook-cohort-size
                             :demand-regime :viral-wave}))
