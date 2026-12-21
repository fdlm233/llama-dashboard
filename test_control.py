import argparse
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BASE_URL = os.environ.get("DASHBOARD_URL", "http://127.0.0.1:8090").rstrip("/")
TOKEN = os.environ.get("CONTROL_TOKEN") or (ROOT / "control-token.txt").read_text(encoding="utf-8").strip()


def request(path, method="GET", payload=None, token=None):
    headers = {}
    data = None
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token is not None:
        headers["X-Control-Token"] = token
    req = urllib.request.Request(BASE_URL + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=15) as response:
            return response.status, response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")


def model_healthy():
    try:
        with urllib.request.urlopen("http://127.0.0.1:8080/health", timeout=2) as response:
            return response.status == 200
    except Exception:
        return False


def proxy_enabled():
    result = subprocess.run(
        [
            r"C:\Program Files\Tailscale\tailscale.exe",
            "serve",
            "status",
            "--json",
        ],
        capture_output=True,
        text=True,
        timeout=10,
    )
    if result.returncode != 0:
        return False
    return result.stdout.strip() not in ("", "{}")


def test_page_controls():
    status, body = request("/")
    assert status == 200, status

    with urllib.request.urlopen(BASE_URL + "/", timeout=15) as response:
        cache_control = response.headers.get("Cache-Control", "")
    assert "no-store" in cache_control.lower(), f"HTML 未禁用缓存（Cache-Control={cache_control!r}），手机会跑旧版 JS"

    # 定义了却不调用的初始化函数不会报错，只会让控件永远停在占位文案
    for call in ("refreshStatus();", "refreshHistory();", "refreshRequests();", "loadProfiles();"):
        assert call in body, f"页面初始化缺少 {call}"

    for element_id in (
        "profileSelect",
        "profileHint",
        "modelLabel",
        "statusPill",
        "stagePill",
        "drawerBtn",
        "drawer",
        "scrim",
        "tokenInput",
        "saveTokenBtn",
        "proxyStatus",
        "gaugeContext",
        "gaugeVram",
        "requestsBody",
        "logName",
        "logToggleBtn",
        "logRefreshBtn",
        "logBody",
        "commandInput",
        "commandBtn",
        "controlMessage",
    ):
        assert f'id="{element_id}"' in body, f"missing {element_id}"

    # 有曲线的指标：value- 和 spark- 必须成对存在
    metrics = ("tps", "promptTps", "ctxUsed", "vramUsed",
               "gpuUtil", "gpuTempC", "cpuPercent", "ramUsedMb")
    for key in metrics:
        assert f'id="value-{key}"' in body, f"缺少指标卡 {key}"
        assert f'id="spark-{key}"' in body, f"缺少 sparkline {key}"
        assert f'"{key}:"' in body or f"{key}: {{" in body, f"METRICS 缺 {key}"

    # 功耗只标数值不画曲线：sparkPoints 的 y 坐标按 viewBox 高度 28 硬编，
    # 换高度的曲线会被裁成散点（12-04 那次就是这样），所以刻意没有 spark- 元素
    assert 'id="value-gpuPowerW"' in body, "缺少功耗数值"
    assert 'id="spark-gpuPowerW"' not in body, "功耗曲线应当已移除"

    for path in ("/api/profiles", "/api/history", "/api/requests"):
        code, _ = request(path)
        assert code == 200, f"{path} -> {code}"


def test_page_javascript_parses():
    """字符串断言挡不住语法错误：12-04 那次在 forEach 回调里写了 continue，
    整个 <script> 解析失败，页面所有占位符原样留着，而回归测试仍然全绿。

    所以这里必须真的把 JS 交给解析器，而不是只看它包不包含某些子串。
    """
    status, body = request("/")
    assert status == 200, status

    blocks = re.findall(r"<script>(.*?)</script>", body, re.S)
    assert blocks, "页面里没有 <script> 块"
    js = "\n".join(blocks)

    node = shutil.which("node")
    if node is None:
        raise AssertionError("没有 node 可用来校验 JS 语法；这道检查不能跳过，"
                             "否则语法错误又会溜过去")

    with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False, encoding="utf-8") as f:
        f.write(js)
        path = f.name
    try:
        result = subprocess.run([node, "--check", path],
                                capture_output=True, text=True, timeout=60)
        assert result.returncode == 0, "JS 语法错误：\n%s" % (result.stderr or result.stdout)[:600]
    finally:
        os.unlink(path)


def test_control_buttons_removed():
    """按钮已按需求全部删除，只留命令行；残留的死代码会误导后续维护。"""
    status, body = request("/")
    assert status == 200, status
    for stale in ("startBtn", "stopBtn", "restartBtn", "proxyOnBtn",
                  "proxyOffBtn", "refreshBtn", "applyProfileBtn"):
        assert f'id="{stale}"' not in body, f"按钮 {stale} 应该已经删除"


def test_status_contains_proxy_state():
    status, body = request("/api/status")
    assert status == 200, status
    data = json.loads(body)
    assert isinstance(data.get("proxyEnabled"), bool), data


