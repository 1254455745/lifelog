#!/usr/bin/env python3
"""录音工作台：把某一天的全部录音拼成一条连续时间轴，并做「我 / 他人」声纹标注。

核心思路
- 时间轴合并声音活动和文字区间；无文字的声音仍可回听，每句话都带当天真实钟点时间。
- 用 CAM++ 声纹模型给每个说话片段提取 192 维声纹，全天统一聚类；声纹库里保存「我的声纹」，
  相似度足够高就标成「我」，其余按聚类结果标成「他人 A / B」。
- 第一次没有「我的声纹」时，如果当天最大的一簇占了绝大多数说话片段（≥60%），就把它自动认作「我」
  并保存（手表戴在本人手上，绝大多数情况下最大声源就是佩戴者）；如果标错了，可在网页上点任意一句
  「这是我说的」来改写声纹。
"""
import hashlib
import json
import os
import threading
import time

import numpy as np

import summ

DATA = summ.DATA
EMB_DIR = os.path.join(DATA, 'speaker_emb')
VOICE_FILE = os.path.join(DATA, 'voiceprint.json')

CLUSTER_T = 0.55          # 聚类阈值（余弦相似度）
ANCHOR_MIN_DUR = 1.5      # 参与聚类的最短语音时长（秒），太短的片段声纹不可靠
ME_MIN_SIM = 0.45         # 与我的声纹相似度达到该值才算「我」
SHORT_ME_SIM = 0.42       # 短片段归到「我」的阈值
SHORT_OTHER_SIM = 0.50    # 短片段归到其他人簇的阈值
AUTO_ME_SHARE = 0.60      # 首个声纹自动认定：最大簇占全部有声音片段的比例

_extractor = None
_ext_lock = threading.Lock()
_prep_lock = threading.Lock()
_prep = {'date': '', 'running': False, 'phase': '', 'done': 0, 'total': 0, 'err': ''}


# ---------------------------------------------------------------- 声纹模型
def _get_extractor():
    global _extractor
    if _extractor is not None:
        return _extractor
    with _ext_lock:
        if _extractor is None:
            import sherpa_onnx
            path = os.path.join(summ.MODELS, 'diar', '3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx')
            if not os.path.isfile(path):
                raise RuntimeError('声纹模型缺失：%s' % path)
            cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=path, num_threads=4)
            _extractor = sherpa_onnx.SpeakerEmbeddingExtractor(cfg)
    return _extractor


def _embed(pcm):
    ext = _get_extractor()
    stream = ext.create_stream()
    stream.accept_waveform(16000, np.ascontiguousarray(pcm, dtype=np.float32))
    stream.input_finished()
    v = np.asarray(ext.compute(stream), dtype=np.float32)
    n = float(np.linalg.norm(v))
    return v / n if n > 0 else v


# ---------------------------------------------------------------- 日期工具
def _day_range(date):
    import datetime
    d = datetime.datetime.strptime(date, '%Y-%m-%d')
    start = time.mktime((d.year, d.month, d.day, 0, 0, 0, 0, 0, -1))
    end = time.mktime((d.year, d.month, d.day + 1, 0, 0, 0, 0, 0, -1))
    return int(start * 1000), int(end * 1000)


def _ymd_of(ts_ms):
    return time.strftime('%Y-%m-%d', time.localtime(ts_ms / 1000.0))


def day_clips(date):
    t0, t1 = _day_range(date)
    out = []
    for seg in summ.list_audio(date):
        if t0 <= seg['ts'] < t1:
            out.append(seg)
    out.sort(key=lambda s: s['ts'])
    return out


# ---------------------------------------------------------------- 转写缓存（只读，不触发识别）
def read_transcript(seg):
    """读取单个录音已缓存的转写（校验版本/大小/模型），没有就返回 None。"""
    cache = os.path.join(summ.TRANS_DIR, seg['name'] + '.json')
    if not os.path.isfile(cache):
        return None
    try:
        o = json.load(open(cache, encoding='utf-8'))
        if o.get('v') == summ.TRANS_VER and o.get('size') == seg['size'] \
                and o.get('model') == summ._target_model_key() and isinstance(o.get('segments'), list):
            return summ._clean_segments(o['segments'])
    except Exception:
        pass
    return None


