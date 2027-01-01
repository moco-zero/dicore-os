const { el, api } = ctx;
el.innerHTML = `
  <style>
    .tw-wrap{height:100%;display:flex;justify-content:space-between;align-items:center;padding:0 12px;gap:6px;background:radial-gradient(ellipse at right top,var(--home-glow),transparent 76%),var(--home-paper)}
    .tw-time{font-weight:600;font-size:min(3.15vw,36px);letter-spacing:-1.4px;line-height:1.1;font-variant-numeric:tabular-nums}
    .tw-date{font-size:11.5px;color:var(--text-sub);margin-top:4px;white-space:nowrap}
    .tw-right{min-width:0;text-align:right;line-height:1.36}
    .tw-city,.tw-cond{overflow:hidden;white-space:nowrap;text-overflow:ellipsis}
    .tw-city{font-size:12px;font-weight:600}
    .tw-meta{display:flex;align-items:center;justify-content:flex-end;gap:4px;font-size:17px;font-weight:700;color:var(--home-ink)}
    .tw-meta svg{width:22px;height:22px;flex-shrink:0}
    .tw-cond{font-size:11px;color:var(--text-sub)}
    @media(max-width:960px){.tw-wrap{padding:0 7px;gap:3px}.tw-date,.tw-cond{font-size:10px}.tw-meta{font-size:15px}.tw-meta svg{width:16px}}
  </style>
  <div class="tw-wrap">
    <div><div class="tw-time" id="tw-clock">--:--</div><div class="tw-date" id="tw-date"></div></div>
    <div class="tw-right">
      <div class="tw-city" id="tw-city"></div>
      <div class="tw-meta">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M7 19h11a4.5 4.5 0 0 0 .4-9A7 7 0 0 0 5 9.5 5 5 0 0 0 7 19Z"/></svg>
        <span id="tw-temp">--°</span>
      </div>
      <div class="tw-cond"><span id="tw-cond">暂无天气</span><span id="tw-hum"></span></div>
    </div>
  </div>
`;

const clockEl = el.querySelector('#tw-clock');
const cityEl = el.querySelector('#tw-city');
const condEl = el.querySelector('#tw-cond');
const tempEl = el.querySelector('#tw-temp');
const humEl = el.querySelector('#tw-hum');

const cloud = el.querySelector('.tw-meta path').getAttribute('d');

function updateClock() {
  const d = new Date();
  el.querySelector('#tw-date').textContent = (d.getMonth()+1)+'月'+d.getDate()+'日  周'+'日一二三四五六'[d.getDay()];
  clockEl.textContent = String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
}

