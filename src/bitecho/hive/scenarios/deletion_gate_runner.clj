(ns bitecho.hive.scenarios.deletion-gate-runner
  "Boundary scenario runner (`AGENTS.md` Rules 2, 4, 5, 6) for Simon's approved
   Scenario-Based Deletion Gate sequence (`Axiom 3253`: `G-E`, `G-C1`, `G-A`, `G-B1/B2`).

   Provides:
   - `run-s-gc-3-model-based-gauntlet!`: Deterministic multi-hundred-op multi-ledger
     Cell-Shadow stress & fault gauntlet (`escrows`, `bounty-escrows`, `vaults` + equal-balance
     puzzle rotation + bootstrap sunset, `rollup-ledger` voucher channels, mid-run snapshot
     strip/re-hydration, and bit-identical checkpoint digest verification).
   - `run-s-gc-1-live-devnet-shadow-parity!`: Live `ns1..ns3 /statusz` cross-node
     `shadow-read-only` parity & hard-hold guard.
   - `run-s-gb-1-legacy-census!`: Repo/SKILL/Hive static census + live relay keystore-tier check."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.circles.vault :as vault]
            [bitecho.config :as config]
            [bitecho.core.mesh :as core-mesh]
            [bitecho.crypto :as crypto]
            [bitecho.economy.cell-shadow :as cell]
            [bitecho.hive.deletion-gates :as dg]
            [bitecho.state-machine :as sm]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.util Random]))

(def default-relays
  "Default 3-validator devnet relay HTTPS origins."
  ["https://ns1.bitecho.org"
   "https://ns2.bitecho.org"
   "https://ns3.bitecho.org"])

(defn- sha256-hex-of-str
  [s]
  (basalt/bytes->hex (crypto/sha256 (.getBytes (str s) "UTF-8"))))

