(ns bitecho.hive.bounty-market
  "HIVE-BIP-004 Step 1: Pure Sans-IO `.cljc` Generalized Market Bounty,
   `:capability/traces` Consent-as-Capability Projection (`clj-datalog`),
   Interchangeable Meta-Harness Scenario EDN Validation, and Trace Schema v3.

   Zero I/O, fail-closed everywhere, and counted `:diagnose` effects (AGENTS.md Rules 2 & 5)."
  (:require [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            #?(:clj [clojure.edn :as edn]
               :cljs [cljs.reader :as edn])
            [clojure.string :as str]
            [datalog.index :as idx]
            [datalog.query :as q]
            [mealy.meta.harness :as meta-harness]))

(defn validate-time-config
  "Validates explicit `:time-config` (`{:genesis-ts-ms >=0 :epoch-duration-ms >0}`),
   returning `{:ok? true :config {:genesis-ts-ms ... :epoch-duration-ms ...}}` or
   fail-closed `{:ok? false :error :invalid-time-config ...}`."
  [time-config]
  (cond
    (nil? time-config)
    {:ok? true :config {:genesis-ts-ms 0 :epoch-duration-ms 1000}}

    (not (map? time-config))
    {:ok? false :error :invalid-time-config
     :diagnose {:effect :diagnose :reason :invalid-time-config}}

    :else
    (let [gen (if (contains? time-config :genesis-ts-ms) (:genesis-ts-ms time-config) 0)
          dur (if (contains? time-config :epoch-duration-ms) (:epoch-duration-ms time-config) 1000)]
      (if (and (integer? gen) (>= gen 0)
               (integer? dur) (pos? dur))
        {:ok? true :config {:genesis-ts-ms (long gen) :epoch-duration-ms (long dur)}}
        {:ok? false :error :invalid-time-config
         :diagnose {:effect :diagnose :reason :invalid-time-config}}))))

