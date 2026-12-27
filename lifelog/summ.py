#!/usr/bin/env python3
"""行程记录：本地 Whisper 转写 + DeepSeek 总结。

- 音频转写用 faster-whisper（本地 CPU，免费），结果按录音文件缓存到 data/transcripts/。
- 总结用 DeepSeek API（deepseek-chat），Key 读自 lifelog/.deepseek_key，不写日志、不下发页面。
"""
import functools
import json
import math
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.abspath(__file__))
DATA = os.environ.get('LIFELOG_DATA') or os.path.expanduser('~/Documents/行程记录')
PREVIEW = os.environ.get('LIFELOG_PREVIEW') == '1'
AUDIO = os.path.join(DATA, 'audio')
TRANS_DIR = os.path.join(DATA, 'transcripts')
SUMS = os.path.join(DATA, 'summaries.json')
MODELS = os.path.join(ROOT, 'models')
KEYFILE = os.path.join(ROOT, '.deepseek_key')
DEEPSEEK_URL = os.environ.get('DEEPSEEK_URL', 'https://api.deepseek.com/chat/completions')
DEEPSEEK_MODEL = os.environ.get('DEEPSEEK_MODEL', 'deepseek-flash')
ASR_MODEL = os.environ.get('WHISPER_MODEL', 'large-v3')   # 有本地 large-v3 就用 large-v3，否则回退 turbo
FFMPEG = (shutil.which('ffmpeg') or next((p for p in ('/opt/homebrew/bin/ffmpeg', '/usr/local/bin/ffmpeg')
                                          if os.access(p, os.X_OK)), 'ffmpeg'))


@functools.lru_cache(maxsize=8192)
def _media_seconds(path, size, mtime_ns):
    """读 M4A 容器时长，不解码音频。文件被替换后自动失效。"""
    try:
        import av
        with av.open(path, format='mov', options={'protocol_whitelist': 'file'}) as f:
            seconds = f.duration / av.time_base
            if math.isfinite(seconds) and seconds > 0:
                return round(seconds, 3)
    except Exception:
        pass
    # 上传中的文件可能暂时没有可读的媒体头。
    return size / 4000.0


def media_info(path):
    stat = os.stat(path)
    return stat.st_size, _media_seconds(path, stat.st_size, stat.st_mtime_ns)

_model = None
_model_lock = threading.Lock()
_diarizer = None
_diar_lock = threading.Lock()
_tagger = None
_tag_lock = threading.Lock()
_sum_lock = threading.RLock()
_job_active = False      # 是否有总结任务在跑（在 _state_lock 保护下读写）
_prog = {'running': False, 'phase': 'idle', 'done': 0, 'total': 0, 'summary': ''}
_state_lock = threading.Lock()


_last_result = {'ok': None, 'from': 0, 'to': 0, 'err': ''}


def progress():
    with _state_lock:
        d = dict(_prog)
        d['result'] = dict(_last_result)
        return d


def _set_prog(**kw):
    with _state_lock:
        _prog.update(kw)


def _parse_rec(name):
    m = re.match(r'rec_(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})\.m4a$', name)
    if not m:
        return None
    y, mo, d, hh, mm, ss = map(int, m.groups())
    return int(time.mktime((y, mo, d, hh, mm, ss, 0, 0, -1)) * 1000)


WAVE_DIR = os.path.join(DATA, 'waveforms')
WAVE_VER = 2   # 2: dB 相对底噪归一化，让很小的说话声也能在音波上看见
DETAIL_SECONDS = 120
_detail_lock = threading.Lock()


def waveform_detail(name, block):
    """工作台按需读取两分钟的细波形。只在内存缓存，不改变原波形文件。"""
    if not re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name or ''):
        raise ValueError('文件名无效')
    path = os.path.join(AUDIO, name)
    stat = os.stat(path)
    offset = int(block) * DETAIL_SECONDS
    if not 0 <= offset < _media_seconds(path, stat.st_size, stat.st_mtime_ns):
        raise ValueError('时间超出录音范围')
    with _detail_lock:
        return _detail_bytes(path, stat.st_size, stat.st_mtime_ns, offset)


@functools.lru_cache(maxsize=64)
def _detail_bytes(path, size, modified, offset):
    import numpy as np
    p = subprocess.run([FFMPEG, '-v', 'error', '-nostdin', '-ss', str(offset), '-i', path,
                        '-t', str(DETAIL_SECONDS), '-ac', '1', '-ar', '8000', '-f', 's16le', '-'],
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=25)
    if p.returncode or not p.stdout:
        raise RuntimeError('暂时无法读取细节波形')
    samples = np.frombuffer(p.stdout, dtype='<i2')
    # 每秒 32 点。以局部底噪为起点，减少超大瞬态噪声对正常人声的压制。
    samples = np.pad(samples, (0, (-samples.size) % 250))
    power = np.square(samples.reshape(-1, 250).astype(np.float32)).mean(axis=1)
    db = 10 * np.log10(np.maximum(1, power))
    lo, hi = np.percentile(db, [15, 99.6])
    levels = np.clip((db - lo + 1.5) / max(19., hi - lo + 2), 0, 1)
    return {'ok': True, 'start': offset, 'rate': 32, 'levels': np.rint(levels * 100).astype(int).tolist()}


def waveform(name, rate=4.0, max_bars=1200):
    """生成/读取录音波形（相对底噪的 dB 归一化 0~1），缓存到 DATA/waveforms。"""
    if not re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name or ''):
        raise ValueError('bad name')
    src = os.path.join(AUDIO, name)
    if not os.path.isfile(src):
        raise FileNotFoundError('missing')
    size, dur = media_info(src)
    if not PREVIEW:
        os.makedirs(WAVE_DIR, exist_ok=True)
    cache = os.path.join(WAVE_DIR, name + '.json')
    if os.path.isfile(cache):
        try:
            o = json.load(open(cache, encoding='utf-8'))
            if o.get('v') == WAVE_VER and o.get('size') == size and o.get('peaks'):
                return dict(o, dur=dur)
        except Exception:
            pass
    nbars = int(max(24, min(max_bars, round(dur * rate))))
    p = subprocess.run([FFMPEG, '-v', 'error', '-i', src,
                        '-ac', '1', '-ar', '8000', '-f', 's16le', '-'],
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120)
    if p.returncode != 0 or not p.stdout:
        raise RuntimeError('ffmpeg decode failed')
    import numpy as np
    a = np.frombuffer(p.stdout, dtype='<i2').astype(np.float32) / 32768.0
    idx = np.linspace(0, a.size, nbars + 1).astype(int)
    raw = []
    for i in range(nbars):
        seg = a[idx[i]:max(idx[i] + 1, idx[i + 1])]
        raw.append(float(np.sqrt(np.mean(seg * seg))) if seg.size else 0.0)
    raw = np.asarray(raw, dtype=np.float32)
    db = 20.0 * np.log10(np.maximum(raw, 1e-7))
    lo = float(np.percentile(db, 12))          # 底噪水平
    hi = float(np.percentile(db, 98))          # 最响处
    span = max(14.0, min(45.0, hi - lo))       # 动态范围（dB）
    n = np.clip((db - lo) / span, 0.0, 1.0)
    n = np.power(n, 1.35)                       # 压制底噪，突出人声
    peaks = [round(float(x), 3) for x in n]
    o = {'v': WAVE_VER, 'ok': True, 'name': name, 'size': size, 'dur': round(dur, 1), 'rate': rate, 'peaks': peaks}
    if PREVIEW:
        return o
    tmp = cache + '.tmp'
    with open(tmp, 'w', encoding='utf-8') as f:
        json.dump(o, f, separators=(',', ':'))
    os.replace(tmp, cache)
    return o


VAD_VER = 1


