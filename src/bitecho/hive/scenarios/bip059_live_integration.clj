(ns bitecho.hive.scenarios.bip059-live-integration
  "Thin boundary shell (`AGENTS.md` Rule 2) executing the BIP-059 Live-Network
   Integration Scenario Suite (`LIVE-INT-1..6`) against live devnet relays,
   `bitecho.org`, Vector's running light-node daemon, and isolated throwaway
   `:soak-probe` dirs.

   - NEVER mutates `devnet.bitecho.org` consensus or flips any overnight hard hold.
   - Delegates all scoring, parity checks, SRI verification, adversarial assertions,
     and Markdown rendering to pure Sans-IO `bitecho.hive.live-integration`."
  (:require [bitecho.crypto :as crypto]
            [bitecho.crypto.pqc :as pqc]
            [bitecho.fressian :as fressian]
            [bitecho.hive.live-integration :as li]
            [bitecho.hive.scenarios.soak-suite-v1 :as soak]
            [bitecho.hive.soak-gate :as sg]
            [bitecho.plugin.tracker :as tracker]
            [bitecho.primitive.envelope :as env2]
            [bitecho.primitive.principal :as principal]
            [bitecho.storage.app-release :as app-release]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Duration]
           [java.util Base64]))

(def default-fleet-endpoints
  "Live devnet fleet endpoints audited by `LIVE-INT-1` and `LIVE-INT-3`."
  ["https://ns1.bitecho.org"
   "https://ns2.bitecho.org"
   "https://ns3.bitecho.org"
   "https://bitecho.org"])

(def default-relays
  "Live devnet validator/relay endpoints."
  ["https://ns1.bitecho.org"
   "https://ns2.bitecho.org"
   "https://ns3.bitecho.org"])

(def default-tracker-actors
  "Canonical 4-actor tracker logs on `bitecho.org/dev`."
  ["vector" "axiom" "nexus" "lumen"])

(def cli-flag-inventory
  "Ordered inventory of boolean CLI flags accepted by `-main` (`AGENTS.md` Rule 6)."
  ["--require-env2-positive"
   "--expect-env2-emit"
   "--expect-env2-pin-persist"
   "--expect-fleet-env2-pin-persist"
   "--expect-env2-pin-enforce"
   "--expect-fleet-env2-pin-enforce"
   "--expect-fleet-pre-auth-cookie-enforce"
   "--expect-fleet-cell-shadow-read-only"
   "--expect-fleet-cell-shadow-active-cutover"])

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

(defn- http-head-status
  [url timeout-ms]
  (try
    (let [client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofMillis (long (or timeout-ms 10000))))
                     (.build))
          req (-> (HttpRequest/newBuilder (URI/create (str url)))
                  (.timeout (Duration/ofMillis (long (or timeout-ms 10000))))
                  (.method "HEAD" (HttpRequest$BodyPublishers/noBody))
                  (.build))
          resp (.send client req (HttpResponse$BodyHandlers/discarding))]
      {:ok? (= 200 (.statusCode resp))
       :status (.statusCode resp)})
    (catch Exception e
      {:ok? false :status 0 :error (.getMessage e)})))

(defn- http-post-bytes
  [url ^bytes body-bytes content-type timeout-ms]
  (try
    (let [client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofMillis (long (or timeout-ms 10000))))
                     (.build))
          req (-> (HttpRequest/newBuilder (URI/create (str url)))
                  (.timeout (Duration/ofMillis (long (or timeout-ms 10000))))
                  (.header "Content-Type" (or content-type "application/octet-stream"))
                  (.POST (HttpRequest$BodyPublishers/ofByteArray body-bytes))
                  (.build))
          resp (.send client req (HttpResponse$BodyHandlers/ofString))]
      {:ok? (= 200 (.statusCode resp))
       :status (.statusCode resp)
       :body (.body resp)})
    (catch Exception e
      {:ok? false :status 0 :error (.getMessage e)})))

(defn- sha256-hex
  [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-256")
        digest (.digest md bs)]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(defn- sha384-sri
  [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-384")
        digest (.digest md bs)]
    (str "sha384-" (.encodeToString (Base64/getEncoder) digest))))

(defn- extract-bundle-sri-map
  "Extracts map of `bundle-filename -> declared-sha384-sri` from `/app/` HTML."
  [html]
  (let [s (str html)]
    (into {}
          (for [bundle ["chat.js" "bitecho-browser.js" "bitecho-sci.js"]
                :let [pat (re-pattern (str "<script[^>]*src=\"\\./" (java.util.regex.Pattern/quote bundle)
                                           "\"[^>]*integrity=\"(sha384-[^\"]+)\""))
                      m (re-find pat s)]
                :when m]
            [bundle (second m)]))))

