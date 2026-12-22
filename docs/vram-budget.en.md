# VRAM budget and launch-config rewriting: formulas and conventions

中文：[vram-budget.md](vram-budget.md)

Formulas and constants behind the dashboard's launch-config panel (`/api/launch`,
`/api/launch/estimate`, `/api/launch-config`). When a formula changes, change the code,
this document and the contract tests together.

## 1. KV capacity formula (llama.cpp)

```
layers producing KV = block_count / full_attention_interval   (floor; no interval key = all layers)
elements per token  = layers × head_count_kv × (key_length + value_length)
bytes per token     = elements × bytes per element (f16=2, q8_0=1.0625, q4_0=0.5625, q4_1=0.625)
KV MiB              = bytes per token × ctx / 1048576
```

- Quantized byte counts include the ggml block scale overhead: q8_0=34/32, q4_0=18/32,
  q4_1=20/32, not raw bit widths.
- Dimension fallback chain: block_count←num_hidden_layers;
  interval←attention.full_attention_interval/linear_num_attention_layers;
  head_count_kv defaults to head_count; key_length←head_dim←embedding_length/head_count;
  value_length defaults to key_length.
- Hybrid-attention models (Qwen3.5/3.8 family) produce KV only on the one full-attention
  layer per interval; computing over all layers overestimates KV usage by a factor of
  several, as observed in measurements on the laptop.
- Known gap (not fixed for now): sliding-window attention models (Gemma 3 family; the
  GGUF carries a `sliding_window` key, 1 full-attention layer per 6) still compute KV
  over all layers, so the capacity row overestimates KV usage by a factor of about six.
  Same-config deltas stay self-consistent (old and new use the same formula, so the
  error cancels); cross-ctx delta increments are amplified, so the warning is triggered
  earlier than necessary — conservative in direction. Planned fix: multiply the
  per-layer, per-token byte count by
  `full_attention_layers × ctx + sliding_window_layers × min(ctx, window)`;
  if the per-token byte count differs between layer types, sum the two terms separately.
  For Gemma 3 without an interval key, use the family constant 6 for the layer ratio.
  When fixed, the code, this document and the contract tests change together.
- Measured conversion: for the tested f16 full-attention profile on the 22 GB Turing
  node, measured usage was approximately 38 MiB per 1000 tokens, consistent in order of
  magnitude with the formula. Formula values feed the budget; measured values feed the
  delta baseline.

## 2. Delta estimate (primary path while the server runs)

```
estimated usage after change ≈ current measured usage - old KV + new KV
```

The baseline is GPU memory usage measured by nvidia-smi; only the KV change is
converted. This avoids re-estimating weights and compute buffers while the server is
running and reduces dependence on the constants used in the absolute sum. Submitting
an unchanged configuration must produce an estimate within ±2 MiB of the measured
baseline, as verified by the contract tests.

The old KV baseline prefers the measured capacity from `/metrics`,
`llama_cache_capacity_bytes` (or its `llamacpp:`-prefixed equivalent), with
`kv_source=measured`; if the engine lacks `--metrics` or is unreachable, it falls back
to computing from architecture (`kv_source=computed`).

## 3. Absolute estimate: four-term sum (conservative offline fallback)

```
total = weights×clamp(ngl,0,block_count)/block_count + KV + CUDA_CONTEXT_MIB(320) + COMPUTE_BASE_MIB(200)
```

- Weights are scaled by the GPU-layer ratio (ngl clamped to [0, block_count]); this is
  an approximation. For sharded GGUFs, the node implementation sums all shard sizes.
- CUDA_CONTEXT_MIB=320 and COMPUTE_BASE_MIB=200; compute-buffer usage is modeled as a
  constant and does not scale with ubatch. The UI labels this "absolute estimate,
  conservative" and never presents it as measured.
