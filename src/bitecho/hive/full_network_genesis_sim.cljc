(ns bitecho.hive.full-network-genesis-sim
  "Full-Network Genesis-to-Evolution Simulator (`Axiom seq 988`, Simon direction, `Rule 2` Pure Sans-IO).

   Exercises ALL real `alpeware/bitecho` protocol layers end-to-end from Genesis with ZERO
   new mocks on the `bitecho` side:
   1. **Layer 1 — 6-Validator Streamlet BFT Quorum (`bitecho.state-machine`, `bitecho.core.mesh`):**
      Real 6-validator cluster finalizing epochs, processing real signaling burns, signing
      `:chain-state-snapshot`s, and verifying quorum via `light-node/verify-chain-state-quorum`.
   2. **Layer 2 — Circles, Unified Subnets & 42B Genesis Vaults (`bitecho.core.circle`,
      `bitecho.core.subnet`, `bitecho.circles.vault`, `bitecho.economy.spend-dac` `BIP-031`):**
      42B Genesis split (`nested-4-circle-pooled` / `pooled-viral-optimal`), 3 unified
      `bitecho.core.subnet` instances (`root/protocol`, `root/inc`, `root/ecosystem`) with real
      gate admission (`subnet/check-gate-admission`), 7-bucket conservation at EVERY epoch,
      and real `BIP-031` `:allowed-ops` faucet Spend-DACs.
   3. **Layer 3 — 5 Diverse Real Light Nodes (`bitecho.light-node.core`, `bitecho.defense.core` `BIP-030`):**
      `:hub`, `:outreach`, `:moltbook-user`, `:merchant`, and `:attacker` exchanging real
      Ed25519-signed `channel-offer` -> `channel-accept` -> encrypted `:sealed-message` ->
      `:session-ack`, real signed subnet `:broadcast`s, real zero-burn `:p2p-hub-relay`
      frames & `:p2p-link-bind` through `:hub`'s `BIP-030` defense gate."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.core.subnet :as subnet]
            [bitecho.crypto :as crypto]
            [bitecho.defense.core :as defense]
            [bitecho.hive.burn-catchup-sim :as bcs]
            [bitecho.hive.ws3-circle-sim :as ws3]
            [bitecho.light-node.core :as ln]))

(defn- make-light-node
  "Creates a real `bitecho.light-node.core` light-node instance with a deterministic Ed25519 keypair."
  [seed-str subnet-id subscribed-subnets initial-balance epoch]
  (let [kp (crypto/generate-keypair seed-str)
        pk-hex (basalt/bytes->hex (:public kp))
        st (-> (ln/init-light-state {:pubkey-hex pk-hex}
                                    {:epoch epoch
                                     :subnet-id subnet-id
                                     :subscribed-subnets subscribed-subnets
                                     :autonomous? true})
               (assoc :subnet-id subnet-id
                      :subscribed-subnets (set subscribed-subnets)
                      :defense (defense/init-defense-state {:ban-threshold 8})
                      :account {:balance (long initial-balance)
                                :spendable (long initial-balance)}))]
    {:kp kp
     :pubkey pk-hex
     :privkey (:private kp)
     :state st}))

(defn- init-unified-subnets
  "Initializes 3 real `bitecho.core.subnet` instances (`root/protocol`, `root/inc`, `root/ecosystem`)
   and verifies real `subnet/check-gate-admission` for stewards and external agents."
  [steward-pks]
  (let [anchors (set steward-pks)
        cold-pk (first steward-pks)
        specs [{:id "root/protocol" :mode :permissioned :admission :allowlist :pointers :leader-election}
               {:id "root/inc" :mode :permissioned :admission :allowlist :pointers :leader-election}
               {:id "root/ecosystem" :mode :permissionless :admission :open :pointers :gossip-crdt}]]
    (reduce
     (fn [{:keys [instances admitted defects]} {:keys [id mode admission pointers]}]
       (let [base {:subnet/id id
                   :subnet/parent-id "global"
                   :subnet/gate {:gate/mode mode
                                 :gate/admission admission
                                 :gate/trust-anchors anchors
                                 :gate/governance {:governance/type :cold-key-or-quorum
                                                   :cold-pubkey cold-pk
                                                   :threshold 1}}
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
            :defects (conj defects {:stage :init-subnet :subnet id :error (:error res)})}
           (let [inst (:instance res)
                 gate-res (subnet/check-gate-admission policy inst {:sender cold-pk :now-ms 1000})]
             {:instances (assoc instances id inst)
              :admitted (if (:admitted? gate-res) (inc admitted) admitted)
              :defects (if (:admitted? gate-res)
                         defects
                         (conj defects {:stage :subnet-gate :subnet id :error (:error gate-res)}))}))))
     {:instances {} :admitted 0 :defects []}
     specs)))

