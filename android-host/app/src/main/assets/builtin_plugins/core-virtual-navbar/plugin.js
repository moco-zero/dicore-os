const { el, api } = ctx;

let st = { dt: 24, wind: 3, acOn: false, acCool: false, inner: true, fdef: false, mheat: false, mode: 'face' };

let root = null;
let ui = null;

function setClass(node, name, on) {
  on = !!on;
  if (node.classList.contains(name) !== on) node.classList.toggle(name, on);
}

function windParts(mode) {
  return {
    glass: mode === 'glass' || mode === 'feet_glass' || mode === 'face_glass' || mode === 'all',
    face: mode === 'face' || mode === 'face_feet' || mode === 'face_glass' || mode === 'all',
    feet: mode === 'feet' || mode === 'face_feet' || mode === 'feet_glass' || mode === 'all'
  };
}

function composeWindMode(glass, face, feet) {
  if (glass && face && feet) return 'all';
  if (glass && face) return 'face_glass';
  if (glass && feet) return 'feet_glass';
  if (face && feet) return 'face_feet';
  if (glass) return 'glass';
  if (feet) return 'feet';
  return 'face';
}

function toggleWindPart(part) {
  const cur = windParts(st.mode);
  let g = cur.glass, f = cur.face, ft = cur.feet;
  if (!g && !f && !ft) {
    g = part === 'glass'; f = part === 'face'; ft = part === 'feet';
  } else {
    if (part === 'glass') g = !g;
    else if (part === 'face') f = !f;
    else if (part === 'feet') ft = !ft;
    if (!g && !f && !ft) {
      g = part === 'glass'; f = part === 'face'; ft = part === 'feet';
    }
  }
  const nextMode = composeWindMode(g, f, ft);
  control('ac_wind_mode', { mode: nextMode, fallbackMode: part });
}

