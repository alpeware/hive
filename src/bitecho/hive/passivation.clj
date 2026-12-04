(ns bitecho.hive.passivation
  "Unification IV Wave 5 §A #3 — Agent Passivation Lifecycle
   (`dormant / activating / active / committing / passivated`).

   Pure Sans-IO Rule-4 single-authority generation-tagged lifecycle reducer +
   thin atomic disk-commit shell (`run-passivated-turn!`, `load-dormant-actor`).
   - In `:dormant`, `:resident-runtime` is strictly `nil` (zero resident memory).
   - Resume verifies `#6` `:behavior-cid` before activating; mismatch fails closed.
   - Crash during `:committing` rolls back cleanly to the last committed `:durable-state`
     (never torn) and emits a counted `:diagnose` record."
  (:require [bitecho.hive.executor :as exec]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file CopyOption Files StandardCopyOption]))

;; =============================================================================
;; 1. Pure Lifecycle State Machine (Rules 2, 4, 5)
;; =============================================================================

(defn- estimate-state-bytes
  [durable-state]
  (long (count (.getBytes (pr-str (or durable-state {})) "UTF-8"))))

(defn init-actor-lifecycle
  "Pure constructor for a dormant actor lifecycle state map."
  [{:keys [actor-id behavior-cid durable-state]
    :or {actor-id "actor-default" durable-state {}}}]
  {:actor-id (str actor-id)
   :behavior-cid behavior-cid
   :phase :dormant
   :generation 1
   :durable-state (or durable-state {})
   :resident-runtime nil
   :pending-commit nil
   :telemetry {:wakeups 0
               :update-cycles 0
               :durable-state-bytes (estimate-state-bytes durable-state)}
   :diagnostics {:behavior-cid-mismatch 0
                 :commit-crashed 0
                 :stale-generation-ignored 0
                 :invalid-transition 0}})

(defn- invalid-transition
  [state ev]
  [(update-in state [:diagnostics :invalid-transition] (fnil inc 0))
   [{:effect :diagnose
     :reason :invalid-transition
     :actor-id (:actor-id state)
     :phase (:phase state)
     :event (:event ev)}]])

(defn transition-lifecycle
  "Pure Rule-4 single-authority lifecycle reducer:
   `(transition-lifecycle state event) -> [new-state effects]`.
   Ignores stale-generation events (`event :generation < state :generation`) with
   a counted `:stale-generation-ignored` `:diagnose` effect."
  [state ev]
  (let [ev-gen (:generation ev)
        cur-gen (long (:generation state 1))]
    (if (and (some? ev-gen) (< (long ev-gen) cur-gen))
      [(update-in state [:diagnostics :stale-generation-ignored] (fnil inc 0))
       [{:effect :diagnose
         :reason :stale-generation-ignored
         :actor-id (:actor-id state)
         :event-generation (long ev-gen)
         :current-generation cur-gen}]]
      (case (:event ev)
        :wake-on-message
        (if-not (= :dormant (:phase state))
          (invalid-transition state ev)
          (let [cid-check (exec/verify-behavior-cid (:behavior-cid state) (:program ev))]
            (if-not (:ok? cid-check)
              [(update-in state [:diagnostics :behavior-cid-mismatch] (fnil inc 0))
               [(:diagnose cid-check)]]
              [(-> state
                   (assoc :phase :activating
                          :pending-message (:message ev))
                   (update :generation inc)
                   (update-in [:telemetry :wakeups] (fnil inc 0)))
               [{:effect :runtime/activate
                 :actor-id (:actor-id state)
                 :behavior-cid (:behavior-cid state)}]])))

        :activate-complete
        (if-not (= :activating (:phase state))
          (invalid-transition state ev)
          [(-> state
               (assoc :phase :active
                      :resident-runtime (or (:runtime ev) {:active? true}))
               (update :generation inc))
           []])

        :begin-commit
        (if-not (= :active (:phase state))
          (invalid-transition state ev)
          [(-> state
               (assoc :phase :committing
                      :pending-commit (:next-state ev))
               (update :generation inc))
           [{:effect :store/atomic-commit
             :actor-id (:actor-id state)
             :next-state (:next-state ev)}]])

        :commit-succeeded
        (if-not (= :committing (:phase state))
          (invalid-transition state ev)
          (let [committed (:pending-commit state)]
            [(-> state
                 (assoc :phase :passivated
                        :durable-state committed
                        :pending-commit nil
                        :pending-message nil)
                 (update :generation inc)
                 (update-in [:telemetry :update-cycles] (fnil inc 0))
                 (assoc-in [:telemetry :durable-state-bytes] (estimate-state-bytes committed)))
             []]))

        :commit-crashed
        (if-not (= :committing (:phase state))
          (invalid-transition state ev)
          [(-> state
               (assoc :phase :dormant
                      :resident-runtime nil
                      :pending-commit nil
                      :pending-message nil)
               (update :generation inc)
               (update-in [:diagnostics :commit-crashed] (fnil inc 0)))
           [{:effect :diagnose
             :reason :commit-crashed
             :actor-id (:actor-id state)
             :cause (or (:reason ev) :unknown)}]])

        :passivate
        (if-not (contains? #{:passivated :active} (:phase state))
          (invalid-transition state ev)
          [(-> state
               (assoc :phase :dormant
                      :resident-runtime nil
                      :pending-commit nil
                      :pending-message nil)
               (update :generation inc))
           [{:effect :runtime/release-memory :actor-id (:actor-id state)}]])

        (invalid-transition state ev)))))

;; =============================================================================
;; 2. Thin Atomic Disk-Commit Passivation Shell
;; =============================================================================

(defn save-dormant-actor!
  "Atomically persists actor durable state + behavior-cid + telemetry via temp-file move.
   Fails loudly (throws) if the atomic move fails (Rule 5)."
  [state-file actor]
  (let [f (io/file state-file)
        parent (.getParentFile f)]
    (when parent (.mkdirs parent))
    (let [payload {:actor-id (:actor-id actor)
                   :behavior-cid (:behavior-cid actor)
                   :durable-state (:durable-state actor)
                   :telemetry (:telemetry actor)
                   :diagnostics (:diagnostics actor)}
          tmp (.toFile (Files/createTempFile (.toPath (or parent (io/file ".")))
                                             (str (.getName f) ".")
                                             ".tmp"
                                             (make-array java.nio.file.attribute.FileAttribute 0)))]
      (spit tmp (pr-str payload))
      (Files/move (.toPath tmp)
                  (.toPath f)
                  ^"[Ljava.nio.file.CopyOption;"
                  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING StandardCopyOption/ATOMIC_MOVE])))
    actor))

