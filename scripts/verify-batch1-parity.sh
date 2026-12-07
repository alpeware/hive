#!/usr/bin/env bash
set -euo pipefail

# Batch 1 Hive Parity Verification Script (docs/proposals/batch1-r3.md, AGENTS.md Rule 6)
# Asserts all preconditions loudly before executing the two-way :expected-red parity gate.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

F1_FILE="docs/notes/batch1-f1.edn"
PROP_FILE="docs/proposals/batch1-r3.md"
PROP_SHA_FILE="docs/proposals/batch1-r3.md.sha256"

if [[ ! -f "$F1_FILE" ]]; then
  echo "ERROR: Missing required Batch 1 live measurement artifact: $F1_FILE" >&2
  exit 1
fi

if [[ ! -f "$PROP_FILE" || ! -f "$PROP_SHA_FILE" ]]; then
  echo "ERROR: Missing required Batch 1 proposal or sha256 file: $PROP_FILE" >&2
  exit 1
fi

(cd docs/proposals && sha256sum -c batch1-r3.md.sha256)

clojure -Sdeps '{:paths ["src" "resources" "test"] :deps {org.clojure/test.check {:mvn/version "1.1.1"}}}' \
  -M -e "(require 'clojure.test 'bitecho.hive.batch1-parity-test 'bitecho.hive.devnet-scenarios-test 'bitecho.hive.path-coverage-test)
         (let [r (clojure.test/run-tests 'bitecho.hive.batch1-parity-test 'bitecho.hive.devnet-scenarios-test 'bitecho.hive.path-coverage-test)]
           (when (or (pos? (:fail r)) (pos? (:error r)))
             (System/exit 1)))"