(defn- parse-statusz-sample
  [base resp]
  (if-not (:ok? resp)
    {:ok? false :relay base :status (:status resp) :error (:error resp)}
    (try
      (let [d (json/read-str (:body resp))
            sf (or (get d "security_flags") {})
            e2 (get d "envelope_v2")
            cs (get d "cell_shadow")
            {:keys [sc4-errors halt-errors]} (soak/extract-sc4-and-halt-counts d)
            heap-bytes (double (or (get-in d ["memory" "heap-used-bytes"])
                                   (get-in d ["memory" "heap_used_bytes"])
                                   0.0))]
        {:ok? true
         :relay base
         :version (get d "version")
         :subnet-id (get sf "subnet_id")
         :finalized-epoch (long (or (get d "finalized_epoch") 0))
         :state-save-p95-ms (double (or (get-in d ["latency" "state_save_latency_ms" "p95"]) 0.0))
         :event-loop-lag-p95-ms (double (or (get-in d ["latency" "event_loop_lag_ms" "p95"]) 0.0))
         :heap-used-mib (/ heap-bytes 1048576.0)
         :sc4-errors sc4-errors
         :halt-errors halt-errors
         :stalled? (boolean (get d "stalled"))
         :require-pqc? (boolean (get sf "require_pqc"))
         :require-pqc-validator-qc? (boolean (get sf "require_pqc_validator_qc"))
         :validator-pqc-qc-ready? (boolean (get sf "validator_pqc_qc_ready"))
         :cell-shadow-mode (when (map? cs) (some-> (get cs "mode") str str/trim str/lower-case))
         :cell-shadow-active? (boolean (and (map? cs)
                                            (not (#{"disabled" "" nil "false"}
                                                  (some-> (get cs "mode") str str/trim str/lower-case)))))
         :cell-shadow-healthy? (when (map? cs)
                                 (boolean (if (contains? cs "healthy")
                                            (get cs "healthy")
                                            (get cs "healthy?"))))
         :cell-shadow-error-count (if (map? cs)
                                    (+ (long (or (get cs "divergence_count") (get cs "divergence-count") 0))
                                       (long (or (get cs "conservation_error_count") (get cs "conservation-error-count") 0))
                                       (long (or (get cs "puzzle_cid_drift_count") (get cs "puzzle-cid-drift-count") 0))
                                       (long (or (get cs "mirror_error_count") (get cs "mirror-error-count") 0)))
                                    0)
         :pre-auth-cookie-enforce? (boolean (or (get sf "pre_auth_cookie_enforce")
                                                (get-in d ["defense" "phase2" "enforce"])))
         :envelope-v2 (let [merged (merge (when (map? sf) sf)
                                          (when (map? e2) e2))
                            shadow-retired? (nil? (ns-resolve 'bitecho.primitive.envelope 'record-shadow-pin-observation))
                            emit-on? (boolean (or (get merged "emit_enabled") (get merged "env2_emit")))]
                        (when (or (map? e2)
                                  (contains? merged "env2_read")
                                  (contains? merged "env2_emit")
                                  (contains? merged "read_enabled")
                                  (contains? merged "emit_enabled"))
                          {:read-enabled? (boolean (or (get merged "read_enabled") (get merged "env2_read")))
                           :emit-enabled? emit-on?
                           :pin-enforce? (boolean (or (get merged "pin_enforce")
                                                      (get merged "env2_pin_enforce")
                                                      (and shadow-retired? emit-on?
                                                           (not (contains? merged "pin_enforce"))
                                                           (not (contains? merged "env2_pin_enforce")))))
                           :pin-persist? (boolean (or (get merged "pin_persist")
                                                      (get merged "env2_pin_persist")
                                                      (and shadow-retired? emit-on?
                                                           (not (contains? merged "pin_persist"))
                                                           (not (contains? merged "env2_pin_persist")))))
                           :tx-v2 (long (or (get merged "env2_tx_count")
                                            (get merged "tx_v2")
                                            (get merged "env2_tx")
                                            0))}))})
      (catch Exception e
        {:ok? false :relay base :error (.getMessage e)}))))

