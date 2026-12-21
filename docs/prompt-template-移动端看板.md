# 移动端 LLM 推理看板 · 提示词模板

> 用法：把下面整段贴给编码代理，**先只填第 1 节的表格**，其余内容保持原样。
> 第 2 节之后是锁定规格，代理不得自行改写数值。

---

## 你（代理）的角色

你要实现一个**单机自托管**的本地大模型推理监控看板：后端是一个零第三方依赖的 HTTP 服务，前端是一个移动端优先的单页界面。用户在手机浏览器里打开它，就能看到本机 `llama-server` 的实时状态，并通过命令行启停模型。

**在第 1 节的变量确认完之前，不要写任何代码。** 缺哪个变量就问哪个，不要猜、不要用默认值顶替。

---

## 1. 环境变量（用户填写，共 9 项）

| # | 变量 | 含义 | 示例（CUDA 环境） | 待填 |
| --- | --- | --- | --- | --- |
| V1 | `RUNTIME` | 推理框架 | `llama.cpp b12774` | ______ |
| V2 | `ENDPOINT` | 推理服务的 HTTP 基址 | `http://127.0.0.1:8080` | ______ |
| V3 | `OS` | 操作系统 | `Windows 11` / `Ubuntu 22.04` | ______ |
| V4 | `GPU_VENDOR` | 显卡厂商 | `NVIDIA` / `AMD` / `Apple` | ______ |
| V5 | `GPU_CLI` | 取显存/温度/功耗的命令行及其输出格式 | `nvidia-smi --query-gpu=... --format=csv,noheader,nounits` | ______ |
| V6 | `START_CMD` | 启动模型的完整命令 | `pythonw D:\llama\launch_9b.pyw` | ______ |
| V7 | `STOP_WAY` | 停止方式（按 PID 杀 / 有 shutdown 端点 / 不支持） | 按端口找 PID 后 `taskkill /PID x /F` | ______ |
| V8 | `LOG_PATH` | 推理服务日志文件绝对路径（没有就写"无"） | `D:\llama\server-9b.log` | ______ |
| V9 | `BIND` | 看板自身监听的地址与端口 | `<tailscale-ip>:8090` | ______ |

**关于 V4/V5 的硬事实，必须在实现前实测确认**：llama.cpp 的 HTTP 接口与后端无关（CUDA / ROCm / Vulkan / Metal 完全一致），所以**模型、速度、上下文这些主数据在 AMD 上零改动就能拿到**；只有显存/温度/功耗是厂商绑定的。AMD 显卡在 Windows 上通常没有 `nvidia-smi` 那样开箱可用的 CLI——请先让用户实际运行候选命令并把输出贴回来，取不到就按 3.1 的取值表显示 `—` 并记进 `probeErrors`（另见第 6 节第 12 条），**不要用估算公式编造读数**。

**关于 V7**：`llama-server` 的 HTTP 层是否提供关停端点、该版本是否要求 `--api-key`，都属于版本差异。实现前先向该端点发一次请求确认；确认不了就把启停功能标为"待用户实测"，不要假设它存在。

---

## 2. 技术栈约束（锁定）

- 后端：JDK 17+，仅用 `com.sun.net.httpserver.HttpServer`。**不引入** Maven/Gradle/Spring/Jackson/JUnit。构建必须能用一条 `javac -encoding UTF-8 -d out/production/<模块> src/*.java` 完成。
- 前端：**原生 HTML + CSS + JavaScript，零框架、零 CDN、零构建器**。图标用 Unicode 字符（如 `⚙`），不引图标库。
- 所有源码与页面文本使用 UTF-8；界面文案为简体中文。
- 页面必须是一次请求取回的自包含文件（CSS/JS 内联或同目录静态文件均可，但响应头要求见第 6 节第 8 条）。

---

## 3. 后端接口契约（锁定，字段名不得改）

### 3.1 `GET /api/status` — 免鉴权，**只读内存快照，绝不在请求线程里起进程或探测**

