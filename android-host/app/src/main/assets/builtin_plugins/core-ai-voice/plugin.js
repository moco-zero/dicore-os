let turn=0;
let chatOpen = false;
let phoneMode = false;
let listening = false;
let thinking = false;
let speaking = false;
let chatHistory = [];
let phoneHistory = [];
let pendingCandidates = [];
let bootTimers = [];
let navSession = null;
let navSearchSeq = 0;
let navStateSeq = 0;
let lastNavOutcome = null;
let activeUserText = '';
const NAV_TIMEOUT_MS = 45000;
const MAX_NAV_CANDIDATES = 5;
const MAX_PHONE_MEMORIES = 200;
const PHONE_MEMORY_PROMPT_LIMIT = 80;
const PHONE_HISTORY_LIMIT = 400;
const CAR_CONTROL_ACTIONS = [
  'drl', 'headlight_height', 'ac_power', 'ac_cool', 'ac_cycle', 'ac_temp', 'ac_pass_temp',
  'ac_wind', 'ac_wind_mode', 'front_defrost', 'mirror_heat', 'driver_seat_heat', 'driver_seat_vent',
  'passenger_seat_heat', 'passenger_seat_vent', 'soc_target', 'soc_mode', 'regen_mode', 'vtol', 'hma',
  'tsr', 'bluetooth', 'wifi', 'screen', 'window_open', 'window_close', 'window_half', 'window_vent', 'volume'
];
let chatCloseTimer = null;
let phoneMemories = [];
let phoneTurns = 0;
let lastHeadlightAt = 0;

const NAV_QUESTION_RE = /(去哪儿|去哪里|到哪儿|到哪去|去什么地方|到什么地方|哪儿|哪里|哪个|哪些|怎么去|怎么到|如何去|如何到|怎么走|几点|几号|多久|多长时间|多远|多少公里|几公里|几分钟|多少分钟|多少钱|什么时候|什么时间|堵不堵|收费吗|过路费|为什么|要不要|去不去|能不能|可不可以)/;
const NAV_CAR_CONTROL_RE = /(空调|车窗|天窗|遮阳帘|座椅|雨刮|车灯|大灯|大灯高度|前照灯|日行灯|日间行车灯|远光|近光|雾灯|双闪|后视镜|除雾|除霜|去雾|喇叭|发动机|保电|动能回收|蓝牙|热点|氛围灯|气氛灯|音量|风量|风速|温度|导航声音|媒体音量|音乐|歌曲|电台|电话|微信|屏幕|亮度|主题|壁纸|设置|保养|里程|导航结束|退出导航|取消导航|关闭导航)/;
const NAV_CONTROL_ACTION_RE = /^(打开|关闭|开启|关掉|关|停|调|把|将|设置|切换|播放|暂停|拨打|打给|呼叫|发送|接听|挂断|静音)/;

function esc(v) {
  return String(v == null ? '' : v).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

function loadPhoneHistory(api) {
  try {
    const arr = JSON.parse(api.kv.get('voice.phone_history', '[]'));
    if (Array.isArray(arr)) phoneHistory = arr.slice(-PHONE_HISTORY_LIMIT);
  } catch (_) {}
}

function savePhoneHistory(api) {
  try { api.kv.set('voice.phone_history', JSON.stringify(phoneHistory.slice(-PHONE_HISTORY_LIMIT))); } catch (_) {}
}

function loadPhoneMemories(api) {
  try {
    const arr = JSON.parse(api.kv.get('voice.phone_memory', '[]'));
    if (!Array.isArray(arr)) return;
    const seen = new Set();
    const out = [];
    for (const item of arr) {
      if (typeof item !== 'string') continue;
      const s = item.trim().slice(0, 30);
      if (!s) continue;
      const key = s.toLowerCase();
      if (seen.has(key)) continue;
      seen.add(key);
      out.push(s);
    }
    phoneMemories = out.slice(-MAX_PHONE_MEMORIES);
  } catch (_) {}
}

function savePhoneMemories(api) {
  try {
    api.kv.set('voice.phone_memory', JSON.stringify(phoneMemories.slice(-MAX_PHONE_MEMORIES)));
  } catch (_) {}
}

function parseMemoryList(raw) {
  let s = String(raw == null ? '' : raw).trim();
  if (!s) return null;
  s = s.replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/i, '').trim();
  let arr = null;
  try { arr = JSON.parse(s); } catch (_) {
    const start = s.indexOf('[');
    const end = s.lastIndexOf(']');
    if (start < 0 || end <= start) return null;
    try { arr = JSON.parse(s.slice(start, end + 1)); } catch (_) { return null; }
  }
  if (!Array.isArray(arr)) return null;
  return arr.filter(x => typeof x === 'string');
}

async function distillPhoneMemories(api) {
  try {
    if (!api || typeof api.llmChat !== 'function') return;
    const recent = phoneHistory.slice(-40).filter(m => m && m.content);
    if (!recent.length) return;
    const cfg = api.config.get() || {};
    const lines = recent.map(m => (m.role === 'user' ? '用户：' : '助手：') + String(m.content || ''));
    const body = {
      model: cfg.phone_model || 'hy4flash-free',
      messages: [
        {
          role: 'system',
          content: '你负责从车载语音电话对话中提炼用户的长期记忆。只输出纯 JSON 字符串数组，例如["用户喜欢喝美式咖啡"]，每条不超过30字；只记录稳定的偏好、称呼、家人、常去地点和习惯，不要记录寒暄或临时内容，不要解释，不要 Markdown。'
        },
        {
          role: 'user',
          content: '已有长期记忆：' + JSON.stringify(phoneMemories.slice(-PHONE_MEMORY_PROMPT_LIMIT)) + '\n近期对话：\n' + lines.join('\n')
        }
      ],
      temperature: 0.2,
      stream: false
    };
    const rpc = await api.llmChat(body);
    if (!rpc || !rpc.ok) return;
    let data = rpc.data;
    if (typeof data === 'string') {
      try { data = JSON.parse(data); } catch (_) { return; }
    }
    const msg = data && data.choices && data.choices[0] && data.choices[0].message;
    const list = parseMemoryList(msg && msg.content);
    if (!list) return;
    const seen = new Set(phoneMemories.map(x => String(x).toLowerCase()));
    let changed = false;
    for (const item of list) {
      const s = String(item == null ? '' : item).trim().slice(0, 30);
      if (!s) continue;
      const key = s.toLowerCase();
      if (seen.has(key)) continue;
      seen.add(key);
      phoneMemories.push(s);
      changed = true;
    }
    if (changed) {
      if (phoneMemories.length > MAX_PHONE_MEMORIES) phoneMemories = phoneMemories.slice(-MAX_PHONE_MEMORIES);
      savePhoneMemories(api);
    }
  } catch (_) {}
}

function clearChatCloseTimer() {
  if (chatCloseTimer) {
    try { clearTimeout(chatCloseTimer); } catch (_) {}
    chatCloseTimer = null;
  }
}

function syncFloatingOverlay(api, transcriptOverride) {
  try {
    const st = listening ? 'listening' : thinking ? 'thinking' : speaking ? 'speaking' : 'idle';
    const list = phoneMode ? phoneHistory : chatHistory;
    let lastUser = '', lastAssistant = '';
    for (let i = list.length - 1; i >= 0; i--) {
      if (!lastUser && list[i] && list[i].role === 'user') lastUser = String(list[i].content || '');
      if (!lastAssistant && list[i] && list[i].role === 'assistant') lastAssistant = String(list[i].content || '');
      if (lastUser && lastAssistant) break;
    }
    const w = ctx && ctx.el ? ctx.el.querySelector('#ai-transcript') : null;
    const tr = transcriptOverride != null ? String(transcriptOverride) : (w ? String(w.textContent || '') : '');
    api.emit('ai.overlay_sync', { chatOpen, state: st, phoneMode, transcript: tr, lastUser, lastAssistant });
  } catch (_) {}
}

function broadcastState(api) {
  const st = listening ? 'listening' : thinking ? 'thinking' : speaking ? 'speaking' : 'idle';
  api.emit('ai.voice_state', { state: st, phoneMode });
  api.emit('ai.state', { state: st, phoneMode });
  syncFloatingOverlay(api);
}

function clearNavTimer(session) {
  if (session && session.timer) {
    try { clearTimeout(session.timer); } catch (_) {}
    session.timer = null;
  }
}

function invalidateNav() {
  navSearchSeq++;
  lastNavOutcome = null;
  if (navSession) {
    clearNavTimer(navSession);
    navSession.consumed = true;
    navSession.armedListen = false;
    navSession = null;
  }
  pendingCandidates = [];
}

function safeSpeak(api, text, releaseDuck) {
  try {
    api.speech.speak(text, '', releaseDuck !== false);
    return true;
  } catch (_) {
    speaking = false;
    if (navSession) navSession.armedListen = false;
    try { broadcastState(api); render(ctx.el, api); } catch (_) {}
    return false;
  }
}

function setChatOpen(api, open) {
  clearChatCloseTimer();
  if (chatOpen === open) return;
  if(!open){
    turn++;thinking=listening=speaking=phoneMode=false;
    invalidateNav();
    broadcastState(api);
  }
  chatOpen = open;
  if(api.speech && api.speech.conversationActive) api.speech.conversationActive(open);
  if(api.speech && api.speech.cue) api.speech.cue(open);
  api.setModalOpen(open);
  syncFloatingOverlay(api);
  render(ctx.el, api);
}

function toCoordinate(v) {
  const n = Number(v);
  return Number.isFinite(n) ? n : 0;
}

function normalizePoiCandidates(raw) {
  let list = raw;
  if (list && !Array.isArray(list) && typeof list === 'object') {
    if (Array.isArray(list.data)) list = list.data;
    else if (list.data && typeof list.data === 'object') list = normalizePoiCandidates(list.data);
    else if (Array.isArray(list.candidates)) list = list.candidates;
    else if (Array.isArray(list.results)) list = list.results;
    else list = [];
  }
  if (!Array.isArray(list)) return [];
  const out = [];
  const seen = new Set();
  for (let i = 0; i < list.length && out.length < MAX_NAV_CANDIDATES; i++) {
    const item = list[i];
    if (!item || typeof item !== 'object') continue;
    const name = String(item.name != null ? item.name : (item.title != null ? item.title : (item.poiName != null ? item.poiName : ''))).trim();
    if (!name) continue;
    const address = String(item.address != null ? item.address : (item.addr != null ? item.addr : (item.snippet != null ? item.snippet : ''))).trim();
    const destination = String(item.destination != null ? item.destination : (item.dest != null ? item.dest : name)).trim() || name;
    const latRaw = item.lat != null ? item.lat : (item.latitude != null ? item.latitude : (item.latDeg != null ? item.latDeg : 0));
    const lngRaw = item.lng != null ? item.lng : (item.longitude != null ? item.longitude : (item.lon != null ? item.lon : (item.long != null ? item.long : (item.lngDeg != null ? item.lngDeg : 0))));
    const lat = toCoordinate(latRaw);
    const lng = toCoordinate(lngRaw);
    const key = (name + '|' + address + '|' + destination).toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    out.push({ index: out.length + 1, name: name, address: address, destination: destination, lat: lat, lng: lng });
  }
  return out;
}

async function searchPoiNormalized(api, keyword, city) {
  let rpc;
  try {
    rpc = await api.pip.searchPoi(keyword, city);
  } catch (e) {
    return { ok: false, candidates: [], error: (e && e.message) ? e.message : String(e || '地点检索失败') };
  }
  if (Array.isArray(rpc)) {
    const c = normalizePoiCandidates(rpc);
    return { ok: c.length > 0, candidates: c, error: c.length ? '' : '未找到相关地点' };
  }
  if (rpc && typeof rpc === 'object') {
    if (rpc.ok === false) {
      return { ok: false, candidates: [], error: rpc.error ? String(rpc.error) : '地点检索失败' };
    }
    let raw = null;
    if (Array.isArray(rpc.data)) raw = rpc.data;
    else if (Array.isArray(rpc.candidates)) raw = rpc.candidates;
    else if (Array.isArray(rpc.results)) raw = rpc.results;
    else if (rpc.data && typeof rpc.data === 'object') raw = rpc.data;
    const c = normalizePoiCandidates(raw);
    return { ok: c.length > 0, candidates: c, error: c.length ? '' : '未找到相关地点' };
  }
  return { ok: false, candidates: [], error: '未找到相关地点' };
}

function buildCandidatePrompt(query, candidates) {
  const parts = candidates.map(c => String(c.index) + '. ' + c.name.slice(0,20)).join('；');
  return '为您找到' + candidates.length + '个目的地：' + parts + '。请说编号或点击选择，也可以说取消。';
}

function setNavSession(api, query, candidates, opts) {
  opts = opts || {};
  invalidateNav();
  const session = {
    token: ++navStateSeq,
    query: String(query || ''),
    candidates: candidates,
    expiresAt: Date.now() + (opts.timeoutMs || NAV_TIMEOUT_MS),
    timer: null,
    consumed: false,
    armedListen: false
  };
  navSession = session;
  pendingCandidates = candidates;
  session.timer = setTimeout(() => {
    if (navSession === session && !session.consumed) expireNavSession(api, session);
  }, opts.timeoutMs || NAV_TIMEOUT_MS);
  return session;
}

function expireNavSession(api, session) {
  if (!navSession || (session && navSession !== session)) return false;
  const active = navSession;
  clearNavTimer(active);
  navSession = null;
  pendingCandidates = [];
  active.consumed = true;
  active.armedListen = false;
  navSearchSeq++;
  if (listening) { listening = false; try { api.speech.stopAsr(false); } catch (_) {} }
  if (speaking) { speaking = false; try { api.speech.stopTts(); } catch (_) {} }
  thinking = false;
  const msg = '候选已过期，请重新说出目的地。';
  chatHistory.push({ role: 'assistant', content: msg });
  try { api.toast('导航候选已过期'); } catch (_) {}
  broadcastState(api);
  render(ctx.el, api);
  return true;
}

