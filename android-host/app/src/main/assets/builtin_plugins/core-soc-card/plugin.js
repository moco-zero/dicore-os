const { el, api } = ctx;
el.innerHTML = `
  <style>
    .soc-wrap{height:100%;padding:7px 11px 9px;display:flex;flex-direction:column;justify-content:space-between;background:linear-gradient(160deg,var(--home-tint),transparent 65%),var(--home-paper)}
    .soc-head{display:flex;align-items:center;justify-content:space-between}
    .soc-title{font-size:12px;font-weight:600;display:flex;gap:5px;align-items:center}
    .soc-title svg{width:19px;height:19px;color:var(--home-ink)}
    .soc-pct{font-size:21px;font-weight:700;color:var(--home-ink);font-variant-numeric:tabular-nums}
    .soc-slider-wrap{position:relative;height:30px;display:flex;align-items:center}
    .soc-track{position:absolute;left:0;right:0;height:6px;border-radius:9px;background:var(--home-edge);overflow:hidden;pointer-events:none}
    .soc-fill{height:100%;background:var(--accent);border-radius:9px}
    .soc-range{touch-action:none;position:relative;z-index:1;width:100%;margin:0;-webkit-appearance:none;appearance:none;background:transparent;height:30px;cursor:pointer}
    .soc-range::-webkit-slider-thumb{-webkit-appearance:none;width:17px;height:17px;border-radius:50%;background:var(--accent);border:3px solid #fff;box-shadow:0 2px 6px #0004}
    .soc-btns{display:grid;grid-template-columns:1fr 1fr;gap:6px}
    .soc-btn{height:31px;border-radius:10px;border:1px solid var(--home-edge);background:var(--card-bg-inner);color:var(--text-main);font-size:12px;font-weight:600;cursor:pointer;padding:0}
    .soc-btn:active{transform:scale(.95)}
    .soc-btn.active{background:var(--accent);color:var(--home-on);border-color:transparent}
    @media(max-width:940px){.soc-wrap{padding:8px}.soc-title{font-size:11px}.soc-title svg{display:none}.soc-pct{font-size:18px}}
  </style>
  <div class="soc-wrap">
    <div class="soc-head">
      <span class="soc-title"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 6h13q2 0 2 2v8q0 2-2 2H4q-2 0-2-2V8q0-2 2-2ZM22 10v4M11 9l-3 3h5l-3 3"/></svg>SOC 保电目标</span>
      <span class="soc-pct" id="soc-pct">--%</span>
    </div>
    <div class="soc-slider-wrap">
      <div class="soc-track"><div class="soc-fill" id="soc-fill" style="width:18%"></div></div>
      <input class="soc-range" id="soc-range" type="range" min="25" max="70" step="5" value="25"/>
    </div>
    <div class="soc-btns">
      <button class="soc-btn" id="soc-mode-btn">智能保电</button>
      <button class="soc-btn" id="soc-regen-btn">标准回收</button>
    </div>
  </div>
`;

const pctEl = el.querySelector('#soc-pct');
const fillEl = el.querySelector('#soc-fill');
const rangeEl = el.querySelector('#soc-range');
const modeBtn = el.querySelector('#soc-mode-btn');
const regenBtn = el.querySelector('#soc-regen-btn');

let canSet=false,canMode=false,socTarget=null,socMode=null,regenMode=null,editing=false;
function energyPage(){api.toast('保电或回收控制暂不可用，未更改车辆');}
function render(t) {
  if(!t)return;
  canSet=!t.bydSdk || !!(t.controlAccess && t.controlAccess.setting);
  canMode=!t.bydSdk || !!(t.controlAccess && t.controlAccess.charging);
  const f=t.displayFeedback||{};
  const mode=t.socMode||f.socMode, regen=t.regenMode||f.regenMode;
  socMode=t.socMode;regenMode=t.regenMode;
  const soc=Number.isFinite(t.soc)?t.soc:f.soc;
  el.querySelector('.soc-title').lastChild.textContent=Number.isFinite(soc)?(' 电量 '+soc+'% · 保电'):' SOC 保电目标';
  socTarget=Number.isFinite(t.socTarget)?t.socTarget:null;
  const hybrid=api.kv.get('car.energy_type','hev')==='hev';
  if(!editing) {
    pctEl.textContent=!hybrid?'—':socTarget==null?(Number.isFinite(f.socTarget)?f.socTarget+'%':'--%'):socTarget+'%';
    rangeEl.value=socTarget==null?25:Math.max(25,socTarget);
    rangeEl.disabled=!hybrid;
    fillEl.style.width=(!hybrid||socTarget==null?0:Math.max(0,socTarget-25)/45*100)+'%';
  }
  modeBtn.textContent=!hybrid||!mode?'能量管理':mode==='force'?'强制保电':'智能保电';
  regenBtn.textContent=!regen?'回收设置':regen==='high'?'较大回收':'标准回收';
  modeBtn.classList.toggle('active',mode==='force');
  regenBtn.classList.toggle('active',regen==='high');
}
function apply(action,params){
  const r=api.byd.action(action,params);
  render(r && r.telemetry || api.byd.telemetry());
  if(!r || r.ok !== true) api.toast(r && (r.error||r.message)||'请核对车辆状态');
}
pctEl.onclick=()=>{if(rangeEl.disabled)energyPage();};
rangeEl.onpointerdown=()=>{editing=true;};
rangeEl.onpointerup=()=>{editing=false;};
rangeEl.onpointercancel=()=>{editing=false;render(api.byd.telemetry());};
rangeEl.oninput = () => {
  editing=true;
  const v = Number(rangeEl.value);
  pctEl.textContent = v + '%' + (!canSet||socTarget==null?' 预览':'');
  fillEl.style.width = ((v - 25) / 45 * 100) + '%';
};
rangeEl.onchange=()=>{
  editing=false;
  if(rangeEl.disabled)return;
  const tel=api.byd.telemetry();
  if(!canSet||socTarget==null||(!(tel.shizukuWritable||tel.controlChannel==='Shizuku') && (tel.signalSources||{}).socTarget==='Shizuku')){energyPage();render(tel);return;}
  apply('soc_target',{value:Number(rangeEl.value)});
};
modeBtn.onclick=()=>{if(!canMode || !socMode || api.kv.get('car.energy_type','hev')!=='hev')energyPage();
  else apply('soc_mode',{mode:socMode==='force'?'smart':'force'});};
regenBtn.onclick=()=>{if(!canSet || !regenMode)energyPage();
  else apply('regen_mode',{mode:regenMode==='high'?'standard':'high'});};
render(api.byd.telemetry());

return {
  onEvent(type, data) {
    if (type === 'car.telemetry') render(data);
  }
};
