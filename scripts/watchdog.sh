#!/bin/bash
# 红果核心看门狗(fusion)——在服务器上由 hongguo-watchdog.timer 每 10 分钟跑一次(Aaron 2026-12-16 定的: 10–15 分钟, 兼顾发现速度和身份额度消耗), 日志/状态在 /opt/hongguo/data/watchdog/。
#
# 判定: 生产核心(127.0.0.1:8797) 活着 + 能取详情(≥100 集) + 能取播放源(play/info ok) = 健康, 静默退出。
# 任一项失败 → 用同一个二进制在 8799 起一个"旁路实例"(只带 playback-profile 副本, 不带账号)做同一组探测:
#   旁路也失败 → 上游故障, 不重启(重启没用), 记 upstream_down;
#   旁路成功   → 生产进程"坏掉了"(2026-12-16 实证: 播放身份被风控拉黑/详情回空等都是这个形态) → 满足闸门就重启 hongguo-core:
#       ① 8 秒内 8788 没有流量(没人在看; 有人看就记 pending, 下一轮再看)
#       ② 距上次自动重启 ≥20 分钟, 且 6 小时内 ≤3 次(防抖)
#   重启后再探一遍, 记 restarted(ok) / restart_failed。
# 只碰 hongguo-core 这一个服务; 不碰容器、网络、其他 unit。
# 停用: sudo systemctl disable --now hongguo-watchdog.timer
set -u
BIN=/opt/hongguo/bin/hongguotv-core
CORE_DATA=/opt/hongguo/data/core
WD=/opt/hongguo/data/watchdog
LOG=$WD/watchdog.log
STATE=$WD/state.env
CORE_PORT=${CORE_PORT:-8797}   # 测试时可指到旁路实例
SIDE_PORT=8799
SIDE_DATA=$WD/side-data
SID=7685699444766952473          # 帐中香(248 集), 探测用
FALLBACK_VID=7685731424871123993 # 详情取不到时用它探播放
MIN_GAP_SEC=1200                 # 两次自动重启最少间隔 20 分钟
MAX_PER_6H=3
DRY_RUN=${WD_DRY_RUN:-0}
mkdir -p "$WD"
[ -f "$STATE" ] && . "$STATE"
LAST_RESTART=${LAST_RESTART:-0}
RESTARTS=${RESTARTS:-}           # 空格分隔的时间戳
SEQ=${SEQ:-0}

log() { # $1=action $2=reason(不含空格用 _ 连接) $3=extra
  SEQ=$((SEQ+1))
  printf '%s seq=%s action=%s reason=%s %s\n' "$(date '+%F %T')" "$SEQ" "$1" "$2" "${3:-}" >> "$LOG"
  logger -t hongguo-watchdog "seq=$SEQ action=$1 reason=$2 ${3:-}" 2>/dev/null || true
  save_state
}
save_state() { printf 'LAST_RESTART=%s\nRESTARTS=%s\nSEQ=%s\n' "$LAST_RESTART" "$RESTARTS" "$SEQ" > "$STATE"; }

