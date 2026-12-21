# -*- coding: utf-8 -*-
"""看板 API 契约测试：只断言字段名、类型和结构不变量，不断言业务数值。

改后端字段时这个文件必须同步改，它是前端和脚本共同的契约。
不会启动或关闭任何模型：破坏性分支在离线时自动 SKIP。
"""
import json
import os
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BASE_URL = os.environ.get("DASHBOARD_URL", "http://127.0.0.1:8090").rstrip("/")
TOKEN = os.environ.get("CONTROL_TOKEN") or (ROOT / "control-token.txt").read_text(encoding="utf-8").strip()

PASSED = []
FAILED = []
SKIPPED = []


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


def get_json(path):
    status, body = request(path)
    assert status == 200, "HTTP %s %s" % (status, body[:160])
    return json.loads(body)


def model_healthy():
    """以看板自己报的 online 为准，不再硬探 8080：演示模式/多端口下硬编码端口会问错对象。"""
    try:
        return bool(get_json("/api/status")["online"])
    except Exception:
        return False


def is_demo():
    try:
        return bool(get_json("/api/status").get("demo", False))
    except Exception:
        return False


def check(name, fn):
    try:
        result = fn()
    except AssertionError as exc:
        FAILED.append("%s: %s" % (name, exc))
    except Exception as exc:
        FAILED.append("%s: %s: %s" % (name, type(exc).__name__, exc))
    else:
        if isinstance(result, str):
            SKIPPED.append("%s: %s" % (name, result))
            print("  SKIP %s (%s)" % (name, result))
        else:
            PASSED.append(name)
            print("  PASS %s" % name)


def types_ok(data, schema, where):
    missing = [k for k in schema if k not in data]
    assert not missing, "%s 缺字段 %s" % (where, missing)
    for key, allowed in schema.items():
        value = data[key]
        if value is None and type(None) in allowed:
            continue
        assert isinstance(value, allowed), "%s.%s 期望 %s，实际 %s=%r" % (
            where, key, allowed, type(value).__name__, value
        )


# ---------------- /api/status ----------------
STATUS_SCHEMA = {
    "online": (bool,), "visionLoaded": (bool,), "health": (str,), "model": (str,),
    "profile": (str,), "profileModel": (str,), "logFile": (str,),
    "endpoint": (str,), "recognized": (bool,),
    "contextWindow": (int,), "contextUsedTokens": (int,), "contextUsagePercent": (int,),
    "tokensPerSecond": (float, int), "promptTokensPerSecond": (float, int),
    "gpuName": (str,), "gpuMemoryTotalMiB": (int,), "gpuMemoryUsedMiB": (int,),
    "gpuUtilization": (int,), "gpuTemperatureC": (float, int), "gpuPowerW": (float, int),
    "cpuPercent": (float, int), "ramUsedMb": (int,), "ramTotalMb": (int,),
    "uptimeSeconds": (int,), "proxyEnabled": (bool,),
}


def test_status_contract():
    types_ok(get_json("/api/status"), STATUS_SCHEMA, "/api/status")


def test_status_ranges_are_consistent():
    data = get_json("/api/status")
    assert 0 <= data["contextUsagePercent"] <= 100, data["contextUsagePercent"]
    assert 0 <= data["gpuUtilization"] <= 100, data["gpuUtilization"]
    assert data["contextUsedTokens"] >= 0
    assert data["gpuMemoryUsedMiB"] >= 0
    if data["contextWindow"] > 0:
        expect = round(min(100, data["contextUsedTokens"] * 100 / data["contextWindow"]))
        assert abs(expect - data["contextUsagePercent"]) <= 1, (expect, data)


# ---------------- /api/profiles ----------------
def test_profiles_contract():
    data = get_json("/api/profiles")
    types_ok(data, {"selected": (str,), "runningModel": (str,), "profiles": (list,)}, "/api/profiles")
    assert data["profiles"], "档位列表为空，检查 monitor-config.json 是否可读"
    for item in data["profiles"]:
        types_ok(item, {
            "name": (str,), "model": (str,), "log": (str,), "url": (str,), "port": (str,),
            "logName": (str,), "launcher": (str,), "launcherExists": (bool,),
        }, "profile")


