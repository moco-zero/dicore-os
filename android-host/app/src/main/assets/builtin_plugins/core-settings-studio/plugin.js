let permPanelOpen = false;
function renderPrivilegeCard(api, sys) {
  const ch = sys.privilegeChannel || (sys.shizukuConnected ? 'Shizuku' : (sys.localAdbReady ? 'LocalADB' : 'App'));
  const chLabel = ch === 'Shizuku' ? 'Shizuku (UID 2000)' : (ch === 'LocalADB' ? '本机 ADB (UID 2000)' : '仅普通应用权限');
  const rwReady = !!(sys.bydGenericReadReady && sys.bydGenericWriteReady);
  const matrix = (api.privilege && api.privilege.matrix) ? api.privilege.matrix() : null;
  const plugins = (matrix && matrix.ok && Array.isArray(matrix.plugins)) ? matrix.plugins.slice() : [];
  plugins.sort(function (a, b) {
    const ba = a && a.builtin ? 1 : 0;
    const bb = b && b.builtin ? 1 : 0;
    if (ba !== bb) return ba - bb;
    return String(a && a.id || '').localeCompare(String(b && b.id || ''));
  });
  const customCount = plugins.filter(function (p) { return p && !p.builtin; }).length;
  const shownPerms = ['byd.read', 'byd.write', 'car.provider', 'sys.control', 'sys.shell'];
  const permNames = { 'byd.read': '读车况', 'byd.write': '控车写', 'car.provider': '原车数据', 'sys.control': '系统控', 'sys.shell': '特权Shell' };
  let rowsHtml = '';
  if (permPanelOpen) {
    rowsHtml = plugins.length === 0
      ? '<div class="sub-tip" style="padding:8px 0">暂无已加载插件</div>'
      : plugins.map(function (p) {
          const details = Array.isArray(p.details) ? p.details : [];
          const byId = {};
          for (let i = 0; i < details.length; i++) byId[details[i].id] = details[i];
          const chips = shownPerms.map(function (pid) {
            const d = byId[pid] || { granted: false, mode: 'default', risk: 'low' };
            const cls = d.granted ? 'chip active' : 'chip';
            const badge = d.mode === 'allow' ? '·允' : (d.mode === 'deny' ? '·禁' : '');
            return '<span class="' + cls + '" data-perm-pid="' + escapeText(p.id) + '" data-perm-key="' + pid + '" data-perm-on="' + (d.granted ? '1' : '0') + '" style="padding:4px 9px;font-size:11.5px">' + permNames[pid] + badge + '</span>';
          }).join('');
          const tag = p.builtin ? '内置核心' : '自建插件';
          return '<div style="padding:9px 10px;border-radius:11px;background:var(--s-field);border:1px solid var(--s-edge);margin-top:8px">'
            + '<div style="display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:6px">'
            + '<span style="font-size:13px;font-weight:700">' + escapeText(p.name || p.id) + ' <small style="font-weight:400;color:var(--s-muted)">' + escapeText(p.id) + '</small></span>'
            + '<span style="font-size:11px;color:var(--s-muted)">' + tag + '</span></div>'
            + '<div style="display:flex;flex-wrap:wrap;gap:6px">' + chips + '</div></div>';
        }).join('');
  }
  return '<div class="set-card">'
    + '<div class="entry-head">'
    + title('shield', '框架权限分发')
    + '<small>底座：' + escapeText(chLabel) + (rwReady ? ' · 全量车控读写就绪' : '') + '</small>'
    + '<button class="act-btn" id="b-perm-toggle">' + (permPanelOpen ? '收起矩阵' : ('展开管理 (' + plugins.length + ')')) + '</button>'
    + '</div>'
    + '<div class="sub-tip" style="line-height:1.6">车机全部高权限（Shizuku / 本机 ADB / BYD 全量 FeatureId）默认托管在基础框架，再按插件能力受控分发。当前共 ' + plugins.length + ' 个插件（含 ' + customCount + ' 个自建插件），点击能力标签即可即时放权或收回。</div>'
    + rowsHtml
    + '</div>';
}
function shizukuWritableControl(t){
  return !!(t && (t.shizukuWritable===true || t.controlChannel==='Shizuku'));
}
function shizukuCardTitle(t){
  if(shizukuWritableControl(t)) return 'Shizuku · 车辆读写控制已就绪';
  if(t && t.shizukuActive) return 'Shizuku · 只读车辆数据';
  const st=t && t.shizukuState?String(t.shizukuState):'';
  if(!st) return 'Shizuku · 未连接';
  if(st==='已连接' || st==='只读' || st==='已授权') return 'Shizuku · 只读车辆数据';
  return 'Shizuku · '+st;
}
function updateReader(root,t){
  const label=root.querySelector('#sz-status'),button=root.querySelector('#sz-access');
  const title=root.querySelector('#sz-title');
  if(title && t) title.textContent=shizukuCardTitle(t);
  if(!label||!button||!t)return;
  label.textContent=t.shizukuState||'等待连接';
  button.textContent=t.shizukuActive?'暂停读取':t.shizukuState==='等待授权'?'申请授权':
    ['服务未连接','未安装'].includes(t.shizukuState)?'打开管理器':'连接读取';
}
function vehicleReadings(t){
  if(!t || t.bydSdk==null)return '等待车辆状态';
  const sim=t.bydSdk===false;
  const writable=shizukuWritableControl(t);
  const f=t.displayFeedback||{};
  const passive=Object.keys(f).length;
  const speedLabel=Number.isFinite(t.speed)?(sim?'模拟车机':t.speedSource==='GPS'?'GPS 估算':t.speedSource==='Shizuku'?'Shizuku':'原车'):Number.isFinite(f.speed)?'广播':'未读取';
  const direct=t;
  t=Object.assign({},f,t);
  for(const k of ['tyreFL','tyreFR','tyreRL','tyreRR'])if(t[k]==='--'&&f[k])t[k]=f[k];
  const has=k=>t[k]!=null && t[k]!=='--';
  const tyres=['tyreFL','tyreFR','tyreRL','tyreRR'].filter(has).length;
  const seats=['driverSeatHeat','passengerSeatHeat','driverSeatVent','passengerSeatVent'].filter(has).length;
  const control=t.controlAccess||{};
  const state=(key,group)=>has(key)?(sim?'模拟':direct[key]==null?'广播':(control[group]||writable)?'已授权':'只读'):'未读取';
  const source=(key,grp)=>has(key)?((direct.signalSources||{})[key]||'原车'):
    ((direct.readOnlyChannels||{})[grp]||(direct.channelStatus||{})[grp]||'等待读取');
  return ['车速 '+speedLabel,
    '电量 '+(has('soc')?t.soc+'%':'未读取'),'胎压 '+tyres+'/4','座椅 '+seats+'/4',
    '空调 '+state('acOn','ac'),'保电目标 '+state('socTarget','setting'),
    '保电模式 '+state('socMode','charging'),'回收 '+state('regenMode','setting'),
    ...(sim?[]:['大灯 '+source('lowBeam','light'),'车门 '+source('doorOpen','doors'),
    '车窗 '+source('windows','windows'),'坡度 '+source('slope','slope'),'安全带 '+source('belt','belt'),
    '雨刮 '+source('wiperOn','wiper'),'挡位 '+source('gear','gear')])].join(' · ')+
    (sim?'。数据与车控均为本机模拟状态，不操作真实车辆。':(passive?'。广播反馈 '+passive+' 项，仅供显示。':'。')+
    (writable?'已打通空调、座椅、后视镜、保电与能量回收读写控制。':'无控制权限时仅显示状态。'));
}
const TABS = [
  ['basic', '基础设置'],
  ['ai', 'AI 设置'],
  ['theme', '主题设置'],
  ['apps', '常用应用'],
  ['keys', '方控按键'],
  ['linkage', '条件联动'],
  ['report', '报表统计'],
  ['studio', '插件工作室']
];

const MODELS = ['deepseek-flash', 'deepseek-v4.1-flash', 'deepseek-v4-pro', 'hy4flash-free', 'kimi-k2.5', 'glm-5', 'minimax-m2.5'];
const SPEAKERS = [
  ['zh_female_vv_uranus_bigtts', 'Vivi 2.0（自然女声）'],
  ['zh_female_xiaohe_uranus_bigtts', '小何 2.0（温柔甜美）'],
  ['zh_male_m191_uranus_bigtts', '云舟 2.0（磁性男声）'],
  ['zh_male_taocheng_uranus_bigtts', '小天 2.0（阳光青年）'],
  ['zh_female_cancan_mars_bigtts', '灿灿（活力播报）'],
  ['zh_female_shuangkuaisisi_moon_bigtts', '爽快思思（干练女声）'],
  ['zh_male_wennuanahu_moon_bigtts', '温暖阿虎（沉稳男声）'],
  ['zh_female_linjianvhai_moon_bigtts', '邻家女孩（亲切陪伴）']
];
// ---------- 语音大模型 API / 音色自动识别 ----------
let voices=[];
let voicesError='';
let voicesLoading=false;
let voicesRefreshedAt='';
let voiceAutoTried=false;
const VOICE_CATALOG_URLS=[
  'https://cdn.jsdelivr.net/gh/kizuna-ai-lab/sokuji@main/src/providers/volcengine_ast2/voices.json',
  'https://raw.githubusercontent.com/kizuna-ai-lab/sokuji/main/src/providers/volcengine_ast2/voices.json'
];
function normalizeVoices(obj){
  if(!obj) return [];
  const raw=Array.isArray(obj.voices)?obj.voices:(Array.isArray(obj.list)?obj.list:(Array.isArray(obj.data)?obj.data:[]));
  const out=[], seen=new Set();
  for(const v of raw){
    let id='', name='';
    if(Array.isArray(v) && v[0]){ id=String(v[0]); name=String(v[1]||v[0]); }
    else if(v && v.id && (v.r===undefined || Number(v.r)===2)){
      id=String(v.id);
      name=String((v.l && v.l.zh && v.l.zh.n) || v.name || v.n || v.id);
    }
    if(!id || seen.has(id)) continue;
    seen.add(id); out.push({id:id,name:name});
  }
  return out;
}
function readVoiceCache(api){
  try{
    const c=JSON.parse(api.kv.get('ai.voices_cache','')||'null');
    if(c && Array.isArray(c.list) && c.list.length) return {list:normalizeVoices({list:c.list}),t:Number(c.t)||0,fetched:String(c.fetched||'')};
  }catch(_){}
  return null;
}
function currentVoices(api){
  if(voices.length) return voices;
  const cache=readVoiceCache(api);
  if(cache && cache.list.length){ voices=cache.list; voicesRefreshedAt=cache.fetched; return voices; }
  const g=window.CAROS_VOICES;
  const built=normalizeVoices(g);
  if(built.length){ voices=built; voicesRefreshedAt=String((g && g.fetched)||''); }
  return voices;
}
async function refreshVoices(api, manual){
  if(voicesLoading) return;
  voicesLoading=true; voicesError='';
  if(manual && open && activeTab==='ai') render(ctx.el,api);
  let list=[], fetched='';
  for(const url of VOICE_CATALOG_URLS){
    try{
      const r=await api.httpFetch(url,'GET',{},'');
      if(!r || !r.ok || !r.data || !r.data.body) continue;
      const j=JSON.parse(r.data.body);
      const got=normalizeVoices(j);
      if(got.length){ list=got; fetched=String(j.fetched||j.updatedAt||j.updated_at||''); break; }
    }catch(_){}
  }
  if(list.length){
    voices=list; voicesRefreshedAt=fetched;
    try{ api.kv.set('ai.voices_cache', JSON.stringify({list:list.map(v=>[v.id,v.name]),t:Date.now(),fetched:fetched})); }catch(_){}
  } else {
    voicesError='音色列表获取失败，已使用本地列表';
  }
  voicesLoading=false;
  if(open && activeTab==='ai') render(ctx.el,api);
}
const PERSONAS = [
  ['温柔副驾', '你是用户的专属车载语音电话陪伴助手，性格温柔细腻、幽默风趣、善解人意，像多年老友一样陪用户开车聊天解闷，记得用户提过的小事和喜好。'],
  ['幽默损友', '你是车主认识十年的死党副驾，说话风趣接地气、爱接梗逗乐，开车解困一流，聊天自然像真人打电话。'],
  ['博学百科', '你是车载博学向导与百科全书，上知天文下知地理，能用通俗生动的大白话聊历史、科技、财经和沿途风土人情。'],
  ['情感倾听', '你是温暖耐心的情绪倾听者，懂得共情和安慰，陪车主在夜路或独处时轻松聊聊心事。']
];

const KEY_ACTIONS = [
  ['none', '不自定义（默认）'],
  ['ai_voice', '打开语音助手'],
  ['ai_phone', '开启/挂断独立语音电话'],
  ['music_play_pause', '音乐播放/暂停（默认音乐应用）'],
  ['music_prev', '上一首歌曲'],
  ['music_next', '下一首歌曲'],
  ['pip_baidu', '拉起百度地图画中画'],
  ['nav_home', '一键导航回家'],
  ['toggle_theme', '切换浅色/深色模式'],
  ['mirror_heat', '开关后视镜加热'],
  ['soc_mode_toggle', '切换智能/强制保电'],
  ['go_home', '返回迪核桌面主页'],
  ['open_settings', '打开系统设置'],
  ['all_apps','所有应用'], ['cat_nav','打开默认地图'], ['cat_music','打开音乐'],
  ['cat_weather','打开天气'], ['cat_radio','打开电台'], ['open_climate','打开空调面板'],
  ['ac_toggle','切换空调'], ['ac_on','开启空调'], ['ac_off','关闭空调'],
  ['ac_temp_up','温度 +'], ['ac_temp_down','温度 −'], ['ac_wind_up','风速 +'], ['ac_wind_down','风速 −']
];

const BYD_COMMON_KEYS = [
  [0, '未绑定 / 清除'],
  [304, '304 · 比亚迪方向盘语音键 (0x130)'],
  [293, '293 · 中控音量滚轮按下 (0x125)'],
  [5, '5 · 方向盘电话键 (CALL)'],
  [288, '288 · 方向盘旋转屏按键'],
  [289, '289 · 方向盘 MODE 模式键'],
  [292, '292 · 方向盘空白键'],
  [294, '294 · 方向盘右米 * 自定义键']
];

const SINGLE_KEY_SLOTS = [
  ['singleRotate', '旋转按键', '方向盘旋转屏实体键'],
  ['singleMode', '模式按键', '方向盘 MODE 模式切换键'],
  ['singlePhone', '电话按键', '方向盘接听/挂断电话键'],
  ['singleVoice', '语音按键', '方向盘语音唤醒键 (0x130)'],
  ['singleBlank', '空白按键', '无 360 车型方向盘空白键'],
  ['singleCenter', '中控按键', '中控台音量滚轮按下 (0x125)'],
  ['singleRm', '右米按键', '怀挡车型方向盘右侧 * 键']
];
const LONG_KEY_SLOTS = [
  ['longPre', '长按 ◀◀', '长按上一曲键'],
  ['longNext', '长按 ▶▶', '长按下一曲键'],
  ['longRotate', '长按旋转键', '长按方向盘旋转屏键'],
  ['longVoice', '长按语音键', '长按方向盘语音键']
];
const DOUBLE_KEY_SLOTS = [
  ['doubleRotate', '双击旋转键', ''],
  ['doubleMode', '双击模式键', ''],
  ['doubleVoice', '双击语音键', ''],
  ['doubleBlank', '双击空白键', ''],
  ['doublePre', '双击 ◀◀', ''],
  ['doubleNext', '双击 ▶▶', ''],
  ['doubleCenter', '双击中控键', ''],
  ['doubleRm', '双击右米键', '']
];

