# -*- coding: utf-8 -*-
"""官方服务端 Web Tools 解析自检（mock SSE）。

验证：
  · server_tool_calls → 来源卡片（ai.sources）
  · delta.title → 会话标题
  · 流式内容正常落盘，无脚本异常
"""
import functools
import http.server
import json
import os
import socketserver
import sys
import threading

from playwright.sync_api import sync_playwright

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets")
CHROME = r"C:\Program Files\Google\Chrome\Application\chrome.exe"

MOCK = r"""
(() => {
  const chunk = (o) => 'data: ' + JSON.stringify(o) + '\n\n';
  window.__calls = 0;
  window.AndroidNative = {
    httpStream: function (id, url, headersJson, bodyJson) {
      window.__calls++;
      let body = {};
      try { body = JSON.parse(bodyJson || '{}'); } catch (e) {}
      const withTools = !!(body.tools && body.tools.length);
      const parts = [];
      if (withTools) {
        parts.push(chunk({ choices: [{ delta: {}, server_tool_event: {
          type: 'call_started', step: 0,
          call: { index: 0, kind: 'deep_search', action: { type: 'search', queries: ['何良 site:xidian.edu.cn'] } }
        } }] }));
      }
      parts.push(chunk({ choices: [{ delta: { content: '根据官方检索，' } }] }));
      parts.push(chunk({ choices: [{ delta: { content: '这是最终回答。' } }] }));
      const last = { choices: [{ delta: {} }] };
      if (withTools) {
        last.choices[0].delta.server_tool_calls = [{
          index: 0, reasoning_content: '',
          calls: [{
            index: 0, id: 'srvtoolu_s_00_x', type: 'deepseek_web_search', kind: 'search',
            action: { type: 'search', queries: ['何良 site:xidian.edu.cn'] },
            status: 'completed',
            sources: [
              { type: 'url', url: 'https://web.xidian.edu.cn/heliang/', title: '何良 - 西安电子科技大学', snippet: '教授', site_name: '西电' },
              { type: 'url', url: 'https://www.xidian.edu.cn/', title: '西安电子科技大学', snippet: '官方', site_name: '西电官网' }
            ]
          }]
        }];
        last.choices[0].delta.title = '何良是谁';
        last.choices[0].delta.annotations = [
          { type: 'url_citation', url_citation: { url: 'https://web.xidian.edu.cn/heliang/', title: '何良', start_index: 0, end_index: 5 } }
        ];
      }
      parts.push(chunk(last));
      parts.push('data: [DONE]\n\n');
      let i = 0;
      const tick = function () {
        if (i < parts.length) {
          try { window.__streamChunk(id, parts[i]); } catch (e) {}
          i++;
          setTimeout(tick, 25);
        } else {
          try { window.__streamEnd(id); } catch (e) {}
        }
      };
      setTimeout(tick, 20);
    },
    cancelStream: function () {},
    recoverySnapshot: function () {},
    httpFetch: function (id, url) {
      try { window.__http(id, { ok: false, status: 500, error: 'mock' }); } catch (e) {}
    }
  };
})();
"""

results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + (("  -> " + detail) if detail else ""))


class Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *a):
        pass


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    httpd = Server(("127.0.0.1", 0), functools.partial(Quiet, directory=ASSETS))
    port = httpd.server_address[1]
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    url = "http://127.0.0.1:%d/index.html" % port

    with sync_playwright() as p:
        kw = {"headless": True}
        if os.path.exists(CHROME):
            kw["executable_path"] = CHROME
        browser = p.chromium.launch(**kw)
        ctx = browser.new_context(viewport={"width": 420, "height": 880})
        page = ctx.new_page()
        page.add_init_script(MOCK)
        errs = []
        page.on("pageerror", lambda e: errs.append(str(e)))

        page.goto(url)
        page.evaluate(
            "localStorage.setItem('h_cfg', JSON.stringify({"
            "k:'test-key',base:'http://mock.local',chatModel:'deepseek-flash',"
            "web:true,smart:true,docAsk:false,maxParallel:3,temp:0.7,safety:true,thinking:true}))"
        )
        page.evaluate("localStorage.removeItem('h_sessions');localStorage.removeItem('h_cur')")
        page.reload()
        page.wait_for_timeout(400)

        page.fill("#input", "联网查一下何良")
        page.click("#btnSend")
        page.wait_for_timeout(2000)

        js = ("(() => { const s = JSON.parse(localStorage.getItem('h_sessions')||'[]')[0];"
              " const a = (s.messages.filter(m=>m.role==='assistant').pop())||{};"
              " return JSON.stringify({title: s.title, c: a.content||'',"
              " src: (a.sources||[]).length, tr: (a.trace||[]).length, err: a.err||''}); })()")
        d = json.loads(page.evaluate(js))
        check("服务端工具结果落成来源卡片", d["src"] >= 2, "sources=%s" % d["src"])
        check("检索轨迹已记录", d["tr"] >= 1, "trace=%s" % d["tr"])
        check("会话标题由模型生成", d["title"] == "何良是谁", "title=%s" % d["title"])
        check("正文完整", "最终回答" in d["c"], d["c"][:40])
        check("无报错气泡", not d["err"], d["err"][:60])
        check("无脚本异常", not errs, "; ".join(errs[:2]))
        browser.close()
    httpd.shutdown()

    bad = [r for r in results if not r[1]]
    print("==== 总计: PASS=%d FAIL=%d ====" % (len(results) - len(bad), len(bad)))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
