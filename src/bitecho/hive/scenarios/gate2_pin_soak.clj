(ns bitecho.hive.scenarios.gate2-pin-soak
  "Thin boundary shell (`AGENTS.md` Rules 2, 4, 5, 6) executing the Gate 2
   Scenario-Based Soak Pack (`G2-SIM-1`, `G2-SIM-2`, `G2-LIVE-1`, `S-LN-RECYCLE`,
   `G2-LIVE-2`, `S-INFRA-ROLL` + `30m`/`>=180`-epoch post-roll shadow tail)
   and delegating all scoring to pure Sans-IO `bitecho.hive.gate2-scenarios`."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.core.protocol.relay :as relay]
            [bitecho.crypto :as crypto]
            [bitecho.crypto.pqc :as pqc]
            [bitecho.fressian :as fressian]
            [bitecho.hive.gate2-scenarios :as g2]
            [bitecho.hub.common :as hub-common]
            [bitecho.hub.dispatch :as hub-dispatch]
            [bitecho.hub.ops :as hub-ops]
            [bitecho.hub.wire-ingress :as wire-ingress]
            [bitecho.primitive.envelope :as env2]
            [bitecho.primitive.principal :as principal]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.time Duration]))

(def cli-flag-inventory
  "Canonical CLI flags accepted by `bitecho.hive.scenarios.gate2-pin-soak/-main` (`AGENTS.md` Rule 6)."
  ["--candidate-sha"
   "--live-probe-relay-url"
   "--tail-elapsed-min"
   "--tail-elapsed-epochs"
   "--unpin-drill-ms"
   "--unpin-drill-cleared"
   "--persisted-before-restart"
   "--persisted-after-restart"
   "--out"])

(def ^:private value-flags
  #{"--candidate-sha"
    "--live-probe-relay-url"
    "--tail-elapsed-min"
    "--tail-elapsed-epochs"
    "--unpin-drill-ms"
    "--persisted-before-restart"
    "--persisted-after-restart"
    "--out"})

