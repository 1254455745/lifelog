  // 录音库仅为展开的文件创建播放器。同一时刻只有一个音源。
  const waveCache = {};
  let activeAudio = null;
  async function ensureWave(name,local=false){
    const key=(local?'local:':'')+name;
    if(waveCache[key]) return waveCache[key];
    try{
      const d=await request((local?'/api/local-wave':'/api/wave')+'?name='+encodeURIComponent(name),undefined,24000);
      if(!d || !d.ok || !Array.isArray(d.peaks) || !d.peaks.length) return null;
      waveCache[key] = d;
      if(Object.keys(waveCache).length>100)delete waveCache[Object.keys(waveCache)[0]];
      return d;
    }catch(_){ return null; }
  }
  function rr(ctx,x,y,w,h,r){
    r = Math.min(r, w/2, h/2);
    ctx.beginPath();
    ctx.moveTo(x+r,y); ctx.arcTo(x+w,y,x+w,y+h,r); ctx.arcTo(x+w,y+h,x,y+h,r);
    ctx.arcTo(x,y+h,x,y,r); ctx.arcTo(x,y,x+w,y,r); ctx.closePath();
  }
  function chooseTick(dur, W){
    const steps=[5,10,15,30,60,120,180,300,600,900,1800,3600];
    for(const s of steps){ if(s / Math.max(dur,1) * W >= 58) return s; }
    return 7200;
  }
  function drawWave(st, overrideRatio){
    const cv = st.canvas;
    if(!cv || !cv.isConnected) return;
    const rect = cv.getBoundingClientRect();
    if(rect.width < 2) return;
    const W = rect.width, H = rect.height, dpr = window.devicePixelRatio || 1;
    if(cv.width !== Math.round(W*dpr) || cv.height !== Math.round(H*dpr)){
      cv.width = Math.round(W*dpr); cv.height = Math.round(H*dpr);
    }
    const ctx = cv.getContext('2d');
    ctx.setTransform(dpr,0,0,dpr,0,0);
    ctx.clearRect(0,0,W,H);
    const cs = getComputedStyle(document.documentElement);
    const blue = cs.getPropertyValue('--blue').trim();
    const label2 = cs.getPropertyValue('--label2').trim();
    const label3 = cs.getPropertyValue('--label3').trim();
    const dur = st.dur || 1;
    const Htop = 7, Hbot = H - 17, wh = Hbot - Htop;
    let ratio;
    if(overrideRatio != null) ratio = overrideRatio;
    else if(st.pendingSeek != null) ratio = st.pendingSeek / dur;
    else ratio = Math.max(0, Math.min(1, (st.audio.currentTime||0) / dur));
    ratio = Math.max(0, Math.min(1, ratio));
    cv.setAttribute('aria-valuemax',Math.round(dur));
    cv.setAttribute('aria-valuenow',Math.round(ratio*dur));
    cv.setAttribute('aria-valuetext',fmtClock(ratio*dur)+' / '+minutes(dur));
    const px = ratio * W;
    const speech = st.speech || [];
    // 1) 人声/声音活动区间：整块淡蓝底色，未播放也一眼能看到
    for(const sp of speech){
      const x0 = Math.max(0, sp.s / dur * W), x1 = Math.min(W, sp.e / dur * W);
      if(x1 <= x0) continue;
      const bw = Math.max(3, x1 - x0);
      const bx = Math.min(W - bw, x0);
      ctx.fillStyle = blue;
      ctx.globalAlpha = 0.14;
      rr(ctx, bx, Htop, bw, wh, 4); ctx.fill();
      const playedEnd = Math.min(x1, px);
      if(playedEnd > x0){
        ctx.globalAlpha = 0.22;
        rr(ctx, bx, Htop, Math.max(3, playedEnd - x0), wh, 4); ctx.fill();
      }
    }
    ctx.globalAlpha = 1;
    // 2) 时间刻度
    const tstep = chooseTick(dur, W);
    ctx.font = '10px -apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif';
    ctx.textBaseline = 'bottom';
    for(let t = 0; t <= dur + 0.01; t += tstep){
      const x = Math.max(0.5, Math.min(W - 0.5, t / dur * W));
      ctx.strokeStyle = label3; ctx.globalAlpha = 0.16; ctx.lineWidth = 1;
      ctx.beginPath(); ctx.moveTo(x, Htop); ctx.lineTo(x, Hbot); ctx.stroke();
      ctx.globalAlpha = 0.72; ctx.fillStyle = label3;
      const lab = fmtClock(t);
      const tw = ctx.measureText(lab).width;
      const lx = Math.max(1, Math.min(W - tw - 1, x + 3));
      if(t === 0 || lx > 26) ctx.fillText(lab, lx, H - 2);
    }
    ctx.globalAlpha = 1;
    // 3) 音波柱：人声区间内用蓝色亮柱，其余为灰色
    if(st.peaks && st.peaks.length){
      const n = st.peaks.length, step = W / n;
      const lw = Math.max(1.2, Math.min(3.0, step * 0.62));
      const mid = Htop + wh/2;
      ctx.lineCap = 'round';
      let si = 0;
      for(let i=0;i<n;i++){
        const tm = (i + 0.5) / n * dur;
        while(si < speech.length && speech[si].e < tm) si++;
        const inSp = si < speech.length && speech[si].s <= tm && speech[si].e >= tm;
        const x = (i + 0.5) * step;
        const amp = Math.max(0.04, st.peaks[i]);
        const h = Math.max(1.5, amp * (wh - 4));
        const played = x <= px + 0.01;
        if(inSp){
          ctx.strokeStyle = blue;
          ctx.globalAlpha = played ? 1 : 0.78;
        } else {
          ctx.strokeStyle = played ? label2 : label3;
          ctx.globalAlpha = played ? 0.75 : 0.4;
        }
        ctx.lineWidth = lw;
        ctx.beginPath();
        ctx.moveTo(x, mid - h/2);
        ctx.lineTo(x, mid + h/2);
        ctx.stroke();
      }
      ctx.globalAlpha = 1;
    } else {
      const y = Htop + wh/2, h = 6;
      ctx.fillStyle = label2; ctx.globalAlpha = 0.32;
      rr(ctx, 3, y-h/2, W-6, h, h/2); ctx.fill();
      ctx.fillStyle = blue; ctx.globalAlpha = 1;
      if(px > 3){ rr(ctx, 3, y-h/2, Math.max(h, Math.min(W-6, px-3)), h, h/2); ctx.fill(); }
    }
    // 4) 播放指针
    if(px > 0.5 && px < W - 0.5){
      ctx.globalAlpha = 0.95; ctx.strokeStyle = blue; ctx.lineWidth = 1.4;
      ctx.beginPath(); ctx.moveTo(px, Htop - 2); ctx.lineTo(px, Hbot + 2); ctx.stroke();
      ctx.beginPath(); ctx.arc(px, Htop, 3, 0, Math.PI*2); ctx.fillStyle = blue; ctx.fill();
      ctx.globalAlpha = 1;
    } else if(px <= 0.5){
      ctx.globalAlpha = 0.85; ctx.strokeStyle = blue; ctx.lineWidth = 1.4;
      ctx.beginPath(); ctx.moveTo(1, Htop - 2); ctx.lineTo(1, Hbot + 2); ctx.stroke();
      ctx.globalAlpha = 1;
    }
  }
  function playerLoop(st){
    if(!st.audio || st.audio.paused || !st.audio.isConnected) return;
    if(!st.dragging){
      if(st.pendingSeek == null) st.cur.textContent = fmtClock(st.audio.currentTime||0);
      drawWave(st);
      syncTr(st);
    }
    st.raf = requestAnimationFrame(()=>playerLoop(st));
  }
  const trCache = {};
  function loadTranscript(name){
    const cur = trCache[name];
    if(cur && cur.loading) return cur.promise;
    if(cur && !cur.err) return Promise.resolve(cur);
    const rec = {loading:true};
    rec.promise = (async()=>{
      try{
        const r = await fetch('/api/transcript?name='+encodeURIComponent(name), {cache:'no-store'});
        const d = await r.json();
        if(!d || !d.ok) throw new Error((d && d.err) || '转写失败');
        const clip=day?.segs.find(s=>s.name===name);
        if(clip&&clip.lines==null){
          clip.lines=d.segments?.length||0;
          if(curTab==='seg'&&!(libFilter==='pending'&&openSeg===name))renderSegs();
        }
        trCache[name] = {loading:false, segments:d.segments||[], speech:d.speech||[], model:d.model||''};
      }catch(e){
        trCache[name] = {loading:false, err:String((e && e.message) || e)};
      }
      return trCache[name];
    })();
    trCache[name] = rec;
    return rec.promise;
  }
  function updateSpeechSum(st){
    if(!st.spSum) return;
    const sp = st.speech || [];
    if(!sp.length){ st.spSum.textContent = st.waveLoaded ? '未识别到说话内容' : ''; return; }
    const secs = sp.reduce((a,x)=>a + Math.max(0, x.e - x.s), 0);
    st.spSum.textContent = '有文字的说话区间约 '+Math.max(1, Math.round(secs))+' 秒 · '+sp.length+' 段';
  }
  function spkChipHtml(code, name){
    if(!name) return '';
    const cls = code === 'me' ? 'me' : (code && code[0] === 'o' ? 'o' : 'unk');
    return '<span class="spkchip '+cls+'">'+escHtml(name)+'</span> ';
  }
  function renderTranscript(st, res){
    const list = st.trList, meta = st.trMeta;
    if(!list) return;
    if(res.err){
      if(meta) meta.textContent = '加载失败';
      list.innerHTML = '<div class="tr-empty">文字稿加载失败：'+escHtml(res.err)+' <button type="button" class="tr-retry">重试</button></div>';
      return;
    }
    st.tr = res.segments || [];
    st.t0 = res.ts || st.t0 || 0;
    st.trIdx = -1;
    if(!st.tr.length){
      if(meta) meta.textContent = '没有识别到文字';
      list.innerHTML = '<div class="tr-empty">未识别出文字，仍可点击波形回听原声。</div>';
      return;
    }
    const mdl = /large-v3/i.test(res.model||'') ? 'large-v3' : ((res.model||'').includes('turbo') ? 'turbo' : '');
    if(meta) meta.textContent = st.tr.length+' 句'+(mdl ? ' · '+mdl+' 模型' : '')+'';
    list.innerHTML = st.tr.map((x,i)=>{
      const at = (x.t != null) ? x.t : (st.t0 + x.s * 1000);
      const spk = (x.spkName) ? spkChipHtml(x.spk, x.spkName) : '';
      return '<button class="tr-seg" data-i="'+i+'" data-s="'+x.s+'" data-e="'+x.e+'">'+
        '<span class="tr-t">'+hms(at)+'</span>'+
        '<span class="tr-x">'+spk+escHtml(x.text)+'</span></button>';
    }).join('');
  }
  function syncTr(st, force){
    if(!st.tr || !st.tr.length || !st.trList) return;
    const t = (st.pendingSeek != null) ? st.pendingSeek : (st.audio.currentTime || 0);
    let idx = -1;
    for(let i=0;i<st.tr.length;i++){
      const x = st.tr[i];
      if(t >= x.s - 0.25 && t < x.e + 0.3){ idx = i; break; }
    }
    if(idx < 0){
      let best = 1e9;
      for(let i=0;i<st.tr.length;i++){
        const x = st.tr[i];
        const d = t < x.s ? x.s - t : (t > x.e ? t - x.e : 0);
        if(d < best && d < 8){ best = d; idx = i; }
      }
    }
    if(idx === st.trIdx && !force) return;
    st.trIdx = idx;
    st.trList.querySelectorAll('.tr-seg.on').forEach(el=>el.classList.remove('on'));
    if(idx >= 0){
      const row = st.trList.querySelector('.tr-seg[data-i="'+idx+'"]');
      if(row){
        row.classList.add('on');
        if(st._playing){
          const rr2 = row.getBoundingClientRect(), lr = st.trList.getBoundingClientRect();
          if(rr2.top < lr.top + 6 || rr2.bottom > lr.bottom - 6){
            st.trList.scrollTo({top: st.trList.scrollTop + (rr2.top - lr.top) - st.trList.clientHeight/2 + rr2.height/2, behavior:'smooth'});
          }
        }
      }
    }
  }
  function setupPlayer(item){
    const player = item.querySelector('.player');
    if(!player) return;
    const name = item.getAttribute('data-name');
    const audio = item.querySelector('audio');
    const canvas = player.querySelector('canvas');
    const pp = player.querySelector('.pp');
    const cur = player.querySelector('.cur');
    const tot = player.querySelector('.tot');
    const durAttr = parseFloat(item.getAttribute('data-dur')) || 0;
    const st = { audio, canvas, pp, cur, tot, name, t0:Number(item.dataset.ts), peaks:null, speech:[], dur:durAttr, dragging:false, raf:0,
      pendingSeek:null, pendingPlay:false, tr:null, trIdx:-1, _playing:false, waveLoaded:false,
      trList: item.querySelector('[data-tr-list]'), trMeta: item.querySelector('[data-tr-meta]'), spSum: item.querySelector('[data-speech-sum]') };
    item._st = st;
    if(activeAudio && activeAudio !== audio){ try{ activeAudio.pause(); }catch(_){} }
    activeAudio = audio;
    const syncPP = ()=>{
      if(item._st!==st)return;
      for(const btn of [pp,item.querySelector('[data-quick]')]){
        btn.innerHTML=audio.paused ? PLAY_SVG : PAUSE_SVG;
        btn.setAttribute('aria-label',(audio.paused?'播放':'暂停')+' '+hms(st.t0)+' 的录音');
      }
    };
    audio.addEventListener('error',()=>{if(item._st===st&&audio.getAttribute('src')){st.pendingPlay=false;toast('录音暂时无法播放，请检查文件或 Mac 连接')}});
    canvas.addEventListener('keydown',ev=>{
      if(['ArrowLeft','ArrowRight'].includes(ev.key)){ev.preventDefault();st.seekTo((audio.currentTime||0)+(ev.key==='ArrowLeft'?-3:3),!audio.paused)}
      if(ev.key===' '){ev.preventDefault();pp.click()}
    });
    const playNow=()=>{
      if(item._st!==st||curTab!=='seg'||pausedApp)return;
      const p=audio.play();
      if(p?.catch)p.catch(e=>{
        if(item._st!==st||curTab!=='seg'||e.name==='AbortError')return;
        toast(e.name==='NotAllowedError'?'轻点播放继续回听':'录音暂时无法播放，请检查文件或 Mac 连接');
      });
    };
    syncPP();
    if(isFinite(audio.duration) && audio.duration > 0){ st.dur = audio.duration; tot.textContent = minutes(st.dur); }
    st.seekTo = function(t, play){
      t = Math.max(0, Math.min(st.dur || 1e9, t || 0));
      cur.textContent = fmtClock(t);
      if(audio.readyState >= 1){
        try{ audio.currentTime = t; st.pendingSeek = null; st.pendingPlay = false; }catch(_){ st.pendingSeek = t; }
        if(play){ playNow(); }
      } else {
        st.pendingSeek = t; st.pendingPlay = !!play;
        try{ audio.load(); }catch(_){}
      }
      drawWave(st, t / (st.dur || 1));
      syncTr(st, true);
    };
    audio.addEventListener('play', ()=>{ if(curTab!=='seg'||item._st!==st||pausedApp){audio.pause();return} st._playing = true; syncPP(); syncTr(st, true); if(!st.raf) playerLoop(st); });
    audio.addEventListener('pause', ()=>{ st._playing = false; syncPP(); if(st.raf){ cancelAnimationFrame(st.raf); st.raf=0; } drawWave(st); });
    audio.addEventListener('ended', ()=>{ st._playing = false; syncPP(); drawWave(st); });
    audio.addEventListener('loadedmetadata', ()=>{
      if(isFinite(audio.duration) && audio.duration > 0){ st.dur = audio.duration; tot.textContent = minutes(st.dur); }
      if(st.pendingSeek != null){
        const t = st.pendingSeek; st.pendingSeek = null;
        try{ audio.currentTime = t; }catch(_){}
        drawWave(st, t / (st.dur || 1)); syncTr(st, true);
      }
      if(st.pendingPlay&&item._st===st&&curTab==='seg'){ st.pendingPlay = false; playNow(); }
      drawWave(st);
    });
    audio.addEventListener('timeupdate', ()=>{
      if(st.dragging) return;
      if(st.pendingSeek == null) st.cur.textContent = fmtClock(audio.currentTime||0);
      drawWave(st);
      syncTr(st);
    });
    pp.addEventListener('click', e=>{
      e.stopPropagation(); e.preventDefault();
      if(audio.paused){
        playNow();
      } else audio.pause();
    });
    const loadWave=(local=false)=>ensureWave(name,local).then(w=>{
      if(item._st!==st||!item.isConnected||local===st.canAnalyze)return;
      st.waveLoaded = true;
      if(w){ st.peaks = w.peaks; if(Array.isArray(w.speech) && w.speech.length) st.speech = w.speech; if(!st.dur && w.dur) st.dur = w.dur; }
      updateSpeechSum(st);drawWave(st);
    });
    const ratioAt = ev=>{
      const r = canvas.getBoundingClientRect();
      return Math.max(0, Math.min(1, (ev.clientX - r.left) / Math.max(1, r.width)));
    };
    let dragRatio = 0;
    canvas.addEventListener('pointerdown', ev=>{
      ev.preventDefault(); ev.stopPropagation();
      st.dragging = true; dragRatio = ratioAt(ev);
      try{ canvas.setPointerCapture(ev.pointerId); }catch(_){}
      cur.textContent = fmtClock(dragRatio * st.dur);
      drawWave(st, dragRatio);
    });
    canvas.addEventListener('pointermove', ev=>{
      if(!st.dragging) return;
      ev.preventDefault();
      dragRatio = ratioAt(ev);
      cur.textContent = fmtClock(dragRatio * st.dur);
      drawWave(st, dragRatio);
    });
    const endDrag = ev=>{
      if(!st.dragging) return;
      st.dragging = false;
      if(ev && ev.clientX != null){ dragRatio = ratioAt(ev); }
      const t = dragRatio * st.dur;
      const wasPlaying = !audio.paused;
      st.seekTo(t, wasPlaying);
      drawWave(st, dragRatio);
    };
    canvas.addEventListener('pointerup', endDrag);
    canvas.addEventListener('pointercancel', ()=>{ st.dragging = false; drawWave(st); });
    // 文稿：点击句子跳转播放；加载失败可重试
    const loadTr = ()=>{
      if(st.trList) st.trList.innerHTML = '<div class="tr-load"><i class="sum-spin"></i>正在读取文字稿…</div>';
      if(st.trMeta) st.trMeta.textContent = '加载中…';
      loadTranscript(name).then(res=>{
        if(!item.isConnected||item._st!==st||!st.canAnalyze)return;
        if(res.speech && res.speech.length){
          st.speech = res.speech; st.waveLoaded = true; updateSpeechSum(st); drawWave(st);
        }
        renderTranscript(st, res);
        syncTr(st, true);
      });
    };
    if(st.trList) st.trList.addEventListener('click', ev=>{
      const rt = ev.target.closest('.tr-retry');
      if(rt){ delete trCache[name]; loadTr(); return; }
      const row = ev.target.closest('.tr-seg');
      if(!row) return;
      const s = parseFloat(row.getAttribute('data-s'));
      if(isFinite(s)) st.seekTo(s, true);
    });
    st.analysis=available=>{
      if(st.canAnalyze===available&&st.wasLocal===phoneLocal())return;
      st.wasLocal=phoneLocal();
      st.canAnalyze=available;
      if(available){loadWave();loadTr()}
      else{
        if(phoneHost())loadWave(true);
        st.trMeta.textContent=phoneLocal()?'Mac 未连接':'仅保存在手机';
        st.trList.innerHTML='<div class="tr-empty">'+(phoneLocal()?'连接 Mac 后可查看文字稿。':'将录音补传到 Mac 后可转写。')+' <button class="link" data-panel="devices">设备与同步</button></div>';
      }
    };
    st.analysis(canAnalyze(day?.segs.find(c=>c.name===name)));
    requestAnimationFrame(()=>drawWave(st));
  }
  const sendingSegs=new Set();
  let libFilter='all',libLimit=24,oldFirst=prefs.get('oldFirst')==='1';
  function stopSingle(){
    document.querySelectorAll('#segList .seg-item.open').forEach(item=>{
      if(item._st)item._st.pendingPlay=false;
      item.querySelector('audio')?.pause();
    });
    if(activeAudio)activeAudio.pause();
  }
  function resetLibrary(){
    stopSingle();activeAudio=null;openSeg=null;segKey='';libLimit=24;libFilter='all';
    $('segList').innerHTML='<div class="skeleton"></div>';
    $('segTotal').textContent='';
  }
  function redrawPlayer(){
    const el=$('segList').querySelector('.seg-item.open');
    if(el?._st)drawWave(el._st);
  }
  function fileTag(s){
    if(s.has_mac&&s.has_phone)return 'Mac · 手机';
    if(s.has_mac)return 'Mac';
    if(s.has_phone)return '手机';
    return '本机';
  }
  function updateSegFlags(){
    if(!day||curTab!=='seg')return;
    const mac=S?.host==='mac',queued=new Set(S?.queue||[]),fresh=new Map(dataFor(selected).map(s=>[s.name,s]));
    const clips=new Map(day.segs.map(s=>[s.name,s]));
    for(const el of $('segList').querySelectorAll('.seg-item')){
      const nm=el.dataset.name,x=clips.get(nm);if(!x)continue;
      const s=phoneHost()?x:fresh.get(nm)||x;
      const wh=el.querySelector('.where');
      if(wh&&wh.textContent!==fileTag(s))wh.textContent=fileTag(s);
      const site=el.querySelector('.file-site'),label=' · '+fileTag(s);
      if(site&&site.textContent!==label)site.textContent=label;
      el._st?.analysis?.(canAnalyze(s));
      const sb=el.querySelector('[data-send]');
      if(!sb)continue;
      sb.hidden=!mac||s.has_phone||S.readOnly;
      if(s.has_phone)sendingSegs.delete(nm);
      const sent=queued.has(nm)||sendingSegs.has(nm);
      sb.disabled=sent;
      sb.textContent=sent?'等待手机接收…':'传到手机';
      el.querySelector('[data-reveal]').hidden=!mac||S.readOnly;
      el.querySelector('[data-del]').hidden=!!S.readOnly||(!mac&&!s.has_phone);
      for(const action of el.querySelectorAll('[data-work],[data-sumseg]'))action.disabled=!canAnalyze(s);
    }
  }
  function segDetail(s){
    return '<div class="detail-top"><span>'+hms(s.ts)+' – '+hms(s.ts+Math.round(s.dur)*1000)+' · '+fileSize(s.size)+'</span>'+
      '<button class="link" data-work="'+s.name+'">'+icon('studio',16)+' 工作台回听</button></div>'+
      '<div class="player"><button class="pp" type="button" aria-label="播放">'+PLAY_SVG+'</button>'+
        '<div class="wave-wrap"><canvas class="wave" tabindex="0" role="slider" aria-label="原始录音进度" aria-valuemin="0" aria-valuemax="'+Math.round(s.dur)+'" aria-valuenow="0"></canvas>'+
        '<div class="ptime"><span class="cur">0:00</span><span class="tot">'+minutes(s.dur)+'</span></div></div></div>'+
      '<audio preload="metadata" src="/audio/'+s.name+'"></audio>'+
      '<div class="tr-panel"><div class="tr-head"><b>文字稿</b><span data-tr-meta>加载中…</span></div>'+
      '<div class="tr-list" data-tr-list><div class="tr-load">正在读取文字稿…</div></div></div>'+
      '<div class="seg-actions">'+
        '<a class="seg-act" href="/audio/'+s.name+'" download="'+s.name+'">'+icon('download',16)+(phoneHost()&&window.AndroidHost?.saveRecording?'另存到手机':'下载')+'</a>'+
        '<button class="seg-act" data-send="'+s.name+'">传到手机</button>'+
        '<button class="seg-act" data-reveal="'+s.name+'">'+icon('folder',16)+'在访达中显示</button>'+
        '<button class="seg-act" data-sumseg="'+s.name+'">'+icon('sum',16)+'总结这段</button>'+
        '<button class="seg-act danger" data-del="'+s.name+'" title="删除录音">'+icon('trash',16)+'删除</button></div>';
  }
  function openItem(el,s,off=null,play=false,scroll=false){
    const current=$('segList').querySelector('.seg-item.open');
    if(current!==el){
      collapseItem(current);
      el.classList.add('open');openSeg=s.name;
      const detail=el.querySelector('.seg-detail');detail.innerHTML=segDetail(s);
      el.querySelector('.seg').setAttribute('aria-expanded','true');
      setupPlayer(el);updateSegFlags();
    }
    if(off!=null)el._st?.seekTo(off,play);
    if(scroll)requestAnimationFrame(()=>{
      if(!el.isConnected||curTab!=='seg')return;
      const b=el.getBoundingClientRect(),head=document.querySelector('.nav').offsetHeight;
      if(b.top<head||b.bottom>innerHeight-(innerWidth<960?70:10))el.scrollIntoView({block:'start',behavior:preferScroll()});
    });
  }
  function collapseItem(el){
    if(!el)return;
    if(el._st){
      el._st.pendingPlay=false;el._st._playing=false;cancelAnimationFrame(el._st.raf);
      const quick=el.querySelector('[data-quick]');quick.innerHTML=PLAY_SVG;
      quick.setAttribute('aria-label','播放 '+hms(+el.dataset.ts)+' 的录音');
    }
    const audio=el.querySelector('audio');
    if(audio){audio.pause();audio.removeAttribute('src');audio.load();if(activeAudio===audio)activeAudio=null}
    el.classList.remove('open');el.querySelector('.seg').setAttribute('aria-expanded','false');
    el.querySelector('.seg-detail').replaceChildren();el._st=null;openSeg=null;
    if(libFilter==='pending'&&day?.segs.find(c=>c.name===el.dataset.name)?.lines!=null)queueMicrotask(renderSegs);
  }
  function orderedClips(){
    const clips=(day?.segs||[]).filter(s=>libFilter==='all'||(libFilter==='text'?s.lines>0:libFilter==='pending'?s.lines==null:s.lines===0));
    return oldFirst?clips:clips.reverse();
  }
  function renderSegs(){
    if(!day||curTab!=='seg')return;
    const clips=orderedClips(),container=$('segList');
    const allowed=clips.findIndex(s=>s.name===openSeg);
    if(allowed>=libLimit)libLimit=Math.ceil((allowed+1)/24)*24;
    const visible=clips.slice(0,libLimit);
    const key=[selected,libFilter,libLimit,oldFirst,clips.length,...visible.map(c=>[c.name,c.size,c.dur,c.lines,c.has_mac,c.has_phone,c.thumb?.length].join(':'))].join('|');
    if(key===segKey){updateSegFlags();return}
    segKey=key;
    $('segTotal').textContent=clips.length+' 段 · '+longTime(sumDur(clips));
    document.querySelectorAll('[data-filter]').forEach(b=>{const on=b.dataset.filter===libFilter;b.classList.toggle('on',on);b.setAttribute('aria-pressed',on)});
    $('segOrder').querySelector('span').textContent=oldFirst?'最早在前':'最新在前';
    const old=container.querySelector('.seg-item.open');
    if(allowed<0&&old)collapseItem(old);
    if(!visible.length){
      container.innerHTML=day.segs.length?stateBlock('filter','没有符合条件的录音','','allFiles','查看全部录音'):emptyAudio();return;
    }
    // 新录音到达时只增删相应行，正在播放的元素留在文档树中。
    const existing=new Map(Array.from(container.querySelectorAll('.seg-item')).map(x=>[x.dataset.name,x]));
    for(const el of Array.from(container.children))if(!el.classList.contains('seg-item'))el.remove();
    const wanted=new Set(visible.map(c=>c.name));
    for(const [n,el] of existing)if(!wanted.has(n))el.remove();
    let next=container.firstElementChild;
    for(const s of visible){
      let el=existing.get(s.name);
      if(!el){
        el=document.createElement('article');el.className='seg-item';el.dataset.name=s.name;
        el.innerHTML='<button class="mini-play" data-quick aria-label="播放 '+hms(s.ts)+' 的录音">'+icon('play',18)+'</button>'+
          '<button class="seg" aria-expanded="false"></button><div class="seg-detail"></div>';
      }
      const sig=[s.lines,s.dur,s.size,s.has_mac,s.has_phone,s.thumb?.length].join('|');
      if(el.dataset.info!==sig){
        el.dataset.info=sig;el.dataset.ts=s.ts;el.dataset.dur=s.dur;
        el.querySelector('.seg').innerHTML='<span class="file-name"><b>'+hms(s.ts)+'<span class="end-clock"> – '+hms(s.ts+Math.round(s.dur)*1000)+'</span></b><small>'+fileSize(s.size)+'<span class="file-site"> · '+fileTag(s)+'</span></small></span>'+
          '<span class="bar-chart">'+thumbHTML(s)+'</span><span class="line-count">'+lineCount(s)+'</span><span class="where">'+fileTag(s)+'</span>'+
          '<span class="file-duration">'+minutes(s.dur)+'</span>'+icon('down',17);
      }
      if(el!==next)container.insertBefore(el,next);
      next=el.nextElementSibling;
    }
    if(clips.length>libLimit)container.insertAdjacentHTML('beforeend','<button id="btnSegMore">再显示 '+Math.min(24,clips.length-libLimit)+' 段 · 还剩 '+(clips.length-libLimit)+' 段</button>');
    updateSegFlags();
  }
  function openSegAt(name,off=0,play=true){
    const s=day?.segs.find(x=>x.name===name);
    if(!s){toast('找不到对应录音，请刷新或检查设备连接');return}
    libFilter='all';
    const idx=orderedClips().findIndex(x=>x.name===name);
    libLimit=Math.max(libLimit,idx+1);
    showTab('seg');
    const el=$('segList').querySelector('.seg-item[data-name="'+s.name+'"]');
    if(el)openItem(el,s,off,play,true);
  }
  function changeFilter(f){
    if(f===libFilter)return;
    libFilter=f;libLimit=24;renderSegs();
  }
  $('segFilters').addEventListener('click',ev=>{const b=ev.target.closest('[data-filter]');if(b)changeFilter(b.dataset.filter)});
  $('segOrder').addEventListener('click',()=>{oldFirst=!oldFirst;prefs.set('oldFirst',oldFirst?1:0);renderSegs()});
  $('segList').addEventListener('click',async e=>{
    if(e.target.closest('#btnSegMore')){libLimit+=24;renderSegs();return}
    const sendBtn = e.target.closest('[data-send]');
    if(sendBtn){
      e.stopPropagation();
      if(sendBtn.disabled) return;
      const name = sendBtn.getAttribute('data-send');
      sendingSegs.add(name);
      sendBtn.disabled = true; sendBtn.textContent = '传到手机中…';
      try{
        const r = await fetch('/api/phone/send?name='+encodeURIComponent(name), {method:'POST'});
        const d = await r.json();
        if(!d.ok) throw new Error(d.err || '发送失败');
        toast(d.phone ? '已发给手机，马上就好' : '已记下，手机打开 App 后会自动收到');
        await load();
      }catch(err){
        sendingSegs.delete(name);
        sendBtn.disabled = false; sendBtn.textContent = '传到手机';
        toast(String((err && err.message) || '发送失败，请重试'));
      }
      return;
    }
    const revBtn = e.target.closest('[data-reveal]');
    if(revBtn){
      e.stopPropagation();
      try{
        const r = await fetch('/api/reveal?name='+encodeURIComponent(revBtn.getAttribute('data-reveal')), {method:'POST'});
        const d = await r.json();
        if(!d.ok) throw new Error();
        toast('已在电脑上打开文件所在位置');
      }catch(_){ toast('打开位置失败，请重试'); }
      return;
    }
    const item=e.target.closest('.seg-item');if(!item)return;
    const s=day?.segs.find(c=>c.name===item.dataset.name);if(!s)return;
    if(e.target.closest('a[download]')&&phoneHost()&&window.AndroidHost?.saveRecording){
      e.preventDefault();
      try{window.AndroidHost.saveRecording(s.name)}catch(_){toast('暂时无法保存，请重试')}
      return;
    }
    const del=e.target.closest('[data-del]');
    if(del){
      const source=S.host==='mac'?'Mac':'手机';
      const keep=s.has_phone&&s.has_mac?(source==='手机'?'Mac':'手机'):'';
      if(!await confirmAction('从'+source+'删除这段录音？',dayText(selected)+' '+hms(s.ts)+' 的录音将从'+source+'删除。'+(keep?keep+'上的副本将保留。':'删除后无法恢复。'),'删除录音',true))return;
      del.disabled=true;
      try{
        const r=await fetch('/api/audio/'+encodeURIComponent(s.name),{method:'DELETE'});
        const d=await r.json();if(!d.ok)throw new Error('录音未删除，请刷新后重试');
        collapseItem(item);delete trCache[s.name];delete waveCache[s.name];delete waveCache['local:'+s.name];
        resetStudio();segKey='';toast('已从'+source+'删除录音');await load(true);
      }catch(err){del.disabled=false;toast(textOf(err))}
      return;
    }
    if(e.target.closest('[data-work]')){
      const pos=item._st?.audio?.currentTime||0;openStudioAt(s.ts+pos*1000,s.name);return;
    }
    if(e.target.closest('[data-sumseg]')){setRange('custom',s.ts,Math.round(s.ts+s.dur*1000));showTab('sum');focusGenerator();return}
    if(e.target.closest('.seg-detail'))return;
    if(e.target.closest('[data-quick]')){
      if(item._st)item.querySelector('.pp').click();
      else openItem(item,s,0,true,true);
    }else if(item._st)collapseItem(item);
    else openItem(item,s,null,false,true);
  });
