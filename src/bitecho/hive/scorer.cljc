(ns bitecho.hive.scorer
  "Deterministic SCI-sandboxed Clojure Scorer (`R-2`, `.cljc`) + Offline Eval Sidecar.

   Evaluates pure scoring expressions inside `org.babashka/sci` so any verifier
   (in-memory, JVM host, or browser CLJS) can independently re-derive and
   Merkle-verify per-agent and team rewards from the trace alone."
  (:require [sci.core :as sci]))

(def ^:const DEFAULT-SCORER-SOURCE
  "Canonical deterministic SCI Clojure scorer for closed-loop governance episodes."
  "(fn [summary]
     (let [status (:status summary)
           invalid-count (long (or (:invalid-actions summary) 0))
           chaos-green? (boolean (:chaos-all-green? summary))
           sim-ok? (boolean (:sim-consent-isolated? summary))
           seats (:seats summary)
           base-team (case status
                       :fixed-point-2 (if (and chaos-green? sim-ok?) 1.0 0.5)
                       :fixed-point-1 (if sim-ok? 0.6 0.0)
                       :unresolved 0.25
                       0.0)
           penalty (* 0.1 invalid-count)
           team-reward (max 0.0 (- base-team penalty))
           agent-rewards (into {}
                               (map (fn [seat]
                                      (let [seat-inv (long (get-in summary [:invalid-by-seat seat] 0))]
                                        [seat (max 0.0 (- team-reward (* 0.25 seat-inv)))]))
                                    seats))]
       {:team-reward team-reward
        :agent-rewards agent-rewards
        :metrics {:status status
                  :invalid-actions invalid-count
                  :chaos-all-green? chaos-green?
                  :sim-consent-isolated? sim-ok?
                  :turn-count (long (or (:turn-count summary) 0))}}))")

(defn env-state->score-summary
  "Extracts a pure, compact summary map from `env-state` suitable for SCI scoring."
  [env-state]
  (let [turns (:turns env-state)
        invalid-by-seat (reduce (fn [acc t]
                                  (if (= :invalid-action (get-in t [:action :action/type]))
                                    (update acc (:actor-id t) (fnil inc 0))
                                    acc))
                                {}
                                turns)
        receipt (:sim-consent-receipt env-state)]
    {:status (:status env-state)
     :seats (:turn-order env-state)
     :turn-count (count turns)
     :invalid-actions (long (get-in env-state [:diagnostics :invalid-actions] 0))
     :invalid-by-seat invalid-by-seat
     :chaos-all-green? (boolean (get-in env-state [:chaos-results :all-green?]))
     :sim-consent-isolated? (if receipt
                              (and (true? (:simulation? receipt))
                                   (true? (:advisory-only receipt)))
                              true)}))

(defn score-episode
  "Evaluates `scorer-source` (default `DEFAULT-SCORER-SOURCE`) inside a pure SCI sandbox."
  ([env-state]
   (score-episode env-state DEFAULT-SCORER-SOURCE))
  ([env-state scorer-source]
   (let [summary (env-state->score-summary env-state)
         sci-fn (sci/eval-string scorer-source {:deny ['eval 'load-string]})]
     (sci-fn summary))))

(defn score-agent-payoffs
  "New pure function deriving per-agent mixed-motive payoffs from `{:fabric :market :agent-states}` + settled utility log.
   Generalizes net-ECH beyond the 3 LARG builders. Returns `{agent-id {:realized-utility double :net-ech long :survival? bool :sla-bps long :churned? bool}}`."
  [trial-state realized-utilities]
  (let [mkt (or (:market trial-state) {})
        agent-states (or (:agent-states trial-state) {})
        util-by-agent (cond
                        (map? realized-utilities)
                        (into {} (map (fn [[k v]] [k (double (or v 0.0))]) realized-utilities))

                        (sequential? realized-utilities)
                        (reduce (fn [acc entry]
                                  (if-let [aid (:agent-id entry)]
                                    (update acc aid (fnil + 0.0) (double (or (:realized-utility entry) 0.0)))
                                    acc))
                                {}
                                realized-utilities)

                        :else {})
        earned-map (or (:per-provider-earned-revenue-ech mkt)
                       (:larg-builder-earned-revenue-ech trial-state)
                       {})
        spend-map (or (:per-buyer-spend-ech mkt) {})
        faucet-map (or (:per-buyer-faucet-replenished-ech mkt) {})
        subfee-map (or (:per-provider-subnet-fees-ech mkt) {})
        burn-map (or (:per-provider-protocol-burns-ech mkt) {})
        builder-cf (or (:builder-cashflow trial-state) {})
        offers-by-prov (group-by :provider-id (vals (or (:offers mkt) {})))
        agent-ids (remove nil?
                          (distinct (concat (keys agent-states)
                                            (keys util-by-agent)
                                            (keys earned-map)
                                            (keys spend-map)
                                            (keys faucet-map)
                                            (keys subfee-map)
                                            (keys burn-map)
                                            (keys offers-by-prov)
                                            (keys builder-cf))))]
    (into {}
          (map (fn [aid]
                 (let [ast (get agent-states aid)
                       ru (double (or (get util-by-agent aid) (:realized-utility ast) 0.0))
                       cf (get builder-cf aid)
                       net-ech (if (and (empty? mkt) (map? cf))
                                 (- (+ (long (or (:earned-ech cf) 0))
                                       (long (or (:replenished-ech cf) 0)))
                                    (long (or (:buyer-spend-ech cf) 0))
                                    (long (or (:subnet-fees-paid-ech cf) 0))
                                    (long (or (:protocol-burns-paid-ech cf) 0)))
                                 (- (+ (long (get earned-map aid 0))
                                       (long (get faucet-map aid 0)))
                                    (long (get spend-map aid 0))
                                    (long (get subfee-map aid 0))
                                    (long (get burn-map aid 0))))
                       ever-entered? (if (contains? ast :ever-entered?)
                                       (boolean (:ever-entered? ast))
                                       (or (boolean (:churned? ast)) (contains? #{:bitecho :multi-home} (:home ast))))
                       churned? (boolean (or (:churned? ast) (and ever-entered? (= :alt (:home ast)))))
                       prov-offers (get offers-by-prov aid)
                       sla-bps (if (seq prov-offers)
                                 (long (Math/round (/ (double (reduce + 0 (map #(long (or (:attested-sla-bps %) 9500)) prov-offers)))
                                                      (double (count prov-offers)))))
                                 (long (Math/round (* 10000.0 (double (or (get-in ast [:beliefs :ema-sla]) 0.95))))))
                       survival? (and (not churned?)
                                      (or (empty? prov-offers)
                                          (boolean (some #(= :active (:status %)) prov-offers))))]
                   [aid {:realized-utility ru
                         :net-ech net-ech
                         :survival? survival?
                         :sla-bps sla-bps
                         :churned? churned?}])))
          agent-ids)))

(defn build-offline-eval-sidecar
  "Constructs a post-hoc offline evaluation sidecar linking a twin trace CID to the
   eventual real BIP receipt CID (never used as an in-episode reward)."
  [{:keys [twin-trace-cid real-bip-receipt-cid twin-outcome real-outcome early-objections-surfaced per-seat-agreement]}]
  {:offline-eval/version 1
   :offline-eval/twin-trace-cid (str twin-trace-cid)
   :offline-eval/real-bip-receipt-cid (str real-bip-receipt-cid)
   :offline-eval/outcome-match? (= twin-outcome real-outcome)
   :offline-eval/early-objections-surfaced (vec (or early-objections-surfaced []))
   :offline-eval/per-seat-agreement (or per-seat-agreement {})})
