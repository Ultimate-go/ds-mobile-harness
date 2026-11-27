/* =========================================================
   DS Harness 2.2 —— 前端逻辑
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
    theme: 'system',
    searchProvider: 'auto', searchKey: '', fetchPages: true, searchPages: 8,
    deep: false, web: false
  };

  var cfg = {};
  var sessions = [], curId = null;
  var busy = false, ctrl = null;
  var pending = [];
  var imgCache = {};
  var httpSeq = 0, httpWait = {};
  var codeSeq = 0;
  var speakingId = null;
  var voiceOpen = false;
  var sessForMenu = null;
  var toastTimer = null;
  var BUILD = 'b1127-2145';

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
  function isThinkModel(m) { return /reason/i.test(String(m || '')); }

  /* ================= 配置 / 会话存储 ================= */

  function loadCfg() {
    cfg = {};
    for (var k in DEF_CFG) cfg[k] = DEF_CFG[k];
    var raw = {};
    try { raw = JSON.parse(localStorage.getItem(K_CFG) || '{}'); } catch (e) { raw = {}; }
    for (var key in DEF_CFG) {
      if (raw[key] !== undefined && raw[key] !== null) cfg[key] = raw[key];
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
    try { localStorage.setItem(K_CFG, JSON.stringify(cfg)); }
    catch (e) { toast('保存失败：本地存储已满', true); }
  }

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
      });
    });
    sessions.sort(function (a, b) { return (b.updatedAt || 0) - (a.updatedAt || 0); });
    curId = localStorage.getItem(K_CUR);
    if (!sessions.length) newSession(true);
    if (!sessions.some(function (s) { return s.id === curId; })) curId = sessions[0].id;
  }
  function saveSessions() {
    try { localStorage.setItem(K_SESS, JSON.stringify(sessions)); }
    catch (e) { toast('本地存储已满，请删除旧对话后再试', true); }
  }
  function current() {
    for (var i = 0; i < sessions.length; i++) if (sessions[i].id === curId) return sessions[i];
    return null;
  }
  function newSession(silent) {
    var s = {
      id: uid('s'), title: '新对话',
      createdAt: Date.now(), updatedAt: Date.now(), messages: []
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
      var rq = indexedDB.open('ds_harness_v2', 1);
      rq.onupgradeneeded = function (e) {
        var d = e.target.result;
        if (!d.objectStoreNames.contains('imgs')) d.createObjectStore('imgs', { keyPath: 'id' });
      };
      rq.onsuccess = function (e) { idb = e.target.result; res(); };
      rq.onerror = function (e) { rej(e.target.error || new Error('idb error')); };
    });
  }
  function idbPut(store, val) {
    return new Promise(function (res, rej) {
      if (!idb) { res(); return; }
      try {
        var t = idb.transaction(store, 'readwrite');
        t.objectStore(store).put(val);
        t.oncomplete = function () { res(); };
        t.onerror = function (e) { rej(e.target.error); };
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
  function loadImg(id) {
    if (imgCache[id]) return Promise.resolve(imgCache[id]);
    return idbGet('imgs', id).then(function (row) {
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
  function applyTheme() {
    var dark = themeIsDark();
    document.documentElement.setAttribute('data-theme', dark ? 'dark' : 'light');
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
  function dlgPrompt(title, value, placeholder) {
    return showAsk({ title: title, input: true, value: value, placeholder: placeholder });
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
  function codeHtml(b) {
    var id = 'c' + (++codeSeq);
    codeStore[id] = b.code;
    return '<pre><div class="codehead"><span>' + esc(b.lang || 'code') +
      '</span><button data-code="' + id + '">复制</button></div><code>' + esc(b.code) + '</code></pre>';
  }

  function md(src, sources) {
    sources = sources || [];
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
        var m = el('div', 'dm', fmtTime(s.updatedAt));
        var more = el('button', 'dmore', '⋯');
        more.setAttribute('aria-label', '更多');
        more.onclick = function (e) { e.stopPropagation(); openSessSheet(s); };
        row.appendChild(t); row.appendChild(m); row.appendChild(more);
        row.onclick = function () {
          if (busy) { toast('正在生成，请先停止'); return; }
          curId = s.id;
          try { localStorage.setItem(K_CUR, curId); } catch (e) {}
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
    openSheet('sheetSess');
  }

  /* ================= 渲染：整体 ================= */

  function renderAll() {
    var s = current();
    var has = !!(s && s.messages.length);
    $('#main').classList.toggle('chatting', has);
    $('#title').textContent = (s && s.title) || '新对话';
    $('#subtitle').textContent = (cfg.deep ? cfg.thinkModel : cfg.chatModel) || '';
    $('#subtitle').classList.toggle('on', has);
    renderChat();
    renderSessions();
    renderAttachments();
    syncToggles();
    syncSend();
    updateScrimLock();
  }

  function updateScrimLock() {
    var any = $('#drawer').classList.contains('on');
    $('#scrim').classList.toggle('on', any);
  }

  function renderChat() {
    var s = current();
    var chat = $('#chat');
    chat.innerHTML = '';
    if (!s || !s.messages.length) {
      chat.classList.remove('on');
      return;
    }
    chat.classList.add('on');
    s.messages.forEach(function (m) {
      chat.appendChild(buildMessage(m, s));
    });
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
        loadImg(it.id).then(function (d) { if (d) im.src = d; });
      });
      bubble.appendChild(thumbs);
    }
    var textNode = document.createElement('span');
    textNode.textContent = m.content || (m.imgs && m.imgs.length ? '' : '');
    if (textNode.textContent) bubble.appendChild(textNode);
    if (m.files && m.files.length) {
      m.files.forEach(function (f) {
        var tag = el('span', 'filetag', '📄 ' + f.name + '（' + (f.chars || 0) + ' 字' + (f.truncated ? '，已截断' : '') + '）');
        bubble.appendChild(tag);
      });
    }
    wrap.appendChild(bubble);
    return wrap;
  }

  function buildAi(m, s) {
    var wrap = el('div', 'msg ai');
    wrap.setAttribute('data-mid', m.id);
    wrap.__m = m;
    paintAi(wrap, false, s);
    return wrap;
  }

  function thinkTitle(m, streaming) {
    if (streaming && (!m.content || m.thinking)) return '正在深度思考…';
    var sec = m.thinkMs ? '（用时 ' + m.thinkMs + ' 秒）' : '';
    return '已深度思考' + sec;
  }
  function sourcesHtml(m) {
    var open = !!m.__srcOpen;
    var h = '<div class="src' + (open ? ' open' : '') + '">' +
      '<button class="src-head" data-src="1">' +
      '<svg class="ic"><use href="#i-search"/></svg>' +
      '<span>已阅读 ' + m.sources.length + ' 个网页</span>' +
      '<svg class="ic chev"><use href="#i-chevron"/></svg></button>' +
      '<div class="src-list">';
    m.sources.forEach(function (r, i) {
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
    if (m.searching) return '<div class="searching"><span class="spinner"></span>正在搜索「' + esc(m.searchQuery || '') + '」…</div>';
    if (m.err) return '';
    return '<div class="status"><span class="spinner"></span><span>' + (cfg.deep ? 'DeepSeek 正在深度思考…' : 'DeepSeek 正在思考…') + '</span></div>';
  }
  function actionsHtml(m, isLast) {
    var h = '<div class="msg-actions">';
    if (m.content) {
      h += '<button class="act" data-copy="1"><svg class="ic"><use href="#i-copy"/></svg><span>复制</span></button>';
      h += '<button class="act' + (speakingId === m.id ? ' on' : '') + '" data-speak="1"><svg class="ic"><use href="#i-speaker"/></svg><span>朗读</span></button>';
      if (isLast) h += '<button class="act" data-regen="1"><svg class="ic"><use href="#i-refresh"/></svg><span>重新生成</span></button>';
    } else if (m.err && isLast) {
      h += '<button class="act" data-regen="1"><svg class="ic"><use href="#i-refresh"/></svg><span>重试</span></button>';
    }
    var meta = [];
    if (m.model) meta.push(m.model);
    if (m.usage && m.usage.total) meta.push(fmtTokens(m.usage.total) + ' tokens');
    if (meta.length) h += '<span class="msg-meta">' + esc(meta.join(' · ')) + '</span>';
    return h + '</div>';
  }

  function paintAi(wrap, streaming, s) {
    var m = wrap.__m;
    s = s || current();
    var isLast = !!(s && s.messages[s.messages.length - 1] === m);
    var h = '<div class="ai-head"><span class="ai-avatar">' +
      '<svg viewBox="0 0 24 24"><path d="M3 12.5c0-3.6 3-6.5 6.8-6.5 2.9 0 5.2 1.4 6.2 3.6.8.2 1.4.6 1.8 1.2-.6.2-1 .6-1.2 1.2C16 15.4 13.7 17 10.2 17 6.1 17 3 14.9 3 12.5Z" fill="currentColor"/></svg>' +
      '</span><span class="ai-name">DeepSeek</span></div>';

    if (m.sources && m.sources.length) h += sourcesHtml(m);
    else if (m.searching) h += statusHtml(m);
    if (m.webError && !(m.sources && m.sources.length)) {
      h += '<div class="weberr"><b>联网搜索未取得结果</b><span>' + esc(m.webError) + '</span></div>';
    }

    if (m.reasoning) h += thinkHtml(m, streaming);
    if (m.modelNote) h += '<div class="modelnote">' + esc(m.modelNote) + '</div>';

    if (!m.content && !m.reasoning && !m.err) {
      h += '<div class="status"><span class="spinner"></span><span>' +
        (m.searching ? '正在搜索…' : (cfg.deep ? 'DeepSeek 正在深度思考…' : 'DeepSeek 正在思考…')) +
        '</span></div>';
    }

    if (m.content) {
      h += '<div class="content md' + (streaming ? ' cursor' : '') + '">' + md(m.content, m.sources) + '</div>';
    }
    if (m.err) {
      h += '<div class="content md" style="color:var(--danger)">⚠️ ' + esc(m.err) + '</div>';
    }
    if (!streaming) h += actionsHtml(m, isLast);

    wrap.innerHTML = h;
  }

  var stick = true;
  function scrollBottom(force) {
    var c = $('#chat');
    if (force || stick) c.scrollTop = c.scrollHeight;
  }
  $('#chat').addEventListener('scroll', function () {
    var c = $('#chat');
    stick = (c.scrollHeight - c.scrollTop - c.clientHeight) < 70;
  });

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

  /* ================= 输入框 / 附件 ================= */

  function autoGrow(t) {
    t.style.height = 'auto';
    t.style.height = Math.min(t.scrollHeight, 132) + 'px';
  }
  function syncToggles() {
    $('#tglThink').classList.toggle('on', !!cfg.deep);
    $('#tglWeb').classList.toggle('on', !!cfg.web);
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
    var has = $('#input').value.trim() || pending.length;
    b.classList.toggle('idle', !has);
    b.innerHTML = '<svg class="ic"><use href="#i-send"/></svg>';
  }

  function renderAttachments() {
    var box = $('#attachments');
    box.innerHTML = '';
    if (!pending.length) { box.classList.remove('on'); return; }
    box.classList.add('on');
    pending.forEach(function (p) {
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
        var i = pending.indexOf(p);
        if (i >= 0) pending.splice(i, 1);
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
  });
  $('#input').addEventListener('focus', function () { $('#cbox').classList.add('focus'); });
  $('#input').addEventListener('blur', function () { $('#cbox').classList.remove('focus'); });
  $('#input').addEventListener('keydown', function (e) {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
      e.preventDefault();
      if (!busy) send();
    }
  });

  $('#tglThink').onclick = function () {
    cfg.deep = !cfg.deep;
    saveCfg();
    syncToggles();
    renderSubtitle();
    toast(cfg.deep ? '已开启深度思考 · ' + cfg.thinkModel : '已关闭深度思考');
  };
  $('#tglWeb').onclick = function () {
    cfg.web = !cfg.web;
    saveCfg();
    syncToggles();
    toast(cfg.web ? '已开启联网搜索' : '已关闭联网搜索');
  };
  function renderSubtitle() {
    var s = current();
    var has = !!(s && s.messages.length);
    $('#subtitle').textContent = (cfg.deep ? cfg.thinkModel : cfg.chatModel) || '';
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
      pending.push({ kind: 'img', name: r.name || '图片', dataUrl: r.dataUrl });
    } else if (r.type === 'file') {
      if (!r.text || !r.text.trim()) { toast('文件内容为空', true); return; }
      pending.push({
        kind: 'file', name: r.name || '文件', text: r.text,
        chars: r.chars || r.text.length, truncated: !!r.truncated
      });
      toast('已添加 ' + (r.name || '文件') + '（' + (r.chars || r.text.length) + ' 字）');
    }
    renderAttachments();
    syncSend();
  };
  window.__pickDone = function () { $('#pickerLoad').classList.remove('on'); };
  window.__saved = function () {};

  /* ================= 发送 ================= */

  function setBusy(b) {
    busy = b;
    syncSend();
  }

  async function send() {
    if (busy) { stopGen(); return; }
    var text = $('#input').value.trim();
    if (!text && !pending.length) return;
    if (!cfg.k || !cfg.k.trim()) {
      toast('请先在设置里填写 API Key', true);
      openSettings();
      return;
    }
    var s = current() || newSession(true);

    var imgs = [], imgIds = [];
    var imgItems = pending.filter(function (p) { return p.kind === 'img'; });
    for (var i = 0; i < imgItems.length; i++) {
      var p = imgItems[i];
      var id = uid('i');
      try {
        await idbPut('imgs', { id: id, data: p.dataUrl, name: p.name });
        imgCache[id] = p.dataUrl;
        imgIds.push(id);
        imgs.push({ id: id, name: p.name });
      } catch (e) {
        toast('图片保存失败，发送时将忽略', true);
      }
    }

    var files = pending.filter(function (p) { return p.kind === 'file'; });
    var apiText = text;
    files.forEach(function (f) {
      apiText += (apiText ? '\n\n' : '') + '【文件：' + f.name + '】\n' + f.text;
    });

    var m = {
      id: uid('m'), role: 'user', content: text, apiText: apiText,
      imgs: imgs,
      files: files.map(function (f) {
        return { name: f.name, chars: f.chars, truncated: f.truncated };
      }),
      ts: Date.now()
    };
    s.messages.push(m);
    s.updatedAt = Date.now();
    if (!s.title || s.title === '新对话') {
      var t = text || (files[0] && files[0].name) || '';
      s.title = t.replace(/\s+/g, ' ').slice(0, 22) || '新对话';
    }

    $('#input').value = '';
    autoGrow($('#input'));
    pending = [];
    renderAttachments();

    var ai = {
      id: uid('m'), role: 'assistant', content: '', reasoning: '',
      sources: [], ts: Date.now()
    };
    s.messages.push(ai);
    saveSessions();
    stick = true;
    renderAll();
    scrollBottom(true);

    runTurn(s);
  }

  function wantsSearch(t) {
    return /(联网|上网|在线)\s*(搜|查|找)|搜一下|搜索一下|帮我搜|帮我查|查一下|查询一下|找一下资料/.test(String(t || ''));
  }
  function buildSearchQuery(s) {
    var users = [];
    s.messages.forEach(function (m) {
      if (m.role === 'user' && (m.content || '').trim()) users.push(m.content.trim());
    });
    var last = users[users.length - 1] || '';
    var q = last
      .replace(/^(请|麻烦|帮我|你|再|然后|接着|继续|现在)?\s*(联网|上网|在线)?\s*(搜索一下|搜一下|搜索|查一下|查询一下|查查|找一下|找找|搜搜)[:：,，。!！\s]*/, '')
      .replace(/^(联网|上网)[:：,，。\s]*/, '')
      .replace(/[?？。]+$/, '')
      .trim();
    // “联网找找”这类短句，自动拼上一条消息作为检索词
    if (q.length < 6 && users.length > 1) {
      var prev = users[users.length - 2].replace(/\s+/g, ' ').slice(0, 100);
      if (prev.length > 4) q = prev + ' ' + q;
    }
    return (q || last).replace(/\s+/g, ' ').slice(0, 140);
  }
  function isVisionError(err) {
    var m = String((err && err.message) || err || '').toLowerCase();
    return /image|vision|unsupported|多模态|图片|图像|不可用/.test(m);
  }
  function isWebRefusal(t) {
    return /没有(实时)?联网|没有实时|无法(联网|访问网络|直接联网)|不能(直接)?(联网|访问)|无联网权限/.test(String(t || ''));
  }

  async function runTurn(s) {
    var ai = s.messages[s.messages.length - 1];
    if (!ai || ai.role !== 'assistant') return;
    var wrap = document.querySelector('.msg.ai[data-mid="' + ai.id + '"]');
    if (!wrap) return;

    setBusy(true);
    var myCtrl = new AbortController();
    ctrl = myCtrl;
    wrap.__streaming = true;

    try {
      var lastUser = null;
      for (var i = s.messages.length - 1; i >= 0; i--) {
        if (s.messages[i].role === 'user') { lastUser = s.messages[i]; break; }
      }
      var lastText = ((lastUser && lastUser.content) || '').trim();
      var hasImg = !!(lastUser && lastUser.imgs && lastUser.imgs.length);

      // 用户明确说“联网搜/帮我查”时自动打开开关
      if (!cfg.web && wantsSearch(lastText)) {
        cfg.web = true;
        saveCfg();
        syncToggles();
        toast('已自动开启联网搜索');
      }

      var searchCtx = '', webNote = '';
      if (cfg.web && lastText) {
        var q = buildSearchQuery(s);
        ai.searching = true;
        ai.searchQuery = q;
        ai.webTried = true;
        paintAi(wrap, true, s);
        scrollBottom(true);
        try {
          var res = await webSearch(q);
          if (res && res.length) {
            ai.sources = res;
            searchCtx = buildSearchCtx(res);
          } else {
            ai.webError = '搜索服务没有返回可用结果';
          }
        } catch (err) {
          ai.webError = (err && err.message) || String(err);
        }
        if (ai.webError) {
          toast('联网搜索未取得结果', true);
          webNote = '本次客户端联网检索没有返回可用结果。请直接基于你已有的知识回答，明确说明信息可能不是最新，并建议用户稍后重试联网搜索。';
        }
        ai.searching = false;
        paintAi(wrap, true, s);
      }

      var messages = await buildApiMessages(s, searchCtx, webNote);

      var turnModel = cfg.deep ? cfg.thinkModel : cfg.chatModel;
      if (hasImg) {
        if (cfg.visionModel) {
          turnModel = cfg.visionModel;
          ai.modelNote = '图片由 ' + cfg.visionModel + ' 识别';
        } else {
          turnModel = cfg.chatModel;
          if (cfg.deep) ai.modelNote = '图片由对话模型 ' + cfg.chatModel + ' 识别';
        }
      }
      paintAi(wrap, true, s);

      try {
        await streamChat(ai, wrap, messages, s, myCtrl.signal, turnModel);
      } catch (e) {
        if (hasImg && turnModel !== cfg.chatModel && isVisionError(e)) {
          ai.content = '';
          ai.reasoning = '';
          ai.usage = null;
          ai.model = null;
          ai.thinkMs = 0;
          ai.modelNote = '当前模型不支持图片，已自动改用 ' + cfg.chatModel + ' 重试';
          paintAi(wrap, true, s);
          await streamChat(ai, wrap, messages, s, myCtrl.signal, cfg.chatModel);
        } else {
          throw e;
        }
      }

      // 明明拿到了资料，模型却声称“没有联网权限” -> 换对话模型重试一次
      if (ai.sources && ai.sources.length && isWebRefusal(ai.content) && turnModel !== cfg.chatModel) {
        ai.content = '';
        ai.reasoning = '';
        ai.usage = null;
        ai.model = null;
        ai.thinkMs = 0;
        ai.modelNote = '思考模型没有采用检索结果，已改用 ' + cfg.chatModel + ' 重试';
        paintAi(wrap, true, s);
        await streamChat(ai, wrap, messages, s, myCtrl.signal, cfg.chatModel);
      }

      if (!ai.content && !ai.reasoning) ai.content = '（模型没有返回内容）';
    } catch (err) {
      if (err && err.name === 'AbortError') {
        if (!ai.content) ai.content = '（已停止）';
      } else {
        var msg = (err && err.message) || String(err);
        var net = /Failed to fetch|NetworkError|Load failed|network|fetch/i.test(msg);
        ai.err = net ? '网络请求失败，请检查网络或 Base URL' : msg;
        toast(net ? '网络错误' : '请求失败', true);
        var hadImg = lastUser && lastUser.imgs && lastUser.imgs.length;
        if (hadImg && /400|415|image|vision|unsupported|不支持|invalid/i.test(msg)) {
          ai.err += '\n\n（当前模型可能不支持图片输入：可在设置里填写「图片识别模型」，或关闭深度思考后再发）';
        }
      }
    } finally {
      if (paintTimer) { clearTimeout(paintTimer); paintTimer = null; }
      if (stopTimer) { clearTimeout(stopTimer); stopTimer = null; }
      wrap.__streaming = false;
      ai.searching = false;
      if (ai.reasoning && !ai.thinkMs) ai.thinkMs = 1;
      s.updatedAt = Date.now();
      saveSessions();
      paintAi(wrap, false, s);
      renderSessions();
      renderSubtitle();
      scrollBottom(false);
      // 只有当前请求仍是活动请求时才重置忙碌状态，避免强制停止后的旧请求干扰新对话
      if (ctrl === myCtrl) {
        ctrl = null;
        setBusy(false);
      }
    }
  }

  var stopTimer = null;
  function stopGen() {
    if (!ctrl) return;
    try { ctrl.abort(); } catch (e) {}
    var s = current();
    var ai = s && s.messages[s.messages.length - 1];
    clearTimeout(stopTimer);
    // 兜底：部分网络实现不会立即让流报错，600ms 后直接结束
    stopTimer = setTimeout(function () {
      stopTimer = null;
      if (!busy) return;
      if (s && ai && ai.role === 'assistant') {
        ai.searching = false;
        if (!ai.content) ai.content = '（已停止）';
        s.updatedAt = Date.now();
        saveSessions();
        var w = document.querySelector('.msg.ai[data-mid="' + ai.id + '"]');
        if (w) paintAi(w, false, s);
        renderSessions();
      }
      ctrl = null;
      setBusy(false);
      toast('已停止生成');
    }, 600);
  }
  $('#btnSend').onclick = function () { if (busy) stopGen(); else send(); };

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

  async function streamChat(ai, wrap, messages, s, signal, model) {
    var body = {
      model: model,
      messages: messages,
      stream: true,
      stream_options: { include_usage: true }
    };
    if (!cfg.deep) body.temperature = Number(cfg.temp);

    var headers = {
      'Content-Type': 'application/json',
      'Authorization': 'Bearer ' + (cfg.k || '').trim()
    };
    var thinkStart = Date.now(), thinkEnd = 0;
    var buf = '';
    ai.thinking = !!cfg.deep;

    function handleLine(raw) {
      var line = raw.trim();
      if (line.indexOf('data:') !== 0) return;
      var data = line.slice(5).trim();
      if (!data || data === '[DONE]') return;
      var j = null;
      try { j = JSON.parse(data); } catch (e) { return; }
      if (j.model) ai.model = j.model;
      if (j.usage) {
        ai.usage = {
          prompt: j.usage.prompt_tokens, completion: j.usage.completion_tokens,
          total: j.usage.total_tokens, cache: j.usage.prompt_cache_hit_tokens || 0
        };
      }
      var ch = j.choices && j.choices[0];
      if (!ch) return;
      var d = ch.delta || {};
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

    if (hasNative() && window.AndroidNative.httpStream) {
      var sid = 'st' + (++httpSeq);
      try {
        await nativeStream(sid, baseUrl() + '/chat/completions', headers, body, signal, feed);
      } catch (err) {
        if (err && err.name === 'AbortError') throw err;
        if (err && err.status) throw new Error(apiError(err.status, err.text));
        throw err;
      }
    } else {
      var res = await fetch(baseUrl() + '/chat/completions', {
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
        feed(dec.decode(rd.value, { stream: true }));
      }
    }

    if (buf.trim()) handleLine(buf);
    if (ai.reasoning) {
      ai.thinkMs = Math.max(1, Math.round(((thinkEnd || Date.now()) - thinkStart) / 1000));
    }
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

  var paintTimer = null;
  function paintSoon(wrap, s) {
    if (paintTimer) return;
    paintTimer = setTimeout(function () {
      paintTimer = null;
      if (wrap && wrap.isConnected && wrap.__streaming) {
        paintAi(wrap, true, s);
        scrollBottom(false);
      }
    }, 70);
  }

  async function buildApiMessages(s, searchCtx, webNote) {
    var list = s.messages.filter(function (m) {
      if (m.role === 'assistant') return !!(m.content && !m.err);
      return m.role === 'user';
    });
    var max = Number(cfg.maxMsgs) || 0;
    if (max > 0) list = list.slice(-max);

    var sysParts = [];
    if (cfg.sys && cfg.sys.trim()) sysParts.push(cfg.sys.trim());
    try {
      sysParts.push('当前时间：' + new Date().toLocaleString('zh-CN', { hour12: false }));
    } catch (e) {}
    if (searchCtx) {
      sysParts.push('用户消息开头是客户端刚刚抓取到的联网资料。你必须直接使用这些资料回答，并在引用处标注 [citation:N]；你不需要、也不能再次联网，禁止回答“我没有联网权限/没有实时检索权限”这类话术。尽量综合多个来源，不要只依赖一条。');
    }
    if (webNote) sysParts.push(webNote);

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
        out.push({ role: 'assistant', content: m.content });
        continue;
      }
      var text = m.apiText || m.content || '';
      var hasImg = m.imgs && m.imgs.length;
      if (!text && !hasImg) continue;

      // 把联网资料直接放进当前用户消息，比只放在 system 里更容易被模型采纳
      if (i === lastUserPos && searchCtx) {
        text = searchCtx + '\n\n请基于以上资料回答下面的问题，引用时标注 [citation:N]：\n\n' + (text || '（见图片）');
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
        out.push({ role: 'user', content: (text || '') + (hasImg ? '\n（历史图片已省略）' : '') });
      }
    }
    return out;
  }

  /* ================= 消息内交互 ================= */

  $('#chat').addEventListener('click', function (e) {
    var t = e.target;
    var wrap = t.closest ? t.closest('.msg') : null;

    var codeBtn = t.closest ? t.closest('[data-code]') : null;
    if (codeBtn) { copyCode(codeBtn.getAttribute('data-code')); return; }

    var link = t.closest ? t.closest('a[data-ext]') : null;
    if (link) {
      e.preventDefault();
      var url = link.getAttribute('href');
      if (hasNative() && window.AndroidNative.openUrl) window.AndroidNative.openUrl(url);
      else window.open(url, '_blank');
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
    if (t.closest('[data-regen]')) { regenerate(); return; }
  });

  async function regenerate() {
    if (busy) { toast('正在生成中'); return; }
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
  function dedupe(list) {
    var seen = {}, out = [];
    (list || []).forEach(function (r) {
      if (!r || !r.url || !r.title) return;
      r.url = fixUrl(r.url);
      if (!/^https?:/i.test(r.url)) return;
      var k = r.url.replace(/#.*$/, '');
      if (seen[k]) return;
      seen[k] = 1;
      out.push(r);
    });
    return out;
  }

  function parseBingHtml(html) {
    var out = [];
    var chunks = String(html).split(/<li[^>]*class="[^"]*b_algo/i).slice(1);
    chunks.forEach(function (ch) {
      ch = ch.split(/<li[^>]*class="[^"]*b_algo/i)[0];
      var a = ch.match(/<h2[^>]*>[\s\S]*?<a[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/i);
      if (!a) return;
      var title = stripTags(a[2]);
      if (!title) return;
      var p = ch.match(/<p[^>]*class="[^"]*b_lineclamp[^"]*"[^>]*>([\s\S]*?)<\/p>/i)
        || ch.match(/<p[^>]*>([\s\S]*?)<\/p>/i)
        || ch.match(/<div[^>]*class="[^"]*b_caption[^"]*"[^>]*>([\s\S]*?)<\/div>/i);
      out.push({ title: title, url: fixUrl(a[1]), snippet: p ? stripTags(p[1]) : '' });
    });
    return out;
  }

  function parseDdgHtml(html) {
    var out = [];
    var re = /<a[^>]*class="[^"]*result__a[^"]*"[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi;
    var m, segs = [];
    while ((m = re.exec(html))) {
      segs.push({ start: m.index, end: re.lastIndex, url: m[1], title: stripTags(m[2]) });
    }
    segs.forEach(function (s, i) {
      var tail = html.slice(s.end, segs[i + 1] ? segs[i + 1].start : html.length);
      var sn = tail.match(/class="[^"]*result__snippet[^"]*"[^>]*>([\s\S]*?)<\/(a|div|td|span)>/i);
      out.push({ title: s.title, url: fixUrl(s.url), snippet: sn ? stripTags(sn[1]) : '' });
    });
    return out;
  }

  function parseSogouHtml(html) {
    var out = [];
    var re = /<h3[^>]*>[\s\S]*?<a[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>[\s\S]*?<\/h3>/gi;
    var m, segs = [];
    while ((m = re.exec(html))) {
      segs.push({ start: m.index, end: re.lastIndex, url: m[1], title: stripTags(m[2]) });
    }
    segs.forEach(function (s, i) {
      var tail = html.slice(s.end, segs[i + 1] ? segs[i + 1].start : Math.min(html.length, s.end + 2000));
      var sn = tail.match(/<p[^>]*>([\s\S]*?)<\/p>/i);
      out.push({ title: s.title, url: fixUrl(s.url, 'https://www.sogou.com'), snippet: sn ? stripTags(sn[1]) : '' });
    });
    return out;
  }

  function parseGenericHtml(html, base) {
    var out = [];
    var re = /<a\b[^>]*href="([^"]+)"[^>]*>([\s\S]{6,200}?)<\/a>/gi;
    var m, n = 0;
    while ((m = re.exec(html)) && n < 12) {
      var title = stripTags(m[2]);
      if (!title || title.length < 6) continue;
      if (/登录|注册|下载|首页|更多|English|客户端|隐私|协议|帮助|百度一下|搜狗|360搜索/i.test(title)) continue;
      var u = fixUrl(m[1], base);
      if (!/^https?:/i.test(u)) continue;
      out.push({ title: title, url: u, snippet: '' });
      n++;
    }
    return out;
  }

  function cleanXmlText(s) {
    s = String(s || '').replace(/<!\[CDATA\[([\s\S]*?)\]\]>/g, '$1');
    return stripTags(s);
  }
  // 必应支持直接输出 RSS，比解析 HTML 稳得多
  function parseBingRss(xml) {
    var out = [];
    var re = /<item>([\s\S]*?)<\/item>/gi, m;
    while ((m = re.exec(xml))) {
      var b = m[1];
      var t = b.match(/<title>([\s\S]*?)<\/title>/i);
      var l = b.match(/<link>([\s\S]*?)<\/link>/i);
      var d = b.match(/<description>([\s\S]*?)<\/description>/i);
      if (!l) continue;
      out.push({
        title: cleanXmlText(t ? t[1] : ''),
        url: fixUrl(cleanXmlText(l[1])),
        snippet: cleanXmlText(d ? d[1] : '')
      });
    }
    return out;
  }
  function parseBaiduHtml(html) {
    var out = [], segs = [];
    var re = /<h3[^>]*class="[^"]*(?:t|c-title)[^"]*"[^>]*>[\s\S]*?<a[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi;
    var m;
    while ((m = re.exec(html))) {
      segs.push({ start: m.index, end: re.lastIndex, url: m[1], title: stripTags(m[2]) });
    }
    segs.forEach(function (s, i) {
      var tail = html.slice(s.end, segs[i + 1] ? segs[i + 1].start : Math.min(html.length, s.end + 3000));
      var sn = tail.match(/class="[^"]*(?:c-abstract|content-right)[^"]*"[^>]*>([\s\S]*?)<\/(?:div|span)>/i);
      out.push({ title: s.title, url: fixUrl(s.url, 'https://www.baidu.com'), snippet: sn ? stripTags(sn[1]) : '' });
    });
    return out;
  }
  function parseSoHtml(html) {
    var out = [], segs = [];
    var re = /<h3[^>]*class="[^"]*res-title[^"]*"[^>]*>[\s\S]*?<a[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi;
    var m;
    while ((m = re.exec(html))) {
      segs.push({ start: m.index, end: re.lastIndex, url: m[1], title: stripTags(m[2]) });
    }
    segs.forEach(function (s, i) {
      var tail = html.slice(s.end, segs[i + 1] ? segs[i + 1].start : Math.min(html.length, s.end + 3000));
      var sn = tail.match(/class="[^"]*res-desc[^"]*"[^>]*>([\s\S]*?)<\/(?:p|div|span)>/i);
      out.push({ title: s.title, url: fixUrl(s.url, 'https://www.so.com'), snippet: sn ? stripTags(sn[1]) : '' });
    });
    return out;
  }

  async function tavilySearch(q, n) {
    var r = await nativeFetch('https://api.tavily.com/search', {
      method: 'POST', timeout: 20000,
      headers: {
        'Content-Type': 'application/json',
        'Authorization': 'Bearer ' + cfg.searchKey
      },
      body: JSON.stringify({
        api_key: cfg.searchKey, query: q, max_results: n,
        search_depth: 'basic', include_answer: false
      })
    });
    var j = JSON.parse(r.body || '{}');
    return (j.results || []).map(function (x) {
      return { title: x.title || x.url, url: x.url, snippet: x.content || '' };
    });
  }
  async function serperSearch(q, n) {
    var r = await nativeFetch('https://google.serper.dev/search', {
      method: 'POST', timeout: 20000,
      headers: { 'Content-Type': 'application/json', 'X-API-KEY': cfg.searchKey },
      body: JSON.stringify({ q: q, num: n, gl: 'cn', hl: 'zh-cn' })
    });
    var j = JSON.parse(r.body || '{}');
    return (j.organic || []).map(function (x) {
      return { title: x.title || x.link, url: x.link, snippet: x.snippet || '' };
    });
  }
  async function bingApiSearch(q, n) {
    var u = 'https://api.bing.microsoft.com/v7.0/search?q=' + encodeURIComponent(q) +
      '&count=' + n + '&mkt=zh-CN';
    var r = await nativeFetch(u, {
      timeout: 20000,
      headers: { 'Ocp-Apim-Subscription-Key': cfg.searchKey }
    });
    var j = JSON.parse(r.body || '{}');
    var arr = (j.webPages && j.webPages.value) || [];
    return arr.map(function (x) {
      return { title: x.name, url: x.url, snippet: x.snippet || '' };
    });
  }

  // 浏览器预览没有原生桥时，用 Jina 的 CORS 接口兜底（手机端不走这里）
  async function webSearchViaJina(q) {
    var n = Number(cfg.searchPages) || 8;
    var out = [];
    function parse(text) {
      return dedupe(parseMarkdownLinks(text || ''));
    }
    try {
      var r = await fetch('https://s.jina.ai/' + encodeURIComponent(q),
        { headers: { 'Accept': 'text/plain' } });
      if (r.ok) out = parse(await r.text());
    } catch (e) {}
    if (!out.length) {
      try {
        var r2 = await fetch('https://r.jina.ai/https://www.bing.com/search?q=' + encodeURIComponent(q),
          { headers: { 'Accept': 'text/plain' } });
        if (r2.ok) out = parse(await r2.text());
      } catch (e) {}
    }
    out = out.slice(0, n);
    if (cfg.fetchPages && out.length) {
      for (var i = 0; i < Math.min(out.length, 3); i++) {
        try {
          var rr = await fetch('https://r.jina.ai/' + out[i].url, { headers: { 'Accept': 'text/plain' } });
          if (rr.ok) {
            var txt = await rr.text();
            if (txt.length > 100) out[i].page = txt.slice(0, 2000);
          }
        } catch (e) {}
      }
    }
    return out;
  }

  async function webSearch(q) {
    if (!hasNative()) {
      var br = await webSearchViaJina(q);
      if (!br.length) throw new Error('浏览器预览没有原生网络桥，联网搜索请安装 APK 测试');
      return br;
    }
    var n = Number(cfg.searchPages) || 8;
    var out = [];
    var prov = cfg.searchProvider || 'auto';

    if (prov !== 'auto' && cfg.searchKey) {
      try {
        if (prov === 'tavily') out = await tavilySearch(q, n);
        else if (prov === 'serper') out = await serperSearch(q, n);
        else if (prov === 'bing') out = await bingApiSearch(q, n);
      } catch (e) {
        toast('搜索接口失败，改用内置搜索', true);
        out = [];
      }
    }

    if (!out.length) {
      var enc = encodeURIComponent(q);
      var engines = [
        { url: 'https://cn.bing.com/search?q=' + enc + '&format=rss&count=10', parse: parseBingRss },
        { url: 'https://www.bing.com/search?q=' + enc + '&format=rss&count=10', parse: parseBingRss },
        { url: 'https://cn.bing.com/search?q=' + enc + '&count=10&setlang=zh-Hans&form=QBLH', parse: parseBingHtml },
        { url: 'https://www.baidu.com/s?wd=' + enc + '&ie=utf-8', parse: parseBaiduHtml, base: 'https://www.baidu.com' },
        { url: 'https://m.baidu.com/s?word=' + enc, parse: parseBaiduHtml, base: 'https://m.baidu.com' },
        { url: 'https://www.sogou.com/web?query=' + enc, parse: parseSogouHtml, base: 'https://www.sogou.com' },
        { url: 'https://m.sogou.com/web/searchList.jsp?keyword=' + enc, parse: parseSogouHtml, base: 'https://m.sogou.com' },
        { url: 'https://www.so.com/s?q=' + enc, parse: parseSoHtml, base: 'https://www.so.com' }
      ];
      out = mergeResults(await gatherSearch(engines), q);

      if (!out.length) {
        try {
          var r2 = await nativeFetch('https://html.duckduckgo.com/html/?q=' + enc + '&kl=cn-zh',
            { timeout: 9000 });
          out = dedupe(parseDdgHtml(r2.body || ''));
        } catch (e) {}
      }
      if (!out.length) {
        try {
          var r3 = await nativeFetch('https://www.bing.com/search?q=' + enc, { timeout: 9000 });
          out = dedupe(parseGenericHtml(r3.body || '', 'https://www.bing.com'));
        } catch (e) {}
      }
      // Jina 搜索/阅读代理：不需要 Key，能绕过部分地区的反爬
      if (!out.length) {
        try {
          var rj = await nativeFetch('https://s.jina.ai/' + enc,
            { timeout: 15000, headers: { 'Accept': 'text/plain' } });
          out = dedupe(parseMarkdownLinks(rj.body || ''));
        } catch (e) {}
      }
      if (!out.length) {
        try {
          var rj2 = await nativeFetch('https://r.jina.ai/https://cn.bing.com/search?q=' + enc,
            { timeout: 15000, headers: { 'Accept': 'text/plain' } });
          out = dedupe(parseMarkdownLinks(rj2.body || ''));
        } catch (e) {}
      }
      if (!out.length) {
        try {
          var rm = await nativeFetch('https://www.mojeek.com/search?q=' + enc, { timeout: 9000 });
          out = dedupe(parseGenericHtml(rm.body || '', 'https://www.mojeek.com'));
        } catch (e) {}
      }
    }

    out = dedupe(out).slice(0, n);
    if (cfg.fetchPages && out.length) out = await enrichPages(out);
    return out;
  }

  function parseMarkdownLinks(text, base) {
    var out = [], seen = {};
    var re = /\[([^\]\n]{4,120})\]\((https?:\/\/[^)\s]+)\)/g, m;
    while ((m = re.exec(String(text || '')))) {
      var t = stripTags(m[1]).replace(/\s+/g, ' ').trim();
      var u = fixUrl(m[2], base);
      if (!/^https?:/i.test(u)) continue;
      if (/jina\.ai|bing\.com|baidu\.com|sogou\.com|so\.com/i.test(u)) continue;
      if (seen[u]) continue;
      seen[u] = 1;
      out.push({ title: t, url: u, snippet: '' });
    }
    return out;
  }

  function parseEngine(e, body) {
    var list = [];
    try { list = e.parse(body || '', e.base) || []; } catch (err) { list = []; }
    if (!list.length) {
      try { list = parseGenericHtml(body || '', e.base); } catch (err) {}
    }
    return dedupe(list);
  }
  // 并行请求多个引擎，拿到 3 个引擎的结果或 12 秒后返回（合并，而不是只取一家）
  function gatherSearch(engines) {
    return new Promise(function (resolve) {
      var lists = [], done = 0, finished = false;
      var timer = setTimeout(finish, 12000);
      function finish() {
        if (finished) return;
        finished = true;
        clearTimeout(timer);
        resolve(lists);
      }
      engines.forEach(function (e, idx) {
        nativeFetch(e.url, { timeout: 9000 })
          .then(function (r) { return parseEngine(e, r.body || ''); })
          .then(function (list) {
            lists[idx] = list;
            done++;
            if (done >= 3) finish();
          })
          .catch(function () {
            done++;
            if (done >= engines.length) finish();
          });
      });
    });
  }

  function queryTokens(q) {
    q = String(q || '').toLowerCase();
    var out = [], re = /[a-z0-9]+|[\u4e00-\u9fa5]+/g, m;
    while ((m = re.exec(q))) {
      var w = m[0];
      if (/^[a-z0-9]+$/.test(w)) {
        if (w.length > 1) out.push(w);
      } else if (w.length <= 2) {
        out.push(w);
      } else {
        for (var i = 0; i + 1 < w.length; i++) out.push(w.substr(i, 2));
      }
    }
    return out;
  }
  function rankResults(list, q) {
    var toks = [];
    var seen = {};
    queryTokens(q).forEach(function (t) { if (!seen[t]) { seen[t] = 1; toks.push(t); } });
    if (!toks.length) return list;
    return list.map(function (r, i) {
      var title = String(r.title || '').toLowerCase();
      var body = (title + ' ' + String(r.snippet || '')).toLowerCase();
      var score = 0;
      toks.forEach(function (t) {
        if (title.indexOf(t) >= 0) score += 3;
        else if (body.indexOf(t) >= 0) score += 1;
      });
      return { r: r, score: score, i: i };
    }).sort(function (a, b) {
      return (b.score - a.score) || (a.i - b.i);
    }).map(function (x) { return x.r; });
  }
  function mergeResults(lists, q) {
    var arr = (lists || []).filter(function (l) { return l && l.length; });
    var maxLen = 0;
    arr.forEach(function (l) { if (l.length > maxLen) maxLen = l.length; });
    var merged = [];
    for (var i = 0; i < maxLen; i++) {
      for (var j = 0; j < arr.length; j++) {
        if (arr[j][i]) merged.push(arr[j][i]);
      }
    }
    return rankResults(dedupe(merged), q);
  }

  async function enrichPages(list) {
    var max = Math.min(list.length, 8);
    var tasks = [];
    for (var i = 0; i < max; i++) {
      (function (item) {
        tasks.push(nativeFetch(item.url, { timeout: 6000 }).then(function (r) {
          if (r.ctype && /json|image|pdf/i.test(r.ctype)) return;
          var txt = extractText(r.body || '');
          if (txt.length > 150) item.page = txt.slice(0, 2000);
        }).catch(function () {}));
      })(list[i]);
    }
    await Promise.all(tasks);
    return list;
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

  /* ================= 语音输入 ================= */

  function openVoice() {
    voiceOpen = true;
    $('#voice').classList.add('on');
    $('#voiceTitle').textContent = '正在聆听…';
    $('#voiceText').textContent = '请说出你的问题';
    $('#voiceText').classList.add('dim');
  }
  function closeVoice() {
    voiceOpen = false;
    $('#voice').classList.remove('on');
  }
  function insertVoice(t) {
    var inp = $('#input');
    var v = inp.value.replace(/\s+$/, '');
    inp.value = v ? (v + (/[。！？,.!?；;]$/.test(v) ? '' : ' ') + t) : t;
    autoGrow(inp);
    syncSend();
    try { inp.focus(); } catch (e) {}
  }
  $('#btnMic').onclick = function () {
    if (voiceOpen) {
      if (hasNative() && window.AndroidNative.stopVoice) {
        try { window.AndroidNative.stopVoice(); } catch (e) {}
      }
      return;
    }
    if (!hasNative() || !window.AndroidNative.startVoice) {
      toast('当前环境不支持语音输入', true);
      return;
    }
    try { window.AndroidNative.startVoice(); }
    catch (e) { toast('语音识别不可用', true); }
  };
  $('#voiceCancel').onclick = function () {
    if (hasNative() && window.AndroidNative.cancelVoice) {
      try { window.AndroidNative.cancelVoice(); } catch (e) {}
    }
    closeVoice();
  };
  $('#voiceDone').onclick = function () {
    if (hasNative() && window.AndroidNative.stopVoice) {
      try { window.AndroidNative.stopVoice(); } catch (e) {}
    }
  };

  window.__voice = function (ev) {
    if (!ev) return;
    var st = ev.state;
    if (st === 'start' || st === 'ready') {
      openVoice();
    } else if (st === 'speaking') {
      $('#voiceTitle').textContent = '正在聆听…';
    } else if (st === 'rms') {
      var lv = Math.max(0, Math.min(1, (ev.level || 0) / 100));
      var bars = $$('#wave i');
      for (var i = 0; i < bars.length; i++) {
        bars[i].style.opacity = String(0.45 + lv * 0.6);
      }
    } else if (st === 'partial') {
      $('#voiceTitle').textContent = '正在聆听…';
      $('#voiceText').classList.remove('dim');
      $('#voiceText').textContent = ev.text || '';
    } else if (st === 'end') {
      $('#voiceTitle').textContent = '识别中…';
    } else if (st === 'final') {
      var t = (ev.text || '').trim();
      closeVoice();
      if (t) insertVoice(t);
      else toast('没有识别到内容', true);
    } else if (st === 'error') {
      closeVoice();
      toast(ev.text || '语音识别失败', true);
    } else if (st === 'cancel') {
      closeVoice();
    } else if (st === 'dialog') {
      closeVoice();
      toast('请在系统语音窗口里说话');
    }
  };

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
    if (!hasNative() || !window.AndroidNative.speak) {
      toast('当前环境不支持朗读', true);
      return;
    }
    if (speakingId === m.id) {
      try { window.AndroidNative.stopSpeak(); } catch (e) {}
      speakingId = null;
      refreshSpeechButtons();
      return;
    }
    speakingId = m.id;
    try {
      window.AndroidNative.speak(plainForSpeech(m.content));
    } catch (e) {
      speakingId = null;
      toast('朗读失败', true);
    }
    refreshSpeechButtons();
  }
  window.__tts = function (e) {
    var st = e && e.state;
    if (st === 'done' || st === 'error' || st === 'stop') {
      if (st === 'error') toast('朗读出错', true);
      speakingId = null;
      refreshSpeechButtons();
    }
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

  function openSettings() {
    $('#fKey').value = cfg.k || '';
    $('#fKey').type = 'password';
    $('#fBase').value = cfg.base || '';
    $('#fChatModel').value = cfg.chatModel || '';
    $('#fThinkModel').value = cfg.thinkModel || '';
    $('#fVisionModel').value = cfg.visionModel || '';
    $('#fSearchProvider').value = cfg.searchProvider || 'auto';
    $('#fSearchKey').value = cfg.searchKey || '';
    $('#fFetchPages').checked = !!cfg.fetchPages;
    $('#fSearchPages').value = String(cfg.searchPages || 4);
    $('#fTheme').value = cfg.theme || 'system';
    $('#fMax').value = String(cfg.maxMsgs == null ? 20 : cfg.maxMsgs);
    $('#fTemp').value = String(cfg.temp);
    $('#tempVal').textContent = String(cfg.temp);
    $('#fSys').value = cfg.sys || '';
    $('#modelChips').innerHTML = '';
    $('#balanceBox').textContent = '';
    syncSearchKeyField();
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
    box.innerHTML = '<span class="spinner"></span> 正在并行测试搜索引擎…';
    var enc = encodeURIComponent('APEC 峰会 2026');
    var tests = [
      ['必应RSS(cn)', 'https://cn.bing.com/search?q=' + enc + '&format=rss&count=5', parseBingRss],
      ['必应RSS(www)', 'https://www.bing.com/search?q=' + enc + '&format=rss&count=5', parseBingRss],
      ['必应网页', 'https://cn.bing.com/search?q=' + enc + '&count=10&setlang=zh-Hans', parseBingHtml],
      ['百度', 'https://www.baidu.com/s?wd=' + enc + '&ie=utf-8', parseBaiduHtml, 'https://www.baidu.com'],
      ['百度移动', 'https://m.baidu.com/s?word=' + enc, parseBaiduHtml, 'https://m.baidu.com'],
      ['搜狗', 'https://www.sogou.com/web?query=' + enc, parseSogouHtml, 'https://www.sogou.com'],
      ['360', 'https://www.so.com/s?q=' + enc, parseSoHtml, 'https://www.so.com'],
      ['Jina搜索', 'https://s.jina.ai/' + enc, parseMarkdownLinks, null, { 'Accept': 'text/plain' }],
      ['r.jina/必应', 'https://r.jina.ai/https://cn.bing.com/search?q=' + enc, parseMarkdownLinks, null, { 'Accept': 'text/plain' }],
      ['Mojeek', 'https://www.mojeek.com/search?q=' + enc, parseGenericHtml, 'https://www.mojeek.com']
    ];
    var rows = await Promise.all(tests.map(function (t) {
      var opt = { timeout: 12000, always: true };
      if (t[4]) opt.headers = t[4];
      return nativeFetch(t[1], opt).then(function (r) {
        var body = r.body || '';
        var cnt = 0;
        try { cnt = parseEngine({ parse: t[2], base: t[3] }, body).length; } catch (e) {}
        var extra = '';
        if (/验证码|安全验证|人机|拦截|访问异常|captcha|robot|denied/i.test(body.slice(0, 4000))) extra = ' · 疑似验证页';
        if (r.url && r.url !== t[1]) extra += ' · 已跳转';
        return t[0] + '：HTTP ' + r.status + ' · ' + (body.length / 1024).toFixed(1) + 'KB · 解析 ' + cnt + ' 条' + extra;
      }).catch(function (e) {
        return t[0] + '：失败 ' + ((e && e.message) || e);
      });
    }));
    diagText = 'DS Harness ' + BUILD + ' 联网自检\n搜索词：APEC 峰会 2026\n' + rows.join('\n');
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

  $('#btnSaveCfg').onclick = function () {
    cfg.k = $('#fKey').value.trim();
    cfg.base = $('#fBase').value.trim() || 'https://api.deepseek.com';
    cfg.chatModel = $('#fChatModel').value.trim() || 'deepseek-flash';
    cfg.thinkModel = $('#fThinkModel').value.trim() || 'deepseek-v4-pro';
    cfg.visionModel = $('#fVisionModel').value.trim();
    cfg.searchProvider = $('#fSearchProvider').value;
    cfg.searchKey = $('#fSearchKey').value.trim();
    cfg.fetchPages = $('#fFetchPages').checked;
    cfg.searchPages = Number($('#fSearchPages').value) || 4;
    cfg.theme = $('#fTheme').value;
    cfg.maxMsgs = Number($('#fMax').value) || 0;
    cfg.temp = Number($('#fTemp').value);
    cfg.sys = $('#fSys').value;
    saveCfg();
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
          if (!$('#fThinkModel').value || $('#fThinkModel').value === DEF_CFG.thinkModel) {
            $('#fThinkModel').value = id;
          }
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
        var c = b.currency === 'CNY' ? '¥' : ((b.currency || '') + ' ');
        html += '<div>余额 <b style="color:var(--text)">' + c + (b.total_balance || '0') +
          '</b> <span style="color:var(--text3)">赠送 ' + (b.granted_balance || '0') +
          ' / 充值 ' + (b.topped_up_balance || '0') + '</span></div>';
      });
      html += '<div style="color:' + (j.is_available ? 'var(--ok)' : 'var(--danger)') + '">' +
        (j.is_available ? '账户可用' : '账户不可用') + '</div>';
      box.innerHTML = html || '没有余额信息';
    } catch (e) {
      box.textContent = '查询失败：' + (e.message || e);
    }
  };

  $('#btnExport').onclick = function () {
    var data = {
      exportedAt: new Date().toISOString(),
      version: '2.2',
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
  };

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
    if (busy) { toast('正在生成，请先停止'); return; }
    newSession();
    closeDrawer();
    try { $('#input').focus(); } catch (e) {}
  };
  $('#btnNewChat').onclick = function () {
    if (busy) { toast('正在生成，请先停止'); return; }
    newSession();
    closeDrawer();
  };
  $('#btnSettingsRow').onclick = openSettings;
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
    if ($('#voice').classList.contains('on')) {
      if (hasNative() && window.AndroidNative.cancelVoice) {
        try { window.AndroidNative.cancelVoice(); } catch (e) {}
      }
      closeVoice();
      return true;
    }
    if ($('#sheetAsk').classList.contains('on')) { resolveAsk(null); return true; }
    var opened = $$('.sheet.on');
    if (opened.length) { opened[opened.length - 1].classList.remove('on'); return true; }
    if ($('#drawer').classList.contains('on')) { closeDrawer(); return true; }
    return false;
  };

  /* ================= 开屏 ================= */

  function boot() {
    var b = $('#boot');
    if (!b) return;
    var q = new URLSearchParams(location.search);
    if (q.has('noboot')) {
      b.parentNode && b.parentNode.removeChild(b);
      return;
    }
    var hide = function () {
      if (!b.classList.contains('gone')) {
        b.classList.add('gone');
        setTimeout(function () {
          if (b.parentNode) b.parentNode.removeChild(b);
        }, 460);
      }
    };
    setTimeout(hide, 950);
    b.onclick = hide;
  }

  /* ================= 启动 ================= */

  function init() {
    loadCfg();
    boot();
    applyTheme();
    loadSessions();
    applyTheme();
    renderAll();
    if ($('#drawerVer')) {
      $('#drawerVer').textContent = 'DS Harness 2.2 · ' + BUILD + ' · 非官方客户端';
    }
    if ($('#aboutVer')) {
      $('#aboutVer').innerHTML = 'v2.2 · 构建 ' + BUILD +
        ' · 会话与密钥只保存在本机<br>非官方客户端，仅用于连接你自己的 API';
    }
    if (!hasNative() && $('#previewBar')) $('#previewBar').classList.add('on');
    syncToggles();
    syncSend();
    openDB().catch(function () {});
    var q = new URLSearchParams(location.search);
    if (q.get('sheet') === 'settings') setTimeout(openSettings, 150);
    if (q.get('sheet') === 'attach') setTimeout(function () { openSheet('sheetAttach'); }, 150);
    if (q.get('drawer') === '1') setTimeout(openDrawer, 150);
    if (q.get('voice') === '1') setTimeout(openVoice, 200);
    if (!cfg.k && !localStorage.getItem('h_hint_key')) {
      try { localStorage.setItem('h_hint_key', '1'); } catch (e) {}
      setTimeout(function () { toast('首次使用：请在设置里填写 API Key'); }, 1100);
    }
  }

  init();
})();