```jsonc
{
  "online": true, "health": "ok", "visionLoaded": false,
  "model": "qwen3.5-9b", "endpoint": "http://127.0.0.1:8080",
  "profile": "8080 · Qwen3.5-9B", "profileModel": "qwen3.5-9b",
  "recognized": true, "logFile": "server-9b.log",
  "sampledAt": 1764921600,
  "contextWindow": 32768, "contextUsedTokens": 4210, "contextUsagePercent": 13,
  "tokensPerSecond": 34.8, "promptTokensPerSecond": 210.5,
  "gpuName": "NVIDIA GeForce RTX 3060 Laptop GPU",
  "gpuMemoryTotalMiB": 6144, "gpuMemoryUsedMiB": 4143,
  "gpuUtilization": 95, "gpuTemperatureC": 68.0, "gpuPowerW": 15.4,
  "cpuPercent": 12.4, "ramUsedMb": 13210, "ramTotalMb": 32566,
  "uptimeSeconds": 3621, "proxyEnabled": true, "probeErrors": []
}
```

数据来源必须是这样分层（这是跨环境可移植的关键）：

| 字段组 | 来源 | 取不到时 |
| --- | --- | --- |
| `online` `health` | `GET {V2}/health` → `status` 字段 | `online=false` |
| `model` `contextWindow` | `GET {V2}/v1/models` → `id`、`n_ctx` | 空串 / 0 |
| `visionLoaded` | `GET {V2}/props` → **`modalities` 数组里是否含 `"image"`** | `false` |
| `contextUsedTokens` | `GET {V2}/slots` → **各槽 `n_past` 之和**（键缺失时该槽退回 `n_prompt_tokens`） | 0 |
| `tokensPerSecond` `promptTokensPerSecond` | `GET {V2}/metrics` → `llamacpp:tokens_predicted_total / tokens_predicted_seconds_total`、`prompt_tokens_total / prompt_seconds_total` | 0 |
| GPU 四项 | `{V5}` | 全部 `-1`，并在 `probeErrors` 记一条 |
| `cpuPercent` `ramUsedMb` `ramTotalMb` | `com.sun.management.OperatingSystemMXBean` 的 `getCpuLoad/getTotalMemorySize/getFreeMemorySize` | 0 |
| `uptimeSeconds` | 推理进程的创建时刻换算（进程按 `--port` 定位，见 3.5） | 0 |
| `sampledAt` | 本轮采样完成的 epoch 秒 | — |

**`visionLoaded` 不要用正则扫全文匹配 `"vision"`**：真实响应里这个键位于 `modalities` 结构内，全文匹配会命中无关同名字段并给出永久错误的答案。必须解析 JSON 后按 `modalities` 判断。

### 3.2 `GET /api/profiles` — 免鉴权，**但不得下发绝对路径**

```jsonc
{ "selected": "8080 · Qwen3.5-9B",
  "profiles": [ { "name": "8080 · Qwen3.5-9B", "model": "qwen3.5-9b",
                  "url": "http://127.0.0.1:8080", "port": "8080",
                  "logName": "server-9b.log",
                  "launcherName": "launch_9b.pyw", "launcherExists": true } ] }
```

只给**文件名**和存在性布尔值，不给 `launcher` / `log` 的绝对路径——这个接口免鉴权，本机路径属于不该外发的信息。

### 3.3 `GET /api/history` — 免鉴权

```jsonc
{ "windowSeconds": 300, "intervalSeconds": 2, "capacity": 150,
  "points": [ { "t": 1764921600, "tps": 34.8, "promptTps": 210.5, "ctxUsed": 4210,
                "vramUsed": 4143, "gpuUtil": 95, "gpuTempC": 68.0, "gpuPowerW": 15.4,
                "cpuPercent": 12.4, "ramUsedMb": 13210 } ] }
```

环形缓冲，容量 150 点（`windowSeconds = capacity × intervalSeconds`，前端不读这三个元数据也要留着，它们是"曲线为什么这么短"的唯一解释）。采样间隔与 3.1 的刷新周期一致（默认 2 秒）。

### 3.4 `GET /api/requests` — 免鉴权

```jsonc
{ "logFile": "server-9b.log", "sourceExists": true,
  "items": [ { "time": "12:34:56", "status": "done",
               "promptTokens": 1840, "completionTokens": 312,
               "decodeTps": 34.2, "promptTps": 480.1,
               "durationMs": 9120, "error": null } ] }
```

从 `{V8}` 指向的日志文件解析，返回**按时间倒序**的最新若干条（前端只渲染前 8 行）。日志里的行首时间通常是"运行时长"而不是墙钟，需要加上推理进程的创建时刻换算（见 3.1 的 `uptimeSeconds` 同源）。`status` 取值限定 `done` / `error` / `cancelled`，前端据此上 `.tag` 颜色。`sourceExists` 为 `false` 时 `items` 为空数组——**不要**因为日志读不到就让整个接口 500。

