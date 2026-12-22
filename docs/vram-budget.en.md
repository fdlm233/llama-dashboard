# VRAM budget and launch-config rewriting: formulas and conventions

中文：[vram-budget.md](vram-budget.md)

Formulas and constants behind the dashboard's launch-config panel (/api/launch,
/api/launch/estimate, /api/launch-config). When a formula changes, change the code,
this document and the contract tests together.

## 1. KV capacity formula (llama.cpp)

```
layers producing KV = block_count / full_attention_interval   (floor; no interval key = all layers)
elements per token  = layers × head_count_kv × (key_length + value_length)
bytes per token     = elements × bytes per element (f16=2, q8_0=1.0625, q4_0=0.5625, q4_1=0.625)
KV MiB              = bytes per token × ctx / 1048576
```

- Quantized byte counts include the ggml block scale overhead: q8_0=34/32, q4_0=18/32,
  q4_1=20/32, not raw bit widths. Note: the laptop's launch_probe.py writes q4_1 as
  0.5625 in BYTES_PER_ELEMENT, which is a typo (block_q4_1 is 20 bytes per 32 elements);
  the node side keeps the correct 0.625 and does not follow it.
- The dimension fallback chain matches the laptop's gguf_meta: block_count←num_hidden_layers;
  interval←attention.full_attention_interval/linear_num_attention_layers;
  head_count_kv defaults to head_count; key_length←head_dim←embedding_length/head_count;
  value_length defaults to key_length.
- Hybrid-attention models (Qwen3.5/3.8 family) produce KV only on the one full-attention
  layer per interval; computing over all layers overestimates by several times — a lesson
  measured on the laptop console.
- Known gap (not fixed for now): sliding-window attention models (gemma3 family, GGUF
  carries a sliding_window key, 1 full-attention layer per 6) still compute KV over all
  layers, overestimating the capacity row by about 6x. Same-config deltas stay
  self-consistent (old and new use the same formula, so the error cancels); cross-ctx
  delta increments are amplified, so the warning fires early — conservative in direction.
  Planned fix: KV = full-attention layers×ctx + sliding-window layers×min(ctx, window);
  for gemma3 without an interval key, use the family constant 6 for the layer ratio.
  When fixed, code, this document and contracts change together.
- Measured conversion on the node: on the Turing 22G, f16 full-attention models land
  around 38 MiB per 1000 tok, the same order as the formula; formula values feed the
  budget, measured values feed the delta baseline.

## 2. Delta estimate (primary path while the server runs)

```
estimated usage after change ≈ current measured usage - old KV + new KV
```

The baseline is nvidia-smi measured usage; only the KV change is converted, with no
estimation constants for weights or compute buffers, so while the server runs this is
more accurate than the absolute sum. Substituting the same config must equal the
measured value (enforced by contract tests, ±2 MiB tolerance).

The old KV baseline prefers the measured capacity from /metrics,
`llama_cache_capacity_bytes` (or the `llamacpp:` prefix), `kv_source=measured`; if the
engine lacks `--metrics` or is unreachable, it falls back to computing from architecture
(`kv_source=computed`). Same chain as the laptop's metrics_cache→snapshot→predict.

## 3. Absolute estimate: four-term sum (conservative offline fallback)

```
total = weights×clamp(ngl,0,block_count)/block_count + KV + CUDA_CONTEXT_MIB(320) + COMPUTE_BASE_MIB(200)
```

- Weights are scaled by the GPU-layer ratio (ngl clamped to [0, block_count]); this is an
  approximation. Sharded GGUFs must add sibling shard sizes (the laptop counts a single
  file; the node side improves on this).
- CUDA_CONTEXT_MIB=320 and COMPUTE_BASE_MIB=200 are aligned with the laptop's
  launch_probe.py (compute is a constant, it does not scale with ubatch); the UI must
  label this "absolute estimate, conservative" and never present it as measured.
- Safety margin 128 MiB: an estimate above total-128 is reported as "likely OOM".
  Incident basis: at ctx 122880, KV plus compute buffer crossed the 22G line and OOMed;
  at 102400 about 1.5G remained safe.

## 4. Strata profiles: elastic KV, no static OOM line

- int8 elastic KV measures about 11.3 KiB/token (constant 11571 bytes); full KV at 256K
  is about 2893 MiB.
- KV grows on demand and the expert cache yields automatically (floor around 2117 slots),
  so the static four-term sum does not apply; the panel shows only the full-ctx KV
  ceiling, `risk` is always false, and the panel text explains the yielding mechanism.
- A 207K-context stress test passed (prefill 1319–1476 t/s does not decay with length;
  GDN/QSA linear attention).

## 5. Diff-rewrite semantics (ported from the laptop write_args_file contract)

- Only flags that truly differ from the current effective values are submitted; a noop
  writes nothing and produces no backup.
- Every write carries a `.bak-<timestamp>` backup holding the pre-change original;
  temp file plus atomic move.
- Whitelist plus range validation; unknown flags or out-of-range values return 400;
  arbitrary strings never reach the command.
- llama.cpp profiles: overrides live in `launch-overrides.json` (keyed per profile);
  llama-serve.sh appends them at the very end of the command (llama.cpp arguments are
  last-wins); the base command is untouched. A null value deletes that override and
  returns to the launcher default; it does not delete a base flag.
- Strata profiles: the server edits `args`/`args_written`/`args_derived` in the launch json
  in three-table sync; only `--max-context`/`--kv`/`--prefill`/`--spec` are exposed; without
  sync the next strata launch rolls the change back.
- The Strata port lives on the terminal wrapper (python strata.py serve) process; the
  engine cmdline has no `--port`. Online detection recognizes the wrapper; parameters
  always take the launch json as authority.

## 6. Verification

- `bash scripts/test-unit.sh`: 64 pure-function unit tests (no GPU/model/service; same as
  CI). The KV formula, synthetic GGUF header, whitelist, and noop/backup/three-table-sync
  semantics are all constrained at this layer.
- Demo constants are fixed at the same layer: demo-llama has 32 full-attention layers,
  8 KV heads, 128 dims; under q8_0, KV 6800 MiB at 102400 and baseline 20820 MiB;
  131072 flagged, 114688 safe (demoBudget group).
- `bash scripts/test-contract-demo.sh`: 40 HTTP contract tests run against a temporary
  DEMO_MODE=1 instance, with no GPU, model or live config; CI runs them for real on every
  push. Includes 9 launch/estimate/launch-config cases, 2 Strata console same-origin proxy
  cases, and 2 over-budget-warning and pending-semantics cases. For a live-node rerun use
  `python3 test_api_contract.py` (offline and non-demo cases skip automatically).
- `LLAMA_SERVE_DRYRUN=1 bash ~/bin/llama-serve.sh`: prints the final command without
  starting the model, to confirm the override append position and last-wins.
