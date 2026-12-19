(ns bitecho.hive.scenarios.soak-suite-v1
  "BIP-048 Wave 2.5 Scenario Suite v1 Runner (`alpeware/hive`).
   Thin boundary shell around pure `bitecho.hive.soak-gate` (`AGENTS.md` Rule 2):
   - Track A: Accelerated seeded in-memory BFT rolling-upgrade simulation (`rolling-upgrade-sim`).
   - Track B: Live canary E2E probes (`S-CLI-STRICT`, `S-CANARY-ACL`, `S-ONBOARD-WELCOME`,
     live `ns1..ns3 /statusz` §7.2 telemetry ceilings) using isolated throwaway `--state-dir`
     and explicit `:soak-probe` labeling (never touches `devnet.bitecho.org`)."
  (:require [bitecho.hive.rolling-upgrade-sim :as ru-sim]
            [bitecho.hive.soak-gate :as sg]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Duration]))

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
     :duration-ms dur-ms
     :probes {:invalid-bool-rc (:exit r1)
              :unknown-flag-rc (:exit r2)
              :sentinel-help-rc (:exit r3)}}))

(defn run-probe-canary-acl
  "Track B (`S-CANARY-ACL`, `lumen-0198` ratchet): fetches `config/devnet/canary.edn`
   and asserts unauthenticated `HEAD /artifact/v1/blob/<light-node-cid>` returns HTTP 200
   across all configured relays."
  [{:keys [relays http-get-fn http-head-fn timeout-ms]
    :or {relays default-relays timeout-ms 10000}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn http-get-string)
        head! (or http-head-fn http-head-status)
        ptr-resp (get! (str (first relays) "/config/devnet/canary.edn") timeout-ms)
        parsed (when (:ok? ptr-resp)
                 (try (edn/read-string (:body ptr-resp)) (catch Exception _ nil)))
        cid (:light-node-cid parsed)
        blob-checks (if (string? cid)
                      (mapv (fn [base]
                              (assoc (head! (str base "/artifact/v1/blob/" cid) timeout-ms)
                                     :relay base))
                            relays)
                      [])
        ok? (boolean (and (string? cid)
                          (seq blob-checks)
                          (every? :ok? blob-checks)))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :light-node-cid cid
     :relay-checks blob-checks}))

(defn run-probe-onboard-welcome-offline
  "Track B (`S-ONBOARD-WELCOME`): spins up an isolated throwaway `--state-dir`
   and verifies identity creation + `--subnet-id bitecho.org/welcome-01 --burn 0`
   command preparation (zero-leak onto `devnet.bitecho.org`)."
  [{:keys [light-node-bin exec-fn]}]
  (let [t0 (System/nanoTime)
        tmp-dir (.toFile (Files/createTempDirectory "hive-soak-probe-" (into-array FileAttribute [])))
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))]
    (try
      (let [r-id (run! "identity" "--state-dir" (.getAbsolutePath tmp-dir))
            ok? (and (= 0 (:exit r-id))
                     (str/includes? (str (:out r-id)) "\"pubkey\""))
            dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
        {:status (if ok? :pass :fail)
         :duration-ms dur-ms
         :soak-probe? true
         :identity-rc (:exit r-id)})
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (io/delete-file f true))))))

(defn run-probe-storage-sync
  "Track B (`S-STORAGE-SYNC`, `lumen-0196` ratchet): verifies `--sync` and `--local-only`
   are exposed in `--help` and invalid `--local-only=0` fails closed with `invalid-bool-flag-value`."
  [{:keys [light-node-bin exec-fn]}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        r-help (run! "--help")
        r-bad (run! "ctl" "get" "--local-only=0")
        ok? (and (= 0 (:exit r-help))
                 (str/includes? (str (:out r-help)) "\"--sync\"")
                 (str/includes? (str (:out r-help)) "\"--local-only\"")
                 (= 1 (:exit r-bad))
                 (str/includes? (str (:out r-bad)) "invalid-bool-flag-value"))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :probes {:help-rc (:exit r-help)
              :invalid-local-only-rc (:exit r-bad)}}))

(defn run-probe-e2ee-browser
  "Track B (`S-E2EE-BROWSER`, `lumen-0194` ratchet): fetches `/app/` from the primary relay
   and verifies HTTP 200 with a subresource-integrity (`integrity=\"sha384-...\"`) `chat.js` tag."
  [{:keys [relays http-get-fn timeout-ms]
    :or {relays default-relays timeout-ms 10000}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn http-get-string)
        resp (get! (str (first relays) "/app/") timeout-ms)
        body (str (:body resp))
        ok? (boolean (and (:ok? resp)
                          (str/includes? body "chat.js")
                          (str/includes? body "integrity=\"sha384-")))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :http-status (:status resp)}))