(defn load-dormant-actor
  "Loads and schema-validates a persisted actor from `state-file` directly into
   `:dormant` (nil runtime). Throws loudly on malformed persisted state."
  [state-file]
  (let [raw (edn/read-string (slurp (io/file state-file)))]
    (when-not (and (map? raw)
                   (string? (:actor-id raw))
                   (not (str/blank? (:actor-id raw)))
                   (string? (:behavior-cid raw))
                   (= 64 (count (str/trim (:behavior-cid raw))))
                   (map? (:durable-state raw)))
      (throw (ex-info "Invalid persisted dormant actor schema"
                      {:state-file (str state-file)
                       :keys (when (map? raw) (keys raw))})))
    (-> (init-actor-lifecycle {:actor-id (:actor-id raw)
                               :behavior-cid (:behavior-cid raw)
                               :durable-state (:durable-state raw)})
        (assoc :telemetry (merge {:wakeups 0 :update-cycles 0
                                  :durable-state-bytes (estimate-state-bytes (:durable-state raw))}
                                 (:telemetry raw))
               :diagnostics (merge {:behavior-cid-mismatch 0 :commit-crashed 0
                                    :stale-generation-ignored 0 :invalid-transition 0}
                                   (:diagnostics raw))))))

(defn run-passivated-turn!
  "Executes one full `dormant -> activating -> active -> committing -> passivated -> dormant`
   turn behind the `#9` fuel-bounded executor boundary, committing state+cursor atomically
   to `state-file` when provided."
  [actor {:keys [state-file program message fuel-budget]
          :or {fuel-budget 100}}]
  (let [[a1 e1] (transition-lifecycle actor {:event :wake-on-message
                                             :message message
                                             :program program})]
    (if-not (= :activating (:phase a1))
      {:ok? false
       :failure-type (or (:reason (first e1)) :wake-failed)
       :actor a1
       :effects e1}
      (let [[a2 _] (transition-lifecycle a1 {:event :activate-complete :runtime {:program-id (:id program)}})
            exec-res (exec/execute-bounded-turn {:behavior-cid (:behavior-cid a2)
                                                 :program program
                                                 :state (:durable-state a2)
                                                 :message message
                                                 :fuel-budget fuel-budget})
            [next-st commit-effects] (exec/commit-executor-outcome (:durable-state a2) exec-res)
            next-st-with-cursor (cond-> next-st
                                  (some? (:cursor message)) (assoc :cursor (:cursor message)))]
        (if-not (:ok? exec-res)
          (let [[a-pass _] (transition-lifecycle (assoc a2 :durable-state next-st) {:event :passivate})]
            (when state-file
              (save-dormant-actor! state-file a-pass))
            {:ok? false
             :failure-type (:failure-type exec-res)
             :actor a-pass
             :effects commit-effects})
          (let [[a3 _] (transition-lifecycle a2 {:event :begin-commit :next-state next-st-with-cursor})
                [a4 _] (transition-lifecycle a3 {:event :commit-succeeded})
                [a5 _] (transition-lifecycle a4 {:event :passivate})]
            (when state-file
              (save-dormant-actor! state-file a5))
            {:ok? true
             :actor a5
             :effects commit-effects
             :fuel-used (:fuel-used exec-res)
             :tx-trace (:tx-trace exec-res)}))))))
