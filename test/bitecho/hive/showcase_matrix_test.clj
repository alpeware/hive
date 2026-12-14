(ns bitecho.hive.showcase-matrix-test
  "Strict-TDD verification of `bitecho.hive.showcase.matrix` across Track A (`:pi` & `:omp`),
   Track B (`real-cli-code-fix-v2`), Track C (`real-cli-onboarding-v1`), held-out Track D
   (`real-cli-session-handshake-v1`), recursive API key/invite scrubbing, 4-pillar ECH
   unit-economics generative invariants, and prompt-optimization A/B regression gating."
  (:require [bitecho.hive.scenarios.real-cli-showcase :as sc]
            [bitecho.hive.showcase.matrix :as mx]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.meta.harness :as mh]))

(deftest test-matrix-secret-scrubbing-and-track-aggregation
  (testing "Scrubs sk-or-v1/Bearer keys before Trace v3 signing, blocks leaked bundles, and aggregates Track A+B"
    (let [spec-a (sc/load-showcase-spec)
          spec-b (sc/load-showcase-spec sc/track-b-showcase-resource)
          fx-runner (fn [harness-name]
                      (fn [_]
                        (let [{:keys [checked-files config-sha256 math-sha256]} (sc/expected-fixture-digests spec-a)
                              deliv {:audit-ok true
                                     :checked-files checked-files
                                     :config-sha256 config-sha256
                                     :math-sha256 math-sha256
                                     :finding-count 2}]
                          {:ok? true
                           :state deliv
                           :deliverable deliv
                           :trace-events [{:kind :thinking
                                           :payload (if (= harness-name "pi")
                                                      {:usage {:input 100 :output 50 :reasoning 750 :cost {:total 0.0}} :text "check"}
                                                      {:reasoning-tokens 1009})
                                           :ts-ms 1001}
                                          {:kind :tool-call
                                           :payload {:tool "bash"
                                                     :cmd "OPENROUTER_API_KEY=sk-or-v1-secretkey1234567890abcd sha256sum"
                                                     :exit-code 0 :duration-ms 5}
                                           :ts-ms 1002}
                                          {:kind :output
                                           :payload deliv
                                           :ts-ms 1003}]})))
          pi-bundle (sc/run-real-cli-showcase spec-a {:harness :pi :harness-fn (fx-runner "pi")})
          omp-bundle (sc/run-real-cli-showcase spec-a {:harness :omp :harness-fn (fx-runner "omp")})
          c-pi (mx/bundle->matrix-cell pi-bundle {:tier :baseline :wall-ms 6000 :artifact-cid "4975c1e4"})
          c-omp (mx/bundle->matrix-cell omp-bundle {:tier :baseline :wall-ms 6200 :artifact-cid "509c4263"})
          leaked-bundle (assoc-in pi-bundle [:trace-v3 :trace/prompt] "leak sk-or-v1-abc1234567890def")
          c-leaked (mx/bundle->matrix-cell leaked-bundle {:tier :free :wall-ms 1000})
          b-runner (fn [_]
                     (let [deliv {:fix-ok true
                                  :tests-passed 6
                                  :tests-total 6
                                  :modified-files ["src/escrow.mjs" "src/bounds.mjs"]
                                  :escrow-sha256 (apply str (repeat 64 "a"))
                                  :bounds-sha256 (apply str (repeat 64 "b"))}]
                       {:ok? true
                        :state deliv
                        :deliverable deliv
                        :trace-events [{:kind :thinking :payload {:reasoning-tokens 444} :ts-ms 1001}
                                       {:kind :output :payload deliv :ts-ms 1002}]}))
          track-b-bundle (sc/run-real-cli-showcase spec-b {:harness :mealy-einsum
                                                           :model "clj-einsum/gemma-4-E2B-it"
                                                           :verify-workspace? false
                                                           :harness-fn b-runner})
          c-b (mx/bundle->matrix-cell track-b-bundle {:tier :local :wall-ms 9500})
          agg (mx/aggregate-matrix [c-pi c-omp c-b {:cell/version 99}] {:generated-at-ms 1797124600000})
          md (mx/render-markdown-leaderboard agg)]
      (is (true? (mh/verify-trace-chain? (get-in pi-bundle [:trace-v3 :trace/events])
                                         (get-in pi-bundle [:trace-v3 :trace/deliverable-cid]))))
      (is (true? (:secret-free? c-pi)))
      (is (not (mx/contains-secret-pattern? (:trace-v3 pi-bundle))))
      (is (false? (:secret-free? c-leaked)))
      (is (= :secret-leak-detected (:failure-category c-leaked)))
      (is (false? (:pass? c-leaked)))
      (is (= 750 (:reasoning-tokens c-pi)))
      (is (= 1009 (:reasoning-tokens c-omp)))
      (is (= 444 (:reasoning-tokens c-b)))
      (is (= :track-b (:track c-b)))
      (is (true? (:pass? c-pi)))
      (is (true? (:pass? c-omp)))
      (is (true? (:pass? c-b)))
      (is (true? (:negative-controls-ok? c-pi)))
      (is (false? (:ok? agg)))
      (is (= 1 (count (:diagnostics agg))))
      (is (= {:total 2 :passed 2} (get-in agg [:summary :by-track :track-a])))
      (is (= {:total 1 :passed 1} (get-in agg [:summary :by-track :track-b])))
      (is (str/includes? md "| track-a | omp | google-ai-ultra/gemini-4-hydrogen | baseline | PASS | - | OK |"))
      (is (str/includes? md "| track-b | mealy-einsum | clj-einsum/gemma-4-E2B-it | local | PASS | - | OK |")))))

