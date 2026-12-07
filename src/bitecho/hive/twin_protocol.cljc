(ns bitecho.hive.twin-protocol
  "Pure Sans-IO Digital Twin Wire Protocol, Prompt Builders & Verdict Parser (`.cljc`).

   Shared by BOTH the in-memory simulation shell and distributed Mealy agents
   running over the live Bitecho devnet so zero prompt formatting, verdict parsing,
   or envelope framing lives in any I/O shell."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:const PROTOCOL-VERSION
  "Canonical wire protocol identifier for distributed Hive digital twin runs."
  "hive-twin-v1")

(def ^:const ENVELOPE-PREFIX
  "Deterministic wire prefix tagging Hive digital twin envelopes inside Bitecho DMs."
  "HIVE-TWIN-V1 ")

(def advisory-invariants
  "Non-negotiable advisory-only flags stamped on every wire envelope."
  {:advisory-only? true
   :real-consent-required? true
   :simulated-consent-counts-as-real? false})

(def valid-envelope-kinds
  "Allowed wire envelope `:kind` values."
  #{:twin/turn-request
    :twin/turn-response
    :twin/amendment-request
    :twin/amendment-response})

;; ---------------------------------------------------------------------------
;; Wire Envelope Codec (Lossless EDN over Bitecho DM / In-Memory Fabric)
;; ---------------------------------------------------------------------------

(defn make-correlation-id
  "Deterministic idempotency key for a dispatched seat turn or amendment."
  [run-id round stage seat generation]
  (str run-id ":r" (long round) ":" (name stage) ":" (name seat) ":g" (long generation)))

(defn encode-envelope
  "Encodes a twin protocol map into a tagged wire string stamped with
   `PROTOCOL-VERSION` and hard advisory-only invariants."
  [envelope]
  (when-not (and (map? envelope) (contains? valid-envelope-kinds (:kind envelope)))
    (throw (ex-info "Invalid twin protocol envelope" {:envelope envelope})))
  (let [stamped (merge envelope
                       {:protocol PROTOCOL-VERSION}
                       advisory-invariants)]
    (str ENVELOPE-PREFIX (pr-str stamped))))

(defn decode-envelope
  "Decodes a tagged wire string back into a validated twin protocol map.
   Returns `nil` (never throws) for non-protocol messages (e.g. pleasantries or chatter)
   so agents can drop them with a counted `:diagnose` and zero ping-pong."
  [raw-text]
  (when (and (string? raw-text) (str/starts-with? raw-text ENVELOPE-PREFIX))
    (try
      (let [parsed (edn/read-string (subs raw-text (count ENVELOPE-PREFIX)))]
        (when (and (map? parsed)
                   (= PROTOCOL-VERSION (:protocol parsed))
                   (contains? valid-envelope-kinds (:kind parsed))
                   (true? (:advisory-only? parsed))
                   (true? (:real-consent-required? parsed))
                   (false? (:simulated-consent-counts-as-real? parsed)))
          parsed))
      (catch #?(:clj Exception :cljs :default) _
        nil))))

;; ---------------------------------------------------------------------------
;; Pure Prompt Builders (Extracted from twin-runner.clj)
;; ---------------------------------------------------------------------------

(def ^:const MAX-INBOX-EXCERPT-CHARS
  "Maximum character length per prior-discussion excerpt so wire DMs stay well below Bitecho's 16 KiB mesh envelope cap."
  280)

