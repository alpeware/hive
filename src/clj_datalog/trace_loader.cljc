(ns clj-datalog.trace-loader
  "Pure Sans-IO `.cljc` Two-Entity Hive Trace v2 Projector (`HIVE-BIP-002` §4).

   Projects each Hive Trace v2 episode into two explicit, joinable entity types:
   1. `:trace/episode` (`e = [:bitecho/cid <header-cid>]`)
   2. `:trace/turn` (`e = [:bitecho/cid <turn-id>]`) linked via `:trace/episode-ref`."
  (:require [clj-datalog.index :as idx]))

(defn- kw-or-nil
  [x]
  (cond
    (keyword? x) x
    (and (string? x) (seq x)) (keyword x)
    :else nil))

(defn load-trace-records
  "Projects a sequence of parsed Trace v2 turn maps for an episode into `db`.
   Returns `{:db db' :turns-loaded n :datoms-added m :rejected [...]}`."
  [db episode-id header-cid turn-maps]
  (let [ep-eid [:bitecho/cid (str header-cid)]
        first-turn (first turn-maps)
        merkle-root (or (:merkle_root first-turn) "unknown")
        team-reward (:terminal_team_reward first-turn)
        ep-tx [:stream 1 0 (str episode-id)]
        ep-attrs {:entity/type :trace/episode
                  :episode/id (str episode-id)
                  :episode/merkle-root (str merkle-root)
                  :episode/turn-count (count turn-maps)
                  :episode/team-reward team-reward}
        ep-res (idx/transact-map db ep-eid ep-attrs ep-tx)
        start-count (idx/datom-count db)
        {:keys [db rejected]}
        (reduce (fn [{:keys [db rejected]} turn]
                  (let [tseq (long (or (:turn_seq turn) 0))
                        t-eid [:bitecho/cid (str header-cid ":t" tseq)]
                        tx [:stream 1 tseq (str episode-id)]
                        verb (kw-or-nil (get-in turn [:action_structured :verb]))
                        attrs {:entity/type :trace/turn
                               :trace/episode-ref ep-eid
                               :trace/episode-id (str (or (:episode_id turn) episode-id))
                               :trace/turn-seq tseq
                               :trace/round (long (or (:round turn) 0))
                               :trace/stage (kw-or-nil (:stage turn))
                               :trace/actor (kw-or-nil (:agent_id turn))
                               :trace/model (str (or (:model_selector turn) "unknown"))
                               :trace/verb verb
                               :trace/latency-ms (:latency_ms turn)
                               :trace/simulation? (boolean (:simulation turn))}
                        r (idx/transact-map db t-eid attrs tx)]
                    {:db (:db r)
                     :rejected (into rejected (:rejected r))}))
                ep-res
                turn-maps)]
    {:db db
     :turns-loaded (count turn-maps)
     :datoms-added (- (idx/datom-count db) start-count)
     :rejected rejected}))
