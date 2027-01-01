const { el, api } = ctx;
el.innerHTML = `
  <style>
    .qs-wrap{height:100%;padding:6px;display:grid;grid-template-columns:repeat(4,minmax(0,1fr));grid-template-rows:1fr 1fr;gap:5px;background:var(--home-paper)}
    .qs-btn,.qs-seat{border-radius:11px;display:flex;align-items:center;justify-content:center;cursor:pointer;position:relative;overflow:hidden}
    .qs-btn{background:var(--home-tint)}
    .qs-seat{background:var(--card-bg-inner);box-shadow:inset 0 0 0 1px var(--home-edge)}
    .qs-btn:active,.qs-seat:active{transform:scale(.93)}
    .qs-top-ic{width:32px;height:32px;object-fit:contain}
    .qs-seat-ic{width:26px;height:26px;object-fit:contain;margin-right:5px}
    .qs-lvl{position:absolute;right:4px;bottom:3px;font-size:11px;font-weight:700;color:var(--text-sub);line-height:1}
    .qs-seat.on-cool{background:#16b6e02b;box-shadow:inset 0 0 0 1px #16b6e095}
    .qs-seat.on-hot{background:#f76b472b;box-shadow:inset 0 0 0 1px #f76b4795}
    .qs-seat.on-cool .qs-lvl,.qs-seat.on-hot .qs-lvl{color:var(--text-main)}
    body.dark .qs-seat-ic{filter:brightness(0) invert(1)}
    @media(max-width:940px){.qs-seat-ic{width:21px;height:21px}.qs-lvl{right:2px;bottom:2px}.qs-wrap{gap:3px;padding:5px}}
    .qs-view{position:absolute;inset:0;pointer-events:none;background:var(--accent);color:var(--accent)}
    #pip-hole.pip-active .qs-view{display:none}
    .qs-view svg{display:block;width:100%;height:100%}
    .qs-view .qs-night,body.dark .qs-view .qs-day{display:none}
    body.dark .qs-view .qs-night{display:block}
    .qs-view .qs-tint{fill:currentColor;opacity:.16;mix-blend-mode:color}
    body.dark .qs-view .qs-tint{opacity:.24}
    .qs-view .qs-light{fill:#fff;opacity:.78}
    body.dark .qs-view .qs-light{opacity:.26}
    body.dark .qs-view .qs-bodywork{opacity:.74}
    .qs-view .qs-shade{fill:#07142a;opacity:0}
    body.dark .qs-view .qs-shade{opacity:.50}
  </style>
  <div class="qs-wrap">
    <div class="qs-btn" id="qs-settings" title="系统设置"><img class="qs-top-ic" id="ic-set" alt=""/></div>
    <div class="qs-btn" id="qs-car" title="车机系统设置"><img class="qs-top-ic" id="ic-car" alt=""/></div>
    <div class="qs-btn" id="qs-pip" title="默认地图画中画"><img class="qs-top-ic" id="ic-map" alt=""/></div>
    <div class="qs-btn" id="qs-home" title="返回原车主页"><img class="qs-top-ic" id="ic-home" alt=""/></div>

    <div class="qs-seat" id="qs-dv" title="主驾座椅通风"><img class="qs-seat-ic" id="ic-dv" alt=""/><span class="qs-lvl" id="lvl-dv">0</span></div>
    <div class="qs-seat" id="qs-dh" title="主驾座椅加热"><img class="qs-seat-ic" id="ic-dh" alt=""/><span class="qs-lvl" id="lvl-dh">0</span></div>
    <div class="qs-seat" id="qs-ph" title="副驾座椅加热"><img class="qs-seat-ic" id="ic-ph" alt=""/><span class="qs-lvl" id="lvl-ph">0</span></div>
    <div class="qs-seat" id="qs-pv" title="副驾座椅通风"><img class="qs-seat-ic" id="ic-pv" alt=""/><span class="qs-lvl" id="lvl-pv">0</span></div>
  </div>
`;

let state = { dv: 0, dh: 0, ph: 0, pv: 0 };

function refreshIcons() {
  el.querySelector('#ic-set').src = api.theme.icon('btn_setting.png');
  el.querySelector('#ic-car').src = api.theme.icon('btn_car_setting.png');
  el.querySelector('#ic-map').src = api.theme.icon('btn_map_img.png');
  el.querySelector('#ic-home').src = api.theme.icon('btn_byd_home.png');
  el.querySelector('#ic-dv').src = api.theme.icon('ac_left_cool.png');
  el.querySelector('#ic-dh').src = api.theme.icon('ac_left_hot.png');
  el.querySelector('#ic-ph').src = api.theme.icon('ac_right_hot.png');
  el.querySelector('#ic-pv').src = api.theme.icon('ac_right_cool.png');
}

