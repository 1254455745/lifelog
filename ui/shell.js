  // 页面、日期与异步请求只有一份状态。历史记录不改变设备的实时状态。
  const titles={home:'概览',studio:'录音工作台',loc:'位置轨迹',seg:'录音库',sum:'行程总结',rep:'活动日报'};
  const hasTab=t=>Object.prototype.hasOwnProperty.call(titles,t);
  const phoneHost=()=>S?.host==='phone';
  const phoneLocal=()=>phoneHost()&&S.macOnline===false;
  const canAnalyze=x=>!phoneLocal()&&(!phoneHost()||!!x?.has_mac);
  let pausedApp=false;
  const weekdays=['周日','周一','周二','周三','周四','周五','周六'];
  const safeName=n=>/^rec_\d{8}_\d{6}\.m4a$/.test(n);
  const safeDate=s=>/^\d{4}-\d{2}-\d{2}$/.test(s)&&dashOfTs(sumDayBase(s))===s&&s<=todayDash();
  const dayText=s=>{const d=new Date(sumDayBase(s));return (s.slice(0,4)===todayDash().slice(0,4)?'':d.getFullYear()+'年')+(d.getMonth()+1)+'月'+d.getDate()+'日 '+weekdays[d.getDay()]};
  const twod=n=>pad(Math.max(0,Math.floor(n)));
  const minutes=sec=>{sec=Math.round(sec||0);return (sec>=3600?Math.floor(sec/3600)+':':'')+twod(sec%3600/60)+':'+twod(sec%60)};
  const longTime=sec=>{sec=Math.round(sec||0);return (sec>=3600?Math.floor(sec/3600)+' 小时 ':'')+(sec>=60?Math.floor(sec%3600/60)+' 分 ':'')+sec%60+' 秒'};
  const sumDur=clips=>clips.reduce((n,x)=>n+(Number(x.dur)||0),0);
  const rawDayEnd=date=>sumDayBase(dashShift(date,1));
  const clamp=(v,a,b)=>Math.max(a, Math.min(b,v));
  const reduced=()=>matchMedia('(prefers-reduced-motion: reduce)').matches;
  const preferScroll=()=>reduced()?'auto':'smooth';
  const prefs={
    get(k,f=''){try{return localStorage.getItem('lifelog.'+k)??f}catch(_){return f}},
    set(k,v){try{localStorage.setItem('lifelog.'+k,String(v))}catch(_){}}
  };
  const textOf=e=>(e&&e.name==='AbortError')?'请求超时，请稍后重试':String(e&&e.message||'读取失败，请重试').replace(/^Failed to fetch$|^Load failed$/,'服务连接中断，请检查网络');
  async function request(url,body,timeout=14000){
    const c=new AbortController(), timer=setTimeout(()=>c.abort(),timeout);
    const opt={cache:'no-store',signal:c.signal};
    if(body!==undefined) Object.assign(opt,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
    try{
      const r=await fetch(url,opt), out=await r.json();
      if(!r.ok||!out||out.ok===false)throw new Error(out?.err||'请求失败，请稍后重试');
      return out;
    }finally{clearTimeout(timer)}
  }
  let curTab='home', selected='', day=null, activeMonth='', knownDays={}, daySeq=0, dayPending=false, stateLoading=false, stateTimer=0;
  let daySig='', calSig='', latestDay='', firstFetch=true, connectionOK=false, firstDay=true;
  const emptyDay=ymd=>({date:ymd,from:sumDayBase(ymd),to:rawDayEnd(ymd),segs:[],points:[],loc_points:0});
  function toast(msg){
    const t=$('toast'),host=document.querySelector('dialog[open]')||document.body;
    if(t.parentElement!==host)host.appendChild(t);
    t.textContent=msg;t.classList.add('show');
    clearTimeout(t._h);t._h=setTimeout(()=>t.classList.remove('show'),3000);
  }
  function confirmAction(title,message,label,danger=false){
    const q=$('ask');
    if(!q.showModal)return Promise.resolve(window.confirm(title+'\n'+message));
    $('askTitle').textContent=title;$('askText').textContent=message;
    $('askOK').textContent=label;$('askOK').className='btn primary'+(danger?' danger':'');
    q.returnValue='';q.showModal();
    return new Promise(resolve=>q.addEventListener('close',()=>resolve(q.returnValue==='yes'),{once:true}));
  }
  function closePanels(){
    document.querySelectorAll('dialog[open]').forEach(el=>{if(el.id!=='ask')el.close()});
  }
  function panel(id){
    const name=({devices:'设备与同步',voice:'我的声纹',shortcuts:'键盘快捷键'})[id];if(!name)return;
    closePanels();
    $('drawerTitle').textContent=name;
    document.querySelectorAll('.drawer-page').forEach(el=>el.hidden=el.id!==id);
    $('drawer').showModal();
  }
  function stateBlock(kind,heading,detail='',action='',title=''){
    return '<div class="empty">'+icon(kind,30)+'<b>'+escHtml(heading)+'</b>'+(detail?'<p>'+escHtml(detail)+'</p>':'')+
      (action?'<button class="btn outline" data-action="'+action+'">'+escHtml(title)+'</button>':'')+'</div>';
  }
  function emptyAudio(label='这一天没有录音'){
    const latest=latestDay&&latestDay!==selected;
    return stateBlock('headset',label,latest?'可从日历中选择带蓝点的日期。':'手表录音同步后会显示在这里。',latest?'latest':'home',latest?'查看最近录音':'回到概览');
  }
  function readRoute(){
    const [page,params]=location.hash.slice(1).split('?');
    const d=new URLSearchParams(params).get('date');
    return {tab:hasTab(page)?page:'home',date:safeDate(d)?d:''};
  }
  function route(mode='push'){
    const next='#'+curTab+(selected?'?date='+selected:'');
    if(mode==='skip'||location.hash===next)return;
    try{history[mode+'State'](null,'',next)}catch(_){location.hash=next}
  }
  function collectDates(){
    const days={...(S?.audioDays||{})}, local={};
    for(const seg of S?.segs||[]){
      const k=dashOfTs(seg.ts);local[k]=(local[k]||0)+1;
    }
    for(const [k,n] of Object.entries(local))days[k]=Math.max(n,days[k]||0);
    knownDays=days;
    latestDay=Object.keys(days).filter(k=>safeDate(k)&&days[k]).sort().pop()||'';
  }
  function shiftMonth(date,n){
    const y=+date.slice(0,4),m=+date.slice(5,7);
    return dashOfTs(new Date(y,m-1+n,1,12)).slice(0,7);
  }
  function calendarHTML(month){
    const first=month+'-01', firstD=new Date(sumDayBase(first)), now=todayDash();
    const left=(firstD.getDay()+6)%7, lastDay=new Date(firstD.getFullYear(),firstD.getMonth()+1,0).getDate();
    let html='<header class="cal-head"><b>'+firstD.getFullYear()+'年'+(firstD.getMonth()+1)+'月</b>'+
      '<button aria-label="上个月" data-month="-1">'+icon('left',16)+'</button><button aria-label="下个月" data-month="1" '+(month>=now.slice(0,7)?'disabled':'')+'>'+icon('right',16)+'</button></header>'+
      '<div class="cal-grid">'+Array.from('一二三四五六日').map(k=>'<span>'+k+'</span>').join('');
    const count=Math.ceil((lastDay+left)/7)*7;
    for(let i=0;i<count;i++){
      const date=dashShift(first,i-left),n=knownDays[date]||0;
      const cls=[date===selected?'picked':'',date===now?'today':'',n?'has':'',date.slice(0,7)!==month?'out':''].join(' ');
      const label=dayText(date)+(date===now?' 今天':'')+(n?' · '+n+' 段录音':'');
      html+='<button class="'+cls+'" data-date="'+date+'" aria-label="'+label+'" title="'+label+'" aria-pressed="'+(selected===date)+'" '+(date>now?'disabled':'')+'>'+Number(date.slice(-2))+'</button>';
    }
    return html+'</div>';
  }
  function updateHeader(){
    const today=todayDash(), date=selected||today;
    document.body.classList.toggle('date-long',date.slice(0,4)!==today.slice(0,4));
    $('date').textContent=dayText(date);
    $('dayNext').disabled=$('dayToday').disabled=date>=today;
    const name=titles[curTab];
    $('navCrumb').textContent=matchMedia('(max-width:650px)').matches?({studio:'工作台',loc:'位置',sum:'总结',rep:'日报'})[curTab]||name:name;
    document.title=name+' · '+dayText(date)+' · 行程记录';
    if(!activeMonth)activeMonth=date.slice(0,7);
    const sig=[activeMonth,date,today,JSON.stringify(knownDays)].join('|');
    if(calSig!==sig){
      calSig=sig;
      $('sideCal').innerHTML=$('popupCal').innerHTML=calendarHTML(activeMonth);
    }
  }
  function openCalendar(){
    activeMonth=selected.slice(0,7);updateHeader();
    const d=$('datePopup'),r=$('dateBtn').getBoundingClientRect();
    d.style.top=(r.bottom+10)+'px';d.style.left=clamp(r.left+r.width/2-156,9,innerWidth-321)+'px';
    d.showModal();$('dateBtn').setAttribute('aria-expanded','true');
    const pick=d.querySelector('.picked');if(pick)pick.focus({preventScroll:true});
  }
  $('datePopup').addEventListener('close',()=>{$('dateBtn').setAttribute('aria-expanded','false');activeMonth=selected.slice(0,7);updateHeader()});
  function dataFor(dayStr){
    return (S?.segs||[]).filter(s=>safeName(s.name)&&dashOfTs(s.ts)===dayStr);
  }
  function signature(){
    const a=dataFor(selected), last=S?.today?.last_loc;
    return [selected,S?.macOnline,knownDays[selected]||0,...a.map(s=>[s.name,s.size,s.has_mac,s.has_phone].join(':')),...(selected===todayDash()?[S?.today?.loc_points,last?.t,S?.localLastPoint]:[])].join('|');
  }
  function combineDay(base){
    const d=Object.assign(emptyDay(selected),base), segs=new Map();
    const phone=phoneHost(),indexed=phone&&typeof base.phoneOffline==='boolean'&&!base.error;
    for(const seg of d.segs||[]){
      if(!safeName(seg.name)||dashOfTs(seg.ts)!==selected)continue;
      if(phoneLocal()&&!seg.has_phone)continue;
      segs.set(seg.name,{...seg,has_mac:seg.has_mac??!d.phoneOffline,has_phone:!!seg.has_phone});
    }
    for(const s of dataFor(selected)){
      if(phoneLocal()&&!s.has_phone)continue;
      const cache=segs.get(s.name);
      if(indexed)continue;
      segs.set(s.name,{...s,...cache,has_mac:!!(s.has_mac||cache?.has_mac),has_phone:!!(s.has_phone??cache?.has_phone)});
    }
    d.segs=Array.from(segs.values()).sort((a,b)=>a.ts-b.ts);
    if(phone&&selected===todayDash()&&!d.points?.length&&S.today?.points?.length)Object.assign(d,{points:S.today.points,last_loc:S.today.last_loc,loc_points:S.today.loc_points});
    return d;
  }
  function refreshPage(){
    if(!day||day.date!==selected)return;
    if(curTab==='home')renderHome();
    else if(curTab==='loc')syncMap();
    else if(curTab==='seg')renderSegs();
    else if(curTab==='sum'){refreshRange();renderSumList()}
    else if(curTab==='rep')renderReportPage();
  }
  async function loadDay(force=false){
    const sig=signature();
    if(!force&&sig===daySig&&!day?.error)return;
    daySig=sig;
    const seq=++daySeq,date=selected;
    dayPending=true;
    $('main').setAttribute('aria-busy','true');
    const old=day;
    let data;
    try{
      data=await request('/api/day?date='+date);
      if(data.date&&data.date!==date)throw new Error('返回日期与选择的日期不一致');
    }catch(e){
      data={...(old?.date===date?old:{}),error:textOf(e)};
    }
    if(seq!==daySeq||selected!==date)return;
    dayPending=false;$('main').removeAttribute('aria-busy');
    const was=day;
    day=combineDay(data);
    $('dayError').hidden=!day.error;
    $('dayError').innerHTML=day.error?'<span>'+escHtml(day.error)+' · 部分数据可能不完整</span><button class="link" data-action="reloadDay">重试</button>':'';
    if(!day.error&&day.segs.length&&knownDays[date]!==day.segs.length){knownDays[date]=day.segs.length;updateHeader()}
    if(curTab==='sum'&&firstDay&&rangeMode==='all')setRange('all');
    firstDay=false;
    refreshPage();
    const clipSig=d=>JSON.stringify(d.segs.map(s=>[s.name,s.size,s.has_mac]));
    const changed=was?.date===date&&clipSig(was)!==clipSig(day);
    if(changed&&ST.ready&&ST.date===date){
      if(curTab==='studio'&&!ST.wantPlay)stReloadKeepPos();
      else{ST.dirty=true;if(curTab==='studio')stShowWarning('录音列表有更新。','刷新时间轴')}
    }
  }
  function selectDate(ymd,mode='push'){
    if(!safeDate(ymd))return;
    closePanels();
    const changed=ymd!==selected;
    selected=ymd;activeMonth=ymd.slice(0,7);
    updateHeader();route(mode);
    if(!changed)return;
    firstDay=true;window.scrollTo(0,0);
    stopSingle();resetLibrary();resetMap();resetStudio();resetSummary();resetReport();
    day=null;daySig='';daySeq++;dayPending=false;
    $('dayError').hidden=true;
    $('recentList').innerHTML='<div class="skeleton"></div>';
    $('recapText').innerHTML=$('homeLoc').innerHTML='';
    for(const id of ['stMin','stFiles','stLines','stLoc'])$(id).textContent='—';
    paintHomeWave();
    $('homeStudioGo').disabled=false;
    if(curTab==='studio'&&!firstFetch)stOnShow();
    if(!firstFetch)loadDay(true);
  }
  function showTab(t,mode='push'){
    if(!hasTab(t))t='home';
    closePanels();
    const prev=curTab;
    if(prev!==t){
      if(prev==='studio')stOnHide();
      if(prev==='seg')stopSingle();
      if(prev==='loc')stopLocRequests();
      if(prev==='rep')repOnHide();
    }
    curTab=t;
    document.querySelectorAll('.tabpage').forEach(el=>el.classList.toggle('on',el.id==='page-'+t));
    document.querySelectorAll('[data-tab]').forEach(b=>{
      const active=b.dataset.tab===t;
      b.classList.toggle('on',active);
      if(active)b.setAttribute('aria-current','page');else b.removeAttribute('aria-current');
    });
    updateHeader();route(mode);
    if(prev!==t)window.scrollTo(0,0);
    if(firstFetch)return;
    if(t==='studio')stOnShow();
    else{
      if(t==='loc')mapKey='';
      refreshPage();
      if(t==='sum')loadSummaries(true);
      if(t==='rep')repOnShow();
      if(t==='seg')requestAnimationFrame(redrawPlayer);
    }
  }
  async function load(force=false){
    if(stateLoading&&force!==true)return;
    if((document.hidden||pausedApp)&&force!==true&&!firstFetch)return;
    const seq=++load.seq;
    stateLoading=true;
    try{
      const d=await request('/api/phone/state',undefined,8000);
      if(seq!==load.seq)return;
      const recovered=!connectionOK,switched=!!S&&S.macOnline!==d.macOnline;
      connectionOK=true;
      S=d;offset=(d.now||Date.now())-Date.now();
      document.body.classList.toggle('app-phone',phoneHost());
      if(switched){
        daySig='';locLogKey='';tilesKey='';mapKey='';updNextAt=0;
        loadSummaries();
        if(phoneLocal()){
          if(ST.ready||ST.loading)resetStudio();
          if(curTab==='studio')stOnShow();
        }
      }
      if(pending){
        const st=d.watch?.state;
        if((pending==='start'&&st==='recording')||(pending==='stop'&&st==='idle')||pending==='sync')pending=null;
        else if(Date.now()>pendingUntil){pending=null;toast('手表尚未确认，请检查连接')}
      }
      $('serviceError').hidden=true;
      collectDates();
      if(firstFetch){
        firstFetch=false;
        const explicit=readRoute().date;
        const chosen=explicit||((d.online&&d.watch?.state==='recording')||d.today?.seg_count||d.today?.loc_points?todayDash():latestDay||todayDash());
        if(selected!==chosen)selectDate(chosen,'replace');
        else{route('replace');loadDay(true);if(curTab==='studio')stOnShow()}
        initSummary();
      }else if(force===true||switched||!dayPending&&(recovered||signature()!==daySig)){
        await loadDay(force===true||recovered||switched);
        if(seq!==load.seq)return;
        if((switched||recovered)&&curTab==='studio'&&!ST.loading&&!ST.ready)stOnShow();
      }
      render();
    }catch(e){
      if(seq!==load.seq)return;
      connectionOK=false;
      $('serviceError').hidden=false;
      $('serviceText').textContent='服务未连接';$('serviceDot').className='live-dot';
      $('sideSub').textContent='未连接';$('sideDot').className='live-dot';
      $('btnConnect').disabled=$('btnBt').disabled=$('btnSync').disabled=$('btnMain').disabled=true;
      $('btBar').hidden=true;
      $('pillText').textContent='服务未连接';$('caption').textContent='请检查本地服务，连接恢复后会自动刷新。';
      if(firstFetch)$('recentList').innerHTML=stateBlock('refresh','无法读取记录','请确认行程记录服务正在运行。','retry','重新连接');
      if(e instanceof TypeError&&e.message!=='Failed to fetch'&&e.message!=='Load failed')console.error(e);
    }finally{
      if(seq===load.seq){
        stateLoading=false;clearTimeout(stateTimer);
        const interval=S?.bt?.connecting||S?.bt?.progress>=0?780:S?.online||pending?1600:
          phoneHost()&&(curTab==='home'||$('drawer').open)?2200:curTab==='home'?4200:9000;
        if(!pausedApp)stateTimer=setTimeout(load,connectionOK?interval:3600);
      }
    }
  }
  load.seq=0;
  async function refreshAll(){
    $('refresh').classList.add('busy');
    await load(true);
    if(connectionOK)await loadSummaries(true);
    if(connectionOK)await loadReports(false);
    if(curTab==='studio'&&!ST.loading)stReloadKeepPos();
    if(curTab==='loc'){locLogKey='';mapKey='';tilesKey='';syncMap()}
    $('refresh').classList.remove('busy');
    if(connectionOK&&!day?.error)toast('记录已刷新');
  }
