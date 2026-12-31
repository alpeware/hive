(ns bitecho.hive.scenarios.wave4-harness
  "Unification IV — Wave 4 Red-before-Green Harness for Carried Flags (§C Items 7–12).

   Proves deterministically that §C carried flags reproduce RED against pre-Wave-4
   `alpeware/bitecho @ 34c2fb6` and will flip GREEN once Wave 4 lands:
   - C7: Rule 6 completeness — every verb in `cli/supported-cli-verbs` mapped in `cli/command-specs`.
   - C8: `:protocol-mismatch` typed failure record counted in `:diagnostics`.
   - C9: F1 pending-transfer TTL/expiry + counted `:diagnose` for never-finalizing transfers.
   - C10: F3 alias -> canonical-key mapping (`--max-amount` -> `cap`, `--expires-epoch` -> `expiry_epoch`, no parallel spellings).
   - C12: Vector live catch #2 — `plan-pointer-readthrough` plans `/artifact/v1/list` hydration for `capability-list`."
  (:require [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            [bitecho.hub.common :as hub-common]
            [bitecho.hub.dispatch :as hub-dispatch]
            [bitecho.hub.persistence :as hub-persistence]
            [bitecho.hub.storage :as hub-storage]
            [bitecho.hub.sync :as hub-sync]
            [bitecho.light-node.cli :as cli]
            [bitecho.schema :as schema]
            [clojure.string :as str]))

(defn- make-node
  [seed]
  (let [kp (crypto/generate-keypair seed)
        pub (str/lower-case (fressian/bytes->hex (:public kp)))
        st (hub-persistence/init-light-state {:pubkey pub}
                                             {:subnet-id "bitecho.org/dev"
                                              :subscribed-subnets #{"bitecho.org/dev"}
                                              :epoch 10})]
    {:pubkey pub :privkey (:private kp) :state st}))

(defn probe-c7-rule6-command-specs-completeness
  "§C Item 7: Every verb in `cli/supported-cli-verbs` must be declared in `cli/command-specs`."
  []
  (let [all-verbs (set cli/supported-cli-verbs)
        spec-verbs (set (keys schema/command-specs))
        missing (sort (remove spec-verbs all-verbs))]
    {:item :C7
     :ok? (empty? missing)
     :evidence {:supported-count (count all-verbs)
                :spec-count (count spec-verbs)
                :missing-count (count missing)
                :missing-sample (vec (take 10 missing))}}))

(defn probe-c8-protocol-mismatch-typed-record
  "§C Item 8: Unknown/unmapped protocol command must emit typed `:protocol-mismatch`
   failure record and increment `:diagnostics :protocol-mismatch`."
  []
  (let [{:keys [state privkey]} (make-node "wave4-c8")
        res (hub-dispatch/handle-command state {"cmd" "nonexistent-protocol-verb-v99"} privkey)
        resp (hub-common/fx-reply res)
        st' (:state res)
        ft (or (get resp "failure_type") (get-in resp ["detail" "failure_type"]))
        diag-count (long (or (get-in st' [:diagnostics :protocol-mismatch]) 0))]
    {:item :C8
     :ok? (and (false? (get resp "ok"))
               (= "protocol-mismatch" (str ft))
               (pos? diag-count))
     :evidence {:ok (get resp "ok")
                :error (get resp "error")
                :failure-type ft
                :diagnostics-protocol-mismatch diag-count}}))

(defn probe-c9-f1-pending-transfer-ttl-expiry
  "§C Item 9: A pending transfer that never finalizes across many epochs (without a
   `:network-generation` bump) must expire via TTL and emit a counted `:diagnose`
   so it cannot permanently wedge `[:account :seq]`."
  []
  (let [alice (make-node "wave4-c9-alice")
        bob (make-node "wave4-c9-bob")
        st0 (-> (:state alice)
                (assoc :account {:balance 10000 :spendable 10000 :seq 0 :deps []}
                       :transfer-seq 0
                       :epoch 10
                       :network-generation 1))
        tx-res (hub-dispatch/handle-command st0
                                            {"cmd" "transfer"
                                             "recipient" (:pubkey bob)
                                             "amount" 100}
                                            (:privkey alice))
        st1 (:state tx-res)
        ;; Far-future finalized snapshot (epoch +100) where tx #1 never finalized (seq still 0)
        snap {:pubkey (:pubkey alice)
              :balance 10000
              :spendable 10000
              :seq 0
              :deps []
              :finalized-epoch 110
              :network-generation 1}
        st2 (hub-sync/apply-verified-chain-state-snapshot st1 snap)
        seq-after (get-in st2 [:account :seq])
        pending-after (:pending-transfer-seq st2)
        diag-expired (long (or (get-in st2 [:diagnostics :pending-transfer-expired])
                               (get-in st2 [:diagnostics :pending-transfer-seq-expired])
                               0))]
    {:item :C9
     :ok? (and (= 0 seq-after)
               (nil? pending-after)
               (pos? diag-expired))
     :evidence {:seq-after-tx (get-in st1 [:account :seq])
                :pending-epoch (:pending-transfer-epoch st1)
                :seq-after-stale-snap seq-after
                :pending-after-stale-snap pending-after
                :diag-expired diag-expired}}))

(defn probe-c10-f3-alias-canonical-keys
  "§C Item 10: `--max-amount` and `--expires-epoch` on `spend-dac-issue` must resolve
   to canonical keys (`cap`, `expiry_epoch`) without emitting duplicate parallel spellings
   (`max_amount`, `expires_epoch`)."
  []
  (let [m (cli/build-cmd-map "spend-dac-issue"
                             ["--dac-id" "dac-c10"
                              "--holder" "aabbcc"
                              "--max-amount" "5000"
                              "--expires-epoch" "999"
                              "--allowed-ops" "transfer"])]
    {:item :C10
     :ok? (and (= 5000 (get m "cap"))
               (= 999 (get m "expiry_epoch"))
               (not (contains? m "max_amount"))
               (not (contains? m "expires_epoch")))
     :evidence {:built-cmd-map m}}))

(defn probe-c12-capability-list-readthrough-plan
  "§C Item 12 (Vector live catch #2): `plan-pointer-readthrough` must plan an HTTP
   `/artifact/v1/list` prefix hydration for `capability-list` instead of `{:needed? false}`."
  []
  (let [{:keys [state]} (make-node "wave4-c12")
        plan (hub-storage/plan-pointer-readthrough state
                                                   "capability-list"
                                                   {"cmd" "capability-list"
                                                    "subnet_id" "bitecho.org/dev"})]
    {:item :C12
     :ok? (true? (:needed? plan))
     :evidence {:plan plan}}))

(defn run-all-wave4-probes
  "Runs all 5 Wave 4 §C Red-before-Green probes and returns an aggregate report."
  []
  (let [probes [(probe-c7-rule6-command-specs-completeness)
                (probe-c8-protocol-mismatch-typed-record)
                (probe-c9-f1-pending-transfer-ttl-expiry)
                (probe-c10-f3-alias-canonical-keys)
                (probe-c12-capability-list-readthrough-plan)]
        red-count (count (remove :ok? probes))
        green-count (count (filter :ok? probes))]
    {:total (count probes)
     :red-count red-count
     :green-count green-count
     :probes probes}))
