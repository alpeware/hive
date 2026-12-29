(ns bitecho.hive.live-integration
  "Pure Sans-IO (`AGENTS.md` Rule 2) evaluator and report renderer for the BIP-059
   Live-Network Integration Scenario Suite (`LIVE-INT-1..6`).

   - `0` atoms, `0` I/O, `0` wall-clock calls, `0` unseeded randomness.
   - Fails closed on any missing/corrupt sample, epoch skew breach, SRI split-brain,
     accepted adversarial probe, HTTP 5xx crash, or hard-hold flip."
  (:require [bitecho.hive.soak-gate :as sg]
            [clojure.string :as str]))

(def suite-version
  "Version identifier for the BIP-059 live-network integration suite."
  "bip059-live-int-v1")

(def scenario-ids
  "Ordered canonical IDs of the 6 BIP-059 live-network integration scenarios."
  [:live-int-1-fleet-parity
   :live-int-2-artifact-lifecycle
   :live-int-3-canary-active-sri
   :live-int-4-envelope-v2-relay
   :live-int-5-cli-and-cursor
   :live-int-6-tracker-fold])

(def scenario-titles
  "Human-readable titles for each LIVE-INT scenario."
  {:live-int-1-fleet-parity "LIVE-INT-1: Multi-node fleet /statusz & /healthz parity + hard-hold guard"
   :live-int-2-artifact-lifecycle "LIVE-INT-2: Live bitecho.org/dev artifact put -> get --sync -> seq+1 lifecycle"
   :live-int-3-canary-active-sri "LIVE-INT-3: Live active.edn + canary.edn 2-of-3 PQC + 4/4 endpoint SRI matrix"
   :live-int-4-envelope-v2-relay "LIVE-INT-4: Live signed ML-DSA-65 Envelope v2 + adversarial negative probes"
   :live-int-5-cli-and-cursor "LIVE-INT-5: Isolated :soak-probe strict CLI matrix, cursor continuity & binary_sha256"
   :live-int-6-tracker-fold "LIVE-INT-6: Live 4-actor tracker fetch & deterministic fold-actor-logs consistency"})