let request=0;
async function fetchCity(city){
  async function json(url){
    const r=await api.httpFetch(url,'GET',{},'');
    if(!r || !r.ok || !r.data || !r.data.body) throw Error('天气接口不可用');
    return JSON.parse(r.data.body);
  }
  const key=city.trim().replace(/市$/,'');
  const found=await json('https://geocoding-api.open-meteo.com/v1/search?language=zh&count=5&name='+encodeURIComponent(key));
  const matches=found.results||[];
  const place=matches.find(p=>p.country_code==='CN' && p.name.replace(/市$/,'')===key)||matches[0];
  if(!place || !Number.isFinite(place.latitude) || !Number.isFinite(place.longitude))throw Error('城市未找到');
  const data=await json('https://api.open-meteo.com/v1/forecast?latitude='+place.latitude+'&longitude='+place.longitude+'&current=temperature_2m,relative_humidity_2m,weather_code');
  const c=data.current;
  if(!c || !Number.isFinite(c.temperature_2m))throw Error('无温度');
  const code=c.weather_code;
  const desc=code===0?'晴':code<=2?'多云':code===3?'阴':code<=48?'雾':code<=57?'小雨':
    code<=67?'雨':code<=77?'雪':code<=82?'阵雨':code<=86?'阵雪':code>=95?'雷雨':'';
  return {temperature:Math.round(c.temperature_2m),humidity:c.relative_humidity_2m,desc};
}
async function fetchWeather() {
  const seq=++request;
  try {
    const city = api.kv.get('weather.city', '西安') || '西安';
    if(cityEl.textContent!==city){tempEl.textContent='--°';condEl.textContent='更新中';humEl.textContent='';}
    cityEl.textContent = city;
    const backup=fetchCity(city).catch(()=>null);
    const primary=api.httpFetch('https://wttr.in/' + encodeURIComponent(city) + '?format=j1&lang=zh', 'GET', {}, '').catch(()=>null);
    const resp=await Promise.race([primary,backup.then(result=>result?null:primary)]);
    if(seq!==request)return;
    if (resp && resp.ok && resp.data && resp.data.body) {
      let jo={};
      try {jo=JSON.parse(resp.data.body);}catch(_){}
      const cur = jo.current_condition && jo.current_condition[0];
      if (cur && cur.temp_C != null && String(cur.temp_C).trim() && Number.isFinite(Number(cur.temp_C))) {
        tempEl.textContent = cur.temp_C + '°';
        humEl.textContent = cur.humidity ? ' · ' + cur.humidity + '%' : '';
        const desc = (cur.lang_zh && cur.lang_zh[0] && cur.lang_zh[0].value) || (cur.weatherDesc && cur.weatherDesc[0] && cur.weatherDesc[0].value) || '';
        condEl.textContent = desc.slice(0, 3);
        const clear = /晴|sunny|clear/i.test(desc);
        el.querySelector('.tw-meta path').setAttribute('d', clear
          ? 'M17 12a5 5 0 1 1-10 0 5 5 0 0 1 10 0M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5'
          : cloud);
        api.kv.set('weather.cache',JSON.stringify({city,temp:tempEl.textContent,cond:condEl.textContent,ts:Date.now()}));
        return;
      }
    }
    const alt=await backup;
    if(seq!==request)return;
    if(alt) {
      tempEl.textContent=alt.temperature+'°';
      condEl.textContent=alt.desc;
      humEl.textContent=Number.isFinite(alt.humidity)?' · '+alt.humidity+'%':'';
      cityEl.title='天气数据 · Open-Meteo';
      api.kv.set('weather.cache',JSON.stringify({city,temp:tempEl.textContent,cond:alt.desc,ts:Date.now()}));return;
    }
  } catch (_) {}
  if(seq!==request)return;
  el.querySelector('.tw-meta path').setAttribute('d',cloud);
  if(seq!==request)return;
  try{
    const cached=JSON.parse(api.kv.get('weather.cache','null'));
    if(cached && cached.city===cityEl.textContent && Date.now()-cached.ts<3*3600000){
      tempEl.textContent=cached.temp;condEl.textContent=cached.cond+' · 缓存';humEl.textContent='';return;
    }
  }catch(_){}
  tempEl.textContent = '--°';
  condEl.textContent = "暂无天气";
  humEl.textContent = "";
}

el.querySelector('.tw-meta').onclick=()=>{if(!api.system.openCategory('weather')){api.toast('正在刷新天气');fetchWeather();}};
let hold,cover,held=false;
function dismiss(){
  clearTimeout(hold);
  if(cover){cover.remove();cover=null;api.setModalOpen(false);}
}
clockEl.onpointerdown=()=>{
  held=false;
  hold=setTimeout(()=>{
    held=true;
    cover=document.createElement('button');
    cover.style.cssText='position:fixed;top:0;left:0;inset:0;z-index:2147483647;width:100vw;height:100vh;background:black;border:0;color:#999';
    cover.textContent='轻触返回';
    cover.onclick=dismiss;
    document.body.appendChild(cover);api.setModalOpen(true);
  },700);
};
clockEl.onpointerup=clockEl.onpointerleave=clockEl.onpointercancel=()=>clearTimeout(hold);
clockEl.onclick=()=>{if(!held)api.toast(new Date().toLocaleString());held=false;};
updateClock();
fetchWeather();
const weatherTimer = setInterval(fetchWeather, 30 * 60 * 1000);

return {
  onEvent(type,data) {
    if(type==='kv.changed' && data.key==='weather.city') fetchWeather();
    if(type==='nav.home'||type==='nav.back')dismiss();
    if (type === 'clock.tick') updateClock();
  },
  unmount() {
    request++;dismiss();clearInterval(weatherTimer);
  }
};