def test_selected_profile_is_in_list():
    data = get_json("/api/profiles")
    names = [p["name"] for p in data["profiles"]]
    assert data["selected"] in names, "%s 不在 %s" % (data["selected"], names)


# ---------------- /api/history ----------------
POINT_SCHEMA = {
    "t": (int,), "tps": (float, int), "promptTps": (float, int),
    "ctxUsed": (int,), "ctxWindow": (int,),
    "vramUsed": (int,), "vramTotal": (int,),
    "gpuUtil": (int,), "gpuTempC": (float, int), "gpuPowerW": (float, int),
    "cpuPercent": (float, int), "ramUsedMb": (int,),
}


def test_history_contract():
    data = get_json("/api/history")
    types_ok(data, {
        "windowSeconds": (int,), "intervalSeconds": (int,),
        "capacity": (int,), "points": (list,),
    }, "/api/history")
    assert data["capacity"] > 0
    assert len(data["points"]) <= data["capacity"], (len(data["points"]), data["capacity"])
    for point in data["points"]:
        types_ok(point, POINT_SCHEMA, "history point")


def test_history_time_is_strictly_increasing():
    times = [p["t"] for p in get_json("/api/history")["points"]]
    for earlier, later in zip(times, times[1:]):
        assert later > earlier, "时间戳必须严格递增: %s -> %s" % (earlier, later)


def test_history_window_matches_capacity():
    data = get_json("/api/history")
    assert data["windowSeconds"] >= data["capacity"] * data["intervalSeconds"], (
        "窗口 %ss 容不下 capacity*interval=%ss"
        % (data["windowSeconds"], data["capacity"] * data["intervalSeconds"])
    )


# ---------------- /api/requests ----------------
REQUEST_SCHEMA = {
    "time": (str,), "status": (str,),
    "promptTokens": (int,), "completionTokens": (int,),
    "decodeTps": (float, int), "promptTps": (float, int),
    "durationMs": (int,), "error": (str, type(None)),
}
ALLOWED_STATUS = {"done", "error", "cancelled"}


def test_requests_contract():
    data = get_json("/api/requests")
    types_ok(data, {"logFile": (str,), "sourceExists": (bool,), "items": (list,)}, "/api/requests")
    for item in data["items"]:
        types_ok(item, REQUEST_SCHEMA, "request item")
        assert item["status"] in ALLOWED_STATUS, item["status"]


def test_requests_has_no_unsupported_fields():
    """已复用 / 显存命中率 本 build 无单请求数据，契约里必须压根不存在这两个字段"""
    data = get_json("/api/requests")
    banned = {"cacheHitTokens", "cacheHitRatio", "vramHitRate"}
    for item in data["items"]:
        assert not (banned & set(item)), "不该出现的字段: %s" % (banned & set(item))


def test_requests_sorted_newest_first():
    times = [i["time"] for i in get_json("/api/requests")["items"]]
    assert times == sorted(times, reverse=True), times


def test_requests_prompt_and_eval_merge_into_one_row():
    """prompt 行和 eval 行必须归到同一条记录：有输出 token 就必须有解码速度。
    之前 task id 取错捕获组，导致每条记录只有 prompt 半边。"""
    for item in get_json("/api/requests")["items"]:
        if item["completionTokens"] > 0:
            assert item["decodeTps"] > 0, item
            assert item["durationMs"] > 0, item
        if item["status"] == "error":
            assert item["error"], item


# ---------------- /api/log 鉴权 ----------------
def test_log_requires_token():
    status, _ = request("/api/log?lines=10")
    assert status == 401, "无令牌应 401，实际 %s" % status


