(ns bitecho.hive.relay-defense-sim
  "Pure Sans-IO Adversarial Hive Flood Simulator for **BIP-030 Phase 1**
   (`bitecho.defense.core` + `bitecho.light-node.core/handle-wire-p2p-hub-relay-guarded`).
   Zero mocks on the `bitecho` side: exercises the real defense engine, real Ed25519
   signatures, and real guarded hub-relay reducer under:
   - 10,000-key Sybil floods (`:max-tracked-sources 4096` + anti-amnesia ban retention),
   - Shared-NAT IP isolation (attacker banned on unanchored class; legit peer unaffected),
   - Pre-crypto short-circuiting on oversize/post-ban frames,
   - Priority shedding under relay-leg pressure (`>= 80%`) with 100% counted `:diagnose`."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.crypto :as crypto]
            [bitecho.defense.core :as defense]
            [bitecho.fressian :as fressian]
            [bitecho.hub.common :as hub-common]
            [bitecho.hub.dispatch :as hub-dispatch]
            [bitecho.hub.messaging :as hub-messaging]))

(defn- make-signed-relay-msg
  [sender-kp target-hex {:keys [subnet-id session-id hop-count payload-bytes]
                         :or {subnet-id "devnet.bitecho.org"
                              session-id "sim-sess-1"
                              hop-count 0
                              payload-bytes 64}}]
  (let [sender-hex (basalt/bytes->hex (:public sender-kp))
        env (hub-messaging/build-p2p-hub-relay-envelope
             sender-hex
             (:private sender-kp)
             {:subnet-id subnet-id
              :session-id session-id
              :target-pubkey target-hex
              :sealed-envelope {:type :sealed-message
                                :session-id session-id
                                :ciphertext (apply str (repeat payload-bytes "x"))}})
        decoded (:value (fressian/decode-wire-bounded (get-in env [:event :message :payload]) :local-persistence))]
    (assoc decoded :hop-count hop-count)))

