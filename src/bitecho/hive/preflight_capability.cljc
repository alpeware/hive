(ns bitecho.hive.preflight-capability
  "Pure Sans-IO `.cljc` core for the `hive.twin-preflight.v1` network capability
   (`AGENTS.md` Rules 2, 4, 5):
   - Validates bounded capability requests (`:proposal-cid`, `:run-id`, `:max-review-rounds <= 3`)
   - Enforces non-overridable `:advisory-only? true` invariant
   - Single-authority generation-tagged lifecycle reducer enforcing concurrency cap = 1
     with counted `:diagnose` effects on busy rejections, invalid inputs, and stale callbacks
   - Builds deterministic canonical receipts (via `alpeware/clj-fressian` + `clj-datalog.storage/sha256-hex`)."
  (:require [clj-datalog.storage :as storage]
            [clojure.string :as str]
            [fressian.core :as fressian]))

(def ^:const CAPABILITY-ID
  "Canonical Bitecho network capability identifier."
  "hive.twin-preflight.v1")

(def ^:const CAPABILITY-VERSION
  "Capability contract version."
  1)

(def ^:const MAX-REVIEW-ROUNDS-CAP
  "Hard non-overridable upper bound on review rounds per capability invocation."
  3)

(def ^:const MAX-CONCURRENCY
  "Hard concurrency cap: at most 1 active twin pre-flight run per worker."
  1)

(def capability-descriptor
  "Machine-readable capability descriptor published on Bitecho for discovery."
  {:capability/id CAPABILITY-ID
   :capability/version CAPABILITY-VERSION
   :capability/advisory-only? true
   :capability/max-concurrency MAX-CONCURRENCY
   :capability/max-review-rounds MAX-REVIEW-ROUNDS-CAP
   :capability/input-schema {:proposal-cid :sha256-hex-64
                             :run-id :safe-slug-string
                             :blind-round1? :boolean
                             :max-review-rounds :int-1-to-3
                             :seed :int}
   :capability/output-schema {:ok? :boolean
                              :advisory-only? true
                              :status :keyword
                              :rounds :int
                              :turns :int
                              :merkle-root :sha256-hex-64
                              :trace-cid :sha256-hex-64
                              :summary-cid :sha256-hex-64
                              :receipt-sha256 :sha256-hex-64}})

