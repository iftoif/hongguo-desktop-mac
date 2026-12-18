import sys, json, base64, urllib.request, urllib.parse
auth = base64.b64encode(f"{sys.argv[1]}:{sys.argv[2]}".encode()).decode(); B = 'http://192.168.11.120:8788'
def get(p, **q):
    with urllib.request.urlopen(urllib.request.Request(B + p + '?' + urllib.parse.urlencode(q), headers={'Authorization': 'Basic ' + auth}), timeout=120) as r:
        return json.loads(r.read().decode())
for sid, idxs in [('7685699444766952473', (0, 247)), ('7717682679008742424', (0,)), ('7714699400303348761', (0,))]:
    eps = get('/episodes', series_id=sid)['episodes']
    for i in idxs:
        req = urllib.request.Request(B + '/stream?' + urllib.parse.urlencode({'series_id': sid, 'vid': eps[i]['vid'], 'quality': '1080P'}), headers={'Authorization': 'Basic ' + auth, 'Range': 'bytes=0-65535'})
        try:
            with urllib.request.urlopen(req, timeout=180) as r:
                b = r.read(); print(f"  {sid} 第{i+1:>3}集: HTTP {r.status} bytes={len(b)} magic={b[4:8]!r} eps_in_list={len(eps)}")
        except urllib.error.HTTPError as e:
            print(f"  {sid} 第{i+1}集: HTTP {e.code} {e.read().decode(errors='replace')[:100]}")
