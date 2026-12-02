package com.ds.harness;

/** F-02：保存渲染进程崩溃前的轻量恢复快照；仅存活于 Activity，不复制会话或密钥。 */
final class WebRecoveryState {
    static final class Snapshot {
        final String sessionId;
        final String draft;
        Snapshot(String sessionId, String draft) {
            this.sessionId = sessionId;
            this.draft = draft;
        }
    }

    private String sessionId = "";
    private String draft = "";
    private boolean recovering;

    synchronized void save(String id, String text) {
        if (recovering) return;
        sessionId = id == null ? "" : id;
        draft = text == null ? "" : text;
    }

    synchronized void beginRecovery() { recovering = true; }

    /** 每个恢复页面只消费一次；返回 null 表示这次 onPageFinished 不是崩溃重建。 */
    synchronized Snapshot finishRecovery() {
        if (!recovering) return null;
        recovering = false;
        return new Snapshot(sessionId, draft);
    }
}
