"""前端静态自检：重复 id、JS 引用缺失、图标缺失、版本号一致性。"""
import os
import re
import sys
import collections

BASE = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                    "app", "src", "main", "assets")


def main():
    html = open(os.path.join(BASE, "index.html"), encoding="utf-8").read()
    js = open(os.path.join(BASE, "app.js"), encoding="utf-8").read()

    ids = re.findall(r'\bid="([^"]+)"', html)
    dup = [k for k, v in collections.Counter(ids).items() if v > 1]

    used = set(re.findall(r"\$\('#([A-Za-z0-9_\-]+)'\)", js))
    missing = sorted(x for x in used if x not in ids)

    symbols = set(re.findall(r'<symbol id="(i-[^"]+)"', html))
    icon_refs = set(re.findall(r'#(i-[A-Za-z0-9_\-]+)', html)) | set(
        re.findall(r'#(i-[A-Za-z0-9_\-]+)', js))
    bad_icons = sorted(x for x in icon_refs if x not in symbols and x != "i-eye")

    problems = []
    if dup:
        problems.append("重复 id: " + ", ".join(dup))
    if missing:
        problems.append("JS 引用了不存在的 id: " + ", ".join(missing))
    if bad_icons:
        problems.append("引用了未定义的图标: " + ", ".join(bad_icons))
    if 'v2.2' not in html and '2.2' not in html:
        problems.append("界面未标注 2.2 版本")

    print("ids:", len(ids), "symbols:", len(symbols), "js selectors:", len(used))
    if problems:
        for p in problems:
            print("ERROR:", p)
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
