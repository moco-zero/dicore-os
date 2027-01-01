// 方控按键插件引擎：实时按键捕获学习 + 单击/双击/长按自定义动作 + 音量随速动态补偿
const { api } = ctx;

let learningTarget = '';
let lastSpeedBoost=0;
function isEnabled(k, defVal) {
  const v = api.kv.get(k, defVal ? 'true' : 'false');
  return v === 'true' || v === '1';
}
function hasFn(obj, name) {
  return !!(obj && typeof obj[name] === 'function');
}
function controlIssue(t, group) {
  if (!hasFn(api.byd, 'action')) return '缺少车控接口';
  if (!t) return '车辆状态不可用';
  if (t.controlChannel === 'Shizuku' || t.shizukuWritable === true) return '';
  const caCheck = t.controlAccess;
  if (caCheck && typeof caCheck === 'object' && caCheck[group] === true) return '';
  if (t.controlRestricted === true) return '车机未授权控制';
  const ca = t.controlAccess;
  if (ca && typeof ca === 'object') {
    if (ca[group] === false) return '缺少' + (group === 'ac' ? '空调' : group === 'charging' ? '保电' : '车辆') + '控制权限';
  } else if (t.bydSdk !== false) return '未读取车控权限';
  return '';
}
function openPip(map) {
  if (!hasFn(api.pip, 'open')) return api.toast('缺少画中画接口');
  const r = api.pip.open(map);
  if (r === false || (r && typeof r === 'object' && r.ok === false)) api.toast((r && r.error) || '无法打开地图画中画');
}
function openAppPip(pkg) {
  if (!pkg) return api.toast('未指定画中画应用');
  if (!hasFn(api.pip, 'openApp')) return api.toast('当前版本不支持指定应用画中画');
  const r = api.pip.openApp(pkg);
  if (!r || r.ok !== true) api.toast((r && r.error) || '无法打开指定应用画中画');
}
function bydAction(action, params, t, label) {
  const r = api.byd.action(action, params);
  if (!r || typeof r !== 'object' || r.ok !== true) {
    api.toast(label + '：' + ((r && (r.error || r.message)) || '车辆未接受请求'));
    return false;
  }
  return true;
}

function getBindings() {
  try {
    return JSON.parse(api.kv.get('keys.bindings', '{}') || '{}');
  } catch (_) {
    return {};
  }
}

function runKeyAction(act) {
  if (!act || act === 'none') return;
  if (act === 'ai_voice') api.emit('hardware.voice_key', { source: 'steering' });
  else if (act === 'ai_phone') api.emit('hardware.phone_key', { source: 'steering' });
  else if (act === 'music_play_pause') { if (hasFn(api.music, 'control')) api.music.control('play_pause'); else api.toast('缺少音乐控制接口'); }
  else if (act === 'music_prev') { if (hasFn(api.music, 'control')) api.music.control('prev'); else api.toast('缺少音乐控制接口'); }
  else if (act === 'music_next') { if (hasFn(api.music, 'control')) api.music.control('next'); else api.toast('缺少音乐控制接口'); }
  else if (act === 'pip_baidu') openPip('baidu');
  else if (act === 'pip_default') openPip(api.config.get().nav_map || 'baidu');
  else if (act === 'nav_home') {
    if (!hasFn(api.pip, 'navigate')) return api.toast('缺少导航接口');
    const addr = api.config.get().home_address || '家';
    api.pip.navigate(addr, 0, 0, api.config.get().nav_map || 'baidu');
  } else if (act === 'toggle_theme') {
    const next = api.config.get().theme_mode === 'dark' ? 'light' : 'dark';
    api.config.set('theme_mode', next);
    api.toast(next === 'dark' ? '已切换深色模式' : '已切换浅色模式');
  } else if (act === 'mirror_heat') {
    const t = api.byd.telemetry();
    const issue = controlIssue(t, 'ac');
    if (issue) return api.toast(issue);
    let enabled;
    if (typeof t.mirrorHeat === 'boolean') enabled = !t.mirrorHeat;
    else if (t.controlChannel === 'Shizuku') enabled = true;
    else return api.toast('缺少后视镜加热状态');
    bydAction('mirror_heat', { enabled }, t, '后视镜加热');
  } else if (act === 'open_settings') api.emit('ui.openSettings', { tab: 'basic' });
  else if (act === 'go_home') {
    if (hasFn(api, 'launchApp')) api.launchApp('cc.dicore.caros');
    api.emit('nav.home', {});
  }
  else if (act === 'soc_mode_toggle') {
    const t = api.byd.telemetry();
    const issue = controlIssue(t, 'charging');
    if (issue) return api.toast(issue);
    let mode;
    if (t.socMode) mode = t.socMode === 'force' ? 'smart' : 'force';
    else if (t.controlChannel === 'Shizuku') mode = 'force';
    else return api.toast('保电模式不可用');
    bydAction('soc_mode', { mode }, t, '保电模式');
  } else if (act === 'all_apps') api.emit('ui.allApps', {});
  else if (act === 'open_climate') api.emit('ui.climate', {});
  else if (act.indexOf('cat_') === 0) {
    const kind = act.slice(4);
    if (['nav', 'music', 'weather', 'radio'].indexOf(kind) < 0) return;
    const labels = { nav: '导航', music: '音乐', weather: '天气', radio: '电台' };
    if (!hasFn(api.system, 'openCategory')) return api.toast('当前版本不支持打开常用应用');
    if (!api.system.openCategory(kind)) api.toast('无法打开常用' + labels[kind] + '应用，请先在常用应用中指定');
  } else if (act === 'ac_toggle' || act === 'ac_on' || act === 'ac_off') {
    const t = api.byd.telemetry();
    const issue = controlIssue(t, 'ac');
    if (issue) return api.toast(issue);
    let enabled;
    if (typeof t.acOn === 'boolean') enabled = act === 'ac_toggle' ? !t.acOn : act === 'ac_on';
    else if (t.controlChannel === 'Shizuku') enabled = act === 'ac_off' ? false : true;
    else return api.toast('缺少空调状态读数');
    bydAction('ac_power', { enabled }, t, '空调开关');
  } else if (act === 'ac_temp_up' || act === 'ac_temp_down') {
    const t = api.byd.telemetry();
    const issue = controlIssue(t, 'ac');
    if (issue) return api.toast(issue);
    if (!Number.isFinite(t.acTemp)) return api.toast('缺少空调温度读数');
    const next = Math.max(17, Math.min(32, Math.round(t.acTemp) + (act === 'ac_temp_up' ? 1 : -1)));
    if (next === t.acTemp) return api.toast(act === 'ac_temp_up' ? '空调已是最高温度' : '空调已是最低温度');
    bydAction('ac_temp', { value: next }, t, '空调温度');
  } else if (act === 'ac_wind_up' || act === 'ac_wind_down') {
    const t = api.byd.telemetry();
    const issue = controlIssue(t, 'ac');
    if (issue) return api.toast(issue);
    if (!Number.isFinite(t.acWind)) return api.toast('缺少空调风量读数');
    const next = Math.max(1, Math.min(7, Math.round(t.acWind) + (act === 'ac_wind_up' ? 1 : -1)));
    if (next === t.acWind) return api.toast(act === 'ac_wind_up' ? '空调已是最大风量' : '空调已是最小风量');
    bydAction('ac_wind', { value: next }, t, '空调风量');
  } else if (act.indexOf('app:') === 0) {
    const pkg = act.slice(4);
    if (!pkg) return api.toast('未指定要启动的应用');
    if (!hasFn(api, 'launchApp')) return api.toast('缺少应用启动接口');
    if (!api.launchApp(pkg)) api.toast('无法启动应用：' + pkg);
  } else if (act.indexOf('pipapp:') === 0 || act.indexOf('pip:') === 0) {
    openAppPip(act.slice(act.indexOf(':') + 1));
  }
}

