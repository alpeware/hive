(ns bitecho.hive.live-integration-test
  "Strict TDD generative tests (`AGENTS.md` Rules 1, 2, 5) for `bitecho.hive.live-integration`
   (BIP-059 Live-Network Integration Scenario Suite `LIVE-INT-1..6` pure evaluator & renderer)."
  (:require [bitecho.hive.live-integration :as li]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private healthy-relay-base
  {:ok? true
   :finalized-epoch 332300
   :state-save-p95-ms 8.0
   :event-loop-lag-p95-ms 25.0
   :heap-used-mib 64.0
   :sc4-errors 0
   :halt-errors 0
   :stalled? false
   :require-pqc? true
   :require-pqc-validator-qc? true
   :validator-pqc-qc-ready? true
   :cell-shadow-active? false
   :envelope-v2 {:read-enabled? true
                 :emit-enabled? false
                 :pin-enforce? false
                 :pin-persist? false
                 :tx-v2 0}})

#?(:clj
   (deftest sc1-live-integration-purity-test
     (testing "SC-1: src/bitecho/hive/live_integration.cljc has 0 atoms, 0 wall-clock calls, 0 unseeded rand calls"
       (let [src (slurp "src/bitecho/hive/live_integration.cljc")]
         (is (not (re-find #"\(\s*atom\b|\(\s*swap!\b|\(\s*reset!\b" src)))
         (is (not (re-find #"System/currentTimeMillis|js/Date\.now|\.now\s+js/Date" src)))
         (is (not (re-find #"\(\s*rand\b|\(\s*rand-int\b|\(\s*rand-nth\b" src)))))))

(deftest prop-fleet-parity-skew-and-hard-hold-test
  (testing "Any finalized-epoch skew > max-epoch-skew or any flipped hard-hold MUST fail closed"
    (let [res (tc/quick-check
               60
               (prop/for-all [base-epoch (gen/choose 1000 500000)
                              skew (gen/choose 0 10)
                              max-skew (gen/choose 1 4)
                              emit-on? gen/boolean
                              pin-enf? gen/boolean
                              tx-v2 (gen/choose 0 3)
                              cell-on? gen/boolean]
                             (let [s1 (assoc healthy-relay-base :relay "https://ns1.bitecho.org"
                                             :finalized-epoch base-epoch
                                             :cell-shadow-active? cell-on?
                                             :envelope-v2 {:read-enabled? true
                                                           :emit-enabled? emit-on?
                                                           :pin-enforce? pin-enf?
                                                           :pin-persist? false
                                                           :tx-v2 tx-v2})
                                   s2 (assoc healthy-relay-base :relay "https://ns2.bitecho.org"
                                             :finalized-epoch (+ base-epoch skew))
                                   s3 (assoc healthy-relay-base :relay "https://ns3.bitecho.org"
                                             :finalized-epoch base-epoch)
                                   ev (li/evaluate-fleet-parity [s1 s2 s3] {:max-epoch-skew max-skew})
                                   expected-ok? (and (<= skew max-skew)
                                                     (not emit-on?)
                                                     (not pin-enf?)
                                                     (zero? tx-v2)
                                                     (not cell-on?))]
                               (and (= expected-ok? (:ok? ev))
                                    (= skew (:epoch-skew ev))
                                    (if (or emit-on? pin-enf? (pos? tx-v2) cell-on?)
                                      (boolean (seq (:hard-hold-violations ev)))
                                      (empty? (:hard-hold-violations ev))))))
               :seed 20261221)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-sri-matrix-split-brain-and-tamper-test
  (testing "Any SRI mismatch or cross-endpoint bundle hash divergence MUST fail closed"
    (let [res (tc/quick-check
               50
               (prop/for-all [tamper-sri? gen/boolean
                              split-brain? gen/boolean
                              missing-sci? gen/boolean]
                             (let [h-chat "sha384-chatAAA"
                                   h-br "sha384-brBBB"
                                   h-sci "sha384-sciCCC"
                                   good-ep (fn [ep]
                                             {:endpoint ep
                                              :index-ok? true
                                              :bundles {"chat.js" {:ok? true :declared-sri h-chat :computed-sri h-chat}
                                                        "bitecho-browser.js" {:ok? true :declared-sri h-br :computed-sri h-br}
                                                        "bitecho-sci.js" {:ok? true :declared-sri h-sci :computed-sri h-sci}}})
                                   ep1 (good-ep "https://ns1.bitecho.org")
                                   ep2 (cond-> (good-ep "https://ns2.bitecho.org")
                                         tamper-sri? (assoc-in [:bundles "chat.js" :computed-sri] "sha384-TAMPERED")
                                         split-brain? (assoc-in [:bundles "bitecho-browser.js"]
                                                                {:ok? true :declared-sri "sha384-ALT" :computed-sri "sha384-ALT"})
                                         missing-sci? (assoc-in [:bundles "bitecho-sci.js" :ok?] false))
                                   ev (li/evaluate-sri-matrix [ep1 ep2] {:required-bundles ["chat.js" "bitecho-browser.js" "bitecho-sci.js"]})
                                   expected-ok? (and (not tamper-sri?) (not split-brain?) (not missing-sci?))]
                               (= expected-ok? (:ok? ev))))
               :seed 20261222)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-adversarial-probes-fail-closed-test
  (testing "Any accepted adversarial probe, HTTP 5xx, or stalled/regressed epoch MUST fail closed"
    (let [res (tc/quick-check
               50
               (prop/for-all [accepted? gen/boolean
                              http-5xx? gen/boolean
                              epoch-before (gen/choose 100 500000)
                              epoch-delta (gen/choose -2 5)]
                             (let [probes [{:id :tampered-sig :rejected? (not accepted?) :http-status (if http-5xx? 500 400)}
                                           {:id :wrong-net :rejected? true :http-status 400}
                                           {:id :polyglot-v2 :rejected? true :http-status 400}
                                           {:id :classical-ed25519 :rejected? true :http-status 400}
                                           {:id :sci-eval-http :rejected? true :http-status 403}
                                           {:id :billion-laughs :rejected? true :http-status 400}]
                                   ev (li/evaluate-adversarial-probes
                                       {:probes probes
                                        :required-probe-ids [:tampered-sig :wrong-net :polyglot-v2
                                                             :classical-ed25519 :sci-eval-http :billion-laughs]
                                        :epoch-before epoch-before
                                        :epoch-after (+ epoch-before epoch-delta)})
                                   expected-ok? (and (not accepted?)
                                                     (not http-5xx?)
                                                     (>= epoch-delta 0))]
                               (= expected-ok? (:ok? ev))))
               :seed 20261223)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-suite-verdict-completeness-and-report-test
  (testing "Suite passes iff all 6 LIVE-INT scenarios pass with zero hard-hold violations"
    (let [res (tc/quick-check
               50
               (prop/for-all [drop-one? gen/boolean
                              fail-one? gen/boolean
                              hold-violation? gen/boolean]
                             (let [base (into {} (map (fn [sid] [sid {:status :pass :duration-ms 42 :details {}}])
                                                      li/scenario-ids))
                                   results (cond-> base
                                             drop-one? (dissoc :live-int-6-tracker-fold)
                                             fail-one? (assoc-in [:live-int-4-envelope-v2-relay :status] :fail))
                                   holds (if hold-violation? [:envelope-v2-emit-enabled] [])
                                   verdict (li/evaluate-live-integration-suite
                                            {:wave-sha "99195f1"
                                             :hard-hold-violations holds
                                             :scenario-results results})
                                   md (li/render-markdown-report verdict)
                                   expected-ok? (and (not drop-one?) (not fail-one?) (not hold-violation?))]
                               (and (= expected-ok? (:ok? verdict))
                                    (= "bip059-live-int-v1" (:suite-version verdict))
                                    (str/includes? md "99195f1")
                                    (str/includes? md (if expected-ok? "PASS" "FAIL")))))
               :seed 20261224)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-fleet-parity-expect-env2-emit-opt-in-test
  (testing "Opt-in :expect-env2-emit? true (Phase C1/C3) expects emit=true & permits tx-v2>0 while still blocking cell/pin holds"
    (let [res (tc/quick-check
               50
               (prop/for-all [emit-on? gen/boolean
                              pin-enf? gen/boolean
                              pin-per? gen/boolean
                              tx-v2 (gen/choose 0 5)
                              cell-on? gen/boolean]
                             (let [mk (fn [relay]
                                        (assoc healthy-relay-base
                                               :relay relay
                                               :cell-shadow-active? cell-on?
                                               :envelope-v2 {:read-enabled? true
                                                             :emit-enabled? emit-on?
                                                             :pin-enforce? pin-enf?
                                                             :pin-persist? pin-per?
                                                             :tx-v2 tx-v2}))
                                   samples [(mk "https://ns1.bitecho.org")
                                            (mk "https://ns2.bitecho.org")
                                            (mk "https://ns3.bitecho.org")]
                                   ev (li/evaluate-fleet-parity samples {:expect-env2-emit? true})
                                   expected-ok? (and emit-on?
                                                     (not pin-enf?)
                                                     (not pin-per?)
                                                     (not cell-on?))]
                               (and (= expected-ok? (:ok? ev))
                                    (= (not emit-on?)
                                       (boolean (some #{:envelope-v2-emit-expected-true}
                                                      (:hard-hold-violations ev))))
                                    (not (some #{:envelope-v2-emit-enabled :envelope-v2-tx-nonzero}
                                               (:hard-hold-violations ev))))))
               :seed 20261225)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-fleet-parity-expect-fleet-env2-pin-persist-opt-in-test
  (testing "Opt-in :expect-fleet-env2-pin-persist? true requires pin-persist=true on relays while ALWAYS blocking pin-enforce=true & cell-shadow"
    (let [res (tc/quick-check
               60
               (prop/for-all [opt-in? gen/boolean
                              emit-on? gen/boolean
                              pin-enf? gen/boolean
                              pin-per? gen/boolean
                              cell-on? gen/boolean]
                             (let [mk (fn [relay]
                                        (assoc healthy-relay-base
                                               :relay relay
                                               :cell-shadow-active? cell-on?
                                               :envelope-v2 {:read-enabled? true
                                                             :emit-enabled? emit-on?
                                                             :pin-enforce? pin-enf?
                                                             :pin-persist? pin-per?
                                                             :tx-v2 2}))
                                   samples [(mk "https://ns1.bitecho.org")
                                            (mk "https://ns2.bitecho.org")
                                            (mk "https://ns3.bitecho.org")]
                                   ev (li/evaluate-fleet-parity
                                       samples
                                       {:expect-env2-emit? true
                                        :expect-fleet-env2-pin-persist? opt-in?})
                                   expected-ok? (and emit-on?
                                                     (= opt-in? pin-per?)
                                                     (not pin-enf?)
                                                     (not cell-on?))]
                               (and (= expected-ok? (:ok? ev))
                                    (= pin-enf?
                                       (boolean (some #{:envelope-v2-pin-enforce-enabled}
                                                      (:hard-hold-violations ev))))
                                    (if opt-in?
                                      (= (not pin-per?)
                                         (boolean (some #{:envelope-v2-pin-persist-expected-true}
                                                        (:hard-hold-violations ev))))
                                      (= pin-per?
                                         (boolean (some #{:envelope-v2-pin-persist-enabled}
                                                        (:hard-hold-violations ev))))))))
               :seed 20261226)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-fleet-parity-expect-fleet-env2-pin-enforce-opt-in-test
  (testing "Opt-in :expect-fleet-env2-pin-enforce? true (Gate 3) requires pin-enforce=true on relays while ALWAYS blocking cell-shadow"
    (let [res (tc/quick-check
               60
               (prop/for-all [opt-in? gen/boolean
                              emit-on? gen/boolean
                              pin-enf? gen/boolean
                              pin-per? gen/boolean
                              cell-on? gen/boolean]
                             (let [mk (fn [relay]
                                        (assoc healthy-relay-base
                                               :relay relay
                                               :cell-shadow-active? cell-on?
                                               :envelope-v2 {:read-enabled? true
                                                             :emit-enabled? emit-on?
                                                             :pin-enforce? pin-enf?
                                                             :pin-persist? pin-per?
                                                             :tx-v2 2}))
                                   samples [(mk "https://ns1.bitecho.org")
                                            (mk "https://ns2.bitecho.org")
                                            (mk "https://ns3.bitecho.org")]
                                   ev (li/evaluate-fleet-parity
                                       samples
                                       {:expect-env2-emit? true
                                        :expect-fleet-env2-pin-persist? true
                                        :expect-fleet-env2-pin-enforce? opt-in?})
                                   expected-ok? (and emit-on?
                                                     pin-per?
                                                     (= opt-in? pin-enf?)
                                                     (not cell-on?))]
                               (and (= expected-ok? (:ok? ev))
                                    (= cell-on?
                                       (boolean (some #{:cell-shadow-active}
                                                      (:hard-hold-violations ev))))
                                    (if opt-in?
                                      (= (not pin-enf?)
                                         (boolean (some #{:envelope-v2-pin-enforce-expected-true}
                                                        (:hard-hold-violations ev))))
                                      (= pin-enf?
                                         (boolean (some #{:envelope-v2-pin-enforce-enabled}
                                                        (:hard-hold-violations ev))))))))
               :seed 20261227)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-fleet-parity-expect-fleet-pre-auth-cookie-enforce-opt-in-test
  (testing "Opt-in :expect-fleet-pre-auth-cookie-enforce? true (Gate 4) requires pre-auth-cookie-enforce=true on relays while failing closed without opt-in and ALWAYS blocking cell-shadow"
    (let [res (tc/quick-check
               60
               (prop/for-all [opt-in? gen/boolean
                              pre-auth-enf? gen/boolean
                              cell-on? gen/boolean]
                             (let [mk (fn [relay]
                                        (assoc healthy-relay-base
                                               :relay relay
                                               :cell-shadow-active? cell-on?
                                               :pre-auth-cookie-enforce? pre-auth-enf?
                                               :envelope-v2 {:read-enabled? true
                                                             :emit-enabled? true
                                                             :pin-enforce? true
                                                             :pin-persist? true
                                                             :tx-v2 2}))
                                   samples [(mk "https://ns1.bitecho.org")
                                            (mk "https://ns2.bitecho.org")
                                            (mk "https://ns3.bitecho.org")]
                                   ev (li/evaluate-fleet-parity
                                       samples
                                       {:expect-env2-emit? true
                                        :expect-fleet-env2-pin-persist? true
                                        :expect-fleet-env2-pin-enforce? true
                                        :expect-fleet-pre-auth-cookie-enforce? opt-in?})
                                   expected-ok? (and (= opt-in? pre-auth-enf?)
                                                     (not cell-on?))]
                               (and (= expected-ok? (:ok? ev))
                                    (= cell-on?
                                       (boolean (some #{:cell-shadow-active}
                                                      (:hard-hold-violations ev))))
                                    (if opt-in?
                                      (= (not pre-auth-enf?)
                                         (boolean (some #{:pre-auth-cookie-enforce-expected-true}
                                                        (:hard-hold-violations ev))))
                                      (= pre-auth-enf?
                                         (boolean (some #{:pre-auth-cookie-enforce-enabled}
                                                        (:hard-hold-violations ev))))))))
               :seed 20261228)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-fleet-parity-expect-fleet-cell-shadow-read-only-opt-in-test
  (testing "Opt-in :expect-fleet-cell-shadow-read-only? true (Wave 50) requires shadow-read-only + healthy=true + error-count=0 and ALWAYS blocks write-cutover modes"
    (let [res (tc/quick-check
               80
               (prop/for-all [opt-in? gen/boolean
                              cs-mode (gen/elements [nil "disabled" "shadow-read-only" "genesis-reserved" "active-cutover"])
                              cs-healthy? gen/boolean
                              cs-errors (gen/choose 0 3)]
                             (let [active? (boolean (and cs-mode (not= "disabled" cs-mode)))
                                   mk (fn [relay]
                                        (assoc healthy-relay-base
                                               :relay relay
                                               :cell-shadow-active? active?
                                               :cell-shadow-mode cs-mode
                                               :cell-shadow-healthy? cs-healthy?
                                               :cell-shadow-error-count cs-errors
                                               :pre-auth-cookie-enforce? true
                                               :envelope-v2 {:read-enabled? true
                                                             :emit-enabled? true
                                                             :pin-enforce? true
                                                             :pin-persist? true
                                                             :tx-v2 2}))
                                   samples [(mk "https://ns1.bitecho.org")
                                            (mk "https://ns2.bitecho.org")
                                            (mk "https://ns3.bitecho.org")]
                                   ev (li/evaluate-fleet-parity
                                       samples
                                       {:expect-env2-emit? true
                                        :expect-fleet-env2-pin-persist? true
                                        :expect-fleet-env2-pin-enforce? true
                                        :expect-fleet-pre-auth-cookie-enforce? true
                                        :expect-fleet-cell-shadow-read-only? opt-in?})
                                   read-only-mode? (= "shadow-read-only" cs-mode)
                                   cutover-mode? (contains? #{"genesis-reserved" "active-cutover"} cs-mode)
                                   expected-ok? (if opt-in?
                                                  (and read-only-mode? cs-healthy? (zero? cs-errors))
                                                  (not active?))]
                               (and (= expected-ok? (:ok? ev))
                                    (if opt-in?
                                      (and (= cutover-mode?
                                              (boolean (some #{:cell-shadow-write-cutover-prohibited}
                                                             (:hard-hold-violations ev))))
                                           (= (not read-only-mode?)
                                              (boolean (some #{:cell-shadow-read-only-expected}
                                                             (:hard-hold-violations ev))))
                                           (if read-only-mode?
                                             (and (= (not cs-healthy?)
                                                     (boolean (some #{:cell-shadow-unhealthy}
                                                                    (:hard-hold-violations ev))))
                                                  (= (pos? cs-errors)
                                                     (boolean (some #{:cell-shadow-parity-error}
                                                                    (:hard-hold-violations ev)))))
                                             true))
                                      (= active?
                                         (boolean (some #{:cell-shadow-active}
                                                        (:hard-hold-violations ev))))))))
               :seed 20261229)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-fleet-parity-expect-fleet-cell-shadow-active-cutover-opt-in-test
  (testing "Opt-in :expect-fleet-cell-shadow-active-cutover? true (Gate G-C2a Gen-2) requires mode=active-cutover + healthy=true + error-count=0 and rejects disabled/shadow-read-only/genesis-reserved"
    (let [res (tc/quick-check
               80
               (prop/for-all [opt-in? gen/boolean
                              cs-mode (gen/elements [nil "disabled" "shadow-read-only" "genesis-reserved" "active-cutover"])
                              cs-healthy? gen/boolean
                              cs-errors (gen/choose 0 3)]
                             (let [active? (boolean (and cs-mode (not= "disabled" cs-mode)))
                                   mk (fn [relay]
                                        (assoc healthy-relay-base
                                               :relay relay
                                               :cell-shadow-active? active?
                                               :cell-shadow-mode cs-mode
                                               :cell-shadow-healthy? cs-healthy?
                                               :cell-shadow-error-count cs-errors
                                               :pre-auth-cookie-enforce? true
                                               :envelope-v2 {:read-enabled? true
                                                             :emit-enabled? true
                                                             :pin-enforce? true
                                                             :pin-persist? true
                                                             :tx-v2 2}))
                                   samples [(mk "https://ns1.bitecho.org")
                                            (mk "https://ns2.bitecho.org")
                                            (mk "https://ns3.bitecho.org")]
                                   ev (li/evaluate-fleet-parity
                                       samples
                                       {:expect-env2-emit? true
                                        :expect-fleet-env2-pin-persist? true
                                        :expect-fleet-env2-pin-enforce? true
                                        :expect-fleet-pre-auth-cookie-enforce? true
                                        :expect-fleet-cell-shadow-active-cutover? opt-in?})
                                   active-cutover-mode? (= "active-cutover" cs-mode)
                                   expected-ok? (if opt-in?
                                                  (and active-cutover-mode? cs-healthy? (zero? cs-errors))
                                                  (not active?))]
                               (and (= expected-ok? (:ok? ev))
                                    (if opt-in?
                                      (and (= (not active-cutover-mode?)
                                              (boolean (some #{:cell-shadow-active-cutover-expected}
                                                             (:hard-hold-violations ev))))
                                           (if active-cutover-mode?
                                             (and (= (not cs-healthy?)
                                                     (boolean (some #{:cell-shadow-unhealthy}
                                                                    (:hard-hold-violations ev))))
                                                  (= (pos? cs-errors)
                                                     (boolean (some #{:cell-shadow-parity-error}
                                                                    (:hard-hold-violations ev)))))
                                             true))
                                      (= active?
                                         (boolean (some #{:cell-shadow-active}
                                                        (:hard-hold-violations ev))))))))
               :seed 20261230)]
      (is (:pass? res) (pr-str res)))))

(deftest prop-fleet-parity-snapshot-quorum-gate-test
  (testing "INC-2026-12-29: :min-snapshot-quorum fails closed whenever any relay returns fewer than required unique validator snapshots"
    (let [res (tc/quick-check
               60
               (prop/for-all [min-q (gen/choose 1 6)
                              c1 (gen/choose 0 6)
                              c2 (gen/choose 0 6)
                              c3 (gen/choose 0 6)]
                             (let [samples [(assoc healthy-relay-base :relay "https://ns1.bitecho.org" :snapshot-quorum-count c1)
                                            (assoc healthy-relay-base :relay "https://ns2.bitecho.org" :snapshot-quorum-count c2)
                                            (assoc healthy-relay-base :relay "https://ns3.bitecho.org" :snapshot-quorum-count c3)]
                                   ev (li/evaluate-fleet-parity samples {:min-snapshot-quorum min-q})
                                   all-met? (and (>= c1 min-q) (>= c2 min-q) (>= c3 min-q))]
                               (and (= all-met? (:ok? ev))
                                    (= (not all-met?)
                                       (boolean (some #{:insufficient-snapshot-quorum} (:issues ev))))
                                    (= (count (filter #(< % min-q) [c1 c2 c3]))
                                       (count (:snapshot-quorum-failures ev))))))
               :seed 20261231)]
      (is (:pass? res) (pr-str res)))))
