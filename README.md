# LlamaDashboard

[![CI](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml/badge.svg)](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml)

LlamaDashboard 运行在推理节点本机，用于监控 llama.cpp 和 Strata 引擎并管理启动配置。
项目以单个 Java 17 JAR 发布，无第三方依赖，支持 Linux 和 Windows。

它提供实时状态监控、模型档位切换与服务启停、启动参数在线编辑，以及模型 API 同源代理。
保存参数时仅写入变化的 flag，并在写入前备份；预计显存占用超过预算时发出 OOM 警告。
项目不支持集群管理或跨节点调度。

English version: [README.en.md](README.en.md)

## 截图

手机经 Tailscale Serve 访问节点（改 22G 2080 Ti，Strata 256K 档）：

![手机端总览](docs/screenshots/overview.jpg)

桌面浏览器总览，同一 Strata 256K 档（显存占用率为 95%，其中 expert cache 会按设计利用空闲显存，见 `docs/vram-budget.md` §4）：

![桌面端总览](docs/screenshots/desktop.png)

Strata 引擎自带控制台经 `/strata/` 同源代理打开，地址栏仍是看板入口：

![Strata 控制台同源代理](docs/screenshots/strata-console.png)

## 功能

- 实时状态：显存、温度、功耗、吞吐、上下文占用。一个采样线程每 2 秒采集一次，
  状态接口与历史曲线共用同一次采样，历史保留 150 个点。数据只来自所选档位的端点；
  端点不可达时显示离线，不会改用其他端口。
- 档位：`monitor-config.json` 定义每个档位的 `url`、模型、日志、启动器，按 mtime 热重载。
  网页可切换档位并启停服务：Linux 通过 `systemd --user`，Windows 通过 PowerShell
  进程表定位 `llama-server.exe` 后用 `taskkill` 停止。
- 启动配置：总览展示进程命令行、GGUF 元数据、`/metrics` 实测 KV。改参前给显存预估：
  服务运行时以实测占用为基准，只换算 KV 的变化量；服务停止时按权重（按 GPU 层数比例折算）、
  KV、CUDA 上下文、计算缓冲四项求和，并标明偏保守。预估超过总量减 128 MiB 时提示很可能 OOM。
- 差量写盘：只写与生效值不同的 flag，值相同不写盘。写盘先备份（`.bak-时间戳`），
  再写入临时文件，并通过原子移动替换原文件。flag 过白名单与值域校验，未知 flag 返回 400。
- 同源代理：`/v1/`、`/health`、`/metrics` 等透传到当前档位；Strata 控制台走 `/strata/`
  前缀，相对路径资源剥前缀转发。手机或外部客户端可通过同一个 Tailscale Serve 入口访问上述功能。
- 演示模式：`DEMO_MODE=1` 用模拟快照跑完整面板，包括超预算警告与差量改写；
  写盘只落 `demo-*.json`，页面以横幅说明数据为模拟。
- 安全：读接口匿名，写接口要 `X-Control-Token`。令牌首次运行自动生成，
  在 POSIX 文件系统上权限设为 0600。默认只绑 127.0.0.1；局域网或 tailnet 暴露要在配置里显式写 bind 地址。

## 快速上手

需要 JDK 17+ 与 `python3`（启动器用它解析 override），Linux 与 Windows 均支持。
没有显卡时用演示模式。

```bash
bash build.sh                          # 构建 build/llama-dashboard.jar
mkdir -p ~/.config/llama-dashboard
cp monitor-config.example.json ~/.config/llama-dashboard/monitor-config.json
# ↑ 按自己机器改:GGUF 模型路径、日志路径、启动器路径、url
java -jar build/llama-dashboard.jar    # 首次运行自动生成 config.json 与控制令牌
```

打开 `http://127.0.0.1:8090`，控制令牌在工作目录 `control-token.txt`。
没有显卡或模型：`DEMO_MODE=1 java -jar build/llama-dashboard.jar`，
把 `ctx` 改到 131072 可以看到超预算警告。

平台差异：Linux 通过 `systemd --user` 启停服务、读 `/proc` 取进程命令行；Windows 通过
PowerShell 进程表定位 `llama-server.exe`、用 `taskkill` 停止、用 `pythonw` 拉起启动器，
内存与 CPU 取自 JVM MXBean。Windows 没有 `/proc`，启动配置面板无法展示 llama 档的生效命令行，
Strata 档参数仍从 launch json 读；除上述差异外，两个平台的使用方式相同。

- 配置解析顺序（环境变量 > config.json > 默认值，首次运行自动探测生成）：
  [docs/configuration.md](docs/configuration.md)
- 启动器模板 [scripts/llama-serve.sh](scripts/llama-serve.sh)：复制到 `~/bin/llama-serve.sh`，
  路径全部可用环境变量覆盖；`LLAMA_SERVE_DRYRUN=1` 打印最终命令而不拉起模型。
- 显存公式与实测依据，含一次真实 OOM 事故复盘：[docs/vram-budget.md](docs/vram-budget.md)

`systemd --user` 常驻示例：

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

## 验证

```bash
bash scripts/test-unit.sh          # 64 项纯函数单测,无需 GPU/模型/服务
bash scripts/test-contract-demo.sh # 40 项 HTTP 契约测试,直接在演示实例上运行,无需 GPU
python3 test_api_contract.py       # 同 40 项契约对真机复跑,离线和非演示场景的测试用例会自动跳过
```

单测覆盖：KV 公式与量化位宽、合成 GGUF 头解析与维度回退链、分片体积求和、
白名单与值域、差量 noop 不写盘、备份等于改动前原文、Strata 三表同步、配置解析顺序。

契约覆盖：字段名/类型/范围、端点防回退、单采样器语义、无令牌 401、KV 单调性、
相同配置下差分预估值与实测值的差值在 ±2 MiB 以内、noop 不写盘、白名单拒写。
CI 在无 GPU 的 runner 上运行这两层，契约层对着演示实例运行。

改显存公式时，代码、`docs/vram-budget.md`、契约测试三处一起改。

## 架构

```
浏览器（手机或桌面） ── HTTP ──> LlamaDashboard（单 jar，零依赖）
                              ├─ LiveView 单采样器（2 秒） → Snapshot → HistoryStore（150 点）
                              ├─ Profiles 档位注册表（mtime 热重载）
                              ├─ LaunchProbe：进程命令行 + GGUF 头 + /metrics → 预算/差量改写
                              ├─ 控制接口：X-Control-Token + 忙锁 + systemd --user / taskkill
                              └─ 同源代理 → llama-server / Strata 引擎
```

## Roadmap

- [x] 纯函数单测 + HTTP 契约（在演示实例上真实运行，无需 GPU）+ GitHub Actions CI
- [x] 无 GPU 演示模式（模拟快照跑完整面板，可体验超预算警告）
- [ ] 滑窗注意力 KV 口径（gemma3 族容量行高估，见 `docs/vram-budget.md` 已知缺口）
- [ ] 笔记本轻量模型路由层：本地小模型应答 + 按需唤醒大节点（控制 API 已实现）
- [ ] 多节点状态聚合（只读轮询各节点 `/api/status`，网格卡片；依赖路由层，暂缓）
- [ ] 英文文档（README.en.md 已校对，docs/ 仍中文）

## 状态

自用开发，在真实节点（至强 E5、改 22G 2080 Ti、Strata 引擎）上日常使用。
接口行为和显存公式已有单元测试与契约测试覆盖，事故复盘见 docs。Issue 与 PR 欢迎。
采用 MIT 许可证，见 LICENSE。
