(ns bitecho.hive.full-network-genesis-sim
  "Full-Network Genesis-to-Evolution Simulator v2 (`Axiom seq 988/992`, `Rule 2` Pure Sans-IO).

   Exercises ALL real `alpeware/bitecho` protocol layers end-to-end from Genesis with ZERO
   new mocks on the `bitecho` side:
   1. **Layer 1 — 6-Validator Streamlet BFT Quorum + Fault Injection (`bitecho.state-machine`,
      `bitecho.core.mesh`):** Real 6-validator cluster finalizing epochs with staggered validator
      offline/restart fault injection (`:ns1` offline across real signaling burns -> brought back
      online -> real BIP-029 quorum-ledger catch-up self-heal -> 6/6 unanimous balances +
      `light-node/verify-chain-state-quorum`).
   2. **Layer 2 — Circles, Unified Subnets, Evolution & 42B Genesis Vaults (`bitecho.core.circle`,
      `bitecho.core.subnet`, `bitecho.circles.vault`, `bitecho.primitive.grant` `BIP-031`):**
      42B Genesis split (`nested-4-circle-pooled` / `pooled-viral-optimal`), selectable
      `:demand-regime` (`:steady-state` or `:viral-wave`), 3 unified `bitecho.core.subnet`
      instances with real `:allowlist` admission + outsider `:not-in-allowlist` rejection,
      dynamic child-circle creation + verification during evolution, exact 7-bucket conservation
      at EVERY epoch, and real `BIP-031` `:allowed-ops` faucet Spend-DACs.
   3. **Layer 3 — 6 Diverse Real Light Nodes (`bitecho.light-node.core`, `bitecho.defense.core`
      `BIP-030` production defaults):** `:hub`, `:outreach`, `:moltbook-user`, `:merchant`,
      `:attacker`, plus mid-run dynamic `:late-joiner` executing real encrypted `offer` ->
      `accept` -> `send` sealed messaging, signed subnet `broadcast` fanout (including late-joiner),
      fresh-source `hop=2` (`:relay-loop-or-ttl`) rejection, persistent attacker `:ban` under
      default `:ban-threshold 10`, and **post-ban** legitimate zero-burn `:p2p-hub-relay`
      proving zero impact on legitimate nodes.
   Note: In-memory `route-envelopes` is lossless & synchronous by Sans-IO design."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.core.circle :as circle]
            [bitecho.core.mesh :as core-mesh]
            [bitecho.core.subnet :as subnet]
            [bitecho.crypto :as crypto]
            [bitecho.crypto.pqc :as pqc]
            [bitecho.defense.core :as defense]
            [bitecho.fressian :as fressian]
            [bitecho.hive.burn-catchup-sim :as bcs]
            [bitecho.hive.ws3-circle-sim :as ws3]
            [bitecho.hub.common :as hub-common]
            [bitecho.hub.dispatch :as hub-dispatch]
            [bitecho.hub.messaging :as hub-messaging]
            [bitecho.hub.persistence :as hub-persistence]
            [bitecho.primitive.principal :as principal]
            [clojure.string :as str]))

(def ^:private deterministic-mldsa65-provider
  (let [base (pqc/default-mldsa65-provider)]
    (reify pqc/IPqcDsa
      (mldsa65-keygen [_] (pqc/mldsa65-keygen base))
      (mldsa65-sign [_ sk-bytes msg-bytes] (pqc/mldsa65-sign-deterministic sk-bytes msg-bytes))
      (mldsa65-verify [_ pk-bytes msg-bytes sig-bytes] (pqc/mldsa65-verify base pk-bytes msg-bytes sig-bytes)))))

(defn- derive-mldsa65-pqc
  [privkey-bytes]
  (let [kp (pqc/mldsa65-keygen-deterministic (crypto/sha256 privkey-bytes))]
    (when (:ok? kp)
      (let [pid (:principal-id (principal/derive-principal-id :mldsa65 (:public-key kp)))
            pk-hex (str/lower-case (basalt/bytes->hex (:public-key kp)))]
        {:signer {:signer-alg :mldsa65
                  :signer-pk (:public-key kp)
                  :signer-sk (:private-key kp)
                  :principal-id pid}
         :opts {:envelope-v2-emit? true
                :dsa-provider deterministic-mldsa65-provider
                :principal-id pid
                :sig-alg :mldsa65
                :mldsa65-pk-hex pk-hex
                :mldsa65-privkey-bytes (:private-key kp)}}))))

