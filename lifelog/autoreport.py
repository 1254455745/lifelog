#!/usr/bin/env python3
"""每日活动日报的自动整理（不调用任何外部 API）。

做三件事：
1. 录音自动整理：只要当天/昨天有新录音，就逐段补转写、波形、VAD、声纹缓存（与工作台同一套缓存）。
2. 证据包自动生成：录音全部传完并安静 2.5 分钟后，跑声音标签并生成 reports/<date>.digest.md。
3. 给 WorkBuddy 日报任务提供「待写清单」：reports/<date>.md 不存在或比证据包旧，就说明需要写/更新日报。

状态写入 reports/.auto_state.json；网页/手机的「活动日报」页读取 /api/reports 和 /api/report。
命令行：
  venv/bin/python autoreport.py --status     # 查看状态
  venv/bin/python autoreport.py --pending    # JSON：需要 WorkBuddy 写日报的日期
  venv/bin/python autoreport.py run <date>   # 同步补齐某天并生成证据包（自动化任务用）
"""
import fcntl
import hashlib
import json
import os
import re
import sys
import time

ROOT = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, ROOT)

import daydigest  # noqa: E402
import studio  # noqa: E402
import summ  # noqa: E402

DATA = summ.DATA
REPORTS = os.path.join(DATA, 'reports')
STATE = os.path.join(REPORTS, '.auto_state.json')
LOCK = os.path.join(REPORTS, '.auto.lock')
QUIET = 150.0          # 最后一段录音落盘后安静这么久，才认为一次同步结束、可以生成证据包
DATE_FMT = '%Y-%m-%d'
AUTO_VER = 1


# ---------------------------------------------------------------- 基础工具
def _date_of(ts_ms):
    return time.strftime(DATE_FMT, time.localtime(ts_ms / 1000.0))


def _shift_day(date, n):
    t = time.strptime(date, DATE_FMT)
    return time.strftime(DATE_FMT, time.localtime(time.mktime((t.tm_year, t.tm_mon, t.tm_mday, 12, 0, 0, 0, 0, -1)) + n * 86400))


def _day_range(date):
    return daydigest._day_range(date)


def _clips_of(date, allc=None):
    t0, t1 = _day_range(date)
    if allc is None:
        allc = summ.list_audio()
    cs = [c for c in allc if t0 <= c['ts'] < t1]
    cs.sort(key=lambda s: s['ts'])
    return cs


def _sig(clips):
    raw = '|'.join('%s:%d' % (c['name'], int(c['size'])) for c in clips)
    return '%d:%s' % (len(clips), hashlib.sha1(raw.encode('utf-8')).hexdigest()[:16])


def _newest(clips):
    try:
        return max(os.path.getmtime(c['path']) for c in clips)
    except Exception:
        return 0.0


def _report_path(date):
    return os.path.join(REPORTS, '%s.md' % date)


def _digest_path(date):
    return os.path.join(REPORTS, '%s.digest.md' % date)


def _fmt_hm(ts_ms):
    return time.strftime('%H:%M', time.localtime(ts_ms / 1000.0))


def _empty_state():
    return {'v': AUTO_VER, 'updated': 0,
            'worker': {'date': '', 'phase': 'idle', 'done': 0, 'total': 0, 'msg': '', 'at': 0},
            'dates': {}}


