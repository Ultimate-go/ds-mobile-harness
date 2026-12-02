package com.ds.harness;

import java.util.ArrayList;
import java.util.List;

/**
 * 开发期自检：DocEngine 的章节识别 / 切块 / 切词 / 打分 / 证据装配。
 * 纯桌面运行（不需要 Android 设备）：
 *   javac -encoding UTF-8 -cp tools_classes -d tools_classes DocEngine.java DocEngineCheck.java
 *   java  -cp tools_classes com.ds.harness.DocEngineCheck
 */
public class DocEngineCheck {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        normalizeCase();
        headingCase();
        parseCase();
        termCase();
        scoreCase();
        evidenceCase();
        splitPagesCase();
        bigDocCase();

        System.out.println();
        System.out.println("PASS=" + pass + "  FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }

    /* ---------------- cases ---------------- */

    private static void normalizeCase() {
        eq(DocEngine.normalize("ＡＢ１２　ｘ\r\n\r\n\r\n下一行"), "AB12 x\n\n下一行", "normalize 全角/空行");
        eq(DocEngine.normalize(null), "", "normalize null");
    }

    private static void headingCase() {
        DocEngine.Head h = DocEngine.heading("# 引言");
        ok(h != null && h.level == 1 && "引言".equals(h.title), "md 标题 # 引言");

        h = DocEngine.heading("### 3.2.1 细节");
        ok(h != null && h.level == 3 && h.title.contains("3.2.1"), "md 三级标题");

        h = DocEngine.heading("第三章 预算");
        ok(h != null && h.level == 1 && "3".equals(h.number), "中文章 第三章 → 3");

        h = DocEngine.heading("第十二节 结算");
        ok(h != null && h.level == 2 && "12".equals(h.number), "中文节 第十二节 → 12");

        h = DocEngine.heading("3.2 设备清单");
        ok(h != null && h.level == 2 && "3.2".equals(h.number), "数字编号标题");

        h = DocEngine.heading("一、总体要求");
        ok(h != null && h.level == 2, "中文序号 一、");

        h = DocEngine.heading("## 工作表：预算表");
        ok(h != null && h.title.startsWith("工作表："), "xlsx 工作表标题");

        h = DocEngine.heading("## 第 3 页：进度汇报");
        ok(h != null && "进度汇报".equals(h.title), "pptx 幻灯片标题");

        ok(DocEngine.heading("本项目预算总额为 12345 元。") == null, "正文不算标题");
        ok(DocEngine.heading("2024.10 会议纪要内容如下：我们讨论了很长的一段事情和细节安排") == null,
                "长句不算标题");
    }

    private static List<DocEngine.Page> samplePages() {
        List<DocEngine.Page> pages = new ArrayList<DocEngine.Page>();
        pages.add(new DocEngine.Page(1,
                "第三章 预算\n"
                        + "3.1 总览\n"
                        + "本项目预算总额为 12345 元。\n"
                        + "| 项目 | 金额 |\n"
                        + "| 差旅 | 3000 |\n"
                        + "| 设备 | 5000 |\n"
                        + "\n"
                        + "3.2 明细\n"
                        + "设备包括服务器与终端。\n"));
        pages.add(new DocEngine.Page(2,
                "第四章 结论\n"
                        + "建议一次采购，避免重复招标。\n"));
        return pages;
    }

    private static void parseCase() {
        DocEngine.Parsed p = DocEngine.parse(samplePages());
        ok(p.sections.size() == 4, "章节数 = 4，实际 " + p.sections.size());

        DocEngine.Section s3 = p.sections.get(0);
        eq("3", s3.path, "第三章 path");
        eq("第三章 预算", s3.title, "第三章 标题");
        eq("3.1", p.sections.get(1).path, "3.1 path");
        eq("3.2", p.sections.get(2).path, "3.2 path");
        eq("4", p.sections.get(3).path, "第四章 path");
        eq(2, p.sections.get(3).pageStart, "第四章起始页");

        ok(p.chunks.size() >= 3, "切块数 >= 3，实际 " + p.chunks.size());

        DocEngine.Chunk table = null, prose = null, detail = null, concl = null;
        for (DocEngine.Chunk c : p.chunks) {
            if (c.text.contains("差旅")) table = c;
            else if (c.text.contains("预算总额")) prose = c;
            else if (c.text.contains("服务器")) detail = c;
            else if (c.text.contains("重复招标")) concl = c;
        }
        ok(table != null && table.table, "表格块被识别为 table");
        ok(prose != null && !prose.text.contains("差旅"), "表格没有混进正文块");
        ok(table != null && !table.text.contains("预算总额"), "正文没有混进表格块");
        ok(prose != null && "3.1".equals(prose.sectionPath), "正文块归属 3.1");
        ok(detail != null && "3.2".equals(detail.sectionPath), "明细块归属 3.2");
        ok(concl != null && concl.pageStart == 2, "结论块在第 2 页");
        ok(prose != null && prose.text.contains("3.1 总览"), "块首行带章节标题");

        for (DocEngine.Chunk c : p.chunks) {
            ok(c.text.length() <= DocEngine.CHUNK_MAX + 60, "块长度受限：" + c.text.length());
            ok(!(c.text.contains("总览") && c.text.contains("重复招标")), "块不跨章节");
        }
    }

    private static void termCase() {
        List<String> ts = DocEngine.terms("第八条 预算金额是多少");
        ok(ts.contains("第八") && ts.contains("八条"), "中文二元组：" + ts);
        ok(ts.contains("预算") && ts.contains("金额"), "实体词保留：" + ts);
        ok(!ts.contains("多少") && !ts.contains("什么"), "停用词被过滤：" + ts);

        String q = DocEngine.ftsQuery("第八条 预算金额 12345");
        ok(q.contains(" OR ") && q.indexOf('"') < 0, "FTS 查询串：" + q);
        ok(DocEngine.ftsQuery("的了吗呢").length() == 0, "全停用词 → 空查询");

        String tok = DocEngine.ftsTokens("服务器 与 终端 are supported");
        ok(tok.contains("服务") && tok.contains("务器") && tok.contains("supported"), "索引 token：" + tok);
        ok(tok.indexOf('"') < 0, "token 不含引号");
    }

    private static void scoreCase() {
        String q = "预算总额";
        double good = DocEngine.score(q, "3.1 总览", "本项目预算总额为 12345 元。");
        double bad = DocEngine.score(q, "3.2 明细", "设备包括服务器与终端。");
        ok(good > bad && bad == 0, "相关块得分高于无关块：" + good + " / " + bad);

        double titleHit = DocEngine.score("差旅", "差旅报销标准", "无关文字若干，与主题没有关系的内容。");
        ok(titleHit > 0, "标题命中也有分：" + titleHit);

        double tableBoost = DocEngine.score("金额 3000", "3.1 总览", "| 项目 | 金额 |\n| 差旅 | 3000 |");
        ok(tableBoost > 0, "表格数字问题有分：" + tableBoost);
    }

    private static void evidenceCase() {
        List<DocEngine.Hit> hits = new ArrayList<DocEngine.Hit>();
        for (int i = 0; i < 3; i++) {
            DocEngine.Hit h = new DocEngine.Hit();
            h.docId = "d" + i;
            h.docTitle = "预算报告";
            h.sectionPath = "3." + (i + 1);
            h.sectionTitle = "第 " + (i + 1) + " 部分";
            h.pageStart = i + 1;
            h.pageEnd = i + 1;
            h.text = "这是第 " + (i + 1) + " 段的证据正文。";
            h.score = 10 - i;
            hits.add(h);
        }
        String ev = DocEngine.evidence(hits, 6000);
        ok(ev.indexOf("[1]") > 0 && ev.indexOf("[2]") > 0 && ev.indexOf("[3]") > 0, "证据编号 1..3");
        ok(ev.contains("§3.1") && ev.contains("第 1 页"), "证据头带章节与页码");
        ok(ev.length() < 1200, "证据总长受控：" + ev.length());

        String tight = DocEngine.evidence(hits, 20);
        ok(tight.indexOf("[2]") < 0, "预算紧张时只放第一条");

        String json = DocEngine.evidenceListJson(hits);
        ok(json.startsWith("[{") && json.endsWith("}]") && json.contains("\"docId\":\"d1\"")
                && json.contains("\"page\":2"), "证据清单 JSON：" + json);
        ok(json.indexOf('\\') < 0 || json.contains("\\\""), "JSON 转义正常");
    }

    private static void splitPagesCase() {
        String text = "# 一、概述\n" + repeat("概述内容", 40) + "\n# 二、方法\n" + repeat("方法内容", 40) + "\n";
        List<DocEngine.Page> pages = DocEngine.splitLogicalPages(text, 2000);
        ok(pages.size() >= 2, "逻辑分页：" + pages.size());
        ok(pages.get(0).text.contains("概述"), "第一段含概述");
        ok(pages.get(1).text.contains("方法"), "第二段含方法");

        List<DocEngine.Page> single = DocEngine.splitLogicalPages("没有标题的简短正文。", 2000);
        ok(single.size() == 1 && single.get(0).no == 1, "无标题 → 单页");
    }

    private static void bigDocCase() {
        List<DocEngine.Page> pages = new ArrayList<DocEngine.Page>();
        for (int page = 1; page <= 6; page++) {
            StringBuilder sb = new StringBuilder();
            sb.append("第").append(page).append("章 第").append(page).append("部分\n");
            for (int i = 0; i < 6; i++) {
                sb.append("这是第 ").append(page).append(" 页的第 ").append(i)
                  .append(" 段正文，用来验证切块不会超过上限，也不会跨章节。\n\n");
            }
            pages.add(new DocEngine.Page(page, sb.toString()));
        }
        DocEngine.Parsed p = DocEngine.parse(pages);
        ok(p.sections.size() == 6, "6 个章节，实际 " + p.sections.size());
        ok(p.chunks.size() >= 6, "至少每章一块：" + p.chunks.size());
        int max = 0;
        for (DocEngine.Chunk c : p.chunks) {
            max = Math.max(max, c.text.length());
            int head = c.text.indexOf('\n');
            String first = head > 0 ? c.text.substring(0, head) : "";
            ok(first.contains("第") && (first.contains("章") || first.contains("部分")),
                    "每块首行是所属章节：" + first);
        }
        ok(max <= DocEngine.CHUNK_MAX + 60, "最大块长 " + max);
    }

    /* ---------------- helpers ---------------- */

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    private static void ok(boolean cond, String label) {
        if (cond) { pass++; return; }
        fail++;
        System.out.println("FAIL: " + label);
    }

    private static void eq(Object a, Object b, String label) {
        ok(a == null ? b == null : a.equals(b), label + " → 期望 [" + b + "] 实际 [" + a + "]");
    }
}
