package com.ds.harness;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** D-12：跨文档证据轮询取样的桌面回归。按最终 DocEngine.balanceHits 契约保留。
 *  维护真实 pass/fail 计数，任一失败退出码 1。 */
public final class DocCompareCheck {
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

    private static void eq(Object expected, Object actual, String name) {
        if (expected.equals(actual)) {
            pass++;
        } else {
            fail++;
            System.out.println("  FAIL " + name + " | 期望=" + expected + " 实际=" + actual);
        }
    }

    private static DocEngine.Hit hit(String id, double score) {
        DocEngine.Hit h = new DocEngine.Hit();
        h.docId = id;
        h.docTitle = "文档" + id;
        h.score = score;
        h.pageStart = 1;
        h.pageEnd = 1;
        h.text = id + " 内容";
        return h;
    }

    private static int count(List<DocEngine.Hit> list, String id) {
        int n = 0;
        for (DocEngine.Hit h : list) if (id.equals(h.docId)) n++;
        return n;
    }

    public static void main(String[] args) {
        List<DocEngine.Hit> cand = new ArrayList<DocEngine.Hit>();
        cand.add(hit("a", 9));
        cand.add(hit("a", 8));
        cand.add(hit("a", 7));
        cand.add(hit("b", 6));
        List<DocEngine.Hit> out = DocEngine.balanceHits(cand, 4, 2);
        eq(4, out.size(), "取满预算");
        eq("a", out.get(0).docId, "保留最高分");
        eq("b", out.get(1).docId, "第二篇优先进入证据");
        ok(count(out, "b") >= 1, "证据不全来自单篇");
        eq(3, count(out, "a"), "剩余预算按分数补齐");

        out = DocEngine.balanceHits(cand, 3, 1);
        eq(3, out.size(), "单篇选择保留原 top-k");
        eq("a", out.get(2).docId, "单篇选择不轮询");

        List<DocEngine.Hit> three = new ArrayList<DocEngine.Hit>();
        three.add(hit("a", 9));
        three.add(hit("b", 8));
        three.add(hit("c", 7));
        out = DocEngine.balanceHits(three, 2, 3);
        eq(2, out.size(), "预算小于篇数时按上限返回");
        Set<String> ids = new HashSet<String>();
        for (DocEngine.Hit h : out) ids.add(h.docId);
        eq(2, ids.size(), "预算内尽量覆盖不同文档");

        List<DocEngine.Hit> oneDoc = new ArrayList<DocEngine.Hit>();
        oneDoc.add(hit("a", 9));
        oneDoc.add(hit("a", 8));
        out = DocEngine.balanceHits(oneDoc, 2, 3);
        eq(2, out.size(), "仅一篇命中时退化为原排序");
        ok(DocEngine.balanceHits(null, 3, 2).isEmpty(), "null 安全");
        ok(DocEngine.balanceHits(new ArrayList<DocEngine.Hit>(), 3, 2).isEmpty(), "空列表安全");
        ok(DocEngine.balanceHits(cand, 0, 2).isEmpty(), "零预算安全");

        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
