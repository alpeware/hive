(ns bitecho.hive.caretaker-test
  "Unification IV Wave 4 §B #7 — Strict TDD generative & unit tests for
   Caretaker / `(stop)` attenuated broker handles (Rules 1, 2, 4, 5)."
  (:require [bitecho.hive.bindings :as bindings]
            [bitecho.hive.caretaker :as caretaker]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private gen-cmd-event
  (gen/one-of
   [(gen/tuple (gen/return :invoke)
               (gen/elements ["broadcast" "send" "status" "transfer" "artifact-put"])
               (gen/elements ["hive/poc" "bitecho.org/lab-01" "bitecho.org/dev"])
               (gen/elements [100 500 999 1000 1500])
               gen/boolean)
    (gen/tuple (gen/return :stop)
               (gen/elements [:manual-stop :budget-cut :shutdown]))
    (gen/tuple (gen/return :stale-callback)
               (gen/elements [0 1 2]))]))

(defspec ^{:doc "Rule 1+4+5 model-based command-sequence invariant: caretaker revocation is irreversible, call budgets never overflow, ambient key material is rejected fail-closed, stale generations are counted, and every denial emits a counted :diagnose."}
  prop-caretaker-command-sequence-invariants
  60
  (prop/for-all [max-calls (gen/elements [1 2 3 5])
                 expires-ms (gen/elements [500 1000 2000])
                 events (gen/vector gen-cmd-event 1 20)]
                (let [init (caretaker/make-caretaker-state
                            {:caretaker-id "ct-prop"
                             :allowed-verbs #{"broadcast" "send" "status"}
                             :allowed-subnets #{"hive/poc" "bitecho.org/lab-01"}
                             :max-calls max-calls
                             :expires-ms expires-ms})]
                  (loop [st init
                         evs events
                         ever-stopped? false
                         ok? true]
                    (if (or (not ok?) (empty? evs))
                      ok?
                      (let [ev (first evs)
                            tag (first ev)]
                        (case tag
                          :stop
                          (let [[_ reason] ev
                                [st' effects] (caretaker/revoke-caretaker st reason)]
                            (recur st'
                                   (rest evs)
                                   true
                                   (and (false? (:active? st'))
                                        (>= (:generation st') (:generation st))
                                        (some #(= :diagnose (:effect %)) effects))))

                          :stale-callback
                          (let [[_ cb-gen] ev
                                [st' effects] (caretaker/apply-generation-event st cb-gen {:event :noop})]
                            (if (< cb-gen (:generation st))
                              (recur st'
                                     (rest evs)
                                     ever-stopped?
                                     (and (= (:generation st') (:generation st))
                                          (some #(= :stale-generation-ignored (:reason %)) effects)
                                          (pos? (get-in st' [:diagnostics :stale-generation-ignored] 0))))
                              (recur st' (rest evs) ever-stopped? true)))

                          :invoke
                          (let [[_ verb subnet now-ms inject-key?] ev
                                cmd (cond-> {"cmd" verb "subnet_id" subnet}
                                      inject-key? (assoc "privkey" "deadbeef"))
                                [st' res effects] (caretaker/authorize-caretaker-call st cmd now-ms)
                                allowed? (true? (:allow? res))
                                expected-allow? (and (not ever-stopped?)
                                                     (:active? st)
                                                     (not inject-key?)
                                                     (contains? #{"broadcast" "send" "status"} verb)
                                                     (contains? #{"hive/poc" "bitecho.org/lab-01"} subnet)
                                                     (< (:calls-used st) max-calls)
                                                     (< now-ms expires-ms))]
                            (recur st'
                                   (rest evs)
                                   ever-stopped?
                                   (and (= allowed? expected-allow?)
                                        (<= (:calls-used st') max-calls)
                                        (if ever-stopped? (false? (:active? st')) true)
                                        (if-not allowed?
                                          (and (false? (get-in res [:response :ok]))
                                               (= :capability-denied (get-in res [:response :failure_type]))
                                               (some #(= :diagnose (:effect %)) effects))
                                          true)))))))))))

(deftest caretaker-shell-wrapper-and-attenuated-ctl-handler-test
  (testing "wrap-handler-with-caretaker enforces budget, zero ambient keys, and irreversible (stop!)"
    (let [calls (atom [])
          raw-handler (fn [cmd]
                        (swap! calls conj cmd)
                        {:ok true :verb (get cmd "cmd")})
          {:keys [handler stop! status]}
          (caretaker/wrap-handler-with-caretaker
           raw-handler
           {:caretaker-id "ct-mealy-1"
            :allowed-verbs #{"status" "broadcast"}
            :allowed-subnets #{"bitecho.org/lab-01"}
            :max-calls 2})]
      ;; Allowed call #1
      (is (= {:ok true :verb "status"} (handler {"cmd" "status"})))
      ;; Disallowed verb never reaches raw-handler
      (let [r-verb (handler {"cmd" "transfer" "amount" 100})]
        (is (false? (:ok r-verb)))
        (is (= :capability-denied (:failure_type r-verb))))
      ;; Ambient private key rejected fail-closed
      (let [r-key (handler {"cmd" "status" "holder_privkey_hex" "abcd"})]
        (is (false? (:ok r-key)))
        (is (= "ambient-key-forbidden" (:error r-key))))
      ;; Disallowed subnet rejected fail-closed
      (let [r-sub (handler {"cmd" "broadcast" "subnet_id" "global" "message" "nope"})]
        (is (false? (:ok r-sub)))
        (is (= "subnet-not-allowed" (:error r-sub))))
      ;; Allowed call #2 exhausts budget
      (is (= {:ok true :verb "broadcast"}
             (handler {"cmd" "broadcast" "subnet_id" "bitecho.org/lab-01" "message" "hi"})))
      ;; Call #3 fails closed on budget exhaustion
      (let [r-budget (handler {"cmd" "status"})]
        (is (false? (:ok r-budget)))
        (is (= "caretaker-budget-exhausted" (:error r-budget))))
      ;; Only the 2 allowed calls ever reached raw-handler
      (is (= 2 (count @calls)))
      ;; (stop!) permanently revokes caretaker (idempotent)
      (stop! :test-complete)
      (stop! :test-complete-again)
      (is (false? (:active? (status))))
      (let [r-stopped (handler {"cmd" "status"})]
        (is (false? (:ok r-stopped)))
        (is (= "caretaker-revoked" (:error r-stopped))))
      (is (pos? (get-in (status) [:diagnostics :caretaker-denied] 0)))))

  (testing "bindings/make-attenuated-bitecho-ctl-handler exposes {:handler :stop! :status} with zero ambient keys"
    (let [seen (atom [])
          {:keys [handler stop! status]}
          (bindings/make-attenuated-bitecho-ctl-handler
           {:state-dir "/tmp/ct-test"
            :exec-fn (fn [cmd]
                       (swap! seen conj cmd)
                       {:exit 0 :out "{\"ok\":true}" :err ""})}
           {:allowed-verbs #{"status" "broadcast"}
            :allowed-subnets #{"bitecho.org/lab-01"}
            :max-calls 3})]
      (is (true? (:ok (handler {"cmd" "status"}))))
      (is (false? (:ok (handler {"cmd" "transfer" "recipient" "pk2" "amount" 10}))))
      (stop! :done)
      (is (false? (:ok (handler {"cmd" "status"}))))
      (is (= 1 (count @seen)))
      (is (false? (:active? (status)))))))

(deftest caretaker-lumen-review-m1-m2-l1-regression-test
  (testing "M1: :allowed-subnets enforces subnets CSV/vector and fails closed when default hive/poc subnet is omitted"
    (let [st (caretaker/make-caretaker-state
              {:caretaker-id "ct-m1"
               :allowed-verbs #{"broadcast" "subscribe" "subscribe-subnets"}
               :allowed-subnets #{"bitecho.org/lab-01"}})]
      ;; CSV containing disallowed subnet
      (let [[_ r1 _] (caretaker/authorize-caretaker-call
                      st {"cmd" "subscribe-subnets" "subnets" "bitecho.org/lab-01,global"} 100)]
        (is (false? (:allow? r1)))
        (is (= "subnet-not-allowed" (get-in r1 [:response :error]))))
      ;; Vector containing disallowed subnet
      (let [[_ r2 _] (caretaker/authorize-caretaker-call
                      st {"cmd" "subscribe-subnets" "subnets" ["bitecho.org/lab-01" "bitecho.org/dev"]} 100)]
        (is (false? (:allow? r2)))
        (is (= "subnet-not-allowed" (get-in r2 [:response :error]))))
      ;; Omitted subnet_id on broadcast defaults to hive/poc -> must fail closed when hive/poc not allowed
      (let [[_ r3 _] (caretaker/authorize-caretaker-call
                      st {"cmd" "broadcast" "message" "default-subnet-bypass"} 100)]
        (is (false? (:allow? r3)))
        (is (= "subnet-not-allowed" (get-in r3 [:response :error]))))
      ;; Omitted subnet_id on subscribe defaults to hive/poc -> must fail closed
      (let [[_ r4 _] (caretaker/authorize-caretaker-call
                      st {"cmd" "subscribe"} 100)]
        (is (false? (:allow? r4)))
        (is (= "subnet-not-allowed" (get-in r4 [:response :error]))))
      ;; Authorized subnet in CSV passes
      (let [[_ r5 _] (caretaker/authorize-caretaker-call
                      st {"cmd" "subscribe-subnets" "subnets" "bitecho.org/lab-01"} 100)]
        (is (true? (:allow? r5))))))

  (testing "M2: CLI override & key-file fields (state_dir, identity_dir, privkey_file, key_file, cmd_file) are rejected fail-closed"
    (let [st (caretaker/make-caretaker-state {:caretaker-id "ct-m2" :allowed-verbs #{"status"}})]
      (doseq [bad-key ["state_dir" "state-dir" "identity_dir" "identity-dir"
                       "privkey_file" "privkey-file" "key_file" "key-file"
                       "keystore_passphrase_file" "cmd_file" "cmd-file"]]
        (let [[_ res _] (caretaker/authorize-caretaker-call st {"cmd" "status" bad-key "/tmp/pwn"} 100)]
          (is (false? (:allow? res)) (str "Expected rejection for key: " bad-key))
          (is (= "ambient-key-forbidden" (get-in res [:response :error])))))))

  (testing "L1: non-Named keys do not throw and nested ambient key fields are caught recursively"
    (let [st (caretaker/make-caretaker-state {:caretaker-id "ct-l1" :allowed-verbs #{"status"}})]
      (let [[_ r-ok _] (caretaker/authorize-caretaker-call st {123 "numeric-key" "cmd" "status"} 100)]
        (is (true? (:allow? r-ok))))
      (let [[_ r-nested-map _] (caretaker/authorize-caretaker-call
                                st {"cmd" "status" "meta" {"privkey" "deadbeef"}} 100)]
        (is (false? (:allow? r-nested-map)))
        (is (= "ambient-key-forbidden" (get-in r-nested-map [:response :error]))))
      (let [[_ r-nested-vec _] (caretaker/authorize-caretaker-call
                                st {"cmd" "status" "items" [{"state_dir" "/etc"}]} 100)]
        (is (false? (:allow? r-nested-vec)))
        (is (= "ambient-key-forbidden" (get-in r-nested-vec [:response :error])))))))