若 `{V8}` 填"无"，本接口恒返回 `{"logFile":"","sourceExists":false,"items":[]}`，前端请求表显示"未配置日志"。

### 3.5 `POST /api/control` — 需要令牌

请求体 `{"action":"start|stop|restart|switch|proxy_on|proxy_off", "profile":"档位名"}`。响应恒为 200/4xx + `{"ok":bool,"code":string,"message":string}`。

`code` 的取值集合就是启停语义本身，**必须逐条实现**：

| 动作 | 判定顺序 | `code` |
| --- | --- | --- |
| `start` | ① `/health` 返回 ok → 拒绝；② **按进程是否存在**判断该端口有进程 → 拒绝；③ 都没有才启动 | `already_running` / `loading` / `started` |
| `stop` | 找出该端口上**全部**进程并逐个杀；任一失败即中止 | `not_running` / `kill_failed` / `stopped` |
| `restart` | 先 stop（有进程时），失败即中止；成功则等 2 秒再启动 | `kill_failed` / `restarted` |
| `switch` | 档位不存在 → 拒绝；否则选中 → stop → 等 2 秒 → start | `invalid_profile` / `kill_failed` / `switched` |
| `proxy_*` | 调用远程访问工具的开关 | `tailscale_on` / `tailscale_off` / 或按 {V9} 实际手段 |
| 并发 | 同一时刻只允许一个控制动作在执行（`AtomicBoolean`） | 占用时 409 `busy` |

**第 ②② 条是本模板最重要的正确性要求**：`start` 的守卫**不能只看 `/health`**。模型加载有 6–8 秒窗口，这期间进程已经存在但 `/health` 还不返回 ok。只探 `/health` 会让用户在加载中再点一次启动，于是**同一端口起出两个进程**：两份权重同时进显存（显存翻倍），而只有一个能 bind 成功，另一个白占着不走。必须用"进程是否存在于该端口"作为判据，即读取进程命令行里的 `--port <端口>` 参数并**精确比较 token**（`8080` 不得命中 `80801`）。

同理 `stop` 必须杀**全部**匹配进程：只杀第一个会把剩下那个继续留在显存里。

### 3.6 `GET /api/log?lines=80` 与 `POST /api/select` — 都需要令牌

- `/api/log` → `{"logFile":"server-9b.log","sourceExists":true,"lines":["..."]}`；文件不存在时 `sourceExists:false, lines:[]`；`lines` 参数默认 80，服务端上限 400 行。
- `/api/select` → 只切档位显示，**不启动也不杀任何进程**。

### 3.7 鉴权

- 令牌从项目根目录的文本文件读入，启动时校验：不存在 / 为空 / **长度 < 24** → 直接拒绝启动并打印可执行的修复指引（不要只打警告，无人看日志时警告等于没有）。
- 请求头 `X-Control-Token` 全等比较；不符 → 401 `{"ok":false,"code":"unauthorized"}`。
- 只读接口（`/`、`/api/status`、`/api/profiles`、`/api/history`、`/api/requests`）免鉴权。

---

## 4. 前端设计系统（锁定数值，照抄不要调整）

### 4.1 设计基调

**浅色、卡片化、低饱和、零装饰。** 这不是"深色赛博仪表盘"，而是一页能在手机强光下看清的运维单据：白卡片 + 浅灰蓝底 + 细边框 + 单一强调色表达状态。禁止渐变背景、禁止玻璃拟态、禁止阴影堆叠、禁止 emoji 图标、禁止引入任何字体或图标的网络请求。

### 4.2 色板（`:root` 变量，逐字照抄）

```css
:root {
    --ink: #0f172a;      /* 正文 */
    --sub: #64748b;      /* 次要文字、单位、标签 */
    --muted: #94a3b8;    /* 更弱 */
    --line: #e6eaf0;     /* 所有边框 */
    --green: #10b981;    /* 生成速度 */
    --teal: #0d9488;     /* 预填充速度 */
    --violet: #8b5cf6;   /* 上下文 */
    --blue: #3b82f6;     /* 显存 / 主按钮 */
    --amber: #f59e0b;    /* GPU 温度 */
    --cyan: #06b6d4;     /* CPU */
    --red: #dc2626;      /* 错误 */
}
```