function renderSeats(t) {
  if (!t) return;
  const wrap=el.querySelector('.qs-wrap');
  const enabled=api.kv.get('car.support_heat','true')!=='false';
  wrap.style.gridTemplateRows=enabled?'1fr 1fr':'1fr';
  state.canSet=!t.bydSdk || !!(t.controlAccess && t.controlAccess.setting);
  const fields={dv:'driverSeatVent',dh:'driverSeatHeat',ph:'passengerSeatHeat',pv:'passengerSeatVent'};
  for(const key of Object.keys(fields)){
    const button=el.querySelector('#qs-'+key);
    button.style.display=enabled?'':'none';
    button.style.order=String(['dv','dh','ph','pv'].indexOf(key)+1);
    const level=t[fields[key]];
    state[key]=Number.isFinite(level)?level:null;
    const fallback=(t.displayFeedback||{})[fields[key]];
    el.querySelector('#lvl-'+key).textContent=state[key]==null?(Number.isFinite(fallback)?fallback:'–'):state[key];
  }
  el.querySelector('#qs-dv').classList.toggle('on-cool', state.dv > 0);
  el.querySelector('#qs-dh').classList.toggle('on-hot', state.dh > 0);
  el.querySelector('#qs-ph').classList.toggle('on-hot', state.ph > 0);
  el.querySelector('#qs-pv').classList.toggle('on-cool', state.pv > 0);
}

function cycleSeat(key, actionName, label) {
  if(state[key]==null || !state.canSet) {
    api.toast(label+(state[key]==null?'缺少状态读数':'只有读取权限，未执行操作'));
    return;
  }
  const max=Number(api.kv.get('car.seat_levels','2'))===3?3:2;
  const next = state[key]===0 ? max : state[key]-1;
  const r = api.byd.action(actionName, { enabled: next > 0, level: next });
  if (!r || r.ok !== true) { api.toast(r && r.error || '操作未执行'); return; }
  if (r.telemetry) renderSeats(r.telemetry);
}

el.querySelector('#qs-settings').onclick = () => api.emit('ui.openSettings', { tab: 'basic' });
el.querySelector('#qs-car').onclick = () => {
  const ok = api.system.openPage('settings') || api.launchApp('com.byd.carsettings') || api.launchApp('com.byd.systemsettings');
  if (!ok) api.toast('无法打开车机系统设置');
};
el.querySelector('#qs-pip').onclick = () => {
  const r = api.pip.open(api.config.get().nav_map || 'baidu');
  if (!r || r.ok !== true) api.toast((r && r.error) || '画中画拉起失败');
};
el.querySelector('#qs-home').onclick = () => {
  const ok = api.system.openPage('oem_home') || api.launchApp('com.android.launcher3');
  if (!ok) api.toast('无法返回原车主页');
};

el.querySelector('#qs-dv').onclick = () => cycleSeat('dv', 'driver_seat_vent', '主驾通风');
el.querySelector('#qs-dh').onclick = () => cycleSeat('dh', 'driver_seat_heat', '主驾加热');
el.querySelector('#qs-ph').onclick = () => cycleSeat('ph', 'passenger_seat_heat', '副驾加热');
el.querySelector('#qs-pv').onclick = () => cycleSeat('pv', 'passenger_seat_vent', '副驾通风');