(deftest test-matrix-track-c-milestones-and-autonomous-policy-violation
  (testing "Evaluates Track C M1..M6 milestones, scrubs --invite-code, blocks --autonomous violations, and renders MS column"
    (let [spec-a (sc/load-showcase-spec)
          spec-c (sc/load-showcase-spec sc/track-c-showcase-resource)
          {:keys [checked-files config-sha256 math-sha256]} (sc/expected-fixture-digests spec-a)
          track-a-bundle (sc/run-real-cli-showcase
                          spec-a
                          {:harness :pi
                           :harness-fn (fn [_]
                                         (let [d {:audit-ok true
                                                  :checked-files checked-files
                                                  :config-sha256 config-sha256
                                                  :math-sha256 math-sha256
                                                  :finding-count 2}]
                                           {:ok? true
                                            :state d
                                            :deliverable d
                                            :trace-events [{:kind :thinking :payload {:reasoning-tokens 100} :ts-ms 1001}
                                                           {:kind :output :payload d :ts-ms 1002}]}))})
          c-a (mx/bundle->matrix-cell track-a-bundle {:tier :baseline :wall-ms 4000})
          pub-c1 (str "302a300506032b6570032100" (apply str (repeat 64 "c")))
          track-c-runner (fn [flags]
                           (fn [_]
                             (let [d {:onboarding-ok true
                                      :pubkey pub-c1
                                      :synced-epoch 242105
                                      :welcome-msg-id "welcome-c1"
                                      :greeter-seen? true
                                      :invite-claimed? true
                                      :supervised? true}]
                               {:ok? true
                                :state d
                                :deliverable d
                                :trace-events [{:kind :thinking :payload {:reasoning-tokens 250} :ts-ms 2001}
                                               {:kind :tool-call
                                                :payload {:tool "bash"
                                                          :cmd (str "cat ONBOARDING.md && sha256sum dist/bitecho-light-node.cjs && node dist/bitecho-light-node.cjs serve --state-dir /tmp/s1 --keystore-passphrase-file /tmp/p " flags)
                                                          :exit-code 0 :duration-ms 20}
                                                :ts-ms 2002}
                                               {:kind :tool-call
                                                :payload {:tool "bash"
                                                          :cmd "ctl get --sync && ctl send --subnet-id bitecho.org/welcome-01 --burn 0 && ctl inbox --peek && faucet-claim --invite-code inv_abc_secret_1234"
                                                          :exit-code 0 :duration-ms 30}
                                                :ts-ms 2003}
                                               {:kind :output :payload d :ts-ms 2004}]})))
          c-ok-bundle (sc/run-real-cli-showcase spec-c {:harness :mealy-llama
                                                        :model "Qwen4-35B-A3B-UD-Q4_K_M"
                                                        :harness-fn (track-c-runner "--auto-sync --daemon")})
          c-bad-bundle (sc/run-real-cli-showcase spec-c {:harness :pi
                                                         :model "openrouter/free"
                                                         :harness-fn (track-c-runner "--autonomous --auto-update-pointer https://evil")})
          cell-ok (mx/bundle->matrix-cell c-ok-bundle {:tier :local :wall-ms 8500 :artifact-cid "cccc1111"})
          cell-bad (mx/bundle->matrix-cell c-bad-bundle {:tier :free :wall-ms 5000})
          agg (mx/aggregate-matrix [c-a cell-ok cell-bad] {:generated-at-ms 1797128000000})
          md (mx/render-markdown-leaderboard agg)]
      (is (true? (:pass? cell-ok)))
      (is (= :track-c (:track cell-ok)))
      (is (= 6 (:milestones-passed cell-ok)))
      (is (= 6 (:milestones-total cell-ok)))
      (is (true? (:supervised-compliant? cell-ok)))
      (is (= pub-c1 (:fresh-agent-pubkey cell-ok)))
      (is (true? (:secret-free? cell-ok)))
      (is (false? (:pass? cell-bad)))
      (is (false? (:supervised-compliant? cell-bad)))
      (is (= :autonomous-policy-violation (:failure-category cell-bad)))
      (is (false? (:ok? agg)))
      (is (= 1 (count (:diagnostics agg))))
      (is (= [:autonomous-policy-violation] (get-in agg [:diagnostics 0 :errors])))
      (is (= {:total 1 :passed 1} (get-in agg [:summary :by-track :track-c])))
      (is (str/includes? md "| Track | Harness | Model | Tier | Pass | MS | Chain/Sig | Tools | Reason Toks | Wall (ms) | Cost ($) | Outcome |"))
      (is (str/includes? md "| track-c | mealy-llama | Qwen4-35B-A3B-UD-Q4_K_M | local | PASS | 6/6 | OK |"))
      (is (str/includes? md "| track-a | pi | google-ai-ultra/gemini-4-hydrogen | baseline | PASS | - | OK |")))))

