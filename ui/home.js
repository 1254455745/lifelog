  function linkDetails(bt){
    const hint=S.online?S.watch?.btHint:'';
    const progress=bt.connected&&Number.isFinite(bt.progress)&&bt.progress>=0;
    const last=bt.lastSeen?(dashOfTs(bt.lastSeen)===todayDash()?'':mdDate(bt.lastSeen)+' ')+hmInput(bt.lastSeen):'';
    const received=bt.received&&dashOfTs(bt.received)===todayDash()?hmInput(bt.received):'';
    if(bt.connected){
      const description=bt.origin==='phone'?'手机已通过蓝牙连接手表。':'手表已通过蓝牙连接手机。';
      return {progress,sub:progress?'正在接收手表录音 · '+bt.progress+'%':bt.fileError||description+(received?'最近收到录音 '+received+'。':''),title:'蓝牙直连'};
    }
    if(bt.connecting)return {busy:true,button:'连接中…',title:'正在连接',sub:'正在等待手表回应，请保持两端的「行程记录」打开。'};
    const reason=bt.reason||'waiting';
    let sub=bt.status||'打开手表上的「行程记录」，在手机上选择已配对的手表。';
    let button='连接手表',title=last?'上次连接 '+last:'等待连接';
    if(reason==='permission'){button='允许访问';title='需要权限'}
    else if(reason==='off'){button='打开蓝牙';title='蓝牙已关闭'}
    else if(reason==='unpaired'||reason==='le'){button='蓝牙设置';title='检查配对'}
    else if(reason==='unsupported'){button='设置热点';title='蓝牙不可用'}
    else if(reason==='retry'||reason==='timeout'||reason==='handshake'){
      button='重新连接';
      if(reason!=='retry')title='未收到回应';
    }
    if(!['permission','off','unsupported','unpaired','le'].includes(reason)){
      if(hint==='permission')sub='请在手表上允许「行程记录」访问附近的设备。';
      else if(hint==='off')sub='手表上的蓝牙已关闭，请先在手表上打开蓝牙。';
      else if(hint==='pair')sub='手表未找到已配对的手机，请在系统蓝牙中检查配对。';
    }
    return {button,title,sub};
  }
  function chooseWatch(){
    if(!connectionOK||!phoneHost()||S.readOnly||S.bt?.connecting||S.bt?.connected)return;
    const host=window.AndroidHost;
    try{
      if(['unpaired','le'].includes(S.bt?.reason)&&host.bluetoothSettings)host.bluetoothSettings();
      else if(S.bt?.reason==='unsupported')host.openHotspot();
      else host.connectWatch();
    }catch(_){toast('请在手机系统设置中检查蓝牙和附近的设备权限')}
  }
  $('btnBt').addEventListener('click',chooseWatch);
  $('btnConnect').addEventListener('click',chooseWatch);
  window.addEventListener('lifelog-connect',()=>{
    if(!phoneHost()||S.bt?.connected)return;
    S.bt={...S.bt,connecting:true};render();
    setTimeout(()=>load(true),300);
  });
  // 设备控制永远读取实时状态，日期只影响回看数据。
  function render(){
    if(!S||!connectionOK)return;
    const isPhoneHost=phoneHost(),local=phoneLocal();
    const host=isPhoneHost&&window.AndroidHost;
    $('phoneMode').hidden=!local;
    $('rowBt').hidden=$('rowMacToPhone').hidden=$('rowPhoneToMac').hidden=!isPhoneHost;
    $('rowApk').hidden=isPhoneHost||!!S.readOnly;
    $('rowHotspot').hidden=!host?.openHotspot;
    $('rowBg').hidden=!host?.isBackgroundReceiver;
    $('rowLocAll').hidden=!host?.isLocAll;
    $('rowAccess').hidden=!host?.openPermissions;
    const bt=S.bt||{},link=isPhoneHost?linkDetails(bt):{};
    const allowConnect=!!host?.connectWatch&&!S.readOnly&&!bt.connected;
    const offerConnect=allowConnect&&(!S.online||S.transport==='mac');
    $('btnConnect').hidden=!offerConnect;
    $('btnBt').hidden=!allowConnect;
    $('btnMain').hidden=$('btnSync').hidden=offerConnect;
    $('btnConnect').disabled=$('btnBt').disabled=!!link.busy;
    $('connectText').textContent=$('btnBt').textContent=link.button||'连接手表';
    $('btBar').hidden=!link.progress;
    if(link.progress)$('btBar').value=bt.progress;
    if(isPhoneHost){
      $('btDot').className='live-dot '+(bt.connected?'on':bt.listening===false?'warn':'');
      $('btSub').textContent=link.sub;
      if(host?.isBackgroundReceiver){
        const on=!!host.isBackgroundReceiver();
        $('btnBg').setAttribute('aria-checked',on?'true':'false');
        $('bgSub').textContent=on?'锁屏后继续接收手表数据，通知栏会保留接收提醒。':'仅在使用应用时接收。开启后锁屏也能同步。';
      }
      if(host?.isLocAll){
        const on=!!host.isLocAll();
        $('btnLocAll').setAttribute('aria-checked',on?'true':'false');
        $('locAllSub').textContent=on?'全天用手机的 Wi-Fi / 基站 / GPS 记位置，楼里和地铁站内也能记到大致位置；锁屏也继续。'
          :'关闭。开启后楼里、地下也有大致位置（耗电略增，通知栏会保留提示）。';
      }
      if(host?.openPermissions){
        const near=host.hasNearby(),loc=host.hasLocation();
        $('accessText').textContent='附近的设备'+(near?'已允许':'未允许')+' · 位置'+(loc?'已允许':'未允许');
      }
      for(const id of ['btnBackfill','btnPush'])$(id).disabled=local||!!$(id).dataset.busy;
    }
    const dm=S.daemon,sec=Math.max(0,Math.floor(dm?.server?.uptime||0));
    const up=sec>=3600?Math.floor(sec/3600)+' 小时 '+Math.floor(sec%3600/60)+' 分钟':sec>=60?Math.floor(sec/60)+' 分钟':sec+' 秒';
    $('daemonDot').className='live-dot '+(local?'':dm?.server?.ok?'on':'warn');
    $('daemonLine').textContent=local?'未连接 Mac。手机本地的录音仍可播放或保存。':dm?.server?
      '已运行 '+up+(dm.wifi?' · Wi-Fi 监测'+(dm.wifi.ok?'正常':'未运行'):''):isPhoneHost?'已连接 Mac':'暂时无法读取服务状态';
    const w=S.watch||{},online=S.online, st=online?(w.state||'idle'):'offline';
    const rec=st==='recording',offline=!online,bat=online&&Number.isFinite(w.bat)&&w.bat>=0&&w.bat<=100?w.bat+'%':'';
    const title=rec?'录音中':online?'手表待机':link.busy?'正在连接':'手表离线';
    $('hero').className='card watch-control '+st;
    $('pill').className='pill '+(rec?'rec':offline?'':'idle');
    $('pillText').textContent=title;
    const path=bt.connected?'蓝牙直连':S.transport==='lan'?'局域网直连':S.transport==='mac'?'Mac 上在线':'';
    const lastSync=w.lastSync&&w.lastSync!=='尚未同步'?w.lastSync.replace(' 成功',''):'';
    $('synced').textContent=isPhoneHost&&path?path:offerConnect?link.title:
      lastSync?(offline?'上次同步 ':'同步 ')+lastSync:'尚未同步';
    $('btnMain').disabled=$('btnSync').disabled=offline||busy||!!pending||!!S.readOnly;
    $('btnMain').className='btn btn-main'+(rec?' stop':'');
    $('btnMainText').textContent=pending==='start'?'正在启动…':pending==='stop'?'正在停止…':rec?'停止录音':'开始录音';
    if($('btnMainIcon').dataset.state!==st){
      $('btnMainIcon').innerHTML=icon(rec?'stop':'record',18);
      $('btnMainIcon').dataset.state=st;
    }
    $('stBat').textContent=bat;
    $('caption').textContent=offline?'手表连接手机或同一 Wi-Fi 后，即可远程录音和同步。':
      pending?'已发送，等待手表确认。':w.lastError|| (rec?'已录 '+(w.segments||0)+' 段，记录了 '+(w.points||0)+' 个位置点。':'手表已连接，可以开始录音或同步已有记录。');
    if(offerConnect)$('caption').textContent=link.sub;
    else if(bt.connected&&bt.fileError&&!link.progress&&!pending)$('caption').textContent=bt.fileError;
    else if(link.progress&&!pending&&!w.lastError)$('caption').textContent=link.sub;
    else if(isPhoneHost&&online&&!rec&&!w.lastError&&!pending&&bt.connected){
      const received=bt.received&&dashOfTs(bt.received)===todayDash()?hmInput(bt.received):'';
      $('caption').textContent=received?'最近收到录音 '+received+'，可在录音库回听。':'蓝牙已连接。点一次开始录音，再点一次停止。';
    }
    $('watchLine').textContent=title+(bat?' · 电量 '+bat:'');
    $('watchStatus').textContent=path?path+(lastSync?' · 上次同步 '+lastSync:''):'在概览中控制录音与同步';
    $('sideSub').textContent=title+(bat?' · '+bat:'');
    $('sideDot').className='live-dot '+(rec?'rec':online?'on':'');
    $('serviceDot').className='live-dot on';
    $('serviceText').textContent=S.readOnly?'本机预览 · 只读':isPhoneHost?(local?'手机本地服务运行中':'已连接 Mac'):'本地服务运行中';
    if(S.readOnly){
      $('caption').textContent='当前为只读预览，正式版可连接手表进行录音和同步。';
      $('verLine').textContent='本机预览只供回看，未接入实际设备。';
      $('vpReset').disabled=true;
      document.querySelector('[data-line="voice"]').disabled=true;
    }
    if(day&&curTab==='seg')updateSegFlags();
    if(isPhoneHost)checkUpdate();
    updateHeader();
    tickTimer();
  }
  function tickTimer(){
    const w=S?.watch||{},rec=connectionOK&&S?.online&&w.state==='recording';
    const txt=rec&&w.startedAt?fmtHMS(Date.now()+offset-w.startedAt):'00:00:00';
    if($('timer').textContent!==txt||$('timer').classList.contains('off')===rec){
      $('timer').className=rec?'timer':'timer off';$('timer').textContent=txt;
    }
  }
  setInterval(()=>{if(curTab==='home'&&!document.hidden)tickTimer()},500);
  function thumbHTML(seg){
    const samples=seg.thumb||[];
    if(!samples.length)return '<span class="thumb-placeholder" aria-label="波形尚未生成"></span>';
    let path='';
    for(let i=0;i<samples.length;i++){
      const h=1+Math.round(Math.min(1,samples[i]/100)*12);
      path+='M'+(i*3+1.5)+' '+(15-h)+'v'+(h*2);
    }
    return '<svg class="thumb" aria-hidden="true" viewBox="0 0 '+(samples.length*3)+' 30" preserveAspectRatio="none"><path d="'+path+'" stroke="currentColor" stroke-width="1.7" fill="none" stroke-linecap="round"/></svg>';
  }
  function lineCount(x){
    if(phoneHost()&&!canAnalyze(x))return '<span class="muted">'+(phoneLocal()?'离线':'待上传')+'</span>';
    if(x.lines==null)return '<span class="muted">待转写</span>';
    return x.lines?x.lines+' 句':'<span class="muted">无文字</span>';
  }
  function fileSize(n){return n<104857.6?Math.max(1,Math.round(n/1024))+' KB':(n/1048576).toFixed(1)+' MB'}
  function daySummary(){
    const items=sumItems.filter(it=>dashOfTs(it.from)===selected);
    return items.find(it=>it.from===sumDayBase(selected)&&it.to>=rawDayEnd(selected)-1000)||items[0];
  }
  function showRecap(){
    const item=daySummary();
    const text=item?.summary;
    const preview=sumPreview(text||'');
    const html=preview?'<p class="recap-preview">'+escHtml(preview.slice(0,240))+'</p><p class="minor">'+(isFullDay(item)?'全天':hmInput(item.from)+' – '+hmInput(item.to))+' · '+(item.segs?.length||0)+' 段录音'+(item.created?' · '+hmInput(item.created)+' 生成':'')+'</p>':
      '<p class="empty-inline">'+(phoneLocal()?'连接 Mac 后可以查看与生成总结。':sumError?'暂时无法读取总结。':sumBusy?'总结正在生成，可以在总结页查看进度。':day?.segs.length?'还没有当日总结，可选择全天或一段时间生成。':'这一天没有保存的总结。')+'</p>';
    for(const id of ['recapText','stSumBody'])$(id).innerHTML=html;
    for(const id of ['recapOpen','stSumBtn']){
      $(id).innerHTML=(preview?'查看全文':day?.segs.length&&!phoneLocal()&&!sumBusy&&!sumError?'去生成':'查看总结')+icon('right',15);
    }
  }
  function renderHome(){
    if(!day||curTab!=='home')return;
    const clips=day.segs,seconds=Math.round(sumDur(clips)), ranges=clips.filter(s=>s.lines!=null), totalLines=ranges.reduce((a,s)=>a+s.lines,0);
    $('homeLabel').textContent=(selected===todayDash()?'今日':'当日')+'录音时长';
    $('stMin').innerHTML=(seconds>=3600?Math.floor(seconds/3600)+'<small>小时</small>':'')+(seconds>=60?Math.floor(seconds%3600/60)+'<small>分</small>':'')+seconds%60+'<small>秒</small>';
    $('stFiles').innerHTML=clips.length+'<small>段</small>';
    $('stLines').innerHTML=(ranges.length||!clips.length?totalLines+'<small>句</small>':'—');
    $('stLines').parentElement.title=ranges.length<clips.length?'已转写 '+ranges.length+' 段，另有 '+(clips.length-ranges.length)+' 段待转写':'查看文字稿';
    $('stLoc').textContent=day.loc_points||0;
    const local=phoneHost()&&(phoneLocal()||!clips.some(canAnalyze)),go=$('homeStudioGo');
    go.disabled=!clips.length;
    if(go.dataset.go!==(local?'seg':'studio')){
      go.dataset.go=local?'seg':'studio';
      go.innerHTML=icon(local?'file':'studio',18)+'<span>'+(local?'打开录音库':'进入工作台')+'</span>';
    }
    const recent=clips.slice(-5).reverse();
    $('recentList').innerHTML=recent.length?recent.map(x=>
      '<div class="recent-row"><button class="mini-play" data-open="'+x.name+'" data-play="1" aria-label="播放 '+hms(x.ts)+' 的原始录音">'+icon('play',18)+'</button>'+
      '<button class="recent-main" data-open="'+x.name+'" aria-label="查看 '+hms(x.ts)+' 录音详情"><b>'+hms(x.ts)+'</b>'+thumbHTML(x)+'<span>'+lineCount(x)+'</span><span>'+minutes(x.dur)+'</span>'+icon('right',16)+'</button></div>'
    ).join(''):emptyAudio();
    const pts=day.points||[];
    if(pts.length){
      const xs=pts.map(p=>p[2]),ys=pts.map(p=>p[1]);
      const xmin=Math.min(...xs),ymax=Math.max(...ys),dx=Math.max(...xs)-xmin,dy=ymax-Math.min(...ys);
      const scale=Math.min(59/(dx||1e-6),37/(dy||1e-6));
      const coords=pts.map((p,i)=>[(41+(xs[i]-xmin-dx/2)*scale).toFixed(1),(28+(ymax-ys[i]-dy/2)*scale).toFixed(1)]);
      const end=coords[coords.length-1];
      $('homeLoc').innerHTML='<div class="loc-track"><svg viewBox="0 0 82 56" aria-hidden="true"><path d="M'+coords.join(' L')+'" stroke="var(--track)" fill="none" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/><circle cx="'+end[0]+'" cy="'+end[1]+'" r="3.8" fill="var(--blue)" stroke="var(--card)" stroke-width="1.5"/></svg><div><b>'+day.loc_points+' 个位置点</b>'+hmInput(pts[0][0])+' – '+hmInput(pts[pts.length-1][0])+'</div></div>';
    }else $('homeLoc').innerHTML='<div class="empty-inline">这一天没有记录到位置。</div>';
    showRecap();homeSelect=null;paintHomeWave();
  }
  // 首页的每根音柱来自该时段真实波形。缺少波形时只显示覆盖线。
  let homeSelect=null;
  function canvas2d(cv,w,h){
    const r=Math.min(window.devicePixelRatio||1,2.5),x=Math.max(1,Math.round(w*r)),y=Math.max(1,Math.round(h*r));
    if(cv.width!==x)cv.width=x;if(cv.height!==y)cv.height=y;
    const ctx=cv.getContext('2d');ctx.setTransform(r,0,0,r,0,0);ctx.clearRect(0,0,w,h);return ctx;
  }
  function paintHomeWave(){
    const cv=$('homeWave'),W=cv.clientWidth,H=cv.clientHeight;
    if(!W||!H)return;
    const ctx=canvas2d(cv,W,H),right=W-2,mid=(H-25)*.5,n=Math.max(24,Math.floor((right-2)/4.3));
    const peaks=new Array(n).fill(-1),t0=day?.from||sumDayBase(selected||todayDash()),span=(day?.to||t0+86400000)-t0;
    for(const s of day?.segs||[]){
      const a=clamp(Math.floor((s.ts-t0)/span*n),0,n-1);
      const b=clamp(Math.ceil((s.ts-t0+s.dur*1000)/span*n),a+1,n);
      const v=s.thumb||[];
      for(let i=a;i<b;i++){
        const lo=clamp(((t0+i*span/n)-s.ts)/(s.dur*1000),0,1);
        const hi=clamp(((t0+(i+1)*span/n)-s.ts)/(s.dur*1000),0,1);
        const vals=v.slice(Math.floor(lo*v.length),Math.ceil(hi*v.length));
        const avg=vals.length?Math.sqrt(vals.reduce((sum,p)=>sum+p*p,0)/vals.length):0;
        peaks[i]=Math.max(peaks[i],avg/100);
      }
    }
    ctx.lineWidth=1;ctx.font='11px -apple-system, "PingFang SC", sans-serif';
    ctx.textBaseline='alphabetic';
    const step=W>550?3:6;
    for(let hour=0;hour<=24;hour+=step){
      const x=2+(right-2)*hour/24;
      ctx.fillStyle=cssVar('--label3');
      ctx.textAlign=hour===0?'left':hour===24?'right':'center';
      ctx.fillText(pad(hour)+':00',x,H-3);
      ctx.strokeStyle=cssVar('--sep');ctx.setLineDash([2,4]);ctx.beginPath();ctx.moveTo(x,6);ctx.lineTo(x,H-24);ctx.stroke();
    }
    ctx.setLineDash([]);ctx.lineCap='round';ctx.lineWidth=2.45;
    const blue=cssVar('--track'), muted=cssVar('--edge'), soft=cssVar('--track-lite');
    peaks.forEach((p,i)=>{
      const x=2+(i+.5)*(right-2)/n;
      const h=p<0?.25:2+Math.min(1,p*1.18)*(mid-6);
      ctx.strokeStyle=p<0?muted:p===0?soft:blue;
      ctx.beginPath();ctx.moveTo(x,mid-h);ctx.lineTo(x,mid+h);ctx.stroke();
    });
    if(homeSelect!=null&&day?.segs.length){
      const x=homeSelect*W, ms=day.from+homeSelect*(day.to-day.from), s=nearestClip(ms);
      ctx.strokeStyle=cssVar('--cursor');ctx.lineWidth=1.5;ctx.beginPath();ctx.moveTo(x,4);ctx.lineTo(x,H-24);ctx.stroke();
      const tip=$('homeWaveTip');
      tip.textContent=hmInput(ms)+(ms>=s.ts&&ms<s.ts+s.dur*1000?' · 回听录音':' · 最近录音 '+hmInput(s.ts));
      tip.hidden=false;tip.style.left=clamp(x,tip.offsetWidth/2,W-tip.offsetWidth/2)+'px';
      cv.setAttribute('aria-valuenow',Math.floor(homeSelect*1440));
    }else $('homeWaveTip').hidden=true;
    cv.tabIndex=day?.segs.length?0:-1;
  }
  function nearestClip(ms){
    const diff=c=>Math.max(0,c.ts-ms,ms-c.ts-c.dur*1000);
    return day?.segs.reduce((best,c)=>!best||diff(c)<diff(best)?c:best,null);
  }
  function listenHome(){
    if(!day?.segs.length)return;
    const ms=day.from+(homeSelect||0)*(day.to-day.from),s=nearestClip(ms);
    const offset=ms>=s.ts&&ms<s.ts+s.dur*1000?(ms-s.ts)/1000:0;
    openSegAt(s.name,offset,true);
  }
  function atRatio(ev,el){const r=el.getBoundingClientRect();return clamp((ev.clientX-r.left)/Math.max(1,r.width),0,.99999)}
  $('homeWave').addEventListener('pointermove',ev=>{if(ev.pointerType==='mouse'){homeSelect=atRatio(ev,ev.currentTarget);paintHomeWave()}});
  $('homeWave').addEventListener('pointerleave',()=>{homeSelect=null;paintHomeWave()});
  $('homeWave').addEventListener('click',ev=>{homeSelect=atRatio(ev,ev.currentTarget);listenHome()});
  $('homeWave').addEventListener('keydown',ev=>{
    if(ev.key==='Enter'||ev.key===' '){ev.preventDefault();listenHome()}
    else if(['ArrowRight','ArrowLeft'].includes(ev.key)){ev.preventDefault();homeSelect=clamp((homeSelect||0)+(ev.key==='ArrowRight'?1:-1)/144,0,.99999);paintHomeWave()}
  });
  $('homeWave').addEventListener('blur',()=>{homeSelect=null;paintHomeWave()});
  // ---------- 手机 App 内自动更新 ----------
  async function checkUpdate(){
    if(!S || S.host!=='phone' || updBusy || Date.now()<updNextAt) return;
    updBusy = true;
    try{
      const r = await fetch('/api/update/check',{cache:'no-store'});
      const d = await r.json();
      const card = $('updateCard');
      if(d && d.current !== undefined){
        $('verLine').textContent = '手机端 App 当前 v'+(d.currentName||d.current)+
          (d.ok ? (d.latest > d.current ? ' · 可更新到 v'+(d.latestName||d.latest) : ' · 已是最新') : '');
      }
      if(d && d.ok && d.latest > d.current){
        card.style.display = 'flex';
        $('upTitle').textContent = '发现新版本 v'+(d.latestName||d.latest);
        if(d.ready){
          $('upSub').textContent = d.canInstall
            ? '已下载好 · 点这里安装（系统会弹一次确认）'
            : '已下载好 · 先打开「允许安装更新」，返回后自动继续';
          updNextAt = Date.now()+3600000;
          if(d.canInstall && localStorage.getItem('updAuto') !== String(d.latest)){
            localStorage.setItem('updAuto', String(d.latest));   // 每个新版本只自动弹一次系统安装
            setTimeout(()=>doUpdate(true), 700);
          }
          if(d.canInstall && localStorage.getItem('updPending') === '1'){
            localStorage.removeItem('updPending');             // 从授权页回来：自动继续安装
            setTimeout(()=>doUpdate(false), 400);
          }
        } else {
          $('upSub').textContent = '正在下载更新包…';
          updNextAt = Date.now()+2500;
        }
      } else {
        card.style.display = 'none';
        if(d && d.ok) localStorage.removeItem('updAuto');
        updNextAt = Date.now() + (d && d.ok ? 3600000 : 60000);
      }
    }catch(_){ updNextAt = Date.now()+60000; }
    finally{ updBusy = false; }
  }
  async function doUpdate(auto){
    if(updInstalling) return;
    updInstalling = true;
    const b=$('btnUpdate'); const old=b ? b.textContent : '';
    if(b){ b.disabled=true; b.textContent='准备安装…'; }
    try{
      const r = await fetch('/api/update/install',{method:'POST'});
      const d = await r.json();
      if(d.ok){
        localStorage.removeItem('updPending');
        toast('正在打开系统安装，点「安装 / 更新」即可');
      } else if(d.needPermission){
        localStorage.setItem('updPending','1');
        toast(d.err||'请开启「允许安装更新」，返回后自动继续');
      } else {
        localStorage.removeItem('updPending');
        if(auto){ localStorage.removeItem('updAuto'); }
        toast(d.err||'更新失败');
      }
      updNextAt = 0;
    }catch(_){ toast('更新失败，请稍后再试'); }
    finally{
      updInstalling = false;
      if(b){ b.disabled=false; b.textContent=old||'更新'; }
      setTimeout(checkUpdate, 1200);
    }
  }
  $('btnUpdate').addEventListener('click', (e)=>{ e.stopPropagation(); doUpdate(false); });
  $('updateCard').addEventListener('click', ()=>{ doUpdate(false); });
  document.addEventListener('visibilitychange', ()=>{
    if(document.visibilityState === 'visible' && localStorage.getItem('updPending') === '1'){
      updNextAt = 0;
      setTimeout(checkUpdate, 350);       // 从「允许安装更新」设置页回来，自动弹出系统安装
    }
  });

  async function cmd(c){
    if(busy||pending||!connectionOK||!S?.online||S.readOnly)return;
    busy = true;
    pending = c; pendingUntil = Date.now() + 9000;
    render();
    try{
      await request('/api/phone/cmd?cmd='+c,{},8500);
      if(c==='sync'){ toast('同步请求已发出，等待手表回应'); }
      setTimeout(load, 900);
    }catch(e){
      pending = null; toast('发送失败，请重试');
    }finally{
      busy = false; setTimeout(()=>{ if(pending==='sync') pending=null; render(); }, 1200);
    }
  }

  $('btnMain').addEventListener('click',async ()=>{
    if(!connectionOK||!S?.online)return;
    if(S.watch?.state!=='recording'){cmd('start');return}
    const started=S.watch.startedAt;
    if(!await confirmAction('停止手表录音？','本次录音会保存在手表，连接后自动同步。','停止并保存',true))return;
    if(!S.online||S.watch?.state!=='recording'||S.watch.startedAt!==started){toast('手表状态已变化，请重新确认');return}
    cmd('stop');
  });
  $('btnSync').addEventListener('click', ()=>{ cmd('sync'); });
  $('btnBackfill').addEventListener('click', async ()=>{
    const b=$('btnBackfill'); if(b.disabled) return;
    b.dataset.busy='1'; b.disabled=true; const old=b.textContent; b.textContent='补传中…';
    try{
      const r=await fetch('/api/backfill',{method:'POST'});
      const d=await r.json();
      if(!d.ok) throw new Error(d.err||'补传失败');
      let msg;
      if(d.audio>0){
        msg = '已补 '+d.audio+' 段'+(d.mb?('（'+d.mb+' MB）'):'');
        if(d.capped) msg += '，达到 300 MB 上限，其余的这次没补';
        if(d.skippedOld) msg += '；有 '+d.skippedOld+' 段超过 3 天，没补';
      } else if(d.failed){
        msg='本次没有完整保存录音';
      } else if(d.capped){
        msg='超过本次补传的 300 MB 上限';
      } else {
        msg = d.skippedOld ? ('最近 3 天内手机不缺录音（更早的 '+d.skippedOld+' 段没有补）') : '手机上的录音已和 Mac 一致';
      }
      if(d.failed)msg+='，'+d.failed+' 段失败，请检查连接和存储空间';
      toast(msg);
      segKey=''; load(true);
    }catch(e){ toast(String(e.message||'补传失败')); }
    finally{ delete b.dataset.busy; b.disabled=phoneLocal(); b.textContent=old; }
  });
  $('btnPush').addEventListener('click', async ()=>{
    const b=$('btnPush'); if(b.disabled) return;
    b.dataset.busy='1'; b.disabled=true; const old=b.textContent; b.textContent='上传中…';
    try{
      const r=await fetch('/api/push',{method:'POST'});
      const d=await r.json();
      if(!d.ok) throw new Error(d.err||'补传失败');
      let msg;
      if(d.audio>0) msg = '已把手机上的 '+d.audio+' 段传回 Mac'+(d.mb?('（'+d.mb+' MB）'):'');
      else msg = (d.missing===0 && d.failed===0) ? '手机上的录音 Mac 上都有了' : '没有需要补传的录音';
      if(d.failed) msg += '，'+d.failed+' 段失败';
      toast(msg);
      segKey=''; load(true);
    }catch(e){ toast(String(e.message||'补传失败')); }
    finally{ delete b.dataset.busy; b.disabled=phoneLocal(); b.textContent=old; }
  });
  $('btnHotspot').addEventListener('click', ()=>{
    try{
      window.AndroidHost.openHotspot();
      toast('打开热点并回到本页：手表连上后会自动同步；锁屏后继续传需开启「后台接收」');
    }catch(_){ toast('请手动打开手机热点'); }
  });
  $('btnAccess').addEventListener('click',()=>{
    try{window.AndroidHost.openPermissions()}catch(_){toast('请在手机设置中打开应用权限')}
  });
  $('btnBg').addEventListener('click', ()=>{
    try{
      const on = !!window.AndroidHost.isBackgroundReceiver();
      window.AndroidHost.setBackgroundReceiver(!on);
      $('btnBg').disabled=true;
      setTimeout(()=>{
        $('btnBg').disabled=false;render();
        if(on!==!!window.AndroidHost.isBackgroundReceiver())toast(on?'后台接收已关闭':'后台接收已开启');
      },340);
    }catch(_){ toast('操作失败，请重试'); }
  });

  $('btnLocAll').addEventListener('click', ()=>{
    try{
      const on=!!window.AndroidHost.isLocAll();
      window.AndroidHost.setLocAll(!on);
      $('btnLocAll').disabled=true;
      setTimeout(()=>{
        $('btnLocAll').disabled=false;render();
        const now=!!window.AndroidHost.isLocAll();
        if(now!==on)toast(now?'已开启全天位置记录':'已关闭全天位置记录');
      },900);
    }catch(_){ toast('操作失败，请重试'); }
  });

  // Mac 网页：在设备卡里显示手机端 App 的最新版本
  (async ()=>{
    try{
      const r = await fetch('/api/phone/version', {cache:'no-store'});
      const d = await r.json();
      if(d && d.versionName) $('verLine').textContent = '可下载版本 v'+d.versionName+'（'+d.versionCode+'）';
    }catch(_){}
  })();

