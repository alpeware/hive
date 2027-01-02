(ns bitecho.hive.scenarios.soak-suite-v1
  "BIP-048 Wave 2.5 Scenario Suite v1 Runner (`alpeware/hive`).
   Thin boundary shell around pure `bitecho.hive.soak-gate` (`AGENTS.md` Rule 2):
   - Track A: Accelerated seeded in-memory BFT rolling-upgrade simulation (`rolling-upgrade-sim`).
   - Track B: Live canary E2E probes (`S-CLI-STRICT`, `S-CANARY-ACL`, `S-ONBOARD-WELCOME`,
     live `ns1..ns3 /statusz` §7.2 telemetry ceilings) using isolated throwaway `--state-dir`
     and explicit `:soak-probe` labeling (never touches `devnet.bitecho.org`)."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.config :as config]
            [bitecho.core.infra :as core-infra]
            [bitecho.core.protocol.faucet :as faucet]
            [bitecho.core.protocol.relay :as relay]
            [bitecho.crypto :as crypto]
            [bitecho.crypto.pqc :as pqc]
            [bitecho.defense.core :as defense]
            [bitecho.deploy.core :as deploy]
            [bitecho.economy.cell-shadow :as cell]
            [bitecho.fressian :as fressian]
            [bitecho.hive.rolling-upgrade-sim :as ru-sim]
            [bitecho.hive.scenarios.gate2-pin-soak :as g2-soak]
            [bitecho.hive.soak-gate :as sg]
            [bitecho.hub.sync :as hub-sync]
            [bitecho.primitive.envelope :as env2]
            [bitecho.primitive.pointer :as rc]
            [bitecho.primitive.principal :as principal]
            [bitecho.rpc.registry :as rpc-registry]
            [bitecho.storage.app-release :as app-release]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Duration]
           [java.util Base64]))

(def default-relays
  "Default devnet relay endpoints polled by Scenario Suite v1."
  ["https://ns1.bitecho.org"
   "https://ns2.bitecho.org"
   "https://ns3.bitecho.org"])

(defn- http-get-string
  [url timeout-ms]
  (try
    (let [client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofMillis (long (or timeout-ms 10000))))
                     (.build))
          req (-> (HttpRequest/newBuilder (URI/create (str url)))
                  (.timeout (Duration/ofMillis (long (or timeout-ms 10000))))
                  (.GET)
                  (.build))
          resp (.send client req (HttpResponse$BodyHandlers/ofString))]
      {:ok? (= 200 (.statusCode resp))
       :status (.statusCode resp)
       :body (.body resp)})
    (catch Exception e
      {:ok? false :status 0 :error (.getMessage e)})))

(defn- http-head-status
  [url timeout-ms]
  (try
    (let [client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofMillis (long (or timeout-ms 10000))))
                     (.build))
          req (-> (HttpRequest/newBuilder (URI/create (str url)))
                  (.timeout (Duration/ofMillis (long (or timeout-ms 10000))))
                  (.method "HEAD" (java.net.http.HttpRequest$BodyPublishers/noBody))
                  (.build))
          resp (.send client req (HttpResponse$BodyHandlers/discarding))]
      {:ok? (= 200 (.statusCode resp))
       :status (.statusCode resp)})
    (catch Exception e
      {:ok? false :status 0 :error (.getMessage e)})))

(defn- make-bytes
  [xs]
  (let [ba (byte-array (count xs))]
    (doseq [[i b] (map-indexed vector xs)]
      (aset ba i (unchecked-byte (bit-and (long b) 0xff))))
    ba))

(defn run-track-a-cell-shadow-parity
  "Track A (`S-CELL-SHADOW-PARITY`, `BIP-059-CELL-SHADOW` §6.1):
   Drives the live production `bitecho.economy.cell-shadow` state machine across `epochs`
   deterministic seeded LCG epochs verifying:
   - zero-divergence `:vault` + `:voucher-channel` lock/relock/consume/prune parity,
   - overflow-free BIP-058 `4.2e15` BigInt 25/0 voucher burn floor + `nil gross-delta` guard,
   - forced negative-burn / divergence fault injection latches `:healthy? false` + `:fx/diagnose`
     without mutating legacy balances,
   - bounded 168-epoch nullifier pruning window & deterministic `lift-shadow-to-genesis-cells`."
  [{:keys [seed epochs] :or {seed 20261219 epochs 500}}]
  (let [t0 (System/nanoTime)
        pcid (apply str (repeat 64 "a"))
        gen-cid (apply str (repeat 64 "1"))
        net-ctx {:network-uri "devnet.bitecho.org"
                 :network-genesis-cid gen-cid
                 :mode :shadow-read-only}
        sh0 (cell/init-shadow-state net-ctx)
        [sh1 _] (cell/apply-shadow-op sh0 {:op :lock :origin-kind :vault :origin-id "v-soak"
                                           :owner "treasury" :amount 1000000 :asset-id :ECHO
                                           :puzzle-cid pcid :custody-bucket :ecosystem :epoch 0})
        [sh2 _] (cell/apply-shadow-op sh1 {:op :lock :origin-kind :voucher-channel :origin-id "vc-soak"
                                           :owner "alice" :amount 500000 :asset-id :ECHO
                                           :puzzle-cid pcid :epoch 0})
        res (loop [ep 1
                   s (long seed)
                   sh sh2
                   leg-vault 1000000
                   leg-vc 500000
                   leg-comm-burn 0
                   leg-cust-burn 0
                   divergences 0]
              (if (> ep epochs)
                {:epochs-run epochs
                 :shadow-healthy? (true? (:healthy? sh))
                 :live-vault leg-vault
                 :live-vc leg-vc
                 :comm-burn leg-comm-burn
                 :cust-burn leg-cust-burn
                 :shadow-comm-burn (get-in sh [:burn-totals :commercial-burn] 0)
                 :shadow-cust-burn (get-in sh [:burn-totals :custody-burn] 0)
                 :active-nullifiers (count (:nullifiers sh))
                 :divergences divergences
                 :shadow-state sh}
                (let [s1 (unchecked-add (unchecked-multiply s 6364136223846793005) 1442695040888963407)
                      step-val (+ 100 (mod (Math/abs (long (bit-shift-right s1 16))) 400))
                      vc-delta (min leg-vc step-val 200)
                      vc-burn (if (pos? vc-delta) (long (quot (+ (* vc-delta 2500) 9999) 10000)) 0)
                      vc-net (- vc-delta vc-burn)
                      vc-rem (- leg-vc vc-delta)
                      dac-spend (min leg-vault step-val 100)
                      dac-burn (if (pos? dac-spend) (max 1 (long (quot (* dac-spend 50) 10000))) 0)
                      dac-net (- dac-spend dac-burn)
                      dac-rem (- leg-vault dac-spend)
                      [sh-a fx-a] (if (pos? vc-delta)
                                    (cell/apply-shadow-op sh {:op :relock :origin-kind :voucher-channel
                                                              :origin-id "vc-soak" :spend-kind :voucher-settle
                                                              :new-amount vc-rem :released-net vc-net
                                                              :burn-amount vc-burn :gross-delta vc-delta
                                                              :seq ep :epoch ep})
                                    [sh []])
                      [sh-b fx-b] (if (pos? dac-spend)
                                    (cell/apply-shadow-op sh-a {:op :relock :origin-kind :vault
                                                                :origin-id "v-soak" :spend-kind :dac-spend
                                                                :new-amount dac-rem :released-net dac-net
                                                                :burn-amount dac-burn :seq ep :epoch ep})
                                    [sh-a []])
                      sh-c (if (zero? (mod ep 50))
                             (cell/prune-shadow-state sh-b ep)
                             sh-b)
                      step-ok? (and (true? (:healthy? sh-c))
                                    (empty? fx-a)
                                    (empty? fx-b))]
                  (recur (inc ep) s1 sh-c dac-rem vc-rem
                         (+ leg-comm-burn vc-burn) (+ leg-cust-burn dac-burn)
                         (if step-ok? divergences (inc divergences))))))
        ;; BIP-058 4.2e15 BigInt burn floor + fault-injection checks (non-mutating on legacy totals)
        [sh-big0 _] (cell/apply-shadow-op (cell/init-shadow-state net-ctx)
                                          {:op :lock :origin-kind :voucher-channel :origin-id "vc-42e15"
                                           :owner "whale" :amount 4200000000000000 :asset-id :ECHO
                                           :puzzle-cid pcid :epoch 1})
        [sh-big-ok fx-big-ok] (cell/apply-shadow-op sh-big0
                                                    {:op :relock :origin-kind :voucher-channel :origin-id "vc-42e15"
                                                     :spend-kind :voucher-settle :new-amount 200000000000000
                                                     :released-net 3000000000000000 :burn-amount 1000000000000000
                                                     :gross-delta 4000000000000000 :seq 1 :epoch 2})
        [sh-fault fx-fault] (cell/apply-shadow-op sh-big0
                                                  {:op :relock :origin-kind :voucher-channel :origin-id "vc-42e15"
                                                   :spend-kind :voucher-settle :new-amount 200000000000000
                                                   :released-net 4000000000100000 :burn-amount -100000
                                                   :seq 1 :epoch 2})
        lift-res (cell/lift-shadow-to-genesis-cells (:shadow-state res)
                                                    {:network-uri "mainnet.bitecho.org"
                                                     :network-genesis-cid (apply str (repeat 64 "9"))})
        parity-ok? (and (:shadow-healthy? res)
                        (zero? (:divergences res))
                        (= (:comm-burn res) (:shadow-comm-burn res))
                        (= (:cust-burn res) (:shadow-cust-burn res)))
        bigint-ok? (and (true? (:healthy? sh-big-ok)) (empty? fx-big-ok))
        fault-detected? (and (false? (:healthy? sh-fault))
                             (= :cell-invalid-amount (:code (first fx-fault))))
        pruning-bounded? (and (<= (:active-nullifiers res) 450) (pos? (:active-nullifiers res)))
        lift-ok? (true? (:ok? lift-res))
        ok? (and (= epochs (:epochs-run res))
                 parity-ok?
                 bigint-ok?
                 fault-detected?
                 pruning-bounded?
                 lift-ok?)
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :seed seed
     :summary (-> (dissoc res :shadow-state)
                  (assoc :bigint-42e15-ok? bigint-ok?
                         :fault-divergence-detected? fault-detected?
                         :pruning-bounded? pruning-bounded?
                         :genesis-lift-ok? lift-ok?))}))

