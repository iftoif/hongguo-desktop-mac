#!/usr/bin/env python3
"""CDN 首播耗时采样(服务器上由 hongguo-cdn-sample.timer 每 15 分钟跑一次)。

每跑一次: 用核心 /api/v1/search 换一个关键词, 挑一部**没人点过**的剧的首集, 走核心 full 模式
(play/info?fallback=1 —— 整集下载就发生在这一步), 记录: 解析+下载耗时、文件大小、折算 Mbps、
下载期间核心连过的 443 对端(边缘 IP)、媒体 CDN 域名当时的 A 记录。追加一行 JSON 到
/opt/hongguo/data/cdn-samples.log, 用来回答「服务器到 CDN 的首播慢是分时段/分边缘的还是持续的」。

只读: 不改核心/服务状态, 只多缓存一集(和用户点开一集等价)。48 小时后自动停(改状态文件里的 start 可重开)。
"""
import json, os, socket, subprocess, sys, threading, time, urllib.error, urllib.parse, urllib.request
from datetime import datetime

CORE = os.environ.get("HONGGUO_CORE_URL", "http://127.0.0.1:8797")
DATA = os.environ.get("HONGGUO_DATA_DIR", "/opt/hongguo/data")
LOG = os.path.join(DATA, "cdn-samples.log")
STATE = os.path.join(DATA, "cdn-sample.state.json")
MEDIA_HOST = os.environ.get("HONGGUO_MEDIA_HOST", "v5-ex-reading-video-a.qznovelvod.com")
WINDOW_HOURS = 48
KEYWORDS = [
    "赘婿", "战神", "神医", "逆袭", "豪门", "重生", "穿越", "甜宠", "复仇", "千金", "兵王", "萌宝", "闪婚", "离婚", "霸总", "神豪",
    "高考", "返乡", "养殖", "钓鱼", "王爷", "太子", "皇后", "天师", "风水", "相师", "律师", "保安", "保镖", "外卖", "司机",
    "首富", "农民", "山村", "职场", "婆媳", "彩礼", "相亲", "同学会", "县城", "神秘", "高手", "第1季", "第二季", "之",
    "上", "都市", "婚姻", "神秘", "高手", "叶凡", "萧", "陈", "苏", "顾", "沈", "陆", "开局", "我有", "我的", "谁说", "最强",
    "无敌", "系统", "签到", "直播", "美食", "医生", "神算", "老六", "九零", "八零", "七零", "年代", "萌宝", "爹地", "妈咪",
]


def get(path, headers=None, timeout=600):
    return urllib.request.urlopen(urllib.request.Request(CORE + path, headers=headers or {}), timeout=timeout)


def load_state():
    try:
        return json.load(open(STATE, encoding="utf-8"))
    except Exception:
        return {"used": [], "kw": 0, "start": None}


def save_state(st):
    st["used"] = st["used"][-3000:]
    tmp = STATE + ".tmp"
    json.dump(st, open(tmp, "w", encoding="utf-8"))
    os.replace(tmp, STATE)


def items_of(d):
    d = d.get("data", d) if isinstance(d, dict) else d
    if not isinstance(d, dict):
        return []
    for k in ("items", "list", "results", "dramas"):
        if isinstance(d.get(k), list):
            return d[k]
    return []


def pick_fresh(st):
    for _ in range(4):   # 一个关键词找不到新的就换下一个
        kw = KEYWORDS[st.get("kw", 0) % len(KEYWORDS)]
        st["kw"] = st.get("kw", 0) + 1
        try:
            d = json.load(get("/api/v1/search?q=" + urllib.parse.quote(kw), timeout=60))
        except Exception as e:
            print("search", kw, "err", e, file=sys.stderr)
            continue
        used = set(st.get("used", []))
        for it in items_of(d):
            sid = it.get("series_id") or it.get("id") or (it.get("drama") or {}).get("series_id") if isinstance(it, dict) else None
            if sid and str(sid) not in used:
                return str(sid), str(it.get("title") or (it.get("drama") or {}).get("title") or "")[:16]
    return None, None


class PeerWatch(threading.Thread):
    """下载期间 0.1s 一次 ss -tnp, 记录核心(hongguotv)连过的外部 443 对端出现次数。"""

    def __init__(self):
        super().__init__(daemon=True)
        self.stop = threading.Event()
        self.peers = {}

    def run(self):
        while not self.stop.is_set():
            try:
                out = subprocess.run(["ss", "-tnp"], capture_output=True, text=True, timeout=5).stdout
                for line in out.splitlines():
                    p = line.split()
                    if "hongguotv" in line and len(p) > 4 and p[4].endswith(":443"):
                        ip = p[4].rsplit(":", 1)[0].strip("[]")
                        if not ip.startswith(("127.", "192.168.", "::1")):
                            self.peers[ip] = self.peers.get(ip, 0) + 1
            except Exception:
                pass
            time.sleep(0.1)


def main():
    st = load_state()
    now = time.time()
    if st.get("start") is None:
        st["start"] = now
        save_state(st)
    if now - st["start"] > WINDOW_HOURS * 3600:
        print("采样窗口已结束(48h), 不再采样; 重开: 删除", STATE)
        return 0
    sid, title = pick_fresh(st)
    if not sid:
        print("没找到没点过的剧")
        return 1
    st.setdefault("used", []).append(sid)
    save_state(st)
    eps = json.load(get(f"/api/v1/series/detail?series_id={sid}", timeout=60))["data"]["episodes"]
    if not eps:
        return 1
    vid = eps[0]["video_id"]
    try:
        dns = sorted({ai[4][0] for ai in socket.getaddrinfo(MEDIA_HOST, 443, socket.AF_INET)})
    except Exception:
        dns = []
    watch = PeerWatch()
    watch.start()
    t0 = time.time()
    try:
        pi = json.load(get(f"/api/v1/play/info?series_id={sid}&vid={vid}&quality=1080P&fallback=1", timeout=900))["data"]
    except urllib.error.HTTPError as e:
        # 核心解析失败(如 VIDEO_MODEL_EMPTY → 502): 也记一条, 看时段分布; 不算采样成功
        rec = {"ts": datetime.now().isoformat(timespec="seconds"), "title": title, "sid": sid, "vid": vid,
               "error": f"HTTP {e.code} {e.read()[:120].decode('utf-8', 'ignore')}"}
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        print(json.dumps(rec, ensure_ascii=False))
        return 1
    t_pi = time.time() - t0
    t1 = time.time()
    r = get(pi["path"], {"Range": "bytes=0-1023"}, timeout=120)
    r.read()
    t_first = time.time() - t1
    watch.stop.set()
    watch.join(timeout=2)
    size = r.headers.get("Content-Range", "").split("/")[-1]
    mb = int(size) / 1e6 if size.isdigit() else 0
    rec = {
        "ts": datetime.now().isoformat(timespec="seconds"),
        "title": title, "sid": sid, "vid": vid, "mode": pi.get("mode", "full"),
        "t_play_info": round(t_pi, 2), "t_first_kb": round(t_first, 3),
        "mb": round(mb, 1), "mbps": round(mb * 8 / t_pi, 1) if t_pi > 0.05 else None,
        "peers": dict(sorted(watch.peers.items(), key=lambda kv: -kv[1])[:6]),
        "dns": dns[:4],
    }
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    print(json.dumps(rec, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
