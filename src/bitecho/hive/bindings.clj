(ns bitecho.hive.bindings
  "HIVE-BIP-001 H2: Concrete Bindings for `:net/bitecho` (live ctl bridge),
   `:compute/einsum` (`clj-einsum` Gemma 4 E2B `IIntelligencePort`), and
   `:compute/agy` (headless streaming `agy` `IIntelligencePort`).

   All concrete Bitecho and clj-einsum glue lives here in Hive so Mealy remains
   a 0-dependency pure harness."
  (:require [bitecho.hive.caretaker :as caretaker]
            [bitecho.light-node.cli :as cli]
            [clojure.data.json :as json]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [mealy.intelligence.adapters.agy :as agy]
            [mealy.intelligence.port :as intel-port]
            [mealy.runtime.jvm.process :as agy-proc]))

(defn resolve-node-bin
  "Resolves Node.js binary path from explicit override, `BITECHO_NODE_BIN` env,
   or `node` on PATH."
  ([] (resolve-node-bin nil))
  ([override]
   (or (when (and override (not (str/blank? (str override)))) (str override))
       (when-let [env-v (System/getenv "BITECHO_NODE_BIN")]
         (when-not (str/blank? env-v) env-v))
       "node")))

(defn resolve-light-node-js
  "Resolves `bitecho-light-node.cjs` path from explicit override, `BITECHO_LIGHT_NODE_JS`
   env, or relative `../bitecho/dist/bitecho-light-node.cjs`."
  ([] (resolve-light-node-js nil))
  ([override]
   (or (when (and override (not (str/blank? (str override)))) (str override))
       (when-let [env-v (System/getenv "BITECHO_LIGHT_NODE_JS")]
         (when-not (str/blank? env-v) env-v))
       "../bitecho/dist/bitecho-light-node.cjs")))

(defn resolve-einsum-model
  "Resolves default `clj-einsum` model directory from explicit override,
   `CLJ_EINSUM_MODEL_DIR` env, or relative `../clj-einsum/.models/gemma-4-E2B-it`."
  ([] (resolve-einsum-model nil))
  ([override]
   (or (when (and override (not (str/blank? (str override)))) (str override))
       (when-let [env-v (System/getenv "CLJ_EINSUM_MODEL_DIR")]
         (when-not (str/blank? env-v) env-v))
       "../clj-einsum/.models/gemma-4-E2B-it")))

(def ^:const DEFAULT-MIN-BALANCE
  "Default minimum ECH balance floor guard for outbound Bitecho commands."
  2000)

;; =============================================================================
;; 1. Live :net/bitecho CLI Bridge
;; =============================================================================

(defn default-exec-fn
  "Executes a command vector via `clojure.java.shell/sh`."
  [cmd-vec]
  (apply sh/sh (map str cmd-vec)))

(defn run-bitecho-ctl!
  "Invokes `bitecho-light-node.cjs ctl --state-dir <dir> ...` and parses JSON output.
   Never fails silently: non-zero exit returns `{:ok false :exit <n> :error <str>}`."
  [{:keys [node-bin light-node-js state-dir exec-fn]} & args]
  (let [cmd (into [(resolve-node-bin node-bin)
                   (resolve-light-node-js light-node-js)
                   "ctl" "--state-dir" (str state-dir)]
                  (map str args))
        {:keys [exit out err]} ((or exec-fn default-exec-fn) cmd)]
    (if (zero? (long (or exit -1)))
      (let [trimmed (str/trim (or out ""))]
        (if (str/blank? trimmed)
          {:ok true}
          (try
            (json/read-str trimmed :key-fn keyword)
            (catch Exception _ {:ok true :raw trimmed}))))
      {:ok false
       :exit exit
       :error (let [e (str/trim (or err ""))]
                (if (str/blank? e) (str/trim (or out "ctl-failed")) e))})))

(def ^:private hive-verb-aliases
  "Hive-specific short verb aliases mapped to canonical `bitecho.light-node.cli` verbs."
  {"subscribe" "subscribe-subnets"})

(defn- key->cli-flag
  [k]
  (str "--" (str/replace (name k) "_" "-")))

