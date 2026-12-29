(ns bitecho.hive.bip059-live-integration-test
  "Deterministic unit tests for the thin `bip059-live-integration` boundary shell
   using injectable HTTP/exec stubs (zero external network or filesystem dependency)."
  (:require [bitecho.hive.scenarios.bip059-live-integration :as runner]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- mock-statusz
  [epoch & [{:keys [emit-on? lag-p95-ms] :or {emit-on? false lag-p95-ms 12.0}}]]
  (json/write-str
   {"finalized_epoch" epoch
    "version" "0.23.28"
    "stalled" false
    "latency" {"state_save_latency_ms" {"p95" 4.0}
               "event_loop_lag_ms" {"p95" lag-p95-ms}}
    "memory" {"heap-used-bytes" 52428800}
    "security_flags" {"subnet_id" "bitecho.org/infra"
                      "require_pqc" true
                      "require_pqc_validator_qc" true
                      "validator_pqc_qc_ready" true}
    "envelope_v2" {"read_enabled" true
                   "emit_enabled" emit-on?
                   "pin_enforce" false
                   "pin_persist" false
                   "tx_v2" 0}
    "diagnostics" {"runtime" {"diagnostics-counts" {}}}}))

(deftest live-int-1-fleet-parity-pass-and-hold-fail-test
  (testing "LIVE-INT-1 passes when 3/3 relays are healthy, skew <= 2, and holds OFF"
    (let [get-fn (fn [url _]
                   (cond
                     (str/ends-with? url "/healthz") {:ok? true :status 200 :body "{\"ok\":true}"}
                     (str/includes? url "ns1") {:ok? true :status 200 :body (mock-statusz 332300)}
                     (str/includes? url "ns2") {:ok? true :status 200 :body (mock-statusz 332301)}
                     :else {:ok? true :status 200 :body (mock-statusz 332300)}))
          r (runner/run-live-int-1-fleet-parity {:http-get-fn get-fn})]
      (is (= :pass (:status r)))
      (is (= 1 (get-in r [:details :epoch-skew])))
      (is (empty? (get-in r [:details :hard-hold-violations])))))
  (testing "LIVE-INT-1 fails closed when any relay flips envelope_v2 emit_enabled=true"
    (let [get-fn (fn [url _]
                   (cond
                     (str/ends-with? url "/healthz") {:ok? true :status 200 :body "{\"ok\":true}"}
                     (str/includes? url "ns1") {:ok? true :status 200 :body (mock-statusz 332300 {:emit-on? true})}
                     :else {:ok? true :status 200 :body (mock-statusz 332300)}))
          r (runner/run-live-int-1-fleet-parity {:http-get-fn get-fn})]
      (is (= :fail (:status r)))
      (is (= [:envelope-v2-emit-enabled] (get-in r [:details :hard-hold-violations])))))
  (testing "Wave 15B 2-sample lag gate: isolated 1-tick blip passes with counted suppression; sustained breach fails closed (Axiom 2971)"
    (let [ns3-calls (atom 0)
          blip-get (fn [url _]
                     (cond
                       (str/ends-with? url "/healthz") {:ok? true :status 200 :body "{\"ok\":true}"}
                       (str/includes? url "ns3")
                       (let [n (swap! ns3-calls inc)]
                         {:ok? true :status 200 :body (mock-statusz 332300 {:lag-p95-ms (if (= 1 n) 135.0 18.0)})})
                       :else {:ok? true :status 200 :body (mock-statusz 332300)}))
          r-blip (runner/run-live-int-1-fleet-parity {:http-get-fn blip-get :sleep-fn (fn [_] nil)})
          sustained-get (fn [url _]
                          (cond
                            (str/ends-with? url "/healthz") {:ok? true :status 200 :body "{\"ok\":true}"}
                            (str/includes? url "ns3")
                            {:ok? true :status 200 :body (mock-statusz 332300 {:lag-p95-ms 142.0})}
                            :else {:ok? true :status 200 :body (mock-statusz 332300)}))
          r-sustained (runner/run-live-int-1-fleet-parity {:http-get-fn sustained-get :sleep-fn (fn [_] nil)})]
      (is (= 2 @ns3-calls))
      (is (= :pass (:status r-blip)))
      (is (= 1 (count (filter :lag-blip-suppressed? (get-in r-blip [:details :samples])))))
      (is (= :fail (:status r-sustained)))
      (is (some #{:event-loop-lag-p95-exceeded} (get-in r-sustained [:details :telemetry-breaches])))))
  (testing "INC-2026-12-29: LIVE-INT-1 enforces /relay/v1/chain-state >= 4/6 unique validator snapshot quorum when :min-snapshot-quorum is set"
    (let [mk-snaps (fn [n]
                     (json/write-str
                      {"ok" true
                       "snapshots" (mapv (fn [i] {"validator-pubkey" (str "pk-val-" i) "finalized-epoch" 20339})
                                         (range n))}))
          ok-get (fn [url _]
                   (cond
                     (str/ends-with? url "/healthz") {:ok? true :status 200 :body "{\"ok\":true}"}
                     (str/includes? url "/relay/v1/chain-state") {:ok? true :status 200 :body (mk-snaps 5)}
                     :else {:ok? true :status 200 :body (mock-statusz 332300)}))
          bad-get (fn [url _]
                    (cond
                      (str/ends-with? url "/healthz") {:ok? true :status 200 :body "{\"ok\":true}"}
                      (str/includes? url "/relay/v1/chain-state")
                      {:ok? true :status 200 :body (mk-snaps (if (str/includes? url "ns2") 2 5))}
                      :else {:ok? true :status 200 :body (mock-statusz 332300)}))
          r-ok (runner/run-live-int-1-fleet-parity {:http-get-fn ok-get :min-snapshot-quorum 4})
          r-bad (runner/run-live-int-1-fleet-parity {:http-get-fn bad-get :min-snapshot-quorum 4})]
      (is (= :pass (:status r-ok)))
      (is (empty? (get-in r-ok [:details :snapshot-quorum-failures])))
      (is (= :fail (:status r-bad)))
      (is (some #{:insufficient-snapshot-quorum} (get-in r-bad [:details :issues])))
      (is (= [{:relay "https://ns2.bitecho.org" :count 2 :required 4}]
             (get-in r-bad [:details :snapshot-quorum-failures]))))))

(deftest live-int-4-envelope-v2-relay-adversarial-test
  (testing "LIVE-INT-4 passes when live signed ML-DSA-65 v2 succeeds and all 6 adversarial probes reject (< 500)"
    (let [calls (atom 0)
          get-fn (fn [_ _]
                   (let [n (swap! calls inc)]
                     {:ok? true :status 200 :body (mock-statusz (+ 332300 n))}))
          post-calls (atom 0)
          post-fn (fn [_ _ _ _]
                    (let [n (swap! post-calls inc)]
                      (if (= n 1)
                        {:ok? true :status 200 :body "{\"ok\":true,\"req_id\":\"r1\"}"}
                        {:ok? false :status 400 :body "{\"ok\":false,\"error\":\"rejected\"}"})))
          r (runner/run-live-int-4-envelope-v2-relay {:http-get-fn get-fn :http-post-fn post-fn})]
      (is (= :pass (:status r)))
      (is (= 7 @post-calls))
      (is (true? (get-in r [:details :adversarial :ok?]))))))

(deftest live-int-5-cli-and-cursor-test
  (testing "LIVE-INT-5 passes when all 6 negative CLI cases exit 1, status matches sha, and wait-event exits 0"
    (let [sha "959dc453351a1888d345c4aad5b4874c958d49b94f839ccf55faf59006e8a704"
          exec-fn (fn [& args]
                    (let [av (vec args)]
                      (cond
                        (some #{"--require-pqc=0" "--envelope-v2-emit=yes" "fasle" "-5" "--after-cursor" "--autonomous=0"} av)
                        {:exit 1 :out "invalid-cli-flag" :err ""}
                        (some #{"status"} av)
                        {:exit 0 :out (json/write-str {"ok" true "connected" true "phase" "open" "binary_sha256" sha}) :err ""}
                        (some #{"wait" "wait-event"} av)
                        {:exit 0 :out "{\"ok\":true,\"cursor\":10}" :err ""}
                        :else {:exit 1 :out "" :err "unexpected"})))
          r (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                   :state-dir "/tmp/fake"
                                                   :expected-binary-sha256 sha
                                                   :exec-fn exec-fn})]
      (is (= :pass (:status r)))
      (is (true? (get-in r [:details :bin-match?])))))
  (testing "LIVE-INT-5 fails closed when ctl status security_flags reports env2_emit=true"
    (let [sha "959dc453351a1888d345c4aad5b4874c958d49b94f839ccf55faf59006e8a704"
          exec-fn (fn [& args]
                    (let [av (vec args)]
                      (cond
                        (some #{"--require-pqc=0" "--envelope-v2-emit=yes" "fasle" "-5" "--after-cursor" "--autonomous=0"} av)
                        {:exit 1 :out "invalid-cli-flag" :err ""}
                        (some #{"status"} av)
                        {:exit 0 :out (json/write-str {"ok" true "connected" true "phase" "open" "binary_sha256" sha
                                                       "security_flags" {"env2_read" true "env2_emit" true
                                                                         "env2_pin_enforce" false "env2_pin_persist" false}}) :err ""}
                        (some #{"wait" "wait-event"} av)
                        {:exit 0 :out "{\"ok\":true,\"cursor\":10}" :err ""}
                        :else {:exit 1 :out "" :err "unexpected"})))
          r (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                   :state-dir "/tmp/fake"
                                                   :expected-binary-sha256 sha
                                                   :exec-fn exec-fn})]
      (is (= :fail (:status r)))
      (is (false? (get-in r [:details :sf-holds-ok?]))))
    (let [sha "959dc453351a1888d345c4aad5b4874c958d49b94f839ccf55faf59006e8a704"
          exec-fn (fn [& args]
                    (let [av (vec args)]
                      (cond
                        (some #{"--require-pqc=0" "--envelope-v2-emit=yes" "fasle" "-5" "--after-cursor" "--autonomous=0"} av)
                        {:exit 1 :out "invalid-cli-flag" :err ""}
                        (some #{"status"} av)
                        {:exit 0 :out (json/write-str {"ok" true "connected" true "phase" "open" "binary_sha256" sha
                                                       "security_flags" {"env2_read" true "env2_emit" true
                                                                         "env2_pin_enforce" false "env2_pin_persist" false}}) :err ""}
                        (some #{"wait" "wait-event"} av)
                        {:exit 0 :out "{\"ok\":true,\"cursor\":10}" :err ""}
                        :else {:exit 1 :out "" :err "unexpected"})))
          r-expect (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                          :state-dir "/tmp/fake"
                                                          :expected-binary-sha256 sha
                                                          :expect-env2-emit? true
                                                          :exec-fn exec-fn})]
      (is (= :pass (:status r-expect)))
      (is (true? (get-in r-expect [:details :sf-holds-ok?])))))
  (testing "LIVE-INT-5 --expect-env2-pin-persist opt-in accepts pin_persist=true while strictly failing closed on pin_enforce=true"
    (let [sha "959dc453351a1888d345c4aad5b4874c958d49b94f839ccf55faf59006e8a704"
          mk-exec (fn [pin-per? pin-enf?]
                    (fn [& args]
                      (let [av (vec args)]
                        (cond
                          (some #{"--require-pqc=0" "--envelope-v2-emit=yes" "fasle" "-5" "--after-cursor" "--autonomous=0"} av)
                          {:exit 1 :out "invalid-cli-flag" :err ""}
                          (some #{"status"} av)
                          {:exit 0 :out (json/write-str {"ok" true "connected" true "phase" "open" "binary_sha256" sha
                                                         "security_flags" {"env2_read" true "env2_emit" true
                                                                           "env2_pin_enforce" pin-enf? "env2_pin_persist" pin-per?}}) :err ""}
                          (some #{"wait" "wait-event"} av)
                          {:exit 0 :out "{\"ok\":true,\"cursor\":10}" :err ""}
                          :else {:exit 1 :out "" :err "unexpected"}))))
          r-default-rejects (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                                   :state-dir "/tmp/fake"
                                                                   :expected-binary-sha256 sha
                                                                   :expect-env2-emit? true
                                                                   :exec-fn (mk-exec true false)})
          r-optin-pass (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                              :state-dir "/tmp/fake"
                                                              :expected-binary-sha256 sha
                                                              :expect-env2-emit? true
                                                              :expect-env2-pin-persist? true
                                                              :exec-fn (mk-exec true false)})
          r-enforce-blocked (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                                   :state-dir "/tmp/fake"
                                                                   :expected-binary-sha256 sha
                                                                   :expect-env2-emit? true
                                                                   :expect-env2-pin-persist? true
                                                                   :exec-fn (mk-exec true true)})]
      (is (= :fail (:status r-default-rejects)))
      (is (false? (get-in r-default-rejects [:details :sf-holds-ok?])))
      (is (= :pass (:status r-optin-pass)))
      (is (true? (get-in r-optin-pass [:details :sf-holds-ok?])))
      (is (= :fail (:status r-enforce-blocked)))
      (is (false? (get-in r-enforce-blocked [:details :sf-holds-ok?]))))))

(deftest live-int-1-production-ns1-statusz-shape-test
  (testing "parse-statusz-sample merges security_flags policy booleans with envelope_v2 env2_tx_count (live ns1 shape)"
    (let [mk-live (fn [emit-on? tx-count]
                    (json/write-str
                     {"finalized_epoch" 345829
                      "version" "0.23.28"
                      "stalled" false
                      "latency" {"state_save_latency_ms" {"p95" 0.0}
                                 "event_loop_lag_ms" {"p95" 18.0}}
                      "memory" {"heap-used-bytes" 51000000}
                      "security_flags" {"subnet_id" "bitecho.org/infra"
                                        "require_pqc" true
                                        "require_pqc_validator_qc" true
                                        "validator_pqc_qc_ready" true
                                        "env2_read" true
                                        "env2_emit" emit-on?
                                        "env2_pin_enforce" false
                                        "env2_pin_persist" false
                                        "env2_pin_status" "unwired-disabled"}
                      "envelope_v2" {"env2_tx_count" tx-count
                                     "env2_rx_count" 4
                                     "env2_fallback_v1_count" 0
                                     "env2_rejected_count" 0}
                      "diagnostics" {"runtime" {"diagnostics-counts" {}}}}))
          get-default-off (fn [url _]
                            (if (str/ends-with? url "/healthz")
                              {:ok? true :status 200 :body "{\"ok\":true}"}
                              {:ok? true :status 200 :body (mk-live false 0)}))
          get-flipped (fn [url _]
                        (if (str/ends-with? url "/healthz")
                          {:ok? true :status 200 :body "{\"ok\":true}"}
                          {:ok? true :status 200 :body (mk-live true 7)}))
          r-off (runner/run-live-int-1-fleet-parity {:http-get-fn get-default-off})
          r-flip-blocked (runner/run-live-int-1-fleet-parity {:http-get-fn get-flipped})
          r-flip-expected (runner/run-live-int-1-fleet-parity {:http-get-fn get-flipped :expect-env2-emit? true})]
      (is (= :pass (:status r-off)))
      (is (true? (get-in r-off [:details :samples 0 :envelope-v2 :read-enabled?])))
      (is (= :fail (:status r-flip-blocked)))
      (is (some #{:envelope-v2-emit-enabled} (get-in r-flip-blocked [:details :hard-hold-violations])))
      (is (some #{:envelope-v2-tx-nonzero} (get-in r-flip-blocked [:details :hard-hold-violations])))
      (is (= :pass (:status r-flip-expected)))
      (is (= 7 (get-in r-flip-expected [:details :samples 0 :envelope-v2 :tx-v2]))))))

(deftest live-int-cli-flag-inventory-and-fleet-pin-persist-opt-in-test
  (testing "Rule 6 CLI flag inventory covers all LIVE-INT opt-in flags and Gate 2/Gate 3/Gate 4 opt-ins fail closed without explicit flags"
    (is (= ["--require-env2-positive"
            "--expect-env2-emit"
            "--expect-env2-pin-persist"
            "--expect-fleet-env2-pin-persist"
            "--expect-env2-pin-enforce"
            "--expect-fleet-env2-pin-enforce"
            "--expect-fleet-pre-auth-cookie-enforce"
            "--expect-fleet-cell-shadow-read-only"
            "--expect-fleet-cell-shadow-active-cutover"]
           runner/cli-flag-inventory))
    (let [mk-body (fn [pin-per? pin-enf?]
                    (json/write-str
                     {"finalized_epoch" 358600
                      "version" "0.23.28"
                      "stalled" false
                      "latency" {"state_save_latency_ms" {"p95" 0.0}
                                 "event_loop_lag_ms" {"p95" 12.0}}
                      "memory" {"heap-used-bytes" 48000000}
                      "security_flags" {"subnet_id" "bitecho.org/infra"
                                        "require_pqc" true
                                        "require_pqc_validator_qc" true
                                        "validator_pqc_qc_ready" true
                                        "env2_read" true
                                        "env2_emit" true
                                        "env2_pin_enforce" pin-enf?
                                        "env2_pin_persist" pin-per?
                                        "env2_pin_status" (cond pin-enf? "enforcing" pin-per? "shadow-active" :else "shadow-disabled")}
                      "envelope_v2" {"env2_tx_count" 3 "env2_rx_count" 12}
                      "diagnostics" {"runtime" {"diagnostics-counts" {}}}}))
          mk-get (fn [pin-per? pin-enf?]
                   (fn [url _]
                     (if (str/ends-with? url "/healthz")
                       {:ok? true :status 200 :body "{\"ok\":true}"}
                       {:ok? true :status 200 :body (mk-body pin-per? pin-enf?)})))
          sha "dcfddada5ce1951a37c816962032768fbaefd9e8e2332d2b69c86070a0f63025"
          mk-exec (fn [pin-per? pin-enf?]
                    (fn [& args]
                      (let [av (vec args)]
                        (cond
                          (some #{"--require-pqc=0" "--envelope-v2-emit=yes" "fasle" "-5" "--after-cursor" "--autonomous=0"} av)
                          {:exit 1 :out "invalid-cli-flag" :err ""}
                          (some #{"status"} av)
                          {:exit 0 :out (json/write-str {"ok" true "connected" true "phase" "open" "binary_sha256" sha
                                                         "security_flags" {"env2_read" true "env2_emit" true
                                                                           "env2_pin_enforce" pin-enf? "env2_pin_persist" pin-per?}}) :err ""}
                          (some #{"wait" "wait-event"} av)
                          {:exit 0 :out "{\"ok\":true,\"cursor\":10}" :err ""}
                          :else {:exit 1 :out "" :err "unexpected"}))))
          r-blocked (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-get true false)
                                                         :expect-env2-emit? true})
          r-optin (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-get true false)
                                                       :expect-env2-emit? true
                                                       :expect-fleet-env2-pin-persist? true})
          r-enforce-blocked (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-get true true)
                                                                 :expect-env2-emit? true
                                                                 :expect-fleet-env2-pin-persist? true})
          r-enforce-optin (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-get true true)
                                                               :expect-env2-emit? true
                                                               :expect-fleet-env2-pin-persist? true
                                                               :expect-fleet-env2-pin-enforce? true})
          r-enforce-missing (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-get true false)
                                                                 :expect-env2-emit? true
                                                                 :expect-fleet-env2-pin-persist? true
                                                                 :expect-fleet-env2-pin-enforce? true})
          r5-enforce-optin (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                                  :state-dir "/tmp/fake"
                                                                  :expected-binary-sha256 sha
                                                                  :expect-env2-emit? true
                                                                  :expect-env2-pin-persist? true
                                                                  :expect-env2-pin-enforce? true
                                                                  :exec-fn (mk-exec true true)})
          r5-enforce-missing (runner/run-live-int-5-cli-and-cursor {:light-node-bin "fake.cjs"
                                                                    :state-dir "/tmp/fake"
                                                                    :expected-binary-sha256 sha
                                                                    :expect-env2-emit? true
                                                                    :expect-env2-pin-persist? true
                                                                    :expect-env2-pin-enforce? true
                                                                    :exec-fn (mk-exec true false)})]
      (is (= :fail (:status r-blocked)))
      (is (= :pass (:status r-optin)))
      (is (= :fail (:status r-enforce-blocked)))
      (is (= :pass (:status r-enforce-optin)))
      (is (= :fail (:status r-enforce-missing)))
      (is (= [:envelope-v2-pin-enforce-expected-true] (get-in r-enforce-missing [:details :hard-hold-violations])))
      (is (= :pass (:status r5-enforce-optin)))
      (is (= :fail (:status r5-enforce-missing))))
    (let [mk-preauth-get (fn [pre-enf?]
                           (fn [url _]
                             (if (str/ends-with? url "/healthz")
                               {:ok? true :status 200 :body "{\"ok\":true}"}
                               {:ok? true :status 200
                                :body (json/write-str
                                       {"finalized_epoch" 365000
                                        "version" "0.23.28"
                                        "stalled" false
                                        "latency" {"state_save_latency_ms" {"p95" 0.0}
                                                   "event_loop_lag_ms" {"p95" 12.0}}
                                        "memory" {"heap-used-bytes" 48000000}
                                        "security_flags" {"subnet_id" "bitecho.org/infra"
                                                          "require_pqc" true
                                                          "require_pqc_validator_qc" true
                                                          "validator_pqc_qc_ready" true
                                                          "env2_read" true
                                                          "env2_emit" true
                                                          "env2_pin_enforce" true
                                                          "env2_pin_persist" true
                                                          "pre_auth_cookie_enforce" pre-enf?}
                                        "defense" {"phase2" {"enforce" pre-enf?}}
                                        "envelope_v2" {"env2_tx_count" 3 "env2_rx_count" 12}
                                        "diagnostics" {"runtime" {"diagnostics-counts" {}}}})})))
          r-pa-blocked (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-preauth-get true)
                                                            :expect-env2-emit? true
                                                            :expect-fleet-env2-pin-persist? true
                                                            :expect-fleet-env2-pin-enforce? true})
          r-pa-optin (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-preauth-get true)
                                                          :expect-env2-emit? true
                                                          :expect-fleet-env2-pin-persist? true
                                                          :expect-fleet-env2-pin-enforce? true
                                                          :expect-fleet-pre-auth-cookie-enforce? true})
          r-pa-missing (runner/run-live-int-1-fleet-parity {:http-get-fn (mk-preauth-get false)
                                                            :expect-env2-emit? true
                                                            :expect-fleet-env2-pin-persist? true
                                                            :expect-fleet-env2-pin-enforce? true
                                                            :expect-fleet-pre-auth-cookie-enforce? true})]
      (is (= :fail (:status r-pa-blocked)))
      (is (= [:pre-auth-cookie-enforce-enabled] (get-in r-pa-blocked [:details :hard-hold-violations])))
      (is (= :pass (:status r-pa-optin)))
      (is (= :fail (:status r-pa-missing)))
      (is (= [:pre-auth-cookie-enforce-expected-true] (get-in r-pa-missing [:details :hard-hold-violations]))))
    (let [mk-cs-get (fn [cs-map]
                      (fn [url _]
                        (if (str/ends-with? url "/healthz")
                          {:ok? true :status 200 :body "{\"ok\":true}"}
                          {:ok? true :status 200
                           :body (json/write-str
                                  {"finalized_epoch" 366000
                                   "version" "0.23.28"
                                   "stalled" false
                                   "latency" {"state_save_latency_ms" {"p95" 0.0}
                                              "event_loop_lag_ms" {"p95" 12.0}}
                                   "memory" {"heap-used-bytes" 48000000}
                                   "security_flags" {"subnet_id" "bitecho.org/infra"
                                                     "require_pqc" true
                                                     "require_pqc_validator_qc" true
                                                     "validator_pqc_qc_ready" true
                                                     "env2_read" true
                                                     "env2_emit" true
                                                     "env2_pin_enforce" true
                                                     "env2_pin_persist" true
                                                     "pre_auth_cookie_enforce" true}
                                   "cell_shadow" cs-map
                                   "envelope_v2" {"env2_tx_count" 3 "env2_rx_count" 12}
                                   "diagnostics" {"runtime" {"diagnostics-counts" {}}}})})))
          base-opts {:expect-env2-emit? true
                     :expect-fleet-env2-pin-persist? true
                     :expect-fleet-env2-pin-enforce? true
                     :expect-fleet-pre-auth-cookie-enforce? true}
          cs-ok {"mode" "shadow-read-only" "healthy" true "divergence_count" 0 "conservation_error_count" 0}
          cs-div {"mode" "shadow-read-only" "healthy" false "divergence_count" 1 "conservation_error_count" 0}
          cs-cutover {"mode" "active-cutover" "healthy" true "divergence_count" 0}
          r-cs-blocked (runner/run-live-int-1-fleet-parity (assoc base-opts :http-get-fn (mk-cs-get cs-ok)))
          r-cs-optin (runner/run-live-int-1-fleet-parity (assoc base-opts
                                                                :http-get-fn (mk-cs-get cs-ok)
                                                                :expect-fleet-cell-shadow-read-only? true))
          r-cs-div (runner/run-live-int-1-fleet-parity (assoc base-opts
                                                              :http-get-fn (mk-cs-get cs-div)
                                                              :expect-fleet-cell-shadow-read-only? true))
          r-cs-cutover (runner/run-live-int-1-fleet-parity (assoc base-opts
                                                                  :http-get-fn (mk-cs-get cs-cutover)
                                                                  :expect-fleet-cell-shadow-read-only? true))
          r-cs-cutover-optin (runner/run-live-int-1-fleet-parity (assoc base-opts
                                                                        :http-get-fn (mk-cs-get cs-cutover)
                                                                        :expect-fleet-cell-shadow-active-cutover? true))
          r-cs-ro-when-cutover-expected (runner/run-live-int-1-fleet-parity (assoc base-opts
                                                                                   :http-get-fn (mk-cs-get cs-ok)
                                                                                   :expect-fleet-cell-shadow-active-cutover? true))]
      (is (= :fail (:status r-cs-blocked)))
      (is (= [:cell-shadow-active] (get-in r-cs-blocked [:details :hard-hold-violations])))
      (is (= :pass (:status r-cs-optin)))
      (is (= :fail (:status r-cs-div)))
      (is (some #{:cell-shadow-unhealthy} (get-in r-cs-div [:details :hard-hold-violations])))
      (is (some #{:cell-shadow-parity-error} (get-in r-cs-div [:details :hard-hold-violations])))
      (is (= :fail (:status r-cs-cutover)))
      (is (some #{:cell-shadow-write-cutover-prohibited} (get-in r-cs-cutover [:details :hard-hold-violations])))
      (is (= :pass (:status r-cs-cutover-optin)))
      (is (= :fail (:status r-cs-ro-when-cutover-expected)))
      (is (some #{:cell-shadow-active-cutover-expected} (get-in r-cs-ro-when-cutover-expected [:details :hard-hold-violations]))))))
