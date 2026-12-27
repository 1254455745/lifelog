#!/usr/bin/env python3
"""每日活动证据包（daydigest）：把某一天的手表录音整理成写「今日活动日报」用的素材。

用法：
    venv/bin/python daydigest.py 2026-12-24            # 生成证据包（声音标签有缓存，只补缺的）
    venv/bin/python daydigest.py 2026-12-24 --force    # 强制重算声音标签
    venv/bin/python daydigest.py 2026-12-24 --tags-only  # 只跑声音标签并打印统计

产出：
    ~/Documents/行程记录/soundtags/<clip>.json          声音标签缓存（10 秒一窗，中文映射）
    ~/Documents/行程记录/reports/YYYY-MM-DD.digest.md   证据包（Markdown）

证据包内容：录音覆盖与停录、位置轨迹、每一段录音的「可听声/有文字」时长、声音事件、
环境声倾向、以及转写文本全文（带真实钟点）。它只负责摆证据，不做结论；结论由 AI 读完后写。
"""
import csv
import json
import os
import sys
import time

import numpy as np

ROOT = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, ROOT)

import summ  # noqa: E402
import studio  # noqa: E402

DATA = summ.DATA
TAGS_DIR = os.path.join(DATA, 'soundtags')
REPORTS_DIR = os.path.join(DATA, 'reports')
TAG_VER = 2
_SPEECH_RAW = ('Speech', 'Male speech, man speaking', 'Female speech, woman speaking',
               'Child speech, kid speaking', 'Conversation', 'Narration, monologue')
SPEECH_MASK = 0.5   # 一窗里「说话声」置信度过高时，其它标签多半是误判，直接忽略（除非高得离谱）
EV_MIN_MAX = 0.30
WIN = 10.0          # 声音标签窗口（秒）
TAG_MIN = 0.08      # 存入缓存的最低置信度
TAG_TOP = 6         # 每窗最多保留几个中文标签

# ---------------------------------------------------------------- 声音标签中文映射
# 环境/场景类（只作为环境倾向参考，不当成“事件”）
_ENV = {
    'Inside, small room': '室内小空间',
    'Inside, large room or hall': '室内大厅',
    'Inside, public space': '室内公共场所',
    'Outside, urban or manmade': '室外城市',
    'Outside, rural or natural': '室外自然',
    'Silence': '安静',
    'Environmental noise': '环境噪声',
    'Noise': '噪声',
    'White noise': '电流/底噪声',
    'Pink noise': '电流/底噪声',
    'Static': '电流/底噪声',
    'Mains hum': '电流/底噪声',
    'Reverberation': '回响',
    'Echo': '回响',
}