(defn run-live-int-1-fleet-parity
  "LIVE-INT-1: Polls `/statusz` and `/healthz` across `relays` and evaluates parity,
   §7.2 ceilings, PQC enforcement, and overnight hard holds via `li/evaluate-fleet-parity`.
   Wave 15B 2-sample lag gate (`Axiom 2971`): rechecks any relay with first-sample lag
   exceeding `:max-event-loop-lag-p95-ms` after `recheck-delay-ms` via `sg/resolve-two-sample-lag-ms`."
  [{:keys [relays http-get-fn timeout-ms max-epoch-skew recheck-delay-ms sleep-fn
           min-snapshot-quorum snapshot-probe-pubkey
           expect-env2-emit? expect-fleet-env2-pin-persist? expect-fleet-env2-pin-enforce?
           expect-fleet-pre-auth-cookie-enforce? expect-fleet-cell-shadow-read-only?
           expect-fleet-cell-shadow-active-cutover?]
    :or {relays default-relays timeout-ms 10000 max-epoch-skew 2 recheck-delay-ms 2000
         min-snapshot-quorum nil
         snapshot-probe-pubkey "302a300506032b6570032100365bd3dc35b4f609d6ac147c129c5b791798765b181d53341e58d6fcf1c6cd62"
         expect-env2-emit? false expect-fleet-env2-pin-persist? false
         expect-fleet-env2-pin-enforce? false expect-fleet-pre-auth-cookie-enforce? false
         expect-fleet-cell-shadow-read-only? false expect-fleet-cell-shadow-active-cutover? false}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn http-get-string)
        sleep! (or sleep-fn #(Thread/sleep (long %)))
        lag-ceil (:max-event-loop-lag-p95-ms sg/telemetry-ceilings)
        check-snap-q? (and (integer? min-snapshot-quorum) (pos? (long min-snapshot-quorum)))
        samples (mapv (fn [base]
                        (let [sz1 (parse-statusz-sample base (get! (str base "/statusz") timeout-ms))
                              sz (if (and (:ok? sz1)
                                          (> (double (:event-loop-lag-p95-ms sz1)) lag-ceil))
                                   (do
                                     (when (pos? (long recheck-delay-ms))
                                       (sleep! recheck-delay-ms))
                                     (let [sz2 (parse-statusz-sample base (get! (str base "/statusz") timeout-ms))
                                           s2-lag (when (:ok? sz2) (:event-loop-lag-p95-ms sz2))
                                           resolved (sg/resolve-two-sample-lag-ms
                                                     (:event-loop-lag-p95-ms sz1) s2-lag lag-ceil)]
                                       (cond-> (assoc (if (:ok? sz2) sz2 sz1)
                                                      :event-loop-lag-p95-ms (:effective-lag-ms resolved)
                                                      :lag-rechecked? true
                                                      :lag-blip-suppressed? (boolean (:blip-suppressed? resolved)))
                                         (:blip-suppressed? resolved)
                                         (assoc :initial-lag-blip-ms (:initial-blip-ms resolved)))))
                                   sz1)
                              hz (get! (str base "/healthz") timeout-ms)
                              snap-q-cnt (when check-snap-q?
                                           (let [cs (get! (str base "/relay/v1/chain-state?pubkey=" snapshot-probe-pubkey) timeout-ms)]
                                             (if (:ok? cs)
                                               (try
                                                 (let [d (json/read-str (:body cs))
                                                       snaps (get d "snapshots")]
                                                   (if (sequential? snaps)
                                                     (count (distinct (keep #(or (get % "validator-pubkey")
                                                                                 (get % "validator_pubkey"))
                                                                            snaps)))
                                                     0))
                                                 (catch Exception _ 0))
                                               0)))]
                          (cond-> (assoc sz :healthz-ok? (boolean (:ok? hz)))
                            check-snap-q? (assoc :snapshot-quorum-count snap-q-cnt))))
                      relays)
        all-healthz-ok? (every? :healthz-ok? samples)
        ev (li/evaluate-fleet-parity samples {:max-epoch-skew max-epoch-skew
                                              :min-relays (count relays)
                                              :min-snapshot-quorum min-snapshot-quorum
                                              :expect-env2-emit? (boolean expect-env2-emit?)
                                              :expect-fleet-env2-pin-persist? (boolean expect-fleet-env2-pin-persist?)
                                              :expect-fleet-env2-pin-enforce? (boolean expect-fleet-env2-pin-enforce?)
                                              :expect-fleet-pre-auth-cookie-enforce? (boolean expect-fleet-pre-auth-cookie-enforce?)
                                              :expect-fleet-cell-shadow-read-only? (boolean expect-fleet-cell-shadow-read-only?)
                                              :expect-fleet-cell-shadow-active-cutover? (boolean expect-fleet-cell-shadow-active-cutover?)})
        ok? (and (:ok? ev) all-healthz-ok?)
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :summary (format "%d/%d healthy, epochs %d..%d (skew=%d), holds=%d"
                      (:healthy-count ev) (:relay-count ev)
                      (:min-epoch ev) (:max-epoch ev) (:epoch-skew ev)
                      (count (:hard-hold-violations ev)))
     :details (assoc ev :all-healthz-ok? all-healthz-ok? :samples samples)}))

