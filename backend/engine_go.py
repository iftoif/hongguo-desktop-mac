# -*- coding: utf-8 -*-
"""本地维护: Go 核心引擎适配器。

把 aston314/hongguo-tv 的 Go 本地服务(core/cmd/hongguotv, 默认 127.0.0.1:8797)的
/api/v1/* + /minireel-proxy/media/* 适配成 hongguo.py 的函数面(search/rank/latest/
get_episodes/get_video_urls/manager/...), 这样 server.py、下载器等调用方不感知引擎切换。

Go 核心负责: 设备注册、playback-v5 签名(纯 Go + goja 跑 resolver-js 规则)、CENC 解密、
Range 媒体服务、账号(短信/扫码)、云端历史/收藏同步、弹幕/评论。
本模块只做协议翻译 + 轻量 TTL 缓存, 不碰红果接口。
"""
import asyncio
import json
import logging
import os
import re
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from typing import Any
from urllib.parse import urlparse

import requests

# /stream 专用线程池(见 stream_response.abody 的注释): 与 anyio 默认线程池隔离, 媒体流卡住不会拖死 /feed /play。
_STREAM_POOL = ThreadPoolExecutor(max_workers=64, thread_name_prefix="hg-stream")
_STREAM_END = object()
_log = logging.getLogger("uvicorn.error")


def _next(it):
    """executor 里不能让 StopIteration 抛回 Future(Py3.12+ 变 RuntimeError), 结束转成哨兵。"""
    try:
        return next(it)
    except StopIteration:
        return _STREAM_END

ENGINE = "go"
SIGN_SERVERS = []                  # Go 引擎不需要外部签名服务(签名在核心内)
CORE_URL = (os.environ.get("HONGGUO_CORE_URL") or "http://127.0.0.1:8797").rstrip("/")
TIMEOUT = float(os.environ.get("HONGGUO_CORE_TIMEOUT") or "90")
STREAM_MODE = (os.environ.get("HONGGUO_STREAM_MODE") or "full").strip().lower()  # full|range
PUBLIC_BASE = (os.environ.get("HONGGUO_PUBLIC_BASE") or "").rstrip("/")          # 给 /play 的直链用, 空=相对路径

_session = requests.Session()
_session.trust_env = False          # 不走系统代理, 核心就在本机回环

_cache = {}
_cache_lock = threading.Lock()
_vid_index = {}                     # vid → series_id(核心 play/info 必须带 series_id)
_pf_locks = {}                      # play_info 单飞锁: 同一 (vid, 清晰度, 模式) 并发只解析一次
_vid_index_lock = threading.Lock()


def _remember_vid(vid, series_id):
    if vid and series_id:
        with _vid_index_lock:
            if len(_vid_index) > 20000:
                for k in list(_vid_index)[:5000]:   # 淘汰最旧一批, 不要全清(正在播的剧会丢映射)
                    _vid_index.pop(k, None)
            _vid_index[str(vid)] = str(series_id)


def _series_for_vid(vid):
    with _vid_index_lock:
        return _vid_index.get(str(vid), "")


class CoreError(RuntimeError):
    """Go 核心返回错误或不可达。"""


class UpstreamResponseError(CoreError):      # 是 CoreError 的子类: 各处 except CoreError → 502 才能接住它
    def __init__(self, response):
        self.diagnostic = {"http_status": int(response.status_code), "body_bytes": len(response.content)}
        super().__init__("Upstream did not return JSON")


def _cache_get(key):
    with _cache_lock:
        hit = _cache.get(key)
        if not hit:
            return None
        exp, val = hit
        if exp < time.time():
            _cache.pop(key, None)
            return None
        return val


def _cache_set(key, val, ttl):
    with _cache_lock:
        if len(_cache) > 2000:
            for k in list(_cache)[:500]:
                _cache.pop(k, None)
        _cache[key] = (time.time() + ttl, val)


def _request(method, path, params=None, body=None, timeout=None, stream=False, headers=None) -> Any:
    url = CORE_URL + path
    try:
        r = _session.request(method, url, params=params, json=body, timeout=timeout or TIMEOUT,
                             stream=stream, headers=headers)
    except requests.RequestException as e:
        raise CoreError(f"Go 核心不可达 ({CORE_URL}): {e.__class__.__name__}")
    if stream:
        return r
    if r.status_code >= 500 or (r.status_code == 404 and path.startswith("/minireel-proxy")):
        raise CoreError(f"Go 核心 {r.status_code}: {r.text[:200]}")
    try:
        data = r.json()
    except ValueError:
        raise UpstreamResponseError(r)
    if not data.get("ok"):
        raise CoreError(str(data.get("error") or f"Go 核心 {r.status_code}"))
    return data.get("data", {})


def _get(path, params=None, timeout=None) -> Any:
    return _request("GET", path, params=params, timeout=timeout)


def _post(path, body=None, timeout=None) -> Any:
    return _request("POST", path, body=body or {}, timeout=timeout)


def health() -> Any:
    """核心健康: /api/v1/status 的字段在顶层(没有 data 包装), 原样返回; 不可达抛 CoreError。"""
    try:
        r = _session.get(CORE_URL + "/api/v1/status", timeout=5)
        data = r.json()
    except (requests.RequestException, ValueError) as e:
        raise CoreError(f"Go 核心不可达 ({CORE_URL}): {e.__class__.__name__}")
    if not data.get("ok"):
        raise CoreError(str(data.get("error") or f"Go 核心 {r.status_code}"))
    return data


def is_ready():
    try:
        health()
        return True
    except Exception:
        return False


# ---------------------------------------------------------------- 映射