# 具体声音事件：中文名 -> AudioSet 原始英文标签
_GROUPS = {
    '脚步声': ['Walk, footsteps'],
    '跑步声': ['Run'],
    '脚步拖地声': ['Shuffle'],
    '门声': ['Door'],
    '推拉门声': ['Sliding door'],
    '门铃声': ['Doorbell', 'Ding-dong'],
    '敲门声': ['Knock'],
    '关门/撞击声': ['Slam'],
    '柜门声': ['Cupboard open or close'],
    '抽屉声': ['Drawer open or close'],
    '钥匙声': ['Keys jangling'],
    '拉链声': ['Zipper (clothing)'],
    '键盘声': ['Typing', 'Computer keyboard', 'Typewriter'],
    '书写声': ['Writing'],
    '打印机声': ['Printer'],
    '相机快门声': ['Camera', 'Single-lens reflex camera'],
    '点击声': ['Clicking'],
    '剪刀声': ['Scissors'],
    '锅碗/餐具声': ['Dishes, pots, and pans', 'Cutlery, silverware', 'Clatter'],
    '切菜声': ['Chopping (food)'],
    '煎炒/滋滋声': ['Frying (food)', 'Sizzle'],
    '微波炉声': ['Microwave oven'],
    '搅拌机声': ['Blender'],
    '水龙头/流水声': ['Water tap, faucet', 'Sink (filling or washing)', 'Bathtub (filling or washing)',
                     'Water', 'Stream', 'Waterfall', 'Gurgling', 'Drip', 'Pour', 'Trickle, dribble',
                     'Gush', 'Splash, splatter', 'Slosh', 'Fill (with liquid)', 'Liquid'],
    '冲水声': ['Toilet flush'],
    '吹风机声': ['Hair dryer'],
    '刷牙/电动牙刷声': ['Toothbrush', 'Electric toothbrush'],
    '吸尘器声': ['Vacuum cleaner'],
    '水开/沸腾声': ['Boiling'],
    '搅拌声': ['Stir'],
    '风扇/排风声': ['Mechanical fan'],
    '空调声': ['Air conditioning'],
    '闹钟声': ['Alarm', 'Alarm clock'],
    '电话/铃声': ['Telephone', 'Telephone bell ringing', 'Ringtone', 'Telephone dialing, DTMF',
                 'Bell', 'Church bell', 'Bicycle bell', 'Chime', 'Wind chime', 'Ding'],
    '蜂鸣/提示音': ['Buzzer', 'Beep, bleep'],
    '钟表滴答声': ['Clock', 'Tick', 'Tick-tock'],
    '缝纫机声': ['Sewing machine'],
    '笑声': ['Laughter', 'Chuckle, chortle', 'Giggle', 'Belly laugh', 'Snicker'],
    '哭声': ['Crying, sobbing', 'Baby cry, infant cry', 'Whimper', 'Wail, moan'],
    '喊叫/尖叫': ['Shout', 'Yell', 'Bellow', 'Screaming', 'Whoop', 'Children shouting'],
    '唱歌/哼唱': ['Singing', 'Choir', 'Humming', 'Rapping', 'Male singing', 'Female singing', 'Child singing'],
    '口哨声': ['Whistling'],
    '咳嗽声': ['Cough', 'Throat clearing'],
    '喷嚏声': ['Sneeze'],
    '鼾声': ['Snoring'],
    '咀嚼声': ['Chewing, mastication', 'Biting', 'Crunch'],
    '掌声': ['Clapping', 'Applause'],
    '欢呼声': ['Cheering'],
    '人声嘈杂': ['Crowd', 'Hubbub, speech noise, speech babble', 'Chatter'],
    '儿童玩闹声': ['Children playing'],
    '音乐': ['Music', 'Pop music', 'Hip hop music', 'Rock music', 'Classical music', 'Electronic music',
            'Electronic dance music', 'Ambient music', 'Background music', 'Theme music',
            'Soundtrack music', 'Video game music', 'Piano', 'Guitar', 'Acoustic guitar',
            'Electric guitar', 'Drum kit', 'Drum', 'Bass guitar', 'Violin, fiddle', 'Cello', 'Flute',
            'Saxophone', 'Trumpet', 'Harmonica', 'Accordion', 'Synthesizer', 'Electronic organ',
            'Organ', 'Song', 'Vocal music', 'Jazz', 'Blues', 'Reggae', 'Country', 'Folk music',
            'Music of Asia', 'Traditional music', 'Dance music', 'Happy music', 'Funny music',
            'Sad music', 'Tender music', 'Exciting music', 'Angry music', 'Scary music',
            'Wedding music', 'Christmas music', 'Opera', 'Choir'],
    '电视声': ['Television'],
    '收音机/广播声': ['Radio'],
    '车辆声': ['Vehicle', 'Car', 'Motor vehicle (road)', 'Car passing by', 'Truck',
              'Race car, auto racing', 'Bus', 'Motorcycle', 'Traffic noise, roadway noise',
              'Bicycle', 'Accelerating, revving, vroom', 'Engine', 'Idling',
              'Heavy engine (low frequency)', 'Medium engine (mid frequency)',
              'Light engine (high frequency)', 'Skidding', 'Tire squeal'],
    '火车/地铁声': ['Train', 'Rail transport', 'Railroad car, train wagon', 'Subway, metro, underground',
                 'Train wheels squealing', 'Train whistle', 'Train horn'],
    '飞机声': ['Aircraft', 'Aircraft engine', 'Jet engine', 'Propeller, airscrew', 'Helicopter',
             'Fixed-wing aircraft, airplane'],
    '鸣笛/警笛声': ['Vehicle horn, car horn, honking', 'Air horn, truck horn', 'Emergency vehicle',
                 'Police car (siren)', 'Ambulance (siren)', 'Fire engine, fire truck (siren)',
                 'Siren', 'Civil defense siren'],
    '倒车提示音': ['Reversing beeps'],
    '风声': ['Wind', 'Wind noise (microphone)'],
    '树叶沙沙声': ['Rustling leaves'],
    '雨声': ['Rain', 'Raindrop', 'Rain on surface'],
    '雷声': ['Thunder', 'Thunderstorm'],
    '火/噼啪声': ['Fire', 'Crackle'],
    '鸟叫声': ['Bird', 'Bird vocalization, bird call, bird song', 'Chirp, tweet', 'Pigeon, dove',
             'Coo', 'Caw', 'Crow', 'Squawk'],
    '狗叫声': ['Dog', 'Bark', 'Howl', 'Bow-wow', 'Growling', 'Yip', 'Domestic animals, pets'],
    '猫叫声': ['Cat', 'Meow', 'Purr', 'Caterwaul'],
    '虫鸣/蜂鸣': ['Insect', 'Cricket', 'Mosquito', 'Fly, housefly', 'Bee, wasp, etc.', 'Buzz'],
    '动物声': ['Animal', 'Wild animals'],
    '马蹄声': ['Horse', 'Clip-clop'],
    '敲击/工具声': ['Tools', 'Hammer', 'Tap', 'Bang'],
    '电钻/锯木等工具声': ['Drill', 'Sawing', 'Power tool', 'Sanding', 'Filing (rasp)', 'Lawn mower',
                   'Chainsaw', 'Jackhammer', "Dental drill, dentist's drill"],
    '碰撞/摔落声': ['Thump, thud', 'Smash, crash', 'Breaking', 'Thunk', 'Whack, thwack',
               'Slap, smack', 'Bouncing', 'Wood', 'Chop'],
    '玻璃声': ['Glass', 'Chink, clink', 'Shatter'],
    '撕纸/塑料袋声': ['Crumpling, crinkling', 'Tearing'],
    '拍球声': ['Basketball bounce'],
    '吱呀/吱嘎声': ['Squeak', 'Creak'],
    '喷雾声': ['Spray'],
    '鞭炮/烟花声': ['Fireworks', 'Firecracker'],
}
# 反向表：英文 -> (中文, 是否环境类)
_RAW2CN = {}
for _en, _cn in _ENV.items():
    _RAW2CN[_en] = (_cn, True)
