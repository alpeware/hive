(ns bitecho.hive.preflight-capability-test
  "Strict-TDD tests for `hive.twin-preflight.v1` network capability (`AGENTS.md` Rules 1, 4, 5, 6):
   1. Input validation: valid CID/slug, hard cap :max-review-rounds <= 3, :advisory-only? false forbidden
   2. Generative `test.check` command-sequence model on single-authority generation-tagged reducer
      (concurrency cap = 1, stale-generation callbacks, busy rejections -> counted :diagnose)
   3. End-to-end shell test: SHA-256 verified proposal fetch, :cid-mismatch fail-closed, receipt hash
   4. Rule 6 CLI flag-inventory & help-text parity test."
  (:require [bitecho.hive.devnet-storage :as devnet]
            [bitecho.hive.preflight-capability :as cap]
            [bitecho.hive.preflight-worker :as worker]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [datalog.storage :as storage]))

(def ^:private sample-cid
  "9cd8501260383b3e2bd1c03a98ddfc2b4c6899aa0c1e6968b6473602d2a43ab0")

(deftest capability-request-validation-and-advisory-invariant-test
  (testing "Validates CID, run-id, hard cap :max-review-rounds <= 3, and non-overridable :advisory-only? true"
    (let [ok (cap/validate-preflight-request {:proposal-cid sample-cid :run-id "ws2-run-1" :max-review-rounds 3})
          bad-rounds (cap/validate-preflight-request {:proposal-cid sample-cid :run-id "ws2-run-1" :max-review-rounds 4})
          bad-adv (cap/validate-preflight-request {:proposal-cid sample-cid :run-id "ws2-run-1" :advisory-only? false})
          bad-cid (cap/validate-preflight-request {:proposal-cid "not-a-cid" :run-id "ws2-run-1"})
          bad-slug (cap/validate-preflight-request {:proposal-cid sample-cid :run-id "../escape"})
          bad-dot (cap/validate-preflight-request {:proposal-cid sample-cid :run-id "."})
          bad-dotdot (cap/validate-preflight-request {:proposal-cid sample-cid :run-id ".."})
          bad-embed-dotdot (cap/validate-preflight-request {:proposal-cid sample-cid :run-id "a..b"})
          r1 (cap/build-preflight-receipt {:ok? true :run-id "det-1" :proposal-cid sample-cid :status :fixed-point-2 :rounds 2 :turns 43})
          r2 (cap/build-preflight-receipt {:ok? true :run-id "det-1" :proposal-cid sample-cid :status :fixed-point-2 :rounds 2 :turns 43})]
      (is (true? (:ok? ok)))
      (is (true? (get-in ok [:request :advisory-only?])))
      (is (= :invalid-max-review-rounds (:error bad-rounds)))
      (is (= :advisory-only-invariant-violated (:error bad-adv)))
      (is (= :invalid-proposal-cid (:error bad-cid)))
      (is (= :invalid-run-id (:error bad-slug)))
      (is (= :invalid-run-id (:error bad-dot)))
      (is (= :invalid-run-id (:error bad-dotdot)))
      (is (= :invalid-run-id (:error bad-embed-dotdot)))
      (is (= (:receipt-sha256 r1) (:receipt-sha256 r2))
          "Axiom L8: identical receipt inputs MUST produce identical canonical :receipt-sha256"))))