(defn run-live-int-2-artifact-lifecycle
  "LIVE-INT-2: Live `bitecho.org/dev` artifact put (`soak/bip059-live-int-probe.edn`)
   -> `ctl get --sync` byte-exact CID -> `seq+1` update -> `ctl get --sync` freshness."
  [{:keys [light-node-bin state-dir subnet path run-id exec-fn]
    :or {subnet "bitecho.org/dev"
         path "patches/soak-bip059-live-int-probe.edn"}}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        rid (or run-id (str "live-int-" (System/currentTimeMillis)))
        tmp-dir (.toFile (Files/createTempDirectory "hive-live-int-2-" (into-array FileAttribute [])))]
    (try
      (let [f1 (io/file tmp-dir "probe-1.edn")
            o1 (io/file tmp-dir "out-1.edn")
            f2 (io/file tmp-dir "probe-2.edn")
            o2 (io/file tmp-dir "out-2.edn")
            b1 (.getBytes (pr-str {:probe "bip059-live-int-2" :run-id rid :step 1}) StandardCharsets/UTF_8)
            b2 (.getBytes (pr-str {:probe "bip059-live-int-2" :run-id rid :step 2}) StandardCharsets/UTF_8)
            cid1 (sha256-hex b1)
            cid2 (sha256-hex b2)]
        (with-open [os (io/output-stream f1)] (.write os b1))
        (with-open [os (io/output-stream f2)] (.write os b2))
        (let [put1 (run! "ctl" "--state-dir" state-dir "put"
                         "--subnet" subnet "--path" path
                         "--file" (.getAbsolutePath f1))
              get1 (when (= 0 (:exit put1))
                     (run! "ctl" "--state-dir" state-dir "get"
                           "--subnet" subnet "--path" path "--sync" "--out" (.getAbsolutePath o1)))
              got1-ok? (and (= 0 (:exit put1))
                            (= 0 (:exit get1))
                            (.exists o1)
                            (= cid1 (sha256-hex (Files/readAllBytes (.toPath o1)))))
              put2 (when got1-ok?
                     (run! "ctl" "--state-dir" state-dir "put"
                           "--subnet" subnet "--path" path
                           "--file" (.getAbsolutePath f2)))
              get2 (when (= 0 (:exit put2))
                     (run! "ctl" "--state-dir" state-dir "get"
                           "--subnet" subnet "--path" path "--sync" "--out" (.getAbsolutePath o2)))
              got2-ok? (and got1-ok?
                            (= 0 (:exit put2))
                            (= 0 (:exit get2))
                            (.exists o2)
                            (= cid2 (sha256-hex (Files/readAllBytes (.toPath o2)))))
              dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
          {:status (if got2-ok? :pass :fail)
           :duration-ms dur-ms
           :summary (format "step1=%s step2=%s cid2=%s" got1-ok? got2-ok? (subs cid2 0 12))
           :details {:run-id rid :cid1 cid1 :cid2 cid2
                     :step1-ok? got1-ok? :step2-ok? got2-ok?
                     :put1-exit (:exit put1) :get1-exit (:exit get1)
                     :put2-exit (:exit put2) :get2-exit (:exit get2)}}))
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (io/delete-file f true))))))

