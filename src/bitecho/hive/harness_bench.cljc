(ns bitecho.hive.harness-bench
  "Pure Sans-IO statistical aggregator and report generator for the MultiPL-E Clojure
   Harness x Gemini Benchmark (`dev_50_sealed.edn` / `tasks_sealed.edn`).

   Provides:
   - `wilson-ci-95`: exact Wilson score 95% confidence interval for pass@1.
   - `mcnemar-paired`: exact two-sided binomial McNemar paired test + continuity-corrected chi2
     with counted `:diagnose` for unpaired task IDs.
   - `holm-bonferroni-adjust`: step-down family-wise error-rate adjustment for pairwise tests.
   - `summarize-cell` / `summarize-matrix`: per-(model, harness) accuracy, nearest-rank latency
     p50/p95, token/time efficiency per passing task, and failure taxonomy with fail-closed
     `:diagnose` on malformed, mixed-cell, or duplicate rows (Rule 5: Zero Silent Failures).
   - `format-markdown-report`: deterministic Markdown summary table including Holm-Bonferroni
     adjusted p-values and surfaced diagnostics."
  (:require [clojure.string :as str]))

(def schema-version
  "Canonical trace row schema identifier."
  :bitecho.hive/harness-bench-row-v1)

(def valid-failure-categories
  "Allowed failure taxonomy categories for non-passing tasks."
  #{:syntax :timeout :logic :harness-error :unknown})

(def ^:private z-95 1.959963984540054)

(defn wilson-ci-95
  "Computes the exact Wilson score 95% confidence interval `{:rate :low :high}` for `k`
   successes out of `n` trials. Returns `nil` (fail-closed) when `n <= 0`, `k < 0`, or `k > n`."
  [k n]
  (when (and (integer? k) (integer? n) (pos? n) (<= 0 k n))
    (let [nf (double n)
          p (/ (double k) nf)
          z2 (* z-95 z-95)
          denom (+ 1.0 (/ z2 nf))
          center (/ (+ p (/ z2 (* 2.0 nf))) denom)
          half (/ (* z-95 (Math/sqrt (+ (/ (* p (- 1.0 p)) nf)
                                        (/ z2 (* 4.0 nf nf)))))
                  denom)
          lo (max 0.0 (- center half))
          hi (min 1.0 (+ center half))]
      {:rate p
       :low (min p lo)
       :high (max p hi)})))

(defn- log-factorial
  [n]
  (loop [i 2
         acc 0.0]
    (if (> i n)
      acc
      (recur (inc i) (+ acc (Math/log (double i)))))))

(defn- binomial-pmf-half
  "Exact P(X = k) for X ~ Binomial(m, 0.5) computed in log space to avoid overflow."
  [k m]
  (let [log-comb (- (log-factorial m) (log-factorial k) (log-factorial (- m k)))
        log-p (- log-comb (* (double m) (Math/log 2.0)))]
    (Math/exp log-p)))

(defn exact-binomial-two-sided-p
  "Exact two-sided binomial p-value for `a-only` vs `b-only` discordant pairs under H0: p = 0.5."
  [a-only b-only]
  (let [m (+ (long a-only) (long b-only))]
    (if (zero? m)
      1.0
      (let [k (min (long a-only) (long b-only))
            tail (reduce (fn [acc i] (+ acc (binomial-pmf-half i m)))
                         0.0
                         (range 0 (inc k)))]
        (min 1.0 (* 2.0 tail))))))

(defn holm-bonferroni-adjust
  "Applies step-down Holm-Bonferroni family-wise adjustment to a sequence of pairwise test maps
   containing `:exact-p-two-sided`. Preserves original order and attaches `:holm-p-adj` and
   `:significant-holm-05?`."
  [pairs]
  (let [items (vec (or pairs []))
        m (count items)]
    (if (zero? m)
      []
      (let [indexed (map-indexed (fn [idx item] {:idx idx :item item :p (double (or (:exact-p-two-sided item) 1.0))}) items)
            sorted-idx (vec (sort-by (fn [{:keys [p idx]}] [p idx]) indexed))
            adjusted (loop [rank 0
                            prev-adj 0.0
                            acc []]
                       (if (>= rank m)
                         acc
                         (let [{:keys [idx item p]} (nth sorted-idx rank)
                               raw-adj (min 1.0 (* p (double (- m rank))))
                               adj (max prev-adj raw-adj)
                               updated (assoc item
                                              :holm-p-adj adj
                                              :significant-holm-05? (< adj 0.05))]
                           (recur (inc rank) adj (conj acc [idx updated])))))]
        (->> adjusted
             (sort-by first)
             (mapv second))))))

(defn- non-neg-int-or-nil?
  [v]
  (or (nil? v) (and (integer? v) (not (neg? v)))))

(defn valid-bench-row?
  "Strict schema validator for `:bitecho.hive/harness-bench-row-v1` (no silent coercion of
   negative/non-integer metrics or unknown failure categories)."
  [row]
  (and (map? row)
       (string? (:task-id row))
       (not (str/blank? (:task-id row)))
       (or (keyword? (:harness row)) (and (string? (:harness row)) (not (str/blank? (:harness row)))))
       (string? (:model row))
       (not (str/blank? (:model row)))
       (boolean? (:passed? row))
       (non-neg-int-or-nil? (:duration-ms row))
       (non-neg-int-or-nil? (:turns row))
       (non-neg-int-or-nil? (:tool-calls row))
       (non-neg-int-or-nil? (:input-tokens row))
       (non-neg-int-or-nil? (:output-tokens row))
       (non-neg-int-or-nil? (:reasoning-tokens row))
       (non-neg-int-or-nil? (:cache-read-tokens row))
       (non-neg-int-or-nil? (:total-tokens row))
       (let [fc (:failure-category row)]
         (or (nil? fc) (contains? valid-failure-categories fc)))))