(defn- handle-cmd-v2
  [node cmd-map]
  (let [pqc-info (when-not (:pqc-opts node) (derive-mldsa65-pqc (:privkey node)))
        signer (or (:mldsa65-signer node) (:signer pqc-info))
        pqc-opts (or (:pqc-opts node) (:opts pqc-info))]
    (hub-dispatch/handle-command (:state node) cmd-map (:privkey node)
                                 (cond-> (merge {:envelope-v2-emit? true
                                                 :dsa-provider deterministic-mldsa65-provider}
                                                pqc-opts)
                                   signer (assoc :mldsa65-signer signer)))))

(defn- wrap-env-v2
  [node raw-env]
  (if (and (map? raw-env) (not= 2 (:v raw-env)) (map? (:event raw-env)))
    (let [signer (or (:mldsa65-signer node) (:signer (derive-mldsa65-pqc (:privkey node))))
          w (core-mesh/wrap-agent-event-detailed (:event raw-env)
                                                 (:pubkey node)
                                                 (:privkey node)
                                                 (:dac raw-env)
                                                 {:envelope-v2-emit? true
                                                  :dsa-provider deterministic-mldsa65-provider
                                                  :mldsa65-signer signer})]
      (if (= :v2 (:wire-version w)) (:envelope w) raw-env))
    raw-env))

(defn- make-light-node
  "Creates a real `bitecho.light-node.core` light-node instance with deterministic Ed25519 + ML-DSA-65
   keypairs and production default `BIP-030` defense policy (`:ban-threshold 10`)."
  [seed-str subnet-id subscribed-subnets initial-balance epoch]
  (let [kp (crypto/generate-keypair seed-str)
        pk-hex (basalt/bytes->hex (:public kp))
        pqc-info (derive-mldsa65-pqc (:private kp))
        signer (:signer pqc-info)
        st (-> (hub-persistence/init-light-state {:pubkey-hex pk-hex
                                                  :principal-id (:principal-id signer)
                                                  :sig-alg :mldsa65}
                                                 {:epoch epoch
                                                  :subnet-id subnet-id
                                                  :subscribed-subnets subscribed-subnets
                                                  :autonomous? true})
               (assoc :subnet-id subnet-id
                      :subscribed-subnets (set subscribed-subnets)
                      :defense (defense/init-defense-state)
                      :account {:balance (long initial-balance)
                                :spendable (long initial-balance)}))]
    {:kp kp
     :pubkey pk-hex
     :privkey (:private kp)
     :mldsa65-signer signer
     :pqc-opts (:opts pqc-info)
     :state st}))