function isStopNavCommand(text) {
  let raw = String(text == null ? '' : text).trim();
  raw = raw.replace(/^[，,。.!！?？\s]+|[，,。.!！?？\s]+$/g, '');
  if (!raw || raw.length > 24) return false;
  let core = raw.replace(/^(?:请|麻烦|帮我|给我|你|马上|立即|现在)+/, '');
  core = core.replace(/(?:吧|呀|啊|呢|哦)$/, '');
  if (/^(?:退出|结束|取消|关闭|停止|停掉)(?:一下)?导航(?:了)?$/.test(core)) return true;
  if (/^(?:不|别)(?:导航|导了)了?$/.test(core)) return true;
  return false;
}

function parseDirectNavIntent(input) {
  let raw = String(input == null ? '' : input).trim();
  if (!raw) return null;
  raw = raw.replace(/^[，,。.!！?？\s]+|[，,。.!！?？\s]+$/g, '');
  if (!raw || raw.length > 36) return null;
  if (/^(?:设置|开启|打开)导航(?:到|去)/.test(raw)) raw = raw.replace(/^(?:设置|开启|打开)/, '');
  if (NAV_CONTROL_ACTION_RE.test(raw) || NAV_CAR_CONTROL_RE.test(raw) || NAV_QUESTION_RE.test(raw)) return null;
  let dest = '';
  const patterns = [
    /^(?:请|麻烦|帮我|给我)?(?:你)?(?:直接|马上|现在|那就|就)?(?:导航|带路)?(?:导航到|导航去|导航至|导航往|去往|前往|到|去|至|往)(.+)$/,
    /^(?:请|麻烦|帮我|给我)?(?:带我一起|带我们|带我|送我们|送我|送我到|开车去|开车到|驾车去|驾车到|出发去|出发到)(?:去|到)?(.+)$/,
    /^(?:请|麻烦|帮我|给我)?(?:我要|我想|我准备|我打算|准备|打算|想要)(?:去|到)(.+)$/,
    /^(?:帮我|给我|请)?(?:找|搜|搜索|查|查询|看看|导航到|导航去|去|到)?(?:一下)?((?:离我最近|最近|附近|周边|周围)(?:的){0,1}.+)$/
  ];
  for (const re of patterns) {
    const m = raw.match(re);
    if (m && m[1]) { dest = m[1]; break; }
  }
  if (!dest) return null;
  dest = dest.trim().replace(/^[，,。.!！?？\s]+|[，,。.!！?？\s]+$/g, '');
  dest = dest.replace(/^(?:一下|趟|个)(?=\S{2,})/, '');
  dest = dest.replace(/(?:吧|呀|啊|呢|哦|吗|谢谢|一下|就好|就行|好了)$/g, '');
  if (dest.length > 2 && dest.endsWith('去')) dest = dest.slice(0, -1);
  dest = dest.trim();
  if ((dest.length < 2 && dest !== '家') || dest.length > 28) return null;
  if (/[?？]/.test(dest)) return null;
  if (NAV_QUESTION_RE.test(dest)) return null;
  if (/^(?:哪|什么|谁|几|多少|怎么|如何|为什么|这里|那里|这儿|那儿|这边|那边)/.test(dest)) return null;
  if (/^(?:\d+|[零一二两三四五六七八九十]+)(?:点|时|分|秒|度|档|级|个|块|元|岁|楼|层|号|公里|米|分钟|小时|天)$/.test(dest)) return null;
  if (NAV_CAR_CONTROL_RE.test(dest)) return null;
  if (/^(?:一下|一趟|看看|玩玩|逛逛|走走)$/.test(dest)) return null;
  return dest;
}

function parseNavSelection(text, count) {
  const rawNorm = String(text == null ? '' : text).trim().replace(/[\s，,。.!！?？、；;：:]/g, '');
  if (!rawNorm) return { type: 'none' };
  if (/^(?:请|麻烦|帮我)?(?:取消|算了|不用了?|不用导航了?|不要了?|不要导航了?|不去了?|不导航了?|不选了?|别导航了?|关闭|关掉|退出|返回|不了)(?:导航选择|导航候选|导航|选择|候选)?(?:吧|呀|啊|呢|哦|了)?$/.test(rawNorm)) {
    return { type: 'cancel' };
  }
  const norm = rawNorm.replace(/(?:吧|呀|啊|呢|哦|了)$/g, '');
  let s = norm;
  for (let i = 0; i < 4; i++) {
    const next = s.replace(/^(?:请|帮我|给我|我|就|要|选择|选|挑|点|去|到|导航到|导航去|导航至|导航)+/, '');
    if (next === s || !next) break;
    s = next;
  }
  if (/^(?:最后|最末)(?:一个|那个|一项|一位)?$/.test(s)) {
    return { type: 'ordinal', index: count - 1, n: count };
  }
  const m = s.match(/^第?([1-9]|[一二三四五六七八九两])(?:个|号|项|位)?$/);
  if (m) {
    const cn = { '一': 1, '二': 2, '两': 2, '三': 3, '四': 4, '五': 5, '六': 6, '七': 7, '八': 8, '九': 9 };
    const n = /^\d$/.test(m[1]) ? Number(m[1]) : cn[m[1]];
    if (n >= 1 && n <= count) return { type: 'ordinal', index: n - 1, n: n };
    return { type: 'ordinal', index: -1, n: n };
  }
  if (s.length >= 2 && s.length <= 18) {
    let unique = -1, hits = 0;
    for (let i = 0; i < pendingCandidates.length; i++) {
      const c = pendingCandidates[i];
      const name = String(c.name || '');
      const addr = String(c.address || '');
      if (name.includes(s) || (addr && addr.includes(s))) { unique = i; hits++; }
    }
    if (hits === 1) return { type: 'match', index: unique };
  }
  return { type: 'none' };
}

function pickNavCandidate(api, idx, sourceText) {
  if (!navSession || navSession.consumed) return false;
  const candidates = navSession.candidates || [];
  if (!(idx >= 0 && idx < candidates.length)) return false;
  if (Date.now() > navSession.expiresAt) { expireNavSession(api, navSession); return true; }
  const session = navSession;
  session.consumed = true;
  clearNavTimer(session);
  navSearchSeq++;
  navSession = null;
  pendingCandidates = [];
  const chosen = candidates[idx];
  if (listening) { listening = false; try { api.speech.stopAsr(false); } catch (_) {} }
  if (speaking) { speaking = false; try { api.speech.stopTts(); } catch (_) {} }
  turn++;
  thinking = false;
  let cfg = {};
  try { cfg = api.config.get() || {}; } catch (_) {}
  let res = null, errText = '';
  try {
    res = api.pip.navigate(chosen.destination, chosen.lat, chosen.lng, cfg.nav_map || 'baidu');
  } catch (e) {
    errText = (e && e.message) ? e.message : String(e || '导航接口异常');
  }
  if (typeof res === 'string') {
    try { res = JSON.parse(res); } catch (_) { res = null; }
  }
  const ok = !!(res && typeof res === 'object' && res.ok);
  let reply;
  if (ok) {
    reply = '已发送导航到' + chosen.name + '。';
  } else {
    const reason = errText || (res && typeof res === 'object' && (res.error || res.message)) || '请稍后重试';
    reply = '导航发送失败：' + reason + '。';
  }
  const userMsg = sourceText || ('选择 ' + chosen.name);
  lastNavOutcome = { expiresAt: Date.now() + 8000, count: candidates.length, ok: ok, name: chosen.name };
  chatHistory.push({ role: 'user', content: userMsg }, { role: 'assistant', content: reply });
  speaking = true;
  broadcastState(api);
  render(ctx.el, api);
  safeSpeak(api, reply, true);
  try { api.toast(reply); } catch (_) {}
  return true;
}

function replyNavCancel(api, text) {
  invalidateNav();
  const msg = '已取消导航选择。';
  chatHistory.push({ role: 'user', content: text }, { role: 'assistant', content: msg });
  listening = false;
  thinking = false;
  speaking = true;
  broadcastState(api);
  render(ctx.el, api);
  safeSpeak(api, msg, true);
}

function replyInvalidNavChoice(api, text, n, count) {
  const msg = '没有第' + n + '个候选，请说1到' + count + '之间的编号，或说取消。';
  chatHistory.push({ role: 'user', content: text }, { role: 'assistant', content: msg });
  listening = false;
  thinking = false;
  speaking = true;
  if (navSession) navSession.armedListen = true;
  broadcastState(api);
  render(ctx.el, api);
  safeSpeak(api, msg, true);
}

function cancelNavFromTouch(api) {
  if (!navSession && pendingCandidates.length === 0) return;
  invalidateNav();
  if (listening) { listening = false; try { api.speech.stopAsr(false); } catch (_) {} }
  if (speaking) { speaking = false; try { api.speech.stopTts(); } catch (_) {} }
  thinking = false;
  try { api.toast('已取消导航选择'); } catch (_) {}
  broadcastState(api);
  render(ctx.el, api);
}

function parseDirectMusicIntent(input) {
  let raw = String(input == null ? '' : input).trim();
  if (!raw) return null;
  raw = raw.replace(/^[，,。.!！?？\s]+|[，,。.!！?？\s]+$/g, '');
  if (!raw || raw.length > 40) return null;
  let s = raw.replace(/^(?:请|麻烦|帮我|给我)?(?:小迪)?[，,\s]*/, '');
  s = s.replace(/[吧呀啊呢哦吗]+$/g, '').trim();
  if (!s) return null;

  if (/^(?:播放|放|来|点播|听|我想听|我要听|想听|开始|打开)?(?:一下|点|些|首|今天的|今日的|今天|今日|我的)*(?:每日推荐|今日推荐|今天推荐|日推)$/.test(s)) {
    return { query: '每日推荐', artist: '', mode: 'recommend', reply: '正在为您播放每日推荐' };
  }
  if (/^(?:播放|放|来|点播|听|我想听|我要听|想听)?(?:一下|点|些)?(?:随便听听|随便放|随便播放|随机播放|随机听听|随便来点)(?:歌|音乐)?$/.test(s)) {
    return { query: '随便听听', artist: '', mode: 'random', reply: '正在为您随机播放' };
  }
  if (/^(?:播放|放|来|点播|听|我想听|我要听|想听|打开)?(?:一下|点|些)?(?:我的|我)?(?:收藏|喜欢)(?:的)?(?:歌|歌曲|音乐|列表|歌单)?$/.test(s)) {
    return { query: '收藏', artist: '', mode: 'favorite', reply: '正在为您播放收藏歌曲' };
  }

  const m = s.match(/^(?:请|麻烦)?(?:播放|放|来|点播|我想听|我要听|想听|听)(?:一下|一首|一曲|首|点|个|些)?(.+)$/);
  if (!m) return null;
  let body = m[1].trim().replace(/^[，,。.!！?？\s]+|[，,。.!！?？\s]+$/g, '');
  body = body.replace(/(?:吧|呀|啊|呢|哦)$/g, '').trim();
  if (!body || body.length > 32) return null;
  if (/^(?:音乐|歌曲|歌|电台|收音机)$/.test(body)) return null;
  if (/(导航|空调|车窗|天窗|座椅|蓝牙|电话|收音机|电台|音量|屏幕|亮度)/.test(body)) return null;

  let artist = '';
  let query = body;
  const am = body.match(/^(.+?)(?:的歌曲|的歌|的歌单)$/);
  if (am && am[1].trim()) {
    artist = am[1].trim();
    query = artist;
  }
  const reply = artist ? ('正在为您点播' + artist + '的歌曲') : ('正在为您点播' + body);
  return { query: query, artist: artist, mode: 'search', reply: reply };
}

function callOemVoice(api, text) {
  try {
    const sys = api && api.system;
    if (!sys || typeof sys.oemVoice !== 'function') return null;
    let r = sys.oemVoice(text);
    if (typeof r === 'string') {
      try { r = JSON.parse(r); } catch (_) { r = null; }
    }
    if (!r || typeof r !== 'object') return null;
    return {
      handled: !!r.handled,
      message: r.message == null ? '' : String(r.message),
      ok: !!r.ok
    };
  } catch (_) {
    return null;
  }
}

async function stopActiveNavigation(api) {
  invalidateNav();
  let cfg = {};
  try { cfg = api.config.get() || {}; } catch (_) {}
  const map = cfg.nav_map || 'baidu';
  let res = null;
  let errText = '';
  try {
    if (api && api.pip && typeof api.pip.stop === 'function') {
      const out = api.pip.stop(map);
      res = (out && typeof out.then === 'function') ? await out : out;
    } else {
      errText = '缺少导航退出接口';
    }
  } catch (e) {
    errText = (e && e.message) ? e.message : String(e || '导航退出接口异常');
  }
  if (typeof res === 'string') {
    try { res = JSON.parse(res); } catch (_) { res = null; }
  }
  const obj = (res && typeof res === 'object') ? res : null;
  if (obj && obj.ok === true) {
    return { ok: true, needOemFallback: false, message: '已为您退出导航', error: '' };
  }
  const reason = errText || (obj && (obj.error || obj.message)) || '导航退出失败';
  const oem = callOemVoice(api, '结束导航');
  if (oem && oem.ok === true) {
    return { ok: true, needOemFallback: true, message: oem.message || '已为您退出导航', error: '' };
  }
  if (oem && oem.handled) {
    return { ok: false, needOemFallback: true, message: '', error: oem.message || reason };
  }
  return { ok: false, needOemFallback: true, message: '', error: reason };
}

