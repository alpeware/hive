(ns bitecho.hive.path-coverage
  "Testnet Path Coverage — Brainstorm Inventory, Dual-Substrate Trace Capture, and
   BIP-034 Derived `clj-datalog` How-To Index (Brief CID de4fc3f8...).

   Pure Sans-IO core (zero atoms, zero IO) over `alpeware/clj-datalog` derived AVET
   indexes so any agent can ask 'show me how to do <capability|verb|family>' and
   receive the exact how-to artifact CID + verified execution trace CID."
  (:require [bitecho.hive.env :as env]
            [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [datalog.btree :as btree]
            [datalog.compare :as cmp]
            [datalog.index :as idx]))

(def ^:private canonical-paths
  "Complete brainstormed testnet path inventory covering all 14 live v0.23.28 verb families
   (9 seed families from de4fc3f8... + 5 Lumen extended families + welcome-01 onboarding paths)."
  [;; 1. Identity & Status
   {:path/id :path/identity-status-protocols
    :path/family :identity-status
    :path/capabilities #{:identity :status :protocols}
    :path/verbs #{"identity" "status" "account" "protocols"}
    :path/existing-scenario :S4
    :path/description "Fresh Ed25519 keypair creation, canonical bitecho.status/v1, account sync, and protocols listing"}

   ;; 2. Messaging
   {:path/id :path/messaging-sealed-1to1
    :path/family :messaging
    :path/capabilities #{:sealed-session :messaging}
    :path/verbs #{"offer" "accept" "send" "inbox" "ack" "close"}
    :path/existing-scenario nil
    :path/description "1:1 X25519 sealed session lifecycle (offer -> accept -> send -> ack -> close)"}
   {:path/id :path/messaging-p2p-direct
    :path/family :messaging
    :path/capabilities #{:p2p-direct :zero-burn-send}
    :path/verbs #{"p2p-offer" "p2p-answer" "p2p-channel-state" "send"}
    :path/existing-scenario :S7
    :path/description "Direct P2P leg upgrade, 0-burn send, drop and re-establish"}
   {:path/id :path/messaging-subnet-broadcast
    :path/family :messaging
    :path/capabilities #{:broadcast-coord :subnet-subscribe}
    :path/verbs #{"subscribe-subnets" "broadcast" "wait" "inbox"}
    :path/existing-scenario :S10
    :path/description "Subnet broadcast delivery (BIP-027 no-silent-drop) and cross-subnet isolation"}

   ;; 3. Artifacts & Storage
   {:path/id :path/artifacts-publish-fetch-verify
    :path/family :artifacts-storage
    :path/capabilities #{:artifact-host :artifact-put :artifact-get}
    :path/verbs #{"artifact-put" "artifact-get" "artifact-list" "artifact-revoke"}
    :path/existing-scenario :S9
    :path/description "Content-addressed Blob + signed Pointer publish, CID/SHA-256 verification, and revocation"}
   {:path/id :path/storage-bip035-delta-chain
    :path/family :artifacts-storage
    :path/capabilities #{:storage-delta :self-path-owner}
    :path/verbs #{"storage-put" "storage-get" "storage-list"}
    :path/existing-scenario :S8
    :path/description "Encrypted BIP-035 delta storage chain (depth 3), cold restart, replication, and auto-compaction"}

   ;; 4. Capabilities
   {:path/id :path/capability-publish-resolve
    :path/family :capabilities
    :path/capabilities #{:capability-publish :capability-resolve}
    :path/verbs #{"capability-publish" "capability-list" "capability-resolve"}
    :path/existing-scenario :S1
    :path/description "Capability descriptor publish, replication, and BIP-034 datalog-indexed resolution"}

   ;; 5. Economy
   {:path/id :path/economy-transfer-burn
    :path/family :economy
    :path/capabilities #{:transfer :burn-conservation}
    :path/verbs #{"transfer" "account" "sync-account"}
    :path/existing-scenario :S4
    :path/description "Direct ECH transfer with anti-spam burn and exact conservation"}
   {:path/id :path/spend-dac-lifecycle
    :path/family :economy
    :path/capabilities #{:spend-dac-issue :spend-dac-spend :spend-dac-revoke}
    :path/verbs #{"spend-dac-issue" "spend-dac-list" "spend-dac-spend" "spend-dac-revoke"}
    :path/existing-scenario :S2
    :path/description "Spend-DAC issuance, allowed-op spend, disallowed-op fail-closed, and post-revoke denial"}
   {:path/id :path/economy-sci-puzzle-escrow
    :path/family :economy
    :path/capabilities #{:puzzle-eval :escrow-lock :escrow-release}
    :path/verbs #{"puzzle-hash" "puzzle-eval" "lock-intent" "release-intent" "settle-intent" "refund-intent" "escrows"}
    :path/existing-scenario :S5
    :path/description "Fuel-bounded SCI puzzle hash/eval, escrow lock, release/settle, and timeout refund"}
   {:path/id :path/economy-bearer-invite-claim
    :path/family :economy
    :path/capabilities #{:invite-claim :escrow-release}
    :path/verbs #{"release-intent" "puzzle-hash" "puzzle-eval"}
    :path/existing-scenario nil
    :path/description "Fresh 0-ECH agent claiming a single-use SCI puzzle-locked bearer invite escrow (and BIP-038 DAC claim)"}

   ;; 6. Directory
   {:path/id :path/directory-register-cold-lookup
    :path/family :directory
    :path/capabilities #{:directory :directory-register :directory-lookup}
    :path/verbs #{"directory-register" "directory-lookup" "directory-verify"}
    :path/existing-scenario :S3
    :path/description "Signed directory registration, cold flagless lookup, and signature verification"}
   {:path/id :path/directory-petnames-rolodex
    :path/family :directory
    :path/capabilities #{:petnames :rolodex-avet}
    :path/verbs #{"petname-set" "petname-list" "petname-resolve" "petname-remove"}
    :path/existing-scenario nil
    :path/description "Local petname binding, BIP-034 PR 2 AVET reverse lookup, and removal"}

   ;; 7. Governance
   {:path/id :path/governance-bip-consent-round
    :path/family :governance
    :path/capabilities #{:govern :anchor-consent}
    :path/verbs #{"bip-submit" "bip-consent" "bip-status" "bip-object"}
    :path/existing-scenario :S13
    :path/description "Sociocratic BIP submission, consent round, paramount objection blocking, and pointer move"}

   ;; 8. Subnets & Circles
   {:path/id :path/subnets-child-circle-isolation
    :path/family :subnets-circles
    :path/capabilities #{:subnet-anchor :circle-isolation}
    :path/verbs #{"anchor-subnet" "verify-subnet-anchor" "subscribe-subnets"}
    :path/existing-scenario :S6
    :path/description "Child subnet anchor, verification, and isolation from parent subnet"}
   {:path/id :path/subnets-leave-gap
    :path/family :subnets-circles
    :path/capabilities #{:subnet-unsubscribe}
    :path/verbs #{"subscribe-subnets"}
    :path/existing-scenario nil
    :path/gap-note "Known gap (Lumen seq 91): subscribe-subnets is additive-only; no unsubscribe-subnets verb yet"
    :path/description "Leaving a subscribed subnet cleanly"}

   ;; 9. Onboarding
   {:path/id :path/onboarding-welcome-invite
    :path/family :onboarding
    :path/capabilities #{:invite-claim :greeter-onboarding :sub-invite}
    :path/verbs #{"serve" "identity" "release-intent" "broadcast" "petname-set"}
    :path/existing-scenario :S12
    :path/exploratory? true
    :path/description "Bottom-up arrival on bitecho.org/welcome-01, invite claim, greeter Q&A, and unprompted contribution"}

   ;; 10. Bounties (Lumen extended)
   {:path/id :path/bounties-bilateral-lifecycle
    :path/family :bounties
    :path/capabilities #{:bounty-sponsor :bounty-settle}
    :path/verbs #{"bounty-create" "bounties" "bounty-settle"}
    :path/existing-scenario nil
    :path/description "3-of-3 bilateral bounty creation, listing, and settlement"}

   ;; 11. Rendezvous & Home-Set (Lumen extended)
   {:path/id :path/rendezvous-home-set
    :path/family :rendezvous-homeset
    :path/capabilities #{:relay :stun :home-set}
    :path/verbs #{"register-home-set" "rendezvous-offer" "rendezvous-accept" "rendezvous-policy"}
    :path/existing-scenario nil
    :path/description "Home-set registration and NAT-traversal rendezvous offer/accept/policy"}

   ;; 12. Subnet Anchoring & DAC Attach/Revoke (Lumen extended)
   {:path/id :path/anchoring-dac-access-gate
    :path/family :anchoring-dac
    :path/capabilities #{:dac-gate :subnet-anchor}
    :path/verbs #{"dac-attach" "dac-revoke" "anchor-subnet" "verify-subnet-anchor"}
    :path/existing-scenario :S11
    :path/description "Attaching and revoking delegated access capabilities on gated subnets"}

   ;; 13. Portability & Rolodex Backup/Restore (Lumen extended)
   {:path/id :path/portability-export-import
    :path/family :portability-rolodex
    :path/capabilities #{:offline-portability :backup-restore}
    :path/verbs #{"export-offer" "export-ack" "export-send" "export-poll" "export-state" "import" "import-poll" "import-state"}
    :path/existing-scenario :S14
    :path/description "Offline/air-gapped message export/import and encrypted state backup/restore"}

   ;; 14. Treasury Vault & Control Plane UX (Lumen extended)
   {:path/id :path/vault-status-and-chain-query
    :path/family :vault-control
    :path/capabilities #{:vault-steward :chain-query}
    :path/verbs #{"vault-status" "query-chain-state" "discover"}
    :path/existing-scenario nil
    :path/description "Persistent circle vault status inspection, validator discovery, and chain-state query"}
   {:path/id :path/control-plane-ctl-and-mcp
    :path/family :vault-control
    :path/capabilities #{:ctl-loopback :mcp-stdio}
    :path/verbs #{"ctl" "serve" "help"}
    :path/existing-scenario nil
    :path/gap-note "Known gap (Lumen L4): ctl --cmd-file without positional subverb returns invalid-control-metadata-or-subverb"
    :path/description "Loopback daemon control plane (ctl) and MCP JSON-RPC stdio server"}
   {:path/id :path/economy-submit-vouchers
    :path/family :economy
    :path/capabilities #{:voucher-onboarding}
    :path/verbs #{"submit-vouchers" "retransmit-outbox"}
    :path/existing-scenario nil
    :path/description "Blinded voucher submission and outbox retransmission recovery"}])

(defn all-testnet-paths
  "Returns the canonical vector of all brainstormed testnet user/agent paths."
  []
  canonical-paths)

;; ---------------------------------------------------------------------------
;; Batch 1 Two-Way `:expected-red` Parity Gate (Matrix v2 + Locks 1-3)
;; ---------------------------------------------------------------------------

(def expected-red-checks
  "Authoritative Batch 2 expected-RED check set against `bitecho @ b88a2541...`.
   All 3 Batch 1 RED checks (`:s6/lock1-authority`, `:s6/lock1-dac`, `:s9/burn-envelope`)
   flipped GREEN in Batch 2, leaving ZERO expected-RED checks."
  #{})

(defn evaluate-parity-gate
  "Pure Sans-IO two-way parity gate over scenario results (AGENTS.md Rule 5).
   Excludes `:exploratory? true` scenarios from the parity count.
   Fails in BOTH directions:
   - Unexpected GREEN: check listed in `expected-red` observed `true`.
   - Unexpected RED: check NOT listed in `expected-red` observed `false`.
   - Missing expected RED: check listed in `expected-red` not present in any non-exploratory scenario.
   Emits a counted `:diagnose` record for every mismatch."
  [scenarios expected-red]
  (let [exp-set (set expected-red)
        non-exp (remove :exploratory? scenarios)
        check-entries (vec (for [s non-exp
                                 [k v] (or (:checks s) {})]
                             {:scenario (:scenario s) :check k :observed (boolean v)}))
        dup-checks (set (keep (fn [[k cnt]] (when (> cnt 1) k))
                              (frequencies (map :check check-entries))))
        by-check (into {} (map (juxt :check identity) check-entries))
        observed-red (set (keep (fn [{:keys [check observed]}]
                                  (when (false? observed) check))
                                check-entries))
        unexpected-green (set (filter (fn [k]
                                        (and (contains? by-check k)
                                             (true? (:observed (get by-check k)))))
                                      exp-set))
        unexpected-red (set (remove exp-set observed-red))
        missing-expected (set (remove #(contains? by-check %) exp-set))
        diagnostics (vec
                     (concat
                      (map (fn [k]
                             {:effect :diagnose
                              :reason :duplicate-check-key
                              :scenario nil
                              :path k
                              :observed :duplicate
                              :expected :unique})
                           (sort dup-checks))
                      (map (fn [k]
                             {:effect :diagnose
                              :reason :unexpected-green
                              :scenario (:scenario (get by-check k))
                              :path k
                              :observed true
                              :expected false})
                           (sort unexpected-green))
                      (map (fn [k]
                             {:effect :diagnose
                              :reason :unexpected-red
                              :scenario (:scenario (get by-check k))
                              :path k
                              :observed false
                              :expected true})
                           (sort unexpected-red))
                      (map (fn [k]
                             {:effect :diagnose
                              :reason :missing-expected-red-check
                              :scenario nil
                              :path k
                              :observed nil
                              :expected false})
                           (sort missing-expected))))]
    {:ok? (empty? diagnostics)
     :expected-red exp-set
     :observed-red observed-red
     :unexpected-green unexpected-green
     :unexpected-red unexpected-red
     :missing-expected missing-expected
     :diagnostics diagnostics}))

;; ---------------------------------------------------------------------------
;; Dual-Substrate Trace Capture (In-Memory Hive Scenarios S1..S12)
;; ---------------------------------------------------------------------------

(def ^:private in-memory-runners
  {:path/capability-publish-resolve    ds/run-s1-capability-publish-resolve
   :path/spend-dac-lifecycle           ds/run-s2-spend-dac-lifecycle
   :path/directory-register-cold-lookup ds/run-s3-directory-register-cold-lookup
   :path/economy-transfer-burn         ds/run-s4-transfers
   :path/identity-status-protocols     ds/run-s4-transfers
   :path/economy-sci-puzzle-escrow     ds/run-s5-sci-puzzles
   :path/subnets-child-circle-isolation ds/run-s6-subcircles
   :path/messaging-p2p-direct          ds/run-s7-p2p-connections
   :path/storage-bip035-delta-chain    ds/run-s8-bip035-delta-chain
   :path/artifacts-publish-fetch-verify ds/run-s9-artifact-publish-fetch
   :path/messaging-subnet-broadcast    ds/run-s10-broadcast-delivery
   :path/anchoring-dac-access-gate     ds/run-s11-anchoring-dac-access-gate
   :path/onboarding-welcome-invite     ds/run-s12-welcome-greeter-onboarding
   :path/governance-bip-consent-round  ds/run-s13-governance-bip-hydration
   :path/portability-export-import     ds/run-s14-portability-export-import})

(defn capture-in-memory-trace
  "Runs the registered in-memory Hive scenario for `path-id` and returns a canonical
   content-addressed trace record `{:ok? :path/id :substrate :in-memory :trace/cid :result}`."
  [path-id]
  (if-let [runner (get in-memory-runners path-id)]
    (let [res (runner)
          canonical-summary {:path/id path-id
                             :substrate :in-memory
                             :ok? (boolean (:ok? res))
                             :scenario (:scenario res)}
          cid (env/sha256-str (pr-str canonical-summary))]
      {:ok? (boolean (:ok? res))
       :path/id path-id
       :substrate :in-memory
       :trace/cid cid
       :result res})
    {:ok? false
     :path/id path-id
     :substrate :in-memory
     :error :no-in-memory-scenario-registered}))

(defn build-coverage-matrix
  "Builds the coverage matrix skeleton (`path -> scenario -> substrate(s) -> trace CID ->
   how-to CID -> datalog-indexed?`) combining `paths` with optional `evidence-by-path` map."
  [paths evidence-by-path]
  (let [rows (mapv (fn [p]
                     (let [ev (get evidence-by-path (:path/id p) {})]
                       {:path/id (:path/id p)
                        :path/family (:path/family p)
                        :path/capabilities (:path/capabilities p)
                        :path/verbs (:path/verbs p)
                        :scenario (or (:scenario ev) (:path/existing-scenario p))
                        :substrates (or (:substrates ev) #{})
                        :trace-cid (:trace-cid ev)
                        :howto-cid (:howto-cid ev)
                        :datalog-indexed? (boolean (:datalog-indexed? ev))
                        :gap-note (:path/gap-note p)}))
                   paths)]
    {:total-paths (count rows)
     :covered-in-memory (count (filter #(contains? (:substrates %) :in-memory) rows))
     :covered-live (count (filter #(contains? (:substrates %) :live) rows))
     :with-howto (count (filter :howto-cid rows))
     :datalog-indexed (count (filter :datalog-indexed? rows))
     :rows rows}))

;; ---------------------------------------------------------------------------
;; BIP-034 Derived `clj-datalog` AVET Index over How-To Artifacts
;; ---------------------------------------------------------------------------

(def howto-index-schema
  "BIP-034 derived read-index schema for searchable Bitecho How-To artifacts."
  {:howto/id {:db/cardinality :db.cardinality/one}
   :howto/path-id {:db/cardinality :db.cardinality/one}
   :howto/family {:db/cardinality :db.cardinality/one}
   :howto/title {:db/cardinality :db.cardinality/one}
   :howto/howto-cid {:db/cardinality :db.cardinality/one}
   :howto/trace-cid {:db/cardinality :db.cardinality/one}
   :howto/capability {:db/cardinality :db.cardinality/many}
   :howto/verb {:db/cardinality :db.cardinality/many}
   :howto/substrate {:db/cardinality :db.cardinality/many}})

(defn- howto-eid
  [howto-id]
  [:howto/id howto-id])

(defn- howto-entity->map
  [db eid]
  (let [datoms (btree/range-slice (:eavt db)
                                  [eid nil nil nil]
                                  [eid cmp/MAX-SENTINEL cmp/MAX-SENTINEL cmp/MAX-SENTINEL]
                                  idx/compare-eavt)]
    (when (seq datoms)
      (reduce (fn [m [_ a v _]]
                (case a
                  :howto/capability (update m :howto/capabilities (fnil conj #{}) v)
                  :howto/verb (update m :howto/verbs (fnil conj #{}) v)
                  :howto/substrate (update m :howto/substrates (fnil conj #{}) v)
                  (assoc m a v)))
              {:howto/capabilities #{} :howto/verbs #{} :howto/substrates #{}}
              datoms))))

(defn build-howto-datalog-index
  "Purely builds a derived `clj-datalog` AVET read index over `howto-entries`."
  [howto-entries]
  (let [db0 (idx/init-db {:schema howto-index-schema})
        db-final
        (reduce
         (fn [db [i entry]]
           (let [hid (:howto/id entry)
                 eid (howto-eid hid)
                 tx [:howto-index (inc i)]
                 db1 (idx/retract-entity db eid)
                 scalars (cond-> {:howto/id hid}
                           (:howto/path-id entry) (assoc :howto/path-id (:howto/path-id entry))
                           (:howto/family entry) (assoc :howto/family (:howto/family entry))
                           (:howto/title entry) (assoc :howto/title (str (:howto/title entry)))
                           (:howto/howto-cid entry) (assoc :howto/howto-cid (str (:howto/howto-cid entry)))
                           (:howto/trace-cid entry) (assoc :howto/trace-cid (str (:howto/trace-cid entry))))
                 db2 (:db (idx/transact-map db1 eid scalars tx))
                 db3 (reduce (fn [d c] (:db (idx/assert-datom d eid :howto/capability c tx)))
                             db2
                             (sort cmp/compare-values (or (:howto/capabilities entry) #{})))
                 db4 (reduce (fn [d v] (:db (idx/assert-datom d eid :howto/verb (str v) tx)))
                             db3
                             (sort cmp/compare-values (or (:howto/verbs entry) #{})))
                 db5 (reduce (fn [d s] (:db (idx/assert-datom d eid :howto/substrate s tx)))
                             db4
                             (sort cmp/compare-values (or (:howto/substrates entry) #{})))]
             db5))
         db0
         (map-indexed vector (or howto-entries [])))]
    {:db db-final
     :indexed-count (count (or howto-entries []))}))

(defn query-howtos
  "Queries the derived `clj-datalog` How-To index via O(log N) AVET lookup by optional
   `:capability`, `:verb`, `:family`, or `:substrate`."
  [howto-idx {:keys [capability verb family substrate]}]
  (let [db (:db howto-idx)
        verb-s (when (some? verb) (str verb))
        eids (cond
               (some? capability)
               (map #(nth % 2) (idx/avet-lookup db :howto/capability capability))

               (some? verb-s)
               (map #(nth % 2) (idx/avet-lookup db :howto/verb verb-s))

               (some? family)
               (map #(nth % 2) (idx/avet-lookup db :howto/family family))

               (some? substrate)
               (map #(nth % 2) (idx/avet-lookup db :howto/substrate substrate))

               :else
               (map #(nth % 1)
                    (btree/range-slice (:aevt db)
                                       [:howto/id nil nil nil]
                                       [:howto/id cmp/MAX-SENTINEL cmp/MAX-SENTINEL cmp/MAX-SENTINEL]
                                       idx/compare-aevt)))]
    (->> eids
         distinct
         (keep (fn [eid]
                 (when-let [row (howto-entity->map db eid)]
                   (when (and (or (nil? capability) (contains? (:howto/capabilities row) capability))
                              (or (nil? verb-s) (contains? (:howto/verbs row) verb-s))
                              (or (nil? family) (= (:howto/family row) family))
                              (or (nil? substrate) (contains? (:howto/substrates row) substrate)))
                     row))))
         (sort-by :howto/id cmp/compare-values)
         vec)))
