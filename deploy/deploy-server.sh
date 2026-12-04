#!/usr/bin/env bash
# 服务器部署(192.168.11.120, Ubuntu x86_64, systemd):
#   /opt/hongguo/            本仓库(不含 venv/data/.git) + bin/hongguotv-core(linux/amd64)
#   /opt/hongguo/venv        Python venv(FastAPI/uvicorn/requests…)
#   hongguo-core.service     Go 核心 127.0.0.1:8797
#   hongguo-web.service      FastAPI+UI 127.0.0.1:8787
# 反向代理(1Panel OpenResty)不在本脚本内改, 见 deploy/openresty-snippet.conf —— 需单独确认后手动加。
#
# 用法: deploy/deploy-server.sh [--host aaron@192.168.11.120] [--yes]
#   默认只做演练(dry-run: 打印将要做的事); --yes 才真正改服务器。
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
HOST="aaron@192.168.11.120"
REMOTE="/opt/hongguo"
DOIT=0
while [ $# -gt 0 ]; do
  case "$1" in
    --host) HOST="$2"; shift ;;
    --yes) DOIT=1 ;;
    *) echo "unknown arg $1" >&2; exit 2 ;;
  esac
  shift
done
SSH=(ssh -o BatchMode=yes -o ConnectTimeout=10 "$HOST")
run(){ if [ $DOIT = 1 ]; then "$@"; else echo "[dry-run] $*"; fi; }

echo "== 0. 本机: linux/amd64 核心 =="
# 真部署总是重编(旧二进制存在不代表是最新补丁); 演练时缺二进制也不去编译
if [ $DOIT = 1 ] || [ ! -x "$HERE/bin/hongguotv-core-linux-amd64" ]; then
  run bash "$HERE/scripts/build-core.sh" --linux
fi
[ -x "$HERE/bin/hongguotv-core-linux-amd64" ] || { echo "缺少 bin/hongguotv-core-linux-amd64(先跑 scripts/build-core.sh --linux)"; exit 1; }

echo "== 1. 服务器: 目录 =="
# 远端目录属主取远端登录用户(在远端 id -un), 不能用本机用户名(ssh 别名/本机用户名≠远端时会 chown 失败)
run "${SSH[@]}" "sudo mkdir -p $REMOTE/bin $REMOTE/data && sudo chown -R \$(id -un):\$(id -gn) $REMOTE"

echo "== 2. 同步代码 + 二进制 =="
if [ $DOIT = 1 ]; then
  rsync -az --delete --exclude venv --exclude data --exclude 'bin/*' --exclude .git --exclude __pycache__ --exclude downloads \
    "$HERE/" "$HOST:$REMOTE/"
  rsync -az "$HERE/bin/hongguotv-core-linux-amd64" "$HOST:$REMOTE/bin/hongguotv-core"
  "${SSH[@]}" "chmod +x $REMOTE/bin/hongguotv-core"
else
  echo "[dry-run] rsync $HERE/ → $HOST:$REMOTE/ (排除 venv/data/bin/.git)"
fi

echo "== 3. 服务器: venv + 依赖 =="
run "${SSH[@]}" "cd $REMOTE && { [ -x venv/bin/python ] || python3 -m venv venv; } && venv/bin/python -m ensurepip -q >/dev/null 2>&1; venv/bin/pip install -q -i https://pypi.tuna.tsinghua.edu.cn/simple 'requests==2.34.2' 'fastapi==0.141.1' 'uvicorn[standard]==0.52.4' 'pycryptodome==3.23.0' 'av==18.1.1' curl_cffi && venv/bin/python -c 'import fastapi,uvicorn,requests,curl_cffi,Crypto,av; print(\"deps ok\", fastapi.__version__)'"

echo "== 4. 服务器: systemd 单元 =="
if [ $DOIT = 1 ]; then
  for u in hongguo-core hongguo-web; do
    scp -q "$HERE/deploy/$u.service" "$HOST:/tmp/$u.service"
    "${SSH[@]}" "sudo install -m 644 /tmp/$u.service /etc/systemd/system/$u.service && rm -f /tmp/$u.service"
  done
  # enable --now 对已在运行的服务不会重启 → 必须显式 restart, 否则服务器继续跑旧代码/旧二进制
  "${SSH[@]}" "sudo systemctl daemon-reload && sudo systemctl enable hongguo-core hongguo-web && sudo systemctl restart hongguo-core && sleep 3 && sudo systemctl restart hongguo-web && sleep 6 && systemctl --no-pager --lines=0 status hongguo-core hongguo-web | grep -E '●|Active:'"
else
  echo "[dry-run] install hongguo-core.service / hongguo-web.service → systemctl enable --now"
fi

echo "== 5. 服务器本机冒烟 =="
run "${SSH[@]}" "curl -s -m 5 http://127.0.0.1:8787/engine; echo; curl -s -m 60 -G http://127.0.0.1:8787/search --data-urlencode q=帐中香 | head -c 200; echo"
echo
echo "完成。对外暴露请另加 OpenResty 配置(deploy/openresty-snippet.conf), 不在本脚本范围内。"