(defn- append-map-flags
  [base-args m exclude-keys]
  (reduce
   (fn [acc [k v]]
     (let [ks (name k)]
       (if (or (contains? exclude-keys ks) (nil? v) (false? v))
         acc
         (let [flag (key->cli-flag ks)]
           (cond
             (true? v) (conj acc flag)
             (or (sequential? v) (set? v)) (conj acc flag (str/join "," (map str v)))
             :else (conj acc flag (str v)))))))
   base-args
   (sort-by (comp name key) m)))

(defn cmd-map->ctl-args
  "Pure H1 translator deriving supported verbs directly from
   `bitecho.light-node.cli/supported-cli-verbs-set` (zero duplicated verb whitelist).
   Returns `{:ok true :args [...]}` or `{:ok false :error \"unsupported-bitecho-verb:<v>\"}`."
  [cmd-map]
  (let [raw-verb (get cmd-map "cmd")
        verb (get hive-verb-aliases raw-verb raw-verb)]
    (if-not (contains? cli/supported-cli-verbs-set verb)
      {:ok false :error (str "unsupported-bitecho-verb:" raw-verb)}
      {:ok true
       :args
       (case raw-verb
         "subscribe"
         (append-map-flags
          ["subscribe-subnets" "--subnets" (str (get cmd-map "subnet_id" "hive/poc"))]
          cmd-map
          #{"cmd" "subnet_id" "subnets"})

         "broadcast"
         (append-map-flags
          ["broadcast"
           "--subnet-id" (str (get cmd-map "subnet_id" "hive/poc"))
           "--message" (str (get cmd-map "message" ""))
           "--min-balance" (str (or (get cmd-map "min_balance") DEFAULT-MIN-BALANCE))]
          cmd-map
          #{"cmd" "subnet_id" "message" "min_balance"})

         "send"
         (let [sid (get cmd-map "session_id")
               base (cond-> ["send"
                             "--peer" (str (get cmd-map "peer" ""))
                             "--message" (str (get cmd-map "message" ""))
                             "--min-balance" (str (or (get cmd-map "min_balance") DEFAULT-MIN-BALANCE))]
                      (and sid (not (str/blank? (str sid))))
                      (into ["--session-id" (str sid)]))]
           (append-map-flags base cmd-map #{"cmd" "peer" "message" "min_balance" "session_id"}))

         "inbox"
         (let [base (if (false? (get cmd-map "peek")) ["inbox"] ["inbox" "--peek"])]
           (append-map-flags base cmd-map #{"cmd" "peek"}))

         (append-map-flags [verb] cmd-map #{"cmd"}))})))

(defn make-bitecho-ctl-handler
  "Constructs a live `:net/bitecho` `:handler-fn` translating canonical command maps
   into `bitecho-light-node.cjs ctl` invocations with `--min-balance` enforcement.
   Derives its complete supported verb set from `bitecho.light-node.cli/supported-cli-verbs-set`."
  [cfg]
  (fn [cmd-map]
    (let [{:keys [ok args error]} (cmd-map->ctl-args cmd-map)]
      (if ok
        (apply run-bitecho-ctl! cfg args)
        {:ok false :error error}))))

(defn make-attenuated-bitecho-ctl-handler
  "Unification IV Wave 4 §B #7: Constructs an attenuated caretaker-wrapped `:net/bitecho`
   broker handle (`{:handler fn :stop! fn :status fn}`) for Mealy daemons with explicit
   verb/subnet allowlists, call budgets, zero ambient node keys, and irreversible `(stop!)`."
  [cfg caretaker-opts]
  (caretaker/wrap-handler-with-caretaker
   (make-bitecho-ctl-handler cfg)
   caretaker-opts))

;; =============================================================================
;; 2. clj-einsum Gemma 4 E2B IIntelligencePort Binding (M2 Contract)
;; =============================================================================

(defn make-einsum-port
  "Creates an `IIntelligencePort` binding to `clj-einsum` Gemma 4 E2B-it / E4B-it.
   Defaults to persistent `init-agent-vram-session` (multi-turn DeviceArena reuse across
   `:uop-intel` and `:uop-rocm`), `:int4` precision, `:thinking false`.
   Adapts `clj-einsum`'s `generate-new-tokens-and-text` (or 2-arity `generate-new-text-string`)
   to Mealy M2's canonical 1-arity `generate! [this req] -> {:text ... :model-ms ...}`.
   Accepts injectable `:init-fn`, `:gen-fn`, `:close-fn` for hermetic testing."
  [opts]
  (let [session-atom (atom nil)
        diag-atom (atom {:arena-reinits 0})
        model (resolve-einsum-model (:model opts))
        backend (keyword (or (:einsum-backend opts) (:backend opts) :uop-intel))
        precision (keyword (or (:precision opts) :int4))
        max-new-tokens (long (or (:max-new-tokens opts) 96))
        max-seq-len (long (or (:max-seq-len opts) 2048))
        temperature (double (or (:temperature opts) 0.4))
        top-k (long (or (:top-k opts) 20))
        rep-pen (double (or (:repetition-penalty opts) 1.15))
        auto-reinit? (if (contains? opts :auto-reinit-on-closed-arena?)
                       (boolean (:auto-reinit-on-closed-arena? opts))
                       true)
        init-session! (fn []
                        (let [init-fn (or (:init-fn opts)
                                          (try (requiring-resolve 'einsum.models.gemma4.runtime/init-agent-vram-session)
                                               (catch Exception _ nil))
                                          (requiring-resolve 'einsum.models.gemma4.runtime/init-inference-session))]
                          (init-fn {:model model
                                    :backend backend
                                    :precision precision
                                    :method :kv-cache
                                    :max-seq-len max-seq-len
                                    :max-new-tokens max-new-tokens
                                    :temperature temperature
                                    :top-k top-k
                                    :repetition-penalty rep-pen
                                    :thinking false
                                    :quiet true
                                    :profile false})))
        close-sess! (fn [sess]
                      (when sess
                        (when-let [close-fn (or (:close-fn opts)
                                                (try (requiring-resolve 'einsum.models.gemma4.runtime/close-agent-session!)
                                                     (catch Exception _ nil)))]
                          (try (close-fn sess) (catch Exception _ nil)))))
        run-gen! (fn [sess prompt]
                   (let [gen-fn (or (:gen-fn opts)
                                    (try (requiring-resolve 'einsum.models.gemma4.runtime/generate-new-tokens-and-text)
                                         (catch Exception _ nil))
                                    (requiring-resolve 'einsum.models.gemma4.runtime/generate-new-text-string))]
                     (gen-fn sess prompt)))
        closed-arena-ex? (fn [^Throwable e]
                           (let [m (or (.getMessage e) "")]
                             (or (str/includes? m "closed DeviceArena")
                                 (str/includes? m "DeviceArena"))))
        format-out (fn [raw ms reinits]
                     (let [m (if (map? raw) raw {:text (str (or raw ""))})
                           pt (:prompt-tokens m)
                           nt (:new-tokens m)
                           real-split? (and (number? pt) (number? nt))]
                       (cond-> {:text (str (or (:text m) ""))
                                :model (str "clj-einsum/" (name backend) "/" (name precision))
                                :model-ms ms
                                :arena-reinits reinits}
                         real-split? (assoc :prompt-tokens (long pt)
                                            :new-tokens (long nt)
                                            :token-accounting :real)
                         (number? (:decode-tok-s m)) (assoc :decode-tok-s (double (:decode-tok-s m)))
                         (pos? reinits) (assoc :diagnostics [{:effect :diagnose
                                                              :reason :einsum-arena-reinitialized
                                                              :count reinits}]))))]
    (reify intel-port/IIntelligencePort
      (start-session! [this _start-opts]
        (when-not @session-atom
          (reset! session-atom (init-session!)))
        this)

      (generate! [_ req]
        (let [sess @session-atom
              _ (when-not sess
                  (throw (ex-info "Einsum intelligence port not started (call start-session! first)"
                                  {:model model :backend backend})))
              t0 (System/nanoTime)
              raw (try
                    (run-gen! sess (:prompt req))
                    (catch Exception e
                      (if (and auto-reinit? (closed-arena-ex? e))
                        (do
                          (close-sess! sess)
                          (let [fresh (init-session!)]
                            (reset! session-atom fresh)
                            (swap! diag-atom update :arena-reinits inc)
                            (run-gen! fresh (:prompt req))))
                        (throw e))))
              ms (/ (- (System/nanoTime) t0) 1e6)]
          (format-out raw ms (:arena-reinits @diag-atom))))

      (stop-session! [_]
        (when-let [sess @session-atom]
          (reset! session-atom nil)
          (close-sess! sess))
        nil))))

;; =============================================================================
;; 3. Headless Agy IIntelligencePort Binding (M2 Contract)
;; =============================================================================

(defn make-agy-port
  "Creates an `IIntelligencePort` binding to headless streaming `agy` via
   `mealy.intelligence.adapters.agy` and `mealy.runtime.jvm.process/send-agy-turn!`.
   MEALY-BIP-002 M2: Propagates `:seat-id`, `:session-key`, `:turn-index`, and `:denied-actions`."
  [opts]
  (let [model (str (or (:model opts) "claude-sonnet-5-5-medium"))
        working-dir (str (or (:working-dir opts) "."))
        seat-id (:seat-id opts)
        session-key (:session-key opts)
        timeout-ms (long (or (:timeout-ms opts) agy/default-timeout-ms))
        send-fn (or (:send-fn opts) agy-proc/send-agy-turn!)
        stop-fn (or (:stop-fn opts) agy-proc/stop-agy-session!)
        restart-required-atom (atom false)]
    (reify intel-port/IIntelligencePort
      (start-session! [this _start-opts] this)

      (generate! [_ req]
        (let [t0 (System/nanoTime)
              force-full? @restart-required-atom
              agy-req (agy/build-request (:prompt req)
                                         (cond-> {:model (or (:model req) model)
                                                  :working-dir working-dir
                                                  :timeout-ms timeout-ms}
                                           (some? (or (:seat-id req) seat-id))
                                           (assoc :seat-id (or (:seat-id req) seat-id))
                                           (some? (or (:session-key req) session-key))
                                           (assoc :session-key (or (:session-key req) session-key))
                                           (and (not force-full?) (some? (:turn-index req)))
                                           (assoc :turn-index (:turn-index req))
                                           (and (not force-full?) (some? (:initialized? req)))
                                           (assoc :initialized? (:initialized? req))
                                           (and (not force-full?) (some? (:delta-prompt req)))
                                           (assoc :delta-prompt (:delta-prompt req))))
              raw (try
                    (send-fn agy-req)
                    (catch Exception e
                      (reset! restart-required-atom true)
                      (throw e)))
              parsed (agy/parse-response {:status 200 :body raw})
              ms (/ (- (System/nanoTime) t0) 1e6)]
          (if (:error parsed)
            (do
              (reset! restart-required-atom true)
              {:error true :reason (:reason parsed) :model-ms ms})
            (do
              (reset! restart-required-atom false)
              (let [in-toks (:input-tokens parsed)
                    out-toks (:output-tokens parsed)
                    real-split? (and (number? in-toks) (number? out-toks))
                    denied (vec (or (:denied-actions parsed) []))]
                (cond-> {:text (str (or (:response parsed) ""))
                         :model (or (:model req) model)
                         :prompt-tokens (when real-split? (long in-toks))
                         :new-tokens (when real-split? (long out-toks))
                         :token-accounting (if real-split? :real :unavailable)
                         :tool-calls (long (or (:tool-calls parsed) 0))
                         :denied-actions denied
                         :has-denied-actions? (boolean (seq denied))
                         :model-ms ms}
                  (number? (:tokens parsed))
                  (assoc :cumulative-tokens (long (:tokens parsed)))
                  (number? (:thinking-tokens parsed))
                  (assoc :thinking-tokens (long (:thinking-tokens parsed)))
                  (number? (:cache-read-tokens parsed))
                  (assoc :cache-read-tokens (long (:cache-read-tokens parsed)))
                  (number? (:num-turns parsed))
                  (assoc :num-turns (long (:num-turns parsed)))
                  (number? (:duration-ms parsed))
                  (assoc :duration-ms (long (:duration-ms parsed)))
                  (sequential? (:trace-events parsed))
                  (assoc :trace-events (vec (:trace-events parsed)))))))))

      (stop-session! [_]
        (reset! restart-required-atom true)
        (try (stop-fn (cond-> {:working-dir working-dir :model model}
                        (some? seat-id) (assoc :seat-id seat-id)
                        (some? session-key) (assoc :session-key session-key)))
             (catch Exception _ nil))
        nil))))
