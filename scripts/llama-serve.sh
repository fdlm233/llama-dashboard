#!/usr/bin/env bash
# llama.cpp / Strata 统一启动器模板。所有路径可用环境变量覆盖，默认 $HOME 相对。
# 部署：复制到 ~/bin/llama-serve.sh；节点专属值写环境或改默认值，不改结构。
set -euo pipefail

WORKSPACE="${LLAMA_WORKSPACE:-$HOME/workspace}"
MODEL_DIR="${LLAMA_MODEL_DIR:-$WORKSPACE/models}"
BIN="${LLAMA_BIN:-$WORKSPACE/llama.cpp/build-novmm-595/bin/llama-server}"
CUDA_LIB="${LLAMA_CUDA_LIB:-$WORKSPACE/cuda-12.9-p/targets/x86_64-linux/lib}"
SELECTION_FILE="${LLAMA_PROFILE_SELECTION:-$HOME/llama-dashboard/profile-selection.txt}"
DEFAULT_PROFILE="${LLAMA_DEFAULT_PROFILE:-qwen3.8-27b}"
HOST="${LLAMA_HOST:-127.0.0.1}"
PORT="${LLAMA_PORT:-8080}"
STRATA_BIN="${STRATA_BIN:-$HOME/.local/bin/strata}"
STRATA_PROFILE="${STRATA_PROFILE:-$HOME/.local/state/strata/launch/balanced-128k.json}"

export LD_LIBRARY_PATH="$CUDA_LIB:${LD_LIBRARY_PATH:-}"

selected=""
if [ -r "$SELECTION_FILE" ]; then
  selected="$(head -n 1 "$SELECTION_FILE" | tr -d '\r' | xargs || true)"
fi
if [ -z "$selected" ]; then
  selected="$DEFAULT_PROFILE"
fi

normalize() {
  printf '%s' "$1" | tr '[:upper:]' '[:lower:]' | tr -d -- '-_ '
}

key="$(normalize "$selected")"

if [[ "$key" == *strata* ]]; then
  printf '%s\n' "llama-serve profile=qwen4-strata selection=$selected (strata engine)"
  exec env -u LD_LIBRARY_PATH "$STRATA_BIN" serve \
    --profile "$STRATA_PROFILE" \
    --host 0.0.0.0 --port "$PORT"
fi

QWEN3_MODEL="$MODEL_DIR/Qwen3.8-27B.Q4_K_M.gguf"
QWEN3_MMPROJ="$MODEL_DIR/Qwen3.8-27B.mmproj-q8_0.gguf"
QWEN4_MODEL="$MODEL_DIR/Qwen4-35B-A3B-Q4_K_M-00001-of-00003.gguf"
QWEN4_DRAFT="$MODEL_DIR/mtp-Qwen4-35B-A3B-Q8_0.gguf"
GEMMA_MODEL="$MODEL_DIR/gemma-3-27b-it-Q4_K_M.gguf"
GEMMA_MMPROJ="$MODEL_DIR/gemma-3-27b-mmproj-F16.gguf"
GEMMA_TEMPLATE="$MODEL_DIR/gemma3_tolerant.jinja"

common=(
  --host "$HOST"
  --port "$PORT"
  --metrics
  --parallel 1
  --cont-batching
  --cache-ram 2560
  --flash-attn on
  --cache-type-k q8_0
  --cache-type-v q8_0
)

