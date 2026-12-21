# LlamaDashboard 开发与使用教程

> 本项目是一个 Java 标准库实现的 Llama 本地模型监控与远程控制看板，支持本机桌面控制台、手机浏览器、Tailscale 反代和模型进程控制。

## 1. 项目组成

```text
C:\Users\18254\IdeaProjects\1\LlamaDashboard
├─ src\LlamaDashboard.java
├─ control-token.txt
├─ test_control.py
└─ docs\LlamaDashboard-开发与使用教程.md
```

桌面控制台位于：

```text
D:\llama-monitor
```

主要文件：

```text
D:\llama-monitor\monitor_gui_light.py
D:\llama-monitor\monitor_gui.py
D:\llama-monitor\server-headless.pyw
D:\llama-monitor\LlamaDashboard.exe
```

## 2. 当前实现的功能

### Java 手机看板

- 模型在线状态
- 模型名称
- 上下文窗口
- 生成速度
- 提示词处理速度
- GPU 名称
- 显存占用
- GPU 利用率
- 启动模型
- 关闭模型
- 重启模型
- 开启 Tailscale 反代
- 关闭 Tailscale 反代
- 手动刷新
- 命令行控制

### 桌面 Llama 控制台

- 监控端点选择
- 模型状态与速度
- GPU 与显存
- 最近请求
- 服务日志
- 启动本地模型
- 关闭本地模型
- 重启本地模型
- 开启反代
- 关闭反代
- 命令行控制

## 3. 运行环境

- Windows 10/11
- OpenJDK 26
- Python 3.14（桌面控制台和模型启动器）
- PySide6（桌面控制台）
- PyInstaller（桌面 EXE 打包）
- NVIDIA 显卡与 `nvidia-smi`
- llama.cpp
- Tailscale（可选，用于手机远程访问）

Java 路径：

```text
C:\Users\18254\.jdks\openjdk-26.0.2.1\bin\java.exe
```

## 4. 第一阶段：启动 Java HTTP 服务

核心是 `HttpServer`：

```java
HttpServer server = HttpServer.create(
        new InetSocketAddress("127.0.0.1", 8090),
        0
);

server.createContext("/", exchange -> {
    byte[] body = "<h1>Llama 手机看板</h1>".getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "text/html;charset=utf-8");
    exchange.sendResponseHeaders(200, body.length);
    try (OutputStream os = exchange.getResponseBody()) {
        os.write(body);
    }
});

server.start();
```

常见错误：忘记写 `sendResponseHeaders()` 会导致连接被关闭，`curl` 报 `Empty reply from server`。

## 5. 第二阶段：读取 health 和模型数据

接口：

```text
GET http://127.0.0.1:8080/health
GET http://127.0.0.1:8080/v1/models
```

Java 使用 `HttpClient` 请求：

```java
HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create(LLAMA_BASE + path))
        .timeout(Duration.ofSeconds(3))
        .GET()
        .build();

HttpResponse<String> response = CLIENT.send(
        request,
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
);
```

从 JSON 文本中提取字段：

```java
model = extract(modelsBody, "\"id\"\\s*:\\s*\"([^\"]+)\"", "");
contextWindow = Integer.parseInt(
        extract(modelsBody, "\"n_ctx\"\\s*:\\s*(\\d+)", "0")
);
```

返回示例：

```json
{
  "online": true,
  "health": "ok",
  "model": "qwen3.5-4b",
  "contextWindow": 40960
}
```

## 6. 第三阶段：读取速度和 GPU 数据

### 速度数据

来源：

```text
GET http://127.0.0.1:8080/metrics
```

使用的指标：

```text
llamacpp:prompt_tokens_total
llamacpp:prompt_seconds_total
llamacpp:tokens_predicted_total
llamacpp:tokens_predicted_seconds_total
```

计算：

```java
promptTokensPerSecond = promptTokens / promptSeconds;
tokensPerSecond = predictedTokens / predictedSeconds;
```

