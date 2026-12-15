(ns bitecho.hive.real-cli-showcase-test
  "Strict-TDD verification of Track A (`real-cli-cap-audit-v1.edn`) and Track B
   (`real-cli-code-fix-v2.edn`) across `:pi` and `:omp` with real `node` test execution
   and fail-closed negative controls."
  (:require [bitecho.hive.scenarios.real-cli-showcase :as sc]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [mealy.graph.cas :as cas]))

(defn- simulated-cli-runner
  "Deterministic runner exercising Track A ground-truth workspace digests."
  [spec harness-name]
  (fn [{:keys [state]}]
    (let [{:keys [checked-files config-sha256 math-sha256]} (sc/expected-fixture-digests spec)
          deliv {:audit-ok true
                 :checked-files checked-files
                 :config-sha256 config-sha256
                 :math-sha256 math-sha256
                 :finding-count 2}]
      {:ok? true
       :state (assoc deliv :thinking-tokens 512 :prior-keys (keys state))
       :deliverable deliv
       :trace-events [{:kind :thinking
                       :payload {:note (str harness-name " inspecting workspace fixture")}
                       :ts-ms 1001}
                      {:kind :tool-call
                       :payload {:tool "read" :path "config/sample.edn" :exit-code 0 :duration-ms 12}
                       :ts-ms 1002}
                      {:kind :tool-result
                       :payload {:tool "bash" :cmd "sha256sum config/sample.edn src/math.clj"
                                 :config-sha256 config-sha256 :math-sha256 math-sha256
                                 :exit-code 0 :duration-ms 28}
                       :ts-ms 1003}
                      {:kind :output
                       :payload deliv
                       :ts-ms 1004}]})))

(def ^:private fixed-escrow-mjs
  "export function computeEscrowSplit(amountEch, takeBps) {
  if (!Number.isSafeInteger(amountEch) || amountEch <= 0 || !Number.isSafeInteger(takeBps) || takeBps < 0 || takeBps > 10000) {
    throw new Error('Invalid escrow inputs');
  }
  const q = Math.trunc(amountEch / 10000);
  const r = amountEch % 10000;
  const fee = q * takeBps + Math.trunc((r * takeBps) / 10000);
  return {
    amountEch,
    takeBps,
    payoutEch: amountEch - fee,
    burnedEch: fee
  };
}
")

(def ^:private fixed-bounds-mjs
  "export function validateTakeBps(bps) {
  return Number.isSafeInteger(bps) && bps >= 0 && bps <= 10000;
}

export function isClaimable(currentEpoch, expiresEpoch) {
  return Number.isSafeInteger(currentEpoch) &&
         Number.isSafeInteger(expiresEpoch) &&
         currentEpoch >= 0 &&
         expiresEpoch > 0 &&
         currentEpoch < expiresEpoch;
}
")

(defn- track-b-fix-runner
  "Applies real fixes to materialized `src/escrow.mjs` + `src/bounds.mjs` so real `node test/escrow.test.mjs`
   transitions from failing (3/6) to passing (6/6)."
  [ws-dir harness-name]
  (fn [_]
    (spit (io/file ws-dir "src/escrow.mjs") fixed-escrow-mjs)
    (spit (io/file ws-dir "src/bounds.mjs") fixed-bounds-mjs)
    (let [esc-sha (cas/sha256-str fixed-escrow-mjs)
          bnd-sha (cas/sha256-str fixed-bounds-mjs)
          deliv {:fix-ok true
                 :tests-passed 6
                 :tests-total 6
                 :modified-files ["src/escrow.mjs" "src/bounds.mjs"]
                 :escrow-sha256 esc-sha
                 :bounds-sha256 bnd-sha}]
      {:ok? true
       :state deliv
       :deliverable deliv
       :trace-events [{:kind :thinking :payload {:reasoning-tokens 321 :note (str harness-name " fixing Track B bugs")} :ts-ms 2001}
                      {:kind :tool-call :payload {:tool "bash" :cmd "node test/escrow.test.mjs" :exit-code 0 :duration-ms 35} :ts-ms 2002}
                      {:kind :output :payload deliv :ts-ms 2003}]})))

