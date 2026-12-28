#!/bin/bash
# 换核心后的验证(服务器上跑): 状态 / smoke / 经 8788 的 Range 语义 / 账号云端库 / 采样器 / 异常日志
# 用法: scp scripts/verify_core_deploy.sh aaron@192.168.11.120:/tmp/ && ssh … 'bash /tmp/verify_core_deploy.sh'
U=$(awk -F": " '/^Basic Auth 用户/{u=$2} END{print u}' /opt/hongguo/data/lan-auth.txt)
P=$(awk -F": " '/^密码/{p=$2} END{print p}' /opt/hongguo/data/lan-auth.txt)
B=http://127.0.0.1:8788
echo "=== 状态"; echo "core $(systemctl is-active hongguo-core) web $(systemctl is-active hongguo-web) | $(curl -s -m 5 http://127.0.0.1:8797/api/v1/status | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d.get("version"), "ok", d.get("ok"))') | sha $(sha256sum /opt/hongguo/bin/hongguotv-core | cut -c1-16)"
echo "=== smoke.sh"; bash /opt/hongguo/scripts/smoke.sh http://127.0.0.1:8787 2>&1 | tail -1
SID=$(curl -s --user "$U:$P" -m 60 "$B/feed?channel=recommend" | python3 -c 'import sys,json; print(json.load(sys.stdin)["items"][1]["series_id"])')
VID=$(curl -s --user "$U:$P" -m 60 "$B/episodes?series_id=$SID" | python3 -c 'import sys,json; print(json.load(sys.stdin)["episodes"][0]["vid"])')
S="$B/stream?series_id=$SID&vid=$VID&quality=1080P"
LEN=$(curl -s --user "$U:$P" -m 60 -H 'Range: bytes=0-0' -D - -o /dev/null "$S" | grep -i content-range | tr -d '\r' | sed -E 's#.*/([0-9]+).*#\1#')
echo "=== 直打核心 play/info(full): $(curl -s -m 180 "http://127.0.0.1:8797/api/v1/play/info?series_id=$SID&vid=$VID&quality=1080P&fallback=1" | python3 -c 'import sys,json; d=json.load(sys.stdin); print("ok" if d.get("ok") else d.get("error"))')  总长 $LEN"
echo "Range 0-0:   $(curl -s --user "$U:$P" -m 60 -H 'Range: bytes=0-0' -o /dev/null -w '%{http_code} %{size_download}B' "$S")  (期望 206 1B)"
echo "Range 头段:  $(curl -s --user "$U:$P" -m 60 -H 'Range: bytes=0-65535' -o /dev/null -w '%{http_code} %{size_download}B' "$S")  (期望 206 65536B)"
echo "Range 中段:  $(curl -s --user "$U:$P" -m 60 -H "Range: bytes=$((LEN/2))-$((LEN/2+65535))" -o /dev/null -w '%{http_code} %{size_download}B' "$S")  (期望 206 65536B)"
echo "Range 尾段:  $(curl -s --user "$U:$P" -m 60 -H "Range: bytes=$((LEN-1048576))-$((LEN-1))" -o /dev/null -w '%{http_code} %{size_download}B' "$S")  (期望 206 1048576B)"
echo "If-Range 旧: $(curl -s --user "$U:$P" -m 60 -H 'Range: bytes=0-99' -H 'If-Range: "bogus"' -o /dev/null -w '%{http_code} %{size_download}B' "$S")  (期望 200 ${LEN}B)"
echo "整集读完:    $(curl -s --user "$U:$P" -m 600 "$S" -o /dev/null -w '%{http_code} %{size_download}B %{speed_download}B/s')  (期望 200 ${LEN}B)"
echo "=== 账号/云端库"
curl -s --user "$U:$P" -m 60 "$B/desktop/account/status" | python3 -c 'import sys,json; d=json.load(sys.stdin); print("status: loggedIn", d.get("loggedIn"), "phase", d.get("phase"))'
curl -s --user "$U:$P" -m 120 "$B/desktop/account/remote" | python3 -c 'import sys,json; d=json.load(sys.stdin); print("remote: history", len(d.get("history") or []), "/", d.get("historyTotal"), "favorites", len(d.get("favorites") or []), "ok", d.get("historyOk"), d.get("favoritesOk"), "err", d.get("error"))'
echo "=== 核心日志(本次启动后, 异常行)"; sudo -n journalctl -u hongguo-core --since "-4min" --no-pager 2>/dev/null | grep -i -E "error|fail|empty|invalid" | grep -v "listening" | tail -4 | cut -c1-180
echo "残留测试实例: $(pgrep -fc 'hongguotv-core.*--port 879[89]' || echo 0)"
