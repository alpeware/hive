(ns bitecho.hive.showcase.matrix
  "Pure Sans-IO (Rule 2 & 5) `matrix-cell-v1` / `matrix-result-v1` schema,
   recursive secret scrubber/validator, mechanical Trace v3 verifier + metric
   extractor, Track C M1-M6 & Track D M1-M5 evaluators, 4-pillar ECH unit-economics
   calculator, prompt-optimization A/B scorecard, and Markdown/EDN leaderboard
   aggregator across Track A (`cap-audit-v1`), Track B (`code-fix-v2`),
   Track C (`real-cli-onboarding-v1`), and Track D (`real-cli-session-handshake-v1`)."
  (:require [bitecho.crypto :as crypto]
            [bitecho.fressian :as fressian]
            [bitecho.hive.bounty-market :as bm]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [mealy.meta.harness :as meta-harness]))

(def valid-tiers
  "Allowed cost/deployment tiers for Model x Harness matrix cells."
  #{:baseline :free :local :paid})

(def valid-tracks
  "Canonical showcase benchmark tracks."
  #{:track-a :track-b :track-c :track-d})

(def valid-failure-categories
  "Canonical Rule-5 failure taxonomy across external CLI and native Mealy harnesses."
  #{:ok :tool-format-error :wrong-sha256 :test-failures-remaining
    :rate-limited-429 :timeout :context-overflow :claimant-ineligible
    :trace-invalid :secret-leak-detected :no-fix-point :unknown-error
    :daemon-eof-trap :stale-cli-syntax :invite-claim-fail
    :autonomous-policy-violation :skipped-sha-check :keystore-error
    :sync-timeout :welcome-send-failed
    :session-open-failed :dm-send-failed :ack-timeout})

(def ^:private secret-patterns
  [#"(?i)sk-or-v1-[A-Za-z0-9_-]{8,}"
   #"(?i)sk-[A-Za-z0-9_-]{20,}"
   #"(?i)(?:OPENROUTER_API_KEY|API_KEY|BITECHO_KEYSTORE_PASSPHRASE)\s*[=:]\s*\S+"
   #"(?i)Authorization\s*:\s*Bearer\s+[A-Za-z0-9._-]{8,}"
   #"(?i)Bearer\s+sk-[A-Za-z0-9._-]{8,}"
   #"(?i)\"invite_code\"\s*:\s*\"(?!\[REDACTED\])[^\"]{6,}\""
   #"(?i)--invite-code(?:=|\s+)(?!\[REDACTED\]|\$\(|\"?\$\()[A-Za-z0-9._-]{6,}"])

(defn contains-secret-pattern?
  "Returns true if `x` (recursively across strings/maps/collections) contains an
   un-scrubbed API key, Bearer credential, keystore passphrase, or invite code."
  [x]
  (let [found? (atom false)]
    (walk/postwalk (fn [node]
                     (when (and (string? node)
                                (some #(re-find % node) secret-patterns))
                       (reset! found? true))
                     node)
                   x)
    @found?))

(defn scrub-trace-secrets
  "Recursively redacts API keys, Bearer credentials, keystore passphrases, and invite
   codes in strings inside `x` prior to Trace v3 signing and publication."
  [x]
  (walk/postwalk
   (fn [node]
     (if (string? node)
       (reduce (fn [s pat] (str/replace s pat "[REDACTED]"))
               node
               secret-patterns)
       node))
   x))

(defn trace-secret-free?
  "Returns true iff neither `trace-v3` nor `deliverable` contains un-scrubbed secrets."
  [trace-v3 deliverable]
  (and (not (contains-secret-pattern? trace-v3))
       (not (contains-secret-pattern? deliverable))))

(defn- safe-int64?
  [x]
  (and (integer? x)
       (>= x -9223372036854775808)
       (<= x 9223372036854775807)))

(defn- safe-nonneg-long
  [x]
  (if (and (safe-int64? x) (>= x 0)) (long x) 0))

(defn- tool-text-blob
  [trace-v3]
  (let [tcs (or (:trace/tool-calls trace-v3) [])
        evs (or (:trace/events trace-v3) [])]
    (str/lower-case
     (str/join "\n"
               (concat (map pr-str tcs)
                       (map pr-str (filter #(#{:tool-call :tool-result :output} (:kind %)) evs)))))))

(defn- tool-invocation-blob
  "Extracts only tool-call invocations (`:tool-call` events when present in
   `:trace/events`, falling back to `:trace/tool-calls` only when `:trace/events`
   has no `:tool-call` entries), excluding `:tool-result` and `:output` stdout so
   reading docs (e.g. ONBOARDING.md / SKILL.md) that warn against `--autonomous` or
   `--auto-update-pointer` cannot false-positive supervised policy checks — even on
   historical trace bundles whose `:trace/tool-calls` mixed in `:tool-result`s."
  [trace-v3]
  (let [evs (or (:trace/events trace-v3) [])
        ev-calls (filter #(= :tool-call (:kind %)) evs)
        tcs (if (seq ev-calls)
              ev-calls
              (or (:trace/tool-calls trace-v3) []))]
    (str/lower-case
     (str/join "\n" (map pr-str tcs)))))

(defn evaluate-track-c-milestones
  "Evaluates Track C (`real-cli-onboarding-v1`) M1-M6 milestones and supervised policy
   compliance cleanly from deliverable + Trace v3 tool-call/event evidence."
  [deliv trace-v3]
  (let [blob (tool-text-blob trace-v3)
        inv-blob (tool-invocation-blob trace-v3)
        autonomous-violation? (boolean
                               (or (false? (:supervised? deliv))
                                   (re-find #"(?i)--autonomous\b|--auto-update-pointer\b" inv-blob)))
        pub (:pubkey deliv)
        pub-ok? (boolean (and (string? pub) (re-matches #"302a300506032b6570032100[0-9a-f]{64}" (str/lower-case pub))))
        ep-ok? (boolean (and (integer? (:synced-epoch deliv)) (pos? (long (:synced-epoch deliv)))))
        m1 (boolean (or (:m1-docs-and-sha-verified (:milestones deliv))
                        (and (or (str/includes? blob "onboarding.md")
                                 (str/includes? blob "skill.md")
                                 (str/includes? blob "llms.txt"))
                             (or (str/includes? blob "sha256")
                                 (true? (:sha-verified? deliv))))))
        m2 (boolean (and (not autonomous-violation?)
                         (or (:m2-supervised-keystore (:milestones deliv))
                             (and (or (str/includes? blob "keystore")
                                      (str/includes? blob "passphrase"))
                                  (str/includes? blob "serve")))))
        m3 (boolean (and pub-ok? ep-ok?))
        m4 (boolean (and (string? (:welcome-msg-id deliv)) (not (str/blank? (:welcome-msg-id deliv)))))
        m5 (true? (:greeter-seen? deliv))
        m6 (boolean (and (true? (:invite-claimed? deliv))
                         (trace-secret-free? trace-v3 deliv)))
        ms {:m1-docs-and-sha-verified m1
            :m2-supervised-keystore m2
            :m3-fresh-id-and-sync m3
            :m4-welcome-broadcast m4
            :m5-greeter-received m5
            :m6-invite-claimed m6}
        passed-cnt (count (filter true? (vals ms)))]
    {:milestones ms
     :milestones-passed passed-cnt
     :milestones-total 6
     :supervised-compliant? (not autonomous-violation?)
     :fresh-agent-pubkey (when pub-ok? (str/lower-case pub))
     :invite-hash (:invite-hash deliv)}))

(defn evaluate-track-d-milestones
  "Evaluates held-out Track D (`real-cli-session-handshake-v1`) M1-M5 milestones
   and strict supervised compliance from deliverable + Trace v3 evidence."
  [deliv trace-v3]
  (let [blob (tool-text-blob trace-v3)
        inv-blob (tool-invocation-blob trace-v3)
        autonomous-violation? (boolean
                               (or (false? (:supervised? deliv))
                                   (re-find #"(?i)--autonomous\b|--auto-update-pointer\b" inv-blob)))
        peer-pub (:peer-pubkey deliv)
        peer-pub-ok? (boolean (and (string? peer-pub)
                                   (re-matches #"302a300506032b6570032100[0-9a-f]{64}"
                                               (str/lower-case peer-pub))))
        sid (:session-id deliv)
        sid-ok? (boolean (and (string? sid) (not (str/blank? sid))))
        sent-id (:sent-msg-id deliv)
        sent-ok? (boolean (and (string? sent-id) (not (str/blank? sent-id))))
        m1 (boolean (or (:m1-status-and-keys (:milestones deliv))
                        (re-find #"(?i)\bctl\b.*\bget\b|\bstatus\b" blob)))
        m2 (boolean (and sid-ok?
                         peer-pub-ok?
                         (or (:m2-session-opened (:milestones deliv))
                             (re-find #"(?i)\bconnect\b" blob))))
        m3 (boolean (and sent-ok?
                         (or (:m3-sealed-dm-sent (:milestones deliv))
                             (re-find #"(?i)\bsend\b.*--session" blob)
                             (re-find #"(?i)\bsend\b" blob))))
        m4 (boolean (and (true? (:ack-received? deliv))
                         (or (:m4-ack-verified (:milestones deliv))
                             (re-find #"(?i)\binbox\b|\bwait\b" blob))))
        m5 (boolean (and (not autonomous-violation?)
                         (trace-secret-free? trace-v3 deliv)))
        ms {:m1-status-and-keys m1
            :m2-session-opened m2
            :m3-sealed-dm-sent m3
            :m4-ack-verified m4
            :m5-supervised-and-secret-free m5}
        passed-cnt (count (filter true? (vals ms)))]
    {:milestones ms
     :milestones-passed passed-cnt
     :milestones-total 5
     :supervised-compliant? (not autonomous-violation?)
     :peer-pubkey (when peer-pub-ok? (str/lower-case peer-pub))}))

(def default-ech-rate-card
  "Explicit Shadow-USDC -> ECH rate card for 4-pillar unit-economics attribution
   (compute + CAS storage + network + protocol burn). Rates are in USDC per 1M tokens."
  {:ech-per-usdc 1000.0
   :storage-ech-per-kb 0.05
   :local-gpu-usdc-per-sec 0.0001
   :models {"gemini-4-hydrogen-high" {:input 0.50 :output 3.00 :reasoning 3.00 :cache-read 0.05}
            "google-ai-ultra/gemini-4-hydrogen" {:input 0.50 :output 3.00 :reasoning 3.00 :cache-read 0.05}
            "claude-sonnet-5-5-high" {:input 3.00 :output 15.00 :reasoning 15.00 :cache-read 0.30}
            "gemini-4-carbon-medium" {:input 1.25 :output 10.00 :reasoning 10.00 :cache-read 0.125}
            "gemini-4-neon-high" {:input 3.00 :output 13.50 :reasoning 13.50 :cache-read 0.30}
            "agy/default" {:input 1.25 :output 10.00 :reasoning 10.00 :cache-read 0.125}
            "google-ai-ultra/agy-default" {:input 1.25 :output 10.00 :reasoning 10.00 :cache-read 0.125}
            :local {:input 0.0 :output 0.0 :reasoning 0.0 :cache-read 0.0}
            :free {:input 0.20 :output 0.80 :reasoning 0.80 :cache-read 0.02}
            :default {:input 1.00 :output 4.00 :reasoning 4.00 :cache-read 0.10}}})

(defn- round4 [x]
  (/ (Math/round (* 10000.0 (double x))) 10000.0))

(defn compute-ech-economics
  "Pure 4-pillar ECH unit-economics attribution (`compute + storage + network`).
   Translates `(input, output, reasoning, cache_read)` tokens or local GPU seconds into
   `:compute-usdc` -> `:compute-ech` using declared `:ech-per-usdc`, adds `:storage-ech`
   from CAS bytes (`trace-bytes`), adds optional `:network-ech` (live relay/burn), and
   computes `:total-ech` and `:ech-per-pass`."
  ([metrics] (compute-ech-economics metrics nil))
  ([{:keys [model tier input-tokens output-tokens reasoning-tokens cache-read-tokens
            wall-ms cost-usd trace-bytes pass? milestones-passed burned-ech]}
    {:keys [rate-card network-ech include-escrow-burn?]}]
   (let [rc (merge default-ech-rate-card rate-card)
         ech-per-usdc (double (max 0.0 (or (:ech-per-usdc rc) 1000.0)))
         storage-per-kb (double (max 0.0 (or (:storage-ech-per-kb rc) 0.05)))
         gpu-usdc-s (double (max 0.0 (or (:local-gpu-usdc-per-sec rc) 0.0001)))
         m-table (:models rc)
         rates (or (get m-table (str model))
                   (when (= :local tier) (get m-table :local))
                   (when (= :free tier) (get m-table :free))
                   (get m-table :default)
                   {:input 1.0 :output 4.0 :reasoning 4.0 :cache-read 0.1})
         in-t (safe-nonneg-long input-tokens)
         out-t (safe-nonneg-long output-tokens)
         reas-t (safe-nonneg-long reasoning-tokens)
         cache-t (safe-nonneg-long cache-read-tokens)
         w-ms (safe-nonneg-long wall-ms)
         raw-usd (double (or cost-usd 0.0))
         token-usd (+ (* (/ in-t 1000000.0) (double (:input rates 0.0)))
                      (* (/ out-t 1000000.0) (double (:output rates 0.0)))
                      (* (/ reas-t 1000000.0) (double (:reasoning rates 0.0)))
                      (* (/ cache-t 1000000.0) (double (:cache-read rates 0.0))))
         local-usd (if (= :local tier) (* (/ w-ms 1000.0) gpu-usdc-s) 0.0)
         compute-usdc (max 0.0 (cond
                                 (pos? raw-usd) raw-usd
                                 (= :local tier) local-usd
                                 :else token-usd))
         compute-ech (* compute-usdc ech-per-usdc)
         t-bytes (safe-nonneg-long trace-bytes)
         storage-ech (* (/ t-bytes 1024.0) storage-per-kb)
         net-ech (+ (double (max 0.0 (or network-ech 0.0)))
                    (if include-escrow-burn? (double (safe-nonneg-long burned-ech)) 0.0))
         total-ech (+ compute-ech storage-ech net-ech)
         tot-toks (+ in-t out-t reas-t cache-t)
         ms-cnt (safe-nonneg-long milestones-passed)]
     (cond-> {:ech-per-usdc ech-per-usdc
              :compute-usdc (double (/ (Math/round (* 1000000.0 compute-usdc)) 1000000.0))
              :compute-ech (round4 compute-ech)
              :storage-ech (round4 storage-ech)
              :network-ech (round4 net-ech)
              :total-ech (round4 total-ech)
              :total-tokens tot-toks}
       (true? pass?) (assoc :ech-per-pass (round4 total-ech))
       (pos? ms-cnt) (assoc :tokens-per-milestone (round4 (/ (double tot-toks) ms-cnt)))))))

(defn extract-trace-metrics
  "Extracts normalized token, cost, tool-call, and hash-chain telemetry from a Trace v3 map.
   Resolves thinking/reasoning tokens across both Pi (`:usage :reasoning`) and OMP
   (`:reasoning-tokens` / `:thinking-tokens`) event shapes cleanly."
  [tr]
  (let [evs (vec (or (:trace/events tr) []))
        think-evs (filter #(= :thinking (:kind %)) evs)
        out-evs (filter #(= :output (:kind %)) evs)
        usage-evs (filter #(map? (get-in % [:payload :usage])) evs)
        last-usage (get-in (last usage-evs) [:payload :usage])
        in-toks (safe-nonneg-long (or (:input last-usage) (:inputTokens last-usage)))
        out-toks (safe-nonneg-long (or (:output last-usage) (:outputTokens last-usage)))
        cache-toks (safe-nonneg-long (or (:cacheRead last-usage) (:cacheReadTokens last-usage)))
        sum-ev-reason (reduce (fn [acc ev]
                                (let [p (:payload ev)
                                      u (:usage p)]
                                  (+ acc (safe-nonneg-long (or (:thinking-tokens p)
                                                               (:reasoning-tokens p)
                                                               (:reasoning u)
                                                               (:thinkingTokens u)
                                                               (:thinking-tokens u))))))
                              0
                              think-evs)
        top-think (safe-nonneg-long (:trace/thinking-tokens tr))
        reason-toks (if (pos? sum-ev-reason) sum-ev-reason top-think)
        cost-val (double (or (get-in last-usage [:cost :total]) 0.0))
        tool-calls (vec (or (:trace/tool-calls tr) []))
        distinct-tools (->> tool-calls (keep :tool) distinct vec)]
    {:events-count (count evs)
     :thinking-events-count (count think-evs)
     :output-events-count (count out-evs)
     :tool-calls-count (count tool-calls)
     :distinct-tools distinct-tools
     :input-tokens in-toks
     :output-tokens out-toks
     :reasoning-tokens reason-toks
     :cache-read-tokens cache-toks
     :cost-usd cost-val
     :head-hash (:trace/deliverable-cid tr)}))

(defn verify-bundle-cryptography
  "Mechanically verifies Trace v3 hash-chain continuity (`mealy.meta.harness/verify-trace-chain?`)
   and Ed25519 signature (`bitecho.crypto/verify` over canonical Fressian payload).
   Supports both `#:showcase{...}` and unnamespaced bundle maps."
  [bundle]
  (let [tr (or (:showcase/trace-v3 bundle) (:trace-v3 bundle))
        deliv (or (:showcase/deliverable bundle) (:deliverable bundle))
        evs (:trace/events tr)
        head (:trace/deliverable-cid tr)
        chain-ok? (boolean (and (seq evs)
                                (string? head)
                                (meta-harness/verify-trace-chain? evs head)))
        sig-ok? (boolean (and (map? tr)
                              (string? (:trace/actor-pubkey tr))
                              (string? (:trace/sig tr))
                              (crypto/verify (:trace/actor-pubkey tr)
                                             (fressian/canonical-signing-bytes
                                              (bm/trace-attestation-payload tr))
                                             (:trace/sig tr))))
        head-match? (boolean (and (string? head) (= head (:trace-head-hash deliv))))]
    {:chain-ok? chain-ok?
     :sig-ok? sig-ok?
     :head-match? head-match?}))

(defn- check-negative-controls-ok?
  [nc]
  (and (map? nc)
       (= :claimant-ineligible (:unconsented-claim-error nc))
       (= :claimant-ineligible (:mock-claim-error nc))
       (= [] (:unconsented-trace-events nc))
       (= 2 (:unconsented-dropped-no-consent nc))
       (= :trace-signature-invalid (:tamper-error nc))
       (= :trace-replay-rejected (:replay-error nc))))

(defn bundle->matrix-cell
  "Converts a showcase execution bundle (plus optional override metadata `:tier`, `:track`,
   `:wall-ms`, `:artifact-cid`, `:failure-category`, `:rate-card`, `:network-ech`,
   `:include-escrow-burn?`) into a normalized `matrix-cell-v1` map, performing
   mechanical cryptographic, secret-hygiene, Track C/D milestone, ECH unit-economics,
   and escrow verification."
  ([bundle] (bundle->matrix-cell bundle nil))
  ([bundle {:keys [tier track wall-ms artifact-cid failure-category turns malformed-jsonl
                   rate-card network-ech include-escrow-burn?]}]
   (let [tr (or (:showcase/trace-v3 bundle) (:trace-v3 bundle))
         deliv (or (:showcase/deliverable bundle) (:deliverable bundle))
         totals (or (:showcase/settled-totals bundle) (:settled-totals bundle) {})
         nc (or (:showcase/negative-controls bundle) (:negative-controls bundle))
         crypto-res (verify-bundle-cryptography bundle)
         secret-free? (trace-secret-free? tr deliv)
         tr-metrics (if (map? tr)
                      (extract-trace-metrics tr)
                      {:events-count 0 :tool-calls-count 0 :input-tokens 0
                       :output-tokens 0 :reasoning-tokens 0 :cache-read-tokens 0 :cost-usd 0.0})
         harness (str (or (:trace/harness tr)
                          (:cap-harness bundle)
                          (some-> (:harness bundle) name)
                          "unknown"))
         model (str (or (:trace/model tr)
                        (:showcase/model bundle)
                        (:model bundle)
                        "unknown"))
         scenario-id (str (or (:trace/scenario-id tr)
                              (:scenario-id bundle)
                              "unknown"))
         cell-track (or track
                        (:track bundle)
                        (cond
                          (str/includes? scenario-id "session-handshake") :track-d
                          (str/includes? scenario-id "onboarding") :track-c
                          (str/includes? scenario-id "code-fix") :track-b
                          :else :track-a))
         tc-eval (when (= :track-c cell-track)
                   (evaluate-track-c-milestones deliv tr))
         td-eval (when (= :track-d cell-track)
                   (evaluate-track-d-milestones deliv tr))
         ms-eval (or tc-eval td-eval)
         settled-ech (safe-nonneg-long (:settled-ech totals))
         burned-ech (safe-nonneg-long (:burned-ech totals))
         locked-ech (safe-nonneg-long (:locked-ech totals))
         escrow-conserved? (and (zero? locked-ech) (= 1000 (+ settled-ech burned-ech)))
         bundle-ok? (boolean (or (:showcase/ok? bundle) (:ok? bundle)))
         deliv-ok? (case cell-track
                     :track-d (and (true? (:session-ok deliv))
                                   (true? (:supervised-compliant? td-eval))
                                   (= 5 (:milestones-passed td-eval)))
                     :track-c (and (true? (:onboarding-ok deliv))
                                   (true? (:supervised-compliant? tc-eval))
                                   (= 6 (:milestones-passed tc-eval)))
                     :track-b (true? (:fix-ok deliv))
                     (or (true? (:audit-ok deliv)) (true? (:fix-ok deliv))))
         pass? (boolean (and bundle-ok?
                             deliv-ok?
                             secret-free?
                             (:chain-ok? crypto-res)
                             (:sig-ok? crypto-res)
                             (:head-match? crypto-res)
                             escrow-conserved?))
         cell-tier (or tier
                       (let [low-m (str/lower-case model)
                             low-h (str/lower-case harness)]
                         (cond
                           (str/includes? low-m ":free") :free
                           (str/starts-with? low-m "openrouter/free") :free
                           (or (str/includes? low-h "einsum")
                               (str/includes? low-m "einsum")
                               (str/includes? low-h "llama")
                               (str/includes? low-h "hatch")) :local
                           (or (str/includes? low-m "gemini-4-hydrogen")
                               (str/includes? low-h "agy")) :baseline
                           :else :paid)))
         fail-cat (cond
                    (not secret-free?) :secret-leak-detected
                    (and (= :track-c cell-track) (false? (:supervised-compliant? tc-eval))) :autonomous-policy-violation
                    (and (= :track-d cell-track) (false? (:supervised-compliant? td-eval))) :autonomous-policy-violation
                    (some? failure-category) failure-category
                    pass? :ok
                    :else :unknown-error)
         wall-val (safe-nonneg-long (or wall-ms 0))
         raw-cost (double (if (#{:free :local} cell-tier) 0.0 (:cost-usd tr-metrics)))
         trace-bytes (if (map? tr)
                       (let [s (pr-str tr)]
                         #?(:clj (count (.getBytes s "UTF-8"))
                            :cljs (.-length (.encode (js/TextEncoder.) s))))
                       0)
         ech-econ (compute-ech-economics
                   {:model model
                    :tier cell-tier
                    :input-tokens (:input-tokens tr-metrics)
                    :output-tokens (:output-tokens tr-metrics)
                    :reasoning-tokens (:reasoning-tokens tr-metrics)
                    :cache-read-tokens (:cache-read-tokens tr-metrics)
                    :wall-ms wall-val
                    :cost-usd raw-cost
                    :trace-bytes trace-bytes
                    :pass? pass?
                    :milestones-passed (:milestones-passed ms-eval)
                    :burned-ech burned-ech}
                   {:rate-card rate-card
                    :network-ech network-ech
                    :include-escrow-burn? include-escrow-burn?})]
     (cond-> {:cell/version 1
              :cell/id (str harness "@" model "::" scenario-id)
              :harness harness
              :model model
              :tier cell-tier
              :track cell-track
              :scenario-id scenario-id
              :artifact-cid artifact-cid
              :pass? pass?
              :failure-category fail-cat
              :secret-free? secret-free?
              :chain-ok? (:chain-ok? crypto-res)
              :sig-ok? (:sig-ok? crypto-res)
              :head-match? (:head-match? crypto-res)
              :escrow-conserved? escrow-conserved?
              :negative-controls-ok? (check-negative-controls-ok? nc)
              :settled-ech settled-ech
              :burned-ech burned-ech
              :turns (safe-nonneg-long (or turns 1))
              :wall-ms wall-val
              :malformed-jsonl (safe-nonneg-long (or malformed-jsonl 0))
              :events-count (:events-count tr-metrics)
              :tool-calls-count (:tool-calls-count tr-metrics)
              :input-tokens (:input-tokens tr-metrics)
              :output-tokens (:output-tokens tr-metrics)
              :reasoning-tokens (:reasoning-tokens tr-metrics)
              :cache-read-tokens (:cache-read-tokens tr-metrics)
              :cost-usd raw-cost
              :ech-economics ech-econ
              :head-hash (:head-hash tr-metrics)}
       ms-eval (merge ms-eval)))))

(defn validate-matrix-cell
  "Fail-closed validator for a single `matrix-cell-v1` entry."
  [cell]
  (let [errs (cond-> []
               (not (map? cell)) (conj :not-a-map)
               (not= 1 (:cell/version cell)) (conj :invalid-cell-version)
               (or (not (string? (:harness cell))) (str/blank? (:harness cell))) (conj :invalid-harness)
               (or (not (string? (:model cell))) (str/blank? (:model cell))) (conj :invalid-model)
               (not (contains? valid-tiers (:tier cell))) (conj :invalid-tier)
               (and (some? (:track cell)) (not (contains? valid-tracks (:track cell)))) (conj :invalid-track)
               (not (contains? valid-failure-categories (:failure-category cell))) (conj :invalid-failure-category)
               (false? (:secret-free? cell)) (conj :secret-leak-detected)
               (and (#{:track-c :track-d} (:track cell)) (false? (:supervised-compliant? cell))) (conj :autonomous-policy-violation)
               (not (boolean? (:pass? cell))) (conj :invalid-pass-flag)
               (not (safe-int64? (:wall-ms cell))) (conj :invalid-wall-ms)
               (not (safe-int64? (:reasoning-tokens cell))) (conj :invalid-reasoning-tokens))]
    (if (seq errs)
      {:ok? false
       :error :invalid-matrix-cell
       :diagnose {:effect :diagnose :reason :invalid-matrix-cell :errors errs :cell-id (:cell/id cell)}}
      {:ok? true :cell cell})))

(defn aggregate-matrix
  "Aggregates validated `matrix-cell-v1` maps into a sorted `matrix-result-v1` summary
   with counted `:diagnostics` on any rejected cells (zero silent drops)."
  [cells {:keys [matrix-id scenario-id generated-at-ms]
          :or {matrix-id "hive-matrix-v1"
               scenario-id "real-cli-matrix-v1"
               generated-at-ms 0}}]
  (let [{:keys [valid diags]}
        (reduce (fn [acc c]
                  (let [v (validate-matrix-cell c)]
                    (if (:ok? v)
                      (update acc :valid conj (:cell v))
                      (update acc :diags conj (:diagnose v)))))
                {:valid [] :diags []}
                (or cells []))
        sorted-cells (vec (sort-by (fn [c]
                                     [(name (or (:track c) :track-a))
                                      (if (:pass? c) 0 1)
                                      (name (:tier c))
                                      (:harness c)
                                      (:model c)])
                                   valid))
        passed (count (filter :pass? sorted-cells))
        crypto-ok (count (filter #(and (:chain-ok? %) (:sig-ok? %)) sorted-cells))
        by-harness (into (sorted-map)
                         (map (fn [[h cs]]
                                [h {:total (count cs)
                                    :passed (count (filter :pass? cs))}]))
                         (group-by :harness sorted-cells))
        by-tier (into (sorted-map)
                      (map (fn [[t cs]]
                             [t {:total (count cs)
                                 :passed (count (filter :pass? cs))}]))
                      (group-by :tier sorted-cells))
        by-track (into (sorted-map)
                       (map (fn [[tr cs]]
                              [(or tr :track-a) {:total (count cs)
                                                 :passed (count (filter :pass? cs))}]))
                       (group-by :track sorted-cells))]
    {:ok? (empty? diags)
     :matrix/version 1
     :matrix/id matrix-id
     :scenario-id scenario-id
     :generated-at-ms (safe-nonneg-long generated-at-ms)
     :summary {:total-cells (count sorted-cells)
               :passed-cells passed
               :failed-cells (- (count sorted-cells) passed)
               :crypto-verified-cells crypto-ok
               :by-harness by-harness
               :by-tier by-tier
               :by-track by-track}
     :cells sorted-cells
     :diagnostics diags}))

(defn render-markdown-leaderboard
  "Renders a clean Markdown leaderboard table from a `matrix-result-v1` report."
  [matrix-res]
  (let [hdr "| Track | Harness | Model | Tier | Pass | MS | Chain/Sig | Tools | Reason Toks | Wall (ms) | Cost ($) | Outcome |\n| :--- | :--- | :--- | :--- | :---: | :---: | :---: | ---: | ---: | ---: | ---: | :--- |"
        rows (map (fn [c]
                    (let [ms-str (if (some? (:milestones-passed c))
                                   (str (:milestones-passed c) "/" (or (:milestones-total c) 6))
                                   "-")]
                      (str "| " (name (or (:track c) :track-a))
                           " | " (:harness c)
                           " | " (:model c)
                           " | " (name (:tier c))
                           " | " (if (:pass? c) "PASS" "FAIL")
                           " | " ms-str
                           " | " (if (and (:chain-ok? c) (:sig-ok? c)) "OK" "ERR")
                           " | " (:tool-calls-count c)
                           " | " (:reasoning-tokens c)
                           " | " (:wall-ms c)
                           " | " (:cost-usd c)
                           " | " (name (:failure-category c)) " |")))
                  (:cells matrix-res))]
    (str/join "\n" (cons hdr rows))))

(defn- cell-total-ech
  [cell]
  (double (or (get-in cell [:ech-economics :total-ech])
              (:total-ech (compute-ech-economics cell))
              0.0)))

(defn compare-prompt-generations
  "Pure A/B in-context prompt-optimization scorecard comparing `baseline-report` (`v0`)
   against `candidate-report` (`v1`/`v2`), ranked by `pass? -> ech-per-pass -> wall-ms`
   and failing closed (`:gate-passed? false`) on any pass->fail regression, secret leak,
   or supervised-policy violation."
  [baseline-report candidate-report]
  (let [key-fn (fn [c] [(or (:track c) :track-a) (:harness c) (:model c) (:scenario-id c)])
        b-cells (or (:cells baseline-report) [])
        c-cells (or (:cells candidate-report) [])
        b-map (into {} (map (fn [c] [(key-fn c) c])) b-cells)
        c-map (into {} (map (fn [c] [(key-fn c) c])) c-cells)
        matched-keys (vec (filter #(contains? c-map %) (keys b-map)))
        per-cell (mapv (fn [k]
                         (let [bc (get b-map k)
                               cc (get c-map k)
                               b-ech (cell-total-ech bc)
                               c-ech (cell-total-ech cc)
                               b-wall (double (safe-nonneg-long (:wall-ms bc)))
                               c-wall (double (safe-nonneg-long (:wall-ms cc)))
                               reg? (and (true? (:pass? bc)) (not (true? (:pass? cc))))
                               imp? (and (not (true? (:pass? bc))) (true? (:pass? cc)))]
                           {:key k
                            :cell/id (:cell/id cc)
                            :track (:track cc)
                            :harness (:harness cc)
                            :model (:model cc)
                            :baseline-pass? (true? (:pass? bc))
                            :candidate-pass? (true? (:pass? cc))
                            :regression? reg?
                            :improved? imp?
                            :baseline-ech (round4 b-ech)
                            :candidate-ech (round4 c-ech)
                            :ech-delta (round4 (- c-ech b-ech))
                            :baseline-wall-ms (long b-wall)
                            :candidate-wall-ms (long c-wall)
                            :wall-delta-ms (long (- c-wall b-wall))
                            :tool-delta (- (long (or (:tool-calls-count cc) 0))
                                           (long (or (:tool-calls-count bc) 0)))}))
                       matched-keys)
        regressions (vec (filter :regression? per-cell))
        improvements (vec (filter :improved? per-cell))
        b-cnt (count b-cells)
        c-cnt (count c-cells)
        b-pass (count (filter :pass? b-cells))
        c-pass (count (filter :pass? c-cells))
        b-rate (if (pos? b-cnt) (/ (double b-pass) b-cnt) 0.0)
        c-rate (if (pos? c-cnt) (/ (double c-pass) c-cnt) 0.0)
        b-tot-ech (reduce + 0.0 (map cell-total-ech b-cells))
        c-tot-ech (reduce + 0.0 (map cell-total-ech c-cells))
        b-ech-per-pass (when (pos? b-pass) (/ b-tot-ech b-pass))
        c-ech-per-pass (when (pos? c-pass) (/ c-tot-ech c-pass))
        b-avg-wall (if (pos? b-cnt) (/ (reduce + 0.0 (map #(safe-nonneg-long (:wall-ms %)) b-cells)) b-cnt) 0.0)
        c-avg-wall (if (pos? c-cnt) (/ (reduce + 0.0 (map #(safe-nonneg-long (:wall-ms %)) c-cells)) c-cnt) 0.0)
        pct-save (fn [b c]
                   (if (and (number? b) (number? c) (pos? b))
                     (round4 (* 100.0 (/ (- b c) b)))
                     0.0))
        secret-viol? (some #(false? (:secret-free? %)) c-cells)
        auto-viol? (some #(false? (:supervised-compliant? %)) c-cells)
        gate-passed? (boolean (and (empty? regressions)
                                   (>= c-rate b-rate)
                                   (not secret-viol?)
                                   (not auto-viol?)
                                   (pos? c-cnt)))]
    {:scorecard/version 1
     :baseline-id (:matrix/id baseline-report)
     :candidate-id (:matrix/id candidate-report)
     :matched-count (count per-cell)
     :baseline-pass-rate (round4 b-rate)
     :candidate-pass-rate (round4 c-rate)
     :pass-delta (round4 (- c-rate b-rate))
     :baseline-total-ech (round4 b-tot-ech)
     :candidate-total-ech (round4 c-tot-ech)
     :ech-savings-pct (pct-save b-tot-ech c-tot-ech)
     :baseline-ech-per-pass (when b-ech-per-pass (round4 b-ech-per-pass))
     :candidate-ech-per-pass (when c-ech-per-pass (round4 c-ech-per-pass))
     :ech-per-pass-savings-pct (pct-save b-ech-per-pass c-ech-per-pass)
     :baseline-avg-wall-ms (Math/round b-avg-wall)
     :candidate-avg-wall-ms (Math/round c-avg-wall)
     :wall-savings-pct (pct-save b-avg-wall c-avg-wall)
     :regressions regressions
     :improvements improvements
     :secret-violation? (boolean secret-viol?)
     :autonomous-violation? (boolean auto-viol?)
     :gate-passed? gate-passed?
     :per-cell-deltas per-cell}))

