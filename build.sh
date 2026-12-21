#!/usr/bin/env bash
# 一条命令构建：javac → jar。只需要 JDK 17+，无任何第三方依赖。
set -euo pipefail
cd "$(dirname "$0")"

OUT=build
rm -rf "$OUT/classes"
mkdir -p "$OUT/classes"

javac -encoding UTF-8 -d "$OUT/classes" src/*.java
cp src/dashboard.html "$OUT/classes/"
jar cfe "$OUT/llama-dashboard.jar" LlamaDashboard -C "$OUT/classes" .

echo "构建完成: $OUT/llama-dashboard.jar"
echo "运行: java -jar $OUT/llama-dashboard.jar  (首次运行自动生成 config.json 与控制令牌)"
