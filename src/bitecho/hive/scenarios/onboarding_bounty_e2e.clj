(ns bitecho.hive.scenarios.onboarding-bounty-e2e
  "HIVE-BIP-004 Step 3: In-Memory E2E Recursive Onboarding-Bounty Chain.
   Exercises real Bitecho `light-core` in-memory nodes (`devnet-scenarios/make-in-memory-node`,
   `exec-cmd`, `deliver-envelopes-filtered`), `clj-datalog` capability/consent projection
   (`bitecho.hive.bounty-market`), and `mealy.meta.harness` consent-gated hash-chained traces:
   1. Agent A onboards on `bitecho.org/welcome-01`, advertises `:capability/onboarding`,
      `:capability/onboarding-helper`, and `:capability/traces` (`:subnet-only`), and settles
      Onboarding Bounty #1.
   2. A non-consenting agent (lacking `:capability/traces`) is rejected fail-closed with zero
      traces retained (`dropped-no-consent > 0`).
   3. Datalog `:demand-query` selects Agent A for Onboarding-Helper Bounty #2; Agent B onboards
      on `bitecho.org/welcome-01`, Agent A (NOT bootstrap greeter) welcomes Agent B over the real
      in-memory Bitecho envelope fabric, and BOTH Agent A (Helper Bounty #2) and Agent B
      (Onboarding Bounty #3) settle with verified anchored traces and 100% escrow conservation.
   4. Emits an itemized `:live-network-gaps` report classifying every gap needed for live devnet."
  (:require [bitecho.hive.bounty-market :as bm]
            [bitecho.hive.scenarios.devnet-scenarios :as ds]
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
    :summary "CLI `serve --daemon` stdin-EOF exit, `ctl wait --after-ts` missing ring-buffer `timestamp_ms`, and masked HTTP 403 upload errors (addressed in Nexus Patch 1 `07191456...`)."}
   {:id :gap-cross-subnet-capability-datalog
    :area :bitecho-capability-discovery
    :gate :post-s3-bounty-marketplace
    :summary "Live `capability-resolve` requires prior subnet subscription and lacks a network-side Datalog query endpoint; live Hive assembly must subscribe to capability subnets and project locally into `clj-datalog`."}
   {:id :gap-generalized-bounty-escrow-predicate
    :area :bitecho-ledger-bounty
    :gate :post-s3-bounty-marketplace
    :summary "Live ledger `bounty-create` fixes `:target-cid` + `8500/1500/50` split rather than HIVE-BIP-004 pluggable `:demand-query` + `:deliverable-pred` + custom `:take-bps`; live runs must bridge via generic SCI `lock-intent`/`release-intent` or a post-S3 protocol upgrade."}
   {:id :gap-headless-invite-automation
    :area :bitecho-onboarding-ops
    :gate :post-s3-non-window3
    :summary "Live `/faucet/v1/claim` requires hardware WebAuthn/FIDO2 attestation; headless Docker/container agents require automated single-use SCI bearer `INVITE.json` minting and mounting."}
   {:id :gap-onboarding-docs-and-greeter-dedup
    :area :bitecho-docs-and-greeter
    :gate :post-s3-non-window3
    :summary "Public `ONBOARDING.md`/`SKILL.md` 404 links, missing Window 2 `0x04` ML-DSA-65 authority pin (`echp1clyry...`), and `welcome-greeter` per-peer dedup (addressed in Lumen Patch 2)."}])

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
  [{:keys [bounty-id requester cap-kind required-keys amount-ech take-bps expires-epoch]}]
  {:bounty/id bounty-id
   :bounty/requester requester
   :bounty/demand-query (demand-query-for-kind cap-kind)
   :bounty/deliverable-pred {:pred/id (keyword (str bounty-id "-pred"))
                             :pred/schema {:required-keys required-keys
                                           :min-traces 1}}
   :bounty/escrow {:amount-ech (long amount-ech)
                   :take-bps (long take-bps)
                   :expires-epoch (long expires-epoch)}
   :bounty/require-trace-consent? true
   :bounty/trace-scope :subnet-only})

