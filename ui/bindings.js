  // 回听、拖动、缩放、文稿搜索及键盘操作
  async function copyLine(text){
    try{await navigator.clipboard.writeText(text)}
    catch(_){
      const input=document.createElement('textarea');input.value=text;
      input.style.position='fixed';input.style.left='-10000px';document.body.appendChild(input);input.select();
      const ok=document.execCommand('copy');input.remove();
      if(!ok){toast('无法访问剪贴板，请选中文字后复制。');return}
    }
    toast('已复制这句话');
  }
  function openLineMenu(btn){
    const line=ST.lines[Number(btn.dataset.menu)];if(!line)return;
    const menu=$('lineMenu'),r=btn.getBoundingClientRect();menu.line=line;
    $('lineStamp').textContent=hms(line.t)+' · '+(line.spkName||'未确定');
    menu.style.left=clamp(r.right-200,10,innerWidth-213)+'px';
    menu.style.top=clamp(r.bottom+194>innerHeight?r.top-190:r.bottom+4,8,innerHeight-194)+'px';
    menu.showModal();
  }
  let voiceBusy=false;
  async function updateVoice(ln){
    if(voiceBusy||S?.readOnly||phoneLocal())return;
    const yes=ln?await confirmAction('用这句话校准声纹？',hms(ln.t)+' 的声音将作为“我”的样本，校准后会重新标注说话人。','确认校准'):
      await confirmAction('重置我的声纹？','已保存的声纹样本将移除，录音和文字稿会保留。','重置声纹',true);
    if(!yes)return;
    closePanels();voiceBusy=true;
    try{
      if(ln)await request('/api/voiceprint/enroll',{name:ln.name,s:ln.s,e:ln.e},65000);
      else await request('/api/voiceprint/reset',{});
      Object.keys(trCache).forEach(k=>delete trCache[k]);
      toast(ln?'已校准，正在更新说话人。':'声纹已重置。');
      stReloadKeepPos();
    }catch(e){toast(textOf(e))}
    finally{voiceBusy=false}
  }
  $('vpReset').addEventListener('click',()=>updateVoice(null));
  $('lineMenu').addEventListener('click',ev=>{
    const b=ev.target.closest('[data-line]'),ln=$('lineMenu').line;if(!b||!ln)return;
    $('lineMenu').close();
    if(b.dataset.line==='voice')updateVoice(ln);
    else if(b.dataset.line==='copy')copyLine(ln.text);
    else openSegAt(ln.name,ln.s,true);
  });
  $('stTrList').addEventListener('click',ev=>{
    const mk=ev.target.closest('[data-menu]');if(mk){openLineMenu(mk);return}
    const row=ev.target.closest('.tr-line');
    if(!row||window.getSelection()?.toString())return;
    playLine(Number(row.dataset.i));
  });
  $('stFollow').addEventListener('click',()=>{
    ST.follow=!ST.follow;syncFollow();
    if(ST.follow){stScrollToLine(ST.curLine,true);followPlayhead()}
    toast(ST.follow?'已开启跟随播放':'已暂停跟随，可自由浏览文字稿');
  });
  $('speakerFilter').addEventListener('change',applyFilter);
  $('trSearch').addEventListener('input',applyFilter);
  $('trSearch').addEventListener('keydown',ev=>{
    if(ev.isComposing)return;
    if(ev.key==='Escape'){ev.preventDefault();$('trSearch').value='';applyFilter();$('trSearch').blur()}
    const n=ST.matches.length;
    if(!n)return;
    if(ev.key==='Enter'){
      ev.preventDefault();playLine(ST.matches[Math.max(0,ST.keyed)]);$('trSearch').blur();
    }else if(ev.key==='ArrowDown'||ev.key==='ArrowUp'){
      ev.preventDefault();
      ST.lineEls[ST.matches[ST.keyed]]?.classList.remove('keyed');
      const down=ev.key==='ArrowDown';
      ST.keyed=ST.keyed<0?(down?0:n-1):(ST.keyed+(down?1:-1)+n)%n;
      const i=ST.matches[ST.keyed];ST.lineEls[i].classList.add('keyed');stScrollToLine(i,true);
    }
  });
  const tl=$('tlScroll');
  const timelineX=ev=>clamp(ev.clientX-$('tlInner').getBoundingClientRect().left,0,ST.totalW);
  tl.addEventListener('scroll',()=>{
    if(ST.layoutFrame)return;
    ST.layoutFrame=requestAnimationFrame(()=>{
      ST.layoutFrame=0;
      if(!ST.ready||curTab!=='studio')return;
      paintTrack();
      stHbarSync();
      const outside=ST.cursorX<tl.scrollLeft-1||ST.cursorX>tl.scrollLeft+tl.clientWidth+1;
      if(outside)ST.manual=true;
      $('returnCursor').hidden=!outside;
    });
  },{passive:true});
  tl.addEventListener('wheel',ev=>{
    if(!ST.ready)return;
    if(ev.ctrlKey||ev.metaKey){ev.preventDefault();zoomTimeline(ev.deltaY<0?1:-1);return}
    if(Math.abs(ev.deltaX)>Math.abs(ev.deltaY)||ev.shiftKey)ST.manual=true;
  },{passive:false});
  tl.addEventListener('pointerdown',ev=>{
    if(!ST.ready||!ST.clips.length||ev.button!==0||!ev.isPrimary)return;
    const x=timelineX(ev);
    ST.scrub={x,first:ev.clientX,play:ST.wantPlay,touch:ev.pointerType==='touch',moved:false,left:tl.scrollLeft};
    if(ev.pointerType!=='touch'){ev.preventDefault();try{tl.setPointerCapture(ev.pointerId)}catch(_){}}
    hideTip();
  });
  tl.addEventListener('pointermove',ev=>{
    if(!ST.ready||!ST.clips.length||!ST.L)return;
    const x=timelineX(ev),info=xInfo(x);if(!info)return;
    const drag=ST.scrub;
    if(drag){
      if(Math.abs(ev.clientX-drag.first)>4)drag.moved=true;
      if(!drag.moved||drag.touch)return;
      if(drag.play&&ST.audio&&!ST.audio.paused)ST.audio.pause();
      drag.x=x;stSetCursorX(x);
      $('stNow').textContent=hms(info.ms);
      stHighlightAt(info.ms);
      return;
    }
    if(ev.pointerType==='touch')return;
    if(info.gap&&info.gap.ms>1500){
      showTip(ev,'停录 '+gapLabel(info.gap.ms),'这段时间没有录音，点击会跳到最近的片段。');
      return;
    }
    const ln=lineAtMs(info.ms);
    if(ln){
      showTip(ev,hms(info.ms)+(ln.spkName?' · '+ln.spkName:''),ln.text);
      return;
    }
    const sp=spanContaining(info.ms);
    if(sp){
      showTip(ev,hms(info.ms)+' · '+(sp.spkName||'未确定'),'有声音，但这里没有识别出文字，可回听原声。');
      return;
    }
    showTip(ev,hms(info.ms),info.cl?'这里没有检测到说话声，仍可从这里开始播放原声。':'这里没有录音，点击跳到下一段录音。');
  });
  tl.addEventListener('pointerup',ev=>{
    const drag=ST.scrub;ST.scrub=null;hideTip();
    if(!drag||!ST.ready||(drag.touch&&(drag.moved||Math.abs(tl.scrollLeft-drag.left)>3)))return;
    const x=drag.moved?drag.x:timelineX(ev),info=xInfo(x);if(!info)return;
    stSeekAtMs(info.ms,drag.moved?drag.play:true);
  });
  tl.addEventListener('pointercancel',()=>{
    const d=ST.scrub;ST.scrub=null;hideTip();
    if(!d)return;
    if(d.touch)ST.manual=ST.manual||d.moved||Math.abs(tl.scrollLeft-d.left)>3;
    else if(d.play&&ST.audio.paused&&ST.curClip>=0)stPlayAt(ST.curClip,stCurrent(),true);
    else stUpdatePlayhead();
  });
  tl.addEventListener('pointerleave',hideTip);
  // 底部横向滚动条：拖动滑块平移时间轴（点击空白处先把滑块中心移过去再拖）。
  {
    const bar=$('tlHbar'),th=$('tlHthumb');let hb=null;
    const hMax=()=>Math.max(0,ST.totalW-$('tlScroll').clientWidth);
    bar.addEventListener('pointerdown',ev=>{
      if(ev.button!==0||bar.hidden)return;
      const sc=$('tlScroll'),max=hMax();if(max<=0)return;
      ev.preventDefault();ST.manual=true;hideTip();
      const r=bar.getBoundingClientRect(),bw=r.width,tw=th.getBoundingClientRect().width;
      const x=ev.clientX-r.left,cur=(clamp(sc.scrollLeft,0,max)/max)*(bw-tw);
      if(x<cur-1||x>cur+tw+1)sc.scrollLeft=clamp((x-tw/2)/Math.max(1,bw-tw),0,1)*max;
      hb={x:ev.clientX,left:sc.scrollLeft,bw,tw,max};
      bar.classList.add('drag');
      try{bar.setPointerCapture(ev.pointerId)}catch(_){}
    });
    bar.addEventListener('pointermove',ev=>{
      if(!hb)return;
      const sc=$('tlScroll'),span=hb.bw-hb.tw;if(span<=0)return;
      sc.scrollLeft=clamp(hb.left+(ev.clientX-hb.x)*hb.max/span,0,hb.max);
    });
    const hbEnd=()=>{if(!hb)return;hb=null;bar.classList.remove('drag')};
    bar.addEventListener('pointerup',hbEnd);bar.addEventListener('pointercancel',hbEnd);bar.addEventListener('lostpointercapture',hbEnd);
    bar.addEventListener('wheel',ev=>{
      if(bar.hidden)return;
      ev.preventDefault();
      const d=Math.abs(ev.deltaX)>Math.abs(ev.deltaY)?ev.deltaX:ev.deltaY;
      $('tlScroll').scrollLeft+=d*(ev.shiftKey?2:1.4);
      ST.manual=true;
    },{passive:false});
  }
  $('returnCursor').addEventListener('click',followPlayhead);
  const ov=$('ovCanvas');
  const ovTime=ev=>ST.data.from+atRatio(ev,ov)*(ST.data.to-ST.data.from);
  ov.addEventListener('pointermove',ev=>{if(ST.ready&&ev.pointerType==='mouse')showTip(ev,hms(ovTime(ev)),'点击回听附近的声音')});
  ov.addEventListener('pointerleave',hideTip);
  ov.addEventListener('click',ev=>{hideTip();if(ST.ready)stJumpToTime(ovTime(ev))});
  $('stPlay').addEventListener('click',stTogglePlay);
  $('stPrevUtt').addEventListener('click',()=>stStepSpan(-1));
  $('stNextUtt').addEventListener('click',()=>stStepSpan(1));
  $('stBack').addEventListener('click',()=>stSeekVirtual(-3));
  $('stFwd').addEventListener('click',()=>stSeekVirtual(3));
  $('stSource').addEventListener('click',()=>{
    const cl=ST.clips[ST.curClip];if(cl)openSegAt(cl.name,stCurrent(),ST.wantPlay);
  });
  $('stSpeed').addEventListener('change',()=>{
    ST.rate=+$('stSpeed').value; if(ST.audio)ST.audio.playbackRate=ST.rate;prefs.set('rate',ST.rate);
  });
  $('tlZoomIn').addEventListener('click',()=>zoomTimeline(1));
  $('tlZoomOut').addEventListener('click',()=>zoomTimeline(-1));
  $('tlZoomFit').addEventListener('click',()=>zoomTimeline(0));
  document.addEventListener('keydown',ev=>{
    if(curTab!=='studio'||!ST.ready||ev.metaKey||ev.altKey||ev.ctrlKey||ev.isComposing||document.querySelector('dialog[open]'))return;
    if(ev.target.matches('input,textarea,select,[contenteditable]'))return;
    const key=ev.key;
    if(key==='/'){ev.preventDefault();$('trSearch').focus();$('trSearch').select()}
    else if(key==='?'){ev.preventDefault();panel('shortcuts')}
    else if(key===' '){
      if(ev.target.closest('button,a')&&ev.target.matches(':focus-visible')&&ev.target.id!=='stPlay')return;
      ev.preventDefault();stTogglePlay();
    }else if(['ArrowRight','ArrowLeft'].includes(key)){
      ev.preventDefault();
      if(ev.target===ov)stJumpToTime(stPosition()+(key==='ArrowLeft'?-1:1)*60000,ST.wantPlay);
      else stSeekVirtual(key==='ArrowLeft'?-3:3);
    }else if(key==='['&&ST.ready){ev.preventDefault();stStepSpan(-1)}
    else if(key===']'&&ST.ready){ev.preventDefault();stStepSpan(1)}
    else if((ev.target===tl||ev.target===ov)&&['Home','End'].includes(key)){
      ev.preventDefault();
      if(key==='Home')stPlayAt(stNextPlayable(0),0,ST.wantPlay);
      else{const i=stLastPlayable();if(i>=0)stPlayAt(i,stClipDur(ST.clips[i]),ST.wantPlay)}
    }
  });