def speech_segments(name):
    """检测这段录音里“哪里有人声/声音活动”，返回 [{s,e}]（秒，相对文件开头），带缓存。"""
    if not re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name or ''):
        return []
    src = os.path.join(AUDIO, name)
    if not os.path.isfile(src):
        return []
    size = os.path.getsize(src)
    os.makedirs(WAVE_DIR, exist_ok=True)
    cache = os.path.join(WAVE_DIR, name + '.vad.json')
    if os.path.isfile(cache):
        try:
            o = json.load(open(cache, encoding='utf-8'))
            if o.get('v') == VAD_VER and o.get('size') == size and isinstance(o.get('segs'), list):
                return o['segs']
        except Exception:
            pass
    segs = []
    try:
        from faster_whisper.vad import VadOptions, get_speech_timestamps
        x = _decode_pcm(src)
        if x is not None and x.size >= 1600:
            x = _normalize_pcm(x)
            ts = get_speech_timestamps(x, VadOptions(min_silence_duration_ms=350, min_speech_duration_ms=220))
            raw = [(float(t['start']) / 16000.0, float(t['end']) / 16000.0) for t in ts]
            # 合并间隔 < 0.45 秒的片段，避免碎成很多小点
            merged = []
            for s, e in raw:
                if merged and s - merged[-1][1] < 0.45:
                    merged[-1][1] = e
                else:
                    merged.append([s, e])
            segs = [{'s': round(s, 2), 'e': round(e, 2)} for s, e in merged if e - s >= 0.15]
    except Exception as e:
        print('speech_segments failed:', name, e, flush=True)
        # 解码或模型异常时不写入“无声”缓存，修复环境后仍可重试。
        return []
    try:
        tmp = cache + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump({'v': VAD_VER, 'name': name, 'size': size, 'segs': segs}, f, separators=(',', ':'))
        os.replace(tmp, cache)
    except Exception:
        pass
    return segs


def merge_speech(pieces, pad=0.25, join=0.5):
    """把识别出文字的句子合并成连续区间（秒），用来画音轨上的“说话区间”。
    注意：只以真正识别出文字的片段为准，不再用 VAD 的噪声误检，避免出现“有人声却没文字”。"""
    out = []
    for p in pieces or []:
        try:
            s = max(0.0, float(p['s']) - pad)
            e = float(p['e']) + pad
        except Exception:
            continue
        if e <= s:
            continue
        if out and s - out[-1]['e'] <= join:
            out[-1]['e'] = round(max(out[-1]['e'], e), 2)
        else:
            out.append({'s': round(s, 2), 'e': round(e, 2)})
    return out


def transcript_json(name):
    """给网页「播放 + 文稿」用：单个录音文件的转写句子（含当天真实时间）+ 说话区间 + 说话人标注。"""
    if not re.fullmatch(r'rec_\d{8}_\d{6}\.m4a', name or ''):
        raise ValueError('bad name')
    seg = None
    date = name[4:8] + '-' + name[8:10] + '-' + name[10:12]
    for s in list_audio(date):
        if s['name'] == name:
            seg = s
            break
    if not seg:
        raise FileNotFoundError('missing')
    if PREVIEW:
        import studio as _st
        pieces = _st.read_transcript(seg)
        if pieces is None:
            return {'ok': False, 'err': '这段录音没有缓存文字稿，预览时可直接回听原声。'}
    else:
        pieces = transcribe_file(seg)
    labels = []
    try:
        import studio as _st
        labels = _st.clip_annotate(seg, pieces)
    except Exception:
        labels = []
    out = []
    for i, p in enumerate(pieces):
        it = {'s': p['s'], 'e': p['e'], 'text': p['text'],
              't': int(seg['ts'] + float(p['s']) * 1000)}
        code = labels[i] if i < len(labels) else None
        if code and code != 'unk':
            it['spk'] = code
            try:
                it['spkName'] = _st.spk_name(code)
            except Exception:
                it['spkName'] = ''
        out.append(it)
    return {'ok': True, 'name': name, 'ts': seg['ts'], 'dur': seg['dur'],
            'model': _current_model_name(), 'segments': out, 'speech': merge_speech(pieces)}


def list_audio(date=None):
    out = []
    if not os.path.isdir(AUDIO):
        return out
    prefix = 'rec_' + date.replace('-', '') + '_' if date else 'rec_'
    for n in sorted(os.listdir(AUDIO)):
        if not n.startswith(prefix):
            continue
        ts = _parse_rec(n)
        if ts is None:
            continue
        p = os.path.join(AUDIO, n)
        try:
            size, dur = media_info(p)
        except OSError:
            continue
        if size < 1024:
            continue
        out.append({'name': n, 'path': p, 'ts': ts, 'size': size, 'dur': dur})
    return out


_model_name = ''


def _target_model_key():
    """当前应使用的转写模型标识：优先 large-v3，本地没有则回退 turbo。"""
    want = 'turbo' if 'turbo' in (ASR_MODEL or '').lower() else 'large-v3'
    if _find_model_snapshot(want):
        return want
    if want != 'turbo' and _find_model_snapshot('turbo'):
        return 'turbo'
    return want


def _current_model_name():
    return _model_name or _target_model_key()


def _find_model_snapshot(want):
    """在 models/ 下找已下载的 faster-whisper 模型目录；want='turbo' 或 'large-v3'。"""
    import glob
    cands = []
    for md in sorted(glob.glob(os.path.join(MODELS, 'models--*'))):
        base = os.path.basename(md).lower()
        is_turbo = 'turbo' in base
        if want == 'turbo':
            if not is_turbo:
                continue
        else:
            if is_turbo or 'large-v3' not in base:
                continue
        for snap in sorted(glob.glob(os.path.join(md, 'snapshots', '*'))):
            if os.path.isfile(os.path.join(snap, 'model.bin')):
                cands.append(snap)
    return cands[0] if cands else None


def _get_model():
    global _model, _model_name
    if _model is not None:
        return _model
    with _model_lock:
        if _model is None:
            from faster_whisper import WhisperModel
            _set_prog(phase='loading_model')
            want = 'turbo' if 'turbo' in (ASR_MODEL or '').lower() else 'large-v3'
            src = _find_model_snapshot(want)
            if not src and want != 'turbo':
                src = _find_model_snapshot('turbo')
                if src:
                    print('large-v3 model missing, fallback to turbo:', src, flush=True)
            if not src:
                src = ASR_MODEL
            _model_name = 'large-v3' if 'large-v3' in src.lower() and 'turbo' not in src.lower() else 'turbo'
            _model = WhisperModel(src, device='cpu', compute_type='int8',
                                  download_root=MODELS, cpu_threads=8, local_files_only=True)
    return _model


def _ffmpeg_wav(src, dst):
    subprocess.run([FFMPEG, '-v', 'error', '-y', '-i', src,
                    '-ar', '16000', '-ac', '1', '-f', 'wav', dst],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=300)


TRANS_VER = 4  # 转写缓存版本：4 = 批量推理 + 词级时间戳重排（修复 large-v3 段落时长虚高）
_batch_pipe = None
_trans_lock = threading.Lock()


def _get_batch_pipe():
    global _batch_pipe
    if _batch_pipe is None:
        from faster_whisper import BatchedInferencePipeline
        _batch_pipe = BatchedInferencePipeline(model=_get_model())
    return _batch_pipe


