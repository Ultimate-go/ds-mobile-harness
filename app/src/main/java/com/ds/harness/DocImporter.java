package com.ds.harness;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 文档导入流水线：
 *   读取字节 → 指纹去重 → 存原件 → 按页提取文本 → 章节树 + 切块 → 封面缩略图 → 入库。
 *
 * PDF 走 Attachments.pdfPages（按 /Pages /Kids 顺序），Office / 纯文本走
 * Attachments.read 后按标题切开成“逻辑页”（Office 没有真实页码，界面上会标明）。
 */
final class DocImporter {

    // A8：官方 OCR 兜底需要 API 凭据，由前端下发
    static volatile String API_KEY = "";
    static volatile String API_BASE = "https://api.deepseek.com";

    static void setApi(String key, String base) {
        API_KEY = key == null ? "" : key.trim();
        if (base != null && base.trim().length() > 0) API_BASE = base.trim();
    }

    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final int IMPORT_CHARS = 400000;   // 单篇最多入库 40 万字

    interface Progress {
        void on(int pct, String msg);
    }

    private DocImporter() {}

    /**
     * 导入一个 Uri。成功返回已入库的 Imported（含 id / 页数 / 块数）。
     * 失败抛异常，由调用方回传给 JS。
     */
    static DocStore.Imported importUri(Context ctx, DocStore store, Uri uri,
                                       String displayName, Progress cb) throws Exception {
        if (cb != null) cb.on(4, "读取文件…");
        byte[] data = readAll(ctx, uri, MAX_BYTES);
        if (data == null || data.length == 0) throw new Exception("文件内容为空");

        String kind = detectKind(displayName, data);
        String id = sha256(data).substring(0, 16);
        String title = cleanTitle(displayName, kind);

        DocStore.Imported out = new DocStore.Imported();
        out.id = id;
        out.kind = kind;
        out.title = title;
        out.size = data.length;

        File dir = store.docsDir();
        File file = new File(dir, id + "." + kind);
        if (!file.exists()) {
            FileOutputStream fos = new FileOutputStream(file);
            fos.write(data);
            fos.close();
        }

        if (store.exists(id)) {
            store.touch(id);
            if (cb != null) cb.on(100, "已在文档库中");
            DocStore.Imported dup = new DocStore.Imported();
            dup.id = id;
            dup.title = title;
            dup.kind = kind;
            dup.dup = true;
            return dup;
        }

        List<DocEngine.Page> pages;
        if ("pdf".equals(kind)) {
            if (cb != null) cb.on(25, "解析 PDF 文本层…");
            List<String> raw = Attachments.pdfPages(data);
            int count = pdfPageCount(file);
            List<String> fixed = new ArrayList<String>();
            int total = Math.max(count, raw.size());
            for (int i = 0; i < total; i++) {
                String t = i < raw.size() && raw.get(i) != null ? raw.get(i) : "";
                fixed.add(DocEngine.normalize(t));
            }
            pages = new ArrayList<DocEngine.Page>();
            for (int i = 0; i < fixed.size(); i++) pages.add(new DocEngine.Page(i + 1, fixed.get(i)));
            if (pages.isEmpty()) pages.add(new DocEngine.Page(1, ""));
        } else {
            if (cb != null) cb.on(20, "解析文档结构…");
            Attachments.Result r = Attachments.read(ctx, uri, IMPORT_CHARS);
            if (!r.ok) throw new Exception(r.error == null ? "解析失败" : r.error);
            pages = DocEngine.splitLogicalPages(r.text, 3000);
            if (pages.isEmpty()) throw new Exception("文档里没有可用的文字");
        }

        // A8：扫描版 PDF 的文本层通常是空的，改用官方 OCR 逐页识别
        int textLen = 0;
        for (int i = 0; i < pages.size(); i++) {
            DocEngine.Page pg = pages.get(i);
            if (pg != null && pg.text != null) textLen += pg.text.replaceAll("\\s+", "").length();
        }
        if (textLen < 40 && API_KEY.length() > 10) {
            try {
                if (cb != null) cb.on(40, "OCR");
                java.util.LinkedHashMap<String, String> f = new java.util.LinkedHashMap<String, String>();
                f.put("purpose", "text_recognition");
                String body = ApiIo.multipart(API_BASE + "/v1/tools/ocr", API_KEY, f,
                        file.getAbsolutePath(), "file", "application/pdf");
                org.json.JSONObject j = new org.json.JSONObject(body);
                org.json.JSONArray arr = j.optJSONArray("pages");
                java.util.List<DocEngine.Page> op = new java.util.ArrayList<DocEngine.Page>();
                for (int i = 0; arr != null && i < arr.length(); i++) {
                    org.json.JSONObject pj = arr.optJSONObject(i);
                    String t = pj == null ? "" : pj.optString("text", "");
                    op.add(new DocEngine.Page(i + 1, DocEngine.normalize(t)));
                }
                if (!op.isEmpty()) pages = op;
            } catch (Throwable ignored) {}
        }
        if (cb != null) cb.on(55, "识别章节与表格…");
        DocEngine.Parsed parsed = DocEngine.parse(pages);

        out.pageList = pages;
        out.parsed = parsed;
        out.pages = pages.size();
        out.chars = parsed.chars;
        out.chunks = parsed.chunks.size();
        out.status = out.chars > 0 ? "ready" : "image";

        if (cb != null) cb.on(75, "生成封面…");
        if ("pdf".equals(kind)) {
            try { out.cover = renderPage(file, 0, 320, 62); } catch (Throwable ignored) {}
        }

        // 扫描版 PDF 允许无文字入库：阅读器直接渲染页面图（不做 OCR）
        if (out.chars <= 0 && !"pdf".equals(kind)) {
            throw new Exception("这篇文档没有可提取的文字");
        }

        if (cb != null) cb.on(90, "写入索引…");
        int n = store.insert(out);
        if (n < 0) throw new Exception("写入文档库失败");
        out.chunks = n;

        if (cb != null) cb.on(100, "完成：" + out.pages + " 页 / " + out.chunks + " 块");
        return out;
    }