for _cn, _ens in _GROUPS.items():
    for _en in _ens:
        _RAW2CN[_en] = (_cn, False)

# 判定为“值得写进证据包的声音事件”的门槛：最高置信度、或持续多窗且不太低
EV_MIN_MAX = 0.30       # 单窗事件的最低最高置信度（短促声，如关门、喷嚏）
EV_MIN_SUSTAIN = 0.18   # 持续 ≥2 窗的事件的最低最高置信度
SCENE_MIN = 0.12        # 环境倾向：单标签最低平均置信度


def _tags_path(name):
    return os.path.join(TAGS_DIR, name + '.json')


def _get_tagger():
    import sherpa_onnx
    base = os.path.join(summ.MODELS, 'tag', 'sherpa-onnx-ced-mini-audio-tagging-2024-04-19')
    model = os.path.join(base, 'model.onnx')
    labels = os.path.join(base, 'class_labels_indices.csv')
    cfg = sherpa_onnx.AudioTaggingConfig(
        model=sherpa_onnx.AudioTaggingModelConfig(ced=model, num_threads=4),
        labels=labels, top_k=14)
    return sherpa_onnx.AudioTagging(cfg)


def _validate_labels():
    """确认映射表里的英文标签都在模型的类目表里，返回缺失名单。"""
    base = os.path.join(summ.MODELS, 'tag', 'sherpa-onnx-ced-mini-audio-tagging-2024-04-19')
    names = set()
    with open(os.path.join(base, 'class_labels_indices.csv'), encoding='utf-8') as f:
        for r in csv.DictReader(f):
            names.add(r['display_name'])
    return sorted(en for en in _RAW2CN if en not in names)


