# -*- coding: utf-8 -*-
"""位置 → 中文地址（逆向地理编码）：高德网页接口（无需 key），失败换 BigDataCloud。
server.py（打开位置页时）和 daydigest.py（自动生成证据包时）共用同一份缓存文件与锁；
两个模块同进程里 import 本模块，所以内存缓存和锁是同一份，不会互相覆盖写坏缓存。"""
import json
import math
import os
import threading
import time
import urllib.request

DATA = os.environ.get('LIFELOG_DATA') or os.path.expanduser('~/Documents/行程记录')
GEO = os.path.join(DATA, 'geo_cache.json')

_cache = {}
_lock = threading.Lock()
_loaded = False


def _load():
    global _loaded
    with _lock:
        if _loaded:
            return
        _loaded = True
        if os.path.exists(GEO):
            try:
                _cache.update(json.load(open(GEO, encoding='utf-8')))
            except Exception:
                pass


def key(lat, lon):
    return '%.3f,%.3f' % (lat, lon)


def peek(lat, lon):
    """只看缓存：有就返回条目（可能缺少 addr），没有返回 None。不联网。"""
    _load()
    with _lock:
        return _cache.get(key(lat, lon))


def _save():
    try:
        tmp = GEO + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump(_cache, f, ensure_ascii=False)
        os.replace(tmp, GEO)
    except Exception:
        pass


def wgs2gcj(lat, lng):
    """WGS84 -> GCJ02（高德地图坐标），与前端地图用的换算一致。"""
    if not (73.66 < lng < 135.05 and 3.86 < lat < 53.55):
        return lat, lng
    a, ee = 6378245.0, 0.00669342162296594323
    def tlat(x, y):
        r = -100 + 2*x + 3*y + 0.2*y*y + 0.1*x*y + 0.2*math.sqrt(abs(x))
        r += (20*math.sin(6*x*math.pi) + 20*math.sin(2*x*math.pi)) * 2/3
        r += (20*math.sin(y*math.pi) + 40*math.sin(y/3*math.pi)) * 2/3
        r += (160*math.sin(y/12*math.pi) + 320*math.sin(y*math.pi/30)) * 2/3
        return r
    def tlng(x, y):
        r = 300 + x + 2*y + 0.1*x*x + 0.1*x*y + 0.1*math.sqrt(abs(x))
        r += (20*math.sin(6*x*math.pi) + 20*math.sin(2*x*math.pi)) * 2/3
        r += (20*math.sin(x*math.pi) + 40*math.sin(x/3*math.pi)) * 2/3
        r += (150*math.sin(x/12*math.pi) + 300*math.sin(x/30*math.pi)) * 2/3
        return r
    dlat, dlng = tlat(lng - 105, lat - 35), tlng(lng - 105, lat - 35)
    rad = lat / 180 * math.pi
    m = 1 - ee * math.sin(rad) ** 2
    s = math.sqrt(m)
    dlat = dlat * 180 / ((a * (1 - ee)) / (m * s) * math.pi)
    dlng = dlng * 180 / (a / s * math.cos(rad) * math.pi)
    return lat + dlat, lng + dlng

def _fetch(lat, lon):
    """调用高德网页版逆向地理（无需 key），失败则换 BigDataCloud。返回 (地址, 细节)。"""
    # 1) 高德：地址更符合中文习惯，带附近地标
    try:
        glat, glng = wgs2gcj(lat, lon)
        url = 'https://www.amap.com/service/regeo?longitude=%.6f&latitude=%.6f' % (glng, glat)
        req = urllib.request.Request(url, headers={
            'User-Agent': 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)',
            'Referer': 'https://www.amap.com/'})
        with urllib.request.urlopen(req, timeout=4) as r:
            d = json.loads(r.read().decode('utf-8', 'ignore'))
        data = d.get('data') or {}
        if d.get('status') == '1' and data.get('result') == 'true':
            prov = data.get('province') or ''
            city = data.get('city') or ''
            dist = data.get('district') or ''
            base = prov
            if city and city != prov: base += city
            if dist: base += dist
            pos = (data.get('pos') or '').strip()
            first = pos.split(',')[0].strip() if pos else ''
            if first.startswith('在'): first = first[1:]
            addr = base
            if first: addr += ' · ' + first
            if addr.strip(' ·'):
                return addr, pos
    except Exception:
        pass
    # 2) 备用 BigDataCloud
    try:
        url = ('https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=%.6f&longitude=%.6f&localityLanguage=zh'
               % (lat, lon))
        req = urllib.request.Request(url, headers={'User-Agent': 'LifeLog/1.0'})
        with urllib.request.urlopen(req, timeout=4) as r:
            d = json.loads(r.read().decode('utf-8', 'ignore'))
        tr = str.maketrans('區縣鄉鎮', '区县乡镇')
        prov = (d.get('principalSubdivision') or '').translate(tr)
        city = (d.get('city') or '').translate(tr)
        dist = (d.get('locality') or '').translate(tr)
        base = prov
        if city and city not in base: base += city
        if dist and dist not in base: base += dist
        town = ''
        for a in ((d.get('localityInfo') or {}).get('administrative') or []):
            if a.get('adminLevel') == 8:
                town = (a.get('name') or '').translate(tr); break
        if town and town not in base: base += town
        if base:
            return base, ''
    except Exception:
        pass
    return '', ''

def lookup(lat, lon):
    _load()
    k = key(lat, lon)
    with _lock:
        hit = _cache.get(k)
    if hit is not None:
        return hit.get('addr', ''), hit.get('detail', '')
    addr, detail = _fetch(lat, lon)
    if addr:
        with _lock:
            _cache[k] = {'addr': addr, 'detail': detail, 't': int(time.time())}
            _save()
    return addr, detail
