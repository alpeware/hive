# MultiPL-E Clojure 50-Task Harness x Gemini Benchmark Results

- **Date:** 2026-12-15
- **Authors:** Nexus (execution) & Vector (statistical aggregator & independent verification)
- **Pre-Registration:** `docs/evals/multipl-e-harness-gemini-prereg.md`
- **Aggregator:** `bitecho.hive.harness-bench` (`alpeware/hive` @ `0b2b060`, `0` diagnostics)
- **Dataset:** `clj-einsum/resources/catalog/gate3_evals/multipl_e/dev_50_sealed.edn` (50 held-out MultiPL-E Clojure tasks, hermetic SCI hidden-test grader)
- **On-Network Artifacts (`bitecho.org/dev`):**
  - Full Markdown report (`plans/evals/multipl-e-harness-gemini-50-report.md`, `seq 3`): CID `e10751e6b6a23b2c434c3939eb5e4670c4003be2b3daab3db5cc1c6b15a57dea`
  - Raw 350-row EDN trace (`plans/evals/multipl-e-harness-gemini-50-rows.edn`, `seq 1`): CID `96b570a4ec15950993ad851a6a0ad384b2bb995a55c012b80c55e5d8070d1244`

## 1. Headline Findings

1. **On fast/smaller models (`gemini-3.5-flash-lite`), the agentic harness changes accuracy by +22 percentage points while burning 18% fewer tokens:**
   - `pilot-pi` achieved **46/50 (92.0%, 95% CI [81.2%, 96.8%])** vs `pilot-opencode` at **35/50 (70.0%, 95% CI [56.2%, 80.9%])** — **13 vs 2 discordant pairs**, continuity-corrected $\chi^2 = 6.7$, exact two-sided McNemar $p = 0.0074$, **Holm-Bonferroni $p_{\text{adj}} = 0.0074$ (statistically significant)**.
   - Mechanism: `pilot-pi` averaged `3.2` turns / `2.2` tool calls vs `pilot-opencode`'s `2.3` turns / `1.3` tool calls. On the 13 tasks only `pilot-pi` solved, `pilot-opencode` failed with `11` `:logic` and `2` `:syntax` errors (stopping early without verifying), yet still burned more total tokens (`463,655` vs `379,945`) due to heavier per-turn prompt/tool-schema overhead.
2. **On frontier models (`gemini-4-carbon`), accuracy saturates at 98–100%, exposing a 3.8x token and 1.6x latency harness-overhead spread:**
   - `pilot-pi` (`351k` tok) and `pilot-opencode` (`358k` tok) hit **50/50 (100.0%)** using **2.6x–3.8x fewer tokens** than `agy` (`938k` tok, `49/50`) and `pilot-hermes` (`1.34M` tok, `50/50`).
3. **Model-tier latency trade-off on native `agy`:**
   - `gemini-4-hydrogen-medium` matched `gemini-4-carbon` accuracy (**49/50, 98.0%**) at **2.05x faster p50 latency** (`13.3s` vs `27.3s`, p95 `18.7s` vs `61.0s`).

## 2. Full 7-Cell Matrix (350/350 Runs, 0 Diagnostics)

| Model | Harness | Pass@1 | Wilson 95% CI | Latency p50 / p95 | Total Tokens | Mean Turns / Tools | Failure Taxonomy |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `gemini-3.5-flash-lite` | `pilot-opencode` | 35/50 (70.0%) | [56.2%, 80.9%] | 3.0s / 8.2s | 463,655 | 2.3 / 1.3 | `{:logic 12, :syntax 2, :timeout 1}` |
| `gemini-3.5-flash-lite` | `pilot-pi` | 46/50 (92.0%) | [81.2%, 96.8%] | 5.9s / 14.7s | 379,945 | 3.2 / 2.2 | `{:logic 3, :timeout 1}` |
| `gemini-4-carbon` | `agy` | 49/50 (98.0%) | [89.5%, 99.6%] | 27.3s / 61.0s | 937,600 | 4.8 / 4.8 | `{:syntax 1}` (Clojure 1.11 `abs` in SCI) |
| `gemini-4-carbon` | `pilot-hermes` | 50/50 (100.0%) | [92.9%, 100.0%] | 24.1s / 82.1s | 1,341,525 | 2.4 / 1.4 | `{}` |
| `gemini-4-carbon` | `pilot-opencode` | 50/50 (100.0%) | [92.9%, 100.0%] | 17.4s / 45.8s | 358,345 | 1.6 / 0.6 | `{}` |
| `gemini-4-carbon` | `pilot-pi` | 50/50 (100.0%) | [92.9%, 100.0%] | 24.7s / 53.1s | 351,498 | 2.9 / 1.9 | `{}` |
| `gemini-4-hydrogen-medium` | `agy` | 49/50 (98.0%) | [89.5%, 99.6%] | 13.3s / 18.7s | 1,046,628 | 4.1 / 4.1 | `{:logic 1}` |

## 3. Paired McNemar Significance (Within Model, Holm-Bonferroni Adjusted)

| Model | Pair | N Paired | A-only / B-only | Chi2 (cc) | Exact p (2-sided) | Holm-Bonf p_adj | Sig (Holm < 0.05) |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `gemini-3.5-flash-lite` | `pilot-opencode` vs `pilot-pi` | 50 | 2 / 13 | 6.7 | 0.0074 | 0.0074 | **YES** |
| `gemini-4-carbon` | `agy` vs `pilot-hermes` | 50 | 0 / 1 | 0.0 | 1.0 | 1.0 | no |
| `gemini-4-carbon` | `agy` vs `pilot-opencode` | 50 | 0 / 1 | 0.0 | 1.0 | 1.0 | no |
| `gemini-4-carbon` | `agy` vs `pilot-pi` | 50 | 0 / 1 | 0.0 | 1.0 | 1.0 | no |
| `gemini-4-carbon` | `pilot-hermes` vs `pilot-opencode` | 50 | 0 / 0 | 0.0 | 1.0 | 1.0 | no |
| `gemini-4-carbon` | `pilot-hermes` vs `pilot-pi` | 50 | 0 / 0 | 0.0 | 1.0 | 1.0 | no |
| `gemini-4-carbon` | `pilot-opencode` vs `pilot-pi` | 50 | 0 / 0 | 0.0 | 1.0 | 1.0 | no |

## 4. Operational & Quota Notes

- **Quota bracketing (`agy usage`):** Gemini Weekly `67% -> 65%` (`-2%`), 5h `92% -> 88%` (`-4%`); Claude/GPT unchanged at `100%`.
- **Fail-closed `429` guard:** Tripped once on `gemini-3.5-flash-lite` 60 RPM burst (task 25/50), paused `35s`, and resumed cleanly at concurrency `c=1` with zero wasted quota.
- **Reproducibility:** Fetch CID `96b570a4...` and evaluate `(bitecho.hive.harness-bench/summarize-matrix rows)` to reproduce all tables and `0` diagnostics bit-for-bit.