# ---------------------------------------------------------------- 片段分组与声纹缓存
def _group_pieces(pieces):
    """把相邻的句子合并成说话片段：间隔 < 1.2 秒、总长 ≤ 14 秒。返回 [[句子下标...], ...]。"""
    groups = []
    cur = []
    for i, p in enumerate(pieces or []):
        if cur and ((p['s'] - pieces[cur[-1]]['e'] > 1.2) or (p['e'] - pieces[cur[0]]['s'] > 14.0)):
            groups.append(cur)
            cur = []
        cur.append(i)
    if cur:
        groups.append(cur)
    return groups


def _pieces_key(pieces):
    raw = json.dumps([[round(float(p['s']), 2), round(float(p['e']), 2), p.get('text', '')] for p in (pieces or [])],
                     ensure_ascii=False, separators=(',', ':'))
    return hashlib.md5(raw.encode('utf-8')).hexdigest()[:16]


def _emb_cache_path(name):
    return os.path.join(EMB_DIR, name + '.json')


def _emb_cache_read(seg, pieces):
    p = _emb_cache_path(seg['name'])
    if not os.path.isfile(p):
        return None
    try:
        o = json.load(open(p, encoding='utf-8'))
        if o.get('size') == seg['size'] and o.get('key') == _pieces_key(pieces) and isinstance(o.get('utts'), list):
            return o['utts']
    except Exception:
        pass
    return None


def clip_utts(seg, pieces):
    """返回该录音的说话片段（含声纹）：[{s,e,i0,i1,emb}]；有缓存直接用。"""
    cached = _emb_cache_read(seg, pieces)
    if cached is not None:
        return cached
    groups = _group_pieces(pieces)
    if not groups:
        return []
    pcm = summ._decode_pcm(seg['path'])
    if pcm is None or pcm.size < 1600:
        return []
    sr = 16000
    dur = pcm.size / float(sr)
    # 每一小段语音单独做电平归一化后再提声纹（手表录音音量很小）
    out = []
    for g in groups:
        a = max(0.0, float(pieces[g[0]]['s']) - 0.12)
        b = min(dur, float(pieces[g[-1]]['e']) + 0.16)
        if b - a < 0.45:
            # 太短的片段也保留（靠后面按相邻片段判断），但声纹不可靠时跳过
            if b - a < 0.2:
                continue
        part = summ._normalize_pcm(pcm[int(a * sr):int(b * sr)])
        if part.size < int(0.2 * sr):
            continue
        v = _embed(part)
        out.append({'s': round(a, 2), 'e': round(b, 2), 'i0': g[0], 'i1': g[-1],
                    'emb': [round(float(x), 4) for x in v]})
    try:
        os.makedirs(EMB_DIR, exist_ok=True)
        tmp = _emb_cache_path(seg['name']) + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump({'size': seg['size'], 'key': _pieces_key(pieces), 'utts': out}, f, separators=(',', ':'))
        os.replace(tmp, _emb_cache_path(seg['name']))
    except Exception:
        pass
    return out


# ---------------------------------------------------------------- 声纹库
def load_voiceprint():
    try:
        o = json.load(open(VOICE_FILE, encoding='utf-8'))
        v = np.asarray(o.get('vec') or [], dtype=np.float32)
        n = float(np.linalg.norm(v))
        if v.size == 192 and n > 0:
            o['vec'] = (v / n).tolist()
            return o
    except Exception:
        pass
    return None


def save_voiceprint(vec, info=None):
    v = np.asarray(vec, dtype=np.float32)
    n = float(np.linalg.norm(v))
    if n <= 0:
        raise ValueError('bad voiceprint')
    o = {'vec': [round(float(x), 5) for x in (v / n)], 'updated': int(time.time() * 1000)}
    if info:
        o.update(info)
    tmp = VOICE_FILE + '.tmp'
    with open(tmp, 'w', encoding='utf-8') as f:
        json.dump(o, f, ensure_ascii=False, separators=(',', ':'))
    os.replace(tmp, VOICE_FILE)
    return o