function render() {
  if (!root) {
    el.innerHTML = `
      <style>
        .vnb-bar{height:100%;display:flex;align-items:center;justify-content:space-between;padding:0 1.2vw;background:linear-gradient(var(--home-shine),transparent),var(--home-paper);border-top:1px solid var(--home-shine)}
        .vnb-btn,.vnb-arr{border:0;background:transparent;display:flex;align-items:center;justify-content:center;cursor:pointer;padding:0;border-radius:12px;color:var(--text-main);height:39px;width:min(4.6vw,48px)}
        .vnb-btn:active,.vnb-arr:active{background:var(--home-glow);transform:scale(.94)}
        .vnb-btn:focus{outline:none}
        .vnb-btn:focus-visible{outline:2px solid var(--text-main);outline-offset:2px}
        #vb-cycle{-webkit-tap-highlight-color:transparent}
        .vnb-ic{width:26px;height:26px;object-fit:contain;filter:brightness(.4)}
        body.dark .vnb-ic{filter:brightness(0) invert(1)}
        .vnb-btn.blue img{filter:brightness(0) saturate(100%) invert(39%) sepia(82%) saturate(2407%) hue-rotate(191deg)}
        body.dark .vnb-btn.blue img{filter:brightness(0) invert(82%) sepia(69%) saturate(1667%) hue-rotate(165deg)}
        .vnb-btn.warm{background:#ed793826}
        .vnb-btn.warm img{filter:brightness(0) invert(61%) sepia(93%) saturate(2422%) hue-rotate(340deg)}
        #vb-cycle:active{background:transparent;transform:scale(.92);opacity:.72}
        #vb-ac img.vnb-spin{animation:vnb-spin 1.4s linear infinite;transform-origin:50% 50%}
        #vb-comp img.vnb-spin{animation:vnb-spin 4s linear infinite;transform-origin:50% 50%}
        @keyframes vnb-spin{from{transform:rotate(0deg)}to{transform:rotate(360deg)}}
        .vnb-sep{width:1px;height:23px;background:var(--home-edge)}
        .vnb-adj{display:flex;align-items:center;height:35px;background:var(--home-tint);border-radius:14px}
        .vnb-arr{width:min(4.1vw,43px);font-size:21px;font-weight:400}
        .vnb-arr.cool{color:var(--home-ink)}
        .vnb-arr.hot{color:var(--home-ink)}
        .vnb-val{font-size:19px;font-weight:600;min-width:3.5vw;text-align:center;font-variant-numeric:tabular-nums}
        .vnb-modal{position:fixed;top:0;left:0;right:0;bottom:0;background:rgba(4,12,10,.42);display:flex;align-items:center;justify-content:center;z-index:100;pointer-events:auto;-webkit-backdrop-filter:blur(8px);backdrop-filter:blur(8px)}
        .vnb-sheet{width:86%;height:78%;display:flex;flex-direction:column;padding:18px 20px 14px;border-radius:22px;overflow:hidden;background:rgba(246,250,247,.86);color:#16241d;border:1px solid rgba(255,255,255,.62);box-shadow:0 24px 80px rgba(5,18,12,.34),inset 0 1px 0 rgba(255,255,255,.72);-webkit-backdrop-filter:blur(26px) saturate(170%);backdrop-filter:blur(26px) saturate(170%);-webkit-tap-highlight-color:transparent}
        body.dark .vnb-sheet{background:rgba(17,23,31,.84);color:#eef3f7;border-color:rgba(255,255,255,.12);box-shadow:0 26px 90px rgba(0,0,0,.62),inset 0 1px 0 rgba(255,255,255,.08)}
        .vnb-sheet.compact{width:66vw;height:auto;max-height:70vh;padding:20px}
        .vnb-sheet-head{display:flex;align-items:center;justify-content:space-between;flex-shrink:0;padding:2px 4px 14px}
        .vnb-sheet-title{font-size:22px;font-weight:700;letter-spacing:.4px;line-height:1.2}
        .vnb-sheet-sub{margin-top:3px;font-size:12px;font-weight:500;opacity:.55;letter-spacing:.2px}
        .vnb-close{width:38px;height:38px;border:0;border-radius:50%;padding:0;background:rgba(120,140,130,.14);color:inherit;font-size:22px;line-height:1;display:flex;align-items:center;justify-content:center;cursor:pointer;outline:none;-webkit-tap-highlight-color:transparent}
        body.dark .vnb-close{background:rgba(255,255,255,.1)}
        .vnb-close:active{transform:scale(.92)}
        .vnb-close:focus,.vnb-close:focus-visible{outline:none}
        .vnb-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:12px;overflow-y:auto;min-height:0;align-content:start;flex:1;padding:2px}
        .vnb-app-grid{grid-template-columns:repeat(6,minmax(0,1fr));gap:10px 8px;padding:4px 4px 10px;scrollbar-width:none}
        .vnb-app-grid::-webkit-scrollbar{display:none}
        .vnb-app{display:flex;flex-direction:column;align-items:center;justify-content:flex-start;padding:10px 4px 8px;border:0;border-radius:16px;background:transparent;color:inherit;font:inherit;cursor:pointer;outline:none;-webkit-appearance:none;appearance:none;-webkit-tap-highlight-color:transparent;transition:transform .14s ease,background .14s ease}
        .vnb-app:active{transform:scale(.9);background:rgba(120,150,135,.14)}
        body.dark .vnb-app:active{background:rgba(255,255,255,.08)}
        .vnb-app:focus,.vnb-app:focus-visible{outline:none}
        .vnb-app-ic{width:58px;height:58px;border-radius:15px;flex-shrink:0;pointer-events:none;object-fit:cover;filter:drop-shadow(0 4px 9px rgba(0,0,0,.18))}
        body.dark .vnb-app-ic{filter:drop-shadow(0 5px 10px rgba(0,0,0,.45))}
        .vnb-app-badge{display:flex;align-items:center;justify-content:center;color:#fff;font-size:24px;font-weight:700;line-height:1;text-shadow:0 1px 2px rgba(0,0,0,.18);box-shadow:inset 0 1px 0 rgba(255,255,255,.35),0 4px 10px rgba(0,0,0,.16)}
        .vnb-app-name{max-width:100%;margin-top:8px;font-size:12px;font-weight:600;line-height:1.25;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;opacity:.9}
      </style>
      <div class="vnb-bar">
        <!-- 最左侧：系统设置 + 系统导航 4 键 -->
        <button class="vnb-btn" id="vb-set" type="button" title="系统设置" aria-label="系统设置"><img class="vnb-ic" src="../icons/bar_setting.png" alt=""/></button>
        <button class="vnb-btn" id="vb-back" type="button" title="返回" aria-label="返回"><img class="vnb-ic" src="../icons/bar_back.png" alt=""/></button>
        <button class="vnb-btn" id="vb-home" type="button" title="回到主页" aria-label="回到主页"><img class="vnb-ic" src="../icons/bar_home.png" alt=""/></button>
        <button class="vnb-btn" id="vb-recent" type="button" title="最近任务" aria-label="最近任务"><img class="vnb-ic" src="../icons/bar_recent.png" alt=""/></button>
        <button class="vnb-btn" id="vb-apps" type="button" title="全部应用" aria-label="全部应用"><img class="vnb-ic" src="../icons/bar_apps.png" alt=""/></button>

        <div class="vnb-sep"></div>

        <!-- 中段：空调内外循环 / 风扇 / 风量 / A/C / 温度 -->
        <button class="vnb-btn blue" id="vb-cycle" type="button" title="内外循环" aria-label="内外循环"><img class="vnb-ic" src="../icons/ac_cyin.png" alt=""/></button>
        <button class="vnb-btn" id="vb-ac" type="button" title="空调开关" aria-label="空调开关"><img class="vnb-ic" src="../icons/acwind.png" alt=""/></button>
        <div class="vnb-adj">
          <button class="vnb-arr cool" id="vb-wm" type="button" title="减小风量" aria-label="减小风量">−</button>
          <span class="vnb-val" id="vb-wind"></span>
          <button class="vnb-arr hot" id="vb-wp" type="button" title="增大风量" aria-label="增大风量">+</button>
        </div>
        <button class="vnb-btn" id="vb-comp" type="button" title="A/C制冷" aria-label="A/C制冷"><img class="vnb-ic" src="../icons/actemp.png" alt=""/></button>
        <div class="vnb-adj">
          <button class="vnb-arr cool" id="vb-tm" type="button" title="降低温度" aria-label="降低温度">−</button>
          <span class="vnb-val" id="vb-temp"></span>
          <button class="vnb-arr hot" id="vb-tp" type="button" title="升高温度" aria-label="升高温度">+</button>
        </div>

        <div class="vnb-sep"></div>

        <!-- 右段：前除霜 / 后视镜与后挡加热 / 吹玻璃 · 吹面 · 吹脚 -->
        <button class="vnb-btn" id="vb-fdef" type="button" title="前风挡除霜" aria-label="前风挡除霜"><img class="vnb-ic" src="../icons/ac_front_defrost.png" alt=""/></button>
        <button class="vnb-btn" id="vb-mheat" type="button" title="后视镜/后风挡加热" aria-label="后视镜/后风挡加热"><img class="vnb-ic" src="../icons/ac_window_h.png" alt=""/></button>
        <button class="vnb-btn" id="vb-wglass" type="button" title="吹玻璃" aria-label="吹玻璃"><img class="vnb-ic" src="../icons/ac_wind_glass.png" alt=""/></button>
        <button class="vnb-btn" id="vb-wface" type="button" title="吹面" aria-label="吹面"><img class="vnb-ic" src="../icons/ac_wind_face.png" alt=""/></button>
        <button class="vnb-btn" id="vb-wfoot" type="button" title="吹脚" aria-label="吹脚"><img class="vnb-ic" src="../icons/ac_wind_foot.png" alt=""/></button>
      </div>
    `;
    root = el.querySelector('.vnb-bar');
    const q = id => el.querySelector('#vb-' + id);
    ui = {
      cycle: q('cycle'), cycleImg: q('cycle').querySelector('img'),
      ac: q('ac'), acImg: q('ac').querySelector('img'),
      comp: q('comp'), compImg: q('comp').querySelector('img'),
      wind: q('wind'), temp: q('temp'),
      fdef: q('fdef'), mheat: q('mheat'),
      wglass: q('wglass'), wface: q('wface'), wfoot: q('wfoot')
    };
    q('set').onclick = () => api.emit('ui.openSettings', { tab: 'basic' });
    q('back').onclick = () => api.emit('nav.back', {});
    q('home').onclick = () => api.emit('nav.home', {});
    q('recent').onclick = () => api.system.nav('recent');
    q('apps').onclick = () => api.emit('ui.allApps',{});
    q('cycle').onclick = () => control('ac_cycle', { inner: !st.inner });
    q('ac').onclick = () => control('ac_power', { enabled: !st.acOn });
    q('comp').onclick = () => control('ac_cool', { enabled: !st.acCool });
    q('wm').onclick = () => control('ac_wind', { value: Math.max(1, st.wind - 1) });
    q('wp').onclick = () => control('ac_wind', { value: Math.min(7, st.wind + 1) });
    q('tm').onclick = () => control('ac_temp', { value: Math.max(17, st.dt - 1) });
    q('tp').onclick = () => control('ac_temp', { value: Math.min(32, st.dt + 1) });
    q('fdef').onclick = () => control('front_defrost', { enabled: !st.fdef });
    q('mheat').onclick = () => control('mirror_heat', { enabled: !st.mheat });
    q('wglass').onclick = () => toggleWindPart('glass');
    q('wface').onclick = () => toggleWindPart('face');
    q('wfoot').onclick = () => toggleWindPart('feet');
  }

  const cySrc = st.inner ? '../icons/ac_cyin.png' : '../icons/ac_cyout.png';
  if (ui.cycleImg.getAttribute('src') !== cySrc) ui.cycleImg.setAttribute('src', cySrc);
  ui.cycle.setAttribute('aria-pressed', st.inner ? 'true' : 'false');
  setClass(ui.ac, 'blue', st.acOn === true);
  setClass(ui.acImg, 'vnb-spin', st.acOn === true);
  ui.ac.setAttribute('aria-pressed', st.acOn === true ? 'true' : 'false');
  setClass(ui.comp, 'blue', st.acCool === true);
  setClass(ui.compImg, 'vnb-spin', st.acCool === true);
  ui.comp.setAttribute('aria-pressed', st.acCool === true ? 'true' : 'false');
  ui.wind.textContent = st.wind == null ? '–' : String(st.wind);
  ui.temp.textContent = st.dt == null ? '–' : st.dt + '°';
  setClass(ui.fdef, 'warm', !!st.fdef);
  setClass(ui.mheat, 'warm', !!st.mheat);
  const wp = windParts(st.mode);
  setClass(ui.wglass, 'blue', wp.glass);
  ui.wglass.setAttribute('aria-pressed', wp.glass ? 'true' : 'false');
  setClass(ui.wface, 'blue', wp.face);
  ui.wface.setAttribute('aria-pressed', wp.face ? 'true' : 'false');
  setClass(ui.wfoot, 'blue', wp.feet);
  ui.wfoot.setAttribute('aria-pressed', wp.feet ? 'true' : 'false');
}

