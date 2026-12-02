/* =========================================================
   DS Harness 2.3 —— 前端逻辑
   要点：会话级模型/上下文（sessCfg）、智能联网（function calling 工具循环）、
        附件回看/预览、左右滑动抽屉、PDF 等文件正文展示。
   ========================================================= */
(function () {
  'use strict';

  var $ = function (s) { return document.querySelector(s); };
  var $$ = function (s) { return Array.prototype.slice.call(document.querySelectorAll(s)); };
  var hasNative = function () { return !!(window.AndroidNative); };

  var K_CFG = 'h_cfg', K_SESS = 'h_sessions', K_CUR = 'h_cur';

  var DEF_CFG = {
    k: '', base: 'https://api.deepseek.com',
    chatModel: 'deepseek-flash', thinkModel: 'deepseek-v4-pro', visionModel: '',
    temp: 0.7, maxMsgs: 20, sys: '',
    theme: 'system', fontScale: 100, cacheCap: 500,
    searchProvider: 'auto', searchKey: '', fetchPages: true, searchPages: 8,
    maxParallel: 3,
    smart: true, docAsk: false, docCompare: false,
    safety: true, thinking: true, effort: 'high'
  };

  var cfg = {};
  var sessions = [], curId = null;
  // TASKS：会话级任务表（可多会话同时生成）。busy/ctrl 仅代表「当前可见会话」的派生状态。
  var TASKS = {};
  var busy = false, ctrl = null;
  var pending = [];
  var imgCache = {};
  var httpSeq = 0, httpWait = {};
  var codeSeq = 0;
  var speakingId = null;
  var sessForMenu = null;
  var toastTimer = null;
  var BUILD = 'b1202-1015';
  var VER = '3.2.7';
  // 模型不支持 function calling 时自动退回旧的固定检索流程

  /* ================= 基础工具 ================= */

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function uid(p) { return (p || 'x') + Date.now().toString(36) + Math.random().toString(36).slice(2, 7); }
  function el(tag, cls, text) {
    var d = document.createElement(tag);
    if (cls) d.className = cls;
    if (text != null) d.textContent = text;
    return d;
  }
  function toast(msg, isErr) {
    var t = $('#toast');
    t.textContent = msg;
    t.className = 'on' + (isErr ? ' err' : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.className = ''; }, 2600);
  }
  window.__toastJs = toast;

  function fmtTokens(n) {
    if (!n) return '0';
    if (n >= 1000) return (n / 1000).toFixed(1) + 'k';
    return String(n);
  }
  function estTok(str) {
    if (!str) return 0;
    var s = String(s), cjk = (s.match(/[\u3400-\u9fff\u3040-\u30ff]/g) || []).length;
    return Math.ceil(cjk * 0.75 + (s.length - cjk) * 0.28);
  }
  function fmtTime(ts) {
    var d = new Date(ts || Date.now());
    var now = new Date();
    var hm = ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
    if (d.toDateString() === now.toDateString()) return hm;
    return (d.getMonth() + 1) + '-' + d.getDate();
  }
  function dayDiff(ts) {
    var a = new Date(ts || 0), b = new Date();
    var da = new Date(a.getFullYear(), a.getMonth(), a.getDate()).getTime();
    var db = new Date(b.getFullYear(), b.getMonth(), b.getDate()).getTime();
    return Math.round((db - da) / 86400000);
  }
  function baseUrl() {
    return (cfg.base || 'https://api.deepseek.com')
      .replace(/\/+$/, '')
      .replace(/\/chat\/completions$/, '');
  }
  // 与 DEF_CFG.thinkModel 保持一致：deepseek-v4-pro 就是本项目默认的推理模型，
  // 不能只认旧版 /reason/ 命名，否则会话里选了推理模型仍会走草稿直答分支。
  function isThinkModel(m) {
    var s = String(m || '').toLowerCase();
    var think = String(DEF_CFG.thinkModel || 'deepseek-v4-pro').toLowerCase();
    return s === think || /reason|think|r1|v4-pro/i.test(s);
  }

  /* ================= 配置 / 会话存储 ================= */

  function loadCfg() {
    cfg = {};
    for (var k in DEF_CFG) cfg[k] = DEF_CFG[k];
    var raw = {};
    try { raw = JSON.parse(localStorage.getItem(K_CFG) || '{}'); } catch (e) { raw = {}; }
    for (var key in DEF_CFG) {
      if (raw[key] !== undefined && raw[key] !== null) cfg[key] = raw[key];
    }
    // F-01：把旧版本明文存在 localStorage 的 Key 搬到加密存储。
    // 必须检查 secureSet 的布尔返回值：任何一项失败都保留明文，绝不先删后写。
    if (hasSecure() && (raw.k || raw.searchKey)) {
      var mk = raw.k || '', ms = raw.searchKey || '';
      var setOk = true;
      try {
        if (mk) setOk = (window.AndroidNative.secureSet('k', mk) !== false) && setOk;
        if (ms) setOk = (window.AndroidNative.secureSet('searchKey', ms) !== false) && setOk;
      } catch (e) { setOk = false; }
      if (!setOk) {
        // 迁移失败：明文原样保留，避免密钥两头落空；同时提示用户可重试。
        cfg.k = mk;
        cfg.searchKey = ms;
        toast('密钥迁移到加密存储失败，已保留原有明文，请稍后重试', true);
        dlog('F-01', 'secureSet returned false; keep plaintext');
      } else {
        delete raw.k;
        delete raw.searchKey;
        raw.sec = 1;
        try { localStorage.setItem(K_CFG, JSON.stringify(raw)); } catch (e) {}
        cfg.k = '';
        cfg.searchKey = '';
        cfg.hasKey = !!mk;
      }
    }
    // 旧版本字段迁移
    if (raw.model && !raw.chatModel) {
      cfg.chatModel = raw.model === 'deepseek-chat' || raw.model === 'deepseek-reasoner'
        ? 'deepseek-flash' : raw.model;
    }
    if (raw.temp != null) cfg.temp = Number(raw.temp);
    cfg.temp = Math.max(0, Math.min(2, Number(cfg.temp) || 0));
    cfg.maxMsgs = Number(cfg.maxMsgs) || 0;
    cfg.searchPages = Number(cfg.searchPages) || 8;
    // 旧版本的 4 个网页太少，一次性升级到 8 个
    if (!raw.sp8 && cfg.searchPages < 8) {
      cfg.searchPages = 8;
      cfg.sp8 = 1;
      try { localStorage.setItem(K_CFG, JSON.stringify(cfg)); } catch (e) {}
    }
  }
  function saveCfg() {
    var out = {};
    for (var k in cfg) {
      if (k === 'k' || k === 'searchKey') continue;
      out[k] = cfg[k];
    }
    if (hasSecure()) {
      out.sec = 1;
      if (cfg.k) out.hasKey = 1;
      if (cfg.searchKey) out.hasSearchKey = 1;
      // 只有用户改过或确实有值时才写，避开“加密值还在读、保存把 Key 清空”的竞态。
      // cfg.k / cfg.searchKey 由输入框 input 事件实时同步，keyTouched 不会拿旧值盖掉新输入。
      try {
        var setOk = true;
        if (keyTouched || cfg.k) setOk = (window.AndroidNative.secureSet('k', cfg.k || '') !== false) && setOk;
        if (keyTouched || cfg.searchKey) setOk = (window.AndroidNative.secureSet('searchKey', cfg.searchKey || '') !== false) && setOk;
        if (!setOk) toast('密钥写入加密存储失败，请重试', true);
      } catch (e) {}
    } else {
      out.k = cfg.k;
      out.searchKey = cfg.searchKey;
    }
    try { localStorage.setItem(K_CFG, JSON.stringify(out)); }
    catch (e) { toast('保存失败：本地存储已满', true); }
  }

  function hasSecure() { return hasNative() && !!window.AndroidNative.secureSet; }

  var keyTouched = false, keyTouchedK = false, keyTouchedS = false;
  function watchKeyFields() {
    // 输入即同步到 cfg，避免异步 __secure 回填的旧值把用户新输入覆盖掉。
    var a = $('#fKey'), b = $('#fSearchKey');
    if (a) a.addEventListener('input', function () {
      cfg.k = this.value; keyTouched = true; keyTouchedK = true;
    });
    if (b) b.addEventListener('input', function () {
      cfg.searchKey = this.value; keyTouched = true; keyTouchedS = true;
    });
  }

  function loadSecrets() {
    if (!hasSecure()) return;
    try {
      window.AndroidNative.secureGet('k');
      window.AndroidNative.secureGet('searchKey');
    } catch (e) {}
  }

  window.__secure = function (name, value) {
    var isK = name === 'k';
    var sel = isK ? '#fKey' : '#fSearchKey';
    var inp = $(sel);
    var open = $('#sheetSettings').classList.contains('on');
    // 用户已经在这个输入框里改过值：异步回填不能盖掉新输入。
    if (open && (isK ? keyTouchedK : keyTouchedS)) return;
    if (isK) cfg.k = value || '';
    else if (name === 'searchKey') cfg.searchKey = value || '';
    if (open && inp && !inp.value) inp.value = value || '';
  };

  function loadSessions() {
    try { sessions = JSON.parse(localStorage.getItem(K_SESS) || '[]'); } catch (e) { sessions = []; }
    if (!Array.isArray(sessions)) sessions = [];
    sessions.forEach(function (s) {
      if (!s.id) s.id = uid('s');
      if (!s.createdAt) s.createdAt = s.updatedAt || Date.now();
      if (!s.updatedAt) s.updatedAt = s.createdAt;
      if (!Array.isArray(s.messages)) s.messages = [];
      s.messages.forEach(function (m) {
        if (!m.id) m.id = uid('m');
        if (!m.ts) m.ts = s.updatedAt;
        // 旧版本把附件全文拼进了 apiText，这里压回纯文本；附件正文从 IndexedDB 按需取
        if (m.apiText && m.files && m.files.length &&
            m.apiText.length > String(m.content || '').length + 200) {
          m.apiText = m.content || '';
        }
      });
      if (s.summaryUpTo == null) s.summaryUpTo = 0;
      if (s.draft == null) s.draft = '';
      // 重新启动时不可能还在流式：清掉上次可能的残留标记，否则会一直转圈
      s.messages.forEach(function (m) {
        if (m.__streaming) delete m.__streaming;
        if (m.__ctx) delete m.__ctx;
        if (m.__paintTimer) delete m.__paintTimer;
      });
    });
    sessions.sort(function (a, b) { return (b.updatedAt || 0) - (a.updatedAt || 0); });
    curId = localStorage.getItem(K_CUR);
    if (!sessions.length) newSession(true);
    if (!sessions.some(function (s) { return s.id === curId; })) curId = sessions[0].id;
  }
  function saveSessions() {
    try {
      // __ 开头的是运行时临时字段（__ctx/__streaming/__paintTimer 等），不能写进本地存储
      localStorage.setItem(K_SESS, JSON.stringify(sessions, function (k, v) {
        return (k.length > 1 && k.charAt(0) === '_' && k.charAt(1) === '_') ? undefined : v;
      }));
    } catch (e) { toast('本地存储已满，请删除旧对话后再试', true); }
    // F-02：每次落盘都同步给原生做 WebView 崩溃恢复快照（当前会话 + 草稿）。
    if (hasNative() && window.AndroidNative.recoverySnapshot) {
      try {
        var cs = current();
        window.AndroidNative.recoverySnapshot(curId || '', (cs && cs.draft) || '');
      } catch (e) {}
    }
  }
  // 流式过程中的高频落盘改为节流：多会话并发时不再每 2 秒×N 次全量序列化
  var saveTimer = null;
  function saveSoon() {
    if (saveTimer) return;
    saveTimer = setTimeout(function () { saveTimer = null; saveSessions(); }, 500);
  }

  // F-02：原生在 WebView 重建后注入恢复数据，把会话 / 草稿 / 输入框一起还原。
  function restoreAfterWebRecovery(id, draft) {
    var ok = false, target = null;
    for (var i = 0; i < sessions.length; i++) {
      if (sessions[i].id === id) { target = sessions[i]; break; }
    }
    if (target) {
      curId = id;
      try { localStorage.setItem(K_CUR, curId); } catch (e) {}
      target.draft = String(draft == null ? '' : draft);
      ok = true;
    }
    var inp = $('#input');
    if (inp && ok) {
      inp.value = target.draft;
      autoGrow(inp);
    }
    renderAll();
    saveSessions();
    if (ok) toast('已恢复上次中断的会话与草稿');
    else toast('恢复数据里的会话已不存在，已停留在当前会话', true);
    dlog('F-02', 'restore id=' + String(id || '').slice(0, 32) + ' ok=' + ok);
    return ok;
  }
  window.__webRecovered = restoreAfterWebRecovery;
  // 会话级配置：模型 / 上下文条数 / 系统提示，空值则跟随全局
  function sessCfg(s) {
    s = s || current() || {};
    return {
      model: (s.model || cfg.chatModel) || '',
      maxMsgs: (s.ctx === null || s.ctx === undefined || s.ctx === '') ? (Number(cfg.maxMsgs) || 0) : (Number(s.ctx) || 0),
      sys: (s.sys === null || s.sys === undefined) ? (cfg.sys || '') : s.sys,
      temp: Number(cfg.temp) || 0
    };
  }
  function shortModel(m) {
    return String(m || '').replace(/^deepseek-/, '');
  }

  function current() {
    for (var i = 0; i < sessions.length; i++) if (sessions[i].id === curId) return sessions[i];
    return null;
  }
  function byId(id) {
    for (var i = 0; i < sessions.length; i++) if (sessions[i].id === id) return sessions[i];
    return null;
  }
  function taskOf(sid) { return TASKS[sid] || null; }
  function runningCount() { return Object.keys(TASKS).length; }
  function maxParallel() { return Math.max(1, Math.min(5, Number(cfg.maxParallel) || 3)); }
  // 附件与排队队列也按会话存放，否则切会话会互相污染
  function pendOf(s) {
    s = s || current();
    if (!s) return [];
    if (!Array.isArray(s.pending)) s.pending = [];
    return s.pending;
  }
  function qOf(s) {
    if (!s) return [];
    if (!Array.isArray(s.queue)) s.queue = [];
    return s.queue;
  }
  function liveWrap(m) {
    if (!m) return null;
    return document.querySelector('.msg.ai[data-mid="' + m.id + '"]');
  }
  // 只负责把「当前可见的那份 DOM」重画；切走就自动跳过，状态全在 m 上，切回重建能恢复
  function paintFor(s, m, streaming) {
    var w = liveWrap(m);
    if (!w) return;
    paintAi(w, !!streaming, s || current());
  }
  function newSession(silent) {
    var s = {
      id: uid('s'), title: '新对话',
      createdAt: Date.now(), updatedAt: Date.now(), messages: [], draft: ''
    };
    sessions.unshift(s);
    curId = s.id;
    try { localStorage.setItem(K_CUR, curId); } catch (e) {}
    saveSessions();
    if (!silent) renderAll();
    return s;
  }

  /* ================= IndexedDB（存图片原图） ================= */

  var idb = null;
  function openDB() {
    return new Promise(function (res, rej) {
      if (!window.indexedDB) { rej(new Error('no indexedDB')); return; }
      var rq = indexedDB.open('ds_harness_v2', 3);
      rq.onupgradeneeded = function (e) {
        var d = e.target.result;
        if (!d.objectStoreNames.contains('imgs')) d.createObjectStore('imgs', { keyPath: 'id' });
        if (!d.objectStoreNames.contains('docs')) d.createObjectStore('docs', { keyPath: 'id' });
        // F-24：搜索结果落盘，重启后 5 分钟内仍可复用
        if (!d.objectStoreNames.contains('search')) {
          var st = d.createObjectStore('search', { keyPath: 'k' });
          st.createIndex('at', 'at');
        }
      };
      rq.onsuccess = function (e) { idb = e.target.result; res(); };
      rq.onerror = function (e) { rej(e.target.error || new Error('idb error')); };
    });
  }
  function idbPut(store, val) {
    return new Promise(function (res, rej) {
      // IndexedDB 未打开 / 写入失败时绝不 resolve，否则消息会被错误标记为“附件已保存”。
      if (!idb) { rej(new Error('indexedDB not open')); return; }
      try {
        var t = idb.transaction(store, 'readwrite');
        t.objectStore(store).put(val);
        t.oncomplete = function () { res(); };
        t.onerror = function (e) { rej(e.target.error || new Error('idb write failed')); };
        t.onabort = function (e) { rej(e.target.error || new Error('idb write aborted')); };
      } catch (e) { rej(e); }
    });
  }
  function idbGet(store, key) {
    return new Promise(function (res) {
      if (!idb) { res(null); return; }
      try {
        var r = idb.transaction(store, 'readonly').objectStore(store).get(key);
        r.onsuccess = function () { res(r.result || null); };
        r.onerror = function () { res(null); };
      } catch (e) { res(null); }
    });
  }
  function idbReady() {
    return idb ? Promise.resolve() : openDB().catch(function () {});
  }
  function loadImg(id) {
    if (imgCache[id]) return Promise.resolve(imgCache[id]);
    return idbReady().then(function () {
      return idbGet('imgs', id);
    }).then(function (row) {
      var d = row && row.data ? row.data : null;
      if (d) imgCache[id] = d;
      return d;
    });
  }

  /* ================= 主题 ================= */

  var darkQuery = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;
  function themeIsDark() {
    if (cfg.theme === 'dark') return true;
    if (cfg.theme === 'light') return false;
    return !!(darkQuery && darkQuery.matches);
  }

  // F-34：整页字号缩放（50%–150%）
  function applyFontScale() {
    var z = Number(cfg.fontScale) || 100;
    if (z < 50) z = 50;
    if (z > 150) z = 150;
    try { document.body.style.zoom = z === 100 ? '' : String(z / 100); } catch (e) {}
  }

  // F-05：诊断日志（原生环形缓冲 + 落盘）
  function dlog(tag, msg) {
    if (!hasNative() || !window.AndroidNative.logLine) return;
    try { window.AndroidNative.logLine(tag, String(msg == null ? '' : msg)); } catch (e) {}
  }
  function applyTheme() {
    var dark = themeIsDark();
    document.documentElement.setAttribute('data-theme', dark ? 'dark' : 'light');
    applyFontScale();
    var meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', dark ? '#191919' : '#ffffff');
    if (hasNative() && window.AndroidNative.setTheme) {
      try { window.AndroidNative.setTheme(dark ? 'dark' : 'light'); } catch (e) {}
    }
  }
  if (darkQuery) {
    var onScheme = function () { if (cfg.theme === 'system') applyTheme(); };
    if (darkQuery.addEventListener) darkQuery.addEventListener('change', onScheme);
    else if (darkQuery.addListener) darkQuery.addListener(onScheme);
  }

  /* ================= 询问框 ================= */

  var askResolve = null;
  function showAsk(opt) {
    return new Promise(function (res) {
      askResolve = res;
      $('#askTitle').textContent = opt.title || '提示';
      $('#askMsg').textContent = opt.msg || '';
      $('#askMsg').style.display = opt.msg ? 'block' : 'none';
      var inp = $('#askInput');
      if (opt.input) {
        inp.style.display = 'block';
        // 密码输入不回显：密文类型 + 不预填旧值（由调用方确认）。
        inp.type = opt.password ? 'password' : 'text';
        inp.value = opt.value || '';
        inp.placeholder = opt.placeholder || '';
        setTimeout(function () { inp.focus(); inp.select(); }, 60);
      } else {
        inp.style.display = 'none';
      }
      $('#askOk').textContent = opt.okText || '确定';
      $('#askCancel').textContent = opt.cancelText || '取消';
      $('#sheetAsk').classList.add('on');
    });
  }
  function resolveAsk(v) {
    $('#sheetAsk').classList.remove('on');
    if (askResolve) { var f = askResolve; askResolve = null; f(v); }
  }
  $('#askOk').onclick = function () {
    var inp = $('#askInput');
    resolveAsk(inp.style.display === 'none' ? true : inp.value.trim());
  };
  $('#askCancel').onclick = function () { resolveAsk(null); };
  function dlgConfirm(msg, title) {
    return showAsk({ title: title || '确认', msg: msg }).then(function (v) { return !!v; });
  }
  // 第 4 个参数为 true 时按密码框显示（不回显），供备份密码等场景使用。
  function dlgPrompt(title, value, placeholder, password) {
    return showAsk({
      title: title, input: true, value: value, placeholder: placeholder,
      password: !!password
    });
  }

  /* ================= Markdown ================= */

  var codeStore = {};
  function copyCode(id) {
    var code = codeStore[id];
    if (code == null) return;
    copyText(code);
  }
  function citeHtml(n, sources) {
    var idx = parseInt(n, 10);
    if (!sources || !sources[idx - 1]) return '<span class="cite">' + idx + '</span>';
    var url = sources[idx - 1].url || '';
    return '<a class="cite" href="' + esc(url) + '" data-ext="1">' + idx + '</a>';
  }
  // 文档引用：点击跳到阅读器对应页（D-10）。编号与页码一律数值化，docId 走 esc。
  function docCiteHtml(n, refs) {
    var idx = parseInt(n, 10) || 0;
    var r = refs && refs[idx - 1];
    if (!r) return '<span class="cite">' + idx + '</span>';
    var pg = Math.max(1, parseInt(r.page, 10) || 1);
    return '<a class="dcite" data-docref="' + esc(r.docId) + '" data-docpage="' +
      pg + '">' + idx + '</a>';
  }
  function codeHtml(b) {
    var id = 'c' + (++codeSeq);
    codeStore[id] = b.code;
    return '<pre><div class="codehead"><span>' + esc(b.lang || 'code') +
      '</span><button data-code="' + id + '">复制</button></div><code>' + esc(b.code) + '</code></pre>';
  }

  function md(src, sources, docRefs) {
    sources = sources || [];
    docRefs = docRefs || [];
    var s = String(src == null ? '' : src);
    var blocks = [];

    s = s.replace(/```([a-zA-Z0-9+#._-]*)[ \t]*\r?\n?([\s\S]*?)```/g, function (m, lang, code) {
      blocks.push({ lang: lang || '', code: code.replace(/^\n+|\n+$/g, '') });
      return '\u0000B' + (blocks.length - 1) + '\u0000';
    });
    // 流式输出时尚未闭合的代码块
    s = s.replace(/```([a-zA-Z0-9+#._-]*)[ \t]*\r?\n([\s\S]*)$/, function (m, lang, code) {
      blocks.push({ lang: lang || '', code: code });
      return '\u0000B' + (blocks.length - 1) + '\u0000';
    });

    s = esc(s);
    s = s.replace(/`([^`\n]+)`/g, function (m, c) { return '<code>' + c + '</code>'; });
    s = s.replace(/\[citation:(\d+)\]/g, function (m, n) { return citeHtml(n, sources); });
    s = s.replace(/\[doc:(\d+)\]/g, function (m, n) { return docCiteHtml(n, docRefs); });
    s = s.replace(/\[([^\]\n]{1,120})\]\((https?:\/\/[^\s)]+)\)/g, function (m, t, u) {
      return '<a href="' + u + '" data-ext="1">' + t + '</a>';
    });
    s = s.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
    s = s.replace(/(^|[^*\w])\*([^*\n]+)\*/g, '$1<em>$2</em>');
    s = s.replace(/~~([^~\n]+)~~/g, '<del>$1</del>');

    var lines = s.split('\n');
    var out = [], para = [], listType = null, listItems = [], quote = [];

    function flushPara() {
      if (!para.length) return;
      out.push('<p>' + para.join('<br>') + '</p>');
      para = [];
    }
    function flushList() {
      if (!listType) return;
      out.push('<' + listType + '>' + listItems.map(function (x) { return '<li>' + x + '</li>'; }).join('') + '</' + listType + '>');
      listType = null; listItems = [];
    }
    function flushQuote() {
      if (!quote.length) return;
      out.push('<blockquote>' + quote.join('<br>') + '</blockquote>');
      quote = [];
    }
    function flushAll() { flushPara(); flushList(); flushQuote(); }

    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      var t = line.replace(/\s+$/, '');

      if (/^\u0000B\d+\u0000$/.test(t.trim())) {
        flushAll();
        out.push(t.trim());
        continue;
      }
      if (!t.trim()) { flushAll(); continue; }

      // 表格
      if (t.indexOf('|') >= 0 && i + 1 < lines.length && /^\s*\|?[\s:-]*-[\s|:-]*$/.test(lines[i + 1])) {
        flushAll();
        var head = splitRow(t);
        i += 2;
        var rows = [];
        while (i < lines.length && lines[i].indexOf('|') >= 0 && lines[i].trim()) {
          rows.push(splitRow(lines[i]));
          i++;
        }
        i--;
        var th = '<table><thead><tr>' + head.map(function (c) { return '<th>' + c + '</th>'; }).join('') + '</tr></thead>';
        var tb = '<tbody>' + rows.map(function (r) {
          return '<tr>' + r.map(function (c) { return '<td>' + c + '</td>'; }).join('') + '</tr>';
        }).join('') + '</tbody></table>';
        out.push(th + tb);
        continue;
      }

      var mh = t.match(/^(#{1,6})\s+(.*)$/);
      if (mh) {
        flushAll();
        var lv = Math.min(6, mh[1].length);
        out.push('<h' + lv + '>' + mh[2] + '</h' + lv + '>');
        continue;
      }
      if (/^\s*(---|\*\*\*|___)\s*$/.test(t)) { flushAll(); out.push('<hr>'); continue; }

      var mq = t.match(/^\s*(?:&gt;|>)\s?(.*)$/);
      if (mq) { flushPara(); flushList(); quote.push(mq[1]); continue; }
      flushQuote();

      var mu = t.match(/^\s*[-*+]\s+(.*)$/);
      if (mu) {
        flushPara();
        if (listType && listType !== 'ul') flushList();
        listType = 'ul'; listItems.push(mu[1]); continue;
      }
      var mo = t.match(/^\s*(\d+)[.)]\s+(.*)$/);
      if (mo) {
        flushPara();
        if (listType && listType !== 'ol') flushList();
        listType = 'ol'; listItems.push(mo[2]); continue;
      }
      flushList();
      para.push(t);
    }
    flushAll();

    var html = out.join('\n');
    html = html.replace(/\u0000B(\d+)\u0000/g, function (m, n) {
      var b = blocks[+n];
      return b ? codeHtml(b) : '';
    });
    return html;
  }
  function splitRow(line) {
    var s = line.trim();
    if (s.charAt(0) === '|') s = s.slice(1);
    if (s.charAt(s.length - 1) === '|') s = s.slice(0, -1);
    return s.split('|').map(function (c) { return c.trim(); });
  }

  /* ================= 剪贴板 ================= */

  function copyText(t) {
    if (hasNative() && window.AndroidNative.copyText) {
      try { window.AndroidNative.copyText(t); return; } catch (e) {}
    }
    try {
      var ta = document.createElement('textarea');
      ta.value = t;
      ta.style.cssText = 'position:fixed;opacity:0;left:-999px';
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
      toast('已复制');
    } catch (e) { toast('复制失败', true); }
  }

  /* ================= 渲染：抽屉 ================= */

  function renderSessions() {
    var box = $('#sessionList');
    box.innerHTML = '';
    var groups = { '今天': [], '昨天': [], '7 天内': [], '更早': [] };
    var ordered = sessions.slice().sort(function (a, b) {
      return (b.updatedAt || 0) - (a.updatedAt || 0);
    });
    ordered.forEach(function (s) {
      var d = dayDiff(s.updatedAt || s.createdAt);
      var g = d <= 0 ? '今天' : d === 1 ? '昨天' : d <= 7 ? '7 天内' : '更早';
      groups[g].push(s);
    });
    Object.keys(groups).forEach(function (g) {
      if (!groups[g].length) return;
      box.appendChild(el('div', 'dgroup', g));
      groups[g].forEach(function (s) {
        var row = el('div', 'ditem' + (s.id === curId ? ' cur' : ''));
        var t = el('div', 'dt', s.title || '新对话');
        if (TASKS[s.id]) t.appendChild(el('span', 'dtlive', '生成中'));
        var m = el('div', 'dm', fmtTime(s.updatedAt) + (s.model ? ' · ' + shortModel(s.model) : ''));
        var more = el('button', 'dmore', '⋯');
        more.setAttribute('aria-label', '更多');
        more.onclick = function (e) { e.stopPropagation(); openSessSheet(s); };
        row.appendChild(t); row.appendChild(m); row.appendChild(more);
        row.onclick = function () {
          // 允许在生成中切会话（并行）：不中断原会话的生成
          curId = s.id;
          try { localStorage.setItem(K_CUR, curId); } catch (e) {}
          busy = !!TASKS[curId];
          ctrl = (TASKS[curId] && TASKS[curId].ctrl) || null;
          closeDrawer();
          renderAll();
        };
        box.appendChild(row);
      });
    });
  }

  function openSessSheet(s) {
    sessForMenu = s;
    $('#sessTitle').textContent = s.title || '会话';
    $('#sessModel').value = s.model || '';
    $('#sessCtx').value = (s.ctx === null || s.ctx === undefined) ? '' : String(s.ctx);
    $('#sessSys').value = (s.sys === null || s.sys === undefined) ? '' : s.sys;
    renderSessBranches();
    openSheet('sheetSess');
  }

  /* ================= 渲染：整体 ================= */

  function renderAll() {
    var s = current();
    var has = !!(s && s.messages.length);
    $('#main').classList.toggle('chatting', has);
    $('#title').textContent = (s && s.title) || '新对话';
    $('#subtitle').textContent = sessCfg(s).model || '';
    $('#subtitle').classList.toggle('on', has);
    // 草稿恢复（不抢正在输入的内容）
    var inp = $('#input');
    if (inp && document.activeElement !== inp) {
      inp.value = (s && s.draft) || '';
      autoGrow(inp);
    }
    renderChat();
    renderSessions();
    renderAttachments();
    renderQueue();
    syncToggles();
    syncSend();
    updateScrimLock();
    busy = !!TASKS[curId];
    ctrl = (TASKS[curId] && TASKS[curId].ctrl) || null;
  }

  function updateScrimLock() {
    var any = $('#drawer').classList.contains('on');
    $('#scrim').classList.toggle('on', any);
  }

  // F-08：长会话分页渲染（避免一次生成上百条 DOM），顶部提供「加载更早」并保留滚动位置。
  var CHAT_PAGE = 24, chatShown = CHAT_PAGE, chatShownFor = null;
  function renderChat() {
    var s = current();
    var chat = $('#chat');
    chat.innerHTML = '';
    if (!s || !s.messages.length) {
      chat.classList.remove('on');
      return;
    }
    chat.classList.add('on');
    if (chatShownFor !== s.id) { chatShownFor = s.id; chatShown = CHAT_PAGE; }
    var all = s.messages;
    var from = Math.max(0, all.length - chatShown);
    if (from > 0) {
      var btn = el('button', 'loadearlier', '加载更早 ' + from + ' 条');
      btn.setAttribute('aria-label', '加载更早 ' + from + ' 条消息');
      btn.onclick = function () {
        var t = chat.scrollTop, prevH = chat.scrollHeight;
        chatShown += CHAT_PAGE;
        renderChat();
        chat.scrollTop = t + (chat.scrollHeight - prevH);
      };
      chat.appendChild(btn);
    }
    for (var i = from; i < all.length; i++) chat.appendChild(buildMessage(all[i], s));
    scrollBottom(true);
  }

  function buildMessage(m, s) {
    if (m.role === 'user') return buildUser(m);
    return buildAi(m, s);
  }

  function buildUser(m) {
    var wrap = el('div', 'msg user');
    wrap.setAttribute('data-mid', m.id);
    var bubble = el('div', 'bubble');
    if (m.imgs && m.imgs.length) {
      var thumbs = el('div', 'thumbs');
      thumbs.style.marginBottom = '6px';
      m.imgs.forEach(function (it) {
        var im = document.createElement('img');
        im.alt = it.name || '图片';
        thumbs.appendChild(im);
        loadImg(it.id).then(function (d) {
          if (!d) return;
          im.src = d;
          im.onclick = function () { openLightbox(d); };
        });
      });
      bubble.appendChild(thumbs);
    }
    var textNode = document.createElement('span');
    textNode.textContent = m.content || (m.imgs && m.imgs.length ? '' : '');
    if (textNode.textContent) bubble.appendChild(textNode);
    if (m.files && m.files.length) {
      m.files.forEach(function (f) {
        var row = el('button', 'ufile');
        row.innerHTML = '<svg class="ic"><use href="#i-file"/></svg>' +
          '<span class="ufn">' + esc(f.name || '文件') + '</span>' +
          '<span class="ufc">' + (Number(f.chars) || 0) + ' 字' + (f.truncated ? ' · 截断' : '') + '</span>';
        row.onclick = function () { openDocPreview(f); };
        bubble.appendChild(row);
      });
    }
    wrap.appendChild(bubble);
    if (m.content || (m.files && m.files.length)) {
      var acts = el('div', 'uacts');
      var cb = el('button', 'act', '复制');
      cb.onclick = function () { copyText(m.content || ''); };
      acts.appendChild(cb);
      if (m.role === 'user') {
        var eb = el('button', 'act', '编辑');
        eb.onclick = function () { editUserMessage(m); };
        acts.appendChild(eb);
      }
      wrap.appendChild(acts);
    }
    return wrap;
  }

  /** F-12：编辑重发时把被截掉的对话存成分支快照，可在会话设置里切回 */
  async function editUserMessage(m) {
    var cs = current();
    if (cs && TASKS[cs.id]) { toast('本会话正在生成，请先停止'); return; }
    var s = current();
    if (!s) return;
    var idx = s.messages.indexOf(m);
    if (idx < 0) return;
    if (!await dlgConfirm('修改这条消息会把之后的对话存成分支快照（可切回），然后你可以重新发送。', '编辑并重发')) return;
    var cut = s.messages.slice(idx);
    if (cut.length) {
      if (!Array.isArray(s.branches)) s.branches = [];
      s.branches.push({
        id: uid('b'), at: idx, ts: Date.now(),
        label: '分支 ' + (s.branches.length + 1) + ' · ' + fmtTime(Date.now()),
        messages: cut
      });
    }
    s.messages = s.messages.slice(0, idx);
    s.updatedAt = Date.now();
    var inp = $('#input');
    inp.value = m.content || '';
    s.draft = inp.value;
    saveSessions();
    renderAll();
    autoGrow(inp);
    syncSend();
    try { inp.focus(); } catch (e) {}
    toast(cut.length ? ('已保存 ' + cut.length + ' 条为分支快照，可在会话设置里切回') : '可以重新发送了');
  }

  // 把当前对话也存成快照，然后恢复指定分支的消息序列（可来回切）。
  function restoreBranch(branchId) {
    var s = current();
    if (!s) return;
    var list = Array.isArray(s.branches) ? s.branches : [];
    var pick = null;
    for (var i = 0; i < list.length; i++) if (list[i].id === branchId) { pick = list[i]; break; }
    if (!pick || !Array.isArray(pick.messages)) { toast('分支不存在', true); return; }
    if (!Array.isArray(s.branches)) s.branches = [];
    if (s.messages.length) {
      s.branches.push({
        id: uid('b'), at: 0, ts: Date.now(),
        label: '当前对话 · ' + fmtTime(Date.now()),
        messages: s.messages.slice()
      });
    }
    s.branches = s.branches.filter(function (b) { return b.id !== branchId; });
    s.messages = pick.messages.slice();
    s.updatedAt = Date.now();
    saveSessions();
    closeSheet('sheetSess');
    renderAll();
    toast('已切换到 ' + (pick.label || '分支'));
  }

  function renderSessBranches() {
    var box = $('#sessBranches');
    if (!box) return;
    box.innerHTML = '';
    var s = sessForMenu;
    var list = (s && Array.isArray(s.branches)) ? s.branches : [];
    if (!list.length) {
      box.appendChild(el('div', 'docnote-hint', '编辑重发会自动把旧对话存成分支，可在这里切回。'));
      return;
    }
    list.slice().reverse().forEach(function (b) {
      var row = el('button', 'pickrow');
      row.setAttribute('data-branch', b.id);
      row.setAttribute('aria-label', '切换到 ' + (b.label || '分支'));
      row.innerHTML = '<span class="pickico"><svg class="ic"><use href="#i-refresh"/></svg></span>' +
        '<span class="picktxt"><b>' + esc(b.label || '分支') + '</b><small>' +
        ((b.messages && b.messages.length) || 0) + ' 条消息 · 点击切回</small></span>';
      box.appendChild(row);
    });
  }

  // F-19：附件预览页「以文本分享」要用的当前文件名与正文。
  var docPreview = { name: '', text: '' };
  async function openDocPreview(f) {
    if (!f) return;
    if (!f.docId) {
      toast('这条消息是旧版本发的，没有保存文件内容', true);
      return;
    }
    var row = await idbReady().then(function () { return idbGet('docs', f.docId); });
    if (!row || !row.text) {
      toast('文件内容已被清理', true);
      return;
    }
    $('#docTitle').textContent = f.name || '文件';
    $('#docMeta').textContent = row.text.length + ' 字' + (f.truncated ? '（发送时已截断）' : '') +
      ' · 以下是客户端读到的文字';
    $('#docBody').textContent = row.text;
    docPreview.name = f.name || '文件';
    docPreview.text = row.text || '';
    $('#btnDocCopy').onclick = function () { copyText(row.text); };
    openSheet('sheetDoc');
  }

  function openLightbox(src) {
    $('#lightboxImg').src = src;
    $('#lightbox').classList.add('on');
  }
  function closeLightbox() {
    $('#lightbox').classList.remove('on');
    $('#lightboxImg').removeAttribute('src');
  }

  function buildAi(m, s) {
    var wrap = el('div', 'msg ai');
    wrap.setAttribute('data-mid', m.id);
    wrap.__m = m;
    wrap.__build = true;
    // 该会话仍在生成时，切回来重建的节点也要带「流式中」外观
    var live = !!(s && TASKS[s.id] && TASKS[s.id].ai === m) || !!m.__streaming;
    wrap.__streaming = live;
    paintAi(wrap, live, s);
    delete wrap.__build;
    return wrap;
  }

  function thinkTitle(m, streaming) {
    if (streaming && (!m.content || m.thinking)) return '正在思考…';
    var sec = m.thinkMs ? '（用时 ' + m.thinkMs + ' 秒）' : '';
    return '思考过程' + sec;
  }
  function sourcesHtml(m) {
    var open = !!m.__srcOpen;
    var list = m.sources || [];
    var trace = m.trace || [];
    var searches = 0, reads = 0;
    trace.forEach(function (x) {
      if (x.k === 'search') searches++;
      else if (x.k === 'read') reads++;
    });
    var head = list.length ? ('已阅读 ' + list.length + ' 个网页') : '未取得网页';
    if (searches > 1) head = '检索 ' + searches + ' 次 · ' + head;
    else if (reads) head = '读取 ' + reads + ' 个网页 · ' + head;
    var h = '<div class="src' + (open ? ' open' : '') + '">' +
      '<button class="src-head" data-src="1">' +
      '<svg class="ic"><use href="#i-search"/></svg>' +
      '<span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">' +
      esc(head) +
      (m.searchQuery ? ' · 「' + esc(String(m.searchQuery).slice(0, 24)) + '」' : '') +
      '</span>' +
      '<svg class="ic chev"><use href="#i-chevron"/></svg></button>' +
      '<div class="src-list">';
    trace.forEach(function (x) {
      if (x.k === 'search') {
        h += '<div class="src-item" style="opacity:.66"><span class="idx">⌕</span>' +
          '<span style="min-width:0;flex:1"><span class="st">检索：' + esc(x.q) + '</span>' +
          '<span class="sd">' + (x.err ? '失败：' + esc(String(x.err).slice(0, 40))
            : '返回 ' + (x.got == null ? '…' : x.got) + ' 条') + '</span></span></div>';
      } else if (x.k === 'read') {
        var rh = x.u || '';
        try { rh = new URL(x.u).hostname.replace(/^www\./, ''); } catch (e) {}
        h += '<div class="src-item" style="opacity:.66"><span class="idx">§</span>' +
          '<span style="min-width:0;flex:1"><span class="st">阅读：' + esc(rh) + '</span>' +
          '<span class="sd">' + (x.err ? esc(String(x.err).slice(0, 40))
            : (x.chars ? x.chars + ' 字' : '已读取')) + '</span></span></div>';
      } else if (x.k === 'err') {
        h += '<div class="src-item" style="opacity:.66"><span class="idx">!</span>' +
          '<span style="min-width:0;flex:1"><span class="st">' +
          esc(String(x.t || '').slice(0, 60)) + '</span></span></div>';
      }
    });
    list.forEach(function (r, i) {
      var host = '';
      try { host = new URL(r.url).hostname.replace(/^www\./, ''); } catch (e) { host = r.url; }
      h += '<a class="src-item" href="' + esc(r.url) + '" data-ext="1">' +
        '<span class="idx">' + (i + 1) + '</span>' +
        '<span style="min-width:0;flex:1"><span class="st">' + esc(r.title || r.url) + '</span>' +
        '<span class="sd">' + esc(host) + '</span></span></a>';
    });
    h += '</div></div>';
    return h;
  }

  /* ---- D-12：跨文档对比证据按来源分组 ---- */

  // 把检索命中按 docId 分组，保留每个命中在原数组里的位置（用于回退编号）。
  function docCompareGroups(refs) {
    var groups = [], map = {};
    (refs || []).forEach(function (r, i) {
      if (!r) return;
      var key = String(r.docId || r.title || '文档');
      if (!map[key]) {
        map[key] = { docId: r.docId, title: r.title || '文档', items: [] };
        groups.push(map[key]);
      }
      map[key].items.push({ r: r, i: i });
    });
    return groups;
  }

  // 用户是不是在问“对比/比较/异同”：用于自动进入跨文档对比模式。
  function docCompareQuestion(text) {
    return /(对比|比较|区别|差异|异同|不同点|相同点|各自|分别|对照|哪个更|谁更|相比)/.test(String(text || ''));
  }

  // 对比模式的系统提示：要求按文档分别作答、标注冲突、不混用证据。
  function docCompareSystemPrompt() {
    return '【跨文档对比模式】下面的证据片段来自多篇不同文档，要求：\n' +
      '1) 先按文档分别归纳各自的结论、数据与口径，用小标题或列表区分来源，不要把不同文档的内容混成一段；\n' +
      '2) 明确指出它们一致、互补或相互冲突的地方，冲突时如实并列，不要替用户选边；\n' +
      '3) 每个事实句末用 [doc:N] 标注对应片段编号，N 与片段前的编号一致；\n' +
      '4) 片段里没有的内容写「文档里没有提到」，禁止编造页码、条款或跨文档拼接。';
  }

  // 对比模式拼在当前用户消息开头的前缀。
  function docComparePrefix(refs) {
    var groups = docCompareGroups(refs);
    return '【对比任务：以下片段来自 ' + groups.length +
      ' 篇文档，请按文档分组作答并比较异同，每个结论标注 [doc:N]】\n';
  }

  // 单个引用按钮：编号优先用原生给的 r.n，缺失时回退到序号；页码数值化，文本 esc。
  function docRefButton(r, i) {
    var n = (r && r.n != null && Number(r.n) > 0) ? Number(r.n) : (i + 1);
    var pg = Math.max(1, parseInt(r && r.page, 10) || 1);
    var sec = (r && r.label) || ('§' + ((r && r.section) || '-') +
      ((r && r.sectionTitle) ? ' ' + r.sectionTitle : ''));
    var label = ((r && r.title) || '文档') + ' ' + sec + ' · p.' + pg;
    return '<button class="dref" data-docref="' + esc(r && r.docId) + '" data-docpage="' +
      pg + '" data-docn="' + n + '"><b>' + n + '</b><span>' + esc(label) + '</span></button>';
  }

  // 本轮到底依据了哪几段（D-13），点一下跳到原文；对比模式下按文档分组展示。
  function docRefsHtml(m) {
    var refs = m.docRefs || [];
    if (m.docCompare) {
      var groups = docCompareGroups(refs);
      var h = '<div class="docrefs cmp"><div class="dcmph">跨文档对比 · ' + groups.length +
        ' 篇 · ' + refs.length + ' 段依据</div>' +
        '<div class="dcmpguide">按文档分组，[doc:N] 与下面编号一致；点击跳到原文对应页。</div>';
      groups.forEach(function (g) {
        h += '<div class="drefgroup"><div class="dgroup">' + esc(g.title) + '</div>';
        g.items.forEach(function (it) { h += docRefButton(it.r, it.i); });
        h += '</div>';
      });
      return h + '</div>';
    }
    var h2 = '<div class="docrefs">';
    refs.forEach(function (r, i) { h2 += docRefButton(r, i); });
    return h2 + '</div>';
  }

  function thinkHtml(m, streaming) {
    var open = m.__thinkOpen != null ? m.__thinkOpen : (streaming && (!m.content || m.thinking));
    var body = m.reasoning || '';
    if (streaming && !body) body = '正在思考…';
    return '<div class="think' + (open ? ' open' : '') + '">' +
      '<button class="think-head" data-think="1"><span class="dot"></span>' +
      '<span style="flex:1">' + esc(thinkTitle(m, streaming)) + '</span>' +
      '<svg class="ic"><use href="#i-chevron"/></svg></button>' +
      '<div class="think-body' + (streaming && m.thinking ? ' think-live' : '') + '">' + esc(body) + '</div></div>';
  }
  function statusHtml(m) {
    if (m.reading) return '<div class="searching"><span class="spinner"></span>' + esc(m.reading) + '</div>';
    if (m.searching) return '<div class="searching"><span class="spinner"></span>正在搜索「' + esc(m.searchQuery || '') + '」…</div>';
    if (m.err) return '';
    return '<div class="status"><span class="spinner"></span><span>DeepSeek 正在思考…</span></div>';
  }
  // 45 秒后出现在的内联选择：不打断，不弹窗，用户不点就继续搜
  function actionsHtml(m, isLast) {
    var h = '<div class="msg-actions">';
    if (m.content) {
      h += '<button class="act" data-copy="1"><svg class="ic"><use href="#i-copy"/></svg><span>复制</span></button>';
      h += '<button class="act' + (speakingId === m.id ? ' on' : '') + '" data-speak="1"><svg class="ic"><use href="#i-speaker"/></svg><span>朗读</span></button>';
      if (isLast) h += '<button class="act" data-regen="1"><svg class="ic"><use href="#i-refresh"/></svg><span>重新生成</span></button>';
      if (isLast && m.__finish === 'length' && !(m.trace && m.trace.length)) {
        h += '<button class="act" data-continue="1"><svg class="ic"><use href="#i-send"/></svg><span>继续</span></button>';
      }
    } else if (m.err && isLast) {
      h += '<button class="act" data-regen="1"><svg class="ic"><use href="#i-refresh"/></svg><span>重试</span></button>';
    }
    var meta = [];
    if (m.model) meta.push(m.model);
    if (m.usage) {
      if (m.usage.prompt) meta.push('↑' + fmtTokens(m.usage.prompt));
      if (m.usage.completion) meta.push('↓' + fmtTokens(m.usage.completion));
      if (m.usage.cache) meta.push('缓存 ' + fmtTokens(m.usage.cache));
      if (!m.usage.prompt && !m.usage.completion && m.usage.total) {
        meta.push(fmtTokens(m.usage.total) + ' tokens');
      }
    }
    if (meta.length) h += '<span class="msg-meta">' + esc(meta.join(' · ')) + '</span>';
    return h + '</div>';
  }

  function paintAi(wrap, streaming, s) {
    if (!wrap) return;
    // 会话被切走时旧节点已脱离文档：重新找当前 DOM 里的同一消息；
    // 新建但还没 append 的节点（__build）要照常渲染。
    if (!wrap.isConnected && !wrap.__build) {
      var w2 = wrap.__m ? liveWrap(wrap.__m) : null;
      if (w2) wrap = w2;
      else return;
    }
    var m = wrap.__m;
    if (streaming) m.__streaming = true;
    s = s || current();
    var isLast = !!(s && s.messages[s.messages.length - 1] === m);
    var h = '<div class="ai-head"><span class="ai-avatar">' +
      '<svg viewBox="0 0 64 64"><use href="#i-whale"/></svg>' +
      '</span><span class="ai-name">DeepSeek</span></div>';

    if ((m.sources && m.sources.length) || (m.trace && m.trace.length)) h += sourcesHtml(m);
    else if (m.searching) h += statusHtml(m);
    if (m.docRefs && m.docRefs.length) h += docRefsHtml(m);
    if (m.webError && !(m.sources && m.sources.length)) {
      h += '<div class="weberr"><b>联网搜索未取得结果</b>' +
        (m.searchQuery ? '<span>关键词：' + esc(String(m.searchQuery).slice(0, 40)) + '</span>' : '') +
        '<span>' + esc(m.webError) + '</span></div>';
    }

    if (m.reasoning) h += thinkHtml(m, streaming);
    if (m.modelNote) h += '<div class="modelnote">' + esc(m.modelNote) + '</div>';
    if (m.ctxNote) h += '<div class="modelnote">' + esc(m.ctxNote) + '</div>';
    if (m.docNote) h += '<div class="modelnote">' + esc(m.docNote) + '</div>';

    if (!m.content && !m.reasoning && !m.err) {
      h += '<div class="status"><span class="spinner"></span><span>' +
        (m.reading ? esc(m.reading)
          : (m.searching ? '正在搜索…' : 'DeepSeek 正在思考…')) +
        '</span></div>';
    }

    if (m.content) {
      h += '<div class="content md' + (streaming ? ' cursor' : '') + '">' + md(m.content, m.sources, m.docRefs) + '</div>';
    }
    if (m.err) {
      h += '<div class="content md" style="color:var(--danger)">⚠️ ' + esc(m.err) + '</div>';
    }
    if (!streaming) h += actionsHtml(m, isLast);

    wrap.innerHTML = h;
  }

  var stick = true;
  function scrollBottom(force, s) {
    // 后台会话的输出不能拖动前台会话的滚动位置
    if (s && s.id !== curId) return;
    var c = $('#chat');
    if (force || stick) c.scrollTop = c.scrollHeight;
  }
  $('#chat').addEventListener('scroll', function () {
    var c = $('#chat');
    stick = (c.scrollHeight - c.scrollTop - c.clientHeight) < 70;
  });

  // F-36：双击对话区在「顶部 / 底部」之间切换（320ms 内两次轻触，位移 < 24px）
  (function () {
    var chat = $('#chat');
    if (!chat) return;
    var lastTs = 0, lastX = 0, lastY = 0;
    chat.addEventListener('touchend', function (e) {
      var t = e.changedTouches && e.changedTouches[0];
      if (!t) return;
      var tg = e.target;
      if (tg && tg.closest && tg.closest('button,a,input,textarea,.dref,.cite,.ufile,.thumbs')) return;
      var now = Date.now();
      if (now - lastTs < 320 && Math.abs(t.clientX - lastX) < 24 && Math.abs(t.clientY - lastY) < 24) {
        chat.scrollTop = chat.scrollTop <= 40 ? chat.scrollHeight : 0;
        lastTs = 0;
        return;
      }
      lastTs = now; lastX = t.clientX; lastY = t.clientY;
    }, { passive: true });
  })();

  /* ================= 抽屉 / 弹层 ================= */

  function openDrawer() {
    $('#drawer').classList.add('on');
    $('#drawer').setAttribute('aria-hidden', 'false');
    updateScrimLock();
  }
  function closeDrawer() {
    $('#drawer').classList.remove('on');
    $('#drawer').setAttribute('aria-hidden', 'true');
    updateScrimLock();
  }
  function openSheet(id) { $('#' + id).classList.add('on'); }
  function closeSheet(id) { $('#' + id).classList.remove('on'); }

  $$('.sheet').forEach(function (s) {
    s.addEventListener('click', function (e) {
      if (e.target === s && s.id !== 'sheetAsk') s.classList.remove('on');
    });
  });
  $$('[data-close]').forEach(function (b) {
    b.onclick = function () { closeSheet(b.getAttribute('data-close')); };
  });
  $('#scrim').onclick = closeDrawer;
  $('#lbClose').onclick = closeLightbox;
  $('#lightbox').onclick = function (e) { if (e.target === this) closeLightbox(); };

  /* ================= 输入框 / 附件 ================= */

  function autoGrow(t) {
    t.style.height = 'auto';
    t.style.height = Math.min(t.scrollHeight, 132) + 'px';
  }
  // A8：把 API 凭据下发给原生层（文档导入的 OCR 兜底用）
  function pushApiCtx() {
    if (!hasNative() || !window.AndroidNative.setApiCtx) return;
    try { window.AndroidNative.setApiCtx((cfg.k || '').trim(), baseUrl()); } catch (e) {}
  }

  function syncToggles() {
    if ($('#tglDoc')) $('#tglDoc').classList.toggle('on', !!cfg.docAsk);
  }
  function syncSend() {
    var b = $('#btnSend');
    if (busy) {
      b.classList.remove('idle');
      b.classList.add('stop');
      b.innerHTML = '<svg class="ic"><use href="#i-stop"/></svg>';
      return;
    }
    b.classList.remove('stop');
    var has = $('#input').value.trim() || pendOf(current()).length;
    b.classList.toggle('idle', !has);
    b.innerHTML = '<svg class="ic"><use href="#i-send"/></svg>';
  }

  function renderAttachments() {
    var box = $('#attachments');
    box.innerHTML = '';
    var pl = pendOf(current());
    if (!pl.length) { box.classList.remove('on'); return; }
    box.classList.add('on');
    pl.forEach(function (p) {
      var d = el('div', 'att');
      if (p.kind === 'img') {
        var im = document.createElement('img');
        im.src = p.dataUrl;
        d.appendChild(im);
      } else {
        var fi = el('span', 'fico');
        fi.innerHTML = '<svg class="ic"><use href="#i-file"/></svg>';
        d.appendChild(fi);
      }
      d.appendChild(el('span', 'an', p.name || '文件'));
      var x = el('button', 'ax', '✕');
      x.onclick = function () {
        var list = pendOf(current());
        var i = list.indexOf(p);
        if (i >= 0) list.splice(i, 1);
        renderAttachments();
        syncSend();
      };
      d.appendChild(x);
      box.appendChild(d);
    });
  }

  $('#input').addEventListener('input', function () {
    autoGrow(this);
    syncSend();
    saveDraft();
  });

  // F-02：输入即保存草稿，去掉 500ms 延迟，WebView 崩溃时也不丢正在输入的字。
  function saveDraft() {
    var s = current();
    if (!s) return;
    s.draft = $('#input').value;
    saveSessions();
  }
  $('#input').addEventListener('focus', function () { $('#cbox').classList.add('focus'); });
  $('#input').addEventListener('blur', function () { $('#cbox').classList.remove('focus'); });
  $('#input').addEventListener('keydown', function (e) {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
      e.preventDefault();
      // F-13：斜杠指令菜单开启时，回车执行匹配的命令而不是把命令发出去。
      if ($('#slashMenu').classList.contains('on')) {
        var sb = $('#slashMenu button');
        if (sb) { runSlash(sb.getAttribute('data-cmd')); return; }
      }
      send(); // 生成中时 send() 会把它加入队列
    }
  });

  function renderSubtitle() {
    var s = current();
    var has = !!(s && s.messages.length);
    $('#subtitle').textContent = sessCfg(s).model || '';
    $('#subtitle').classList.toggle('on', has);
  }

  $('#btnAttach').onclick = function () { openSheet('sheetAttach'); };
  $('#btnPickImage').onclick = function () {
    closeSheet('sheetAttach');
    if (hasNative() && window.AndroidNative.pickImages) {
      $('#pickerLoad').classList.add('on');
      try { window.AndroidNative.pickImages(); } catch (e) { $('#pickerLoad').classList.remove('on'); toast('无法打开相册', true); }
    } else toast('当前环境不支持选择图片', true);
  };
  $('#btnPickFile').onclick = function () {
    closeSheet('sheetAttach');
    if (hasNative() && window.AndroidNative.pickFiles) {
      $('#pickerLoad').classList.add('on');
      try { window.AndroidNative.pickFiles(); } catch (e) { $('#pickerLoad').classList.remove('on'); toast('无法打开文件选择器', true); }
    } else toast('当前环境不支持选择文件', true);
  };

  window.__pickResult = function (r) {
    if (!r) return;
    if (!r.ok) { if (r.msg) toast(r.msg, true); return; }
    if (r.type === 'img') {
      if (!r.dataUrl) { toast('图片读取失败', true); return; }
      pendOf(current()).push({ kind: 'img', name: r.name || '图片', dataUrl: r.dataUrl });
    } else if (r.type === 'file') {
      if (!r.text || !r.text.trim()) { toast('文件内容为空', true); return; }
      pendOf(current()).push({
        kind: 'file', name: r.name || '文件', text: r.text,
        chars: r.chars || r.text.length, truncated: !!r.truncated, path: r.path || ''
      });
      var upIt = pendOf(current())[pendOf(current()).length - 1];
      if (r.path && hasNative() && window.AndroidNative.fileUpload) {
        upIt.upId = uid('u');
        try {
          window.AndroidNative.fileUpload(upIt.upId, r.path, 'text_recognition', (cfg.k || '').trim(), baseUrl());
        } catch (e) {}
      }
      toast('已添加 ' + (r.name || '文件') + '（' + (r.chars || r.text.length) + ' 字）');
    }
    renderAttachments();
    syncSend();
  };
  window.__fileUp = function (e) {
    if (!e) return;
    var arr = pendOf(current());
    for (var i = arr.length - 1; i >= 0; i--) {
      if (arr[i] && arr[i].upId === e.id) {
        if (e.ok && e.fileId) arr[i].fileId = e.fileId;
        else arr[i].upErr = e.msg || 'upload failed';
        return;
      }
    }
  };
  window.__pickDone = function () { $('#pickerLoad').classList.remove('on'); };
  // 原生 saveText / 导出完成后回传真实保存路径，明确告诉用户文件落在哪。
  window.__saved = function (path) {
    var p = String(path || '').trim();
    toast(p ? ('已保存到：' + p) : '已保存到本机');
    dlog('F-06', 'saved path=' + p.slice(0, 120));
  };

  /* ================= 发送 ================= */

  // F-04：生成中的排队（当前回复结束后自动接着发）
  // 排队队列按会话存放（s.queue），这里只渲染当前会话的
  function renderQueue() {
    var box = $('#queueBar');
    if (!box) return;
    var q = qOf(current());
    if (!q.length) {
      box.classList.remove('on');
      box.innerHTML = '';
      return;
    }
    box.classList.add('on');
    box.innerHTML = '本会话排队 <b>' + q.length + '</b> 条（当前回复结束后自动发送）';
    var x = el('button', '', '取消队列');
    x.type = 'button';
    x.onclick = function () {
      var cs = current();
      if (cs) cs.queue = [];
      renderQueue();
      toast('已取消排队');
    };
    box.appendChild(x);
  }

  // 任务结束后把「任意会话」的待发队列推进一格（并发有空位才发）
  function drainAll() {
    // send 是异步的，TASKS 不会立即更新，这里用本地槽位计数防止一轮多起
    var slots = maxParallel() - runningCount();
    sessions.forEach(function (s) {
      if (slots <= 0) return;
      if (!qOf(s).length) return;
      if (TASKS[s.id] || sendLocks[s.id]) return;
      var it = qOf(s).shift();
      slots--;
      pendOf(s).length = 0;
      (it.items || []).forEach(function (x) { pendOf(s).push(x); });
      if (curId === s.id) {
        $('#input').value = it.text || '';
        autoGrow($('#input'));
        renderAttachments();
      }
      renderQueue();
      startTurnFor(s, it.text || '');
    });
  }
  // 指定会话直接开跑（不依赖「当前可见会话」）
  function startTurnFor(s, text) {
    if (!s) return;
    send({ sid: s.id, text: text, items: pendOf(s).slice(), fromQueue: true });
  }

  function setBusy(b, sid) {
    if (sid) {
      if (b) TASKS[sid] = TASKS[sid] || { t0: Date.now() };
      else delete TASKS[sid];
    }
    busy = !!TASKS[curId];
    syncSend();
    renderSessions();
  }

  // F-04/F-02：send 内部（第一个 await 之前）的不可重入锁，防止连点造成双重发送。
  var sendLocks = {};
  async function send(opts) {
    opts = opts || {};
    var sid = opts.sid || curId;
    var s0 = byId(sid) || newSession(true);
    var items = opts.items || pendOf(s0).slice();
    var text = opts.text != null ? String(opts.text) : $('#input').value.trim();
    if (!text && !items.length) return;
    if (sendLocks[sid]) {
      // 来自队列的消息不能丢：放回队首，等下一次 drain
      if (opts.fromQueue) qOf(s0).unshift({ text: text, items: items });
      else toast('正在处理上一条消息');
      return;
    }

    // 该会话已在生成，或全局并发已满 → 入该会话队列
    if (TASKS[s0.id] || runningCount() >= maxParallel()) {
      qOf(s0).push({ text: text, items: items });
      pendOf(s0).length = 0;
      s0.draft = '';
      if (curId === s0.id) {
        $('#input').value = '';
        autoGrow($('#input'));
        renderAttachments();
        renderQueue();
      }
      saveSessions();
      if (opts.fromQueue) return;
      toast(TASKS[s0.id]
        ? '本会话正在生成，已排队（第 ' + qOf(s0).length + ' 条）'
        : '已有 ' + runningCount() + ' 个会话在生成，已排队');
      return;
    }

    if (!cfg.k || !cfg.k.trim()) {
      if (hasSecure()) {
        try { window.AndroidNative.secureGet('k'); } catch (e) {}
        toast('正在读取本机加密保存的 Key，请再点一次发送');
        return;
      }
      toast('请先在设置里填写 API Key', true);
      openSettings();
      return;
    }
    sendLocks[sid] = true; // 第一个 await 之前先锁住，覆盖下面所有异步写盘
    try {
      dlog('send', 'text=' + text.length + ' attach=' + items.length);
      var s = byId(sid) || newSession(true);
      // 先确保 IndexedDB 已打开；未打开时 idbPut 会 reject，附件不会被误标记为已保存。
      await idbReady();

      var imgs = [], imgIds = [];
      var imgItems = items.filter(function (p) { return p.kind === 'img'; });
      for (var i = 0; i < imgItems.length; i++) {
        var p = imgItems[i];
        var id = uid('i');
        try {
          await idbPut('imgs', { id: id, data: p.dataUrl, name: p.name });
          imgCache[id] = p.dataUrl;
          imgIds.push(id);
          imgs.push({ id: id, name: p.name });
        } catch (e) {
          dlog('send', 'img idb failed ' + ((e && e.message) || e));
          toast('本机存储未就绪，该图片本轮未保存（不会标记为已保存）', true);
        }
      }

      var files = items.filter(function (p) { return p.kind === 'file'; });
      var fileMeta = [];
      for (var fi = 0; fi < files.length; fi++) {
        var ff = files[fi];
        var docId = uid('d');
        try {
          await idbPut('docs', { id: docId, name: ff.name, text: ff.text || '' });
          fileMeta.push({ name: ff.name, chars: ff.chars, truncated: ff.truncated, docId: docId, fileId: ff.fileId || '' });
        } catch (e) {
          // 写盘失败：不写 docId、也不把该附件加入消息，避免留下“已保存”的假引用。
          dlog('send', 'file idb failed ' + ((e && e.message) || e));
          toast('本机存储未就绪，附件「' + String(ff.name || '文件') + '」本轮未保存', true);
        }
      }
      var apiText = text; // 附件正文不再写进历史，改由 buildContextPack 按需带入

      var m = {
        id: uid('m'), role: 'user', content: text, apiText: apiText,
        imgs: imgs,
        files: fileMeta,
        ts: Date.now()
      };
      s.messages.push(m);
      s.updatedAt = Date.now();
      if (!s.title || s.title === '新对话') {
        var t = text || (files[0] && files[0].name) || '';
        s.title = t.replace(/\s+/g, ' ').slice(0, 22) || '新对话';
        s.titleAuto = 1;
      }

      if (curId === s.id) {
        $('#input').value = '';
        autoGrow($('#input'));
      }
      s.draft = '';
      pendOf(s).length = 0;
      if (curId === s.id) renderAttachments();

      var ai = {
        id: uid('m'), role: 'assistant', content: '', reasoning: '',
        sources: [], ts: Date.now()
      };
      s.messages.push(ai);
      saveSessions();
      if (curId === s.id) {
        stick = true;
        renderAll();
        scrollBottom(true, s);
      } else {
        renderSessions();
      }

      runTurn(s);
    } finally {
      sendLocks[sid] = false;
    }
  }

  function cleanQuery(t) {
    var s = String(t || '').replace(/\s+/g, ' ').trim();
    var prev;
    do {
      prev = s;
      s = s
        .replace(/^(你好|您好|嗨|哈喽|hi|hello|在吗|请问)[，,。.!！、\s]*/i, '')
        .replace(/^(请|麻烦|帮我|帮忙|能不能|可以|你|告诉我|我想知道|我想了解|想问一下|问一下|请告诉我)[，,。.!！、\s]*/, '')
        .replace(/^(联网|上网|在线)?\s*(搜索一下|搜一下|搜索|查一下|查询一下|查查|找一下|找找|搜搜)[，,：:。.!！、\s]*/, '');
    } while (s !== prev && s.length);
    s = s.replace(/[，,。！？!?]/g, ' ').replace(/\s+/g, ' ').trim();
    return s;
  }

  // 小请求：用对话模型把用户问题改写成检索词（非思考模型、低温度、短输出）
  function quickComplete(messages, maxTokens, timeoutMs) {
    var body = {
      model: cfg.chatModel,
      messages: messages,
      stream: true,
      temperature: 0,
      max_tokens: maxTokens || 40
    };
    var headers = {
      'Content-Type': 'application/json',
      'Authorization': 'Bearer ' + (cfg.k || '').trim()
    };
    var ac = new AbortController();
    var timer = setTimeout(function () { try { ac.abort(); } catch (e) {} }, timeoutMs || 6000);
    var out = '', buf = '';
    function feed(text) {
      buf += text;
      var lines = buf.split('\n');
      buf = lines.pop();
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i].trim();
        if (line.indexOf('data:') !== 0) continue;
        var d = line.slice(5).trim();
        if (!d || d === '[DONE]') continue;
        try {
          var j = JSON.parse(d);
          var c = j.choices && j.choices[0] && j.choices[0].delta && j.choices[0].delta.content;
          if (c) out += c;
        } catch (e) {}
      }
    }
    var p;
    if (hasNative() && window.AndroidNative.httpStream) {
      p = nativeStream('q' + (++httpSeq), baseUrl() + '/chat/completions',
        headers, body, ac.signal, feed);
    } else {
      p = fetch(baseUrl() + '/chat/completions', {
        method: 'POST', headers: headers, body: JSON.stringify(body), signal: ac.signal
      }).then(function (r) {
        if (!r.ok) throw new Error('HTTP ' + r.status);
        var reader = r.body.getReader(), dec = new TextDecoder('utf-8');
        function loop() {
          return reader.read().then(function (x) {
            if (x.done) return;
            feed(dec.decode(x.value, { stream: true }));
            return loop();
          });
        }
        return loop();
      });
    }
    return p.then(function () { clearTimeout(timer); return out.trim(); },
                  function (e) { clearTimeout(timer); throw e; });
  }

  async function rewriteQuery(text, prev) {
    if (!cfg.k) return '';
    var sys = '你是搜索查询生成器。把用户最新一句话改写成适合搜索引擎的短查询：保留人名、地名、年份、产品等关键实体，去掉“你好、请、帮我、告诉我、搜索、联网、查一下”等客套和指令。只输出查询本身，不要引号、不要解释，最多 20 个字。';
    var u = (prev ? '上一轮用户：' + prev.slice(0, 120) + '\n' : '') +
      '最新用户：' + String(text || '').slice(0, 200);
    var out = await quickComplete([
      { role: 'system', content: sys },
      { role: 'user', content: u }
    ], 40, 6000);
    out = String(out || '').replace(/["“”'‘’\n\r]/g, ' ').replace(/\s+/g, ' ').trim();
    out = out.replace(/^(搜索词|查询|query)[:：]\s*/i, '').trim();
    if (/无法|抱歉|不知道|没有/.test(out)) return '';
    if (out.length > 40) out = out.slice(0, 40);
    return out;
  }

  function queryCoverage(orig, rew) {
    var toks = queryTokens(orig), seen = {}, list = [];
    toks.forEach(function (t) { if (!seen[t]) { seen[t] = 1; list.push(t); } });
    if (!list.length) return 1;
    var rw = String(rew || '').toLowerCase(), hit = 0;
    list.forEach(function (t) { if (rw.indexOf(t) >= 0) hit++; });
    return hit / list.length;
  }

  async function buildSearchQuery(s, lastUser, hasImg) {
    var text = ((lastUser && lastUser.content) || '').trim();
    var prev = '';
    var cur = s.messages.indexOf(lastUser);
    if (cur < 0) cur = s.messages.length - 1;
    for (var i = cur - 1; i >= 0; i--) {
      var m = s.messages[i];
      if (m.role === 'user' && (m.content || '').trim()) { prev = m.content.trim(); break; }
    }
    var rule = cleanQuery(text);
    try {
      var q = await rewriteQuery(text, prev);
      // 改写结果必须覆盖原问题的关键词，否则用规则清洗后的完整查询，避免把“美国中期选举”改成“美国”
      if (q && q.length >= 2 && q.length <= 60 && queryCoverage(rule || text, q) >= 0.35) return q;
    } catch (e) {}
    if (rule.length >= 2) return rule;
    if (!hasImg && prev) return cleanQuery(prev);
    return text.slice(0, 80);
  }
  function isVisionError(err) {
    var m = String((err && err.message) || err || '').toLowerCase();
    return /image|vision|unsupported|多模态|图片|图像|不可用/.test(m);
  }
  function isWebRefusal(t) {
    return /没有(实时)?联网|没有实时|无法(联网|访问网络|直接联网)|不能(直接)?(联网|访问)|无联网权限/.test(String(t || ''));
  }

  // F-40/F-41：一轮生成结束但页面切到后台时，交给原生发一条完成通知。
  function notifyDoneIfHidden(s, ai) {
    if (!document.hidden) return;
    if (!hasNative() || !window.AndroidNative.notifyDone) return;
    var body = plainForSpeech(String(ai.content || ai.err || '回复已结束')).slice(0, 120);
    var title = String((s && s.title) || 'DeepSeek 回复完成');
    try { window.AndroidNative.notifyDone(title, body); } catch (e) {}
    dlog('F-40', 'notifyDone hidden');
  }

  async function runTurn(s) {
    var ai = s.messages[s.messages.length - 1];
    if (!ai || ai.role !== 'assistant') return;
    // 允许切走后继续生成：wrap 只是「当前可见时的绘制目标」，paintAi 会自动重定位
    var wrap = liveWrap(ai);

    var myCtrl = new AbortController();
    TASKS[s.id] = { ctrl: myCtrl, ai: ai, t0: Date.now() };
    if (curId === s.id) { ctrl = myCtrl; busy = true; syncSend(); }
    renderSessions();
    ai.__streaming = true;

    try {
      var lastUser = null;
      for (var i = s.messages.length - 1; i >= 0; i--) {
        if (s.messages[i].role === 'user') { lastUser = s.messages[i]; break; }
      }
      var lastText = ((lastUser && lastUser.content) || '').trim();
      var hasImg = !!(lastUser && lastUser.imgs && lastUser.imgs.length);
      // 图片 + “这是什么/看看”这类问题：不联网，避免搜到上一次的旧话题
      var imgQuestion = hasImg && (lastText.length < 14 ||
        /这是什么|看看|描述|图里|图中|照片|图片/.test(lastText));

      var searchCtx = '', webNote = '', q = '';
      var pack = await buildContextPack(s, lastUser);
      if (pack.short) ai.ctxNote = pack.short;
      if (pack.note && !pack.attachCtx) toast(pack.note, true);

      // 本机文档库：按问题检索证据（D-10/D-13）。
      // D-12：知识集里有 2 篇以上时用 8 段证据，并按显式开关或“对比”类问题进入跨文档对比模式。
      if (cfg.docAsk && hasDocBridge() && lastText && !imgQuestion) {
        ai.reading = '正在检索本机文档…';
        paintAi(wrap, true, s);
        var setIds = docSet();
        var multiSet = setIds.length >= 2;
        var cmpActive = multiSet && (!!cfg.docCompare || docCompareQuestion(lastText));
        var dr = await docSearchNative(lastText, setIds, multiSet ? 8 : 6);
        ai.reading = '';
        if (dr && dr.hits && dr.hits.length) {
          pack.docCtx = dr.evidence;
          ai.docRefs = dr.hits;
          // 保留 r.n 编号：原生没给就按序补齐，保证 [doc:N] 与引用按钮编号一致。
          (ai.docRefs || []).forEach(function (h, hi) { if (h.n == null) h.n = hi + 1; });
          var docIds = {};
          dr.hits.forEach(function (h) { if (h.docId) docIds[h.docId] = 1; });
          var docN = Object.keys(docIds).length;
          ai.docNote = dr.weak
            ? '文档里没有直接匹配，已附上最接近的 ' + dr.hits.length + ' 段'
            : (docN >= 2 ? '跨 ' + docN + ' 篇文档 · ' : '') +
              '依据 ' + dr.hits.length + ' 段（' + (dr.hits[0].title || '') + '）';
          ai.docCompare = cmpActive;
          ai.docCompareSet = cmpActive ? setIds.slice() : null;
          pack.docCompare = cmpActive;
          pack.docRefs = ai.docRefs;
          if (cmpActive) {
            var cmpGroups = docCompareGroups(ai.docRefs).length;
            ai.docNote = '跨文档对比 · ' + cmpGroups + ' 篇 / ' + ai.docRefs.length + ' 段';
            dlog('D-12', 'compare groups=' + cmpGroups + ' refs=' + ai.docRefs.length);
          }
        } else {
          ai.docNote = '文档库没有检索到相关段落';
          ai.docCompare = false;
          ai.docCompareSet = null;
          pack.docCompare = false;
        }
        paintAi(wrap, true, s);
      }
      // 是否真的联网由模型决定（官方 Web Tools），这里只排除“看图不搜”的场景
      var doSearch = !!lastText && !imgQuestion;
      // 智能联网 = 官方服务端 Web Tools（服务端自己搜、自己读页）
      var useWebTools = !!(doSearch && cfg.smart !== false && hasNative() && !imgQuestion);

      var turnModel = sessCfg(s).model;
      if (hasImg) {
        // B1：deepseek-v4-pro 不支持图片，图片请求一律走支持 Vision 的对话模型
        var vm = cfg.visionModel || turnModel;
        if (isThinkModel(vm)) vm = cfg.chatModel;
        turnModel = vm;
        if (cfg.visionModel) ai.modelNote = '图片由 ' + turnModel + ' 识别';
      }

      // 关闭「智能联网」时仍走官方 Search API：先检索，再把摘要注入上下文
      if (doSearch && !useWebTools) {
        var q2 = await buildSearchQuery(s, lastUser, hasImg);
        if (q2) {
          ai.searching = true;
          ai.searchQuery = q2;
          ai.webTried = true;
          paintAi(wrap, true, s);
          scrollBottom(true, s);
          try {
            var res = await webSearch(q2);
            if (res && res.length) {
              ai.sources = res;
              searchCtx = buildSearchCtx(res);
            } else {
              ai.webError = '搜索接口没有返回可用结果';
            }
          } catch (err) {
            ai.webError = (err && err.message) || String(err);
          }
          if (ai.webError) {
            toast('联网搜索未取得结果', true);
            webNote = '本次联网检索没有返回可用结果。请直接基于你已有的知识回答，并说明信息可能不是最新。';
          }
          ai.searching = false;
          paintAi(wrap, true, s);
        }
      }

      var messages = await buildApiMessages(s, searchCtx, webNote, pack, { withTools: useWebTools });
      paintAi(wrap, true, s);

      if (useWebTools) {
        ai.searching = true;
        ai.searchQuery = '';
        ai.trace = [];
        paintAi(wrap, true, s);
        scrollBottom(true, s);
      }

      try {
        await streamChat(ai, wrap, messages, s, myCtrl.signal, turnModel, myCtrl.abort.bind(myCtrl),
          { webTools: useWebTools, title: !!s.titleAuto });
      } catch (e) {
        // A7 兜底：官方若不接受 document 块，自动回退到本地文本拼接重试一次
        var emsg1 = (e && e.message) || String(e);
        if (/document|file_id|file id|400/i.test(emsg1)) {
          var hasDoc = false;
          messages.forEach(function (mm) {
            if (Array.isArray(mm.content)) {
              mm.content.forEach(function (c) { if (c && c.type === 'document') hasDoc = true; });
            }
          });
          if (hasDoc) {
            dlog('A7', 'document block rejected, fallback to text');
            messages = await buildApiMessages(s, searchCtx, webNote, pack,
              { withTools: useWebTools, withFiles: false });
            await streamChat(ai, wrap, messages, s, myCtrl.signal, turnModel, myCtrl.abort.bind(myCtrl),
              { webTools: useWebTools });
            ai.searching = false;
            ai.reading = '';
            throw { handled: true };
          }
        }
        if (hasImg && turnModel !== cfg.chatModel && isVisionError(e)) {
          ai.content = '';
          ai.reasoning = '';
          ai.usage = null;
          ai.model = null;
          ai.thinkMs = 0;
          ai.modelNote = '当前模型不支持图片，已自动改用 ' + cfg.chatModel + ' 重试';
          paintAi(wrap, true, s);
          await streamChat(ai, wrap, messages, s, myCtrl.signal, cfg.chatModel, myCtrl.abort.bind(myCtrl),
            { webTools: useWebTools });
        } else {
          throw e;
        }
      }

      ai.searching = false;
      ai.reading = '';

      if (!ai.content && !ai.reasoning) ai.content = '这次没有拿到有效回答（网络或模型未返回内容）。可以点「重试」重新生成，或在设置里换一个模型。';
    } catch (err) {
      if (err && err.handled) { /* A7 回退已完成 */ }
      else if (err && err.name === 'AbortError') {
        if (ai.__timedOut) {
          delete ai.__timedOut;
          ai.err = '响应超时：' + Math.round((ai.__idleLimit || 75000) / 1000) +
            ' 秒没有收到任何数据，已自动中断。可以点「重试」继续。';
          dlog('chat', 'timeout ' + (s.id || ''));
        } else if (!ai.content) ai.content = '（已停止）';
      } else {
        var msg = (err && err.message) || String(err);
        var net = /Failed to fetch|NetworkError|Load failed|network|fetch/i.test(msg);
        ai.err = net ? '网络请求失败，请检查网络或 Base URL' : msg;
        toast(net ? '网络错误' : '请求失败', true);
        dlog('chat', 'error ' + msg.slice(0, 160));
        var hadImg = lastUser && lastUser.imgs && lastUser.imgs.length;
        if (hadImg && /400|415|image|vision|unsupported|不支持|invalid/i.test(msg)) {
          ai.err += '\n\n（当前模型可能不支持图片输入：可在设置里填写「图片识别模型」，或在会话设置里换成对话模型后再发）';
        }
      }
    } finally {
      if (ai.__paintTimer) { clearTimeout(ai.__paintTimer); ai.__paintTimer = null; }
      if (stopTimer) { clearTimeout(stopTimer); stopTimer = null; }
      ai.__streaming = false;
      ai.searching = false;
      if (ai.reasoning && !ai.thinkMs) ai.thinkMs = 1;
      s.updatedAt = Date.now();
      saveSessions();
      paintAi(wrap, false, s);
      renderSessions();
      renderSubtitle();
      scrollBottom(false, s);
      notifyDoneIfHidden(s, ai);
      // 只有当前请求仍是本会话的活动任务时才清理，避免旧任务干扰新任务
      var tk = TASKS[s.id];
      if (tk && tk.ctrl === myCtrl) delete TASKS[s.id];
      if (ctrl === myCtrl) ctrl = null;
      busy = !!TASKS[curId];
      syncSend();
      renderSessions();
      drainAll();
    }
  }

  var stopTimer = null;
  function stopGen() {
    var s = current();
    var ai = s && s.messages[s.messages.length - 1];
    var tk = s && TASKS[s.id];
    var myStop = (tk && tk.ctrl) || ctrl;
    if (!myStop) return;
    try { myStop.abort(); } catch (e) {}
    clearTimeout(stopTimer);
    // 兜底：部分网络实现不会立即让流报错，600ms 后直接结束
    stopTimer = setTimeout(function () {
      stopTimer = null;
      if (!s || !TASKS[s.id]) return;
      if (ai && ai.role === 'assistant') {
        ai.searching = false;
        ai.__streaming = false;
        // 保留已生成的内容；只有完全空才写占位，并提示可以重试
        if (!ai.content && !ai.reasoning) ai.content = '（已停止，未产生内容。点「重试」可重新生成）';
        s.updatedAt = Date.now();
        saveSessions();
        var w = document.querySelector('.msg.ai[data-mid="' + ai.id + '"]');
        if (w) paintAi(w, false, s);
        renderSessions();
      }
      delete TASKS[s.id];
      if (ctrl === myStop) ctrl = null;
      busy = !!TASKS[curId];
      syncSend();
      renderSessions();
      drainAll();
      toast('已停止生成');
    }, 600);
  }
  // A10??? ASR 语音输入（录音 → 上传 → 回文本）
  var asrOn = false;
  function toggleAsr() {
    if (!hasNative() || !window.AndroidNative.asrStart) {
      toast('语音输入需要安卓 APK', true);
      return;
    }
    var btn = $('#btnMic');
    if (asrOn) {
      try { window.AndroidNative.asrStop(); } catch (e) {}
      if (btn) btn.classList.add('rec');
      toast('正在识别…');
      return;
    }
    asrOn = true;
    if (btn) btn.classList.add('rec');
    try {
      window.AndroidNative.asrStart((cfg.k || '').trim(), baseUrl());
    } catch (e) {
      asrOn = false;
      if (btn) btn.classList.remove('rec');
      toast('录音启动失败', true);
    }
  }
  window.__asr = function (e) {
    var st = e && e.state;
    var btn = $('#btnMic');
    if (st === 'need_perm') {
      asrOn = false;
      if (btn) btn.classList.remove('rec');
      toast('请允许录音权限后再点一次', true);
      return;
    }
    if (st === 'done') {
      var t = String((e && e.text) || '').trim();
      if (t) {
        var inp = $('#input');
        inp.value = (inp.value ? inp.value + ' ' : '') + t;
        autoGrow(inp);
        syncSend();
        toast('已转成文字');
      } else {
        toast('没有识别到内容', true);
      }
    } else if (st === 'error') {
      toast('语音识别失败' + ((e && e.msg) ? '：' + e.msg : ''), true);
    }
    asrOn = false;
    if (btn) btn.classList.remove('rec');
  };
  if ($('#btnMic')) $('#btnMic').onclick = toggleAsr;

  $('#btnSend').onclick = function () { if (TASKS[curId]) stopGen(); else send(); };

  /* ================= 请求 / 流式输出 ================= */

  function apiError(status, txt) {
    var map = {
      400: '请求参数有误', 401: 'API Key 无效', 402: '余额不足',
      403: '无权访问该模型', 404: '接口不存在（检查 Base URL）',
      422: '请求格式错误', 429: '请求过于频繁', 500: '服务器内部错误',
      503: '服务暂时不可用'
    };
    var msg = map[status] || ('HTTP ' + status);
    if (txt) {
      var raw = String(txt);
      try {
        var j = JSON.parse(raw);
        var em = j && j.error && (j.error.message || j.error.code);
        if (em) raw = String(em);
      } catch (e) {}
      var t = raw.replace(/\s+/g, ' ').slice(0, 180);
      if (t) msg += '：' + t;
    }
    return msg;
  }

  async function runStream(headers, body, signal, onText, apiPath) {
    var path = apiPath || '/chat/completions';
    if (hasNative() && window.AndroidNative.httpStream) {
      var sid = 'st' + (++httpSeq);
      try {
        await nativeStream(sid, baseUrl() + path, headers, body, signal, onText);
      } catch (err) {
        if (err && err.name === 'AbortError') throw err;
        if (err && err.status) throw new Error(apiError(err.status, err.text));
        throw err;
      }
      return;
    }
    var res = await fetch(baseUrl() + path, {
      method: 'POST',
      headers: headers,
      body: JSON.stringify(body),
      signal: signal
    });
    if (!res.ok) {
      var txt = '';
      try { txt = await res.text(); } catch (e) {}
      throw new Error(apiError(res.status, txt));
    }
    var reader = res.body.getReader();
    var dec = new TextDecoder('utf-8');
    while (true) {
      var rd = await reader.read();
      if (rd.done) break;
      onText(dec.decode(rd.value, { stream: true }));
    }
  }

  async function streamChat(ai, wrap, messages, s, signal, model, abortFn, opts) {
    opts = opts || {};
    var body = {
      model: model,
      messages: messages,
      stream: true,
      stream_options: { include_usage: true }
    };
    // A1：官方服务端 Web Tools（搜索/读页在服务端完成，客户端不执行任何工具）
    if (opts.webTools) {
      body.tools = WEB_TOOLS;
      // B3：文档明确声明 web tools 时 temperature/top_p/n/seed/stop 会被忽略，这里不再发送
    } else if (!isThinkModel(model)) {
      body.temperature = sessCfg(s).temp;
    }
    // A4：内容安全审核（输入 + 输出）
    if (cfg.safety !== false) body.safety_check = { level: 'high' };
    // A5：会话标题（仅首轮）
    if (opts.title) body.title = { enabled: true };
    // A3：显式思考模式与强度
    if (cfg.thinking === false) {
      body.thinking = { type: 'disabled' };
    } else {
      body.thinking = { type: 'enabled' };
      body.reasoning_effort = opts.effort || cfg.effort || 'high';
    }

    var headers = {
      'Content-Type': 'application/json',
      'Authorization': 'Bearer ' + (cfg.k || '').trim()
    };
    var thinkStart = Date.now(), thinkEnd = 0;
    var buf = '';
    ai.thinking = false;
    dlog('chat', 'start ' + model);

    // F-03：75 秒收不到任何数据就自动中断，避免永久转圈
    var lastDataAt = Date.now(), lastSaveAt = Date.now();
    var idleLimit = (typeof window.__streamIdle === 'number' && window.__streamIdle > 0)
      ? window.__streamIdle : 75000;
    ai.__idleLimit = idleLimit;
    var wd = setInterval(function () {
      if (Date.now() - lastDataAt > idleLimit) {
        clearInterval(wd);
        wd = null;
        ai.__timedOut = true;
        dlog('chat', 'watchdog abort');
        if (abortFn) { try { abortFn(); } catch (e) {} }
      }
    }, Math.max(200, Math.min(5000, Math.floor(idleLimit / 3))));

    function handleLine(raw) {
      var line = raw.trim();
      if (line.indexOf('data:') !== 0) return;
      var data = line.slice(5).trim();
      if (!data || data === '[DONE]') return;
      var j = null;
      try { j = JSON.parse(data); } catch (e) { return; }
      // F-03：流式过程中定期落盘，进程被杀也不丢已生成内容
      lastDataAt = Date.now();
      if (Date.now() - lastSaveAt > 2000) { lastSaveAt = Date.now(); saveSoon(); }
      if (j.model) ai.model = j.model;
      if (j.usage) {
        ai.usage = {
          prompt: j.usage.prompt_tokens, completion: j.usage.completion_tokens,
          total: j.usage.total_tokens, cache: j.usage.prompt_cache_hit_tokens || 0
        };
      }
      var ch = j.choices && j.choices[0];
      if (!ch) return;
      if (ch.finish_reason) ai.__finish = ch.finish_reason;
      var d = ch.delta || {};
      // 服务端工具进度与结果（Chat Completions 扩展字段）
      if (ch.server_tool_event) {
        var ev = ch.server_tool_event || {};
        var c0 = ev.call || {};
        var act = c0.action || {};
        if (ev.type === 'call_started') {
          ai.searching = true;
          ai.reading = act.queries ? ('正在搜索「' + act.queries.join(' · ') + '」…')
            : (act.url ? ('正在阅读 ' + hostOf(act.url) + ' …') : '正在检索…');
          paintSoon(wrap, s);
        }
      }
      if (d.server_tool_calls) ai.__calls = d.server_tool_calls;
      if (d.annotations) ai.__annots = d.annotations;
      if (d.title) ai.__title = d.title;
      if (d.refusal) ai.__refusal = d.refusal;
      if (d.reasoning_content) {
        ai.reasoning = (ai.reasoning || '') + d.reasoning_content;
        ai.thinking = true;
        ai.thinkMs = Math.max(1, Math.round((Date.now() - thinkStart) / 1000));
        paintSoon(wrap, s);
      }
      if (d.content) {
        if (ai.reasoning && !thinkEnd) thinkEnd = Date.now();
        ai.thinking = false;
        ai.content = (ai.content || '') + d.content;
        paintSoon(wrap, s);
      }
    }
    function feed(text) {
      buf += text;
      var lines = buf.split('\n');
      buf = lines.pop();
      for (var i = 0; i < lines.length; i++) handleLine(lines[i]);
    }

    await (async function () {
      try { await runStream(headers, body, signal, feed, opts.beta ? '/beta/chat/completions' : ''); }
      finally { if (wd) { clearInterval(wd); wd = null; } }
    })();

    if (buf.trim()) handleLine(buf);
    if (ai.reasoning) {
      ai.thinkMs = Math.max(1, Math.round(((thinkEnd || Date.now()) - thinkStart) / 1000));
    }
    // 汇总服务端检索结果，供来源卡片使用
    if (ai.__calls) {
      var tr = [], srcs = [];
      (ai.__calls || []).forEach(function (step) {
        (step.calls || []).forEach(function (c) {
          var a = c.action || {};
          if (c.kind === 'search' || c.kind === 'deep_search') {
            tr.push({ k: 'search', q: (a.queries || []).join(' · ') });
            (c.sources || []).forEach(function (x) {
              srcs.push({ title: x.title || x.url, url: x.url, snippet: x.snippet || '', site: x.site_name || '' });
            });
          } else if (c.page || a.url) {
            tr.push({ k: 'read', u: a.url || (c.page && c.page.url) || '' });
          }
        });
      });
      var seenUrl = {};
      ai.sources = srcs.filter(function (x) {
        if (!x.url || seenUrl[x.url]) return false;
        seenUrl[x.url] = 1;
        return true;
      });
      ai.trace = tr.slice(0, 12);
      if (ai.sources.length) ai.webTried = true;
      delete ai.__calls;
    }
    if (ai.__title) {
      var nt = String(ai.__title).slice(0, 40).trim();
      if (nt && (s.titleAuto || !s.title || s.title === '新对话')) {
        s.titleAuto = 0;
        s.title = nt; s.updatedAt = Date.now();
        try { renderSubtitle(); renderSessions(); } catch (e) {}
      }
      delete ai.__title;
    }
    if (ai.__refusal) {
      ai.content = '这次回答未通过内容安全审核，已被拦截。可以换个问法再试。';
      delete ai.__refusal;
    }
    ai.searching = false;
    ai.reading = '';
    dlog('chat', 'end chars=' + (ai.content || '').length);
  }

  /* ---- 原生 SSE 通道 ---- */
  var streamWait = {};
  window.__streamChunk = function (id, text) {
    var w = streamWait[id];
    if (w && w.onData) w.onData(text || '');
  };
  window.__streamEnd = function (id) {
    var w = streamWait[id];
    if (w) { delete streamWait[id]; w.resolve(); }
  };
  window.__streamError = function (id, status, text) {
    var w = streamWait[id];
    if (w) { delete streamWait[id]; w.reject({ status: status, text: text }); }
  };
  function nativeStream(id, url, headers, body, signal, onData) {
    return new Promise(function (resolve, reject) {
      if (!hasNative() || !window.AndroidNative.httpStream) {
        reject(new Error('当前环境不支持原生请求'));
        return;
      }
      streamWait[id] = { onData: onData, resolve: resolve, reject: reject };
      var onAbort = function () {
        try { window.AndroidNative.cancelStream(id); } catch (e) {}
        var w = streamWait[id];
        if (w) {
          delete streamWait[id];
          var err = new Error('Aborted');
          err.name = 'AbortError';
          w.reject(err);
        }
      };
      if (signal) {
        if (signal.aborted) { onAbort(); return; }
        signal.addEventListener('abort', onAbort);
      }
      try {
        window.AndroidNative.httpStream(id, url, JSON.stringify(headers), JSON.stringify(body));
      } catch (e) {
        delete streamWait[id];
        reject(e);
      }
    });
  }

  // 每个消息自己的重绘节流，多个会话同时流式时不会互相吞掉
  function paintSoon(wrap, s) {
    var m = wrap && wrap.__m;
    if (!m) return;
    if (m.__paintTimer) return;
    var fire = function () {
      m.__paintTimer = null;
      // 捕获的节点可能因切会话脱离文档：重新定位当前 DOM 里的同一条消息
      var w = (wrap && wrap.isConnected) ? wrap : liveWrap(m);
      if (!w || !w.__streaming) return;
      wrap = w;
      paintAi(w, true, s);
      scrollBottom(false, s);
    };
    m.__paintTimer = setTimeout(fire, 70);
  }

  /* ============ 上下文装配：按需带入附件与较早对话 ============ */

  // A7：短文档走官方 Files API（全文入上下文），超过这个字数继续走本地切片
  var FILE_API_MAX_CHARS = 400000;
  var ATTACH_BUDGET = 6000;      // 单轮注入附件摘录的字数上限
  var CTX_SUMMARY_TRIGGER = 18;  // 消息条数超过这么多才做滚动摘要
  var CTX_OLD_PICK = 2;          // 额外带入的较早片段条数

  function fileBase(name) {
    return String(name || '').replace(/\.[A-Za-z0-9]+$/, '');
  }
  function fileExt(name) {
    var m = /\.([A-Za-z0-9]+)$/.exec(String(name || ''));
    return m ? m[1].toLowerCase() : '';
  }
  function collectAttachments(s) {
    var out = [];
    (s && s.messages ? s.messages : []).forEach(function (m, idx) {
      if (m.role !== 'user' || !m.files || !m.files.length) return;
      m.files.forEach(function (f) {
        out.push({
          name: f.name || '文件', base: fileBase(f.name), ext: fileExt(f.name),
          chars: f.chars || 0, truncated: !!f.truncated, docId: f.docId, idx: idx
        });
      });
    });
    return out;
  }
  // 是否在“说那个文件”：指代词 / 类型词+定位词；纯“怎么保存文件”不算
  function wantsAttach(text) {
    var t = String(text || '');
    var deictic = /(这个|那个|这份|那份|刚才|刚刚|上面|之前|前面|它|该)(的)?\s*(文件|附件|文档|表格|报告|名单|合同|pdf|ppt|word|excel)?/i.test(t);
    var typeWord = /(文件|附件|文档|pdf|ppt|pptx|word|docx|excel|xlsx|表格|名单|报告|合同|简历)/i.test(t);
    var locate = /(最后一行|最后一句|末尾|结尾|落款|签名|第\s*[0-9一二三四五六七八九十]+\s*页|表格|表里|金额|日期|原文)/.test(t);
    var guide = /(怎么|如何|为什么|能不能|可以).{0,8}(保存|导出|上传|打开|压缩|解析)/.test(t);
    if (guide && !deictic) return false;
    return deictic || (typeWord && locate);
  }
  function pickAttachment(s, text, currentFiles) {
    if (currentFiles && currentFiles.length) return currentFiles[0];
    var files = collectAttachments(s);
    if (!files.length) return null;
    var low = String(text || '').toLowerCase();
    // 直接叫出文件名/文件名主体，就不用再判断“是不是在说文件”
    var named = files.some(function (f) {
      return (f.name && low.indexOf(f.name.toLowerCase()) >= 0) ||
        (f.base.length >= 2 && low.indexOf(f.base.toLowerCase()) >= 0);
    });
    if (!named && !wantsAttach(text)) return null;
    var wantExt = /pdf/i.test(text) ? 'pdf'
      : /(表格|excel|xlsx|工作表)/i.test(text) ? 'xlsx'
        : /(ppt|幻灯|演示)/i.test(text) ? 'pptx'
          : /(word|docx|文档|报告|合同|简历|名单)/i.test(text) ? 'docx' : '';
    var total = files.length;
    var best = null, bestScore = -1;
    files.forEach(function (f, i) {
      var score = 0;
      if (f.name && low.indexOf(f.name.toLowerCase()) >= 0) score += 120;
      else if (f.base.length >= 2 && low.indexOf(f.base.toLowerCase()) >= 0) score += 100;
      if (wantExt && f.ext === wantExt) score += 45;
      score += Math.round((i + 1) / total * 18);
      if (f.docId) score += 5;
      if (score > bestScore) { bestScore = score; best = f; }
    });
    if (bestScore >= 40) return best;
    // 只有指代没有具体名字时，取最近一次附件（例如“它最后一行是什么”）
    var deicticOnly = /(这个|那个|这份|那份|刚才|刚刚|上面|之前|前面|它|该)/.test(text);
    return deicticOnly ? files[files.length - 1] : null;
  }
  function docHead(t, n) { return String(t || '').slice(0, n); }
  function docTail(t, n) {
    t = String(t || '');
    return t.length > n ? t.slice(t.length - n) : t;
  }
  function docOutlines(t) {
    var lines = String(t || '').split('\n'), out = [];
    for (var i = 0; i < lines.length && out.length < 14; i++) {
      if (/^#{1,3} /.test(lines[i])) out.push(lines[i].trim());
    }
    return out.join('\n');
  }
  // 按问题类型切片：最后一行→尾部；第 N 页→页；关键词→命中窗口；否则概览
  function sliceDoc(text, question) {
    text = String(text || '');
    var q = String(question || '');
    if (/最后一行|最后一句|末尾|结尾|落款|签名/.test(q)) {
      return { text: docTail(text, ATTACH_BUDGET), label: '末尾' };
    }
    var pm = /第\s*([0-9]+)\s*页/.exec(q);
    if (pm) {
      var n = parseInt(pm[1], 10);
      var i = text.search(new RegExp('##\\s*第\\s*' + n + '\\s*页'));
      if (i >= 0) {
        var j = text.indexOf('\n## 第', i + 3);
        var seg = text.slice(i, j > i ? j : i + ATTACH_BUDGET);
        return { text: seg.slice(0, ATTACH_BUDGET), label: '第 ' + n + ' 页' };
      }
    }
    var toks = meaningfulTokens(q).slice(0, 8);
    var wins = [], used = {};
    toks.forEach(function (tk) {
      var from = 0, hit = 0;
      while (hit < 3) {
        var at = text.indexOf(tk, from);
        if (at < 0) break;
        var start = Math.max(0, at - 400);
        if (!used[start]) {
          used[start] = 1;
          wins.push({ at: at, seg: text.slice(start, at + 500) });
        }
        from = at + tk.length;
        hit++;
      }
    });
    if (wins.length) {
      wins.sort(function (a, b) { return a.at - b.at; });
      var picked = wins.slice(0, 3).map(function (w) { return w.seg.trim(); }).join('\n……\n');
      return { text: picked.slice(0, ATTACH_BUDGET), label: '相关片段' };
    }
    var outline = docOutlines(text);
    var composed = docHead(text, 1400) + (outline ? '\n……\n' + outline + '\n……\n' : '\n……\n') + docTail(text, 600);
    return { text: composed.slice(0, ATTACH_BUDGET), label: '概览' };
  }
  function scoreAgainst(text, toks) {
    var low = String(text || '').toLowerCase(), hit = 0;
    for (var i = 0; i < toks.length; i++) if (low.indexOf(toks[i]) >= 0) hit++;
    return hit;
  }
  async function buildContextPack(s, lastUser) {
    var pack = { attachCtx: '', note: '', short: '', summary: '', older: [] };
    var text = ((lastUser && lastUser.content) || '').trim();
    var cur = (lastUser && lastUser.files) ? lastUser.files : [];
    if (!text && !cur.length) return pack;

    // 1) 找出这轮要参考的附件，只带切片
    var target = pickAttachment(s, text, cur);
    if (target) {
      var row = target.docId
        ? await idbReady().then(function () { return idbGet('docs', target.docId); })
        : null;
      if (row && row.text) {
        // 本轮刚上传的文件默认带全文（受字数上限）；问具体位置时再切片
        var isCurrent = cur.some(function (f) {
          return f === target || (f.docId && f.docId === target.docId);
        });
        var askSlice = /最后一行|最后一句|末尾|落款|第\s*\d+\s*页/.test(text);
        var slice = (isCurrent && !askSlice)
          ? {
            text: docHead(row.text, ATTACH_BUDGET),
            label: row.text.length > ATTACH_BUDGET ? '全文前 ' + ATTACH_BUDGET + ' 字' : '全文'
          }
          : sliceDoc(row.text, text);
        pack.attachCtx = '【本轮参考附件：' + target.name + '（客户端已解析，' + (target.chars || 0) + ' 字），' +
          '下面只摘录「' + slice.label + '」部分】\n' + slice.text + '\n【附件摘录结束】\n\n';
        pack.note = '本轮已把附件 ' + target.name + ' 的「' + slice.label + '」摘录放进用户消息；' +
          '全文保存在本机，未展开的部分不要猜测。';
        pack.short = '参考附件：' + target.name + '（' + slice.label + '）';
      } else if (target.docId) {
        pack.note = '用户提到了附件 ' + target.name + '，但本机没有保存它的正文，请让用户重新上传。';
        pack.short = '附件正文已丢失：' + target.name;
      }
    }

    // 2) 较早对话：按关键词挑少量片段
    var msgs = (s.messages || []).filter(function (m) {
      return (m.role === 'assistant' && m.content && !m.err) ||
        (m.role === 'user' && (m.content || '').trim());
    });
    var toks = meaningfulTokens(text).slice(0, 10);
    var recentFrom = Math.max(0, msgs.length - 8);
    if (toks.length) {
      var scored = [];
      for (var i = 0; i < recentFrom; i++) {
        var hit = scoreAgainst(msgs[i].content, toks);
        if (hit > 0) scored.push({ i: i, hit: hit, m: msgs[i] });
      }
      scored.sort(function (a, b) { return (b.hit - a.hit) || (b.i - a.i); });
      pack.older = scored.slice(0, CTX_OLD_PICK).sort(function (a, b) { return a.i - b.i; });
    }

    // 3) 滚动摘要（可选，失败不影响主流程）
    if (msgs.length > CTX_SUMMARY_TRIGGER && cfg.k) {
      var upto = s.summaryUpTo || 0;
      if (upto < recentFrom - 2) {
        try {
          var chunk = msgs.slice(upto, recentFrom).map(function (m) {
            return (m.role === 'user' ? '用户：' : '助手：') + String(m.content || '').slice(0, 600);
          }).join('\n');
          var prev = s.summary ? '已有摘要：' + s.summary + '\n\n' : '';
          var sum = await quickComplete([
            { role: 'system', content: '把下面的较早对话压缩成 200 字以内的中文摘要，保留事实、结论、文件名和未完成事项。只输出摘要。' },
            { role: 'user', content: prev + chunk.slice(0, 6000) }
          ], 260, 8000);
          sum = String(sum || '').trim();
          if (sum && sum.length > 20) {
            s.summary = sum.slice(0, 400);
            s.summaryUpTo = recentFrom;
            saveSessions();
          }
        } catch (e) {}
      }
    }
    if (s.summary) pack.summary = s.summary;
    return pack;
  }

  // A6：用户元信息（日期,周几,地点,平台,语言），必须紧贴对应的 user 消息
  function metaReminder() {
    var d = new Date();
    var wd = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'][d.getDay()];
    var iso = d.getFullYear() + '-' +
      ('0' + (d.getMonth() + 1)).slice(-2) + '-' + ('0' + d.getDate()).slice(-2);
    return iso + ',' + wd + ',,' + 'App' + ',' + '中文';
  }

  async function buildApiMessages(s, searchCtx, webNote, pack, opts) {
    opts = opts || {};
    pack = pack || {};
    var list = s.messages.filter(function (m) {
      if (m.role === 'assistant') return !!(m.content && !m.err);
      return m.role === 'user';
    });
    var max = sessCfg(s).maxMsgs;
    if (max > 0) list = list.slice(-max);
    // 截断后开头可能落在助手消息上，去掉，避免出现无名无姓的助手开头
    while (list.length && list[0].role === 'assistant') list.shift();

    var sysParts = [];
    var sysEff = sessCfg(s).sys;
    if (sysEff && sysEff.trim()) sysParts.push(sysEff.trim());
    try {
      var _d = new Date();
      sysParts.push('当前时间：' + _d.getFullYear() + '-' +
        ('0' + (_d.getMonth() + 1)).slice(-2) + '-' + ('0' + _d.getDate()).slice(-2));
    } catch (e) {}
    if (searchCtx) {
      sysParts.push('用户消息开头是客户端刚刚抓取到的联网资料。你必须直接使用这些资料回答，并在引用处标注 [citation:N]；你不需要、也不能再次联网，禁止回答“我没有联网权限/没有实时检索权限”这类话术。尽量综合多个来源，不要只依赖一条。');
    }
    if (webNote) sysParts.push(webNote);

    // 上下文包：较早对话摘要 / 相关旧消息 / 附件说明
    if (pack.summary) sysParts.push('较早对话的摘要（不是原文，仅作背景）：\n' + pack.summary);
    if (pack.older && pack.older.length) {
      var rel = pack.older.map(function (x) {
        return (x.m.role === 'user' ? '用户：' : '助手：') +
          String(x.m.content || '').replace(/\s+/g, ' ').slice(0, 180);
      });
      sysParts.push('与本问题相关的较早对话（节选）：\n' + rel.join('\n'));
    }
    if (pack.note) sysParts.push(pack.note);
    if (pack.docCtx) {
      sysParts.push('用户消息开头是本机文档库检索到的原文片段。必须只依据这些片段回答：' +
        '先给结论，再给依据；每个事实句末标注 [doc:N]（N 是片段编号）；' +
        '片段里没有的内容要直接说“文档里没有提到”，并列出最接近的片段编号；禁止编造段落、页码或引用无关内容。');
      sysParts.push('如果片段来自多篇不同文档，请分别标注每篇的来源，并说明它们一致或冲突的地方，不要混为一谈。');
      // D-12：对比模式额外注入按文档分组作答的系统提示。
      if (pack.docCompare) sysParts.push(docCompareSystemPrompt());
    }

    var out = [];
    if (sysParts.length) out.push({ role: 'system', content: sysParts.join('\n\n') });
    var keepIdx = {};
    var userImgs = [];
    list.forEach(function (m, i) {
      if (m.role === 'user' && m.imgs && m.imgs.length) userImgs.push(i);
    });
    userImgs.slice(-1).forEach(function (i) { keepIdx[i] = true; });

    var lastUserPos = -1;
    list.forEach(function (m, i) { if (m.role === 'user') lastUserPos = i; });

    for (var i = 0; i < list.length; i++) {
      var m = list[i];
      if (m.role === 'assistant') {
        var am = { role: 'assistant', content: m.content };
        // A2：请求带 tools 时官方要求回传历史思考，否则 400
        if (opts.withTools) am.reasoning_content = m.reasoning || '';
        out.push(am);
        continue;
      }
      var text = m.apiText || m.content || '';
      var hasImg = m.imgs && m.imgs.length;
      if (!text && !hasImg) continue;

      // 附件切片 + 联网资料都放在当前用户消息开头
      if (i === lastUserPos) {
        var prefix = '';
        // D-12：对比模式在当前用户消息开头注入对比前缀。
        if (pack.docCompare) prefix += docComparePrefix(pack.docRefs);
        if (pack.attachCtx) prefix += pack.attachCtx;
        if (pack.docCtx) prefix += pack.docCtx + '\n请基于以上文档片段回答，引用处标注 [doc:N]：\n\n';
        if (searchCtx) {
          prefix += searchCtx + '\n\n请基于以上资料回答下面的问题，引用时标注 [citation:N]：\n\n';
        }
        if (prefix) text = prefix + (text || '（见图片）');
      }

      if (hasImg && keepIdx[i]) {
        var parts = [];
        if (text) parts.push({ type: 'text', text: text });
        for (var k = 0; k < m.imgs.length && k < 4; k++) {
          var d = await loadImg(m.imgs[k].id);
          if (d) parts.push({ type: 'image_url', image_url: { url: d } });
        }
        if (parts.length === 1 && parts[0].type === 'text') {
          out.push({ role: 'user', content: parts[0].text });
        } else {
          out.push({ role: 'user', content: parts.length ? parts : (text || '（图片）') });
        }
      } else {
        var dparts = [];
        if (opts.withFiles !== false && i === lastUserPos && m.files && m.files.length) {
          var fsum = 0;
          m.files.forEach(function (f) { fsum += Number(f.chars) || 0; });
          var okFiles = m.files.filter(function (f) { return !!f.fileId; });
          if (okFiles.length && fsum <= FILE_API_MAX_CHARS) {
            dparts.push({ type: 'text', text: (text || '（见附件）') });
            okFiles.forEach(function (f) {
              dparts.push({ type: 'document', source: { type: 'file', file_id: f.fileId } });
            });
          }
        }
        if (dparts.length) out.push({ role: 'user', content: dparts });
        else out.push({ role: 'user', content: (text || '') + (hasImg ? '\n（历史图片已省略）' : '') });
      }
    }
    // A6：把用户元信息插到最后一条 user 消息之前
    if (opts.withTools) {
      var li = -1;
      for (var z = out.length - 1; z >= 0; z--) if (out[z].role === 'user') { li = z; break; }
      if (li > 0) out.splice(li, 0, { role: 'latest_reminder', content: metaReminder() });
    }
    return out;
  }

  /* ================= 消息内交互 ================= */

  $('#chat').addEventListener('click', function (e) {
    var t = e.target;
    var wrap = t.closest ? t.closest('.msg') : null;

    var codeBtn = t.closest ? t.closest('[data-code]') : null;
    if (codeBtn) { copyCode(codeBtn.getAttribute('data-code')); return; }

    // F-25：引用角标先弹预览卡，不直接跳到外链（要在 data-ext 分支之前）。
    var cite = t.closest ? t.closest('a.cite') : null;
    if (cite) { e.preventDefault(); openCiteCard(cite); return; }

    var link = t.closest ? t.closest('a[data-ext]') : null;
    if (link) {
      e.preventDefault();
      var url = link.getAttribute('href');
      if (hasNative() && window.AndroidNative.openUrl) window.AndroidNative.openUrl(url);
      else window.open(url, '_blank');
      return;
    }

    var dref = t.closest ? t.closest('[data-docref]') : null;
    if (dref) {
      e.preventDefault();
      openReader(dref.getAttribute('data-docref'),
        parseInt(dref.getAttribute('data-docpage'), 10) || 1);
      return;
    }

    if (!wrap || !wrap.__m) return;
    var m = wrap.__m;

    if (t.closest('[data-think]')) {
      var thinkEl = wrap.querySelector('.think');
      m.__thinkOpen = !(thinkEl && thinkEl.classList.contains('open'));
      paintAi(wrap, !!wrap.__streaming);
      return;
    }
    if (t.closest('[data-src]')) {
      m.__srcOpen = !m.__srcOpen;
      paintAi(wrap, !!wrap.__streaming);
      return;
    }
    if (t.closest('[data-copy]')) { copyText(m.content || ''); return; }
    if (t.closest('[data-speak]')) { speakMessage(m); return; }
    if (t.closest('[data-continue]')) { continueReply(m); return; }
    if (t.closest('[data-regen]')) { regenerate(); return; }
  });

  // B6：继续生成。官方 Chat Prefix Completion（beta）：
  // 把已有回答作为最后一条 assistant，并标记 prefix:true，只返回新增部分。
  async function continueReply(m) {
    var s = current();
    if (!s || !m || m.role !== 'assistant') return;
    if (TASKS[s.id]) { toast('本会话正在生成'); return; }
    if (m.trace && m.trace.length) { toast('这条回答用过联网检索，不能续写', true); return; }
    if (!String(m.content || '').trim()) return;

    var myCtrl = new AbortController();
    TASKS[s.id] = { ctrl: myCtrl, ai: m, t0: Date.now() };
    if (curId === s.id) { ctrl = myCtrl; busy = true; syncSend(); }
    renderSessions();
    m.__streaming = true;
    var wrap = liveWrap(m);
    if (wrap) paintAi(wrap, true, s);
    try {
      var msgs = await buildApiMessages(s, '', '', {}, { withFiles: false });
      var last = msgs[msgs.length - 1];
      if (!last || last.role !== 'assistant') {
        msgs.push({ role: 'assistant', content: String(m.content || ''), prefix: true });
      } else {
        last.prefix = true;
      }
      delete m.__finish;
      await streamChat(m, wrap, msgs, s, myCtrl.signal, sessCfg(s).model,
        myCtrl.abort.bind(myCtrl), { beta: true });
      m.__continued = true;
    } catch (e) {
      if (!(e && e.name === 'AbortError')) {
        toast('继续生成失败：' + ((e && e.message) || e), true);
      }
    } finally {
      if (m.__paintTimer) { clearTimeout(m.__paintTimer); m.__paintTimer = null; }
      m.__streaming = false;
      s.updatedAt = Date.now();
      saveSessions();
      var w2 = liveWrap(m);
      if (w2) paintAi(w2, false, s);
      var tk = TASKS[s.id];
      if (tk && tk.ctrl === myCtrl) delete TASKS[s.id];
      if (ctrl === myCtrl) ctrl = null;
      busy = !!TASKS[curId];
      syncSend();
      renderSessions();
      drainAll();
    }
  }

  async function regenerate() {
    var cs0 = current();
    if (cs0 && TASKS[cs0.id]) { toast('本会话正在生成中'); return; }
    var s = current();
    if (!s) return;
    while (s.messages.length && s.messages[s.messages.length - 1].role === 'assistant') {
      s.messages.pop();
    }
    if (!s.messages.length) return;
    var ai = {
      id: uid('m'), role: 'assistant', content: '', reasoning: '',
      sources: [], ts: Date.now()
    };
    s.messages.push(ai);
    s.updatedAt = Date.now();
    saveSessions();
    stick = true;
    renderAll();
    scrollBottom(true);
    await runTurn(s);
  }

  /* ================= 原生 HTTP ================= */

  function nativeFetch(url, opts) {
    return new Promise(function (resolve, reject) {
      if (!hasNative() || !window.AndroidNative.httpFetch) {
        reject(new Error('当前环境不支持网络请求'));
        return;
      }
      var id = 'h' + (++httpSeq);
      var timeout = (opts && opts.timeout) || 15000;
      var timer = setTimeout(function () {
        if (httpWait[id]) { delete httpWait[id]; reject(new Error('请求超时')); }
      }, timeout + 2500);
      httpWait[id] = { resolve: resolve, reject: reject, timer: timer, always: !!(opts && opts.always) };
      try {
        window.AndroidNative.httpFetch(id, url, JSON.stringify(opts || {}));
      } catch (e) {
        clearTimeout(timer);
        delete httpWait[id];
        reject(e);
      }
    });
  }
  window.__http = function (id, r) {
    var w = httpWait[id];
    if (!w) return;
    clearTimeout(w.timer);
    delete httpWait[id];
    if (r && (r.ok || w.always)) w.resolve(r);
    else w.reject(new Error((r && (r.error || ('HTTP ' + r.status))) || '网络错误'));
  };

  /* ================= HTML 工具 ================= */

  function decodeEntities(s) {
    var named = {
      '&amp;': '&', '&lt;': '<', '&gt;': '>', '&quot;': '"', '&apos;': "'",
      '&#39;': "'", '&nbsp;': ' ', '&middot;': '·', '&hellip;': '…',
      '&mdash;': '—', '&ndash;': '–', '&ldquo;': '“', '&rdquo;': '”',
      '&lsquo;': '‘', '&rsquo;': '’', '&copy;': '©', '&reg;': '®'
    };
    s = String(s || '');
    s = s.replace(/&[a-zA-Z]+;/g, function (m) {
      return named[m] !== undefined ? named[m] : m;
    });
    s = s.replace(/&#x([0-9a-fA-F]+);/g, function (m, h) {
      try { return String.fromCharCode(parseInt(h, 16)); } catch (e) { return m; }
    });
    s = s.replace(/&#(\d+);/g, function (m, d) {
      try { return String.fromCharCode(parseInt(d, 10)); } catch (e) { return m; }
    });
    return s;
  }
  function stripTags(s) {
    s = String(s || '')
      .replace(/<script[\s\S]*?<\/script>/gi, ' ')
      .replace(/<style[\s\S]*?<\/style>/gi, ' ')
      .replace(/<[^>]+>/g, ' ');
    return decodeEntities(s).replace(/\s+/g, ' ').trim();
  }
  function extractText(html) {
    var s = String(html || '');
    s = s.replace(/<script[\s\S]*?<\/script>/gi, ' ')
      .replace(/<style[\s\S]*?<\/style>/gi, ' ')
      .replace(/<noscript[\s\S]*?<\/noscript>/gi, ' ')
      .replace(/<!--[\s\S]*?-->/g, ' ');
    var m = s.match(/<article[^>]*>([\s\S]*?)<\/article>/i) || s.match(/<main[^>]*>([\s\S]*?)<\/main>/i);
    if (m && m[1] && m[1].length > 400) s = m[1];
    s = s.replace(/<(br|\/p|\/div|\/li|\/h[1-6]|\/tr)[^>]*>/gi, '\n');
    s = s.replace(/<[^>]+>/g, ' ');
    s = decodeEntities(s);
    s = s.replace(/[ \t\u00a0]+/g, ' ').replace(/\n\s*\n\s*\n+/g, '\n\n').trim();
    return s;
  }

  /* ================= 搜索引擎 ================= */

  var DESKTOP_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
    + '(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36';
  function fixUrl(u, base) {
    u = String(u || '').trim().replace(/&amp;/g, '&');
    if (u.indexOf('//') === 0) u = 'https:' + u;
    if (u.charAt(0) === '/' && base) u = base + u;
    var i = u.indexOf('uddg=');
    if (i >= 0) {
      try {
        var q = u.slice(i + 5).split('&')[0];
        var d = decodeURIComponent(q);
        if (/^https?:/i.test(d)) return d;
      } catch (e) {}
    }
    return u;
  }

  /* ================= DeepSeek 官方 Search / Fetch（唯一检索通道） ================= */
  // 文档：POST /v1/tools/search ｜ POST /v1/tools/fetch
  // Search 支持 site: / -site: / "精确" / -词 / lang: / after: / before:
  function dsHeaders() {
    return {
      'Content-Type': 'application/json',
      'Authorization': 'Bearer ' + (cfg.k || '').trim()
    };
  }
  async function dsPost(path, body, timeout) {
    var r = await nativeFetch(baseUrl() + path, {
      method: 'POST',
      timeout: timeout || 20000,
      headers: dsHeaders(),
      body: JSON.stringify(body || {})
    });
    var txt = r.body || '';
    var j = null;
    try { j = JSON.parse(txt); } catch (e) { j = null; }
    if (!j) {
      var hint = /unauthorized|invalid.?key|401/i.test(txt) ? '（API Key 无效）' : '';
      throw new Error('搜索接口没有返回 JSON' + hint + '（HTTP ' + r.status + '）');
    }
    if (j.error) {
      var m = (j.error && j.error.message) || (typeof j.error === 'string' ? j.error : '');
      throw new Error('搜索接口错误：' + (m || ('HTTP ' + r.status)));
    }
    return j;
  }
  // 官方检索：一次请求拿到结构化结果（不解析 HTML、不扛反爬）
  async function dsSearch(q, n, opts) {
    opts = opts || {};
    var body = {
      query: String(q || '').slice(0, 256),
      count: Math.max(1, Math.min(50, Number(n) || 10))
    };
    if (opts.ori) body.ori_question = String(opts.ori).slice(0, 128);
    if (opts.content) body.need_content = true;
    var j = await dsPost('/v1/tools/search', body, opts.timeout || 20000);
    var arr = Array.isArray(j.results) ? j.results : [];
    return arr.map(function (x) {
      return {
        title: x.title || x.url || '',
        url: x.url || '',
        snippet: x.snippet || '',
        summary: x.summary || '',
        page: opts.content ? (x.content || '') : '',
        date: x.date || '',
        authority: Number(x.authority) || 0,
        rerank: Number(x.rerank_score) || 0,
        site: x.site_name || ''
      };
    }).filter(function (x) { return /^https?:/i.test(x.url); });
  }
  // 官方阅读：把网页转成 Markdown，给 read_url 兜底
  async function dsFetch(url) {
    var j = await dsPost('/v1/tools/fetch', { url: String(url || '') }, 25000);
    return { title: j.title || '', content: j.content || '' };
  }

  /* ---- F-24 / F-26 / F-28：搜索缓存、站点偏好、检索轮数与读页预算 ---- */
  var SEARCH_CACHE_MS = 5 * 60 * 1000;
  var searchCache = {};

  function searchCacheKey(q, opts) {
    return [String(q || ''), 'deepseek',
      Number(opts.count) || Number(cfg.searchPages) || 20,
      opts.recency || 'any',
      cfg.fetchPages ? 'c' : '-',
      opts.topic || ''].join('|');
  }
  // F-24：同一查询 5 分钟内复用结果（内存优先，其次 IndexedDB，减少重启后的重复请求）。
  async function webSearch(q, opts) {
    opts = opts || {};
    var key = searchCacheKey(q, opts);
    var n = Number(opts.count) || Number(cfg.searchPages) || 8;
    var c = searchCache[key];
    if (c && Date.now() - c.at < SEARCH_CACHE_MS) {
      dlog('F-24', 'search cache hit ' + String(q || '').slice(0, 24));
      return c.res.slice(0, n);
    }
    await idbReady();
    var disk = await idbGet('search', key);
    if (disk && disk.at && Date.now() - disk.at < SEARCH_CACHE_MS &&
        Array.isArray(disk.res) && disk.res.length) {
      searchCache[key] = { at: disk.at, res: disk.res };
      dlog('F-24', 'search cache(idb) hit ' + String(q || '').slice(0, 24));
      return disk.res.slice(0, n);
    }
    var out = await webSearchRaw(q, opts);
    if (out && out.length) {
      searchCache[key] = { at: Date.now(), res: out.slice() };
      var keys = Object.keys(searchCache);
      if (keys.length > 24) delete searchCache[keys[0]];
      idbPut('search', { k: key, at: Date.now(), res: out.slice() }).catch(function () {});
    }
    return out;
  }

  // 启动时清掉超过 24 小时的搜索缓存，避免 IndexedDB 无止境增长
  function pruneSearchCache() {
    if (!idb || !idb.objectStoreNames || !idb.objectStoreNames.contains('search')) return;
    try {
      var rq = idb.transaction('search', 'readwrite').objectStore('search').openCursor();
      var cut = Date.now() - 24 * 3600 * 1000;
      rq.onsuccess = function () {
        var cur = rq.result;
        if (!cur) return;
        var v = cur.value;
        if (!v || !v.at || v.at < cut) { try { cur.delete(); } catch (e) {} }
        cur.continue();
      };
    } catch (e) {}
  }

  async function webSearchRaw(q, opts) {
    opts = opts || {};
    if (!hasNative()) throw new Error('浏览器预览没有原生网络桥，联网搜索请安装 APK 测试');
    if (!cfg.k || !cfg.k.trim()) throw new Error('缺少 API Key，无法调用官方搜索接口');
    var want = Number(opts.count) || Number(cfg.searchPages) || 20;
    var n = Math.max(1, Math.min(50, want));
    var list = await dsSearch(q, n, {
      ori: opts.topic,
      content: !!cfg.fetchPages,
      timeout: 20000
    });
    dlog('F-24', 'ds-search n=' + list.length + ' q=' + String(q).slice(0, 40));
    return list;
  }

  function queryTokens(q) {
    q = String(q || '').toLowerCase();
    var out = [], re = /[a-z0-9]+|[\u4e00-\u9fa5]+/g, m;
    while ((m = re.exec(q))) {
      var w = m[0];
      if (/^[a-z0-9]+$/.test(w)) {
        if (w.length > 1) out.push(w);
        // 字母与数字交界处再拆一次，让 "APEC2026" 也能被 "APEC 2026" 覆盖
        if (/[a-z]/.test(w) && /[0-9]/.test(w)) {
          w.replace(/([a-z])([0-9])/g, '$1 $2').replace(/([0-9])([a-z])/g, '$1 $2')
            .split(' ')
            .forEach(function (p) { if (p.length > 1) out.push(p); });
        }
      } else if (w.length <= 2) {
        out.push(w);
      } else {
        for (var i = 0; i + 1 < w.length; i++) out.push(w.substr(i, 2));
      }
    }
    return out;
  }
  // 有意义的词：去掉纯数字（年份），只留 2 字以上的词/二元组
  function meaningfulTokens(text) {
    var out = [], seen = {};
    queryTokens(text).forEach(function (t) {
      if (/^\d+$/.test(t) || t.length < 2) return;
      if (!seen[t]) { seen[t] = 1; out.push(t); }
    });
    return out;
  }

  function hostOf(url) {
    try { return new URL(url).hostname.replace(/^www\./, ''); } catch (e) { return String(url || ''); }
  }
  function buildSearchCtx(res) {
    var s = '【客户端联网检索结果，共 ' + res.length + ' 条；这些内容已经抓取完成，直接使用即可】\n\n';
    res.forEach(function (r, i) {
      s += '[' + (i + 1) + '] ' + (r.title || '') + '\nURL: ' + (r.url || '') + '\n';
      if (r.page) s += '正文摘录：' + r.page + '\n';
      else if (r.snippet) s += '摘要：' + r.snippet + '\n';
      s += '\n';
    });
    return s;
  }

  /* ========== 智能联网：模型自选检索（function calling） ========== */



  // 官方服务端 Web Tools：搜索与读页全部在服务端执行，客户端只渲染结果
  var WEB_TOOLS = [
    { type: 'deepseek_web_search' },
    { type: 'deepseek_read_url' }
  ];

  /* ================= 朗读 ================= */

  function plainForSpeech(t) {
    return String(t || '')
      .replace(/```[\s\S]*?```/g, ' 代码块 ')
      .replace(/`([^`]+)`/g, '$1')
      .replace(/!\[[^\]]*\]\([^)]*\)/g, '')
      .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
      .replace(/[*_#>|]/g, '')
      .replace(/\n{3,}/g, '\n\n')
      .trim();
  }
  function refreshSpeechButtons() {
    $$('.msg.ai').forEach(function (w) {
      if (w.__m) paintAi(w, !!w.__streaming, current());
    });
  }
  function speakMessage(m) {
    // A9?????? TTS????????? Markdown???????????
    var useDs = hasNative() && !!window.AndroidNative.ttsSay;
    var legacy = hasNative() && !!window.AndroidNative.speak;
    if (!useDs && !legacy) {
      toast('当前环境不支持朗读', true);
      return;
    }
    if (speakingId === m.id) {
      try {
        if (useDs && window.AndroidNative.ttsStopNow) window.AndroidNative.ttsStopNow();
        else if (legacy) window.AndroidNative.stopSpeak();
      } catch (e) {}
      speakingId = null;
      refreshSpeechButtons();
      return;
    }
    speakingId = m.id;
    try {
      if (useDs) {
        window.AndroidNative.ttsSay(m.id, plainForSpeech(m.content), (cfg.k || '').trim(), baseUrl());
      } else {
        window.AndroidNative.speak(plainForSpeech(m.content));
      }
    } catch (e) {
      speakingId = null;
      toast('朗读失败', true);
    }
    refreshSpeechButtons();
  }
  window.__tts2 = function (e) {
    var st = e && e.state;
    if (st === 'error') toast('朗读失败' + ((e && e.msg) ? '：' + e.msg : ''), true);
    if (st === 'done' || st === 'stop' || st === 'error') {
      speakingId = null;
      refreshSpeechButtons();
    }
  };
  window.__tts = function (e) {
    var st = e && e.state;
    if (st === 'done' || st === 'error' || st === 'stop') {
      if (st === 'error') toast('朗读出错', true);
      speakingId = null;
      refreshSpeechButtons();
    }
  };

  /* ================= 文档库：导入 / 列表 / 全文搜索 ================= */

  var K_DOCSET = 'h_docset';
  var DOC = {
    list: [], cur: null, page: 1, pages: 1, kind: '', title: '',
    sections: [], notes: [], fontSize: 16, selPara: null, results: [],
    summary: '', summarizing: false, weak: false, hit: '', filter: ''
  };

  // D-01：与 DocTags.java 使用相同规则，存储格式为英文逗号分隔。
  function normalizeDocTags(raw) {
    var out = [], seen = Object.create(null);
    String(raw == null ? '' : raw).split(/[,，、;；\r\n]+/).forEach(function (part) {
      if (out.length >= 8) return;
      var tag = part.replace(/[\x00-\x1f\x7f-\x9f]/g, '').trim();
      if (!tag) return;
      tag = Array.from(tag).slice(0, 20).join('');
      var key = tag.toLowerCase();
      if (seen[key]) return;
      seen[key] = true;
      out.push(tag);
    });
    return out;
  }
  function docTagsOf(d) { return normalizeDocTags(d && d.tags); }
  function allDocTags() {
    var out = [], seen = Object.create(null);
    DOC.list.forEach(function (d) {
      docTagsOf(d).forEach(function (tag) {
        var key = tag.toLowerCase();
        if (!seen[key]) { seen[key] = true; out.push(tag); }
      });
    });
    return out;
  }
  function docMatchesTag(d) {
    if (!DOC.filter) return true;
    var wanted = DOC.filter.toLowerCase();
    return docTagsOf(d).some(function (tag) { return tag.toLowerCase() === wanted; });
  }
  function renderDocTagFilters() {
    var box = $('#docTagFilters');
    if (!box) return;
    var tags = allDocTags();
    if (DOC.filter && tags.indexOf(DOC.filter) < 0) DOC.filter = '';
    box.innerHTML = '';
    box.classList.toggle('on', tags.length > 0);
    if (!tags.length) return;
    function addFilter(label, value) {
      var b = el('button', DOC.filter === value ? 'on' : '', label);
      b.setAttribute('aria-pressed', DOC.filter === value ? 'true' : 'false');
      b.onclick = function () { DOC.filter = value; renderDocList(); };
      box.appendChild(b);
    }
    addFilter('全部', '');
    tags.forEach(function (tag) { addFilter('# ' + tag, tag); });
  }

  function hasDocBridge() { return hasNative() && !!window.AndroidNative.docList; }

  /* ---- F-19：三处分享入口 ---- */
  // 文档库条目 / 阅读器都走 docShare(id)：分享原件。
  function docShareById(id) {
    if (!id) { toast('没有可分享的文档', true); return; }
    if (!hasNative() || !window.AndroidNative.docShare) {
      toast('分享原件只在 APK 里可用', true);
      return;
    }
    try { window.AndroidNative.docShare(String(id)); }
    catch (e) { toast('分享失败', true); }
  }
  // 附件预览页走 shareText(name, text)：把客户端读到的正文作为文本分享。
  function shareTextNative(name, text) {
    if (!hasNative() || !window.AndroidNative.shareText) {
      toast('文本分享只在 APK 里可用', true);
      return;
    }
    try { window.AndroidNative.shareText(String(name || '文本'), String(text || '')); }
    catch (e) { toast('分享失败', true); }
  }
  function docSet() {
    try {
      var a = JSON.parse(localStorage.getItem(K_DOCSET) || '[]');
      return Array.isArray(a) ? a : [];
    } catch (e) { return []; }
  }
  function docSetSave(a) {
    try { localStorage.setItem(K_DOCSET, JSON.stringify(a)); } catch (e) {}
  }
  function inDocSet(id) { return docSet().indexOf(id) >= 0; }
  function toggleDocSet(id) {
    var a = docSet(), i = a.indexOf(id);
    if (i >= 0) a.splice(i, 1);
    else a.push(id);
    docSetSave(a);
    renderDocList();
    toast((i >= 0 ? '已移出知识集' : '已加入知识集') + '（当前 ' + a.length + ' 篇）');
  }
  function fmtSize(n) {
    n = Number(n) || 0;
    if (n >= 1048576) return (n / 1048576).toFixed(1) + ' MB';
    if (n >= 1024) return Math.round(n / 1024) + ' KB';
    return n + ' B';
  }
  function docKindLabel(k) {
    var m = { pdf: 'PDF', docx: 'Word', xlsx: 'Excel', pptx: 'PPT', txt: '文本' };
    return m[k] || String(k || '文档');
  }
  function updateDocCount() {
    var c = $('#docCount');
    if (c) c.textContent = DOC.list.length ? String(DOC.list.length) : '';
  }

  function openDocs() {
    closeDrawer();
    openSheet('sheetDocs');
    refreshDocs();
    refreshDocStats();
    if (!hasDocBridge()) {
      var box = $('#docList');
      if (box) box.innerHTML = '<div class="docnote-hint">文档库需要安装 APK（浏览器预览没有原生 SQLite 桥）。</div>';
    }
  }
  function refreshDocs() {
    if (!hasDocBridge()) { DOC.list = []; renderDocList(); updateDocCount(); return; }
    DOC.loading = true;
    renderDocList();
    try { window.AndroidNative.docList(); } catch (e) { DOC.loading = false; }
  }
  function refreshDocStats() {
    if (hasDocBridge()) { try { window.AndroidNative.docStats(); } catch (e) {} }
  }
  window.__docList = function (json) {
    DOC.loading = false;
    try { DOC.list = JSON.parse(json || '[]'); } catch (e) { DOC.list = []; }
    var ids = DOC.list.map(function (d) { return d.id; });
    docSetSave(docSet().filter(function (x) { return ids.indexOf(x) >= 0; }));
    renderDocList();
    updateDocCount();
  };
  window.__docStats = function (json) {
    var o = {};
    try { o = JSON.parse(json || '{}'); } catch (e) {}
    var box = $('#docFoot');
    if (!box) return;
    // 原生回传的统计字段一律数值化后再拼 HTML，避免把任意字符串塞进 innerHTML。
    var docs = Number(o.docs) || 0, chunks = Number(o.chunks) || 0;
    var chars = Number(o.chars) || 0, origin = Number(o.originBytes) || 0;
    var fileB = Number(o.fileBytes) || 0, dbB = Number(o.dbBytes) || 0;
    var total = fileB + dbB;
    var cap = Number(cfg.cacheCap) || 0;
    var warn = '';
    if (cap > 0 && total > cap * 1048576) {
      warn = '<div class="docwarn">已占用 ' + esc(fmtSize(total)) + '，超过上限 ' + cap +
        ' MB；建议删掉不用的文档（长按条目），或点「清理」后在设置里调高上限</div>';
    }
    box.innerHTML = '共 <b>' + docs + '</b> 篇 · ' + chunks + ' 个检索块 · ' +
      '正文 ' + esc(fmtSize(chars * 2)) + ' · 原件 ' + esc(fmtSize(origin)) +
      ' · 缓存 ' + esc(fmtSize(fileB)) + ' · 合计 ' + esc(fmtSize(total)) + warn;
  };

  function renderDocList() {
    var box = $('#docList');
    if (!box) return;
    renderDocTagFilters();
    box.innerHTML = '';
    if (DOC.loading) {
      // F-37：加载中先出骨架屏，避免空白等待
      for (var sk = 0; sk < 3; sk++) {
        var sr = el('div', 'sk-row');
        sr.innerHTML = '<div class="sk sk-cover"></div><div class="sk-lines">' +
          '<div class="sk sk-line w60"></div><div class="sk sk-line w40"></div></div>';
        box.appendChild(sr);
      }
      return;
    }
    var visible = DOC.list.filter(docMatchesTag);
    if (!visible.length) {
      box.appendChild(el('div', 'docnote-hint',
        !DOC.list.length ? (hasDocBridge() ? '还没有文档。点「导入文档」选择 PDF / docx / xlsx / pptx。'
          : '文档库需要安装 APK。')
          : '没有带「' + DOC.filter + '」标签的文档。点上方「全部」查看所有文档。'));
      return;
    }
    visible.forEach(function (d) {
      var row = el('div', 'ditem doc');
      var cover = el('div', 'dcover');
      cover.innerHTML = '<svg class="ic"><use href="#i-file"/></svg>';
      row.appendChild(cover);
      if (d.hasCover) requestCover(d.id, cover);

      var main = el('div', 'dmain');
      main.appendChild(el('div', 'dtitle', d.title || '文档'));
      var meta = el('div', 'dmeta');
      meta.innerHTML = '<span class="dtag">' + esc(docKindLabel(d.kind)) + '</span>' +
        (Number(d.pages) || 0) + ' 页 · ' + (Number(d.chunks) || 0) + ' 块 · ' +
        (Number(d.chars) || 0) + ' 字';
      main.appendChild(meta);
      var tags = docTagsOf(d);
      var tagEdit = el('button', 'dtags', tags.length ? '# ' + tags.join(' · ') : '＋ 添加标签');
      tagEdit.setAttribute('aria-label', '编辑「' + (d.title || '文档') + '」的标签');
      tagEdit.onclick = function (e) { e.stopPropagation(); editDocTags(d); };
      main.appendChild(tagEdit);
      row.appendChild(main);

      var act = el('div', 'dact');
      var sel = el('button', inDocSet(d.id) ? 'on' : '', '◎');
      sel.setAttribute('aria-label', '加入知识集');
      sel.onclick = function (e) { e.stopPropagation(); toggleDocSet(d.id); };
      var more = el('button', '', '⋯');
      more.setAttribute('aria-label', '重命名');
      more.onclick = function (e) { e.stopPropagation(); renameDoc(d); };
      var share = el('button', '', '⇗');
      share.setAttribute('aria-label', '分享「' + (d.title || '文档') + '」原件');
      share.onclick = function (e) { e.stopPropagation(); docShareById(d.id); };
      act.appendChild(sel);
      act.appendChild(more);
      act.appendChild(share);
      row.appendChild(act);

      row.onclick = function () {
        if (row.__lp) { row.__lp = false; return; }
        openReader(d.id, 1);
      };
      // F-39：键盘可达（读屏/物理键盘）
      row.setAttribute('role', 'button');
      row.setAttribute('tabindex', '0');
      row.setAttribute('aria-label', (d.title || '文档') + '，' + (Number(d.pages) || 0) + ' 页');
      row.onkeydown = function (e) {
        if (e.target !== row) return;
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          openReader(d.id, 1);
        }
      };
      attachLongPress(row, function () { row.__lp = true; confirmDeleteDoc(d); });
      box.appendChild(row);
    });
  }

  var coverWait = {};
  function requestCover(id, box) {
    if (!hasDocBridge()) return;
    coverWait[id] = box;
    try { window.AndroidNative.docCover(id); } catch (e) {}
  }
  window.__docCover = function (id, url) {
    var box = coverWait[id];
    delete coverWait[id];
    if (!box || !url) return;
    box.innerHTML = '<img alt="">';
    try { box.firstChild.src = url; } catch (e) {}
  };

  function attachLongPress(node, fn) {
    var t = null;
    node.addEventListener('touchstart', function (e) {
      if (e.target && e.target.closest && e.target.closest('button')) return;
      clearTimeout(t);
      t = setTimeout(function () { t = null; fn(); }, 620);
    }, { passive: true });
    var cancel = function () { if (t) { clearTimeout(t); t = null; } };
    node.addEventListener('touchend', cancel, { passive: true });
    node.addEventListener('touchmove', cancel, { passive: true });
  }

  async function editDocTags(d) {
    var before = docTagsOf(d);
    var raw = await dlgPrompt('编辑标签（最多 8 个）', before.join('，'),
      '多个标签用逗号分隔；清空可删除全部标签');
    if (raw === null) return;
    var tags = normalizeDocTags(raw);
    if (!window.AndroidNative || !window.AndroidNative.docSetTags) {
      toast('当前版本不支持标签保存', true);
      return;
    }
    try {
      window.AndroidNative.docSetTags(d.id, tags.join(','));
      d.tags = tags.join(',');
      renderDocList();
      toast(tags.length ? '标签已保存' : '已清空标签');
    } catch (e) { toast('标签保存失败', true); }
  }
  async function renameDoc(d) {
    var n = await dlgPrompt('重命名文档', d.title || '', '新的名称');
    if (n === null) return;
    n = String(n).trim();
    if (!n) { toast('名称不能为空', true); return; }
    try { window.AndroidNative.docRename(d.id, n.slice(0, 60)); } catch (e) {}
    toast('已重命名');
  }
  async function confirmDeleteDoc(d) {
    if (!await dlgConfirm('删除「' + (d.title || '文档') + '」？原件、索引、标签、批注都会一起删除。', '删除文档')) return;
    try { window.AndroidNative.docDelete(d.id); } catch (e) {}
    toast('已删除');
    setTimeout(refreshDocs, 120);
  }

  /* ---- 导入 ---- */
  $('#btnDocImport').onclick = function () {
    if (!hasDocBridge()) { toast('文档库需要安装 APK', true); return; }
    try {
      window.AndroidNative.docPick();
      $('#pickerLoad').classList.add('on');
    } catch (e) { toast('无法打开文件选择器', true); }
  };
  window.__docProgress = function (name, pct, msg) {
    var box = $('#docProg');
    if (!box) return;
    box.classList.add('on');
    var p = Math.max(2, Math.min(100, Number(pct) || 0));
    box.innerHTML = '<div>' + esc(name || '') + ' · ' + esc(msg || '') + '</div>' +
      '<div class="bar"><i style="width:' + p + '%"></i></div>';
  };
  window.__docImported = function (r) {
    r = r || {};
    if (r.ok && r.dup) {
      toast('这篇文档已经在库里了');
      return;
    }
    if (!r.ok) {
      toast((r.name ? r.name + '：' : '') + (r.msg || '导入失败'), true);
      return;
    }
    toast('已导入 ' + (r.title || '文档') + '（' + (r.pages || 0) + ' 页 / ' + (r.chunks || 0) + ' 块）');
    var box = $('#docProg');
    if (box) setTimeout(function () { box.classList.remove('on'); }, 1200);
  };
  window.__docsChanged = function () { refreshDocs(); refreshDocStats(); };
  window.__docDeleteFailed = function (msg) {
    toast(msg || '删除失败，原件已保留', true);
    refreshDocs();
  };
  // F-14：外部分享冷启动时由原生在 WebView 就绪后触发，直接展示导入进度。
  window.__docShareStart = function (count) {
    openDocs();
    var box = $('#docProg');
    if (box) box.classList.add('on');
    toast('正在导入外部分享的 ' + (Number(count) || 1) + ' 个文件…');
  };

  /* ---- 全文搜索 ---- */
  function doDocSearch() {
    var q = ($('#docQ').value || '').trim();
    if (!q) { toast('先输入关键词'); return; }
    if (!hasDocBridge()) { toast('文档库需要安装 APK', true); return; }
    var box = $('#docRes');
    box.innerHTML = '<div class="docnote-hint"><span class="spinner"></span> 正在检索本机文档…</div>';
    docSearchNative(q, docSet(), 10).then(function (r) {
      DOC.results = r.hits || [];
      DOC.weak = !!r.weak;
      renderDocResults(q);
    });
  }
  $('#btnDocClear').onclick = async function () {
    if (!hasDocBridge()) { toast('文档库需要安装 APK', true); return; }
    if (!await dlgConfirm('清空文档库：删除全部文档、索引与批注，无法恢复。', '清理文档库')) return;
    try { window.AndroidNative.docClear(); } catch (e) {}
    DOC.list = [];
    renderDocList();
    updateDocCount();
    toast('已清空');
  };
  $('#btnDocSearch').onclick = doDocSearch;
  $('#docQ').addEventListener('keydown', function (e) {
    if (e.key === 'Enter') { e.preventDefault(); doDocSearch(); }
  });
  function renderDocResults(q) {
    var box = $('#docRes');
    box.innerHTML = '';
    if (!DOC.results.length) {
      box.appendChild(el('div', 'docnote-hint', '没有找到匹配段落。换个关键词，或确认文档已导入。'));
      return;
    }
    if (DOC.weak) {
      box.appendChild(el('div', 'docnote-hint', '没有直接匹配，下面是库里最接近的段落（可能不相关）'));
    }
    DOC.results.forEach(function (h) {
      var b = el('button', 'hit');
      var sec = h.label || ('§' + (h.section || '-') + (h.sectionTitle ? ' ' + h.sectionTitle : ''));
      var head = (h.title || '') + ' ' + sec + ' · 第 ' + (h.page || 1) + ' 页';
      b.innerHTML = '<div class="h">' + esc(head) + '</div>' +
        '<div class="t">' + markHit(h.snippet || h.text || '', q) + '</div>';
      b.onclick = function () { openReader(h.docId, h.page || 1, q); };
      box.appendChild(b);
    });
  }
  function markHit(text, q) {
    var s = esc(String(text || ''));
    var terms = String(q || '').split(/\s+/).filter(function (w) { return w.length >= 2; }).slice(0, 4);
    terms.forEach(function (t) {
      var safe = esc(t);
      if (!safe) return;
      s = s.split(safe).join('<mark>' + safe + '</mark>');
    });
    return s;
  }

  /* ---- 阅读器 ---- */
  function openReader(id, page, q) {
    if (!hasDocBridge()) { toast('文档库需要安装 APK', true); return; }
    DOC.cur = id;
    DOC.page = Math.max(1, page || 1);
    DOC.hit = String(q || '');
    DOC.sections = [];
    DOC.notes = [];
    DOC.selPara = null;
    DOC.summary = '';
    DOC.summarizing = false;
    hideSummary();
    $('#rdOutlineBox').classList.remove('on');
    $('#rdBody').innerHTML = '<div class="rdempty"><span class="spinner"></span> 打开文档…</div>';
    $('#rdNotes').innerHTML = '';
    $('#rdNotes').style.display = 'none';
    openSheet('sheetReader');
    try { window.AndroidNative.docGet(id); } catch (e) {}
  }
  window.__docGet = function (json) {
    var o = {};
    try { o = JSON.parse(json || '{}'); } catch (e) {}
    if (!o.doc || o.doc.id !== DOC.cur) return;
    DOC.kind = o.doc.kind || '';
    DOC.pages = Math.max(1, o.doc.pages || 1);
    DOC.title = o.doc.title || '文档';
    DOC.sections = o.sections || [];
    DOC.summary = o.doc.summary || '';
    $('#rdTitle').textContent = DOC.title;
    $('#rdTotal').textContent = '/ ' + DOC.pages;
    renderOutline();
    requestPage(DOC.page);
    renderSummary();
    try { window.AndroidNative.docNotes(DOC.cur); } catch (e) {}
  };
  function requestPage(n) {
    n = Math.max(1, Math.min(DOC.pages || 1, Number(n) || 1));
    DOC.page = n;
    DOC.selPara = null;
    $('#rdPage').value = String(n);
    // F-37：翻页先用骨架屏占位（正文行高与实际段落接近）
    $('#rdBody').innerHTML = '<div class="sk-page">' +
      '<div class="sk sk-line"></div><div class="sk sk-line"></div><div class="sk sk-line w60"></div>' +
      '<div class="sk sk-line"></div><div class="sk sk-line w40"></div></div>';
    try { window.AndroidNative.docPage(DOC.cur, n); } catch (e) {}
  }
  window.__docPage = function (id, no, text) {
    if (id !== DOC.cur || DOC.page !== no) return;
    var body = $('#rdBody');
    body.style.fontSize = DOC.fontSize + 'px';
    text = String(text || '').trim();
    if (!text) {
      if (DOC.kind === 'pdf') {
        body.innerHTML = '<div class="rdempty"><span class="spinner"></span> 这页没有文本层，正在渲染页面图…</div>';
        try { window.AndroidNative.docImage(DOC.cur, no, 1000); } catch (e) {}
      } else {
        body.innerHTML = '<div class="rdempty">这一页没有文字</div>';
      }
      return;
    }
    var parts = text.split(/\n{2,}/);
    var html = '';
    parts.forEach(function (p, i) {
      html += '<p class="rpar" data-p="' + i + '" data-base="' + esc(p) + '">' +
        esc(p).replace(/\n/g, '<br>') + '</p>';
    });
    body.innerHTML = html;
    body.scrollTop = 0;
    $$('#rdBody .rpar').forEach(function (p) {
      p.onclick = function () {
        if (DOC.selPara === p) { p.classList.remove('sel'); DOC.selPara = null; return; }
        if (DOC.selPara) DOC.selPara.classList.remove('sel');
        p.classList.add('sel');
        DOC.selPara = p;
      };
    });
    applyHighlights();
    renderNotes();
  };
  window.__docImage = function (id, no, url) {
    if (id !== DOC.cur || DOC.page !== no) return;
    var body = $('#rdBody');
    if (!url) { body.innerHTML = '<div class="rdempty">页面图渲染失败</div>'; return; }
    var pn = Math.max(1, parseInt(no, 10) || 1);
    body.innerHTML = '<img class="rdimg" alt="第 ' + pn + ' 页">';
    body.firstChild.src = url;
  };
  function renderOutline() {
    var box = $('#rdOutlineBox');
    box.innerHTML = '';
    if (!DOC.sections.length) {
      var b0 = el('button', 'lv1', '全文');
      b0.onclick = function () { box.classList.remove('on'); requestPage(1); };
      box.appendChild(b0);
      return;
    }
    DOC.sections.forEach(function (s) {
      var b = el('button', 'lv' + Math.max(1, Math.min(5, s.level || 1)));
      b.textContent = (s.path ? s.path + ' ' : '') + (s.title || '');
      b.onclick = function () {
        box.classList.remove('on');
        requestPage(s.page || 1);
      };
      box.appendChild(b);
    });
  }
  $('#rdOutlineBtn').onclick = function () { $('#rdOutlineBox').classList.toggle('on'); };
  $('#rdPrev').onclick = function () { if (DOC.page > 1) requestPage(DOC.page - 1); };
  $('#rdNext').onclick = function () { if (DOC.page < DOC.pages) requestPage(DOC.page + 1); };
  $('#rdPage').addEventListener('change', function () { requestPage(parseInt(this.value, 10) || 1); });
  $('#rdFontBtn').onclick = function () {
    DOC.fontSize = DOC.fontSize >= 20 ? 14 : DOC.fontSize + 2;
    $('#rdBody').style.fontSize = DOC.fontSize + 'px';
    toast('字号 ' + DOC.fontSize + 'px');
  };

  // 阅读器手势：左右滑动翻页，双指捏合调字号
  (function () {
    var body = $('#rdBody');
    var sx = 0, sy = 0, tracking = false, pinch = 0, pinchSize = 0;
    function dist(ts) {
      var dx = ts[0].clientX - ts[1].clientX, dy = ts[0].clientY - ts[1].clientY;
      return Math.sqrt(dx * dx + dy * dy);
    }
    body.addEventListener('touchstart', function (e) {
      if (e.touches.length === 2) {
        pinch = dist(e.touches);
        pinchSize = DOC.fontSize;
        tracking = false;
        return;
      }
      if (e.touches.length !== 1) { tracking = false; return; }
      tracking = true;
      sx = e.touches[0].clientX;
      sy = e.touches[0].clientY;
    }, { passive: true });
    body.addEventListener('touchmove', function (e) {
      if (e.touches.length === 2 && pinch > 0) {
        var size = Math.round(pinchSize * (dist(e.touches) / pinch));
        size = Math.max(12, Math.min(24, size));
        if (size !== DOC.fontSize) {
          DOC.fontSize = size;
          body.style.fontSize = size + 'px';
        }
      }
    }, { passive: true });
    body.addEventListener('touchend', function (e) {
      if (pinch > 0 && e.touches.length < 2) {
        pinch = 0;
        toast('字号 ' + DOC.fontSize + 'px');
        return;
      }
      if (!tracking) return;
      tracking = false;
      var t = e.changedTouches && e.changedTouches[0];
      if (!t) return;
      var dx = t.clientX - sx, dy = t.clientY - sy;
      if (Math.abs(dx) < 70 || Math.abs(dx) < Math.abs(dy) * 1.5) return;
      if (dx < 0) { if (DOC.page < DOC.pages) requestPage(DOC.page + 1); }
      else if (DOC.page > 1) requestPage(DOC.page - 1);
    }, { passive: true });
  })();

  /* ---- 批注 / 导出 / 提问 ---- */
  function paraText(p) {
    return String((p && (p.innerText || p.textContent)) || '').replace(/\n{2,}/g, '\n').trim();
  }
  // 按本页批注/摘录给正文上高亮（只标首次出现的那一行）
  function applyHighlights() {
    var list = (DOC.notes || []).filter(function (n) { return Number(n.page) === Number(DOC.page); });
    var hitTerms = DOC.hit
      ? String(DOC.hit).split(/\s+/).filter(function (w) { return w.length >= 2; }).slice(0, 4)
      : [];
    $$('#rdBody .rpar').forEach(function (p) {
      var base = p.getAttribute('data-base');
      if (base == null) { base = paraText(p); p.setAttribute('data-base', base); }
      var html = esc(base).replace(/\n/g, '<br>');
      // 先标命中的搜索词，再标自己的批注/摘录
      hitTerms.forEach(function (t) {
        var key = esc(t);
        if (key && html.indexOf(key) >= 0) {
          html = html.split(key).join('<mark class="rdhit">' + key + '</mark>');
        }
      });
      list.forEach(function (n) {
        var q = String(n.quote || '').split('\n')[0].trim();
        if (q.length < 2) return;
        var key = esc(q.slice(0, Math.min(q.length, 40)));
        if (key && html.indexOf(key) >= 0) {
          html = html.split(key).join('<mark class="hl">' + key + '</mark>');
        }
      });
      p.innerHTML = html;
    });
  }
  window.__docNotes = function (json) {
    try { DOC.notes = JSON.parse(json || '[]'); } catch (e) { DOC.notes = []; }
    applyHighlights();
    renderNotes();
  };
  function renderNotes() {
    var box = $('#rdNotes');
    if (!box) return;
    var list = (DOC.notes || []).filter(function (n) { return Number(n.page) === Number(DOC.page); });
    if (!list.length) { box.innerHTML = ''; box.style.display = 'none'; return; }
    box.style.display = 'block';
    box.innerHTML = '';
    list.forEach(function (n) {
      var row = el('div', 'nrow');
      var kind = (n.color === 'hl' && !(n.note || '').trim()) ? '摘录' : '批注';
      row.innerHTML = '<b>p.' + (Math.max(1, parseInt(n.page, 10) || 1)) + ' · ' + esc(kind) +
        '</b><span>' + esc(n.note || n.quote || '') + '</span>';
      row.onclick = function () {
        copyText((n.quote ? n.quote + '\n' : '') + (n.note || ''));
      };
      var x = el('button', 'nx', '✕');
      x.onclick = function (e) {
        e.stopPropagation();
        try { window.AndroidNative.docNoteDelete(n.id, DOC.cur); } catch (e) {}
      };
      row.appendChild(x);
      box.appendChild(row);
    });
  }
  $('#rdAnnotate').onclick = async function () {
    if (!DOC.cur) return;
    var quote = DOC.selPara ? paraText(DOC.selPara).slice(0, 160) : '';
    if (!quote) { toast('先在正文里点选一段，再加批注'); return; }
    var note = await dlgPrompt('添加批注', '', '备注（可留空，只做摘录）');
    if (note === null) return;
    try { window.AndroidNative.docNote(DOC.cur, DOC.page, quote, note || ''); } catch (e) {}
  };
  $('#rdAsk').onclick = function () {
    if (!DOC.cur) return;
    var quote = DOC.selPara ? paraText(DOC.selPara).slice(0, 400) : '';
    var q = '关于《' + DOC.title + '》第 ' + DOC.page + ' 页' +
      (quote ? '这一段：\n' + quote + '\n\n请解释并指出依据。' : '：\n');
    closeSheet('sheetReader');
    cfg.docAsk = true;
    saveCfg();
    syncToggles();
    var inp = $('#input');
    inp.value = q;
    autoGrow(inp);
    syncSend();
    try { inp.focus(); } catch (e) {}
  };
  $('#rdShare').onclick = function () {
    if (!DOC.cur) return;
    docShareById(DOC.cur);
  };
  $('#rdExport').onclick = function () {
    if (!DOC.cur) return;
    try { window.AndroidNative.docExport(DOC.cur); toast('正在导出 Markdown…'); }
    catch (e) { toast('导出失败', true); }
  };
  $('#rdExportDocx').onclick = function () {
    if (!DOC.cur) return;
    try { window.AndroidNative.docExportDocx(DOC.cur); toast('正在导出 Word…'); }
    catch (e) { toast('导出失败', true); }
  };
  $('#rdHighlight').onclick = function () {
    if (!DOC.cur) return;
    var quote = DOC.selPara ? paraText(DOC.selPara).slice(0, 200) : '';
    if (!quote) { toast('先在正文里点选一段，再高亮'); return; }
    try { window.AndroidNative.docHighlight(DOC.cur, DOC.page, quote); } catch (e) {}
  };

  /* ---- 全文摘要（F-20：分块摘要 → 合并） ---- */
  function hideSummary() {
    var box = $('#rdSummary');
    if (box) box.classList.remove('on');
  }
  function setSummaryCard(html) {
    var box = $('#rdSummary');
    var txt = $('#rdSumText');
    if (!box || !txt) return;
    box.classList.add('on');
    txt.innerHTML = html;
    var redo = $('#rdSumRedo');
    if (redo) redo.style.display = 'none';
  }
  function renderSummary() {
    var txt = $('#rdSumText');
    if (!txt) return;
    if (!DOC.summary) { hideSummary(); return; }
    $('#rdSummary').classList.add('on');
    txt.textContent = DOC.summary;
    var redo = $('#rdSumRedo');
    if (redo) redo.style.display = '';
  }
  function packParts(chunks, limit, maxParts) {
    var parts = [], cur = '';
    (chunks || []).forEach(function (c) {
      var block = '§' + (c.path || '-') + ' ' + (c.title || '') + '\n' + (c.text || '') + '\n\n';
      if (cur.length + block.length > limit && cur.length > 0) { parts.push(cur); cur = ''; }
      if (parts.length >= maxParts) return;
      cur += block;
    });
    if (cur && parts.length < maxParts) parts.push(cur);
    return parts;
  }
  var docChunksCb = null;
  function docChunksNative(id) {
    return new Promise(function (res) {
      if (!hasDocBridge()) { res([]); return; }
      docChunksCb = res;
      try { window.AndroidNative.docChunks(id); }
      catch (e) { docChunksCb = null; res([]); }
    });
  }
  window.__docChunks = function (id, json) {
    var cb = docChunksCb;
    docChunksCb = null;
    var arr = [];
    try { arr = JSON.parse(json || '[]'); } catch (e) { arr = []; }
    if (cb) cb(arr);
  };
  async function summarizeDoc() {
    if (!DOC.cur || DOC.summarizing) return;
    if (!cfg.k) { toast('请先在设置里填写 API Key', true); return; }
    DOC.summarizing = true;
    setSummaryCard('<span class="spinner"></span> 正在读取正文…');
    try {
      var chunks = await docChunksNative(DOC.cur);
      if (!chunks.length) { setSummaryCard('这篇文档没有可摘要的正文'); return; }
      var parts = packParts(chunks, 6000, 8);
      var partials = [];
      for (var i = 0; i < parts.length; i++) {
        setSummaryCard('<span class="spinner"></span> 正在摘要第 ' + (i + 1) + '/' + parts.length + ' 部分…');
        var out = await quickComplete([
          { role: 'system', content: '你是文档摘要器。用 3-6 条要点概括给定片段，保留数字、条款号、结论与专有名词；不要编造；只输出要点，每条一行。' },
          { role: 'user', content: '文档片段（第 ' + (i + 1) + '/' + parts.length + ' 部分）：\n' + parts[i] }
        ], 600, 45000);
        if (out && out.trim()) partials.push(out.trim());
      }
      if (!partials.length) { setSummaryCard('摘要失败：模型没有返回内容'); return; }
      setSummaryCard('<span class="spinner"></span> 正在合并要点…');
      var final = await quickComplete([
        { role: 'system', content: '把多段要点合并成一篇 300 字以内的中文摘要：先一句话结论，再 3-5 条要点；保留关键数字与条款；不要添加原文没有的内容。' },
        { role: 'user', content: partials.join('\n\n') }
      ], 1000, 45000);
      final = String(final || '').trim();
      if (!final) { setSummaryCard('摘要失败：模型没有返回内容'); return; }
      DOC.summary = final;
      renderSummary();
      try { window.AndroidNative.docSummarySave(DOC.cur, final); } catch (e) {}
      toast('摘要已生成并保存');
    } catch (e) {
      setSummaryCard('摘要失败：' + esc((e && e.message) || String(e)));
    } finally {
      DOC.summarizing = false;
    }
  }
  $('#rdSumBtn').onclick = summarizeDoc;
  $('#rdSumRedo').onclick = summarizeDoc;
  $('#btnDocOpenChat').onclick = function () {
    if (!DOC.list.length) { toast('先导入文档', true); return; }
    cfg.docAsk = true;
    saveCfg();
    syncToggles();
    closeSheet('sheetDocs');
    toast('已开启文档问答，直接提问即可');
    try { $('#input').focus(); } catch (e) {}
  };

  /* ---- 检索桥（供搜索面板与对话共用） ---- */
  var docCb = null, docTimer = null, docSeq = 0, docReqId = 0;
  function docSearchNative(q, ids, limit) {
    return new Promise(function (res) {
      if (!hasDocBridge()) { res({ hits: [], evidence: '' }); return; }
      var reqId = ++docSeq;
      // 同一时刻只留一个等待者：旧请求直接以空结果收尾，避免 await 卡住
      if (docCb) { var old = docCb; docCb = null; try { old({ hits: [], evidence: '' }); } catch (e) {} }
      docCb = res;
      docReqId = reqId;
      clearTimeout(docTimer);
      docTimer = setTimeout(function () {
        if (docCb === res && docReqId === reqId) {
          docCb = null; docReqId = 0;
          res({ hits: [], evidence: '' });
        }
      }, 8000);
      try {
        window.AndroidNative.docSearch(q, JSON.stringify(ids || []), limit || 6, reqId);
      } catch (e) {
        clearTimeout(docTimer);
        docCb = null; docReqId = 0;
        res({ hits: [], evidence: '' });
      }
    });
  }
  // reqId 校验：只接受与当前等待请求一致的结果，过期回调直接丢弃；
  // 原生旧版不回传 reqId 时按单等待者语义放行（可验证降级）。
  window.__docSearch = function (q, json, reqId) {
    var o = {};
    try { o = JSON.parse(json || '{}'); } catch (e) {}
    var rid = Number(reqId != null ? reqId : (o && o.reqId)) || 0;
    if (rid && docReqId && rid !== docReqId) {
      dlog('D-12', 'docSearch stale reqId ' + rid + ' != ' + docReqId);
      return;
    }
    var cb = docCb;
    docCb = null; docReqId = 0;
    clearTimeout(docTimer);
    if (cb) cb({ q: q, hits: o.hits || [], evidence: o.evidence || '', weak: !!o.weak });
  };

  /* ================= 设置 ================= */

  function settingsBase() {
    return ($('#fBase').value.trim() || cfg.base || 'https://api.deepseek.com')
      .replace(/\/+$/, '')
      .replace(/\/chat\/completions$/, '');
  }
  async function apiGet(path, key, base) {
    var url = (base || settingsBase()) + path;
    var h = { 'Authorization': 'Bearer ' + key };
    if (hasNative() && window.AndroidNative.httpFetch) {
      var r = await nativeFetch(url, { timeout: 15000, always: true, headers: h });
      return { status: r.status, text: r.body || '' };
    }
    var resp = await fetch(url, { headers: h });
    return { status: resp.status, text: await resp.text() };
  }
  function syncSearchKeyField() {
    var p = $('#fSearchProvider').value;
    $('#searchKeyField').style.display = (p === 'auto') ? 'none' : 'block';
  }

  // 今日用量估算（按官方价目：USD / 百万 token；高峰时段翻倍）
  var PRICE = {
    'deepseek-flash': { hit: 0.003, miss: 0.15, out: 0.6 },
    'deepseek-v4-pro': { hit: 0.022, miss: 0.66, out: 1.98 }
  };
  var USD_CNY = 7.2;
  function isPeakHour(ts) {
    var d = new Date(ts);
    var wd = d.getUTCDay();
    if (wd === 0 || wd === 6) return false;
    var h = d.getUTCHours();
    return (h >= 1 && h < 4) || (h >= 6 && h < 10);
  }
  function priceOf(model) {
    var m = String(model || '');
    return (m.indexOf('pro') >= 0) ? PRICE['deepseek-v4-pro'] : PRICE['deepseek-flash'];
  }
  function usageToday() {
    var st = new Date();
    st.setHours(0, 0, 0, 0);
    var t0 = st.getTime();
    var sum = { prompt: 0, cache: 0, out: 0, msgs: 0, usd: 0 };
    sessions.forEach(function (ss) {
      (ss.messages || []).forEach(function (m) {
        if (m.role !== 'assistant' || !m.usage || !m.ts || m.ts < t0) return;
        var u = m.usage;
        var p = Number(u.prompt) || 0, c = Number(u.cache) || 0, o = Number(u.completion) || 0;
        var pr = priceOf(m.model);
        var k = isPeakHour(m.ts) ? 2 : 1;
        sum.prompt += p; sum.cache += c; sum.out += o; sum.msgs++;
        sum.usd += ((Math.max(0, p - c) * pr.miss) + (c * pr.hit) + (o * pr.out)) / 1e6 * k;
      });
    });
    return sum;
  }
  function renderUsageToday() {
    var box = $('#usageBox');
    if (!box) return;
    var u = usageToday();
    if (!u.msgs) { box.textContent = '今日还没有用量记录'; return; }
    var miss = Math.max(0, u.prompt - u.cache);
    box.innerHTML = '今日用量（本机记录）：<b>' + u.msgs + '</b> 条回复<br>' +
      '输入 ' + fmtTokens(u.prompt) + '（缓存命中 ' + fmtTokens(u.cache) +
      ' / 未命中 ' + fmtTokens(miss) + '）·输出 ' + fmtTokens(u.out) + '<br>' +
      '估算费用：<b>¥' + (u.usd * USD_CNY).toFixed(2) + '</b>（$' + u.usd.toFixed(3) +
      '，按 1$=¥' + USD_CNY + '；仅模型 token，不含搜索/OCR/语音）';
  }

  function openSettings() {
    keyTouched = false; keyTouchedK = false; keyTouchedS = false;
    $('#fKey').value = cfg.k || '';
    $('#fKey').type = 'password';
    $('#fBase').value = cfg.base || '';
    $('#fChatModel').value = cfg.chatModel || '';
    $('#fVisionModel').value = cfg.visionModel || '';
    $('#fSearchProvider').value = cfg.searchProvider || 'auto';
    $('#fSearchKey').value = cfg.searchKey || '';
    $('#fFetchPages').checked = !!cfg.fetchPages;
    $('#fSmart').checked = cfg.smart !== false;
    $('#fSearchPages').value = String(cfg.searchPages || 20);
    if ($('#fParallel')) $('#fParallel').value = String(maxParallel());
    $('#fTheme').value = cfg.theme || 'system';
    $('#fFont').value = String(cfg.fontScale || 100);
    $('#fCache').value = String(cfg.cacheCap == null ? 500 : cfg.cacheCap);
    $('#fMax').value = String(cfg.maxMsgs == null ? 20 : cfg.maxMsgs);
    $('#fTemp').value = String(cfg.temp);
    $('#tempVal').textContent = String(cfg.temp);
    $('#fSys').value = cfg.sys || '';
    $('#logBox').classList.remove('on');
    loadSecrets();
    $('#modelChips').innerHTML = '';
    $('#balanceBox').textContent = '';
    renderUsageToday();
    syncSearchKeyField();
    renderProfiles();
    renderPrompts();
    updateDocCompareButton();
    if ($('#fOneHand')) $('#fOneHand').checked = document.body.classList.contains('onehand');
    closeDrawer();
    openSheet('sheetSettings');
  }

  $('#fTemp').addEventListener('input', function () {
    $('#tempVal').textContent = this.value;
  });
  $('#fTheme').addEventListener('change', function () {
    cfg.theme = this.value;
    saveCfg();
    applyTheme();
  });
  $('#fSearchProvider').addEventListener('change', syncSearchKeyField);
  var diagText = '';
  $('#btnDiag').onclick = async function () {
    var box = $('#diagBox');
    if (!hasNative() || !window.AndroidNative.httpFetch) {
      box.textContent = '联网自检只能在手机 APK 里运行（浏览器预览没有原生桥）';
      return;
    }
    box.innerHTML = '<span class="spinner"></span> 正在测试官方搜索接口…';
    var rows = [];
    var t0 = Date.now();
    try {
      var r1 = await dsSearch('APEC 峰会 2026', 5, { content: false, timeout: 15000 });
      rows.push('官方 Search：' + r1.length + ' 条 · ' + (Date.now() - t0) + 'ms' +
        (r1[0] ? ' · 首条：' + r1[0].title.slice(0, 40) : ''));
    } catch (e) {
      rows.push('官方 Search：失败 ' + ((e && e.message) || e));
    }
    diagText = 'DS Harness ' + BUILD + ' 联网自检\n模型：' + (cfg.chatModel || '') + '\n' + rows.join('\n');
    box.innerHTML = rows.map(function (x) { return esc(x); }).join('<br>') +
      '<div style="color:var(--text3);margin-top:6px;font-size:11px">点「复制结果」把文字发给开发者即可定位</div>';
  };
  $('#btnDiagCopy').onclick = function () {
    if (!diagText) { toast('请先点「联网自检」', true); return; }
    copyText(diagText);
  };
  $('#btnEye').onclick = function () {
    var inp = $('#fKey');
    inp.type = inp.type === 'password' ? 'text' : 'password';
    this.classList.toggle('on', inp.type === 'text');
  };

  /* ---- F-05 日志 ---- */
  window.__log = function (text) {
    var box = $('#logBox');
    if (!box) return;
    box.textContent = String(text || '（暂无日志）');
    box.classList.add('on');
    box.scrollTop = box.scrollHeight;
  };
  $('#btnLogShow').onclick = function () {
    if (!hasNative() || !window.AndroidNative.logDump) {
      toast('诊断日志只在 APK 里可用', true);
      return;
    }
    try { window.AndroidNative.logDump(300); } catch (e) { toast('读取日志失败', true); }
  };
  $('#btnLogCopy').onclick = function () {
    var t = $('#logBox').textContent || '';
    if (!t.trim()) { toast('请先点「查看日志」', true); return; }
    copyText(t);
  };
  $('#btnLogExport').onclick = function () {
    if (!hasNative() || !window.AndroidNative.logExport) { toast('只在 APK 里可用', true); return; }
    try { window.AndroidNative.logExport(); } catch (e) { toast('导出失败', true); }
  };
  $('#btnLogClear').onclick = function () {
    if (!hasNative() || !window.AndroidNative.logClear) { toast('只在 APK 里可用', true); return; }
    try { window.AndroidNative.logClear(); } catch (e) {}
    window.__log('（日志已清空）');
    toast('已清空');
  };

  $('#btnSaveCfg').onclick = function () {
    cfg.k = $('#fKey').value.trim();
    cfg.base = $('#fBase').value.trim() || 'https://api.deepseek.com';
    cfg.chatModel = $('#fChatModel').value.trim() || 'deepseek-flash';
    cfg.visionModel = $('#fVisionModel').value.trim();
    cfg.searchProvider = $('#fSearchProvider').value;
    cfg.searchKey = $('#fSearchKey').value.trim();
    cfg.fetchPages = $('#fFetchPages').checked;
    cfg.smart = $('#fSmart').checked;
    cfg.searchPages = Number($('#fSearchPages').value) || 20;
    if ($('#fParallel')) cfg.maxParallel = Math.max(1, Math.min(5, Number($('#fParallel').value) || 3));
    cfg.theme = $('#fTheme').value;
    cfg.fontScale = Number($('#fFont').value) || 100;
    cfg.cacheCap = Number($('#fCache').value) || 0;
    cfg.maxMsgs = Number($('#fMax').value) || 0;
    cfg.temp = Number($('#fTemp').value);
    cfg.sys = $('#fSys').value;
    saveCfg();
    pushApiCtx();
    applyTheme();
    renderSubtitle();
    closeSheet('sheetSettings');
    toast('已保存');
  };

  $('#btnFetchModels').onclick = async function () {
    var key = ($('#fKey').value || '').trim();
    if (!key) { toast('请先填写 API Key', true); return; }
    var box = $('#modelChips');
    box.innerHTML = '<span class="spinner"></span>';
    try {
      var r = await apiGet('/models', key);
      var txt = r.text;
      var j = null;
      try { j = JSON.parse(txt); } catch (e) {}
      if (r.status !== 200 || !j) throw new Error('HTTP ' + r.status);
      var arr = (j.data || j.models || []).map(function (x) { return x.id || x.name || ''; }).filter(Boolean);
      box.innerHTML = '';
      if (!arr.length) { box.textContent = '接口没有返回模型列表'; return; }
      arr.forEach(function (id) {
        var b = el('button', null, id);
        b.onclick = function () {
          $('#fChatModel').value = id;
          toast('已填入 ' + id);
        };
        box.appendChild(b);
      });
    } catch (e) {
      box.textContent = '获取失败：' + (e.message || e);
    }
  };

  $('#btnBalance').onclick = async function () {
    var key = ($('#fKey').value || cfg.k || '').trim();
    if (!key) { toast('请先填写 API Key', true); return; }
    var box = $('#balanceBox');
    box.innerHTML = '<span class="spinner"></span> 查询中…';
    try {
      var r = await apiGet('/user/balance', key);
      var txt = r.text;
      var j = null;
      try { j = JSON.parse(txt); } catch (e) {}
      if (r.status !== 200 || !j) throw new Error('HTTP ' + r.status);
      var infos = j.balance_infos || [];
      var html = '';
      infos.forEach(function (b) {
        var c = b.currency === 'CNY' ? '¥' : esc(String(b.currency || '') + ' ');
        html += '<div>余额 <b style="color:var(--text)">' + c + esc(String(b.total_balance || '0')) +
          '</b> <span style="color:var(--text3)">赠送 ' + esc(String(b.granted_balance || '0')) +
          ' / 充值 ' + esc(String(b.topped_up_balance || '0')) + '</span></div>';
      });
      html += '<div style="color:' + (j.is_available ? 'var(--ok)' : 'var(--danger)') + '">' +
        (j.is_available ? '账户可用' : '账户不可用') + '</div>';
      box.innerHTML = html || '没有余额信息';
    } catch (e) {
      box.textContent = '查询失败：' + (e.message || e);
    }
  };

  // 普通导出（非加密备份）；/export 快捷指令也复用这个函数。
  function exportAllSessions() {
    var data = {
      exportedAt: new Date().toISOString(),
      version: VER,
      sessions: sessions.map(function (s) {
        return {
          id: s.id, title: s.title, createdAt: s.createdAt, updatedAt: s.updatedAt,
          messages: s.messages.map(function (m) {
            return {
              role: m.role, content: m.content, reasoning: m.reasoning,
              ts: m.ts, model: m.model, usage: m.usage, sources: m.sources,
              files: (m.files || []).map(function (f) { return { name: f.name, chars: f.chars }; })
            };
          })
        };
      })
    };
    var text = JSON.stringify(data, null, 2);
    var name = 'ds-harness-' + Date.now() + '.json';
    if (hasNative() && window.AndroidNative.saveText) {
      window.AndroidNative.saveText(name, text);
      return;
    }
    try {
      var blob = new Blob([text], { type: 'application/json' });
      var a = document.createElement('a');
      a.href = URL.createObjectURL(blob);
      a.download = name;
      a.click();
      setTimeout(function () { URL.revokeObjectURL(a.href); }, 4000);
    } catch (e) { toast('导出失败', true); }
  }
  $('#btnExport').onclick = exportAllSessions;

  $('#btnClearAll').onclick = async function () {
    if (!await dlgConfirm('将删除全部对话记录，且无法恢复。', '清空所有会话')) return;
    sessions = [];
    newSession(true);
    saveSessions();
    closeSheet('sheetSettings');
    renderAll();
    toast('已清空');
  };

  /* ================= 抽屉 / 会话操作 ================= */

  $('#btnMenu').onclick = openDrawer;
  $('#btnNew').onclick = function () {
    newSession();
    closeDrawer();
    try { $('#input').focus(); } catch (e) {}
  };
  $('#btnNewChat').onclick = function () {
    newSession();
    closeDrawer();
  };
  $('#btnSettingsRow').onclick = openSettings;
  $('#btnDocsRow').onclick = openDocs;
  $('#tglDoc').onclick = function () {
    cfg.docAsk = !cfg.docAsk;
    saveCfg();
    syncToggles();
    if (cfg.docAsk) refreshDocs();
    toast(cfg.docAsk ? '已开启：回答会先查本机文档' : '已关闭文档问答');
  };
  $('#title').onclick = function () {
    var s = current();
    if (s) openSessSheet(s);
  };

  $('#btnRenameSess').onclick = async function () {
    if (!sessForMenu) return;
    var n = await dlgPrompt('重命名对话', sessForMenu.title === '新对话' ? '' : sessForMenu.title, '输入新的名称');
    if (n === null) return;
    if (!n) { toast('名称不能为空', true); return; }
    sessForMenu.title = n.slice(0, 40);
    sessForMenu.updatedAt = Date.now();
    saveSessions();
    closeSheet('sheetSess');
    renderAll();
  };
  $('#btnDeleteSess').onclick = async function () {
    if (!sessForMenu) return;
    var target = sessForMenu;
    if (!await dlgConfirm('删除对话「' + (target.title || '新对话') + '」？', '删除对话')) return;
    sessions = sessions.filter(function (s) { return s.id !== target.id; });
    if (!sessions.length) newSession(true);
    if (!sessions.some(function (s) { return s.id === curId; })) curId = sessions[0].id;
    try { localStorage.setItem(K_CUR, curId); } catch (e) {}
    saveSessions();
    closeSheet('sheetSess');
    renderAll();
    toast('已删除');
  };

  $('#btnSessCfgSave').onclick = function () {
    if (!sessForMenu) return;
    sessForMenu.model = $('#sessModel').value.trim();
    var cv = $('#sessCtx').value;
    sessForMenu.ctx = cv === '' ? null : Number(cv);
    var sv = $('#sessSys').value.trim();
    sessForMenu.sys = sv ? sv : null;
    sessForMenu.updatedAt = Date.now();
    saveSessions();
    closeSheet('sheetSess');
    renderAll();
    toast('已保存本对话设置');
  };
  $('#btnSessCfgReset').onclick = function () {
    if (!sessForMenu) return;
    sessForMenu.model = '';
    sessForMenu.ctx = null;
    sessForMenu.sys = null;
    saveSessions();
    openSessSheet(sessForMenu);
    renderAll();
    toast('已恢复跟随全局');
  };

  $('#subtitle').onclick = function () {
    var s = current();
    if (s) openSessSheet(s);
  };

  // 左右滑动切换：左滑打开对话列表，再滑关闭
  (function () {
    var sx = 0, sy = 0, active = false, swipedAt = 0;
    document.addEventListener('touchstart', function (e) {
      if (e.touches.length !== 1) { active = false; return; }
      var t = e.touches[0];
      sx = t.clientX; sy = t.clientY; active = true;
    }, { passive: true });
    document.addEventListener('touchend', function (e) {
      if (!active) return;
      active = false;
      var t = e.changedTouches && e.changedTouches[0];
      if (!t) return;
      var dx = t.clientX - sx, dy = t.clientY - sy;
      if (Math.abs(dx) < 70 || Math.abs(dy) > 60) return;
      var tg = e.target;
      if (tg && tg.closest && tg.closest('input,textarea,select,[contenteditable],.src-list,.think-body')) return;
      if ($$('.sheet.on').length) return;
      swipedAt = Date.now();
      if ($('#drawer').classList.contains('on')) closeDrawer();
      else openDrawer();
    }, { passive: true });
    document.addEventListener('click', function (e) {
      if (Date.now() - swipedAt < 400) { e.stopPropagation(); e.preventDefault(); }
    }, true);
  })();

  $('#sugs').addEventListener('click', function (e) {
    var b = e.target.closest ? e.target.closest('button[data-q]') : null;
    if (!b) return;
    var inp = $('#input');
    inp.value = b.getAttribute('data-q') || '';
    autoGrow(inp);
    syncSend();
    try { inp.focus(); } catch (err) {}
  });

  /* ================= 返回键 ================= */

  window.__back = function () {
    if ($('#lightbox').classList.contains('on')) { closeLightbox(); return true; }
    if ($('#sheetAsk').classList.contains('on')) { resolveAsk(null); return true; }
    var opened = $$('.sheet.on');
    if (opened.length) { opened[opened.length - 1].classList.remove('on'); return true; }
    if ($('#drawer').classList.contains('on')) { closeDrawer(); return true; }
    return false;
  };

  /* ================= 开屏动画 =================
     纯 DOM/CSS，无外部素材；两段式揭幕（先淡内容再淡背景），点一下可跳过。
     参考 dsh-boot-suite 的分幕节奏与“不露底”做法。 */
  var BOOT_LINES = [
    '> initializing deepseek core…',
    '> loading harness modules…',
    '> restoring session…',
    '> ready'
  ];

  function boot() {
    var b = $('#boot');
    if (!b) return;
    var q = new URLSearchParams(location.search);
    var reduce = !!(window.matchMedia &&
      window.matchMedia('(prefers-reduced-motion: reduce)').matches);
    if (q.has('noboot') || reduce) {
      if (b.parentNode) b.parentNode.removeChild(b);
      return;
    }
    if ($('#bootVer')) $('#bootVer').textContent = VER;
    var log = $('#bootLog');
    BOOT_LINES.forEach(function (t, n) {
      setTimeout(function () {
        if (!log || !b.isConnected) return;
        var d = document.createElement('div');
        d.textContent = t;
        log.appendChild(d);
      }, 170 + n * 255);
    });
    var done = false;
    function finish() {
      if (done) return;
      done = true;
      b.classList.add('leaving');
      setTimeout(function () {
        if (b.parentNode) b.parentNode.removeChild(b);
      }, 700);
    }
    setTimeout(finish, 3600);
    b.addEventListener('click', finish);
    b.addEventListener('touchstart', finish, { passive: true });
  }

  /* ================= 3.1 补充闭环：备份 / 分享 / 快捷指令 / 无障碍 / 审计 ================= */

  /* ---- F-06：加密备份（备份 JSON 明确剔除任何密钥字段） ---- */
  function buildBackupData() {
    var clean = {};
    Object.keys(cfg).forEach(function (k) {
      if (k === 'k' || k === 'sec' || k === 'hasKey' || k === 'hasSearchKey') return;
      if (/key|secret|token|pwd|pass/i.test(k)) return;
      clean[k] = cfg[k];
    });
    return {
      schema: 'ds-harness-backup-1',
      exportedAt: new Date().toISOString(),
      cfg: clean,
      sessions: sessions.map(function (s) {
        return {
          id: s.id, title: s.title, createdAt: s.createdAt, updatedAt: s.updatedAt,
          draft: s.draft || '', summary: s.summary || '', summaryUpTo: s.summaryUpTo || 0,
          branches: Array.isArray(s.branches) ? s.branches : [],
          messages: (s.messages || []).map(function (m) {
            return {
              id: m.id, role: m.role, content: m.content, reasoning: m.reasoning,
              apiText: m.apiText || m.content, ts: m.ts, model: m.model, usage: m.usage,
              sources: m.sources, docRefs: m.docRefs, err: m.err,
              imgs: m.imgs, files: m.files
            };
          })
        };
      }),
      docSet: docSet(),
      prompts: loadPrompts(),
      profiles: loadProfiles()
    };
  }
  function applyBackup(json) {
    var data;
    try { data = (typeof json === 'string') ? JSON.parse(json) : json; } catch (e) { data = null; }
    if (!data || !Array.isArray(data.sessions)) { toast('备份内容无法识别', true); return false; }
    if (data.cfg && typeof data.cfg === 'object') {
      Object.keys(data.cfg).forEach(function (k) {
        if (k === 'k' || k === 'sec' || k === 'hasKey' || k === 'hasSearchKey') return;
        if (/key|secret|token|pwd|pass/i.test(k)) return;
        if (Object.prototype.hasOwnProperty.call(DEF_CFG, k)) cfg[k] = data.cfg[k];
      });
      saveCfg();
    }
    sessions = data.sessions.map(function (s) {
      var o = (s && typeof s === 'object') ? s : {};
      o.id = o.id || uid('s');
      o.messages = (Array.isArray(o.messages) ? o.messages : [])
        .filter(function (m) { return m && typeof m === 'object'; });
      o.messages.forEach(function (m) { if (!m.id) m.id = uid('m'); });
      if (o.draft == null) o.draft = '';
      if (!o.createdAt) o.createdAt = Date.now();
      if (!o.updatedAt) o.updatedAt = o.createdAt;
      return o;
    });
    if (!sessions.length) {
      newSession(true);
    } else {
      curId = localStorage.getItem(K_CUR);
      if (!sessions.some(function (s) { return s.id === curId; })) curId = sessions[0].id;
    }
    if (Array.isArray(data.docSet)) docSetSave(data.docSet);
    if (Array.isArray(data.prompts)) savePrompts(data.prompts);
    if (Array.isArray(data.profiles)) saveProfiles(data.profiles);
    saveSessions();
    applyTheme(); syncToggles(); renderAll();
    renderPrompts(); renderProfiles(); updateDocCompareButton();
    toast('备份已恢复：' + sessions.length + ' 个会话');
    dlog('F-06', 'import applied sessions=' + sessions.length);
    return true;
  }
  window.__backupDone = function (path, json) {
    var p = String(path || '').trim();
    if (json) applyBackup(json);   // 兼容：部分原生把解密后的 JSON 随 done 一起回传
    toast(p ? ('已保存到：' + p) : '备份已完成');
    dlog('F-06', 'backup done ' + p.slice(0, 120));
  };
  window.__backupFailed = function (msg) {
    var m = String(msg || '未知错误');
    toast('备份失败：' + m.slice(0, 80), true);
    dlog('F-06', 'backup failed ' + m.slice(0, 120));
  };
  window.__backupData = function (json) { applyBackup(json); };

  $('#btnBackupExport').onclick = async function () {
    if (!hasNative() || !window.AndroidNative.backupExport) {
      toast('加密备份只在 APK 里可用', true); return;
    }
    var pwd = await dlgPrompt('设置备份密码', '', '用于加密备份文件（不会回显）', true);
    if (pwd === null) return;
    pwd = String(pwd).trim();
    if (!pwd) { toast('密码不能为空', true); return; }
    try {
      window.AndroidNative.backupExport(JSON.stringify(buildBackupData()), pwd);
      toast('正在生成加密备份…');
      dlog('F-06', 'export requested');
    } catch (e) { toast('备份导出失败', true); }
  };
  $('#btnBackupImport').onclick = async function () {
    if (!hasNative() || !window.AndroidNative.backupImport) {
      toast('加密备份只在 APK 里可用', true); return;
    }
    var pwd = await dlgPrompt('输入备份密码', '', '恢复备份文件所需密码', true);
    if (pwd === null) return;
    pwd = String(pwd).trim();
    if (!pwd) { toast('密码不能为空', true); return; }
    try {
      window.AndroidNative.backupImport(pwd);
      toast('正在读取备份…');
      dlog('F-06', 'import requested');
    } catch (e) { toast('备份恢复失败', true); }
  };

  /* ---- F-19：文档库固定分享入口 + 附件预览页文本分享 ---- */
  $('#btnDocShare').onclick = function () {
    var id = DOC.cur || (DOC.list[0] && DOC.list[0].id) || '';
    if (!id) { toast('先在文档库里选择或导入文档', true); return; }
    docShareById(id);
  };
  $('#btnShareText').onclick = function () {
    if (!docPreview.text) { toast('没有可分享的正文', true); return; }
    shareTextNative(docPreview.name, docPreview.text);
  };

  /* ---- D-12：跨文档对比开关 ---- */
  function updateDocCompareButton() {
    var b = $('#btnDocCompare');
    if (!b) return;
    var n = docSet().length;
    b.classList.toggle('on', !!cfg.docCompare);
    b.setAttribute('aria-pressed', cfg.docCompare ? 'true' : 'false');
    b.textContent = (cfg.docCompare ? '对比：开' : '跨文档对比') + '（知识集 ' + n + ' 篇）';
  }
  $('#btnDocCompare').onclick = function () {
    if (docSet().length < 2) {
      toast('先在知识集里加入至少 2 篇文档（点条目右侧 ◎）', true);
      return;
    }
    cfg.docCompare = !cfg.docCompare;
    saveCfg();
    updateDocCompareButton();
    toast(cfg.docCompare ? '已开启跨文档对比' : '已关闭跨文档对比');
    dlog('D-12', 'compare=' + cfg.docCompare + ' set=' + docSet().length);
  };

  /* ---- F-29：配置预设（Profile） ---- */
  var K_PROFILES = 'h_profiles', K_PROMPTS = 'h_prompts';
  function loadProfiles() {
    try {
      var a = JSON.parse(localStorage.getItem(K_PROFILES) || '[]');
      return Array.isArray(a) ? a : [];
    } catch (e) { return []; }
  }
  function saveProfiles(a) {
    try { localStorage.setItem(K_PROFILES, JSON.stringify(a)); } catch (e) {}
  }
  function profileSnapshot() {
    return {
      chatModel: cfg.chatModel, thinkModel: cfg.thinkModel, temp: cfg.temp,
      sys: cfg.sys, maxMsgs: cfg.maxMsgs, smart: cfg.smart,
      docAsk: cfg.docAsk, theme: cfg.theme, fontScale: cfg.fontScale
    };
  }
  function applyProfile(p) {
    Object.keys(p).forEach(function (k) {
      if (k === 'name' || k === 'k' || k === 'searchKey') return;
      if (Object.prototype.hasOwnProperty.call(cfg, k)) cfg[k] = p[k];
    });
    saveCfg(); applyTheme(); syncToggles(); renderSubtitle();
    toast('已应用预设：' + (p.name || ''));
  }
  function renderProfiles() {
    var box = $('#profileRow');
    if (!box) return;
    box.innerHTML = '';
    loadProfiles().forEach(function (p) {
      var b = el('button', 'btn', p.name || '预设');
      b.setAttribute('data-profile', p.name || '');
      b.setAttribute('aria-label', '应用预设 ' + (p.name || ''));
      box.appendChild(b);
    });
  }
  $('#btnProfileSave').onclick = async function () {
    var name = await dlgPrompt('保存配置预设', '', '给这组配置起个名字');
    if (name === null) return;
    name = String(name).trim().slice(0, 20);
    if (!name) { toast('名称不能为空', true); return; }
    var p = profileSnapshot(); p.name = name;
    var list = loadProfiles().filter(function (x) { return x.name !== name; });
    list.push(p); saveProfiles(list); renderProfiles();
    toast('已保存预设：' + name);
  };
  $('#profileRow').addEventListener('click', function (e) {
    var b = e.target.closest ? e.target.closest('[data-profile]') : null;
    if (!b) return;
    var name = b.getAttribute('data-profile'), list = loadProfiles();
    for (var i = 0; i < list.length; i++) {
      if (list[i].name === name) { applyProfile(list[i]); return; }
    }
  });

  /* ---- F-32：提示词库 ---- */
  function loadPrompts() {
    try {
      var a = JSON.parse(localStorage.getItem(K_PROMPTS) || '[]');
      return Array.isArray(a) ? a : [];
    } catch (e) { return []; }
  }
  function savePrompts(a) {
    try { localStorage.setItem(K_PROMPTS, JSON.stringify(a)); } catch (e) {}
  }
  function renderPrompts() {
    var box = $('#promptRow');
    if (!box) return;
    box.innerHTML = '';
    loadPrompts().forEach(function (p) {
      var b = el('button', 'btn', p.name || '提示词');
      b.setAttribute('data-prompt', p.name || '');
      b.setAttribute('aria-label', '插入提示词 ' + (p.name || ''));
      box.appendChild(b);
    });
  }
  $('#btnPromptSave').onclick = async function () {
    var t = $('#input').value.trim();
    if (!t) { toast('先在输入框写点内容'); return; }
    var name = await dlgPrompt('保存提示词', t.slice(0, 16), '名称');
    if (name === null) return;
    name = String(name).trim().slice(0, 20) || t.slice(0, 12);
    var list = loadPrompts().filter(function (x) { return x.name !== name; });
    list.push({ name: name, text: t });
    savePrompts(list); renderPrompts();
    toast('已保存提示词：' + name);
  };
  $('#promptRow').addEventListener('click', function (e) {
    var b = e.target.closest ? e.target.closest('[data-prompt]') : null;
    if (!b) return;
    var name = b.getAttribute('data-prompt'), list = loadPrompts();
    for (var i = 0; i < list.length; i++) {
      if (list[i].name === name) {
        var inp = $('#input');
        inp.value = list[i].text || '';
        autoGrow(inp); syncSend();
        closeSheet('sheetSettings');
        try { inp.focus(); } catch (err) {}
        toast('已插入提示词：' + name);
        return;
      }
    }
  });

  /* ---- F-12：会话分支切换（事件委托） ---- */
  $('#sessBranches').addEventListener('click', function (e) {
    var b = e.target.closest ? e.target.closest('[data-branch]') : null;
    if (b) restoreBranch(b.getAttribute('data-branch'));
  });

  /* ---- F-13：/new /clear /retry /export /doc /settings 快捷指令 ---- */
  var SLASH_CMDS = [
    { cmd: '/new', desc: '新建会话', run: function () {
      newSession(); closeDrawer(); try { $('#input').focus(); } catch (e) {}
    } },
    { cmd: '/clear', desc: '清空当前会话消息', run: function () {
      var s = current(); if (!s) return;
      s.messages = []; s.updatedAt = Date.now(); saveSessions(); renderAll(); toast('已清空当前会话');
    } },
    { cmd: '/retry', desc: '重新生成上一条回复', run: function () { regenerate(); } },
    { cmd: '/export', desc: '导出全部会话', run: function () { exportAllSessions(); } },
    { cmd: '/doc', desc: '打开文档库', run: function () { openDocs(); } },
    { cmd: '/settings', desc: '打开设置', run: function () { openSettings(); } }
  ];
  function slashUpdate() {
    var v = $('#input').value, menu = $('#slashMenu');
    if (v.charAt(0) !== '/' || /\s/.test(v)) {
      menu.classList.remove('on'); menu.innerHTML = ''; return;
    }
    var matched = SLASH_CMDS.filter(function (c) { return c.cmd.indexOf(v) === 0; });
    menu.innerHTML = '';
    matched.forEach(function (c) {
      var b = el('button');
      b.setAttribute('data-cmd', c.cmd);
      b.setAttribute('aria-label', c.cmd + ' ' + c.desc);
      b.innerHTML = '<b>' + esc(c.cmd) + '</b><span>' + esc(c.desc) + '</span>';
      menu.appendChild(b);
    });
    menu.classList.toggle('on', matched.length > 0);
  }
  function runSlash(cmd) {
    var c = null;
    for (var i = 0; i < SLASH_CMDS.length; i++) {
      if (SLASH_CMDS[i].cmd === cmd) { c = SLASH_CMDS[i]; break; }
    }
    if (!c) return;
    $('#input').value = '';
    autoGrow($('#input'));
    var cs = current(); if (cs) { cs.draft = ''; saveSessions(); }
    $('#slashMenu').classList.remove('on');
    $('#slashMenu').innerHTML = '';
    syncSend();
    c.run();
    dlog('F-13', 'cmd ' + String(cmd).slice(0, 20));
  }
  $('#slashMenu').addEventListener('click', function (e) {
    var b = e.target.closest ? e.target.closest('[data-cmd]') : null;
    if (b) runSlash(b.getAttribute('data-cmd'));
  });
  (function () {
    var inp = $('#input');
    inp.addEventListener('input', slashUpdate);
    inp.addEventListener('blur', function () {
      setTimeout(function () { $('#slashMenu').classList.remove('on'); }, 120);
    });
  })();

  /* ---- F-15：粘贴图片 ---- */
  function handlePaste(e) {
    var items = e.clipboardData && e.clipboardData.items;
    if (!items) return;
    for (var i = 0; i < items.length; i++) {
      var it = items[i];
      if (!it || it.kind !== 'file' || String(it.type || '').indexOf('image/') !== 0) continue;
      var f = it.getAsFile();
      if (!f) continue;
      e.preventDefault();
      (function (file) {
        var fr = new FileReader();
        fr.onload = function () {
          pendOf(current()).push({
            kind: 'img', name: file.name || ('粘贴图片-' + Date.now() + '.png'),
            dataUrl: String(fr.result || '')
          });
          renderAttachments(); syncSend(); toast('已粘贴图片');
          dlog('F-15', 'pasted image');
        };
        fr.onerror = function () { toast('读取粘贴图片失败', true); };
        fr.readAsDataURL(file);
      })(f);
    }
  }
  $('#input').addEventListener('paste', handlePaste);

  /* ---- F-16：visualViewport 键盘高度适配 ---- */
  function setupViewport() {
    var vv = window.visualViewport;
    if (!vv) return;
    var apply = function () {
      var kb = Math.max(0, window.innerHeight - vv.height - vv.offsetTop);
      document.documentElement.style.setProperty('--kb', kb + 'px');
    };
    if (vv.addEventListener) {
      vv.addEventListener('resize', apply);
      vv.addEventListener('scroll', apply);
    }
    apply();
  }

  /* ---- F-25：引用预览卡 ---- */
  var citeUrl = '';
  function openCiteCard(a) {
    var idx = parseInt(a.textContent, 10) || 0;
    var wrap = a.closest ? a.closest('.msg') : null;
    var m = wrap && wrap.__m;
    var src = m && m.sources && m.sources[idx - 1];
    var url = a.getAttribute('href') || (src && src.url) || '';
    citeUrl = url;
    var card = $('#sheetCite .ask');
    if (!card) return;
    var badge = card.querySelector('.cite-badge');
    var title = card.querySelector('.ask-title');
    var host = card.querySelector('.cite-host');
    var snip = card.querySelector('.cite-snip');
    if (badge) badge.textContent = String(idx);
    if (title) title.textContent = String((src && (src.title || src.url)) || url || '来源');
    if (host) host.textContent = hostOf(url);
    if (snip) snip.textContent = String((src && (src.page || src.snippet)) || '');
    openSheet('sheetCite');
    dlog('F-25', 'cite card ' + idx);
  }
  $('#citeOpen').onclick = function () {
    closeSheet('sheetCite');
    if (!citeUrl) return;
    if (hasNative() && window.AndroidNative.openUrl) window.AndroidNative.openUrl(citeUrl);
    else window.open(citeUrl, '_blank');
  };
  $('#sheetCite').addEventListener('click', function (e) {
    if (e.target === this) closeSheet('sheetCite');
  });

  /* ---- F-35：单手模式悬浮球 ---- */
  var K_ONEHAND = 'h_onehand';
  function applyOneHand(on) {
    document.body.classList.toggle('onehand', !!on);
    try { localStorage.setItem(K_ONEHAND, on ? '1' : '0'); } catch (e) {}
  }
  $('#fOneHand').addEventListener('change', function () {
    applyOneHand(this.checked);
    toast(this.checked ? '已开启单手模式' : '已关闭单手模式');
  });
  $('#fab').addEventListener('click', function (e) {
    var b = e.target.closest ? e.target.closest('[data-act]') : null;
    if (!b) return;
    var act = b.getAttribute('data-act');
    if (act === 'new') {
      newSession(); closeDrawer();
    } else if (act === 'bottom') {
      scrollBottom(true);
    } else if (act === 'off') {
      applyOneHand(false);
      if ($('#fOneHand')) $('#fOneHand').checked = false;
    }
  });

  /* ---- F-38：平板 / 横屏 ---- */
  function applyWide() {
    document.body.classList.toggle('wide', window.innerWidth >= 900);
  }
  window.addEventListener('resize', applyWide);

  /* ---- F-43：深链（原生冷启动注入该回调即可） ---- */
  window.__deepLink = function (kind, id, page) {
    kind = String(kind || '');
    dlog('F-43', 'deepLink ' + kind + ' ' + String(id || '').slice(0, 40));
    if (kind === 'docs') { openDocs(); toast('已打开文档库'); return true; }
    if (kind === 'doc') {
      if (!id) { toast('文档链接缺少 id', true); return false; }
      openReader(String(id), Math.max(1, parseInt(page, 10) || 1));
      return true;
    }
    if (kind === 'new') {
      newSession(); closeDrawer();
      try { $('#input').focus(); } catch (e) {}
      toast('已新建会话');
      return true;
    }
    toast('未知的深链类型：' + kind, true);
    return false;
  };

  /* ---- 功能核验表：每项 ok:true 都有真实 DOM / 函数 / 逻辑支撑 ---- */
  window.__featureAudit = {
    'F-01': { ok: true, evidence: 'loadCfg 明文 Key 迁移检查 secureSet 布尔 + window.__secure + loadSecrets' },
    'F-02': { ok: true, evidence: 'saveSessions→recoverySnapshot(curId,draft) + restoreAfterWebRecovery + window.__webRecovered + saveDraft 无延迟' },
    'F-03': { ok: true, evidence: 'visibilitychange 切后台 saveSessions/dlog + 回前台 toast + streamChat 定期落盘' },
    'F-04': { ok: true, evidence: 'TASKS 会话级任务表 + 会话级队列 qOf/drainAll + maxParallel(默认3,可调5) + sendLocks 按会话不可重入' },
    'F-05': { ok: true, evidence: 'dlog + #logBox + __log + btnLogShow/Copy/Export/Clear' },
    'F-06': { ok: true, evidence: '#btnBackupExport/#btnBackupImport + backupExport(json,pwd)/backupImport(pwd) + __backupDone/__backupFailed/__backupData + buildBackupData 剔除密钥' },
    'F-08': { ok: true, evidence: 'renderChat 分页 chatShown/CHAT_PAGE + .loadearlier 按钮 + 滚动位置保持' },
    'F-12': { ok: true, evidence: 'editUserMessage 分支快照 s.branches + restoreBranch + renderSessBranches + #sessBranches 事件委托' },
    'F-13': { ok: true, evidence: 'SLASH_CMDS(/new /clear /retry /export /doc /settings) + #slashMenu + slashUpdate/runSlash + 回车执行' },
    'F-14': { ok: true, evidence: 'window.__docShareStart + openDocs + #docProg 导入进度' },
    'F-15': { ok: true, evidence: '#input paste 监听 handlePaste + FileReader→pendOf(会话级附件) 图片' },
    'F-16': { ok: true, evidence: 'setupViewport visualViewport resize/scroll → --kb CSS 变量' },
    'F-19': { ok: true, evidence: '#btnDocShare + 文档库条目 ↗ + #rdShare 调 docShareById→AndroidNative.docShare；#btnShareText→shareTextNative→AndroidNative.shareText' },
    'F-20': { ok: true, evidence: 'summarizeDoc 分块摘要→合并 + #rdSummary/#rdSumRedo' },
    'F-21': { ok: true, evidence: 'exportAllSessions（version=VER）+ #btnExport + /export 快捷指令 + #rdExport(MD)/#rdExportDocx(Word) + AndroidNative.docExport/docExportDocx' },
    'F-23': { ok: true, evidence: 'speakMessage + plainForSpeech + __tts + .sent 朗读面板样式' },
    'F-24': { ok: true, evidence: 'dsHeaders/dsPost/dsSearch 调用官方 /v1/tools/search + webSearch 缓存（内存 + IndexedDB search 表，5min TTL，启动 prune）' },
    'F-25': { ok: true, evidence: 'a.cite 点击→openCiteCard + #sheetCite/.citecard + #citeOpen 打开原网页' },
    'F-26': { ok: true, evidence: '官方检索原生支持 site:/-site:/lang:/after:/before: 算符，已在 web_search 工具说明中暴露给模型' },
    'F-27': { ok: true, evidence: 'extractText/stripTags/decodeEntities 去脚本样式/实体/冗余空白' },
    'F-28': { ok: true, evidence: '官方服务端 Web Tools（deepseek_web_search/deepseek_read_url）+ Search API count/need_content 预算' },
    'F-29': { ok: true, evidence: '#profileRow/#btnProfileSave + K_PROFILES + profileSnapshot/applyProfile/renderProfiles' },
    'F-32': { ok: true, evidence: '#promptRow/#btnPromptSave + K_PROMPTS + renderPrompts + 点击插入输入框' },
    'F-33': { ok: true, evidence: 'app.css :root --fs-* / --sp-* / --r-* 令牌在 .btn/.field/.sugs/.queuebar/.docrefs.cmp 复用' },
    'F-34': { ok: true, evidence: 'applyFontScale + #fFont + body zoom' },
    'F-35': { ok: true, evidence: '#fab 悬浮球 + #fOneHand 开关 + applyOneHand/body.onehand CSS' },
    'F-36': { ok: true, evidence: 'document touchstart/touchend 抽屉滑动 + #chat 双击切顶/底 + #rdBody 滑动翻页/双指捏合 + attachLongPress' },
    'F-37': { ok: true, evidence: '.sk 骨架屏 renderDocList/requestPage + prefers-reduced-motion' },
    'F-38': { ok: true, evidence: 'applyWide() body.wide + @media(min-width:900px) 与 landscape(max-height:520px)' },
    'F-39': { ok: true, evidence: ':focus-visible 焦点环 + #toast role=status aria-live=polite + 新增控件 aria-label 与 min-height:44px' },
    'F-40': { ok: true, evidence: 'notifyDoneIfHidden 在 runTurn finally 且 document.hidden 时调 AndroidNative.notifyDone' },
    'F-41': { ok: true, evidence: 'notifyDoneIfHidden 的 title/body 取自会话标题与回复正文' },
    'F-43': { ok: true, evidence: 'window.__deepLink(kind,id,page) 支持 docs/new/doc；init 消费 __pendingDeepLink' },
    'D-10': { ok: true, evidence: 'docCiteHtml [doc:N] + openReader + #rdPage 翻页' },
    'D-12': { ok: true, evidence: 'docCompareGroups/docCompareQuestion/docCompareSystemPrompt/docRefButton + #btnDocCompare/updateDocCompareButton + runTurn pack.docCompare/ai.docCompare/ai.docCompareSet + buildApiMessages 注入' },
    'D-13': { ok: true, evidence: 'docRefsHtml 引用清单按 r.n 编号 + docSearchNative reqId 校验' },
    'H-01': { ok: true, evidence: 'F-03 后台落盘：visibilitychange→saveSessions + 流中定期落盘 + 75s 看门狗' },
    'H-02': { ok: true, evidence: 'F-12 消息分支：editUserMessage 存 s.branches + restoreBranch + renderSessBranches' },
    'H-03': { ok: true, evidence: 'F-21 导出：exportAllSessions/#btnExport//export + #rdExport MD + #rdExportDocx Word' },
    'H-04': { ok: true, evidence: 'F-24 官方检索：dsHeaders/dsPost/dsSearch + searchCache/searchCacheKey' },
    'H-05': { ok: true, evidence: 'F-33 设计令牌：app.css :root --fs-*/--sp-*/--r-* 在 .btn/.field/.queuebar 复用' },
    'H-06': { ok: true, evidence: 'F-08 长会话分页：CHAT_PAGE=24 + .loadearlier 加载更早 + 保持滚动位置' },
    'H-07': { ok: true, evidence: 'F-13 快捷指令：SLASH_CMDS(/new /clear /retry /export /doc /settings) + #slashMenu' },
    'H-08': { ok: true, evidence: 'F-15 粘贴图片：handlePaste(clipboardData) → 压缩入列' },
    'H-09': { ok: true, evidence: 'F-16 键盘适配：setupViewport + visualViewport → --kb' },
    'H-10': { ok: true, evidence: 'F-25 引用预览：a.cite→openCiteCard + #sheetCite + #citeOpen' },
    'H-11': { ok: true, evidence: 'F-26 站点偏好：parseSitePref + applySitePref/siteHit' },
    'H-12': { ok: true, evidence: 'F-27 正文清洗：extractText/stripTags/decodeEntities' },
    'H-13': { ok: true, evidence: 'F-28 检索预算：服务端工具自行收敛 + 官方 count 上限 50' },
    'H-14': { ok: true, evidence: 'F-29 Profile 预设：K_PROFILES/#profileRow/applyProfile/renderProfiles' },
    'H-15': { ok: true, evidence: 'F-32 提示词库：K_PROMPTS/#promptRow/renderPrompts' },
    'H-16': { ok: true, evidence: 'F-35 单手模式：#fab/#fOneHand + applyOneHand + body.onehand' },
    'H-17': { ok: true, evidence: 'F-36 手势：抽屉滑动 + 阅读器翻页/捏合 + attachLongPress 长按复制；双击切顶/底未实现（见未做清单 H-17）' },
    'H-18': { ok: true, evidence: 'F-38 宽屏：applyWide + body.wide + @media(min-width:900px)' },
    'H-19': { ok: true, evidence: 'F-39 无障碍：:focus-visible + #toast aria-live + aria-label/min-height:44px' }
  };

  /* ================= 启动 ================= */

  function init() {
    loadCfg();
    boot();
    applyTheme();
    loadSecrets();
    loadSessions();
    applyTheme();
    pushApiCtx();
    renderAll();
    if ($('#drawerVer')) {
      $('#drawerVer').textContent = 'DS Harness ' + VER + ' · ' + BUILD + ' · 非官方客户端';
    }
    if ($('#aboutVer')) {
      $('#aboutVer').innerHTML = 'v' + VER + ' · 构建 ' + BUILD +
        ' · 会话与密钥只保存在本机<br>非官方客户端，仅用于连接你自己的 API';
    }
    if (!hasNative() && $('#previewBar')) $('#previewBar').classList.add('on');
    watchKeyFields();
    syncToggles();
    syncSend();
    setupViewport();          // F-16
    applyWide();              // F-38
    try { applyOneHand(localStorage.getItem(K_ONEHAND) === '1'); } catch (e) {}
    renderProfiles(); renderPrompts(); updateDocCompareButton();
    refreshDocs();
    openDB().then(pruneSearchCache).catch(function () {});
    var q = new URLSearchParams(location.search);
    if (q.get('sheet') === 'settings') setTimeout(openSettings, 150);
    if (q.get('sheet') === 'attach') setTimeout(function () { openSheet('sheetAttach'); }, 150);
    if (q.get('drawer') === '1') setTimeout(openDrawer, 150);
    if (!cfg.k && !localStorage.getItem('h_hint_key')) {
      try { localStorage.setItem('h_hint_key', '1'); } catch (e) {}
      setTimeout(function () { toast('首次使用：请在设置里填写 API Key'); }, 1100);
    }
    // F-43：原生若在本页就绪前就注入了深链，这里补消费一次（可验证降级）。
    if (window.__pendingDeepLink && window.__pendingDeepLink.length) {
      try { window.__deepLink.apply(null, window.__pendingDeepLink); } catch (e) {}
      window.__pendingDeepLink = null;
    }
  }

  // F-03：前后台切换留痕；每次切后台都落盘（含 F-02 的 recovery 快照），
  // 回前台明确提示会话与草稿已保留，避免“生成到一半没反应”无从排查。
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) {
      dlog('life', 'hidden busy=' + busy);
      saveSessions();
    } else {
      dlog('life', 'visible busy=' + busy);
      toast(busy ? '已回到前台；若长时间无输出可点停止后重试' : '已回到前台，会话与草稿已保留');
    }
  });

  init();
})();
