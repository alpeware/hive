(ns bitecho.hive.soak-suite-v1-test
  "Unit + mock-boundary tests for `bitecho.hive.scenarios.soak-suite-v1`."
  (:require [bitecho.hive.scenarios.soak-suite-v1 :as suite]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest soak-suite-v1-green-and-injected-403-ratchet-test
  (testing "Track A + Track B pass under healthy mocks, and injected HTTP 403 (lumen-0198) blocks promotion"
    (let [mock-exec (fn [& args]
                      (cond
                        (some #{"--require-pqc=0"} args) {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc"} args) {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (some #{"--help"} args) {:exit 0 :out "{\"ok\":true,\"help\":true}"}
                        (= "identity" (first args)) {:exit 0 :out "{\"ok\":true,\"pubkey\":\"abcd\"}"}
                        :else {:exit 0 :out "{}"}))
          mock-get (fn [url _]
                     (if (str/ends-with? url "/config/devnet/canary.edn")
                       {:ok? true :status 200 :body "{:light-node-cid \"3a0409a1\"}"}
                       {:ok? true :status 200 :body "{\"finalized_epoch\":306700,\"stalled\":false,\"latency\":{\"state_save_latency_ms\":{\"p95\":0},\"event_loop_lag_ms\":{\"p95\":5}},\"memory\":{\"heap_used_bytes\":44000000}}"}))
          ok-head (fn [_ _] {:ok? true :status 200})
          bad-head (fn [_ _] {:ok? false :status 403})
          green (suite/run-soak-suite-v1!
                 {:mode :devnet
                  :touched-paths ["src/bitecho/light_node/args.cljc"]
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
      (is (true? (get-in green [:decision :promote?])))
      (is (= 15 (get-in green [:decision :soak-floor-min])))
      (is (= :fail (get-in red-403 [:scenario-results :s-canary-acl :status])))
      (is (false? (get-in red-403 [:decision :promote?])))
      (is (some #{:s-canary-acl} (get-in red-403 [:decision :failed-scenarios]))))))

(deftest soak-suite-v1-1-real-sc4-diag-and-track-c-twins-test
  (testing "v1.1 L1/L2/M1: real sc4 diagnostics trigger rollback, portable default bin, and Track C 3-persona twins pass"
    (let [sc4-get (fn [url _]
                    (if (str/ends-with? url "/config/devnet/canary.edn")
                      {:ok? true :status 200 :body "{:light-node-cid \"3a0409a1\"}"}
                      {:ok? true :status 200 :body "{\"finalized_epoch\":306800,\"stalled\":false,\"diagnostics\":{\"sc4-vote-persist-failed\":1},\"latency\":{\"state_save_latency_ms\":{\"p95\":0},\"event_loop_lag_ms\":{\"p95\":5}},\"memory\":{\"heap-used-bytes\":44000000}}"}))
          mock-exec (fn [& args]
                      (cond
                        (some #{"--require-pqc=0" "--require-pqc=garbage" "--Autonomous=0"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (or (some #{"--help"} args) (= "help" (first args)))
                        {:exit 0 :out "{\"ok\":true,\"help\":true,\"example\":\"bitecho.org/welcome-01\"}"}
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