def enroll_voiceprint(name, s, e):
    """把指定录音里 [s,e] 处的说话片段声纹设为「我」。"""
    seg = None
    for x in summ.list_audio():
        if x['name'] == name:
            seg = x
            break
    if not seg:
        raise FileNotFoundError('找不到这段录音')
    pieces = read_transcript(seg)
    if pieces is None:
        pieces = summ.transcribe_file(seg)
    utts = clip_utts(seg, pieces)
    if not utts:
        raise RuntimeError('这段录音里没有可用于声纹的语音')
    # 找与 [s,e] 重叠最多的说话片段
    best, best_ov = None, 0.0
    for u in utts:
        ov = min(float(e), u['e']) - max(float(s), u['s'])
        if ov > best_ov:
            best_ov, best = ov, u
    if best is None or best_ov <= 0:
        # 指针在片段外时取最近者
        best = min(utts, key=lambda u: abs((u['s'] + u['e']) / 2 - (float(s) + float(e)) / 2))
    vec = np.asarray(best['emb'], dtype=np.float32)
    # 如果有旧的「我」的声纹，做一点加权平均，让声纹更稳（但以新标句为主）
    old = load_voiceprint()
    n_samples = 1
    if old and not old.get('auto'):
        ov = np.asarray(old['vec'], dtype=np.float32)
        if float(np.dot(ov, vec / (np.linalg.norm(vec) + 1e-9))) >= 0.4:
            n_samples = int(old.get('samples') or 1) + 1
            w = min(n_samples - 1, 5)
            vec = vec * 3.0 + ov * w
    save_voiceprint(vec, {'auto': False, 'samples': n_samples, 'from': name,
                          't': int(seg['ts'] + float(s) * 1000), 'updated': int(time.time() * 1000)})
    return {'s': best['s'], 'e': best['e']}


# ---------------------------------------------------------------- 聚类与标注
def _cluster(embs, T=CLUSTER_T):
    """对锚点声纹做自底向上的余弦聚类，返回 (groups, centroids)。

    质心保持为「簇内各声纹之和」不做中间归一化（与逐对比较的余弦结果完全一致），
    但用相似度矩阵向量化更新：每次合并只重算被合并簇那一行，O(n^2) 而不是 O(n^3)。
    12-24 这类 500 句的日子也从几分钟缩到毫秒级，避免页面一直卡在「处理中」。
    """
    n = len(embs)
    if n == 0:
        return [], []
    E = np.asarray(embs, dtype=np.float32)
    E = E / (np.linalg.norm(E, axis=1, keepdims=True) + 1e-9)
    cs = E.copy()
    norms = np.linalg.norm(cs, axis=1)
    S = cs @ cs.T
    np.fill_diagonal(S, -2.0)
    active = np.ones(n, dtype=bool)
    groups = [[i] for i in range(n)]
    left = n
    while left > 1:
        flat = int(np.argmax(S))
        bi, bj = divmod(flat, n)
        if float(S[bi, bj]) < T:
            break
        groups[bi].extend(groups[bj])
        groups[bj] = []
        c = cs[bi] + cs[bj]
        cs[bi] = c
        norms[bi] = float(np.linalg.norm(c))
        active[bj] = False
        left -= 1
        dots = cs @ cs[bi]
        row = dots / (norms * norms[bi] + 1e-9)
        row[~active] = -2.0
        row[bi] = -2.0
        S[bi, :] = row
        S[:, bi] = row
        S[bj, :] = -2.0
        S[:, bj] = -2.0
    idx = [i for i in range(n) if active[i]]
    out_groups = [groups[i] for i in idx]
    out_cents = []
    for i in idx:
        c = cs[i]
        nn = float(np.linalg.norm(c))
        out_cents.append(c / nn if nn > 0 else c)
    return out_groups, out_cents


