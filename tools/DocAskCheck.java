package com.ds.harness;

import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 开发期自检：用 DocEngine 跑一遍「检索 → 重排 → 证据装配」，
 * 把结果写到 build_manual/evidence_*.txt，并对文件与 JSON 结构做真实断言。
 *
 *   java -cp <classes> com.ds.harness.DocAskCheck
 * 任一断言失败退出码 1。
 */
public class DocAskCheck {

    private static int pass = 0;
    private static int fail = 0;

    private static void ok(boolean value, String name) {
        if (value) {
            pass++;
        } else {
            fail++;
            System.out.println("  FAIL " + name);
        }
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(Paths.get("build_manual"));

        List<DocEngine.Page> pages = new ArrayList<DocEngine.Page>();
        pages.add(new DocEngine.Page(1,
                "第一章 总则\n"
                        + "本制度适用于公司全体员工的费用报销，所有票据须真实合法。\n\n"
                        + "第二章 差旅费\n"
                        + "2.1 报销标准\n"
                        + "| 城市级别 | 住宿标准 | 伙食补助 |\n"
                        + "| 一线城市 | 600 元/晚 | 100 元/天 |\n"
                        + "| 二线城市 | 450 元/晚 | 80 元/天 |\n"
                        + "出差期间的城市间交通费凭票报销，高铁默认二等座。\n\n"
                        + "2.2 报销流程\n"
                        + "出差结束后 15 个工作日内在系统提交报销单，并上传发票扫描件。\n"));
        pages.add(new DocEngine.Page(2,
                "第三章 附则\n"
                        + "本制度自 2026 年 1 月 1 日起施行，由财务部负责解释。\n"));

        DocEngine.Parsed p = DocEngine.parse(pages);
        ok(p != null, "parse 返回非 null");
        ok(p != null && p.sections.size() > 0, "解析出章节（实际 "
                + (p == null ? 0 : p.sections.size()) + "）");
        ok(p != null && p.chunks.size() > 0, "解析出切块（实际 "
                + (p == null ? 0 : p.chunks.size()) + "）");
        if (p != null) {
            System.out.println("sections=" + p.sections.size() + " chunks=" + p.chunks.size());
            for (DocEngine.Section s : p.sections) {
                System.out.println("  §" + s.path + " " + s.title + " p." + s.pageStart + "-" + s.pageEnd);
            }
        }

        String pos = "一线城市出差住宿报销标准是多少？";
        String neg = "火星殖民计划的预算是多少？";

        List<DocEngine.Hit> hits = rank(p, pos);
        System.out.println();
        System.out.println("Q: " + pos + "  hits=" + hits.size());
        String ev = DocEngine.evidence(hits, DocEngine.EVIDENCE_BUDGET);
        ok(ev != null && ev.length() > 0, "正向证据内容非空");
        System.out.println(ev);
        write("build_manual/evidence_pos.txt", ev == null ? "" : ev);

        List<DocEngine.Hit> none = rank(p, neg);
        System.out.println("Q: " + neg + "  hits=" + none.size());
        String negEv = DocEngine.evidence(none, DocEngine.EVIDENCE_BUDGET);
        write("build_manual/evidence_neg.txt", negEv == null ? "" : negEv);

        // ---- 真实断言：文件落盘 ----
        ok(Files.exists(Paths.get("build_manual/evidence_pos.txt")), "evidence_pos.txt 已生成");
        ok(Files.size(Paths.get("build_manual/evidence_pos.txt")) > 0, "evidence_pos.txt 非空");
        ok(Files.exists(Paths.get("build_manual/evidence_neg.txt")), "evidence_neg.txt 已生成");
        byte[] posBytes = Files.readAllBytes(Paths.get("build_manual/evidence_pos.txt"));
        ok(posBytes.length > 0, "evidence_pos.txt 字节数 > 0");

        // ---- 真实断言：检索结果 ----
        ok(!hits.isEmpty(), "表格数字问题有命中");
        boolean hasTableHit = false;
        for (DocEngine.Hit h : hits) {
            if (h.text != null && h.text.indexOf('|') >= 0) hasTableHit = true;
        }
        ok(hasTableHit, "命中表格块");

        // ---- 真实断言：证据清单 JSON 结构 ----
        String json = DocEngine.evidenceListJson(hits);
        System.out.println();
        System.out.println("json=" + json);
        ok(json != null && json.startsWith("[") && json.endsWith("]"), "证据清单 JSON 是数组");
        ok(json != null && json.contains("\"docId\""), "证据清单 JSON 含 docId 字段");
        ok(json != null && jsonBracketsBalanced(json), "证据清单 JSON 括号配对且字符串闭合");
        ok(json != null && json.length() > 2, "证据清单 JSON 内容非空");

        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 忽略字符串内部的括号，检查 JSON 的 {} / [] 是否配对且字符串闭合。 */
    private static boolean jsonBracketsBalanced(String s) {
        int curly = 0, square = 0;
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
                continue;
            }
            if (ch == '"') inStr = true;
            else if (ch == '{') curly++;
            else if (ch == '}') curly--;
            else if (ch == '[') square++;
            else if (ch == ']') square--;
            if (curly < 0 || square < 0) return false;
        }
        return !inStr && curly == 0 && square == 0;
    }

    private static List<DocEngine.Hit> rank(DocEngine.Parsed p, String q) {
        List<DocEngine.Hit> hits = new ArrayList<DocEngine.Hit>();
        if (p == null) return hits;
        for (DocEngine.Chunk c : p.chunks) {
            double s = DocEngine.score(q, c.sectionTitle, c.text, "差旅报销制度");
            if (s <= 0) continue;
            DocEngine.Hit h = new DocEngine.Hit();
            h.docId = "budget";
            h.docTitle = "差旅报销制度";
            h.sectionPath = c.sectionPath;
            h.sectionTitle = c.sectionTitle;
            h.pageStart = c.pageStart;
            h.pageEnd = c.pageEnd;
            h.text = c.text;
            h.score = s;
            hits.add(h);
        }
        hits.sort(new java.util.Comparator<DocEngine.Hit>() {
            @Override public int compare(DocEngine.Hit a, DocEngine.Hit b) {
                return b.score > a.score ? 1 : (b.score < a.score ? -1 : 0);
            }
        });
        List<DocEngine.Hit> top = new ArrayList<DocEngine.Hit>();
        for (int i = 0; i < hits.size() && i < 6; i++) top.add(hits.get(i));
        return top;
    }

    private static void write(String path, String text) throws Exception {
        FileOutputStream fos = new FileOutputStream(path);
        try {
            fos.write(text.getBytes(Charset.forName("UTF-8")));
        } finally {
            fos.close();
        }
    }
}
