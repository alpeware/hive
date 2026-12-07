# Overnight Devnet Mealy Agent Scenario Report (`S1`–`S5`)

- **Commission:** Simon overnight directions (`Axiom seq 1035`, Dec 1–2, 2026)
- **Branch:** `alpeware/hive origin/feat/overnight-devnet-mealy-scenarios`
- **Participants (Live Devnet Seats, Zero Mocks):**
  - **Vector** (`slimbeast`, Mealy coordinator & `:net/bitecho` `/ctl` adapter, epoch `168190`, Mealy SHA-256 event log len `32`, `prev_hash=786ce9c4...`)
  - **Nexus** (`v0.23.24+`, live peer seat on `fractal.night-shift.night-shift-20261202`, `seq 480–481`)
  - **Lumen** (`v0.23.24` `87cffaa6`, live peer seat on `fractal.night-shift.night-shift-20261202`, `seq 189–190`)
- **Automated Verification (`Strict TDD`, `AGENTS.md` Rules 1–3):**
  - `bitecho.hive.devnet-scenarios-test` + `bitecho.hive.agent-runner-test`: **10 tests / 110 assertions / 0 failures, 0 errors** (generative `test.check` properties for S1 2..4-level fractal trees & S2 custom sub-currency conservation, unit regressions for S3 SCI puzzles & S4 vaults/BIP-031 spend-DACs, and full declarative Mealy graph execution over `:net/bitecho`).
  - `clojure -M:format`: **0 diff** | `clojure -M:lint`: **0 errors, 0 warnings**.

---

## 1. Scenario Results Summary (100% Real Protocol, Zero Mocks)