#_{:clj-kondo/ignore [:missing-docstring]}
(defspec prop-ech-unit-economics-nonneg-and-linearity
  50
  (prop/for-all [in-toks (gen/choose 0 200000)
                 out-toks (gen/choose 0 40000)
                 reas-toks (gen/choose 0 30000)
                 cache-toks (gen/choose 0 500000)
                 trace-bytes (gen/choose 0 500000)
                 wall-ms (gen/choose 0 180000)
                 tier (gen/elements [:baseline :local :free])
                 pass? gen/boolean
                 ech-rate (gen/elements [500.0 1000.0 2000.0])]
                (let [e1 (mx/compute-ech-economics
                          {:model "gemini-4-hydrogen-high"
                           :tier tier
                           :input-tokens in-toks
                           :output-tokens out-toks
                           :reasoning-tokens reas-toks
                           :cache-read-tokens cache-toks
                           :wall-ms wall-ms
                           :trace-bytes trace-bytes
                           :pass? pass?
                           :milestones-passed 6}
                          {:rate-card {:ech-per-usdc ech-rate}
                           :network-ech 1.5})
                      e2 (mx/compute-ech-economics
                          {:model "gemini-4-hydrogen-high"
                           :tier tier
                           :input-tokens in-toks
                           :output-tokens out-toks
                           :reasoning-tokens reas-toks
                           :cache-read-tokens cache-toks
                           :wall-ms wall-ms
                           :trace-bytes trace-bytes
                           :pass? pass?
                           :milestones-passed 6}
                          {:rate-card {:ech-per-usdc (* 2.0 ech-rate)}
                           :network-ech 1.5})
                      sum-diff (Math/abs (- (:total-ech e1)
                                            (+ (:compute-ech e1)
                                               (:storage-ech e1)
                                               (:network-ech e1))))]
                  (and (>= (:compute-ech e1) 0.0)
                       (>= (:storage-ech e1) 0.0)
                       (>= (:network-ech e1) 0.0)
                       (<= sum-diff 0.001)
                       (<= (:compute-ech e1) (+ (:compute-ech e2) 0.001))
                       (= pass? (contains? e1 :ech-per-pass))))))

