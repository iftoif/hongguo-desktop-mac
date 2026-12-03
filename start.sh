#!/bin/zsh
# 红果桌面版 · macOS 启动器
# 用法: ./start.sh [端口] [--engine go|unidbg] [--core-port 8797] [--core-path PATH] [--no-browser]
#   默认引擎 = go(本地维护: aston314/hongguo-tv 的 Go 核心, 不需要 Java)
#   --engine unidbg = 旧签名链(需 JDK17+), 仅作回退
set -euo pipefail
HERE="${0:A:h}"
PORT=8787
if [[ "${1:-}" =~ ^[0-9]+$ ]]; then PORT="$1"; shift; fi   # ./start.sh --no-browser(不带端口) 以前会把 --no-browser 当端口

ENGINE="go"
for a in "$@"; do
  case "$a" in --engine=unidbg) ENGINE="unidbg" ;; --engine=go) ENGINE="go" ;; --engine) ENGINE="__next" ;; *) if [ "$ENGINE" = "__next" ]; then ENGINE="$a"; fi ;; esac
done

# Python venv(首次自动创建; fastapi/uvicorn 两种引擎都要, 其余是旧 unidbg 链的依赖)
if [ ! -x "$HERE/venv/bin/python" ]; then
  echo "[start] 创建 venv…"
  uv venv --python 3.11 "$HERE/venv"
  "$HERE/venv/bin/python" -m ensurepip 2>/dev/null || true
  uv pip install --python "$HERE/venv/bin/python" \
    "requests==2.34.2" "fastapi==0.141.1" "uvicorn[standard]==0.52.4" \
    "pycryptodome==3.23.0" "av==18.1.1" "curl_cffi"   # av 18.1.0 被 yank(音频双释放崩溃), 升到修复版
fi

# Go 引擎: 没有现成二进制且未指定路径时, 先用 scripts/build-core.sh 构建
if [ "$ENGINE" = "go" ] && [ -z "${HONGGUO_CORE_PATH:-}" ] \
   && [ ! -x "$HERE/bin/hongguotv-core" ] && [ ! -x "$HERE/../bin/hongguotv-core" ]; then
  echo "[start] 未找到 bin/hongguotv-core, 尝试构建 …"
  bash "$HERE/scripts/build-core.sh" || { echo "[start] 构建核心失败, 见上方说明"; exit 1; }
fi

# Java: 只有旧 unidbg 引擎需要
if [ "$ENGINE" = "unidbg" ]; then
  JAVA="${HONGGUO_JAVA:-}"
  if [ -z "$JAVA" ]; then
    if [ -x "$HERE/../runtime/jdk-17.0.2.jdk/Contents/Home/bin/java" ]; then
      JAVA="$HERE/../runtime/jdk-17.0.2.jdk/Contents/Home/bin/java"
    elif command -v java >/dev/null; then
      JAVA="$(command -v java)"
    fi
  fi
  export HONGGUO_JAVA="$JAVA"
fi

exec "$HERE/venv/bin/python" "$HERE/start_mac.py" --port "$PORT" "$@"