(defn- dedup-rows-with-diagnostics
  [rows]
  (reduce
   (fn [{:keys [seen valid diags] :as acc} row]
     (cond
       (not (valid-bench-row? row))
       (update acc :diags conj {:effect :diagnose
                                :reason :malformed-bench-row
                                :task-id (when (map? row) (:task-id row))})

       (contains? seen (:task-id row))
       (update acc :diags conj {:effect :diagnose
                                :reason :duplicate-task-id
                                :task-id (:task-id row)
                                :harness (:harness row)
                                :model (:model row)})

       :else
       {:seen (conj seen (:task-id row))
        :valid (conj valid row)
        :diags diags}))
   {:seen #{} :valid [] :diags []}
   (or rows [])))

(defn mcnemar-paired
  "Exact paired McNemar comparison between `cell-a-rows` and `cell-b-rows` joined on `:task-id`.
   Emits counted `:diagnose` entries for malformed, duplicate, or unpaired task IDs."
  [cell-a-rows cell-b-rows]
  (let [da (dedup-rows-with-diagnostics cell-a-rows)
        db (dedup-rows-with-diagnostics cell-b-rows)
        map-a (into {} (map (juxt :task-id identity) (:valid da)))
        map-b (into {} (map (juxt :task-id identity) (:valid db)))
        ids-a (set (keys map-a))
        ids-b (set (keys map-b))
        shared (sort (filter ids-b ids-a))
        unpaired-a (sort (remove ids-b ids-a))
        unpaired-b (sort (remove ids-a ids-b))
        unpaired-diags (concat
                        (map (fn [tid] {:effect :diagnose :reason :unpaired-task-id :side :a :task-id tid}) unpaired-a)
                        (map (fn [tid] {:effect :diagnose :reason :unpaired-task-id :side :b :task-id tid}) unpaired-b))
        diags (vec (concat (:diags da) (:diags db) unpaired-diags))]
    (if (empty? shared)
      {:ok? false
       :error :no-paired-tasks
       :n-paired 0
       :diagnostics (conj diags {:effect :diagnose :reason :no-paired-tasks})}
      (let [{:keys [both-pass a-only b-only both-fail]}
            (reduce (fn [acc tid]
                      (let [pa (true? (:passed? (get map-a tid)))
                            pb (true? (:passed? (get map-b tid)))]
                        (cond
                          (and pa pb) (update acc :both-pass inc)
                          (and pa (not pb)) (update acc :a-only inc)
                          (and (not pa) pb) (update acc :b-only inc)
                          :else (update acc :both-fail inc))))
                    {:both-pass 0 :a-only 0 :b-only 0 :both-fail 0}
                    shared)
            disc (+ a-only b-only)
            chi2-cc (if (pos? disc)
                      (let [d (max 0.0 (- (double (Math/abs (long (- a-only b-only)))) 1.0))]
                        (/ (* d d) (double disc)))
                      0.0)
            p-exact (exact-binomial-two-sided-p a-only b-only)]
        {:ok? true
         :n-paired (count shared)
         :both-pass both-pass
         :a-only a-only
         :b-only b-only
         :both-fail both-fail
         :chi2-cc chi2-cc
         :exact-p-two-sided p-exact
         :significant-05? (< p-exact 0.05)
         :diagnostics diags}))))

(defn- nearest-rank-percentile-long
  "Standard nearest-rank percentile: index = ceil(pct/100 * n) - 1, clamped to [0, n-1]."
  [sorted-vals pct]
  (let [n (count sorted-vals)]
    (if (zero? n)
      0
      (let [rank (int (Math/ceil (* (/ (double pct) 100.0) (double n))))
            idx (min (dec n) (max 0 (dec rank)))]
        (long (nth sorted-vals idx))))))

(defn summarize-cell
  "Summarizes a single `(model, harness)` cell of MultiPL-E benchmark rows.
   Fails closed with `:mixed-cell-keys` if rows span multiple `(model, harness)` pairs."
  [rows]
  (let [{:keys [valid diags]} (dedup-rows-with-diagnostics rows)
        n (count valid)
        cell-keys (set (map (juxt :model :harness) valid))]
    (cond
      (zero? n)
      {:ok? false
       :error :empty-cell
       :n 0
       :diagnostics (conj diags {:effect :diagnose :reason :empty-cell})}

      (> (count cell-keys) 1)
      {:ok? false
       :error :mixed-cell-keys
       :n n
       :cell-keys (vec (sort-by (fn [[m h]] [(str m) (name h)]) cell-keys))
       :diagnostics (conj diags {:effect :diagnose
                                 :reason :mixed-cell-keys
                                 :cell-count (count cell-keys)})}

      :else
      (let [first-r (first valid)
            passed (count (filter :passed? valid))
            ci (wilson-ci-95 passed n)
            durs (vec (sort (map #(long (or (:duration-ms %) 0)) valid)))
            p50 (nearest-rank-percentile-long durs 50)
            p95 (nearest-rank-percentile-long durs 95)
            tot-dur-ms (reduce + 0 durs)
            tot-tokens (reduce + 0 (map #(long (or (:total-tokens %) 0)) valid))
            tot-cache (reduce + 0 (map #(long (or (:cache-read-tokens %) 0)) valid))
            tot-turns (reduce + 0 (map #(long (or (:turns %) 0)) valid))
            tot-tools (reduce + 0 (map #(long (or (:tool-calls %) 0)) valid))
            fail-tax (reduce (fn [acc r]
                               (if (:passed? r)
                                 acc
                                 (let [cat (or (:failure-category r) :unknown)]
                                   (update acc cat (fnil inc 0)))))
                             {}
                             valid)]
        {:ok? true
         :schema schema-version
         :harness (:harness first-r)
         :model (:model first-r)
         :n n
         :passed passed
         :pass-rate (:rate ci)
         :wilson-95 ci
         :duration-p50-ms p50
         :duration-p95-ms p95
         :total-duration-ms tot-dur-ms
         :total-tokens tot-tokens
         :cache-read-tokens tot-cache
         :tokens-per-pass (when (pos? passed) (/ (double tot-tokens) (double passed)))
         :sec-per-pass (when (pos? passed) (/ (/ (double tot-dur-ms) 1000.0) (double passed)))
         :mean-turns (/ (double tot-turns) (double n))
         :mean-tool-calls (/ (double tot-tools) (double n))
         :failure-taxonomy fail-tax
         :diagnostics diags}))))

(defn summarize-matrix
  "Groups benchmark rows by `[model harness]`, computes per-cell summaries, and runs
   within-model pairwise exact McNemar comparisons with Holm-Bonferroni adjustment.
   Deduplicates each cell once so duplicate-row diagnostics are never double-counted."
  [rows]
  (let [all-rows (vec (or rows []))
        bad-rows (remove valid-bench-row? all-rows)
        bad-diags (mapv (fn [r] {:effect :diagnose :reason :malformed-bench-row :task-id (when (map? r) (:task-id r))}) bad-rows)
        good-rows (filter valid-bench-row? all-rows)
        grouped (group-by (juxt :model :harness) good-rows)
        sorted-keys (sort-by (fn [[m h]] [(str m) (name h)]) (keys grouped))
        deduped-by-key (into {} (map (fn [k] [k (dedup-rows-with-diagnostics (get grouped k))]) sorted-keys))
        cells (mapv (fn [k] (summarize-cell (get grouped k))) sorted-keys)
        by-model (group-by first sorted-keys)
        pairwise (vec
                  (mapcat
                   (fn [m]
                     (let [m-keys (vec (sort-by (comp name second) (get by-model m)))
                           raw-pairs (for [i (range (count m-keys))
                                           j (range (inc i) (count m-keys))
                                           :let [ka (nth m-keys i)
                                                 kb (nth m-keys j)
                                                 res (mcnemar-paired (:valid (get deduped-by-key ka))
                                                                     (:valid (get deduped-by-key kb)))]]
                                       (assoc res
                                              :model m
                                              :harness-a (second ka)
                                              :harness-b (second kb)))]
                       (holm-bonferroni-adjust raw-pairs)))
                   (sort (keys by-model))))
        all-diags (vec (concat bad-diags
                               (mapcat :diagnostics cells)
                               (mapcat :diagnostics pairwise)))]
    {:ok? (boolean (seq cells))
     :schema :bitecho.hive/harness-bench-matrix-v1
     :cells cells
     :pairwise-mcnemar pairwise
     :diagnostics all-diags}))

(defn- fmt-pct
  [x]
  (if (number? x)
    (str (/ (Math/round (* (double x) 1000.0)) 10.0) "%")
    "--"))

(defn- fmt-num1
  [x]
  (if (number? x)
    (str (/ (Math/round (* (double x) 10.0)) 10.0))
    "--"))

(defn- fmt-p
  [pv]
  (if (number? pv)
    (str (/ (Math/round (* (double pv) 10000.0)) 10000.0))
    "--"))

(defn format-markdown-report
  "Renders a deterministic Markdown report table from `summarize-matrix` output,
   including Holm-Bonferroni adjusted p-values and surfaced diagnostics."
  [matrix]
  (let [cell-lines
        (map (fn [c]
               (let [ci (:wilson-95 c)]
                 (str "| " (:model c)
                      " | `" (name (:harness c)) "`"
                      " | " (:passed c) "/" (:n c) " (" (fmt-pct (:pass-rate c)) ")"
                      " | [" (fmt-pct (:low ci)) ", " (fmt-pct (:high ci)) "]"
                      " | " (fmt-num1 (/ (double (:duration-p50-ms c)) 1000.0)) "s / "
                      (fmt-num1 (/ (double (:duration-p95-ms c)) 1000.0)) "s"
                      " | " (:total-tokens c)
                      " | " (fmt-num1 (:mean-turns c)) " / " (fmt-num1 (:mean-tool-calls c)) " |")))
             (:cells matrix))
        pair-lines
        (map (fn [p]
               (str "| " (:model p)
                    " | `" (name (:harness-a p)) "` vs `" (name (:harness-b p)) "`"
                    " | " (:n-paired p)
                    " | " (:a-only p) " / " (:b-only p)
                    " | " (fmt-num1 (:chi2-cc p))
                    " | " (fmt-p (:exact-p-two-sided p))
                    " | " (fmt-p (:holm-p-adj p))
                    " | " (if (:significant-holm-05? p) "YES" "no") " |"))
             (:pairwise-mcnemar matrix))
        diags (vec (or (:diagnostics matrix) []))
        diag-counts (frequencies (map :reason diags))
        diag-lines (if (empty? diags)
                     ["- None (`0` diagnostics)."]
                     (map (fn [[reason cnt]]
                            (str "- `" (name reason) "`: " cnt))
                          (sort-by (comp name key) diag-counts)))]
    (str/join
     "\n"
     (concat
      ["## MultiPL-E Clojure Harness x Gemini Matrix"
       ""
       "| Model | Harness | Pass@1 | Wilson 95% CI | Latency p50 / p95 | Total Tokens | Mean Turns / Tools |"
       "| --- | --- | --- | --- | --- | --- | --- |"]
      cell-lines
      [""
       "## Paired McNemar Significance (Within Model, Holm-Bonferroni Adjusted)"
       ""
       "| Model | Pair | N Paired | A-only / B-only | Chi2 (cc) | Exact p (2-sided) | Holm-Bonf p_adj | Sig (Holm < 0.05) |"
       "| --- | --- | --- | --- | --- | --- | --- | --- |"]
      pair-lines
      [""
       "## Diagnostics"
       ""]
      diag-lines))))
