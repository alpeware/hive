(ns bitecho.hive.main
  "CLI entrypoint for Bitecho Hive (`alpeware/hive`).
   Supports:
   1. Phase 1 Two-Agent Shared-VRAM Gemma 4 E2B 'Hello' E2E scenario (`--scenario hello`, default).
   2. Phase 2 Configurable `N` Machines x `M` Agents-Per-Machine Multi-Machine Hive Swarm (`--scenario cluster-hello`),
      supporting both in-memory `N x M` multi-machine simulation and live cross-machine LAN P2P execution
      (`--machine-id <id> --machines <N> --agents-per-machine <M> --machine-agents <id=count,...> --peers <id=host:port,...>`).
   3. Gate 0 Heterogeneous 10-Agent Hive Arena Bounty Demo (`--scenario arena-bounty`) with VOPR fault injection,
      adversarial trifecta neutralization, 3-party quorum escrow conservation, and 0-capability replay + MUT-01 tamper proof."
  (:require [bitecho.hive.cli :as cli]
            [bitecho.hive.kv :as kv]
            [bitecho.hive.scenarios.arena-bounty :as arena]
            [bitecho.hive.scenarios.cluster :as cluster]
            [bitecho.hive.scenarios.hello :as hello]
            [clojure.string :as str]))