class _Lock:
    """跨进程文件锁：服务线程和命令行（自动化任务）不会同时跑整理。"""

    def __init__(self, wait=0.0):
        self.f = None
        self.wait = wait

    def __enter__(self):
        os.makedirs(REPORTS, exist_ok=True)
        self.f = open(LOCK, 'a+')
        t0 = time.time()
        while True:
            try:
                fcntl.flock(self.f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                return True
            except (BlockingIOError, OSError):
                if time.time() - t0 >= self.wait:
                    self.f.close()
                    self.f = None
                    return False
                time.sleep(0.4)

    def __exit__(self, *exc):
        if self.f is not None:
            try:
                fcntl.flock(self.f.fileno(), fcntl.LOCK_UN)
            except OSError:
                pass
            self.f.close()
            self.f = None
        return False


def _load_state():
    try:
        st = json.load(open(STATE, encoding='utf-8'))
        if not isinstance(st, dict) or not isinstance(st.get('dates'), dict):
            raise ValueError('bad state')
        st.setdefault('worker', _empty_state()['worker'])
        return st
    except Exception:
        return _empty_state()


def _save_state(st):
    os.makedirs(REPORTS, exist_ok=True)
    st['updated'] = int(time.time() * 1000)
    tmp = STATE + '.tmp'
    with open(tmp, 'w', encoding='utf-8') as f:
        json.dump(st, f, ensure_ascii=False, separators=(',', ':'))
    os.replace(tmp, STATE)


def _set_worker(st, **kw):
    w = _empty_state()['worker']
    w.update({k: kw.get(k, w[k]) for k in w})
    w['at'] = time.time()
    st['worker'] = w


# ---------------------------------------------------------------- 单段录音准备
def _clip_needs(seg):
    """与 studio._day_needs_prep 同一口径：转写、声纹、波形、VAD 任一缺失就需要整理。"""
    if seg.get('dur', 0) < 1:
        return False
    pieces = studio.read_transcript(seg)
    if pieces is None:
        return True
    if pieces and studio._emb_cache_read(seg, pieces) is None:
        return True
    wpath = os.path.join(summ.WAVE_DIR, seg['name'] + '.json')
    try:
        w = json.load(open(wpath, encoding='utf-8'))
        if w.get('v') != summ.WAVE_VER or w.get('size') != seg['size'] or not w.get('peaks'):
            return True
    except Exception:
        return True
    if studio._read_vad(seg) is None:
        return True
    return False


def _prepare_clip(seg):
    """补齐一段录音的全部缓存（幂等，已有缓存的步骤会自动跳过）。"""
    pieces = studio.read_transcript(seg)
    if pieces is None:
        pieces = summ.transcribe_file(seg)
    summ.waveform(seg['name'])
    summ.speech_segments(seg['name'])
    if pieces:
        studio.clip_utts(seg, pieces)


# ---------------------------------------------------------------- 主流程
def _update_done(st, date, clips, phase=None):
    done = 0
    for c in clips:
        if not _clip_needs(c):
            done += 1
    _set_worker(st, date=date, phase=phase or st.get('worker', {}).get('phase', 'transcribing'),
                done=done, total=len(clips), msg=st.get('worker', {}).get('msg', ''))
    _save_state(st)
    return done


def step():
    """后台线程调用一次：只推进一小步（一段录音或一次证据包生成），避免长时间占用锁。"""
    with _Lock() as ok:
        if not ok:
            return 'busy'
        st = _load_state()
        today = time.strftime(DATE_FMT)
        cand = [today, _shift_day(today, -1)]
        allc = summ.list_audio()
        by = {}
        for d in cand:
            cs = _clips_of(d, allc)
            if cs:
                by[d] = cs
        if not by:
            if (st.get('worker') or {}).get('phase') != 'idle':
                _set_worker(st, phase='idle', date='', msg='')
                _save_state(st)
            return 'idle'

        # 1) 有没整理好的录音 → 只处理一段（新录音边传边转写，不等到全部传完）
        need = [(d, c) for d in cand if d in by for c in by[d] if _clip_needs(c)]
        if need:
            sp = studio.prep_status()
            if sp.get('running'):
                # 页面（工作台）正在整理，让它先做，避免重复占用 CPU；把它的进度同步给日报页
                st = _load_state()
                sd = sp.get('date') or today
                _set_worker(st, date=sd, phase='analyzing' if sp.get('phase') == 'analyzing' else 'transcribing',
                            done=int(sp.get('done') or 0), total=int(sp.get('total') or 0),
                            msg='工作台正在本地整理录音')
                _save_state(st)
                return 'ui_prep'
            d, c = need[0]
            cs = by[d]
            phase = 'transcribing' if studio.read_transcript(c) is None else 'analyzing'
            msg = ('正在本地转写 ' if phase == 'transcribing' else '正在整理波形与说话人 ') + '%s–%s' % (
                _fmt_hm(c['ts']), _fmt_hm(c['ts'] + (c.get('dur') or 0) * 1000))
            st = _load_state()
            done = sum(1 for x in cs if not _clip_needs(x))
            _set_worker(st, date=d, phase=phase, done=done, total=len(cs), msg=msg)
            _save_state(st)
            try:
                _prepare_clip(c)
            except Exception as e:
                print('[autoreport] prepare fail %s: %r' % (c.get('name'), e), flush=True)
                raise
            st = _load_state()
            done2 = sum(1 for x in cs if not _clip_needs(x))
            _set_worker(st, date=d, phase=phase, done=done2, total=len(cs), msg=msg)
            _save_state(st)
            return 'prepared'

        # 2) 录音都整理好了 → 看是否需要（重新）生成证据包
        now = time.time()
        waiting = None
        for d in cand:
            if d not in by:
                continue
            cs = by[d]
            sig = _sig(cs)
            ent = st['dates'].get(d) or {}
            if ent.get('digestAt') and ent.get('sig') == sig:
                continue
            dpath = _digest_path(d)
            if not ent.get('digestAt') and os.path.isfile(dpath) and os.path.getmtime(dpath) >= _newest(cs):
                # 之前手工生成的证据包，录入状态，避免重复跑
                dm = _digest_meta(dpath, cs)
                st['dates'][d] = {'sig': sig, 'digestAt': int(os.path.getmtime(dpath) * 1000),
                                  'clips': dm.get('clips', len(cs)), 'lines': dm.get('lines'),
                                  'chars': dm.get('chars'), 'dur': dm.get('dur')}
                _save_state(st)
                continue
            if now - _newest(cs) < QUIET:
                waiting = d
                continue
            st = _load_state()
            _set_worker(st, date=d, phase='tagging', done=len(cs), total=len(cs), msg='识别声音线索并整理证据包')
            _save_state(st)
            res = daydigest.build_digest(d)
            st = _load_state()
            st['dates'][d] = {'sig': sig, 'digestAt': int(time.time() * 1000),
                              'clips': res.get('clips', len(cs)), 'lines': res.get('lines'),
                              'chars': res.get('chars'), 'dur': res.get('dur')}
            _set_worker(st, phase='idle', date='', msg='')
            _save_state(st)
            return 'digested'
        if waiting:
            cs = by[waiting]
            if (st.get('worker') or {}).get('phase') != 'waiting' or st['worker'].get('date') != waiting:
                st = _load_state()
                _set_worker(st, date=waiting, phase='waiting', done=len(cs), total=len(cs),
                            msg='录音还在同步，传完会自动整理')
                _save_state(st)
            return 'waiting'
        if (st.get('worker') or {}).get('phase') != 'idle':
            st = _load_state()
            _set_worker(st, phase='idle', date='', msg='')
            _save_state(st)
        return 'idle'


def loop_forever():
    print('[autoreport] worker started', flush=True)
    while True:
        try:
            act = step()
        except Exception as e:
            print('[autoreport] step error: %r' % (e,), flush=True)
            act = 'error'
        time.sleep(1.2 if act in ('prepared', 'digested') else 8)


def run(date, force=False):
    """同步补齐某天的全部缓存并生成证据包（自动化任务用）。返回结果字典。"""
    if not time.strptime(date, DATE_FMT):
        return {'ok': False, 'err': '日期格式不对'}
    with _Lock(wait=45) as ok:
        if not ok:
            return {'ok': False, 'busy': True, 'err': '后台正在整理录音，请稍后再试'}
        cs = _clips_of(date)
        if not cs:
            return {'ok': False, 'err': '这一天没有录音', 'clips': 0}
        st = _load_state()
        for i, c in enumerate(cs):
            if not force and not _clip_needs(c):
                continue
            _set_worker(st, date=date, phase='transcribing' if studio.read_transcript(c) is None else 'analyzing',
                        done=i, total=len(cs), msg='%s–%s' % (_fmt_hm(c['ts']), _fmt_hm(c['ts'] + (c.get('dur') or 0) * 1000)))
            _save_state(st)
            try:
                _prepare_clip(c)
            except Exception as e:
                print('[autoreport] prepare fail %s: %r' % (c.get('name'), e), flush=True)
            st = _load_state()
            _set_worker(st, done=i + 1, total=len(cs))
            _save_state(st)
        _set_worker(st, date=date, phase='tagging', done=len(cs), total=len(cs), msg='识别声音线索并整理证据包')
        _save_state(st)
        res = daydigest.build_digest(date, force=force)
        st = _load_state()
        st['dates'][date] = {'sig': _sig(cs), 'digestAt': int(time.time() * 1000),
                             'clips': res.get('clips', len(cs)), 'lines': res.get('lines'),
                             'chars': res.get('chars'), 'dur': res.get('dur')}
        _set_worker(st, phase='idle', date='', msg='')
        _save_state(st)
        return res


# ---------------------------------------------------------------- 给页面 / 自动化任务读
def pending_dates():
    """证据包已生成、但日报还没有比它更新（或人员写）的日期列表，新的在前。"""
    out = []
    try:
        names = os.listdir(REPORTS)
    except OSError:
        return out
    for n in names:
        if not n.endswith('.digest.md'):
            continue
        d = n[:-len('.digest.md')]
        try:
            time.strptime(d, DATE_FMT)
        except ValueError:
            continue
        dp = os.path.join(REPORTS, n)
        rp = _report_path(d)
        if not os.path.isfile(rp) or os.path.getmtime(rp) < os.path.getmtime(dp):
            out.append(d)
    out.sort(reverse=True)
    return out


def _digest_meta(path, clips=None):
    """从证据包开头那行摘要里取回统计（旧证据包没有状态记录时用）。"""
    out = {'clips': len(clips) if clips else None,
           'dur': round(sum(float(c.get('dur') or 0) for c in clips)) if clips else None,
           'lines': None, 'chars': None}
    try:
        head = open(path, encoding='utf-8').read(800)
        m = re.search(r'录音\s*(\d+)\s*段', head)
        if m:
            out['clips'] = int(m.group(1))
        m = re.search(r'识别出文字\s*(\d+)\s*句\s*/\s*(\d+)\s*字', head)
        if m:
            out['lines'], out['chars'] = int(m.group(1)), int(m.group(2))
    except Exception:
        pass
    return out


def _meta(date, st):
    e = (st.get('dates') or {}).get(date) or {}
    out = {'clips': e.get('clips'), 'lines': e.get('lines'), 'chars': e.get('chars'), 'dur': e.get('dur')}
    if out['clips'] is None and os.path.isfile(_digest_path(date)):
        try:
            dm = _digest_meta(_digest_path(date), _clips_of(date))
            for k in out:
                if out[k] is None:
                    out[k] = dm.get(k)
        except Exception:
            pass
    return out


def api_overview():
    st = _load_state()
    dates = set()
    try:
        for n in os.listdir(REPORTS):
            if n.endswith('.digest.md'):
                d = n[:-len('.digest.md')]
            elif n.endswith('.md'):
                d = n[:-3]
            else:
                continue
            try:
                time.strptime(d, DATE_FMT)
            except ValueError:
                continue
            if len(d) == 10 and d[0:2] == '20':
                dates.add(d)
    except OSError:
        pass
    items = []
    for d in sorted(dates, reverse=True):
        rp, dp = _report_path(d), _digest_path(d)
        hr, hd = os.path.isfile(rp), os.path.isfile(dp)
        rm = os.path.getmtime(rp) * 1000 if hr else 0
        dm = os.path.getmtime(dp) * 1000 if hd else 0
        it = {'date': d, 'hasReport': hr, 'hasDigest': hd, 'reportAt': int(rm), 'digestAt': int(dm),
              'pending': bool(hd and (not hr or rm < dm))}
        it.update(_meta(d, st))
        items.append(it)
    w = dict(st.get('worker') or {})
    if w.get('phase') not in (None, '', 'idle') and time.time() - float(w.get('at') or 0) > 180:
        w = _empty_state()['worker']
    return {'ok': True, 'items': items, 'worker': w, 'pending': pending_dates(), 'now': int(time.time() * 1000)}


def api_report(date, kind='report'):
    kind = 'digest' if kind == 'digest' else 'report'
    p = _digest_path(date) if kind == 'digest' else _report_path(date)
    st = _load_state()
    rp, dp = _report_path(date), _digest_path(date)
    out = {'ok': True, 'date': date, 'kind': kind, 'exists': os.path.isfile(p),
           'hasReport': os.path.isfile(rp), 'hasDigest': os.path.isfile(dp),
           'mtime': int(os.path.getmtime(p) * 1000) if os.path.isfile(p) else 0,
           'reportAt': int(os.path.getmtime(rp) * 1000) if os.path.isfile(rp) else 0,
           'digestAt': int(os.path.getmtime(dp) * 1000) if os.path.isfile(dp) else 0,
           'text': ''}
    if kind == 'report' and not out['exists'] and out['hasDigest']:
        # 日报还没写：先把证据包给页面看，不让用户对着空白等
        out['fallback'] = True
        if os.path.isfile(dp):
            out['text'] = open(dp, encoding='utf-8').read()
    elif out['exists']:
        out['text'] = open(p, encoding='utf-8').read()
    out.update(_meta(date, st))
    w = dict(st.get('worker') or {})
    if time.time() - float(w.get('at') or 0) > 180:
        w = _empty_state()['worker']
    out['worker'] = w if w.get('date') == date and w.get('phase') not in (None, '', 'idle') else None
    return out


def main():
    args = sys.argv[1:]
    if '--status' in args:
        st = _load_state()
        print(json.dumps({'state': st, 'pending': pending_dates()}, ensure_ascii=False, indent=2))
        return
    if '--pending' in args:
        print(json.dumps(pending_dates(), ensure_ascii=False))
        return
    if args and args[0] == 'run':
        if len(args) < 2:
            print('用法: autoreport.py run <YYYY-MM-DD> [--force]', file=sys.stderr)
            sys.exit(2)
        res = run(args[1], force='--force' in args)
        print(json.dumps(res, ensure_ascii=False))
        sys.exit(0 if res.get('ok') else 1)
    if '--step' in args:
        print(step())
        return
    print(__doc__)


if __name__ == '__main__':
    main()
