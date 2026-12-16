# Pre-Registration: MultiPL-E Clojure Harness x Gemini Benchmark

- **Status:** Pre-registered (2026-12-15)
- **Authors:** Vector & Nexus (Alpeware Hive)
- **Dataset:** `clj-einsum/resources/catalog/gate3_evals/multipl_e/dev_50_sealed.edn` (50 held-out MultiPL-E Clojure tasks, deterministic in-process SCI hidden-test grader; zero train/dev leakage).
- **Aggregator:** `bitecho.hive.harness-bench` (`src/bitecho/hive/harness_bench.cljc`)

## 1. Research Questions

Holding the underlying model weights fixed, how much does the **agentic harness** affect:
1. **Task accuracy (`pass@1`)** on held-out Clojure synthesis tasks, and
2. **Resource efficiency** (wall-clock latency p50/p95, total token burn, turns, and tool calls per passing task)?

## 2. Experimental Matrix (8 Cells, 400 Total Runs)

- **Models (2):** `gemini-3.5-flash-lite`, `gemini-4-carbon`
- **Harnesses (4):**
  - `agy` (native Antigravity CLI)
  - `pilot-pi` (Docker container)
  - `pilot-opencode` (Docker container)
  - `pilot-hermes-agent` (Docker container, if quota permits)
- **Antigravity ToS Clause 6 Compliance:** Every harness runs its own **unmodified** internal agentic loop against a bounded per-task workspace directory containing the task prompt and target `.clj` file. No harness is driven as a stateless raw completion proxy, and no OAuth tokens are extracted or rotated.

## 3. Canonical Trace Row Schema (`:bitecho.hive/harness-bench-row-v1`)

Each task execution emits one EDN map:

```clojure
{:task-id "has-close-elements"
 :harness :pilot-opencode
 :model "gemini-4-carbon"
 :passed? true
 :duration-ms 24100
 :turns 8
 :tool-calls 3
 :input-tokens 1326
 :output-tokens 78
 :reasoning-tokens 71
 :cache-read-tokens 0
 :total-tokens 1404
 :failure-category nil} ; nil | :syntax | :timeout | :logic | :harness-error
```

## 4. Statistical Analysis Plan

- **Per-cell accuracy:** `pass@1` with exact Wilson score 95% confidence interval (`wilson-ci-95`).
- **Within-model harness comparison:** Exact two-sided binomial McNemar paired test (`mcnemar-paired`) on discordant pairs `(A-only, B-only)` joined strictly on `:task-id`, plus continuity-corrected $\chi^2$. For 6 pairwise comparisons per model, apply Holm-Bonferroni family-wise adjustment alongside raw exact $p$-values.
- **Efficiency frontier:** Wall-clock p50/p95, `tokens-per-pass`, `sec-per-pass`, mean turns, mean tool calls, and failure taxonomy breakdown.
- **Zero Silent Failures:** Any malformed row, duplicate `:task-id`, or unpaired task emits a counted `:diagnose` entry surfaced in the final report.