def _pieces_from_words(segs, dur):
    """把 whisper 带词级时间戳的结果整理成「一句一段」的短片段。

    large-v3 在长静音后常把一段文字的时间跨度标成十几分钟（比如 60s–806s），
    但每个词自己的开始时间基本是对的：按词开始时间拆开（相邻词间隔 > 2.4 秒或超过 13 秒就断开），
    再修正开头几个被错标到前面的短词（“你是”被标到 60s、后面内容在 805s），把它们并回下一句。
    """
    pieces = []
    for s in segs:
        words = list(getattr(s, 'words', None) or [])
        txt_all = (s.text or '').strip()
        if not txt_all:
            continue
        if not words:
            st = max(0.0, float(s.start))
            en = min(dur, max(st + 0.4, float(s.end)))
            pieces.append({'s': round(st, 2), 'e': round(en, 2), 'text': txt_all})
            continue
        cur = []
        total_chars = 0

        def flush(c):
            nonlocal total_chars
            if not c:
                total_chars = 0
                return
            txt = ''.join((w.word or '') for w in c).strip()
            total_chars = 0
            if not txt:
                return
            st = max(0.0, float(c[0].start))
            last = c[-1]
            last_start = float(last.start)
            # 用最后一个词的开始时间 + 估计发音时长作为结尾（词级 end 有时也虚高）
            est = max(0.35, len((last.word or '').strip()) * 0.34 + 0.18)
            en = min(dur, last_start + min(est, 1.8))
            if en <= st + 0.04:
                en = min(dur, st + 0.3)
            pieces.append({'s': round(st, 2), 'e': round(en, 2), 'text': txt})

        for w in words:
            try:
                st = float(w.start)
            except Exception:
                continue
            if cur:
                if (st - float(cur[-1].start) > 2.4) or (st - float(cur[0].start) > 13.0) or (total_chars >= 48):
                    flush(cur)
                    cur = []
            cur.append(w)
            total_chars += len((w.word or '').strip())
        flush(cur)

    pieces.sort(key=lambda p: (p['s'], p['e']))
    # 修正被标到很前面的短碎片：如 “你是”(60.4s) 与下一句(805s) 间隔很大，把文字并到下一句开头
    merged = []
    i = 0
    while i < len(pieces):
        p = pieces[i]
        if (i + 1 < len(pieces) and (p['e'] - p['s']) <= 1.3 and len(p['text']) <= 5
                and pieces[i + 1]['s'] - p['e'] > 4.0):
            nxt = dict(pieces[i + 1])
            nxt['text'] = p['text'] + nxt['text']
            pieces[i + 1] = nxt
            i += 1
            continue
        merged.append(p)
        i += 1
    return merged


def _normalize_pcm(pcm):
    """按语音电平做自动增益 + 软限幅。

    手表麦克风录音普遍非常小（实测语音 RMS 约 -50 ~ -60 dBFS，底噪约 -65 dBFS），
    Whisper 的 log-mel 会把「比本段最响处低 8 dB 以上」的声音直接截掉，
    录音一小，语音和底噪就一起被当成静音，于是大量漏字、错字、甚至结尾反复胡编。
    这里先把语音帧（25ms RMS 的 90 分位）抬到约 -20 dBFS，再用软限幅压住突发大噪声。
    """
    import numpy as np
    pcm = np.asarray(pcm, dtype=np.float32)
    if pcm.size < 1600:
        return pcm
    hop = 400  # 25ms @16k
    n = pcm.size // hop
    if n < 4:
        return pcm
    frames = pcm[:n * hop].reshape(n, hop)
    rms = np.sqrt((frames * frames).mean(axis=1) + 1e-12)
    p90 = float(np.percentile(rms, 90))
    if p90 < 1e-6:
        return pcm
    gain = min(0.1 / p90, 10 ** (45.0 / 20.0))  # 目标 -20 dBFS，最多提 45 dB，避免纯噪音被放得过大
    if gain <= 1.05:
        return pcm
    y = pcm * gain
    lim = 0.8  # 超过 0.8 的部分用 tanh 平滑压到 ≤0.985，防止削波
    a = np.abs(y)
    y = np.where(a > lim, np.sign(y) * (lim + 0.185 * np.tanh((a - lim) / 0.185)), y)
    return y.astype(np.float32)


_HALLU_STRIP = re.compile(
    r'(?:请|請)?不吝|点赞|點讚|订阅|訂閱|转发|轉發|打赏|打賞|支持|明镜|明鏡|与点点|與點點|点点栏目|點點欄目|栏目|欄目|谢谢观看|謝謝觀看|感谢观看|感謝觀看|感谢收看|字幕由.{0,12}提供|字幕提供|amara|小铃儿|小鈴兒|请关注|請關注',
    re.I)


_PROMPT_NOISE = re.compile(r'(?:以下是?普通话的对话或独白[，,]?\s*)?请用简体中文转写[。.，,]?\s*|以下是?普通话的对话或独白[，,]?\s*')


def _strip_prompt_noise(txt):
    """去掉模型把 initial_prompt 原样念出来的幻听前缀（如“请用简体中文转写。”）。"""
    return _PROMPT_NOISE.sub('', txt or '').strip(' \t\r\n，,。.')


_NOISE_PHRASES = (
    '请用简体中文转写', '以下是普通话的对话或独白',
    '请不吝点赞订阅转发打赏支持明镜与点点栏目', '谢谢观看', '谢谢收看',
    '谢谢观看下次再见', '明镜与点点栏目', '字幕由明镜提供',
)
_NOISE_CHARS = set('以下是普通话的对话或独白请用简体中文转写'
                   '不吝点赞订阅转发打赏支持明镜与点点栏目谢谢观看下次再见字幕')
_NOISE_TOKENS = ('简', '转', '普', '独', '白', '请用', '中文', '点', '订', '阅',
                 '赏', '镜', '观', '幕', '明', '栏', '谢', '见')


def _is_noise_fragment(t):
    """词级切分后，幻听提示词/套话常被拆成碎片（如“请用简”“体中文转写”“明见！”“转写。请用简体中”）。
    只要它完全由提示词/套话的字组成，就当成静音段的幻听碎片过滤掉。"""
    if not t or len(t) > 16:
        return False
    for ph in _NOISE_PHRASES:
        if len(t) <= len(ph) and t in (ph * 3):
            return True
    if all(ch in _NOISE_CHARS for ch in t):
        if len(t) <= 4:
            return True
        if any(k in t for k in _NOISE_TOKENS):
            return True
    return False


_CLAUSE_RE = re.compile(r'[^，。,.!！?？；;：:、\s]+[，。,.!！?？；;：:、\s]*')


def _strip_noise_clauses(txt):
    """句子里混进的提示词/套话碎片（如“箭头。请用简”“转写我上学的时候…”）按分句剥掉。"""
    def rep(m):
        s = m.group(0)
        core = re.sub(r'[^\u4e00-\u9fffA-Za-z0-9]', '', s)
        if core and _is_noise_fragment(core):
            return ''
        return s
    t = _CLAUSE_RE.sub(rep, txt or '')
    for pre in ('请用简体中文转写', '请用简体中文', '请用简体', '转写'):
        if t.startswith(pre) and len(t) > len(pre) + 4:
            t = t[len(pre):].lstrip('，。,. ')
            break
    return t.strip('，。 ,')


def _is_hallucination(txt):
    """识别 whisper 在静音/噪声段常见的幻听套话（如“请不吝点赞 订阅 转发 打赏支持明镜与点点栏目”）。"""
    txt = _strip_prompt_noise(txt)
    t = re.sub(r'[\s,，。.!！?？、~～\-—…:：;；"“”\'‘’]+', '', txt or '')
    if not t:
        return True
    if len(t) >= 8 and len(set(t)) <= 3:   # 单字/重复字刷屏
        return True
    if _is_noise_fragment(t):
        return True
    keys = sum(k in t for k in ('点赞', '點讚', '订阅', '訂閱', '转发', '轉發', '打赏', '打賞', '明镜', '明鏡', '观看', '觀看', '字幕'))
    if keys == 0:
        return False
    rest = _HALLU_STRIP.sub('', t)
    # 整句基本由“套话字”组成，或套话之外只剩两三个字（如 “...栏目 OK”）；带“观看/收看”的短尾句也算
    if len(rest) == 0 or (keys >= 2 and len(rest) <= 3):
        return True
    if ('观看' in t or '觀看' in t or '收看' in t or '收听' in t) and len(rest) <= 5:
        return True
    return False


