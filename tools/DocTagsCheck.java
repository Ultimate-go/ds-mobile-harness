package com.ds.harness;

/** D-01：标签规范化桌面回归。维护真实 pass/fail 计数，任一失败退出码 1。 */
public final class DocTagsCheck {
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

    public static void main(String[] args) {
        eq("工作,报告,研究,重要", DocTags.normalize(" 工作，报告、工作\n研究 ; 重要 "), "分隔符与去重");
        eq("", DocTags.normalize(" ， 、\n； "), "空标签清理");
        eq("Alpha,beta", DocTags.normalize("Alpha,alpha,beta,BETA"), "大小写去重");
        eq("一,二,三,四,五,六,七,八", DocTags.normalize("一,二,三,四,五,六,七,八,九,十"), "最多八个");
        StringBuilder longTag = new StringBuilder();
        for (int i = 0; i < 30; i++) longTag.append((char) ('甲' + i));
        String clipped = DocTags.normalize(longTag.toString());
        ok(clipped.codePointCount(0, clipped.length()) == DocTags.MAX_LENGTH,
                "标签长度限制为 " + DocTags.MAX_LENGTH + " 字符");
        String persisted = DocTags.normalize("合同,财务,2026");
        eq(persisted, DocTags.normalize(persisted), "持久化格式幂等");
        eq("合同,财务,2026", persisted, "重读后标签不变");

        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
