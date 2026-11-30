(ns bitecho.hive.memento-rolodex
  "Pure Sans-IO `.cljc` Memento & Rolodex Projectors and Query Recipes (`HIVE-BIP-002-B` §2.4).

   Security & Correctness Invariants (`F4`):
   - Memento entries MUST be decrypted strictly at the boundary shell before projection;
     zero decryption keys or crypto primitives enter this namespace or `clj-datalog`.
   - Rolodex strictly preserves BIP-016 grow-only revocation semantics: once
     `:rolodex/revoked? true` is asserted for a peer, NO subsequent LWW write can
     un-revoke it (attempts emit a counted `:diagnose` and are rejected)."
  (:require [clj-datalog.index :as idx]))

(def memento-rolodex-schema
  "Recommended `clj-datalog` schema for Memento & Rolodex multi-valued attributes."
  {:memento/tag {:db/cardinality :db.cardinality/many}
   :memento/ref {:db/cardinality :db.cardinality/many}
   :rolodex/trusts {:db/cardinality :db.cardinality/many}})

(defn init-memento-rolodex-db
  "Initializes a `clj-datalog` DB preconfigured with `memento-rolodex-schema`."
  ([] (init-memento-rolodex-db {}))
  ([opts]
   (idx/init-db (update opts :schema #(merge memento-rolodex-schema %)))))

(defn project-memento-entries
  "Projects already-decrypted Memento entry maps (`{:entry-id :topic :tags :refs :summary :tx-seq}`)
   into `db`. Returns `{:db db' :entries-loaded n :rejected [...]}`."
  [db stream-id entries]
  (reduce
   (fn [{:keys [db entries-loaded rejected]} {:keys [entry-id topic tags refs summary tx-seq]}]
     (let [eid [:bitecho/cid (str entry-id)]
           tx [:stream 1 (long (or tx-seq 1)) (str stream-id)]
           base-attrs (cond-> {:entity/type :memento/entry
                               :memento/id (str entry-id)}
                        topic (assoc :memento/topic (str topic))
                        summary (assoc :memento/summary (str summary)))
           r0 (idx/transact-map db eid base-attrs tx)
           r1 (reduce (fn [acc tag]
                        (let [r (idx/assert-datom (:db acc) eid :memento/tag (str tag) tx)]
                          (if (:ok? r)
                            (assoc acc :db (:db r))
                            (update acc :rejected conj r))))
                      {:db (:db r0) :rejected (into rejected (:rejected r0))}
                      (or tags []))
           r2 (reduce (fn [acc ref-id]
                        (let [r (idx/assert-datom (:db acc) eid :memento/ref [:bitecho/cid (str ref-id)] tx)]
                          (if (:ok? r)
                            (assoc acc :db (:db r))
                            (update acc :rejected conj r))))
                      r1
                      (or refs []))]
       {:db (:db r2)
        :entries-loaded (inc (long entries-loaded))
        :rejected (:rejected r2)}))
   {:db db :entries-loaded 0 :rejected []}
   entries))

(defn project-rolodex-events
  "Projects Rolodex events (`:peer-upsert`, `:trust-assert`, `:revoke-peer`) into `db`,
   enforcing BIP-016 grow-only revocation (`F4`): once `:rolodex/revoked? true` is asserted,
   no subsequent event can clear or overwrite it to false.
   Returns `{:db db' :events-loaded n :diagnostics [...] :rejected [...]}`."
  [db stream-id events]
  (reduce
   (fn [{:keys [db events-loaded diagnostics rejected]} ev]
     (let [etype (:event/type ev)
           peer-id (str (:peer-id ev))
           eid [:bitecho/cid peer-id]
           tx [:stream 1 (long (or (:tx-seq ev) 1)) (str stream-id)]
           already-revoked? (true? (idx/lookup-val db eid :rolodex/revoked?))]
       (case etype
         :revoke-peer
         (let [r (idx/assert-datom db eid :rolodex/revoked? true tx)]
           {:db (if (:ok? r) (:db r) db)
            :events-loaded (inc (long events-loaded))
            :diagnostics diagnostics
            :rejected (if (:ok? r) rejected (conj rejected r))})

         :trust-assert
         (let [target-eid [:bitecho/cid (str (:target-peer ev))]
               r (idx/assert-datom db eid :rolodex/trusts target-eid tx)]
           {:db (if (:ok? r) (:db r) db)
            :events-loaded (inc (long events-loaded))
            :diagnostics diagnostics
            :rejected (if (:ok? r) rejected (conj rejected r))})

         :peer-upsert
         (let [unrevoke-attempt? (and already-revoked? (false? (:revoked? ev)))
               diags' (if unrevoke-attempt?
                        (conj diagnostics {:reason :bip016-grow-only-revocation-preserved
                                           :peer-id peer-id
                                           :tx tx})
                        diagnostics)
               attrs (cond-> {:entity/type :rolodex/peer
                              :rolodex/id peer-id}
                       (:petname ev) (assoc :rolodex/petname (str (:petname ev)))
                       (:pubkey ev) (assoc :rolodex/pubkey (str (:pubkey ev)))
                       ;; BIP-016 grow-only: only assert true, NEVER assert false over true
                       (true? (:revoked? ev)) (assoc :rolodex/revoked? true))
               r (idx/transact-map db eid attrs tx)]
           {:db (:db r)
            :events-loaded (inc (long events-loaded))
            :diagnostics diags'
            :rejected (into rejected (:rejected r))})

         ;; Unknown event type -> fail loudly with counted diagnose
         {:db db
          :events-loaded events-loaded
          :diagnostics (conj diagnostics {:reason :unknown-rolodex-event :event ev})
          :rejected rejected})))
   {:db db :events-loaded 0 :diagnostics [] :rejected []}
   events))

(def memento-recall-rules
  "B0 recursive Datalog rules for multi-hop Memento reference recall."
  '[[(memento-linked ?a ?b) [?a :memento/ref ?b]]
    [(memento-linked ?a ?b) [?a :memento/ref ?mid] (memento-linked ?mid ?b)]])

(def rolodex-trust-rules
  "B0 stratified recursive Datalog rules for transitive Rolodex trust excluding revoked peers."
  '[[(active-trust ?a ?b)
     [?a :rolodex/trusts ?b]
     (not [?a :rolodex/revoked? true])
     (not [?b :rolodex/revoked? true])]
    [(trusted-peer ?a ?b)
     (active-trust ?a ?b)]
    [(trusted-peer ?a ?b)
     (active-trust ?a ?mid)
     (trusted-peer ?mid ?b)]])