async function handleStopNavVoice(api, text, id) {
  const res = await stopActiveNavigation(api);
  if (id != null && id !== turn) return res;
  let reply;
  if (res && res.ok) {
    reply = res.message || '已为您退出导航';
  } else {
    const reason = res && (res.error || res.message) ? String(res.error || res.message) : '请稍后重试';
    reply = '退出导航失败：' + reason;
    if (!/[。.!！?？]$/.test(reply)) reply += '。';
  }
  chatHistory.push({ role: 'user', content: String(text == null ? '' : text) }, { role: 'assistant', content: reply });
  listening = false;
  thinking = false;
  speaking = true;
  broadcastState(api);
  render(ctx.el, api);
  safeSpeak(api, reply, true);
  try { api.toast(reply); } catch (_) {}
  return res;
}

async function toolGetCurrentLocation(api) {
  try {
    if (!api || !api.pip || typeof api.pip.location !== 'function') {
      return { ok: false, error: '缺少实时定位接口' };
    }
    let res = await api.pip.location();
    if (typeof res === 'string') {
      try { res = JSON.parse(res); } catch (_) { res = null; }
    }
    if (res && typeof res === 'object') return res;
    return { ok: false, error: '获取实时位置失败' };
  } catch (e) {
    return { ok: false, error: (e && e.message) ? e.message : String(e || '获取实时位置失败') };
  }
}

function showToolNavCandidates(api, query, candidates) {
  if (!chatOpen) {
    setChatOpen(api,true);
  }
  const session = setNavSession(api, query, candidates);
  render(ctx.el, api);
  return session;
}

async function toolProposeNav(api, args) {
  args = args || {};
  const rawKw = String(args.keyword != null ? args.keyword : (args.destination != null ? args.destination : (args.query != null ? args.query : ''))).trim();
  let kw = rawKw;
  if (!kw) return { ok: false, count: 0, error: '缺少目的地关键词' };
  try {
    const cfg = api.config.get() || {};
    if (kw === '家' && cfg.home_address) kw = String(cfg.home_address).trim();
    if (kw === '公司' && cfg.company_address) kw = String(cfg.company_address).trim();
  } catch (_) {}
  const nearbyRe = /(附近|周边|最近|周围)/;
  if (args.nearby === true || nearbyRe.test(activeUserText || '') || nearbyRe.test(rawKw) || nearbyRe.test(kw)) {
    if (!nearbyRe.test(kw)) kw = '附近' + kw;
  }
  const city = String(args.city || '').trim();
  const startTurn = turn;
  const token = ++navSearchSeq;
  const result = await searchPoiNormalized(api, kw, city);
  if (startTurn !== turn || token !== navSearchSeq || !chatOpen || phoneMode) {
    return { ok: false, count: 0, error: '已取消或对话已切换' };
  }
  if (!result.ok) {
    return { ok: false, count: 0, candidates: [], error: result.error || '未找到相关地点' };
  }
  showToolNavCandidates(api, kw, result.candidates);
  return {
    ok: true,
    count: result.candidates.length,
    candidates: result.candidates,
    awaiting_selection: true,
    message: '候选已显示在聊天窗口右侧，必须等待用户点击或语音选择后再导航，禁止直接跳转'
  };
}