def _int(v, default=0):
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def _drama(d, rank=None):
    tags = [str(t) for t in (d.get("tags") or []) if t]
    item = {
        "series_id": str(d.get("series_id") or ""),
        "title": d.get("title") or "",
        "episode_cnt": _int(d.get("episode_count")),
        "score": str(d.get("score") or ""),
        "play_cnt": _int(d.get("play_count")),
        "hot": d.get("heat") or d.get("rank_badge") or "",
        "copyright": "",
        # 封面优先用 byteimg 的 .image 回退地址(浏览器可直接显示); 签名 heic 原图留作备用
        "cover": d.get("cover_fallback") or d.get("cover") or "",
        "cover_heic": (d.get("cover") or "") if (d.get("cover") or "").startswith("http") else "",
        "intro": (d.get("intro") or "")[:60],
        "vid": str(d.get("vid") or ""),
        "duration": 0,
        "horiz_cover": "",
        "cover_tags": tags[:3],
        "content_type": str(d.get("content_type") or ""),
        "publish_time": _int(d.get("publish_time")),
        "today": False,
        "status_tags": [str(t) for t in (d.get("status_tags") or [])],
    }
    if rank is not None:
        item["rank"] = rank
    return item


def _is_today(ts):
    if not ts:
        return False
    return time.strftime("%Y-%m-%d", time.gmtime(ts + 8 * 3600)) == time.strftime("%Y-%m-%d", time.gmtime(time.time() + 8 * 3600))


def _page_items(data):
    return list(data.get("items") or []), data


# ---------------------------------------------------------------- 列表类接口

def search(query, max_items=None):
    """搜索短剧(走核心 /api/v1/search, 按页取到够数)。"""
    q = (query or "").strip()
    if not q:
        return []
    limit = int(max_items or 20)
    key = ("search", q, limit)
    hit = _cache_get(key)
    if hit is not None:
        return hit
    out, offset, session = [], None, None
    for _ in range(4):
        params = {"q": q}
        if offset is not None:
            params["offset"] = offset
        if session:
            params["session_id"] = session
        data = _get("/api/v1/search", params=params, timeout=60)
        items, data = _page_items(data)
        for d in items:
            it = _drama(d)
            if it["series_id"] and it["series_id"] not in {x["series_id"] for x in out}:
                out.append(it)
        session = data.get("session_id") or session
        if not data.get("has_more") or not data.get("next_offset") or len(out) >= limit:
            break
        offset = data.get("next_offset")
    out = out[:limit]
    _cache_set(key, out, 300)
    return out


# 榜单: recommend=App 推荐榜(lists/rank), hot/new 走 App 列表, 其余走红果官网 SSR 榜
RANK_BOARDS = {
    "recommend": "ranklist_hot_sc",
    "hot": "/rank/hot-drama",
    "real": "/rank/hot-real-drama",
    "comic": "/rank/hot-comic-drama",
    "ai": "/rank/hot-ai-drama",
    "new": "new",
    "reserve": "/rank/subscribe-drama",   # 官方预约榜(未上线剧 + 预约数), 上游 0.2.194 起
}
RANK_NAMES = {
    "recommend": "推荐榜", "hot": "热播榜", "new": "新剧榜",
    "real": "真人剧榜", "comic": "漫剧榜", "ai": "AI剧榜", "reserve": "预约榜",
}

FEED_CHANNELS = {"recommend": "推荐", "motion": "漫剧", "live": "真人剧"}


def feed(channel="recommend", cursor=""):
    """官方 App 首页「单列推荐」流(抖音式上下滑找剧): 核心 /api/v1/feed(补丁 0007 → openhongguo SDK Discover,
    bookmall/tab tab_type=16 首批 3+6 部, 之后 cell/change 按 next_offset 续页)。匿名身份, 推荐不随账号变化。
    不缓存: 每页游标不同, 推荐会话由红果服务端维持; 同一 cursor 重放只会拿到同一页。"""
    channel = (channel or "recommend").strip()
    if channel not in FEED_CHANNELS:
        raise ValueError(f"channel必须是 {list(FEED_CHANNELS)}")
    params = {"channel": channel}
    if cursor:
        params["cursor"] = cursor
    data = _get("/api/v1/feed", params=params, timeout=60)
    return {"channel": channel, "name": FEED_CHANNELS[channel], "items": data.get("items") or [],
            "cursor": data.get("cursor") or "", "has_more": bool(data.get("has_more"))}


def ai_search(query):
    """AI 搜剧(按剧情描述找剧): 核心 /api/v1/ai-search, 登录账号走红果 AI 推荐, 流式返回 summary + items(带 reason)。不缓存。"""
    query = (query or "").strip()
    if not query:
        raise ValueError("请输入剧情描述或关键词")
    data = _post("/api/v1/ai-search", body={"query": query[:120]}, timeout=150)
    items = []
    for it in (data.get("items") or []):
        it = dict(it)
        if "episode_count" in it:   # 核心 Drama 的字段名是 episode_count, 页面 cards() 读的是旧函数面的 episode_cnt
            it.setdefault("episode_cnt", it.get("episode_count") or 0)
        items.append(it)
    return {"query": data.get("query") or query, "summary": data.get("summary") or "", "items": items}


