'use strict';
/* F-19：文档库条目与附件预览页分享入口的静态链路回归。
 * 全部断言使用宽松正则/语义检查，不依赖精确空格与字符串拼接写法；
 * 断言使用真实 PASS/FAIL 计数，不打印 "OK N/N" 自证。 */
const fs = require('fs');
const path = require('path');
const lib = require('./uicheck_lib.js');

const root = path.resolve(__dirname, '..');
const c = lib.makeCounter('DocShareUiCheck');

function hasId(html, id) {
  return new RegExp('<[^>]*\\sid\\s*=\\s*["\']' + lib.escapeReg(id) + '["\']').test(html);
}

function main() {
  const html = lib.readUtf8(fs, path.join(root, 'app/src/main/assets/index.html'));
  const js = lib.readUtf8(fs, path.join(root, 'app/src/main/assets/app.js'));
  const mainJava = lib.readUtf8(fs, path.join(root, 'app/src/main/java/com/ds/harness/MainActivity.java'));
  const provider = lib.readUtf8(fs, path.join(root, 'app/src/main/java/com/ds/harness/ShareProvider.java'));
  const docShare = lib.readUtf8(fs, path.join(root, 'app/src/main/java/com/ds/harness/DocShare.java'));
  const buildScript = lib.readUtf8(fs, path.join(root, 'tools/build_apk.ps1'));

  /* ---- 附件预览页（sheetDoc）---- */
  c.ok(hasId(html, 'btnDocShare'), '附件预览页存在 #btnDocShare 按钮');
  c.ok(hasId(html, 'btnDocCopy'), '附件预览页保留 #btnDocCopy');
  c.ok(/btnDocShare[\s\S]{0,240}?(onclick|addEventListener)/.test(js),
       'app.js 绑定 btnDocShare 点击');

  const shareCall = /AndroidNative\s*\.\s*shareText\s*\(([^;]*)\)\s*;/.exec(js);
  c.ok(!!shareCall, 'app.js 调用 AndroidNative.shareText');
  c.ok(!!shareCall && shareCall[1].indexOf(',') >= 0,
       'shareText 带附件名与正文两个参数（非单参）');

  /* ---- 文档库条目 ---- */
  c.ok(/['"]⇗['"]/.test(js), '文档库条目存在分享按钮 ⇗');
  c.ok(/aria-label/.test(js) && /分享/.test(js), '分享按钮带无障碍标签与分享文案');
  c.ok(/e\s*\.\s*stopPropagation\s*\(/.test(js), '分享点击阻止冒泡');
  c.ok(/AndroidNative\s*\.\s*docShare\s*\(/.test(js), '文档库条目调 docShare(id)');

  /* ---- 原生侧 ---- */
  c.ok(/@JavascriptInterface[\s\S]{0,140}?public\s+void\s+shareText\s*\(/.test(mainJava),
       'MainActivity 实现 shareText 桥');
  c.ok(/appendPath\s*\(\s*["']tmp["']\s*\)/.test(mainJava), 'shareText 走 tmp 段 URI');
  c.ok(/getFilesDir\s*\(\s*\)\s*,\s*["']share["']/.test(mainJava), 'shareText 写 files/share 目录');
  c.ok(/getBytes\s*\(\s*["']UTF-8["']\s*\)/.test(mainJava), '临时副本 UTF-8 编码');
  c.ok(/fileName\s*=\s*["']share-["']/.test(mainJava), '临时文件名 ASCII 前缀');
  c.ok(/["']doc["']\s*\.\s*equals\s*\(\s*root\s*\)/.test(provider) &&
       /["']tmp["']\s*\.\s*equals\s*\(\s*root\s*\)/.test(provider),
       'ShareProvider 路由 doc 与 tmp 两个只读段');
  c.ok(/\[A-Za-z0-9\]/.test(docShare), '文件名白名单保持严格');

  /* ---- 版本（动态解析比对，避免每轮硬编码）---- */
  const mVer = /\bVER\s*=\s*["']([^"']+)["']/.exec(js);
  const mVn = /\$versionName\s*=\s*["']([^"']+)["']/.exec(buildScript);
  const ver = mVer ? mVer[1] : null;
  const buildVer = mVn ? mVn[1] : null;
  c.ok(!!ver, 'app.js 可解析 VER');
  c.ok(!!buildVer, 'build_apk.ps1 可解析 $versionName');
  c.ok(!!ver && ver === buildVer, 'app.js 版本与构建脚本一致',
       'app.js=' + ver + ' build_apk.ps1=' + buildVer);
  c.ok(!!ver && new RegExp('v?' + lib.escapeReg(ver)).test(html),
       '关于页标注的版本与 app.js 一致');

  c.report();
}

try {
  main();
} catch (e) {
  console.error('DocShareUiCheck ERROR: ' + (e && e.stack ? e.stack : e));
  process.exit(1);
}
