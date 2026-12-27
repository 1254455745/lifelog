#!/usr/bin/env python3
"""行程记录 Mac 端接收服务（局域网）：
  PUT  /upload                     手表上传音频分段 / 定位日志
  POST /api/watch?after=<id>       手表上报状态并轮询远程指令（附带 peers：手机接收端地址）
  POST /api/phone/cmd?cmd=...      手机页面下发指令 start / stop / sync
  GET  /api/phone/state            手机页面轮询的状态
  POST /api/phone/announce         手机接收端 App 报到自己的局域网地址
  GET  /                           手机控制台网页（ui.html）
  GET  /phone.apk                  安卓手机接收端安装包（lifelog/phone/LifelogPhone.apk）
"""
import http.server, json, math, os, re, socketserver, subprocess, sys, threading, time, urllib.request

ROOT = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, ROOT)
import summ
DATA = os.environ.get('LIFELOG_DATA') or os.path.expanduser('~/Documents/行程记录')
AUDIO = os.path.join(DATA, 'audio')
LOC = os.path.join(DATA, 'loc.jsonl')
CMDS = os.path.join(DATA, 'cmds.json')
STATUS = os.path.join(DATA, 'watch_status.json')
PEER = os.path.join(DATA, 'peer.json')
QUEUE = os.path.join(DATA, 'phone_queue.json')
APK = os.path.join(ROOT, 'phone', 'LifelogPhone.apk')
UI = os.path.join(ROOT, 'ui.html')
GEO = os.path.join(DATA, 'geo_cache.json')
WIFI_DIR = os.path.join(os.path.dirname(ROOT), 'wifi-watch')
STARTED_AT = time.time()
PORT = int(os.environ.get('LIFELOG_PORT', '8787'))   # 默认 8787；演示/测试可用 LIFELOG_PORT 换端口
HOST = os.environ.get('LIFELOG_HOST') or '0.0.0.0'
OFFLINE_MAP = os.environ.get('LIFELOG_OFFLINE_MAP') == '1'
PREVIEW = summ.PREVIEW
if PREVIEW:
    HOST = '127.0.0.1'
    OFFLINE_MAP = True

def daemon_state():
    """两个被 launchd 常驻的后台服务是否在运行（给网页状态行显示用）。"""
    out = {'server': {'ok': True, 'pid': os.getpid(), 'uptime': int(time.time() - STARTED_AT)}}
    best = 0.0
    for fn in ('status.json', 'state.json', 'daemon.log'):
        try:
            best = max(best, os.path.getmtime(os.path.join(WIFI_DIR, fn)))
        except OSError:
            pass
    age = int(time.time() - best) if best else -1
    out['wifi'] = {'ok': bool(best and age < 75), 'age': age}
    return out

lock = threading.Lock()
seen_loc = set()
if os.path.exists(LOC):
    with open(LOC, encoding='utf-8') as f:
        for line in f:
            seen_loc.add(line.rstrip('\n'))

state = {'watch': {}, 'lastSeen': 0, 'cmds': [], 'nextId': 1, 'peer': None, 'queue': []}
if os.path.exists(CMDS):
    try:
        state['cmds'] = json.load(open(CMDS, encoding='utf-8'))
        state['nextId'] = max([c['id'] for c in state['cmds']] + [0]) + 1
    except Exception:
        pass
if os.path.exists(STATUS):
    try:
        state['watch'] = json.load(open(STATUS, encoding='utf-8'))
    except Exception:
        pass
if os.path.exists(PEER):
    try:
        state['peer'] = json.load(open(PEER, encoding='utf-8'))
    except Exception:
        pass
if os.path.exists(QUEUE):
    try:
        q = json.load(open(QUEUE, encoding='utf-8'))
        state['queue'] = [x for x in q if isinstance(x, dict) and re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', str(x.get('name', '')))]
    except Exception:
        pass

REC_RE = re.compile(r'rec_\d{8}_\d{6}\.m4a$')

# 逆向地理编码缓存（坐标 -> 中文地址）：实现放在 geo.py，server 和 daydigest 共用同一份缓存
import geo as _geo
_geo_key = _geo.key
geo_lookup = _geo.lookup

def _haversine_m(lat1, lon1, lat2, lon2):
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    a = math.sin(dp/2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl/2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(a)))

