# WS3 §11 Circle Structure & Ecosystem Allocation Recommendation (M1 Rewording)

- **Status:** Consent-ready draft (closes Axiom `seq 985` / `seq 991` **M1**, **M4 remainder**, **M6 qualification**, **M7 scope**, **L1**, **L5**, **N1**, **N2**, **N3**)
- **Evidence Artifact:** [`docs/research/ws3-allocation-sweep-results.edn`](./ws3-allocation-sweep-results.edn) (`schema: bitecho.hive.ws3-allocation-sweep/v4`, `:seed 20261201`, 72 deterministic runs: 24 `:steady-state` + 24 `:viral-wave` + 24 `:extended-surge`)
- **Simulator Scope:** Circle, Vault, and Spend-DAC economic layer (`bitecho.circles.vault`, `bitecho.core.circle`, `bitecho.economy.spend-dac`, `bitecho.economy.puzzle`, `bitecho.crypto`, `bitecho.basalt.core` — 100% real protocol code, zero mocks; exact 7-bucket conservation verified at the end of every epoch).

---

## 1. Exact Empirical Findings (v4 CRN Sweep, Seed `20261201`)

### 1.1 Viral-Wave Surge (`13` peak epochs, `ep 6–18`; planned `100M` faucet / `50M` Moltbook / `50M` FX per epoch)
- **Result:** A **pooled `4.2B` ECH Ecosystem vault** (`400 bps` per-epoch faucet DAC cap, `1,000,000 ECH` per-agent cap, `720`-epoch / 30-day expiry) **ties at the top** with composite score **`0.911133`** (`faucet-fill-rate = 0.8563`, `fx-fill-rate = 1.0`, `moltbook-agents-onboarded = 24/24`, `vault-cap-throttles = 2`, exact first `:vault-dac-epoch-cap-exceeded` boundary at **epoch 17**, sustaining `11` consecutive surge epochs `ep 6–16`).
- **Four-Way Tie:** `flat-3-circle` and `nested-4-circle-pooled` tie exactly across both `:pooled-viral-optimal` (`500 bps` FX) and `:viral-ready-tiered` (`400 bps` FX), because:
  1. Both topologies share the exact same single pooled `4.2B` ecosystem vault economics (the simulator's blast-radius term measures single-epoch faucet DAC compromise exposure and does not score circle governance hierarchy).
  2. FX demand (`50M ECH/epoch`) does not bind either `400 bps` or `500 bps` within the 13-epoch viral window (`flat-3-circle | :pooled-viral-optimal` sorts first strictly by alphabetical tie-break).
- **Split-Vault Tradeoff:** Splitting the `4.2B` Ecosystem bucket into separate `1.68B` outreach + `2.52B` faucet vaults (`40/60`) throttles earlier under the `100M/epoch` faucet surge because `spend-via-vault-dac` caps each epoch as basis points of the *current* draining vault balance.

### 1.2 Extended Surge (`24` peak epochs, `ep 6–29`; `40`-epoch run)
- **Result:** The pooled `4.2B` Ecosystem vault again ties at the top (`composite = 0.831321`, `faucet-fill-rate = 0.4724`, `first-throttle-epoch = 17`, `vault-cap-throttles = 15`), and `:pooled-viral-optimal` (`500 bps` FX, `fx-fill-rate = 1.0`) separates from `:viral-ready-tiered` (`400 bps` FX, `fx-fill-rate = 0.95`).

### 1.3 Steady-State Baseline (`36` epochs, cohort `24`; `1M` lead / `5` faucet agents / `1M` FX per epoch)
- **Result:** Under steady-state (where no vault cap binds and all fills are `1.0`), **the split design wins outright on the measured compromise-exposure blast-radius term**:
  - `:conservative-custody` (split) ranks `#1` (`0.9920` composite, `max-faucet-compromise = 27.3M ECH`, `blast-radius-score = 0.9675`).
  - Split `:pooled-viral-optimal` ranks `#2` (`0.9819`, `84M ECH`, `0.90`).
  - Pooled `4.2B` ranks below split (`0.9669`, `168M ECH`, `0.80`).

---

## 2. Proposed §11 Recommendation (Explicitly Separating Empirical Results from Governance Choices)

1. **Ecosystem Vault Structure (Empirical Tradeoff):**
   - **Under viral-wave surge**, a pooled `4.2B` ECH ecosystem vault (`400 bps` faucet DAC cap) ties at the top (`0.911133`) and sustains `11` consecutive `100M ECH/epoch` surge epochs before first hitting `:vault-dac-epoch-cap-exceeded` at epoch `17`.
   - **Under steady-state**, the split vault design wins on the measured blast-radius term (`0.9920` vs `0.9669`) by lowering worst-case single-epoch faucet DAC compromise exposure (`27.3M–84M ECH` vs `168M ECH`).
   - **Recommended Policy:** Adopt the **pooled `4.2B` ecosystem vault** if surge resilience for `INC-001` (`100M ECH/epoch`) is prioritized over steady-state single-epoch compromise exposure; otherwise adopt the split vault with an explicit governance trigger to re-top the faucet vault during surges.
2. **Circle Topology (`nested-4-circle-pooled` vs `flat-3-circle` — Governance Judgment):**
   - Because `flat-3-circle` and `nested-4-circle-pooled` tie identically on all simulated economic metrics, selecting **`nested-4-circle-pooled`** over `flat-3-circle` is recorded explicitly as a **governance judgment** (separating Treasury/Outreach/Incubation/Infrastructure decision domains under Sociocracy 3.0), **not** a simulator ranking result.
3. **Candidate Parameters Pending Circle Consent (`M6`):**
   - The `40/60` outreach/faucet split (for split-vault variants) and the `400 bps` / `500 bps` DAC epoch-cap profiles are **candidate parameters tested in the sweep**, not derived global optima, and remain subject to circle consent.
   - Confirmed `INC-001` faucet Spend-DAC parameters (Simon decision, `Axiom seq 1017`): **`1,000,000 ECH` cap**, **`30-day` (`720` hourly epochs) expiry**, restricted `:allowed-ops` (`:relay-burn` allowed, `:transfer` rejected fail-closed).
4. **Known Model Limitation (`L4`):**
   - Vault DAC spends in the simulator remain all-or-nothing per epoch (no partial-epoch settlement when a demand exceeds the remaining per-epoch cap); actual runtime partial fulfillment would increase realized fill rates once the epoch-17 boundary is reached.