def rank(board="recommend", limit=30):
    limit = int(limit or 30)
    key = ("rank", board, limit)
    hit = _cache_get(key)
    if hit is not None:
        return hit
    sel = RANK_BOARDS.get(board, board)
    out = []
    if sel in ("ranklist_hot_sc", "new"):
        offset, session = None, None
        for _ in range(4):
            params = {}
            if offset is not None:
                params["offset"] = offset
            if session:
                params["session_id"] = session
            data = _get("/api/v1/lists/rank" if sel == "ranklist_hot_sc" else "/api/v1/lists/new", params=params, timeout=60)
            items, data = _page_items(data)
            for d in items:
                it = _drama(d)
                if it["series_id"] and it["series_id"] not in {x["series_id"] for x in out}:
                    out.append(it)
            session = data.get("session_id") or session
            if not data.get("has_more") or not data.get("next_offset") or len(out) >= limit:
                break
            offset = data.get("next_offset")
    else:
        data = _get("/api/v1/rank", params={"path": sel}, timeout=60)
        items, _ = _page_items(data)
        for d in items:
            it = _drama(d)
            if it["series_id"]:
                out.append(it)
    out = out[:limit]
    for i, it in enumerate(out, 1):
        it["rank"] = i
    _cache_set(key, out, 1800)
    return out


def rank_boards():
    return [{"id": k, "name": v} for k, v in RANK_NAMES.items()]


GENRES = {"short_play": ("default", "short_play"), "comic_series": ("comic_series", "comic_series"), "ai_series": ("ai_series", "ai_series")}
GENRE_NAMES = {"short_play": "短剧", "comic_series": "漫剧", "ai_series": "AI短剧"}
_GENRE_TAG = {"short_play": "1004", "comic_series": "1001", "ai_series": "1003"}


def latest(genre="short_play", only_today=True, max_items=120, stop_ids=None, refresh=False):
    """最新上架: 核心的「新剧」列表 + 上新日历里今天上线的剧(标 today)。

    Go 核心没有旧版「今日上新」官方标签接口, 这里用上新日历(publish_time)判定今日;
    三种体裁统一口径, 不再区分「7天内上新」。
    """
    if genre not in GENRES:
        raise ValueError(f"genre必须是 {list(GENRES)}")
    limit = int(max_items or 120)
    key = ("latest", genre, bool(only_today), limit)   # only_today 影响结果, 必须进键; refresh 不进键(否则强制刷新的结果永远读不到)
    hit = _cache_get(key)
    if hit is not None and not refresh:
        return hit
    tag = _GENRE_TAG.get(genre)
    out, seen = [], set()

    def _keep(d):
        it = _drama(d)
        if not it["series_id"] or it["series_id"] in seen:
            return None
        if tag and it["content_type"] and it["content_type"] != tag:
            return None
        seen.add(it["series_id"])
        return it

    # 1) 上新日历: 带 publish_time 的首发剧
    offset = None
    for _ in range(3):
        params = {"offset": offset} if offset is not None else {}
        data = _get("/api/v1/lists/calendar", params=params, timeout=60)
        items, data = _page_items(data)
        for d in items:
            it = _keep(d)
            if it is None:
                continue
            it["today"] = _is_today(it["publish_time"])
            out.append(it)
        if not data.get("has_more") or not data.get("next_offset") or len(out) >= limit:
            break
        offset = data.get("next_offset")
    # 2) 新剧列表补足
    if len(out) < limit:
        offset, session = None, None
        for _ in range(3):
            params = {}
            if offset is not None:
                params["offset"] = offset
            if session:
                params["session_id"] = session
            data = _get("/api/v1/lists/new", params=params, timeout=60)
            items, data = _page_items(data)
            for d in items:
                it = _keep(d)
                if it is not None:
                    out.append(it)
            session = data.get("session_id") or session
            if not data.get("has_more") or not data.get("next_offset") or len(out) >= limit:
                break
            offset = data.get("next_offset")
    if only_today:
        todays = [x for x in out if x["today"]]
        if todays:
            out = todays
    out = out[:limit]
    _cache_set(key, out, 900)
    return out


def filters(genre="short_play"):
    return []


def browse(genre="short_play", theme=None, setting=None, background=None, sort="online_time",
           gender=None, days=None, status=None, max_items=60, limit=None):
    # 参数名与 hongguo.browse(max_items=) 保持一致(server.py 两种引擎共用一个调用)
    return latest(genre, only_today=False, max_items=int(limit if limit is not None else max_items))


# ---------------------------------------------------------------- 剧集 / 播放

def get_episodes(series_id, force=False):
    """分集目录(缓存 6h)。force=True 跳过缓存重新拉详情: related/reviews 为空时靠它补, 否则空推荐会挂满 6h。"""
    sid = str(series_id)
    if not re.fullmatch(r"[0-9]{8,24}", sid):
        raise CoreError("Invalid series id")
    key = ("episodes", sid)
    hit = None if force else _cache_get(key)
    if hit is not None:
        return hit
    d = _get("/api/v1/series/detail", params={"series_id": sid}, timeout=60)
    eps = []
    for e in (d.get("episodes") or []):
        idx = _int(e.get("index"))
        vid = str(e.get("video_id") or e.get("vid") or "")
        if idx < 1 or not re.fullmatch(r"[0-9]{8,24}", vid):
            continue
        _remember_vid(vid, sid)
        eps.append({"index": idx, "vid": vid, "title": (e.get("title") or f"第{idx}集")[:30],
                    "duration": _int(e.get("duration")), "cover": e.get("cover") or "",
                    "comment_count": 0, "digged_count": 0, "locked": bool(e.get("locked"))})
    eps.sort(key=lambda x: x["index"])
    if not eps:
        # 详情页没给分集(极少见): 用 vid_list 兜底
        for i, vid in enumerate(d.get("vid_list") or [], 1):
            if re.fullmatch(r"[0-9]{8,24}", str(vid)):
                _remember_vid(str(vid), sid)
                eps.append({"index": i, "vid": str(vid), "title": f"第{i}集", "duration": 0,
                            "cover": "", "comment_count": 0, "digged_count": 0, "locked": False})
    status_text = "完结" if str(d.get("series_status")) == "1" else "连载中"
    meta = {
        "series_id": sid,
        "title": d.get("title") or sid,
        "intro": d.get("intro") or "",
        "episode_cnt": _int(d.get("episode_count"), len(eps)),
        "status": status_text,
        "play_cnt": _int(d.get("play_count")),
        "followed_cnt": 0,
        "create_time": 0,
        "cover": d.get("cover_fallback") or d.get("cover") or "",
        "category": [str(t) for t in (d.get("tags") or [])],
        "celebrities": [],
        "score": str(d.get("score") or ""),
        "season_index": _int(d.get("season_index")),
        "is_multi_season": bool(d.get("is_multi_season")),
        "engine": ENGINE,
    }
    result = (meta, eps)
    _cache_set(key, result, 6 * 3600)
    extra = {"related": d.get("related") or [], "reviews": d.get("reviews") or [], "seasons": d.get("seasons") or []}
    # 上游偶发把 related/reviews 给空(软拒绝): 空的只缓存 2 分钟, 否则一次抖动会让"相关推荐"空 6 小时
    _cache_set(("detail_extra", sid), extra, 6 * 3600 if (extra["related"] or extra["reviews"]) else 120)
    return result