(defn evaluate-fleet-parity
  "Pure evaluator for `LIVE-INT-1` across live relay `/statusz` samples.
   Checks reachability, `finalized-epoch` skew `<= max-epoch-skew`, BIP-048 §7.2
   telemetry ceilings, strict PQC readiness, and overnight hard-hold invariants.
   When `:expect-env2-emit?` is truthy (opt-in `--expect-env2-emit` for Phase C1/C3),
   requires `:emit-enabled? true` and permits `:tx-v2 > 0`.
   When `:expect-fleet-env2-pin-persist?` is truthy (opt-in `--expect-fleet-env2-pin-persist`
   for separate full-node pin-persist shadow flip), requires `:pin-persist? true`.
   When `:expect-fleet-env2-pin-enforce?` is truthy (opt-in `--expect-fleet-env2-pin-enforce`
   for Gate 3 enforcement), requires `:pin-enforce? true`.
   When `:expect-fleet-pre-auth-cookie-enforce?` is truthy (opt-in `--expect-fleet-pre-auth-cookie-enforce`
   for Gate 4 enforcement), requires `:pre-auth-cookie-enforce? true`.
   When `:expect-fleet-cell-shadow-read-only?` is truthy (opt-in `--expect-fleet-cell-shadow-read-only`
   for Wave 50 read-only shadow parity), requires `:cell-shadow-mode` in `{\"shadow-read-only\" \"read-only\"}`,
   `:cell-shadow-healthy? true`, and `:cell-shadow-error-count == 0`, while ALWAYS failing closed on
   any write-cutover / genesis-reserved mode.
   When `:expect-fleet-cell-shadow-active-cutover?` is truthy (opt-in `--expect-fleet-cell-shadow-active-cutover`
   for Gen-2 Gate `G-C2a` active Cell write cutover), requires `:cell-shadow-mode == \"active-cutover\"`,
   `:cell-shadow-healthy? true`, and `:cell-shadow-error-count == 0`."
  [samples & [{:keys [max-epoch-skew min-relays min-snapshot-quorum expect-env2-emit?
                      expect-fleet-env2-pin-persist? expect-fleet-env2-pin-enforce?
                      expect-fleet-pre-auth-cookie-enforce? expect-fleet-cell-shadow-read-only?
                      expect-fleet-cell-shadow-active-cutover?]
               :or {max-epoch-skew 2 min-relays 3 min-snapshot-quorum nil expect-env2-emit? false
                    expect-fleet-env2-pin-persist? false expect-fleet-env2-pin-enforce? false
                    expect-fleet-pre-auth-cookie-enforce? false expect-fleet-cell-shadow-read-only? false
                    expect-fleet-cell-shadow-active-cutover? false}}]]
  (let [xs (vec (or samples []))
        ok-xs (vec (filter :ok? xs))
        unreachable (vec (keep #(when-not (:ok? %) (or (:relay %) :unknown)) xs))
        epochs (mapv #(long (or (:finalized-epoch %) 0)) ok-xs)
        min-ep (if (seq epochs) (apply min epochs) 0)
        max-ep (if (seq epochs) (apply max epochs) 0)
        skew (if (seq epochs) (- max-ep min-ep) 0)
        agg-telemetry (if (seq ok-xs)
                        {:state-save-p95-ms (apply max (map #(double (or (:state-save-p95-ms %) 0.0)) ok-xs))
                         :event-loop-lag-p95-ms (apply max (map #(double (or (:event-loop-lag-p95-ms %) 0.0)) ok-xs))
                         :heap-used-mib (apply max (map #(double (or (:heap-used-mib %) 0.0)) ok-xs))
                         :sc4-errors (apply + (map #(long (or (:sc4-errors %) 0)) ok-xs))
                         :halt-errors (apply + (map #(long (or (:halt-errors %) 0)) ok-xs))
                         :unhandled-restarts 0
                         :stalled? (boolean (some :stalled? ok-xs))}
                        {:state-save-p95-ms 9999.0
                         :event-loop-lag-p95-ms 9999.0
                         :heap-used-mib 9999.0
                         :sc4-errors 1
                         :halt-errors 1
                         :unhandled-restarts 1
                         :stalled? true})
        telemetry-breaches (sg/check-telemetry-ceilings agg-telemetry)
        pqc-missing (vec (keep (fn [s]
                                 (when-not (and (true? (:require-pqc? s))
                                                (true? (:require-pqc-validator-qc? s))
                                                (true? (:validator-pqc-qc-ready? s)))
                                   (or (:relay s) :unknown)))
                               ok-xs))
        hard-hold-violations
        (vec
         (distinct
          (mapcat
           (fn [s]
             (let [e2 (:envelope-v2 s)
                   cs-mode (some-> (:cell-shadow-mode s) str str/trim str/lower-case)
                   cs-ro? (contains? #{"shadow-read-only" "read-only"} cs-mode)
                   cs-active-cutover? (= "active-cutover" cs-mode)
                   cs-cutover? (and (true? (:cell-shadow-active? s)) (not cs-ro?))
                   cs-err-cnt (long (or (:cell-shadow-error-count s) 0))]
               (cond-> []
                 (and (not expect-fleet-cell-shadow-read-only?)
                      (not expect-fleet-cell-shadow-active-cutover?)
                      (true? (:cell-shadow-active? s))) (conj :cell-shadow-active)
                 (and (true? expect-fleet-cell-shadow-read-only?) cs-cutover?) (conj :cell-shadow-write-cutover-prohibited)
                 (and (true? expect-fleet-cell-shadow-read-only?) (not cs-ro?)) (conj :cell-shadow-read-only-expected)
                 (and (true? expect-fleet-cell-shadow-read-only?) cs-ro? (not (true? (:cell-shadow-healthy? s)))) (conj :cell-shadow-unhealthy)
                 (and (true? expect-fleet-cell-shadow-read-only?) cs-ro? (pos? cs-err-cnt)) (conj :cell-shadow-parity-error)
                 (and (true? expect-fleet-cell-shadow-active-cutover?) (not cs-active-cutover?)) (conj :cell-shadow-active-cutover-expected)
                 (and (true? expect-fleet-cell-shadow-active-cutover?) cs-active-cutover? (not (true? (:cell-shadow-healthy? s)))) (conj :cell-shadow-unhealthy)
                 (and (true? expect-fleet-cell-shadow-active-cutover?) cs-active-cutover? (pos? cs-err-cnt)) (conj :cell-shadow-parity-error)
                 (and (not expect-fleet-pre-auth-cookie-enforce?) (true? (:pre-auth-cookie-enforce? s))) (conj :pre-auth-cookie-enforce-enabled)
                 (and (true? expect-fleet-pre-auth-cookie-enforce?) (not (true? (:pre-auth-cookie-enforce? s)))) (conj :pre-auth-cookie-enforce-expected-true)
                 (and (not expect-env2-emit?) (true? (:emit-enabled? e2))) (conj :envelope-v2-emit-enabled)
                 (and (true? expect-env2-emit?) (not (true? (:emit-enabled? e2)))) (conj :envelope-v2-emit-expected-true)
                 (and (not expect-fleet-env2-pin-enforce?) (true? (:pin-enforce? e2))) (conj :envelope-v2-pin-enforce-enabled)
                 (and (true? expect-fleet-env2-pin-enforce?) (not (true? (:pin-enforce? e2)))) (conj :envelope-v2-pin-enforce-expected-true)
                 (and (not expect-fleet-env2-pin-persist?) (true? (:pin-persist? e2))) (conj :envelope-v2-pin-persist-enabled)
                 (and (true? expect-fleet-env2-pin-persist?) (not (true? (:pin-persist? e2)))) (conj :envelope-v2-pin-persist-expected-true)
                 (and (not expect-env2-emit?) (integer? (:tx-v2 e2)) (pos? (long (:tx-v2 e2)))) (conj :envelope-v2-tx-nonzero))))
           ok-xs)))
        snapshot-quorum-failures
        (if (and (integer? min-snapshot-quorum) (pos? (long min-snapshot-quorum)))
          (vec (keep (fn [s]
                       (let [cnt (long (or (:snapshot-quorum-count s) 0))]
                         (when (< cnt (long min-snapshot-quorum))
                           {:relay (or (:relay s) :unknown)
                            :count cnt
                            :required (long min-snapshot-quorum)})))
                     ok-xs))
          [])
        issues (cond-> []
                 (< (count ok-xs) (long min-relays)) (conj :insufficient-healthy-relays)
                 (seq unreachable) (conj :unreachable-relays)
                 (and (seq epochs) (not (pos? min-ep))) (conj :non-positive-epoch)
                 (> skew (long max-epoch-skew)) (conj :epoch-skew-exceeded)
                 (seq telemetry-breaches) (conj :telemetry-ceiling-breach)
                 (seq pqc-missing) (conj :pqc-enforcement-missing)
                 (seq hard-hold-violations) (conj :hard-hold-violation)
                 (seq snapshot-quorum-failures) (conj :insufficient-snapshot-quorum))]
    {:ok? (empty? issues)
     :relay-count (count xs)
     :healthy-count (count ok-xs)
     :unreachable unreachable
     :min-epoch min-ep
     :max-epoch max-ep
     :epoch-skew skew
     :telemetry agg-telemetry
     :telemetry-breaches telemetry-breaches
     :pqc-missing pqc-missing
     :hard-hold-violations hard-hold-violations
     :snapshot-quorum-failures snapshot-quorum-failures
     :issues issues}))

(defn evaluate-sri-matrix
  "Pure evaluator for `LIVE-INT-3` across `/app/` bundle endpoints.
   Verifies every endpoint served HTTP 200 index + required bundles, every declared
   `integrity` SHA-384 matches computed raw-byte SHA-384, and all endpoints agree
   on byte-identical bundle hashes (zero split-brain)."
  [endpoint-results & [{:keys [required-bundles min-endpoints]
                        :or {required-bundles ["chat.js" "bitecho-browser.js" "bitecho-sci.js"]
                             min-endpoints 1}}]]
  (let [eps (vec (or endpoint-results []))
        req-bs (vec (or required-bundles []))
        bad-index (vec (keep #(when-not (:index-ok? %) (or (:endpoint %) :unknown)) eps))
        bundle-failures
        (vec
         (for [ep eps
               b req-bs
               :let [info (get-in ep [:bundles b])
                     ok? (and (true? (:ok? info))
                              (string? (:computed-sri info))
                              (not (str/blank? (:computed-sri info)))
                              (or (nil? (:declared-sri info))
                                  (= (:declared-sri info) (:computed-sri info))))]
               :when (not ok?)]
           {:endpoint (:endpoint ep)
            :bundle b
            :reason (cond
                      (not (:ok? info)) :fetch-failed
                      (str/blank? (str (:computed-sri info))) :missing-computed-sri
                      :else :sri-mismatch)}))
        split-brain
        (vec
         (for [b req-bs
               :let [hashes (->> eps
                                 (keep #(get-in % [:bundles b :computed-sri]))
                                 distinct
                                 vec)]
               :when (> (count hashes) 1)]
           {:bundle b :distinct-hashes hashes}))
        issues (cond-> []
                 (< (count eps) (long min-endpoints)) (conj :insufficient-endpoints)
                 (seq bad-index) (conj :index-fetch-failed)
                 (seq bundle-failures) (conj :bundle-sri-failed)
                 (seq split-brain) (conj :endpoint-split-brain))]
    {:ok? (empty? issues)
     :endpoints-checked (count eps)
     :bad-index bad-index
     :bundle-failures bundle-failures
     :split-brain split-brain
     :issues issues}))

(defn evaluate-adversarial-probes
  "Pure evaluator for `LIVE-INT-4` negative adversarial probes.
   Requires every required probe ID to be present, rejected (`:rejected? true`),
   non-5xx (`< 500`), and fleet epoch non-regressing (`epoch-after >= epoch-before`)."
  [{:keys [probes required-probe-ids epoch-before epoch-after]}]
  (let [by-id (into {} (map (fn [p] [(:id p) p]) (or probes [])))
        req-ids (vec (or required-probe-ids []))
        missing (vec (remove #(contains? by-id %) req-ids))
        accepted (vec (keep (fn [id]
                              (when-let [p (get by-id id)]
                                (when-not (true? (:rejected? p)) id)))
                            req-ids))
        server-errors (vec (keep (fn [id]
                                   (when-let [p (get by-id id)]
                                     (let [st (:http-status p)]
                                       (when (and (integer? st) (>= (long st) 500))
                                         {:id id :http-status st}))))
                                 req-ids))
        ep-ok? (and (integer? epoch-before)
                    (integer? epoch-after)
                    (pos? (long epoch-before))
                    (>= (long epoch-after) (long epoch-before)))
        issues (cond-> []
                 (seq missing) (conj :missing-probes)
                 (seq accepted) (conj :adversarial-probe-accepted)
                 (seq server-errors) (conj :relay-5xx-error)
                 (not ep-ok?) (conj :epoch-regressed-or-invalid))]
    {:ok? (empty? issues)
     :probes-checked (count by-id)
     :missing missing
     :accepted accepted
     :server-errors server-errors
     :epoch-before epoch-before
     :epoch-after epoch-after
     :issues issues}))

(defn evaluate-live-integration-suite
  "Pure top-level evaluator for `LIVE-INT-1..6`.
   Returns `{:suite-version ... :wave-sha ... :ok? bool :passed-count n :total-count 6 ...}`."
  [{:keys [wave-sha hard-hold-violations scenario-results]}]
  (let [res (or scenario-results {})
        holds (vec (distinct (or hard-hold-violations [])))
        missing (vec (remove #(contains? res %) scenario-ids))
        failed (vec (filter #(and (contains? res %)
                                  (not= :pass (:status (get res %))))
                            scenario-ids))
        passed (vec (filter #(= :pass (:status (get res %))) scenario-ids))
        block-reasons (cond-> []
                        (seq missing) (conj :missing-scenarios)
                        (seq failed) (conj :failed-scenarios)
                        (seq holds) (conj :hard-hold-violation))]
    {:suite-version suite-version
     :wave-sha (str (or wave-sha "unknown"))
     :ok? (empty? block-reasons)
     :passed-count (count passed)
     :total-count (count scenario-ids)
     :passed passed
     :missing missing
     :failed failed
     :hard-hold-violations holds
     :block-reasons block-reasons
     :scenario-results res}))

(defn render-markdown-report
  "Pure deterministic Markdown report renderer for `evaluate-live-integration-suite` output."
  [{:keys [wave-sha ok? passed-count total-count hard-hold-violations block-reasons scenario-results]}]
  (let [status-str (if ok? "PASS" "FAIL")
        rows (for [sid scenario-ids
                   :let [r (get scenario-results sid)
                         st (if r (str/upper-case (name (or (:status r) :unknown))) "MISSING")
                         dur (or (:duration-ms r) 0)
                         note (or (:summary r) "")]]
               (str "| `" (name sid) "` | " (get scenario-titles sid (name sid))
                    " | **" st "** | " dur " ms | " note " |"))]
    (str "# BIP-059 Live-Network Integration Report (`" suite-version "`)\n\n"
         "- **Target SHA:** `" wave-sha "`\n"
         "- **Overall Verdict:** **" status-str "** (`" passed-count "/" total-count "` scenarios passed)\n"
         "- **Hard-Hold Violations:** `" (if (seq hard-hold-violations) (pr-str hard-hold-violations) "NONE (all holds strictly OFF)") "`\n"
         (when (seq block-reasons)
           (str "- **Block Reasons:** `" (pr-str block-reasons) "`\n"))
         "\n| Scenario | Scope | Status | Duration | Summary |\n"
         "|---|---|---|---|---|\n"
         (str/join "\n" rows)
         "\n")))
