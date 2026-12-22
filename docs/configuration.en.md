# Configuration resolution

中文：[configuration.md](configuration.md)

Resolution order, applied per key: environment variable, then `config.json`, then built-in default.

- `config.json` lives in the process working directory by default; `LLAMA_DASHBOARD_CONFIG`
  can point it at an absolute path.
- On first run, if the file does not exist, the dashboard probes common locations
  (`monitor-config`, the Strata launch json, `/usr/bin/tailscale`) and writes a complete
  config for manual editing; keys whose values cannot be detected receive fallback defaults.
- All path defaults are $HOME-relative or resolved through PATH; no node-specific
  absolute paths remain in the code.
- If parsing fails, the dashboard falls back to environment variables and defaults. If
  the first-run config cannot be written, only persistence fails: the process keeps the
  generated in-memory values (defaults plus detected locations). Both cases write an
  explanation to stderr.

## Key table (Config.java DEFAULTS)

| Key | Environment variable | Default |
|---|---|---|
| dashboard_port | DASHBOARD_PORT | 8090 |
| dashboard_bind | DASHBOARD_BIND | 127.0.0.1 (comma-separated for multiple addresses) |
| serve_https_port | SERVE_HTTPS_PORT | 8443 |
| llama_service | LLAMA_SERVICE | llama-server (systemd --user unit name; Linux only, Windows manages the process directly and ignores this key) |
| monitor_config | MONITOR_CONFIG | ~/.config/llama-dashboard/monitor-config.json |
| selection_file | LLAMA_SELECTION_FILE | profile-selection.txt (relative to the working directory) |
| control_token_file | CONTROL_TOKEN_FILE | control-token.txt (relative to the working directory) |
| launch_overrides | LAUNCH_OVERRIDES | ~/.config/llama-dashboard/launch-overrides.json |
| strata_config | STRATA_CONFIG | ~/.local/state/strata/launch/balanced-128k.json |
| tailscale_cli | TAILSCALE_CLI | tailscale (looked up on PATH) |
| demo_mode | DEMO_MODE | false (=1/true enables the GPU-less demo) |

Environment variables taking precedence means existing `Environment=` lines in a systemd
unit need no change; to make `config.json` the single authority, delete the corresponding
lines from the unit, run `systemctl --user daemon-reload`, then restart the dashboard
service.

## Launcher script (scripts/llama-serve.sh)

Deploy to `~/bin/llama-serve.sh`. Every path is overridable the same way; defaults are
$HOME-relative:

| Environment variable | Default |
|---|---|
| LLAMA_WORKSPACE | ~/workspace |
| LLAMA_MODEL_DIR | $LLAMA_WORKSPACE/models |
| LLAMA_BIN | $LLAMA_WORKSPACE/llama.cpp/build-novmm-595/bin/llama-server |
| LLAMA_CUDA_LIB | $LLAMA_WORKSPACE/cuda-12.9-p/targets/x86_64-linux/lib |
| LLAMA_PROFILE_SELECTION | ~/llama-dashboard/profile-selection.txt |
| LLAMA_DEFAULT_PROFILE | qwen3.8-27b |
| LLAMA_HOST / LLAMA_PORT | 127.0.0.1 / 8080 |
| STRATA_BIN | ~/.local/bin/strata |
| STRATA_PROFILE | ~/.local/state/strata/launch/balanced-128k.json |
| LAUNCH_OVERRIDES | ~/.config/llama-dashboard/launch-overrides.json |
| LLAMA_SERVE_DRYRUN | 0 (=1 prints the final command without starting the model) |

After changing config, verify: `LLAMA_SERVE_DRYRUN=1 bash ~/bin/llama-serve.sh` shows the
final command; on the dashboard side run `python3 test_api_contract.py` (requires the
service to be running).

## GPU-less demo mode (demo_mode)

`DEMO_MODE=1 java -jar build/llama-dashboard.jar` runs the full panel on a machine
without a GPU or a model:

- The demo provides two built-in profiles: `demo-llama` and `demo-strata`. Simulated
  snapshots refresh every 2 seconds; history curves, start/stop and profile switching all
  work. `/api/status` carries `demo:true` and the page shows an orange banner stating the
  data is simulated; simulated data is never presented as measured.
- To trigger the over-budget warning: `demo-llama` uses 32 full-attention layers, 8 KV
  heads, a head dimension of 128, and `q8_0` KV quantization. At `ctx=102400`, the
  simulated KV cache uses 6800 MiB, and the simulated baseline is 20820 MiB out of
  22400 MiB. Setting `ctx=131072` produces an estimated total of 22724 MiB, above the
  warning threshold of 22272 MiB (`22400 - 128`), so the panel turns red. At `ctx=114688`,
  the estimate is 21636 MiB and remains below the threshold. Unit tests verify these
  calculations.
- Effective parameters follow the same semantics as a real node: an override stays
  pending until a (simulated) restart merges it into the command line; while the server
  is stopped the estimate falls back to the four-term sum and is labeled conservative.
- Write isolation: writes land only in `demo-launch-overrides.json` / `demo-strata.json`
  in the working directory (backups included). The live monitor-config, launch-overrides
  and Strata config are neither read nor written; the control path does not invoke
  systemctl or Tailscale.
- The model proxy returns fake responses (/health, /metrics, /v1/...); `/strata/` serves
  a notice page (the engine console is not part of the demo).
- CI starts a demo instance via `scripts/test-contract-demo.sh`, runs the 40 HTTP
  contract tests against it, and afterwards verifies that all writes are confined to the
  temporary working directory.