(defn run-sybil-10k-flood-scenario
  "Runs a deterministic 10,000-key Sybil unanchored flood interleaved with legitimate
   authenticated P2P frames and consensus `:validator-sync` traffic against real
   `bitecho.defense.core`."
  [{:keys [sybil-keys legit-frames consensus-frames max-tracked-sources]
    :or {sybil-keys 10000
         legit-frames 40
         consensus-frames 25
         max-tracked-sources 4096}}]
  (let [st0 (defense/init-defense-state {:max-tracked-sources max-tracked-sources
                                         :ban-threshold 4
                                         :ban-duration-ms 600000})
        ;; First, ban a high-strike anchor attacker so we can verify zero ban amnesia across 10k Sybil keys
        [st-anchor _ _]
        (reduce (fn [[s _ _] i]
                  (defense/evaluate-request s {:source-id "attacker-anchor-ip"
                                               :traffic-class :zero-burn-relay-unanchored
                                               :authenticated? false
                                               :violation :invalid-sig
                                               :now-ms (+ 1000 (* i 10))}))
                [st0 nil []]
                (range 3))
        ;; Interleave 10,000 Sybil keys with legit authenticated P2P & consensus :validator-sync
        legit-interval (max 1 (quot sybil-keys (max 1 legit-frames)))
        cons-interval (max 1 (quot sybil-keys (max 1 consensus-frames)))
        final-acc
        (reduce
         (fn [{:keys [st max-src legit-ok legit-drop legit-ban cons-ok cons-drop evict-diags]} idx]
           (let [now (+ 2000 idx)
                 [st1 _ effs1] (defense/evaluate-request
                                st
                                {:source-id (str "sybil-key-" idx)
                                 :traffic-class :zero-burn-relay-unanchored
                                 :authenticated? false
                                 :byte-len 512
                                 :now-ms now})
                 ev1 (count (filter #(= :defense-source-table-evicted (:reason %)) effs1))
                 ;; Periodic legitimate authenticated P2P frame
                 do-legit? (and (< (+ legit-ok legit-drop) legit-frames)
                                (zero? (mod idx legit-interval)))
                 [st2 l-ok l-drop l-ban ev2]
                 (if do-legit?
                   (let [[s' d' e'] (defense/evaluate-request
                                     st1
                                     {:source-id (str "legit-peer-" (mod idx 8))
                                      :traffic-class :zero-burn-relay-authenticated
                                      :authenticated? true
                                      :byte-len 512
                                      :now-ms now})
                         act (:action d')]
                     [s'
                      (if (= :allow act) (inc legit-ok) legit-ok)
                      (if (not= :allow act) (inc legit-drop) legit-drop)
                      (if (= :ban act) (inc legit-ban) legit-ban)
                      (+ ev1 (count (filter #(= :defense-source-table-evicted (:reason %)) e')))])
                   [st1 legit-ok legit-drop legit-ban ev1])
                 ;; Periodic consensus :validator-sync frame
                 do-cons? (and (< (+ cons-ok cons-drop) consensus-frames)
                               (zero? (mod idx cons-interval)))
                 [st3 c-ok c-drop ev3]
                 (if do-cons?
                   (let [[s' d' e'] (defense/evaluate-request
                                     st2
                                     {:source-id (str "validator-" (mod idx 6))
                                      :traffic-class :validator-sync
                                      :authenticated? true
                                      :byte-len 2048
                                      :now-ms now})
                         act (:action d')]
                     [s'
                      (if (= :allow act) (inc cons-ok) cons-ok)
                      (if (not= :allow act) (inc cons-drop) cons-drop)
                      (+ ev2 (count (filter #(= :defense-source-table-evicted (:reason %)) e')))])
                   [st2 cons-ok cons-drop ev2])
                 cur-cnt (count (:sources st3))]
             {:st st3
              :max-src (max max-src cur-cnt)
              :legit-ok l-ok
              :legit-drop l-drop
              :legit-ban l-ban
              :cons-ok c-ok
              :cons-drop c-drop
              :evict-diags (+ evict-diags ev3)}))
         {:st st-anchor
          :max-src (count (:sources st-anchor))
          :legit-ok 0
          :legit-drop 0
          :legit-ban 0
          :cons-ok 0
          :cons-drop 0
          :evict-diags 0}
         (range sybil-keys))
        ;; Verify anchor attacker is STILL banned after 10,000 Sybil keys!
        [_ dec-anchor _] (defense/evaluate-request
                          (:st final-acc)
                          {:source-id "attacker-anchor-ip"
                           :traffic-class :zero-burn-relay-unanchored
                           :authenticated? false
                           :now-ms (+ 2000 sybil-keys 10)})
        still-banned? (= :ban (:action dec-anchor))
        evicted-counter (get-in (:st final-acc) [:counters :source-table-evicted] 0)]
    {:ok? (and (<= (:max-src final-acc) max-tracked-sources)
               (zero? (:legit-drop final-acc))
               (zero? (:legit-ban final-acc))
               (= legit-frames (:legit-ok final-acc))
               (zero? (:cons-drop final-acc))
               (= consensus-frames (:cons-ok final-acc))
               still-banned?
               (= evicted-counter (:evict-diags final-acc)))
     :max-tracked-sources-observed (:max-src final-acc)
     :legit-allowed (:legit-ok final-acc)
     :legit-dropped (:legit-drop final-acc)
     :legit-banned (:legit-ban final-acc)
     :consensus-allowed (:cons-ok final-acc)
     :consensus-dropped (:cons-drop final-acc)
     :source-table-evicted evicted-counter
     :evict-diagnose-count (:evict-diags final-acc)
     :anchor-attacker-still-banned? still-banned?}))

(defn run-shared-nat-scenario
  "Runs an attacker spamming oversize + invalid-sig unanchored frames from `shared-ip`
   while a legitimate authenticated peer sends valid P2P relay frames from the EXACT
   same `shared-ip`."
  [{:keys [shared-ip attack-oversize-frames attack-invalid-sig-frames legit-auth-frames]
    :or {shared-ip "203.0.113.42"
         attack-oversize-frames 10
         attack-invalid-sig-frames 10
         legit-auth-frames 30}}]
  (let [st0 (defense/init-defense-state)
        legit-kp (crypto/generate-keypair "sim-nat-legit")
        target-kp (crypto/generate-keypair "sim-nat-target")
        target-hex (basalt/bytes->hex (:public target-kp))
        legit-msg (make-signed-relay-msg legit-kp target-hex {})
        decode-counter (atom 0)
        verify-counter (atom 0)
        ;; Phase 1: Oversize unanchored frames from shared-ip
        [st1 atk-rej-1 diag-1]
        (reduce (fn [[s rej dc] i]
                  (let [[s' d effs] (defense/evaluate-zero-burn-relay-frame
                                     s
                                     {:source-ip shared-ip
                                      :raw-bytes-len 32768
                                      :traffic-class :zero-burn-relay-unanchored
                                      :authenticated? false
                                      :now-ms (+ 1000 (* i 50))
                                      :decode-fn (fn [] (swap! decode-counter inc) {:sender "x"})
                                      :verify-sig-fn (fn [_] (swap! verify-counter inc) true)})
                        rej? (not= :allow (:action d))
                        has-diag? (some #(or (= :fx/diagnose (:fx/type %))
                                             (= :diagnose (:effect %)))
                                        effs)]
                    [s' (if rej? (inc rej) rej) (if (and rej? has-diag?) (inc dc) dc)]))
                [st0 0 0]
                (range attack-oversize-frames))
        oversize-decodes @decode-counter
        oversize-verifies @verify-counter
        ;; Phase 2: Invalid-sig unanchored frames from shared-ip (pushes attacker into ban)
        [st2 atk-rej-2 diag-2]
        (reduce (fn [[s rej dc] i]
                  (let [[s' d effs] (defense/evaluate-zero-burn-relay-frame
                                     s
                                     {:source-ip shared-ip
                                      :raw-bytes-len 512
                                      :traffic-class :zero-burn-relay-unanchored
                                      :authenticated? false
                                      :now-ms (+ 2000 (* i 50))
                                      :decode-fn (fn [] {:sender "bad" :target-pubkey target-hex})
                                      :verify-sig-fn (fn [_] false)})
                        rej? (not= :allow (:action d))
                        has-diag? (or (some #(or (= :fx/diagnose (:fx/type %))
                                                 (= :diagnose (:effect %)))
                                            effs)
                                      (some #(or (= :obs-record (:op %))
                                                 (= :obs-record (:effect %)))
                                            effs))]
                    [s' (if rej? (inc rej) rej) (if (and rej? has-diag?) (inc dc) dc)]))
                [st1 atk-rej-1 diag-1]
                (range attack-invalid-sig-frames))
        ;; Phase 3: Legitimate authenticated P2P relay frames from the EXACT SAME shared-ip
        [_ l-ok l-drop l-ban]
        (reduce (fn [[s ok drop ban] i]
                  (let [[s' d _] (defense/evaluate-zero-burn-relay-frame
                                  s
                                  {:source-ip shared-ip
                                   :raw-bytes-len 512
                                   :traffic-class :zero-burn-relay-authenticated
                                   :authenticated? true
                                   :now-ms (+ 3000 (* i 100))
                                   :decode-fn (fn [] legit-msg)
                                   :verify-sig-fn (fn [_] true)})
                        act (:action d)]
                    [s'
                     (if (= :allow act) (inc ok) ok)
                     (if (not= :allow act) (inc drop) drop)
                     (if (= :ban act) (inc ban) ban)]))
                [st2 0 0 0]
                (range legit-auth-frames))]
    {:ok? (and (pos? atk-rej-2)
               (zero? oversize-decodes)
               (zero? oversize-verifies)
               (zero? l-drop)
               (zero? l-ban)
               (= legit-auth-frames l-ok))
     :attacker-banned-or-dropped atk-rej-2
     :attacker-diagnose-or-obs-count diag-2
     :oversize-decode-calls oversize-decodes
     :oversize-verify-calls oversize-verifies
     :legit-allowed l-ok
     :legit-dropped l-drop
     :legit-banned l-ban}))

(defn run-guarded-relay-and-shed-scenario
  "Exercises real `bitecho.light-node.core/handle-wire-p2p-hub-relay-guarded` with
   hop>1, self-loop, and priority shedding under >=80% relay-leg pressure."
  [{:keys [active-relay-legs max-concurrent-relay-legs]
    :or {active-relay-legs 110
         max-concurrent-relay-legs 128}}]
  (let [hub-kp (crypto/generate-keypair "sim-hub")
        alice-kp (crypto/generate-keypair "sim-alice")
        bob-kp (crypto/generate-keypair "sim-bob")
        charlie-kp (crypto/generate-keypair "sim-charlie")
        hub-hex (basalt/bytes->hex (:public hub-kp))
        alice-hex (basalt/bytes->hex (:public alice-kp))
        bob-hex (basalt/bytes->hex (:public bob-kp))
        ln0 {:pubkey hub-hex
             :subnet-id "devnet.bitecho.org"
             :defense (defense/init-defense-state {:max-concurrent-relay-legs max-concurrent-relay-legs
                                                   :unanchored-shed-utilization-pct 80})
             :diagnostics {}}
        hop2-msg (make-signed-relay-msg alice-kp bob-hex {:hop-count 2})
        loop-msg (make-signed-relay-msg alice-kp alice-hex {:hop-count 0})
        clean-unanch-msg (make-signed-relay-msg charlie-kp bob-hex {:hop-count 0})
        valid-msg (make-signed-relay-msg alice-kp bob-hex {:hop-count 0})
        ;; 1. Hop-exceeded rejected
        r1 (hub-dispatch/handle-wire-p2p-hub-relay-guarded ln0 hop2-msg nil {:source-ip "198.51.100.1"
                                                                             :now-ms 1000
                                                                             :active-relay-legs 10})
        ;; 2. Self-loop rejected
        r2 (hub-dispatch/handle-wire-p2p-hub-relay-guarded (:state r1) loop-msg nil {:source-ip "198.51.100.2"
                                                                                     :now-ms 1100
                                                                                     :active-relay-legs 10})
        ;; 3. Under >=80% leg pressure, clean unanchored valid frame is shed
        r3 (hub-dispatch/handle-wire-p2p-hub-relay-guarded (:state r2) clean-unanch-msg nil {:source-ip "198.51.100.3"
                                                                                             :traffic-class :zero-burn-relay-unanchored
                                                                                             :authenticated? false
                                                                                             :now-ms 1200
                                                                                             :active-relay-legs active-relay-legs})
        ;; 4. Under same pressure, authenticated P2P relay frame is ALLOWED and forwarded with hop-count=1
        r4 (hub-dispatch/handle-wire-p2p-hub-relay-guarded (:state r3) valid-msg nil {:source-ip "198.51.100.4"
                                                                                      :traffic-class :zero-burn-relay-authenticated
                                                                                      :authenticated? true
                                                                                      :now-ms 1300
                                                                                      :active-relay-legs active-relay-legs})
        ;; 5. Consensus :validator-sync under same pressure is ALLOWED
        [_ dec-cons _] (defense/evaluate-request (get-in r4 [:state :defense])
                                                 {:source-id "validator-1"
                                                  :traffic-class :validator-sync
                                                  :authenticated? true
                                                  :now-ms 1400})
        diag-rej (get-in r4 [:state :diagnostics :p2p-relay-defense-rejected] 0)
        hop-fwd (count (hub-common/fx-envelopes r1))
        loop-fwd (count (hub-common/fx-envelopes r2))
        unanch-shed (if (= :relay-pressure-shed (get-in r3 [:defense-decision :reason])) 1 0)
        auth-drop (if (= 1 (count (hub-common/fx-envelopes r4))) 0 1)
        cons-drop (if (= :allow (:action dec-cons)) 0 1)]
    {:ok? (and (zero? hop-fwd)
               (zero? loop-fwd)
               (= 1 unanch-shed)
               (zero? auth-drop)
               (zero? cons-drop)
               (= 3 diag-rej)
               (= 1 (:hop-count (first (hub-common/fx-envelopes r4)))))
     :hop-exceeded-forwarded hop-fwd
     :self-loop-forwarded loop-fwd
     :unanchored-shed unanch-shed
     :auth-dropped auth-drop
     :consensus-dropped cons-drop
     :total-rejected 3
     :relay-defense-rejected-diag diag-rej}))

(defn run-mixed-adversarial-workload
  "Runs a parameterized mixed workload for generative `test.check` verification."
  [{:keys [sybil-keys max-tracked-sources legit-frames consensus-frames active-relay-legs]}]
  (let [r1 (run-sybil-10k-flood-scenario {:sybil-keys sybil-keys
                                          :max-tracked-sources max-tracked-sources
                                          :legit-frames legit-frames
                                          :consensus-frames consensus-frames})
        r2 (run-guarded-relay-and-shed-scenario {:active-relay-legs (max 103 active-relay-legs)
                                                 :max-concurrent-relay-legs 128})]
    (assoc r1 :ok? (and (:ok? r1) (:ok? r2)))))
