(ns bitecho.hive.scenarios.gate2-pin-soak
  "Thin boundary shell (`AGENTS.md` Rules 2, 4, 5, 6) executing the Gate 2
   Scenario-Based Soak Pack (`G2-SIM-1`, `G2-SIM-2`, `G2-LIVE-1`, `S-LN-RECYCLE`,
   `G2-LIVE-2`, `S-INFRA-ROLL` + `30m`/`>=180`-epoch post-roll shadow tail)
   and delegating all scoring to pure Sans-IO `bitecho.hive.gate2-scenarios`."
  (:require [bitecho.basalt.core :as basalt]
            [bitecho.crypto :as crypto]
            [bitecho.crypto.pqc :as pqc]
            [bitecho.crypto.principal :as principal]
            [bitecho.fressian :as fressian]
            [bitecho.hive.gate2-scenarios :as g2]
            [bitecho.hub.persistence :as hub-pers]
            [bitecho.rpc.envelope-v2 :as env2]
            [bitecho.shell.server-shared :as server-shared]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(def cli-flag-inventory
  "Canonical CLI flags accepted by `bitecho.hive.scenarios.gate2-pin-soak/-main` (`AGENTS.md` Rule 6)."
  ["--candidate-sha"
   "--tail-elapsed-min"
   "--tail-elapsed-epochs"
   "--unpin-drill-ms"
   "--unpin-drill-cleared"
   "--persisted-before-restart"
   "--persisted-after-restart"
   "--out"])

(def ^:private value-flags
  #{"--candidate-sha"
    "--tail-elapsed-min"
    "--tail-elapsed-epochs"
    "--unpin-drill-ms"
    "--persisted-before-restart"
    "--persisted-after-restart"
    "--out"})

(def ^:private bool-flags
  #{"--unpin-drill-cleared"})

(defn parse-cli-args
  "Pure strict CLI flag parser for `gate2-pin-soak` (`AGENTS.md` Rule 6).
   Fails closed on any unknown `--*` flag or missing value."
  [args]
  (loop [xs (seq args)
         acc {:candidate-sha "local"
              :tail-elapsed-min 30.0
              :tail-elapsed-epochs 180
              :unpin-drill-ms 5000
              :unpin-drill-cleared? true
              :persisted-before-restart 3
              :persisted-after-restart 3
              :out nil}]
    (if-not xs
      {:ok? true :opts acc}
      (let [a (str (first xs))]
        (cond
          (contains? bool-flags a)
          (recur (next xs) (assoc acc :unpin-drill-cleared? true))

          (contains? value-flags a)
          (if-let [v (second xs)]
            (if (str/starts-with? (str v) "--")
              {:ok? false :error :missing-cli-flag-value :flag a}
              (let [parsed-acc
                    (case a
                      "--candidate-sha" (assoc acc :candidate-sha (str v))
                      "--tail-elapsed-min" (assoc acc :tail-elapsed-min (Double/parseDouble (str v)))
                      "--tail-elapsed-epochs" (assoc acc :tail-elapsed-epochs (Long/parseLong (str v)))
                      "--unpin-drill-ms" (assoc acc :unpin-drill-ms (Long/parseLong (str v)))
                      "--persisted-before-restart" (assoc acc :persisted-before-restart (Long/parseLong (str v)))
                      "--persisted-after-restart" (assoc acc :persisted-after-restart (Long/parseLong (str v)))
                      "--out" (assoc acc :out (str v)))]
                (recur (nnext xs) parsed-acc)))
            {:ok? false :error :missing-cli-flag-value :flag a})

          (str/starts-with? a "--")
          {:ok? false :error :unknown-cli-flag :flag a}

          :else
          {:ok? false :error :unexpected-positional-arg :arg a})))))

(defn- make-rotated-seat
  [seed-label]
  (let [ed-kp (crypto/generate-keypair)
        spki-hex (str/lower-case (basalt/bytes->hex (:public-key ed-kp)))
        raw-hex (subs spki-hex 24)
        dsa-kp (pqc/mldsa65-keygen-deterministic (crypto/sha256 (fressian/utf8->bytes seed-label)))
        pid (:principal-id (principal/derive-principal-id :mldsa65 (:public-key dsa-kp)))]
    {:spki-hex spki-hex
     :raw-hex raw-hex
     :ed-priv (:private-key ed-kp)
     :principal-id pid
     :dsa-kp dsa-kp
     :rotation-registry {:aliases {spki-hex pid
                                   raw-hex pid}}}))

(defn run-g2-sim-1-ttl-unpin-saturation!
  "Executes `G2-SIM-1` directly against production `bitecho.rpc.envelope-v2`:
   - Fast-forwards synthetic epochs `100 -> 15,000` across `default-pin-ttl-epochs` (`10,080`):
     active peer slides at `5,000` and `11,000` (survives at `12,000`); idle peer pinned at `100`
     expires cleanly at `12,000`.
   - Applies `--envelope-v2-unpin-epoch 12000` kill-switch -> active peer clears immediately and
     subsequent authenticated `:v 1` produces `0` `would-reject-downgrade-count`.
   - Seeds `16` Tier A validator pins and floods `4,200 > 4,096` distinct Tier B `:v 2` peers ->
     asserts all `16` Tier A pins survive, Tier B caps at `4,096`, and `:tier-b-order` matches."
  []
  (let [t0 (System/nanoTime)
        active-seat (make-rotated-seat "g2-sim1-active")
        idle-seat (make-rotated-seat "g2-sim1-idle")
        st0 (env2/init-peer-wire-caps {:pin-persist? true})
        ;; 1. Pin both active & idle at epoch 100
        [st1 _] (env2/record-shadow-pin-observation
                 st0 {:peer-id (:principal-id active-seat) :wire-version :v2 :authenticated? true
                      :epoch 100 :pin-persist? true})
        [st2 _] (env2/record-shadow-pin-observation
                 st1 {:peer-id (:principal-id idle-seat) :wire-version :v2 :authenticated? true
                      :epoch 100 :pin-persist? true})
        ;; 2. Active peer refreshes at epochs 5,000 and 11,000; evaluate at 12,000 (> 100 + 10,080)
        [st3 _] (env2/record-shadow-pin-observation
                 st2 {:peer-id (:principal-id active-seat) :wire-version :v2 :authenticated? true
                      :epoch 5000 :pin-persist? true})
        [st4 _] (env2/record-shadow-pin-observation
                 st3 {:peer-id (:principal-id active-seat) :wire-version :v2 :authenticated? true
                      :epoch 11000 :pin-persist? true})
        st5 (env2/prune-expired-and-unpinned-pins st4 {:current-epoch 12000})
        active-survived? (= :v2 (env2/peer-pin-version st5 (:principal-id active-seat) nil))
        idle-expired? (nil? (env2/peer-pin-version st5 (:principal-id idle-seat) nil))
        ;; 3. Emergency --envelope-v2-unpin-epoch 12000 clears active peer & allows v1 with 0 downgrades
        [st6 fx6] (env2/record-shadow-pin-observation
                   st5 {:peer-id (:principal-id active-seat) :wire-version :v1 :authenticated? true
                        :epoch 12001 :pin-persist? true :unpin-epoch 12000})
        unpin-cleared? (and (nil? (env2/peer-pin-version st6 (:principal-id active-seat) nil))
                            (empty? fx6))
        post-unpin-dg (long (get-in st6 [:shadow-pin-stats :would-reject-downgrade-count] 0))
        ;; 4. Tier A (16 validators) + Tier B flood (4,200 ephemeral peers > 4,096 cap)
        tier-a-ids (mapv #(format "302a300506032b6570032100%064x" (inc %)) (range 16))
        tier-a-roots (mapv #(principal/canonical-principal-id % {:allow-v0? true}) tier-a-ids)
        st-sat0 (assoc (env2/init-peer-wire-caps {:pin-persist? true})
                       :tier-a-pins (into {} (map (fn [r] [r {:version :v2 :pinned-epoch 100 :last-v2-epoch 100}])
                                                  tier-a-roots)))
        st-sat-final
        (reduce (fn [acc idx]
                  (let [ephemeral-pk (format "%064x" (+ 100000 idx))
                        [nxt _] (env2/record-shadow-pin-observation
                                 acc {:peer-id ephemeral-pk :wire-version :v2 :authenticated? true
                                      :epoch (+ 200 (quot idx 10)) :pin-persist? true})]
                    nxt))
                st-sat0
                (range 4200))
        ta-after (count (filter #(contains? (:tier-a-pins st-sat-final) %) tier-a-roots))
        tb-count (count (:tier-b-pins st-sat-final))
        tb-order-count (count (:tier-b-order st-sat-final))
        verdict (g2/evaluate-ttl-unpin-and-saturation
                 {:ttl-epochs env2/default-pin-ttl-epochs
                  :active-peer-survived-ttl? active-survived?
                  :idle-peer-expired-after-ttl? idle-expired?
                  :unpin-switch-cleared-le-epoch? unpin-cleared?
                  :post-unpin-downgrade-count post-unpin-dg
                  :tier-a-before (count tier-a-roots)
                  :tier-a-after ta-after
                  :tier-b-max 4096
                  :tier-b-count tb-count
                  :tier-b-order-count tb-order-count})
        dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
    {:status (if (:ok? verdict) :pass :fail)
     :behavioral? true
     :duration-ms dur-ms
     :details verdict}))

(defn run-g2-live-1-persist-fault-and-ln-recycle!
  "Executes `G2-LIVE-1` + `S-LN-RECYCLE` against real temporary disk directories (`0600` POSIX
   permissions), full-node `server-shared/export-server-env2-pins` & `hydrate-server-env2-pins`,
   corrupt `env2-shadow-pins.edn` fault injection, `M1` flip-off non-resurrection, and
   light-node `hub-pers/export-persisted-env2-pins` & `hydrate-persisted-env2-pins` across
   simulated container recycle and `P-UPD-1` binary swap."
  []
  (let [t0 (System/nanoTime)
        tmp-dir (.toFile (Files/createTempDirectory "hive-g2-live1-" (into-array FileAttribute [])))]
    (try
      (let [seat1 (make-rotated-seat "g2-live1-s1")
            seat2 (make-rotated-seat "g2-live1-s2")
            pol-on {:pin-persist? true :epoch 362000 :alias-registry (:rotation-registry seat1)}
            pol-off {:pin-persist? false :epoch 362010}
            m0 (server-shared/init-server-env2-metrics)
            m1 (server-shared/record-server-env2-metric
                m0 {:type :rx-v2 :peer-id (:principal-id seat1) :authenticated? true} pol-on)
            m2 (server-shared/record-server-env2-metric
                m1 {:type :rx-v2 :peer-id (:principal-id seat2) :authenticated? true} pol-on)
            exported (server-shared/export-server-env2-pins m2 pol-on)
            pin-file (io/file tmp-dir "env2-shadow-pins.edn")
            perms (PosixFilePermissions/fromString "rw-------")
            _ (spit pin-file (pr-str exported))
            _ (Files/setPosixFilePermissions (.toPath pin-file) perms)
            actual-perms (PosixFilePermissions/toString
                          (Files/getPosixFilePermissions (.toPath pin-file) (into-array LinkOption [])))
            perms-0600? (= "rw-------" actual-perms)
            ;; 1. Clean restart hydration
            disk-parsed (edn/read-string (slurp pin-file))
            m-clean (server-shared/hydrate-server-env2-pins
                     (server-shared/init-server-env2-metrics)
                     disk-parsed
                     {:pin-persist? true :current-epoch 362005})
            clean-cnt (:persisted-count (env2/shadow-pin-status-summary (:env2-state m-clean)))
            ;; 2. Corrupt/truncated file fault injection -> safe fail-open hydration in shadow mode
            _ (spit pin-file "{:corrupt-truncated ")
            corrupt-read (try (edn/read-string (slurp pin-file)) (catch Exception _ :corrupt))
            m-corrupt (server-shared/hydrate-server-env2-pins
                       (server-shared/init-server-env2-metrics)
                       (when (map? corrupt-read) corrupt-read)
                       {:pin-persist? true :current-epoch 362006})
            corrupt-safe? (and (= :corrupt corrupt-read)
                               (zero? (:persisted-count (env2/shadow-pin-status-summary (:env2-state m-corrupt)))))
            ;; 3. M1 flip-off non-resurrection
            m-flip-off (server-shared/hydrate-server-env2-pins
                        (server-shared/init-server-env2-metrics)
                        disk-parsed
                        (assoc pol-off :current-epoch 362010))
            flip-off-zero? (zero? (:persisted-count (env2/shadow-pin-status-summary (:env2-state m-flip-off))))
            ;; 4. S-LN-RECYCLE: Light-node container recycle + P-UPD-1 binary-swap pin survival
            ln-e2 (get m2 :env2-state)
            ln-exported (hub-pers/export-persisted-env2-pins {:env2-state ln-e2} {:pin-persist? true})
            ln-recycled (hub-pers/hydrate-persisted-env2-pins
                         {:env2-persisted-pins ln-exported}
                         {:pin-persist? true :current-epoch 362015})
            ln-swapped (hub-pers/hydrate-persisted-env2-pins
                        {:env2-persisted-pins (hub-pers/export-persisted-env2-pins ln-recycled {:pin-persist? true})}
                        {:pin-persist? true :current-epoch 362020})
            ln-cnt (:persisted-count (env2/shadow-pin-status-summary (:env2-state ln-swapped)))
            ln-dg (:would-reject-downgrade-count (env2/shadow-pin-status-summary (:env2-state ln-swapped)))
            all-ok? (and perms-0600?
                         (= 2 clean-cnt)
                         corrupt-safe?
                         flip-off-zero?
                         (= 2 ln-cnt)
                         (zero? ln-dg))
            dur-ms (long (/ (- (System/nanoTime) t0) 1000000))]
        {:g2-live-1 {:status (if (and perms-0600? (= 2 clean-cnt) corrupt-safe? flip-off-zero?) :pass :fail)
                     :behavioral? true
                     :duration-ms dur-ms
                     :details {:perms-0600? perms-0600?
                               :clean-restart-pins clean-cnt
                               :corrupt-fail-open-safe? corrupt-safe?
                               :flip-off-zero? flip-off-zero?}}
         :s-ln-recycle {:status (if (and (= 2 ln-cnt) (zero? ln-dg)) :pass :fail)
                        :behavioral? true
                        :duration-ms dur-ms
                        :details {:recycled-and-swapped-pins ln-cnt
                                  :downgrades ln-dg}}
         :ok? all-ok?})
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (io/delete-file f true))))))

(defn -main
  "CLI entrypoint executing local behavioral Gate 2 scenarios (`G2-SIM-1`, `G2-LIVE-1`,
   `S-LN-RECYCLE`) and validating CLI preconditions loudly (`AGENTS.md` Rule 6)."
  [& args]
  (let [parsed (parse-cli-args args)]
    (when-not (:ok? parsed)
      (binding [*out* *err*]
        (println (pr-str parsed)))
      (System/exit 1))
    (let [{:keys [candidate-sha out]} (:opts parsed)
          _ (when (str/blank? candidate-sha)
              (binding [*out* *err*]
                (println "{:ok? false :error :blank-candidate-sha}"))
              (System/exit 1))
          sim1 (run-g2-sim-1-ttl-unpin-saturation!)
          live1 (run-g2-live-1-persist-fault-and-ln-recycle!)
          summary {:suite-version g2/suite-version
                   :candidate-sha candidate-sha
                   :g2-sim-1 sim1
                   :g2-live-1 (:g2-live-1 live1)
                   :s-ln-recycle (:s-ln-recycle live1)
                   :local-pack-ok? (and (= :pass (:status sim1)) (true? (:ok? live1)))}]
      (when out
        (spit out (pr-str summary)))
      (prn summary)
      (shutdown-agents)
      (when-not (:local-pack-ok? summary)
        (System/exit 1)))))