def _day_points(date):
    """某天所有有效定位点（手表 + 手机），按时间升序。"""
    pts = []
    if not os.path.exists(LOC):
        return pts
    try:
        with open(LOC, encoding='utf-8') as f:
            for line in f:
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                if not isinstance(o, dict) or o.get('src') in ('hb', 'ev'):
                    continue
                t = o.get('t') or 0
                if not isinstance(t, (int, float)) or not (0 < t < 253402300800000):
                    continue
                if time.strftime('%Y-%m-%d', time.localtime(t / 1000)) != date:
                    continue
                lat, lon = o.get('lat'), o.get('lon')
                if not isinstance(lat, (int, float)) or not isinstance(lon, (int, float)):
                    continue
                if not (-90 <= lat <= 90 and -180 <= lon <= 180):
                    continue
                acc = o.get('acc')
                if not isinstance(acc, (int, float)) or not math.isfinite(acc) or acc < 0:
                    acc = 0
                pts.append({'t': int(t), 'lat': float(lat), 'lon': float(lon), 'acc': acc,
                            'src': o.get('src') or 'watch'})
    except Exception:
        pass
    pts.sort(key=lambda x: x['t'])
    return pts

def loc_log(date, max_fetch=5):
    """把某天的点聚合成「停留地点记录」：几点到几点、在哪个地址。"""
    pts = _day_points(date)
    clusters = []
    for p in pts:
        if clusters:
            c = clusters[-1]
            gap = p['t'] - c['t1']
            dist = _haversine_m(c['lat0'], c['lon0'], p['lat'], p['lon'])
            # 同一片区域（约 800 米内）且没断开超过 20 分钟，算同一次停留/途经
            if gap <= 20 * 60 * 1000 and dist <= 800:
                c['t1'] = p['t']
                c['n'] += 1
                c['sum_lat'] += p['lat']; c['sum_lon'] += p['lon']
                if p['src'] == 'phone': c['phone_n'] += 1
                continue
        clusters.append({'t0': p['t'], 't1': p['t'], 'lat0': p['lat'], 'lon0': p['lon'],
                         'n': 1, 'sum_lat': p['lat'], 'sum_lon': p['lon'],
                         'phone_n': 1 if p['src'] == 'phone' else 0})
    entries = []
    fetched = 0
    pending = 0
    for c in reversed(clusters):          # 最新的地点放最上面
        lat = round(c['sum_lat'] / c['n'], 6)
        lon = round(c['sum_lon'] / c['n'], 6)
        hit = _geo.peek(lat, lon)
        if hit is not None:
            addr, detail = hit.get('addr', ''), hit.get('detail', '')
        elif OFFLINE_MAP:
            addr, detail = '', ''
        elif fetched < max_fetch:
            fetched += 1
            addr, detail = geo_lookup(lat, lon)
        else:
            addr, detail = '', ''
            pending += 1
        src = 'phone' if c['phone_n'] == c['n'] else ('watch' if c['phone_n'] == 0 else 'mix')
        entries.append({'t0': c['t0'], 't1': c['t1'], 'lat': lat, 'lon': lon,
                        'count': c['n'], 'src': src, 'addr': addr, 'detail': detail})
    return {'ok': True, 'date': date, 'entries': entries, 'pending': pending}

def save_cmds():
    json.dump(state['cmds'], open(CMDS, 'w', encoding='utf-8'))
def save_status():
    json.dump(state['watch'], open(STATUS, 'w', encoding='utf-8'), ensure_ascii=False)
def save_peer():
    json.dump(state['peer'], open(PEER, 'w', encoding='utf-8'))
def save_queue():
    json.dump(state['queue'], open(QUEUE, 'w', encoding='utf-8'))

def queue_clean_locked():
    """清掉电脑上已经不存在的排队项，返回当前待传列表（需已持锁）。"""
    old = state.get('queue') or []
    q = []
    for it in old:
        nm = it.get('name') if isinstance(it, dict) else str(it)
        if isinstance(nm, str) and REC_RE.match(nm) and os.path.isfile(os.path.join(AUDIO, nm)):
            q.append({'name': nm, 't': (it.get('t') if isinstance(it, dict) else 0) or 0})
    if len(q) != len(old) and not PREVIEW:
        state['queue'] = q
        try: save_queue()
        except Exception: pass
    return q

