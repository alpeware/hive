(ns bitecho.hive.manifest
  "Unification IV Wave 5 §B #4 — Declarative Hive Manifest (`hive.manifest/v1`).

   Pure Sans-IO manifest canonicalizer, CID generator, deterministic compiler, and
   runtime drift detector:
   - Single content-addressed artifact declaring the swarm's agents, `#6` behavior CIDs,
     subscriptions, and closed `#7` caretaker capability grants.
   - Compiles deterministically to dormant `#3` actor lifecycles + `#7` caretaker states
     (zero ambient capabilities: grants not in the manifest do not exist at runtime).
   - `diff-running-vs-manifest` reads back a running swarm graph and flags any drift."
  (:require [bitecho.core.executor :as core-exec]
            [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            [bitecho.hive.caretaker :as caretaker]
            [bitecho.hive.passivation :as passivation]
            [clojure.string :as str]))

(def ^:const MANIFEST-SCHEMA-VERSION
  "Canonical schema version for declarative Hive manifests."
  "hive.manifest/v1")

(defn- normalize-agent-spec
  [spec]
  (let [caps (or (:capabilities spec) {})]
    {:agent-id (str (:agent-id spec))
     :behavior-cid (when (:behavior-cid spec) (str/lower-case (str/trim (str (:behavior-cid spec)))))
     :subscriptions (vec (sort (distinct (map str (or (:subscriptions spec) [])))))
     :capabilities {:allowed-verbs (vec (sort (distinct (map str (or (:allowed-verbs caps) [])))))
                    :allowed-subnets (vec (sort (distinct (map str (or (:allowed-subnets caps) [])))))
                    :max-calls (when (some? (:max-calls caps)) (long (:max-calls caps)))
                    :expires-ms (when (some? (:expires-ms caps)) (long (:expires-ms caps)))}}))

(defn canonicalize-manifest
  "Normalizes a manifest into deterministic canonical form (sorted agents, sorted sets)."
  [manifest]
  {:schema-version (str (:schema-version manifest))
   :swarm-id (str (:swarm-id manifest))
   :agents (->> (or (:agents manifest) [])
                (map normalize-agent-spec)
                (sort-by :agent-id)
                vec)})

(defn compute-manifest-cid
  "Pure `#4` function computing the canonical 64-char lowercase hex SHA-256 CID
   for a declarative Hive manifest."
  [manifest]
  (let [canon (canonicalize-manifest manifest)
        bytes (.getBytes (pr-str canon) "UTF-8")]
    (str/lower-case (fressian/bytes->hex (crypto/sha256 bytes)))))

(defn validate-manifest
  "Pure fail-closed manifest validator."
  [manifest]
  (let [agents (vec (or (:agents manifest) []))
        ids (mapv :agent-id agents)]
    (cond
      (not= MANIFEST-SCHEMA-VERSION (:schema-version manifest))
      {:ok? false :error "invalid-manifest-schema" :failure-type :invalid-manifest-schema}

      (str/blank? (str (:swarm-id manifest)))
      {:ok? false :error "missing-swarm-id" :failure-type :missing-swarm-id}

      (some (fn [a] (str/blank? (str (:agent-id a)))) agents)
      {:ok? false :error "invalid-agent-id" :failure-type :invalid-agent-id}

      (not= (count ids) (count (distinct ids)))
      {:ok? false :error "duplicate-agent-id" :failure-type :duplicate-agent-id}

      (some (fn [a]
              (not (core-exec/valid-cid64? (:behavior-cid a))))
            agents)
      {:ok? false :error "invalid-behavior-cid" :failure-type :invalid-behavior-cid}

      (some (fn [a]
              (let [mc (get-in a [:capabilities :max-calls])]
                (and (some? mc) (not (and (integer? mc) (>= (long mc) 0))))))
            agents)
      {:ok? false :error "invalid-max-calls" :failure-type :invalid-max-calls}

      (some (fn [a]
              (let [ex (get-in a [:capabilities :expires-ms])]
                (and (some? ex) (not (and (integer? ex) (pos? (long ex)))))))
            agents)
      {:ok? false :error "invalid-expires-ms" :failure-type :invalid-expires-ms}

      :else
      {:ok? true})))

(defn compile-manifest
  "Pure `#4` deterministic compiler translating a declarative Hive manifest into
   an initial swarm graph of dormant `#3` actors, `#7` closed-capability caretakers,
   and subscription sets."
  [manifest]
  (let [v (validate-manifest manifest)]
    (if-not (:ok? v)
      v
      (let [canon (canonicalize-manifest manifest)
            mcid (compute-manifest-cid canon)
            compiled-agents
            (into (sorted-map)
                  (map (fn [spec]
                         (let [aid (:agent-id spec)
                               caps (:capabilities spec)
                               actor (passivation/init-actor-lifecycle
                                      {:actor-id aid
                                       :behavior-cid (:behavior-cid spec)
                                       :durable-state {:cursor 0}})
                               ct (caretaker/make-caretaker-state
                                   {:caretaker-id (str (:swarm-id canon) "/" aid)
                                    :allowed-verbs (set (:allowed-verbs caps))
                                    :allowed-subnets (set (:allowed-subnets caps))
                                    :max-calls (:max-calls caps)
                                    :expires-ms (:expires-ms caps)})]
                           [aid {:agent-id aid
                                 :behavior-cid (:behavior-cid spec)
                                 :subscriptions (set (:subscriptions spec))
                                 :actor actor
                                 :caretaker-state ct}])))
                  (:agents canon))]
        {:ok? true
         :schema-version MANIFEST-SCHEMA-VERSION
         :swarm-id (:swarm-id canon)
         :manifest-cid mcid
         :agents compiled-agents}))))

(defn diff-running-vs-manifest
  "Pure `#4` readback & drift detector comparing a running swarm graph against its
   declared manifest. Returns `{:ok? true :manifest-cid ... :drifts [...]}`."
  [manifest running-swarm]
  (let [expected (compile-manifest manifest)]
    (if-not (:ok? expected)
      expected
      (let [exp-agents (:agents expected)
            run-agents (or (:agents running-swarm) {})
            all-ids (sort (distinct (concat (keys exp-agents) (keys run-agents))))
            drifts
            (reduce
             (fn [acc aid]
               (let [ea (get exp-agents aid)
                     ra (get run-agents aid)]
                 (cond
                   (nil? ra)
                   (conj acc {:kind :missing-agent :agent-id aid})

                   (nil? ea)
                   (conj acc {:kind :undeclared-agent :agent-id aid})

                   :else
                   (let [exp-cid (:behavior-cid ea)
                         run-cid (or (get-in ra [:actor :behavior-cid]) (:behavior-cid ra))
                         exp-subs (:subscriptions ea)
                         run-subs (set (or (:subscriptions ra) #{}))
                         exp-verbs (get-in ea [:caretaker-state :allowed-verbs])
                         run-verbs (get-in ra [:caretaker-state :allowed-verbs])
                         exp-cap-subs (get-in ea [:caretaker-state :allowed-subnets])
                         run-cap-subs (get-in ra [:caretaker-state :allowed-subnets])
                         exp-max (get-in ea [:caretaker-state :max-calls])
                         run-max (get-in ra [:caretaker-state :max-calls])
                         exp-exp (get-in ea [:caretaker-state :expires-ms])
                         run-exp (get-in ra [:caretaker-state :expires-ms])]
                     (cond-> acc
                       (not= exp-cid run-cid)
                       (conj {:kind :behavior-cid-drift :agent-id aid :expected exp-cid :actual run-cid})

                       (not= exp-subs run-subs)
                       (conj {:kind :subscriptions-drift :agent-id aid :expected exp-subs :actual run-subs})

                       (or (not= exp-verbs run-verbs)
                           (not= exp-cap-subs run-cap-subs)
                           (not= exp-max run-max)
                           (not= exp-exp run-exp))
                       (conj {:kind :capabilities-drift :agent-id aid
                              :expected {:allowed-verbs exp-verbs :allowed-subnets exp-cap-subs
                                         :max-calls exp-max :expires-ms exp-exp}
                              :actual {:allowed-verbs run-verbs :allowed-subnets run-cap-subs
                                       :max-calls run-max :expires-ms run-exp}}))))))
             []
             all-ids)]
        {:ok? true
         :manifest-cid (:manifest-cid expected)
         :drifted? (boolean (seq drifts))
         :drifts drifts}))))