function render(el, api) {
  if (!chatOpen) {
    el.innerHTML = '';
    return;
  }
  const c1 = api.getCard1Rect();
  const topBar = api.getTopBarRect ? api.getTopBarRect() : { bottom: 35 };
  const cardW = Math.round(c1.width || 209);
  const cardLeft = Math.round(c1.left || 9);
  const cardTop = Math.round((topBar.bottom || 35) + 5);
  const vw = Math.max(320, (typeof window !== 'undefined' && window.innerWidth) ? window.innerWidth : 1280);
  const cardBottom = Math.max(158, Math.round(window.innerHeight - (c1.top || (window.innerHeight - 160)) + 6));
  const sideW = Math.max(120, Math.min(308, vw - cardLeft - cardW - 20));

  const badgeText = listening ? '聆听中' : thinking ? '思考中' : speaking ? '播报中' : '待命中';
  const badgeColor = listening ? '#fda4af' : thinking ? '#7dd3fc' : speaking ? '#c4b5fd' : '#6ee7b7';
  const dotColor = listening ? '#fb7185' : thinking ? '#38bdf8' : speaking ? '#a78bfa' : '#38bdf8';

  const msgs = phoneMode ? phoneHistory : chatHistory;
  const bubbles = msgs.slice(-30).map(m => `
    <div style="display:flex;justify-content:${m.role === 'user' ? 'flex-end' : 'flex-start'};margin-bottom:8px">
      <div style="max-width:86%;padding:8px 12px;font-size:13px;line-height:1.45;color:#f8fafc;
        border-radius:${m.role === 'user' ? '14px 14px 4px 14px' : '14px 14px 14px 4px'};
        background:${m.role === 'user' ? 'linear-gradient(135deg,#3b82f6,#1d4ed8)' : 'rgba(255,255,255,0.13)'};
        border:1px solid ${m.role === 'user' ? 'transparent' : 'rgba(125,211,252,0.2)'}">
        ${String(m.content || '').replace(/</g, '&lt;')}
      </div>
    </div>`).join('') || `<div style="text-align:center;color:#94a3b8;font-size:12px;margin-top:48px;line-height:1.6">
      ${phoneMode ? '☎ 独立语音电话已接通<br/>自动保留长期记忆 · 支持联网搜索' : '点麦克风说「'+esc(api.config.get().wake_word || '小迪')+'」和指令<br/>支持地图导航、酷狗点歌、联网搜索'}
    </div>`;

  const sideList = pendingCandidates.slice(0, MAX_NAV_CANDIDATES);
  const navSideHtml = (!phoneMode && sideList.length > 0) ? `
    <div id="nav-cand-panel" style="width:${sideW}px;max-width:calc(100vw - ${cardLeft + cardW + 16}px);flex:0 0 ${sideW}px;align-self:flex-start;height:auto;max-height:100%;min-height:0;box-sizing:border-box;display:flex;flex-direction:column;overflow:hidden;padding:10px;border-radius:16px;
      background:rgba(14,24,42,0.94);border:1px solid rgba(125,211,252,0.38);backdrop-filter:blur(16px);pointer-events:auto">
      <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;margin-bottom:8px;flex-shrink:0">
        <span style="font-size:12.5px;font-weight:700;color:#e0f2fe;line-height:1.3">选择目的地</span>
        <span id="nav-cand-close" role="button" tabindex="0" aria-label="取消导航选择" style="flex-shrink:0;cursor:pointer;color:#94a3b8;font-size:14px;padding:2px 4px;line-height:1">✕</span>
      </div>
      <div style="display:flex;flex-direction:column;min-height:0;flex:0 1 auto;overflow-y:auto;overflow-x:hidden">
        ${sideList.map((c, idx) => `
          <div role="button" tabindex="0" data-pick="${idx}" aria-label="选择第${idx + 1}个候选 ${esc(c.name)}" style="flex-shrink:0;display:flex;align-items:flex-start;gap:8px;box-sizing:border-box;padding:8px 10px;border-radius:10px;margin-bottom:6px;cursor:pointer;
            background:rgba(255,255,255,0.09);border:1px solid rgba(125,211,252,0.22)">
            <span style="width:22px;height:22px;flex:0 0 22px;border-radius:50%;display:inline-flex;align-items:center;justify-content:center;font-size:11.5px;font-weight:700;color:#fff;
              background:linear-gradient(135deg,#38bdf8,#6366f1)">${idx + 1}</span>
            <div style="flex:1;min-width:0">
              <div style="font-size:12.5px;font-weight:700;color:#f8fafc;line-height:1.35;word-break:break-word;overflow-wrap:anywhere">${esc(c.name)}</div>
              ${c.address ? `<div style="font-size:11.5px;color:#b6c7dc;margin-top:2px;line-height:1.35;word-break:break-word;overflow-wrap:anywhere">${esc(c.address)}</div>` : ''}
            </div>
          </div>`).join('')}
      </div>
      <div style="font-size:10px;color:#7dd3fc;margin-top:2px;line-height:1.4;flex-shrink:0">可以说「第二个」「最后一个」或「取消」</div>
    </div>` : '';

  el.innerHTML = `
    <div style="position:fixed;top:${cardTop}px;left:${cardLeft}px;bottom:${cardBottom}px;display:flex;align-items:stretch;gap:8px;pointer-events:auto;max-width:calc(100vw - ${cardLeft}px);box-sizing:border-box">
      <div style="width:${cardW}px;flex-shrink:0;box-sizing:border-box;height:100%;display:flex;flex-direction:column;padding:9px 10px;border-radius:16px;
        background:linear-gradient(180deg,rgba(26,38,56,0.94),rgba(18,28,44,0.94));
        border:1px solid rgba(125,211,252,0.38);box-shadow:0 12px 32px rgba(0,0,0,0.45);backdrop-filter:blur(18px)">
        <div style="display:flex;align-items:center;gap:5px;padding-bottom:7px;border-bottom:1px solid rgba(125,211,252,0.18)">
          <span style="width:7px;height:7px;border-radius:50%;background:${dotColor};flex-shrink:0"></span>
          <span style="font-size:12.5px;font-weight:700;color:#f8fafc;white-space:nowrap">${esc(api.config.get().wake_word || '小迪')}</span>
          <span style="font-size:9.5px;font-weight:700;padding:1px 6px;border-radius:7px;background:rgba(255,255,255,0.12);color:${badgeColor};white-space:nowrap">${badgeText}</span>
          <div style="flex:1"></div>
          <span id="ai-phone-btn" style="padding:2px 7px;border-radius:10px;font-size:10px;font-weight:700;color:#fff;cursor:pointer;white-space:nowrap;
            background:${phoneMode ? 'linear-gradient(90deg,#ef4444,#dc2626)' : 'linear-gradient(90deg,#10b981,#0ea5e9)'}">
            ${phoneMode ? '挂断' : '☎电话'}
          </span>
          <span id="ai-close-btn" style="width:22px;height:22px;border-radius:50%;background:rgba(255,255,255,0.12);
            display:inline-flex;align-items:center;justify-content:center;color:#e2e8f0;font-size:11px;cursor:pointer;flex-shrink:0">✕</span>
        </div>

        <div id="ai-chat-scroll" style="flex:1;overflow-y:auto;padding:8px 2px">${bubbles}</div>

        <div id="ai-live-wave" style="display:${listening ? 'block' : 'none'};padding:5px 10px;margin-bottom:6px;border-radius:10px;
          background:rgba(56,189,248,0.2);border:1px solid rgba(125,211,252,0.4);font-size:11.5px;color:#e0f2fe">
          <div style="height:22px;display:flex;align-items:center;justify-content:center">
            ${Array.from({length:23},()=>'<i data-meter style="flex:1;height:2px;background:#7dd3fc;margin:0 1px;border-radius:3px;transition:height .055s linear"></i>').join('')}
          </div><span id="ai-transcript">请说话…</span>
        </div>

        <div style="display:flex;align-items:center;gap:5px;padding:3px 4px;border-radius:999px;width:100%;overflow:hidden;
          background:rgba(255,255,255,0.12);border:1px solid rgba(125,211,252,0.28)">
          <span id="ai-mic-btn" style="width:28px;height:28px;flex-shrink:0;border-radius:50%;display:inline-flex;align-items:center;justify-content:center;cursor:pointer;
            background:${listening ? 'linear-gradient(135deg,#f43f5e,#e11d48)' : 'linear-gradient(135deg,#38bdf8,#6366f1)'};color:#fff">
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="9" y="2" width="6" height="12" rx="3"/><path d="M5 10a7 7 0 0 0 14 0"/><path d="M12 17v4"/></svg>
          </span>
          <input id="ai-input" type="text" placeholder="说点什么..."
            style="flex:1;min-width:0;width:0;background:transparent;border:none;outline:none;color:#f8fafc;font-size:12px" />
          <span id="ai-send-btn" style="width:28px;height:28px;flex-shrink:0;border-radius:50%;display:inline-flex;align-items:center;justify-content:center;cursor:pointer;
            background:linear-gradient(135deg,#3b82f6,#0ea5e9);color:#fff;font-size:14px;font-weight:700">↑</span>
        </div>
      </div>
      ${navSideHtml}
    </div>`;

  const sc = el.querySelector('#ai-chat-scroll');
  if (sc) sc.scrollTop = sc.scrollHeight;

  el.querySelector('#ai-close-btn').onclick = () => {
    clearChatCloseTimer();
    const wasPhone = phoneMode;
    phoneMode = false; listening = false; speaking = false;
    try { api.speech.stopAsr(false); api.speech.stopTts(); } catch (_) {}
    broadcastState(api); setChatOpen(api, false);
    if (wasPhone) { phoneTurns = 0; distillPhoneMemories(api); }
  };
  el.querySelector('#ai-phone-btn').onclick = () => {
    clearChatCloseTimer();
    const wasPhone = phoneMode;
    turn++; thinking = false; phoneMode = !phoneMode;
    invalidateNav();
    if (phoneMode) {
      phoneTurns = 0;
      render(el, api); broadcastState(api); startListen(api);
    } else {
      listening = false; speaking = false;
      try { api.speech.stopAsr(false); api.speech.stopTts(); } catch (_) {}
      broadcastState(api); render(el, api);
      if (wasPhone) { phoneTurns = 0; distillPhoneMemories(api); }
    }
  };
  el.querySelector('#ai-mic-btn').onclick = () => {
    clearChatCloseTimer();
    if (listening) {
      if (phoneMode) {
        api.speech.stopAsr(true);
      } else {
        listening = false;
        try { api.speech.stopAsr(false); } catch (_) {}
        setChatOpen(api, false);
      }
    } else {
      startListen(api);
    }
  };
  const inp = el.querySelector('#ai-input');
  const send = () => {
    clearChatCloseTimer();
    const v = (inp.value || '').trim();
    if (!v) return;
    inp.value = '';
    handleQuery(api, v);
  };
  el.querySelector('#ai-send-btn').onclick = send;
  inp.onkeydown = (e) => { if (e.key === 'Enter') send(); };

  const nc = el.querySelector('#nav-cand-close');
  if (nc) nc.onclick = () => { clearChatCloseTimer(); cancelNavFromTouch(api); };
  el.querySelectorAll('[data-pick]').forEach(n => {
    n.onclick = () => { clearChatCloseTimer(); pickNavCandidate(api, Number(n.getAttribute('data-pick')), null); };
  });
}

function startListen(api) {
  clearChatCloseTimer();
  ++turn;
  thinking=false;
  if (navSession) navSession.armedListen = false;
  if(speaking){speaking=false;try{api.speech.stopTts();}catch(_){}}
  listening = true;
  broadcastState(api);
  render(ctx.el, api);
  api.speech.startAsr('core-ai-voice', true, false);
}

async function handleDirectNavQuery(api, text, keyword, id) {
  let kw = String(keyword || '').trim();
  try {
    const cfg = api.config.get() || {};
    if (kw === '家' && cfg.home_address) kw = String(cfg.home_address).trim();
    if (kw === '公司' && cfg.company_address) kw = String(cfg.company_address).trim();
  } catch (_) {}
  const list = chatHistory;
  list.push({ role: 'user', content: text });
  thinking = true;
  broadcastState(api);
  render(ctx.el, api);
  const searchToken = ++navSearchSeq;
  const result = await searchPoiNormalized(api, kw, '');
  if (id !== turn || searchToken !== navSearchSeq || !chatOpen || phoneMode) return;
  if (!result.ok) {
    const notFound = !result.error || result.error === '未找到相关地点';
    const reply = notFound
      ? ('没有找到「' + kw + '」相关的地点，请换个说法试试。')
      : ('地点检索失败：' + result.error + '，请稍后重试。');
    list.push({ role: 'assistant', content: reply });
    thinking = false;
    speaking = true;
    broadcastState(api);
    render(ctx.el, api);
    safeSpeak(api, reply, true);
    try { api.toast(reply); } catch (_) {}
    return;
  }
  const session = setNavSession(api, kw, result.candidates);
  const prompt = buildCandidatePrompt(kw, result.candidates);
  list.push({ role: 'assistant', content: '找到 ' + result.candidates.length + ' 个地点，请说编号或点右侧卡片。' });
  thinking = false;
  speaking = true;
  session.armedListen = true;
  broadcastState(api);
  render(ctx.el, api);
  safeSpeak(api, prompt, true);
}

function parseSavedPlaceIntent(text) {
  const raw = String(text == null ? '' : text).trim().replace(/^[，,。.!！?？\s]+|[，,。.!！?？\s]+$/g, '');
  if (!raw) return null;
  if (/^(?:请|麻烦|帮我|给我)?(?:(?:导航|带路)(?:回|去|到|前往)?|(?:回|去|到|前往))(?:家|家里)(?:吧|呀|啊|呢|哦)?$/.test(raw)) return 'home';
  if (/^(?:请|麻烦|帮我|给我)?(?:(?:导航|带路)(?:去|到|前往)?|(?:去|到|前往))公司(?:吧|呀|啊|呢|哦)?$/.test(raw)) return 'company';
  return null;
}

function handleSavedPlaceNav(api, text, kind, id) {
  if (id !== turn) return false;
  invalidateNav();
  let cfg = {};
  try { cfg = api.config.get() || {}; } catch (_) {}
  const isHome = kind === 'home';
  const addr = String((isHome ? cfg.home_address : cfg.company_address) || '').trim();
  const label = isHome ? '家' : '公司';
  const pushReply = (reply, ok) => {
    lastNavOutcome = { expiresAt: Date.now() + 8000, count: 1, ok: !!ok, name: label };
    chatHistory.push({ role: 'user', content: String(text || '') }, { role: 'assistant', content: reply });
    listening = false;
    thinking = false;
    speaking = true;
    broadcastState(api);
    render(ctx.el, api);
    safeSpeak(api, reply, true);
    try { api.toast(reply); } catch (_) {}
  };
  if (!addr) {
    pushReply('还没有设置' + label + '地址，请先说“设置' + label + '地址为……”或在设置中填写。', false);
    return true;
  }
  let res = null, errText = '';
  try {
    res = api.pip.navigate(addr, 0, 0, cfg.nav_map || 'baidu');
  } catch (e) {
    errText = (e && e.message) ? e.message : String(e || '导航接口异常');
  }
  if (typeof res === 'string') {
    try { res = JSON.parse(res); } catch (_) { res = null; }
  }
  const ok = !!(res && typeof res === 'object' && res.ok);
  if (ok) {
    pushReply('已发送导航到' + label + '。', true);
  } else {
    const reason = errText || (res && typeof res === 'object' && (res.error || res.message)) || '请稍后重试';
    pushReply('导航发送失败：' + reason + '。', false);
  }
  return true;
}

function normalizeActionResult(res) {
  if (typeof res === 'string') {
    const s = res.trim();
    if (!s) return { ok: false, error: '车控接口无返回结果' };
    try {
      const parsed = JSON.parse(s);
      if (parsed && typeof parsed === 'object') return parsed;
    } catch (_) {}
    return { ok: false, error: s };
  }
  if (res && typeof res === 'object') return res;
  if (typeof res === 'boolean') return res ? { ok: true } : { ok: false, error: '车辆未接受请求' };
  return { ok: false, error: '车控接口无返回结果' };
}

function normalizeVolumeResult(out, value) {
  if (out && typeof out === 'object') return out;
  if (typeof out === 'number') {
    if (out >= 0) return { ok: true, volume: out };
    return { ok: false, error: '音量调节失败' };
  }
  if (typeof out === 'boolean') return out ? { ok: true, volume: value } : { ok: false, error: '音量调节失败' };
  return { ok: false, error: '音量接口无返回结果' };
}

async function toolOpenApp(api, args) {
  const name = String(args && args.name != null ? args.name : '').trim();
  if (!name) return { ok: false, error: '缺少应用名称' };
  let fn = null, owner = null;
  if (api && typeof api.launchApp === 'function') { fn = api.launchApp; owner = api; }
  else if (api && api.system && typeof api.system.openApp === 'function') { fn = api.system.openApp; owner = api.system; }
  if (!fn) return { ok: false, error: '缺少应用启动接口' };
  try {
    const res = await fn.call(owner, name);
    if (typeof res === 'string') {
      const s = res.trim();
      if (!s) return { ok: false, error: '无法打开应用：' + name };
      try {
        const parsed = JSON.parse(s);
        if (parsed && typeof parsed === 'object') return parsed;
      } catch (_) {}
      return { ok: true, name, message: s };
    }
    if (res && typeof res === 'object') return res;
    if (res === true) return { ok: true, name };
    if (res === false || res == null) return { ok: false, error: '无法打开应用：' + name };
    return { ok: !!res, name };
  } catch (e) {
    return { ok: false, error: (e && e.message) ? e.message : String(e || '打开应用失败') };
  }
}

function toolResolveEnabled(args, defVal) {
  if (args.enabled !== undefined && args.enabled !== null) return !!args.enabled;
  if (args.mode !== undefined && args.mode !== null) {
    const m = String(args.mode).trim().toLowerCase();
    if (['on', 'open', 'true', '1', '开', '打开', '开启'].indexOf(m) >= 0) return true;
    if (['off', 'close', 'false', '0', '关', '关闭', '关掉'].indexOf(m) >= 0) return false;
  }
  if (args.value !== undefined && args.value !== null) {
    const n = Number(args.value);
    if (Number.isFinite(n)) return n !== 0;
  }
  return defVal;
}

async function toolCarControl(api, args) {
  args = args || {};
  const action = String(args.action != null ? args.action : '').trim();
  if (!CAR_CONTROL_ACTIONS.includes(action)) return { ok: false, error: '不支持的车辆控制项：' + (action || '未知') };
  if (action === 'volume') {
    const volume = Number(args.value);
    if (!Number.isFinite(volume)) return { ok: false, error: '缺少有效音量值' };
    if (!api || !api.music || typeof api.music.setVolume !== 'function') return { ok: false, error: '缺少音量控制接口' };
    try {
      const out = await api.music.setVolume(3, volume);
      return normalizeVolumeResult(out, volume);
    } catch (e) {
      return { ok: false, error: (e && e.message) ? e.message : String(e || '音量调节失败') };
    }
  }
  if (!api || !api.byd || typeof api.byd.action !== 'function') return { ok: false, error: '缺少车控接口' };
  const callByd = async (act, params) => {
    try {
      const res = await api.byd.action(act, params);
      return normalizeActionResult(res);
    } catch (e) {
      return { ok: false, error: (e && e.message) ? e.message : String(e || '车控接口异常') };
    }
  };
  if (action === 'drl') {
    const on = toolResolveEnabled(args, undefined);
    if (on === undefined) return { ok: false, error: '缺少日行灯开关状态（enabled）' };
    return await callByd('drl', { enabled: !!on });
  }
  if (action === 'headlight_height') {
    const rawLv = args.level !== undefined && args.level !== null ? args.level : args.value;
    const lv = Number(rawLv);
    if (!Number.isFinite(lv) || lv < 0 || lv > 5) return { ok: false, error: '前照灯高度仅支持 0 到 5 档' };
    const snapped = Math.round(lv * 2) / 2;
    const res = await callByd('headlight_height', { level: snapped });
    if (res && res.ok) lastHeadlightAt = Date.now();
    return res;
  }
  if (action === 'ac_power' || action === 'ac_cool' || action === 'front_defrost' || action === 'mirror_heat') {
    const enabled = toolResolveEnabled(args, true);
    return await callByd(action, { enabled: !!enabled });
  }
  if (action === 'ac_cycle') {
    let mode = '';
    if (args.mode !== undefined && args.mode !== null) {
      const m = String(args.mode).trim().toLowerCase();
      if (m === 'inner' || m === 'inside' || m === '内循环') mode = 'inner';
      else if (m === 'outer' || m === 'outside' || m === '外循环') mode = 'outer';
    }
    if (!mode && args.enabled !== undefined && args.enabled !== null) mode = args.enabled ? 'inner' : 'outer';
    if (!mode && args.value !== undefined && args.value !== null) mode = Number(args.value) ? 'inner' : 'outer';
    if (!mode) return { ok: false, error: '缺少循环模式（inner 或 outer）' };
    return await callByd('ac_cycle', { mode: mode, inner: mode === 'inner' });
  }
  if (action === 'ac_temp' || action === 'ac_pass_temp') {
    const raw = args.value !== undefined && args.value !== null ? args.value : args.level;
    const v = Number(raw);
    if (!Number.isFinite(v) || v < 17 || v > 33) return { ok: false, error: '空调温度仅支持 17 到 33 度' };
    return await callByd(action, { value: Math.round(v) });
  }
  if (action === 'ac_wind') {
    const raw = args.level !== undefined && args.level !== null ? args.level : args.value;
    const lv = Number(raw);
    if (!Number.isFinite(lv) || lv < 1 || lv > 7) return { ok: false, error: '风量仅支持 1 到 7 档' };
    return await callByd('ac_wind', { level: Math.round(lv), value: Math.round(lv) });
  }
  if (action === 'ac_wind_mode') {
    const raw = args.mode !== undefined && args.mode !== null ? args.mode : args.value;
    const mode = String(raw == null ? '' : raw).trim().toLowerCase();
    const valid = ['face', 'foot', 'feet', 'glass', 'face_foot', 'face_feet', 'foot_glass', 'feet_glass', 'all', 'face_glass', 'feet_glass'];
    if (!mode || valid.indexOf(mode) < 0) return { ok: false, error: '无效的风向模式' };
    return await callByd('ac_wind_mode', { mode: mode });
  }
  const params = {};
  if (args.enabled !== undefined) params.enabled = !!args.enabled;
  if (args.level !== undefined) {
    const n = Number(args.level);
    if (!Number.isFinite(n)) return { ok: false, error: '无效的档位' };
    params.level = n;
  }
  if (args.value !== undefined) {
    const n = Number(args.value);
    if (!Number.isFinite(n)) return { ok: false, error: '无效的数值' };
    params.value = n;
  }
  if (args.mode !== undefined) params.mode = String(args.mode);
  return await callByd(action, params);
}

function readTelemetrySafe(api) {
  try {
    if (api && api.byd && typeof api.byd.telemetry === 'function') {
      const t = api.byd.telemetry();
      if (t && typeof t === 'object') return t;
    }
  } catch (_) {}
  return {};
}

function telNumber(tel, key) {
  if (!tel || tel[key] === undefined || tel[key] === null || tel[key] === '') return null;
  const n = Number(tel[key]);
  return Number.isFinite(n) ? n : null;
}

function kvNumber(api, key) {
  try {
    const raw = api && api.kv ? api.kv.get(key, '') : '';
    if (raw === undefined || raw === null || String(raw).trim() === '') return null;
    const n = Number(raw);
    return Number.isFinite(n) ? n : null;
  } catch (_) {
    return null;
  }
}

function kvString(api, key, defVal) {
  try {
    const raw = api && api.kv ? api.kv.get(key, defVal) : '';
    const s = String(raw == null ? '' : raw).trim();
    return s || defVal;
  } catch (_) {
    return defVal;
  }
}

function localDateParts(d) {
  const p2 = function (n) { return String(n).padStart(2, '0'); };
  return {
    ymd: d.getFullYear() + '-' + p2(d.getMonth() + 1) + '-' + p2(d.getDate()),
    hm: p2(d.getHours()) + ':' + p2(d.getMinutes()),
    week: ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'][d.getDay()]
  };
}

function parseLocalYmd(s) {
  const m = /^(\d{4})-(\d{1,2})-(\d{1,2})/.exec(String(s == null ? '' : s).trim());
  if (!m) return null;
  const d = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]));
  return isNaN(d.getTime()) ? null : d;
}