def deliver_to_phone(name):
    """Mac 直接把某段录音推到手机接收端；失败就留在队列里等手机自己来取。"""
    try:
        path = os.path.join(AUDIO, name)
        if not os.path.isfile(path): return False
        urls = peer_urls()
        if not urls: return False
        with open(path, 'rb') as f:
            data = f.read()
        req = urllib.request.Request(urls[0].rstrip('/') + '/upload', data=data, method='PUT',
                                     headers={'X-Filename': name, 'Content-Type': 'application/octet-stream'})
        with urllib.request.urlopen(req, timeout=20) as r:
            obj = json.loads(r.read().decode('utf-8', 'ignore') or '{}')
            ok = r.status == 200 and bool(obj.get('ok'))
    except Exception as e:
        print('  phone direct push failed', name, e, flush=True)
        return False
    if ok:
        with lock:
            state['queue'] = [it for it in (state.get('queue') or [])
                              if (it.get('name') if isinstance(it, dict) else it) != name]
            save_queue()
            p = state.get('peer')
            if p is not None:
                arr = p.get('audio') or []
                if name not in arr: arr.append(name)
                p['audio'] = arr
                save_peer()
        print('  phone direct push ok', name, flush=True)
    return ok

def parse_rec(name):
    m = re.match(r'rec_(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})\.m4a$', name)
    if not m: return None
    y, mo, d, hh, mm, ss = map(int, m.groups())
    return int(time.mktime((y, mo, d, hh, mm, ss, 0, 0, -1)) * 1000)

def count_today_segs():
    today = time.strftime('%Y%m%d')
    try:
        return sum(1 for n in os.listdir(AUDIO) if n.startswith('rec_' + today + '_') and n.endswith('.m4a'))
    except OSError:
        return 0

def peer_urls():
    p = state.get('peer')
    if not p: return []
    if time.time() - float(p.get('t', 0)) > 24 * 3600: return []
    url = p.get('url') or ('http://%s:%s' % (p.get('ip'), p.get('port', 8787)))
    return [url]

def today_state():
    now = time.time()
    w = state['watch']
    gap = max(3.0, (w.get('pollGap') or 3000) / 1000.0)
    online = bool(w) and (now - state['lastSeen'] < gap * 2.5 + 6)
    today = time.strftime('%Y%m%d')
    segs = []
    audio_days = {}
    phone_audio = set()
    p = state.get('peer') or {}
    if p and time.time() - float(p.get('t', 0)) < 7 * 24 * 3600:
        for nm in (p.get('audio') or []):
            if isinstance(nm, str): phone_audio.add(nm)
    if os.path.isdir(AUDIO):
        for n in sorted(os.listdir(AUDIO), reverse=True):
            if not REC_RE.fullmatch(n):
                continue
            date = n[4:8] + '-' + n[8:10] + '-' + n[10:12]
            audio_days[date] = audio_days.get(date, 0) + 1
            if len(segs) >= 300 and not n.startswith('rec_' + today + '_'):
                continue
            ts = parse_rec(n)
            if ts is None: continue
            p = os.path.join(AUDIO, n)
            try: size, dur = summ.media_info(p)
            except OSError: continue
            segs.append({'name': n, 'ts': ts, 'dur': dur, 'size': size, 'today': n.startswith('rec_' + today + '_'),
                         'has_mac': True, 'has_phone': n in phone_audio})
    today_segs = [s for s in segs if s['today']]
    today_sec = sum(s['dur'] for s in today_segs)
    pts = _day_points(time.strftime('%Y-%m-%d'))
    return {
        'ok': True, 'host': 'mac', 'now': int(time.time() * 1000),
        'watch': w, 'online': online, 'lastSeen': int(state['lastSeen'] * 1000),
        'peer': None if PREVIEW else state.get('peer'),
        'today': {'seg_count': len(today_segs), 'seconds': today_sec, 'loc_points': len(pts),
                  'last_loc': (pts[-1] if pts else None),
                  'points': [[p['t'], p['lat'], p['lon'], p.get('acc', 0), 1 if p.get('src') == 'phone' else 0] for p in pts][-2000:]},
        'segs': segs[:300],
        'audioDays': audio_days, 'offlineMap': OFFLINE_MAP, 'readOnly': PREVIEW,
        'queue': [it['name'] for it in queue_clean_locked()],
        'daemon': daemon_state(),
    }

