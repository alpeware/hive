(ns bitecho.hive.mealy-bip002-hive-test
  "Strict TDD (`clojure.test.check` + unit tests) for MEALY-BIP-002 Workstream 2 (`alpeware/hive`):
   - Gate 1 (Axiom L2): `make-streaming-agy-seat-port` enforces non-nil `:seat-id`, tracks `:turn-index`,
     propagates `:seat-id` on `stop-session!`.
   - Gate 2 (Axiom L3): Stage 1 `build-seat-turn-prompt` Turn 2+ delta mode omits persona/values/proposal.
   - Gate 3: Zero tool-suppression CI guard across all twin prompt builders.
   - Gate 4: Fail-closed Rule 5 errors & `denied_actions` (never fabricating `CONSENT-WITH-ADDENDUM`).
   - Gate 6: `twin_adversarial_shell` records `:tool-calls` and `:denied-actions` in `:prompt-trace`."
  (:require [bitecho.hive.bindings :as bindings]
            [bitecho.hive.twin-adversarial-review :as adv]
            [bitecho.hive.twin-adversarial-shell :as adv-shell]
            [bitecho.hive.twin-protocol :as proto]
            [bitecho.hive.twin-runner :as twin-runner]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.intelligence.port :as intel-port]
            [mealy.sandbox.bwrap :as bwrap]))

;; ---------------------------------------------------------------------------
;; Gate 3: Zero Tool-Suppression CI Guard
;; ---------------------------------------------------------------------------

