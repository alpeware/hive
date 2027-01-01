(ns bitecho.hive.soak-gate
  "Pure Sans-IO (`AGENTS.md` Rule 2 / `BIP-048` `SC-1`) Scenario-Driven Soak Gate,
   Diff-Mapped Coverage Floor Calculator, §7.2 Telemetry Ceiling Verifier, and
   Hillclimb Velocity @ Six-Nines SLA Scorecard (`alpeware/hive` Scenario Suite v1).

   - `0` atoms, `0` I/O, `0` wall-clock calls, `0` unseeded randomness.
   - Prevents coverage-formula gaming by mapping exact `git diff` paths to required
     scenarios and enforcing `T_min_real > 0` (`15m` devnet / `360m` prod)."
  (:require [clojure.string :as str]))

(def mode-floors
  "Soak-duration bounds (minutes) and epoch-rate floor per deployment mode."
  {:devnet {:t-base 60
            :t-min-real 15
            :epochs-per-min 6}
   :prod {:t-base 4320
          :t-min-real 360
          :epochs-per-min 6}})

(def telemetry-ceilings
  "BIP-048 §7.2 hard numeric telemetry ceilings."
  {:max-state-save-p95-ms 250.0
   :max-event-loop-lag-p95-ms 100.0
   :max-heap-used-mib 384.0
   :max-cpu-usage-pct 25.0})

(def idle-cpu-lag-ceilings
  "BIP-081 §6 SC-6 hard idle-CPU & event-loop-lag ceilings for steady-state relays."
  {:max-cpu-usage-pct 25.0
   :max-event-loop-lag-p95-ms 50.0
   :min-samples 1})