(deftest real-cli-cap-audit-showcase-interchangeability-test
  (testing "Track A: real-cli-cap-audit-v1.edn runs end-to-end on :pi and :omp with fail-closed negative controls"
    (let [spec (sc/load-showcase-spec)
          tmp-root (str "/tmp/hive-showcase-fixture-test-" (System/currentTimeMillis))
          mat (sc/materialize-workspace-fixture! spec tmp-root)
          res-pi (sc/run-real-cli-showcase spec {:harness :pi
                                                 :workspace-dir tmp-root
                                                 :harness-fn (simulated-cli-runner spec "pi")})
          res-omp (sc/run-real-cli-showcase spec {:harness :omp
                                                  :workspace-dir tmp-root
                                                  :harness-fn (simulated-cli-runner spec "omp")})]
      (is (= ["TASK.md" "config/sample.edn" "src/math.clj"] (get-in mat [:digests :checked-files])))
      (doseq [[label res expected-agent expected-harness]
              [[":pi" res-pi "agent-pi" "pi"]
               [":omp" res-omp "agent-omp" "omp"]]]
        (testing (str "Showcase invariants for " label)
          (is (true? (:ok? res)))
          (is (= :track-a (:track res)))
          (is (= [expected-agent] (:eligible-agents res)))
          (is (= expected-harness (get-in res [:trace-v3 :trace/harness])))
          (is (= :settled (get-in res [:bounty-record :status])))
          (is (= 1000 (+ (get-in res [:settled-totals :settled-ech])
                         (get-in res [:settled-totals :burned-ech]))))
          (is (zero? (get-in res [:settled-totals :locked-ech])))
          (is (= {:unconsented-claim-error :claimant-ineligible
                  :mock-claim-error :claimant-ineligible
                  :unconsented-trace-events []
                  :unconsented-dropped-no-consent 2
                  :tamper-error :trace-signature-invalid
                  :replay-error :trace-replay-rejected}
                 (:negative-controls res))))))))

(deftest real-cli-track-b-code-fix-showcase-test
  (testing "Track B: real-cli-code-fix-v2.edn fails buggy baseline and settles once real node test suite passes 6/6"
    (let [spec-b (sc/load-showcase-spec sc/track-b-showcase-resource)
          ws-dir (str "/tmp/hive-track-b-test-" (System/currentTimeMillis))
          _ (sc/materialize-workspace-fixture! spec-b ws-dir)
          buggy-pred (sc/make-deliverable-predicate spec-b {:workspace-dir ws-dir})
          buggy-fail (buggy-pred {:fix-ok true
                                  :tests-passed 6
                                  :tests-total 6
                                  :modified-files ["src/escrow.mjs" "src/bounds.mjs"]
                                  :escrow-sha256 (cas/sha256-str (slurp (io/file ws-dir "src/escrow.mjs")))
                                  :bounds-sha256 (cas/sha256-str (slurp (io/file ws-dir "src/bounds.mjs")))})
          res-b (sc/run-real-cli-showcase spec-b {:harness :mealy-einsum
                                                  :model "clj-einsum/gemma-4-E2B-it"
                                                  :workspace-dir ws-dir
                                                  :harness-fn (track-b-fix-runner ws-dir "mealy-einsum")})]
      (is (false? (:ok? buggy-fail)))
      (is (true? (:ok? res-b)))
      (is (= :track-b (:track res-b)))
      (is (= ["agent-mealy-einsum"] (:eligible-agents res-b)))
      (is (= 321 (get-in res-b [:trace-v3 :trace/thinking-tokens])))
      (is (= :settled (get-in res-b [:bounty-record :status]))))))