def get_episodes_batch(series_ids, batch_size=20):
    out = {}
    for sid in series_ids:
        try:
            meta, eps = get_episodes(sid)
            out[str(sid)] = dict(meta, episodes=eps[:1], episode_cnt=len(eps))
        except Exception:
            pass
    return out, []


_QUALITY_MAP = {"": "1080P", "BEST": "1080P", "AUTO": "1080P", "MAX": "1080P"}


def _quality(quality):
    q = str(quality or "").strip().upper()
    if q in _QUALITY_MAP:
        return _QUALITY_MAP[q]
    m = re.fullmatch(r"[1-9][0-9]{2,3}P", q)
    return q if m else "1080P"


def play_info(series_id, vid, quality="best", mode=None):
    """解析单集: 返回核心的 PlayInfo(path 为核心媒体路径)。带 TTL 缓存。

    核心要求 series_id(缺了会 502 PLAYBACK_PREPARE_FAILED); 没传时用 vid→series_id 索引兜底。
    """
    vid = str(vid)
    sid = str(series_id or "") or _series_for_vid(vid)
    if not sid:
        raise CoreError("缺少 series_id(且该 vid 未在本次会话中解析过)")
    q = _quality(quality)
    mode = (mode or STREAM_MODE or "full").lower()
    key = ("play", vid, q, mode)
    hit = _cache_get(key)
    if hit is not None:
        return hit
    with _cache_lock:                       # 同一集的并发首播请求(浏览器探测+播放+预加载)只解析一次
        ent = _pf_locks.get(key)
        if ent is None:
            ent = _pf_locks[key] = [threading.Lock(), 0]   # [锁, 等待数]
        ent[1] += 1
    lk = ent[0]
    try:
        with lk:
            hit = _cache_get(key)
            if hit is not None:
                return hit
            return _play_info_fetch(sid, vid, q, mode, key)
    finally:
        with _cache_lock:                   # 没人等了就把锁条目删掉, 否则每个 vid 永久占一把锁
            ent[1] -= 1
            if ent[1] <= 0 and _pf_locks.get(key) is ent:
                _pf_locks.pop(key, None)


def _play_info_fetch(sid, vid, q, mode, key):
    params = {"series_id": sid, "vid": vid, "quality": q}
    if mode == "range":
        params["mode"] = "range"
    try:
        data = _get("/api/v1/play/info", params=params, timeout=180)
    except CoreError as e:
        if "不可达" in str(e) or "timeout" in str(e).lower() or "timed out" in str(e).lower() or "deadline exceeded" in str(e).lower():
            raise   # 核心连不上/超时: 重试只会把 worker 再占 3 分钟
        # 核心偶发 playback_prepare 失败(设备会话刷新), 重试一次再放弃
        time.sleep(1.5)
        data = _get("/api/v1/play/info", params=params, timeout=180)
    path = data.get("path")
    if not path or not str(path).startswith("/minireel-proxy/media/"):
        raise CoreError(f"核心未返回媒体路径: {json.dumps(data, ensure_ascii=False)[:200]}")
    data = dict(data, path=path, url=CORE_URL + path, series_id=sid)
    _cache_set(key, data, 3600 if mode == "full" else 600)
    return data


def play_path(series_id, vid, quality="best", mode=None):
    return play_info(series_id, vid, quality, mode)["path"]


_full_prefetch_done = set()
_range_broken = {}                    # vid → 直到何时走 full: 核心 range 源断过一次就粘死(秒回 502), 见 stream_response


def _prefer_full(vid):
    return _range_broken.get(str(vid), 0) > time.time()


def _mark_range_broken(vid, why):
    _range_broken[str(vid)] = time.time() + 1800
    if len(_range_broken) > 500:
        now = time.time()
        for k in [k for k, v in _range_broken.items() if v <= now][:200]:
            _range_broken.pop(k, None)
    _log.warning("/stream range 源不可用(%s), 这集 30 分钟内改走 full: vid=%s", why, vid)


def _prefetch_full(series_id, vid, quality):
    """range 模式下, 开播时后台让核心按 full 把整集下到本地缓存: 之后电视拖动/续拉的 Range 都从磁盘切,
    不再碰 CDN 的实时连接(晚高峰它老是中途断, 12-30 晚 4 次放到一半卡住)。每个 (vid, 清晰度) 只触发一次。"""
    key = (str(vid), _quality(quality))
    with _cache_lock:
        if key in _full_prefetch_done:
            return
        _full_prefetch_done.add(key)
        if len(_full_prefetch_done) > 500:
            for k in list(_full_prefetch_done)[:200]:
                _full_prefetch_done.discard(k)

    def _run():
        try:
            t = time.time()
            play_info(series_id, vid, quality, mode="full")
            _log.info("/stream 后台整集预取完成: vid=%s %.1fs", vid, time.time() - t)
        except Exception as e:
            _log.warning("/stream 后台整集预取失败: vid=%s %s", vid, e)

    threading.Thread(target=_run, daemon=True, name="hg-prefetch").start()


