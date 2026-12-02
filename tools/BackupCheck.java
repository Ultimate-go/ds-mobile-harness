package com.ds.harness;

import java.util.Arrays;

/** F-06 备份加密的桌面断言（不依赖 Android）。 */
public class BackupCheck {
    private static int pass = 0, fail = 0;

    private static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("  OK   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "  " + detail); }
    }

    public static void main(String[] args) throws Exception {
        String json = "{\"v\":1,\"sessions\":[{\"title\":\"测试对话\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}]}";
        byte[] enc = Backup.encrypt(json, "secret123");
        ok("头部 magic", new String(Arrays.copyOf(enc, 5), "US-ASCII").equals("DSHB1"), "");
        ok("密文里看不到明文", new String(enc, "ISO-8859-1").indexOf("测试对话") < 0, "");
        ok("往返一致", Backup.decryptToString(enc, "secret123").equals(json), "");
        ok("两次加密盐/IV 不同", !Arrays.equals(enc, Backup.encrypt(json, "secret123")), "");

        try {
            Backup.decryptToString(enc, "wrong-pass");
            ok("错误密码必须失败", false, "没有抛异常");
        } catch (Exception e) {
            ok("错误密码必须失败", e instanceof java.io.IOException, e.toString());
        }

        try {
            Backup.encrypt(json, "123");
            ok("短密码拒绝", false, "没有抛异常");
        } catch (Exception e) {
            ok("短密码拒绝", true, "");
        }

        byte[] bad = enc.clone();
        bad[bad.length - 1] ^= 0x01;
        try {
            Backup.decryptToString(bad, "secret123");
            ok("篡改检测", false, "没有抛异常");
        } catch (Exception e) {
            ok("篡改检测", true, "");
        }

        try {
            Backup.decryptToString("not-a-backup-file-at-all-just-some-text-here!!!!!".getBytes("UTF-8"), "secret123");
            ok("非备份文件拒绝", false, "没有抛异常");
        } catch (Exception e) {
            ok("非备份文件拒绝", e.getMessage() != null && e.getMessage().contains("备份"), e.toString());
        }

        // 大一点的内容（约 300KB）也能正常往返
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6000; i++) sb.append("第").append(i).append("段内容，用于验证大文本加密。\n");
        String big = sb.toString();
        long t0 = System.currentTimeMillis();
        byte[] bigEnc = Backup.encrypt(big, "中文密码123");
        long cost = System.currentTimeMillis() - t0;
        ok("大文本往返（" + big.length() + " 字，加密 " + cost + "ms）",
                Backup.decryptToString(bigEnc, "中文密码123").equals(big), "");

        System.out.println("PASS=" + pass + "  FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
