const { el, api } = ctx;
el.innerHTML = `
  <style>
    .sr-wrap{height:100%;padding:7px 11px;display:flex;flex-direction:column;justify-content:space-between;background:linear-gradient(140deg,var(--home-shine),transparent),var(--home-paper);font-variant-numeric:tabular-nums}
    .sr-top,.sr-rpm-row,.sr-mile-row{display:flex;align-items:center;justify-content:space-between}
    .sr-speed{width:37%;text-align:center;font-size:10.5px;line-height:1.15;color:var(--text-sub);font-weight:500}
    #sr-speed{display:block;font-weight:600;font-size:min(3vw,32px);color:var(--text-main);line-height:1;letter-spacing:-1px}
    .sr-div{width:1px;height:32px;background:var(--home-edge);margin:0 9px 0 4px}
    .sr-rpms{flex:1;min-width:0}
    .sr-rpm-row{font-size:12.5px;font-weight:500;line-height:1.75}
    .sr-ic{height:18px;width:18px;object-fit:contain;opacity:.82}
    body.dark .sr-ic{filter:brightness(0) invert(1)}
    .sr-miles{border-top:1px solid var(--home-edge);padding-top:4px}
    .sr-mile-row{font-size:11.5px;line-height:1.55;color:var(--text-sub)}
    .sr-mile-row b{color:var(--text-main);font-weight:500}
    @media(max-width:940px){.sr-wrap{padding:7px}.sr-rpm-row,.sr-mile-row{font-size:10.5px}.sr-div{margin:0 4px}.sr-ic{width:14px}}
  </style>
  <div class="sr-wrap">
    <div class="sr-top">
      <div class="sr-speed"><span id="sr-speed">--</span><small id="speed-src">km/h</small></div>
      <div class="sr-div"></div>
      <div class="sr-rpms">
        <div class="sr-rpm-row"><img class="sr-ic" src="../icons/fengine.png" alt=""/><span id="sr-eng">0 rpm</span></div>
        <div class="sr-rpm-row"><img class="sr-ic" src="../icons/eengine.png" alt=""/><span id="sr-mot">0 rpm</span></div>
      </div>
    </div>
    <div class="sr-miles">
      <div class="sr-mile-row"><span>HEV 里程</span><b id="sr-hev">0.0 km</b></div>
      <div class="sr-mile-row"><span>总里程</span><b id="sr-tot">0.0 km</b></div>
    </div>
  </div>
`;

const speedEl = el.querySelector('#sr-speed');
const engEl = el.querySelector('#sr-eng');
const motEl = el.querySelector('#sr-mot');
const hevEl = el.querySelector('#sr-hev');
const totEl = el.querySelector('#sr-tot');

function metric(value, digits) {
  return typeof value === 'number' && Number.isFinite(value) ? value.toFixed(digits) : '--';
}

function render(t) {
  if (!t) return;
  const type=api.kv.get('car.energy_type','hev');
  const broadcast=!Number.isFinite(t.speed)&&Number.isFinite((t.displayFeedback||{}).speed);
  if(broadcast)t=Object.assign({},t,{speed:t.displayFeedback.speed});
  const gps=t.speedSource==='GPS';
  speedEl.textContent=metric(t.speed,0);
  el.querySelector('#speed-src').textContent=broadcast?'广播 km/h':gps?'GPS km/h':'km/h';
  engEl.parentElement.style.display=type==='ev'?'none':'';
  motEl.parentElement.style.display=type==='fuel'?'none':'';
  hevEl.parentElement.style.display=type==='hev'?'':'none';
  engEl.textContent = metric(t.engineRpm,0) + ' rpm';
  motEl.textContent = metric(t.motorRpm,0) + ' rpm';
  hevEl.textContent = metric(t.hevKm,1) + ' km';
  totEl.textContent = metric(t.totalKm,1) + ' km';
}

el.querySelector('.sr-wrap').onclick=()=>api.emit('ui.driveSummary',{});
render(api.byd.telemetry());

return {
  onEvent(type, data) {
    if (type === 'car.telemetry') render(data);
  }
};
