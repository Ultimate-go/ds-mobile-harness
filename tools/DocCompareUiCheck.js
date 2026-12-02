'use strict';
/* D-12：直接运行 app.js 的对比问答/分组引用函数，并核对原生均衡取样链路。
 * 函数抽取由 uicheck_lib 完成；源码断言使用宽松正则，不依赖精确空格与拼接写法；
 * 断言使用真实 PASS/FAIL 计数。 */
const fs = require('fs');
const path = require('path');
const lib = require('./uicheck_lib.js');

const root = path.resolve(__dirname, '..');
const js = lib.readUtf8(fs, path.join(root, 'app/src/main/assets/app.js'));
const engine = lib.readUtf8(fs, path.join(root, 'app/src/main/java/com/ds/harness/DocEngine.java'));
const store = lib.readUtf8(fs, path.join(root, 'app/src/main/java/com/ds/harness/DocStore.java'));
const html = lib.readUtf8(fs, path.join(root, 'app/src/main/assets/index.html'));
const c = lib.makeCounter('DocCompareUiCheck');

function main() {
  const ctx = {
    esc: s => String(s == null ? '' : s).replace(/[&<>"']/g, ch => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    }[ch]))
  };
  const names = ['docCompareGroups', 'docCompareQuestion', 'docCompareSystemPrompt',
                 'docRefButton', 'docRefsHtml'];
  const loaded = lib.loadFunctions(ctx, js, names);
  c.eq(names.length, loaded, '抽取并装载对比问答函数');

  const refs = [
    { n: 1, docId: 'a', title: '年度报告', page: 3, label: '§2.1 预算' },
    { n: 2, docId: 'a', title: '年度报告', page: 5, label: '§3.1 风险' },
    { n: 3, docId: 'b', title: '审计标准', page: 8, label: '§4.2 限额' },
    { n: 4, docId: 'c', title: '员工手册', page: 2, label: '§1.2 考勤' }
  ];
  const groups = ctx.docCompareGroups(refs);
  c.eq(3, groups.length, '按三篇文档分组');
  c.eq('年度报告', groups[0].title, '保留文档标题');
  c.eq(2, groups[0].items.length, '同篇多段聚合');
  c.eq(3, groups[1].items[0].r.n, '保留原证据编号');
  c.eq(2, groups[1].items[0].i, '保留原始下标（0 起算）');

  c.eq(true, ctx.docCompareQuestion('对比两份报告的预算'), '识别对比类问题');
  c.eq(false, ctx.docCompareQuestion('明天天气怎么样'), '普通问题不进入对比模式');
  const prompt = ctx.docCompareSystemPrompt();
  ['【跨文档对比模式】', '按文档分别归纳', '一致、互补或相互冲突', '[doc:N]', '文档里没有提到']
    .forEach(s => c.ok(prompt.includes(s), '系统提示含 ' + s));

  const flat = ctx.docRefsHtml({ docRefs: refs });
  c.ok(flat.includes('class="docrefs"') && !flat.includes('docrefs cmp'), '普通模式保持平铺');
  c.ok(flat.indexOf('>1<') < flat.indexOf('>2<'), '普通模式保持原编号顺序');
  c.ok(flat.includes('data-docref="a"'), '普通模式可跳原文');

  const grouped = ctx.docRefsHtml({ docRefs: refs, docCompare: true, docCompareSet: 4 });
  c.ok(grouped.includes('docrefs cmp'), '对比模式启用分组容器');
  c.ok(grouped.includes('跨文档对比 · 3 篇 · 4 段依据'), '显示命中篇数与证据段数');
  c.ok(grouped.includes('年度报告') && grouped.includes('审计标准'), '每篇单独列标题');
  c.ok(grouped.includes('data-docref="a" data-docpage="3"'), '第一篇引用可跳转');
  c.ok(grouped.includes('data-docref="c" data-docpage="2"'), '第三篇引用可跳转');
  c.ok(grouped.includes('<b>3</b>') && grouped.includes('<b>4</b>'), '分组后仍保留原编号');
  c.eq(4, (grouped.match(/data-docref=/g) || []).length, '四段引用无遗漏');

  // 前端入口：宽松 id 正则，支持单/双引号
  c.ok(/<[^>]*\sid\s*=\s*["']btnDocCompare["']/.test(html), '文档库有对比提问入口');

  // app.js 链路：宽松正则，忽略空格与拼接写法
  [
    [/\bpack\s*\.\s*docCompare\b/, '多篇知识集自动进入对比模式'],
    [/\bsetIds\s*\.\s*length\s*>=\s*2\b/, '多篇知识集扩大证据预算'],
    [/\bai\s*\.\s*docCompare\b/, '助手消息持久化对比标记'],
    [/docCompareSystemPrompt\s*\(/, '对比模式注入系统提示'],
    [/docComparePrefix\s*\(/, '用户前缀包含对比任务'],
    [/docCompareQuestion\s*\(/, '快捷按钮/问句识别对比模式'],
    [/updateDocCompareButton\s*\(/, '知识集变化刷新按钮状态']
  ].forEach(([re0, name]) => c.ok(re0.test(js), name));

  // 原生契约：DocEngine.balanceHits 保留，DocStore.searchJson 调用它
  c.ok(/public\s+static\s+List\s*<\s*Hit\s*>\s+balanceHits\s*\(/.test(engine) ||
       /\bbalanceHits\s*\(/.test(engine), '原生内核实现 DocEngine.balanceHits');
  c.ok(/\bsearchJson\s*\(/.test(store), 'DocStore 提供 searchJson');
  c.ok(/DocEngine\s*\.\s*balanceHits\s*\(/.test(store), '检索层调用 DocEngine.balanceHits');

  c.report();
}

try {
  main();
} catch (e) {
  console.error('DocCompareUiCheck ERROR: ' + (e && e.stack ? e.stack : e));
  process.exit(1);
}