- 页面底色 `#eef1f5`；卡片 `#fff`。
- 状态色成对使用，**背景浅、文字深**，不要反过来：
  在线 `#dcfce7`/`#15803d`；离线 `#fee2e2`/`#b91c1c`；生成中 `#dbeafe`/`#1d4ed8`；已取消 `#fef3c7`/`#a16207`；不一致提示 `#b45309`。
- 功耗曲线色 `#d946ef`。

### 4.3 排版与容器

```
font-family: 'Segoe UI', 'Microsoft YaHei UI', system-ui, sans-serif
font-size: 14px（正文）
body: margin 0; padding 14px
main: max-width 1360px; margin 0 auto; display flex; flex-direction column; gap 14px
* { box-sizing: border-box }
```

- `.card`：`background:#fff; border:1px solid var(--line); border-radius:14px; padding:14px 16px; box-shadow:0 1px 2px rgba(15,23,42,.05)`
- `.label`（卡片小标题）：`font-size:11px; font-weight:700; letter-spacing:.06em; text-transform:uppercase; color:var(--sub)`
- **所有数字元素必须加 `.num { font-variant-numeric: tabular-nums }`**——刷新时数字位数变化不能引起布局抖动，这是移动端体验的关键细节。
- `h1`：`17px/800`，`margin-right:auto`（把右侧控件推到边上）
- 输入框与 `select`：`padding:7px 10px; border:1px solid #cbd5e1; border-radius:9px; background:#fff`
- `button`：`padding:7px 14px; border:1px solid #cbd5e1; border-radius:9px; background:#fff; color:#334155; font-weight:700; cursor:pointer`
- `button.primary`：边框与背景改 `var(--blue)`，文字 `#fff`
- `.iconBtn`（齿轮）：`padding:6px 11px; border-radius:9px; font-size:15px; line-height:1`

### 4.4 布局骨架（自上而下 5 段）

```
<header class="card">      标题 · 档位下拉 · 模型名 · 状态药丸 · 阶段药丸 · ⚙
<section class="gauges">   两个半环仪表：上下文占用、显存占用
<section class="cards">    指标卡网格（2 列 → 宽屏 4 列）
<section class="lower">    最近请求表 · 服务日志（默认折叠）
<section class="card">     命令行输入 + 执行按钮 + 反馈文本行
<aside id="drawer">        右侧滑出设置抽屉（令牌 / 远程访问状态 / 命令清单）
```

响应式断点，照抄：

```css
.gauges { display:grid; grid-template-columns:repeat(auto-fit,minmax(260px,1fr)); gap:14px }
.cards  { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px }
.lower  { display:grid; grid-template-columns:minmax(0,1fr); gap:14px }
@media (min-width:560px) { .cards { grid-template-columns:repeat(4,minmax(0,1fr)) } }
@media (min-width:900px) {
    .lower { grid-template-columns:minmax(0,3fr) minmax(0,2fr); align-items:start }
    .cards { grid-template-columns:repeat(4,minmax(0,1fr)) }
}
```

### 4.5 指标卡（结构固定）

```html
<div class="card metric" id="card-tps">
    <div class="label">生成速度</div>
    <div><span class="value num" id="value-tps">—</span><span class="unit">t/s</span></div>
    <svg class="spark" id="spark-tps" viewBox="0 0 100 28" preserveAspectRatio="none"></svg>
</div>
```

- `.metric .value`：`font-size:26px; font-weight:800; line-height:1.1`
- `.metric .unit`：`font-size:12px; font-weight:700; color:var(--sub); margin-left:3px`
- `.metric .spark`：`width:100%; height:28px; margin-top:4px`
- id 约定**必须**是这个形状：卡片 `card-<key>`、数值 `value-<key>`、曲线 `spark-<key>`。回归测试靠 `id` 成对存在来发现"定义了没渲染"。

九张卡的 key、颜色、单位、格式化（锁定）：

