const { el, api } = ctx;
el.innerHTML = `
  <style>
    .tc-wrap{height:100%;padding:5px 7px;display:flex;align-items:center;background:radial-gradient(ellipse at 27% 60%,var(--home-tint),transparent 66%),var(--home-paper)}
    .tc-car-box,.tc-comp-box{position:relative;display:flex;align-items:center;justify-content:center;height:100%}
    .tc-car-box{flex:1.3}
    .tc-car-img{position:absolute;height:94%;width:74%;object-fit:contain;filter:drop-shadow(0 4px 4px #0003)}
    .tc-tp{position:absolute;font-size:12px;font-weight:600;letter-spacing:-.3px;min-width:26px;text-align:center;background:var(--home-shine);border-radius:6px;line-height:20px;font-variant-numeric:tabular-nums}
    .tc-fl{left:0;top:8px}.tc-fr{right:0;top:8px}.tc-rl{left:0;bottom:8px}.tc-rr{right:0;bottom:8px}
    .tc-comp-box{flex:1;margin-left:6px}
    .tc-comp-img,.tc-wheel-img{position:absolute;width:100%;height:100%;object-fit:contain}
    .tc-comp-img{transition:transform .35s ease;filter:drop-shadow(0 3px 4px #06102219)}
    .tc-wheel-img{pointer-events:none;opacity:.95;transition:transform .12s linear;transform-origin:50% 50%}
    .tc-deg{position:relative;font-size:12px;font-weight:700;font-variant-numeric:tabular-nums}
    .tc-unit{position:absolute;left:0;font-size:10px;color:var(--text-sub);width:26px;text-align:center}
    @media(max-width:940px){.tc-wrap{padding:4px}.tc-tp,.tc-deg{font-size:10px}.tc-tp,.tc-unit{min-width:21px;width:21px}}
  </style>
  <div class="tc-wrap">
    <div class="tc-car-box">
      <span class="tc-unit">bar</span>
      <img class="tc-car-img" src="../icons/car_tyre.png" alt=""/>
      <span class="tc-tp tc-fl" id="tp-fl">--</span>
      <span class="tc-tp tc-fr" id="tp-fr">--</span>
      <span class="tc-tp tc-rl" id="tp-rl">--</span>
      <span class="tc-tp tc-rr" id="tp-rr">--</span>
    </div>
    <div class="tc-comp-box">
      <img class="tc-comp-img" id="tc-comp-img" src="" alt=""/>
      <img class="tc-wheel-img" src="../icons/wheel_angle.png" alt=""/>
      <span class="tc-deg" id="tc-deg" aria-label="方向盘转角">--°</span>
    </div>
  </div>
`;

const fl = el.querySelector('#tp-fl');
const fr = el.querySelector('#tp-fr');
const rl = el.querySelector('#tp-rl');
const rr = el.querySelector('#tp-rr');
const compImg = el.querySelector('#tc-comp-img');
const degEl = el.querySelector('#tc-deg');
const wheel = el.querySelector('.tc-wheel-img');
let lastStamp=-1, shownAngle=null;
function showSteering(t){
  if(Number.isFinite(t.steeringStamp)){
    if(t.steeringStamp<lastStamp)return;
    lastStamp=t.steeringStamp;
  }
  const value=t.steeringAngleDeg;
  if(!Number.isFinite(value)||Math.abs(value)>1080){
    shownAngle=null;degEl.textContent='--°';
    wheel.style.visibility='hidden';
    wheel.style.transform='';
    return;
  }
  if(shownAngle!==null && Math.abs(value-shownAngle)<0.8)return;
  const rounded=shownAngle=Math.round(value);
  degEl.textContent=String(rounded)+'°';
  degEl.style.fontSize=degEl.textContent.length>=6?'10px':'';
  wheel.style.visibility='visible';
  wheel.style.transform='rotate('+(-rounded)+'deg)';
}

function refreshIcons() {
  const cur = api.theme.current();
  compImg.src = api.theme.icon(cur && cur.dark ? 'compass_night.png' : 'compass_day.png');
}

function render(t) {
  if (!t) return;
  if(t.displayFeedback){
    t=Object.assign({},t);
    for(const k of ['tyreFL','tyreFR','tyreRL','tyreRR']){
      if((!t[k]||t[k]==='--')&&t.displayFeedback[k])t[k]=t.displayFeedback[k];
    }
  }
  fl.textContent = String(t.tyreFL || '--').replace(/bar$/i,'');
  fr.textContent = String(t.tyreFR || '--').replace(/bar$/i,'');
  rl.textContent = String(t.tyreRL || '--').replace(/bar$/i,'');
  rr.textContent = String(t.tyreRR || '--').replace(/bar$/i,'');
  el.querySelector('.tc-car-box').style.display=api.kv.get('car.show_tyre','true')==='false'?'none':'';
  showSteering(t);
  if(!Number.isFinite(t.headingDeg)){compImg.style.transform='';return;}
  const deg = Math.round(t.headingDeg)%360;
  compImg.style.transform = 'rotate(' + (-deg) + 'deg)';
}

el.querySelector('.tc-car-box').onclick=()=>api.emit('ui.driveSummary',{});
refreshIcons();
render(api.byd.telemetry());

return {
  onEvent(type, data) {
    if (type === 'car.telemetry') render(data);
    if (type === 'car.steering' && data) showSteering(data);
    if (type === 'theme.changed') refreshIcons();
  }
};