function daysUntilYmd(s) {
  const d = parseLocalYmd(s);
  if (!d) return null;
  const now = new Date();
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  return Math.round((d.getTime() - today.getTime()) / 86400000);
}

function addDaysYmd(days) {
  const now = new Date();
  const d = new Date(now.getFullYear(), now.getMonth(), now.getDate() + days);
  return localDateParts(d).ymd;
}

function toolGetMaintenanceInfo(api) {
  const tel = readTelemetrySafe(api);
  let bydKm = telNumber(tel, 'maintRemainKm');
  if (bydKm === null || bydKm < 0 || bydKm > 20000) bydKm = null;
  let bydHevKm = telNumber(tel, 'maintRemainHevKm');
  if (bydHevKm === null || bydHevKm < 0 || bydHevKm > 20000) bydHevKm = null;
  let bydDays = telNumber(tel, 'maintRemainDays');
  if (bydDays === null || bydDays < 0 || bydDays > 990) bydDays = null;
  const totalKm = telNumber(tel, 'totalKm');
  const hevKm = telNumber(tel, 'hevKm');
  const evKm = telNumber(tel, 'evKm');
  const totalInterval = (kvNumber(api, 'car.maint_total_interval') || 10000);
  const hevInterval = (kvNumber(api, 'car.maint_hev_interval') || 7500);
  const planNextTotal = kvNumber(api, 'car.maint_next_total_km');
  const planNextHev = kvNumber(api, 'car.maint_next_hev_km');
  const planNextDate = kvString(api, 'car.maint_next_date', '');
  const normalizedDate = planNextDate && parseLocalYmd(planNextDate) ? String(planNextDate).trim() : null;
  const remainTotal = (planNextTotal !== null && totalKm !== null) ? Math.round((planNextTotal - totalKm) * 10) / 10 : null;
  const remainHev = (planNextHev !== null && hevKm !== null) ? Math.round((planNextHev - hevKm) * 10) / 10 : null;
  const remainDays = normalizedDate ? daysUntilYmd(normalizedDate) : null;
  const hasByd = bydKm !== null || bydHevKm !== null || bydDays !== null;
  const hasPlan = planNextTotal !== null || planNextHev !== null || normalizedDate !== null;
  const result = {
    ok: true,
    byd_remain_km: bydKm,
    byd_remain_hev_km: bydHevKm,
    byd_remain_days: bydDays,
    total_km: totalKm,
    hev_km: hevKm,
    ev_km: evKm,
    plan_next_total_km: planNextTotal,
    plan_remain_total_km: remainTotal,
    plan_next_hev_km: planNextHev,
    plan_remain_hev_km: remainHev,
    plan_next_date: normalizedDate,
    plan_remain_days: remainDays,
    total_interval_km: totalInterval,
    hev_interval_km: hevInterval,
    needs_plan_setup: !(hasByd || hasPlan)
  };
  if (!hasByd && !hasPlan && (totalKm !== null || hevKm !== null)) {
    const ref = {};
    if (totalKm !== null) ref.total_remain_km = Math.round(totalInterval - (totalKm % totalInterval));
    if (hevKm !== null) ref.hev_remain_km = Math.round(hevInterval - (hevKm % hevInterval));
    ref.total_interval_km = totalInterval;
    ref.hev_interval_km = hevInterval;
    ref.note = '原车仪表未读到保养剩余里程/天数，且本地未设置保养计划，以上数值按 DM-i 标准周期（HEV ' + hevInterval + 'km / 总里程 ' + totalInterval + 'km）估算';
    result.reference_estimate = ref;
  }
  if (result.needs_plan_setup) {
    result.hint = '请告诉用户当前真实总里程与 HEV 里程，并说明可以语音说“下次保养设为XX公里”或“我刚做完保养”来精准记录保养计划。';
  }
  return result;
}

function toolSetMaintenancePlan(api, args) {
  args = args || {};
  const updated = [];
  let totalInterval = kvNumber(api, 'car.maint_total_interval');
  if (totalInterval === null || totalInterval <= 0) totalInterval = 10000;
  let hevInterval = kvNumber(api, 'car.maint_hev_interval');
  if (hevInterval === null || hevInterval <= 0) hevInterval = 7500;
  if (args.total_interval !== undefined && args.total_interval !== null && args.total_interval !== '') {
    const n = Number(args.total_interval);
    if (!Number.isFinite(n) || n <= 0) return { ok: false, error: '保养总里程周期必须为正数' };
    totalInterval = Math.round(n);
    api.kv.set('car.maint_total_interval', String(totalInterval));
    updated.push('car.maint_total_interval');
  }
  if (args.hev_interval !== undefined && args.hev_interval !== null && args.hev_interval !== '') {
    const n = Number(args.hev_interval);
    if (!Number.isFinite(n) || n <= 0) return { ok: false, error: 'HEV 保养周期必须为正数' };
    hevInterval = Math.round(n);
    api.kv.set('car.maint_hev_interval', String(hevInterval));
    updated.push('car.maint_hev_interval');
  }
  let nextTotal = kvNumber(api, 'car.maint_next_total_km');
  let nextHev = kvNumber(api, 'car.maint_next_hev_km');
  let nextDate = kvString(api, 'car.maint_next_date', '');
  if (args.just_maintained === true) {
    const tel = readTelemetrySafe(api);
    const totalKm = telNumber(tel, 'totalKm');
    const hevKm = telNumber(tel, 'hevKm');
    if (totalKm !== null) {
      nextTotal = Math.round(totalKm + totalInterval);
      api.kv.set('car.maint_next_total_km', String(nextTotal));
      updated.push('car.maint_next_total_km');
    }
    if (hevKm !== null) {
      nextHev = Math.round(hevKm + hevInterval);
      api.kv.set('car.maint_next_hev_km', String(nextHev));
      updated.push('car.maint_next_hev_km');
    }
    nextDate = addDaysYmd(180);
    api.kv.set('car.maint_next_date', nextDate);
    updated.push('car.maint_next_date');
  }
  if (args.next_total_km !== undefined && args.next_total_km !== null && args.next_total_km !== '') {
    const n = Number(args.next_total_km);
    if (!Number.isFinite(n) || n < 0) return { ok: false, error: '下次保养总里程无效' };
    nextTotal = Math.round(n);
    api.kv.set('car.maint_next_total_km', String(nextTotal));
    updated.push('car.maint_next_total_km');
  }
  if (args.next_hev_km !== undefined && args.next_hev_km !== null && args.next_hev_km !== '') {
    const n = Number(args.next_hev_km);
    if (!Number.isFinite(n) || n < 0) return { ok: false, error: '下次 HEV 保养里程无效' };
    nextHev = Math.round(n);
    api.kv.set('car.maint_next_hev_km', String(nextHev));
    updated.push('car.maint_next_hev_km');
  }
  if (args.next_date !== undefined && args.next_date !== null && args.next_date !== '') {
    const s = String(args.next_date).trim();
    if (!parseLocalYmd(s)) return { ok: false, error: '下次保养日期格式应为 YYYY-MM-DD' };
    nextDate = s;
    api.kv.set('car.maint_next_date', nextDate);
    updated.push('car.maint_next_date');
  }
  if (!updated.length && args.just_maintained !== true) return { ok: false, error: '缺少保养计划参数' };
  const plan = {
    next_total_km: nextTotal,
    next_hev_km: nextHev,
    next_date: nextDate || null,
    total_interval: totalInterval,
    hev_interval: hevInterval
  };
  return {
    ok: true,
    just_maintained: args.just_maintained === true,
    updated: updated,
    next_total_km: nextTotal,
    next_hev_km: nextHev,
    next_date: nextDate || null,
    total_interval: totalInterval,
    hev_interval: hevInterval,
    plan_next_total_km: nextTotal,
    plan_next_hev_km: nextHev,
    plan_next_date: nextDate || null,
    total_interval_km: totalInterval,
    hev_interval_km: hevInterval,
    plan: plan
  };
}

function toolGetVehicleStatus(api) {
  const tel = readTelemetrySafe(api);
  let maintKm = telNumber(tel, 'maintRemainKm');
  if (maintKm === null || maintKm < 0 || maintKm > 20000) maintKm = null;
  let maintHevKm = telNumber(tel, 'maintRemainHevKm');
  if (maintHevKm === null || maintHevKm < 0 || maintHevKm > 20000) maintHevKm = null;
  let maintDays = telNumber(tel, 'maintRemainDays');
  if (maintDays === null || maintDays < 0 || maintDays > 990) maintDays = null;
  const drlOn = tel && typeof tel.drlOn === 'boolean' ? tel.drlOn : null;
  const headlightLevel = telNumber(tel, 'headlightLevel');
  const out = {
    ok: true,
    soc: telNumber(tel, 'soc'),
    ev_range_km: telNumber(tel, 'evRange'),
    fuel_range_km: telNumber(tel, 'fuelRange'),
    fuel_percent: telNumber(tel, 'fuelPercent'),
    total_km: telNumber(tel, 'totalKm'),
    hev_km: telNumber(tel, 'hevKm'),
    ev_km: telNumber(tel, 'evKm'),
    speed_kmh: telNumber(tel, 'speed'),
    tyre_fl: telNumber(tel, 'tyreFL'),
    tyre_fr: telNumber(tel, 'tyreFR'),
    tyre_rl: telNumber(tel, 'tyreRL'),
    tyre_rr: telNumber(tel, 'tyreRR'),
    inner_temp: telNumber(tel, 'innerTemp'),
    outer_temp: telNumber(tel, 'outerTemp'),
    ac_on: tel && typeof tel.acOn === 'boolean' ? tel.acOn : null,
    ac_temp: telNumber(tel, 'acTemp'),
    ac_pass_temp: telNumber(tel, 'acPassTemp'),
    ac_cool: tel && typeof tel.acCool === 'boolean' ? tel.acCool : null,
    ac_cycle_inner: tel && typeof tel.acCycleInner === 'boolean' ? tel.acCycleInner : null,
    ac_wind: telNumber(tel, 'acWind'),
    ac_wind_mode: tel && tel.acWindMode != null ? String(tel.acWindMode) : null,
    front_defrost: tel && typeof tel.frontDefrost === 'boolean' ? tel.frontDefrost : null,
    drl_on: drlOn,
    headlight_level: headlightLevel,
    soc_target: telNumber(tel, 'socTarget'),
    soc_mode: tel && tel.socMode != null ? String(tel.socMode) : null,
    regen_mode: tel && tel.regenMode != null ? String(tel.regenMode) : null,
    maint_remain_km: maintKm,
    maint_remain_hev_km: maintHevKm,
    maint_remain_days: maintDays,
    last50_elec_phm: telNumber(tel, 'last50ElecPhm'),
    last50_fuel_phm: telNumber(tel, 'last50FuelPhm'),
    total_elec_kwh: telNumber(tel, 'totalElecKwh'),
    total_fuel_l: telNumber(tel, 'totalFuelL'),
    trip_km: telNumber(tel, 'tripKm'),
    trip_hev_km: telNumber(tel, 'tripHevKm'),
    trip_elec_kwh: telNumber(tel, 'tripElecKwh'),
    trip_fuel_l: telNumber(tel, 'tripFuelL'),
    drlOn: drlOn,
    drl: drlOn,
    headlightLevel: headlightLevel,
    headlight_height: headlightLevel,
    maintRemainKm: maintKm,
    maintRemainHevKm: maintHevKm,
    maintRemainDays: maintDays,
    last50ElecPhm: telNumber(tel, 'last50ElecPhm'),
    last50FuelPhm: telNumber(tel, 'last50FuelPhm'),
    totalElecKwh: telNumber(tel, 'totalElecKwh'),
    totalFuelL: telNumber(tel, 'totalFuelL'),
    tripKm: telNumber(tel, 'tripKm'),
    tripHevKm: telNumber(tel, 'tripHevKm'),
    tripElecKwh: telNumber(tel, 'tripElecKwh'),
    tripFuelL: telNumber(tel, 'tripFuelL')
  };
  return out;
}

