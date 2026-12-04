(ns bitecho.hive.unification-metrics-test
  (:require [bitecho.hive.unification-metrics :as um]
            [clojure.test :refer [deftest is testing]]))

(deftest classify-file-role-and-bundles-test
  (testing "classifies core vs shell files strictly across tracked repos"
    (is (= :shell (um/classify-file-role "bitecho" "src/bitecho/node_main.cljs")))
    (is (= :shell (um/classify-file-role "bitecho" "src/bitecho/shell/light_node.clj")))
    (is (= :core (um/classify-file-role "bitecho" "src/bitecho/shell/browser.cljc")))
    (is (= :core (um/classify-file-role "bitecho" "src/bitecho/light_node/core.cljc")))
    (is (= :shell (um/classify-file-role "hive" "src/bitecho/hive/scenarios/devnet_scenarios.clj")))
    (is (= :shell (um/classify-file-role "hive" "src/bitecho/hive/bindings.clj")))
    (is (= :core (um/classify-file-role "hive" "src/bitecho/hive/sim/fabric.cljc")))
    (is (= :core (um/classify-file-role "clj-datachannel" "src/datachannel/sctp.cljc")))
    (is (= :shell (um/classify-file-role "clj-datachannel" "src/datachannel/nio.clj")))
    (is (= :core (um/classify-file-role "clj-web" "src/web/dns/codec.clj")))
    (is (= :shell (um/classify-file-role "clj-web" "src/web/http/server.clj"))))
  (testing "excludes compiled bundles and generated targets from net LOC delta"
    (is (true? (um/generated-or-bundle-path? "dist/bitecho-light-node.cjs")))
    (is (true? (um/generated-or-bundle-path? "target/out/app.bundle.js")))
    (is (false? (um/generated-or-bundle-path? "src/bitecho/light_node/core.cljc")))))

(deftest parse-git-numstat-test
  (let [sample (str "12\t40\tsrc/bitecho/node_main.cljs\n"
                    "5000\t10\tdist/bitecho-light-node.cjs\n"
                    "-\t-\tresources/logo.png\n"
                    "3\t1\tsrc/bitecho/light_node/core.cljc\n")
        res (um/parse-git-numstat sample)]
    (is (= 15 (:added res)))
    (is (= 41 (:removed res)))
    (is (= 26 (:net-removed res)))
    (is (= 2 (:files res)))))

(deftest analyze-ast-metrics-purity-and-atoms-test
  (let [core-f "/repo/src/core.cljc"
        shell-f "/repo/src/shell_a.clj"
        shell-f2 "/repo/src/shell_b.cljs"
        file->role {core-f :core shell-f :shell shell-f2 :shell}
        analysis {:var-definitions
                  [{:ns 'demo.core :name 'pure-step :defined-by 'clojure.core/defn :filename core-f :row 10 :end-row 15}
                   {:ns 'demo.core :name 'calls-swap :defined-by 'clojure.core/defn :filename core-f :row 17 :end-row 20}
                   {:ns 'demo.core :name 'cmd-spec :defined-by 'clojure.core/def :filename core-f :row 5 :end-row 8}
                   {:ns 'demo.shell-a :name 'write-disk :defined-by 'clojure.core/defn :filename shell-f :row 5 :end-row 10}
                   {:ns 'demo.shell-a :name 'wrapper-fn :defined-by 'clojure.core/defn :filename shell-f :row 12 :end-row 15}
                   {:ns 'demo.shell-a :name 'shared-parse :defined-by 'clojure.core/defn :filename shell-f :row 20 :end-row 29}
                   {:ns 'demo.shell-b :name 'shared-parse :defined-by 'clojure.core/defn :filename shell-f2 :row 10 :end-row 21}]
                  :var-usages
                  [{:from 'demo.core :from-var 'calls-swap :to 'clojure.core :name 'swap! :filename core-f :row 18 :col 5}
                   {:from 'demo.shell-a :from-var 'state :to 'clojure.core :name 'atom :filename shell-f :row 3 :col 12}
                   {:from 'demo.shell-a :from-var 'write-disk :to 'clojure.core :name 'spit :filename shell-f :row 7 :col 4}
                   {:from 'demo.shell-a :from-var 'wrapper-fn :to 'demo.shell-a :name 'write-disk :filename shell-f :row 13 :col 4}]
                  :java-class-usages []}
        m (um/analyze-ast-metrics analysis file->role)]
    (is (= 3 (get-in m [:primitives :total-public-core-defs])))
    (is (= 1 (get-in m [:atoms :total])))
    (is (= 0 (get-in m [:atoms :core])))
    (is (= 1 (get-in m [:atoms :shell])))
    ;; pure-step & 2 shared-parse are pure; calls-swap, write-disk, AND transitive wrapper-fn are effecting
    (is (= 3 (get-in m [:purity :all :pure-fns])))
    (is (= 3 (get-in m [:purity :all :effecting-fns])))
    ;; cljc interop-flagged audit catches `calls-swap` inside .cljc!
    (is (= 1 (get-in m [:primitives :core-cljc-interop-flagged-fns])))
    ;; §A4 cross-shell duplication diet debt detects shared-parse across 2 shell files (10L + 12L -> 12L redundant above min-loc 10L)
    (is (= 1 (get-in m [:shell-diet-debt :duplicate-fn-names])))
    (is (= 1 (get-in m [:shell-diet-debt :redundant-def-instances])))
    (is (= 12 (get-in m [:shell-diet-debt :redundant-loc-estimate])))
    (is (= "shared-parse" (get-in m [:shell-diet-debt :top-duplicates 0 :fn-name])))))

(deftest measure-global-state-size-deterministic-test
  (let [m1 (um/measure-global-state-size)
        m2 (um/measure-global-state-size)]
    (is (= (get-in m1 [:cold-boot :fressian-bytes])
           (get-in m2 [:cold-boot :fressian-bytes])))
    (is (pos? (get-in m1 [:cold-boot :fressian-bytes])))
    (is (>= (get-in m1 [:post-exercise :fressian-bytes])
            (get-in m1 [:cold-boot :fressian-bytes])))))
