# 配置读取机制

English: [configuration.en.md](configuration.en.md)

解析顺序（每个键独立）：环境变量 > config.json > 内置默认值。

- config.json 默认在进程工作目录，可用 `LLAMA_DASHBOARD_CONFIG` 指定绝对路径。
- 首次运行文件不存在时，自动探测常见位置（monitor-config、strata launch json、
  /usr/bin/tailscale）并生成一份完整配置供手改；探不到值的键用回退默认值。
- 路径默认值全部 $HOME 相对或走 PATH，代码里不再有节点专属绝对路径。
- 解析失败时回退环境变量与默认值；首次运行配置不可写时只有落盘失败，
  进程仍用内存生成值（默认值+探测结果）。两种情况都在 stderr 说明。

## 键表（Config.java DEFAULTS）

| 键 | 环境变量 | 默认值 |
|---|---|---|
| dashboard_port | DASHBOARD_PORT | 8090 |
| dashboard_bind | DASHBOARD_BIND | 127.0.0.1（逗号分隔可多地址） |
| serve_https_port | SERVE_HTTPS_PORT | 8443 |
| llama_service | LLAMA_SERVICE | llama-server（systemd --user 单元名，仅 Linux；Windows 直管进程不用此键） |
| monitor_config | MONITOR_CONFIG | ~/.config/llama-dashboard/monitor-config.json |
| selection_file | LLAMA_SELECTION_FILE | profile-selection.txt（工作目录相对） |
| control_token_file | CONTROL_TOKEN_FILE | control-token.txt（工作目录相对） |
| launch_overrides | LAUNCH_OVERRIDES | ~/.config/llama-dashboard/launch-overrides.json |
| strata_config | STRATA_CONFIG | ~/.local/state/strata/launch/balanced-128k.json |
| tailscale_cli | TAILSCALE_CLI | tailscale（PATH 查找） |
| demo_mode | DEMO_MODE | false（=1/true 开无 GPU 演示） |

环境变量优先意味着现有 systemd unit 里的 Environment= 行不用改；
想让 config.json 成为唯一权威，删掉 unit 里对应行，运行 `systemctl --user daemon-reload`，
再重启看板服务。

## 启动器脚本（scripts/llama-serve.sh）

部署到 ~/bin/llama-serve.sh。路径同样全部可覆盖，默认 $HOME 相对：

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
| LLAMA_SERVE_DRYRUN | 0（=1 打印最终命令不拉起模型） |

改配置后验证：`LLAMA_SERVE_DRYRUN=1 bash ~/bin/llama-serve.sh` 看最终命令；
看板侧 `python3 test_api_contract.py`（需服务在跑）。

## 无 GPU 演示模式（demo_mode）

`DEMO_MODE=1 java -jar build/llama-dashboard.jar` 即可在无显卡/无模型机器上跑完整面板：

- 演示提供两个内置档位：`demo-llama` 与 `demo-strata`。模拟快照每 2 秒刷新，历史曲线、启停、档位切换全可用；
  `/api/status` 带 `demo:true`，页面顶部以橙色横幅说明数据为模拟，不允许冒充实测。
- 触发超预算警告的方法：`demo-llama` 为 32 层全注意力、8 KV 头、每头维度 128、`q8_0` KV 量化。
  `ctx=102400` 时模拟 KV 6800 MiB，模拟基准 20820 MiB（总量 22400 MiB）；
  改 `ctx=131072` 预估总占用 22724 MiB，高于警告阈值 22272 MiB（`22400 - 128`），面板亮红；
  `ctx=114688` 时预估 21636 MiB，仍低于阈值。单测验证这些数值与计算。
- 生效参数与真机同语义：override 改完是 pending，重启（模拟）才进命令行；
  服务停止时预估退到绝对四项求和并标明偏保守。
- 写盘隔离：只落工作目录 `demo-launch-overrides.json` / `demo-strata.json`（含备份），
  不读不写现网 monitor-config / launch-overrides / Strata 配置；控制接口不调用 systemctl 与 Tailscale。
- 模型代理回假响应（/health、/metrics、/v1/…）；`/strata/` 为提示页（引擎控制台不在演示内）。
- CI 用 `scripts/test-contract-demo.sh` 起演示实例并对它运行 40 项 HTTP 契约测试，
  跑完后验证所有写盘都限于临时工作目录。
