package com.ds.harness;

import java.io.File;
import java.util.Locale;

/** F-19：文档原件分享的文件名、MIME 与路径边界校验（纯 Java，便于桌面回归）。 */
final class DocShare {

    private DocShare() {}

    static String mimeFor(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".docx")) {
            return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        }
        if (n.endsWith(".xlsx")) {
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        }
        if (n.endsWith(".pptx")) {
            return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        }
        if (n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".csv")) return "text/plain";
        if (n.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    /**
     * 只允许 files/docs 根目录下的单个安全文件名，拒绝目录穿越与绝对路径。
     * 返回的文件仍需由调用方检查 isFile()；解析失败返回 null。
     */
    static File resolve(File docsDir, String name) {
        if (docsDir == null || name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) {
            return null;
        }
        try {
            File root = docsDir.getCanonicalFile();
            File file = new File(root, name).getCanonicalFile();
            if (!root.equals(file.getParentFile())) return null;
            return file;
        } catch (Throwable t) {
            return null;
        }
    }
}
