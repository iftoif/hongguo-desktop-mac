# -*- coding: utf-8 -*-
"""本地维护: 红果账号同步路由 —— Go 核心版。

与 desktop_account_api.py 的路由路径/返回形状完全一致(/desktop/account/status|send_code|
login|logout|remote|progress|favorite), 但登录、设备身份、云端历史/收藏/进度同步全部交给
Go 核心(/api/v1/account/*, /api/v1/library), 不再依赖 unidbg 签名 + passport 签名链。

前端(index.html)无需改动即可切换; 多出来的是 mfa 字段(上行短信验证的号码/内容/二维码)。
"""
import re
import time

from fastapi import HTTPException, Query

import engine_go as EG


def _sid(value):
    text = str(value or "").strip()
    if not re.fullmatch(r"[0-9]{8,24}", text):
        raise HTTPException(400, "Invalid series id")
    return text


def _session_view(status):
    """把核心 accountStatus 翻成前端旧形状。"""
    profile = status.get("profile") or {}
    sync = status.get("sync") or {}
    return {
        "loggedIn": bool(status.get("logged_in")),
        "userName": profile.get("name") or "",
        "uid": profile.get("uid") or "",
        "mobile": status.get("phone") or profile.get("phone") or "",
        "avatar": profile.get("avatar") or "",
        "phase": status.get("phase") or "",
        "loginMethod": status.get("login_method") or "",
        "sync": sync,
        "qrLoginAvailable": bool(status.get("qr_login_available")),
        "error": status.get("error") or "",
        "engine": EG.ENGINE,
        "restorable": False,
    }


def _mfa_view(status):
    """处于上行短信验证阶段时返回 mfa 信息, 否则 None。"""
    if status.get("phase") != "mfa":
        return None
    return {
        "smsNumber": status.get("sms_number") or "",
        "smsContent": status.get("sms_content") or "",
        "smsQR": status.get("sms_qr") or "",
        "smsState": status.get("sms_state") or "",
        "expiresAt": status.get("mfa_expires_at") or 0,
    }


def _account(action, body=None):
    """POST /api/v1/account/<action> → (status, error); 业务失败(400)时 status 照常带回。"""
    try:
        return EG.account_post(action, body=body, timeout=120)
    except EG.UpstreamResponseError:       # 必须放在 CoreError 前面: 它现在是 CoreError 的子类, 核心回非 JSON 属于 502 而不是业务 400
        raise HTTPException(502, "Go 核心返回异常")
    except EG.CoreError as e:
        return None, str(e)


def _library_view(snap, limit):
    entries = snap.get("entries") or []

    def _title(t):
        # 云端个别历史条目的 book_name 是百分号编码的 UTF-8(显示成 %E4%B8%87… 乱码): 这里兜底解码
        t = str(t or "")
        if re.search(r"%[0-9A-Fa-f]{2}", t):
            try:
                from urllib.parse import unquote
                u = unquote(t)
                if u and u != t and not re.search(r"%[0-9A-Fa-f]{2}", u):
                    return u
            except Exception:
                pass
        return t

    def _view(e):
        d = e.get("drama") or {}
        return {"seriesId": str(d.get("series_id") or e.get("series_id") or ""), "title": _title(d.get("title")),
                "cover": d.get("cover_fallback") or d.get("cover") or "",
                "episode": int(e.get("episode") or 0), "total": int(d.get("episode_count") or 0),
                "position": int(e.get("position") or 0), "updatedAt": int(e.get("last_played_at") or 0)}

    history = sorted([e for e in entries if e.get("last_played_at")],
                     key=lambda x: int(x.get("last_played_at") or 0), reverse=True)
    favorites = sorted([e for e in entries if e.get("favorite_at")],
                       key=lambda x: int(x.get("favorite_at") or 0), reverse=True)
    hist = [_view(e) for e in history[:limit]]
    favs = [_view(e) for e in favorites[:limit]]

    # 云端历史里个别条目没有封面/标题是编码乱码: 用详情目录补元数据(6h 缓存, 只补本页缺的, 并发拉)
    need = [v for v in hist + favs if (not v["cover"] or not v["title"] or v["title"].startswith("%")) and v["seriesId"]]
    if need:
        from concurrent.futures import ThreadPoolExecutor

        def _fill(v):
            try:
                meta, eps = EG.get_episodes(v["seriesId"])
            except EG.CoreError:
                return
            if not v["cover"] and meta.get("cover"):
                v["cover"] = meta["cover"]
            if (not v["title"] or v["title"].startswith("%")) and meta.get("title"):
                v["title"] = _title(meta["title"])
            if not v["total"]:
                v["total"] = len(eps)
        try:
            with ThreadPoolExecutor(max_workers=6) as ex:
                list(ex.map(_fill, need))
        except Exception:
            pass
    return {"history": hist, "historyTotal": len(history), "favorites": favs,
            "historyOk": True, "favoritesOk": True, "error": "",
            "cloud": snap.get("cloud") or {}}


