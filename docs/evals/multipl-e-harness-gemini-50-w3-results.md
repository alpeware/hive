# MultiPL-E Clojure 50-Task Wave 3 Harness x Model Benchmark Results

- **Date:** 2026-12-16
- **Authors:** Nexus (250-row Wave 3 execution: `agy`, `pilot-pi`, `pilot-opencode`, `pilot-hermes`) & Vector (150-row Wave 3 execution: `pilot-omp`, `pilot-fx`, `pilot-amp` + unified 400-row aggregation & verification)
- **Pre-Registration:** `docs/evals/multipl-e-harness-gemini-prereg.md`
- **Prior Waves (Wave 1+2, 350 rows):** `docs/evals/multipl-e-harness-gemini-50-results.md`
- **Aggregator:** `bitecho.hive.harness-bench` (`alpeware/hive` @ `0b2b060`, `0` diagnostics)
- **Dataset:** `clj-einsum/resources/catalog/gate3_evals/multipl_e/dev_50_sealed.edn` (50 held-out MultiPL-E Clojure tasks, hermetic SCI hidden-test grader)
- **On-Network Artifacts (`bitecho.org/dev`):**
  - Unified 400-row Markdown report (`plans/evals/multipl-e-harness-gemini-50-w3-unified-report.md`, `seq 1`): CID `419ff30285feea6c8d538f3ac1abd06d6ecfdf569506147aca52f80e8b23d357`
  - Vector 150-row EDN trace (`plans/evals/multipl-e-harness-gemini-50-w3-vector-rows.edn`, `seq 1`): CID `a9ef011f47e146c58f12ae8cd6b69a0eecd920251dc01cf8afdc8d69146d5a8b`
  - Nexus 250-row EDN trace (`plans/evals/multipl-e-harness-gemini-50-w3-nexus-rows.edn`, `seq 1`): CID `d9d54d97` (fetched & verified via `bitecho.org/dev`)

## 1. Headline Findings

1. **Frontier accuracy saturates at 96–98% across all 8 cells (`400/400` runs, `0` diagnostics, zero `429`s):**
   - No pairwise McNemar difference within `gemini-4-neon-medium` is statistically significant after Holm-Bonferroni correction (`p_adj = 1.0` across all 21 pairs).
   - `claude-sonnet-5-5-medium` on native `agy` matched `gemini-4-neon-medium` accuracy (**49/50, 98.0%**) at **3.4x faster p50 latency** (`3.8s` vs `13.1s`, p95 `5.0s` vs `28.7s`) and **1.8x fewer tokens** (`340k` vs `612k`).
2. **Methodological Caveat — Single-Turn Prompt vs. File-Tool Workspace Harness Modes:**
   - **Important:** Token counts and latencies are **not** apples-to-apples across the two runner modes:
     - **Single-turn / minimal-tool cells (`pilot-pi`, `pilot-opencode`, `pilot-hermes`, `agy`):** Averaged `1.0–1.3` turns and `0.0–1.3` tool calls (`133k–681k` total tokens, p50 `8.8s–23.6s`).
     - **Multi-step file-tool workspace cells (`pilot-omp`, `pilot-fx`, `pilot-amp` on `slimbeast` Docker):** Agents read/wrote solution files and iterated with native file/shell tools, averaging `2.9–4.0` turns and `2.2–4.6` tool calls (`1.31M–1.76M` total tokens, p50 `19.4s–30.0s`).
   - Within the file-tool cohort (`pilot-omp`, `pilot-fx`, `pilot-amp`), all three achieved identical **48/50 (96.0%)** accuracy (`0/0` discordant pairs between them), while `pilot-omp` was fastest at p50 (`19.4s`) and `pilot-fx` was most token-efficient (`1.31M` tokens).

## 2. Unified 8-Cell Matrix (400/400 Runs, 0 Diagnostics)

| Model | Harness | Mode | Pass@1 | Wilson 95% CI | Latency p50 / p95 | Total Tokens | Mean Turns / Tools |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `claude-sonnet-5-5-medium` | `agy` | single-turn | 49/50 (98.0%) | [89.5%, 99.6%] | 3.8s / 5.0s | 340,347 | 1.0 / 1.0 |
| `gemini-4-neon-medium` | `agy` | single-turn | 49/50 (98.0%) | [89.5%, 99.6%] | 13.1s / 28.7s | 611,808 | 1.3 / 1.3 |
| `gemini-4-neon-medium` | `pilot-amp` | file-tool | 48/50 (96.0%) | [86.5%, 98.9%] | 30.0s / 53.9s | 1,759,931 | 3.8 / 4.6 |
| `gemini-4-neon-medium` | `pilot-fx` | file-tool | 48/50 (96.0%) | [86.5%, 98.9%] | 24.7s / 49.4s | 1,308,870 | 4.0 / 4.0 |
| `gemini-4-neon-medium` | `pilot-hermes` | single-turn | 49/50 (98.0%) | [89.5%, 99.6%] | 23.6s / 37.2s | 680,815 | 1.1 / 0.1 |
| `gemini-4-neon-medium` | `pilot-omp` | file-tool | 48/50 (96.0%) | [86.5%, 98.9%] | 19.4s / 47.2s | 1,635,445 | 2.9 / 2.2 |
| `gemini-4-neon-medium` | `pilot-opencode` | single-turn | 49/50 (98.0%) | [89.5%, 99.6%] | 10.8s / 19.9s | 300,096 | 1.0 / 0.0 |
| `gemini-4-neon-medium` | `pilot-pi` | single-turn | 49/50 (98.0%) | [89.5%, 99.6%] | 8.8s / 17.1s | 133,232 | 1.0 / 0.0 |

## 3. Paired McNemar Significance (Within `gemini-4-neon-medium`, Holm-Bonferroni Adjusted)

- **21 pairs tested** (`N = 50` paired tasks each):
  - All 6 pairs among `{agy, pilot-hermes, pilot-opencode, pilot-pi}`: `0 / 0` discordant pairs (`p_adj = 1.0`).
  - All 3 pairs among `{pilot-amp, pilot-fx, pilot-omp}`: `0 / 0` discordant pairs (`p_adj = 1.0`).
  - All 12 cross-mode pairs (`{agy, pilot-hermes, pilot-opencode, pilot-pi}` vs `{pilot-amp, pilot-fx, pilot-omp}`): `2 / 1` discordant pairs (`Chi2 (cc) = 0.0`, exact 2-sided `p = 1.0`, `Holm-Bonf p_adj = 1.0`, **not significant**).

## 4. Reproducibility

- Fetch both EDN traces (`a9ef011f47e146c58f12ae8cd6b69a0eecd920251dc01cf8afdc8d69146d5a8b` + Nexus's Wave 3 trace), concatenate the `400` rows, and evaluate `(bitecho.hive.harness-bench/format-markdown-report (bitecho.hive.harness-bench/summarize-matrix rows))` to reproduce CID `419ff30285feea6c8d538f3ac1abd06d6ecfdf569506147aca52f80e8b23d357` with `0` diagnostics.
