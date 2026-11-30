(ns clj-datalog.shell
  "Pure Sans-IO Single-Authority Generation-Tagged `:shell/datalog` Lifecycle Reducer
   (`HIVE-BIP-002` §2.2, `AGENTS.md` Rules 4 & 5).

   All side effects (`:fetch-range`, `:emit`, `:diagnose`) are returned as data
   and executed strictly outside `swap!`. Stale callbacks (`gen < current`) are
   ignored with a counted `:diagnose` effect."
  (:require [clj-datalog.index :as idx]))

(defn init-shell-state
  "Initializes a single-authority generation-tagged `:shell/datalog` state map."
  [opts]
  {:phase :idle
   :generation 1
   :db (idx/init-db opts)
   :mounted-streams #{}
   :last-error nil
   :diagnostics {:dropped 0
                 :by-reason {}
                 :events []}})

(defn- record-diagnose
  [state reason detail]
  (let [diag (merge {:reason reason :generation (:generation state)} detail)]
    [(-> state
         (update-in [:diagnostics :dropped] inc)
         (update-in [:diagnostics :by-reason reason] (fnil inc 0))
         (update-in [:diagnostics :events] (fn [evts] (vec (take-last 64 (conj evts diag))))))
     [[:diagnose diag]]]))

(defn transition
  "Pure reducer `(transition state event) -> [new-state effects]`."
  [state event]
  (let [ev-type (:event/type event)
        cur-gen (:generation state)
        ev-gen (:generation event)]
    (if (and (some? ev-gen) (< (long ev-gen) (long cur-gen)))
      (record-diagnose state :stale-generation-callback {:event-type ev-type :event-gen ev-gen})
      (case ev-type
        :mount
        (let [sid (:stream-id event)
              next-gen (inc (long cur-gen))]
          [(-> state
               (assoc :phase :syncing :generation next-gen :last-error nil)
               (update :mounted-streams conj sid))
           [[:fetch-range {:stream-id sid :generation next-gen}]]])

        :reset
        (let [next-gen (inc (long cur-gen))]
          [(-> state
               (assoc :phase :idle
                      :generation next-gen
                      :db (idx/init-db {:max-datoms (:max-datoms (:db state))
                                        :max-index-bytes-est (:max-index-bytes-est (:db state))})
                      :mounted-streams #{}
                      :last-error nil))
           [[:emit {:event :datalog-reset :generation next-gen}]]])

        :range-loaded
        (let [db' (reduce (fn [d {:keys [e attrs tx]}]
                            (:db (idx/transact-map d e attrs tx)))
                          (:db state)
                          (:entries event))]
          [(assoc state :phase :ready :db db' :last-error nil)
           [[:emit {:event :datalog-ready
                    :stream-id (:stream-id event)
                    :datom-count (idx/datom-count db')}]]])

        :adapter-error
        (let [err (:error event)
              [st' effs] (record-diagnose (assoc state :phase :degraded :last-error err)
                                          :adapter-error
                                          {:error err})]
          [st' effs])

        (record-diagnose state :unknown-shell-event {:event-type ev-type})))))
