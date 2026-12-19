(ns bitecho.hive.vcs-sim-test
  "Strict-TDD generative & adversarial tests for BIP-052 Wave 2 `S-BIP052-R4`:
   Pure in-memory `SimShell` `RED -> GREEN` candidate patch verification using
   `bitecho.vcs.patch` with `0` `/usr/bin/git` subprocesses."
  (:require [bitecho.fressian :as fressian]
            [bitecho.hive.vcs-sim :as vcs-sim]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn- make-single-line-diff
  [path old-line new-line]
  (str "diff --git a/" path " b/" path "\n"
       "--- a/" path "\n"
       "+++ b/" path "\n"
       "@@ -1,1 +1,1 @@\n"
       "-" old-line "\n"
       "+" new-line "\n"))

(deftest test-s-bip052-r4-git-free-simshell-red-to-green
  (testing "40-trial seeded generative property: base-tree (RED) + patch -> candidate-tree (GREEN) with 0 git subprocesses"
    (let [res (tc/quick-check
               40
               (prop/for-all
                [idx (gen/choose 1 500)
                 token (gen/choose 1000 9999)]
                (let [path (str "src/mod_" idx ".cljc")
                      red-line (str "(def status :red-" token ")")
                      green-line (str "(def status :green-" token ")")
                      store (vcs-sim/init-vcs-sim-store {path (str red-line "\n")})
                      diff (make-single-line-diff path red-line green-line)
                      eval-fn (fn [tree blobs]
                                (let [cid (get-in tree [:entries path :cid])
                                      txt (when cid (fressian/bytes->utf8 (get blobs cid)))]
                                  {:pass? (boolean (and txt (str/includes? txt (str ":green-" token))))}))
                      ver (vcs-sim/verify-red-to-green
                           {:base-tree (:tree store)
                            :blobs (:blobs store)
                            :patch-spec {:format :unified-diff :diff diff}
                            :eval-fn eval-fn})]
                  (and (:ok? ver)
                       (zero? (:git-subprocesses-spawned ver))
                       (not= (:base-tree-cid ver) (:candidate-tree-cid ver))
                       (false? (get-in ver [:red-result :pass?]))
                       (true? (get-in ver [:green-result :pass?])))))
               :seed 20261219)]
      (is (:pass? res) (str "S-BIP052-R4 generative property failed: " (pr-str res)))))

  (testing "Fail-closed on already-green base tree, still-red candidate, and conflicting patch"
    (let [store (vcs-sim/init-vcs-sim-store {"a.cljc" "(def v :red)\n"})
          always-green (fn [_ _] {:pass? true})
          always-red (fn [_ _] {:pass? false})
          valid-diff (make-single-line-diff "a.cljc" "(def v :red)" "(def v :green)")
          bad-diff (make-single-line-diff "a.cljc" "(def v :WRONG)" "(def v :green)")
          r-base-green (vcs-sim/verify-red-to-green
                        {:base-tree (:tree store) :blobs (:blobs store)
                         :patch-spec {:format :unified-diff :diff valid-diff}
                         :eval-fn always-green})
          r-still-red (vcs-sim/verify-red-to-green
                       {:base-tree (:tree store) :blobs (:blobs store)
                        :patch-spec {:format :unified-diff :diff valid-diff}
                        :eval-fn always-red})
          r-conflict (vcs-sim/verify-red-to-green
                      {:base-tree (:tree store) :blobs (:blobs store)
                       :patch-spec {:format :unified-diff :diff bad-diff}
                       :eval-fn always-red})]
      (is (= :base-tree-not-red (:error r-base-green)))
      (is (= :candidate-tree-still-red (:error r-still-red)))
      (is (= :vcs-patch-conflict (:error r-conflict)))
      (is (zero? (:git-subprocesses-spawned r-conflict))))))