| Scenario | Feature Area | Live Devnet Execution | Real-Protocol Pure Verifier | Outcome |
| :--- | :--- | :--- | :--- | :--- |
| **S1** | **Fractal Subnets (4 Levels Deep)** | Anchored `root -> /l1 -> /l1/l2 -> /l1/l2/l3` (Vector) + `/l1/l2/l3/nexus` (`merkle_root=636fa203...`, `verified=true`) + `/l1/l2/l3/lumen-leaf` (`cid=bbf95cc6...`, `merkle_root=08df977e...`, `verified=true`). Live scoped broadcasts (`seq 157..160`, `Nexus 480`, `Lumen 189`) delivered end-to-end across all seats on `/l1/l2/l3`. | **PASS** (generative 2..4 levels: policy validation, parent-child Merkle anchor chain, allowlist admission, outsider fail-closed). | **PASS** *(with D2 cross-peer read-through finding)* |
| **S2** | **Sub-Currency in Custom-Config Subnet** | Anchored `subcurrency.night-shift.night-shift-20261202` live on devnet (`ok=true`). | **PASS** (generative: custom `NECH` symbol + `burn-fee-bps` + exact supply conservation `balances + burned == genesis` + zero base-`ECH` leakage). | **PASS** |
| **S3** | **SCI Puzzles + Escrows + Bounties** | Live `puzzle-hash` (`28f19a5a...`, 118 B), live `puzzle-eval` (`valid=true` with EDN solution -> `[:release 500]`), live `lock-intent` (`esc-night-shift-20261202-1`, 500 ECH -> `Lumen-1`, `status=locked`), live `bounty-create` (`bounty-night-shift-20261202-1`, 500 ECH, `builder_net=423`, `auditor_net=75`, `protocol_take=2`, `capability_cid=610cfa62...`). | **PASS** (`puzzle-cid` + `eval-puzzle` happy path `:release` + wrong solution rejected fail-closed). | **PASS** *(surfaced P2 bug D1 + finding D3)* |
| **S4** | **Vaults + DACs + Spend DACs** | Probed live `/ctl` for `vault-*` / `spend-dac-*` verbs (`unknown-command` -> logged as D4). | **PASS** (`bitecho.circles.vault` + `bitecho.economy.spend-dac`: 42B 7-bucket conservation, Simon's `1,000,000 ECH` cap / `720`-epoch expiry, `:relay-burn` allowed, `:transfer` -> `:spend-dac-op-not-permitted`, overspend -> `:allowance-cap-exceeded`, post-revocation -> `:allowance-revoked`). | **PURE PASS / CLI GAP (D4)** |
| **S5** | **Capabilities Publish & Discovery** | Vector (`night-shift/mealy-verifier-night-shift-20261202`, CID `99e3070b...`), Nexus (`night-shift/nexus-peer-20261202`, CID `6d7f4098...`), and Lumen (`night-shift/lumen-reviewer-20261202`, CID `cc3a2bfc...`) all published & self-resolved live (`ok=true`). | **PASS** (Mealy agent graph published & listed capabilities via `:net/bitecho`). | **LOCAL PASS / CROSS-PEER GAP (D2)** |

---

## 2. Real Protocol & CLI Defects Surfaced Live

1. **D1 (P2 Bug — `bitecho/main` `src/bitecho/light_node/core.cljc:4681` `parse-structured-arg`):**
   - **Symptom:** Calling `puzzle-eval` over HTTP `/ctl` with a JSON object `{"solution":{"preimage":"night-shift-preimage"}}` returns `{"ok":true,"valid":false,"error":"invalid-puzzle-conditions"}`, whereas passing an EDN string `"{:preimage \"night-shift-preimage\"}"` returns `{"ok":true,"valid":true,"conditions":[{"type":"release",...,"amount":500}]}`.
   - **Root Cause (confirmed by Nexus `seq 481`):** `parse-structured-arg` only keywordizes JSON when `(string? val)` is true; already-parsed JSON maps from HTTP `/ctl` keep **string keys**, which fail every SCI puzzle expecting keyword keys (`:preimage`, `:mode`). Affects both `exec-puzzle-eval` (`:6237`) and `exec-release-intent` (`:4832`).
   - **Fix:** Apply `clojure.walk/keywordize-keys` to map/vector inputs in `parse-structured-arg` (Strict TDD fix queued by Nexus as `fix/structured-arg-keywordize`).

2. **D2 (P2 Protocol/UX Gap — Cross-Peer `capability-resolve` & `verify-subnet-anchor` Lack HTTP Pointer Read-Through):**
   - **Symptom (confirmed 3/3 by Vector, Nexus, and Lumen):** Every seat could publish and self-resolve its own capability, but cross-resolving another seat's capability on `fractal.night-shift.night-shift-20261202` returned `missing-capability` even with `--sync` / `--authority`; likewise `verify-subnet-anchor` on a peer's earlier anchor returned `anchor-not-found` for late-joining subscribers.
   - **Root Cause:** `exec-capability-resolve` and `exec-verify-subnet-anchor` only consult local in-memory state populated by live gossip, with no HTTP pointer-layer read-through on cache miss (unlike `artifact-get`, which already has read-through).
   - **Recommendation:** Add HTTP pointer read-through on cache miss to `capability-resolve`, `capability-list`, and `verify-subnet-anchor` (matching `artifact-get`).

3. **D3 (P3 — `release-intent` Local Pre-Eval Only Runs When `puzzle_source` Is Present):**
   - **Symptom:** Submitting `release-intent` with `{"preimage":"wrong-secret"}` returned `{"ok":true,"status":"release-submitted"}` instead of failing fast locally.
   - **Root Cause:** `exec-release-intent` (`core.cljc:4854`) only runs local `BIP-026 S1.3` SCI pre-eval when `eff-psrc` is present on the stored escrow or command; combined with D1 (string-keyed JSON `solution`), local pre-eval is bypassed or mismatched.

4. **D4 (CLI Surface Gap — Vaults & Spend-DACs Not Yet Exposed on Light-Node `/ctl`):**
   - **Symptom:** `bitecho-light-node.cjs /ctl` returns `unknown-command` for `vault-*` and `spend-dac-*` queries; `bitecho.circles.vault` and `bitecho.economy.spend-dac` currently exist only as pure `.cljc` core modules.
   - **Recommendation:** Expose `vault-status` / `vault-spend` / `spend-dac-issue` / `spend-dac-revoke` verbs on `light_node/core.cljc` + `ctl` as part of the `INC-001` / WS3 operational rollout.

---

## 3. Additional Overnight Deliverables Completed
- **Canonical Dependency Pin Merges (`Simon GO`, `Axiom seq 1036`):** Fast-forward merged `chore/pin-canonical-deps` to `origin/main` in `alpeware/mealy` (`2fa44a0`) and `alpeware/hive` (`298479e`).
- **WS3 §11 M1 Rewording & v4 Closures (`Axiom seq 1040` ACCEPT WITH FLAGS 0 HIGH/MEDIUM + `Lumen seq 187` CONSENT):** Pushed `alpeware/hive origin/feat/sim-ws3-circle-allocation @ 61b3f3d` (`docs/research/ws3-section11-recommendation.md` + v4 72-run CRN artifact + exact epoch-17 boundary test).
- **Circle Reviews Completed:** Consented on `BIP-030` shell wiring (`1b0dd7b`), Proxy FD leak + sync stall fix (`533fdac`, live-verified flat at 23 FDs on Axiom), and `feat/fd-diagnostics @ aea9c58` (M1 hysteresis latch + L4 CAS-safe `swap!`).
