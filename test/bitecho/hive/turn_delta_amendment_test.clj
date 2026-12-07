(ns bitecho.hive.turn-delta-amendment-test
  "Strict TDD (AGENTS.md Rule 1) generative & unit tests for the Hive `TURN DELTA`
   amendment delivery fix caught unanimously by all 5 twins in the BIP-040 Wave A run:
   - Whenever `:obs/proposal-cid` changes after `:amendment-loop` (Round 1 -> Round 2 -> Round 3),
     `build-seat-turn-prompt` with `:delta? true` MUST include the full 64-hex SHA-256 CID AND
     the verbatim amended proposal text.
   - `twin_coordinator/advance-to-next-turn` MUST track `:seat-last-proposal-cid` per seat so
     every seat receives the verbatim amended bytes + full 64-hex CID on its first turn of the
     new round (and omits duplicate full text on subsequent turns of the same round)."
  (:require [bitecho.hive.env :as env]
            [bitecho.hive.twin-coordinator :as coord]
            [bitecho.hive.twin-protocol :as proto]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defspec ^{:doc "Every :proposal-cid transition injects full 64-hex SHA-256 CID and verbatim proposal text into TURN DELTA."}
  prop-turn-delta-delivers-verbatim-amended-proposal-and-full-cid 50
  (prop/for-all [body1 (gen/not-empty gen/string-alphanumeric)
                 body2 (gen/not-empty gen/string-alphanumeric)
                 stage (gen/elements [:present :questions :reactions :consent-round])]
                (let [p1 (str "# Proposal v1\n" body1)
                      p2 (str "# Proposal v2\n" body2 "-amended")
                      cid1 (env/sha256-str p1)
                      cid2 (env/sha256-str p2)
                      obs-r2 {:obs/phase :review
                              :obs/round 2
                              :obs/stage stage
                              :obs/proposal-cid cid2
                              :obs/proposal-text p2
                              :obs/inbox []}
                      delta-changed (proto/build-seat-turn-prompt "vals" "twin" obs-r2 false
                                                                  {:delta? true
                                                                   :last-seen-proposal-cid cid1})
                      delta-same (proto/build-seat-turn-prompt "vals" "twin" obs-r2 false
                                                               {:delta? true
                                                                :last-seen-proposal-cid cid2})]
                  (and (= 64 (count cid2))
                       (str/includes? delta-changed cid2)
                       (str/includes? delta-changed p2)
                       (not (str/includes? delta-same p2))))))

(deftest coordinator-delivers-amended-proposal-to-every-seat-on-round2-test
  (testing "twin_coordinator injects verbatim amended proposal + full 64-hex CID into :delta-prompt on Round 2 for every seat"
    (let [spec (env/run-1-scenario-spec 20261207)
          p1 (get-in spec [:scenario/proposal :proposal/text])
          cid1 (get-in spec [:scenario/proposal :proposal/cid])
          p2 (str p1 "\n\n## Round 2 Amendment\nConcrete fix for F-1.")
          cid2 (env/sha256-str p2)
          env0 (env/init-env spec 20261207)
          st0 (coord/init-coordinator {:spec spec
                                       :seed 20261207
                                       :run-id "delta-test"
                                       :values-text "values"
                                       :seat-prompts {:simon "s" :axiom "a" :nexus "n" :vector "v" :lumen "l"}
                                       :seat-endpoints {:simon {:pubkey "p1" :session-id "s1"}
                                                        :axiom {:pubkey "p2" :session-id "s2"}
                                                        :nexus {:pubkey "p3" :session-id "s3"}
                                                        :vector {:pubkey "p4" :session-id "s4"}
                                                        :lumen {:pubkey "p5" :session-id "s5"}}})
          ;; Pretend all seats already saw cid1 in Round 1, then Simon amended to cid2 for Round 2
          env-r2 (-> env0
                     (assoc :round 2 :stage :questions :proposal-text p2 :proposal-cid cid2 :turn-index 1))
          st-r2 (assoc st0
                       :env env-r2
                       :seat-last-proposal-cid {:simon cid1 :axiom cid1 :nexus cid1 :vector cid1 :lumen cid1})
          [st-after _effs] (coord/transition st-r2 {:event/type :start})
          wire-env (get-in st-after [:inflight :wire-envelope])
          delta (:delta-prompt wire-env)
          actor (:seat wire-env)]
      (is (= cid2 (:proposal-cid wire-env)))
      (is (str/includes? delta cid2) "TURN DELTA must include full 64-hex amended proposal CID")
      (is (str/includes? delta p2) "TURN DELTA must include verbatim amended proposal body")
      (is (= cid2 (get-in st-after [:seat-last-proposal-cid actor]))
          "Coordinator must record newly delivered proposal CID for the seat"))))
