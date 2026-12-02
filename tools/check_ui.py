#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""前端静态自检（最终契约版，只读取本工作区内的文件）。

覆盖：
  * HTML id（单/双引号）、重复 id、JS 选择器 $() 字面量、openSheet/closeSheet 字面量
  * 图标 <symbol> 定义、原生桥名、window.__* 回调与 Java 注入的关键回调
  * 最终契约要求的 DOM / 函数 / 桥方法
  * 多来源版本号交叉一致性（不硬编码任何版本值，全部由文件解析后比较）

输出真实断言计数 PASS=<x> FAIL=<y>；任一失败退出码 1。
当前代码若尚未满足最终契约，会明确记为 FAIL，不会假通过。
"""
import collections
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets")
JAVA_DIR = os.path.join(ROOT, "app", "src", "main", "java", "com", "ds", "harness")
TOOLS = os.path.join(ROOT, "tools")

# ---- 可配置：重复 id 检查时排除的 SVG defs 标签（明确列出，便于审计） ----
# 这些标签的 id 属于 SVG <defs> 内部引用（图标 / 渐变 / 裁剪 / 滤镜），
# 作用域与业务 DOM 元素不同，允许同名或仅作一次性引用；
# 其余 id 一律按「重复即失败」处理。配置与命中结果都会打印出来。
DUP_ID_EXCLUDE_TAGS = frozenset({
    "symbol", "lineargradient", "radialgradient", "clippath",
    "pattern", "mask", "filter", "marker", "stop",
})

# 图标引用必须都有对应的 <symbol> 定义；不再设置白名单放行。

PASS = 0
FAIL = 0


def check(cond, name, detail=""):
    """一条真实断言：成功累加 PASS，失败累加 FAIL 并打印清晰信息。"""
    global PASS, FAIL
    if cond:
        PASS += 1
    else:
        FAIL += 1
        print("FAIL: " + name + ((" | " + detail) if detail else ""))
    return bool(cond)


def read(path):
    with open(path, "r", encoding="utf-8") as f:
        return f.read()


def first(pattern, text, flags=0):
    m = re.search(pattern, text, flags)
    return m.group(1) if m else None


def esc(s):
    return re.escape(s)


def finalize():
    print("PASS=%d FAIL=%d" % (PASS, FAIL))
    return 1 if FAIL else 0


def tag_at(text, pos):
    """返回 pos 所在标签的标签名（小写），用于重复 id 的排除判断。"""
    lt = text.rfind("<", 0, pos)
    gt = text.rfind(">", 0, pos)
    if lt < 0 or lt <= gt:
        return ""
    m = re.match(r"<\s*([A-Za-z][A-Za-z0-9:_-]*)", text[lt:pos])
    return m.group(1).lower() if m else ""


def semver(text):
    """从一段文本里提取第一个 x.y[.z] 形式的版本号。"""
    if text is None:
        return None
    m = re.search(r"v?(\d+(?:\.\d+)+)", text)
    return m.group(1) if m else None


def elem_text(html, dom_id):
    """取含指定 id 的元素其第一段纯文本（到第一个子标签为止）。"""
    m = re.search(r"<[^>]*\sid\s*=\s*[\"']" + esc(dom_id) + r"[\"'][^>]*>([^<]*)<", html)
    return m.group(1) if m else None


def has_js_def(js, name):
    """函数是否存在，兼容 function/name=function/window.name=/对象字面量等写法。"""
    n = esc(name)
    patterns = (
        r"\bfunction\s+" + n + r"\s*\(",
        r"\bwindow\s*\.\s*" + n + r"\s*=",
        r"\b" + n + r"\s*=\s*function\b",
        r"\b" + n + r"\s*:\s*function\b",
    )
    return any(re.search(p, js) for p in patterns)


def main():
    # ---- 文件就位（缺文件明确失败，不静默跳过） ----
    needed = collections.OrderedDict([
        ("index.html", os.path.join(ASSETS, "index.html")),
        ("app.js", os.path.join(ASSETS, "app.js")),
        ("MainActivity.java", os.path.join(JAVA_DIR, "MainActivity.java")),
        ("build_apk.ps1", os.path.join(TOOLS, "build_apk.ps1")),
        ("app/build.gradle", os.path.join(ROOT, "app", "build.gradle")),
        ("README.md", os.path.join(ROOT, "README.md")),
    ])
    for label, path in needed.items():
        check(os.path.isfile(path), "文件存在: " + label, path)
    if FAIL:
        return finalize()

    html = read(needed["index.html"])
    js = read(needed["app.js"])
    java_all = ""
    for name in sorted(os.listdir(JAVA_DIR)):
        if name.endswith(".java"):
            java_all += read(os.path.join(JAVA_DIR, name))
    build_script = read(needed["build_apk.ps1"])
    gradle = read(needed["app/build.gradle"])
    readme = read(needed["README.md"])

    # ---- 1) HTML id：同时支持单引号与双引号 ----
    id_re = re.compile(r"(?:^|[\s<])id\s*=\s*(?P<q>[\"'])(?P<v>[^\"']+)(?P=q)", re.M)
    occurrences = collections.defaultdict(list)
    for m in id_re.finditer(html):
        occurrences[m.group("v")].append(tag_at(html, m.start()))
    ids = set(occurrences)
    check(len(ids) > 0, "解析到 HTML id", "count=%d" % len(ids))

    # ---- 2) 重复 id（排除规则明确打印） ----
    print("重复 id 排除标签配置: " + ", ".join(sorted(DUP_ID_EXCLUDE_TAGS)))
    dups = {k: v for k, v in occurrences.items() if len(v) > 1}
    excluded = {k: v for k, v in dups.items()
                if v and all(t in DUP_ID_EXCLUDE_TAGS for t in v)}
    real_dups = {k: v for k, v in dups.items() if k not in excluded}
    if excluded:
        print("按配置排除的重复 id: " + ", ".join(
            "%s(%s)" % (k, "/".join(t or "?" for t in v)) for k, v in sorted(excluded.items())))
    check(not real_dups, "无重复业务 DOM id",
          "重复: " + ", ".join("%s x%d" % (k, len(v)) for k, v in sorted(real_dups.items())))

    # ---- 3) JS 选择器字面量：$('#id') 与 $("#id") ----
    sel_re = re.compile(r"\$\(\s*([\"'])\#([A-Za-z0-9_-]+)\1\s*\)")
    used = set(m.group(2) for m in sel_re.finditer(js))
    check(len(used) > 0, "解析到 JS 选择器", "count=%d" % len(used))
    missing_dom = sorted(used - ids)
    check(not missing_dom, "JS 选择器均有对应 DOM",
          "缺失: " + ", ".join(missing_dom))

    # ---- 4) openSheet / closeSheet / data-close 字面量 ----
    sheet_call_re = re.compile(
        r"\b(?:openSheet|closeSheet)\s*\(\s*([\"'])([A-Za-z0-9_-]+)\1\s*\)")
    data_close_re = re.compile(r"\bdata-close\s*=\s*([\"'])([A-Za-z0-9_-]+)\1")
    sheet_ids = set(m.group(2) for m in sheet_call_re.finditer(js))
    sheet_ids |= set(m.group(2) for m in data_close_re.finditer(html))
    check(len(sheet_ids) > 0, "解析到 sheet 字面量", "count=%d" % len(sheet_ids))
    for sid in sorted(sheet_ids):
        check(sid in ids, "sheet 字面量有对应 DOM: " + sid)

    # ---- 5) 图标定义 ----
    symbol_re = re.compile(
        r"<\s*symbol\b[^>]*?\sid\s*=\s*([\"'])(i-[^\"']+)\1", re.I)
    symbols = set(m.group(2) for m in symbol_re.finditer(html))
    icon_ref_re = re.compile(r"#(i-[A-Za-z0-9_-]+)")
    icon_refs = set(icon_ref_re.findall(html)) | set(icon_ref_re.findall(js))
    check(len(symbols) > 0, "解析到 <symbol> 图标定义", "count=%d" % len(symbols))
    bad_icons = sorted(icon_refs - symbols)
    check(not bad_icons, "图标引用均有 <symbol> 定义",
          "未定义: " + ", ".join(bad_icons))

    # ---- 6) 原生桥名：JS 调用的 AndroidNative.xxx 必须有 @JavascriptInterface 实现 ----
    bridge_impl = set(re.findall(
        r"@JavascriptInterface[\s\S]{0,120}?\bpublic\s+(?:void|String|boolean|int|long)\s+([A-Za-z0-9_]+)\s*\(",
        java_all))
    bridge_calls = set(re.findall(r"\bAndroidNative\s*\.\s*([A-Za-z0-9_]+)", js))
    check(len(bridge_impl) > 0, "解析到 Java 桥方法", "count=%d" % len(bridge_impl))
    check(len(bridge_calls) > 0, "解析到 JS 桥调用", "count=%d" % len(bridge_calls))
    for call in sorted(bridge_calls):
        check(call in bridge_impl, "JS 桥调用已实现: " + call)

    # ---- 7) window.__* 回调：JS 定义集合 与 Java 注入集合 ----
    js_globals = set(re.findall(r"\bwindow\s*\.\s*(__[A-Za-z0-9_]+)\s*=", js))
    java_injects = set(re.findall(r"\bwindow\s*\.\s*(__[A-Za-z0-9_]+)", java_all))
    print("统计: js window.__ 定义=%d, java window.__ 注入=%d, 桥实现=%d, 桥调用=%d"
          % (len(js_globals), len(java_injects), len(bridge_impl), len(bridge_calls)))
    unpaired = sorted(java_injects - js_globals)
    if unpaired:
        print("提示: Java 注入但 JS 未直接定义（不单独判失败）: " + ", ".join(unpaired))

    # 前端最终契约：必须提供的 window.__* 与函数
    required_js_globals = [
        "__featureAudit", "__deepLink", "__backupDone", "__backupFailed",
        "__saved", "__webRecovered",
    ]
    required_js_funcs = [
        "restoreAfterWebRecovery", "docCompareGroups", "docCompareQuestion",
        "docCompareSystemPrompt", "docRefButton", "docRefsHtml",
    ]
    for name in required_js_globals:
        check(name in js_globals, "前端契约 window." + name)
    for name in required_js_funcs:
        check(has_js_def(js, name), "前端契约函数/全局: " + name)

    # 前端最终契约：必须存在的 DOM id
    for dom_id in ["btnDocShare", "btnDocCompare", "btnBackupExport", "btnBackupImport"]:
        check(dom_id in ids, "前端契约 DOM #" + dom_id)

    # 原生最终契约：Java 注入的关键回调
    for name in ["__docSearch", "__deepLink", "__saved", "__webRecovered",
                 "__backupDone", "__backupFailed"]:
        check(name in java_injects, "原生契约注入 window." + name)

    # 原生最终契约：关键桥方法
    for name in ["shareText", "docSearch", "recoverySnapshot", "backupExport",
                 "backupImport", "notifyDone", "secureSet"]:
        check(name in bridge_impl, "原生契约桥方法: " + name)

    # 关键回调必须两侧都在（JS 定义 + Java 注入）
    for name in ["__deepLink", "__saved", "__webRecovered", "__backupDone",
                 "__backupFailed", "__docSearch"]:
        check(name in js_globals and name in java_injects,
              "两侧回调配对: " + name)

    # ---- 8) 版本一致性：多来源解析后交叉比较，不硬编码任何版本值 ----
    ver_js = first(r"\bVER\s*=\s*[\"']([^\"']+)[\"']", js)
    build_js = first(r"\bBUILD\s*=\s*[\"']([^\"']+)[\"']", js)
    ver_exports = re.findall(r"\bversion\s*:\s*[\"']([0-9][0-9.]*)[\"']", js)
    # 允许单一来源写法 version: VER（版本值只维护在 VER 一处）
    if not ver_exports:
        ident = re.findall(r"\bversion\s*:\s*([A-Za-z_$][\w$]*)", js)
        if ident and ident[0] == "VER" and ver_js:
            ver_exports = [ver_js]
    ver_boot = semver(elem_text(html, "bootVer"))
    ver_drawer = semver(elem_text(html, "drawerVer"))
    ver_about = semver(elem_text(html, "aboutVer"))
    vn_ps = first(r"\$versionName\s*=\s*[\"']([^\"']+)[\"']", build_script)
    vc_ps = first(r"\$versionCode\s*=\s*(\d+)", build_script)
    vn_gradle = first(r"\bversionName\s+[\"']([^\"']+)[\"']", gradle)
    vc_gradle = first(r"\bversionCode\s+(\d+)", gradle)
    m = re.search(r"^#\s+([^\n]*?DS\s+Mobile\s+Harness\s+v?(\d+(?:\.\d+)+)[^\n]*)", readme, re.M)
    ver_readme = m.group(2) if m else None
    title_line = m.group(1) if m else None
    m = re.search(r"构建\s*([A-Za-z0-9][A-Za-z0-9._-]*)", title_line) if title_line else None
    build_readme = m.group(1) if m else None

    name_sources = collections.OrderedDict([
        ("app.js VER", ver_js),
        ("app.js 导出 JSON version", ver_exports[0] if ver_exports else None),
        ("index.html bootVer", ver_boot),
        ("index.html drawerVer", ver_drawer),
        ("index.html aboutVer", ver_about),
        ("build_apk.ps1 versionName", vn_ps),
        ("app/build.gradle versionName", vn_gradle),
        ("README 标题", ver_readme),
    ])
    print("版本名解析: " + ", ".join("%s=%s" % (k, v) for k, v in name_sources.items()))
    print("版本码解析: build_apk.ps1=%s, app/build.gradle=%s" % (vc_ps, vc_gradle))
    print("构建标识解析: app.js BUILD=%s, README=%s" % (build_js, build_readme))

    for label, value in name_sources.items():
        check(bool(value), "版本名来源可解析: " + label, "value=%r" % value)

    # 基准取第一个可解析的版本名，其余来源逐一与之比较
    baseline = next((v for v in name_sources.values() if v), None)
    check(bool(baseline), "存在版本名基准值")
    for label, value in name_sources.items():
        check(bool(value) and value == baseline, "版本名一致: " + label,
              "期望=%s 实际=%s" % (baseline, value))
    # 导出对象里的每一个 version 字段都要与基准一致
    check(len(ver_exports) > 0, "app.js 导出 JSON 含 version 字段")
    for i, value in enumerate(ver_exports):
        check(value == baseline, "app.js 导出 version[%d] 一致" % i,
              "期望=%s 实际=%s" % (baseline, value))

    check(vc_ps is not None, "build_apk.ps1 versionCode 可解析")
    check(vc_gradle is not None, "app/build.gradle versionCode 可解析")
    check(vc_ps is not None and vc_gradle is not None and vc_ps == vc_gradle,
          "versionCode 一致", "ps1=%s gradle=%s" % (vc_ps, vc_gradle))

    check(bool(build_js), "app.js BUILD 可解析")
    check(bool(build_readme), "README 标题构建标识可解析")
    check(bool(build_js) and bool(build_readme) and build_js == build_readme,
          "构建标识一致: app.js BUILD == README",
          "app.js=%s README=%s" % (build_js, build_readme))
    check(bool(re.search(r"\bVER\b", js)) and bool(re.search(r"\bBUILD\b", js)),
          "app.js 同时引用 VER/BUILD 用于版本渲染")

    return finalize()


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass
    sys.exit(main())