def tag_clip(seg, tagger, force=False):
    """给一段录音打声音标签（10 秒一窗），带磁盘缓存。返回 {'windows': [[[cn, p, isEnv], ...], ...]}"""
    os.makedirs(TAGS_DIR, exist_ok=True)
    p = _tags_path(seg['name'])
    if not force and os.path.isfile(p):
        try:
            o = json.load(open(p, encoding='utf-8'))
            if o.get('v') == TAG_VER and o.get('size') == seg['size'] and isinstance(o.get('windows'), list):
                return o
        except Exception:
            pass
    x = summ._decode_pcm(seg['path'])
    if x is None or x.size < 16000 * 2:
        return {'v': TAG_VER, 'name': seg['name'], 'size': seg['size'], 'windows': []}
    x = summ._normalize_pcm(x)
    sr = 16000
    step = int(WIN * sr)
    windows = []
    for i in range(0, x.size, step):
        chunk = x[i:i + step]
        if chunk.size < 2 * sr:
            continue
        st = tagger.create_stream()
        st.accept_waveform(sr, chunk.astype(np.float32))
        best = {}   # cn -> [p, isEnv]
        sp = 0.0
        for e in tagger.compute(st, 14):
            pr = float(e.prob)
            if e.name in _SPEECH_RAW:
                sp = max(sp, pr)
                continue
            hit = _RAW2CN.get(e.name)
            if not hit:
                continue
            cn, is_env = hit
            if cn not in best or pr > best[cn][0]:
                best[cn] = [pr, is_env]
        top = sorted(best.items(), key=lambda kv: -kv[1][0])[:TAG_TOP]
        items = []
        for cn, v in top:
            if v[0] < TAG_MIN:
                continue
            if sp >= SPEECH_MASK and not v[1] and v[0] < 0.85:
                continue
            items.append([cn, round(v[0], 3), bool(v[1])])
        windows.append({'sp': round(sp, 3), 'l': items})
    o = {'v': TAG_VER, 'name': seg['name'], 'size': seg['size'], 'win': WIN, 'windows': windows}
    tmp = p + '.tmp'
    with open(tmp, 'w', encoding='utf-8') as f:
        json.dump(o, f, ensure_ascii=False, separators=(',', ':'))
    os.replace(tmp, p)
    return o


def clip_events(tag, dur):
    """把窗口标签合并成时间段：[(s, e, cn, maxp, nwin, isEnv)]（只保留超过门槛的）"""
    n = len(tag.get('windows') or [])
    if not n:
        return []
    per = {}   # cn -> [(idx, p, isEnv)]
    for i, win in enumerate(tag['windows']):
        if isinstance(win, dict):
            for cn, pr, is_env in win.get('l', []):
                per.setdefault(cn, []).append((i, pr, bool(is_env)))
        else:
            for cn, pr, is_env in win:
                per.setdefault(cn, []).append((i, pr, bool(is_env)))
    out = []
    for cn, lst in per.items():
        is_env = lst[0][2]
        # 相邻窗口（允许中间空 1 窗）合并
        cur = None
        for i, pr, _ in lst:
            if cur and i - cur[-1][0] <= 2:
                cur.append((i, pr))
            else:
                if cur:
                    out.append((cn, is_env, cur))
                cur = [(i, pr)]
        if cur:
            out.append((cn, is_env, cur))
    segs = []
    for cn, is_env, lst in out:
        idxs = [i for i, _ in lst]
        maxp = max(p for _, p in lst)
        avgp = sum(p for _, p in lst) / len(lst)
        nwin = len(lst)
        if is_env:
            if nwin < 2 or maxp < SCENE_MIN or avgp < SCENE_MIN:
                continue
        else:
            if not (maxp >= EV_MIN_MAX or (nwin >= 2 and maxp >= EV_MIN_SUSTAIN)):
                continue
        s = idxs[0] * WIN
        e = min((idxs[-1] + 1) * WIN, dur)
        segs.append({'s': s, 'e': e, 'cn': cn, 'maxp': round(maxp, 2), 'avgp': round(avgp, 2),
                     'nwin': nwin, 'env': is_env})
    segs.sort(key=lambda z: (z['s'], -z['maxp']))
    return segs


def _day_range(date):
    t = time.strptime(date, '%Y-%m-%d')
    t0 = int(time.mktime((t.tm_year, t.tm_mon, t.tm_mday, 0, 0, 0, 0, 0, -1)) * 1000)
    return t0, t0 + 86400000


def _fmt_hm(sec):
    return time.strftime('%H:%M', time.localtime(sec))


def _fmt_hm3(sec):
    return time.strftime('%H:%M:%S', time.localtime(sec))


def _mindur(sec):
    sec = int(round(sec))
    if sec < 60:
        return '%d秒' % sec
    m, s = divmod(sec, 60)
    if m < 60:
        return ('%d分' % m) if s < 30 else ('%d分%d秒' % (m, s))
    h, m = divmod(m, 60)
    return '%d时%02d分' % (h, m)


