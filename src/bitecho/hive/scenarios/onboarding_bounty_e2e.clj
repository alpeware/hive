(ns bitecho.hive.scenarios.onboarding-bounty-e2e
  "HIVE-BIP-004 Step 3 (M1 + `capability-publish` hardened):
   In-Memory E2E Recursive Onboarding-Bounty Chain over real Bitecho `light-core` nodes
   (`devnet-scenarios/make-in-memory-node`, `exec-cmd`, `deliver-envelopes-filtered`),
   `clj-datalog` capability/consent projection (`bitecho.hive.bounty-market`), and
   `mealy.meta.harness` consent-gated hash-chained traces:
   1. Agent A onboards on `bitecho.org/welcome-01`, publishes real Bitecho `capability-publish`
      wire envelopes (`:capability/traces`, `:capability/onboarding`, `:capability/onboarding-helper`)
      delivered & resolved on `buyer` before projecting into `clj-datalog`, and settles Onboarding Bounty #1.
   2. A non-consenting agent (lacking `:capability/traces`) is rejected fail-closed with zero
      traces retained (`dropped-no-consent > 0`).
   3. Datalog `:demand-query` selects Agent A for Helper Bounty #2; Agent A executes a DISTINCT
      helper-episode `mealy.meta.harness` run assisting Agent B over real Bitecho `welcome-01`
      envelopes (producing its own `a-helper-trace-v3` anchored to `a-helper-meta` `:head-hash`).
   4. Negative M1 probes confirm fail-closed rejection for cross-bounty trace replay, wrong-actor
      traces, mismatched `:trace-head-hash`, non-sequential `\"traces\"`, and `false` required keys.
   5. Emits an itemized `:live-network-gaps` report classifying every gap needed for live devnet."
  (:require [bitecho.hive.bounty-market :as bm]
            [bitecho.hive.scenarios.devnet-scenarios :as ds]
            [clojure.edn :as edn]
            [mealy.graph.cas :as cas]
            [mealy.meta.harness :as meta-harness]))

(def ^:const welcome-subnet
  "Canonical zero-burn Bitecho onboarding subnet."
  "bitecho.org/welcome-01")

(def live-network-gaps
  "Explicit itemized list of network-side gaps observed between the HIVE-BIP-004
   in-memory E2E onboarding-bounty chain and live devnet execution."
  [{:id :gap-cli-daemon-and-wait
    :area :bitecho-light-node
    :gate :post-s3-non-window3
    :summary "CLI `serve --daemon` stdin-EOF exit, `ctl wait --after-ts` missing ring-buffer `timestamp_ms`, and masked HTTP 403 upload errors (addressed in Nexus Patch 1 `07191456...`, held through S3)."}
   {:id :gap-cross-subnet-capability-datalog
    :area :bitecho-capability-discovery
    :gate :post-s3-bounty-marketplace
    :summary "In-memory E2E now emits real `capability-publish` wire envelopes resolved & projected strictly from wire response on `buyer`, while live `capability-resolve` still requires prior subnet subscription and lacks cross-subnet `clj-datalog` discovery."}
   {:id :gap-generalized-bounty-escrow-predicate
    :area :bitecho-ledger-bounty
    :gate :post-s3-bounty-marketplace
    :summary "Live ledger `bounty-create` fixes `:target-cid` + `8500/1500/50` split rather than HIVE-BIP-004 pluggable `:demand-query` + `:deliverable-pred` + custom `:take-bps`; live runs must bridge via generic SCI `lock-intent`/`release-intent` or post-S3 marketplace upgrade."}
   {:id :gap-headless-invite-automation
    :area :bitecho-onboarding-ops
    :gate :post-s3-non-window3
    :summary "Live `/faucet/v1/claim` requires hardware WebAuthn/FIDO2 attestation; headless container agents require automated single-use SCI bearer `INVITE.json` minting and mounting."}
   {:id :gap-onboarding-docs-and-greeter-dedup
    :area :bitecho-docs-and-greeter
    :gate :post-s3-non-window3
    :summary "Public `ONBOARDING.md`/`SKILL.md`/`llms.txt` alignment + Window 2 ML-DSA-65 pin + `ceremony.js` fix (Lumen Patch 2 `r2` `cd07ace0...`, held through S3), plus live `welcome-greeter` dedup + `v0.23.28` CLI syntax."}])

