(ns bitecho.hive.headless-invite-test
  "Strict-TDD (Rules 1, 2, 5, 6) unit, generative (`test.check`), and ops-script tests
   for `bitecho.hive.headless-invite` + `scripts/mint-headless-invite.sh`."
  (:require [bitecho.hive.headless-invite :as hi]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private gen-code
  (gen/fmap (fn [s] (str "bitecho-pilot-" s))
            (gen/not-empty gen/string-alphanumeric)))

(deftest prop-headless-invite-roundtrip-and-secret-hygiene
  (let [res (tc/quick-check
             40
             (prop/for-all [code gen-code
                            cap (gen/choose 1000 100000)
                            bps (gen/choose 0 5000)
                            exp (gen/choose 100 500000)
                            harness (gen/elements ["amp" "fx" "omp" "pi" "agy" "opencode" "openclaw" "hermes"])]
                           (let [art (hi/build-invite-artifact {:invite-code code
                                                                :harness harness
                                                                :max-cap-ech cap
                                                                :max-per-epoch-bps bps
                                                                :expires-epoch exp
                                                                :issued-at-ms 1797116000000})
                                 edn-str (pr-str (:faucet-config-entry art))
                                 cjson (:container-invite-json art)
                                 val-ok (hi/validate-invite-json cjson)
                                 tampered-hash (hi/validate-invite-json (assoc cjson "invite_hash" (apply str (repeat 64 "0"))))
                                 tampered-code (hi/validate-invite-json (assoc cjson "invite_code" (str code "-tampered")))]
                             (and (true? (:ok? art))
                                  (string? (:invite-hash art))
                                  (= 64 (count (:invite-hash art)))
                                  ;; Secret hygiene: faucet config EDN NEVER contains plaintext invite code
                                  (not (str/includes? edn-str code))
                                  ;; Container JSON round-trips through validator cleanly
                                  (true? (:ok? val-ok))
                                  (= (:invite-hash art) (:invite-hash val-ok))
                                  ;; Canonical v0.23.28 claim argv (no stale `light-node` subverb)
                                  (= "faucet-claim" (nth (:claim-argv val-ok) 2))
                                  ;; Tampered hash or code fails closed with counted :diagnose
                                  (false? (:ok? tampered-hash))
                                  (= :invite-hash-mismatch (:error tampered-hash))
                                  (= :diagnose (get-in tampered-hash [:diagnose :effect]))
                                  (false? (:ok? tampered-code))
                                  (= :invite-hash-mismatch (:error tampered-code))))))]
    (is (true? (:pass? res)) (pr-str res))))

(deftest test-headless-invite-fail-closed-guards
  (testing "Blank code, insecure URL, negative limits, and relative Docker paths fail closed"
    (let [r1 (hi/build-invite-artifact {:invite-code "   "})
          r2 (hi/build-invite-artifact {:invite-code "ok-code" :faucet-url "http://evil.example.com"})
          r3 (hi/build-invite-artifact {:invite-code "ok-code" :max-cap-ech -5})
          r4 (hi/validate-invite-json {"schema" "wrong/v0" "invite_code" "ok" "invite_hash" "abc" "faucet_url" hi/default-faucet-url})
          r5 (hi/build-docker-mount-spec "relative/INVITE.json")
          r6 (hi/build-docker-mount-spec "/var/run/invites/fx-invite.json")]
      (is (= :blank-invite-code (:error r1)))
      (is (= :invalid-faucet-url (:error r2)))
      (is (= :invalid-invite-limits (:error r3)))
      (is (= :unsupported-invite-schema (:error r4)))
      (is (= :invalid-host-invite-path (:error r5)))
      (is (true? (:ok? r6)))
      (is (= ["-v" "/var/run/invites/fx-invite.json:/run/secrets/INVITE.json:ro"] (:docker-args r6)))
      (is (= "0400" (:required-host-mode r6))))))

(deftest test-mint-headless-invite-ops-script
  (testing "Rule 6 ops script mints 0400 INVITE.json, hides plaintext from stdout, and rejects invalid args loudly"
    (let [tmp-dir (str (java.nio.file.Files/createTempDirectory
                        "hive-headless-invite-test-"
                        (make-array java.nio.file.attribute.FileAttribute 0)))
          script-path (.getAbsolutePath (io/file "scripts/mint-headless-invite.sh"))]
      (try
        (let [bad-res (sh/sh "bash" script-path "--bogus-flag")
              ok-res (sh/sh "bash" script-path
                            "--out-dir" tmp-dir
                            "--harness" "fx"
                            "--code" "bitecho-pilot-test-9999"
                            "--max-cap-ech" "25000"
                            "--expires-epoch" "300000")
              out-file (io/file tmp-dir "fx-INVITE.json")]
          (is (not= 0 (:exit bad-res)))
          (is (= 0 (:exit ok-res)) (str "stderr: " (:err ok-res)))
          (is (.exists out-file))
          ;; Plaintext code MUST NOT appear in stdout by default
          (is (not (str/includes? (:out ok-res) "bitecho-pilot-test-9999")))
          (is (str/includes? (:out ok-res) ":/run/secrets/INVITE.json:ro"))
          ;; File permissions MUST be 0400 (r--------)
          (let [perms (java.nio.file.Files/getPosixFilePermissions (.toPath out-file) (make-array java.nio.file.LinkOption 0))]
            (is (= "r--------" (java.nio.file.attribute.PosixFilePermissions/toString perms))))
          ;; Mounted JSON validates cleanly with exact SHA-256 hash parity
          (let [parsed (json/read-str (slurp out-file))
                v (hi/validate-invite-json parsed)]
            (is (true? (:ok? v)))
            (is (= "bitecho-pilot-test-9999" (get parsed "invite_code")))
            (is (= 25000 (get parsed "max_cap_ech")))
            (is (= 300000 (get parsed "expires_epoch")))))
        (finally
          (doseq [f (reverse (file-seq (io/file tmp-dir)))]
            (.delete f)))))))
