(ns bitecho.hive.twin-adversarial-review-test
  "Strict-TDD generative & model-based tests (AGENTS.md Rules 1, 2, 4, 5, 6) for
   Phase 2b: Adversarial Twin Review-Revise Fixed-Point Loop."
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
            loc (gen/elements ["src/bitecho/core/p2p.cljc:42"
                               "src/bitecho/node_main.cljs:5120"
                               "src/bitecho/shell/infra.clj:2150"
                               "scripts/infra_cluster.sh:451"])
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
              cid (gen/fmap #(str "patch-" %) (gen/choose 1 999))]
      {:cmd :submit-revision
       :gen-delta gen-delta
       :patch-cid cid
       :ci-gates {:format-ok? fmt? :lint-ok? lint? :tests-ok? tests?}})]))

(defspec ^{:doc "Rule 1 + Rule 4 + Rule 5: Model-based command-sequence invariants for Phase 2b adversarial twin review loop."}
  prop-adversarial-review-model-based-lifecycle
  60
  (prop/for-all [max-rounds (gen/choose 1 4)
                 cmds (gen/vector gen-review-cmd 1 25)]
                (let [st0 (adv/init-review-loop {:patch-cid "patch-0"
                                                 :base-repo-hash "643d2497d2610ad9baef0ca485306d37db98e2f5"
                                                 :proposal-cid "7a3717eb85798a5a77c9c1df5e553bf713261406701bc912b8d555822584b09d"
                                                 :max-rounds max-rounds
                                                 :severity-floor :medium})]
                  (loop [st st0
                         rem cmds]
                    (if (empty? rem)
                      (and (true? (:advisory-only? st))
                           (<= (:round st) max-rounds)
                           (>= (:generation st) 1)
               ;; If converged to fixed-point-pass, final history round MUST have 0 blocking findings
                           (if (= :fixed-point-pass (:phase st))
                             (let [last-round (last (:history st))]
                               (and (some? last-round)
                                    (zero? (adv/blocking-findings-count (:findings last-round) (:severity-floor st)))))
                             true)
               ;; If failed closed at max-rounds, round MUST equal max-rounds and blocking findings > 0
                           (if (= :residual-fail-closed (:phase st))
                             (let [last-round (last (:history st))]
                               (and (= (:round st) max-rounds)
                                    (pos? (adv/blocking-findings-count (:findings last-round) (:severity-floor st)))))
                             true))
                      (let [{:keys [cmd reviewer-id gen-delta findings patch-cid ci-gates]} (first rem)
                            ev-gen (+ (:generation st) gen-delta)
                            ev (case cmd
                                 :submit-review {:type :submit-review
                                                 :generation ev-gen
                                                 :reviewer-id reviewer-id
                                                 :findings findings}
                                 :submit-revision {:type :submit-revision
                                                   :generation ev-gen
                                                   :patch-cid patch-cid
                                                   :ci-gates ci-gates})
                            [st' effs] (adv/transition st ev)
                            stale? (< ev-gen (:generation st))
                            ci-fail? (and (= cmd :submit-revision)
                                          (= :revising (:phase st))
                                          (not stale?)
                                          (not (and (:format-ok? ci-gates)
                                                    (:lint-ok? ci-gates)
                                                    (:tests-ok? ci-gates))))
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
                                               (= (:round st) (:round st'))
                                               (> (get-in st' [:diagnostics :ci-gate-rejections])
                                                  (get-in st [:diagnostics :ci-gate-rejections]))
                                               (some #(= :revision-ci-gate-failed (:reason (second %))) effs))
                                          true)]
                        (if (and gen-monotonic? stale-ok? ci-fail-ok? (true? (:advisory-only? st')))
                          (recur st' (rest rem))
                          false)))))))

(defspec ^{:doc "Pure parser extracts structured severities accurately and deterministically."}
  prop-parse-adversarial-review-counts
  40
  (prop/for-all [findings (gen/vector gen-finding 0 8)]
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

(deftest test-reviewer-prompts-distinct-and-advisory
  (testing "Dedicated adversarial reviewer prompts are distinct from each other and enforce advisory boundary"
    (let [sec-p (adv/build-reviewer-prompt :security-reviewer {:spec-text "BIP-032" :patch-text "diff" :round 1})
          par-p (adv/build-reviewer-prompt :spec-parity-reviewer {:spec-text "BIP-032" :patch-text "diff" :round 1})]
      (is (not= sec-p par-p))
      (is (str/includes? sec-p "Rule 4"))
      (is (str/includes? par-p "Rule 6"))
      (is (str/includes? sec-p "zero rubber-stamping")))))

(defn- make-scripted-port [responses-atom]
  (reify intel-port/IIntelligencePort
    (start-session! [this _] this)
    (generate! [_ _req]
      (let [resp (first @responses-atom)]
        (swap! responses-atom rest)
        {:text (or resp "**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)") :model "mock" :model-ms 1.0}))
    (stop-session! [_] nil)))

(deftest test-shell-convergence-and-fail-closed-residual
  (testing "Shell converges to :fixed-point-pass in 2 rounds when blocking findings are closed"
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
                              :patch-cid (str "cid-v" (inc round))
                              :ci-gates {:format-ok? true :lint-ok? true :tests-ok? true}})})]
      (is (= :fixed-point-pass (:phase (:final-state res))))
      (is (= 2 (:round (:final-state res))))
      (is (true? (:advisory-only? (:final-state res))))
      (is (= 64 (count (:audit-receipt-cid res))))
      (is (str/includes? (:audit-markdown res) "FIXED-POINT PASS"))))

  (testing "Shell exits fail-closed (:residual-fail-closed) when blocking findings persist at max-rounds"
    (let [sec-q (atom ["- **ID:** `A-1` | **Severity:** `HIGH` | **Location:** `a.clj:1` | still open"
                       "- **ID:** `A-1` | **Severity:** `HIGH` | **Location:** `a.clj:1` | still open"])
          par-q (atom ["**Verdict:** PASS" "**Verdict:** PASS"])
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
                              :patch-cid (str "cid-v" (inc round))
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