function control(action, params) {
  const required={ac_cycle:'acCycleInner',ac_power:'acOn',ac_cool:'acCool',ac_wind:'acWind',ac_temp:'acTemp',
    front_defrost:'frontDefrost',mirror_heat:'mirrorHeat',ac_wind_mode:'acWindMode'};
  const hasState = st.data && (st.data[required[action]] != null ||
      (action === 'ac_wind_mode' && params && params.mode && st.data.acOn != null));
  if (st.restricted || !hasState) {
    api.toast(st.restricted?'当前没有空调控制权限，未执行操作':'等待有效空调状态');
    return;
  }
  const result = api.byd.action(action, params);
  syncTelemetry(result && result.telemetry);
  if (!result || result.ok !== true) api.toast(result && result.error || '车辆未响应');
  return result;
}

function syncTelemetry(t) {
  if (!t) return;
  st.data=t;
  t=Object.assign({},t.displayFeedback||{},t);
  st.restricted=!!t.bydSdk && !(t.controlAccess && t.controlAccess.ac);
  if(t.bydSdk){st.mode=null;st.dt=null;st.wind=null;st.acOn=st.inner=st.acCool=st.fdef=st.mheat=false;}
  if (typeof t.acTemp === 'number') st.dt = t.acTemp;
  if (typeof t.acWind === 'number') st.wind = t.acWind;
  if (typeof t.acOn === 'boolean') st.acOn = t.acOn;
  if (typeof t.acCool === 'boolean') st.acCool = t.acCool;
  if (t.acWindMode) st.mode = t.acWindMode;
  if (typeof t.acCycleInner === 'boolean') st.inner = t.acCycleInner;
  if (typeof t.frontDefrost === 'boolean') st.fdef = t.frontDefrost;
  if (typeof t.mirrorHeat === 'boolean') st.mheat = t.mirrorHeat;
  const view = [st.dt,st.wind,st.acOn,st.acCool,st.inner,st.fdef,st.mheat,st.mode,st.restricted].join('/');
  if (view !== lastView) { render(); lastView = view; }
}

