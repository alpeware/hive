(ns bitecho.hive.twin-adversarial-review-test
  "Strict-TDD generative & model-based tests (AGENTS.md Rules 1, 2, 4, 5, 6) for
   Phase 2b: Anti-Bloat Adversarial Twin Review-Revise Fixed-Point Loop."
  (:require [bitecho.hive.twin-adversarial-review :as adv]
            [bitecho.hive.twin-adversarial-shell :as adv-shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.intelligence.port :as intel-port]))

(def ^:private gen-severity
  (gen/elements [:critical :high :medium :low]))

(def ^:private gen-finding
  (gen/let [id (gen/fmap #(str "F-" %) (gen/choose 1 99))
            sev gen-severity
            loc (gen/elements ["src/core.cljc:42"
                               "src/shell.cljs:120"
                               "src/infra.clj:210"
                               "scripts/deploy.sh:51"])
            desc (gen/elements ["stale gen wipe" "unbounded map" "missing flag" "minor style"])]
    {:id id :severity sev :location loc :summary desc}))

(def ^:private gen-review-cmd
  (gen/one-of
   [(gen/let [rev (gen/elements [:security-reviewer :spec-parity-reviewer])
              gen-delta (gen/elements [0 0 0 -1 -2])
              findings (gen/vector gen-finding 0 4)]
      {:cmd :submit-review :reviewer-id rev :gen-delta gen-delta :findings findings})
    (gen/let [gen-delta (gen/elements [0 0 -1])
              fmt? gen/boolean
              lint? gen/boolean
              tests? gen/boolean
              net-lines (gen/elements [20 80 180 350])
              cid (gen/fmap #(str "patch-" %) (gen/choose 1 999))]
      {:cmd :submit-revision
       :gen-delta gen-delta
       :patch-cid cid
       :diff-stats {:net-lines net-lines :files-added 0}
       :ci-gates {:format-ok? fmt? :lint-ok? lint? :tests-ok? tests?}})]))

(defspec ^{:doc "Rule 1 + Rule 4 + Rule 5: Model-based command-sequence invariants for Phase 2b anti-bloat review loop."}
  prop-adversarial-review-model-based-lifecycle
  60
  (prop/for-all [max-rounds (gen/choose 1 4)
                 cmds (gen/vector gen-review-cmd 1 25)]
                (let [st0 (adv/init-review-loop {:patch-cid "patch-0"
                                                 :base-repo-hash "643d2497d2610ad9baef0ca485306d37db98e2f5"
                                                 :proposal-cid "7a3717eb85798a5a77c9c1df5e553bf713261406701bc912b8d555822584b09d"
                                                 :max-rounds max-rounds
                                                 :max-revision-net-lines 250
                                                 :severity-floor :medium})]
                  (loop [st st0
                         rem cmds]
                    (if (empty? rem)
                      (and (true? (:advisory-only? st))
                           (<= (:round st) max-rounds)
                           (>= (:generation st) 1)
                           (if (= :fixed-point-pass (:phase st))
                             (let [last-round (last (:history st))]
                               (and (some? last-round)
                                    (zero? (adv/blocking-findings-count (:findings last-round) (:severity-floor st)))))
                             true)
                           (if (= :residual-fail-closed (:phase st))
                             (let [last-round (last (:history st))]
                               (and (some? last-round)
                                    (pos? (adv/blocking-findings-count (:findings last-round) (:severity-floor st)))))
                             true))
                      (let [{:keys [cmd reviewer-id gen-delta findings patch-cid ci-gates diff-stats]} (first rem)
                            ev-gen (+ (:generation st) gen-delta)
                            ev (case cmd
                                 :submit-review {:type :submit-review
                                                 :generation ev-gen
                                                 :reviewer-id reviewer-id
                                                 :findings findings}
                                 :submit-revision {:type :submit-revision
                                                   :generation ev-gen
                                                   :patch-cid patch-cid
                                                   :diff-stats diff-stats
                                                   :ci-gates ci-gates})
                            [st' effs] (adv/transition st ev)
                            stale? (< ev-gen (:generation st))
                            ci-ok? (and (:format-ok? ci-gates) (:lint-ok? ci-gates) (:tests-ok? ci-gates))
                            ci-fail? (and (= cmd :submit-revision) (= :revising (:phase st)) (not stale?) (not ci-ok?))
                            diff-over? (and (= cmd :submit-revision) (= :revising (:phase st)) (not stale?) ci-ok?
                                            (> (long (:net-lines diff-stats 0)) 250))
                            gen-monotonic? (>= (:generation st') (:generation st))
                            stale-ok? (if stale?
                                        (and (= (:phase st) (:phase st'))
                                             (= (:round st) (:round st'))
                                             (> (get-in st' [:diagnostics :stale-callbacks])
                                                (get-in st [:diagnostics :stale-callbacks]))
                                             (some #(= :diagnose (first %)) effs))
                                        true)
                            ci-fail-ok? (if ci-fail?
                                          (and (= :revising (:phase st'))
                                               (> (get-in st' [:diagnostics :ci-gate-rejections])
                                                  (get-in st [:diagnostics :ci-gate-rejections]))
                                               (some #(= :revision-ci-gate-failed (:reason (second %))) effs))
                                          true)
                            diff-fail-ok? (if diff-over?
                                            (and (= :revising (:phase st'))
                                                 (> (get-in st' [:diagnostics :diff-budget-rejections])
                                                    (get-in st [:diagnostics :diff-budget-rejections]))
                                                 (some #(= :revision-diff-budget-exceeded (:reason (second %))) effs))
                                            true)]
                        (if (and gen-monotonic? stale-ok? ci-fail-ok? diff-fail-ok? (true? (:advisory-only? st')))
                          (recur st' (rest rem))
                          false)))))))

(defspec ^{:doc "Pure parser extracts structured severities accurately and deterministically."}
  prop-parse-adversarial-review-counts
  40
  (prop/for-all [findings (gen/vector gen-finding 1 8)]
                (let [text (str "**Verdict:** REVISE\n\n"
                                (str/join "\n"
                                          (map (fn [{:keys [id severity location summary]}]
                                                 (str "- **ID:** `" id "` | **Severity:** `"
                                                      (str/upper-case (name severity))
                                                      "` | **Location:** `" location "` | " summary))
                                               findings)))
                      parsed (adv/parse-adversarial-review text)
                      expected (frequencies (map :severity findings))]
                  (and (= (count findings) (count (:findings parsed)))
                       (= (get expected :critical 0) (get-in parsed [:counts :critical]))
                       (= (get expected :high 0) (get-in parsed [:counts :high]))
                       (= (get expected :medium 0) (get-in parsed [:counts :medium]))
                       (= (get expected :low 0) (get-in parsed [:counts :low]))))))

(deftest test-anti-bloat-prompts-cids-and-axiom-n1-n2
  (testing "Anti-bloat prompts are CID-addressed, drop hardcoded Browser, freeze Round 2+ scope, and ban chasing LOWs"
    (let [cids (adv/prompt-template-cids)
          sec-r1 (adv/build-reviewer-prompt :security-reviewer {:spec-text "SPEC" :patch-text "diff" :round 1})
          par-r1 (adv/build-reviewer-prompt :spec-parity-reviewer {:spec-text "SPEC" :patch-text "diff" :round 1})
          par-r2 (adv/build-reviewer-prompt :spec-parity-reviewer {:spec-text "SPEC" :delta-patch-text "delta" :round 2})
          rev-p (adv/build-revision-prompt {:round 1 :blocking-findings [{:id "A-1" :severity :high :location "x:1" :summary "bug"}]})]
      (is (= 64 (count (:author cids))))
      (is (= 64 (count (:revision cids))))
      (is (= 64 (count (:security-reviewer cids))))
      (is (= 64 (count (:spec-parity-reviewer cids))))
      (is (not= sec-r1 par-r1))
      (is (not (str/includes? par-r1 "and Browser")))
      (is (str/includes? par-r2 "SCOPE FREEZE"))
      (is (str/includes? par-r2 "BLOAT-1"))
      (is (str/includes? rev-p "ignore LOWs"))))

  (testing "Axiom N1: unparseable reviewer text with 0 parsed findings and no FIXED-POINT PASS fails closed"
    (let [parsed (adv/parse-adversarial-review "Looks fine maybe? No formal verdict here.")]
      (is (true? (:unparseable? parsed)))
      (is (= 1 (get-in parsed [:counts :high]))))
    (let [ok-parsed (adv/parse-adversarial-review "**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)")]
      (is (false? (:unparseable? ok-parsed)))
      (is (zero? (adv/blocking-findings-count (:findings ok-parsed) :medium)))))

  (testing "Axiom N2: unknown :severity on structured finding is treated as blocking rather than silently dropped"
    (is (true? (adv/severity-blocks? :unknown-sev :medium)))
    (is (= 1 (adv/blocking-findings-count [{:id "X-1" :severity :weird :location "a:1" :summary "bad"}] :medium)))))

(deftest test-early-divergence-fail-closed-on-non-decreasing-blockers
  (testing "Round 2 failing to reduce blocking findings while growing diff fails closed early (:non-converging-bloat)"
    (let [st0 (adv/init-review-loop {:patch-cid "p1" :max-rounds 3 :severity-floor :medium})
          [st1 _] (adv/transition st0 {:type :submit-review :generation 1 :reviewer-id :security-reviewer
                                       :findings [{:id "A-1" :severity :high :location "a:1" :summary "bug"}]})
          [st2 _] (adv/transition st1 {:type :submit-review :generation 1 :reviewer-id :spec-parity-reviewer :findings []})
          [st3 _] (adv/transition st2 {:type :submit-revision :generation 2 :patch-cid "p2"
                                       :diff-stats {:net-lines 120 :files-added 0}
                                       :ci-gates {:format-ok? true :lint-ok? true :tests-ok? true}})
          [st4 _] (adv/transition st3 {:type :submit-review :generation 3 :reviewer-id :security-reviewer
                                       :findings [{:id "A-1" :severity :high :location "a:1" :summary "still bug"}
                                                  {:id "A-2" :severity :high :location "a:2" :summary "new bug"}]})
          [st5 effs] (adv/transition st4 {:type :submit-review :generation 3 :reviewer-id :spec-parity-reviewer :findings []})]
      (is (= :residual-fail-closed (:phase st5)))
      (is (= 2 (:round st5)))
      (is (some #(= :non-converging-bloat (:reason (second %))) effs)))))

(defn- make-scripted-port [responses-atom]
  (reify intel-port/IIntelligencePort
    (start-session! [this _] this)
    (generate! [_ _req]
      (let [resp (first @responses-atom)]
        (swap! responses-atom rest)
        {:text (or resp "**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)") :model "mock" :model-ms 1.0}))
    (stop-session! [_] nil)))

(deftest test-shell-convergence-and-fail-closed-residual
  (testing "Shell logs full prompts + CIDs and converges to :fixed-point-pass in 2 rounds"
    (let [sec-q (atom ["- **ID:** `A-1` | **Severity:** `CRITICAL` | **Location:** `a.clj:1` | bug"
                       "**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)"])
          par-q (atom ["- **ID:** `B-1` | **Severity:** `LOW` | **Location:** `b.clj:2` | minor"
                       "**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)"])
          res (adv-shell/run-adversarial-review-loop!
               {:spec-text "BIP-032 spec"
                :initial-patch-text "diff-v1"
                :initial-patch-cid "cid-v1"
                :base-repo-hash "643d249"
                :proposal-cid "7a3717eb"
                :max-rounds 3
                :reviewer-ports {:security-reviewer (make-scripted-port sec-q)
                                 :spec-parity-reviewer (make-scripted-port par-q)}
                :revise-fn (fn [{:keys [round]}]
                             {:patch-text (str "diff-v" (inc round))
                              :delta-patch-text (str "delta-v" (inc round))
                              :patch-cid (str "cid-v" (inc round))
                              :diff-stats {:net-lines 45 :files-added 0}
                              :ci-gates {:format-ok? true :lint-ok? true :tests-ok? true}})})]
      (is (= :fixed-point-pass (:phase (:final-state res))))
      (is (= 2 (:round (:final-state res))))
      (is (true? (:advisory-only? (:final-state res))))
      (is (= 64 (count (:audit-receipt-cid res))))
      (is (pos? (count (:prompt-trace res))))
      (is (every? #(and (= 64 (count (:prompt-cid %))) (string? (:prompt %))) (:prompt-trace res)))
      (is (str/includes? (:audit-markdown res) "FIXED-POINT PASS"))))

  (testing "Shell exits fail-closed (:residual-fail-closed) when blocking findings persist at max-rounds"
    (let [sec-q (atom ["- **ID:** `A-1` | **Severity:** `HIGH` | **Location:** `a.clj:1` | still open"
                       "- **ID:** `A-1` | **Severity:** `HIGH` | **Location:** `a.clj:1` | still open"])
          par-q (atom ["**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)"
                       "**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)"])
          res (adv-shell/run-adversarial-review-loop!
               {:spec-text "BIP-032 spec"
                :initial-patch-text "diff-v1"
                :initial-patch-cid "cid-v1"
                :base-repo-hash "643d249"
                :proposal-cid "7a3717eb"
                :max-rounds 2
                :reviewer-ports {:security-reviewer (make-scripted-port sec-q)
                                 :spec-parity-reviewer (make-scripted-port par-q)}
                :revise-fn (fn [{:keys [round]}]
                             {:patch-text (str "diff-v" (inc round))
                              :delta-patch-text (str "delta-v" (inc round))
                              :patch-cid (str "cid-v" (inc round))
                              :diff-stats {:net-lines 30 :files-added 0}
                              :ci-gates {:format-ok? true :lint-ok? true :tests-ok? true}})})]
      (is (= :residual-fail-closed (:phase (:final-state res))))
      (is (= 2 (:round (:final-state res))))
      (is (str/includes? (:audit-markdown res) "RESIDUAL (FAIL-CLOSED AT MAX-ROUNDS)")))))

(deftest test-adversarial-shell-cli-flag-inventory
  (testing "Rule 6: every flag in cli-flag-inventory appears in help-text and unknown flags fail loudly"
    (let [help (adv-shell/help-text)]
      (doseq [flag adv-shell/cli-flag-inventory]
        (is (str/includes? help flag) (str "Missing flag in help-text: " flag))))
    (let [parsed (adv-shell/parse-cli-args ["--spec-file" "/tmp/s.md"
                                            "--patch-file" "/tmp/p.patch"
                                            "--max-rounds" "3"
                                            "--severity-floor" "medium"
                                            "--out-dir" "/tmp/out"])]
      (is (= "/tmp/s.md" (:spec-file parsed)))
      (is (= 3 (:max-rounds parsed)))
      (is (= :medium (:severity-floor parsed))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown flag"
                          (adv-shell/parse-cli-args ["--bogus-flag"])))))