def register(app):
    @app.get("/desktop/account/status")
    def desktop_account_status():
        try:
            return _session_view(EG.account_status())
        except EG.CoreError as e:
            raise HTTPException(502, str(e))

    @app.post("/desktop/account/send_code")   # 改状态的接口只收 POST: <img src> 这类跨站 GET 打不进来
    def desktop_account_send_code(mobile: str = Query(..., min_length=11, max_length=11)):
        mobile = mobile.strip()
        if not mobile.isdigit() or not mobile.startswith("1"):
            raise HTTPException(400, "手机号格式不对")
        # 国内号码: 核心按 country_code(默认 +86) + 本地 11 位数字归一化, phone 只传数字
        try:
            EG._post("/api/v1/account/send-code", body={"phone": mobile}, timeout=60)
        except EG.UpstreamResponseError:   # 同上: 先于 CoreError
            raise HTTPException(502, "Go 核心返回异常")
        except EG.CoreError as e:
            raise HTTPException(400, str(e))
        try:
            st = EG.account_status()
        except EG.CoreError as e:
            raise HTTPException(502, str(e))
        return {"sent": True, "hasTicket": False, "retryTime": int(st.get("retry_after") or 0),
                "phase": st.get("phase")}

    @app.post("/desktop/account/login")
    def desktop_account_login(mobile: str = Query(..., min_length=11, max_length=11),
                              code: str = Query(..., min_length=4, max_length=8),
                              ticket: str = Query("", max_length=2000)):
        if ticket == "go-verify":
            # 第二步: 用户已按提示发上行短信, 轮询核心确认并完成登录
            status, err = _account("verify")
            status = status or {}
            view = _session_view(status)
            if view["loggedIn"]:
                EG.invalidate_owner_cache()
                return dict(view, mfaRequired=False, loggedIn=True)
            # 短信还没到时核心回 ok=false+phase=mfa: 这不是失败, 仍要回 mfaRequired 让前端继续等
            mfa = _mfa_view(status)
            if mfa:
                return {"mfaRequired": True, "ticket": "go-verify", "mfa": mfa,
                        "error": status.get("error") or "还没收到你的上行短信, 发送后等几秒再点"}
            if err:
                raise HTTPException(400, err)
            raise HTTPException(400, status.get("error") or "验证失败, 请重新获取验证码")
        # 第一步: 验证码登录
        status, err = _account("login", body={"phone": mobile.strip(), "code": code.strip()})
        if status is None:
            status = {}
        view = _session_view(status)
        mfa = _mfa_view(status)
        if mfa:
            return {"mfaRequired": True, "ticket": "go-verify", "mfa": mfa,
                    "error": status.get("error") or "需安全验证: 按提示用本机发送一条短信"}
        if not view["loggedIn"]:
            raise HTTPException(400, (status.get("error") or err or "登录失败"))
        EG.invalidate_owner_cache()      # 登录后 owner 变了
        return dict(view, mfaRequired=False)

    @app.post("/desktop/account/logout")
    def desktop_account_logout():
        try:
            EG._post("/api/v1/account/logout", timeout=30)
        except EG.CoreError:
            pass
        EG.invalidate_owner_cache()      # 退出后 owner 变了
        return {"loggedIn": False}

    @app.get("/desktop/account/remote")
    def desktop_account_remote(limit: int = Query(30, ge=1, le=500), refresh: bool = Query(False)):
        """云端观看历史/收藏: 核心在登录后自动拉取云端库并合并到本地库, 这里触发一次同步再读快照。"""
        try:
            status = EG.account_status()
        except EG.CoreError as e:
            raise HTTPException(502, str(e))
        if not status.get("logged_in"):
            return {"history": [], "historyTotal": 0, "favorites": [], "historyOk": False,
                    "favoritesOk": False, "error": "未登录"}
        # 最近 5 分钟同步过、没有待传、现在也没在同步、且不是手动点 ↻ → 不再触发/等待(以前每次打开账号页都要白等 3 秒)。
        # 不能"同步过一次就永久跳过": 手机端新看的历史/收藏要靠再次 sync 才会拉下来。
        _sync = status.get("sync") or {}
        _last = 0.0
        try:
            _last = float(_sync.get("last_sync") or 0)      # 核心给的是毫秒时间戳(13 位); 非数字就当没同步过
        except (TypeError, ValueError):
            _last = 0.0
        if 0 < _last < 1e11:                                # 万一给的是秒: 换成毫秒
            _last *= 1000
        _fresh = bool(_last) and (time.time() * 1000 - _last) < 5 * 60 * 1000
        if not refresh and str(_sync.get("state") or "") in ("idle", "synced") and _fresh and not int(_sync.get("pending") or 0):
            try:
                snap = EG.library_snapshot()
            except EG.CoreError as e:
                return {"history": [], "historyTotal": 0, "favorites": [], "historyOk": False,
                        "favoritesOk": False, "error": str(e)}
            return _library_view(snap, limit)
        # 核心的 /account/sync 只是 signalSync(): 云端拉取在后台异步跑, 立刻读快照会拿到同步前的空库
        # (表现为刚登录就"云端暂无历史/收藏")。这里等它跑完: 先等到 syncing 出现, 再等它离开 syncing。
        import time as _time
        try:
            EG._post("/api/v1/account/sync", timeout=15)
        except EG.CoreError:
            pass
        deadline = _time.monotonic() + 30
        seen_syncing = False
        while _time.monotonic() < deadline:
            try:
                st = (EG.account_status().get("sync") or {}).get("state") or ""
            except EG.CoreError:
                break
            if st == "syncing":
                seen_syncing = True
            elif seen_syncing or st == "error" or st == "local":
                break
            elif not seen_syncing and _time.monotonic() > deadline - 27:
                break  # 3s 内没进入 syncing: 认为没有待同步, 直接读快照
            _time.sleep(1)
        try:
            snap = EG.library_snapshot()
        except EG.CoreError as e:
            return {"history": [], "historyTotal": 0, "favorites": [], "historyOk": False,
                    "favoritesOk": False, "error": str(e)}
        return _library_view(snap, limit)

    @app.get("/desktop/account/progress")
    def desktop_account_progress_get(series_id: str = Query(..., max_length=40)):
        """只读: 某剧在本地库(含已合并的云端历史)里的观看进度 —— 详情页"继续播放"用。不触发同步, 不等锁。"""
        sid = _sid(series_id)
        try:
            snap = EG.library_snapshot()
        except EG.CoreError as e:
            raise HTTPException(502, str(e))
        for e in snap.get("entries") or []:
            d = e.get("drama") or {}
            if str(d.get("series_id") or e.get("series_id") or "") != sid:
                continue
            if not e.get("last_played_at"):
                continue
            return {"ok": True, "episode": int(e.get("episode") or 0), "position": int(e.get("position") or 0),
                    "duration": int(e.get("duration") or 0), "total": int(d.get("episode_count") or 0),
                    "updatedAt": int(e.get("last_played_at") or 0), "completed": bool(e.get("completed"))}
        return {"ok": False}

    @app.post("/desktop/account/progress")
    def desktop_account_progress(series_id: str = Query(...), ep: int = Query(..., ge=1, le=10000),
                                 total: int = Query(0, ge=0, le=100000),
                                 position: int = Query(0, ge=0),
                                 duration: int = Query(0, ge=0),
                                 title: str = Query("", max_length=120),
                                 cover: str = Query("", max_length=500)):
        """观看进度写进核心的本地库; 登录状态下核心会把它同步到云端(手机 App 可见)。"""
        sid = _sid(series_id)
        try:
            meta, eps = EG.get_episodes(sid)
        except EG.CoreError as e:
            raise HTTPException(400, str(e))
        target = next((e for e in eps if e["index"] == ep), None)
        if not target:
            raise HTTPException(404, "集号不存在")
        drama = {"series_id": sid, "title": title or meta.get("title") or sid, "episode_count": total or len(eps)}
        cover = cover or meta.get("cover") or ""
        if cover:
            drama["cover"] = cover
        try:
            EG.library_change({"action": "progress", "series_id": sid, "drama": drama,
                               "episode": int(ep), "video_id": target["vid"],
                               "position": min(float(position), 86400.0), "duration": min(float(duration), 86400.0),
                               "completed": bool(duration and position and position >= duration - 5 and position * 2 >= duration)})   # 和页面 isFinished 一个口径: 要有进度、离结尾不到 5 秒、且至少过半
        except EG.CoreError as e:
            raise HTTPException(502, str(e) or "进度同步失败")
        return {"synced": True, "episode": ep}

    @app.post("/desktop/account/favorite")
    def desktop_account_favorite(series_id: str = Query(...), favorite: bool = Query(...)):
        sid = _sid(series_id)
        try:
            meta, eps = EG.get_episodes(sid)
        except EG.CoreError as e:
            raise HTTPException(400, str(e))
        try:
            EG.library_change({"action": "favorite", "series_id": sid,
                               "drama": {"series_id": sid, "title": meta.get("title") or sid,
                                         "episode_count": len(eps), "cover": meta.get("cover") or ""},
                               "value": bool(favorite)})
        except EG.CoreError as e:
            raise HTTPException(502, str(e) or "收藏同步失败")
        return {"synced": True, "favorite": bool(favorite)}