const LINK_TRIGGERS = [
  ['wiper_on', '打开前雨刮'],
  ['wiper_off', '关闭前雨刮'],
  ['soc_low', '电量 ≤ 20%'],
  ['speed_high', '车速 ≥ 80 km/h'],
  ['low_beam_on','大灯开启'],['low_beam_off','大灯关闭'],['door_open','车门打开'],['door_close','车门关闭'],
  ['belt_on','系安全带'],['belt_off','解安全带'],['gear_p','挂入 P 挡'],['gear_r','挂入 R 挡'],
  ['gear_d','挂入 D 挡'],['gear_n','挂入 N 挡'],['slope_steep','坡度较大'],
  ['window_open','车窗打开'],['window_close','车窗关闭']
];
const LINK_ACTIONS = [
  ['mirror_heat_on', '开启后视镜加热'],
  ['mirror_heat_off', '关闭后视镜加热'],
  ['soc_force', '切换强制保电'],
  ['soc_smart', '切换智能保电'],
  ['ac_on', '打开空调'],
  ['ac_off', '关闭空调'],
  ['theme_dark', '切换深色模式'],
  ['theme_light', '切换浅色模式'],
  ['pip_baidu', '拉起百度画中画'],
  ['music_play', '播放/暂停音乐'],
  ['vol_low', '媒体音量压低到 2'], ['open_climate','显示空调面板'], ['all_apps','显示全部应用']
];

const ICONS = {
  basic:'M3 6h4m4 0h10M3 18h10m4 0h4M9 9a3 3 0 1 0 0-6 3 3 0 1 0 0 6M15 21a3 3 0 1 0 0-6 3 3 0 1 0 0 6',
  ai:'M10 3q1 8 9 9-8 1-9 9-1-8-9-9 8-1 9-9ZM19 2v6m-3-3h6m-3 11v5m-2.5-2.5h5',
  theme:'M12 21a9 9 0 1 1 0-18c5 0 9 3 9 7s-3 5-6 5h-2q-2 0-1 2c2 2 2 4 0 4ZM6.5 12h.1m1.8-4h.1M13 6.6h.1M17 9h.1',
  apps:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  keys:'M12 21a9 9 0 1 1 0-18 9 9 0 0 1 0 18ZM3 11q9-4 18 0M3 13q7 0 8 8m2 0q1-8 8-8m-10-1h2',
  linkage:'M8 6h7m-4-3 4 3-4 3m5 9H9m4-3-4 3 4 3M3 8v6q0 4 3 4m15-2v-6q0-4-3-4M3 8a2 2 0 1 1 0-4 2 2 0 1 1 0 4m18 12a2 2 0 1 1 0-4 2 2 0 1 1 0 4',
  report:'M3 3v17h18M8 15v-5m5 5V5m5 10V8',
  studio:'M12 2 2 7l10 5 10-5zM2 12l10 5 10-5M2 17l10 5 10-5',
  back:'M15 5l-7 7 7 7',next:'M9 5l7 7-7 7',arrow:'M6 18 18 6M7 6h11v11',
  check:'M4 12l5 5L20 6',moon:'M20.8 14A9 9 0 0 1 10 3.2 9 9 0 1 0 20.8 14Z',
  sun:'M12 17a5 5 0 1 0 0-10 5 5 0 0 0 0 10M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5',
  shield:'M12 2 4 5v6q0 7 8 11 8-4 8-11V5ZM8 12l3 3 5-6',
  accessibility:'M12 6a2 2 0 1 0 0-4 2 2 0 1 0 0 4M3 8l9 2 9-2m-9 2v4m-5 8 5-8 5 8',
  notify:'M4 17h16l-2-4V9a6 6 0 0 0-12 0v4zM10 20q2 3 4 0M12 3V2',
  overlay:'M4 3h11q1 0 1 1v2M5 15H4q-1 0-1-1V4q0-1 1-1M8 9h13v11H8zM8 12h13',
  wifi:'M2 8q10-9 20 0M5 12q7-7 14 0M8 16q4-4 8 0M12 20h.1',
  activity:'M2 12h5l3-9 4 18 3-9h5',
  logs:'M5 3h10l4 4v14H5zM14 3v5h5M8 12h7m-7 4h5',
  reboot:'M4 5v6h6M4 11a8 8 0 1 1 1 6',
  home:'M3 10l9-8 9 8v11h-6v-7H9v7H3Z',
  undo:'M9 4 3 10l6 6M3 10h10q8 0 8 9',
  car:'M4 10l2-6h12l2 6m-16 0h16l2 3v5H2v-5ZM5 14h2m10 0h2M5 18v2m14-2v2',
  display:'M2 4h20v14H2zM8 21h8m-4-3v3',
  bolt:'M13 2 4 14h7l-1 8 10-12h-8Z',
  mic:'M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0ZM5 11a7 7 0 0 0 14 0M12 18v4',
  voice:'M2 10v4m5-8v12m5-16v20m5-15v10m5-7v4',
  phone:'M4 3h5l1 5-2 2q2 4 6 6l2-2 5 1v5Q6 23 3 5Z',
  search:'M18 10a7.5 7.5 0 1 1-15 0 7.5 7.5 0 1 1 15 0ZM16 16l5 5'
};
function icon(key) {
  return '<svg viewBox="0 0 24 24" aria-hidden="true" class="pref-icon"><path d="'+ICONS[key]+'"/></svg>';
}
function title(key,label) {
  return '<div class="set-title"><i>'+icon(key)+'</i>'+label+'</div>';
}
function escapeText(s) {
  return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
}

// Derive the settings surfaces from the live launcher palette. No CSS color-mix dependency.
function settingsColors(theme) {
  const p=theme.palette, dark=theme.dark;
  const channels=hex=>[1,3,5].map(i=>parseInt(hex.slice(i,i+2),16));
  const mix=(a,b,t)=>{
    const end=channels(b);
    return '#'+channels(a).map((x,i)=>Math.round(x+(end[i]-x)*t).toString(16).padStart(2,'0')).join('');
  };
  function luma(color) {
    const c=channels(color).map(v=>v/255).map(v=>v<=0.04045?v/12.92:Math.pow((v+0.055)/1.055,2.4));
    return .2126*c[0]+.7152*c[1]+.0722*c[2];
  }
  const ratio=(a,b)=>(Math.max(luma(a),luma(b))+.05)/(Math.min(luma(a),luma(b))+.05);
  const edge=dark?'#ffffff':'#000000';
  function readable(color,bg) {
    for(let i=0;i<=20;i++){
      const test=mix(color,edge,i/20);
      if(ratio(test,bg)>=4.5) return test;
    }
    return edge;
  }
  const base=p.cardBg;
  const card=mix(base,'#ffffff',dark ? 0.045:.9);
  const field=mix(card,base,dark ? 0.87:.45);
  const tint=mix(card,p.accent,dark ? 0.16:.11);
  const ink=readable(p.accent,tint);
  const lowContrast=dark?card:field;
  const on=ratio(p.accent,'#ffffff')>=4.5?'#ffffff':'#080b10';
  const fill=mix(p.accent,on==='#ffffff'?'#000000':'#ffffff',.07);
  const colors={base,card,field,tint,ink,on,fill,accent:p.accent,
    'fill-end':mix(fill,on==='#ffffff'?'#000000':'#ffffff',.13),
    text:p.text,muted:readable(p.sub,lowContrast),edge:mix(card,p.text,dark ? 0.14:.11),
    track:mix(card,p.text,dark ? 0.26:.19),soft:mix(card,p.accent,dark ? 0.08:.055),
    wash:mix(base,p.accent,dark ? 0.14:.1),top:mix(base,card,.65),
    positive:readable(p.green,lowContrast),danger:readable(p.hot,lowContrast),
    caution:readable('#c78426',field),shade:dark?'#00000026':'#16254408'};
  return colors;
}
function syncAppearance(el,theme) {
  const shell=el.querySelector('.prefs');
  if(!shell || !theme.palette) return;
  const colors=settingsColors(theme);
  for(const k in colors) shell.style.setProperty('--s-'+k,colors[k]);
  shell.classList.toggle('night',!!theme.dark);
  shell.querySelector('.theme-name').textContent=theme.name;
  const mode=shell.querySelector('#pref-night');
  mode.innerHTML=icon(theme.nightMode?'sun':'moon');
  mode.setAttribute('aria-label',theme.nightMode?'切换日间配色':'切换夜间配色');
  const view=ctx.api.kv.get('ui.view_mode',theme.nightMode?'black':'white');
  const display=['white','black'].includes(view) ? (theme.nightMode?'black':'white') : view;
  shell.querySelectorAll('[data-vmode]').forEach(n=>n.classList.toggle('active',n.dataset.vmode===display));
  shell.querySelectorAll('[data-theme-slot]').forEach(n=>n.classList.toggle('chosen',Number(n.dataset.themeSlot)===theme.id));
  shell.querySelectorAll('[data-mode]').forEach(n=>n.classList.toggle('active',(n.dataset.mode==='dark')===theme.nightMode));
}


const drafts=new Map();
const positions=new Map();
function remember(el) {
  const pane=el.querySelector('.prefs .pane');
  if(!pane) return;
  positions.set(pane.dataset.page,pane.scrollTop);
  if(!['basic','ai'].includes(pane.dataset.page)) return;
  pane.querySelectorAll('input[id],select[id],textarea[id]').forEach(f=>{
    if(!f.id.startsWith("f-api-") && f.id!=='f-vbar') drafts.set(f.id,f.type==='checkbox'?f.checked:f.value);
  });
}

let open = false;
let activeTab = 'basic';
let learningKeyTarget = '';
let reportSubTab = 'energy'; // energy | supply | chart | health
let reportGranularity = 'day'; // day | month
let reportMetric = 'km'; // km | ev | fuel | ev100 | fuel100 | charge | refuel
const DEFAULT_LLM_BASE_FALLBACK = 'https://api.deepseek.com';
const DEFAULT_SPEECH_BASE_FALLBACK = 'https://openspeech.bytedance.com';
const DEFAULT_CHAT_MODEL_FALLBACK = 'deepseek-v4.1-flash';
let apiModalOpen = false;
let syncedChatModel = '';
let apiModalBusy = false;
let apiModalError = '';
let apiDraft = null;
let llmDetectLoading = false;
let llmDetectError = '';
let llmDetectedModels = [];

function clearApiDraft() {
  if (apiDraft) { apiDraft.llmKey = ''; apiDraft.speechKey = ''; }
  apiDraft = null;
}
function readDetectedModels(api) {
  try {
    const arr = JSON.parse(api.kv.get('llm.detected_models', '[]') || '[]');
    if (Array.isArray(arr)) return arr.filter(x => typeof x === 'string' && x);
  } catch (_) {}
  return [];
}
function closeApiModal() {
  apiModalOpen = false;
  apiModalBusy = false;
  apiModalError = '';
  llmDetectLoading = false;
  llmDetectError = '';
  clearApiDraft();
}
function openApiModal(api) {
  const cfg = api.config.get();
  apiDraft = {
    llmBase: cfg.base_url || cfg.default_base_url || DEFAULT_LLM_BASE_FALLBACK,
    llmKey: '',
    llmModel: cfg.chat_model || cfg.default_chat_model || DEFAULT_CHAT_MODEL_FALLBACK,
    llmReset: false,
    llmKeySet: !!cfg.api_key_set,
    showLlm: false,
    speechBase: cfg.volc_speech_base || cfg.default_volc_speech_base || DEFAULT_SPEECH_BASE_FALLBACK,
    speechKey: '',
    speechReset: false,
    speechKeySet: !!cfg.volc_speech_key_set,
    showSpeech: false
  };
  apiModalOpen = true;
  apiModalBusy = false;
  apiModalError = '';
  llmDetectLoading = false;
  llmDetectError = '';
  llmDetectedModels = readDetectedModels(api);
  render(ctx.el, api);
}
function captureApiModal(el) {
  if (!apiModalOpen || !apiDraft || !el) return;
  const g = id => el.querySelector('#' + id);
  const llmBase = g('f-api-llm-base'), llmKey = g('f-api-llm-key'), llmModel = g('f-api-llm-model');
  const speechBase = g('f-api-speech-base'), speechKey = g('f-api-speech-key');
  if (llmBase) apiDraft.llmBase = llmBase.value;
  if (llmKey) apiDraft.llmKey = llmKey.value;
  if (llmModel) apiDraft.llmModel = llmModel.value;
  if (speechBase) apiDraft.speechBase = speechBase.value;
  if (speechKey) apiDraft.speechKey = speechKey.value;
}

function kvBool(api, key, defVal) {
  const v = api.kv.get(key, defVal ? 'true' : 'false');
  return v === 'true' || v === '1';
}

function kvJson(api, key, fallback) {
  try {
    const v = api.kv.get(key, '');
    return v ? JSON.parse(v) : fallback;
  } catch (_) {
    return fallback;
  }
}

function apiSettingsModalHtml(cfg) {
  if (!apiDraft) return '';
  const d = apiDraft;
  const defaultModel = cfg.default_chat_model || DEFAULT_CHAT_MODEL_FALLBACK;
  const modelOptions = Array.from(new Set([d.llmModel, ...MODELS].filter(Boolean)))
    .map(m => `<option value="${escapeText(m)}"></option>`).join('');
  const detected = llmDetectedModels || [];
  const pickedValue = detected.indexOf(d.llmModel) >= 0 ? d.llmModel : '';
  const pickedOptions = ['<option value="">选择线上检测到的模型（共 ' + detected.length + ' 个）</option>']
    .concat(detected.map(m => `<option value="${escapeText(m)}" ${m === pickedValue ? 'selected' : ''}>${escapeText(m)}</option>`)).join('');
  const quickModels = detected.slice(0, 6);
  const secretInput = (id, eyeId, type, value, placeholder, show) =>
    `<div class="api-secret">
      <input id="${id}" class="set-input en-input" type="${show ? 'text' : 'password'}" inputmode="url" lang="en" spellcheck="false" autocorrect="off" autocapitalize="off" autocomplete="new-password" style="ime-mode:disabled" value="${escapeText(value)}" placeholder="${escapeText(placeholder)}" />
      <button type="button" class="act-btn" id="${eyeId}" aria-label="${show ? '隐藏密钥' : '显示密钥'}">${show ? '隐藏' : '显示'}</button>
    </div>`;
  return `<div class="api-modal-mask" id="api-modal" role="dialog" aria-modal="true" aria-label="API 设置">
    <div class="api-modal">
      <div class="api-modal-head">${title('shield','API 设置')}<button type="button" class="act-btn" id="api-modal-close" aria-label="关闭">关闭</button></div>
      <div class="api-modal-body">
        <div class="set-card api-card">
          <div class="api-card-head"><b>① 语言大模型 API</b><button type="button" class="act-btn" id="api-llm-default">${icon('undo')}恢复默认</button></div>
          <div class="sub-tip" style="margin:0 0 4px">使用兼容 OpenAI 的接口，自动补全 /chat/completions。</div>
          <div class="set-label">API 地址</div>
          <input id="f-api-llm-base" class="set-input en-input" type="url" inputmode="url" lang="en" spellcheck="false" autocorrect="off" autocapitalize="off" autocomplete="off" style="ime-mode:disabled" value="${escapeText(d.llmBase)}" placeholder="${escapeText(cfg.default_base_url || DEFAULT_LLM_BASE_FALLBACK)}" />
          <div class="set-label">API 密钥</div>
          ${secretInput('f-api-llm-key','api-llm-eye','password',d.llmKey,d.llmKeySet?'已设置，留空保持不变':'未设置，请输入密钥',d.showLlm)}
          <div class="set-label">默认模型 ID</div>
          <div style="display:flex;gap:8px;align-items:center">
            <input id="f-api-llm-model" class="set-input en-input" list="api-model-options" inputmode="url" lang="en" spellcheck="false" autocorrect="off" autocapitalize="off" autocomplete="off" style="ime-mode:disabled;flex:1;min-width:0" value="${escapeText(d.llmModel)}" placeholder="${escapeText(defaultModel)}" />
            <button type="button" class="act-btn" id="api-llm-detect" ${llmDetectLoading ? 'disabled' : ''}>${llmDetectLoading ? '检测中…' : '检测线上模型'}</button>
          </div>
          <datalist id="api-model-options">${modelOptions}</datalist>
          ${detected.length ? `<div style="margin-top:8px">
            <div class="set-label">线上检测到的模型</div>
            <select id="f-api-llm-picked" class="set-select">${pickedOptions}</select>
            <div style="display:flex;gap:6px;flex-wrap:wrap;margin-top:6px">
              ${quickModels.map(m => `<span class="chip" data-api-model-pick="${escapeText(m)}">${escapeText(m)}</span>`).join('')}
            </div>
          </div>` : ''}
          <div class="sub-tip" id="api-llm-note"></div>
        </div>
        <div class="set-card api-card">
          <div class="api-card-head"><b>② 火山引擎语音 API（TTS + ASR 共用）</b><button type="button" class="act-btn" id="api-speech-default">${icon('undo')}恢复默认</button></div>
          <div class="sub-tip" style="margin:0 0 4px">语音合成与语音识别共用以下地址和密钥。</div>
          <div class="set-label">API 地址</div>
          <input id="f-api-speech-base" class="set-input en-input" type="url" inputmode="url" lang="en" spellcheck="false" autocorrect="off" autocapitalize="off" autocomplete="off" style="ime-mode:disabled" value="${escapeText(d.speechBase)}" placeholder="${escapeText(cfg.default_volc_speech_base || DEFAULT_SPEECH_BASE_FALLBACK)}" />
          <div class="set-label">API 密钥</div>
          ${secretInput('f-api-speech-key','api-speech-eye','password',d.speechKey,d.speechKeySet?'已设置，留空保持不变':'未设置，请输入密钥',d.showSpeech)}
          <div class="sub-tip" id="api-speech-note"></div>
        </div>
        ${apiModalError ? `<div class="api-error" id="api-modal-error">${escapeText(apiModalError)}</div>` : ''}
      </div>
      <div class="api-modal-foot">
        <button type="button" class="act-btn" id="api-cancel">取消</button>
        <button type="button" class="btn-primary" id="api-save" ${apiModalBusy ? 'disabled' : ''}>${icon('check')}${apiModalBusy ? '正在保存…' : '保存配置'}</button>
      </div>
    </div>
  </div>`;
}