let panel=null;
function dismissPanel(){
  if(!panel)return;
  panel.remove();panel=null;
  api.setModalOpen(false);
}
function showPanel(kind){
  dismissPanel();
  panel=document.createElement('div');
  panel.className='vnb-modal';
  const box=document.createElement('section');
  box.className='vnb-sheet'+(kind==='ui.allApps'?'':' compact');
  const head=document.createElement('div');
  head.className='vnb-sheet-head';
  const titles=document.createElement('div');
  const title=document.createElement('div');
  title.className='vnb-sheet-title';
  title.textContent=kind==='ui.allApps'?'全部应用':kind==='ui.climate'?'空调':'车辆状态';
  titles.appendChild(title);
  let apps=null;
  if(kind==='ui.allApps'){
    apps=(api.listApps('')||[]).slice().sort((a,b)=>String(a.name||'').localeCompare(String(b.name||'')));
    const sub=document.createElement('div');
    sub.className='vnb-sheet-sub';
    sub.textContent='共 '+apps.length+' 个应用';
    titles.appendChild(sub);
  }
  const close=document.createElement('button');
  close.type='button';
  close.className='vnb-close';
  close.setAttribute('aria-label','关闭');
  close.textContent='×';
  close.onclick=dismissPanel;
  head.appendChild(titles);head.appendChild(close);
  const grid=document.createElement('div');
  grid.className=kind==='ui.allApps'?'vnb-grid vnb-app-grid':'vnb-grid';
  const add=(name,fn)=>{
    const button=document.createElement('button');
    button.type='button';
    button.style.cssText='border:1px solid var(--home-edge);border-radius:14px;color:inherit;background:var(--home-tint);font:inherit;padding:16px 6px;word-break:break-word;min-height:54px;cursor:pointer;outline:none;-webkit-tap-highlight-color:transparent';
    button.textContent=name;
    if(fn)button.onclick=fn;
    grid.appendChild(button);
  };
  if(kind==='ui.allApps'){
    const badges=['linear-gradient(145deg,#7f9cf5,#5b6ee1)','linear-gradient(145deg,#5ec6a3,#2f9a7a)','linear-gradient(145deg,#f6a96b,#e2774b)','linear-gradient(145deg,#e58fb5,#c25b8e)','linear-gradient(145deg,#66c2e0,#3489b8)','linear-gradient(145deg,#a78bfa,#7c5cd6)'];
    apps.forEach((a,idx)=>{
      const button=document.createElement('button');
      button.type='button';
      button.className='vnb-app';
      button.title=a.name||'';
      const makeBadge=()=>{
        const badge=document.createElement('div');
        badge.className='vnb-app-ic vnb-app-badge';
        badge.style.background=badges[idx%badges.length];
        const nm=String(a.name||'').trim();
        badge.textContent=nm?nm.charAt(0):'?';
        return badge;
      };
      let icon=null;
      if(typeof a.icon==='string' && a.icon.length>0){
        const img=document.createElement('img');
        img.className='vnb-app-ic';
        img.alt='';
        img.src=a.icon;
        img.onerror=()=>{if(img.parentNode)img.parentNode.replaceChild(makeBadge(),img);};
        icon=img;
      }else{
        icon=makeBadge();
      }
      const label=document.createElement('span');
      label.className='vnb-app-name';
      label.textContent=a.name||'';
      button.appendChild(icon);button.appendChild(label);
      button.onclick=()=>{
        if(api.launchApp(a.pkg))dismissPanel();else api.toast('无法打开 '+(a.name||''));
      };
      grid.appendChild(button);
    });
  }else if(kind==='ui.climate'){
    for(const [key,label] of [['cycle','内外循环'],['ac','风扇开关'],['wm','风速 −'],['wp','风速 +'],['comp','A/C'],['tm','温度 −'],['tp','温度 +'],['wglass','吹玻璃'],['wface','吹面'],['wfoot','吹脚'],['fdef','前挡除雾'],['mheat','后视镜加热']])
      add(label,()=>el.querySelector('#vb-'+key).click());
  }else{
    const t=api.byd.telemetry();
    for(const [key,label,u] of [['soc','电量','%'],['speed','车速',' km/h'],['engineRpm','发动机',' rpm'],['slope','坡度',''],['tripKm','本次里程',' km'],['totalKm','总里程',' km'],['evRange','纯电续航',' km'],['fuelRange','燃油续航',' km']])
      add(label+' '+(Number.isFinite(t[key])?t[key]+u:'—'));
  }
  box.appendChild(head);box.appendChild(grid);panel.appendChild(box);
  panel.onclick=e=>{if(e.target===panel)dismissPanel();};
  document.body.appendChild(panel);api.setModalOpen(true);
}
let lastView = '';
syncTelemetry(api.byd.telemetry());

return {
  unmount(){dismissPanel();},
  onEvent(type, data) {
    if(type==='nav.home'||type==='nav.back')dismissPanel();
    if(['ui.allApps','ui.driveSummary','ui.climate'].includes(type))showPanel(type);
    if (type === 'car.telemetry') syncTelemetry(data);
    if (type === 'theme.changed') render();
  }
};
