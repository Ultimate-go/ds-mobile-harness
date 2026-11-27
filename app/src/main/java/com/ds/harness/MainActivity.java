package com.ds.harness;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * DS 聊天 v2 —— WebView 外壳
 *
 * 附件策略：
 *   · 用系统 ACTION_OPEN_DOCUMENT 选择文件（可访问相册、下载、微信/QQ 保存的目录）
 *   · 读取采用「流式 + 限流」：
 *       - 最多扫描 64MB（能接住 50MB 级大文件）
 *       - 内存中只保留前 4MB（避免 OOM）
 *       - 最终交给 AI 的正文截断到 4 万字符（约 3 万 token，留足上下文余量）
 *   · 支持：纯文本 / 代码 / .docx（流式解压提取）
 *   · 明确不支持：PDF（提示另存为 txt）
 */
public class MainActivity extends Activity {

    private static final int REQ_IMAGE = 1001;
    private static final int REQ_FILE  = 1002;
    private static final int REQ_DOC   = 1003;

    private static final long MAX_READ_BYTES = 64L * 1024 * 1024;  // 最多扫描 64 MB
    private static final int  MAX_KEEP_BYTES = 4 * 1024 * 1024;    // 内存保留上限 4 MB
    private static final int  MAX_SEND_CHARS = 40000;              // 最终发送字符上限
    private static final int  MAX_DOC_BYTES  = 10 * 1024 * 1024;   // 文档库单文件上限 10 MB

    private static final int  MAX_IMG_SIDE = 1400;
    private static final String BG = "#0F1115";

