(ns bitecho.hive.harness-bench-test
  (:require [bitecho.hive.harness-bench :as hb]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private gen-harness
  (gen/elements [:agy :pilot-pi :pilot-opencode :pilot-hermes-agent]))

(def ^:private gen-model
  (gen/elements ["gemini-3.5-flash-lite" "gemini-4-carbon"]))

(def ^:private gen-failure-cat
  (gen/elements [:syntax :timeout :logic :harness-error]))

(defn- make-row
  [task-id harness model passed? dur-ms turns tools tokens fail-cat]
  {:task-id task-id
   :harness harness
   :model model
   :passed? passed?
   :duration-ms dur-ms
   :turns turns
   :tool-calls tools
   :input-tokens tokens
   :output-tokens 100
   :reasoning-tokens 50
   :cache-read-tokens 0
   :total-tokens (+ tokens 150)
   :failure-category (when-not passed? fail-cat)})

(deftest prop-wilson-ci-95-bounds-invariants-test
  (testing "Wilson 95% CI obeys 0 <= low <= rate <= high <= 1 and fails closed for n <= 0 or k > n"
    (let [res (tc/quick-check
               100
               (prop/for-all [n (gen/choose 1 500)
                              frac (gen/choose 0 100)]
                             (let [k (min n (quot (* n frac) 100))
                                   ci (hb/wilson-ci-95 k n)]
                               (and (some? ci)
                                    (<= 0.0 (:low ci) (:rate ci) (:high ci) 1.0)
                                    (< (Math/abs (- (:rate ci) (/ (double k) (double n)))) 1e-9)))))]
      (is (:pass? res) (pr-str res)))
    (is (nil? (hb/wilson-ci-95 0 0)))
    (is (nil? (hb/wilson-ci-95 -1 10)))
    (is (nil? (hb/wilson-ci-95 11 10)))))

(deftest prop-mcnemar-paired-symmetry-and-bounds-test
  (testing "McNemar exact binomial two-sided p-value is symmetric in (A,B), in [0,1], and conserves paired counts"
    (let [res (tc/quick-check
               80
               (prop/for-all [n (gen/choose 1 60)
                              outcomes-a (gen/vector gen/boolean 60)
                              outcomes-b (gen/vector gen/boolean 60)]
                             (let [rows-a (mapv (fn [i] (make-row (str "t-" i) :agy "gemini-4-carbon" (nth outcomes-a i) 1000 1 1 500 :logic)) (range n))
                                   rows-b (mapv (fn [i] (make-row (str "t-" i) :pilot-pi "gemini-4-carbon" (nth outcomes-b i) 1000 1 1 500 :logic)) (range n))
                                   ab (hb/mcnemar-paired rows-a rows-b)
                                   ba (hb/mcnemar-paired rows-b rows-a)]
                               (and (true? (:ok? ab))
                                    (= n (:n-paired ab))
                                    (= n (+ (:both-pass ab) (:a-only ab) (:b-only ab) (:both-fail ab)))
                                    (= (:a-only ab) (:b-only ba))
                                    (= (:b-only ab) (:a-only ba))
                                    (<= 0.0 (:exact-p-two-sided ab) 1.0)
                                    (< (Math/abs (- (:exact-p-two-sided ab) (:exact-p-two-sided ba))) 1e-12)
                                    (= (:significant-05? ab) (< (:exact-p-two-sided ab) 0.05))
                                    (empty? (:diagnostics ab))))))]
      (is (:pass? res) (pr-str res)))))

(deftest golden-stats-and-holm-bonferroni-test
  (testing "Golden exact values for Wilson 95% CI, exact binomial McNemar, and Holm-Bonferroni step-down"
    (let [ci-5 (hb/wilson-ci-95 5 5)
          ci-40 (hb/wilson-ci-95 40 50)]
      (is (< (Math/abs (- 1.0 (:rate ci-5))) 1e-9))
      (is (< (Math/abs (- 0.5655 (:low ci-5))) 0.002))
      (is (< (Math/abs (- 0.6696 (:low ci-40))) 0.002))
      (is (< (Math/abs (- 0.8876 (:high ci-40))) 0.002)))
    (let [p-10-0 (hb/exact-binomial-two-sided-p 10 0)]
      (is (< (Math/abs (- p-10-0 (/ 2.0 1024.0))) 1e-12)))
    (let [adj (hb/holm-bonferroni-adjust [{:id :p1 :exact-p-two-sided 0.04}
                                          {:id :p2 :exact-p-two-sided 0.01}
                                          {:id :p3 :exact-p-two-sided 0.03}])]
      ;; sorted: p2 (0.01 * 3 = 0.03), p3 (0.03 * 2 = 0.06), p1 (0.04 * 1 = 0.04 -> max(0.06, 0.04) = 0.06)
      (is (= [:p1 :p2 :p3] (mapv :id adj)))
      (is (< (Math/abs (- 0.03 (:holm-p-adj (nth adj 1)))) 1e-12))
      (is (true? (:significant-holm-05? (nth adj 1))))
      (is (< (Math/abs (- 0.06 (:holm-p-adj (nth adj 2)))) 1e-12))
      (is (false? (:significant-holm-05? (nth adj 2))))
      (is (< (Math/abs (- 0.06 (:holm-p-adj (nth adj 0)))) 1e-12))
      (is (false? (:significant-holm-05? (nth adj 0)))))))

(deftest prop-summarize-cell-and-matrix-invariants-test
  (testing "summarize-cell & summarize-matrix conserve counts, p50 <= p95, and emit counted :diagnose on malformed, mixed, or duplicate rows"
    (let [res (tc/quick-check
               50
               (prop/for-all [n (gen/choose 1 30)
                              pass-flags (gen/vector gen/boolean 30)
                              durs (gen/vector (gen/choose 100 120000) 30)
                              toks (gen/vector (gen/choose 100 50000) 30)
                              harness gen-harness
                              model gen-model
                              fail-cat gen-failure-cat]
                             (let [rows (mapv (fn [i]
                                                (make-row (str "task-" i) harness model
                                                          (nth pass-flags i) (nth durs i) 2 1 (nth toks i) fail-cat))
                                              (range n))
                                   cell (hb/summarize-cell rows)
                                   expected-passed (count (filter identity (take n pass-flags)))]
                               (and (true? (:ok? cell))
                                    (= n (:n cell))
                                    (= expected-passed (:passed cell))
                                    (<= (:duration-p50-ms cell) (:duration-p95-ms cell))
                                    (<= 0.0 (get-in cell [:wilson-95 :low]) (:pass-rate cell) (get-in cell [:wilson-95 :high]) 1.0)
                                    (= (- n expected-passed) (reduce + 0 (vals (:failure-taxonomy cell))))
                                    (empty? (:diagnostics cell))))))]
      (is (:pass? res) (pr-str res)))
    (testing "M2: strict schema rejects negative metrics/invalid failure-category and mixed cells fail closed"
      (let [r1 (make-row "dup-1" :agy "gemini-4-carbon" true 1000 1 1 500 nil)
            neg-dur (assoc r1 :task-id "neg-1" :duration-ms -5)
            bad-cat (assoc r1 :task-id "bad-cat" :passed? false :failure-category :bogus)
            res (hb/summarize-cell [r1 r1 neg-dur bad-cat])]
        (is (true? (:ok? res)))
        (is (= 1 (:n res)))
        (is (= 3 (count (:diagnostics res))))
        (is (= {:duplicate-task-id 1 :malformed-bench-row 2}
               (frequencies (map :reason (:diagnostics res))))))
      (let [m1 (make-row "t-1" :agy "gemini-4-carbon" true 1000 1 1 500 nil)
            m2 (make-row "t-2" :pilot-pi "gemini-4-carbon" true 1000 1 1 500 nil)
            mixed (hb/summarize-cell [m1 m2])]
        (is (false? (:ok? mixed)))
        (is (= :mixed-cell-keys (:error mixed)))
        (is (= :mixed-cell-keys (:reason (first (:diagnostics mixed)))))))
    (testing "M1 + L2: summarize-matrix deduplicates duplicate-row diagnostics once and surfaces Holm-Bonferroni + Diagnostics in Markdown"
      (let [dup (make-row "t-0" :pilot-opencode "gemini-4-carbon" true 24000 8 3 7000 nil)
            rows (concat
                  [dup]
                  (mapv #(make-row (str "t-" %) :pilot-opencode "gemini-4-carbon" true 24000 8 3 7000 nil) (range 5))
                  (mapv #(make-row (str "t-" %) :agy "gemini-4-carbon" (< % 4) 55000 26 26 21000 :timeout) (range 5))
                  (mapv #(make-row (str "t-" %) :pilot-pi "gemini-4-carbon" true 35000 15 10 8000 nil) (range 5)))
            mat (hb/summarize-matrix rows)
            md (hb/format-markdown-report mat)]
        (is (true? (:ok? mat)))
        (is (= 3 (count (:cells mat))))
        (is (= 3 (count (:pairwise-mcnemar mat))))
        (is (every? #(number? (:holm-p-adj %)) (:pairwise-mcnemar mat)))
        (is (= 1 (count (filter #(= :duplicate-task-id (:reason %)) (:diagnostics mat))))
            "duplicate-task-id diagnostic must be counted once per cell, not multiplied across pairs")
        (is (str/includes? md "Holm-Bonf"))
        (is (str/includes? md "## Diagnostics"))
        (is (str/includes? md "duplicate-task-id"))))))
