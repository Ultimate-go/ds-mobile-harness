#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成一个带日期样式的 xlsx 测试文件（F-18 / OfficeCheck 自检用）。

直接写 OOXML，不依赖 openpyxl。
默认输出到工作区内的 build_manual/test_dates.xlsx，并自动创建目录；
生成后对 zip 结构与日期样式做真实断言，输出 PASS=<x> FAIL=<y>，失败退出码 1。

用法：python tools/make_test_xlsx.py [输出路径]
"""
import os
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_OUT = os.path.join(ROOT, "build_manual", "test_dates.xlsx")

PASS = 0
FAIL = 0


def check(cond, name, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
    else:
        FAIL += 1
        print("FAIL: " + name + ((" | " + detail) if detail else ""))
    return bool(cond)


CT = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
<Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>
<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>"""

ROOT_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

WORKBOOK = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<sheets><sheet name="预算" sheetId="1" r:id="rId1"/></sheets>
</workbook>"""

WB_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>
<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

SHARED = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="3" uniqueCount="3">
<si><t>日期</t></si><si><t>金额</t></si><si><t>说明</t></si>
</sst>"""

STYLES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
<numFmts count="1"><numFmt numFmtId="164" formatCode="yyyy&quot;年&quot;m&quot;月&quot;d&quot;日&quot;"/></numFmts>
<cellXfs count="3"><xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="164"/></cellXfs>
</styleSheet>"""

# A2 用内置日期样式(14) → 2024-01-01；A3 用自定义格式(164) 带小数 → 2024-01-01 12:00
# B2 普通数字不应被转换
SHEET = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
<sheetData>
<row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="s"><v>2</v></c></row>
<row r="2"><c r="A2" s="1"><v>45292</v></c><c r="B2"><v>1234.5</v></c><c r="C2" t="inlineStr"><is><t>普通行</t></is></c></row>
<row r="3"><c r="A3" s="2"><v>45292.5</v></c><c r="B3"><f>SUM(B2:B2)</f><v>1234.5</v></c></row>
</sheetData>
</worksheet>"""

PARTS = {
    "[Content_Types].xml": CT,
    "_rels/.rels": ROOT_RELS,
    "xl/workbook.xml": WORKBOOK,
    "xl/_rels/workbook.xml.rels": WB_RELS,
    "xl/sharedStrings.xml": SHARED,
    "xl/styles.xml": STYLES,
    "xl/worksheets/sheet1.xml": SHEET,
}


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_OUT
    parent = os.path.dirname(os.path.abspath(out))
    os.makedirs(parent, exist_ok=True)

    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for name, text in PARTS.items():
            z.writestr(name, text)

    # ---- 真实断言：文件大小 / zip 结构 / 日期样式 ----
    check(os.path.isfile(out), "样本文件已生成", out)
    size = os.path.getsize(out) if os.path.isfile(out) else 0
    check(size > 0, "样本文件大小 > 0", "size=%d" % size)
    with zipfile.ZipFile(out) as z:
        names = z.namelist()
        check(z.testzip() is None, "zip 结构完整（无损坏条目）")
        for part in PARTS:
            check(part in names, "样本含 " + part)
        sheet = z.read("xl/worksheets/sheet1.xml").decode("utf-8")
        styles = z.read("xl/styles.xml").decode("utf-8")
        check('s="1"' in sheet and "45292" in sheet, "A2 使用内置日期样式与序列号")
        check('s="2"' in sheet and "45292.5" in sheet, "A3 使用自定义日期样式与序列号")
        check('numFmtId="164"' in styles and 'numFmtId="14"' in styles,
              "styles.xml 同时含内置(14)与自定义(164)日期格式")

    print("wrote " + out)
    print("PASS=%d FAIL=%d" % (PASS, FAIL))
    return 1 if FAIL else 0


if __name__ == "__main__":
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass
    sys.exit(main())
