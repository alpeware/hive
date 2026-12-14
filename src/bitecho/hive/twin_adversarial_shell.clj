(ns bitecho.hive.twin-adversarial-shell
  "Boundary I/O Shell (AGENTS.md Rules 2, 4, 5, 6) for Phase 2b:
   Anti-Bloat Adversarial Twin Review -> Revise -> Re-Review Fixed-Point Loop.

   All state transitions, generation fencing, severity-floor evaluation, diff-budget
   gating, and auditable log rendering live in pure Sans-IO `bitecho.hive.twin-adversarial-review`.
   Only effect execution (invoking `IIntelligencePort` reviewers, author revision
   callbacks, and writing audit artifacts + prompt traces) lives here."
  (:gen-class)
  (:require [bitecho.hive.cli :as cli]
            [bitecho.hive.env :as env]
            [bitecho.hive.twin-adversarial-review :as adv]
            [bitecho.hive.twin-runner :as twin-runner]
            [clojure.java.io :as io]
            [mealy.intelligence.port :as intel-port]))

(def cli-spec
  "Declarative CLI spec for `bitecho.hive.twin-adversarial-shell` (AGENTS.md Rule 6)."
  {:title "Bitecho Hive Phase 2b Adversarial Twin Review Loop"
   :usage "clojure -M -m bitecho.hive.twin-adversarial-shell [options]"
   :defaults {:spec-file nil
              :patch-file nil
              :base-repo-hash "unknown"
              :max-rounds 3
              :severity-floor :medium
              :security-model "gemini-4-neon-high"
              :parity-model "claude-opus-5-5-high"
              :out-dir nil
              :help? false}
   :flags [{:flag "--spec-file" :arg "<path>" :key :spec-file :kind :str
            :doc "Path to BIP / specification markdown file"}
           {:flag "--patch-file" :arg "<path>" :key :patch-file :kind :str
            :doc "Path to initial candidate .patch file"}
           {:flag "--base-repo-hash" :arg "<sha>" :key :base-repo-hash :kind :str
            :doc "Base repository commit SHA (default: unknown)"}
           {:flag "--max-rounds" :arg "<n>" :key :max-rounds :kind :long
            :doc "Fail-closed max review rounds (default: 3)"}
           {:flag "--severity-floor" :arg "<level>" :key :severity-floor :kind :enum
            :values (zipmap (map name (keys adv/severity-rank)) (keys adv/severity-rank))
            :doc "Blocking severity floor: critical|high|medium|low (default: medium)"}
           {:flag "--security-model" :arg "<model>" :key :security-model :kind :str
            :doc "Model selector for Reviewer A (default: gemini-4-neon-high)"}
           {:flag "--parity-model" :arg "<model>" :key :parity-model :kind :str
            :doc "Model selector for Reviewer B (default: claude-opus-5-5-high)"}
           {:flag "--out-dir" :arg "<path>" :key :out-dir :kind :str
            :doc "Directory to write audit markdown + EDN receipt"}
           {:flag "--help" :key :help? :kind :flag :value true
            :doc "Print this help message"}]})

(def cli-flag-inventory
  "Authoritative CLI flag inventory for `bitecho.hive.twin-adversarial-shell` (AGENTS.md Rule 6)."
  (cli/flag-inventory cli-spec))

(defn help-text
  "Returns CLI usage documentation listing every flag in `cli-flag-inventory`."
  []
  (cli/render-help cli-spec))

(defn parse-cli-args
  "Parses CLI arguments strictly against `cli-flag-inventory`. Unknown flags throw loudly."
  [args]
  (cli/parse-args cli-spec args))