    private WebView web;
    private long lastBack = 0L;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        web = new WebView(this);
        web.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.setBackgroundColor(Color.parseColor(BG));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "AndroidNative");

        setContentView(web);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(Color.parseColor(BG));
            getWindow().setNavigationBarColor(Color.parseColor(BG));
        }

        web.loadUrl("file:///android_asset/index.html");
    }

    /* ================= JS 桥 ================= */
    public class Bridge {

        @JavascriptInterface
        public void pickImage() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!launch(REQ_IMAGE, "image/*", "选择图片")) toast("无法打开图片选择器");
                }
            });
        }

        @JavascriptInterface
        public void pickFile() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!launch(REQ_FILE, "*/*", "选择文件")) toast("无法打开文件选择器");
                }
            });
        }

        @JavascriptInterface
        public void pickDocument() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!launch(REQ_DOC, "*/*", "导入文档")) toast("无法打开文件选择器");
                }
            });
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) { toast("无法打开浏览器"); }
                }
            });
        }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("ds", text));
                        toast("已复制");
                    } catch (Exception e) { toast("复制失败"); }
                }
            });
        }

        @JavascriptInterface
        public void toastMsg(final String m) { toast(m); }
    }

    private boolean launch(int req, String type, String title) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(type);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, req);
            return true;
        } catch (Exception e1) {
            try {
                Intent i2 = new Intent(Intent.ACTION_GET_CONTENT);
                i2.addCategory(Intent.CATEGORY_OPENABLE);
                i2.setType(type);
                i2.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(Intent.createChooser(i2, title), req);
                return true;
            } catch (Exception e2) {
                return false;
            }
        }
    }

    private void toast(final String m) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                Toast.makeText(MainActivity.this, m, Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    protected void onActivityResult(int req, int res, final Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_IMAGE && req != REQ_FILE && req != REQ_DOC) return;

        if (res != RESULT_OK || data == null || data.getData() == null) {
            cbFail(null);   // 用户取消：静默
            return;
        }

        final Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {}

        final String name = queryName(uri);
        final int mode = req;

        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (mode == REQ_IMAGE) {
                        String durl = readImageAsJpeg(uri, MAX_IMG_SIDE);
                        if (durl == null) { cbFail("图片解码失败"); return; }
                        cbOk("img", name, durl, null);
                    } else if (mode == REQ_DOC) {
                        ReadResult rr = readDocument(uri, true);
                        if (!rr.ok) { cbFail(rr.error); return; }
                        try {
                            JSONObject o = new JSONObject();
                            o.put("ok", true);
                            o.put("type", "doclib");
                            o.put("name", name == null ? "" : name);
                            o.put("text", rr.text);
                            o.put("totalChars", rr.totalChars);
                            o.put("truncated", rr.truncated);
                            eval("window.__docResult && window.__docResult(" + o.toString() + ");");
                        } catch (Exception e) { cbFail(null); }
                    } else {
                        ReadResult rr = readDocument(uri, false);
                        if (!rr.ok) { cbFail(rr.error); return; }
                        cbOkDoc(name, rr);
                    }
                } catch (Throwable t) {
                    cbFail("读取异常：" + t.getClass().getSimpleName());
                }
            }
        });
    }

    /* ================= 文件名 ================= */
    private String queryName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{ OpenableColumns.DISPLAY_NAME }, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && n.trim().length() > 0) return n;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) { try { c.close(); } catch (Exception ignored) {} }
        }
        try {
            String p = uri.getPath();
            if (p != null) {
                int i = p.lastIndexOf('/');
                if (i >= 0 && i + 1 < p.length()) return p.substring(i + 1);
            }
            String last = uri.getLastPathSegment();
            if (last != null) return last;
        } catch (Exception ignored) {}
        return "file";
    }

    /* ================= 图片 ================= */
    private String readImageAsJpeg(Uri uri, int maxSide) throws Exception {
        BitmapFactory.Options o1 = new BitmapFactory.Options();
        o1.inJustDecodeBounds = true;
        InputStream is = getContentResolver().openInputStream(uri);
        if (is == null) return null;
        BitmapFactory.decodeStream(is, null, o1);
        try { is.close(); } catch (Exception ignored) {}

        int sample = 1;
        if (o1.outWidth > 0 && o1.outHeight > 0) {
            while (Math.max(o1.outWidth / sample, o1.outHeight / sample) > maxSide * 2) {
                sample *= 2;
            }
        }

        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        is = getContentResolver().openInputStream(uri);
        if (is == null) return null;
        Bitmap bmp = BitmapFactory.decodeStream(is, null, o2);
        try { is.close(); } catch (Exception ignored) {}
        if (bmp == null) return null;

        int w = bmp.getWidth(), h = bmp.getHeight();
        float sc = Math.min(1f, (float) maxSide / Math.max(w, h));
        if (sc < 1f) {
            Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                    Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
            if (scaled != bmp) bmp.recycle();
            bmp = scaled;
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos);
        bmp.recycle();

        String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        return "data:image/jpeg;base64," + b64;
    }

    /* ================= 文档 ================= */
    private static class ReadResult {
        boolean ok;
        String text;
        String error;
        int totalChars;     // 全文总字符数
        int sentChars;      // 实际发送字符数
        boolean truncated;  // 是否被截断
        long totalBytes;    // 文件字节数（读到的部分）
    }

    private ReadResult readDocument(Uri uri, boolean fullMode) {
        ReadResult r = new ReadResult();
        final int keepBytes = fullMode ? MAX_DOC_BYTES : MAX_KEEP_BYTES;

        // 1. 先读文件头 4 字节判断真实类型
        byte[] head = new byte[4];
        int headLen = 0;
        InputStream is = null;
        try {
            is = getContentResolver().openInputStream(uri);
            if (is == null) { r.error = "无法打开文件（权限或格式不支持）"; return r; }
            headLen = is.read(head, 0, 4);
        } catch (Throwable t) {
            r.error = "无法打开文件：" + t.getClass().getSimpleName();
            return r;
        } finally {
            if (is != null) { try { is.close(); } catch (Exception ignored) {} }
        }
        if (headLen <= 0) { r.error = "文件内容为空"; return r; }

        boolean isZip = headLen >= 4
                && (head[0] & 0xFF) == 0x50 && (head[1] & 0xFF) == 0x4B
                && (head[2] & 0xFF) == 0x03 && (head[3] & 0xFF) == 0x04;
        boolean isPdf = headLen >= 4
                && (head[0] & 0xFF) == 0x25 && (head[1] & 0xFF) == 0x50
                && (head[2] & 0xFF) == 0x44 && (head[3] & 0xFF) == 0x46;

        if (isPdf) {
            r.error = "暂不支持 PDF，请复制文字或另存为 .txt / .docx";
            return r;
        }

        String text;
        long bytes;
        if (isZip) {
            // .docx：流式解压 word/document.xml
            DocxOut d = extractDocxStream(uri, keepBytes);
            if (d == null || d.text == null) {
                r.error = "该 Office 文件不含可提取文本（目前仅支持 .docx）";
                return r;
            }
            text = d.text;
            bytes = d.bytes;
        } else {
            TextOut t = readTextStream(uri, keepBytes);
            if (t == null) { r.error = "读取失败"; return r; }
            if (t.binary) { r.error = "不是纯文本文件，请另存为 .txt 后再传"; return r; }
            text = t.text;
            bytes = t.bytes;
        }

        if (text == null || text.trim().length() == 0) {
            r.error = "文件内容为空";
            return r;
        }

        r.totalBytes = bytes;
        r.totalChars = text.length();
        int limit = fullMode ? Integer.MAX_VALUE : MAX_SEND_CHARS;
        if (text.length() > limit) {
            r.text = text.substring(0, limit);
            r.truncated = true;
        } else {
            r.text = text;
        }
        r.sentChars = r.text.length();
        r.ok = true;
        return r;
    }

    private static class TextOut {
        String text;
        boolean binary;
        long bytes;
    }

    /** 流式读取纯文本：最多扫描 64MB，内存只保留前 4MB */
    private TextOut readTextStream(Uri uri, int keepBytes) {
        TextOut o = new TextOut();
        InputStream is = null;
        try {
            is = new BufferedInputStream(getContentResolver().openInputStream(uri), 16384);
            if (is == null) return null;

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                int room = keepBytes - bos.size();
                if (room > 0) bos.write(buf, 0, Math.min(n, room));
                total += n;
                if (total >= MAX_READ_BYTES) break;
            }
            byte[] data = bos.toByteArray();
            if (data.length == 0) return null;

            // 二进制检测
            int sample = Math.min(data.length, 4096);
            int bad = 0;
            for (int i = 0; i < sample; i++) {
                int b = data[i] & 0xFF;
                if (b == 0 || b < 9 || (b > 13 && b < 32)) bad++;
            }
            if (bad > sample / 50) {
                o.binary = true;
                o.bytes = total;
                return o;
            }

            int off = 0;
            if (data.length >= 3 && (data[0] & 0xFF) == 0xEF
                    && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) off = 3;

            o.text = new String(data, off, data.length - off, "UTF-8");
            o.bytes = total;
            return o;
        } catch (Throwable t) {
            return null;
        } finally {
            if (is != null) { try { is.close(); } catch (Exception ignored) {} }
        }
    }

    private static class DocxOut {
        String text;
        long bytes;
    }

    /** 流式解压 .docx，只提取 word/document.xml 的前 4MB */
    private DocxOut extractDocxStream(Uri uri, int keepBytes) {
        InputStream is = null;
        ZipInputStream zis = null;
        try {
            is = new BufferedInputStream(getContentResolver().openInputStream(uri), 16384);
            if (is == null) return null;
            zis = new ZipInputStream(is);

            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (!"word/document.xml".equals(e.getName())) {
                    zis.closeEntry();
                    continue;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                int kept = 0;
                while ((n = zis.read(b)) != -1) {
                    int room = keepBytes - kept;
                    if (room <= 0) break;
                    int take = Math.min(n, room);
                    bos.write(b, 0, take);
                    kept += take;
                }
                zis.closeEntry();

                String s = new String(bos.toByteArray(), "UTF-8");
                s = s.replace("</w:p>", "\n");
                s = s.replaceAll("<[^>]+>", "");
                s = s.replace("&amp;", "&")
                     .replace("&lt;", "<")
                     .replace("&gt;", ">")
                     .replace("&quot;", "\"")
                     .replace("&apos;", "'");
                s = s.replaceAll("\n{3,}", "\n\n");

                DocxOut o = new DocxOut();
                o.text = s.trim();
                o.bytes = kept;
                return o;
            }
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (zis != null) { try { zis.close(); } catch (Exception ignored) {} }
            if (is != null) { try { is.close(); } catch (Exception ignored) {} }
        }
    }

    /* ================= 回调 ================= */
    private void cbOk(String type, String name, String dataUrl, String text) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("type", type);
            o.put("name", name == null ? "" : name);
            if (dataUrl != null) o.put("dataUrl", dataUrl);
            if (text != null) o.put("text", text);
            eval("window.__pickResult && window.__pickResult(" + o.toString() + ");");
        } catch (Exception e) {
            cbFail(null);
        }
    }

    private void cbOkDoc(String name, ReadResult r) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("type", "doc");
            o.put("name", name == null ? "" : name);
            o.put("text", r.text);
            o.put("totalChars", r.totalChars);
            o.put("sentChars", r.sentChars);
            o.put("truncated", r.truncated);
            o.put("totalBytes", r.totalBytes);
            eval("window.__pickResult && window.__pickResult(" + o.toString() + ");");
        } catch (Exception e) {
            cbFail(null);
        }
    }

    private void cbFail() { cbFail(null); }

    private void cbFail(String msg) {
        final String js;
        if (msg == null || msg.length() == 0) {
            js = "window.__pickResult && window.__pickResult({ok:false});";
        } else {
            js = "window.__pickResult && window.__pickResult({ok:false,msg:"
                    + JSONObject.quote(msg) + "});";
        }
        eval(js);
    }

    private void eval(final String js) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (web != null) web.evaluateJavascript(js, null);
            }
        });
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) {
            long now = System.currentTimeMillis();
            if (now - lastBack < 2000L) { finish(); return true; }
            lastBack = now;
            web.evaluateJavascript(
                "(function(){var t=document.getElementById('toast');" +
                "if(t){t.textContent='再按一次退出';t.className='on';" +
                "setTimeout(function(){t.className='';},1500);}})();", null);
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onDestroy() {
        try { pool.shutdownNow(); } catch (Exception ignored) {}
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
