# 显存预算与启动参数改写：公式与约定

English: [vram-budget.en.md](vram-budget.en.md)

看板「启动配置」面板（/api/launch、/api/launch/estimate、/api/launch-config）背后的
公式与常量。改公式时，代码、本文、契约测试三处一起改。

## 1. KV 容量公式（llama.cpp）

```
产生 KV 的层数 = block_count / full_attention_interval   (向下取整;无 interval 键=全部层)
每 token 元素数 = 层数 × head_count_kv × (key_length + value_length)
每 token 字节  = 元素数 × 每元素字节(f16=2, q8_0=1.0625, q4_0=0.5625, q4_1=0.625)
KV MiB        = 每 token 字节 × ctx / 1048576
```

- 量化字节含 ggml 块 scale 开销：q8_0=34/32、q4_0=18/32、q4_1=20/32，不是裸位宽。
  注意：笔记本 launch_probe.py 的 BYTES_PER_ELEMENT 把 q4_1 写成 0.5625 是笔误
  （block_q4_1 实为 20 字节/32 元素），节点侧保留正确值 0.625，不跟随。
- 维度回退链与笔记本 gguf_meta 对齐：block_count←num_hidden_layers；
  interval←attention.full_attention_interval/linear_num_attention_layers；
  head_count_kv 缺省取 head_count；key_length←head_dim←embedding_length/head_count；
  value_length 缺省取 key_length。
- 混合注意力模型（Qwen3.5/3.8 系）只有每 interval 层一层全注意力产生 KV，
  按总层数算会高估数倍——这是笔记本控制台实测踩出来的。
- 已知缺口（暂不修）：滑窗注意力模型（gemma3 族，GGUF 有 sliding_window 键、
  每 6 层 1 层全注意力）当前仍按全层算 KV，容量行高估约 6 倍；同配置差分自洽
  （新旧公式相同，误差相消），跨 ctx 差分增量被放大，报警偏早、方向保守。
  修法预案：KV = 全注意力层×ctx + 滑窗层×min(ctx, window)，gemma3 族无 interval
  键时按家族常量 6 取层比；修时代码/本文/契约三者同步。
- 节点实测换算率：Turing 22G 上 f16 全注意力模型 ≈38 MiB/1000 tok 量级，
  与公式同数量级；公式值用于预算，实测值用于差分基准。

## 2. 差分预估（服务运行时主路径）

```
改后占用 ≈ 当前实测占用 - 旧 KV + 新 KV
```

以 nvidia-smi 实测为基准，只换算 KV 变化，不依赖权重/计算缓冲的任何估算常量，
因此服务运行时它比绝对预估准。同配置代入必须等于实测（契约测试强制，±2 MiB 容差）。

旧 KV 基准优先取 /metrics 的 `llama_cache_capacity_bytes`（或 `llamacpp:` 前缀）
实测容量，kv_source=measured；引擎没开 --metrics 或不可达时回退按架构算
（kv_source=computed）。与笔记本 metrics_cache→snapshot→predict 链一致。

## 3. 绝对预估：四项求和（离线保守回退）

```
total = 权重×clamp(ngl,0,block_count)/block_count + KV + CUDA_CONTEXT_MIB(320) + COMPUTE_BASE_MIB(200)
```

- 权重按 GPU 层比例折算（ngl 钳制到 [0, block_count]），是近似；
  分片 GGUF 必须把兄弟分片体积一起加（笔记本只算单文件，节点侧增强）。
- CUDA_CONTEXT_MIB=320、COMPUTE_BASE_MIB=200 已与笔记本 launch_probe.py 对齐
  （compute 是常量，不随 ubatch 缩放）；界面必须标明"绝对预估·偏保守"，不允许冒充实测。
- 安全余量 128 MiB：预估 > 总量-128 即判"很可能 OOM"。
  事故依据：ctx 122880 时 KV+计算缓冲越过 22G 红线 OOM；102400 余约 1.5G 安全。

## 4. Strata 档：弹性 KV，没有静态 OOM 线

- int8 弹性 KV 实测 ≈11.3 KiB/token（常量 11571 字节），256K 满 KV ≈2893 MiB。
- KV 按需增长，expert cache 自动让位（下限约 2117 slots），故不套用静态四项求和；
  面板只给"满 ctx KV 上限"，risk 恒 false，文案写明让位机制。
- 207K 上下文压测通过（prefill 1319–1476 t/s 不随长度衰减，GDN/QSA 线性注意力）。

## 5. 差量改写语义（移植自笔记本 write_args_file 契约）

- 只提交与当前生效值真正不同的 flag；noop 不写盘、不产备份。
- 写盘必带 `.bak-<时间戳>` 备份，备份是改动前原文；临时文件+原子移动。
- 白名单+值域校验，未知 flag/超范围一律 400，绝不把任意字符串塞进命令。
- llama.cpp 档：override 存 `launch-overrides.json`（按档位分键），
  llama-serve.sh 追加到命令最末（llama.cpp 参数 last-wins），基础命令一字不动；
  值为 null 表示删除该 override 回到 launcher 默认，不是删基础 flag。
- Strata 档：服务端改 launch json 的 args/args_written/args_derived 三表同步，
  只开放 --max-context/--kv/--prefill/--spec；不同步会被下次 strata launch 回滚。
- Strata 端口在 terminal wrapper（python strata.py serve）进程上，引擎 cmdline
  没有 --port；在线判定认 wrapper，参数一律以 launch json 为权威。

## 6. 验证

- `bash scripts/test-unit.sh`：64 项纯函数单测（无 GPU/模型/服务，CI 同款）；
  KV 公式、GGUF 合成头、白名单、noop/备份/三表同步语义都在这一层约束。
- 演示模式常量同层固定：demo-llama 32 层全注意力/8 KV 头/128 维，q8_0 下
  KV 6800 MiB@102400、基准 20820 MiB；131072 判险、114688 安全（demoBudget 组）。
- `bash scripts/test-contract-demo.sh`：40 项 HTTP 契约测试运行在 DEMO_MODE=1 临时实例上，
  无 GPU/模型/现网配置，CI 每次 push 真实运行；含 launch/estimate/launch-config 9 项、
  Strata 控制台同源代理 2 项、超预算警告与 pending 语义 2 项。
  真机复跑用 `python3 test_api_contract.py`（离线和非演示场景的测试用例会自动跳过）。
- `LLAMA_SERVE_DRYRUN=1 bash ~/bin/llama-serve.sh`：打印最终命令不拉起模型，
  用于确认 override 追加位置与 last-wins。