function parseDirectCarControl(api, text) {
  let raw = String(text == null ? '' : text).trim();
  if (!raw) return null;
  raw = raw.replace(/^[，,。.!！?？\s]+|[，,。.!！?？\s]+$/g, '');
  if (!raw || raw.length > 48) return null;
  if (/^(?:原车助手|原车语音|让原车)/.test(raw)) return null;
  if (/(?:怎么|如何|为什么|能不能|可不可以|多少|几度|什么|吗[？?]?$|[？?]$)/.test(raw)) return null;
  let s = raw.replace(/^(?:请|麻烦|帮我|给我|小迪)+[，,\s]*/, '').replace(/[吧呀啊呢哦]+$/g, '').trim();
  if (!s) return null;
  const cnNum = { '零': 0, '〇': 0, '一': 1, '二': 2, '两': 2, '三': 3, '四': 4, '五': 5 };
  const parseLv = function (ch) {
    if (/^[0-5]$/.test(ch)) return Number(ch);
    if (Object.prototype.hasOwnProperty.call(cnNum, ch)) return cnNum[ch];
    return NaN;
  };
  if (/(日行灯|日间行车灯)/.test(s)) {
    if (/(打开|开启|开)/.test(s) && !/(关闭|关掉|关)/.test(s)) return { action: 'drl', params: { enabled: true }, reply: '已为您打开日行灯' };
    if (/(关闭|关掉|关)/.test(s)) return { action: 'drl', params: { enabled: false }, reply: '已为您关闭日行灯' };
  }
  const lightMention = /(前照灯|大灯|前大灯|车灯)/.test(s);
  const heightMention = /(高度|角度|照射高度)/.test(s);
  const restoreWord = /(恢复|调回|归零|回到|还原|复位)/.test(s);
  const zeroCue = /(0\s*档|零\s*档|归零|0\s*位|零\s*位)/.test(s);
  const recentHeadlight = lastHeadlightAt > 0 && (Date.now() - lastHeadlightAt) < 180000;
  const otherControlWord = /(空调|温度|风量|风向|循环|座椅|车窗|音量|蓝牙|wifi|屏幕|保电|回收|除雾|后视镜|日行灯|放电|远近光|标识)/i.test(s);
  const bareRestore = !lightMention && !otherControlWord && restoreWord &&
    (recentHeadlight || (zeroCue && /(恢复|调回|归零|回到)/.test(s)));
  const lightCtx = lightMention && (heightMention || /档|位/.test(s) || restoreWord || zeroCue);
  if (lightCtx || bareRestore) {
    const halfCue = /半档|半格|0\.5|零点五/.test(s);
    const relUp = /(调高|升高|高一档|向上|往上|高半档|加一档|加半档|升一档|升半档)/.test(s);
    const relDown = /(调低|降低|低一档|向下|往下|低半档|减一档|减半档|降一档|降半档)/.test(s);
    if (relUp || relDown) {
      const tel = readTelemetrySafe(api);
      let cur = telNumber(tel, 'headlightLevel');
      if (cur === null || !Number.isFinite(cur)) cur = 0;
      cur = Math.round(cur * 2) / 2;
      const step = halfCue ? 0.5 : 1;
      let lv = Math.round((cur + (relUp ? step : -step)) * 2) / 2;
      if (lv < 0) lv = 0;
      if (lv > 5) lv = 5;
      lastHeadlightAt = Date.now();
      return { action: 'headlight_height', params: { level: lv }, reply: '已为您将前照灯高度调到 ' + lv + ' 档' };
    }
    let lv = NaN;
    const cnHalf = s.match(/([零〇一二两三四五])\s*点\s*([零五])/);
    const numHalf = s.match(/([0-5])\s*[.．]\s*([0-9])/);
    const cnLevel = s.match(/([零〇一二两三四五])\s*档/);
    const numLevel = s.match(/([0-5])\s*档/);
    if (cnHalf) {
      lv = cnNum[cnHalf[1]] + (cnHalf[2] === '五' ? 0.5 : 0);
    } else if (numHalf) {
      lv = Math.round(Number(numHalf[1] + '.' + numHalf[2]) * 2) / 2;
    } else if (numLevel) {
      lv = Number(numLevel[1]);
    } else if (cnLevel) {
      lv = cnNum[cnLevel[1]];
    } else {
      const m = s.match(/(?:高度|角度|照射高度|前照灯|大灯)[^0-5零〇一二两三四五]{0,8}([0-5零〇一二两三四五])/);
      if (m) {
        if (/^[0-5]$/.test(m[1])) lv = Number(m[1]);
        else if (Object.prototype.hasOwnProperty.call(cnNum, m[1])) lv = cnNum[m[1]];
      }
    }
    if (!Number.isFinite(lv) && restoreWord && (lightMention || bareRestore || recentHeadlight)) lv = 0;
    if (Number.isFinite(lv) && lv >= 0 && lv <= 5) {
      lv = Math.round(lv * 2) / 2;
      if (lv < 0) lv = 0;
      if (lv > 5) lv = 5;
      lastHeadlightAt = Date.now();
      return { action: 'headlight_height', params: { level: lv }, reply: '已为您将前照灯高度调到 ' + lv + ' 档' };
    }
  }
  if (/(制冷|空调\s*ac|\bac\b|a\/c)/i.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'ac_cool', params: { enabled: false }, reply: '已为您关闭空调制冷' };
    if (/(打开|开启|开)/.test(s)) return { action: 'ac_cool', params: { enabled: true }, reply: '已为您打开空调制冷' };
  }
  if (/(空调|温度)/.test(s)) {
    const pass = /副驾|副驾驶|后排/.test(s);
    const tm = s.match(/(?:空调|温度)[^0-9]{0,10}(\d{1,2})\s*(?:度|℃)?/);
    if (tm) {
      const v = Number(tm[1]);
      if (Number.isFinite(v) && v >= 17 && v <= 33) {
        return { action: pass ? 'ac_pass_temp' : 'ac_temp', params: { value: v }, reply: '已为您将' + (pass ? '副驾' : '空调') + '温度调到 ' + v + ' 度' };
      }
    }
    if (!/(风量|风速|风向|出风|吹|除雾|循环)/.test(s)) {
      if (/(打开|开启|开)/.test(s) && !/(关闭|关掉|关)/.test(s)) return { action: 'ac_power', params: { enabled: true }, reply: '已为您打开空调' };
      if (/(关闭|关掉|关)/.test(s)) return { action: 'ac_power', params: { enabled: false }, reply: '已为您关闭空调' };
    }
  }
  if (/(风量|风速|风力)/.test(s)) {
    const wm = s.match(/(?:风量|风速|风力)[^0-9一二三四五六七]{0,10}([1-7一二三四五六七])/);
    if (wm) {
      const map = { '一': 1, '二': 2, '三': 3, '四': 4, '五': 5, '六': 6, '七': 7 };
      const lv = /^[1-7]$/.test(wm[1]) ? Number(wm[1]) : map[wm[1]];
      if (lv >= 1 && lv <= 7) return { action: 'ac_wind', params: { level: lv, value: lv }, reply: '已为您将风量调到 ' + lv + ' 档' };
    }
  }
  if (/(风向|出风|吹风)/.test(s) || /(?:切换|调到|调成|改为).*(?:吹脸|吹脚|吹玻璃|吹面)/.test(s)) {
    if (/(吹脸吹脚|吹面吹脚|脸脚)/.test(s)) return { action: 'ac_wind_mode', params: { mode: 'face_feet' }, reply: '已为您切换到吹脸吹脚模式' };
    if (/(吹脚吹玻璃|脚和玻璃)/.test(s)) return { action: 'ac_wind_mode', params: { mode: 'feet_glass' }, reply: '已为您切换到吹脚吹玻璃模式' };
    if (/吹玻璃/.test(s)) return { action: 'ac_wind_mode', params: { mode: 'glass' }, reply: '已为您切换到吹玻璃模式' };
    if (/(吹脚|吹腿)/.test(s)) return { action: 'ac_wind_mode', params: { mode: 'feet' }, reply: '已为您切换到吹脚模式' };
    if (/(吹脸|吹面)/.test(s)) return { action: 'ac_wind_mode', params: { mode: 'face' }, reply: '已为您切换到吹脸模式' };
  }
  if (/内循环/.test(s)) {
    if (/(关闭|关掉|关|外循环)/.test(s)) return { action: 'ac_cycle', params: { mode: 'outer', inner: false }, reply: '已为您切换到外循环' };
    return { action: 'ac_cycle', params: { mode: 'inner', inner: true }, reply: '已为您切换到内循环' };
  }
  if (/外循环/.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'ac_cycle', params: { mode: 'inner', inner: true }, reply: '已为您切换到内循环' };
    return { action: 'ac_cycle', params: { mode: 'outer', inner: false }, reply: '已为您切换到外循环' };
  }
  if (/座椅/.test(s) && /(加热|通风)/.test(s)) {
    const pass = /副驾|副驾驶/.test(s);
    const isHeat = /加热/.test(s);
    const act = (pass ? 'passenger_seat_' : 'driver_seat_') + (isHeat ? 'heat' : 'vent');
    const label = (pass ? '副驾' : '主驾') + '座椅' + (isHeat ? '加热' : '通风');
    if (/(关闭|关掉|关)/.test(s)) return { action: act, params: { enabled: false, level: 0 }, reply: '已为您关闭' + label };
    let lv = 2;
    if (/(1档|一档|低档)/.test(s)) lv = 1;
    else if (/(2档|二档|两档|高档)/.test(s)) lv = 2;
    if (/(打开|开启|开|调到|调成|1档|一档|2档|二档|两档|高档|低档)/.test(s)) {
      return { action: act, params: { enabled: true, level: lv }, reply: '已为您打开' + label + ' ' + lv + ' 档' };
    }
  }
  if (/前(?:挡风玻璃|挡风|风挡|玻璃)?除(?:雾|霜)/.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'front_defrost', params: { enabled: false }, reply: '已为您关闭前除雾' };
    if (/(打开|开启|开)/.test(s)) return { action: 'front_defrost', params: { enabled: true }, reply: '已为您打开前除雾' };
  }
  if (/后视镜(?:加热|除雾|除霜)/.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'mirror_heat', params: { enabled: false }, reply: '已为您关闭后视镜加热' };
    if (/(打开|开启|开)/.test(s)) return { action: 'mirror_heat', params: { enabled: true }, reply: '已为您打开后视镜加热' };
  }
  if (/(保电|soc)/i.test(s) && !/(模式|强制|智能)/.test(s)) {
    const sm = s.match(/(\d{1,3})\s*%?/);
    if (sm) {
      let v = Number(sm[1]);
      if (Number.isFinite(v) && v > 0 && v <= 100) {
        if (v < 15) v = 15;
        if (v > 70) v = 70;
        return { action: 'soc_target', params: { value: v }, reply: '已为您将保电目标设为 ' + v + '%' };
      }
    }
  }
  if (/(强制保电)/.test(s)) return { action: 'soc_mode', params: { mode: 'force' }, reply: '已为您切换到强制保电' };
  if (/(智能保电)/.test(s)) return { action: 'soc_mode', params: { mode: 'smart' }, reply: '已为您切换到智能保电' };
  if (/回收/.test(s)) {
    if (/(较大|高|强|最强)/.test(s)) return { action: 'regen_mode', params: { mode: 'high' }, reply: '已为您切换到较大能量回收' };
    if (/(标准|普通|中等|低)/.test(s)) return { action: 'regen_mode', params: { mode: 'standard' }, reply: '已为您切换到标准能量回收' };
  }
  if (/(对外放电|vtol|放电)/i.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'vtol', params: { enabled: false }, reply: '已为您关闭对外放电' };
    if (/(打开|开启|开)/.test(s)) return { action: 'vtol', params: { enabled: true }, reply: '已为您打开对外放电' };
  }
  if (/(智能远近光|自动远近光|hma)/i.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'hma', params: { enabled: false }, reply: '已为您关闭智能远近光' };
    if (/(打开|开启|开)/.test(s)) return { action: 'hma', params: { enabled: true }, reply: '已为您打开智能远近光' };
  }
  if (/(交通标识识别|交通标志识别|标识识别|tsr)/i.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'tsr', params: { enabled: false }, reply: '已为您关闭交通标识识别' };
    if (/(打开|开启|开)/.test(s)) return { action: 'tsr', params: { enabled: true }, reply: '已为您打开交通标识识别' };
  }
  if (/息屏|关屏|关闭屏幕/.test(s)) return { action: 'screen', params: { enabled: false }, reply: '已为您关闭屏幕' };
  if (/(亮屏|打开屏幕|开启屏幕)/.test(s)) return { action: 'screen', params: { enabled: true }, reply: '已为您打开屏幕' };
  if (/蓝牙/.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'bluetooth', params: { enabled: false }, reply: '已为您关闭蓝牙' };
    if (/(打开|开启|开)/.test(s)) return { action: 'bluetooth', params: { enabled: true }, reply: '已为您打开蓝牙' };
  }
  if (/(wifi|wi-fi|无线网|无线网络)/i.test(s)) {
    if (/(关闭|关掉|关)/.test(s)) return { action: 'wifi', params: { enabled: false }, reply: '已为您关闭 WiFi' };
    if (/(打开|开启|开)/.test(s)) return { action: 'wifi', params: { enabled: true }, reply: '已为您打开 WiFi' };
  }
  return null;
}

async function tryDirectCarControl(api, text) {
  const raw = String(text == null ? '' : text).trim();
  if (!raw) return null;
  if (!api || !api.byd || typeof api.byd.action !== 'function') return null;
  if (/^(?:原车助手|原车语音|让原车)/.test(raw)) return null;
  const plan = parseDirectCarControl(api, raw);
  if (!plan) return null;
  let res = null;
  try {
    res = api.byd.action(plan.action, plan.params);
    if (res && typeof res.then === 'function') res = await res;
  } catch (_) {
    return null;
  }
  if (typeof res === 'string') {
    try { res = JSON.parse(res); } catch (_) { return null; }
  }
  if (!res || typeof res !== 'object') return null;
  if (res.ok !== true) {
    const err = String(res.error || res.message || '车辆未接受请求').trim();
    return { action: plan.action, params: plan.params, reply: '操作未成功：' + err, result: res, ok: false };
  }
  return { action: plan.action, params: plan.params, reply: plan.reply, result: res, ok: true };
}

function withDefaultCityForWeather(api, query) {
  const q = String(query == null ? '' : query).trim();
  if (!q) return q;
  let city = '西安';
  try {
    const c = String(api.kv.get('weather.city', '西安') || '').trim();
    if (c) city = c;
  } catch (_) {}
  if (/^(?:请|帮我|查一下|查查|搜索|搜一下)?(?:今天|今日|明天|后天|现在|目前|今晚|今夜|这周|本周|周末)?(?:的)?(?:天气|气温|温度|天气预报|下雨|下雪|空气质量|冷不冷|热不热)(?:怎么样|如何|多少度|多少|预报|情况)?[？?。!！]*$/.test(q)) {
    return city + q;
  }
  return q;
}

