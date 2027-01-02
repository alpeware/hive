(ns bitecho.hive.scenarios.devnet-scenarios
  "Overnight 10-Scenario Hive In-Memory Verification Suite (`S1`–`S10`).
   Exercises real Bitecho Sans-IO reducers (`light-node.core`, `core.data`, `core.storage`,
   `core.delta`, `index.datalog`, `economy.spend-dac`, `economy.puzzle`, `economy.account`,
   `core.subnet`) across multiple in-memory light nodes + validator state so any divergence
   between in-memory execution and live devnet Mealy-agent runs is immediately visible."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.core.infra :as infra]
            [bitecho.core.storage :as storage]
            [bitecho.core.subnet :as subnet]
            [bitecho.crypto :as crypto]
            [bitecho.crypto.pqc :as pqc]
            [bitecho.economy.account :as account]
            [bitecho.fressian :as fressian]
            [bitecho.hub.common :as hub-common]
            [bitecho.hub.dispatch :as hub-dispatch]
            [bitecho.hub.economy :as hub-economy]
            [bitecho.hub.identity :as hub-identity]
            [bitecho.hub.persistence :as hub-persistence]
            [bitecho.hub.storage :as hub-storage]
            [bitecho.index.artifact-browser :as ab]
            [bitecho.index.datalog :as ridx]
            [bitecho.light-node.cli :as cli]
            [bitecho.primitive.blob :as data]
            [bitecho.primitive.envelope :as admit]
            [bitecho.primitive.pointer :as record]
            [bitecho.primitive.principal :as principal]
            [bitecho.rpc.pipeline :as pipeline]
            [bitecho.rpc.registry :as rpc-registry]
            [bitecho.rpc.service-gateway :as gw]
            [clojure.string :as str]))

;; =============================================================================
;; Shared In-Memory Multi-Node Harness
;; =============================================================================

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

(defn make-in-memory-node
  "Creates a deterministic in-memory Bitecho light node with Ed25519 + ML-DSA-65 keypairs,
   initial balance, and subscribed subnets."
  [node-name & [{:keys [seed subnet-id subscribed-subnets balance epoch directory-pubkey]
                 :or {subnet-id "bitecho.org/lab-01"
                      subscribed-subnets #{"bitecho.org/lab-01" "bitecho.org/dev" "global"}
                      balance 100000
                      epoch 10}}]]
  (let [kp (if seed (crypto/generate-keypair seed) (crypto/generate-keypair))
        pub-hex (str/lower-case (fressian/bytes->hex (:public kp)))
        priv-hex (str/lower-case (fressian/bytes->hex (:private kp)))
        pqc-info (derive-mldsa65-pqc (:private kp))
        signer (:signer pqc-info)
        st (-> (hub-persistence/init-light-state {:pubkey pub-hex
                                                  :principal-id (:principal-id signer)
                                                  :sig-alg :mldsa65}
                                                 (cond-> {:subnet-id subnet-id
                                                          :subscribed-subnets subscribed-subnets
                                                          :epoch epoch}
                                                   directory-pubkey (assoc :directory-pubkey directory-pubkey)))
               (assoc :read-index-ops ridx/read-index-ops
                      :account {:balance (long balance)
                                :spendable (long balance)
                                :nonce 0
                                :seq 0}))]
    {:name node-name
     :pubkey pub-hex
     :principal-id (:principal-id signer)
     :privkey (:private kp)
     :privkey-hex priv-hex
     :mldsa65-signer signer
     :pqc-opts (:opts pqc-info)
     :state st}))

(defn exec-cmd
  "Executes a Bitecho light-node command on `node`, returning `[updated-node result]`."
  [node cmd-map]
  (let [pqc-info (when-not (:pqc-opts node) (derive-mldsa65-pqc (:privkey node)))
        signer (or (:mldsa65-signer node) (:signer pqc-info))
        pqc-opts (or (:pqc-opts node) (:opts pqc-info))
        res (hub-dispatch/handle-command (:state node) cmd-map (:privkey node)
                                         (cond-> (merge {:envelope-v2-emit? true
                                                         :dsa-provider deterministic-mldsa65-provider}
                                                        pqc-opts)
                                           signer (assoc :mldsa65-signer signer)))]
    [(assoc node :state (:state res)) res]))

(defn- extract-transfer-from-envelope
  [tx-env]
  (let [inner-ev (or (get-in tx-env [:body :payload :event]) (:event tx-env))
        payload-bytes (or (get-in tx-env [:body :body :payload])
                          (get-in inner-ev [:message :payload]))
        decoded (when payload-bytes (fressian/decode-wire payload-bytes))]
    (or (:transfer decoded) decoded)))

(defn deliver-envelopes
  "Delivers wire envelopes emitted by a sender to `target-node` via `hub-dispatch/handle-wire-payload`,
   upgrading any autonomous reply `:net-envelopes` to Envelope v2."
  [target-node envelopes]
  (reduce (fn [[n evts] env]
            (let [r (hub-dispatch/handle-wire-payload (:state n) env (:privkey n))]
              [(assoc n :state (:state r))
               (into evts (hub-common/fx-stdout-events r))]))
          [target-node []]
          envelopes))

(defn envelope-subnet-id
  "Extracts the target subnet-id from a wire envelope (v2 or inner event), if present."
  [env]
  (let [inner-ev (or (get-in env [:body :payload :event]) (:event env) env)]
    (or (:subnet-id env)
        (:subnet env)
        (get-in env [:body :subnet])
        (:subnet-id inner-ev)
        (get-in inner-ev [:message :subnet-id])
        (get-in inner-ev [:pointer :pointer/subnet])
        (get-in env [:pointer :pointer/subnet]))))

(defn filter-envelopes-by-subscription
  "Pure Sans-IO subscription filter matching live relay subnet filtering (Lock 2, Rule 5).
   Drops envelopes whose target subnet is not in `subscribed-subnets`, emitting a counted
   `:diagnose` record `{:effect :diagnose :reason :not-subscribed :subnet-id ...}` for every drop."
  [subscribed-subnets envelopes]
  (let [subs (set subscribed-subnets)]
    (reduce (fn [acc env]
              (let [sub (envelope-subnet-id env)]
                (if (or (nil? sub) (contains? subs sub))
                  (update acc :delivered conj env)
                  (-> acc
                      (update :dropped inc)
                      (update :diagnostics conj {:effect :diagnose
                                                 :reason :not-subscribed
                                                 :subnet-id sub})))))
            {:delivered [] :dropped 0 :diagnostics []}
            envelopes)))

