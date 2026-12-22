# LlamaDashboard

[![CI](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml/badge.svg)](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml)

LlamaDashboard 是跑在推理节点本机的监控与启动配置控制面,服务 llama.cpp 与 Strata 引擎。
一个 Java 17 jar,零第三方依赖,Linux 与 Windows 都能跑。

它做四件事:看实时状态;切换模型档位并启停服务;在线改启动参数,写盘前先算显存预算;
把模型 API 同源代理出去,让手机只需要一个入口。改参数只写变化的 flag,写盘前备份,
预估超预算时给出 OOM 警告。它不做集群管理,也不做跨节点调度。

*A single-jar, zero-dependency control plane for llama.cpp/Strata on one Linux or
Windows node: live monitoring, profile switching, VRAM-budgeted launch-config edits
with diff-only writes and backups.*

English version: [README.en.md](README.en.md)

## 截图

手机经 Tailscale Serve 访问节点(改 22G 2080 Ti,Strata 256K 档):

![手机端总览](docs/screenshots/overview.jpg)

桌面浏览器总览,同一 Strata 256K 档(95% 显存是 expert cache 按设计占满空闲显存,见 docs/vram-budget.md §4):

![桌面端总览](docs/screenshots/desktop.png)

Strata 引擎自带控制台经 `/strata/` 同源代理打开,地址栏仍是看板入口:

![Strata 控制台同源代理](docs/screenshots/strata-console.png)

## 功能

- 实时状态:显存、温度、功耗、吞吐、上下文占用。一个采样线程每 2s 采一次,
  状态接口与历史曲线共用同一次采样,历史保留 150 个点。数据只来自所选档位的端点;
  端点不可达时显示离线,不回退到其他端口。
- 档位:`monitor-config.json` 定义每个档位的 url、模型、日志、启动器,按 mtime 热重载。
  网页切换档位、启停服务:Linux 走 systemd --user,Windows 走 PowerShell 进程表加 taskkill。
- 启动配置:总览展示进程命令行、GGUF 元数据、/metrics 实测 KV。改参前给显存预估:
  在线以实测占用为基准,只换算 KV 的变化量;离线按权重(乘 GPU 层比)、KV、CUDA 上下文、
  计算缓冲四项求和,并标明偏保守。预估超过总量减 128MiB 时提示很可能 OOM。
- 差量写盘:只写与生效值不同的 flag,值相同不写盘。写盘先备份(`.bak-时间戳`),
  再临时文件加原子 move。flag 过白名单与值域校验,未知 flag 返回 400。
- 同源代理:`/v1/`、`/health`、`/metrics` 等透传到当前档位;Strata 控制台走 `/strata/`
  前缀,相对路径资源剥前缀转发。手机或外网经 Tailscale Serve 一个入口访问全部功能。
- 演示模式:`DEMO_MODE=1` 用模拟快照跑完整面板,包括预算闸门与差量改写;
  写盘只落 `demo-*.json`,页面挂横幅说明数据为模拟。
- 安全:读接口匿名,写接口要 `X-Control-Token`。令牌首次运行自动生成,权限 600。
  默认只绑 127.0.0.1;局域网或 tailnet 暴露要在配置里显式写 bind 地址。

## 快速上手

需要 JDK 17+ 与 python3(启动器用它解析 override),Linux 与 Windows 均支持。
没有显卡时用演示模式。

```bash
bash build.sh                          # 构建 build/llama-dashboard.jar
mkdir -p ~/.config/llama-dashboard
cp monitor-config.example.json ~/.config/llama-dashboard/monitor-config.json
# ↑ 按自己机器改:模型 gguf 路径、日志路径、启动器路径、url
java -jar build/llama-dashboard.jar    # 首次运行自动生成 config.json 与控制令牌
```

打开 `http://127.0.0.1:8090`,控制令牌在工作目录 `control-token.txt`。
没有显卡或模型:`DEMO_MODE=1 java -jar build/llama-dashboard.jar`,
把 ctx 改到 131072 可以看到预算闸门报警。

平台差异:Linux 经 systemd --user 启停、读 /proc 取进程命令行;Windows 经
PowerShell 进程表定位 llama-server.exe、taskkill 停止、pythonw 拉起启动器,
内存与 CPU 走 JVM MXBean。Windows 没有 /proc,启动配置面板的 llama 生效命令行
一览为空,Strata 档参数仍从 launch json 读;其余功能两平台同口径。

- 配置解析顺序(环境变量 > config.json > 默认值,首次运行自动探测生成):
  [docs/configuration.md](docs/configuration.md)
- 启动器模板 [scripts/llama-serve.sh](scripts/llama-serve.sh):复制到 `~/bin/llama-serve.sh`,
  路径全部可用环境变量覆盖;`LLAMA_SERVE_DRYRUN=1` 打印最终命令而不拉起模型。
- 显存公式与工程结论,含一次真实 OOM 事故复盘:[docs/vram-budget.md](docs/vram-budget.md)

systemd --user 常驻示例:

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
bash scripts/test-unit.sh          # 64 条纯函数单测,无 GPU/模型/服务即可跑
bash scripts/test-contract-demo.sh # 40 条 HTTP 契约,跑在演示实例上,无 GPU 真跑
python3 test_api_contract.py       # 同 40 条契约对真机复跑,离线/非演示条自动跳过
```

单测覆盖:KV 公式与量化位宽、合成 GGUF 头解析与维度回退链、分片体积求和、
白名单与值域、差量 noop 不写盘、备份等于改动前原文、Strata 三表同步、配置解析顺序。

契约覆盖:字段名/类型/范围、端点防回退、单采样器语义、无令牌 401、KV 单调性、
同配置差分预估与实测相差 ±2MiB 以内、noop 不写盘、白名单拒写。
CI 在无 GPU 的 runner 上跑这两层,契约层对着演示实例跑。

改显存公式时,代码、docs/vram-budget.md、契约测试三处一起改。

## 架构

```
浏览器(手机或桌面) ── HTTP ──> LlamaDashboard(单 jar, 零依赖)
                              ├─ LiveView 单采样器(2s) → Snapshot → HistoryStore(150 点)
                              ├─ Profiles 档位注册表(mtime 热重载)
                              ├─ LaunchProbe: 进程命令行 + GGUF 头 + /metrics → 预算/差量改写
                              ├─ 控制面: X-Control-Token + 忙锁 + systemd --user / taskkill
                              └─ 同源代理 → llama-server / Strata 引擎
```

## Roadmap

- [x] 纯函数单测 + HTTP 契约(演示实例无 GPU 真跑)+ GitHub Actions CI
- [x] 无 GPU 演示模式(模拟快照跑完整面板,可体验预算闸门)
- [ ] 滑窗注意力 KV 口径(gemma3 族容量行高估,见 docs/vram-budget.md 已知缺口)
- [ ] 笔记本轻量模型路由层:本地小模型应答 + 按需唤醒大节点(控制 API 已就位)
- [ ] 多节点大屏聚合(只读轮询各节点 /api/status,网格卡片;依赖路由层,挂起中)
- [ ] 英文文档(README.en.md 待校对,docs/ 仍中文)

## 状态

自用开发,在真实节点(至强 E5、改 22G 2080 Ti、Strata 引擎)上日常使用。
接口与公式由测试锁定,事故复盘见 docs。Issue 与 PR 欢迎。许可证 MIT,见 LICENSE。
