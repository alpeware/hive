(ns bitecho.hive.showcase.rlvr-export
  "Pure Sans-IO `trace-v3 -> RLVR / SFT JSONL` Dataset Exporter (HIVE-BIP-004, Rule 2 & Rule 5).
   Deterministically validates Ed25519 signatures, Mealy hash chains, active `:capability/traces`
   consent, and zero-secret hygiene before emitting normalized ChatML trajectories + scalar
   reward tuples (`[pass, milestones, ech-efficiency, compliance]`).
   Never executes fine-tuning; strictly prepares verifiable consented CAS datasets."
  (:require [bitecho.hive.bounty-market :as bm]
            [clojure.string :as str]
            [mealy.graph.cas :as cas]
            [mealy.meta.harness :as meta-harness]
            #?(:clj [clojure.data.json :as json])))

(def rlvr-trajectory-schema
  "Canonical schema identifier for each exported RLVR/SFT trajectory line."
  "bitecho.rlvr-trajectory/v1")

(def rlvr-dataset-schema
  "Canonical schema identifier for an aggregated RLVR/SFT dataset manifest."
  "bitecho.rlvr-dataset/v1")

(def ^:private secret-patterns
  [#"sk-or-v1-[A-Za-z0-9_-]{8,}"
   #"sk-or-[A-Za-z0-9_-]{8,}"
   #"Bearer\s+[A-Za-z0-9._-]{12,}"
   #"--invite-code(?:=|\s+)[^\s\"']+"
   #"\"invite_code\"\s*:\s*\"[^\"]+\""
   #"bitecho-(?:alpha|pilot|trackc)-[A-Za-z0-9_-]{6,}"
   #"--keystore-passphrase(?:=|\s+)[^\s\"']+"])

(defn contains-secret?
  "Returns true if `x` (string or nested data) matches any forbidden secret/invite pattern."
  [x]
  (let [s (if (string? x) x (pr-str x))]
    (boolean (some #(re-find % s) secret-patterns))))

(defn scrub-secrets
  "Recursively scrubs forbidden secret/invite patterns from strings and nested collections."
  [x]
  (cond
    (string? x)
    (reduce (fn [acc pat] (str/replace acc pat "[REDACTED]")) x secret-patterns)

    (map? x)
    (into (empty x) (map (fn [[k v]] [k (scrub-secrets v)])) x)

    (vector? x)
    (mapv scrub-secrets x)

    (sequential? x)
    (doall (map scrub-secrets x))

    (set? x)
    (into #{} (map scrub-secrets) x)

    :else x))

(defn trace-v3->chatml-messages
  "Pure converter transforming a Trace v3 record (`:trace/prompt`, `:trace/events`)
   into canonical tool-call ChatML messages (`user`, `assistant`, `tool`) with secrets scrubbed."
  [trace-v3]
  (let [prompt (scrub-secrets (str (or (:trace/prompt trace-v3) "")))
        evs (vec (or (:trace/events trace-v3) []))
        base (if (str/blank? prompt) [] [{:role "user" :content prompt}])]
    (reduce
     (fn [msgs ev]
       (let [k (:kind ev)
             p (scrub-secrets (or (:payload ev) {}))]
         (case k
           :thinking
           (let [txt (or (:text p)
                         (when-let [rt (:reasoning-tokens p)]
                           (str "[reasoning_tokens=" rt "]"))
                         "")]
             (if (str/blank? (str txt))
               msgs
               (conj msgs {:role "assistant" :thinking (str txt)})))

           :tool-call
           (conj msgs {:role "assistant"
                       :tool_calls [{:name (str (or (:tool p) "tool"))
                                     :arguments (or (:args p) "")}]})

           :tool-result
           (conj msgs {:role "tool"
                       :name (str (or (:tool p) "tool"))
                       :exit_code (long (or (:exit-code p) 0))
                       :content (str (or (:output-sha256 p) (:output p) ""))})

           :output
           (let [txt (str (or (:text p) ""))]
             (if (str/blank? txt)
               msgs
               (conj msgs {:role "assistant" :content txt})))

           msgs)))
     base
     evs)))

(defn compute-rlvr-reward
  "Pure verifiable reward function combining correctness, milestone fraction, ECH efficiency,
   and strict compliance (zero reward on secret leak or `--autonomous` policy violation)."
  [{:keys [pass? milestones-passed milestones-total total-ech supervised-compliant? secret-free?
           reference-ech]
    :or {milestones-passed nil
         milestones-total nil
         total-ech 0.0
         supervised-compliant? true
         secret-free? true
         reference-ech 100.0}}]
  (let [compliant? (and (true? supervised-compliant?) (true? secret-free?))
        pass-score (if (true? pass?) 1.0 0.0)
        ms-score (cond
                   (and (integer? milestones-passed) (integer? milestones-total) (pos? (long milestones-total)))
                   (min 1.0 (max 0.0 (/ (double milestones-passed) (double milestones-total))))
                   (true? pass?) 1.0
                   :else 0.0)
        ech (max 0.0 (double (or total-ech 0.0)))
        ref-ech (max 1.0 (double (or reference-ech 100.0)))
        ech-eff (if (true? pass?)
                  (/ 1.0 (+ 1.0 (/ ech ref-ech)))
                  0.0)
        comp-score (if compliant? 1.0 0.0)
        scalar (if-not compliant?
                 0.0
                 (if (true? pass?)
                   (+ (* 0.55 pass-score) (* 0.25 ms-score) (* 0.20 ech-eff))
                   ;; Partial milestone credit (capped < 0.25) for hard-negative GRPO ranking
                   (* 0.20 ms-score)))]
    {:scalar-reward (double scalar)
     :components {:pass pass-score
                  :milestones ms-score
                  :ech-efficiency ech-eff
                  :compliance comp-score}}))

(defn- encode-jsonl-line
  [m]
  #?(:clj (json/write-str m :escape-slash false)
     :cljs (.stringify js/JSON (clj->js m))))

(defn export-cell->rlvr-record
  "Validates a matrix/showcase cell's Trace v3 cryptographically (Ed25519 sig + Mealy hash chain
   + active consent + zero secret leak) and exports a canonical `bitecho.rlvr-trajectory/v1` record.
   Fails closed with a counted `:diagnose` effect on any violation (Rule 5)."
  [cell {:keys [db now-ms reference-ech]
         :or {reference-ech 100.0}}]
  (let [bundle (or (:bundle cell) cell)
        tr (or (:trace-v3 cell) (:trace-v3 bundle) (:showcase/trace-v3 bundle))
        cell-id (str (or (:cell-id cell) (:cell/id cell) (:showcase/run-id bundle) (:trace/bounty-id tr) "unknown-cell"))]
    (cond
      (not (map? tr))
      {:ok? false :error :missing-trace-v3
       :diagnose {:effect :diagnose :reason :missing-trace-v3 :cell-id cell-id}}

      (contains-secret? tr)
      {:ok? false :error :secret-leak-in-trace
       :diagnose {:effect :diagnose :reason :secret-leak-in-trace :cell-id cell-id}}

      (str/blank? (str (or (:trace/consent-cap-cid tr) "")))
      {:ok? false :error :missing-trace-consent
       :diagnose {:effect :diagnose :reason :missing-trace-consent :cell-id cell-id}}

      :else
      (let [evs (vec (or (:trace/events tr) []))
            head (:trace/deliverable-cid tr)
            chain-ok? (and (seq evs) (string? head) (meta-harness/verify-trace-chain? evs head))
            ts-ms (let [t (:trace/timestamp-ms tr)] (if (integer? t) (long t) 0))
            eff-now (long (or now-ms (max 1 (+ ts-ms 1000))))
            verify-db (or db
                          (:db (bm/transact-capability
                                (bm/init-capability-db)
                                {:cap/id (str "standalone-" cell-id)
                                 :cap/cid (:trace/consent-cap-cid tr)
                                 :agent/id (str (or (:trace/actor-id tr) "agent"))
                                 :agent/pubkey (:trace/actor-pubkey tr)
                                 :cap/kind :capability/traces
                                 :cap/scope (or (:trace/scope tr) :subnet-only)
                                 :cap/epoch 1
                                 :cap/timestamp-ms (max 1 ts-ms)})))
            v3-res (bm/verify-trace-record-v3
                    verify-db tr
                    {:actor-pubkey (:trace/actor-pubkey tr)
                     :bounty-id (:trace/bounty-id tr)
                     :expected-scenario-id (:trace/scenario-id tr)
                     :required-scope (:trace/scope tr)
                     :consent-cap-cids #{(:trace/consent-cap-cid tr)}
                     :now-ms eff-now})]
        (cond
          (not chain-ok?)
          {:ok? false :error :invalid-trace-chain
           :diagnose {:effect :diagnose :reason :invalid-trace-chain :cell-id cell-id}}

          (not (:ok? v3-res))
          {:ok? false :error (or (:error v3-res) :invalid-trace-v3)
           :diagnose {:effect :diagnose :reason (or (:error v3-res) :invalid-trace-v3) :cell-id cell-id}}

          :else
          (let [pass? (cond
                        (boolean? (:pass? cell)) (:pass? cell)
                        (boolean? (:ok? cell)) (:ok? cell)
                        (boolean? (:ok? bundle)) (:ok? bundle)
                        (boolean? (:showcase/ok? bundle)) (:showcase/ok? bundle)
                        :else false)
                sup-ok? (and (not= :autonomous-policy-violation (:failure-category cell))
                             (not (false? (:supervised-compliant? cell))))
                reward (compute-rlvr-reward
                        {:pass? pass?
                         :milestones-passed (:milestones-passed cell)
                         :milestones-total (:milestones-total cell)
                         :total-ech (or (:total-ech cell)
                                        (get-in cell [:ech-economics :total-ech])
                                        (get-in cell [:ech :total-ech])
                                        0.0)
                         :supervised-compliant? sup-ok?
                         :secret-free? true
                         :reference-ech reference-ech})
                messages (trace-v3->chatml-messages tr)
                split (if (and pass? sup-ok?) :positive :hard-negative)
                rec {:schema rlvr-trajectory-schema
                     :cell-id cell-id
                     :track (or (:track cell) :track-a)
                     :harness (str (or (:trace/harness tr) (name (or (:harness cell) :unknown))))
                     :model (str (or (:trace/model tr) (:model cell) "unknown"))
                     :tier (or (:tier cell) :unknown)
                     :split split
                     :pass? pass?
                     :failure-category (:failure-category cell)
                     :wall-ms (long (or (:wall-ms cell) (:wall-ms bundle) 0))
                     :messages messages
                     :reward reward
                     :trace-head-hash head
                     :trace-sig (:trace/sig tr)
                     :consent-cap-cid (:trace/consent-cap-cid tr)
                     :actor-pubkey (:trace/actor-pubkey tr)}]
            {:ok? true
             :record rec
             :jsonl-line (encode-jsonl-line rec)}))))))

(defn build-rlvr-dataset
  "Pure aggregator converting a sequence of matrix cells into a deterministic, verified
   `bitecho.rlvr-dataset/v1` manifest + JSONL lines + counted `:diagnostics` for every rejected cell."
  ([cells] (build-rlvr-dataset cells {}))
  ([cells opts]
   (let [acc (reduce
              (fn [st cell]
                (let [r (export-cell->rlvr-record cell opts)]
                  (if (:ok? r)
                    (let [sp (get-in r [:record :split])]
                      (-> st
                          (update :records conj (:record r))
                          (update :jsonl-lines conj (:jsonl-line r))
                          (update (if (= :positive sp) :positives :hard-negatives) inc)))
                    (-> st
                        (update :rejected inc)
                        (update :diagnostics conj (:diagnose r))))))
              {:records []
               :jsonl-lines []
               :positives 0
               :hard-negatives 0
               :rejected 0
               :diagnostics []}
              (or cells []))
         payload-str (str/join "\n" (:jsonl-lines acc))]
     (assoc acc
            :ok? true
            :schema rlvr-dataset-schema
            :total-exported (count (:records acc))
            :dataset-sha256 (cas/sha256-str payload-str)))))
