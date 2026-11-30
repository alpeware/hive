(ns clj-datalog.phase-a1-test
  "Strict-TDD cross-platform (.cljc) tests for HIVE-BIP-002 Phase A1:
   1. 3-method `ILogStorage` protocol + `InMemoryLogStorage` + core-verified genesis-contiguous RFC 6962 `:basis`
   2. Query engine (`clj-datalog.query`): `:find` (rel/scalar/coll), `:in`, hash joins, closed predicates,
      aggregates (`count`/`min`/`max`/`avg`/`sum`), stratified `not`/`not-join`, `pull`, single-stream `as-of`/`since`
   3. Hard pure Sans-IO budgets (`:max-steps`, `:max-datoms-scanned`, `:max-intermediate-tuples`, `:max-result-rows`,
      shell-injected `:now-ms` `:timeout-ms` with `:elapsed-ms` derived from `:now-ms` deltas)
   4. Fail-closed partial-log closed-world guard (`not`, `count`, `sum`, `avg`, `min`, `max`)
   5. Generative `test.check` join oracle equivalence + model-based `:shell/datalog` stale-gen & fault-injection sequences."
  (:require [clj-datalog.index :as idx]
            [clj-datalog.query :as q]
            [clj-datalog.shell :as sh]
            [clj-datalog.storage :as storage]
            [clj-datalog.trace-loader :as loader]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn- build-sample-trace-db
  []
  (let [turns-ep1 [{:episode_id "ep-1" :merkle_root "m1" :turn_seq 1 :round 1
                    :stage "consent-round" :agent_id "axiom" :model_selector "gemini-argon"
                    :latency_ms 100.0 :simulation true :terminal_team_reward 1.0
                    :action_structured {:verb "consent"}}
                   {:episode_id "ep-1" :merkle_root "m1" :turn_seq 2 :round 1
                    :stage "consent-round" :agent_id "simon" :model_selector "claude-opus"
                    :latency_ms 200.0 :simulation true :terminal_team_reward 1.0
                    :action_structured {:verb "paramount-objection"}}
                   {:episode_id "ep-1" :merkle_root "m1" :turn_seq 3 :round 2
                    :stage "consent-round" :agent_id "simon" :model_selector "claude-opus"
                    :latency_ms 300.0 :simulation true :terminal_team_reward 1.0
                    :action_structured {:verb "consent"}}]
        turns-ep2 [{:episode_id "ep-2" :merkle_root "m2" :turn_seq 1 :round 1
                    :stage "consent-round" :agent_id "lumen" :model_selector "gemini-hydrogen"
                    :latency_ms 400.0 :simulation true :terminal_team_reward 0.25
                    :action_structured {:verb "paramount-objection"}}]
        db0 (idx/init-db {})
        r1 (loader/load-trace-records db0 "ep-1" "h1" turns-ep1)
        r2 (loader/load-trace-records (:db r1) "ep-2" "h2" turns-ep2)
        db (:db r2)]
    (assoc db :streams {"ep-1" {:seq-range [0 3] :head-cid "h1" :genesis-contiguous? true :merkle-root "m1" :missing-cids []}
                        "ep-2" {:seq-range [0 1] :head-cid "h2" :genesis-contiguous? true :merkle-root "m2" :missing-cids []}})))

(deftest storage-port-and-core-verified-basis-test
  (testing "HIVE-BIP-002 §1.3 & §3.3: core independently verifies genesis contiguity & RFC 6962 root vs signed pointer head"
    (let [e1 {:seq 1 :cid "c1" :payload {:a 1}}
          e2 {:seq 2 :cid "c2" :payload {:a 2}}
          root (storage/compute-rfc6962-root ["c1" "c2"])
          store (storage/make-in-memory-storage
                 {:blobs {"c1" {:bytes "b1"} "c2" {:bytes "b2"}}
                  :pointers {["hive/scenarios" "s1"] {:target-cid root :seq 2 :authority "auth1" :sig "sig1"}}
                  :streams {"s1" [e1 e2]}})
          ok-basis (storage/verify-stream-basis store "hive/scenarios" "s1" "s1" 1 2)
          ;; Tampered pointer root -> MUST fail closed with :basis-verification-failed
          bad-store (storage/make-in-memory-storage
                     {:pointers {["hive/scenarios" "s1"] {:target-cid "deadbeef" :seq 2 :authority "auth1" :sig "sig1"}}
                      :streams {"s1" [e1 e2]}})
          bad-basis (storage/verify-stream-basis bad-store "hive/scenarios" "s1" "s1" 1 2)
          ;; Suffix-only read (from-seq 2, skipping genesis seq 1) -> genesis-contiguous? MUST be false
          suffix-basis (storage/verify-stream-basis store "hive/scenarios" "s1" "s1" 2 2)]
      (is (true? (:ok? ok-basis)))
      (is (true? (:genesis-contiguous? ok-basis)))
      (is (= root (:merkle-root ok-basis)))
      (is (false? (:ok? bad-basis)))
      (is (= :basis-verification-failed (:error bad-basis)))
      (is (false? (:genesis-contiguous? suffix-basis))))))

(deftest query-engine-core-features-test
  (let [db (build-sample-trace-db)]
    (testing "Two-entity Turn -> Episode join, :find shapes, :in params, and closed built-in predicates"
      (let [res (q/q db {:find '[?ep-id ?round ?actor ?model]
                         :where '[[?t :entity/type :trace/turn]
                                  [?t :trace/stage :consent-round]
                                  [?t :trace/verb :paramount-objection]
                                  [?t :trace/round ?round]
                                  [?t :trace/actor ?actor]
                                  [?t :trace/model ?model]
                                  [?t :trace/episode-ref ?e]
                                  [?e :episode/id ?ep-id]]}
                     {:now-ms-fn (constantly 1000)})]
        (is (true? (:ok? res)))
        (is (= #{["ep-1" 1 :simon "claude-opus"]
                 ["ep-2" 1 :lumen "gemini-hydrogen"]}
               (set (:results res))))
        (is (true? (get-in res [:basis :complete-history?]))))

      ;; Scalar :find [?x .] + predicate filter + :in param
      (let [res (q/q db {:find '[?ep-id .]
                         :in '[$ ?min-r]
                         :where '[[?e :entity/type :trace/episode]
                                  [?e :episode/id ?ep-id]
                                  [?e :episode/team-reward ?r]
                                  [(>= ?r ?min-r)]]}
                     {:inputs [0.8] :now-ms-fn (constantly 1000)})]
        (is (true? (:ok? res)))
        (is (= "ep-1" (:results res))))

      ;; Collection :find [[?x ...]]
      (let [res (q/q db {:find '[[?actor ...]]
                         :where '[[?t :entity/type :trace/turn]
                                  [?t :trace/actor ?actor]]})]
        (is (true? (:ok? res)))
        (is (= #{:axiom :simon :lumen} (set (:results res)))))

      ;; Unsupported host predicate fails closed
      (let [res (q/q db {:find '[?e]
                         :where '[[?e :episode/id ?id]
                                  [(eval ?id)]]})]
        (is (false? (:ok? res)))
        (is (= :unsupported-query-predicate (:error res)))))

    (testing "Aggregates (count, min, max, avg, sum), stratified not, and pull API"
      (let [agg-res (q/q db {:find '[?model (count ?t) (min ?ms) (max ?ms) (sum ?ms) (avg ?ms)]
                             :where '[[?t :entity/type :trace/turn]
                                      [?t :trace/model ?model]
                                      [?t :trace/latency-ms ?ms]]})
            by-model (into {} (map (fn [[m & rest]] [m (vec rest)]) (:results agg-res)))]
        (is (true? (:ok? agg-res)))
        (is (= [2 200 300 500 250.0] (get by-model "claude-opus")))
        (is (= [1 100 100 100 100.0] (get by-model "gemini-argon"))))

      ;; Stratified not: episodes with NO paramount objections? (both have one -> empty; turns that are NOT :simon -> 2)
      (let [not-res (q/q db {:find '[?actor]
                             :where '[[?t :entity/type :trace/turn]
                                      [?t :trace/actor ?actor]
                                      (not [?t :trace/actor :simon])]})]
        (is (true? (:ok? not-res)))
        (is (= #{[:axiom] [:lumen]} (set (:results not-res)))))

      ;; Pull API
      (let [pulled (q/pull db [:trace/actor :trace/model :trace/latency-ms] [:bitecho/cid "h1:t2"])]
        (is (= {:trace/actor :simon :trace/model "claude-opus" :trace/latency-ms 200} pulled))))

    (testing "Single-stream as-of/since works; cross-stream as-of fails closed"
      (let [single-db (assoc db :streams {"ep-1" {:seq-range [0 3] :head-cid "h1" :genesis-contiguous? true :merkle-root "m1" :missing-cids []}})
            as-of-db (q/as-of single-db "ep-1" [:stream 1 1 "ep-1"])
            res-as-of (q/q as-of-db {:find '[?actor] :where '[[?t :trace/actor ?actor]]})
            cross-err (q/as-of db "ep-1" [:stream 1 1 "ep-1"])]
        (is (true? (:ok? res-as-of)))
        (is (= #{[:axiom]} (set (:results res-as-of))))
        (is (false? (:ok? cross-err)))
        (is (= :cross-stream-as-of-requires-single-stream (:error cross-err)))))))

(deftest partial-log-closed-world-and-hard-budgets-test
  (let [partial-db (assoc (build-sample-trace-db)
                          :streams {"ep-1" {:seq-range [2 3] :head-cid "h1" :genesis-contiguous? false :merkle-root "m1" :missing-cids []}})]
    (testing "HIVE-BIP-002 §3.3: partial log rejects not, count, sum, avg, min, max unless :allow-partial? true"
      (doseq [query [{:find '[?a] :where '[[?t :trace/actor ?a] (not [?t :trace/actor :simon])]}
                     {:find '[(count ?t)] :where '[[?t :entity/type :trace/turn]]}
                     {:find '[(min ?ms)] :where '[[?t :trace/latency-ms ?ms]]}
                     {:find '[(max ?ms)] :where '[[?t :trace/latency-ms ?ms]]}
                     {:find '[(sum ?ms)] :where '[[?t :trace/latency-ms ?ms]]}
                     {:find '[(avg ?ms)] :where '[[?t :trace/latency-ms ?ms]]}]]
        (let [r (q/q partial-db query)]
          (is (false? (:ok? r)) (str "Expected fail-closed for " query))
          (is (= :incomplete-log-for-closed-world-query (:error r)))))
      ;; Explicit :allow-partial? true succeeds and stamps :partial-result? true
      (let [r (q/q partial-db {:find '[(min ?ms)] :where '[[?t :trace/latency-ms ?ms]]} {:allow-partial? true})]
        (is (true? (:ok? r)))
        (is (true? (:partial-result? r)))))

    (testing "HIVE-BIP-002 §3.2: hard budgets (:max-steps, :max-datoms-scanned, shell-injected :now-ms :timeout-ms)"
      (let [db (build-sample-trace-db)
            r-steps (q/q db {:find '[?t] :where '[[?t :entity/type :trace/turn]]} {:max-steps 1})
            r-scan (q/q db {:find '[?t] :where '[[?t :entity/type :trace/turn]]} {:max-datoms-scanned 1})
            tick (atom 0)
            r-time (q/q db {:find '[?t ?e]
                            :where '[[?t :entity/type :trace/turn]
                                     [?t :trace/episode-ref ?e]]}
                        {:timeout-ms 50
                         :now-ms-fn (fn [] (swap! tick + 100))})]
        (is (= :query-budget-exceeded (:error r-steps)))
        (is (= :query-budget-exceeded (:error r-scan)))
        (is (= :query-budget-exceeded (:error r-time)))
        (is (>= (long (or (:elapsed-ms r-time) 0)) 50))))))

(deftest prop-join-oracle-equivalence-test
  (testing "Generative: hash-join planner matches naive nested-loop oracle across random entity graphs"
    (let [res (tc/quick-check
               30
               (prop/for-all [rows (gen/vector
                                    (gen/tuple (gen/choose 1 12)
                                               (gen/elements [:red :green :blue])
                                               (gen/choose 1 5))
                                    1 20)]
                             (let [db (reduce (fn [d [id color score]]
                                                (:db (idx/transact-map d [:bitecho/cid (str "n" id)]
                                                                       {:node/color color :node/score score}
                                                                       [:stream 1 id "s"])))
                                              (idx/init-db {})
                                              rows)
                                   q-res (q/q db {:find '[?e ?score]
                                                  :where '[[?e :node/color :red]
                                                           [?e :node/score ?score]
                                                           [(>= ?score 3)]]})
                                   ;; Naive oracle over EAVT
                                   final-by-e (reduce (fn [m [id color score]]
                                                        (assoc m [:bitecho/cid (str "n" id)] {:color color :score score}))
                                                      {}
                                                      rows)
                                   expected (set (for [[e {:keys [color score]}] final-by-e
                                                       :when (and (= color :red) (>= score 3))]
                                                   [e score]))]
                               (and (true? (:ok? q-res))
                                    (= expected (set (:results q-res)))))))]
      (is (:pass? res) (pr-str res)))))

