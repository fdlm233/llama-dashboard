# LlamaDashboard

[![CI](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml/badge.svg)](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml)

LlamaDashboard provides a web interface for monitoring llama.cpp and Strata,
switching model profiles, editing launch settings, and proxying the model API on a
single inference node. It is distributed as a single Java 17 JAR with no third-party
dependencies and runs on Linux and Windows.

Launch edits write only the flags that actually changed, back up the file before
writing, and warn when the estimated VRAM usage crosses the budget. The scope is one
node: LlamaDashboard does not manage clusters or schedule work across nodes.

*Chinese version: [README.md](README.md)*

## Screenshots

Phone view of the node over Tailscale Serve (modded 22G 2080 Ti, Strata 256K profile):

![Phone overview](docs/screenshots/overview.jpg)

Desktop overview, same Strata 256K profile (the 95% VRAM usage reflects the expert
cache intentionally occupying available VRAM; see `docs/vram-budget.en.md` §4):

![Desktop overview](docs/screenshots/desktop.png)

The Strata engine's own console opened through the `/strata/` same-origin proxy; the
address bar stays on the dashboard entry:

![Strata console via same-origin proxy](docs/screenshots/strata-console.png)

## Features

- Live status: a single sampler thread collects metrics every 2 seconds. The status
  endpoint and the history curves read that same sample, and history keeps the last
  150 points. All readings come from the selected profile's endpoint; if that endpoint
  is unreachable, the panel shows offline instead of substituting another port.
- Profiles: `monitor-config.json` defines each profile's `url`, model, `log` and
  `launcher`, and is reloaded when its mtime changes. The web page switches profiles
  and starts/stops the service: on Linux through `systemd --user`, on Windows by
  locating `llama-server.exe` in the PowerShell process table and stopping it with
  `taskkill`.
- Launch config: the overview shows the process command line, GGUF metadata and the
  measured KV size from `/metrics`. Before saving an edit, LlamaDashboard estimates
  VRAM usage. When the server is running, it takes the measured occupancy as the
  baseline and adjusts only for the KV change; when it is not, it sums four terms —
  weights scaled by the GPU-layer ratio, KV, CUDA context and compute buffer — and
  labels the result conservative. If the estimate exceeds total VRAM minus 128 MiB,
  the panel reports a likely OOM.
- Diff-only writes: only flags whose values differ from the effective ones are
  written; submitting unchanged values writes nothing. Each write first saves a
  `.bak-<timestamp>` backup of the original file, then replaces it via a temp file and
  an atomic move. Flags are checked against a whitelist and value ranges, and an
  unknown flag is rejected with 400.
- Same-origin proxy: `/v1/`, `/health`, `/metrics` and similar paths are forwarded to
  the current profile. The Strata console is served under the `/strata/` prefix, with
  relative asset paths forwarded after stripping the prefix. Clients can access the
  dashboard, model API, and Strata console through a single Tailscale Serve endpoint.
- Demo mode: `DEMO_MODE=1` runs the full panel on simulated snapshots, including the
  over-budget warning and diff rewriting. Writes land only in `demo-*.json`, and a banner
  states that the data is simulated.
- Security: read endpoints are anonymous; write endpoints require `X-Control-Token`.
  The token is generated on first run, and on POSIX filesystems its permissions are
  tightened to 0600. The default bind address is 127.0.0.1; exposing the dashboard on
  LAN or tailnet requires an explicit bind address in config.

## Quick start

Requires JDK 17+ and `python3` (the launcher uses it to parse overrides); Linux and
Windows are both supported. Without a GPU, use demo mode.

```bash
bash build.sh                          # builds build/llama-dashboard.jar
mkdir -p ~/.config/llama-dashboard
cp monitor-config.example.json ~/.config/llama-dashboard/monitor-config.json
# edit for your machine: model gguf path, log path, launcher path, url
java -jar build/llama-dashboard.jar    # first run generates config.json and the control token
```

