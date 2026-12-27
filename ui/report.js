  // 活动日报：电脑自动整理证据包 → WorkBuddy 写成日报；网页与手机端共用同一页面。
  let repItems=[], repLoaded=false, repErr='', repLoading=false, repOverviewAt=0;
  let repWorker=null, repKind='report', repData=null, repSeq=0, repPoll=null, repDataLoading=false;

  function resetReport(){
    clearTimeout(repPoll);repPoll=null;
    repKind='report';repWorker=null;repData=null;repItems=[];repLoaded=false;repErr='';repSeq++;repDataLoading=false;
    if($('repBody'))$('repBody').innerHTML='<div class="skeleton"></div>';
    if($('repState'))$('repState').hidden=true;
    if($('repNotice'))$('repNotice').hidden=true;
  }
  function repOnShow(){ loadReports(false); }
  function repOnHide(){ clearTimeout(repPoll);repPoll=null; }

  async function loadReports(silent=false){
    if(phoneLocal()){
      repItems=[];repWorker=null;repLoaded=true;repErr='';repOverviewAt=Date.now();
      if(curTab==='rep')renderReportPage();
      return;
    }
    if(repLoading)return;
    repLoading=true;
    try{
      const d=await request('/api/reports',undefined,10000);
      repItems=Array.isArray(d.items)?d.items:[];repWorker=d.worker||null;
      repLoaded=true;repErr='';repOverviewAt=Date.now();
    }catch(e){
      if(!silent||!repLoaded){repErr=textOf(e);repLoaded=true;repItems=[];repWorker=null}
    }finally{repLoading=false}
    if(curTab==='rep')renderReportPage();
  }

  async function fetchReportData(date,kind,it){
    const seq=++repSeq;repDataLoading=true;
    try{
      const d=await request('/api/report?date='+date+'&kind='+kind,undefined,15000);
      if(seq!==repSeq)return;
      repData=Object.assign({},d,{_kind:kind,_dAt:it.digestAt,_rAt:it.reportAt});
    }catch(e){
      if(seq!==repSeq)return;
      repData={date:date,kind:kind,_kind:kind,_dAt:it.digestAt,_rAt:it.reportAt,_err:textOf(e),text:''};
    }
    repDataLoading=false;
    if(curTab==='rep'&&selected===date)renderReportPage();
  }

  function repHas(it){ return !!(it&&it.exists&&it.text); }

  // ---------- Markdown → 结构化 HTML（标题、段落、引用、表格、有序/无序列表、加粗）
  function repInline(s){
    return escHtml(s).replace(/\*\*(.+?)\*\*/g,'<b>$1</b>').replace(/`([^`]+)`/g,'<code>$1</code>');
  }
  function repMd(text){
    const lines=String(text||'').replace(/\r/g,'').split('\n');
    const lead=[], secs=[]; let cur=null, i=0;
    const push=html=>{ if(cur)cur.push(html); else lead.push(html); };
    const closeSec=()=>{ if(cur){secs.push('<section class="rep-sec">'+cur.join('')+'</section>');cur=null} };
    const cells=ln=>ln.trim().replace(/^\|/,'').replace(/\|$/,'').split('|').map(x=>x.trim());
    while(i<lines.length){
      const raw=lines[i], t=raw.trim();
      if(!t){i++;continue}
      if(/^#\s+/.test(t)){i++;continue} // 一级标题由页面头部显示
      if(/^---+$/.test(t)){push('<hr>');i++;continue}
      if(/^>\s?/.test(t)){
        const parts=[];
        while(i<lines.length&&/^>\s?/.test(lines[i].trim())){parts.push(lines[i].trim().replace(/^>\s?/,''));i++}
        push('<div class="rep-quote">'+parts.map(repInline).join('<br>')+'</div>');continue;
      }
      let hm=/^(#{2,4})\s+(.+)$/.exec(t);
      if(hm){
        const lvl=hm[1].length, inner=repInline(hm[2]);
        if(lvl===2){closeSec();cur=['<h3 class="rep-h rep-h2">'+inner+'</h3>']}
        else push('<h'+(lvl===3?'4':'5')+' class="rep-h rep-h'+lvl+'">'+inner+'</h'+(lvl===3?'4':'5')+'>');
        i++;continue;
      }
      if(/^\|/.test(t)){
        const rows=[];
        while(i<lines.length&&/^\s*\|.*\|\s*$/.test(lines[i])){rows.push(cells(lines[i]));i++}
        if(rows.length>=2&&rows[1].every(c=>/^:?-{2,}:?$/.test(c)))rows.splice(1,1);
        const head=rows.shift()||[];
        let h='<div class="rep-table"><table>';
        if(head.length)h+='<thead><tr>'+head.map(c=>'<th>'+repInline(c)+'</th>').join('')+'</tr></thead>';
        h+='<tbody>'+rows.map(r=>'<tr>'+r.map(c=>'<td>'+repInline(c)+'</td>').join('')+'</tr>').join('')+'</tbody></table></div>';
        push(h);continue;
      }
      if(/^[-*•]\s+/.test(t)){
        const items=[];
        while(i<lines.length&&/^[-*•]\s+/.test(lines[i].trim())){
          const it={text:lines[i].trim().replace(/^[-*•]\s+/,''),sub:[]};i++;
          while(i<lines.length&&/^\s{2,}[-*•]\s+/.test(lines[i])){it.sub.push(lines[i].trim().replace(/^[-*•]\s+/,''));i++}
          items.push(it);
        }
        push('<ul>'+items.map(it=>'<li>'+repInline(it.text)+(it.sub.length?'<ul>'+it.sub.map(x=>'<li>'+repInline(x)+'</li>').join('')+'</ul>':'')+'</li>').join('')+'</ul>');continue;
      }
      if(/^\d+[.、]\s+/.test(t)){
        const items=[];
        while(i<lines.length){
          const tr=lines[i].trim();
          if(/^\d+[.、]\s+/.test(tr)){
            const it={text:tr.replace(/^\d+[.、]\s+/,''),sub:[]};i++;
            while(i<lines.length&&/^\s{2,}[-*•]\s+/.test(lines[i])){it.sub.push(lines[i].trim().replace(/^[-*•]\s+/,''));i++}
            items.push(it);
            let j=i;while(j<lines.length&&!lines[j].trim())j++;
            if(j<lines.length&&/^\d+[.、]\s+/.test(lines[j].trim())){i=j;continue}
            break;
          }
          break;
        }
        push('<ol>'+items.map(it=>'<li>'+repInline(it.text)+(it.sub.length?'<ul>'+it.sub.map(x=>'<li>'+repInline(x)+'</li>').join('')+'</ul>':'')+'</li>').join('')+'</ol>');continue;
      }
      const para=[];
      while(i<lines.length&&lines[i].trim()&&!/^(#{2,4}\s|>|\||[-*•]\s|\d+[.、]\s|---+$)/.test(lines[i].trim())){para.push(lines[i].trim());i++}
      if(!para.length){push('<p>'+repInline(t)+'</p>');i++;continue}
      push('<p>'+para.map(repInline).join('<br>')+'</p>');
    }
    closeSec();
    return lead.join('')+secs.join('');
  }

  // ---------- 各区域渲染
  function renderRepList(){
    const el=$('repList');
    if(!repLoaded){el.innerHTML='<div class="skeleton"></div>';return}
    $('repCount').textContent=repItems.length?repItems.length+' 天':'';
    if(!repItems.length){
      el.innerHTML='<div class="empty-inline">还没有日报。手表把录音传到电脑后会自动整理。</div>';
      return;
    }
    el.innerHTML=repItems.map(it=>{
      const d=new Date(it.date+'T12:00:00'),wd='周'+'日一二三四五六'[d.getDay()];
      const st=it.hasReport&&!it.pending?'ok':it.hasDigest?(it.hasReport?'stale':'pending'):'none';
      const tag=st==='ok'?'已生成':st==='stale'?'待更新':st==='pending'?'待生成':'整理中';
      const bits=[];if(it.clips)bits.push(it.clips+' 段录音');if(it.lines)bits.push(it.lines+' 句');
      const sub=bits.join(' · ')||('查看'+tag);
      return '<button type="button" class="rep-li'+(it.date===selected?' on':'')+'" data-rep-date="'+it.date+'" aria-pressed="'+(it.date===selected)+'">'+
        '<span class="rep-li-d"><b>'+(d.getMonth()+1)+'/'+d.getDate()+'</b><small>'+wd+'</small></span>'+
        '<span class="rep-li-t"><b>'+tag+'</b><small>'+escHtml(sub)+'</small></span>'+
        '<i class="rep-li-dot '+st+'"></i></button>';
    }).join('');
  }

  function repStateHTML(kind,heading,detail,retry=false){
    return '<div class="empty rep-empty">'+(kind==='work'?'<i class="sum-spin rep-big-spin"></i>':icon(kind,30))+
      '<b>'+escHtml(heading)+'</b>'+(detail?'<p>'+escHtml(detail)+'</p>':'')+
      (retry?'<button type="button" class="btn outline" data-rep-retry>重新加载</button>':'')+'</div>';
  }

  function repWorkerLine(w,it){
    const el=$('repWorker');
    if(!el)return;
    if(phoneLocal()){el.textContent='手机离线，连接家里的 Mac 后可查看日报。';return}
    if(w){
      const phase=w.phase==='transcribing'?'正在本地转写':w.phase==='analyzing'?'正在整理波形与说话人':w.phase==='tagging'?'正在识别声音线索':'正在等待';
      el.innerHTML='<span class="rep-work-line"><i class="sum-spin"></i>'+phase+' '+escHtml(w.date||'')+(w.total?(' · '+(w.done||0)+'/'+w.total+' 段'):'')+'</span>';
      return;
    }
    if(repErr){el.textContent='暂时无法读取电脑上的日报。';return}
    if(it&&it.hasReport&&!it.pending)el.textContent='这一天已生成，最新记录已整理完。';
    else if(it&&it.pending)el.textContent='证据包已更新，等 WorkBuddy 写入或更新日报。';
    else el.textContent='有新录音时会自动开始整理，不需要手动操作。';
  }

  function renderReportPage(){
    if(!selected||curTab!=='rep')return;
    if(!repLoaded&&!repLoading){loadReports(false);return}
    renderRepList();
    const it=repItems.find(x=>x.date===selected)||null;
    const w=(repWorker&&repWorker.date===selected&&repWorker.phase&&repWorker.phase!=='idle')?repWorker:null;
    repWorkerLine(w,it);
    $('repTitle').textContent=dayText(selected)+' · 活动日报';
    const kindEl=$('repKind'),stateEl=$('repState'),noticeEl=$('repNotice'),bodyEl=$('repBody'),metaEl=$('repMeta');
    // 当前应展示哪种内容：有日报看日报（默认），没有日报但有证据包先看证据包
    const eff=it?(repKind==='digest'&&it.hasDigest?'digest':(it.hasReport?'report':'digest')):null;
    const both=!!(it&&it.hasReport&&it.hasDigest);
    kindEl.hidden=!both;
    if(both)kindEl.querySelectorAll('[data-kind]').forEach(b=>{const on=b.dataset.kind===eff;b.classList.toggle('on',on);b.setAttribute('aria-selected',on?'true':'false')});
    // 状态条（胶囊）
    let pill='';
    if(w){
      const txt=w.phase==='waiting'?'等待录音传完':w.phase==='tagging'?'整理证据包中':('本地整理 '+(w.done||0)+'/'+(w.total||0));
      pill='<span class="rep-pill work"><i class="sum-spin"></i>'+escHtml(txt)+'</span>';
    }else if(it&&eff==='report')pill=it.pending?'<span class="rep-pill warn"><i class="live-dot"></i>日报待更新</span>':'<span class="rep-pill ok"><i class="live-dot on"></i>日报已生成</span>';
    else if(it&&eff==='digest')pill=it.pending?'<span class="rep-pill wait"><i class="sum-spin"></i>等待生成日报</span>':'<span class="rep-pill ok"><i class="live-dot on"></i>证据包</span>';

    // 无任何产出：按后台状态显示进度或空态
    if(!it){
      kindEl.hidden=true;noticeEl.hidden=true;bodyEl.innerHTML='';
      stateEl.hidden=false;metaEl.innerHTML=pill;
      if(phoneLocal()){stateEl.innerHTML=repStateHTML('rep','日报保存在电脑上','手机没连上家里的 Mac。回到家连上同一网络，会自动显示当天日报。');return}
      if(repErr&&!repItems.length){stateEl.innerHTML=repStateHTML('refresh','暂时读不到日报',repErr,true);return}
      const clips=(day&&day.date===selected&&day.segs)?day.segs:[];
      if(w){
        const bar=w.total?Math.round(Math.max(0,Math.min(1,(w.done||0)/(w.total||1)))*100):8;
        const title=w.phase==='waiting'?'录音还在同步，稍等片刻':w.phase==='tagging'?'正在识别声音线索并整理证据包':'正在本地整理这一天的录音';
        stateEl.innerHTML=repStateHTML('work',title,(w.msg||'')+(w.total?(' · '+(w.done||0)+'/'+w.total+' 段'):''))+
          '<div class="sp-bar rep-bar"><i style="width:'+Math.max(5,bar)+'%"></i></div>'+
          '<p class="rep-hint">整理完成后会自动生成证据包，随后 WorkBuddy 会把证据写成日报显示在这里。</p>';
        repSchedule(it,eff,w);
        return;
      }
      if(clips.length){
        if(selected<dashShift(todayDash(),-1)){
          const d=new Date(selected+'T12:00:00');
          stateEl.innerHTML=repStateHTML('rep','这一天还没有日报','有 '+clips.length+' 段录音，但还没有生成证据包；可以直接让我「写 '+(d.getMonth()+1)+' 月 '+d.getDate()+' 日的日报」来补写。');
          clearTimeout(repPoll);repPoll=null;
          return;
        }
        stateEl.innerHTML=repStateHTML('work','已收到这一天的录音','正在等待自动整理，稍后这里会出现证据包和日报。');
        repSchedule(it,eff,w);
        return;
      }
      if(day&&day.date===selected){
        stateEl.innerHTML=repStateHTML('headset','这一天没有录音','其他有录音的日期可以在日历里选择。');
        repSchedule(it,eff,w);
        return;
      }
      stateEl.innerHTML='<div class="skeleton"></div>';
      repSchedule(it,eff,w);
      return;
    }

    stateEl.hidden=true;
    metaEl.innerHTML=pill;
    // 计数信息
    const bits=[];
    if(it.clips)bits.push(it.clips+' 段录音');
    if(it.dur)bits.push('约 '+longTime(it.dur));
    if(it.lines)bits.push(it.lines+' 句文字');
    if(eff==='report'&&it.reportAt)bits.push(timeHM(it.reportAt)+' 生成');
    else if(eff==='digest'&&it.digestAt)bits.push(timeHM(it.digestAt)+' 整理');
    metaEl.innerHTML=pill+(bits.length?'<span class="rep-meta-t">'+escHtml(bits.join(' · '))+'</span>':'');

    // 横幅提示
    let notice='';
    if(eff==='digest'&&!it.hasReport)notice='<i class="sum-spin"></i><span>证据包已就绪，正在等待 WorkBuddy 写成日报；写好会自动显示在这里，也可以直接让我「写 '+(new Date(selected+'T12:00:00').getMonth()+1)+' 月 '+new Date(selected+'T12:00:00').getDate()+' 日的日报」。</span>';
    else if(eff==='report'&&it.pending)notice='<span>录音有更新，证据包已重新整理；上面的日报还是上一版，WorkBuddy 更新后会自动替换。</span>';
    else if(w&&eff==='report')notice='<span>后台正在整理新上传的录音'+(w.total?('（'+(w.done||0)+'/'+w.total+' 段）'):'')+'，完成后日报会跟着更新。</span>';
    noticeEl.hidden=!notice;noticeEl.innerHTML=notice;
    if(eff==='digest'&&!it.hasReport)noticeEl.className='notice rep-notice info';
    else if(eff==='report'&&it.pending)noticeEl.className='notice rep-notice';
    else noticeEl.className='notice rep-notice info';

    // 正文
    if(!repData||repData.date!==selected||repData._kind!==eff||repData._dAt!==it.digestAt||repData._rAt!==it.reportAt){
      if(repData&&repData.date===selected&&repData._err){} // 报错时直接展示在下面
      else{
        bodyEl.innerHTML='<div class="skeleton"></div>';
        if(!repDataLoading)fetchReportData(selected,eff,it);
        repSchedule(it,eff,w);
        return;
      }
    }
    if(repData._err){
      bodyEl.innerHTML=repStateHTML('refresh','日报内容暂时读不出来',repData._err,true);
      repSchedule(it,eff,w);
      return;
    }
    const html=repMd(repData.text||'');
    bodyEl.innerHTML=(html||'<div class="empty-inline">这篇日报还没有正文。</div>')+
      '<div class="rep-foot">'+(eff==='report'?'日报由 WorkBuddy 根据证据包整理；时间、地点与原话以转写和位置记录为准，声音事件仅作线索。':'证据包：转写 + 声纹 + 声音事件 + 位置轨迹的原始线索汇编。')+
      '<span>文件：文稿/行程记录/reports/'+selected+(eff==='report'?'.md':'.digest.md')+'</span></div>';
    repSchedule(it,eff,w);
  }

  function timeHM(ms){const d=new Date(ms);return pad(d.getHours())+':'+pad(d.getMinutes())}
  function repSchedule(it,eff,w){
    clearTimeout(repPoll);repPoll=null;
    if(!S||phoneLocal()||repErr)return;
    const hasClips=!!(day&&day.date===selected&&day.segs&&day.segs.length);
    const pending=!!w||!it||(it&&it.pending)||!!(it&&it.hasDigest&&!it.hasReport)||!(it&&it.hasReport);
    if(!pending)return;
    if(!it&&!hasClips&&!w)return;
    const fast=!!w||(it&&it.pending&&(Date.now()-it.digestAt<120000));
    const d0=selected;
    repPoll=setTimeout(()=>{
      if(curTab!=='rep'||selected!==d0)return;
      if(document.hidden){repSchedule(repItems.find(x=>x.date===d0)||null,null,null);return}
      loadReports(true);
    },fast?3600:20000);
  }

  $('repKind').addEventListener('click',ev=>{
    const b=ev.target.closest('[data-kind]');if(!b)return;
    repKind=b.dataset.kind;repData=null;renderReportPage();
  });
  $('repList').addEventListener('click',ev=>{
    const b=ev.target.closest('[data-rep-date]');if(b)selectDate(b.dataset.repDate);
  });
  for(const id of ['repState','repBody']){
    $(id).addEventListener('click',ev=>{
      if(ev.target.closest('[data-rep-retry]')){repData=null;loadReports(false)}
    });
  }
