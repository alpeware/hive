(ns bitecho.hive.ingress
  "HIVE-BIP-001 H3: Concrete Bitecho Ingress Driver (`IEventSource`).

   Wraps `bitecho-light-node.cjs wait-event --events-out <path> --cursor <n>`
   with atomic cursor persistence, canonical event normalization into M4 shape,
   and an explicit offer auto-answer policy with counted diagnostics."
  (:require [bitecho.hive.bindings :as bindings]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [mealy.event.source :as event-src]))

;; =============================================================================
;; 1. Cursor Persistence
;; =============================================================================

(defn read-cursor
  "Reads persisted integer cursor from `cursor-file`, returning 0 when absent."
  [cursor-file]
  (let [f (io/file cursor-file)]
    (if (and (.exists f) (pos? (.length f)))
      (try
        (let [v (edn/read-string (str/trim (slurp f)))]
          (cond
            (integer? v) (long v)
            (and (map? v) (integer? (:cursor v))) (long (:cursor v))
            :else 0))
        (catch Exception _ 0))
      0)))

(defn write-cursor!
  "Atomically persists `cursor` to `cursor-file` via temp-file rename."
  [cursor-file cursor]
  (let [f (io/file cursor-file)
        parent (.getParentFile f)]
    (when parent (.mkdirs parent))
    (let [tmp (io/file (or parent (io/file ".")) (str (.getName f) ".tmp"))]
      (spit tmp (pr-str {:cursor (long cursor) :updated-ms (System/currentTimeMillis)}))
      (.renameTo tmp f))
    (long cursor)))

;; =============================================================================
;; 2. Event Normalization & Offer Auto-Answer Policy (Pure)
;; =============================================================================

(defn normalize-bitecho-event
  "Pure function converting a raw Bitecho light-node event map into M4's
   canonical `{:id :kind :from :subnet-id :text :raw}` shape (or nil if non-message)."
  [raw-ev]
  (when (map? raw-ev)
    (let [etype (:event raw-ev)
          sid (or (:session_id raw-ev) (:session-id raw-ev))
          sub (or (:subnet_id raw-ev) (:subnet-id raw-ev))
          eid (or (:msg_id raw-ev)
                  (:msg-id raw-ev)
                  (when-let [ev-id (or (:event_id raw-ev) (:event-id raw-ev))]
                    (str etype ":" ev-id))
                  (when (and sid (some? (:seq raw-ev)))
                    (str etype ":" sid ":" (:seq raw-ev)))
                  (when (and sub (some? (:seq raw-ev)))
                    (str etype ":" sub ":" (:seq raw-ev)))
                  (str etype ":" (:timestamp_ms raw-ev) ":" (:from raw-ev)))]
      (case etype
        "broadcast-received"
        {:id eid
         :kind :broadcast
         :from (:from raw-ev)
         :subnet-id (or (:subnet_id raw-ev) "hive/poc")
         :text (str (or (:text raw-ev) ""))
         :raw raw-ev}

        "message-received"
        (cond-> {:id eid
                 :kind :dm
                 :from (:from raw-ev)
                 :subnet-id (:subnet_id raw-ev)
                 :text (str (or (:text raw-ev) ""))
                 :raw raw-ev}
          (or (:session_id raw-ev) (:session-id raw-ev))
          (assoc :session-id (str (or (:session_id raw-ev) (:session-id raw-ev)))))

        "p2p-offer-received"
        {:id eid
         :kind :p2p-offer
         :from (:from raw-ev)
         :session-id (:session_id raw-ev)
         :raw raw-ev}

        nil))))

(defn filter-event-by-target-subnet
  "Pure H2 filter: when `target-subnet-id` is non-blank and `ev` is a `:broadcast`
   whose `:subnet-id` does not match `target-subnet-id`, drops the event with a
   counted Rule-5 `:diagnose` record (`:non-target-subnet-ignored`).
   DMs (`:dm`) and `:p2p-offer` events pass through unchanged."
  [target-subnet-id ev]
  (if (and (map? ev)
           (= :broadcast (:kind ev))
           (some? target-subnet-id)
           (not (str/blank? (str target-subnet-id)))
           (not= (str (:subnet-id ev)) (str target-subnet-id)))
    {:event nil
     :diagnose {:effect :diagnose
                :reason :non-target-subnet-ignored
                :target-subnet-id (str target-subnet-id)
                :event-subnet-id (:subnet-id ev)
                :event-id (:id ev)}}
    {:event ev}))

