(ns bitecho.hive.executor
  "Unification IV Wave 5 §C #6 & §D #9 — Pure Sans-IO Code-as-CID & Isolated
   Fuel-Bounded Executor Boundary for Mealy/Hive Agent Turns.

   Delegates canonical `#6` CID computation & verification directly to the shared
   `.cljc` contract `bitecho.core.executor` (`compute-behavior-cid`, `verify-behavior-cid`),
   ensuring 100% identical canonical Fressian CIDs and `:behavior-cid-mismatch`
   failure-type vocabulary across `bitecho` and `hive`."
  (:require [bitecho.core.executor :as core-exec]))

;; =============================================================================
;; 1. §C #6 — Canonical Code-as-CID per Agent (Shared `.cljc` Contract)
;; =============================================================================

(defn compute-behavior-cid
  "Pure `#6` function delegating directly to `bitecho.core.executor/compute-behavior-cid`
   (canonical Fressian SHA-256 for structured programs, AST-canonical SHA-256 for source)."
  [program]
  (core-exec/compute-behavior-cid program))

(defn verify-behavior-cid
  "Pure `#6` fail-closed verifier delegating directly to
   `bitecho.core.executor/verify-behavior-cid` (`:behavior-cid-mismatch`) and
   attaching a structured Rule-5 `:diagnose` record on mismatch."
  [expected-cid program]
  (let [res (core-exec/verify-behavior-cid expected-cid program)]
    (if (:ok? res)
      res
      (assoc res :diagnose {:effect :diagnose
                            :reason :behavior-cid-mismatch
                            :expected-cid (:expected-cid res)
                            :actual-cid (:actual-cid res)}))))

;; =============================================================================
;; 2. §D #9 — Isolated Fuel-Bounded Executor Boundary & Small-Step Tx Trace
;; =============================================================================

(def ^:private known-step-ops
  #{:inc-counter :emit-reply :noop})

(defn- apply-step
  [st effects msg step]
  (case (:op step)
    :inc-counter
    [(update st :counter (fnil inc 0)) effects]

    :emit-reply
    (let [reply {:reply-to (:id msg) :text (str "ack:" (:text msg))}]
      [(update st :replies (fnil conj []) reply)
       (conj effects {:effect :net/reply :payload reply})])

    :noop
    [st effects]))

(defn execute-bounded-turn
  "Pure `#9` isolated fuel-bounded executor boundary:
   - Verifies `:behavior-cid` against `:program` via shared `bitecho.core.executor`.
   - Enforces `:fuel-budget` per step; exhaustion halts immediately with
     `:fuel-exhausted`, `:proposal nil`, and a counted `:diagnose` record.
   - Enforces zero store-write authority: any `:write-store` step halts immediately
     with `:store-write-denied`, `:proposal nil`, and a counted `:diagnose` record.
   - Fails closed on unknown step ops (`:unknown-step-op`, `:proposal nil`).
   - Records a deterministic small-step `:tx-trace` reproducible via `replay-tx-trace`."
  [{:keys [behavior-cid program state message fuel-budget]
    :or {fuel-budget 100}}]
  (let [cid-check (verify-behavior-cid behavior-cid program)]
    (if-not (:ok? cid-check)
      (assoc cid-check :proposal nil :fuel-used 0 :tx-trace [])
      (let [budget (long (max 0 (long fuel-budget)))
            steps (vec (or (:steps program) []))]
        (loop [idx 0
               rem-steps steps
               cur-st (or state {})
               effects []
               fuel-used 0
               trace []]
          (if (empty? rem-steps)
            {:ok? true
             :behavior-cid (:behavior-cid cid-check)
             :fuel-used fuel-used
             :fuel-remaining (- budget fuel-used)
             :proposal {:state cur-st :effects effects}
             :tx-trace trace}
            (let [step (first rem-steps)
                  op (:op step)
                  cost (long (max 1 (long (or (:cost step) 1))))
                  next-fuel (+ fuel-used cost)]
              (cond
                (> next-fuel budget)
                {:ok? false
                 :error "fuel-exhausted"
                 :failure-type :fuel-exhausted
                 :behavior-cid (:behavior-cid cid-check)
                 :fuel-used fuel-used
                 :fuel-budget budget
                 :failed-step idx
                 :proposal nil
                 :tx-trace []
                 :diagnose {:effect :diagnose
                            :reason :fuel-exhausted
                            :behavior-cid (:behavior-cid cid-check)
                            :fuel-used fuel-used
                            :fuel-budget budget
                            :failed-step idx}}

                (= :write-store op)
                {:ok? false
                 :error "store-write-denied"
                 :failure-type :store-write-denied
                 :behavior-cid (:behavior-cid cid-check)
                 :fuel-used fuel-used
                 :failed-step idx
                 :proposal nil
                 :tx-trace []
                 :diagnose {:effect :diagnose
                            :reason :store-write-denied
                            :behavior-cid (:behavior-cid cid-check)
                            :failed-step idx}}

                (not (contains? known-step-ops op))
                {:ok? false
                 :error "unknown-step-op"
                 :failure-type :unknown-step-op
                 :behavior-cid (:behavior-cid cid-check)
                 :fuel-used fuel-used
                 :failed-step idx
                 :proposal nil
                 :tx-trace []
                 :diagnose {:effect :diagnose
                            :reason :unknown-step-op
                            :op op
                            :behavior-cid (:behavior-cid cid-check)
                            :failed-step idx}}

                :else
                (let [[next-st next-effects] (apply-step cur-st effects message step)
                      tx-entry {:tx-idx idx :op op :cost cost :message message}]
                  (recur (inc idx)
                         (rest rem-steps)
                         next-st
                         next-effects
                         next-fuel
                         (conj trace tx-entry)))))))))))

(defn replay-tx-trace
  "Stretch `#9`: Deterministic small-step tx trace replayer reproducing the exact
   committed state and declared effects from `initial-state`, `program`, and `tx-trace`."
  [initial-state program tx-trace]
  (let [bcid (compute-behavior-cid program)]
    (loop [rem-tx (vec (or tx-trace []))
           cur-st (or initial-state {})
           effects []]
      (if (empty? rem-tx)
        {:ok? true :behavior-cid bcid :state cur-st :effects effects}
        (let [{:keys [op message]} (first rem-tx)]
          (cond
            (= :write-store op)
            {:ok? false :error "store-write-denied" :failure-type :store-write-denied}

            (not (contains? known-step-ops op))
            {:ok? false :error "unknown-step-op" :failure-type :unknown-step-op}

            :else
            (let [[next-st next-effects] (apply-step cur-st effects message {:op op})]
              (recur (rest rem-tx) next-st next-effects))))))))

(defn commit-executor-outcome
  "Pure runtime commit reducer (BIP-037 §2.1 directionality):
   Only the runtime commits executor proposals. On success, increments
   `[:diagnostics :executor-ok]`; on failure (`:fuel-exhausted`, `:store-write-denied`,
   `:behavior-cid-mismatch`, `:unknown-step-op`), leaves actor state untouched,
   increments `[:diagnostics failure-type]`, and emits the `:diagnose` effect."
  [actor-state outcome]
  (if (:ok? outcome)
    [(update-in (get-in outcome [:proposal :state]) [:diagnostics :executor-ok] (fnil inc 0))
     (vec (or (get-in outcome [:proposal :effects]) []))]
    (let [reason (or (:failure-type outcome) :executor-failed)
          diag (or (:diagnose outcome) {:effect :diagnose :reason reason})]
      [(update-in actor-state [:diagnostics reason] (fnil inc 0))
       [diag]])))
