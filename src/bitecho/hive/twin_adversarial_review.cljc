(ns bitecho.hive.twin-adversarial-review
  "Pure Sans-IO Core (AGENTS.md Rules 2, 4, 5) for Phase 2b:
   Anti-Bloat Adversarial Twin Review -> Revise -> Re-Review Fixed-Point Loop.

   Hard Invariant: Twin adversarial review produces auditable review provenance
   (`:advisory-only? true`) and NEVER replaces real Circle Stage 2 consent."
  (:require [bitecho.hive.env :as env]
            [clojure.string :as str]))

(def severity-rank
  "Ordered severity ranks for floor comparison."
  {:critical 4
   :high 3
   :medium 2
   :low 1})

(def default-reviewers
  "Default pair of dedicated adversarial reviewer twin roles."
  [:security-reviewer :spec-parity-reviewer])

(def prompt-templates-v1
  "Canonical, strictly domain-general v1 anti-bloat prompt templates (CID-addressed)."
  {:author
   (str "SURGICAL SCOPE RULE (MANDATORY):\n"
        "- Touch ONLY the files strictly required by the specification.\n"
        "- Prefer minimal in-place edits over creating new modules, abstractions, or unrelated refactors.\n"
        "- Do NOT modify untouched runtimes or out-of-scope files unless the specification explicitly names them.\n"
        "- Follow AGENTS.md Rules 1-6 (Strict TDD, pure Sans-IO .cljc core, format 0 diff, lint 0/0, Rule 4/5/6).\n")

   :revision
   (str "SURGICAL REVISION FENCE (MANDATORY):\n"
        "- Close ONLY CRITICAL, HIGH, and MEDIUM blocking findings (ignore LOWs).\n"
        "- Fix in-place; do NOT touch new files or unrelated runtimes.\n"
        "- Target net delta <= 250 lines per revision round; prefer deleting/simplifying over adding new abstractions.\n"
        "- If a finding demands touching an out-of-scope file/runtime not named in the spec, mark it OUT-OF-SCOPE instead of expanding the patch.\n")

   :security-reviewer
   (str "You are Adversarial Twin Reviewer A (Security, Rule 4/5 Lifecycle & Anti-Amplification).\n"
        "Hunt mercilessly for:\n"
        "- Rule 4 split liveness authority, generation wipes (`dissoc`), stale callbacks (`gen < current`), side effects inside `swap!`.\n"
        "- Rule 5 silent drops, swallowed exceptions, missing `:diagnose` counters, FD/socket leaks.\n"
        "- Anti-amplification / DoS / unbounded maps / O(N^2) scans / CLJS `sorted-map` mixed-key pitfalls.\n"
        "- Flag as `**ID:** BLOAT-1 | **Severity:** HIGH` any revision touching files outside the spec scope or adding >250 net lines without closing a blocker.\n")

   :spec-parity-reviewer
   (str "You are Adversarial Twin Reviewer B (Spec Parity, In-Scope Runtime Parity & Rule 6).\n"
        "Audit mercilessly for:\n"
        "- Item-by-item parity ONLY for the runtimes/files explicitly named in the specification (do NOT demand parity in untouched runtimes unless the spec names them).\n"
        "- Rule 6 ops scripts, docs, and CLI flag inventory parity for flags/features in scope.\n"
        "- Rule 1 test honesty (prove suppression/bounds/invariants, not just counters).\n"
        "- Flag as `**ID:** BLOAT-1 | **Severity:** HIGH` any revision touching files outside the spec scope or adding >250 net lines without closing a blocker.\n")})

(defn prompt-template-cids
  "Returns deterministic 64-char SHA-256 CIDs for each canonical prompt template."
  ([] (prompt-template-cids prompt-templates-v1))
  ([templates]
   (into {} (map (fn [[k v]] [k (env/sha256-str v)]) templates))))

(defn severity-blocks?
  "Returns true iff `severity` meets or exceeds `severity-floor`.
   Axiom N2: unknown/unrecognized severities fail closed (treated as blocking)."
  [severity severity-floor]
  (if-not (contains? severity-rank severity)
    true
    (let [s-rank (long (get severity-rank severity))
          f-rank (long (get severity-rank (or severity-floor :medium) 2))]
      (>= s-rank f-rank))))