def test_log_rejects_wrong_token():
    status, _ = request("/api/log?lines=10", token="definitely-not-the-token")
    assert status == 401, "错令牌应 401，实际 %s" % status


def test_log_with_token_returns_lines():
    status, body = request("/api/log?lines=10", token=TOKEN)
    assert status == 200, (status, body[:160])
    data = json.loads(body)
    types_ok(data, {"logFile": (str,), "sourceExists": (bool,), "lines": (list,)}, "/api/log")
    assert len(data["lines"]) <= 10, len(data["lines"])
    for line in data["lines"]:
        assert isinstance(line, str), type(line)


def test_log_caps_line_count():
    status, body = request("/api/log?lines=99999", token=TOKEN)
    assert status == 200, status
    assert len(json.loads(body)["lines"]) <= 400, "单次最多 400 行"


# ---------------- /api/control 防重复启动 ----------------
def test_start_refuses_when_already_running():
    if not model_healthy():
        return "模型未运行，跳过（避免真的拉起模型）"
    status, body = request("/api/control", method="POST",
                           payload={"action": "start"}, token=TOKEN)
    assert status == 200, (status, body[:200])
    data = json.loads(body)
    assert data.get("code") == "already_running", "已在运行应返回 already_running: %s" % data
    assert data.get("ok") is False, data


def test_switch_rejects_unknown_profile():
    status, body = request("/api/control", method="POST",
                           payload={"action": "switch", "profile": "不存在的档位"},
                           token=TOKEN)
    assert status == 400, (status, body[:200])
    assert "profile" in json.loads(body).get("code", ""), body


def test_control_requires_token_for_switch():
    status, _ = request("/api/control", method="POST",
                        payload={"action": "switch", "profile": "x"})
    assert status == 401, status


def test_status_profile_matches_profiles_selected():
    status = get_json("/api/status")
    profiles = get_json("/api/profiles")
    assert status["profile"] == profiles["selected"], (status["profile"], profiles["selected"])


# ---------------- 端点必须来自档位（P0-1） ----------------
def test_profile_has_url_and_port():
    """档位要自带端点，否则"切档位"仍然探固定端口，多端口并存时监控对象是错的。"""
    for item in get_json("/api/profiles")["profiles"]:
        types_ok(item, {"url": (str,), "port": (str,)}, "profile 端点字段")
        assert item["url"].startswith("http://"), item["url"]
        tail = item["url"].rstrip("/").rsplit(":", 1)[-1]
        assert tail.isdigit(), "url 里没有端口: %s" % item["url"]
        assert str(item["port"]) == tail, (item["port"], item["url"])


def test_status_endpoint_is_selected_profile_url():
    status = get_json("/api/status")
    profiles = get_json("/api/profiles")
    chosen = [p for p in profiles["profiles"] if p["name"] == profiles["selected"]]
    assert chosen, profiles["selected"]
    assert status["endpoint"] == chosen[0]["url"], (status["endpoint"], chosen[0]["url"])


def test_status_data_actually_comes_from_that_endpoint():
    """不信任字段名，直接再问一次 status.endpoint 并报出同一个 n_ctx 才算数。

    两个档位都写 8080 时，前两条测试区分不出"数据来自档位端点"还是"数据来自硬编码端口"，
    这条把实际探到的地址和 /v1/models 的 n_ctx 对上，才是真证据。
    """
    status = get_json("/api/status")
    if not status["online"]:
        return "模型未运行，跳过"
    if status.get("demo"):
        return "演示端点为模拟地址，无真实进程可直探（防回退由 endpoint==url 契约承担）"
    url = status["endpoint"].rstrip("/") + "/v1/models"
    with urllib.request.urlopen(url, timeout=10) as response:
        models = json.loads(response.read().decode("utf-8", "replace"))
    meta = models["data"][0]["meta"]
    assert status["contextWindow"] == meta["n_ctx"], (status["contextWindow"], meta["n_ctx"])
    assert status["model"] == models["data"][0]["id"], (status["model"], models["data"][0]["id"])