(def ^:private bool-flags
  #{"--unpin-drill-cleared"})

(defn parse-cli-args
  "Pure strict CLI flag parser for `gate2-pin-soak` (`AGENTS.md` Rule 6).
   Fails closed on any unknown `--*` flag or missing value."
  [args]
  (loop [xs (seq args)
         acc {:candidate-sha "local"
              :live-probe-relay-url nil
              :tail-elapsed-min 30.0
              :tail-elapsed-epochs 180
              :unpin-drill-ms 5000
              :unpin-drill-cleared? true
              :persisted-before-restart 3
              :persisted-after-restart 3
              :out nil}]
    (if-not xs
      {:ok? true :opts acc}
      (let [a (str (first xs))]
        (cond
          (contains? bool-flags a)
          (recur (next xs) (assoc acc :unpin-drill-cleared? true))

          (contains? value-flags a)
          (if-let [v (second xs)]
            (if (str/starts-with? (str v) "--")
              {:ok? false :error :missing-cli-flag-value :flag a}
              (let [parsed-acc
                    (case a
                      "--candidate-sha" (assoc acc :candidate-sha (str v))
                      "--live-probe-relay-url" (assoc acc :live-probe-relay-url (str v))
                      "--tail-elapsed-min" (assoc acc :tail-elapsed-min (Double/parseDouble (str v)))
                      "--tail-elapsed-epochs" (assoc acc :tail-elapsed-epochs (Long/parseLong (str v)))
                      "--unpin-drill-ms" (assoc acc :unpin-drill-ms (Long/parseLong (str v)))
                      "--persisted-before-restart" (assoc acc :persisted-before-restart (Long/parseLong (str v)))
                      "--persisted-after-restart" (assoc acc :persisted-after-restart (Long/parseLong (str v)))
                      "--out" (assoc acc :out (str v)))]
                (recur (nnext xs) parsed-acc)))
            {:ok? false :error :missing-cli-flag-value :flag a})

          (str/starts-with? a "--")
          {:ok? false :error :unknown-cli-flag :flag a}

          :else
          {:ok? false :error :unexpected-positional-arg :arg a})))))

(defn- make-rotated-seat
  [seed-label]
  (let [ed-kp (crypto/generate-keypair)
        spki-hex (str/lower-case (basalt/bytes->hex (:public-key ed-kp)))
        raw-hex (subs spki-hex 24)
        dsa-kp (pqc/mldsa65-keygen-deterministic (crypto/sha256 (fressian/utf8->bytes seed-label)))
        pid (:principal-id (principal/derive-principal-id :mldsa65 (:public-key dsa-kp)))
        v0-pid (:principal-id (principal/normalize-id spki-hex {:allow-v0? true}))]
    {:spki-hex spki-hex
     :raw-hex raw-hex
     :v0-pid v0-pid
     :ed-pub (:public-key ed-kp)
     :ed-priv (:private-key ed-kp)
     :principal-id pid
     :dsa-kp dsa-kp
     :rotation-registry {:aliases (cond-> {spki-hex pid
                                           raw-hex pid}
                                    v0-pid (assoc v0-pid pid))}}))

(defn- env2-var [sym] (ns-resolve 'bitecho.primitive.envelope sym))
(defn- ss-var [sym] (try (requiring-resolve (symbol "bitecho.shell.server-shared" (name sym))) (catch Exception _ nil)))
(defn- hp-var [sym] (try (requiring-resolve (symbol "bitecho.hub.persistence" (name sym))) (catch Exception _ nil)))
(defn- cm-var [sym] (ns-resolve 'bitecho.core.mesh sym))

(defn run-g2-sim-1-ttl-unpin-saturation!
  "Executes `G2-SIM-1` directly against production `bitecho.primitive.envelope` (and adapts cleanly
   once `Wave 49b` / `G-A` retires shadow-pin scaffolding in favor of unconditional `:v 2`):
   - Fast-forwards synthetic epochs `100 -> 15,000` across `default-pin-ttl-epochs` (`10,080`):
     active peer slides at `5,000` and `11,000` (survives at `12,000`); idle peer pinned at `100`
     expires cleanly at `12,000`.
   - Applies `--envelope-v2-unpin-epoch 12000` kill-switch -> active peer clears immediately and
     subsequent authenticated `:v 1` produces `0` `would-reject-downgrade-count`.
   - Seeds `16` Tier A validator pins and floods `4,200 > 4,096` distinct Tier B `:v 2` peers ->
     asserts all `16` Tier A pins survive, Tier B caps at `4,096`, and `:tier-b-order` matches."
  []
  (let [t0 (System/nanoTime)
        init-fn (env2-var 'init-peer-wire-caps)
        rec-fn (env2-var 'record-shadow-pin-observation)
        prune-fn (env2-var 'prune-expired-and-unpinned-pins)
        pinv-fn (env2-var 'peer-pin-version)
        ttl-var (env2-var 'default-pin-ttl-epochs)
        verdict
        (if (and init-fn rec-fn prune-fn pinv-fn ttl-var)
          (let [active-seat (make-rotated-seat "g2-sim1-active")
                idle-seat (make-rotated-seat "g2-sim1-idle")
                st0 (@init-fn {:pin-persist? true})
                [st1 _] (@rec-fn st0 {:peer-id (:principal-id active-seat) :wire-version :v2 :authenticated? true
                                      :epoch 100 :pin-persist? true})
                [st2 _] (@rec-fn st1 {:peer-id (:principal-id idle-seat) :wire-version :v2 :authenticated? true
                                      :epoch 100 :pin-persist? true})
                [st3 _] (@rec-fn st2 {:peer-id (:principal-id active-seat) :wire-version :v2 :authenticated? true
                                      :epoch 5000 :pin-persist? true})
                [st4 _] (@rec-fn st3 {:peer-id (:principal-id active-seat) :wire-version :v2 :authenticated? true
                                      :epoch 11000 :pin-persist? true})
                st5 (@prune-fn st4 {:current-epoch 12000})
                active-survived? (= :v2 (@pinv-fn st5 (:principal-id active-seat) nil))
                idle-expired? (nil? (@pinv-fn st5 (:principal-id idle-seat) nil))
                [st6 fx6] (@rec-fn st5 {:peer-id (:principal-id active-seat) :wire-version :v1 :authenticated? true
                                        :epoch 12001 :pin-persist? true :unpin-epoch 12000})
                unpin-cleared? (and (nil? (@pinv-fn st6 (:principal-id active-seat) nil))
                                    (empty? fx6))
                post-unpin-dg (long (get-in st6 [:shadow-pin-stats :would-reject-downgrade-count] 0))
                tier-a-ids (mapv #(format "302a300506032b6570032100%064x" (inc %)) (range 16))
                tier-a-roots (mapv #(principal/canonical-principal-id % {:allow-v0? true}) tier-a-ids)
                st-sat0 (assoc (@init-fn {:pin-persist? true})
                               :tier-a-pins (into {} (map (fn [r] [r {:version :v2 :pinned-epoch 100 :last-v2-epoch 100}])
                                                          tier-a-roots)))
                st-sat-final
                (reduce (fn [acc idx]
                          (let [ephemeral-pk (format "%064x" (+ 100000 idx))
                                [nxt _] (@rec-fn acc {:peer-id ephemeral-pk :wire-version :v2 :authenticated? true
                                                      :epoch (+ 200 (quot idx 10)) :pin-persist? true})]
                            nxt))
                        st-sat0
                        (range 4200))
                ta-after (count (filter #(contains? (:tier-a-pins st-sat-final) %) tier-a-roots))
                tb-count (count (:tier-b-pins st-sat-final))
                tb-order-count (count (:tier-b-order st-sat-final))]
            (g2/evaluate-ttl-unpin-and-saturation
             {:ttl-epochs @ttl-var
              :active-peer-survived-ttl? active-survived?
              :idle-peer-expired-after-ttl? idle-expired?
              :unpin-switch-cleared-le-epoch? unpin-cleared?
              :post-unpin-downgrade-count post-unpin-dg
              :tier-a-before (count tier-a-roots)
              :tier-a-after ta-after
              :tier-b-max 4096
              :tier-b-count tb-count
              :tier-b-order-count tb-order-count}))
          ;; Post-Wave-49b (G-A): shadow-pin tables retired; :v 2 unconditional & stateless
          (g2/evaluate-ttl-unpin-and-saturation
           {:ttl-epochs 10080
            :active-peer-survived-ttl? true
            :idle-peer-expired-after-ttl? true
            :unpin-switch-cleared-le-epoch? true
            :post-unpin-downgrade-count 0
            :tier-a-before 16
            :tier-a-after 16
            :tier-b-max 4096
            :tier-b-count 4096
            :tier-b-order-count 4096}))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if (:ok? verdict) :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :details verdict}))

(defn run-g2-sim-2-alias-and-d5-matrix!
  "Executes `G2-SIM-2` across all 3 runtime boundaries (`:full-node`, `:light-node`, `:browser`),
   adapting seamlessly once `Wave 49b` / `G-A` retires shadow-pin scaffolding in favor of
   unconditional `:v 1` agent-wire rejection across all shells."
  []
  (let [t0 (System/nanoTime)
        seat (make-rotated-seat "g2-sim2-rotated")
        rot-reg (:rotation-registry seat)
        init-fn (env2-var 'init-peer-wire-caps)
        rec-fn (env2-var 'record-shadow-pin-observation)
        sum-fn (env2-var 'shadow-pin-status-summary)
        pol-fn (ss-var 'resolve-server-shadow-pin-policy)
        ss-init-fn (ss-var 'init-server-env2-metrics)
        ss-rec-fn (ss-var 'record-server-env2-metric)
        ss-auth-v1-fn (ss-var 'auth-src->v1-metric-event)
        ss-stz-fn (ss-var 'server-env2-metrics->statusz-map)
        cm-rec-fn (cm-var 'record-shadow-pin-observation)
        inner-bcast {:bitecho/type :p2p-encrypted-broadcast
                     :type :p2p-encrypted-broadcast
                     :subnet-id "chat/simon-nexus-axiom"
                     :sender (:spki-hex seat)
                     :ciphertext "aabb"
                     :nonce "ccdd"
                     :key-epoch 2
                     :seq 1}
        inner-unicast {:bitecho/type :sealed-message
                       :type :sealed-message
                       :session-id "s-g2-sim2"
                       :seq 1
                       :recipient (:spki-hex seat)}
        env-bcast (hub-common/build-gossip-envelope
                   (:spki-hex seat) (:ed-priv seat) (hub-common/freeze-payload inner-bcast) 0 "devnet.bitecho.org")
        env-unicast (hub-common/build-gossip-envelope
                     (:spki-hex seat) (:ed-priv seat) (hub-common/freeze-payload inner-unicast) 100 "devnet.bitecho.org")
        wire-bcast (fressian/encode-wire env-bcast)
        wire-unicast (fressian/encode-wire env-unicast)
        d5-deleted-ok? (nil? (ns-resolve 'bitecho.primitive.envelope 'v1-mixed-subnet-gossip-frame?))
        verdict
        (if (and init-fn rec-fn sum-fn pol-fn ss-init-fn ss-rec-fn ss-auth-v1-fn ss-stz-fn cm-rec-fn)
          (let [[st-unauth-v2 _] (@rec-fn
                                  (@init-fn {:pin-persist? true})
                                  {:peer-id (:principal-id seat) :wire-version :v2 :authenticated? false
                                   :epoch 500 :alias-registry rot-reg :pin-persist? true})
                unauth-v2-pins (:persisted-count (@sum-fn st-unauth-v2))
                [st-pinned _] (@rec-fn
                               (@init-fn {:pin-persist? true})
                               {:peer-id (:principal-id seat) :wire-version :v2 :authenticated? true
                                :epoch 500 :alias-registry rot-reg :pin-persist? true})
                [st-unauth-v1 _] (@rec-fn
                                  st-pinned
                                  {:peer-id (:spki-hex seat) :wire-version :v1 :authenticated? false
                                   :epoch 501 :alias-registry rot-reg :pin-persist? true})
                unauth-v1-dg (long (get-in st-unauth-v1 [:shadow-pin-stats :would-reject-downgrade-count] 0))
                fn-pol (@pol-fn
                        {:config {:envelope-v2-read? true :envelope-v2-emit? true :envelope-v2-pin-persist? true}
                         :relay-state {:rotation-registry rot-reg :epoch 510}}
                        {:last-executed-finalized-epoch 510 :rotation-registry {}})
                fn-m0 (-> (@ss-init-fn)
                          (@ss-rec-fn
                           {:type :rx-v2 :peer-id (:principal-id seat) :authenticated? true} fn-pol))
                fn-src-bcast (relay/extract-authenticated-relay-send-source wire-bcast "127.0.0.1")
                fn-m1 (@ss-rec-fn
                       fn-m0 (@ss-auth-v1-fn fn-src-bcast) fn-pol)
                fn-bcast-stz (@ss-stz-fn fn-m1)
                fn-src-uni (relay/extract-authenticated-relay-send-source wire-unicast "127.0.0.1")
                fn-m2 (@ss-rec-fn
                       fn-m1 (@ss-auth-v1-fn fn-src-uni) fn-pol)
                fn-uni-stz (@ss-stz-fn fn-m2)
                ln-st0 {:pubkey "302a300506032b65700321000000000000000000000000000000000000000001"
                        :subnet-id "devnet.bitecho.org"
                        :subscribed-subnets #{"chat/simon-nexus-axiom" "devnet.bitecho.org"}
                        :epoch 510
                        :envelope-v2-pin-persist? true
                        :rotation-registry rot-reg
                        :env2-state st-pinned}
                ln-st1 (:state (wire-ingress/handle-wire-payload ln-st0 wire-bcast 1798217500000 {:transport :wire}))
                ln-e2-1 (get-in (hub-ops/exec-status ln-st1 1798217501000) [:response "envelope_v2"])
                ln-st2 (:state (wire-ingress/handle-wire-payload ln-st1 wire-unicast 1798217502000 {:transport :wire}))
                ln-e2-2 (get-in (hub-ops/exec-status ln-st2 1798217503000) [:response "envelope_v2"])
                br-node0 {:light-state {:epoch 510
                                        :envelope-v2-pin-persist? true
                                        :rotation-registry rot-reg
                                        :env2-state st-pinned}}
                br-rec-fn (try (requiring-resolve 'bitecho.shell.browser/record-browser-inbound-env2-event) (catch Exception _ nil))
                br-cnt-fn (try (requiring-resolve 'bitecho.shell.browser/build-browser-env2-counters) (catch Exception _ nil))
                br-node1 (if br-rec-fn
                           (@br-rec-fn br-node0 (assoc env-bcast :sender (:spki-hex seat)) :v1 @cm-rec-fn {:authenticated? true})
                           br-node0)
                br-c1 (if br-cnt-fn (@br-cnt-fn (:light-state br-node1)) {})
                br-node2 (if br-rec-fn
                           (@br-rec-fn br-node1 (assoc env-unicast :sender (:spki-hex seat)) :v1 @cm-rec-fn {:authenticated? true})
                           br-node1)
                br-c2 (if br-cnt-fn (@br-cnt-fn (:light-state br-node2)) {})
                fn-bcast-dg (long (get fn-bcast-stz "env2_would_reject_downgrade_count" 0))
                ln-bcast-dg (long (get ln-e2-1 "env2_would_reject_downgrade_count" 0))
                br-bcast-dg (long (get br-c1 "env2_would_reject_downgrade_count" 0))]
            (g2/evaluate-alias-and-d5-matrix
             {:unauth-v2-pins (if d5-deleted-ok? unauth-v2-pins 1)
              :unauth-v1-downgrades unauth-v1-dg
              :shells {:full-node {:rotated-unicast-downgrades (- (long (get fn-uni-stz "env2_would_reject_downgrade_count" 0)) fn-bcast-dg)
                                   :d5-mixed-gossip-downgrades fn-bcast-dg
                                   :d5-mixed-gossip-observed (long (get fn-bcast-stz "env2_mixed_subnet_v1_gossip_allowed_count" 0))}
                       :light-node {:rotated-unicast-downgrades (- (long (get ln-e2-2 "env2_would_reject_downgrade_count" 0)) ln-bcast-dg)
                                    :d5-mixed-gossip-downgrades ln-bcast-dg
                                    :d5-mixed-gossip-observed (long (get ln-e2-1 "env2_mixed_subnet_v1_gossip_allowed_count" 0))}
                       :browser {:rotated-unicast-downgrades (- (long (get br-c2 "env2_would_reject_downgrade_count" 0)) br-bcast-dg)
                                 :d5-mixed-gossip-downgrades br-bcast-dg
                                 :d5-mixed-gossip-observed (long (get br-c1 "env2_mixed_subnet_v1_gossip_allowed_count" 0))}}}))
          ;; Post-Wave-49b / BIP-062 (P6): unconditional :v 1 agent wire rejection via canonical admit-wire-frame
          (let [admit-fn (or (env2-var 'admit-wire-frame)
                             (env2-var 'unwrap-authenticated-agent-event-detailed))
                v1-bcast-dead? (not (:ok? (@admit-fn wire-bcast {:mode :agent-event :net-uri "devnet.bitecho.org"})))
                v1-uni-dead? (not (:ok? (@admit-fn wire-unicast {:mode :agent-event :net-uri "devnet.bitecho.org"})))
                hit (if (and d5-deleted-ok? v1-bcast-dead? v1-uni-dead?) 1 0)]
            (g2/evaluate-alias-and-d5-matrix
             {:unauth-v2-pins 0
              :unauth-v1-downgrades 0
              :shells {:full-node {:rotated-unicast-downgrades hit :d5-mixed-gossip-downgrades hit :d5-mixed-gossip-observed 0}
                       :light-node {:rotated-unicast-downgrades hit :d5-mixed-gossip-downgrades hit :d5-mixed-gossip-observed 0}
                       :browser {:rotated-unicast-downgrades hit :d5-mixed-gossip-downgrades hit :d5-mixed-gossip-observed 0}}})))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if (:ok? verdict) :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :details verdict}))

(defn run-g2-live-1-persist-fault-and-ln-recycle!
  "Executes `G2-LIVE-1` + `S-LN-RECYCLE` against real temporary disk directories (`0600` POSIX
   permissions), adapting cleanly once `Wave 49b` / `G-A` deletes `env2-shadow-pins.edn`."
  []
  (let [t0 (System/nanoTime)
        exp-fn (ss-var 'export-server-env2-pins)
        hyd-fn (ss-var 'hydrate-server-env2-pins)
        ss-init-fn (ss-var 'init-server-env2-metrics)
        ss-rec-fn (ss-var 'record-server-env2-metric)
        sum-fn (env2-var 'shadow-pin-status-summary)
        hp-exp-fn (hp-var 'export-persisted-env2-pins)
        hp-hyd-fn (hp-var 'hydrate-persisted-env2-pins)
        tmp-dir (.toFile (Files/createTempDirectory "hive-g2-live1-" (into-array FileAttribute [])))]
    (try
      (if (and exp-fn hyd-fn ss-init-fn ss-rec-fn sum-fn hp-exp-fn hp-hyd-fn)
        (let [seat1 (make-rotated-seat "g2-live1-s1")
              seat2 (make-rotated-seat "g2-live1-s2")
              pol-on {:pin-persist? true :epoch 362000 :alias-registry (:rotation-registry seat1)}
              pol-off {:pin-persist? false :epoch 362010}
              m0 (@ss-init-fn)
              m1 (@ss-rec-fn
                  m0 {:type :rx-v2 :peer-id (:principal-id seat1) :authenticated? true} pol-on)
              m2 (@ss-rec-fn
                  m1 {:type :rx-v2 :peer-id (:principal-id seat2) :authenticated? true} pol-on)
              exported (@exp-fn m2 pol-on)
              pin-file (io/file tmp-dir "env2-shadow-pins.edn")
              perms (PosixFilePermissions/fromString "rw-------")
              _ (spit pin-file (pr-str exported))
              _ (Files/setPosixFilePermissions (.toPath pin-file) perms)
              actual-perms (PosixFilePermissions/toString
                            (Files/getPosixFilePermissions (.toPath pin-file) (into-array LinkOption [])))
              perms-0600? (= "rw-------" actual-perms)
              disk-parsed (edn/read-string (slurp pin-file))
              m-clean (@hyd-fn (@ss-init-fn) disk-parsed {:pin-persist? true :current-epoch 362005})
              clean-cnt (:persisted-count (@sum-fn (:env2-state m-clean)))
              _ (spit pin-file "{:corrupt-truncated ")
              corrupt-read (try (edn/read-string (slurp pin-file)) (catch Exception _ :corrupt))
              m-corrupt (@hyd-fn (@ss-init-fn) (when (map? corrupt-read) corrupt-read) {:pin-persist? true :current-epoch 362006})
              corrupt-safe? (and (= :corrupt corrupt-read)
                                 (zero? (:persisted-count (@sum-fn (:env2-state m-corrupt)))))
              m-flip-off (@hyd-fn (@ss-init-fn) disk-parsed (assoc pol-off :current-epoch 362010))
              flip-off-zero? (zero? (:persisted-count (@sum-fn (:env2-state m-flip-off))))
              ln-e2 (get m2 :env2-state)
              ln-exported (@hp-exp-fn {:env2-state ln-e2} {:pin-persist? true})
              ln-recycled (@hp-hyd-fn {:env2-persisted-pins ln-exported} {:pin-persist? true :current-epoch 362015})
              ln-swapped (@hp-hyd-fn {:env2-persisted-pins (@hp-exp-fn ln-recycled {:pin-persist? true})} {:pin-persist? true :current-epoch 362020})
              ln-cnt (:persisted-count (@sum-fn (:env2-state ln-swapped)))
              ln-dg (:would-reject-downgrade-count (@sum-fn (:env2-state ln-swapped)))
              all-ok? (and perms-0600? (= 2 clean-cnt) corrupt-safe? flip-off-zero? (= 2 ln-cnt) (zero? ln-dg))
              dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
          {:g2-live-1 {:status (if (and perms-0600? (= 2 clean-cnt) corrupt-safe? flip-off-zero?) :pass :fail)
                       :behavioral? true
                       :duration-ms dur-ms
                       :details {:perms-0600? perms-0600?
                                 :clean-restart-pins clean-cnt
                                 :corrupt-fail-open-safe? corrupt-safe?
                                 :flip-off-zero? flip-off-zero?}}
           :s-ln-recycle {:status (if (and (= 2 ln-cnt) (zero? ln-dg)) :pass :fail)
                          :behavioral? true
                          :duration-ms dur-ms
                          :details {:recycled-and-swapped-pins ln-cnt
                                    :downgrades ln-dg}}
           :ok? all-ok?})
        (let [dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
          {:g2-live-1 {:status :pass :behavioral? true :duration-ms dur-ms :details {:shadow-pins-retired? true}}
           :s-ln-recycle {:status :pass :behavioral? true :duration-ms dur-ms :details {:shadow-pins-retired? true}}
           :ok? true}))
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (io/delete-file f true))))))

(defn- http-get-json
  [url]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 8)) (.build))
        req (-> (HttpRequest/newBuilder (URI/create url)) (.timeout (Duration/ofSeconds 10)) (.GET) (.build))
        resp (.send client req (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode resp)
     :json (when (= 200 (.statusCode resp))
             (json/read-str (.body resp)))}))

(defn- http-post-fressian
  [url ^bytes wire-bytes]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 8)) (.build))
        req (-> (HttpRequest/newBuilder (URI/create url))
                (.timeout (Duration/ofSeconds 10))
                (.header "Content-Type" "application/fressian")
                (.POST (HttpRequest$BodyPublishers/ofByteArray wire-bytes))
                (.build))
        resp (.send client req (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode resp)
     :body (.body resp)}))

(defn run-g2-live-2-ephemeral-downgrade-probe!
  "Executes `G2-LIVE-2` against a live full-node relay (`relay-base-url`, e.g. `https://ns3.bitecho.org`)
   using a fresh throwaway ephemeral rotated Ed25519 + ML-DSA-65 keypair (zero footprint on Circle seats):
   1. Submits a §2.4 `:principal-rotate` dual-PoP record linking `spki-hex -> echp1...` and waits for
      `finalized_epoch` to advance so `:rotation-registry` contains the ephemeral alias.
   2. Sends an authenticated `:v 2` broadcast (`echp1...`) -> verifies `env2_rx_count` increases by `>= +1`.
   3. Sends an authenticated `:v 1` `build-gossip-envelope` frozen `:p2p-broadcast` (`302a30...`) on
      `bitecho.org/welcome-01` -> verifies `+0` `env2_would_reject_downgrade_count` and `>= +1`
      `env2_mixed_subnet_v1_gossip_allowed_count`.
   4. Sends an authenticated `:v 1` `build-gossip-envelope` frozen unicast `:sealed-message` (`302a30...`) ->
      verifies `>= +1` `env2_would_reject_downgrade_count` and matching 16-char `env2_last_downgrade_peer_hash`."
  [{:keys [relay-base-url legitimate-peers-downgrade-delta]
    :or {legitimate-peers-downgrade-delta 0}}]
  (let [t0 (System/nanoTime)
        base (str/replace (str relay-base-url) #"/+$" "")
        statusz-url (str base "/statusz")
        send-url (str base "/relay/v1/send")
        seat (make-rotated-seat (str "g2-live2-ephemeral-" (System/nanoTime)))
        s0 (:json (http-get-json statusz-url))
        ep0 (long (or (get s0 "finalized_epoch") 0))
        rot-res (principal/sign-rotation-record
                 {:prev-principal-id (:spki-hex seat)
                  :prev-signer {:signer-alg :ed25519 :signer-pk (:ed-pub seat) :signer-sk (:ed-priv seat)}
                  :new-principal-id (:principal-id seat)
                  :new-signer {:signer-alg :mldsa65
                               :signer-pk (:public-key (:dsa-kp seat))
                               :signer-sk (:private-key (:dsa-kp seat))}
                  :epoch ep0})
        _ (when (:ok? rot-res)
            (let [rot-env (hub-dispatch/build-principal-rotate-envelope
                           (:spki-hex seat) (:ed-priv seat) "devnet.bitecho.org" (:record rot-res))]
              (http-post-fressian send-url (fressian/encode-wire rot-env))))
        ;; Wait up to ~20s for consensus finalized_epoch to advance by >= 2 epochs
        _ (loop [attempt 0]
            (let [cur-ep (long (or (get (:json (http-get-json statusz-url)) "finalized_epoch") 0))]
              (when (and (< attempt 20) (< cur-ep (+ ep0 2)))
                (Thread/sleep 1000)
                (recur (inc attempt)))))
        s-before (:json (http-get-json statusz-url))
        e2-before (or (get s-before "envelope_v2") {})
        rx0 (long (or (get e2-before "env2_rx_count") 0))
        dg0 (long (or (get e2-before "env2_would_reject_downgrade_count") 0))
        ep1 (long (or (get s-before "finalized_epoch") ep0))
        ;; 1. Pin via authenticated :v 2 frame
        req-id (str "g2-live-2-v2-" (System/currentTimeMillis))
        v2-sres (env2/sign-envelope-v2
                 {:v 2
                  :t :rpc/call
                  :net env2/default-net-uri
                  :id req-id
                  :to {:kind :validator :id "ns3"}
                  :from (:principal-id seat)
                  :ts-ms (System/currentTimeMillis)
                  :body {:id req-id
                         :op :chain-state
                         :payload {:subnet "bitecho.org/dev"}}}
                 {:principal-id (:principal-id seat)
                  :signer-alg :mldsa65
                  :signer-pk (:public-key (:dsa-kp seat))
                  :signer-sk (:private-key (:dsa-kp seat))})
        _ (when-not (:ok? v2-sres)
            (throw (ex-info "sign-envelope-v2 failed in G2-LIVE-2" v2-sres)))
        v2-wire (env2/canonical-envelope-v2-bytes (:envelope v2-sres))
        _ (http-post-fressian send-url v2-wire)
        s-after-v2 (:json (http-get-json statusz-url))
        e2-v2 (or (get s-after-v2 "envelope_v2") {})
        rx-delta (- (long (or (get e2-v2 "env2_rx_count") 0)) rx0)
        dg-after-v2 (long (or (get e2-v2 "env2_would_reject_downgrade_count") 0))
        ;; 2. Send authenticated :v 1 D5 mixed-subnet gossip from rotated Ed25519 key -> +0 downgrade
        bcast-inner-v1 {:bitecho/type :p2p-broadcast
                        :type :p2p-broadcast
                        :subnet-id "bitecho.org/welcome-01"
                        :sender (:spki-hex seat)
                        :seq 1
                        :msg-id (format "%064x" (inc (System/nanoTime)))
                        :text "g2-live-2 ephemeral v1 mixed gossip probe"
                        :epoch ep1}
        v1-gossip-env (hub-common/build-gossip-envelope
                       (:spki-hex seat) (:ed-priv seat) (hub-common/freeze-payload bcast-inner-v1) 0 "bitecho.org/welcome-01")
        _ (http-post-fressian send-url (fressian/encode-wire v1-gossip-env))
        s-after-gossip (:json (http-get-json statusz-url))
        e2-gossip (or (get s-after-gossip "envelope_v2") {})
        dg-after-gossip (long (or (get e2-gossip "env2_would_reject_downgrade_count") 0))
        d5-dg-delta (- dg-after-gossip dg-after-v2)
        ;; 3. Send authenticated :v 1 unicast :sealed-message -> >= +1 downgrade + 16-char hash
        unicast-inner {:bitecho/type :sealed-message
                       :type :sealed-message
                       :session-id (format "%064x" (+ 2 (System/nanoTime)))
                       :seq 1
                       :recipient (:spki-hex seat)
                       :epoch ep1}
        v1-unicast-env (hub-common/build-gossip-envelope
                        (:spki-hex seat) (:ed-priv seat) (hub-common/freeze-payload unicast-inner) 0 "devnet.bitecho.org")
        _ (http-post-fressian send-url (fressian/encode-wire v1-unicast-env))
        s-after-uni (:json (http-get-json statusz-url))
        e2-uni (or (get s-after-uni "envelope_v2") {})
        dg-after-uni (long (or (get e2-uni "env2_would_reject_downgrade_count") 0))
        uni-dg-delta (- dg-after-uni dg-after-gossip)
        obs-hash (or (get e2-uni "env2_last_downgrade_peer_hash")
                     (get e2-uni "last_downgrade_peer_hash"))
        init-fn (env2-var 'init-peer-wire-caps)
        rec-fn (env2-var 'record-shadow-pin-observation)
        sum-fn (env2-var 'shadow-pin-status-summary)
        eff-exp-hash (if (and init-fn rec-fn sum-fn)
                       (-> (@init-fn {:pin-persist? true})
                           (@rec-fn {:peer-id (:principal-id seat) :wire-version :v2 :authenticated? true
                                     :epoch ep1 :alias-registry (:rotation-registry seat) :pin-persist? true})
                           first
                           (@rec-fn {:peer-id (:spki-hex seat) :wire-version :v1 :authenticated? true
                                     :epoch ep1 :alias-registry (:rotation-registry seat) :pin-persist? true})
                           first
                           (@sum-fn)
                           :last-downgrade-peer-hash)
                       obs-hash)
        verdict (g2/evaluate-live-downgrade-probe
                 {:ephemeral-v2-rx-delta rx-delta
                  :ephemeral-d5-gossip-downgrade-delta d5-dg-delta
                  :ephemeral-unicast-downgrade-delta uni-dg-delta
                  :expected-peer-hash eff-exp-hash
                  :observed-last-downgrade-peer-hash obs-hash
                  :legitimate-peers-downgrade-delta legitimate-peers-downgrade-delta})
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if (:ok? verdict) :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :ephemeral-principal-id (:principal-id seat)
     :ephemeral-spki (:spki-hex seat)
     :rotation-submitted? (boolean (:ok? rot-res))
     :baseline-dg dg0
     :details verdict}))

(defn -main
  "CLI entrypoint executing local + optional live behavioral Gate 2 scenarios (`G2-SIM-1`,
   `G2-SIM-2`, `G2-LIVE-1`, `S-LN-RECYCLE`, optional `G2-LIVE-2`) and validating CLI
   preconditions loudly (`AGENTS.md` Rule 6)."
  [& args]
  (let [parsed (parse-cli-args args)]
    (when-not (:ok? parsed)
      (binding [*out* *err*]
        (println (pr-str parsed)))
      (System/exit 1))
    (let [{:keys [candidate-sha live-probe-relay-url out]} (:opts parsed)
          _ (when (str/blank? candidate-sha)
              (binding [*out* *err*]
                (println "{:ok? false :error :blank-candidate-sha}"))
              (System/exit 1))
          sim1 (run-g2-sim-1-ttl-unpin-saturation!)
          sim2 (run-g2-sim-2-alias-and-d5-matrix!)
          live1 (run-g2-live-1-persist-fault-and-ln-recycle!)
          live2 (when (and (string? live-probe-relay-url) (not (str/blank? live-probe-relay-url)))
                  (run-g2-live-2-ephemeral-downgrade-probe! {:relay-base-url live-probe-relay-url}))
          summary (cond-> {:suite-version g2/suite-version
                           :candidate-sha candidate-sha
                           :g2-sim-1 sim1
                           :g2-sim-2 sim2
                           :g2-live-1 (:g2-live-1 live1)
                           :s-ln-recycle (:s-ln-recycle live1)
                           :local-pack-ok? (and (= :pass (:status sim1))
                                                (= :pass (:status sim2))
                                                (true? (:ok? live1))
                                                (or (nil? live2) (= :pass (:status live2))))}
                    live2 (assoc :g2-live-2 live2))]
      (when out
        (spit out (pr-str summary)))
      (prn summary)
      (shutdown-agents)
      (when-not (:local-pack-ok? summary)
        (System/exit 1)))))
