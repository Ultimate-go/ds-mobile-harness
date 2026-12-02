# -*- coding: utf-8 -*-
"""并行会话烟雾测试（浏览器内，mock 掉 /chat/completions 的 SSE）。

验证三件事：
1) 生成过程中可以新建会话并发送第二条消息（不再被 busy 拦住）；
2) 两个会话能同时生成并各自完成；
3) 生成中切回原会话，能看到流式内容继续增长。

用法：
  python tools\\parallel_smoke.py [--headed]
需要本机装有 playwright（Python 版）与 Chrome。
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
  const orig = window.fetch;
  window.__mockCalls = 0;
  const parts = ['这是', '第一段', '流式', '测试', '回复', '内容。'];
  window.fetch = function (url, opts) {
    const u = String(url || '');
    if (u.indexOf('/chat/completions') >= 0) {
      window.__mockCalls++;
      const enc = new TextEncoder();
      let i = 0;
      const stream = new ReadableStream({
        start(ctrl) {
          const tick = () => {
            if (i >= parts.length) {
              ctrl.enqueue(enc.encode('data: [DONE]\n\n'));
              try { ctrl.close(); } catch (e) {}
              return;
            }
            const payload = { model: 'mock-flash', choices: [{ delta: { content: parts[i] } }] };
            ctrl.enqueue(enc.encode('data: ' + JSON.stringify(payload) + '\n\n'));
            i++;
            setTimeout(tick, 70);
          };
          setTimeout(tick, 70);
        }
      });
      return Promise.resolve(new Response(stream, {
        status: 200, headers: { 'Content-Type': 'text/event-stream' }
      }));
    }
    return orig.apply(this, arguments);
  };
})();
"""

results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + (("  -> " + detail) if detail else ""))


class Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    handler = functools.partial(Quiet, directory=ASSETS)
    httpd = Server(("127.0.0.1", 0), handler)
    port = httpd.server_address[1]
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    url = "http://127.0.0.1:%d/index.html" % port

    headed = "--headed" in sys.argv
    with sync_playwright() as p:
        kw = {"headless": True}
        if os.path.exists(CHROME):
            kw["executable_path"] = CHROME
        browser = p.chromium.launch(**({"headless": False} if headed else kw))
        ctx = browser.new_context(viewport={"width": 420, "height": 880})
        page = ctx.new_page()
        page.add_init_script(MOCK)
        errs = []
        page.on("pageerror", lambda e: errs.append(str(e)))

        page.goto(url)
        page.evaluate(
            "localStorage.setItem('h_cfg', JSON.stringify({"
            "k:'test-key',base:'http://mock.local',chatModel:'deepseek-flash',"
            "web:false,smart:false,docAsk:false,maxParallel:3,temp:0.7}))"
        )
        page.evaluate("localStorage.removeItem('h_sessions');localStorage.removeItem('h_cur')")
        page.reload()
        page.wait_for_timeout(500)

        # 1) 第一会话开始生成
        page.fill("#input", "第一会话的问题")
        page.click("#btnSend")
        page.wait_for_timeout(220)

        # 2) 生成中直接新建会话（应被允许）
        page.evaluate("document.querySelector('#btnNew').click()")
        page.wait_for_timeout(150)
        title_now = page.evaluate("document.querySelector('#title').textContent")
        check("生成中可新建会话", title_now.strip() in ("新对话", ""), "title=" + title_now)

        # 3) 第二会话发送并生成
        page.fill("#input", "第二会话的问题")
        page.click("#btnSend")
        page.wait_for_timeout(300)
        calls = page.evaluate("window.__mockCalls")
        check("两个会话并发请求", calls >= 2, "mockCalls=%s" % calls)

        # 4) 生成中切回第一个会话（应看到已生成的流式内容）
        page.evaluate(
            "(() => { const rows = Array.from(document.querySelectorAll('.ditem'));"
            " const t = rows.find(r => (r.innerText||'').indexOf('第一会话') >= 0);"
            " if (t) t.click(); })()"
        )
        page.wait_for_timeout(300)
        mid = page.evaluate("document.querySelector('#chat').innerText || ''")
        title_mid = page.evaluate("document.querySelector('#title').textContent")
        dbg = page.evaluate(
            "(() => ({n: document.querySelectorAll('#chat .msg').length,"
            " cls: document.querySelector('#chat').className,"
            " ai: Array.from(document.querySelectorAll('#chat .msg.ai')).map(w => (w.innerText||'').slice(0,30))}))()"
        )
        check("切回生成中的会话可见部分内容", "这是" in mid or "第一段" in mid,
              "title=%s len=%d dbg=%s" % (title_mid, len(mid), json.dumps(dbg, ensure_ascii=False)))

        # 5) 等两个会话都完成
        page.wait_for_timeout(3200)
        js = (
            "(() => { const s = JSON.parse(localStorage.getItem('h_sessions')||'[]');"
            " return JSON.stringify(s.map(x => ({"
            "  t: x.title, n: x.messages.length,"
            "  c: (x.messages.filter(m=>m.role==='assistant').pop()||{}).content || '',"
            "  s: !!(x.messages.filter(m=>m.role==='assistant').pop()||{}).__streaming"
            "}))); })()"
        )
        data = json.loads(page.evaluate(js))
        done = [d for d in data if d["n"] >= 2 and len(d["c"]) > 0]
        check("两个会话都产出内容", len(done) >= 2, "sessions=%d done=%d" % (len(data), len(done)))
        check("没有残留 streaming 标记", all(not d["s"] for d in data), json.dumps(data, ensure_ascii=False)[:200])

        # 6) 按钮回到可发送状态（busy 已清）
        cls = page.evaluate("document.querySelector('#btnSend').className")
        check("发送按钮恢复可用", "stop" not in cls, "class=" + cls)

        check("无脚本异常", not errs, "; ".join(errs[:3]))
        browser.close()
    httpd.shutdown()

    bad = [r for r in results if not r[1]]
    print("==== 总计: PASS=%d FAIL=%d ====" % (len(results) - len(bad), len(bad)))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