def test_status_contains_context_and_gpu_metrics():
    status, body = request("/api/status")
    assert status == 200, status
    data = json.loads(body)

    assert isinstance(data.get("contextUsedTokens"), int), data
    assert data["contextUsedTokens"] >= 0, data
    assert isinstance(data.get("contextUsagePercent"), int), data
    assert 0 <= data["contextUsagePercent"] <= 100, data
    assert isinstance(data.get("gpuTemperatureC"), (int, float)), data


def test_status_contains_vision_state():
    status, body = request("/api/status")
    assert status == 200, status
    data = json.loads(body)
    assert isinstance(data.get("visionLoaded"), bool), data


def test_control_auth():
    status, _ = request("/api/control", "POST", {"action": "stop"})
    assert status == 401, f"missing token should return 401, got {status}"

    status, _ = request(
        "/api/control",
        "POST",
        {"action": "stop"},
        token="wrong-token",
    )
    assert status == 401, f"wrong token should return 401, got {status}"


def test_invalid_action():
    status, _ = request(
        "/api/control",
        "POST",
        {"action": "shutdown"},
        token=TOKEN,
    )
    assert status == 400, f"invalid action should return 400, got {status}"


def test_live_control():
    status, body = request("/api/control", "POST", {"action": "stop"}, token=TOKEN)
    assert status == 200, (status, body)
    deadline = time.time() + 15
    while time.time() < deadline and model_healthy():
        time.sleep(0.5)
    assert not model_healthy(), "model did not stop"

    try:
        status, body = request("/api/control", "POST", {"action": "start"}, token=TOKEN)
        assert status == 200, (status, body)
        deadline = time.time() + 60
        while time.time() < deadline and not model_healthy():
            time.sleep(1)
        assert model_healthy(), "model did not start"
    finally:
        if not model_healthy():
            request("/api/control", "POST", {"action": "start"}, token=TOKEN)


def port_8080_processes():
    """8080 上的 llama-server 进程命令行。重复进程才是这个 bug 的真正判据。"""
    script = ("Get-CimInstance Win32_Process | Where-Object Name -eq llama-server.exe | "
              "ForEach-Object { $_.CommandLine }")
    result = subprocess.run(
        ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
        capture_output=True, text=True, timeout=25,
    )
    return [line for line in result.stdout.splitlines()
            if "--port" in line and "8080" in line]


def wait_until_healthy(limit_seconds):
    deadline = time.time() + limit_seconds
    while time.time() < deadline and not model_healthy():
        time.sleep(1)
    return model_healthy()


def test_start_during_load_window_does_not_duplicate():
    """模型加载要 6~8 秒，这期间 /health 还没 ok。

    守卫只看 /health 的话，第二次 start 会在第一个还没就绪的进程旁边
    再起一个进程：两份权重同时进显存，看板显存直接翻倍，
    而两个进程都配置成 --port 8080，只有一个能 bind 成功，另一个白占着不走。
    """
    before = port_8080_processes()
    assert len(before) == 1, f"前置条件不成立：8080 上已有 {len(before)} 个进程"

    status, body = request("/api/control", "POST", {"action": "restart"}, token=TOKEN)
    assert status == 200, (status, body)

    second_code = None
    deadline = time.time() + 8
    while time.time() < deadline:
        if not model_healthy():
            _, body = request("/api/control", "POST", {"action": "start"}, token=TOKEN)
            second_code = json.loads(body).get("code")
            break
        time.sleep(0.3)

    try:
        assert wait_until_healthy(90), "模型在测试窗口内没有恢复在线"
        after = port_8080_processes()
        assert len(after) == 1, f"加载窗口内的第二次 start 起了重复进程：现在 {len(after)} 个"
        assert second_code == "loading", f"加载窗口内应返回 code=loading，实际 {second_code}"
    finally:
        if not model_healthy():
            request("/api/control", "POST", {"action": "start"}, token=TOKEN)


def test_live_proxy_control():
    initial = proxy_enabled()
    try:
        status, body = request("/api/control", "POST", {"action": "proxy_off"}, token=TOKEN)
        assert status == 200, (status, body)
        assert not proxy_enabled(), "proxy did not turn off"

        status, body = request("/api/control", "POST", {"action": "proxy_on"}, token=TOKEN)
        assert status == 200, (status, body)
        assert proxy_enabled(), "proxy did not turn on"
    finally:
        if initial:
            request("/api/control", "POST", {"action": "proxy_on"}, token=TOKEN)
        else:
            request("/api/control", "POST", {"action": "proxy_off"}, token=TOKEN)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--live", action="store_true")
    args = parser.parse_args()

    tests = [
        test_page_javascript_parses,
        test_page_controls,
        test_control_buttons_removed,
        test_status_contains_proxy_state,
        test_status_contains_context_and_gpu_metrics,
        test_status_contains_vision_state,
        test_control_auth,
        test_invalid_action,
    ]
    if args.live:
        tests.extend([test_live_control, test_live_proxy_control,
                      test_start_during_load_window_does_not_duplicate])

    failures = []
    for test in tests:
        try:
            test()
            print(f"PASS {test.__name__}")
        except Exception as error:
            failures.append((test.__name__, error))
            print(f"FAIL {test.__name__}: {error}")

    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
