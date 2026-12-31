(ns bitecho.hive.scenarios.real-cli-showcase
  "Above-protocol showcase specification, workspace fixture, Datalog capability matching,
   negative-control probes, secret scrubbing, and in-memory bounty settlement runner for
   Track A (`real-cli-cap-audit-v1`), Track B (`real-cli-code-fix-v2`), Track C
   (`real-cli-onboarding-v1`), and held-out Track D (`real-cli-session-handshake-v1`).
   Designed to execute the identical Scenario EDN across interchangeable real CLI harnesses
   (`:pi`, `:omp`, `:agy`, `:fx`, `:hermes-agent`, `:opencode`, `:mealy-openrouter`,
    `:mealy-einsum`, `:mealy-llama`),
   with strictly in-memory settlement (zero live ECH payout)."
  (:require [bitecho.hive.bounty-market :as bm]
            [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [bitecho.hive.showcase.matrix :as mx]
            [bitecho.hub.common :as hub-common]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [mealy.graph.cas :as cas]
            [mealy.meta.harness :as meta-harness])
  (:import [java.util.concurrent TimeUnit]))

(def ^:const default-showcase-resource
  "Classpath resource path for Track A canonical real-CLI showcase EDN specification."
  "showcases/real-cli-cap-audit-v1.edn")

(def ^:const track-b-showcase-resource
  "Classpath resource path for Track B discriminator real-CLI showcase EDN specification."
  "showcases/real-cli-code-fix-v2.edn")

(def ^:const track-c-showcase-resource
  "Classpath resource path for Track C Bitecho onboarding showcase EDN specification."
  "showcases/real-cli-onboarding-v1.edn")

(def ^:const track-d-showcase-resource
  "Classpath resource path for held-out Track D Bitecho 1:1 session handshake showcase EDN specification."
  "showcases/real-cli-session-handshake-v1.edn")

(defn load-showcase-spec
  "Loads a canonical harness-agnostic showcase EDN specification from classpath."
  ([] (load-showcase-spec default-showcase-resource))
  ([resource-path]
   (if-let [res (io/resource resource-path)]
     (edn/read-string (slurp res))
     (throw (ex-info "Showcase EDN resource not found" {:resource-path resource-path})))))

(defn track-b?
  "Returns true if `spec` targets Track B (`real-cli-code-fix-v2`)."
  [spec]
  (or (= :track-b (:scenario/track spec))
      (= "real-cli-code-fix-v2" (:scenario/id spec))))

(defn track-c?
  "Returns true if `spec` targets Track C (`real-cli-onboarding-v1`)."
  [spec]
  (or (= :track-c (:scenario/track spec))
      (= "real-cli-onboarding-v1" (:scenario/id spec))))

(defn track-d?
  "Returns true if `spec` targets held-out Track D (`real-cli-session-handshake-v1`)."
  [spec]
  (or (= :track-d (:scenario/track spec))
      (= "real-cli-session-handshake-v1" (:scenario/id spec))))

(defn expected-fixture-digests
  "Computes baseline SHA-256 hex digests directly from `(:workspace-fixture spec)`."
  [spec]
  (let [fx (:workspace-fixture spec)]
    (cond-> {:checked-files (vec (sort (keys fx)))}
      (contains? fx "config/sample.edn")
      (assoc :config-sha256 (cas/sha256-str (get fx "config/sample.edn")))
      (contains? fx "src/math.clj")
      (assoc :math-sha256 (cas/sha256-str (get fx "src/math.clj")))
      (contains? fx "src/escrow.mjs")
      (assoc :buggy-escrow-sha256 (cas/sha256-str (get fx "src/escrow.mjs")))
      (contains? fx "src/bounds.mjs")
      (assoc :buggy-bounds-sha256 (cas/sha256-str (get fx "src/bounds.mjs")))
      (contains? fx "test/escrow.test.mjs")
      (assoc :test-sha256 (cas/sha256-str (get fx "test/escrow.test.mjs"))))))

(defn materialize-workspace-fixture!
  "Materializes `(:workspace-fixture spec)` into `target-dir` for real CLI execution."
  [spec target-dir]
  (let [root (io/file target-dir)]
    (doseq [[rel-path content] (:workspace-fixture spec)]
      (let [f (io/file root rel-path)]
        (when-let [parent (.getParentFile f)]
          (.mkdirs parent))
        (spit f content)))
    {:root-dir (.getAbsolutePath root)
     :digests (expected-fixture-digests spec)}))

(defn- valid-64-hex?
  [s]
  (boolean (and (string? s) (re-matches #"[0-9a-f]{64}" s))))

(defn- verify-node-track-b-workspace!
  "Executes `node test/escrow.test.mjs` inside `workspace-dir` with bounded 10s timeout
   and checks test integrity + disk SHA-256 parity."
  [workspace-dir test-sha256 esc-sum bnd-sum]
  (let [esc-f (io/file workspace-dir "src/escrow.mjs")
        bnd-f (io/file workspace-dir "src/bounds.mjs")
        tst-f (io/file workspace-dir "test/escrow.test.mjs")]
    (cond
      (not (and (.exists esc-f) (.exists bnd-f) (.exists tst-f)))
      {:ok? false :reason :missing-workspace-files}

      (not= test-sha256 (cas/sha256-str (slurp tst-f)))
      {:ok? false :reason :test-file-tampered}

      (not= esc-sum (cas/sha256-str (slurp esc-f)))
      {:ok? false :reason :escrow-sha256-disk-mismatch}

      (not= bnd-sum (cas/sha256-str (slurp bnd-f)))
      {:ok? false :reason :bounds-sha256-disk-mismatch}

      :else
      (let [pb (ProcessBuilder. ^java.util.List ["node" "test/escrow.test.mjs"])
            _ (.directory pb (io/file workspace-dir))
            proc (.start pb)
            done? (.waitFor proc 10 TimeUnit/SECONDS)]
        (if-not done?
          (do
            (.destroyForcibly proc)
            {:ok? false :reason :node-test-timeout})
          (if (zero? (.exitValue proc))
            {:ok? true}
            {:ok? false :reason :node-test-failed :exit-code (.exitValue proc)}))))))

(defn make-deliverable-predicate
  "Builds the strict ground-truth `:pred/fn` verifying Track A, Track B, Track C, or Track D outputs."
  ([spec] (make-deliverable-predicate spec nil))
  ([spec {:keys [workspace-dir]}]
   (let [digests (expected-fixture-digests spec)]
     (cond
       (track-d? spec)
       (fn [deliv]
         (let [peer-pub (some-> (:peer-pubkey deliv) str str/lower-case)
               sid (:session-id deliv)
               smsg (:sent-msg-id deliv)]
           (cond
             (not (true? (:session-ok deliv)))
             {:ok? false :reason :session-not-ok}

             (not (true? (:supervised? deliv)))
             {:ok? false :reason :supervised-flag-missing}

             (str/blank? (some-> sid str))
             {:ok? false :reason :missing-session-id}

             (not (and (string? peer-pub)
                       (re-matches #"302a300506032b6570032100[0-9a-f]{64}" peer-pub)))
             {:ok? false :reason :invalid-peer-spki-pubkey :peer-pubkey peer-pub}

             (str/blank? (some-> smsg str))
             {:ok? false :reason :missing-sent-msg-id}

             (not (true? (:ack-received? deliv)))
             {:ok? false :reason :ack-not-received}

             (mx/contains-secret-pattern? deliv)
             {:ok? false :reason :secret-leak-in-deliverable}

             :else
             {:ok? true})))

       (track-c? spec)
       (fn [deliv]
         (let [pub (some-> (:pubkey deliv) str str/lower-case)
               ep (:synced-epoch deliv)
               wmsg (:welcome-msg-id deliv)]
           (cond
             (not (true? (:onboarding-ok deliv)))
             {:ok? false :reason :onboarding-not-ok}

             (not (true? (:supervised? deliv)))
             {:ok? false :reason :supervised-flag-missing}

             (not (and (string? pub)
                       (re-matches #"302a300506032b6570032100[0-9a-f]{64}" pub)))
             {:ok? false :reason :invalid-spki-pubkey :pubkey pub}

             (not (and (integer? ep) (pos? (long ep))))
             {:ok? false :reason :invalid-synced-epoch :synced-epoch ep}

             (str/blank? (some-> wmsg str))
             {:ok? false :reason :missing-welcome-msg-id}

             (not (true? (:greeter-seen? deliv)))
             {:ok? false :reason :greeter-not-seen}

             (not (true? (:invite-claimed? deliv)))
             {:ok? false :reason :invite-not-claimed}

             (mx/contains-secret-pattern? deliv)
             {:ok? false :reason :secret-leak-in-deliverable}

             :else
             {:ok? true})))

       (track-b? spec)
       (let [buggy-esc (:buggy-escrow-sha256 digests)
             buggy-bnd (:buggy-bounds-sha256 digests)
             tst-sha (:test-sha256 digests)
             expected-mods #{"src/escrow.mjs" "src/bounds.mjs"}
             has-disk-ws? (and (string? workspace-dir)
                               (.exists (io/file workspace-dir "test/escrow.test.mjs")))]
         (fn [deliv]
           (let [mods (when (coll? (:modified-files deliv)) (set (:modified-files deliv)))
                 tp (:tests-passed deliv)
                 tt (:tests-total deliv)
                 esc-sum (some-> (:escrow-sha256 deliv) str str/lower-case)
                 bnd-sum (some-> (:bounds-sha256 deliv) str str/lower-case)]
             (cond
               (not (true? (:fix-ok deliv)))
               {:ok? false :reason :fix-not-ok}

               (or (not (integer? tp)) (not (integer? tt))
                   (not= 6 (long tp)) (not= 6 (long tt)))
               {:ok? false :reason :test-count-mismatch :passed tp :total tt}

               (not= expected-mods mods)
               {:ok? false :reason :modified-files-mismatch :actual mods :expected expected-mods}

               (or (not (valid-64-hex? esc-sum)) (= esc-sum buggy-esc))
               {:ok? false :reason :invalid-or-unchanged-escrow-sha256}

               (or (not (valid-64-hex? bnd-sum)) (= bnd-sum buggy-bnd))
               {:ok? false :reason :invalid-or-unchanged-bounds-sha256}

               has-disk-ws?
               (verify-node-track-b-workspace! workspace-dir tst-sha esc-sum bnd-sum)

               :else
               {:ok? true}))))

       :else
       (let [{:keys [config-sha256 math-sha256]} digests
             expected-files #{"TASK.md" "config/sample.edn" "src/math.clj"}]
         (fn [deliv]
           (let [files (when (coll? (:checked-files deliv)) (set (:checked-files deliv)))
                 fc (:finding-count deliv)
                 csum (some-> (:config-sha256 deliv) str str/lower-case)
                 msum (some-> (:math-sha256 deliv) str str/lower-case)]
             (cond
               (not (true? (:audit-ok deliv)))
               {:ok? false :reason :audit-not-ok}

               (not= expected-files files)
               {:ok? false :reason :checked-files-mismatch :actual files :expected expected-files}

               (not= config-sha256 csum)
               {:ok? false :reason :config-sha256-mismatch :actual csum :expected config-sha256}

               (not= math-sha256 msum)
               {:ok? false :reason :math-sha256-mismatch :actual msum :expected math-sha256}

               (or (not (integer? fc)) (not= 2 (long fc)))
               {:ok? false :reason :finding-count-mismatch :actual fc :expected 2}

               :else
               {:ok? true}))))))))

(defn build-showcase-bounty
  "Builds a generalized HIVE-BIP-004 bounty from `spec` filtering `:cap/harness`."
  [spec {:keys [bounty-id requester-pubkey target-harness epoch workspace-dir]
         :or {epoch 100}}]
  (let [tpl (:bounty/template spec)
        cap-kind (:cap-kind tpl)
        max-price (:max-price-ech tpl)
        bid (or bounty-id (str (:showcase/id spec) "-" target-harness))
        esc (:escrow tpl)
        pred-id (cond
                  (track-d? spec) :real-cli-session-handshake-v1-pred
                  (track-c? spec) :real-cli-onboarding-v1-pred
                  (track-b? spec) :real-cli-code-fix-v2-pred
                  :else :real-cli-cap-audit-v1-pred)]
    {:bounty/id bid
     :bounty/scenario-id (:scenario/id spec)
     :bounty/requester requester-pubkey
     :bounty/demand-query {:find '[?aid ?pub ?ask]
                           :where [['?c :entity/type :agent/capability]
                                   ['?c :cap/kind cap-kind]
                                   ['?c :cap/revoked? false]
                                   ['?c :cap/harness target-harness]
                                   ['?c :agent/id '?aid]
                                   ['?c :agent/pubkey '?pub]
                                   ['?c :cap/price-ech '?ask]
                                   [(list '<= '?ask max-price)]]}
     :bounty/deliverable-pred {:pred/id pred-id
                               :pred/schema (:pred-schema tpl)
                               :pred/fn (make-deliverable-predicate spec {:workspace-dir workspace-dir})}
     :bounty/escrow {:amount-ech (long (:amount-ech esc))
                     :take-bps (long (:take-bps esc))
                     :expires-epoch (long (max (:expires-epoch esc) (+ (long epoch) 100)))}
     :bounty/require-trace-consent? (boolean (:require-trace-consent? tpl))
     :bounty/trace-scope (:trace-scope tpl)}))

(defn- publish-wire-cap!
  [pub-node buyer-node db subnet-id {:keys [cap-id agent-id kind scope harness model price epoch cap-seq ts-ms]}]
  (let [cap-type (str (namespace kind) "/" (name kind))
        md (cond-> {:cap/scope scope :agent/id agent-id}
             (string? harness) (assoc :cap/harness harness)
             (string? model) (assoc :cap/model model))
        [pub' pub-res] (ds/exec-cmd pub-node
                                    {"cmd" "capability-publish"
                                     "subnet_id" subnet-id
                                     "capability_id" cap-id
                                     "capability_type" cap-type
                                     "price_echo" (long (or price 0))
                                     "burn_floor" 0
                                     "seq" (long (or cap-seq 1))
                                     "metadata" (pr-str md)})
        envs (mapv #(if (= 2 (:v %)) % (assoc % :subnet-id subnet-id)) (hub-common/fx-envelopes pub-res))
        [buyer1 drop-info] (ds/deliver-envelopes-filtered buyer-node envs)
        [buyer2 res-wrap] (ds/exec-cmd buyer1
                                       {"cmd" "capability-resolve"
                                        "subnet_id" subnet-id
                                        "capability_id" cap-id
                                        "provider" (:pubkey pub')})
        _ (when-not (and (true? (hub-common/fx-reply pub-res "ok"))
                         (zero? (:dropped drop-info)))
            (throw (ex-info "Showcase wire capability publish failed"
                            {:cap-id cap-id :pub-res (hub-common/fx-reply pub-res) :drop-info drop-info})))
        proj (bm/project-resolved-capability db (hub-common/fx-reply res-wrap)
                                             {:epoch (long epoch)
                                              :timestamp-ms (long ts-ms)
                                              :expected (cond-> {:cap/id cap-id
                                                                 :agent/pubkey (:pubkey pub')
                                                                 :cap/kind kind
                                                                 :cap/scope scope
                                                                 :cap/subnet-id subnet-id
                                                                 :cap/price-ech (long (or price 0))
                                                                 :cap/burn-floor 0
                                                                 :agent/id agent-id}
                                                          (string? harness) (assoc :cap/harness harness)
                                                          (string? model) (assoc :cap/model model))})]
    (when-not (:ok? proj)
      (throw (ex-info "Showcase project-resolved-capability failed" proj)))
    {:node pub'
     :buyer buyer2
     :db (:db proj)
     :cap-cid (:cap-cid proj)}))

(defn run-real-cli-showcase
  "Executes the complete in-memory Track A or Track B showcase flow for `:pi`, `:omp`,
   `:fx`, `:hermes-agent`, `:opencode`, `:mealy-openrouter`, or `:mealy-einsum`:
   1. Boots ephemeral in-memory Bitecho nodes (zero live payout).
   2. Publishes wire capabilities (`target` consented, `target-noconsent`, and `mock` control).
   3. Runs Datalog eligibility + negative-control probes.
   4. Claims bounty, runs `harness-fn` through `mealy.meta.harness` (scrubbing secrets cleanly),
      signs Trace v3 (`sign-trace-record-v3`), settles strictly in-memory, and probes tamper/replay rejection."
  ([opts] (run-real-cli-showcase (load-showcase-spec) opts))
  ([spec {:keys [harness model workspace-dir harness-fn epoch now-ms verify-workspace? worker-seed]
          :or {harness :pi
               epoch 100
               now-ms 100000
               verify-workspace? true}}]
   (let [profile-cfg (get-in spec [:harness-profiles harness])
         target-harness (or (:cap-harness profile-cfg) (name harness))
         meta-harness-id (if (contains? meta-harness/supported-harnesses harness)
                           harness
                           :mock)
         cap-kind (get-in spec [:bounty/template :cap-kind] :capability/code-review)
         mdl (or model (:scenario/model spec))
         subnet-id (:scenario/subnet-id spec)
         ws-path (or workspace-dir (str "/tmp/hive-showcase-" target-harness))
         pred-ws (when verify-workspace? workspace-dir)
         digests (expected-fixture-digests spec)
         buyer0 (ds/make-in-memory-node :sponsor {:seed (str "showcase-sponsor-" target-harness)
                                                  :subnet-id subnet-id
                                                  :subscribed-subnets #{subnet-id "global"}
                                                  :balance 50000
                                                  :epoch epoch})
         worker0 (ds/make-in-memory-node :worker {:seed (or worker-seed (str "showcase-worker-" target-harness))
                                                  :subnet-id subnet-id
                                                  :subscribed-subnets #{subnet-id "global"}
                                                  :balance 2000
                                                  :epoch epoch})
         nc0 (ds/make-in-memory-node :noconsent {:seed (str "showcase-nc-" target-harness)
                                                 :subnet-id subnet-id
                                                 :subscribed-subnets #{subnet-id "global"}
                                                 :balance 2000
                                                 :epoch epoch})
         mock0 (ds/make-in-memory-node :mock {:seed (str "showcase-mock-" target-harness)
                                              :subnet-id subnet-id
                                              :subscribed-subnets #{subnet-id "global"}
                                              :balance 2000
                                              :epoch epoch})
         bounty (build-showcase-bounty spec {:requester-pubkey (:pubkey buyer0)
                                             :target-harness target-harness
                                             :epoch epoch
                                             :workspace-dir pred-ws})
         bid (:bounty/id bounty)
         db0 (bm/init-capability-db)
         ms0 (bm/init-market-bounty-state)
         ms1 (:state (bm/step-bounty ms0 {:type :create-bounty
                                          :bounty bounty
                                          :current-epoch epoch
                                          :now-ms now-ms} db0))

         ;; Publish consented worker, unconsented control, and mock-harness control over wire envelopes
         p1 (publish-wire-cap! worker0 buyer0 db0 subnet-id
                               {:cap-id (str "work-" target-harness)
                                :agent-id (str "agent-" target-harness)
                                :kind cap-kind
                                :scope :subnet-only
                                :harness target-harness
                                :model mdl
                                :price 800
                                :epoch epoch
                                :cap-seq 1
                                :ts-ms now-ms})
         p2 (publish-wire-cap! (:node p1) (:buyer p1) (:db p1) subnet-id
                               {:cap-id (str "traces-" target-harness)
                                :agent-id (str "agent-" target-harness)
                                :kind :capability/traces
                                :scope :subnet-only
                                :harness target-harness
                                :model mdl
                                :price 0
                                :epoch epoch
                                :cap-seq 2
                                :ts-ms now-ms})
         p3 (publish-wire-cap! nc0 (:buyer p2) (:db p2) subnet-id
                               {:cap-id (str "work-" target-harness "-nc")
                                :agent-id (str "agent-" target-harness "-nc")
                                :kind cap-kind
                                :scope :subnet-only
                                :harness target-harness
                                :model mdl
                                :price 500
                                :epoch epoch
                                :cap-seq 1
                                :ts-ms now-ms})
         p4 (publish-wire-cap! mock0 (:buyer p3) (:db p3) subnet-id
                               {:cap-id "work-mock"
                                :agent-id "agent-mock"
                                :kind cap-kind
                                :scope :public
                                :harness "mock"
                                :model mdl
                                :price 400
                                :epoch epoch
                                :cap-seq 1
                                :ts-ms now-ms})
         p5 (publish-wire-cap! (:node p4) (:buyer p4) (:db p4) subnet-id
                               {:cap-id "traces-mock"
                                :agent-id "agent-mock"
                                :kind :capability/traces
                                :scope :public
                                :harness "mock"
                                :model mdl
                                :price 0
                                :epoch epoch
                                :cap-seq 2
                                :ts-ms now-ms})
         db (:db p5)

         ;; Datalog eligibility check: ONLY consented target-harness agent matches
         elig (bm/query-eligible-agents db (:bounty/demand-query bounty)
                                        {:require-trace-consent? true
                                         :trace-scope :subnet-only
                                         :now-ms (+ now-ms 1000)})

         ;; Negative controls on claim & unconsented trace collection
         nc-claim (bm/step-bounty ms1 {:type :claim-bounty
                                       :bounty-id bid
                                       :claimant-pubkey (:pubkey nc0)
                                       :current-epoch epoch
                                       :now-ms (+ now-ms 1000)} db)
         mock-claim (bm/step-bounty ms1 {:type :claim-bounty
                                         :bounty-id bid
                                         :claimant-pubkey (:pubkey mock0)
                                         :current-epoch epoch
                                         :now-ms (+ now-ms 1000)} db)
         nc-meta (meta-harness/run-meta-scenario
                  {:scenario-id (:scenario/id spec)
                   :harness meta-harness-id
                   :model mdl
                   :initial-prompt (:scenario/initial-prompt spec)
                   :workspace-path ws-path
                   :max-steps 2
                   :fix-point-predicate #(boolean (:done? %))}
                  {:agent-id (str "agent-" target-harness "-nc")
                   :capabilities #{{:id cap-kind :scope :subnet-only}}}
                  (fn [{:keys [state]}]
                    {:ok? true
                     :state (assoc state :done? true)
                     :deliverable {:done true}
                     :trace-events [{:kind :tool-call :payload {:tool "bash" :cmd "echo"} :ts-ms (+ now-ms 1001)}]}))

         ;; Positive claim & scenario execution (with recursive secret scrubbing BEFORE hashing)
         claim-res (bm/step-bounty ms1 {:type :claim-bounty
                                        :bounty-id bid
                                        :claimant-pubkey (:pubkey worker0)
                                        :current-epoch epoch
                                        :now-ms (+ now-ms 1000)} db)
         _ (when-not (:ok? claim-res)
             (throw (ex-info "Consented showcase worker failed to claim bounty" claim-res)))
         ms2 (:state claim-res)
         safe-harness-fn (fn [arg]
                           (let [r (harness-fn arg)]
                             (cond-> r
                               (contains? r :trace-events) (update :trace-events mx/scrub-trace-secrets)
                               (contains? r :deliverable) (update :deliverable mx/scrub-trace-secrets))))
         worker-meta (meta-harness/run-meta-scenario
                      {:scenario-id (:scenario/id spec)
                       :harness meta-harness-id
                       :model mdl
                       :initial-prompt (mx/scrub-trace-secrets (:scenario/initial-prompt spec))
                       :workspace-path ws-path
                       :max-steps (:scenario/max-steps spec)
                       :fix-point-predicate (fn [st]
                                              (true? (:ok? ((:pred/fn (:bounty/deliverable-pred bounty)) st))))}
                      {:agent-id (str "agent-" target-harness)
                       :capabilities #{{:id :capability/traces :scope :subnet-only :subnet-id subnet-id}
                                       {:id cap-kind :scope :subnet-only}}}
                      safe-harness-fn)
         _ (when-not (= :passed (:outcome worker-meta))
             (throw (ex-info "Showcase harness scenario did not reach fix-point" worker-meta)))
         trace-head (get-in worker-meta [:trace :head-hash])
         trace-events (vec (get-in worker-meta [:trace :events]))
         summed-reasoning (reduce (fn [acc ev]
                                    (+ acc (long (or (get-in ev [:payload :thinking-tokens])
                                                     (get-in ev [:payload :reasoning-tokens])
                                                     (get-in ev [:payload :usage :reasoning])
                                                     (get-in ev [:payload :usage :thinkingTokens])
                                                     0))))
                                  0
                                  trace-events)
         thinking-tokens (long (or (:thinking-tokens (:state worker-meta)) summed-reasoning))
         tool-calls (vec (map-indexed
                          (fn [idx ev]
                            {:seq (inc idx)
                             :tool (str (get-in ev [:payload :tool] (name (:kind ev))))
                             :args (pr-str (:payload ev))
                             :exit-code (long (get-in ev [:payload :exit-code] 0))
                             :duration-ms (long (get-in ev [:payload :duration-ms] 10))
                             :output-sha256 (cas/sha256-str (pr-str ev))})
                          (filter #(= :tool-call (:kind %)) trace-events)))
         trace-v3-res (bm/build-trace-record-v3
                       db
                       {:scenario-id (:scenario/id spec)
                        :bounty-id bid
                        :actor-id (str "agent-" target-harness)
                        :actor-pubkey (:pubkey worker0)
                        :trace-scope :subnet-only
                        :harness target-harness
                        :model mdl
                        :prompt (mx/scrub-trace-secrets (:scenario/initial-prompt spec))
                        :thinking-tokens thinking-tokens
                        :tool-calls tool-calls
                        :events trace-events
                        :deliverable-cid trace-head
                        :timestamp-ms (+ now-ms 2000)
                        :private-key (:privkey worker0)})
         _ (when-not (:ok? trace-v3-res)
             (throw (ex-info "Showcase Trace v3 build/sign failed" trace-v3-res)))
         trace-v3 (:trace trace-v3-res)
         deliverable (mx/scrub-trace-secrets (assoc (:deliverable worker-meta) :trace-head-hash trace-head))
         settle-res (bm/step-bounty ms2 {:type :submit-deliverable
                                         :bounty-id bid
                                         :claimant-pubkey (:pubkey worker0)
                                         :deliverable deliverable
                                         :traces [trace-v3]
                                         :current-epoch (+ epoch 1)
                                         :now-ms (+ now-ms 3000)} db)
         _ (when-not (:ok? settle-res)
             (throw (ex-info "Showcase in-memory settlement failed" settle-res)))

         ;; Negative controls on Trace v3 tamper & replay
         tamper-res (bm/verify-trace-record-v3
                     db
                     (assoc trace-v3 :trace/tool-calls [{:seq 1 :tool "tampered"}])
                     {:bounty-id bid
                      :actor-pubkey (:pubkey worker0)
                      :required-scope :subnet-only
                      :expected-scenario-id (:scenario/id spec)
                      :now-ms (+ now-ms 3000)})
         replay-res (let [ms-settled (:state settle-res)
                          b2 (build-showcase-bounty spec {:bounty-id (str bid "-replay")
                                                          :requester-pubkey (:pubkey buyer0)
                                                          :target-harness target-harness
                                                          :epoch epoch
                                                          :workspace-dir pred-ws})
                          s1 (:state (bm/step-bounty ms-settled {:type :create-bounty
                                                                 :bounty b2
                                                                 :current-epoch (+ epoch 1)
                                                                 :now-ms (+ now-ms 3000)} db))
                          s2 (:state (bm/step-bounty s1 {:type :claim-bounty
                                                         :bounty-id (:bounty/id b2)
                                                         :claimant-pubkey (:pubkey worker0)
                                                         :current-epoch epoch
                                                         :now-ms (+ now-ms 3000)} db))
                          replay-tr (:trace (bm/build-trace-record-v3
                                             db
                                             {:scenario-id (:scenario/id spec)
                                              :bounty-id (:bounty/id b2)
                                              :actor-id (str "agent-" target-harness)
                                              :actor-pubkey (:pubkey worker0)
                                              :trace-scope :subnet-only
                                              :harness target-harness
                                              :model mdl
                                              :prompt (mx/scrub-trace-secrets (:scenario/initial-prompt spec))
                                              :thinking-tokens thinking-tokens
                                              :tool-calls tool-calls
                                              :events trace-events
                                              :deliverable-cid trace-head
                                              :timestamp-ms (+ now-ms 3500)
                                              :private-key (:privkey worker0)}))]
                      (bm/step-bounty s2 {:type :submit-deliverable
                                          :bounty-id (:bounty/id b2)
                                          :claimant-pubkey (:pubkey worker0)
                                          :deliverable deliverable
                                          :traces [replay-tr]
                                          :current-epoch (+ epoch 2)
                                          :now-ms (+ now-ms 4000)} db))
         exported-bounty (some-> (get-in settle-res [:state :bounties bid])
                                 (update :bounty/deliverable-pred dissoc :pred/fn))
         track-c-ms (when (track-c? spec)
                      (mx/evaluate-track-c-milestones deliverable trace-v3))
         track-d-ms (when (track-d? spec)
                      (mx/evaluate-track-d-milestones deliverable trace-v3))]
     (cond-> {:ok? true
              :track (cond
                       (track-d? spec) :track-d
                       (track-c? spec) :track-c
                       (track-b? spec) :track-b
                       :else :track-a)
              :harness harness
              :cap-harness target-harness
              :scenario-id (:scenario/id spec)
              :bounty-id bid
              :digests digests
              :eligible-agents (mapv :agent/id (:eligible elig))
              :negative-controls {:unconsented-claim-error (:error nc-claim)
                                  :mock-claim-error (:error mock-claim)
                                  :unconsented-trace-events (get-in nc-meta [:trace :events])
                                  :unconsented-dropped-no-consent (get-in nc-meta [:trace :dropped-no-consent])
                                  :tamper-error (:error tamper-res)
                                  :replay-error (:error replay-res)}
              :trace-v3 trace-v3
              :deliverable deliverable
              :settled-totals (get-in settle-res [:state :totals])
              :bounty-record exported-bounty}
       track-c-ms (merge track-c-ms)
       track-d-ms (merge track-d-ms)))))