def media_url(path):
    return CORE_URL + path if str(path).startswith("/") else path


def _vid_for(series_id, ep):
    meta, eps = get_episodes(series_id)
    idx = _int(ep, 1)
    target = next((e for e in eps if e["index"] == idx), None)
    if not target:
        raise CoreError("集号不存在")
    return target["vid"], meta, target


def get_video_urls(vids, force=False, series_id=None):
    """Go 引擎不暴露 CDN 密文直链; 这里给出本服务解密后的可播直链(/stream)。

    直链是确定性的 /stream?series_id=&vid=&quality=(服务端按需让核心解析+解密), 所以不在这里
    逐集预解析 —— 否则 ep=all 会触发整部剧下载。size 留 0, definition 标请求的清晰度。
    """
    base = PUBLIC_BASE or ""
    sid = str(series_id or "")
    out = {}
    for v in vids:
        v = str(v)
        rsid = sid or _series_for_vid(v)
        out[v] = {"url": f"{base}/stream?series_id={rsid}&vid={v}&quality=1080P" if rsid else f"{base}/stream?vid={v}&quality=1080P",
                  "backup": None, "size": 0,
                  "definition": "1080P", "shape": "", "url_is_http": True,
                  "url_kind": "local_proxy", "codec": "bytevc1", "engine": ENGINE}
    return out


def video_model_tracks(model):
    return []


def get_video_tracks(vids, force=False, batch_size=5):
    return {}


def download_file(url, path):
    """简单流式下载(下载器用)。"""
    os.makedirs(os.path.dirname(os.path.abspath(path)) or ".", exist_ok=True)
    with _session.get(url, stream=True, timeout=TIMEOUT) as r:
        r.raise_for_status()
        with open(path, "wb") as f:
            for chunk in r.iter_content(1 << 16):
                if chunk:
                    f.write(chunk)
    return path


# ---------------------------------------------------------------- /stream 反向代理

_PASSTHROUGH_REQ = ("range", "if-range", "if-none-match", "if-modified-since")
_PASSTHROUGH_RESP = ("content-type", "content-length", "content-range", "accept-ranges",
                     "etag", "last-modified")


def _open_media(path, headers):
    hdrs = {k: v for k, v in headers.items() if k.lower() in _PASSTHROUGH_REQ}
    try:
        return _session.get(media_url(path), headers=hdrs, stream=True, timeout=(10, 600))
    except requests.RequestException as e:      # 核心半路挂了/连接被重置: 统一成 CoreError(不可达), /stream 才能回 502 而不是 500
        raise CoreError(f"Go 核心不可达 ({CORE_URL}): {e}") from e


