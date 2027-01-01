const { el, api } = ctx;
el.innerHTML = `
  <style>
    .et-wrap{height:100%;padding:9px 12px;display:flex;flex-direction:column;justify-content:space-between;background:linear-gradient(115deg,var(--home-paper),var(--home-shine)),var(--home-paper);font-variant-numeric:tabular-nums}
    .et-head,.et-pair,.et-time,.et-val{display:flex;align-items:center}
    .et-head,.et-pair{justify-content:space-between}
    .et-head{font-size:12px;font-weight:600}
    .et-time{gap:4px;color:var(--text-sub);font-weight:500}
    .et-wrap svg{width:15px;height:15px;flex-shrink:0}
    .et-distance{line-height:1.15;font-size:13px;color:var(--text-sub)}
    #et-km{font-size:26px;letter-spacing:-.7px;font-weight:600;color:var(--text-main)}
    .et-pair{gap:4px;padding-top:6px;border-top:1px solid var(--home-edge)}
    .et-val{gap:3px;font-size:11px;color:var(--text-sub)}
    .et-val b{font-size:14px;color:var(--text-main);font-weight:600}
    .et-val svg{color:var(--home-ink)}
    .et-val:last-child svg{color:#d28b36}
    @media(max-width:940px){.et-wrap{padding:9px 6px}.et-val{gap:2px}.et-val b{font-size:12px}}
  </style>
  <div class="et-wrap">
    <div class="et-head"><span id="trip-source">本次行程</span><span class="et-time"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 6v6l4 2M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0"/></svg><span id="et-time">00:00</span></span></div>
    <div class="et-distance"><b id="et-km">0.0</b> km</div>
    <div class="et-pair">
      <span class="et-val" title="用电量"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M14 2 4 14h7l-1 8 10-12h-7Z"/></svg><b id="et-ev-val">--</b><span id="et-e-unit">度</span></span>
      <span class="et-val" title="用油量"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 21h13M5 21V4h9v17M5 11h9M14 13h2q2 0 2 2v2a1.5 1.5 0 0 0 3 0V9l-4-4"/></svg><b id="et-oil-val">--</b><span id="et-f-unit">升</span></span>
    </div>
  </div>
`;

const evVal = el.querySelector('#et-ev-val');
const oilVal = el.querySelector('#et-oil-val');
const kmEl = el.querySelector('#et-km');
const timeEl = el.querySelector('#et-time');

function fmtTime(sec) {
  const s = Math.max(0, Math.floor(sec || 0));
  const m = Math.floor(s / 60);
  const r = s % 60;
  return String(m).padStart(2, '0') + ':' + String(r).padStart(2, '0');
}

function metric(value) {
  return typeof value === 'number' && Number.isFinite(value) ? value.toFixed(1) : '--';
}

function render(t) {
  if (!t) return;
  const type=api.kv.get('car.energy_type','hev');
  evVal.parentElement.style.display=type==='fuel'?'none':'';
  oilVal.parentElement.style.display=type==='ev'?'none':'';
  const showJourney=!Number.isFinite(t.tripKm)&&Number.isFinite(t.journeyKm);
  const src=t.tripSource;
  const explicitSrc=src==='原车里程'||src==='仪表行程'||src==='GPS';
  let srcLabel='本次行程';
  if(showJourney) srcLabel='仪表行程';
  else if(src==='原车里程') srcLabel='原车行程';
  else if(src==='仪表行程') srcLabel='仪表行程';
  else if(src==='GPS') srcLabel='GPS 估算';
  else if(src==='桌面会话') srcLabel='桌面计时';
  el.querySelector('#trip-source').textContent=srcLabel;
  const elecFinite=Number.isFinite(t.tripElecKwh);
  const fuelFinite=Number.isFinite(t.tripFuelL);
  const hasRealUse=(elecFinite&&t.tripElecKwh>0)||(fuelFinite&&t.tripFuelL>0)||
      ((Number.isFinite(t.tripKm)&&t.tripKm>=0.2)&&(elecFinite||fuelFinite));
  const range=!hasRealUse&&(Number.isFinite(t.evRange)||Number.isFinite(t.fuelRange));
  const remaining=v=>Number.isFinite(v)?String(v):'--';
  evVal.textContent=range?remaining(t.evRange):metric(t.tripElecKwh);
  oilVal.textContent=range?remaining(t.fuelRange):metric(t.tripFuelL);
  el.querySelector('#et-e-unit').textContent=range?'km':'度';
  el.querySelector('#et-f-unit').textContent=range?'km':'升';
  if(range && !explicitSrc)el.querySelector('#trip-source').textContent=showJourney?'行程 · 续航':'续航';
  kmEl.textContent = metric(showJourney?t.journeyKm:t.tripKm);
  timeEl.textContent=showJourney?(type!=='ev' && Number.isFinite(t.fuelPercent)?'油量 '+t.fuelPercent+'%':'') :fmtTime(t.tripSeconds||0);
  el.querySelector('.et-time svg').style.display=showJourney?'none':'';
}

el.querySelector('.et-wrap').onclick=()=>api.emit('ui.driveSummary',{});
render(api.byd.telemetry());

return {
  onEvent(type, data) {
    if (type === 'car.telemetry') render(data);
  }
};