(defn run-adversarial-review-loop!
  "Executes the Phase 2b adversarial review -> revise -> re-review loop using the
   pure Sans-IO `bitecho.hive.twin-adversarial-review/transition` reducer, passing
   delta-only diffs to Round 2+ re-reviewers and logging every built prompt + CID
   into `:prompt-trace`."
  [{:keys [spec-text initial-patch-text initial-patch-cid base-repo-hash proposal-cid
           reviewers max-rounds severity-floor max-revision-net-lines templates
           reviewer-ports revise-fn out-dir]
    :or {reviewers adv/default-reviewers
         max-rounds 3
         severity-floor :medium
         max-revision-net-lines 300
         templates adv/prompt-templates-v1}}]
  (let [eff-patch-cid (or initial-patch-cid (env/sha256-str (or initial-patch-text "")))
        eff-prop-cid (or proposal-cid (env/sha256-str (or spec-text "")))
        owned-ports? (nil? reviewer-ports)
        base-dir (or out-dir (str (System/getProperty "java.io.tmpdir") "/hive-adv-review"))
        sec-dir (str base-dir "/reviewer-security")
        par-dir (str base-dir "/reviewer-spec-parity")
        ports (or reviewer-ports
                  {:security-reviewer (twin-runner/make-streaming-agy-seat-port
                                       {:seat-id :security-reviewer
                                        :model-selector "gemini-4-neon-high"
                                        :working-dir sec-dir})
                   :spec-parity-reviewer (twin-runner/make-streaming-agy-seat-port
                                          {:seat-id :spec-parity-reviewer
                                           :model-selector "claude-opus-5-5-high"
                                           :working-dir par-dir})})
        st0 (adv/init-review-loop {:patch-cid eff-patch-cid
                                   :base-repo-hash base-repo-hash
                                   :proposal-cid eff-prop-cid
                                   :reviewers reviewers
                                   :max-rounds max-rounds
                                   :severity-floor severity-floor
                                   :max-revision-net-lines max-revision-net-lines
                                   :prompt-cids (adv/prompt-template-cids templates)})]
    (try
      (let [[final-state all-effects prompt-trace]
            (loop [st st0
                   cur-patch (or initial-patch-text "")
                   cur-delta nil
                   prior-blockers []
                   eff-log []
                   p-trace []]
              (cond
                (adv/terminal? st)
                [st eff-log p-trace]

                (= :reviewing (:phase st))
                (let [round-num (:round st)
                      gen-num (:generation st)
                      [st-after effs-after p-trace']
                      (reduce (fn [[s acc-effs acc-pt] rev-id]
                                (let [port (get ports rev-id)
                                      prompt (adv/build-reviewer-prompt rev-id {:spec-text spec-text
                                                                                :patch-text cur-patch
                                                                                :delta-patch-text cur-delta
                                                                                :round round-num
                                                                                :prior-findings prior-blockers
                                                                                :templates templates})
                                      p-cid (env/sha256-str prompt)
                                      resp (intel-port/generate! port {:prompt prompt})
                                      [s' effs] (adv/transition s {:type :submit-review
                                                                   :generation gen-num
                                                                   :reviewer-id rev-id
                                                                   :verdict-text (:text resp)})]
                                  [s'
                                   (into acc-effs effs)
                                   (conj acc-pt {:round round-num
                                                 :generation gen-num
                                                 :role rev-id
                                                 :prompt-cid p-cid
                                                 :prompt prompt
                                                 :response (:text resp)
                                                 :tool-calls (long (or (:tool-calls resp) 0))
                                                 :denied-actions (vec (or (:denied-actions resp) []))})]))
                              [st [] p-trace]
                              (:reviewers st))
                      req-rev (some #(when (= :request-revision (first %)) (second %)) effs-after)]
                  (recur st-after
                         cur-patch
                         cur-delta
                         (if req-rev (:blocking-findings req-rev) prior-blockers)
                         (into eff-log effs-after)
                         p-trace'))

                (= :revising (:phase st))
                (if-not revise-fn
                  (let [[st-abort effs] (adv/transition st {:type :abort
                                                            :generation (:generation st)
                                                            :reason :no-revise-fn-supplied})]
                    [st-abort (into eff-log effs) p-trace])
                  (let [rev-prompt (adv/build-revision-prompt {:round (:round st)
                                                               :blocking-findings prior-blockers
                                                               :templates templates})
                        rev-res (revise-fn {:round (:round st)
                                            :generation (:generation st)
                                            :blocking-findings prior-blockers
                                            :revision-prompt rev-prompt
                                            :patch-text cur-patch})
                        next-patch (or (:patch-text rev-res) cur-patch)
                        next-delta (or (:delta-patch-text rev-res) next-patch)
                        next-cid (or (:patch-cid rev-res) (env/sha256-str next-patch))
                        [st-after effs] (adv/transition st {:type :submit-revision
                                                            :generation (:generation st)
                                                            :patch-cid next-cid
                                                            :diff-stats (:diff-stats rev-res)
                                                            :ci-gates (:ci-gates rev-res)
                                                            :summary (:summary rev-res)})
                        p-trace' (conj p-trace {:round (:round st)
                                                :generation (:generation st)
                                                :role :author-revision
                                                :prompt-cid (env/sha256-str rev-prompt)
                                                :prompt rev-prompt
                                                :diff-stats (:diff-stats rev-res)})]
                    (if (= :revising (:phase st-after))
                      (let [[st-abort abort-effs] (adv/transition st-after {:type :abort
                                                                            :generation (:generation st-after)
                                                                            :reason :revision-rejected-fail-closed})]
                        [st-abort (-> eff-log (into effs) (into abort-effs)) p-trace'])
                      (recur st-after next-patch next-delta prior-blockers (into eff-log effs) p-trace'))))

                :else
                [st eff-log p-trace]))
            md (adv/render-audit-log-markdown final-state)
            rcid (adv/audit-receipt-cid final-state)
            result {:final-state final-state
                    :effects all-effects
                    :prompt-trace prompt-trace
                    :audit-markdown md
                    :audit-receipt-cid rcid}]
        (when out-dir
          (.mkdirs (io/file out-dir))
          (spit (io/file out-dir "adversarial-review-log.md") md)
          (spit (io/file out-dir "adversarial-review-receipt.edn")
                (pr-str {:audit-receipt-cid rcid
                         :advisory-only? true
                         :prompt-cids (:prompt-cids final-state)
                         :phase (:phase final-state)
                         :round (:round final-state)
                         :max-rounds (:max-rounds final-state)
                         :patch-cid (:patch-cid final-state)
                         :history (:history final-state)
                         :diagnostics (:diagnostics final-state)
                         :prompt-trace prompt-trace})))
        result)
      (finally
        (when owned-ports?
          (doseq [[_ p] ports]
            (try (intel-port/stop-session! p) (catch Exception _ nil))))))))

(defn -main
  "CLI entrypoint for running a single-pass adversarial review audit (for multi-round
   revision loops, invoke `run-adversarial-review-loop!` programmatically with `:revise-fn`)."
  [& args]
  (let [opts (parse-cli-args args)]
    (if (:help? opts)
      (println (help-text))
      (do
        (when-not (and (:spec-file opts) (:patch-file opts))
          (throw (ex-info "Both --spec-file and --patch-file are required" opts)))
        (let [base-dir (or (:out-dir opts) (str (System/getProperty "java.io.tmpdir") "/hive-adv-review"))
              cli-ports {:security-reviewer (twin-runner/make-streaming-agy-seat-port
                                             {:seat-id :security-reviewer
                                              :model-selector (:security-model opts)
                                              :working-dir (str base-dir "/reviewer-security")})
                         :spec-parity-reviewer (twin-runner/make-streaming-agy-seat-port
                                                {:seat-id :spec-parity-reviewer
                                                 :model-selector (:parity-model opts)
                                                 :working-dir (str base-dir "/reviewer-spec-parity")})}]
          (try
            (let [res (run-adversarial-review-loop!
                       {:spec-text (slurp (:spec-file opts))
                        :initial-patch-text (slurp (:patch-file opts))
                        :base-repo-hash (:base-repo-hash opts)
                        :max-rounds (:max-rounds opts)
                        :severity-floor (:severity-floor opts)
                        :reviewer-ports cli-ports
                        :out-dir (:out-dir opts)})]
              (println (pr-str {:phase (:phase (:final-state res))
                                :round (:round (:final-state res))
                                :audit-receipt-cid (:audit-receipt-cid res)})))
            (finally
              (doseq [[_ p] cli-ports]
                (try (intel-port/stop-session! p) (catch Exception _ nil)))))))))
  (shutdown-agents))