def stream_response(series_id=None, ep="1", vid=None, quality="best", request_headers=None, head_only=False):
    """把核心的解密媒体流反向代理给浏览器: 透传 Range/If-Range, 回 206/200 与 Content-Range。

    核心重启后旧媒体路径会 404: 清掉该集缓存重新解析一次, 再失败才报错。
    """
    from fastapi.responses import StreamingResponse, Response
    from urllib.parse import quote

    headers = {k: v for k, v in (request_headers or {}).items()}
    # 不合法/多段 Range(bytes=abc、bytes=10-5、bytes=0-1,3-4): 按 RFC 7233 忽略, 回整段 200
    # (核心对这类会回 416 且带 Content-Length 却无正文, 客户端会报 IncompleteRead)
    _rk = next((k for k in headers if k.lower() == "range"), None)
    if _rk is not None:
        m = re.fullmatch(r"\s*bytes\s*=\s*(\d*)-(\d*)\s*", str(headers[_rk] or ""))
        if not m or (not m.group(1) and not m.group(2)) or (m.group(1) and m.group(2) and int(m.group(1)) > int(m.group(2))):
            headers.pop(_rk)
    title = None
    if not vid:
        vid, meta, _ = _vid_for(series_id, ep)
        title = meta.get("title")
    vid = str(vid)
    if not re.fullmatch(r"[0-9]{8,24}", vid):
        raise CoreError("Invalid media id")
    info = play_info(series_id, vid, quality, mode="full" if _prefer_full(vid) else None)
    r = _open_media(info["path"], headers)
    if r.status_code == 404:
        r.close()
        with _cache_lock:
            for k in [k for k in _cache if isinstance(k, tuple) and k and k[0] == "play" and k[1] == vid]:
                _cache.pop(k, None)
        info = play_info(series_id, vid, quality, mode="full" if _prefer_full(vid) else None)
        r = _open_media(info["path"], headers)
    if r.status_code >= 500 and (STREAM_MODE or "full").lower() == "range" and not _prefer_full(vid):
        # 核心 range 源一断就"粘死": 该 range 路径之后秒回 502(12-30 20:10 实测 3 次 502/0.05s), 直到核心重启。
        # 这集接下来半小时改走 full(本地缓存, 3GB/s), 否则电视每次拖动/再要一段都吃 502 → 又卡。
        r.close()
        _mark_range_broken(vid, f"HTTP {r.status_code}")
        with _cache_lock:
            for k in [k for k in _cache if isinstance(k, tuple) and k and k[0] == "play" and k[1] == vid]:
                _cache.pop(k, None)
        info = play_info(series_id, vid, quality, mode="full")
        r = _open_media(info["path"], headers)
    if r.status_code >= 400 and r.status_code != 416:
        try:                                # 流式响应: 只读前 200 字节; 核心半路断开也算不可达(502), 并且一定要 close
            body = next(r.iter_content(200), b"")[:200]
        except requests.RequestException as e:
            raise CoreError(f"Go 核心不可达 ({CORE_URL}): {e}") from e
        finally:
            r.close()
        raise CoreError(f"核心媒体 {r.status_code}: {body.decode('utf-8', 'ignore')}")
    if (STREAM_MODE or "full").lower() == "range" and r.status_code in (200, 206):
        _prefetch_full(series_id, vid, quality)      # 后台把整集下到本地缓存, 之后 Range 从磁盘切
    resp_headers = {k: v for k, v in r.headers.items() if k.lower() in _PASSTHROUGH_RESP}
    resp_headers.setdefault("Content-Type", "video/mp4")
    resp_headers.setdefault("Accept-Ranges", "bytes")
    resp_headers["Cache-Control"] = "private, max-age=3600"
    if title:
        fname = f"{sanitize(title)}_第{_int(ep, 1):03d}集.mp4"
        resp_headers["Content-Disposition"] = f"inline; filename=\"{vid}.mp4\"; filename*=UTF-8''{quote(fname)}"
    if head_only or r.status_code == 416:
        r.close()
        if not head_only:
            resp_headers.pop("Content-Length", None)   # 416 不带正文, 不能留 Content-Length
        return Response(status_code=r.status_code, headers=resp_headers)

    _declared = _int(resp_headers.get("Content-Length"), 0)
    _etag = (r.headers.get("ETag") or "").strip()
    _cr = re.fullmatch(r"\s*bytes\s+(\d+)-(\d+)/(\d+)", r.headers.get("Content-Range") or "")
    _start = int(_cr.group(1)) if _cr else 0
    _total = int(_cr.group(3)) if _cr else (_declared or 0)
    _log = logging.getLogger("uvicorn.error")

    def body():
        # 核心的 Range 响应可能在中途断掉(上游分块拉取失败后它直接 return)。残缺响应会让电视 WebView
        # 自己反复重发 Range, 12-24 就是这样把 600/分钟的限流桶打满、之后按下一集直接 429。
        # 所以这里不把残缺发给客户端, 而是自己向核心续拉剩余字节接着发, 最多续 3 次, 客户端无感。
        nonlocal r
        sent, repairs = 0, 0
        try:
            while True:
                broke = None
                if r is None:                      # 上一轮续拉失败已 close: 不读, 直接再续
                    broke = "retry"
                else:
                    try:
                        for chunk in r.iter_content(256 * 1024):
                            if chunk:
                                sent += len(chunk)
                                yield chunk
                    except requests.RequestException as e:
                        broke = type(e).__name__
                if not _declared or sent >= _declared:
                    if broke:
                        _log.warning("/stream 上游收尾中断: vid=%s 已发 %d/%d 字节 (%s)", vid, sent, _declared, broke)
                    return
                if repairs >= 3 or not _total or _start + sent >= _total:
                    _log.warning("/stream 上游截断且无法续拉: vid=%s 已发 %d/%d 字节 (%s)", vid, sent, _declared, broke or "eof")
                    return
                repairs += 1
                _log.warning("/stream 上游中断, 第 %d 次续拉: vid=%s 已发 %d/%d 字节 (%s)", repairs, vid, sent, _declared, broke or "eof")
                if repairs == 1 and (STREAM_MODE or "full").lower() == "range" and not _prefer_full(vid):
                    _mark_range_broken(vid, broke or "eof")     # 这集的 range 源断了, 后面的请求直接走 full
                time.sleep(0.3 * repairs)
                if r is not None:
                    r.close()
                    r = None
                # 续拉前让核心按 full 模式重备这一集: full = 并行分块整集下载(晚高峰也 0.5–2s), 下完 Range 就从
                # 本地缓存切, 不再碰刚断掉的那条 CDN 连接。12-30 晚 4 次都是续拉直接 502 后放弃 → 电视卡在一半。
                path_now = info["path"]
                try:
                    with _cache_lock:
                        for k in [k for k in list(_cache) if isinstance(k, tuple) and k and k[0] == "play" and k[1] == vid]:
                            _cache.pop(k, None)
                    path_now = play_info(series_id, vid, quality, mode="full")["path"]
                except CoreError as e:
                    _log.warning("/stream 重备(full)失败, 用原路径续拉: vid=%s %s", vid, e)
                hdr = {k: v for k, v in headers.items() if k.lower() not in ("range", "if-range")}
                want_start, want_end = _start + sent, _start + _declared - 1
                hdr["Range"] = f"bytes={want_start}-{want_end}"
                # 不带 If-Range: range 模式(CDN 实时)与 full 模式(本地缓存)的 ETag 不同, 带了核心会回 200 整段;
                # 同一 vid/清晰度是同一个文件, 用总长一致来保证拼接正确。
                try:
                    r2 = _open_media(path_now, hdr)
                except CoreError as e:
                    _log.warning("/stream 续拉失败: vid=%s %s", vid, e)
                    return
                if r2.status_code == 200 and _int(r2.headers.get("Content-Length"), 0) == _total and _total:
                    # 核心没按 Range 切(或 If-Range 语义回整段): 整段里跳过已发的字节, 剩下的就是续拉内容
                    _log.info("/stream 续拉拿到 200 整段, 跳过前 %d 字节继续: vid=%s (第 %d 次)", want_start, vid, repairs)
                    skip = want_start
                    leftover = b""
                    try:
                        for chunk in r2.iter_content(1024 * 1024):
                            if skip >= len(chunk):
                                skip -= len(chunk)
                                continue
                            leftover = chunk[skip:]          # 最后一块多出来的部分就是续拉内容
                            skip = 0
                            break
                    except requests.RequestException:
                        r2.close()
                        if repairs >= 3:
                            return
                        continue
                    if skip != 0:
                        r2.close()
                        return
                    r = r2
                    if leftover:
                        sent += len(leftover)
                        yield leftover
                    continue
                if r2.status_code != 206:
                    _log.warning("/stream 续拉返回 %d: vid=%s (第 %d 次)", r2.status_code, vid, repairs)
                    r2.close()
                    if repairs >= 3:
                        return
                    continue
                cr2 = re.fullmatch(r"\s*bytes\s+(\d+)-(\d+)/(\d+)", r2.headers.get("Content-Range") or "")
                if not cr2 or int(cr2.group(1)) != want_start or int(cr2.group(3)) != _total:
                    _log.warning("/stream 续拉 Content-Range 不一致, 放弃: vid=%s %s", vid, r2.headers.get("Content-Range"))
                    r2.close()
                    return
                _log.info("/stream 续拉成功: vid=%s 从第 %d 字节接上 (第 %d 次, %s)", vid, want_start, repairs, path_now[-28:])
                r = r2
        finally:
            if r is not None:
                r.close()

    async def abody():
        # 流媒体体不进 anyio 的默认线程池(40 个): 否则电视残缺重试/核心慢的时候, 40 个线程全卡在
        # iter_content 的 600s 读超时上, /feed /play 这些同步端点也排不到线程 → 整个 web 假死
        # (12-27 16:31 一条流断掉后就这样挂到 12-28 13:52 手动重启, 期间 smoke/看门狗都没能救)。
        # 专用线程池隔离: 流再怎么卡也只堵住流自己。
        # 注意 StopIteration 不能从 executor 里抛回来(Python 3.12+ 会变成 RuntimeError "StopIteration
        # interacts badly with generators"), 所以 _next 把结束转成哨兵。
        loop = asyncio.get_running_loop()
        it = body()
        try:
            while True:
                chunk = await loop.run_in_executor(_STREAM_POOL, _next, it)
                if chunk is _STREAM_END:
                    return
                yield chunk
        finally:
            await loop.run_in_executor(_STREAM_POOL, it.close)

    return StreamingResponse(abody(), status_code=r.status_code, headers=resp_headers)


