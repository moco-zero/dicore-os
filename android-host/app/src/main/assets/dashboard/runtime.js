(function () {
  'use strict';
  const JSON_parse = JSON.parse;
  const JSON_stringify = JSON.stringify;
  const Object_create = Object.create;
  const Object_keys = Object.keys;
  const Object_freeze = Object.freeze;
  const Object_defineProperty = Object.defineProperty;
  const Object_defineProperties = Object.defineProperties;
  const Object_getOwnPropertyDescriptor = Object.getOwnPropertyDescriptor;
  const Object_getPrototypeOf = Object.getPrototypeOf;
  const Number_isFinite = Number.isFinite;
  const Function_Ctor = Function;
  const Function_call = Function.prototype.call;
  const Function_apply = Function_call.bind(Function.prototype.apply);
  const Object_hasOwn = Function_call.bind(Object.prototype.hasOwnProperty);
  const Map_Ctor = Map;
  const Map_get = Function_call.bind(Map.prototype.get);
  const Map_set = Function_call.bind(Map.prototype.set);
  const Map_has = Function_call.bind(Map.prototype.has);
  const Map_delete = Function_call.bind(Map.prototype.delete);
  const Map_forEach = Function_call.bind(Map.prototype.forEach);
  const Set_Ctor = Set;
  const Set_add = Function_call.bind(Set.prototype.add);
  const Set_has = Function_call.bind(Set.prototype.has);
  const Set_delete = Function_call.bind(Set.prototype.delete);
  const Set_forEach = Function_call.bind(Set.prototype.forEach);
  const WeakSet_Ctor = WeakSet;
  const WeakSet_add = Function_call.bind(WeakSet.prototype.add);
  const WeakSet_has = Function_call.bind(WeakSet.prototype.has);
  const Symbol_species = typeof Symbol === 'function' ? Symbol.species : undefined;
  const Promise_Ctor = Promise;
  const Promise_prototype = Promise.prototype;
  const Promise_raw_then = Promise.prototype.then;
  const Promise_resolve = Promise.resolve.bind(Promise);
  const Promise_reject = Promise.reject.bind(Promise);
  const Promise_then = Function_call.bind(Promise.prototype.then);
  const Promise_catch = Function_call.bind(Promise.prototype.catch);
  const Promise_finally = Function_call.bind(Promise.prototype.finally);
  const Array_isArray = Array.isArray;
  const Array_push = Function_call.bind(Array.prototype.push);
  const Array_slice = Function_call.bind(Array.prototype.slice);
  const Array_filter = Function_call.bind(Array.prototype.filter);
  const Array_find = Function_call.bind(Array.prototype.find);
  const Array_map = Function_call.bind(Array.prototype.map);
  const Array_forEach = Function_call.bind(Array.prototype.forEach);
  const Array_some = Function_call.bind(Array.prototype.some);
  const Array_join = Function_call.bind(Array.prototype.join);
  const String_trim = Function_call.bind(String.prototype.trim);
  const String_slice = Function_call.bind(String.prototype.slice);
  const String_toLowerCase = Function_call.bind(String.prototype.toLowerCase);
  const String_indexOf = Function_call.bind(String.prototype.indexOf);
  const String_startsWith = Function_call.bind(String.prototype.startsWith);
  const String_replace = Function_call.bind(String.prototype.replace);
  const RegExp_test = Function_call.bind(RegExp.prototype.test);
  const setTimeout_fn = window.setTimeout.bind(window);
  const clearTimeout_fn = window.clearTimeout.bind(window);
  const setInterval_fn = window.setInterval.bind(window);

  // 通过无原型描述符执行 [[DefineOwnProperty]]，彻底阻断 Object.prototype setter/getter 原型污染窃取特权闭包。
  function defineOwnDataProp(target, key, val, enumerable, writable, configurable) {
    const desc = Object_create(null);
    desc.value = val;
    desc.enumerable = enumerable !== false;
    desc.writable = !!writable;
    desc.configurable = !!configurable;
    Object_defineProperty(target, key, desc);
    return target;
  }

  // 锁定内置 Promise 与 Array 的 @@species 为不可写不可配置自有属性，阻断派生链构造函数劫持。
  if (Symbol_species) {
    defineOwnDataProp(Promise_Ctor, Symbol_species, Promise_Ctor, false, false, false);
    defineOwnDataProp(Array, Symbol_species, Array, false, false, false);
  }

  // 纵深防线：锁定 Document.prototype.createElement / createElementNS，硬拒绝创建 about:blank 子帧或外部嵌入容器以防 GinJavaBridge 重新注入无句柄桥接对象。
  const FORBIDDEN_EMBED_TAGS = new Set_Ctor(['iframe', 'frame', 'frameset', 'object', 'embed']);
  function assertSafeElementTag(tagName) {
    const rawTag = String_trim(String_toLowerCase(String(tagName || '')));
    const colonIdx = String_indexOf(rawTag, ':');
    const localTag = colonIdx >= 0 ? String_slice(rawTag, colonIdx + 1) : rawTag;
    if (Set_has(FORBIDDEN_EMBED_TAGS, rawTag) || Set_has(FORBIDDEN_EMBED_TAGS, localTag)) {
      throw new Error('DiCore 安全沙箱禁止创建子帧或外部嵌入容器: <' + rawTag + '>');
    }
  }
  (function lockSubframeCreation() {
    const docProto = (typeof Document !== 'undefined' && Document && Document.prototype)
      ? Document.prototype
      : (typeof document === 'object' && document ? Object_getPrototypeOf(document) : null);
    if (docProto && typeof docProto.createElement === 'function') {
      const rawCreateElement = Function_call.bind(docProto.createElement);
      const safeCreateElement = function (tagName, options) {
        assertSafeElementTag(tagName);
        return options === undefined ? rawCreateElement(this, tagName) : rawCreateElement(this, tagName, options);
      };
      defineOwnDataProp(docProto, 'createElement', safeCreateElement, true, false, false);
      if (typeof document === 'object' && document && Object_hasOwn(document, 'createElement')) {
        defineOwnDataProp(document, 'createElement', safeCreateElement, true, false, false);
      }
    } else if (typeof document === 'object' && document && typeof document.createElement === 'function') {
      const rawDocCreate = Function_call.bind(document.createElement);
      defineOwnDataProp(document, 'createElement', function (tagName, options) {
        assertSafeElementTag(tagName);
        return options === undefined ? rawDocCreate(this, tagName) : rawDocCreate(this, tagName, options);
      }, true, false, false);
    }
    if (docProto && typeof docProto.createElementNS === 'function') {
      const rawCreateElementNS = Function_call.bind(docProto.createElementNS);
      const safeCreateElementNS = function (ns, qualifiedName, options) {
        assertSafeElementTag(qualifiedName);
        return options === undefined
          ? rawCreateElementNS(this, ns, qualifiedName)
          : rawCreateElementNS(this, ns, qualifiedName, options);
      };
      defineOwnDataProp(docProto, 'createElementNS', safeCreateElementNS, true, false, false);
      if (typeof document === 'object' && document && Object_hasOwn(document, 'createElementNS')) {
        defineOwnDataProp(document, 'createElementNS', safeCreateElementNS, true, false, false);
      }
    } else if (typeof document === 'object' && document && typeof document.createElementNS === 'function') {
      const rawDocCreateNS = Function_call.bind(document.createElementNS);
      defineOwnDataProp(document, 'createElementNS', function (ns, qualifiedName, options) {
        assertSafeElementTag(qualifiedName);
        return options === undefined
          ? rawDocCreateNS(this, ns, qualifiedName)
          : rawDocCreateNS(this, ns, qualifiedName, options);
      }, true, false, false);
    }
    const FORBIDDEN_EMBED_HTML_RE = /<\s*\/?\s*(?:[a-zA-Z0-9_-]+\s*:\s*)?(?:iframe|frame|frameset|object|embed)\b/i;
    function assertSafeHtmlMarkup(markup) {
      const htmlStr = String(markup == null ? '' : markup);
      if (htmlStr && RegExp_test(FORBIDDEN_EMBED_HTML_RE, htmlStr)) {
        throw new Error('DiCore 安全沙箱禁止通过 HTML 注入子帧或外部嵌入容器');
      }
    }
    function lockHtmlSetterOnProto(proto, propName) {
      let cur = proto;
      while (cur) {
        const desc = Object_getOwnPropertyDescriptor(cur, propName);
        if (desc && Object_hasOwn(desc, 'set') && typeof desc.set === 'function') {
          const rawSet = Function_call.bind(desc.set);
          const nextDesc = Object_create(null);
          nextDesc.enumerable = !!desc.enumerable;
          nextDesc.configurable = false;
          if (Object_hasOwn(desc, 'get') && typeof desc.get === 'function') {
            nextDesc.get = desc.get;
          }
          nextDesc.set = function (html) {
            assertSafeHtmlMarkup(html);
            return rawSet(this, html);
          };
          Object_defineProperty(cur, propName, nextDesc);
          return;
        }
        cur = Object_getPrototypeOf(cur);
      }
    }
    const elemProto = (typeof Element !== 'undefined' && Element && Element.prototype) ? Element.prototype : null;
    if (elemProto) {
      lockHtmlSetterOnProto(elemProto, 'innerHTML');
      lockHtmlSetterOnProto(elemProto, 'outerHTML');
      if (typeof elemProto.insertAdjacentHTML === 'function') {
        const rawInsertAdjacentHTML = Function_call.bind(elemProto.insertAdjacentHTML);
        defineOwnDataProp(elemProto, 'insertAdjacentHTML', function (position, text) {
          assertSafeHtmlMarkup(text);
          return rawInsertAdjacentHTML(this, position, text);
        }, true, false, false);
      }
    }
    if (typeof ShadowRoot !== 'undefined' && ShadowRoot && ShadowRoot.prototype) {
      lockHtmlSetterOnProto(ShadowRoot.prototype, 'innerHTML');
    }
    if (typeof Range !== 'undefined' && Range && Range.prototype && typeof Range.prototype.createContextualFragment === 'function') {
      const rawCreateFragment = Function_call.bind(Range.prototype.createContextualFragment);
      defineOwnDataProp(Range.prototype, 'createContextualFragment', function (fragment) {
        assertSafeHtmlMarkup(fragment);
        return rawCreateFragment(this, fragment);
      }, true, false, false);
    }
    if (typeof DOMParser !== 'undefined' && DOMParser && DOMParser.prototype && typeof DOMParser.prototype.parseFromString === 'function') {
      const rawParseFromString = Function_call.bind(DOMParser.prototype.parseFromString);
      defineOwnDataProp(DOMParser.prototype, 'parseFromString', function (str, type) {
        assertSafeHtmlMarkup(str);
        return rawParseFromString(this, str, type);
      }, true, false, false);
    }
    if (docProto && typeof docProto.write === 'function') {
      const rawDocWrite = Function_call.bind(docProto.write);
      defineOwnDataProp(docProto, 'write', function (markup) {
        assertSafeHtmlMarkup(markup);
        return Function_apply(rawDocWrite, this, arguments);
      }, true, false, false);
    }
    if (docProto && typeof docProto.writeln === 'function') {
      const rawDocWriteln = Function_call.bind(docProto.writeln);
      defineOwnDataProp(docProto, 'writeln', function (markup) {
        assertSafeHtmlMarkup(markup);
        return Function_apply(rawDocWriteln, this, arguments);
      }, true, false, false);
    }
  })();

  const sealedPromises = new WeakSet_Ctor();

  function safePromiseFinally(p, onFinally) {
    const thenDesc = Object_getOwnPropertyDescriptor(Promise_prototype, 'then');
    if (thenDesc && Object_hasOwn(thenDesc, 'value') && thenDesc.value === Promise_raw_then) {
      return sealSafePromise(Promise_finally(p, onFinally));
    }
    if (typeof onFinally !== 'function') {
      return sealSafePromise(Promise_then(p, onFinally, onFinally));
    }
    return sealSafePromise(Promise_then(
      p,
      (val) => {
        const finOut = onFinally();
        if (finOut && (typeof finOut === 'object' || typeof finOut === 'function')) sealSafePromise(finOut);
        return sealSafePromise(Promise_then(sealSafePromise(Promise_resolve(finOut)), () => val));
      },
      (err) => {
        const finOut = onFinally();
        if (finOut && (typeof finOut === 'object' || typeof finOut === 'function')) sealSafePromise(finOut);
        return sealSafePromise(Promise_then(sealSafePromise(Promise_resolve(finOut)), () => { throw err; }));
      }
    ));
  }

  // 为所有异步 RPC 返回的 Promise 实例固化自有不可变 constructor/then/catch/finally，阻断 V8 await 与 Promise.prototype 劫持。
  function sealSafePromise(p) {
    if (!p || (typeof p !== 'object' && typeof p !== 'function')) return p;
    if (WeakSet_has(sealedPromises, p)) return p;
    WeakSet_add(sealedPromises, p);
    defineOwnDataProp(p, 'constructor', Promise_Ctor, false, false, false);
    defineOwnDataProp(p, 'then', (onFulfilled, onRejected) => sealSafePromise(Promise_then(p, onFulfilled, onRejected)), false, false, false);
    defineOwnDataProp(p, 'catch', (onRejected) => sealSafePromise(Promise_catch(p, onRejected)), false, false, false);
    defineOwnDataProp(p, 'finally', (onFinally) => safePromiseFinally(p, onFinally), false, false, false);
    return p;
  }

  function createNullRecord(props) {
    const out = Object_create(null);
    if (props && typeof props === 'object') {
      const keys = Object_keys(props);
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        defineOwnDataProp(out, k, props[k], true, true, true);
      }
    }
    return out;
  }

  function defineFrozenRecord() {
    const out = Object_create(null);
    const propsMap = Object_create(null);
    for (let s = 0; s < arguments.length; s++) {
      const src = arguments[s];
      if (!src || typeof src !== 'object') continue;
      const keys = Object_keys(src);
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        const desc = Object_create(null);
        desc.value = src[k];
        desc.enumerable = true;
        desc.writable = false;
        desc.configurable = false;
        defineOwnDataProp(propsMap, k, desc, true, true, true);
      }
    }
    Object_defineProperties(out, propsMap);
    return Object_freeze(out);
  }

  function isResultOk(res) {
    return !!(res && typeof res === 'object' && Object_hasOwn(res, 'ok') && res.ok === true);
  }

  // 纯自有数据属性递归 JSON 序列化器：仅对原始 string 调用 JSON_stringify，100% 零触发 Object.prototype.toJSON / Array.prototype.toJSON。
  function serializeJsonNode(val, seen, inArray) {
    if (val === null) return 'null';
    const t = typeof val;
    if (t === 'string') return JSON_stringify(val);
    if (t === 'boolean') return val ? 'true' : 'false';
    if (t === 'number') return Number_isFinite(val) ? String(val) : 'null';
    if (t === 'undefined' || t === 'function' || t === 'symbol') {
      return inArray ? 'null' : undefined;
    }
    if (t === 'bigint') {
      throw new TypeError('Do not know how to serialize a BigInt');
    }
    if (t !== 'object') return inArray ? 'null' : undefined;
    if (Set_has(seen, val)) {
      throw new TypeError('Converting circular structure to JSON');
    }
    Set_add(seen, val);
    try {
      if (Array_isArray(val)) {
        const len = val.length >>> 0;
        const items = [];
        for (let i = 0; i < len; i++) {
          let elem;
          const desc = Object_getOwnPropertyDescriptor(val, i);
          if (desc) {
            if (Object_hasOwn(desc, 'value')) elem = desc.value;
            else if (Object_hasOwn(desc, 'get') && typeof desc.get === 'function') elem = Function_apply(desc.get, val, []);
          }
          const encoded = serializeJsonNode(elem, seen, true);
          Array_push(items, encoded === undefined ? 'null' : encoded);
        }
        return '[' + Array_join(items, ',') + ']';
      }
      const keys = Object_keys(val);
      const pairs = [];
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        const desc = Object_getOwnPropertyDescriptor(val, k);
        if (!desc || !desc.enumerable) continue;
        let propVal;
        if (Object_hasOwn(desc, 'value')) propVal = desc.value;
        else if (Object_hasOwn(desc, 'get') && typeof desc.get === 'function') propVal = Function_apply(desc.get, val, []);
        const encoded = serializeJsonNode(propVal, seen, false);
        if (encoded !== undefined) {
          Array_push(pairs, JSON_stringify(String(k)) + ':' + encoded);
        }
      }
      return '{' + Array_join(pairs, ',') + '}';
    } finally {
      Set_delete(seen, val);
    }
  }

  function safeJsonStringify(val) {
    const res = serializeJsonNode(val, new Set_Ctor(), false);
    return res === undefined ? 'null' : res;
  }

  // 将事件与异步 RPC 返回树递归克隆为纯数据无原型对象（剥离一切 function/symbol 并遮蔽不可枚举 then=undefined），彻底阻断 Thenable 异步劫持。
  function toNullProtoClone(val, seenSet) {
    if (val === null || val === undefined) return val;
    const valType = typeof val;
    if (valType === 'function' || valType === 'symbol') return undefined;
    if (valType !== 'object') return val;
    const seen = seenSet || new Set_Ctor();
    if (Set_has(seen, val)) {
      const cyc = createNullRecord();
      defineOwnDataProp(cyc, 'then', undefined, false, false, false);
      return cyc;
    }
    Set_add(seen, val);
    try {
      if (Array_isArray(val)) {
        const len = val.length >>> 0;
        const arr = [];
        for (let i = 0; i < len; i++) {
          let elem;
          const desc = Object_getOwnPropertyDescriptor(val, i);
          if (desc) {
            if (Object_hasOwn(desc, 'value')) elem = desc.value;
            else if (Object_hasOwn(desc, 'get') && typeof desc.get === 'function') elem = Function_apply(desc.get, val, []);
          }
          defineOwnDataProp(arr, i, toNullProtoClone(elem, seen), true, true, true);
        }
        defineOwnDataProp(arr, 'then', undefined, false, false, false);
        return arr;
      }
      const out = Object_create(null);
      const keys = Object_keys(val);
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        const desc = Object_getOwnPropertyDescriptor(val, k);
        if (!desc || !desc.enumerable) continue;
        let propVal;
        if (Object_hasOwn(desc, 'value')) propVal = desc.value;
        else if (Object_hasOwn(desc, 'get') && typeof desc.get === 'function') propVal = Function_apply(desc.get, val, []);
        const pt = typeof propVal;
        if (pt === 'function' || pt === 'symbol') continue;
        defineOwnDataProp(out, k, toNullProtoClone(propVal, seen), true, true, true);
      }
      if (!Object_hasOwn(out, 'then')) {
        defineOwnDataProp(out, 'then', undefined, false, false, false);
      }
      return out;
    } finally {
      Set_delete(seen, val);
    }
  }

  function deepFreezeNullProto(val) {
    if (val === null || val === undefined || typeof val !== 'object') return val;
    if (Array_isArray(val)) {
      const len = val.length >>> 0;
      const arr = [];
      for (let i = 0; i < len; i++) {
        let elem;
        const desc = Object_getOwnPropertyDescriptor(val, i);
        if (desc) {
          if (Object_hasOwn(desc, 'value')) elem = desc.value;
          else if (Object_hasOwn(desc, 'get') && typeof desc.get === 'function') elem = Function_apply(desc.get, val, []);
        }
        defineOwnDataProp(arr, i, deepFreezeNullProto(elem), true, false, false);
      }
      defineOwnDataProp(arr, 'then', undefined, false, false, false);
      return Object_freeze(arr);
    }
    const out = Object_create(null);
    const keys = Object_keys(val);
    for (let i = 0; i < keys.length; i++) {
      const k = keys[i];
      const desc = Object_getOwnPropertyDescriptor(val, k);
      if (!desc || !desc.enumerable) continue;
      let propVal;
      if (Object_hasOwn(desc, 'value')) propVal = desc.value;
      else if (Object_hasOwn(desc, 'get') && typeof desc.get === 'function') propVal = Function_apply(desc.get, val, []);
      defineOwnDataProp(out, k, deepFreezeNullProto(propVal), true, false, false);
    }
    return Object_freeze(out);
  }

  const native = window.CarOSNative;
  try { delete window.CarOSNative; } catch (_) {}
  let bootSession = Object_create(null);
  try {
    if (native && typeof native.claimRuntimeSession === 'function') {
      bootSession = JSON_parse(native.claimRuntimeSession() || '{}') || Object_create(null);
    }
  } catch (_) {}
  const runtimeSecret = Object_hasOwn(bootSession, 'runtimeSecret') ? String(bootSession.runtimeSecret || '') : '';
  const dashboardToken = Object_hasOwn(bootSession, 'dashboardToken') ? String(bootSession.dashboardToken || '') : '';
  const unboundDeniedSync = () => defineFrozenRecord({ ok: false, denied: true, forgedCaller: true, error: '需通过已挂载插件上下文 ctx.api 调用' });
  const unboundDeniedAsync = () => sealSafePromise(Promise_resolve(unboundDeniedSync()));
  const listeners = new Map_Ctor();
  const pendingRpc = new Map_Ctor();
  const mountedPlugins = new Map_Ctor();
  const activePluginIds = new Set_Ctor();
  const pluginTokenMap = new Map_Ctor();
  const pluginBydReadCache = new Map_Ctor();
  const pluginMusicReadCache = new Map_Ctor();
  const pluginAiProviderCache = new Map_Ctor();
  const modalOwners = new Map_Ctor();
  const aiTools = new Map_Ctor();
  const cleanups = new Map_Ctor();
  const timers = new Map_Ctor();
  const rpcOwners = new Map_Ctor();
  const noopDispose = () => {};
  const MISLEADING_DEFAULT_HOME_TOAST = '请在系统弹窗选择 DiCore / 迪核 CarOS，返回后核对状态';
  let lastDefaultHomeOpenAt = 0;
  let currentId = '';
  let rpcSeq = 1;

  const CORE_BUILTIN_ID_SET = new Set_Ctor([
    'core-ai-voice',
    'core-energy-trip',
    'core-music-card',
    'core-quick-seats',
    'core-settings-studio',
    'core-soc-card',
    'core-speed-rpm',
    'core-steering-keys',
    'core-time-weather',
    'core-top-bar',
    'core-trip-reports',
    'core-tyre-compass',
    'core-virtual-navbar',
    'core-wiper-linkage'
  ]);

  const BYD_READ_EVENTS = new Set_Ctor(['car.telemetry', 'car.peripherals', 'car.steering']);

  // 严禁任何 JS 插件通过 emit 伪造派发的宿主专有事件集合。
  const HOST_ONLY_EVENTS = new Set_Ctor([
    'rpc.result', 'car.telemetry', 'car.peripherals', 'car.steering',
    'hardware.key_raw', 'host.resumed', 'host.settings.open', 'host.settings.close',
    'system.appearance', 'pip.visibility', 'music.state', 'clock.tick', 'ota.state',
    'kv.changed', 'theme.changed', 'plugins.changed', 'plugins.perm_changed', 'plugins.ready', 'voice.name'
  ]);

  // 跨插件受控控制事件映射（所有非宿主事件统一经宿主 CarOSNative.authorizePluginEvent 核验真实句柄能力域后方可派发）。
  const CONTROLLED_PLUGIN_EVENTS = defineFrozenRecord({
    'linkage.exec_action': 'byd.write',
    'keys.learn_start': 'sys.control',
    'keys.learn_cancel': 'sys.control',
    'keys.learned': 'sys.control',
    'hardware.voice_key': 'sys.control',
    'hardware.phone_key': 'sys.control',
    'reports.clear': 'sys.control',
    'reports.add_supply': 'sys.control',
    'reports.record_now': 'sys.control',
    'ai.capsule_click': 'sys.control',
    'ui.toggleAiChat': 'sys.control',
    'ai.overlay_sync': 'sys.control',
    'ai.voice_state': 'sys.control',
    'ai.state': 'sys.control',
    'linkage.preview': 'sys.control',
    'ui.openSettings': 'sys.control',
    'settings.open': 'sys.control',
    'ui.allApps': 'sys.control',
    'ui.climate': 'sys.control',
    'ui.driveSummary': 'sys.control',
    'nav.home': 'sys.control',
    'nav.back': 'sys.control',
    'reports.updated': 'sys.control',
    'linkage.log': 'sys.control'
  });

  function isHostOnlyEvent(evType) {
    return Set_has(HOST_ONLY_EVENTS, evType) || String_startsWith(evType, 'speech.');
  }

  const THEMED_ICON_SET = new Set_Ctor([
    'btn_setting.png', 'btn_car_setting.png', 'btn_map_img.png', 'btn_byd_home.png',
    'music_logo.png', 'compass_day.png', 'compass_night.png',
    'ac_left_cool.png', 'ac_left_hot.png', 'ac_right_hot.png', 'ac_right_cool.png'
  ]);

  function safeJsonParse(str, fallback) {
    try { return toNullProtoClone(JSON_parse(str)); } catch (_) { return fallback; }
  }

  function makeDeniedFrozenArray(permission) {
    const arr = [];
    defineOwnDataProp(arr, 'ok', false, false, false, false);
    defineOwnDataProp(arr, 'denied', true, false, false, false);
    defineOwnDataProp(arr, 'permission', String(permission || 'car.provider'), false, false, false);
    defineOwnDataProp(arr, 'then', undefined, false, false, false);
    return Object_freeze(arr);
  }

  function hasHostDomain(tok, domain) {
    if (!tok || !native) return false;
    if (typeof native.hasCapabilityFor === 'function') {
      return !!native.hasCapabilityFor(tok, domain);
    }
    if (typeof native.privilegeStatus === 'function') {
      const st = safeJsonParse(native.privilegeStatus(tok), createNullRecord());
      const grantedArr = st && Object_hasOwn(st, 'granted') && Array_isArray(st.granted) ? st.granted : [];
      for (let i = 0; i < grantedArr.length; i++) {
        if (grantedArr[i] === domain) return true;
      }
    }
    return false;
  }

  // 刷新单插件 byd.read / 媒体只读 / AI 工具提供方授权缓存（日常高频事件推送零额外 JNI 开销）。
  function refreshPluginCapabilityCaches(pluginId, tokenOverride) {
    const pid = String_trim(String(pluginId || ''));
    if (!pid) return false;
    const tok = String(tokenOverride || Map_get(pluginTokenMap, pid) || '');
    if (!tok) {
      Map_set(pluginBydReadCache, pid, false);
      Map_set(pluginMusicReadCache, pid, false);
      Map_set(pluginAiProviderCache, pid, false);
      return false;
    }
    const canBydRead = hasHostDomain(tok, 'byd.read');
    const canCarProvider = hasHostDomain(tok, 'car.provider');
    const canSysControl = hasHostDomain(tok, 'sys.control');
    const canBydWrite = hasHostDomain(tok, 'byd.write');
    Map_set(pluginBydReadCache, pid, canBydRead);
    Map_set(pluginMusicReadCache, pid, canCarProvider || canSysControl);
    Map_set(pluginAiProviderCache, pid, canSysControl || canBydWrite);
    return canBydRead;
  }

  function refreshPluginBydReadGrant(pluginId, tokenOverride) {
    return refreshPluginCapabilityCaches(pluginId, tokenOverride);
  }

  function getDashboardKv(k, def) {
    const fallback = def == null ? '' : String(def);
    if (!dashboardToken || !native || typeof native.getKvFor !== 'function') return fallback;
    return native.getKvFor(dashboardToken, String(k || ''), fallback);
  }

  function getDashboardConfig() {
    return safeJsonParse(
      dashboardToken && native && typeof native.getConfigFor === 'function'
        ? native.getConfigFor(dashboardToken)
        : '{}',
      createNullRecord()
    );
  }

  function listHostPluginsInternal() {
    if (!runtimeSecret || !native || typeof native.hostPluginsList !== 'function') return [];
    const parsed = safeJsonParse(native.hostPluginsList(runtimeSecret), []);
    return Array_isArray(parsed) ? parsed : [];
  }

  function readHostPluginFileInternal(id, file) {
    if (!runtimeSecret || !native || typeof native.hostPluginRead !== 'function') return '';
    return String(native.hostPluginRead(runtimeSecret, String(id || ''), String(file || 'plugin.js')) || '');
  }

  function canPluginReadKvEvent(pluginId, data) {
    const key = (data && typeof data === 'object' && Object_hasOwn(data, 'key')) ? String(data.key || '') : '';
    if (!key) return false;
    const tok = String(Map_get(pluginTokenMap, pluginId) || '');
    if (!tok || !native || typeof native.canReadKvFor !== 'function') return false;
    return !!native.canReadKvFor(tok, key);
  }

  function canDeliverEventToPlugin(pluginId, evType, data) {
    if (!pluginId || !Set_has(activePluginIds, pluginId)) return false;
    if (Set_has(BYD_READ_EVENTS, evType) && Map_get(pluginBydReadCache, pluginId) !== true) {
      return false;
    }
    if (evType === 'music.state' && Map_get(pluginMusicReadCache, pluginId) !== true) {
      return false;
    }
    if (evType === 'kv.changed' && !canPluginReadKvEvent(pluginId, data)) {
      return false;
    }
    return true;
  }

  function cloneFrozenMetadata(raw) {
    if (raw === null || raw === undefined) return defineFrozenRecord();
    try {
      const cloned = JSON_parse(safeJsonStringify(raw));
      return cloned && typeof cloned === 'object' ? deepFreezeNullProto(cloned) : cloned;
    } catch (_) {
      return defineFrozenRecord();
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

  function emitInternal(type, data) {
    const evType = String(type || '');
    if (!evType || evType === 'rpc.result') return;
    const set = Map_get(listeners, evType);
    if (set) {
      Set_forEach(set, (fn) => {
        try { fn(data); } catch (e) { console.error('[EventErr]', evType, e); }
      });
    }
    Map_forEach(mountedPlugins, (entry) => {
      const pid = (entry && entry.manifest && Object_hasOwn(entry.manifest, 'id')) ? String(entry.manifest.id || '') : '';
      if (!canDeliverEventToPlugin(pid, evType, data)) return;
      if (entry.instance && typeof entry.instance.onEvent === 'function') {
        try { inOwner(pid, () => entry.instance.onEvent(evType, data))(); } catch (e) { console.error('[PluginEventErr]', pid, e); }
      }
    });
  }

  function scopedEmit(contextToken, type, data) {
    const evType = String_trim(String(type || ''));
    if (!evType || isHostOnlyEvent(evType)) return false;
    if (!contextToken || !native || typeof native.authorizePluginEvent !== 'function') return false;
    const auth = safeJsonParse(
      native.authorizePluginEvent(String(contextToken), evType),
      defineFrozenRecord({ ok: false })
    );
    if (!isResultOk(auth)) return false;
    const safeData = (data && typeof data === 'object') ? toNullProtoClone(data) : data;
    emitInternal(evType, safeData);
    return true;
  }

  function unboundPublicEmit(type, data) {
    return scopedEmit('', type, data);
  }

  function onInternal(type, fn) {
    const evType = String(type || '');
    if (!evType || evType === 'rpc.result' || typeof fn !== 'function') return noopDispose;
    if (!Map_has(listeners, evType)) Map_set(listeners, evType, new Set_Ctor());
    Set_add(Map_get(listeners, evType), fn);
    return () => off(evType, fn);
  }

  function onFor(ownerId, type, fn) {
    const owner = String_trim(String(ownerId || ''));
    const evType = String_trim(String(type || ''));
    if (!owner || !Set_has(activePluginIds, owner) || !evType || evType === 'rpc.result' || typeof fn !== 'function') {
      return noopDispose;
    }
    const wrapped = (data) => {
      if (!canDeliverEventToPlugin(owner, evType, data)) return;
      try { inOwner(owner, () => fn(data))(); } catch (e) { console.error('[PluginEventErr]', owner, evType, e); }
    };
    const dispose = onInternal(evType, wrapped);
    if (!Map_has(cleanups, owner)) Map_set(cleanups, owner, []);
    Array_push(Map_get(cleanups, owner), dispose);
    return dispose;
  }

  function off(type, fn) {
    const set = Map_get(listeners, String(type || ''));
    if (set) Set_delete(set, fn);
  }

  function setTimeoutFor(ownerId, fn, ms) {
    const owner = String(ownerId || currentId || '');
    if (typeof fn !== 'function') return 0;
    if (owner && !Set_has(activePluginIds, owner)) return 0;
    const cb = inOwner(owner, fn);
    let timer = 0;
    timer = setTimeout_fn(() => {
      if (owner && Map_has(timers, owner)) Set_delete(Map_get(timers, owner), timer);
      if (!owner || Set_has(activePluginIds, owner)) cb();
    }, ms);
    if (owner) {
      if (!Map_has(timers, owner)) Map_set(timers, owner, new Set_Ctor());
      Set_add(Map_get(timers, owner), timer);
    }
    return timer;
  }

  function makeRpcFor(ownerId, invoker) {
    const owner = String(ownerId || currentId || '');
    if (owner && !Set_has(activePluginIds, owner)) {
      return sealSafePromise(Promise_reject(new Error('插件已卸载')));
    }
    if (owner && !Map_has(timers, owner)) Map_set(timers, owner, new Set_Ctor());
    return sealSafePromise(new Promise_Ctor((resolve, reject) => {
      const reqId = 'rpc_' + (rpcSeq++);
      const timer = setTimeout_fn(() => {
        Map_delete(pendingRpc, reqId);
        Map_delete(rpcOwners, reqId);
        if (owner && Map_has(timers, owner)) Set_delete(Map_get(timers, owner), timer);
        reject(new Error('RPC timeout'));
      }, 65000);
      if (owner && Map_has(timers, owner)) Set_add(Map_get(timers, owner), timer);
      if (owner) Map_set(rpcOwners, reqId, owner);
      Map_set(pendingRpc, reqId, (res) => {
        clearTimeout_fn(timer);
        if (owner && Map_has(timers, owner)) Set_delete(Map_get(timers, owner), timer);
        Map_delete(rpcOwners, reqId);
        if (res && Object_hasOwn(res, 'cancelled') && res.cancelled) reject(new Error('cancelled'));
        else resolve(res);
      });
      try { invoker(reqId); } catch (e) {
        clearTimeout_fn(timer);
        if (owner && Map_has(timers, owner)) Set_delete(Map_get(timers, owner), timer);
        Map_delete(pendingRpc, reqId);
        Map_delete(rpcOwners, reqId);
        reject(e);
      }
    }));
  }

  function makeRpc(invoker) {
    return makeRpcFor(currentId, invoker);
  }

  function readFileAsyncFor(ownerId, contextToken, id, file) {
    const owner = String(ownerId || currentId || '');
    const tok = String(contextToken || '');
    if (!tok || (owner && !Set_has(activePluginIds, owner))) {
      return sealSafePromise(Promise_reject(new Error('插件已卸载')));
    }
    if (owner && !Map_has(timers, owner)) Map_set(timers, owner, new Set_Ctor());
    return sealSafePromise(new Promise_Ctor((resolve, reject) => {
      const reqId = 'file_' + (++rpcSeq);
      const timer = setTimeout_fn(() => {
        Map_delete(pendingRpc, reqId);
        Map_delete(rpcOwners, reqId);
        if (owner && Map_has(timers, owner)) Set_delete(Map_get(timers, owner), timer);
        reject(new Error('读取超时'));
      }, 65000);
      if (owner && Map_has(timers, owner)) Set_add(Map_get(timers, owner), timer);
      if (owner) Map_set(rpcOwners, reqId, owner);
      Map_set(pendingRpc, reqId, (res) => {
        clearTimeout_fn(timer);
        if (owner && Map_has(timers, owner)) Set_delete(Map_get(timers, owner), timer);
        Map_delete(rpcOwners, reqId);
        if (res && Object_hasOwn(res, 'cancelled') && res.cancelled) {
          reject(new Error('cancelled'));
        } else if (isResultOk(res)) {
          resolve(toNullProtoClone(res));
        } else {
          reject(new Error((res && Object_hasOwn(res, 'error') && res.error) || '无法读取插件'));
        }
      });
      try {
        if (!native || typeof native.readPluginForAsync !== 'function') throw new Error('当前宿主不支持异步读取插件');
        native.readPluginForAsync(reqId, tok, String(id || ''), file || 'plugin.js');
      } catch (e) {
        clearTimeout_fn(timer);
        if (owner && Map_has(timers, owner)) Set_delete(Map_get(timers, owner), timer);
        Map_delete(pendingRpc, reqId);
        Map_delete(rpcOwners, reqId);
        reject(e);
      }
    }));
  }

  Object_defineProperty(window, '__carosEvent', defineFrozenRecord({
    value: function (type, rawPayload) {
      const evType = String(type || '');
      const parsed = typeof rawPayload === 'string'
        ? safeJsonParse(rawPayload, createNullRecord())
        : toNullProtoClone(rawPayload);
      const payload = (parsed && typeof parsed === 'object') ? parsed : createNullRecord();
      if (evType === 'rpc.result') {
        if (Object_hasOwn(payload, 'reqId') && payload.reqId && Map_has(pendingRpc, payload.reqId)) {
          const fn = Map_get(pendingRpc, payload.reqId);
          Map_delete(pendingRpc, payload.reqId);
          const owner = Map_get(rpcOwners, payload.reqId);
          Map_delete(rpcOwners, payload.reqId);
          if (owner && !Set_has(activePluginIds, owner)) return;
          fn(payload);
        }
        // rpc.result 绝对点对点闭合：即便插件已卸载或 RPC 已超时，也严禁跌落公共事件总线广播特权回显。
        return;
      }
      emitInternal(evType, payload);
    },
    writable: false,
    configurable: false,
    enumerable: false
  }));

  onInternal('pip.visibility', state => {
    const hole = document.getElementById('pip-hole');
    if (hole) hole.classList.toggle('pip-active', !!(state && state.visible));
    syncPipActionRectInternal();
  });
  onInternal('plugins.perm_changed', ev => {
    if (ev && Object_hasOwn(ev, 'id') && ev.id) {
      refreshPluginBydReadGrant(String(ev.id));
    }
  });

  function syncPipActionRectFor(callerTok) {
    const tok = String(callerTok || '');
    if (!tok || !native) return;
    const hole = document.getElementById('pip-hole');
    const pipActive = !!(hole && hole.classList.contains('pip-active'));
    if (typeof native.setPipActionRectFor === 'function') {
      const btn = document.getElementById('pip-expand-fullscreen');
      if (!pipActive || !btn) {
        native.setPipActionRectFor(tok, 0, 0, 0, 0);
      } else {
        const br = btn.getBoundingClientRect();
        native.setPipActionRectFor(tok, br.left, br.top, br.right, br.bottom);
      }
    }
    if (typeof native.setPipSecondaryActionRectFor === 'function') {
      const pickBtn = document.getElementById('pip-map-picker-btn');
      if (!pipActive || !pickBtn || pickBtn.style.display === 'none') {
        native.setPipSecondaryActionRectFor(tok, 0, 0, 0, 0);
      } else {
        const pr = pickBtn.getBoundingClientRect();
        native.setPipSecondaryActionRectFor(tok, pr.left, pr.top, pr.right, pr.bottom);
      }
    }
  }

  function syncPipActionRectInternal() {
    syncPipActionRectFor(dashboardToken);
  }

  function refreshPipMapPickerButtonVisibility() {
    const pickBtn = document.getElementById('pip-map-picker-btn');
    if (!pickBtn || !dashboardToken) return;
    const navApps = categoryAppsFor(dashboardToken, 'nav');
    const hasMaps = Array_isArray(navApps) && !(Object_hasOwn(navApps, 'denied') && navApps.denied === true) && navApps.length >= 1;
    pickBtn.style.display = hasMaps ? 'inline-flex' : 'none';
    syncPipActionRectInternal();
  }

  function bindAndLaunchMapPackage(callerTok, item, fullscreenOnly, onAfterBind) {
    if (!callerTok || !item || !item.pkg || !native) return;
    const fam = resolveMapFamily(item.pkg, item.mapType, item.name) || 'amap';
    setScopedKv(callerTok, 'apps.default.nav', item.pkg);
    if (typeof native.setConfigFor === 'function') {
      native.setConfigFor(callerTok, 'nav_map', fam);
    }
    if (fullscreenOnly) {
      const ok = typeof native.launchAppFullscreenFor === 'function'
        ? !!native.launchAppFullscreenFor(callerTok, item.pkg)
        : false;
      showToast(ok ? ('已绑定并全屏打开：' + item.name) : ('无法全屏启动：' + item.name));
    } else if (typeof native.pipOpenAppFor === 'function') {
      const res = safeJsonParse(native.pipOpenAppFor(callerTok, item.pkg), defineFrozenRecord({ ok: false }));
      if (res && res.awaitingShizukuAuth) {
        showToast(res.error || '请在 Shizuku 授权框点击允许');
      } else if (res && res.fallbackFullscreen) {
        showToast(res.message || ('未开启特权，已全屏启动：' + item.name));
      } else if (isResultOk(res) || (res && res.pending)) {
        showToast('已绑定并在画中画启动：' + item.name);
      } else {
        showToast((res && res.error) || ('启动地图失败：' + item.name));
      }
    }
    if (typeof onAfterBind === 'function') onAfterBind(fam, item.pkg);
  }

  function closePipMapPickerModal() {
    const existing = document.getElementById('dicore-pip-map-picker-modal');
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
    if (dashboardPickerModalOpen) {
      dashboardPickerModalOpen = false;
      syncMapPassThroughFromModals();
    }
  }

  function openPipMapPickerModal() {
    if (!dashboardToken || !native) return;
    appsCache = null;
    appsCacheAt = 0;
    const rawMaps = categoryAppsFor(dashboardToken, 'nav');
    if (!Array_isArray(rawMaps) || (Object_hasOwn(rawMaps, 'denied') && rawMaps.denied === true) || rawMaps.length === 0) {
      showToast('当前车机未检测到已安装的高德或百度导航地图');
      return;
    }
    closePipMapPickerModal();
    dashboardPickerModalOpen = true;
    syncMapPassThroughFromModals();

    const sortedMaps = Array_slice(rawMaps).sort((a, b) => {
      const fa = resolveMapFamily(a.pkg, a.mapType, a.name) === 'amap' ? 0 : 1;
      const fb = resolveMapFamily(b.pkg, b.mapType, b.name) === 'amap' ? 0 : 1;
      if (fa !== fb) return fa - fb;
      return computeMapPackageRank(a.pkg, a.name) - computeMapPackageRank(b.pkg, b.name);
    });
    const currentPkg = preferredAppFor(dashboardToken, 'nav');

    const mask = document.createElement('div');
    mask.id = 'dicore-pip-map-picker-modal';
    mask.style.cssText = 'position:fixed;inset:0;top:0;left:0;right:0;bottom:0;z-index:130;display:flex;align-items:center;justify-content:center;padding:18px;background:rgba(6,10,18,.68);backdrop-filter:blur(8px);pointer-events:auto';
    mask.onclick = (ev) => {
      if (ev && ev.target === mask) closePipMapPickerModal();
    };

    const panel = document.createElement('div');
    panel.style.cssText = 'width:min(640px,94vw);max-height:84vh;display:flex;flex-direction:column;background:rgba(17,25,40,.96);color:#f8fafc;border:1px solid rgba(255,255,255,.18);border-radius:20px;padding:18px 20px;box-shadow:0 20px 52px rgba(0,0,0,.55)';

    const head = document.createElement('div');
    head.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:12px';
    const titleBox = document.createElement('div');
    const hTitle = document.createElement('div');
    hTitle.style.cssText = 'font-size:18px;font-weight:750;color:#f8fafc';
    hTitle.textContent = '🗺️ 选择高德 / 导航地图版本';
    const hSub = document.createElement('div');
    hSub.style.cssText = 'font-size:12.5px;color:#94a3b8;margin-top:2px';
    hSub.textContent = '已深度扫描车机共 ' + sortedMaps.length + ' 个地图版本，点选即设为默认并直投画中画';
    titleBox.appendChild(hTitle);
    titleBox.appendChild(hSub);

    const closeBtn = document.createElement('button');
    closeBtn.id = 'pip-map-picker-close';
    closeBtn.type = 'button';
    closeBtn.style.cssText = 'height:38px;padding:0 16px;border-radius:12px;border:1px solid rgba(255,255,255,.22);background:#1e293b;color:#f8fafc;font:600 14px sans-serif;cursor:pointer';
    closeBtn.textContent = '关闭';
    closeBtn.onclick = () => closePipMapPickerModal();
    head.appendChild(titleBox);
    head.appendChild(closeBtn);
    panel.appendChild(head);

    const listBox = document.createElement('div');
    listBox.style.cssText = 'display:flex;flex-direction:column;gap:10px;overflow-y:auto;padding-right:2px';
    for (let i = 0; i < sortedMaps.length; i++) {
      const item = sortedMaps[i];
      const isCurrent = item.pkg === currentPkg;
      const row = document.createElement('div');
      row.setAttribute('data-picker-map-pkg', item.pkg);
      row.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 14px;border-radius:15px;background:' + (isCurrent ? 'rgba(16,185,129,.16)' : 'rgba(30,41,59,.78)') + ';border:1.5px solid ' + (isCurrent ? '#10b981' : 'rgba(255,255,255,.12)');

      const infoWrap = document.createElement('div');
      infoWrap.style.cssText = 'display:flex;align-items:center;gap:11px;min-width:0;flex:1;cursor:pointer';
      if (item.icon && String_startsWith(item.icon, 'data:image/')) {
        const ic = document.createElement('img');
        ic.src = item.icon;
        ic.alt = '';
        ic.style.cssText = 'width:40px;height:40px;border-radius:10px;flex-shrink:0';
        infoWrap.appendChild(ic);
      }
      const textCol = document.createElement('div');
      textCol.style.cssText = 'min-width:0;flex:1';
      const nameLine = document.createElement('div');
      nameLine.style.cssText = 'display:flex;align-items:center;gap:7px;flex-wrap:wrap;font-size:15.5px;font-weight:700;color:#f8fafc';
      const nmSpan = document.createElement('span');
      nmSpan.textContent = item.name;
      nameLine.appendChild(nmSpan);
      if (item.versionName) {
        const verTag = document.createElement('span');
        verTag.style.cssText = 'padding:1px 7px;border-radius:999px;font-size:11.5px;font-weight:600;background:rgba(56,189,248,.18);color:#7dd3fc';
        verTag.textContent = String_startsWith(item.versionName, 'v') ? item.versionName : ('v' + item.versionName);
        nameLine.appendChild(verTag);
      }
      if (isCurrent) {
        const curBadge = document.createElement('span');
        curBadge.style.cssText = 'padding:2px 8px;border-radius:999px;font-size:11.5px;font-weight:700;background:#10b981;color:#042f2e';
        curBadge.textContent = '当前已绑定';
        nameLine.appendChild(curBadge);
      }
      const pkgLine = document.createElement('div');
      pkgLine.style.cssText = 'font:12px ui-monospace,monospace;color:#94a3b8;margin-top:3px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap';
      pkgLine.textContent = item.pkg + (item.isSystemApp ? ' · 系统预装' : ' · 用户安装');
      textCol.appendChild(nameLine);
      textCol.appendChild(pkgLine);
      infoWrap.appendChild(textCol);
      infoWrap.onclick = () => {
        closePipMapPickerModal();
        bindAndLaunchMapPackage(dashboardToken, item, false);
      };

      const actCol = document.createElement('div');
      actCol.style.cssText = 'display:flex;align-items:center;gap:8px;flex-shrink:0';
      const pipBtn = document.createElement('button');
      pipBtn.type = 'button';
      pipBtn.setAttribute('data-picker-pip', item.pkg);
      pipBtn.style.cssText = 'height:38px;padding:0 14px;border-radius:11px;border:none;background:#10b981;color:#042f2e;font:700 13.5px sans-serif;cursor:pointer';
      pipBtn.textContent = '画中画启动';
      pipBtn.onclick = () => {
        closePipMapPickerModal();
        bindAndLaunchMapPackage(dashboardToken, item, false);
      };
      const fullBtn = document.createElement('button');
      fullBtn.type = 'button';
      fullBtn.setAttribute('data-picker-full', item.pkg);
      fullBtn.style.cssText = 'height:38px;padding:0 12px;border-radius:11px;border:1px solid rgba(255,255,255,.22);background:#1e293b;color:#e2e8f0;font:600 13px sans-serif;cursor:pointer';
      fullBtn.textContent = '全屏打开';
      fullBtn.onclick = () => {
        closePipMapPickerModal();
        bindAndLaunchMapPackage(dashboardToken, item, true);
      };
      actCol.appendChild(pipBtn);
      actCol.appendChild(fullBtn);

      row.appendChild(infoWrap);
      row.appendChild(actCol);
      listBox.appendChild(row);
    }

    panel.appendChild(listBox);
    mask.appendChild(panel);
    document.body.appendChild(mask);
  }

  function ensurePipFullscreenOverlayButton() {
    const hole = document.getElementById('pip-hole');
    if (!hole || document.getElementById('pip-expand-fullscreen')) return;
    const styleEl = document.createElement('style');
    styleEl.textContent = '#pip-expand-fullscreen{position:absolute;top:11px;right:12px;z-index:18;display:none;align-items:center;gap:4px;height:32px;padding:0 13px;border-radius:18px;border:1px solid rgba(255,255,255,.32);background:rgba(12,20,34,.74);color:#f8fafc;font:600 12.5px sans-serif;backdrop-filter:blur(6px);cursor:pointer;box-shadow:0 3px 10px rgba(0,0,0,.28)}#pip-expand-fullscreen:active{transform:scale(.95);background:var(--accent)}#pip-hole.pip-active #pip-expand-fullscreen{display:inline-flex}#pip-map-picker-btn{position:absolute;left:12px;bottom:11px;z-index:19;display:none;align-items:center;gap:5px;height:34px;padding:0 14px;border-radius:18px;border:1px solid rgba(255,255,255,.34);background:rgba(12,20,34,.78);color:#f8fafc;font:600 13px sans-serif;backdrop-filter:blur(6px);cursor:pointer;box-shadow:0 4px 12px rgba(0,0,0,.32)}#pip-map-picker-btn:active{transform:scale(.95);background:var(--accent)}';
    document.head.appendChild(styleEl);
    const btn = document.createElement('button');
    btn.id = 'pip-expand-fullscreen';
    btn.type = 'button';
    btn.setAttribute('aria-label', '全屏打开当前画中画地图');
    btn.textContent = '全屏 ↗';
    btn.onclick = (ev) => {
      if (ev && typeof ev.stopPropagation === 'function') ev.stopPropagation();
      if (!dashboardToken || !native || typeof native.pipExpandFullscreenFor !== 'function') return;
      const res = safeJsonParse(native.pipExpandFullscreenFor(dashboardToken), defineFrozenRecord({ ok: false }));
      if (!isResultOk(res)) {
        showToast((res && res.error) || '当前无法全屏打开地图');
      }
    };
    const pickBtn = document.createElement('button');
    pickBtn.id = 'pip-map-picker-btn';
    pickBtn.type = 'button';
    pickBtn.setAttribute('aria-label', '选择高德或百度导航地图版本');
    pickBtn.textContent = '🗺️ 选择高德/地图';
    pickBtn.onclick = (ev) => {
      if (ev && typeof ev.stopPropagation === 'function') ev.stopPropagation();
      openPipMapPickerModal();
    };
    hole.appendChild(btn);
    hole.appendChild(pickBtn);
    refreshPipMapPickerButtonVisibility();
  }

  function syncMapHoleFor(callerTok) {
    const tok = String(callerTok || '');
    if (!tok || !native || typeof native.setMapHoleRectFor !== 'function') return false;
    const hole = document.getElementById('pip-hole');
    if (!hole) return false;
    const r = hole.getBoundingClientRect();
    if (!native.setMapHoleRectFor(tok, r.left, r.top, r.right, r.bottom)) return false;
    syncPipActionRectFor(tok);
    const wall = document.getElementById('dashboard-wallpaper');
    if (!wall) return true;
    // 逆向描摹地图镂空区内轮廓并保留当前主题圆角半径。
    const radius = Math.min(parseFloat(getComputedStyle(hole).borderRadius)||0,r.width/2,r.height/2);
    const contour = [];
    const corners = [
      [r.left + radius, r.top + radius, 270],
      [r.left + radius, r.bottom - radius, 180],
      [r.right - radius, r.bottom - radius, 90],
      [r.right - radius, r.top + radius, 0]
    ];
    for (let c = 0; c < corners.length; c++) {
      const corner = corners[c];
      const x = corner[0], y = corner[1], start = corner[2];
      for (let i=0;i<=8;i++) {
        const angle = (start-i*90/8)*Math.PI/180;
        Array_push(contour, (x+radius*Math.cos(angle))+'px '+(y+radius*Math.sin(angle))+'px');
      }
    }
    Array_push(contour, contour[0]);
    wall.style.clipPath='polygon(0 0,100% 0,100% 100%,0 100%,0 0,'+Array_join(contour, ',')+',0 0)';
    return true;
  }

  function syncMapHoleInternal() {
    return syncMapHoleFor(dashboardToken);
  }

  // -------------------- 原版 12 套主题引擎 (slot 0..11) --------------------
  function getThemesList() {
    return Array_isArray(window.CAROS_THEMES) ? window.CAROS_THEMES : [];
  }

  function getActiveThemeObj() {
    const list = getThemesList();
    const rawSlot = getDashboardKv('theme.slot', '5');
    const slotId = Math.max(0, Math.min(list.length - 1, parseInt(rawSlot, 10) || 0));
    return list[slotId] || list[0] || {
      id: 5, name: '北欧森林', wallpaper: '../themes/wp_5.jpg', iconDir: '../themes/t5', darkTheme: false,
      day: { bg: '#111714', cardBg: '#e8eee9', cardBorder: '#d5dfd7', radius: 14, text: '#1c2b23', sub: '#5d7066', accent: '#2d6a4f', green: '#2d6a4f', blue: '#2d6a4f', hot: '#c85a4b', line: '#d5dfd7', navBg: 'rgba(12,16,20,0.95)' },
      night: { bg: '#111714', cardBg: '#141b18', cardBorder: '#26342d', radius: 14, text: '#f1f5f9', sub: '#8ca196', accent: '#52b788', green: '#52b788', blue: '#52b788', hot: '#c85a4b', line: '#26342d', navBg: 'rgba(10,14,20,0.96)' }
    };
  }

  function hexToRgba(hex, alpha) {
    if (!hex || typeof hex !== 'string') return hex;
    if (String_startsWith(hex, 'rgba(') || String_startsWith(hex, 'rgb(')) return hex;
    const h = String_trim(String_replace(hex, '#', ''));
    if (h.length !== 6) return hex;
    const r = parseInt(String_slice(h, 0, 2), 16);
    const g = parseInt(String_slice(h, 2, 4), 16);
    const b = parseInt(String_slice(h, 4, 6), 16);
    return 'rgba(' + r + ',' + g + ',' + b + ',' + alpha + ')';
  }

  function setDashboardUiConfig(k, v) {
    const keyStr = String(k || '');
    const res = safeJsonParse(
      native && typeof native.setConfigFor === 'function'
        ? native.setConfigFor(dashboardToken, keyStr, String(v == null ? '' : v))
        : '{"ok":false,"denied":true}',
      defineFrozenRecord({ ok: false, denied: true })
    );
    if (isResultOk(res) && keyStr === 'theme_mode') {
      applyThemeFromConfig();
      emitInternal('theme.changed', CarOS.theme.current());
    }
    return res;
  }

  function syncSystemTheme() {
    if(!native || !native.nightMode || getDashboardKv('ui.view_mode','manual')!=='follow') return;
    const mode=native.nightMode()?'dark':'light';
    if(getDashboardConfig().theme_mode!==mode) setDashboardUiConfig('theme_mode',mode);
  }
  onInternal('ai.voice_state',event=>{
    if(native && typeof native.voiceConversationActiveFor === 'function') {
      const st = event && Object_hasOwn(event, 'state') ? event.state : '';
      native.voiceConversationActiveFor(dashboardToken, st === 'listening' || st === 'thinking' || st === 'speaking');
    }
  });
  onInternal('ai.overlay_sync',e=>{
    if(native && typeof native.updateFloatingOverlayFor === 'function' && e){
      native.updateFloatingOverlayFor(dashboardToken, !!e.chatOpen, String(e.state||'idle'), !!e.phoneMode,
        String(e.transcript||''), String(e.lastUser||''), String(e.lastAssistant||''));
    }
  });
  onInternal('system.appearance',syncSystemTheme);
  onInternal('host.resumed', () => {
    syncSystemTheme();
    appsCache = null;
    appsCacheAt = 0;
    refreshPipMapPickerButtonVisibility();
  });
  function setScopedKv(contextToken, k, v) {
    const keyStr = String(k || '');
    const valStr = v == null ? '' : String(v);
    const res = safeJsonParse(
      native && typeof native.setKvFor === 'function'
        ? native.setKvFor(String(contextToken || ''), keyStr, valStr)
        : '{"ok":false,"denied":true}',
      defineFrozenRecord({ ok: false, denied: true })
    );
    if (isResultOk(res)) {
      if (keyStr === 'theme.slot') applyThemeFromConfig();
      const ev = defineFrozenRecord({ key: keyStr, value: valStr });
      setTimeout_fn(() => emitInternal('kv.changed', ev), 0);
    }
    return res;
  }

  onInternal('kv.changed',e=>{
    if(e.key==='ui.force_land' && native && typeof native.performSystemNavFor === 'function') native.performSystemNavFor(dashboardToken, 'orientation');
    if(e.key==='ui.view_mode') syncSystemTheme();
    if(e.key==='ui.anim_on') document.body.classList.toggle('no-motion',e.value==='false');
  });
  function applyThemeFromConfig() {
    const cfg = getDashboardConfig();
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
    // 计算供桌面各卡片插件共享的主题着色与半透明表面色板变量。
    const accent = pal.accent || '#1677ff';
    const rgb = RegExp_test(/^#[0-9a-f]{6}$/i, accent)
      ? Array_map([1,3,5], i => parseInt(String_slice(accent, i, i+2),16)) : [22,119,255];
    const luminance = Array_map(Array_map(rgb, x => x / 255), x => x <= .04045 ? x / 12.92 : Math.pow((x+.055)/1.055,2.4));
    const light = .2126*luminance[0]+.7152*luminance[1]+.0722*luminance[2];
    const mix = isDarkSurface ? .30 : .22;
    const ink = Array_map(rgb, x => Math.round(x*(1-mix)+(isDarkSurface ? 255*mix : 0)));
    root.style.setProperty('--home-ink','rgb('+Array_join(ink, ',')+')');
    root.style.setProperty('--home-on',light > .20 ? '#0b1220' : '#fff');
    root.style.setProperty('--home-tint',hexToRgba(accent,isDarkSurface ? .17 : .11));
    root.style.setProperty('--home-glow',hexToRgba(accent,isDarkSurface ? .26 : .20));
    root.style.setProperty('--home-paper',pal.cardBg);
    root.style.setProperty('--home-edge',isDarkSurface ? 'rgba(255,255,255,.12)' : 'rgba(32,49,72,.11)');
    root.style.setProperty('--home-shine',isDarkSurface ? 'rgba(255,255,255,.045)' : 'rgba(255,255,255,.64)');
    root.style.setProperty('--nav-bg', isDarkSurface ? 'rgba(10,14,20,0.95)' : (pal.navBg || 'rgba(12,16,22,0.94)'));

    const themePayload = defineFrozenRecord({
      id: theme.id,
      name: theme.name,
      dark: isDarkSurface,
      nightMode: isNightMode,
      palette: pal,
      iconDir: theme.iconDir
    });
    emitInternal('theme.changed', themePayload);
    try {
      if (native && typeof native.setStudioThemeFor === 'function') {
        native.setStudioThemeFor(dashboardToken, safeJsonStringify(themePayload));
      }
    } catch (_) {}
  }

  function applyVirtualNavBarFromKv(callerTok) {
    const enabled = getDashboardKv('ui.virtual_navbar', '1') !== '0';
    const stage = document.getElementById('root-stage');
    if (stage) stage.classList.toggle('no-vbar', !enabled);
    const tok = String(callerTok || dashboardToken || '');
    if (native && typeof native.setImmersiveNavHiddenFor === 'function') {
      native.setImmersiveNavHiddenFor(tok, enabled);
    }
    setTimeout_fn(syncMapHoleInternal, 80);
  }

  let dashboardPickerModalOpen = false;

  function syncMapPassThroughFromModals() {
    let hasActiveModal = dashboardPickerModalOpen;
    Map_forEach(modalOwners, (depth) => {
      if (depth > 0) hasActiveModal = true;
    });
    if (native && typeof native.setMapPassThroughFor === 'function') {
      native.setMapPassThroughFor(dashboardToken, !hasActiveModal);
    }
  }

  function setModalOpenFor(ownerId, open) {
    const ownerKey = String_trim(String(ownerId || ''));
    if (!ownerKey || !Set_has(activePluginIds, ownerKey)) {
      if (ownerKey) Map_delete(modalOwners, ownerKey);
      syncMapPassThroughFromModals();
      return false;
    }
    if (open) {
      const ownerTok = String(Map_get(pluginTokenMap, ownerKey) || '');
      if (!ownerTok || (native && typeof native.hasCapabilityFor === 'function' && !native.hasCapabilityFor(ownerTok, 'sys.control'))) {
        return false;
      }
      const prevDepth = Map_get(modalOwners, ownerKey) || 0;
      Map_set(modalOwners, ownerKey, prevDepth + 1);
    } else {
      Map_delete(modalOwners, ownerKey);
    }
    syncMapPassThroughFromModals();
    return true;
  }

  function resolveMapFamily(rawPkg, explicitType, appName) {
    const exp = String_trim(String_toLowerCase(String(explicitType || '')));
    if (exp === 'amap' || exp === 'baidu') return exp;
    const low = String_trim(String_toLowerCase(String(rawPkg || '')));
    if (low === 'cc.dicore.caros' || low === 'com.xiaodi.caros') return '';
    if (low) {
      if (low === 'com.autonavi.minimap' ||
          String_startsWith(low, 'com.autonavi.') ||
          String_startsWith(low, 'com.amap.') ||
          String_indexOf(low, 'amapauto') >= 0 ||
          String_indexOf(low, 'autonavi') >= 0 ||
          String_startsWith(low, 'com.byd.autonavi')) {
        return 'amap';
      }
      if (low === 'com.baidu.mapauto' ||
          String_startsWith(low, 'com.baidu.navi') ||
          String_startsWith(low, 'com.baidu.mapauto') ||
          String_startsWith(low, 'com.baidu.baidumap') ||
          String_indexOf(low, 'baidunavi') >= 0 ||
          String_indexOf(low, 'baidumap') >= 0) {
        return 'baidu';
      }
    }
    const nm = String_trim(String(appName || ''));
    if (nm) {
      const lowNm = String_toLowerCase(nm);
      if (String_indexOf(nm, '高德') >= 0 ||
          String_indexOf(lowNm, 'amap') >= 0 ||
          String_indexOf(lowNm, 'autonavi') >= 0) {
        return 'amap';
      }
      if (String_indexOf(nm, '百度地图') >= 0 ||
          String_indexOf(nm, '百度导航') >= 0 ||
          String_indexOf(lowNm, 'baidumap') >= 0 ||
          (String_indexOf(nm, '百度') >= 0 && String_indexOf(nm, '车机') >= 0)) {
        return 'baidu';
      }
    }
    return '';
  }

  function computeMapPackageRank(rawPkg, rawName) {
    const low = String_trim(String_toLowerCase(String(rawPkg || '')));
    const nm = String(rawName || '');
    const fam = resolveMapFamily(low, '', nm);
    if (fam === 'baidu') {
      if (String_indexOf(nm, '自装共存版') >= 0) return 0;
      if (low === 'com.baidu.naviauto') return 0;
      if (String_startsWith(low, 'com.baidu.navi') || String_indexOf(low, 'baidunavi') >= 0) return 1;
      return 2;
    }
    if (fam === 'amap') {
      if (low === 'com.autonavi.minimap' || String_indexOf(nm, '移动版') >= 0) return 3;
      if (String_startsWith(low, 'com.byd.autonavi') || RegExp_test(/\.byd$/i, low) || String_indexOf(nm, '原车自带') >= 0) {
        return 2;
      }
      if (low !== 'com.autonavi.amapauto') {
        return 0;
      }
      return 1;
    }
    return 99;
  }

  function selectBestMapPackageFromList(validList, savedPkg) {
    if (!Array_isArray(validList) || validList.length === 0) return '';
    if (savedPkg && Array_some(validList, a => a && a.pkg === savedPkg)) {
      return savedPkg;
    }
    let bestPkg = '';
    let bestRank = 999;
    for (let i = 0; i < validList.length; i++) {
      const item = validList[i];
      if (!item || !item.pkg) continue;
      const rank = computeMapPackageRank(item.pkg, item.name);
      if (rank < bestRank) {
        bestRank = rank;
        bestPkg = item.pkg;
      }
    }
    return bestPkg || (validList[0] && validList[0].pkg) || '';
  }

  let appsCache = null;
  let appsCacheAt = 0;
  const categoryRules = defineFrozenRecord({
    music: /音乐|汽水|酷狗|酷我|网易云|spotify|(?:^|\.)(?:music|qqmusic|kugou|kuwo|cloudmusic|luna|soda)(?:\.|$)/i,
    weather: /天气|气象|weather/i,
    radio: /电台|收音机|广播|喜马拉雅|蜻蜓FM|radio|ximalaya|qingting/i
  });
  function listAppsForToken(contextToken, kw) {
    const tok = String(contextToken || '');
    if (!tok || !native || typeof native.listAppsFor !== 'function') {
      return makeDeniedFrozenArray('car.provider');
    }
    if (typeof native.hasCapabilityFor === 'function' && !native.hasCapabilityFor(tok, 'car.provider')) {
      return makeDeniedFrozenArray('car.provider');
    }
    const key = String(kw || '');
    const now = Date.now();
    const fresh = appsCache && (now - appsCacheAt) < 30000;
    if (!fresh) {
      const parsed = safeJsonParse(native.listAppsFor(tok, ''), null);
      if (!Array_isArray(parsed)) {
        return makeDeniedFrozenArray('car.provider');
      }
      appsCache = parsed;
      appsCacheAt = now;
    }
    const q = key ? String_toLowerCase(key) : '';
    const matched = !q
      ? appsCache
      : Array_filter(appsCache, a => a && (
          String_indexOf(String_toLowerCase(String(a.name || '')), q) >= 0 ||
          String_indexOf(String_toLowerCase(String(a.pkg || '')), q) >= 0
        ));
    const out = [];
    for (let i = 0; i < matched.length; i++) {
      const a = matched[i];
      if (a && typeof a === 'object') {
        const pkgStr = String(a.pkg || '');
        const nameStr = String(a.name || pkgStr);
        const fam = resolveMapFamily(pkgStr, Object_hasOwn(a, 'mapType') ? a.mapType : '', nameStr);
        const rec = {
          pkg: pkgStr,
          name: nameStr,
          label: String(a.label || nameStr),
          icon: String(a.icon || ''),
          versionName: Object_hasOwn(a, 'versionName') ? String(a.versionName || '') : '',
          isSystemApp: Object_hasOwn(a, 'isSystemApp') ? !!a.isSystemApp : false
        };
        if (fam) rec.mapType = fam;
        Array_push(out, defineFrozenRecord(rec));
      }
    }
    defineOwnDataProp(out, 'then', undefined, false, false, false);
    return Object_freeze(out);
  }
  function categoryAppsFor(contextToken, kind) {
    if (!contextToken) return makeDeniedFrozenArray('car.provider');
    const apps = listAppsForToken(contextToken, '');
    if (Object_hasOwn(apps, 'denied') && apps.denied === true) return apps;
    const filtered = Array_map(Array_filter(apps, a => {
      if (!a || !a.pkg) return false;
      const fam = resolveMapFamily(a.pkg, a.mapType, a.name);
      if (kind === 'nav') return !!fam;
      return Object_hasOwn(categoryRules, kind) &&
        !fam && RegExp_test(categoryRules[kind], (a.name || '')+' '+a.pkg);
    }), a => {
      const fam = resolveMapFamily(a.pkg, a.mapType, a.name);
      const rec = {
        pkg: a.pkg,
        name: a.name || a.pkg,
        label: a.name || a.pkg,
        icon: a.icon || '',
        versionName: a.versionName || '',
        isSystemApp: !!a.isSystemApp
      };
      if (fam) rec.mapType = fam;
      return defineFrozenRecord(rec);
    });
    defineOwnDataProp(filtered, 'then', undefined, false, false, false);
    return Object_freeze(filtered);
  }
  function chooseAppFor(contextToken, kind, pkg) {
    const candidates = categoryAppsFor(contextToken, kind);
    const chosen = Array_find(candidates, a => a && a.pkg === pkg);
    if (!contextToken || !chosen) return false;
    const kvRes = setScopedKv(contextToken, 'apps.default.' + kind, pkg);
    if (!isResultOk(kvRes)) return false;
    if (kind === 'nav') {
      const fam = resolveMapFamily(pkg, chosen.mapType, chosen.name) || 'baidu';
      const cfgRes = safeJsonParse(
        native && typeof native.setConfigFor === 'function'
          ? native.setConfigFor(contextToken, 'nav_map', fam)
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      );
      if (!isResultOk(cfgRes)) return false;
      // 在「常用应用 → 导航」切换不同高德或百度包时，立即重绑画中画虚拟屏投射所选包名
      if (native && typeof native.pipOpenAppFor === 'function') {
        native.pipOpenAppFor(contextToken, pkg);
      }
    }
    return true;
  }
  function preferredAppFor(contextToken, kind) {
    if (!contextToken) return '';
    const list = categoryAppsFor(contextToken, kind);
    if (Object_hasOwn(list, 'denied') && list.denied === true) return '';
    const saved = native && typeof native.getKvFor === 'function'
      ? native.getKvFor(String(contextToken), 'apps.default.'+kind, '')
      : '';
    if (kind !== 'nav') {
      if (saved && Array_some(list, a => a && a.pkg === saved)) return saved;
      if (kind === 'music') {
        const mState = safeJsonParse(
          native && typeof native.musicStateFor === 'function'
            ? native.musicStateFor(String(contextToken))
            : '{}',
          createNullRecord()
        );
        const activeMusicPkg = mState && typeof mState.pkg === 'string' ? String_trim(mState.pkg) : '';
        if (activeMusicPkg && Array_some(list, a => a && a.pkg === activeMusicPkg)) {
          return activeMusicPkg;
        }
        const sodaApp = Array_find(
          list,
          a => a && (
            RegExp_test(/(?:^com\.luna\.|soda\.music|^com\.ss\.android\.soda)/i, String(a.pkg || '')) ||
            String_indexOf(String(a.name || ''), '汽水音乐') >= 0
          )
        );
        if (sodaApp && sodaApp.pkg) return sodaApp.pkg;
      }
      return (list[0] || createNullRecord()).pkg || '';
    }
    const cfg = safeJsonParse(
      native && typeof native.getConfigFor === 'function'
        ? native.getConfigFor(String(contextToken))
        : '{}',
      createNullRecord()
    );
    const type = cfg.nav_map === 'amap' ? 'amap' : 'baidu';
    const valid = Array_filter(list, a => resolveMapFamily(a.pkg, a.mapType, a.name) === type);
    if (valid.length > 0) {
      return selectBestMapPackageFromList(valid, saved);
    }
    if (saved && Array_some(list, a => a.pkg === saved)) return saved;
    return selectBestMapPackageFromList(list, '');
  }
  function openCategoryFor(contextToken, kind) {
    if (!contextToken) return false;
    const pkg = preferredAppFor(contextToken, kind);
    if (!pkg) return false;
    if (kind === 'nav') {
      if (native && typeof native.pipOpenAppFor === 'function' && hasHostDomain(contextToken, 'sys.control')) {
        const appRes = safeJsonParse(native.pipOpenAppFor(contextToken, pkg), defineFrozenRecord({ ok: false }));
        if (isResultOk(appRes)) return true;
      }
      const navList = categoryAppsFor(contextToken, 'nav');
      const matchedItem = Array_isArray(navList) ? Array_find(navList, x => x && x.pkg === pkg) : null;
      const fam = resolveMapFamily(pkg, matchedItem && matchedItem.mapType, matchedItem && matchedItem.name) || 'baidu';
      const r = safeJsonParse(
        native && typeof native.pipOpenFor === 'function'
          ? native.pipOpenFor(contextToken, fam)
          : '{"ok":false}',
        defineFrozenRecord({ ok: false })
      );
      return isResultOk(r);
    }
    return native && typeof native.launchAppFor === 'function' ? !!native.launchAppFor(contextToken, pkg) : false;
  }
  function setThemeForToken(contextToken, slotIdOrName) {
    if (!contextToken) return null;
    const list = getThemesList();
    let target = null;
    if (typeof slotIdOrName === 'number' || RegExp_test(/^\d+$/, String(slotIdOrName))) {
      const idx = parseInt(String(slotIdOrName), 10);
      target = Array_find(list, (t) => t.id === idx);
    } else {
      const kw = String_toLowerCase(String(slotIdOrName || ''));
      target = Array_find(list, (t) => String_indexOf(String_toLowerCase(String(t.name || '')), kw) >= 0 || String_indexOf(String_toLowerCase(String(t.slug || '')), kw) >= 0);
    }
    if (!target) return null;
    const kvRes = setScopedKv(contextToken, 'theme.slot', String(target.id));
    if (!isResultOk(kvRes)) return null;
    return target;
  }
  const studioFacade = defineFrozenRecord({ open: unboundDeniedSync });
  const settingsUiFacade = defineFrozenRecord({
    open: unboundDeniedSync,
    close: unboundDeniedSync
  });
  const CarOS = defineFrozenRecord({
    on: () => noopDispose,
    off,
    emit: unboundPublicEmit,
    toast: unboundDeniedSync,
    setModalOpen: unboundDeniedSync,
    applyTheme: unboundDeniedSync,
    syncMapHole: unboundDeniedSync,
    getCard1Rect: () => {
      const el = document.getElementById('slot-bottom-1');
      return el ? el.getBoundingClientRect() : defineFrozenRecord({ left: 9, top: 456, width: 209, height: 108 });
    },
    getTopBarRect: () => {
      const el = document.getElementById('slot-top-bar');
      return el ? el.getBoundingClientRect() : defineFrozenRecord({ left: 9, top: 3, width: 1079, height: 32 });
    },
    theme: defineFrozenRecord({
      list: getThemesList,
      current: () => {
        const cfg = getDashboardConfig();
        const t = getActiveThemeObj();
        const nightMode = cfg.theme_mode === 'dark';
        return defineFrozenRecord({
          id: t.id, name: t.name, dark: nightMode || !!t.darkTheme, nightMode,
          wallpaper: t.wallpaper, preview: t.preview, iconDir: t.iconDir,
          palette: nightMode ? (t.night || t.day) : (t.day || t.night)
        });
      },
      set: () => null,
      icon: (fileName) => {
        const t = getActiveThemeObj();
        if (Set_has(THEMED_ICON_SET, fileName) && t && t.iconDir) {
          return t.iconDir + '/' + fileName;
        }
        return '../icons/' + fileName;
      }
    }),
    system: defineFrozenRecord({
      categoryApps: () => makeDeniedFrozenArray('car.provider'),
      chooseApp: () => false,
      preferredApp: () => '',
      openCategory: () => false,
      oemVoice: unboundDeniedSync,
      learn: () => false,
      nav: () => false,
      setVirtualNavBar: unboundDeniedSync,
      isVirtualNavBarEnabled: () => getDashboardKv('ui.virtual_navbar', '1') !== '0',
      status: unboundDeniedSync,
      openPage: () => false,
      oneClickAuthorize: unboundDeniedAsync,
      toggleAdb: unboundDeniedAsync,
      collectLogs: unboundDeniedAsync,
      lanCompanion: unboundDeniedSync,
      rebootApp: () => false
    }),
    config: defineFrozenRecord({
      get: () => safeJsonParse(native && typeof native.getConfigFor === 'function' ? native.getConfigFor('') : '{}', createNullRecord()),
      set: unboundDeniedSync,
      saveAiApi: unboundDeniedAsync,
      fetchLlmModels: unboundDeniedAsync
    }),
    kv: defineFrozenRecord({
      get: (k, def) => {
        const fallback = def == null ? '' : String(def);
        return native && typeof native.getKvFor === 'function'
          ? native.getKvFor('', String(k || ''), fallback)
          : fallback;
      },
      set: unboundDeniedSync
    }),
    byd: defineFrozenRecord({
      capabilities: unboundDeniedSync,
      telemetry: unboundDeniedSync,
      action: unboundDeniedSync,
      read: unboundDeniedSync,
      write: unboundDeniedSync,
      writeArray: unboundDeniedSync,
      searchFids: () => makeDeniedFrozenArray('byd.read')
    }),
    privilege: defineFrozenRecord({
      status: unboundDeniedSync,
      matrix: unboundDeniedSync,
      setPermission: unboundDeniedSync,
      getProp: unboundDeniedSync,
      queryProvider: unboundDeniedAsync,
      getSetting: unboundDeniedAsync,
      putSetting: unboundDeniedAsync,
      keyEvent: unboundDeniedAsync,
      exec: unboundDeniedAsync
    }),
    music: defineFrozenRecord({
      state: unboundDeniedSync,
      play: unboundDeniedSync,
      control: () => false,
      volume: () => -1,
      setVolume: () => -1
    }),
    pip: defineFrozenRecord({
      open: unboundDeniedSync,
      openApp: unboundDeniedSync,
      navigate: unboundDeniedSync,
      stop: unboundDeniedSync,
      expandFullscreen: unboundDeniedSync,
      location: unboundDeniedAsync,
      searchPoi: unboundDeniedAsync
    }),
    speech: defineFrozenRecord({
      cue: unboundDeniedSync,
      conversationActive: unboundDeniedSync,
      startAsr: unboundDeniedSync,
      stopAsr: unboundDeniedSync,
      speak: unboundDeniedSync,
      stopTts: unboundDeniedSync,
      chime: unboundDeniedSync
    }),
    llmChat: unboundDeniedAsync,
    webSearch: unboundDeniedAsync,
    httpFetch: unboundDeniedAsync,
    shellExec: unboundDeniedAsync,
    listApps: () => makeDeniedFrozenArray('car.provider'),
    launchApp: () => false,
    getLocation: unboundDeniedSync,
    plugins: defineFrozenRecord({
      list: () => makeDeniedFrozenArray('plugin.manage'),
      readFile: () => '',
      readFileAsync: unboundDeniedAsync,
      writeFileAsync: unboundDeniedAsync,
      writeFile: unboundDeniedSync,
      create: unboundDeniedSync,
      setEnabled: unboundDeniedSync,
      rollback: unboundDeniedSync,
      resetBuiltin: unboundDeniedSync,
      remove: unboundDeniedSync,
      installZipUrl: unboundDeniedAsync,
      invokeDex: (id, cls, method, arg) => safeJsonParse(native ? native.pluginInvokeDex(id, cls, method || 'run', arg || '') : '{"ok":false}', defineFrozenRecord({ ok: false })),
      hotReload: unboundDeniedSync,
      hotReloadAsync: unboundDeniedAsync,
      reloadAll: unboundDeniedSync
    }),
    studio: studioFacade,
    settingsUI: settingsUiFacade,
    getAiTools: () => {
      const arr = [];
      Map_forEach(aiTools, (entry) => {
        const ownerId = entry && entry.pluginId ? String(entry.pluginId) : '';
        if (!ownerId || !Set_has(activePluginIds, ownerId) || Map_get(pluginAiProviderCache, ownerId) !== true) {
          return;
        }
        Array_push(arr, defineFrozenRecord({
          name: entry.name,
          description: entry.description,
          parameters: cloneFrozenMetadata(entry.parameters),
          pluginId: ownerId
        }));
      });
      defineOwnDataProp(arr, 'then', undefined, false, false, false);
      return Object_freeze(arr);
    },
    invokeAiTool: unboundDeniedAsync
  });
  Object_defineProperty(window, 'CarOS', defineFrozenRecord({ value: CarOS, writable: false, configurable: false }));
  // 兼容旧版或自定义设置插件唤起原生工作室窗口。
  Object_defineProperty(window, '__carosHostStudio', defineFrozenRecord({
    value: defineFrozenRecord({show: CarOS.studio.open}),
    writable: false,
    configurable: false
  }));
  Object_defineProperty(window, 'CarOSStudio', defineFrozenRecord({
    value: CarOS.studio,
    writable: false,
    configurable: false
  }));

  function buildPublicApi() {
    const base = createNullRecord(CarOS);
    defineOwnDataProp(base, 'on', () => noopDispose, true, false, false);
    defineOwnDataProp(base, 'setTimeout', () => 0, true, false, false);
    defineOwnDataProp(base, 'api', base, false, false, false);
    return Object_freeze(base);
  }
  const publicApi = buildPublicApi();

  function createScopedByd(contextToken) {
    return defineFrozenRecord({
      capabilities: () => safeJsonParse(
        native && typeof native.bydCapabilitiesFor === 'function'
          ? native.bydCapabilitiesFor(contextToken)
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      ),
      telemetry: () => safeJsonParse(
        native && typeof native.bydTelemetryFor === 'function'
          ? native.bydTelemetryFor(contextToken)
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      ),
      searchFids: (kw, limit) => {
        const res = safeJsonParse(
          native && typeof native.bydSearchFidsFor === 'function'
            ? native.bydSearchFidsFor(contextToken, String(kw || ''), Number(limit || 50))
            : '{"ok":false,"denied":true}',
          null
        );
        if (!Array_isArray(res)) return makeDeniedFrozenArray('byd.read');
        defineOwnDataProp(res, 'then', undefined, false, false, false);
        return Object_freeze(res);
      },
      action: (act, params) => safeJsonParse(native && native.bydActionFor ? native.bydActionFor(contextToken, act, safeJsonStringify(params || createNullRecord())) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      read: (dev, fid, kind) => safeJsonParse(native && native.bydReadFor ? native.bydReadFor(contextToken, dev, String(fid), kind || 'auto') : '{"ok":false}', defineFrozenRecord({ ok: false })),
      write: (dev, fid, val) => safeJsonParse(native && native.bydWriteFor ? native.bydWriteFor(contextToken, dev, String(fid), Number(val)) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      writeArray: (dev, fids, vals) => safeJsonParse(native && native.bydWriteArrayFor ? native.bydWriteArrayFor(contextToken, dev, safeJsonStringify(fids || []), safeJsonStringify(vals || [])) : '{"ok":false}', defineFrozenRecord({ ok: false }))
    });
  }
  function createScopedPrivilege(contextToken, pluginId) {
    return defineFrozenRecord({
      status: () => safeJsonParse(native && native.privilegeStatus ? native.privilegeStatus(contextToken) : '{}', defineFrozenRecord({ ok: false })),
      matrix: () => safeJsonParse(native && native.privilegeMatrix ? native.privilegeMatrix(contextToken) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      setPermission: (targetId, perm, mode) => {
        const target = String(targetId || '');
        const res = safeJsonParse(
          native && native.setPluginPermission
            ? native.setPluginPermission(contextToken, target, String(perm || ''), String(mode || 'default'))
            : '{"ok":false}',
          defineFrozenRecord({ ok: false })
        );
        if (isResultOk(res)) {
          refreshPluginBydReadGrant(target);
        }
        return res;
      },
      getProp: (key) => safeJsonParse(native && native.sysGetProp ? native.sysGetProp(contextToken, String(key || '')) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      queryProvider: (uri, projection, selection, limit) => makeRpcFor(pluginId, (reqId) => native.sysQueryProviderAsync(reqId, contextToken, String(uri || ''), safeJsonStringify(projection || []), String(selection || ''), Number(limit || 60))),
      getSetting: (ns, key) => makeRpcFor(pluginId, (reqId) => native.sysSettingAsync(reqId, contextToken, 'get', String(ns || 'system'), String(key || ''), '')),
      putSetting: (ns, key, val) => makeRpcFor(pluginId, (reqId) => native.sysSettingAsync(reqId, contextToken, 'put', String(ns || 'system'), String(key || ''), String(val == null ? '' : val))),
      keyEvent: (keycode) => makeRpcFor(pluginId, (reqId) => native.sysKeyEventAsync(reqId, contextToken, Number(keycode))),
      exec: (cmd, timeoutMs) => makeRpcFor(pluginId, (reqId) => native.shellExecForAsync(reqId, contextToken, String(cmd || ''), true, Number(timeoutMs || 15000)))
    });
  }
  function createScopedSystem(contextToken, pluginId) {
    return defineFrozenRecord(CarOS.system, {
      categoryApps: (kind) => categoryAppsFor(contextToken, kind),
      chooseApp: (kind, pkg) => chooseAppFor(contextToken, kind, pkg),
      preferredApp: (kind) => preferredAppFor(contextToken, kind),
      openCategory: (kind) => openCategoryFor(contextToken, kind),
      oemVoice: (text) => safeJsonParse(
        native && typeof native.oemVoiceFor === 'function'
          ? native.oemVoiceFor(contextToken, String(text || ''))
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true, handled: false })
      ),
      setVirtualNavBar: (enabled) => {
        const res = setScopedKv(contextToken, 'ui.virtual_navbar', enabled ? '1' : '0');
        if (isResultOk(res)) applyVirtualNavBarFromKv(contextToken);
        return res;
      },
      status: () => safeJsonParse(
        native && typeof native.getSystemStatusFor === 'function'
          ? native.getSystemStatusFor(contextToken)
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      ),
      learn: (active) => native && typeof native.learnButtonFor === 'function' ? !!native.learnButtonFor(contextToken, !!active) : false,
      nav: (action) => native && typeof native.performSystemNavFor === 'function' ? !!native.performSystemNavFor(contextToken, String(action || '')) : false,
      openPage: (page) => {
        const cleanPage = String_trim(String_toLowerCase(String(page || '')));
        if (cleanPage === 'default_home') {
          lastDefaultHomeOpenAt = Date.now();
        }
        return native && typeof native.openSystemPageFor === 'function'
          ? !!native.openSystemPageFor(contextToken, String(page || ''))
          : false;
      },
      oneClickAuthorize: () => makeRpcFor(pluginId, (reqId) => native.oneClickAuthorizeForAsync(reqId, contextToken)),
      toggleAdb: (enable) => makeRpcFor(pluginId, (reqId) => native.toggleAdbForAsync(reqId, contextToken, !!enable)),
      collectLogs: () => makeRpcFor(pluginId, (reqId) => native.collectLogsForAsync(reqId, contextToken)),
      lanCompanion: (action) => safeJsonParse(
        native && typeof native.lanCompanionControlFor === 'function'
          ? native.lanCompanionControlFor(contextToken, String(action || 'status'))
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      ),
      rebootApp: () => native && typeof native.rebootAppFor === 'function' ? !!native.rebootAppFor(contextToken) : false
    });
  }
  function createScopedTheme(contextToken) {
    return defineFrozenRecord(CarOS.theme, {
      set: (slotIdOrName) => setThemeForToken(contextToken, slotIdOrName)
    });
  }
  function createScopedKv(contextToken) {
    return defineFrozenRecord(CarOS.kv, {
      get: (k, def) => {
        const fallback = def == null ? '' : String(def);
        return native && typeof native.getKvFor === 'function'
          ? native.getKvFor(contextToken, String(k || ''), fallback)
          : fallback;
      },
      set: (k, v) => setScopedKv(contextToken, k, v)
    });
  }
  function createScopedMusic(contextToken) {
    return defineFrozenRecord(CarOS.music, {
      state: () => safeJsonParse(
        native && typeof native.musicStateFor === 'function'
          ? native.musicStateFor(contextToken)
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      ),
      play: (q, artist, mode) => safeJsonParse(
        native && typeof native.musicPlayFor === 'function'
          ? native.musicPlayFor(contextToken, String(q || ''), String(artist || ''), String(mode || 'search'))
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      ),
      control: (cmd) => native && typeof native.musicControlFor === 'function' ? !!native.musicControlFor(contextToken, String(cmd || 'play_pause')) : false,
      volume: (stream) => native && typeof native.mediaVolumeFor === 'function' ? native.mediaVolumeFor(contextToken, Number(stream)) : -1,
      setVolume: (stream, vol) => native && typeof native.setVolumeFor === 'function' ? native.setVolumeFor(contextToken, Number(stream), Number(vol)) : -1
    });
  }
  function createScopedConfig(contextToken, pluginId) {
    return defineFrozenRecord(CarOS.config, {
      get: () => safeJsonParse(
        native && typeof native.getConfigFor === 'function'
          ? native.getConfigFor(contextToken)
          : '{}',
        createNullRecord()
      ),
      set: (k, v) => {
        const keyStr = String(k || '');
        const valStr = String(v == null ? '' : v);
        const res = safeJsonParse(
          native && typeof native.setConfigFor === 'function'
            ? native.setConfigFor(contextToken, keyStr, valStr)
            : '{"ok":false,"denied":true}',
          defineFrozenRecord({ ok: false, denied: true })
        );
        if (isResultOk(res)) {
          if (keyStr === 'wake_word') emitInternal('voice.name', defineFrozenRecord({ name: v }));
          if (keyStr === 'theme_mode') { applyThemeFromConfig(); emitInternal('theme.changed', CarOS.theme.current()); }
          if (keyStr === 'nav_map') {
            const targetFam = valStr === 'amap' ? 'amap' : 'baidu';
            const navList = categoryAppsFor(contextToken, 'nav');
            if (Array_isArray(navList) && !(Object_hasOwn(navList, 'denied') && navList.denied === true)) {
              const matching = Array_filter(navList, a => a && resolveMapFamily(a.pkg, a.mapType, a.name) === targetFam);
              const curSaved = native && typeof native.getKvFor === 'function'
                ? native.getKvFor(contextToken, 'apps.default.nav', '')
                : '';
              const nextPkg = selectBestMapPackageFromList(matching, curSaved);
              if (nextPkg && nextPkg !== curSaved) {
                setScopedKv(contextToken, 'apps.default.nav', nextPkg);
              }
            }
            const holeEl = document.getElementById('pip-hole');
            const pipActiveNow = !!(holeEl && holeEl.classList.contains('pip-active'));
            const autoPipOn = (native && typeof native.getKvFor === 'function'
              ? native.getKvFor(contextToken, 'nav.auto_pip', 'true')
              : 'true') === 'true';
            if ((pipActiveNow || autoPipOn) && native && typeof native.pipOpenFor === 'function') {
              native.pipOpenFor(contextToken, targetFam);
            }
          }
        }
        return res;
      },
      saveAiApi: (payload) => makeRpcFor(pluginId, (reqId) => {
        if (!native || typeof native.saveAiApiSettingsForAsync !== 'function') throw new Error('当前宿主不支持 API 验证保存');
        native.saveAiApiSettingsForAsync(reqId, contextToken, safeJsonStringify(payload || createNullRecord()));
      }),
      fetchLlmModels: (payload) => makeRpcFor(pluginId, (reqId) => {
        if (!native || typeof native.fetchLlmModelsForAsync !== 'function') throw new Error('当前宿主不支持线上模型检测');
        native.fetchLlmModelsForAsync(reqId, contextToken, safeJsonStringify(payload || createNullRecord()));
      })
    });
  }
  function createScopedPip(contextToken, pluginId) {
    return defineFrozenRecord(CarOS.pip, {
      open: (mapType) => safeJsonParse(native && typeof native.pipOpenFor === 'function' ? native.pipOpenFor(contextToken, mapType || 'baidu') : '{"ok":false}', defineFrozenRecord({ ok: false })),
      openApp: (pkg) => safeJsonParse(native && typeof native.pipOpenAppFor === 'function' ? native.pipOpenAppFor(contextToken, String(pkg || '')) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      navigate: (dest, lat, lng, mapType) => safeJsonParse(native && typeof native.pipNavigateFor === 'function' ? native.pipNavigateFor(contextToken, dest || '', Number(lat || 0), Number(lng || 0), mapType || 'baidu') : '{"ok":false}', defineFrozenRecord({ ok: false })),
      stop: (mapType) => safeJsonParse(native && typeof native.pipStopFor === 'function' ? native.pipStopFor(contextToken, mapType || 'baidu') : '{"ok":false,"needOemFallback":true}', defineFrozenRecord({ ok: false, needOemFallback: true })),
      expandFullscreen: () => safeJsonParse(native && typeof native.pipExpandFullscreenFor === 'function' ? native.pipExpandFullscreenFor(contextToken) : '{"ok":false,"denied":true}', defineFrozenRecord({ ok: false, denied: true })),
      location: () => makeRpcFor(pluginId, (id) => {
        if (!native || typeof native.pipLocationForAsync !== 'function') throw new Error('当前宿主不支持实时定位接口');
        native.pipLocationForAsync(id, contextToken);
      }),
      searchPoi: (kw, city) => makeRpcFor(pluginId, (id) => {
        if (!native || typeof native.pipSearchPoiForAsync !== 'function') throw new Error('当前宿主不支持 POI 检索接口');
        native.pipSearchPoiForAsync(id, contextToken, String(kw || ''), String(city || ''));
      })
    });
  }
  function createScopedSpeech(contextToken) {
    return defineFrozenRecord({
      cue: (open) => native && typeof native.assistantCueFor === 'function' ? !!native.assistantCueFor(contextToken, !!open) : false,
      conversationActive: (active) => native && typeof native.voiceConversationActiveFor === 'function' ? !!native.voiceConversationActiveFor(contextToken, !!active) : false,
      startAsr: (tag, duck, chime) => native && typeof native.speechStartAsrFor === 'function' ? !!native.speechStartAsrFor(contextToken, String(tag || 'default'), !!duck, !!chime) : false,
      stopAsr: (submit) => native && typeof native.speechStopAsrFor === 'function' ? !!native.speechStopAsrFor(contextToken, !!submit) : false,
      speak: (text, speaker, releaseDuck) => native && typeof native.speechSpeakFor === 'function' ? !!native.speechSpeakFor(contextToken, String(text || ''), String(speaker || ''), releaseDuck !== false) : false,
      stopTts: () => native && typeof native.speechStopTtsFor === 'function' ? !!native.speechStopTtsFor(contextToken) : false,
      chime: (open) => native && typeof native.speechChimeFor === 'function' ? !!native.speechChimeFor(contextToken, !!open) : false
    });
  }
  function createScopedStudio(contextToken) {
    return defineFrozenRecord({
      open: () => native && typeof native.openStudioFor === 'function' ? !!native.openStudioFor(contextToken) : false
    });
  }
  function createScopedSettingsUi(contextToken) {
    return defineFrozenRecord({
      open: (detail) => scopedEmit(
        contextToken,
        'ui.openSettings',
        detail && typeof detail === 'object' ? toNullProtoClone(detail) : createNullRecord()
      ),
      close: () => {
        if (!contextToken || !native || typeof native.hasCapabilityFor !== 'function' || !native.hasCapabilityFor(contextToken, 'sys.control')) {
          return false;
        }
        emitInternal('host.settings.close', createNullRecord());
        return true;
      }
    });
  }
  function reloadScopedPlugin(contextToken, callerPluginId, targetId) {
    const target = String(targetId || callerPluginId);
    const auth = safeJsonParse(
      native && typeof native.authorizePluginHotReload === 'function'
        ? native.authorizePluginHotReload(contextToken, target)
        : '{"ok":false,"denied":true}',
      defineFrozenRecord({ ok: false, denied: true })
    );
    if (!isResultOk(auth)) return auth || unboundDeniedSync();
    return hotReloadPlugin(target);
  }
  function reloadAllScopedPlugins(contextToken) {
    const auth = safeJsonParse(
      native && typeof native.authorizePluginHotReload === 'function'
        ? native.authorizePluginHotReload(contextToken, '*')
        : '{"ok":false,"denied":true}',
      defineFrozenRecord({ ok: false, denied: true })
    );
    if (!isResultOk(auth)) return auth || unboundDeniedSync();
    bootAllPlugins();
    return defineFrozenRecord({ ok: true });
  }
  function createScopedPlugins(contextToken, pluginId, priv) {
    return defineFrozenRecord(CarOS.plugins, {
      list: () => {
        const res = safeJsonParse(
          native && typeof native.pluginsListFor === 'function'
            ? native.pluginsListFor(contextToken)
            : '{"ok":false,"denied":true}',
          null
        );
        if (!Array_isArray(res)) return makeDeniedFrozenArray('plugin.manage');
        defineOwnDataProp(res, 'then', undefined, false, false, false);
        return Object_freeze(res);
      },
      readFile: (id, file) => native && typeof native.pluginReadFor === 'function'
        ? String(native.pluginReadFor(contextToken, String(id || pluginId), file || 'plugin.js') || '')
        : '',
      readFileAsync: (id, file) => readFileAsyncFor(pluginId, contextToken, String(id || pluginId), file),
      writeFileAsync: (id, file, content) => sealSafePromise(Promise_then(makeRpcFor(pluginId, (reqId) => native.writePluginForAsync(reqId, contextToken, String(id || ''), file || 'plugin.js', content || '')), x => toNullProtoClone(x && Object_hasOwn(x, 'data') && x.data ? x.data : x))),
      writeFile: (id, file, content) => safeJsonParse(native && native.pluginWriteFor ? native.pluginWriteFor(contextToken, String(id || ''), file || 'plugin.js', content || '') : '{"ok":false}', defineFrozenRecord({ ok: false })),
      create: (spec) => safeJsonParse(native && native.pluginCreateFor ? native.pluginCreateFor(contextToken, safeJsonStringify(spec || createNullRecord())) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      setEnabled: (id, en) => {
        const target = String_trim(String(id || ''));
        const flag = !!en;
        const res = safeJsonParse(
          native && native.pluginSetEnabledFor
            ? native.pluginSetEnabledFor(contextToken, target, flag)
            : '{"ok":false}',
          defineFrozenRecord({ ok: false })
        );
        if (isResultOk(res) && target) {
          if (!flag) {
            unmountPlugin(target);
            emitInternal('plugins.changed', defineFrozenRecord({ id: target, action: 'disabled', enabled: false, ok: true }));
          } else {
            hotReloadPlugin(target);
          }
        }
        return res;
      },
      rollback: (id) => safeJsonParse(native && native.pluginRollbackFor ? native.pluginRollbackFor(contextToken, String(id || '')) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      resetBuiltin: (id) => safeJsonParse(native && native.pluginResetBuiltinFor ? native.pluginResetBuiltinFor(contextToken, String(id || '')) : '{"ok":false}', defineFrozenRecord({ ok: false })),
      remove: (id) => {
        const target = String_trim(String(id || ''));
        const res = safeJsonParse(
          native && native.pluginDeleteFor
            ? native.pluginDeleteFor(contextToken, target)
            : '{"ok":false}',
          defineFrozenRecord({ ok: false })
        );
        if (isResultOk(res) && target) {
          unmountPlugin(target);
          emitInternal('plugins.changed', defineFrozenRecord({ id: target, action: 'removed', removed: true, ok: true }));
        }
        return res;
      },
      installZipUrl: (url) => makeRpcFor(pluginId, (reqId) => native.pluginInstallZipUrlForAsync(reqId, contextToken, String(url || ''))),
      hotReload: (id) => reloadScopedPlugin(contextToken, pluginId, id),
      hotReloadAsync: (id) => sealSafePromise(Promise_resolve(reloadScopedPlugin(contextToken, pluginId, id))),
      reloadAll: () => reloadAllScopedPlugins(contextToken),
      permissions: (targetId) => safeJsonParse(
        native && typeof native.privilegeStatusFor === 'function'
          ? native.privilegeStatusFor(contextToken, String(targetId || pluginId))
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      ),
      matrix: priv.matrix,
      setPermission: priv.setPermission
    });
  }
  function createScopedInvokeAiTool(contextToken) {
    return (name, args) => sealSafePromise(new Promise_Ctor((resolve, reject) => {
      const toolName = String(name || '');
      const t = Map_get(aiTools, toolName);
      if (!t) {
        resolve(defineFrozenRecord({ ok: false, error: '未知插件工具: ' + toolName }));
        return;
      }
      const auth = safeJsonParse(
        native && typeof native.authorizeAiToolInvocation === 'function'
          ? native.authorizeAiToolInvocation(contextToken, String(t.pluginId || ''))
          : '{"ok":false,"denied":true}',
        defineFrozenRecord({ ok: false, denied: true })
      );
      if (!isResultOk(auth)) {
        resolve(toNullProtoClone(auth) || defineFrozenRecord({ ok: false, denied: true, error: '插件无权调用该 AI 工具' }));
        return;
      }
      try {
        const safeArgs = (args && typeof args === 'object') ? toNullProtoClone(args) : createNullRecord();
        const rawOut = t.handler(safeArgs);
        if (rawOut && typeof rawOut === 'object' && Object_getPrototypeOf(rawOut) === Promise_prototype) {
          sealSafePromise(rawOut);
          Promise_then(rawOut, (val) => resolve(toNullProtoClone(val)), (err) => reject(err));
        } else {
          resolve(toNullProtoClone(rawOut));
        }
      } catch (err) {
        reject(err);
      }
    }));
  }
  function bindApi(extraProps, contextToken, pluginId) {
    const tok = String(contextToken || '');
    const pid = String(pluginId || '');
    const scopedPriv = createScopedPrivilege(tok, pid);
    const scopedByd = createScopedByd(tok);
    const scopedSystem = createScopedSystem(tok, pid);
    const scopedConfig = createScopedConfig(tok, pid);
    const scopedPlugins = createScopedPlugins(tok, pid, scopedPriv);
    const scopedTheme = createScopedTheme(tok);
    const scopedKv = createScopedKv(tok);
    const scopedMusic = createScopedMusic(tok);
    const scopedPip = createScopedPip(tok, pid);
    const scopedSpeech = createScopedSpeech(tok);
    const scopedStudio = createScopedStudio(tok);
    const scopedSettingsUi = createScopedSettingsUi(tok);
    const scopedToast = (msg) => {
      if (!tok || !pid || !Set_has(activePluginIds, pid)) return false;
      const text = String_trim(String(msg == null ? '' : msg));
      if (text === MISLEADING_DEFAULT_HOME_TOAST && (Date.now() - lastDefaultHomeOpenAt) <= 450) {
        const sysSnap = safeJsonParse(
          native && typeof native.getSystemStatusFor === 'function'
            ? native.getSystemStatusFor(tok)
            : '{}',
          createNullRecord()
        );
        if (sysSnap && Object_hasOwn(sysSnap, 'bydDirectInstall') && sysSnap.bydDirectInstall === true) {
          return true;
        }
      }
      showToast(msg);
      return true;
    };
    const scopedSyncMapHole = () => syncMapHoleFor(tok);
    const scopedApplyTheme = () => {
      if (!tok || (native && typeof native.hasCapabilityFor === 'function' && !native.hasCapabilityFor(tok, 'sys.control'))) {
        return false;
      }
      applyThemeFromConfig();
      return true;
    };
    const scopedListApps = (kw) => listAppsForToken(tok, kw);
    const scopedGetLocation = () => safeJsonParse(
      native && typeof native.getLocationFor === 'function'
        ? native.getLocationFor(tok)
        : '{"ok":false,"denied":true}',
      defineFrozenRecord({ ok: false, denied: true })
    );
    const scopedLaunchApp = (nameOrPkg) => native && typeof native.launchAppFor === 'function' ? !!native.launchAppFor(tok, String(nameOrPkg || '')) : false;
    const scopedInvokeAiTool = createScopedInvokeAiTool(tok);
    const scopedLlmChat = (bodyObj) => makeRpcFor(pid, (reqId) => native.llmChatForAsync(reqId, tok, safeJsonStringify(bodyObj || createNullRecord())));
    const scopedWebSearch = (q) => makeRpcFor(pid, (reqId) => native.webSearchForAsync(reqId, tok, String(q || '')));
    const scopedHttpFetch = (url, method, headers, body) => makeRpcFor(pid, (reqId) => {
      const m = method || 'GET';
      const h = safeJsonStringify(headers || createNullRecord());
      const b = (body && typeof body === 'object') ? safeJsonStringify(body) : String(body == null ? '' : body);
      native.httpFetchForAsync(reqId, tok, String(url || ''), m, h, b);
    });
    const scopedShell = (cmd, useShizuku, timeoutMs) => makeRpcFor(pid, (reqId) => {
      native.shellExecForAsync(reqId, tok, String(cmd || ''), !!useShizuku, Number(timeoutMs || 15000));
    });
    const scopedOn = (type, fn) => onFor(pid, type, fn);
    const scopedSetTimeout = (fn, ms) => setTimeoutFor(pid, fn, ms);
    const scopedSetModalOpen = (open) => setModalOpenFor(pid, open);
    const scopedPluginEmit = (type, data) => scopedEmit(tok, type, data);
    const api = createNullRecord(publicApi);
    const overrides = [
      extraProps,
      {
        on:scopedOn, setTimeout:scopedSetTimeout, setModalOpen:scopedSetModalOpen,
        emit:scopedPluginEmit, toast:scopedToast, applyTheme:scopedApplyTheme, syncMapHole:scopedSyncMapHole,
        getCard1Rect:CarOS.getCard1Rect, getTopBarRect:CarOS.getTopBarRect, theme:scopedTheme,
        system:scopedSystem, config:scopedConfig, kv:scopedKv, byd:scopedByd, privilege:scopedPriv,
        music:scopedMusic, pip:scopedPip, speech:scopedSpeech, llmChat:scopedLlmChat,
        webSearch:scopedWebSearch, httpFetch:scopedHttpFetch, shellExec:scopedShell,
        listApps:scopedListApps, launchApp:scopedLaunchApp, getLocation:scopedGetLocation,
        plugins:scopedPlugins, studio:scopedStudio, settingsUI:scopedSettingsUi,
        getAiTools:CarOS.getAiTools, invokeAiTool:scopedInvokeAiTool
      }
    ];
    for (let s = 0; s < overrides.length; s++) {
      const src = overrides[s];
      if (!src || typeof src !== 'object') continue;
      const keys = Object_keys(src);
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        defineOwnDataProp(api, k, src[k], true, true, true);
      }
    }
    defineOwnDataProp(api, 'api', api, false, false, false);
    return Object_freeze(api);
  }
  const SLOT_DOM_IDS = defineFrozenRecord({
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
  });
  function getSlotContainer(slot) {
    const domId = SLOT_DOM_IDS[String(slot || '')];
    return domId ? document.getElementById(domId) : null;
  }

  function runPluginCleanups(id) {
    const stops = Map_get(cleanups, id);
    Map_delete(cleanups, id);
    if (Array_isArray(stops)) {
      for (let i = 0; i < stops.length; i++) {
        const stop = stops[i];
        if (typeof stop === 'function') {
          try { stop(); } catch (_) {}
        }
      }
    }
  }

  function unmountPlugin(id) {
    Set_delete(activePluginIds, id);
    Map_delete(pluginTokenMap, id);
    Map_delete(pluginBydReadCache, id);
    Map_delete(pluginMusicReadCache, id);
    Map_delete(pluginAiProviderCache, id);
    if (native && typeof native.revokePluginContext === 'function') {
      try { native.revokePluginContext(runtimeSecret, id); } catch (_) {}
    }
    runPluginCleanups(id);
    const pluginTimers = Map_get(timers, id);
    if (pluginTimers) {
      Set_forEach(pluginTimers, (timer) => clearTimeout_fn(timer));
    }
    Map_delete(timers, id);
    const cancelledReqIds = [];
    Map_forEach(rpcOwners, (owner, reqId) => {
      if (owner === id) Array_push(cancelledReqIds, reqId);
    });
    for (let i = 0; i < cancelledReqIds.length; i++) {
      const reqId = cancelledReqIds[i];
      const fn = Map_get(pendingRpc, reqId);
      Map_delete(pendingRpc, reqId);
      Map_delete(rpcOwners, reqId);
      if (fn) fn(defineFrozenRecord({ok:false,error:'插件已卸载',cancelled:true}));
    }
    if (Map_has(modalOwners, id)) {
      Map_delete(modalOwners, id);
      syncMapPassThroughFromModals();
    }
    const prev = Map_get(mountedPlugins, id);
    if (!prev) return;
    try {
      if (prev.instance && typeof prev.instance.unmount === 'function') prev.instance.unmount();
    } catch (e) { console.error('[UnmountErr]', id, e); }
    runPluginCleanups(id);
    const lateTimers = Map_get(timers, id);
    if (lateTimers) {
      Set_forEach(lateTimers, (timer) => clearTimeout_fn(timer));
    }
    Map_delete(timers, id);
    if (Map_has(modalOwners, id)) {
      Map_delete(modalOwners, id);
      syncMapPassThroughFromModals();
    }
    if (prev.rootEl && prev.rootEl.parentNode) prev.rootEl.parentNode.removeChild(prev.rootEl);
    if (prev.styleEl && prev.styleEl.parentNode) prev.styleEl.parentNode.removeChild(prev.styleEl);
    const prevTools = prev.tools;
    if (Array_isArray(prevTools)) {
      for (let i = 0; i < prevTools.length; i++) {
        Map_delete(aiTools, prevTools[i]);
      }
    }
    Map_delete(mountedPlugins, id);
  }

  function inOwner(id,fn){
    return function(){
      const previous=currentId;
      currentId=id;
      try{return Function_apply(fn, null, arguments);}
      catch(e){if(id)console.error('[PluginError]',id,e);throw e;}
      finally{currentId=previous;}
    };
  }
  // 在 core-settings-studio 已渲染 DOM 上执行零侵入受控增强（不修改冻结内置插件源码）。
  function mountHealthWizardInBasicCard(root, contextToken) {
    if (!root || !contextToken || !native) return;
    if (root.querySelector('#dicore-health-wizard')) return;
    const authBtn = root.querySelector('#b-auth');
    if (!authBtn) return;
    const card = authBtn.closest('.set-card');
    if (!card) return;
    const sys = safeJsonParse(
      typeof native.getSystemStatusFor === 'function' ? native.getSystemStatusFor(contextToken) : '{}',
      createNullRecord()
    );
    const caps = safeJsonParse(
      typeof native.bydCapabilitiesFor === 'function' ? native.bydCapabilitiesFor(contextToken) : '{}',
      createNullRecord()
    );
    const accOk = !!sys.accessibilityEnabled;
    const overlayOk = !!sys.overlayEnabled;
    const nlOk = !!(sys.notificationListenerEnabled || sys.notificationEnabled);
    const bydSdk = !!caps.bydSdk || !!sys.bydSdkAvailable;
    const bydOk = bydSdk ? !caps.controlRestricted : true;
    const adbOk = !!sys.uid2000Ready;
    const items = [
      {
        key: 'accessibility',
        label: '无障碍主页键/方控',
        ok: accOk,
        sub: accOk ? (sys.isDefaultLauncher ? '默认桌面已激活' : '已开 · 点激活默认桌面') : '未开启 · 点此开启',
        act: () => {
          if (typeof native.openSystemPageFor === 'function') {
            native.openSystemPageFor(contextToken, accOk && !sys.isDefaultLauncher ? 'default_home' : 'accessibility');
          }
        }
      },
      {
        key: 'overlay',
        label: '悬浮窗 (0延迟/胶囊)',
        ok: overlayOk,
        sub: overlayOk ? (sys.homeZeroDelayReady ? '0延迟回桌面就绪' : '已授权') : '未开启 · 防5秒冻结',
        act: () => {
          if (typeof native.openSystemPageFor === 'function') native.openSystemPageFor(contextToken, 'overlay');
        }
      },
      {
        key: 'notification_listener',
        label: '媒体通知 (汽水歌词)',
        ok: nlOk,
        sub: nlOk ? '封面与滚动歌词就绪' : '未开启 · 封面歌词必需',
        act: () => {
          if (typeof native.openSystemPageFor === 'function') native.openSystemPageFor(contextToken, 'notification_listener');
        }
      },
      {
        key: 'byd_bus',
        label: 'BYD 车控总线读写',
        ok: bydOk,
        sub: !bydSdk ? '模拟车机全量就绪' : (bydOk ? '真车车控读写就绪' : (caps.genericReadReady ? '只读 · 车控受限' : '等待车机服务授权')),
        act: () => {
          if (typeof native.openSystemPageFor === 'function') native.openSystemPageFor(contextToken, 'vehicle_read_access');
        }
      },
      {
        key: 'wireless_adb',
        label: sys.shizukuConnected || sys.shizukuRunning || sys.shizukuInstalled ? 'Shizuku / ADB 特权' : '无线 ADB 特权通道',
        ok: adbOk,
        sub: sys.shizukuConnected
          ? 'Shizuku UID 2000 就绪'
          : (adbOk
              ? ('UID 2000 就绪' + (sys.adbTcpPort ? ' · ' + String(sys.adbTcpPort) : ''))
              : (sys.shizukuRunning
                  ? 'Shizuku 待点此授权'
                  : (sys.localAdbReady
                      ? '端口已开 · 点此配对'
                      : (sys.shizukuInstalled ? 'Shizuku 未启动 · 点打开' : '未开启 · 可选特权')))),
        act: () => {
          if (sys.shizukuRunning && !sys.shizukuConnected && typeof native.openSystemPageFor === 'function') {
            native.openSystemPageFor(contextToken, 'vehicle_read_access');
          } else if (sys.localAdbReady && !adbOk) {
            authBtn.click();
          } else if (typeof native.openSystemPageFor === 'function') {
            native.openSystemPageFor(contextToken, sys.shizukuInstalled ? 'vehicle_read_access' : 'adb_settings');
          }
        }
      }
    ];
    let readyCount = 0;
    for (let i = 0; i < items.length; i++) {
      if (items[i].ok) readyCount++;
    }
    const wrap = document.createElement('div');
    wrap.id = 'dicore-health-wizard';
    wrap.style.cssText = 'margin:8px 0 12px;padding:11px 12px;border-radius:14px;background:var(--s-soft);border:1px solid var(--s-edge)';
    const head = document.createElement('div');
    head.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:8px';
    const headTitle = document.createElement('span');
    headTitle.style.cssText = 'font-size:13px;font-weight:700;color:var(--s-ink)';
    headTitle.textContent = '上车一键权限体检 · 已就绪 ' + readyCount + '/5';
    head.appendChild(headTitle);
    if (!accOk || !overlayOk || !nlOk) {
      const fixBtn = document.createElement('button');
      fixBtn.id = 'b-health-fix-next';
      fixBtn.type = 'button';
      fixBtn.className = 'act-btn primary';
      fixBtn.style.cssText = 'height:29px;min-height:29px;padding:0 11px;font-size:12px';
      fixBtn.textContent = sys.localAdbReady ? '一键自动打通' : '修复下一项缺失权限';
      fixBtn.onclick = () => {
        if (sys.localAdbReady) {
          authBtn.click();
          return;
        }
        if (!accOk) items[0].act();
        else if (!overlayOk) items[1].act();
        else if (!nlOk) items[2].act();
      };
      head.appendChild(fixBtn);
    } else {
      const okBadge = document.createElement('small');
      okBadge.style.cssText = 'font-size:12px;font-weight:600;color:var(--s-positive)';
      okBadge.textContent = '核心桌面/画中画/歌词权限全部就绪';
      head.appendChild(okBadge);
    }
    wrap.appendChild(head);

    const grid = document.createElement('div');
    grid.style.cssText = 'display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:7px';
    for (let i = 0; i < items.length; i++) {
      const it = items[i];
      const cell = document.createElement('button');
      cell.type = 'button';
      cell.setAttribute('data-health-item', it.key);
      cell.setAttribute('data-health-ok', it.ok ? '1' : '0');
      cell.style.cssText = 'display:flex;flex-direction:column;align-items:flex-start;justify-content:center;gap:3px;padding:8px 9px;border-radius:11px;background:var(--s-card);border:1px solid ' + (it.ok ? 'var(--s-edge)' : 'var(--s-caution)') + ';text-align:left';
      const topRow = document.createElement('div');
      topRow.style.cssText = 'display:flex;align-items:center;gap:5px;width:100%;font-size:12px;font-weight:700;color:var(--s-text)';
      const dot = document.createElement('span');
      dot.style.cssText = 'width:7px;height:7px;border-radius:50%;flex-shrink:0;background:' + (it.ok ? 'var(--s-positive)' : 'var(--s-caution)');
      const lbl = document.createElement('span');
      lbl.style.cssText = 'overflow:hidden;text-overflow:ellipsis;white-space:nowrap';
      lbl.textContent = it.label;
      topRow.appendChild(dot);
      topRow.appendChild(lbl);
      const sub = document.createElement('small');
      sub.style.cssText = 'font-size:11px;color:' + (it.ok ? 'var(--s-positive)' : 'var(--s-caution)') + ';overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:100%';
      sub.textContent = it.sub;
      cell.appendChild(topRow);
      cell.appendChild(sub);
      cell.onclick = it.act;
      grid.appendChild(cell);
    }
    wrap.appendChild(grid);
    const toolsGrid = card.querySelector('.tools-grid');
    if (toolsGrid && toolsGrid.parentNode === card) {
      card.insertBefore(wrap, toolsGrid);
    } else {
      card.appendChild(wrap);
    }
  }

  function createKvCheckboxRow(id, labelText, subTipText, contextToken, kvKey, defBool) {
    const row = document.createElement('div');
    row.className = 'set-row';
    row.style.borderTop = '1px solid var(--s-edge)';
    const left = document.createElement('div');
    const titleSpan = document.createElement('div');
    titleSpan.textContent = labelText;
    left.appendChild(titleSpan);
    if (subTipText) {
      const tip = document.createElement('div');
      tip.className = 'sub-tip';
      tip.textContent = subTipText;
      left.appendChild(tip);
    }
    const chk = document.createElement('input');
    chk.id = id;
    chk.type = 'checkbox';
    chk.className = 'chk';
    const rawVal = native && typeof native.getKvFor === 'function'
      ? native.getKvFor(contextToken, kvKey, defBool ? 'true' : 'false')
      : (defBool ? 'true' : 'false');
    chk.checked = rawVal === 'true' || rawVal === '1';
    chk.onchange = () => {
      const nextStr = chk.checked ? 'true' : 'false';
      const r = setScopedKv(contextToken, kvKey, nextStr);
      if (isResultOk(r)) {
        showToast((chk.checked ? '已开启：' : '已关闭：') + labelText);
      }
    };
    row.appendChild(left);
    row.appendChild(chk);
    return row;
  }

  function mountMusicAutoResumeSetting(root, contextToken) {
    if (!root || !contextToken || !native) return;
    if (root.querySelector('#f-music-autoresume')) return;
    // 在「常用应用」页或「基础设置 → 桌面与导航」卡片追加上车自动续播默认音乐开关
    const musicCatSel = root.querySelector('select[data-category="music"]');
    if (musicCatSel) {
      const musicRow = musicCatSel.closest('.set-row');
      if (musicRow && musicRow.parentNode) {
        const row = createKvCheckboxRow(
          'f-music-autoresume',
          '上车自动续播默认音乐（汽水音乐）',
          '冷启动进入桌面 3.5 秒后温和唤醒默认音乐继续播放',
          contextToken,
          'music.auto_resume_boot',
          false
        );
        musicRow.insertAdjacentElement('afterend', row);
        return;
      }
    }
    const autoPip = root.querySelector('#f-autopip');
    const anchor = autoPip && (autoPip.closest('.paired') || autoPip.closest('.set-row'));
    if (anchor) {
      const row = createKvCheckboxRow(
        'f-music-autoresume',
        '上车自动续播默认音乐（汽水音乐）',
        '冷启动进桌面延迟 3.5 秒温和触发汽水音乐续播',
        contextToken,
        'music.auto_resume_boot',
        false
      );
      anchor.insertAdjacentElement('afterend', row);
    }
  }

  function mountCapsuleAndRotationSettings(root, contextToken) {
    if (!root || !contextToken || !native) return;
    // A. 在「基础设置 → 桌面与导航」卡片挂载跨应用全局悬浮返回胶囊开关
    if (!root.querySelector('#f-global-capsule')) {
      const autoPip = root.querySelector('#f-autopip');
      const anchor = autoPip && (autoPip.closest('.paired') || autoPip.closest('.set-row'));
      if (anchor) {
        const capRow = createKvCheckboxRow(
          'f-global-capsule',
          '跨应用全局悬浮返回胶囊',
          '切入高德/汽水/360后台时贴边展示车速与歌词胶囊，单击0延迟回桌面，双击播暂停',
          contextToken,
          'overlay.global_capsule',
          true
        );
        anchor.insertAdjacentElement('afterend', capRow);
      }
    }
    // B. 在「基础设置 → 外观与交互」卡片挂载 15.6 寸旋转屏竖屏应用智能联动开关与一键旋转按钮
    if (!root.querySelector('#f-autorotate-portrait')) {
      const forceLandInput = root.querySelector('#f-land');
      const landAnchor = forceLandInput && (forceLandInput.closest('.paired') || forceLandInput.closest('.set-row'));
      if (landAnchor) {
        const rotRow = createKvCheckboxRow(
          'f-autorotate-portrait',
          '15.6 寸旋转屏竖屏应用智能联动',
          '进入竖屏第三方应用自动切竖屏，回到迪核桌面自动回正横屏（方控旋转键默认一键翻转）',
          contextToken,
          'ui.auto_rotate_portrait_apps',
          false
        );
        const btnRow = document.createElement('div');
        btnRow.className = 'set-row';
        btnRow.style.borderTop = '1px solid var(--s-edge)';
        const btnTitle = document.createElement('span');
        btnTitle.textContent = '15.6 寸电动旋转屏手动控制';
        const rotBtn = document.createElement('button');
        rotBtn.id = 'b-rotate-screen-now';
        rotBtn.type = 'button';
        rotBtn.className = 'act-btn';
        rotBtn.textContent = '立即横竖屏旋转';
        rotBtn.onclick = () => {
          if (typeof native.performSystemNavFor === 'function') {
            native.performSystemNavFor(contextToken, 'rotate_screen');
            showToast('已发送屏幕横竖旋转指令');
          }
        };
        btnRow.appendChild(btnTitle);
        btnRow.appendChild(rotBtn);
        landAnchor.insertAdjacentElement('afterend', btnRow);
        landAnchor.insertAdjacentElement('afterend', rotRow);
      }
    }
  }

  function openLanCompanionModal(root, contextToken) {
    if (!root || !contextToken || !native || typeof native.lanCompanionControlFor !== 'function') return;
    const existing = document.getElementById('dicore-lan-modal');
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
    // 优先查询 status 复用已运行的快传会话，避免重开弹窗掐断手机正在进行的大体积 APK 流式上传
    let reusedSession = false;
    let res = safeJsonParse(native.lanCompanionControlFor(contextToken, 'status'), defineFrozenRecord({ ok: false }));
    if (isResultOk(res) && res.running === true && res.url && res.qrSvg) {
      reusedSession = true;
    } else {
      res = safeJsonParse(native.lanCompanionControlFor(contextToken, 'start'), defineFrozenRecord({ ok: false }));
    }
    if (!isResultOk(res) || !res.url) {
      showToast((res && res.error) || '无法启动局域网快传服务');
      return;
    }
    const formatRemainTip = (sessionObj, isReused) => {
      const rawSec = typeof sessionObj.remainSec === 'number'
        ? Math.max(0, Math.floor(sessionObj.remainSec))
        : (typeof sessionObj.idleTimeoutSec === 'number' ? Math.max(0, Math.floor(sessionObj.idleTimeoutSec)) : 600);
      const mins = Math.floor(rawSec / 60);
      const secs = rawSec % 60;
      const remainLabel = mins > 0 ? (mins + '分' + (secs > 0 ? secs + '秒' : '')) : (secs + '秒');
      return isReused
        ? ('已复用当前活跃快传会话（剩余有效约 ' + remainLabel + '），手机上传途中切勿点击刷新或停止')
        : ('会话已就绪（空闲 ' + remainLabel + ' 自动关闭），请保持手机与车机处于同一热点/Wi-Fi');
    };
    const mask = document.createElement('div');
    mask.id = 'dicore-lan-modal';
    mask.style.cssText = 'position:fixed;inset:0;top:0;left:0;right:0;bottom:0;z-index:120;display:flex;align-items:center;justify-content:center;padding:18px;background:rgba(6,10,18,.62);pointer-events:auto';
    const box = document.createElement('div');
    box.style.cssText = 'width:min(500px,94vw);background:#131c2e;color:#f1f5f9;border:1px solid rgba(255,255,255,.16);border-radius:20px;padding:18px 20px;box-shadow:0 18px 46px rgba(0,0,0,.48);text-align:center';
    const titleEl = document.createElement('div');
    titleEl.style.cssText = 'font-size:17px;font-weight:750;margin-bottom:6px';
    titleEl.textContent = '手机扫码局域网快传与配置备份';
    const subEl = document.createElement('div');
    subEl.style.cssText = 'font-size:12.5px;color:#94a3b8;line-height:1.5;margin-bottom:8px';
    subEl.textContent = '用手机相机或浏览器扫码即可推送 API 密钥、备份恢复数据或直传高德共存版 APK。';
    const remainEl = document.createElement('div');
    remainEl.id = 'dicore-lan-remain-tip';
    remainEl.style.cssText = 'font-size:12px;color:#38bdf8;margin-bottom:12px';
    const qrBox = document.createElement('div');
    qrBox.id = 'dicore-lan-qr-box';
    qrBox.style.cssText = 'width:200px;height:200px;margin:0 auto 12px;padding:10px;background:#ffffff;border-radius:14px;display:flex;align-items:center;justify-content:center';
    const urlEl = document.createElement('div');
    urlEl.id = 'dicore-lan-url';
    urlEl.style.cssText = 'font:11.5px ui-monospace,monospace;color:#34d399;background:#0b1120;padding:7px 10px;border-radius:9px;word-break:break-all;margin-bottom:14px;user-select:text';
    const applySessionView = (sessionObj, isReused) => {
      remainEl.textContent = formatRemainTip(sessionObj, isReused);
      const svgRaw = String(sessionObj.qrSvg || '');
      if (String_startsWith(svgRaw, '<svg')) {
        qrBox.innerHTML = svgRaw;
        const svgEl = qrBox.querySelector('svg');
        if (svgEl) {
          svgEl.style.width = '100%';
          svgEl.style.height = '100%';
        }
      }
      urlEl.textContent = String(sessionObj.url || '');
    };
    applySessionView(res, reusedSession);

    const btnRow = document.createElement('div');
    btnRow.style.cssText = 'display:flex;flex-wrap:wrap;gap:8px;justify-content:center';
    const refreshBtn = document.createElement('button');
    refreshBtn.id = 'b-lan-refresh-qr';
    refreshBtn.type = 'button';
    refreshBtn.style.cssText = 'height:38px;padding:0 14px;border-radius:11px;border:1px solid rgba(56,189,248,.45);background:#0f2942;color:#bae6fd;font:600 13px sans-serif;cursor:pointer';
    refreshBtn.textContent = '刷新二维码';
    refreshBtn.onclick = () => {
      const fresh = safeJsonParse(native.lanCompanionControlFor(contextToken, 'start'), defineFrozenRecord({ ok: false }));
      if (!isResultOk(fresh) || !fresh.url) {
        showToast((fresh && fresh.error) || '刷新快传二维码失败');
        return;
      }
      applySessionView(fresh, false);
      showToast('已轮换新端口与一次性快传二维码');
    };
    const hideBtn = document.createElement('button');
    hideBtn.id = 'b-lan-keep-hide';
    hideBtn.type = 'button';
    hideBtn.style.cssText = 'height:38px;padding:0 14px;border-radius:11px;border:1px solid rgba(255,255,255,.22);background:#1e293b;color:#f1f5f9;font:600 13px sans-serif;cursor:pointer';
    hideBtn.textContent = '后台保持';
    hideBtn.onclick = () => {
      if (mask.parentNode) mask.parentNode.removeChild(mask);
    };
    const stopBtn = document.createElement('button');
    stopBtn.id = 'b-lan-stop-close';
    stopBtn.type = 'button';
    stopBtn.style.cssText = 'height:38px;padding:0 16px;border-radius:11px;border:none;background:#ef4444;color:#fff;font:600 13px sans-serif;cursor:pointer';
    stopBtn.textContent = '停止快传并关闭端口';
    stopBtn.onclick = () => {
      try { native.lanCompanionControlFor(contextToken, 'stop'); } catch (_) {}
      if (mask.parentNode) mask.parentNode.removeChild(mask);
      showToast('已关闭局域网快传监听端口');
    };
    btnRow.appendChild(refreshBtn);
    btnRow.appendChild(hideBtn);
    btnRow.appendChild(stopBtn);
    box.appendChild(titleEl);
    box.appendChild(subEl);
    box.appendChild(remainEl);
    box.appendChild(qrBox);
    box.appendChild(urlEl);
    box.appendChild(btnRow);
    mask.appendChild(box);
    document.body.appendChild(mask);
  }

  function mountCabinLinkageAndLanSettings(root, contextToken) {
    if (!root || !contextToken || !native) return;
    // C. 在「条件联动 → 车辆联动」卡片挂载宋PLUS DM-i 专属 3 项智能舒适联动开关
    if (!root.querySelector('#l-dmi-seat-auto')) {
      const doorVolInput = root.querySelector('#l-doorvol');
      const doorVolRow = doorVolInput && doorVolInput.closest('.set-row');
      if (doorVolRow) {
        const seatRow = createKvCheckboxRow(
          'l-dmi-seat-auto',
          '冬夏上车自动主驾座椅温控（宋PLUS DM-i）',
          '冷启动室温 ≤10℃ 自动加热 2 挡、≥30℃ 自动通风 2 挡，满 15 分钟自动降 1 挡（手动调挡即退）',
          contextToken,
          'linkage.seasonal_seat_auto',
          false
        );
        const rDuckRow = createKvCheckboxRow(
          'l-dmi-rduck',
          '挂 R 挡倒车自动压低音乐音量',
          '进入 R 挡压低媒体音量至 ≤3 以便听清倒车雷达，离开 R 挡自动平滑恢复原音量',
          contextToken,
          'linkage.r_gear_duck_vol',
          true
        );
        const pWinRow = createKvCheckboxRow(
          'l-dmi-pwin',
          '挂 P 挡解安全带未关窗语音提醒',
          '驻车解开主驾安全带或熄火前检测到任一车窗未关严，立即弹窗 + 语音提醒',
          contextToken,
          'linkage.p_window_alert',
          true
        );
        doorVolRow.insertAdjacentElement('afterend', pWinRow);
        doorVolRow.insertAdjacentElement('afterend', rDuckRow);
        doorVolRow.insertAdjacentElement('afterend', seatRow);
      }
    }
    // F. 在「基础设置 → 车机权限与工具」卡片挂载手机扫码局域网快传与配置备份入口
    if (typeof native.lanCompanionControlFor === 'function' && !root.querySelector('#b-lan-companion')) {
      const authBtn = root.querySelector('#b-auth');
      const card = authBtn && authBtn.closest('.set-card');
      const toolLinks = card && card.querySelector('.tool-links');
      if (toolLinks) {
        const sep = document.createElement('b');
        const lanBtn = document.createElement('button');
        lanBtn.id = 'b-lan-companion';
        lanBtn.type = 'button';
        lanBtn.textContent = '手机扫码快传/备份';
        lanBtn.onclick = () => openLanCompanionModal(root, contextToken);
        toolLinks.appendChild(sep);
        toolLinks.appendChild(lanBtn);
      }
    }
  }

  function mountDetectedMapsInBasicCard(root, contextToken) {
    if (!root || !contextToken || !native) return;
    if (root.querySelector('#dicore-detected-maps-panel')) return;
    const amapChip = root.querySelector('[data-map="amap"]');
    const navRow = amapChip && amapChip.closest('.set-row');
    if (!navRow || !navRow.parentNode) return;

    if ((Date.now() - appsCacheAt) > 4000) {
      appsCache = null;
      appsCacheAt = 0;
    }
    const rawMaps = categoryAppsFor(contextToken, 'nav');
    const mapList = (Array_isArray(rawMaps) && !(Object_hasOwn(rawMaps, 'denied') && rawMaps.denied === true))
      ? Array_slice(rawMaps).sort((a, b) => {
          const fa = resolveMapFamily(a.pkg, a.mapType, a.name) === 'amap' ? 0 : 1;
          const fb = resolveMapFamily(b.pkg, b.mapType, b.name) === 'amap' ? 0 : 1;
          if (fa !== fb) return fa - fb;
          return computeMapPackageRank(a.pkg, a.name) - computeMapPackageRank(b.pkg, b.name);
        })
      : [];

    const wrap = document.createElement('div');
    wrap.id = 'dicore-detected-maps-panel';
    wrap.style.cssText = 'margin:6px 0 10px;padding:10px 12px;border-radius:13px;background:var(--s-soft);border:1px solid var(--s-edge)';

    const renderList = () => {
      while (wrap.firstChild) wrap.removeChild(wrap.firstChild);
      const curPkg = preferredAppFor(contextToken, 'nav');
      const head = document.createElement('div');
      head.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:8px';
      const headTitle = document.createElement('span');
      headTitle.style.cssText = 'font-size:12.5px;font-weight:700;color:var(--s-ink)';
      headTitle.textContent = '已检测到的导航地图（点选绑定并启动 · 共 ' + mapList.length + ' 款）';
      head.appendChild(headTitle);
      wrap.appendChild(head);

      if (mapList.length === 0) {
        const emptyTip = document.createElement('div');
        emptyTip.className = 'sub-tip';
        emptyTip.textContent = '暂未检测到已安装的高德或百度导航地图，可通过上方「手机扫码快传/备份」直传安装高德共存版。';
        wrap.appendChild(emptyTip);
        return;
      }

      const listCol = document.createElement('div');
      listCol.style.cssText = 'display:flex;flex-direction:column;gap:7px';
      for (let i = 0; i < mapList.length; i++) {
        const item = mapList[i];
        const isBound = item.pkg === curPkg;
        const cardRow = document.createElement('div');
        cardRow.setAttribute('data-detected-map-pkg', item.pkg);
        cardRow.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:10px;padding:8px 10px;border-radius:11px;background:' + (isBound ? 'var(--s-tint)' : 'var(--s-card)') + ';border:1px solid ' + (isBound ? 'var(--s-accent)' : 'var(--s-edge)');

        const leftInfo = document.createElement('div');
        leftInfo.style.cssText = 'display:flex;align-items:center;gap:9px;min-width:0;flex:1;cursor:pointer';
        if (item.icon && String_startsWith(item.icon, 'data:image/')) {
          const ic = document.createElement('img');
          ic.src = item.icon;
          ic.alt = '';
          ic.style.cssText = 'width:32px;height:32px;border-radius:8px;flex-shrink:0';
          leftInfo.appendChild(ic);
        }
        const meta = document.createElement('div');
        meta.style.cssText = 'min-width:0;flex:1';
        const topLine = document.createElement('div');
        topLine.style.cssText = 'display:flex;align-items:center;gap:6px;flex-wrap:wrap;font-size:13px;font-weight:700;color:var(--s-text)';
        const nm = document.createElement('span');
        nm.textContent = item.name;
        topLine.appendChild(nm);
        if (item.versionName) {
          const vBadge = document.createElement('small');
          vBadge.style.cssText = 'padding:1px 6px;border-radius:999px;font-size:11px;font-weight:600;background:var(--s-field);color:var(--s-ink)';
          vBadge.textContent = String_startsWith(item.versionName, 'v') ? item.versionName : ('v' + item.versionName);
          topLine.appendChild(vBadge);
        }
        if (isBound) {
          const boundTag = document.createElement('small');
          boundTag.style.cssText = 'padding:1px 7px;border-radius:999px;font-size:11px;font-weight:700;background:var(--s-fill);color:var(--s-on)';
          boundTag.textContent = '当前已绑定';
          topLine.appendChild(boundTag);
        }
        const subLine = document.createElement('div');
        subLine.style.cssText = 'font:11.5px ui-monospace,monospace;color:var(--s-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap';
        subLine.textContent = item.pkg;
        meta.appendChild(topLine);
        meta.appendChild(subLine);
        leftInfo.appendChild(meta);

        const refreshBasicChips = (fam) => {
          const allChips = root.querySelectorAll('[data-map]');
          for (let c = 0; c < allChips.length; c++) {
            const node = allChips[c];
            node.classList.toggle('active', node.getAttribute('data-map') === fam);
          }
          renderList();
        };

        leftInfo.onclick = () => bindAndLaunchMapPackage(contextToken, item, false, refreshBasicChips);

        const btns = document.createElement('div');
        btns.style.cssText = 'display:flex;align-items:center;gap:6px;flex-shrink:0';
        const pipLaunchBtn = document.createElement('button');
        pipLaunchBtn.type = 'button';
        pipLaunchBtn.className = 'act-btn primary';
        pipLaunchBtn.setAttribute('data-bind-pip-pkg', item.pkg);
        pipLaunchBtn.style.cssText = 'height:31px;min-height:31px;padding:0 11px;font-size:12px';
        pipLaunchBtn.textContent = '画中画启动';
        pipLaunchBtn.onclick = () => bindAndLaunchMapPackage(contextToken, item, false, refreshBasicChips);

        const fullOpenBtn = document.createElement('button');
        fullOpenBtn.type = 'button';
        fullOpenBtn.className = 'act-btn';
        fullOpenBtn.setAttribute('data-bind-full-pkg', item.pkg);
        fullOpenBtn.style.cssText = 'height:31px;min-height:31px;padding:0 10px;font-size:12px';
        fullOpenBtn.textContent = '全屏打开';
        fullOpenBtn.onclick = () => bindAndLaunchMapPackage(contextToken, item, true, refreshBasicChips);

        btns.appendChild(pipLaunchBtn);
        btns.appendChild(fullOpenBtn);
        cardRow.appendChild(leftInfo);
        cardRow.appendChild(btns);
        listCol.appendChild(cardRow);
      }
      wrap.appendChild(listCol);
    };

    renderList();
    navRow.insertAdjacentElement('afterend', wrap);
  }

  function mountLauncherModeStatusCapsule(root, contextToken) {
    if (!root || !contextToken || !native || typeof native.getSystemStatusFor !== 'function') return;
    if (root.querySelector('#dicore-launcher-mode-capsule')) return;
    const setHomeBtn = root.querySelector('#b-set-home');
    const card = setHomeBtn && setHomeBtn.closest('.set-card');
    if (!card) return;
    const entryHead = card.querySelector('.entry-head');
    if (!entryHead) return;

    const sys = safeJsonParse(native.getSystemStatusFor(contextToken), createNullRecord());
    if (!sys || !isResultOk(sys)) return;

    const isDirect = sys.bydDirectInstall === true;
    const isRoleHome = !isDirect && (sys.isSystemRoleHome === true || (sys.pkg && sys.currentHomePkg === sys.pkg));
    const uid2000Ready = !!(sys.uid2000Ready || sys.shizukuConnected);

    const capsule = document.createElement('div');
    capsule.id = 'dicore-launcher-mode-capsule';
    capsule.setAttribute('data-launcher-mode', isDirect ? 'byd-direct' : (isRoleHome ? 'role-home-locked' : 'standard-unlocked'));
    capsule.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;margin:2px 0 10px;padding:8px 12px;border-radius:11px;font-size:12.5px;line-height:1.5;background:' +
      (isRoleHome ? 'rgba(16,185,129,.14)' : 'var(--s-soft)') +
      ';border:1px solid ' +
      (isRoleHome ? 'var(--s-positive)' : 'var(--s-edge)');

    const textSpan = document.createElement('span');
    textSpan.style.cssText = 'font-weight:' + (isRoleHome ? '700' : '600') + ';color:' + (isRoleHome ? 'var(--s-positive)' : 'var(--s-text)');
    if (isDirect) {
      textSpan.textContent = '当前：免拦截直装版（无障碍接管）· 连好 Shizuku 后扫码快传 standard-launcher 包即可直升真系统级桌面';
    } else if (isRoleHome) {
      textSpan.textContent = '当前：真系统级默认桌面 (ROLE_HOME) 已锁定';
    } else {
      textSpan.textContent = '当前：标准系统桌面版 · 连好 Shizuku 后点击下方「设为默认桌面」即可一键锁定系统级 HOME';
    }
    capsule.appendChild(textSpan);

    if (isDirect && typeof native.lanCompanionControlFor === 'function') {
      const upgBtn = document.createElement('button');
      upgBtn.id = 'b-lan-upgrade-std-launcher';
      upgBtn.type = 'button';
      upgBtn.className = uid2000Ready ? 'act-btn primary' : 'act-btn';
      upgBtn.style.cssText = 'height:28px;min-height:28px;padding:0 10px;font-size:11.5px;flex-shrink:0';
      upgBtn.textContent = uid2000Ready ? '⚡ 扫码直升系统桌面' : '扫码快传升级';
      upgBtn.onclick = () => openLanCompanionModal(root, contextToken);
      capsule.appendChild(upgBtn);
    }

    entryHead.insertAdjacentElement('afterend', capsule);
  }

  // 在设置页左侧导航栏挂载第 8 项「关于」与三卡片纯手动主动在线升级（OTA）闭环（零改动冻结内置插件源码）。
  function mountAboutAndOtaTab(root, contextToken) {
    if (!root || !contextToken || !native) return noopDispose;
    const ownerPluginId = 'core-settings-studio';
    const SVG_NS = 'http://www.w3.org/2000/svg';
    const ICON_INFO_PATH = 'M12 21a9 9 0 1 1 0-18 9 9 0 0 1 0 18ZM12 11.2v5M12 8h.01';
    const ICON_NEXT_PATH = 'M9 5l7 7-7 7';

    let aboutTabActive = false;
    let preferStdDraft = false;
    let preferStdTouched = false;
    let advancedExpanded = false;
    let customUrlDraft = null;
    let liveTelemetrySnap = null;

    function createPrefIconSvg(pathData, extraClass) {
      const svg = document.createElementNS(SVG_NS, 'svg');
      svg.setAttribute('viewBox', '0 0 24 24');
      svg.setAttribute('aria-hidden', 'true');
      svg.setAttribute('class', extraClass ? ('pref-icon ' + extraClass) : 'pref-icon');
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', pathData);
      svg.appendChild(path);
      return svg;
    }

    function createCardTitleNode(labelText) {
      const wrap = document.createElement('div');
      wrap.className = 'set-title';
      const iconBox = document.createElement('i');
      iconBox.appendChild(createPrefIconSvg(ICON_INFO_PATH, ''));
      const txt = document.createElement('span');
      txt.textContent = labelText;
      wrap.appendChild(iconBox);
      wrap.appendChild(txt);
      return wrap;
    }

    function formatMegabytes(bytesVal) {
      const n = Number(bytesVal || 0);
      if (!Number_isFinite(n) || n <= 0) return '0.00 MB';
      return (n / (1024 * 1024)).toFixed(2) + ' MB';
    }

    function formatTimestampText(msVal) {
      const ms = Number(msVal || 0);
      if (!Number_isFinite(ms) || ms <= 0) return '本次启动尚未检查';
      const d = new Date(ms);
      const pad = (v) => (v < 10 ? '0' + v : String(v));
      return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) +
        ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
    }

    function readSystemSnap() {
      return safeJsonParse(
        typeof native.getSystemStatusFor === 'function' ? native.getSystemStatusFor(contextToken) : '{}',
        createNullRecord()
      ) || createNullRecord();
    }

    function readOtaStatusSnap() {
      return safeJsonParse(
        typeof native.otaGetStatusFor === 'function' ? native.otaGetStatusFor(contextToken) : '{}',
        createNullRecord()
      ) || createNullRecord();
    }

    function readTelemetrySnap() {
      if (liveTelemetrySnap && typeof liveTelemetrySnap === 'object') return liveTelemetrySnap;
      return safeJsonParse(
        typeof native.bydTelemetryFor === 'function' ? native.bydTelemetryFor(contextToken) : '{}',
        createNullRecord()
      ) || createNullRecord();
    }

    // 结合实时 car.telemetry 与宿主 parkGate 判定当前是否允许执行覆盖安装（D/R/N 挡或车速 > 0.1 km/h 立即锁死）。
    function evaluateEffectiveParkGate(otaSnap) {
      const hostGate = (otaSnap && typeof otaSnap.parkGate === 'object' && otaSnap.parkGate)
        ? otaSnap.parkGate
        : createNullRecord();
      const tel = readTelemetrySnap();
      const rawGear = (tel && Object_hasOwn(tel, 'gear') && tel.gear != null && String_trim(String(tel.gear)) !== '')
        ? String_trim(String(tel.gear))
        : String_trim(String(hostGate.gear || 'P'));
      const upperGear = String_toLowerCase(rawGear) === 'park' ? 'P' : rawGear.toUpperCase();
      const rawSpeed = (tel && Object_hasOwn(tel, 'speed') && Number_isFinite(Number(tel.speed)))
        ? Number(tel.speed)
        : (Number_isFinite(Number(hostGate.speedKmh)) ? Number(hostGate.speedKmh) : 0);
      const speedKmh = rawSpeed > 0 ? rawSpeed : 0;
      const blockedByGear = upperGear === 'D' || upperGear === 'R' || upperGear === 'N' ||
        upperGear === 'DRIVE' || upperGear === 'REVERSE' || upperGear === 'NEUTRAL' || upperGear === 'S';
      const blockedBySpeed = speedKmh > 0.1;
      const hostBlocked = Object_hasOwn(hostGate, 'allowed') && hostGate.allowed === false && !liveTelemetrySnap;
      const allowed = !blockedByGear && !blockedBySpeed && !hostBlocked;
      return {
        allowed,
        gear: upperGear || 'P',
        speedKmh
      };
    }

    function resolveEffectivePhase(otaSnap) {
      const rawPhase = String((otaSnap && otaSnap.phase) || 'idle');
      if (rawPhase === 'waiting_park_gear' || rawPhase === 'ready_to_install') {
        return evaluateEffectiveParkGate(otaSnap).allowed ? 'ready_to_install' : 'waiting_park_gear';
      }
      return rawPhase;
    }

    // 纯手动触发检查更新（仅点击「检查更新 / 重新检查 / 重试」按钮时调用，绝不自动请求）。
    function triggerManualCheckUpdate() {
      if (typeof native.otaCheckUpdateForAsync !== 'function') {
        showToast('当前宿主未启用在线升级桥接接口');
        return;
      }
      Promise_catch(
        makeRpcFor(ownerPluginId, (reqId) => native.otaCheckUpdateForAsync(reqId, contextToken)),
        () => {}
      );
      refreshAboutView(false);
    }

    // 手动触发断点续传下载与三重安全校验。
    function triggerManualDownload(otaSnap) {
      if (typeof native.otaStartDownloadForAsync !== 'function') {
        showToast('当前宿主未启用升级包下载接口');
        return;
      }
      const canSwitchStd = !!(otaSnap && otaSnap.uid2000Ready && otaSnap.bydDirectInstall);
      const wantStd = canSwitchStd ? !!preferStdDraft : false;
      Promise_catch(
        makeRpcFor(ownerPluginId, (reqId) => native.otaStartDownloadForAsync(reqId, contextToken, wantStd)),
        () => {}
      );
      refreshAboutView(false);
    }

    function triggerCancelDownload() {
      if (typeof native.otaCancelDownloadFor !== 'function') return;
      safeJsonParse(native.otaCancelDownloadFor(contextToken), createNullRecord());
      showToast('已取消升级包下载（已下载分块已保留供断点续传）');
      refreshAboutView(false);
    }

    function triggerInstallNow() {
      if (typeof native.otaInstallNowFor !== 'function') return;
      const res = safeJsonParse(native.otaInstallNowFor(contextToken), defineFrozenRecord({ ok: false }));
      if (!isResultOk(res)) {
        showToast((res && res.error) || '当前暂无法执行覆盖安装');
      } else if (res.privileged) {
        showToast('⚡ 正在通过 UID 2000 特权通道静默覆盖升级，完成后自动拉起桌面…');
      } else if (res.awaitingUnknownSourcesPermission) {
        showToast('请先在系统设置中允许「安装未知应用」，返回桌面后将自动续装');
      } else {
        showToast('已调起系统安装器，确认安装后将自动唤醒迪核桌面');
      }
      refreshAboutView(false);
    }

    function ensureCompactRailAndAboutButton(prefsEl) {
      if (!prefsEl) return null;
      // 注入宋PLUS DM-i 15.6 寸大屏（1920x1080@280dpi 开启 46px 底栏净高 571px）左侧 8 栏目一屏免滚动紧凑样式
      if (!prefsEl.querySelector('style[data-dicore-about-ota-style="1"]')) {
        const st = document.createElement('style');
        st.setAttribute('data-dicore-about-ota-style', '1');
        st.textContent =
          '.prefs .rail nav{gap:3px!important}' +
          '.prefs .rail nav button{min-height:41px!important}' +
          '.prefs .rail nav button+button{margin-top:1px!important}' +
          '.prefs .ota-ver-pill{display:inline-flex;align-items:center;padding:3px 11px;border-radius:999px;font-size:12.5px;font-weight:750;background:var(--s-tint);color:var(--s-ink);border:1px solid var(--s-accent)}' +
          '.prefs .ota-var-pill{display:inline-flex;align-items:center;padding:3px 10px;border-radius:999px;font-size:12px;font-weight:650;background:var(--s-field);color:var(--s-text);border:1px solid var(--s-edge)}' +
          '.prefs .ota-prog-track{width:100%;height:10px;border-radius:999px;background:var(--s-track);overflow:hidden;margin:10px 0 8px}' +
          '.prefs .ota-prog-fill{height:100%;border-radius:999px;background:linear-gradient(90deg,var(--s-fill),var(--s-fill-end));transition:width .16s ease}' +
          '.prefs .ota-banner{display:flex;align-items:flex-start;justify-content:space-between;gap:12px;padding:11px 14px;border-radius:13px;font-size:13px;line-height:1.55;margin-bottom:11px}' +
          '.prefs .ota-banner.warn{background:rgba(245,158,11,.16);border:1.5px solid #f59e0b;color:var(--s-text)}' +
          '.prefs .ota-banner.ok{background:rgba(16,185,129,.14);border:1.5px solid var(--s-positive);color:var(--s-text)}' +
          '.prefs .ota-banner.err{background:rgba(229,72,77,.13);border:1.5px solid var(--s-danger);color:var(--s-text)}' +
          '.prefs .ota-changelog{margin:8px 0 10px;padding-left:19px;font-size:13px;line-height:1.65;color:var(--s-text)}' +
          '.prefs .ota-changelog li+li{margin-top:3px}' +
          '.prefs details.ota-adv{margin-top:11px;padding-top:10px;border-top:1px solid var(--s-edge)}' +
          '.prefs details.ota-adv>summary{cursor:pointer;font-size:13px;font-weight:650;color:var(--s-ink);user-select:none;list-style:none}' +
          '.prefs details.ota-adv>summary::-webkit-details-marker{display:none}';
        prefsEl.insertBefore(st, prefsEl.firstChild);
      }

      // 监听点击原有 7 个设置栏目或顶部主题快捷按钮，自动退出 about 视图并交还原生切换
      if (!prefsEl.hasAttribute('data-dicore-about-nav-bound')) {
        prefsEl.setAttribute('data-dicore-about-nav-bound', '1');
        prefsEl.addEventListener('click', (ev) => {
          const target = ev && ev.target && typeof ev.target.closest === 'function'
            ? ev.target.closest('[data-tab]')
            : null;
          if (!target) return;
          const tabId = String(target.getAttribute('data-tab') || '');
          if (tabId && tabId !== 'studio') {
            aboutTabActive = false;
          }
        }, true);
      }

      const navEl = prefsEl.querySelector('.rail nav');
      if (!navEl) return null;
      let aboutBtn = navEl.querySelector('button[data-dicore-tab="about"]');
      if (!aboutBtn) {
        aboutBtn = document.createElement('button');
        aboutBtn.type = 'button';
        aboutBtn.setAttribute('data-dicore-tab', 'about');
        aboutBtn.onclick = () => {
          aboutTabActive = true;
          syncAboutNavSelection(prefsEl);
          renderAboutPaneFull(prefsEl);
        };
        navEl.appendChild(aboutBtn);
      }
      syncAboutButtonContent(aboutBtn, aboutTabActive);
      return aboutBtn;
    }

    function syncAboutButtonContent(aboutBtn, selected) {
      if (!aboutBtn) return;
      const curSelected = aboutBtn.classList.contains('selected');
      const hasIcon = !!aboutBtn.querySelector('.pref-icon');
      if (hasIcon && curSelected === selected) return;
      while (aboutBtn.firstChild) aboutBtn.removeChild(aboutBtn.firstChild);
      aboutBtn.classList.toggle('selected', !!selected);
      aboutBtn.appendChild(createPrefIconSvg(ICON_INFO_PATH, ''));
      aboutBtn.appendChild(document.createTextNode('关于'));
      if (selected) {
        aboutBtn.appendChild(createPrefIconSvg(ICON_NEXT_PATH, 'dicore-about-arrow'));
      }
    }

    function syncAboutNavSelection(prefsEl) {
      if (!prefsEl) return;
      const navEl = prefsEl.querySelector('.rail nav');
      if (navEl) {
        const origBtns = navEl.querySelectorAll('button[data-tab]');
        for (let i = 0; i < origBtns.length; i++) {
          const b = origBtns[i];
          if (aboutTabActive && b.classList.contains('selected')) {
            b.classList.remove('selected');
            const icons = b.querySelectorAll('.pref-icon');
            if (icons.length > 1) {
              const tailArrow = icons[icons.length - 1];
              if (tailArrow && tailArrow.parentNode === b) b.removeChild(tailArrow);
            }
          }
        }
        const aboutBtn = navEl.querySelector('button[data-dicore-tab="about"]');
        syncAboutButtonContent(aboutBtn, aboutTabActive);
      }
      if (aboutTabActive) {
        const headingStrong = prefsEl.querySelector('.heading strong');
        if (headingStrong) headingStrong.textContent = '关于';
        const saveBtns = prefsEl.querySelectorAll('.heading [id^="btn-save-"]');
        for (let i = 0; i < saveBtns.length; i++) {
          saveBtns[i].style.display = 'none';
        }
      }
    }

    function resolveCandidatePackage(otaSnap, wantStd) {
      const pkgs = (otaSnap && typeof otaSnap.packages === 'object' && otaSnap.packages) ? otaSnap.packages : null;
      if (pkgs) {
        const key = wantStd ? 'standardLauncher' : 'bydDirect';
        if (pkgs[key] && typeof pkgs[key] === 'object') return pkgs[key];
      }
      return (otaSnap && typeof otaSnap.selectedPackage === 'object' && otaSnap.selectedPackage)
        ? otaSnap.selectedPackage
        : createNullRecord();
    }

    // 渲染卡片 1：版本与运行底座
    function populateBaseCard(card1, sysSnap, otaSnap, effPhase) {
      while (card1.firstChild) card1.removeChild(card1.firstChild);
      const verName = String(otaSnap.currentVersionName || sysSnap.versionName || '0.2.8');
      const verCode = Number(otaSnap.currentVersionCode || sysSnap.versionCode || 208);
      const isDirect = Object_hasOwn(otaSnap, 'bydDirectInstall')
        ? !!otaSnap.bydDirectInstall
        : (sysSnap.bydDirectInstall !== false);
      const uid2000 = !!(otaSnap.uid2000Ready || sysSnap.uid2000Ready || sysSnap.shizukuConnected);
      const rustOk = sysSnap.rustKernelReady !== false;
      const isDefHome = !!sysSnap.isDefaultLauncher;

      const head = document.createElement('div');
      head.className = 'entry-head';
      head.style.flexWrap = 'wrap';
      head.appendChild(createCardTitleNode('迪核 CarOS (cc.dicore.caros)'));

      const verPill = document.createElement('span');
      verPill.id = 'dicore-about-version-badge';
      verPill.className = 'ota-ver-pill';
      verPill.textContent = 'v' + verName + ' (Build ' + verCode + ')';
      head.appendChild(verPill);

      const varPill = document.createElement('span');
      varPill.id = 'dicore-about-variant-badge';
      varPill.className = 'ota-var-pill';
      varPill.textContent = isDirect ? '免拦截车机直装版' : '标准系统桌面版';
      head.appendChild(varPill);

      const checkBtn = document.createElement('button');
      checkBtn.id = 'b-ota-check';
      checkBtn.type = 'button';
      checkBtn.className = 'btn-primary';
      const busy = effPhase === 'checking' || effPhase === 'downloading' || effPhase === 'verifying' || effPhase === 'installing';
      checkBtn.disabled = busy;
      if (busy) checkBtn.style.opacity = '0.62';
      checkBtn.textContent = effPhase === 'checking' ? '⏳ 正在检查…' : '🔄 检查更新';
      checkBtn.onclick = () => triggerManualCheckUpdate();
      head.appendChild(checkBtn);
      card1.appendChild(head);

      const privLabel = sysSnap.shizukuConnected
        ? 'Shizuku (UID 2000 就绪)'
        : (uid2000 ? '本机 ADB (UID 2000 就绪)' : '普通无特权应用通道');
      const homeLabel = isDefHome
        ? (isDirect ? '已激活（无障碍主页键接管）' : '已锁定（系统级 ROLE_HOME）')
        : '未设为默认桌面';

      const baseLine = document.createElement('div');
      baseLine.id = 'dicore-about-runtime-line';
      baseLine.className = 'sub-tip';
      baseLine.style.cssText = 'padding:9px 12px;border-radius:11px;background:var(--s-field);border:1px solid var(--s-edge);font-size:12.5px;color:var(--s-text);line-height:1.6';
      baseLine.textContent =
        'Rust 微内核：' + (rustOk ? '已就绪 (Ed25519 验签 + P 挡安全联锁)' : 'JVM 兼容回退态') +
        '  ·  特权通道：' + privLabel +
        '  ·  当前默认桌面：' + homeLabel;
      card1.appendChild(baseLine);
    }

    // 渲染卡片 2：主动在线升级状态面板（单卡片内平滑切换 6 种状态）
    function populateOtaStatusCard(card2, otaSnap, effPhase) {
      // 下载高频进度分块快速原地更新通道：避免重建 DOM 导致「取消下载」按钮丢失点击事件
      if (effPhase === 'downloading' && card2.getAttribute('data-ota-phase') === 'downloading') {
        const fillEl = card2.querySelector('#dicore-ota-prog-fill');
        const pctEl = card2.querySelector('#dicore-ota-prog-pct');
        const bytesEl = card2.querySelector('#dicore-ota-prog-bytes');
        if (fillEl && pctEl && bytesEl) {
          const pct = Math.max(0, Math.min(100, Number(otaSnap.progressPercent || 0)));
          fillEl.style.width = pct + '%';
          pctEl.textContent = pct + '%';
          bytesEl.textContent = formatMegabytes(otaSnap.downloadedBytes) + ' / ' + formatMegabytes(otaSnap.totalBytes);
          return;
        }
      }

      card2.setAttribute('data-ota-phase', effPhase);
      while (card2.firstChild) card2.removeChild(card2.firstChild);

      const head = document.createElement('div');
      head.className = 'entry-head';
      head.appendChild(createCardTitleNode('主动在线升级 (OTA)'));
      const modeNote = document.createElement('small');
      modeNote.textContent = '纯手动主动触发 · 零后台静默联网 · 100% 保留现有配置';
      head.appendChild(modeNote);
      card2.appendChild(head);

      const isDirect = otaSnap.bydDirectInstall !== false;
      const uid2000 = !!otaSnap.uid2000Ready;
      const canSwitchStd = uid2000 && isDirect;
      if (!preferStdTouched && Object_hasOwn(otaSnap, 'preferStandardLauncher')) {
        preferStdDraft = !!otaSnap.preferStandardLauncher;
      }

      // 状态 ①：待命 / 正在检查 / 已是最新
      if (effPhase === 'idle' || effPhase === 'checking' || effPhase === 'up_to_date') {
        const row = document.createElement('div');
        row.className = 'set-row';
        row.style.cssText = 'padding:10px 13px;border-radius:13px;background:var(--s-field);border:1px solid var(--s-edge)';

        const leftCol = document.createElement('div');
        const mainText = document.createElement('div');
        mainText.style.cssText = 'font-size:13.5px;font-weight:700;color:' + (effPhase === 'up_to_date' ? 'var(--s-positive)' : 'var(--s-text)');
        if (effPhase === 'checking') {
          mainText.textContent = '🔄 正在连接升级源并校验 Ed25519 数字签名清单，请稍候…';
        } else if (effPhase === 'up_to_date') {
          mainText.textContent = '✅ 当前已是最新版本 v' + String(otaSnap.currentVersionName || '') + '，无需升级';
        } else {
          mainText.textContent = '待命就绪：点击「检查更新」主动核验最新签名升级包';
        }
        const subText = document.createElement('div');
        subText.className = 'sub-tip';
        subText.textContent = '上次检查时间：' + formatTimestampText(otaSnap.lastCheckedAtMs);
        leftCol.appendChild(mainText);
        leftCol.appendChild(subText);
        row.appendChild(leftCol);

        const recheckBtn = document.createElement('button');
        recheckBtn.id = 'b-ota-recheck';
        recheckBtn.type = 'button';
        recheckBtn.className = 'act-btn';
        recheckBtn.disabled = effPhase === 'checking';
        recheckBtn.textContent = effPhase === 'checking' ? '检查中…' : '重新检查';
        recheckBtn.onclick = () => triggerManualCheckUpdate();
        row.appendChild(recheckBtn);
        card2.appendChild(row);
        return;
      }

      // 状态 ②：发现新版
      if (effPhase === 'update_available') {
        const wantStd = canSwitchStd ? !!preferStdDraft : !isDirect;
        const targetPkg = resolveCandidatePackage(otaSnap, wantStd);
        const newVerName = String(otaSnap.latestVersionName || '');
        const newVerCode = Number(otaSnap.latestVersionCode || 0);

        const topBar = document.createElement('div');
        topBar.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;padding:10px 13px;border-radius:13px;background:var(--s-soft);border:1px solid var(--s-accent);margin-bottom:10px';
        const verInfo = document.createElement('div');
        verInfo.style.cssText = 'font-size:14.5px;font-weight:750;color:var(--s-ink)';
        verInfo.id = 'dicore-ota-new-ver-title';
        verInfo.textContent = '🎉 发现新版本 v' + newVerName + (newVerCode ? (' (Build ' + newVerCode + ')') : '');
        const sizeInfo = document.createElement('span');
        sizeInfo.id = 'dicore-ota-new-pkg-meta';
        sizeInfo.style.cssText = 'font-size:12.5px;font-weight:650;color:var(--s-text)';
        sizeInfo.textContent = '包体积：' + formatMegabytes(targetPkg.size) +
          (otaSnap.publishedAt ? ('  ·  发布于 ' + String(otaSnap.publishedAt)) : '');
        topBar.appendChild(verInfo);
        topBar.appendChild(sizeInfo);
        card2.appendChild(topBar);

        const logsArr = Array_isArray(otaSnap.changelog) ? otaSnap.changelog : [];
        if (logsArr.length > 0) {
          const ul = document.createElement('ul');
          ul.className = 'ota-changelog';
          for (let i = 0; i < logsArr.length; i++) {
            const li = document.createElement('li');
            li.textContent = String(logsArr[i] || '');
            ul.appendChild(li);
          }
          card2.appendChild(ul);
        }

        const actRow = document.createElement('div');
        actRow.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;padding-top:8px;border-top:1px solid var(--s-edge)';
        if (canSwitchStd) {
          const chkLabel = document.createElement('label');
          chkLabel.style.cssText = 'display:inline-flex;align-items:center;gap:8px;font-size:13px;font-weight:650;color:var(--s-text);cursor:pointer;user-select:none';
          const chk = document.createElement('input');
          chk.id = 'chk-ota-prefer-std';
          chk.type = 'checkbox';
          chk.checked = !!preferStdDraft;
          chk.style.cssText = 'width:18px;height:18px;accent-color:var(--s-accent);cursor:pointer';
          chk.onchange = () => {
            preferStdTouched = true;
            preferStdDraft = !!chk.checked;
            const nextPkg = resolveCandidatePackage(otaSnap, preferStdDraft);
            sizeInfo.textContent = '包体积：' + formatMegabytes(nextPkg.size) +
              (otaSnap.publishedAt ? ('  ·  发布于 ' + String(otaSnap.publishedAt)) : '');
          };
          const lblSpan = document.createElement('span');
          lblSpan.textContent = '借特权通道切换为标准系统桌面版';
          chkLabel.appendChild(chk);
          chkLabel.appendChild(lblSpan);
          actRow.appendChild(chkLabel);
        } else {
          const lockNote = document.createElement('span');
          lockNote.className = 'sub-tip';
          lockNote.textContent = isDirect
            ? '已智能锁定：免拦截车机直装包（覆盖安装零拦截，保留全部配置）'
            : '已智能锁定：标准系统桌面包（覆盖安装保留系统 HOME 角色与全部配置）';
          actRow.appendChild(lockNote);
        }

        const dlBtn = document.createElement('button');
        dlBtn.id = 'b-ota-download';
        dlBtn.type = 'button';
        dlBtn.className = 'btn-primary';
        dlBtn.textContent = '⬇️ 立即下载更新';
        dlBtn.onclick = () => triggerManualDownload(otaSnap);
        actRow.appendChild(dlBtn);
        card2.appendChild(actRow);
        return;
      }

      // 状态 ③：下载与三重校验中
      if (effPhase === 'downloading' || effPhase === 'verifying') {
        const pct = effPhase === 'verifying'
          ? 100
          : Math.max(0, Math.min(100, Number(otaSnap.progressPercent || 0)));
        const topLine = document.createElement('div');
        topLine.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:10px;font-size:13.5px;font-weight:700';
        const statusTitle = document.createElement('span');
        statusTitle.textContent = effPhase === 'verifying'
          ? '🔐 正在执行 Ed25519 清单、SHA-256 与同源签名证书三重校验…'
          : ('⬇️ 正在下载 v' + String(otaSnap.latestVersionName || '') + ' 升级包…');
        const pctSpan = document.createElement('span');
        pctSpan.id = 'dicore-ota-prog-pct';
        pctSpan.style.color = 'var(--s-ink)';
        pctSpan.textContent = pct + '%';
        topLine.appendChild(statusTitle);
        topLine.appendChild(pctSpan);
        card2.appendChild(topLine);

        const track = document.createElement('div');
        track.className = 'ota-prog-track';
        const fill = document.createElement('div');
        fill.id = 'dicore-ota-prog-fill';
        fill.className = 'ota-prog-fill';
        fill.style.width = pct + '%';
        track.appendChild(fill);
        card2.appendChild(track);

        const footRow = document.createElement('div');
        footRow.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:10px';
        const bytesSpan = document.createElement('span');
        bytesSpan.id = 'dicore-ota-prog-bytes';
        bytesSpan.className = 'sub-tip';
        bytesSpan.textContent = formatMegabytes(otaSnap.downloadedBytes) + ' / ' + formatMegabytes(otaSnap.totalBytes);
        const cancelBtn = document.createElement('button');
        cancelBtn.id = 'b-ota-cancel';
        cancelBtn.type = 'button';
        cancelBtn.className = 'act-btn';
        cancelBtn.disabled = effPhase === 'verifying';
        cancelBtn.textContent = '取消下载';
        cancelBtn.onclick = () => triggerCancelDownload();
        footRow.appendChild(bytesSpan);
        footRow.appendChild(cancelBtn);
        card2.appendChild(footRow);
        return;
      }

      // 状态 ④：行车 D/R/N 挡或车速 > 0 驻车安全联锁保护态
      if (effPhase === 'waiting_park_gear') {
        const gateInfo = evaluateEffectiveParkGate(otaSnap);
        const warnBanner = document.createElement('div');
        warnBanner.id = 'dicore-ota-park-warn';
        warnBanner.className = 'ota-banner warn';
        const warnCol = document.createElement('div');
        const warnMain = document.createElement('div');
        warnMain.style.fontWeight = '750';
        warnMain.textContent = '⚠️ 升级包已校验就绪，行车途中暂缓安装以防中断导航，挂入 P 挡后自动解锁';
        const warnSub = document.createElement('div');
        warnSub.className = 'sub-tip';
        warnSub.textContent = '当前实时挡位：' + gateInfo.gear + ' 挡  ·  实时车速：' + gateInfo.speedKmh.toFixed(1) + ' km/h（挂回 P 挡且车速归零即刻秒级解锁）';
        warnCol.appendChild(warnMain);
        warnCol.appendChild(warnSub);
        warnBanner.appendChild(warnCol);
        card2.appendChild(warnBanner);

        const btnRow = document.createElement('div');
        btnRow.style.cssText = 'display:flex;justify-content:flex-end';
        const lockedBtn = document.createElement('button');
        lockedBtn.id = 'b-ota-install';
        lockedBtn.type = 'button';
        lockedBtn.className = 'btn-primary';
        lockedBtn.disabled = true;
        lockedBtn.style.cssText = 'opacity:.46;cursor:not-allowed;pointer-events:none';
        lockedBtn.textContent = uid2000 ? '⚡ 一键免弹窗静默升级' : '📦 调起系统安装器升级';
        btnRow.appendChild(lockedBtn);
        card2.appendChild(btnRow);
        return;
      }

      // 状态 ⑤：P 挡驻车安全就绪态 / 正在执行覆盖安装态
      if (effPhase === 'ready_to_install' || effPhase === 'installing') {
        const okBanner = document.createElement('div');
        okBanner.id = 'dicore-ota-park-ready';
        okBanner.className = 'ota-banner ok';
        const okCol = document.createElement('div');
        const okMain = document.createElement('div');
        okMain.style.fontWeight = '750';
        okMain.textContent = effPhase === 'installing'
          ? ('⏳ 正在执行 v' + String(otaSnap.latestVersionName || '') + ' 覆盖升级，安装完成后将自动唤醒回到迪核桌面…')
          : ('✅ v' + String(otaSnap.latestVersionName || '') + ' 升级包三重安全校验通过（P 挡驻车已确认），覆盖升级将完整保留全部权限与桌面配置');
        const okSub = document.createElement('div');
        okSub.className = 'sub-tip';
        okSub.textContent = uid2000
          ? '当前特权通道 (UID 2000) 已就绪：点击下方按钮将零弹窗静默完成覆盖升级并自动重返桌面'
          : '当前为普通无特权模式：点击下方按钮调起系统安装器确认升级，完成后将自动重返桌面';
        okCol.appendChild(okMain);
        okCol.appendChild(okSub);
        okBanner.appendChild(okCol);
        card2.appendChild(okBanner);

        const btnRow = document.createElement('div');
        btnRow.style.cssText = 'display:flex;justify-content:flex-end';
        const installBtn = document.createElement('button');
        installBtn.id = 'b-ota-install';
        installBtn.type = 'button';
        installBtn.className = 'btn-primary';
        installBtn.disabled = effPhase === 'installing';
        if (effPhase === 'installing') installBtn.style.opacity = '0.65';
        installBtn.textContent = effPhase === 'installing'
          ? '⏳ 正在覆盖升级…'
          : (uid2000 ? '⚡ 一键免弹窗静默升级' : '📦 调起系统安装器升级');
        installBtn.onclick = () => triggerInstallNow();
        btnRow.appendChild(installBtn);
        card2.appendChild(btnRow);
        return;
      }

      // 状态 ⑥：异常 / 离线态（清晰展示签名/降级/证书/网络错误原因 + 重试 + 手机扫码快传升级）
      const errBanner = document.createElement('div');
      errBanner.id = 'dicore-ota-error-banner';
      errBanner.className = 'ota-banner err';
      const errCol = document.createElement('div');
      const errTitle = document.createElement('div');
      errTitle.style.cssText = 'font-weight:750;color:var(--s-danger)';
      errTitle.textContent = '❌ 在线升级检查或校验未通过';
      const errReason = document.createElement('div');
      errReason.id = 'dicore-ota-error-reason';
      errReason.style.cssText = 'margin-top:3px;font-size:12.5px;word-break:break-word';
      errReason.textContent = String(otaSnap.error || '网络连接异常或升级清单不可用，请稍后重试或改用手机扫码局域网快传升级');
      errCol.appendChild(errTitle);
      errCol.appendChild(errReason);
      errBanner.appendChild(errCol);
      card2.appendChild(errBanner);

      const errBtns = document.createElement('div');
      errBtns.style.cssText = 'display:flex;align-items:center;justify-content:flex-end;gap:10px;flex-wrap:wrap';
      const retryBtn = document.createElement('button');
      retryBtn.id = 'b-ota-retry';
      retryBtn.type = 'button';
      retryBtn.className = 'act-btn primary';
      retryBtn.textContent = '重试';
      retryBtn.onclick = () => {
        const hasPartialDl = otaSnap.hasUpdate === true &&
          Number(otaSnap.downloadedBytes || 0) > 0 &&
          Number(otaSnap.downloadedBytes || 0) < Number(otaSnap.totalBytes || 0);
        if (hasPartialDl) {
          triggerManualDownload(otaSnap);
        } else {
          triggerManualCheckUpdate();
        }
      };
      errBtns.appendChild(retryBtn);

      if (typeof native.lanCompanionControlFor === 'function') {
        const lanFallbackBtn = document.createElement('button');
        lanFallbackBtn.id = 'b-ota-lan-fallback';
        lanFallbackBtn.type = 'button';
        lanFallbackBtn.className = 'btn-primary';
        lanFallbackBtn.textContent = '📱 手机扫码快传升级';
        lanFallbackBtn.onclick = () => openLanCompanionModal(root, contextToken);
        errBtns.appendChild(lanFallbackBtn);
      }
      card2.appendChild(errBtns);
    }

    // 渲染卡片 3：本版更新记录 & 默认折叠的高级升级源配置
    function populateNotesAndSourceCard(card3, otaSnap) {
      while (card3.firstChild) card3.removeChild(card3.firstChild);
      card3.appendChild(createCardTitleNode('本版更新记录与升级源'));

      const notesList = document.createElement('ul');
      notesList.className = 'ota-changelog';
      const highlights = [
        '实车触控死锁根治：移除离屏音频虚拟屏与画中画焦点劫持，保障实车导航空洞穿透与全屏触控零阻塞',
        '实车桌面与原车按键纯净共生：废除无障碍原车桌面劫持与静默锁死默认桌面，按需动态挂载物理按键过滤并 100% 放行未绑定原车按键',
        '新增设置页左侧栏「关于」与纯手动主动在线升级（OTA）：零后台静默联网零红点打扰，内置 Rust dicore-ota Ed25519 验签、防降级与 P 挡驻车安全联锁',
        '无损双通道覆盖升级：支持受控 HTTPS 断点续传、同源签名证书 SHA-256 核验、免拦截直装 / UID 2000 静默升级双通道与升级后自动唤醒桌面'
      ];
      for (let i = 0; i < highlights.length; i++) {
        const li = document.createElement('li');
        li.textContent = highlights[i];
        notesList.appendChild(li);
      }
      card3.appendChild(notesList);

      const details = document.createElement('details');
      details.id = 'dicore-ota-adv-details';
      details.className = 'ota-adv';
      details.open = !!advancedExpanded;
      details.ontoggle = () => {
        advancedExpanded = !!details.open;
      };
      const summary = document.createElement('summary');
      summary.textContent = '⚙️ 高级：自定义升级清单地址 (latest.json)';
      details.appendChild(summary);

      const advBody = document.createElement('div');
      advBody.style.marginTop = '9px';
      const defaultUrlStr = String(
        otaSnap.defaultManifestUrl ||
        'https://github.com/moco-zero/dicore-os/releases/latest/download/latest.json'
      );
      const savedCustomUrl = String(otaSnap.customManifestUrl || '');
      const advTip = document.createElement('div');
      advTip.className = 'sub-tip';
      advTip.style.marginBottom = '7px';
      advTip.textContent = '默认官方源：' + defaultUrlStr + '（仅支持 https:// 加密地址，切换镜像源仍强制执行内置 Ed25519 公钥验签）';
      advBody.appendChild(advTip);

      const urlRow = document.createElement('div');
      urlRow.style.cssText = 'display:flex;align-items:center;gap:8px;flex-wrap:wrap';
      const urlInput = document.createElement('input');
      urlInput.id = 'f-ota-custom-url';
      urlInput.type = 'url';
      urlInput.className = 'set-input en-input';
      urlInput.setAttribute('inputmode', 'url');
      urlInput.setAttribute('lang', 'en');
      urlInput.setAttribute('spellcheck', 'false');
      urlInput.setAttribute('autocomplete', 'off');
      urlInput.style.cssText = 'flex:1;min-width:240px';
      urlInput.placeholder = defaultUrlStr;
      urlInput.value = customUrlDraft !== null ? customUrlDraft : savedCustomUrl;
      urlInput.oninput = () => {
        customUrlDraft = urlInput.value;
      };

      const saveUrlBtn = document.createElement('button');
      saveUrlBtn.id = 'b-ota-save-url';
      saveUrlBtn.type = 'button';
      saveUrlBtn.className = 'act-btn primary';
      saveUrlBtn.textContent = '保存地址';
      saveUrlBtn.onclick = () => {
        if (typeof native.otaSetCustomUrlFor !== 'function') return;
        const val = String_trim(String(urlInput.value || ''));
        const r = safeJsonParse(native.otaSetCustomUrlFor(contextToken, val), defineFrozenRecord({ ok: false }));
        if (isResultOk(r)) {
          customUrlDraft = val;
          urlInput.value = val;
          showToast(val ? '已保存自定义升级清单地址' : '已恢复官方默认升级源');
        } else {
          showToast((r && r.error) || '升级清单地址格式不合法');
        }
      };

      const resetUrlBtn = document.createElement('button');
      resetUrlBtn.id = 'b-ota-reset-url';
      resetUrlBtn.type = 'button';
      resetUrlBtn.className = 'act-btn';
      resetUrlBtn.textContent = '恢复默认源';
      resetUrlBtn.onclick = () => {
        if (typeof native.otaSetCustomUrlFor !== 'function') return;
        const r = safeJsonParse(native.otaSetCustomUrlFor(contextToken, ''), defineFrozenRecord({ ok: false }));
        if (isResultOk(r)) {
          customUrlDraft = '';
          urlInput.value = '';
          showToast('已恢复官方默认升级源');
        } else {
          showToast((r && r.error) || '恢复默认源失败');
        }
      };

      urlRow.appendChild(urlInput);
      urlRow.appendChild(saveUrlBtn);
      urlRow.appendChild(resetUrlBtn);
      advBody.appendChild(urlRow);
      details.appendChild(advBody);
      card3.appendChild(details);
    }

    function renderAboutPaneFull(prefsEl) {
      if (!prefsEl) return;
      const pane = prefsEl.querySelector('.pane');
      if (!pane) return;
      pane.setAttribute('data-page', 'about');
      while (pane.firstChild) pane.removeChild(pane.firstChild);

      const sysSnap = readSystemSnap();
      const otaSnap = readOtaStatusSnap();
      const effPhase = resolveEffectivePhase(otaSnap);

      const card1 = document.createElement('div');
      card1.id = 'dicore-about-base-card';
      card1.className = 'set-card';
      populateBaseCard(card1, sysSnap, otaSnap, effPhase);

      const card2 = document.createElement('div');
      card2.id = 'dicore-about-ota-card';
      card2.className = 'set-card';
      populateOtaStatusCard(card2, otaSnap, effPhase);

      const card3 = document.createElement('div');
      card3.id = 'dicore-about-notes-card';
      card3.className = 'set-card';
      populateNotesAndSourceCard(card3, otaSnap);

      pane.appendChild(card1);
      pane.appendChild(card2);
      pane.appendChild(card3);
      pane.scrollTop = 0;
    }

    // 仅刷新卡片 1 与卡片 2（保持卡片 3 折叠框与输入框焦点不受高频进度或车况更新打断）
    function refreshAboutView(rebuildAll) {
      if (!aboutTabActive) return;
      const prefsEl = root.querySelector('.prefs');
      if (!prefsEl) return;
      syncAboutNavSelection(prefsEl);
      const pane = prefsEl.querySelector('.pane');
      if (!pane) return;
      const card1 = pane.querySelector('#dicore-about-base-card');
      const card2 = pane.querySelector('#dicore-about-ota-card');
      const card3 = pane.querySelector('#dicore-about-notes-card');
      if (rebuildAll || pane.getAttribute('data-page') !== 'about' || !card1 || !card2 || !card3) {
        renderAboutPaneFull(prefsEl);
        return;
      }
      const sysSnap = readSystemSnap();
      const otaSnap = readOtaStatusSnap();
      const effPhase = resolveEffectivePhase(otaSnap);
      populateBaseCard(card1, sysSnap, otaSnap, effPhase);
      populateOtaStatusCard(card2, otaSnap, effPhase);
    }

    function syncOnDomMutation() {
      const prefsEl = root.querySelector('.prefs');
      if (!prefsEl) {
        aboutTabActive = false;
        customUrlDraft = null;
        return;
      }
      ensureCompactRailAndAboutButton(prefsEl);
      if (aboutTabActive) {
        syncAboutNavSelection(prefsEl);
        const pane = prefsEl.querySelector('.pane');
        if (pane && pane.getAttribute('data-page') !== 'about') {
          renderAboutPaneFull(prefsEl);
        }
      }
    }

    const offOtaState = onInternal('ota.state', (payload) => {
      if (!aboutTabActive) return;
      const prefsEl = root.querySelector('.prefs');
      if (!prefsEl) return;
      const pane = prefsEl.querySelector('.pane');
      const card1 = pane && pane.querySelector('#dicore-about-base-card');
      const card2 = pane && pane.querySelector('#dicore-about-ota-card');
      if (!pane || pane.getAttribute('data-page') !== 'about' || !card1 || !card2) {
        renderAboutPaneFull(prefsEl);
        return;
      }
      const otaSnap = (payload && typeof payload === 'object' && Object_hasOwn(payload, 'phase'))
        ? payload
        : readOtaStatusSnap();
      const effPhase = resolveEffectivePhase(otaSnap);
      // 下载分块高频回调期间跳过 getSystemStatusFor 同步 JNI，仅在状态跃迁时刷新卡片 1
      if (effPhase !== 'downloading' || card2.getAttribute('data-ota-phase') !== 'downloading') {
        populateBaseCard(card1, readSystemSnap(), otaSnap, effPhase);
      }
      populateOtaStatusCard(card2, otaSnap, effPhase);
    });

    const offTelemetry = onInternal('car.telemetry', (telData) => {
      if (telData && typeof telData === 'object') {
        liveTelemetrySnap = telData;
      }
      if (!aboutTabActive) return;
      const prefsEl = root.querySelector('.prefs');
      const card2 = prefsEl && prefsEl.querySelector('#dicore-about-ota-card');
      if (!card2) return;
      const curPhaseAttr = String(card2.getAttribute('data-ota-phase') || '');
      if (curPhaseAttr === 'waiting_park_gear' || curPhaseAttr === 'ready_to_install') {
        const otaSnap = readOtaStatusSnap();
        const effPhase = resolveEffectivePhase(otaSnap);
        populateOtaStatusCard(card2, otaSnap, effPhase);
      }
    });

    const offResumed = onInternal('host.resumed', () => {
      if (aboutTabActive) {
        setTimeout_fn(() => refreshAboutView(false), 30);
      }
    });

    const handleOpenSettings = (data) => {
      const targetTab = (data && typeof data === 'object' && Object_hasOwn(data, 'tab'))
        ? String(data.tab || '')
        : '';
      if (targetTab === 'about') {
        aboutTabActive = true;
        setTimeout_fn(() => syncOnDomMutation(), 0);
      } else if (targetTab) {
        aboutTabActive = false;
      }
    };
    const offOpen1 = onInternal('settings.open', handleOpenSettings);
    const offOpen2 = onInternal('ui.openSettings', handleOpenSettings);
    const offOpen3 = onInternal('host.settings.open', handleOpenSettings);

    return {
      sync: syncOnDomMutation,
      dispose: () => {
        offOtaState();
        offTelemetry();
        offResumed();
        offOpen1();
        offOpen2();
        offOpen3();
      }
    };
  }

  function mountMapSettings(root, contextToken) {
    if (!native || !root || !contextToken) return;
    const aboutController = mountAboutAndOtaTab(root, contextToken);
    const sync = () => {
      if (aboutController && typeof aboutController.sync === 'function') {
        aboutController.sync();
      }
      mountHealthWizardInBasicCard(root, contextToken);
      mountLauncherModeStatusCapsule(root, contextToken);
      mountDetectedMapsInBasicCard(root, contextToken);
      mountMusicAutoResumeSetting(root, contextToken);
      mountCapsuleAndRotationSettings(root, contextToken);
      mountCabinLinkageAndLanSettings(root, contextToken);
      if (typeof native.configureMapLinkFor === 'function' && !root.querySelector('#b-map-link')) {
        const toggle = root.querySelector('#f-autopip');
        const anchor = toggle && (toggle.closest('.paired') || toggle.closest('.set-row'));
        if (anchor) {
          const row = document.createElement('div');
          row.className = 'set-row';
          row.style.borderTop = '1px solid var(--s-edge)';
          const title = document.createElement('span');
          title.textContent = '地图画中画 · 本机调试';
          const button = document.createElement('button');
          button.id = 'b-map-link';
          button.className = 'act-btn';
          button.textContent = '连接与授权';
          button.onclick = () => native.configureMapLinkFor(contextToken, getDashboardConfig().nav_map || 'amap');
          row.appendChild(title);
          row.appendChild(button);
          anchor.insertAdjacentElement('afterend', row);
        }
      }
    };
    const observer = new MutationObserver(sync);
    observer.observe(root, {childList:true});
    sync();
    return () => {
      observer.disconnect();
      if (aboutController && typeof aboutController.dispose === 'function') {
        aboutController.dispose();
      }
      closePipMapPickerModal();
      const lanModal = document.getElementById('dicore-lan-modal');
      if (lanModal && lanModal.parentNode) lanModal.parentNode.removeChild(lanModal);
    };
  }

  function mountFor(manifest,allowAutoRollback){
    const id = (manifest && Object_hasOwn(manifest, 'id')) ? String(manifest.id || '') : '';
    if (!id) return defineFrozenRecord({ ok: false, id: '', error: '插件清单缺少 id' });
    unmountPlugin(id);
    if (manifest && Object_hasOwn(manifest, 'enabled') && manifest.enabled === false) {
      return defineFrozenRecord({ok:true,id,skipped:true});
    }
    let styleEl=null,rootEl=null;
    try{
      const entryName = (Object_hasOwn(manifest, 'entry') && manifest.entry) ? String(manifest.entry) : 'plugin.js';
      const styleName = (Object_hasOwn(manifest, 'style') && manifest.style) ? String(manifest.style) : '';
      const slotName = (Object_hasOwn(manifest, 'slot') && manifest.slot) ? String(manifest.slot) : '';
      const code=readHostPluginFileInternal(id,entryName);
      const css=styleName ? readHostPluginFileInternal(id,styleName) : '';
      if(!String_trim(String(code || ''))) throw new Error('插件入口为空');
      const bindRes=safeJsonParse(native && typeof native.bindPluginContext==='function' ? native.bindPluginContext(runtimeSecret,id) : '{}', defineFrozenRecord({ok:false}));
      if(!isResultOk(bindRes) || !Object_hasOwn(bindRes, 'contextToken') || !bindRes.contextToken) {
        throw new Error((bindRes && Object_hasOwn(bindRes, 'error') && bindRes.error) || '宿主插件上下文句柄签发失败');
      }
      const pluginToken=String(bindRes.contextToken);
      Set_add(activePluginIds, id);
      Map_set(pluginTokenMap, id, pluginToken);
      refreshPluginBydReadGrant(id, pluginToken);
      const factory=new Function_Ctor('ctx',code);
      const slotParent=getSlotContainer(slotName);
      if(slotParent){
        rootEl=document.createElement('div');rootEl.setAttribute('data-plugin-root',id);
        rootEl.style.width='100%';rootEl.style.height='100%';
        if(slotName==='extra-cards'||slotName==='overlay'){rootEl.style.width='auto';rootEl.style.height='auto';}
        slotParent.appendChild(rootEl);
      }
      if(css&&String_trim(String(css))){styleEl=document.createElement('style');styleEl.setAttribute('data-plugin-id',id);styleEl.textContent=css;document.head.appendChild(styleEl);}
      const registeredTools=[];
      const scopedApi=bindApi({
        registerAiTool:(name,description,parameters,handler)=>{
          const toolName = String_trim(String(name || ''));
          if (!toolName || typeof handler !== 'function') return false;
          if (!Set_has(activePluginIds, id) || Map_get(pluginAiProviderCache, id) !== true) return false;
          const isCallerBuiltin = Set_has(CORE_BUILTIN_ID_SET, id);
          const existing = Map_get(aiTools, toolName);
          if (existing && existing.pluginId !== id) {
            const existingIsBuiltin = Set_has(CORE_BUILTIN_ID_SET, existing.pluginId);
            if (existingIsBuiltin || !isCallerBuiltin) return false;
          }
          Map_set(aiTools, toolName, defineFrozenRecord({
            name: toolName,
            description: String(description || ''),
            parameters: cloneFrozenMetadata(parameters),
            handler: inOwner(id, handler),
            pluginId: id
          }));
          Array_push(registeredTools, toolName);
          return true;
        }
      }, pluginToken, id);
      const ctx=defineFrozenRecord({id,manifest:cloneFrozenMetadata(manifest),el:rootEl,element:rootEl,api:scopedApi});
      const instance=factory(ctx)||createNullRecord();
      if(typeof instance.mount==='function')instance.mount(ctx);
      if (id === 'core-settings-studio') {
        const dispose = mountMapSettings(rootEl, pluginToken);
        if (dispose) {
          if (!Map_has(cleanups, id)) Map_set(cleanups, id, []);
          Array_push(Map_get(cleanups, id), dispose);
        }
      }
      Map_set(mountedPlugins, id, createNullRecord({manifest,instance,rootEl,styleEl,tools:registeredTools}));
      if(native && typeof native.reportPluginDiagnosticsFor === 'function') {
        native.reportPluginDiagnosticsFor(runtimeSecret, id, 'mounted', true, '');
      }
      return defineFrozenRecord({ok:true,id});
    }catch(err){
      Set_delete(activePluginIds, id);
      Map_delete(pluginTokenMap, id);
      Map_delete(pluginBydReadCache, id);
      Map_delete(pluginMusicReadCache, id);
      Map_delete(pluginAiProviderCache, id);
      if (native && typeof native.revokePluginContext === 'function') {
        try { native.revokePluginContext(runtimeSecret, id); } catch (_) {}
      }
      console.error('[MountErr]',id,err);
      if(native && typeof native.reportPluginDiagnosticsFor === 'function') {
        native.reportPluginDiagnosticsFor(runtimeSecret, id, 'mount', false, String(err&&err.message||err));
      }
      runPluginCleanups(id);
      const errTimers = Map_get(timers, id);
      if (errTimers) {
        Set_forEach(errTimers, (timer) => clearTimeout_fn(timer));
      }
      Map_delete(timers, id);
      if (Map_has(modalOwners, id)) {
        Map_delete(modalOwners, id);
        syncMapPassThroughFromModals();
      }
      if(rootEl&&rootEl.parentNode)rootEl.parentNode.removeChild(rootEl);
      if(styleEl&&styleEl.parentNode)styleEl.parentNode.removeChild(styleEl);
      Map_forEach(aiTools, (entry, name) => {
        if (entry && entry.pluginId === id) Map_delete(aiTools, name);
      });
      if(allowAutoRollback){
        const rb=safeJsonParse(native && typeof native.hostRollbackPluginOnMountError==='function' ? native.hostRollbackPluginOnMountError(runtimeSecret,id) : '{"ok":false}', defineFrozenRecord({ok:false}));
        if(isResultOk(rb)){
          const refreshed=Array_find(listHostPluginsInternal(), p=>p && Object_hasOwn(p, 'id') && p.id===id);
          const restored=refreshed && mountFor(refreshed,false);
          return defineFrozenRecord({ok:false,id,error:String(err),rolledBack:isResultOk(restored)});
        }
      }
      return defineFrozenRecord({ok:false,id,error:String(err&&err.stack||err)});
    }
  }

  function hotReloadPlugin(id) {
    const list = listHostPluginsInternal();
    const manifest = Array_find(list, (p) => p && Object_hasOwn(p, 'id') && p.id === id);
    if (!manifest) {
      unmountPlugin(id);
      emitInternal('plugins.changed', defineFrozenRecord({ id, action: 'removed' }));
      return defineFrozenRecord({ ok: true, id, removed: true });
    }
    const r=inOwner(id,()=>mountFor(manifest,true))();
    const displayName = (Object_hasOwn(manifest, 'name') && manifest.name) ? String(manifest.name) : id;
    if (!r.ok) showToast((r.rolledBack?'已回滚：':'重载失败：')+r.error);
    if (r.ok) showToast((r.skipped?'已停用：':'热重载生效：') + displayName);
    emitInternal('plugins.changed', defineFrozenRecord({ id, action: 'reloaded', ok: r.ok }));
    return r;
  }

  Object_defineProperty(window, '__carosHotReload', defineFrozenRecord({
    value: function (id, oneTimeTicket) {
      const targetId = typeof id === 'string' ? String_trim(id) : String_trim(String(id || ''));
      const rawTicket = typeof oneTimeTicket === 'string' ? String_trim(oneTimeTicket) : '';
      if (!targetId || !rawTicket || !native || typeof native.consumeHotReloadTicket !== 'function' || !native.consumeHotReloadTicket(rawTicket, targetId)) {
        return defineFrozenRecord({ ok: false, denied: true, forgedCaller: true, error: '拒绝未授权或已核销的全局热重载票据' });
      }
      return hotReloadPlugin(targetId);
    },
    writable: false,
    configurable: false,
    enumerable: false
  }));
  function bootAllPlugins() {
    const modalKeys = [];
    Map_forEach(modalOwners, (_, k) => { Array_push(modalKeys, k); });
    for (let i = 0; i < modalKeys.length; i++) {
      Map_delete(modalOwners, modalKeys[i]);
    }
    syncMapPassThroughFromModals();
    const mountedIds = [];
    Map_forEach(mountedPlugins, (_, id) => { Array_push(mountedIds, id); });
    for (let i = 0; i < mountedIds.length; i++) {
      unmountPlugin(mountedIds[i]);
    }
    const rawList = listHostPluginsInternal();
    if (Array_isArray(rawList)) {
      const list = [];
      for (let i = 0; i < rawList.length; i++) {
        const m = rawList[i];
        const mid = (m && Object_hasOwn(m, 'id')) ? String(m.id || '') : '';
        if (mid && Set_has(CORE_BUILTIN_ID_SET, mid)) Array_push(list, m);
      }
      for (let i = 0; i < rawList.length; i++) {
        const m = rawList[i];
        const mid = (m && Object_hasOwn(m, 'id')) ? String(m.id || '') : '';
        if (mid && !Set_has(CORE_BUILTIN_ID_SET, mid)) Array_push(list, m);
      }
      for (let i = 0; i < list.length; i++) {
        const m = list[i];
        if (m && Object_hasOwn(m, 'id') && m.id) {
          inOwner(m.id, () => mountFor(m, false))();
        }
      }
      emitInternal('plugins.ready', defineFrozenRecord({ count: list.length }));
    } else {
      emitInternal('plugins.ready', defineFrozenRecord({ count: 0 }));
    }
  }
  window.addEventListener('DOMContentLoaded', () => {
    console.log('[CarOSBoot] DOM ready');
    const style=document.createElement('style');
    style.textContent='body.no-motion *,body.no-motion *::before,body.no-motion *::after{animation:none!important;transition:none!important}';
    document.head.appendChild(style);
    document.body.classList.toggle('no-motion',getDashboardKv('ui.anim_on','true')==='false');
    syncSystemTheme();
    applyVirtualNavBarFromKv();
    applyThemeFromConfig();
    console.log('[CarOSBoot] theme ready');
    // 由宿主引导层统一接管导航画中画冷启动，严格遵循用户选定的 nav_map（绝不因装了其他地图而反向篡改 nav_map）。
    ensurePipFullscreenOverlayButton();
    window.__carosPipAutoBooted = true;
    bootAllPlugins();
    if (getDashboardKv('nav.auto_pip', 'true') === 'true') {
      const openMap = (retry) => {
        if (getDashboardKv('nav.auto_pip', 'true') !== 'true') return;
        const cfgMapType = getDashboardConfig().nav_map === 'baidu' ? 'baidu' : 'amap';
        const r = safeJsonParse(
          native && typeof native.pipOpenFor === 'function'
            ? native.pipOpenFor(dashboardToken, cfgMapType)
            : '{"ok":false}',
          defineFrozenRecord({ ok: false })
        );
        if (!retry && r && !isResultOk(r) && RegExp_test(/尚未就绪/, String(r.error || ''))) {
          setTimeout_fn(() => openMap(true), 2500);
        }
      };
      setTimeout_fn(openMap, 3000);
    }
    window.addEventListener('resize', syncMapHoleInternal);
    setTimeout_fn(syncMapHoleInternal, 120);
    setTimeout_fn(syncMapHoleInternal, 600);
    setInterval_fn(() => emitInternal('clock.tick', defineFrozenRecord({ now: Date.now() })), 1000);
  });
})();
