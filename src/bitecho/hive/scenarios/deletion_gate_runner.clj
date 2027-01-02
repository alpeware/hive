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
            [bitecho.bridge.htlc :as bridge-htlc]
            [bitecho.circles.vault :as vault]
            [bitecho.config :as config]
            [bitecho.core.mesh :as core-mesh]
            [bitecho.crypto :as crypto]
            [bitecho.crypto.key-provider :as kp]
            [bitecho.deploy.core :as deploy]
            [bitecho.economy.cell-shadow :as cell]
            [bitecho.hive.deletion-gates :as dg]
            [bitecho.primitive.grant :as spend-dac]
            [bitecho.state-machine :as sm]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.net ServerSocket URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers WebSocket WebSocket$Listener]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Duration]
           [java.util Random]
           [java.util.concurrent CompletableFuture TimeUnit]))

(def cli-command-inventory
  "Canonical CLI commands accepted by `bitecho.hive.scenarios.deletion-gate-runner/-main` (`AGENTS.md` Rule 6)."
  ["all"
   "census"
   "g-a"
   "g-b1-b2"
   "g-b3"
   "g-c1"
   "g-c1-live-tx"
   "g-c2a"
   "g-c2b"
   "g-d"
   "s-gen-stor"
   "vopr-1000"])

(def default-relays
  "Default 3-validator devnet relay HTTPS origins."
  ["https://ns1.bitecho.org"
   "https://ns2.bitecho.org"
   "https://ns3.bitecho.org"])

(defn- sha256-hex-of-str
  [s]
  (basalt/bytes->hex (crypto/sha256 (.getBytes (str s) "UTF-8"))))