choose() {
  case "$1" in
    *qwen4*|*35b*|*a3b*)
      PROFILE_NAME="qwen4-35b-a3b"
      CTX=49152
      if [ ! -f "$QWEN4_MODEL" ]; then
        echo "missing Qwen4 model: $QWEN4_MODEL" >&2
        return 1
      fi
      ARGS=(
        -m "$QWEN4_MODEL"
        --alias "$QWEN4_MODEL"
        -ngl auto
        --cpu-moe
        --fit on
        --fit-target 1024
        --ctx-size "$CTX"
        --batch-size 1024
        --ubatch-size 256
        --no-mmproj
        --no-reasoning-preserve
      )
      if [ -f "$QWEN4_DRAFT" ]; then
        ARGS+=(--model-draft "$QWEN4_DRAFT" --spec-type draft-mtp --spec-draft-n-max 2 --spec-draft-ngl auto --spec-draft-n-ubatch 64)
      fi
      ;;
    *gemma3*|*gemma*)
      PROFILE_NAME="gemma3-27b"
      CTX=102400
      if [ ! -f "$GEMMA_MODEL" ]; then
        echo "missing Gemma3 model: $GEMMA_MODEL" >&2
        return 1
      fi
      ARGS=(
        -m "$GEMMA_MODEL"
        --alias "$GEMMA_MODEL"
        -ngl auto
        --fit on
        --fit-target 1024
        --ctx-size "$CTX"
        --batch-size 1024
        --ubatch-size 256
      )
      if [ -f "$GEMMA_MMPROJ" ]; then
        ARGS+=(--mmproj "$GEMMA_MMPROJ" --no-mmproj-offload --image-min-tokens 256 --image-max-tokens 256 --mtmd-batch-max-tokens 256)
      fi
      if [ -f "$GEMMA_TEMPLATE" ]; then
        ARGS+=(--jinja --chat-template-file "$GEMMA_TEMPLATE")
      fi
      ;;
    *)
      PROFILE_NAME="qwen3.8-27b"
      CTX=102400
      if [ ! -f "$QWEN3_MODEL" ]; then
        echo "missing Qwen3.8 model: $QWEN3_MODEL" >&2
        return 1
      fi
      ARGS=(
        -m "$QWEN3_MODEL"
        --alias "$QWEN3_MODEL"
        -ngl 99
        --ctx-size "$CTX"
        --no-reasoning-preserve
      )
      if [ -f "$QWEN3_MMPROJ" ]; then
        ARGS+=(--mmproj "$QWEN3_MMPROJ" --no-mmproj-offload --image-min-tokens 1024 --image-max-tokens 2116)
      fi
      ;;
  esac
}

if ! choose "$key"; then
  echo "profile '$selected' unavailable, falling back to $DEFAULT_PROFILE" >&2
  choose "$(normalize "$DEFAULT_PROFILE")"
fi

# 看板写入的差量 override 追加在最末：llama.cpp 参数 last-wins，基础命令一字不动。
# Strata 档不走这里（它的参数在 launch json 三表里，由看板服务端同步改写）。
OVERRIDES_FILE="${LAUNCH_OVERRIDES:-$HOME/.config/llama-dashboard/launch-overrides.json}"
extra=()
if [ -r "$OVERRIDES_FILE" ] && command -v python3 >/dev/null 2>&1; then
  mapfile -d '' -t extra < <(python3 - "$OVERRIDES_FILE" "$PROFILE_NAME" <<'PY'
import json, sys
try:
    with open(sys.argv[1], encoding="utf-8") as f:
        ov = json.load(f).get(sys.argv[2], {})
except Exception:
    ov = {}
out = []
for flag, value in ov.items():
    if value is None:
        continue
    out.append(flag)
    out.append(str(value))
sys.stdout.write("\0".join(out))
PY
  )
fi

printf '%s\n' "llama-serve profile=$PROFILE_NAME selection=$selected ctx=$CTX overrides=${#extra[@]}"
if [ "${LLAMA_SERVE_DRYRUN:-0}" = "1" ]; then
  printf 'DRYRUN %s' "$BIN"
  printf ' %s' "${ARGS[@]}" "${common[@]}" ${extra[@]+"${extra[@]}"}
  printf '\n'
  exit 0
fi
exec "$BIN" "${ARGS[@]}" "${common[@]}" ${extra[@]+"${extra[@]}"}