def label_utts(utts, allow_auto=True):
    """给一组说话片段标注 spk：'me' | 'o1' | 'o2' ... | 'unk'。会按需自动建立声纹。"""
    n = len(utts)
    labels = ['unk'] * n
    if n == 0:
        return labels, None
    E = np.asarray([u['emb'] for u in utts], dtype=np.float32)
    norms = np.linalg.norm(E, axis=1, keepdims=True) + 1e-9
    E = E / norms
    durs = np.asarray([float(u['e']) - float(u['s']) for u in utts], dtype=np.float32)
    anchors = [i for i in range(n) if durs[i] >= ANCHOR_MIN_DUR]
    if len(anchors) < 2:
        anchors = list(range(n))
    A = E[anchors]
    groups, cents = _cluster(A)
    # 按大小排序
    order = sorted(range(len(groups)), key=lambda k: -len(groups[k]))
    groups = [groups[k] for k in order]
    cents = [cents[k] for k in order]
    sizes = [len(g) for g in groups]
    k = len(groups)

    vp = load_voiceprint()
    auto_saved = None
    me_ci = None
    if vp is not None:
        me_vec = np.asarray(vp['vec'], dtype=np.float32)
        sims = [float(np.dot(c, me_vec)) for c in cents]
        j = int(np.argmax(sims))
        if sims[j] >= ME_MIN_SIM:
            me_ci = j
    else:
        # 还没有声纹：最大簇占绝对多数时自动认定
        if sizes and sizes[0] >= 4 and sizes[0] >= AUTO_ME_SHARE * len(anchors):
            me_ci = 0
            if allow_auto:
                save_voiceprint(cents[0], {'auto': True, 'samples': 1, 'updated': int(time.time() * 1000)})
                auto_saved = {'samples': 1, 'auto': True}

    # 簇编号：我 / 其他人 A, B...
    ci_label = {}
    other_no = 1
    for ci in range(k):
        if ci == me_ci:
            ci_label[ci] = 'me'
        elif sizes[ci] >= 2:
            ci_label[ci] = 'o%d' % other_no
            other_no += 1
        else:
            ci_label[ci] = 'unk'

    anchor_map = {idx: ai for ai, idx in enumerate(anchors)}
    # 先给锚点定标签
    for ci, g in enumerate(groups):
        for ai in g:
            labels[anchors[ai]] = ci_label[ci]

    # 主要簇质心（用于归并孤立片段/短片段）
    major = []
    for ci in range(k):
        if sizes[ci] >= 2 or ci == me_ci:
            major.append((ci_label[ci], cents[ci]))

    def assign(vec):
        if not major:
            return 'unk'
        sims = [(lab, float(np.dot(vec, c))) for lab, c in major]
        lab, sim = max(sims, key=lambda z: z[1])
        if lab == 'me':
            return 'me' if sim >= SHORT_ME_SIM else 'unk'
        return lab if sim >= SHORT_OTHER_SIM else 'unk'

    for i in range(n):
        if i in anchor_map:
            if labels[i] == 'unk':
                labels[i] = assign(E[i])
        else:
            labels[i] = assign(E[i])
    return labels, auto_saved


def spk_name(code):
    if code == 'me':
        return '我'
    if code and code.startswith('o'):
        try:
            n = int(code[1:])
            letters = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ'
            return '他人 ' + (letters[n - 1] if n - 1 < len(letters) else str(n))
        except Exception:
            pass
    return ''


# ---------------------------------------------------------------- 准备（后台计算缓存）
def _prep_set(**kw):
    with _prep_lock:
        _prep.update(kw)


def prep_status():
    with _prep_lock:
        return dict(_prep)


def _day_needs_prep(date):
    for seg in day_clips(date):
        if seg.get('dur', 0) < 1:
            continue
        pieces = read_transcript(seg)
        if pieces is None:
            return True
        if pieces and _emb_cache_read(seg, pieces) is None:
            return True
        wpath = os.path.join(summ.WAVE_DIR, seg['name'] + '.json')
        try:
            w = json.load(open(wpath, encoding='utf-8'))
            if w.get('v') != summ.WAVE_VER or w.get('size') != seg['size'] or not w.get('peaks'):
                return True
        except Exception:
            return True
        if _read_vad(seg) is None:
            return True
    return False


def _prepare_worker(date):
    try:
        clips = day_clips(date)
        total = len(clips)
        _prep_set(date=date, running=True, phase='transcribing', done=0, total=total, err='')
        for i, seg in enumerate(clips):
            _prep_set(done=i, total=total, phase='transcribing')
            try:
                pieces = read_transcript(seg)
                if pieces is None:
                    summ.transcribe_file(seg)
            except Exception as e:
                print('studio transcribe fail', seg['name'], e, flush=True)
        _prep_set(phase='analyzing', done=0)
        for i, seg in enumerate(clips):
            _prep_set(done=i, total=total, phase='analyzing')
            try:
                pieces = read_transcript(seg)
                summ.waveform(seg['name'])
                summ.speech_segments(seg['name'])
                if pieces:
                    clip_utts(seg, pieces)
            except Exception as e:
                print('studio analyze fail', seg['name'], e, flush=True)
        if _day_needs_prep(date):
            _prep_set(done=total, phase='error', running=False,
                      err='部分录音处理失败，已显示可用内容。请检查本机模型与音频文件后重试。')
        else:
            _prep_set(done=total, phase='done', running=False)
    except Exception as e:
        _prep_set(running=False, phase='error', err=str(e))