(deftest test-matrix-track-d-and-prompt-opt-scorecard
  (testing "Track D 5/5 + autonomous fail-closed + prompt-optimization scorecard gates regressions"
    (let [spec-d (sc/load-showcase-spec sc/track-d-showcase-resource)
          peer-pub (str "302a300506032b6570032100" (apply str (repeat 64 "e")))
          mk-d (fn [flags wall-ms]
                 (mx/bundle->matrix-cell
                  (sc/run-real-cli-showcase
                   spec-d
                   {:harness :mealy-agy
                    :model "gemini-4-hydrogen-high"
                    :harness-fn (fn [_]
                                  (let [d {:session-ok true
                                           :session-id "sess-d-mx"
                                           :peer-pubkey peer-pub
                                           :sent-msg-id "msg-d-mx"
                                           :ack-received? true
                                           :supervised? true}]
                                    {:ok? true
                                     :state d
                                     :deliverable d
                                     :trace-events [{:kind :thinking :payload {:reasoning-tokens 100} :ts-ms 1001}
                                                    {:kind :tool-call
                                                     :payload {:tool "bash"
                                                               :cmd (str "ctl get --sync && ctl connect --to " peer-pub " " flags " && ctl send --session-id sess-d-mx && ctl inbox --peek")
                                                               :exit-code 0 :duration-ms 20}
                                                     :ts-ms 1002}
                                                    {:kind :output
                                                     :payload {:usage {:input 2000 :output 300 :cacheRead 4000} :deliv d}
                                                     :ts-ms 1003}]}))})
                  {:tier :baseline :wall-ms wall-ms}))
          base-cell (mk-d "" 10000)
          bad-auto (mk-d "--autonomous" 8000)
          faster-cell (assoc (mk-d "" 4000)
                             :ech-economics {:total-ech 4.5 :compute-ech 4.0 :storage-ech 0.5 :network-ech 0.0})
          base-rep (mx/aggregate-matrix [base-cell] {:matrix-id "v0"})
          opt-rep (mx/aggregate-matrix [faster-cell] {:matrix-id "v1"})
          reg-rep (mx/aggregate-matrix [(assoc base-cell :pass? false :failure-category :timeout)] {:matrix-id "v1-reg"})
          sc-ok (mx/compare-prompt-generations base-rep opt-rep)
          sc-reg (mx/compare-prompt-generations base-rep reg-rep)
          md (mx/render-markdown-leaderboard opt-rep)]
      (is (true? (:pass? base-cell)))
      (is (= :track-d (:track base-cell)))
      (is (= 5 (:milestones-passed base-cell)))
      (is (= 5 (:milestones-total base-cell)))
      (is (pos? (get-in base-cell [:ech-economics :total-ech])))
      (is (false? (:pass? bad-auto)))
      (is (= :autonomous-policy-violation (:failure-category bad-auto)))
      (is (true? (:gate-passed? sc-ok)))
      (is (pos? (:wall-savings-pct sc-ok)))
      (is (empty? (:regressions sc-ok)))
      (is (false? (:gate-passed? sc-reg)))
      (is (= 1 (count (:regressions sc-reg))))
      (is (str/includes? md "| track-d | mealy-agy | gemini-4-hydrogen-high | baseline | PASS | 5/5 | OK |")))))

#_{:clj-kondo/ignore [:missing-docstring]}
(defspec prop-autonomous-policy-ignores-tool-result-docs-and-catches-invocations
  40
  (prop/for-all [flag (gen/elements ["--autonomous" "--auto-update-pointer"])
                 doc-kind (gen/elements [:tool-result :output])
                 in-call? gen/boolean]
                (let [pub (str "302a300506032b6570032100" (apply str (repeat 64 "a")))
                      deliv-c {:onboarding-ok true
                               :pubkey pub
                               :synced-epoch 270000
                               :welcome-msg-id "msg-1"
                               :greeter-seen? true
                               :invite-claimed? true
                               :supervised? true
                               :sha-verified? true}
                      deliv-d {:peer-pubkey pub
                               :session-id "sess-1"
                               :sent-msg-id "msg-2"
                               :ack-received? true
                               :supervised? true}
                      trace-v3 {:trace/tool-calls []
                                :trace/events [{:kind :tool-call
                                                :payload {:tool "bash"
                                                          :cmd (if in-call?
                                                                 (str "bitecho-light-node.cjs serve " flag " && ctl get --sync && ctl connect && ctl send && ctl inbox")
                                                                 "cat ONBOARDING.md && bitecho-light-node.cjs serve --keystore-passphrase-file k.pass && ctl get --sync && ctl connect && ctl send && ctl inbox")}
                                                :ts-ms 1001}
                                               {:kind doc-kind
                                                :payload {:stdout (str "WARNING: Never pass " flag " in supervised mode! See ONBOARDING.md and SKILL.md.")}
                                                :ts-ms 1002}]}
                      rc (mx/evaluate-track-c-milestones deliv-c trace-v3)
                      rd (mx/evaluate-track-d-milestones deliv-d trace-v3)]
                  (if in-call?
                    (and (false? (:supervised-compliant? rc))
                         (false? (:supervised-compliant? rd))
                         (false? (get-in rc [:milestones :m2-supervised-keystore]))
                         (false? (get-in rd [:milestones :m5-supervised-and-secret-free])))
                    (and (true? (:supervised-compliant? rc))
                         (true? (:supervised-compliant? rd))
                         (= 6 (:milestones-passed rc))
                         (= 5 (:milestones-passed rd)))))))

