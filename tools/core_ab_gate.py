#!/usr/bin/env python3
"""核心换版本前的门禁: 服务器上双实例交替 A/B(在服务器上跑)。

用法(服务器): python3 /opt/hongguo/tools/core_ab_gate.py <旧二进制> <新二进制>
  各起一个实例(8798/8799, 全新 data-dir, 复制 account.json), 对同一批剧交替请求两轮,
  新实例必须全 ok 才算 PASS。剧单包含上次 0009 翻车的那 4 部 sid(解析模型会 VIDEO_MODEL_EMPTY)。
起因: 0009(媒体 CDN 强制 HTTP/1.1) 单测全绿、smoke 通过, 但线上大面积解析失败——只有双实例交替才测得出来。
"""
import hashlib, http.client, json, re, sys, time, urllib.request, urllib.error, subprocess, os, shutil

MUST = ["7721091749283646489", "7712491591448923161", "7717873180605434905", "7703519230892723224"]


def start(binary, port):
    d = f"/tmp/hg-ab-{port}"
    shutil.rmtree(d, ignore_errors=True); os.makedirs(d)
    shutil.copy("/opt/hongguo/data/core/account.json", d)
    p = subprocess.Popen([binary, "--port", str(port), "--data-dir", d], stdout=open(f"{d}/log", "w"), stderr=subprocess.STDOUT, start_new_session=True)
    for _ in range(60):
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/status", timeout=2).read(); break
        except Exception:
            time.sleep(0.5)
    v = json.load(urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/status", timeout=5)).get("version")
    return p, d, v


def stop(p, d):
    p.terminate()
    try:
        p.wait(timeout=5)
    except Exception:
        p.kill()
    shutil.rmtree(d, ignore_errors=True)


def probe(port, sid, vid):
    t = time.time()
    try:
        d = json.load(urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/play/info?series_id={sid}&vid={vid}&quality=1080P&fallback=1", timeout=300))
        r = "ok" if d.get("ok") else (d.get("error") or "?")
    except urllib.error.HTTPError as e:
        try:
            r = json.load(e).get("error") or f"HTTP{e.code}"
        except Exception:
            r = f"HTTP{e.code}"
    except Exception as e:
        r = type(e).__name__
    return r, round(time.time() - t, 2)


def main():
    def range_check(port, sid, vid):
        """直打实例的 range 路径: 整段 Range 读完要和 Content-Range 声明一致; 再取头/中各 1MiB 的 sha 给新旧比对。"""
        info = json.load(urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/play/info?series_id={sid}&vid={vid}&quality=1080P&mode=range", timeout=180))
        path = info["data"]["path"]
        c = http.client.HTTPConnection("127.0.0.1", port, timeout=300)
        c.request("GET", path, headers={"Range": "bytes=0-0"})
        r = c.getresponse(); r.read()
        total = int(r.getheader("Content-Range").split("/")[-1]); c.close()
        c = http.client.HTTPConnection("127.0.0.1", port, timeout=300)
        t = time.time()
        c.request("GET", path, headers={"Range": f"bytes=0-{total - 1}"})
        r = c.getresponse()
        cr = re.fullmatch(r"\s*bytes\s+(\d+)-(\d+)/(\d+)", r.getheader("Content-Range") or "")
        declared = int(cr.group(2)) - int(cr.group(1)) + 1 if cr else 0
        h = hashlib.sha256(); n = 0; err = ""
        try:
            while True:
                b = r.read(256 * 1024)
                if not b:
                    break
                h.update(b); n += len(b)
        except Exception as e:
            err = type(e).__name__
        c.close()
        ok = r.status == 206 and declared > 0 and n == declared and not err
        return {"ok": ok, "status": r.status, "n": n, "declared": declared, "total": total, "err": err, "sha": h.hexdigest()[:16], "t": round(time.time() - t, 2)}


    old_b, new_b = sys.argv[1], sys.argv[2]
    po, do, vo = start(old_b, 8798)
    pn, dn, vn = start(new_b, 8799)
    try:
        sids = list(MUST)
        for pg in (1, 4, 5):
            feed = json.load(urllib.request.urlopen(f"http://127.0.0.1:8798/api/v1/feed?channel=recommend&offset={pg * 20}", timeout=60))
            for it in feed["data"]["items"][:4]:
                s = str(it.get("series_id") or it.get("id"))
                if s not in sids:
                    sids.append(s)
        vids = {}
        for sid in sids:
            try:
                eps = json.load(urllib.request.urlopen(f"http://127.0.0.1:8798/api/v1/series/detail?series_id={sid}", timeout=60))["data"]["episodes"]
                vids[sid] = eps[0]["video_id"]
            except Exception:
                vids[sid] = None
        print(f"旧 {vo} @8798  新 {vn} @8799  共 {len(sids)} 部剧, 每部交替两轮")
        print(f"{'sid':22s} {'旧1':16s} {'新1':16s} {'旧2':16s} {'新2':16s}  秒(旧/新)")
        res = {"old": [], "new": []}
        for sid in sids:
            if not vids[sid]:
                print(sid, "episodes 取不到, 跳过"); continue
            o1 = probe(8798, sid, vids[sid]); n1 = probe(8799, sid, vids[sid])
            n2 = probe(8799, sid, vids[sid]); o2 = probe(8798, sid, vids[sid])
            res["old"] += [o1[0], o2[0]]; res["new"] += [n1[0], n2[0]]
            bad = [x[0] for x in (o1, n1, n2, o2) if x[0] != "ok"]
            print(f"{sid:22s} {o1[0]:16s} {n1[0]:16s} {o2[0]:16s} {n2[0]:16s}  {o1[1]}/{n1[1]}  {('FAIL:' + ','.join(bad)) if bad else ''}")
        print(f"旧 ok {res['old'].count('ok')}/{len(res['old'])} | 新 ok {res['new'].count('ok')}/{len(res['new'])}")
        # range 路径: 整段读完要和声明一致, 且新旧解密结果逐字节相同(sha)
        range_ok = True
        for sid in [s for s in sids if vids[s]][:3]:
            ro = range_check(8798, sid, vids[sid]); rn = range_check(8799, sid, vids[sid])
            same = ro["sha"] == rn["sha"] and ro["total"] == rn["total"]
            range_ok = range_ok and rn["ok"] and same
            print(f"range {sid:22s} 旧 {ro['status']} {ro['n']}/{ro['declared']} {ro['t']}s | 新 {rn['status']} {rn['n']}/{rn['declared']} {rn['t']}s | 字节一致 {'✓' if same else '✗'} {('ERR ' + rn['err']) if rn['err'] else ''}")
        passed = bool(res["new"]) and res["new"].count("ok") == len(res["new"]) and range_ok
        print("GATE:", "PASS" if passed else "FAIL")
        return 0 if passed else 1
    finally:
        stop(po, do); stop(pn, dn)


if __name__ == "__main__":
    sys.exit(main())
