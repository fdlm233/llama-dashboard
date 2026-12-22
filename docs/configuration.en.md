# Configuration resolution

中文：[configuration.md](configuration.md)

Resolution order, applied per key: environment variable, then `config.json`, then built-in default.

- `config.json` lives in the process working directory by default; `LLAMA_DASHBOARD_CONFIG`
  can point it at an absolute path.
- On first run, if the file does not exist, the dashboard probes common locations
  (`monitor-config`, the Strata launch json, `/usr/bin/tailscale`) and writes a complete
  config for manual editing; keys it cannot probe get portable defaults.
- All defaults are $HOME-relative or resolved via PATH; no node-specific absolute
  paths remain in the code.
- If parsing fails or the file is not writable, the dashboard falls back to environment
  variables and defaults and explains on stderr; it does not fail silently.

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
lines from the unit and `daemon-reload`.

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

- Two built-in profiles, demo-llama and demo-strata. Simulated snapshots refresh every
  2 seconds; history curves, start/stop and profile switching all work. `/api/status`
  carries `demo:true` and the page shows an orange banner stating the data is simulated;
  simulated data is never presented as measured.
- The over-budget warning can be exercised: demo-llama has 32 full-attention layers,
  8 KV heads, 128 dims, q8_0. At ctx 102400 the KV is 6800 MiB and the measured baseline
  20820 MiB (of 22400 MiB total). Changing ctx to 131072 gives a delta estimate of
  22724 > 22400-128 and the panel turns red; 114688 stays safe. These constants are fixed by unit tests.
- Effective parameters follow the same semantics as a real node: an override stays
  pending until a (simulated) restart merges it into the command line; while the server
  is stopped the estimate falls back to the four-term sum and labels itself conservative.
- Write isolation: writes land only in `demo-launch-overrides.json` / `demo-strata.json`
  in the working directory (backups included). The live monitor-config, launch-overrides
  and Strata config are neither read nor written; the control path touches neither
  systemctl nor Tailscale.
- The model proxy returns fake responses (/health, /metrics, /v1/...); `/strata/` serves
  a notice page (the engine console is not part of the demo).
- CI starts a demo instance via `scripts/test-contract-demo.sh` and runs the 40 HTTP
  contract tests for real, then asserts that writes landed only in the temporary working
  directory (external evidence of the isolation semantics).