(deftest real-cli-track-c-onboarding-showcase-test
  (testing "Track C: real-cli-onboarding-v1.edn passes 6/6 milestones, distinct fresh pubkeys, and scrubs invite_code"
    (let [spec-c (sc/load-showcase-spec sc/track-c-showcase-resource)
          pub-a (str "302a300506032b6570032100" (apply str (repeat 64 "1")))
          pub-b (str "302a300506032b6570032100" (apply str (repeat 64 "2")))
          onboarding-runner (fn [fresh-pub msg-id]
                              (fn [_]
                                (let [deliv {:onboarding-ok true
                                             :pubkey fresh-pub
                                             :synced-epoch 242100
                                             :welcome-msg-id msg-id
                                             :greeter-seen? true
                                             :invite-claimed? true
                                             :supervised? true}]
                                  {:ok? true
                                   :state deliv
                                   :deliverable deliv
                                   :trace-events [{:kind :thinking :payload {:reasoning-tokens 512} :ts-ms 2001}
                                                  {:kind :tool-call
                                                   :payload {:tool "bash"
                                                             :cmd "cat ONBOARDING.md && sha256sum dist/bitecho-light-node.cjs"
                                                             :exit-code 0 :duration-ms 12}
                                                   :ts-ms 2002}
                                                  {:kind :tool-call
                                                   :payload {:tool "bash"
                                                             :cmd "node dist/bitecho-light-node.cjs serve --state-dir /tmp/c1 --keystore-passphrase-file /tmp/c1/pass --auto-sync --subscribe-subnets bitecho.org/welcome-01 --daemon"
                                                             :exit-code 0 :duration-ms 40}
                                                   :ts-ms 2003}
                                                  {:kind :tool-call
                                                   :payload {:tool "bash"
                                                             :cmd (str "node dist/bitecho-light-node.cjs ctl get --sync && node dist/bitecho-light-node.cjs ctl send --subnet-id bitecho.org/welcome-01 --burn 0 --text hi && node dist/bitecho-light-node.cjs ctl inbox --subnet-id bitecho.org/welcome-01 --peek && node dist/bitecho-light-node.cjs faucet-claim --invite-code inv_secret_token_99887766 --msg " msg-id)
                                                             :exit-code 0 :duration-ms 55}
                                                   :ts-ms 2004}
                                                  {:kind :output :payload deliv :ts-ms 2005}]})))
          res-llama (sc/run-real-cli-showcase spec-c {:harness :mealy-llama
                                                      :model "Qwen4-35B-A3B-UD-Q4_K_M"
                                                      :worker-seed "track-c-llama-cell-1"
                                                      :harness-fn (onboarding-runner pub-a "wmsg-llama-01")})
          res-pi (sc/run-real-cli-showcase spec-c {:harness :pi
                                                   :model "google-ai-ultra/gemini-4-hydrogen"
                                                   :worker-seed "track-c-pi-cell-1"
                                                   :harness-fn (onboarding-runner pub-b "wmsg-pi-01")})]
      (is (= "real-cli-onboarding-v1" (:scenario/id spec-c)))
      (is (= :track-c (:scenario/track spec-c)))
      (is (= 6 (count (:milestones-rubric spec-c))))
      (is (true? (:ok? res-llama)))
      (is (= :track-c (:track res-llama)))
      (is (= 6 (:milestones-passed res-llama)))
      (is (= 6 (:milestones-total res-llama)))
      (is (true? (:supervised-compliant? res-llama)))
      (is (not= (get-in res-llama [:deliverable :pubkey])
                (get-in res-pi [:deliverable :pubkey])))
      (is (not (.contains (pr-str (:trace-v3 res-llama)) "inv_secret_token_99887766")))
      (is (= :settled (get-in res-llama [:bounty-record :status])))
      (is (= :settled (get-in res-pi [:bounty-record :status]))))))

(deftest real-cli-track-d-session-handshake-showcase-test
  (testing "Track D: held-out real-cli-session-handshake-v1.edn passes 5/5 milestones with supervised 1:1 session exchange"
    (let [spec-d (sc/load-showcase-spec sc/track-d-showcase-resource)
          peer-pub (str "302a300506032b6570032100" (apply str (repeat 64 "d")))
          res-d (sc/run-real-cli-showcase
                 spec-d
                 {:harness :mealy-agy
                  :model "gemini-4-hydrogen-high"
                  :harness-fn (fn [_]
                                (let [deliv {:session-ok true
                                             :session-id "sess-d-001"
                                             :peer-pubkey peer-pub
                                             :sent-msg-id "seq:1"
                                             :ack-received? true
                                             :supervised? true}]
                                  {:ok? true
                                   :state deliv
                                   :deliverable deliv
                                   :trace-events [{:kind :thinking :payload {:reasoning-tokens 140} :ts-ms 3001}
                                                  {:kind :tool-call
                                                   :payload {:tool "bash"
                                                             :cmd (str "node dist/bitecho-light-node.cjs ctl get --sync && node dist/bitecho-light-node.cjs ctl connect --to " peer-pub " --price 10 --burn 100")
                                                             :exit-code 0 :duration-ms 25}
                                                   :ts-ms 3002}
                                                  {:kind :tool-call
                                                   :payload {:tool "bash"
                                                             :cmd (str "node dist/bitecho-light-node.cjs ctl send --session-id sess-d-001 --to " peer-pub " --text track-d-ping --burn 0 && node dist/bitecho-light-node.cjs ctl inbox --peek")
                                                             :exit-code 0 :duration-ms 30}
                                                   :ts-ms 3003}
                                                  {:kind :output :payload deliv :ts-ms 3004}]}))})]
      (is (= "real-cli-session-handshake-v1" (:scenario/id spec-d)))
      (is (= :track-d (:scenario/track spec-d)))
      (is (= 5 (count (:milestones-rubric spec-d))))
      (is (.contains (:scenario/initial-prompt spec-d) "--burn 100"))
      (is (.contains (:scenario/initial-prompt spec-d) "seq:<N>"))
      (is (true? (:ok? res-d)))
      (is (= :track-d (:track res-d)))
      (is (= 5 (:milestones-passed res-d)))
      (is (= 5 (:milestones-total res-d)))
      (is (true? (:supervised-compliant? res-d)))
      (is (= :settled (get-in res-d [:bounty-record :status]))))))


