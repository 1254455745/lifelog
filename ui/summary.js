  // 选择范围只改变表单，点生成按钮才提交。重试不会重复发起云端任务。
  let sumScope='day',rangeMode='all',sumConfigured=null,sumError='',sumSeq=0,rangeDraft=null,summaryLoaded=false;
  function isFullDay(it){
    const k=dashOfTs(it.from);
    return it.from===sumDayBase(k)&&it.to>=rawDayEnd(k)-1000&&it.to<=rawDayEnd(k);
  }
  function resetSummary(){
    sumScope='day';sumOpenKey=null;rangeMode='all';rangeDraft=null;
    $('sumRange').hidden=true;
    expandGenerator(sumBusy);
    $('sumList').innerHTML='<div class="skeleton"></div>';
    if(!sumBusy){$('sumProg').textContent='';$('sumProg').className='sum-prog'}
    setRange('all');
  }
  function rangeMs(){
    if(rangeMode==='all')return {from:sumDayBase(selected),to:rawDayEnd(selected)-1};
    if(rangeDraft)return rangeDraft;
    const parse=v=>{
      const p=v.split(':').map(Number);
      if(!v||p.length<2)return 0;
      const d=new Date(sumDayBase(selected));d.setHours(p[0],p[1],p[2]||0,0);return d.getTime();
    };
    const from=parse($('sumFrom').value);
    let to=parse($('sumTo').value);
    if(!from||!to||from===to)return null;
    if(to<from){const next=new Date(to);next.setDate(next.getDate()+1);to=next.getTime()}
    return {from,to};
  }
  function setRange(mode,from,to){
    rangeMode=mode;rangeDraft=from&&to?{from,to}:null;
    const all=mode==='all',clips=day?.date===selected?day.segs:[];
    if(!all){
      const last=clips[clips.length-1];
      from=from||clips[0]?.ts||sumDayBase(selected);
      to=to||(last?last.ts+Math.ceil(last.dur)*1000:rawDayEnd(selected)-1000);
      $('sumFrom').value=hms(from);$('sumTo').value=hms(to);
    }
    $('sumRange').hidden=all;
    document.querySelectorAll('[data-mode]').forEach(b=>{
      b.classList.toggle('on',b.dataset.mode===mode);b.setAttribute('aria-pressed',b.dataset.mode===mode);
    });
    if(!sumBusy)$('sumProg').textContent='';
    refreshRange();
  }
  function refreshRange(){
    const range=rangeMs();
    $('sumDayLabel').textContent=dayText(selected);
    let count=0,cross=false;
    if(range){
      count=(day?.date===selected?day.segs:[]).filter(s=>canAnalyze(s)&&s.ts<range.to&&s.ts+s.dur*1000>range.from).length;
      cross=range.to>=rawDayEnd(selected);
    }
    let hint=!range?'请填写不同的起止时间。':cross?'结束于次日 '+hms(range.to):count?'包含 '+count+' 段录音':'所选时段没有录音';
    if(rangeMode==='all'&&count)hint+=' · '+longTime(sumDur(day.segs.filter(canAnalyze)));
    if(phoneLocal())hint='请先连接 Mac，再生成总结。';
    else if(phoneHost()&&!count&&day?.segs.length&&!cross)hint='请先把所选时段的录音同步到 Mac。';
    $('sumHint').textContent=hint;
    $('summaryKey').hidden=!!S?.readOnly||phoneLocal()||sumConfigured!==false;
    if(S?.readOnly)$('sumPrivacy').textContent='本机预览可以查看已有总结和原文。生成总结需要在正式版进行。';
    $('btnSum').disabled=sumBusy||phoneLocal()||S?.readOnly||sumConfigured===false||!range||(!count&&!cross)||!connectionOK||dayPending;
    $('btnSumText').textContent=sumBusy?'生成中…':'生成总结';
    for(const b of document.querySelectorAll('#generator input,#sumRangeMode button'))b.disabled=sumBusy;
    for(const b of document.querySelectorAll('.sum-regen'))b.disabled=sumBusy||phoneLocal()||!!S?.readOnly||sumConfigured===false||!connectionOK;
  }
  function expandGenerator(on){$('genToggle').setAttribute('aria-expanded',on?'true':'false')}
  $('genToggle').addEventListener('click',()=>expandGenerator($('genToggle').getAttribute('aria-expanded')!=='true'));
  function focusGenerator(){
    expandGenerator(true);
    requestAnimationFrame(()=>{
      $('generator').scrollIntoView({block:'nearest',behavior:preferScroll()});
      if(!$('btnSum').disabled)$('btnSum').focus({preventScroll:true});
    });
  }
  function renderSumList(){
    if(!selected)return;
    const el=$('sumList'),shown=sumScope==='day'?sumItems.filter(x=>dashOfTs(x.from)===selected):sumItems;
    $('sumCount').textContent=shown.length+' 条';
    document.querySelectorAll('[data-scope]').forEach(b=>{b.classList.toggle('on',b.dataset.scope===sumScope);b.setAttribute('aria-pressed',b.dataset.scope===sumScope)});
    if(!summaryLoaded&&!sumError){el.innerHTML='<div class="skeleton"></div>';return}
    if(!shown.length){
      if(phoneLocal())el.innerHTML=stateBlock('sum','总结保存在 Mac 上','连接后会自动刷新。现在可以在录音库回听手机里的录音。','seg','打开录音库');
      else if(sumError)el.innerHTML=stateBlock('sum','暂时无法读取总结',sumError,'reloadSummary','重试');
      else if(sumItems.length)el.innerHTML=stateBlock('sum','这一天还没有总结','可选择录音时段生成，或查看其他日期的总结。','allSummary','查看全部日期');
      else el.innerHTML=stateBlock('sum','还没有总结','选择时段后，点击“生成总结”进行整理。',day?.segs.length?'generator':'latest',day?.segs.length?'选择时段':'查看录音日');
      return;
    }
    if(sumOpenKey==null||sumOpenKey!==''&&!shown.some(x=>sumKey(x)===sumOpenKey))sumOpenKey=sumKey(shown[0]);
    el.innerHTML=shown.map(it=>{
      const k = sumKey(it), open = k===sumOpenKey;
      const view = sumView[k] || 'note';
      const t = sumTitle(it);
      const c = it.created || Date.now();
      const prev = sumPreview(it.summary||'');
      return '<div class="sum-item'+(open?' open':'')+'" data-sk="'+k+'" data-view="'+view+'">'+
        '<div class="sum-row" role="button" tabindex="0" data-sk="'+k+'" aria-expanded="'+(open?'true':'false')+'">'+
          '<div class="s-ic"><svg viewBox="0 0 24 24"><path d="M11 3.2l1.7 4.3 4.3 1.7-4.3 1.7L11 15.2 9.3 10.9 5 9.2l4.3-1.7L11 3.2zm7.2 9.3l.9 2.2 2.2.9-2.2.9-.9 2.2-.9-2.2-2.2-.9 2.2-.9.9-2.2zM5.2 15.4l.7 1.7 1.7.7-1.7.7-.7 1.7-.7-1.7-1.7-.7 1.7-.7.7-1.7z"/></svg></div>'+
          '<div class="s-t"><b>'+escHtml(t)+'</b><small>'+(it.segs?it.segs.length:0)+' 段录音'+
            (it.chars?(' · 转写 '+it.chars+' 字'):'')+'</small>'+
            (prev?'<div class="s-prev">'+escHtml(prev)+'</div>':'')+
          '</div>'+
          '<div class="s-chev"><svg viewBox="0 0 24 24"><path d="M9 5l7 7-7 7" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/></svg></div>'+
        '</div>'+
        '<div class="sum-body">'+
          '<div class="sum-tabs" role="tablist">'+
            '<button type="button" class="sum-tab'+(view==='note'?' on':'')+'" role="tab" aria-selected="'+(view==='note')+'" data-sum-view="note" data-sk="'+k+'">智能纪要</button>'+
            '<button type="button" class="sum-tab'+(view==='full'?' on':'')+'" role="tab" aria-selected="'+(view==='full')+'" data-sum-view="full" data-sk="'+k+'">完整内容</button>'+
          '</div>'+
          '<div class="sum-pane pane-note"><div class="sum-res">'+mdLite(it.summary||'')+'</div></div>'+
          '<div class="sum-pane pane-full">'+fullInner(it)+'</div>'+
          '<div class="sum-foot"><div class="sum-meta">'+escHtml(t)+' · '+(it.segs?it.segs.length:0)+' 段录音'+
            (it.chars?(' · 转写 '+it.chars+' 字'):'')+' · 生成于 '+mdDate(c)+' '+hhmm(c).slice(0,5)+'</div>'+
            '<button type="button" class="sum-regen" data-regen-from="'+it.from+'" data-regen-to="'+it.to+'">重新生成</button></div>'+
        '</div>'+
      '</div>';
    }).join('');
    el.querySelectorAll('.sum-item.open[data-view="full"]').forEach(it=>ensureFull(it));
    if(sumError)el.insertAdjacentHTML('afterbegin','<div class="notice">当前显示上次读取的总结。<button class="link" data-action="reloadSummary">重试</button></div>');
    refreshRange();
  }
  function switchScope(scope){
    if(scope===sumScope)return;
    sumScope=scope;sumOpenKey=scope==='all'?'':null;
    renderSumList();
  }
  function showSummary(){
    sumScope='day';sumOpenKey=daySummary()?sumKey(daySummary()):null;
    if(sumOpenKey)sumView[sumOpenKey]='note';
    showTab('sum');
    if(!sumOpenKey&&day?.segs.length)focusGenerator();
  }
  $('sumList').addEventListener('click',async ev=>{
    const jump=ev.target.closest('[data-jump-t]');
    if(jump){
      const t=Number(jump.dataset.jumpT);if(t)openStudioAt(t,jump.dataset.jumpName,true);return;
    }
    const regen=ev.target.closest('[data-regen-from]');
    if(regen){
      if(sumBusy)return;
      const f=Number(regen.dataset.regenFrom),to=Number(regen.dataset.regenTo);
      const date=dashOfTs(f);
      if(date!==selected){selectDate(date);sumOpenKey=f+'-'+to}
      setRange(isFullDay({from:f,to})?'all':'custom',f,to);
      focusGenerator();return;
    }
    const tab=ev.target.closest('[data-sum-view]');
    if(tab){
      const k=tab.dataset.sk,v=tab.dataset.sumView,item=tab.closest('.sum-item');
      sumView[k]=v;item.dataset.view=v;
      item.querySelectorAll('.sum-tab').forEach(b=>{const on=b.dataset.sumView===v;b.classList.toggle('on',on);b.setAttribute('aria-selected',on)});
      if(v==='full')ensureFull(item);return;
    }
    const retry=ev.target.closest('[data-full-retry]');
    if(retry){delete fullCache[retry.dataset.fullRetry];ensureFull(retry.closest('.sum-item'));return}
    const row=ev.target.closest('.sum-row');if(!row)return;
    const k=row.dataset.sk;
    sumOpenKey=sumOpenKey===k?'':k;
    renderSumList();
    const head=$('sumList').querySelector('.sum-row[data-sk="'+k+'"]');
    if(head){head.focus({preventScroll:true});head.scrollIntoView({block:'nearest'})}
  });
  $('sumList').addEventListener('keydown',ev=>{
    if(ev.target.matches('.sum-row')&&(ev.key==='Enter'||ev.key===' ')){ev.preventDefault();ev.target.click()}
    if(ev.target.matches('.sum-tab')&&['ArrowLeft','ArrowRight'].includes(ev.key)){
      ev.preventDefault();const next=ev.target.parentElement.querySelector('.sum-tab:not(.on)');next.focus();next.click();
    }
  });
  async function loadSummaries(keepOpen=true){
    const id=++sumSeq;
    if(phoneLocal()){
      sumError='';summaryLoaded=true;sumConfigured=null;
      if(curTab==='sum')renderSumList();
      showRecap();refreshRange();return;
    }
    try{
      const d=await request('/api/summaries');
      if(id!==sumSeq)return;
      if(!Array.isArray(d.items))throw new Error('服务暂时不可用');
      const changed=!!sumError||!summaryLoaded||!keepOpen||JSON.stringify(sumItems)!==JSON.stringify(d.items);
      sumError='';summaryLoaded=true;sumConfigured=d.configured??null;
      sumItems=d.items;
      if(!keepOpen)sumOpenKey=null;
      if(changed&&curTab==='sum')renderSumList();
      if(d.progress?.running&&!sumBusy&&d.progress?.result?.from){
        const res=d.progress.result;
        sumJob={from:res.from,to:res.to};setSumBusy(true);startSumPoll();
      }
    }catch(e){
      if(id!==sumSeq)return;
      sumError=textOf(e);
      if(curTab==='sum')renderSumList();
    }
    showRecap();refreshRange();
  }
  function initSummary(){if(!sumInit){sumInit=true;loadSummaries(false)}}
  function sumProgHtml(p){
    if(p.phase==='loading_model') return '<i class="sum-spin"></i>首次加载本地语音模型…';
    if(p.phase==='transcribing') return '<i class="sum-spin"></i>正在电脑本地转写录音 '+(p.done||0)+'/'+(p.total||0)+' 段（长录音需要较久，可以稍后再回来看）…';
    if(p.phase==='summarizing'){
      if((p.total||0) > 1) return '<i class="sum-spin"></i>正在分段提炼要点 '+(p.done||0)+'/'+p.total+'…';
      return '<i class="sum-spin"></i>正在让 DeepSeek 汇总生成总结…';
    }
    if(p.phase==='merging') return '<i class="sum-spin"></i>分段要点较多，正在合并要点 '+(p.done||0)+'/'+(p.total||0)+'…';
    return '<i class="sum-spin"></i>正在准备…';
  }
  function setSumBusy(b){
    sumBusy=b;if(b)expandGenerator(true);refreshRange();
  }
  function stopSumPoll(){clearTimeout(sumPoll);sumPoll=null}
  function finishSummary(error){
    stopSumPoll();setSumBusy(false);sumJob=null;
    $('sumProg').className='sum-prog'+(error?' err':'');
    $('sumProg').textContent=error||'已保存到总结列表。';
    toast(error?'总结生成失败':'总结已生成');
    showRecap();
  }
  function startSumPoll(){
    stopSumPoll();
    const job=sumJob;
    let failures=0;
    const poll=async()=>{
      if(!job||job!==sumJob)return;
      try{
        const d=await request('/api/summarize/progress');
        if(job!==sumJob)return;
        const p=d.progress||{},res=p.result||{};
        failures=0;
        if(p.running){$('sumProg').innerHTML=sumProgHtml(p);sumPoll=setTimeout(poll,1600);return}
        if(res.ok&&res.from===job.from&&res.to===job.to){
          const k=sumKey(job);
          delete fullCache[k];sumView[k]='note';
          if(selected===dashOfTs(job.from)||sumScope==='all')sumOpenKey=k;
          await loadSummaries(true);
          finishSummary('');
          if(sumError)$('sumProg').textContent='总结已生成，刷新列表后可查看。';
          else if(curTab==='sum')renderSumList();
        }else finishSummary(res.err||'未获取到生成结果，请先检查已存总结。');
      }catch(e){
        if(job!==sumJob)return;
        $('sumProg').textContent='正在重新连接，任务会继续在 Mac 上运行。';
        sumPoll=setTimeout(poll,Math.min(12000,2000*(++failures)));
      }
    };
    poll();
  }
  async function askSummary(){
    if(sumBusy||S?.readOnly||$('btnSum').disabled)return;
    const job=rangeMs();if(!job)return;
    const existing=sumItems.some(it=>sumKey(it)===sumKey(job));
    if(existing&&!await confirmAction('重新生成这条总结？','将用新的总结替换 '+sumTitle(job)+' 的已存内容。所选时段的文字和地点信息会发送至 DeepSeek。','重新生成'))return;
    sumJob=job;setSumBusy(true);$('sumProg').className='sum-prog';$('sumProg').innerHTML=sumProgHtml({});showRecap();
    try{
      const result=await request('/api/summarize/start',job,30000);
      if(result.ok)startSumPoll();
    }catch(e){finishSummary(textOf(e))}
  }
  $('sumScope').addEventListener('click',ev=>{const b=ev.target.closest('[data-scope]');if(b)switchScope(b.dataset.scope)});
  $('sumRangeMode').addEventListener('click',ev=>{const b=ev.target.closest('[data-mode]');if(b)setRange(b.dataset.mode)});
  $('sumRange').addEventListener('input',()=>{rangeDraft=null;refreshRange()});
  $('btnSum').addEventListener('click',askSummary);
