// 条件联动引擎插件：负责雨刮联动后视镜加热 + 原版全部条件联动 + 车主自定义规则实时执行
const { api } = ctx;

let lastLight = null;
let lastSpeedHigh = false;
let lastSocLow = false;

function getBool(k, defVal) {
  const v = api.kv.get(k, defVal ? 'true' : 'false');
  return v === 'true' || v === '1';
}
function isRuleEnabled(r) {
  if (!r || typeof r !== 'object') return false;
  const v = r.enabled;
  return !(v === false || v === 'false' || v === 0 || v === '0');
}

function appendLog(msg) {
  try {
    const arr = JSON.parse(api.kv.get('linkage.logs', '[]') || '[]');
    const now = new Date();
    const ts = String(now.getHours()).padStart(2, '0') + ':' + String(now.getMinutes()).padStart(2, '0') + ':' + String(now.getSeconds()).padStart(2, '0');
    arr.unshift({ ts, msg });
    api.kv.set('linkage.logs', JSON.stringify(arr.slice(0, 30)));
    api.emit('linkage.log', { ts, msg });
  } catch (_) {}
}

let last={},lightTimer=null,bootPending=true,steep=false;
const reduced=new Map();
function volume(open){
  if(!api.music || typeof api.music.volume!=='function' || typeof api.music.setVolume!=='function') return;
  if(open && !reduced.size){
    for(const [stream,key,def] of [[3,'media','12'],[14,'nav','6']]){
      const value=api.music.volume(stream);
      if(!(value>2))continue;
      const lowered=api.music.setVolume(stream,2);
      if(lowered>=0) reduced.set(stream,{before:value,lowered,key,def});
    }
  }else if(!open && reduced.size){
    for(const [stream,v] of reduced) {
      if(api.music.volume(stream)!==v.lowered)continue;
      const limit=Number(api.kv.get('linkage.restore_'+v.key+'_vol',v.def));
      if(Number.isFinite(limit))api.music.setVolume(stream,Math.min(v.before,limit));
    }
    reduced.clear();
  }
}

