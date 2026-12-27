  // 工作台只有一个音源，按“整段录音连续播放”：从当前时刻一直放到这个文件结束，再自动接下一个文件；
  // 没有识别出文字、甚至没检测到说话声的部分也照常往后放。curSpan 只是按播放位置派生的界面标记。
  const ST={
    req:0,date:'',data:null,loading:false,preparing:false,ready:false,dirty:false,
    pollTimer:0,spans:[],lines:[],lineEls:[],uttLines:[],waves:{},clips:[],frames:[],
    axis:null,L:null,spansByClip:new Map(),linesByClip:new Map(),voiceRuns:new Map(),
    mode:'detail',pps:12,ppsNow:12,totalW:0,H:105,elapsed:0,total:0,audible:0,cursorX:0,paintX:0,paintW:0,layoutFrame:0,
    audio:null,audioName:'',curClip:-1,curT:0,curSpan:-1,curInside:false,curLine:-1,wantPlay:false,rate:1,pendingTarget:null,raf:0,
    pendingJump:null,resume:null,intent:0,completed:false,uiSpan:-2,uiInside:null,follow:true,scrub:null,
    filter:'all',matches:[],keyed:-1,manual:false,modeBefore:'detail',speakerSeq:0,scrollLock:0,
    clipStarts:[],clipIndex:new Map()
  };
  const stClipDur=c=>Math.max(0,Number(c?.dur)||0);
  function stClipIndex(name){const i=ST.clipIndex.get(name);return i==null?-1:i}
  function stPlayable(i){return stClipDur(ST.clips[i])>0.05}
  function stNextPlayable(from){
    for(let k=Math.max(0,from|0);k<ST.clips.length;k++)if(stPlayable(k))return k;
    return -1;
  }
  function stLastPlayable(){
    for(let k=ST.clips.length-1;k>=0;k--)if(stPlayable(k))return k;
    return -1;
  }
  function stSetPlayUI(){
    const pp=$('stPlay'),playing=ST.wantPlay;
    const label=playing?'暂停':ST.completed?'重新播放':'播放';
    if(pp.getAttribute('aria-label')!==label||!pp.querySelector('svg')){
      pp.innerHTML=playing?PAUSE_SVG:PLAY_SVG;
      pp.setAttribute('aria-label',label);
    }
    pp.title=label+'（空格）';
    pp.disabled=!ST.ready||stNextPlayable(0)<0;
    const tg=stSpanTargets();
    $('stPrevUtt').disabled=tg.prev<0;$('stNextUtt').disabled=tg.next<0;
    $('stBack').disabled=!ST.ready||!ST.total||((ST.clipStarts[ST.curClip]||0)+stCurrent())<.01;
    $('stFwd').disabled=!ST.ready||!ST.total||ST.completed;
    $('stSpeed').value=String(ST.rate);
  }
  function stPause(){
    ST.intent++;
    if(ST.curClip>=0&&ST.ready)ST.curT=stCurrent();
    ST.wantPlay=false;
    if(ST.audio&&!ST.audio.paused)ST.audio.pause();
    cancelAnimationFrame(ST.raf);ST.raf=0;stSetPlayUI();
  }
  function stResetPlayback(){
    stPause();
    ST.audioName='';ST.curClip=-1;ST.curT=0;ST.pendingTarget=null;ST.resume=null;ST.pendingJump=null;
    if(ST.audio){ST.audio.removeAttribute('src');ST.audio.load()}
    ST.curSpan=-1;ST.curInside=false;ST.curLine=-1;ST.uiSpan=-2;ST.uiInside=null;ST.elapsed=0;ST.total=0;ST.audible=0;ST.completed=false;
    ST.manual=false;ST.scrub=null;ST.cursorX=0;
    $('stNow').textContent='00:00:00';$('stMeta').textContent='';$('stTime').textContent='';
    $('tlCursor').classList.remove('on');$('tlTip').hidden=true;$('returnCursor').hidden=true;
    $('tlScroll').scrollLeft=0;
  }
  function stInitAudio(){
    if(ST.audio)return;
    const a=ST.audio=new Audio();a.preload='metadata';
    a.addEventListener('loadedmetadata',()=>{
      const cl=ST.clips[ST.curClip];
      if(!cl||ST.audioName!==cl.name||!a.currentSrc.endsWith('/'+cl.name))return;
      if(ST.pendingTarget!=null){
        const t=ST.pendingTarget;
        try{a.currentTime=t;ST.pendingTarget=null}catch(_){}
      }
      a.playbackRate=ST.rate;
    });
    a.addEventListener('play',()=>{
      if(curTab!=='studio'||!ST.wantPlay){a.pause();return}
      stStartTick();
    });
    a.addEventListener('playing',()=>{if(ST.wantPlay)stStartTick()});
    a.addEventListener('pause',()=>{
      if(ST.wantPlay&&!a.ended&&a.paused&&a.readyState>=1&&ST.pendingTarget==null&&!ST.scrub){
        ST.wantPlay=false;stSetPlayUI();
      }
    });
    a.addEventListener('error',()=>{
      if(!ST.audioName||!a.getAttribute('src')||!a.error)return;
      ST.audioName='';stPause();toast('未能加载这段录音，点播放重试或换一段。');
    });
    a.addEventListener('ended',()=>{if(a.ended&&ST.wantPlay&&!ST.scrub&&ST.pendingTarget==null)stOnClipEnd()});
    // 后台标签页可能暂停动画帧，仍然用音频时间做进度检查与跨文件衔接。
    a.addEventListener('timeupdate',()=>{if(ST.wantPlay&&!a.paused&&!a.seeking&&a.readyState>=2&&!ST.scrub&&ST.pendingTarget==null)stCheckTime()});
  }
  // 当前文件内的时间（秒）。文件整体的绝对时刻用 stPosition()。
  function stCurrent(){
    const cl=ST.clips[ST.curClip];if(!cl)return 0;
    const dur=stClipDur(cl);
    if(ST.pendingTarget!=null)return clamp(ST.pendingTarget,0,dur);
    if(ST.completed)return clamp(ST.curT,0,dur);
    if(ST.audioName===cl.name&&ST.audio&&ST.audio.readyState>=1)return clamp(ST.audio.currentTime,0,dur);
    return clamp(ST.curT,0,dur);
  }
  // 播放位置所在的“声音段”：最后一段已经开始的声音块；inside 表示还在这一段里（而不是落在后面的无声区）。
  function stSpanIndexAt(ms){
    const a=ST.spans;if(!a.length)return {idx:-1,inside:false};
    let lo=0,hi=a.length;
    while(lo<hi){const mid=(lo+hi)>>1;if(a[mid].t<=ms)lo=mid+1;else hi=mid}
    const idx=lo-1;
    if(idx<0)return {idx:-1,inside:false};
    const sp=a[idx];
    return {idx,inside:ms<=sp.t+sp.dur*1000+1};
  }
  // 上一段 / 下一段：在声音段内直接前后跳；落在无声区时“上一段”回到刚才那一段，“下一段”去后面最近的一段。
  function stSpanTargets(){
    const a=ST.spans,n=a.length;if(!n)return {prev:-1,next:-1};
    const ms=ST.curClip>=0?stPosition():0;
    const {idx,inside}=stSpanIndexAt(ms);
    const prev=inside?idx-1:idx,next=idx+1;
    return {prev:prev>=0&&prev<n?prev:-1,next:next>=0&&next<n?next:-1};
  }
  function stStepSpan(direction){
    if(!ST.ready||!ST.spans.length)return;
    const t=stSpanTargets(),i=direction<0?t.prev:t.next;
    if(i>=0)stPlayIndex(i,0,true);
  }
  // 连续播放的核心：定位到第 i 个录音文件的第 t 秒，play 为 false 时只停在那一刻。
  function stPlayAt(i,t=0,play=true,automatic=false){
    if(!ST.ready||!ST.clips.length||curTab!=='studio')return;
    if(pausedApp||document.hidden)play=false;
    stInitAudio();
    i=stNextPlayable(clamp(i|0,0,ST.clips.length-1));
    if(i<0)return;
    const a=ST.audio,cl=ST.clips[i],dur=stClipDur(cl);
    t=clamp(Number(t)||0,0,Math.max(0,dur-.02));
    const id=++ST.intent;
    ST.completed=false;ST.curClip=i;ST.curT=t;ST.wantPlay=play;ST.pendingTarget=t;
    if(!automatic){ST.manual=false;$('returnCursor').hidden=true}
    if(!play){
      a.pause();cancelAnimationFrame(ST.raf);ST.raf=0;
      if(ST.audioName===cl.name&&a.readyState>=1){try{a.currentTime=t;ST.pendingTarget=null}catch(_){}}
    }else{
      stopSingle();
      const same=ST.audioName===cl.name&&!a.error;
      if(!same){
        ST.audioName=cl.name;
        a.src='/audio/'+encodeURIComponent(cl.name);
        a.load();
      }
      if(same&&!a.paused&&!a.ended&&Math.abs(a.currentTime-t)<.25){ST.pendingTarget=null}
      else{try{a.currentTime=t;if(a.readyState>=1)ST.pendingTarget=null}catch(_){}}
      a.playbackRate=ST.rate;
      // 尽量在用户动作内调用 play，避免移动浏览器拦截首次播放。
      if(a.paused){
        const result=a.play();
        result?.catch(err=>{
          if(ST.intent!==id||!ST.wantPlay)return;
          stPause();toast(err.name==='NotAllowedError'?'请点播放继续':'播放未能开始，请重试。');
        });
      }
      // 同一文件内重新定位不一定发出 play 事件，必须主动延续进度检查。
      stStartTick();
    }
    ST.uiSpan=-2;ST.uiInside=null;
    stUpdatePlayhead();stSetPlayUI();
  }
  // 兼容旧调用：按“第 i 个声音段 + 段内偏移秒”播放。
  function stPlayIndex(i,off=0,play=true,automatic=false){
    if(!ST.ready||!ST.spans.length)return;
    const sp=ST.spans[clamp(i|0,0,ST.spans.length-1)];if(!sp)return;
    const ci=stClipIndex(sp.name);if(ci<0)return;
    stPlayAt(ci,sp.s+(Number(off)||0),play,automatic);
  }
  function stOnClipEnd(){
    if(!ST.wantPlay||!ST.clips.length)return;
    const nxt=stNextPlayable(ST.curClip+1);
    if(nxt>=0){stPlayAt(nxt,0,true,true);return}
    const cl=ST.clips[ST.curClip];
    ST.curT=stClipDur(cl);ST.elapsed=ST.total;ST.completed=true;
    stPause();
    ST.completed=true;
    stUpdatePlayhead();stSetPlayUI();
  }
  function stCheckTime(){
    const cl=ST.clips[ST.curClip],a=ST.audio;
    if(!cl||ST.audioName!==cl.name||ST.pendingTarget!=null||a.seeking||a.readyState<2||a.paused||ST.scrub)return;
    if(a.ended){stOnClipEnd();return}
    ST.curT=a.currentTime;
    if(!document.hidden)stUpdatePlayhead();
  }
  function stStartTick(){
    if(ST.raf||!ST.wantPlay)return;
    const tick=()=>{
      ST.raf=0;
      if(!ST.wantPlay||curTab!=='studio')return;
      stCheckTime();
      if(ST.wantPlay&&!ST.raf)ST.raf=requestAnimationFrame(tick);
    };
    ST.raf=requestAnimationFrame(tick);
  }
  function stTogglePlay(){
    if(!ST.ready||!ST.clips.length)return;
    if(ST.wantPlay){stPause();return}
    if(ST.curClip<0||ST.completed||!stPlayable(ST.curClip)){
      const i=stNextPlayable(0);
      if(i>=0)stPlayAt(i,0,true);
      return;
    }
    stPlayAt(ST.curClip,stCurrent(),true);
  }
  // 按“录到的内容累计秒数”定位（停录间隔不计时长，直接跨到下一段）。
  function stPlayAtPos(v,play){
    if(!ST.clips.length||!ST.total)return;
    v=clamp(Number(v)||0,0,Math.max(0,ST.total-.02));
    let i=stLastPlayable();
    for(let k=0;k<ST.clips.length;k++){
      const c=ST.clips[k];
      if(!stPlayable(k))continue;
      if((ST.clipStarts[k]||0)+stClipDur(c)>v){i=k;break}
    }
    if(i<0)return;
    stPlayAt(i,v-(ST.clipStarts[i]||0),play);
  }
  function stSeekVirtual(delta){
    if(!ST.ready||!ST.total||!ST.clips.length)return;
    const base=(ST.curClip>=0?ST.clipStarts[ST.curClip]||0:0)+stCurrent();
    stPlayAtPos(base+delta,ST.wantPlay);
  }
  // 绝对时刻 → 录音文件与文件内秒数；落在停录间隔里就跳到下一段录音的开头。
  function stPlayPosAtMs(ms){
    const cl=ST.clips;if(!cl.length)return null;
    let i=0;
    if(ms>cl[0].ts){
      let lo=0,hi=cl.length-1;
      while(lo<hi){const mid=(lo+hi+1)>>1;if(cl[mid].ts<=ms)lo=mid;else hi=mid-1}
      i=lo;
    }
    const c=cl[i],d=stClipDur(c);
    if(ms<c.ts+d*1000)return {i,t:clamp((ms-c.ts)/1000,0,Math.max(0,d-.02))};
    for(let k=i+1;k<cl.length;k++)if(stPlayable(k))return {i:k,t:0};
    return {i,t:Math.max(0,d-.03)};
  }
  function stSeekAtMs(ms,play=true){
    if(!ST.ready||!ST.clips.length)return;
    const pos=stPlayPosAtMs(ms);
    if(pos)stPlayAt(pos.i,pos.t,play);
  }
  function stJumpToTime(ms,play=true,source='',exact=false){
    if(!ST.ready||!ST.clips.length||curTab!=='studio')return;
    if(source){
      const ci=stClipIndex(source);
      const c=ci>=0?ST.clips[ci]:null;
      if(!c||!stPlayable(ci)){originalAt(source,ms,play);return}
      const d=stClipDur(c),t=(ms-c.ts)/1000;
      if(exact&&(t<-.45||t>d+.45)){originalAt(source,ms,play);return}
      stPlayAt(ci,clamp(t,0,Math.max(0,d-.02)),play);
      return;
    }
    const pos=stPlayPosAtMs(ms);
    if(pos)stPlayAt(pos.i,pos.t,play);
  }
  async function originalAt(name,ms,play){
    const date=selected,tab=curTab;
    if(!day||day.date!==date)await loadDay(true);
    if(date!==selected||tab!==curTab||pausedApp)return;
    const clip=day?.segs.find(x=>x.name===name);
    if(!clip||ms<clip.ts-500||ms>clip.ts+clip.dur*1000+500){
      toast('找不到这个时刻的原始录音');return;
    }
    toast('该时刻没有可听片段，已定位到原始录音');
    openSegAt(name,Math.max(0,(ms-clip.ts)/1000),play);
  }
  function applyJump(target){
    resetFilters();stJumpToTime(target.ms,true,target.source,target.exact);
    if(curTab==='studio')stScrollToLine(ST.curLine,true);
  }
  function openStudioAt(ms,source='',exact=false){
    if(!safeName(source))source='';
    const date=dashOfTs(source?recTs(source):ms);
    if(!safeDate(date)){toast('录音时间无效');return}
    if(date!==selected)selectDate(date,'skip');
    if(phoneLocal()&&source){originalAt(source,ms,true);return}
    ST.pendingJump={ms,source,exact};
    showTab('studio');
  }
  // 当前播放位置的绝对时刻（毫秒）。
  function stPosition(){
    const cl=ST.clips[ST.curClip];
    return cl?cl.ts+clamp(stCurrent(),0,stClipDur(cl))*1000:0;
  }
  // 进度、光标、当前句高亮全部由播放位置派生。
  function stUpdatePlayhead(){
    const cl=ST.clips[ST.curClip];if(!cl||!ST.L)return;
    const dur=stClipDur(cl),t=clamp(stCurrent(),0,dur),ms=cl.ts+t*1000;
    ST.elapsed=(ST.clipStarts[ST.curClip]||0)+t;
    const at=stSpanIndexAt(ms),inside=at.inside;
    ST.curSpan=at.idx;ST.curInside=inside;
    if(ST.uiSpan!==at.idx||ST.uiInside!==inside){
      ST.uiSpan=at.idx;ST.uiInside=inside;
      let meta='';
      if(ST.spans.length){
        const sp=ST.spans[at.idx];
        const who=!(sp&&inside)?'无声':(sp.hasText?sp.spkName||'未确定':'无文字');
        meta='<span>'+escHtml(who)+'</span>第 '+(Math.max(1,at.idx+1))+' / '+ST.spans.length+' 段';
      }else if(ST.clips.length){
        meta='<span>整段录音</span>共 '+ST.clips.length+' 个文件';
      }
      $('stMeta').innerHTML=meta;
      stSetPlayUI();
    }
    const x=msToX(ms);
    if(!ST.manual&&!ST.scrub)stFollowScroll(x);
    if(ST.manual){
      const sc=$('tlScroll');
      $('returnCursor').hidden=x>=sc.scrollLeft&&x<=sc.scrollLeft+sc.clientWidth;
    }
    stSetCursorX(x);
    const current=hms(ms),stamp=$('stNow');
    if(stamp.textContent!==current){
      stamp.textContent=current;
      $('ovCanvas').setAttribute('aria-valuenow',Math.floor((ms-ST.data.from)/60000));
      $('ovCanvas').setAttribute('aria-valuetext',current);
      $('tlScroll').setAttribute('aria-valuenow',Math.round(ST.elapsed*100/Math.max(.01,ST.total)));
      $('tlScroll').setAttribute('aria-valuetext',current);
    }
    const label=minutes(ST.elapsed)+' / '+minutes(ST.total);
    if($('stTime').textContent!==label)$('stTime').textContent=label;
    $('ovCursor').style.left=clamp(100*(ms-ST.data.from)/(ST.data.to-ST.data.from),0,100)+'%';
    stHighlightAt(ms);
  }
