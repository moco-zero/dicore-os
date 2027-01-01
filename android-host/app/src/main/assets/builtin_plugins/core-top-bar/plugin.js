const { el, api } = ctx;
el.innerHTML = `
  <style>
    .tb-wrap,.tb-left,.tb-right,.tb-stat,.ai-cap{display:flex;align-items:center}
    .tb-wrap{height:100%;justify-content:space-between;font-size:12px;font-weight:500;color:#f8fafc}
    .tb-left,.tb-right{gap:13px;border-radius:18px;padding:0 13px;height:26px;background:rgba(10,17,32,.66);box-shadow:inset 0 0 0 1px rgba(255,255,255,.12);backdrop-filter:blur(12px)}
    .tb-left{padding-left:0}
    .ai-cap{gap:7px;height:100%;padding:0 13px;border-radius:18px;background:var(--accent);color:var(--home-on);font-size:13px;font-weight:700;cursor:pointer}
    .ai-cap:active{transform:scale(.96)}
    .ai-dot{display:flex;align-items:center;gap:2px}
    .ai-dot i{width:2px;height:6px;background:currentColor;border-radius:4px}
    .ai-dot i:nth-child(2){height:14px;animation-delay:-.4s}
    .ai-dot i:nth-child(3){height:10px;animation-delay:-.2s}
    .listening .ai-dot i{height:2px}.speaking .ai-dot i{animation-name:tbTalk;animation-duration:.72s;animation-iteration-count:infinite;animation-direction:alternate}
    @keyframes tbTalk{to{height:3px}}
    .tb-stat{gap:5px;font-variant-numeric:tabular-nums}
    .tb-ic,.tb-wifi-ic{width:17px;height:17px;object-fit:contain;filter:brightness(0) invert(1)}
    .tb-ssid{max-width:170px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
  </style>
  <div class="tb-wrap">
    <div class="tb-left">
      <div class="ai-cap" id="tb-ai-cap">
        <span class="ai-dot"><i></i><i></i><i></i><i></i></span>
        <span id="tb-ai-txt">大肥鱼</span>
      </div>
      <div class="tb-stat">
        <img class="tb-ic" id="tb-ram-ic" src="../icons/s_ram.png" alt=""/>
        <span id="tb-ram">--%</span>
      </div>
      <div class="tb-stat">
        <img class="tb-ic" id="tb-alt-ic" src="../icons/s_lati.png" alt=""/>
        <span id="tb-alt">-- m</span><span id="tb-slope" style="margin-left:9px">坡度 --°</span>
      </div>
      <div class="tb-stat" id="tb-temps" style="cursor:pointer">
        <span id="tb-cabin-temp">车内 --°C</span>
        <span id="tb-outer-temp" style="margin-left:9px">车外 --°C</span>
      </div>
    </div>
    <div class="tb-right">
      <div class="tb-stat">
        <img class="tb-wifi-ic" id="tb-wifi-ic" src="../icons/s_signal_wifi.png" alt=""/>
        <span class="tb-ssid" id="tb-wifi">未连接 WiFi</span>
      </div>
    </div>
  </div>
`;

const cap = el.querySelector('#tb-ai-cap');
const capTxt = el.querySelector('#tb-ai-txt');
const ramEl = el.querySelector('#tb-ram');
const altEl = el.querySelector('#tb-alt');
const cabinEl = el.querySelector('#tb-cabin-temp');
const outerEl = el.querySelector('#tb-outer-temp');
const tempsEl = el.querySelector('#tb-temps');
const wifiEl = el.querySelector('#tb-wifi');
const wifiIc = el.querySelector('#tb-wifi-ic');
const displayName=()=>api.config.get().wake_word || '小迪';
capTxt.textContent=displayName();
ramEl.onclick=()=>api.toast('内存占用 '+ramEl.textContent);
if (tempsEl) tempsEl.onclick=()=>api.toast(cabinEl.textContent + ' · ' + outerEl.textContent);
wifiEl.onclick=wifiIc.onclick=()=>api.toast(wifiEl.textContent);
cap.onclick = () => api.emit('ui.toggleAiChat', {});

function syncTelemetry(t) {
  if (!t) return;
  if (typeof t.memUsedPct === 'number') ramEl.textContent = t.memUsedPct + '%';
  else ramEl.textContent='--%';
  el.querySelector('#tb-slope').textContent='坡度 '+(Number.isFinite(t.slope)?(t.slope>0?'+':'')+t.slope:'--')+'°';
  altEl.textContent=Number.isFinite(t.altitudeM)?t.altitudeM.toFixed(1)+'m':'-- m';
  if (cabinEl) cabinEl.textContent = '车内 ' + (Number.isFinite(t.innerTemp) ? Math.round(t.innerTemp) + '°C' : '--°C');
  if (outerEl) outerEl.textContent = '车外 ' + (Number.isFinite(t.outerTemp) ? Math.round(t.outerTemp) + '°C' : '--°C');
  if (t.wifiSsid) {
    wifiEl.textContent = t.wifiSsid;
    wifiIc.src = (t.wifiSsid.indexOf('未连接') >= 0) ? '../icons/s_signal_off.png' : '../icons/s_signal_wifi.png';
  }
}

syncTelemetry(api.byd.telemetry());

return {
  onEvent(type, data) {
    if (type === 'car.telemetry') syncTelemetry(data);
    if(type==='voice.name')capTxt.textContent=displayName();
    if(type==='speech.level' && data && data.tag==='core-ai-voice' && cap.classList.contains('listening')){
      cap.querySelectorAll('i').forEach((n,i)=>n.style.height=(2+(Number(data.level)||0)*(i%2?9:15))+'px');
    }
    if (type === 'ai.state') {
      cap.querySelectorAll('i').forEach(n=>n.style.height='');
      const st = data && data.state;
      cap.classList.toggle('listening', st === 'listening');
      cap.classList.toggle('speaking', st === 'speaking');
      capTxt.textContent = st === 'listening' ? '聆听中' : (st === 'speaking' ? '播报中' : (st === 'thinking' ? '思考中' : displayName()));
    }
  }
};
