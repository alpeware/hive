(ns bitecho.hive.caretaker
  "Unification IV Wave 4 §B #7 — Caretaker / `(stop)` Self-Terminating Broker Wrappers.

   Pure Sans-IO caretaker state machine (Rules 2, 4, 5) providing attenuated broker
   handles for Mealy/Hive daemons:
   - Explicit verb allowlist (`:allowed-verbs`), optional subnet allowlist (`:allowed-subnets`),
     optional call budget (`:max-calls`), and optional expiry (`:expires-ms`).
   - Zero ambient node keys: rejects any command carrying private key / keystore fields.
   - Single-authority generation-tagged state (`:generation`, `:active?`), irreversible `(stop)`,
     and counted `:diagnose` effects on every denial, exhaustion, or stale-generation callback."
  (:require [clojure.string :as str]))

(def ^:const forbidden-ambient-key-fields
  "Normalized (`_` separator, lowercase) command-map keys that carry ambient node/key
   material or CLI state-dir/file overrides and are strictly forbidden across attenuated
   caretaker boundaries."
  #{"privkey" "privkey_hex" "private_key" "holder_privkey_hex"
    "privkey_file" "key_file" "secret_key"
    "keystore" "keystore_path" "keystore_passphrase" "keystore_passphrase_file"
    "state_dir" "identity_dir" "cmd_file"})

