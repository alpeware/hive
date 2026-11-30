(ns bitecho.hive.query-cli-test
  "Strict-TDD CLI flag-inventory (AGENTS.md Rule 6) & end-to-end Trace v2 query tests
   for `bitecho.hive.query-cli` (`clojure -M:query`)."
  (:require [bitecho.hive.query-cli :as qcli]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest query-cli-flag-inventory-test
  (testing "Rule 6: every flag in query-cli/cli-flag-inventory is documented in help-text and parsed"
    (let [help (qcli/help-text)]
      (doseq [flag qcli/cli-flag-inventory]
        (is (str/includes? help flag) (str "Missing flag in query-cli help: " flag))))
    (let [parsed (qcli/parse-cli-args ["--trace-file" "/tmp/t1.jsonl"
                                       "--trace-dir" "/tmp/dir"
                                       "--edn" "[:find ?e :where [?e :entity/type :trace/episode]]"
                                       "--max-steps" "50000"
                                       "--timeout-ms" "2000"
                                       "--allow-partial"])]
      (is (= ["/tmp/t1.jsonl"] (:trace-files parsed)))
      (is (= "/tmp/dir" (:trace-dir parsed)))
      (is (string? (:query-edn parsed)))
      (is (= 50000 (:max-steps parsed)))
      (is (= 2000 (:timeout-ms parsed)))
      (is (true? (:allow-partial? parsed))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Unknown flag"
                          (qcli/parse-cli-args ["--bogus-flag"])))))
