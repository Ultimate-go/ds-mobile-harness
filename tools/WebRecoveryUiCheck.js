'use strict';
/* F-02：直接运行 app.js 的恢复函数，并核对原生重建链路。
 * 函数抽取由 uicheck_lib 完成；源码断言使用宽松正则，不依赖精确空格与拼接写法；
 * 断言使用真实 PASS/FAIL 计数。 */
const fs = require('fs');
const path = require('path');
const lib = require('./uicheck_lib.js');

const root = path.resolve(__dirname, '..');
const js = lib.readUtf8(fs, path.join(root, 'app/src/main/assets/app.js'));
const java = lib.readUtf8(fs, path.join(root, 'app/src/main/java/com/ds/harness/MainActivity.java'));
const c = lib.makeCounter('WebRecoveryUiCheck');

function main() {
  const store = {};
  const input = { value: '' };
  let renders = 0, toastText = '', logText = '', snapshotId = '', snapshotDraft = '';
  const context = {
    K_SESS: 'h_sessions', K_CUR: 'h_cur',
    sessions: [
      { id: 'session-a', createdAt: 1, updatedAt: 2, messages: [{ id: 'm1', role: 'user', content: '保留我' }], draft: '旧草稿A' },
      { id: 'session-b', createdAt: 1, updatedAt: 1, messages: [], draft: '旧草稿B' }
    ],
    curId: 'session-b',
    localStorage: {
      getItem: k => store[k] || null,
      setItem: (k, v) => { store[k] = String(v); }
    },
    hasNative: () => true,
    AndroidNative: {
      recoverySnapshot: (id, draft) => { snapshotId = id; snapshotDraft = draft; }
    },
    loadSessions: () => {},
    renderAll: () => { renders++; },
    $: () => input,
    autoGrow: () => {}, syncSend: () => {},
    toast: text => { toastText = text; },
    dlog: (tag, text) => { logText = tag + ':' + text; }
  };
  const names = ['current', 'saveSessions', 'saveDraft', 'restoreAfterWebRecovery'];
  const loaded = lib.loadFunctions(context, js, names);
  c.eq(names.length, loaded, '抽取并装载恢复相关函数');

  input.value = '崩溃前最后输入';
  context.saveDraft();
  c.eq('崩溃前最后输入', context.sessions[1].draft, '输入立即更新会话草稿');
  c.ok(store.h_sessions.includes('崩溃前最后输入'), '输入立即写 localStorage，无 500ms 延迟');
  c.eq('session-b', snapshotId, '原生快照保存当前会话');
  c.eq('崩溃前最后输入', snapshotDraft, '原生快照保存最后输入');

  context.restoreAfterWebRecovery('session-a', '原生草稿优先');
  c.eq('session-a', context.curId, '恢复到崩溃前会话');
  c.eq('原生草稿优先', context.sessions[0].draft, '原生草稿覆盖旧值');
  c.eq('保留我', context.sessions[0].messages[0].content, '原会话消息保留');
  c.eq('原生草稿优先', input.value, '输入框恢复');
  c.eq('session-a', store.h_cur, '当前会话持久化');
  c.eq(1, renders, '恢复后重绘');
  c.ok(store.h_sessions.includes('原生草稿优先'), '恢复结果再次持久化');
  c.eq('原生草稿优先', snapshotDraft, '消费后原生快照更新');
  c.ok(toastText.includes('已恢复上次中断的会话与草稿'), '恢复提示');
  c.ok(logText.includes('F-02') && logText.includes('restore'), '恢复诊断日志');

  context.restoreAfterWebRecovery('session-b', '');
  c.eq('', context.sessions[1].draft, '空草稿可覆盖旧草稿');
  c.eq('', input.value, '空草稿输入框恢复');
  const before = context.sessions[1].draft;
  context.restoreAfterWebRecovery('missing', '不得写入别的会话');
  c.eq(before, context.sessions[1].draft, '未知会话不写错草稿');

  // 原生重建链路：宽松正则，忽略空格与字符串拼接写法
  const javaChecks = [
    [/\bonRenderProcessGone\s*\(/, '原生渲染进程回调'],
    [/\brecoverWebView\s*\(/, '回调进入重建'],
    [/webRecovery\s*\.\s*beginRecovery\s*\(/, '保存崩溃前快照'],
    [/\.destroy\s*\(/, '销毁旧 WebView'],
    [/\bcancelAllStreams\s*\(/, '取消旧网络流'],
    [/\bcreateWebView\s*\(/, '创建新 WebView'],
    [/\bloadApp\s*\(\s*true\s*\)/, '加载恢复页面'],
    [/\?noboot/, '恢复时跳过开屏'],
    [/\bwindow\s*\.\s*__webRecovered\b/, '页面就绪后恢复快照'],
    [/\brecoverySnapshot\s*\(/, '原生提供 recoverySnapshot 桥'],
    [/\bnotifyDone\s*\(/, '原生提供 notifyDone 桥']
  ];
  javaChecks.forEach(([re0, name]) => c.ok(re0.test(java), name));

  const goneIdx = java.search(/\bonRenderProcessGone\s*\(/);
  const recoverIdx = java.search(/\brecoverWebView\s*\(/);
  const retIdx = goneIdx >= 0 ? java.indexOf('return true', goneIdx) : -1;
  c.ok(goneIdx >= 0 && recoverIdx >= 0 && retIdx > recoverIdx,
       'recoverWebView 调用在 onRenderProcessGone 返回 true 之前');

  c.report();
}

try {
  main();
} catch (e) {
  console.error('WebRecoveryUiCheck ERROR: ' + (e && e.stack ? e.stack : e));
  process.exit(1);
}