(def ^:private default-subnet-verbs
  "Verbs whose `bindings/cmd-map->ctl-args` translation defaults an omitted subnet to
   `\"hive/poc\"` and must therefore validate that effective target against `:allowed-subnets`."
  #{"broadcast" "subscribe" "subscribe-subnets"})

(defn make-caretaker-state
  "Pure constructor for a single-authority generation-tagged caretaker state map."
  [{:keys [caretaker-id allowed-verbs allowed-subnets max-calls expires-ms]
    :or {caretaker-id "caretaker-default"}}]
  {:caretaker-id (str caretaker-id)
   :generation 1
   :active? true
   :revoked-reason nil
   :allowed-verbs (when (some? allowed-verbs) (set (map str allowed-verbs)))
   :allowed-subnets (when (some? allowed-subnets) (set (map str allowed-subnets)))
   :max-calls (when (some? max-calls) (long max-calls))
   :expires-ms (when (some? expires-ms) (long expires-ms))
   :calls-used 0
   :diagnostics {:caretaker-allowed 0
                 :caretaker-denied 0
                 :caretaker-revoked 0
                 :stale-generation-ignored 0}})

(defn- normalize-key-name
  [k]
  (-> (if (instance? clojure.lang.Named k) (name k) (str k))
      str/lower-case
      (str/replace "-" "_")))

(defn- has-ambient-key-field?
  [x]
  (cond
    (map? x)
    (boolean
     (some (fn [[k v]]
             (or (contains? forbidden-ambient-key-fields (normalize-key-name k))
                 (has-ambient-key-field? v)))
           x))

    (or (sequential? x) (set? x))
    (boolean (some has-ambient-key-field? x))

    :else false))

(defn- parse-subnet-values
  [raw]
  (cond
    (nil? raw) []
    (string? raw) (->> (str/split raw #",")
                       (map str/trim)
                       (remove str/blank?)
                       vec)
    (or (sequential? raw) (set? raw)) (->> raw
                                           (mapcat parse-subnet-values)
                                           vec)
    :else [(str raw)]))

(defn- extract-target-subnets
  [verb cmd-map]
  (let [explicit (into []
                       (comp (mapcat parse-subnet-values)
                             (distinct))
                       [(get cmd-map "subnet_id")
                        (get cmd-map :subnet-id)
                        (get cmd-map "subnet")
                        (get cmd-map :subnet)
                        (get cmd-map "subnets")
                        (get cmd-map :subnets)])]
    (if (and (empty? explicit) (contains? default-subnet-verbs verb))
      ["hive/poc"]
      explicit)))

(defn- deny-call
  [state reason detail-map]
  (let [st' (-> state
                (update-in [:diagnostics :caretaker-denied] (fnil inc 0))
                (update-in [:diagnostics reason] (fnil inc 0)))
        diag (merge {:effect :diagnose
                     :reason reason
                     :caretaker-id (:caretaker-id state)
                     :generation (:generation state)}
                    detail-map)]
    [st'
     {:allow? false
      :response {:ok false
                 :error (name reason)
                 :failure_type :capability-denied
                 :caretaker_id (:caretaker-id state)}}
     [diag]]))

(defn authorize-caretaker-call
  "Pure Sans-IO caretaker authorization reducer:
   `(authorize-caretaker-call state cmd-map now-ms) -> [new-state result effects]`.
   Never drops silently; every denial emits a counted `:diagnose` effect."
  [state cmd-map now-ms]
  (let [verb (str (or (get cmd-map "cmd") (get cmd-map :cmd) ""))
        target-subnets (extract-target-subnets verb cmd-map)
        max-calls (:max-calls state)
        expires-ms (:expires-ms state)
        allowed-verbs (:allowed-verbs state)
        allowed-subnets (:allowed-subnets state)
        disallowed-sub (when (some? allowed-subnets)
                         (some #(when-not (contains? allowed-subnets %) %) target-subnets))]
    (cond
      (not (:active? state))
      (deny-call state :caretaker-revoked {:verb verb :revoked-reason (:revoked-reason state)})

      (has-ambient-key-field? cmd-map)
      (deny-call state :ambient-key-forbidden {:verb verb})

      (and (some? expires-ms) (>= (long now-ms) (long expires-ms)))
      (deny-call state :caretaker-expired {:verb verb :now-ms (long now-ms) :expires-ms expires-ms})

      (and (some? max-calls) (>= (long (:calls-used state)) (long max-calls)))
      (deny-call state :caretaker-budget-exhausted {:verb verb :calls-used (:calls-used state) :max-calls max-calls})

      (and (some? allowed-verbs) (not (contains? allowed-verbs verb)))
      (deny-call state :verb-not-allowed {:verb verb})

      (some? disallowed-sub)
      (deny-call state :subnet-not-allowed {:verb verb :subnet disallowed-sub})

      :else
      [(-> state
           (update :calls-used (fnil inc 0))
           (update-in [:diagnostics :caretaker-allowed] (fnil inc 0)))
       {:allow? true}
       []])))

(defn revoke-caretaker
  "Pure irreversible caretaker revocation (`(stop)`). Advances `:generation`,
   sets `:active? false`, and emits a counted `:diagnose` effect."
  ([state] (revoke-caretaker state :stopped))
  ([state reason]
   (let [already-stopped? (not (:active? state))
         st' (-> state
                 (assoc :active? false)
                 (cond-> (not already-stopped?)
                   (-> (update :generation (fnil inc 1))
                       (assoc :revoked-reason (or reason :stopped))))
                 (update-in [:diagnostics :caretaker-revoked] (fnil inc 0)))
         diag {:effect :diagnose
               :reason :caretaker-revoked
               :caretaker-id (:caretaker-id state)
               :generation (:generation st')
               :revoked-reason (:revoked-reason st')
               :idempotent? already-stopped?}]
     [st' [diag]])))

(defn apply-generation-event
  "Rule 4 + Rule 5 single-authority generation guard: ignores stale-generation
   callbacks (`cb-gen < current`) with a counted `:stale-generation-ignored`
   `:diagnose` effect."
  [state cb-gen _event]
  (if (< (long cb-gen) (long (:generation state)))
    [(update-in state [:diagnostics :stale-generation-ignored] (fnil inc 0))
     [{:effect :diagnose
       :reason :stale-generation-ignored
       :caretaker-id (:caretaker-id state)
       :callback-generation (long cb-gen)
       :current-generation (:generation state)}]]
    [state []]))

(defn wrap-handler-with-caretaker
  "Thin boundary shell wrapping `raw-handler` in a single-authority caretaker atom.
   Returns `{:handler (fn [cmd-map] ...), :stop! (fn ([] ...) ([reason] ...)), :status (fn [] ...)}`.
   Effects (`on-diagnose`) are executed strictly outside the `swap!` transition."
  [raw-handler {:keys [now-ms-fn on-diagnose] :as opts}]
  (let [st-atom (atom (make-caretaker-state opts))
        clock (or now-ms-fn #(System/currentTimeMillis))
        emit-effects! (fn [effects]
                        (when (ifn? on-diagnose)
                          (doseq [ef effects]
                            (when (= :diagnose (:effect ef))
                              (on-diagnose ef)))))]
    {:handler
     (fn [cmd-map]
       (let [now-ms (long (clock))
             out (volatile! nil)]
         (swap! st-atom
                (fn [st]
                  (let [[st' res effects] (authorize-caretaker-call st cmd-map now-ms)]
                    (vreset! out [res effects])
                    st')))
         (let [[res effects] @out]
           (emit-effects! effects)
           (if (:allow? res)
             (raw-handler cmd-map)
             (:response res)))))

     :stop!
     (fn
       ([] (let [effs (volatile! nil)]
             (swap! st-atom
                    (fn [st]
                      (let [[st' effects] (revoke-caretaker st :stopped)]
                        (vreset! effs effects)
                        st')))
             (emit-effects! @effs)
             @st-atom))
       ([reason] (let [effs (volatile! nil)]
                   (swap! st-atom
                          (fn [st]
                            (let [[st' effects] (revoke-caretaker st reason)]
                              (vreset! effs effects)
                              st')))
                   (emit-effects! @effs)
                   @st-atom)))

     :status
     (fn [] @st-atom)}))