(defn count-severities
  "Counts findings by severity keyword `{:critical n :high n :medium n :low n}`.
   Axiom N2: unknown severities are counted as `:high` (never silently dropped)."
  [findings]
  (reduce (fn [acc f]
            (let [sev (:severity f)]
              (if (contains? severity-rank sev)
                (update acc sev inc)
                (update acc :high inc))))
          {:critical 0 :high 0 :medium 0 :low 0}
          findings))

(defn blocking-findings
  "Filters `findings` to those meeting or exceeding `severity-floor`."
  [findings severity-floor]
  (vec (filter #(severity-blocks? (:severity %) severity-floor) findings)))

(defn blocking-findings-count
  "Returns the count of blocking findings at or above `severity-floor`."
  [findings severity-floor]
  (count (blocking-findings findings severity-floor)))

(defn parse-adversarial-review
  "Purely parses structured adversarial reviewer output into `{:findings [...] :counts {...} :unparseable? bool}`.
   Axiom N1: if zero structured findings are parsed AND the output does NOT contain an explicit
   `FIXED-POINT PASS` verdict marker, fails closed by synthesizing a HIGH `:unparseable-review-output` finding."
  [text]
  (let [s (str (or text ""))
        lines (str/split-lines s)
        explicit-pass? (boolean (re-find #"(?i)FIXED-POINT\s+PASS" s))
        raw-findings
        (reduce
         (fn [acc line]
           (if-let [[_ id sev-str loc summary]
                    (re-find #"(?i)\*\*ID:\*\*\s*`?([^`|]+?)`?\s*\|\s*\*\*Severity:\*\*\s*`?(CRITICAL|HIGH|MEDIUM|LOW)`?\s*\|\s*\*\*Location:\*\*\s*`?([^`|]+?)`?\s*\|\s*(.+)$"
                             line)]
             (conj acc {:id (str/trim id)
                        :severity (keyword (str/lower-case (str/trim sev-str)))
                        :location (str/trim loc)
                        :summary (str/trim summary)})
             (if-let [[_ id sev-str summary]
                      (re-find #"(?i)^#{2,4}\s+([A-Z0-9-]+)\s+[—-]\s+(CRITICAL|HIGH|MEDIUM|LOW)\s*:\s*(.+)$"
                               line)]
               (conj acc {:id (str/trim id)
                          :severity (keyword (str/lower-case (str/trim sev-str)))
                          :location "unspecified"
                          :summary (str/trim summary)})
               acc)))
         []
         lines)
        unparseable? (and (empty? raw-findings) (not explicit-pass?))
        findings (if unparseable?
                   [{:id "PARSE-1"
                     :severity :high
                     :location "reviewer-output"
                     :summary "Unparseable reviewer output: missing structured findings and explicit FIXED-POINT PASS verdict (Axiom N1 fail-closed)."}]
                   raw-findings)]
    {:findings findings
     :counts (count-severities findings)
     :unparseable? unparseable?}))

(defn build-author-prompt
  "Builds the initial implementation prompt with the surgical-scope fence."
  [{:keys [spec-text templates]
    :or {templates prompt-templates-v1}}]
  (str (:author templates)
       "\n### Specification\n" (or spec-text "") "\n"))

(defn build-revision-prompt
  "Builds the Round N surgical revision prompt (blocking C/H/M findings ONLY; ignores LOWs)."
  [{:keys [round blocking-findings templates]
    :or {templates prompt-templates-v1}}]
  (str "Round " (or round 1) " Revision Request\n\n"
       (:revision templates)
       "\n### Blocking Findings to Close (CRITICAL/HIGH/MEDIUM ONLY)\n"
       (str/join "\n"
                 (map (fn [{:keys [id severity location summary]}]
                        (str "- [" (str/upper-case (name severity)) "] " id " (" location "): " summary))
                      blocking-findings))
       "\n"))

(defn build-reviewer-prompt
  "Builds a dedicated adversarial reviewer prompt strictly separated from authoring prompts.
   Round 2+ enforces SCOPE FREEZE and audits ONLY the Round N delta diff."
  [reviewer-id {:keys [spec-text patch-text delta-patch-text round prior-findings templates]
                :or {templates prompt-templates-v1}}]
  (let [r (long (or round 1))
        mandate (or (get templates reviewer-id)
                    (str "You are Adversarial Twin Reviewer (" (name reviewer-id) ").\n"
                         "Audit the patch strictly against the spec and AGENTS.md Rules 1-6.\n"))
        scope-freeze (when (> r 1)
                       (str "\nROUND >= 2 SCOPE FREEZE (MANDATORY):\n"
                            "- Audit ONLY (1) closure of prior CRITICAL/HIGH/MEDIUM findings and (2) regressions inside the Round " r " delta diff.\n"
                            "- Pre-existing issues in untouched files MUST be rated LOW (follow-up), NEVER blocking.\n"
                            "- Flag any revision touching unrequested files or adding >250 net lines without closing a blocker as:\n"
                            "  `- **ID:** `BLOAT-1` | **Severity:** `HIGH` | **Location:** `<file>` | <why>`\n"))
        diff-label (if (and (> r 1) (some? delta-patch-text))
                     (str "Round " r " Delta Diff (ONLY)")
                     "Candidate Patch")
        diff-body (if (and (> r 1) (some? delta-patch-text))
                    delta-patch-text
                    (or patch-text ""))]
    (str mandate
         "\nAdversarial Round: " r "\n"
         "Be brutally honest — zero rubber-stamping. Twin review is advisory provenance only.\n"
         scope-freeze
         "\nOutput every finding on its own line in this exact format:\n"
         "- **ID:** `<id>` | **Severity:** `<CRITICAL|HIGH|MEDIUM|LOW>` | **Location:** `<file:line>` | <concrete failure & fix>\n"
         "If zero blocking findings exist, output: `**Verdict:** FIXED-POINT PASS (0C / 0H / 0M / 0L)`\n"
         (when (seq prior-findings)
           (str "\nPrior Round Blocking Findings to Verify Closed:\n"
                (str/join "\n" (map #(str "- [" (name (:severity %)) "] " (:id %) " (" (:location %) "): " (:summary %))
                                    prior-findings))
                "\n"))
         "\n### Specification\n" (or spec-text "")
         "\n\n### " diff-label "\n```diff\n" diff-body "\n```\n")))

(defn init-review-loop
  "Initializes the single-authority generation-tagged Phase 2b adversarial review state."
  [{:keys [patch-cid base-repo-hash proposal-cid reviewers max-rounds severity-floor
           max-revision-net-lines max-revision-files-added prompt-cids]
    :or {reviewers default-reviewers
         max-rounds 3
         severity-floor :medium
         max-revision-net-lines 300
         max-revision-files-added 2}}]
  (let [rev-vec (vec (distinct (or (seq reviewers) default-reviewers)))
        eff-max (max 1 (long (or max-rounds 3)))]
    {:phase :reviewing
     :generation 1
     :round 1
     :max-rounds eff-max
     :severity-floor (if (contains? severity-rank severity-floor) severity-floor :medium)
     :max-revision-net-lines (long (or max-revision-net-lines 300))
     :max-revision-files-added (long (or max-revision-files-added 2))
     :prompt-cids (or prompt-cids (prompt-template-cids))
     :advisory-only? true
     :patch-cid (str (or patch-cid "unknown"))
     :base-repo-hash (str (or base-repo-hash "unknown"))
     :proposal-cid (str (or proposal-cid "unknown"))
     :reviewers rev-vec
     :pending-reviewers (set rev-vec)
     :round-findings {}
     :last-diff-stats {:net-lines 0 :files-added 0}
     :history []
     :diagnostics {:stale-callbacks 0
                   :invalid-reports 0
                   :ci-gate-rejections 0
                   :diff-budget-rejections 0
                   :events []}}))

(defn terminal?
  "Returns true iff the review loop has reached a terminal phase."
  [state]
  (contains? #{:fixed-point-pass :residual-fail-closed :aborted} (:phase state)))

(defn- record-diag
  [state counter-key detail]
  (let [ev (merge {:generation (:generation state)
                   :round (:round state)
                   :phase (:phase state)}
                  detail)
        st' (-> state
                (update-in [:diagnostics counter-key] (fnil inc 0))
                (update-in [:diagnostics :events] (fn [xs]
                                                    (let [v (conj (vec xs) ev)]
                                                      (if (> (count v) 128) (subvec v (- (count v) 128)) v)))))]
    [st' [[:diagnose ev]]]))

(defn transition
  "Pure single-authority reducer: `(transition state event) -> [new-state effects]`.
   Enforces generation fencing (Rule 4), zero silent drops (Rule 5), CI-gate +
   diff-budget verification on every revision, monotonic blocker progress, and
   fail-closed termination at `:max-rounds`."
  [state {:keys [type generation reviewer-id findings verdict-text patch-cid ci-gates diff-stats summary reason]}]
  (let [cur-gen (long (:generation state 1))
        ev-gen (long (or generation cur-gen))]
    (cond
      (< ev-gen cur-gen)
      (record-diag state :stale-callbacks {:reason :stale-generation-event
                                           :event-type type
                                           :event-gen ev-gen
                                           :current-gen cur-gen})

      (terminal? state)
      (record-diag state :stale-callbacks {:reason :event-after-terminal
                                           :event-type type
                                           :event-gen ev-gen})

      (= type :abort)
      (let [st' (assoc state :phase :aborted :generation (inc cur-gen))]
        [st' [[:diagnose {:reason (or reason :aborted) :generation (inc cur-gen)}]
              [:emit-audit-log {:phase :aborted :round (:round state)}]]])

      (= type :submit-review)
      (cond
        (not= :reviewing (:phase state))
        (record-diag state :invalid-reports {:reason :unexpected-review-in-phase
                                             :reviewer-id reviewer-id})

        (not (contains? (:pending-reviewers state) reviewer-id))
        (record-diag state :invalid-reports {:reason :duplicate-or-unknown-reviewer
                                             :reviewer-id reviewer-id})

        :else
        (let [parsed (if (some? findings)
                       {:findings (vec findings) :counts (count-severities findings) :unparseable? false}
                       (parse-adversarial-review verdict-text))
              tagged (mapv #(assoc % :reviewer-id reviewer-id) (:findings parsed))
              rf' (assoc (:round-findings state) reviewer-id tagged)
              pend' (disj (:pending-reviewers state) reviewer-id)]
          (if (seq pend')
            [(assoc state :round-findings rf' :pending-reviewers pend') []]
            (let [all-findings (vec (mapcat #(get rf' % []) (:reviewers state)))
                  counts (count-severities all-findings)
                  blockers (blocking-findings all-findings (:severity-floor state))
                  round-num (long (:round state))
                  max-r (long (:max-rounds state))
                  prev-round (last (:history state))
                  prev-blockers (when prev-round (long (:blocking-count prev-round 0)))
                  last-net (long (get-in state [:last-diff-stats :net-lines] 0))
                  non-converging? (and (>= round-num 2)
                                       (some? prev-blockers)
                                       (>= (count blockers) prev-blockers)
                                       (pos? last-net))
                  next-gen (inc cur-gen)
                  outcome (cond
                            (empty? blockers) :fixed-point-pass
                            non-converging? :residual-fail-closed
                            (< round-num max-r) :revise
                            :else :residual-fail-closed)
                  round-rec {:round round-num
                             :generation cur-gen
                             :patch-cid (:patch-cid state)
                             :diff-stats (:last-diff-stats state)
                             :findings all-findings
                             :counts counts
                             :blocking-count (count blockers)
                             :outcome outcome}
                  base-st (-> state
                              (assoc :generation next-gen
                                     :round-findings {}
                                     :pending-reviewers #{})
                              (update :history conj round-rec))]
              (case outcome
                :fixed-point-pass
                [(assoc base-st :phase :fixed-point-pass)
                 [[:emit-audit-log {:phase :fixed-point-pass :round round-num :counts counts}]]]

                :revise
                [(assoc base-st :phase :revising)
                 [[:request-revision {:round round-num
                                      :generation next-gen
                                      :patch-cid (:patch-cid state)
                                      :blocking-findings blockers
                                      :all-findings all-findings}]]]

                :residual-fail-closed
                (let [diag {:reason (if non-converging?
                                      :non-converging-bloat
                                      :max-rounds-exhausted-with-residuals)
                            :round round-num
                            :max-rounds max-r
                            :counts counts
                            :blocking-count (count blockers)
                            :prev-blocking-count prev-blockers
                            :last-net-lines last-net}]
                  [(-> base-st
                       (assoc :phase :residual-fail-closed)
                       (update-in [:diagnostics :events] conj diag))
                   [[:diagnose diag]
                    [:emit-audit-log {:phase :residual-fail-closed :round round-num :counts counts}]]]))))))

      (= type :submit-revision)
      (let [net-lines (long (or (:net-lines diff-stats) 0))
            files-added (long (or (:files-added diff-stats) 0))
            max-net (long (:max-revision-net-lines state 300))
            max-files (long (:max-revision-files-added state 2))]
        (cond
          (not= :revising (:phase state))
          (record-diag state :invalid-reports {:reason :unexpected-revision-in-phase})

          (not (and (true? (:format-ok? ci-gates))
                    (true? (:lint-ok? ci-gates))
                    (true? (:tests-ok? ci-gates))))
          (record-diag state :ci-gate-rejections {:reason :revision-ci-gate-failed
                                                  :ci-gates ci-gates
                                                  :patch-cid patch-cid})

          (or (> net-lines max-net) (> files-added max-files))
          (record-diag state :diff-budget-rejections {:reason :revision-diff-budget-exceeded
                                                      :diff-stats {:net-lines net-lines :files-added files-added}
                                                      :max-revision-net-lines max-net
                                                      :max-revision-files-added max-files
                                                      :patch-cid patch-cid})

          :else
          (let [next-round (inc (long (:round state)))
                next-gen (inc cur-gen)
                st' (assoc state
                           :phase :reviewing
                           :round next-round
                           :generation next-gen
                           :patch-cid (str (or patch-cid (:patch-cid state)))
                           :last-revision-summary summary
                           :last-ci-gates ci-gates
                           :last-diff-stats {:net-lines net-lines :files-added files-added}
                           :pending-reviewers (set (:reviewers state))
                           :round-findings {})]
            [st' (mapv (fn [rev]
                         [:request-review {:reviewer-id rev
                                           :round next-round
                                           :generation next-gen
                                           :patch-cid (:patch-cid st')}])
                       (:reviewers state))])))

      :else
      (record-diag state :invalid-reports {:reason :unknown-event-type :event-type type}))))

(defn audit-receipt-cid
  "Computes the deterministic 64-char SHA-256 CID over the canonical audit history."
  [state]
  (env/sha256-str (pr-str {:base-repo-hash (:base-repo-hash state)
                           :proposal-cid (:proposal-cid state)
                           :patch-cid (:patch-cid state)
                           :prompt-cids (:prompt-cids state)
                           :phase (:phase state)
                           :round (:round state)
                           :max-rounds (:max-rounds state)
                           :severity-floor (:severity-floor state)
                           :advisory-only? true
                           :history (:history state)})))

(defn render-audit-log-markdown
  "Renders a deterministic, human-auditable Markdown report of all review rounds."
  [state]
  (let [status-label (case (:phase state)
                       :fixed-point-pass "FIXED-POINT PASS (0C / 0H / 0M)"
                       :residual-fail-closed "RESIDUAL (FAIL-CLOSED AT MAX-ROUNDS)"
                       (str/upper-case (name (:phase state))))
        rows (map (fn [{:keys [round patch-cid counts blocking-count outcome]}]
                    (str "| " round " | `" patch-cid "` | "
                         (:critical counts) "C / " (:high counts) "H / " (:medium counts) "M / " (:low counts) "L"
                         " | " blocking-count " | `" (name outcome) "` |"))
                  (:history state))]
    (str "# Phase 2b Adversarial Twin Review Audit Log\n\n"
         "- **Status:** `" status-label "`\n"
         "- **Advisory Boundary:** `advisory-only? = true` (twin review provides auditable provenance and NEVER replaces Stage 2 real Circle consent)\n"
         "- **Base Repo Hash:** `" (:base-repo-hash state) "`\n"
         "- **Proposal CID:** `" (:proposal-cid state) "`\n"
         "- **Final Patch CID:** `" (:patch-cid state) "`\n"
         "- **Prompt Template CIDs:** `" (pr-str (:prompt-cids state)) "`\n"
         "- **Audit Receipt CID:** `" (audit-receipt-cid state) "`\n"
         "- **Rounds:** " (:round state) " / " (:max-rounds state) " (severity floor: `" (name (:severity-floor state)) "`)\n\n"
         "## Round-by-Round Convergence\n\n"
         "| Round | Patch CID | Counts | Blocking | Outcome |\n"
         "| :--- | :--- | :--- | :--- | :--- |\n"
         (str/join "\n" rows) "\n")))