function bindApiModal(el, api) {
  if (!apiModalOpen || !apiDraft || !el) return;
  const cfg = api.config.get();
  const defaultLlmBase = cfg.default_base_url || DEFAULT_LLM_BASE_FALLBACK;
  const defaultSpeechBase = cfg.default_volc_speech_base || DEFAULT_SPEECH_BASE_FALLBACK;
  const q = id => el.querySelector('#' + id);
  const llmBase = q('f-api-llm-base'), llmKey = q('f-api-llm-key'), llmModel = q('f-api-llm-model');
  const speechBase = q('f-api-speech-base'), speechKey = q('f-api-speech-key');
  const llmNote = q('api-llm-note'), speechNote = q('api-speech-note');
  const syncNotes = () => {
    if (llmNote) {
      const baseVal = String(apiDraft.llmBase || '');
      const modelVal = String(apiDraft.llmModel || '').trim();
      const lines = [];
      lines.push(apiDraft.llmReset
        ? '保存后恢复默认地址，并清除自定义密钥改用内置配置。'
        : '更换服务商时，请填写对应的大模型密钥。');
      if (/api\.deepseek\.com/i.test(baseVal)) {
        lines.push('DeepSeek 官方 v4.1 Flash 正式名称为 <b>deepseek-flash</b>。');
        if (modelVal.toLowerCase() === 'deepseek-v4.1-flash') {
          lines.push('<span style="color:var(--s-danger);font-weight:600">当前填写 deepseek-v4.1-flash 不是官方正式名称</span> <button type="button" class="act-btn" id="api-llm-fix-model" style="height:24px;padding:0 8px;font-size:11px">一键切换为 deepseek-flash</button>');
        }
      }
      if (llmDetectedModels.length && modelVal && llmDetectedModels.indexOf(modelVal) < 0) {
        lines.push('<span style="color:var(--s-danger);font-weight:600">⚠ 当前模型 ' + escapeText(modelVal) + ' 不在线上返回列表中，请从上方下拉或快捷芯片选择。</span>');
      }
      if (llmDetectError) {
        lines.push('<span style="color:var(--s-danger);font-weight:600">检测失败：' + escapeText(llmDetectError) + '</span>');
      }
      llmNote.innerHTML = lines.join('<br>');
      const fixBtn = q('api-llm-fix-model');
      if (fixBtn) fixBtn.onclick = () => {
        apiDraft.llmModel = 'deepseek-flash';
        if (llmModel) llmModel.value = 'deepseek-flash';
        syncNotes();
      };
    }
    if (speechNote) speechNote.textContent = apiDraft.speechReset
      ? '保存后恢复默认地址，并清除自定义密钥改用内置配置。'
      : '更换服务商时，请填写对应的语音密钥。';
  };
  if (llmBase) llmBase.oninput = e => {
    apiDraft.llmBase = e.target.value;
    if (apiDraft.llmReset && apiDraft.llmBase.trim() !== defaultLlmBase) apiDraft.llmReset = false;
    syncNotes();
  };
  if (llmKey) llmKey.oninput = e => {
    apiDraft.llmKey = e.target.value;
    if (apiDraft.llmReset && apiDraft.llmKey.trim()) { apiDraft.llmReset = false; syncNotes(); }
  };
  if (llmModel) llmModel.oninput = e => {
    apiDraft.llmModel = e.target.value;
    const picked = q('f-api-llm-picked');
    if (picked) picked.value = llmDetectedModels.indexOf(e.target.value) >= 0 ? e.target.value : '';
    syncNotes();
  };
  if (speechBase) speechBase.oninput = e => {
    apiDraft.speechBase = e.target.value;
    if (apiDraft.speechReset && apiDraft.speechBase.trim() !== defaultSpeechBase) { apiDraft.speechReset = false; syncNotes(); }
  };
  if (speechKey) speechKey.oninput = e => {
    apiDraft.speechKey = e.target.value;
    if (apiDraft.speechReset && apiDraft.speechKey.trim()) { apiDraft.speechReset = false; syncNotes(); }
  };
  const bindEye = (btnId, input, flag) => {
    const btn = q(btnId);
    if (!btn || !input) return;
    btn.onclick = () => {
      apiDraft[flag] = !apiDraft[flag];
      input.type = apiDraft[flag] ? 'text' : 'password';
      btn.textContent = apiDraft[flag] ? '隐藏' : '显示';
      btn.setAttribute('aria-label', apiDraft[flag] ? '隐藏密钥' : '显示密钥');
    };
  };
  bindEye('api-llm-eye', llmKey, 'showLlm');
  bindEye('api-speech-eye', speechKey, 'showSpeech');
  const detectBtn = q('api-llm-detect');
  if (detectBtn) detectBtn.onclick = async () => {
    if (llmDetectLoading) return;
    if (llmBase) apiDraft.llmBase = llmBase.value;
    if (llmKey) apiDraft.llmKey = llmKey.value;
    if (llmModel) apiDraft.llmModel = llmModel.value;
    if (typeof api.config.fetchLlmModels !== 'function') {
      llmDetectError = '当前宿主不支持线上模型检测';
      syncNotes();
      return;
    }
    llmDetectLoading = true;
    llmDetectError = '';
    if (detectBtn) { detectBtn.disabled = true; detectBtn.textContent = '检测中…'; }
    let res = null;
    try {
      res = await api.config.fetchLlmModels({
        base: String(apiDraft.llmBase || '').trim(),
        key: String(apiDraft.llmKey || '').trim(),
        reset: !!apiDraft.llmReset
      });
    } catch (err) {
      res = { ok: false, error: (err && err.message) || '检测失败' };
    }
    llmDetectLoading = false;
    if (res && res.ok) {
      const raw = res.models || (res.data && res.data.models) || [];
      const models = Array.isArray(raw)
        ? raw.map(x => (typeof x === 'string' ? x : (x && (x.id || x.name)))).filter(Boolean)
        : [];
      if (!models.length) {
        llmDetectError = '线上未返回可用模型';
      } else {
        llmDetectedModels = models;
        llmDetectError = '';
        try { api.kv.set('llm.detected_models', JSON.stringify(models)); } catch (_) {}
      }
    } else {
      llmDetectError = (res && (res.error || (res.data && res.data.error))) || '检测线上模型失败';
    }
    render(el, api);
  };
  const pickedSel = q('f-api-llm-picked');
  if (pickedSel) pickedSel.onchange = e => {
    const v = String(e.target.value || '').trim();
    if (!v) return;
    apiDraft.llmModel = v;
    if (llmModel) llmModel.value = v;
    syncNotes();
  };
  el.querySelectorAll('[data-api-model-pick]').forEach(node => {
    node.onclick = () => {
      const v = String(node.getAttribute('data-api-model-pick') || '').trim();
      if (!v) return;
      apiDraft.llmModel = v;
      if (llmModel) llmModel.value = v;
      if (pickedSel) pickedSel.value = v;
      syncNotes();
    };
  });
  const restore = kind => {
    if (kind === 'llm') {
      apiDraft.llmBase = defaultLlmBase; apiDraft.llmKey = ''; apiDraft.llmReset = true; apiDraft.showLlm = false;
      if (llmBase) llmBase.value = defaultLlmBase;
    apiDraft.llmModel=cfg.default_chat_model || DEFAULT_CHAT_MODEL_FALLBACK;
    if (llmModel) llmModel.value=apiDraft.llmModel;
      if (llmKey) { llmKey.value = ''; llmKey.type = 'password'; }
      const eye = q('api-llm-eye'); if (eye) eye.textContent = '显示';
    } else {
      apiDraft.speechBase = defaultSpeechBase; apiDraft.speechKey = ''; apiDraft.speechReset = true; apiDraft.showSpeech = false;
      if (speechBase) speechBase.value = defaultSpeechBase;
      if (speechKey) { speechKey.value = ''; speechKey.type = 'password'; }
      const eye = q('api-speech-eye'); if (eye) eye.textContent = '显示';
    }
    syncNotes();
  };
  const llmDefaultBtn = q('api-llm-default');
  if (llmDefaultBtn) llmDefaultBtn.onclick = () => restore('llm');
  const speechDefaultBtn = q('api-speech-default');
  if (speechDefaultBtn) speechDefaultBtn.onclick = () => restore('speech');
  const cancel = q('api-cancel'), closeBtn = q('api-modal-close');
  const close = () => { if (apiModalBusy) return; closeApiModal(); render(el, api); };
  if (cancel) cancel.onclick = close;
  if (closeBtn) closeBtn.onclick = close;
  const saveBtn = q('api-save');
  if (saveBtn) saveBtn.onclick = async () => {
    if (apiModalBusy) return;
    apiDraft.llmBase = llmBase ? llmBase.value : apiDraft.llmBase;
    apiDraft.llmKey = llmKey ? llmKey.value : apiDraft.llmKey;
    apiDraft.llmModel = llmModel ? llmModel.value : apiDraft.llmModel;
    apiDraft.speechBase = speechBase ? speechBase.value : apiDraft.speechBase;
    apiDraft.speechKey = speechKey ? speechKey.value : apiDraft.speechKey;
    const payload = {
      llm: { base: apiDraft.llmBase.trim(), key: apiDraft.llmKey.trim(), model: apiDraft.llmModel.trim(), reset: !!apiDraft.llmReset },
      speech: { base: apiDraft.speechBase.trim(), key: apiDraft.speechKey.trim(), reset: !!apiDraft.speechReset }
    };
    if (!payload.llm.base || !payload.speech.base) {
      apiModalError = '请填写语言大模型与语音 API 地址';
      render(el, api);
      return;
    }
    if (typeof api.config.saveAiApi !== 'function') {
      apiModalError = '当前宿主不支持 API 设置';
      render(el, api);
      return;
    }
    apiModalBusy = true;
    apiModalError = '';
    saveBtn.disabled = true;
    saveBtn.textContent = '正在保存…';
    let res = null;
    try {
      res = await api.config.saveAiApi(payload);
    } catch (err) {
      res = { ok: false, error: (err && err.message) || '保存失败' };
    }
    apiModalBusy = false;
    if (res && res.ok) {
      const selected = (res.data && res.data.chat_model) || payload.llm.model;
      if (selected) syncedChatModel = selected;
      closeApiModal();
      api.toast('API 设置已保存');
      render(el, api);
    } else {
      apiModalError = (res && (res.error || (res.data && res.data.error))) || '保存失败，请检查地址与密钥';
      render(el, api);
    }
  };
  syncNotes();
}

let simWiper=false;
function setOpen(api, flag, tab) {
  if(learningKeyTarget && (!flag || tab!=='keys')){learningKeyTarget='';api.emit('keys.learn_cancel',{});}
  if (tab === 'studio') { api.studio.open(); return; }
  if (tab && TABS.some(([k])=>k===tab)) activeTab = tab;
  if (!flag || activeTab !== 'ai') closeApiModal();
  if (open !== flag) { open = flag; api.setModalOpen(flag); }
  render(ctx.el, api);
}