def _clean_segments(segs):
    out = []
    prev_key = None
    for s in segs or []:
        txt = _strip_prompt_noise((s.get('text') or '').strip())
        txt = _strip_noise_clauses(txt)
        if not txt or _is_hallucination(txt):
            continue
        key = re.sub(r'[\s,，。.!！?？、~～\-—…:：;；"“”\'‘’]+', '', txt)
        if key and key == prev_key:      # 连续重复的同一句（多为静音段复读幻听）
            continue
        prev_key = key
        it = dict(s)
        it['text'] = txt
        out.append(it)
    return out


_transcribe_lock = threading.Lock()


def _read_trans_cache(cache, seg, mkey):
    if os.path.isfile(cache):
        try:
            o = json.load(open(cache, encoding='utf-8'))
            if o.get('v') == TRANS_VER and o.get('size') == seg['size'] \
                    and o.get('model') == mkey and isinstance(o.get('segments'), list):
                return _clean_segments(o['segments'])
        except Exception:
            pass
    return None


def transcribe_file(seg):
    """转写单个录音文件（带磁盘缓存），返回 [{s,e,text}]（秒，相对该文件开头）。"""
    os.makedirs(TRANS_DIR, exist_ok=True)
    cache = os.path.join(TRANS_DIR, seg['name'] + '.json')
    mkey = _target_model_key()
    hit = _read_trans_cache(cache, seg, mkey)
    if hit is not None:
        return hit
    # 自动日报与工作台可能同时触发同一段录音的转写；加锁并二次检查缓存，避免重复占用 CPU。
    with _transcribe_lock:
        hit = _read_trans_cache(cache, seg, mkey)
        if hit is not None:
            return hit
        fd, wav = tempfile.mkstemp(suffix='.wav', prefix='lifelog_')
        os.close(fd)
        try:
            _ffmpeg_wav(seg['path'], wav)
            # 自己解码成 numpy 波形再喂给模型（绕开 PyAV 版本兼容问题）
            import wave
            import numpy as np
            with wave.open(wav, 'rb') as wf:
                pcm = np.frombuffer(wf.readframes(wf.getnframes()), dtype=np.int16).astype(np.float32) / 32768.0
            pcm = _normalize_pcm(pcm)
            with _trans_lock:
                pipe = _get_batch_pipe()
                segs, info = pipe.transcribe(
                    pcm, language='zh', vad_filter=True,
                    vad_parameters={'min_silence_duration_ms': 400},
                    beam_size=5, batch_size=8,
                    condition_on_previous_text=False,   # 防止静音段把上一句/幻听句反复续写
                    no_speech_threshold=0.6,
                    log_prob_threshold=-1.0,
                    compression_ratio_threshold=2.4,
                    initial_prompt='以下是普通话的对话或独白，请用简体中文转写。',
                    word_timestamps=True,               # 词级时间戳：重排被 large-v3 拉得很长的时间段
                )
                dur = float(seg.get('dur') or (pcm.size / 16000.0))
                raw = []
                for s in segs:
                    raw.append(s)
            out = _pieces_from_words(raw, dur)
            out = [p for p in out if p['e'] > p['s'] and p['s'] < dur - 0.05]
            out = _clean_segments(out)
            tmpc = cache + '.tmp'
            json.dump({'v': TRANS_VER, 'name': seg['name'], 'size': seg['size'], 'dur': seg['dur'], 'model': mkey, 'segments': out},
                      open(tmpc, 'w', encoding='utf-8'), ensure_ascii=False)
            os.replace(tmpc, cache)
            return out
        finally:
            try:
                os.unlink(wav)
            except OSError:
                pass

_EVENT_MAP = {
    'Laughter': '笑声', 'Chuckle, chortle': '笑声', 'Giggle': '笑声', 'Belly laugh': '笑声',
    'Applause': '掌声', 'Clapping': '掌声',
    'Music': '音乐', 'Musical instrument': '乐器声', 'Singing': '唱歌',
    'Walk, footsteps': '脚步声',
    'Typing': '键盘声', 'Computer keyboard': '键盘声', 'Writing': '书写声',
    'Cough': '咳嗽', 'Sneeze': '喷嚏', 'Snoring': '鼾声',
    'Door': '门声', 'Doorbell': '门铃声', 'Knock': '敲门声', 'Slam': '关门/撞击声',
    'Telephone bell': '电话铃声', 'Ringtone': '铃声', 'Telephone': '电话声',
    'Toilet flush': '冲水声', 'Water': '水声', 'Water tap, faucet': '流水声',
    'Sink (filling or washing)': '流水声',
    'Rain': '雨声', 'Thunder': '雷声', 'Wind': '风声',
    'Vehicle': '车辆声', 'Car': '车辆声', 'Traffic noise, roadway noise': '车流声',
    'Aircraft': '飞机声',
    'Camera': '相机声', 'Printer': '打印机声', 'Clicking': '点击声',
    'Glass': '玻璃声', 'Shatter': '玻璃碎裂声', 'Dishes, pots, and pans': '餐具声',
    'Siren': '警笛声', 'Bell': '铃声', 'Chime': '铃声', 'Buzz': '蜂鸣声',
    'Crying, sobbing': '哭声', 'Baby cry, infant cry': '婴儿哭声', 'Screaming': '尖叫声',
    'Whistling': '口哨声', 'Humming': '哼唱声',
    'Animal': '动物声', 'Dog': '狗叫声', 'Cat': '猫叫声', 'Bird': '鸟叫声',
}
_EVENT_MIN = {'Typing': 0.45, 'Computer keyboard': 0.45, 'Writing': 0.6,
              'Animal': 0.55, 'Dog': 0.5, 'Cat': 0.5, 'Bird': 0.5}
DIAR_DIR = os.path.join(DATA, 'speakers')
EVENT_DIR = os.path.join(DATA, 'events')
FULL_VER = 2


def _decode_pcm(path):
    """把任意录音解码成 16k 单声道 float32 波形（不归一化，保持原电平）。"""
    import numpy as np
    p = subprocess.run([FFMPEG, '-v', 'error', '-i', path,
                        '-ac', '1', '-ar', '16000', '-f', 'f32le', '-'],
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300)
    if p.returncode != 0 or not p.stdout:
        return None
    return np.frombuffer(p.stdout, dtype='<f4').astype(np.float32)


def _get_diarizer():
    """本地说话人分离（pyannote 分割 + CAM++ 中文声纹 + 聚类），模型缺失时返回 None。"""
    global _diarizer
    if _diarizer is not None:
        return _diarizer or None
    with _diar_lock:
        if _diarizer is None:
            try:
                import sherpa_onnx
                seg_model = os.path.join(MODELS, 'diar', 'sherpa-onnx-pyannote-segmentation-3-0', 'model.onnx')
                emb_model = os.path.join(MODELS, 'diar', '3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx')
                if not (os.path.isfile(seg_model) and os.path.isfile(emb_model)):
                    raise RuntimeError('diarization models missing')
                cfg = sherpa_onnx.OfflineSpeakerDiarizationConfig(
                    segmentation=sherpa_onnx.OfflineSpeakerSegmentationModelConfig(
                        pyannote=sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(model=seg_model),
                        num_threads=4),
                    embedding=sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=emb_model, num_threads=4),
                    clustering=sherpa_onnx.FastClusteringConfig(num_clusters=-1, threshold=0.65),
                    min_duration_on=0.3, min_duration_off=0.5)
                _diarizer = sherpa_onnx.OfflineSpeakerDiarization(cfg)
            except Exception as e:
                print('diarization unavailable:', e, flush=True)
                _diarizer = False
    return _diarizer or None


