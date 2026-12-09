#!/usr/bin/env bash
# 冒烟测试: 对运行中的后端(默认 http://127.0.0.1:8787)逐个打接口, 验证 Go 引擎整条链。
# 用法: scripts/smoke.sh [BASE] [SERIES_ID]     (需先 ./start.sh 起服务; 只走 127.0.0.1, 免 api_key)
set -u
BASE="${1:-http://127.0.0.1:8787}"
SID="${2:-7685699444766952473}"      # 帐中香(250集), 上山下 vol.1 验证过的样本
PASS=0; FAIL=0
ok(){ PASS=$((PASS+1)); echo "  ✅ $1"; }
bad(){ FAIL=$((FAIL+1)); echo "  ❌ $1"; }
jq(){ python3 -c "import json,sys; d=json.load(sys.stdin); $1"; }

echo "== 引擎 =="
ENG=$(curl -s -m 5 "$BASE/engine")
echo "$ENG" | jq "assert d['engine']=='go' and d['core_ok'], d; print('  core', d.get('core_version'), 'caps', d.get('capabilities'))" && ok "/engine go 核心 $(echo "$ENG" | jq "print(d.get('core_version'))")" || bad "/engine: $ENG"

echo "== 搜索 =="
R=$(curl -s -m 60 -G "$BASE/search" --data-urlencode "q=帐中香")
echo "$R" | jq "assert any(x['series_id']=='$SID' for x in d['results']); print('  ', len(d['results']), '条, 首条', d['results'][0]['title'], d['results'][0]['episode_cnt'], '集')" && ok "/search" || bad "/search: ${R:0:200}"

echo "== 榜单 =="
for b in recommend hot new real comic ai; do
  R=$(curl -s -m 60 "$BASE/rank?board=$b&limit=5")
  echo "$R" | jq "assert d['engine']=='go' and len(d['items'])>=1; print('  ', d['name'], [x['title'] for x in d['items'][:3]])" && ok "/rank $b" || bad "/rank $b: ${R:0:200}"
done

echo "== 今日上新 / 最新 =="
R=$(curl -s -m 90 "$BASE/latest?genre=short_play&only_today=true&limit=10")
echo "$R" | jq "print('  ', d['mode'], d['count'], '条, 今日', sum(1 for x in d['items'] if x['today']))" && ok "/latest" || bad "/latest: ${R:0:200}"

echo "== 详情 =="
R=$(curl -s -m 60 "$BASE/episodes?series_id=$SID")
echo "$R" | jq "assert len(d['episodes'])>0 and d['episodes'][0]['vid'] and (len(d['episodes'])!=250 or d['meta']['episode_cnt']==250); print('  ', d['meta']['title'], d['meta']['status'], 'ep1 vid', d['episodes'][0]['vid'])" && ok "/episodes" || bad "/episodes: ${R:0:200}"
VID=$(echo "$R" | jq "print(d['episodes'][0]['vid'])")

echo "== 播放信息 =="
R=$(curl -s -m 180 "$BASE/play?series_id=$SID&ep=1")
echo "$R" | jq "assert d['episodes'][0]['url_kind']=='local_proxy' and '/stream?' in d['episodes'][0]['url'] and 'vid=' in d['episodes'][0]['url']; print('  ', d['episodes'][0]['url'], d['episodes'][0]['definition'])" && ok "/play(本机解密流)" || bad "/play: ${R:0:300}"

echo "== 串流 Range =="
H=$(curl -s -m 180 -o /dev/null -D - -r 0-1023 "$BASE/stream?series_id=$SID&ep=1")
echo "$H" | grep -qi "^HTTP/1.1 206" && echo "$H" | grep -qi "^content-range: bytes 0-1023/" && ok "/stream 206 + Content-Range" || bad "/stream Range: ${H:0:300}"
H=$(curl -s -m 60 -I "$BASE/stream?vid=$VID")
echo "$H" | grep -qi "^content-type: video/mp4" && echo "$H" | grep -qi "^accept-ranges: bytes" && ok "/stream HEAD mp4 + Accept-Ranges ($(echo "$H" | grep -i content-length | tr -dc '0-9') bytes)" || bad "/stream HEAD: ${H:0:300}"
M=$(curl -s -m 60 -r 0-11 "$BASE/stream?vid=$VID" | xxd -p | head -c 24)
[ "${M:8:16}" = "6674797069736f6d" ] && ok "MP4 ftyp(isom) box 正确(已解密非花屏密文)" || bad "MP4 头异常: $M"

