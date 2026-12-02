package com.ds.harness;

/** F-02：恢复快照的线程状态回归，不依赖 Android 运行时。维护真实 pass/fail 计数，任一失败退出码 1。 */
public final class WebRecoveryStateCheck {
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

    public static void main(String[] args) {
        WebRecoveryState state = new WebRecoveryState();
        state.save("session-a", "尚未发送的草稿");
        state.beginRecovery();
        state.save("session-b", "重建页面初始化时不许覆盖旧快照");
        WebRecoveryState.Snapshot restored = state.finishRecovery();
        ok(restored != null, "崩溃后必须返回快照");
        ok(restored != null && "session-a".equals(restored.sessionId), "恢复原会话");
        ok(restored != null && "尚未发送的草稿".equals(restored.draft), "恢复崩溃前草稿");
        ok(state.finishRecovery() == null, "快照只消费一次");

        state.save("session-b", "");
        WebRecoveryState.Snapshot next;
        state.beginRecovery();
        next = state.finishRecovery();
        ok(next != null && "session-b".equals(next.sessionId), "消费后可保存新会话");
        ok(next != null && next.draft.length() == 0, "空草稿也是有效状态");
        state.save(null, null);
        state.beginRecovery();
        next = state.finishRecovery();
        ok(next != null && next.sessionId.length() == 0 && next.draft.length() == 0, "null 安全");

        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
