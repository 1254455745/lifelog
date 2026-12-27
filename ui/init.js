  // 路由与跨页面操作
  document.querySelector('.skip').addEventListener('click',ev=>{ev.preventDefault();$('main').focus()});
  $('dayPrev').addEventListener('click',()=>selectDate(dashShift(selected,-1)));
  $('dayNext').addEventListener('click',()=>selectDate(dashShift(selected,1)));
  $('dayToday').addEventListener('click',()=>selectDate(todayDash()));
  $('dateBtn').addEventListener('click',openCalendar);
  $('refresh').addEventListener('click',refreshAll);
  document.querySelectorAll('dialog').forEach(d=>{
    d.addEventListener('close',()=>{if($('toast').parentElement===d)document.body.appendChild($('toast'))});
    d.addEventListener('click',ev=>{
      if(ev.target!==d)return;
      const r=d.getBoundingClientRect();
      if(ev.clientX<r.left||ev.clientX>r.right||ev.clientY<r.top||ev.clientY>r.bottom)d.close();
    });
  });
  document.addEventListener('click',ev=>{
    const b=ev.target.closest('button,a');if(!b||b.disabled)return;
    const a=b.dataset;
    if(a.panel){panel(a.panel);return}
    if('dismiss' in a){closePanels();return}
    if(a.month){
      activeMonth=shiftMonth(activeMonth,+a.month);updateHeader();return;
    }
    if(a.date){selectDate(a.date);return}
    if(a.tab||a.go){
      ev.preventDefault();
      if(a.go==='sum')showSummary();else showTab(a.tab||a.go);
      return;
    }
    if(a.open){openSegAt(a.open,0,!!a.play);return}
    switch(a.action){
      case 'latest':
        if(latestDay)selectDate(latestDay);else{closePanels();showTab('home')}
        break;
      case 'today':selectDate(todayDash());break;
      case 'retry':closePanels();refreshAll();break;
      case 'reloadDay':loadDay(true);break;
      case 'retryStudio':stReloadKeepPos(true);break;
      case 'clearFilter':resetFilters();break;
      case 'places':loadLocLog(selected,0);break;
      case 'allFiles':changeFilter('all');break;
      case 'allSummary':switchScope('all');break;
      case 'reloadSummary':loadSummaries();break;
      case 'generator':focusGenerator();break;
      case 'home':case 'seg':showTab(a.action);break;
    }
  });
  function followRoute(){
    const {tab,date}=readRoute();
    if(date&&date!==selected)selectDate(date,'skip');
    if(tab!==curTab)showTab(tab,'skip');
  }
  window.addEventListener('hashchange',followRoute);
  window.addEventListener('popstate',followRoute);
  let resizeFrame=0;
  function layoutPage(){
    if(resizeFrame)return;
    resizeFrame=requestAnimationFrame(()=>{
      resizeFrame=0;updateHeader();
      if(curTab==='home')paintHomeWave();
      if(curTab==='studio')stLayout();
      if(curTab==='seg')redrawPlayer();
      if(curTab==='loc'){if(mapPts.length&&!mapDrag)fitMap();renderMap()}
    });
  }
  window.addEventListener('resize',layoutPage);
  matchMedia('(prefers-color-scheme:dark)').addEventListener('change',layoutPage);
  window.addEventListener('online',()=>load(true));
  window.addEventListener('pagehide',()=>{stPause();stopSingle()});
  function suspend(){
    pausedApp=true;clearTimeout(stateTimer);
    stPause();stopSingle();
    if(ST.resume)ST.resume.play=false;
    ST.pendingJump=null;
    if(ST.scrub)ST.scrub=null;
  }
  function resume(){
    const wasPaused=pausedApp;
    pausedApp=false;
    if(wasPaused||!stateLoading)load(wasPaused);
    layoutPage();
  }
  window.addEventListener('lifelog-pause',suspend);
  window.addEventListener('lifelog-resume',resume);
  window.addEventListener('pageshow',ev=>{if(ev.persisted)resume()});
  document.addEventListener('visibilitychange',()=>{if(document.hidden)suspend();else resume()});
  window.lifelogBack=()=>{
    for(const id of ['ask','lineMenu','datePopup','drawer']){
      const el=$(id);if(el.open){el.close('cancel');return true}
    }
    if(curTab==='studio'&&($('trSearch').value||ST.filter!=='all')){resetFilters();$('trSearch').blur();return true}
    if(curTab==='seg'&&openSeg){collapseItem($('segList').querySelector('.seg-item.open'));return true}
    if(curTab==='sum'&&$('genToggle').getAttribute('aria-expanded')==='true'&&$('genToggle').offsetWidth){expandGenerator(false);return true}
    return false;
  };
  const initial=readRoute();
  const rate=Number(prefs.get('rate','1'));
  if(Array.from($('stSpeed').options).some(opt=>+opt.value===rate))ST.rate=rate;
  selected=initial.date||todayDash();
  showTab(initial.tab,'skip');
  load();
