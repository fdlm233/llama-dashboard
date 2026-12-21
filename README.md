# LlamaDashboard

[![CI](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml/badge.svg)](https://github.com/fdlm233/llama-dashboard/actions/workflows/ci.yml)

**单节点异构推理引擎的控制面:改参数前先算显存,越线就拦,改盘必备份。**

*A zero-dependency, single-jar control plane for llama.cpp (and heterogeneous engines) on one node:
VRAM-budgeted launch-config editing, measured-baseline estimation, diff-only writes with backups.*

零第三方依赖,Java 17+ 单 jar,手机浏览器优先。监控、档位切换、启停控制、
启动参数在线改写 + 显存预算闸门、同源模型代理,一个进程全包。

## 截图

手机经 Tailscale Serve 访问真实节点(改 22G 2080 Ti + Strata 256K 档):

![手机端总览](docs/screenshots/overview.jpg)

Strata 引擎自带控制台经看板 `/strata/` 同源代理直达(地址栏仍是看板入口,
节点内部回环转发,手机无需额外端口):

![Strata 控制台同源直达](docs/screenshots/strata-console.png)

## 功能

- **实时看板**:显存/温度/功耗/吞吐/上下文占用,单采样器 2s 刷新,历史环形缓冲;
  数据严格来自所选档位的端点,绝不静默回退到别的端口。
- **档位注册表**:`monitor-config.json` 定义多个模型档位(url/模型/日志/启动器),
  mtime 热重载,网页一键切换 + 启停(systemd --user)。
- **启动配置面板**(差异化核心):
  - 生效参数总览(进程命令行 + GGUF 元数据 + /metrics 实测 KV);
  - 改参前实时显存预估:在线用**差分口径**(实测占用 − 旧 KV + 新 KV),
    离线用绝对四笔账(权重×层比 + KV + CUDA 上下文 + 计算缓冲),标明偏保守;
  - 超预算(总量 − 128MiB 安全余量)直接亮红"很可能 OOM";
  - **差量改写**:只写真正变化的 flag,noop 不写盘;写盘必带时间戳备份,
    临时文件 + 原子 move;白名单 + 值域校验,未知 flag 一律 400。
- **同源模型代理**:`/v1/`、`/health`、`/metrics` 等透传到当前档位,
  Strata 控制台经 `/strata/` 前缀代理(相对路径资源剥前缀转发),
  手机/外网经 Tailscale Serve 一个入口全搞定。
- **安全模型**:写操作全部要 `X-Control-Token`;令牌首次运行自动生成(600 权限);
  默认只绑 127.0.0.1,局域网/Tailscale 暴露由配置显式开启。
- **无 GPU 演示模式**:`DEMO_MODE=1` 假快照跑完整面板(含预算闸门与差量改写),
  写盘只落 `demo-*.json`,页面挂横幅标明模拟,不碰现网任何配置。

## 快速上手

需要:JDK 17+、Linux(读 /proc 与 systemd --user)、python3(启动器解析 override 用)。

```bash
bash build.sh                          # 构建 build/llama-dashboard.jar
mkdir -p ~/.config/llama-dashboard
cp monitor-config.example.json ~/.config/llama-dashboard/monitor-config.json
# ↑ 按自己机器改:模型 gguf 路径、日志路径、启动器路径、url
java -jar build/llama-dashboard.jar    # 首次运行自动生成 config.json 与控制令牌
```

打开 `http://127.0.0.1:8090`。控制令牌在工作目录 `control-token.txt`。

没有显卡/模型也想体验?`DEMO_MODE=1 java -jar build/llama-dashboard.jar`
进演示模式:假快照跑完整面板,改 ctx 到 131072 看预算闸门亮红。

- 配置机制(环境变量 > config.json > 默认值,首次自动探测生成):见 [docs/configuration.md](docs/configuration.md)
- 启动器模板:[scripts/llama-serve.sh](scripts/llama-serve.sh),复制到 `~/bin/llama-serve.sh`,
  路径全部可 env 覆盖;`LLAMA_SERVE_DRYRUN=1` 打印最终命令不拉起模型。
- 显存公式与工程结论(含真实 OOM 事故复盘):[docs/vram-budget.md](docs/vram-budget.md)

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
bash scripts/test-unit.sh          # 64 条纯函数单测:无 GPU/模型/服务即可跑(CI 同款)
bash scripts/test-contract-demo.sh # 40 条 HTTP 契约跑在演示实例上:无 GPU 真跑(CI 同款)
python3 test_api_contract.py       # 同 40 条契约对真机复跑(需服务在跑;离线/非演示条自动跳过)
```

单测锁:KV 公式与量化位宽、合成 GGUF 头解析与维度回退链、分片体积求和、
白名单/值域、差量 noop 不写盘、备份是改动前原文、Strata 三表同步、配置解析顺序。

契约锁死:字段/类型/范围、防静默回退(数据必须来自所选端点)、单采样器语义、
鉴权 401、KV 单调性、**同配置差分预估=实测 ±2MiB**、noop 不写盘、白名单拒写。
改公式必须同步改代码、docs/vram-budget.md、契约测试,三者不允许分叉。

## 架构

```
浏览器(手机优先) ── HTTP ──> LlamaDashboard(单 jar, 零依赖)
                              ├─ LiveView 单采样器(2s) → Snapshot → HistoryStore(150 点)
                              ├─ Profiles 档位注册表(mtime 热重载)
                              ├─ LaunchProbe: /proc + GGUF 头 + /metrics → 预算/差量改写
                              ├─ 控制面: X-Control-Token + 忙锁 + systemctl --user
                              └─ 同源代理 → llama-server / Strata 引擎
```

## Roadmap

- [x] 纯函数单测 + HTTP 契约(演示实例无 GPU 真跑)+ GitHub Actions CI
- [x] 无 GPU 演示模式(假快照跑完整面板,可体验预算闸门)
- [ ] 滑窗注意力 KV 口径(gemma3 族容量行高估,见 docs/vram-budget.md 已知缺口)
- [ ] 笔记本轻量模型路由层:本地小模型应答 + 按需唤醒大节点(控制 API 已就位)
- [ ] 多节点大屏聚合(只读轮询各节点 /api/status,网格卡片;**前置:路由层落实**, owner 2026-12-21 决定挂起)
- [ ] 英文文档

## 状态

自用驱动开发,在真实节点(至强 E5 + 改 22G 2080 Ti + Strata 异构引擎)上日常使用。
接口与公式由契约测试锁定;事故沉淀见 docs。Issue/PR 欢迎。