(defn- step-both
  "Applies pure `f` to legacy state (`st-off`, no `:cell-shadow`) and shadow-mirrored state
   (`st-on`, `:cell-shadow` in `:shadow-read-only`), asserting bit-identical checkpoint digests
   and zero Cell-Shadow divergence after every single transition."
  [st-off st-on f]
  (let [next-off (f st-off)
        next-on-raw (f (dissoc st-on :cell-shadow))
        [sh' fx] (cell/mirror-state-transition st-on (assoc next-on-raw :cell-shadow (:cell-shadow st-on)))
        next-on (assoc next-on-raw :cell-shadow sh')
        d-off (sm/compute-checkpoint-state-digest next-off)
        d-on (sm/compute-checkpoint-state-digest next-on)
        div? (or (not (:healthy? sh'))
                 (pos? (long (or (:divergence-count sh') 0)))
                 (pos? (long (or (:conservation-error-count sh') 0)))
                 (pos? (long (or (:puzzle-cid-drift-count sh') 0)))
                 (pos? (long (or (:mirror-error-count sh') 0))))]
    {:st-off next-off
     :st-on next-on
     :fx fx
     :digest-mismatch? (not= d-off d-on)
     :diverged? div?}))

(defn run-s-gc-3-model-based-gauntlet!
  "Executes `S-GC-3`: deterministic `ops`-step multi-ledger Cell-Shadow stress & fault gauntlet
   exercising `:escrows` (lock/release/refund), `:bounty-escrows` (create/settle), `:vaults`
   (create across `:bootstrap`/`:ecosystem`/`:commercial`, partial spend, equal-balance
   `:puzzle-hash` rotation, `apply-bootstrap-sunset`), `[:rollup-ledger :escrows]`
   (`sm/handle-event` `:lock-rollup-escrow`, partial voucher settlement, `:refund-rollup-escrow`),
   periodic `strip-unserializable-state` + `hydrate-shadow-from-legacy-state` restarts, and
   bit-identical `sm/compute-checkpoint-state-digest` at every step."
  [{:keys [seed ops]
    :or {seed 20261226 ops 500}}]
  (let [t0 (System/nanoTime)
        rng (Random. (long seed))
        principals (mapv (fn [i]
                           (basalt/bytes->hex (:public (crypto/generate-keypair (str "gc1-p-" seed "-" i)))))
                         (range 6))
        init-ledger (into {}
                          (map (fn [pk] [pk {:balance 10000000 :seq 0 :deps []}]))
                          principals)
        start-ep (- 26280 (max 10 (quot (max 20 (long ops)) 6)))
        base0 (-> (sm/init-state [] (first principals) (config/devnet-6-config))
                  (assoc :epoch start-ep
                         :network-uri "devnet.bitecho.org"
                         :network-genesis-cid (sha256-hex-of-str "devnet-genesis-gc1")
                         :ledger init-ledger))
        [sh0 init-fx] (cell/hydrate-shadow-from-legacy-state
                       base0 {:mode :shadow-read-only
                              :network-uri "devnet.bitecho.org"
                              :network-genesis-cid (:network-genesis-cid base0)})
        init-state {:st-off base0
                    :st-on (assoc base0 :cell-shadow sh0)
                    :live-escrows []
                    :live-bounties []
                    :live-vaults []
                    :live-vcs []
                    :divergences (if (seq init-fx) 1 0)
                    :digest-mismatches 0
                    :rehydrations 0
                    :sunset-triggered? false}
        final-acc
        (reduce
         (fn [acc step-idx]
           (let [ep (+ start-ep (quot step-idx 3))
                 pick (.nextInt rng 10)
                 p1 (nth principals (.nextInt rng (count principals)))
                 p2 (nth principals (mod (inc (.nextInt rng (count principals))) (count principals)))
                 amt (+ 100 (.nextInt rng 5000))
                 puz1 (sha256-hex-of-str (str "puz-a-" step-idx))
                 puz2 (sha256-hex-of-str (str "puz-b-" step-idx))
                 ;; Periodic snapshot strip & re-hydration (every 40 ops) simulating ns3 restart
                 acc1 (if (and (pos? step-idx) (zero? (mod step-idx 40)))
                        (let [stripped (core-mesh/strip-unserializable-state (:st-on acc))
                              _ (assert (not (contains? stripped :cell-shadow)) ":cell-shadow leaked into stripped snapshot!")
                              [reh-sh reh-fx] (cell/hydrate-shadow-from-legacy-state
                                               stripped {:mode :shadow-read-only
                                                         :network-uri "devnet.bitecho.org"
                                                         :network-genesis-cid (:network-genesis-cid stripped)})]
                          (-> acc
                              (assoc :st-on (assoc stripped :cell-shadow reh-sh))
                              (update :rehydrations inc)
                              (update :divergences + (if (or (seq reh-fx) (not (:healthy? reh-sh))) 1 0))))
                        acc)
                 ;; Trigger bootstrap sunset once we cross epoch 26,280
                 acc2 (if (and (not (:sunset-triggered? acc1)) (>= ep 26280))
                        (let [r (step-both (:st-off acc1) (:st-on acc1)
                                           (fn [s]
                                             (:state (vault/apply-bootstrap-sunset (assoc s :epoch ep) ep))))]
                          (-> acc1
                              (assoc :st-off (:st-off r)
                                     :st-on (:st-on r)
                                     :sunset-triggered? true)
                              (update :divergences + (if (:diverged? r) 1 0))
                              (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))
                        acc1)]
             (case pick
               ;; 0,1: Lock commercial escrow
               (0 1)
               (let [eid (str "esc-" step-idx)
                     r (step-both (:st-off acc2) (:st-on acc2)
                                  (fn [s]
                                    (-> s
                                        (assoc :epoch ep)
                                        (update-in [:ledger p1 :balance] - amt)
                                        (assoc-in [:escrows eid] {:escrow-id eid
                                                                  :payer p1
                                                                  :receiver p2
                                                                  :amount amt
                                                                  :puzzle-hash puz1
                                                                  :created-epoch ep
                                                                  :expires-epoch (+ ep 100)
                                                                  :status :locked}))))]
                 (-> acc2
                     (assoc :st-off (:st-off r) :st-on (:st-on r))
                     (update :live-escrows conj eid)
                     (update :divergences + (if (:diverged? r) 1 0))
                     (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))

               ;; 2: Release or refund commercial escrow
               2
               (if-let [eid (first (:live-escrows acc2))]
                 (let [refund? (.nextBoolean rng)
                       r (step-both (:st-off acc2) (:st-on acc2)
                                    (fn [s]
                                      (let [e (get-in s [:escrows eid])
                                            ea (long (:amount e))
                                            take-a (if refund? 0 (quot (* ea 50) 10000))
                                            recip (if refund? (:payer e) (:receiver e))]
                                        (-> s
                                            (assoc :epoch ep)
                                            (update-in [:ledger recip :balance] + (- ea take-a))
                                            (update :total-burned (fnil + 0) take-a)
                                            (assoc-in [:escrows eid :status] (if refund? :refunded :released))))))]
                   (-> acc2
                       (assoc :st-off (:st-off r) :st-on (:st-on r))
                       (update :live-escrows #(vec (rest %)))
                       (update :divergences + (if (:diverged? r) 1 0))
                       (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))
                 acc2)

               ;; 3: Create bounty escrow (:maintainer-pubkey)
               3
               (let [bid (str "bnt-" step-idx)
                     r (step-both (:st-off acc2) (:st-on acc2)
                                  (fn [s]
                                    (-> s
                                        (assoc :epoch ep)
                                        (update-in [:ledger p1 :balance] - amt)
                                        (assoc-in [:bounty-escrows bid] {:bounty-id bid
                                                                         :maintainer-pubkey p1
                                                                         :gross-amount amt
                                                                         :created-epoch ep
                                                                         :status :locked}))))]
                 (-> acc2
                     (assoc :st-off (:st-off r) :st-on (:st-on r))
                     (update :live-bounties conj bid)
                     (update :divergences + (if (:diverged? r) 1 0))
                     (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))

               ;; 4: Settle bounty escrow
               4
               (if-let [bid (first (:live-bounties acc2))]
                 (let [r (step-both (:st-off acc2) (:st-on acc2)
                                    (fn [s]
                                      (let [b (get-in s [:bounty-escrows bid])
                                            ga (long (:gross-amount b))
                                            tk (quot (* ga 50) 10000)]
                                        (-> s
                                            (assoc :epoch ep)
                                            (update-in [:ledger p2 :balance] + (- ga tk))
                                            (update :total-burned (fnil + 0) tk)
                                            (assoc-in [:bounty-escrows bid :status] :settled)))))]
                   (-> acc2
                       (assoc :st-off (:st-off r) :st-on (:st-on r))
                       (update :live-bounties #(vec (rest %)))
                       (update :divergences + (if (:diverged? r) 1 0))
                       (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))
                 acc2)

               ;; 5: Create vault (:bootstrap before sunset, :ecosystem/:commercial after)
               5
               (let [vid (str "vlt-" step-idx)
                     cb (if (< ep 26280)
                          (nth [:bootstrap :ecosystem :commercial] (.nextInt rng 3))
                          (nth [:ecosystem :commercial] (.nextInt rng 2)))
                     vamt (* 4 amt)
                     r (step-both (:st-off acc2) (:st-on acc2)
                                  (fn [s]
                                    (-> s
                                        (assoc :epoch ep)
                                        (update-in [:ledger p1 :balance] - vamt)
                                        (assoc-in [:vaults vid] {:vault-id vid
                                                                 :entity-uri (str "bitecho.org/c-" step-idx)
                                                                 :owner-principal-id (str "echp1-" (subs p1 0 16))
                                                                 :payer p1
                                                                 :custody-bucket cb
                                                                 :puzzle-hash puz1
                                                                 :balance vamt
                                                                 :vault-seq 1
                                                                 :created-epoch ep
                                                                 :status :active}))))]
                 (-> acc2
                     (assoc :st-off (:st-off r) :st-on (:st-on r))
                     (update :live-vaults conj vid)
                     (update :divergences + (if (:diverged? r) 1 0))
                     (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))

               ;; 6: Vault equal-balance puzzle-hash rotation OR partial spend
               6
               (if-let [vid (first (:live-vaults acc2))]
                 (let [v-cur (get-in (:st-off acc2) [:vaults vid])
                       cur-bal (long (or (:balance v-cur) 0))]
                   (if (<= cur-bal 0)
                     (update acc2 :live-vaults #(vec (rest %)))
                     (let [rotate-only? (.nextBoolean rng)
                           spend-a (if rotate-only? 0 (min cur-bal (max 1 (quot cur-bal 3))))
                           rem-bal (- cur-bal spend-a)
                           r (step-both (:st-off acc2) (:st-on acc2)
                                        (fn [s]
                                          (-> s
                                              (assoc :epoch ep)
                                              (update-in [:ledger p2 :balance] + spend-a)
                                              (update-in [:vaults vid]
                                                         (fn [v]
                                                           (assoc v
                                                                  :balance rem-bal
                                                                  :puzzle-hash puz2
                                                                  :vault-seq (inc (long (:vault-seq v)))
                                                                  :status (if (zero? rem-bal) :closed :active)))))))]
                       (-> acc2
                           (assoc :st-off (:st-off r) :st-on (:st-on r))
                           (cond-> (zero? rem-bal) (update :live-vaults #(vec (rest %))))
                           (update :divergences + (if (:diverged? r) 1 0))
                           (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))))
                 acc2)

               ;; 7: Lock rollup voucher-channel escrow via real sm/handle-event!
               7
               (let [did (str "vc-dac-" step-idx)
                     ev {:type :lock-rollup-escrow
                         :dac-id did
                         :payer p1
                         :operator p2
                         :subnet-id "devnet.bitecho.org"
                         :genesis-cid (:network-genesis-cid base0)
                         :asset-id :ECHO
                         :cap (* 2 amt)
                         :expiry-epoch (+ ep 20)}
                     r-off (:state (sm/handle-event (assoc (:st-off acc2) :epoch ep) ev))
                     r-on (:state (sm/handle-event (assoc (:st-on acc2) :epoch ep) ev))
                     sh' (:cell-shadow r-on)
                     div? (or (not (:healthy? sh')) (pos? (long (or (:divergence-count sh') 0))))
                     dig-mis? (not= (sm/compute-checkpoint-state-digest r-off)
                                    (sm/compute-checkpoint-state-digest r-on))]
                 (-> acc2
                     (assoc :st-off r-off :st-on r-on)
                     (update :live-vcs conj did)
                     (update :divergences + (if div? 1 0))
                     (update :digest-mismatches + (if dig-mis? 1 0))))

               ;; 8, 9: Partial voucher settlement (25/0 burn floor) or close on rollup escrow
               (8 9)
               (if-let [did (first (:live-vcs acc2))]
                 (let [vc (get-in (:st-off acc2) [:rollup-ledger :escrows did])
                       rem (if vc (- (long (:cap vc)) (long (:spent vc))) 0)]
                   (if (<= rem 0)
                     (update acc2 :live-vcs #(vec (rest %)))
                     (let [delta (min rem (max 4 (quot rem 2)))
                           burn (quot (+ delta 3) 4)
                           r (step-both (:st-off acc2) (:st-on acc2)
                                        (fn [s]
                                          (-> s
                                              (assoc :epoch ep)
                                              (update-in [:rollup-ledger :escrows did :spent] + delta)
                                              (update-in [:ledger p2 :balance] + (- delta burn))
                                              (update :total-burned (fnil + 0) burn))))]
                       (-> acc2
                           (assoc :st-off (:st-off r) :st-on (:st-on r))
                           (cond-> (= delta rem) (update :live-vcs #(vec (rest %))))
                           (update :divergences + (if (:diverged? r) 1 0))
                           (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))))
                 acc2))))
         init-state
         (range ops))
        final-sh (:cell-shadow (:st-on final-acc))
        [verified-sh parity-fx] (cell/verify-shadow-parity final-sh (:st-on final-acc))
        total-div (+ (:divergences final-acc) (if (seq parity-fx) 1 0))
        ok? (and (zero? total-div)
                 (zero? (:digest-mismatches final-acc))
                 (true? (:healthy? verified-sh))
                 (true? (:sunset-triggered? final-acc))
                 (pos? (:rehydrations final-acc)))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :summary {:ops-executed ops
               :divergences total-div
               :digest-mismatches (:digest-mismatches final-acc)
               :rehydrations (:rehydrations final-acc)
               :sunset-triggered? (:sunset-triggered? final-acc)
               :final-active-cells (count (:cells verified-sh))
               :final-settled-cells (count (:settled-cells verified-sh))
               :final-nullifiers (count (:nullifiers verified-sh))}}))

(defn- fetch-url-str
  [url timeout-ms]
  (try
    (let [client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofMillis (long timeout-ms)))
                     (.build))
          req (-> (HttpRequest/newBuilder (URI/create url))
                  (.timeout (Duration/ofMillis (long timeout-ms)))
                  (.GET)
                  (.build))
          resp (.send client req (HttpResponse$BodyHandlers/ofString))]
      {:ok? (= 200 (.statusCode resp))
       :status (.statusCode resp)
       :body (.body resp)})
    (catch Exception e
      {:ok? false :status 0 :error (.getMessage e)})))

(defn run-s-gc-1-live-devnet-shadow-parity!
  "Polls live `ns1..ns3 /statusz` concurrently and evaluates `dg/evaluate-cell-shadow-fleet-snapshot`.
   Re-samples once if a transient follower catchup boundary exceeds `max-skew` (Rule 5 counted)."
  [{:keys [relays http-get-fn timeout-ms max-skew]
    :or {relays default-relays timeout-ms 10000 max-skew 2}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn fetch-url-str)
        sample-once! (fn []
                       (vec (pmap (fn [base]
                                    (let [r (get! (str base "/statusz") timeout-ms)]
                                      (if-not (:ok? r)
                                        {:relay base :ok? false :status (:status r) :error (:error r)}
                                        (let [d (json/read-str (:body r))]
                                          {:relay base
                                           :ok? true
                                           :finalized-epoch (long (or (get d "finalized_epoch") 0))
                                           :keystore-tier (get-in d ["security_flags" "keystore_tier"])
                                           :cell-shadow (get d "cell_shadow")}))))
                                  relays)))
        ev0 (dg/evaluate-cell-shadow-fleet-snapshot (sample-once!) {:max-skew max-skew})
        [ev resampled?] (if (and (not (:ok? ev0))
                                 (= [:cell-shadow-epoch-skew-exceeded] (:issues ev0)))
                          [(dg/evaluate-cell-shadow-fleet-snapshot (sample-once!) {:max-skew max-skew}) true]
                          [ev0 false])
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :skew-resample-count (if resampled? 1 0)
     :evaluation ev}))

(defn run-s-gb-1-legacy-census!
  "Scans `hive/src` and `bitecho/skill` for zero top-level legacy CLI invocations
   (`\"identity\"` as argv[0] or `\"ctl\" \"wait-event\"`) and checks relay `keystore_tier`."
  [{:keys [hive-src-dir bitecho-skill-dir relays http-get-fn timeout-ms]
    :or {hive-src-dir "/home/simonpure/src/alpeware/hive/src"
         bitecho-skill-dir "/home/simonpure/src/alpeware/bitecho/skill"
         relays default-relays
         timeout-ms 10000}}]
  (let [t0 (System/nanoTime)
        scan-files (fn [dir]
                     (let [d (io/file dir)]
                       (if (.exists d)
                         (filter #(.isFile ^java.io.File %) (file-seq d))
                         [])))
        hive-offenders
        (vec (keep (fn [^java.io.File f]
                     (let [s (slurp f)]
                       (when (or (re-find #"\(run!\s+\"identity\"" s)
                                 (re-find #"\(run!\s+\"ctl\"\s+\"wait-event\"" s))
                         (.getPath f))))
                   (scan-files hive-src-dir)))
        skill-offenders
        (vec (keep (fn [^java.io.File f]
                     (let [s (slurp f)]
                       (when (or (str/includes? s "legacy.html")
                                 (str/includes? s "legacy.js"))
                         (.getPath f))))
                   (scan-files bitecho-skill-dir)))
        get! (or http-get-fn fetch-url-str)
        ks-tiers (mapv (fn [base]
                         (let [r (get! (str base "/statusz") timeout-ms)
                               d (when (:ok? r) (try (json/read-str (:body r)) (catch Exception _ nil)))]
                           {:relay base
                            :ok? (:ok? r)
                            :keystore-tier (get-in d ["security_flags" "keystore_tier"])}))
                       relays)
        all-enc-ks? (every? #(= "encrypted-keystore-0600" (:keystore-tier %)) ks-tiers)
        ok? (and (empty? hive-offenders)
                 (empty? skill-offenders)
                 all-enc-ks?)
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :hive-legacy-cli-offenders hive-offenders
     :skill-legacy-asset-offenders skill-offenders
     :relay-keystore-tiers ks-tiers}))

(defn run-s-gc-3-vopr-multi-seed!
  "Executes `S-GC-3` VOPR/Jepsen multi-seed parallel gauntlet across `seeds` independent PRNG
   universes (default `1,000` seeds x `120` ops = `120,000` multi-ledger Cell-Shadow + vault
   puzzle rotation + bootstrap sunset + snapshot strip/re-hydration + checkpoint digest transitions).
   Asserts `0` divergences and `0` checkpoint digest mismatches across every single seed."
  [{:keys [base-seed seeds ops-per-seed]
    :or {base-seed 20261226 seeds 1000 ops-per-seed 120}}]
  (let [t0 (System/nanoTime)
        n-seeds (max 1 (long seeds))
        n-ops (max 20 (long ops-per-seed))
        results (vec (pmap (fn [idx]
                             (let [sd (+ (long base-seed) (* 7919 (long idx)))
                                   r (run-s-gc-3-model-based-gauntlet! {:seed sd :ops n-ops})]
                               {:seed sd
                                :status (:status r)
                                :summary (:summary r)}))
                           (range n-seeds)))
        tot-div (reduce + 0 (map #(long (get-in % [:summary :divergences] 0)) results))
        tot-dig (reduce + 0 (map #(long (get-in % [:summary :digest-mismatches] 0)) results))
        tot-reh (reduce + 0 (map #(long (get-in % [:summary :rehydrations] 0)) results))
        sun-cnt (count (filter #(true? (get-in % [:summary :sunset-triggered?])) results))
        failed-seeds (vec (keep #(when (not= :pass (:status %)) (:seed %)) results))
        ok? (and (empty? failed-seeds) (zero? tot-div) (zero? tot-dig) (= n-seeds sun-cnt))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :summary {:seeds-executed n-seeds
               :ops-per-seed n-ops
               :total-ops (* n-seeds n-ops)
               :total-divergences tot-div
               :total-digest-mismatches tot-dig
               :total-rehydrations tot-reh
               :sunsets-verified sun-cnt
               :failed-seeds failed-seeds}}))

(defn -main
  "CLI entrypoint: `clojure -M -m bitecho.hive.scenarios.deletion-gate-runner [all|g-c1|vopr-1000|census]`"
  [& args]
  (let [cmd (or (first args) "g-c1")
        res (case cmd
              "census" (run-s-gb-1-legacy-census! {})
              "g-c1" {:s-gc-1 (run-s-gc-1-live-devnet-shadow-parity! {})
                      :s-gc-3 (run-s-gc-3-model-based-gauntlet! {:seed 20261226 :ops 500})}
              "vopr-1000" (run-s-gc-3-vopr-multi-seed! {:base-seed 20261226 :seeds 1000 :ops-per-seed 120})
              "all" {:s-gb-1 (run-s-gb-1-legacy-census! {})
                     :s-gc-1 (run-s-gc-1-live-devnet-shadow-parity! {})
                     :s-gc-3 (run-s-gc-3-model-based-gauntlet! {:seed 20261226 :ops 500})}
              {:error :unknown-command :cmd cmd})]
    (prn res)
    (shutdown-agents)
    (when (or (:error res)
              (= :fail (:status res))
              (some #(= :fail (:status (val %))) (when (map? res) res)))
      (System/exit 1))))
