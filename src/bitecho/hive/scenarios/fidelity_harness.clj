(ns bitecho.hive.scenarios.fidelity-harness
  "Unification IV — Wave 1 High-Fidelity In-Memory Runner (`D-A`..`D-D`).

   Closes all four fidelity seams identified in the 2026-12-04 post-mortem without
   duplicating fleet logic:
   - D-A (Entry-point fidelity): drives real CLI argv vectors through `bitecho.light-node.cli/build-cmd-map`
     (plus mandatory negative-space assertions per verb).
   - D-B (Multi-node cold isolation): independent light-node states, cold reads from a different
     node than the writer, zero test-body cheating (no manual `sign-directory-descriptor` or
     forged envelope injection).
   - D-C (Real transport & policy enforcement): `sim-full-node` executes real
     `bitecho.core.infra/default-infra-policy` + `bitecho.core.subnet/reduce-subnet` so real
     HTTP 403 MIME/ACL rejections surface identically in-memory.
   - D-D (Lagged finalization & interleaving): deterministic 1-epoch lagged mempool +
     `trigger-auto-sync!` feeding pre-finalization snapshots into `bitecho.light-node.core/apply-verified-chain-state-snapshot`."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.core.infra :as infra]
            [bitecho.core.subnet :as subnet]
            [bitecho.crypto :as crypto]
            [bitecho.crypto.pqc :as pqc]
            [bitecho.economy.account :as account]
            [bitecho.fressian :as fressian]
            [bitecho.hub.common :as hub-common]
            [bitecho.hub.dispatch :as hub-dispatch]
            [bitecho.hub.identity :as hub-identity]
            [bitecho.hub.persistence :as hub-persistence]
            [bitecho.hub.sync :as hub-sync]
            [bitecho.light-node.cli :as cli]
            [bitecho.primitive.principal :as principal]
            [clojure.string :as str]))

;; =============================================================================
;; 1. D-A: Real CLI Entry Point (`argv` -> `cli/build-cmd-map` -> `handle-command`)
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

(defn exec-cli-args
  "Executes a real CLI argv vector (e.g. `[\"spend-dac-issue\" \"--dac-id\" ...]`)
   through `bitecho.light-node.cli/build-cmd-map` and `bitecho.light-node.core/handle-command`.
   Returns `[updated-node result cmd-map]`."
  [node argv]
  (let [verb (str (first argv))
        tokens (vec (rest argv))
        cmd-map (cli/build-cmd-map verb tokens)
        res (handle-cmd-v2 node cmd-map)]
    [(assoc node :state (:state res)) res cmd-map]))

;; =============================================================================
;; 2. D-B & D-C: Zero-Duplication `sim-full-node` (Real `core/infra` + `core/subnet`)
;; =============================================================================

(defn init-sim-full-node
  "Creates an in-memory full node backed directly by `bitecho.core.infra/default-infra-policy`
   and `bitecho.core.subnet/init-subnet-state` (enforcing the exact production `:subnet/path-acl`
   and `:put-blob` MIME policy), plus a directory authority keypair and a 1-epoch lagged mempool."
  [& [{:keys [subnet-id dir-seed epoch initial-ledger]
       :or {subnet-id "bitecho.org/dev"
            dir-seed "sim-full-node-dir-authority"
            epoch 10
            initial-ledger {}}}]]
  (let [anchor-kp (crypto/generate-keypair "sim-full-node-anchor")
        anchor-pub (str/lower-case (fressian/bytes->hex (:public anchor-kp)))
        dir-kp (crypto/generate-keypair dir-seed)
        dir-pub (str/lower-case (fressian/bytes->hex (:public dir-kp)))
        policy (infra/default-infra-policy {:subnet-id subnet-id
                                            :trust-anchors [anchor-pub]
                                            :hosted-subnets [subnet-id "bitecho.org/dev" "bitecho.org/infra"]})
        sub-st (subnet/init-subnet-instance policy {:epoch epoch})]
    {:subnet-id subnet-id
     :policy policy
     :subnet-state sub-st
     :dir-pubkey dir-pub
     :dir-privkey (:private dir-kp)
     :directory {}
     :epoch (long epoch)
     :ledger initial-ledger
     :mempool []
     :rejected-txs []}))