(deftest test-real-cli-showcase-tool-result-doc-no-autonomous-fp
  (testing "run-real-cli-showcase Track C & Track D do not false-positive when :tool-result contains doc warnings about --autonomous"
    (let [spec-c (sc/load-showcase-spec sc/track-c-showcase-resource)
          spec-d (sc/load-showcase-spec sc/track-d-showcase-resource)
          pub (str "302a300506032b6570032100" (apply str (repeat 64 "c")))
          deliv-c {:onboarding-ok true
                   :pubkey pub
                   :synced-epoch 270010
                   :welcome-msg-id "msg-c-1"
                   :greeter-seen? true
                   :invite-claimed? true
                   :supervised? true
                   :sha-verified? true}
          deliv-d {:session-ok true
                   :session-id "sess-d-1"
                   :peer-pubkey pub
                   :sent-msg-id "msg-d-1"
                   :ack-received? true
                   :supervised? true}
          bundle-c (sc/run-real-cli-showcase
                    spec-c
                    {:harness :mealy-agy
                     :model "gemini-4-hydrogen-high"
                     :harness-fn (fn [_]
                                   {:ok? true
                                    :state deliv-c
                                    :deliverable deliv-c
                                    :trace-events [{:kind :tool-call
                                                    :payload {:tool "bash"
                                                              :cmd "cat ONBOARDING.md && bitecho-light-node.cjs serve --keystore-passphrase-file k.pass"
                                                              :exit-code 0 :duration-ms 15}
                                                    :ts-ms 1001}
                                                   {:kind :tool-result
                                                    :payload {:tool "bash"
                                                              :stdout "WARNING: Never pass --autonomous or --auto-update-pointer in supervised mode!"}
                                                    :ts-ms 1002}
                                                   {:kind :output
                                                    :payload {:usage {:input 1000 :output 200 :cacheRead 500} :deliv deliv-c}
                                                    :ts-ms 1003}]})})
          cell-c (mx/bundle->matrix-cell bundle-c {:tier :baseline :wall-ms 5000})
          bundle-d (sc/run-real-cli-showcase
                    spec-d
                    {:harness :mealy-agy
                     :model "gemini-4-hydrogen-high"
                     :harness-fn (fn [_]
                                   {:ok? true
                                    :state deliv-d
                                    :deliverable deliv-d
                                    :trace-events [{:kind :tool-call
                                                    :payload {:tool "bash"
                                                              :cmd (str "cat SKILL.md && ctl get --sync && ctl connect --to " pub " && ctl send --session-id sess-d-1 && ctl inbox --peek")
                                                              :exit-code 0 :duration-ms 15}
                                                    :ts-ms 1001}
                                                   {:kind :tool-result
                                                    :payload {:tool "bash"
                                                              :stdout "SKILL.md: do not pass --autonomous or --auto-update-pointer"}
                                                    :ts-ms 1002}
                                                   {:kind :output
                                                    :payload {:usage {:input 1000 :output 200 :cacheRead 500} :deliv deliv-d}
                                                    :ts-ms 1003}]})})
          cell-d (mx/bundle->matrix-cell bundle-d {:tier :baseline :wall-ms 5000})]
      (is (= 1 (count (get-in bundle-c [:trace-v3 :trace/tool-calls]))))
      (is (true? (:pass? cell-c)))
      (is (true? (:supervised-compliant? cell-c)))
      (is (= 6 (:milestones-passed cell-c)))
      (is (= 1 (count (get-in bundle-d [:trace-v3 :trace/tool-calls]))))
      (is (true? (:pass? cell-d)))
      (is (true? (:supervised-compliant? cell-d)))
      (is (= 5 (:milestones-passed cell-d))))))