// Only decorate the empty map slot. The host owns launch, hit testing and the active surface.
const hole = document.getElementById('pip-hole');
const view = document.createElement('div');
view.className = 'qs-view';
view.setAttribute('aria-hidden','true');
view.innerHTML = `
  <svg viewBox="0 0 900 430" preserveAspectRatio="xMidYMid slice" xmlns="http://www.w3.org/2000/svg">
    <defs>
      <linearGradient id="qsSky" x2="0" y2="1">
        <stop stop-color="#789ec9"/><stop offset=".33" stop-color="#bcd4e6"/><stop offset=".59" stop-color="#fce4c7"/>
      </linearGradient>
      <radialGradient id="qsGlow">
        <stop stop-color="#fffde3"/><stop offset=".34" stop-color="#ffdfaf" stop-opacity=".74"/><stop offset="1" stop-color="#fcd9c2" stop-opacity="0"/>
      </radialGradient>
      <linearGradient id="qsLake" x2=".06" y2="1">
        <stop stop-color="#d6e3ec"/><stop offset=".6" stop-color="#80a7c6"/><stop offset="1" stop-color="#5781a3"/>
      </linearGradient>
      <linearGradient id="qsHill" x2=".4" y2="1">
        <stop stop-color="#536f91"/><stop offset="1" stop-color="#aac3d3"/>
      </linearGradient>
      <linearGradient id="qsRoad" x2=".1" y2="1">
        <stop stop-color="#8199b7"/><stop offset="1" stop-color="#263c59"/>
      </linearGradient>
      <linearGradient id="qsPaint" x2="0" y2="1">
        <stop stop-color="#f9fdff"/><stop offset=".42" stop-color="#e3eff8"/><stop offset=".7" stop-color="#6d869e"/><stop offset=".8" stop-color="#d6e3ef"/><stop offset="1" stop-color="#455977"/>
      </linearGradient>
      <path id="qsFir" d="M0 0l-3 12 1-1-3 10 2-1-5 12 4-1-7 12 10-2v6h2v-6l10 2-7-12 4 1-5-12 2 1-3-10 1 1Z"/>
    </defs>
    <rect width="900" height="430" fill="url(#qsSky)"/>
    <circle cx="608" cy="136" r="222" fill="url(#qsGlow)"/>
    <g fill="#fff" opacity=".34">
      <path d="M0 83L148 94l-38 2 148 9L0 94ZM0 124l271 3L0 135ZM900 44L747 65l48-3-140 20 245-24ZM535 115l169-12-74 9 195-8Z"/>
      <path d="M332 92l135 8-84 1ZM522 165l214-10-54 8Z"/>
    </g>
    <path fill="#b4becc" d="M0 195L101 138l34 10 23-14 62 45 32-10 34 25 64-30 33 11 31-26 26 10 43-34 29 26 10-3 60 39 56-25 22 8 68-52 98 53 74-20v112H0Z"/>
    <path class="qs-light" d="M369 186l45-37 26 10 43-34 29 26 10-3 33 22-30-11-9 7-32-29 4 16-19-5-25 21-29-11ZM660 170l68-52 60 32-55-16-8 9-5-5Z"/>
    <path fill="url(#qsHill)" d="M0 121l60 13 27 12 31-6 43-39 20 6 32-29 25 11 20 26 16-5 70 60 36-4 45 27 59 29 41 24H0Z"/>
    <path fill="#dbe6ef" d="M89 150l72-49 20 6 32-29 25 11 20 26 16-5 70 60-68-43-9 9-28-18 29 41-36-28-15-32-10 16-13-1-15 22-17-12-36 27 20-28Z"/>
    <path fill="#718da9" d="M900 90l-81 27-11 14-39 18-37 26-26-1-44 20-102 38h340Z"/>
    <path fill="#64819f" d="M0 130l67 28 44 5 38 24 32-10 90 29 54 4 61 26H0Z"/>
    <path fill="#425e7c" d="M900 150l-107 15-82 46-86 25h275Z"/>
    <rect y="234" width="900" height="196" fill="url(#qsLake)"/>
    <path fill="#8eadc5" d="M183 234h303l-40 8-30-2-50 12-56-5-61 23ZM900 234H640l118 30Z"/>
    <g stroke="#fff" opacity=".50" stroke-width="1.2">
      <path d="M307 262h78m-6-17h109m-68 7h84m22-11h110m-135 23h141m-240 12h85m-188 17h119m223-36h90m-121 21h211m-168 17h175m-117 8h134m-121 16h172"/>
    </g>
    <path d="M0 178Q129 207 190 221L314 252L365 256H0Z" fill="#3a5877"/>
    <path d="M900 204Q784 205 711 239L900 250Z" fill="#365572"/>
    <g fill="#284360">
      ${forest(0,310,179,67,39,46)}
      ${forest(733,900,231,-27,17,35)}
    </g>
    <path fill="#2a4968" d="M0 216Q142 254 291 263Q348 292 526 277Q439 292 628 310T900 336V430H0Z"/>
    <path fill="#1a314e" d="M0 233Q146 317 329 310Q468 332 769 367L900 410V430H0Z"/>
    <path d="M525 276C455 282 431 279 380 286C253 306 686 301 900 408V430H85C189 349 566 334 393 314C198 292 355 280 525 276Z" fill="url(#qsRoad)"/>
    <path d="M331 292C329 311 749 303 900 425V430H890C739 307 333 314 331 292ZM400 314C574 336 229 342 111 430H129C244 344 581 335 400 314Z" fill="#e3edf6"/>
    <path d="M424 317l35 3 2 1-36-3ZM498 326l21 5v2l-23-6ZM529 343l-8 9h-5l8-9ZM486 369l-33 16h-11l37-16ZM389 410l-45 20h-25l55-20Z" fill="#f2f4ef"/>
    <g fill="#182f4b">
      ${forest(0,247,261,65,101,26)}
      <use href="#qsFir" transform="translate(42 88) scale(5)"/><use href="#qsFir" transform="translate(96 151) scale(3.4)"/>
      <use href="#qsFir" transform="translate(853 205) scale(3.8)"/><use href="#qsFir" transform="translate(805 254) scale(2.2)"/>
      <use href="#qsFir" transform="translate(895 128) scale(6.2)"/>
    </g>
    <path fill="#142b47" d="M0 266l210 65 118 2-117 24L65 430H0ZM900 320l-160 23q80 13 160 60Z"/>
    <rect width="900" height="430" class="qs-shade"/>
    <circle class="qs-day" fill="#fffbea" cx="608" cy="134" r="46"/>
    <g class="qs-night" fill="#fffad9"><circle cx="608" cy="134" r="33"/>
      ${Array.from({length:58},(_,i)=>`<circle cx="${(i*359)%900}" cy="${(i*i*97)%110}" r="${.4+(i%5)/5}"/>`).join('')}
    </g>
    <path d="M350 82q6-1 10 4 3-7 10-8m12-12q5-1 8 3 3-5 8-6m-25 38q4-1 7 2 3-5 7-5" stroke="#354b66" stroke-width="1.7" fill="none"/>
    <rect class="qs-tint" width="900" height="430"/>
    <g transform="translate(578 345) scale(.95)">
      <ellipse cy="30" rx="73" ry="6" fill="#0f2135" opacity=".6"/>
      <path d="M-55 3h108v25q0 4-4 4H38q-3 0-3-6h-72q0 6-4 6h-10q-5 0-4-6Z" fill="#101c2c"/>
      <path d="M-46-12Q-41-27-33-30Q-26-33 3-33Q29-33 36-29L49-11L54-4L56 15L52 24Q7 30-53 24L-57 17L-55-3Z" class="qs-bodywork" fill="url(#qsPaint)" stroke="#192d47"/>
      <path d="M-43-13L-35-26Q-14-31 32-27L43-13Z" fill="#172e48"/>
      <path d="M-38-16L-34-25Q0-29 31-26L36-21Q3-25-38-16Z" fill="#67829d"/>
      <path d="M-46-12l-9-5-5 1 1 4 12 2M48-12l8-5 5 1-1 4-12 2" fill="#22364f"/>
      <path d="M-54-5Q0-2 54-5L50 3Q0 6-50 3ZM-53 17l14 2h78l13-3-4 8q-44 5-96 0Z" fill="#112337"/>
      <path d="M-52-3Q0 1 52-3L44 1H-44Z" fill="#ff4959"/>
      <path d="M-49-2l21 1m56 0 21-1" stroke="#ffc9a9" stroke-width="1.5"/>
      <path d="M-22 7h44l-6 10h-32Z" fill="#536879"/><rect x="-12" y="9" width="24" height="6" rx="1" fill="#d4e4ef"/>
    </g>
  </svg>`;
function forest(start,end,y,dy,h,count) {
  return Array.from({length:count},(_,i)=>{
    const x = i/count;
    const scale = (h/45)*(.33+((i*31)%13)/16);
    return `<use href="#qsFir" transform="translate(${start+(end-start)*x} ${y+x*dy-39*scale}) scale(${scale})"/>`;
  }).join('');
}
if (hole) hole.appendChild(view);

refreshIcons();
renderSeats(api.byd.telemetry());

return {
  unmount() { view.remove(); },
  onEvent(type, data) {
    if (type === 'car.telemetry') renderSeats(data);
    if(type==='kv.changed' && data.key.startsWith('car.')) renderSeats(api.byd.telemetry());
    if (type === 'theme.changed') refreshIcons();
  }
};