echo "== 弹幕 / 评论 / 相关 =="
R=$(curl -s -m 60 "$BASE/danmaku?series_id=$SID&vid=$VID")
echo "$R" | jq "assert len(d['items'])>0; print('  ', len(d['items']), '条, 首条', d['items'][0]['t'], 's', d['items'][0]['text'][:30])" && ok "/danmaku" || bad "/danmaku: ${R:0:200}"
R=$(curl -s -m 60 "$BASE/comments?series_id=$SID&vid=$VID")
echo "$R" | jq "print('  ', len(d['items']), '条评论')" && ok "/comments" || bad "/comments: ${R:0:200}"
R=$(curl -s -m 60 "$BASE/related?series_id=$SID")
# 上游有时对某些剧不给 related(12-09 帐中香/耘荒记实测 items=0 但 seasons 有), 只要 items 或 seasons 有一个非空就算通
echo "$R" | jq "assert (len(d['items'])+len(d['seasons']))>0; print('  ', [x['title'] for x in d['items'][:3]], 'seasons', len(d['seasons']))" && ok "/related" || bad "/related: ${R:0:200}"

echo "== 账号 =="
R=$(curl -s -m 20 "$BASE/desktop/account/status")
echo "$R" | jq "assert d['engine']=='go'; print('  phase', d['phase'], 'loggedIn', d['loggedIn'], 'qr', d['qrLoginAvailable'])" && ok "/desktop/account/status" || bad "account status: ${R:0:200}"
# 已登录时绝不写收藏/进度: 这两条会进真实账号的库并同步到云端(以前每跑一次 smoke 就往用户收藏里塞一部《帐中香》)
# (服务器上的 jq 是个 python 垫片, 不认 -e; 用 python3 判断才两边一致)
if printf '%s' "$R" | python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("loggedIn") is True else 1)' 2>/dev/null; then
  echo "  ⚠️ 已登录: 跳过收藏/进度写入(避免污染真实账号与云端历史)"
else
R=$(curl -s -m 20 -X POST "$BASE/desktop/account/favorite?series_id=$SID&favorite=true")
echo "$R" | jq "assert d['synced']; print('  本地收藏已写(未登录, 不同步云端)')" && ok "/desktop/account/favorite(本地库)" || bad "favorite: ${R:0:200}"
R=$(curl -s -m 20 -X POST "$BASE/desktop/account/progress?series_id=$SID&ep=1&position=15&duration=120")
echo "$R" | jq "assert d['synced']; print('  进度已写(未登录, 不同步云端)')" && ok "/desktop/account/progress(本地库)" || bad "progress: ${R:0:200}"
fi

echo "== 下载 1 集 =="
R=$(curl -s -m 20 "$BASE/download?series_id=$SID&ep=1")
TID=$(echo "$R" | jq "print(d['task_id'])" 2>/dev/null)
[ -n "$TID" ] || { bad "/download 没返回 task_id: ${R:0:200}"; TID=""; }
S=""
if [ -n "$TID" ]; then for i in $(seq 1 40); do S=$(curl -s -m 10 "$BASE/download/status?task_id=$TID"); ST=$(echo "$S" | jq "print(d['state'])" 2>/dev/null); case "$ST" in 完成*) break;; 错误*) break;; esac; sleep 1; done; fi
if [ -n "$TID" ]; then   # 没拿到 task_id 时上面已经记过一次失败, 这里不能再记一次
  echo "$S" | jq "assert d['state'].startswith('完成') and d['done']==1; print('  ', d['state'], d['folder'])" && ok "/download → $(echo "$S" | jq "print(d['folder'])")" || bad "/download: ${S:0:300}"
fi

echo "== UI =="
H=$(curl -s -m 10 -o /dev/null -w '%{http_code}' "$BASE/ui")
[ "$H" = "200" ] && ok "/ui 200" || bad "/ui $H"
H=$(curl -s -m 10 -o /dev/null -w '%{http_code}' "$BASE/stats")   # /stats 需 admin_token, 无 token 应回 401
[ "$H" = "401" ] || [ "$H" = "200" ] && ok "/stats $H(需 admin_token)" || bad "/stats $H"

echo
echo "通过 $PASS / 失败 $FAIL"
[ "$FAIL" = 0 ]