    /* ================= 文件读取 ================= */

    private static byte[] readAll(Context ctx, Uri uri, long limit) throws Exception {
        InputStream is = null;
        try {
            is = ctx.getContentResolver().openInputStream(uri);
            if (is == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                int room = (int) Math.min(n, limit - total);
                if (room > 0) bos.write(buf, 0, room);
                total += n;
                if (total >= limit) break;
            }
            return bos.toByteArray();
        } finally {
            if (is != null) try { is.close(); } catch (Throwable ignored) {}
        }
    }

    private static String sha256(byte[] d) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] h = md.digest(d);
        StringBuilder sb = new StringBuilder(h.length * 2);
        for (byte b : h) {
            String s = Integer.toHexString(b & 0xFF);
            if (s.length() == 1) sb.append('0');
            sb.append(s);
        }
        return sb.toString();
    }

    private static String detectKind(String name, byte[] head) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".pdf")) return "pdf";
        if (n.endsWith(".docx")) return "docx";
        if (n.endsWith(".xlsx")) return "xlsx";
        if (n.endsWith(".pptx")) return "pptx";
        // 名字不可靠时按文件头判断
        if (head.length >= 4 && (head[0] & 0xFF) == 0x25 && (head[1] & 0xFF) == 0x50
                && (head[2] & 0xFF) == 0x44 && (head[3] & 0xFF) == 0x46) return "pdf";
        if (head.length >= 4 && (head[0] & 0xFF) == 0x50 && (head[1] & 0xFF) == 0x4B) {
            // zip 容器：进一步看条目名
            if (contains(head, "word/document.xml")) return "docx";
            if (contains(head, "xl/workbook.xml")) return "xlsx";
            if (contains(head, "ppt/presentation.xml")) return "pptx";
            return "docx";
        }
        return "txt";
    }

    private static boolean contains(byte[] data, String ascii) {
        byte[] pat = ascii.getBytes();
        outer:
        for (int i = 0; i + pat.length <= data.length; i++) {
            for (int k = 0; k < pat.length; k++) {
                if (data[i + k] != pat[k]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static String cleanTitle(String name, String kind) {
        String t = name == null ? "" : name.trim();
        int dot = t.lastIndexOf('.');
        if (dot > 0) t = t.substring(0, dot);
        if (t.length() == 0) t = "未命名文档";
        if (t.length() > 60) t = t.substring(0, 60);
        return t;
    }

    /* ================= PDF 页面图 ================= */

    static int pdfPageCount(File f) {
        ParcelFileDescriptor pfd = null;
        PdfRenderer r = null;
        try {
            pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            r = new PdfRenderer(pfd);
            return r.getPageCount();
        } catch (Throwable t) {
            return 0;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (pfd != null) try { pfd.close(); } catch (Throwable ignored) {}
        }
    }

    /** 渲染某页成 JPEG base64（data URL），用于扫描件阅读与封面 */
    static String renderPage(File f, int pageNo, int maxWidth, int quality) {
        ParcelFileDescriptor pfd = null;
        PdfRenderer r = null;
        PdfRenderer.Page page = null;
        try {
            pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            r = new PdfRenderer(pfd);
            int count = r.getPageCount();
            if (pageNo < 0 || pageNo >= count) return "";
            page = r.openPage(pageNo);
            int pw = Math.max(1, page.getWidth());
            int ph = Math.max(1, page.getHeight());
            int w = Math.max(80, Math.min(maxWidth <= 0 ? 900 : maxWidth, pw));
            int h = Math.max(1, Math.round(w * (float) ph / pw));
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, quality > 0 ? quality : 72, bos);
            bmp.recycle();
            return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        } finally {
            if (page != null) try { page.close(); } catch (Throwable ignored) {}
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
            if (pfd != null) try { pfd.close(); } catch (Throwable ignored) {}
        }
    }
}