function render(el, api) {
  if (!open) { closeApiModal(); el.innerHTML = ''; drafts.clear(); positions.clear(); return; }
  if (activeTab === 'ai' && apiModalOpen) captureApiModal(el);
  remember(el);
  if (syncedChatModel) { drafts.delete('f-chat-model'); syncedChatModel = ''; }
  const cfg = api.config.get();
  const tel = api.byd.telemetry();
  const shizukuTitle = shizukuCardTitle(tel);
  const signal=(v,on='开启',off='关闭')=>typeof v==='boolean'?(v?on:off):'未读取';
  const fmt=v=>typeof v==='number'&&Number.isFinite(v)?v.toFixed(1):'—';
  const sys = api.system && api.system.status ? api.system.status() : {};
  const vbarEnabled = api.system && api.system.isVirtualNavBarEnabled ? api.system.isVirtualNavBarEnabled() : true;
  const curTheme = api.theme && api.theme.current ? api.theme.current() : { id: 5, name: '北欧森林' };
  const allThemes = api.theme && api.theme.list ? api.theme.list() : [];

  const tabHtml = TABS.filter(([id])=>id!=='studio').map(([id,label])=>
    `<button data-tab="${id}" class="${activeTab===id?'selected':''}">${icon(id)}${label}${activeTab===id?icon('next'):''}</button>`).join('');
  const tabName=TABS.find(([id])=>id===activeTab)[1];

  let bodyHtml = '';

  // ======================== 1. 基础设置 (1:1 set_base_info.xml) ========================
  if (activeTab === 'basic') {
    const compact=kvBool(api,'ui.compact_controls',false);
    const autoPip = kvBool(api, 'nav.auto_pip', true);
    const energyType = api.kv.get('car.energy_type', 'hev');
    const evCap = api.kv.get('car.ev_capacity', '18.3');
    const fuelCap = api.kv.get('car.fuel_capacity', '48');
    const seatLevels = api.kv.get('car.seat_levels', '2');
    const supportHeat = kvBool(api, 'car.support_heat', true);
    const showTyre = kvBool(api, 'car.show_tyre', true);
    const weatherCity = api.kv.get('weather.city', '西安');
    const lightDelay = kvBool(api, 'ui.light_delay', true);
    const animOn = kvBool(api, 'ui.anim_on', true);
    const forceLand = kvBool(api, 'ui.force_land', true);
    const maintNextTotal = api.kv.get('car.maint_next_total_km', '');
    const maintNextHev = api.kv.get('car.maint_next_hev_km', '');
    const maintNextDate = api.kv.get('car.maint_next_date', '');
    const maintKmVal = typeof tel.maintRemainKm === 'number' ? tel.maintRemainKm : null;
    const maintHevVal = typeof tel.maintRemainHevKm === 'number' ? tel.maintRemainHevKm : null;
    const maintDaysVal = typeof tel.maintRemainDays === 'number' ? tel.maintRemainDays : null;
    const maintBydText = (maintKmVal !== null || maintHevVal !== null || maintDaysVal !== null)
      ? ('原车仪表当前读到：总里程剩 ' + (maintKmVal !== null ? maintKmVal + ' km' : '—') + ' · HEV 剩 ' + (maintHevVal !== null ? maintHevVal + ' km' : '—') + ' · 剩 ' + (maintDaysVal !== null ? maintDaysVal + ' 天' : '—'))
      : '原车仪表暂未读到保养剩余里程/天数，可手动填写本地保养计划';

    const tool=(id,key,label,on)=>`<button id="b-${id}">${icon(key)}<span>${label}<small class="${on?'on':''}">${on?'已开启':'未开启'}</small></span>${icon('next')}</button>`;
    const adbNote=sys.adbTcpPort ? sys.localIp+':'+sys.adbTcpPort : '';
    bodyHtml = `
      <div class="set-card">
        <div class="entry-head">
          ${title('shield','车机权限与工具')}
          <small>${sys.bydSdkAvailable?'BYD SDK · '+sys.bydFeatureCount+' 项':'模拟器环境'}${sys.adbEnabled&&adbNote?' · ADB '+escapeText(adbNote):''}</small>
          <button class="btn-primary" id="b-auth">${icon('bolt')}一键授权</button>
        </div>
        <div class="set-row" style="border-top:1px solid var(--s-edge)">
          <span><span id="sz-title">${escapeText(shizukuTitle)}</span>　<small id="sz-status"></small></span>
          <button class="act-btn" id="sz-access">连接读取</button>
        </div>
        <div class="sub-tip" id="vehicle-readings"  style="margin-bottom:10px;line-height:1.65">${escapeText(vehicleReadings(tel))}</div>
        <div class="tools-grid" style="${compact?'grid-template-columns:repeat(3,minmax(0,1fr))':''}">
          ${tool('acc','accessibility','无障碍服务',sys.accessibilityEnabled)}
          ${tool('ov','overlay','悬浮窗权限',sys.overlayEnabled)}
          ${tool('adb','wifi',sys.adbEnabled?'重启无线 ADB':'无线 ADB',sys.adbEnabled)}
        </div>
        <div class="tool-links">
          <button id="b-srv">${icon('activity')}运行中的服务</button><b></b>
          <button id="b-log">${icon('logs')}${sys.logCollecting?'停止收集':'开始收集'}</button><b></b>
          <button id="b-reboot">${icon('reboot')}重启桌面</button>
        </div>
      </div>
      ${renderPrivilegeCard(api, sys)}
      <div class="set-card">
        <div class="entry-head">
          ${title('display','桌面与导航')}
          <span class="home-state ${sys.isDefaultLauncher?'on':''}">${sys.isDefaultLauncher?'已设为默认桌面':'未设为默认桌面'}</span>
        </div>
        <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-bottom:7px">
          <button id="b-set-home" class="act-btn">${icon('home')}设为默认桌面</button>
          <button id="b-reset-home" class="act-btn">${icon('undo')}撤销默认桌面</button>
          <button id="b-byd-home" class="act-btn">${icon('car')}返回原车桌面</button>
        </div>
        <div class="paired">
          <div class="set-row"><span>开机启动迪核桌面</span><input id="launch-boot" class="chk" type="checkbox" ${kvBool(api,'launcher.boot',false)?'checked':''}></div>
          <div class="sub-tip">建议同时设为默认桌面。百度地图需要连接画中画。</div>
          <div class="set-row"><span>显示底部导航与空调栏</span><input id="f-vbar" type="checkbox" ${vbarEnabled?'checked':''} class="chk"></div>
          <div class="set-row"><span>启动时自动打开画中画</span><input id="f-autopip" type="checkbox" ${autoPip?'checked':''} class="chk"></div>
        </div>
        <div class="set-row" style="border-top:1px solid var(--s-edge)">
          <span>画中画默认导航</span>
          <div style="display:flex;gap:8px">
            <span data-map="baidu" class="chip ${cfg.nav_map!=='amap'?'active':''}">百度地图</span>
            <span data-map="amap" class="chip ${cfg.nav_map==='amap'?'active':''}">高德地图</span>
          </div>
        </div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-top:6px">
          <div>
            <div class="set-label">家的地址</div>
            <input id="f-home" class="set-input" value="${escapeText(cfg.home_address) || ''}" placeholder="例如：西安市高新区某某小区" />
          </div>
          <div>
            <div class="set-label">公司地址</div>
            <input id="f-company" class="set-input" value="${escapeText(cfg.company_address) || ''}" placeholder="例如：西安市软件新城" />
          </div>
        </div>
      </div>

      <!-- 分组 3：车辆基础信息（1:1 对应原版） -->
      <div class="set-card">
        ${title('car','车辆信息')}
        <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin-bottom:10px">
          <span data-etype="ev" class="chip ${energyType === 'ev' ? 'active' : ''}" style="text-align:center">纯电 (EV)</span>
          <span data-etype="fuel" class="chip ${energyType === 'fuel' ? 'active' : ''}" style="text-align:center">纯油</span>
          <span data-etype="hev" class="chip ${energyType === 'hev' ? 'active' : ''}" style="text-align:center">混动 (DM-i/HEV)</span>
        </div>
        <div style="display:grid;grid-template-columns:repeat(4,1fr);gap:10px">
          <div>
            <div class="set-label">电池容量 (kWh)</div>
            <input id="f-evcap" class="set-input" type="number" step="0.1" value="${escapeText(evCap)}" />
          </div>
          <div>
            <div class="set-label">油箱容量 (L)</div>
            <input id="f-fuelcap" class="set-input" type="number" step="1" value="${escapeText(fuelCap)}" />
          </div>
          <div>
            <div class="set-label">座椅档位 (2/3 档)</div>
            <input id="f-seatlv" class="set-input" type="number" min="1" max="3" value="${escapeText(seatLevels)}" />
          </div>
          <div>
            <div class="set-label">天气城市 · wttr.in / Open-Meteo</div>
            <input id="f-city" class="set-input" value="${escapeText(weatherCity)}" placeholder="西安" />
          </div>
        </div>
        <div class="paired" style="margin-top:10px">
          <div class="set-row"><span>支持座椅通风加热</span><input id="f-supheat" type="checkbox" ${supportHeat ? 'checked' : ''} class="chk" /></div>
          <div class="set-row"><span>显示胎压数据</span><input id="f-tyre" type="checkbox" ${showTyre ? 'checked' : ''} class="chk" /></div>
        </div>
        <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-top:10px">
          <div>
            <div class="set-label">下次保养总里程 (km)</div>
            <input id="f-maint-total" class="set-input" type="number" min="0" step="100" value="${escapeText(maintNextTotal)}" placeholder="例如 35000" />
          </div>
          <div>
            <div class="set-label">下次 HEV 保养 (km)</div>
            <input id="f-maint-hev" class="set-input" type="number" min="0" step="100" value="${escapeText(maintNextHev)}" placeholder="例如 20000" />
          </div>
          <div>
            <div class="set-label">下次保养日期</div>
            <input id="f-maint-date" class="set-input" type="date" value="${escapeText(maintNextDate)}" />
          </div>
        </div>
        <div class="sub-tip" id="maint-byd-note" style="margin-top:6px">${escapeText(maintBydText)}</div>
      </div>

      <!-- 分组 4：外观昼夜与系统交互 -->
      <div class="set-card">
        ${title('sun','外观与交互')}
        <div style="display:grid;grid-template-columns:repeat(4,1fr);gap:8px;margin-bottom:8px">
          <span data-vmode="follow" class="chip" style="text-align:center">跟随系统</span>
          <span data-vmode="white" class="chip" style="text-align:center">浅色模式</span>
          <span data-vmode="black" class="chip" style="text-align:center">深色模式</span>
          <span data-vmode="light_link" class="chip" style="text-align:center">大灯联动</span>
        </div>
        <div class="paired">
          <div class="set-row"><span>大灯联动切换延迟 (1 秒防抖)</span><input id="f-ldelay" type="checkbox" ${lightDelay ? 'checked' : ''} class="chk" /></div>
          <div class="set-row"><span>界面过渡动画</span><input id="f-anim" type="checkbox" ${animOn ? 'checked' : ''} class="chk" /></div>
          <div class="set-row"><span>强制横屏显示</span><input id="f-land" type="checkbox" ${forceLand ? 'checked' : ''} class="chk" /></div>
        </div>
        
      </div>`;

  // ======================== 2. AI 设置 ========================
  } else if (activeTab === 'ai') {
    const cfgVoices=currentVoices(api);
    const curSpk=cfg.volc_tts_speaker || SPEAKERS[0][0];
    const voiceList=cfgVoices.slice();
    if(!voiceList.some(v=>v.id===curSpk)) voiceList.unshift({id:curSpk,name:curSpk});
    const voiceOptions=voiceList.map(v=>`<option value="${escapeText(v.id)}" ${v.id===curSpk?'selected':''}>${escapeText(v.name)}${v.name!==v.id?' · '+escapeText(v.id):''}</option>`).join('');
    const voiceNote=voicesLoading?'正在从语音 API 识别音色…':(voicesError?voicesError:('已识别 '+voiceList.length+' 个音色'+(voicesRefreshedAt?' · 目录版本 '+voicesRefreshedAt:'')));
    const detectedModels=readDetectedModels(api);
    const modelChoices=MODELS.concat(detectedModels);
    const chatModelList=Array.from(new Set([cfg.chat_model].concat(modelChoices).filter(Boolean)));
    const phoneModelList=Array.from(new Set([cfg.phone_model].concat(modelChoices).filter(Boolean)));
    bodyHtml = `
      <div class="ai-grid">
      <div>
      <div class="set-card">
        <button class="btn-primary" id="b-open-api">${icon('shield')}API 设置</button>
      </div>
      <div class="set-card">
        ${title('mic','对话与唤醒')}
        <div class="set-row">
          <span>常规车控对话模型</span>
          <select id="f-chat-model" class="set-select">${chatModelList.map(m => `<option value="${escapeText(m)}" ${cfg.chat_model === m ? 'selected' : ''}>${escapeText(m)}</option>`).join('')}</select>
        </div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:10px">
          <div>
            <div class="set-label">唤醒词（支持免提待机唤醒）</div>
            <input id="f-wake" class="set-input" value="${escapeText(cfg.wake_word) || '你好小迪'}" />
          </div>
          <div>
            <div class="set-label">收音阈值（200–6000）</div>
            <input id="f-vad" class="set-input" type="number" value="${cfg.vad_threshold || 950}" />
          </div>
        </div>
        <div class="set-row" style="margin-top:6px">
          <span>免提语音唤醒监听（待机态）</span>
          <label class="sw"><input id="f-wake-on" type="checkbox" ${cfg.wake_enabled !== false ? 'checked' : ''}><span></span></label>
        </div>
        <div class="set-row">
          <span>播报中说话打断（硬件回声消除）</span>
          <label class="sw"><input id="f-barge-on" type="checkbox" ${cfg.barge_in_enabled !== false ? 'checked' : ''}><span></span></label>
        </div>
        <div class="set-row">
          <span>原车语音免手直发（关闭则弹窗确认）</span>
          <label class="sw"><input id="f-oem-auto" type="checkbox" ${cfg.oem_voice_auto === true ? 'checked' : ''}><span></span></label>
        </div>
      </div>

      <div class="set-card">
        ${title('phone','语音电话与角色')}
        <div class="set-row">
          <span>电话专属模型</span>
          <select id="f-phone-model" class="set-select">${phoneModelList.map(m => `<option value="${escapeText(m)}" ${cfg.phone_model === m ? 'selected' : ''}>${escapeText(m)}</option>`).join('')}</select>
        </div>
        <div style="display:flex;gap:8px;flex-wrap:wrap;margin:8px 0">
          ${PERSONAS.map(([pname], idx) => `<span data-persona="${idx}" class="chip">${pname}</span>`).join('')}
        </div>
        <textarea id="f-persona" class="set-input" rows="3" style="height:auto">${escapeText(cfg.phone_persona) || ''}</textarea>
        
      </div>`;

    bodyHtml+=`</div><div class="set-card voices">${title('voice','语音音色')}
      <div class="sub-tip" id="spk-note" style="margin:2px 0 8px">${escapeText(voiceNote)}</div>
      <div style="display:flex;gap:8px;align-items:center;margin-bottom:8px">
        <select id="f-speaker-sel" class="set-select" style="flex:1;min-width:0">${voiceOptions}</select>
        <button id="b-refresh-voices" class="act-btn" style="flex:none">${icon('undo')}刷新</button>
        <button id="b-try-spk" class="btn-primary" style="flex:none">${icon('voice')}试听</button>
      </div>
      <div class="sub-tip">当前音色：<b id="spk-cur">${escapeText(curSpk)}</b></div>
    </div></div>`;

  } else if (activeTab === 'theme') {
    bodyHtml=`
      <div class="appearance">
        <small>选择主题后，桌面和设置页会同步更新</small>
        <div class="modes">
          <button data-mode="light">${icon('sun')}日间</button>
          <button data-mode="dark">${icon('moon')}夜间</button>
        </div>
      </div>
      <div class="skins">${allThemes.map(t=>`
        <button class="skin" data-theme-slot="${t.id}">
          <img src="${t.preview}" alt="">
          <span><b style="background:${t.day.accent}"></b>${escapeText(t.name)}</span>${icon('check')}
        </button>`).join('')}
      </div>`;

  // ======================== 4. 常用应用 ========================
  } else if (activeTab === 'apps') {
    const groups=[['nav','导航'],['music','音乐'],['weather','天气'],['radio','电台']];
    bodyHtml=`<div class="set-card">${title('apps','常用应用')}
      <div class="sub-tip">选择默认应用，地图始终在画中画中打开。</div>
      ${groups.map(([kind,label])=>{
        const items=api.system.categoryApps(kind), cur=api.system.preferredApp(kind);
        return `<div class="set-row"><b>${label}</b>
          ${items.length?`<select class="set-select" style="width:48%" data-category="${kind}">
          ${items.map(a=>`<option value="${escapeText(a.pkg)}" ${a.pkg===cur?'selected':''}>${escapeText(a.name)}</option>`).join('')}
          </select><button class="act-btn" data-open-cat="${kind}">打开</button>`:'<small>未检测到兼容应用</small>'}
        </div>`;
      }).join('')}</div>`;
  } else if (activeTab === 'keys') {
    const targets=api.listApps('').filter(a=>a.pkg!=='cc.dicore.caros' && a.pkg!=='com.xiaodi.caros');
    const actions=KEY_ACTIONS.concat(targets.map(a=>['app:'+a.pkg,'打开 · '+a.name]),
      targets.map(a=>['pipapp:'+a.pkg,'画中画 · '+a.name]));
    const masterOn = kvBool(api, 'keys.master_enabled', true);
    const volClick = kvBool(api, 'keys.vol_click_play', true);
    const avcLink = kvBool(api, 'keys.avc_link', false);
    const acLink = kvBool(api, 'keys.ac_link', false);
    const ctrlNotice = kvBool(api, 'keys.ctrl_notice', false);
    const speedVol = kvBool(api, 'keys.speed_vol', false);
    const bindings = kvJson(api, 'keys.bindings', {});

    const renderSlotRows = (list) => list.map(([sk, title, hint]) => `
      <div class="set-row" style="padding:7px 0">
        <div>
          <div style="font-size:13px;font-weight:600;color:var(--s-text)">${title}</div>
          ${hint ? `<div style="font-size:11px;color:var(--s-muted)">${hint}</div>` : ''}
        </div>
        <select data-kbind="${sk}" class="set-select" style="width:48%;flex-shrink:0">
          ${actions.map(([ak, al]) => `<option value="${ak}" ${(bindings[sk] || 'none') === ak ? 'selected' : ''}>${escapeText(al)}</option>`).join('')}
        </select>
      </div>`).join('');

    bodyHtml = `
      <div class="keys-wrap" style="display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1.15fr);gap:14px;align-items:start">
        <!-- 左栏：总开关、联动功能与实时按键学习 -->
        <div>
          <div class="set-card">
            ${title('keys','方控与智能联动')}
            <div class="set-row"><b>自定义按键总开关</b><input id="k-master" type="checkbox" ${masterOn ? 'checked' : ''} class="chk" /></div>
            <div class="set-row"><span>按下音量滚轮播放或暂停音乐</span><input id="k-vol" type="checkbox" ${volClick ? 'checked' : ''} class="chk" /></div>
            <div class="set-row">
              <div><div>360 影像模式下方控联动</div><div class="sub-tip">打开 360 后音量滚轮/上下曲切摄像头视角</div></div>
              <input id="k-avc" type="checkbox" ${avcLink ? 'checked' : ''} class="chk" />
            </div>
            <div class="set-row">
              <div><div>空调方控联动</div><div class="sub-tip">在空调界面滚轮调温、上下曲调风量</div></div>
              <input id="k-ac" type="checkbox" ${acLink ? 'checked' : ''} class="chk" />
            </div>
            <div class="set-row"><span>空调 / 能量回收 / 保电切换提示</span><input id="k-notice" type="checkbox" ${ctrlNotice ? 'checked' : ''} class="chk" /></div>
            <div class="set-row">
              <div><div>音量随速动态补偿</div><div class="sub-tip">&gt;70码+1，&gt;80码+2，&gt;100码+3，&gt;110码+4</div></div>
              <input id="k-spdvol" type="checkbox" ${speedVol ? 'checked' : ''} class="chk" />
            </div>
          </div>

          <div class="set-card">
            ${title('mic','按键学习')}
            <div class="set-row" style="gap:8px">
              <div style="flex:1">
                <div style="font-size:13px;font-weight:700">主语音键</div>
                <div class="sub-tip">当前键码：<b>${cfg.voice_keycode || 304}</b>（比亚迪默认 0x130 = 304）</div>
              </div>
              <span id="k-learn-voice" class="btn-primary" >${learningKeyTarget === 'voice' ? '⏳ 请按键...' : '按下学习'}</span>
            </div>
            <div class="set-row" style="gap:8px;margin-top:6px">
              <div style="flex:1">
                <div style="font-size:13px;font-weight:700">语音电话键</div>
                <div class="sub-tip">当前键码：<b>${Number(cfg.phone_keycode || 0) > 0 ? cfg.phone_keycode : '未绑定'}</b></div>
              </div>
              <span id="k-learn-phone" class="btn-primary" >${learningKeyTarget === 'phone' ? '⏳ 请按键...' : '按下学习'}</span>
            </div>
            <div class="set-label">常用比亚迪实体键快速绑定为「语音电话键」</div>
            <select id="k-phone-preset" class="set-select" style="width:100%">
              ${BYD_COMMON_KEYS.map(([kc, kl]) => `<option value="${kc}" ${Number(cfg.phone_keycode || 0) === kc ? 'selected' : ''}>${kl}</option>`).join('')}
            </select>
            ${!sys.accessibilityEnabled ? '<div style="margin-top:10px"><span id="k-go-acc" class="chip active">⚠ 无障碍未开启，点此直达开启</span></div>' : ''}
          </div>
        </div>

        <!-- 右栏：单击 / 长按 / 双击 全量自定义 -->
        <div>
          <div class="set-card">
            ${title('basic','单击动作')}
            ${renderSlotRows(SINGLE_KEY_SLOTS)}
          </div>
          <div class="set-card">
            ${title('basic','长按动作')}
            ${renderSlotRows(LONG_KEY_SLOTS)}
          </div>
          <div class="set-card">
            ${title('basic','双击动作')}
            ${renderSlotRows(DOUBLE_KEY_SLOTS)}
          </div>
        </div>
      </div>`;

  // ======================== 6. 条件联动 (1:1 set_link_custom.xml + 雨刮联动 + 自定义规则) ========================
  } else if (activeTab === 'linkage') {
    const wiperLink = kvBool(api, 'linkage.wiper_mirror', true);
    const pBeltAc = kvBool(api, 'linkage.p_belt_ac', false);
    const bootBeltAc = kvBool(api, 'linkage.boot_belt_ac', false);
    const rDropWin = kvBool(api, 'linkage.r_drop_win', false);
    const rDropHalf = kvBool(api, 'linkage.r_drop_half', true);
    const slopeNotice = kvBool(api, 'linkage.slope_notice', false);
    const doorLowVol = kvBool(api, 'linkage.door_low_vol', false);
    const mediaVol = Number(api.kv.get('linkage.restore_media_vol', '12') || 12);
    const navVol = Number(api.kv.get('linkage.restore_nav_vol', '6') || 6);
    const customRules = kvJson(api, 'linkage.custom_rules', []);
    const logs = kvJson(api, 'linkage.logs', []);

    bodyHtml = `
      <div class="set-card">
        ${title('linkage','车辆联动')}
        <div class="set-row" style="background:var(--s-soft);padding:10px 12px;border-radius:12px;border:1px solid var(--s-edge);margin-bottom:10px">
          <div>
            <div style="font-size:14px;font-weight:700;color:var(--s-ink)">后视镜加热跟随雨刮开关</div>
            <div class="sub-tip" style="color:var(--s-ink)">当前雨刮：<b>${signal(tel.wiperOn)}</b> · 后视镜加热：<b>${signal(tel.mirrorHeat)}</b></div>
          </div>
          <input id="l-wiper" type="checkbox" ${wiperLink ? 'checked' : ''} class="chk" />
        </div>
        <div style="display:flex;gap:8px;margin-bottom:12px">
          <span id="btn-sim-wiper" class="chip active">预览雨刮联动</span>
          <span id="btn-goto-studio-link" class="chip">在工作室定制联动 ↗</span>
        </div>

        <div class="set-row"><span>P 档时主驾解开安全带自动关闭空调</span><input id="l-pbelt" type="checkbox" ${pBeltAc ? 'checked' : ''} class="chk" /></div>
        <div class="set-row"><span>开机系好安全带自动打开空调</span><input id="l-bootbelt" type="checkbox" ${bootBeltAc ? 'checked' : ''} class="chk" /></div>
        <div class="set-row">
          <div>
            <div>倒车降车窗【慎重使用】</div>
            <div class="sub-tip" style="color:var(--s-danger)">主驾系安全带、大灯开、雨刮未开时触发；P 档或 D 档 15 码自动关窗，2 分钟内仅执行 1 次</div>
          </div>
          <div style="display:flex;align-items:center;gap:10px">
            <span id="l-dropmode" class="chip ${rDropHalf ? 'active' : ''}">${rDropHalf ? '前排降半窗' : '前排全降'}</span>
            <input id="l-rdrop" type="checkbox" ${rDropWin ? 'checked' : ''} class="chk" />
          </div>
        </div>
        <div class="set-row"><span>坡度温馨提醒</span><input id="l-slope" type="checkbox" ${slopeNotice ? 'checked' : ''} class="chk" /></div>
        <div class="set-row"><span>开门自动降低音量</span><input id="l-doorvol" type="checkbox" ${doorLowVol ? 'checked' : ''} class="chk" /></div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:14px;padding:8px 12px;background:var(--s-field);border-radius:10px;margin-top:6px">
          <div style="display:flex;align-items:center;gap:8px">
            <span style="font-size:12.5px;white-space:nowrap">恢复媒体上限</span>
            <input id="l-mvol" type="range" min="0" max="24" value="${mediaVol}" style="flex:1" />
            <b id="l-mvol-v" style="min-width:22px;text-align:right">${mediaVol}</b>
          </div>
          <div style="display:flex;align-items:center;gap:8px">
            <span style="font-size:12.5px;white-space:nowrap">恢复导航上限</span>
            <input id="l-nvol" type="range" min="0" max="10" value="${navVol}" style="flex:1" />
            <b id="l-nvol-v" style="min-width:22px;text-align:right">${navVol}</b>
          </div>
        </div>
      </div>

      <!-- 自定义条件联动规则 + 执行日志 -->
      <div style="display:grid;grid-template-columns:1.2fr 0.8fr;gap:14px">
        <div class="set-card">
          ${title('basic','自定义规则')}
          <div style="display:flex;gap:8px;margin-bottom:10px;flex-wrap:wrap">
            <select id="lr-trig" class="set-select" style="flex:1">${LINK_TRIGGERS.map(([k, l]) => `<option value="${k}">当 ${l}</option>`).join('')}</select>
            <select id="lr-act" class="set-select" style="flex:1">${LINK_ACTIONS.map(([k, l]) => `<option value="${k}">执行 ${l}</option>`).join('')}</select>
            <span id="lr-add" class="btn-primary" style="padding:6px 14px">＋ 添加规则</span>
          </div>
          ${customRules.length === 0 ? '<div class="sub-tip" style="padding:8px 0">暂无自定义规则，上方选择条件与动作即可添加。</div>' : customRules.map((r, i) => `
            <div class="set-row" style="padding:6px 10px;background:var(--s-field);border-radius:10px;margin-bottom:6px">
              <span style="font-size:12.5px;font-weight:600">${escapeText(r.name)}</span>
              <div style="display:flex;align-items:center;gap:8px">
                <input aria-label="启用规则 ${i+1}" data-lr-tog="${i}" type="checkbox" ${![false,'false',0,'0'].includes(r.enabled) ? 'checked' : ''} class="chk" />
                <span data-lr-del="${i}" class="mini-tag red">删除</span>
              </div>
            </div>`).join('')}
        </div>
        <div class="set-card">
          ${title('logs','最近执行记录')}
          ${logs.length === 0 ? '<div class="sub-tip">尚无触发记录，可点击上方“预览雨刮联动”验证。</div>' : logs.slice(0, 8).map(x => `
            <div style="font-size:12px;padding:4px 0;border-bottom:1px solid var(--s-edge);color:var(--s-text)">
              <span style="color:var(--s-ink);font-family:monospace;margin-right:6px">${x.ts}</span>${escapeText(x.msg)}
            </div>`).join('')}
        </div>
      </div>`;

  // ======================== 7. 报表统计 (1:1 set_report.xml + 独立插件 core-trip-reports) ========================
  } else if (activeTab === 'report') {
    const trips = kvJson(api, 'reports.trips', []).filter(x=>x&&!/^tr_init_/.test(x.id));
    const supplies = kvJson(api, 'reports.supplies', []).filter(x=>x&&!/^sp_init_/.test(x.id));
    const evTrips = trips.filter(x => Number.isFinite(x.evKwh));
    const fuelTrips = trips.filter(x => Number.isFinite(x.fuelL));
    const hevTrips = trips.filter(x => Number.isFinite(x.hevKm));
    const totKm = trips.reduce((s, r) => s + Number(r.km || 0), 0);
    const totHev = hevTrips.reduce((s, r) => s + Number(r.hevKm || 0), 0);
    const totEv = evTrips.reduce((s, r) => s + Number(r.evKwh || 0), 0);
    const totFuel = fuelTrips.reduce((s, r) => s + Number(r.fuelL || 0), 0);
    const totMin = trips.reduce((s, r) => s + Number(r.durMin || 0), 0);
    const evKmSum = evTrips.reduce((s, r) => s + Number(r.km || 0), 0);
    const fuelKmSum = fuelTrips.reduce((s, r) => s + Number(r.km || 0), 0);
    const evPer100 = evKmSum > 0.1 ? (totEv * 100 / evKmSum) : null;
    const fuelPer100 = fuelKmSum > 0.1 ? (totFuel * 100 / fuelKmSum) : null;
    const last50Ev = typeof tel.last50ElecPhm === 'number' && Number.isFinite(tel.last50ElecPhm) ? tel.last50ElecPhm : null;
    const last50Fuel = typeof tel.last50FuelPhm === 'number' && Number.isFinite(tel.last50FuelPhm) ? tel.last50FuelPhm : null;
    const evPer100Text = evPer100 !== null ? evPer100.toFixed(1) : (last50Ev !== null ? last50Ev.toFixed(1) : '—');
    const fuelPer100Text = fuelPer100 !== null ? fuelPer100.toFixed(1) : (last50Fuel !== null ? last50Fuel.toFixed(1) : '—');
    const evCapNum = Number(api.kv.get('car.ev_capacity', '18.3') || 18.3);

    let subBody = '';
    if (reportSubTab === 'energy') {
      subBody = trips.length === 0
        ? '<div class="sub-tip" style="padding:24px;text-align:center">暂无行程记录，点击右上角「记录当前行程」即可写入。</div>'
        : `<table style="width:100%;border-collapse:collapse;font-size:13px">
            <thead><tr style="background:var(--s-edge);color:var(--s-text);text-align:left">
              <th style="padding:9px 10px">日期时间</th><th>行程</th><th>里程 (km)</th><th>HEV (km)</th><th>耗电 (度)</th><th>用油 (升)</th><th>时长</th><th>百公里电耗</th><th>百公里油耗</th>
            </tr></thead>
            <tbody>${trips.map(r => {
              const p100 = r.km > 0.1 && Number.isFinite(r.evKwh) ? (r.evKwh * 100 / r.km).toFixed(1) : '--';
              const f100 = r.km > 0.1 && Number.isFinite(r.fuelL) ? (r.fuelL * 100 / r.km).toFixed(1) : '--';
              return `<tr style="border-bottom:1px solid var(--s-edge)">
                <td style="padding:9px 10px;font-family:monospace">${escapeText(r.date)} ${escapeText(r.time || '')}</td>
                <td><b>${escapeText(r.label || '行程')}</b></td>
                <td>${Number(r.km).toFixed(1)}</td>
                <td>${fmt(r.hevKm)}</td>
                <td style="color:var(--s-positive);font-weight:700">${fmt(r.evKwh)}</td>
                <td style="color:var(--s-caution);font-weight:700">${fmt(r.fuelL)}</td>
                <td>${r.durMin || 0} 分钟</td>
                <td>${p100} 度</td>
                <td>${f100} 升</td>
              </tr>`;
            }).join('')}</tbody>
          </table>`;
    } else if (reportSubTab === 'supply') {
      const totCharge = supplies.filter(x => x.kind === 'charge').reduce((s, x) => s + Number(x.amount || 0), 0);
      const totRefuel = supplies.filter(x => x.kind === 'fuel').reduce((s, x) => s + Number(x.amount || 0), 0);
      const totCost = supplies.reduce((s, x) => s + Number(x.cost || 0), 0);
      subBody = `
        <div style="display:flex;gap:10px;align-items:center;margin-bottom:12px;flex-wrap:wrap">
          <span class="chip active">累计充电 ${totCharge.toFixed(1)} 度</span>
          <span class="chip">累计加油 ${totRefuel.toFixed(1)} 升</span>
          <span class="chip">累计费用 ¥${totCost.toFixed(1)}</span>
          <div style="flex:1"></div>
        </div>
        <div class="set-row" style="gap:10px;flex-wrap:wrap">
          <select class="set-select" id="rp-kind"><option value="charge">充电 · 度</option><option value="fuel">加油 · 升</option></select>
          <input type="number" min="0.01" step="0.01" class="set-input" style="width:22%" id="rp-amount" placeholder="补能数量">
          <input type="number" min="0" step="0.01" class="set-input" style="width:22%" id="rp-cost" placeholder="费用（元）">
          <button class="btn-primary" id="rp-save">记录补能</button>
        </div>
        ${supplies.map(x => `
          <div class="set-row" style="padding:8px 10px;background:var(--s-field);border-radius:10px;margin-bottom:6px">
            <span><b>${x.kind === 'charge' ? '充电补能' : '燃油加注'}</b> · <span style="color:var(--s-muted)">${escapeText(x.date)}</span></span>
            <span><b>${Number(x.amount).toFixed(1)} ${x.kind === 'charge' ? '度' : '升'}</b> · ¥${Number(x.cost || 0).toFixed(1)}</span>
          </div>`).join('')}`;
    } else if (reportSubTab === 'chart') {
      const metrics = [
        ['km', '行驶里程'], ['ev', '耗电趋势'], ['fuel', '用油趋势'],
        ['ev100', '百公里电耗'], ['fuel100', '百公里油耗'], ['charge', '充电趋势'], ['refuel', '加油趋势']
      ];
      const buckets = new Map();
      const src = (reportMetric === 'charge' || reportMetric === 'refuel') ? supplies : trips;
      src.forEach(item => {
        if(reportMetric.startsWith('ev') && !Number.isFinite(item.evKwh))return;
        if(reportMetric.startsWith('fuel') && !Number.isFinite(item.fuelL))return;
        if(reportMetric==='charge' && item.kind!=='charge'||reportMetric==='refuel' && item.kind!=='fuel')return;
        const key = reportGranularity === 'month' ? String(item.date || '').slice(0, 7) : String(item.date || '');
        if (!key) return;
        const cur = buckets.get(key) || { km: 0, ev: 0, fuel: 0, charge: 0, refuel: 0 };
        if (reportMetric === 'charge' || reportMetric === 'refuel') {
          if (item.kind === 'charge') cur.charge += Number(item.amount || 0);
          else cur.refuel += Number(item.amount || 0);
        } else {
          cur.km += Number(item.km || 0);
          cur.ev += Number(item.evKwh || 0);
          cur.fuel += Number(item.fuelL || 0);
        }
        buckets.set(key, cur);
      });
      const rows = Array.from(buckets.entries()).sort((a, b) => a[0].localeCompare(b[0])).slice(-10).map(([k, v]) => {
        let val = 0;
        if (reportMetric === 'km') val = v.km;
        else if (reportMetric === 'ev') val = v.ev;
        else if (reportMetric === 'fuel') val = v.fuel;
        else if (reportMetric === 'ev100') val = v.km > 0.1 ? (v.ev * 100 / v.km) : 0;
        else if (reportMetric === 'fuel100') val = v.km > 0.1 ? (v.fuel * 100 / v.km) : 0;
        else if (reportMetric === 'charge') val = v.charge;
        else if (reportMetric === 'refuel') val = v.refuel;
        return { label: escapeText(reportGranularity==="month"?k:k.slice(5)), val: Number(val.toFixed(1)) };
      });
      const maxVal = Math.max(1, ...rows.map(r => r.val));
      const bars = rows.map(r => {
        const hPct = Math.max(8, Math.round(r.val / maxVal * 100));
        return `<div style="flex:1;display:flex;flex-direction:column;align-items:center;justify-content:flex-end;height:170px;gap:6px">
          <span style="font-size:11px;font-weight:700;color:var(--s-ink)">${r.val}</span>
          <div style="width:36px;max-width:75%;height:${hPct*1.2}px;flex-shrink:0;border-radius:8px 8px 3px 3px;background:linear-gradient(180deg,var(--s-accent),var(--s-wash))"></div>
          <span style="font-size:11px;color:var(--s-muted)">${r.label}</span>
        </div>`;
      }).join('');
      subBody = `
        <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-bottom:14px">
          <span data-rgran="day" class="chip ${reportGranularity === 'day' ? 'active' : ''}">按天</span>
          <span data-rgran="month" class="chip ${reportGranularity === 'month' ? 'active' : ''}">按月</span>
          <span style="width:1px;height:18px;background:var(--s-edge);margin:0 4px"></span>
          ${metrics.map(([mk, ml]) => `<span data-rmet="${mk}" class="chip ${reportMetric === mk ? 'active' : ''}">${ml}</span>`).join('')}
        </div>
        <div style="display:flex;align-items:flex-end;gap:12px;padding:16px;background:var(--s-field);border-radius:14px;border:1px solid var(--s-edge);min-height:210px">
          ${bars || '<div class="sub-tip" style="margin:auto">当前维度暂无趋势数据</div>'}
        </div>`;
    } else if (reportSubTab === 'health') {
      const chgCount = supplies.filter(x => x.kind === 'charge').length;
      const totChgKwh = supplies.filter(x => x.kind === 'charge').reduce((s, x) => s + Number(x.amount || 0), 0);
      const curSoc = Number.isFinite(tel.soc)?tel.soc:null;
      const cap=api.kv.get('car.fuel_capacity','48');
      subBody = `<div class="stat-grid">
        <div class="stat-box"><div class="stat-val">${Number.isFinite(tel.soh)?fmt(tel.soh)+'%':'未提供'}</div><div class="stat-lbl">车辆报告的电池健康度</div></div>
        <div class="stat-box"><div class="stat-val">${fmt(evCapNum)} kWh</div><div class="stat-lbl">标称容量 · 油箱 ${fmt(Number(cap))} L</div></div>
        <div class="stat-box"><div class="stat-val">${curSoc==null?'未读取':curSoc+'% · 约 '+fmt(evCapNum*curSoc/100)+' 度'}</div><div class="stat-lbl">剩余电量</div></div>
        <div class="stat-box"><div class="stat-val">${chgCount} 次 · ${fmt(totChgKwh)} 度</div><div class="stat-lbl">累计充电</div></div></div>
        <div class="sub-tip">仅在车辆提供健康度时显示 SOH。充电记录不能直接推算电池健康度。</div>`;
    }

    bodyHtml = `
      <div class="set-card">
        <div style="display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:12px">
          <div style="display:flex;gap:8px">
            <span data-rsub="energy" class="chip ${reportSubTab === 'energy' ? 'active' : ''}">能耗统计</span>
            <span data-rsub="supply" class="chip ${reportSubTab === 'supply' ? 'active' : ''}">补能统计</span>
            <span data-rsub="chart" class="chip ${reportSubTab === 'chart' ? 'active' : ''}">趋势报表</span>
            <span data-rsub="health" class="chip ${reportSubTab === 'health' ? 'active' : ''}">电池健康</span>
          </div>
          <div style="display:flex;gap:8px">
            <span id="rp-rec" class="btn-primary" style="padding:6px 12px;font-size:12px">＋ 记录本次行程</span>
            <span id="rp-clr" class="mini-tag red" style="padding:6px 12px;font-size:12px">清空数据</span>
          </div>
        </div>
        <div class="report-summary" style="padding:14px;border-radius:12px;background:var(--s-field);border:1px solid var(--s-edge);font-size:13px;margin-bottom:14px">
          <span><b>数据汇总</b></span>
          <span>耗电量 <b style="color:var(--s-positive)">${evTrips.length?totEv.toFixed(1):'—'}度</b></span>
          <span>用油量 <b style="color:var(--s-caution)">${fuelTrips.length?totFuel.toFixed(1):'—'}升</b></span>
          <span>行驶里程 <b>${totKm.toFixed(1)}km</b></span>
          <span>HEV里程 <b>${hevTrips.length?totHev.toFixed(1):'—'}km</b></span>
          <span>会话时长 <b>${totMin}分钟</b></span>
          <span>百公里电耗 <b>${evPer100Text}度</b></span>
          <span>百公里油耗 <b>${fuelPer100Text}升</b></span>
        </div>
        <div class="report-byd" style="display:flex;flex-wrap:wrap;gap:6px 16px;align-items:center;padding:10px 14px;border-radius:12px;background:var(--s-field);border:1px solid var(--s-edge);font-size:12.5px;margin-bottom:14px">
          <span><b>原车实时能耗与累计里程</b></span>
          <span>总里程 <b>${fmt(tel.totalKm)} km</b></span>
          <span>HEV 里程 <b>${fmt(tel.hevKm)} km</b></span>
          <span>近50km电耗 <b>${fmt(tel.last50ElecPhm)} 度/百公里</b></span>
          <span>近50km油耗 <b>${fmt(tel.last50FuelPhm)} 升/百公里</b></span>
          <span>累计耗电 <b>${fmt(tel.totalElecKwh)} 度</b></span>
          <span>累计耗油 <b>${fmt(tel.totalFuelL)} 升</b></span>
        </div>
        ${subBody}
      </div>`;

  }

  const saveButton=['basic','ai'].includes(activeTab)
    ? `<button class="btn-primary" id="btn-save-${activeTab}">${icon('check')}保存设置</button>`:'';
  el.innerHTML=`
    <style>.prefs{position:fixed;inset:0 0 auto;z-index:75;display:flex;pointer-events:auto;isolation:isolate;overflow:hidden;line-height:1.5;font-size:14px;color:var(--s-text);background:radial-gradient(ellipse at 95% 0%,var(--s-wash),transparent 58%),linear-gradient(135deg,var(--s-top),var(--s-base))}
.prefs.night{color-scheme:dark}
.prefs button,.prefs input,.prefs textarea,.prefs select{font:inherit;color:inherit;outline:none;border:none;background:none;min-width:0;margin:0}
.prefs button,.prefs .chip,.prefs .btn-primary,.prefs .mini-tag,.prefs .act-btn{display:inline-flex;align-items:center;justify-content:center;gap:7px;cursor:pointer;white-space:nowrap;transition:transform .14s,background .2s}
.prefs button:active,.prefs .btn-primary:active,.prefs .act-btn:active,.prefs .chip:active{transform:scale(.97)}
.prefs button:focus-visible{outline:2px solid var(--s-accent)}
.prefs .pref-icon{width:19px;height:19px;fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round;flex-shrink:0}
.prefs .rail{position:relative;display:flex;flex-direction:column;flex:0 0 18.8%;min-width:172px;max-width:255px;padding:0 14px 16px;border-right:1px solid var(--s-edge);background:linear-gradient(164deg,var(--s-card),var(--s-top) 64%,var(--s-wash));overflow:hidden}
.prefs .brand,.prefs .heading{display:flex;align-items:center;gap:10px;height:69px;flex-shrink:0}
.prefs .brand{font-size:19px;font-weight:750;padding-left:3px}
.prefs #set-back-btn,.prefs #pref-night{width:38px;height:38px;border-radius:50%;border:1px solid var(--s-edge);background:var(--s-card);box-shadow:0 2px 6px var(--s-shade)}
.prefs .rail nav{display:flex;flex-direction:column;gap:5px;overflow:auto;min-height:0;position:relative;z-index:1}
.prefs .rail nav button{gap:13px;justify-content:flex-start;padding:0 15px;min-height:46px;border-radius:14px;color:var(--s-text);font-size:15px}
.prefs nav button .pref-icon{color:var(--s-muted);width:20px;height:20px}
.prefs nav .selected{background:linear-gradient(115deg,var(--s-fill),var(--s-fill-end));font-weight:700}
.prefs .rail nav .selected,.prefs nav .selected .pref-icon{color:var(--s-on)}
.prefs nav .selected .pref-icon:last-child{margin-left:auto;width:15px}
.prefs .waves{position:absolute;bottom:19px;left:0;width:100%;height:135px;pointer-events:none;color:var(--s-accent);opacity:.18}
.prefs .studio-link{position:relative;margin-top:auto;min-height:53px;flex-shrink:0;border-radius:16px;border:1px solid var(--s-edge);background:var(--s-card);box-shadow:0 6px 16px var(--s-shade);color:var(--s-ink);font-weight:700;font-size:14px;gap:9px}
.prefs .studio-link .pref-icon:first-child{width:23px;height:23px}
.prefs .studio-link .pref-icon:last-child{width:16px;height:16px}
.prefs .content{flex:1;min-width:0;display:flex;flex-direction:column}
.prefs .heading{padding:0 22px}
.prefs .heading strong{font-size:22px;letter-spacing:.5px;margin-right:auto}
.prefs #pref-theme{height:37px;border-radius:20px;background:var(--s-card);border:1px solid var(--s-edge);padding:0 14px;font-size:13px}
.prefs #pref-theme .pref-icon{color:var(--s-ink)}
.prefs .pane{flex:1;overflow:auto;padding:0 22px 16px;scrollbar-width:thin}
.prefs .pane::-webkit-scrollbar,.prefs nav::-webkit-scrollbar{width:0}
.prefs .set-card{min-width:0;background:var(--s-card);border:1px solid var(--s-edge);border-radius:19px;padding:16px 18px;margin-bottom:13px;box-shadow:0 5px 18px var(--s-shade)}
.prefs .set-title{font-weight:700;font-size:16px;line-height:1.4;margin-bottom:12px;display:flex;align-items:center;gap:9px}
.prefs .set-title i{display:grid;place-items:center;width:32px;height:32px;background:var(--s-tint);color:var(--s-ink);border-radius:11px}
.prefs .entry-head{display:flex;align-items:center;gap:12px;margin-bottom:12px}
.prefs .entry-head .set-title{margin:0}
.prefs .entry-head small{color:var(--s-muted);font-size:12px}
.prefs .entry-head>:last-child{margin-left:auto}
.prefs .tools-grid,.prefs .app-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}
.prefs .tools-grid button{justify-content:flex-start;padding:13px 12px;gap:10px;border-radius:14px;background:var(--s-field);border:1px solid var(--s-edge);text-align:left;font-size:14px;font-weight:600}
.prefs .tools-grid button>.pref-icon:first-child{color:var(--s-ink);width:23px;height:23px}
.prefs .tools-grid button>.pref-icon:last-child{margin-left:auto;width:14px;color:var(--s-muted)}
.prefs .tools-grid span{overflow:hidden;text-overflow:ellipsis}
.prefs .tools-grid small,.prefs .home-state{display:flex;align-items:center;gap:6px;font-size:12px;font-weight:400;color:var(--s-muted);margin-top:3px}
.prefs .tools-grid small:before,.prefs .home-state:before{content:"";width:6px;height:6px;flex-shrink:0;border-radius:50%;background:var(--s-track)}
.prefs .tools-grid .on,.prefs .home-state.on{color:var(--s-positive)}
.prefs .on:before{background:currentColor!important}
.prefs .tool-links{display:flex;align-items:center;justify-content:space-around;margin:12px 0 -6px}
.prefs .tool-links button{flex:1;font-size:13px;height:34px;padding:0}
.prefs .tool-links .pref-icon{color:var(--s-ink);width:17px;height:17px}
.prefs .tool-links b{height:16px;border-left:1px solid var(--s-edge)}
.prefs .set-row{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:9px 0;min-height:43px;font-size:13.5px}
.prefs .set-row+.set-row{border-top:1px solid var(--s-edge)}
.prefs .paired{display:grid;grid-template-columns:1fr 1fr;gap:0 26px}
.prefs .paired .set-row:nth-child(2){border:none}
.prefs .set-label,.prefs .sub-tip{font-size:12px;color:var(--s-muted);line-height:1.55}
.prefs .set-label{margin:7px 0 5px}.prefs .sub-tip{margin-top:3px}
.prefs .set-input,.prefs .set-select{font-size:13px;background:var(--s-field);border:1px solid var(--s-edge);border-radius:11px;padding:7px 11px;min-height:39px;outline:none;user-select:text}
.prefs .set-input{width:100%;resize:vertical}
.prefs .set-select{max-width:100%}
.prefs .set-select option{background:var(--s-card);color:var(--s-text)}
.prefs .set-input:focus,.prefs .set-select:focus{border-color:var(--s-accent)}
.prefs input::placeholder{color:var(--s-muted)}
.prefs .chk{appearance:none;-webkit-appearance:none;width:42px;height:24px;border-radius:16px;background:var(--s-track);padding:3px;flex-shrink:0;cursor:pointer;transition:background .18s}
.prefs .chk:before{content:"";display:block;border-radius:50%;width:18px;height:18px;background:var(--s-card);box-shadow:0 1px 3px #0002;transition:transform .18s}
.prefs .chk:checked{background:var(--s-fill)}
.prefs .chk:checked:before{transform:translateX(18px);background:var(--s-on)}
.prefs input[type=range]{appearance:none;-webkit-appearance:none;cursor:pointer;height:30px;padding:0;background:linear-gradient(to right,var(--s-fill) 0 var(--progress),var(--s-track) var(--progress) 100%) center / 100% 6px no-repeat}
.prefs input[type=range]::-webkit-slider-thumb{-webkit-appearance:none;width:18px;height:18px;border:2px solid var(--s-card);border-radius:50%;background:var(--s-fill);box-shadow:0 1px 5px #0003}
.prefs .chip,.prefs .act-btn,.prefs .mini-tag{padding:7px 13px;font-size:13px;font-weight:500;border-radius:11px;background:var(--s-field);border:1px solid var(--s-edge);min-height:36px}
.prefs .act-btn{height:40px}
.prefs .act-btn .pref-icon,.prefs .chip .pref-icon{width:17px;height:17px;color:var(--s-ink)}
.prefs .chip.active,.prefs .mini-tag.blue,.prefs .mini-tag.purple,.prefs .act-btn.primary{color:var(--s-ink);background:var(--s-tint);border-color:var(--s-accent);font-weight:650}
.prefs .btn-primary{background:linear-gradient(110deg,var(--s-fill),var(--s-fill-end));color:var(--s-on);padding:8px 16px;min-height:37px;border-radius:12px;font-weight:650;font-size:14px;box-shadow:0 3px 8px var(--s-shade)}
.prefs .btn-primary .pref-icon{width:17px;height:17px;stroke-width:2.1}
.prefs .mini-tag.red{color:var(--s-danger);border-color:var(--s-danger)}
.prefs .appearance{display:flex;align-items:center;justify-content:space-between;gap:14px;margin-bottom:14px}
.prefs .appearance small{font-size:13px;color:var(--s-muted)}
.prefs .modes{display:flex;padding:4px;background:var(--s-field);border:1px solid var(--s-edge);border-radius:13px}
.prefs .modes button{padding:6px 18px;border-radius:10px;font-size:13px;color:var(--s-muted)}
.prefs .modes .active{background:var(--s-card);color:var(--s-ink);font-weight:700;box-shadow:0 2px 7px var(--s-shade)}
.prefs .skins{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:12px}
.prefs .skin{position:relative;display:block;overflow:hidden;text-align:left;border-radius:15px;background:var(--s-card);border:2px solid var(--s-card);padding:0;box-shadow:0 4px 13px var(--s-shade)}
.prefs .skin img{width:100%;display:block;height:clamp(70px,16vh,158px);object-fit:fill}
.prefs .skin span{padding:7px 10px;display:flex;align-items:center;gap:8px;font-size:13px;font-weight:600}
.prefs .skin b{width:11px;height:11px;border-radius:50%}
.prefs .skin .pref-icon{display:none}
.prefs .skin.chosen{border-color:var(--s-accent);background:var(--s-tint);color:var(--s-ink)}
.prefs .skin.chosen .pref-icon{display:block;position:absolute;right:7px;top:7px;border:1px solid var(--s-card);width:24px;height:24px;stroke-width:3;padding:3px;border-radius:50%;background:var(--s-fill);color:var(--s-on)}
.prefs .ai-grid{display:grid;grid-template-columns:1.04fr 1fr;gap:14px;align-items:start}
.prefs .voices{grid-column:2;grid-row:1 / span 2}
.prefs .speaker{display:flex;align-items:center;gap:8px;border:1px solid var(--s-edge);background:var(--s-field);padding:8px 10px;border-radius:12px;margin-top:8px}
.prefs .speaker.chosen{background:var(--s-tint);border-color:var(--s-accent)}
.prefs .speaker button{color:var(--s-ink);font-size:13px}
.prefs .app-grid{grid-template-columns:repeat(3,minmax(0,1fr))}
.prefs [data-launch]{display:flex;text-align:left;justify-content:flex-start;gap:10px;min-width:0;border-radius:14px;padding:12px;background:var(--s-field);border:1px solid var(--s-edge)}
.prefs [data-launch] i{width:38px;height:38px;font-size:17px;flex-shrink:0;font-weight:700;font-style:normal;display:grid;place-items:center;border-radius:12px;color:var(--s-ink);background:var(--s-tint)}
.prefs [data-launch] div,.prefs [data-launch] small{display:block;overflow:hidden;text-overflow:ellipsis}
.prefs [data-launch] small{color:var(--s-muted);font-size:11px}
.prefs .stat-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));grid-gap:12px;margin:12px 0}
.prefs .report-summary{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));grid-gap:8px 14px;align-items:center}
.prefs .report-summary span{white-space:nowrap}
.prefs .report-summary b{margin-left:4px}
.prefs [data-page=report] .chip,.prefs [data-page=report] .btn-primary{margin-right:6px}
.prefs .stat-box{padding:14px 8px;text-align:center;border-radius:13px;background:var(--s-field);border:1px solid var(--s-edge)}
.prefs .stat-val{font-size:18px;font-weight:750}.prefs .stat-lbl{font-size:12px;color:var(--s-muted);margin-top:4px}
.prefs table td,.prefs table th{padding:10px 4px}
.prefs .chip[data-rmet]{padding:6px 9px}
@media(max-height:540px){.prefs .brand,.prefs .heading{height:57px}.prefs .rail nav button{min-height:39px}.prefs .rail nav{gap:3px}.prefs .studio-link{min-height:44px}}
@media(max-width:980px){.prefs .tools-grid button{gap:6px;padding:12px 8px}.prefs .tools-grid button>.pref-icon:last-child{display:none}.prefs .heading{padding:0 14px}.prefs .pane{padding:0 14px 12px}.prefs .set-card{padding:14px}.prefs .chip{padding:6px 9px}.prefs .ai-grid{display:block}.prefs .stat-val{font-size:16px}}
@media(max-width:860px){.prefs .rail{min-width:145px;padding:0 8px 10px}.prefs .tools-grid,.prefs .app-grid,.prefs .skins{grid-template-columns:repeat(2,minmax(0,1fr))}.prefs .paired{display:block}.prefs .keys-wrap{display:block!important}.prefs .act-btn{padding:6px;font-size:12px}.prefs .act-btn .pref-icon{display:none}}
.prefs .api-modal-mask{position:fixed;top:0;left:0;right:0;bottom:0;inset:0;z-index:95;display:flex;align-items:center;justify-content:center;padding:18px;background:rgba(6,10,18,.46)}
.prefs .api-modal{width:min(760px,96vw);max-height:calc(100vh - 36px);display:flex;flex-direction:column;overflow:hidden;background:linear-gradient(150deg,var(--s-card),var(--s-top));border:1px solid var(--s-edge);border-radius:22px;box-shadow:0 18px 48px var(--s-shade);color:var(--s-text)}
.prefs .api-modal-head{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:13px 18px;border-bottom:1px solid var(--s-edge)}
.prefs .api-modal-head .set-title{margin:0}
.prefs .api-modal-head .act-btn{min-height:32px;height:32px;padding:5px 11px;font-size:12px}
.prefs .api-modal-body{padding:13px 18px 2px;overflow:auto;scrollbar-width:thin}
.prefs .api-modal-body::-webkit-scrollbar{width:0}
@media(min-width:865px){
.prefs .api-modal{width:980px;max-width:96vw}
.prefs .api-modal-body{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px;align-items:stretch}
.prefs .api-modal .api-card{min-width:0;margin:0 0 10px}
.prefs .api-modal .api-card .sub-tip{line-height:1.55}
.prefs .api-modal .api-error{grid-column:1/-1}
}
.prefs .api-card{margin-bottom:11px;box-shadow:none}
.prefs .api-card-head{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:4px}
.prefs .api-card-head b{font-size:15px}
.prefs .api-card-head .act-btn{min-height:31px;height:31px;padding:4px 10px;font-size:12px}
.prefs .api-secret{display:flex;align-items:center;gap:8px}
.prefs .api-secret .set-input{flex:1;min-width:0}
.prefs .api-secret .act-btn{flex:none;height:39px;padding:0 12px;min-width:52px}
.prefs .api-modal-foot{display:flex;align-items:center;justify-content:flex-end;gap:10px;padding:12px 18px;border-top:1px solid var(--s-edge);background:var(--s-card)}
.prefs .api-modal-foot .act-btn{height:37px;padding:0 16px}
.prefs .api-modal-foot .btn-primary:disabled{opacity:.55;pointer-events:none}
.prefs .api-error{font-size:12px;line-height:1.5;color:var(--s-danger);background:var(--s-field);border:1px solid var(--s-danger);border-radius:11px;padding:8px 11px;margin:0 0 11px;word-break:break-word}
.prefs .en-input{ime-mode:disabled;font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;letter-spacing:.1px}
@media(max-height:540px){.prefs .api-modal-mask{padding:8px}.prefs .api-modal{max-height:calc(100vh - 16px)}.prefs .api-modal-body{padding:10px 14px 0}.prefs .api-card{padding:12px 14px}.prefs .api-modal-foot{padding:9px 14px}}
</style>
    <section class="prefs" style="bottom:${vbarEnabled?'46px':'0'}">
      <aside class="rail">
        <div class="brand"><button id="set-back-btn" aria-label="返回">${icon('back')}</button>迪核 CarOS</div>
        <nav>${tabHtml}</nav>
        <svg class="waves" viewBox="0 0 200 128" preserveAspectRatio="none" fill="none" stroke="currentColor" stroke-width=".8" aria-hidden="true">
          ${Array.from({length:19},(_,i)=>`<path d="M-5 ${30+i*3} C65 ${0+i*4} 102 ${128-i*3} 205 ${52+i*2}"/>`).join('')}
        </svg>
        <button data-tab="studio" class="studio-link">${icon('studio')}插件工作室${icon('arrow')}</button>
      </aside>
      <div class="content">
        <div class="heading">
          <strong>${tabName}</strong>
          <button id="pref-theme" data-tab="theme">${icon('theme')}<span class="theme-name"></span></button>
          <button id="pref-night" aria-label="切换昼夜"></button>
          ${saveButton}
        </div>
        <div class="pane" data-page="${activeTab}">${bodyHtml}</div>
      </div>
      ${activeTab==='ai' && apiModalOpen ? apiSettingsModalHtml(cfg) : ''}
    </section>`;
  syncAppearance(el,curTheme);
  const pane=el.querySelector('.pane');
  const unavailable=(id,why)=>{
    const node=pane.querySelector('#'+id);if(!node)return;
    node.disabled=true;node.style.opacity='.45';node.style.pointerEvents='none';
    // Preserve the saved preference while this signal is temporarily absent.
    const anchor=node.closest('.set-row')||node.parentElement;
    const note=document.createElement('small');note.className='sub-tip';note.textContent=why;
    anchor.appendChild(note);
  };
  unavailable('k-avc','缺少原车影像接口');
  unavailable('k-ac','缺少原车面板控制接口');
  unavailable('l-rdrop',tel.windows==null?'等待车窗数据，未连接控制接口':'只读车窗信号');
  const drop=pane.querySelector('#l-dropmode');if(drop)drop.style.pointerEvents='none';
  if(tel.bydSdk){
    const lamp=pane.querySelector('[data-vmode="light_link"]');
    if(lamp) lamp.title=tel.lowBeam==null?'等待有效大灯信号':(tel.lowBeam?'大灯已打开':'大灯已关闭');
    const canAc=tel.controlAccess && tel.controlAccess.ac;
    const sw=shizukuWritableControl(tel);
    const writable=k=>sw || (canAc && (tel.signalSources||{})[k]!=='Shizuku');
    if(tel.wiperOn==null||tel.mirrorHeat==null||!writable('mirrorHeat'))unavailable('l-wiper','需雨刮信号和加热控制权限');
    if(tel.acOn==null||tel.belt==null||!writable('acOn')){
      const why=tel.belt==null?'等待安全带信号':(tel.acOn==null?'等待空调状态':'需空调控制权限');
      unavailable('l-pbelt',why);unavailable('l-bootbelt',why);
    }
    if(tel.vehicleRestricted){unavailable('k-spdvol','无仪表车速');unavailable('k-notice','无状态反馈');}
  }
  pane.scrollTop=positions.get(activeTab)||0;
  pane.querySelectorAll('input[id],select[id],textarea[id]').forEach(f=>{
    if(!drafts.has(f.id)) return;
    if(f.type==='checkbox') f.checked=drafts.get(f.id); else f.value=drafts.get(f.id);
  });
  el.querySelector('#pref-night').onclick=()=>{
    api.kv.set('ui.view_mode',api.theme.current().nightMode?'white':'black');
    api.config.set('theme_mode',api.theme.current().nightMode?'light':'dark');
  };
  el.querySelector('#set-back-btn').onclick = () => setOpen(api, false);
  el.querySelectorAll('[data-tab]').forEach(t => {
    t.onclick = () => setOpen(api, true, t.dataset.tab);
  });

  // -------- Tab Event Bindings --------
  if (activeTab === 'basic') {
    el.querySelector('#b-auth').onclick = async () => {
      api.toast('正在执行一键授权…');
      const r = await api.system.oneClickAuthorize();
      const now=api.system.status();
      api.toast(now.accessibilityEnabled && now.overlayEnabled?'无障碍与悬浮窗已开启':'部分权限未开启，请在系统中逐项确认');
      render(el, api);
    };
    el.querySelector('#b-adb').onclick = async () => {
      const r = await api.system.toggleAdb(true);
      const d = r && r.data;
      if (r && r.ok && d && Number(api.system.status().adbTcpPort)===5555) api.toast('✅ 无线 ADB 已开启：' + d.ip + ':5555');
      else { api.system.openPage('adb_settings'); api.toast('已打开系统开发者选项 / ADB 设置'); }
      render(el, api);
    };
    el.querySelector('#b-acc').onclick = () => {
      const ok = api.system.openPage('accessibility');
      api.toast(ok ? '正在打开「设置 → DiLink → 应用 → 辅助功能」' : '未能直达辅助功能，请在设置中进入「DiLink → 应用 → 辅助功能」');
    };
    el.querySelector('#b-ov').onclick = () => api.system.openPage('overlay');
    updateReader(el,api.byd.telemetry());
    el.querySelector('#sz-access').onclick=()=>api.system.openPage('vehicle_read_access');
    el.querySelector('#b-srv').onclick = () => api.system.openPage('running_services');
    el.querySelector('#b-log').onclick = async () => {
      const r = await api.system.collectLogs();
      const d = r && r.data;
      if (r && r.ok && d) api.toast(d.collecting ? ('已开始收集日志：' + (d.path || '')) : '已停止收集，日志已保存至 ' + (d.path || '/sdcard/Download/'));
      else api.toast('日志收集操作失败');
      render(el, api);
    };
    el.querySelector('#b-reboot').onclick = () => api.system.rebootApp();
    const permToggle = el.querySelector('#b-perm-toggle');
    if (permToggle) permToggle.onclick = () => { permPanelOpen = !permPanelOpen; render(el, api); };
    el.querySelectorAll('[data-perm-pid]').forEach(chip => {
      chip.onclick = () => {
        const pid = chip.getAttribute('data-perm-pid');
        const key = chip.getAttribute('data-perm-key');
        const isOn = chip.getAttribute('data-perm-on') === '1';
        if (!api.privilege || !api.privilege.setPermission) return;
        const r = api.privilege.setPermission(pid, key, isOn ? 'deny' : 'allow');
        if (r && r.ok) {
          api.toast((isOn ? '已收回 ' : '已授予 ') + pid + ' · ' + key);
          render(el, api);
        } else {
          api.toast((r && r.error) || '权限更新失败');
        }
      };
    });
    el.querySelector('#launch-boot').onchange=e=>api.kv.set('launcher.boot',String(e.target.checked));
    el.querySelector('#b-set-home').onclick = () => { api.system.openPage('default_home'); api.toast('请在系统弹窗选择 DiCore / 迪核 CarOS，返回后核对状态'); };
    el.querySelector('#b-reset-home').onclick = () => api.system.openPage('reset_home');
    el.querySelector('#b-byd-home').onclick = () => api.system.openPage('byd_home');
    el.querySelector('#f-vbar').onchange = (e) => {
      api.system.setVirtualNavBar(e.target.checked);
      api.toast(e.target.checked ? '已显示底部虚拟状态栏' : '已隐藏底部虚拟状态栏');
      render(el, api);
    };
    el.querySelectorAll('[data-map]').forEach(b => {
      b.onclick = () => { api.config.set('nav_map', b.getAttribute('data-map')); render(el, api); };
    });
    el.querySelectorAll('[data-etype]').forEach(b => {
      b.onclick = () => { api.kv.set('car.energy_type', b.getAttribute('data-etype')); render(el, api); };
    });
    el.querySelectorAll('[data-vmode]').forEach(b => {
      b.onclick = () => {
        const vm = b.getAttribute('data-vmode');
        api.kv.set('ui.view_mode', vm);
        if (vm === 'white') api.config.set('theme_mode', 'light');
        else if (vm === 'black') api.config.set('theme_mode', 'dark');
        render(el, api);
      };
    });
    const bindMaint = (id, key) => {
      const node = el.querySelector('#' + id);
      if (!node) return;
      const save = e => {
        const val = String(e && e.target ? e.target.value : node.value || '').trim();
        api.kv.set(key, val);
      };
      node.onchange = save;
      node.oninput = save;
    };
    bindMaint('f-maint-total', 'car.maint_next_total_km');
    bindMaint('f-maint-hev', 'car.maint_next_hev_km');
    bindMaint('f-maint-date', 'car.maint_next_date');
    el.querySelector('#btn-save-basic').onclick = () => {
      for(const [field,cap] of [['f-evcap',500],['f-fuelcap',500],['f-seatlv',3]]){
        const n=Number(el.querySelector('#'+field).value);
        if(!Number.isFinite(n)||n<=0||n>cap||(field==='f-seatlv'&&![2,3].includes(n)))return api.toast('请检查电池、油箱容量和座椅档位（2 或 3）');
      }
      api.config.set('home_address', el.querySelector('#f-home').value);
      api.config.set('company_address', el.querySelector('#f-company').value);
      api.kv.set('nav.auto_pip', el.querySelector('#f-autopip').checked ? 'true' : 'false');
      api.kv.set('car.ev_capacity', el.querySelector('#f-evcap').value || '18.3');
      api.kv.set('car.fuel_capacity', el.querySelector('#f-fuelcap').value || '48');
      api.kv.set('car.seat_levels', el.querySelector('#f-seatlv').value || '2');
      api.kv.set('weather.city', el.querySelector('#f-city').value || '西安');
      api.kv.set('car.support_heat', el.querySelector('#f-supheat').checked ? 'true' : 'false');
      api.kv.set('car.show_tyre', el.querySelector('#f-tyre').checked ? 'true' : 'false');
      api.kv.set('ui.light_delay', el.querySelector('#f-ldelay').checked ? 'true' : 'false');
      api.kv.set('ui.anim_on', el.querySelector('#f-anim').checked ? 'true' : 'false');
      api.kv.set('ui.force_land', el.querySelector('#f-land').checked ? 'true' : 'false');
      api.toast('✅ 全部基础与车辆信息已保存');
    };
  } else if (activeTab === 'ai') {
    const openApiBtn = el.querySelector('#b-open-api');
    if (openApiBtn) openApiBtn.onclick = () => openApiModal(api);
    bindApiModal(el, api);
    const spkSel = el.querySelector('#f-speaker-sel');
    if (spkSel) spkSel.onchange = () => {
      api.config.set('volc_tts_speaker', spkSel.value);
      const cur=el.querySelector('#spk-cur'); if(cur) cur.textContent=spkSel.value;
    };
    const trySpk = el.querySelector('#b-try-spk');
    if (trySpk) trySpk.onclick = () => {
      const sid = spkSel ? spkSel.value : (api.config.get().volc_tts_speaker || '');
      api.speech.speak('你好，我是迪核车载语音助手，很高兴为您服务！', sid, true);
    };
    const refVoices = el.querySelector('#b-refresh-voices');
    if (refVoices) refVoices.onclick = async () => {
      if (voicesLoading) return;
      refVoices.disabled = true;
      await refreshVoices(api, true);
    };
    if (!voiceAutoTried && !readVoiceCache(api)) {
      voiceAutoTried = true;
      setTimeout(() => { refreshVoices(api, false); }, 80);
    }
    el.querySelectorAll('[data-persona]').forEach(p => {
      p.onclick = () => { el.querySelector('#f-persona').value = PERSONAS[Number(p.getAttribute('data-persona'))][1]; };
    });
    el.querySelector('#btn-save-ai').onclick = () => {
      const vad=Number(el.querySelector('#f-vad').value);
      if(!Number.isInteger(vad)||vad<200||vad>6000)return api.toast('收音阈值须在 200 至 6000 之间');
      if(!el.querySelector('#f-wake').value.trim())return api.toast('请输入助手称呼');
      api.config.set('chat_model', el.querySelector('#f-chat-model').value);
      api.config.set('phone_model', el.querySelector('#f-phone-model').value);
      api.config.set('wake_word', el.querySelector('#f-wake').value.trim());
      api.config.set('vad_threshold', el.querySelector('#f-vad').value);
      api.config.set('wake_enabled', el.querySelector('#f-wake-on').checked ? 'true' : 'false');
      api.config.set('barge_in_enabled', el.querySelector('#f-barge-on').checked ? 'true' : 'false');
      api.config.set('oem_voice_auto', el.querySelector('#f-oem-auto').checked ? 'true' : 'false');
      api.config.set('phone_persona', el.querySelector('#f-persona').value);
      api.toast('AI 配置已保存并生效');
    };
  } else if (activeTab === 'theme') {
    el.querySelectorAll('[data-mode]').forEach(m => {
      m.onclick = () => { api.kv.set('ui.view_mode',m.dataset.mode==='dark'?'black':'white');api.config.set('theme_mode', m.getAttribute('data-mode')); };
    });
    el.querySelectorAll('[data-theme-slot]').forEach(card => {
      card.onclick = () => {
        const t = api.theme.set(Number(card.getAttribute('data-theme-slot')));
        if(t) syncAppearance(el,api.theme.current());
      };
    });
  } else if (activeTab === 'apps') {
    el.querySelectorAll('[data-category]').forEach(item=>item.onchange=()=>{
      if(!api.system.chooseApp(item.dataset.category,item.value)) return api.toast('应用不可用');
      api.toast('已保存默认应用');
    });
    el.querySelectorAll('[data-open-cat]').forEach(item=>item.onclick=()=>{
      if(!api.system.openCategory(item.dataset.openCat)) return api.toast('应用暂时无法打开');
      setOpen(api,false);
    });
  } else if (activeTab === 'keys') {
    el.querySelector('#k-master').onchange = e => api.kv.set('keys.master_enabled', e.target.checked ? 'true' : 'false');
    el.querySelector('#k-vol').onchange = e => api.kv.set('keys.vol_click_play', e.target.checked ? 'true' : 'false');
    el.querySelector('#k-avc').onchange = e => api.kv.set('keys.avc_link', e.target.checked ? 'true' : 'false');
    el.querySelector('#k-ac').onchange = e => api.kv.set('keys.ac_link', e.target.checked ? 'true' : 'false');
    el.querySelector('#k-notice').onchange = e => api.kv.set('keys.ctrl_notice', e.target.checked ? 'true' : 'false');
    el.querySelector('#k-spdvol').onchange = e => api.kv.set('keys.speed_vol', e.target.checked ? 'true' : 'false');
    el.querySelector('#k-learn-voice').onclick = () => {
      if(!sys.accessibilityEnabled)return api.toast('请先开启迪核无障碍服务');
      learningKeyTarget = learningKeyTarget === 'voice' ? '' : 'voice';
      api.emit(learningKeyTarget ? 'keys.learn_start' : 'keys.learn_cancel', { target: 'voice' });
      render(el, api);
    };
    el.querySelector('#k-learn-phone').onclick = () => {
      if(!sys.accessibilityEnabled)return api.toast('请先开启迪核无障碍服务');
      learningKeyTarget = learningKeyTarget === 'phone' ? '' : 'phone';
      api.emit(learningKeyTarget ? 'keys.learn_start' : 'keys.learn_cancel', { target: 'phone' });
      render(el, api);
    };
    el.querySelector('#k-phone-preset').onchange = e => {
      api.config.set('phone_keycode', e.target.value);
      api.toast('已绑定语音电话键码：' + e.target.value);
      render(el, api);
    };
    const goAcc = el.querySelector('#k-go-acc');
    if (goAcc) goAcc.onclick = () => {
      const ok = api.system.openPage('accessibility');
      api.toast(ok ? '正在打开「设置 → DiLink → 应用 → 辅助功能」' : '未能直达辅助功能，请在设置中进入「DiLink → 应用 → 辅助功能」');
    };
    el.querySelectorAll('[data-kbind]').forEach(sel => {
      sel.onchange = () => {
        const b = kvJson(api, 'keys.bindings', {});
        b[sel.getAttribute('data-kbind')] = sel.value;
        api.kv.set('keys.bindings', JSON.stringify(b));
        api.toast('方控按键动作已实时生效');
      };
    });
  } else if (activeTab === 'linkage') {
    el.querySelector('#l-wiper').onchange = e => {
      api.kv.set('linkage.wiper_mirror', e.target.checked ? 'true' : 'false');
      api.toast(e.target.checked ? '已开启雨刮联动后视镜加热' : '已关闭雨刮联动');
    };
    el.querySelector('#l-pbelt').onchange = e => api.kv.set('linkage.p_belt_ac', e.target.checked ? 'true' : 'false');
    el.querySelector('#l-bootbelt').onchange = e => api.kv.set('linkage.boot_belt_ac', e.target.checked ? 'true' : 'false');
    el.querySelector('#l-rdrop').onchange = e => api.kv.set('linkage.r_drop_win', e.target.checked ? 'true' : 'false');
    el.querySelector('#l-dropmode').onclick = () => {
      api.kv.set('linkage.r_drop_half', kvBool(api, 'linkage.r_drop_half', true) ? 'false' : 'true');
      render(el, api);
    };
    el.querySelector('#l-slope').onchange = e => api.kv.set('linkage.slope_notice', e.target.checked ? 'true' : 'false');
    el.querySelector('#l-doorvol').onchange = e => api.kv.set('linkage.door_low_vol', e.target.checked ? 'true' : 'false');
    el.querySelectorAll('input[type=range]').forEach(range=>{
      const paint=()=>range.style.setProperty('--progress',100*range.value/range.max+'%');
      paint(); range.addEventListener('input',paint);
    });
    el.querySelector('#l-mvol').oninput = e => {
      el.querySelector('#l-mvol-v').textContent = e.target.value;
      api.kv.set('linkage.restore_media_vol', e.target.value);
    };
    el.querySelector('#l-nvol').oninput = e => {
      el.querySelector('#l-nvol-v').textContent = e.target.value;
      api.kv.set('linkage.restore_nav_vol', e.target.value);
    };
    el.querySelector('#btn-sim-wiper').onclick = () => {
      simWiper=!simWiper;api.emit('linkage.preview',{trigger:simWiper?'wiper_on':'wiper_off'});
    };
    el.querySelector('#btn-goto-studio-link').onclick = () => api.studio.open();
    el.querySelector('#lr-add').onclick = () => {
      const trigEl = el.querySelector('#lr-trig');
      const actEl = el.querySelector('#lr-act');
      const rules = kvJson(api, 'linkage.custom_rules', []);
      rules.push({
        id: 'r_' + Date.now(),
        trigger: trigEl.value,
        action: actEl.value,
        name: trigEl.options[trigEl.selectedIndex].text + ' → ' + actEl.options[actEl.selectedIndex].text,
        enabled: true
      });
      api.kv.set('linkage.custom_rules', JSON.stringify(rules));
      api.toast('已添加自定义条件联动规则');
      render(el, api);
      const added=el.querySelector('[data-lr-tog="'+(rules.length-1)+'"]');
      if(added && added.scrollIntoView) added.scrollIntoView({block:'nearest'});
    };
    el.querySelectorAll('[data-lr-tog]').forEach(chk => {
      chk.onchange = () => {
        const rules = kvJson(api, 'linkage.custom_rules', []);
        const i = Number(chk.getAttribute('data-lr-tog'));
        if (rules[i]) rules[i].enabled = chk.checked;
        api.kv.set('linkage.custom_rules', JSON.stringify(rules));
      };
    });
    el.querySelectorAll('[data-lr-del]').forEach(btn => {
      btn.onclick = () => {
        const rules = kvJson(api, 'linkage.custom_rules', []);
        rules.splice(Number(btn.getAttribute('data-lr-del')), 1);
        api.kv.set('linkage.custom_rules', JSON.stringify(rules));
        render(el, api);
      };
    });
  } else if (activeTab === 'report') {
    el.querySelectorAll('[data-rsub]').forEach(b => {
      b.onclick = () => { reportSubTab = b.getAttribute('data-rsub'); render(el, api); };
    });
    el.querySelectorAll('[data-rgran]').forEach(b => {
      b.onclick = () => { reportGranularity = b.getAttribute('data-rgran'); render(el, api); };
    });
    el.querySelectorAll('[data-rmet]').forEach(b => {
      b.onclick = () => { reportMetric = b.getAttribute('data-rmet'); render(el, api); };
    });
    el.querySelector('#rp-rec').onclick=()=>api.emit('reports.record_now',{});
    const clear=el.querySelector('#rp-clr');
    clear.onclick=()=>{
      if(clear.dataset.armed==='yes'){api.emit('reports.clear',{confirmed:true});return;}
      clear.dataset.armed='yes';clear.textContent='再次点击确认清空';
      setTimeout(()=>{clear.dataset.armed='';clear.textContent='清空数据';},4000);
    };
    const save=el.querySelector('#rp-save');
    if(save)save.onclick=()=>api.emit('reports.add_supply',{kind:el.querySelector('#rp-kind').value,
      amount:el.querySelector('#rp-amount').value,cost:el.querySelector('#rp-cost').value});
  }
}

