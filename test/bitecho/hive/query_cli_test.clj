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
      (is (= 1 (count (:entries rng)))))))