def ensure_prepared(date):
    if not _day_needs_prep(date):
        return False
    with _prep_lock:
        if _prep.get('running') and _prep.get('date') == date:
            return True
        if _prep.get('running'):
            return True
        _prep.update({'date': date, 'running': True, 'phase': 'starting', 'done': 0, 'total': len(day_clips(date)), 'err': ''})
    threading.Thread(target=_prepare_worker, args=(date,), daemon=True).start()
    return True


# ---------------------------------------------------------------- 汇总成一天的数据
def _read_wave(seg):
    try:
        w = json.load(open(os.path.join(summ.WAVE_DIR, seg['name'] + '.json'), encoding='utf-8'))
        if w.get('v') == summ.WAVE_VER and w.get('size') == seg['size'] and w.get('peaks'):
            return {'dur': seg.get('dur') or w.get('dur'), 'peaks': w['peaks']}
    except Exception:
        pass
    return None


def _read_vad(seg):
    """读取该录音的人声检测区间（Silero VAD）：识别出文字和没识别出文字的声音都算。"""
    try:
        p = os.path.join(summ.WAVE_DIR, seg['name'] + '.vad.json')
        o = json.load(open(p, encoding='utf-8'))
        if o.get('v') == summ.VAD_VER and o.get('size') == seg['size'] and isinstance(o.get('segs'), list):
            return [(float(x['s']), float(x['e'])) for x in o['segs'] if float(x['e']) > float(x['s'])]
    except Exception:
        pass
    return None


def _read_events(seg):
    try:
        p = os.path.join(summ.EVENT_DIR, seg['name'] + '.json')
        o = json.load(open(p, encoding='utf-8'))
        if o.get('size') == seg['size']:
            return o.get('events') or []
    except Exception:
        pass
    return []


def _match_summary(date, t0, t1):
    try:
        items = summ.load_summaries()
    except Exception:
        return None
    best = None
    for it in items:
        try:
            f, t = int(it.get('from') or 0), int(it.get('to') or 0)
        except Exception:
            continue
        if f <= t0 + 60000 and t >= t1 - 60000:
            best = it
            break
    if best is None:
        # 没有正好覆盖全天的，就找当天中午落在范围内的最近一条
        mid = (t0 + t1) // 2
        for it in items:
            try:
                if int(it.get('from') or 0) <= mid <= int(it.get('to') or 0):
                    best = it
                    break
            except Exception:
                continue
    if not best:
        return None
    return {'from': best.get('from'), 'to': best.get('to'), 'created': best.get('created'),
            'chars': best.get('chars'), 'segs': len(best.get('segs') or []), 'text': best.get('summary') or ''}


def get_day(date, retry=False):
    """返回工作台一整天的数据；若缓存未准备好会启动后台准备并返回 preparing。"""
    t0, t1 = _day_range(date)
    clips = day_clips(date)
    pending = 0
    total_dur = 0.0
    for seg in clips:
        total_dur += float(seg.get('dur') or 0)
        if seg.get('dur', 0) < 1:
            continue
        pieces = read_transcript(seg)
        if pieces is None or _read_wave(seg) is None or _read_vad(seg) is None \
                or (pieces and _emb_cache_read(seg, pieces) is None):
            pending += 1
    base = {'ok': True, 'date': date, 'from': t0, 'to': t1, 'clipsTotal': len(clips), 'totalDur': round(total_dur, 1)}
    if pending > 0:
        if summ.PREVIEW:
            return dict(base, preparing=False, warning='仅显示已有分析结果，未转写的录音可在录音库回听。',
                        **build_day(date, clips, t0, t1))
        st = prep_status()
        if not retry and st.get('date') == date and st.get('phase') == 'error':
            # 加载部分结果，避免页面轮询反复触发失败的模型任务。
            return dict(base, preparing=False, warning=st.get('err') or '部分录音未准备好',
                        **build_day(date, clips, t0, t1))
        ensure_prepared(date)
        st = prep_status()
        return dict(base, preparing=True, prep={'date': st.get('date'), 'phase': st.get('phase'), 'done': st.get('done'), 'total': st.get('total'),
                                                'err': st.get('err', ''), 'pending': pending})
    return dict(base, preparing=False, **build_day(date, clips, t0, t1))


