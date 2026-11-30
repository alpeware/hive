(ns clj-datalog.query
  "Pure Sans-IO `.cljc` Datalog Query Planner, Evaluator, Pull API, Single-Stream
   `as-of`/`since`, Pure Budgets & Fail-Closed Partial-Log Guard (`HIVE-BIP-002` §3).

   Zero wall-clock or I/O calls inside core: `:timeout-ms` and `:elapsed-ms` are
   derived strictly from shell-injected `:now-ms-fn` deltas."
  (:require [clj-datalog.btree :as btree]
            [clj-datalog.compare :as cmp]
            [clj-datalog.index :as idx]
            [clojure.string :as str]))

(def ^:const DEFAULT-MAX-STEPS
  "Default deterministic planner/join step cap."
  250000)

(def ^:const DEFAULT-MAX-SCANNED
  "Default datom scan cap per query."
  100000)

(def ^:const DEFAULT-MAX-INTERMEDIATE
  "Default intermediate relation tuple cap per query."
  50000)

(def ^:const DEFAULT-MAX-RESULT-ROWS
  "Default output result row cap per query."
  10000)

(def ^:const DEFAULT-TIMEOUT-MS
  "Default cooperative timeout budget in ms (enforced against injected `:now-ms-fn`)."
  5000)

(def closed-builtin-predicates
  "Closed pure cross-runtime built-in predicate set (`HIVE-BIP-002` §3.1)."
  {'= (fn [a b] (zero? (cmp/compare-values a b)))
   'not= (fn [a b] (not (zero? (cmp/compare-values a b))))
   '< (fn [a b] (neg? (cmp/compare-values a b)))
   '<= (fn [a b] (<= (cmp/compare-values a b) 0))
   '> (fn [a b] (pos? (cmp/compare-values a b)))
   '>= (fn [a b] (>= (cmp/compare-values a b) 0))
   'includes? (fn [s sub] (and (string? s) (string? sub) (str/includes? s sub)))
   'starts-with? (fn [s pre] (and (string? s) (string? pre) (str/starts-with? s pre)))
   'contains? (fn [coll k] (and (associative? coll) (contains? coll k)))
   'nil? nil?
   'some? some?})

(def closed-aggregates
  "Supported Phase A1 aggregate symbols."
  #{'count 'min 'max 'avg 'sum})

(defn- lvar?
  [x]
  (and (symbol? x) (str/starts-with? (name x) "?")))

(defn- wildcard?
  [x]
  (= x '_))

(defn- validate-where-clause!
  "Validates structured `:where` clauses (e.g. `not` / `not-join` arity and var-vector)
   so malformed queries fail closed with an explicit error (Axiom L5)."
  [c]
  (when (seq? c)
    (let [op (first c)]
      (cond
        (= op 'not)
        (when (< (count c) 2)
          (throw (ex-info "Invalid (not ...) clause: requires at least one body clause"
                          {:error :invalid-not-clause :clause c})))

        (= op 'not-join)
        (let [jvars (second c)]
          (when (or (< (count c) 3)
                    (not (vector? jvars))
                    (empty? jvars)
                    (not (every? lvar? jvars)))
            (throw (ex-info "Invalid (not-join [?v ...] clause+) syntax: requires non-empty logic-var vector and >= 1 body clause"
                            {:error :invalid-not-join :clause c}))))))))

(defn parse-query
  "Normalizes vector (`[:find ... :where ...]`) or map query specs into `{:find :in :where}`.
   Fails closed on unknown top-level clause keywords (Axiom L4) and malformed `not`/`not-join` (Axiom L5)."
  [qspec]
  (let [parsed
        (if (map? qspec)
          (do
            (when-let [bad (first (remove #{:find :in :where} (keys qspec)))]
              (throw (ex-info (str "Unknown query clause: " bad)
                              {:error :invalid-query-clause :clause bad})))
            qspec)
          (loop [rem qspec
                 cur-k nil
                 acc {:find [] :in [] :where []}]
            (if (empty? rem)
              acc
              (let [x (first rem)]
                (cond
                  (contains? #{:find :in :where} x)
                  (recur (rest rem) x acc)

                  (keyword? x)
                  (throw (ex-info (str "Unknown query clause: " x)
                                  {:error :invalid-query-clause :clause x}))

                  (nil? cur-k)
                  (throw (ex-info (str "Missing leading query clause keyword before: " x)
                                  {:error :invalid-query-clause :token x}))

                  :else
                  (recur (rest rem) cur-k (update acc cur-k conj x)))))))]
    (doseq [c (:where parsed)]
      (validate-where-clause! c))
    parsed))

(defn- check-budget!
  [budget-atom now-ms-fn t0-ms opts]
  (let [b @budget-atom
        now-ms (long (now-ms-fn))
        elapsed (- now-ms t0-ms)]
    (cond
      (> (:steps b) (:max-steps opts))
      (throw (ex-info "Query step budget exceeded"
                      {:error :query-budget-exceeded :budget :max-steps
                       :steps (:steps b) :scanned (:scanned b) :elapsed-ms elapsed}))

      (> (:scanned b) (:max-datoms-scanned opts))
      (throw (ex-info "Query scan budget exceeded"
                      {:error :query-budget-exceeded :budget :max-datoms-scanned
                       :steps (:steps b) :scanned (:scanned b) :elapsed-ms elapsed}))

      (> elapsed (:timeout-ms opts))
      (throw (ex-info "Query timeout budget exceeded"
                      {:error :query-budget-exceeded :budget :timeout-ms
                       :steps (:steps b) :scanned (:scanned b) :elapsed-ms elapsed})))))

(defn- tick-step!
  [budget-atom now-ms-fn t0-ms opts]
  (swap! budget-atom update :steps inc)
  (check-budget! budget-atom now-ms-fn t0-ms opts))

(defn- tick-scan!
  [budget-atom n now-ms-fn t0-ms opts]
  (swap! budget-atom update :scanned + (long n))
  (check-budget! budget-atom now-ms-fn t0-ms opts))

(defn- match-pattern-datoms
  "Selects the tightest covering B-tree index (`EAVT`, `AVET`, `AEVT`) for a data pattern `[e a v]`."
  [db e-val a-val v-val]
  (let [e-bound? (some? e-val)
        a-bound? (some? a-val)
        v-bound? (some? v-val)]
    (cond
      (and e-bound? a-bound?)
      (let [ds (idx/eavt-lookup db e-val a-val)]
        (if v-bound?
          (filterv #(zero? (cmp/compare-values (nth % 2) v-val)) ds)
          ds))

      (and a-bound? v-bound?)
      (mapv (fn [[a v e tx]] [e a v tx]) (idx/avet-lookup db a-val v-val))

      a-bound?
      (mapv (fn [[a e v tx]] [e a v tx])
            (btree/range-slice (:aevt db)
                               [a-val nil nil nil]
                               [a-val cmp/MAX-SENTINEL cmp/MAX-SENTINEL cmp/MAX-SENTINEL]
                               idx/compare-aevt))

      e-bound?
      (btree/range-slice (:eavt db)
                         [e-val nil nil nil]
                         [e-val cmp/MAX-SENTINEL cmp/MAX-SENTINEL cmp/MAX-SENTINEL]
                         idx/compare-eavt)

      :else
      (btree/to-vec (:eavt db)))))

(defn- bind-term
  [env pattern-term actual-val]
  (cond
    (wildcard? pattern-term) env
    (lvar? pattern-term)
    (if (contains? env pattern-term)
      (when (zero? (cmp/compare-values (get env pattern-term) actual-val)) env)
      (assoc env pattern-term actual-val))
    :else
    (when (zero? (cmp/compare-values pattern-term actual-val)) env)))

(defn- pattern-selectivity
  [clause bound-vars]
  (let [[e a v] clause
        e-b? (or (not (lvar? e)) (contains? bound-vars e))
        a-b? (or (not (lvar? a)) (contains? bound-vars a))
        v-b? (or (not (lvar? v)) (contains? bound-vars v))]
    (cond
      (and e-b? a-b? v-b?) 0
      (and e-b? a-b?) 1
      (and a-b? v-b?) 2
      a-b? 3
      e-b? 4
      :else 5)))

(defn- eval-data-clause
  [db rel clause budget-atom now-ms-fn t0-ms opts]
  (let [[pe pa pv] clause
        out (volatile! (transient []))]
    (doseq [env rel]
      (tick-step! budget-atom now-ms-fn t0-ms opts)
      (let [ev (cond (lvar? pe) (get env pe) (wildcard? pe) nil :else pe)
            av (cond (lvar? pa) (get env pa) (wildcard? pa) nil :else pa)
            vv (cond (lvar? pv) (get env pv) (wildcard? pv) nil :else pv)
            _ (when (and (nil? ev) (nil? av) (nil? vv) (not (:allow-full-scan? opts)))
                (throw (ex-info "Unbound [?e ?a ?v] full scan requires :allow-full-scan? true"
                                {:error :unbound-full-scan-rejected :clause clause})))
            datoms (match-pattern-datoms db ev av vv)]
        (tick-scan! budget-atom (count datoms) now-ms-fn t0-ms opts)
        (doseq [[de da dv _tx] datoms]
          (tick-step! budget-atom now-ms-fn t0-ms opts)
          (when-let [e1 (bind-term env pe de)]
            (when-let [e2 (bind-term e1 pa da)]
              (when-let [e3 (bind-term e2 pv dv)]
                (let [t (vswap! out conj! e3)]
                  (when (> (count t) (:max-intermediate-tuples opts))
                    (throw (ex-info "Intermediate tuple budget exceeded"
                                    {:error :query-budget-exceeded
                                     :budget :max-intermediate-tuples
                                     :steps (:steps @budget-atom)
                                     :scanned (:scanned @budget-atom)
                                     :elapsed-ms (- (long (now-ms-fn)) t0-ms)}))))))))))
    (persistent! @out)))

(defn- eval-pred-clause
  [rel pred-expr budget-atom now-ms-fn t0-ms opts]
  (let [[op & args] pred-expr
        pred-fn (get closed-builtin-predicates op)]
    (when-not pred-fn
      (throw (ex-info (str "Unsupported predicate: " op)
                      {:error :unsupported-query-predicate :predicate op})))
    (filterv (fn [env]
               (tick-step! budget-atom now-ms-fn t0-ms opts)
               (let [resolved (mapv (fn [a] (if (lvar? a) (get env a) a)) args)]
                 (boolean (apply pred-fn resolved))))
             rel)))

(defn- clause-kind
  [c]
  (cond
    (and (seq? c) (contains? #{'not 'not-join} (first c))) :not
    (and (vector? c) (= 1 (count c)) (seq? (first c))) :pred
    (vector? c) :data
    :else :unknown))

(defn- eval-clauses
  [db init-rel clauses budget-atom now-ms-fn t0-ms opts]
  (let [data-clauses (filterv #(= :data (clause-kind %)) clauses)
        pred-clauses (filterv #(= :pred (clause-kind %)) clauses)
        not-clauses (filterv #(= :not (clause-kind %)) clauses)
        ;; Greedy selectivity-ordered data joins
        rel-after-data
        (loop [rem-data data-clauses
               rel init-rel
               bound (set (keys (first init-rel)))]
          (if (or (empty? rem-data) (empty? rel))
            rel
            (let [ordered (sort-by #(pattern-selectivity % bound) rem-data)
                  next-c (first ordered)
                  rest-c (vec (rest ordered))
                  rel' (eval-data-clause db rel next-c budget-atom now-ms-fn t0-ms opts)
                  new-bound (into bound (filter lvar? next-c))]
              (recur rest-c rel' new-bound))))
        rel-after-preds
        (reduce (fn [rel pc]
                  (if (empty? rel)
                    rel
                    (eval-pred-clause rel (first pc) budget-atom now-ms-fn t0-ms opts)))
                rel-after-data
                pred-clauses)]
    (reduce (fn [rel nc]
              (if (empty? rel)
                rel
                (let [is-join? (= 'not-join (first nc))
                      join-vars (when is-join? (vec (second nc)))
                      sub-clauses (if is-join? (vec (drop 2 nc)) (vec (rest nc)))]
                  (filterv (fn [env]
                             (tick-step! budget-atom now-ms-fn t0-ms opts)
                             (let [sub-env (if is-join? (select-keys env join-vars) env)]
                               (empty? (eval-clauses db [sub-env] sub-clauses budget-atom now-ms-fn t0-ms opts))))
                           rel))))
            rel-after-preds
            not-clauses)))

(defn- has-closed-world-op?
  [parsed]
  (let [has-not? (boolean (some #(= :not (clause-kind %)) (:where parsed)))
        has-agg? (boolean (some (fn [f] (and (seq? f) (contains? closed-aggregates (first f))))
                                (:find parsed)))]
    (or has-not? has-agg?)))

(defn- compute-basis
  [db budget-atom elapsed-ms]
  (let [streams (:streams db)
        all-complete? (cond
                        (and (empty? streams) (pos? (idx/datom-count db))) false
                        (empty? streams) true
                        :else (every? (fn [[_ s]]
                                        (and (true? (:genesis-contiguous? s))
                                             (empty? (:missing-cids s))
                                             (some? (:merkle-root s))))
                                      streams))
        missing (vec (mapcat :missing-cids (vals streams)))]
    {:streams streams
     :complete-history? all-complete?
     :missing-cids missing
     :steps (:steps @budget-atom)
     :scanned (:scanned @budget-atom)
     :elapsed-ms elapsed-ms}))

(defn- apply-aggregate
  [agg-sym vals-seq]
  (case agg-sym
    count (count vals-seq)
    min (when (seq vals-seq) (first (sort cmp/compare-values vals-seq)))
    max (when (seq vals-seq) (last (sort cmp/compare-values vals-seq)))
    sum (do
          (when-not (every? number? vals-seq)
            (throw (ex-info "Non-numeric value in sum aggregate"
                            {:error :non-numeric-aggregate-value :aggregate :sum})))
          (reduce + 0 vals-seq))
    avg (when (seq vals-seq)
          (when-not (every? number? vals-seq)
            (throw (ex-info "Non-numeric value in avg aggregate"
                            {:error :non-numeric-aggregate-value :aggregate :avg})))
          (/ (double (reduce + 0 vals-seq)) (double (count vals-seq))))))

(defn- project-find
  [find-spec rel]
  (let [scalar? (and (= 2 (count find-spec)) (= '. (second find-spec)))
        coll? (and (= 1 (count find-spec))
                   (vector? (first find-spec))
                   (= 2 (count (first find-spec)))
                   (= '... (second (first find-spec))))
        has-agg? (some #(and (seq? %) (contains? closed-aggregates (first %))) find-spec)]
    (cond
      scalar?
      (let [v (first find-spec)]
        (when-let [env (first rel)]
          (get env v)))

      coll?
      (let [v (ffirst find-spec)]
        (vec (distinct (map #(get % v) rel))))

      has-agg?
      (let [group-vars (filterv lvar? find-spec)
            groups (if (empty? group-vars)
                     {[] rel}
                     (group-by (fn [env] (mapv #(get env %) group-vars)) rel))]
        (vec (for [[_ g-rel] groups
                   :when (seq g-rel)]
               (mapv (fn [item]
                       (if (seq? item)
                         (let [[agg-sym arg-var] item]
                           (apply-aggregate agg-sym (map #(get % arg-var) g-rel)))
                         (get (first g-rel) item)))
                     find-spec))))

      :else
      (vec (distinct (map (fn [env] (mapv #(get env %) find-spec)) rel))))))

(defn- bind-in-params
  [in-spec inputs]
  (let [non-db-params (vec (remove #(= '$ %) in-spec))]
    (reduce (fn [rel [param val-in]]
              (cond
                (lvar? param)
                (mapv #(assoc % param val-in) rel)

                (and (vector? param) (= 2 (count param)) (= '... (second param)))
                (let [v (first param)]
                  (vec (for [env rel
                             x val-in]
                         (assoc env v x))))

                :else rel))
            [{}]
            (map vector non-db-params inputs))))

(defn q
  "Pure Sans-IO Datalog query evaluator returning `{:ok? true :results ... :basis ...}`
   or `{:ok? false :error ... :basis ...}`."
  ([db query-spec]
   (q db query-spec {}))
  ([db query-spec opts]
   (let [parsed (parse-query query-spec)
         now-ms-fn (or (:now-ms-fn opts) (constantly 0))
         t0-ms (long (now-ms-fn))
         eff-opts {:max-steps (long (or (:max-steps opts) DEFAULT-MAX-STEPS))
                   :max-datoms-scanned (long (or (:max-datoms-scanned opts) DEFAULT-MAX-SCANNED))
                   :max-intermediate-tuples (long (or (:max-intermediate-tuples opts) DEFAULT-MAX-INTERMEDIATE))
                   :max-result-rows (long (or (:max-result-rows opts) DEFAULT-MAX-RESULT-ROWS))
                   :timeout-ms (long (or (:timeout-ms opts) DEFAULT-TIMEOUT-MS))
                   :allow-full-scan? (boolean (:allow-full-scan? opts))}
         budget-atom (atom {:steps 0 :scanned 0})
         prelim-basis (compute-basis db budget-atom 0)]
     (if (and (false? (:complete-history? prelim-basis))
              (has-closed-world-op? parsed)
              (not (:allow-partial? opts)))
       {:ok? false
        :error :incomplete-log-for-closed-world-query
        :basis prelim-basis}
       (try
         (let [init-rel (bind-in-params (:in parsed) (:inputs opts))
               rel (eval-clauses db init-rel (:where parsed) budget-atom now-ms-fn t0-ms eff-opts)
               results (project-find (:find parsed) rel)
               elapsed (- (long (now-ms-fn)) t0-ms)
               basis (compute-basis db budget-atom elapsed)]
           (if (and (coll? results) (> (count results) (:max-result-rows eff-opts)))
             {:ok? false
              :error :query-budget-exceeded
              :budget :max-result-rows
              :basis basis}
             (cond-> {:ok? true
                      :results results
                      :basis basis}
               (false? (:complete-history? basis)) (assoc :partial-result? true))))
         (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) ex
           (let [d (ex-data ex)
                 elapsed (- (long (now-ms-fn)) t0-ms)]
             (merge {:ok? false
                     :error (or (:error d) :query-failed)
                     :basis (compute-basis db budget-atom elapsed)}
                    d))))))))

(defn pull
  "Pure `pull` API returning a map of requested `attrs` for entity `eid`."
  [db attrs eid]
  (reduce (fn [acc a]
            (if-let [v (idx/lookup-val db eid a)]
              (assoc acc a v)
              acc))
          {}
          attrs))

(defn- filter-db-by-tx
  [db stream-id pred-fn]
  (let [streams (:streams db)]
    (if (> (count streams) 1)
      {:ok? false :error :cross-stream-as-of-requires-single-stream :streams (keys streams)}
      (let [all-datoms (btree/to-vec (:eavt db))
            kept (filterv (fn [[_ _ _ tx]] (pred-fn tx)) all-datoms)
            db0 (assoc (idx/init-db {:schema (:schema db)
                                     :max-datoms (:max-datoms db)
                                     :max-index-bytes-est (:max-index-bytes-est db)})
                       :streams (select-keys streams [stream-id]))]
        (reduce (fn [d [e a v tx]]
                  (:db (idx/assert-datom d e a v tx {:allow-reserved? true})))
                db0
                kept)))))

(defn as-of
  "Returns a pure view of single-stream `db` containing only datoms with `tx <= cutoff-tx`.
   Fails closed with `{:ok? false :error :cross-stream-as-of-requires-single-stream}` on multi-stream DBs."
  [db stream-id cutoff-tx]
  (filter-db-by-tx db stream-id #(<= (cmp/compare-values % cutoff-tx) 0)))

(defn since
  "Returns a pure view of single-stream `db` containing only datoms with `tx > cutoff-tx`.
   Fails closed on multi-stream DBs."
  [db stream-id cutoff-tx]
  (filter-db-by-tx db stream-id #(pos? (cmp/compare-values % cutoff-tx))))