def diarize_file(seg):
    """给单个录音做说话人分离，返回 [{s,e,spk}]（秒，相对文件开头，spk 从 0 编号），带磁盘缓存。"""
    try:
        os.makedirs(DIAR_DIR, exist_ok=True)
        cache = os.path.join(DIAR_DIR, seg['name'] + '.json')
        if os.path.isfile(cache):
            o = json.load(open(cache, encoding='utf-8'))
            if o.get('size') == seg['size'] and isinstance(o.get('segments'), list):
                return o['segments']
        diar = _get_diarizer()
        if diar is None:
            return []
        x = _decode_pcm(seg['path'])
        if x is None or x.size < 1600:
            return []
        res = diar.process(x)
        raw = sorted([(float(t.start), float(t.end), int(t.speaker)) for t in res.sort_by_start_time()])
        remap = {}
        out = []
        for st, en, sp in raw:
            if sp not in remap:
                remap[sp] = len(remap)
            out.append({'s': round(st, 2), 'e': round(en, 2), 'spk': remap[sp]})
        tmp = cache + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump({'name': seg['name'], 'size': seg['size'], 'segments': out, 'n': len(remap)}, f,
                      ensure_ascii=False)
        os.replace(tmp, cache)
        return out
    except Exception as e:
        print('diarize_file failed:', seg.get('name'), e, flush=True)
        return []


def _pick_speaker(piece, dsegs):
    if not dsegs:
        return None
    ps, pe = float(piece.get('s') or 0), float(piece.get('e') or 0)
    best, best_ov = None, 0.0
    for d in dsegs:
        ov = min(pe, d['e']) - max(ps, d['s'])
        if ov > best_ov:
            best_ov, best = ov, d['spk']
    dur = max(0.01, pe - ps)
    if best is None or best_ov < min(0.25, dur * 0.2):
        return None
    return int(best)


def _get_tagger():
    global _tagger
    if _tagger is not None:
        return _tagger or None
    with _tag_lock:
        if _tagger is None:
            try:
                import sherpa_onnx
                base = os.path.join(MODELS, 'tag', 'sherpa-onnx-ced-mini-audio-tagging-2024-04-19')
                model = os.path.join(base, 'model.onnx')
                labels = os.path.join(base, 'class_labels_indices.csv')
                if not (os.path.isfile(model) and os.path.isfile(labels)):
                    raise RuntimeError('tagging models missing')
                cfg = sherpa_onnx.AudioTaggingConfig(
                    model=sherpa_onnx.AudioTaggingModelConfig(ced=model, num_threads=4),
                    labels=labels, top_k=10)
                _tagger = sherpa_onnx.AudioTagging(cfg)
            except Exception as e:
                print('audio tagging unavailable:', e, flush=True)
                _tagger = False
    return _tagger or None


def tag_file(seg):
    """识别录音里的非说话声音（笑声/掌声/键盘/关门/冲水等），返回 [{s,name,p}]（秒，相对文件开头）。"""
    try:
        import numpy as np
        os.makedirs(EVENT_DIR, exist_ok=True)
        cache = os.path.join(EVENT_DIR, seg['name'] + '.json')
        if os.path.isfile(cache):
            o = json.load(open(cache, encoding='utf-8'))
            if o.get('size') == seg['size'] and isinstance(o.get('events'), list):
                return o['events']
        tagger = _get_tagger()
        if tagger is None:
            return []
        x = _decode_pcm(seg['path'])
        if x is None or x.size < 16000 * 2:
            return []
        x = _normalize_pcm(x)
        sr = 16000
        step = 10 * sr
        raw = []
        for i in range(0, x.size, step):
            chunk = x[i:i + step]
            if chunk.size < 2 * sr:
                continue
            st = tagger.create_stream()
            st.accept_waveform(sr, chunk.astype(np.float32))
            for e in tagger.compute(st, 10):
                zh = _EVENT_MAP.get(e.name)
                if not zh:
                    continue
                if e.prob < _EVENT_MIN.get(e.name, 0.5):
                    continue
                raw.append([round(i / sr, 1), zh, round(float(e.prob), 2)])
        # 把 15 秒内出现的多种标签聚成一簇，只保留置信度最高的 2 种（例如“冲水声/水声/流水声”只留前两种）
        raw.sort(key=lambda z: z[0])
        clusters = []
        for s0, zh, p in raw:
            if clusters and s0 - clusters[-1][0] <= 15:
                clusters[-1][1].append((s0, zh, p))
            else:
                clusters.append((s0, [(s0, zh, p)]))
        merged = []
        for _t0, items in clusters:
            best = {}
            for s0, zh, p in items:
                if zh not in best or p > best[zh][2]:
                    best[zh] = (s0, zh, p)
            top = sorted(best.values(), key=lambda z: -z[2])[:2]
            for s0, zh, p in sorted(top, key=lambda z: z[0]):
                merged.append([s0, zh, p])
        out = [{'s': s0, 'name': zh, 'p': p} for s0, zh, p in merged]
        tmp = cache + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump({'name': seg['name'], 'size': seg['size'], 'events': out}, f, ensure_ascii=False)
        os.replace(tmp, cache)
        return out
    except Exception as e:
        print('tag_file failed:', seg.get('name'), e, flush=True)
        return []


def _fmt_hm(ms):
    return time.strftime('%H:%M', time.localtime(ms / 1000.0))


def _fmt_ymdhm(ms):
    return time.strftime('%Y-%m-%d %H:%M', time.localtime(ms / 1000.0))


def _geo_addr(lat, lon, cache):
    try:
        hit = cache.get('%.3f,%.3f' % (float(lat), float(lon)))
        if hit and hit.get('addr'):
            return hit['addr']
    except Exception:
        pass
    return ''


def _lookup_locations(t0, t1):
    """返回 [(t, lat, lon, acc, addr)]；连续同一地址（间隔 15 分钟内）只保留第一条，避免走路轨迹刷屏。"""
    pts = []
    p = os.path.join(DATA, 'loc.jsonl')
    if not os.path.isfile(p):
        return pts
    cache = {}
    try:
        cache = json.load(open(os.path.join(DATA, 'geo_cache.json'), encoding='utf-8'))
    except Exception:
        cache = {}
    try:
        with open(p, encoding='utf-8') as f:
            for line in f:
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                if o.get('src') in ('hb', 'ev'):
                    continue
                t = o.get('t') or 0
                if t0 <= t <= t1 and 'lat' in o:
                    addr = _geo_addr(o['lat'], o['lon'], cache)
                    pts.append((t, o['lat'], o['lon'], o.get('acc', 0), addr))
    except Exception:
        pass
    pts.sort(key=lambda x: x[0])
    out = []
    for p in pts:
        if out and out[-1][4] == p[4] and abs(p[0] - out[-1][0]) < 15 * 60 * 1000:
            continue
        out.append(p)
    return out


def build_transcript(t0_ms, t1_ms):
    """转写 [t0, t1] 区间内所有录音，返回带绝对时间的句子。"""
    segs = [s for s in list_audio() if s['ts'] < t1_ms and s['ts'] + s['dur'] * 1000 > t0_ms]
    lines = []
    used = []
    _set_prog(running=True, phase='transcribing', done=0, total=len(segs))
    for i, s in enumerate(segs):
        _set_prog(phase='transcribing', done=i, total=len(segs), summary=s['name'])
        try:
            pieces = transcribe_file(s)
        except Exception as e:
            lines.append({'t': s['ts'], 'text': '[本段转写失败：%s]' % e})
            used.append(s['name'])
            continue
        used.append(s['name'])
        # 说话人分离：只有这段录音里确实识别出多个说话人才标注；单人录音不标，避免“说话人1”刷屏
        try:
            dsegs = diarize_file(s)
        except Exception:
            dsegs = []
        multi = len({d['spk'] for d in dsegs}) > 1
        for p in pieces:
            at = s['ts'] + p['s'] * 1000.0
            if at < t0_ms - 500 or at > t1_ms + 500:
                continue
            spk = _pick_speaker(p, dsegs) if multi else None
            lines.append({'t': int(at), 'text': p['text'], 'spk': spk})
    _set_prog(phase='transcribing', done=len(segs), total=len(segs), summary='')
    lines.sort(key=lambda x: x['t'])
    return lines, used