function controlIssue(t, group) {
  if (!t) return '车辆状态不可用';
  if (t.controlRestricted === true) return '车机未授权控制';
  const ca = t.controlAccess;
  if (ca && typeof ca === 'object') {
    if (ca[group] === false) return '缺少' + (group === 'ac' ? '空调' : group === 'charging' ? '保电' : '车辆') + '控制权限';
  } else if (t.bydSdk !== false) return '未读取车控权限';
  return '';
}
function hasReq(t, field, kind) {
  if (kind === 'bool') return typeof t[field] === 'boolean';
  if (kind === 'num') return Number.isFinite(t[field]);
  return typeof t[field] === 'string' && t[field] !== '';
}
const BYD_ACTIONS = {
  mirror_heat_on: { action: 'mirror_heat', group: 'ac', req: [['mirrorHeat','bool','后视镜加热状态']], params: () => ({ enabled: true }) },
  mirror_heat_off: { action: 'mirror_heat', group: 'ac', req: [['mirrorHeat','bool','后视镜加热状态']], params: () => ({ enabled: false }) },
  ac_on: { action: 'ac_power', group: 'ac', req: [['acOn','bool','空调状态']], params: () => ({ enabled: true }) },
  ac_off: { action: 'ac_power', group: 'ac', req: [['acOn','bool','空调状态']], params: () => ({ enabled: false }) },
  ac_toggle: { action: 'ac_power', group: 'ac', req: [['acOn','bool','空调状态']], params: t => ({ enabled: !t.acOn }) },
  ac_temp_up: { action: 'ac_temp', group: 'ac', req: [['acTemp','num','空调温度']], params: t => ({ value: Math.max(17, Math.min(32, Math.round(t.acTemp) + 1)) }) },
  ac_temp_down: { action: 'ac_temp', group: 'ac', req: [['acTemp','num','空调温度']], params: t => ({ value: Math.max(17, Math.min(32, Math.round(t.acTemp) - 1)) }) },
  ac_wind_up: { action: 'ac_wind', group: 'ac', req: [['acWind','num','空调风量']], params: t => ({ value: Math.max(1, Math.min(7, Math.round(t.acWind) + 1)) }) },
  ac_wind_down: { action: 'ac_wind', group: 'ac', req: [['acWind','num','空调风量']], params: t => ({ value: Math.max(1, Math.min(7, Math.round(t.acWind) - 1)) }) },
  soc_force: { action: 'soc_mode', group: 'charging', req: [['socMode','text','保电模式']], params: () => ({ mode: 'force' }) },
  soc_smart: { action: 'soc_mode', group: 'charging', req: [['socMode','text','保电模式']], params: () => ({ mode: 'smart' }) }
};
function execute(action,name,t){
  name=name||'联动';
  const fail=reason=>{const msg=name+' · '+reason;appendLog(msg);api.toast(msg);};
  const tel=t || (api.byd && typeof api.byd.telemetry==='function' ? api.byd.telemetry() : null);
  if(Object.prototype.hasOwnProperty.call(BYD_ACTIONS,action)){
    if(!api.byd || typeof api.byd.action!=='function')return fail('缺少车控接口');
    const spec=BYD_ACTIONS[action];
    if(!(tel && (tel.shizukuWritable || tel.controlChannel==='Shizuku')) &&
       spec.req.some(([field])=>tel && tel.signalSources && tel.signalSources[field]==='Shizuku'))
      return fail('控制所需信号为只读，未执行');
    const issue=controlIssue(tel,spec.group);
    if(issue)return fail(issue);
    for(const [field,kind,label] of spec.req)if(!hasReq(tel,field,kind))return fail('缺少读数：'+label);
    const params=spec.params(tel);
    if(action==='ac_temp_up'||action==='ac_temp_down'){
      if(params.value===tel.acTemp){appendLog(name+' · '+(action==='ac_temp_up'?'空调已是最高温度':'空调已是最低温度'));return;}
    }
    if(action==='ac_wind_up'||action==='ac_wind_down'){
      if(params.value===tel.acWind){appendLog(name+' · '+(action==='ac_wind_up'?'空调已是最大风量':'空调已是最小风量'));return;}
    }
    {
      const result=api.byd.action(spec.action,params);
      if(!result || typeof result!=='object' || result.ok!==true)return fail((result && (result.error||result.message))||'车辆未接受请求或未返回结果');
      const msg=result.simulated?'模拟车机已更新':(result.message||'已提交，等待车辆反馈');
      appendLog(name+' · '+msg);
    }
    return;
  }
  if(action==='theme_dark'||action==='theme_light'){
    if(!api.config || typeof api.config.set!=='function')return fail('缺少主题配置接口');
    api.config.set('theme_mode',action.slice(6));
    appendLog(name+' · 已切换主题');
    return;
  }
  if(action==='pip_baidu'){
    if(!api.pip || typeof api.pip.open!=='function')return fail('缺少画中画接口');
    const r=api.pip.open('baidu');
    if(r===false || (r && typeof r==='object' && r.ok===false))return fail((r && r.error)||'无法拉起画中画');
    const msg=r && typeof r==='object' ? (r.pending?'正在连接地图':(r.ok?'画中画已打开':(r.message||'已发送请求'))) : '已发送请求';
    appendLog(name+' · '+msg);
    return;
  }
  if(action==='music_play'){
    if(!api.music || typeof api.music.control!=='function')return fail('缺少音乐控制接口');
    const r=api.music.control('play_pause');
    if(r===false)return fail('音乐控制失败');
    appendLog(name+' · 已发送播放/暂停请求');
    return;
  }
  if(action==='vol_low'){
    if(!api.music || typeof api.music.setVolume!=='function')return fail('缺少音量控制接口');
    const out=api.music.setVolume(3,2);
    if(!(out>=0))return fail('音量调节失败');
    appendLog(name+' · 媒体音量已调到 '+out);
    return;
  }
  if(action==='open_climate'){api.emit('ui.climate',{});appendLog(name+' · 已打开空调界面');return;}
  if(action==='all_apps'){api.emit('ui.allApps',{});appendLog(name+' · 已打开全部应用');return;}
  return fail('不支持或缺少动作：'+action);
}

function rules(){
  try{const v=JSON.parse(api.kv.get('linkage.custom_rules','[]'));return Array.isArray(v)?v:[];}catch(_){return [];}
}
function windowOpenState(w){
  if(w==null)return null;
  if(typeof w==='boolean')return w;
  if(typeof w==='number')return w>0;
  if(typeof w==='string')return /^(open|opened|1|true)$/i.test(w)?true:/^(close|closed|0|false)$/i.test(w)?false:null;
  if(Array.isArray(w)){let any=false;for(const v of w){const s=windowOpenState(v);if(s===true)return true;if(s!==null)any=true;}return any?false:null;}
  if(typeof w==='object'){
    let known=false;
    for(const k of Object.keys(w)){
      let v=w[k];
      if(v && typeof v==='object' && !Array.isArray(v) && typeof v.open==='boolean')v=v.open;
      const s=windowOpenState(v);
      if(s===true)return true;
      if(s!==null)known=true;
    }
    return known?false:null;
  }
  return null;
}
const TRIGGER_LABELS={wiper_on:'雨刮开启',wiper_off:'雨刮关闭',soc_low:'电量低',speed_high:'车速高',
  low_beam_on:'大灯开启',low_beam_off:'大灯关闭',door_open:'车门打开',door_close:'车门关闭',
  belt_on:'系安全带',belt_off:'解安全带',gear_p:'挂入 P 档',gear_r:'挂入 R 档',gear_n:'挂入 N 档',gear_d:'挂入 D 档',
  slope_steep:'坡度较大',window_open:'车窗打开',window_close:'车窗关闭'};
