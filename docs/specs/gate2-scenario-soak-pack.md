# Gate 2 Scenario-Based Soak Pack (`gate2-scenario-pack-v1`)

Replaces the passive `>= 24h` wall-clock Gate 2 shadow-pin soak with deterministic
in-memory + live behavioral scenarios ratcheted permanently into `alpeware/hive`
(`soak-suite-v1.14` + `bitecho.hive.scenarios.gate2-pin-soak`), plus a `30m` /
`>= 180`-epoch post-roll live shadow tail (`Axiom seq 3184` Simon GO).

## 1. Scenario Matrix

| Scenario ID | Scope | Target Invariant |
|---|---|---|
| `G2-SIM-1` (`:g2-sim-1-ttl-unpin-saturation`) | In-memory (`< 5s`, ratcheted in `soak-suite-v1.14`) | `10,080`-epoch sliding TTL survival for active peers, clean idle expiry, `--envelope-v2-unpin-epoch` emergency kill-switch (`0` post-unpin downgrades), Tier A (`<= 256`) non-eviction under `> 4,096` Tier B flood, exact `:tier-b-order` parity |
| `G2-SIM-2` (`:g2-sim-2-alias-and-d5-matrix`) | Cross-shell matrix (`:full-node`, `:light-node`, `:browser`) | Authenticate-Before-Pin (`0` unauthenticated pins/spoofs), **Finding A** rotated `echp1... <-> 302a30.../64-hex/ech1` unicast `:v 1` positive downgrade detection (`> 0`), **Finding B** `D5` mixed-subnet `:v 1` gossip `0` false downgrades + explicit Rule 5 count |
| `G2-LIVE-1` (`:g2-live-1-persist-and-fault`) | Disk + fault injection (`< 5s`, ratcheted in `soak-suite-v1.14`) | `0600` POSIX `env2-shadow-pins.edn` atomic persistence, clean-restart exact survival, corrupt/truncated file safe fail-open hydration in shadow mode, `M1` `--envelope-v2-pin-persist=false` non-resurrection |
| `S-LN-RECYCLE` (`:s-ln-recycle`) | Light-node recycle & `P-UPD-1` hot swap | `hub-persistence` `env2_pin_persisted_count` survives container recycle and `P-UPD-1` binary swap with `0` downgrades |
| `G2-LIVE-2` (`:g2-live-2-downgrade-probe`) | Live relay probe (ephemeral throwaway rotated keypair) | Positive `>= +1` downgrade detection on rotated unicast `:v 1` with matching 16-char `last_downgrade_peer_hash`, `+0` downgrade on `D5` mixed-subnet `:v 1` gossip, and `0` false downgrades across real Circle seats / Greeter / N-1 / Browser |
| `S-INFRA-ROLL` (`:s-infra-roll-and-shadow-tail`) | Follower restart + `< 60s` unpin drill + `30m` / `>= 180`-epoch shadow tail | Pin survival across `ns3` restart (`skew <= 2`, `0` HTTP 5xx), `< 60s` `--envelope-v2-unpin-epoch` emergency rollback drill, `>= 30m` & `>= 180` epochs post-roll with `0` legitimate downgrades, §7.2 telemetry ceilings green, Hard Holds OFF |

## 2. CLI Entrypoint & Flag Inventory (`Rule 6`)

```bash
clojure -M -m bitecho.hive.scenarios.gate2-pin-soak \
  --candidate-sha <git-sha> \
  --live-probe-relay-url https://ns3.bitecho.org \
  --tail-elapsed-min 30.0 \
  --tail-elapsed-epochs 180 \
  --unpin-drill-ms 5000 \
  --unpin-drill-cleared \
  --persisted-before-restart 5 \
  --persisted-after-restart 5 \
  --out /tmp/gate2-exit-report.edn
```

Unknown `--*` flags or missing flag values fail closed with exit code `1`.

## 3. Gate 3 (`env2_pin_enforce=true`) Exit Guardrail & Post-Gate-3 Live Integration

Even when `:ready-for-gate3-review?` evaluates to `true`, `:simon-go-still-required?`
is unconditionally `true`: Gate 3 (`env2_pin_enforce=true`) and Cell-Shadow remain
strictly OFF until separate explicit Simon GO.

Once Gate 3 is explicitly approved and rolled out across `ns1..ns3` + `canary.edn` + `active.edn`
(while Cell-Shadow remains strictly `:disabled`), post-Gate-3 `LIVE-INT-1..6` validates
fleet and light-node `env2_pin_enforce=true` parity via the opt-in flags
`--expect-env2-pin-enforce` and `--expect-fleet-env2-pin-enforce`:

```bash
clojure -M -m bitecho.hive.scenarios.bip059-live-integration \
  <wave-sha> /tmp/gate3-live-int-1-6.md \
  --require-env2-positive \
  --expect-env2-emit \
  --expect-env2-pin-persist \
  --expect-fleet-env2-pin-persist \
  --expect-env2-pin-enforce \
  --expect-fleet-env2-pin-enforce
```

For Gate 4 (`--pre-auth-cookie-enforce=true` across `ns1..ns3`, while Cell-Shadow remains `:disabled`),
add `--expect-fleet-pre-auth-cookie-enforce` (without that opt-in flag, `LIVE-INT-1` fails closed on
any relay reporting `pre_auth_cookie_enforce=true` / `defense.phase2.enforce=true`).

For Wave 50 Cell-Shadow Read-Only (`cell_shadow.mode == "shadow-read-only"` across `ns1..ns3`),
add `--expect-fleet-cell-shadow-read-only` (requires `mode == "shadow-read-only"`, `healthy == true`,
and zero `divergence_count` / `conservation_error_count` / `puzzle_cid_drift_count` / `mirror_error_count`,
while ALWAYS failing closed on `:genesis-reserved` or `:active-cutover` write-cutover modes).

For Gen-2 Gate `G-C2a` Active Cell Write Cutover (`cell_shadow.mode == "active-cutover"` across `ns1..ns3`),
add `--expect-fleet-cell-shadow-active-cutover` (requires `mode == "active-cutover"`, `healthy == true`,
and zero `divergence_count` / `conservation_error_count` / `puzzle_cid_drift_count` / `mirror_error_count`).

For Gen-2 Gate `G-C2b` Five Legacy Ledger & Shadow-Mirror Deletion (`bitecho.hive.scenarios.deletion-gate-runner g-c2b`),
run `clojure -M -m bitecho.hive.scenarios.deletion-gate-runner g-c2b` once `>= 180` post-cutover epochs have
finalized in `:active-cutover` and Schema v3 (`"bitecho-state-checkpoint-v3"`) is active across the fleet.