def _call_deepseek(messages, max_tokens=2000, temperature=0.4):
    key = open(KEYFILE, encoding='utf-8').read().strip() if os.path.isfile(KEYFILE) else ''
    if not key:
        raise RuntimeError('未配置 DeepSeek API Key')
    body = json.dumps({
        'model': DEEPSEEK_MODEL,
        'messages': messages,
        'temperature': temperature,
        'max_tokens': max_tokens,
        'thinking': {'type': 'disabled'},   # 总结不需要长思考：更快更省
        'stream': False,
    }).encode('utf-8')
    req = urllib.request.Request(DEEPSEEK_URL, data=body, method='POST', headers={
        'Content-Type': 'application/json',
        'Authorization': 'Bearer ' + key,
    })
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            data = json.loads(r.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        detail = ''
        try:
            j = json.loads(e.read().decode('utf-8', 'ignore'))
            detail = (j.get('error') or {}).get('message') or ''
        except Exception:
            pass
        if e.code == 402:
            raise RuntimeError('DeepSeek 余额不足，请充值（或换用其他 Key）')
        if e.code == 401:
            raise RuntimeError('DeepSeek API Key 无效（401）')
        if e.code == 429:
            raise RuntimeError('DeepSeek 请求太频繁，请稍后再试')
        raise RuntimeError('DeepSeek 返回错误 %s %s' % (e.code, detail[:200]))
    except Exception as e:
        raise RuntimeError('请求 DeepSeek 失败: %s' % e)
    try:
        return data['choices'][0]['message']['content'], data.get('usage') or {}
    except Exception:
        raise RuntimeError('DeepSeek 返回格式异常')


FULL_DIR = os.path.join(DATA, 'fulltext')


def _full_path(from_ms, to_ms):
    if not PREVIEW:
        os.makedirs(FULL_DIR, exist_ok=True)
    return os.path.join(FULL_DIR, '%d_%d.json' % (int(from_ms), int(to_ms)))


def save_fulltext(from_ms, to_ms, lines, segs):
    """保存某条总结对应的完整转写原文（带绝对时间戳、说话人、声音事件），之后「完整内容」随时可看。"""
    try:
        clean = []
        for x in lines or []:
            txt = (x.get('text') or '').strip()
            if txt:
                item = {'t': int(x['t']), 'text': txt}
                if x.get('spk') is not None:
                    item['spk'] = int(x['spk'])
                clean.append(item)
        events = []
        try:
            by_name = {x['name']: x for x in list_audio()}
            for nm in segs or []:
                sg = by_name.get(nm)
                if not sg:
                    continue
                for ev in tag_file(sg):
                    events.append({'t': int(sg['ts'] + ev['s'] * 1000), 'name': ev['name'], 'p': ev.get('p')})
            events.sort(key=lambda z: z['t'])
        except Exception:
            events = []
        o = {
            'v': FULL_VER,
            'from': int(from_ms), 'to': int(to_ms),
            'created': int(time.time() * 1000),
            'segs': list(segs or []),
            'chars': sum(len(x['text']) for x in clean),
            'lines': clean,
            'events': events[:80],
        }
        p = _full_path(from_ms, to_ms)
        tmp = p + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump(o, f, ensure_ascii=False, separators=(',', ':'))
        os.replace(tmp, p)
        return o
    except Exception:
        return None


def load_fulltext(from_ms, to_ms):
    try:
        p = _full_path(from_ms, to_ms)
        if os.path.isfile(p):
            o = json.load(open(p, encoding='utf-8'))
            if isinstance(o.get('lines'), list):
                return o
    except Exception:
        pass
    return None


def fulltext(from_ms, to_ms, allow_build=True):
    """返回某条总结的完整转写原文。旧总结没存过就从转写缓存重建一次并保存。"""
    try:
        from_ms, to_ms = int(from_ms), int(to_ms)
    except Exception:
        return {'ok': False, 'err': '时间范围无效'}
    if not from_ms or not to_ms or to_ms <= from_ms:
        return {'ok': False, 'err': '时间范围无效'}
    o = load_fulltext(from_ms, to_ms)
    if o is not None and o.get('v') == FULL_VER:
        return {'ok': True, 'from': o['from'], 'to': o['to'], 'created': o.get('created'),
                'segs': o.get('segs') or [], 'lines': o['lines'], 'chars': o.get('chars', 0),
                'events': o.get('events') or []}
    if PREVIEW or not allow_build:
        return {'ok': False, 'missing': True, 'err': '还没有保存这段原文'}
    if not _sum_lock.acquire(blocking=False):
        return {'ok': False, 'busy': True, 'err': '正在生成另一段总结，请稍候'}
    try:
        _set_prog(running=True, phase='transcribing', done=0, total=0, summary='')
        lines, used = build_transcript(from_ms, to_ms)
        if not used:
            return {'ok': False, 'err': '这段时间内没有找到录音'}
        o = save_fulltext(from_ms, to_ms, lines, used) or {}
        clean = o.get('lines') or []
        return {'ok': True, 'from': from_ms, 'to': to_ms, 'segs': used, 'lines': clean,
                'chars': o.get('chars') or sum(len(x['text']) for x in clean),
                'events': o.get('events') or []}
    except Exception as e:
        return {'ok': False, 'err': str(e)}
    finally:
        _set_prog(running=False, phase='idle', summary='')
        _sum_lock.release()


def load_summaries():
    if not os.path.isfile(SUMS):
        return []
    try:
        return json.load(open(SUMS, encoding='utf-8'))
    except Exception:
        return []


def _save_summary(item):
    with _sum_lock:
        arr = load_summaries()
        arr = [x for x in arr if not (x.get('from') == item['from'] and x.get('to') == item['to'])]
        arr.insert(0, item)
        arr = arr[:40]
        os.makedirs(DATA, exist_ok=True)
        tmp = SUMS + '.tmp'
        json.dump(arr, open(tmp, 'w', encoding='utf-8'), ensure_ascii=False)
        os.replace(tmp, SUMS)


MAX_SPAN_MS = 48 * 3600 * 1000       # 单次总结跨度上限（足够覆盖一整天或跨午夜）
SINGLE_MAX_CHARS = 14000             # 转写不超过这个长度就直接一次总结
CHUNK_CHARS = 9000                   # 长录音分段的每段转写字数
NOTES_MERGE_CHARS = 16000            # 分段纪要合计超过这个长度就先二次合并


def _fmt_tr_line(x):
    return '[%s%s] %s' % (_fmt_hm(x['t']),
                          (' 说话人%d' % (x['spk'] + 1)) if x.get('spk') is not None else '',
                          x['text'])


def _split_transcript(lines):
    """把句子按长度切成若干段，保留每段起止时间，避免超长转写超出模型上下文/被截断。"""
    chunks = []
    cur, cur_len = [], 0
    t0 = t1 = None
    for x in lines:
        txt = (x.get('text') or '').strip()
        if not txt:
            continue
        pre = '[%s%s] ' % (_fmt_hm(x['t']),
                           (' 说话人%d' % (x['spk'] + 1)) if x.get('spk') is not None else '')
        pieces = []
        if len(pre) + len(txt) <= CHUNK_CHARS:
            pieces.append(pre + txt)
        else:
            step = max(1000, CHUNK_CHARS - len(pre))
            for i in range(0, len(txt), step):
                pieces.append(pre + txt[i:i + step])
        for z in pieces:
            if cur and cur_len + len(z) + 1 > CHUNK_CHARS:
                chunks.append({'t0': t0, 't1': t1, 'text': '\n'.join(cur)})
                cur, cur_len = [], 0
                t0 = t1 = None
            if t0 is None:
                t0 = x['t']
            t1 = x['t']
            cur.append(z)
            cur_len += len(z) + 1
    if cur:
        chunks.append({'t0': t0, 't1': t1, 'text': '\n'.join(cur)})
    return chunks


def _add_usage(tot, u):
    if not isinstance(u, dict):
        return
    for k in ('prompt_tokens', 'completion_tokens', 'total_tokens'):
        try:
            tot[k] = int(tot.get(k, 0)) + int(u.get(k, 0) or 0)
        except Exception:
            pass


def _run_calls(jobs, phase, label, max_tokens=1600):
    """并发执行多个 DeepSeek 调用（最多 2 个并行），返回结果列表（与 jobs 顺序一致），并更新进度。"""
    from concurrent.futures import ThreadPoolExecutor, as_completed
    n = len(jobs)
    out = [None] * n
    usage = {}
    done = [0]
    _set_prog(phase=phase, done=0, total=n, summary=label)

    def one(i):
        msgs = jobs[i]
        last_err = None
        for attempt in range(2):
            try:
                txt, u = _call_deepseek(msgs, max_tokens=max_tokens, temperature=0.25)
                return i, txt, u, None
            except Exception as e:
                last_err = e
                if attempt == 0:
                    time.sleep(1.5)
        return i, None, None, last_err

    with ThreadPoolExecutor(max_workers=2) as ex:
        futs = [ex.submit(one, i) for i in range(n)]
        for fut in as_completed(futs):
            i, txt, u, err = fut.result()
            if err is not None:
                raise err
            out[i] = txt
            _add_usage(usage, u)
            done[0] += 1
            _set_prog(done=done[0], total=n)
    return out, usage


def _notes_jobs(chunks, header):
    jobs = []
    n = len(chunks)
    for i, c in enumerate(chunks):
        ctx = '（第 %d/%d 段，约 %s–%s）' % (i + 1, n, _fmt_hm(c['t0']), _fmt_hm(c['t1']))
        user = ('%s\n以下是行程录音的转写片段%s。请把它整理成高密度的中文要点笔记，按时间顺序分点，每点以 HH:MM 开头：\n'
                '- 只写转写里明确出现的事实，不编造、不评价；\n'
                '- 保留人名、地点、数字、金额、日期、约定、结论、待办、重要原话等具体信息；\n'
                '- 转写里的同音错字结合上下文纠正（如 待机、蓝牙、接收端、发送端、WiFi、无线调试、ADB、定位、轨迹等）；\n'
                '- 不要开场白，直接给要点，控制在约 900 字以内。\n\n%s') % (header, ctx, c['text'])
        jobs.append([
            {'role': 'system', 'content': '你是用户私人行程录音的整理助手。只根据给定的转写整理要点，不编造事实，不遗漏具体信息。'},
            {'role': 'user', 'content': user},
        ])
    return jobs


def _merge_jobs(blocks):
    jobs = []
    n = len(blocks)
    for i, grp in enumerate(blocks):
        text = '\n\n'.join(grp)
        user = ('以下是同一段时间内连续的几份录音要点笔记（第 %d/%d 组）。请把它们合并、去重并保持时间顺序，'
                '保留所有人名、地点、数字、金额、约定、待办和重要原话，不要编造、不要评价，控制在约 1200 字以内，直接给要点：\n\n%s') % (i + 1, n, text)
        jobs.append([
            {'role': 'system', 'content': '你是用户私人行程录音的整理助手。只合并给定笔记，保留具体信息，不编造事实。'},
            {'role': 'user', 'content': user},
        ])
    return jobs


def _final_summary(header, body, chunked, loc, usage_total):
    loc_txt = ''
    if loc:
        rows = []
        for t, lat, lon, acc, addr in loc[:80]:
            if addr:
                rows.append('- %s  %s（±%sm）' % (_fmt_hm(t), addr, acc))
            else:
                rows.append('- %s  坐标 %.4f,%.4f（±%sm，未解析出地址）' % (_fmt_hm(t), lat, lon, acc))
        loc_txt = '\n\n位置记录（来自手表/手机 GPS）：\n' + '\n'.join(rows)
    if chunked:
        lead = '以下是这段时间录音的分段纪要和位置记录（长录音分段整理，按时间顺序；内容可能有压缩，请以纪要中的事实为准）：'
    else:
        lead = ('以下是这段时间的录音转写（语音识别结果，可能有同音字/错别字，请结合上下文理解，不要编造未出现的信息）。'
                '注意：这是手表麦克风远场录音，声音小、距离远，识别准确率有限；很多时段几乎没有有效内容。'
                '转写里偶尔出现的“请不吝点赞 订阅 转发 打赏支持明镜与点点栏目”“谢谢观看”等是识别幻听噪声，不是真实对话，请忽略。')
    user = ('%s\n%s\n\n%s%s\n\n'
            '请把这段时间的记录整理成一份清晰、有信息量的简体中文 Markdown 总结，方便我以后回顾。严格按以下结构输出：\n'
            '## 一句话概览\n'
            '（2～3 句话：这段时间主要在做什么、在哪里、涉及哪些人或主题、最重要的结果/结论。地点只能来自位置记录里的地址或转写里明确说到的内容；位置记录里没有具体地址时不要猜地名。）\n'
            '## 关键要点\n'
            '- 按主题归纳 3～6 条（每条先给结论或信息，再补必要细节；保留具体的名称、数字、时间、约定、金额等）\n'
            '## 时间线\n'
            '- HH:MM–HH:MM｜地点/场景（未提及就省略）｜人物（只在转写里明确出现姓名时写）｜做了什么/聊了什么（按时间顺序，尽量具体）\n'
            '## 待办与提醒\n'
            '- 需要我后续跟进的事项（带上时间、地点或触发条件）；没有就写“无”\n'
            '## 值得记下的细节\n'
            '- 重要原话、数字、日期、地址、链接、决定、约定等（没有就省略这一节）\n'
            '## 不确定之处\n'
            '- 转写模糊或依据不足的地方（没有就省略这一节）\n\n'
            '（说明：转写里的“说话人N”是按声音自动区分的不同说话人，可能有误，只在明确时参考。）\n'
            '常见词提示：转写里可能是同音错字，遇到时请结合上下文纠正：行程记录、录音、同步、接收端、发送端、待机、授权执行、eSIM、蓝牙、WiFi、无线调试、ADB、轨迹、定位、波形、兜底定位、DeepSeek、高德、分段录音。\n\n'
            '写作要求：\n'
            '1. 简洁具体，条理清楚，不要大段复述原话；\n'
            '2. 只依据给出的转写和位置记录，不编造事实；不确定的内容用“可能”并说明；\n'
            '3. 转写明显是同音错字时按上下文纠正，但不要补充没出现过的信息；\n'
            '4. 如果有效内容确实很少，就如实简短说明，不要凑字数或重复；\n'
            '5. 不要脑补场景、人数、人物或因果关系：转写没提到地点/人物/场景时，时间线里写“未提及”或直接省略；不要因为一段录音持续很久就写成“多人闲聊/在室内”；\n'
            '6. 时间线只列确实识别出内容的时段，不要把零散几句话合并成覆盖几个小时的一条；没内容的时段直接跳过，可在概览里说明“大部分时段没有识别到有效对话”；\n'
            '7. 转写里的站名、人名、店名等专有名词很可能是同音错字：不确定时保留原样并标注“（转写如此，可能有误）”，不要把它们当作确定事实反复引用或自行改写；\n'
            '8. 不要在总结里写经纬度；位置只引用位置记录给出的地址（或转写里明确说的地名）；\n'
            '9. 时间线和正文里不要写“说话人N”“说话人1、2、3”这类自动编号（说话人分离经常不准，编号没有意义），只有转写里明确出现姓名时才写人名。') % (header, lead, body, loc_txt)
    calls = [[
        {'role': 'system', 'content': '你是用户的私人行程与录音总结助手。你只根据给出的转写和位置记录总结，绝不编造事实；对不确定的地方用“可能”并说明依据不足；没有内容的章节可写“无”或省略。'},
        {'role': 'user', 'content': user},
    ]]
    out, usage = _run_calls(calls, 'summarizing', '汇总', max_tokens=2400)
    _add_usage(usage_total, usage)
    return out[0].strip()


def _run_summarize_locked(from_ms, to_ms):
    """已持有 _sum_lock 的总结流程（同步和后台线程共用）；结束时释放锁。"""
    try:
        _set_prog(running=True, phase='transcribing', done=0, total=0, summary='')
        lines, used = build_transcript(from_ms, to_ms)
        if not used:
            res = {'ok': False, 'err': '这段时间内没有找到录音'}
            with _state_lock:
                _last_result.clear(); _last_result.update({'ok': False, 'from': int(from_ms), 'to': int(to_ms), 'err': res['err']})
            return res
        # 顺手把完整转写存好，「完整内容」不用再等第二次重建
        try:
            save_fulltext(from_ms, to_ms, lines, used)
        except Exception:
            pass
        usage_total = {}
        if not lines:
            summary = '这段时间内没有识别到说话内容（可能没有声音，或只有环境噪音）。'
        else:
            _set_prog(phase='summarizing', done=0, total=0, summary='')
            header = '时间范围：%s – %s' % (_fmt_ymdhm(from_ms), _fmt_hm(to_ms))
            loc = _lookup_locations(from_ms, to_ms)
            chunks = _split_transcript(lines)
            if sum(len(c['text']) for c in chunks) <= SINGLE_MAX_CHARS or len(chunks) <= 1:
                body = '\n'.join(_fmt_tr_line(x) for x in lines)
                summary = _final_summary(header, body, False, loc, usage_total)
            else:
                # 长录音：按段提炼纪要 → 必要时多级合并 → 汇总成正式总结
                _set_prog(phase='summarizing', done=0, total=len(chunks), summary='分段提炼')
                notes, u1 = _run_calls(_notes_jobs(chunks, header), 'summarizing', '分段提炼')
                _add_usage(usage_total, u1)
                blocks = ['【%s–%s】\n%s' % (_fmt_hm(chunks[i]['t0']), _fmt_hm(chunks[i]['t1']), (notes[i] or '').strip())
                          for i in range(len(chunks))]
                rounds = 0
                while sum(len(b) for b in blocks) > NOTES_MERGE_CHARS and len(blocks) > 1 and rounds < 3:
                    groups, cur, cur_len = [], [], 0
                    for b in blocks:
                        if cur and cur_len + len(b) + 2 > 12000:
                            groups.append(cur); cur, cur_len = [], 0
                        cur.append(b); cur_len += len(b) + 2
                    if cur:
                        groups.append(cur)
                    multi = [g for g in groups if len(g) > 1]
                    if not multi:
                        break
                    merged, u2 = _run_calls(_merge_jobs(multi), 'merging', '合并分段要点')
                    _add_usage(usage_total, u2)
                    new_blocks = []
                    gi = 0
                    for grp in groups:
                        if len(grp) == 1:
                            new_blocks.append(grp[0])
                        else:
                            new_blocks.append((merged[gi] or '').strip()); gi += 1
                    blocks = new_blocks
                    rounds += 1
                summary = _final_summary(header, '\n\n'.join(blocks), True, loc, usage_total)
        item = {
            'from': int(from_ms), 'to': int(to_ms),
            'created': int(time.time() * 1000),
            'summary': summary, 'segs': used,
            'chars': sum(len(x['text']) for x in lines),
            'usage': usage_total, 'model': DEEPSEEK_MODEL,
        }
        _save_summary(item)
        res = {'ok': True, 'from': item['from'], 'to': item['to'], 'created': item['created'],
               'summary': summary, 'segs': used, 'chars': item['chars'], 'usage': usage_total}
        with _state_lock:
            _last_result.clear(); _last_result.update({'ok': True, 'from': item['from'], 'to': item['to'], 'err': ''})
        return res
    except Exception as e:
        res = {'ok': False, 'err': str(e)}
        with _state_lock:
            _last_result.clear(); _last_result.update({'ok': False, 'from': int(from_ms), 'to': int(to_ms), 'err': res['err']})
        return res
    finally:
        _set_prog(running=False, phase='idle', summary='', done=0, total=0)
        try:
            _sum_lock.release()
        except RuntimeError:
            pass
        global _job_active
        with _state_lock:
            _job_active = False


def _precheck(from_ms, to_ms):
    if not from_ms or not to_ms or to_ms <= from_ms:
        return '时间范围无效：结束时间要晚于开始时间'
    if to_ms - from_ms > MAX_SPAN_MS:
        return '一次最多总结 48 小时，请分几段来'
    segs = [x for x in list_audio() if x['ts'] < to_ms and x['ts'] + x['dur'] * 1000 > from_ms]
    if not segs:
        return '这段时间内没有找到录音'
    return ''


def start_summarize(from_ms, to_ms):
    """在后台开始总结（立即返回），页面通过 /api/summarize/progress 轮询进度，完成后结果在 summaries.json。"""
    global _job_active
    try:
        from_ms, to_ms = int(from_ms), int(to_ms)
    except Exception:
        return {'ok': False, 'err': '时间范围无效'}
    bad = _precheck(from_ms, to_ms)
    if bad:
        return {'ok': False, 'err': bad}
    with _state_lock:
        if _job_active:
            return {'ok': False, 'busy': True, 'err': '正在生成另一段总结，请稍候'}
        _job_active = True
        _last_result.clear(); _last_result.update({'ok': None, 'from': from_ms, 'to': to_ms, 'err': ''})
    try:
        _set_prog(running=True, phase='starting', done=0, total=0, summary='')
        def worker():
            # 锁必须在工作线程里获取/释放（RLock 只认获取它的线程）
            _sum_lock.acquire()
            _run_summarize_locked(from_ms, to_ms)
        t = threading.Thread(target=worker, name='lifelog-summary', daemon=True)
        t.start()
        return {'ok': True, 'started': True, 'from': from_ms, 'to': to_ms}
    except Exception as e:
        with _state_lock:
            _job_active = False
        _set_prog(running=False, phase='idle', summary='', done=0, total=0)
        return {'ok': False, 'err': str(e)}


def summarize(from_ms, to_ms):
    """同步版总结（兼容旧接口）：完成后才返回；新页面用 start_summarize 异步轮询。"""
    global _job_active
    try:
        from_ms, to_ms = int(from_ms), int(to_ms)
    except Exception:
        return {'ok': False, 'err': '时间范围无效'}
    bad = _precheck(from_ms, to_ms)
    if bad:
        return {'ok': False, 'err': bad}
    with _state_lock:
        if _job_active:
            return {'ok': False, 'busy': True, 'err': '正在生成另一段总结，请稍候'}
        _job_active = True
        _last_result.clear(); _last_result.update({'ok': None, 'from': from_ms, 'to': to_ms, 'err': ''})
    if not _sum_lock.acquire(blocking=False):
        with _state_lock:
            _job_active = False
        return {'ok': False, 'busy': True, 'err': '正在生成另一段总结，请稍候'}
    try:
        _set_prog(running=True, phase='starting', done=0, total=0, summary='')
    except Exception as e:
        try: _sum_lock.release()
        except RuntimeError: pass
        with _state_lock:
            _job_active = False
        return {'ok': False, 'err': str(e)}
    return _run_summarize_locked(from_ms, to_ms)