function handle(t){
  if(!t)return;
  const events=new Set();
  const edge=k=>typeof t[k]==='boolean'&&typeof last[k]==='boolean'&&last[k]!==t[k];
  if(edge('wiperOn')){
    events.add(t.wiperOn?'wiper_on':'wiper_off');
    if(getBool('linkage.wiper_mirror',true) && typeof t.mirrorHeat==='boolean' && t.mirrorHeat!==t.wiperOn)
      execute(t.wiperOn?'mirror_heat_on':'mirror_heat_off','雨刮联动',t);
  }
  if(edge('lowBeam'))events.add(t.lowBeam?'low_beam_on':'low_beam_off');
  if(edge('doorOpen'))events.add(t.doorOpen?'door_open':'door_close');
  if(edge('belt'))events.add(t.belt?'belt_on':'belt_off');
  if(typeof t.gear==='string' && t.gear && typeof last.gear==='string' && last.gear && last.gear!==t.gear)
    events.add('gear_'+t.gear.toLowerCase());
  if(Number.isFinite(t.soc)){
    if(t.soc<=20 && !lastSocLow){lastSocLow=true;events.add('soc_low');}
    if(t.soc>25)lastSocLow=false;
  }
  if(Number.isFinite(t.speed) && t.speedSource!=='GPS'){
    if(t.speed>=80 && !lastSpeedHigh){lastSpeedHigh=true;events.add('speed_high');}
    if(t.speed<60)lastSpeedHigh=false;
  }
  if(Number.isFinite(t.slope)){
    if(!steep && Math.abs(t.slope)>=10){
      steep=true;events.add('slope_steep');
      if(getBool('linkage.slope_notice',false)){api.toast('当前坡度较大');appendLog('坡度提醒');}
    }
    if(Math.abs(t.slope)<6)steep=false;
  }
  const curW=windowOpenState(t.windows),prevW=windowOpenState(last.windows);
  if(curW!==null && prevW!==null && curW!==prevW)events.add(curW?'window_open':'window_close');
  if(events.size)for(const r of rules())if(isRuleEnabled(r) && events.has(r.trigger)) execute(r.action,r.name||('规则 '+r.trigger),t);
  const linked=api.kv.get('ui.view_mode','manual')==='light_link';
  if(!linked){lastLight=null;clearTimeout(lightTimer);lightTimer=null;}
  else if(typeof t.lowBeam==='boolean'){
    if(lastLight!==t.lowBeam){
      clearTimeout(lightTimer);
      lastLight=t.lowBeam;
      const target=t.lowBeam?'dark':'light';
      lightTimer=setTimeout(()=>{
        lightTimer=null;
        if(api.kv.get('ui.view_mode','')!=='light_link')return;
        if(!api.config || typeof api.config.set!=='function')return;
        api.config.set('theme_mode',target);
      },getBool('ui.light_delay',true)?1000:0);
    }
  }else{
    lastLight=null;clearTimeout(lightTimer);lightTimer=null;
  }
  if(t.gear==='P' && last.belt===true && t.belt===false && t.acOn===true && getBool('linkage.p_belt_ac',false))
    execute('ac_off','驻车解带',t);
  if(bootPending && t.belt===true && typeof t.acOn==='boolean'){
    bootPending=false;
    if(t.acOn===false && getBool('linkage.boot_belt_ac',false))execute('ac_on','首次系带',t);
  }
  if(typeof t.doorOpen==='boolean')volume(t.doorOpen && getBool('linkage.door_low_vol',false));
  else volume(false);
  if(getBool('keys.ctrl_notice',false)){
    for(const [key,label] of [['acOn','空调'],['regenMode','回收模式'],['socMode','保电模式']])
      if(last[key]!=null && t[key]!=null && last[key]!==t[key])api.toast(label+'已变化');
  }
  last=Object.assign({},t);
}
return {
  mount(){last=api.byd.telemetry()||{};bootPending=true;},
  onEvent(type,d){
    if(type==='car.telemetry'){
      // Read-only sources may drive display and notification rules.
      if(d)handle(d);
    }
    if(type==='linkage.preview'){
      const matches=rules().filter(r=>isRuleEnabled(r)&&r.trigger===d.trigger).length;
      const label=TRIGGER_LABELS[d.trigger]||d.trigger||'';
      appendLog('预览 · '+label+'，匹配 '+matches+' 条自定义规则，未控制车辆');
    }
    if(type==='linkage.exec_action'&&d)execute(d.action,d.name||'手动测试');
  },
  unmount(){clearTimeout(lightTimer);lightTimer=null;volume(false);}
};