def test_status_recognized_flag():
    """实际运行的模型不在档位表里时，必须报 recognized=false，
    而不是继续顶着某个档位的身份显示数据（这就是"错得很像对的"）。"""
    status = get_json("/api/status")
    types_ok(status, {"recognized": (bool,)}, "/api/status.recognized")
    if not status["online"] or not status["model"]:
        return
    names = [p["model"] for p in get_json("/api/profiles")["profiles"]]
    def norm(v):
        return v.lower().replace("-", "").replace("_", "")
    matched = norm(status["model"]) in [norm(n) for n in names if n]
    assert status["recognized"] == matched, (status["recognized"], matched, status["model"], names)


# ---------------- 采集缓存（P1-1） ----------------
def test_status_exposes_sampled_at():
    types_ok(get_json("/api/status"), {"sampledAt": (int,)}, "/api/status.sampledAt")


def test_two_rapid_status_calls_share_one_sample():
    """两次紧邻的请求必须落在同一次采样上。

    这条是"缓存真的生效"的唯一外部证据：以前每次 /api/status 都会
    起一个 nvidia-smi（实测 95ms）并可能起一次 PowerShell 全表扫描（843ms），
    手机 2 秒轮询 + 历史采样线程就是两套重复劳动。
    """
    first = get_json("/api/status")
    second = get_json("/api/status")
    assert first["sampledAt"] == second["sampledAt"], (
        "两次请求各自重新采集了：%s vs %s" % (first["sampledAt"], second["sampledAt"]))
    assert first["sampledAt"] > 0, first["sampledAt"]


def test_sampled_at_advances():
    """缓存不能变成永久陈旧：跨过一个采样间隔后时间戳必须前进。"""
    start = get_json("/api/status")["sampledAt"]
    deadline = time.time() + 8
    while time.time() < deadline:
        time.sleep(1)
        if get_json("/api/status")["sampledAt"] != start:
            return
    raise AssertionError("sampledAt 在 8 秒内没有前进，采样线程可能停了")


def test_history_carries_gpu_power():
    """功耗进了采样点，前端才画得出曲线；以前它只在 status 里有。"""
    points = get_json("/api/history")["points"]
    if not points:
        return "历史缓冲为空，跳过"
    types_ok(points[-1], {"gpuPowerW": (float, int)}, "history point.gpuPowerW")


# ---------------- /api/launch 启动配置 ----------------
LAUNCH_SCHEMA = {
    "engine": (str,), "online": (bool,), "pid": (int,), "port": (str,),
    "args": (dict,), "model_path": (str,), "meta": (dict,),
    "weight_mib": (float, int), "ctx": (int,), "cache_type": (str,),
    "kv_per_token_bytes": (int,), "kv_mib": (float, int), "kv_source": (str,),
    "ngl": (int,), "cpu_layers": (int,), "batch": (int,), "ubatch": (int,),
    "threads": (int,), "flash_attn": (str,), "mmproj_path": (str,),
    "mmproj_offloaded": (bool,), "overrides": (dict,),
}


def test_launch_requires_token():
    status, _ = request("/api/launch")
    assert status == 401, status


def test_launch_contract():
    status, body = request("/api/launch", token=TOKEN)
    assert status == 200, (status, body[:160])
    types_ok(json.loads(body), LAUNCH_SCHEMA, "/api/launch")


def test_launch_estimate_monotonic_in_ctx():
    def kv(ctx):
        status, body = request("/api/launch/estimate?ctx=%d" % ctx, token=TOKEN)
        assert status == 200, (status, body[:160])
        return json.loads(body)["kv_mib"]
    small, big = kv(32768), kv(65536)
    assert big >= small * 1.9, (small, big)