async function handleQuery(api, text) {
  const id=++turn;
  clearChatCloseTimer();
  if(listening){listening=false;try{api.speech.stopAsr(false);}catch(_){}}
  if(speaking){speaking=false;try{api.speech.stopTts();}catch(_){}}
  const word=(api.config.get().wake_word||'').trim();
  text=String(text == null ? '' : text).trim();
  if(word && text.startsWith(word)) text=text.slice(word.length).replace(/^[，,。!！\s]+/,'');
  activeUserText = text;
  if(!text){startListen(api);return;}

  if (!phoneMode) {
    if (isStopNavCommand(text)) {
      await handleStopNavVoice(api, text, id);
      return;
    }
    let expiredNow = false;
    if (navSession && Date.now() > navSession.expiresAt) {
      expireNavSession(api, navSession);
      expiredNow = true;
    }
    const savedPlace = parseSavedPlaceIntent(text);
    if (savedPlace) {
      handleSavedPlaceNav(api, text, savedPlace, id);
      return;
    }
    if (navSession && pendingCandidates.length > 0) {
      const sel = parseNavSelection(text, pendingCandidates.length);
      if (sel.type === 'cancel') { replyNavCancel(api, text); return; }
      if (sel.type === 'ordinal') {
        if (sel.index >= 0 && sel.index < pendingCandidates.length) pickNavCandidate(api, sel.index, text);
        else replyInvalidNavChoice(api, text, sel.n, pendingCandidates.length);
        return;
      }
      if (sel.type === 'match') { pickNavCandidate(api, sel.index, text); return; }
      const kwPending = parseDirectNavIntent(text);
      if (kwPending) {
        invalidateNav();
        await handleDirectNavQuery(api, text, kwPending, id);
        return;
      }
      invalidateNav();
      render(ctx.el, api);
    } else if (expiredNow) {
      const kwAfter = parseDirectNavIntent(text);
      if (!kwAfter) return;
      await handleDirectNavQuery(api, text, kwAfter, id);
      return;
    }

    if (!navSession && lastNavOutcome && Date.now() <= lastNavOutcome.expiresAt) {
      const dup = parseNavSelection(text, lastNavOutcome.count);
      if ((dup.type === 'ordinal' && dup.index >= 0) || dup.type === 'match') {
        const msg = lastNavOutcome.ok
          ? ('已发送导航到' + lastNavOutcome.name + '，如需更换请重新说目的地。')
          : '刚才的导航未发送成功，请重新说目的地。';
        chatHistory.push({ role: 'user', content: text }, { role: 'assistant', content: msg });
        listening = false;
        thinking = false;
        speaking = true;
        broadcastState(api);
        render(ctx.el, api);
        safeSpeak(api, msg, true);
        return;
      }
    }

    const navKw = parseDirectNavIntent(text);
    if (navKw) {
      await handleDirectNavQuery(api, text, navKw, id);
      return;
    }

    const musicIntent = parseDirectMusicIntent(text);
    if (musicIntent) {
      let played = null;
      try {
        if (api && api.music && typeof api.music.play === 'function') {
          const out = api.music.play(musicIntent.query, musicIntent.artist, musicIntent.mode);
          played = (out && typeof out.then === 'function') ? await out : out;
        }
      } catch (_) {}
      if (id !== turn) return;
      const msg = musicIntent.reply;
      chatHistory.push({ role: 'user', content: text }, { role: 'assistant', content: msg });
      listening = false;
      thinking = false;
      speaking = true;
      broadcastState(api);
      render(ctx.el, api);
      safeSpeak(api, msg, true);
      try { api.toast(msg); } catch (_) {}
      // 兼容旧链路：仅在宿主未返回 acknowledged 回执时补一次后台模型请求，不覆盖直达播报。
      if (!played || typeof played !== 'object' || played.acknowledged === undefined) {
        try {
          const cfg = api.config.get() || {};
          const bg = api.llmChat({
            model: cfg.chat_model || 'deepseek-v4.1-flash',
            messages: [
              { role: 'system', content: '你是小迪车载 AI 助手。' },
              { role: 'user', content: text }
            ],
            temperature: 0.25,
            stream: false
          });
          if (bg && typeof bg.catch === 'function') bg.catch(function () {});
        } catch (_) {}
      }
      return;
    }

    const directCar = await tryDirectCarControl(api, text);
    if (id !== turn) return;
    if (directCar) {
      const msg = directCar.reply || '好的。';
      chatHistory.push({ role: 'user', content: text }, { role: 'assistant', content: msg });
      listening = false;
      thinking = false;
      speaking = true;
      broadcastState(api);
      render(ctx.el, api);
      safeSpeak(api, msg, true);
      try { api.toast(msg); } catch (_) {}
      return;
    }

    const oem = callOemVoice(api, text);
    if (oem && oem.handled) {
      const msg = (oem.message || '').trim() || '好的。';
      chatHistory.push({ role: 'user', content: text }, { role: 'assistant', content: msg });
      thinking = false;
      speaking = true;
      broadcastState(api);
      render(ctx.el, api);
      safeSpeak(api, msg, true);
      return;
    }
  }

  thinking = true;
  const list = phoneMode ? phoneHistory : chatHistory;
  list.push({ role: 'user', content: text });
  broadcastState(api);
  render(ctx.el, api);

  try {
    const cfg = api.config.get();
    const model = phoneMode ? (cfg.phone_model || 'hy4flash-free') : (cfg.chat_model || 'deepseek-v4.1-flash');
    const nowParts = localDateParts(new Date());
    const nowLine = '当前时间：' + nowParts.ymd + ' ' + nowParts.hm + ' ' + nowParts.week + '；默认城市：' + kvString(api, 'weather.city', '西安');
    const liveSearchRule = '凡用户问到当前日期/时间之后发生的时政、新闻、热点、天气、油价、限行、赛事、政策或任何近期实时事件，必须先调用 web_search 实时联网查询后再回答，严禁凭旧训练记忆猜测，严禁回答“无法联网”。若问天气但未提城市，自动带上默认城市（' + kvString(api, 'weather.city', '西安') + '）去搜索，例如“' + kvString(api, 'weather.city', '西安') + '今天天气”。';
    const sysPrompt = phoneMode
      ? (cfg.phone_persona || '你是温柔自然的车载语音电话陪伴助手。') + '\n' + nowLine + '\n纯口语中文简洁回答，不要用 Markdown；' + liveSearchRule
        + (phoneMemories.length ? '\n【关于用户的长期记忆】\n' + phoneMemories.slice(-PHONE_MEMORY_PROMPT_LIMIT).map(m => '- ' + m).join('\n') : '')
      : '你是小迪车载 AI 助手。' + nowLine + '。涉及车控、导航、模糊地址多选、点歌、打开应用、改设置或实时搜索时，必须真实调用工具再简洁口语回答（不用 Markdown）。'
        + liveSearchRule
        + '用户问还有多少公里/几天要保养、什么时候保养时，必须调用 get_maintenance_info；用户说刚做完保养或要记录/修改下次保养里程、HEV里程、日期时调用 set_maintenance_plan；用户问车况、胎压、电量、续航、里程、温度、空调状态、日行灯、前照灯高度时调用 get_vehicle_status。'
        + '涉及车控（日行灯开关、前照灯高度 0–5 档含 0.5 半档、空调开关/制冷/温度/风量/风向/内外循环/前除雾、后视镜加热、保电、动能回收、蓝牙、WiFi、对外放电、智能远近光、交通标识识别、屏幕、座椅加热通风、车窗、音量等）时调用 car_control。'
        + '导航或找地点必须先调用 search_nav_candidates 或 navigate_to 展示候选卡片，绝不能直接导航或跳过候选；只有用户点击右侧候选或在语音中说出编号后才由前端推送地图。当用户问「我在哪」「附近有什么」「导航去附近…」时，可先调用 get_current_location 获取实时位置，或调用 search_nav_candidates 检索候选地点；用户要退出或结束导航时调用 stop_navigation。';

    const tools = phoneMode
      ? [{ type: 'function', function: { name: 'web_search', description: '实时联网搜索时政新闻、国内国际要闻、实时天气预报、油价、限行与百科', parameters: { type: 'object', properties: { query: { type: 'string' } }, required: ['query'] } } }]
      : api.getAiTools().map(t => ({ type: 'function', function: { name: t.name, description: t.description, parameters: t.parameters } }))
          .concat([{ type: 'function', function: { name: 'web_search', description: '实时联网搜索时政新闻、国内国际要闻、实时天气预报、油价、限行、百科与近期实时事件', parameters: { type: 'object', properties: { query: { type: 'string' } }, required: ['query'] } } }]);

    const workMsgs = [{ role: 'system', content: sysPrompt }].concat(phoneMode ? list.slice(-80) : list.slice(-28));
    let finalReply = '';
    for (let round = 0; round < 4; round++) {
      if(id!==turn||!chatOpen)return;
      const body = { model, messages: workMsgs, temperature: phoneMode ? 0.72 : 0.25, stream: false };
      if (tools.length > 0 && round < 3) { body.tools = tools; body.tool_choice = 'auto'; }
      const rpc = await api.llmChat(body);
      if(id!==turn || !chatOpen)return;
      if (!rpc || !rpc.ok) throw new Error(rpc && (rpc.error || ('HTTP ' + rpc.status)) || '请求失败');
      const msg = JSON.parse(rpc.data).choices[0].message;
      if (msg.tool_calls && msg.tool_calls.length > 0) {
        workMsgs.push(msg);
        for (const tc of msg.tool_calls) {
          if(id!==turn || !chatOpen)return;
          const fn = tc.function.name;
          let args = {};
          try { args = JSON.parse(tc.function.arguments || '{}'); } catch (_) {}
          let res;
          if (fn === 'web_search') {
            const wsQuery = withDefaultCityForWeather(api, args.query || '');
            const wsOut = await api.webSearch(wsQuery);
            res = { ok: true, results: (wsOut && wsOut.data) || '' };
          } else {
            res = await api.invokeAiTool(fn, args);
          }
          workMsgs.push({ role: 'tool', tool_call_id: tc.id, content: JSON.stringify(res) });
        }
        continue;
      }
      finalReply = (msg.content || '').trim();
      break;
    }
    if(id!==turn||!chatOpen)return;
    if (!finalReply) throw new Error('未收到有效回复');
    if (!phoneMode && navSession && !navSession.consumed) {
      const session = navSession;
      const prompt = buildCandidatePrompt(session.query, session.candidates);
      const hasName = session.candidates.some(c => c.name && finalReply.indexOf(c.name) >= 0);
      if (!hasName) finalReply = finalReply + ' ' + prompt;
      session.armedListen = true;
    }
    list.push({ role: 'assistant', content: finalReply });
    if (phoneMode) {
      phoneHistory = phoneHistory.slice(-PHONE_HISTORY_LIMIT);
      savePhoneHistory(api);
      phoneTurns++;
      if (phoneTurns % 4 === 0) distillPhoneMemories(api);
    }
    thinking = false; speaking = true;
    broadcastState(api); render(ctx.el, api);
    safeSpeak(api, finalReply, !phoneMode);
  } catch (e) {
    if(id!==turn || !chatOpen)return;
    thinking = false; speaking = false;
    list.push({ role: 'assistant', content: '请求失败：' + e.message });
    broadcastState(api); render(ctx.el, api);
  }
}

