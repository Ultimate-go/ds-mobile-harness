'use strict';
/* 功能审计对象静态校验：
 *  - 解析 app.js 中 window.__featureAudit = { ... }（简单字符串/布尔对象）
 *  - 校验 19 个功能编号存在、ok === true、evidence 非空
 *  - 校验 19 组 H→F 映射
 * 输出真实 PASS/FAIL 计数，任一失败退出码 1。
 */
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const lib = require('./uicheck_lib.js');

const root = path.resolve(__dirname, '..');
const c = lib.makeCounter('FeatureAuditCheck');

const FEATURES = [
  'F-03', 'F-08', 'F-12', 'F-13', 'F-15', 'F-16', 'F-21', 'F-24', 'F-25',
  'F-26', 'F-27', 'F-28', 'F-29', 'F-32', 'F-33', 'F-35', 'F-36', 'F-38', 'F-39'
];

const H_MAP = [
  ['H-01', 'F-03'], ['H-02', 'F-12'], ['H-03', 'F-21'], ['H-04', 'F-24'],
  ['H-05', 'F-33'], ['H-06', 'F-08'], ['H-07', 'F-13'], ['H-08', 'F-15'],
  ['H-09', 'F-16'], ['H-10', 'F-25'], ['H-11', 'F-26'], ['H-12', 'F-27'],
  ['H-13', 'F-28'], ['H-14', 'F-29'], ['H-15', 'F-32'], ['H-16', 'F-35'],
  ['H-17', 'F-36'], ['H-18', 'F-38'], ['H-19', 'F-39']
];

function parseAuditObject(js) {
  const m = /window\s*\.\s*__featureAudit\s*=\s*\{/.exec(js);
  if (!m) throw new Error('app.js 中找不到 window.__featureAudit = { ... } 赋值');
  const openIdx = m.index + m[0].length - 1; // 指向 '{'
  const region = lib.scanRegion(js, openIdx, '{', '}');
  if (!region) throw new Error('window.__featureAudit 对象花括号未闭合');
  const objSrc = js.slice(region.open, region.close + 1);
  let audit;
  try {
    audit = vm.runInNewContext('(' + objSrc + ')', Object.create(null), { timeout: 2000 });
  } catch (e) {
    throw new Error('window.__featureAudit 对象无法解析（应为简单字符串/布尔对象）: '
      + (e && e.message ? e.message : e));
  }
  if (!audit || typeof audit !== 'object') {
    throw new Error('window.__featureAudit 不是对象');
  }
  return { audit: audit, src: objSrc };
}

function auditSubMaps(audit) {
  // 若 H 映射也内嵌在审计对象里（如 H / hMap / mapping 子对象），一并纳入
  const subs = [];
  for (const key of Object.keys(audit)) {
    const v = audit[key];
    if (v && typeof v === 'object' && !Array.isArray(v)) subs.push(v);
  }
  return subs;
}

function main() {
  const js = lib.readUtf8(fs, path.join(root, 'app/src/main/assets/app.js'));
  c.eq(FEATURES.length, 19, '功能编号清单数量');
  c.eq(H_MAP.length, 19, 'H 映射清单数量');

  let parsed;
  try {
    parsed = parseAuditObject(js);
    c.ok(true, '解析 window.__featureAudit 对象');
  } catch (e) {
    c.ok(false, '解析 window.__featureAudit 对象', e && e.message ? e.message : String(e));
    c.report();
    return;
  }
  const audit = parsed.audit;
  const subMaps = auditSubMaps(audit);

  for (const f of FEATURES) {
    const present = Object.prototype.hasOwnProperty.call(audit, f);
    c.ok(present, '存在功能编号 ' + f);
    const v = audit[f];
    c.ok(!!v && v.ok === true, f + '.ok === true',
         '实际=' + JSON.stringify(v && v.ok));
    c.ok(!!v && typeof v.evidence === 'string' && v.evidence.trim().length > 0,
         f + '.evidence 非空');
  }

  c.ok(/H-\d{2}/.test(js) || subMaps.length > 0, 'app.js 含 H 编号映射');
  for (const [h, f] of H_MAP) {
    const kv = new RegExp("['\"]?" + h + "['\"]?\\s*[:=]\\s*['\"]?" + f + "['\"]?");
    const sameLine = new RegExp(h + "[^\\n]{0,160}?" + f);
    let inSub = false;
    for (const sub of subMaps) {
      if (Object.prototype.hasOwnProperty.call(sub, h)) {
        const v = sub[h];
        if (v === f) inSub = true;
        else if (typeof v === 'string' && v.indexOf(f) >= 0) inSub = true;
        else if (v && typeof v === 'object' &&
                 (v.f === f || v.F === f || v.id === f || v.feature === f)) inSub = true;
      }
      // 也兼容「键为 F 编号、值为 H 编号」的反向映射
      if (Object.prototype.hasOwnProperty.call(sub, f) && sub[f] === h) inSub = true;
    }
    c.ok(kv.test(js) || sameLine.test(js) || inSub,
         'H 映射 ' + h + ' → ' + f);
  }

  c.report();
}

try {
  main();
} catch (e) {
  console.error('FeatureAuditCheck ERROR: ' + (e && e.stack ? e.stack : e));
  process.exit(1);
}
