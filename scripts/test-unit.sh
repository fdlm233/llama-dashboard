#!/usr/bin/env bash
# 纯函数单测：无 GPU、无模型、无运行中服务。写盘语义全部落临时目录。
set -euo pipefail
cd "$(dirname "$0")/.."

[ -d build/classes ] || bash build.sh

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

javac -encoding UTF-8 -cp build/classes -d "$TMP/classes" tests/java/*.java

LAUNCH_OVERRIDES="$TMP/overrides.json" \
STRATA_CONFIG="$TMP/strata.json" \
LLAMA_DASHBOARD_CONFIG="$TMP/config.json" \
  java -cp "build/classes:$TMP/classes" TestLaunchProbe