# ---------------------------------------------------------------- 弹幕 / 评论 / 相关

def danmaku(series_id, vid, start_ms=0, duration_ms=600000):
    d = _get("/api/v1/danmaku", params={"series_id": str(series_id), "vid": str(vid),
                                        "start": int(start_ms), "duration": int(duration_ms)}, timeout=60)
    return [{"id": str(x.get("comment_id") or ""), "text": x.get("text") or "",
             "t": _int(x.get("offset_ms")) / 1000.0, "likes": _int(x.get("likes"))}
            for x in (d.get("items") or [])]


def comments(series_id, vid, cursor=""):
    d = _get("/api/v1/comments", params={"series_id": str(series_id), "vid": str(vid), "cursor": cursor or ""}, timeout=60)
    items = [{"id": str(x.get("comment_id") or ""), "text": x.get("text") or "", "author": x.get("author") or "",
              "avatar": x.get("avatar") or "", "t": _int(x.get("offset_ms")) / 1000.0, "likes": _int(x.get("likes")),
              "created": _int(x.get("created"))} for x in (d.get("items") or [])]
    return {"items": items, "next_cursor": d.get("next_cursor") or d.get("nextCursor") or ""}


def related(series_id):
    extra = _cache_get(("detail_extra", str(series_id)))
    if extra is None:
        get_episodes(series_id, force=True)     # episodes 本身可能还有 6h 缓存: 必须强制重拉, 否则 extra 永远补不回来
        extra = _cache_get(("detail_extra", str(series_id))) or {}
    out = []
    for d in extra.get("related") or []:
        it = _drama(d)
        if it["series_id"]:
            out.append(it)
    return out


def seasons(series_id):
    d = _get("/api/v1/series/seasons", params={"series_id": str(series_id)}, timeout=60)
    return [_drama(x) for x in (d.get("items") or []) if x.get("series_id")]


# ---------------------------------------------------------------- 下载到本机(MP4)

def sanitize(name):
    return re.sub(r'[\\/:*?"<>|]', "_", str(name or "")).strip()[:60] or "untitled"


OUT_DIR = os.environ.get("HONGGUO_DOWNLOAD_DIR") or os.path.join(os.path.dirname(os.path.abspath(__file__)), "downloads")

_dm = None
_dm_lock = threading.Lock()


class DownloadManager:
    """与旧 downloader.DownloadManager 同形的极简实现: 从核心拉已解密的 MP4 落盘。"""

    def __init__(self, concurrency=3):
        from concurrent.futures import ThreadPoolExecutor
        self.pool = ThreadPoolExecutor(max_workers=max(1, int(concurrency)))
        self.tasks = {}
        self.lock = threading.Lock()

    def submit(self, series_id, rng="all", ep_covers=False):
        meta, eps = get_episodes(series_id)
        total = len(eps)
        want = set(parse_range(rng, total))
        sel = [e for e in eps if e["index"] in want] or eps[:0]
        tid = f"t{int(time.time() * 1000)}"
        folder = os.path.join(OUT_DIR, sanitize(meta["title"]))
        os.makedirs(folder, exist_ok=True)
        task = {"id": tid, "series_id": str(series_id), "title": meta["title"], "state": "下载中",
                "done": 0, "total": len(sel), "failed": 0, "folder": folder, "errors": []}
        with self.lock:
            self.tasks[tid] = task

        def run_one(e):
            try:
                info = play_info(series_id, e["vid"], "1080P", "full")
                dest = os.path.join(folder, f"第{e['index']:03d}集.mp4")
                download_file(media_url(info["path"]), dest)
                with self.lock:
                    task["done"] += 1
            except Exception as ex:
                with self.lock:
                    task["failed"] += 1
                    task["errors"].append(f"第{e['index']}集: {ex}")

        futures = [self.pool.submit(run_one, e) for e in sel]

        def finish(_):
            with self.lock:
                task["state"] = "完成" if not task["failed"] else ("完成(部分失败)" if task["done"] else "错误")

        if futures:
            futures[-1].add_done_callback(finish)
        else:
            task["state"] = "错误"
        return tid

    def status(self, task_id=None):
        with self.lock:
            if task_id:
                t = self.tasks.get(str(task_id))
                return dict(t) if t else {"state": "错误", "error": "任务不存在", "done": 0, "total": 0, "failed": 0}
            return [dict(t) for t in self.tasks.values()]