(deftest prop-worker-lifecycle-concurrency-and-stale-gen-test
  (testing "Generative (Rules 1/4/5): concurrency <= 1, stale/busy/invalid all emit counted :diagnose, receipts always :advisory-only? true"
    (let [valid-req {:proposal-cid sample-cid :run-id "gen-run" :max-review-rounds 2 :seed 42}
          invalid-req {:proposal-cid "bad" :run-id "gen-run" :max-review-rounds 9}
          gen-cmd (gen/one-of
                   [(gen/return {:event/type :submit-request :request valid-req})
                    (gen/return {:event/type :submit-request :request invalid-req})
                    (gen/fmap (fn [g] {:event/type :preflight-completed
                                       :generation g
                                       :result {:status :fixed-point-2 :rounds 2 :turns 40
                                                :merkle-root sample-cid :trace-cid sample-cid :summary-cid sample-cid}})
                              (gen/choose 0 6))
                    (gen/fmap (fn [g] {:event/type :preflight-failed :generation g :error :timeout})
                              (gen/choose 0 6))])
          res (tc/quick-check
               50
               (prop/for-all [cmds (gen/vector gen-cmd 1 35)]
                             (let [{:keys [ok?]}
                                   (reduce
                                    (fn [{:keys [st ok?]} ev]
                                      (let [cur-gen (:generation st)
                                            was-running? (= :running (:phase st))
                                            [st' effs] (cap/transition st ev)
                                            stale? (and (contains? ev :generation) (< (:generation ev) cur-gen))
                                            stale-diag? (some #(= :stale-generation-callback (get-in % [1 :reason])) effs)
                                            busy-diag? (some #(= :concurrency-cap-busy (get-in % [1 :reason])) effs)
                                            emits (keep (fn [[t p]] (when (= :emit t) p)) effs)
                                            all-adv? (every? #(true? (:advisory-only? %)) emits)
                                            busy-ok? (if (and (= :submit-request (:event/type ev))
                                                              was-running?
                                                              (:ok? (cap/validate-preflight-request (:request ev))))
                                                       (and busy-diag? (= :running (:phase st')))
                                                       true)]
                                        {:st st'
                                         :ok? (and ok?
                                                   all-adv?
                                                   busy-ok?
                                                   (if stale? stale-diag? true))}))
                                    {:st (cap/init-worker-state) :ok? true}
                                    cmds)]
                               ok?)))]
      (is (:pass? res) (pr-str res)))))

(deftest preflight-worker-shell-and-flag-inventory-test
  (testing "Rule 6: every flag in preflight-worker/cli-flag-inventory is documented in help-text and parsed"
    (let [help (worker/help-text)]
      (doseq [flag worker/cli-flag-inventory]
        (is (str/includes? help flag) (str "Missing flag in preflight-worker help: " flag))))
    (let [parsed (worker/parse-cli-args ["--proposal-cid" sample-cid
                                         "--run-id" "cap-smoke-1"
                                         "--no-blind-round1"
                                         "--max-review-rounds" "2"
                                         "--seed" "99"
                                         "--state-dir" "/tmp/ln"
                                         "--out-dir" "/tmp/out"
                                         "--describe"])]
      (is (= sample-cid (:proposal-cid parsed)))
      (is (= "cap-smoke-1" (:run-id parsed)))
      (is (false? (:blind-round1? parsed)))
      (is (= 2 (:max-review-rounds parsed)))
      (is (= 99 (:seed parsed)))
      (is (true? (:describe? parsed))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown flag"
                          (worker/parse-cli-args ["--bogus"]))))

  (testing "Boundary shell verifies SHA-256 CID, fails closed on :cid-mismatch, and produces canonical advisory receipt"
    (let [proposal-text "# Test Proposal\nBody."
          prop-bytes (.getBytes proposal-text "UTF-8")
          prop-cid (devnet/sha256-bytes prop-bytes)
          mock-store (reify storage/ILogStorage
                       (get-blob-by-cid [_ cid]
                         (if (= cid prop-cid)
                           {:ok? true :cid prop-cid :bytes prop-bytes}
                           {:ok? false :error :cid-mismatch}))
                       (resolve-pointer [_ _ _] {:ok? false :error :unused})
                       (read-log-range [_ _ _ _] {:ok? false :error :unused}))
          runner-called (atom false)
          ok-receipt (worker/execute-preflight-capability!
                      {:request {:proposal-cid prop-cid :run-id "cap-test-1" :max-review-rounds 2}
                       :storage-adapter mock-store
                       :runner-fn (fn [opts]
                                    (reset! runner-called true)
                                    (is (= proposal-text (:proposal-text opts)))
                                    {:status :fixed-point-2 :rounds-executed 2 :total-turns 43
                                     :merkle-root sample-cid :trace-path "/tmp/t" :summary-path "/tmp/s"})
                       :publish-fn (fn [_ path _]
                                     {:ok? true
                                      :cid (if (str/ends-with? path ".jsonl")
                                             "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                             "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")})})
          bad-called (atom false)
          bad-receipt (worker/execute-preflight-capability!
                       {:request {:proposal-cid "0000000000000000000000000000000000000000000000000000000000000000"
                                  :run-id "cap-bad-1"}
                        :storage-adapter mock-store
                        :runner-fn (fn [_] (reset! bad-called true) {})
                        :publish-fn (fn [_ _ _] {:ok? true :cid sample-cid})})]
      (is (true? @runner-called))
      (is (true? (:ok? ok-receipt)))
      (is (true? (:advisory-only? ok-receipt)))
      (is (= cap/CAPABILITY-ID (:capability/id ok-receipt)))
      (is (= 64 (count (:receipt-sha256 ok-receipt))))
      (is (false? @bad-called) "Runner MUST NOT be invoked on :cid-mismatch")
      (is (false? (:ok? bad-receipt)))
      (is (= :cid-mismatch (:error bad-receipt)))
      (is (true? (:advisory-only? bad-receipt)))))

  (testing "Axiom M1: cross-process file lock fails closed with :worker-busy when lock is already held"
    (let [lock-f (java.io.File/createTempFile "hive-preflight-lock-test-" ".lock")
          raf (java.io.RandomAccessFile. lock-f "rw")
          ch (.getChannel raf)
          held-lock (.tryLock ch)
          prop-bytes (.getBytes "# Locked Test" "UTF-8")
          prop-cid (devnet/sha256-bytes prop-bytes)
          mock-store (reify storage/ILogStorage
                       (get-blob-by-cid [_ _] {:ok? true :cid prop-cid :bytes prop-bytes})
                       (resolve-pointer [_ _ _] {:ok? false :error :unused})
                       (read-log-range [_ _ _ _] {:ok? false :error :unused}))
          runner-called (atom false)]
      (try
        (is (some? held-lock))
        (let [busy-res (worker/execute-preflight-capability!
                        {:request {:proposal-cid prop-cid :run-id "lock-test-1"}
                         :storage-adapter mock-store
                         :lock-path (.getAbsolutePath lock-f)
                         :runner-fn (fn [_] (reset! runner-called true) {})
                         :publish-fn (fn [_ _ _] {:ok? true :cid sample-cid})})]
          (is (false? @runner-called) "Runner MUST NOT run when OS file lock is held")
          (is (false? (:ok? busy-res)))
          (is (= :worker-busy (:error busy-res)))
          (is (true? (:advisory-only? busy-res))))
        (finally
          (try (.release held-lock) (catch Exception _ nil))
          (try (.close ch) (catch Exception _ nil))
          (try (.close raf) (catch Exception _ nil))
          (.delete lock-f))))

    (testing "Axiom L10: free lock acquires cleanly and sequential invocation re-acquires after release"
      (let [lock-f (java.io.File/createTempFile "hive-preflight-seq-lock-" ".lock")
            prop-bytes (.getBytes "# Sequential Lock Test" "UTF-8")
            prop-cid (devnet/sha256-bytes prop-bytes)
            mock-store (reify storage/ILogStorage
                         (get-blob-by-cid [_ _] {:ok? true :cid prop-cid :bytes prop-bytes})
                         (resolve-pointer [_ _ _] {:ok? false :error :unused})
                         (read-log-range [_ _ _ _] {:ok? false :error :unused}))
            run-once (fn [run-id]
                       (worker/execute-preflight-capability!
                        {:request {:proposal-cid prop-cid :run-id run-id}
                         :storage-adapter mock-store
                         :lock-path (.getAbsolutePath lock-f)
                         :runner-fn (fn [_] {:status :fixed-point-2 :rounds-executed 1 :total-turns 5
                                             :merkle-root sample-cid :trace-path "/tmp/t" :summary-path "/tmp/s"})
                         :publish-fn (fn [_ _ _] {:ok? true :cid sample-cid})}))]
        (try
          (let [r1 (run-once "seq-lock-1")
                r2 (run-once "seq-lock-2")]
            (is (true? (:ok? r1)))
            (is (true? (:ok? r2))))
          (finally
            (.delete lock-f)))))

    (testing "Rule 5: publish failure preserves underlying artifact-put detail in receipt"
      (let [prop-bytes (.getBytes "# Publish Fail Test" "UTF-8")
            prop-cid (devnet/sha256-bytes prop-bytes)
            mock-store (reify storage/ILogStorage
                         (get-blob-by-cid [_ _] {:ok? true :cid prop-cid :bytes prop-bytes})
                         (resolve-pointer [_ _ _] {:ok? false :error :unused})
                         (read-log-range [_ _ _ _] {:ok? false :error :unused}))
            res (worker/execute-preflight-capability!
                 {:request {:proposal-cid prop-cid :run-id "pub-fail-1"}
                  :storage-adapter mock-store
                  :runner-fn (fn [_] {:status :fixed-point-2 :rounds-executed 1 :total-turns 5
                                      :merkle-root sample-cid :trace-path "/tmp/t" :summary-path "/tmp/s"})
                  :publish-fn (fn [_ _ _] {:ok? false :error :artifact-put-failed :detail {:status 403}})})]
        (is (false? (:ok? res)))
        (is (= :artifact-publish-failed (:error res)))
        (is (= 403 (get-in res [:publish-detail :trace :detail :status])))))))