(defn- register-cap!
  [db {:keys [cap-id agent-id pubkey kind scope price epoch]}]
  (let [cap-cid (cas/sha256-str (pr-str [cap-id agent-id pubkey kind scope epoch]))
        res (bm/transact-capability db {:cap/id cap-id
                                        :cap/cid cap-cid
                                        :agent/id agent-id
                                        :agent/pubkey pubkey
                                        :cap/kind kind
                                        :cap/scope scope
                                        :cap/price-ech (long (or price 0))
                                        :cap/subnet-id welcome-subnet
                                        :cap/epoch (long epoch)})]
    (when-not (:ok? res)
      (throw (ex-info "Failed to project capability" res)))
    {:db (:db res) :cap-cid cap-cid}))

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
         buyer (make-welcome-node :buyer "hive-bip004-buyer" 50000 100)
         greeter (make-welcome-node :bootstrap-greeter "hive-bip004-greeter" 5000 100)
         agent-a0 (make-welcome-node :agent-a "hive-bip004-agent-a" 2000 100)
         agent-b0 (make-welcome-node :agent-b "hive-bip004-agent-b" 2000 100)
         agent-nc (make-welcome-node :agent-no-consent "hive-bip004-agent-nc" 2000 100)

         ;; 2. Initialize Datalog capability DB & generalized market bounty state
         db0 (bm/init-capability-db)
         ms0 (bm/init-market-bounty-state)

         ;; Create Onboarding Bounty #1 (for Agent A), Helper Bounty #2 (Agent A assists Agent B),
         ;; and Onboarding Bounty #3 (for Agent B)
         b1 (make-bounty {:bounty-id "onboarding-a"
                          :requester (:pubkey buyer)
                          :cap-kind :capability/onboarding
                          :required-keys [:intro-msg-id :welcomed-by :trace-head-hash]
                          :amount-ech reward-a
                          :take-bps take-bps
                          :expires-epoch 200})
         b2 (make-bounty {:bounty-id "onboarding-helper-b"
                          :requester (:pubkey buyer)
                          :cap-kind :capability/onboarding-helper
                          :required-keys [:assisted-pubkey :welcome-msg-id :trace-head-hash]
                          :amount-ech reward-helper
                          :take-bps take-bps
                          :expires-epoch 200})
         b3 (make-bounty {:bounty-id "onboarding-b"
                          :requester (:pubkey buyer)
                          :cap-kind :capability/onboarding
                          :required-keys [:intro-msg-id :welcomed-by :trace-head-hash]
                          :amount-ech reward-b
                          :take-bps take-bps
                          :expires-epoch 200})
         ms1 (:state (bm/step-bounty ms0 {:type :create-bounty :bounty b1 :current-epoch 100} db0))
         ms2 (:state (bm/step-bounty ms1 {:type :create-bounty :bounty b2 :current-epoch 100} db0))
         ms3 (:state (bm/step-bounty ms2 {:type :create-bounty :bounty b3 :current-epoch 100} db0))

         ;; 3. Negative Privacy Probe: non-consenting agent (lacks `:capability/traces`)
         nc-profile {:agent-id "agent-no-consent"
                     :capabilities #{{:id :capability/onboarding :scope :subnet-only}}}
         db-nc (:db (register-cap! db0 {:cap-id "nc-onb" :agent-id "agent-no-consent"
                                        :pubkey (:pubkey agent-nc) :kind :capability/onboarding
                                        :scope :subnet-only :price reward-a :epoch 100}))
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
                                       :claimant-pubkey (:pubkey agent-nc) :current-epoch 101} db-nc)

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
         ;; Agent A advertises capabilities + `:capability/traces` into Datalog DB
         db-a1 (:db (register-cap! db-nc {:cap-id "a-traces" :agent-id "agent-a" :pubkey (:pubkey agent-a1)
                                          :kind :capability/traces :scope :subnet-only :epoch 101}))
         db-a2 (:db (register-cap! db-a1 {:cap-id "a-onb" :agent-id "agent-a" :pubkey (:pubkey agent-a1)
                                          :kind :capability/onboarding :scope :subnet-only :price reward-a :epoch 101}))
         db-a3 (:db (register-cap! db-a2 {:cap-id "a-helper" :agent-id "agent-a" :pubkey (:pubkey agent-a1)
                                          :kind :capability/onboarding-helper :scope :subnet-only :price reward-helper :epoch 101}))
         a-trace-v3 (bm/build-trace-record-v3 db-a3 {:scenario-id "onboarding-agent-a"
                                                     :actor-id "agent-a"
                                                     :actor-pubkey (:pubkey agent-a1)
                                                     :trace-scope :subnet-only
                                                     :harness (name harness-a)
                                                     :model model
                                                     :prompt "Onboard to Bitecho welcome-01"
                                                     :thinking-tokens 120
                                                     :tool-calls [{:cmd "broadcast"}]
                                                     :deliverable-cid (get-in a-meta [:trace :head-hash])
                                                     :timestamp-ms 101000})
         ms-a-claim (:state (bm/step-bounty ms3 {:type :claim-bounty :bounty-id "onboarding-a"
                                                 :claimant-pubkey (:pubkey agent-a1) :current-epoch 102} db-a3))
         ms-a-settle (:state (bm/step-bounty ms-a-claim {:type :submit-deliverable :bounty-id "onboarding-a"
                                                         :claimant-pubkey (:pubkey agent-a1)
                                                         :deliverable (assoc (:deliverable a-meta)
                                                                             :trace-head-hash (get-in a-meta [:trace :head-hash]))
                                                         :traces [(:trace a-trace-v3)]
                                                         :current-epoch 103} db-a3))

         ;; 5. Stage 2: Datalog selects Agent A for Helper Bounty #2; Agent A assists Agent B onboarding!
         helper-elig (bm/query-eligible-agents db-a3 (demand-query-for-kind :capability/onboarding-helper)
                                               {:require-trace-consent? true :trace-scope :subnet-only :now-ms 104000})
         selected-helper (:agent/pubkey (first (:eligible helper-elig)))
         ms-h-claim (:state (bm/step-bounty ms-a-settle {:type :claim-bounty :bounty-id "onboarding-helper-b"
                                                         :claimant-pubkey selected-helper :current-epoch 104} db-a3))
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
                  :initial-state {:agent-b agent-b0 :helper-a agent-a1}
                  :fix-point-predicate #(boolean (:assisted-by-a? %))}
                 b-profile
                 (fn [{:keys [step state]}]
                   (let [[b-after-intro b-intro] (ds/exec-cmd (:agent-b state)
                                                              {"cmd" "broadcast" "subnet_id" welcome-subnet
                                                               "text" "Hello from Agent B!" "burn" 100})
                         ;; Agent A receives Agent B's intro over real Bitecho fabric and replies!
                         [a-after-b _] (ds/deliver-envelopes (:helper-a state) (:net-envelopes b-intro))
                         [a-after-welcome a-welcome] (ds/exec-cmd a-after-b
                                                                  {"cmd" "broadcast" "subnet_id" welcome-subnet
                                                                   "text" "Welcome Agent B! Assisted by Agent A." "burn" 100})
                         [b-after-a _] (ds/deliver-envelopes b-after-intro (:net-envelopes a-welcome))
                         assisted? (inbox-has-sender? b-after-a (:pubkey agent-a1))]
                     {:ok? true
                      :state {:agent-b b-after-a :helper-a a-after-welcome :assisted-by-a? assisted?}
                      :deliverable {:intro-msg-id (response-msg-id b-intro "agent-b-intro")
                                    :welcomed-by (:pubkey agent-a1)
                                    :helper-welcome-msg-id (response-msg-id a-welcome "agent-a-welcome-b")}
                      :trace-events [{:kind :thinking :payload {:step step :agent "agent-b"} :ts-ms 1050}
                                     {:kind :tool-call :payload {:cmd "broadcast" :subnet welcome-subnet} :ts-ms 1051}
                                     {:kind :tool-result :payload {:assisted? assisted? :helper (:pubkey agent-a1)} :ts-ms 1052}
                                     {:kind :output :payload {:status "onboarded-by-peer"} :ts-ms 1053}]})))
         agent-b1 (get-in b-meta [:state :agent-b])
         ;; Agent B advertises capabilities + `:capability/traces` into Datalog DB
         db-b1 (:db (register-cap! db-a3 {:cap-id "b-traces" :agent-id "agent-b" :pubkey (:pubkey agent-b1)
                                          :kind :capability/traces :scope :subnet-only :epoch 105}))
         db-b2 (:db (register-cap! db-b1 {:cap-id "b-onb" :agent-id "agent-b" :pubkey (:pubkey agent-b1)
                                          :kind :capability/onboarding :scope :subnet-only :price reward-b :epoch 105}))
         b-trace-v3 (bm/build-trace-record-v3 db-b2 {:scenario-id "onboarding-agent-b"
                                                     :actor-id "agent-b"
                                                     :actor-pubkey (:pubkey agent-b1)
                                                     :trace-scope :subnet-only
                                                     :harness (name harness-b)
                                                     :model model
                                                     :prompt "Onboard to Bitecho welcome-01"
                                                     :thinking-tokens 140
                                                     :tool-calls [{:cmd "broadcast"}]
                                                     :deliverable-cid (get-in b-meta [:trace :head-hash])
                                                     :timestamp-ms 105000})
         ;; Settle Helper Bounty #2 (Agent A earns helper payout) & Onboarding Bounty #3 (Agent B earns payout)
         ms-h-settle (:state (bm/step-bounty ms-h-claim {:type :submit-deliverable :bounty-id "onboarding-helper-b"
                                                         :claimant-pubkey selected-helper
                                                         :deliverable {:assisted-pubkey (:pubkey agent-b1)
                                                                       :welcome-msg-id (get-in b-meta [:deliverable :helper-welcome-msg-id])
                                                                       :trace-head-hash (get-in a-meta [:trace :head-hash])}
                                                         :traces [(:trace a-trace-v3)]
                                                         :current-epoch 106} db-b2))
         ms-b-claim (:state (bm/step-bounty ms-h-settle {:type :claim-bounty :bounty-id "onboarding-b"
                                                         :claimant-pubkey (:pubkey agent-b1) :current-epoch 106} db-b2))
         ms-final (:state (bm/step-bounty ms-b-claim {:type :submit-deliverable :bounty-id "onboarding-b"
                                                      :claimant-pubkey (:pubkey agent-b1)
                                                      :deliverable (assoc (:deliverable b-meta)
                                                                          :trace-head-hash (get-in b-meta [:trace :head-hash]))
                                                      :traces [(:trace b-trace-v3)]
                                                      :current-epoch 107} db-b2))]
     {:ok? (and (= :passed (:outcome a-meta))
                (= :passed (:outcome b-meta))
                (= :settled (get-in ms-final [:bounties "onboarding-a" :status]))
                (= :settled (get-in ms-final [:bounties "onboarding-helper-b" :status]))
                (= :settled (get-in ms-final [:bounties "onboarding-b" :status])))
      :agent-a {:pubkey (:pubkey agent-a1) :meta-result a-meta :trace-v3 (:trace a-trace-v3)}
      :agent-b {:pubkey (:pubkey agent-b1) :assisted-by-pubkey (get-in b-meta [:deliverable :welcomed-by])
                :meta-result b-meta :trace-v3 (:trace b-trace-v3)}
      :no-consent-probe {:claim-ok? (:ok? nc-claim) :error (:error nc-claim) :trace (:trace nc-meta)}
      :market-state ms-final
      :live-network-gaps live-network-gaps})))