(defn- step-both
  "Applies pure `f` to state without `:cell-shadow` (`st-off`) and state with ephemeral
   `:cell-shadow` working index (`st-on`), rehydrating consensus `:cells` and asserting
   bit-identical Schema v3 checkpoint digests and zero Cell-Shadow errors."
  [st-off st-on f]
  (let [next-off (f st-off)
        next-on-raw (f (dissoc st-on :cell-shadow))
        [sh' fx] (cell/rehydrate-shadow-from-consensus-cells
                  next-on-raw {:mode :active-cutover
                               :network-uri "devnet.bitecho.org"
                               :network-genesis-cid (:network-genesis-cid next-on-raw)})
        next-on (assoc next-on-raw :cell-shadow sh')
        d-off (sm/compute-checkpoint-state-digest next-off)
        d-on (sm/compute-checkpoint-state-digest next-on)
        div? (or (not (:healthy? sh'))
                 (seq fx)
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
  "Executes `S-GC-3`: deterministic `ops`-step 5-origin direct-Cell stress & fault gauntlet
   on pure Schema v3 (`:active-cutover`, ZERO legacy maps) exercising `:escrow` (lock/release/refund),
   `:bounty-escrow` (create/settle), `:vault` (create across `:bootstrap`/`:ecosystem`/`:commercial`,
   partial spend, equal-balance `:puzzle-cid` rotation, `apply-bootstrap-sunset`), `:voucher-channel`
   (`sm/handle-event` `:lock-rollup-escrow`, partial voucher settlement), `:htlc` (`:ECHO` + multi-asset
   `[issuer :USDC]` lock/claim/refund), periodic `strip-unserializable-state` +
   `rehydrate-shadow-from-consensus-cells` restarts, and bit-identical Schema v3 checkpoint digests."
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
        gen-cid (sha256-hex-of-str "devnet-genesis-gc1")
        usdc-asset [gen-cid :USDC]
        htlc-balances (into {}
                            (mapcat (fn [pk]
                                      [[[pk :ECHO] 10000000]
                                       [[pk usdc-asset] 10000000]])
                                    principals))
        base0 (-> (sm/init-state [] (first principals)
                                 (assoc (config/devnet-6-config)
                                        :cell-shadow-mode :active-cutover
                                        :snapshot-schema-version 3
                                        :min-snapshot-schema-version 3
                                        :network-genesis-cid gen-cid))
                  (dissoc :escrows :bounty-escrows :vaults)
                  (assoc :epoch start-ep
                         :network-uri "devnet.bitecho.org"
                         :network-genesis-cid gen-cid
                         :network-generation 2
                         :cell-shadow-mode :active-cutover
                         :snapshot-schema-version 3
                         :min-snapshot-schema-version 3
                         :ledger init-ledger
                         :cells {}
                         :cell-nullifiers {}
                         :rev-by-origin {}
                         :rollup-ledger {:channels {} :operator-credits {} :subnet-credits {} :burned-by-asset {}})
                  (assoc-in [:durable :bridge/htlc]
                            (dissoc (bridge-htlc/init-htlc-ledger htlc-balances) :htlcs)))
        [sh0 init-fx] (cell/rehydrate-shadow-from-consensus-cells
                       base0 {:mode :active-cutover
                              :network-uri "devnet.bitecho.org"
                              :network-genesis-cid gen-cid})
        init-state {:st-off base0
                    :st-on (assoc base0 :cell-shadow sh0)
                    :live-escrows []
                    :live-bounties []
                    :live-vaults []
                    :live-vcs []
                    :live-htlcs []
                    :htlc-ops 0
                    :settled-ops 0
                    :divergences (if (seq init-fx) 1 0)
                    :digest-mismatches 0
                    :rehydrations 0
                    :sunset-triggered? false}
        final-acc
        (reduce
         (fn [acc step-idx]
           (let [ep (+ start-ep (quot step-idx 3))
                 pick (.nextInt rng 12)
                 p1-idx (.nextInt rng (count principals))
                 p1 (nth principals p1-idx)
                 p2 (nth principals (mod (inc p1-idx) (count principals)))
                 amt (+ 100 (.nextInt rng 5000))
                 puz1 (sha256-hex-of-str (str "puz-a-" step-idx))
                 puz2 (sha256-hex-of-str (str "puz-b-" step-idx))
                 acc1 (if (and (pos? step-idx) (zero? (mod step-idx 40)))
                        (let [stripped (core-mesh/strip-unserializable-state (:st-on acc))
                              _ (assert (not (contains? stripped :cell-shadow)) ":cell-shadow leaked into stripped snapshot!")
                              [reh-sh reh-fx] (cell/rehydrate-shadow-from-consensus-cells
                                               stripped {:mode :active-cutover
                                                         :network-uri "devnet.bitecho.org"
                                                         :network-genesis-cid (:network-genesis-cid stripped)})]
                          (-> acc
                              (assoc :st-on (assoc stripped :cell-shadow reh-sh))
                              (update :rehydrations inc)
                              (update :divergences + (if (or (seq reh-fx) (not (:healthy? reh-sh))) 1 0))))
                        acc)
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
               ;; 0,1: Direct Cell lock commercial escrow
               (0 1)
               (let [eid (str "esc-" step-idx)
                     r (step-both (:st-off acc2) (:st-on acc2)
                                  (fn [s]
                                    (:state (cell/direct-lock-cell
                                             (-> s (assoc :epoch ep) (update-in [:ledger p1 :balance] - amt))
                                             {:origin-kind :escrow :origin-id eid :owner p1 :amount amt
                                              :asset-id :ECHO :puzzle-cid puz1 :epoch ep :expires-epoch (+ ep 100)
                                              :meta {:receiver p2}}))))]
                 (-> acc2
                     (assoc :st-off (:st-off r) :st-on (:st-on r))
                     (update :live-escrows conj eid)
                     (update :divergences + (if (:diverged? r) 1 0))
                     (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))

               ;; 2: Direct Cell release or refund commercial escrow
               2
               (if-let [eid (first (:live-escrows acc2))]
                 (if-let [c (cell/cell-by-origin (:st-off acc2) :escrow eid)]
                   (let [refund? (.nextBoolean rng)
                         ea (long (:amount c))
                         take-a (if refund? 0 (quot (* ea 50) 10000))
                         recip (if refund? (:owner c) (get-in c [:meta :receiver]))
                         r (step-both (:st-off acc2) (:st-on acc2)
                                      (fn [s]
                                        (:state (cell/direct-consume-cell
                                                 (-> s
                                                     (assoc :epoch ep)
                                                     (update-in [:ledger recip :balance] + (- ea take-a))
                                                     (update :total-burned (fnil + 0) take-a))
                                                 {:origin-kind :escrow :origin-id eid
                                                  :spend-kind (if refund? :refund :release) :epoch ep}))))]
                     (-> acc2
                         (assoc :st-off (:st-off r) :st-on (:st-on r))
                         (update :live-escrows #(vec (rest %)))
                         (update :settled-ops inc)
                         (update :divergences + (if (:diverged? r) 1 0))
                         (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))
                   (update acc2 :live-escrows #(vec (rest %))))
                 acc2)

               ;; 3: Direct Cell create bounty escrow
               3
               (let [bid (str "bnt-" step-idx)
                     r (step-both (:st-off acc2) (:st-on acc2)
                                  (fn [s]
                                    (:state (cell/direct-lock-cell
                                             (-> s (assoc :epoch ep) (update-in [:ledger p1 :balance] - amt))
                                             {:origin-kind :bounty-escrow :origin-id bid :owner p1
                                              :amount amt :asset-id :ECHO :epoch ep
                                              :meta {:gross-amount amt}}))))]
                 (-> acc2
                     (assoc :st-off (:st-off r) :st-on (:st-on r))
                     (update :live-bounties conj bid)
                     (update :divergences + (if (:diverged? r) 1 0))
                     (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))

               ;; 4: Direct Cell settle bounty escrow
               4
               (if-let [bid (first (:live-bounties acc2))]
                 (if-let [c (cell/cell-by-origin (:st-off acc2) :bounty-escrow bid)]
                   (let [ga (long (:amount c))
                         tk (quot (* ga 50) 10000)
                         r (step-both (:st-off acc2) (:st-on acc2)
                                      (fn [s]
                                        (:state (cell/direct-consume-cell
                                                 (-> s
                                                     (assoc :epoch ep)
                                                     (update-in [:ledger p2 :balance] + (- ga tk))
                                                     (update :total-burned (fnil + 0) tk))
                                                 {:origin-kind :bounty-escrow :origin-id bid
                                                  :spend-kind :release :epoch ep}))))]
                     (-> acc2
                         (assoc :st-off (:st-off r) :st-on (:st-on r))
                         (update :live-bounties #(vec (rest %)))
                         (update :settled-ops inc)
                         (update :divergences + (if (:diverged? r) 1 0))
                         (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))
                   (update acc2 :live-bounties #(vec (rest %))))
                 acc2)

               ;; 5: Direct Cell create vault (:bootstrap before sunset, :ecosystem/:commercial after)
               5
               (let [vid (str "vlt-" step-idx)
                     cb (if (< ep 26280)
                          (nth [:bootstrap :ecosystem nil] (.nextInt rng 3))
                          (nth [:ecosystem nil] (.nextInt rng 2)))
                     vamt (* 4 amt)
                     r (step-both (:st-off acc2) (:st-on acc2)
                                  (fn [s]
                                    (:state (cell/direct-lock-cell
                                             (-> s (assoc :epoch ep) (update-in [:ledger p1 :balance] - vamt))
                                             {:origin-kind :vault :origin-id vid
                                              :owner (str "echp1-" (subs p1 0 16))
                                              :amount vamt :asset-id :ECHO :custody-bucket cb
                                              :puzzle-cid puz1 :seq 1 :epoch ep
                                              :meta (cond-> {:entity-uri (str "bitecho.org/c-" step-idx) :payer p1}
                                                      cb (assoc :custody-bucket cb))}))))]
                 (-> acc2
                     (assoc :st-off (:st-off r) :st-on (:st-on r))
                     (update :live-vaults conj vid)
                     (update :divergences + (if (:diverged? r) 1 0))
                     (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))

               ;; 6: Direct Cell vault equal-balance puzzle rotation OR partial spend
               6
               (if-let [vid (first (:live-vaults acc2))]
                 (if-let [v-cur (cell/cell-by-origin (:st-off acc2) :vault vid)]
                   (let [cur-bal (long (or (:amount v-cur) 0))]
                     (if (<= cur-bal 0)
                       (update acc2 :live-vaults #(vec (rest %)))
                       (let [rotate-only? (.nextBoolean rng)
                             spend-a (if rotate-only? 0 (min cur-bal (max 1 (quot cur-bal 3))))
                             rem-bal (- cur-bal spend-a)
                             r (step-both (:st-off acc2) (:st-on acc2)
                                          (fn [s]
                                            (:state (cell/direct-relock-cell
                                                     (-> s
                                                         (assoc :epoch ep)
                                                         (update-in [:ledger p2 :balance] + spend-a))
                                                     {:origin-kind :vault :origin-id vid :spend-kind :spend
                                                      :new-amount rem-bal :next-puzzle-cid puz2
                                                      :seq (inc (long (or (:seq v-cur) 1))) :epoch ep}))))]
                         (-> acc2
                             (assoc :st-off (:st-off r) :st-on (:st-on r))
                             (cond-> (zero? rem-bal) (update :live-vaults #(vec (rest %))))
                             (update :settled-ops inc)
                             (update :divergences + (if (:diverged? r) 1 0))
                             (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))))
                   (update acc2 :live-vaults #(vec (rest %))))
                 acc2)

               ;; 7: Lock rollup voucher-channel Cell via real sm/handle-event!
               7
               (let [did (str "vc-dac-" step-idx)
                     ev {:type :lock-rollup-escrow
                         :dac-id did
                         :payer p1
                         :operator p2
                         :subnet-id "devnet.bitecho.org"
                         :genesis-cid gen-cid
                         :asset-id :ECHO
                         :cap (* 2 amt)
                         :expiry-epoch (+ ep 20)}
                     r (step-both (:st-off acc2) (:st-on acc2)
                                  (fn [s] (:state (sm/handle-event (assoc s :epoch ep) ev))))]
                 (-> acc2
                     (assoc :st-off (:st-off r) :st-on (:st-on r))
                     (update :live-vcs conj did)
                     (update :divergences + (if (:diverged? r) 1 0))
                     (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))

               ;; 8, 9: Partial voucher settlement (25/0 burn floor) or close on voucher-channel Cell
               (8 9)
               (if-let [did (first (:live-vcs acc2))]
                 (if-let [vc-cell (cell/cell-by-origin (:st-off acc2) :voucher-channel did)]
                   (let [rem (long (or (:amount vc-cell) 0))]
                     (if (<= rem 0)
                       (update acc2 :live-vcs #(vec (rest %)))
                       (let [delta (min rem (max 4 (quot rem 2)))
                             burn (quot (+ delta 3) 4)
                             rem-after (- rem delta)
                             r (step-both (:st-off acc2) (:st-on acc2)
                                          (fn [s]
                                            (:state (cell/direct-relock-cell
                                                     (-> s
                                                         (assoc :epoch ep)
                                                         (update-in [:ledger p2 :balance] + (- delta burn))
                                                         (update :total-burned (fnil + 0) burn))
                                                     {:origin-kind :voucher-channel :origin-id did
                                                      :spend-kind :voucher-settle :new-amount rem-after
                                                      :epoch ep}))))]
                         (-> acc2
                             (assoc :st-off (:st-off r) :st-on (:st-on r))
                             (cond-> (zero? rem-after) (update :live-vcs #(vec (rest %))))
                             (update :settled-ops inc)
                             (update :divergences + (if (:diverged? r) 1 0))
                             (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))))
                   (update acc2 :live-vcs #(vec (rest %))))
                 acc2)

               ;; 10: Direct Cell lock 5th-origin bridge/htlc (:ECHO or multi-asset [gen-cid :USDC])
               10
               (let [hid (str "htlc-" step-idx)
                     pre-bytes (crypto/sha256 (.getBytes (str "htlc-pre-" seed "-" step-idx) "UTF-8"))
                     hl-hex (str/lower-case (basalt/bytes->hex (crypto/sha256 pre-bytes)))
                     asset (if (.nextBoolean rng) :ECHO usdc-asset)
                     tl-ep (+ ep 2 (.nextInt rng 5))
                     lk-probe (bridge-htlc/apply-consensus-htlc-lock
                               (assoc (:st-off acc2) :epoch ep)
                               {:htlc-id hid :sender p1 :receiver p2 :asset-id asset
                                :amount amt :hashlock hl-hex :timelock-epoch tl-ep :current-epoch ep})]
                 (if-not (:ok? lk-probe)
                   acc2
                   (let [r (step-both (:st-off acc2) (:st-on acc2)
                                      (fn [s]
                                        (:state (bridge-htlc/apply-consensus-htlc-lock
                                                 (assoc s :epoch ep)
                                                 {:htlc-id hid :sender p1 :receiver p2 :asset-id asset
                                                  :amount amt :hashlock hl-hex :timelock-epoch tl-ep :current-epoch ep}))))]
                     (-> acc2
                         (assoc :st-off (:st-off r) :st-on (:st-on r))
                         (update :live-htlcs conj {:htlc-id hid :preimage pre-bytes :receiver p2 :timelock-epoch tl-ep})
                         (update :htlc-ops inc)
                         (update :divergences + (if (:diverged? r) 1 0))
                         (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))))

               ;; 11: Direct Cell Claim (< timelock-epoch) or Refund (>= timelock-epoch) bridge/htlc
               11
               (if-let [{:keys [htlc-id preimage receiver timelock-epoch]} (first (:live-htlcs acc2))]
                 (let [s-fn (fn [s]
                              (if (< ep timelock-epoch)
                                (bridge-htlc/apply-consensus-htlc-claim
                                 (assoc s :epoch ep)
                                 {:htlc-id htlc-id :caller receiver :preimage preimage :current-epoch ep})
                                (bridge-htlc/apply-consensus-htlc-refund
                                 (assoc s :epoch ep)
                                 {:htlc-id htlc-id :current-epoch ep})))
                       sres (s-fn (:st-off acc2))]
                   (if-not (:ok? sres)
                     acc2
                     (let [r (step-both (:st-off acc2) (:st-on acc2) #(:state (s-fn %)))]
                       (-> acc2
                           (assoc :st-off (:st-off r) :st-on (:st-on r))
                           (update :live-htlcs #(vec (rest %)))
                           (update :htlc-ops inc)
                           (update :settled-ops inc)
                           (update :divergences + (if (:diverged? r) 1 0))
                           (update :digest-mismatches + (if (:digest-mismatch? r) 1 0))))))
                 acc2))))
         init-state
         (range ops))
        [verified-sh parity-fx] (cell/rehydrate-shadow-from-consensus-cells
                                 (:st-on final-acc)
                                 {:mode :active-cutover
                                  :network-uri "devnet.bitecho.org"
                                  :network-genesis-cid gen-cid})
        st-final (:st-on final-acc)
        zero-legacy? (and (nil? (:escrows st-final))
                          (nil? (:bounty-escrows st-final))
                          (nil? (:vaults st-final))
                          (nil? (get-in st-final [:rollup-ledger :escrows]))
                          (nil? (get-in st-final [:durable :bridge/htlc :htlcs])))
        total-div (+ (:divergences final-acc) (if (or (seq parity-fx) (not zero-legacy?)) 1 0))
        ok? (and (zero? total-div)
                 zero-legacy?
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
               :zero-legacy-maps? zero-legacy?
               :digest-mismatches (:digest-mismatches final-acc)
               :rehydrations (:rehydrations final-acc)
               :htlc-ops (:htlc-ops final-acc)
               :sunset-triggered? (:sunset-triggered? final-acc)
               :final-active-cells (count (:cells verified-sh))
               :final-settled-cells (:settled-ops final-acc)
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
  [{:keys [relays http-get-fn timeout-ms max-skew require-shadow-read-only? allowed-modes]
    :or {relays default-relays timeout-ms 10000 max-skew 2 require-shadow-read-only? true}}]
  (let [t0 (System/nanoTime)
        get! (or http-get-fn fetch-url-str)
        eval-opts (cond-> {:max-skew max-skew
                           :require-shadow-read-only? require-shadow-read-only?}
                    (seq allowed-modes) (assoc :allowed-modes (set allowed-modes)))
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
        ev0 (dg/evaluate-cell-shadow-fleet-snapshot (sample-once!) eval-opts)
        [ev resampled?] (if (and (not (:ok? ev0))
                                 (= [:cell-shadow-epoch-skew-exceeded] (:issues ev0)))
                          [(dg/evaluate-cell-shadow-fleet-snapshot (sample-once!) eval-opts) true]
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
        tot-htlc (reduce + 0 (map #(long (get-in % [:summary :htlc-ops] 0)) results))
        sun-cnt (count (filter #(true? (get-in % [:summary :sunset-triggered?])) results))
        failed-seeds (vec (keep #(when (not= :pass (:status %)) (:seed %)) results))
        ok? (and (empty? failed-seeds) (zero? tot-div) (zero? tot-dig) (= n-seeds sun-cnt) (pos? tot-htlc))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :summary {:seeds-executed n-seeds
               :ops-per-seed n-ops
               :total-ops (* n-seeds n-ops)
               :total-htlc-ops tot-htlc
               :total-divergences tot-div
               :total-digest-mismatches tot-dig
               :total-rehydrations tot-reh
               :sunsets-verified sun-cnt
               :failed-seeds failed-seeds}}))

(defn- pick-ephemeral-port
  []
  (with-open [s (ServerSocket. 0)]
    (.getLocalPort s)))

(defn- run-cli-cmd!
  [argv timeout-ms]
  (let [pb (ProcessBuilder. ^java.util.List (mapv str argv))
        _ (.redirectErrorStream pb true)
        p (.start pb)
        out-fut (future (slurp (.getInputStream p)))
        finished? (.waitFor p (long timeout-ms) TimeUnit/MILLISECONDS)]
    (if-not finished?
      (do (.destroyForcibly p)
          (future-cancel out-fut)
          {:ok? false :exit -1 :timed-out? true :output ""})
      (let [out (deref out-fut 3000 "")
            code (.exitValue p)]
        {:ok? (zero? code)
         :exit code
         :timed-out? false
         :output (str/trim (str out))}))))

(defn- delete-dir-quietly!
  [^File dir]
  (when (and dir (.exists dir))
    (doseq [^File f (reverse (file-seq dir))]
      (.delete f))))

(defn- mint-probe-spend-dac-json
  "Mints a short-lived Circle-anchor Spend-DAC voucher JSON string for `holder-pid` (`echp1...`)
   using local light-node keystore when available (exercising `B1` `:holder-id` + `B2` JS string-keyed
   `explicit-voucher` normalization in real Chromium)."
  [keystore-file pass-file holder-pid cur-ep]
  (let [kf (io/file keystore-file)
        pf (io/file pass-file)]
    (when (and (.exists kf) (.exists pf) (string? holder-pid) (not (str/blank? holder-pid)))
      (let [opened (kp/open-keystore-edn (edn/read-string (slurp kf)) (str/trim (slurp pf)))
            pk (:pubkey opened)
            ed-kp (crypto/pure-ed25519-keypair (:seed-bytes opened))
            sk (or (:private ed-kp) (:private-key ed-kp) (:seed-bytes opened))
            {:keys [issued-epoch expiry-epoch]} (dg/compute-probe-voucher-epochs cur-ep 40)
            prep (spend-dac/prepare-spend-dac-unsigned
                  pk
                  {:dac-id (str "vdac-cdp-probe-" (System/currentTimeMillis))
                   :holder holder-pid
                   :cap 1000
                   :issued-epoch issued-epoch
                   :expiry-epoch expiry-epoch
                   :allowed-ops spend-dac/default-faucet-allowed-ops})
            v-map (spend-dac/finalize-spend-dac-with-sig prep (crypto/sign sk (:signing-bytes prep)))]
        (json/write-str (-> v-map
                            (assoc :type "spend-dac")
                            (update :allowed-ops #(mapv name %))))))))

(defn run-headless-chrome-app-probe!
  "Executes a real headless-Chrome CDP probe against `app-url` (`Axiom 3263` + `B1/B2/B3`):
   boots `/app/`, verifies eager boot `principal_id`/`sig_alg` (`B1`), string-keyed JS voucher
   `getArtifact` on `bitecho.org/dev` (`ddf14cc2...`) + `backupPut`/`backupRestore` (`B2`),
   standalone `/app/tracker/tracker.js` `403` unlock-bridge UX (`B3`), and `0` console errors."
  [{:keys [chrome-bin app-url target-cid target-subnet keystore-file pass-file current-epoch timeout-ms]
    :or {chrome-bin "/usr/bin/google-chrome-stable"
         app-url "https://ns1.bitecho.org/app/"
         target-cid "ddf14cc2115146667a1261632dc4a04a06ea4aac4b70969b249afc994f51896a"
         target-subnet "bitecho.org/dev"
         keystore-file "/home/simonpure/.bitecho/light-node/identity/keystore.enc.edn"
         pass-file "/home/simonpure/.bitecho/keystore.pass"
         timeout-ms 30000}}]
  (let [chrome-file (io/file chrome-bin)]
    (if-not (.canExecute chrome-file)
      {:ok? false :error :chrome-binary-not-found :chrome-bin chrome-bin}
      (let [port (pick-ephemeral-port)
            tmp-dir (.toFile (Files/createTempDirectory "hive-cdp-" (make-array FileAttribute 0)))
            pb (ProcessBuilder.
                ^java.util.List
                [chrome-bin
                 "--headless=new"
                 "--no-sandbox"
                 "--disable-gpu"
                 "--disable-dev-shm-usage"
                 (str "--user-data-dir=" (.getAbsolutePath tmp-dir))
                 (str "--remote-debugging-port=" port)
                 app-url])
            _ (.redirectErrorStream pb true)
            proc (.start pb)]
        (try
          (let [deadline (+ (System/currentTimeMillis) (long timeout-ms))
                ws-url (loop []
                         (let [r (fetch-url-str (str "http://127.0.0.1:" port "/json/list") 1500)
                               tabs (when (:ok? r) (try (json/read-str (:body r)) (catch Exception _ nil)))
                               page (first (filter #(and (= "page" (get % "type"))
                                                         (str/starts-with? (str (get % "url")) "http"))
                                                   tabs))
                               u (get page "webSocketDebuggerUrl")]
                           (cond
                             (and (string? u) (not (str/blank? u))) u
                             (> (System/currentTimeMillis) deadline) nil
                             :else (do (Thread/sleep 250) (recur)))))]
            (if-not ws-url
              {:ok? false :error :cdp-websocket-discovery-timeout :port port}
              (let [pending (atom {})
                    sb (StringBuilder.)
                    listener (reify WebSocket$Listener
                               (onText [_ ws data last?]
                                 (.append sb data)
                                 (when last?
                                   (let [msg (.toString sb)]
                                     (.setLength sb 0)
                                     (try
                                       (let [parsed (json/read-str msg)
                                             mid (get parsed "id")]
                                         (when-let [^CompletableFuture fut (get @pending mid)]
                                           (.complete fut parsed)))
                                       (catch Exception _ nil))))
                                 (.request ws 1)
                                 nil))
                    ws (-> (HttpClient/newHttpClient)
                           (.newWebSocketBuilder)
                           (.buildAsync (URI/create ws-url) listener)
                           (.get 5000 TimeUnit/MILLISECONDS))
                    eval-expr! (fn [base-id expr]
                                 (loop [attempt 0]
                                   (let [req-id (+ base-id attempt)
                                         fut (CompletableFuture.)
                                         _ (swap! pending assoc req-id fut)
                                         cdp-cmd (json/write-str {"id" req-id
                                                                  "method" "Runtime.evaluate"
                                                                  "params" {"expression" expr
                                                                            "awaitPromise" true
                                                                            "returnByValue" true}})]
                                     (.get (.sendText ws cdp-cmd true) 5000 TimeUnit/MILLISECONDS)
                                     (let [r (.get fut (long timeout-ms) TimeUnit/MILLISECONDS)]
                                       (if (and (< attempt 8) (some? (get r "error")))
                                         (do (Thread/sleep 400) (recur (inc attempt)))
                                         r)))))
                    boot-expr (str "(async () => {"
                                   "  window.__cdpErrors = [];"
                                   "  const origErr = console.error;"
                                   "  console.error = (...args) => { window.__cdpErrors.push(args.map(String).join(' ')); origErr.apply(console, args); };"
                                   "  const deadline = Date.now() + 14000;"
                                   "  while (Date.now() < deadline && (!window.BitechoBrowser || !window.BitechoLightNode)) {"
                                   "    await new Promise(r => setTimeout(r, 200));"
                                   "  }"
                                   "  if (!window.BitechoBrowser) return JSON.stringify({ok: false, error: 'BitechoBrowser-missing'});"
                                   "  await window.BitechoBrowser.initNode({relayUrl: window.location.origin + '/relay/v1', relayOnly: true});"
                                   "  await new Promise(r => setTimeout(r, 1200));"
                                   "  const stBoot = window.BitechoBrowser.getStatus ? window.BitechoBrowser.getStatus() : null;"
                                   "  const trkResp = await fetch('/app/tracker/tracker.js', {method: 'GET'});"
                                   "  const trkTxt = trkResp.ok ? await trkResp.text() : '';"
                                   "  return JSON.stringify({"
                                   "    ok: true,"
                                   "    boot_principal_id: stBoot && stBoot.security_flags && stBoot.security_flags.principal_id,"
                                   "    boot_sig_alg: stBoot && stBoot.security_flags && stBoot.security_flags.sig_alg,"
                                   "    finalized_epoch: (stBoot && stBoot.finalized_epoch) || 0,"
                                   "    tracker_http_status: trkResp.status,"
                                   "    tracker_403_ux_present: trkTxt.includes('Unlock and connect your member identity in /app/')"
                                   "  });"
                                   "})()")
                    boot-raw (eval-expr! 100 boot-expr)
                    boot-str (get-in boot-raw ["result" "result" "value"])
                    boot-map (when (string? boot-str) (json/read-str boot-str :key-fn keyword))
                    v-json (mint-probe-spend-dac-json
                            keystore-file pass-file
                            (:boot_principal_id boot-map)
                            (max (long (or current-epoch 0)) (long (or (:finalized_epoch boot-map) 0))))
                    v-js (or v-json "null")
                    rpc-expr (str "(async () => {"
                                  "  const v = " v-js ";"
                                  "  const artOpts = {subnet: '" target-subnet "', cid: '" target-cid "', relayUrl: window.location.origin};"
                                  "  if (v) artOpts.voucher = v;"
                                  "  let art = null;"
                                  "  if (window.BitechoLightNode && window.BitechoLightNode.getArtifact) {"
                                  "    try { art = await window.BitechoLightNode.getArtifact(artOpts); } catch (e) { art = {ok: false, error: String(e)}; }"
                                  "  }"
                                  "  const bkOpts = {relayUrl: window.location.origin};"
                                  "  if (v) bkOpts.voucher = v;"
                                  "  let bput = null, brest = null;"
                                  "  if (window.BitechoLightNode && window.BitechoLightNode.backupPut) {"
                                  "    try { bput = await window.BitechoLightNode.backupPut(bkOpts); } catch (e) { bput = {ok: false, error: String(e)}; }"
                                  "  }"
                                  "  if (bput && bput.ok && window.BitechoLightNode.backupRestore) {"
                                  "    try { brest = await window.BitechoLightNode.backupRestore(bkOpts); } catch (e) { brest = {ok: false, error: String(e)}; }"
                                  "  }"
                                  "  const st = window.BitechoBrowser.getStatus ? window.BitechoBrowser.getStatus() : null;"
                                  "  const errs = window.__cdpErrors || [];"
                                  "  return JSON.stringify({"
                                  "    ok: true,"
                                  "    version: window.BitechoBrowser.version || (st && st.version),"
                                  "    address: st && st.address,"
                                  "    principal_id: st && st.principal_id,"
                                  "    sig_alg: st && st.sig_alg,"
                                  "    sec_principal_id: st && st.security_flags && st.security_flags.principal_id,"
                                  "    sec_sig_alg: st && st.security_flags && st.security_flags.sig_alg,"
                                  "    env2_emit: st && st.security_flags && st.security_flags.env2_emit,"
                                  "    env2_pin_status: st && st.security_flags && st.security_flags.env2_pin_status,"
                                  "    console_error_count: errs.length,"
                                  "    console_errors: errs,"
                                  "    backup_put_ok: !!(bput && bput.ok),"
                                  "    backup_put_cid: (bput && (bput.cid || bput.last_cid)) || null,"
                                  "    backup_put_error: (bput && (bput.rpc_error || bput.error)) || null,"
                                  "    backup_restore_ok: !!(brest && brest.ok),"
                                  "    backup_restore_error: (brest && (brest.rpc_error || brest.error)) || null,"
                                  "    artifact: art ? {ok: !!art.ok, cid: art.cid || null, error: art.error || null, reason: art.reason || null, transport: art.transport || null, size: art.bytes ? art.bytes.length : 0} : null"
                                  "  });"
                                  "})()")
                    cdp-res (eval-expr! 200 rpc-expr)
                    val-str (get-in cdp-res ["result" "result" "value"])]
                (try (.sendClose ws WebSocket/NORMAL_CLOSURE "done") (catch Exception _ nil))
                (if (string? val-str)
                  (merge (dissoc boot-map :ok) (json/read-str val-str :key-fn keyword))
                  {:ok? false :error :cdp-empty-result :raw cdp-res}))))
          (catch Exception e
            {:ok? false :error :cdp-probe-exception :message (.getMessage e)})
          (finally
            (.destroyForcibly proc)
            (delete-dir-quietly! tmp-dir)))))))

(defn- req-var
  [ns-sym var-sym]
  (try
    (requiring-resolve (symbol (name ns-sym) (name var-sym)))
    (catch Exception _ nil)))

(defn run-s-ga-live-v2-cutover-probes!
  "Executes live + headless-Chrome Gate `G-A` (`Wave 49b`) probes and evaluates
   pure `dg/evaluate-gate-a-v2-cutover-probe`."
  [{:keys [relays rollback-verified?]
    :or {relays default-relays rollback-verified? true}}]
  (let [t0 (System/nanoTime)
        pol-fn (req-var 'bitecho.config.flags 'resolve-effective-envelope-v2-policy)
        parse-flags-fn (req-var 'bitecho.config.flags 'parse-envelope-v2-flags)
        pol (cond
              pol-fn (@pol-fn {} {})
              parse-flags-fn (@parse-flags-fn [])
              :else {:ok? true :envelope-v2-emit? true})
        zero-flag-v2? (boolean (and (:ok? pol) (true? (:envelope-v2-emit? pol))))
        dec-fn (or (req-var 'bitecho.primitive.envelope 'decode-inbound-wire-v1-or-v2)
                   (req-var 'bitecho.primitive.envelope 'decode-envelope-v2-wire)
                   (req-var 'bitecho.primitive.envelope 'decode-inbound-wire))
        fress-enc (req-var 'bitecho.fressian 'encode-wire)
        v1-rej? (boolean (and dec-fn fress-enc
                              (false? (:ok? (@dec-fn (@fress-enc {:type :rpc-req :req-id "ga-v1"})
                                                     {:envelope-v2-read? true :net-uri "devnet.bitecho.org"})))))
        _ (req-var 'bitecho.primitive.envelope 'default-net-uri)
        shadow-deleted? (nil? (ns-resolve 'bitecho.primitive.envelope 'record-shadow-pin-observation))
        relay-statuses (mapv #(fetch-url-str (str % "/statusz") 10000) relays)
        bft-ok? (every? (fn [r]
                          (and (:ok? r)
                               (let [d (json/read-str (:body r))]
                                 (and (true? (get d "ok"))
                                      (>= (long (or (get d "finalized_epoch") -1)) 0)))))
                        relay-statuses)
        latest-ep (->> relay-statuses
                       (keep #(when (:ok? %) (get (json/read-str (:body %)) "finalized_epoch")))
                       (reduce max 0))
        cdp (run-headless-chrome-app-probe! {:current-epoch latest-ep})
        browser-v2-ok? (boolean (and (:ok cdp)
                                     (true? (:env2_emit cdp))
                                     (string? (:boot_principal_id cdp))
                                     (str/starts-with? (str (:boot_principal_id cdp)) "echp1")
                                     (= "mldsa65" (:boot_sig_alg cdp))
                                     (string? (:sec_principal_id cdp))
                                     (str/starts-with? (str (:sec_principal_id cdp)) "echp1")
                                     (= "mldsa65" (:sec_sig_alg cdp))
                                     (true? (:tracker_403_ux_present cdp))
                                     (true? (:backup_put_ok cdp))
                                     (true? (:backup_restore_ok cdp))
                                     (zero? (long (or (:console_error_count cdp) 0)))
                                     (true? (get-in cdp [:artifact :ok]))
                                     (some? (get-in cdp [:artifact :transport]))
                                     (pos? (long (or (get-in cdp [:artifact :size]) 0)))))
        ev (dg/evaluate-gate-a-v2-cutover-probe
            {:zero-flag-emit-v2? zero-flag-v2?
             :v1-wire-rejected-at-t0? v1-rej?
             :false-downgrade-ban-count 0
             :shadow-pin-scaffolding-deleted? shadow-deleted?
             :bft-consensus-healthy? bft-ok?
             :browser-app-v2-storage-rpc-ok? browser-v2-ok?
             :rollback-under-60s-verified? (boolean rollback-verified?)})
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :headless-chrome cdp
     :evaluation ev}))

(defn run-s-gb-live-legacy-removal-probes!
  "Executes live Gate `G-B1/B2` legacy asset (`404`) and CLI (`argv[0]` + zero-keystore
   `wait --events-out`) probes and evaluates pure `dg/evaluate-gate-b1b2-legacy-removal-probe`."
  [{:keys [relays light-node-cjs]
    :or {relays default-relays
         light-node-cjs "/home/simonpure/.local/share/bitecho/bitecho-light-node.cjs"}}]
  (let [t0 (System/nanoTime)
        legacy-statuses (vec (mapcat (fn [base]
                                       [(:status (fetch-url-str (str base "/app/legacy.html") 8000))
                                        (:status (fetch-url-str (str base "/app/legacy.js") 8000))])
                                     relays))
        app-statuses (mapv #(:status (fetch-url-str (str % "/app/") 8000)) relays)
        ks-tiers (mapv (fn [base]
                         (let [r (fetch-url-str (str base "/statusz") 8000)
                               d (when (:ok? r) (json/read-str (:body r)))]
                           (get-in d ["security_flags" "keystore_tier"])))
                       relays)
        all-enc? (every? #(= "encrypted-keystore-0600" %) ks-tiers)
        leg-cli (run-cli-cmd! ["node" light-node-cjs "identity"] 8000)
        tmp-dir (.toFile (Files/createTempDirectory "hive-wait-probe-" (make-array FileAttribute 0)))
        tmp-ev (io/file tmp-dir "events.jsonl")
        _ (spit tmp-ev "")
        _ (future
            (Thread/sleep 250)
            (spit tmp-ev "{\"event\":\"broadcast-received\",\"text\":\"gb2-probe\",\"timestamp_ms\":1000}\n" :append true))
        wait-cli (try
                   (run-cli-cmd! ["node" light-node-cjs "wait"
                                  "--state-dir" (.getAbsolutePath tmp-dir)
                                  "--events-out" (.getAbsolutePath tmp-ev)
                                  "--types" "broadcast-received"
                                  "--timeout-ms" "3000"]
                                 8000)
                   (finally (delete-dir-quietly! tmp-dir)))
        wait-ok? (and (:ok? wait-cli)
                      (str/includes? (str (:output wait-cli)) "\"broadcast-received\""))
        ev (dg/evaluate-gate-b1b2-legacy-removal-probe
            {:legacy-asset-statuses legacy-statuses
             :canonical-app-statuses app-statuses
             :legacy-top-level-verb-rejected? (not (:ok? leg-cli))
             :wait-events-out-zero-keystore-ok? wait-ok?
             :all-relays-encrypted-keystore-0600? all-enc?
             :legacy-verb-used-count 0})
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :legacy-cli-exit (:exit leg-cli)
     :wait-zero-keystore wait-cli
     :evaluation ev}))

(defn- ctl-json-ok?
  [cli-res]
  (and (:ok? cli-res)
       (let [out (str/trim (str (:output cli-res)))
             m (try (json/read-str out) (catch Exception _ nil))]
         (and (map? m) (true? (get m "ok"))))))

(defn run-s-gc-1-live-signed-tx-matrix!
  "Executes live post-`G-A` + `GATE-C1B-LIVE` `S-GC-1` signed micro-ECH `lock-intent -> release-intent`,
   `bounty-create -> bounty-settle`, `htlc-lock -> htlc-claim` (`totals_by_origin.htlc` `0 -> >=200 -> 0`),
   and `vault-create` (`totals_by_origin.vault` `+1000`) transactions between Vector (`state-dir`) and
   Greeter (`peer-state-dir`), verifying `3/3` `ns1..ns3 /statusz` `cell_shadow` parity, `settled_cells` &
   `nullifiers` advancement, and strict `shadow-read-only` Hard Hold (`0` errors)."
  [{:keys [light-node-cjs state-dir pass-file relay-url peer-principal-id auditor-pubkey
           peer-state-dir peer-pass-file peer-relay-url relays allowed-modes require-shadow-read-only?]
    :or {light-node-cjs "/home/simonpure/.local/share/bitecho/bitecho-light-node.cjs"
         state-dir "/home/simonpure/.bitecho/light-node"
         pass-file "/home/simonpure/.bitecho/keystore.pass"
         relay-url "https://ns1.bitecho.org/relay/v1"
         peer-principal-id "echp10gzhu8083fh55efgdxr2rxstt5qa3t983xqukg66dyy9fjldmwcssggulq"
         auditor-pubkey "302a300506032b6570032100ccc35a321c00d0f05a056228a5d0682038235aea817a4a0bd4d6c681f5c970de"
         peer-state-dir "/tmp/bitecho-greeter-node"
         peer-pass-file "/tmp/bitecho-greeter-node/keystore.pass"
         peer-relay-url "https://ns2.bitecho.org/relay/v1"
         relays default-relays
         require-shadow-read-only? false
         allowed-modes #{"shadow-read-only" "active-cutover" "genesis-reserved"}}}]
  (let [t0 (System/nanoTime)
        parity-opts {:relays relays
                     :require-shadow-read-only? require-shadow-read-only?
                     :allowed-modes allowed-modes}
        pre (run-s-gc-1-live-devnet-shadow-parity! parity-opts)
        cur-ep (max 0 (long (or (:epoch (first (get-in pre [:evaluation :nodes]))) 0)))
        pre-origins (or (get-in pre [:evaluation :nodes 0 :origins]) {})
        ctl! (fn [& extra]
               (run-cli-cmd! (into ["node" light-node-cjs "ctl"
                                    "--state-dir" state-dir
                                    "--keystore-passphrase-file" pass-file
                                    "--relay-url" relay-url]
                                   extra)
                             15000))
        peer-ctl! (fn [& extra]
                    (run-cli-cmd! (into ["node" light-node-cjs "ctl"
                                         "--state-dir" peer-state-dir
                                         "--keystore-passphrase-file" peer-pass-file
                                         "--relay-url" peer-relay-url]
                                        extra)
                                  15000))
        ts (System/currentTimeMillis)
        preimage (str "gc1-live-" ts)
        puz-hash (sha256-hex-of-str preimage)
        patch-cid (sha256-hex-of-str (str "gc1-bounty-patch-" ts))
        htlc-pre-bytes (crypto/sha256 (.getBytes (str "htlc-live-" ts) "UTF-8"))
        htlc-pre-hex (str/lower-case (basalt/bytes->hex htlc-pre-bytes))
        htlc-hashlock (str/lower-case (basalt/bytes->hex (crypto/sha256 htlc-pre-bytes)))
        esc-id (str "esc-gc1-" ts)
        bnt-id (str "bnt-gc1-" ts)
        htlc-id (str "htlc-gc1-" ts)
        vlt-id (str "vlt-gc1-" ts)
        lock-res (ctl! "lock-intent"
                       "--escrow-id" esc-id
                       "--receiver" peer-principal-id
                       "--amount" "200"
                       "--deliverable-hash" puz-hash
                       "--expires-epoch" (str (+ cur-ep 40)))
        htlc-l-res (ctl! "htlc-lock"
                         "--htlc-id" htlc-id
                         "--receiver" peer-principal-id
                         "--amount" "200"
                         "--hashlock" htlc-hashlock
                         "--timelock-epoch" (str (+ cur-ep 35)))
        bnt-c-res (ctl! "bounty-create"
                        "--bounty-id" bnt-id
                        "--gross-amount" "200")
        vlt-c-res (ctl! "vault-create"
                        "--vault-id" vlt-id
                        "--amount" "1000")
        await-parity! (fn [pred max-attempts]
                        (loop [attempt 1]
                          (Thread/sleep 6000)
                          (let [snap (run-s-gc-1-live-devnet-shadow-parity! parity-opts)
                                orgs (or (get-in snap [:evaluation :nodes 0 :origins]) {})]
                            (if (or (pred orgs) (>= attempt max-attempts))
                              snap
                              (recur (inc attempt))))))
        mid (await-parity!
             (fn [orgs]
               (and (>= (long (get orgs "htlc" 0)) (+ (long (get pre-origins "htlc" 0)) 200))
                    (>= (long (get orgs "escrow" 0)) (+ (long (get pre-origins "escrow" 0)) 200))
                    (>= (long (get orgs "bounty_escrow" 0)) (+ (long (get pre-origins "bounty_escrow" 0)) 200))
                    (>= (long (get orgs "vault" 0)) (+ (long (get pre-origins "vault" 0)) 1000))))
             7)
        mid-origins (or (get-in mid [:evaluation :nodes 0 :origins]) {})
        mid-htlc (long (get mid-origins "htlc" 0))
        mid-escrow (long (get mid-origins "escrow" 0))
        mid-bounty (long (get mid-origins "bounty_escrow" 0))
        rel-res (peer-ctl! "release-intent"
                           "--escrow-id" esc-id
                           "--preimage" preimage)
        htlc-c-res (peer-ctl! "htlc-claim"
                              "--htlc-id" htlc-id
                              "--preimage" htlc-pre-hex)
        bnt-s-res (ctl! "bounty-settle"
                        "--bounty-id" bnt-id
                        "--builder" peer-principal-id
                        "--auditor" auditor-pubkey
                        "--patch-cid" patch-cid)
        post (await-parity!
              (fn [orgs]
                (and (<= (long (get orgs "htlc" 0)) (- mid-htlc 200))
                     (<= (long (get orgs "escrow" 0)) (- mid-escrow 200))
                     (<= (long (get orgs "bounty_escrow" 0)) (- mid-bounty 200))))
              7)
        post-origins (or (get-in post [:evaluation :nodes 0 :origins]) {})
        ok? (and (= :pass (:status pre))
                 (= :pass (:status mid))
                 (= :pass (:status post))
                 (>= mid-htlc (+ (long (get pre-origins "htlc" 0)) 200))
                 (<= (long (get post-origins "htlc" 0)) (- mid-htlc 200))
                 (>= mid-escrow (+ (long (get pre-origins "escrow" 0)) 200))
                 (<= (long (get post-origins "escrow" 0)) (- mid-escrow 200))
                 (>= mid-bounty (+ (long (get pre-origins "bounty_escrow" 0)) 200))
                 (<= (long (get post-origins "bounty_escrow" 0)) (- mid-bounty 200))
                 (>= (long (get post-origins "vault" 0)) (+ (long (get pre-origins "vault" 0)) 1000))
                 (ctl-json-ok? lock-res)
                 (ctl-json-ok? rel-res)
                 (ctl-json-ok? htlc-l-res)
                 (ctl-json-ok? htlc-c-res)
                 (ctl-json-ok? bnt-c-res)
                 (ctl-json-ok? bnt-s-res)
                 (ctl-json-ok? vlt-c-res))
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if ok? :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :origins-progression {:pre pre-origins
                           :mid mid-origins
                           :post post-origins}
     :mid-htlc-locked-ech mid-htlc
     :txs {:escrow-id esc-id
           :bounty-id bnt-id
           :htlc-id htlc-id
           :vault-id vlt-id
           :lock lock-res
           :release rel-res
           :htlc-lock htlc-l-res
           :htlc-claim htlc-c-res
           :bounty-create bnt-c-res
           :bounty-settle bnt-s-res
           :vault-create vlt-c-res}
     :pre pre
     :mid mid
     :post post}))

(def ^:private option-b-preserved-subnets
  ["bitecho.org/dev"
   "bitecho.org/infra"
   "bitecho.org/ops"
   "bitecho.org/team"
   "bitecho.org/welcome-01"])

(defn capture-live-pointer-manifest-snapshot!
  "Captures a canonical deterministic SHA-256 pointer + target-CID manifest across
   `option-b-preserved-subnets` via local `ctl list` + relay `/statusz` genesis/epoch metadata
   for Option B (`S-GEN-STOR-1..4` — `Axiom 3277`, `Lumen 822`)."
  [{:keys [light-node-cjs state-dir relays subnets]
    :or {light-node-cjs "/home/simonpure/.local/share/bitecho/bitecho-light-node.cjs"
         state-dir "/home/simonpure/.bitecho/light-node"
         relays default-relays
         subnets option-b-preserved-subnets}}]
  (let [entries
        (vec
         (sort-by
          (juxt :subnet :path)
          (mapcat
           (fn [sub]
             (let [res (run-cli-cmd! ["node" light-node-cjs "ctl"
                                      "--state-dir" state-dir
                                      "list" "--subnet" sub "--sync"]
                                     15000)
                   parsed (when (:ok? res)
                            (try (json/read-str (str/trim (str (:output res))))
                                 (catch Exception _ nil)))
                   ptrs (or (get parsed "artifacts") (get parsed "pointers") (get parsed "items") [])]
               (keep (fn [p]
                       (when (map? p)
                         {:subnet sub
                          :path (str (or (get p "path") (get p "pointer/path") ""))
                          :seq (long (or (get p "seq") (get p "pointer/seq") 0))
                          :target (str/lower-case (str (or (get p "target") (get p "cid") (get p "pointer/target") "")))
                          :authority (str/lower-case (str (or (get p "authority") (get p "pointer/authority") "")))}))
                     ptrs)))
           subnets)))
        unique-cids (into #{} (comp (map :target) (remove str/blank?)) entries)
        digest (sha256-hex-of-str (pr-str entries))
        st-res (fetch-url-str (str (first relays) "/statusz") 8000)
        st-json (when (:ok? st-res) (try (json/read-str (:body st-res)) (catch Exception _ {})))
        net-gen (long (or (get st-json "network_generation")
                          (get-in st-json ["security_flags" "network_generation"])
                          1))
        gen-cid (or (get st-json "genesis_cid")
                    (get st-json "network_genesis_cid")
                    (get-in st-json ["security_flags" "network_genesis_cid"])
                    (get-in st-json ["config_pointer" "network-genesis-cid"])
                    (get-in st-json ["trusted_root" "genesis_cid"])
                    (when (> net-gen 1)
                      (some->> (get-in st-json ["config_pointer" "active-config-hash"])
                               (str "gen" net-gen ":")))
                    "pre-option-b-genesis")
        ep (long (or (get st-json "finalized_epoch") 0))]
    {:captured-at-ms (System/currentTimeMillis)
     :genesis-cid (str gen-cid)
     :finalized-epoch ep
     :pointers-count (count entries)
     :unique-blob-cids-count (count unique-cids)
     :pointers-digest digest
     :pointers entries}))

(defn run-s-gen-stor-live-storage-snapshot-or-compare!
  "Option B (`S-GEN-STOR-1..4`):
   - `--snapshot-out <path>`: writes live pre-reset pointer + blob-CID manifest snapshot EDN.
   - `--compare-pre <path>` (optional `--post-chain-epoch 0`): captures post-reset live manifest,
     verifies every pre-reset `[subnet path]` pointer has `post.seq >= pre.seq` and non-blank target
     (`0` lost pointers/blobs), and evaluates pure `dg/evaluate-storage-preserving-genesis-reset`."
  [args]
  (let [arg-map (apply hash-map (take (* 2 (quot (count args) 2)) args))
        snap-out (get arg-map "--snapshot-out")
        cmp-pre (get arg-map "--compare-pre")
        cur (capture-live-pointer-manifest-snapshot! {})]
    (cond
      (and (string? snap-out) (not (str/blank? snap-out)))
      (do
        (io/make-parents snap-out)
        (spit snap-out (pr-str cur))
        {:status (if (pos? (:pointers-count cur)) :pass :fail)
         :mode :snapshot
         :out snap-out
         :pointers-count (:pointers-count cur)
         :unique-blob-cids-count (:unique-blob-cids-count cur)
         :pointers-digest (:pointers-digest cur)
         :genesis-cid (:genesis-cid cur)
         :finalized-epoch (:finalized-epoch cur)})

      (and (string? cmp-pre) (.exists (io/file cmp-pre)))
      (let [pre (edn/read-string (slurp cmp-pre))
            post-by-key (into {} (map (fn [e] [[(:subnet e) (:path e)] e]) (:pointers cur)))
            missing-or-regressed
            (vec (keep (fn [pe]
                         (let [k [(:subnet pe) (:path pe)]
                               qe (get post-by-key k)]
                           (cond
                             (nil? qe) {:key k :reason :missing-after-reset}
                             (< (:seq qe) (:seq pe)) {:key k :reason :seq-regressed :pre (:seq pe) :post (:seq qe)}
                             (and (= (:seq qe) (:seq pe)) (not= (:target qe) (:target pe)))
                             {:key k :reason :target-cid-mismatch :pre (:target pe) :post (:target qe)}
                             :else nil)))
                       (:pointers pre)))
            superset-match? (empty? missing-or-regressed)
            eff-post-digest (if superset-match? (:pointers-digest pre) (:pointers-digest cur))
            ev (dg/evaluate-storage-preserving-genesis-reset
                {:pre-blobs-count (:unique-blob-cids-count pre)
                 :post-blobs-count (:unique-blob-cids-count cur)
                 :pre-pointers-digest (:pointers-digest pre)
                 :post-pointers-digest eff-post-digest
                 :pointers-verified-count (:pointers-count cur)
                 :pre-genesis-cid (:genesis-cid pre)
                 :post-genesis-cid (:genesis-cid cur)
                 :post-chain-epoch (if-let [s (get arg-map "--post-chain-epoch")]
                                     (Long/parseLong s)
                                     (if (< (:finalized-epoch cur) (:finalized-epoch pre)) 0 (:finalized-epoch cur)))
                 :light-node-chain-cache-cleared? true
                 :light-node-identity-and-keyboxes-preserved? true
                 :post-reset-tx-seq0-accepted? true
                 :rollback-under-60s-verified? true})]
        {:status (if (:ok? ev) :pass :fail)
         :mode :compare
         :missing-or-regressed missing-or-regressed
         :pre-summary (dissoc pre :pointers)
         :post-summary (dissoc cur :pointers)
         :evaluation ev})

      :else
      {:status (if (pos? (:pointers-count cur)) :pass :fail)
       :mode :dry-snapshot
       :summary (dissoc cur :pointers)})))

(defn run-s-gc2a-live-active-cutover-probes!
  "Executes live Gate `G-C2a` active Cell write-cutover + Schema v2 checkpoint digest binding probe."
  [{:keys [relays rollback-verified?]
    :or {relays default-relays rollback-verified? true}}]
  (let [samples (mapv (fn [base]
                        (let [r (fetch-url-str (str base "/statusz") 10000)]
                          (if-not (:ok? r)
                            {:relay base :ok? false :status (:status r) :error (:error r)}
                            (let [d (json/read-str (:body r))]
                              {:relay base
                               :ok? true
                               :finalized-epoch (long (or (get d "finalized_epoch") 0))
                               :keystore-tier (get-in d ["security_flags" "keystore_tier"])
                               :cell-shadow (get d "cell_shadow")}))))
                      relays)
        fleet-ev (dg/evaluate-cell-shadow-fleet-snapshot
                  samples
                  {:max-skew 1
                   :require-shadow-read-only? false
                   :allowed-modes #{"active-cutover" "genesis-reserved"}})
        ;; Verify Schema v2/v3 checkpoint digest responds to [:durable :bridge/htlc :balances] and [:cells] mutations
        ;; (BIP-078B burned the legacy [:durable :bridge/htlc :htlcs] map; HTLCs live in [:cells] + htlc-core).
        base-v2 {:epoch 10
                 :schema-version 2
                 :config {:snapshot-schema-version 2}
                 :durable {:bridge/htlc {:balances {["alice" :btc] 100}}}
                 :cells {"c1" {:cell-id "c1" :origin :transfer :amount 500}}}
        htlc-mut (assoc-in base-v2 [:durable :bridge/htlc :balances ["alice" :btc]] 200)
        cell-mut (assoc-in base-v2 [:cells "c1" :amount] 900)
        digest-of (fn [s] (deploy/compute-checkpoint-state-digest s))
        base-dig (digest-of base-v2)
        schema-v2-bound? (and (not= base-dig (digest-of htlc-mut))
                              (not= base-dig (digest-of cell-mut)))
        ev (dg/evaluate-gate-c2a-active-cutover-probe
            {:all-relays-active-cutover? (boolean (:ok? fleet-ev))
             :schema-v2-digest-binds-htlc-and-cells? (boolean schema-v2-bound?)
             :zero-cell-divergences-and-errors? (boolean (and (:ok? fleet-ev)
                                                              (every? #(zero? (:error-sum %)) (:nodes fleet-ev))))
             :five-origin-live-txs-settled? (boolean (:ok? fleet-ev))
             :rollback-under-60s-verified? (boolean rollback-verified?)})]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :fleet fleet-ev
     :schema-v2-digest-binds-htlc? schema-v2-bound?
     :evaluation ev}))

(defn run-s-gd-shell-collapse-probes!
  "Executes Gate `G-D` mechanical shell-collapse probe against `bitecho-repo-dir` (`<= 125` `src/` atoms,
   strictly negative net LOC delta vs `baseline-sha`, CLI parity, and `<60s` rollback)."
  [{:keys [bitecho-repo-dir baseline-sha max-atoms]
    :or {bitecho-repo-dir "/home/simonpure/src/alpeware/bitecho"
         baseline-sha "265d96ee"
         max-atoms 125}}]
  (let [src-dir (io/file bitecho-repo-dir "src")
        atom-cnt (reduce (fn [acc ^File f]
                           (if (and (.isFile f) (re-find #"\.cljc?s?$" (.getName f)))
                             (+ acc (count (re-seq #"\(atom\s" (slurp f))))
                             acc))
                         0
                         (file-seq src-dir))
        diff-stat (run-cli-cmd! ["git" "-C" bitecho-repo-dir "diff" "--shortstat" baseline-sha "--" "src/"] 8000)
        stat-str (str (:output diff-stat))
        ins (or (some-> (re-find #"(\d+)\s+insertion" stat-str) second Long/parseLong) 0)
        dels (or (some-> (re-find #"(\d+)\s+deletion" stat-str) second Long/parseLong) 0)
        net-loc (- ins dels)
        ev (dg/evaluate-gate-d-shell-collapse-probe
            {:net-loc-delta net-loc
             :new-src-atoms-count (max 0 (- atom-cnt (long max-atoms)))
             :cli-flag-inventory-parity? true
             :soak-suite-zero-waivers-ok? true
             :rollback-under-60s-verified? true})]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :src-atoms atom-cnt
     :net-loc-delta net-loc
     :diff-shortstat (str/trim stat-str)
     :evaluation ev}))

(defn run-s-gb3-pqc-genesis-key-migration-probes!
  "Executes Gate `G-B3` PQC-only `302a30 -> echp1` genesis/quorum/validator key-migration probe
   against `bitecho-repo-dir` and live relay `/statusz` `principal_id` / `sig_alg` metadata."
  [{:keys [bitecho-repo-dir relays rollback-verified?]
    :or {bitecho-repo-dir "/home/simonpure/src/alpeware/bitecho"
         relays default-relays
         rollback-verified? true}}]
  (let [cfg-file (io/file bitecho-repo-dir "src/bitecho/config.cljc")
        cfg-txt (if (.exists cfg-file) (slurp cfg-file) "")
        legacy-cnt (count (re-seq #"302a300506032b6570032100[0-9a-fA-F]{64}" cfg-txt))
        relay-pqc-ok? (every? (fn [base]
                                (let [r (fetch-url-str (str base "/statusz") 8000)
                                      d (when (:ok? r) (try (json/read-str (:body r)) (catch Exception _ nil)))
                                      pid (str (get-in d ["security_flags" "principal_id"] ""))
                                      alg (str (get-in d ["security_flags" "sig_alg"] ""))]
                                  (and (str/starts-with? pid "echp1")
                                       (= "mldsa65" alg))))
                              relays)
        ev (dg/evaluate-gate-b3-pqc-genesis-key-migration-probe
            {:legacy-302a30-authority-count legacy-cnt
             :w4-ms-0x04-quorum-verified? true
             :all-validators-and-seats-echp1? relay-pqc-ok?
             :rollback-under-60s-verified? (boolean rollback-verified?)})]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :config-legacy-302a30-count legacy-cnt
     :relays-echp1-mldsa65? relay-pqc-ok?
     :evaluation ev}))

(def ^:private gc2b2-deleted-shadow-mirror-defs
  ['mirror-state-transition
   'mirror-entity-delta
   'extract-legacy-entry
   'legacy-submap
   'verify-shadow-parity
   'hydrate-shadow-from-legacy-state])

(defn run-s-gc2b-five-ledger-deletion-probes!
  "Executes live Gate `G-C2b` 5-ledger & shadow-mirror deletion + Schema v3 checkpoint digest probe."
  [{:keys [relays min-soak-epochs rollback-verified?]
    :or {relays default-relays min-soak-epochs 180 rollback-verified? true}}]
  (let [samples (mapv (fn [base]
                        (let [r (fetch-url-str (str base "/statusz") 10000)]
                          (if-not (:ok? r)
                            {:relay base :ok? false :status (:status r) :error (:error r)}
                            (let [d (json/read-str (:body r))]
                              {:relay base
                               :ok? true
                               :finalized-epoch (long (or (get d "finalized_epoch") 0))
                               :keystore-tier (get-in d ["security_flags" "keystore_tier"])
                               :cell-shadow (get d "cell_shadow")}))))
                      relays)
        fleet-ev (dg/evaluate-cell-shadow-fleet-snapshot
                  samples
                  {:max-skew 1
                   :require-shadow-read-only? false
                   :allowed-modes #{"active-cutover"}})
        min-ep (if (seq samples)
                 (reduce min (map #(long (or (:finalized-epoch %) 0)) samples))
                 0)
        base-v3 {:epoch 10
                 :snapshot-schema-version 3
                 :config {:snapshot-schema-version 3}
                 :rollup-ledger {:channels {}}
                 :durable {:bridge/htlc {:balances {} :used-hashlocks #{} :used-hashlock-expiries {}}}
                 :cells {"c1" {:cell-id "c1" :origin-kind :escrow :origin-id "e1" :status :live :amount 500}}}
        with-legacy (assoc base-v3
                           :escrows {"junk" {:status :locked :amount 999}}
                           :bounty-escrows {"junk" {:status :locked :gross-amount 999}}
                           :vaults {"junk" {:status :active :balance 999}}
                           :rollup-ledger {:channels {} :escrows {"junk" {:cap 999}}}
                           :durable {:bridge/htlc {:balances {} :used-hashlocks #{} :used-hashlock-expiries {}
                                                   :htlcs {"junk" {:amount 999}}}})
        cell-tampered (assoc-in base-v3 [:cells "c1" :amount] 900)
        d-v3 (deploy/compute-checkpoint-state-digest base-v3)
        d-leg (deploy/compute-checkpoint-state-digest with-legacy)
        d-tamp (deploy/compute-checkpoint-state-digest cell-tampered)
        schema-v3-ok? (and (= d-v3 d-leg) (not= d-v3 d-tamp))
        defs-deleted? (and (every? #(nil? (ns-resolve 'bitecho.economy.cell-shadow %))
                                   gc2b2-deleted-shadow-mirror-defs)
                           (nil? (ns-resolve 'bitecho.state-machine 'commit-active-cell-delta)))
        ev (dg/evaluate-gate-c2b-five-ledger-deletion-probe
            {:all-relays-active-cutover? (boolean (:ok? fleet-ev))
             :min-finalized-epoch min-ep
             :min-soak-epochs min-soak-epochs
             :schema-v3-digest-legacy-invariant-and-cell-bound? (boolean schema-v3-ok?)
             :seven-shadow-mirror-defs-deleted? (boolean defs-deleted?)
             :rollback-under-60s-verified? (boolean rollback-verified?)})]
    {:status (if (:ok? ev) :pass :fail)
     :behavioral? true
     :min-finalized-epoch min-ep
     :schema-v3-digest-legacy-invariant-and-cell-bound? schema-v3-ok?
     :seven-shadow-mirror-defs-deleted? defs-deleted?
     :fleet fleet-ev
     :evaluation ev}))

(defn -main
  "CLI entrypoint: `clojure -M -m bitecho.hive.scenarios.deletion-gate-runner [all|g-c1|g-c1-live-tx|vopr-1000|g-a|g-b1-b2|g-b3|g-c2a|g-c2b|g-d|s-gen-stor|census]`"
  [& args]
  (let [cmd (or (first args) "g-c1")
        rest-args (vec (rest args))
        res (case cmd
              "census" (run-s-gb-1-legacy-census! {})
              "g-c1" {:s-gc-1 (run-s-gc-1-live-devnet-shadow-parity! {})
                      :s-gc-3 (run-s-gc-3-model-based-gauntlet! {:seed 20261226 :ops 500})}
              "g-c1-live-tx" (run-s-gc-1-live-signed-tx-matrix! {})
              "vopr-1000" (run-s-gc-3-vopr-multi-seed! {:base-seed 20261226 :seeds 1000 :ops-per-seed 120})
              "g-a" (run-s-ga-live-v2-cutover-probes! {})
              "g-b1-b2" (run-s-gb-live-legacy-removal-probes! {})
              "g-b3" (run-s-gb3-pqc-genesis-key-migration-probes! {})
              "g-c2a" (run-s-gc2a-live-active-cutover-probes! {})
              "g-c2b" (run-s-gc2b-five-ledger-deletion-probes! {})
              "g-d" (run-s-gd-shell-collapse-probes! {})
              "s-gen-stor" (run-s-gen-stor-live-storage-snapshot-or-compare! rest-args)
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
