package com.ds.harness;

import java.io.File;

/** F-19：分享原件的 MIME 与路径边界桌面回归。维护真实 pass/fail 计数，任一失败退出码 1。 */
public final class DocShareCheck {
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

    private static void eq(String expected, String actual, String name) {
        if (expected.equals(actual)) {
            pass++;
        } else {
            fail++;
            System.out.println("  FAIL " + name + " | 期望=" + expected + " 实际=" + actual);
        }
    }

    public static void main(String[] args) throws Exception {
        eq("application/pdf", DocShare.mimeFor("ABC.PDF"), "PDF MIME");
        eq("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                DocShare.mimeFor("a.docx"), "DOCX MIME");
        eq("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                DocShare.mimeFor("a.xlsx"), "XLSX MIME");
        eq("application/vnd.openxmlformats-officedocument.presentationml.presentation",
                DocShare.mimeFor("a.pptx"), "PPTX MIME");
        eq("text/plain", DocShare.mimeFor("a.txt"), "文本 MIME");
        eq("application/octet-stream", DocShare.mimeFor("a.bin"), "未知类型降级");

        File root = new File("build_manual/share_check").getCanonicalFile();
        File valid = DocShare.resolve(root, "0123456789abcdef.pdf");
        ok(valid != null && root.equals(valid.getParentFile()), "合法原件限制在 docs 根目录");
        ok(DocShare.resolve(root, "../secret") == null, "拒绝上级目录穿越");
        ok(DocShare.resolve(root, "..\\secret") == null, "拒绝反斜杠穿越");
        ok(DocShare.resolve(root, "/absolute/path") == null, "拒绝绝对路径");
        ok(DocShare.resolve(root, ".hidden") == null, "拒绝隐藏文件");
        ok(DocShare.resolve(root, "") == null, "拒绝空文件名");
        ok(DocShare.resolve(root, null) == null, "拒绝 null 文件名");

        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
