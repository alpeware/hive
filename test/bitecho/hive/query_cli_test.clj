(ns bitecho.hive.query-cli-test
  "Strict-TDD CLI flag-inventory (AGENTS.md Rule 6) & end-to-end Trace v2 query tests
   for `bitecho.hive.query-cli` (`clojure -M:query`)."
  (:require [bitecho.hive.devnet-storage :as devnet]
            [bitecho.hive.query-cli :as qcli]
            [clj-datalog.storage :as storage]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest query-cli-flag-inventory-test
  (testing "Rule 6: every flag in query-cli/cli-flag-inventory is documented in help-text and parsed"
    (let [help (qcli/help-text)]
      (doseq [flag qcli/cli-flag-inventory]
        (is (str/includes? help flag) (str "Missing flag in query-cli help: " flag))))
    (let [parsed (qcli/parse-cli-args ["--trace-file" "/tmp/t1.jsonl"
                                       "--trace-dir" "/tmp/dir"
                                       "--devnet-pointer" "bitecho.org/dev:traces/run-1.jsonl"
                                       "--devnet-cid" "abc123"
                                       "--state-dir" "/tmp/light-node"
                                       "--edn" "[:find ?e :where [?e :entity/type :trace/episode]]"
                                       "--max-steps" "50000"
                                       "--timeout-ms" "2000"
                                       "--allow-partial"
                                       "--allow-full-scan"])]
      (is (= ["/tmp/t1.jsonl"] (:trace-files parsed)))
      (is (= "/tmp/dir" (:trace-dir parsed)))
      (is (= ["bitecho.org/dev:traces/run-1.jsonl"] (:devnet-pointers parsed)))
      (is (= ["abc123"] (:devnet-cids parsed)))
      (is (= "/tmp/light-node" (:state-dir parsed)))
      (is (string? (:query-edn parsed)))
      (is (= 50000 (:max-steps parsed)))
      (is (= 2000 (:timeout-ms parsed)))
      (is (true? (:allow-partial? parsed)))
      (is (true? (:allow-full-scan? parsed))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Unknown flag"
                          (qcli/parse-cli-args ["--bogus-flag"])))))

(deftest bitecho-devnet-storage-adapter-test
  (testing "HIVE-BIP-002 Step 1: BitechoDevnetStorage verifies SHA-256 CIDs and resolves pointers via ILogStorage"
    (let [payload "{\"episode_id\":\"ep-live\",\"turn_seq\":1,\"round\":1,\"stage\":\"consent-round\",\"agent_id\":\"simon\",\"model_selector\":\"opus\",\"latency_ms\":50.0,\"action_structured\":{\"verb\":\"consent\"}}\n"
          hex (apply str (map #(format "%02x" (bit-and (int %) 0xFF)) (.getBytes payload "UTF-8")))
          cid (devnet/sha256-utf8 payload)
          fake-exec (fn [cmd]
                      (cond
                        (some #{"--cid"} cmd)
                        {:exit 0 :out (json/write-str {:ok true :cid cid :hex hex}) :err ""}

                        (some #{"--path"} cmd)
                        {:exit 0 :out (json/write-str {:ok true :cid cid :seq 1 :authority "auth-hex" :hex hex
                                                       :pointer {:target cid :seq 1 :authority "auth-hex" :sig "sig-hex"}}) :err ""}

                        :else {:exit 1 :out "" :err "unknown"}))
          store (devnet/make-devnet-storage {:state-dir "/tmp/mock" :exec-fn fake-exec :allow-https-fallback? false})
          blob-ok (storage/get-blob-by-cid store cid)
          blob-bad (storage/get-blob-by-cid store "0000000000000000000000000000000000000000000000000000000000000000")
          ptr (storage/resolve-pointer store "bitecho.org/dev" "traces/ep-live.jsonl")
          rng (storage/read-log-range store "bitecho.org/dev:traces/ep-live.jsonl" 1 10)]
      (is (true? (:ok? blob-ok)))
      (is (= cid (:cid blob-ok)))
      (is (false? (:ok? blob-bad)))
      (is (= :cid-mismatch (:error blob-bad)))
      (is (true? (:ok? ptr)))
      (is (= cid (:target-cid ptr)))
      (is (true? (:ok? rng)))
      (is (= 1 (count (:entries rng))))))

  (testing "Axiom L1/L2/L3/L4 regressions: nil target-cid fails closed, binary-safe curl --output + --max-time, missing :turn_seq rejected, make-trace-storage alias"
    (is (= devnet/make-devnet-storage devnet/make-trace-storage)
        "Axiom L4: make-trace-storage alias matches BIP §1.3 BitechoTraceStorage")
    ;; L1: resolve-pointer with neither :target nor :cid MUST fail closed
    (let [nil-target-exec (fn [_cmd] {:exit 0 :out (json/write-str {:ok true :pointer {}}) :err ""})
          store-l1 (devnet/make-trace-storage {:state-dir "/tmp/mock" :exec-fn nil-target-exec :allow-https-fallback? false})
          res-l1 (storage/resolve-pointer store-l1 "bitecho.org/dev" "traces/empty.jsonl")]
      (is (false? (:ok? res-l1)))
      (is (= :missing-pointer-target (:error res-l1))))
    ;; L2: binary-safe HTTPS fallback using curl --max-time and --output <tmp> with non-UTF-8 bytes
    (let [raw-bin (byte-array [(unchecked-byte 0xFF) (unchecked-byte 0xFE) (unchecked-byte 0x00) (unchecked-byte 0x80)])
          bin-cid (devnet/sha256-bytes raw-bin)
          seen-curl-cmd (atom nil)
          bin-exec (fn [cmd]
                     (if (= "curl" (first cmd))
                       (let [out-idx (.indexOf ^java.util.List cmd "--output")
                             out-path (nth cmd (inc out-idx))]
                         (reset! seen-curl-cmd cmd)
                         (java.nio.file.Files/write (.toPath (java.io.File. ^String out-path)) raw-bin
                                                    (into-array java.nio.file.OpenOption []))
                         {:exit 0 :out "" :err ""})
                       {:exit 1 :out "" :err "ctl miss"}))
          store-l2 (devnet/make-devnet-storage {:state-dir "/tmp/mock"
                                                :exec-fn bin-exec
                                                :allow-https-fallback? true
                                                :fetch-timeout-sec 15})
          res-l2 (storage/get-blob-by-cid store-l2 bin-cid)]
      (is (true? (:ok? res-l2)))
      (is (= bin-cid (:cid res-l2)))
      (is (some #{"--max-time"} @seen-curl-cmd))
      (is (some #{"15"} @seen-curl-cmd))
      (is (some #{"--output"} @seen-curl-cmd)))
    ;; L3: read-log-range rejects turns missing :turn_seq instead of synthesizing (inc idx)
    (let [bad-jsonl "{\"episode_id\":\"ep-bad\",\"round\":1}\n"
          bad-hex (apply str (map #(format "%02x" (bit-and (int %) 0xFF)) (.getBytes bad-jsonl "UTF-8")))
          bad-cid (devnet/sha256-utf8 bad-jsonl)
          bad-exec (fn [_cmd]
                     {:exit 0
                      :out (json/write-str {:ok true :cid bad-cid :hex bad-hex
                                            :pointer {:target bad-cid :seq 1}})
                      :err ""})
          store-l3 (devnet/make-devnet-storage {:state-dir "/tmp/mock" :exec-fn bad-exec :allow-https-fallback? false})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"missing required integer :turn_seq"
                            (storage/read-log-range store-l3 "bitecho.org/dev:traces/bad.jsonl" 1 10))))))
