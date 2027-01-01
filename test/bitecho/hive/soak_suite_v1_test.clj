(ns bitecho.hive.soak-suite-v1-test
  "Unit + mock-boundary tests for `bitecho.hive.scenarios.soak-suite-v1`."
  (:require [bitecho.hive.scenarios.soak-suite-v1 :as suite]
            [bitecho.hive.soak-gate :as sg]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util Base64]))

(defn- sha384-sri
  [s]
  (let [md (MessageDigest/getInstance "SHA-384")
        digest (.digest md (.getBytes (str s) StandardCharsets/UTF_8))]
    (str "sha384-" (.encodeToString (Base64/getEncoder) digest))))

(def ^:private sample-chat-js
  "console.log('bitecho.org/welcome-01');")

(def ^:private sample-app-html
  (str "<script type=\"module\" src=\"./chat.js\" integrity=\"" (sha384-sri sample-chat-js) "\" crossorigin=\"anonymous\"></script>"))

(deftest soak-suite-v1-green-and-injected-403-ratchet-test
  (testing "Track A + Track B pass under healthy behavioral mocks, and injected HTTP 403 (lumen-0198) blocks promotion"
    (let [mock-exec (fn [& args]
                      (cond
                        (some #{"--require-pqc=0" "--local-only=0" "--autonomous=0" "--Autonomous=0"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc" "--after-cursor"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (and (= "ctl" (first args)) (= "get" (second args)) (some #{"--sync"} args))
                        {:exit 0 :out "{\"ok\":true,\"seq\":82,\"cid\":\"1729cc9a\"}"}
                        (and (= "ctl" (first args)) (some #{"wait" "wait-event"} [(second args)]) (some #{"--cursor"} args))
                        {:exit 0 :out "{\"ok\":true,\"events\":[],\"cursor\":42}"}
                        (some #{"--help"} args)
                        {:exit 0 :out "{\"ok\":true,\"help\":true,\"flags\":[\"--sync\",\"--local-only\",\"--cursor\"]}"}
                        (or (= "identity" (first args))
                            (and (= "get" (first args)) (some #{"--identity"} args)))
                        {:exit 0 :out "{\"ok\":true,\"pubkey\":\"abcd\"}"}
                        :else {:exit 0 :out "{}"}))
          mock-get (fn [url _]
                     (cond
                       (str/ends-with? url "/config/devnet/canary.edn")
                       {:ok? true :status 200 :body "{:light-node-cid \"3a0409a1\"}"}
                       (str/ends-with? url "/app/")
                       {:ok? true :status 200 :body sample-app-html}
                       (str/ends-with? url "/app/chat.js")
                       {:ok? true :status 200 :body sample-chat-js}
                       :else
                       {:ok? true :status 200 :body "{\"finalized_epoch\":306700,\"stalled\":false,\"os\":{\"cpu\":{\"usage_pct\":12.0,\"steal_pct\":0.0}},\"latency\":{\"state_save_latency_ms\":{\"p95\":0},\"event_loop_lag_ms\":{\"p95\":5}},\"memory\":{\"heap_used_bytes\":44000000}}"}))
          ok-head (fn [_ _] {:ok? true :status 200})
          bad-head (fn [_ _] {:ok? false :status 403})
          green (suite/run-soak-suite-v1!
                 {:mode :devnet
                  :touched-paths ["src/bitecho/light_node/args.cljc"
                                  "src/bitecho/full_node_main.cljs"
                                  "resources/public/chat.js"]
                  :state-dir "/tmp/mock-state"
                  :exec-fn mock-exec
                  :http-get-fn mock-get
                  :http-head-fn ok-head
                  :twin-review {:status :pass :personas 3}
                  :elapsed-min 20
                  :elapsed-epochs 120})
          red-403 (suite/run-soak-suite-v1!
                   {:mode :devnet
                    :touched-paths ["src/bitecho/core/infra.cljc"]
                    :state-dir "/tmp/mock-state"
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

(deftest soak-suite-v1-3-sri-tamper-and-case-parity-ratchet-test
  (testing "v1.3 M1/L1/L2: tampered chat.js fails cryptographic SHA-384 SRI check across all relays; :adversarial-prober enforces both --autonomous=0 and --Autonomous=0"
    (let [tampered-get (fn [url _]
                         (cond
                           (str/ends-with? url "/app/")
                           {:ok? true :status 200 :body sample-app-html}
                           (str/ends-with? url "/app/chat.js")
                           (if (str/includes? url "ns3.bitecho.org")
                             {:ok? true :status 200 :body "TAMPERED_JS"}
                             {:ok? true :status 200 :body sample-chat-js})
                           :else {:ok? true :status 200 :body "{}"}))
          e2ee-res (suite/run-probe-e2ee-browser {:http-get-fn tampered-get})
          missing-case-exec (fn [& args]
                              (cond
                                (some #{"--require-pqc=garbage" "--autonomous=0"} args)
                                {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                                (some #{"--Autonomous=0"} args)
                                {:exit 0 :out "{\"ok\":true}"}
                                (or (some #{"--help"} args) (= "help" (first args)))
                                {:exit 0 :out "{\"ok\":true,\"help\":true,\"example\":\"bitecho.org/welcome-01\"}"}
                                (or (= "identity" (first args))
                                    (and (= "get" (first args)) (some #{"--identity"} args)))
                                {:exit 0 :out "{\"ok\":true,\"pubkey\":\"abcd\"}"}
                                :else {:exit 0 :out "{}"}))
          twins-bad-case (suite/run-track-c-twin-personas
                          {:exec-fn missing-case-exec
                           :http-get-fn (fn [_ _] {:ok? true :status 200 :body "{}"})})]
      (is (= :fail (:status e2ee-res)))
      (is (= 3 (count (:relay-checks e2ee-res))))
      (is (false? (get-in e2ee-res [:relay-checks 2 :sri-match?])))
      (is (= :fail (:status twins-bad-case)))
      (is (false? (get-in twins-bad-case [:persona-results :adversarial-prober :ok?]))))))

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
                        (some #{"--require-pqc=0" "--require-pqc=garbage" "--autonomous=0" "--Autonomous=0" "--local-only=0"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc" "--after-cursor"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (or (some #{"--help"} args) (= "help" (first args)))
                        {:exit 0 :out "{\"ok\":true,\"help\":true,\"flags\":[\"--sync\",\"--local-only\",\"--cursor\"],\"example\":\"bitecho.org/welcome-01\"}"}
                        (or (= "identity" (first args))
                            (and (= "get" (first args)) (some #{"--identity"} args)))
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
                        (some #{"--require-pqc=0" "--require-pqc=garbage" "--autonomous=0" "--Autonomous=0" "--local-only=0"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"invalid-bool-flag-value\"}"}
                        (some #{"--require-pqcc" "--after-cursor"} args)
                        {:exit 1 :out "{\"ok\":false,\"error\":\"unknown-cli-flag\"}"}
                        (or (some #{"--help"} args) (= "help" (first args)))
                        {:exit 0 :out "{\"ok\":true,\"help\":true,\"flags\":[\"--sync\",\"--local-only\",\"--cursor\"],\"example\":\"bitecho.org/welcome-01\"}"}
                        (or (= "identity" (first args))
                            (and (= "get" (first args)) (some #{"--identity"} args)))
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

(deftest test-v15-blank-state-dir-guard-and-wave1a-mem-check
  (testing "v1.5 Axiom L2: default-state-dir ignores blank BITECHO_STATE_DIR env values"
    (let [sd (suite/default-state-dir "   ")]
      (is (string? sd))
      (is (not (clojure.string/blank? sd)))))

  (testing "v1.5 BIP-050 Wave 1a 1 JVM + 1 Node --expose-gc memory ceiling probe passes live"
    (let [res (suite/run-bip050-wave1a-mem-check! {:jvm-tuples-scanned 10000})]
      (is (true? (:ok? res)) (pr-str res))
      (is (empty? (:breaches res)))
      (is (<= (double (get-in res [:metrics :node-heap-used-mib])) 384.0)))))

(deftest test-v16-chunk-manifest-canary-acl-ratchet
  (testing "v1.6 zero-scp BIP-017a chunk-manifest canary passes when manifest + first/last chunks return 200 (even when whole-blob returns 404)"
    (let [manifest-json "{\"artifact_name\":\"bitecho-light-node.cjs\",\"chunk_size\":196608,\"chunks\":[{\"cid\":\"chunk0cid\",\"index\":0,\"size\":196608},{\"cid\":\"chunk16cid\",\"index\":16,\"size\":12345}]}"
          chunk-get (fn [url _]
                      (cond
                        (str/ends-with? url "/config/devnet/canary.edn")
                        {:ok? true :status 200 :body "{:light-node-cid \"whole404\" :light-node-manifest-cid \"man123\"}"}
                        (str/ends-with? url "/artifact/v1/blob/man123")
                        {:ok? true :status 200 :body manifest-json}
                        :else {:ok? false :status 404 :body "not-found"}))
          ok-head (fn [url _]
                    (if (or (str/ends-with? url "/chunk0cid")
                            (str/ends-with? url "/chunk16cid"))
                      {:ok? true :status 200}
                      {:ok? false :status 404}))
          chunk-403-head (fn [url _]
                           (if (str/ends-with? url "/chunk0cid")
                             {:ok? false :status 403}
                             {:ok? true :status 200}))
          pass-res (suite/run-probe-canary-acl {:http-get-fn chunk-get :http-head-fn ok-head})
          fail-res (suite/run-probe-canary-acl {:http-get-fn chunk-get :http-head-fn chunk-403-head})]
      (is (= :pass (:status pass-res)) (pr-str pass-res))
      (is (= :chunk-manifest (:mode pass-res)))
      (is (= "man123" (:light-node-manifest-cid pass-res)))
      (is (= :fail (:status fail-res)) (pr-str fail-res)))))

(deftest test-v16-live-cell-shadow-parity-and-s5-mix-1-to-5-test
  (testing "Track A :s-cell-shadow-parity drives production bitecho.economy.cell-shadow across 500 epochs"
    (let [res (suite/run-track-a-cell-shadow-parity {:seed 20261221 :epochs 500})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (get-in res [:summary :shadow-healthy?])))
      (is (zero? (get-in res [:summary :divergences])))
      (is (true? (get-in res [:summary :bigint-42e15-ok?])))
      (is (true? (get-in res [:summary :fault-divergence-detected?])))
      (is (true? (get-in res [:summary :genesis-lift-ok?])))))

  (testing "Track A :s-envelope-v2-mixed drives production envelope-v2 + fressian across S5-MIX-1..5"
    (let [res (suite/run-track-a-envelope-v2-mixed {:seed 20261221})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (get-in res [:summary :s5-mix-1-ok?])))
      (is (true? (get-in res [:summary :s5-mix-2-ok?])))
      (is (true? (get-in res [:summary :s5-mix-3-ok?])))
      (is (true? (get-in res [:summary :s5-mix-4-ok?])))
      (is (true? (get-in res [:summary :s5-mix-5-ok?])))
      (is (= 12 (get-in res [:summary :golden-vectors-passed]))))))

(deftest test-v18-n1-mixed-version-compat-scenario-test
  (testing "Track A :s-n1-compat verifies Wave 9 N-1 fallback, Wave 10B-r2 auth_v2/503 anti-downgrade, behind-head nonce retention & v1/v2 relay poll parity"
    (let [res (suite/run-track-a-n1-compat {:seed 20261222})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (:behavioral? res)))
      (is (true? (get-in res [:checks :wave9-n1-fallback-ok?])))
      (is (true? (get-in res [:checks :wave10-anti-downgrade-ok?])))
      (is (true? (get-in res [:checks :http-read-blob-dual-accept-ok?])))
      (is (true? (get-in res [:checks :behind-head-nonce-ok?])))
      (is (true? (get-in res [:checks :relay-poll-dual-accept-ok?]))))))

(deftest test-wave15b-poll-fleet-telemetry-two-sample-lag-gate-test
  (testing "poll-fleet-telemetry rechecks single-tick >100ms lag blips, suppresses cleared blip with counted diagnostic, and FAILS sustained breaches or failed rechecks (Axiom 2971)"
    (let [mk-body (fn [lag]
                    (str "{\"finalized_epoch\":332300,\"stalled\":false,\"latency\":{\"state_save_latency_ms\":{\"p95\":4},\"event_loop_lag_ms\":{\"p95\":" lag "}},\"memory\":{\"heap_used_bytes\":44000000}}"))
          blip-calls (atom 0)
          blip-res (suite/poll-fleet-telemetry
                    {:relays ["https://ns1.bitecho.org" "https://ns3.bitecho.org"]
                     :sleep-fn (fn [_] nil)
                     :http-get-fn (fn [url _]
                                    (if (str/includes? url "ns3")
                                      (let [n (swap! blip-calls inc)]
                                        {:ok? true :status 200 :body (mk-body (if (= 1 n) 138.0 21.0))})
                                      {:ok? true :status 200 :body (mk-body 12.0)}))})
          sustained-res (suite/poll-fleet-telemetry
                         {:relays ["https://ns1.bitecho.org" "https://ns3.bitecho.org"]
                          :sleep-fn (fn [_] nil)
                          :http-get-fn (fn [url _]
                                         (if (str/includes? url "ns3")
                                           {:ok? true :status 200 :body (mk-body 145.0)}
                                           {:ok? true :status 200 :body (mk-body 12.0)}))})
          fail-recheck-calls (atom 0)
          fail-recheck-res (suite/poll-fleet-telemetry
                            {:relays ["https://ns3.bitecho.org"]
                             :sleep-fn (fn [_] nil)
                             :http-get-fn (fn [_ _]
                                            (if (= 1 (swap! fail-recheck-calls inc))
                                              {:ok? true :status 200 :body (mk-body 140.0)}
                                              {:ok? false :status 503 :error "recheck-failed"}))})]
      (is (= 2 @blip-calls))
      (is (= 21.0 (get-in blip-res [:telemetry :event-loop-lag-p95-ms])))
      (is (= ["https://ns3.bitecho.org"] (:lag-blip-suppressed-relays blip-res)))
      (is (= 145.0 (get-in sustained-res [:telemetry :event-loop-lag-p95-ms])))
      (is (empty? (:lag-blip-suppressed-relays sustained-res)))
      (is (= 140.0 (get-in fail-recheck-res [:telemetry :event-loop-lag-p95-ms])))))
  (testing "Safety Gate 0 (N1/N3): poll-fleet-telemetry extracts live cell_shadow telemetry from /statusz so conservation/mode regressions block promotion"
    (let [mk-cell-body (fn [mode active-cells cons-err]
                         (str "{\"finalized_epoch\":6600,\"stalled\":false,"
                              "\"latency\":{\"state_save_latency_ms\":{\"p95\":4},\"event_loop_lag_ms\":{\"p95\":8}},"
                              "\"memory\":{\"heap_used_bytes\":44000000},"
                              "\"cell_shadow\":{\"healthy\":true,\"mode\":\"" mode "\",\"active_cells\":" active-cells
                              ",\"divergence_count\":0,\"conservation_error_count\":" cons-err
                              ",\"puzzle_cid_drift_count\":0,\"mirror_error_count\":0}}"))
          healthy-fleet (suite/poll-fleet-telemetry
                         {:relays ["https://ns1.bitecho.org" "https://ns2.bitecho.org"]
                          :sleep-fn (fn [_] nil)
                          :http-get-fn (fn [_ _] {:ok? true :status 200 :body (mk-cell-body "active-cutover" 13 0)})})
          n1-misconfig-fleet (suite/poll-fleet-telemetry
                              {:relays ["https://ns1.bitecho.org" "https://ns2.bitecho.org"]
                               :sleep-fn (fn [_] nil)
                               :http-get-fn (fn [url _]
                                              (if (str/includes? url "ns2")
                                                {:ok? true :status 200 :body (mk-cell-body "disabled" 13 0)}
                                                {:ok? true :status 200 :body (mk-cell-body "active-cutover" 13 0)}))})
          cons-breach-fleet (suite/poll-fleet-telemetry
                             {:relays ["https://ns1.bitecho.org"]
                              :sleep-fn (fn [_] nil)
                              :http-get-fn (fn [_ _] {:ok? true :status 200 :body (mk-cell-body "active-cutover" 13 1)})})]
      (is (true? (get-in healthy-fleet [:telemetry :cell-shadow-active?])))
      (is (= 13 (get-in healthy-fleet [:telemetry :cell-shadow-active-cells])))
      (is (= 0 (get-in healthy-fleet [:telemetry :cell-shadow-conservation-errors])))
      (is (empty? (sg/check-telemetry-ceilings (:telemetry healthy-fleet))))
      (is (some #{:cell-mode-disabled-with-live-cells}
                (sg/check-telemetry-ceilings (:telemetry n1-misconfig-fleet))))
      (is (some #{:cell-shadow-conservation-breach}
                (sg/check-telemetry-ceilings (:telemetry cons-breach-fleet)))))))

(deftest test-wave16b-bip058-devnet-cutover-and-genesis-scenarios-test
  (testing "Track A :s-bip058-devnet-cutover verifies atomic epoch-boundary BIP-058 activation with zero balance/supply/escrow loss, zero multi-node digest skew, and fault detection"
    (let [res (suite/run-track-a-bip058-devnet-cutover {:seed 20261222})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (:behavioral? res)))
      (is (true? (get-in res [:checks :staged-ok?])))
      (is (true? (get-in res [:checks :activated-at-e1?])))
      (is (true? (get-in res [:checks :zero-balance-loss?])))
      (is (true? (get-in res [:checks :zero-supply-drift?])))
      (is (true? (get-in res [:checks :zero-escrow-loss?])))
      (is (true? (get-in res [:checks :zero-multi-node-skew?])))
      (is (true? (get-in res [:checks :bip058-economy-active?])))
      (is (true? (get-in res [:checks :past-epoch-rejected?])))
      (is (true? (get-in res [:checks :legacy-ed25519-pointer-rejected?])))
      (is (true? (get-in res [:checks :fault-balance-drift-detected?])))))

  (testing "Track A :s-bip058-genesis verifies exact 4.2e15 atomic supply (18.9B custody + 23.1B reserve), MAX_SAFE_INTEGER headroom, and fail-closed 25k/2.5M faucet caps"
    (let [res (suite/run-track-a-bip058-genesis {:seed 20261222})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (:behavioral? res)))
      (is (true? (get-in res [:checks :exact-42b-atomic-ok?])))
      (is (true? (get-in res [:checks :custody-plus-reserve-exact?])))
      (is (true? (get-in res [:checks :max-safe-integer-headroom-ok?])))
      (is (true? (get-in res [:checks :faucet-valid-policy-ok?])))
      (is (true? (get-in res [:checks :faucet-out-of-bounds-claim-rejected?])))
      (is (true? (get-in res [:checks :faucet-daily-cap-breach-rejected?]))))))

(deftest test-wave17b-soak-suite-v1-10-scenarios-test
  (testing "Track A :s-envelope-v2-real-wire verifies signed ML-DSA-65 outbound v2 wire round-trip, N-1 mixed v1/v2 decode, and default-OFF hold"
    (let [res (suite/run-track-a-envelope-v2-real-wire {:seed 20261222})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (:behavioral? res)))
      (is (true? (get-in res [:checks :default-off-v1-ok?])))
      (is (true? (get-in res [:checks :signed-v2-wire-roundtrip-ok?])))
      (is (true? (get-in res [:checks :n1-mixed-v1-decode-ok?])))
      (is (true? (get-in res [:checks :mixed-subnet-v1-safety-ok?])))
      (is (true? (get-in res [:checks :backref-rejection-ok?])))))

  (testing "Track A :s-relay-auth-ratelimit verifies authenticated principal isolation vs unauthenticated IP flood capping with zero raw IPs"
    (let [res (suite/run-track-a-relay-auth-ratelimit {:seed 20261222})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (:behavioral? res)))
      (is (true? (get-in res [:checks :unauth-flood-capped?])))
      (is (true? (get-in res [:checks :auth-principal-isolated?])))
      (is (true? (get-in res [:checks :zero-raw-ip-leaked?])))))

  (testing "Track A :s-s6-atom-ceiling enforces full_node_main <= 5 atoms and light_node/core 0 defns (and fails closed on violation)"
    (let [ok-res (suite/run-track-a-s6-atom-ceiling
                  {:full-node-src "(defonce s1 (atom {}))\n(defonce s2 (atom {}))\n"
                   :light-node-core-src "(ns bitecho.light-node.core)\n(def a identity)\n"})
          bad-atoms (suite/run-track-a-s6-atom-ceiling
                     {:full-node-src (apply str (repeat 6 "(defonce s (atom {}))\n"))
                      :light-node-core-src "(ns bitecho.light-node.core)\n"})
          bad-defns (suite/run-track-a-s6-atom-ceiling
                     {:full-node-src "(defonce s1 (atom {}))\n"
                      :light-node-core-src "(defn legacy [x] x)\n"})]
      (is (= :pass (:status ok-res)) (pr-str ok-res))
      (is (= :fail (:status bad-atoms)))
      (is (= :fail (:status bad-defns))))))

(deftest test-wave18b-soak-suite-v1-11-scenarios-test
  (testing "Track A :s-dtls-drop-no-zombie verifies auth credit clears strike spiral, deadlock fails closed, zero raw IP leak"
    (let [res (suite/run-track-a-dtls-drop-no-zombie {:seed 20261222})]
      (is (= :pass (:status res)) (pr-str res))
      (is (true? (:behavioral? res)))
      (is (true? (get-in res [:checks :auth-clears-strikes-ok?])))
      (is (true? (get-in res [:checks :zombie-deadlock-detected?])))
      (is (true? (get-in res [:checks :auth-before-drop-safe?])))
      (is (true? (get-in res [:checks :zero-raw-ip-leaked?])))))

  (testing "Track A :s-light-core-deleted & :s-env2-all-shells-wire pass clean inputs and fail closed on regressions"
    (let [lc-ok (suite/run-track-a-light-core-deleted {:light-node-core-exists? false :src-light-core-requires 0 :test-light-core-requires 0})
          lc-bad (suite/run-track-a-light-core-deleted {:light-node-core-exists? true :src-light-core-requires 0 :test-light-core-requires 0})
          sh-ok (suite/run-track-a-env2-all-shells-wire {:shell-sources {"node_main.cljs" "(core-mesh/encode-agent-envelope-wire env)"}})
          sh-bad (suite/run-track-a-env2-all-shells-wire {:shell-sources {"node_main.cljs" "(fressian/encode-wire env)"}})]
      (is (= :pass (:status lc-ok)))
      (is (= :fail (:status lc-bad)))
      (is (= :pass (:status sh-ok)))
      (is (= :fail (:status sh-bad)))))

  (testing "Track A :s-northstar-scorecard passes non-regression and fails closed on LOC/atom regression"
    (let [ok-sc (suite/run-track-a-northstar-scorecard
                 {:metrics {:total-src-loc 188600 :shell-loc 52080 :shell-atoms 140 :dup-shell-defns 101}})
          bad-sc (suite/run-track-a-northstar-scorecard
                  {:metrics {:total-src-loc 189500 :shell-loc 53000 :shell-atoms 145 :dup-shell-defns 110}})
          self-sc (suite/run-track-a-northstar-scorecard {})]
      (is (= :pass (:status ok-sc)) (pr-str ok-sc))
      (is (= :fail (:status bad-sc)))
      (is (= :pass (:status self-sc))))))

(deftest test-bip081-sc6-idle-cpu-lag-probe-test
  (testing "Track B :s-idle-cpu-lag-regression passes when all relays are <25% CPU & <50ms lag p95 and fails closed on W6/W7 idle-CPU regression"
    (let [mk-body (fn [cpu lag]
                    (str "{\"finalized_epoch\":43200,"
                         "\"os\":{\"cpu\":{\"usage_pct\":" cpu ",\"steal_pct\":0.02}},"
                         "\"latency\":{\"event_loop_lag_ms\":{\"p95\":" lag "},\"state_save_latency_ms\":{\"p95\":0}},"
                         "\"memory\":{\"heap-used-bytes\":60000000}}"))
          ok-res (suite/run-probe-idle-cpu-lag-regression
                  {:relays ["https://ns1.bitecho.org" "https://ns2.bitecho.org" "https://ns3.bitecho.org"]
                   :http-get-fn (fn [_ _] {:ok? true :status 200 :body (mk-body 12.5 22.0)})})
          bad-res (suite/run-probe-idle-cpu-lag-regression
                   {:relays ["https://ns1.bitecho.org" "https://ns2.bitecho.org" "https://ns3.bitecho.org"]
                    :http-get-fn (fn [_ _] {:ok? true :status 200 :body (mk-body 88.4 3100.0)})})
          err-res (suite/run-probe-idle-cpu-lag-regression
                   {:relays ["https://ns1.bitecho.org"]
                    :http-get-fn (fn [_ _] {:ok? false :status 0 :error "timeout"})})]
      (is (= :pass (:status ok-res)) (pr-str ok-res))
      (is (true? (:behavioral? ok-res)))
      (is (= :fail (:status bad-res)) (pr-str bad-res))
      (is (some #{:idle-cpu-exceeded} (get-in bad-res [:details :breaches])))
      (is (some #{:idle-lag-p95-exceeded} (get-in bad-res [:details :breaches])))
      (is (= :fail (:status err-res))))))