| key | 标题 | 单位 | 线色 | 格式化 |
| --- | --- | --- | --- | --- |
| `tps` | 生成速度 | t/s | `#10b981` | 0 位小数 |
| `promptTps` | 预填充速度 | t/s | `#0d9488` | 0 位小数 |
| `ctxUsed` | 上下文 token | tok | `#8b5cf6` | `≥1024 → "1.2K"`，去掉 `.0` |
| `vramUsed` | 显存 | GB | `#3b82f6` | `MiB/1024`，1 位小数 |
| `gpuUtil` | GPU 负载 | % | `#10b981` | 0 位小数 |
| `gpuTempC` | GPU 温度 | °C | `#f59e0b` | 1 位小数 |
| `cpuPercent` | CPU | % | `#06b6d4` | 0 位小数 |
| `ramUsedMb` | 系统内存 已用 / 总量 | GB | `#3b82f6` | **两张输入**：`已用/1024 保留1位 + " / " + 总量/1024 保留1位` |
| `gpuPowerW` | 功耗（作为温度卡的副行，不单独成卡） | W | `#d946ef` | 1 位小数，**只有数值无曲线** |

副行写法（挂在 GPU 温度卡 `.value` 之前）：

```html
<div style="font-size:12px;color:var(--sub);">功耗 <span class="num" id="value-gpuPowerW">—</span> W</div>
```

### 4.6 半环仪表（自绘 SVG，不用任何图表库）

```
viewBox="0 0 120 92"，圆心 (60,58)，半径 44
起始角 -135°，扫过 270°（即底部留 90° 缺口）
角度→坐标：x = cx + r·sin(θ), y = cy − r·cos(θ)
背景弧：stroke #e8edf3, stroke-width 9, stroke-linecap round
数值弧：stroke 由调用方给（上下文 #8b5cf6，显存 #3b82f6），同宽度同圆角
刻度：11 条，i=0..10；每 5 条为主刻度
      主刻度从 r−8 画到 r−15，色 #64748b，宽 1.6
      次刻度从 r−8 画到 r−12，色 #cbd5e1，宽 1
指针：从圆心画到 r−14，色 #0f172a，宽 2.2，linecap round
轴心：circle r=3.4 fill #0f172a
中心文字：font-size 15 / weight 800 / fill #0f172a，位于 (60, 58+26)，text-anchor middle，带 class="num"
```

百分比必须 `Math.max(0, Math.min(100, pct))` 夹紧；`value === 0` 时不画数值弧。仪表下方一行 `.caption`（`13px/var(--sub)`）显示绝对值，如 `4.1K / 32K`、`4.0 / 6.0 GB`。

### 4.7 迷你曲线

- `viewBox="0 0 100 28"` + `preserveAspectRatio="none"`，`polyline`：`fill:none`、`stroke-width:1.6`、**`vector-effect:non-scaling-stroke`**（没有这个属性，非等比缩放会把线宽拉歪成粗细不均的条）。
- 坐标映射**锁定**：`x = i/(n-1)*100`，`y = 26 - (v-min)/span*22`，`span = (max-min) || 1`。
- **`y` 的两个常数 26 与 22 是按 viewBox 高度 28 推出来的**。若要改 viewBox 高度，必须同步改这两个数，否则折线会被裁成零散尖刺。不想处理就**只显示数值、不放曲线元素**。
- 有效数据点少于 2 个时返回空串（不画），并先 `filter(Number.isFinite)` 剔除非法值。
- 渲染前先 `svg.innerHTML = ''` 再 append，避免叠加。

### 4.8 请求表 / 日志 / 抽屉

```
table: width 100%; border-collapse collapse; font-size 12px
th: 左对齐、color var(--sub)、weight 700、padding 7px 6px、border-bottom 1px solid var(--line)
td: padding 7px 6px、border-bottom 1px solid #f1f5f9
th.r / td.r: 右对齐（数值列一律右对齐 + class num）
.tag: border-radius 999px; padding 1px 8px; font-size 11px; font-weight 700
      done=#dcfce7/#15803d  error=#fee2e2/#b91c1c  cancelled=#fef3c7/#a16207
```

日志区默认 `display:none`（`.logBody`），点"展开日志"才加 `.open` 并**才发起 `/api/log` 请求**——免令牌页面不该被动拉取日志内容。展开后样式：`max-height:300px; overflow:auto; background:#f8fafc; border:1px solid var(--line); border-radius:10px; padding:10px; font-family:'Cascadia Mono',Consolas,monospace; font-size:11px; line-height:1.55; color:#475569; white-space:pre-wrap; word-break:break-all`。"重新加载"按钮在折叠时必须 `disabled`。

