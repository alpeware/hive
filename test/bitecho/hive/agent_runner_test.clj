(ns bitecho.hive.agent-runner-test
  "HIVE-BIP-001 H1/H2/H3/H6 generative & unit tests (bindings, ingress, sim/live transport, runner + CLI flag inventory)."
  (:require [bitecho.hive.agent-runner :as runner]
            [bitecho.hive.bindings :as bindings]
            [bitecho.hive.ingress :as ingress]
            [bitecho.hive.transport :as transport]
            [bitecho.light-node.cli :as cli]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [mealy.event.source :as event-src]
            [mealy.graph.runtime :as runtime]
            [mealy.intelligence.port :as intel-port]))

(defspec ^{:doc "H6+M1+M4 generative invariant: identical Mealy agent definition running on :in-memory transport processes multi-turn DMs and broadcasts with unbroken SHA-256 hash chain and zero silent drops."}
  prop-in-memory-multi-agent-roundtrip-and-hash-chain
  40
  (prop/for-all [msgs (gen/vector
                       (gen/hash-map
                        :id (gen/elements ["m1" "m2" "m3" "m4" "m5"])
                        :kind (gen/elements [:dm :broadcast])
                        :text (gen/elements ["hello hive" "status check" "ping agent-a"]))
                       1 6)]
                (let [fabric (transport/make-in-memory-fabric
                              {:balances {"pk-a" 25000 "pk-b" 25000}})
                      tx-a (transport/build-agent-transport
                            {:transport :in-memory
                             :fabric fabric
                             :self-pubkey "pk-a"
                             :subnet-id "hive/poc"
                             :min-balance 2000})
                      mock-port (reify intel-port/IIntelligencePort
                                  (start-session! [this _opts] this)
                                  (generate! [_ req]
                                    {:text (str "ack:" (subs (:prompt req) 0 (min 20 (count (:prompt req)))))})
                                  (stop-session! [_] nil))
                      agent-ctx (runner/init-agent-runtime!
                                 {:agent-name "agent-a"
                                  :self-pubkey "pk-a"
                                  :subnet-id "hive/poc"
                                  :transport-bundle tx-a
                                  :intelligence-port mock-port
                                  :allowed-broadcast-senders #{"pk-b"}})]
                  ;; Seed events from pk-b into fabric for pk-a
                  (doseq [m msgs]
                    (if (= :dm (:kind m))
                      (transport/fabric-deliver-dm! fabric "pk-b" "pk-a" (:text m) (:id m))
                      (transport/fabric-deliver-broadcast! fabric "pk-b" "hive/poc" (:text m) (:id m))))
                  (let [result (runner/drain-agent-events! agent-ctx {:max-events 20 :base-ts 10000})
                        all-envs (:all-event-log result)
                        diag (get-in result [:middleware-state :diagnostics])
                        counted (+ (:accepted diag)
                                   (:self-filtered diag)
                                   (:duplicate-dropped diag)
                                   (:ping-pong-filtered diag)
                                   (:rate-limited diag))]
                    ;; In-memory broadcast replies echo back to the sender and are caught by M4 self-filter!
                    (and (= (count msgs) (- counted (:self-filtered diag)))
                         (runtime/verify-event-log-chain all-envs)
                         (= (count all-envs) (:tx (runtime/event-log-tip (:graph-inst result)))))))))

(deftest h2-concrete-bindings-test
  (testing "make-einsum-port adapts 2-arity [session prompt] into canonical M2 IIntelligencePort lifecycle"
    (let [closed? (atom false)
          port (bindings/make-einsum-port
                {:model "mock-gemma4"
                 :einsum-backend :uop-intel
                 :init-fn (fn [opts] {:mock-session true :opts opts})
                 :gen-fn (fn [sess prompt]
                           (str "gemma4(" (name (get-in sess [:opts :backend])) "):" prompt))
                 :close-fn (fn [_sess] (reset! closed? true))})
          started (intel-port/start-port! port {})
          resp (intel-port/invoke-port! started {:prompt "hi"})]
      (is (= "gemma4(uop-intel):hi" (:text resp)))
      (is (number? (:model-ms resp)))
      (intel-port/stop-port! started)
      (is (true? @closed?))))

  (testing "make-bitecho-ctl-handler maps canonical commands to CLI args and surfaces errors loudly"
    (let [seen (atom [])
          exec-fn (fn [cmd-vec]
                    (swap! seen conj cmd-vec)
                    {:exit 0 :out "{\"ok\":true,\"msg_id\":\"m123\"}" :err ""})
          handler (bindings/make-bitecho-ctl-handler
                   {:state-dir "/tmp/test-state"
                    :exec-fn exec-fn})
          res (handler {"cmd" "broadcast" "subnet_id" "hive/poc" "message" "hello" "min_balance" 2000})]
      (is (true? (:ok res)))
      (is (= "m123" (:msg_id res)))
      (is (some #(= "broadcast" %) (first @seen)))
      (is (some #(= "2000" %) (first @seen)))))

  (testing "make-bitecho-ctl-handler fails loudly on non-zero exit"
    (let [handler (bindings/make-bitecho-ctl-handler
                   {:state-dir "/tmp/test-state"
                    :exec-fn (fn [_] {:exit 1 :out "" :err "daemon offline"})})
          res (handler {"cmd" "status"})]
      (is (false? (:ok res)))
      (is (= "daemon offline" (:error res))))))

(deftest h3-ingress-cursor-normalization-and-offer-policy-test
  (testing "cursor persistence roundtrip"
    (let [tmp-file (io/file (System/getProperty "java.io.tmpdir")
                            (str "hive-ingress-test-" (System/nanoTime) ".edn"))]
      (try
        (is (= 0 (ingress/read-cursor tmp-file)))
        (ingress/write-cursor! tmp-file 42)
        (is (= 42 (ingress/read-cursor tmp-file)))
        (finally
          (.delete tmp-file)))))

  (testing "normalize-bitecho-event maps broadcast/dm into M4 canonical event shape"
    (let [bcast (ingress/normalize-bitecho-event
                 {:event "broadcast-received" :from "pk-1" :subnet_id "hive/poc" :text "hi" :msg_id "b1"})
          dm (ingress/normalize-bitecho-event
              {:event "message-received" :from "pk-2" :text "secret" :msg_id "d1"})]
      (is (= :broadcast (:kind bcast)))
      (is (= "b1" (:id bcast)))
      (is (= :dm (:kind dm)))
      (is (= "d1" (:id dm)))))

  (testing "evaluate-offer-policy respects :all, :roster-only, and :none with counted diagnostics"
    (let [offer {:event "p2p-offer-received" :session_id "s1" :from "pk-stranger"}]
      (is (= :answer (:action (ingress/evaluate-offer-policy :all #{} offer))))
      (is (= :ignore (:action (ingress/evaluate-offer-policy :roster-only #{"pk-friend"} offer))))
      (is (= :diagnose (get-in (ingress/evaluate-offer-policy :none #{} offer) [:diagnose :effect]))))))

(deftest h1-cli-flag-inventory-test
  (testing "Rule 6: every flag in cli-flag-inventory is accepted by parse-cli-args and documented in help-text"
    (let [help (runner/help-text)]
      (doseq [flag runner/cli-flag-inventory]
        (is (str/includes? help flag) (str "Missing flag in help-text: " flag))))
    (let [parsed (runner/parse-cli-args ["--name" "a1"
                                         "--mode" "twin-seat"
                                         "--seat" "vector"
                                         "--coordinator-pubkey" "pk-coord"
                                         "--max-dm-per-peer" "4"
                                         "--transport" "sim"
                                         "--backend" "mock"
                                         "--model" "m1"
                                         "--einsum-backend" "uop-intel"
                                         "--node-bin" "/usr/bin/node"
                                         "--light-node-js" "/opt/bitecho/light.cjs"
                                         "--offer-policy" "none"
                                         "--state-dir" "/tmp/s1"
                                         "--subnet-id" "hive/poc"
                                         "--min-balance" "2500"
                                         "--max-turns" "3"
                                         "--no-intro"])]
      (is (= "a1" (:agent-name parsed)))
      (is (= :twin-seat (:mode parsed)))
      (is (= :vector (:seat parsed)))
      (is (= "pk-coord" (:coordinator-pubkey parsed)))
      (is (= 4 (:max-dm-per-peer-window parsed)))
      (is (= :in-memory (:transport parsed)))
      (is (= :mock (:backend parsed)))
      (is (= "/usr/bin/node" (:node-bin parsed)))
      (is (= "/opt/bitecho/light.cjs" (:light-node-js parsed)))
      (is (= :none (:offer-policy parsed)))
      (is (= 2500 (:min-balance parsed)))
      (is (= 3 (:max-turns parsed)))
      (is (false? (:intro? parsed))))
    ;; F2: default offer-policy must be fail-closed :roster-only, not :all
    (is (= :roster-only (:offer-policy (runner/parse-cli-args []))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Unknown flag"
                          (runner/parse-cli-args ["--bogus-flag"])))))

(deftest axiom-review-flags-regression-test
  (testing "F1+F3+F8: cursor is seeded from file on boot, committed ONLY after turn succeeds, and diagnostics are retained"
    (let [tmp-cur (io/file (System/getProperty "java.io.tmpdir")
                           (str "hive-f1-f3-" (System/nanoTime) ".edn"))
          _ (ingress/write-cursor! tmp-cur 100)
          boom? (atom true)
          src (reify event-src/IEventSource
                (poll-event! [_ cur _timeout-ms]
                  (if (= cur 100)
                    {:event {:id "ev-101" :kind :dm :from "pk-b" :text "crash first"}
                     :cursor 101}
                    {:event nil :cursor cur}))
                (close-source! [_] nil))
          tx-bundle {:transport :live
                     :event-source src
                     :bitecho-handler (fn [_] {:ok true :msg_id "m1"})
                     :read-cursor-fn #(ingress/read-cursor tmp-cur)
                     :commit-cursor-fn #(ingress/write-cursor! tmp-cur %)
                     :balance-fn (constantly 25000)}
          flaky-port (reify intel-port/IIntelligencePort
                       (start-session! [this _] this)
                       (generate! [_ _req]
                         (if @boom?
                           (throw (ex-info "mid-turn crash" {}))
                           {:text "recovered"}))
                       (stop-session! [_] nil))
          ctx (runner/init-agent-runtime! {:agent-name "a1"
                                           :self-pubkey "pk-a"
                                           :transport-bundle tx-bundle
                                           :intelligence-port flaky-port})]
      (try
        ;; F1: seeded from persisted cursor 100, NOT 0
        (is (= 100 (:cursor ctx)))
        ;; F3: crash mid-turn must NOT advance persisted cursor
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"mid-turn crash"
                              (runner/drain-agent-events! ctx {:max-events 1})))
        (is (= 100 (ingress/read-cursor tmp-cur)))
        ;; On retry, event 101 succeeds and cursor commits to 101
        (reset! boom? false)
        (let [ctx2 (runner/drain-agent-events! ctx {:max-events 1})]
          (is (= 101 (:cursor ctx2)))
          (is (= 101 (ingress/read-cursor tmp-cur))))
        (finally
          (.delete tmp-cur)))))

  (testing "F4: resolver helpers avoid hardcoded /home/simonpure paths"
    (is (not (str/includes? (slurp "src/bitecho/hive/bindings.clj") "/home/simonpure")))
    (is (not (str/includes? (slurp "src/bitecho/hive/devnet_storage.clj") "/home/simonpure")))
    (let [orig-home (System/getProperty "user.home")]
      (try
        (System/setProperty "user.home" "/tmp/hive-f4-non-simon-home")
        (is (not (str/includes? (bindings/resolve-node-bin nil) "/home/simonpure")))
        (is (not (str/includes? (bindings/resolve-light-node-js nil) "/home/simonpure")))
        (is (not (str/includes? (bindings/resolve-einsum-model nil) "/home/simonpure")))
        (finally
          (if orig-home
            (System/setProperty "user.home" orig-home)
            (System/clearProperty "user.home")))))
    (is (= "/custom/node" (bindings/resolve-node-bin "/custom/node")))
    (is (= "/custom/ln.cjs" (bindings/resolve-light-node-js "/custom/ln.cjs"))))

  (testing "F6+F8: wait-event non-zero exit surfaces loud :diagnose and is collected in runner :diagnostics-log"
    (let [src (ingress/make-bitecho-ingress
               {:state-dir "/tmp/dead"
                :exec-fn (fn [_] {:exit 1 :out "" :err "ECONNREFUSED"})})
          res (event-src/poll-event! src 50 1000)]
      (is (nil? (:event res)))
      (is (= 50 (:cursor res)))
      (is (= :wait-event-failed (get-in res [:diagnose :reason]))))
    (let [src (ingress/make-bitecho-ingress
               {:state-dir "/tmp/dead"
                :exec-fn (fn [_] {:exit 1 :out "" :err "daemon died"})})
          ctx (runner/init-agent-runtime!
               {:agent-name "a1"
                :self-pubkey "pk-a"
                :transport-bundle {:transport :live
                                   :event-source src
                                   :bitecho-handler (fn [_] {:ok true})
                                   :balance-fn (constantly 25000)}
                :intelligence-port (reify intel-port/IIntelligencePort
                                     (start-session! [this _] this)
                                     (generate! [_ _] {:text "ok"})
                                     (stop-session! [_] nil))})
          after (runner/drain-agent-events! ctx {:max-events 1})]
      (is (= 1 (count (:diagnostics-log after))))
      (is (= :wait-event-failed (:reason (first (:diagnostics-log after)))))))

  (testing "Live smoke regression: ingress distinguishes :timeout? true from skipped non-message events"
    (let [src-to (ingress/make-bitecho-ingress
                  {:state-dir "/tmp/ok"
                   :exec-fn (fn [_] {:exit 0 :out "{\"ok\":false,\"error\":\"timeout\"}" :err ""})})
          src-sync (ingress/make-bitecho-ingress
                    {:state-dir "/tmp/ok"
                     :exec-fn (fn [_] {:exit 0 :out "{\"event\":\"auto-sync\",\"timestamp_ms\":12345}" :err ""})})
          r-to (event-src/poll-event! src-to 10 1000)
          r-sync (event-src/poll-event! src-sync 10 1000)]
      (is (nil? (:event r-to)))
      (is (true? (:timeout? r-to)))
      (is (nil? (:event r-sync)))
      (is (not (:timeout? r-sync)))
      (is (= 12345 (:cursor r-sync)))))

  (testing "Live smoke regression: message-received without msg_id/event_id gets unique session:seq id (never collides in dedup)"
    (let [dm1 (ingress/normalize-bitecho-event
               {:event "message-received" :session_id "sess-1" :seq 1 :from "pk-coord" :text "turn 1"})
          dm2 (ingress/normalize-bitecho-event
               {:event "message-received" :session_id "sess-1" :seq 2 :from "pk-coord" :text "turn 2"})]
      (is (= "message-received:sess-1:1" (:id dm1)))
      (is (= "message-received:sess-1:2" (:id dm2)))
      (is (not= (:id dm1) (:id dm2)))))

  (testing "F7: ctl {:ok false} routes to :error-out, not :reply-out"
    (let [ctx (runner/init-agent-runtime!
               {:agent-name "a1"
                :self-pubkey "pk-a"
                :transport-bundle {:transport :live
                                   :event-source (reify event-src/IEventSource
                                                   (poll-event! [_ c _] {:event nil :cursor c})
                                                   (close-source! [_] nil))
                                   :bitecho-handler (fn [_] {:ok false :error "relay-offline"})
                                   :balance-fn (constantly 25000)}
                :intelligence-port (reify intel-port/IIntelligencePort
                                     (start-session! [this _] this)
                                     (generate! [_ _] {:text "hello"})
                                     (stop-session! [_] nil))})
          after (runner/step-agent-turn! ctx {:kind :dm :from "pk-b" :text "ping"})]
      (is (empty? (get-in after [:graph-inst :outbox :reply-out])))
      (is (= :net-command-failed (:reason (first (get-in after [:graph-inst :outbox :error-out])))))))

  (testing "RCA F2/RC3: session_id is preserved end-to-end across ingress -> coordinator -> ctl send"
    (let [dm (ingress/normalize-bitecho-event
              {:event "message-received" :from "pk-2" :session_id "sess-abc" :text "ping" :msg_id "d-sess"})
          seen-cmds (atom [])
          handler (bindings/make-bitecho-ctl-handler
                   {:state-dir "/tmp/test-state"
                    :exec-fn (fn [cmd]
                               (swap! seen-cmds conj cmd)
                               {:exit 0 :out "{\"ok\":true,\"msg_id\":\"m-reply\"}" :err ""})})
          ctx (runner/init-agent-runtime!
               {:agent-name "a1"
                :self-pubkey "pk-a"
                :transport-bundle {:transport :live
                                   :event-source (reify event-src/IEventSource
                                                   (poll-event! [_ c _] {:event nil :cursor c})
                                                   (close-source! [_] nil))
                                   :bitecho-handler handler
                                   :balance-fn (constantly 25000)}
                :intelligence-port (reify intel-port/IIntelligencePort
                                     (start-session! [this _] this)
                                     (generate! [_ _] {:text "pong"})
                                     (stop-session! [_] nil))})]
      (is (= "sess-abc" (:session-id dm)))
      (runner/step-agent-turn! ctx dm)
      (let [cmd (first @seen-cmds)
            pairs (set (partition 2 1 cmd))]
        (is (contains? pairs ["--session-id" "sess-abc"])))))

  (testing "RCA P5/RC6: make-agy-port separates input/output tokens and marks cumulative-only unavailable"
    (let [port-split (bindings/make-agy-port
                      {:model "claude-sonnet-5-5-medium"
                       :send-fn (fn [_]
                                  {:events [{:event "result"
                                             :result {:status "SUCCESS"
                                                      :response "ok"
                                                      :usage {:input_tokens 120 :output_tokens 45 :total_tokens 165}}}]})})
          r1 (intel-port/generate! port-split {:prompt "hi"})
          port-cum (bindings/make-agy-port
                    {:model "claude-sonnet-5-5-medium"
                     :send-fn (fn [_]
                                {:events [{:event "result"
                                           :result {:status "SUCCESS"
                                                    :response "ok"
                                                    :usage {:total_tokens 9000}}}]})})
          r2 (intel-port/generate! port-cum {:prompt "hi"})]
      (is (= 120 (:prompt-tokens r1)))
      (is (= 45 (:new-tokens r1)))
      (is (= :real (:token-accounting r1)))
      (is (nil? (:prompt-tokens r2)))
      (is (nil? (:new-tokens r2)))
      (is (= 9000 (:cumulative-tokens r2)))
      (is (= :unavailable (:token-accounting r2)))))

  (testing "Axiom seq 2197: make-agy-port propagates thinking/cache tokens, num-turns, duration-ms, and scrubbed trace-events"
    (let [port (bindings/make-agy-port
                {:model "claude-sonnet-5-5-medium"
                 :send-fn (fn [_]
                            {:events [{:event "step_update"
                                       :step_update {:step_index 1
                                                     :step_type "tool"
                                                     :state "ACTIVE"
                                                     :tool_name "run_command"
                                                     :tool_info {:name "run_command"
                                                                 :parameters {:CommandLine "echo sk-or-v1-secret1234567890"}}}}
                                      {:event "step_update"
                                       :step_update {:step_index 1
                                                     :step_type "tool"
                                                     :state "DONE"
                                                     :tool_name "run_command"
                                                     :duration_seconds 0.5
                                                     :tool_info {:name "run_command"
                                                                 :parameters {:CommandLine "sha256sum app.cjs # sk-or-v1-secret1234567890"}}}}
                                      {:event "result"
                                       :result {:status "SUCCESS"
                                                :response "done"
                                                :num_turns 2
                                                :duration_seconds 3.5
                                                :usage {:input_tokens 300
                                                        :output_tokens 90
                                                        :thinking_tokens 45
                                                        :cache_read_tokens 1200
                                                        :total_tokens 390}}}]})})
          r (intel-port/generate! port {:prompt "hi"})
          evs (:trace-events r)]
      (is (= 300 (:prompt-tokens r)))
      (is (= 90 (:new-tokens r)))
      (is (= 45 (:thinking-tokens r)))
      (is (= 1200 (:cache-read-tokens r)))
      (is (= 2 (:num-turns r)))
      (is (= 3500 (:duration-ms r)))
      (is (= 1 (:tool-calls r)))
      (is (= 4 (count evs)))
      (is (not (clojure.string/includes? (pr-str evs) "sk-or-v1-secret1234567890"))))))

(defspec ^{:doc "H2 generative invariant: target-subnet filtering never leaks non-target broadcasts, preserves target broadcasts and DMs, and emits counted :non-target-subnet-ignored diagnostics for every dropped broadcast."}
  prop-h2-target-subnet-filter-never-leaks-and-counts-diagnose
  50
  (prop/for-all [target-sub (gen/elements ["bitecho.org/lab-01" "hive/poc" "bitecho.org/dev"])
                 events (gen/vector
                         (gen/one-of
                          [(gen/hash-map
                            :kind (gen/return :broadcast)
                            :subnet-id (gen/elements ["bitecho.org/lab-01" "hive/poc" "bitecho.org/dev" "global"])
                            :id (gen/elements ["b1" "b2" "b3"])
                            :text (gen/return "hello"))
                           (gen/hash-map
                            :kind (gen/return :dm)
                            :subnet-id (gen/elements ["bitecho.org/dev" "global" nil])
                            :id (gen/elements ["d1" "d2"])
                            :text (gen/return "dm"))])
                         1 12)]
                (let [results (mapv #(ingress/filter-event-by-target-subnet target-sub %) events)
                      expected-dropped (count (filter #(and (= :broadcast (:kind %))
                                                            (not= (:subnet-id %) target-sub))
                                                      events))
                      actual-dropped (count (filter #(and (nil? (:event %))
                                                          (= :non-target-subnet-ignored
                                                             (get-in % [:diagnose :reason])))
                                                    results))
                      leaked (filter #(and (some? (:event %))
                                           (= :broadcast (get-in % [:event :kind]))
                                           (not= (get-in % [:event :subnet-id]) target-sub))
                                     results)
                      dms-in (count (filter #(= :dm (:kind %)) events))
                      dms-out (count (filter #(= :dm (get-in % [:event :kind])) results))]
                  (and (= expected-dropped actual-dropped)
                       (empty? leaked)
                       (= dms-in dms-out)))))

(deftest h2-cold-ingress-cursor-filters-non-target-subnets-test
  (testing "H2: cold ingress-cursor.edn skips non-target subscribed subnet broadcasts with counted :diagnose and still drains target subnet events"
    (let [tmp-cur (io/file (System/getProperty "java.io.tmpdir")
                           (str "hive-h2-cold-" (System/nanoTime) ".edn"))
          feed (atom [{:event "broadcast-received" :subnet_id "global" :from "pk-other" :text "old global" :msg_id "g1" :timestamp_ms 100}
                      {:event "broadcast-received" :subnet_id "bitecho.org/dev" :from "pk-other" :text "old dev" :msg_id "d1" :timestamp_ms 200}
                      {:event "broadcast-received" :subnet_id "bitecho.org/lab-01" :from "pk-coord" :text "target msg" :msg_id "t1" :timestamp_ms 300}])
          exec-fn (fn [_cmd]
                    (let [nxt (first @feed)]
                      (if nxt
                        (do (swap! feed rest)
                            {:exit 0 :out (json/write-str nxt) :err ""})
                        {:exit 0 :out "{\"ok\":false,\"error\":\"timeout\"}" :err ""})))
          src (ingress/make-bitecho-ingress
               {:state-dir "/tmp/h2-cold"
                :cursor-file tmp-cur
                :target-subnet-id "bitecho.org/lab-01"
                :exec-fn exec-fn})
          tx-bundle {:transport :live
                     :event-source src
                     :bitecho-handler (fn [_] {:ok true :msg_id "reply-1"})
                     :read-cursor-fn #(ingress/read-cursor tmp-cur)
                     :commit-cursor-fn #(ingress/write-cursor! tmp-cur %)
                     :balance-fn (constantly 25000)}
          ctx (runner/init-agent-runtime!
               {:agent-name "a1"
                :self-pubkey "pk-a"
                :subnet-id "bitecho.org/lab-01"
                :allowed-broadcast-senders #{"pk-coord" "pk-other"}
                :transport-bundle tx-bundle
                :intelligence-port (reify intel-port/IIntelligencePort
                                     (start-session! [this _] this)
                                     (generate! [_ _] {:text "handled-target"})
                                     (stop-session! [_] nil))})]
      (try
        (is (= 0 (:cursor ctx)))
        ;; L1: max-events 1 must NOT be exhausted by 2 skipped non-target events
        (let [after (runner/drain-agent-events! ctx {:max-events 1})
              ignored (filter #(= :non-target-subnet-ignored (:reason %)) (:diagnostics-log after))]
          (is (= 2 (count ignored)))
          (is (= #{"global" "bitecho.org/dev"} (set (map :event-subnet-id ignored))))
          (is (= 300 (:cursor after)))
          (is (= 300 (ingress/read-cursor tmp-cur)))
          (is (= 1 (get-in after [:middleware-state :diagnostics :accepted]))))
        (finally
          (.delete tmp-cur))))))

(defspec ^{:doc "H1+Rule 6 generative invariant: bindings/cmd-map->ctl-args accepts every verb in bitecho.light-node.cli/supported-cli-verbs and rejects unknown verbs fail-closed."}
  prop-h1-bindings-derives-all-cli-verbs
  50
  (prop/for-all [verb (gen/elements cli/supported-cli-verbs)
                 bogus (gen/elements ["bogus-verb" "evil-exec" "unknown-cmd" ""])]
                (let [ok-res (bindings/cmd-map->ctl-args {"cmd" verb})
                      bad-res (bindings/cmd-map->ctl-args {"cmd" bogus})]
                  (and (:ok ok-res)
                       (= verb (first (:args ok-res)))
                       (false? (:ok bad-res))
                       (str/starts-with? (str (:error bad-res)) "unsupported-bitecho-verb:")))))

(deftest h1-bindings-s1-to-s10-verbs-translation-test
  (testing "H1: make-bitecho-ctl-handler supports all S1-S10 domain verbs derived from cli.cljc"
    (let [seen (atom [])
          handler (bindings/make-bitecho-ctl-handler
                   {:state-dir "/tmp/h1-test"
                    :exec-fn (fn [cmd]
                               (swap! seen conj cmd)
                               {:exit 0 :out "{\"ok\":true}" :err ""})})]
      (doseq [cmd-map [{"cmd" "capability-publish" "subnet_id" "bitecho.org/lab-01" "capability_id" "cap-1" "price_echo" 10}
                       {"cmd" "spend-dac-issue" "dac_id" "dac-1" "holder" "pk-h" "max_amount" 5000 "allowed_ops" ["transfer" "lock"]}
                       {"cmd" "directory-register" "nickname" "vec" "domain" "bitecho.org"}
                       {"cmd" "transfer" "recipient" "pk-2" "amount" 100}
                       {"cmd" "lock-intent" "escrow_id" "e1" "amount" 500}
                       {"cmd" "release-intent" "escrow_id" "e1"}
                       {"cmd" "puzzle-eval" "expr" "(+ 1 2)"}
                       {"cmd" "anchor-subnet" "subnet_id" "bitecho.org/lab-01"}
                       {"cmd" "storage-put" "subnet_id" "bitecho.org/lab-01" "slot" "s1" "text" "hello"}
                       {"cmd" "artifact-list" "subnet_id" "bitecho.org/dev"}]]
        (let [res (handler cmd-map)]
          (is (true? (:ok res)) (str "Failed verb: " (get cmd-map "cmd")))))
      (is (= 10 (count @seen)))
      (let [dac-cmd (second @seen)
            dac-pairs (set (partition 2 1 dac-cmd))]
        (is (contains? dac-pairs ["--dac-id" "dac-1"]))
        (is (contains? dac-pairs ["--allowed-ops" "transfer,lock"]))))))
