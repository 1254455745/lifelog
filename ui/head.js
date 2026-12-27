  const $ = id => document.getElementById(id);
  let S = null, offset = 0, pending = null, pendingUntil = 0, busy = false;
  let segKey = '', openSeg = null;
  let sumBusy = false, sumPoll = null, sumInit = false, sumJob = null;
  let sumItems = [], sumOpenKey = null;
  let sumView = {};          // 每条总结当前看的标签：note=智能纪要 / full=完整内容
  const fullCache = {};      // 完整原文缓存（key = from-to）
  let updBusy = false, updNextAt = 0, updInstalling = false;
  const pad = n => String(n).padStart(2,'0');
  function fmtHMS(ms){ if(ms<0) ms=0; const s=Math.floor(ms/1000); return pad(Math.floor(s/3600))+':'+pad(Math.floor(s%3600/60))+':'+pad(s%60); }
  function hhmm(ts){ const d=new Date(ts); return pad(d.getHours())+':'+pad(d.getMinutes())+':'+pad(d.getSeconds()); }
  function fmtDur(s){ s=Math.max(0,Math.round(s)); const m=Math.floor(s/60); const r=s%60; return m>0 ? (m+' 分 '+(r?r+' 秒':'00 秒')) : (r+' 秒'); }
  function fmtClock(s){ s=Math.max(0,Math.floor(s||0)); return Math.floor(s/60)+':'+pad(s%60); }
  function hmInput(ms){ const d=new Date(ms); return pad(d.getHours())+':'+pad(d.getMinutes()); }
  function inputToMs(v, baseDayMs){
    const m=/^(\d{1,2}):(\d{2})$/.exec((v||'').trim()); if(!m) return 0;
    const d=new Date(baseDayMs); d.setHours(parseInt(m[1],10), parseInt(m[2],10), 0, 0); return d.getTime();
  }
  function mdLite(text){
    const esc = s => s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
    const lines = esc(text||'').replace(/\r/g,'').split('\n');
    let html='', inUl=false;
    const closeUl=()=>{ if(inUl){ html+='</ul>'; inUl=false; } };
    for(let raw of lines){
      let ln = raw.trim();
      if(!ln){ closeUl(); continue; }
      if(/^#{1,6}\s*/.test(ln)){ closeUl(); html+='<h3>'+ln.replace(/^#{1,6}\s*/,'').replace(/\*\*(.+?)\*\*/g,'<b>$1</b>')+'</h3>'; continue; }
      if(/^[-*•]\s+/.test(ln)){
        if(!inUl){ html+='<ul>'; inUl=true; }
        let li=ln.replace(/^[-*•]\s+/,'').replace(/\*\*(.+?)\*\*/g,'<b>$1</b>');
        html+='<li>'+li+'</li>'; continue;
      }
      closeUl();
      html+='<p>'+ln.replace(/\*\*(.+?)\*\*/g,'<b>$1</b>')+'</p>';
    }
    closeUl();
    return html;
  }
  function ymdOf(ts){ const d=new Date(ts); return d.getFullYear()+pad(d.getMonth()+1)+pad(d.getDate()); }
  function mdDate(ts){ const d=new Date(ts); return (d.getMonth()+1)+'/'+d.getDate(); }
  function hms(ts){ const d=new Date(ts); return pad(d.getHours())+':'+pad(d.getMinutes())+':'+pad(d.getSeconds()); }
  function recTs(name){
    const m=/^rec_(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})\.m4a$/.exec(name||'');
    if(!m) return 0;
    return new Date(+m[1], +m[2]-1, +m[3], +m[4], +m[5], +m[6]).getTime();
  }
  function fileForTime(segs, t){
    const arr=(segs||[]).map(n=>({name:n, ts:recTs(n)})).filter(x=>x.ts).sort((a,b)=>a.ts-b.ts);
    let hit=null, hi=-1;
    for(let i=0;i<arr.length;i++){ if(arr[i].ts <= t + 500){ hit=arr[i]; hi=i; } else break; }
    if(!hit) return null;
    const next=arr[hi+1];
    if(next && t >= next.ts) return null;
    return hit;
  }
  function fullInner(it){
    const k = sumKey(it), c = fullCache[k];
    if(!c || c.loading) return '<div class="ft-load"><i class="sum-spin"></i>正在整理完整原文…</div>';
    if(c.err) return '<div class="ft-empty">原文加载失败，'+escHtml(c.err)+'</div>'+
      '<button type="button" class="ft-retry" data-full-retry="'+k+'">重试</button>';
    const lines = c.lines || [];
    if(!lines.length) return '<div class="ft-empty">这段录音里没有识别到说话内容。</div>';
    let html = '<div class="ft-meta">共 '+lines.length+' 句 · '+(c.chars||0)+' 字'+
      (c.segs && c.segs.length ? '<span class="ft-jump-hint">点击句子回听</span>' : '')+'</div>';
    const events = c.events || [];
    if(events.length){
      html += '<div class="ft-events"><span class="ft-ev-lb">声音标记</span>'+events.slice(0,12).map(ev=>
        '<span class="ev-chip">'+escHtml(ev.name)+' · '+hhmm(ev.t).slice(0,5)+'</span>').join('')+
        (events.length>12?('<span class="ft-ev-more">等 '+events.length+' 处</span>'):'')+'</div>';
    }
    html += '<div class="ft-list">';
    let prevT = null;
    for(const ln of lines){
      const gap = prevT!==null && (ln.t - prevT > 15000);
      prevT = ln.t;
      const spk = (ln.spk!=null) ? '<span class="ft-spk spk'+(ln.spk%5)+'">说话人 '+(ln.spk+1)+'</span>' : '';
      const fp = fileForTime(c.segs, ln.t);
      const jattr = fp && safeName(fp.name) ? ' data-jump-name="'+fp.name+'" data-jump-off="'+Math.max(0, ((ln.t - fp.ts)/1000)).toFixed(2)+'" data-jump-t="'+Number(ln.t)+'"' : ' disabled';
      html += '<button type="button" class="ft-line'+(gap?' gap':'')+'"'+jattr+'><span class="ft-time">'+hms(ln.t)+'</span>'+
        '<span class="ft-text">'+spk+escHtml(ln.text)+'</span></button>';
    }
    return html + '</div>';
  }
  function updateFullPane(item){
    if(!item) return;
    const k = item.getAttribute('data-sk');
    const pane = item.querySelector('.pane-full');
    const it = sumItems.find(x=>sumKey(x)===k);
    if(pane && it) pane.innerHTML = fullInner(it);
  }
  async function ensureFull(item){
    if(!item) return;
    const k = item.getAttribute('data-sk');
    const it = sumItems.find(x=>sumKey(x)===k);
    if(!it) return;
    const cur = fullCache[k];
    if(cur && (cur.loading || Array.isArray(cur.lines))){ updateFullPane(item); return; }
    if(phoneLocal()){fullCache[k]={err:'请连接 Mac 后重试'};updateFullPane(item);return}
    fullCache[k] = {loading:true};
    updateFullPane(item);
    try{
      const d=await request('/api/summary/full?from='+it.from+'&to='+it.to,undefined,35000);
      fullCache[k] = {lines:d.lines||[], chars:d.chars||0, segs:d.segs||[], events:d.events||[]};
    }catch(e){
      fullCache[k] = {err:String(e.message||e)};
    }
    const el = $('sumList').querySelector('.sum-item[data-sk="'+k+'"]');
    if(el) updateFullPane(el);
  }
  function escHtml(x){ return String(x==null?'':x).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }
  function sumKey(it){ return it.from + '-' + it.to; }
  function sumTitle(it){
    const date=dashOfTs(it.from),same=date===dashOfTs(it.to);
    const stamp=t=>dayText(dashOfTs(t)).split(' ')[0];
    if(isFullDay(it))return stamp(it.from)+' · 全天';
    const clock=(it.from%60000||it.to%60000)?hms:hmInput;
    return stamp(it.from)+' '+clock(it.from)+' – '+(same?'':stamp(it.to)+' ')+clock(it.to);
  }
  function sumPreview(txt){
    const lines=String(txt||'').split(/\r?\n/).map(x=>x.trim()).filter(x=>x&&!/^#{1,6}\s*/.test(x));
    const lead=lines.find(x=>!/^[-*•]\s+/.test(x)&&x.replace(/\*/g,'').length>8)||lines[0]||'';
    return lead.replace(/^[-*•]\s+/,'').replace(/\*\*(.+?)\*\*/g,'$1').replace(/\s+/g,' ').trim();
  }
  function sumDayBase(ymd){
    const p=(ymd||todayDash()).split('-').map(Number);
    return new Date(p[0], p[1]-1, p[2], 0, 0, 0, 0).getTime();
  }
  function todayDash(){ const d=new Date(); return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate()); }
  function dashOfTs(ts){ const d=new Date(ts); return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate()); }
  function dashShift(ymd, delta){
    const p=(ymd||todayDash()).split('-').map(Number);
    const d=new Date(p[0], p[1]-1, p[2]+delta, 12,0,0,0);
    return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate());
  }
  const PLAY_SVG = icon("play",21), PAUSE_SVG = icon("pause",21);