(def ^:private forbidden-tool-ban-patterns
  [#"do not invoke any tools"
   #"do not invoke tools"
   #"or invoke tools"
   #"do not use native tool calls"])

(deftest gate3-zero-tool-suppression-ci-guard-test
  (testing "No Hive twin prompt builder suppresses native agy tool execution"
    (let [obs-base {:obs/phase :deliberate
                    :obs/round 1
                    :obs/proposal-text "Proposal text"
                    :obs/inbox [{:from :axiom :round 1 :stage :present :content "Looks good"}]}
          stage-prompts (for [stage [:present :questions :reactions :consent-round]
                              delta? [false true]]
                          (proto/build-seat-turn-prompt "Values" "Persona"
                                                        (assoc obs-base :obs/stage stage)
                                                        false
                                                        {:delta? delta?}))
          amend-prompt (proto/build-amendment-prompt "Values" "Proposer" "Prev" [])
          adv-rev-prompts (for [rev [:security-reviewer :spec-parity-reviewer]
                                rnd [1 2]]
                            (adv/build-reviewer-prompt rev {:spec-text "Spec"
                                                            :patch-text "Patch"
                                                            :delta-patch-text "Delta"
                                                            :round rnd
                                                            :prior-findings []}))
          adv-fix-prompt (adv/build-revision-prompt {:round 2 :blocking-findings []})
          all-prompts (concat stage-prompts [amend-prompt adv-fix-prompt] adv-rev-prompts)]
      (doseq [p all-prompts
              pat forbidden-tool-ban-patterns]
        (is (nil? (re-find pat (str/lower-case (str p))))
            (str "Found forbidden tool-suppression pattern " pat " in prompt"))))))

;; ---------------------------------------------------------------------------
;; Gate 2 (Axiom L3): Stage 1 Turn 2+ Delta Prompt Property
;; ---------------------------------------------------------------------------

(defspec ^{:doc "Gate 2 (L3): build-seat-turn-prompt with :delta? true omits values/persona/proposal and sends only new peer turns + stage task."}
  prop-gate2-stage1-delta-prompt
  30
  (prop/for-all [stage (gen/elements [:questions :reactions :consent-round])
                 peer-msg (gen/not-empty gen/string-alphanumeric)]
                (let [vals-marker "UNIQUE-SHARED-VALUES-HEADER"
                      persona-marker "UNIQUE-PERSONA-HEADER"
                      prop-marker "UNIQUE-PROPOSAL-BODY"
                      obs {:obs/phase :deliberate
                           :obs/round 1
                           :obs/stage stage
                           :obs/proposal-text prop-marker
                           :obs/inbox [{:from :nexus :round 1 :stage :present :content peer-msg}]}
                      full-p (proto/build-seat-turn-prompt vals-marker persona-marker obs false {:delta? false})
                      delta-p (proto/build-seat-turn-prompt vals-marker persona-marker obs false {:delta? true})]
                  (and (str/includes? full-p vals-marker)
                       (str/includes? full-p persona-marker)
                       (str/includes? full-p prop-marker)
                       (not (str/includes? delta-p vals-marker))
                       (not (str/includes? delta-p persona-marker))
                       (not (str/includes? delta-p prop-marker))
                       (str/includes? delta-p peer-msg)))))

;; ---------------------------------------------------------------------------
;; Gate 1 (Axiom L2): Streaming Seat Port :seat-id Precondition, Turn Index & Stop
;; ---------------------------------------------------------------------------

(deftest gate1-streaming-seat-port-precondition-and-lifecycle-test
  (testing "make-streaming-agy-seat-port fails closed when :seat-id is nil (Axiom L2)"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"requires non-nil :seat-id"
                          (twin-runner/make-streaming-agy-seat-port {:model-selector "gemini-4-neon-high"}))))

  (testing "Tracks :turn-index (0 -> 1 -> 2), propagates :seat-id on send and stop, surfaces tool-calls"
    (let [sent-reqs (atom [])
          stopped-reqs (atom [])
          port (twin-runner/make-streaming-agy-seat-port
                {:seat-id :axiom
                 :model-selector "gemini-4-neon-high"
                 :working-dir "/tmp/ws"
                 :send-fn (fn [req]
                            (swap! sent-reqs conj req)
                            {:ok true
                             :events [{:event "step_update" :step_update {:step_type "tool" :state "DONE"}}
                                      {:event "result"
                                       :result {:status "SUCCESS"
                                                :response "CONSENT: verified"
                                                :usage {:input_tokens 50 :output_tokens 10}}}]})
                 :stop-fn (fn [req] (swap! stopped-reqs conj req))})
          r1 (intel-port/generate! port {:prompt [{:role "system" :content "SYS"}
                                                  {:role "user" :content "T1"}]})
          r2 (intel-port/generate! port {:prompt [{:role "system" :content "SYS"}
                                                  {:role "user" :content "T1"}
                                                  {:role "user" :content "T2"}]})]
      (intel-port/stop-session! port)
      (is (= "CONSENT: verified" (:text r1)))
      (is (= 1 (:tool-calls r1)))
      (is (= false (:delta-mode? (first @sent-reqs))))
      (is (= true (:delta-mode? (second @sent-reqs))))
      (is (= :axiom (:seat-id (first @sent-reqs))))
      (is (= :axiom (:seat-id (second @sent-reqs))))
      (is (= [{:seat-id :axiom :working-dir "/tmp/ws" :model "gemini-4-neon-high"}] @stopped-reqs))
      (is (= "CONSENT: verified" (:text r2)))))

  (testing "bindings/make-agy-port propagates :seat-id on generate! and stop-session!"
    (let [sent (atom [])
          stopped (atom [])
          port (bindings/make-agy-port
                {:seat-id :vector
                 :model "gemini-4-neon-high"
                 :working-dir "/tmp/b"
                 :send-fn (fn [req]
                            (swap! sent conj req)
                            {:ok true :events [{:event "result" :result {:status "SUCCESS" :response "ok"}}]})
                 :stop-fn (fn [req] (swap! stopped conj req))})]
      (intel-port/generate! port {:prompt "hi" :turn-index 1})
      (intel-port/stop-session! port)
      (is (= :vector (:seat-id (first @sent))))
      (is (= true (:delta-mode? (first @sent))))
      (is (= :vector (:seat-id (first @stopped)))))))

;; ---------------------------------------------------------------------------
;; Gate 4: Fail-Closed Rule 5 Errors & denied_actions (Never Fabricate Consent)
;; ---------------------------------------------------------------------------

