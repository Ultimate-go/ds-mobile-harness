'use strict';
/* UI 检查脚本共享工具：
 *  - scanRegion / extractFunction：按词法状态跳过 ' " ` 字符串、// 与 /* 注释、
 *    以及正则字面量，只统计真实代码里的花括号，避免被字符串/注释/正则里的
 *    { } 干扰；同时兼容 function name(){} 与 window.name = function(){} 等写法。
 *  - makeCounter / loadFunctions：真实 PASS/FAIL 计数，绝不打印 "OK N/N" 自证。
 */
const vm = require('vm');

function escapeReg(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/* 判断位置 i 处的 '/' 是正则字面量开始还是除号：
 * 向前跳过空白后，若上一个有意义字符是「表达式延续符」/ 空，或上一个单词是
 * 可后接正则的关键字，则视为正则开始。 */
function isRegexStartAt(source, i) {
  let j = i - 1;
  while (j >= 0 && /\s/.test(source[j])) j--;
  if (j < 0) return true;
  const prevChar = source[j];
  if (/[=([{,:;!&|?+\-*%^~<>]/.test(prevChar)) return true;
  let k = j;
  while (k >= 0 && /[A-Za-z0-9_$]/.test(source[k])) k--;
  const prevWord = source.slice(k + 1, j + 1);
  return /^(return|case|throw|typeof|instanceof|in|of|new|delete|void|yield|await|do|else)$/.test(prevWord);
}

/* 从 start 起，找到第一个真实代码里的 openCh 并配对到 closeCh。
 * 返回 {open, close}（索引）或 null。 */
function scanRegion(source, start, openCh, closeCh) {
  const n = source.length;
  let i = start;
  let state = 'code'; // code | sq | dq | tpl | line | block | regex
  let regexClass = false;
  let open = -1;
  let depth = 0;

  while (i < n) {
    const c = source[i];
    const c2 = source[i + 1];

    if (state === 'line') {
      if (c === '\n') state = 'code';
      i++;
      continue;
    }
    if (state === 'block') {
      if (c === '*' && c2 === '/') { state = 'code'; i += 2; continue; }
      i++;
      continue;
    }
    if (state === 'sq' || state === 'dq' || state === 'tpl') {
      if (c === '\\') { i += 2; continue; }
      const q = state === 'sq' ? "'" : state === 'dq' ? '"' : '`';
      if (c === q) state = 'code';
      i++;
      continue;
    }
    if (state === 'regex') {
      if (c === '\\') { i += 2; continue; }
      if (c === '[') { regexClass = true; i++; continue; }
      if (c === ']') { regexClass = false; i++; continue; }
      if (c === '/' && !regexClass) { state = 'code'; i++; continue; }
      i++;
      continue;
    }

    // ---- code ----
    if (c === "'") { state = 'sq'; i++; continue; }
    if (c === '"') { state = 'dq'; i++; continue; }
    if (c === '`') { state = 'tpl'; i++; continue; }
    if (c === '/' && c2 === '/') { state = 'line'; i += 2; continue; }
    if (c === '/' && c2 === '*') { state = 'block'; i += 2; continue; }
    if (c === '/' && isRegexStartAt(source, i)) {
      state = 'regex'; regexClass = false; i++; continue;
    }
    if (c === openCh) {
      if (open < 0) { open = i; depth = 1; } else depth++;
      i++;
      continue;
    }
    if (c === closeCh) {
      if (open >= 0) {
        depth--;
        if (depth === 0) return { open: open, close: i };
      }
      i++;
      continue;
    }
    i++;
  }
  return null;
}

/* 抽取具名函数（或 window.name = function / name: function）的完整源码。 */
function extractFunction(source, name) {
  const n = escapeReg(name);
  const decl = new RegExp(
    '(?:function\\s+' + n + '\\s*\\(|' +
    '(?:window\\s*\\.\\s*)?' + n + '\\s*=\\s*function\\s*\\(|' +
    n + '\\s*:\\s*function\\s*\\()');
  const m = decl.exec(source);
  if (!m) throw new Error('找不到函数定义: ' + name);
  const parenOpen = source.indexOf('(', m.index);
  if (parenOpen < 0) throw new Error('找不到参数列表: ' + name);
  const paren = scanRegion(source, parenOpen, '(', ')');
  if (!paren) throw new Error('参数列表未闭合: ' + name);
  const body = scanRegion(source, paren.close + 1, '{', '}');
  if (!body) throw new Error('函数体花括号未闭合: ' + name);
  return source.slice(m.index, body.close + 1);
}

/* 在 vm 上下文里装载若干函数；兼容函数声明与 window.name 赋值写法。 */
function loadFunctions(ctx, source, names) {
  vm.createContext(ctx);
  if (!ctx.window) ctx.window = ctx;
  let loaded = 0;
  for (const name of names) {
    const src = extractFunction(source, name);
    try {
      vm.runInContext(src, ctx, { filename: name + '.extracted.js' });
    } catch (e) {
      throw new Error('装载函数 ' + name + ' 失败: ' + (e && e.message ? e.message : e));
    }
    loaded++;
  }
  return loaded;
}

/* 真实断言计数器。 */
function makeCounter(title) {
  let pass = 0;
  let fail = 0;
  function ok(cond, label, detail) {
    if (cond) { pass++; return true; }
    fail++;
    console.log('  FAIL  ' + label + (detail ? ' | ' + detail : ''));
    return false;
  }
  function eq(expected, actual, label) {
    const e = JSON.stringify(expected);
    const a = JSON.stringify(actual);
    return ok(e === a, label + ' | 期望=' + e + ' 实际=' + a);
  }
  function re(pattern, source, label) {
    return ok(pattern.test(source), label);
  }
  function report() {
    console.log(title + ': PASS=' + pass + ' FAIL=' + fail);
    if (fail > 0) process.exit(1);
    return pass;
  }
  return { ok, eq, re, report, counts: function () { return { pass: pass, fail: fail }; } };
}

/* 读文件：失败时给出清晰错误。 */
function readUtf8(fs, path) {
  return fs.readFileSync(path, 'utf8');
}

module.exports = {
  scanRegion: scanRegion,
  extractFunction: extractFunction,
  loadFunctions: loadFunctions,
  makeCounter: makeCounter,
  escapeReg: escapeReg,
  readUtf8: readUtf8
};