def parse_range(ep, total):
    total = min(int(total or 0), 2000)
    if not ep or ep == "all":
        return list(range(1, total + 1))
    m = re.match(r"(\d+)-(\d+)$", str(ep))
    if m:
        return list(range(int(m.group(1)), min(int(m.group(2)), total) + 1))
    if str(ep).isdigit():
        return [int(ep)]
    return []


def manager(concurrency=3):
    global _dm
    with _dm_lock:
        if _dm is None:
            _dm = DownloadManager(concurrency)
        return _dm


# ---------------------------------------------------------------- 账号/库(供 desktop_account_go 用)

def account_status():
    return _get("/api/v1/account", timeout=15)


def account_post(action, body=None, timeout=120):
    """POST /api/v1/account/<action> → (status, error)。

    核心用 400 + {ok:false, error, data:当前status} 表达业务失败(验证码错误、要求上行短信验证等),
    这里不抛异常, 把 status 和 error 一起交还给调用方判断。
    """
    try:
        r = _session.post(CORE_URL + f"/api/v1/account/{action}", json=body or {}, timeout=timeout)
    except requests.RequestException as e:
        raise CoreError(f"Go 核心不可达 ({CORE_URL}): {e.__class__.__name__}")
    try:
        data = r.json()
    except ValueError:
        raise UpstreamResponseError(r)
    status = data.get("data") or {}
    if r.status_code >= 500 or (not data.get("ok") and not isinstance(status, dict)):
        raise CoreError(str(data.get("error") or f"Go 核心 {r.status_code}"))
    if not data.get("ok"):
        return status, str(data.get("error") or f"Go 核心 {r.status_code}")
    return status, None


def library_snapshot():
    return _get("/api/v1/library", timeout=30)


_owner_cache = {"at": 0.0, "id": None, "gen": 0}
_owner_lock = threading.Lock()


def invalidate_owner_cache():
    """登录/退出后 owner 变了: 必须清缓存, 否则 60 秒内会带着旧 owner 写库被核心拒绝。"""
    with _owner_lock:
        _owner_cache["id"] = None
        _owner_cache["at"] = 0.0
        _owner_cache["gen"] += 1


def library_change(change):
    """写本地库(进度/收藏/点赞)。核心要求 owner_id 与当前库一致(未登录为空串, 登录后为 uid)。"""
    change = dict(change or {})
    if "owner_id" not in change:
        # 每 30 秒一次的进度上报都会走到这里; 不要每次都拉整库快照(几百条)只为拿 owner_id
        with _owner_lock:
            cached = _owner_cache["id"]
            stale = cached is None or time.time() - _owner_cache["at"] > 60
            gen = _owner_cache["gen"]
        for _attempt in range(2):
            if not stale:
                break
            # 拉快照(网络, 最长 30s)不持锁: 否则登录/退出的 invalidate 会被卡住
            try:
                val = str(library_snapshot().get("owner_id") or "")
            except CoreError:
                with _owner_lock:             # 读不到: 用"此刻"的缓存值(拉快照的几秒里可能刚好登录/退出了)
                    cached = _owner_cache["id"]
                break
            with _owner_lock:
                if _owner_cache["gen"] == gen:          # 期间没登录/退出: 采用
                    _owner_cache["id"] = val
                    _owner_cache["at"] = time.time()
                    cached = val
                    stale = False
                else:                                   # 期间登录/退出过: 这次结果作废, 用新身份再拉一次
                    gen = _owner_cache["gen"]
                    cached = _owner_cache["id"]
                    stale = cached is None or time.time() - _owner_cache["at"] > 60
        change["owner_id"] = cached or ""
    return _post("/api/v1/library", body=change, timeout=30)


# ---------------------------------------------------------------- 安装到 hongguo 模块

def install(ns):
    """把上面的实现装进 hongguo 模块命名空间(其它模块都是 `import hongguo as H` 后按属性调用)。"""
    ns["CORE_URL"] = CORE_URL          # /engine 显示核心地址; server.py 的 isinstance(e, H.UpstreamResponseError) 判定
    ns["UpstreamResponseError"] = UpstreamResponseError
    ns["invalidate_owner_cache"] = invalidate_owner_cache
    for name in ("search", "rank", "latest", "filters", "browse", "get_episodes", "get_episodes_batch",
                 "get_video_urls", "get_video_tracks", "video_model_tracks", "download_file", "manager",
                 "RANK_BOARDS", "RANK_NAMES", "GENRES", "GENRE_NAMES", "SIGN_SERVERS", "ENGINE", "CoreError",
                 "play_info", "play_path", "media_url", "stream_response", "danmaku", "comments", "related",
                 "seasons", "rank_boards", "health", "is_ready", "account_status", "account_post",
                 "library_snapshot", "library_change", "feed", "ai_search", "FEED_CHANNELS"):
        ns[name] = globals()[name]
    ns["ENGINE"] = ENGINE