抽屉：`position:fixed; top:0; right:0; width:min(340px,92vw); height:100%; background:#fff; border-left:1px solid var(--line); box-shadow:-12px 0 30px rgba(15,23,42,.12); transform:translateX(100%); transition:transform .22s ease; padding:18px; overflow-y:auto; z-index:20`，`.open{transform:translateX(0)}`。遮罩 `#scrim`：`position:fixed; inset:0; background:rgba(15,23,42,.28); opacity:0; pointer-events:none; transition:opacity .22s ease; z-index:19`，`.on{opacity:1;pointer-events:auto}`。点遮罩即关闭。

---

## 5. 前端交互逻辑（锁定行为）

### 5.1 刷新节奏

```js
refreshStatus(); refreshHistory(); refreshRequests(); loadProfiles();  // 启动即各拉一次
setInterval(refreshStatus,   2000);
setInterval(refreshHistory,  4000);
setInterval(refreshRequests, 10000);
```

**这四个初始化调用必须真实写出来**：定义了函数却不调用，界面不会报错，只会永远停在占位文案上——这是最难被发现的一类缺陷。

### 5.2 状态表达（文案照抄）

| 情况 | 位置 | 文案与类名 |
| --- | --- | --- |
| 正常在线 | `#statusPill` | `在线` + `pill on` |
| 服务在线但未就绪 | `#statusPill` | `加载中` + `pill off`（用 `health === 'loading'` 区分） |
| 探不到 | `#statusPill` | `离线` + `pill off` |
| **看板自己的接口取不到** | `#statusPill` | `不可达` + `pill off` |
| 生成中 | `#stagePill` | `生成中` + `pill gen`；否则 `—` 且无修饰类 |
| 档位与实际运行的模型不一致 | `#profileHint` | `实际运行 X，与所选档位的 Y 不同` + `.mismatch` |
| 有采集失败 | `#statusPill` | 加 `.warn` 类（背景 `#78350f`，文字 `#fbbf24`），`title` 写 `采集异常：<列表>` |
| 反馈行 `#controlMessage` | — | 正常 `var(--sub)`；`.bad` 时 `var(--red)` + weight 700 |

`离线` 与 `不可达` 是两个不同事实（前者是"模型没跑"，后者是"看板进程有问题"），**必须用不同文案**，否则一次前端故障就会被读成后端故障。

### 5.3 占位符与"过期"的区别

初始占位统一用 `—`、`读取中…`、`检测中`、`连接中`。这些串和"离线"长得太像，容易让人误判为数据源问题。因此：

- 用 `sampledAt` **是否还在变化**判断数据是否过期，**不要用浏览器时钟减服务端时钟**（两边不一定对齐）。连续 15 秒没有新快照 → 给 `<body>` 加 `.stale` 类。
- `.stale` 样式：`.num, .metric-value { opacity:.4 }`，并在元信息行末尾追加 ` · 数据可能已过期`（色 `#f59e0b`）。
- 元信息行显示"最后成功刷新 hh:mm:ss"，取浏览器本地时刻。

### 5.4 命令行（唯一启停入口）

一个输入框 + 一个"执行"按钮，`Enter` 触发。**不要做开始/停止/重启按钮**——命令行的好处是能直接看到自己执行了什么，控件少也让移动端更干净。

| 输入 | 动作 |
| --- | --- |
| `/start` | `control('start')` |
| `/stop` | `control('stop')` |
| `/restart` | `control('restart')` |
| `/switch <关键字>` | 在已加载档位里按大小写不敏感的 `name.toLowerCase() === arg.toLowerCase()` 匹配；匹配不到就在反馈行写 `未找到档位：<arg>（可用 /switch 9b 这类关键字）`，不发请求 |
| `/proxy-on` `/proxy-off` | 远程访问开关（按 {V9}） |
| `/help` | 打开抽屉，不发请求 |
| 其它 | 反馈行写 `未知命令，输入 /help 查看`，不发请求 |

`control()` 流程，逐条实现：

```js
1. 无令牌 → 打开抽屉 + 反馈"执行控制命令需要控制令牌"，直接 return（不发请求）
2. 立刻显示进行中文案：start→正在启动模型 / stop→正在关闭模型 /
   restart→正在重启模型 / switch→正在切换档位并重启 /
   proxy_on→正在开启反代 / proxy_off→正在关闭反代
3. POST /api/control，头带 Content-Type 与 X-Control-Token
4. 401 → 清空令牌、清 localStorage、清空输入框、打开抽屉提示"令牌无效，请重新输入"
5. 非 2xx → 用响应里的 message 或 code 抛错
6. 成功 → 显示后端 message；ok===false 时按失败色显示（already_running、loading、
   not_running 这类"合理拒绝"要用醒目色，不能当成功）
7. 延迟刷新：stop 后 1500ms 刷状态，其它动作 4000ms 刷状态，6000ms 刷请求表
```

