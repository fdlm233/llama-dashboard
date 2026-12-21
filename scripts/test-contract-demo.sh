#!/usr/bin/env bash
# HTTP 契约测试跑在演示实例上：无 GPU/模型/现网配置，CI 同款。
# 起 DEMO_MODE=1 临时实例 → 跑 test_api_contract.py → 杀进程清场。
set -euo pipefail
cd "$(dirname "$0")/.."
REPO="$(pwd)"

[ -f build/llama-dashboard.jar ] || bash build.sh

TMP="$(mktemp -d)"
PORT="${CONTRACT_DEMO_PORT:-18099}"
cleanup() {
    if [ -f "$TMP/pid" ]; then
        kill "$(cat "$TMP/pid")" 2>/dev/null || true
    fi
    rm -rf "$TMP"
}
trap cleanup EXIT

(cd "$TMP" && exec env DEMO_MODE=1 DASHBOARD_PORT="$PORT" \
    LLAMA_DASHBOARD_CONFIG="$TMP/config.json" \
    CONTROL_TOKEN_FILE="$TMP/token.txt" \
    LLAMA_SELECTION_FILE="$TMP/sel.txt" \
    java -jar "$REPO/build/llama-dashboard.jar" >"$TMP/out.log" 2>&1) &
echo $! > "$TMP/pid"

for _ in $(seq 1 40); do
    if curl -sf "http://127.0.0.1:$PORT/api/status" >/dev/null 2>&1; then
        break
    fi
    sleep 0.5
done
curl -sf "http://127.0.0.1:$PORT/api/status" >/dev/null || {
    echo "演示实例未就绪:" >&2
    cat "$TMP/out.log" >&2
    exit 1
}

DASHBOARD_URL="http://127.0.0.1:$PORT" CONTROL_TOKEN="$(cat "$TMP/token.txt")" \
    python3 test_api_contract.py

# 写盘隔离的外部证据：pending 契约写过盘，且只落在临时工作目录
[ -f "$TMP/demo-launch-overrides.json" ] || {
    echo "演示写盘未落临时目录，隔离语义可疑" >&2
    exit 1
}
echo "契约通过，演示写盘隔离确认: $TMP/demo-launch-overrides.json"
