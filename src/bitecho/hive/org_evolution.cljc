(ns bitecho.hive.org-evolution
  "Pure Sans-IO `.cljc` Overnight Org-Structure Evolution Engine (2026-12-04, Brief CID 44c762a6...).

   Instantiates the canonical `nested-4-circle-pooled` single-EDN genesis config map
   (`resources/genesis/org-genesis-v1.edn`), enforces strict 42B ECH conservation
   (including explicit `:emission-reserve` and `:burned-cumulative` sinks), and executes
   fast-time deterministic org scenarios:
   - O1: Genesis instantiation, subnet->node capability coverage, and per-epoch 42B conservation
   - O2: Circle governance consent round + paramount-objection fail-closed guard
   - O3: Pooled-vault Spend-DAC faucet economics (400 bps epoch cap, 1M agent cap, 720-epoch expiry, INC-001)
   - O4: Probabilistic twin capability contributions settled via HIVE-BIP-003 utility curves
   - O5: Fast-time accumulation watch (per-node/per-circle balances, Top-1/Top-3 share, Gini,
         burn sinks, vault trajectory, and utopia-vs-dystopia readout)."
  (:require [clojure.set :as set]))

(def ^:private valid-node-types #{:light :full})
(def ^:private valid-node-natures #{:deterministic :probabilistic})

;; ---------------------------------------------------------------------------
;; Pure Deterministic PRNG (LCG — identical across JVM & CLJS)
;; ---------------------------------------------------------------------------

(defn- lcg-next
  "Pure 31-bit deterministic LCG step returning `[next-seed unit-double]`."
  [seed]
  (let [s (mod (+ (* 1103515245 (long seed)) 12345) 2147483648)]
    [s (/ (double s) 2147483648.0)]))

;; ---------------------------------------------------------------------------
;; Counted Rule 5 Diagnostics
;; ---------------------------------------------------------------------------

(defn- reject
  [st reason detail]
  (let [diag (merge {:reason reason :epoch (:epoch st)} detail)]
    [(-> st
         (update-in [:diagnostics :rejected-ops] inc)
         (update-in [:diagnostics :events] conj diag))
     [[:diagnose diag]]]))

;; ---------------------------------------------------------------------------
;; O1: Capability Coverage & Genesis Instantiation
;; ---------------------------------------------------------------------------

(defn verify-capability-coverage
  "Verifies that every node has valid `:type` and `:nature` (deterministic -> `:fn` symbol,
   probabilistic -> complete `:twin` spec) and that every capability declared on every subnet
   is covered by at least one node attached to that subnet."
  [cfg]
  (let [nodes (or (:nodes cfg) [])
        subnets (or (:subnets cfg) [])
        node-errors
        (vec
         (keep (fn [n]
                 (let [nid (:node/id n)
                       t (:type n)
                       nat (:nature n)]
                   (cond
                     (not (valid-node-types t))
                     {:node nid :error :invalid-node-type :type t}

                     (not (valid-node-natures nat))
                     {:node nid :error :invalid-node-nature :nature nat}

                     (and (= nat :deterministic) (not (symbol? (:fn n))))
                     {:node nid :error :missing-deterministic-fn}

                     (and (= nat :probabilistic)
                          (let [tw (:twin n)]
                            (not (and (map? tw)
                                      (string? (:prompt tw))
                                      (string? (:model tw))
                                      (keyword? (:adapter tw))
                                      (keyword? (:sandbox tw))
                                      (string? (:identity tw))))))
                     {:node nid :error :incomplete-twin-spec}

                     :else nil)))
               nodes))
        uncovered
        (vec
         (for [sub subnets
               :let [sid (:subnet/id sub)
                     attached-caps (into #{}
                                         (mapcat :capabilities)
                                         (filter #(some #{sid} (:subnets %)) nodes))]
               cap (:capabilities sub)
               :when (not (contains? attached-caps cap))]
           {:subnet sid :capability cap}))]
    {:ok? (and (empty? node-errors) (empty? uncovered))
     :node-errors node-errors
     :uncovered-capabilities uncovered
     :subnets-checked (count subnets)
     :nodes-checked (count nodes)}))

(defn instantiate-genesis
  "Purely instantiates the single-EDN org genesis config map into an in-memory Hive
   org state with strict 42B conservation and zero side effects."
  [cfg]
  (let [cap (long (get-in cfg [:tokenomics :cap] 42000000000))
        allocs (into {}
                     (map (fn [[k v]] [k (long v)]))
                     (get-in cfg [:tokenomics :allocations] {}))
        circles (into {}
                      (map (fn [c]
                             [(:circle/id c)
                              {:circle/id (:circle/id c)
                               :parent (:parent c)
                               :children (vec (or (:children c) []))
                               :vault-ref (:vault-ref c)
                               :members (set (:members c))
                               :threshold (long (or (:threshold c) 2))
                               :pointer-seq 0
                               :pointer-cid (:purpose-doc c)
                               :allocation 0}]))
                      (or (:circles cfg) []))
        nodes (into {}
                    (map (fn [n]
                           [(:node/id n)
                            (assoc n :balance 0)]))
                    (or (:nodes cfg) []))
        agents (into {}
                     (map (fn [a]
                            [(:agent/id a)
                             (assoc a :balance 0 :current-provider nil)]))
                     (or (:agents cfg) []))
        faucet-node (first (filter #(some #{:spend-dac-issue} (:capabilities %))
                                   (or (:nodes cfg) [])))
        faucet-policy (merge {:vault :ecosystem-vault
                              :cap 1000000
                              :expiry-epochs 720
                              :epoch-cap-bps 400
                              :allowed-ops #{:relay-burn}}
                             (:policy faucet-node))]
    {:version (:genesis/version cfg)
     :topology (:genesis/topology cfg)
     :brief-cid (:genesis/brief-cid cfg)
     :bitecho-sha (:genesis/bitecho-sha cfg)
     :cap cap
     :epoch 0
     :buckets allocs
     :circles circles
     :subnets (vec (or (:subnets cfg) []))
     :nodes nodes
     :agents agents
     :faucet-policy faucet-policy
     :faucet-epoch-issued {}
     :faucet-epoch-base-vault {}
     :faucet-agent-claimed {}
     :spend-dacs {}
     :burned-cumulative 0
     :diagnostics {:rejected-ops 0 :events []}
     :trace []}))

(defn total-ech
  "Sums all ECH across genesis buckets, circle allocations, node balances, agent balances,
   active Spend-DAC escrows, and cumulative burn sinks."
  [st]
  (let [bucket-sum (reduce + 0 (map long (vals (:buckets st))))
        circle-sum (reduce + 0 (map #(long (:allocation % 0)) (vals (:circles st))))
        node-sum (reduce + 0 (map #(long (:balance % 0)) (vals (:nodes st))))
        agent-sum (reduce + 0 (map #(long (:balance % 0)) (vals (:agents st))))
        dac-sum (reduce + 0 (map #(long (:remaining % 0)) (vals (:spend-dacs st))))
        burned (long (:burned-cumulative st 0))]
    (+ bucket-sum circle-sum node-sum agent-sum dac-sum burned)))

(defn conservation-holds?
  "True iff every bucket, circle, node, agent, Spend-DAC escrow, and burn sink is
   non-negative and their exact sum equals `:cap` (42B ECH)."
  [st]
  (and (every? #(>= (long %) 0) (vals (:buckets st)))
       (every? #(>= (long (:allocation % 0)) 0) (vals (:circles st)))
       (every? #(>= (long (:balance % 0)) 0) (vals (:nodes st)))
       (every? #(>= (long (:balance % 0)) 0) (vals (:agents st)))
       (every? #(>= (long (:remaining % 0)) 0) (vals (:spend-dacs st)))
       (>= (long (:burned-cumulative st 0)) 0)
       (= (long (:cap st)) (total-ech st))))

;; ---------------------------------------------------------------------------
;; Epoch Progression & Spend-DAC Expiry Sweep
;; ---------------------------------------------------------------------------

(defn advance-epochs
  "Advances `:epoch` by `delta` and sweeps expired Spend-DAC escrows back into
   `:ecosystem-vault`, preserving exact 42B conservation."
  [st delta]
  (let [d (max 0 (long delta))
        new-epoch (+ (long (:epoch st)) d)
        vault-k (get-in st [:faucet-policy :vault] :ecosystem-vault)
        [kept returned]
        (reduce-kv
         (fn [[acc ret] holder dac]
           (if (> new-epoch (long (:expires-epoch dac)))
             [acc (+ ret (long (:remaining dac 0)))]
             [(assoc acc holder dac) ret]))
         [{} 0]
         (:spend-dacs st))
        st' (-> st
                (assoc :epoch new-epoch
                       :spend-dacs kept)
                (update-in [:buckets vault-k] (fnil + 0) returned))]
    [st' (if (pos? returned)
           [[:spend-dac-expired-swept {:epoch new-epoch :returned-ech returned}]]
           [])]))

;; ---------------------------------------------------------------------------
;; O2: Circle Governance Consent Round + Paramount Objection Guard
;; ---------------------------------------------------------------------------

(defn run-circle-consent-round
  "Executes a governance consent round inside `circle-id`.
   - Any paramount objection from a valid circle member blocks the move fail-closed.
   - Non-member signers are ignored; quorum requires `>= threshold` distinct valid members.
   - On quorum with zero paramount objections, advances `:pointer-seq` and sets `:pointer-cid`."
  [st circle-id {:keys [proposal-id target-cid consents objections]}]
  (if-let [circle (get-in st [:circles circle-id])]
    (let [members (:members circle)
          valid-objections (filter #(contains? members (:member %)) (or objections []))
          valid-consents (set/intersection members (set (or consents [])))]
      (cond
        (seq valid-objections)
        (reject st :paramount-objection-blocked
                {:circle circle-id
                 :proposal-id proposal-id
                 :objections (vec valid-objections)})

        (< (count valid-consents) (long (:threshold circle)))
        (reject st :invalid-circle-quorum
                {:circle circle-id
                 :proposal-id proposal-id
                 :valid-consents (count valid-consents)
                 :threshold (:threshold circle)})

        :else
        (let [new-seq (inc (long (:pointer-seq circle 0)))
              st' (-> st
                      (assoc-in [:circles circle-id :pointer-seq] new-seq)
                      (assoc-in [:circles circle-id :pointer-cid] (str target-cid))
                      (update :trace conj {:event :circle-pointer-moved
                                           :epoch (:epoch st)
                                           :circle circle-id
                                           :proposal-id proposal-id
                                           :seq new-seq
                                           :cid (str target-cid)}))]
          [st' [[:circle-pointer-moved {:circle circle-id
                                        :proposal-id proposal-id
                                        :seq new-seq
                                        :cid (str target-cid)}]]])))
    (reject st :unknown-circle {:circle circle-id :proposal-id proposal-id})))

;; ---------------------------------------------------------------------------
;; O3: Pooled-Vault Spend-DAC Faucet (400 bps / 1M cap / 720-epoch / INC-001)
;; ---------------------------------------------------------------------------

(defn issue-faucet-dac
  "Issues a Spend-DAC grant from the pooled `:ecosystem-vault` to `holder-id` under the
   decided WS3 §11 + INC-001 policy (400 bps epoch cap, 1M per-agent cap, 720-epoch expiry)."
  [st holder-id requested-amount]
  (let [req (long requested-amount)
        policy (:faucet-policy st)
        vault-k (:vault policy :ecosystem-vault)
        epoch (long (:epoch st))
        vault-bal (long (get-in st [:buckets vault-k] 0))
        base-vault (long (or (get-in st [:faucet-epoch-base-vault epoch]) vault-bal))
        epoch-cap (quot (* base-vault (long (:epoch-cap-bps policy 400))) 10000)
        issued-this-epoch (long (get-in st [:faucet-epoch-issued epoch] 0))
        epoch-rem (max 0 (- epoch-cap issued-this-epoch))
        agent-cap (long (:cap policy 1000000))
        agent-claimed (long (get-in st [:faucet-agent-claimed holder-id] 0))
        agent-rem (max 0 (- agent-cap agent-claimed))
        grant (min req epoch-rem agent-rem vault-bal)]
    (cond
      (<= req 0)
      (reject st :invalid-faucet-request {:holder holder-id :requested req})

      (zero? agent-rem)
      (reject st :faucet-agent-cap-exceeded {:holder holder-id :claimed agent-claimed :cap agent-cap})

      (zero? epoch-rem)
      (reject st :faucet-epoch-cap-exceeded {:holder holder-id :epoch epoch :epoch-cap epoch-cap})

      (zero? grant)
      (reject st :faucet-vault-depleted {:holder holder-id :vault-bal vault-bal})

      :else
      (let [expires (+ epoch (long (:expiry-epochs policy 720)))
            allowed-ops (set (:allowed-ops policy #{:relay-burn}))
            existing (get-in st [:spend-dacs holder-id])
            new-dac {:holder holder-id
                     :remaining (+ (long (:remaining existing 0)) grant)
                     :issued-epoch epoch
                     :expires-epoch expires
                     :allowed-ops allowed-ops}
            throttled? (< grant req)
            st1 (-> st
                    (assoc-in [:faucet-epoch-base-vault epoch] base-vault)
                    (update-in [:buckets vault-k] - grant)
                    (update-in [:faucet-epoch-issued epoch] (fnil + 0) grant)
                    (update-in [:faucet-agent-claimed holder-id] (fnil + 0) grant)
                    (assoc-in [:spend-dacs holder-id] new-dac))
            st2 (if throttled?
                  (-> st1
                      (update-in [:diagnostics :rejected-ops] inc)
                      (update-in [:diagnostics :events] conj {:reason :faucet-claim-throttled
                                                              :epoch epoch
                                                              :holder holder-id
                                                              :requested req
                                                              :granted grant}))
                  st1)]
        [st2 (cond-> [[:faucet-dac-issued {:holder holder-id :granted grant :expires-epoch expires}]]
               throttled? (conj [:diagnose {:reason :faucet-claim-throttled
                                            :holder holder-id
                                            :requested req
                                            :granted grant}]))]))))

(defn spend-faucet-dac
  "Exercises a Spend-DAC for `op-kind`. Enforces expiry (720 epochs) and INC-001
   `:allowed-ops` (`:relay-burn` allowed -> burns into `:burned-cumulative`; `:transfer`
   rejected fail-closed with counted `:diagnose`)."
  [st holder-id op-kind amount]
  (let [amt (long amount)
        epoch (long (:epoch st))
        dac (get-in st [:spend-dacs holder-id])]
    (cond
      (nil? dac)
      (reject st :spend-dac-expired {:holder holder-id :op op-kind})

      (> epoch (long (:expires-epoch dac)))
      (let [vault-k (get-in st [:faucet-policy :vault] :ecosystem-vault)
            ret (long (:remaining dac 0))
            st-swept (-> st
                         (update :spend-dacs dissoc holder-id)
                         (update-in [:buckets vault-k] (fnil + 0) ret))]
        (reject st-swept :spend-dac-expired {:holder holder-id :op op-kind :returned ret}))

      (not (contains? (:allowed-ops dac) op-kind))
      (reject st :spend-dac-op-denied {:holder holder-id :op op-kind :allowed (:allowed-ops dac)})

      (or (<= amt 0) (> amt (long (:remaining dac 0))))
      (reject st :spend-dac-insufficient {:holder holder-id :requested amt :remaining (:remaining dac 0)})

      :else
      (let [rem' (- (long (:remaining dac)) amt)
            st' (-> st
                    (assoc-in [:spend-dacs holder-id :remaining] rem')
                    (update :burned-cumulative + amt))]
        [st' [[:spend-dac-burned {:holder holder-id :op op-kind :amount amt}]]]))))

;; ---------------------------------------------------------------------------
;; O4: Capability Invocation Settlement & HIVE-BIP-003 Utility Curves
;; ---------------------------------------------------------------------------

(defn- balance-path
  [st entity-id]
  (cond
    (contains? (:nodes st) entity-id) [:nodes entity-id :balance]
    (contains? (:agents st) entity-id) [:agents entity-id :balance]
    :else nil))

(defn- fund-entity-from-bucket
  [st bucket-k entity-id amount]
  (let [amt (long amount)
        avail (long (get-in st [:buckets bucket-k] 0))
        grant (min amt avail)
        p (balance-path st entity-id)]
    (if (and p (pos? grant))
      (-> st
          (update-in [:buckets bucket-k] - grant)
          (update-in p (fnil + 0) grant))
      st)))

(defn settle-capability-invocation
  "Settles a capability invocation from `buyer-id` to `provider-id`, paying `price` to
   provider and burning `burn` into `:burned-cumulative` (strict 42B conservation)."
  [st buyer-id provider-id capability price burn]
  (let [p-amt (long price)
        b-amt (long burn)
        total (+ p-amt b-amt)
        bp (balance-path st buyer-id)
        pp (balance-path st provider-id)]
    (cond
      (or (nil? bp) (nil? pp) (= buyer-id provider-id) (<= total 0) (neg? p-amt) (neg? b-amt))
      (reject st :invalid-capability-settlement {:buyer buyer-id :provider provider-id :capability capability})

      (< (long (get-in st bp 0)) total)
      (reject st :insufficient-balance-for-capability {:buyer buyer-id :required total :balance (get-in st bp 0)})

      :else
      (let [st' (-> st
                    (update-in bp - total)
                    (update-in pp + p-amt)
                    (update :burned-cumulative + b-amt))]
        [st' [[:capability-settled {:buyer buyer-id :provider provider-id :capability capability :price p-amt :burn b-amt}]]]))))

(defn score-provider-utility
  "HIVE-BIP-003 utility function for an agent selecting among capability providers."
  [utility-curve {:keys [provider-id success-rate norm-cost norm-latency sla-score]} current-provider]
  (let [w-s (double (or (:w-success utility-curve) 0.40))
        w-c (double (or (:w-cost utility-curve) 0.20))
        w-l (double (or (:w-latency utility-curve) 0.20))
        w-a (double (or (:w-sla utility-curve) 0.20))
        hyst (if (= provider-id current-provider)
               (double (or (:switching-hysteresis utility-curve) 0.05))
               0.0)]
    (+ (* w-s (double success-rate))
       (- (* w-c (double norm-cost)))
       (- (* w-l (double norm-latency)))
       (* w-a (double sla-score))
       hyst)))

(defn select-provider-by-utility
  "Selects the highest-utility provider for `agent` among `offers` (deterministic tie-break)."
  [agent offers]
  (let [uc (:utility-curve agent)
        cur (:current-provider agent)]
    (first
     (sort-by (fn [o] [(- (score-provider-utility uc o cur)) (str (:provider-id o))])
              offers))))

(def ^:private default-capability-offers
  [{:provider-id :vector-twin :capability :capability-publish :price 4000 :burn 200 :success-rate 0.96 :norm-cost 0.35 :norm-latency 0.25 :sla-score 0.94}
   {:provider-id :nexus-twin  :capability :canary-roll        :price 5000 :burn 250 :success-rate 0.98 :norm-cost 0.45 :norm-latency 0.20 :sla-score 0.97}
   {:provider-id :lumen-twin  :capability :audit-ledger       :price 3500 :burn 175 :success-rate 0.95 :norm-cost 0.28 :norm-latency 0.30 :sla-score 0.93}
   {:provider-id :axiom-twin  :capability :anchor-consent     :price 4500 :burn 225 :success-rate 0.97 :norm-cost 0.40 :norm-latency 0.28 :sla-score 0.96}])

(defn run-o4-twin-contributions
  "Runs `rounds` of HIVE-BIP-003 utility-driven twin capability contributions, settling ECH
   flows across probabilistic twins & ecosystem user agents while conserving 42B ECH."
  [cfg {:keys [rounds seed] :or {rounds 24 seed 1337}}]
  (let [st0 (reduce (fn [s aid] (fund-entity-from-bucket s :bootstrap aid 500000))
                    (instantiate-genesis cfg)
                    (keys (:agents (instantiate-genesis cfg))))
        agent-ids (vec (sort (keys (:agents st0))))
        {:keys [st settled revenues]}
        (loop [r 0
               rng (long seed)
               s st0
               cnt 0
               revs {}]
          (if (>= r (long rounds))
            {:st s :settled cnt :revenues revs}
            (let [[rng1 u1] (lcg-next rng)
                  aid (nth agent-ids (mod (int (* u1 (count agent-ids))) (count agent-ids)))
                  ag (get-in s [:agents aid])
                  chosen (select-provider-by-utility ag default-capability-offers)
                  [s1 _] (settle-capability-invocation s aid (:provider-id chosen)
                                                       (:capability chosen)
                                                       (:price chosen)
                                                       (:burn chosen))
                  ok? (> (:burned-cumulative s1) (:burned-cumulative s))
                  s2 (if ok?
                       (assoc-in s1 [:agents aid :current-provider] (:provider-id chosen))
                       s1)]
              (recur (inc r)
                     rng1
                     s2
                     (if ok? (inc cnt) cnt)
                     (if ok?
                       (update revs (:provider-id chosen) (fnil + 0) (:price chosen))
                       revs)))))]
    {:ok? (and (conservation-holds? st) (pos? settled))
     :conservation-ok? (conservation-holds? st)
     :total-ech (total-ech st)
     :settled-invocations settled
     :burned-cumulative (:burned-cumulative st)
     :provider-revenues revenues
     :final-state st}))

;; ---------------------------------------------------------------------------
;; O3 Faucet Sweep & O5 Fast-Time Accumulation Watch (Gini / Top-Share / Vault)
;; ---------------------------------------------------------------------------

(defn gini-coefficient
  "Exact Gini coefficient in [0.0, 1.0] for a non-negative numeric sequence `xs`."
  [xs]
  (let [vals-sorted (vec (sort (map double xs)))
        n (count vals-sorted)
        total (reduce + 0.0 vals-sorted)]
    (if (or (<= n 1) (<= total 0.0))
      0.0
      (let [weighted (reduce + 0.0
                             (map-indexed (fn [i x] (* (double (inc i)) x)) vals-sorted))]
        (max 0.0 (min 1.0 (/ (- (* 2.0 weighted) (* (double (inc n)) total))
                             (* (double n) total))))))))

(defn- participant-balances
  "Returns map of active participant IDs (probabilistic twins + ecosystem agents) to balances."
  [st]
  (merge
   (into {}
         (keep (fn [[nid n]]
                 (when (= :probabilistic (:nature n))
                   [nid (long (:balance n 0))])))
         (:nodes st))
   (into {}
         (map (fn [[aid a]] [aid (long (:balance a 0))]))
         (:agents st))))

(defn- circle-balances
  [st]
  (reduce-kv
   (fn [acc _ n]
     (if-let [c (:circle n)]
       (update acc c (fnil + 0) (long (:balance n 0)))
       acc))
   (into {} (map (fn [c] [c 0]) (keys (:circles st))))
   (:nodes st)))

(defn- snapshot-accumulation
  [st]
  (let [p-bals (participant-balances st)
        sorted-bals (vec (sort > (vals p-bals)))
        total-circ (long (reduce + 0 sorted-bals))
        top1 (if (pos? total-circ) (/ (double (or (first sorted-bals) 0)) (double total-circ)) 0.0)
        top3 (if (pos? total-circ) (/ (double (reduce + 0 (take 3 sorted-bals))) (double total-circ)) 0.0)
        vault-rem (long (get-in st [:buckets :ecosystem-vault] 0))
        vault-pct (/ (double vault-rem) 4200000000.0)]
    {:epoch (:epoch st)
     :conservation-ok? (conservation-holds? st)
     :gini (gini-coefficient sorted-bals)
     :top1-share top1
     :top3-share top3
     :circulating-participant-ech total-circ
     :burned-cumulative (:burned-cumulative st)
     :vault-remaining vault-rem
     :vault-remaining-pct vault-pct
     :active-dac-escrow (reduce + 0 (map #(long (:remaining % 0)) (vals (:spend-dacs st))))
     :per-circle-balances (circle-balances st)}))

(defn run-o3-faucet-sweep
  "Executes WS3 pooled-vault faucet sweep under `:steady-state` or `:viral-wave` profile."
  [cfg {:keys [profile epochs seed] :or {profile :steady-state epochs 60 seed 42}}]
  (let [st0 (instantiate-genesis cfg)
        {:keys [st claims throttled burned]}
        (loop [ep 0
               rng (long seed)
               s st0
               c-cnt 0
               t-cnt 0]
          (if (>= ep (long epochs))
            {:st s :claims c-cnt :throttled t-cnt :burned (:burned-cumulative s)}
            (let [viral-burst? (and (= profile :viral-wave) (<= 15 ep 35))
                  arrivals (if viral-burst? 220 3)
                  [s1 rng1 c1 t1]
                  (loop [i 0
                         s' s
                         r rng
                         cc c-cnt
                         tc t-cnt]
                    (if (>= i arrivals)
                      [s' r cc tc]
                      (let [[r' u] (lcg-next r)
                            holder (keyword (str "newcomer-" ep "-" i))
                            req (if viral-burst? 1000000 (+ 150000 (long (* u 350000))))
                            [s-iss eff-iss] (issue-faucet-dac s' holder req)
                            th? (some #(= :diagnose (first %)) eff-iss)
                            ;; Exercise legitimate :relay-burn on granted DAC
                            burn-amt (min 25000 (long (get-in s-iss [:spend-dacs holder :remaining] 0)))
                            [s-fin _] (if (pos? burn-amt)
                                        (spend-faucet-dac s-iss holder :relay-burn burn-amt)
                                        [s-iss []])]
                        (recur (inc i) s-fin r' (inc cc) (if th? (inc tc) tc)))))
                  [s2 _] (advance-epochs s1 1)]
              (recur (inc ep) rng1 s2 c1 t1))))
        max-claimed (reduce max 0 (cons 0 (vals (:faucet-agent-claimed st))))]
    {:profile profile
     :epochs epochs
     :conservation-ok? (conservation-holds? st)
     :total-ech (total-ech st)
     :total-claims claims
     :throttled-claims throttled
     :max-agent-claimed max-claimed
     :burned-cumulative burned
     :vault-remaining (get-in st [:buckets :ecosystem-vault])
     :vault-remaining-pct (/ (double (get-in st [:buckets :ecosystem-vault])) 4200000000.0)
     :final-state st}))

(defn- classify-regime
  [{:keys [gini top1-share vault-remaining-pct]}]
  (cond
    (or (>= (double gini) 0.65)
        (>= (double top1-share) 0.55)
        (< (double vault-remaining-pct) 0.15))
    :dystopia

    (and (< (double gini) 0.40)
         (< (double top1-share) 0.35)
         (> (double vault-remaining-pct) 0.50))
    :utopia

    :else
    :watch))

(defn run-o5-accumulation-watch
  "Runs `epochs` fast-time epochs combining pooled-vault faucet onboarding, relay burns,
   and HIVE-BIP-003 utility-curve twin capability invocations, tracking where value
   accumulates (per-node, per-circle, Top-1/Top-3 share, Gini, burn sinks, vault trajectory)
   and classifying the trajectory as `:utopia`, `:watch`, or `:dystopia`."
  [cfg {:keys [profile epochs seed] :or {profile :steady-state epochs 120 seed 2026}}]
  (let [base (instantiate-genesis cfg)
        ;; Seed initial working capital from :bootstrap across probabilistic twins + ecosystem agents
        init-entities (concat (keys (filter #(= :probabilistic (:nature (val %))) (:nodes base)))
                              (keys (:agents base)))
        st0 (reduce (fn [s eid] (fund-entity-from-bucket s :bootstrap eid 400000))
                    base
                    init-entities)
        agent-ids (vec (sort (keys (:agents st0))))
        {:keys [st series]}
        (loop [ep 0
               rng (long seed)
               s st0
               acc [(snapshot-accumulation st0)]]
          (if (>= ep (long epochs))
            {:st s :series acc}
            (let [viral-burst? (and (= profile :viral-wave) (<= 20 ep 45))
                  ;; 1. Faucet claims + relay burns
                  faucet-arrivals (if viral-burst? 180 2)
                  [s1 rng1]
                  (loop [i 0
                         s' s
                         r rng]
                    (if (>= i faucet-arrivals)
                      [s' r]
                      (let [[r' u] (lcg-next r)
                            holder (keyword (str "o5-user-" ep "-" i))
                            req (if viral-burst? 1000000 (+ 100000 (long (* u 250000))))
                            [s-iss _] (issue-faucet-dac s' holder req)
                            b-amt (min 15000 (long (get-in s-iss [:spend-dacs holder :remaining] 0)))
                            [s-b _] (if (pos? b-amt)
                                      (spend-faucet-dac s-iss holder :relay-burn b-amt)
                                      [s-iss []])]
                        (recur (inc i) s-b r'))))
                  ;; 2. Capability invocations driven by HIVE-BIP-003 utility curves
                  cap-rounds (if viral-burst? 6 3)
                  [s2 rng2]
                  (loop [k 0
                         s' s1
                         r rng1]
                    (if (>= k cap-rounds)
                      [s' r]
                      (let [[r' u] (lcg-next r)
                            aid (nth agent-ids (mod (int (* u (count agent-ids))) (count agent-ids)))
                            ag (get-in s' [:agents aid])
                            chosen (select-provider-by-utility ag default-capability-offers)
                            [s-cap _] (settle-capability-invocation
                                       s' aid (:provider-id chosen)
                                       (:capability chosen)
                                       (:price chosen)
                                       (:burn chosen))
                            ok? (> (:burned-cumulative s-cap) (:burned-cumulative s'))
                            s-next (if ok?
                                     (assoc-in s-cap [:agents aid :current-provider] (:provider-id chosen))
                                     s-cap)]
                        (recur (inc k) s-next r'))))
                  [s3 _] (advance-epochs s2 1)]
              (recur (inc ep) rng2 s3 (conj acc (snapshot-accumulation s3))))))
        final-snap (peek series)
        regime (classify-regime final-snap)
        proposals (cond-> []
                    (>= (double (:top1-share final-snap)) 0.35)
                    (conj {:proposal :dynamic-provider-fee-rebate-or-congestion-pricing
                           :trigger {:top1-share (:top1-share final-snap)}})
                    (< (double (:vault-remaining-pct final-snap)) 0.50)
                    (conj {:proposal :tighten-faucet-epoch-cap-bps-from-400-to-200
                           :trigger {:vault-remaining-pct (:vault-remaining-pct final-snap)}})
                    (>= (double (:gini final-snap)) 0.40)
                    (conj {:proposal :progressive-capability-burn-or-contributor-rebalancing
                           :trigger {:gini (:gini final-snap)}}))]
    {:profile profile
     :epochs epochs
     :conservation-ok? (every? :conservation-ok? series)
     :total-ech (total-ech st)
     :final-gini (:gini final-snap)
     :top1-share (:top1-share final-snap)
     :top3-share (:top3-share final-snap)
     :burned-cumulative (:burned-cumulative final-snap)
     :vault-remaining (:vault-remaining final-snap)
     :vault-remaining-pct (:vault-remaining-pct final-snap)
     :per-node-balances (participant-balances st)
     :per-circle-balances (:per-circle-balances final-snap)
     :regime regime
     :refinement-proposals proposals
     :epoch-series series}))

(def ^:private four-circle-capability-offers
  "All 4 circles represented as capability providers for the v2 endogenous counterfactual."
  [{:provider-id :vector-twin :circle :incubation     :capability :capability-publish :base-price 4000 :base-burn 200 :success-rate 0.96 :base-cost 0.35 :base-latency 0.25 :sla-score 0.94}
   {:provider-id :nexus-twin  :circle :infrastructure :capability :canary-roll        :base-price 5000 :base-burn 250 :success-rate 0.98 :base-cost 0.45 :base-latency 0.20 :sla-score 0.97}
   {:provider-id :lumen-twin  :circle :treasury       :capability :audit-ledger       :base-price 3500 :base-burn 175 :success-rate 0.95 :base-cost 0.28 :base-latency 0.30 :sla-score 0.93}
   {:provider-id :axiom-twin  :circle :infrastructure :capability :anchor-consent     :base-price 4500 :base-burn 225 :success-rate 0.97 :base-cost 0.40 :base-latency 0.28 :sla-score 0.96}
   {:provider-id :simon-twin  :circle :outreach       :capability :onboarding         :base-price 3800 :base-burn 190 :success-rate 0.96 :base-cost 0.32 :base-latency 0.26 :sla-score 0.95}])

(defn- endogenous-offers
  "Computes live congestion-adjusted `:price`, `:burn`, `:norm-cost`, and `:norm-latency`
   from each provider's recent utilization count so HIVE-BIP-003 utility curves respond
   endogenously to load concentration (closes Axiom M2/M3 in v2 counterfactual)."
  [offers load-by-provider congestion-slope]
  (let [total-load (max 1.0 (double (reduce + 0 (vals load-by-provider))))
        slope (double congestion-slope)]
    (mapv (fn [o]
            (let [pid (:provider-id o)
                  share (/ (double (get load-by-provider pid 0)) total-load)
                  mult (+ 1.0 (* slope share))
                  price (long (Math/round (* (double (:base-price o)) mult)))
                  burn (long (Math/round (* (double (:base-burn o)) (* mult mult))))]
              (assoc o
                     :price price
                     :burn burn
                     :norm-cost (min 1.0 (* (double (:base-cost o)) mult))
                     :norm-latency (min 1.0 (* (double (:base-latency o)) mult)))))
          offers)))

(defn run-o5-endogenous-counterfactual
  "v2 Counterfactual Experiment (preserves v1 `run-o5-accumulation-watch` untouched):
   Tests the 3 mechanism-design refinements proposed for Simon's morning report:
   1. Endogenous congestion pricing & latency (`norm-cost`/`norm-latency` rise with provider load)
      plus quadratic progressive burn on congested providers;
   2. Full 4-circle economic participation (including `:outreach`);
   3. Closed-loop buyer income recycling from `:emission-reserve` (strictly conserving 42B ECH)."
  [cfg {:keys [profile epochs seed congestion-slope buyer-stipend]
        :or {profile :viral-wave epochs 750 seed 2026 congestion-slope 2.5 buyer-stipend 12000}}]
  (let [base (instantiate-genesis cfg)
        init-entities (concat (keys (filter #(= :probabilistic (:nature (val %))) (:nodes base)))
                              (keys (:agents base)))
        st0 (reduce (fn [s eid] (fund-entity-from-bucket s :bootstrap eid 400000))
                    base
                    init-entities)
        agent-ids (vec (sort (keys (:agents st0))))
        {:keys [st series circle-revs]}
        (loop [ep 0
               rng (long seed)
               s st0
               load-map {}
               c-revs {:root 0 :treasury 0 :outreach 0 :incubation 0 :infrastructure 0}
               acc [(snapshot-accumulation st0)]]
          (if (>= ep (long epochs))
            {:st s :series acc :circle-revs c-revs}
            (let [viral-burst? (and (= profile :viral-wave) (<= 20 ep 45))
                  ;; 1. Faucet claims + relay burns (identical to v1)
                  faucet-arrivals (if viral-burst? 180 2)
                  [s1 rng1]
                  (loop [i 0
                         s' s
                         r rng]
                    (if (>= i faucet-arrivals)
                      [s' r]
                      (let [[r' u] (lcg-next r)
                            holder (keyword (str "o5v2-user-" ep "-" i))
                            req (if viral-burst? 1000000 (+ 100000 (long (* u 250000))))
                            [s-iss _] (issue-faucet-dac s' holder req)
                            b-amt (min 15000 (long (get-in s-iss [:spend-dacs holder :remaining] 0)))
                            [s-b _] (if (pos? b-amt)
                                      (spend-faucet-dac s-iss holder :relay-burn b-amt)
                                      [s-iss []])]
                        (recur (inc i) s-b r'))))
                  ;; 2. Closed-loop buyer income recycling from :emission-reserve (42B conserved)
                  s2 (reduce (fn [st-acc aid]
                               (fund-entity-from-bucket st-acc :emission-reserve aid buyer-stipend))
                             s1
                             agent-ids)
                  ;; 3. Endogenous congestion-priced capability invocations across all 4 circles
                  cap-rounds (if viral-burst? 6 3)
                  [s3 rng2 load' c-revs']
                  (loop [k 0
                         s' s2
                         r rng1
                         lm load-map
                         cr c-revs]
                    (if (>= k cap-rounds)
                      [s' r lm cr]
                      (let [[r' u] (lcg-next r)
                            aid (nth agent-ids (mod (int (* u (count agent-ids))) (count agent-ids)))
                            ag (get-in s' [:agents aid])
                            live-offers (endogenous-offers four-circle-capability-offers lm congestion-slope)
                            chosen (select-provider-by-utility ag live-offers)
                            [s-cap _] (settle-capability-invocation
                                       s' aid (:provider-id chosen)
                                       (:capability chosen)
                                       (:price chosen)
                                       (:burn chosen))
                            ok? (> (:burned-cumulative s-cap) (:burned-cumulative s'))
                            s-next (if ok?
                                     (assoc-in s-cap [:agents aid :current-provider] (:provider-id chosen))
                                     s-cap)]
                        (recur (inc k)
                               s-next
                               r'
                               (if ok? (update lm (:provider-id chosen) (fnil inc 0)) lm)
                               (if ok? (update cr (:circle chosen) (fnil + 0) (:price chosen)) cr)))))
                  ;; Decay load window slowly each epoch so congestion tracks recent utilization
                  decayed-load (into {} (map (fn [[k v]] [k (* 0.90 (double v))])) load')
                  [s4 _] (advance-epochs s3 1)]
              (recur (inc ep) rng2 s4 decayed-load c-revs' (conj acc (snapshot-accumulation s4))))))
        final-snap (peek series)
        regime (classify-regime final-snap)]
    {:profile profile
     :model :v2-endogenous-congestion-4circle
     :epochs epochs
     :conservation-ok? (every? :conservation-ok? series)
     :total-ech (total-ech st)
     :final-gini (:gini final-snap)
     :top1-share (:top1-share final-snap)
     :top3-share (:top3-share final-snap)
     :burned-cumulative (:burned-cumulative final-snap)
     :vault-remaining (:vault-remaining final-snap)
     :vault-remaining-pct (:vault-remaining-pct final-snap)
     :per-node-balances (participant-balances st)
     :circle-revenues circle-revs
     :regime regime}))
