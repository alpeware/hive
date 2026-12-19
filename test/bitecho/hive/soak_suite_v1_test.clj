(ns bitecho.hive.soak-suite-v1-test
  "Unit + mock-boundary tests for `bitecho.hive.scenarios.soak-suite-v1`."
  (:require [bitecho.hive.scenarios.soak-suite-v1 :as suite]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest soak-suite-v1-green-and-injected-403-ratchet-test
  (testing "Track A + Track B pass under healthy mocks, and injected HTTP 403 (lumen-0198) blocks promotion"
    (let [mock-exec (fn [& args]
                      (cond
                        (some #{"--require-pqc=0" "--local-only=0" "--autonomous=0"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc" "--after-cursor"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (some #{"--help"} args)
                        {:exit 0 :out "{\"ok\":true,\"help\":true,\"flags\":[\"--sync\",\"--local-only\",\"--cursor\"]}"}
                        (= "identity" (first args)) {:exit 0 :out "{\"ok\":true,\"pubkey\":\"abcd\"}"}
                        :else {:exit 0 :out "{}"}))
          mock-get (fn [url _]
                     (cond
                       (str/ends-with? url "/config/devnet/canary.edn")
                       {:ok? true :status 200 :body "{:light-node-cid \"3a0409a1\"}"}
                       (str/ends-with? url "/app/")
                       {:ok? true :status 200 :body "<script type=\"module\" src=\"./chat.js\" integrity=\"sha384-abc\"></script>"}
                       :else
                       {:ok? true :status 200 :body "{\"finalized_epoch\":306700,\"stalled\":false,\"latency\":{\"state_save_latency_ms\":{\"p95\":0},\"event_loop_lag_ms\":{\"p95\":5}},\"memory\":{\"heap_used_bytes\":44000000}}"}))
          ok-head (fn [_ _] {:ok? true :status 200})
          bad-head (fn [_ _] {:ok? false :status 403})
          green (suite/run-soak-suite-v1!
                 {:mode :devnet
                  :touched-paths ["src/bitecho/light_node/args.cljc"
                                  "src/bitecho/full_node_main.cljs"
                                  "resources/public/chat.js"]
                  :exec-fn mock-exec
                  :http-get-fn mock-get
                  :http-head-fn ok-head
                  :twin-review {:status :pass :personas 3}
                  :elapsed-min 20
                  :elapsed-epochs 120})
          red-403 (suite/run-soak-suite-v1!
                   {:mode :devnet
                    :touched-paths ["src/bitecho/core/infra.cljc"]
                    :exec-fn mock-exec
                    :http-get-fn mock-get
                    :http-head-fn bad-head
                    :twin-review {:status :pass :personas 3}
                    :elapsed-min 60
                    :elapsed-epochs 300})]
      (is (= :pass (get-in green [:scenario-results :s-cli-strict :status])))
      (is (= :pass (get-in green [:scenario-results :s-canary-acl :status])))
      (is (= :pass (get-in green [:scenario-results :s-onboard-welcome :status])))
      (is (= :pass (get-in green [:scenario-results :s-validator-sc4 :status])))
      (is (= :pass (get-in green [:scenario-results :s-storage-sync :status])))
      (is (= :pass (get-in green [:scenario-results :s-e2ee-browser :status])))
      (is (= :pass (get-in green [:scenario-results :s-upd-cursor-continuity :status])))
      (is (true? (get-in green [:decision :promote?])))
      (is (= 1.0 (get-in green [:decision :diff-coverage])))
      (is (= 15 (get-in green [:decision :soak-floor-min])))
      (is (= :fail (get-in red-403 [:scenario-results :s-canary-acl :status])))
      (is (false? (get-in red-403 [:decision :promote?])))
      (is (some #{:s-canary-acl} (get-in red-403 [:decision :failed-scenarios]))))))

(deftest soak-suite-v1-2-snake-case-sc4-and-multi-relay-steward-test
  (testing "v1.2 L1/L2: snake_case fsync_failed/double_vote trigger rollback; :ops-steward fails when any follower relay is degraded"
    (let [snake-get (fn [url _]
                      (cond
                        (str/ends-with? url "/config/devnet/canary.edn")
                        {:ok? true :status 200 :body "{:light-node-cid \"3a0409a1\"}"}
                        (str/ends-with? url "/app/")
                        {:ok? true :status 200 :body "<script src=\"./chat.js\" integrity=\"sha384-xyz\"></script>"}
                        :else
                        {:ok? true :status 200 :body "{\"finalized_epoch\":306900,\"stalled\":false,\"diagnostics\":{\"fsync_failed\":1,\"double_vote\":0},\"latency\":{\"state_save_latency_ms\":{\"p95\":0},\"event_loop_lag_ms\":{\"p95\":5}},\"memory\":{\"heap-used-bytes\":44000000}}"}))
          degraded-follower-get (fn [url _]
                                  (if (str/includes? url "ns2.bitecho.org")
                                    {:ok? false :status 503 :body "down"}
                                    {:ok? true :status 200 :body "{\"finalized_epoch\":306900}"}))
          mock-exec (fn [& args]
                      (cond
                        (some #{"--require-pqc=0" "--require-pqc=garbage" "--autonomous=0" "--local-only=0"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc" "--after-cursor"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (or (some #{"--help"} args) (= "help" (first args)))
                        {:exit 0 :out "{\"ok\":true,\"help\":true,\"flags\":[\"--sync\",\"--local-only\",\"--cursor\"],\"example\":\"bitecho.org/welcome-01\"}"}
                        (= "identity" (first args))
                        {:exit 0 :out "{\"ok\":true,\"pubkey\":\"abcd\"}"}
                        :else {:exit 0 :out "{}"}))
          red-snake (suite/run-soak-suite-v1!
                     {:mode :devnet
                      :touched-paths ["src/bitecho/light_node/args.cljc"]
                      :exec-fn mock-exec
                      :http-get-fn snake-get
                      :http-head-fn (fn [_ _] {:ok? true :status 200})
                      :twin-review {:status :pass :personas 3}
                      :elapsed-min 20
                      :elapsed-epochs 120})
          twins-degraded (suite/run-track-c-twin-personas
                          {:exec-fn mock-exec
                           :http-get-fn degraded-follower-get})]
      (is (= 3 (get-in red-snake [:fleet-telemetry :telemetry :sc4-errors])))
      (is (true? (get-in red-snake [:decision :rollback-recommended?])))
      (is (false? (get-in red-snake [:decision :promote?])))
      (is (= :fail (:status twins-degraded)))
      (is (false? (get-in twins-degraded [:persona-results :ops-steward :ok?])))
      (is (some #{:ops-steward-statusz-failed} (:findings twins-degraded))))))

(deftest soak-suite-v1-1-real-sc4-diag-and-track-c-twins-test
  (testing "v1.1 L1/L2/M1: real sc4 diagnostics trigger rollback, portable default bin, and Track C 3-persona twins pass"
    (let [sc4-get (fn [url _]
                    (if (str/ends-with? url "/config/devnet/canary.edn")
                      {:ok? true :status 200 :body "{:light-node-cid \"3a0409a1\"}"}
                      {:ok? true :status 200 :body "{\"finalized_epoch\":306800,\"stalled\":false,\"diagnostics\":{\"sc4-vote-persist-failed\":1},\"latency\":{\"state_save_latency_ms\":{\"p95\":0},\"event_loop_lag_ms\":{\"p95\":5}},\"memory\":{\"heap-used-bytes\":44000000}}"}))
          mock-exec (fn [& args]
                      (cond
                        (some #{"--require-pqc=0" "--require-pqc=garbage" "--autonomous=0" "--local-only=0"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc" "--after-cursor"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (or (some #{"--help"} args) (= "help" (first args)))
                        {:exit 0 :out "{\"ok\":true,\"help\":true,\"flags\":[\"--sync\",\"--local-only\",\"--cursor\"],\"example\":\"bitecho.org/welcome-01\"}"}
                        (= "identity" (first args))
                        {:exit 0 :out "{\"ok\":true,\"pubkey\":\"abcd\"}"}
                        :else {:exit 0 :out "{}"}))
          red-sc4 (suite/run-soak-suite-v1!
                   {:mode :devnet
                    :touched-paths ["src/bitecho/shell/light_node_shared.cljc"]
                    :exec-fn mock-exec
                    :http-get-fn sc4-get
                    :http-head-fn (fn [_ _] {:ok? true :status 200})
                    :twin-review {:status :pass :personas 3}
                    :elapsed-min 60
                    :elapsed-epochs 300})
          twins (suite/run-track-c-twin-personas
                 {:exec-fn mock-exec
                  :http-get-fn sc4-get})]
      (is (pos? (get-in red-sc4 [:fleet-telemetry :telemetry :sc4-errors])))
      (is (false? (get-in red-sc4 [:decision :promote?])))
      (is (true? (get-in red-sc4 [:decision :rollback-recommended?])))
      (is (some #{:s-storage-sync} (get-in red-sc4 [:decision :required-scenarios])))
      (is (= :pass (:status twins)))
      (is (= 3 (:personas twins)))
      (is (string? (suite/default-light-node-bin))))))