- Safety margin 128 MiB: an estimate above total minus 128 is reported as "likely OOM".
  Incident basis: at ctx=122880, KV plus compute buffer exceeded the 22 GB VRAM limit
  and caused an out-of-memory error; approximately 1.5 GB of VRAM remained free at
  ctx=102400.

## 4. Strata profiles: elastic KV, no static OOM line

- int8 elastic KV measures about 11.3 KiB/token (constant 11571 bytes); full KV at 256K
  is about 2893 MiB.
- KV grows on demand and the expert cache automatically releases memory (floor around
  2117 slots), so the static four-term sum does not apply. The panel shows only the
  full-ctx KV ceiling; the UI sets `risk=false` because the static OOM estimate is not
  applicable, and the panel text explains the yielding mechanism.
- A 207K-context stress test passed (prefill 1319–1476 tokens/s does not decay with
  length; GDN/QSA linear attention).

## 5. Diff-rewrite semantics

- Only flags that differ from the current effective values are submitted; a no-op
  writes nothing and produces no backup.
- Before each write, the dashboard creates a `.bak-<timestamp>` backup containing the
  original file. Writes use a temporary file followed by an atomic move.
- Whitelist plus range validation; unknown flags or out-of-range values return 400;
  arbitrary strings never reach the command.
- llama.cpp profiles: overrides live in `launch-overrides.json` (keyed per profile);
  `llama-serve.sh` appends them at the very end of the command (llama.cpp arguments are
  last-wins); the base command is untouched. A `null` value deletes that override and
  returns to the launcher default; it does not delete a base flag.
- Strata profiles: the server edits `args`/`args_written`/`args_derived` in the launch
  JSON in three-table sync; only `--max-context`/`--kv`/`--prefill`/`--spec` are exposed;
  without sync the next strata launch rolls the change back.
- The Strata port lives on the terminal wrapper (`python strata.py serve`) process; the
  engine command line has no `--port`. Online detection recognizes the wrapper; launch
  parameters are always read from the launch JSON file.

## 6. Verification

- `bash scripts/test-unit.sh`: 64 pure-function unit tests (no GPU/model/service; same as
  CI). The KV formula, synthetic GGUF header, whitelist, and no-op/backup/three-table-sync
  semantics are all covered by this test layer.
- Demo constants are fixed at the same layer: demo-llama has 32 full-attention layers,
  8 KV heads and a head dimension of 128; under q8_0, KV is 6800 MiB at ctx=102400 and
  the baseline is 20820 MiB. ctx=131072 triggers the warning; ctx=114688 remains below
  the warning threshold (demoBudget group).
- `bash scripts/test-contract-demo.sh`: 40 HTTP contract tests run against a temporary
  DEMO_MODE=1 instance, with no GPU, model or live config; CI runs them against a demo
  instance on every push. Includes 9 launch/estimate/launch-config cases, 2 Strata
  console same-origin proxy cases, and 2 over-budget-warning and pending-semantics
  cases. For a live-node rerun use `python3 test_api_contract.py` (offline and non-demo
  cases skip automatically).
- `LLAMA_SERVE_DRYRUN=1 bash ~/bin/llama-serve.sh`: prints the final command without
  starting the model, to confirm the override append position and last-wins.

## Porting notes

This implementation was ported from the laptop-side monitor. Differences kept
deliberately:

- The laptop's `launch_probe.py` writes q4_1 as 0.5625 in BYTES_PER_ELEMENT, which is a
  typo (block_q4_1 is 20 bytes per 32 elements); the node keeps the correct 0.625.
- The dimension fallback chain matches the laptop's gguf_meta; the old-KV chain matches
  the laptop's metrics_cache→snapshot→predict.
- The laptop counted a single model file; the node sums all shard sizes.
- CUDA_CONTEXT_MIB=320 and COMPUTE_BASE_MIB=200 are aligned with the laptop's
  `launch_probe.py`.
- The diff-rewrite semantics in §5 come from the laptop's write_args_file contract.
