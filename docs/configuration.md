# 配置读取机制

解析顺序(每个键独立):**环境变量 > config.json > 内置默认值**。

- config.json 默认在进程工作目录,可用 `LLAMA_DASHBOARD_CONFIG` 指定绝对路径。
- 首次运行文件不存在时,自动探测常见位置(monitor-config、strata launch json、
  /usr/bin/tailscale)并生成一份**完整**配置供手改;探不到的键用可移植默认值。
- 默认值全部 $HOME 相对或走 PATH,代码里不再有节点专属绝对路径。
- 解析失败/不可写时回退环境变量与默认值,并在 stderr 说明,不静默。

## 键表(Config.java DEFAULTS)

| 键 | 环境变量 | 默认值 |
|---|---|---|
| dashboard_port | DASHBOARD_PORT | 8090 |
| dashboard_bind | DASHBOARD_BIND | 127.0.0.1(逗号分隔可多地址) |
| serve_https_port | SERVE_HTTPS_PORT | 8443 |
| llama_service | LLAMA_SERVICE | llama-server(systemd --user 单元名) |
| monitor_config | MONITOR_CONFIG | ~/.config/llama-dashboard/monitor-config.json |
| selection_file | LLAMA_SELECTION_FILE | profile-selection.txt(工作目录相对) |
| control_token_file | CONTROL_TOKEN_FILE | control-token.txt(工作目录相对) |
| launch_overrides | LAUNCH_OVERRIDES | ~/.config/llama-dashboard/launch-overrides.json |
| strata_config | STRATA_CONFIG | ~/.local/state/strata/launch/balanced-128k.json |
| tailscale_cli | TAILSCALE_CLI | tailscale(PATH 查找) |

环境变量优先意味着现有 systemd unit 里的 Environment= 行不用改;
想让 config.json 成为唯一权威,删掉 unit 里对应行再 daemon-reload 即可。

## 启动器脚本(scripts/llama-serve.sh)

部署到 ~/bin/llama-serve.sh。路径同样全部可覆盖,默认 $HOME 相对:

| 环境变量 | 默认值 |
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
| LLAMA_SERVE_DRYRUN | 0(=1 打印最终命令不拉起模型) |

改配置后验证:`LLAMA_SERVE_DRYRUN=1 bash ~/bin/llama-serve.sh` 看最终命令;
看板侧 `python3 test_api_contract.py`(需服务在跑)。