(defn sim-http-put-blob-and-pointer
  "Simulates full-node `POST /artifact/v1/put` by running the ACTUAL `bitecho.core.subnet/reduce-subnet`
   on `:put-blob` and `:publish-pointer` under `default-infra-policy`.
   Returns `[updated-full-node {:ok? bool :status int :error ...}]`."
  [full-node sender-pubkey blob ptr]
  (let [blob-res (subnet/reduce-subnet (:subnet-state full-node)
                                       {:type :put-blob
                                        :sender sender-pubkey
                                        :blob blob
                                        :now-ms 1000})]
    (if-not (:applied? blob-res)
      [full-node {:ok? false
                  :status 403
                  :stage :put-blob
                  :error (or (:error blob-res) :blob-admission-rejected)}]
      (let [ptr-res (subnet/reduce-subnet (:state blob-res)
                                          {:type :publish-pointer
                                           :sender sender-pubkey
                                           :pointer ptr
                                           :now-ms 1000})]
        (if-not (:applied? ptr-res)
          [full-node {:ok? false
                      :status 403
                      :stage :publish-pointer
                      :error (or (:error ptr-res) :pointer-admission-rejected)}]
          [(assoc full-node :subnet-state (:state ptr-res))
           {:ok? true
            :status 200
            :cid (:blob/cid blob)
            :path (:pointer/path ptr)}])))))

(defn sim-http-post-directory-pop
  "Simulates full-node `POST /directory/v1/<net>/<nick>` by verifying the PoP and
   signing an authority-attested descriptor via `hub-identity/sign-directory-descriptor`."
  [full-node pop-map]
  (let [pop-kw {:domain (or (get pop-map "domain") (:domain pop-map))
                :nickname (or (get pop-map "nickname") (:nickname pop-map))
                :pubkey (or (get pop-map "pubkey") (:pubkey pop-map))
                :home-set (or (get pop-map "home_set") (:home-set pop-map))
                :epoch (long (or (get pop-map "epoch") (:epoch pop-map) (:epoch full-node)))
                :pop-signature (or (get pop-map "pop_signature") (:pop-signature pop-map))}
        signed (hub-identity/sign-directory-descriptor (:dir-privkey full-node)
                                                       (:dir-pubkey full-node)
                                                       pop-kw
                                                       {:issued-epoch (:epoch full-node)
                                                        :expires-epoch (+ (long (:epoch full-node)) 720)})]
    (if-not signed
      [full-node {:ok? false :status 400 :error :invalid-directory-pop}]
      [(assoc-in full-node [:directory (:nickname pop-kw)] signed)
       {:ok? true :status 200 :descriptor signed}])))