(defn- truncate-excerpt
  [s max-chars]
  (let [clean (str/replace (str (or s "")) #"\s+" " ")]
    (if (> (count clean) max-chars)
      (str (subs clean 0 max-chars) "...")
      clean)))

(defn build-seat-turn-prompt
  "Pure deterministic prompt builder for a D41 seat turn.
   When `blind?` is true (e.g. blind Round 1), peer messages from `:obs/inbox`
   are mechanically excluded (`Peer Outputs Visible: []`).
   In Round 2+, prior discussion excerpts are bounded to `MAX-INBOX-EXCERPT-CHARS`
   so every `HIVE-TWIN-V1` wire envelope stays well below the Bitecho mesh cap.
   MEALY-BIP-002 (L1/Gate 3): Tool-suppression directives are removed so every twin can
   inspect referenced files/specs via `agy`'s native tool loop. When `(:delta? opts)` is
   true (Turns 2+ on a 1:1 streaming `agy` session), omits the repeated values/persona/proposal
   header and sends strictly newly arrived peer turns + current stage instruction."
  ([values-text twin-prompt-text obs]
   (build-seat-turn-prompt values-text twin-prompt-text obs false nil))
  ([values-text twin-prompt-text obs blind?]
   (build-seat-turn-prompt values-text twin-prompt-text obs blind? nil))
  ([values-text twin-prompt-text obs blind? opts]
   (let [stage (:obs/stage obs)
         rnd (:obs/round obs)
         delta? (boolean (:delta? opts))
         recent (when-not blind?
                  (->> (:obs/inbox obs)
                       (take-last 5)
                       (map (fn [{:keys [from round stage content]}]
                              (str "- [" (name from) " R" round "/" (name stage) "]: "
                                   (truncate-excerpt content MAX-INBOX-EXCERPT-CHARS))))
                       (str/join "\n")))
         task-line (case stage
                     :present "Task (PRESENT): In 2-3 concise sentences, frame or react to the proposal's core intent from your seat."
                     :questions "Task (CLARIFYING QUESTIONS): Ask 1-2 sharp clarifying questions (or say 'No clarifying questions.') in <= 3 sentences."
                     :reactions "Task (REACTION ROUND): Give your brief candid reaction (<= 3 sentences) from your seat."
                     :consent-round "Task (CONSENT ROUND): Start your response on line 1 with EXACTLY ONE of: CONSENT | CONSENT-WITH-ADDENDUM | PARAMOUNT-OBJECTION — followed by 1-3 sentences explaining your verdict (if addendum, list concrete flag F-1; if paramount objection, state concrete harm-to-aim and fix)."
                     "Respond concisely in <= 3 sentences.")
         include-proposal? (boolean
                            (or (:include-proposal? opts)
                                (and (contains? opts :last-seen-proposal-cid)
                                     (not= (:last-seen-proposal-cid opts) (:obs/proposal-cid obs)))
                                (and (not (contains? opts :last-seen-proposal-cid))
                                     (> (long (or rnd 1)) 1)
                                     (= stage :present))))]
     (if delta?
       (str "=== TURN DELTA (Phase: " (name (:obs/phase obs)) " | Round: " rnd " | Stage: " (name stage) ") ===\n"
            (when include-proposal?
              (str "Current Proposal (SHA-256: " (:obs/proposal-cid obs) "):\n"
                   (:obs/proposal-text obs) "\n\n"))
            (when (and (not blind?) (not (str/blank? recent)))
              (str "New Peer Discussion:\n" recent "\n\n"))
            task-line)
       (str "=== SHARED VALUES (Bitecho) ===\n"
            values-text
            "\n\n=== YOUR DIGITAL TWIN PROMPT ===\n"
            twin-prompt-text
            "\n\n=== SIMULATION CONTEXT (ADVISORY ONLY; SIMULATED CONSENT IS NEVER REAL CONSENT) ===\n"
            "Phase: " (name (:obs/phase obs)) " | Round: " rnd " | Stage: " (name stage)
            (when blind? " | BLIND ROUND 1 (Peer Outputs Visible: [])")
            "\n"
            "Current Proposal (SHA-256: " (:obs/proposal-cid obs) "):\n" (:obs/proposal-text obs) "\n\n"
            (when (and (not blind?) (not (str/blank? recent)))
              (str "Prior Circle Discussion:\n" recent "\n\n"))
            task-line)))))

(defn build-amendment-prompt
  "Pure deterministic prompt builder for the proposer's `:amendment-loop` rewrite.
   Prioritizes `:consent-round` feedback (where paramount objections and addendum
   flags live) and bounds excerpts to `MAX-INBOX-EXCERPT-CHARS` so the wire DM
   always stays well below Bitecho's 16 KiB mesh envelope cap."
  [values-text proposer-prompt current-proposal recent-turns]
  (let [consent-turns (filter #(= :consent-round (:stage %)) recent-turns)
        selected (if (seq consent-turns)
                   (take-last 5 consent-turns)
                   (take-last 5 recent-turns))
        feedback (->> selected
                      (map (fn [{:keys [actor-id stage action]}]
                             (str "- [" (name actor-id) "/" (name stage) "]: "
                                  (truncate-excerpt (or (:action/content action)
                                                        (:action/raw-output action))
                                                    MAX-INBOX-EXCERPT-CHARS))))
                      (str/join "\n"))]
    (str "=== SHARED VALUES (Bitecho) ===\n"
         values-text
         "\n\n=== YOUR DIGITAL TWIN PROMPT ===\n"
         proposer-prompt
         "\n\n=== AMENDMENT LOOP (ADVISORY SIMULATION) ===\n"
         "You are rewriting the proposal after Round feedback so it resolves EVERY paramount objection and addendum flag concretely.\n\n"
         "Previous Proposal:\n" current-proposal "\n\n"
         "Circle Consent Objections & Addenda:\n" feedback "\n\n"
         "Task: Output ONLY the complete, rewritten, self-contained proposal text (<= 3000 chars, tight and concrete: directly resolve every paramount objection and addendum flag with exact invariants, failure modes, and boundaries; preserve all stated non-goals, advisory-only boundary, and real Stage 2 review gates). Do NOT include meta-commentary.")))

;; ---------------------------------------------------------------------------
;; Pure Consent Verdict Parser
;; ---------------------------------------------------------------------------

(defn- classify-verdict-line
  [upper-str]
  (cond
    (re-find #"PARAMOUNT[-_\s]OBJECTION" upper-str) :paramount-objection
    (or (re-find #"CONSENT[-_\s]WITH[-_\s]ADDENDUM" upper-str)
        (re-find #"CONSENT[-_\s]WITH[-_\s]FLAGS" upper-str)) :consent-with-addendum
    (re-find #"\bCONSENT\b" upper-str) :consent
    :else nil))

(defn parse-consent-verdict
  "Parses a twin's raw consent-round completion into a typed R-1 `:protocol-act`.
   Inspects the first non-blank line first so body phrases like 'I see no paramount
   objection' never override an explicit line-1 `CONSENT` or `CONSENT-WITH-ADDENDUM`."
  [actor raw-text]
  (let [text (str (or raw-text ""))
        first-line (or (->> (str/split-lines text)
                            (map str/trim)
                            (remove str/blank?)
                            first)
                       "")
        verdict (or (classify-verdict-line (str/upper-case first-line))
                    (classify-verdict-line (str/upper-case text))
                    :consent)]
    (case verdict
      :paramount-objection
      {:action/type :protocol-act
       :action/content text
       :action/protocol {:verb :paramount-objection
                         :harm-to-aim (subs text 0 (min 280 (count text)))
                         :fix "Address objection in amendment round"}
       :action/raw-output text}

      :consent-with-addendum
      {:action/type :protocol-act
       :action/content text
       :action/protocol {:verb :consent-with-addendum
                         :flags [{:id (str "F-" (name actor))
                                  :text (subs text 0 (min 240 (count text)))
                                  :owner actor
                                  :target-milestone "Run-1"}]}
       :action/raw-output text}

      {:action/type :protocol-act
       :action/content text
       :action/protocol {:verb :consent}
       :action/raw-output text})))

;; ---------------------------------------------------------------------------
;; Pure Candidate-Rehearsal Helpers (BIP-028 Step 3 Advisory Rehearsal)
;; ---------------------------------------------------------------------------

(def ^:const MAX-CANDIDATE-EXCERPT-CHARS
  "Maximum character length per candidate patch/telemetry excerpt so wire DMs
   stay well below Bitecho's 16 KiB mesh envelope cap."
  1200)

(defn parse-candidate-telemetry-green
  "Pure fail-closed parser for verified candidate soak telemetry artifacts (EDN or JSON).
   Never defaults to `true` on missing, malformed, or ambiguous input."
  [raw-text]
  (let [s (str/trim (str (or raw-text "")))]
    (if (str/blank? s)
      {:green? false :reason :telemetry-empty}
      (let [edn-map (try
                      (let [v (edn/read-string s)]
                        (when (map? v) v))
                      (catch #?(:clj Exception :cljs :default) _ nil))
            edn-signal (when edn-map
                         (first (remove nil?
                                        [(:telemetry-green? edn-map)
                                         (:all-green? edn-map)
                                         (:pass? edn-map)
                                         (:ok? edn-map)
                                         (get edn-map "telemetry_green")
                                         (get edn-map "all_green")
                                         (get edn-map "pass")
                                         (get edn-map "ok")])))
            json-false? (boolean (re-find #"\"(?:telemetry_green|all_green|pass|ok)\"\s*:\s*false\b" s))
            json-true? (boolean (re-find #"\"(?:telemetry_green|all_green|pass|ok)\"\s*:\s*true\b" s))]
        (cond
          (boolean? edn-signal)
          {:green? edn-signal
           :reason (if edn-signal :verified-green :telemetry-reported-not-green)}

          json-false?
          {:green? false :reason :telemetry-reported-not-green}

          json-true?
          {:green? true :reason :verified-green}

          :else
          {:green? false :reason :telemetry-parse-or-missing-signal})))))

(defn build-candidate-proposal-text
  "Pure deterministic helper appending bounded candidate rehearsal artifact metadata
   (verified patch CID + soak telemetry CID) to `base-proposal-text`.
   Returns `base-proposal-text` unchanged when neither CID is provided."
  [base-proposal-text {:keys [patch-cid patch-text telemetry-cid telemetry-text telemetry-green?]}]
  (if-not (or patch-cid telemetry-cid)
    (str (or base-proposal-text ""))
    (str (or base-proposal-text "")
         "\n\n=== CANDIDATE REHEARSAL ARTIFACTS (ADVISORY ONLY; SIMULATED CONSENT IS NEVER REAL CONSENT) ===\n"
         (when patch-cid
           (str "- Candidate Patch CID: " patch-cid "\n"
                "- Patch Excerpt:\n" (truncate-excerpt patch-text MAX-CANDIDATE-EXCERPT-CHARS) "\n"))
         (when telemetry-cid
           (str "- Soak Telemetry CID: " telemetry-cid "\n"
                "- Telemetry Green: " (if (true? telemetry-green?) "true" "false") "\n"
                "- Telemetry Excerpt:\n" (truncate-excerpt telemetry-text MAX-CANDIDATE-EXCERPT-CHARS) "\n")))))
