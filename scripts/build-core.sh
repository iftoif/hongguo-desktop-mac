#!/usr/bin/env bash
# 构建 hongguotv-core —— aston314/hongguo-tv 的 Go 核心(core/cmd/hongguotv), 本地维护的默认引擎。
#
# 产物:  bin/hongguotv-core              本机架构(macOS arm64 / Linux amd64 / Windows amd64.exe)
#        bin/hongguotv-core-linux-amd64  (--linux 时额外交叉编译, 给服务器/systemd 用)
#
# 依赖:  Go 1.25+(本机默认找 ~/tools/go/bin/go, 也可用 GO=/path/to/go 指定), git(首次拉源码)。
# 源码:  HONGGUO_TV_SRC 指定; 否则用 ../upstream/hongguo-tv(与本仓库并列的 fusion 工作区);
#        都没有就按 PINNED_COMMIT 浅克隆到 ../upstream/hongguo-tv。
# 用法:  scripts/build-core.sh [--linux] [--src DIR] [--out DIR]
#        --linux   额外交叉编译 Linux amd64 版本(服务器部署用)
# 更新上游: 改 PINNED_COMMIT 后重跑; 不要盲目追最新 —— 先跑通 scripts/smoke.sh 再换。
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PINNED_COMMIT="9bbed7c819c6547f950ebaeb0c7a25b348a12282"   # 2026-12-22 v0.2.194: 详情三级回退+native profile(承 0.2.190)、官方预约榜、AI 搜剧、云同步(历史/收藏分开对账+过滤已删/零 id)、resolver bundle 刷新; 0003 随 cloud.go 改动重做
UPSTREAM="https://github.com/aston314/hongguo-tv.git"

OUT="$HERE/bin"
SRC="${HONGGUO_TV_SRC:-}"
USER_SRC="${HONGGUO_TV_SRC:+1}"   # 用户自己指定的源码目录(--src / 环境变量): 不做 pinned 对齐与清理
WANT_LINUX=0
while [ $# -gt 0 ]; do
  case "$1" in
    --linux) WANT_LINUX=1 ;;
    --src) SRC="$2"; USER_SRC=1; shift ;;
    --out) OUT="$2"; shift ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
  shift
done

# 1) Go 工具链
GO="${GO:-}"
if [ -z "$GO" ]; then
  if command -v go >/dev/null 2>&1; then GO="$(command -v go)"
  elif [ -x "$HOME/tools/go/bin/go" ]; then GO="$HOME/tools/go/bin/go"
  else echo "[build-core] 找不到 Go 1.25+: 装 Go 或用 GO=/path/to/go 指定 (https://go.dev/dl/)"; exit 1; fi
fi
"$GO" version

# 2) 源码
if [ -z "$SRC" ]; then
  for c in "$HERE/../upstream/hongguo-tv" "$HERE/../hongguo-tv"; do
    [ -f "$c/core/cmd/hongguotv/main.go" ] && { SRC="$c"; break; }
  done
fi
if [ -z "$SRC" ]; then
  SRC="$HERE/../upstream/hongguo-tv"
  echo "[build-core] 克隆上游 → $SRC"
  mkdir -p "$(dirname "$SRC")"
  git init -q "$SRC"
  git -C "$SRC" remote add origin "$UPSTREAM" 2>/dev/null || true
  git -C "$SRC" fetch -q --depth 1 origin "$PINNED_COMMIT"
  git -C "$SRC" checkout -q FETCH_HEAD
fi
[ -f "$SRC/core/cmd/hongguotv/main.go" ] || { echo "[build-core] $SRC 不是 hongguo-tv 源码"; exit 1; }
# iCloud「优化储存」会把源码树里不常碰的文件腾成 dataless 占位, git mmap 直接报 "Resource deadlock avoided"
# (2026-12-22 实测腾了 183 个, 连 go.mod 和 pack 索引都在) → 动 git 之前先拉回来
if command -v brctl >/dev/null 2>&1 && [ -d "$SRC" ]; then
  n=$(find "$SRC" -type f -flags +dataless 2>/dev/null | wc -l | tr -d ' ')
  if [ "$n" != 0 ]; then
    echo "[build-core] iCloud 腾空了 $n 个源码文件, 拉回来..."
    find "$SRC" -type f -flags +dataless -print0 2>/dev/null | xargs -0 brctl download 2>/dev/null
    for i in $(seq 1 30); do [ "$(find "$SRC" -type f -flags +dataless 2>/dev/null | wc -l | tr -d ' ')" = 0 ] && break; sleep 2; done
    echo "[build-core] 还剩 $(find "$SRC" -type f -flags +dataless 2>/dev/null | wc -l | tr -d ' ') 个 dataless"
  fi
fi
# 托管的浅克隆: 对齐到 PINNED_COMMIT(改了 PINNED 再跑不能还编旧提交); 用户自己用 --src 指定的不动
if [ -z "$USER_SRC" ] && [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null)" != "$PINNED_COMMIT" ] && [ -d "$SRC/.git" ]; then
  echo "[build-core] 源码不在 pinned 提交, 对齐 → ${PINNED_COMMIT:0:12}"
  # -f: 上次跑打过的补丁会让工作区是脏的, 不加 -f 会 checkout 失败
  git -C "$SRC" fetch -q --depth 1 origin "$PINNED_COMMIT" && git -C "$SRC" checkout -f -q FETCH_HEAD && git -C "$SRC" clean -fdq
fi
# fusion 补丁: patches/*.patch 逐个应用(已应用的跳过; 上游改了导致冲突的只告警)
for p in "$HERE"/patches/*.patch; do
  [ -f "$p" ] || continue
  if git -C "$SRC" apply --check "$p" 2>/dev/null; then git -C "$SRC" apply "$p"; echo "[build-core] 应用补丁 $(basename "$p")"
  elif git -C "$SRC" apply --check -R "$p" 2>/dev/null; then echo "[build-core] 补丁已在源码中: $(basename "$p")"
  else echo "[build-core] ✗ 补丁无法应用(上游可能已改, 需人工核对): $(basename "$p")"; exit 1; fi   # 不能悄悄编出没打补丁的核心
done
HEAD_SHA="$(git -C "$SRC" rev-parse HEAD 2>/dev/null || echo unknown)"
echo "[build-core] 源码 $SRC @ ${HEAD_SHA:0:12} (pinned ${PINNED_COMMIT:0:12})"

# 4) 构建(CGO_ENABLED=0: 静态链接, 服务器 systemd 直接跑, 不依赖 libc 版本)
mkdir -p "$OUT"; OUT="$(cd "$OUT" && pwd)"   # 绝对化: 下面要 cd 到源码目录, 相对路径会写错地方
cd "$SRC"
VERSION="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["version_name"])' "$SRC/desktop/release.json" 2>/dev/null || echo dev)"
VERSION="$VERSION-fusion"
LDFLAGS="-s -w -X main.version=$VERSION"
CGO_ENABLED=0 "$GO" build -trimpath -ldflags "$LDFLAGS" -o "$OUT/hongguotv-core" ./core/cmd/hongguotv
echo "[build-core] ✅ $OUT/hongguotv-core ($("$GO" version | awk '{print $3}'), $VERSION)"

if [ "$WANT_LINUX" = 1 ]; then
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO" build -trimpath -ldflags "$LDFLAGS" \
    -o "$OUT/hongguotv-core-linux-amd64" ./core/cmd/hongguotv
  echo "[build-core] ✅ $OUT/hongguotv-core-linux-amd64 (服务器部署用)"
fi
echo "[build-core] 校验: file $OUT/hongguotv-core"
file "$OUT/hongguotv-core"