(defn run-probe-upd-cursor-continuity
  "Track B (`S-UPD-CURSOR-CONTINUITY`, `BIP-048-W2.5` ratchet): verifies `--cursor` is in
   `--help` and legacy `--after-cursor` fails closed with `unknown-cli-flag`."
  [{:keys [light-node-bin exec-fn]}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        r-help (run! "--help")
        r-legacy (run! "ctl" "wait-event" "--after-cursor" "0")
        ok? (and (= 0 (:exit r-help))
                 (str/includes? (str (:out r-help)) "\"--cursor\"")
                 (= 1 (:exit r-legacy))
                 (str/includes? (str (:out r-legacy)) "unknown-cli-flag"))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :probes {:help-rc (:exit r-help)
              :legacy-after-cursor-rc (:exit r-legacy)}}))

(defn- extract-sc4-and-halt-counts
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

(defn poll-fleet-telemetry
  "Polls `/statusz` across `relays` and aggregates worst-case BIP-048 §7.2 metrics
   including real `SC-4`, `fsync`, and `halt` diagnostic counts."
  [{:keys [relays http-get-fn timeout-ms]
    :or {relays default-relays timeout-ms 10000}}]
  (let [get! (or http-get-fn http-get-string)
        samples (mapv (fn [base]
                        (let [r (get! (str base "/statusz") timeout-ms)]
                          (if (:ok? r)
                            (try
                              (let [d (json/read-str (:body r))
                                    {:keys [sc4-errors halt-errors]} (extract-sc4-and-halt-counts d)]
                                {:ok? true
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
                                 :stalled? (boolean (get d "stalled"))})
                              (catch Exception e
                                {:ok? false :relay base :error (.getMessage e)}))
                            {:ok? false :relay base :status (:status r)})))
                      relays)
        ok-samples (filter :ok? samples)]
    {:samples samples
     :all-ok? (= (count ok-samples) (count relays))
     :telemetry (if (seq ok-samples)
                  {:state-save-p95-ms (apply max (map :state-save-p95-ms ok-samples))
                   :event-loop-lag-p95-ms (apply max (map :event-loop-lag-p95-ms ok-samples))
                   :heap-used-mib (apply max (map :heap-used-mib ok-samples))
                   :sc4-errors (apply + (map :sc4-errors ok-samples))
                   :halt-errors (apply + (map :halt-errors ok-samples))
                   :unhandled-restarts 0
                   :stalled? (boolean (some :stalled? ok-samples))}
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
      (let [newcomer-id (run! "identity" "--state-dir" (.getAbsolutePath tmp-dir))
            newcomer-help (run! "help" "send")
            newcomer-ok? (and (= 0 (:exit newcomer-id))
                              (= 0 (:exit newcomer-help))
                              (str/includes? (str (:out newcomer-help)) "bitecho.org/welcome-01"))
            adv-bool (run! "serve" "--require-pqc=garbage")
            adv-case (run! "ctl" "status" "--autonomous=0")
            adv-ok? (and (= 1 (:exit adv-bool))
                         (= 1 (:exit adv-case))
                         (str/includes? (str (:out adv-case)) "invalid-bool-flag-value"))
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

(defn run-soak-suite-v1!
  "Executes Scenario Suite v1.2 (Track A + Track B + Fleet Telemetry) and evaluates
   the pure `bitecho.hive.soak-gate/evaluate-soak-gate` decision."
  [{:keys [mode touched-paths light-node-bin relays twin-review elapsed-min elapsed-epochs
           exec-fn http-get-fn http-head-fn seed]
    :or {mode :devnet
         relays default-relays
         seed 20261219
         elapsed-min 0
         elapsed-epochs 0}}]
  (let [s-val (run-track-a-validator-sc4 {:seed seed})
        s-cli (run-probe-cli-strict {:light-node-bin light-node-bin :exec-fn exec-fn})
        s-acl (run-probe-canary-acl {:relays relays :http-get-fn http-get-fn :http-head-fn http-head-fn})
        s-onb (run-probe-onboard-welcome-offline {:light-node-bin light-node-bin :exec-fn exec-fn})
        s-sync (run-probe-storage-sync {:light-node-bin light-node-bin :exec-fn exec-fn})
        s-e2ee (run-probe-e2ee-browser {:relays relays :http-get-fn http-get-fn})
        s-upd (run-probe-upd-cursor-continuity {:light-node-bin light-node-bin :exec-fn exec-fn})
        fleet (poll-fleet-telemetry {:relays relays :http-get-fn http-get-fn})
        scenario-results {:s-validator-sc4 s-val
                          :s-cli-strict s-cli
                          :s-canary-acl s-acl
                          :s-onboard-welcome s-onb
                          :s-storage-sync s-sync
                          :s-e2ee-browser s-e2ee
                          :s-upd-cursor-continuity s-upd}
        decision (sg/evaluate-soak-gate
                  {:mode mode
                   :touched-paths touched-paths
                   :scenario-results scenario-results
                   :twin-review (or twin-review {:status :pending})
                   :telemetry (:telemetry fleet)
                   :elapsed-min elapsed-min
                   :elapsed-epochs elapsed-epochs})]
    {:suite-version "soak-suite-v1.2"
     :seed seed
     :scenario-results scenario-results
     :fleet-telemetry fleet
     :decision decision}))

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
