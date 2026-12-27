  // 地图只在位置页请求底图。局域网不可用时保留轨迹与本地地点记录。
  const mapEl=$('map'), tilesEl=$('mapTiles'), cv=$('mapCv'), mapEmpty=$('mapEmpty');
  const M={z:16,cx:0,cy:0,ready:false};
  let mapPts=[], mapKey='', tilesKey='';
  const PI=Math.PI, A=6378245.0, EE=0.00669342162296594323;
  function merc(lat,lng,z){const n=Math.pow(2,z)*256;const r=lat*PI/180;return [(lng+180)/360*n,(1-Math.log(Math.tan(r)+1/Math.cos(r))/PI)/2*n];}
  function mercInv(x,y,z){const n=Math.pow(2,z)*256;const lng=x/n*360-180;const a=(1-2*y/n)*PI;return [Math.atan(Math.sinh(a))*180/PI,lng];}
  function tLat(x,y){let r=-100+2*x+3*y+0.2*y*y+0.1*x*y+0.2*Math.sqrt(Math.abs(x));r+=(20*Math.sin(6*x*PI)+20*Math.sin(2*x*PI))*2/3;r+=(20*Math.sin(y*PI)+40*Math.sin(y/3*PI))*2/3;r+=(160*Math.sin(y/12*PI)+320*Math.sin(y*PI/30))*2/3;return r;}
  function tLng(x,y){let r=300+x+2*y+0.1*x*x+0.1*x*y+0.1*Math.sqrt(Math.abs(x));r+=(20*Math.sin(6*x*PI)+20*Math.sin(2*x*PI))*2/3;r+=(20*Math.sin(x*PI)+40*Math.sin(x/3*PI))*2/3;r+=(150*Math.sin(x/12*PI)+300*Math.sin(x/30*PI))*2/3;return r;}
  function wgs2gcj(lat,lng){let dLat=tLat(lng-105,lat-35), dLng=tLng(lng-105,lat-35);const rad=lat/180*PI;let m=Math.sin(rad);m=1-EE*m*m;const s=Math.sqrt(m);dLat=(dLat*180)/((A*(1-EE))/(m*s)*PI);dLng=(dLng*180)/(A/s*Math.cos(rad)*PI);return [lat+dLat,lng+dLng];}
  let locLogSeq=0,locLogKey='',locLogRetry=null,entries=[],locActive=null,locAscending=false;
  let mapDrag=false;
  const projectPoint=(lat,lon)=>lon>73.66&&lon<135.05&&lat>3.86&&lat<53.55?wgs2gcj(lat,lon):[lat,lon];
  function fitMap(){
    if(!mapPts.length||!mapEl.clientWidth)return;
    const w=mapEl.clientWidth,h=mapEl.clientHeight;
    let xs,ys,z;
    for(z=16;z>=2;z--){
      const points=mapPts.map(p=>merc(p.lat,p.lng,z));
      xs=points.map(p=>p[0]);ys=points.map(p=>p[1]);
      if(Math.max(...xs)-Math.min(...xs)<w*.79&&Math.max(...ys)-Math.min(...ys)<h*.76||z===2)break;
    }
    Object.assign(M,{z,cx:(Math.min(...xs)+Math.max(...xs))/2,cy:(Math.min(...ys)+Math.max(...ys))/2,ready:true});
    tilesKey='';mapDrag=false;
  }
  function renderTiles(){
    const w=mapEl.clientWidth,h=mapEl.clientHeight; if(!w||!M.ready) return;
    if(day?.offlineMap||S?.offlineMap){
      tilesEl.replaceChildren();$('mapStatus').hidden=false;return;
    }
    const z=M.z, max=Math.pow(2,z);
    const ox=M.cx-w/2, oy=M.cy-h/2;          // 视口左上角对应的世界像素（页面上只放屏幕内的小坐标）
    const x0=Math.floor(ox/256), x1=Math.floor((ox+w)/256);
    const y0=Math.floor(oy/256), y1=Math.floor((oy+h)/256);
    const key=[z,x0,x1,y0,y1].join(',');
    if(key!==tilesKey){
      tilesKey=key; tilesEl.innerHTML=''; $('mapStatus').hidden=true;
      for(let y=y0;y<=y1;y++){ if(y<0||y>=max) continue;
        for(let x=x0;x<=x1;x++){ const xx=((x%max)+max)%max;
          const img=document.createElement('img');
          img.referrerPolicy='no-referrer'; img.src='https://webrd0'+((x+y)%4+1)+'.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x='+xx+'&y='+y+'&z='+z;
          img.dataset.x=x; img.dataset.y=y;
          img.onerror=()=>{img.style.visibility='hidden';if(img.isConnected&&!tilesEl.querySelector('[data-ok]'))$('mapStatus').hidden=false};
          img.onload=()=>{if(img.isConnected){img.dataset.ok='1';$('mapStatus').hidden=true}};
          tilesEl.appendChild(img);
        }
      }
    }
    // 逐张瓦片直接用「屏幕内坐标」定位，不再对容器做几千万~上亿像素的大位移：
    // 大位移在手机 WebView 上会丢失精度/超出图层上限，放大后地图就整片空白（只剩黑底）。
    for(const img of tilesEl.children){
      img.style.left=Math.round(parseInt(img.dataset.x,10)*256-ox)+'px';
      img.style.top=Math.round(parseInt(img.dataset.y,10)*256-oy)+'px';
    }
  }
  function cssVar(name, fb){ const v=getComputedStyle(document.documentElement).getPropertyValue(name); return (v||'').trim()||fb; }
  function drawMap(){
    const w=mapEl.clientWidth,h=mapEl.clientHeight; if(!w) return;
    const dpr=window.devicePixelRatio||1;
    if(cv.width!==Math.round(w*dpr)||cv.height!==Math.round(h*dpr)){ cv.width=Math.round(w*dpr); cv.height=Math.round(h*dpr); cv.style.width=w+'px'; cv.style.height=h+'px'; }
    const ctx=cv.getContext('2d'); ctx.setTransform(dpr,0,0,dpr,0,0); ctx.clearRect(0,0,w,h);
    if(!M.ready||!mapPts.length) return;
    const cHalo=cssVar('--map-halo','rgba(48,209,88,.55)');
    const cLine=cssVar('--map-line','rgba(255,255,255,.95)');
    const cDot=cssVar('--map-dot','rgba(255,255,255,.95)');
    const cRing=cDot;
    const cGreen=cssVar('--green-dot');
    const cBlue=cssVar('--blue','#0A84FF');
    const z=M.z, proj=mapPts.map(p=>{ const m=merc(p.lat,p.lng,z); return [w/2+(m[0]-M.cx), h/2+(m[1]-M.cy)]; });
    if(proj.length>1){
      const distant=i=>mapPts[i].t-mapPts[i-1].t>20*60*1000;
      ctx.beginPath();
      proj.forEach((q,i)=>i&&!distant(i)?ctx.lineTo(q[0],q[1]):ctx.moveTo(q[0],q[1]));
      ctx.lineJoin='round'; ctx.lineCap='round';
      ctx.strokeStyle=cHalo; ctx.lineWidth=7; ctx.stroke();
      ctx.strokeStyle=cLine; ctx.lineWidth=2.4; ctx.stroke();
      ctx.beginPath();
      for(let i=1;i<proj.length;i++)if(distant(i)){
        ctx.moveTo(...proj[i-1]);ctx.lineTo(...proj[i]);
      }
      ctx.strokeStyle=cssVar('--label2');ctx.lineWidth=1.5;ctx.globalAlpha=.73;
      ctx.setLineDash([4,6]);ctx.stroke();ctx.setLineDash([]);ctx.globalAlpha=1;
    }
    proj.forEach((q,i)=>{
      mapPts[i].x=q[0];mapPts[i].y=q[1];
      const last=i===proj.length-1;
      const isPhone=!!(mapPts[i] && mapPts[i].phone);
      ctx.beginPath(); ctx.arc(q[0],q[1],last?6.5:3.2,0,PI*2);
      if(last){ ctx.fillStyle=isPhone?cBlue:cGreen; ctx.fill(); ctx.lineWidth=2.2; ctx.strokeStyle=cDot; ctx.stroke(); }
      else { ctx.fillStyle=isPhone?cBlue:cGreen; ctx.fill(); if(cRing!=='transparent'){ ctx.lineWidth=1.6; ctx.strokeStyle=cRing; ctx.stroke(); } }
    });
    if(locActive||pick){
      const m=pick?merc(pick.lat,pick.lng,z):merc(...projectPoint(locActive.lat,locActive.lon),z),x=w/2+m[0]-M.cx,y=h/2+m[1]-M.cy;
      ctx.fillStyle=cBlue;ctx.globalAlpha=.15;ctx.beginPath();ctx.arc(x,y,18,0,2*PI);ctx.fill();
      ctx.globalAlpha=1;ctx.fillStyle=cBlue;ctx.beginPath();ctx.arc(x,y,8,0,2*PI);ctx.fill();
      ctx.strokeStyle=cDot;ctx.lineWidth=3;ctx.stroke();
    }
  }
  function renderMap(){
    if(curTab!=='loc')return;
    if(!M.ready&&mapPts.length)fitMap();
    $('mIn').disabled=M.z>=18;$('mOut').disabled=M.z<=2;
    renderTiles();drawMap();
  }
  function stopLocRequests(){
    locLogSeq++;locLogKey='';clearTimeout(locLogRetry);drag=null;contacts.clear();mapEl.style.cursor='grab';
  }
  function resetMap(){
    stopLocRequests();mapKey='';mapPts=[];M.ready=false;tilesKey='';entries=[];clearPick();mapDrag=false;
    tilesEl.replaceChildren();mapEmpty.hidden=false;$('mapEmptyTxt').textContent='正在读取位置…';
    $('locLogHint').textContent=$('locInfo').textContent=$('mapRange').textContent='';
    $('mapStatus').hidden=true;$('locLogList').innerHTML='<div class="skeleton"></div>';
    $('mapGap').hidden=true;
    cv.getContext('2d').clearRect(0,0,cv.width,cv.height);
  }
  function syncMap(){
    if(curTab!=='loc'||!day)return;
    const pts=day.points||[];
    const key=[selected,pts.length,pts[pts.length-1]?.[0],day.offlineMap,day.phoneOffline].join('|');
    if(key!==mapKey){
      mapKey=key;
      const previous=pick?.t;
      mapPts=pts.filter(p=>Number.isFinite(p[1])&&Number.isFinite(p[2])).map(p=>{
        const [lat,lng]=projectPoint(clamp(p[1],-85,85),p[2]);
        return {t:p[0],lat,lng,phone:p[4]===1};
      }).sort((a,b)=>a.t-b.t);
      mapEl.tabIndex=mapPts.length?0:-1;
      if(previous){pick=mapPts.find(p=>p.t===previous);if(!pick)clearPick()}
      mapEmpty.hidden=!!mapPts.length;
      $('mapGap').hidden=!mapPts.some((p,i)=>i>0&&p.t-mapPts[i-1].t>20*60*1000);
      mapEl.querySelector('.mapctl').hidden=!mapPts.length;
      $('locInfo').textContent=mapPts.length?(day.loc_points||mapPts.length)+' 个位置点':'';
      if(!mapPts.length){
        $('mapEmptyTxt').textContent=day.error?'暂时无法读取轨迹':'这一天没有位置记录';
        M.ready=false;tilesEl.replaceChildren();tilesKey='';$('mapStatus').hidden=true;$('mapRange').textContent='';
      }else{
        $('mapRange').textContent=hmInput(mapPts[0].t)+' – '+hmInput(mapPts[mapPts.length-1].t);
        if(!mapDrag||!M.ready)fitMap();
      }
      renderMap();
    }
    if(locLogKey!==key){
      locLogKey=key;
      loadLocLog(selected,0);
    }
  }
  function renderPlaces(){
    const el=$('locLogList');
    if(!entries.length){el.innerHTML=stateBlock('loc','暂无地点记录','手表或手机同步定位后，这里会按时间列出经过的地点。');return}
    const list=entries.map((e,i)=>({...e,index:i})).sort((a,b)=>locAscending?a.t0-b.t0:b.t0-a.t0);
    const lastFocus=document.activeElement?.dataset?.loc;
    el.innerHTML=list.map(e=>{
      const time=hmInput(e.t0)+(hmInput(e.t1)!==hmInput(e.t0)?' – '+hmInput(e.t1):'');
      const adr=e.addr||Number(e.lat).toFixed(5)+', '+Number(e.lon).toFixed(5);
      const src=({watch:'手表',phone:'手机',mix:'混合'})[e.src]||'手表';
      const audio=day.segs.find(s=>s.ts<e.t1+1000&&s.ts+s.dur*1000>e.t0);
      return '<div class="place'+(locActive?.t0===e.t0?' selected':'')+'"><button class="loclog-row" data-loc="'+e.index+'" aria-pressed="'+(locActive?.t0===e.t0)+'">'+
        '<span class="dot '+(e.src==='phone'?'me':e.src==='mix'?'mix':'watch')+'"></span><span class="place-details"><span class="loclog-time">'+time+'<small>'+src+' · '+e.count+' 点</small></span>'+
        '<span class="loclog-addr">'+escHtml(adr)+'</span></span></button>'+
        (audio?'<button class="mini-play" title="回听这时的录音" aria-label="回听 '+time+' 的录音" data-place-audio="'+e.index+'">'+icon('play',16)+'</button>':'')+'</div>';
    }).join('');
    if(lastFocus)el.querySelector('[data-loc="'+lastFocus+'"]')?.focus({preventScroll:true});
  }
  // 日期页会合并 Mac 与手机上的点。保留已有地址，只为尚未同步的部分就地分组。
  function uncoveredPlaces(known){
    const gaps=[],items=[...known].sort((a,b)=>a.t0-b.t0);
    const near=(g,y,x)=>Math.hypot((y-g.y)*111195,(x-g.x)*111195*Math.cos((y+g.y)*PI/360))<=800;
    let cursor=0,block=null;
    for(const [t,y,x,,phone] of day.points||[]){
      if(![t,y,x].every(Number.isFinite))continue;
      while(cursor<items.length&&items[cursor].t1<t)cursor++;
      if(cursor<items.length&&items[cursor].t0<=t){block=null;continue}
      if(!block||t-block.t1>1200000||!near(block,y,x)){
        block={t0:t,t1:t,x,y,count:0,lat:0,lon:0,src:phone?'phone':'watch'};
        gaps.push(block);
      }
      block.t1=t;block.count++;
      block.lat+=(y-block.lat)/block.count;block.lon+=(x-block.lon)/block.count;
      if(block.src!==(phone?'phone':'watch'))block.src='mix';
    }
    return known.concat(gaps);
  }
  async function loadLocLog(date,attempt){
    const seq=++locLogSeq;clearTimeout(locLogRetry);
    $('locLogHint').textContent='正在读取…';
    try{
      const remote=phoneHost()&&!phoneLocal()&&!day?.phoneOffline;
      const res=await request((remote?'/api/mac-loclog':'/api/loclog')+'?date='+date,undefined,26000);
      if(seq!==locLogSeq||date!==selected||curTab!=='loc')return;
      entries=remote?uncoveredPlaces(res.entries||[]):res.entries||[];renderPlaces();
      const again=res.pending>0&&attempt<8;
      $('locLogHint').textContent=again?'正在解析地址…':entries.length?entries.length+' 处':'';
      if(again)locLogRetry=setTimeout(()=>{if(seq===locLogSeq)loadLocLog(date,attempt+1)},1600);
    }catch(e){
      if(seq!==locLogSeq)return;
      if(day?.points?.length){
        entries=uncoveredPlaces([]);renderPlaces();
        $('locLogHint').innerHTML='地址暂不可用 <button class="link" data-action="places">重试</button>';
        return;
      }
      $('locLogHint').textContent='';
      $('locLogList').innerHTML=stateBlock('loc','地点读取失败',textOf(e),'places','重试');
    }
  }
  function centerAt(lat,lng,zoom){
    if(!M.ready)return;
    M.z=clamp(zoom,2,18);[M.cx,M.cy]=merc(lat,lng,M.z);tilesKey='';mapDrag=true;renderMap();
  }
  $('locLogList').addEventListener('click',ev=>{
    const a=ev.target.closest('[data-place-audio]'),row=ev.target.closest('[data-loc]');
    if(a){
      const e=entries[Number(a.dataset.placeAudio)];
      const clip=day.segs.find(s=>s.ts<e.t1+1000&&s.ts+s.dur*1000>e.t0);
      if(clip)openSegAt(clip.name,Math.max(0,(e.t0-clip.ts)/1000),true);
    }else if(row){
      const e=entries[Number(row.dataset.loc)];
      if(!mapPts.length){toast('没有可定位的轨迹');return}
      clearPick();locActive=e;renderPlaces();
      centerAt(...projectPoint(e.lat,e.lon),16);
      if(innerWidth<960)$('map').scrollIntoView({block:'center',behavior:preferScroll()});
    }
  });
  $('locOrder').addEventListener('click',()=>{
    if(!entries.length)return;
    locAscending=!locAscending;renderPlaces();$('locLogList').scrollTop=0;
    toast(locAscending?'最早的地点在前':'最近的地点在前');
  });
  let drag=null,pick=null;
  const contacts=new Map();
  function pickClip(){
    return pick&&day?.segs.find(c=>c.ts<=pick.t&&pick.t<c.ts+c.dur*1000);
  }
  function clearPick(){
    pick=null;locActive=null;$('mapPick').hidden=true;
  }
  function choosePoint(index,focus=false){
    const p=mapPts[index];if(!p)return;
    pick=p;
    locActive=entries.find(e=>p.t>=e.t0&&p.t<=e.t1)||null;
    const has=!!pickClip();
    $('mapPick').hidden=false;$('pickPlay').hidden=!has;
    $('pickTime').innerHTML=hms(p.t)+' · '+(p.phone?'手机':'手表')+(has?'':'<small>这个时刻没有录音</small>');
    $('pickPlay').setAttribute('aria-label','从 '+hms(p.t)+' 回听');
    renderPlaces();
    const x=p.x,y=p.y,w=mapEl.clientWidth,h=mapEl.clientHeight;
    if(focus||x<25||x>w-60||y<32||y>h-75)centerAt(p.lat,p.lng,M.z);
    else drawMap();
    if(innerWidth>=960)document.querySelector('.place.selected')?.scrollIntoView({block:'nearest'});
  }
  function playPick(){
    const c=pickClip();
    if(c)openSegAt(c.name,(pick.t-c.ts)/1000,true);
  }
  $('pickPlay').addEventListener('click',playPick);
  $('pickClose').addEventListener('click',()=>{clearPick();renderPlaces();drawMap();mapEl.focus({preventScroll:true})});
  function closestPin(x,y,radius){
    let best=-1,near=radius;
    for(let i=0;i<mapPts.length;i++){
      const p=mapPts[i],d=Math.hypot(p.x-x,p.y-y);
      if(d<=near){best=i;near=d}
    }
    return best;
  }
  function gesture(){
    const [a,b]=contacts.values();
    if(!a)return null;
    const mid=b?{x:(a.x+b.x)/2,y:(a.y+b.y)/2}:a;
    return {...mid,span:b?Math.max(1,Math.hypot(a.x-b.x,a.y-b.y)):0};
  }
  function trackStart(tap){
    const pos=gesture();
    drag=pos?{...pos,cx:M.cx,cy:M.cy,z:M.z,tap}:null;
    mapEl.style.cursor=drag?'grabbing':'grab';
  }
  function contactPos(ev){const r=mapEl.getBoundingClientRect();return {x:ev.clientX-r.left,y:ev.clientY-r.top}}
  mapEl.addEventListener('pointerdown',ev=>{
    if(!M.ready||ev.target.closest('.mapctl,#mapPick')||ev.button!==0||contacts.size>=2)return;
    contacts.set(ev.pointerId,contactPos(ev));trackStart(contacts.size===1);
    try{mapEl.setPointerCapture(ev.pointerId)}catch(_){}
  });
  mapEl.addEventListener('pointermove',ev=>{
    if(!M.ready)return;
    const pos=contactPos(ev);
    if(!drag||!contacts.has(ev.pointerId)){
      if(!drag&&ev.pointerType==='mouse')mapEl.style.cursor=closestPin(pos.x,pos.y,12)>=0?'pointer':'grab';
      return;
    }
    contacts.set(ev.pointerId,pos);
    const mid=gesture();
    if(drag.tap&&Math.hypot(mid.x-drag.x,mid.y-drag.y)<5)return;
    drag.tap=false;mapDrag=true;
    const w=mapEl.clientWidth/2,h=mapEl.clientHeight/2;
    M.z=drag.span?clamp(drag.z+Math.round(Math.log2(mid.span/drag.span)),2,18):drag.z;
    const factor=2**(M.z-drag.z);
    M.cx=(drag.cx+drag.x-w)*factor-mid.x+w;
    M.cy=(drag.cy+drag.y-h)*factor-mid.y+h;
    renderMap();
  });
  function endGesture(ev){
    if(!contacts.has(ev.pointerId))return;
    const tap=ev.type==='pointerup'&&drag?.tap;
    contacts.delete(ev.pointerId);trackStart(false);
    if(tap){
      const p=contactPos(ev),i=closestPin(p.x,p.y,ev.pointerType==='mouse'?14:23);
      if(i>=0)choosePoint(i);
      else {clearPick();renderPlaces();drawMap()}
    }
  }
  for(const event of ['pointerup','pointercancel','lostpointercapture'])mapEl.addEventListener(event,endGesture);
  mapEl.addEventListener('keydown',ev=>{
    if(!M.ready||ev.target!==mapEl||ev.altKey||ev.metaKey||ev.ctrlKey)return;
    const key=ev.key,i=mapPts.indexOf(pick),last=mapPts.length-1;
    if(key==='Enter')playPick();
    else if(key==='Escape'){clearPick();renderPlaces();drawMap()}
    else if(key==='+'||key==='=')zoomMap(1);
    else if(key==='-')zoomMap(-1);
    else if(key==='Home'||key==='End')choosePoint(key==='Home'?0:last,true);
    else if(key==='ArrowLeft'||key==='ArrowUp')choosePoint(i<0?last:Math.max(0,i-1),true);
    else if(key==='ArrowRight'||key==='ArrowDown')choosePoint(Math.min(last,i+1),true);
    else return;
    ev.preventDefault();
  });
  function zoomMap(dz){
    if(!M.ready)return;
    centerAt(...mercInv(M.cx,M.cy,M.z),M.z+dz);
  }
  $('mIn').addEventListener('click',()=>zoomMap(1));
  $('mOut').addEventListener('click',()=>zoomMap(-1));
  $('mLoc').addEventListener('click',()=>{clearPick();fitMap();renderMap();renderPlaces()});
  $('mLast').addEventListener('click',()=>{
    const p=mapPts[mapPts.length-1];if(!p)return;
    centerAt(p.lat,p.lng,16);choosePoint(mapPts.length-1);
  });