def _load_day(date, force=False):
    """跑声音标签，返回 clips（含标签、事件、文字、可听时长）。"""
    t0, t1 = _day_range(date)
    allc = [s for s in summ.list_audio() if t0 <= s['ts'] < t1]
    allc.sort(key=lambda s: s['ts'])
    st = None
    try:
        st = studio.build_day(date, allc, t0, t1)
    except Exception as e:
        print('studio.build_day 失败（继续只用转写）:', e, file=sys.stderr)
    utts_by = {}
    lines_by = {}
    if st:
        for u in st.get('utts', []):
            utts_by.setdefault(u.get('name'), []).append(u)
        for l in st.get('lines', []):
            lines_by.setdefault(l.get('name'), []).append(l)
    tagger = _get_tagger() if allc else None
    clips = []
    for seg in allc:
        tr = json.load(open(os.path.join(summ.TRANS_DIR, seg['name'] + '.json'), encoding='utf-8')) \
            if os.path.isfile(os.path.join(summ.TRANS_DIR, seg['name'] + '.json')) else {}
        tag = tag_clip(seg, tagger, force=force) if tagger else {'windows': []}
        dur = float(seg.get('dur') or 0)
        evs = clip_events(tag, dur)
        segs = tr.get('segments') or []
        us = utts_by.get(seg['name'], [])
        ls = lines_by.get(seg['name'], [])
        audible = sum(float(u.get('dur') or 0) for u in us)
        text_sec = sum(max(0.0, float(l['e']) - float(l['s'])) for l in ls)
        spw = [w.get('sp', 0.0) for w in (tag.get('windows') or []) if isinstance(w, dict)]
        clips.append({
            'seg': seg, 'ts': seg['ts'], 'dur': dur, 'name': seg['name'],
            'evs': evs, 'segs': segs, 'utts': us, 'lines': ls,
            'audible': audible, 'text_sec': text_sec,
            'spWin': sum(1 for p in spw if p >= SPEECH_MASK), 'spMax': max(spw) if spw else 0.0,
            'spTotal': len(spw),
            'text': ''.join(x.get('text', '') for x in segs),
        })
    return clips


def _gap_notes(clips):
    gaps = []
    for a, b in zip(clips, clips[1:]):
        g = (b['ts'] - (a['ts'] + a['dur'] * 1000)) / 1000.0
        if g >= 120:
            gaps.append((a['ts'] + a['dur'] * 1000, b['ts'], g))
    return gaps


def _rec_events(t0, t1):
    """手表写在 loc.jsonl 里的录制事件（src=ev：rec_start / rec_stop / rec_err / idle / boot…），返回 [(t_ms, ev, bat)]。"""
    out = []
    try:
        with open(os.path.join(DATA, 'loc.jsonl'), encoding='utf-8') as f:
            for line in f:
                if '\"ev\"' not in line and '"ev"' not in line:
                    continue
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                if o.get('src') != 'ev':
                    continue
                t = o.get('t') or 0
                if t0 - 3600000 <= t <= t1 + 3600000:
                    out.append((t, str(o.get('ev') or ''), o.get('bat')))
    except Exception:
        pass
    out.sort(key=lambda x: x[0])
    return out


def _remote_cmds():
    """电脑/手机发出的远程指令队列（cmds.json）。"""
    try:
        c = json.load(open(os.path.join(DATA, 'cmds.json'), encoding='utf-8'))
        return c if isinstance(c, list) else []
    except Exception:
        return []


