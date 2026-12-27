  // 文稿、说话人和回听位置
  function resetStudio(){
    stResetPlayback();ST.req++;clearTimeout(ST.pollTimer);
    ST.data=null;ST.ready=false;ST.loading=false;ST.dirty=false;ST.preparing=false;ST.date='';
    ST.lines=[];ST.spans=[];ST.uttLines=[];ST.lineEls=[];ST.waves={};ST.keyed=-1;ST.filter='all';
    ST.clips=[];ST.clipStarts=[];ST.clipIndex=new Map();ST.curClip=-1;ST.curT=0;ST.curSpan=-1;ST.curInside=false;
    ST.clips=[];ST.axis=null;ST.L=null;ST.spansByClip=new Map();ST.linesByClip=new Map();ST.voiceRuns=new Map();
    $('stBody').hidden=$('stError').hidden=$('stWarning').hidden=true;
    $('stPrepare').hidden=false;$('stPrepTitle').textContent='正在读取录音';$('stPrepMsg').textContent='';$('stPrepBar').style.width='7%';
    $('trSearch').value='';$('stTrList').replaceChildren();$('stTrList').scrollTop=0;
  }
  function stOnHide(){
    stPause();ST.scrub=null;ST.pendingJump=null;
    if(ST.resume)ST.resume.play=false;
    clearTimeout(ST.pollTimer);
    ST.req++;ST.loading=false;hideTip();
  }
  function stOnShow(){
    if(firstFetch||!selected||curTab!=='studio')return;
    if(ST.loading&&ST.date===selected)return;
    if(ST.ready&&ST.date===selected&&!ST.dirty){
      stLayout();showRecap();
      if(ST.pendingJump!=null){
        const target=ST.pendingJump; ST.pendingJump=null;
        applyJump(target);
      }
      return;
    }
    studioLoad(selected);
  }
  function stShowWarning(message,button){
    const el=$('stWarning');el.hidden=false;
    el.innerHTML='<span>'+escHtml(message)+'</span><button class="link" data-action="retryStudio">'+escHtml(button)+'</button>';
  }
  function stReloadKeepPos(retry=false){
    if(curTab!=='studio'){ST.dirty=true;return}
    if(ST.ready&&ST.clips.length)ST.resume={time:stPosition(),play:ST.wantPlay};
    stPause();studioLoad(selected,retry);
  }
  async function studioLoad(date,retry=false){
    const seq=++ST.req;
    clearTimeout(ST.pollTimer);
    if(phoneLocal()){
      ST.ready=ST.loading=ST.preparing=false;
      $('stPrepare').hidden=$('stBody').hidden=$('stWarning').hidden=true;
      $('stError').hidden=false;
      $('stError').innerHTML=stateBlock('headset','手机里的录音仍可回听','工作台由 Mac 整理。连接同一网络后，会自动加载时间轴和文字稿。','seg','打开录音库')+
        '<button class="link" data-action="retry">重新连接</button>';
      return;
    }
    ST.loading=true;ST.date=date;
    $('stError').hidden=$('stWarning').hidden=true;
    if(!ST.ready){$('stBody').hidden=true;$('stPrepare').hidden=false}
    try{
      const data=await request('/api/studio?date='+date+(retry?'&retry=1':''),undefined,95000);
      if(seq!==ST.req||selected!==date||curTab!=='studio')return;
      if(data.date!==date)throw new Error('返回日期不匹配，请刷新页面');
      if(data.preparing){
        const p=data.prep||{},waiting=p.date&&p.date!==date;
        ST.ready=false;ST.preparing=true;$('stBody').hidden=true;$('stPrepare').hidden=false;
        $('stPrepTitle').textContent=waiting?'等待上一天的处理完成':p.phase==='analyzing'?'正在整理波形与说话人':'正在本地转写录音';
        $('stPrepMsg').textContent=(p.done||0)+' / '+(p.total||0)+' 段 · 可以切到其他页面，任务会继续运行。';
        $('stPrepBar').style.width=(p.total?Math.max(4,p.done/p.total*100):4)+'%';
        ST.pollTimer=setTimeout(()=>studioLoad(date),1550);
        return;
      }
      const justPrepared=ST.preparing;
      ST.preparing=false;ST.dirty=false;ST.data=data;ST.ready=true;
      $('stPrepare').hidden=true;
      if(data.warning){
        if(S?.readOnly){$('stWarning').textContent=data.warning;$('stWarning').hidden=false}
        else stShowWarning(data.warning,'重试');
      }
      if(justPrepared||day?.segs.some(s=>s.lines==null&&s.has_mac))loadDay(true);
      renderStudio();
    }catch(e){
      if(seq!==ST.req)return;
      ST.ready=false;ST.preparing=false;
      $('stPrepare').hidden=$('stBody').hidden=true;
      $('stError').hidden=false;
      $('stError').innerHTML=stateBlock('studio','工作台暂时不可用',textOf(e),'retryStudio','重新加载')+
        '<button class="link" data-go="seg">打开录音库</button>';
      if(e instanceof TypeError)console.error(e);
    }finally{if(seq===ST.req)ST.loading=false}
  }
  function renderStudio(){
    const d=ST.data;
    ST.waves=d.waves||{};ST.lines=d.lines||[];ST.total=0;ST.audible=0;
    const byName=new Map(d.clips.map(c=>[c.name,c]));
    ST.clips=(d.clips||[]).slice().sort((a,b)=>a.ts-b.ts).map(c=>({...c,dur:Number(c.dur)||0,size:c.size||0,fileSize:c.size||0}));
    // 连续播放以完整录音文件为单位：dur 取波形里记录的时长（更贴近原始音频），并累计每段在“全天录音时间”里的起点。
    let acc=0;ST.clipStarts=[];ST.clipIndex=new Map();
    ST.clips.forEach((c,i)=>{
      const w=Number(ST.waves[c.name]?.dur)||0;
      c.dur=Math.max(0,w||c.dur||0);
      ST.clipStarts[i]=acc;ST.clipIndex.set(c.name,i);acc+=c.dur;
    });
    ST.total=acc;
    const firstClip=ST.clips[0],lastClip=ST.clips[ST.clips.length-1];
    ST.axis=firstClip?{from:firstClip.ts,to:Math.max(lastClip.ts+lastClip.dur*1000,firstClip.ts+1000)}:null;
    ST.spans=d.utts.map((u,i)=>{
      const dur=u.e-u.s,sp={...u,idx:i,dur,fileSize:byName.get(u.name)?.size,start:ST.audible,clipDur:ST.waves[u.name]?.dur||byName.get(u.name)?.dur||1};
      ST.audible+=dur;return sp;
    });
    if(!ST.clips.some((c,i)=>stPlayable(i))){
      const jump=ST.pendingJump;
      ST.pendingJump=null;ST.resume=null;ST.ready=false;
      $('stError').hidden=false;$('stBody').hidden=true;
      $('stError').innerHTML=d.clips.length?stateBlock('headset','没有可连续回听的声音片段','可以打开录音库，逐段回听原始录音。','seg','打开录音库'):
        phoneHost()&&day?.segs.length?stateBlock('headset','录音还在手机上','补传到 Mac 后会自动整理文字稿。','seg','打开录音库'):emptyAudio();
      if(jump?.source)originalAt(jump.source,jump.ms,true);
      return;
    }
    $('stBody').hidden=false;
    // 每个文件内：音块（连续播放与统计）、连续人声段（整段绘制）、文字句（精确标出有文字的位置）。
    ST.uttLines=ST.spans.map(()=>[]);
    ST.spansByClip=new Map();ST.voiceRuns=new Map();ST.linesByClip=new Map();
    for(const s of ST.spans){
      if(!ST.spansByClip.has(s.name))ST.spansByClip.set(s.name,[]);
      ST.spansByClip.get(s.name).push(s);
    }
    for(const [name,arr] of ST.spansByClip){
      const rl=[];
      for(const sp of arr){
        const tail=rl[rl.length-1];
        if(tail&&sp.s-tail.e<=0.06)tail.e=Math.max(tail.e,sp.e);
        else rl.push({s:sp.s,e:sp.e});
      }
      ST.voiceRuns.set(name,rl);
    }
    ST.lines.forEach((line,i)=>{
      line.i=i;
      const parts=(ST.spansByClip.get(line.name)||[]).filter(s=>s.s<line.e&&s.e>line.s);
      if(parts.length)line.u=parts[0].idx;
      parts.forEach(sp=>ST.uttLines[sp.idx].push(i));
      if(!ST.linesByClip.has(line.name))ST.linesByClip.set(line.name,[]);
      ST.linesByClip.get(line.name).push(line);
    });
    ST.uiSpan=-2;ST.uiInside=null;ST.curLine=-1;ST.curSpan=-1;ST.curInside=false;ST.completed=false;
    ST.curClip=-1;ST.curT=0;ST.elapsed=0;
    renderTranscriptRows();renderScene();showRecap();stLayout();
    const target=ST.pendingJump,back=ST.resume;
    ST.pendingJump=null;ST.resume=null;
    if(target!=null)applyJump(target);
    else if(back){stJumpToTime(back.time,back.play);stScrollToLine(ST.curLine,true)}
    else stPlayAt(stNextPlayable(0),0,false);
    if(d.autoEnrolled)toast('已自动标记主要说话人，可在“我的声纹”中调整。');
  }
  function renderScene(){
    const d=ST.data,v=d.voiceprint||{},groups={me:0,other:0,unk:0,sound:0};
    const names={me:'我',other:'其他人',unk:'未确定',sound:'无文字'};
    for(const s of ST.spans)groups[colorKey(s)]++;
    const keys=Object.keys(groups),sum=ST.spans.length;
    $('stInfoBody').innerHTML='<div class="distribution" role="img" aria-label="按可听片段数统计">'+keys.filter(k=>groups[k]).map(k=>'<i class="dot '+k+'" style="flex:'+groups[k]+'"></i>').join('')+'</div>'+
      keys.map(k=>'<div class="dist-row"><i class="dot '+k+'"></i>'+names[k]+'<b>'+groups[k]+' 段</b></div>').join('')+
      '<div class="dist-end"><span>共 '+sum+' 段</span><b>可听 '+longTime(ST.audible)+'</b></div>';
    $('stVoiceBody').innerHTML='<span class="avatar">'+icon('studio',24)+'</span><div><b>'+(v.enrolled?(v.auto?'已自动识别':'已手动校准'):'还没有声纹')+'</b><small>当日标记为“我”的文字稿有 '+ST.lines.filter(l=>l.spk==='me').length+' 句</small></div>';
    $('vpReset').disabled=!v.enrolled||!!S?.readOnly||phoneLocal();
  }
  function renderTranscriptRows(){
    const box=$('stTrList');
    const options=[['all','全部说话人'],['me','只看我'],['other','其他人'],['unk','未确定']];
    const others=new Map(ST.lines.filter(l=>l.spk?.startsWith('o')).map(l=>[l.spk,l.spkName]));
    if(others.size>1)for(const pair of others)options.push(pair);
    if(!options.some(o=>o[0]===ST.filter))ST.filter='all';
    $('speakerFilter').innerHTML=options.map(([key,label])=>'<option value="'+key+'">'+escHtml(label)+'</option>').join('');
    $('speakerFilter').value=ST.filter;
    box.innerHTML=ST.lines.map((l,i)=>{
      const chip=spkChipHtml(l.spk,l.spkName||'未确定');
      return '<div class="tr-line" data-i="'+i+'" data-u="'+l.u+'"><button class="tr-hit" title="从这句话开始播放">'+
        '<span class="tl-t2">'+hms(l.t)+'</span>'+chip+'<span class="tl-x">'+escHtml(l.text)+'</span></button>'+
        '<button class="icon-btn" data-menu="'+i+'" aria-haspopup="dialog" aria-label="'+hms(l.t)+' 更多操作">'+icon('more',18)+'</button></div>';
    }).join('')+'<div id="noLines" hidden></div>';
    ST.lineEls=Array.from(box.querySelectorAll('.tr-line'));
    applyFilter();syncFollow();
  }
  function resetFilters(){
    $('trSearch').value='';$('speakerFilter').value='all';
    applyFilter();
  }
  function highlightWord(el,text,q){
    if(!q){el.textContent=text;return}
    const re=new RegExp(q.replace(/[.*+?^$\x7b\x7d()|[\]\\]/g,'\\$&'),'ig');
    let i=0;el.replaceChildren();
    for(const match of text.matchAll(re)){
      const mark=document.createElement('mark');
      mark.textContent=match[0];
      el.append(text.slice(i,match.index),mark);i=match.index+match[0].length;
    }
    el.append(text.slice(i));
  }
  function applyFilter(){
    if(!ST.ready||!$('noLines'))return;
    const q=$('trSearch').value.trim(),filter=$('speakerFilter').value;
    ST.filter=filter;ST.matches=[];ST.keyed=-1;
    const hasFilter=!!q||filter!=='all';
    for(const ln of ST.lines){
      const el=ST.lineEls[ln.i];
      const who=filter==='all'||(filter==='other'?ln.spk?.startsWith('o'):filter==='unk'?(!ln.spk||ln.spk==='unk'):ln.spk===filter);
      const hit=who&&(!q||ln.text.toLowerCase().includes(q.toLowerCase()));
      el.hidden=!hit;el.classList.remove('keyed');
      if(hit){ST.matches.push(ln.i);highlightWord(el.querySelector('.tl-x'),ln.text,q)}
    }
    const n=ST.matches.length;
    $('stTrMeta').textContent=(hasFilter?n+' / ':'')+ST.lines.length+' 句';
    $('filterInfo').hidden=!hasFilter;
    $('filterInfo').innerHTML='<span>'+n+' 句符合条件 · 连续播放仍含全部声音</span><button class="link" data-action="clearFilter">清除筛选</button>';
    $('noLines').hidden=n>0;
    if(!n)$('noLines').innerHTML=ST.lines.length?stateBlock('search','没有匹配的句子','试试其他关键词，或切换说话人。','clearFilter','查看全部'):stateBlock('studio','没有识别出文字','音轨上的紫色片段仍可回听。');
    $('stTrList').scrollTop=0;
    if(!hasFilter&&ST.curLine>=0)stScrollToLine(ST.curLine,true);
  }
  function stScrollToLine(i,force=false){
    const el=ST.lineEls[i],box=$('stTrList');
    if(!el||el.hidden||!box||(!force&&!ST.follow))return;
    const r=el.getBoundingClientRect(),br=box.getBoundingClientRect(),h=box.clientHeight;
    if(!h||!r.height)return;
    const top=r.top-br.top,ideal=h*.34;
    if(force){
      if(top<6||r.bottom>br.bottom-6)box.scrollTo({top:Math.max(0,box.scrollTop+top-ideal),behavior:'instant'});
    }else if(top<h*.08||r.bottom>br.top+h*.66){
      // 播放推进到当前句时让它待在文字稿偏上的位置，逐句自动滚动跟随。
      box.scrollTo({top:Math.max(0,box.scrollTop+top-ideal),behavior:preferScroll()});
    }
  }
  // 高亮按时间定位到“最近开始的那一句”：句子之间的停顿、未识别出文字的片段里保留上一句高亮，
  // 下一句开口时再自动跳过去；超过 30 秒仍没有文字就不硬挂着旧句子。
  function stHighlightAt(ms){
    const a=ST.lines;let idx=-1;
    if(a.length){
      let lo=0,hi=a.length;
      while(lo<hi){const mid=(lo+hi)>>1;if(a[mid].t<=ms)lo=mid+1;else hi=mid}
      if(lo>0){
        idx=lo-1;
        const l=a[idx];
        if(ms>l.t+(l.e-l.s)*1000+30000)idx=-1;
      }else if(a[0].t-ms<=150)idx=0;
    }
    if(idx===ST.curLine)return;
    const old=ST.lineEls[ST.curLine];if(old){old.classList.remove('on');old.removeAttribute('aria-current')}
    ST.curLine=idx;
    const current=ST.lineEls[idx];
    if(current){
      current.classList.add('on');current.setAttribute('aria-current','true');
      const ae=document.activeElement;
      const typing=ae&&(ae.id==='trSearch'||ae.tagName==='INPUT'||ae.tagName==='TEXTAREA');
      if(ST.wantPlay&&!typing)stScrollToLine(idx);
    }
  }
  function stHighlight(sp,t){stHighlightAt(sp.t+clamp(t-sp.s,0,sp.dur)*1000);}
  function syncFollow(){
    const b=$('stFollow');b.setAttribute('aria-pressed',ST.follow);b.title=ST.follow?'关闭跟随播放':'跟随当前播放位置';
  }
  function playLine(i){
    const ln=ST.lines[i],sp=ln&&ST.spans[ln.u];if(!sp)return;
    stPlayIndex(sp.idx,ln.s-sp.s,true);
    stScrollToLine(i,true);
  }