(deftest gate4-fail-closed-rule5-never-fabricates-consent-test
  (testing "make-bwrap-agy-seat-port never fabricates CONSENT-WITH-ADDENDUM on timeout or denied_actions"
    (with-redefs [bwrap/invoke-agy-turn! (fn [_] {:ok? false :timed-out? true :stderr "Command timed out"})]
      (let [port (twin-runner/make-bwrap-agy-seat-port {:seat-id :vector :model-selector "gemini-4-neon-high"})
            res (intel-port/generate! port {:prompt "review"})]
        (is (true? (:error res)))
        (is (= :twin-seat-timeout (:reason res)))
        (is (= :twin-seat-timeout (get-in res [:diagnose :reason])))
        (is (nil? (:text res)))))
    (with-redefs [bwrap/invoke-agy-turn! (fn [_] {:ok? true
                                                  :stdout "partial"
                                                  :denied-actions [{:tool "edit_file"}]
                                                  :has-denied-actions? true})]
      (let [port (twin-runner/make-bwrap-agy-seat-port {:seat-id :vector :model-selector "gemini-4-neon-high"})
            res (intel-port/generate! port {:prompt "review"})]
        (is (true? (:error res)))
        (is (= :twin-seat-denied-action (:reason res)))
        (is (= [{:tool "edit_file"}] (:denied-actions res))))))

  (testing "make-streaming-agy-seat-port emits counted :diagnose on timeout exception and denied_actions"
    (let [port-timeout (twin-runner/make-streaming-agy-seat-port
                        {:seat-id :lumen
                         :model-selector "gemini-4-neon-high"
                         :send-fn (fn [_] (throw (ex-info "Agy turn timed out" {:timed-out? true})))})
          res-t (intel-port/generate! port-timeout {:prompt "review"})
          port-denied (twin-runner/make-streaming-agy-seat-port
                       {:seat-id :lumen
                        :model-selector "gemini-4-neon-high"
                        :send-fn (fn [_] {:ok true
                                          :events [{:event "result"
                                                    :result {:status "SUCCESS"
                                                             :response "ok"
                                                             :denied_actions [{:tool "run_command"}]}}]})})
          res-d (intel-port/generate! port-denied {:prompt "review"})]
      (is (true? (:error res-t)))
      (is (= :twin-seat-timeout (:reason res-t)))
      (is (= :twin-seat-timeout (get-in res-t [:diagnose :reason])))
      (is (true? (:error res-d)))
      (is (= :twin-seat-denied-action (:reason res-d)))
      (is (= [{:tool "run_command"}] (:denied-actions res-d))))))

;; ---------------------------------------------------------------------------
;; Gate 6: twin_adversarial_shell Trace Telemetry (:tool-calls & :denied-actions)
;; ---------------------------------------------------------------------------

(deftest gate6-adversarial-shell-records-tool-calls-and-denied-actions-test
  (testing "run-adversarial-review-loop! records :tool-calls and :denied-actions in :prompt-trace"
    (let [mk-port (fn [tc da]
                    (reify intel-port/IIntelligencePort
                      (start-session! [this _] this)
                      (generate! [_ _] {:text "VERDICT: FIXED-POINT PASS\nNo blocking findings."
                                        :tool-calls tc
                                        :denied-actions da})
                      (stop-session! [_] nil)))
          res (adv-shell/run-adversarial-review-loop!
               {:spec-text "Spec"
                :initial-patch-text "diff --git a/x b/x"
                :reviewer-ports {:security-reviewer (mk-port 4 [])
                                 :spec-parity-reviewer (mk-port 3 [{:tool "write_file"}])}})]
      (is (= :fixed-point-pass (get-in res [:final-state :phase])))
      (is (= [4 3] (mapv :tool-calls (:prompt-trace res))))
      (is (= [[] [{:tool "write_file"}]] (mapv :denied-actions (:prompt-trace res)))))))

(deftest axiom-m1-streaming-port-recovers-after-timeout-test
  (testing "Axiom M1: after a timeout closes the session, the next turn cleanly restarts and resumes delta framing"
    (let [calls (atom 0)
          sent-reqs (atom [])
          port (twin-runner/make-streaming-agy-seat-port
                {:seat-id :axiom
                 :model-selector "gemini-4-neon-high"
                 :working-dir "/tmp/ws-m1"
                 :send-fn (fn [req]
                            (swap! sent-reqs conj req)
                            (let [n (swap! calls inc)]
                              (if (= 1 n)
                                (throw (ex-info "Agy turn timed out" {:timed-out? true}))
                                {:ok true
                                 :events [{:event "result"
                                           :result {:status "SUCCESS"
                                                    :response (str "ok-" n)}}]})))})
          r1 (intel-port/generate! port {:prompt "T1" :delta-prompt "D1"})
          r2 (intel-port/generate! port {:prompt "T2" :delta-prompt "D2"})
          r3 (intel-port/generate! port {:prompt "T3" :delta-prompt "D3"})]
      (is (true? (:error r1)))
      (is (= :twin-seat-timeout (:reason r1)))
      (is (seq (:session-diagnostics r1)))
      ;; Turn 2 restarts cleanly (turn-index 0 -> full prompt), Turn 3 uses delta mode!
      (is (= "ok-2" (:text r2)))
      (is (= false (:delta-mode? (nth @sent-reqs 1))))
      (is (= "ok-3" (:text r3)))
      (is (= true (:delta-mode? (nth @sent-reqs 2))))
      (is (= "D3" (:prompt (nth @sent-reqs 2)))))))