(deftest prop-shell-lifecycle-stale-gen-and-faults-test
  (testing "HIVE-BIP-002 §2.2 & AGENTS.md Rules 1/4/5: single-authority generation-tagged :shell/datalog reducer"
    (let [res (tc/quick-check
               40
               (prop/for-all [cmds (gen/vector
                                    (gen/one-of
                                     [(gen/return {:event/type :mount :stream-id "s1"})
                                      (gen/return {:event/type :reset})
                                      (gen/fmap (fn [g] {:event/type :range-loaded
                                                         :generation g
                                                         :stream-id "s1"
                                                         :entries [{:e [:bitecho/cid "x"] :attrs {:k 1} :tx [:stream 1 1 "s1"]}]})
                                                (gen/choose 0 5))
                                      (gen/fmap (fn [g] {:event/type :adapter-error
                                                         :generation g
                                                         :error :io-timeout})
                                                (gen/choose 0 5))])
                                    1 30)]
                             (let [{:keys [state stale-diags]}
                                   (reduce (fn [{:keys [state stale-diags]} ev]
                                             (let [cur-gen (:generation state)
                                                   [st' effs] (sh/transition state ev)
                                                   stale? (and (contains? ev :generation)
                                                               (< (:generation ev) cur-gen))
                                                   has-stale-diag? (some #(= :stale-generation-callback (get-in % [1 :reason])) effs)]
                                               {:state st'
                                                :stale-diags (if stale? (and stale-diags has-stale-diag?) stale-diags)}))
                                           {:state (sh/init-shell-state {}) :stale-diags true}
                                           cmds)]
                               (and stale-diags
                                    (>= (:generation state) 1)
                                    (contains? (:diagnostics state) :dropped)))))]
      (is (:pass? res) (pr-str res))))

  (testing "Axiom M1/M3/L3/L4/L8 regressions: unverified shell basis fails closed, :max-index-bytes-est enforced, non-numeric sum/avg & unknown query clauses rejected"
    (let [sh0 (sh/init-shell-state {:schema {:k {:db/cardinality :db.cardinality/many}}})
          [sh1 _] (sh/transition sh0 {:event/type :range-loaded
                                      :generation 1
                                      :stream-id "s1"
                                      :entries [{:e [:bitecho/cid "x"] :attrs {:k "not-a-num"} :tx [:stream 1 1 "s1"]}]})
          unverified-agg (q/q (:db sh1) {:find '[(count ?e)] :where '[[?e :k ?v]]})
          non-num-sum (q/q (:db sh1) {:find '[(sum ?v)] :where '[[?e :k ?v]]} {:allow-partial? true})
          [sh-reset _] (sh/transition sh1 {:event/type :reset})
          tiny-db (idx/init-db {:max-datoms 1000 :max-index-bytes-est 100})
          cap-res (idx/assert-datom tiny-db [:bitecho/cid "e1"] :a "value" [:stream 1 1 "s1"])]
      (is (false? (:ok? unverified-agg)))
      (is (= :incomplete-log-for-closed-world-query (:error unverified-agg)))
      (is (= :non-numeric-aggregate-value (:error non-num-sum)))
      (is (= {:k {:db/cardinality :db.cardinality/many}} (:schema (:db sh-reset))))
      (is (= :db-capacity-exceeded (:error cap-res)))
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                            #"Unknown query clause"
                            (q/parse-query [:find '?e :wher ['?e :k '?v]])))))

  (testing "Axiom L5 & L6 regressions: not-join scopes to explicit join-vars; unbound [?e ?a ?v] fails closed without :allow-full-scan? true"
    (let [db (build-sample-trace-db)
          ;; ?t is bound to a :simon turn on ep-1, while not-join [?e] checks whether ?e has ANY :lumen turn!
          ;; With plain not, ?t would remain bound to :simon and fail to match :lumen; with real not-join [?e], ?t is fresh inside!
          nj-res (q/q db {:find '[?ep-id]
                          :where '[[?t :entity/type :trace/turn]
                                   [?t :trace/episode-ref ?e]
                                   [?e :episode/id ?ep-id]
                                   (not-join [?e]
                                             [?t :trace/episode-ref ?e]
                                             [?t :trace/actor :lumen])]})
          unbound-err (q/q db {:find '[?e ?a ?v] :where '[[?e ?a ?v]]})
          unbound-ok (q/q db {:find '[?e ?a ?v] :where '[[?e ?a ?v]]} {:allow-full-scan? true})]
      (is (true? (:ok? nj-res)))
      (is (= [["ep-1"]] (:results nj-res))
          "not-join [?e] MUST scope subquery to join-vars only (keeping ep-1, excluding ep-2)")
      (is (false? (:ok? unbound-err)))
      (is (= :unbound-full-scan-rejected (:error unbound-err)))
      (is (true? (:ok? unbound-ok))))

    (testing "Axiom L5 (seq 827) regression: parse-query validates not / not-join arity and var-vector"
      (doseq [bad-clause ['(not-join)
                          '(not-join [])
                          '(not-join [?e])
                          '(not-join [123] [?e :a ?v])
                          '(not-join ?e [?e :a ?v])]]
        (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                              #"Invalid \(not-join"
                              (q/parse-query {:find '[?e] :where ['[?e :a ?v] bad-clause]}))
            (str "Expected parse-query to reject malformed not-join: " bad-clause)))
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                            #"Invalid \(not"
                            (q/parse-query {:find '[?e] :where ['[?e :a ?v] '(not)]}))))))