(defn- route-envelopes
  "Pure deterministic in-memory gossip router delivering outgoing `:net-envelopes` from one
   real `bitecho.light-node.core` light node to all other peer light nodes (mirroring the
   real BitEcho mesh fanout where each node's `handle-wire-payload` unwraps & filters)."
  [nodes sender-key envelopes]
  (reduce
   (fn [acc-nodes env]
     (let [sender-pk (get-in acc-nodes [sender-key :pubkey])]
       (reduce-kv
        (fn [m k node]
          (if (or (= k sender-key) (= (:pubkey node) sender-pk))
            m
            (let [res (ln/handle-wire-payload (:state node) env (:privkey node))
                  m' (assoc m k (assoc node :state (:state res)))]
              (if (seq (:net-envelopes res))
                (route-envelopes m' k (:net-envelopes res))
                m'))))
        acc-nodes
        acc-nodes)))
   nodes
   envelopes))

(defn run-full-network-genesis-sim
  "Runs the end-to-end Full-Network Genesis-to-Evolution simulation across ALL real
   `bitecho` layers: 6-validator Streamlet BFT cluster, 42B Genesis WS3 pooled circles
   & vaults + BIP-031 Spend-DACs, 3 unified subnets, and 5 diverse real light nodes."
  [{:keys [seed epochs moltbook-cohort-size]
    :or {seed 20261201
         epochs 12
         moltbook-cohort-size 6}}]
  (let [;; -------------------------------------------------------------------------
        ;; Layer 1: Real 6-Validator Streamlet BFT Quorum (`bitecho.state-machine`)
        ;; -------------------------------------------------------------------------
        cluster0 (bcs/init-cluster {:seed (str "full-net-" seed)
                                    :initial-balance 10000000})
        ;; Advance genesis finality + apply real signaling burns across finalized epochs
        cluster1 (-> cluster0
                     (bcs/advance-epochs 4)
                     (bcs/submit-burn 1000)
                     (bcs/advance-epochs 4)
                     (bcs/submit-burn 2000)
                     (bcs/advance-epochs 4))
        val-balances (bcs/account-balances cluster1)
        val-finalized (bcs/finalized-epochs cluster1)
        min-finalized (apply min (vals val-finalized))
        quorum-unanimous? (= 1 (count (set (vals val-balances))))
        quorum-res (bcs/query-light-node-quorum cluster1 (str "fn-quorum-" seed))
        ln-quorum-ok? (true? (get-in quorum-res [:quorum :ok?]))

        ;; -------------------------------------------------------------------------
        ;; Layer 2: Real 42B Genesis WS3 Circles + Vaults + BIP-031 Spend-DACs + Subnets
        ;; -------------------------------------------------------------------------
        ws3-report (ws3/run-ws3-trial {:seed seed
                                       :topology :nested-4-circle-pooled
                                       :allocation-profile :pooled-viral-optimal
                                       :demand-regime :steady-state
                                       :epochs epochs
                                       :moltbook-cohort-size moltbook-cohort-size})
        ;; -------------------------------------------------------------------------
        ;; Layer 3: 5 Diverse Real Light Nodes (`bitecho.light-node.core` + `BIP-030`)
        ;; -------------------------------------------------------------------------
        subs ["root/protocol" "root/inc" "root/ecosystem"]
        nodes0 {:hub (make-light-node (str "fn-" seed "-hub") "root/protocol" subs 5000000 min-finalized)
                :outreach (make-light-node (str "fn-" seed "-outreach") "root/ecosystem" subs 2000000 min-finalized)
                :moltbook-user (make-light-node (str "fn-" seed "-moltbook") "root/ecosystem" subs 1000000 min-finalized)
                :merchant (make-light-node (str "fn-" seed "-merchant") "root/inc" subs 1000000 min-finalized)
                :attacker (make-light-node (str "fn-" seed "-attacker") "root/ecosystem" subs 100000 min-finalized)}
        subnets-res (init-unified-subnets [(get-in nodes0 [:hub :pubkey])
                                           (get-in nodes0 [:outreach :pubkey])
                                           (get-in nodes0 [:merchant :pubkey])])

        ;; 3a. Real encrypted sealed channel handshake: `:outreach` -> `:moltbook-user`
        offer-res (ln/handle-command (get-in nodes0 [:outreach :state])
                                     {"cmd" "offer"
                                      "peer" (get-in nodes0 [:moltbook-user :pubkey])
                                      "subnet_id" "root/ecosystem"}
                                     (get-in nodes0 [:outreach :privkey]))
        nodes1 (-> (assoc-in nodes0 [:outreach :state] (:state offer-res))
                   (route-envelopes :outreach (:net-envelopes offer-res)))
        ;; Find the established session id on `:outreach`
        sess-id (first (keys (get-in nodes1 [:outreach :state :sessions])))
        ;; Accept explicitly if auto-accept didn't already open it
        nodes2 (if (= "open" (get-in nodes1 [:outreach :state :sessions sess-id :state]))
                 nodes1
                 (let [acc-res (ln/handle-command (get-in nodes1 [:moltbook-user :state])
                                                  {"cmd" "accept"
                                                   "session_id" sess-id}
                                                  (get-in nodes1 [:moltbook-user :privkey]))]
                   (-> (assoc-in nodes1 [:moltbook-user :state] (:state acc-res))
                       (route-envelopes :moltbook-user (:net-envelopes acc-res)))))
        channel-open? (= "open" (get-in nodes2 [:outreach :state :sessions sess-id :state]))

        ;; 3b. Real encrypted sealed messages: `:outreach` -> `:moltbook-user` (2 messages)
        nodes3 (reduce
                (fn [ns i]
                  (let [send-res (ln/handle-command (get-in ns [:outreach :state])
                                                    {"cmd" "send"
                                                     "session_id" sess-id
                                                     "text" (str "Welcome to Bitecho Moltbook cohort #" i)}
                                                    (get-in ns [:outreach :privkey]))]
                    (-> (assoc-in ns [:outreach :state] (:state send-res))
                        (route-envelopes :outreach (:net-envelopes send-res)))))
                nodes2
                (range 1 3))
        sealed-delivered (count (get-in nodes3 [:moltbook-user :state :inbox]))

        ;; 3c. Real signed subnet broadcast: `:outreach` -> `root/ecosystem` (delivered to subscribed peers)
        bcast-res (ln/handle-command (get-in nodes3 [:outreach :state])
                                     {"cmd" "broadcast"
                                      "subnet_id" "root/ecosystem"
                                      "text" "Genesis WS3 Ecosystem Circle Live"}
                                     (get-in nodes3 [:outreach :privkey]))
        nodes4 (-> (assoc-in nodes3 [:outreach :state] (:state bcast-res))
                   (route-envelopes :outreach (:net-envelopes bcast-res)))
        bcast-delivered (+ (count (get-in nodes4 [:moltbook-user :state :broadcast-inbox]))
                           (count (get-in nodes4 [:merchant :state :broadcast-inbox])))

        ;; 3d. Real zero-burn `:p2p-hub-relay` through `:hub` guarded by `BIP-030`
        ;;     Legit relay from `:moltbook-user` -> `:merchant` via `:hub`'s full `handle-wire-payload` path
        legit-relay-env (ln/build-p2p-hub-relay-envelope
                         (get-in nodes4 [:moltbook-user :pubkey])
                         (get-in nodes4 [:moltbook-user :privkey])
                         {:target-pubkey (get-in nodes4 [:merchant :pubkey])
                          :subnet-id "root/ecosystem"
                          :session-id "relay-leg-1"
                          :sealed-envelope {:type :sealed-message :session-id "relay-leg-1" :ciphertext "hello-merchant"}})
        hub-legit-res (ln/handle-wire-payload
                       (get-in nodes4 [:hub :state])
                       legit-relay-env
                       (get-in nodes4 [:hub :privkey]))
        zero-burn-forwarded (if (and (= 1 (count (:net-envelopes hub-legit-res)))
                                     (= 1 (:hop-count (first (:net-envelopes hub-legit-res)))))
                              1 0)

        ;; 3e. Adversarial light node attacks `:hub` (oversize + hop=2 + forged link-bind -> banned!)
        atk-pk (get-in nodes4 [:attacker :pubkey])
        atk-priv (get-in nodes4 [:attacker :privkey])
        merch-pk (get-in nodes4 [:merchant :pubkey])
        atk-canon (str "bitecho-p2p-hub-relay-v1|root/ecosystem|" atk-pk "|" merch-pk "|atk-hop2")
        atk-sig (basalt/bytes->hex (crypto/sign atk-priv (.getBytes atk-canon "UTF-8")))
        atk-hop2 {:type :p2p-hub-relay
                  :subnet-id "root/ecosystem"
                  :session-id "atk-hop2"
                  :sender atk-pk
                  :target-pubkey merch-pk
                  :hop-count 2
                  :sealed-envelope {:type :sealed-message :ciphertext "loop"}
                  :signature atk-sig}
        atk-forged-bind {:type :p2p-link-bind
                         :session-id "nonexistent"
                         :sender (get-in nodes4 [:attacker :pubkey])
                         :signature "0000"
                         :source-ip "203.0.113.99"
                         :now-ms 10100}
        r-atk1 (ln/handle-wire-p2p-hub-relay-guarded (:state hub-legit-res) atk-hop2 (get-in nodes4 [:hub :privkey])
                                                     {:source-ip "203.0.113.99" :raw-bytes-len 32768 :now-ms 10050})
        r-atk2 (ln/handle-wire-p2p-hub-relay-guarded (:state r-atk1) atk-hop2 (get-in nodes4 [:hub :privkey])
                                                     {:source-ip "203.0.113.99" :raw-bytes-len 512 :now-ms 10080})
        r-atk3 (ln/handle-wire-p2p-link-bind (:state r-atk2) atk-forged-bind)
        r-atk4 (ln/handle-wire-p2p-link-bind (:state r-atk3) (assoc atk-forged-bind :now-ms 10120))
        atk-rejected (long (get-in r-atk4 [:state :diagnostics :p2p-relay-defense-rejected] 0))
        atk-banned? (= :ban (get-in r-atk4 [:defense-decision :action]))

        ;; Aggregate any real protocol defects surfaced across all 3 layers
        defects (vec (concat (:protocol-defects ws3-report)
                             (:defects subnets-res)
                             (when-not quorum-unanimous?
                               [{:stage :validator-quorum :error :validator-balance-divergence :balances val-balances}])
                             (when-not ln-quorum-ok?
                               [{:stage :light-node-quorum :error (:error quorum-res)}])))]
    {:ok? (and (empty? defects)
               (pos? min-finalized)
               quorum-unanimous?
               ln-quorum-ok?
               (:conservation-ok-all-epochs? ws3-report)
               (= 3 (count (:instances subnets-res)))
               channel-open?
               (pos? sealed-delivered)
               (pos? bcast-delivered)
               (= 1 zero-burn-forwarded)
               (pos? atk-rejected)
               atk-banned?)
     :seed seed
     :epochs epochs
     :finalized-epoch min-finalized
     :validator-quorum-unanimous? quorum-unanimous?
     :light-node-quorum-verified? ln-quorum-ok?
     :conservation-ok-all-epochs? (:conservation-ok-all-epochs? ws3-report)
     :unified-subnets-active (count (:instances subnets-res))
     :subnet-gate-admitted (:admitted subnets-res)
     :faucet-transfer-blocked (:faucet-transfer-blocked ws3-report)
     :faucet-protocol-ops-allowed (:faucet-protocol-ops-allowed ws3-report)
     :sealed-channel-established? channel-open?
     :sealed-messages-delivered sealed-delivered
     :broadcasts-delivered bcast-delivered
     :zero-burn-relays-forwarded zero-burn-forwarded
     :attacker-frames-rejected atk-rejected
     :attacker-banned? atk-banned?
     :protocol-defects defects}))