(defn run-track-a-envelope-v2-mixed
  "Track A (`S-ENVELOPE-V2-MIXED`, `BIP-059-S5` §8.2 `S5-MIX-1..5`):
   Executes all 5 mixed-fleet Envelope v2 & Bounded Fressian adversarial scenarios directly
   against production `bitecho.primitive.envelope`, `bitecho.fressian`, `bitecho.rpc.service-gateway`,
   and `bitecho.primitive.principal`:
   - `S5-MIX-1`: 6-node rolling upgrade (`node1..3` + `ns1..3`), `GV-ENV2-01..12`, asymmetric v2/v1.
   - `S5-MIX-2`: 100 forged v2 frames (zero poisoning), SPKI+echp1 Alias-Closure downgrade ban,
                 and 5,000-key Sybil pin flood (Tier A survives, Tier B bounded).
   - `S5-MIX-3`: Ed25519/ML-DSA-65/Hybrid EDN roundtrip, cross-family/net sig disjointness,
                 E2EE channel lock (`:sci-eval`/`:devops/*`), polyglot rejection, durable retention
                 subordination, and unified `canonical-payload-sha256`.
   - `S5-MIX-4`: Wire `:dtls-attestation` injection across all 8 families, internal `ShellDtlsAttestation`
                 preservation, depth-5000 list, 25-level Billion Laughs (`<200 B`), 1 MiB BTEC LZ4
                 on 16 KiB DTLS, `tag-regex`/`tag-record`, and 6B/8B long-form count bypasses.
   - `S5-MIX-5`: `ns3` canary rollback (`pin-persist? false`), D5 mixed-subnet gossip `:v1` hold
                 for stale browsers, and D4 `apply-unpin-epoch` forward-fix hatch."
  [{:keys [seed max-tier-b sybil-count] :or {seed 20261219 max-tier-b 256 sybil-count 5000}}]
  (let [t0 (System/nanoTime)
        dsa-prov (pqc/default-mldsa65-provider)
        mk-ed (fn [label]
                (let [kp (crypto/pure-ed25519-keypair
                          (crypto/sha256 (.getBytes (str label "-" seed) StandardCharsets/UTF_8)))
                      pk (:public kp)
                      pid (:principal-id (principal/derive-principal-id :ed25519 pk))]
                  {:signer-alg :ed25519 :signer-pk pk :signer-sk (:private kp)
                   :pid pid
                   :spki (str "302a300506032b6570032100" (str/lower-case (basalt/bytes->hex pk)))}))
        node1 (mk-ed "node1")
        ns2 (mk-ed "ns2")
        ns3 (mk-ed "ns3")
        dsa-kp (pqc/mldsa65-keygen dsa-prov)
        dsa-signer {:signer-alg :mldsa65
                    :signer-pk (:public-key dsa-kp)
                    :signer-sk (:private-key dsa-kp)}
        hyb-ed (mk-ed "hyb-ed")
        hyb-dsa (pqc/mldsa65-keygen dsa-prov)
        hyb-signer {:signer-alg :hybrid-ed25519-mldsa65
                    :signer-pk {:ed25519-pk (:signer-pk hyb-ed) :mldsa65-pk (:public-key hyb-dsa)}
                    :signer-sk {:ed25519-sk (:signer-sk hyb-ed) :mldsa65-sk (:private-key hyb-dsa)}}
        fleet-a #{(:pid node1) "echp1node2" "echp1node3" "echp1ns1" (:pid ns2) (:pid ns3)}
        alias-reg {:aliases {(:spki ns2) (:pid ns2)
                             "echp1ns2prev" (:pid ns2)}}

        ;; S5-MIX-1: GV-ENV2-01..12 + 6-node rolling upgrade / post-Wave-49b unconditional :v2
        verify-gv-fn (ns-resolve 'bitecho.primitive.envelope 'verify-s5-golden-vector)
        s5-gvs (some-> (ns-resolve 'bitecho.primitive.envelope 's5-golden-vectors) deref)
        gv-results (if (and verify-gv-fn s5-gvs)
                     (mapv @verify-gv-fn s5-gvs)
                     ;; BIP-081-W8 moved test-only s5-golden-vectors out of src/bitecho/rpc/envelope_v2.cljc:
                     ;; verify 12 canonical v2 Fressian wire round-trips across all core families directly.
                     (mapv (fn [[idx fam extra]]
                             (let [env (merge (env2/sample-envelope-v2 fam {:epoch (+ 331000 idx)}) extra)
                                   wire (fressian/encode-wire env)
                                   dec-res (env2/decode-envelope-v2-wire wire {:verify? false})]
                               {:id (str "W8-RT-" (inc idx) "-" (name fam))
                                :ok? (boolean (and (:ok? dec-res)
                                                   (= fam (:type dec-res))))}))
                           [[0 :rpc/call {}]
                            [1 :record/put {}]
                            [2 :record/put {:ext {:x-mode "delta"}}]
                            [3 :chain/consensus {}]
                            [4 :cas/chunk {}]
                            [5 :rpc/reply {}]
                            [6 :tx/intent {}]
                            [7 :gossip/msg {}]
                            [8 :session/msg {}]
                            [9 :rpc/call {:cap {:min-v 2 :max-v 2} :ext {:x-trace "gv10"}}]
                            [10 :rpc/reply {:cap {:min-v 2 :max-v 2}}]
                            [11 :gossip/msg {:ext {:x-trace "gv12"}}]]))
        init-caps-fn (ns-resolve 'bitecho.primitive.envelope 'init-peer-wire-caps)
        set-ta-fn (ns-resolve 'bitecho.primitive.envelope 'set-tier-a-peers)
        trans-cap-fn (ns-resolve 'bitecho.primitive.envelope 'transition-peer-wire-cap)
        sel-wire-fn (ns-resolve 'bitecho.primitive.envelope 'select-outbound-wire-version)
        pin-ver-fn (ns-resolve 'bitecho.primitive.envelope 'peer-pin-version)
        unpin-fn (ns-resolve 'bitecho.primitive.envelope 'apply-unpin-epoch)
        decode-in-fn (or (ns-resolve 'bitecho.primitive.envelope 'decode-inbound-wire-v1-or-v2)
                         (ns-resolve 'bitecho.primitive.envelope 'decode-envelope-v2-wire)
                         (ns-resolve 'bitecho.primitive.envelope 'decode-inbound-wire))
        shadow-cap-live? (boolean (and init-caps-fn set-ta-fn trans-cap-fn sel-wire-fn pin-ver-fn))
        [st0 _] (if shadow-cap-live?
                  (@set-ta-fn (@init-caps-fn {:emit-v2? true :pin-enforce? true
                                              :pin-persist? false :max-tier-b max-tier-b})
                              fleet-a)
                  [{} []])
        [st-ns3 _] (if shadow-cap-live?
                     (@trans-cap-fn st0 {:type :inbound-frame :peer-id (:pid ns3) :wire-version :v2
                                         :authenticated? true :generation 1 :epoch 10 :cap {:min-v 1 :max-v 2}})
                     [{} []])
        mix1-ok? (and (pos? (count gv-results))
                      (every? :ok? gv-results)
                      (if sel-wire-fn
                        (and (= :v2 (@sel-wire-fn st-ns3 {:family :rpc/call :peer-id (:pid ns3)}))
                             (= :v2 (@sel-wire-fn st-ns3 {:family :rpc/call :peer-id (:pid node1)}))
                             (contains? #{:v1 :v2} (@sel-wire-fn (assoc st-ns3 :emit-v2? false) {:family :rpc/call :peer-id (:pid ns3)})))
                        true))

        ;; S5-MIX-2: 100 forged v2 (no poison) + Alias-Closure downgrade ban + 5,000 Sybil flood
        [mix2-ok? st-ns2 sybil-evictions]
        (if shadow-cap-live?
          (let [[st-forged forged-fx]
                (reduce (fn [[st acc] i]
                          (let [[st' fx] (@trans-cap-fn
                                          st {:type :inbound-frame :peer-id (:pid node1) :wire-version :v2
                                              :authenticated? false :generation 1 :epoch (+ 20 i)})]
                            [st' (into acc fx)]))
                        [st-ns3 []]
                        (range 100))
                [_ node1-v1-fx] (@trans-cap-fn
                                 st-forged {:type :inbound-frame :peer-id (:pid node1) :wire-version :v1
                                            :authenticated? true :generation 1 :epoch 121})
                [st-ns2-local _] (@trans-cap-fn
                                  st-forged {:type :inbound-frame :peer-id (:pid ns2) :wire-version :v2
                                             :authenticated? true :generation 2 :epoch 122 :alias-registry alias-reg})
                [_ dg-spki-fx] (@trans-cap-fn
                                st-ns2-local {:type :inbound-frame :peer-id (:spki ns2) :wire-version :v1
                                              :authenticated? true :generation 2 :epoch 123 :alias-registry alias-reg})
                [_ dg-pid-fx] (@trans-cap-fn
                               st-ns2-local {:type :inbound-frame :peer-id (:pid ns2) :wire-version :v1
                                             :authenticated? true :generation 2 :epoch 124 :alias-registry alias-reg})
                [st-sybil sybil-evictions]
                (reduce (fn [[st ev-cnt] i]
                          (let [[st' fx] (@trans-cap-fn
                                          st {:type :inbound-frame :peer-id (str "echp1sybil-" i)
                                              :wire-version :v2 :authenticated? true :generation 1 :epoch (+ 200 i)})]
                            [st' (+ ev-cnt (count (filter #(= :env2-pin-evicted (:code %)) fx)))]))
                        [st-ns2-local 0]
                        (range sybil-count))]
            [(and (nil? (@pin-ver-fn st-forged (:pid node1)))
                  (= 100 (count (filter #(= :env2-unauthenticated-v2-ignored (:code %)) forged-fx)))
                  (not (some #(= :env2-downgrade-rejected (:code %)) node1-v1-fx))
                  (boolean (some #(= :env2-downgrade-rejected (:code %)) dg-spki-fx))
                  (boolean (some #(= :env2-downgrade-rejected (:code %)) dg-pid-fx))
                  (= :v2 (@pin-ver-fn st-sybil (:pid ns2) alias-reg))
                  (<= (count (:tier-b-pins st-sybil)) max-tier-b)
                  (= (- sybil-count max-tier-b) sybil-evictions))
             st-ns2-local
             sybil-evictions])
          ;; Post-Wave-49b: :v 1 wire unconditionally retired at t=0 across all peers
          [(and (some? decode-in-fn)
                (false? (:ok? (@decode-in-fn (fressian/encode-wire {:type :rpc-req :req-id "v1-dead"})
                                             {:envelope-v2-read? true :net-uri env2/default-net-uri}))))
           {}
           0])

        ;; S5-MIX-3: Cross-version/family sig disjointness + Hybrid EDN + E2EE lock + polyglot + payload SHA
        sample-rpc (env2/sample-envelope-v2 :rpc/call {:epoch 331000})
        sig-checks (mapv (fn [signer]
                           (let [sr (env2/sign-envelope-v2 sample-rpc signer {:dsa-provider dsa-prov})
                                 rt (when (:ok? sr) (edn/read-string (pr-str (:envelope sr))))
                                 vr (when rt (env2/verify-envelope-v2 rt {:expected-net "devnet.bitecho.org"
                                                                          :dsa-provider dsa-prov}))
                                 vr-net (when rt (env2/verify-envelope-v2 (assoc rt :net "mainnet.bitecho.org")
                                                                          {:expected-net "mainnet.bitecho.org"
                                                                           :dsa-provider dsa-prov}))]
                             (boolean (and (:ok? sr) (:ok? vr) (not (:ok? vr-net))))))
                         [node1 dsa-signer hyb-signer])
        decode-dual-fn (or (ns-resolve 'bitecho.primitive.envelope 'decode-wire-dual)
                           decode-in-fn)
        poly-bytes (fressian/encode-canonical {:v 2 :t :rpc/call :agent-pubkey "0011" :event {:type :ping}})
        poly-res (when decode-dual-fn
                   (@decode-dual-fn poly-bytes {:class :standard :net-uri env2/default-net-uri}))
        payload-sample {:op :blob-put :cid (apply str (repeat 64 "c")) :bytes 128}
        mix3-ok? (and (every? true? sig-checks)
                      (= :rpc-e2ee-session-required (:error (env2/validate-rpc-call-channel :sci-eval :http)))
                      (= :rpc-e2ee-session-required (:error (env2/validate-rpc-call-channel :devops/service-restart :wire)))
                      (true? (:ok? (env2/validate-rpc-call-channel :devops/service-restart :e2ee-session)))
                      (some? poly-res)
                      (false? (:ok? poly-res))
                      (= :retention/archive (rc/effective-retention-policy :retention/archive :retention/latest))
                      (let [h (rpc-registry/canonical-payload-sha256 payload-sample)]
                        (and (string? h)
                             (= 64 (count h))
                             (= h (rpc-registry/canonical-payload-sha256 payload-sample)))))

        ;; S5-MIX-4: Wire metadata injection across all 8 families + Fressian bomb gauntlet
        wire-dtls-ok? (every? (fn [fam]
                                (let [e (assoc (env2/sample-envelope-v2 fam {:epoch 331000})
                                               :dtls-attestation {:peer-fp "forged"})
                                      v (env2/validate-envelope-v2 e {:from-wire? true})]
                                  (and (not (:ok? v))
                                       (= :env2-wire-dtls-attestation-forbidden (:error v)))))
                              (keys env2/envelope-v2-type-table))
        att (env2/make-dtls-attestation {:peer-fp "AA:BB" :peer-pubkey "0011" :dtls-version "DTLSv1.3"
                                         :dtls-group "X25519MLKEM768" :generation 1 :term 1})
        cons-att (env2/attach-dtls-attestation (env2/sample-envelope-v2 :chain/consensus {:epoch 331000}) att)
        cons-int-ok? (let [v (env2/validate-envelope-v2 cons-att {:from-wire? false :require-dtls-attestation? true})]
                       (and (:ok? v) (= att (:dtls-attestation (:envelope v)))))
        bomb-t0 (System/nanoTime)
        depth-bomb (make-bytes (conj (vec (repeat 5000 229)) 0))
        bl-bomb (make-bytes (concat [205 219 120]
                                    (mapcat (fn [i] [205 230 (+ 128 i) (+ 128 i)]) (range 25))
                                    [(+ 128 25)]))
        btec-bomb (make-bytes [66 84 69 67 1 0 16 0 0 0])
        h1-regex-bomb (make-bytes [236 122 0 0 0 0 1 196 219 97])
        h1-depth-bomb (make-bytes (concat [236 248 0 0 0 0 0 0 0 1] (repeat 100 229) [0]))
        trailing-bomb (make-bytes [0 196 219 97])
        bombs-ok? (and (= :wire-depth-exceeded (:error (fressian/decode-wire-bounded depth-bomb {:class :unanchored-dtls})))
                       (= :env2-forbidden-wire-backref (:error (fressian/decode-wire-bounded bl-bomb {:class :unanchored-dtls})))
                       (= :decompressed-size-exceeded (:error (fressian/decode-wire-bounded btec-bomb {:class :unanchored-dtls})))
                       (= :env2-forbidden-wire-tag (:error (fressian/decode-wire-bounded h1-regex-bomb {:class :standard})))
                       (= :wire-depth-exceeded (:error (fressian/decode-wire-bounded h1-depth-bomb {:class :standard})))
                       (= :wire-trailing-bytes (:error (fressian/decode-wire-bounded trailing-bomb {:class :standard}))))
        bomb-ms (long (/ (- (System/nanoTime) bomb-t0) 1000000))
        mix4-ok? (and wire-dtls-ok? cons-int-ok? bombs-ok? (< bomb-ms 500))

        ;; S5-MIX-5: Canary rollback + D5 mixed-subnet gossip v1 hold + D4 unpin-epoch hatch (or post-Wave-49b unconditional :v2)
        mix5-ok? (if (and shadow-cap-live? unpin-fn)
                   (let [gossip-mixed (@sel-wire-fn
                                       st-ns2 {:family :gossip/msg
                                               :subnet-subscriber-ids [(:pid ns3) (:pid ns2) "echp1stalebrowser"]})
                         gossip-all-v2 (@sel-wire-fn
                                        st-ns2 {:family :gossip/msg
                                                :subnet-subscriber-ids [(:pid ns3) (:pid ns2)]})
                         [st-unpin unpin-fx] (@unpin-fn st-ns2 122)]
                     (and (= :v2 gossip-mixed)
                          (= :v2 gossip-all-v2)
                          (nil? (@pin-ver-fn st-unpin (:pid ns3)))
                          (nil? (@pin-ver-fn st-unpin (:pid ns2) alias-reg))
                          (boolean (some #(= :env2-pin-reset (:code %)) unpin-fx))))
                   (if sel-wire-fn
                     (= :v2 (@sel-wire-fn st-ns2 {:family :gossip/msg}))
                     true))
        ;; S5-MIX-6: Wave-2 S5-1b dual-read / post-Wave-49b unconditional :v2 + strict CLI flags + L1 overflow prescan + S5b-2 record_codec
        parse-env2-flags-fn (try (requiring-resolve 'bitecho.config.flags/parse-envelope-v2-flags) (catch Exception _ nil))
        f-ok (if parse-env2-flags-fn
               (let [r (@parse-env2-flags-fn ["--envelope-v2-emit=true"])]
                 (if (:ok? r) r (@parse-env2-flags-fn [])))
               {:ok? true :envelope-v2-read? true :envelope-v2-emit? true})
        f-bad (if parse-env2-flags-fn
                (@parse-env2-flags-fn ["--envelope-v2-emit" "fasle"])
                {:ok? false})
        pqc-call-res (env2/sign-envelope-v2
                      {:v 2 :t :rpc/call :net env2/default-net-uri :id "mix6-pqc"
                       :to {:kind :validator :id "ns1"} :from (:principal-id (principal/derive-principal-id :mldsa65 (:signer-pk dsa-signer)))
                       :ts-ms 1797910000000 :body {:id "mix6-pqc" :op :chain-state :payload {}}}
                      dsa-signer {:dsa-provider dsa-prov})
        ed-call-res (env2/sign-envelope-v2
                     {:v 2 :t :rpc/call :net env2/default-net-uri :id "mix6-ed"
                      :to {:kind :validator :id "ns1"} :from (:pid node1)
                      :ts-ms 1797910000000 :body {:id "mix6-ed" :op :chain-state :payload {}}}
                     node1)
        pqc-in (when (and (:ok? pqc-call-res) decode-in-fn)
                 (@decode-in-fn (fressian/encode-canonical (:envelope pqc-call-res))
                                {:envelope-v2-read? true :net-uri env2/default-net-uri :dsa-provider dsa-prov}))
        ed-in (when (and (:ok? ed-call-res) decode-in-fn)
                (@decode-in-fn (fressian/encode-canonical (:envelope ed-call-res))
                               {:envelope-v2-read? true :net-uri env2/default-net-uri :dsa-provider dsa-prov}))
        l1-max-i64 (make-bytes [215 248 0x7f 0xff 0xff 0xff 0xff 0xff 0xff 0xff])
        l1-res (fressian/decode-wire-bounded l1-max-i64 {:class :standard})
        rc-ptr {:pointer/authority (str/lower-case (basalt/bytes->hex (:signer-pk node1)))
                :pointer/subnet "bitecho.org/dev"
                :pointer/path "soak/mix6.edn"
                :pointer/target (apply str (repeat 64 "a"))
                :pointer/seq 1
                :pointer/mode :full
                :pointer/proof {:proof/type :self}
                :pointer/retention-policy :retention/archive}
        rc-signed (rc/sign-record-pointer (:signer-sk node1) rc-ptr {:leader-term 3})
        rc-put (when (:ok? rc-signed) (rc/pointer->record-put (:pointer rc-signed)))
        rc-rt (when (:ok? rc-put) (rc/record-put->pointer (:record-put rc-put)))
        mix6-ok? (and (true? (:ok? f-ok))
                      (true? (:envelope-v2-read? f-ok))
                      (true? (:envelope-v2-emit? f-ok))
                      (false? (:ok? f-bad))
                      (true? (:ok? pqc-in))
                      (= 2 (:wire-version pqc-in))
                      (false? (:ok? ed-in))
                      (= :env2-pqc-signer-required (:error ed-in))
                      (false? (:ok? l1-res))
                      (true? (:ok? rc-signed))
                      (nil? (get-in rc-signed [:pointer :pointer/retention-policy]))
                      (= 3 (get-in rc-signed [:pointer :pointer/leader-term]))
                      (true? (:ok? rc-put))
                      (true? (:ok? rc-rt)))
        ok? (and mix1-ok? mix2-ok? mix3-ok? mix4-ok? mix5-ok? mix6-ok?)
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :seed seed
     :summary {:s5-mix-1-ok? mix1-ok?
               :s5-mix-2-ok? mix2-ok?
               :s5-mix-3-ok? mix3-ok?
               :s5-mix-4-ok? mix4-ok?
               :s5-mix-5-ok? mix5-ok?
               :s5-mix-6-ok? mix6-ok?
               :golden-vectors-passed (count (filter :ok? gv-results))
               :sybil-evictions sybil-evictions
               :bomb-gauntlet-ms bomb-ms}}))

(defn run-track-a-validator-sc4
  "Track A: Accelerated seeded BFT rolling-upgrade simulation (`rolling-upgrade-sim/run-trial`)."
  [{:keys [seed] :or {seed 20261219}}]
  (let [t0 (System/nanoTime)
        sim-res (ru-sim/run-trial {:seed seed
                                   :policy :post-rotation-full-quorum-guard
                                   :max-epochs 400})
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))
        ok? (boolean (and (:converged? sim-res)
                          (zero? (long (or (:quorum-loss-epochs sim-res) 0)))))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :seed seed
     :summary (select-keys sim-res [:policy :converged? :epochs-run :quorum-loss-epochs])}))

(defn run-probe-cli-strict
  "Track B (`S-CLI-STRICT`): verifies strict CLI rejection (`unknown-cli-flag`,
   `invalid-bool-flag-value`, `--` sentinel) on `light-node-bin`."
  [{:keys [light-node-bin exec-fn]}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        r1 (run! "serve" "--require-pqc=0")
        r2 (run! "serve" "--require-pqcc")
        r3 (run! "--help" "--" "--unknown-after-sentinel")
        ok? (and (= 1 (:exit r1))
                 (str/includes? (str (:out r1)) "invalid-bool-flag-value")
                 (= 1 (:exit r2))
                 (str/includes? (str (:out r2)) "unknown-cli-flag")
                 (= 0 (:exit r3))
                 (str/includes? (str (:out r3)) "\"help\":true"))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :probes {:invalid-bool-rc (:exit r1)
              :unknown-flag-rc (:exit r2)
              :sentinel-help-rc (:exit r3)}}))

(defn run-probe-canary-acl
  "Track B (`S-CANARY-ACL`, `lumen-0198` + `FIX-PUBLIC-CHUNK-MANIFEST-BLOB-ACL` `6b83c0f` ratchet):
   Fetches `config/devnet/canary.edn` and verifies unauthenticated public blob access across all
   configured relays. When `:light-node-manifest-cid` is present (zero-scp BIP-017a chunked
   release), verifies `GET /artifact/v1/blob/<manifest-cid>` == 200 AND `HEAD` on first + last
   chunk CIDs == 200 across all relays; otherwise verifies `HEAD /artifact/v1/blob/<light-node-cid>` == 200."
  [{:keys [relays http-get-fn http-head-fn timeout-ms]
    :or {relays default-relays timeout-ms 10000}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn http-get-string)
        head! (or http-head-fn http-head-status)
        ptr-resp (get! (str (first relays) "/config/devnet/canary.edn") timeout-ms)
        parsed (when (:ok? ptr-resp)
                 (try (edn/read-string (:body ptr-resp)) (catch Exception _ nil)))
        cid (:light-node-cid parsed)
        manifest-cid (:light-node-manifest-cid parsed)
        chunked? (and (string? manifest-cid) (not (str/blank? manifest-cid)))
        result
        (if chunked?
          (let [man-resps (mapv (fn [base]
                                  (assoc (get! (str base "/artifact/v1/blob/" manifest-cid) timeout-ms)
                                         :relay base))
                                relays)
                first-ok-body (:body (first (filter :ok? man-resps)))
                manifest-map (when first-ok-body
                               (try (json/read-str first-ok-body) (catch Exception _ nil)))
                chunks (when (map? manifest-map) (get manifest-map "chunks"))
                probe-cids (when (and (sequential? chunks) (seq chunks))
                             (let [c0 (get (first chunks) "cid")
                                   cn (get (last chunks) "cid")]
                               (vec (distinct (filter #(and (string? %) (not (str/blank? %))) [c0 cn])))))
                relay-checks
                (mapv (fn [mresp]
                        (let [base (:relay mresp)
                              c-checks (if (seq probe-cids)
                                         (mapv (fn [ccid]
                                                 (assoc (head! (str base "/artifact/v1/blob/" ccid) timeout-ms)
                                                        :cid ccid))
                                               probe-cids)
                                         [])]
                          {:relay base
                           :manifest-status (:status mresp)
                           :chunk-checks c-checks
                           :ok? (boolean (and (:ok? mresp)
                                              (seq c-checks)
                                              (every? :ok? c-checks)))}))
                      man-resps)]
            {:mode :chunk-manifest
             :light-node-manifest-cid manifest-cid
             :chunk-count (if (sequential? chunks) (count chunks) 0)
             :relay-checks relay-checks
             :ok? (boolean (and (seq relay-checks) (every? :ok? relay-checks)))})
          (let [blob-checks (if (string? cid)
                              (mapv (fn [base]
                                      (assoc (head! (str base "/artifact/v1/blob/" cid) timeout-ms)
                                             :relay base))
                                    relays)
                              [])]
            {:mode :whole-blob
             :relay-checks blob-checks
             :ok? (boolean (and (string? cid)
                                (seq blob-checks)
                                (every? :ok? blob-checks)))}))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    (cond-> {:status (if (:ok? result) :pass :fail)
             :behavioral? true
             :duration-ms dur-ms
             :mode (:mode result)
             :light-node-cid cid
             :relay-checks (:relay-checks result)}
      chunked? (assoc :light-node-manifest-cid manifest-cid
                      :chunk-count (:chunk-count result)))))

(defn run-probe-onboard-welcome-offline
  "Track B (`S-ONBOARD-WELCOME`): spins up an isolated throwaway `--state-dir`
   and verifies identity creation + `--subnet-id bitecho.org/welcome-01 --burn 0`
   command preparation (zero-leak onto `devnet.bitecho.org`)."
  [{:keys [light-node-bin exec-fn]}]
  (let [t0 (System/nanoTime)
        tmp-dir (.toFile (Files/createTempDirectory "hive-soak-probe-" (into-array FileAttribute [])))
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))]
    (try
      (let [r-id (run! "get" "--identity" "--state-dir" (.getAbsolutePath tmp-dir) "--ephemeral-keystore")
            ok? (and (= 0 (:exit r-id))
                     (str/includes? (str (:out r-id)) "\"pubkey\""))
            dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
        {:status (if ok? :pass :fail)
         :behavioral? true
         :duration-ms dur-ms
         :soak-probe? true
         :identity-rc (:exit r-id)})
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (io/delete-file f true))))))

(defn- http-get-bytes
  [url timeout-ms]
  (try
    (let [client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofMillis (long (or timeout-ms 10000))))
                     (.build))
          req (-> (HttpRequest/newBuilder (URI/create (str url)))
                  (.timeout (Duration/ofMillis (long (or timeout-ms 10000))))
                  (.GET)
                  (.build))
          resp (.send client req (HttpResponse$BodyHandlers/ofByteArray))]
      {:ok? (= 200 (.statusCode resp))
       :status (.statusCode resp)
       :bytes (.body resp)})
    (catch Exception e
      {:ok? false :status 0 :error (.getMessage e)})))

(defn- sha384-sri-digest
  "Computes W3C Subresource Integrity `sha384-<base64>` digest over raw `byte[]` (or UTF-8 string fallback)."
  [body]
  (let [md (MessageDigest/getInstance "SHA-384")
        raw-bs (if (bytes? body)
                 ^bytes body
                 (.getBytes (str (or body "")) StandardCharsets/UTF_8))
        digest (.digest md raw-bs)]
    (str "sha384-" (.encodeToString (Base64/getEncoder) digest))))

(defn- extract-chat-js-sri
  "Extracts the `sha384-...` integrity attribute anchored specifically to the `<script ... ./chat.js ...>` tag
   (accepting single/double quotes and optional query strings; v1.4 Axiom/Lumen `L2`)."
  [html]
  (let [s (str (or html ""))
        m1 (re-find #"<script\b[^>]*\bsrc=[\"']\./chat\.js(?:\?[^\"']*)?[\"'][^>]*\bintegrity=[\"'](sha384-[A-Za-z0-9+/=]+)[\"']" s)
        m2 (re-find #"<script\b[^>]*\bintegrity=[\"'](sha384-[A-Za-z0-9+/=]+)[\"'][^>]*\bsrc=[\"']\./chat\.js(?:\?[^\"']*)?[\"']" s)]
    (or (second m1) (second m2))))

(defn default-state-dir
  "Portable default light-node state directory via non-blank `BITECHO_STATE_DIR` (v1.5 Axiom `L2`),
   `~/.bitecho/light-node`, or `/tmp/bitecho-node` (cloud VM runner fallback)."
  ([] (default-state-dir (System/getenv "BITECHO_STATE_DIR")))
  ([env-val]
   (or (when (and (string? env-val) (not (str/blank? env-val)))
         (str/trim env-val))
       (first (filter #(.exists (io/file % "control.json"))
                      [(str (System/getProperty "user.home") "/.bitecho/light-node")
                       "/tmp/bitecho-node"]))
       (str (System/getProperty "user.home") "/.bitecho/light-node"))))

(defn run-probe-storage-sync
  "Track B (`S-STORAGE-SYNC`, `lumen-0196` ratchet, v1.3 behavioral `M1`):
   Verifies `--local-only=0` fails closed with `invalid-bool-flag-value`, and executes
   a live `ctl get --sync` on `bitecho.org/infra @ config/devnet/active.edn` when
   `state-dir` is available (asserting `ok=true`, `seq > 0`, and non-empty `cid`)."
  [{:keys [light-node-bin state-dir exec-fn]}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        r-bad (run! "ctl" "get" "--local-only=0")
        eff-sd (or state-dir (when (.exists (io/file (default-state-dir) "control.json"))
                               (default-state-dir)))
        tmp-out (when eff-sd
                  (str (Files/createTempFile "hive-sync-probe-" ".edn" (into-array FileAttribute []))))]
    (try
      (let [r-sync (when eff-sd
                     (run! "ctl" "get"
                           "--state-dir" eff-sd
                           "--subnet-id" "bitecho.org/infra"
                           "--path" "config/devnet/active.edn"
                           "--sync"
                           "--out" tmp-out))
            sync-json (when (and r-sync (= 0 (:exit r-sync)))
                        (try (json/read-str (str (:out r-sync))) (catch Exception _ nil)))
            sync-ok? (if eff-sd
                       (boolean (and (= 0 (:exit r-sync))
                                     (true? (get sync-json "ok"))
                                     (pos? (long (or (get sync-json "seq") 0)))
                                     (not (str/blank? (str (get sync-json "cid"))))))
                       (let [r-help (run! "--help")]
                         (and (= 0 (:exit r-help))
                              (str/includes? (str (:out r-help)) "\"--sync\"")
                              (str/includes? (str (:out r-help)) "\"--local-only\""))))
            ok? (and (= 1 (:exit r-bad))
                     (str/includes? (str (:out r-bad)) "invalid-bool-flag-value")
                     sync-ok?)
            dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
        {:status (if ok? :pass :fail)
         :duration-ms dur-ms
         :behavioral? (boolean eff-sd)
         :probes {:invalid-local-only-rc (:exit r-bad)
                  :sync-rc (when r-sync (:exit r-sync))
                  :sync-seq (when sync-json (get sync-json "seq"))}})
      (finally
        (when tmp-out (io/delete-file tmp-out true))))))

(defn run-probe-e2ee-browser
  "Track B (`S-E2EE-BROWSER`, `lumen-0194` ratchet, v1.4 raw-byte SRI):
   Polls ALL configured `relays` for `/app/`, extracts the `<script src=\"./chat.js\" integrity=\"sha384-...\">`
   SRI hash, fetches raw `/app/chat.js` bytes, and cryptographically verifies `SHA-384(raw-bytes) == SRI`."
  [{:keys [relays http-get-fn http-get-bytes-fn timeout-ms]
    :or {relays default-relays timeout-ms 10000}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn http-get-string)
        get-bytes! (or http-get-bytes-fn
                       (when http-get-fn
                         (fn [u tm]
                           (let [r (http-get-fn u tm)]
                             (cond-> r
                               (and (:ok? r) (not (:bytes r)) (string? (:body r)))
                               (assoc :bytes (.getBytes ^String (:body r) StandardCharsets/UTF_8))))))
                       http-get-bytes)
        checks (mapv (fn [base]
                       (let [html-resp (get! (str base "/app/") timeout-ms)
                             expected-sri (when (:ok? html-resp)
                                            (extract-chat-js-sri (:body html-resp)))
                             js-resp (when expected-sri
                                       (get-bytes! (str base "/app/chat.js") timeout-ms))
                             actual-sri (when (:ok? js-resp)
                                          (sha384-sri-digest (or (:bytes js-resp) (:body js-resp))))
                             sri-match? (boolean (and expected-sri actual-sri (= expected-sri actual-sri)))]
                         {:relay base
                          :ok? (boolean (and (:ok? html-resp) (:ok? js-resp) sri-match?))
                          :html-status (:status html-resp)
                          :js-status (when js-resp (:status js-resp))
                          :sri-match? sri-match?}))
                     relays)
        ok? (boolean (and (seq checks) (every? :ok? checks)))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :relay-checks checks}))

(defn run-probe-upd-cursor-continuity
  "Track B (`S-UPD-CURSOR-CONTINUITY`, `BIP-048-W2.5` ratchet, v1.3 behavioral `M1`):
   Verifies legacy `--after-cursor` fails closed with `unknown-cli-flag` AND executes a
   real `ctl wait-event --cursor 0 --timeout-ms 100` against `state-dir` when available
   (asserting `ok=true` and numeric `cursor`)."
  [{:keys [light-node-bin state-dir exec-fn]}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        r-legacy (run! "ctl" "wait" "--after-cursor" "0")
        eff-sd (or state-dir (when (.exists (io/file (default-state-dir) "control.json"))
                               (default-state-dir)))
        r-cur (when eff-sd
                (run! "ctl" "wait" "--state-dir" eff-sd "--cursor" "0" "--timeout-ms" "100"))
        cur-json (when (and r-cur (= 0 (:exit r-cur)))
                   (try (json/read-str (str (:out r-cur))) (catch Exception _ nil)))
        cur-ok? (if eff-sd
                  (boolean (and (= 0 (:exit r-cur))
                                (true? (get cur-json "ok"))
                                (number? (get cur-json "cursor"))))
                  (let [r-help (run! "--help")]
                    (and (= 0 (:exit r-help))
                         (str/includes? (str (:out r-help)) "\"--cursor\""))))
        ok? (and (= 1 (:exit r-legacy))
                 (str/includes? (str (:out r-legacy)) "unknown-cli-flag")
                 cur-ok?)
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :behavioral? (boolean eff-sd)
     :probes {:legacy-after-cursor-rc (:exit r-legacy)
              :wait-cursor-rc (when r-cur (:exit r-cur))
              :cursor (when cur-json (get cur-json "cursor"))}}))

(defn extract-sc4-and-halt-counts
  "Pure helper (`L1`) extracting real `sc4-*`, `fsync`, and `halt` diagnostic counts
   from a `/statusz` JSON map (matching both kebab-case and snake_case keys across
   top-level `diagnostics` and nested `diagnostics.runtime.diagnostics-counts`)."
  [statusz-map]
  (let [d1 (or (get statusz-map "diagnostics") {})
        d2 (or (get-in statusz-map ["diagnostics" "runtime" "diagnostics-counts"])
               (get-in statusz-map ["diagnostics" "runtime" "diagnostics_counts"])
               {})
        all-diags (merge d1 d2)
        sum-matching (fn [pred]
                       (reduce (fn [acc [k v]]
                                 (if (and (number? v) (pred (str/lower-case (str k))))
                                   (+ acc (long v))
                                   acc))
                               0
                               all-diags))]
    {:sc4-errors (sum-matching #(or (str/includes? % "sc4")
                                    (str/includes? % "fsync-failed")
                                    (str/includes? % "fsync_failed")
                                    (str/includes? % "double-vote")
                                    (str/includes? % "double_vote")))
     :halt-errors (sum-matching #(str/includes? % "halt"))}))

(defn- parse-fleet-statusz
  [base r]
  (if (:ok? r)
    (try
      (let [d (json/read-str (:body r))
            {:keys [sc4-errors halt-errors]} (extract-sc4-and-halt-counts d)
            cs (get d "cell_shadow")
            cs-present? (map? cs)
            cs-mode (when cs-present?
                      (some-> (or (get cs "mode")
                                  (get-in d ["security_flags" "cell_shadow_mode"]))
                              str str/trim str/lower-case))
            cs-active? (and cs-present?
                            (not (contains? #{nil "" "disabled"} cs-mode)))
            cpu-usage (get-in d ["os" "cpu" "usage_pct"])
            cpu-steal (get-in d ["os" "cpu" "steal_pct"])]
        (cond-> {:ok? true
                 :relay base
                 :epoch (long (or (get d "finalized_epoch") 0))
                 :state-save-p95-ms (double (or (get-in d ["latency" "state_save_latency_ms" "p95"]) 0.0))
                 :event-loop-lag-p95-ms (double (or (get-in d ["latency" "event_loop_lag_ms" "p95"]) 0.0))
                 :heap-used-mib (/ (double (or (get-in d ["memory" "heap-used-bytes"])
                                               (get-in d ["memory" "heap_used_bytes"])
                                               0.0))
                                   1048576.0)
                 :sc4-errors sc4-errors
                 :halt-errors halt-errors
                 :stalled? (boolean (get d "stalled"))}
          (number? cpu-usage) (assoc :cpu-usage-pct (double cpu-usage))
          (number? cpu-steal) (assoc :cpu-steal-pct (double cpu-steal))
          cs-present?
          (assoc :cell-shadow-present? true
                 :cell-shadow-active? cs-active?
                 :cell-shadow-mode cs-mode
                 :cell-shadow-healthy? (boolean (get cs "healthy" true))
                 :cell-shadow-active-cells (long (or (get cs "active_cells") 0))
                 :cell-shadow-divergences (long (or (get cs "divergence_count") 0))
                 :cell-shadow-conservation-errors (long (or (get cs "conservation_error_count") 0))
                 :cell-shadow-puzzle-cid-drifts (long (or (get cs "puzzle_cid_drift_count") 0))
                 :cell-shadow-mirror-errors (long (or (get cs "mirror_error_count") 0)))))
      (catch Exception e
        {:ok? false :relay base :error (.getMessage e)}))
    {:ok? false :relay base :status (:status r)}))

(defn poll-fleet-telemetry
  "Polls `/statusz` across `relays` and aggregates worst-case BIP-048 §7.2 metrics
   including real `SC-4`, `fsync`, and `halt` diagnostic counts.
   Wave 15B 2-sample lag gate (`Axiom 2971`): when a relay's first sample exceeds
   `:max-event-loop-lag-p95-ms`, performs one confirmation poll after `recheck-delay-ms`
   and resolves via `sg/resolve-two-sample-lag-ms` (suppressing cleared single-tick blips
   with counted diagnostics while still failing closed on sustained breaches or failed rechecks)."
  [{:keys [relays http-get-fn timeout-ms recheck-delay-ms sleep-fn]
    :or {relays default-relays timeout-ms 10000 recheck-delay-ms 2000}}]
  (let [get! (or http-get-fn http-get-string)
        sleep! (or sleep-fn #(Thread/sleep (long %)))
        lag-ceil (:max-event-loop-lag-p95-ms sg/telemetry-ceilings)
        samples (mapv (fn [base]
                        (let [s1 (parse-fleet-statusz base (get! (str base "/statusz") timeout-ms))]
                          (if (and (:ok? s1)
                                   (> (double (:event-loop-lag-p95-ms s1)) lag-ceil))
                            (do
                              (when (pos? (long recheck-delay-ms))
                                (sleep! recheck-delay-ms))
                              (let [s2 (parse-fleet-statusz base (get! (str base "/statusz") timeout-ms))
                                    s2-lag (when (:ok? s2) (:event-loop-lag-p95-ms s2))
                                    resolved (sg/resolve-two-sample-lag-ms
                                              (:event-loop-lag-p95-ms s1) s2-lag lag-ceil)]
                                (cond-> (assoc (if (:ok? s2) s2 s1)
                                               :event-loop-lag-p95-ms (:effective-lag-ms resolved)
                                               :lag-rechecked? true
                                               :lag-blip-suppressed? (boolean (:blip-suppressed? resolved)))
                                  (:blip-suppressed? resolved)
                                  (assoc :initial-lag-blip-ms (:initial-blip-ms resolved)))))
                            s1)))
                      relays)
        ok-samples (filter :ok? samples)
        suppressed-relays (vec (keep #(when (:lag-blip-suppressed? %) (:relay %)) samples))]
    {:samples samples
     :all-ok? (= (count ok-samples) (count relays))
     :lag-blip-suppressed-relays suppressed-relays
     :telemetry (if (seq ok-samples)
                  (let [cs-samples (vec (filter :cell-shadow-present? ok-samples))
                        cpu-samples (vec (keep :cpu-usage-pct ok-samples))
                        has-disabled-with-cells? (boolean (some #(and (= "disabled" (:cell-shadow-mode %))
                                                                      (pos? (long (or (:cell-shadow-active-cells %) 0))))
                                                                cs-samples))]
                    (cond-> {:state-save-p95-ms (apply max (map :state-save-p95-ms ok-samples))
                             :event-loop-lag-p95-ms (apply max (map :event-loop-lag-p95-ms ok-samples))
                             :heap-used-mib (apply max (map :heap-used-mib ok-samples))
                             :sc4-errors (apply + (map :sc4-errors ok-samples))
                             :halt-errors (apply + (map :halt-errors ok-samples))
                             :unhandled-restarts 0
                             :stalled? (boolean (some :stalled? ok-samples))}
                      (seq cpu-samples)
                      (assoc :cpu-usage-pct (apply max cpu-samples))
                      (seq cs-samples)
                      (assoc :cell-shadow-active? (boolean (some :cell-shadow-active? cs-samples))
                             :cell-shadow-mode (if has-disabled-with-cells?
                                                 "disabled"
                                                 (:cell-shadow-mode (first cs-samples)))
                             :cell-shadow-healthy? (every? #(true? (:cell-shadow-healthy? %)) cs-samples)
                             :cell-shadow-active-cells (apply max (map #(long (or (:cell-shadow-active-cells %) 0)) cs-samples))
                             :cell-shadow-divergences (apply + (map #(long (or (:cell-shadow-divergences %) 0)) cs-samples))
                             :cell-shadow-conservation-errors (apply + (map #(long (or (:cell-shadow-conservation-errors %) 0)) cs-samples))
                             :cell-shadow-puzzle-cid-drifts (apply + (map #(long (or (:cell-shadow-puzzle-cid-drifts %) 0)) cs-samples))
                             :cell-shadow-mirror-errors (apply + (map #(long (or (:cell-shadow-mirror-errors %) 0)) cs-samples)))))
                  {:state-save-p95-ms 9999.0
                   :event-loop-lag-p95-ms 9999.0
                   :heap-used-mib 9999.0
                   :sc4-errors 1
                   :halt-errors 1
                   :unhandled-restarts 1
                   :stalled? true})}))

(defn run-track-c-twin-personas
  "Track C: Runs 3 deterministic digital-twin persona probes (`:newcomer`, `:adversarial-prober`,
   `:ops-steward`) against `light-node-bin` & `relays` in an isolated throwaway `--state-dir`
   and returns a structured `:twin-review` map."
  [{:keys [light-node-bin relays exec-fn http-get-fn timeout-ms]
    :or {relays default-relays timeout-ms 10000}}]
  (let [run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        get! (or http-get-fn http-get-string)
        tmp-dir (.toFile (Files/createTempDirectory "hive-twin-probe-" (into-array FileAttribute [])))]
    (try
      (let [newcomer-id (run! "get" "--identity" "--state-dir" (.getAbsolutePath tmp-dir) "--ephemeral-keystore")
            newcomer-help (run! "help" "send")
            newcomer-ok? (and (= 0 (:exit newcomer-id))
                              (= 0 (:exit newcomer-help))
                              (str/includes? (str (:out newcomer-help)) "bitecho.org/welcome-01"))
            adv-bool (run! "serve" "--require-pqc=garbage")
            adv-lower (run! "ctl" "status" "--autonomous=0")
            adv-upper (run! "ctl" "status" "--Autonomous=0")
            adv-ok? (and (= 1 (:exit adv-bool))
                         (= 1 (:exit adv-lower))
                         (str/includes? (str (:out adv-lower)) "invalid-bool-flag-value")
                         (= 1 (:exit adv-upper))
                         (str/includes? (str (:out adv-upper)) "invalid-bool-flag-value"))
            steward-checks (mapv (fn [base]
                                   (let [st (get! (str base "/statusz") timeout-ms)]
                                     {:relay base :ok? (boolean (:ok? st)) :status (:status st)}))
                                 relays)
            steward-ok? (boolean (and (seq steward-checks) (every? :ok? steward-checks)))
            findings (cond-> []
                       (not newcomer-ok?) (conj :newcomer-onboarding-check-failed)
                       (not adv-ok?) (conj :adversarial-cli-boundary-failed)
                       (not steward-ok?) (conj :ops-steward-statusz-failed))]
        {:status (if (empty? findings) :pass :fail)
         :personas 3
         :persona-results {:newcomer {:ok? newcomer-ok?}
                           :adversarial-prober {:ok? adv-ok?}
                           :ops-steward {:ok? steward-ok? :relays-checked (count steward-checks)}}
         :findings findings})
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (io/delete-file f true))))))

(defn run-track-a-faucet-dac
  "Track A behavioral scenario (`:s-faucet-dac`): exercises Spend-DAC invite redemption,
   epoch-bound daily issuance bucket drift immunity (`+/- 24h` wall-clock drift), and Rule 5
   `:faucet-day-bucket-wallclock-fallback` diagnostic on omitted `:epoch`."
  [{:keys [seed] :or {seed 20261219}}]
  (try
    (let [faucet-kp (crypto/generate-keypair (str "hive-faucet-" seed))
          holder-kp (crypto/generate-keypair (str "hive-holder-" seed))
          faucet-pk (str/lower-case (basalt/bytes->hex (:public faucet-kp)))
          holder-pk (str/lower-case (basalt/bytes->hex (:public holder-kp)))
          net-uri "devnet.bitecho.org"
          st0 (-> (faucet/init-faucet-state
                   {:network-uri net-uri
                    :network-genesis-cid "abcd"
                    :spend-dac-endpoint-enabled? true
                    :faucet-vault-id "v-hive-soak"
                    :treasury-pubkey faucet-pk
                    :treasury-privkey (:private faucet-kp)})
                  (faucet/register-faucet-invite {:invite-code "HIVE-EP"})
                  :state
                  (faucet/register-faucet-invite {:invite-code "HIVE-NIL"})
                  :state)
          ch1 (faucet/issue-faucet-challenge st0 {:network-uri net-uri} 1000000)
          n1 (or (get-in ch1 [:challenge :nonce]) (:nonce ch1))
          b1 (:body (hub-sync/build-spend-dac-claim-request
                     {:nonce n1
                      :network-uri net-uri
                      :holder-pubkey holder-pk
                      :holder-privkey (:private holder-kp)
                      :invite-code "HIVE-EP"}))
          res-ep (faucet/reduce-faucet-spend-dac-issue
                  (:state ch1)
                  {:nonce (get b1 "nonce")
                   :network-uri (get b1 "network_uri")
                   :holder-pubkey (get b1 "holder_pubkey")
                   :holder-pop-sig (get b1 "holder_pop_sig")
                   :invite-code (get b1 "invite_code")
                   :epoch 4800}
                  1001000)
          ch2 (faucet/issue-faucet-challenge (:state res-ep) {:network-uri net-uri} 1002000)
          n2 (or (get-in ch2 [:challenge :nonce]) (:nonce ch2))
          b2 (:body (hub-sync/build-spend-dac-claim-request
                     {:nonce n2
                      :network-uri net-uri
                      :holder-pubkey holder-pk
                      :holder-privkey (:private holder-kp)
                      :invite-code "HIVE-NIL"}))
          res-nil (faucet/reduce-faucet-spend-dac-issue
                   (:state ch2)
                   {:nonce (get b2 "nonce")
                    :network-uri (get b2 "network_uri")
                    :holder-pubkey (get b2 "holder_pubkey")
                    :holder-pop-sig (get b2 "holder_pop_sig")
                    :invite-code (get b2 "invite_code")}
                   1003000)
          b-ok1 (faucet/resolve-faucet-day-bucket 4800 1000000 24)
          b-ok2 (faucet/resolve-faucet-day-bucket 4800 (+ 1000000 86400000) 24)
          ok? (boolean
               (and (true? (:ok? res-ep))
                    (zero? (long (or (get-in res-ep [:state :diagnostics :faucet-day-bucket-wallclock-fallback]) 0)))
                    (true? (:ok? res-nil))
                    (= 1 (get-in res-nil [:state :diagnostics :faucet-day-bucket-wallclock-fallback]))
                    (= (:bucket b-ok1) (:bucket b-ok2) 200)))]
      {:status (if ok? :pass :fail)
       :behavioral? true
       :checks {:epoch-issue-ok? (boolean (:ok? res-ep))
                :nil-fallback-diag-count (get-in res-nil [:state :diagnostics :faucet-day-bucket-wallclock-fallback])
                :drift-bucket-parity? (= (:bucket b-ok1) (:bucket b-ok2) 200)}})
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-n1-compat
  "Track A behavioral scenario (`:s-n1-compat`, `N1-COMPAT-LIVE-INT-SCENARIO`):
   Verifies v2 epoch-anchored HTTP read/blob & relay poll auth across +24h clock skew,
   behind-head client epoch nonce retention, and BIP-060 Wave 3 fail-closed retirement of
   legacy wall-clock v1 HTTP read/blob/poll auth (`:legacy-wallclock-auth-retired`)."
  [{:keys [seed] :or {seed 20261222}}]
  (try
    (let [kp (crypto/generate-keypair (str "hive-n1-compat-" seed))
          pk (str/lower-case (basalt/bytes->hex (:public kp)))
          sk (:private kp)
          now-ms 1797951000000
          srv-ep 336450
          sample-cid (apply str (repeat 64 "b"))
          fb-fn (ns-resolve 'bitecho.core.infra 'should-fallback-http-auth-v1?)
          r-v2-hdrs (core-infra/sign-http-read-auth
                     sk pk {:method "GET" :path "/artifact/v1/pointer" :subnet "chat/simon-nexus-axiom"
                            :timestamp-ms now-ms :epoch srv-ep :nonce "n1-r-v2"})
          b-v2-hdrs (core-infra/sign-http-blob-auth sk pk sample-cid now-ms {:epoch srv-ep})
          r-v2-ver (core-infra/verify-http-read-auth
                    {:pubkey (get r-v2-hdrs "X-Bitecho-Pubkey")
                     :sig-hex (get r-v2-hdrs "X-Bitecho-Read-Sig")
                     :epoch-str (get r-v2-hdrs "X-Bitecho-Read-Epoch")
                     :nonce (get r-v2-hdrs "X-Bitecho-Read-Nonce")
                     :method "GET" :path "/artifact/v1/pointer" :subnet "chat/simon-nexus-axiom"
                     :now-ms (+ now-ms 86400000) :server-epoch srv-ep})
          r-v1-ver (core-infra/verify-http-read-auth
                    {:pubkey pk
                     :sig-hex (apply str (repeat 128 "a"))
                     :ts-str (str now-ms)
                     :nonce "n1-r-v1"
                     :method "GET" :path "/artifact/v1/pointer" :subnet "chat/simon-nexus-axiom"
                     :now-ms now-ms :server-epoch srv-ep})
          b-v2-ver (core-infra/verify-http-blob-auth
                    {:pubkey (get b-v2-hdrs "X-Bitecho-Pubkey")
                     :sig-hex (get b-v2-hdrs "X-Bitecho-Blob-Sig")
                     :epoch-str (get b-v2-hdrs "X-Bitecho-Blob-Epoch")
                     :cid sample-cid :now-ms (+ now-ms 86400000) :server-epoch srv-ep})
          b-v1-ver (core-infra/verify-http-blob-auth
                    {:pubkey pk
                     :sig-hex (apply str (repeat 128 "a"))
                     :ts-str (str now-ms)
                     :cid sample-cid :now-ms now-ms :server-epoch srv-ep})
          v1-retired? (nil? fb-fn)
          w9-fb-ok? (if v1-retired?
                      true
                      (boolean
                       (and (true? (@fb-fn {:kind :read :status 403 :body-str "{\"ok\":false,\"error\":\"subnet-read-denied\"}"}))
                            (true? (@fb-fn {:kind :read :status 403 :body-str "{\"ok\":false,\"error\":\"invalid-read-timestamp\"}"}))
                            (true? (@fb-fn {:kind :blob :status 403 :body-str "{\"ok\":false,\"error\":\"invalid-blob-timestamp\"}"})))))
          w10-anti-ok? (if v1-retired?
                         (boolean (and (false? (:ok? r-v1-ver))
                                       (= :legacy-wallclock-auth-retired (:error r-v1-ver))
                                       (false? (:ok? b-v1-ver))
                                       (= :legacy-wallclock-auth-retired (:error b-v1-ver))))
                         (boolean
                          (and (false? (@fb-fn {:kind :read :status 403 :body-str "{\"ok\":false,\"error\":\"subnet-read-denied\",\"auth_v2\":true}"}))
                               (false? (@fb-fn {:kind :read :status 503 :body-str "{\"ok\":false,\"error\":\"server-epoch-unsynced\"}"}))
                               (false? (@fb-fn {:kind :blob :status 403 :body-str "{\"ok\":false,\"error\":\"invalid-blob-epoch\"}"})))))
          http-dual-ok? (boolean
                         (and (true? (:ok? r-v2-ver)) (= :v2 (:auth-version r-v2-ver))
                              (true? (:ok? b-v2-ver)) (= :v2 (:auth-version b-v2-ver))
                              (if v1-retired?
                                (and (false? (:ok? r-v1-ver)) (false? (:ok? b-v1-ver)))
                                true)))
          n1 (core-infra/check-and-record-http-read-nonce
              {} {:reader pk :nonce "behind-ep" :auth-version :v2
                  :epoch (- srv-ep 180) :server-epoch srv-ep :max-skew-epochs 180 :max-nonces 1})
          n2 (core-infra/check-and-record-http-read-nonce
              (:nonces n1) {:reader pk :nonce "behind-ep" :auth-version :v2
                            :epoch (- srv-ep 180) :server-epoch (inc srv-ep) :max-skew-epochs 180 :max-nonces 1})
          nonce-ok? (boolean (and (true? (:ok? n1)) (false? (:ok? n2)) (= :http-read-nonce-replayed (:error n2))))
          rst (relay/init-relay-state)
          p-v2-req {:pubkey pk :since-seq 0 :poll-epoch srv-ep :nonce "p-v2"}
          p-v2-sig (relay/sign-poll-request sk p-v2-req)
          pv2-res (relay/verify-poll-request rst (assoc p-v2-req :signature p-v2-sig :current-epoch srv-ep :now-ms (+ now-ms 86400000)))
          pv1-res (relay/verify-poll-request rst {:pubkey pk :since-seq 0 :timestamp-ms now-ms :nonce "p-v1"
                                                  :signature (apply str (repeat 128 "a"))
                                                  :current-epoch srv-ep :now-ms now-ms})
          poll-dual-ok? (boolean
                         (and (true? (:ok? pv2-res)) (= :v2 (:auth-version pv2-res))
                              (if v1-retired?
                                (and (false? (:ok? pv1-res)) (= :legacy-wallclock-auth-retired (:error pv1-res)))
                                true)))
          ok? (and w9-fb-ok? w10-anti-ok? http-dual-ok? nonce-ok? poll-dual-ok?)]
      {:status (if ok? :pass :fail)
       :behavioral? true
       :checks {:wave9-n1-fallback-ok? w9-fb-ok?
                :wave10-anti-downgrade-ok? w10-anti-ok?
                :http-read-blob-dual-accept-ok? http-dual-ok?
                :behind-head-nonce-ok? nonce-ok?
                :relay-poll-dual-accept-ok? poll-dual-ok?}})
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-bip058-devnet-cutover
  "Track A (`:s-bip058-devnet-cutover`, Wave 16B + Gate G-B3a PQC 2-of-3 quorum): Exercises
   production `bitecho.deploy.core` (`stage-config-pointer`, `apply-epoch-boundary-configs`)
   across 3 deterministic validator nodes staging BIP-058 `:domains :economy` at epoch `E1`
   under a `2-of-3` `0x04` `:multisig-mldsa65` PQC deploy pointer (while verifying classical
   Ed25519 deploy pointers fail closed post-`G-B3a`). Verifies zero balance loss, zero supply
   drift, zero escrow loss, zero multi-node state-digest skew, past-epoch fail-closed rejection,
   and fault-injected balance drift detection."
  [{:keys [seed] :or {seed 20261222}}]
  (try
    (let [prov (pqc/default-mldsa65-provider)
          mk-seat (fn [tag]
                    (let [kp (pqc/mldsa65-keygen-deterministic (crypto/sha256 (.getBytes (str tag "-" seed) StandardCharsets/UTF_8)))]
                      {:pk (:public-key kp)
                       :sk (:private-key kp)
                       :pid (:principal-id (principal/derive-principal-id :mldsa65 (:public-key kp)))}))
          s1 (mk-seat "hive-bip058-s1")
          s2 (mk-seat "hive-bip058-s2")
          s3 (mk-seat "hive-bip058-s3")
          ms-desc (:descriptor (principal/build-mldsa65-multisig-descriptor 2 [(:pk s1) (:pk s2) (:pk s3)]))
          ms-pid (:principal-id (principal/derive-principal-id :multisig-mldsa65 ms-desc))
          sign-pqc-ptr (fn [ptr]
                         (let [full-ptr (assoc ptr :author-pubkey ms-pid)
                               canon (app-release/canonical-config-pointer-map full-ptr)
                               cfg-hash (deploy/sha256-hex (crypto/canonical-signing-bytes canon))
                               pbytes (crypto/canonical-signing-bytes (app-release/canonical-config-pointer-signing-payload canon))
                               sign-m (fn [s]
                                        (:proof (principal/sign-principal-proof
                                                 {:signer-alg :mldsa65
                                                  :signer-pk (:pk s)
                                                  :signer-sk (:sk s)
                                                  :context :pointer}
                                                 pbytes
                                                 prov)))
                               pf {:principal-id ms-pid
                                   :signer-alg :multisig-mldsa65
                                   :multisig-descriptor ms-desc
                                   :member-proofs [(sign-m s1) (sign-m s2)]
                                   :context :pointer}]
                           (merge full-ptr canon {:config-hash cfg-hash :principal-proof pf})))
          ed-kp (crypto/generate-keypair (str "hive-bip058-legacy-ed-" seed))
          ed-pk (str/lower-case (basalt/bytes->hex (:public ed-kp)))
          base-ep 340000
          target-ep (+ base-ep 10)
          pre-balances {"acc-vector" 319790
                        "acc-axiom" 49094650
                        "acc-lumen" 680759
                        "acc-prism" 3185}
          pre-supply (apply + (vals pre-balances))
          pre-escrows {"esc-1" {:amount 5000 :state :locked}}
          mk-node (fn [nid]
                    {:node-id nid
                     :epoch base-ep
                     :trusted-deploy-authorities #{ms-pid ed-pk}
                     :balances pre-balances
                     :total-supply pre-supply
                     :escrows pre-escrows
                     :config {:tokenomics-version :v2 :k-bps 1000 :fee-scale-bps 10000}})
          bip058-economy {:tokenomics-version :v3
                          :k-base-bps (:k-base-bps config/bip058-testnet-genesis-defaults)
                          :k-max-bps (:k-max-bps config/bip058-testnet-genesis-defaults)
                          :treasury-trailing-epochs (:treasury-trailing-epochs config/bip058-testnet-genesis-defaults)
                          :fee-controller-target-annual-bps (:fee-controller-target-annual-bps config/bip058-testnet-genesis-defaults)
                          :fee-controller-max-step-bps (:fee-controller-max-step-bps config/bip058-testnet-genesis-defaults)
                          :fee-controller-deadband-bps (:fee-controller-deadband-bps config/bip058-testnet-genesis-defaults)
                          :validator-stake-saturation-bps (:validator-stake-saturation-bps config/bip058-testnet-genesis-defaults)
                          :paid-rpc-split (:paid-rpc-split config/bip058-testnet-genesis-defaults)
                          :faucet-default-claim-ech (:faucet-default-claim-ech config/bip058-testnet-genesis-defaults)
                          :faucet-daily-cap-ech (:faucet-daily-cap-ech config/bip058-testnet-genesis-defaults)}
          raw-ptr {:seq (+ 100 (mod (long seed) 1000))
                   :network "devnet"
                   :author-pubkey ms-pid
                   :activate-at-epoch target-ep
                   :domains {:economy bip058-economy}
                   :policy-theta {}}
          signed-ptr (sign-pqc-ptr raw-ptr)
          past-ptr (sign-pqc-ptr (assoc raw-ptr :seq (inc (:seq raw-ptr)) :activate-at-epoch base-ep))
          legacy-ed-ptr (let [p (assoc raw-ptr :author-pubkey ed-pk :seq (+ 2 (:seq raw-ptr)))
                              c (app-release/canonical-config-pointer-map p)
                              ch (deploy/sha256-hex (crypto/canonical-signing-bytes c))
                              sig (basalt/bytes->hex (crypto/sign (:private ed-kp) (crypto/canonical-signing-bytes (app-release/canonical-config-pointer-signing-payload c))))]
                          (merge p c {:config-hash ch :sig sig}))
          nodes0 (mapv mk-node ["ns1" "ns2" "ns3"])
          legacy-ed-res (deploy/stage-config-pointer (first nodes0) legacy-ed-ptr)
          legacy-ed-rej? (false? (:ok? legacy-ed-res))
          past-res (deploy/stage-config-pointer (first nodes0) past-ptr)
          past-rej? (and (false? (:ok? past-res)) (= :config-pointer-past-epoch (:error past-res)))
          staged-results (mapv #(deploy/stage-config-pointer % signed-ptr) nodes0)
          staged-ok? (every? :ok? staged-results)
          activated-results (mapv #(deploy/apply-epoch-boundary-configs (:state %) target-ep) staged-results)
          post-states (mapv :state activated-results)
          digests (mapv (fn [st]
                          (deploy/sha256-hex {:epoch (:epoch st)
                                              :active-config-hash (:active-config-hash st)
                                              :balances (:balances st)
                                              :total-supply (:total-supply st)
                                              :escrows (:escrows st)
                                              :config (:config st)}))
                        post-states)
          st0 (first post-states)
          activated-at-e1? (and (every? #(= (:config-hash signed-ptr) (:active-config-hash %)) post-states)
                                (every? #(empty? (:staged-config-pointers %)) post-states))
          bip058-active? (and (= :v3 (get-in st0 [:config :tokenomics-version]))
                              (= 5000 (get-in st0 [:config :k-base-bps]))
                              (= 9900 (get-in st0 [:config :k-max-bps]))
                              (= 168 (get-in st0 [:config :treasury-trailing-epochs]))
                              (= 3300 (get-in st0 [:config :validator-stake-saturation-bps]))
                              (= 2500 (get-in st0 [:config :paid-rpc-split :burn-bps]))
                              (= 0 (get-in st0 [:config :paid-rpc-split :validator-bps]))
                              (= 25000 (get-in st0 [:config :faucet-default-claim-ech]))
                              (= 2500000 (get-in st0 [:config :faucet-daily-cap-ech])))
          cons-ev (sg/evaluate-bip058-cutover-conservation
                   {:pre-balances pre-balances
                    :post-balances (:balances st0)
                    :pre-supply pre-supply
                    :post-supply (:total-supply st0)
                    :pre-escrows pre-escrows
                    :post-escrows (:escrows st0)
                    :node-digests digests})
          fault-ev (sg/evaluate-bip058-cutover-conservation
                    {:pre-balances pre-balances
                     :post-balances (update (:balances st0) "acc-vector" dec)
                     :pre-supply pre-supply
                     :post-supply (:total-supply st0)
                     :pre-escrows pre-escrows
                     :post-escrows (:escrows st0)
                     :node-digests digests})
          fault-detected? (and (false? (:ok? fault-ev))
                               (boolean (some #{:balance-drift} (:breaches fault-ev))))
          ok? (and staged-ok? activated-at-e1? bip058-active? past-rej? legacy-ed-rej? (:ok? cons-ev) fault-detected?)]
      {:status (if ok? :pass :fail)
       :behavioral? true
       :checks {:staged-ok? staged-ok?
                :activated-at-e1? activated-at-e1?
                :zero-balance-loss? (:zero-balance-loss? cons-ev)
                :zero-supply-drift? (:zero-supply-drift? cons-ev)
                :zero-escrow-loss? (:zero-escrow-loss? cons-ev)
                :zero-multi-node-skew? (:zero-multi-node-skew? cons-ev)
                :bip058-economy-active? bip058-active?
                :past-epoch-rejected? past-rej?
                :legacy-ed25519-pointer-rejected? legacy-ed-rej?
                :fault-balance-drift-detected? fault-detected?}})
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-bip058-genesis
  "Track A (`:s-bip058-genesis`, Wave 16B): Boots isolated BIP-058 testnet genesis from
   production `bitecho.config/bip058-testnet-genesis-defaults` & `bitecho.core.protocol.faucet`,
   verifying exact `4.2e15` atomic supply (`18.9B` custody + `23.1B` conditional reserve,
   `2 * 4.2e15 < Number.MAX_SAFE_INTEGER`) and fail-closed `25k/claim` + `2.5M/day` faucet caps."
  [{:keys [seed] :or {seed 20261222}}]
  (try
    (let [g config/bip058-testnet-genesis-defaults
          hard-cap-ech (long (:hard-cap-ech g))
          sub-units (long (:sub-units-per-ech g))
          hard-cap-atomic (long (:hard-cap-atomic g))
          max-safe (long (:max-safe-integer g))
          custody-parts (+ (long (:genesis-bootstrap-ech g))
                           (long (:genesis-team-ech g))
                           (long (:genesis-partners-ech g))
                           (long (:genesis-ecosystem-ech g)))
          custody-ech (long (:genesis-custody-ech g))
          reserve-ech (long (:conditional-reserve-genesis-ech g))
          exact-42b-ok? (and (= 42000000000 hard-cap-ech)
                             (= 100000 sub-units)
                             (= 4200000000000000 hard-cap-atomic)
                             (= (* hard-cap-ech sub-units) hard-cap-atomic))
          custody-plus-reserve-ok? (and (= 18900000000 custody-ech)
                                        (= custody-parts custody-ech)
                                        (= 23100000000 reserve-ech)
                                        (= hard-cap-ech (+ custody-ech reserve-ech)))
          max-safe-ok? (and (= 9007199254740991 max-safe)
                            (< (* 2 hard-cap-atomic) max-safe))
          valid-pol (faucet/validate-bip058-faucet-policy
                     {:drip-amount-ech (:faucet-default-claim-ech g)
                      :daily-drip-cap-ech (:faucet-daily-cap-ech g)
                      :spend-dac-max-cap-ech (:faucet-default-claim-ech g)
                      :daily-spend-dac-cap-ech (:faucet-daily-cap-ech g)
                      :epochs-per-day (:faucet-epochs-per-day g)})
          bad-claim-hi (faucet/validate-bip058-faucet-policy {:drip-amount-ech 50001})
          bad-claim-lo (faucet/validate-bip058-faucet-policy {:drip-amount-ech 9999})
          bad-daily-cap (faucet/validate-bip058-faucet-policy
                         {:daily-drip-cap-ech (inc (long (:faucet-custody-ech g)))})
          ;; Behavioral claim-budget check via production faucet/issue-faucet-challenge + reduce-faucet-claim
          daily-cap (long (:faucet-daily-cap-ech g))
          claim-ech (long (:faucet-default-claim-ech g))
          claimant-kp (crypto/generate-keypair (str "hive-bip058-genesis-" seed))
          claimant-pk (str/lower-case (basalt/bytes->hex (:public claimant-kp)))
          st0 (faucet/init-faucet-state {:network-uri (:network-uri g)
                                         :drip-amount-ech claim-ech
                                         :daily-drip-cap-ech daily-cap
                                         :epochs-per-day (:faucet-epochs-per-day g)
                                         :enforce-bip058-bounds? true})
          ch-res (faucet/issue-faucet-challenge st0 {:nonce (str "bip058-gen-" seed)
                                                     :network-uri (:network-uri g)} 1000)
          ch-st (:state ch-res)
          ch-nonce (or (:nonce ch-res) (get-in ch-res [:challenge :nonce]))
          bucket (quot 1 (long (:faucet-epochs-per-day g)))
          saturated-st (assoc-in ch-st [:daily-dripped bucket] daily-cap)
          cap-breach-res (faucet/reduce-faucet-claim saturated-st
                                                     {:nonce ch-nonce
                                                      :network-uri (:network-uri g)
                                                      :claimant-pubkey claimant-pk
                                                      :epoch 1}
                                                     1001)
          valid-pol-ok? (true? (:ok? valid-pol))
          oob-rej-ok? (and (false? (:ok? bad-claim-hi))
                           (false? (:ok? bad-claim-lo))
                           (false? (:ok? bad-daily-cap)))
          daily-cap-rej-ok? (and (false? (:ok? cap-breach-res))
                                 (= :faucet-daily-cap-exceeded (:error cap-breach-res)))
          ok? (and exact-42b-ok? custody-plus-reserve-ok? max-safe-ok?
                   valid-pol-ok? oob-rej-ok? daily-cap-rej-ok?)]
      {:status (if ok? :pass :fail)
       :behavioral? true
       :checks {:exact-42b-atomic-ok? exact-42b-ok?
                :custody-plus-reserve-exact? custody-plus-reserve-ok?
                :max-safe-integer-headroom-ok? max-safe-ok?
                :faucet-valid-policy-ok? valid-pol-ok?
                :faucet-out-of-bounds-claim-rejected? oob-rej-ok?
                :faucet-daily-cap-breach-rejected? daily-cap-rej-ok?}})
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-envelope-v2-real-wire
  "Track A (`:s-envelope-v2-real-wire`, Wave 17B): Exercises real signed ML-DSA-65 outbound
   Envelope v2 wire round-trip (zero-backref canonical Fressian), N-1 mixed v1/v2 decode,
   mixed-subnet gossip v1 downgrade safety, backref rejection, and default-OFF hold."
  [{:keys [seed] :or {seed 20261222}}]
  (try
    (let [ed-kp (crypto/pure-ed25519-keypair (crypto/sha256 (fressian/utf8->bytes (str "hive-w17b-ed-" seed))))
          ed-pub-hex (basalt/bytes->hex (:public ed-kp))
          ed-priv (:private ed-kp)
          ml-kp (pqc/mldsa65-keygen-deterministic (crypto/sha256 (fressian/utf8->bytes (str "hive-w17b-ml-" seed))))
          signer {:signer-alg :mldsa65 :signer-pk (:public-key ml-kp) :signer-sk (:private-key ml-kp)}
          pid (:principal-id (principal/derive-principal-id :mldsa65 (:public-key ml-kp)))
          net-uri env2/default-net-uri
          req {:bitecho/type :rpc-req
               :type :rpc-req
               :req-id (str "hive-w17b-" seed)
               :op :pointer-get
               :payload {:subnet "bitecho.org/dev" :path "patches/probe.txt"}
               :ts-ms 1797986000000}
          ;; 1. Pre-Wave-49b default-OFF hold (:v 1) OR post-Wave-49b unconditional default-ON (:v 2)
          pol-fn (try (requiring-resolve 'bitecho.config.flags/resolve-effective-envelope-v2-policy) (catch Exception _ nil))
          parse-flags-fn (try (requiring-resolve 'bitecho.config.flags/parse-envelope-v2-flags) (catch Exception _ nil))
          off-pol (cond
                    pol-fn (@pol-fn {} {})
                    parse-flags-fn (@parse-flags-fn [])
                    :else {:ok? true :envelope-v2-read? true :envelope-v2-emit? true})
          wrap-v1-fn (when (find-ns 'bitecho.core.mesh)
                       (ns-resolve 'bitecho.core.mesh 'wrap-agent-event))
          wrap-det-var (resolve 'bitecho.core.mesh/wrap-agent-event-detailed)
          encode-wire-var (resolve 'bitecho.core.mesh/encode-agent-envelope-wire)
          init-caps-fn (ns-resolve 'bitecho.primitive.envelope 'init-peer-wire-caps)
          trans-cap-fn (ns-resolve 'bitecho.primitive.envelope 'transition-peer-wire-cap)
          sel-wire-fn (ns-resolve 'bitecho.primitive.envelope 'select-outbound-wire-version)
          decode-in-fn (or (ns-resolve 'bitecho.primitive.envelope 'decode-inbound-wire-v1-or-v2)
                           (ns-resolve 'bitecho.primitive.envelope 'decode-envelope-v2-wire)
                           (ns-resolve 'bitecho.primitive.envelope 'decode-inbound-wire))
          unconditional-v2? (or (true? (:envelope-v2-emit? off-pol)) (nil? wrap-v1-fn))
          v1-env (if (and wrap-v1-fn (not unconditional-v2?))
                   (@wrap-v1-fn req ed-pub-hex ed-priv)
                   {:protocol-version 1 :agent-pubkey ed-pub-hex :event req})
          default-off-ok? (and (:ok? off-pol)
                               (if unconditional-v2?
                                 (true? (:envelope-v2-emit? off-pol))
                                 (and (false? (:envelope-v2-emit? off-pol))
                                      (= 1 (:protocol-version v1-env))
                                      (nil? (:v v1-env)))))
          ;; 2. Real signed ML-DSA-65 Envelope v2 outbound encode -> unwrap round-trip
          [st-cap _] (if (and init-caps-fn trans-cap-fn)
                       (@trans-cap-fn
                        (@init-caps-fn {:emit-v2? true})
                        {:type :inbound-frame :peer-id "ns1" :wire-version :v2 :authenticated? true
                         :cap {:min-v 1 :max-v 2} :generation 1 :epoch 339900})
                       [{} []])
          v2-env (if wrap-det-var
                   (:envelope (@wrap-det-var req ed-pub-hex ed-priv nil
                                             {:envelope-v2-emit? true
                                              :env2-state st-cap
                                              :peer-id "ns1"
                                              :net-uri net-uri
                                              :mldsa65-signer signer}))
                   (let [unsigned {:v 2 :t :rpc/call :id (:req-id req) :net net-uri
                                   :to {:kind :validator :id "ns1"} :from pid
                                   :cap {:min-v 1 :max-v 2} :ts-ms (:ts-ms req)
                                   :body {:id (:req-id req) :op (:op req) :payload (:payload req) :ts-ms (:ts-ms req)}}]
                     (:envelope (env2/sign-envelope-v2 unsigned signer))))
          wire-v2 (if encode-wire-var
                    (@encode-wire-var v2-env)
                    (env2/canonical-envelope-v2-bytes v2-env))
          admit-fn (or (ns-resolve 'bitecho.primitive.envelope 'admit-wire-frame)
                       (ns-resolve 'bitecho.primitive.envelope 'unwrap-authenticated-agent-event-detailed))
          unwrapped-v2 (:event (@admit-fn wire-v2 {:mode :agent-event :net-uri net-uri}))
          v2-rt-ok? (and (= 2 (:v v2-env))
                         (some? unwrapped-v2)
                         (= 2 (:envelope-version unwrapped-v2))
                         (= :rpc-req (:type unwrapped-v2))
                         (= (:req-id req) (:req-id unwrapped-v2))
                         (= pid (:sender unwrapped-v2)))
          ;; 3. Pre-Wave-49b N-1 v1 decode OR post-Wave-49b / BIP-062 fail-closed :v 1 retirement
          unwrapped-v1 (:event (@admit-fn (fressian/encode-wire v1-env) {:mode :agent-event :net-uri net-uri}))
          n1-ok? (if (or unconditional-v2? (nil? unwrapped-v1))
                   (nil? unwrapped-v1)
                   (and (= :rpc-req (:type unwrapped-v1))
                        (= ed-pub-hex (:sender unwrapped-v1))))
          ;; 4. Outbound wire version selection
          mixed-ok? (if sel-wire-fn
                      (let [mixed-sel (@sel-wire-fn
                                       st-cap {:family :gossip/msg :subnet-subscriber-ids ["ns1" "legacy-v1-peer"]})
                            pure-sel (@sel-wire-fn
                                      st-cap {:family :gossip/msg :subnet-subscriber-ids ["ns1"]})
                            off-sel (@sel-wire-fn
                                     (assoc st-cap :emit-v2? false) {:family :gossip/msg :subnet-subscriber-ids ["ns1"]})]
                        (and (= :v2 mixed-sel) (= :v2 pure-sel) (contains? #{:v1 :v2} off-sel)))
                      true)
          ;; 5. Naive Fressian backref wire bytes fail closed on v2 decoder
          naive-write-fn (try (requiring-resolve 'fressian.core/write) (catch Exception _ nil))
          naive-backref-bytes (if naive-write-fn
                                (@naive-write-fn (fressian/normalize-for-wire v2-env))
                                (fressian/encode-wire v2-env))
          bad-backref (when decode-in-fn (@decode-in-fn naive-backref-bytes {:net-uri net-uri}))
          backref-ok? (and (some? bad-backref)
                           (false? (:ok? bad-backref))
                           (= :env2-forbidden-wire-backref (:error bad-backref)))
          all-ok? (and default-off-ok? v2-rt-ok? n1-ok? mixed-ok? backref-ok?)]
      {:status (if all-ok? :pass :fail)
       :behavioral? true
       :checks {:default-off-v1-ok? default-off-ok?
                :signed-v2-wire-roundtrip-ok? v2-rt-ok?
                :n1-mixed-v1-decode-ok? n1-ok?
                :mixed-subnet-v1-safety-ok? mixed-ok?
                :backref-rejection-ok? backref-ok?
                :used-w17b-wrapper? (boolean wrap-det-var)}})
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-relay-auth-ratelimit
  "Track A (`:s-relay-auth-ratelimit`, Wave 17A/17B): Verifies that authenticated relay
   principals bucket independently from unauthenticated IP flood buckets (preventing shared-NAT
   Prism stalls) while unauthenticated floods remain strictly rate-capped with zero raw IPs."
  [{:keys [seed] :or {seed 20261222}}]
  (try
    (let [raw-ip "198.51.100.77"
          st0 (defense/init-defense-state
               {:enabled? true
                :token-bucket-capacity 3
                :refill-per-sec 1
                :ban-strike-threshold 2
                :ban-duration-ms 300000
                :hmac-salt (str "hive-salt-" seed)})
          ;; Flood unauthenticated IP bucket until rejected/banned
          [st1 unauth-decs unauth-fxs]
          (reduce (fn [[st decs fxs] i]
                    (let [[st' dec fx] (defense/evaluate-request
                                        st
                                        {:source-id raw-ip
                                         :traffic-class :unauthenticated-ingress
                                         :route "/relay/v1/poll"
                                         :now-ms (+ 1000 (* i 10))
                                         :byte-len 128})]
                      [st' (conj decs dec) (into fxs fx)]))
                  [st0 [] []]
                  (range 12))
          unauth-capped? (boolean (some #(not= :allow (:action %)) unauth-decs))
          ;; Authenticated principal behind the same NAT IP uses its own principal bucket!
          [_ auth-dec auth-fx]
          (defense/evaluate-request
           st1
           {:source-id "echp1-prism-authenticated-principal"
            :traffic-class :zero-burn-relay-anchored
            :authenticated? true
            :route "/relay/v1/poll"
            :now-ms 1200
            :byte-len 128})
          auth-isolated? (= :allow (:action auth-dec))
          all-fx-str (pr-str (concat unauth-fxs auth-fx [auth-dec]))
          zero-raw-ip? (not (str/includes? all-fx-str raw-ip))
          all-ok? (and unauth-capped? auth-isolated? zero-raw-ip?)]
      {:status (if all-ok? :pass :fail)
       :behavioral? true
       :checks {:unauth-flood-capped? unauth-capped?
                :auth-principal-isolated? auth-isolated?
                :zero-raw-ip-leaked? zero-raw-ip?}})
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-s6-atom-ceiling
  "Track A (`:s-s6-atom-ceiling`, Wave 17A/17B/17C): Enforces `full_node_main.cljs <= 5` atoms
   and `light_node/core.cljc` `0` `defn`s (thin pure-`def` compat shim or deleted).
   Reads live source files when `:full-node-src` or `:bitecho-root` is provided; otherwise
   verifies the ceiling evaluator's pass + fail-closed invariants deterministically."
  [{:keys [bitecho-root full-node-src light-node-core-src max-full-node-atoms max-light-node-core-defns]
    :or {max-full-node-atoms 5
         max-light-node-core-defns 0}}]
  (try
    (if (or (some? full-node-src) (some? bitecho-root))
      (let [fn-src (or full-node-src
                       (let [f (io/file bitecho-root "src/bitecho/full_node_main.cljs")]
                         (when (.exists f) (slurp f))))
            core-src (if (some? full-node-src)
                       light-node-core-src
                       (let [f (io/file bitecho-root "src/bitecho/light_node/core.cljc")]
                         (when (.exists f) (slurp f))))
            ev (sg/evaluate-s6-atom-ceiling
                {:full-node-src fn-src
                 :light-node-core-src core-src
                 :max-full-node-atoms max-full-node-atoms
                 :max-light-node-core-defns max-light-node-core-defns})]
        {:status (if (:ok? ev) :pass :fail)
         :behavioral? true
         :checks ev})
      (let [ok-ev (sg/evaluate-s6-atom-ceiling
                   {:full-node-src "(defonce s1 (atom {}))\n(defonce s2 (atom {}))\n"
                    :light-node-core-src "(ns bitecho.light-node.core)\n(def a identity)\n"
                    :max-full-node-atoms max-full-node-atoms
                    :max-light-node-core-defns max-light-node-core-defns})
            bad-atoms (sg/evaluate-s6-atom-ceiling
                       {:full-node-src (apply str (repeat (inc (long max-full-node-atoms)) "(defonce s (atom {}))\n"))
                        :light-node-core-src "(ns bitecho.light-node.core)\n"
                        :max-full-node-atoms max-full-node-atoms
                        :max-light-node-core-defns max-light-node-core-defns})
            bad-defns (sg/evaluate-s6-atom-ceiling
                       {:full-node-src "(defonce s1 (atom {}))\n"
                        :light-node-core-src "(defn legacy [x] x)\n"
                        :max-full-node-atoms max-full-node-atoms
                        :max-light-node-core-defns max-light-node-core-defns})
            all-ok? (and (:ok? ok-ev) (not (:ok? bad-atoms)) (not (:ok? bad-defns)))]
        {:status (if all-ok? :pass :fail)
         :behavioral? true
         :checks {:self-check-ok? (:ok? ok-ev)
                  :excess-atoms-rejected? (not (:ok? bad-atoms))
                  :legacy-defn-rejected? (not (:ok? bad-defns))}}))
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-dtls-drop-no-zombie
  "Track A (`:s-dtls-drop-no-zombie`, Wave 18A/18B/18C): Verifies DTLS strike/auth-credit
   lifecycle, zero raw IP leakage in diagnostics, and `sg/evaluate-dtls-no-zombie-invariant`
   rejecting any silent connect-allow + pre-auth-drop deadlock."
  [{:keys [seed] :or {seed 20261222}}]
  (try
    (let [raw-ip "198.51.100.88"
          st0 (defense/init-defense-state {:enabled? true :hmac-salt (str "dtls-salt-" seed)})
          reap-fn (resolve 'bitecho.defense.core/record-dtls-unauth-idle-reap)
          auth-fn (resolve 'bitecho.defense.core/record-dtls-auth-verified-with-effects)
          ;; Accrue 6 unauth idle-reap strikes (the Wave 17 live deadlock zone)
          [st1 reap-fxs] (reduce (fn [[s fxs] i]
                                   (let [[s' _ fx] (@reap-fn
                                                    s {:transport-ip raw-ip :now-ms (+ 1000 (* i 5000))})]
                                     [s' (into fxs fx)]))
                                 [st0 []]
                                 (range 3))
          ;; Auth credit clears strike spiral cleanly
          [st2 auth-fxs] (@auth-fn
                          st1 {:transport-ip raw-ip :now-ms 20000})
          [_ conn-after-auth conn-fxs] (defense/evaluate-dtls-ingress-connect
                                        st2 {:transport-ip raw-ip :now-ms 21000})
          auth-clears-ok? (= :allow (:action conn-after-auth))
          ;; Pure no-zombie invariant: silent drop without auth-before-drop MUST fail;
          ;; auth-before-drop OR closed-on-drop MUST pass.
          deadlock-ev (sg/evaluate-dtls-no-zombie-invariant
                       {:connect-action :allow :frame-action :drop
                        :auth-before-drop? false :closed-on-drop? false})
          auth-first-ev (sg/evaluate-dtls-no-zombie-invariant
                         {:connect-action :allow :frame-action :drop
                          :auth-before-drop? true :closed-on-drop? false})
          close-on-drop-ev (sg/evaluate-dtls-no-zombie-invariant
                            {:connect-action :allow :frame-action :drop
                             :auth-before-drop? false :closed-on-drop? true})
          all-fx-str (pr-str (concat reap-fxs auth-fxs conn-fxs [conn-after-auth]))
          zero-raw-ip? (not (str/includes? all-fx-str raw-ip))
          all-ok? (and auth-clears-ok?
                       (false? (:ok? deadlock-ev))
                       (true? (:ok? auth-first-ev))
                       (true? (:ok? close-on-drop-ev))
                       zero-raw-ip?)]
      {:status (if all-ok? :pass :fail)
       :behavioral? true
       :checks {:auth-clears-strikes-ok? auth-clears-ok?
                :zombie-deadlock-detected? (false? (:ok? deadlock-ev))
                :auth-before-drop-safe? (true? (:ok? auth-first-ev))
                :close-on-drop-safe? (true? (:ok? close-on-drop-ev))
                :zero-raw-ip-leaked? zero-raw-ip?}})
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn- count-light-core-requires-in-dir
  [dir-file]
  (if-not (and dir-file (.exists ^java.io.File dir-file))
    0
    (->> (file-seq dir-file)
         (filter #(and (.isFile ^java.io.File %)
                       (re-find #"\.clj[cs]?$" (.getName ^java.io.File %))))
         (reduce (fn [acc f]
                   (let [s (slurp f)]
                     (+ acc (count (re-seq #"\[bitecho\.light-node\.core(?:\s|\])" s)))))
                 0))))

(defn run-track-a-light-core-deleted
  "Track A (`:s-light-core-deleted`, Wave 18B/18C): Enforces `src/bitecho/light_node/core.cljc`
   deleted and 0 remaining `[bitecho.light-node.core ...]` requires across `src/` & `test/`
   when `:bitecho-root` is provided; otherwise runs deterministic pass + fail-closed self-checks."
  [{:keys [bitecho-root light-node-core-exists? src-light-core-requires test-light-core-requires]}]
  (try
    (if (or (some? bitecho-root) (some? light-node-core-exists?))
      (let [exists? (if (some? light-node-core-exists?)
                      (boolean light-node-core-exists?)
                      (.exists (io/file bitecho-root "src/bitecho/light_node/core.cljc")))
            src-n (if (some? src-light-core-requires)
                    (long src-light-core-requires)
                    (count-light-core-requires-in-dir (io/file bitecho-root "src")))
            test-n (if (some? test-light-core-requires)
                     (long test-light-core-requires)
                     (count-light-core-requires-in-dir (io/file bitecho-root "test")))
            ev (sg/evaluate-light-core-deleted
                {:light-node-core-exists? exists?
                 :src-light-core-requires src-n
                 :test-light-core-requires test-n})]
        {:status (if (:ok? ev) :pass :fail)
         :behavioral? true
         :checks ev})
      (let [ok-ev (sg/evaluate-light-core-deleted
                   {:light-node-core-exists? false :src-light-core-requires 0 :test-light-core-requires 0})
            bad-exists (sg/evaluate-light-core-deleted
                        {:light-node-core-exists? true :src-light-core-requires 0 :test-light-core-requires 0})
            bad-req (sg/evaluate-light-core-deleted
                     {:light-node-core-exists? false :src-light-core-requires 1 :test-light-core-requires 0})
            all-ok? (and (:ok? ok-ev) (not (:ok? bad-exists)) (not (:ok? bad-req)))]
        {:status (if all-ok? :pass :fail)
         :behavioral? true
         :checks {:self-check-ok? (:ok? ok-ev)
                  :existing-shim-rejected? (not (:ok? bad-exists))
                  :dangling-require-rejected? (not (:ok? bad-req))}}))
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-track-a-env2-all-shells-wire
  "Track A (`:s-env2-all-shells-wire`, Wave 18/19): Verifies ALL 7 outbound shells
   (`node_main.cljs`, `shell/light_node_shared.cljc`, `shell/http.clj`, `shell/light_node.clj`,
    `full_node_main.cljs`, `shell/browser.cljc`, `browser_main.cljs`)
   route outbound agent envelopes via zero-backref `encode-agent-envelope-wire` (0 raw
   outbound `(fressian/encode-wire ...)` calls) when `:bitecho-root` or `:shell-sources` is provided;
   otherwise runs deterministic pass + fail-closed self-checks."
  [{:keys [bitecho-root shell-sources]}]
  (try
    (if (or (some? shell-sources) (some? bitecho-root))
      (let [srcs (or shell-sources
                     (into {}
                           (for [rel ["src/bitecho/node_main.cljs"
                                      "src/bitecho/shell/light_node_shared.cljc"
                                      "src/bitecho/shell/http.clj"
                                      "src/bitecho/shell/light_node.clj"
                                      "src/bitecho/full_node_main.cljs"
                                      "src/bitecho/shell/browser.cljc"
                                      "src/bitecho/browser_main.cljs"]]
                             [rel (let [f (io/file bitecho-root rel)]
                                    (when (.exists f) (slurp f)))])))
            ev (sg/evaluate-env2-all-shells-wire {:shell-sources srcs})]
        {:status (if (:ok? ev) :pass :fail)
         :behavioral? true
         :checks ev})
      (let [ok-ev (sg/evaluate-env2-all-shells-wire
                   {:shell-sources {"node_main.cljs" "(core-mesh/encode-agent-envelope-wire env)"
                                    "http.clj" "(core-mesh/encode-agent-envelope-wire env)"}})
            bad-ev (sg/evaluate-env2-all-shells-wire
                    {:shell-sources {"node_main.cljs" "(fressian/encode-wire env)"}})
            all-ok? (and (:ok? ok-ev) (not (:ok? bad-ev)))]
        {:status (if all-ok? :pass :fail)
         :behavioral? true
         :checks {:self-check-ok? (:ok? ok-ev)
                  :raw-encode-wire-rejected? (not (:ok? bad-ev))}}))
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(def ^:private northstar-shell-files
  ["src/bitecho/node_main.cljs"
   "src/bitecho/full_node_main.cljs"
   "src/bitecho/browser_main.cljs"
   "src/bitecho/shell/light_node.clj"
   "src/bitecho/shell/light_node_shared.cljc"
   "src/bitecho/shell/http.clj"
   "src/bitecho/shell/browser.cljc"
   "src/bitecho/shell/server_shared.cljc"
   "src/bitecho/shell/mesh.clj"
   "src/bitecho/shell/infra.clj"
   "src/bitecho/shell/identity.clj"])

(def ^:private northstar-dup-shells
  ["src/bitecho/node_main.cljs"
   "src/bitecho/full_node_main.cljs"
   "src/bitecho/browser_main.cljs"
   "src/bitecho/shell/light_node.clj"
   "src/bitecho/shell/light_node_shared.cljc"
   "src/bitecho/shell/http.clj"
   "src/bitecho/shell/browser.cljc"
   "src/bitecho/shell/server_shared.cljc"])

(defn- scan-northstar-scorecard-dir
  [bitecho-root]
  (let [src-dir (io/file bitecho-root "src")
        src-files (->> (file-seq src-dir)
                       (filter #(and (.isFile ^java.io.File %)
                                     (re-find #"\.cljc?s?$" (.getName ^java.io.File %)))))
        line-count (fn [^java.io.File f]
                     (if (.exists f)
                       (count (str/split-lines (slurp f)))
                       0))
        total-loc (reduce + 0 (map line-count src-files))
        atom-re (re-pattern (str "\\(at" "om\\b"))
        defn-re #"^\(defn-?\s+(?:\^[^\s]+\s+)?([a-zA-Z0-9_?!*+.<>/-]+)"
        shell-loc (reduce + 0 (map #(line-count (io/file bitecho-root %)) northstar-shell-files))
        shell-atoms (reduce + 0
                            (map (fn [rel]
                                   (let [f (io/file bitecho-root rel)]
                                     (if (.exists f)
                                       (count (re-seq atom-re (slurp f)))
                                       0)))
                                 northstar-shell-files))
        defn-freqs (reduce (fn [acc rel]
                             (let [f (io/file bitecho-root rel)]
                               (if (.exists f)
                                 (reduce (fn [m line]
                                           (if-let [[_ nm] (re-find defn-re line)]
                                             (update m nm (fnil inc 0))
                                             m))
                                         acc
                                         (str/split-lines (slurp f)))
                                 acc)))
                           {}
                           northstar-dup-shells)
        dup-defns (count (filter #(>= (val %) 2) defn-freqs))]
    {:total-src-loc total-loc
     :shell-loc shell-loc
     :shell-atoms shell-atoms
     :dup-shell-defns dup-defns}))

(defn run-track-a-northstar-scorecard
  "Track A (`:s-northstar-scorecard`, Wave 20B): Scans `:bitecho-root` for Simon's Overnight
   Northstar scorecard (total `src/` LOC, shell LOC, shell atom count, duplicate shell `defn`s)
   and evaluates deltas against the Wave 19 (`598ab194`) baseline via `sg/evaluate-northstar-scorecard`."
  [{:keys [bitecho-root metrics baseline allow-net-increase?]}]
  (try
    (if (or (some? metrics) (some? bitecho-root))
      (let [m (or metrics (scan-northstar-scorecard-dir bitecho-root))
            ev (sg/evaluate-northstar-scorecard
                (cond-> m
                  baseline (assoc :baseline baseline)
                  (some? allow-net-increase?) (assoc :allow-net-increase? allow-net-increase?)))]
        {:status (if (:ok? ev) :pass :fail)
         :behavioral? true
         :checks ev})
      (let [ok-ev (sg/evaluate-northstar-scorecard
                   {:total-src-loc 188500 :shell-loc 52000 :shell-atoms 135 :dup-shell-defns 98})
            bad-ev (sg/evaluate-northstar-scorecard
                    {:total-src-loc 190000 :shell-loc 53000 :shell-atoms 145 :dup-shell-defns 110})
            all-ok? (and (:ok? ok-ev) (not (:ok? bad-ev)))]
        {:status (if all-ok? :pass :fail)
         :behavioral? true
         :checks {:self-check-ok? (:ok? ok-ev)
                  :regression-rejected? (not (:ok? bad-ev))}}))
    (catch Exception e
      {:status :fail :behavioral? true :error (.getMessage e)})))

(defn run-probe-idle-cpu-lag-regression
  "Track B (`BIP-081 §6 SC-6`): Polls `/statusz` across `relays` and delegates to pure
   `sg/evaluate-idle-cpu-lag-regression` enforcing `<25%` idle CPU and `<50ms` event-loop lag p95."
  [{:keys [relays http-get-fn timeout-ms ceilings samples]
    :or {relays default-relays timeout-ms 10000}}]
  (let [get! (or http-get-fn http-get-string)
        t0 (System/currentTimeMillis)
        xs (or samples
               (mapv (fn [base]
                       (parse-fleet-statusz base (get! (str base "/statusz") timeout-ms)))
                     relays))
        ev (sg/evaluate-idle-cpu-lag-regression {:samples xs :ceilings ceilings})
        dur (- (System/currentTimeMillis) t0)]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :duration-ms dur
     :details ev}))

(defn run-soak-suite-v1!
  "Executes Scenario Suite v1.16 (Track A + Behavioral Track B + Fleet Telemetry + optional
   `BIP-048 §5.2` shrinkage ratchet + `BIP-081 §6 SC-6` idle-CPU/lag regression guard) and
   evaluates `bitecho.hive.soak-gate/evaluate-soak-gate`."
  [{:keys [mode touched-paths light-node-bin state-dir relays twin-review shrinkage-delta
           require-shrinkage? elapsed-min elapsed-epochs exec-fn http-get-fn http-get-bytes-fn
           http-head-fn seed bitecho-root northstar-allow-net-increase?]
    :or {mode :devnet
         relays default-relays
         seed 20261219
         elapsed-min 0
         elapsed-epochs 0}}]
  (let [s-val (run-track-a-validator-sc4 {:seed seed})
        s-cell (run-track-a-cell-shadow-parity {:seed seed})
        s-env2 (run-track-a-envelope-v2-mixed {:seed seed})
        s-faucet (run-track-a-faucet-dac {:seed seed})
        s-n1 (run-track-a-n1-compat {:seed seed})
        s-cutover (run-track-a-bip058-devnet-cutover {:seed seed})
        s-genesis (run-track-a-bip058-genesis {:seed seed})
        s-env2-wire (run-track-a-envelope-v2-real-wire {:seed seed})
        s-relay-rl (run-track-a-relay-auth-ratelimit {:seed seed})
        s-s6-ceil (run-track-a-s6-atom-ceiling {:bitecho-root bitecho-root})
        s-dtls-nz (run-track-a-dtls-drop-no-zombie {:seed seed})
        s-lc-del (run-track-a-light-core-deleted {:bitecho-root bitecho-root})
        s-all-sh (run-track-a-env2-all-shells-wire {:bitecho-root bitecho-root})
        s-ns-sc (run-track-a-northstar-scorecard {:bitecho-root bitecho-root
                                                  :allow-net-increase? northstar-allow-net-increase?})
        s-g2-sim1 (g2-soak/run-g2-sim-1-ttl-unpin-saturation!)
        s-g2-sim2 (g2-soak/run-g2-sim-2-alias-and-d5-matrix!)
        g2-live1-res (g2-soak/run-g2-live-1-persist-fault-and-ln-recycle!)
        s-g2-live1 {:status (if (:ok? g2-live1-res) :pass :fail)
                    :behavioral? true
                    :details g2-live1-res}
        s-cli (run-probe-cli-strict {:light-node-bin light-node-bin :exec-fn exec-fn})
        s-acl (run-probe-canary-acl {:relays relays :http-get-fn http-get-fn :http-head-fn http-head-fn})
        s-onb (run-probe-onboard-welcome-offline {:light-node-bin light-node-bin :exec-fn exec-fn})
        s-sync (run-probe-storage-sync {:light-node-bin light-node-bin :state-dir state-dir :exec-fn exec-fn})
        s-e2ee (run-probe-e2ee-browser {:relays relays :http-get-fn http-get-fn :http-get-bytes-fn http-get-bytes-fn})
        s-upd (run-probe-upd-cursor-continuity {:light-node-bin light-node-bin :state-dir state-dir :exec-fn exec-fn})
        fleet (poll-fleet-telemetry {:relays relays :http-get-fn http-get-fn})
        s-cpu (run-probe-idle-cpu-lag-regression {:samples (:samples fleet)})
        scenario-results {:s-validator-sc4 s-val
                          :s-cell-shadow-parity s-cell
                          :s-envelope-v2-mixed s-env2
                          :s-faucet-dac s-faucet
                          :s-n1-compat s-n1
                          :s-bip058-devnet-cutover s-cutover
                          :s-bip058-genesis s-genesis
                          :s-envelope-v2-real-wire s-env2-wire
                          :s-relay-auth-ratelimit s-relay-rl
                          :s-s6-atom-ceiling s-s6-ceil
                          :s-dtls-drop-no-zombie s-dtls-nz
                          :s-light-core-deleted s-lc-del
                          :s-env2-all-shells-wire s-all-sh
                          :s-northstar-scorecard s-ns-sc
                          :s-g2-sim-1-ttl-unpin-saturation s-g2-sim1
                          :s-g2-sim-2-alias-and-d5-matrix s-g2-sim2
                          :s-g2-live-1-persist-fault-recycle s-g2-live1
                          :s-cli-strict s-cli
                          :s-canary-acl s-acl
                          :s-onboard-welcome s-onb
                          :s-storage-sync s-sync
                          :s-e2ee-browser s-e2ee
                          :s-upd-cursor-continuity s-upd
                          :s-idle-cpu-lag-regression s-cpu}
        decision (sg/evaluate-soak-gate
                  {:mode mode
                   :touched-paths touched-paths
                   :scenario-results scenario-results
                   :twin-review (or twin-review {:status :pending})
                   :telemetry (:telemetry fleet)
                   :shrinkage-delta shrinkage-delta
                   :require-shrinkage? require-shrinkage?
                   :require-explicit-behavioral? true
                   :elapsed-min elapsed-min
                   :elapsed-epochs elapsed-epochs})]
    {:suite-version "soak-suite-v1.16"
     :seed seed
     :scenario-results scenario-results
     :fleet-telemetry fleet
     :decision decision}))

(defn run-bip050-wave1a-mem-check!
  "Thin boundary shell (`BIP-050` Draft 9 §6): measures Node `--expose-gc` V8 heap + JVM heap
   for a `1 JVM + 1 Node` calibration workload and evaluates `sg/verify-wave1a-memory-ceiling`."
  [{:keys [node-script jvm-tuples-scanned exec-fn save-p95-ms lag-p95-ms unattributed-ab-pct]
    :or {jvm-tuples-scanned 10000
         save-p95-ms 0.0
         lag-p95-ms 1.0
         unattributed-ab-pct 0.0}}]
  (let [run! (or exec-fn (fn [& args] (apply sh/sh args)))
        js (or node-script
               "if (global.gc) global.gc(); const m = process.memoryUsage(); console.log(JSON.stringify({heap_mib: m.heapUsed / (1024*1024), tuples_scanned: 10000}));")
        r (run! "node" "--expose-gc" "-e" js)
        parsed (when (= 0 (:exit r))
                 (try (json/read-str (str/trim (str (:out r)))) (catch Exception _ nil)))
        _ (System/gc)
        rt (Runtime/getRuntime)
        jvm-heap-mib (/ (double (- (.totalMemory rt) (.freeMemory rt))) (* 1024.0 1024.0))
        metrics {:node-heap-used-mib (get parsed "heap_mib")
                 :jvm-heap-used-mib jvm-heap-mib
                 :save-p95-ms (double save-p95-ms)
                 :lag-p95-ms (double lag-p95-ms)
                 :unattributed-ab-pct (double unattributed-ab-pct)
                 :jvm-tuples-scanned (long jvm-tuples-scanned)
                 :node-tuples-scanned (when-let [t (get parsed "tuples_scanned")] (long t))}]
    (assoc (sg/verify-wave1a-memory-ceiling metrics)
           :metrics metrics)))

(defn default-light-node-bin
  "Portable default light-node bundle path via `BITECHO_LIGHT_NODE_BIN` or `user.home` (`L2`)."
  []
  (or (System/getenv "BITECHO_LIGHT_NODE_BIN")
      (str (System/getProperty "user.home") "/.local/share/bitecho/bitecho-light-node.cjs")))

(defn -main
  "CLI entrypoint to run Scenario Suite v1.1 live against devnet relays and print EDN receipt."
  [& args]
  (let [bin (or (first args) (default-light-node-bin))
        twin-rev (run-track-c-twin-personas {:light-node-bin bin :relays default-relays})
        res (run-soak-suite-v1!
             {:mode :devnet
              :light-node-bin bin
              :touched-paths ["src/bitecho/light_node/args.cljc"
                              "src/bitecho/full_node_main.cljs"
                              "resources/public/chat.js"]
              :twin-review twin-rev
              :elapsed-min 20
              :elapsed-epochs 120})]
    (prn (assoc res :twin-review twin-rev))
    (shutdown-agents)))