档位下拉的 `change` 事件等价于 `/switch <选中名>`。

### 5.5 令牌存储

`localStorage` 键名 `llamaDashboardToken`。保存时 `trim()`；空值等于清除并提示"控制令牌已清除"（用失败色）。任何需要令牌的操作失败时都要把用户带进抽屉并写明原因。

### 5.6 失败隔离

`refreshHistory` 与 `refreshRequests` 的 `catch` 体**只留注释不做事**：曲线或请求表拿不到数据时不能影响数字区显示。`refreshStatus` 失败才改状态药丸并写反馈行。

---

## 6. 硬性禁令（每一条都对应一次真实故障，违反即返工）

1. **禁止在 `forEach` / `map` 回调里写 `continue`。** 那是解析期 `SyntaxError`，会让整个 `<script>` 一行都不执行：所有占位符原地留着，页面看起来"读不出数据"，而字符串匹配式的测试仍然全绿。回调里要跳过就用 `return`。
2. **禁止让只读接口各自去起进程探测。** GPU CLI 一次约 60–95ms、进程表全表扫描可达 843ms、远程访问 CLI 约 34ms；手机 2 秒轮询 × 多个接口 = 成倍劳动，还会让"一次页面刷新"和"一次采样"对不上。必须只有一个采样循环，接口读它发布的快照。
3. **禁止静默回退到任何默认端口/默认地址。** 端点取不到就返回空、界面显示离线。"档位选 4B 但数据显示 9B"类 bug 的根源就是回退。
4. **禁止把 `start` 的守卫写成只探 `/health`。** 必须加上"该端口是否已有进程"这一层（见 3.5）。
5. **禁止只杀第一个匹配进程。** `stop`/`restart`/`switch` 都要找全并全杀，任一失败立即中止后续启动。
6. **所有页面响应（HTML/CSS/JS）必须带 `Cache-Control: no-store`。** 手机浏览器会缓存这个页面；不加就会在改版后继续跑旧版 JS，且极难察觉。
7. **禁止用正则从 JSON 里取值来判断语义字段**（`vision`、`n_ctx`、`n_past`）。要解析成对象再取；正则的失败方式是**静默给错值**，解析的失败方式是报错并记进 `probeErrors`。
8. **禁止每个 `catch` 都写成 `catch (Exception ignored)`。** 至少记录"哪个探测、什么异常类型"，随 `/api/status` 下发为 `probeErrors` 数组并在界面体现。否则"值为空"永远有三种解释。
9. **禁止在免鉴权接口里下发绝对路径。** 见 3.2。
10. **禁止把 SVG 曲线的坐标常数与 viewBox 高度解耦。** 见 4.7。
11. **禁止"定义了但没调用"的初始化函数**，也禁止留下没人用的字段。页面加载后应确认每个下发字段都有消费方，或者删掉它。
12. **禁止在页面上显示估算出来的硬件读数。** 取不到就 `—`，并把原因放进 `probeErrors`。宁可少显示一项，不要编一个看起来合理的数。
13. **`ProcessBuilder` 传脚本时不要依赖引号形式**：Windows 上 Java 起 PowerShell 会吃掉内嵌双引号，PowerShell 又会消耗 `-Filter` 的单引号。要么完全不用引号形式，要么把脚本写成数组参数逐项传。
14. **进程创建时刻的纪元年别搞错**：若用 .NET 的 `DateTime.Ticks`，纪元是 0001-01-01（偏移 `621355968000000000`），**不是** FILETIME 的 1601。Linux 侧改用 `ps -o etimes=` 反推更稳。

---

## 7. 验收清单（必须逐条真跑，不许"看起来对"）

### 7.1 语法闸门（第一道，优先级最高）

```bash
# 把页面的 <script> 内容（以及外部 app.js，如果有）交给真实解析器
node --check extracted.js
```

