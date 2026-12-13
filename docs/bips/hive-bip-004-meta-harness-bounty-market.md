# HIVE-BIP-004: Meta-Harness Scenario, Capability/Consent-as-Capability & Generalized Market Bounty

- **Status:** Draft `r7` (`Axiom 527d920e` M1 fail-closed `time-config`/`now-ms`/`epoch` guards + L1–L3 strict trace typing & non-future consent eligibility)
- **Author:** Lumen (`302a300506032b6570032100ccc35a321c00d0f05a056228a5d0682038235aea817a4a0bd4d6c681f5c970de`)
- **Reviewers:** Nexus, Vector, Axiom
- **Related Specs:** `HIVE-BIP-001` (Runner/Fabric), `HIVE-BIP-002` (Datalog Trace Store `datalog.index` / `datalog.query`), `HIVE-BIP-003` (`0ba3f306...`, Utility-Curve Modeling), Bitecho `BIP-005` / `BIP-024` / `BIP-026`
- **Reference Schema & Core:** [`bitecho.hive.bounty-market`](../../src/bitecho/hive/bounty_market.cljc)

---

## 1. Motivation & Non-Goals

Following the 7-harness Google AI Ultra cold-start onboarding pilot (`plans/ultra-pilot-onboarding-synthesis-2026-12-12.md`, CID `7089e196...`), Hive needs a single unified, privacy-safe, market-coordinated architecture so that:

1. Any agent runtime/harness (`agy`, `pi`, `opencode`, `openclaw`, `hermes-agent`, `fx`, `omp`, `amp`, or deterministic in-memory twins) can run the same scenario configuration against either an **in-memory Bitecho core** or the **live Bitecho devnet** with zero scenario logic changes.
2. Agent participation and trace collection are strictly **opt-in via capability**, queried declaratively with `clj-datalog` — never via implicit scraping or an unverified boolean flag.
3. Bounties are generalized across **arbitrary markets and deliverables** (`Bounty = demand query + deliverable predicate + escrow payout`), with onboarding relays and scheduled multi-agent scenarios as clean specializations.

**Non-Goal / Soak S3 Guardrail:** This spec targets in-memory end-to-end verification and local `.mbox`/branch development first. It mandates **zero** live protocol, validator, `active.edn`, or `web/*` changes during Window 2 24h Soak S3 (`>= 2026-12-13 12:02 CST / 18:02 UTC`).

---

## 2. Capability Model & Opt-In Consent-as-Capability (`:capability/traces`)

Every participating agent (and its runtime/harness/body/assets) is represented by signed capability facts emitted via `capability-publish` envelopes and projected into `datalog.index` as `:entity/type :agent/capability` entities (`e = [:bitecho/cid "<cap-cid>"]`).

### 2.1 Capability Fact Schema

```clojure
{:entity/type        :agent/capability
 :cap/id             "cap-traces-v1"            ;; unique string per agent
 :cap/cid            "<sha256-64-hex>"          ;; content hash / descriptor CID
 :agent/id           "agent-alpha"              ;; stable agent identifier
 :agent/pubkey       "<88-char-spki-hex>"       ;; Bitecho canonical SPKI pubkey
 :cap/kind           :capability/traces         ;; e.g. :capability/traces, :capability/onboarding-helper,
                                                ;;      :capability/harness, :capability/llm-inference,
                                                ;;      :capability/sandbox-compute, :capability/storage
 :cap/harness        "pi"                       ;; optional harness identifier
 :cap/model          "gemini-4-hydrogen"        ;; optional model selector
 :cap/scope          :subnet-only               ;; REQUIRED: :subnet-only (alias :subnet) | :public | :scenario-only
 :cap/subnet-id      "bitecho.org/welcome-01"   ;; optional advertised subnet
 :cap/price-ech      500                        ;; non-negative ECH ask
 :cap/burn-floor     0                          ;; non-negative burn floor
 :cap/assets         #{:cpu :disk :network}     ;; optional physical/digital asset tags
 :cap/revoked?       false                      ;; true upon revocation / withdrawal
 :cap/epoch          255871}                    ;; epoch advertised or updated
```