(defn deliver-envelopes-filtered
  "Delivers only envelopes matching `target-node`'s `:subscribed-subnets`, returning
   `[updated-node {:events [...] :dropped n :diagnostics [...]}]` with zero silent drops."
  [target-node envelopes]
  (let [subs (or (get-in target-node [:state :subscribed-subnets]) #{})
        {:keys [delivered dropped diagnostics]} (filter-envelopes-by-subscription subs envelopes)
        [n' evts] (deliver-envelopes target-node delivered)]
    [n' {:events evts :dropped dropped :diagnostics diagnostics}]))

;; =============================================================================
;; S1: Capability Publish + Resolve (BIP-034 Derived Datalog Index + Lock 2)
;; =============================================================================

(defn run-s1-capability-publish-resolve
  "S1 (Lock 2): Alpha publishes a capability on lab-01; subscribed Beta lists & resolves
   with 0 re-verify unpacks. Welcome-pub publishes on `bitecho.org/welcome-01`;
   unsubscribed Gamma drops all welcome-01 envelopes with counted `:not-subscribed`
   diagnostics and sees 0 capabilities (`missing-artifact`), then subscribes and resolves."
  []
  (let [alpha (make-in-memory-node :alpha {:seed "s1-alpha"})
        beta (make-in-memory-node :beta {:seed "s1-beta"})
        [alpha1 pub-res] (exec-cmd alpha {"cmd" "capability-publish"
                                          "subnet_id" "bitecho.org/lab-01"
                                          "capability_id" "s20261204-cap-01"
                                          "capability_type" "storage/blob-pinning"
                                          "price_echo" 25
                                          "burn_floor" 5
                                          "seq" 1})
        [beta1 _] (deliver-envelopes-filtered beta (hub-common/fx-envelopes pub-res))
        unpack-calls (atom 0)
        [beta2 list-res] (with-redefs [storage/unpack-capability-descriptor
                                       (fn [& _]
                                         (swap! unpack-calls inc)
                                         (throw (ex-info "Must not re-verify indexed capability!" {})))]
                           (exec-cmd beta1 {"cmd" "capability-list"
                                            "subnet_id" "bitecho.org/lab-01"
                                            "capability_type" "storage/blob-pinning"
                                            "max_price_echo" 50}))
        [_ resolve-res] (with-redefs [storage/unpack-capability-descriptor
                                      (fn [& _]
                                        (swap! unpack-calls inc)
                                        (throw (ex-info "Must not re-verify indexed capability!" {})))]
                          (exec-cmd beta2 {"cmd" "capability-resolve"
                                           "subnet_id" "bitecho.org/lab-01"
                                           "capability_id" "s20261204-cap-01"
                                           "provider" (:pubkey alpha1)}))
        subscribed-ok? (and (true? (hub-common/fx-reply pub-res "ok"))
                            (= 1 (hub-common/fx-reply list-res "count"))
                            (= "s20261204-cap-01" (get-in (hub-common/fx-reply list-res) ["capabilities" 0 "capability_id"]))
                            (true? (hub-common/fx-reply resolve-res "ok"))
                            (= "s20261204-cap-01" (get-in (hub-common/fx-reply resolve-res) ["descriptor" "capability_id"]))
                            (zero? @unpack-calls))
        ;; Lock 2: subscribe-only visibility on bitecho.org/welcome-01
        welcome-sub "bitecho.org/welcome-01"
        welcome-pub (make-in-memory-node :welcome-pub {:seed "s1-welcome-pub"
                                                       :subnet-id welcome-sub
                                                       :subscribed-subnets #{welcome-sub}})
        gamma (make-in-memory-node :gamma {:seed "s1-gamma"
                                           :subnet-id "global"
                                           :subscribed-subnets #{"global"}})
        [wpub1 wpub-res] (exec-cmd welcome-pub {"cmd" "capability-publish"
                                                "subnet_id" welcome-sub
                                                "capability_id" "sci-invite-kit-v1"
                                                "capability_type" "capability/research"
                                                "price_echo" 0
                                                "burn_floor" 0
                                                "seq" 1})
        w-envs (mapv #(if (= 2 (:v %)) % (assoc % :subnet-id welcome-sub)) (hub-common/fx-envelopes wpub-res))
        [gamma1 drop-info] (deliver-envelopes-filtered gamma w-envs)
        [gamma2 unsub-list] (exec-cmd gamma1 {"cmd" "capability-list"
                                              "subnet_id" welcome-sub})
        [gamma3 unsub-resolve] (exec-cmd gamma2 {"cmd" "capability-resolve"
                                                 "subnet_id" welcome-sub
                                                 "capability_id" "sci-invite-kit-v1"
                                                 "provider" (:pubkey wpub1)})
        unsub-hidden? (and (true? (hub-common/fx-reply wpub-res "ok"))
                           (= (count w-envs) (:dropped drop-info))
                           (pos? (:dropped drop-info))
                           (= 0 (hub-common/fx-reply unsub-list "count"))
                           (false? (hub-common/fx-reply unsub-resolve "ok")))
        ;; Gamma subscribes to welcome-01 and receives replicated envelopes -> resolves with 0 re-verify unpacks
        [gamma4 sub-res] (exec-cmd gamma3 {"cmd" "subscribe-subnets"
                                           "subnets" [welcome-sub]})
        [gamma5 post-info] (deliver-envelopes-filtered gamma4 w-envs)
        post-unpack-calls (atom 0)
        [gamma6 post-list] (with-redefs [storage/unpack-capability-descriptor
                                         (fn [& _]
                                           (swap! post-unpack-calls inc)
                                           (throw (ex-info "Must not re-verify indexed capability!" {})))]
                             (exec-cmd gamma5 {"cmd" "capability-list"
                                               "subnet_id" welcome-sub}))
        [_ post-resolve] (with-redefs [storage/unpack-capability-descriptor
                                       (fn [& _]
                                         (swap! post-unpack-calls inc)
                                         (throw (ex-info "Must not re-verify indexed capability!" {})))]
                           (exec-cmd gamma6 {"cmd" "capability-resolve"
                                             "subnet_id" welcome-sub
                                             "capability_id" "sci-invite-kit-v1"
                                             "provider" (:pubkey wpub1)}))
        post-sub-ok? (and (true? (hub-common/fx-reply sub-res "ok"))
                          (zero? (:dropped post-info))
                          (= 1 (hub-common/fx-reply post-list "count"))
                          (true? (hub-common/fx-reply post-resolve "ok"))
                          (= "sci-invite-kit-v1" (get-in (hub-common/fx-reply post-resolve) ["descriptor" "capability_id"]))
                          (zero? @post-unpack-calls))
        checks {:s1/subscribed-resolve subscribed-ok?
                :s1/unsubscribed-hidden unsub-hidden?
                :s1/post-subscribe-resolve post-sub-ok?}
        ok? (every? true? (vals checks))]
    {:scenario :S1
     :name "capability-publish-resolve"
     :ok? ok?
     :checks checks
     :evidence {:publish-cid (hub-common/fx-reply pub-res "cid")
                :list-count (hub-common/fx-reply list-res "count")
                :resolve-ok (hub-common/fx-reply resolve-res "ok")
                :unpack-reverify-calls @unpack-calls
                :unsubscribed-dropped (:dropped drop-info)
                :unsubscribed-diagnostics (:diagnostics drop-info)
                :unsubscribed-list-count (hub-common/fx-reply unsub-list "count")
                :post-subscribe-list-count (hub-common/fx-reply post-list "count")}}))

;; =============================================================================
;; S2: Spend DAC Lifecycle (Allowed Op PASS, Disallowed Op & Post-Revoke FAIL)
;; =============================================================================

(defn run-s2-spend-dac-lifecycle
  "S2: Issuer creates purpose-scoped Spend DAC (`allowed_ops: [\"transfer\"]`),
   holder executes allowed op (PASS), attempts disallowed op (FAIL closed),
   then issuer revokes DAC and subsequent spend fails closed."
  []
  (let [issuer (make-in-memory-node :issuer {:seed "s2-issuer" :balance 50000})
        holder (make-in-memory-node :holder {:seed "s2-holder" :balance 1000})
        [issuer1 issue-res] (exec-cmd issuer {"cmd" "spend-dac-issue"
                                              "dac_id" "s20261204-dac-01"
                                              "holder" (:pubkey holder)
                                              "cap" 5000
                                              "ttl_epochs" 100
                                              "allowed_ops" ["transfer"]})
        ;; Allowed op: transfer 1000 ECH signed by holder
        [issuer2 allow-res] (exec-cmd issuer1 {"cmd" "spend-dac-spend"
                                               "dac_id" "s20261204-dac-01"
                                               "op" "transfer"
                                               "recipient" (:pubkey holder)
                                               "amount" 1000
                                               "nonce" "n-allow-1"
                                               "holder_privkey_hex" (:privkey-hex holder)})
        ;; Disallowed op: storage-put MUST fail closed
        [issuer3 disallow-res] (exec-cmd issuer2 {"cmd" "spend-dac-spend"
                                                  "dac_id" "s20261204-dac-01"
                                                  "op" "storage-put"
                                                  "recipient" (:pubkey holder)
                                                  "amount" 100
                                                  "nonce" "n-disallow-1"
                                                  "holder_privkey_hex" (:privkey-hex holder)})
        ;; Over-cap spend MUST fail closed (remaining is 4000)
        [issuer4 overcap-res] (exec-cmd issuer3 {"cmd" "spend-dac-spend"
                                                 "dac_id" "s20261204-dac-01"
                                                 "op" "transfer"
                                                 "recipient" (:pubkey holder)
                                                 "amount" 4500
                                                 "nonce" "n-overcap-1"
                                                 "holder_privkey_hex" (:privkey-hex holder)})
        ;; Revoke DAC -> subsequent allowed op MUST fail closed
        [issuer5 revoke-res] (exec-cmd issuer4 {"cmd" "spend-dac-revoke"
                                                "dac_id" "s20261204-dac-01"})
        [_ post-rev-res] (exec-cmd issuer5 {"cmd" "spend-dac-spend"
                                            "dac_id" "s20261204-dac-01"
                                            "op" "transfer"
                                            "recipient" (:pubkey holder)
                                            "amount" 100
                                            "nonce" "n-post-rev-1"
                                            "holder_privkey_hex" (:privkey-hex holder)})
        ok? (and (true? (hub-common/fx-reply issue-res "ok"))
                 (true? (hub-common/fx-reply allow-res "ok"))
                 (= 1000 (hub-common/fx-reply allow-res "spent"))
                 (= 4000 (hub-common/fx-reply allow-res "remaining"))
                 (false? (hub-common/fx-reply disallow-res "ok"))
                 (false? (hub-common/fx-reply overcap-res "ok"))
                 (true? (hub-common/fx-reply revoke-res "ok"))
                 (false? (hub-common/fx-reply post-rev-res "ok")))]
    {:scenario :S2
     :name "spend-dac-lifecycle"
     :ok? ok?
     :evidence {:issue-ok (hub-common/fx-reply issue-res "ok")
                :allow-spent (hub-common/fx-reply allow-res "spent")
                :disallow-error (hub-common/fx-reply disallow-res "error")
                :overcap-error (hub-common/fx-reply overcap-res "error")
                :post-revoke-error (hub-common/fx-reply post-rev-res "error")}}))

;; =============================================================================
;; S3: Directory Register + Cold Lookup & Verify
;; =============================================================================

(defn run-s3-directory-register-cold-lookup
  "S3: Alpha registers nickname with PoP; directory authority signs descriptor;
   cold Beta (empty `:directory-cache`) verifies & looks up nickname."
  []
  (let [dir-kp (crypto/generate-keypair "s3-dir-authority")
        dir-pub (str/lower-case (fressian/bytes->hex (:public dir-kp)))
        alpha (make-in-memory-node :alpha {:seed "s3-alpha" :directory-pubkey dir-pub})
        beta (make-in-memory-node :beta {:seed "s3-beta" :directory-pubkey dir-pub})
        [_ reg-res] (exec-cmd alpha {"cmd" "directory-register"
                                     "nickname" "s20261204-vec-nick"
                                     "domain" "bitecho.org"})
        pop-map (hub-common/fx-reply reg-res "pop")
        ;; Directory authority verifies PoP and signs descriptor
        pop-kw {:domain (get pop-map "domain")
                :nickname (get pop-map "nickname")
                :pubkey (get pop-map "pubkey")
                :home-set (get pop-map "home_set")
                :epoch (long (get pop-map "epoch"))
                :pop-signature (get pop-map "pop_signature")}
        signed-desc (hub-identity/sign-directory-descriptor (:private dir-kp) dir-pub pop-kw
                                                            {:issued-epoch 10 :expires-epoch 730})
        ;; Cold Beta starts with empty `:directory-cache` -> cold miss first
        [beta1 miss-res] (exec-cmd beta {"cmd" "directory-lookup"
                                         "nickname" "s20261204-vec-nick"})
        ;; Cold lookup with fetched descriptor verifies signature & populates cache
        [beta2 lookup-res] (exec-cmd beta1 {"cmd" "directory-lookup"
                                            "nickname" "s20261204-vec-nick"
                                            "descriptor" signed-desc})
        [_ verify-res] (exec-cmd beta2 {"cmd" "directory-verify"
                                        "nickname" "s20261204-vec-nick"
                                        "descriptor" signed-desc})
        ok? (and (true? (hub-common/fx-reply reg-res "ok"))
                 (false? (hub-common/fx-reply miss-res "ok"))
                 (= "directory-entry-not-found" (hub-common/fx-reply miss-res "error"))
                 (true? (hub-common/fx-reply lookup-res "ok"))
                 (= (:pubkey alpha) (:pubkey (hub-common/fx-reply lookup-res "descriptor")))
                 (true? (hub-common/fx-reply verify-res "ok")))]
    {:scenario :S3
     :name "directory-register-cold-lookup"
     :ok? ok?
     :evidence {:uri (hub-common/fx-reply reg-res "uri")
                :cold-miss-error (hub-common/fx-reply miss-res "error")
                :lookup-ok (hub-common/fx-reply lookup-res "ok")
                :verify-ok (hub-common/fx-reply verify-res "ok")}}))

;; =============================================================================
;; S4: Plain ECH Transfers & Finalized Accounting Conservation
;; =============================================================================

(defn run-s4-transfers
  "S4: Plain ECH transfer from Alpha to Beta via `transfer` + canonical ledger
   `account/apply-transfer`, asserting exact conservation on both sides."
  []
  (let [alpha (make-in-memory-node :alpha {:seed "s4-alpha" :balance 50000})
        beta (make-in-memory-node :beta {:seed "s4-beta" :balance 10000})
        amt 12500
        burn-fee 50
        [_ tx-res] (exec-cmd alpha {"cmd" "transfer"
                                    "receiver" (:pubkey beta)
                                    "amount" amt
                                    "burn" burn-fee})
        tx-env (first (hub-common/fx-envelopes tx-res))
        tx-obj (extract-transfer-from-envelope tx-env)
        sender-key (:sender tx-obj)
        ledger0 {sender-key {:balance 50000 :seq 0 :deps []}
                 (:pubkey beta) {:balance 10000 :seq 0 :deps []}}
        ledger1 (account/apply-transfer ledger0 tx-obj)
        a-bal (get-in ledger1 [sender-key :balance])
        b-bal (get-in ledger1 [(:pubkey beta) :balance])
        ok? (and (true? (hub-common/fx-reply tx-res "ok"))
                 (some? tx-env)
                 (= a-bal (- 50000 amt))
                 (= b-bal (+ 10000 amt))
                 (= (+ a-bal b-bal) (+ 50000 10000)))]
    {:scenario :S4
     :name "transfers"
     :ok? ok?
     :evidence {:tx-ok (hub-common/fx-reply tx-res "ok")
                :alpha-after a-bal
                :beta-after b-bal
                :burned burn-fee}}))

;; =============================================================================
;; S5: SCI Puzzles (puzzle-hash + puzzle-eval + lock-intent + settle-intent)
;; =============================================================================

(defn run-s5-sci-puzzles
  "S5: End-to-end SCI puzzle creation (`puzzle-hash`), evaluation (`puzzle-eval`
   with both valid and invalid solutions), escrow lock (`lock-intent`), and
   settlement (`settle-intent`)."
  []
  (let [payer (make-in-memory-node :payer {:seed "s5-payer" :balance 50000})
        worker (make-in-memory-node :worker {:seed "s5-worker" :balance 1000})
        puzzle-src "(if (= (:secret solution) \"bitecho-42\") [{:type :release :receiver (:receiver env) :amount (:amount env)}] [])"
        [payer1 hash-res] (exec-cmd payer {"cmd" "puzzle-hash"
                                           "puzzle_source" puzzle-src})
        p-hash (hub-common/fx-reply hash-res "puzzle_hash")
        [payer2 good-eval] (exec-cmd payer1 {"cmd" "puzzle-eval"
                                             "puzzle_source" puzzle-src
                                             "solution" "{:secret \"bitecho-42\"}"
                                             "amount" 2500
                                             "payer" (:pubkey payer1)
                                             "receiver" (:pubkey worker)})
        [payer3 bad-eval] (exec-cmd payer2 {"cmd" "puzzle-eval"
                                            "puzzle_source" puzzle-src
                                            "solution" "{:secret \"wrong\"}"
                                            "amount" 2500
                                            "payer" (:pubkey payer2)
                                            "receiver" (:pubkey worker)})
        [payer4 lock-res] (exec-cmd payer3 {"cmd" "lock-intent"
                                            "receiver" (:pubkey worker)
                                            "amount" 2500
                                            "puzzle_hash" p-hash
                                            "timeout_epoch" 200})
        intent-id (or (hub-common/fx-reply lock-res "intent_id")
                      (hub-common/fx-reply lock-res "escrow_id"))
        [_ settle-res] (exec-cmd payer4 {"cmd" "release-intent"
                                         "intent_id" intent-id
                                         "puzzle_source" puzzle-src
                                         "solution" "{:secret \"bitecho-42\"}"})
        ok? (and (true? (hub-common/fx-reply hash-res "ok"))
                 (= 64 (count p-hash))
                 (true? (hub-common/fx-reply good-eval "valid"))
                 (false? (hub-common/fx-reply bad-eval "valid"))
                 (true? (hub-common/fx-reply lock-res "ok"))
                 (true? (hub-common/fx-reply settle-res "ok")))]
    {:scenario :S5
     :name "sci-puzzles"
     :ok? ok?
     :evidence {:puzzle-hash p-hash
                :good-valid (hub-common/fx-reply good-eval "valid")
                :bad-valid (hub-common/fx-reply bad-eval "valid")
                :lock-ok (hub-common/fx-reply lock-res "ok")
                :settle-ok (hub-common/fx-reply settle-res "ok")}}))

;; =============================================================================
;; S6: Subcircles (Child Subnet Anchor + Lock 1 ns1 ACL Parity + Isolation)
;; =============================================================================

(defn- apply-anchor-against-infra-policy
  "Extracts the anchor blob & pointer emitted by `anchor-subnet` and validates them
   through the real `bitecho.core.subnet/reduce-subnet` (`:put-blob` + `:publish-pointer`)
   against `infra/default-infra-policy` (NO synthetic local allowlist, NO manual `:dac` ctx injection)."
  [anchor-res _parent-sub infra-policy parent-auth-pubkey sender-pubkey & [put-blob-dac]]
  (let [effs (or (:effects anchor-res) [])
        blob (or (:blob (first (filter #(= :put-blob (:type %)) effs)))
                 (get-in (hub-common/fx-reply anchor-res) ["anchor" :blob]))
        ptr (or (:pointer (first (filter #(= :publish-pointer (:type %)) effs)))
                (get-in (hub-common/fx-reply anchor-res) ["anchor" :pointer]))
        inst0 (:instance (subnet/init-subnet-instance infra-policy {:node-id parent-auth-pubkey
                                                                    :all-nodes #{parent-auth-pubkey}}))]
    (if (and ptr blob inst0)
      (let [put-ev (cond-> {:type :put-blob
                            :blob blob
                            :sender sender-pubkey
                            :epoch 10
                            :now-ms 1796600000000}
                     put-blob-dac (assoc :dac put-blob-dac))
            put-res (subnet/reduce-subnet inst0 put-ev)]
        (if-not (:applied? put-res)
          {:ok? false :error (:error put-res)}
          (let [pub-res (subnet/reduce-subnet (:state put-res)
                                              {:type :publish-pointer
                                               :pointer ptr
                                               :sender sender-pubkey
                                               :epoch 10
                                               :now-ms 1796600000000})]
            {:ok? (boolean (:applied? pub-res))
             :error (:error pub-res)})))
      {:ok? false :error :missing-anchor-pointer-or-blob})))

(defn run-s6-subcircles
  "S6 (Lock 1 #15): Models real ns1 `infra/default-infra-policy` ACL via `core.subnet/reduce-subnet`
   across 3 principals (unauthorized third party -> 403 GREEN, parent authority -> GREEN,
   parent-issued anchor-DAC holder with inline proof DAC -> GREEN), plus broadcast isolation."
  []
  (let [child-sub "bitecho.org/lab-01/s20261204-sub"
        parent-sub "bitecho.org/lab-01"
        parent-auth (make-in-memory-node :parent-auth {:seed "s6-parent-auth"
                                                       :subnet-id child-sub
                                                       :subscribed-subnets #{child-sub parent-sub}})
        stranger (make-in-memory-node :stranger {:seed "s6-stranger"
                                                 :subnet-id child-sub
                                                 :subscribed-subnets #{child-sub parent-sub}})
        dac-holder (make-in-memory-node :dac-holder {:seed "s6-dac-holder"
                                                     :subnet-id child-sub
                                                     :subscribed-subnets #{child-sub parent-sub}})
        child-b (make-in-memory-node :child-b {:seed "s6-child-b"
                                               :subnet-id child-sub
                                               :subscribed-subnets #{child-sub}})
        parent-only (make-in-memory-node :parent-only {:seed "s6-parent-only"
                                                       :subnet-id parent-sub
                                                       :subscribed-subnets #{parent-sub}})
        infra-policy (infra/default-infra-policy {:subnet-id parent-sub
                                                  :trust-anchors #{(:pubkey parent-auth)}})
        ;; 1. Unauthorized third party attempts anchor publish -> MUST fail closed (403 :not-in-allowlist)
        [_ stranger-anchor] (exec-cmd stranger {"cmd" "anchor-subnet"
                                                "subnet_id" child-sub
                                                "parent_subnet" parent-sub})
        stranger-acl (apply-anchor-against-infra-policy stranger-anchor parent-sub infra-policy (:pubkey parent-auth) (:pubkey stranger))
        unauth-rejected? (false? (:ok? stranger-acl))
        ;; 2. Parent-subnet authority attempts anchor publish -> Lock 1 PASS
        [pa1 pa-anchor] (exec-cmd parent-auth {"cmd" "anchor-subnet"
                                               "subnet_id" child-sub
                                               "parent_subnet" parent-sub})
        pa-acl (apply-anchor-against-infra-policy pa-anchor parent-sub infra-policy (:pubkey parent-auth) (:pubkey parent-auth))
        auth-allowed? (true? (:ok? pa-acl))
        ;; 3. Parent-issued DAC with `anchor` scope attempts anchor publish -> Lock 1 PASS via inline proof DAC
        anchor-dac (hub-economy/create-dac (:privkey parent-auth)
                                           {:anchor-pubkey (:pubkey parent-auth)
                                            :agent-pubkey (:pubkey dac-holder)
                                            :issued-epoch 1
                                            :expires-epoch 500
                                            :max-spend-per-epoch 1000
                                            :scopes ["anchor"]})
        [dh1 _] (exec-cmd dac-holder {"cmd" "dac-attach" "dac" anchor-dac})
        [_ dh-anchor] (exec-cmd dh1 {"cmd" "anchor-subnet"
                                     "subnet_id" child-sub
                                     "parent_subnet" parent-sub})
        dh-acl (apply-anchor-against-infra-policy dh-anchor parent-sub infra-policy (:pubkey parent-auth) (:pubkey dac-holder) anchor-dac)
        dac-allowed? (true? (:ok? dh-acl))
        ;; 4. Broadcast isolation (child -> parent-only subscriber) + 9b350b9 burn floor enforcement
        [_ zero-burn-res] (exec-cmd pa1 {"cmd" "broadcast"
                                         "subnet_id" child-sub
                                         "text" "s20261204-child-zero-burn-rejected"
                                         "burn" 0})
        zero-burn-rejected? (and (false? (hub-common/fx-reply zero-burn-res "ok"))
                                 (= "burn-below-floor" (hub-common/fx-reply zero-burn-res "error")))
        [_ bcast-res] (exec-cmd pa1 {"cmd" "broadcast"
                                     "subnet_id" child-sub
                                     "text" "s20261204-child-only-secret"
                                     "burn" 100})
        [child-b1 _] (deliver-envelopes child-b (hub-common/fx-envelopes bcast-res))
        [parent1 _] (deliver-envelopes parent-only (hub-common/fx-envelopes bcast-res))
        [_ child-inbox] (exec-cmd child-b1 {"cmd" "inbox" "subnet_id" child-sub "peek" true})
        [_ parent-inbox] (exec-cmd parent1 {"cmd" "inbox" "subnet_id" parent-sub "peek" true})
        child-msgs (or (hub-common/fx-reply child-inbox "broadcasts")
                       (hub-common/fx-reply child-inbox "messages") [])
        parent-msgs (or (hub-common/fx-reply parent-inbox "broadcasts")
                        (hub-common/fx-reply parent-inbox "messages") [])
        dropped-count (long (or (get-in (:state parent1) [:diagnostics :subnet-mismatch-dropped]) 0))
        isolation-ok? (and zero-burn-rejected?
                           (= 1 (count child-msgs))
                           (zero? (count parent-msgs))
                           (pos? dropped-count))
        checks {:s6/lock1-unauthorized unauth-rejected?
                :s6/lock1-authority auth-allowed?
                :s6/lock1-dac dac-allowed?
                :s6/broadcast-isolation isolation-ok?}
        ok? (every? true? (vals checks))]
    {:scenario :S6
     :name "subcircles"
     :ok? ok?
     :checks checks
     :evidence {:stranger-acl-error (:error stranger-acl)
                :authority-acl-error (:error pa-acl)
                :dac-acl-error (:error dh-acl)
                :child-received (count child-msgs)
                :parent-received (count parent-msgs)
                :parent-dropped dropped-count}}))

;; =============================================================================
;; S7: P2P Connections (Offer/Answer + Zero-Burn Send + Drop & Re-Establish)
;; =============================================================================

(defn run-s7-p2p-connections
  "S7: Establishes sealed session + direct P2P leg (including HTTPS relay
   candidate), executes zero-burn send, simulates channel drop + re-establish,
   and verifies delivery."
  []
  (let [alpha (make-in-memory-node :alpha {:seed "s7-alpha" :balance 50000})
        beta (make-in-memory-node :beta {:seed "s7-beta" :balance 50000})
        ;; 1. Sealed session offer -> accept
        [alpha1 offer-res] (exec-cmd alpha {"cmd" "offer"
                                            "callee" (:pubkey beta)
                                            "price" 10
                                            "burn" 100})
        sid (hub-common/fx-reply offer-res "session_id")
        [beta1 _] (deliver-envelopes beta (hub-common/fx-envelopes offer-res))
        [beta2 accept-res] (exec-cmd beta1 {"cmd" "accept"
                                            "session_id" sid})
        [alpha2 _] (deliver-envelopes alpha1 (hub-common/fx-envelopes accept-res))
        ;; 2. P2P offer (with UDP + HTTPS relay candidate) -> P2P answer -> connected
        [alpha3 p2p-off] (exec-cmd alpha2 {"cmd" "p2p-offer"
                                           "session_id" sid
                                           "candidates" "a=candidate:1 1 udp 2122260223 192.0.2.1 5042 typ host\na=candidate:2 1 tcp 1015021823 35.212.172.159 443 typ relay"})
        [beta3 _] (deliver-envelopes beta2 (hub-common/fx-envelopes p2p-off))
        [beta4 p2p-ans] (exec-cmd beta3 {"cmd" "p2p-answer"
                                         "session_id" sid
                                         "candidates" "a=candidate:1 1 udp 2122260223 198.51.100.2 5043 typ host"})
        [alpha4 _] (deliver-envelopes alpha3 (hub-common/fx-envelopes p2p-ans))
        [alpha5 _] (exec-cmd alpha4 {"cmd" "p2p-channel-state" "session_id" sid "connected" true})
        [beta5 _] (exec-cmd beta4 {"cmd" "p2p-channel-state" "session_id" sid "connected" true})
        ;; 3. Zero-burn P2P send #1
        [alpha6 send1] (exec-cmd alpha5 {"cmd" "send"
                                         "session_id" sid
                                         "text" "s20261204-p2p-msg-1"
                                         "burn" 0})
        [beta6 _] (deliver-envelopes beta5 (hub-common/fx-envelopes send1))
        ;; 4. Simulate drop -> re-establish -> send #2
        [alpha7 drop-res] (exec-cmd alpha6 {"cmd" "p2p-channel-state" "session_id" sid "connected" false "error" "ice-disconnected"})
        [alpha8 re-res] (exec-cmd alpha7 {"cmd" "p2p-channel-state" "session_id" sid "connected" true})
        [_ send2] (exec-cmd alpha8 {"cmd" "send"
                                    "session_id" sid
                                    "text" "s20261204-p2p-msg-2"
                                    "burn" 0})
        [beta7 _] (deliver-envelopes beta6 (hub-common/fx-envelopes send2))
        [_ inbox-res] (exec-cmd beta7 {"cmd" "inbox" "peek" true})
        texts (mapv #(or (get % "text") (:text %)) (hub-common/fx-reply inbox-res "messages"))
        ok? (and (true? (hub-common/fx-reply offer-res "ok"))
                 (true? (hub-common/fx-reply accept-res "ok"))
                 (true? (hub-common/fx-reply p2p-off "ok"))
                 (true? (hub-common/fx-reply p2p-ans "ok"))
                 (true? (hub-common/fx-reply send1 "ok"))
                 (true? (hub-common/fx-reply drop-res "ok"))
                 (true? (hub-common/fx-reply re-res "ok"))
                 (true? (hub-common/fx-reply send2 "ok"))
                 (= ["s20261204-p2p-msg-1" "s20261204-p2p-msg-2"] texts))]
    {:scenario :S7
     :name "p2p-connections"
     :ok? ok?
     :evidence {:session-id sid
                :delivered-texts texts}}))

;; =============================================================================
;; S8: BIP-035 Delta Chain, Full Depth, Cold-Restart, Cross-Node & Auto-Compaction
;; =============================================================================

(defn run-s8-bip035-delta-chain
  "S8: reset -> swap -> swap -> swap (depth 3), validator apply-pointer pin
   accounting, cold-restart encode/decode + Tier-2 hydration read-back,
   cross-node replicated read, and auto-compaction trigger."
  []
  (let [alpha (make-in-memory-node :alpha {:seed "s8-alpha"})
        beta (make-in-memory-node :beta {:seed "s8-beta"})
        sub "bitecho.org/lab-01"
        slot "s20261204-delta"
        ;; 1. reset (seq 1) -> swap (seq 2, depth 1) -> swap (seq 3, depth 2) -> swap (seq 4, depth 3)
        d0 {:items (vec (for [i (range 25)] {:id i :label (str "entry-" i) :pad "aaaaaaaaaa"}))
            :step 0}
        d1 (assoc d0 :step 1)
        d2 (assoc d1 :step 2)
        d3 (assoc d2 :step 3)
        [a1 r1] (exec-cmd alpha {"cmd" "storage-put" "subnet_id" sub "slot" slot "mode" "reset" "local_only" true "data" d0})
        [a2 r2] (exec-cmd a1 {"cmd" "storage-put" "subnet_id" sub "slot" slot "mode" "swap" "local_only" true "data" d1})
        [a3 r3] (exec-cmd a2 {"cmd" "storage-put" "subnet_id" sub "slot" slot "mode" "swap" "local_only" true "data" d2})
        [a4 r4] (exec-cmd a3 {"cmd" "storage-put" "subnet_id" sub "slot" slot "mode" "swap" "local_only" true "data" d3})
        ;; 2. Validator apply-pointer across all 4 pointers (verifying v2 CAS + pin accounting)
        val-ctx {:subnet-id sub
                 :path-acl [{:pattern "storage/*"
                             :principal {:type :pubkey :pubkey (:pubkey alpha)}}]}
        val-res (reduce (fn [v-st r]
                          (let [blob (hub-common/fx-reply r "blob")
                                ptr (hub-common/fx-reply r "pointer")
                                v1 (update v-st :blobs #(or (:state (data/put-blob % blob)) (data/put-blob % blob)))
                                ap (data/apply-pointer v1 ptr val-ctx)]
                            (if (:ok? ap) (:state ap) (reduced ap))))
                        (data/init-data-state)
                        [r1 r2 r3 r4])
        p4 (hub-common/fx-reply r4 "pointer")
        val-chain (:chain-cids (record/state-chain-info val-res (or (:pointer/subnet p4) sub) (:pointer/path p4)))
        ;; 3. Cold-restart read-back (strip volatile caches via encode/decode, re-attach Tier-2 disk blobs)
        disk-blobs (:storage-blobs (:state a4))
        wire-bytes (hub-persistence/encode-light-state (:state a4))
        decoded-raw (fressian/decode-local-persistence-wire wire-bytes)
        decoded-st (let [st (-> (hub-persistence/decode-light-state wire-bytes)
                                (assoc :storage-blobs disk-blobs
                                       :blobs disk-blobs
                                       :read-index-ops ridx/read-index-ops))]
                     (assoc st :read-index (ridx/hydrate-read-index st)))
        cold-a (assoc a4 :state decoded-st)
        [_ cold-get] (exec-cmd cold-a {"cmd" "storage-get" "subnet_id" sub "slot" slot})
        ;; 4. Cross-node replicated read on Beta (delivering all 4 wire envelopes)
        all-envs (vec (mapcat hub-common/fx-envelopes [r1 r2 r3 r4]))
        [beta1 _] (deliver-envelopes beta all-envs)
        beta-ptr (record/state-resolve-pointer (:state beta1) sub (hub-common/fx-reply r4 "path"))
        ;; 5. Auto-compaction trigger (rewrite 100% of payload so delta >= 0.75 * full -> emits :full)
        d-big {:completely-replaced (vec (for [i (range 40)] {:k i :v (str "new-payload-" i "-" (* i i))}))}
        [_ r-auto] (exec-cmd a4 {"cmd" "storage-put" "subnet_id" sub "slot" slot "mode" "auto" "local_only" true "data" d-big})
        ;; 6. BIP-034 read index check on cold state
        indexed-stor (ridx/query-pointers (:read-index decoded-st) {:kind :storage :subnet sub})
        ok? (and (= "full" (hub-common/fx-reply r1 "mode"))
                 (= "delta" (hub-common/fx-reply r2 "mode"))
                 (= "delta" (hub-common/fx-reply r3 "mode"))
                 (= "delta" (hub-common/fx-reply r4 "mode"))
                 (= 4 (count val-chain))
                 (not (contains? decoded-raw :storage-read-cache))
                 (not (contains? decoded-raw :read-index))
                 (true? (hub-common/fx-reply cold-get "ok"))
                 (= d3 (hub-common/fx-reply cold-get "data"))
                 (some? beta-ptr)
                 (= 4 (:pointer/seq beta-ptr))
                 (= "full" (hub-common/fx-reply r-auto "mode"))
                 (= 1 (count indexed-stor))
                 (= :delta (:pointer/mode (first indexed-stor)))
                 (= 3 (:pointer/chain-depth (first indexed-stor))))]
    {:scenario :S8
     :name "bip035-delta-chain-full-depth"
     :ok? ok?
     :evidence {:modes [(hub-common/fx-reply r1 "mode")
                        (hub-common/fx-reply r2 "mode")
                        (hub-common/fx-reply r3 "mode")
                        (hub-common/fx-reply r4 "mode")
                        (hub-common/fx-reply r-auto "mode")]
                :validator-chain-len (count val-chain)
                :cold-read-ok (hub-common/fx-reply cold-get "ok")
                :beta-replicated-seq (:pointer/seq beta-ptr)
                :datalog-depth (:pointer/chain-depth (first indexed-stor))}}))

;; =============================================================================
;; S9: Artifact Publish + Fetch by CID with SHA-256 Verification + #8 Burn Parity
;; =============================================================================

(defn run-s9-artifact-publish-fetch
  "S9 (#8): Alpha publishes an artifact to `bitecho.org/dev`; replicated to Beta;
   Beta fetches by path & CID and verifies SHA-256 content integrity.
   Also runs real 2-phase `hub-dispatch/prepare-artifact-put` + `hub-storage/commit-artifact-put-outcome`
   without stubs to verify that reported `burn > 0` emits an on-chain debit envelope
   (reproduces #8 RED on `bitecho @ ab3d7c9`)."
  []
  (let [alpha (make-in-memory-node :alpha {:seed "s9-alpha"})
        beta (make-in-memory-node :beta {:seed "s9-beta"})
        payload "Bitecho overnight scenario S9 artifact payload 2026-12-04"
        payload-hex (fressian/bytes->hex (fressian/utf8->bytes payload))
        [_ put-res] (exec-cmd alpha {"cmd" "artifact-put"
                                     "subnet_id" "bitecho.org/dev"
                                     "path" "lab/s20261204-art.txt"
                                     "hex" payload-hex
                                     "seq" 1})
        cid (hub-common/fx-reply put-res "cid")
        [beta1 _] (deliver-envelopes beta (hub-common/fx-envelopes put-res))
        [_ get-res] (exec-cmd beta1 {"cmd" "artifact-get"
                                     "subnet_id" "bitecho.org/dev"
                                     "path" "lab/s20261204-art.txt"})
        got-cid (hub-common/fx-reply get-res "cid")
        got-hex (hub-common/fx-reply get-res "data_hex")
        roundtrip-ok? (and (true? (hub-common/fx-reply put-res "ok"))
                           (= 64 (count cid))
                           (true? (hub-common/fx-reply get-res "ok"))
                           (= cid got-cid)
                           (= payload-hex got-hex))
        ;; #8 real 2-phase commit-artifact-put-outcome burn parity probe (no stubs)
        prep (hub-dispatch/prepare-artifact-put (:state alpha)
                                                {"cmd" "artifact-put"
                                                 "subnet_id" "bitecho.org/dev"
                                                 "path" "lab/s20261206-burn-probe.txt"
                                                 "hex" payload-hex
                                                 "seq" 1}
                                                (:privkey alpha)
                                                "bitecho.org/dev")
        commit (when (:ok? prep)
                 (let [r (hub-common/fx-res
                          (hub-storage/commit-artifact-put-outcome (:state alpha)
                                                                   (or (:publish-intent prep) (:prepared prep) prep)
                                                                   {:ok? true :confirmed-replicas ["ns1"]}))]
                   (assoc r :ok? (boolean (or (:ok? r) (hub-common/fx-reply r "ok"))))))
        reported-burn (long (or (hub-common/fx-reply commit "burn") 0))
        debit-envs (or (hub-common/fx-envelopes commit) [])
        burn-envelope-ok? (and (true? (:ok? commit))
                               (or (zero? reported-burn)
                                   (boolean (seq debit-envs))))
        checks {:s9/artifact-roundtrip roundtrip-ok?
                :s9/burn-envelope burn-envelope-ok?}
        ok? (every? true? (vals checks))]
    {:scenario :S9
     :name "artifact-publish-fetch"
     :ok? ok?
     :checks checks
     :evidence {:cid cid
                :got-cid got-cid
                :bytes-match? (= payload-hex got-hex)
                :commit-burn reported-burn
                :commit-net-envelopes (count debit-envs)
                :local-balance-before (get-in (:state alpha) [:account :balance])
                :local-balance-after (get-in (:state commit) [:account :balance])}}))

;; =============================================================================
;; S10: Broadcast Delivery (BIP-027 No-Silent-Drop + Unsubscribed Isolation)
;; =============================================================================

(defn run-s10-broadcast-delivery
  "S10: Alpha broadcasts to `bitecho.org/lab-01`; all subscribed nodes (Beta,
   Gamma) receive the exact broadcast with 0 silent drops; unsubscribed Delta
   drops cleanly with counted `:subnet-mismatch-dropped`."
  []
  (let [alpha (make-in-memory-node :alpha {:seed "s10-alpha"})
        beta (make-in-memory-node :beta {:seed "s10-beta" :subscribed-subnets #{"bitecho.org/lab-01"}})
        gamma (make-in-memory-node :gamma {:seed "s10-gamma" :subscribed-subnets #{"bitecho.org/lab-01"}})
        delta (make-in-memory-node :delta {:seed "s10-delta"
                                           :subnet-id "global"
                                           :subscribed-subnets #{"global"}})
        [_ zero-burn-res] (exec-cmd alpha {"cmd" "broadcast"
                                           "subnet_id" "bitecho.org/lab-01"
                                           "text" "s20261204-bcast-zero-burn-rejected"
                                           "burn" 0})
        zero-burn-rejected? (and (false? (hub-common/fx-reply zero-burn-res "ok"))
                                 (= "burn-below-floor" (hub-common/fx-reply zero-burn-res "error")))
        [_ bcast-res] (exec-cmd alpha {"cmd" "broadcast"
                                       "subnet_id" "bitecho.org/lab-01"
                                       "text" "s20261204-bcast-01"
                                       "burn" 100})
        envs (hub-common/fx-envelopes bcast-res)
        [beta1 _] (deliver-envelopes beta envs)
        [gamma1 _] (deliver-envelopes gamma envs)
        [delta1 _] (deliver-envelopes delta envs)
        [_ b-in] (exec-cmd beta1 {"cmd" "inbox" "subnet_id" "bitecho.org/lab-01" "peek" true})
        [_ g-in] (exec-cmd gamma1 {"cmd" "inbox" "subnet_id" "bitecho.org/lab-01" "peek" true})
        [_ d-in] (exec-cmd delta1 {"cmd" "inbox" "subnet_id" "bitecho.org/lab-01" "peek" true})
        extract-text #(or (get % "text") (:text %))
        b-texts (mapv extract-text (hub-common/fx-reply b-in "broadcasts"))
        g-texts (mapv extract-text (hub-common/fx-reply g-in "broadcasts"))
        d-texts (mapv extract-text (hub-common/fx-reply d-in "broadcasts"))
        d-dropped (long (or (get-in (:state delta1) [:diagnostics :subnet-mismatch-dropped]) 0))
        ok? (and zero-burn-rejected?
                 (true? (hub-common/fx-reply bcast-res "ok"))
                 (= ["s20261204-bcast-01"] b-texts)
                 (= ["s20261204-bcast-01"] g-texts)
                 (empty? d-texts)
                 (pos? d-dropped))]
    {:scenario :S10
     :name "broadcast-delivery"
     :ok? ok?
     :evidence {:beta-texts b-texts
                :gamma-texts g-texts
                :delta-texts d-texts
                :delta-dropped d-dropped}}))

;; =============================================================================
;; S11: Anchoring DAC Access Gate (#20 — real CLI parser + core dac-attach/revoke)
;; =============================================================================

(defn run-s11-anchoring-dac-access-gate
  "S11 (#20): Exercises real `bitecho.light-node.cli/build-cmd-map` + `hub-dispatch/handle-command`
   for anchor DAC attach/revoke, `--dac-file` spend-DAC rejection, inline `--dac` JSON
   spend-DAC rejection (matching live `5dc1eff9` F-1 measurement), and malformed input."
  []
  (let [anchor (make-in-memory-node :anchor {:seed "s11-anchor"})
        agent (make-in-memory-node :agent {:seed "s11-agent"})
        valid-dac (hub-economy/create-dac (:privkey anchor)
                                          {:anchor-pubkey (:pubkey anchor)
                                           :agent-pubkey (:pubkey agent)
                                           :issued-epoch 1
                                           :expires-epoch 500
                                           :max-spend-per-epoch 1000
                                           :scopes ["anchor" "broadcast"]})
        revocation (hub-economy/create-dac-revocation (:privkey anchor)
                                                      {:anchor-pubkey (:pubkey anchor)
                                                       :agent-pubkey (:pubkey agent)
                                                       :dac-id (:dac-id valid-dac)
                                                       :revoked-epoch 10})
        [agent1 attach-res] (exec-cmd agent {"cmd" "dac-attach" "dac" valid-dac})
        [agent2 revoke-res] (exec-cmd agent1 {"cmd" "dac-revoke" "revocation" revocation})
        attach-revoke-ok? (and (true? (hub-common/fx-reply attach-res "ok"))
                               (true? (hub-common/fx-reply revoke-res "ok")))
        ;; --dac-file (parsed map) spend-DAC rejection
        [agent3 file-res] (exec-cmd agent2 {"cmd" "dac-attach"
                                            "dac" {"type" "spend-dac"
                                                   "dac_id" "probe-20"
                                                   "cap" 100}})
        dac-file-ok? (and (false? (hub-common/fx-reply file-res "ok"))
                          (= "wrong-dac-schema-use-spend-dac" (hub-common/fx-reply file-res "error")))
        ;; Inline --dac JSON parsed via real CLI `cli/build-cmd-map`
        inline-cmd (cli/build-cmd-map "dac-attach"
                                      ["--dac" "{\"type\":\"spend-dac\",\"dac_id\":\"probe-20\",\"cap\":100}"])
        [agent4 inline-res] (exec-cmd agent3 inline-cmd)
        inline-ok? (and (false? (hub-common/fx-reply inline-res "ok"))
                        (= "wrong-dac-schema-use-spend-dac" (hub-common/fx-reply inline-res "error")))
        ;; Malformed inline --dac via real CLI `cli/build-cmd-map`
        malformed-cmd (cli/build-cmd-map "dac-attach" ["--dac" "not-json-or-edn{"])
        [_ malformed-res] (exec-cmd agent4 malformed-cmd)
        malformed-ok? (and (false? (hub-common/fx-reply malformed-res "ok"))
                           (= "malformed-dac" (hub-common/fx-reply malformed-res "error")))
        checks {:s11/attach-revoke attach-revoke-ok?
                :s11/dac-file-wrong-schema dac-file-ok?
                :s11/inline-dac-wrong-schema inline-ok?
                :s11/malformed-dac malformed-ok?}
        ok? (every? true? (vals checks))]
    {:scenario :S11
     :name "anchoring-dac-access-gate"
     :ok? ok?
     :checks checks
     :evidence {:attach-ok (hub-common/fx-reply attach-res "ok")
                :revoke-ok (hub-common/fx-reply revoke-res "ok")
                :dac-file-error (hub-common/fx-reply file-res "error")
                :inline-dac-error (hub-common/fx-reply inline-res "error")
                :malformed-error (hub-common/fx-reply malformed-res "error")}}))

;; =============================================================================
;; S12: Welcome-01 Greeter / Newcomer Onboarding (#17 — Exploratory)
;; =============================================================================

(defn run-s12-welcome-greeter-onboarding
  "S12 (#17, exploratory): Fresh 0-ECH newcomer arrives on `bitecho.org/welcome-01`,
   receives greeter welcome broadcast via subscription-filtered delivery, solves
   SCI puzzle invite escrow, binds greeter petname, and replies on `welcome-01`.
   Marked `:exploratory? true` until matched 1:1 with a live trace CID."
  []
  (let [welcome-sub "bitecho.org/welcome-01"
        greeter (make-in-memory-node :greeter {:seed "s12-greeter"
                                               :subnet-id welcome-sub
                                               :subscribed-subnets #{welcome-sub}
                                               :balance 50000})
        newcomer (make-in-memory-node :newcomer {:seed "s12-newcomer"
                                                 :subnet-id "global"
                                                 :subscribed-subnets #{"global"}
                                                 :balance 0})
        [nc1 sub-res] (exec-cmd newcomer {"cmd" "subscribe-subnets" "subnets" [welcome-sub]})
        [g1 bcast-res] (exec-cmd greeter {"cmd" "broadcast"
                                          "subnet_id" welcome-sub
                                          "text" "Welcome to bitecho.org/welcome-01!"
                                          "burn" 0})
        [nc2 deliver-info] (deliver-envelopes-filtered nc1 (hub-common/fx-envelopes bcast-res))
        [nc3 nc-inbox] (exec-cmd nc2 {"cmd" "inbox" "subnet_id" welcome-sub "peek" true})
        puzzle-src "(if (= (:secret solution) \"welcome-01\") [{:type :release :receiver (:receiver env) :amount (:amount env)}] [])"
        [g2 hash-res] (exec-cmd g1 {"cmd" "puzzle-hash" "puzzle_source" puzzle-src})
        p-hash (hub-common/fx-reply hash-res "puzzle_hash")
        [g3 lock-res] (exec-cmd g2 {"cmd" "lock-intent"
                                    "receiver" (:pubkey nc3)
                                    "amount" 500
                                    "puzzle_hash" p-hash
                                    "timeout_epoch" 200})
        intent-id (or (hub-common/fx-reply lock-res "intent_id")
                      (hub-common/fx-reply lock-res "escrow_id"))
        [nc4 eval-res] (exec-cmd nc3 {"cmd" "puzzle-eval"
                                      "puzzle_source" puzzle-src
                                      "solution" "{:secret \"welcome-01\"}"
                                      "amount" 500
                                      "payer" (:pubkey g3)
                                      "receiver" (:pubkey nc3)})
        [_ rel-res] (exec-cmd g3 {"cmd" "release-intent"
                                  "intent_id" intent-id
                                  "puzzle_source" puzzle-src
                                  "solution" "{:secret \"welcome-01\"}"})
        [nc5 pet-res] (exec-cmd nc4 {"cmd" "petname-set"
                                     "petname" "greeter"
                                     "pubkey" (:pubkey greeter)})
        [_ reply-res] (exec-cmd nc5 {"cmd" "broadcast"
                                     "subnet_id" welcome-sub
                                     "text" "Hello greeter, invite claimed!"
                                     "burn" 0})
        bcasts (hub-common/fx-reply nc-inbox "broadcasts")
        ok? (and (true? (hub-common/fx-reply sub-res "ok"))
                 (true? (hub-common/fx-reply bcast-res "ok"))
                 (zero? (:dropped deliver-info))
                 (= 1 (count bcasts))
                 (true? (hub-common/fx-reply lock-res "ok"))
                 (true? (hub-common/fx-reply eval-res "valid"))
                 (true? (hub-common/fx-reply rel-res "ok"))
                 (true? (hub-common/fx-reply pet-res "ok"))
                 (true? (hub-common/fx-reply reply-res "ok")))]
    {:scenario :S12
     :name "welcome-greeter-onboarding"
     :exploratory? true
     :ok? ok?
     :checks {:s12/onboarding-roundtrip ok?}
     :evidence {:welcome-received (count bcasts)
                :intent-id intent-id
                :puzzle-valid (hub-common/fx-reply eval-res "valid")
                :release-ok (hub-common/fx-reply rel-res "ok")
                :petname-ok (hub-common/fx-reply pet-res "ok")
                :reply-ok (hub-common/fx-reply reply-res "ok")}}))

;; =============================================================================
;; S13: Governance BIP Hydration (#14 — bip/* artifact -> bip-status ok:true)
;; =============================================================================

(defn run-s13-governance-bip-hydration
  "S13 (#14): Verifies `plan-pointer-readthrough` + `hydrate-fetched-pointer-and-blob`
   `:bip` -> `bip-status` end-to-end on an unhydrated node, plus local `artifact-put` hydration."
  []
  (let [node (make-in-memory-node :gov-node {:seed "s13-gov"})
        bip-md "# BIP-039: Light Node State Architecture\n"
        bs (fressian/utf8->bytes bip-md)
        hex (fressian/bytes->hex bs)
        plan (hub-storage/plan-pointer-readthrough (:state node) "bip-status" {"cmd" "bip-status"
                                                                               "subnet_id" "bitecho.org/dev"
                                                                               "bip_id" "BIP-039"})
        blob (data/make-blob bs "text/markdown")
        ptr (record/sign-pointer
             (:privkey node)
             {:pointer/subnet "bitecho.org/dev"
              :pointer/path "bip/BIP-039.md"
              :pointer/seq 1
              :pointer/target (:blob/cid blob)
              :pointer/authority (:pubkey node)
              :pointer/timestamp 1796600000000
              :pointer/proof {:proof/type :self}})
        hyd (hub-storage/hydrate-fetched-pointer-and-blob (:state node) :bip "bitecho.org/dev" "bip/BIP-039.md" ptr bs)
        [_ hyd-status] (exec-cmd (assoc node :state (:state hyd))
                                 {"cmd" "bip-status"
                                  "subnet_id" "bitecho.org/dev"
                                  "bip_id" "BIP-039"})
        [n1 put-res] (exec-cmd node {"cmd" "artifact-put"
                                     "subnet_id" "bitecho.org/dev"
                                     "path" "bip/BIP-039"
                                     "hex" hex
                                     "local_only" true
                                     "seq" 1})
        [_ status-res] (exec-cmd n1 {"cmd" "bip-status"
                                     "subnet_id" "bitecho.org/dev"
                                     "bip_id" "BIP-039"})
        ok? (and (true? (:needed? plan))
                 (= :bip (:kind plan))
                 (true? (:ok? hyd))
                 (true? (hub-common/fx-reply hyd-status "ok"))
                 (= (:blob/cid blob) (hub-common/fx-reply hyd-status "cid"))
                 (true? (hub-common/fx-reply put-res "ok"))
                 (true? (hub-common/fx-reply status-res "ok"))
                 (= "BIP-039" (hub-common/fx-reply status-res "bip_id"))
                 (= (hub-common/fx-reply put-res "cid")
                    (hub-common/fx-reply status-res "cid")))]
    {:scenario :S13
     :name "governance-bip-hydration"
     :ok? ok?
     :checks {:s13/bip-hydration ok?}
     :evidence {:readthrough-needed (:needed? plan)
                :hydrate-ok (:ok? hyd)
                :hydrate-status-ok (hub-common/fx-reply hyd-status "ok")
                :put-cid (hub-common/fx-reply put-res "cid")
                :status-ok (hub-common/fx-reply status-res "ok")
                :status-cid (hub-common/fx-reply status-res "cid")}}))

;; =============================================================================
;; S14: Portability Export / Import State (#21 — real cli/parse-cli-command)
;; =============================================================================

(defn run-s14-portability-export-import
  "S14 (#21): Exports full light-node state via `cli/parse-cli-command` `export-state`,
   imports cleanly into a fresh node via `import-state --state-hex ... --sha256 ...`,
   and rejects missing/tampered checksums fail-closed."
  []
  (let [src (make-in-memory-node :port-src {:seed "s14-src" :epoch 42})
        peer (make-in-memory-node :port-peer {:seed "s14-peer"})
        [src1 _] (exec-cmd src {"cmd" "petname-set" "petname" "nexus" "pubkey" (:pubkey peer)})
        exp-parsed (cli/parse-cli-command "export-state")
        [_ exp-res] (exec-cmd src1 (:cmd-map exp-parsed))
        snap-hex (hub-common/fx-reply exp-res "state_hex")
        sha (hub-common/fx-reply exp-res "sha256")
        fresh (make-in-memory-node :port-fresh {:seed "s14-fresh" :epoch 0})
        imp-parsed (cli/parse-cli-command (str "import-state --state-hex " snap-hex " --sha256 " sha))
        [fresh1 imp-res] (exec-cmd fresh (:cmd-map imp-parsed))
        [_ no-sha-res] (exec-cmd fresh {"cmd" "import-state"
                                        "state_hex" snap-hex})
        [_ bad-res] (exec-cmd fresh {"cmd" "import-state"
                                     "state_hex" snap-hex
                                     "sha256" "0000000000000000000000000000000000000000000000000000000000000000"})
        roundtrip-ok? (and (true? (:ok? exp-parsed))
                           (true? (:ok? imp-parsed))
                           (true? (hub-common/fx-reply exp-res "ok"))
                           (true? (hub-common/fx-reply imp-res "ok"))
                           (= (:pubkey peer) (get-in (:state fresh1) [:petnames "nexus"]))
                           (= 42 (long (get-in (:state fresh1) [:epoch] -1))))
        tamper-ok? (and (false? (hub-common/fx-reply no-sha-res "ok"))
                        (= "missing-state-checksum" (hub-common/fx-reply no-sha-res "error"))
                        (false? (hub-common/fx-reply bad-res "ok"))
                        (= "invalid-state-checksum" (hub-common/fx-reply bad-res "error")))
        checks {:s14/export-import-roundtrip roundtrip-ok?
                :s14/tamper-fail-closed tamper-ok?}
        ok? (every? true? (vals checks))]
    {:scenario :S14
     :name "portability-export-import"
     :ok? ok?
     :checks checks
     :evidence {:export-sha sha
                :import-ok (hub-common/fx-reply imp-res "ok")
                :missing-sha-error (hub-common/fx-reply no-sha-res "error")
                :tamper-error (hub-common/fx-reply bad-res "error")}}))

;; =============================================================================
;; S15: BIP-057 Unified Paid RPC Service Gateway & Browser Scope Isolation
;; =============================================================================

(defn run-s15-bip057-paid-rpc-gateway
  "S15 (BIP-057): Exercises real Bitecho `service-gateway` + `artifact-browser` reducers:
   1. Private `:advertise? false` service quote refused by default (`:rpc-service-not-registered`),
      allowed only with `:include-private? true`.
   2. Unpaid `:datalog-query` Mode B (`100 ECH`/read) admission fails closed.
   3. Paid `:datalog-query` Mode B (`100 ECH`/read) admission + completion emits a verified
      `100 ECH` burn `:settlement-receipt`.
   4. Idempotent retry with identical `req-id` returns cached result with 0 extra debit.
   5. Browser `artifact-browser/classify-app-rpc-scope` classifies unpaid `datalog-query` as
      `:sensitive-read`, paid (including nested `payload.payment`) as `:paid-mutation` (one-shot,
      never reusing 30-min grants), and `:plugin.*/*` as `:forbidden`."
  []
  (let [prov (make-in-memory-node :s15-prov {:seed "s15-prov" :epoch 500})
        caller (make-in-memory-node :s15-caller {:seed "s15-caller" :epoch 500})
        priv-base {:service-id "hidden-oracle"
                   :version 1
                   :manifest-cid (apply str (repeat 64 "a"))
                   :ops [:plugin.hidden-oracle/eval]
                   :settlement-mode :burn
                   :pricing-model :flat
                   :price-ech 42
                   :reserve-ttl-ms 60000
                   :advertise? false}
        priv-spec (assoc priv-base :descriptor-hash (hub-common/compute-local-service-spec-hash priv-base))
        dl-spec (gw/make-native-datalog-service-spec {:advertise? true})
        gw-init (pipeline/init-pipeline-state {:provider-principal (:pubkey prov)
                                               :signing-configured? true
                                               :role :relay})
        [gw1 _] (pipeline/register-service gw-init (assoc priv-spec :executor-id :exec/plugin))
        [gw2 _] (pipeline/register-service gw1 (assoc dl-spec :executor-id :exec/datalog))
        admit-dl (fn [st req]
                   (let [[s1 _ fx1] (admit/admit :call
                                                 st
                                                 {:req (assoc req :service-id gw/native-datalog-service-id :op :datalog-query)
                                                  :ctx {}}
                                                 pipeline/call-stages)
                         cached (first (filter #(and (= :fx/send (:fx/type %)) (:idempotent-replay? %)) fx1))
                         wal-fx (first (filter #(and (= :fx/persist (:fx/type %))
                                                     (= :barrier (:op %))
                                                     (= :wal (:kind %)))
                                               fx1))
                         diag-fx (first (filter #(= :fx/diagnose (:fx/type %)) fx1))]
                     (cond
                       cached {:ok? true :cached? true :gateway s1 :result (:result cached) :settlement-receipt (:settlement-receipt cached)}
                       wal-fx (let [[s2 fx2] (pipeline/complete-wal-write s1 {:lease-id (:lease-id wal-fx) :kind :reserve :ok? true})
                                    ex (first (filter #(and (= :fx/host (:fx/type %))
                                                            (= :execute-service (:action %)))
                                                      fx2))]
                                {:ok? (some? ex) :cached? false :gateway s2 :lease-id (:lease-id ex)
                                 :lease-generation (:lease-generation ex) :service-generation (:service-generation ex)})
                       :else {:ok? false :gateway s1 :error (or (:code diag-fx) :rpc-payment-rejected)})))
        complete-dl (fn [st req]
                      (let [[s1 fx1] (pipeline/complete-execution st req)
                            wal-fx (first (filter #(and (= :fx/persist (:fx/type %)) (= :commit (get-in % [:record :kind]))) fx1))
                            send1 (first (filter #(= :fx/send (:fx/type %)) fx1))
                            diag1 (first (filter #(= :fx/diagnose (:fx/type %)) fx1))]
                        (if wal-fx
                          (let [[s2 fx2] (pipeline/complete-wal-write s1 {:lease-id (:lease-id req) :kind :commit :ok? true})
                                send2 (first (filter #(= :fx/send (:fx/type %)) fx2))]
                            {:ok? (boolean (:ok? send2)) :gateway s2 :result (:result send2) :settlement-receipt (:settlement-receipt send2)})
                          {:ok? (boolean (:ok? send1)) :gateway s1 :error (or (:error send1) (:code diag1) :datalog-query-failed)})))
        ;; 1. Private quote gate
        q-priv-default (pipeline/dry-run-quote-service gw2 {:service-id "hidden-oracle"
                                                            :op :plugin.hidden-oracle/eval
                                                            :current-epoch 500})
        q-priv-op (pipeline/dry-run-quote-service gw2 {:service-id "hidden-oracle"
                                                       :op :plugin.hidden-oracle/eval
                                                       :current-epoch 500
                                                       :include-private? true})
        priv-gate-ok? (and (false? (:ok? q-priv-default))
                           (= :rpc-service-not-registered (:error q-priv-default))
                           (true? (:ok? q-priv-op))
                           (= 42 (get-in q-priv-op [:quote :max-price-ech])))
        ;; 2. Unpaid Mode B :datalog-query fails closed
        q-dl (pipeline/dry-run-quote-service gw2 {:service-id "core.datalog"
                                                  :op :datalog-query
                                                  :current-epoch 500})
        query-payload {:where '[[:e :a :v]] :subnet-id "devnet.bitecho.org"}
        unpaid-res (admit-dl
                    gw2 {:sender (:pubkey caller)
                         :req-id "s15-unpaid-1"
                         :payload query-payload
                         :current-epoch 500
                         :now-ms 1000
                         :channel-id "dac-s15-1"
                         :channel-cap 500
                         :channel-expiry-epoch 2000
                         :faucet-dac? true
                         :payment nil})
        unpaid-ok? (false? (:ok? unpaid-res))
        ;; 3. Paid Mode B :datalog-query (100 ECH) admission + settlement
        ca (pipeline/sign-caller-auth (:privkey caller)
                                      {:channel-id "dac-s15-1"
                                       :holder (:pubkey caller)
                                       :recipient-principal nil
                                       :settlement-mode :burn
                                       :max-price-ech 100
                                       :seq 1
                                       :quote-hash (:quote-hash q-dl)
                                       :req-id "s15-paid-1"
                                       :payload-sha256 (rpc-registry/canonical-payload-sha256 query-payload)})
        paid-req {:sender (:pubkey caller)
                  :req-id "s15-paid-1"
                  :payload query-payload
                  :current-epoch 500
                  :now-ms 1010
                  :channel-id "dac-s15-1"
                  :channel-cap 500
                  :channel-expiry-epoch 2000
                  :faucet-dac? true
                  :payment {:dac-id "dac-s15-1"
                            :voucher-nonce "vn-s15-1"
                            :max-price-ech 100
                            :quote-binding (:quote q-dl)
                            :caller-auth ca}}
        admit-res (admit-dl gw2 paid-req)
        comp-res (complete-dl
                  (:gateway admit-res)
                  {:lease-id (:lease-id admit-res)
                   :lease-generation (:lease-generation admit-res)
                   :service-generation (:service-generation admit-res)
                   :provider-privkey (:privkey prov)
                   :ok? true
                   :result {:results [[1 :p "v"]] :count 1 :total-count 1 :truncated? false}
                   :fuel-used 12
                   :now-ms 1020
                   :current-epoch 500
                   :claim-deadline-epoch 1900})
        rcpt (:settlement-receipt comp-res)
        paid-ok? (and (true? (:ok? admit-res))
                      (true? (:ok? comp-res))
                      (= 100 (:actual-charge-ech rcpt))
                      (= 100 (:burn-ech rcpt))
                      (= 0 (:provider-credit-ech rcpt))
                      (= :datalog-query (:op rcpt)))
        ;; 4. Idempotent replay returns cached receipt with 0 extra debit
        retry-res (admit-dl (:gateway comp-res) (assoc paid-req :now-ms 1030))
        replay-ok? (and (true? (:ok? retry-res))
                        (true? (:cached? retry-res))
                        (= rcpt (:settlement-receipt retry-res))
                        (true? (:ok? (pipeline/verify-settlement-receipt rcpt {:provider-pubkey (:pubkey prov)})))
                        (= 100 (get-in (:gateway comp-res) [:channel-hwm "dac-s15-1" :spent])))
        ;; 5. Browser :paid-mutation scope isolation (incl. nested payload.payment)
        peer-id (:pubkey prov)
        pay-map {"max_price_ech" 100 "settlement_mode" "burn"}
        unpaid-scope (ab/classify-app-rpc-scope
                      "tools/call" "bitecho_ctl"
                      {"cmd" "rpc" "args" {"peer" peer-id "op" "datalog-query"}})
        paid-payload-scope (ab/classify-app-rpc-scope
                            "tools/call" "bitecho_ctl"
                            {"cmd" "rpc" "args" {"peer" peer-id "op" "datalog-query"
                                                 "payload" {"payment" pay-map}}})
        plugin-scope (ab/classify-app-rpc-scope
                      "tools/call" "bitecho_ctl"
                      {"cmd" "rpc" "args" {"peer" peer-id "op" "plugin.hidden-oracle/eval"
                                           "payment" pay-map}})
        origin (str "bitecho-app://" peer-id "/plans/search-studio.html")
        cid (apply str (repeat 64 "e"))
        [g1 _] (ab/transition-app-grants (ab/init-app-grant-state)
                                         {:type :grant :app-origin origin :cid cid
                                          :scope :sensitive-read :now-ms 1000})
        browser-ok? (and (= :sensitive-read unpaid-scope)
                         (= :paid-mutation paid-payload-scope)
                         (= :forbidden plugin-scope)
                         (true? (:granted? (ab/check-app-grant g1 origin cid :sensitive-read 2000)))
                         (false? (:granted? (ab/check-app-grant g1 origin cid :paid-mutation 2000))))
        checks {:s15/private-quote-gate priv-gate-ok?
                :s15/unpaid-fail-closed unpaid-ok?
                :s15/paid-datalog-settlement paid-ok?
                :s15/idempotent-replay replay-ok?
                :s15/browser-paid-mutation-isolation browser-ok?}
        ok? (every? true? (vals checks))]
    {:scenario :S15
     :name "bip057-paid-rpc-gateway"
     :ok? ok?
     :checks checks
     :evidence {:unpaid-error (:error unpaid-res)
                :receipt-charge (:actual-charge-ech rcpt)
                :idempotent-cached (:cached? retry-res)
                :unpaid-scope unpaid-scope
                :paid-payload-scope paid-payload-scope
                :plugin-scope plugin-scope}}))

(defn run-all-devnet-scenarios
  "Runs all in-memory Hive scenarios (`S1`–`S15`) and returns a structured summary."
  []
  (let [results [(run-s1-capability-publish-resolve)
                 (run-s2-spend-dac-lifecycle)
                 (run-s3-directory-register-cold-lookup)
                 (run-s4-transfers)
                 (run-s5-sci-puzzles)
                 (run-s6-subcircles)
                 (run-s7-p2p-connections)
                 (run-s8-bip035-delta-chain)
                 (run-s9-artifact-publish-fetch)
                 (run-s10-broadcast-delivery)
                 (run-s11-anchoring-dac-access-gate)
                 (run-s12-welcome-greeter-onboarding)
                 (run-s13-governance-bip-hydration)
                 (run-s14-portability-export-import)
                 (run-s15-bip057-paid-rpc-gateway)]
        passed (count (filter :ok? results))]
    {:ok? (= passed (count results))
     :passed passed
     :total (count results)
     :scenarios results}))