def _gap_reason(gs, ge, prev_clip, evs, cmds):
    """推断一次停录是怎么停的：手表按钮 / 远程指令 / 异常中断。返回一句中文补充说明（可空）。"""
    def _ev_near(kind, around, win=180000):
        best = None
        for t, ev, bat in evs:
            if ev != kind:
                continue
            if abs(t - around) <= win and (best is None or abs(t - around) < abs(best[0] - around)):
                best = (t, ev, bat)
        return best

    stop = _ev_near('rec_stop', gs)
    start = _ev_near('rec_start', ge)
    err = _ev_near('rec_err', gs, 60000)
    bits = []
    if stop:
        remote = None
        for c in cmds:
            try:
                if c.get('cmd') == 'stop' and abs(c.get('t', 0) - stop[0]) <= 120000:
                    remote = c
                    break
            except Exception:
                continue
        desc = []
        if stop[2] is not None:
            desc.append('电量 %d%%' % int(stop[2]))
        if remote:
            desc.append('电脑/手机远程指令停止')
        else:
            desc.append('手表端点了「停止录音」按钮，无远程停止指令')
        bits.append('%s 停止（%s）' % (_fmt_hm3(stop[0] / 1000), '，'.join(desc)))
    else:
        if prev_clip and prev_clip.get('dur', 0) < 840:
            bits.append('上一段在 %s 提前截断、没有收到停止记录（可能是录音被系统/麦克风占用等异常中断）'
                        % _fmt_hm(prev_clip['ts'] / 1000 + prev_clip['dur']))
        elif err:
            bits.append('停止前记录了录音错误 %s（%s）' % (err[1], _fmt_hm3(err[0] / 1000)))
        else:
            bits.append('没有收到停止事件记录（手表当时未连上电脑/手机同步，或录音被系统直接终止）')
    if start:
        re_txt = _fmt_hm3(start[0] / 1000)
        if start[2] is not None:
            re_txt += '（电量 %d%%）' % int(start[2])
        bits.append('%s 重新开始' % re_txt)
    else:
        bits.append('之后没有收到重新开始事件')
    return '；'.join(bits)


def _spk_brief(clips):
    """统计说话人分布，只写「我 / 他人」的占比，不写自动编号。"""
    me = other = unk = 0
    names = {}
    for c in clips:
        for l in c['lines']:
            sp = l.get('spkName') or ''
            if sp == '我':
                me += len(l.get('text') or '')
            elif sp and sp.startswith('他人'):
                other += len(l.get('text') or '')
                names[sp] = names.get(sp, 0) + 1
            else:
                unk += len(l.get('text') or '')
    return me, other, unk, names


def _loc_rows(t0, t1):
    """读 loc.jsonl（跳过心跳/事件行），返回 [(t, lat, lon, acc, 显示文本)]，连续重复地址去重。
    还没查过地址的位置点会顺手补查（自动生成证据包时也能直接写出中文地址）。"""
    import geo as _geo
    cache = {}
    try:
        cache = json.load(open(os.path.join(DATA, 'geo_cache.json'), encoding='utf-8'))
    except Exception:
        pass

    def addr_of(lat, lon):
        hit = cache.get('%.3f,%.3f' % (lat, lon))
        if hit and hit.get('addr'):
            return hit['addr']
        best, bd = None, 1e9
        for k, v in cache.items():
            try:
                a, b = k.split(',')
                d = abs(float(a) - lat) + abs(float(b) - lon)
            except Exception:
                continue
            if d < bd:
                bd, best = d, v
        if bd <= 0.008 and best and best.get('addr'):
            return best['addr']
        return ''

    rows = []
    p = os.path.join(DATA, 'loc.jsonl')
    if not os.path.isfile(p):
        return rows
    for ln in open(p, encoding='utf-8'):
        try:
            o = json.loads(ln)
        except Exception:
            continue
        if o.get('src') in ('hb', 'ev'):
            continue
        t = o.get('t') or 0
        if not (t0 <= t <= t1) or 'lat' not in o:
            continue
        rows.append((t, o['lat'], o['lon'], o.get('acc', 0)))
    rows.sort(key=lambda x: x[0])
    # 补查地址：只查附近 0.008 度内缓存没有的点（与 addr_of 的匹配口径一致）；
    # 最多查 24 次、连续 2 次失败就停（断网时不拖太久）
    def _near_cached(lat, lon):
        best = 1e9
        for kk, vv in cache.items():
            if not (isinstance(vv, dict) and vv.get('addr')):
                continue
            try:
                a0, b0 = kk.split(',')
                d = abs(float(a0) - lat) + abs(float(b0) - lon)
            except Exception:
                continue
            if d < best:
                best = d
        return best <= 0.008

    tries, fails = 0, 0
    for t, lat, lon, acc in rows:
        k = '%.3f,%.3f' % (lat, lon)
        if (cache.get(k) or {}).get('addr') or _near_cached(lat, lon):
            continue
        if tries >= 24 or fails >= 2:
            break
        tries += 1
        try:
            addr, _detail = _geo.lookup(lat, lon)
        except Exception:
            addr = ''
        if addr:
            cache[k] = {'addr': addr}
        else:
            fails += 1
    out, last = [], None
    for t, lat, lon, acc in rows:
        a = addr_of(lat, lon)
        what = a or ('坐标 %.3f,%.3f' % (lat, lon))
        if what == last:
            continue
        last = what
        out.append((t, lat, lon, acc, what))
    return out


