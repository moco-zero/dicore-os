(() => {
  'use strict';
  const $=id=>document.getElementById(id);
  const pending=new Map(), drafts=new Map(), steps=new Map();
  let serial=0, selected='core-settings-studio', file='', original='', loaded='', generation=0;
  let plugins=[], history=[], req='', response=null, listening=false, prefix='', submitting=false, voiceError='';
  const set=(id,text)=>{ $(id).textContent=text; };
  const status=text=>set('status',text==='就绪'?'':text);
  const key=()=>selected+'/'+file;
  function result(text,bad=false) {
    set('result',text);
    $('result').classList.toggle('bad',bad);
  }
  function rpc(op,params={}) {
    const token='action_'+(++serial);
    return new Promise((resolve,reject)=>{
      pending.set(token,r=>r.ok?resolve(r):reject(new Error((r.rolledBack?'已自动回滚 · ':'')+(r.error||'操作失败'))));
      Studio.command(token,JSON.stringify(Object.assign({op,id:selected,file},params)));
    });
  }
  function ask(text,fn) {
    set('question',text);
    $('confirm').hidden=false;
    $('no').onclick=()=>$('confirm').hidden=true;
    $('yes').onclick=()=>{ $('confirm').hidden=true; fn(); };
  }
  function path() {
    $('source').classList.toggle('dirty',drafts.size>0);
    set('path',key()+(drafts.has(key())?'  •  未保存':''));
  }
  $('code').oninput=()=>{
    if(loaded!==key()) return;
    if($('code').value===original) drafts.delete(key());
    else drafts.set(key(),{original,text:$('code').value});
    path();
  };
  async function read() {
    const ticket=++generation;
    const oldTop=loaded===key()?$('code').scrollTop:0;
    loaded=''; $('code').readOnly=true; $('code').value=''; $('save').disabled=true;
    path();
    if(!file || !selected || $('drawer').hidden || $('editor').hidden) return;
    try {
      const r=await rpc('read');
      if(ticket!==generation) return;
      const draft=drafts.get(key());
      original=draft?draft.original:r.data;
      loaded=key(); $('code').value=draft?draft.text:original;
      $('code').scrollTop=oldTop; $('code').readOnly=false; $('save').disabled=false;
      if(draft && draft.original!==r.data) result('磁盘源码已改动，草稿受保护。点击刷新可放弃草稿。',true);
    } catch(e) { result(e.message,true); }
  }
  function select(id) {
    selected=id;
    const m=plugins.find(p=>p.id===id);
    set('targetName',m ? m.name||id : '选择插件');
    for(const b of $('list').children) b.classList.toggle('current',b.dataset.id===id);
    for(const action of ['reload','toggle','editSelected']) $(action).disabled=!m;
    $('files').textContent='';
    const files=m?(m.files||[]).filter(f=>/\.(js|json|css|html|txt|md)$/i.test(f)):[];
    file=files.includes(file)?file:(m && m.entry || files[0] || '');
    for(const f of files) $('files').add(new Option(f,f,false,f===file));
    $('reset').hidden=!(m && m.builtin);
    $('delete').hidden=!m || m.builtin;
    set('toggle',m && m.enabled===false?'启用':'停用');
    $('rollback').disabled=!(m && m.backupCount);
    return read();
  }
  async function refresh() {
    try {
      const r=await rpc('list');
      plugins=r.data;
      set('count',plugins.length);
      const list=$('list'),top=list.scrollTop;
      list.textContent='';
      for(const m of plugins) {
        const btn=document.createElement('button'),sub=document.createElement('small');
        btn.dataset.id=m.id;
        btn.textContent=(m.enabled===false?'[停用] ':'')+(m.name||m.id);
        sub.textContent=m.id;
        btn.appendChild(sub);
        btn.onclick=()=>{
          result((m.name||m.id)+' · '+m.backupCount+' 个快照');
          file=''; select(m.id);
          if(picking) panel('');
        };
        list.appendChild(btn);
      }
      filterList(); list.scrollTop=top;
      await select(plugins.some(m=>m.id===selected)?selected:(plugins.length?plugins[0].id:''));
    } catch(e) { result(e.message,true); }
  }
  let picking=false;
  function filterList(){
    const query=$('search').value.trim().toLowerCase();
    let matches=0;
    for(const b of $('list').children) {
      b.hidden=!b.textContent.toLowerCase().includes(query);
      if(!b.hidden) matches++;
    }
    set('count',matches);
  }
  $('search').oninput=filterList;
  function panel(view,choose=false) {
    const showing=!!view, code=view==='code';
    picking=choose;
    $('drawer').hidden=!showing;
    document.querySelector('main').classList.toggle('split',showing);
    $('editor').hidden=!code;
    $('browser').hidden=code;
    $('editSelected').hidden=code;
    $('manage').hidden=choose;
    $('library').classList.toggle('active',showing&&!code);
    $('source').classList.toggle('active',code);
    $('codeTab').classList.toggle('active',code);
    $('pluginsTab').classList.toggle('active',!code);
    if(!showing) {generation++; return;}
    $('search').value='';
    filterList();
    const item=plugins.find(p=>p.id===selected);
    result(choose?'点击插件，切换本次对话的编辑对象':item?(item.name||item.id)+' · '+item.backupCount+' 个快照':'暂无可用插件');
    if(code) read();
    else {
      const b=$('list').querySelector('.current');
      if(b) b.scrollIntoView({block:'nearest'});
    }
  }
  $('source').onclick=()=>panel($('drawer').hidden||$('editor').hidden?'code':'');
  $('library').onclick=()=>panel($('drawer').hidden||$('browser').hidden||picking?'list':'');
  $('target').onclick=()=>panel(picking?'':'list',!picking);
  $('pluginsTab').onclick=()=>panel('list');
  $('editSelected').onclick=$('codeTab').onclick=()=>panel('code');
  $('fold').onclick=()=>panel('');
  $('files').onchange=()=>{file=$('files').value;read();};
  $('refresh').onclick=()=>drafts.has(key())?ask('放弃当前文件的草稿并重新读取？',()=>{drafts.delete(key());refresh();}):refresh();
  let busy=false;
  async function action(op) {
    if(!selected || busy) return;
    const id=selected,k=key(),text=$('code').value,m=plugins.find(p=>p.id===id);
    if(op==='save' && loaded!==k) return;
    busy=true;
    result('正在处理…');
    try {
      const r=await rpc(op,{original,content:text,enabled:m.enabled===false});
      if(op==='save' && drafts.has(k)) {
        if(drafts.get(k).text===text) drafts.delete(k);
        else drafts.get(k).original=text;
      }
      result(id+(r.removed?' 已删除':r.skipped?' 已停用':' 已重载'));
    } catch(e) { result(e.message,true); }
    finally { busy=false; await refresh(); }
  }
  const labels={reset:'恢复出厂',rollback:'回滚',delete:'删除'};
  for(const op of ['save','reload','toggle','rollback','reset','delete'])
    $(op).onclick=()=>labels[op]?ask(labels[op]+' '+selected+'？',()=>action(op)):action(op);

  function describeKey(){
    const info=JSON.parse(Studio.keyState($('url').value));
    const count=info.length || 0;
    set('key',count?'••••••••••••':'点击输入或粘贴');
    $('key').classList.toggle('filled',!!count);
    set('show-key',count?'显示':'编辑');
    set('key-status',info.valid===false?'格式有误，请编辑':(info.changed?'待保存':count?'已保存':'未填写')+(count?' · '+count+' 位':''));
    $('key-status').classList.toggle('invalid',info.valid===false);
  }
  function editKey(reveal){
    if(!$('url').value.trim()){
      set('error','请先填写接口地址，再编辑密钥');
      return;
    }
    set('error','');
    Studio.editStudioKey($('url').value,reveal);
  }
  function model() {
    Studio.discardKey();
    const m=JSON.parse(Studio.model());
    window.__studioModel=m;
    set('modelName',(m.model||m.defaultModel));
    $('url').value=m.url; $('name').value=m.model; $('name').placeholder=m.defaultModel;
    $('model-picker').hidden=true;
    $('model-tags').textContent=''; $('model-select').textContent='';
    set('model-status',''); set('model-source',''); set('model-hint','');
    $('model-hint').className='';
    $('privileged').checked=m.privileged;
    describeKey();
    set('error','');
    updateModelHint();
  }
  function modelInfo(){ return window.__studioModel || {officialDeepSeekModel:'deepseek-flash',builtinUrl:'https://api.deepseek.com',defaultModel:'deepseek-v4.1-flash'}; }
  function isOfficialUrl(){
    const u=String($('url').value||'').trim().toLowerCase();
    return u.indexOf('api.deepseek.com')>=0 || u.length===0;
  }
  function updateModelHint(){
    const info=modelInfo(), official=info.officialDeepSeekModel||'deepseek-flash';
    const url=String($('url').value||'').trim();
    const deep=url.toLowerCase().indexOf('api.deepseek.com')>=0;
    if(deep){
      $('name').placeholder=official;
      if(String($('name').value||'').trim()==='deepseek-v4.1-flash'){
        showHint('DeepSeek 官方接口 v4.1 Flash 正式名称为 '+official,true,official);
        return;
      }
    } else {
      $('name').placeholder=(info.defaultModel||'deepseek-v4.1-flash');
    }
    if(!$('model-picker').hidden) { markSelectedModel(); return; }
    $('model-hint').textContent='';
    $('model-hint').className='';
  }
  function showHint(text,warn,switchModel){
    const hint=$('model-hint');
    hint.textContent=text;
    hint.className=warn?'warn':'';
    if(switchModel){
      const btn=document.createElement('button');
      btn.type='button'; btn.className='switch-link'; btn.textContent='一键切换为 '+switchModel;
      btn.onclick=()=>{ $('name').value=switchModel; updateModelHint(); };
      hint.appendChild(btn);
    }
  }
  function markSelectedModel(){
    const current=String($('name').value||'').trim();
    let found=false;
    for(const b of $('model-tags').children){ const on=b.dataset.model===current; b.classList.toggle('current',on); if(on) found=true; }
    if($('model-select').value!==current && found) $('model-select').value=current;
    if($('model-picker').hidden) return;
    const info=modelInfo(), official=info.officialDeepSeekModel||'deepseek-flash';
    if(current && !found){
      showHint('当前输入的模型「'+current+'」不在线上列表中，请从上方列表或下拉框选择。',true,'');
      if($('url').value.toLowerCase().indexOf('api.deepseek.com')>=0 && current==='deepseek-v4.1-flash'){
        const btn=document.createElement('button'); btn.type='button'; btn.className='switch-link';
        btn.textContent='切换到 '+official;
        btn.onclick=()=>{ $('name').value=official; updateModelHint(); };
        $('model-hint').appendChild(btn);
      }
    } else if(current && found && $('url').value.toLowerCase().indexOf('api.deepseek.com')>=0 && current==='deepseek-v4.1-flash'){
      showHint('DeepSeek 官方接口 v4.1 Flash 正式名称为 '+official,true,official);
    } else {
      $('model-hint').textContent=current?'当前将使用模型：'+current:'请从列表中选择模型，或继续手动输入。';
      $('model-hint').className='';
    }
  }
  function pickModel(name){
    $('name').value=name;
    updateModelHint();
  }
  let detectSeq=0;
  function detectModels(){
    if(typeof Studio.fetchModels!=='function'){ set('error','当前宿主不支持线上模型检测'); return; }
    const token='model_'+(++detectSeq);
    const url=String($('url').value||'').trim();
    const btn=$('detect-models');
    btn.disabled=true;
    $('model-picker').hidden=false;
    set('model-status','正在检测…'); $('model-status').className='';
    set('model-source',''); $('model-tags').textContent=''; $('model-select').textContent='';
    set('model-hint',''); $('model-hint').className='';
    set('error','');
    pending.set(token,r=>{
      btn.disabled=false;
      const res=r||{};
      if(!res.ok){
        set('model-status',res.error||'检测失败'); $('model-status').className='bad';
        return;
      }
      const data=res.data||res;
      const models=data.models||res.models||[];
      const source=data.sourceUrl||res.sourceUrl||'';
      const count=data.count||models.length;
      set('model-status','检测成功 · 共 '+count+' 个模型'); $('model-status').className='';
      $('model-select').textContent='';
      $('model-tags').textContent='';
      const official=modelInfo().officialDeepSeekModel||'deepseek-flash';
      for(const name of models){
        $('model-select').add(new Option(name,name,false,name===String($('name').value||'').trim()));
        const tag=document.createElement('button');
        tag.type='button'; tag.dataset.model=name;
        tag.textContent=name;
        if(name===official || name.indexOf('deepseek-')===0) tag.className='official';
        if(name===String($('name').value||'').trim()) tag.className+=' current';
        tag.onclick=()=>pickModel(name);
        $('model-tags').appendChild(tag);
      }
      $('model-select').onchange=()=>{ if($('model-select').value) pickModel($('model-select').value); };
      set('model-source',source?('实际接口来源：'+source):'');
      markSelectedModel();
    });
    Studio.fetchModels(token,url);
  }
  $('key').onclick=()=>editKey(false);
  $('show-key').onclick=()=>editKey($('show-key').textContent==='显示');
  $('url').oninput=()=>{ describeKey(); updateModelHint(); };
  $('name').oninput=()=>{ if(!$('model-picker').hidden) markSelectedModel(); else updateModelHint(); };
  $('detect-models').onclick=detectModels;
  $('model').onclick=()=>{ model(); $('settings').hidden=false; };
  $('dismiss').onclick=()=>{ $('settings').hidden=true; Studio.discardKey(); };
  $('defaults').onclick=()=>{ Studio.discardKey(); $('name').value=$('url').value=''; $('privileged').checked=false;describeKey();set('error',''); };
  $('apply').onclick=()=>{
    const err=Studio.configure($('url').value,$('name').value,$('privileged').checked);
    if(err) { set('error',err); return; }
    $('settings').hidden=true; model(); status('配置已保存，下次任务生效');
  };
  function scroll() { $('log').scrollTop=$('log').scrollHeight; }
  const tools={
    list_plugins:'查看插件列表',read_plugin_file:'读取源码',write_plugin_file:'保存源码',patch_plugin_file:'应用修改',
    create_plugin:'创建插件',hot_reload_plugin:'热重载',rollback_plugin:'恢复快照',toggle_or_delete_plugin:'管理插件',
    inspect_byd_and_system:'检查车辆信息',deploy_tool:'部署工具',run_tool:'运行工具',list_tools:'查看工具',
    web_search:'查询资料',install_plugin_from_url:'安装插件'
  };
  const toolName=name=>tools[name]||name;
  let group=null;
  function stepStart(d) {
    $('welcome').hidden=true;
    if(!group) {
      const box=document.createElement('details');
      const summary=document.createElement('summary');
      box.appendChild(summary);
      $('log').appendChild(box);
      group={box,summary,count:0,errors:0};
    }
    group.count++;
    group.summary.textContent='正在'+toolName(d.tool)+' · 第 '+group.count+' 步';
    const el=document.createElement('div');
    el.className='step';
    el.textContent='… '+toolName(d.tool);
    group.box.appendChild(el);
    steps.set(d.index,el); scroll();
  }
  function append(cls,text) {
    group=null;
    $('welcome').hidden=true;
    const node=document.createElement('div');
    node.className=cls; node.textContent=text;
    $('log').appendChild(node); scroll(); return node;
  }
  function controls() {
    $('stop').hidden=$('interrupt').hidden=!req;
    $('clear').disabled=!!req;
    set('sendText',req?'插话':'发送');
    $('send').disabled=$('interrupt').disabled=listening;
    $('cancelVoice').hidden=!listening;
    $('prompt').readOnly=listening;
    set('micText',listening?(submitting?'转写中':'结束听写'):'语音输入');
    $('mic').classList.toggle('recording',listening);
    $('mic').disabled=submitting;
  }
  function stop() {
    if(!req) return;
    Studio.cancel();
    if(response) history.push({role:'assistant',content:response.textContent});
    history.push({role:'assistant',content:'上次执行被打断。请重新读取文件，核对已生效的变更。'});
    if(group && steps.size) group.summary.textContent='操作已停止 · '+group.count+' 步';
    for(const node of steps.values()) node.textContent+=' · 已中止';
    steps.clear();
    req=''; response=null; controls(); status('已停止'); append('step','已停止');
  }
  function send(interrupt) {
    const text=$('prompt').value.trim();
    if(!text || listening) {status('请先输入要求或结束听写');return;}
    if(interrupt) stop();
    $('prompt').value=''; resizePrompt();
    append('msg user',text);
    const message={role:'user',content:'当前选择 '+key()+'\n'+text};
    if(req && Studio.steer(req,'当前选择 '+key()+'\n'+text)) {
      history.push(message); response=null; status('已插话 · 下一步按新要求执行'); return;
    }
    req='studio_'+Date.now()+'_'+(++serial);
    response=null; steps.clear();
    const context='当前选择 '+key()+'\n'+text;
    Studio.run(req,context,JSON.stringify(history));
    history.push(message); controls(); status('正在连接模型…');
  }
  $('stop').onclick=stop;
  $('interrupt').onclick=()=>send(true);
  $('send').onclick=()=>send(false);
  function resizePrompt() {
    const el=$('prompt');
    el.style.height='';
    if(el.scrollHeight>el.clientHeight) el.style.height=el.scrollHeight+'px';
  }
  $('prompt').oninput=resizePrompt;
  function suggest(text) {
    if(listening) return;
    const input=$('prompt');
    input.value+=(input.value?'\n':'')+text;
    resizePrompt(); input.focus();
    input.setSelectionRange(input.value.length,input.value.length);
  }
  $('layout').onclick=()=>suggest('帮我调整桌面底部五张卡片的布局，保持整体风格一致。我想把');
  $('shortcut').onclick=()=>suggest('在底部导航栏添加一个快捷按钮，点击后');
  $('example').onclick=()=>suggest('请检查 '+$('targetName').textContent+' 的功能，先列出可以改进的地方，暂时不要修改源码。');
  $('prompt').onkeydown=e=>{
    if((e.ctrlKey||e.metaKey)&&e.key==='Enter'&&!e.isComposing){e.preventDefault();send(false);}
  };
  $('clear').onclick=()=>{ history=[]; group=null; steps.clear(); while($('log').lastElementChild!==$('welcome')) $('log').lastElementChild.remove(); $('welcome').hidden=false; status('就绪'); };
  $('mic').onclick=()=>{
    if(listening) { submitting=true; Studio.finish(true); controls(); return; }
    prefix=$('prompt').value;
    voiceError='';
    listening=true;
    submitting=false;
    const ok=Studio.listen();
    if(!ok) { listening=false; }
    status(listening?'持续听写中 · 结束后可编辑、发送或插话':'麦克风正忙，请稍后再试');
    controls();
  };
  $('cancelVoice').onclick=()=>{ Studio.finish(false); $('prompt').value=prefix; listening=false; submitting=false; controls(); status('已取消听写'); };
  $('close').onclick=()=>Studio.close();
  // ---------- 主题跟随（与主界面 CarOS 主题一致） ----------
  function parseColor(c){
    if(!c) return null;
    c=String(c).trim();
    let m=/^#([0-9a-f]{3}|[0-9a-f]{6})$/i.exec(c);
    if(m){
      let h=m[1];
      if(h.length===3) h=h.split('').map(x=>x+x).join('');
      return [parseInt(h.slice(0,2),16),parseInt(h.slice(2,4),16),parseInt(h.slice(4,6),16)];
    }
    m=/^rgba?\(([^)]+)\)$/i.exec(c);
    if(m){
      const p=m[1].split(',').map(x=>parseFloat(x));
      return [p[0]||0,p[1]||0,p[2]||0];
    }
    return null;
  }
  function hexOf(rgb){ return '#'+rgb.map(x=>Math.max(0,Math.min(255,Math.round(x))).toString(16).padStart(2,'0')).join(''); }
  function mix(a,b,t){
    const A=parseColor(a),B=parseColor(b);
    if(!A||!B) return a||b;
    return hexOf(A.map((x,i)=>x*(1-t)+B[i]*t));
  }
  function rgba(c,a){ const rgb=parseColor(c); return rgb?('rgba('+rgb.join(',')+','+a+')'):c; }
  function luminance(c){
    const rgb=parseColor(c);
    if(!rgb) return 0;
    const l=rgb.map(x=>x/255).map(x=>x<=0.04045?x/12.92:Math.pow((x+0.055)/1.055,2.4));
    return 0.2126*l[0]+0.7152*l[1]+0.0722*l[2];
  }
  function contrast(a,b){
    const la=luminance(a),lb=luminance(b);
    return (Math.max(la,lb)+0.05)/(Math.min(la,lb)+0.05);
  }
  function pickInk(bg){ return contrast('#ffffff',bg)>=contrast('#0b1220',bg)?'#ffffff':'#0b1220'; }
  function pick(preferred,fallback,bg,min){ return parseColor(preferred)&&contrast(preferred,bg)>=min?preferred:fallback; }
  function applyStudioTheme(t){
    if(!t) return;
    const pal=t.palette||{}, dark=!!t.dark, body=document.body;
    const accent=parseColor(pal.accent)?pal.accent:'#1677ff';
    const cardBg=parseColor(pal.cardBg)?pal.cardBg:(dark?'#121926':'#eef2f8');
    const bg=parseColor(pal.bg)?pal.bg:(dark?'#0c1118':'#eef2f8');
    const surface=dark?mix(cardBg,'#ffffff',0.06):mix(cardBg,'#ffffff',0.88);
    const top=dark?mix(bg,'#000000',0.18):mix(cardBg,'#ffffff',0.90);
    const bottom=dark?mix(cardBg,'#000000',0.45):mix(cardBg,'#ffffff',0.70);
    const lineCol=parseColor(pal.line)?pal.line:(dark?'#2a3448':'#e4e6f2');
    const border=dark?mix(surface,lineCol,0.55):lineCol;
    const ink=dark?pick(parseColor(pal.text)?pal.text:'#f1f5f9','#f1f5f9',surface,5):pick(parseColor(pal.text)?pal.text:'#141a24','#141a24',surface,5);
    const subFallback=dark?mix(surface,ink,0.62):mix(surface,ink,0.66);
    const sub=pick(pal.sub,subFallback,surface,3.2);
    const accentSoft=dark?mix(surface,accent,0.22):mix(surface,accent,0.12);
    const accentLine=dark?mix(surface,accent,0.45):mix(surface,accent,0.30);
    const accentInk=pick(dark?mix(accent,'#ffffff',0.45):mix(accent,'#000000',0.20),pickInk(accentSoft),accentSoft,4);
    const green=parseColor(pal.green)?pal.green:'#10b981';
    const blue=parseColor(pal.blue)?pal.blue:'#1677ff';
    const hot=parseColor(pal.hot)?pal.hot:'#e5484d';
    const btnA=mix(accent,'#ffffff',0.12);
    const btnB=mix(accent,'#000000',dark?0.28:0.22);
    const onAccent=pickInk(btnB);
    const V={
      '--ink':ink,'--muted':sub,'--purple':accent,'--line':border,
      '--body-bg':'radial-gradient(ellipse at 48% 35%,'+rgba(surface,dark?0.55:0.93)+' 0%,transparent 60%),radial-gradient(ellipse at 8% 55%,'+rgba(accent,dark?0.20:0.13)+',transparent 56%),radial-gradient(ellipse at 97% 62%,'+rgba(blue,dark?0.14:0.11)+',transparent 50%),linear-gradient('+top+','+bottom+')',
      '--press':mix(surface,accent,dark?0.28:0.16),'--focus-ring':accent,
      '--btn-a':btnA,'--btn-b':btnB,'--btn-shadow':rgba(accent,0.22),'--btn-fg':onAccent,
      '--chrome-bg':rgba(surface,dark?0.82:0.90),'--chrome-border':border,
      '--chrome-shadow':dark?'0 2px 6px rgba(0,0,0,.28)':'0 2px 5px rgba(49,56,105,.02)',
      '--model-fg':sub,'--model-bg':mix(surface,accent,dark?0.10:0.07),'--model-border':mix(surface,accent,0.22),
      '--active-fg':accentInk,'--active-soft':accentSoft,'--active-border':accentLine,
      '--idea-bg':rgba(surface,dark?0.80:0.86),'--idea-border':dark?mix(surface,'#ffffff',0.10):'#ffffff',
      '--idea-shadow':dark?'0 4px 18px rgba(0,0,0,.28)':'0 4px 18px rgba(56,57,144,.035)',
      '--icon-fg':accentInk,'--icon-bg':accentSoft,
      '--shortcut-bg':dark?mix(surface,'#ee8d2a',0.20):'#fff0de',
      '--shortcut-fg':dark?mix('#ee8d2a','#ffffff',0.25):'#ee8d2a',
      '--example-bg':dark?mix(surface,green,0.18):'#ddf7f2',
      '--example-fg':dark?mix(green,'#ffffff',0.20):'#009e8d',
      '--arrow':sub,'--mark-shadow':dark?'0 10px 12px rgba(0,0,0,.45)':rgba(accent,0.17),
      '--status-fg':accentInk,'--surface':surface,
      '--compose-border':dark?border:mix(lineCol,'#ffffff',0.40),'--compose-focus':accent,
      '--compose-ring':rgba(accent,dark?0.22:0.15),
      '--compose-shadow':dark?'0 10px 36px rgba(0,0,0,.35),0 2px 6px rgba(0,0,0,.25)':'0 10px 36px rgba(68,76,149,.07),0 2px 6px rgba(68,76,149,.02)',
      '--compose-focus-shadow':'0 0 0 3px '+rgba(accent,dark?0.24:0.15)+',0 9px 30px rgba(0,0,0,'+(dark?0.25:0.05)+')',
      '--placeholder':rgba(sub,0.75),
      '--target-bg':dark?mix(surface,'#ffffff',0.07):mix(surface,accent,0.06),
      '--target-fg':ink,'--mic-fg':sub,
      '--danger':hot,'--rec-bg':rgba(hot,dark?0.20:0.10),
      '--msg-bg':rgba(surface,dark?0.90:0.93),'--msg-border':dark?border:'#ffffff',
      '--msg-shadow':dark?'0 4px 12px rgba(0,0,0,.30)':'0 4px 12px rgba(32,32,96,.028)',
      '--user-a':btnA,'--user-b':btnB,'--user-fg':onAccent,
      '--step-line':accentLine,'--step-bg':rgba(surface,dark?0.06:0.35),
      '--ok-fg':dark?mix(green,'#ffffff',0.25):mix(green,'#000000',0.25),'--ok-border':rgba(green,0.55),
      '--drawer-border':border,'--drawer-shadow':dark?'0 6px 30px rgba(0,0,0,.40)':'0 6px 30px rgba(48,44,121,.06)',
      '--input-bg':dark?mix(surface,'#000000',0.25):mix(surface,accent,0.035),'--input-focus':accent,
      '--current-bg':accentSoft,'--current-fg':accentInk,
      '--path-bg':dark?mix(surface,'#000000',0.35):'#252840','--path-fg':dark?sub:'#c7c7e7',
      '--code-bg':dark?mix(surface,'#000000',0.55):'#191b30','--code-fg':dark?ink:'#f1f1fb',
      '--btn-soft':dark?mix(surface,'#ffffff',0.06):mix(surface,lineCol,0.35),
      '--edit-fg':accentInk,'--result-fg':sub,
      '--shade':dark?'rgba(0,0,0,0.62)':'rgba(23,24,57,0.38)',
      '--accent-color':accent,'--error-fg':hot,'--dirty':mix(accent,'#fd9d46',0.5),
      '--log-details-fg':dark?sub:mix(surface,ink,0.75),'--summary-bg':rgba(surface,dark?0.75:0.79),
      '--avatar-a':btnA,'--avatar-b':btnB,'--avatar-fg':onAccent,
      '--invalid-fg':hot,
      '--key-bg':dark?mix(surface,'#000000',0.22):mix(surface,accent,0.035),
      '--key-toggle-bg':accentSoft,'--key-toggle-fg':accentInk,'--key-toggle-active':accentLine
    };
    body.classList.toggle('dark',dark);
    Object.keys(V).forEach(k=>body.style.setProperty(k,V[k]));
  }
  window.receive=(type,d)=>{
    if(type==='theme'){ applyStudioTheme(d); return; }
    if(pending.has(type)) { const f=pending.get(type); pending.delete(type); f(d); return; }
    if(type==='key.changed'){describeKey();set('error','');return;}
    if(type==='shown') {panel('');refresh();return;}
    if(type==='hidden') {
      if(listening) status('听写已停止');
      panel(''); $('dismiss').click(); $('confirm').hidden=true;
      listening=false; submitting=false; controls(); return;
    }
    if(type.startsWith('speech.') && (listening || submitting)) {
      if(type==='speech.partial') { $('prompt').value=prefix+d.text; $('prompt').scrollTop=$('prompt').scrollHeight; }
      if(type==='speech.error') { voiceError=d.error || '语音识别失败'; status(voiceError); }
      if(type==='speech.final') {
        if(d.submitted) $('prompt').value=prefix+d.text;
        listening=false; submitting=false; controls(); status(voiceError || (d.submitted?'听写结束，请确认文字':'没有识别到文字'));
      }
      resizePrompt(); return;
    }
    if(!req || d.reqId!==req) return;
    switch(type) {
      case 'studio.status': status(d.text); response=null; break;
      case 'studio.delta':
        if(!response) response=append('msg','');
        response.appendChild(document.createTextNode(d.delta)); scroll(); break;
      case 'studio.step_start': stepStart(d); break;
      case 'studio.step_done': {
        const el=steps.get(d.index);
        if(el) {
          el.className='step '+(d.ok?'ok':'bad');
          el.textContent=(d.ok?'✓ ':'× ')+toolName(d.tool)+' '+d.id+' · '+d.durationMs+' ms '+d.error;
          if(group) {
            if(!d.ok) {group.errors++; group.box.open=true;}
            group.summary.textContent='执行记录 · '+group.count+' 步'+(group.errors?'，'+group.errors+' 项需关注':'');
          }
          steps.delete(d.index);
        }
        if(d.id && !/^(read|list)/.test(d.tool)) refresh();
        scroll();break;
      }
      case 'studio.recover': append('step bad','自动纠偏 · '+d.text); break;
      case 'studio.done': case 'studio.error':
        if(d.error) { append('msg bad',d.error); history.push({role:'assistant',content:'任务未完成，请检查实际文件状态后继续。'+d.error}); }
        else history.push({role:'assistant',content:d.text});
        status(d.error?'执行中断':'本次任务结束');
        req=''; response=null; controls(); refresh();break;
    }
  };
  model(); controls(); refresh();
})();
