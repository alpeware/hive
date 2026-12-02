(ns bitecho.hive.twin-adversarial-shell
  "Boundary I/O Shell (AGENTS.md Rules 2, 4, 5, 6) for Phase 2b:
   Adversarial Twin Review -> Revise -> Re-Review Fixed-Point Loop.

   All state transitions, generation fencing, severity-floor evaluation, and
   auditable log rendering live in pure Sans-IO `bitecho.hive.twin-adversarial-review`.
   Only effect execution (invoking `IIntelligencePort` reviewers, author revision
   callbacks, and writing audit artifacts) lives here."
  (:gen-class)
  (:require [bitecho.hive.env :as env]
            [bitecho.hive.twin-adversarial-review :as adv]
            [bitecho.hive.twin-runner :as twin-runner]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [mealy.intelligence.port :as intel-port]))

(def cli-flag-inventory
  "Authoritative CLI flag inventory for `bitecho.hive.twin-adversarial-shell` (AGENTS.md Rule 6)."
  ["--spec-file"
   "--patch-file"
   "--base-repo-hash"
   "--max-rounds"
   "--severity-floor"
   "--security-model"
   "--parity-model"
   "--out-dir"
   "--help"])

(defn help-text
  "Returns CLI usage documentation listing every flag in `cli-flag-inventory`."
  []
  (str "Bitecho Hive Phase 2b Adversarial Twin Review Loop\n"
       "Usage: clojure -M -m bitecho.hive.twin-adversarial-shell [options]\n\n"
       "Options:\n"
       "  --spec-file <path>           Path to BIP / specification markdown file\n"
       "  --patch-file <path>          Path to initial candidate .patch file\n"
       "  --base-repo-hash <sha>       Base repository commit SHA (default: unknown)\n"
       "  --max-rounds <n>             Fail-closed max review rounds (default: 3)\n"
       "  --severity-floor <level>     Blocking severity floor: critical|high|medium|low (default: medium)\n"
       "  --security-model <model>     Model selector for Reviewer A (default: gemini-4-neon-high)\n"
       "  --parity-model <model>       Model selector for Reviewer B (default: claude-opus-5-5-high)\n"
       "  --out-dir <path>             Directory to write audit markdown + EDN receipt\n"
       "  --help                       Print this help message\n"))

(defn parse-cli-args
  "Parses CLI arguments strictly against `cli-flag-inventory`. Unknown flags throw loudly."
  [args]
  (loop [opts {:spec-file nil
               :patch-file nil
               :base-repo-hash "unknown"
               :max-rounds 3
               :severity-floor :medium
               :security-model "gemini-4-neon-high"
               :parity-model "claude-opus-5-5-high"
               :out-dir nil
               :help? false}
         rem args]
    (if (empty? rem)
      opts
      (let [[k v & more] rem]
        (case k
          "--spec-file" (recur (assoc opts :spec-file (str v)) more)
          "--patch-file" (recur (assoc opts :patch-file (str v)) more)
          "--base-repo-hash" (recur (assoc opts :base-repo-hash (str v)) more)
          "--max-rounds" (recur (assoc opts :max-rounds (Long/parseLong (str v))) more)
          "--severity-floor" (let [kw (keyword (str/lower-case (str v)))]
                               (when-not (contains? adv/severity-rank kw)
                                 (throw (ex-info (str "Invalid --severity-floor: " v) {:value v})))
                               (recur (assoc opts :severity-floor kw) more))
          "--security-model" (recur (assoc opts :security-model (str v)) more)
          "--parity-model" (recur (assoc opts :parity-model (str v)) more)
          "--out-dir" (recur (assoc opts :out-dir (str v)) more)
          "--help" (recur (assoc opts :help? true) (rest rem))
          (throw (ex-info (str "Unknown flag: " k) {:flag k :inventory cli-flag-inventory})))))))