def build_digest(date, force=False):
    t0, t1 = _day_range(date)
    clips = _load_day(date, force=force)
    os.makedirs(REPORTS_DIR, exist_ok=True)
    out_path = os.path.join(REPORTS_DIR, '%s.digest.md' % date)
    L = []
    total_dur = sum(c['dur'] for c in clips)
    total_text = sum(len(c['text']) for c in clips)
    n_lines = sum(len(c['lines']) for c in clips)
    total_aud = sum(c['audible'] for c in clips)
    L.append('# %s 活动证据包' % date)
    L.append('')
    L.append('> 生成于 %s ｜ 录音 %d 段 ｜ 总时长 %s ｜ 有可听声音约 %s ｜ 识别出文字 %d 句 / %d 字'
             % (time.strftime('%Y-%m-%d %H:%M'), len(clips), _mindur(total_dur), _mindur(total_aud),
                n_lines, total_text))
    L.append('> 证据来源：手表麦克风转写（ASR，可能有同音错字）、语音活动/声纹（判「我/他人」）、'
             '声音事件标签（AudioSet 527 类模型，10 秒一窗，手表远场录音置信度普遍偏低，仅作线索）、'
             '手表/手机 GPS。')
    L.append('')
    # ---------- 录音覆盖
    L.append('## 一、录音覆盖与停录（>2 分钟的空档）')
    L.append('')
    if not clips:
        L.append('- 当天没有任何录音文件。')
    else:
        L.append('- 第一段 %s，最后一段结束 %s；共 %d 段，合计 %s（含空白）'
                 % (_fmt_hm(clips[0]['ts'] / 1000), _fmt_hm(clips[-1]['ts'] / 1000 + clips[-1]['dur']),
                    len(clips), _mindur(total_dur)))
        gaps = _gap_notes(clips)
        if gaps:
            evs = _rec_events(t0, t1)
            cmds = _remote_cmds()
            by_end = {round(c['ts'] + c['dur'] * 1000): c for c in clips}
            for gs, ge, g in gaps:
                prev_c = by_end.get(round(gs))
                reason = _gap_reason(gs, ge, prev_c, evs, cmds)
                L.append('- 停录 %s–%s（%s）：%s' % (_fmt_hm(gs / 1000), _fmt_hm(ge / 1000), _mindur(g), reason))
        else:
            L.append('- 没有超过 2 分钟的停录空档。')
        empty = [c for c in clips if c['audible'] < 20]
        if empty:
            L.append('- 几乎听不到声音的录音：' + '、'.join('%s–%s' % (_fmt_hm(c['ts'] / 1000), _fmt_hm((c['ts'] + c['dur'] * 1000) / 1000)) for c in empty))
    L.append('')
    # ---------- 位置轨迹
    L.append('## 二、位置轨迹（手表/手机 GPS，按地址去重；坐标点为没查到地址的定位）')
    L.append('')
    loc = _loc_rows(t0, t1)
    if not loc:
        L.append('- 当天没有可用定位点。')
    else:
        last = None
        gap_last = None
        for t, lat, lon, acc, what in loc:
            # 同一个地址连续出现只保留第一条；超过 30 分钟的重复地址也合并
            if last == what:
                continue
            last = what
            L.append('- %s  %s%s' % (_fmt_hm(t / 1000), what, ('（±%sm）' % acc) if acc else ''))
    L.append('')
    # ---------- 逐段详情
    L.append('## 三、逐段详情（声音线索 + 可听时长 + 文字量）')
    L.append('')
    for c in clips:
        s0 = c['ts'] / 1000.0
        s1 = s0 + c['dur']
        L.append('### %s–%s ｜ %s ｜ 录音%s ｜ 可听声%s ｜ 文字%d句' % (
            _fmt_hm(s0), _fmt_hm(s1), c['name'], _mindur(c['dur']), _mindur(c['audible']), len(c['lines'])))
        evs = c['evs']
        envs = [e for e in evs if e['env']]
        ev2 = [e for e in evs if not e['env']]
        if ev2:
            agg = {}
            for e in ev2:
                g = agg.setdefault(e['cn'], {'nwin': 0, 'maxp': 0.0, 's': e['s'], 'e': e['e'], 'n': 0})
                g['nwin'] += e['nwin']; g['n'] += 1
                g['maxp'] = max(g['maxp'], e['maxp'])
                g['s'] = min(g['s'], e['s']); g['e'] = max(g['e'], e['e'])
            top = sorted(agg.items(), key=lambda kv: -(kv[1]['nwin'] * kv[1]['maxp']))[:7]
            L.append('- 声音事件：' + '；'.join(
                '%s %s–%s(最高%.2f, %d窗)' % (cn, _fmt_hm(s0 + g['s']), _fmt_hm(s0 + g['e']), g['maxp'], g['nwin'])
                for cn, g in top))
        if envs:
            agg = {}
            for e in envs:
                g = agg.setdefault(e['cn'], {'nwin': 0, 'maxp': 0.0})
                g['nwin'] += e['nwin']; g['maxp'] = max(g['maxp'], e['maxp'])
            top = sorted(agg.items(), key=lambda kv: -(kv[1]['nwin'] * kv[1]['maxp']))[:3]
            L.append('- 环境倾向：' + ' / '.join('%s(%d窗, 最高%.2f)' % (k, g['nwin'], g['maxp']) for k, g in top))
        if not evs:
            L.append('- 声音事件：无（模型没有识别出明确的声音类别）')
        if c.get('spWin'):
            L.append('- 模型说话声：%d/%d 窗判为有人说话（最高%.2f）' % (c['spWin'], c['spTotal'], c['spMax']))
        if not c['lines']:
            L.append('- 文字：无')
        else:
            L.append('- 文字节选：' + ' / '.join((l.get('text') or '')[:40] for l in c['lines'][:4])
                     + (' …' if len(c['lines']) > 4 else ''))
        L.append('')
    # ---------- 转写全文
    me, other, unk, names = _spk_brief(clips)
    L.append('## 四、转写文本全文（带真实钟点）')
    L.append('')
    if n_lines == 0:
        L.append('- 当天没有识别出文字。')
    else:
        L.append('> 声纹归属（按字数）：我 %d 字 / 他人 %d 字 / 未判定 %d 字。'
                 '自动声纹分人不完全可靠，仅供参考；「我」的判断也仅供参考。' % (me, other, unk))
        L.append('')
        for c in clips:
            if not c['lines']:
                continue
            L.append('**%s–%s**（%s）' % (_fmt_hm(c['ts'] / 1000), _fmt_hm((c['ts'] + c['dur'] * 1000) / 1000), c['name']))
            for l in c['lines']:
                who = l.get('spkName') or ''
                wtxt = '' if (not who or who == '我') else ('【%s】' % who)
                L.append('- [%s]%s %s' % (_fmt_hm3(l['t'] / 1000), wtxt, l.get('text') or ''))
            L.append('')
    with open(out_path, 'w', encoding='utf-8') as f:
        f.write('\n'.join(L) + '\n')
    return {'ok': True, 'date': date, 'path': out_path, 'clips': len(clips),
            'dur': round(total_dur), 'audible': round(total_aud), 'lines': n_lines, 'chars': total_text}


def main():
    args = [a for a in sys.argv[1:] if not a.startswith('--')]
    if not args:
        print(__doc__)
        sys.exit(1)
    date = args[0]
    force = '--force' in sys.argv
    miss = _validate_labels()
    if miss:
        print('【映射表里有模型不认识的英文标签】', miss, file=sys.stderr)
    if '--tags-only' in sys.argv:
        t0, t1 = _day_range(date)
        clips = [s for s in summ.list_audio() if t0 <= s['ts'] < t1]
        clips.sort(key=lambda s: s['ts'])
        tagger = _get_tagger()
        st = time.time()
        for i, seg in enumerate(clips):
            tag = tag_clip(seg, tagger, force=force)
            evs = clip_events(tag, float(seg.get('dur') or 0))
            print('%s %-28s %5.1f分 事件%d: %s' % (_fmt_hm(seg['ts'] / 1000), seg['name'], seg['dur'] / 60.0,
                                               len(evs), '，'.join('%s(%s)' % (e['cn'], e['maxp']) for e in evs[:8])))
        print('标签完成，用时 %.1fs' % (time.time() - st))
        return
    res = build_digest(date, force=force)
    print(json.dumps(res, ensure_ascii=False))


if __name__ == '__main__':
    main()
