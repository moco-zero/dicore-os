// 行程与能耗报表持久化引擎：自动记录行程/补能，提供按天/按月汇总与趋势数据
const { api } = ctx;

function todayStr(offsetDays) {
  const d = new Date(Date.now() - (offsetDays || 0) * 86400000);
  return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
}

function loadArr(key) {
  try {
    const a = JSON.parse(api.kv.get(key, '[]') || '[]');
    return Array.isArray(a) ? a : [];
  } catch (_) {
    return [];
  }
}

function saveArr(key, arr) {
  api.kv.set(key, JSON.stringify(arr.slice(0, 300)));
}

function writeTrip(t,manual) {
  const tripKm=t && Number.isFinite(t.tripKm) && t.tripKm>0 ? t.tripKm : null;
  const journeyKm=t && Number.isFinite(t.journeyKm) && t.journeyKm>0 ? t.journeyKm : null;
  const useJourney=tripKm===null && journeyKm!==null;
  const km=useJourney ? journeyKm : tripKm;
  if(!t || t.bydSdk===false || km===null || km<=0) {
    if(manual) api.toast('还没有可记录的有效里程');
    return;
  }
  const list=loadArr('reports.trips');
  const id='session_'+(t.tripId || Math.round((Date.now()/1000-(t.tripSeconds||0))/60));
  const previous=list.find(r=>r.id===id);
  if(!manual && previous && Math.abs(previous.km-km)<0.1)return;
  const measure=n=>Number.isFinite(n)&&n>=0?n:null;
  const round1=n=>Math.round(n*10)/10;
  const hevKm=measure(t.tripHevKm);
  const evKwh=measure(t.tripElecKwh);
  const fuelL=measure(t.tripFuelL);
  const evPer100=evKwh!==null && km>=0.5 ? round1(evKwh*100/km) : null;
  const fuelPer100=fuelL!==null && km>=0.5 ? round1(fuelL*100/km) : null;
  const label=useJourney ? '仪表行程' :
    (t.tripSource==='GPS' ? 'GPS 估算' : (t.tripSource==='仪表行程' ? '仪表行程' : '原车里程'));
  const row={id,date:todayStr(),time:new Date().toTimeString().slice(0,5),
    label,km:round1(km),hevKm,evKwh,fuelL,evPer100,fuelPer100,
    durMin:Math.round((t.tripSeconds||0)/60)};
  saveArr('reports.trips',[row,...list.filter(r=>r.id!==id)]);
  api.emit('reports.updated',{auto:!manual});
  if(manual)api.toast((previous?'已更新':'已记录')+'本次行程 '+row.km.toFixed(1)+' km');
}
let lastSave=0, clearedSession=null;
return {
  mount(){
    for(const k of ['trips','supplies']){
      const key='reports.'+k, list=loadArr(key);
      const clean=list.filter(x=>x && !/^(tr|sp)_init_[0-9]+$/.test(x.id));
      if(clean.length!==list.length){
        if(!api.kv.get(key+'.legacy',''))api.kv.set(key+'.legacy',JSON.stringify(list));
        saveArr(key,clean);
      }
    }
  },
  onEvent(type,d){
    if(type==='reports.record_now') {clearedSession=null;writeTrip(api.byd.telemetry(),true);}
    if(type==='car.telemetry' && d && d.tripId && d.tripId!==clearedSession && d.tripKm>=0.1 && Date.now()-lastSave>=60000) {
      lastSave=Date.now();writeTrip(d,false);
    }
    if(type==='reports.add_supply' && d){
      const amount=Number(d.amount),cost=Number(d.cost);
      if(!['charge','fuel'].includes(d.kind)||!Number.isFinite(amount)||amount<=0||!Number.isFinite(cost)||cost<0||
          !String(d.cost==null?'':d.cost).trim()) return api.toast('请输入有效数量和费用');
      const list=loadArr('reports.supplies');
      list.unshift({id:'sp_'+Date.now(),kind:d.kind,date:todayStr(),amount,cost});
      saveArr('reports.supplies',list);api.emit('reports.updated',{});api.toast('已保存补能记录');
    }
    if(type==='reports.clear' && d && d.confirmed===true) {
      clearedSession=api.byd.telemetry().tripId;
      for(const key of ['reports.trips','reports.supplies'])saveArr(key,[]);
      api.emit('reports.updated',{});api.toast('行程和补能记录已清空');
    }
  }
};
