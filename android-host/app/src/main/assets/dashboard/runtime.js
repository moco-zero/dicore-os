(function () {
  const JSON_parse = JSON.parse;
  const JSON_stringify = JSON.stringify;
  const Object_assign = Object.assign;
  const Object_freeze = Object.freeze;
  const Object_defineProperty = Object.defineProperty;
  const Object_hasOwn = Object.prototype.hasOwnProperty;
  const Function_Ctor = Function;
  const Function_call = Function.prototype.call;
  const Map_Ctor = Map;
  const Map_get = Function_call.bind(Map.prototype.get);
  const Map_set = Function_call.bind(Map.prototype.set);
  const Map_has = Function_call.bind(Map.prototype.has);
  const Map_delete = Function_call.bind(Map.prototype.delete);
  const Map_forEach = Function_call.bind(Map.prototype.forEach);
  const Map_values = Function_call.bind(Map.prototype.values);
  const Map_keys = Function_call.bind(Map.prototype.keys);
  const Set_Ctor = Set;
  const Set_add = Function_call.bind(Set.prototype.add);
  const Set_has = Function_call.bind(Set.prototype.has);
  const Set_delete = Function_call.bind(Set.prototype.delete);
  const Set_forEach = Function_call.bind(Set.prototype.forEach);
  const Promise_Ctor = Promise;
  const Promise_resolve = Promise.resolve.bind(Promise);
  const Array_from = Array.from;
  const Array_isArray = Array.isArray;
  const setTimeout_fn = window.setTimeout.bind(window);
  const clearTimeout_fn = window.clearTimeout.bind(window);
  const setInterval_fn = window.setInterval.bind(window);

  const native = window.CarOSNative;
  try { delete window.CarOSNative; } catch (_) {}
  let bootSession = {};
  try {
    if (native && typeof native.claimRuntimeSession === 'function') {
      bootSession = JSON_parse(native.claimRuntimeSession() || '{}') || {};
    }
  } catch (_) {}
  const runtimeSecret = String(bootSession.runtimeSecret || '');
  const dashboardToken = String(bootSession.dashboardToken || '');
  const unboundDeniedSync = () => Object_freeze({ ok: false, denied: true, forgedCaller: true, error: '需通过已挂载插件上下文 ctx.api 调用' });
  const unboundDeniedAsync = () => Promise_resolve(unboundDeniedSync());
  const listeners = new Map_Ctor();
  const pendingRpc = new Map_Ctor();
  const mountedPlugins = new Map_Ctor();
  const aiTools = new Map_Ctor();
  const cleanups = new Map_Ctor();
  const timers = new Map_Ctor();
  const rpcOwners = new Map_Ctor();
  let currentId = '';
  let rpcSeq = 1;
  let modalDepth = 0;
  let modalOwner = null;

  const THEMED_ICON_SET = new Set_Ctor([
    'btn_setting.png', 'btn_car_setting.png', 'btn_map_img.png', 'btn_byd_home.png',
    'music_logo.png', 'compass_day.png', 'compass_night.png',
    'ac_left_cool.png', 'ac_left_hot.png', 'ac_right_hot.png', 'ac_right_cool.png'
  ]);

  function safeJsonParse(str, fallback) {
    try { return JSON_parse(str); } catch (_) { return fallback; }
  }

  function cloneFrozenMetadata(raw) {
    if (raw === null || raw === undefined) return Object_freeze({});
    try {
      const cloned = JSON_parse(JSON_stringify(raw));
      return cloned && typeof cloned === 'object' ? Object_freeze(cloned) : cloned;
    } catch (_) {
      return Object_freeze({});
    }
  }

  function showToast(msg) {
    const host = document.getElementById('toast-host');
    if (!host) return;
    const el = document.createElement('div');
    el.className = 'toast-item';
    el.textContent = String(msg || '');
    host.appendChild(el);
    setTimeout_fn(() => { try { el.remove(); } catch (_) {} }, 2500);
  }

  function emit(type, data) {
    const set = Map_get(listeners, type);
    if (set) {
      Set_forEach(set, (fn) => {
        try { fn(data); } catch (e) { console.error('[EventErr]', type, e); }
      });
    }
    Map_forEach(mountedPlugins, (entry) => {
      if (entry.instance && typeof entry.instance.onEvent === 'function') {
        try { inOwner(entry.manifest.id, () => entry.instance.onEvent(type, data))(); } catch (e) { console.error('[PluginEventErr]', entry.manifest.id, e); }
      }
    });
  }

  function on(type, fn) {
    if (!Map_has(listeners, type)) Map_set(listeners, type, new Set_Ctor());
    Set_add(Map_get(listeners, type), fn);
    return () => off(type, fn);
  }

  function off(type, fn) {
    const set = Map_get(listeners, type);
    if (set) Set_delete(set, fn);
  }

  function makeRpc(invoker) {
    const owner=currentId;
    if (owner && !Map_has(timers, owner)) Map_set(timers, owner, new Set_Ctor());
    return new Promise_Ctor((resolve, reject) => {
      const reqId = 'rpc_' + (rpcSeq++);
      const timer = setTimeout_fn(() => {
        Map_delete(pendingRpc, reqId);
        Map_delete(rpcOwners, reqId);
        reject(new Error('RPC timeout'));
      }, 65000);
      if (owner) Map_set(rpcOwners, reqId, owner);
      Map_set(pendingRpc, reqId, (res) => {
        clearTimeout_fn(timer);
        Map_delete(rpcOwners, reqId);
        if (res && res.cancelled) reject(new Error('cancelled'));
        else resolve(res);
      });
      try { invoker(reqId); } catch (e) {
        clearTimeout_fn(timer);
        Map_delete(pendingRpc, reqId);
        reject(e);
      }
    });
  }

  Object_defineProperty(window, '__carosEvent', {
    value: function (type, payload) {
      if (type === 'rpc.result' && payload && payload.reqId && Map_has(pendingRpc, payload.reqId)) {
        const fn = Map_get(pendingRpc, payload.reqId);
        Map_delete(pendingRpc, payload.reqId);
        const owner = Map_get(rpcOwners, payload.reqId);
        Map_delete(rpcOwners, payload.reqId);
        if (owner && !Map_has(mountedPlugins, owner)) return;
        fn(payload);
        return;
      }
      emit(type, payload || {});
    },
    writable: false,
    configurable: false,
    enumerable: false
  });

  on('pip.visibility', state => {
    const hole = document.getElementById('pip-hole');
    if (hole) hole.classList.toggle('pip-active', !!state.visible);
  });

  function syncMapHole() {
    const hole = document.getElementById('pip-hole');
    if (!hole || !native) return;
    const r = hole.getBoundingClientRect();
    native.setMapHoleRect(r.left, r.top, r.right, r.bottom);
    const wall = document.getElementById('dashboard-wallpaper');
    if (!wall) return;
    // Trace the inner contour in the reverse direction, retaining the theme's rounded corners.
    const radius = Math.min(parseFloat(getComputedStyle(hole).borderRadius)||0,r.width/2,r.height/2);
    const contour = [];
    for (const [x,y,start] of [[r.left+radius,r.top+radius,270],[r.left+radius,r.bottom-radius,180],
                               [r.right-radius,r.bottom-radius,90],[r.right-radius,r.top+radius,0]]) {
      for (let i=0;i<=8;i++) {
        const angle = (start-i*90/8)*Math.PI/180;
        contour.push((x+radius*Math.cos(angle))+'px '+(y+radius*Math.sin(angle))+'px');
      }
    }
    contour.push(contour[0]);
    wall.style.clipPath='polygon(0 0,100% 0,100% 100%,0 100%,0 0,'+contour.join(',')+',0 0)';
  }

  // -------------------- 原版 12 套主题引擎 (slot 0..11) --------------------
  function getThemesList() {
    return Array_isArray(window.CAROS_THEMES) ? window.CAROS_THEMES : [];
  }

  function getActiveThemeObj() {
    const list = getThemesList();
    const rawSlot = CarOS.kv.get('theme.slot', '5');
    const slotId = Math.max(0, Math.min(list.length - 1, parseInt(rawSlot, 10) || 0));
    return list[slotId] || list[0] || {
      id: 5, name: '北欧森林', wallpaper: '../themes/wp_5.jpg', iconDir: '../themes/t5', darkTheme: false,
      day: { bg: '#111714', cardBg: '#e8eee9', cardBorder: '#d5dfd7', radius: 14, text: '#1c2b23', sub: '#5d7066', accent: '#2d6a4f', green: '#2d6a4f', blue: '#2d6a4f', hot: '#c85a4b', line: '#d5dfd7', navBg: 'rgba(12,16,20,0.95)' },
      night: { bg: '#111714', cardBg: '#141b18', cardBorder: '#26342d', radius: 14, text: '#f1f5f9', sub: '#8ca196', accent: '#52b788', green: '#52b788', blue: '#52b788', hot: '#c85a4b', line: '#26342d', navBg: 'rgba(10,14,20,0.96)' }
    };
  }

  function hexToRgba(hex, alpha) {
    if (!hex || typeof hex !== 'string') return hex;
    if (hex.startsWith('rgba(') || hex.startsWith('rgb(')) return hex;
    const h = hex.replace('#', '').trim();
    if (h.length !== 6) return hex;
    const r = parseInt(h.slice(0, 2), 16);
    const g = parseInt(h.slice(2, 4), 16);
    const b = parseInt(h.slice(4, 6), 16);
    return 'rgba(' + r + ',' + g + ',' + b + ',' + alpha + ')';
  }

  function setDashboardUiConfig(k, v) {
    const keyStr = String(k || '');
    const res = safeJsonParse(
      native && typeof native.setConfigFor === 'function'
        ? native.setConfigFor(dashboardToken, keyStr, String(v == null ? '' : v))
        : '{"ok":false,"denied":true}',
      { ok: false, denied: true }
    );
    if (res && res.ok && keyStr === 'theme_mode') {
      applyThemeFromConfig();
      emit('theme.changed', CarOS.theme.current());
    }
    return res;
  }

  function syncSystemTheme() {
    if(!native || !native.nightMode || CarOS.kv.get('ui.view_mode','manual')!=='follow') return;
    const mode=native.nightMode()?'dark':'light';
    if(CarOS.config.get().theme_mode!==mode) setDashboardUiConfig('theme_mode',mode);
  }
  on('ai.voice_state',event=>{
    if(native && native.voiceConversationActive)
      native.voiceConversationActive(['listening','thinking','speaking'].includes(event && event.state));
  });
  on('ai.overlay_sync',e=>{
    if(native && native.updateFloatingOverlay && e){
      native.updateFloatingOverlay(!!e.chatOpen, String(e.state||'idle'), !!e.phoneMode,
        String(e.transcript||''), String(e.lastUser||''), String(e.lastAssistant||''));
    }
  });
  on('system.appearance',syncSystemTheme);
  on('host.resumed',syncSystemTheme);
  on('kv.changed',e=>{
    if(e.key==='ui.force_land') CarOS.system.nav('orientation');
    if(e.key==='ui.view_mode') syncSystemTheme();
    if(e.key==='ui.anim_on') document.body.classList.toggle('no-motion',e.value==='false');
  });
  function applyThemeFromConfig() {
    const cfg = CarOS.config.get();
    const theme = getActiveThemeObj();
    const isNightMode = cfg.theme_mode === 'dark';
    const isDarkSurface = isNightMode || !!theme.darkTheme;
    const pal = isNightMode ? (theme.night || theme.day) : (theme.day || theme.night);

    document.body.classList.toggle('dark', isDarkSurface);
    const root = document.documentElement;
    root.style.setProperty('--wp-url', "url('" + theme.wallpaper + "')");
    root.style.setProperty('--card-bg', hexToRgba(pal.cardBg, isDarkSurface ? 0.86 : 0.90));
    root.style.setProperty('--card-bg-inner', isDarkSurface ? 'rgba(255,255,255,0.09)' : 'rgba(255,255,255,0.88)');
    root.style.setProperty('--card-border', pal.cardBorder || (isDarkSurface ? 'rgba(255,255,255,0.16)' : 'rgba(255,255,255,0.68)'));
    root.style.setProperty('--text-main', pal.text || (isDarkSurface ? '#f1f5f9' : '#141a24'));
    root.style.setProperty('--text-sub', pal.sub || (isDarkSurface ? '#94a3b8' : '#5c6778'));
    root.style.setProperty('--text-muted', pal.sub || '#6b7280');
    root.style.setProperty('--accent', pal.accent || '#1677ff');
    root.style.setProperty('--green', pal.green || '#10b981');
    root.style.setProperty('--blue', pal.blue || '#1677ff');
    root.style.setProperty('--hot', pal.hot || '#e5484d');
    root.style.setProperty('--line', pal.line || '#dce3ee');
    root.style.setProperty('--radius', Math.max(10, Math.min(20, Number(pal.radius || 14))) + 'px');
    // Shared ink and translucent fills for the dashboard plugins.
    const accent = pal.accent || '#1677ff';
    const rgb = /^#[0-9a-f]{6}$/i.test(accent)
      ? [1,3,5].map(i => parseInt(accent.slice(i,i+2),16)) : [22,119,255];
    const luminance = rgb.map(x => x / 255).map(x => x <= .04045 ? x / 12.92 : Math.pow((x+.055)/1.055,2.4));
    const light = .2126*luminance[0]+.7152*luminance[1]+.0722*luminance[2];
    const mix = isDarkSurface ? .30 : .22;
    const ink = rgb.map(x => Math.round(x*(1-mix)+(isDarkSurface ? 255*mix : 0)));
    root.style.setProperty('--home-ink','rgb('+ink.join(',')+')');
    root.style.setProperty('--home-on',light > .20 ? '#0b1220' : '#fff');
    root.style.setProperty('--home-tint',hexToRgba(accent,isDarkSurface ? .17 : .11));
    root.style.setProperty('--home-glow',hexToRgba(accent,isDarkSurface ? .26 : .20));
    root.style.setProperty('--home-paper',pal.cardBg);
    root.style.setProperty('--home-edge',isDarkSurface ? 'rgba(255,255,255,.12)' : 'rgba(32,49,72,.11)');
    root.style.setProperty('--home-shine',isDarkSurface ? 'rgba(255,255,255,.045)' : 'rgba(255,255,255,.64)');
    root.style.setProperty('--nav-bg', isDarkSurface ? 'rgba(10,14,20,0.95)' : (pal.navBg || 'rgba(12,16,22,0.94)'));

    const themePayload = {
      id: theme.id,
      name: theme.name,
      dark: isDarkSurface,
      nightMode: isNightMode,
      palette: pal,
      iconDir: theme.iconDir
    };
    emit('theme.changed', themePayload);
    try {
      if (native && typeof native.setStudioTheme === 'function') native.setStudioTheme(JSON_stringify(themePayload));
    } catch (_) {}
  }

  function applyVirtualNavBarFromKv() {
    const enabled = CarOS.kv.get('ui.virtual_navbar', '1') !== '0';
    const stage = document.getElementById('root-stage');
    if (stage) stage.classList.toggle('no-vbar', !enabled);
    if (native && typeof native.setImmersiveNavHidden === 'function') {
      native.setImmersiveNavHidden(enabled);
    }
    setTimeout_fn(syncMapHole, 80);
  }

  function setModalOpen(open) {
    const owner=currentId;
    if (open) {
      if (modalDepth===0) { modalOwner=owner; modalDepth=1; }
      else if (owner && modalOwner===owner) modalDepth++;
    } else if (modalDepth>0) {
      if (!owner || owner===modalOwner) { modalDepth=0; modalOwner=null; }
    }
    if (native) native.setMapPassThrough(modalDepth === 0);
  }

  const mapApps = {'com.baidu.BaiduMap':'baidu','com.baidu.naviauto':'baidu','com.autonavi.amapauto':'amap'};
  let appsCache = null;
  let appsCacheAt = 0;
  const categoryRules = {
    music: /音乐|汽水|酷狗|酷我|网易云|spotify|(?:^|\.)(?:music|qqmusic|kugou|kuwo|cloudmusic)(?:\.|$)/i,
    weather: /天气|气象|weather/i,
    radio: /电台|收音机|广播|喜马拉雅|蜻蜓FM|radio|ximalaya|qingting/i
  };
  function categoryApps(kind) {
    return CarOS.listApps('').filter(a => {
      if (!a || !a.pkg) return false;
      if (kind === 'nav') return !!mapApps[a.pkg];
      return Function_call.call(Object_hasOwn, categoryRules, kind) &&
        !mapApps[a.pkg] && categoryRules[kind].test((a.name || '')+' '+a.pkg);
    }).map(a => ({pkg:a.pkg,name:a.name||a.pkg,label:a.name||a.pkg,icon:a.icon||''}));
  }
  function chooseApp(kind,pkg) {
    if (!categoryApps(kind).some(a => a.pkg === pkg)) return false;
    CarOS.kv.set('apps.default.'+kind,pkg);
    if (kind === 'nav') setDashboardUiConfig('nav_map',mapApps[pkg]);
    return true;
  }
  function preferredApp(kind) {
    const list=categoryApps(kind), saved=CarOS.kv.get('apps.default.'+kind,'');
    const type=kind==='nav' ? (CarOS.config.get().nav_map || 'baidu') : '';
    const valid=list.filter(a=>!type || mapApps[a.pkg]===type);
    if (valid.some(a=>a.pkg===saved)) return saved;
    if (type==='baidu' && valid.some(a=>a.pkg==='com.baidu.naviauto')) return 'com.baidu.naviauto';
    return (valid[0]||list[0]||{}).pkg || '';
  }
  function openCategory(kind) {
    const pkg=preferredApp(kind);
    if (!pkg) return false;
    if (kind==='nav') return !!CarOS.pip.open(mapApps[pkg]).ok;
    return CarOS.launchApp(pkg);
  }
  const CarOS = {
    on, off, emit, toast: showToast,
    setModalOpen,
    applyTheme: applyThemeFromConfig,
    syncMapHole,
    getCard1Rect: () => {
      const el = document.getElementById('slot-bottom-1');
      return el ? el.getBoundingClientRect() : { left: 9, top: 456, width: 209, height: 108 };
    },
    getTopBarRect: () => {
      const el = document.getElementById('slot-top-bar');
      return el ? el.getBoundingClientRect() : { left: 9, top: 3, width: 1079, height: 32 };
    },
    theme: {
      list: getThemesList,
      current: () => {
        const cfg = CarOS.config.get();
        const t = getActiveThemeObj();
        const nightMode = cfg.theme_mode === 'dark';
        return {
          id: t.id, name: t.name, dark: nightMode || !!t.darkTheme, nightMode,
          wallpaper: t.wallpaper, preview: t.preview, iconDir: t.iconDir,
          palette: nightMode ? (t.night || t.day) : (t.day || t.night)
        };
      },
      set: (slotIdOrName) => {
        const list = getThemesList();
        let target = null;
        if (typeof slotIdOrName === 'number' || /^\d+$/.test(String(slotIdOrName))) {
          const idx = parseInt(String(slotIdOrName), 10);
          target = list.find((t) => t.id === idx);
        } else {
          const kw = String(slotIdOrName || '').toLowerCase();
          target = list.find((t) => t.name.toLowerCase().includes(kw) || t.slug.toLowerCase().includes(kw));
        }
        if (!target) return null;
        CarOS.kv.set('theme.slot', String(target.id));
        return target;
      },
      icon: (fileName) => {
        const t = getActiveThemeObj();
        if (Set_has(THEMED_ICON_SET, fileName) && t && t.iconDir) {
          return t.iconDir + '/' + fileName;
        }
        return '../icons/' + fileName;
      }
    },
    system: {
      categoryApps, chooseApp, preferredApp, openCategory,
      oemVoice: text => safeJsonParse(native && native.oemVoice ? native.oemVoice(String(text || '')) : '{}', {handled:false}),
      learn: active => native && native.learnButton(!!active),
      nav: (action) => native && native.performSystemNav && native.performSystemNav(action),
      setVirtualNavBar: (enabled) => {
        CarOS.kv.set('ui.virtual_navbar', enabled ? '1' : '0');
        applyVirtualNavBarFromKv();
      },
      isVirtualNavBarEnabled: () => CarOS.kv.get('ui.virtual_navbar', '1') !== '0',
      status: () => safeJsonParse(native && native.getSystemStatus ? native.getSystemStatus() : '{}', {}),
      openPage: (page) => native && native.openSystemPage ? !!native.openSystemPage(page) : false,
      oneClickAuthorize: unboundDeniedAsync,
      toggleAdb: unboundDeniedAsync,
      collectLogs: unboundDeniedAsync,
      rebootApp: () => native && native.rebootApp && native.rebootApp()
    },
    config: {
      get: () => safeJsonParse(native ? native.getConfig() : '{}', {}),
      set: unboundDeniedSync,
      saveAiApi: unboundDeniedAsync,
      fetchLlmModels: unboundDeniedAsync
    },
    kv: {
      get: (k, def) => native ? native.getKv(String(k), def == null ? '' : String(def)) : (def || ''),
      set: (k, v) => {
        if (native) native.setKv(String(k), v == null ? '' : String(v));
        if (k === 'theme.slot') applyThemeFromConfig();
        const ev={key:String(k),value:v == null ? '' : String(v)};setTimeout_fn(()=>emit('kv.changed',ev),0);
      }
    },
    byd: {
      capabilities: () => safeJsonParse(native && native.bydCapabilities ? native.bydCapabilities() : '{}', {}),
      telemetry: () => safeJsonParse(native ? native.bydTelemetry() : '{}', {}),
      action: unboundDeniedSync,
      read: unboundDeniedSync,
      write: unboundDeniedSync,
      writeArray: unboundDeniedSync,
      searchFids: (kw, limit) => safeJsonParse(native ? native.bydSearchFids(kw || '', limit || 50) : '[]', [])
    },
    privilege: {
      status: () => safeJsonParse(native && native.privilegeStatus ? native.privilegeStatus('__dashboard__') : '{}', { ok: false }),
      matrix: unboundDeniedSync,
      setPermission: unboundDeniedSync,
      getProp: unboundDeniedSync,
      queryProvider: unboundDeniedAsync,
      getSetting: unboundDeniedAsync,
      putSetting: unboundDeniedAsync,
      keyEvent: unboundDeniedAsync,
      exec: unboundDeniedAsync
    },
    music: {
      state: () => safeJsonParse(native ? native.musicState() : '{}', {}),
      play: (q, artist, mode) => safeJsonParse(native ? native.musicPlay(q || '', artist || '', mode || 'search') : '{"ok":false}', { ok: false }),
      control: (cmd) => native && native.musicControl(cmd || 'play_pause'),
      volume: stream => native ? native.mediaVolume(stream) : -1,
      setVolume: (stream, vol) => native ? native.setVolume(Number(stream), Number(vol)) : -1
    },
    pip: {
      open: (mapType) => {
        const r = safeJsonParse(native ? native.pipOpen(mapType || 'baidu') : '{"ok":false}', { ok: false });
        return r;
      },
      openApp: pkg => safeJsonParse(native && native.pipOpenApp ? native.pipOpenApp(String(pkg)) : '{}', {ok:false}),
      navigate: (dest, lat, lng, mapType) => {
        const r = safeJsonParse(native ? native.pipNavigate(dest || '', Number(lat || 0), Number(lng || 0), mapType || 'baidu') : '{"ok":false}', { ok: false });
        return r;
      },
      stop: (mapType) => safeJsonParse(native && native.pipStop ? native.pipStop(mapType || 'baidu') : '{"ok":false,"needOemFallback":true}', { ok: false, needOemFallback: true }),
      location: () => makeRpc((id) => {
        if (!native || typeof native.pipLocationAsync !== 'function') throw new Error('当前宿主不支持实时定位接口');
        native.pipLocationAsync(id);
      }),
      searchPoi: (kw, city) => makeRpc((id) => native.pipSearchPoiAsync(id, kw || '', city || ''))
    },
    speech: {
      cue: open => native && (native.assistantCue ? native.assistantCue(!!open) : native.speechChime(!!open)),
      conversationActive: active => native && native.voiceConversationActive && native.voiceConversationActive(!!active),
      startAsr: (tag, duck, chime) => native && native.speechStartAsr(tag || 'default', !!duck, !!chime),
      stopAsr: (submit) => native && native.speechStopAsr(!!submit),
      speak: (text, speaker, releaseDuck) => native && native.speechSpeak(text || '', speaker || '', releaseDuck !== false),
      stopTts: () => native && native.speechStopTts(),
      chime: (open) => native && native.speechChime(!!open)
    },
    llmChat: unboundDeniedAsync,
    webSearch: unboundDeniedAsync,
    httpFetch: unboundDeniedAsync,
    shellExec: unboundDeniedAsync,
    listApps: (kw) => {
      const key = String(kw || '');
      const now = Date.now();
      const fresh = appsCache && (now - appsCacheAt) < 30000;
      if (!fresh) {
        const all = safeJsonParse(native ? native.listApps('') : '[]', []);
        appsCache = Array_isArray(all) ? all : [];
        appsCacheAt = now;
      }
      if (!key) return appsCache.slice();
      const q = key.toLowerCase();
      return appsCache.filter(a => a && (
        String(a.name || '').toLowerCase().indexOf(q) >= 0 ||
        String(a.pkg || '').toLowerCase().indexOf(q) >= 0
      ));
    },
    launchApp: (nameOrPkg) => native ? !!native.launchApp(nameOrPkg) : false,
    getLocation: () => safeJsonParse(native ? native.getLocation() : '{}', {}),
    plugins: {
      list: () => safeJsonParse(native ? native.pluginsList() : '[]', []),
      readFile: (id, file) => native ? native.pluginRead(id, file || 'plugin.js') : '',
      readFileAsync: (id, file) => new Promise_Ctor((resolve,reject)=> { const reqId='file_'+(++rpcSeq); const timer=setTimeout_fn(()=>{ Map_delete(pendingRpc, reqId); reject(new Error('读取超时')); },65000); Map_set(pendingRpc, reqId, (res)=>{clearTimeout_fn(timer); if(res&&res.ok)resolve(res);else reject(new Error(res&&res.error||'无法读取插件'));}); native.readPluginAsync(reqId,id,file||'plugin.js'); }),
      writeFileAsync: unboundDeniedAsync,
      writeFile: unboundDeniedSync,
      create: unboundDeniedSync,
      setEnabled: unboundDeniedSync,
      rollback: unboundDeniedSync,
      resetBuiltin: unboundDeniedSync,
      remove: unboundDeniedSync,
      installZipUrl: unboundDeniedAsync,
      invokeDex: (id, cls, method, arg) => safeJsonParse(native ? native.pluginInvokeDex(id, cls, method || 'run', arg || '') : '{"ok":false}', { ok: false }),
      hotReload: unboundDeniedSync,
      hotReloadAsync: unboundDeniedAsync,
      reloadAll: unboundDeniedSync
    },
    studio: Object_freeze({open: () => native && native.openStudio()}),
    getAiTools: () => Object_freeze(
      Array_from(Map_values(aiTools)).map((entry) => Object_freeze({
        name: entry.name,
        description: entry.description,
        parameters: cloneFrozenMetadata(entry.parameters),
        pluginId: entry.pluginId
      }))
    ),
    invokeAiTool: unboundDeniedAsync
  };
  CarOS.settingsUI = Object_freeze({
    open: detail => emit('ui.openSettings', detail || {}),
    close: () => emit('host.settings.close', {})
  });
  Object_freeze(CarOS.theme);
  Object_freeze(CarOS.system);
  Object_freeze(CarOS.config);
  Object_freeze(CarOS.kv);
  Object_freeze(CarOS.byd);
  Object_freeze(CarOS.privilege);
  Object_freeze(CarOS.music);
  Object_freeze(CarOS.pip);
  Object_freeze(CarOS.speech);
  Object_freeze(CarOS.plugins);
  Object_freeze(CarOS);
  Object_defineProperty(window, 'CarOS', { value: CarOS, writable: false, configurable: false });
  // Older, customized settings plugins can still launch the native window.
  Object_defineProperty(window, '__carosHostStudio', {
    value: Object_freeze({show: CarOS.studio.open}),
    writable: false,
    configurable: false
  });
  Object_defineProperty(window, 'CarOSStudio', {
    value: CarOS.studio,
    writable: false,
    configurable: false
  });

  const publicApi = Object_assign({}, CarOS);
  publicApi.on = (type, fn) => {
    const owner=currentId;
    const wrapped = (data) => {
      if (owner && !Map_has(mountedPlugins, owner)) return;
      try { fn(data); } catch (e) { console.error('[PluginEventErr]', owner, type, e); }
    };
    const dispose=on(type,wrapped);
    if (owner) { if (!Map_has(cleanups, owner)) Map_set(cleanups, owner, []); Map_get(cleanups, owner).push(dispose); }
    return dispose;
  };
  publicApi.setTimeout = (fn, ms) => {
    const owner=currentId;
    const cb=inOwner(owner,fn);
    const timer=setTimeout_fn(()=>{ if (!owner || Map_has(mountedPlugins, owner)) cb(); },ms);
    if (owner) { if (!Map_has(timers, owner)) Map_set(timers, owner, new Set_Ctor()); Set_add(Map_get(timers, owner), timer); }
    return timer;
  };

  Object_defineProperty(publicApi, 'api', { get: function () { return publicApi; }, enumerable: false });
  function createScopedByd(contextToken) {
    return Object_freeze({
      capabilities: CarOS.byd.capabilities,
      telemetry: CarOS.byd.telemetry,
      searchFids: CarOS.byd.searchFids,
      action: (act, params) => safeJsonParse(native && native.bydActionFor ? native.bydActionFor(contextToken, act, JSON_stringify(params || {})) : '{"ok":false}', { ok: false }),
      read: (dev, fid, kind) => safeJsonParse(native && native.bydReadFor ? native.bydReadFor(contextToken, dev, String(fid), kind || 'auto') : '{"ok":false}', { ok: false }),
      write: (dev, fid, val) => safeJsonParse(native && native.bydWriteFor ? native.bydWriteFor(contextToken, dev, String(fid), Number(val)) : '{"ok":false}', { ok: false }),
      writeArray: (dev, fids, vals) => safeJsonParse(native && native.bydWriteArrayFor ? native.bydWriteArrayFor(contextToken, dev, JSON_stringify(fids || []), JSON_stringify(vals || [])) : '{"ok":false}', { ok: false })
    });
  }
  function createScopedPrivilege(contextToken) {
    return Object_freeze({
      status: () => safeJsonParse(native && native.privilegeStatus ? native.privilegeStatus(contextToken) : '{}', { ok: false }),
      matrix: () => safeJsonParse(native && native.privilegeMatrix ? native.privilegeMatrix(contextToken) : '{"ok":false}', { ok: false }),
      setPermission: (targetId, perm, mode) => safeJsonParse(native && native.setPluginPermission ? native.setPluginPermission(contextToken, String(targetId || ''), String(perm || ''), String(mode || 'default')) : '{"ok":false}', { ok: false }),
      getProp: (key) => safeJsonParse(native && native.sysGetProp ? native.sysGetProp(contextToken, String(key || '')) : '{"ok":false}', { ok: false }),
      queryProvider: (uri, projection, selection, limit) => makeRpc((reqId) => native.sysQueryProviderAsync(reqId, contextToken, String(uri || ''), JSON_stringify(projection || []), String(selection || ''), Number(limit || 60))),
      getSetting: (ns, key) => makeRpc((reqId) => native.sysSettingAsync(reqId, contextToken, 'get', String(ns || 'system'), String(key || ''), '')),
      putSetting: (ns, key, val) => makeRpc((reqId) => native.sysSettingAsync(reqId, contextToken, 'put', String(ns || 'system'), String(key || ''), String(val == null ? '' : val))),
      keyEvent: (keycode) => makeRpc((reqId) => native.sysKeyEventAsync(reqId, contextToken, Number(keycode))),
      exec: (cmd, timeoutMs) => makeRpc((reqId) => native.shellExecForAsync(reqId, contextToken, String(cmd || ''), true, Number(timeoutMs || 15000)))
    });
  }
  function createScopedSystem(contextToken) {
    return Object_freeze(Object_assign({}, CarOS.system, {
      oneClickAuthorize: () => makeRpc((reqId) => native.oneClickAuthorizeForAsync(reqId, contextToken)),
      toggleAdb: (enable) => makeRpc((reqId) => native.toggleAdbForAsync(reqId, contextToken, !!enable)),
      collectLogs: () => makeRpc((reqId) => native.collectLogsForAsync(reqId, contextToken))
    }));
  }
  function createScopedConfig(contextToken) {
    return Object_freeze(Object_assign({}, CarOS.config, {
      set: (k, v) => {
        const keyStr = String(k || '');
        const valStr = String(v == null ? '' : v);
        const res = safeJsonParse(
          native && typeof native.setConfigFor === 'function'
            ? native.setConfigFor(contextToken, keyStr, valStr)
            : '{"ok":false,"denied":true}',
          { ok: false, denied: true }
        );
        if (res && res.ok) {
          if (keyStr === 'wake_word') emit('voice.name', { name: v });
          if (keyStr === 'theme_mode') { applyThemeFromConfig(); emit('theme.changed', CarOS.theme.current()); }
        }
        return res;
      },
      saveAiApi: (payload) => makeRpc((reqId) => {
        if (!native || typeof native.saveAiApiSettingsForAsync !== 'function') throw new Error('当前宿主不支持 API 验证保存');
        native.saveAiApiSettingsForAsync(reqId, contextToken, JSON_stringify(payload || {}));
      }),
      fetchLlmModels: (payload) => makeRpc((reqId) => {
        if (!native || typeof native.fetchLlmModelsForAsync !== 'function') throw new Error('当前宿主不支持线上模型检测');
        native.fetchLlmModelsForAsync(reqId, contextToken, JSON_stringify(payload || {}));
      })
    }));
  }
  function reloadScopedPlugin(contextToken, callerPluginId, targetId) {
    const target = String(targetId || callerPluginId);
    const auth = safeJsonParse(
      native && typeof native.authorizePluginHotReload === 'function'
        ? native.authorizePluginHotReload(contextToken, target)
        : '{"ok":false,"denied":true}',
      { ok: false, denied: true }
    );
    if (!auth || !auth.ok) return auth || unboundDeniedSync();
    return hotReloadPlugin(target);
  }
  function reloadAllScopedPlugins(contextToken) {
    const auth = safeJsonParse(
      native && typeof native.authorizePluginHotReload === 'function'
        ? native.authorizePluginHotReload(contextToken, '*')
        : '{"ok":false,"denied":true}',
      { ok: false, denied: true }
    );
    if (!auth || !auth.ok) return auth || unboundDeniedSync();
    bootAllPlugins();
    return { ok: true };
  }
  function createScopedPlugins(contextToken, pluginId, priv) {
    return Object_freeze(Object_assign({}, CarOS.plugins, {
      writeFileAsync: (id, file, content) => makeRpc((reqId) => native.writePluginForAsync(reqId, contextToken, String(id || ''), file || 'plugin.js', content || '')).then(x => x && x.data || x),
      writeFile: (id, file, content) => safeJsonParse(native && native.pluginWriteFor ? native.pluginWriteFor(contextToken, String(id || ''), file || 'plugin.js', content || '') : '{"ok":false}', { ok: false }),
      create: (spec) => safeJsonParse(native && native.pluginCreateFor ? native.pluginCreateFor(contextToken, JSON_stringify(spec || {})) : '{"ok":false}', { ok: false }),
      setEnabled: (id, en) => safeJsonParse(native && native.pluginSetEnabledFor ? native.pluginSetEnabledFor(contextToken, String(id || ''), !!en) : '{"ok":false}', { ok: false }),
      rollback: (id) => safeJsonParse(native && native.pluginRollbackFor ? native.pluginRollbackFor(contextToken, String(id || '')) : '{"ok":false}', { ok: false }),
      resetBuiltin: (id) => safeJsonParse(native && native.pluginResetBuiltinFor ? native.pluginResetBuiltinFor(contextToken, String(id || '')) : '{"ok":false}', { ok: false }),
      remove: (id) => safeJsonParse(native && native.pluginDeleteFor ? native.pluginDeleteFor(contextToken, String(id || '')) : '{"ok":false}', { ok: false }),
      installZipUrl: (url) => makeRpc((reqId) => native.pluginInstallZipUrlForAsync(reqId, contextToken, String(url || ''))),
      hotReload: (id) => reloadScopedPlugin(contextToken, pluginId, id),
      hotReloadAsync: (id) => Promise_resolve(reloadScopedPlugin(contextToken, pluginId, id)),
      reloadAll: () => reloadAllScopedPlugins(contextToken),
      permissions: (targetId) => safeJsonParse(native && native.privilegeStatus ? native.privilegeStatus(String(targetId || pluginId)) : '{}', { ok: false }),
      matrix: priv.matrix,
      setPermission: priv.setPermission
    }));
  }
  function createScopedInvokeAiTool(contextToken) {
    return async (name, args) => {
      const toolName = String(name || '');
      const t = Map_get(aiTools, toolName);
      if (!t) return { ok: false, error: '未知插件工具: ' + toolName };
      const auth = safeJsonParse(
        native && typeof native.authorizeAiToolInvocation === 'function'
          ? native.authorizeAiToolInvocation(contextToken, String(t.pluginId || ''))
          : '{"ok":false,"denied":true}',
        { ok: false, denied: true }
      );
      if (!auth || !auth.ok) {
        return auth || { ok: false, denied: true, error: '插件无权调用该 AI 工具' };
      }
      return await t.handler(args || {});
    };
  }
  function bindApi(api, contextToken, pluginId) {
    const tok = String(contextToken || '');
    const pid = String(pluginId || '');
    const scopedPriv = createScopedPrivilege(tok);
    const scopedByd = createScopedByd(tok);
    const scopedSystem = createScopedSystem(tok);
    const scopedConfig = createScopedConfig(tok);
    const scopedPlugins = createScopedPlugins(tok, pid, scopedPriv);
    const scopedInvokeAiTool = createScopedInvokeAiTool(tok);
    const scopedLlmChat = (bodyObj) => makeRpc((reqId) => native.llmChatForAsync(reqId, tok, JSON_stringify(bodyObj || {})));
    const scopedWebSearch = (q) => makeRpc((reqId) => native.webSearchForAsync(reqId, tok, String(q || '')));
    const scopedHttpFetch = (url, method, headers, body) => makeRpc((reqId) => {
      const m = method || 'GET';
      const h = JSON_stringify(headers || {});
      const b = body || '';
      native.httpFetchForAsync(reqId, tok, String(url || ''), m, h, b);
    });
    const scopedShell = (cmd, useShizuku, timeoutMs) => makeRpc((reqId) => {
      native.shellExecForAsync(reqId, tok, String(cmd || ''), !!useShizuku, Number(timeoutMs || 15000));
    });
    Object_assign(api, {emit, applyTheme:applyThemeFromConfig, syncMapHole,
      getCard1Rect:CarOS.getCard1Rect, getTopBarRect:CarOS.getTopBarRect, theme:CarOS.theme,
      system:scopedSystem, config:scopedConfig, kv:CarOS.kv, byd:scopedByd, privilege:scopedPriv,
      music:CarOS.music, pip:CarOS.pip, speech:CarOS.speech, llmChat:scopedLlmChat,
      webSearch:scopedWebSearch, httpFetch:scopedHttpFetch, shellExec:scopedShell,
      listApps:CarOS.listApps, launchApp:CarOS.launchApp, getLocation:CarOS.getLocation,
      plugins:scopedPlugins, studio:CarOS.studio, getAiTools:CarOS.getAiTools, invokeAiTool:scopedInvokeAiTool});
    Object_defineProperty(api, 'api', { value: api, enumerable: false, writable: false, configurable: false });
    return Object_freeze(api);
  }
  function getSlotContainer(slot) {
    const map = {
      'top-bar': 'slot-top-bar',
      'right-top': 'slot-right-top',
      'right-music': 'slot-right-music',
      'bottom-1': 'slot-bottom-1',
      'bottom-2': 'slot-bottom-2',
      'bottom-3': 'slot-bottom-3',
      'bottom-4': 'slot-bottom-4',
      'bottom-5': 'slot-bottom-5',
      'bottom-bar': 'slot-bottom-bar',
      'extra-cards': 'slot-extra-cards',
      'overlay': 'slot-overlay'
    };
    const domId = map[slot];
    return domId ? document.getElementById(domId) : null;
  }

  function unmountPlugin(id) {
    if (native && typeof native.revokePluginContext === 'function') {
      try { native.revokePluginContext(runtimeSecret, id); } catch (_) {}
    }
    for (const stop of Map_get(cleanups, id) || []) { try { stop(); } catch(_) {} }
    Map_delete(cleanups, id);
    const pluginTimers = Map_get(timers, id);
    if (pluginTimers) {
      Set_forEach(pluginTimers, (timer) => clearTimeout_fn(timer));
    }
    Map_delete(timers, id);
    Map_forEach(rpcOwners, (owner, reqId) => {
      if (owner !== id) return;
      const fn = Map_get(pendingRpc, reqId);
      Map_delete(pendingRpc, reqId);
      Map_delete(rpcOwners, reqId);
      if (fn) fn({ok:false,error:'插件已卸载',cancelled:true});
    });
    const prev = Map_get(mountedPlugins, id);
    if (modalOwner === id) { modalDepth=0; modalOwner=null; if(native) native.setMapPassThrough(true); }
    if (!prev) return;
    try {
      if (prev.instance && typeof prev.instance.unmount === 'function') prev.instance.unmount();
    } catch (e) { console.error('[UnmountErr]', id, e); }
    for (const stop of Map_get(cleanups, id) || []) { try { stop(); } catch(_) {} }
    Map_delete(cleanups, id);
    if (prev.rootEl && prev.rootEl.parentNode) prev.rootEl.parentNode.removeChild(prev.rootEl);
    if (prev.styleEl && prev.styleEl.parentNode) prev.styleEl.parentNode.removeChild(prev.styleEl);
    (prev.tools || []).forEach((tn) => Map_delete(aiTools, tn));
    Map_delete(mountedPlugins, id);
  }

  function inOwner(id,fn){
    return function(){
      const previous=currentId;
      currentId=id;
      try{return fn.apply(null,arguments);}
      catch(e){if(id)console.error('[PluginError]',id,e);throw e;}
      finally{currentId=previous;}
    };
  }
  // Keep the native map permission dialog accessible with older settings plugins.
  // Only add a control to the rendered page. Never rewrite a customized plugin.
  function mountMapSettings(root) {
    if (!native || !native.configureMapLink || !root) return;
    const sync = () => {
      if (root.querySelector('#b-map-link')) return;
      const toggle = root.querySelector('#f-autopip');
      if (!toggle) return;
      const anchor = toggle.closest('.paired') || toggle.closest('.set-row');
      if (!anchor) return;
      const row = document.createElement('div');
      row.className = 'set-row';
      row.style.borderTop = '1px solid var(--s-edge)';
      const title = document.createElement('span');
      title.textContent = '地图画中画 · 本机调试';
      const button = document.createElement('button');
      button.id = 'b-map-link';
      button.className = 'act-btn';
      button.textContent = '连接与授权';
      button.onclick = () => native.configureMapLink(CarOS.config.get().nav_map || 'baidu');
      row.appendChild(title);
      row.appendChild(button);
      anchor.insertAdjacentElement('afterend', row);
    };
    const observer = new MutationObserver(sync);
    observer.observe(root, {childList:true});
    sync();
    return () => observer.disconnect();
  }

  function mountFor(manifest,allowAutoRollback){
    const id=manifest.id;
    unmountPlugin(id);
    if(manifest.enabled===false)return {ok:true,id,skipped:true};
    let styleEl=null,rootEl=null;
    try{
      const code=CarOS.plugins.readFile(id,manifest.entry||'plugin.js');
      const css=manifest.style ? CarOS.plugins.readFile(id,manifest.style) : '';
      if(!code.trim()) throw new Error('插件入口为空');
      const bindRes=safeJsonParse(native && typeof native.bindPluginContext==='function' ? native.bindPluginContext(runtimeSecret,id) : '{}',{ok:false});
      if(!bindRes || !bindRes.ok || !Function_call.call(Object_hasOwn, bindRes, 'contextToken') || !bindRes.contextToken) {
        throw new Error((bindRes && bindRes.error) || '宿主插件上下文句柄签发失败');
      }
      const pluginToken=String(bindRes.contextToken);
      const factory=new Function_Ctor('ctx',code);
      const slotParent=getSlotContainer(manifest.slot);
      if(slotParent){
        rootEl=document.createElement('div');rootEl.setAttribute('data-plugin-root',id);
        rootEl.style.width='100%';rootEl.style.height='100%';
        if(manifest.slot==='extra-cards'||manifest.slot==='overlay'){rootEl.style.width='auto';rootEl.style.height='auto';}
        slotParent.appendChild(rootEl);
      }
      if(css&&css.trim()){styleEl=document.createElement('style');styleEl.setAttribute('data-plugin-id',id);styleEl.textContent=css;document.head.appendChild(styleEl);}
      const registeredTools=[];
      const scopedApi=bindApi(Object_assign({},publicApi,{
        registerAiTool:(name,description,parameters,handler)=>{
          const toolName = String(name || '').trim();
          if (!toolName || typeof handler !== 'function') return false;
          const existing = Map_get(aiTools, toolName);
          if (existing && existing.pluginId !== id) return false;
          Map_set(aiTools, toolName, {
            name: toolName,
            description: String(description || ''),
            parameters: cloneFrozenMetadata(parameters),
            handler: inOwner(id, handler),
            pluginId: id
          });
          registeredTools.push(toolName);
          return true;
        }
      }), pluginToken, id);
      const ctx=Object_freeze({id,manifest:cloneFrozenMetadata(manifest),el:rootEl,element:rootEl,api:scopedApi});
      const instance=factory(ctx)||{};
      if(typeof instance.mount==='function')instance.mount(ctx);
      if (id === 'core-settings-studio') {
        const dispose = mountMapSettings(rootEl);
        if (dispose) {
          if (!Map_has(cleanups, id)) Map_set(cleanups, id, []);
          Map_get(cleanups, id).push(dispose);
        }
      }
      Map_set(mountedPlugins, id, {manifest,instance,rootEl,styleEl,tools:registeredTools});
      if(native && native.reportPluginDiagnostics) native.reportPluginDiagnostics(id,'mounted',true,'');
      return {ok:true,id};
    }catch(err){
      if (native && typeof native.revokePluginContext === 'function') {
        try { native.revokePluginContext(runtimeSecret, id); } catch (_) {}
      }
      console.error('[MountErr]',id,err);
      if(native && native.reportPluginDiagnostics) native.reportPluginDiagnostics(id,'mount',false,String(err&&err.message||err));
      for(const stop of Map_get(cleanups, id)||[]){try{stop();}catch(_){}}
      Map_delete(cleanups, id);
      if(rootEl&&rootEl.parentNode)rootEl.parentNode.removeChild(rootEl);
      if(styleEl&&styleEl.parentNode)styleEl.parentNode.removeChild(styleEl);
      Map_forEach(aiTools, (entry, name) => {
        if (entry && entry.pluginId === id) Map_delete(aiTools, name);
      });
      if(allowAutoRollback){
        const rb=safeJsonParse(native && typeof native.hostRollbackPluginOnMountError==='function' ? native.hostRollbackPluginOnMountError(runtimeSecret,id) : '{"ok":false}',{ok:false});
        if(rb&&rb.ok){
          const refreshed=CarOS.plugins.list().find(p=>p.id===id);
          const restored=refreshed && mountFor(refreshed,false);
          return {ok:false,id,error:String(err),rolledBack:!!(restored && restored.ok)};
        }
      }
      return {ok:false,id,error:String(err&&err.stack||err)};
    }
  }

  function hotReloadPlugin(id) {
    const list = CarOS.plugins.list();
    const manifest = list.find((p) => p.id === id);
    if (!manifest) {
      unmountPlugin(id);
      emit('plugins.changed', { id, action: 'removed' });
      return { ok: true, id, removed: true };
    }
    const r=inOwner(id,()=>mountFor(manifest,true))();
    if (!r.ok) showToast((r.rolledBack?'已回滚：':'重载失败：')+r.error);
    if (r.ok) showToast((r.skipped?'已停用：':'热重载生效：') + (manifest.name || id));
    emit('plugins.changed', { id, action: 'reloaded', ok: r.ok });
    return r;
  }

  Object_defineProperty(window, '__carosHotReload', {
    value: function (id, hostSecret) {
      if (!runtimeSecret || String(hostSecret || '') !== runtimeSecret) {
        return Object_freeze({ ok: false, denied: true, forgedCaller: true, error: '拒绝未授权的全局热重载调用' });
      }
      return hotReloadPlugin(String(id || ''));
    },
    writable: false,
    configurable: false,
    enumerable: false
  });
  function bootAllPlugins() {
    if (modalDepth > 0) { modalOwner = currentId; setModalOpen(false); }
    Array_from(Map_keys(mountedPlugins)).forEach((id) => unmountPlugin(id));
    const list = CarOS.plugins.list();
    list.forEach(m => inOwner(m.id, () => mountFor(m, false))());
    emit('plugins.ready', { count: list.length });
  }
  window.addEventListener('DOMContentLoaded', () => {
    console.log('[CarOSBoot] DOM ready');
    const style=document.createElement('style');
    style.textContent='body.no-motion *,body.no-motion *::before,body.no-motion *::after{animation:none!important;transition:none!important}';
    document.head.appendChild(style);
    document.body.classList.toggle('no-motion',CarOS.kv.get('ui.anim_on','true')==='false');
    syncSystemTheme();
    applyVirtualNavBarFromKv();
    applyThemeFromConfig();
    console.log('[CarOSBoot] theme ready');
    // The host owns startup, even if the voice plugin is disabled or hot-reloaded.
    window.__carosPipAutoBooted = true;
    bootAllPlugins();
    if (CarOS.kv.get('nav.auto_pip', 'true') === 'true') {
      const openMap = (retry) => {
        if(CarOS.kv.get('nav.auto_pip','true')!=='true') return;
        const preferred=preferredApp('nav');
        if(!preferred)return;
        const type=mapApps[preferred];
        if(type!==CarOS.config.get().nav_map)setDashboardUiConfig('nav_map',type);
        const r=CarOS.pip.open(type);
        if(!retry && r && !r.ok && /尚未就绪/.test(r.error||''))setTimeout_fn(()=>openMap(true),2500);
      };
      setTimeout_fn(openMap, 3000);
    }
    window.addEventListener('resize', syncMapHole);
    setTimeout_fn(syncMapHole, 120);
    setTimeout_fn(syncMapHole, 600);
    setInterval_fn(() => emit('clock.tick', { now: Date.now() }), 1000);
  });
})();