alive()        { curl -s -m 5 "http://127.0.0.1:$1/api/v1/status" >/dev/null 2>&1; }
detail_eps()   { curl -s -m 60 "http://127.0.0.1:$1/api/v1/series/detail?series_id=$SID" 2>/dev/null | python3 -c 'import sys,json
try:
    d=json.load(sys.stdin); eps=d.get("episodes") or d.get("data",{}).get("episodes") or []; print(len(eps)); print("VID="+(eps[0].get("vid") or eps[0].get("video_id") or ""))
except Exception: print(0); print("VID=")' 2>/dev/null; }
play_ok()      { curl -s -m 120 "http://127.0.0.1:$1/api/v1/play/info?series_id=$SID&vid=$2&quality=1080P&fallback=1" 2>/dev/null | grep -q '"ok":true'; }

# 对某个端口做整组探测, 输出 "alive detail play" 三个 0/1 + 首集 vid
probe() { # $1=port → sets P_ALIVE P_DETAIL P_PLAY P_VID P_WHY
  local port=$1 out
  P_ALIVE=0; P_DETAIL=0; P_PLAY=0; P_VID=$FALLBACK_VID; P_WHY=""
  alive "$port" && P_ALIVE=1 || { P_WHY="core_down"; return; }
  out=$(detail_eps "$port"); P_VID=$(printf '%s\n' "$out" | sed -n 's/^VID=//p' | head -1); [ -z "$P_VID" ] && P_VID=$FALLBACK_VID
  local n; n=$(printf '%s\n' "$out" | sed -n '1p'); [ "${n:-0}" -ge 100 ] 2>/dev/null && P_DETAIL=1 || P_WHY="detail_empty($n)"
  play_ok "$port" "$P_VID" && P_PLAY=1 || P_WHY="${P_WHY:+$P_WHY,}play_failed"
}

healthy() { [ "$1" = 1 ] && [ "$2" = 1 ] && [ "$3" = 1 ]; }

# 8788 八秒内有没有流量(有=有人在看)
streaming() {
  local a b; a=$(ss -tni state established '( sport = :8788 )' 2>/dev/null | grep -o 'bytes_sent:[0-9]*' | awk -F: '{s+=$2} END{print s+0}'); sleep 8
  b=$(ss -tni state established '( sport = :8788 )' 2>/dev/null | grep -o 'bytes_sent:[0-9]*' | awk -F: '{s+=$2} END{print s+0}'); [ "$((b-a))" -gt 0 ]
}

restart_allowed() {
  local now recent=() cnt=0 t; now=$(date +%s)
  [ $((now-LAST_RESTART)) -lt $MIN_GAP_SEC ] && return 1
  for t in $RESTARTS; do [ $((now-t)) -lt 21600 ] && recent+=("$t"); done
  cnt=${#recent[@]}; [ "$cnt" -ge $MAX_PER_6H ] && return 1
  return 0
}
do_restart() {
  local now; now=$(date +%s)
  if [ "$DRY_RUN" = 1 ]; then log would_restart "$1" "(dry-run)"; return 0; fi
  if sudo -n systemctl restart hongguo-core 2>>"$LOG"; then
    LAST_RESTART=$now; RESTARTS="$RESTARTS $now"; RESTARTS=$(echo $RESTARTS); save_state
    local i; for i in $(seq 1 30); do alive $CORE_PORT && break; sleep 0.5; done
    probe $CORE_PORT
    if healthy $P_ALIVE $P_DETAIL $P_PLAY; then log restarted "$1" "after=ok"; else log restart_failed "$1" "after=$P_WHY"; fi
  else
    log restart_error "$1" "systemctl restart 失败(见 journalctl -u hongguo-watchdog)"
  fi
}

# ---- web 假死检测(12-27 16:31 一条流断掉后 web 线程池耗尽, 挂到 12-28 手动重启才发现): /feed 10s 内不回 200 → 重启 web ----
WEB_PORT=${WEB_PORT:-8787}
web_ok() { [ "$(curl -s -m 10 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$WEB_PORT/feed?channel=recommend" 2>/dev/null)" = "200" ]; }
if ! web_ok; then
  if streaming; then log web_slow "web /feed 超时" "有流量, 不动"; exit 0; fi
  if [ "$DRY_RUN" = 1 ]; then log would_restart_web "web /feed 超时" "(dry-run)"; exit 0; fi
  if sudo -n systemctl restart hongguo-web 2>>"$LOG"; then
    sleep 3; web_ok && log web_restarted "/feed 超时" "after=ok" || log web_restart_failed "/feed 超时" "after=fail"
  else
    log restart_error web "systemctl restart hongguo-web 失败"
  fi
fi

# ---- 主流程 ----
probe $CORE_PORT
if healthy $P_ALIVE $P_DETAIL $P_PLAY; then
  [ -f "$WD/.was_down" ] && { rm -f "$WD/.was_down"; log recovered "prod_ok" ""; }
  exit 0
fi
touch "$WD/.was_down"
PROD_WHY=$P_WHY
# 旁路实例: 同一二进制, 只带 playback-profile 副本(不带账号/库), 看是上游坏了还是生产进程坏了
rm -rf "$SIDE_DATA"; mkdir -p "$SIDE_DATA"; cp -r "$CORE_DATA/playback-profile" "$SIDE_DATA/" 2>/dev/null
"$BIN" --port $SIDE_PORT --data-dir "$SIDE_DATA" >"$WD/side.log" 2>&1 &
SIDE_PID=$!
trap 'kill $SIDE_PID 2>/dev/null; sleep 0.5; rm -rf "$SIDE_DATA"' EXIT
for i in $(seq 1 30); do alive $SIDE_PORT && break; sleep 0.5; done
probe $SIDE_PORT
S_ALIVE=$P_ALIVE; S_DETAIL=$P_DETAIL; S_PLAY=$P_PLAY; S_WHY=$P_WHY
kill $SIDE_PID 2>/dev/null; wait $SIDE_PID 2>/dev/null; rm -rf "$SIDE_DATA"; trap - EXIT

if ! healthy $S_ALIVE $S_DETAIL $S_PLAY; then
  log upstream_down "prod=$PROD_WHY" "side=$S_WHY (不重启)"
  exit 0
fi
if streaming; then
  log pending_restart "prod=$PROD_WHY side_ok" "有人在看, 下一轮再看"
  exit 0
fi
if restart_allowed; then do_restart "prod=$PROD_WHY side_ok"; else log skipped_restart "prod=$PROD_WHY side_ok" "冷却中(≥20min/6h≤3次)"; fi
exit 0
