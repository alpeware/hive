(ns bitecho.hive.executor
  "Unification IV Wave 5 §C #6 & §D #9 — Pure Sans-IO Code-as-CID & Isolated
   Fuel-Bounded Executor Boundary for Mealy/Hive Agent Turns.

   - `#6` Code-as-CID: Canonical SHA-256 hash (`compute-behavior-cid`) of an agent's
     canonical program structure + fail-closed `verify-behavior-cid`.
   - `#9` Isolated Fuel-Bounded Executor: Evaluates `(behavior-cid, state, message)`
     under an explicit `:fuel-budget` with zero store-write authority. Returns either
     a pure proposal `{:ok? true :proposal {:state ... :effects [...]} :tx-trace [...]}`
     or a fail-closed typed failure (`:fuel-exhausted`, `:store-write-denied`,
     `:code-cid-mismatch`) with a counted `:diagnose` record and ZERO committed state.
   - Stretch: Deterministic small-step tx trace recording & `replay-tx-trace`."
  (:require [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            [clojure.string :as str]
            [clojure.walk :as walk]))

;; =============================================================================
;; 1. §C #6 — Canonical Code-as-CID per Agent
;; =============================================================================

(defn- canonicalize-data
  "Deterministically sorts map keys recursively so equivalent program structures
   always hash to the exact same CID."
  [x]
  (walk/postwalk
   (fn [v]
     (cond
       (map? v) (into (sorted-map-by (fn [a b] (compare (pr-str a) (pr-str b)))) v)
       (set? v) (vec (sort-by pr-str v))
       :else v))
   x))

(defn compute-behavior-cid
  "Pure `#6` function computing the canonical 64-char lowercase hex SHA-256 CID
   for an agent behavior program."
  [program]
  (let [canon (canonicalize-data program)
        bytes (.getBytes (pr-str canon) "UTF-8")]
    (str/lower-case (fressian/bytes->hex (crypto/sha256 bytes)))))

(defn verify-behavior-cid
  "Pure `#6` fail-closed verifier comparing an expected `behavior-cid` against
   `program`. Emits a typed `:code-cid-mismatch` `:diagnose` record on mismatch."
  [expected-cid program]
  (let [actual (compute-behavior-cid program)
        exp (when (string? expected-cid) (str/lower-case (str/trim expected-cid)))]
    (if (and (string? exp) (= 64 (count exp)) (= exp actual))
      {:ok? true :behavior-cid actual}
      {:ok? false
       :error "code-cid-mismatch"
       :failure-type :code-cid-mismatch
       :expected-cid exp
       :actual-cid actual
       :diagnose {:effect :diagnose
                  :reason :code-cid-mismatch
                  :expected-cid exp
                  :actual-cid actual}})))

;; =============================================================================
;; 2. §D #9 — Isolated Fuel-Bounded Executor Boundary & Small-Step Tx Trace
;; =============================================================================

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
    [st effects]

    ;; Any unknown op fails closed as a no-op with an explicit effect marker
    [st (conj effects {:effect :diagnose :reason :unknown-step-op :op (:op step)})]))

(defn execute-bounded-turn
  "Pure `#9` isolated fuel-bounded executor boundary:
   - Verifies `:behavior-cid` against `:program` before executing step 0.
   - Enforces `:fuel-budget` per step; exhaustion halts immediately with
     `:fuel-exhausted`, `:proposal nil`, and a counted `:diagnose` record.
   - Enforces zero store-write authority: any `:write-store` step halts immediately
     with `:store-write-denied`, `:proposal nil`, and a counted `:diagnose` record.
   - Records a deterministic small-step `:tx-trace` (`[{:tx-idx :op :cost :message} ...]`)
     reproducible via `replay-tx-trace`."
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

                (= :write-store (:op step))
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

                :else
                (let [[next-st next-effects] (apply-step cur-st effects message step)
                      tx-entry {:tx-idx idx :op (:op step) :cost cost :message message}]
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
          (if (= :write-store op)
            {:ok? false :error "store-write-denied" :failure-type :store-write-denied}
            (let [[next-st next-effects] (apply-step cur-st effects message {:op op})]
              (recur (rest rem-tx) next-st next-effects))))))))

(defn commit-executor-outcome
  "Pure runtime commit reducer (BIP-037 §2.1 directionality):
   Only the runtime commits executor proposals. On failure (`:fuel-exhausted`,
   `:store-write-denied`, `:code-cid-mismatch`), leaves actor state untouched,
   increments `[:diagnostics failure-type]`, and emits the `:diagnose` effect."
  [actor-state outcome]
  (if (:ok? outcome)
    [(get-in outcome [:proposal :state])
     (vec (or (get-in outcome [:proposal :effects]) []))]
    (let [reason (or (:failure-type outcome) :executor-failed)
          diag (or (:diagnose outcome) {:effect :diagnose :reason reason})]
      [(update-in actor-state [:diagnostics reason] (fnil inc 0))
       [diag]])))