return {
  onEvent(type, data) {
    if(type==='car.telemetry' && open && activeTab==='linkage' && data){
      const flags=[data.acOn!=null,data.belt!=null,data.wiperOn!=null,data.windows!=null,data.mirrorHeat!=null,
        (data.controlAccess||{}).ac,(data.signalSources||{}).acOn,(data.signalSources||{}).mirrorHeat].join('/');
      if(ctx.el.dataset.linkFlags!==flags){ctx.el.dataset.linkFlags=flags;render(ctx.el,ctx.api);}
    }
    if(type==='car.telemetry' && open && activeTab==='basic'){
      updateReader(ctx.el,data);
      const target=ctx.el.querySelector('#vehicle-readings');
      if(target)target.textContent=vehicleReadings(data);
    }
    if(type==='host.resumed' && open && ['basic','keys'].includes(activeTab))render(ctx.el,ctx.api);
    if (type === 'theme.changed') {
      if(open) syncAppearance(ctx.el,data && data.palette ? data : ctx.api.theme.current());
    } else if (type === 'settings.open' || type === 'ui.openSettings' || type === 'host.settings.open') {
      setOpen(ctx.api, true, (data && data.tab) || 'basic');
    } else if (type === 'nav.home' || type === 'nav.back' || type === 'host.settings.close') {
      if (type === 'nav.back' && apiModalOpen) { closeApiModal(); render(ctx.el, ctx.api); return; }
      if (open) setOpen(ctx.api, false);
    } else if (type === 'keys.learned') {
      learningKeyTarget = '';
      if (open && activeTab === 'keys') render(ctx.el, ctx.api);
    } else if (type === 'linkage.log' || type === 'reports.updated') {
      if (open && (activeTab === 'linkage' || activeTab === 'report')) render(ctx.el, ctx.api);
    }
  },
  unmount() { if (open) setOpen(ctx.api, false); }
};