(defn- valid-sha256-hex?
  [s]
  (boolean (and (string? s) (re-matches #"[0-9a-fA-F]{64}" s))))

(defn- valid-run-id?
  "Accepts safe slug run-ids starting with alphanumeric, max 80 chars, with no '..' path traversal (Axiom M2)."
  [s]
  (boolean (and (string? s)
                (<= 1 (count s) 80)
                (re-matches #"[a-zA-Z0-9][a-zA-Z0-9._-]*" s)
                (not (str/includes? s "..")))))

(defn validate-preflight-request
  "Validates and normalizes a `hive.twin-preflight.v1` request map.
   Fails closed on invalid CID, unsafe run-id, `:max-review-rounds > 3`, or `:advisory-only? false`."
  [req]
  (cond
    (not (map? req))
    {:ok? false :error :invalid-request :message "Request must be a map"}

    (false? (:advisory-only? req))
    {:ok? false :error :advisory-only-invariant-violated
     :message "hive.twin-preflight.v1 is strictly advisory-only; :advisory-only? false is forbidden"}

    (not (valid-sha256-hex? (:proposal-cid req)))
    {:ok? false :error :invalid-proposal-cid :proposal-cid (:proposal-cid req)}

    (not (valid-run-id? (:run-id req)))
    {:ok? false :error :invalid-run-id :run-id (:run-id req)}

    :else
    (let [rounds (if (contains? req :max-review-rounds) (:max-review-rounds req) MAX-REVIEW-ROUNDS-CAP)
          seed (if (contains? req :seed) (:seed req) 20261130)
          blind? (if (contains? req :blind-round1?) (boolean (:blind-round1? req)) true)]
      (cond
        (or (not (integer? rounds)) (< rounds 1) (> rounds MAX-REVIEW-ROUNDS-CAP))
        {:ok? false :error :invalid-max-review-rounds
         :max-review-rounds rounds
         :allowed-range [1 MAX-REVIEW-ROUNDS-CAP]}

        (not (integer? seed))
        {:ok? false :error :invalid-seed :seed seed}

        :else
        {:ok? true
         :request {:proposal-cid (str/lower-case (:proposal-cid req))
                   :run-id (:run-id req)
                   :blind-round1? blind?
                   :max-review-rounds (long rounds)
                   :seed (long seed)
                   :advisory-only? true}}))))

(defn build-preflight-receipt
  "Builds a canonical, content-hashed capability receipt with non-overridable `:advisory-only? true`."
  [{:keys [ok? status rounds turns merkle-root trace-cid summary-cid proposal-cid run-id error]}]
  (let [core-fields (cond-> {:capability/id CAPABILITY-ID
                             :capability/version CAPABILITY-VERSION
                             :ok? (boolean ok?)
                             :advisory-only? true
                             :proposal-cid (when proposal-cid (str/lower-case (str proposal-cid)))
                             :run-id (str run-id)}
                      status (assoc :status status)
                      (some? rounds) (assoc :rounds (long rounds))
                      (some? turns) (assoc :turns (long turns))
                      merkle-root (assoc :merkle-root (str merkle-root))
                      trace-cid (assoc :trace-cid (str trace-cid))
                      summary-cid (assoc :summary-cid (str summary-cid))
                      error (assoc :error error))
        receipt-sha256 (storage/sha256-hex (fressian/encode-canonical core-fields))]
    (assoc core-fields :receipt-sha256 receipt-sha256)))

(defn init-worker-state
  "Initializes single-authority generation-tagged state for the `hive.twin-preflight.v1` worker."
  []
  {:phase :idle
   :generation 1
   :active-request nil
   :last-receipt nil
   :last-error nil
   :diagnostics {:dropped 0 :stale 0 :busy 0 :invalid 0 :errors 0}})

(defn transition
  "Pure single-authority reducer `(transition state event) -> [new-state effects]`
   enforcing concurrency cap = 1, generation gating, and zero silent failures (Rules 4 & 5)."
  [state event]
  (let [etype (:event/type event)
        cur-gen (long (:generation state))
        ev-gen (:generation event)]
    (if (and (some? ev-gen) (< (long ev-gen) cur-gen))
      [(-> state
           (update-in [:diagnostics :stale] inc)
           (update-in [:diagnostics :dropped] inc))
       [[:diagnose {:reason :stale-generation-callback
                    :event-type etype
                    :event-generation ev-gen
                    :current-generation cur-gen}]]]
      (case etype
        :submit-request
        (let [val-res (validate-preflight-request (:request event))]
          (cond
            (not (:ok? val-res))
            [(-> state
                 (assoc :last-error (:error val-res))
                 (update-in [:diagnostics :invalid] inc)
                 (update-in [:diagnostics :dropped] inc))
             [[:diagnose {:reason :invalid-preflight-request :error (:error val-res)}]
              [:emit (build-preflight-receipt {:ok? false
                                               :run-id (or (get-in event [:request :run-id]) "invalid")
                                               :proposal-cid (get-in event [:request :proposal-cid])
                                               :error (:error val-res)})]]]

            (= :running (:phase state))
            [(-> state
                 (assoc :last-error :worker-busy)
                 (update-in [:diagnostics :busy] inc)
                 (update-in [:diagnostics :dropped] inc))
             [[:diagnose {:reason :concurrency-cap-busy
                          :active-run-id (get-in state [:active-request :run-id])
                          :rejected-run-id (get-in val-res [:request :run-id])}]
              [:emit (build-preflight-receipt {:ok? false
                                               :run-id (get-in val-res [:request :run-id])
                                               :proposal-cid (get-in val-res [:request :proposal-cid])
                                               :error :worker-busy})]]]

            :else
            (let [next-gen (inc cur-gen)
                  req (:request val-res)]
              [(assoc state
                      :phase :running
                      :generation next-gen
                      :active-request req
                      :last-error nil)
               [[:run-preflight {:generation next-gen :request req}]]])))

        :preflight-completed
        (if (or (not= :running (:phase state))
                (and (some? ev-gen) (not= (long ev-gen) cur-gen)))
          [(-> state
               (update-in [:diagnostics :dropped] inc))
           [[:diagnose {:reason :unexpected-completion :phase (:phase state) :generation ev-gen}]]]
          (let [req (:active-request state)
                res (:result event)
                receipt (build-preflight-receipt
                         (merge res
                                {:ok? true
                                 :proposal-cid (:proposal-cid req)
                                 :run-id (:run-id req)}))]
            [(assoc state
                    :phase :idle
                    :active-request nil
                    :last-receipt receipt
                    :last-error nil)
             [[:emit receipt]]]))

        :preflight-failed
        (if (or (not= :running (:phase state))
                (and (some? ev-gen) (not= (long ev-gen) cur-gen)))
          [(-> state
               (update-in [:diagnostics :dropped] inc))
           [[:diagnose {:reason :unexpected-failure :phase (:phase state) :generation ev-gen}]]]
          (let [req (:active-request state)
                err (or (:error event) :preflight-execution-failed)
                receipt (build-preflight-receipt {:ok? false
                                                  :proposal-cid (:proposal-cid req)
                                                  :run-id (:run-id req)
                                                  :error err})]
            [(-> state
                 (assoc :phase :idle
                        :active-request nil
                        :last-receipt receipt
                        :last-error err)
                 (update-in [:diagnostics :errors] inc))
             [[:diagnose {:reason :preflight-failed :error err :run-id (:run-id req)}]
              [:emit receipt]]]))

        [(update-in state [:diagnostics :dropped] inc)
         [[:diagnose {:reason :unknown-event-type :event-type etype}]]]))))