(defn- init-unified-subnets
  "Initializes 3 real `bitecho.core.subnet` instances (`root/protocol`, `root/inc`, `root/ecosystem`),
   tests real `:allowlist` admission for a non-cold allowlisted steward (`member-pk`), AND tests
   fail-closed `:not-in-allowlist` rejection for an outsider (`outsider-pk`) on permissioned subnets."
  [steward-pks outsider-pk]
  (let [anchors (set steward-pks)
        cold-pk (first steward-pks)
        member-pk (second steward-pks)
        specs [{:id "root/protocol" :mode :permissioned :admission :allowlist :pointers :leader-election}
               {:id "root/inc" :mode :permissioned :admission :allowlist :pointers :leader-election}
               {:id "root/ecosystem" :mode :permissionless :admission :open :pointers :gossip-crdt}]]
    (reduce
     (fn [{:keys [instances admitted outsider-rejected defects]} {:keys [id mode admission pointers]}]
       (let [base {:subnet/id id
                   :subnet/parent-id "global"
                   :subnet/gate {:gate/mode mode
                                 :gate/admission admission
                                 :gate/trust-anchors anchors
                                 :gate/governance {:governance/type :cold-key-or-quorum
                                                   :cold-pubkey cold-pk
                                                   :threshold 2}}
                   :subnet/path-acl [{:pattern "subnet/policy" :principal {:type :governance}}
                                     {:pattern "plans/*" :principal {:type :allowlist}}]
                   :subnet/economy {:economy/mode :none
                                    :economy/burn-floor 0
                                    :economy/settlement-take-bps 0}
                   :subnet/replication {:replication/pointers pointers
                                        :replication/blobs :eager-push}}
             policy (assoc base :subnet/genesis-policy-cid (subnet/policy-cid base))
             res (subnet/init-subnet-instance policy {:node-id cold-pk
                                                      :all-nodes anchors
                                                      :now-ms 1000})]
         (if-not (:ok? res)
           {:instances instances
            :admitted admitted
            :outsider-rejected outsider-rejected
            :defects (conj defects {:stage :init-subnet :subnet id :error (:error res)})}
           (let [inst (:instance res)
                 ;; Test non-cold allowlisted member (exercises :allowlist branch, not cold-key bypass!)
                 member-gate (subnet/check-gate-admission policy inst {:sender member-pk :now-ms 1000})
                 outsider-gate (when (= mode :permissioned)
                                 (subnet/check-gate-admission policy inst {:sender outsider-pk :now-ms 1000}))
                 outsider-blocked? (and (some? outsider-gate) (not (:admitted? outsider-gate)))]
             {:instances (assoc instances id inst)
              :admitted (if (:admitted? member-gate) (inc admitted) admitted)
              :outsider-rejected (if outsider-blocked? (inc outsider-rejected) outsider-rejected)
              :defects (cond-> defects
                         (not (:admitted? member-gate))
                         (conj {:stage :subnet-gate-member :subnet id :error (:error member-gate)})
                         (and (= mode :permissioned) (not outsider-blocked?))
                         (conj {:stage :subnet-gate-outsider :subnet id :error :outsider-unexpectedly-admitted}))}))))
     {:instances {} :admitted 0 :outsider-rejected 0 :defects []}
     specs)))

