  // 时间轴显示当天完整录音：灰色波形是全部声音，紫色是检测到人声但没有文字的部分，
  // 彩色（我 / 他人 / 未确定）是文字稿里逐句标出的位置，底部色条也只画在有文字的地方。
  // 初次绘图沿用已有缩略波形，视口稳定后才请求局部 32 Hz 细节。
  const detailCache=new Map(), fetching=new Set(), failedWave=new Map();
  let detailTimer=0,detailFrame=0;
  function waveKey(c,k){return c.name+':'+c.size+':'+k}
  function scheduleWaveDetail(){
    clearTimeout(detailTimer);
    if(ST.L?.fit||curTab!=='studio'||!ST.ready)return;
    detailTimer=setTimeout(loadWaveDetail,85);
  }
  async function loadWaveDetail(){
    if(curTab!=='studio'||!ST.ready||ST.L?.fit||document.hidden)return;
    const sc=$('tlScroll'),x0=sc.scrollLeft-110,x1=sc.scrollLeft+sc.clientWidth+180;
    const tasks=new Map();
    for(const cl of ST.L.clips){
      if(cl.x0>x1)break;
      if(cl.x1<x0)continue;
      const c=cl.c;
      if(!ST.waves[c.name]?.peaks?.length)continue;
      const a=Math.max(0,(x0-cl.x0)/cl.w*c.dur),b=Math.min(c.dur,(x1-cl.x0)/cl.w*c.dur);
      if(b<=a)continue;
      for(let k=Math.floor(a/120);k<=Math.floor((b-.001)/120);k++){
        const key=waveKey(c,k);
        if(detailCache.has(key)||fetching.has(key)||failedWave.get(key)>Date.now())continue;
        tasks.set(key,{key,c,k});
      }
    }
    for(const {key,c,k} of tasks.values()){
      if(fetching.size>=2)return;
      fetching.add(key);
      request('/api/wave?name='+encodeURIComponent(c.name)+'&block='+k,undefined,28000).then(data=>{
        if(!data.levels?.length||data.rate!==32)throw new Error('无可用波形');
        detailCache.set(key,Uint8Array.from(data.levels));
        if(detailCache.size>140)detailCache.delete(detailCache.keys().next().value);
        if(!detailFrame)detailFrame=requestAnimationFrame(()=>{detailFrame=0;paintTrack(true)});
      }).catch(()=>failedWave.set(key,Date.now()+30000)).finally(()=>{fetching.delete(key);scheduleWaveDetail()});
    }
  }
  function levelAt(c,peaks,a,b){
    a=clamp(a,0,c.dur);b=clamp(b,0,c.dur);
    let fine=0,count=0;
    for(let ix=Math.floor(a*32);ix<Math.ceil(b*32);ix++){
      const levels=detailCache.get(c.name+':'+c.size+':'+Math.floor(ix/3840));
      const v=levels?.[ix%3840];
      if(v!=null){fine+=v*v;count++}
    }
    if(count)return Math.min(1,Math.sqrt(fine/count)/93);
    const n=peaks.length;if(!n||c.dur<=0)return 0;
    let pk=0,from=Math.floor(a/c.dur*n),to=Math.min(n,Math.ceil(b/c.dur*n));
    if(to<=from){from=clamp(Math.floor((a+b)*.5/c.dur*n),0,n-1);to=from+1}
    for(let k=from;k<to;k++)pk=Math.max(pk,peaks[k]||0);
    return pk;
  }
  // 只给可见区和前后缓冲区分配画布，避免全天音轨超过移动浏览器画布宽度。
  function timelineColors(){
    return {me:cssVar('--track'),other:cssVar('--orange'),unk:cssVar('--unknown'),sound:cssVar('--purple'),
      text:cssVar('--label2'),dim:cssVar('--label3'),mute:cssVar('--label4'),line:cssVar('--sep'),base:cssVar('--fill2')};
  }
  const colorKey=s=>!s.hasText?'sound':s.spk==='me'?'me':s.spk?.startsWith('o')?'other':'unk';
  const spkKey=lab=>lab==='me'?'me':lab&&lab.startsWith('o')?'other':'unk';
  function gapLabel(ms){
    const s=Math.max(0,Math.round(ms/1000));
    if(s<60)return s+'秒';
    const m=Math.round(s/60);
    if(m<60)return m+'分';
    const h=Math.floor(s/3600),r=Math.floor((s%3600)/60);
    return h+'时'+(r?r+'分':'');
  }
  // 时间轴采用真实钟点：每个录音文件内部按秒线性展开，文件之间的空白为未录音。
  // 超过 2 分钟的停录在细节视图里压缩成固定宽度并标注，避免一两个小时全是空白。
  function msToX(ms){
    const L=ST.L;if(!L||!L.clips.length)return 0;
    const cl=L.clips;
    if(ms<=cl[0].c.ts)return cl[0].x0;
    const last=cl[cl.length-1],lastEnd=last.c.ts+last.c.dur*1000;
    if(ms>=lastEnd)return last.x1;
    let lo=0,hi=cl.length-1;
    while(lo<hi){const mid=(lo+hi+1)>>1;if(cl[mid].c.ts<=ms)lo=mid;else hi=mid-1}
    const g=cl[lo],end=g.c.ts+g.c.dur*1000;
    if(ms<=end)return g.x0+clamp((ms-g.c.ts)/(g.c.dur*1000),0,1)*g.w;
    const r=g.gapMs>0?clamp((ms-end)/g.gapMs,0,1):0;
    return g.x1+r*(g.gapPx||0);
  }
  function xInfo(x){
    const L=ST.L;if(!L||!L.clips.length)return null;
    const cl=L.clips;
    if(x<=cl[0].x0)return {ms:cl[0].c.ts,cl:cl[0],off:0,gap:null};
    const last=cl[cl.length-1],lastEnd=last.c.ts+last.c.dur*1000;
    if(x>=last.x1)return {ms:lastEnd,cl:last,off:last.c.dur,gap:null};
    let lo=0,hi=cl.length-1;
    while(lo<hi){const mid=(lo+hi+1)>>1;if(cl[mid].x0<=x)lo=mid;else hi=mid-1}
    const g=cl[lo];
    if(x<=g.x1){
      const off=clamp((x-g.x0)/g.w,0,1)*g.c.dur;
      return {ms:g.c.ts+off*1000,cl:g,off,gap:null};
    }
    const r=g.gapPx>0?clamp((x-g.x1)/g.gapPx,0,1):0;
    return {ms:g.c.ts+g.c.dur*1000+r*g.gapMs,cl:g,off:g.c.dur,gap:{px:x-g.x1,ratio:r,ms:g.gapMs}};
  }
  function inBigGap(x){
    const L=ST.L;if(!L)return false;
    for(const cl of L.clips){
      if(cl.gapMs>120000&&x>cl.x1&&x<cl.x1+cl.gapPx)return true;
      if(cl.x0>x)break;
    }
    return false;
  }
  function spanContaining(ms){
    const a=ST.spans;if(!a.length)return null;
    let lo=0,hi=a.length;
    while(lo<hi){const mid=(lo+hi)>>1;if(a[mid].t+a[mid].dur*1000<=ms)lo=mid+1;else hi=mid}
    const prev=lo>0?a[lo-1]:null,next=lo<a.length?a[lo]:null;
    if(prev&&ms>=prev.t-1&&ms<=prev.t+prev.dur*1000+1)return prev;
    if(next&&ms>=next.t-1&&ms<=next.t+next.dur*1000+1)return next;
    return null;
  }
  function nearestAtMs(ms){
    const a=ST.spans;if(!a.length)return null;
    let lo=0,hi=a.length;
    while(lo<hi){const mid=(lo+hi)>>1;if(a[mid].t+a[mid].dur*1000<=ms)lo=mid+1;else hi=mid}
    const prev=lo>0?a[lo-1]:null,next=lo<a.length?a[lo]:null;
    if(next&&ms>=next.t-1)return {sp:next,off:clamp((ms-next.t)/1000,0,Math.max(0,next.dur-.01)),exact:true};
    if(!prev)return next?{sp:next,off:0,exact:false}:null;
    if(!next)return {sp:prev,off:0,exact:false};
    const dPrev=ms-(prev.t+prev.dur*1000),dNext=next.t-ms;
    return dNext<=dPrev?{sp:next,off:0,exact:false}:{sp:prev,off:0,exact:false};
  }
  function lineAtMs(ms){
    const a=ST.lines;if(!a.length)return null;
    let lo=0,hi=a.length;
    while(lo<hi){const mid=(lo+hi)>>1;if(a[mid].t<=ms)lo=mid+1;else hi=mid}
    if(lo<=0)return null;
    const l=a[lo-1];
    return ms>=l.t-45&&ms<=l.t+(l.e-l.s)*1000+45?l:null;
  }
  function stLayout(){
    if(!ST.ready||curTab!=='studio'||!ST.clips.length||!ST.axis)return;
    const sc=$('tlScroll'),inner=$('tlInner'),W=sc.clientWidth;if(!W)return;
    const small=innerWidth<650,fit=ST.mode==='fit';
    ST.H=small?82:innerWidth<1080?99:110;
    ST.palette=timelineColors();
    const axis=ST.axis,spanSec=Math.max(1,(axis.to-axis.from)/1000);
    const gapPx=small?54:74;
    let pps=ST.pps,x=0,clips=[];
    if(fit){
      pps=Math.max(1e-6,(W-10)/spanSec);x=5;
      for(let i=0;i<ST.clips.length;i++){
        const c=ST.clips[i],nxt=ST.clips[i+1];
        const w=Math.max(1,c.dur*pps),x0=x,x1=x+w;
        const gapMs=nxt?Math.max(0,nxt.ts-(c.ts+c.dur*1000)):0,gpx=nxt?gapMs/1000*pps:0;
        clips.push({c,x0,w,x1,gapMs,gapPx:gpx,comp:false});
        if(nxt)x=x1+gpx;
      }
    }else{
      pps=clamp(ST.pps,2,60);x=6;
      for(let i=0;i<ST.clips.length;i++){
        const c=ST.clips[i],nxt=ST.clips[i+1];
        const w=Math.max(2,c.dur*pps),x0=x,x1=x+w;
        let gapMs=0,gpx=0,comp=false;
        if(nxt){
          gapMs=Math.max(0,nxt.ts-(c.ts+c.dur*1000));
          if(gapMs>120000){gpx=gapPx;comp=true}
          else gpx=gapMs/1000*pps+(gapMs<1200?2:0);
        }
        clips.push({c,x0,w,x1,gapMs,gapPx:gpx,comp});
        x=x1+(nxt?gpx:0);
      }
    }
    ST.ppsNow=pps;ST.totalW=fit?W:Math.max(W,Math.ceil(x)+6);
    ST.L={fit,pps,W,clips,totalW:ST.totalW};
    inner.style.width=ST.totalW+'px';inner.style.height=ST.H+'px';
    $('tlZoomOut').disabled=fit;$('tlZoomIn').disabled=!fit&&pps>=60;
    $('tlZoomFit').classList.toggle('on',fit);$('tlZoomFit').setAttribute('aria-pressed',fit);
    $('tlZoomFit').textContent=fit?'细节':'全览';
    ST.manual=false;ST.paintW=0;
    const current=ST.curClip>=0&&ST.clips[ST.curClip]?msToX(stPosition()):(clips[0]?.x0||0);
    sc.scrollLeft=fit?0:Math.max(0,current-W*.28);
    paintTrack(true);stDrawOverview();stHbarSync();
    if(ST.curClip>=0&&ST.clips[ST.curClip]){ST.uiSpan=-2;ST.uiInside=null;stUpdatePlayhead()}
  }
  // 时间轴底部的横向滚动条（自绘滑块，跟随并控制 tlScroll.scrollLeft）。
  function stHbarSync(){
    const bar=$('tlHbar'),sc=$('tlScroll'),th=$('tlHthumb');
    if(!bar||!sc||!th)return;
    const W=sc.clientWidth,total=ST.totalW||0;
    if(!ST.ready||curTab!=='studio'||total<=W+2){bar.hidden=true;return}
    bar.hidden=false;
    const bw=bar.clientWidth;if(!bw)return;
    const tw=clamp(bw*W/total,30,bw),max=total-W;
    th.style.width=tw.toFixed(1)+'px';
    th.style.transform='translateX('+((bw-tw)*clamp(sc.scrollLeft,0,max)/max).toFixed(1)+'px)';
  }
  function paintTrack(force=false){
    const sc=$('tlScroll'),W=sc.clientWidth;
    if(!W||curTab!=='studio'||!ST.ready||!ST.clips.length||!ST.L)return;
    const left=sc.scrollLeft,total=ST.totalW,H=ST.H;
    const withinLeft=ST.paintX===0||left-ST.paintX>80;
    const withinRight=ST.paintX+ST.paintW>=total-1||ST.paintX+ST.paintW-left-W>80;
    scheduleWaveDetail();
    if(!force&&ST.paintW&&withinLeft&&withinRight)return;
    const buffer=Math.min(W,660),width=Math.min(total,W+2*buffer),start=Math.floor(clamp(left-buffer,0,total-width));
    ST.paintX=start;ST.paintW=width;
    const p=ST.palette,fit=ST.L.fit;
    for(const id of ['tlBase','tlOver']){
      const cv=$(id),played=id==='tlOver';
      cv.style.width=width+'px';cv.style.height=H+'px';cv.style.transform='translateX('+start+'px)';
      const ctx=canvas2d(cv,width,H);
      ctx.translate(-start,0);
      const mid=(H+19)/2;
      ctx.lineCap='round';ctx.textBaseline='middle';
      ctx.strokeStyle=p.line;ctx.lineWidth=1;ctx.beginPath();ctx.moveTo(start,mid);ctx.lineTo(start+width,mid);ctx.stroke();
      drawClipsOn(ctx,start,width,H,played,fit);
      if(!played)drawAxisOn(ctx,start,width,H);
    }
    stSetCursorX(ST.cursorX);
  }
  function drawClipsOn(ctx,start,width,H,played,fit){
    const L=ST.L,p=ST.palette,pps=L.pps,visR=start+width;
    const mid=(H+19)/2,amp=H-38,railY=H-8.5,bandH=H-29;
    for(const cl of L.clips){
      if(cl.x1<start)continue;
      if(cl.x0>visR)break;
      const c=cl.c,x0=cl.x0,w=cl.w;
      if(!fit){
        // 每个录音文件是一条完整音轨：整段铺一层很淡的底色，再画完整波形。
        const sx0=Math.max(x0,start),sx1=Math.min(cl.x1,visR);
        if(sx1>sx0){
          if(!played){ctx.fillStyle=p.base;ctx.globalAlpha=.55;rr(ctx,sx0,20,sx1-sx0,bandH,4);ctx.fill();ctx.globalAlpha=1}
          const peaks=ST.waves[c.name]?.peaks;
          if(peaks&&peaks.length){
            const a0=(sx0-x0)/w*c.dur,a1=(sx1-x0)/w*c.dur;
            const bars=Math.max(1,Math.round((sx1-sx0)/3.3));
            ctx.strokeStyle=p.mute;ctx.globalAlpha=played?.72:.4;ctx.lineWidth=1.8;
            ctx.beginPath();
            for(let j=0;j<bars;j++){
              const sa=a0+(a1-a0)*j/bars,sb=a0+(a1-a0)*(j+1)/bars;
              const lv=levelAt(c,peaks,sa,sb);
              const h=Math.max(1.6,Math.min(1,lv)*amp*.94);
              const xx=sx0+(sx1-sx0)*(j+.5)/bars;
              ctx.moveTo(xx,mid-h/2);ctx.lineTo(xx,mid+h/2);
            }
            ctx.stroke();ctx.globalAlpha=1;
          }else{
            ctx.strokeStyle=p.mute;ctx.globalAlpha=played?.6:.35;ctx.lineWidth=1.4;
            ctx.beginPath();ctx.moveTo(sx0,mid);ctx.lineTo(sx1,mid);ctx.stroke();ctx.globalAlpha=1;
          }
        }
      }else{
        ctx.fillStyle=p.base;ctx.globalAlpha=played?.9:.72;
        rr(ctx,x0,mid-6,Math.max(1,w),12,3);ctx.fill();ctx.globalAlpha=1;
      }
      // 连续人声段：紫色（有声音但还没识别出文字的部分也在这里）。
      const runs=ST.voiceRuns.get(c.name)||[];
      if(fit){
        ctx.fillStyle=p.sound;ctx.globalAlpha=played?.96:.82;
        for(const run of runs){
          const rx0=x0+run.s*pps,rx1=x0+run.e*pps;
          if(rx1<start||rx0>visR)continue;
          rr(ctx,rx0,mid-8,Math.max(1.6,rx1-rx0),16,3);ctx.fill();
        }
        ctx.globalAlpha=1;
      }else{
        for(const run of runs){
          const rx0=x0+run.s*pps,rx1=x0+run.e*pps;
          if(rx1<start||rx0>visR)continue;
          const rw=Math.max(1,rx1-rx0);
          if(!played){ctx.fillStyle=p.sound;ctx.globalAlpha=.075;rr(ctx,rx0,20,rw,bandH,Math.min(6,rw/4));ctx.fill();ctx.globalAlpha=1}
          const peaks=ST.waves[c.name]?.peaks;
          if(peaks&&peaks.length){
            const bars=Math.max(1,Math.round(rw/3.3));
            ctx.strokeStyle=p.sound;ctx.globalAlpha=played?1:.82;ctx.lineWidth=Math.min(2.2,Math.max(1,rw*.6));
            ctx.beginPath();
            for(let j=0;j<bars;j++){
              const sa=run.s+(run.e-run.s)*j/bars,sb=run.s+(run.e-run.s)*(j+1)/bars;
              const lv=levelAt(c,peaks,sa,sb);
              const h=Math.max(1.8,Math.min(1,lv)*amp*.94);
              const xx=rx0+rw*(j+.5)/bars;
              ctx.moveTo(xx,mid-h/2);ctx.lineTo(xx,mid+h/2);
            }
            ctx.stroke();ctx.globalAlpha=1;
          }
        }
      }
      // 文字稿逐句覆盖：精确覆盖每个句子的起止时间，底部色条标出“有文字”。
      const lines=ST.linesByClip.get(c.name)||[];
      for(const ln of lines){
        const lx0=x0+ln.s*pps,lx1=x0+ln.e*pps;
        if(lx1<start||lx0>visR)continue;
        const lw=Math.max(2,lx1-lx0),col=p[spkKey(ln.spk)];
        if(fit){
          ctx.fillStyle=col;ctx.globalAlpha=played?1:.92;
          rr(ctx,lx0,mid-8,Math.max(2.2,lw),16,3);ctx.fill();ctx.globalAlpha=1;
          continue;
        }
        if(!played){ctx.fillStyle=col;ctx.globalAlpha=.075;rr(ctx,lx0,20,lw,bandH,Math.min(6,lw/4));ctx.fill();ctx.globalAlpha=1}
        const peaks=ST.waves[c.name]?.peaks;
        if(peaks&&peaks.length&&lw>1.6){
          const bars=Math.max(1,Math.round(lw/3.3));
          ctx.strokeStyle=col;ctx.globalAlpha=played?1:.86;ctx.lineWidth=Math.min(2.4,Math.max(1,lw*.6));
          ctx.beginPath();
          for(let j=0;j<bars;j++){
            const sa=ln.s+(ln.e-ln.s)*j/bars,sb=ln.s+(ln.e-ln.s)*(j+1)/bars;
            const lv=levelAt(c,peaks,sa,sb);
            const h=Math.max(1.8,Math.min(1,lv)*amp*.94);
            const xx=lx0+lw*(j+.5)/bars;
            ctx.moveTo(xx,mid-h/2);ctx.lineTo(xx,mid+h/2);
          }
          ctx.stroke();ctx.globalAlpha=1;
        }
        ctx.fillStyle=col;ctx.globalAlpha=played?1:.88;
        rr(ctx,lx0,railY,lw,3.6,1.8);ctx.fill();ctx.globalAlpha=1;
      }
      // 长时间停录：压缩成固定宽度并标注。
      if(!played&&cl.gapMs>120000&&cl.gapPx>0&&(cl.comp||cl.gapPx>=44)){
        const gx=cl.x1+cl.gapPx/2;
        if(gx+cl.gapPx/2>start&&gx-cl.gapPx/2<visR){
          ctx.strokeStyle=p.unk;ctx.lineWidth=1.5;ctx.beginPath();
          ctx.moveTo(gx-4,mid+4);ctx.lineTo(gx-1,mid-4);ctx.moveTo(gx+1,mid+4);ctx.lineTo(gx+4,mid-4);ctx.stroke();
          ctx.fillStyle=p.dim;ctx.font='500 9.5px -apple-system,"PingFang SC",sans-serif';ctx.textAlign='center';ctx.globalAlpha=1;
          ctx.fillText('停录'+gapLabel(cl.gapMs),gx,7);
        }
      }
    }
  }
  function drawAxisOn(ctx,start,width,H){
    const L=ST.L,p=ST.palette,pps=L.pps;
    const steps=[1,2,5,10,15,20,30,60,120,300,600,900,1800,3600];
    let step=3600;
    for(const s of steps){if(s*pps>=68){step=s;break}}
    const stepMs=step*1000,a=xInfo(start),b=xInfo(start+width);
    if(!a||!b)return;
    const t0=Math.ceil((a.ms-1)/stepMs)*stepMs,t1=b.ms+1;
    ctx.font='500 11px -apple-system,"PingFang SC",sans-serif';ctx.textAlign='center';ctx.textBaseline='middle';
    for(let t=t0;t<=t1;t+=stepMs){
      const x=msToX(t);
      if(x<start+30||x>start+width-30)continue;
      if(inBigGap(x))continue;
      ctx.strokeStyle=p.line;ctx.lineWidth=1;ctx.globalAlpha=1;
      ctx.beginPath();ctx.moveTo(Math.round(x)+.5,19);ctx.lineTo(Math.round(x)+.5,H-3);ctx.stroke();
      ctx.fillStyle=p.dim;ctx.fillText(hms(t),x,7);
    }
  }
  function stSetCursorX(x){
    if(!Number.isFinite(x))return;
    ST.cursorX=x;
    const c=$('tlCursor');c.classList.add('on');c.style.transform='translateX('+x.toFixed(1)+'px)';
    const end=clamp(ST.paintX+ST.paintW-x,0,ST.paintW);
    $('tlOver').style.clipPath='inset(0 '+end.toFixed(1)+'px 0 0)';
  }
  function stFollowScroll(x){
    const sc=$('tlScroll'),w=sc.clientWidth;
    if(ST.totalW<=w+2||!w)return;
    if(x<sc.scrollLeft+3||x>sc.scrollLeft+w-22){
      sc.scrollLeft=clamp(x-w*.23,0,ST.totalW-w);
      paintTrack();
    }
  }
  function followPlayhead(){
    ST.manual=false;$('returnCursor').hidden=true;stHbarSync();
    if(!ST.ready||!ST.L)return;
    const sc=$('tlScroll');
    sc.scrollLeft=Math.max(0,ST.cursorX-sc.clientWidth*.3);paintTrack();
  }
  function stDrawOverview(){
    const cv=$('ovCanvas'),d=ST.data,W=cv.clientWidth,H=cv.clientHeight;
    if(!d||!W||!H)return;
    const p=ST.palette,ctx=canvas2d(cv,W,H),axis=H-16;
    const X=ms=>clamp((ms-d.from)/(d.to-d.from),0,1)*W;
    ctx.fillStyle=p.line;ctx.fillRect(0,Math.round(axis/2),W,1);
    for(const clip of d.clips){
      const x=X(clip.ts),end=X(clip.ts+clip.dur*1000);
      ctx.fillStyle=p.base;ctx.fillRect(x,axis/2-5,Math.max(1,end-x),10);
    }
    ctx.fillStyle=p.sound;ctx.globalAlpha=.85;
    for(const s of ST.spans){
      const x=X(s.t),end=X(s.t+s.dur*1000);
      ctx.fillRect(x,axis/2-8,Math.max(1.5,end-x),16);
    }
    ctx.globalAlpha=1;
    for(const l of ST.lines){
      const x=X(l.t),end=X(l.t+(l.e-l.s)*1000);
      ctx.fillStyle=p[spkKey(l.spk)];ctx.globalAlpha=.95;
      ctx.fillRect(x,axis/2-8,Math.max(1.5,end-x),16);
    }
    ctx.globalAlpha=1;ctx.fillStyle=p.dim;ctx.textBaseline='bottom';ctx.font='10.5px -apple-system,"PingFang SC",sans-serif';
    for(let hour=0;hour<=24;hour+=W>780?3:6){
      ctx.textAlign=hour===0?'left':hour===24?'right':'center';ctx.fillText(pad(hour)+':00',W*hour/24,H);
    }
  }
  function showTip(ev,clock,txt=''){
    const tip=$('tlTip');
    tip.innerHTML='<b>'+escHtml(clock)+'</b>'+escHtml(txt.slice(0,74))+(txt.length>74?'…':'');
    tip.hidden=false;
    tip.style.left=clamp(ev.clientX-20,8,innerWidth-tip.offsetWidth-8)+'px';
    tip.style.top=Math.max(8,ev.clientY-tip.offsetHeight-17)+'px';
  }
  const hideTip=()=>{$('tlTip').hidden=true};
  function zoomTimeline(direction){
    if(!ST.ready)return;
    if(!direction)ST.mode=ST.mode==='fit'?'detail':'fit';
    else if(ST.mode==='fit'){ST.mode='detail';ST.pps=5}
    else{
      ST.pps=clamp(ST.pps*(direction>0?1.4:1/1.4),1.5,60);
      if(ST.pps<2){ST.mode='fit';ST.pps=12}
    }
    stLayout();followPlayhead();
  }