(defn evaluate-offer-policy
  "Pure function evaluating a `p2p-offer-received` event against `policy`
   (`:roster-only` default, `:all`, or `:none`). Never drops silently: every
   decision carries a structured `:diagnose` record."
  [policy roster-set raw-ev]
  (let [sid (or (:session_id raw-ev) (:session-id raw-ev))
        from (:from raw-ev)
        eff-policy (keyword (or policy :roster-only))
        allow? (case eff-policy
                 :all (boolean (seq (str sid)))
                 :roster-only (boolean (and (seq (str sid)) (contains? (set roster-set) from)))
                 :none false
                 false)]
    (if allow?
      {:action :answer
       :session-id sid
       :from from
       :diagnose {:effect :diagnose :reason :p2p-offer-answered :policy eff-policy :session-id sid :from from}}
      {:action :ignore
       :session-id sid
       :from from
       :diagnose {:effect :diagnose :reason :p2p-offer-ignored :policy eff-policy :session-id sid :from from}})))

;; =============================================================================
;; 3. Live Bitecho IEventSource (F2 fail-closed, F3 caller-committed cursor, F6 loud errors)
;; =============================================================================

(defn make-bitecho-ingress
  "Creates a live `mealy.event.source/IEventSource` over `bitecho-light-node.cjs wait-event`.
   Does NOT persist the cursor inside `poll-event!` (F3: caller commits cursor via
   `write-cursor!` AFTER processing completes so mid-turn crashes replay instead of losing events).
   Defaults to fail-closed `:offer-policy :roster-only` (F2) and emits explicit `:diagnose`
   on non-zero `wait-event` failures (F6)."
  [{:keys [node-bin light-node-js state-dir events-file cursor-file offer-policy roster-set ctl-handler exec-fn target-subnet-id]}]
  (let [ev-file (str (or events-file (str state-dir "/events.jsonl")))
        cur-file (io/file (or cursor-file (str state-dir "/ingress-cursor.edn")))
        exec (or exec-fn bindings/default-exec-fn)
        policy (keyword (or offer-policy :roster-only))
        roster (set (or roster-set #{}))]
    (reify event-src/IEventSource
      (poll-event! [_ cursor timeout-ms]
        (let [cur (long (if (some? cursor) cursor (read-cursor cur-file)))
              cmd (cond-> [(bindings/resolve-node-bin node-bin)
                           (bindings/resolve-light-node-js light-node-js)
                           "wait-event"]
                    state-dir (into ["--state-dir" (str state-dir)])
                    true (into ["--events-out" ev-file
                                "--after-ts" (str cur)
                                "--timeout-ms" (str (long (or timeout-ms 60000)))]))
              {:keys [exit out err]} (exec cmd)
              exit-code (long (or exit -1))]
          (if-not (zero? exit-code)
            {:event nil
             :cursor cur
             :diagnose {:effect :diagnose
                        :reason :wait-event-failed
                        :exit exit-code
                        :error (let [e (str/trim (or err ""))]
                                 (if (str/blank? e) (str/trim (or out "wait-event-failed")) e))}}
            (let [parsed (try (json/read-str (str/trim (or out "")) :key-fn keyword)
                              (catch Exception _ nil))
                  timeout? (and (map? parsed) (false? (:ok parsed)) (= "timeout" (:error parsed)))]
              (cond
                timeout?
                {:event nil :cursor cur :timeout? true}

                (and (map? parsed) (false? (:ok parsed)))
                {:event nil
                 :cursor cur
                 :diagnose {:effect :diagnose
                            :reason :wait-event-error
                            :error (or (:error parsed) "unknown-wait-event-error")}}

                :else
                (let [raw-ev (if (map? (:event parsed)) (:event parsed) parsed)
                      next-cur (long (max cur (long (or (:timestamp_ms raw-ev)
                                                        (:next_cursor parsed)
                                                        (:cursor parsed)
                                                        (:event_id raw-ev)
                                                        cur))))
                      norm (normalize-bitecho-event raw-ev)]
                  (if (and (= :p2p-offer (:kind norm)) ctl-handler)
                    (let [decision (evaluate-offer-policy policy roster raw-ev)]
                      (when (= :answer (:action decision))
                        (ctl-handler {"cmd" "p2p-answer" "session_id" (:session-id decision)}))
                      {:event nil :cursor next-cur :diagnose (:diagnose decision)})
                    (let [{filtered-ev :event diag :diagnose}
                          (filter-event-by-target-subnet target-subnet-id norm)]
                      (cond-> {:event filtered-ev :cursor next-cur}
                        diag (assoc :diagnose diag))))))))))
      (close-source! [_] nil))))