(defn- route-envelopes
  "Pure deterministic in-memory gossip router delivering outgoing `:net-envelopes` from one
   real `bitecho.light-node.core` light node to all other peer light nodes."
  [nodes sender-key envelopes]
  (reduce
   (fn [acc-nodes env]
     (let [sender-pk (get-in acc-nodes [sender-key :pubkey])]
       (reduce-kv
        (fn [m k node]
          (if (or (= k sender-key) (= (:pubkey node) sender-pk))
            m
            (let [res (hub-dispatch/handle-wire-payload (:state node) env (:privkey node))
                  m' (assoc m k (assoc node :state (:state res)))
                  out-envs (hub-common/fx-envelopes res)]
              (if (seq out-envs)
                (route-envelopes m' k (mapv #(wrap-env-v2 node %) out-envs))
                m'))))
        acc-nodes
        acc-nodes)))
   nodes
   envelopes))

(defn- exercise-dynamic-circle-evolution
  "Exercises mid-simulation network evolution: dynamically creates and verifies a new child
   circle (`root/ecosystem/cohort-1`) under `root/ecosystem` using real `bitecho.core.circle`."
  [seed]
  (let [kp (crypto/generate-keypair (str "fn-evo-steward-" seed))
        pk (circle/normalize-spki-pubkey (basalt/bytes->hex (:public kp)))
        signer {:pubkey pk :privkey (:private kp)}
        net-uri "ws3.bitecho.org"
        gen-cid "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        cid-fn (fn [s] (basalt/bytes->hex (crypto/sha256 (.getBytes s "UTF-8"))))
        ret {:max-entries 256 :max-bytes 4194304 :rotate-every-entries 64 :ttl-epochs 26280}
        stor {:bytes-at-rest 2048 :cache-incentive :free-self-hosted :payer-pubkey pk :fee-ech 0}
        parent-desc (circle/create-entity-descriptor
                     {:network-uri net-uri
                      :network-genesis-cid gen-cid
                      :entity-kind :circle
                      :visibility :public
                      :path "root/ecosystem"
                      :owner-multisig {:threshold 1 :pubkeys [pk]}
                      :members {pk #{:steward :delegate}}
                      :purpose-cid (cid-fn "eco")
                      :consent-round-cid (cid-fn "eco-consent")
                      :retention-policy ret
                      :storage-accounting stor
                      :custody-bucket :ecosystem
                      :issued-epoch 0
                      :expires-epoch 26280}
                     [signer])
        child-desc (circle/create-entity-descriptor
                    {:network-uri net-uri
                     :network-genesis-cid gen-cid
                     :entity-kind :circle
                     :visibility :public
                     :path "root/ecosystem/cohort-1"
                     :parent-path "root/ecosystem"
                     :owner-multisig {:threshold 1 :pubkeys [pk]}
                     :members {pk #{:steward :delegate}}
                     :purpose-cid (cid-fn "cohort-1")
                     :consent-round-cid (cid-fn "cohort-1-consent")
                     :retention-policy ret
                     :storage-accounting stor
                     :custody-bucket :ecosystem
                     :issued-epoch 6
                     :expires-epoch 26280}
                    [signer]
                    {:parent-signers [signer]})
        v-child (circle/verify-entity-descriptor
                 child-desc
                 {:network-uri net-uri
                  :network-genesis-cid gen-cid
                  :current-epoch 6
                  :parent-descriptor parent-desc})]
    {:ok? (boolean (or (:ok? v-child) (:valid? v-child)))
     :error (:error v-child)}))

(defn run-full-network-genesis-sim
  "Runs the end-to-end Full-Network Genesis-to-Evolution simulation v2 across ALL real
   `bitecho` layers with Layer-1 validator fault injection + BIP-029 self-heal, Layer-2
   selectable steady-state/viral-wave WS3 vaults + permissioned outsider rejection +
   dynamic circle evolution, and Layer-3 6 real light nodes (including dynamic `:late-joiner`,
   fresh-source `hop=2` `:relay-loop-or-ttl` check, default `:ban-threshold 10` ban, and
   post-ban legitimate zero-burn relay proving zero impact)."
  [{:keys [seed epochs moltbook-cohort-size demand-regime]
    :or {seed 20261201
         epochs 12
         moltbook-cohort-size 6
         demand-regime :viral-wave}}]
  (let [;; -------------------------------------------------------------------------
        ;; Layer 1: Real 6-Validator Streamlet BFT + Fault Injection + BIP-029 Self-Heal
        ;; -------------------------------------------------------------------------
        cluster0 (bcs/init-cluster {:seed (str "full-net-" seed)
                                    :initial-balance 10000000})
        ;; Inject real validator downtime: `:ns1` offline across 3,000 ECH of finalized burns,
        ;; then brought back online to trigger real BIP-029 quorum-ledger self-heal!
        cluster1 (-> cluster0
                     (bcs/advance-epochs 4)
                     (bcs/take-offline :ns1)
                     (bcs/submit-burn 1000)
                     (bcs/advance-epochs 4)
                     (bcs/submit-burn 2000)
                     (bcs/advance-epochs 4)
                     (bcs/bring-online :ns1)
                     (bcs/advance-epochs 6))
        val-balances (bcs/account-balances cluster1)
        val-finalized (bcs/finalized-epochs cluster1)
        min-finalized (apply min (vals val-finalized))
        quorum-unanimous? (and (= 1 (count (set (vals val-balances))))
                               (= 9997000 (first (vals val-balances))))
        quorum-res (bcs/query-light-node-quorum cluster1 (str "fn-quorum-" seed))
        ln-quorum-ok? (true? (get-in quorum-res [:quorum :ok?]))

        ;; -------------------------------------------------------------------------
        ;; Layer 2: Real 42B Genesis WS3 Circles + Vaults + BIP-031 + Dynamic Evolution
        ;; -------------------------------------------------------------------------
        ws3-report (ws3/run-ws3-trial {:seed seed
                                       :topology :nested-4-circle-pooled
                                       :allocation-profile :pooled-viral-optimal
                                       :demand-regime demand-regime
                                       :epochs epochs
                                       :moltbook-cohort-size moltbook-cohort-size})
        evo-circle (exercise-dynamic-circle-evolution seed)

        ;; -------------------------------------------------------------------------
        ;; Layer 3: Real Light Nodes (`bitecho.light-node.core` + `BIP-030` defaults)
        ;; -------------------------------------------------------------------------
        subs ["root/protocol" "root/inc" "root/ecosystem"]
        nodes0 {:hub (make-light-node (str "fn-" seed "-hub") "root/protocol" subs 5000000 min-finalized)
                :outreach (make-light-node (str "fn-" seed "-outreach") "root/ecosystem" subs 2000000 min-finalized)
                :moltbook-user (make-light-node (str "fn-" seed "-moltbook") "root/ecosystem" subs 1000000 min-finalized)
                :merchant (make-light-node (str "fn-" seed "-merchant") "root/inc" subs 1000000 min-finalized)
                :attacker (make-light-node (str "fn-" seed "-attacker") "root/ecosystem" subs 100000 min-finalized)}
        subnets-res (init-unified-subnets [(get-in nodes0 [:hub :pubkey])
                                           (get-in nodes0 [:outreach :pubkey])
                                           (get-in nodes0 [:merchant :pubkey])]
                                          (get-in nodes0 [:attacker :pubkey]))

        ;; 3a. Real encrypted sealed channel handshake: `:outreach` -> `:moltbook-user`
        offer-res (handle-cmd-v2 (:outreach nodes0)
                                 {"cmd" "offer"
                                  "peer" (get-in nodes0 [:moltbook-user :pubkey])
                                  "subnet_id" "root/ecosystem"})
        nodes1 (-> (assoc-in nodes0 [:outreach :state] (:state offer-res))
                   (route-envelopes :outreach (hub-common/fx-envelopes offer-res)))
        sess-id (first (keys (get-in nodes1 [:outreach :state :sessions])))
        nodes2 (if (= "open" (get-in nodes1 [:outreach :state :sessions sess-id :state]))
                 nodes1
                 (let [acc-res (handle-cmd-v2 (:moltbook-user nodes1)
                                              {"cmd" "accept"
                                               "session_id" sess-id})]
                   (-> (assoc-in nodes1 [:moltbook-user :state] (:state acc-res))
                       (route-envelopes :moltbook-user (hub-common/fx-envelopes acc-res)))))
        channel-open? (= "open" (get-in nodes2 [:outreach :state :sessions sess-id :state]))

        ;; 3b. Real encrypted sealed messages: `:outreach` -> `:moltbook-user` (2 messages)
        nodes3 (reduce
                (fn [ns i]
                  (let [send-res (handle-cmd-v2 (:outreach ns)
                                                {"cmd" "send"
                                                 "session_id" sess-id
                                                 "text" (str "Welcome to Bitecho Moltbook cohort #" i)})]
                    (-> (assoc-in ns [:outreach :state] (:state send-res))
                        (route-envelopes :outreach (hub-common/fx-envelopes send-res)))))
                nodes2
                (range 1 3))
        sealed-delivered (count (get-in nodes3 [:moltbook-user :state :inbox]))

        ;; 3c. Dynamic evolution: onboard a new `:late-joiner` light node mid-run, then broadcast
        nodes3b (assoc nodes3 :late-joiner
                       (make-light-node (str "fn-" seed "-late-joiner") "root/ecosystem" subs 500000 min-finalized))
        bcast-res (handle-cmd-v2 (:outreach nodes3b)
                                 {"cmd" "broadcast"
                                  "subnet_id" "root/ecosystem"
                                  "text" "Genesis WS3 Ecosystem Circle Live"})
        nodes4 (-> (assoc-in nodes3b [:outreach :state] (:state bcast-res))
                   (route-envelopes :outreach (hub-common/fx-envelopes bcast-res)))
        bcast-delivered (+ (count (get-in nodes4 [:moltbook-user :state :broadcast-inbox]))
                           (count (get-in nodes4 [:merchant :state :broadcast-inbox]))
                           (count (get-in nodes4 [:late-joiner :state :broadcast-inbox])))

        ;; 3d. Pre-attack legit zero-burn `:p2p-hub-relay` through `:hub`'s full `handle-wire-payload`
        legit-relay-env (wrap-env-v2
                         (:moltbook-user nodes4)
                         (hub-messaging/build-p2p-hub-relay-envelope
                          (get-in nodes4 [:moltbook-user :pubkey])
                          (get-in nodes4 [:moltbook-user :privkey])
                          {:target-pubkey (get-in nodes4 [:merchant :pubkey])
                           :subnet-id "root/ecosystem"
                           :session-id "relay-leg-1"
                           :sealed-envelope {:type :sealed-message :session-id "relay-leg-1" :ciphertext "hello-merchant"}}))
        hub-legit-pre (hub-dispatch/handle-wire-payload
                       (get-in nodes4 [:hub :state])
                       legit-relay-env
                       (get-in nodes4 [:hub :privkey]))
        pre-relay-ok? (and (= 1 (count (hub-common/fx-envelopes hub-legit-pre)))
                           (= 1 (:hop-count (first (hub-common/fx-envelopes hub-legit-pre)))))

        ;; 3e. Adversarial light node attacks `:hub` (default `:ban-threshold 10`):
        ;;     - Fresh source `203.0.113.88` sends `hop=2` -> exercises Step 4 `:relay-loop-or-ttl` (M4)!
        ;;     - Persistent attacker `203.0.113.99` sends oversize (+3) + 2x forged link-bind (+4+4 = 11 >= 10 -> :ban)!
        atk-pk (get-in nodes4 [:attacker :pubkey])
        atk-priv (get-in nodes4 [:attacker :privkey])
        merch-pk (get-in nodes4 [:merchant :pubkey])
        atk-hop2 (assoc (:value (fressian/decode-wire-bounded
                                 (get-in (hub-messaging/build-p2p-hub-relay-envelope
                                          atk-pk
                                          atk-priv
                                          {:subnet-id "root/ecosystem"
                                           :session-id "atk-hop2"
                                           :target-pubkey merch-pk
                                           :sealed-envelope {:type :sealed-message :ciphertext "loop"}})
                                         [:event :message :payload])
                                 :local-persistence))
                        :hop-count 2)
        r-hop2 (hub-dispatch/handle-wire-p2p-hub-relay-guarded (:state hub-legit-pre) atk-hop2 (get-in nodes4 [:hub :privkey])
                                                               {:source-ip "203.0.113.88" :raw-bytes-len 512 :now-ms 10040})
        hop2-loop-reason? (= :relay-loop-or-ttl (get-in r-hop2 [:defense-decision :reason]))
        atk-forged-bind {:type :p2p-link-bind
                         :session-id "nonexistent"
                         :sender atk-pk
                         :signature "0000"
                         :source-ip "203.0.113.99"
                         :now-ms 10100}
        r-atk1 (hub-dispatch/handle-wire-p2p-hub-relay-guarded (:state r-hop2) atk-hop2 (get-in nodes4 [:hub :privkey])
                                                               {:source-ip "203.0.113.99" :raw-bytes-len 32768 :now-ms 10050})
        r-atk2 (hub-dispatch/handle-wire-p2p-link-bind (:state r-atk1) atk-forged-bind)
        r-atk3 (hub-dispatch/handle-wire-p2p-link-bind (:state r-atk2) (assoc atk-forged-bind :now-ms 10120))
        r-atk4 (hub-dispatch/handle-wire-p2p-link-bind (:state r-atk3) (assoc atk-forged-bind :now-ms 10140))
        atk-rejected (long (get-in r-atk4 [:state :diagnostics :p2p-relay-defense-rejected] 0))
        atk-banned? (= :ban (get-in r-atk4 [:defense-decision :action]))

        ;; 3f. Post-ban legit zero-burn `:p2p-hub-relay` (fresh envelope, distinct from pre-ban to pass anti-replay!)
        legit-relay-env-2 (wrap-env-v2
                           (:moltbook-user nodes4)
                           (hub-messaging/build-p2p-hub-relay-envelope
                            (get-in nodes4 [:moltbook-user :pubkey])
                            (get-in nodes4 [:moltbook-user :privkey])
                            {:target-pubkey (get-in nodes4 [:merchant :pubkey])
                             :subnet-id "root/ecosystem"
                             :session-id "relay-leg-2"
                             :sealed-envelope {:type :sealed-message :session-id "relay-leg-2" :ciphertext "hello-merchant-post-ban"}}))
        hub-legit-post (hub-dispatch/handle-wire-payload
                        (:state r-atk4)
                        legit-relay-env-2
                        (get-in nodes4 [:hub :privkey]))
        post-relay-ok? (and (= 1 (count (hub-common/fx-envelopes hub-legit-post)))
                            (= 1 (:hop-count (first (hub-common/fx-envelopes hub-legit-post)))))
        zero-burn-forwarded (+ (if pre-relay-ok? 1 0) (if post-relay-ok? 1 0))

        ;; Aggregate ALL real protocol defects across Layers 1, 2, AND 3 (L8)
        defects (vec (concat (:protocol-defects ws3-report)
                             (:defects subnets-res)
                             (when-not (:ok? evo-circle)
                               [{:stage :circle-evolution :error (:error evo-circle)}])
                             (when-not quorum-unanimous?
                               [{:stage :validator-quorum :error :validator-balance-divergence :balances val-balances}])
                             (when-not ln-quorum-ok?
                               [{:stage :light-node-quorum :error (:error quorum-res)}])
                             (when-not channel-open?
                               [{:stage :layer3-sealed-channel :error :channel-not-open}])
                             (when (not= 2 sealed-delivered)
                               [{:stage :layer3-sealed-delivery :error :incomplete-delivery :count sealed-delivered}])
                             (when (not= 3 bcast-delivered)
                               [{:stage :layer3-broadcast :error :incomplete-fanout :count bcast-delivered}])
                             (when-not hop2-loop-reason?
                               [{:stage :layer3-hop-ceiling :error :hop2-not-caught-at-step4}])
                             (when-not (and pre-relay-ok? post-relay-ok?)
                               [{:stage :layer3-relay-liveness :error :legit-relay-impacted}])))]
    {:ok? (and (empty? defects)
               (pos? min-finalized)
               quorum-unanimous?
               ln-quorum-ok?
               (:conservation-ok-all-epochs? ws3-report)
               (= 3 (count (:instances subnets-res)))
               (:ok? evo-circle)
               channel-open?
               (= 2 sealed-delivered)
               (= 3 bcast-delivered)
               (= 2 zero-burn-forwarded)
               hop2-loop-reason?
               (= 5 atk-rejected)
               atk-banned?)
     :seed seed
     :demand-regime demand-regime
     :epochs epochs
     :finalized-epoch min-finalized
     :validator-quorum-unanimous? quorum-unanimous?
     :validator-fault-healed-balance (first (vals val-balances))
     :light-node-quorum-verified? ln-quorum-ok?
     :conservation-ok-all-epochs? (:conservation-ok-all-epochs? ws3-report)
     :ws3-final-vault-balances (:final-vault-balances ws3-report)
     :ws3-composite-score (:composite-score ws3-report)
     :unified-subnets-active (count (:instances subnets-res))
     :subnet-gate-admitted (:admitted subnets-res)
     :subnet-outsiders-rejected (:outsider-rejected subnets-res)
     :dynamic-circle-verified? (:ok? evo-circle)
     :faucet-transfer-blocked (:faucet-transfer-blocked ws3-report)
     :faucet-protocol-ops-allowed (:faucet-protocol-ops-allowed ws3-report)
     :sealed-channel-established? channel-open?
     :sealed-messages-delivered sealed-delivered
     :broadcasts-delivered bcast-delivered
     :zero-burn-relays-forwarded zero-burn-forwarded
     :post-ban-legit-relay-ok? post-relay-ok?
     :hop2-loop-reason-verified? hop2-loop-reason?
     :attacker-frames-rejected atk-rejected
     :attacker-banned? atk-banned?
     :protocol-defects defects}))
