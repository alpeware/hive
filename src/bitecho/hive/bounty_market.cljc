(ns bitecho.hive.bounty-market
  "HIVE-BIP-004 Step 1: Pure Sans-IO `.cljc` Generalized Market Bounty,
   `:capability/traces` Consent-as-Capability Projection (`clj-datalog`),
   Interchangeable Meta-Harness Scenario EDN Validation, and Trace Schema v3.

   Zero I/O, fail-closed everywhere, and counted `:diagnose` effects (AGENTS.md Rules 2 & 5)."
  (:require [clojure.string :as str]
            [datalog.index :as idx]
            [datalog.query :as q]))

;; =============================================================================
;; 1. Constants & Predicates
;; =============================================================================

(def ^:const TRACE-CAPABILITY-KIND
  "Capability kind granting explicit opt-in consent for trace collection/publication."
  :capability/traces)

(def valid-trace-scopes
  "Allowed consent scopes ordered from most restrictive to widest."
  #{:scenario-only :subnet-only :public})

(def valid-scenario-transports
  "Allowed transports for interchangeable meta-harness scenario configs."
  #{:in-memory :live})

(defn valid-sha256-hex?
  "Returns true iff `s` is a 64-character hex string."
  [s]
  (boolean (and (string? s) (re-matches #"[0-9a-fA-F]{64}" s))))

(defn valid-spki-pubkey?
  "Returns true iff `s` is an 88-character canonical Ed25519 SPKI hex pubkey."
  [s]
  (boolean (and (string? s) (re-matches #"[0-9a-fA-F]{88}" s))))

(defn normalize-hex
  "Lowercases and trims a hex string if string-typed."
  [s]
  (when (string? s)
    (str/lower-case (str/trim s))))

(defn normalize-trace-scope
  "Normalizes trace/capability scopes so `mealy`'s `:subnet` maps canonically
   to `:subnet-only` (`HIVE-BIP-004`). Returns `nil` when absent."
  [scope]
  (case scope
    :subnet :subnet-only
    scope))

(defn scope-allows?
  "Returns true iff `offered-scope` satisfies `required-scope`.
   Normalizes `:subnet` -> `:subnet-only`.
   `:public` satisfies all scopes; `:subnet-only` satisfies `:subnet-only` & `:scenario-only`;
   `:scenario-only` satisfies only `:scenario-only`."
  [offered-scope required-scope]
  (let [off (normalize-trace-scope offered-scope)
        req (normalize-trace-scope (or required-scope :subnet-only))]
    (cond
      (= off :public) (contains? valid-trace-scopes req)
      (= off :subnet-only) (contains? #{:subnet-only :scenario-only} req)
      (= off :scenario-only) (= req :scenario-only)
      :else false)))

;; =============================================================================
;; 2. Capability & Consent-as-Capability Index (`clj-datalog`)
;; =============================================================================

(defn init-capability-db
  "Initializes an empty `datalog.index` capability database with monotonic causal tx counter."
  []
  (assoc (idx/init-db {}) :hive/tx-seq 0))

(defn transact-capability
  "Projects an agent capability fact into `db` using `datalog.index/transact-map`.
   Requires explicit non-nil `:cap/scope` (fail-closed per HIVE-BIP-004 §2.2).
   Returns `{:ok? true :db db' :entity-id e :rejected []}` or fail-closed error."
  [db cap-map]
  (let [cap-id (:cap/id cap-map)
        cap-cid (normalize-hex (:cap/cid cap-map))
        agent-id (:agent/id cap-map)
        pub (normalize-hex (:agent/pubkey cap-map))
        kind (:cap/kind cap-map)
        scope (normalize-trace-scope (:cap/scope cap-map))
        price (or (:cap/price-ech cap-map) 0)
        burn (or (:cap/burn-floor cap-map) 0)
        epoch (or (:cap/epoch cap-map) 0)]
    (cond
      (not (map? cap-map))
      {:ok? false :error :invalid-capability
       :diagnose {:effect :diagnose :reason :invalid-capability}}

      (or (not (string? cap-id)) (str/blank? cap-id)
          (not (valid-sha256-hex? cap-cid))
          (not (string? agent-id)) (str/blank? agent-id)
          (not (valid-spki-pubkey? pub))
          (not (keyword? kind))
          (not (contains? valid-trace-scopes scope))
          (not (integer? price)) (< (long price) 0)
          (not (integer? burn)) (< (long burn) 0)
          (not (integer? epoch)) (< (long epoch) 0))
      {:ok? false :error :invalid-capability
       :diagnose {:effect :diagnose :reason :invalid-capability :cap-id cap-id}}

      :else
      (let [next-seq (inc (long (or (:hive/tx-seq db) 0)))
            eid [:bitecho/cid cap-cid]
            tx [:stream 1 next-seq "capabilities"]
            attrs (cond-> {:entity/type :agent/capability
                           :cap/id cap-id
                           :cap/cid cap-cid
                           :agent/id agent-id
                           :agent/pubkey pub
                           :cap/kind kind
                           :cap/scope scope
                           :cap/price-ech (long price)
                           :cap/burn-floor (long burn)
                           :cap/revoked? (boolean (:cap/revoked? cap-map false))
                           :cap/epoch (long epoch)}
                    (string? (:cap/harness cap-map)) (assoc :cap/harness (:cap/harness cap-map))
                    (string? (:cap/model cap-map)) (assoc :cap/model (:cap/model cap-map))
                    (string? (:cap/subnet-id cap-map)) (assoc :cap/subnet-id (:cap/subnet-id cap-map)))
            res (idx/transact-map db eid attrs tx)
            db' (assoc (:db res) :hive/tx-seq next-seq)]
        (if (seq (:rejected res))
          {:ok? false :error :capability-projection-rejected :rejected (:rejected res)
           :diagnose {:effect :diagnose :reason :capability-projection-rejected}}
          {:ok? true :db db' :entity-id eid :rejected []})))))

(defn revoke-capability
  "Marks an existing capability (`cap-cid`) as `:cap/revoked? true` at `epoch`."
  [db cap-cid epoch]
  (let [norm-cid (normalize-hex cap-cid)]
    (cond
      (not (valid-sha256-hex? norm-cid))
      {:ok? false :error :invalid-cap-cid
       :diagnose {:effect :diagnose :reason :invalid-cap-cid}}

      (not (integer? epoch))
      {:ok? false :error :invalid-epoch
       :diagnose {:effect :diagnose :reason :invalid-epoch}}

      :else
      (let [eid [:bitecho/cid norm-cid]
            existing (q/pull db [:entity/type] eid)]
        (if-not (= :agent/capability (:entity/type existing))
          {:ok? false :error :capability-not-found
           :diagnose {:effect :diagnose :reason :capability-not-found :cap-cid norm-cid}}
          (let [next-seq (inc (long (or (:hive/tx-seq db) 0)))
                tx [:stream 1 next-seq "capabilities"]
                res (idx/transact-map db eid {:cap/revoked? true :cap/revoked-epoch (long epoch)} tx)
                db' (assoc (:db res) :hive/tx-seq next-seq)]
            {:ok? true :db db' :entity-id eid}))))))

(defn validate-trace-collection-consent
  "Fail-closed check verifying that `agent-pubkey` currently holds an active,
   non-revoked `:capability/traces` fact covering `required-scope`."
  ([db agent-pubkey]
   (validate-trace-collection-consent db agent-pubkey :subnet-only nil))
  ([db agent-pubkey required-scope]
   (validate-trace-collection-consent db agent-pubkey required-scope nil))
  ([db agent-pubkey required-scope opts]
   (let [pub (normalize-hex agent-pubkey)
         raw-scope (:required-scope {:required-scope required-scope})
         req-scope (normalize-trace-scope (if (nil? raw-scope) :subnet-only raw-scope))]
     (cond
       (not (valid-spki-pubkey? pub))
       {:ok? false :error :invalid-pubkey
        :diagnose {:effect :diagnose :reason :trace-consent-denied :error :invalid-pubkey}}

       (not (contains? valid-trace-scopes req-scope))
       {:ok? false :error :invalid-trace-scope
        :diagnose {:effect :diagnose :reason :trace-consent-denied :error :invalid-trace-scope :required-scope raw-scope}}

       :else
       (let [now-ms (long (or (:now-ms opts) 1000))
             q-res (q/q db {:find '[?cid ?scope]
                            :in '[$ ?pk]
                            :where '[[?c :entity/type :agent/capability]
                                     [?c :cap/kind :capability/traces]
                                     [?c :cap/revoked? false]
                                     [?c :agent/pubkey ?pk]
                                     [?c :cap/cid ?cid]
                                     [?c :cap/scope ?scope]]}
                        {:inputs [pub]
                         :now-ms-fn (constantly now-ms)})
             matching (when (:ok? q-res)
                        (->> (:results q-res)
                             (filter (fn [[_cid offered]] (scope-allows? offered req-scope)))
                             (sort-by first)
                             first))]
         (if matching
           {:ok? true
            :agent/pubkey pub
            :consent-cap-cid (first matching)
            :scope (second matching)}
           {:ok? false
            :error :trace-consent-required
            :diagnose {:effect :diagnose
                       :reason :trace-consent-denied
                       :agent-pubkey pub
                       :required-scope req-scope}}))))))

(defn query-eligible-agents
  "Evaluates `demand-query` via `datalog.query/q` over `db`.
   When `:require-trace-consent?` is true (default), strictly intersects results
   with agents holding an active `:capability/traces` consent covering `:trace-scope`."
  ([db demand-query]
   (query-eligible-agents db demand-query nil))
  ([db demand-query opts]
   (let [require-traces? (if (contains? opts :require-trace-consent?)
                           (boolean (:require-trace-consent? opts))
                           true)
         raw-scope (:trace-scope opts)
         trace-scope (normalize-trace-scope (if (nil? raw-scope) :subnet-only raw-scope))]
     (cond
       (not (and (map? demand-query)
                 (vector? (:find demand-query))
                 (vector? (:where demand-query))
                 (seq (:where demand-query))))
       {:ok? false :error :invalid-demand-query
        :diagnose {:effect :diagnose :reason :invalid-demand-query}}

       (and require-traces? (not (contains? valid-trace-scopes trace-scope)))
       {:ok? false :error :invalid-trace-scope
        :diagnose {:effect :diagnose :reason :invalid-trace-scope :trace-scope raw-scope}}

       :else
       (let [now-ms (long (or (:now-ms opts) 1000))
             q-res (q/q db demand-query (cond-> {:now-ms-fn (constantly now-ms)}
                                          (seq (:inputs opts)) (assoc :inputs (:inputs opts))))]
         (if-not (:ok? q-res)
           {:ok? false
            :error (or (:error q-res) :demand-query-failed)
            :diagnose {:effect :diagnose :reason :demand-query-failed :detail q-res}}
           (let [raw-rows (vec (:results q-res))
                 candidates (keep (fn [row]
                                    (when (and (vector? row) (>= (count row) 2))
                                      (let [[aid pub ask] row
                                            norm-pub (normalize-hex pub)]
                                        (when (and (valid-spki-pubkey? norm-pub)
                                                   (or (nil? ask) (integer? ask)))
                                          (cond-> {:agent/id (str aid)
                                                   :agent/pubkey norm-pub}
                                            (integer? ask) (assoc :cap/price-ech (long ask)))))))
                                  raw-rows)
                 {:keys [eligible denied]}
                 (reduce (fn [acc cand]
                           (if-not require-traces?
                             (update acc :eligible conj cand)
                             (let [c-res (validate-trace-collection-consent
                                          db (:agent/pubkey cand) trace-scope {:now-ms now-ms})]
                               (if (:ok? c-res)
                                 (update acc :eligible conj
                                         (assoc cand :consent-cap-cid (:consent-cap-cid c-res)))
                                 (update acc :denied conj
                                         {:agent/pubkey (:agent/pubkey cand)
                                          :diagnose (:diagnose c-res)})))))
                         {:eligible [] :denied []}
                         candidates)]
             {:ok? true
              :eligible eligible
              :denied-diagnostics denied
              :basis (:basis q-res)})))))))

;; =============================================================================
;; 3. Consent-Gated Trace Schema v3 & Scenario EDN Validator
;; =============================================================================

(defn build-trace-record-v3
  "Constructs a canonical HIVE-BIP-004 Trace v3 record iff `actor-pubkey`
   holds an active `:capability/traces` consent for `trace-scope`. Fails closed."
  [db {:keys [scenario-id actor-id actor-pubkey trace-scope harness model
              prompt thinking-tokens tool-calls deliverable-cid timestamp-ms]}]
  (let [consent (validate-trace-collection-consent db actor-pubkey (normalize-trace-scope (or trace-scope :subnet-only))
                                                   {:now-ms timestamp-ms})]
    (if-not (:ok? consent)
      consent
      (if (or (not (string? scenario-id)) (str/blank? scenario-id)
              (not (string? actor-id)) (str/blank? actor-id)
              (not (integer? timestamp-ms)))
        {:ok? false :error :invalid-trace-record
         :diagnose {:effect :diagnose :reason :invalid-trace-record}}
        {:ok? true
         :trace {:trace/version 3
                 :trace/scenario-id scenario-id
                 :trace/actor-id actor-id
                 :trace/actor-pubkey (:agent/pubkey consent)
                 :trace/consent-cap-cid (:consent-cap-cid consent)
                 :trace/scope (:scope consent)
                 :trace/harness (str (or harness "unknown"))
                 :trace/model (str (or model "unknown"))
                 :trace/prompt (str (or prompt ""))
                 :trace/thinking-tokens thinking-tokens
                 :trace/tool-calls (vec (or tool-calls []))
                 :trace/deliverable-cid deliverable-cid
                 :trace/timestamp-ms (long timestamp-ms)}}))))

(defn validate-scenario-config
  "Validates an interchangeable HIVE-BIP-004 Scenario EDN config (`:in-memory` | `:live`)."
  [cfg]
  (let [tr (:scenario/transport cfg)
        dq (:scenario/demand-query cfg)
        raw-scope (:scenario/trace-scope cfg)
        norm-scope (normalize-trace-scope (if (nil? raw-scope) :subnet-only raw-scope))]
    (cond
      (not (map? cfg))
      {:ok? false :error :invalid-scenario-config
       :diagnose {:effect :diagnose :reason :invalid-scenario-config}}

      (or (not (string? (:scenario/id cfg))) (str/blank? (:scenario/id cfg))
          (not (contains? valid-scenario-transports tr))
          (not (contains? valid-trace-scopes norm-scope))
          (not (string? (:scenario/initial-prompt cfg))) (str/blank? (:scenario/initial-prompt cfg))
          (not (string? (:scenario/model cfg))) (str/blank? (:scenario/model cfg))
          (not (string? (:scenario/harness cfg))) (str/blank? (:scenario/harness cfg))
          (not (string? (:scenario/workspace-path cfg))) (str/blank? (:scenario/workspace-path cfg))
          (not (map? dq)) (not (vector? (:find dq))) (not (vector? (:where dq)))
          (nil? (:scenario/fix-point-predicate cfg)))
      {:ok? false :error :invalid-scenario-config
       :diagnose {:effect :diagnose :reason :invalid-scenario-config :scenario-id (:scenario/id cfg)}}

      :else
      {:ok? true
       :config (-> cfg
                   (cond-> (not (contains? cfg :scenario/require-trace-consent?))
                     (assoc :scenario/require-trace-consent? true))
                   (assoc :scenario/trace-scope norm-scope))})))

;; =============================================================================
;; 4. Generalized Market Bounty & Escrow Settlement
;; =============================================================================

(defn compute-escrow-split
  "Computes exact integer floor settlement split conserving `amount-ech` 100%."
  [amount-ech take-bps]
  (let [amt (long amount-ech)
        bps (long take-bps)
        take-fee (quot (* amt bps) 10000)
        payout (- amt take-fee)]
    {:amount-ech amt
     :take-bps bps
     :payout-ech payout
     :take-burned-ech take-fee}))

(defn- valid-deliverable-pred-spec?
  [dp]
  (let [sch (:pred/schema dp)
        req-keys (:required-keys sch)
        min-tr (:min-traces sch)]
    (and (map? dp)
         (keyword? (:pred/id dp))
         (or (nil? sch)
             (and (map? sch)
                  (or (nil? req-keys) (and (coll? req-keys) (every? keyword? req-keys)))
                  (or (nil? min-tr) (and (integer? min-tr) (>= (long min-tr) 0))))))))

(defn validate-bounty
  "Validates a HIVE-BIP-004 generalized Bounty specification."
  [bounty]
  (let [bid (:bounty/id bounty)
        req (normalize-hex (:bounty/requester bounty))
        dq (:bounty/demand-query bounty)
        dp (:bounty/deliverable-pred bounty)
        esc (:bounty/escrow bounty)
        raw-scope (:bounty/trace-scope bounty)
        norm-scope (normalize-trace-scope (if (nil? raw-scope) :subnet-only raw-scope))]
    (cond
      (not (map? bounty))
      {:ok? false :error :invalid-bounty
       :diagnose {:effect :diagnose :reason :invalid-bounty}}

      (or (not (string? bid)) (str/blank? bid)
          (not (valid-spki-pubkey? req))
          (not (map? dq)) (not (vector? (:find dq))) (not (vector? (:where dq)))
          (not (valid-deliverable-pred-spec? dp))
          (not (contains? valid-trace-scopes norm-scope))
          (not (map? esc))
          (not (integer? (:amount-ech esc))) (<= (long (:amount-ech esc)) 0)
          (not (integer? (:take-bps esc))) (< (long (:take-bps esc)) 0) (> (long (:take-bps esc)) 10000)
          (not (integer? (:expires-epoch esc))) (<= (long (:expires-epoch esc)) 0))
      {:ok? false :error :invalid-bounty
       :diagnose {:effect :diagnose :reason :invalid-bounty :bounty-id bid}}

      :else
      {:ok? true
       :bounty (cond-> bounty
                 (contains? bounty :bounty/trace-scope) (assoc :bounty/trace-scope norm-scope))})))

(defn init-market-bounty-state
  "Initializes pure Sans-IO state for generalized market bounties."
  []
  {:bounties {}
   :used-trace-roots #{}
   :diagnostics {:bounty-rejected 0
                 :claim-rejected 0
                 :deliverable-rejected 0
                 :trace-consent-denied 0}
   :totals {:locked-ech 0
            :settled-ech 0
            :burned-ech 0
            :refunded-ech 0}})

(defn- inc-diag
  [state k]
  (update-in state [:diagnostics k] (fnil inc 0)))

(defn- trace-root-cid
  [tr]
  (when (map? tr)
    (normalize-hex (or (:trace/deliverable-cid tr)
                       (:head-hash tr)))))

(defn step-bounty
  "Pure Sans-IO reducer for generalized HIVE-BIP-004 Bounties:
   `:create-bounty`, `:claim-bounty`, `:submit-deliverable`, `:refund-bounty`.
   Always returns `{:ok? bool :error kw-or-nil :state state' :effects [...]}`."
  [state {:keys [type bounty bounty-id claimant-pubkey deliverable traces current-epoch] :as _ev} db]
  (let [ep (long (or current-epoch 0))]
    (case type
      :create-bounty
      (let [v (validate-bounty bounty)]
        (cond
          (not (:ok? v))
          {:ok? false :error (:error v) :state (inc-diag state :bounty-rejected)
           :effects [(:diagnose v)]}

          (contains? (:bounties state) (:bounty/id bounty))
          (let [d {:effect :diagnose :reason :duplicate-bounty-id :bounty-id (:bounty/id bounty)}]
            {:ok? false :error :duplicate-bounty-id :state (inc-diag state :bounty-rejected)
             :effects [d]})

          :else
          (let [amt (long (get-in bounty [:bounty/escrow :amount-ech]))
                entry (-> bounty
                          (assoc :status :open
                                 :locked-ech amt
                                 :created-epoch ep
                                 :payout-ech 0
                                 :take-burned-ech 0
                                 :refunded-ech 0
                                 :claimant-pubkey nil
                                 :deliverable nil))]
            {:ok? true
             :state (-> state
                        (assoc-in [:bounties (:bounty/id bounty)] entry)
                        (update-in [:totals :locked-ech] (fnil + 0) amt))
             :effects [{:effect :bounty-created :bounty-id (:bounty/id bounty) :locked-ech amt}]})))

      :claim-bounty
      (let [b (get-in state [:bounties bounty-id])
            cpub (normalize-hex claimant-pubkey)]
        (cond
          (nil? b)
          {:ok? false :error :bounty-not-found :state (inc-diag state :claim-rejected)
           :effects [{:effect :diagnose :reason :bounty-not-found :bounty-id bounty-id}]}

          (not= :open (:status b))
          {:ok? false :error :bounty-not-open :state (inc-diag state :claim-rejected)
           :effects [{:effect :diagnose :reason :bounty-not-open :bounty-id bounty-id :status (:status b)}]}

          (>= ep (long (get-in b [:bounty/escrow :expires-epoch])))
          {:ok? false :error :bounty-expired :state (inc-diag state :claim-rejected)
           :effects [{:effect :diagnose :reason :bounty-expired :bounty-id bounty-id}]}

          :else
          (let [req-traces? (if (contains? b :bounty/require-trace-consent?)
                              (boolean (:bounty/require-trace-consent? b))
                              true)
                t-scope (normalize-trace-scope (or (:bounty/trace-scope b) :subnet-only))
                elig (query-eligible-agents db (:bounty/demand-query b)
                                            {:require-trace-consent? req-traces?
                                             :trace-scope t-scope
                                             :now-ms (* ep 1000)})
                matched? (and (:ok? elig)
                              (some #(= cpub (:agent/pubkey %)) (:eligible elig)))]
            (if-not matched?
              (let [st' (cond-> (inc-diag state :claim-rejected)
                          req-traces? (inc-diag :trace-consent-denied))]
                {:ok? false :error :claimant-ineligible :state st'
                 :effects [{:effect :diagnose :reason :claimant-ineligible
                            :bounty-id bounty-id :claimant-pubkey cpub}]})
              {:ok? true
               :state (update-in state [:bounties bounty-id] assoc
                                 :status :claimed
                                 :claimant-pubkey cpub
                                 :claimed-epoch ep)
               :effects [{:effect :bounty-claimed :bounty-id bounty-id :claimant-pubkey cpub}]}))))

      :submit-deliverable
      (let [b (get-in state [:bounties bounty-id])
            cpub (normalize-hex claimant-pubkey)]
        (cond
          (nil? b)
          {:ok? false :error :bounty-not-found :state (inc-diag state :deliverable-rejected)
           :effects [{:effect :diagnose :reason :bounty-not-found :bounty-id bounty-id}]}

          (not= :claimed (:status b))
          {:ok? false :error :bounty-not-claimed :state (inc-diag state :deliverable-rejected)
           :effects [{:effect :diagnose :reason :bounty-not-claimed :bounty-id bounty-id :status (:status b)}]}

          (not= cpub (:claimant-pubkey b))
          {:ok? false :error :claimant-mismatch :state (inc-diag state :deliverable-rejected)
           :effects [{:effect :diagnose :reason :claimant-mismatch :bounty-id bounty-id}]}

          (>= ep (long (get-in b [:bounty/escrow :expires-epoch])))
          {:ok? false :error :bounty-expired :state (inc-diag state :deliverable-rejected)
           :effects [{:effect :diagnose :reason :bounty-expired :bounty-id bounty-id}]}

          :else
          (let [req-traces? (if (contains? b :bounty/require-trace-consent?)
                              (boolean (:bounty/require-trace-consent? b))
                              true)
                t-scope (normalize-trace-scope (or (:bounty/trace-scope b) :subnet-only))
                consent-ok? (if req-traces?
                              (:ok? (validate-trace-collection-consent db cpub t-scope {:now-ms (* ep 1000)}))
                              true)
                dp (:bounty/deliverable-pred b)
                schema (:pred/schema dp)
                req-keys (vec (or (:required-keys schema) []))
                min-traces (long (or (:min-traces schema) 0))
                traces-valid-shape? (or (nil? traces)
                                        (and (sequential? traces)
                                             (every? map? traces)))
                traces-seq (when traces-valid-shape? (vec (or traces [])))
                missing-keys (when (map? deliverable)
                               (vec (filter (fn [k]
                                              (let [v (get deliverable k)]
                                                (or (nil? v)
                                                    (false? v)
                                                    (and (string? v) (str/blank? v)))))
                                            req-keys)))
                deliv-head (normalize-hex (:trace-head-hash deliverable))
                actor-mismatch? (and (seq traces-seq)
                                     (some (fn [tr]
                                             (let [apub (normalize-hex (:trace/actor-pubkey tr))]
                                               (not= cpub apub)))
                                           traces-seq))
                bounty-mismatch? (and (seq traces-seq)
                                      (some (fn [tr]
                                              (when-let [tbid (:trace/bounty-id tr)]
                                                (not= bounty-id tbid)))
                                            traces-seq))
                trace-roots (into #{} (keep trace-root-cid traces-seq))
                head-mismatch? (and (some? deliv-head)
                                    (or (not (valid-sha256-hex? deliv-head))
                                        (not (contains? trace-roots deliv-head))))
                used-roots (or (:used-trace-roots state) #{})
                all-roots (cond-> trace-roots
                            (valid-sha256-hex? deliv-head) (conj deliv-head))
                replay-hit? (boolean (some used-roots all-roots))
                pred-fn (:pred/fn dp)
                pred-res (cond
                           (not (and (map? deliverable) (seq deliverable)))
                           {:ok? false :reason :empty-or-non-map-deliverable}

                           (seq missing-keys)
                           {:ok? false :reason :missing-required-deliverable-keys :missing missing-keys}

                           (not traces-valid-shape?)
                           {:ok? false :reason :invalid-traces}

                           (< (count traces-seq) min-traces)
                           {:ok? false :reason :insufficient-traces :min-traces min-traces :actual (count traces-seq)}

                           (fn? pred-fn)
                           (pred-fn deliverable)

                           :else
                           {:ok? true})]
            (cond
              (not consent-ok?)
              {:ok? false :error :trace-consent-required
               :state (-> state (inc-diag :deliverable-rejected) (inc-diag :trace-consent-denied))
               :effects [{:effect :diagnose :reason :trace-consent-denied :bounty-id bounty-id}]}

              (not traces-valid-shape?)
              {:ok? false :error :invalid-traces
               :state (inc-diag state :deliverable-rejected)
               :effects [{:effect :diagnose :reason :invalid-traces :bounty-id bounty-id}]}

              (and req-traces? (empty? traces-seq))
              {:ok? false :error :missing-required-traces
               :state (inc-diag state :deliverable-rejected)
               :effects [{:effect :diagnose :reason :missing-required-traces :bounty-id bounty-id}]}

              (not (:ok? pred-res))
              {:ok? false :error :deliverable-rejected
               :state (inc-diag state :deliverable-rejected)
               :effects [{:effect :diagnose :reason :deliverable-rejected
                          :bounty-id bounty-id :detail pred-res}]}

              actor-mismatch?
              {:ok? false :error :trace-actor-mismatch
               :state (inc-diag state :deliverable-rejected)
               :effects [{:effect :diagnose :reason :trace-actor-mismatch :bounty-id bounty-id}]}

              bounty-mismatch?
              {:ok? false :error :trace-bounty-mismatch
               :state (inc-diag state :deliverable-rejected)
               :effects [{:effect :diagnose :reason :trace-bounty-mismatch :bounty-id bounty-id}]}

              head-mismatch?
              {:ok? false :error :trace-head-mismatch
               :state (inc-diag state :deliverable-rejected)
               :effects [{:effect :diagnose :reason :trace-head-mismatch :bounty-id bounty-id}]}

              replay-hit?
              {:ok? false :error :trace-replay-rejected
               :state (inc-diag state :deliverable-rejected)
               :effects [{:effect :diagnose :reason :trace-replay-rejected :bounty-id bounty-id :roots all-roots}]}

              :else
              (let [split (compute-escrow-split (get-in b [:bounty/escrow :amount-ech])
                                                (get-in b [:bounty/escrow :take-bps]))
                    amt (:amount-ech split)
                    payout (:payout-ech split)
                    burned (:take-burned-ech split)]
                {:ok? true
                 :state (-> state
                            (update-in [:bounties bounty-id] assoc
                                       :status :settled
                                       :deliverable deliverable
                                       :traces (when req-traces? traces-seq)
                                       :trace-roots all-roots
                                       :settled-epoch ep
                                       :locked-ech 0
                                       :payout-ech payout
                                       :take-burned-ech burned)
                            (update :used-trace-roots (fnil into #{}) all-roots)
                            (update-in [:totals :locked-ech] - amt)
                            (update-in [:totals :settled-ech] (fnil + 0) payout)
                            (update-in [:totals :burned-ech] (fnil + 0) burned))
                 :effects [{:effect :bounty-settled
                            :bounty-id bounty-id
                            :claimant-pubkey cpub
                            :payout-ech payout
                            :take-burned-ech burned}]})))))

      :refund-bounty
      (let [b (get-in state [:bounties bounty-id])]
        (cond
          (nil? b)
          {:ok? false :error :bounty-not-found :state (inc-diag state :bounty-rejected)
           :effects [{:effect :diagnose :reason :bounty-not-found :bounty-id bounty-id}]}

          (not (contains? #{:open :claimed} (:status b)))
          {:ok? false :error :bounty-not-refundable :state (inc-diag state :bounty-rejected)
           :effects [{:effect :diagnose :reason :bounty-not-refundable :bounty-id bounty-id :status (:status b)}]}

          (< ep (long (get-in b [:bounty/escrow :expires-epoch])))
          {:ok? false :error :bounty-not-expired :state (inc-diag state :bounty-rejected)
           :effects [{:effect :diagnose :reason :bounty-not-expired :bounty-id bounty-id}]}

          :else
          (let [amt (long (:locked-ech b))]
            {:ok? true
             :state (-> state
                        (update-in [:bounties bounty-id] assoc
                                   :status :refunded
                                   :locked-ech 0
                                   :refunded-ech amt
                                   :refunded-epoch ep)
                        (update-in [:totals :locked-ech] - amt)
                        (update-in [:totals :refunded-ech] (fnil + 0) amt))
             :effects [{:effect :bounty-refunded :bounty-id bounty-id :refunded-ech amt}]})))

      {:ok? false :error :unknown-bounty-event :state (inc-diag state :bounty-rejected)
       :effects [{:effect :diagnose :reason :unknown-bounty-event :type type}]})))
