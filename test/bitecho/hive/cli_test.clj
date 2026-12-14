(ns bitecho.hive.cli-test
  "Unit and generative tests for pure declarative `bitecho.hive.cli` across all
   7 refactored Hive CLI entrypoints (AGENTS.md Rule 6, BIP-037 Wave 7)."
  (:require [bitecho.hive.agent-runner :as agent-runner]
            [bitecho.hive.cli :as cli]
            [bitecho.hive.main :as main]
            [bitecho.hive.preflight-worker :as preflight]
            [bitecho.hive.query-cli :as query-cli]
            [bitecho.hive.twin-adversarial-shell :as adv-shell]
            [bitecho.hive.twin-runner :as twin-runner]
            [bitecho.hive.unification-metrics :as metrics]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest all-hive-clis-help-and-inventory-parity-test
  (testing "Every CLI spec documents all flags in cli-flag-inventory via render-help"
    (doseq [[label inv help] [["agent-runner" agent-runner/cli-flag-inventory (agent-runner/help-text)]
                              ["preflight-worker" preflight/cli-flag-inventory (preflight/help-text)]
                              ["query-cli" query-cli/cli-flag-inventory (query-cli/help-text)]
                              ["twin-adversarial-shell" adv-shell/cli-flag-inventory (adv-shell/help-text)]
                              ["twin-runner" twin-runner/cli-flag-inventory (twin-runner/help-text)]]]
      (is (vector? inv) label)
      (is (pos? (count inv)) label)
      (doseq [flag inv]
        (is (str/includes? help flag) (str label " missing flag in help: " flag))))))

(deftest main-and-metrics-cli-parsing-parity-test
  (testing "bitecho.hive.main and unification-metrics preserve defaults, typed parsing, and :ignore unknown-flag semantics"
    (let [m (main/parse-cli-args ["--scenario" "cluster-hello"
                                  "--machine-id" "nexus"
                                  "--machines" "3"
                                  "--agents-per-machine" "4"
                                  "--machine-agents" "nexus=2,vector=3"
                                  "--peers" "nexus=10.0.0.1:5610"
                                  "--temperature" "0.25"
                                  "--ignored-extra"
                                  "--quiet"])]
      (is (= :cluster-hello (:scenario m)))
      (is (= :nexus (:machine-id m)))
      (is (= 3 (:machines m)))
      (is (= 4 (:agents-per-machine m)))
      (is (= {:nexus 2 :vector 3} (:machine-agents m)))
      (is (= {:nexus {:host "10.0.0.1" :port 5610}} (:peers m)))
      (is (= 0.25 (:temperature m)))
      (is (true? (:quiet m))))
    (let [u (metrics/parse-cli-args ["--repos-root" "/tmp/r"
                                     "--feat-threshold" "75"
                                     "--ignored-flag"])]
      (is (= "/tmp/r" (:repos-root u)))
      (is (= 75 (:feat-threshold u))))
    (let [u-bad (metrics/parse-cli-args ["--feat-threshold" "not-an-int"])]
      (is (= metrics/default-feat-threshold (:feat-threshold u-bad))))))

(deftest strict-cli-rejects-unknown-and-invalid-enum-test
  (testing "Strict specs throw loudly with {:flag :inventory} on unknown flags and {:value} on bad enum"
    (doseq [parse-fn [agent-runner/parse-cli-args
                      preflight/parse-cli-args
                      query-cli/parse-cli-args
                      adv-shell/parse-cli-args
                      twin-runner/parse-cli-args]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown flag"
                            (parse-fn ["--definitely-bogus-flag"]))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid --severity-floor"
                          (adv-shell/parse-cli-args ["--severity-floor" "extreme"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid --transport"
                          (twin-runner/parse-cli-args ["--transport" "carrier-pigeon"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing value for flag"
                          (agent-runner/parse-cli-args ["--name"])))))

(defspec ^{:doc "Pure cli/parse-args preserves defaults, handles repeatable strings & flags, and never drops flags."}
  prop-cli-parse-args-invariants 50
  (let [spec {:title "Prop CLI"
              :usage "prog [opts]"
              :defaults {:items [] :count 0 :flag? false}
              :flags [{:flag "--item" :arg "<x>" :key :items :kind :conj-str :doc "Item"}
                      {:flag "--count" :arg "<n>" :key :count :kind :long :doc "Count"}
                      {:flag "--flag" :key :flag? :kind :flag :value true :doc "Flag"}]}]
    (prop/for-all
     [items (gen/vector gen/string-alphanumeric 0 5)
      cnt (gen/choose 0 1000)
      flag? gen/boolean]
     (let [argv (cond-> (vec (mapcat (fn [x] ["--item" x]) items))
                  true (into ["--count" (str cnt)])
                  flag? (conj "--flag"))
           parsed (cli/parse-args spec argv)]
       (and (= items (:items parsed))
            (= cnt (:count parsed))
            (= flag? (:flag? parsed))
            (every? #(str/includes? (cli/render-help spec) %) (cli/flag-inventory spec)))))))