def test_launch_estimate_predict_matches_actual_when_same():
    status, body = request("/api/launch", token=TOKEN)
    snap = json.loads(body)
    if not snap["online"] or snap["engine"] == "strata":
        return "模型未运行或 strata 档，跳过差分自洽"
    status, body = request("/api/launch/estimate?ctx=%d&cache=%s" % (snap["ctx"], snap["cache_type"]),
                           token=TOKEN)
    est = json.loads(body)
    assert est["predicted_mib"] is not None, est
    assert abs(est["predicted_mib"] - est["baseline_used_mib"]) <= 2, est


def test_launch_config_requires_token():
    status, _ = request("/api/launch-config", method="POST", payload={"updates": {}})
    assert status == 401, status


def test_launch_config_rejects_unknown_flag():
    status, body = request("/api/launch-config", method="POST",
                           payload={"updates": {"--definitely-not-a-flag": "1"}}, token=TOKEN)
    assert status == 400, (status, body[:160])
    assert json.loads(body)["code"] == "invalid_flag", body


def test_launch_config_rejects_out_of_range():
    status, body = request("/api/launch-config", method="POST",
                           payload={"updates": {"--ctx-size": "99999999"}}, token=TOKEN)
    assert status == 400, (status, body[:160])


def test_launch_config_noop_does_not_write():
    status, body = request("/api/launch-config", method="POST",
                           payload={"updates": {}}, token=TOKEN)
    assert status == 200, (status, body[:160])
    assert json.loads(body)["code"] == "unchanged", body


def strata_profile_name():
    profiles = get_json("/api/profiles")["profiles"]
    return next((p["name"] for p in profiles if "strata" in p["name"].lower()), None)


def test_strata_unsafe_flag_rejected():
    name = strata_profile_name()
    if not name:
        return "无 strata 档位，跳过"
    status, body = request("/api/launch-config", method="POST",
                           payload={"profile": name,
                                    "updates": {"--expert-cache": "auto"}}, token=TOKEN)
    assert status == 400, (status, body[:160])
    assert json.loads(body)["code"] == "invalid_flag", body


def test_strata_console_prefix_boundary():
    status, body = request("/strata-bogus", token=TOKEN)
    assert status == 404, (status, body[:160])


def test_strata_console_same_origin_proxy():
    if not is_demo():
        status, body = request("/api/launch", token=TOKEN)
        snap = json.loads(body)
        if status != 200 or not snap.get("online") or snap.get("engine") != "strata":
            return "strata 未在线，跳过控制台代理"
    status, body = request("/strata/", token=TOKEN)
    assert status == 200, (status, body[:160])
    assert "Strata" in body, body[:200]
    status, body = request("/strata/web/tokens.css", token=TOKEN)
    assert status == 200, (status, body[:160])


# ---------------- 演示模式专属（CI 无 GPU 真跑） ----------------
def test_demo_budget_gate():
    if not is_demo():
        return "非演示模式，跳过"
    name = next((p["name"] for p in get_json("/api/profiles")["profiles"]
                 if "strata" not in p["name"].lower()), None)
    assert name, "演示档位缺失"
    def risk(ctx):
        status, body = request("/api/launch/estimate?profile=%s&ctx=%d" % (name, ctx), token=TOKEN)
        assert status == 200, (status, body[:160])
        return json.loads(body)["risk"]
    assert risk(131072) is True, "131072 应越线判险"
    assert risk(114688) is False, "114688 应在安全余量内"


def test_demo_override_pending_until_restart():
    if not is_demo():
        return "非演示模式，跳过"
    status, body = request("/api/launch", token=TOKEN)
    snap = json.loads(body)
    if snap["engine"] == "strata":
        return "当前选中 strata 档，跳过 llama pending 语义"
    original = snap["ctx"]
    status, body = request("/api/launch-config", method="POST",
                           payload={"updates": {"--ctx-size": "131072"}}, token=TOKEN)
    assert status == 200 and json.loads(body)["code"] == "saved", body[:200]
    status, body = request("/api/launch", token=TOKEN)
    after = json.loads(body)
    assert after["ctx"] == original, "未重启生效参数不应变: %s" % after["ctx"]
    assert after["overrides"].get("--ctx-size") == "131072", after["overrides"]
    status, body = request("/api/launch-config", method="POST",
                           payload={"updates": {"--ctx-size": None}}, token=TOKEN)
    assert status == 200 and json.loads(body)["code"] == "saved", body[:200]
    status, body = request("/api/launch", token=TOKEN)
    assert json.loads(body)["overrides"] == {}, "null 应删除 override"