(deftest mealy-bip002-a1-full-prompt-after-mid-session-restart-test
  (testing "A1 (Axiom M1): after Turn 1 succeeds and Turn 2 times out mid-session, Turn 3 MUST re-send the FULL prompt (delta-mode? false), then Turn 4 resumes delta framing"
    (let [calls (atom 0)
          sent-reqs (atom [])
          port (twin-runner/make-streaming-agy-seat-port
                {:seat-id :vector
                 :model-selector "gemini-4-neon-high"
                 :working-dir "/tmp/ws-a1-m1"
                 :send-fn (fn [req]
                            (swap! sent-reqs conj req)
                            (let [n (swap! calls inc)]
                              (if (= 2 n)
                                (throw (ex-info "Mid-session timeout" {:timed-out? true}))
                                {:ok true
                                 :events [{:event "result"
                                           :result {:status "SUCCESS"
                                                    :response (str "ok-" n)}}]})))})
          r1 (intel-port/generate! port {:prompt "FULL-T1" :delta-prompt "D1"})
          r2 (intel-port/generate! port {:prompt "FULL-T2" :delta-prompt "D2"})
          r3 (intel-port/generate! port {:prompt "FULL-T3" :delta-prompt "D3"})
          r4 (intel-port/generate! port {:prompt "FULL-T4" :delta-prompt "D4"})]
      (is (= "ok-1" (:text r1)))
      (is (false? (:delta-mode? (nth @sent-reqs 0))))
      (is (true? (:error r2)))
      (is (true? (:delta-mode? (nth @sent-reqs 1))))
      ;; Turn 3 is on a freshly restarted agy process -> MUST send FULL-T3, NOT D3!
      (is (= "ok-3" (:text r3)))
      (is (false? (:delta-mode? (nth @sent-reqs 2)))
          "M1: restarted agy process after mid-session crash must receive full prompt")
      (is (= "FULL-T3" (:prompt (nth @sent-reqs 2))))
      ;; Turn 4 on the warmed restarted process resumes delta framing!
      (is (= "ok-4" (:text r4)))
      (is (true? (:delta-mode? (nth @sent-reqs 3))))
      (is (= "D4" (:prompt (nth @sent-reqs 3))))))

  (testing "A1 (bindings/make-agy-port): after stop-session!, next generate! forces full prompt even when caller passes :initialized? true"
    (let [sent-reqs (atom [])
          port (bindings/make-agy-port
                {:seat-id :vector
                 :model "gemini-4-neon-high"
                 :working-dir "/tmp/ws-a1-bind"
                 :send-fn (fn [req]
                            (swap! sent-reqs conj req)
                            {:ok true
                             :events [{:event "result"
                                       :result {:status "SUCCESS" :response "ok"}}]})
                 :stop-fn (fn [_] nil)})]
      (intel-port/generate! port {:prompt "FULL-1" :delta-prompt "D1" :turn-index 0})
      (intel-port/generate! port {:prompt "FULL-2" :delta-prompt "D2" :turn-index 1 :initialized? true})
      (intel-port/stop-session! port)
      (intel-port/generate! port {:prompt "FULL-3" :delta-prompt "D3" :turn-index 2 :initialized? true})
      (is (= "FULL-1" (:prompt (nth @sent-reqs 0))))
      (is (= "D2" (:prompt (nth @sent-reqs 1))))
      (is (= "FULL-3" (:prompt (nth @sent-reqs 2)))
          "M1: bindings/make-agy-port must send full prompt after stop-session!"))))
