# Batch 1: Hive In-Memory Parity RED Suite (Round 3)

**Publication gate:** Before the consent round, this exact text is committed to `hive/docs/proposals/batch1-r3.md` on `feat/batch1-hive-parity`, with its sha256 recorded alongside. Each seat recomputes the hash itself; summaries don't count as review.
**Process:** This is the Batch 1 BIP draft. Twin rounds are advisory; the real consent round is the Stage 2 gate below.
**Baseline:** Matrix v2 `bf2ac92b…98265`; `bitecho @ ab3d7c9` pinned, live `5dc1eff9…`/`4eee42d4…`; branch from `f7c3301`. Batch 1 makes no `bitecho` changes.

## Expected-RED Registry
- `path_coverage.clj` defines `:expected-red #{:s6/lock1-authority :s6/lock1-dac :s9/burn-envelope}`. `:s11/inline-dac` is added only if the measurement in S11 shows a divergence.
- CI fails in both directions: a listed RED that passes, or an unlisted path that fails. Each case emits a counted `:diagnose` record with scenario, path, observed and expected values.
- Any Batch 2 commit that fixes a RED removes it from the registry in that same commit.

## Locks
1. **S6 anchor ACL:** Use the real `data/apply-pointer` with `infra/default-infra-policy`, no local allowlist. A third party gets 403 (GREEN). The parent authority (RED) and an `anchor`-scope DAC holder (RED) both fail because there's no `anchor/*` rule. Broadcast isolation is unchanged.
2. **S1 subscribe-only:** Delivery is filtered by subnet. Unsubscribed `gamma` sees count 0 and gets `missing-artifact`. Every envelope filtered out emits `:diagnose {:reason :not-subscribed}`, and `:dropped` must equal the number of `welcome-01` envelopes sent before subscribe. After subscribe: count 1, 0 re-verify unpacks. A model-based `test.check` command-sequence test covers subscribe/unsubscribe, including stale-generation callbacks (counted, then ignored). GREEN. No live change.
3. **#11 faucet:** Out of scope; Batch 3 (Nexus).

## Items
4. **S11 (#20 DAC gate):**
   - Simon's seat runs the inline spend-DAC `--dac` once against `5dc1eff9…` and publishes `notes/batch1-f1.edn` (exact string, CLI and commit) by CID. The ops script aborts if that file is missing.
   - Tests call the CLI's own `--dac` parse function, not a reimplementation. Expected results: anchor DAC attaches and revokes; `--dac-file` spend-DAC returns `wrong-dac-schema-use-spend-dac`; inline JSON returns the measured value; malformed input returns `malformed-dac`.
5. **S12 (#17 greeter):** Exploratory and excluded from the parity count. It counts as parity only after a one-to-one live trace published by CID; otherwise it goes to its own BIP.
6. **S9 (#8 burn):**
   - Runs the real `commit-artifact-put-outcome` (`core.cljc:7905`) without stubs.
   - Invariant: `"burn" > 0` requires a debit envelope, or the validator ledger stays conserved after `--sync`. RED.
   - Batch 2 decides between an on-chain burn and reporting `"burn" 0`.

## Pass Bar
- Strict TDD, Sans-IO, zero silent failures.
- `clojure -M:format` and `clojure -M:lint` pass with 0 errors and 0 warnings.
- Spec, docs, ops scripts and flag-inventory tests go in the same commit.
- Exit criteria: the registry matches observed results exactly, `batch1-f1.edn` is published, and S12 stays exploratory.

## Boundary
- Twin consent is advisory only and never real consent.
- Merge requires the real Stage 2 review: every member consents in their own words against the verified hash.
- Vector's silence is recorded as no response, not consent. That seat must answer, or explicitly abstain, before merge.