if __name__ == "__main__":
    tests = [
        ("status 字段与类型", test_status_contract),
        ("status 数值范围自洽", test_status_ranges_are_consistent),
        ("profiles 字段与类型", test_profiles_contract),
        ("selected 必须在档位列表里", test_selected_profile_is_in_list),
        ("history 字段与容量上限", test_history_contract),
        ("history 时间戳严格递增", test_history_time_is_strictly_increasing),
        ("history 窗口与容量自洽", test_history_window_matches_capacity),
        ("requests 字段与状态枚举", test_requests_contract),
        ("requests 不含无数据支撑的字段", test_requests_has_no_unsupported_fields),
        ("requests 按时间倒序", test_requests_sorted_newest_first),
        ("requests prompt/eval 合并成一条", test_requests_prompt_and_eval_merge_into_one_row),
        ("log 无令牌 401", test_log_requires_token),
        ("log 错令牌 401", test_log_rejects_wrong_token),
        ("log 带令牌返回行", test_log_with_token_returns_lines),
        ("log 行数上限 400", test_log_caps_line_count),
        ("start 已在运行时拒绝重复启动", test_start_refuses_when_already_running),
        ("switch 未知档位 400", test_switch_rejects_unknown_profile),
        ("switch 需要令牌", test_control_requires_token_for_switch),
        ("status.profile 与 profiles.selected 一致", test_status_profile_matches_profiles_selected),
        ("档位自带 url 与 port", test_profile_has_url_and_port),
        ("status.endpoint 等于所选档位的 url", test_status_endpoint_is_selected_profile_url),
        ("status 数据确实来自该端点", test_status_data_actually_comes_from_that_endpoint),
        ("recognized 标记与实际模型匹配", test_status_recognized_flag),
        ("status 暴露 sampledAt", test_status_exposes_sampled_at),
        ("两次快速请求共用一次采样", test_two_rapid_status_calls_share_one_sample),
        ("sampledAt 会前进", test_sampled_at_advances),
        ("历史点带 gpuPowerW", test_history_carries_gpu_power),
        ("launch 需要令牌", test_launch_requires_token),
        ("launch 字段与类型", test_launch_contract),
        ("estimate KV 随 ctx 单调", test_launch_estimate_monotonic_in_ctx),
        ("estimate 同配置差分等于实测", test_launch_estimate_predict_matches_actual_when_same),
        ("launch-config 需要令牌", test_launch_config_requires_token),
        ("launch-config 未知 flag 400", test_launch_config_rejects_unknown_flag),
        ("launch-config 超范围 400", test_launch_config_rejects_out_of_range),
        ("launch-config noop 不写盘", test_launch_config_noop_does_not_write),
        ("strata 不安全 flag 拒写", test_strata_unsafe_flag_rejected),
        ("strata 控制台前缀边界 404", test_strata_console_prefix_boundary),
        ("strata 控制台同源代理", test_strata_console_same_origin_proxy),
        ("demo 预算闸门 131072 红 / 114688 绿", test_demo_budget_gate),
        ("demo override 重启前 pending", test_demo_override_pending_until_restart),
    ]
    print("== test_api_contract ==")
    for name, fn in tests:
        check(name, fn)
    print("\n通过 %d · 跳过 %d · 失败 %d" % (len(PASSED), len(SKIPPED), len(FAILED)))
    for line in FAILED:
        print("  FAIL", line)
    raise SystemExit(1 if FAILED else 0)