这是累计平均速度，不是某一瞬间的实时速度。

### GPU 数据

命令：

```powershell
nvidia-smi --query-gpu=name,memory.total,memory.used,utilization.gpu --format=csv,noheader,nounits
```

返回示例：

```text
NVIDIA GeForce RTX 3060 Laptop GPU, 6144, 4979, 23
```

Java 使用 `ProcessBuilder` 调用，并按逗号拆分。

## 7. 第四阶段：手机页面

根路径 `/` 返回 HTML，包含：

- 状态卡片
- 模型卡片
- 速度卡片
- 上下文卡片
- GPU 卡片
- 显存进度条
- 控制面板

页面 JavaScript 每 2 秒请求一次：

```javascript
fetch('/api/status', { cache: 'no-store' })
```

然后把 JSON 数据写入页面元素。

## 8. 第五阶段：模型控制接口

### 控制令牌

项目根目录放置：

```text
control-token.txt
```

Java 启动时读取：

```java
private static final String CONTROL_TOKEN = loadControlToken();
```

`control-token.txt` 已加入 `.gitignore`，不要提交或分享。

### 控制接口

```text
POST /api/control
Header: X-Control-Token: 你的令牌
Content-Type: application/json
```

请求示例：

```json
{"action":"start"}
```

支持动作：

```text
start
stop
restart
proxy_on
proxy_off
```

### 启动模型

调用：

```text
pythonw D:\llama-monitor\server-headless.pyw
```

### 关闭模型

调用：

```text
taskkill /IM llama-server.exe /F
```

### 重启模型

先停止，再启动。

### 安全规则

- 无令牌返回 `401`
- 错误令牌返回 `401`
- 非法动作返回 `400`
- 控制中返回 `409`
- 只允许白名单动作，不能执行任意 Shell 命令

## 9. 第六阶段：Tailscale Serve 反代开关

### 原理

llama-server 继续只监听：

```text
127.0.0.1:8080
```

Tailscale Serve 将 tailnet 的 HTTPS 请求转发到本地 8080。

### 开启反代

```powershell
& "C:\Program Files\Tailscale\tailscale.exe" serve --bg --yes 8080
```

### 关闭反代

```powershell
& "C:\Program Files\Tailscale\tailscale.exe" serve reset
```

注意：`serve reset` 会清除 Tailscale Serve 配置。

### 查看状态

```powershell
& "C:\Program Files\Tailscale\tailscale.exe" serve status --json
```

返回 `{}` 表示没有 Serve 配置。

### 当前 Tailscale 信息

```text
Tailscale IP: <tailscale-ip>
MagicDNS: <node>.<tailnet>.ts.net
```

如果 Tailscale IP 改变，需要同步修改 Java 看板中的绑定地址。

### 启用 Serve 功能

如果 CLI 提示：

```text
Serve is not enabled on your tailnet
```

需要先在 Tailscale 管理后台启用 Serve：

```text
https://login.tailscale.com/f/serve?node=nk18coxxnF11CNTRL
```

启用后再执行开启反代命令。

### 远程访问地址

开启后：

```text
https://<node>.<tailnet>.ts.net/v1/models
```

OpenAI 兼容配置：

```text
Base URL: https://<node>.<tailnet>.ts.net/v1
API Key: local
Model: qwen3.5-4b
```

`local` 只是占位符，真正保护接口的是 Tailscale 身份、ACL 和 HTTPS。

## 10. 桌面控制台新增功能

桌面控制台新增按钮：

```text
启动本地模型
关闭本地模型
重启本地模型
开启反代
关闭反代
刷新
```

新增命令：

```text
/start
/stop
/restart
/proxy-on
/proxy-off
/help
```

命令解析：

```python
CONTROL_COMMANDS = {
    "/start": "start",
    "/stop": "stop",
    "/restart": "restart",
    "/proxy-on": "proxy_on",
    "/proxy-off": "proxy_off",
    "/help": "help",
}
```