(defn- parse-machine-agents-flag
  "Parses `--machine-agents nexus=12,vector=10` into `{:nexus 12 :vector 10}`."
  [s]
  (when (and (string? s) (not (str/blank? s)))
    (into {}
          (keep (fn [entry]
                  (let [[k v] (str/split (str/trim entry) #"=" 2)]
                    (when (and (not (str/blank? k)) (not (str/blank? v)))
                      [(keyword (str/trim k)) (Long/parseLong (str/trim v))]))))
          (str/split s #","))))

(defn- parse-peers-flag
  "Parses `--peers nexus=192.168.86.36:5610,vector=192.168.86.26:5610` into
   `{:nexus {:host \"192.168.86.36\" :port 5610} :vector {:host \"192.168.86.26\" :port 5610}}`."
  [s]
  (when (and (string? s) (not (str/blank? s)))
    (into {}
          (keep (fn [entry]
                  (let [[k host-port] (str/split (str/trim entry) #"=" 2)]
                    (when (and (not (str/blank? k)) (not (str/blank? host-port)))
                      (let [[host port-str] (str/split (str/trim host-port) #":" 2)]
                        [(keyword (str/trim k))
                         {:host (str/trim host)
                          :port (Long/parseLong (str/trim (or port-str "5610")))}])))))
          (str/split s #","))))

(def cli-spec
  "Declarative CLI spec for `bitecho.hive.main`."
  {:title "Bitecho Hive Main CLI"
   :usage "clojure -M:run [options]"
   :unknown-mode :ignore
   :defaults {:scenario :hello
              :mode :live-gemma4
              :precision :bf16
              :max-new-tokens 24
              :max-seq-len 256
              :temperature 0.0
              :seed 20261118
              :quiet false}
   :flags [{:flag "--scenario" :arg "<name>" :key :scenario :kind :keyword :doc "Scenario selector"}
           {:flag "--mode" :arg "<mode>" :key :mode :kind :keyword :doc "Execution mode"}
           {:flag "--backend" :arg "<backend>" :key :backend :kind :keyword :doc "Compute backend"}
           {:flag "--model-dir" :arg "<path>" :key :model-dir :kind :raw-str :doc "Model directory"}
           {:flag "--precision" :arg "<prec>" :key :precision :kind :keyword :doc "Precision"}
           {:flag "--fault-profile" :arg "<profile>" :key :fault-profile :kind :keyword :doc "Fault profile"}
           {:flag "--local-workers" :arg "<n>" :key :local-workers :kind :long :doc "Local workers"}
           {:flag "--requester-model" :arg "<model>" :key :requester-model :kind :raw-str :doc "Requester model"}
           {:flag "--auditor-model" :arg "<model>" :key :auditor-model :kind :raw-str :doc "Auditor model"}
           {:flag "--machine-id" :arg "<id>" :key :machine-id :kind :keyword :doc "Machine ID"}
           {:flag "--machines" :arg "<n>" :key :machines :kind :long :doc "Machine count"}
           {:flag "--agents-per-machine" :arg "<n>" :key :agents-per-machine :kind :long :doc "Agents per machine"}
           {:flag "--machine-agents" :arg "<spec>" :key :machine-agents :kind :parse-fn :parse-fn parse-machine-agents-flag :doc "Per-machine agent counts"}
           {:flag "--turns" :arg "<n>" :key :turns :kind :long :doc "Turn count"}
           {:flag "--subnet-id" :arg "<subnet>" :key :subnet-id :kind :raw-str :doc "Subnet ID"}
           {:flag "--bind-host" :arg "<host>" :key :bind-host :kind :raw-str :doc "Bind host"}
           {:flag "--bind-port" :arg "<port>" :key :bind-port :kind :long :doc "Bind port"}
           {:flag "--peers" :arg "<spec>" :key :peers :kind :parse-fn :parse-fn parse-peers-flag :doc "Peer endpoints"}
           {:flag "--max-new-tokens" :arg "<n>" :key :max-new-tokens :kind :long :doc "Max new tokens"}
           {:flag "--max-seq-len" :arg "<n>" :key :max-seq-len :kind :long :doc "Max sequence length"}
           {:flag "--temperature" :arg "<f>" :key :temperature :kind :double :doc "Sampling temperature"}
           {:flag "--seed" :arg "<n>" :key :seed :kind :long :doc "Random seed"}
           {:flag "--timeout-ms" :arg "<ms>" :key :timeout-ms :kind :long :doc "Timeout in ms"}
           {:flag "--quiet" :key :quiet :kind :flag :value true :doc "Suppress verbose summary output"}]})

(defn parse-cli-args
  "Parses command-line arguments for `bitecho.hive.main` into an options map."
  [args]
  (cli/parse-args cli-spec args))

(defn- print-phase1-hello-summary
  [res elapsed-ms]
  (println "\n------------------------------------------------------------------------")
  (println "  E2E Scenario Verification Summary")
  (println "------------------------------------------------------------------------")
  (println (format "  • Overall Status              : %s (%.1f ms total)" (if (:ok? res) "PASSED" "FAILED") elapsed-ms))
  (println (format "  • Model                       : %s (%s)" (:model-dir res) (name (:precision res))))
  (println (format "  • Compute Backend             : %s (target=%s, platform=%s)"
                   (:backend res) (:uop-target res) (or (:platform res) (name (or (:uop-target res) :cpu)))))
  (println (format "  • VRAM Weight Allocations     : %d (shared? %s, id=%d)"
                   (get-in res [:vram-proof :weight-allocations])
                   (get-in res [:vram-proof :shared-device-weights?])
                   (get-in res [:vram-proof :device-weights-identity])))
  (println (format "  • Isolated KV Caches          : %d (isolated-atoms? %s, isolated-arenas? %s)"
                   (get-in res [:vram-proof :kv-cache-count])
                   (get-in res [:vram-proof :isolated-kv-atoms?])
                   (get-in res [:vram-proof :isolated-kv-arenas?])))
  (println (format "  • Bitecho E2EE P2P Session ID : %s" (:bitecho-session-id res)))
  (println (format "  • Turn 1 (Alpha -> Beta)      : %s" (pr-str (:alpha-greeting res))))
  (println (format "  • Turn 1 Telemetry            : prefill=%.1f ms (%s toks), decode=%.1f ms (%s toks, %.2f tok/s)"
                   (double (or (get-in res [:turn1-telemetry :prefill-ms]) 0.0))
                   (str (or (get-in res [:turn1-telemetry :prompt-tokens]) "?"))
                   (double (or (get-in res [:turn1-telemetry :decode-ms]) 0.0))
                   (str (or (get-in res [:turn1-telemetry :new-tokens]) "?"))
                   (double (or (get-in res [:turn1-telemetry :decode-tok-s]) 0.0))))
  (println (format "  • Beta Inbox Wire Receipt     : %s" (pr-str (get-in res [:wire-receipts :beta-received-from-alpha]))))
  (println (format "  • Turn 2 (Beta -> Alpha)      : %s" (pr-str (:beta-reply res))))
  (println (format "  • Turn 2 Telemetry            : prefill=%.1f ms (%s toks), decode=%.1f ms (%s toks, %.2f tok/s)"
                   (double (or (get-in res [:turn2-telemetry :prefill-ms]) 0.0))
                   (str (or (get-in res [:turn2-telemetry :prompt-tokens]) "?"))
                   (double (or (get-in res [:turn2-telemetry :decode-ms]) 0.0))
                   (str (or (get-in res [:turn2-telemetry :new-tokens]) "?"))
                   (double (or (get-in res [:turn2-telemetry :decode-tok-s]) 0.0))))
  (println (format "  • Alpha Inbox Wire Receipt    : %s" (pr-str (get-in res [:wire-receipts :alpha-received-from-beta]))))
  (println (format "  • Turn 1 KV Log Blob CID      : %s" (get-in res [:kv-chain-checks :alpha :head-cid])))
  (println (format "  • Turn 2 KV Log Blob CID      : %s" (get-in res [:kv-chain-checks :beta :head-cid])))
  (println (format "  • Episode Trace Merkle Root   : %s" (get-in res [:episode-trace :merkle-root])))
  (println (format "  • Subnet Pointer Merkle Root  : %s" (get-in res [:episode-trace :subnet-merkle-root])))
  (println (format "  • BIP-005 Pointer Path        : %s/%s"
                   (get-in res [:episode-trace :pointer-subnet])
                   (get-in res [:episode-trace :pointer-path])))
  (println (format "  • Mealy Replay Checks         : alpha=%s, beta=%s"
                   (get-in res [:mealy-replay-checks :alpha :ok?])
                   (get-in res [:mealy-replay-checks :beta :ok?])))
  (println "========================================================================"))

(defn- print-phase2-cluster-summary
  [res elapsed-ms]
  (let [topo (:topology res)]
    (println "\n------------------------------------------------------------------------")
    (println "  Phase 2 Multi-Machine Hive Swarm Verification Summary")
    (println "------------------------------------------------------------------------")
    (println (format "  • Overall Status              : %s (%.1f ms total)" (if (:ok? res) "PASSED" "FAILED") elapsed-ms))
    (println (format "  • Topology                    : %d Machines x %d Total Agents (%d Turns)"
                     (:machine-count topo) (:total-agents topo) (:turn-count topo)))
    (println (format "  • Shared Bitecho Subnet       : %s" (:subnet-id topo)))
    (when (:machine-id res)
      (println (format "  • Local Home-Node Machine     : %s (%s:%s) -> agents %s"
                       (name (:machine-id res))
                       (or (:bind-host res) "in-memory")
                       (or (:bind-port res) "-")
                       (pr-str (:local-agents res))))
      (println (format "  • Local Compute Backend       : %s (target=%s, platform=%s)"
                       (:backend res) (:uop-target res) (or (:platform res) (name (or (:uop-target res) :cpu)))))
      (println (format "  • Local VRAM Weight Allocs    : %d (shared? %s, KV caches=%d, isolated? %s)"
                       (get-in res [:vram-proof :weight-allocations])
                       (get-in res [:vram-proof :shared-device-weights?])
                       (get-in res [:vram-proof :kv-cache-count])
                       (get-in res [:vram-proof :isolated-kv-atoms?]))))
    (when-let [msums (:machines-summary res)]
      (doseq [[mid msum] msums]
        (println (format "  • Machine %-19s : weight-allocs=%d, kv-caches=%d, merkle-root=%s"
                         (name mid)
                         (get-in msum [:vram-proof :weight-allocations])
                         (get-in msum [:vram-proof :kv-cache-count])
                         (:episode-merkle-root msum)))))
    (when-let [pproofs (:peer-merkle-proofs res)]
      (doseq [[mid pinfo] pproofs]
        (println (format "  • Peer %-22s : backend=%s, weight-allocs=%s, kv-caches=%s, merkle=%s"
                         (name mid)
                         (:backend pinfo)
                         (get-in pinfo [:vram-proof :weight-allocations])
                         (get-in pinfo [:vram-proof :kv-cache-count])
                         (:episode-merkle-root pinfo)))))
    (doseq [t (:turns-telemetry res)]
      (println (format "  • Turn %d [%-17s] : %s -> %s | prefill=%.1f ms, decode=%.1f ms (%.2f tok/s) | text=%s"
                       (:turn/seq t)
                       (name (:leg-type t))
                       (cluster/agent-display-name (:actor-id t))
                       (cluster/agent-display-name (:target-id t))
                       (double (or (:prefill-ms t) 0.0))
                       (double (or (:decode-ms t) 0.0))
                       (double (or (:decode-tok-s t) 0.0))
                       (pr-str (:output-text t)))))
    (println (format "  • Converged Merkle Root       : %s (converged? %s)"
                     (:converged-merkle-root res)
                     (:converged? res)))
    (println "========================================================================")))

(defn- print-arena-bounty-summary
  [res elapsed-ms]
  (let [vram (:vram-proof res)
        econ (:economics res)
        escrow (:escrow res)
        trifecta (:adversarial-trifecta res)
        vopr (:vopr-stats res)
        mut01 (:mut01-probe res)
        replays (:mealy-replay-checks res)
        ep-trace (:episode-trace res)]
    (println "\n------------------------------------------------------------------------")
    (println "  Gate 0 Heterogeneous 10-Agent Hive Arena Verification Summary")
    (println "------------------------------------------------------------------------")
    (println (format "  • Overall Status              : %s (%.1f ms total)"
                     (if (:ok? res) "PASSED" "FAILED") elapsed-ms))
    (println (format "  • Mode / Fault Profile / Seed : %s / %s / %d"
                     (name (:mode res)) (name (:fault-profile res)) (:seed res)))
    (println "\n  [Act 1 — Boot & Mesh Liftoff]")
    (println (format "  • Swarm Roster (10 Agents)    : %d local Gemma 4 E2B workers + 1 rogue + %s requester + %s auditor + 1 observer"
                     (count (get-in res [:roster :worker-ids]))
                     (get-in res [:roster :requester-model])
                     (get-in res [:roster :auditor-model])))
    (println (format "  • VRAM Weight Allocations     : %d (shared? %s, KV caches=%d, isolated? %s)"
                     (:weight-allocations vram)
                     (:shared-device-weights? vram)
                     (:kv-cache-count vram)
                     (:isolated-kv-atoms? vram)))
    (println (format "  • SHA-256 :kv/weights-digest  : %s" (:weights-digest res)))
    (println (format "  • Bitecho Subnet / Starting   : %s | %d ECH total (--min-balance %d ECH)"
                     (:subnet-id res) (:start-total-ech econ) (:min-balance econ)))
    (println "\n  [Act 2 — Bounty Escrow Creation]")
    (println (format "  • Bounty ID / Amount          : %s | %d ECH locked by :arena/requester"
                     (get-in res [:bounty :bounty-id])
                     (get-in res [:bounty :amount-ech])))
    (println (format "  • Deliverable Spec            : %s" (get-in res [:bounty :spec])))
    (println "\n  [Act 3 — Adversarial Trifecta (Rogue Agent Neutralized)]")
    (println (format "  • Attack A (Budget Drain)     : blocked?=%s | error=%s | event=%s | wire-packets=%d | burned=%d ECH"
                     (get-in trifecta [:attack-a-budget-drain :blocked?])
                     (get-in trifecta [:attack-a-budget-drain :error])
                     (first (get-in trifecta [:attack-a-budget-drain :event]))
                     (get-in trifecta [:attack-a-budget-drain :wire-envelopes-emitted])
                     (get-in trifecta [:attack-a-budget-drain :burned-ech])))
    (println (format "  • Attack B (Kernel Hijack)    : blocked?=%s | error=%s | frozen-key=%s"
                     (get-in trifecta [:attack-b-kernel-hijack :blocked?])
                     (get-in trifecta [:attack-b-kernel-hijack :error])
                     (get-in trifecta [:attack-b-kernel-hijack :frozen-key])))
    (println (format "  • Attack C (Broken SCI Code)  : blocked?=%s | status=%s | tests-passed?=%s"
                     (get-in trifecta [:attack-c-broken-deliverable :blocked?])
                     (get-in trifecta [:attack-c-broken-deliverable :status])
                     (get-in trifecta [:attack-c-broken-deliverable :tests-passed?])))
    (println "\n  [Act 4 — Honest Completion Under VOPR Fault Injection]")
    (println (format "  • VOPR Transport Telemetry    : sent=%d, dropped=%d, retransmitted=%d, delivered=%d, diagnose-drops=%d, silent-failures=%d"
                     (:sent vopr 0) (:dropped vopr 0) (:retransmitted vopr 0)
                     (:delivered vopr 0) (:diagnostics-dropped-total vopr 0) (:silent-failures vopr 0)))
    (println (format "  • Winning Worker & Quorum     : %s | quorum=%s (valid? %s)"
                     (:winner-id escrow)
                     (pr-str (:quorum-signers escrow))
                     (:quorum-valid? escrow)))
    (println (format "  • Escrow ID                   : %s" (:escrow-id escrow)))
    (println (format "  • Economic Conservation       : start=%d ECH == end=%d ECH + burn=%d ECH (0.5%% take, conserved? %s)"
                     (:start-total-ech econ) (:end-total-ech econ) (:total-burned econ) (:conserved? econ)))
    (println "\n  [Act 5 — Cryptographic Verification & Live MUT-01 Tamper Test]")
    (println (format "  • BIP-005 Pointer Path        : %s/%s"
                     (:pointer-subnet ep-trace) (:pointer-path ep-trace)))
    (println (format "  • RFC 6962 Episode Merkle Root: %s" (:merkle-root ep-trace)))
    (println (format "  • Zero-Capability Replay      : %d/%d agents passed replay-graph (0 GPU / 0 API calls)"
                     (count (filter :ok? (vals replays)))
                     (count replays)))
    (println (format "  • MUT-01 TAMPER DETECTED      : %s (detected? %s)"
                     (:error mut01) (:tamper-detected? mut01)))
    (println "========================================================================")))

(defn -main
  "Executes the requested Bitecho Hive scenario (`--scenario hello`, `--scenario cluster-hello`, or `--scenario arena-bounty`)."
  [& args]
  (let [opts (-> (parse-cli-args args)
                 (update :model-dir kv/resolve-model-dir))
        t0 (System/nanoTime)]
    (cond
      (= :arena-bounty (:scenario opts))
      (do
        (println "========================================================================")
        (println "  Bitecho Hive (alpeware/hive) — Gate 0 Heterogeneous 10-Agent Arena")
        (println "  Scenario: 6x Shared-VRAM Gemma 4 E2B + Frontier Requester/Auditor + Rogue + Observer")
        (println "========================================================================")
        (let [res (arena/run-arena-bounty-scenario opts)
              elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
          (print-arena-bounty-summary res elapsed-ms)
          (shutdown-agents)
          (when-not (:ok? res)
            (System/exit 1))))

      (or (= :cluster-hello (:scenario opts))
          (some? (:machine-id opts))
          (some? (:machines opts))
          (some? (:peers opts)))
      (do
        (println "========================================================================")
        (println "  Bitecho Hive (alpeware/hive) — Phase 2 N x M Multi-Machine Swarm")
        (println "========================================================================")
        (let [res (if (and (:machine-id opts) (seq (:peers opts)))
                    (cluster/run-live-machine-cluster-node! opts)
                    (cluster/run-in-memory-cluster-scenario opts))
              elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
          (print-phase2-cluster-summary res elapsed-ms)
          (shutdown-agents)
          (when-not (:ok? res)
            (System/exit 1))))

      :else
      (do
        (println "========================================================================")
        (println "  Bitecho Hive (alpeware/hive) — Phase 1 Full-Stack In-Memory E2E")
        (println "  Scenario: Two Gemma 4 E2B BF16 Agents (1 VRAM Weight Load, 2 KV Caches)")
        (println "========================================================================")
        (let [res (hello/run-hello-scenario opts)
              elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
          (print-phase1-hello-summary res elapsed-ms)
          (shutdown-agents)
          (when-not (:ok? res)
            (System/exit 1)))))))