def _split_range(s, e, max_len=12.5, min_len=1.2):
    """把过长的连续声音切成 ≤max_len 的片段（方便一横排展示），避免最后剩一个极短尾块。"""
    out = []
    x = s
    while e - x > max_len + 1e-6:
        cut = min(x + max_len, e - min_len)
        out.append((x, cut))
        x = cut
    if e - x > 0:
        out.append((x, e))
    return out


def _merge_intervals(items, gap=0.35):
    if not items:
        return []
    items = sorted((max(0.0, float(a)), float(b)) for a, b in items if b > a)
    if not items:
        return []
    out = [items[0]]
    for s, e in items[1:]:
        if s - out[-1][1] <= gap:
            out[-1] = (out[-1][0], max(out[-1][1], e))
        else:
            out.append((s, e))
    return out


def build_day(date, clips=None, t0=None, t1=None):
    if clips is None:
        clips = day_clips(date)
    if t0 is None:
        t0, t1 = _day_range(date)
    waves = {}
    events = []
    out_clips = []
    missing = 0
    infos = []
    all_speech = []
    for seg in clips:
        pieces = read_transcript(seg)
        if pieces is None:
            missing += 1
            pieces = []
        dur = float(seg.get('dur') or 0)
        out_clips.append({'name': seg['name'], 'ts': seg['ts'], 'dur': round(dur, 1), 'size': seg['size'],
                          'lines': len(pieces)})
        w = _read_wave(seg)
        if w:
            waves[seg['name']] = w
        vad = _read_vad(seg) or []
        audio = vad if dur >= 1 else []
        utts = (_emb_cache_read(seg, pieces) or []) if pieces else []
        p2u = {}
        for ui, u in enumerate(utts):
            for pi in range(int(u.get('i0', 0)), int(u.get('i1', -1)) + 1):
                if 0 <= pi < len(pieces):
                    p2u[pi] = ui
        sp0 = len(all_speech)
        for u in utts:
            all_speech.append({'s': float(u['s']), 'e': float(u['e']), 'emb': u.get('emb')})
        infos.append({'seg': seg, 'pieces': pieces, 'utts': utts, 'audio': audio,
                      'dur': dur, 'p2u': p2u, 'sp0': sp0})
        for ev in _read_events(seg):
            try:
                events.append({'t': int(seg['ts'] + float(ev['s']) * 1000), 'name': ev['name'], 'p': ev.get('p')})
            except Exception:
                pass

    labels = []
    auto = None
    if all_speech:
        labels, auto = label_utts([{'s': u['s'], 'e': u['e'], 'emb': u['emb']} for u in all_speech],
                                  allow_auto=not summ.PREVIEW)

    utt_out = []
    lines_out = []
    untrans_ranges = 0
    for info in infos:
        seg = info['seg']; pieces = info['pieces']; utts = info['utts']
        sp_lab = labels[info['sp0']: info['sp0'] + len(utts)]
        base = [(float(u['s']), float(u['e'])) for u in utts] + list(info['audio'])
        # 声纹提取不成功的短句也必须能点到，且不能越过录音文件末尾。
        base.extend((float(p['s']), float(p['e'])) for p in pieces)
        base = [(a, min(b, info['dur'])) for a, b in base if a < info['dur']]
        merged = _merge_intervals(base, gap=0.4)
        chunks = []
        for a, b in merged:
            if b - a < 0.35 and not any(p['s'] < b and p['e'] > a for p in pieces):
                continue
            chunks.extend(_split_range(a, b))
        base_idx = len(utt_out)
        for k, (c, d) in enumerate(chunks):
            best, bestov = None, 0.0
            for ui, u in enumerate(utts):
                ov = min(d, float(u['e'])) - max(c, float(u['s']))
                if ov > bestov:
                    bestov, best = ov, ui
            lab = sp_lab[best] if (best is not None and bestov > 0.05) else ''
            utt_out.append({
                'i': base_idx + k, 'name': seg['name'], 's': round(c, 2), 'e': round(d, 2),
                't': int(seg['ts'] + c * 1000), 'dur': round(d - c, 2),
                'spk': lab, 'spkName': spk_name(lab) if lab else '', 'hasText': False,
            })

        rows = []
        has_line = set()
        for pi, p in enumerate(pieces):
            first = None
            ps, pe = float(p['s']), float(p['e'])
            for k, (c, d) in enumerate(chunks):
                if c >= pe:
                    break
                if d > ps:
                    # 长句跨块时从首字起播，后续块也保持有文字的颜色。
                    has_line.add(base_idx + k)
                    if first is None:
                        first = k
            if first is None:
                continue
            ui = info['p2u'].get(pi)
            lab = sp_lab[ui] if (ui is not None and ui < len(sp_lab)) else 'unk'
            rows.append({'sort': ps, 'name': seg['name'], 's': round(ps, 2), 'e': round(pe, 2),
                         't': int(seg['ts'] + ps * 1000), 'text': p['text'],
                         'u': base_idx + first, 'spk': lab, 'spkName': spk_name(lab), 'none': False})

        for gi in has_line:
            if 0 <= gi < len(utt_out):
                utt_out[gi]['hasText'] = True
        untrans_ranges += sum(1 for k in range(len(chunks)) if (base_idx + k) not in has_line)
        rows.sort(key=lambda r: r['sort'])
        for r in rows:
            li = len(lines_out)
            lines_out.append({'i': li, 'name': r['name'], 's': r['s'], 'e': r['e'], 't': r['t'],
                              'text': r['text'], 'u': r['u'], 'spk': r['spk'], 'spkName': r['spkName'],
                              'none': False})

    text_lines = [l for l in lines_out if not l.get('none')]
    speech_dur = sum(max(0.0, float(u['e']) - float(u['s'])) for u in all_speech)
    audio_dur = sum(max(0.0, u['dur']) for u in utt_out)
    chars = sum(len(l['text']) for l in text_lines)
    me_utts = sum(1 for lab in labels if lab == 'me')
    other_utts = sum(1 for lab in labels if lab and lab.startswith('o'))
    other_codes = sorted({lab for lab in labels if lab and lab.startswith('o')})
    vp = load_voiceprint()
    vp_info = {'enrolled': bool(vp), 'auto': bool(vp and vp.get('auto')), 'samples': int((vp or {}).get('samples') or 0)}
    summary = _match_summary(date, t0, t1)
    events.sort(key=lambda z: z['t'])
    return {
        'ok': True, 'date': date, 'from': t0, 'to': t1,
        'clips': out_clips, 'waves': waves,
        'utts': utt_out, 'lines': lines_out,
        'events': events[:120],
        'stats': {'clips': len(clips), 'totalDur': round(sum(float(s.get('dur') or 0) for s in clips), 1),
                  'speechDur': round(speech_dur, 1), 'audioDur': round(audio_dur, 1),
                  'lines': len(text_lines), 'chars': chars,
                  'utts': len(labels), 'ranges': len(utt_out), 'untransRanges': untrans_ranges,
                  'me': me_utts, 'otherUtts': other_utts, 'unkUtts': max(0, len(labels) - me_utts - other_utts),
                  'others': len(other_codes), 'pendingClips': missing},
        'summary': summary,
        'voiceprint': vp_info,
        'autoEnrolled': bool(auto),
    }


def clip_annotate(seg, pieces):
    """给单个录音的句子标注 spk（用于旧版分段播放器）。失败时返回 []。"""
    try:
        utts = _emb_cache_read(seg, pieces) if summ.PREVIEW else clip_utts(seg, pieces)
        if not utts:
            return []
        labels, _ = label_utts(utts, allow_auto=False)
        res = ['unk'] * len(pieces)
        for u, lab in zip(utts, labels):
            for pi in range(int(u.get('i0', 0)), int(u.get('i1', -1)) + 1):
                if 0 <= pi < len(res):
                    res[pi] = lab
        return res
    except Exception:
        return []