const pending=new Map();
let learnTimer,lastOutput=-1;
function raw(d){
  if(!d || typeof d.keyCode!=='number')return;
  if(d.handledNative===true)return;
  if(learningTarget && d.learning){
    const target=learningTarget;
    clearLearning();
    api.config.set(target+'_keycode',String(d.keyCode));
    api.emit('keys.learned',{target,keyCode:d.keyCode});api.toast('已学习按键 '+d.keyCode);return;
  }
  if(!isEnabled('keys.master_enabled',true)||!d.slot)return;
  const k=d.slot,b=getBindings();
  function action(prefix){
    const v=b[prefix+k];return v && v!=='none'?v:null;
  }
  const fallback=k==='Voice'?'ai_voice':k==='Phone'?'ai_phone':k==='Pre'?'music_prev':k==='Next'?'music_next':k==='Center'?'music_play_pause':null;
  const single=action('single')||fallback;
  const timer=pending.get(k);
  if(timer){clearTimeout(timer);pending.delete(k);}
  if(d.longPress)return runKeyAction(action('long')||single);
  if(timer)return runKeyAction(action('double')||single);
  if(!action('double'))return runKeyAction(single);
  pending.set(k,setTimeout(()=>{pending.delete(k);if(isEnabled('keys.master_enabled',true))runKeyAction(single);},360));
}
function clearLearning(){clearTimeout(learnTimer);learningTarget='';api.system.learn(false);}
function compensate(t){
  const enabled=isEnabled('keys.master_enabled',true)&&isEnabled('keys.speed_vol',false);
  const v=enabled && t && Number.isFinite(t.speed) && t.speedSource!=='GPS' && t.speedSource!=='Shizuku'?t.speed:0;
  const boost=v>110?4:v>100?3:v>80?2:v>70?1:0;
  if(!boost && !lastSpeedBoost)return;
  if(!hasFn(api.music,'volume')||!hasFn(api.music,'setVolume'))return;
  const current=api.music.volume(3);
  if(current<0)return;
  if(current!==lastOutput){lastSpeedBoost=0;lastOutput=current;}
  if(current===0||boost===lastSpeedBoost)return;
  const base=Math.max(0,current-lastSpeedBoost);
  const out=api.music.setVolume(3,base+boost);
  if(out>=0){lastOutput=out;lastSpeedBoost=out-base;}
}
return {
  onEvent(type,d){
    if(type==='hardware.key_raw')raw(d);
    if(type==='keys.learn_start'){
      clearLearning(); learningTarget=d.target;api.system.learn(true);
      api.toast('请在 15 秒内按下目标按键');
      learnTimer=setTimeout(()=>{clearLearning();api.emit('keys.learned',{});api.toast('学习已超时');},15000);
    }
    if(type==='keys.learn_cancel')clearLearning();
    if(type==='car.telemetry')compensate(d);
  },
  unmount(){clearLearning();for(const timer of pending.values())clearTimeout(timer);compensate(null);}
};