Open `http://127.0.0.1:8090`; the control token is in `control-token.txt` in the
working directory. No GPU or model: `DEMO_MODE=1 java -jar build/llama-dashboard.jar`;
set ctx to 131072 to see the over-budget warning fire.

Platform differences: Linux starts and stops the service through `systemd --user`
and reads process command lines from `/proc`. Windows locates `llama-server.exe`
through the PowerShell process table, stops it with `taskkill`, and starts the
launcher with `pythonw`; RAM and CPU figures come from JVM MXBeans. Because Windows
has no `/proc`, the launch-config panel cannot show the effective command line for
llama profiles; Strata profile parameters still come from the launch json.
Monitoring, the VRAM budget, the proxy and demo mode share the same implementation on
both platforms.

- Config resolution order (env > config.json > defaults, auto-detected on first run):
  [docs/configuration.en.md](docs/configuration.en.md)
- Launcher template [scripts/llama-serve.sh](scripts/llama-serve.sh): copy to
  `~/bin/llama-serve.sh`; every path overridable by env; `LLAMA_SERVE_DRYRUN=1` prints
  the final command without starting the model.
- VRAM formulas and the measurements behind them, including a real OOM postmortem:
  [docs/vram-budget.en.md](docs/vram-budget.en.md)

systemd --user unit example:

```ini
[Unit]
Description=LlamaDashboard
After=network-online.target

[Service]
WorkingDirectory=%h/llama-dashboard
ExecStart=/usr/bin/java -Djava.awt.headless=true -jar %h/llama-dashboard/llama-dashboard.jar
Restart=on-failure

[Install]
WantedBy=default.target
```

## Verification

```bash
bash scripts/test-unit.sh          # 64 pure-function unit tests, no GPU/model/service needed
bash scripts/test-contract-demo.sh # 40 HTTP contracts against a demo instance, no GPU needed
python3 test_api_contract.py       # same 40 contracts against a live node; offline/non-demo cases skip
```

Unit coverage: KV formula and quantization widths, synthetic GGUF header parsing and
the dimension fallback chain, shard size summing, whitelist and ranges, diff noop
writes nothing, backup equals the pre-image, Strata three-table sync, config
resolution order.

Contract coverage: field names/types/ranges, endpoint fallback prevention,
single-sampler semantics, 401 without token, KV monotonicity, same-config delta
estimate within ±2 MiB of the measured value, noop writes nothing, whitelist rejects.
CI runs both layers on a GPU-less runner; the contract layer runs against the demo
instance.

When changing a VRAM formula, change the code, `docs/vram-budget.en.md` and the contract
tests together.

## Architecture

```
browser (phone or desktop) ── HTTP ──> LlamaDashboard (single jar, zero deps)
                              ├─ LiveView single sampler (2s) → Snapshot → HistoryStore (150 points)
                              ├─ Profiles registry (mtime hot reload)
                              ├─ LaunchProbe: process cmdline + GGUF header + /metrics → budget / diff rewrite
                              ├─ Control plane: X-Control-Token + busy lock + systemd --user / taskkill
                              └─ Same-origin proxy → llama-server / Strata engine
```

## Roadmap

- [x] Pure-function unit tests + HTTP contracts (real run on a GPU-less demo instance) + GitHub Actions CI
- [x] GPU-less demo mode (full panel on simulated snapshots, including a working VRAM-budget warning)
- [ ] Sliding-window KV accounting (gemma3 family capacity row overestimates; known gap in docs/vram-budget.en.md)
- [ ] Laptop lightweight router layer: local small model answers + wake the big node on demand (control API already in place)
- [ ] Multi-node wall aggregation (read-only polling of each node's /api/status, grid cards; depends on the router layer, on hold)
- [ ] English docs (README and configuration/VRAM docs bilingual; tutorial still Chinese)

## Status

Personal daily driver on a real node (Xeon E5, modded 22G 2080 Ti, Strata engine).
Interfaces and formulas are covered by unit and contract tests; the incident
postmortem is in docs. Issues and PRs welcome. MIT license, see LICENSE.
