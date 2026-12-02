'use strict';
/* D-01：直接加载 app.js 中的标签函数，验证筛选、持久化格式与删除清理。
 * 函数抽取由 uicheck_lib 完成（跳过字符串/注释/正则中的花括号），
 * 断言使用真实 PASS/FAIL 计数，不打印 "OK N/N" 自证。 */
const fs = require('fs');
const path = require('path');
const lib = require('./uicheck_lib.js');

const root = path.resolve(__dirname, '..');
const source = lib.readUtf8(fs, path.join(root, 'app/src/main/assets/app.js'));
const c = lib.makeCounter('DocTagsUiCheck');

function main() {
  const filterBox = {
    children: [],
    classList: { on: false, toggle(name, value) { this.on = !!value; } },
    set innerHTML(value) { this.children = []; },
    appendChild(node) { this.children.push(node); }
  };
  let renderCount = 0;
  const context = {
    DOC: { list: [], filter: '' },
    $: () => filterBox,
    el: (tag, className, text) => ({
      tag, className, textContent: text, attrs: {}, onclick: null,
      setAttribute(name, value) { this.attrs[name] = value; }
    }),
    renderDocList: () => {
      renderCount++;
      if (context.renderDocTagFilters) context.renderDocTagFilters();
    }
  };
  const names = [
    'normalizeDocTags', 'docTagsOf', 'allDocTags', 'docMatchesTag', 'renderDocTagFilters'
  ];
  const loaded = lib.loadFunctions(context, source, names);
  c.eq(names.length, loaded, '抽取并装载标签函数');

  c.eq(['工作', '报告', '研究'], context.normalizeDocTags(' 工作，报告、工作\n研究 '), '分隔符与去重');
  c.eq(8, context.normalizeDocTags('1,2,3,4,5,6,7,8,9,10').length, '最多八个标签');
  c.eq(20, Array.from(context.normalizeDocTags('一二三四五六七八九十甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未')[0]).length,
       '单个标签最多二十字符');
  c.eq(['constructor', 'toString'], context.normalizeDocTags('constructor,toString'), '特殊名称不被对象原型吞掉');

  context.DOC.list = Array.from({ length: 10 }, (_, i) => ({
    id: 'doc-' + i,
    tags: (i % 2 ? '项目' : '财务') + ',共享' + (i === 9 ? ',独有' : '')
  }));
  c.eq(10, context.DOC.list.length, '十篇测试文档');
  context.DOC.filter = '财务';
  c.eq(5, context.DOC.list.filter(context.docMatchesTag).length, '财务标签筛选');
  context.DOC.filter = '项目';
  c.eq(5, context.DOC.list.filter(context.docMatchesTag).length, '项目标签筛选');
  context.DOC.filter = '独有';
  c.eq(1, context.DOC.list.filter(context.docMatchesTag).length, '独有标签筛选');
  context.DOC.filter = '不存在';
  c.eq(0, context.DOC.list.filter(context.docMatchesTag).length, '无匹配标签');

  // 模拟原生 SQLite 写入后重启：只经过 JSON 序列化/读取，不保留内存对象引用。
  const reopened = JSON.parse(JSON.stringify(context.DOC.list));
  context.DOC.list = reopened;
  context.DOC.filter = '项目';
  c.eq(5, context.DOC.list.filter(context.docMatchesTag).length, '模拟重启后筛选不变');
  c.eq(['项目', '共享', '独有'], context.docTagsOf(reopened[9]), '模拟重启后标签不变');

  reopened[0].tags = context.normalizeDocTags('合同,合同,重要').join(',');
  c.eq(['合同', '重要'], context.docTagsOf(reopened[0]), '编辑标签并去重');
  reopened[0].tags = context.normalizeDocTags('').join(',');
  c.eq([], context.docTagsOf(reopened[0]), '清空标签');
  reopened.splice(9, 1);
  c.ok(context.allDocTags().indexOf('独有') < 0, '删除文档后标签不再出现');

  context.DOC.filter = '';
  context.renderDocTagFilters();
  c.ok(filterBox.classList.on, '标签筛选栏显示');
  c.eq(context.allDocTags().length + 1, filterBox.children.length, '全部与标签筛选按钮');
  const target = filterBox.children.find(b => b.textContent === '# 财务');
  c.ok(!!target, '财务筛选按钮存在');
  if (target) target.onclick();
  c.eq('财务', context.DOC.filter, '点击按钮设置筛选');
  c.eq(1, renderCount, '点击按钮刷新列表');
  const active = filterBox.children.find(b => b.textContent === '# 财务');
  c.ok(!!active, '财务筛选按钮仍存在');
  if (active) c.eq('true', active.attrs['aria-pressed'], '筛选按钮无障碍状态');

  context.DOC.list = [{ tags: 'Work' }, { tags: 'work,其他' }];
  c.eq(['Work', '其他'], context.allDocTags(), '跨文档标签按大小写合并');
  context.DOC.filter = 'work';
  c.eq(2, context.DOC.list.filter(context.docMatchesTag).length, '跨文档大小写筛选');

  c.report();
}

try {
  main();
} catch (e) {
  console.error('DocTagsUiCheck ERROR: ' + (e && e.stack ? e.stack : e));
  process.exit(1);
}