(defn dispatch-emitted-effects
  "Mechanical effect interpreter for the fidelity harness: ONLY acts on explicit
   `:effects` or `:net-envelopes` actually emitted by `hub-dispatch/handle-command`.
   Never cheats by synthesizing server actions the node did not emit."
  [full-node sender-pubkey res]
  (let [effects (or (:effects res) [])
        envs (hub-common/fx-envelopes res)]
    (reduce (fn [[fn-st outcomes] eff]
              (case (or (when (and (= :fx/http (:fx/type eff)) (= :request (:op eff)))
                          (:action eff))
                        (:op eff)
                        (:effect eff))
                (:post-directory :http/post-directory)
                (let [[fn' out] (sim-http-post-directory-pop fn-st (:pop eff))]
                  [fn' (conj outcomes (assoc out :effect :http/post-directory))])

                (:replicate-pointer :http/replicate-pointer)
                (let [[fn' out] (sim-http-put-blob-and-pointer fn-st sender-pubkey (:blob eff) (:pointer eff))]
                  [fn' (conj outcomes (assoc out :effect :http/replicate-pointer))])

                [fn-st outcomes]))
            [full-node {:envelopes-emitted (count envs) :effect-outcomes []}]
            effects)))

;; =============================================================================
;; 3. D-D: Deterministic 1-Epoch Lagged Mempool + `trigger-auto-sync!`
;; =============================================================================

(defn submit-transfer-to-mempool
  "Enqueues a signed transfer envelope from `exec-transfer` into `full-node`'s
   unfinalized `:mempool` (simulating 1-epoch BFT finalization lag)."
  [full-node tx-res]
  (let [tx-env (first (hub-common/fx-envelopes tx-res))
        inner-ev (or (get-in tx-env [:body :payload :event]) (:event tx-env))
        payload-bytes (or (get-in tx-env [:body :body :payload])
                          (get-in inner-ev [:message :payload]))
        decoded (when payload-bytes (fressian/decode-wire payload-bytes))
        tx-obj (or (:transfer decoded) decoded)]
    (if tx-obj
      (update full-node :mempool conj tx-obj)
      full-node)))

(defn trigger-auto-sync!
  "Interleaves a background `auto-sync` tick against `node` using `full-node`'s
   CURRENT (pre-finalization) finalized `:ledger` snapshot via real `hub-sync/apply-verified-chain-state-snapshot`."
  [full-node node]
  (let [ledger-id (or (:principal-id node) (:pubkey node))
        acct (or (get-in full-node [:ledger ledger-id])
                 (get-in full-node [:ledger (:pubkey node)])
                 {:balance 0 :seq 0 :deps []})
        snap {:pubkey (:pubkey node)
              :principal-id (:principal-id node)
              :balance (long (or (:balance acct) 0))
              :spendable (long (or (:balance acct) 0))
              :seq (long (or (:seq acct) 0))
              :deps (vec (or (:deps acct) []))
              :finalized-epoch (:epoch full-node)
              :network-generation (long (or (:network-generation (:state node)) 1))}
        st' (hub-sync/apply-verified-chain-state-snapshot (:state node) snap)]
    (assoc node :state st')))

(defn advance-epoch!
  "Finalizes all pending `:mempool` transfers in order against `full-node`'s `:ledger`,
   recording any replay/seq-mismatch rejections explicitly (zero silent drops)."
  [full-node]
  (let [next-ep (inc (long (:epoch full-node)))
        {:keys [ledger rejected]}
        (reduce (fn [{:keys [ledger rejected]} tx]
                  (let [sender (:sender tx)
                        before-seq (long (or (get-in ledger [sender :seq]) 0))
                        ledger' (account/apply-transfer ledger tx)
                        after-seq (long (or (get-in ledger' [sender :seq]) 0))]
                    (if (> after-seq before-seq)
                      {:ledger ledger' :rejected rejected}
                      {:ledger ledger
                       :rejected (conj rejected {:reason :seq-replay-or-invalid
                                                 :tx-seq (:seq tx)
                                                 :expected-seq (inc before-seq)})})))
                {:ledger (:ledger full-node) :rejected (:rejected-txs full-node)}
                (:mempool full-node))]
    (assoc full-node
           :epoch next-ep
           :ledger ledger
           :mempool []
           :rejected-txs rejected)))

;; =============================================================================
;; 4. Node Factory
;; =============================================================================

(defn make-fidelity-node
  "Creates an isolated light node wired to `full-node`'s directory authority."
  [node-name full-node & [{:keys [seed subnet-id subscribed-subnets balance]
                           :or {subnet-id "bitecho.org/dev"
                                subscribed-subnets #{"bitecho.org/dev" "bitecho.org/lab-01" "global"}
                                balance 50000}}]]
  (let [kp (crypto/generate-keypair (or seed (str "fid-" (name node-name))))
        pub-hex (str/lower-case (fressian/bytes->hex (:public kp)))
        priv-hex (str/lower-case (fressian/bytes->hex (:private kp)))
        pqc-info (derive-mldsa65-pqc (:private kp))
        signer (:signer pqc-info)
        st (-> (hub-persistence/init-light-state {:pubkey pub-hex
                                                  :principal-id (:principal-id signer)
                                                  :sig-alg :mldsa65}
                                                 {:subnet-id subnet-id
                                                  :subscribed-subnets subscribed-subnets
                                                  :epoch (:epoch full-node)
                                                  :directory-pubkey (:dir-pubkey full-node)})
               (assoc :account {:balance (long balance)
                                :spendable (long balance)
                                :seq 0
                                :deps []}
                      :transfer-seq 0
                      :network-generation 1))]
    {:name node-name
     :pubkey pub-hex
     :principal-id (:principal-id signer)
     :privkey (:private kp)
     :privkey-hex priv-hex
     :mldsa65-signer signer
     :pqc-opts (:opts pqc-info)
     :state st}))

;; =============================================================================
;; 5. The 5 Red-before-Green Bug Reproduction Scenarios (F1–F5)
;; =============================================================================

(defn repro-f1-autosync-seq-clobber
  "F1 (Class D-D, S4): Back-to-back transfers #1 (seq 1) and #2 (seq 2) sit in the
   1-epoch lagged mempool; `trigger-auto-sync!` fires with pre-finalization snapshot
   (`seq 0`); transfer #3 is submitted; `advance-epoch!` finalizes mempool.
   Expected (GREEN): all 3 transfers finalize (seq 1, 2, 3), 0 rejections.
   On `a1d67b2` (RED): `apply-account-sync` regresses local `:seq` 2 -> 0, so
   transfer #3 signs duplicate `seq 1` and is rejected by the validator."
  []
  (let [fn0 (init-sim-full-node {})
        alpha (make-fidelity-node :alpha fn0 {:seed "f1-alpha" :balance 50000})
        beta (make-fidelity-node :beta fn0 {:seed "f1-beta" :balance 10000})
        fn1 (assoc fn0 :ledger {(or (:principal-id alpha) (:pubkey alpha)) {:balance 50000 :seq 0 :deps []}
                                (:pubkey beta) {:balance 10000 :seq 0 :deps []}})
        ;; Transfer #1 (seq 1) & #2 (seq 2) submitted before finalization
        [a1 r1 _] (exec-cli-args alpha ["transfer" "--to" (:pubkey beta) "--amount" "1000" "--burn" "0"])
        fn2 (submit-transfer-to-mempool fn1 r1)
        [a2 r2 _] (exec-cli-args a1 ["transfer" "--to" (:pubkey beta) "--amount" "1000" "--burn" "0"])
        fn3 (submit-transfer-to-mempool fn2 r2)
        ;; Background auto-sync fires BEFORE epoch finalization (snapshot still has seq 0!)
        a3 (trigger-auto-sync! fn3 a2)
        seq-after-sync (long (or (get-in (:state a3) [:account :seq]) 0))
        ;; Transfer #3 submitted immediately after auto-sync
        [_a4 r3 _] (exec-cli-args a3 ["transfer" "--to" (:pubkey beta) "--amount" "1000" "--burn" "0"])
        fn4 (submit-transfer-to-mempool fn3 r3)
        ;; Finalize epoch
        fn5 (advance-epoch! fn4)
        final-beta (get-in fn5 [:ledger (:pubkey beta) :balance])
        rejected (:rejected-txs fn5)
        ok? (and (= 2 seq-after-sync)
                 (empty? rejected)
                 (= 13000 final-beta))]
    {:bug :F1
     :class :D-D
     :ok? ok?
     :evidence {:seq-after-autosync seq-after-sync
                :final-beta-balance final-beta
                :rejected-txs rejected}}))

(defn repro-f2-capability-publish-403
  "F2 (Class D-B/D-C, S1): Alpha publishes a capability on `bitecho.org/dev`;
   `sim-full-node` enforces real `core/infra/default-infra-policy` + `core/subnet/reduce-subnet`.
   Expected (GREEN): HTTP replication succeeds (`200`) and cold Beta can resolve it.
   On `a1d67b2` (RED): `reduce-subnet` rejects `:put-blob` (`application/x-bitecho-capability`)
   and `:publish-pointer` (`subnet/*/capability/<pubkey>/*`) with HTTP 403."
  []
  (let [fn0 (init-sim-full-node {:subnet-id "bitecho.org/dev"})
        alpha (make-fidelity-node :alpha fn0 {:seed "f2-alpha"})
        [_a1 pub-res _] (exec-cli-args alpha ["capability-publish"
                                              "--subnet-id" "bitecho.org/dev"
                                              "--capability-id" "s20261204-cap-f2"
                                              "--capability-type" "storage/blob-pinning"
                                              "--price-echo" "25"
                                              "--burn-floor" "5"])
        blob (hub-common/fx-reply pub-res "blob")
        ptr (hub-common/fx-reply pub-res "pointer")
        [_fn1 rep-out] (sim-http-put-blob-and-pointer fn0 (:pubkey alpha) blob ptr)
        ok? (and (true? (hub-common/fx-reply pub-res "ok"))
                 (true? (:ok? rep-out))
                 (= 200 (:status rep-out)))]
    {:bug :F2
     :class :D-C
     :ok? ok?
     :evidence {:publish-ok (hub-common/fx-reply pub-res "ok")
                :replication-outcome rep-out}}))

(defn repro-f3-spend-dac-cli-flags
  "F3 (Class D-A, S2): Issuer runs real CLI argv `spend-dac-issue` with `--dac-id`,
   `--holder`, `--cap`, `--allowed-ops` through `cli/build-cmd-map`.
   Expected (GREEN): `build-cmd-map` maps all flags and `handle-command` returns `ok: true`.
   On `a1d67b2` (RED): `cli/build-cmd-map` has no `spend-dac-issue` branch, drops all flags,
   and `handle-command` fails with `missing-dac-id`."
  []
  (let [fn0 (init-sim-full-node {})
        issuer (make-fidelity-node :issuer fn0 {:seed "f3-issuer"})
        holder (make-fidelity-node :holder fn0 {:seed "f3-holder"})
        [_ res cmd-map] (exec-cli-args issuer ["spend-dac-issue"
                                               "--dac-id" "s20261204-dac-f3"
                                               "--holder" (:pubkey holder)
                                               "--cap" "5000"
                                               "--allowed-ops" "transfer"])
        ok? (true? (hub-common/fx-reply res "ok"))]
    {:bug :F3
     :class :D-A
     :ok? ok?
     :evidence {:built-cmd-map cmd-map
                :response (hub-common/fx-reply res)}}))

(defn repro-f4-directory-register-cold-lookup
  "F4 (Class D-B/D-C, S3): Alpha runs real CLI argv `directory-register --name ...`.
   The mechanical harness ONLY executes explicit `:effects` emitted by `handle-command`
   (zero test-body `sign-directory-descriptor` cheating!). Cold Beta then queries the
   directory on `sim-full-node` and runs `directory-lookup`.
   Expected (GREEN): Alpha emits `:http/post-directory` -> `sim-full-node` signs & stores
   descriptor -> cold Beta lookup returns `ok: true`.
   On `a1d67b2` (RED): `exec-directory-register` emits 0 effects and 0 net-envelopes,
   so cold Beta lookup fails with `directory-entry-not-found`."
  []
  (let [fn0 (init-sim-full-node {})
        alpha (make-fidelity-node :alpha fn0 {:seed "f4-alpha"})
        beta (make-fidelity-node :beta fn0 {:seed "f4-beta"})
        [_ reg-res _] (exec-cli-args alpha ["directory-register" "--name" "s20261204-f4-nick"])
        [fn1 _] (dispatch-emitted-effects fn0 (:pubkey alpha) reg-res)
        ;; Cold Beta fetches from sim-full-node directory (returns nil if Alpha never propagated!)
        fetched-desc (get-in fn1 [:directory "s20261204-f4-nick"])
        lookup-argv (if fetched-desc
                      ["directory-lookup" "--name" "s20261204-f4-nick"]
                      ["directory-lookup" "--name" "s20261204-f4-nick"])
        [_ lookup-res _] (if fetched-desc
                           (let [cmd (assoc (cli/build-cmd-map "directory-lookup" (rest lookup-argv))
                                            "descriptor" fetched-desc)
                                 r (handle-cmd-v2 beta cmd)]
                             [(assoc beta :state (:state r)) r cmd])
                           (exec-cli-args beta lookup-argv))
        ok? (and (true? (hub-common/fx-reply reg-res "ok"))
                 (some? fetched-desc)
                 (true? (hub-common/fx-reply lookup-res "ok")))]
    {:bug :F4
     :class :D-B
     :ok? ok?
     :evidence {:register-ok (hub-common/fx-reply reg-res "ok")
                :effects-emitted (vec (or (:effects reg-res) []))
                :envelopes-emitted (count (hub-common/fx-envelopes reg-res))
                :server-has-descriptor? (some? fetched-desc)
                :cold-lookup-error (hub-common/fx-reply lookup-res "error")}}))

(defn repro-f5-storage-put-text-and-negative-space
  "F5 (Class D-A + Negative Space, S8):
   (a) Real CLI argv `storage-put --text \"hello-bip035\"` -> `storage-get` must return `\"hello-bip035\"`.
   (b) Negative space: `storage-put` with NO payload flags must fail closed (`ok: false`, `missing-storage-data`).
   On `a1d67b2` (RED): both fail — `--text` silently encrypts `nil`, and missing payload returns `ok: true`."
  []
  (let [fn0 (init-sim-full-node {})
        alpha (make-fidelity-node :alpha fn0 {:seed "f5-alpha"})
        [a1 put-text-res _] (exec-cli-args alpha ["storage-put"
                                                  "--subnet-id" "bitecho.org/dev"
                                                  "--slot" "s20261204-f5-text"
                                                  "--mode" "reset"
                                                  "--local-only"
                                                  "--text" "hello-bip035"])
        [a2 get-text-res _] (exec-cli-args a1 ["storage-get"
                                               "--subnet-id" "bitecho.org/dev"
                                               "--slot" "s20261204-f5-text"])
        [_ empty-put-res _] (exec-cli-args a2 ["storage-put"
                                               "--subnet-id" "bitecho.org/dev"
                                               "--slot" "s20261204-f5-empty"
                                               "--mode" "reset"
                                               "--local-only"])
        got-data (hub-common/fx-reply get-text-res "data")
        empty-rejected? (false? (hub-common/fx-reply empty-put-res "ok"))
        ok? (and (= "hello-bip035" got-data)
                 empty-rejected?)]
    {:bug :F5
     :class :D-A
     :ok? ok?
     :evidence {:text-put-ok (hub-common/fx-reply put-text-res "ok")
                :text-get-data got-data
                :empty-put-ok (hub-common/fx-reply empty-put-res "ok")
                :empty-put-rejected? empty-rejected?}}))

(defn run-all-red-before-green-probes
  "Runs all 5 fidelity bug probes (`F1`–`F5`) and returns a structured report."
  []
  (let [probes [(repro-f1-autosync-seq-clobber)
                (repro-f2-capability-publish-403)
                (repro-f3-spend-dac-cli-flags)
                (repro-f4-directory-register-cold-lookup)
                (repro-f5-storage-put-text-and-negative-space)]]
    {:total (count probes)
     :red-count (count (remove :ok? probes))
     :green-count (count (filter :ok? probes))
     :probes probes}))