(defn epoch->ms
  "Maps a non-negative integer Bitecho `epoch` to milliseconds using validated
   `time-config` (`epoch-duration-ms > 0`, `genesis-ts-ms >= 0`), returning `nil` on
   invalid types or 64-bit overflow."
  ([epoch] (epoch->ms epoch nil))
  ([epoch time-config]
   (let [v (validate-time-config time-config)]
     (when (and (:ok? v) (integer? epoch) (>= epoch 0))
       (let [{:keys [genesis-ts-ms epoch-duration-ms]} (:config v)]
         (try
           #?(:clj  (Math/addExact (long genesis-ts-ms)
                                   (Math/multiplyExact (long epoch) (long epoch-duration-ms)))
              :cljs (let [p (+ genesis-ts-ms (* epoch epoch-duration-ms))]
                      (when (<= p js/Number.MAX_SAFE_INTEGER) p)))
           (catch #?(:clj Exception :cljs :default) _ nil)))))))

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

(def ^:const genesis-prev-hash-hex
  "Canonical 64-zero genesis hash; empty/unanchored traces cannot use this as a deliverable head."
  "0000000000000000000000000000000000000000000000000000000000000000")

(defn valid-sha256-hex?
  "Returns true iff `s` is a 64-character hex string."
  [s]
  (boolean (and (string? s) (re-matches #"[0-9a-fA-F]{64}" s))))

(defn valid-spki-pubkey?
  "Returns true iff `s` is an 88-character canonical Ed25519 SPKI hex pubkey."
  [s]
  (boolean (and (string? s) (re-matches #"[0-9a-fA-F]{88}" s))))

(defn valid-ed25519-sig-hex?
  "Returns true iff `s` is a 128-character Ed25519 hex signature."
  [s]
  (boolean (and (string? s) (re-matches #"[0-9a-fA-F]{128}" s))))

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
   Supports explicit `:cap/timestamp-ms` for live wall-clock consent bounds.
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
        epoch (or (:cap/epoch cap-map) 0)
        cap-ts (:cap/timestamp-ms cap-map)]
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
          (not (integer? epoch)) (< (long epoch) 0)
          (and (some? cap-ts) (or (not (integer? cap-ts)) (<= (long cap-ts) 0))))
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
                    (some? cap-ts) (assoc :cap/timestamp-ms (long cap-ts))
                    (string? (:cap/harness cap-map)) (assoc :cap/harness (:cap/harness cap-map))
                    (string? (:cap/model cap-map)) (assoc :cap/model (:cap/model cap-map))
                    (string? (:cap/subnet-id cap-map)) (assoc :cap/subnet-id (:cap/subnet-id cap-map)))
            res (idx/transact-map db eid attrs tx)
            db' (assoc (:db res) :hive/tx-seq next-seq)]
        (if (seq (:rejected res))
          {:ok? false :error :capability-projection-rejected :rejected (:rejected res)
           :diagnose {:effect :diagnose :reason :capability-projection-rejected}}
          {:ok? true :db db' :entity-id eid :rejected []})))))

(defn- parse-capability-metadata
  [raw-md]
  (cond
    (map? raw-md) raw-md
    (string? raw-md) (try
                       (let [parsed (edn/read-string raw-md)]
                         (when (map? parsed) parsed))
                       (catch #?(:clj Exception :cljs :default) _ nil))
    :else nil))

(defn project-resolved-capability
  "Reusable fail-closed helper projecting a wire `capability-resolve` response
   strictly from its resolved CID and capability descriptor into `datalog.index`.
   When `:expected` is provided, cross-checks resolved `cap-id`, `provider`,
   `kind`, `scope`, `subnet`, `price-echo`, `burn-floor`, and `agent-id`."
  [db resolve-resp {:keys [epoch timestamp-ms expected]}]
  (let [ep (if (some? epoch) epoch 0)
        res-cid (when (map? resolve-resp) (normalize-hex (get resolve-resp "cid")))
        cap-rec (when (map? resolve-resp) (get resolve-resp "capability"))
        res-md (when (map? cap-rec) (parse-capability-metadata (:capability/metadata cap-rec)))
        res-cap-id (:capability/id cap-rec)
        res-provider (normalize-hex (:capability/provider cap-rec))
        res-kind (:capability/type cap-rec)
        res-price (:capability/price-echo cap-rec)
        res-burn (:capability/burn-floor cap-rec)
        res-subnet (:capability/subnet cap-rec)
        res-scope (normalize-trace-scope (:cap/scope res-md))
        res-agent-id (:agent/id res-md)
        res-harness (:cap/harness res-md)
        res-model (:cap/model res-md)
        exp-scope (when (some? (:cap/scope expected))
                    (normalize-trace-scope (:cap/scope expected)))
        exp-provider (when (some? (:agent/pubkey expected))
                       (normalize-hex (:agent/pubkey expected)))
        exp-valid? (or (nil? expected)
                       (and (map? expected)
                            (or (not (contains? expected :cap/price-ech))
                                (and (integer? (:cap/price-ech expected)) (>= (:cap/price-ech expected) 0)))
                            (or (not (contains? expected :cap/burn-floor))
                                (and (integer? (:cap/burn-floor expected)) (>= (:cap/burn-floor expected) 0)))))]
    (cond
      (or (not (integer? ep)) (< ep 0))
      {:ok? false :error :invalid-epoch
       :diagnose {:effect :diagnose :reason :invalid-epoch}}

      (and (some? timestamp-ms)
           (or (not (integer? timestamp-ms)) (<= timestamp-ms 0)))
      {:ok? false :error :invalid-timestamp
       :diagnose {:effect :diagnose :reason :invalid-timestamp}}

      (not exp-valid?)
      {:ok? false :error :invalid-expected-capability
       :diagnose {:effect :diagnose :reason :invalid-expected-capability}}

      (or (not (map? resolve-resp))
          (not (true? (get resolve-resp "ok")))
          (not (valid-sha256-hex? res-cid))
          (not (map? cap-rec))
          (not (string? res-cap-id)) (str/blank? res-cap-id)
          (not (valid-spki-pubkey? res-provider))
          (not (keyword? res-kind))
          (not (integer? res-price)) (< (long res-price) 0)
          (not (integer? res-burn)) (< (long res-burn) 0)
          (not (string? res-subnet)) (str/blank? res-subnet)
          (not (contains? valid-trace-scopes res-scope))
          (not (string? res-agent-id)) (str/blank? res-agent-id))
      {:ok? false :error :invalid-wire-capability
       :diagnose {:effect :diagnose :reason :invalid-wire-capability :cid res-cid}}

      (and (map? expected)
           (or (and (contains? expected :cap/id) (not= res-cap-id (:cap/id expected)))
               (and (some? exp-provider) (not= res-provider exp-provider))
               (and (contains? expected :cap/kind) (not= res-kind (:cap/kind expected)))
               (and (some? exp-scope) (not= res-scope exp-scope))
               (and (contains? expected :cap/subnet-id) (not= res-subnet (:cap/subnet-id expected)))
               (and (contains? expected :cap/price-ech) (not= (long res-price) (long (:cap/price-ech expected))))
               (and (contains? expected :cap/burn-floor) (not= (long res-burn) (long (:cap/burn-floor expected))))
               (and (contains? expected :agent/id) (not= res-agent-id (:agent/id expected)))
               (and (contains? expected :cap/harness) (not= res-harness (:cap/harness expected)))
               (and (contains? expected :cap/model) (not= res-model (:cap/model expected)))))
      {:ok? false :error :wire-capability-mismatch
       :diagnose {:effect :diagnose :reason :wire-capability-mismatch :cap-id res-cap-id :cid res-cid}}

      :else
      (let [proj (transact-capability db (cond-> {:cap/id res-cap-id
                                                  :cap/cid res-cid
                                                  :agent/id res-agent-id
                                                  :agent/pubkey res-provider
                                                  :cap/kind res-kind
                                                  :cap/scope res-scope
                                                  :cap/price-ech (long res-price)
                                                  :cap/burn-floor (long res-burn)
                                                  :cap/subnet-id res-subnet
                                                  :cap/epoch (long ep)}
                                           (some? timestamp-ms) (assoc :cap/timestamp-ms (long timestamp-ms))
                                           (string? res-harness) (assoc :cap/harness res-harness)
                                           (string? res-model) (assoc :cap/model res-model)))]
        (if-not (:ok? proj)
          proj
          (assoc proj :cap-cid res-cid :capability cap-rec))))))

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
   non-revoked `:capability/traces` fact covering `required-scope` (and not future-dated
   relative to `:now-ms` when explicitly provided)."
  ([db agent-pubkey]
   (validate-trace-collection-consent db agent-pubkey :subnet-only nil))
  ([db agent-pubkey required-scope]
   (validate-trace-collection-consent db agent-pubkey required-scope nil))
  ([db agent-pubkey required-scope opts]
   (let [pub (normalize-hex agent-pubkey)
         raw-scope (:required-scope {:required-scope required-scope})
         req-scope (normalize-trace-scope (if (nil? raw-scope) :subnet-only raw-scope))
         raw-now (:now-ms opts)
         tc-res (validate-time-config (:time-config opts))]
     (cond
       (not (valid-spki-pubkey? pub))
       {:ok? false :error :invalid-pubkey
        :diagnose {:effect :diagnose :reason :trace-consent-denied :error :invalid-pubkey}}

       (not (contains? valid-trace-scopes req-scope))
       {:ok? false :error :invalid-trace-scope
        :diagnose {:effect :diagnose :reason :trace-consent-denied :error :invalid-trace-scope :required-scope raw-scope}}

       (not (:ok? tc-res))
       tc-res

       (and (some? raw-now) (or (not (integer? raw-now)) (< raw-now 0)))
       {:ok? false :error :invalid-now-ms
        :diagnose {:effect :diagnose :reason :invalid-now-ms}}

       :else
       (let [now-ms (long (if (some? raw-now) raw-now 1000))
             time-cfg (:config tc-res)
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
                             (filter (fn [[cid offered]]
                                       (and (scope-allows? offered req-scope)
                                            (or (nil? raw-now)
                                                (let [cf (q/pull db [:cap/epoch :cap/timestamp-ms]
                                                                 [:bitecho/cid (normalize-hex cid)])
                                                      cap-ts (:cap/timestamp-ms cf)
                                                      bound (cond
                                                              (integer? cap-ts) cap-ts
                                                              (:enforce-cap-not-after? opts)
                                                              (when (integer? (:cap/epoch cf))
                                                                (epoch->ms (:cap/epoch cf) time-cfg))
                                                              :else nil)]
                                                  (or (nil? bound)
                                                      (<= (long bound) (long raw-now))))))))
                             (sort-by first)
                             vec))
             first-match (first matching)]
         (if first-match
           {:ok? true
            :agent/pubkey pub
            :consent-cap-cid (first first-match)
            :matching-cap-cids (into #{} (map (comp normalize-hex first) matching))
            :scope (second first-match)}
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
         trace-scope (normalize-trace-scope (if (nil? raw-scope) :subnet-only raw-scope))
         raw-now (:now-ms opts)
         tc-res (validate-time-config (:time-config opts))]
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

       (not (:ok? tc-res))
       tc-res

       (and (some? raw-now) (or (not (integer? raw-now)) (< raw-now 0)))
       {:ok? false :error :invalid-now-ms
        :diagnose {:effect :diagnose :reason :invalid-now-ms}}

       :else
       (let [now-ms (long (if (some? raw-now) raw-now 1000))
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
                                          db (:agent/pubkey cand) trace-scope
                                          (cond-> {:time-config (:config tc-res)}
                                            (some? raw-now) (assoc :now-ms raw-now)))]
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

(defn trace-root-cid
  "Returns the normalized lowercase 64-hex head hash / deliverable CID of a Trace record."
  [tr]
  (when (map? tr)
    (normalize-hex (or (:trace/deliverable-cid tr)
                       (:head-hash tr)))))

(defn trace-attestation-payload
  "Canonical Fressian-signable payload binding a Trace v3 record to all of its
   provenance and execution fields (`version`, `bounty-id`, `scenario-id`, `actor-id`,
   `actor-pubkey`, `consent-cap-cid`, `scope`, `harness`, `model`, `prompt`,
   `thinking-tokens`, `tool-calls`, hash-chain head `deliverable-cid`, and `timestamp-ms`)."
  [tr]
  {:attest/kind :hive.trace.attestation/v3
   :trace/version (long (or (:trace/version tr) 3))
   :trace/bounty-id (:trace/bounty-id tr)
   :trace/scenario-id (:trace/scenario-id tr)
   :trace/actor-id (:trace/actor-id tr)
   :trace/actor-pubkey (normalize-hex (:trace/actor-pubkey tr))
   :trace/consent-cap-cid (normalize-hex (:trace/consent-cap-cid tr))
   :trace/scope (normalize-trace-scope (:trace/scope tr))
   :trace/harness (:trace/harness tr)
   :trace/model (:trace/model tr)
   :trace/prompt (:trace/prompt tr)
   :trace/thinking-tokens (:trace/thinking-tokens tr)
   :trace/tool-calls (vec (or (:trace/tool-calls tr) []))
   :trace/deliverable-cid (trace-root-cid tr)
   :trace/timestamp-ms (long (or (:trace/timestamp-ms tr) 0))})

(defn sign-trace-record-v3
  "Signs a Trace v3 record using `private-key` (PKCS#8 DER bytes/hex or raw 32-byte seed)
   over `trace-attestation-payload` (`Ed25519` + canonical Fressian bytes).
   Returns `{:ok? true :trace signed-tr}` or fail-closed `{:ok? false :error ...}`."
  [tr private-key]
  (let [root (trace-root-cid tr)
        apub (normalize-hex (:trace/actor-pubkey tr))
        cap-cid (normalize-hex (:trace/consent-cap-cid tr))
        scope (normalize-trace-scope (:trace/scope tr))]
    (if (or (nil? private-key)
            (not (map? tr))
            (not= 3 (:trace/version tr))
            (not (string? (:trace/bounty-id tr))) (str/blank? (:trace/bounty-id tr))
            (not (string? (:trace/scenario-id tr))) (str/blank? (:trace/scenario-id tr))
            (not (string? (:trace/actor-id tr))) (str/blank? (:trace/actor-id tr))
            (not (contains? valid-trace-scopes scope))
            (not (valid-spki-pubkey? apub))
            (not (valid-sha256-hex? cap-cid))
            (not (valid-sha256-hex? root))
            (= root genesis-prev-hash-hex)
            (not (integer? (:trace/timestamp-ms tr)))
            (<= (long (:trace/timestamp-ms tr)) 0))
      {:ok? false :error :invalid-trace-signature-input
       :diagnose {:effect :diagnose :reason :invalid-trace-signature-input}}
      (let [sig-hex (str/lower-case
                     (fressian/bytes->hex
                      (crypto/sign-canonical private-key (trace-attestation-payload tr))))]
        {:ok? true
         :trace (assoc tr :trace/sig sig-hex)}))))

(defn build-trace-record-v3
  "Constructs a canonical HIVE-BIP-004 Trace v3 record iff `actor-pubkey`
   holds an active `:capability/traces` consent for `trace-scope`. Fails closed.
   When `:events` is provided, verifies the `mealy.meta.harness` hash chain against
   `deliverable-cid` (or the final event hash) and requires `:private-key` + `:bounty-id`
   so chained traces are always Ed25519-signed (unless `:allow-unsigned? true`)."
  [db {:keys [scenario-id actor-id actor-pubkey trace-scope harness model
              prompt thinking-tokens tool-calls deliverable-cid timestamp-ms
              bounty-id events private-key allow-unsigned? time-config]}]
  (let [tc-res (validate-time-config time-config)
        harness-val (if (nil? harness) "unknown" harness)
        model-val (if (nil? model) "unknown" model)
        prompt-val (if (nil? prompt) "" prompt)
        tool-calls-val (if (nil? tool-calls) [] tool-calls)
        meta-valid? (and (string? scenario-id) (not (str/blank? scenario-id))
                         (string? actor-id) (not (str/blank? actor-id))
                         (integer? timestamp-ms) (pos? timestamp-ms)
                         (string? harness-val) (not (str/blank? harness-val))
                         (string? model-val) (not (str/blank? model-val))
                         (string? prompt-val)
                         (or (nil? thinking-tokens)
                             (and (integer? thinking-tokens) (>= thinking-tokens 0)))
                         (vector? tool-calls-val)
                         (every? map? tool-calls-val))]
    (cond
      (not (:ok? tc-res))
      tc-res

      (not meta-valid?)
      {:ok? false :error :invalid-trace-record
       :diagnose {:effect :diagnose :reason :invalid-trace-record}}

      :else
      (let [consent (validate-trace-collection-consent db actor-pubkey (normalize-trace-scope (or trace-scope :subnet-only))
                                                       {:now-ms timestamp-ms :time-config (:config tc-res)})]
        (if-not (:ok? consent)
          consent
          (let [evs (when (some? events) (when (sequential? events) (vec events)))
                inferred-root (or (normalize-hex deliverable-cid)
                                  (when (seq evs) (normalize-hex (:hash (last evs)))))
                chain-ok? (or (nil? events)
                              (and (sequential? evs)
                                   (seq evs)
                                   (every? map? evs)
                                   (valid-sha256-hex? inferred-root)
                                   (not= inferred-root genesis-prev-hash-hex)
                                   (meta-harness/verify-trace-chain? evs inferred-root)))]
            (cond
              (not chain-ok?)
              {:ok? false :error :trace-chain-invalid
               :diagnose {:effect :diagnose :reason :trace-chain-invalid}}

              (and (some? events) (not allow-unsigned?) (nil? private-key))
              {:ok? false :error :invalid-trace-signature-input
               :diagnose {:effect :diagnose :reason :missing-private-key-for-signed-trace}}

              :else
              (let [base (cond-> {:trace/version 3
                                  :trace/scenario-id scenario-id
                                  :trace/actor-id actor-id
                                  :trace/actor-pubkey (:agent/pubkey consent)
                                  :trace/consent-cap-cid (:consent-cap-cid consent)
                                  :trace/scope (normalize-trace-scope (:scope consent))
                                  :trace/harness harness-val
                                  :trace/model model-val
                                  :trace/prompt prompt-val
                                  :trace/thinking-tokens thinking-tokens
                                  :trace/tool-calls tool-calls-val
                                  :trace/deliverable-cid inferred-root
                                  :trace/timestamp-ms (long timestamp-ms)}
                           (some? bounty-id) (assoc :trace/bounty-id bounty-id)
                           (some? evs) (assoc :trace/events evs))]
                (if (some? private-key)
                  (sign-trace-record-v3 base private-key)
                  {:ok? true :trace base})))))))))

(defn verify-trace-record-v3
  "Verifies a submitted Trace v3 record fail-closed:
   - Valid `time-config` and mandatory positive integer `now-ms`
   - `:trace/version` equals `3`, `:trace/actor-id` / `:trace/harness` / `:trace/model` non-blank strings,
     `:trace/prompt` string, `:trace/tool-calls` vector of maps, `:trace/thinking-tokens` nil or >= 0 integer,
     `:trace/scope` valid scope
   - `:trace/actor-pubkey` matches expected claimant pubkey
   - `:trace/bounty-id` is present and matches `bounty-id`
   - `:trace/scenario-id` is non-blank (and matches `expected-scenario-id` when pinned)
   - `:trace/consent-cap-cid` belongs to an active matching `:capability/traces` cap in `db`
     whose bound (`:cap/timestamp-ms` or `(epoch->ms :cap/epoch time-config)`) <= `ts-ms` <= `now-ms`
   - `:trace/events` is a non-empty valid `mealy.meta.harness` SHA-256 chain ending at `trace-root-cid`
   - `:trace/sig` is a valid Ed25519 signature by `actor-pubkey` over full `trace-attestation-payload`."
  [db tr {:keys [bounty-id actor-pubkey required-scope expected-scenario-id now-ms time-config consent-cap-cids]}]
  (let [tc-res (validate-time-config time-config)
        cpub (normalize-hex actor-pubkey)
        apub (when (map? tr) (normalize-hex (:trace/actor-pubkey tr)))
        tbid (:trace/bounty-id tr)
        tsid (:trace/scenario-id tr)
        tcap (when (map? tr) (normalize-hex (:trace/consent-cap-cid tr)))
        tscope (when (map? tr) (normalize-trace-scope (:trace/scope tr)))
        ts-ms (:trace/timestamp-ms tr)
        root (trace-root-cid tr)
        evs (:trace/events tr)
        sig-hex (when (map? tr) (normalize-hex (:trace/sig tr)))
        now-valid? (and (integer? now-ms) (pos? now-ms))
        active-cids (or consent-cap-cids
                        (when (and (:ok? tc-res) now-valid?)
                          (:matching-cap-cids (validate-trace-collection-consent
                                               db cpub required-scope {:now-ms now-ms :time-config (:config tc-res)})))
                        #{})
        cap-fact (when (valid-sha256-hex? tcap)
                   (q/pull db [:cap/epoch :cap/timestamp-ms :cap/scope] [:bitecho/cid tcap]))
        cap-bound-ms (when (:ok? tc-res)
                       (or (:cap/timestamp-ms cap-fact)
                           (when (integer? (:cap/epoch cap-fact))
                             (epoch->ms (:cap/epoch cap-fact) (:config tc-res)))))]
    (cond
      (not (:ok? tc-res))
      {:ok? false :error :invalid-time-config :reason :invalid-time-config}

      (not now-valid?)
      {:ok? false :error :invalid-now-ms :reason :invalid-now-ms}

      (not (map? tr))
      {:ok? false :error :invalid-traces :reason :non-map-trace}

      (or (not= 3 (:trace/version tr))
          (not (string? (:trace/actor-id tr))) (str/blank? (:trace/actor-id tr))
          (not (contains? valid-trace-scopes tscope))
          (not (string? (:trace/harness tr))) (str/blank? (:trace/harness tr))
          (not (string? (:trace/model tr))) (str/blank? (:trace/model tr))
          (not (string? (:trace/prompt tr)))
          (not (vector? (:trace/tool-calls tr)))
          (not (every? map? (:trace/tool-calls tr)))
          (not (or (nil? (:trace/thinking-tokens tr))
                   (and (integer? (:trace/thinking-tokens tr))
                        (>= (:trace/thinking-tokens tr) 0)))))
      {:ok? false :error :invalid-traces :reason :invalid-trace-metadata}

      (not= cpub apub)
      {:ok? false :error :trace-actor-mismatch :reason :trace-actor-mismatch}

      (or (not (string? tbid)) (str/blank? tbid) (not= bounty-id tbid))
      {:ok? false :error :trace-bounty-mismatch :reason :trace-bounty-mismatch}

      (or (not (string? tsid)) (str/blank? tsid)
          (and (some? expected-scenario-id) (not= expected-scenario-id tsid)))
      {:ok? false :error :trace-scenario-mismatch :reason :trace-scenario-mismatch}

      (or (not (integer? ts-ms))
          (<= (long ts-ms) 0)
          (> (long ts-ms) (long now-ms)))
      {:ok? false :error :trace-timestamp-invalid :reason :trace-timestamp-invalid}

      (or (not (valid-sha256-hex? tcap))
          (not (contains? active-cids tcap))
          (nil? cap-bound-ms)
          (< (long ts-ms) (long cap-bound-ms))
          (not (scope-allows? (:cap/scope cap-fact) required-scope))
          (not (scope-allows? tscope required-scope)))
      {:ok? false :error :trace-consent-required :reason :trace-consent-denied}

      (or (not (valid-sha256-hex? root))
          (= root genesis-prev-hash-hex)
          (not (sequential? evs))
          (empty? evs)
          (not (every? map? evs))
          (not (meta-harness/verify-trace-chain? evs root)))
      {:ok? false :error :trace-chain-invalid :reason :trace-chain-invalid}

      (or (not (valid-ed25519-sig-hex? sig-hex))
          (not (crypto/verify cpub
                              (fressian/canonical-signing-bytes (trace-attestation-payload tr))
                              sig-hex)))
      {:ok? false :error :trace-signature-invalid :reason :trace-signature-invalid}

      :else
      {:ok? true :root root})))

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
        sid (:bounty/scenario-id bounty)
        raw-scope (:bounty/trace-scope bounty)
        norm-scope (normalize-trace-scope (if (nil? raw-scope) :subnet-only raw-scope))]
    (cond
      (not (map? bounty))
      {:ok? false :error :invalid-bounty
       :diagnose {:effect :diagnose :reason :invalid-bounty}}

      (or (not (string? bid)) (str/blank? bid)
          (not (valid-spki-pubkey? req))
          (and (some? sid) (or (not (string? sid)) (str/blank? sid)))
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
  "Initializes pure Sans-IO state for generalized market bounties.
   Accepts optional `{:used-trace-roots ...}` to rehydrate persisted anti-replay roots across restarts."
  ([] (init-market-bounty-state nil))
  ([opts]
   (let [persisted-roots (into #{}
                               (comp (keep normalize-hex)
                                     (filter valid-sha256-hex?))
                               (:used-trace-roots opts))]
     {:bounties {}
      :used-trace-roots persisted-roots
      :diagnostics {:bounty-rejected 0
                    :claim-rejected 0
                    :deliverable-rejected 0
                    :trace-consent-denied 0}
      :totals {:locked-ech 0
               :settled-ech 0
               :burned-ech 0
               :refunded-ech 0}})))

(defn- inc-diag
  [state k]
  (update-in state [:diagnostics k] (fnil inc 0)))

(defn step-bounty
  "Pure Sans-IO reducer for generalized HIVE-BIP-004 Bounties:
   `:create-bounty`, `:claim-bounty`, `:submit-deliverable`, `:refund-bounty`.
   Always returns `{:ok? bool :error kw-or-nil :state state' :effects [...]}`."
  [state {:keys [type bounty bounty-id claimant-pubkey deliverable traces current-epoch now-ms time-config] :as _ev} db]
  (let [tc-res (validate-time-config time-config)
        ep-valid? (and (integer? current-epoch) (>= current-epoch 0))
        now-valid? (or (nil? now-ms) (and (integer? now-ms) (pos? now-ms)))
        computed-now (when (and ep-valid? (:ok? tc-res))
                       (epoch->ms current-epoch (:config tc-res)))]
    (cond
      (not ep-valid?)
      {:ok? false :error :invalid-epoch :state (inc-diag state :bounty-rejected)
       :effects [{:effect :diagnose :reason :invalid-epoch :current-epoch current-epoch}]}

      (or (not (:ok? tc-res)) (nil? computed-now))
      {:ok? false :error :invalid-time-config :state (inc-diag state :bounty-rejected)
       :effects [{:effect :diagnose :reason :invalid-time-config}]}

      (not now-valid?)
      {:ok? false :error :invalid-now-ms :state (inc-diag state :bounty-rejected)
       :effects [{:effect :diagnose :reason :invalid-now-ms :now-ms now-ms}]}

      :else
      (let [ep (long current-epoch)
            time-cfg (:config tc-res)
            resolve-now-ms (long (or now-ms computed-now))]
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
                                                 :now-ms resolve-now-ms
                                                 :time-config time-cfg})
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
                    consent-res (when req-traces?
                                  (validate-trace-collection-consent db cpub t-scope
                                                                     {:now-ms resolve-now-ms
                                                                      :time-config time-cfg}))
                    consent-ok? (if req-traces?
                                  (boolean (:ok? consent-res))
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
                    verify-opts {:bounty-id bounty-id
                                 :actor-pubkey cpub
                                 :required-scope t-scope
                                 :expected-scenario-id (:bounty/scenario-id b)
                                 :now-ms resolve-now-ms
                                 :time-config time-cfg
                                 :consent-cap-cids (:matching-cap-cids consent-res)}
                    trace-verify-fail (when (seq traces-seq)
                                        (some (fn [tr]
                                                (let [vr (verify-trace-record-v3 db tr verify-opts)]
                                                  (when-not (:ok? vr) vr)))
                                              traces-seq))
                    trace-roots (into #{} (keep trace-root-cid traces-seq))
                    dup-roots? (and (seq traces-seq)
                                    (not= (count trace-roots) (count traces-seq)))
                    head-required? (or req-traces? (some? deliv-head) (seq traces-seq))
                    head-mismatch? (and head-required?
                                        (or (not (valid-sha256-hex? deliv-head))
                                            (= deliv-head genesis-prev-hash-hex)
                                            (not (contains? trace-roots deliv-head))))
                    used-roots (or (:used-trace-roots state) #{})
                    all-roots (cond-> trace-roots
                                (valid-sha256-hex? deliv-head) (conj deliv-head))
                    replay-hit? (or dup-roots? (boolean (some used-roots all-roots)))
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

                               (and (not dup-roots?) (< (count trace-roots) min-traces))
                               {:ok? false :reason :insufficient-distinct-traces :min-traces min-traces :actual (count trace-roots)}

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

                  trace-verify-fail
                  (let [err (:error trace-verify-fail)]
                    {:ok? false :error err
                     :state (cond-> (inc-diag state :deliverable-rejected)
                              (= :trace-consent-required err) (inc-diag :trace-consent-denied))
                     :effects [{:effect :diagnose :reason (:reason trace-verify-fail) :bounty-id bounty-id}]})

                  head-mismatch?
                  {:ok? false :error :trace-head-mismatch
                   :state (inc-diag state :deliverable-rejected)
                   :effects [{:effect :diagnose :reason :trace-head-mismatch :bounty-id bounty-id}]}

                  replay-hit?
                  {:ok? false :error :trace-replay-rejected
                   :state (inc-diag state :deliverable-rejected)
                   :effects [{:effect :diagnose :reason (if dup-roots?
                                                          :duplicate-trace-in-submission
                                                          :trace-replay-rejected)
                              :bounty-id bounty-id :roots all-roots}]}

                  :else
                  (let [split (compute-escrow-split (get-in b [:bounty/escrow :amount-ech])
                                                    (get-in b [:bounty/escrow :take-bps]))
                        amt (:amount-ech split)
                        payout (:payout-ech split)
                        burned (:take-burned-ech split)
                        updated-used (into used-roots all-roots)]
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
                                (assoc :used-trace-roots updated-used)
                                (update-in [:totals :locked-ech] - amt)
                                (update-in [:totals :settled-ech] (fnil + 0) payout)
                                (update-in [:totals :burned-ech] (fnil + 0) burned))
                     :effects [{:effect :bounty-settled
                                :bounty-id bounty-id
                                :claimant-pubkey cpub
                                :trace-head-hash deliv-head
                                :used-trace-roots all-roots
                                :payout-ech payout
                                :take-burned-ech burned}
                               {:effect :persist-used-trace-roots
                                :bounty-id bounty-id
                                :used-trace-roots updated-used}]})))))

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
           :effects [{:effect :diagnose :reason :unknown-bounty-event :type type}]})))))