return {
  mount(c) {
    loadPhoneHistory(c.api);
    loadPhoneMemories(c.api);
    c.api.registerAiTool('music_play','点歌或播放每日推荐',
      {type:'object',properties:{query:{type:'string'},artist:{type:'string'}}},
      async args=>c.api.music.play(args.query||'每日推荐',args.artist||'','search'));
    c.api.registerAiTool('music_control','暂停、播放、上一首或下一首',
      {type:'object',properties:{cmd:{type:'string',enum:['play','pause','prev','next']}},required:['cmd']},
      async args=>{if(!['play','pause','prev','next'].includes(args.cmd))return {ok:false};
        c.api.music.control(args.cmd);return {requested:true,playing:c.api.music.state().playing};});
    if (!window.__carosPipAutoBooted && c.api.kv.get('nav.auto_pip', 'true') === 'true') {
      window.__carosPipAutoBooted = true;
      const map = c.api.config.get().nav_map || 'baidu';
      bootTimers.push(setTimeout(() => c.api.pip.open(map), 3000));
      bootTimers.push(setTimeout(() => c.api.pip.open(map), 6000));
    }
    c.api.registerAiTool(
      'navigate_to',
      '搜索导航目的地并展示候选卡片（支持“家”“公司”或具体地名）；禁止直接导航，必须等待用户点击或说编号选择',
      { type: 'object', properties: { destination: { type: 'string' } }, required: ['destination'] },
      async (args) => toolProposeNav(c.api, { keyword: (args && args.destination) || '', city: (args && args.city) || '' })
    );
    c.api.registerAiTool(
      'search_nav_candidates',
      '当用户说模糊地址（如多校区大学、附近商场/厕所/加油站）时检索多个待选并在聊天窗右侧弹出待选卡片（不直接导航，等待用户选择）',
      { type: 'object', properties: { keyword: { type: 'string' }, city: { type: 'string' } }, required: ['keyword'] },
      async (args) => toolProposeNav(c.api, (args && typeof args === 'object') ? args : {})
    );
    c.api.registerAiTool(
      'stop_navigation',
      '退出或终止当前正在进行的导航（优先通过画中画导航接口退出，失败时回退原车语音结束导航）',
      { type: 'object', properties: {} },
      async () => stopActiveNavigation(c.api)
    );
    c.api.registerAiTool(
      'get_current_location',
      '获取用户当前实时位置（城市、街道、经纬度）',
      { type: 'object', properties: {} },
      async () => toolGetCurrentLocation(c.api)
    );
    c.api.registerAiTool(
      'switch_theme',
      '切换桌面主题皮肤（12套原版主题：默认磨砂、曜石GT、香槟奢享、空间胶囊、赛博机甲、北欧森林、传承计时、粉彩极光、钛金原厂、石板原厂、禅意水墨、国风祥瑞）或切换浅色/深色模式',
      { type: 'object', properties: { theme: { type: 'string' }, mode: { type: 'string', enum: ['light', 'dark'] } } },
      async (args) => {
        if (args.mode === 'light' || args.mode === 'dark') {
          c.api.config.set('theme_mode', args.mode);
        }
        let switched = null;
        if (args.theme) {
          switched = c.api.theme.set(args.theme);
        }
        return { ok: true, theme: switched ? switched.name : c.api.theme.current().name, mode: c.api.config.get().theme_mode };
      }
    );
    c.api.registerAiTool(
      'switch_model',
      '切换对话模型或语音电话模型',
      { type: 'object', properties: { target: { type: 'string', enum: ['chat', 'phone'] }, model: { type: 'string' } }, required: ['target', 'model'] },
      async (args) => {
        args = args || {};
        const target = args.target === 'phone' ? 'phone' : (args.target === 'chat' ? 'chat' : '');
        const model = String(args.model != null ? args.model : '').trim();
        if (!target) return { ok: false, error: 'target 必须是 chat 或 phone' };
        if (!model) return { ok: false, error: '缺少模型名称' };
        const key = target === 'phone' ? 'phone_model' : 'chat_model';
        c.api.config.set(key, model);
        return { ok: true, target, model, key };
      }
    );
    c.api.registerAiTool(
      'set_saved_address',
      '设置家或公司的常用地址，用于“导航回家/导航去公司”一步直达',
      { type: 'object', properties: { kind: { type: 'string', enum: ['home', 'company'] }, address: { type: 'string' } }, required: ['kind', 'address'] },
      async (args) => {
        args = args || {};
        const kind = args.kind === 'home' ? 'home' : (args.kind === 'company' ? 'company' : '');
        const address = String(args.address != null ? args.address : '').trim();
        if (!kind) return { ok: false, error: 'kind 必须是 home 或 company' };
        if (!address) return { ok: false, error: '缺少地址' };
        const key = kind === 'home' ? 'home_address' : 'company_address';
        c.api.config.set(key, address);
        return { ok: true, kind, key, address };
      }
    );
    c.api.registerAiTool(
      'set_wake_word',
      '修改自定义唤醒词或开关免提唤醒',
      { type: 'object', properties: { wake_word: { type: 'string' }, enabled: { type: 'boolean' } } },
      async (args) => {
        args = args || {};
        let touched = false;
        if (args.wake_word !== undefined) {
          const word = String(args.wake_word == null ? '' : args.wake_word).trim();
          if (!word) return { ok: false, error: '唤醒词不能为空' };
          c.api.config.set('wake_word', word);
          touched = true;
        }
        if (args.enabled !== undefined) {
          c.api.config.set('wake_enabled', !!args.enabled);
          touched = true;
        }
        if (!touched) return { ok: false, error: '缺少 wake_word 或 enabled 参数' };
        try { if (chatOpen) render(ctx.el, c.api); } catch (_) {}
        const cfg = c.api.config.get() || {};
        return { ok: true, wake_word: cfg.wake_word, wake_enabled: cfg.wake_enabled };
      }
    );
    c.api.registerAiTool(
      'open_app',
      '打开车机已安装的任意应用，支持中文名或包名',
      { type: 'object', properties: { name: { type: 'string' } }, required: ['name'] },
      async (args) => toolOpenApp(c.api, args || {})
    );
    c.api.registerAiTool(
      'car_control',
      '语音控制车辆和系统项：日行灯开关（drl，enabled）、前照灯高度（headlight_height，level: 0..5，支持 0.5 半档，如 0, 0.5, 1, 1.5, 2, 2.5, 3, 3.5, 4, 4.5, 5）、空调（开关 ac_power / 制冷 ac_cool / 温度 ac_temp 与 ac_pass_temp 17..33 / 风量 ac_wind 1..7 / 风向 ac_wind_mode / 内外循环 ac_cycle / 前除雾 front_defrost）、座椅加热通风、后视镜加热、保电目标与模式（soc_target/soc_mode）、动能回收（regen_mode）、蓝牙、WiFi、对外放电（vtol）、智能远近光（hma）、交通标识识别（tsr）、屏幕（screen）、车窗、音量',
      {
        type: 'object',
        properties: {
          action: { type: 'string', enum: CAR_CONTROL_ACTIONS, description: '车控动作，日行灯 drl、前照灯高度 headlight_height、空调 ac_power/ac_cool/ac_temp/ac_pass_temp/ac_wind/ac_wind_mode/ac_cycle/front_defrost、座椅/后视镜/保电/回收/蓝牙/WiFi/VTOL/HMA/TSR/屏幕/车窗/音量' },
          enabled: { type: 'boolean', description: '开关量（日行灯开关 enabled、空调开关、制冷、前除雾、后视镜加热、座椅加热通风、蓝牙、WiFi、对外放电、智能远近光、交通标识识别、屏幕等）' },
          level: { type: 'number', description: '档位：前照灯高度 0..5 档（支持 0.5 半档，如 0, 0.5, 1 ... 5）、风量 1..7 档、座椅加热通风档位' },
          value: { type: 'number', description: '数值：空调温度 17..33 度（主驾/副驾）、保电目标 15..70、音量等' },
          mode: { type: 'string', description: '模式：ac_cycle 取 inner/outer；ac_wind_mode 取 face/feet/glass/face_feet/feet_glass/all/face_glass；soc_mode 取 smart/force；regen_mode 取 standard/high' }
        },
        required: ['action']
      },
      async (args) => toolCarControl(c.api, args || {})
    );
    c.api.registerAiTool(
      'get_maintenance_info',
      '查询车辆距离下次保养还有多少公里或多少天，综合读取原车比亚迪仪表保养剩余里程/天数（maintRemainKm/maintRemainHevKm/maintRemainDays）、实时总里程/HEV里程和车主本地保养计划',
      { type: 'object', properties: {} },
      async () => toolGetMaintenanceInfo(c.api)
    );
    c.api.registerAiTool(
      'set_maintenance_plan',
      '记录车主刚完成保养或设置下次保养里程/HEV里程/日期',
      {
        type: 'object',
        properties: {
          just_maintained: { type: 'boolean', description: 'true 表示刚完成保养，将按当前总里程+周期、HEV里程+周期及180天后自动推算下次保养' },
          next_total_km: { type: 'number', description: '下次总里程保养目标（km）' },
          next_hev_km: { type: 'number', description: '下次 HEV 里程保养目标（km）' },
          next_date: { type: 'string', description: '下次保养日期 YYYY-MM-DD' },
          total_interval: { type: 'number', description: '总里程保养周期（默认 10000 km）' },
          hev_interval: { type: 'number', description: 'HEV 保养周期（默认 7500 km）' }
        }
      },
      async (args) => toolSetMaintenancePlan(c.api, args || {})
    );
    c.api.registerAiTool(
      'get_vehicle_status',
      '查询当前车况实时数据，包含电量、纯电/燃油续航、总里程、HEV里程、车速、四轮胎压、车内外温度、空调状态、日行灯状态、前照灯高度档位、保电/回收策略、仪表保养剩余总里程/HEV里程/天数、近50km电耗油耗、累计能耗与本次行程能耗',
      { type: 'object', properties: {} },
      async () => toolGetVehicleStatus(c.api)
    );
  },
  onEvent(type, data) {
    if (type === 'ai.capsule_click' || type === 'ui.toggleAiChat') {
      clearChatCloseTimer();
      if (!chatOpen) { setChatOpen(ctx.api, true); startListen(ctx.api); }
      else {
        const wasPhone = phoneMode;
        try { ctx.api.speech.stopAsr(false); ctx.api.speech.stopTts(); } catch (_) {}
        setChatOpen(ctx.api, false);
        if (wasPhone) { phoneTurns = 0; distillPhoneMemories(ctx.api); }
      }
    } else if (type === 'nav.home' || type === 'nav.back') {
      clearChatCloseTimer();
      if (chatOpen) {
        const wasPhone = phoneMode;
        phoneMode = false; listening = false; speaking = false;
        try { ctx.api.speech.stopAsr(false); ctx.api.speech.stopTts(); } catch (_) {}
        setChatOpen(ctx.api, false);
        broadcastState(ctx.api);
        if (wasPhone) { phoneTurns = 0; distillPhoneMemories(ctx.api); }
      }
    } else if (type === 'hardware.voice_key') {
      clearChatCloseTimer();
      if (!chatOpen) {
        phoneMode = false; setChatOpen(ctx.api, true); startListen(ctx.api);
      } else if (phoneMode) {
        const wasPhone = phoneMode;
        phoneMode = false; listening = false; speaking = false;
        try { ctx.api.speech.stopAsr(false); ctx.api.speech.stopTts(); } catch (_) {}
        setChatOpen(ctx.api, false);
        broadcastState(ctx.api);
        if (wasPhone) { phoneTurns = 0; distillPhoneMemories(ctx.api); }
      } else if (listening) {
        listening = false;
        try { ctx.api.speech.stopAsr(false); } catch (_) {}
        setChatOpen(ctx.api, false);
      } else if (speaking) {
        speaking = false;
        try { ctx.api.speech.stopTts(); } catch (_) {}
        startListen(ctx.api);
      } else {
        setChatOpen(ctx.api, false);
      }
    } else if (type === 'hardware.phone_key') {
      clearChatCloseTimer();
      const wasPhone = phoneMode;
      phoneMode = !phoneMode;
      if (phoneMode) { phoneTurns = 0; invalidateNav(); }
      setChatOpen(ctx.api, phoneMode);
      if (phoneMode) startListen(ctx.api);
      else { listening = false; speaking = false; try { ctx.api.speech.stopAsr(false); ctx.api.speech.stopTts(); } catch (_) {} }
      broadcastState(ctx.api);
      if (wasPhone) { phoneTurns = 0; distillPhoneMemories(ctx.api); }
    } else if (type === 'speech.wake') {
      // 单轮对话窗口开启中（含 AI 播报及 3 秒自动退出倒计时）忽略二次唤醒，防止自拾音触发新一轮对话。
      if (chatOpen && !phoneMode) return;
      clearChatCloseTimer();
      phoneMode = false;
      if (!chatOpen) setChatOpen(ctx.api, true);
      else { broadcastState(ctx.api); render(ctx.el, ctx.api); }
      const afterWake = data && data.afterWake != null ? String(data.afterWake).trim() : '';
      if (afterWake) handleQuery(ctx.api, afterWake);
      else startListen(ctx.api);
    } else if (type === 'speech.barge_in') {
      // 单轮语音对话禁止打断，只允许一轮回答完毕后等 3 秒自动退出；仅连续语音电话模式允许打断。
      if (!phoneMode) return;
      clearChatCloseTimer();
      if (speaking) {
        speaking = false;
        try { ctx.api.speech.stopTts(); } catch (_) {}
      }
      const text = data && data.text != null ? String(data.text).trim() : '';
      if (text) handleQuery(ctx.api, text);
      else startListen(ctx.api);
    } else if(type==='speech.error' && data && data.scope==='tts' && speaking){
      speaking=false;
      if(navSession)navSession.armedListen=false;
      ctx.api.toast(data.error||'语音播报失败');
      broadcastState(ctx.api);render(ctx.el,ctx.api);
      if (!phoneMode && chatOpen && !thinking && !listening) {
        clearChatCloseTimer();
        chatCloseTimer = setTimeout(() => {
          chatCloseTimer = null;
          if (!phoneMode && chatOpen && !thinking && !listening && !speaking) setChatOpen(ctx.api, false);
        }, 3000);
      }
    } else if (type === 'speech.error' && data && data.tag === 'core-ai-voice') {
      listening = false; thinking = false; speaking = false;
      if (navSession) navSession.armedListen = false;
      ctx.api.toast(data.error || '语音识别失败，请重试');
      broadcastState(ctx.api); render(ctx.el, ctx.api);
    } else if(type==='speech.level' && data && data.tag==='core-ai-voice' && listening && chatOpen){
      const level=Math.max(0,Math.min(1,Number(data.level)||0));
      const bars=ctx.el.querySelectorAll('[data-meter]');
      bars.forEach((bar,i)=>{bar.style.height=(2+Math.round(20*level*(1-Math.abs(i-11)/14)))+'px';});
    } else if (type === 'speech.partial' && data && data.tag === 'core-ai-voice') {
      const w = ctx.el.querySelector('#ai-transcript');
      if (w) w.textContent = '🎤 ' + data.text;
    } else if (type === 'speech.final' && data && data.tag === 'core-ai-voice') {
      listening = false; broadcastState(ctx.api); render(ctx.el, ctx.api);
      if (chatOpen && data.submitted && data.text) handleQuery(ctx.api, data.text);
    } else if (type === 'speech.tts_end') {
      if(!speaking)return;
      speaking = false; broadcastState(ctx.api); render(ctx.el, ctx.api);
      if (phoneMode && chatOpen && !thinking) {
        setTimeout(() => { if (phoneMode && chatOpen && !thinking && !listening && !speaking) startListen(ctx.api); }, 850);
        return;
      }
      if (!phoneMode && navSession && navSession.armedListen && !navSession.consumed && chatOpen && !thinking && !listening) {
        if (Date.now() > navSession.expiresAt) { expireNavSession(ctx.api, navSession); return; }
        navSession.armedListen = false;
        startListen(ctx.api);
        return;
      }
      if (!phoneMode && !(navSession && navSession.armedListen && !navSession.consumed)) {
        clearChatCloseTimer();
        chatCloseTimer = setTimeout(() => {
          chatCloseTimer = null;
          if (!phoneMode && chatOpen && !thinking && !listening && !speaking) setChatOpen(ctx.api, false);
        }, 3000);
      }
    }
  },
  unmount() {
    clearChatCloseTimer();
    turn++; invalidateNav();
    if(chatOpen){try{ctx.api.speech.stopAsr(false);ctx.api.speech.stopTts();}catch(_){}ctx.api.setModalOpen(false);}
    listening = false; thinking = false; speaking = false; phoneMode=false;
    phoneTurns = 0;
    broadcastState(ctx.api);
    bootTimers.forEach(t => clearTimeout(t));
    bootTimers = [];
  }
};