(defn run-adversarial-review-loop!
  "Executes the Phase 2b adversarial review -> revise -> re-review loop using the
   pure Sans-IO `bitecho.hive.twin-adversarial-review/transition` reducer.

   Options:
   - `:spec-text` (required): specification text fed to dedicated reviewer prompts
   - `:initial-patch-text` (required): candidate diff text
   - `:initial-patch-cid`: SHA-256 of initial patch (computed if omitted)
   - `:base-repo-hash`, `:proposal-cid`, `:max-rounds` (default 3), `:severity-floor` (default `:medium`)
   - `:reviewer-ports`: map `{reviewer-id IIntelligencePort}` (defaults to distinct frontier `agy` models)
   - `:revise-fn`: `(fn [{:keys [round generation blocking-findings all-findings patch-text]}]) -> {:patch-text ... :patch-cid ... :ci-gates {:format-ok? bool :lint-ok? bool :tests-ok? bool}}`
   - `:out-dir`: optional directory to persist `adversarial-review-log.md` and `adversarial-review-receipt.edn`"
  [{:keys [spec-text initial-patch-text initial-patch-cid base-repo-hash proposal-cid
           reviewers max-rounds severity-floor reviewer-ports revise-fn out-dir]
    :or {reviewers adv/default-reviewers
         max-rounds 3
         severity-floor :medium}}]
  (let [eff-patch-cid (or initial-patch-cid (env/sha256-str (or initial-patch-text "")))
        eff-prop-cid (or proposal-cid (env/sha256-str (or spec-text "")))
        ports (or reviewer-ports
                  {:security-reviewer (twin-runner/make-bwrap-agy-seat-port {:model-selector "gemini-4-neon-high"})
                   :spec-parity-reviewer (twin-runner/make-bwrap-agy-seat-port {:model-selector "claude-opus-5-5-high"})})
        st0 (adv/init-review-loop {:patch-cid eff-patch-cid
                                   :base-repo-hash base-repo-hash
                                   :proposal-cid eff-prop-cid
                                   :reviewers reviewers
                                   :max-rounds max-rounds
                                   :severity-floor severity-floor})
        [final-state all-effects]
        (loop [st st0
               cur-patch (or initial-patch-text "")
               prior-blockers []
               eff-log []]
          (cond
            (adv/terminal? st)
            [st eff-log]

            (= :reviewing (:phase st))
            (let [round-num (:round st)
                  gen-num (:generation st)
                  [st-after effs-after]
                  (reduce (fn [[s acc-effs] rev-id]
                            (let [port (get ports rev-id)
                                  prompt (adv/build-reviewer-prompt rev-id {:spec-text spec-text
                                                                            :patch-text cur-patch
                                                                            :round round-num
                                                                            :prior-findings prior-blockers})
                                  resp (intel-port/generate! port {:prompt prompt})
                                  [s' effs] (adv/transition s {:type :submit-review
                                                               :generation gen-num
                                                               :reviewer-id rev-id
                                                               :verdict-text (:text resp)})]
                              [s' (into acc-effs effs)]))
                          [st []]
                          (:reviewers st))
                  req-rev (some #(when (= :request-revision (first %)) (second %)) effs-after)]
              (recur st-after
                     cur-patch
                     (if req-rev (:blocking-findings req-rev) prior-blockers)
                     (into eff-log effs-after)))

            (= :revising (:phase st))
            (if-not revise-fn
              (let [[st-abort effs] (adv/transition st {:type :abort
                                                        :generation (:generation st)
                                                        :reason :no-revise-fn-supplied})]
                [st-abort (into eff-log effs)])
              (let [rev-res (revise-fn {:round (:round st)
                                        :generation (:generation st)
                                        :blocking-findings prior-blockers
                                        :patch-text cur-patch})
                    next-patch (or (:patch-text rev-res) cur-patch)
                    next-cid (or (:patch-cid rev-res) (env/sha256-str next-patch))
                    [st-after effs] (adv/transition st {:type :submit-revision
                                                        :generation (:generation st)
                                                        :patch-cid next-cid
                                                        :ci-gates (:ci-gates rev-res)
                                                        :summary (:summary rev-res)})]
                (if (= :revising (:phase st-after))
                  ;; CI gates failed: abort cleanly rather than spinning infinitely in shell
                  (let [[st-abort abort-effs] (adv/transition st-after {:type :abort
                                                                        :generation (:generation st-after)
                                                                        :reason :revision-ci-gate-failed})]
                    [st-abort (-> eff-log (into effs) (into abort-effs))])
                  (recur st-after next-patch prior-blockers (into eff-log effs)))))

            :else
            [st eff-log]))
        md (adv/render-audit-log-markdown final-state)
        rcid (adv/audit-receipt-cid final-state)
        result {:final-state final-state
                :effects all-effects
                :audit-markdown md
                :audit-receipt-cid rcid}]
    (when out-dir
      (.mkdirs (io/file out-dir))
      (spit (io/file out-dir "adversarial-review-log.md") md)
      (spit (io/file out-dir "adversarial-review-receipt.edn")
            (pr-str {:audit-receipt-cid rcid
                     :advisory-only? true
                     :phase (:phase final-state)
                     :round (:round final-state)
                     :max-rounds (:max-rounds final-state)
                     :patch-cid (:patch-cid final-state)
                     :history (:history final-state)
                     :diagnostics (:diagnostics final-state)})))
    result))

(defn -main
  "CLI entrypoint for running a single-pass or multi-round adversarial review audit."
  [& args]
  (let [opts (parse-cli-args args)]
    (if (:help? opts)
      (println (help-text))
      (do
        (when-not (and (:spec-file opts) (:patch-file opts))
          (throw (ex-info "Both --spec-file and --patch-file are required" opts)))
        (let [res (run-adversarial-review-loop!
                   {:spec-text (slurp (:spec-file opts))
                    :initial-patch-text (slurp (:patch-file opts))
                    :base-repo-hash (:base-repo-hash opts)
                    :max-rounds (:max-rounds opts)
                    :severity-floor (:severity-floor opts)
                    :reviewer-ports {:security-reviewer (twin-runner/make-bwrap-agy-seat-port {:model-selector (:security-model opts)})
                                     :spec-parity-reviewer (twin-runner/make-bwrap-agy-seat-port {:model-selector (:parity-model opts)})}
                    :out-dir (:out-dir opts)})]
          (println (pr-str {:phase (:phase (:final-state res))
                            :round (:round (:final-state res))
                            :audit-receipt-cid (:audit-receipt-cid res)}))))))
  (shutdown-agents))