**这条必须是测试列表里的第一项。** 只断言"文件里含有某个子串"的测试无法发现语法错误、无法发现漏接线、无法发现执行顺序错误——它只能证明字在。若环境里没有 `node`，让这条检查**硬失败**而不是跳过。

### 7.2 契约检查（服务在跑时）

- `GET /api/status` 的每个字段类型正确，且 `contextUsagePercent ∈ [0,100]`、`contextUsedTokens ≥ 0`、`probeErrors` 是数组且元素形如 `probe:ExceptionType`。
- `GET /api/status` 响应头含 `Cache-Control: no-store`（HTML 同理）。
- 连续两次快速调用 `/api/status`，`sampledAt` **相同**（证明读的是快照，没有重复探测）；间隔 3 秒后再调，`sampledAt` **变大**。
- 全响应体中搜不到 `apiKey`、搜不到盘符绝对路径片段。
- 无令牌调用 `/api/control` → 401；错令牌 → 401；未知 action → 400。
- 页面 HTML 里 `refreshStatus();`、`refreshHistory();`、`refreshRequests();`、`loadProfiles();` 四个调用都存在；每个有曲线的 key 都同时存在 `value-<key>` 与 `spark-<key>`。
- 启停控件若仍以按钮形式存在，视为未完成任务（本模板只要命令行）。

### 7.3 启停行为检查（会真的动进程，跑之前先确认可以）

```
前置：目标端口上恰好 1 个推理进程。
1. 端口已在线时发 start → code=already_running，进程数仍为 1
2. 发 restart，并在 /health 尚未恢复的加载窗口内立刻再发一次 start
   → 第二次必须 code=loading，且等待就绪后进程数仍为 1
3. 发 stop → 进程数变 0
4. 最后无论成败都要把进程恢复成运行态，别把用户的环境留在关掉的状态
```

第 2 步是这份模板的核心回归测试：它专门用来抓"守卫只看 `/health`"的实现。写测试时**判据要用进程数量而不是响应码**——响应码可以被实现编出来，进程数量不会骗人。

### 7.4 真机检查

用手机打开看板，确认：档位下拉显示出了名字而不是"读取中…"、两个仪表有指针和百分比、九个数值里有至少七个不是 `—`、`/help` 能打开抽屉、`/stop` 之后药丸在几秒内变灰。**桌面浏览器通过不等于手机通过**——缓存行为只对手机生效。

### 7.5 缺失环境的降级检查

临时把 `{V5}` 改成一个不存在的命令再跑，确认：GPU 四个字段变 `—`、`probeErrors` 出现 `gpu:...` 一条、其它区块（速度、上下文、CPU）**照常显示**、服务不崩、页面不白。这一条验证的是"看板不该因为取不到显存而整个失效"。

---

## 8. 建议的实现顺序

1. 问齐第 1 节的 9 个变量；V5/V7 要求用户**实测贴回输出**，不接受描述。
2. 后端：`Snapshot` 数据类 → `Collector`（纯函数化的解析 + 可注入的探测目标）→ `LiveView` 单采样循环 → `HistoryStore` → 路由与鉴权。
3. 把解析逻辑写成 `static` 纯函数（如 `aggregateSlots(String)`、`readVision(String)`），**先写它们的畸形输入用例**再写实现——多槽、空数组、非 JSON、串尾截断这几种形态在真实环境里未必能碰到，必须靠构造样本测。
4. 前端：先 HTML 骨架 + CSS 设计系统（4.2–4.8），确认静态排版；再接数据。
5. 每完成一节跑一遍第 7 节对应部分，**别攒到最后一次性验**。
6. 最后交付：一份 `README`（怎么填变量、怎么起、端口怎么改）+ 一份接口契约文档。

---

## 9. 交付形态

- 后端源码一个目录、页面一个 HTML（或 `html/css/js` 三件），根目录一个令牌文件（**不入库**）与一份配置。
- 若目标环境没有 JDK，就不要假装能跑：明确写出前置依赖，或改用一个"只读 HTTP + 无进程管理"的降级版本（去掉 `START_CMD`/`STOP_WAY`，启停区块整体不渲染，其余功能不变）。
- **可移植性的真正边界在第 3 节的分层表里**：凡是走推理框架 HTTP 接口的字段，换显卡、换后端、换操作系统都不用改代码；凡是走厂商 CLI 和 OS 进程工具的字段，每换一种环境就要补一个实现。把这一条写进交付说明，别让用户以为换台机器只是填个地址。