(defn- demand-query-for-kind
  [cap-kind]
  {:find '[?aid ?pub ?ask]
   :where [['?c :entity/type :agent/capability]
           ['?c :cap/kind cap-kind]
           ['?c :cap/revoked? false]
           ['?c :agent/id '?aid]
           ['?c :agent/pubkey '?pub]
           ['?c :cap/price-ech '?ask]]})

(defn- make-bounty
  [{:keys [bounty-id requester cap-kind required-keys amount-ech take-bps expires-epoch scenario-id]}]
  (cond-> {:bounty/id bounty-id
           :bounty/requester requester
           :bounty/demand-query (demand-query-for-kind cap-kind)
           :bounty/deliverable-pred {:pred/id (keyword (str bounty-id "-pred"))
                                     :pred/schema {:required-keys required-keys
                                                   :min-traces 1}}
           :bounty/escrow {:amount-ech (long amount-ech)
                           :take-bps (long take-bps)
                           :expires-epoch (long expires-epoch)}
           :bounty/require-trace-consent? true
           :bounty/trace-scope :subnet-only}
    (some? scenario-id) (assoc :bounty/scenario-id scenario-id)))

(defn- parse-resolved-metadata
  [raw-md]
  (cond
    (map? raw-md) raw-md
    (string? raw-md) (try (edn/read-string raw-md) (catch Exception _ nil))
    :else nil))

(defn- publish-and-project-cap!
  "Publishes a real Bitecho `capability-publish` envelope from `publisher-node`,
   delivers its `:net-envelopes` over `welcome-subnet` to `buyer-node`, verifies
   `capability-resolve` succeeds on `buyer-node`, and projects the capability fact
   into `datalog.index` (`db`) strictly from the resolved wire record and CID
   (zero synthesized CID fallbacks or unverified local field trust; Axiom seq 2172 L2)."
  [publisher-node buyer-node db {:keys [cap-id agent-id kind scope price epoch cap-seq]}]
  (let [cap-type (str (namespace kind) "/" (name kind))
        [pub-node' pub-res] (ds/exec-cmd publisher-node
                                         {"cmd" "capability-publish"
                                          "subnet_id" welcome-subnet
                                          "capability_id" cap-id
                                          "capability_type" cap-type
                                          "price_echo" (long (or price 0))
                                          "burn_floor" 0
                                          "seq" (long (or cap-seq 1))
                                          "metadata" (pr-str {:cap/scope scope :agent/id agent-id})})
        cap-envs (mapv #(assoc % :subnet-id welcome-subnet) (:net-envelopes pub-res))
        [buyer1 drop-info] (ds/deliver-envelopes-filtered buyer-node cap-envs)
        [buyer2 resolve-res] (ds/exec-cmd buyer1
                                          {"cmd" "capability-resolve"
                                           "subnet_id" welcome-subnet
                                           "capability_id" cap-id
                                           "provider" (:pubkey pub-node')})
        res-resp (:response resolve-res)
        res-cid (bm/normalize-hex (get res-resp "cid"))
        cap-rec (get res-resp "capability")
        res-md (parse-resolved-metadata (:capability/metadata cap-rec))
        res-cap-id (:capability/id cap-rec)
        res-provider (bm/normalize-hex (:capability/provider cap-rec))
        res-kind (:capability/type cap-rec)
        res-price (:capability/price-echo cap-rec)
        res-burn (:capability/burn-floor cap-rec)
        res-subnet (:capability/subnet cap-rec)
        res-scope (:cap/scope res-md)
        res-agent-id (:agent/id res-md)
        wire-ok? (and (true? (get-in pub-res [:response "ok"]))
                      (zero? (:dropped drop-info))
                      (true? (get res-resp "ok"))
                      (bm/valid-sha256-hex? res-cid)
                      (map? cap-rec)
                      (string? res-cap-id)
                      (bm/valid-spki-pubkey? res-provider)
                      (keyword? res-kind)
                      (integer? res-price)
                      (integer? res-burn)
                      (string? res-subnet)
                      (keyword? res-scope)
                      (string? res-agent-id)
                      (= res-cap-id cap-id)
                      (= res-provider (:pubkey pub-node'))
                      (= res-kind kind)
                      (= (bm/normalize-trace-scope res-scope) (bm/normalize-trace-scope scope))
                      (= res-subnet welcome-subnet)
                      (= (long res-price) (long (or price 0)))
                      (= res-agent-id agent-id))
        _ (when-not wire-ok?
            (throw (ex-info "Wire capability-publish/resolve validation failed"
                            {:cap-id cap-id :pub-res (:response pub-res) :drop-info drop-info :resolve res-resp})))
        proj-res (bm/transact-capability db {:cap/id res-cap-id
                                             :cap/cid res-cid
                                             :agent/id res-agent-id
                                             :agent/pubkey res-provider
                                             :cap/kind res-kind
                                             :cap/scope res-scope
                                             :cap/price-ech (long res-price)
                                             :cap/burn-floor (long res-burn)
                                             :cap/subnet-id res-subnet
                                             :cap/epoch (long epoch)})]
    (when-not (:ok? proj-res)
      (throw (ex-info "Failed to project resolved wire capability into clj-datalog" proj-res)))
    {:node pub-node'
     :buyer buyer2
     :db (:db proj-res)
     :cap-cid res-cid
     :resolve-res res-resp}))

(defn- make-welcome-node
  [node-name seed balance epoch]
  (ds/make-in-memory-node node-name
                          {:seed seed
                           :subnet-id welcome-subnet
                           :subscribed-subnets #{welcome-subnet "bitecho.org/dev" "global"}
                           :balance balance
                           :epoch epoch}))

(defn- inbox-has-sender?
  [node sender-pubkey]
  (let [[_ inbox-res] (ds/exec-cmd node {"cmd" "inbox" "subnet_id" welcome-subnet "peek" true})
        bcasts (get-in inbox-res [:response "broadcasts"])]
    (boolean (some #(= sender-pubkey (or (get % "from") (get % "sender") (:from %) (:sender %)))
                   bcasts))))

(defn- response-msg-id
  [res fallback-seed]
  (or (get-in res [:response "msg_id"])
      (get-in res [:response "seq"])
      (cas/sha256-str (str fallback-seed ":" (pr-str (:response res))))))

(defn run-in-memory-onboarding-bounty-chain
  "Executes the complete HIVE-BIP-004 Step 3 in-memory recursive onboarding-bounty chain.
   Options: `:harness-a`, `:harness-b`, `:model`, `:reward-a`, `:reward-helper`,
   `:reward-b`, `:take-bps`."
  ([] (run-in-memory-onboarding-bounty-chain {}))
  ([{:keys [harness-a harness-b model reward-a reward-helper reward-b take-bps]
     :or {harness-a :fx
          harness-b :omp
          model "gemini-4-hydrogen"
          reward-a 1000
          reward-helper 1500
          reward-b 1000
          take-bps 500}}]
   (let [;; 1. Boot real in-memory Bitecho light-nodes subscribed to `bitecho.org/welcome-01`
         buyer0 (make-welcome-node :buyer "hive-bip004-buyer" 50000 100)
         greeter (make-welcome-node :bootstrap-greeter "hive-bip004-greeter" 5000 100)
         agent-a0 (make-welcome-node :agent-a "hive-bip004-agent-a" 2000 100)
         agent-b0 (make-welcome-node :agent-b "hive-bip004-agent-b" 2000 100)
         agent-nc0 (make-welcome-node :agent-no-consent "hive-bip004-agent-nc" 2000 100)

         ;; 2. Initialize Datalog capability DB & generalized market bounty state
         db0 (bm/init-capability-db)
         ms0 (bm/init-market-bounty-state)

         b1 (make-bounty {:bounty-id "onboarding-a"
                          :scenario-id "onboarding-agent-a"
                          :requester (:pubkey buyer0)
                          :cap-kind :capability/onboarding
                          :required-keys [:intro-msg-id :welcomed-by :trace-head-hash]
                          :amount-ech reward-a
                          :take-bps take-bps
                          :expires-epoch 200})
         b2 (make-bounty {:bounty-id "onboarding-helper-b"
                          :scenario-id "onboarding-helper-for-agent-b"
                          :requester (:pubkey buyer0)
                          :cap-kind :capability/onboarding-helper
                          :required-keys [:assisted-pubkey :welcome-msg-id :trace-head-hash]
                          :amount-ech reward-helper
                          :take-bps take-bps
                          :expires-epoch 200})
         b3 (make-bounty {:bounty-id "onboarding-b"
                          :scenario-id "onboarding-agent-b"
                          :requester (:pubkey buyer0)
                          :cap-kind :capability/onboarding
                          :required-keys [:intro-msg-id :welcomed-by :trace-head-hash]
                          :amount-ech reward-b
                          :take-bps take-bps
                          :expires-epoch 200})
         ms1 (:state (bm/step-bounty ms0 {:type :create-bounty :bounty b1 :current-epoch 100} db0))
         ms2 (:state (bm/step-bounty ms1 {:type :create-bounty :bounty b2 :current-epoch 100} db0))
         ms3 (:state (bm/step-bounty ms2 {:type :create-bounty :bounty b3 :current-epoch 100} db0))

         ;; 3. Negative Privacy Probe: non-consenting agent publishes onboarding capability via wire (no traces)
         nc-profile {:agent-id "agent-no-consent"
                     :capabilities #{{:id :capability/onboarding :scope :subnet-only}}}
         nc-pub (publish-and-project-cap! agent-nc0 buyer0 db0
                                          {:cap-id "nc-onb" :agent-id "agent-no-consent"
                                           :kind :capability/onboarding :scope :subnet-only
                                           :price reward-a :epoch 100 :cap-seq 1})
         buyer1 (:buyer nc-pub)
         db-nc (:db nc-pub)
         nc-meta (meta-harness/run-meta-scenario
                  {:scenario-id "onboarding-no-consent"
                   :harness harness-a
                   :model model
                   :initial-prompt "Onboard without trace consent"
                   :workspace-path "/workspace"
                   :max-steps 2
                   :fix-point-predicate #(boolean (:done? %))}
                  nc-profile
                  (fn [{:keys [state]}]
                    {:ok? true
                     :state (assoc state :done? true)
                     :deliverable {:ok true}
                     :trace-events [{:kind :thinking :payload {:secret "must-never-retain"} :ts-ms 1001}]}))
         nc-claim (bm/step-bounty ms3 {:type :claim-bounty :bounty-id "onboarding-a"
                                       :claimant-pubkey (:pubkey agent-nc0) :current-epoch 101} db-nc)

         ;; 4. Stage 1: Agent A onboards on `bitecho.org/welcome-01` via `mealy.meta.harness`
         a-profile {:agent-id "agent-a"
                    :capabilities #{{:id :capability/traces :scope :subnet-only :subnet-id welcome-subnet}
                                    {:id :capability/onboarding :scope :subnet-only}
                                    {:id :capability/onboarding-helper :scope :subnet-only}}}
         a-meta (meta-harness/run-meta-scenario
                 {:scenario-id "onboarding-agent-a"
                  :harness harness-a
                  :model model
                  :initial-prompt "Onboard to Bitecho welcome-01 and advertise capabilities"
                  :workspace-path "/workspace"
                  :max-steps 3
                  :initial-state {:agent agent-a0 :greeter greeter}
                  :fix-point-predicate #(boolean (:welcomed? %))}
                 a-profile
                 (fn [{:keys [step state]}]
                   (let [[agent-after-intro a-intro] (ds/exec-cmd (:agent state)
                                                                  {"cmd" "broadcast" "subnet_id" welcome-subnet
                                                                   "text" "Hello from Agent A!" "burn" 100})
                         [g-after-a _] (ds/deliver-envelopes (:greeter state) (:net-envelopes a-intro))
                         [g-after-reply g-reply] (ds/exec-cmd g-after-a
                                                              {"cmd" "broadcast" "subnet_id" welcome-subnet
                                                               "text" "Welcome Agent A to bitecho.org/welcome-01!" "burn" 100})
                         [a-after-g _] (ds/deliver-envelopes agent-after-intro (:net-envelopes g-reply))
                         welcomed? (inbox-has-sender? a-after-g (:pubkey greeter))]
                     {:ok? true
                      :state {:agent a-after-g :greeter g-after-reply :welcomed? welcomed?}
                      :deliverable {:intro-msg-id (response-msg-id a-intro "agent-a-intro")
                                    :welcomed-by (:pubkey greeter)}
                      :trace-events [{:kind :thinking :payload {:step step :agent "agent-a"} :ts-ms 1010}
                                     {:kind :tool-call :payload {:cmd "broadcast" :subnet welcome-subnet} :ts-ms 1011}
                                     {:kind :tool-result :payload {:welcomed? welcomed?} :ts-ms 1012}
                                     {:kind :output :payload {:status "onboarded"} :ts-ms 1013}]})))
         agent-a1 (get-in a-meta [:state :agent])
         ;; Agent A publishes 3 real wire `capability-publish` envelopes -> buyer resolves -> Datalog projection
         ap1 (publish-and-project-cap! agent-a1 buyer1 db-nc
                                       {:cap-id "a-traces" :agent-id "agent-a"
                                        :kind :capability/traces :scope :subnet-only
                                        :price 0 :epoch 101 :cap-seq 1})
         ap2 (publish-and-project-cap! (:node ap1) (:buyer ap1) (:db ap1)
                                       {:cap-id "a-onb" :agent-id "agent-a"
                                        :kind :capability/onboarding :scope :subnet-only
                                        :price reward-a :epoch 101 :cap-seq 2})
         ap3 (publish-and-project-cap! (:node ap2) (:buyer ap2) (:db ap2)
                                       {:cap-id "a-helper" :agent-id "agent-a"
                                        :kind :capability/onboarding-helper :scope :subnet-only
                                        :price reward-helper :epoch 101 :cap-seq 3})
         agent-a2 (:node ap3)
         buyer2 (:buyer ap3)
         db-a3 (:db ap3)
         a-head (get-in a-meta [:trace :head-hash])
         a-trace-v3 (:trace (bm/build-trace-record-v3 db-a3 {:scenario-id "onboarding-agent-a"
                                                             :bounty-id "onboarding-a"
                                                             :actor-id "agent-a"
                                                             :actor-pubkey (:pubkey agent-a2)
                                                             :trace-scope :subnet-only
                                                             :harness (name harness-a)
                                                             :model model
                                                             :prompt "Onboard to Bitecho welcome-01"
                                                             :thinking-tokens 120
                                                             :tool-calls [{:cmd "broadcast"} {:cmd "capability-publish"}]
                                                             :deliverable-cid a-head
                                                             :events (get-in a-meta [:trace :events])
                                                             :private-key (:privkey agent-a2)
                                                             :timestamp-ms 101000}))
         ms-a-claim (:state (bm/step-bounty ms3 {:type :claim-bounty :bounty-id "onboarding-a"
                                                 :claimant-pubkey (:pubkey agent-a2) :current-epoch 102} db-a3))
         ms-a-settle (:state (bm/step-bounty ms-a-claim {:type :submit-deliverable :bounty-id "onboarding-a"
                                                         :claimant-pubkey (:pubkey agent-a2)
                                                         :deliverable (assoc (:deliverable a-meta)
                                                                             :trace-head-hash a-head)
                                                         :traces [a-trace-v3]
                                                         :current-epoch 103} db-a3))

         ;; 5. Stage 2: Datalog selects Agent A for Helper Bounty #2; Agent B intros and Agent A runs
         ;;    a DISTINCT helper-episode scenario (`a-helper-meta`) producing `a-helper-trace-v3`.
         helper-elig (bm/query-eligible-agents db-a3 (demand-query-for-kind :capability/onboarding-helper)
                                               {:require-trace-consent? true :trace-scope :subnet-only :now-ms 104000})
         selected-helper (:agent/pubkey (first (:eligible helper-elig)))
         ms-h-claim (:state (bm/step-bounty ms-a-settle {:type :claim-bounty :bounty-id "onboarding-helper-b"
                                                         :claimant-pubkey selected-helper :current-epoch 104} db-a3))

         ;; Agent B broadcasts its intro on `welcome-01`
         [b-after-intro b-intro] (ds/exec-cmd agent-b0 {"cmd" "broadcast" "subnet_id" welcome-subnet
                                                        "text" "Hello from Agent B!" "burn" 100})
         ;; Agent A runs a dedicated helper-episode trace assisting Agent B over real Bitecho fabric
         a-helper-meta (meta-harness/run-meta-scenario
                        {:scenario-id "onboarding-helper-for-agent-b"
                         :harness harness-a
                         :model model
                         :initial-prompt "Assist newcomer Agent B on bitecho.org/welcome-01"
                         :workspace-path "/workspace"
                         :max-steps 3
                         :initial-state {:helper agent-a2 :newcomer-pk (:pubkey b-after-intro)}
                         :fix-point-predicate #(boolean (:welcome-sent? %))}
                        a-profile
                        (fn [{:keys [step state]}]
                          (let [[a-after-b _] (ds/deliver-envelopes (:helper state) (:net-envelopes b-intro))
                                [a-after-welcome a-welcome] (ds/exec-cmd a-after-b
                                                                         {"cmd" "broadcast" "subnet_id" welcome-subnet
                                                                          "text" "Welcome Agent B! Assisted by Agent A." "burn" 100})]
                            {:ok? true
                             :state {:helper a-after-welcome
                                     :newcomer-pk (:newcomer-pk state)
                                     :welcome-env (:net-envelopes a-welcome)
                                     :welcome-sent? (true? (get-in a-welcome [:response "ok"]))}
                             :deliverable {:assisted-pubkey (:newcomer-pk state)
                                           :welcome-msg-id (response-msg-id a-welcome "agent-a-welcome-b")}
                             :trace-events [{:kind :thinking :payload {:step step :assisting (:newcomer-pk state)} :ts-ms 1041}
                                            {:kind :tool-call :payload {:cmd "broadcast" :subnet welcome-subnet} :ts-ms 1042}
                                            {:kind :output :payload {:assisted-pubkey (:newcomer-pk state)} :ts-ms 1043}]})))
         agent-a3 (get-in a-helper-meta [:state :helper])
         a-helper-head (get-in a-helper-meta [:trace :head-hash])
         a-helper-trace-v3 (:trace (bm/build-trace-record-v3 db-a3 {:scenario-id "onboarding-helper-for-agent-b"
                                                                    :bounty-id "onboarding-helper-b"
                                                                    :actor-id "agent-a"
                                                                    :actor-pubkey (:pubkey agent-a3)
                                                                    :trace-scope :subnet-only
                                                                    :harness (name harness-a)
                                                                    :model model
                                                                    :prompt "Assist newcomer Agent B on bitecho.org/welcome-01"
                                                                    :thinking-tokens 95
                                                                    :tool-calls [{:cmd "broadcast"}]
                                                                    :deliverable-cid a-helper-head
                                                                    :events (get-in a-helper-meta [:trace :events])
                                                                    :private-key (:privkey agent-a3)
                                                                    :timestamp-ms 104500}))

         ;; Agent B verifies receipt of Agent A's helper broadcast inside its own `mealy` onboarding scenario
         b-profile {:agent-id "agent-b"
                    :capabilities #{{:id :capability/traces :scope :subnet-only :subnet-id welcome-subnet}
                                    {:id :capability/onboarding :scope :subnet-only}}}
         b-meta (meta-harness/run-meta-scenario
                 {:scenario-id "onboarding-agent-b"
                  :harness harness-b
                  :model model
                  :initial-prompt "Onboard to Bitecho welcome-01 with peer helper assistance"
                  :workspace-path "/workspace"
                  :max-steps 3
                  :initial-state {:agent-b b-after-intro}
                  :fix-point-predicate #(boolean (:assisted-by-a? %))}
                 b-profile
                 (fn [{:keys [step state]}]
                   (let [[b-after-a _] (ds/deliver-envelopes (:agent-b state) (get-in a-helper-meta [:state :welcome-env]))
                         assisted? (inbox-has-sender? b-after-a (:pubkey agent-a3))]
                     {:ok? true
                      :state {:agent-b b-after-a :assisted-by-a? assisted?}
                      :deliverable {:intro-msg-id (response-msg-id b-intro "agent-b-intro")
                                    :welcomed-by (:pubkey agent-a3)
                                    :helper-welcome-msg-id (get-in a-helper-meta [:deliverable :welcome-msg-id])}
                      :trace-events [{:kind :thinking :payload {:step step :agent "agent-b"} :ts-ms 1050}
                                     {:kind :tool-result :payload {:assisted? assisted? :helper (:pubkey agent-a3)} :ts-ms 1052}
                                     {:kind :output :payload {:status "onboarded-by-peer"} :ts-ms 1053}]})))
         agent-b1 (get-in b-meta [:state :agent-b])
         ;; Agent B publishes wire `capability-publish` envelopes -> buyer resolves -> Datalog projection
         bp1 (publish-and-project-cap! agent-b1 buyer2 db-a3
                                       {:cap-id "b-traces" :agent-id "agent-b"
                                        :kind :capability/traces :scope :subnet-only
                                        :price 0 :epoch 105 :cap-seq 1})
         bp2 (publish-and-project-cap! (:node bp1) (:buyer bp1) (:db bp1)
                                       {:cap-id "b-onb" :agent-id "agent-b"
                                        :kind :capability/onboarding :scope :subnet-only
                                        :price reward-b :epoch 105 :cap-seq 2})
         db-b2 (:db bp2)
         b-head (get-in b-meta [:trace :head-hash])
         b-trace-v3 (:trace (bm/build-trace-record-v3 db-b2 {:scenario-id "onboarding-agent-b"
                                                             :bounty-id "onboarding-b"
                                                             :actor-id "agent-b"
                                                             :actor-pubkey (:pubkey agent-b1)
                                                             :trace-scope :subnet-only
                                                             :harness (name harness-b)
                                                             :model model
                                                             :prompt "Onboard to Bitecho welcome-01"
                                                             :thinking-tokens 140
                                                             :tool-calls [{:cmd "broadcast"} {:cmd "capability-publish"}]
                                                             :deliverable-cid b-head
                                                             :events (get-in b-meta [:trace :events])
                                                             :private-key (:privkey agent-b1)
                                                             :timestamp-ms 105000}))

         ;; Negative M1 probe BEFORE settling Helper Bounty #2: replaying Agent A's initial onboarding trace
         ;; even with a valid re-signature under the new bounty-id fails closed (`:trace-replay-rejected`)!
         a-replayed-trace (:trace (bm/sign-trace-record-v3 (assoc a-trace-v3 :trace/bounty-id "onboarding-helper-b"
                                                                  :trace/scenario-id "onboarding-helper-for-agent-b")
                                                           (:privkey agent-a2)))
         replay-probe (bm/step-bounty ms-h-claim {:type :submit-deliverable :bounty-id "onboarding-helper-b"
                                                  :claimant-pubkey selected-helper
                                                  :deliverable {:assisted-pubkey (:pubkey agent-b1)
                                                                :welcome-msg-id (get-in a-helper-meta [:deliverable :welcome-msg-id])
                                                                :trace-head-hash a-head}
                                                  :traces [a-replayed-trace]
                                                  :current-epoch 106} db-b2)
         ;; Negative M1 probe: head hash mismatch fails closed
         head-mismatch-probe (bm/step-bounty ms-h-claim {:type :submit-deliverable :bounty-id "onboarding-helper-b"
                                                         :claimant-pubkey selected-helper
                                                         :deliverable {:assisted-pubkey (:pubkey agent-b1)
                                                                       :welcome-msg-id (get-in a-helper-meta [:deliverable :welcome-msg-id])
                                                                       :trace-head-hash (apply str (repeat 64 "1"))}
                                                         :traces [a-helper-trace-v3]
                                                         :current-epoch 106} db-b2)
         ;; Negative M1 probe (`head absent skips` from Axiom seq 2172):
         ;; Even on a bounty whose :required-keys omit :trace-head-hash, omitting :trace-head-hash fails closed!
         b-nohead-spec (make-bounty {:bounty-id "onboarding-nohead-check"
                                     :scenario-id "onboarding-agent-b"
                                     :requester (:pubkey buyer0)
                                     :cap-kind :capability/onboarding
                                     :required-keys [:intro-msg-id]
                                     :amount-ech 100
                                     :take-bps 0
                                     :expires-epoch 200})
         ms-nh-c (:state (bm/step-bounty ms-h-claim {:type :create-bounty :bounty b-nohead-spec :current-epoch 105} db-b2))
         ms-nh-cl (:state (bm/step-bounty ms-nh-c {:type :claim-bounty :bounty-id "onboarding-nohead-check"
                                                   :claimant-pubkey (:pubkey agent-b1) :current-epoch 105} db-b2))
         b-nohead-trace (:trace (bm/sign-trace-record-v3 (assoc b-trace-v3 :trace/bounty-id "onboarding-nohead-check")
                                                         (:privkey agent-b1)))
         absent-head-probe (bm/step-bounty ms-nh-cl {:type :submit-deliverable :bounty-id "onboarding-nohead-check"
                                                     :claimant-pubkey (:pubkey agent-b1)
                                                     :deliverable {:intro-msg-id "ok-without-head"}
                                                     :traces [b-nohead-trace]
                                                     :current-epoch 106} db-b2)

         ;; Settle Helper Bounty #2 with Agent A's DEDICATED signed helper trace `a-helper-trace-v3`
         ms-h-settle (:state (bm/step-bounty ms-h-claim {:type :submit-deliverable :bounty-id "onboarding-helper-b"
                                                         :claimant-pubkey selected-helper
                                                         :deliverable (assoc (:deliverable a-helper-meta)
                                                                             :trace-head-hash a-helper-head)
                                                         :traces [a-helper-trace-v3]
                                                         :current-epoch 106} db-b2))
         ms-b-claim (:state (bm/step-bounty ms-h-settle {:type :claim-bounty :bounty-id "onboarding-b"
                                                         :claimant-pubkey (:pubkey agent-b1) :current-epoch 106} db-b2))

         ;; Negative M1/L3 probes:
         ;; 1. Actor spoof (`:trace-actor-mismatch`)
         actor-spoof-probe (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                       :claimant-pubkey (:pubkey agent-b1)
                                                       :deliverable (assoc (:deliverable b-meta)
                                                                           :trace-head-hash b-head)
                                                       :traces [(assoc b-trace-v3 :trace/actor-pubkey (:pubkey agent-a3))]
                                                       :current-epoch 107} db-b2)
         ;; 2. Forged signature (`:trace-signature-invalid`)
         forged-sig-probe (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                      :claimant-pubkey (:pubkey agent-b1)
                                                      :deliverable (assoc (:deliverable b-meta) :trace-head-hash b-head)
                                                      :traces [(assoc b-trace-v3 :trace/sig (apply str (repeat 128 "f")))]
                                                      :current-epoch 107} db-b2)
         ;; 3. Tampered hash chain (`:trace-chain-invalid`)
         tampered-chain-probe (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                          :claimant-pubkey (:pubkey agent-b1)
                                                          :deliverable (assoc (:deliverable b-meta) :trace-head-hash b-head)
                                                          :traces [(update b-trace-v3 :trace/events
                                                                           #(assoc-in % [0 :payload :tampered] true))]
                                                          :current-epoch 107} db-b2)
         ;; 4. Missing `:trace/bounty-id` fails closed (Axiom seq 2172 L3)
         missing-bounty-id-probe (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                             :claimant-pubkey (:pubkey agent-b1)
                                                             :deliverable (assoc (:deliverable b-meta) :trace-head-hash b-head)
                                                             :traces [(dissoc b-trace-v3 :trace/bounty-id)]
                                                             :current-epoch 107} db-b2)
         ;; 5. Wrong `:trace/scenario-id` fails closed (Axiom seq 2172 L3)
         wrong-scenario-id-probe (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                             :claimant-pubkey (:pubkey agent-b1)
                                                             :deliverable (assoc (:deliverable b-meta) :trace-head-hash b-head)
                                                             :traces [(assoc b-trace-v3 :trace/scenario-id "other-scenario")]
                                                             :current-epoch 107} db-b2)
         ;; 6. String traces & false required-key probes
         string-traces-probe (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                         :claimant-pubkey (:pubkey agent-b1)
                                                         :deliverable (assoc (:deliverable b-meta) :trace-head-hash b-head)
                                                         :traces "not-a-seq"
                                                         :current-epoch 107} db-b2)
         false-key-probe (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                     :claimant-pubkey (:pubkey agent-b1)
                                                     :deliverable (assoc (:deliverable b-meta)
                                                                         :intro-msg-id false
                                                                         :trace-head-hash b-head)
                                                     :traces [b-trace-v3]
                                                     :current-epoch 107} db-b2)

         b-settle-res (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                  :claimant-pubkey (:pubkey agent-b1)
                                                  :deliverable (assoc (:deliverable b-meta)
                                                                      :trace-head-hash b-head)
                                                  :traces [b-trace-v3]
                                                  :current-epoch 107} db-b2)
         ms-final (:state b-settle-res)
         ;; 7. Rehydrated anti-replay after simulated restart (Axiom seq 2172 L1)
         ms-restart0 (bm/init-market-bounty-state {:used-trace-roots (:used-trace-roots ms-final)})
         b-post-restart (make-bounty {:bounty-id "onboarding-post-restart"
                                      :scenario-id "onboarding-agent-b"
                                      :requester (:pubkey buyer0)
                                      :cap-kind :capability/onboarding
                                      :required-keys [:intro-msg-id :welcomed-by :trace-head-hash]
                                      :amount-ech 100
                                      :take-bps 0
                                      :expires-epoch 200})
         ms-r1 (:state (bm/step-bounty ms-restart0 {:type :create-bounty :bounty b-post-restart :current-epoch 108} db-b2))
         ms-r2 (:state (bm/step-bounty ms-r1 {:type :claim-bounty :bounty-id "onboarding-post-restart"
                                              :claimant-pubkey (:pubkey agent-b1) :current-epoch 108} db-b2))
         b-restarted-trace (:trace (bm/sign-trace-record-v3 (assoc b-trace-v3 :trace/bounty-id "onboarding-post-restart")
                                                            (:privkey agent-b1)))
         rehydrated-replay-probe (bm/step-bounty ms-r2 {:type :submit-deliverable :bounty-id "onboarding-post-restart"
                                                        :claimant-pubkey (:pubkey agent-b1)
                                                        :deliverable (assoc (:deliverable b-meta) :trace-head-hash b-head)
                                                        :traces [b-restarted-trace]
                                                        :current-epoch 109} db-b2)]
     {:ok? (and (= :passed (:outcome a-meta))
                (= :passed (:outcome a-helper-meta))
                (= :passed (:outcome b-meta))
                (= :settled (get-in ms-final [:bounties "onboarding-a" :status]))
                (= :settled (get-in ms-final [:bounties "onboarding-helper-b" :status]))
                (= :settled (get-in ms-final [:bounties "onboarding-b" :status]))
                (some #(= :persist-used-trace-roots (:effect %)) (:effects b-settle-res)))
      :wire-caps-resolved-count (count [nc-pub ap1 ap2 ap3 bp1 bp2])
      :agent-a {:pubkey (:pubkey agent-a3) :meta-result a-meta :trace-v3 a-trace-v3}
      :agent-a-helper {:pubkey (:pubkey agent-a3) :meta-result a-helper-meta :trace-v3 a-helper-trace-v3}
      :agent-b {:pubkey (:pubkey agent-b1) :assisted-by-pubkey (get-in b-meta [:deliverable :welcomed-by])
                :meta-result b-meta :trace-v3 b-trace-v3}
      :no-consent-probe {:claim-ok? (:ok? nc-claim) :error (:error nc-claim) :trace (:trace nc-meta)}
      :m1-probes {:replay {:ok? (:ok? replay-probe) :error (:error replay-probe)}
                  :head-mismatch {:ok? (:ok? head-mismatch-probe) :error (:error head-mismatch-probe)}
                  :absent-head {:ok? (:ok? absent-head-probe) :error (:error absent-head-probe)}
                  :actor-spoof {:ok? (:ok? actor-spoof-probe) :error (:error actor-spoof-probe)}
                  :forged-sig {:ok? (:ok? forged-sig-probe) :error (:error forged-sig-probe)}
                  :tampered-chain {:ok? (:ok? tampered-chain-probe) :error (:error tampered-chain-probe)}
                  :missing-bounty-id {:ok? (:ok? missing-bounty-id-probe) :error (:error missing-bounty-id-probe)}
                  :wrong-scenario-id {:ok? (:ok? wrong-scenario-id-probe) :error (:error wrong-scenario-id-probe)}
                  :rehydrated-replay {:ok? (:ok? rehydrated-replay-probe) :error (:error rehydrated-replay-probe)}
                  :string-traces {:ok? (:ok? string-traces-probe) :error (:error string-traces-probe)}
                  :false-key {:ok? (:ok? false-key-probe) :error (:error false-key-probe)}}
      :market-state ms-final
      :live-network-gaps live-network-gaps})))