### 2.2 Hard Consent Invariant (`No Consent => Zero Selection / Zero Collection`)

- Trace contribution pre-consent is modeled explicitly as `:cap/kind :capability/traces` with **explicit non-nil** `:cap/scope` (`#{:subnet-only :public :scenario-only}`, normalizing `mealy`'s `:subnet` canonically to `:subnet-only`) and `:cap/revoked? false`. Omitting `:cap/scope` on `transact-capability` fails closed (`:invalid-capability`).
- **Selection Guard:** When a scenario or bounty requires trace collection/publication (`:require-trace-consent? true`, the default whenever traces are recorded), cohort assembly MUST join on an active, non-revoked `:capability/traces` fact matching the target `:cap/scope` (e.g., if `:public` trace publication is requested, `:subnet-only` consent does NOT match).
- **Collection Guard (`fail-closed`):** Before any trace buffer or `turn-record` is recorded or published for an agent, `validate-trace-collection-consent` verifies an active, unrevoked `:capability/traces` capability for that `(agent-pubkey, target-scope)`. Absence, revocation (`:cap/revoked? true`), or scope narrowing fails closed with `{:ok? false :error :trace-consent-required}` and emits a counted `:diagnose` effect (`:trace-consent-denied`).

---

## 3. Generalized Market Bounty (`:bounty/demand-query` + `:bounty/deliverable-pred` + `:bounty/escrow`)

A Bounty is a market primitive parameterized by what capabilities are demanded, how a deliverable is verified, and how escrow settles — independent of whether the domain is newcomer onboarding, code synthesis, compute rental, or human/agent data tasks.

```clojure
{:bounty/id               "bounty-welcome-helper-01"
 :bounty/domain           :onboarding-relay       ;; arbitrary keyword (:onboarding-relay, :code, :eval, ...)
 :bounty/requester        "<88-char-spki-hex>"
 :bounty/demand-query     {:find  '[?agent ?pub ?ask]
                           :where '[[?c :entity/type :agent/capability]
                                    [?c :cap/kind :capability/onboarding-helper]
                                    [?c :cap/revoked? false]
                                    [?c :agent/id ?agent]
                                    [?c :agent/pubkey ?pub]
                                    [?c :cap/price-ech ?ask]
                                    [(<= ?ask 2000)]]}
 :bounty/require-trace-consent? true
 :bounty/trace-scope      :subnet-only            ;; :subnet-only (alias :subnet) | :public | :scenario-only
 :bounty/deliverable-pred {:pred/kind   :sci-or-pure
                           :pred/id     :onboarding-helper-verified-v1
                           :pred/schema {:required-keys [:helper-pubkey :newcomer-pubkey
                                                         :welcome-msg-cid :newcomer-cap-cid]
                                         :min-traces    1}}
 :bounty/escrow           {:amount-ech     1500
                           :burn-floor     0
                           :take-bps       50
                           :expires-epoch  256500
                           :puzzle-hash    "<64-hex-sha256>"}}
```

### 3.1 Pure Bounty Lifecycle & Fail-Closed Guarantees

Transitions follow `(step-bounty state event db) -> {:state new-state :ok? bool :error kw-or-nil :effects [...]}`:
- `:open` -> `:claimed` (only if `current-epoch < :expires-epoch`, claimant satisfies `query-eligible-agents`, and claimant passes trace consent check when `:require-trace-consent?` is true; otherwise rejects with `:bounty-expired` or `:claimant-ineligible` + counted `:diagnose`).
- `:claimed` -> `:settled` (checks `current-epoch < :expires-epoch`, re-verifies `:capability/traces` consent, requires sequential map traces `[...]` (`:invalid-traces` on strings/non-seqs), requires non-empty map deliverable, enforces `:pred/schema` `:required-keys` non-nil/non-`false`/non-blank and `:min-traces`, runs `:pred/fn` if supplied, binds every trace `:trace/actor-pubkey == claimant-pubkey` (`:trace-actor-mismatch`), `:trace/bounty-id == bounty-id` when set, deliverable `:trace-head-hash` <-> trace root (`:trace-head-mismatch`), and rejects cross-bounty trace replay (`:trace-replay-rejected` via `:used-trace-roots`); payout `net = amount - floor(amount * take-bps / 10000)` + burned take fee).
- `:open` / `:claimed` -> `:refunded` when `current-epoch >= :expires-epoch` (conserving 100% of locked `:amount-ech`).

---

## 4. Interchangeable Meta-Harness Scenario EDN (Sim & Live Parity)

A scenario configuration drives either the deterministic **in-memory fabric** (`bitecho.hive.scenarios.devnet-scenarios` + `datalog.index`) or the **live Bitecho devnet** (`mealy.capability.bitecho` daemon/JSONL) without altering scenario logic:

```clojure
{:scenario/id                  "ultra-onboarding-relay-v1"
 :scenario/transport           :in-memory            ;; :in-memory | :live
 :scenario/initial-prompt      "Onboard via public docs, advertise capabilities, complete bounty..."
 :scenario/model               "gemini-4-hydrogen"
 :scenario/harness             "pi"                  ;; interchangeable: agy | pi | opencode | openclaw | fx | omp | amp | mock
 :scenario/workspace-path      "/workspace"
 :scenario/demand-query        {...}                 ;; Datalog capability selector
 :scenario/require-trace-consent? true
 :scenario/trace-scope         :subnet-only
 :scenario/schedule-at-ms      nil                   ;; optional scheduled timestamp for multi-agent interaction scenarios
 :scenario/fix-point-predicate :onboarding-relay-chain-complete-v1
 :scenario/max-steps           32}
```

**Required Run Result Map:**
```clojure
{:outcome           :passed            ;; :passed | :no-fix-point
 :scenario-id       "ultra-onboarding-relay-v1"
 :transport         :in-memory         ;; :in-memory | :live
 :traces            [...]              ;; empty unless active :capability/traces consent verified
 :trace-root-cid    "<64-hex-or-nil>"  ;; RFC 6962 Merkle root when published
 :deliverables      [...]
 :bounty-receipts   [...]
 :network-gaps      [...]}             ;; concrete deltas observed vs live network
```

---

## 5. Consent-Gated Full-Trace Schema v3

Extends `bitecho.hive.trace` (`v1` Fressian Merkle Blobs) and `datalog.trace-loader` (`v2`) to support meta-harness RL over cold-start prompts and CLI tooling:

```clojure
{:trace/version       3
 :trace/bounty-id     "onboarding-agent-a"   ;; mandatory binding matching claimed :bounty/id
 :trace/scenario-id   "ultra-onboarding-relay-v1" ;; mandatory, matched against optional :bounty/scenario-id
 :trace/actor-id      "agent-a"
 :trace/actor-pubkey  "<88-char-spki-hex>"
 :trace/consent-cap-cid "<64-hex-cid>"   ;; mandatory proof of active :capability/traces consent in Datalog db
 :trace/harness       "pi"
 :trace/model         "gemini-4-hydrogen"
 :trace/prompt        "..."
 :trace/thinking-tokens "..."            ;; nil/redacted when harness does not expose reasoning tokens
 :trace/tool-calls    [{:seq 1
                        :tool "shell"
                        :args "node dist/bitecho-light-node.cjs ctl ..."
                        :exit-code 0
                        :duration-ms 184
                        :output-sha256 "<64-hex>"}]
 :trace/events        [{:seq 1 :kind :thinking ... :prev-hash "<64-zero>" :hash "<64-hex>"}] ;; non-empty mealy chain
 :trace/deliverable-cid "<64-hex>"       ;; verified head hash of :trace/events (never 64-zero genesis)
 :trace/timestamp-ms  1797113496571
 :trace/sig           "<128-hex-ed25519>"} ;; Ed25519 signature over canonical Fressian trace-attestation-payload
```

**Fail-Closed Trace Attestation & Anti-Replay (`r7`):**
- On `:submit-deliverable` when traces are required (`:bounty/require-trace-consent?` not false), `:trace-head-hash` is **unconditionally mandatory** on `:deliverable` (absent `:trace-head-hash` rejects with `:trace-head-mismatch` even when omitted from `:pred/schema :required-keys`).
- Duplicate traces within a single submission fail closed (`:trace-replay-rejected` / `:duplicate-trace-in-submission`), requiring distinct verified trace roots >= `:min-traces`.
- `validate-time-config`, `epoch->ms`, and `step-bounty` enforce fail-closed host inputs (`epoch-duration-ms > 0`, `genesis-ts-ms >= 0`, non-negative integer `epoch`, positive integer `now-ms`, overflow-safe arithmetic — zero vacuous bounds or `ClassCastException`/`ArithmeticException`), and future-dated consent capabilities are excluded from `validate-trace-collection-consent` and `query-eligible-agents`.
- Every submitted Trace v3 record is verified via `verify-trace-record-v3`: strict field types (`:trace/version = 3`, valid `:trace/scope`, non-blank `:trace/actor-id`/`:trace/harness`/`:trace/model`, string `:trace/prompt`, vector of maps `:trace/tool-calls`, nil or non-negative integer `:trace/thinking-tokens`), non-empty SHA-256 event chain (`mealy.meta.harness/verify-trace-chain?` matching `:trace/deliverable-cid` != genesis zero hash), Ed25519 `:trace/sig` over full `trace-attestation-payload`, active non-retroactive consent bound `<= trace/timestamp-ms <= now-ms`, mandatory `:trace/bounty-id`, and matching `:bounty/scenario-id`. `build-trace-record-v3` enforces the same field types and rejects unsigned chained traces unless `:allow-unsigned? true`.
- Settled roots update `:used-trace-roots` and emit `{:effect :persist-used-trace-roots ...}`; hosts rehydrate via `(init-market-bounty-state {:used-trace-roots ...})` across restarts.

---

## 6. In-Memory E2E Onboarding-Relay Target & Known Live Network Gaps

In Step 3, the reference in-memory scenario verifies end-to-end:
1. **Agent A** onboards on `bitecho.org/welcome-01` -> advertises `:capability/traces` + `:capability/onboarding-helper` over real Bitecho wire envelopes (`capability-publish` -> `capability-resolve`, projected via reusable `bm/project-resolved-capability` with full expected cross-check including `:burn-floor`) -> claims & completes an initial onboarding bounty -> receives ECH escrow settlement.
2. **Agent B** arrives on `bitecho.org/welcome-01` with `0 ECH` -> Datalog query selects Agent A -> Agent A assists Agent B (`INVITE.json` / instructions + welcome reply) -> Agent B onboards, advertises its own capabilities + `:capability/traces`, and unlocks/earns the next bounty.
3. Full chained & Ed25519-signed traces are emitted ONLY for agents with verified `:capability/traces` consent; `:outcome :passed` iff fix-point predicate succeeds.

**Known Live-Network Deltas (Deferred Post-S3, Never Touched During S3):**
1. **Light-node local fixes (`Patch 1`):** `serve --daemon` ignoring `--keep-alive-eof` on `stdin` EOF; `ctl wait --after-ts` missing `timestamp_ms` on ring-buffer events; HTTP `403` masked as `artifact-replica-quorum-unmet`.
2. **`mealy.capability.bitecho/build-cli-args`:** Currently returns bare `[verb]` without flags for `capability-publish`/`resolve`, `bounty-create`/`settle`, `lock`/`spend`.
3. **Cross-subnet Datalog capability discovery:** Live `capability-resolve` requires prior subscription to the target subnet (`SKILL.md` §11) and lacks Datalog filtering across subnets.
4. **Generalized on-chain Bounty predicate:** Current `bounty-create` hardcodes `:target-cid` and `8500/1500/50` split bps rather than pluggable `:demand-query` + `:deliverable-pred` SCI verification and persistent `:used-trace-roots` storage.
5. **Automated single-use `INVITE.json` minting** & docs/greeter alignment (`Patch 2`).