## 11. 手机看板新增功能

手机页面新增：

```text
启动模型
关闭模型
重启模型
开启反代
关闭反代
刷新
```

新增命令：

```text
/start
/stop
/restart
/proxy-on
/proxy-off
/help
```

`/api/status` 新增字段：

```json
{
  "proxyEnabled": false
}
```

页面显示：

```text
反代状态：已开启
```

或：

```text
反代状态：已关闭
```

## 12. 启动与打包

### 启动 Java 看板

```powershell
cd C:\Users\18254\IdeaProjects\1\LlamaDashboard

& "C:\Users\18254\.jdks\openjdk-26.0.2.1\bin\java.exe" `
  -cp "out\production\LlamaDashboard" `
  LlamaDashboard
```

访问：

```text
http://<tailscale-ip>:8090/
```

### 编译 Java

```powershell
& "C:\Users\18254\.jdks\openjdk-26.0.2.1\bin\javac.exe" `
  -encoding UTF-8 `
  -d "out\production\LlamaDashboard" `
  "src\LlamaDashboard.java"
```

### 打包桌面 EXE

```powershell
cd D:\llama-monitor
python -m PyInstaller --noconfirm --clean D:\llama-monitor\LlamaDashboard.spec
```

生成：

```text
D:\llama-monitor\dist\LlamaDashboard.exe
```

复制到快捷方式使用的路径：

```text
D:\llama-monitor\LlamaDashboard.exe
```

## 13. 测试

### Java 看板测试

```powershell
python C:\Users\18254\IdeaProjects\1\LlamaDashboard\test_control.py
```

完整真实控制测试：

```powershell
python C:\Users\18254\IdeaProjects\1\LlamaDashboard\test_control.py --live
```

测试内容：

- 页面控制元素存在
- 状态接口包含 `proxyEnabled`
- 无令牌返回 `401`
- 错误令牌返回 `401`
- 非法动作返回 `400`
- 模型真实停止与启动
- Tailscale Serve 真实开启与关闭

### 桌面控制台测试

```powershell
cd D:\llama-monitor
python -m unittest test_monitor_controls.ControlCommandTests test_monitor_controls.ControlUiTests -v
```

## 14. 安全建议

- 不要将 `control-token.txt` 提交到 Git。
- 不要泄露控制令牌。
- Tailscale ACL 只允许自己的手机访问。
- 不要使用 `tailscale funnel` 暴露到公网。
- 如果不需要远程访问，关闭 Tailscale Serve。
- 如果不需要 Tailscale，可以退出后台服务。
- 校园网可能限制 VPN 或虚拟组网，需遵守学校网络政策。
- `0.0.0.0` 会监听所有网卡，优先使用 Tailscale Serve 或具体 Tailscale IP。

## 15. 常见问题

### 手机无法访问 8090

检查：

1. Java 看板是否运行。
2. 绑定地址是否为当前 Tailscale IP。
3. 手机是否连接同一个 tailnet。
4. Windows 防火墙是否允许 8090。
5. Tailscale ACL 是否允许手机访问。

### 开启反代超时

通常是 Tailscale 后台未启用 Serve。按 CLI 提示打开管理后台启用 Serve 后重试。

### 本地客户端连接失败

如果 llama-server 绑定到具体 Tailscale IP，本地客户端也要改为：

```text
http://<tailscale-ip>:8080/v1
```

如果 llama-server 仍绑定 `127.0.0.1`，本地继续使用：

```text
http://127.0.0.1:8080/v1
```

### 桌面 EXE 无法覆盖

关闭正在运行的 `LlamaDashboard.exe` 后再复制新 EXE。

## 16. 当前状态

- Java 看板功能已完成。
- 桌面控制台功能已完成。
- 模型启动、停止、重启测试通过。
- 控制令牌鉴权测试通过。
- Tailscale Serve 关闭测试通过。
- Tailscale Serve 开启测试受 tailnet 后台策略限制，需先在管理后台启用 Serve。