(def scenario-registry
  "Canonical Scenario Suite v1 registry mapping scenario IDs to tracks, ratchet
   issue references, and diff path prefixes."
  {:s-storage-sync
   {:id :s-storage-sync
    :track :track-b
    :title "Mutable pointer put/get --sync freshness on long-running daemon"
    :ratchet-ref "lumen-0196"
    :path-prefixes ["src/bitecho/light_node/core.cljc"
                    "src/bitecho/light_node/cli.cljc"
                    "src/bitecho/light_node/args.cljc"
                    "src/bitecho/light_node/runtime.cljc"
                    "src/bitecho/hub/common.cljc"
                    "src/bitecho/hub/storage.cljc"
                    "src/bitecho/hub/identity.cljc"
                    "src/bitecho/hub/airgap.cljc"
                    "src/bitecho/hub/federation.cljc"
                    "src/bitecho/hub/persistence.cljc"
                    "src/bitecho/hub/wire_ingress.cljc"
                    "src/bitecho/node_main.cljs"
                    "src/bitecho/shell/bootstrap_codec.cljc"
                    "src/bitecho/shell/light_node.clj"
                    "src/bitecho/shell/light_node_shared.cljc"
                    "src/bitecho/core/data.cljc"
                    "src/bitecho/core/storage.cljc"
                    "src/bitecho/core/subnet.cljc"
                    "src/bitecho/core/record.cljc"
                    "src/bitecho/core/record_codec.cljc"
                    "src/bitecho/cache/core.cljc"
                    "src/bitecho/governance/integrity.cljc"
                    "src/bitecho/index/datalog.cljc"
                    "src/bitecho/index/entity_envelope.cljc"
                    "src/bitecho/index/tracker.cljc"
                    "src/bitecho/memento/circles.cljc"
                    "src/bitecho/memento/rolodex.cljc"
                    "src/bitecho/rpc/server_ctx.cljc"
                    "src/bitecho/shell/acme.clj"
                    "src/bitecho/shell/blob_fs.clj"
                    "src/bitecho/shell/http.clj"
                    "src/bitecho/shell/infra.clj"
                    "src/bitecho/shell/tracker_fold.clj"]}

   :s-canary-acl
   {:id :s-canary-acl
    :track :track-b
    :title "Unauthenticated canary/active config-pointer asset blob HTTP 200 & P-UPD-1 swap"
    :ratchet-ref "lumen-0198"
    :path-prefixes ["src/bitecho/full_node_main.cljs"
                    "src/bitecho/core/infra.cljc"
                    "src/bitecho/deploy/core.cljc"]}

   :s-upd-cursor-continuity
   {:id :s-upd-cursor-continuity
    :track :track-b
    :title "P-UPD-1 mesh-fallback -> HTTP staged -> exit(0) respawn & wait-event cursor continuity"
    :ratchet-ref "BIP-048-W2.5"
    :path-prefixes ["src/bitecho/node_main.cljs"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/deploy/core.cljc"]}

   :s-cli-strict
   {:id :s-cli-strict
    :track :track-b
    :title "Strict CLI unknown-cli-flag, invalid-bool-flag-value, -- sentinel & exit-1 parity"
    :ratchet-ref "BIP-048-W2-P10"
    :path-prefixes ["src/bitecho/light_node/args.cljc"
                    "src/bitecho/light_node/cli.cljc"
                    "src/bitecho/hub/ops.cljc"
                    "src/bitecho/status/core.cljc"
                    "src/bitecho/schema.cljc"
                    "src/bitecho/main.clj"]}

   :s-onboard-welcome
   {:id :s-onboard-welcome
    :track :track-b
    :title "Fresh :soak-probe newcomer onboarding on zero-burn bitecho.org/welcome-01"
    :ratchet-ref "FOLLOWUP-WELCOME01"
    :path-prefixes ["resources/public/chat.js"
                    "resources/public/index.html"
                    "resources/public/ceremony.js"
                    "resources/public/ceremony.html"
                    "skill/SKILL.md"
                    "llms.txt"
                    "web/llms.txt"
                    "README.md"]}

   :s-validator-sc4
   {:id :s-validator-sc4
    :track :track-a
    :title "Accelerated SimShell/VOPR SC-4 persist-before-vote crash/restart & floor monotonicity"
    :ratchet-ref "BIP-048-SC4"
    :path-prefixes ["src/bitecho/runtime.cljc"
                    "src/bitecho/kernel.cljc"
                    "src/bitecho/hub/sync.cljc"
                    "src/bitecho/shell.cljc"
                    "src/bitecho/shell/runtime_adapter.cljc"
                    "src/bitecho/shell/identity_shared.cljc"
                    "src/bitecho/shell/sim.cljc"
                    "src/bitecho/shell/jvm.clj"
                    "src/bitecho/shell/node.cljs"
                    "src/bitecho/shell/browser_shell.cljs"
                    "src/bitecho/core/circle.cljc"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/streamlet/core.cljc"]}

   :s-e2ee-browser
   {:id :s-e2ee-browser
    :track :track-b
    :title "E2EE key_epoch broadcast & browser WebRTC/RPC fallback smoke"
    :ratchet-ref "lumen-0194"
    :path-prefixes ["src/bitecho/browser_cli.cljc"
                    "src/bitecho/browser_main.cljs"
                    "src/bitecho/shell/browser.cljc"
                    "src/bitecho/core/p2p_ring.cljc"
                    "src/bitecho/hub/messaging.cljc"
                    "src/bitecho/hub/session.cljc"
                    "src/bitecho/crypto/subnet_broadcast.cljc"
                    "src/bitecho/webauthn.cljc"
                    "resources/public/chat.js"]}

   :s-faucet-dac
   {:id :s-faucet-dac
    :track :track-a
    :title "Faucet invite redemption, Spend-DAC gating & SC-4c keystore-state desync guard"
    :ratchet-ref "BIP-048-SC4c"
    :path-prefixes ["src/bitecho/core/protocol/faucet.cljc"
                    "src/bitecho/economy/spend_dac.cljc"
                    "src/bitecho/crypto/key_provider.cljc"
                    "src/bitecho/shell/identity.clj"]}

   :s-bip058-devnet-cutover
   {:id :s-bip058-devnet-cutover
    :track :track-a
    :title "BIP-058 zero-reset devnet cutover: atomic epoch-boundary economy activation, zero balance/supply/escrow drift & multi-node digest parity"
    :ratchet-ref "BIP-058-DEVNET-CUTOVER"
    :path-prefixes ["src/bitecho/deploy/core.cljc"
                    "src/bitecho/economy/treasury.cljc"
                    "src/bitecho/state_machine.cljc"]}

   :s-bip058-genesis
   {:id :s-bip058-genesis
    :track :track-a
    :title "BIP-058 testnet genesis exact 4.2e15 atomic supply (18.9B custody + 23.1B reserve), MAX_SAFE_INTEGER headroom & 25k/2.5M faucet caps"
    :ratchet-ref "BIP-058-GENESIS"
    :path-prefixes ["src/bitecho/config.cljc"
                    "src/bitecho/core/protocol/faucet.cljc"]}

   :s-cell-shadow-parity
   {:id :s-cell-shadow-parity
    :track :track-a
    :title "Cell-Shadow 5-ledger parity, 8-bucket conservation, Puzzle-CID strict determinism & Snapshot v2"
    :ratchet-ref "BIP-059-CELL-SHADOW"
    :path-prefixes ["src/bitecho/economy/cell_shadow.cljc"
                    "src/bitecho/hub/economy.cljc"
                    "src/bitecho/economy/puzzle.cljc"
                    "src/bitecho/economy/puzzle_ops.cljc"
                    "src/bitecho/economy/escrow.cljc"
                    "src/bitecho/economy/burn.cljc"
                    "src/bitecho/economy/attestation.cljc"
                    "src/bitecho/economy/rollup.cljc"
                    "src/bitecho/physics/receipt.cljc"
                    "src/bitecho/circles/vault.cljc"
                    "src/bitecho/bridge/fx.cljc"
                    "src/bitecho/bridge/htlc.cljc"
                    "src/bitecho/rpc/pipeline.cljc"
                    "src/bitecho/rpc/service_gateway.cljc"
                    "src/bitecho/state_machine.cljc"
                    "src/bitecho/snapshot/core.cljc"
                    "src/bitecho/browser_sci.cljs"]}

   :s-envelope-v2-mixed
   {:id :s-envelope-v2-mixed
    :track :track-a
    :title "Envelope v2 mixed v1/v2 rolling upgrade, pin-after-first-v2, bounded Fressian & JCS edge preservation"
    :ratchet-ref "BIP-059-S5"
    :path-prefixes ["src/bitecho/rpc/envelope_v2.cljc"
                    "src/bitecho/crypto.cljc"
                    "src/bitecho/crypto/pqc.cljc"
                    "src/bitecho/fressian.cljc"
                    "src/bitecho/config/flags.cljc"
                    "src/bitecho/core/mesh.cljc"
                    "src/bitecho/shell/mesh.clj"
                    "src/bitecho/shell/mesh_shared.cljc"
                    "src/bitecho/shell/discovery.clj"
                    "src/bitecho/transport/rpc.cljc"
                    "src/bitecho/transport/peer_rpc.cljc"
                    "src/bitecho/core/protocol/relay.cljc"
                    "src/bitecho/core/transport_disco.cljc"
                    "src/bitecho/defense/core.cljc"]}

   :s-n1-compat
   {:id :s-n1-compat
    :track :track-a
    :title "Mixed-version N/N-1 HTTP read/blob & relay poll compatibility, anti-downgrade auth_v2 & cold-boot 503"
    :ratchet-ref "N1-COMPAT-LIVE-INT-SCENARIO"
    :path-prefixes ["src/bitecho/core/infra.cljc"
                    "src/bitecho/core/protocol/dns.cljc"
                    "src/bitecho/core/protocol/relay.cljc"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/node_main.cljs"
                    "src/bitecho/browser_main.cljs"
                    "src/bitecho/shell/light_node.clj"
                    "src/bitecho/shell/tracker_fold.clj"
                    "src/bitecho/shell/http.clj"
                    "src/bitecho/observability/core.cljc"
                    "src/bitecho/observability/telemetry_archive.cljc"
                    "src/bitecho/index/statusz_dashboard.cljc"]}

   :s-envelope-v2-real-wire
   {:id :s-envelope-v2-real-wire
    :track :track-a
    :title "Outbound ML-DSA-65 Envelope v2 real-wire round-trip, zero-backref Fressian, N-1 mixed v1/v2 & default-OFF hold"
    :ratchet-ref "FEAT-WAVE17-ENVELOPE-V2-OUTBOUND-SHELL-WIRING"
    :path-prefixes ["src/bitecho/rpc/envelope_v2.cljc"
                    "src/bitecho/core/mesh.cljc"
                    "src/bitecho/hub/common.cljc"
                    "src/bitecho/hub/dispatch.cljc"
                    "src/bitecho/shell/agent_sim.clj"
                    "src/bitecho/shell/light_node_shared.cljc"
                    "src/bitecho/config/flags.cljc"]}

   :s-relay-auth-ratelimit
   {:id :s-relay-auth-ratelimit
    :track :track-a
    :title "Authenticated relay principal bucketing isolation vs unauthenticated IP flood capping with zero raw IP leakage"
    :ratchet-ref "BUG-RELAY-RATE-LIMIT-PRISM-STALL"
    :path-prefixes ["src/bitecho/defense/core.cljc"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/core/protocol/relay.cljc"]}

   :s-s6-atom-ceiling
   {:id :s-s6-atom-ceiling
    :track :track-a
    :title "S6-final single-authority ceiling: full_node_main.cljs <= 5 atoms and light_node/core.cljc 0 defns (thin pure-def shim or deleted)"
    :ratchet-ref "BIP-059-S6-FINAL"
    :path-prefixes ["src/bitecho/full_node_main.cljs"
                    "src/bitecho/light_node/core.cljc"]}

   :s-dtls-drop-no-zombie
   {:id :s-dtls-drop-no-zombie
    :track :track-a
    :title "DTLS ingress connect/frame defense: no silent :drop zombie deadlock at strikes 6..9, auth-before-drop & zero raw IP leak"
    :ratchet-ref "BUG-DTLS-DROP-ZOMBIE-DEADLOCK-AND-BROWSER-RPC-STALL"
    :path-prefixes ["src/bitecho/defense/core.cljc"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/browser_main.cljs"
                    "src/bitecho/shell/browser.cljc"
                    "src/bitecho/status/core.cljc"
                    "resources/public/chat.js"]}

   :s-light-core-deleted
   {:id :s-light-core-deleted
    :track :track-a
    :title "S6-final Wave 18 cleanup: src/bitecho/light_node/core.cljc deleted and 0 dangling bitecho.light-node.core requires"
    :ratchet-ref "CHORE-WAVE18-DELETE-LIGHT-CORE-SHIM-AND-ENV2-L1"
    :path-prefixes ["src/bitecho/light_node/core.cljc"
                    "src/bitecho/shell/light_node_shared.cljc"]}

   :s-env2-all-shells-wire
   {:id :s-env2-all-shells-wire
    :track :track-a
    :title "All 7 outbound shells (Node, JVM light, JVM HTTP, shared, full-node, browser) route Envelope v2 frames via zero-backref encode-agent-envelope-wire"
    :ratchet-ref "FEAT-WAVE19-ENV2-ALL-7-SHELLS-WIRE"
    :path-prefixes ["src/bitecho/node_main.cljs"
                    "src/bitecho/shell/http.clj"
                    "src/bitecho/shell/light_node.clj"
                    "src/bitecho/shell/light_node_shared.cljc"
                    "src/bitecho/light_node/cli.cljc"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/shell/browser.cljc"
                    "src/bitecho/browser_main.cljs"]}

   :s-northstar-scorecard
   {:id :s-northstar-scorecard
    :track :track-a
    :title "Overnight Northstar S2/S4/S6 scorecard ratchet: total src LOC, shell LOC, shell atom count, and duplicate shell defns vs Wave 19 baseline (598ab194)"
    :ratchet-ref "FEAT-WAVE20-NORTHSTAR-SCORECARD"
    :path-prefixes ["src/bitecho/hub/messaging.cljc"
                    "src/bitecho/core/protocol/relay.cljc"
                    "src/bitecho/core/http_shell_helpers.cljc"
                    "src/bitecho/node_main.cljs"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/browser_main.cljs"
                    "src/bitecho/shell/light_node.clj"
                    "src/bitecho/shell/light_node_shared.cljc"
                    "src/bitecho/shell/http.clj"
                    "src/bitecho/shell/browser.cljc"
                    "src/bitecho/shell/server_shared.cljc"
                    "src/bitecho/shell/mesh.clj"
                    "src/bitecho/shell/infra.clj"
                    "src/bitecho/shell/identity.clj"
                    "src/bitecho/shell/updater.clj"
                    "src/bitecho/shell/smtp.clj"
                    "src/bitecho/shell/dns.clj"
                    "src/bitecho/shell/persistence.clj"
                    "src/bitecho/shell/upnp.clj"]}

   :s-g2-sim-1-ttl-unpin-saturation
   {:id :s-g2-sim-1-ttl-unpin-saturation
    :track :track-a
    :title "Gate 2 G2-SIM-1: Accelerated 10,080-epoch sliding TTL, --envelope-v2-unpin-epoch kill-switch & Tier A (<=256) / Tier B (<=4,096) saturation"
    :ratchet-ref "GATE2-SCENARIO-PACK-G2-SIM-1"
    :path-prefixes ["src/bitecho/rpc/envelope_v2.cljc"
                    "src/bitecho/config/flags.cljc"]}

   :s-g2-sim-2-alias-and-d5-matrix
   {:id :s-g2-sim-2-alias-and-d5-matrix
    :track :track-a
    :title "Gate 2 G2-SIM-2: Findings A+B cross-shell rotated alias correlation, D5 mixed-subnet v1 gossip allowance, frozen build-gossip-envelope unwrapping & :bitecho/type shadowing defense"
    :ratchet-ref "GATE2-SCENARIO-PACK-G2-SIM-2"
    :path-prefixes ["src/bitecho/rpc/envelope_v2.cljc"
                    "src/bitecho/core/mesh.cljc"
                    "src/bitecho/core/protocol/relay.cljc"
                    "src/bitecho/hub/wire_ingress.cljc"
                    "src/bitecho/shell/server_shared.cljc"
                    "src/bitecho/shell/browser.cljc"]}

   :s-g2-live-1-persist-fault-recycle
   {:id :s-g2-live-1-persist-fault-recycle
    :track :track-b
    :title "Gate 2 G2-LIVE-1 + S-LN-RECYCLE: 0600 env2-shadow-pins.edn clean restart, corrupt-file fail-open hydration, M1 flip-off non-resurrection & light-node recycle/swap pin survival"
    :ratchet-ref "GATE2-SCENARIO-PACK-G2-LIVE-1-LN-RECYCLE"
    :path-prefixes ["src/bitecho/shell/server_shared.cljc"
                    "src/bitecho/hub/persistence.cljc"
                    "src/bitecho/full_node_main.cljs"
                    "src/bitecho/node_main.cljs"]}

   :s-idle-cpu-lag-regression
   {:id :s-idle-cpu-lag-regression
    :track :track-b
    :title "BIP-081 §6 SC-6: Steady-state relay idle-CPU (<25%) & event-loop-lag p95 (<50ms) regression guard"
    :ratchet-ref "BIP-081-SC6"
    :path-prefixes ["src/bitecho/full_node_main.cljs"
                    "src/bitecho/runtime.cljc"
                    "src/bitecho/kernel.cljc"
                    "src/bitecho/core/protocol/relay.cljc"
                    "src/bitecho/sync/core.cljc"
                    "src/bitecho/status/core.cljc"]}})

(defn- path-matches-scenario?
  [path {:keys [path-prefixes]}]
  (let [p (str/trim (str (or path "")))]
    (boolean (some #(str/starts-with? p %) path-prefixes))))

(defn scenarios-for-path
  "Returns sorted vector of scenario IDs covering `path` (empty if `path` is unmapped)."
  [path]
  (->> (vals scenario-registry)
       (filter #(path-matches-scenario? path %))
       (map :id)
       sort
       vec))

(defn required-scenarios-for-paths
  "Returns sorted distinct vector of all scenario IDs required for `touched-paths`."
  [touched-paths]
  (->> (or touched-paths [])
       (mapcat scenarios-for-path)
       distinct
       sort
       vec))

(defn resolve-two-sample-lag-ms
  "Pure Wave 15B 2-sample event-loop lag hysteresis helper (Sans-IO, `Axiom 2971`).
   Suppresses isolated single-tick snapshot-encode lag blips that clear on a second
   confirmation sample, while ALWAYS failing closed on sustained breaches (both samples
   `> ceiling-ms`) or missing/failed confirmation samples (`s2-ms == nil`)."
  ([s1-ms s2-ms]
   (resolve-two-sample-lag-ms s1-ms s2-ms (:max-event-loop-lag-p95-ms telemetry-ceilings)))
  ([s1-ms s2-ms ceiling-ms]
   (let [s1 (double (or s1-ms 0.0))
         ceil (double (or ceiling-ms (:max-event-loop-lag-p95-ms telemetry-ceilings)))
         s1-breach? (> s1 ceil)]
     (cond
       (not s1-breach?)
       {:effective-lag-ms s1
        :recheck-needed? false
        :sustained-breach? false
        :blip-suppressed? false}

       (nil? s2-ms)
       {:effective-lag-ms s1
        :recheck-needed? true
        :sustained-breach? true
        :blip-suppressed? false}

       (> (double s2-ms) ceil)
       {:effective-lag-ms (max s1 (double s2-ms))
        :recheck-needed? false
        :sustained-breach? true
        :blip-suppressed? false}

       :else
       {:effective-lag-ms (double s2-ms)
        :recheck-needed? false
        :sustained-breach? false
        :blip-suppressed? true
        :initial-blip-ms s1}))))

(defn evaluate-bip058-cutover-conservation
  "Pure Wave 16B Sans-IO evaluator for BIP-058 zero-reset devnet cutover conservation.
   Checks pre-cutover vs post-cutover balances, total supply, escrows, and multi-node digests.
   Fails closed on ANY balance delta, supply drift, escrow loss, or multi-node digest skew."
  [{:keys [pre-balances post-balances pre-supply post-supply pre-escrows post-escrows node-digests]}]
  (let [bal-ok? (and (map? pre-balances) (map? post-balances) (= pre-balances post-balances))
        sup-ok? (and (integer? pre-supply) (integer? post-supply) (= (long pre-supply) (long post-supply)))
        esc-ok? (and (some? pre-escrows) (= pre-escrows post-escrows))
        digs (vec (or node-digests []))
        dig-ok? (and (seq digs) (every? some? digs) (= 1 (count (set digs))))
        breaches (cond-> []
                   (not bal-ok?) (conj :balance-drift)
                   (not sup-ok?) (conj :supply-drift)
                   (not esc-ok?) (conj :escrow-drift)
                   (not dig-ok?) (conj :multi-node-digest-skew))]
    {:ok? (empty? breaches)
     :zero-balance-loss? bal-ok?
     :zero-supply-drift? sup-ok?
     :zero-escrow-loss? esc-ok?
     :zero-multi-node-skew? dig-ok?
     :breaches breaches}))

(defn check-telemetry-ceilings
  "Evaluates `telemetry` against BIP-048 §7.2 ceilings. Returns vector of breach keywords."
  [telemetry]
  (let [t (or telemetry {})
        save-ms (double (or (:state-save-p95-ms t) 0.0))
        lag-ms (double (or (:event-loop-lag-p95-ms t) 0.0))
        heap-mib (double (or (:heap-used-mib t) 0.0))
        sc4-err (long (or (:sc4-errors t) 0))
        halt-err (long (or (:halt-errors t) 0))
        restarts (long (or (:unhandled-restarts t) 0))
        stalled? (boolean (:stalled? t))
        cell-active? (true? (:cell-shadow-active? t))
        cell-mode (some-> (:cell-shadow-mode t) name str/lower-case)
        cell-active-count (long (or (:cell-shadow-active-cells t) 0))
        cell-healthy (:cell-shadow-healthy? t)
        cell-div (:cell-shadow-divergences t)
        cell-cons (:cell-shadow-conservation-errors t)
        cell-pcid (:cell-shadow-puzzle-cid-drifts t)
        cell-merr (:cell-shadow-mirror-errors t)]
    (cond-> []
      (> save-ms (:max-state-save-p95-ms telemetry-ceilings)) (conj :state-save-p95-exceeded)
      (> lag-ms (:max-event-loop-lag-p95-ms telemetry-ceilings)) (conj :event-loop-lag-p95-exceeded)
      (> heap-mib (:max-heap-used-mib telemetry-ceilings)) (conj :heap-used-mib-exceeded)
      (pos? sc4-err) (conj :sc4-errors-nonzero)
      (pos? halt-err) (conj :halt-errors-nonzero)
      (pos? restarts) (conj :unhandled-restarts-nonzero)
      stalled? (conj :finalized-epoch-stalled)
      (and (= "disabled" cell-mode) (pos? cell-active-count))
      (conj :cell-mode-disabled-with-live-cells)
      (and cell-active? (false? cell-healthy))
      (conj :cell-shadow-unhealthy)
      (and cell-active? (or (nil? cell-div) (nil? cell-cons) (nil? cell-pcid) (nil? cell-merr)))
      (conj :cell-shadow-telemetry-missing)
      (and (integer? cell-div) (pos? (long cell-div))) (conj :cell-shadow-divergence-nonzero)
      (and (integer? cell-cons) (pos? (long cell-cons))) (conj :cell-shadow-conservation-breach)
      (and (integer? cell-pcid) (pos? (long cell-pcid))) (conj :cell-shadow-puzzle-cid-drift)
      (and (integer? cell-merr) (pos? (long cell-merr))) (conj :cell-shadow-mirror-error-nonzero)
      (true? (:cell-shadow-legacy-mutation-detected? t)) (conj :cell-shadow-mutated-legacy-state)
      (true? (:browser-sci-bundle-contaminated? t)) (conj :browser-sci-split-violated)
      (and (number? (:cpu-usage-pct t))
           (> (double (:cpu-usage-pct t)) (:max-cpu-usage-pct telemetry-ceilings)))
      (conj :idle-cpu-usage-exceeded))))

(defn evaluate-idle-cpu-lag-regression
  "Pure BIP-081 §6 SC-6 idle-CPU & event-loop-lag regression guard.
   Fails closed unless `samples` is non-empty, every relay sample is `:ok? true` with
   numeric `:cpu-usage-pct` and `:event-loop-lag-p95-ms`, and all samples satisfy
   `cpu-usage-pct <= max-cpu-usage-pct` (default `25.0%`) and
   `event-loop-lag-p95-ms <= max-event-loop-lag-p95-ms` (default `50.0ms`)."
  [{:keys [samples ceilings]}]
  (let [eff (merge idle-cpu-lag-ceilings ceilings)
        max-cpu (double (:max-cpu-usage-pct eff))
        max-lag (double (:max-event-loop-lag-p95-ms eff))
        min-n (long (max 1 (long (or (:min-samples eff) 1))))
        xs (vec (or samples []))
        insufficient? (< (count xs) min-n)
        offenders
        (vec
         (keep (fn [s]
                 (let [ok? (true? (:ok? s))
                       cpu (:cpu-usage-pct s)
                       lag (:event-loop-lag-p95-ms s)
                       missing? (or (not (number? cpu)) (not (number? lag)))
                       cpu-bad? (and ok? (number? cpu) (> (double cpu) max-cpu))
                       lag-bad? (and ok? (number? lag) (> (double lag) max-lag))
                       reasons (cond-> []
                                 (not ok?) (conj :unreachable-relay)
                                 (and ok? missing?) (conj :missing-telemetry)
                                 cpu-bad? (conj :idle-cpu-exceeded)
                                 lag-bad? (conj :idle-lag-p95-exceeded))]
                   (when (seq reasons)
                     {:relay (:relay s)
                      :cpu-usage-pct cpu
                      :event-loop-lag-p95-ms lag
                      :reasons reasons})))
               xs))
        breaches (vec (distinct (concat (when insufficient? [:insufficient-samples])
                                        (mapcat :reasons offenders))))
        num-cpus (keep #(when (and (true? (:ok? %)) (number? (:cpu-usage-pct %)))
                          (double (:cpu-usage-pct %)))
                       xs)
        num-lags (keep #(when (and (true? (:ok? %)) (number? (:event-loop-lag-p95-ms %)))
                          (double (:event-loop-lag-p95-ms %)))
                       xs)]
    {:ok? (empty? breaches)
     :breaches breaches
     :sample-count (count xs)
     :max-observed-cpu-pct (when (seq num-cpus) (apply max num-cpus))
     :max-observed-lag-p95-ms (when (seq num-lags) (apply max num-lags))
     :offenders offenders
     :ceilings eff}))

(defn evaluate-gate0-cell-conservation
  "Pure Safety Gate 0 (`N1`/`N2`/`N3a`) 9-bucket Cell conservation & mode-authority evaluator.
   Verifies:
   1. All 9 buckets (`:liquid`, `:escrows`, `:bounties`, `:vaults`, `:rollup-escrows`,
      `:htlc`, `:root-unallocated`, `:total-burned`, `:sunset-custody-burned`) are non-negative
      integers and sum exactly to `:genesis-plus-minted` (`lhs == rhs`).
   2. Whenever `:active-cells > 0`, `:mode` MUST NOT be `:disabled` (`N1` guard).
   3. `:healthy?` is `true`, `:divergence-count == 0`, and `:conservation-error-count == 0`."
  [{:keys [mode healthy? active-cells divergence-count conservation-error-count
           buckets genesis-plus-minted]}]
  (let [b (or buckets {})
        req-keys [:liquid :escrows :bounties :vaults :rollup-escrows
                  :htlc :root-unallocated :total-burned :sunset-custody-burned]
        vals-ok? (and (map? buckets)
                      (every? #(let [v (get b %)] (and (integer? v) (not (neg? (long v))))) req-keys)
                      (integer? genesis-plus-minted)
                      (not (neg? (long genesis-plus-minted))))
        lhs (if vals-ok?
              (reduce + 0 (map #(long (get b %)) req-keys))
              -1)
        rhs (if (integer? genesis-plus-minted) (long genesis-plus-minted) -2)
        mode-str (some-> mode name str/lower-case)
        act-n (long (or active-cells 0))
        div-n (long (or divergence-count 0))
        cons-n (long (or conservation-error-count 0))
        breaches (cond-> []
                   (not vals-ok?) (conj :invalid-bucket-values)
                   (and vals-ok? (not= lhs rhs)) (conj :nine-bucket-supply-mismatch)
                   (and (= "disabled" mode-str) (pos? act-n)) (conj :cell-mode-disabled-with-live-cells)
                   (false? healthy?) (conj :cell-shadow-unhealthy)
                   (pos? div-n) (conj :cell-shadow-divergence-nonzero)
                   (pos? cons-n) (conj :cell-shadow-conservation-breach))]
    {:ok? (empty? breaches)
     :lhs lhs
     :rhs rhs
     :delta (if vals-ok? (- lhs rhs) nil)
     :mode mode-str
     :active-cells act-n
     :breaches breaches}))

(defn verify-shrinkage-delta
  "Pure `BIP-048 §5.2` mechanical shrinkage ratchet (`AGENTS.md` Rule 2 / v1.4 Axiom `L1`).
   Accepts `baseline` and `current` maps `{:shell-loc <nat-int> :shell-atoms <nat-int>}`
   and returns `{:ok? bool :shrank? bool :shell-loc-delta int :shell-atoms-delta int :reason kw}`.
   Fails closed (`:invalid-metrics`) if any required metric is missing or negative;
   passes iff neither metric regressed (`<= 0`) and at least one strictly decreased (`< 0`)."
  [baseline current]
  (let [b-loc (:shell-loc baseline)
        c-loc (:shell-loc current)
        b-atoms (:shell-atoms baseline)
        c-atoms (:shell-atoms current)
        valid? (and (integer? b-loc) (>= b-loc 0)
                    (integer? c-loc) (>= c-loc 0)
                    (integer? b-atoms) (>= b-atoms 0)
                    (integer? c-atoms) (>= c-atoms 0))]
    (if-not valid?
      {:ok? false
       :shrank? false
       :shell-loc-delta nil
       :shell-atoms-delta nil
       :reason :invalid-metrics}
      (let [d-loc (- (long c-loc) (long b-loc))
            d-atoms (- (long c-atoms) (long b-atoms))
            no-regression? (and (<= d-loc 0) (<= d-atoms 0))
            shrank? (and no-regression? (or (neg? d-loc) (neg? d-atoms)))]
        {:ok? shrank?
         :shrank? shrank?
         :shell-loc-delta d-loc
         :shell-atoms-delta d-atoms
         :reason (cond
                   shrank? :ok
                   (not no-regression?) :regression-detected
                   :else :zero-net-shrinkage)}))))

(def wave1a-memory-ceilings
  "Hard `BIP-050` Draft 9 §6 calibration ceilings for `1 JVM + 1 Node` `--expose-gc` verification."
  {:max-node-heap-mib 384.0
   :max-jvm-heap-mib 384.0
   :max-save-p95-ms 25.0
   :max-lag-p95-ms 50.0
   :max-unattributed-ab-pct 5.0})

(defn verify-wave1a-memory-ceiling
  "Pure `BIP-050` Draft 9 §6 `1 JVM + 1 Node` `--expose-gc` memory/latency/fuel-parity gate.
   Validates:
   - non-negative finite metrics (fails closed `:invalid-calibration-metrics` if missing/negative)
   - `node-heap-used-mib <= 384.0`, `jvm-heap-used-mib <= 384.0`
   - `save-p95-ms <= 25.0`, `lag-p95-ms <= 50.0`, `unattributed-ab-pct <= 5.0`
   - `jvm-tuples-scanned == node-tuples-scanned` (bit-identical deterministic fuel parity)."
  [{:keys [node-heap-used-mib jvm-heap-used-mib save-p95-ms lag-p95-ms
           unattributed-ab-pct jvm-tuples-scanned node-tuples-scanned]}]
  (let [nums [node-heap-used-mib jvm-heap-used-mib save-p95-ms lag-p95-ms unattributed-ab-pct]
        valid? (and (every? #(and (number? %) (not (neg? (double %)))) nums)
                    (integer? jvm-tuples-scanned) (>= (long jvm-tuples-scanned) 0)
                    (integer? node-tuples-scanned) (>= (long node-tuples-scanned) 0))]
    (if-not valid?
      {:ok? false :breaches [:invalid-calibration-metrics]}
      (let [breaches (cond-> []
                       (> (double node-heap-used-mib) (:max-node-heap-mib wave1a-memory-ceilings))
                       (conj :node-heap-exceeded)
                       (> (double jvm-heap-used-mib) (:max-jvm-heap-mib wave1a-memory-ceilings))
                       (conj :jvm-heap-exceeded)
                       (> (double save-p95-ms) (:max-save-p95-ms wave1a-memory-ceilings))
                       (conj :save-p95-exceeded)
                       (> (double lag-p95-ms) (:max-lag-p95-ms wave1a-memory-ceilings))
                       (conj :lag-p95-exceeded)
                       (> (double unattributed-ab-pct) (:max-unattributed-ab-pct wave1a-memory-ceilings))
                       (conj :unattributed-ab-exceeded)
                       (not= (long jvm-tuples-scanned) (long node-tuples-scanned))
                       (conj :fuel-parity-mismatch))]
        {:ok? (empty? breaches)
         :breaches breaches
         :ceilings wave1a-memory-ceilings}))))

(defn evaluate-soak-gate
  "Pure mechanical soak-gate evaluator.
   Input map:
     {:mode (:devnet | :prod)
      :touched-paths [\"src/...\"]
      :scenario-results {:s-cli-strict {:status :pass :behavioral? true :duration-ms 120} ...}
      :twin-review {:status :pass :personas 3}
      :telemetry {:state-save-p95-ms ... :event-loop-lag-p95-ms ... :heap-used-mib ...}
      :shrinkage-delta <optional result of verify-shrinkage-delta>
      :require-shrinkage? <optional bool; fails closed if true and shrinkage-delta is nil>
      :require-explicit-behavioral? <optional bool; v1.5 Axiom L1: requires explicit :behavioral? true>
      :elapsed-min <number>
      :elapsed-epochs <int>}
   Returns deterministic promotion decision map."
  [{:keys [mode touched-paths scenario-results twin-review telemetry shrinkage-delta
           require-shrinkage? require-explicit-behavioral? elapsed-min elapsed-epochs]}]
  (let [eff-mode (if (contains? mode-floors mode) mode :devnet)
        {:keys [t-base t-min-real epochs-per-min]} (get mode-floors eff-mode)
        paths (vec (distinct (remove str/blank? (map str (or touched-paths [])))))
        results (or scenario-results {})
        req-ids (required-scenarios-for-paths paths)
        behavioral-ok? (fn [sid]
                         (let [r (get results sid)]
                           (if (true? require-explicit-behavioral?)
                             (true? (:behavioral? r))
                             (not (false? (:behavioral? r))))))
        passed? (fn [sid]
                  (and (= :pass (:status (get results sid)))
                       (behavioral-ok? sid)))
        missing (vec (remove #(contains? results %) req-ids))
        non-behavioral (vec (filter #(and (= :pass (:status (get results %)))
                                          (not (behavioral-ok? %)))
                                    req-ids))
        failed (vec (filter #(and (contains? results %)
                                  (not= :pass (:status (get results %))))
                            req-ids))
        path-covered? (fn [p]
                        (let [sids (scenarios-for-path p)]
                          (and (seq sids) (every? passed? sids))))
        covered-paths (count (filter path-covered? paths))
        diff-coverage (if (seq paths)
                        (/ (double covered-paths) (double (count paths)))
                        0.0)
        twin-ok? (= :pass (:status twin-review))
        effective-coverage (if twin-ok? diff-coverage 0.0)
        raw-floor (Math/ceil (* (double t-base) (- 1.0 (* 0.75 effective-coverage))))
        soak-floor-min (long (max t-min-real (min t-base (long raw-floor))))
        required-epochs (long (* soak-floor-min epochs-per-min))
        breaches (check-telemetry-ceilings telemetry)
        elapsed-m (double (or elapsed-min 0.0))
        elapsed-e (long (or elapsed-epochs 0))
        time-ok? (and (>= elapsed-m (double soak-floor-min))
                      (>= elapsed-e required-epochs))
        shrinkage-missing? (and (true? require-shrinkage?) (nil? shrinkage-delta))
        shrinkage-ok? (cond
                        shrinkage-missing? false
                        (some? shrinkage-delta) (true? (:ok? shrinkage-delta))
                        :else true)
        block-reasons (cond-> []
                        (seq missing) (conj :missing-required-scenarios)
                        (seq failed) (conj :failed-required-scenarios)
                        (seq non-behavioral) (conj :non-behavioral-scenarios)
                        (not twin-ok?) (conj :twin-review-not-passed)
                        (seq breaches) (conj :telemetry-ceiling-breach)
                        shrinkage-missing? (conj :shrinkage-delta-missing)
                        (and (some? shrinkage-delta) (not shrinkage-ok?)) (conj :shrinkage-ratchet-failed)
                        (not time-ok?) (conj :soak-floor-not-met))
        promote? (empty? block-reasons)]
    {:mode eff-mode
     :promote? promote?
     :rollback-recommended? (boolean (seq breaches))
     :diff-coverage diff-coverage
     :covered-paths covered-paths
     :total-paths (count paths)
     :required-scenarios req-ids
     :missing-scenarios missing
     :failed-scenarios failed
     :non-behavioral-scenarios non-behavioral
     :twin-review-ok? twin-ok?
     :shrinkage-ok? shrinkage-ok?
     :ceiling-breaches breaches
     :soak-floor-min soak-floor-min
     :required-epochs required-epochs
     :elapsed-min elapsed-m
     :elapsed-epochs elapsed-e
     :block-reasons block-reasons}))

(defn- median-long
  [xs]
  (let [s (vec (sort xs))
        n (count s)]
    (cond
      (zero? n) 0
      (odd? n) (long (nth s (quot n 2)))
      :else (long (quot (+ (long (nth s (dec (quot n 2))))
                           (long (nth s (quot n 2))))
                        2)))))

(defn compute-velocity-sla-scorecard
  "Pure Hillclimb Velocity @ Six-Nines SLA scorecard calculator (`Axiom seq 2612`).
   - `tracker-items`: seq of `{:item-id ... :open-ms <long> :active-ms <long>}`
   - `sla-window`: `{:total-probes <pos-int> :failed-probes <nat-int>}`"
  [tracker-items {:keys [total-probes failed-probes]}]
  (let [cycles (->> (or tracker-items [])
                    (keep (fn [{:keys [open-ms active-ms]}]
                            (when (and (number? open-ms) (number? active-ms) (>= active-ms open-ms))
                              (long (- active-ms open-ms)))))
                    vec)
        tot (max 1 (long (or total-probes 0)))
        fail (max 0 (min tot (long (or failed-probes 0))))
        avail (/ (double (- tot fail)) (double tot))
        six-nines 0.999999]
    {:items-measured (count cycles)
     :median-cycle-ms (median-long cycles)
     :max-cycle-ms (if (seq cycles) (long (apply max cycles)) 0)
     :total-probes tot
     :failed-probes fail
     :availability avail
     :six-nines-target six-nines
     :meets-six-nines? (>= avail six-nines)}))

(defn- strip-comment-lines
  [src]
  (->> (str/split-lines (str (or src "")))
       (remove #(re-find #"^\s*;" %))
       (str/join "\n")))

(defn evaluate-s6-atom-ceiling
  "Pure Wave 17B S6-final static ceiling evaluator (Sans-IO, aligned with `Lumen 545`):
   - Counts non-comment `atom` constructor forms in `full-node-src` against `max-full-node-atoms` (default `5`).
   - Counts top-level `defn` / `defn-` definitions in `light-node-core-src` against
     `max-light-node-core-defns` (default `0`; `nil` `light-node-core-src` represents Wave 18 deletion
     and counts as `0` with `:light-node-core-deleted? true`).
   - Fails closed if `full-node-src` is missing/blank."
  [{:keys [full-node-src light-node-core-src max-full-node-atoms max-light-node-core-defns]
    :or {max-full-node-atoms 5
         max-light-node-core-defns 0}}]
  (if-not (and (string? full-node-src) (not (str/blank? full-node-src)))
    {:ok? false
     :error :missing-full-node-src
     :full-node-atoms nil
     :light-node-core-defns nil
     :light-node-core-deleted? (nil? light-node-core-src)}
    (let [fn-clean (strip-comment-lines full-node-src)
          atom-re (re-pattern (str "\\(\\s*at" "om\\b"))
          fn-atoms (count (re-seq atom-re fn-clean))
          deleted? (nil? light-node-core-src)
          core-defns (if deleted?
                       0
                       (count (re-seq #"(?m)^\s*\(defn-?\s+" (str light-node-core-src))))
          atoms-ok? (<= fn-atoms (long max-full-node-atoms))
          defns-ok? (<= core-defns (long max-light-node-core-defns))]
      {:ok? (and atoms-ok? defns-ok?)
       :full-node-atoms fn-atoms
       :max-full-node-atoms (long max-full-node-atoms)
       :atoms-ok? atoms-ok?
       :light-node-core-defns core-defns
       :max-light-node-core-defns (long max-light-node-core-defns)
       :light-node-core-deleted? deleted?
       :defns-ok? defns-ok?})))

(defn evaluate-dtls-no-zombie-invariant
  "Pure Wave 18B evaluator (`BUG-DTLS-DROP-ZOMBIE-DEADLOCK-AND-BROWSER-RPC-STALL`):
   A DTLS connection admitted into open state at strikes `s` MUST NOT enter a silent
   pre-auth `:drop` zombie deadlock where authenticated first-frame unwrap is blocked
   without closing the connection.
   Passes iff:
   - Either connect was rejected/closed (`connect-action != :allow`) OR
   - Authenticated first-frame unwrap runs before unauth `:drop` (`auth-before-drop? true`) OR
   - Frame action on unauth peer is `:allow` (not silent `:drop`)."
  [{:keys [connect-action frame-action auth-before-drop? closed-on-drop?]}]
  (let [connect-open? (= :allow connect-action)
        silent-drop? (and (= :drop frame-action) (not (true? closed-on-drop?)))
        zombie-deadlock? (and connect-open? silent-drop? (not (true? auth-before-drop?)))]
    {:ok? (not zombie-deadlock?)
     :zombie-deadlock? zombie-deadlock?
     :connect-action connect-action
     :frame-action frame-action
     :auth-before-drop? (boolean auth-before-drop?)
     :closed-on-drop? (boolean closed-on-drop?)}))

(defn evaluate-light-core-deleted
  "Pure Wave 18B evaluator (`CHORE-WAVE18-DELETE-LIGHT-CORE-SHIM-AND-ENV2-L1`):
   Passes iff `src/bitecho/light_node/core.cljc` is deleted (`light-node-core-exists? false`)
   and both `src/` and `test/` have `0` remaining `[bitecho.light-node.core ...]` requires."
  [{:keys [light-node-core-exists? src-light-core-requires test-light-core-requires]}]
  (let [deleted? (false? light-node-core-exists?)
        src-n (long (or src-light-core-requires 0))
        test-n (long (or test-light-core-requires 0))
        ok? (and deleted? (zero? src-n) (zero? test-n))]
    {:ok? ok?
     :light-node-core-deleted? deleted?
     :src-light-core-requires src-n
     :test-light-core-requires test-n}))

(defn evaluate-env2-all-shells-wire
  "Pure Wave 18B/18D/19 evaluator (`FEAT-WAVE19-ENV2-ALL-7-SHELLS-WIRE`):
   Verifies every supplied shell source map (`{shell-name source-str}`) references
   `encode-agent-envelope-wire` (zero-backref canonical Fressian for `:v 2`) and
   contains `0` raw `(fressian/encode-wire env|bind-env|signed-env|envelope|payload|wrapped|msg)`
   outbound agent-envelope calls (without false-positiving on non-envelope structs like
   `query-env`, `q-env`, `clean-state`, directory descriptors, or internal `:receive-gossip`)."
  [{:keys [shell-sources]}]
  (if-not (and (map? shell-sources) (seq shell-sources))
    {:ok? false :error :missing-shell-sources :per-shell {}}
    (let [per-shell
          (into {}
                (map (fn [[k src]]
                       (let [s (str (or src ""))
                             has-canon? (boolean (re-find #"encode-agent-envelope-wire" s))
                             raw-count (count (re-seq #"\(fressian/encode-wire\s+(?:env|bind-env|signed-env|envelope|payload|wrapped|msg)\b" s))]
                         [k {:has-canonical-encoder? has-canon?
                             :raw-encode-wire-count raw-count
                             :ok? (and has-canon? (zero? raw-count))}]))
                     shell-sources))
          all-ok? (every? :ok? (vals per-shell))]
      {:ok? all-ok?
       :shells-checked (count per-shell)
       :per-shell per-shell})))

(def northstar-wave19-baseline
  "Canonical Wave 19 (`598ab194`) baseline scorecard for Simon's Overnight Northstar
   (`Axiom 3003`, `Nexus 2430`): net `src/` LOC, shell LOC, shell state atoms, and
   duplicate top-level `defn` names across shells."
  {:baseline-sha "598ab194"
   :total-src-loc 188695
   :shell-loc 52592
   :shell-atoms 141
   :dup-shell-defns 107})

(defn evaluate-northstar-scorecard
  "Pure Wave 20B Overnight Northstar scorecard evaluator (`FEAT-WAVE20-NORTHSTAR-SCORECARD`).
   Computes exact deltas vs `baseline` (defaulting to `northstar-wave19-baseline`) and
   enforces non-regression on shell atom count and (unless `:allow-net-increase? true`)
   total `src/` LOC."
  [{:keys [total-src-loc shell-loc shell-atoms dup-shell-defns baseline allow-net-increase?]}]
  (let [base (merge northstar-wave19-baseline baseline)
        cur-loc (long (or total-src-loc 0))
        cur-sh-loc (long (or shell-loc 0))
        cur-atoms (long (or shell-atoms 0))
        cur-dups (long (or dup-shell-defns 0))
        d-loc (- cur-loc (long (:total-src-loc base)))
        d-sh-loc (- cur-sh-loc (long (:shell-loc base)))
        d-atoms (- cur-atoms (long (:shell-atoms base)))
        d-dups (- cur-dups (long (:dup-shell-defns base)))
        atoms-ok? (<= cur-atoms (long (:shell-atoms base)))
        loc-ok? (or (true? allow-net-increase?) (<= cur-loc (long (:total-src-loc base))))
        valid-inputs? (and (pos? cur-loc) (pos? cur-sh-loc))]
    {:ok? (boolean (and valid-inputs? atoms-ok? loc-ok?))
     :baseline-sha (:baseline-sha base)
     :atoms-ok? atoms-ok?
     :loc-ok? loc-ok?
     :current {:total-src-loc cur-loc
               :shell-loc cur-sh-loc
               :shell-atoms cur-atoms
               :dup-shell-defns cur-dups}
     :baseline (select-keys base [:total-src-loc :shell-loc :shell-atoms :dup-shell-defns])
     :deltas {:total-src-loc d-loc
              :shell-loc d-sh-loc
              :shell-atoms d-atoms
              :dup-shell-defns d-dups}}))