def day_state(date):
    """概览和录音库共用轻量数据。只读已有缓存，浏览日期不启动模型。"""
    import studio
    try:
        t0, t1 = studio._day_range(date)
    except Exception:
        return {'ok': False, 'err': '日期格式不对'}
    pts = _day_points(date)
    peer = state.get('peer') or {}
    phone = set(peer.get('audio') or []) if time.time() - float(peer.get('t', 0)) < 7 * 86400 else set()
    segs = []
    for seg in studio.day_clips(date):
        name = seg['name']
        pieces = studio.read_transcript(seg)
        peaks = (studio._read_wave(seg) or {}).get('peaks', [])
        # 每条录音仅下发缩略波形。未转写和转写结果为空必须区分。
        n = len(peaks)
        bars = min(n, 52)
        thumb = []
        for i in range(bars):
            chunk = peaks[i*n//bars:(i+1)*n//bars]
            # 平方平均能保留强弱起伏，不会让一个尖峰撑满整根柱子。
            rms = math.sqrt(sum(x*x for x in chunk) / len(chunk))
            thumb.append(round(100 * min(1.0, rms)))
        segs.append({'name': name, 'ts': seg['ts'], 'dur': seg['dur'], 'size': seg['size'],
                     'has_mac': True, 'has_phone': name in phone, 'thumb': thumb,
                     'lines': len(pieces) if pieces is not None else None})
    return {
        'ok': True, 'date': date, 'today': date == time.strftime('%Y-%m-%d'),
        'loc_points': len(pts),
        'last_loc': pts[-1] if pts else None,
        'points': [[o['t'], o['lat'], o['lon'], o.get('acc', 0), 1 if o.get('src') == 'phone' else 0] for o in pts][-3000:],
        'segs': segs, 'from': t0, 'to': t1, 'offlineMap': OFFLINE_MAP,
    }

class H(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def log_message(self, fmt, *args):
        print('[%s] %s' % (time.strftime('%H:%M:%S'), fmt % args), flush=True)

    def _send(self, code, body, ctype='application/json; charset=utf-8', extra=None):
        if isinstance(body, (dict, list)):
            body = json.dumps(body, ensure_ascii=False).encode()
        elif isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        if extra:
            for k, v in extra.items(): self.send_header(k, v)
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_file(self, path, ctype, download_name=None):
        if not os.path.isfile(path):
            return self._send(404, {'ok': False, 'err': 'missing'})
        size = os.path.getsize(path)
        self.send_response(200)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(size))
        self.send_header('Cache-Control', 'no-store')
        if download_name:
            self.send_header('Content-Disposition', 'attachment; filename="%s"' % download_name)
        self.end_headers()
        try:
            with open(path, 'rb') as f:
                while True:
                    buf = f.read(65536)
                    if not buf: break
                    self.wfile.write(buf)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_audio(self, name):
        if not re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name):
            return self._send(400, {'ok': False, 'err': 'bad name'})
        path = os.path.join(AUDIO, name)
        if not os.path.isfile(path):
            return self._send(404, {'ok': False, 'err': 'missing'})
        size = os.path.getsize(path)
        start, end = 0, size - 1
        rng = self.headers.get('Range')
        partial = False
        if rng:
            m = re.match(r'bytes=(\d*)-(\d*)', rng)
            if m:
                if m.group(1): start = int(m.group(1))
                if m.group(2): end = int(m.group(2))
                if not m.group(1) and m.group(2):
                    start = max(0, size - int(m.group(2))); end = size - 1
                end = min(end, size - 1)
                if start > end or start >= size:
                    self.send_response(416)
                    self.send_header('Content-Range', 'bytes */%d' % size)
                    self.send_header('Content-Length', '0')
                    self.end_headers()
                    return
                partial = True
        length = end - start + 1
        self.send_response(206 if partial else 200)
        self.send_header('Content-Type', 'audio/mp4')
        self.send_header('Accept-Ranges', 'bytes')
        self.send_header('Content-Length', str(length))
        self.send_header('Cache-Control', 'no-store')
        if partial:
            self.send_header('Content-Range', 'bytes %d-%d/%d' % (start, end, size))
        self.end_headers()
        try:
            with open(path, 'rb') as f:
                f.seek(start)
                left = length
                while left > 0:
                    buf = f.read(min(65536, left))
                    if not buf: break
                    self.wfile.write(buf); left -= len(buf)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_DELETE(self):
        if PREVIEW:
            return self._preview_only()
        p = self.path.split('?')[0]
        if p.startswith('/api/audio/'):
            name = p[len('/api/audio/'):]
            if not re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name):
                return self._send(400, {'ok': False, 'err': 'bad name'})
            path = os.path.join(AUDIO, name)
            with lock:
                if os.path.exists(path):
                    os.remove(path)
                else:
                    return self._send(404, {'ok': False, 'err': 'missing'})
            print('  deleted audio', name, flush=True)
            return self._send(200, {'ok': True, 'deleted': name})
        return self._send(404, {'ok': False})

    def _apk_version(self):
        info = {'ok': True, 'versionCode': 0, 'versionName': '', 'size': 0}
        try:
            vj = os.path.join(ROOT, 'phone', 'version.json')
            if os.path.isfile(vj):
                info.update(json.load(open(vj, encoding='utf-8')))
            if os.path.isfile(APK):
                info['size'] = os.path.getsize(APK)
        except Exception:
            pass
        return info

    def _preview_only(self):
        self.close_connection = True
        return self._send(403, {'ok': False, 'err': '本机预览不支持此操作。'})

    def do_GET(self):
        p = self.path.split('?')[0]
        if PREVIEW and p in ('/phone.apk', '/app', '/api/phone/inbox', '/api/export/loc'):
            return self._preview_only()
        if p.startswith('/audio/'):
            return self._send_audio(p[len('/audio/'):])
        if p == '/':
            try:
                html = open(UI, encoding='utf-8').read()
            except Exception as e:
                return self._send(500, 'ui missing: %s' % e, 'text/plain; charset=utf-8')
            return self._send(200, html, 'text/html; charset=utf-8')
        if p == '/api/phone/state':
            with lock:
                d = today_state()
            return self._send(200, d)
        if p == '/api/watch/loc':
            # 给手表「位置」页用：某天合并后的定位点（含手机补充的点），原始 WGS84 坐标
            q = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
            ymd = qs.get('date', '') or time.strftime('%Y%m%d')
            if not re.fullmatch(r'\d{8}', ymd):
                return self._send(400, {'ok': False, 'err': 'bad date'})
            date = ymd[:4] + '-' + ymd[4:6] + '-' + ymd[6:]
            pts = _day_points(date)[-300:]
            out = [[p['t'], p['lat'], p['lon'], 1 if p['src'] == 'phone' else 0] for p in pts]
            return self._send(200, {'ok': True, 'date': date, 'points': out})
        if p == '/api/daemon':
            return self._send(200, {'ok': True, **daemon_state()})
        if p == '/api/day':
            q = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
            date = qs.get('date', '')
            if not re.fullmatch(r'\d{4}-\d{2}-\d{2}', date):
                return self._send(400, {'ok': False, 'err': '日期格式不对'})
            d = day_state(date)
            return self._send(200, d)
        if p == '/api/loclog':
            q = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
            date = qs.get('date', '') or time.strftime('%Y-%m-%d')
            if not re.fullmatch(r'\d{4}-\d{2}-\d{2}', date):
                return self._send(400, {'ok': False, 'err': '日期格式不对'})
            try:
                return self._send(200, loc_log(date))
            except Exception as e:
                return self._send(200, {'ok': False, 'err': str(e)})
        if p == '/status':
            with lock:
                files = sorted(os.listdir(AUDIO)) if os.path.isdir(AUDIO) else []
                loc_lines = sum(1 for _ in open(LOC, encoding='utf-8')) if os.path.exists(LOC) else 0
                peer = state.get('peer')
            return self._send(200, {'ok': True, 'app': 'lifelog', 'port': PORT, 'audio_files': len(files), 'latest': files[-3:], 'loc_lines': loc_lines, 'peer': None if PREVIEW else peer, 'preview': PREVIEW})
        if p == '/api/summaries':
            import summ as _s
            return self._send(200, {'ok': True, 'items': _s.load_summaries()[:40], 'progress': _s.progress(),
                                    'configured': os.path.isfile(_s.KEYFILE) and os.path.getsize(_s.KEYFILE) > 0})
        if p == '/api/summary/full':
            # 某条总结对应的完整转写原文（带时间戳）；旧总结会从转写缓存重建一次
            import summ as _s
            q = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
            try:
                frm, to = int(qs.get('from') or 0), int(qs.get('to') or 0)
            except Exception:
                return self._send(400, {'ok': False, 'err': 'bad range'})
            return self._send(200, _s.fulltext(frm, to))
        if p == '/api/summarize/progress':
            import summ as _s
            return self._send(200, {'ok': True, 'progress': _s.progress()})
        if p == '/api/wave':
            name = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in name.split('&') if '=' in x)
            import summ as _s
            nm = qs.get('name', '')
            try:
                if 'block' in qs:
                    return self._send(200, _s.waveform_detail(nm, int(qs['block'])))
                o = _s.waveform(nm)
                o = dict(o)
                # 声波上的高亮区间只取“识别出文字”的说话区间（读缓存，不现场跑 VAD）
                try:
                    cache = os.path.join(_s.TRANS_DIR, nm + '.json')
                    pieces = []
                    if os.path.isfile(cache):
                        tr = json.load(open(cache, encoding='utf-8'))
                        if tr.get('size') == os.path.getsize(os.path.join(_s.AUDIO, nm)):
                            pieces = _s._clean_segments(tr.get('segments') or [])
                    o['speech'] = _s.merge_speech(pieces)
                except Exception:
                    o['speech'] = []
                return self._send(200, o)
            except Exception as e:
                return self._send(200, {'ok': False, 'err': str(e)})
        if p == '/api/studio':
            q = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
            import studio as _st
            date = qs.get('date', '') or time.strftime('%Y-%m-%d')
            if not re.fullmatch(r'\d{4}-\d{2}-\d{2}', date):
                return self._send(400, {'ok': False, 'err': '日期格式不对'})
            try:
                return self._send(200, _st.get_day(date, retry=qs.get('retry') == '1'))
            except Exception as e:
                return self._send(200, {'ok': False, 'err': str(e)})
        if p == '/api/reports':
            try:
                import autoreport as _ar
                return self._send(200, _ar.api_overview())
            except Exception as e:
                return self._send(200, {'ok': False, 'err': str(e)})
        if p == '/api/report':
            q = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
            date = qs.get('date', '')
            if not re.fullmatch(r'\d{4}-\d{2}-\d{2}', date):
                return self._send(400, {'ok': False, 'err': '日期格式不对'})
            try:
                import autoreport as _ar
                return self._send(200, _ar.api_report(date, qs.get('kind', 'report')))
            except Exception as e:
                return self._send(200, {'ok': False, 'err': str(e)})
        if p == '/api/transcript':
            q = self.path.partition('?')[2]
            qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
            import summ as _s
            try:
                return self._send(200, _s.transcript_json(qs.get('name', '')))
            except Exception as e:
                return self._send(200, {'ok': False, 'err': str(e)})
        if p == '/api/export/list':
            import summ as _s
            segs = [{'name': x['name'], 'size': x['size'], 'ts': x['ts'], 'dur': int(x['dur'])}
                    for x in _s.list_audio()]
            loc_lines = sum(1 for _ in open(LOC, encoding='utf-8')) if os.path.exists(LOC) else 0
            return self._send(200, {'ok': True, 'app': 'lifelog', 'segs': segs, 'loc_lines': loc_lines})
        if p == '/api/export/loc':
            if os.path.isfile(LOC):
                return self._send(200, open(LOC, 'rb').read(), 'text/plain; charset=utf-8')
            return self._send(200, '', 'text/plain; charset=utf-8')
        if p == '/phone.apk':
            return self._send_file(APK, 'application/vnd.android.package-archive', 'LifelogPhone.apk')
        if p == '/api/phone/inbox':
            with lock:
                names = [it['name'] for it in queue_clean_locked()]
            return self._send(200, {'ok': True, 'names': names})
        if p == '/api/phone/version':
            return self._send(200, self._apk_version())
        if p == '/app':
            self.send_response(302)
            self.send_header('Location', '/phone.apk')
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
        return self._send(404, {'ok': False})

    def do_POST(self):
        if PREVIEW:
            return self._preview_only()
        p, _, q = self.path.partition('?')
        n = int(self.headers.get('Content-Length', '0'))
        raw = self.rfile.read(n) if n else b''
        qs = dict(x.split('=', 1) for x in q.split('&') if '=' in x)
        if p == '/api/phone/cmd':
            cmd = qs.get('cmd', '')
            if cmd not in ('start', 'stop', 'sync'):
                return self._send(400, {'ok': False, 'err': 'bad cmd'})
            with lock:
                c = {'id': state['nextId'], 'cmd': cmd, 't': int(time.time() * 1000)}
                state['nextId'] += 1
                state['cmds'].append(c)
                state['cmds'] = state['cmds'][-20:]
                save_cmds()
            print('  phone cmd', c, flush=True)
            return self._send(200, {'ok': True, 'id': c['id']})
        if p == '/api/phone/send':
            name = qs.get('name', '')
            if not REC_RE.match(name):
                return self._send(400, {'ok': False, 'err': 'bad name'})
            if not os.path.isfile(os.path.join(AUDIO, name)):
                return self._send(404, {'ok': False, 'err': '这段录音在电脑上已经不存在'})
            with lock:
                q = queue_clean_locked()
                if not any(it['name'] == name for it in q):
                    q.append({'name': name, 't': int(time.time() * 1000)})
                    state['queue'] = q
                    save_queue()
                online = bool(peer_urls())
            threading.Thread(target=deliver_to_phone, args=(name,), daemon=True).start()
            print('  phone send queued', name, flush=True)
            return self._send(200, {'ok': True, 'queued': True, 'phone': online})
        if p == '/api/phone/inbox/ack':
            name = qs.get('name', '')
            if not REC_RE.match(name) and raw:
                try:
                    o = json.loads(raw.decode('utf-8'))
                    name = str(o.get('name', ''))
                except Exception:
                    pass
            if not REC_RE.match(name):
                return self._send(400, {'ok': False, 'err': 'bad name'})
            with lock:
                old = state.get('queue') or []
                state['queue'] = [it for it in old if (it.get('name') if isinstance(it, dict) else it) != name]
                if len(state['queue']) != len(old):
                    save_queue()
                p2 = state.get('peer')
                if p2 is not None:
                    arr = p2.get('audio') or []
                    if name not in arr: arr.append(name)
                    p2['audio'] = arr
                    save_peer()
            print('  phone inbox ack', name, flush=True)
            return self._send(200, {'ok': True})
        if p == '/api/reveal':
            name = qs.get('name', '')
            if not REC_RE.match(name):
                return self._send(400, {'ok': False, 'err': 'bad name'})
            path = os.path.join(AUDIO, name)
            if not os.path.isfile(path):
                return self._send(404, {'ok': False, 'err': '这段录音在电脑上已经不存在'})
            try:
                if sys.platform == 'darwin':
                    subprocess.Popen(['open', '-R', path])
                else:
                    subprocess.Popen(['xdg-open', os.path.dirname(path)])
            except Exception as e:
                return self._send(200, {'ok': False, 'err': str(e)})
            return self._send(200, {'ok': True})
        if p == '/api/phone/announce':
            ip, port = qs.get('ip', ''), qs.get('port', '8787')
            audio = []
            try:
                o = json.loads(raw.decode('utf-8')) if raw else {}
                ip = str(o.get('ip', ip) or ip); port = str(o.get('port', port) or port)
                audio = [str(x) for x in (o.get('audio') or []) if re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', str(x))][:2000]
            except Exception:
                pass
            if not re.fullmatch(r'\d{1,3}(\.\d{1,3}){3}', ip):
                return self._send(400, {'ok': False, 'err': 'bad ip'})
            try: port = int(port)
            except Exception: port = 8787
            peer = {'ip': ip, 'port': port, 'url': 'http://%s:%d' % (ip, port), 't': time.time(), 'audio': audio}
            with lock:
                state['peer'] = peer
                save_peer()
            print('  phone receiver announced', peer['url'], flush=True)
            return self._send(200, {'ok': True, 'url': peer['url']})
        if p == '/api/summarize/start':
            # 后台开始总结（长录音可能几十分钟），立即返回；进度看 /api/summarize/progress
            import summ as _s
            try:
                o = json.loads(raw.decode('utf-8')) if raw else {}
                frm, to = int(o.get('from') or 0), int(o.get('to') or 0)
            except Exception:
                return self._send(400, {'ok': False, 'err': 'bad json'})
            print('  summarize start', frm, to, flush=True)
            return self._send(200, _s.start_summarize(frm, to))
        if p == '/api/summarize':
            import summ as _s
            try:
                o = json.loads(raw.decode('utf-8')) if raw else {}
                frm, to = int(o.get('from') or 0), int(o.get('to') or 0)
            except Exception:
                return self._send(400, {'ok': False, 'err': 'bad json'})
            print('  summarize request', frm, to, flush=True)
            res = _s.summarize(frm, to)
            print('  summarize done ok=%s' % res.get('ok'), flush=True)
            return self._send(200, res)
        if p == '/api/voiceprint/enroll':
            # 把某句话/某个说话片段设为“我”的声纹
            import studio as _st
            try:
                o = json.loads(raw.decode('utf-8')) if raw else {}
                name = o.get('name', '')
                s, e = float(o.get('s') or 0), float(o.get('e') or 0)
            except Exception:
                return self._send(400, {'ok': False, 'err': 'bad json'})
            if not re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name or ''):
                return self._send(400, {'ok': False, 'err': 'bad name'})
            try:
                res = _st.enroll_voiceprint(name, s, e)
            except Exception as ex:
                return self._send(200, {'ok': False, 'err': str(ex)})
            print('  voiceprint updated from', name, round(s, 1), flush=True)
            return self._send(200, {'ok': True, **res})
        if p == '/api/voiceprint/reset':
            import studio as _st
            try:
                if os.path.isfile(_st.VOICE_FILE):
                    os.remove(_st.VOICE_FILE)
            except Exception as ex:
                return self._send(200, {'ok': False, 'err': str(ex)})
            return self._send(200, {'ok': True})
        if p == '/api/watch':
            after = 0
            m = re.search(r'after=(-?\d+)', q)
            if m: after = int(m.group(1))
            try:
                st = json.loads(raw.decode('utf-8'))
            except Exception:
                st = {}
            with lock:
                state['lastSeen'] = time.time()
                st['ackId'] = state['nextId'] - 1
                state['watch'] = st
                save_status()
                cmds = [c for c in state['cmds'] if c['id'] > after] if after >= 0 else []
                mx = state['nextId'] - 1
                peers = peer_urls()
                tsegs = count_today_segs()
            return self._send(200, {'ok': True, 'cmds': cmds, 'max': mx, 'now': int(time.time() * 1000),
                                    'peers': peers, 'todaySegs': tsegs})
        return self._send(404, {'ok': False})

    def do_PUT(self):
        if PREVIEW:
            return self._preview_only()
        p = self.path.split('?')[0]
        if p != '/upload':
            return self._send(404, {'ok': False})
        os.makedirs(AUDIO, exist_ok=True)
        name = self.headers.get('X-Filename', '')
        n = int(self.headers.get('Content-Length', '0'))
        data = self.rfile.read(n) if n else b''
        if not name or n <= 0:
            return self._send(400, {'ok': False, 'err': 'empty'})
        if name == 'loc.jsonl':
            added = 0
            with lock:
                with open(LOC, 'a', encoding='utf-8') as f:
                    for line in data.decode('utf-8', 'ignore').splitlines():
                        line = line.strip()
                        if not line or line in seen_loc: continue
                        try: json.loads(line)
                        except Exception: continue
                        seen_loc.add(line); f.write(line + '\n'); added += 1
                    f.flush(); os.fsync(f.fileno())
            return self._send(200, {'ok': True, 'added': added})
        if re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name):
            path = os.path.join(AUDIO, name)
            with lock:
                if os.path.exists(path) and os.path.getsize(path) == n:
                    return self._send(200, {'ok': True, 'dup': True})
                tmp = path + '.part'
                with open(tmp, 'wb') as f:
                    f.write(data); f.flush(); os.fsync(f.fileno())
                os.replace(tmp, path)
            print('  saved audio', name, n, 'bytes', flush=True)
            return self._send(200, {'ok': True, 'saved': name})
        return self._send(400, {'ok': False, 'err': 'bad name'})

class S(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def handle_error(self, request, client_address):
        # 浏览器切走页面、暂停或跳播时可能主动关闭保活连接。
        if isinstance(sys.exc_info()[1], (ConnectionResetError, BrokenPipeError)):
            return
        super().handle_error(request, client_address)

if __name__ == '__main__':
    if not PREVIEW:
        os.makedirs(AUDIO, exist_ok=True)
    print('lifelog server on %s:%d dir=%s' % (HOST, PORT, DATA), flush=True)
    if not PREVIEW:
        try:
            import autoreport as _ar
            threading.Thread(target=_ar.loop_forever, name='lifelog-autoreport', daemon=True).start()
        except Exception as e:
            print('autoreport worker start fail:', e, flush=True)
    S((HOST, PORT), H).serve_forever()