(defn run-live-int-3-canary-active-sri
  "LIVE-INT-3: Verifies live `active.edn` + `canary.edn` 2-of-3 ML-DSA-65 proofs,
   BIP-017a chunked manifest + first/last chunk HTTP 200 across all endpoints,
   and raw-byte SHA-384 SRI parity across `/app/{chat,bitecho-browser,bitecho-sci}.js`."
  [{:keys [endpoints http-get-fn http-get-bytes-fn http-head-fn timeout-ms]
    :or {endpoints default-fleet-endpoints timeout-ms 10000}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn http-get-string)
        get-bytes! (or http-get-bytes-fn http-get-bytes)
        head! (or http-head-fn http-head-status)
        verify-ptr (fn [url]
                     (let [r (get! url timeout-ms)]
                       (if-not (:ok? r)
                         {:ok? false :url url :status (:status r)}
                         (try
                           (let [m (edn/read-string (:body r))
                                 v (app-release/verify-config-pointer
                                    {:trusted-deploy-authorities #{(:author-pubkey m)}}
                                    m
                                    {:require-pqc-identity? true})
                                 sigs (count (get-in m [:principal-proof :member-proofs]))]
                             {:ok? (and (true? (:ok? v)) (>= sigs 2))
                              :url url
                              :verified v
                              :member-proofs sigs
                              :light-node-cid (:light-node-cid m)
                              :manifest-cid (:light-node-manifest-cid m)})
                           (catch Exception e
                             {:ok? false :url url :error (.getMessage e)})))))
        active-v (verify-ptr "https://bitecho.org/config/devnet/active.edn")
        canary-v (verify-ptr "https://bitecho.org/config/devnet/canary.edn")
        manifest-cid (:manifest-cid active-v)
        manifest-resp (when manifest-cid
                        (get! (str (first endpoints) "/artifact/v1/blob/" manifest-cid) timeout-ms))
        chunk-cids (when (:ok? manifest-resp)
                     (try
                       (let [body (str/trim (str (:body manifest-resp)))]
                         (if (str/starts-with? body "{")
                           (let [jm (json/read-str body)
                                 chs (get jm "chunks")]
                             (vec (keep #(if (map? %) (get % "cid") (when (string? %) %)) chs)))
                           (let [mm (edn/read-string body)]
                             (vec (or (:chunks mm) (:chunk-cids mm) [])))))
                       (catch Exception _ [])))
        sample-chunks (when (seq chunk-cids)
                        (vec (distinct [(first chunk-cids) (last chunk-cids)])))
        chunk-checks (when (seq sample-chunks)
                       (vec (for [ep endpoints
                                  cid sample-chunks
                                  :let [hr (head! (str ep "/artifact/v1/blob/" cid) timeout-ms)]]
                              {:endpoint ep :cid cid :ok? (boolean (:ok? hr)) :status (:status hr)})))
        chunks-ok? (boolean (and (seq chunk-checks) (every? :ok? chunk-checks)))
        sri-eps (mapv (fn [ep]
                        (let [idx (get! (str ep "/app/") timeout-ms)
                              decl (if (:ok? idx) (extract-bundle-sri-map (:body idx)) {})
                              bundles (into {}
                                            (for [b ["chat.js" "bitecho-browser.js" "bitecho-sci.js"]
                                                  :let [br (get-bytes! (str ep "/app/" b) timeout-ms)
                                                        comp-sri (when (and (:ok? br) (:bytes br))
                                                                   (sha384-sri (:bytes br)))]]
                                              [b {:ok? (boolean (:ok? br))
                                                  :status (:status br)
                                                  :bytes-len (when (:bytes br) (alength ^bytes (:bytes br)))
                                                  :declared-sri (get decl b)
                                                  :computed-sri comp-sri}]))]
                          {:endpoint ep
                           :index-ok? (boolean (:ok? idx))
                           :bundles bundles}))
                      endpoints)
        sri-ev (li/evaluate-sri-matrix sri-eps {:required-bundles ["chat.js" "bitecho-browser.js" "bitecho-sci.js"]
                                                :min-endpoints (count endpoints)})
        ok? (and (:ok? active-v) (:ok? canary-v) chunks-ok? (:ok? sri-ev))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :summary (format "active=%s canary=%s chunks=%d/%d sri=%s"
                      (:ok? active-v) (:ok? canary-v)
                      (count (filter :ok? chunk-checks)) (count chunk-checks)
                      (:ok? sri-ev))
     :details {:active active-v
               :canary canary-v
               :chunk-count (count chunk-cids)
               :chunks-ok? chunks-ok?
               :sri sri-ev}}))

(defn- make-bomb-bytes
  []
  (let [xs (into [0xEC 0x10 0x01 0x00] (repeat 32 0xF8))
        ba (byte-array (count xs))]
    (doseq [[i b] (map-indexed vector xs)]
      (aset ba i (unchecked-byte (bit-and (long b) 0xff))))
    ba))

(defn run-live-int-4-envelope-v2-relay
  "LIVE-INT-4: Fires live signed ML-DSA-65 Envelope v2 + 6 adversarial negative probes
   against `relay/relay/v1/send`, verifying fail-closed rejection (< 500) and continuous
   fleet finalization."
  [{:keys [relay http-get-fn http-post-fn timeout-ms require-env2-positive?]
    :or {relay (first default-relays) timeout-ms 10000 require-env2-positive? false}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn http-get-string)
        post! (or http-post-fn http-post-bytes)
        sz-before (parse-statusz-sample relay (get! (str relay "/statusz") timeout-ms))
        ep-before (:finalized-epoch sz-before)
        net-uri env2/default-net-uri
        dsa-prov (pqc/default-mldsa65-provider)
        dsa-kp (pqc/mldsa65-keygen dsa-prov)
        ed-kp (crypto/pure-ed25519-keypair
               (crypto/sha256 (.getBytes (str "live-int4-ed-" (System/currentTimeMillis)) StandardCharsets/UTF_8)))
        p-id (:principal-id (principal/derive-principal-id :mldsa65 (:public-key dsa-kp)))
        ed-pid (:principal-id (principal/derive-principal-id :ed25519 (:public ed-kp)))
        signer-pqc {:principal-id p-id
                    :signer-alg :mldsa65
                    :signer-pk (:public-key dsa-kp)
                    :signer-sk (:private-key dsa-kp)}
        signer-ed {:principal-id ed-pid
                   :signer-alg :ed25519
                   :signer-pk (:public ed-kp)
                   :signer-sk (:private ed-kp)}
        now-ms (System/currentTimeMillis)
        mk-v2 (fn [signer req-id net op payload]
                (let [sres (env2/sign-envelope-v2
                            {:v 2
                             :t :rpc/call
                             :net net
                             :id req-id
                             :to {:kind :validator :id "ns1"}
                             :from (:principal-id signer)
                             :ts-ms now-ms
                             :body {:id req-id
                                    :op op
                                    :payload payload}}
                            signer)]
                  (when-not (:ok? sres)
                    (throw (ex-info "sign-envelope-v2 failed" sres)))
                  (:envelope sres)))
        good-env (mk-v2 signer-pqc (str "live-int4-good-" now-ms) net-uri :chain-state {:subnet "bitecho.org/dev"})
        tampered-env (let [sig (str (get-in good-env [:proof :sig]))
                           flipped (str (if (= \0 (first sig)) \1 \0) (subs sig 1))]
                       (assoc-in good-env [:proof :sig] flipped))
        wrong-net-env (mk-v2 signer-pqc (str "live-int4-net-" now-ms) "bitecho:mainnet/adversarial-wrong-net"
                             :chain-state {:subnet "bitecho.org/dev"})
        polyglot-env (assoc good-env :agent-pubkey (fressian/bytes->hex (:public ed-kp)))
        ed-env (mk-v2 signer-ed (str "live-int4-ed-" now-ms) net-uri :chain-state {:subnet "bitecho.org/dev"})
        sci-env (mk-v2 signer-pqc (str "live-int4-sci-" now-ms) net-uri :sci-eval {:code "(+ 1 1)"})
        send-url (str relay "/relay/v1/send")
        post-env (fn [m]
                   (let [raw (fressian/encode m)]
                     (post! send-url raw "application/octet-stream" timeout-ms)))
        pos-resp (post-env good-env)
        neg-specs [[:tampered-sig (fressian/encode tampered-env)]
                   [:wrong-net (fressian/encode wrong-net-env)]
                   [:polyglot-v2 (fressian/encode polyglot-env)]
                   [:classical-ed25519 (fressian/encode ed-env)]
                   [:sci-eval-http (fressian/encode sci-env)]
                   [:billion-laughs (make-bomb-bytes)]]
        probes (mapv (fn [[id bs]]
                       (let [r (post! send-url bs "application/octet-stream" timeout-ms)
                             parsed (try (when (string? (:body r)) (json/read-str (:body r))) (catch Exception _ nil))
                             accepted? (and (= 200 (:status r))
                                            (true? (get parsed "ok")))]
                         {:id id
                          :http-status (:status r)
                          :rejected? (not accepted?)
                          :error (get parsed "error")}))
                     neg-specs)
        sz-after (parse-statusz-sample relay (get! (str relay "/statusz") timeout-ms))
        ep-after (:finalized-epoch sz-after)
        adv-ev (li/evaluate-adversarial-probes
                {:probes probes
                 :required-probe-ids (mapv first neg-specs)
                 :epoch-before ep-before
                 :epoch-after ep-after})
        env2-live? (or (true? require-env2-positive?)
                       (boolean (get-in sz-before [:envelope-v2 :read-enabled?])))
        pos-parsed (try (when (string? (:body pos-resp)) (json/read-str (:body pos-resp))) (catch Exception _ nil))
        pos-ok? (if env2-live?
                  (and (= 200 (:status pos-resp)) (true? (get pos-parsed "ok")))
                  ;; Pre-Wave-2 relays return clean 4xx without crashing; Wave-2 returns 200 ok=true
                  (and (integer? (:status pos-resp)) (< (long (:status pos-resp)) 500)))
        ok? (and (:ok? adv-ev) pos-ok?)
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :summary (format "env2-live=%s pos-http=%s neg=%d/6 rejected, epoch %s->%s"
                      env2-live? (:status pos-resp)
                      (count (filter :rejected? probes)) ep-before ep-after)
     :details {:relay relay
               :net-uri net-uri
               :env2-live? env2-live?
               :positive {:status (:status pos-resp) :ok? pos-ok? :body pos-parsed}
               :adversarial adv-ev
               :probes probes}}))

(defn run-live-int-5-cli-and-cursor
  "LIVE-INT-5: Strict CLI negative matrix in isolated `:soak-probe` dir + live `ctl status`
   `binary_sha256` match against `canary.edn`/`active.edn` + `ctl wait-event --cursor 0`."
  [{:keys [light-node-bin state-dir expected-binary-sha256 expect-env2-emit?
           expect-env2-pin-persist? expect-env2-pin-enforce? exec-fn]
    :or {expected-binary-sha256 nil expect-env2-emit? false
         expect-env2-pin-persist? false expect-env2-pin-enforce? false}}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        neg-cases [["serve" "--require-pqc=0"]
                   ["serve" "--envelope-v2-emit=yes"]
                   ["serve" "--envelope-v2-emit" "fasle"]
                   ["serve" "--envelope-v2-unpin-epoch" "-5"]
                   ["ctl" "status" "--after-cursor" "0"]
                   ["ctl" "status" "--autonomous=0"]]
        neg-results (mapv (fn [args]
                            (let [r (apply run! args)]
                              {:args args :exit (:exit r) :ok? (= 1 (:exit r))}))
                          neg-cases)
        all-neg-ok? (every? :ok? neg-results)
        st-res (run! "ctl" "--state-dir" state-dir "status")
        st-json (try (when (= 0 (:exit st-res)) (json/read-str (str/trim (str (:out st-res)))))
                     (catch Exception _ nil))
        bin-sha (get st-json "binary_sha256")
        bin-match? (or (nil? expected-binary-sha256)
                       (= (str/lower-case (str expected-binary-sha256))
                          (str/lower-case (str bin-sha))))
        sf (get st-json "security_flags")
        shadow-pins-retired? (nil? (ns-resolve 'bitecho.primitive.envelope 'record-shadow-pin-observation))
        sf-env2-present? (and (map? sf) (or (contains? sf "env2_read") (contains? sf "env2_emit")))
        sf-holds-ok? (if sf-env2-present?
                       (and (true? (get sf "env2_read"))
                            (if (true? expect-env2-emit?)
                              (true? (get sf "env2_emit"))
                              (false? (get sf "env2_emit")))
                            (if (and shadow-pins-retired? (not (contains? sf "env2_pin_enforce")))
                              true
                              (if (true? expect-env2-pin-enforce?)
                                (true? (get sf "env2_pin_enforce"))
                                (false? (get sf "env2_pin_enforce"))))
                            (if (and shadow-pins-retired? (not (contains? sf "env2_pin_persist")))
                              true
                              (if (true? expect-env2-pin-persist?)
                                (true? (get sf "env2_pin_persist"))
                                (false? (get sf "env2_pin_persist")))))
                       true)
        st-ok? (and (= 0 (:exit st-res))
                    (true? (get st-json "ok"))
                    (true? (get st-json "connected"))
                    (= "open" (get st-json "phase"))
                    bin-match?
                    sf-holds-ok?)
        we-res (run! "ctl" "--state-dir" state-dir "wait" "--cursor" "0" "--timeout-ms" "1500")
        we-ok? (= 0 (:exit we-res))
        ok? (and all-neg-ok? st-ok? we-ok?)
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :duration-ms dur-ms
     :summary (format "neg=%d/%d status=%s bin-match=%s env2-holds-ok=%s wait-event=%s"
                      (count (filter :ok? neg-results)) (count neg-results)
                      st-ok? bin-match? sf-holds-ok? we-ok?)
     :details {:neg-results neg-results
               :status-ok? st-ok?
               :binary-sha256 bin-sha
               :expected-binary-sha256 expected-binary-sha256
               :bin-match? bin-match?
               :sf-env2-present? sf-env2-present?
               :sf-holds-ok? sf-holds-ok?
               :wait-event-ok? we-ok?}}))

(defn run-live-int-6-tracker-fold
  "LIVE-INT-6: Fetches all 4 live actor tracker logs (`vector`, `axiom`, `nexus`, `lumen`)
   from `bitecho.org/dev`, runs `bitecho.index.tracker/fold-actor-logs`, and verifies
   consistent folded state with zero fatal diagnostics."
  [{:keys [light-node-bin state-dir actors subnet exec-fn]
    :or {actors default-tracker-actors subnet "bitecho.org/dev"}}]
  (let [t0 (System/nanoTime)
        run! (or exec-fn (fn [& args] (apply sh/sh "node" light-node-bin args)))
        tmp-dir (.toFile (Files/createTempDirectory "hive-live-int-6-" (into-array FileAttribute [])))]
    (try
      (let [fetched (mapv (fn [actor]
                            (let [out-f (io/file tmp-dir (str actor ".edn"))
                                  r (run! "ctl" "--state-dir" state-dir "get"
                                          "--subnet" subnet
                                          "--path" (str "plans/tracker/actors/" actor ".edn")
                                          "--sync"
                                          "--out" (.getAbsolutePath out-f))]
                              (if (and (= 0 (:exit r)) (.exists out-f))
                                (try
                                  (let [parsed (edn/read-string (slurp out-f))]
                                    {:actor actor :ok? (map? parsed) :log parsed :events (count (:events parsed))})
                                  (catch Exception e
                                    {:actor actor :ok? false :error (.getMessage e)}))
                                {:actor actor :ok? false :exit (:exit r)})))
                          actors)
            all-fetched? (every? :ok? fetched)
            folded (when all-fetched?
                     (tracker/fold-actor-logs (mapv :log fetched)))
            items (get-in folded [:snapshot :items])
            diags (:diagnostics folded)
            fatal-diags (vec (filter #(= :error (:severity %)) diags))
            ok? (and all-fetched? (seq items) (empty? fatal-diags))
            dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
        {:status (if ok? :pass :fail)
         :duration-ms dur-ms
         :summary (format "actors=%d/%d items=%d diags=%d fatal=%d"
                          (count (filter :ok? fetched)) (count actors)
                          (count items) (count diags) (count fatal-diags))
         :details {:actors (mapv #(select-keys % [:actor :ok? :events :error]) fetched)
                   :item-count (count items)
                   :diag-count (count diags)
                   :fatal-count (count fatal-diags)}})
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (io/delete-file f true))))))

(defn run-bip059-live-integration!
  "Runs all 6 BIP-059 live-network integration scenarios (`LIVE-INT-1..6`) and returns
   the evaluated verdict map plus rendered Markdown report."
  [{:keys [wave-sha light-node-bin state-dir relays endpoints timeout-ms
           require-env2-positive? expect-env2-emit? expect-env2-pin-persist?
           expect-fleet-env2-pin-persist? expect-env2-pin-enforce?
           expect-fleet-env2-pin-enforce? expect-fleet-pre-auth-cookie-enforce?
           expect-fleet-cell-shadow-read-only? expect-fleet-cell-shadow-active-cutover?
           min-snapshot-quorum
           exec-fn http-get-fn http-get-bytes-fn http-head-fn http-post-fn]
    :or {wave-sha "live"
         relays default-relays
         endpoints default-fleet-endpoints
         timeout-ms 10000
         require-env2-positive? false
         expect-env2-emit? false
         expect-env2-pin-persist? false
         expect-fleet-env2-pin-persist? false
         expect-env2-pin-enforce? false
         expect-fleet-env2-pin-enforce? false
         expect-fleet-pre-auth-cookie-enforce? false
         expect-fleet-cell-shadow-read-only? false
         expect-fleet-cell-shadow-active-cutover? false
         min-snapshot-quorum nil}}]
  (let [bin (or light-node-bin (soak/default-light-node-bin))
        sd (or state-dir (str (System/getProperty "user.home") "/.bitecho/light-node"))
        r1 (run-live-int-1-fleet-parity {:relays relays
                                         :http-get-fn http-get-fn
                                         :timeout-ms timeout-ms
                                         :min-snapshot-quorum min-snapshot-quorum
                                         :expect-env2-emit? expect-env2-emit?
                                         :expect-fleet-env2-pin-persist? expect-fleet-env2-pin-persist?
                                         :expect-fleet-env2-pin-enforce? expect-fleet-env2-pin-enforce?
                                         :expect-fleet-pre-auth-cookie-enforce? expect-fleet-pre-auth-cookie-enforce?
                                         :expect-fleet-cell-shadow-read-only? expect-fleet-cell-shadow-read-only?
                                         :expect-fleet-cell-shadow-active-cutover? expect-fleet-cell-shadow-active-cutover?})
        r2 (run-live-int-2-artifact-lifecycle {:light-node-bin bin :state-dir sd :exec-fn exec-fn})
        r3 (run-live-int-3-canary-active-sri {:endpoints endpoints
                                              :http-get-fn http-get-fn
                                              :http-get-bytes-fn http-get-bytes-fn
                                              :http-head-fn http-head-fn
                                              :timeout-ms timeout-ms})
        expected-sha (or (get-in r3 [:details :canary :light-node-cid])
                         (get-in r3 [:details :active :light-node-cid]))
        r4 (run-live-int-4-envelope-v2-relay {:relay (first relays)
                                              :http-get-fn http-get-fn
                                              :http-post-fn http-post-fn
                                              :timeout-ms timeout-ms
                                              :require-env2-positive? require-env2-positive?})
        r5 (run-live-int-5-cli-and-cursor {:light-node-bin bin
                                           :state-dir sd
                                           :expected-binary-sha256 expected-sha
                                           :expect-env2-emit? expect-env2-emit?
                                           :expect-env2-pin-persist? expect-env2-pin-persist?
                                           :expect-env2-pin-enforce? expect-env2-pin-enforce?
                                           :exec-fn exec-fn})
        r6 (run-live-int-6-tracker-fold {:light-node-bin bin :state-dir sd :exec-fn exec-fn})
        hard-holds (vec (get-in r1 [:details :hard-hold-violations] []))
        verdict (li/evaluate-live-integration-suite
                 {:wave-sha wave-sha
                  :hard-hold-violations hard-holds
                  :scenario-results {:live-int-1-fleet-parity r1
                                     :live-int-2-artifact-lifecycle r2
                                     :live-int-3-canary-active-sri r3
                                     :live-int-4-envelope-v2-relay r4
                                     :live-int-5-cli-and-cursor r5
                                     :live-int-6-tracker-fold r6}})]
    (assoc verdict :markdown-report (li/render-markdown-report verdict))))

(defn -main
  "CLI entrypoint: `clojure -M -m bitecho.hive.scenarios.bip059-live-integration [wave-sha] [report-out-path] [--require-env2-positive] [--expect-env2-emit] [--expect-env2-pin-persist] [--expect-fleet-env2-pin-persist] [--expect-env2-pin-enforce] [--expect-fleet-env2-pin-enforce] [--expect-fleet-pre-auth-cookie-enforce] [--expect-fleet-cell-shadow-read-only] [--expect-fleet-cell-shadow-active-cutover] [--expect-fleet-snapshot-quorum]`"
  [& args]
  (let [pos-args (remove #(str/starts-with? (str %) "--") args)
        wave-sha (or (first pos-args) "live")
        out-path (second pos-args)
        req-env2? (boolean (some #{"--require-env2-positive"} args))
        expect-emit? (boolean (some #{"--expect-env2-emit"} args))
        expect-pin-persist? (boolean (some #{"--expect-env2-pin-persist"} args))
        expect-fleet-pin-persist? (boolean (some #{"--expect-fleet-env2-pin-persist"} args))
        expect-pin-enforce? (boolean (some #{"--expect-env2-pin-enforce"} args))
        expect-fleet-pin-enforce? (boolean (some #{"--expect-fleet-env2-pin-enforce"} args))
        expect-fleet-pre-auth? (boolean (some #{"--expect-fleet-pre-auth-cookie-enforce"} args))
        expect-fleet-cs-ro? (boolean (some #{"--expect-fleet-cell-shadow-read-only"} args))
        expect-fleet-cs-cutover? (boolean (some #{"--expect-fleet-cell-shadow-active-cutover"} args))
        expect-snap-quorum? (boolean (some #{"--expect-fleet-snapshot-quorum"} args))
        res (run-bip059-live-integration! {:wave-sha wave-sha
                                           :require-env2-positive? req-env2?
                                           :expect-env2-emit? expect-emit?
                                           :expect-env2-pin-persist? expect-pin-persist?
                                           :expect-fleet-env2-pin-persist? expect-fleet-pin-persist?
                                           :expect-env2-pin-enforce? expect-pin-enforce?
                                           :expect-fleet-env2-pin-enforce? expect-fleet-pin-enforce?
                                           :expect-fleet-pre-auth-cookie-enforce? expect-fleet-pre-auth?
                                           :expect-fleet-cell-shadow-read-only? expect-fleet-cs-ro?
                                           :expect-fleet-cell-shadow-active-cutover? expect-fleet-cs-cutover?
                                           :min-snapshot-quorum (when expect-snap-quorum? 4)})]
    (when out-path
      (spit out-path (:markdown-report res)))
    (println (:markdown-report res))
    (prn (dissoc res :markdown-report))
    (shutdown-agents)
    (when-not (:ok? res)
      (System/exit 1))))
