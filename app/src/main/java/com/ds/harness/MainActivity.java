package com.ds.harness;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * DS Harness —— WebView 外壳 + 原生能力桥。
 *
 * 当前（2.3）分工：
 *   · 对话 / 联网检索：全部在 JS 完成；检索通过 function calling 工具循环，
 *     原生只提供 httpStream（SSE）与 httpFetch（抓网页）
 *   · 文件：图片（多选/压缩）+ txt/md/csv/json/docx/xlsx/pptx/pdf
 *   · 朗读：系统 TTS
 *   · 导出：写入「下载/DSHarness」
 *   · 语音：接口仍在（startVoice 等），但 2.3 起前端已移除入口；
 *     仅作为备用保留，不要当成现有功能
 */
public class MainActivity extends Activity {

    private static final String TAG = "DSHarness";

    private static final int REQ_IMAGES = 1001;
    private static final int REQ_FILES  = 1002;
    private static final int REQ_VOICE_DIALOG = 1003;
    private static final int REQ_DOCS   = 1004;
    private static final int REQ_BACKUP = 1005;
    private static final int REQ_AUDIO_PERM = 2001;
    private static final int REQ_NOTIF_PERM = 2002;

    private static final String CHANNEL_DONE = "dsh_done";

    private static final int MAX_IMG_SIDE = 1280;
    private static final int IMG_QUALITY = 82;

    private WebView web;
    // pool：长连接 SSE / 文档 / 语音等常驻任务
    private final ExecutorService pool = Executors.newFixedThreadPool(5);
    // fetchPool：短请求（搜索引、抓网页）独立成池，否则 10 个引擎会被 SSE 占满线程而排队
    private final ExecutorService fetchPool = Executors.newFixedThreadPool(16);

    private SpeechRecognizer sr;
    private boolean voiceActive = false;
    private boolean startVoiceAfterPermission = false;
    private boolean voiceFinalSent = false;
    private boolean voiceCancelled = false;
    private boolean voiceDialogTried = false;

    private MediaPlayer mp;

    private TextToSpeech tts;
    private boolean ttsReady = false;

    private final Map<String, HttpURLConnection> streams = new ConcurrentHashMap<String, HttpURLConnection>();
    private final Set<String> cancelledStreams = new HashSet<String>();

    private long lastBack = 0L;

    private DocStore docStore;
    private SecurePrefs secure;
    private DiagLog diag;
    // F-14：冷启动时先缓存分享 URI，等 WebView 页面就绪后再回调 JS。
    private final List<Uri> pendingSharedDocs = new ArrayList<Uri>();
    private boolean webPageReady = false;
    private final WebRecoveryState webRecovery = new WebRecoveryState();

    // F-06 / F-40 / F-43
    private String pendingBackupPwd = null;
    private String pendingDeepLink = null;
    private boolean notifyAfterPerm = false;
    private String pendingNotifTitle = null;
    private String pendingNotifBody = null;

    private DocStore docs() {
        if (docStore == null) docStore = new DocStore(this);
        return docStore;
    }

    private SecurePrefs secure() {
        if (secure == null) secure = new SecurePrefs(this);
        return secure;
    }

    private DiagLog diag() {
        if (diag == null) diag = new DiagLog(this);
        return diag;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        createWebView();
        applyBars(false);
        try {
            // 只允许 debuggable 包开启 chrome://inspect，release 包保持关闭
            boolean debuggable = (getApplicationInfo().flags
                    & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            WebView.setWebContentsDebuggingEnabled(debuggable);
        } catch (Throwable ignored) {}
        initTts();
        loadApp(false);
        queueSharedIntent(getIntent());
        queueDeepLink(getIntent());
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void createWebView() {
        web = new WebView(this);
        web.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.setBackgroundColor(Color.WHITE);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);       // 读取 assets 必需
        s.setAllowContentAccess(true);    // 分享接收的 content://
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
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

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url == null) return false;
                if (url.startsWith("file://") || url.startsWith("about:")) return false;
                openExternal(url);
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && url.startsWith("file:///android_asset/")) {
                    webPageReady = true;
                    WebRecoveryState.Snapshot snapshot = webRecovery.finishRecovery();
                    if (snapshot != null) {
                        js("window.__webRecovered&&window.__webRecovered("
                                + JSONObject.quote(snapshot.sessionId) + ","
                                + JSONObject.quote(snapshot.draft) + ");");
                    }
                    drainSharedDocs();
                    drainDeepLink();
                }
            }

            @android.annotation.TargetApi(Build.VERSION_CODES.O)
            @Override
            public boolean onRenderProcessGone(WebView view,
                    android.webkit.RenderProcessGoneDetail detail) {
                diag().append("web", "renderer gone; rebuilding");
                recoverWebView(view);
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                Log.d(TAG, m.message() + " @" + m.lineNumber());
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "AndroidNative");

        setContentView(web);
    }

    private void loadApp(boolean recovery) {
        if (web == null) return;
        web.loadUrl("file:///android_asset/index.html" + (recovery ? "?noboot" : ""));
    }

    /** F-02：渲染进程已死时不能复用旧 WebView；原生 Activity 与本地数据仍在。 */
    private void recoverWebView(WebView crashed) {
        if (crashed != web) {
            try { crashed.destroy(); } catch (Throwable ignored) {}
            return;
        }
        webRecovery.beginRecovery();
        webPageReady = false;
        web = null;
        try {
            if (crashed.getParent() instanceof ViewGroup) {
                ((ViewGroup) crashed.getParent()).removeView(crashed);
            }
        } catch (Throwable ignored) {}
        try { crashed.stopLoading(); } catch (Throwable ignored) {}
        try { crashed.destroy(); } catch (Throwable ignored) {}
        cancelAllStreams();
        createWebView();
        loadApp(true);
    }

    /* ================= 主题 / 系统栏 ================= */

    private void applyBars(boolean dark) {
        try {
            Window w = getWindow();
            int bg = dark ? Color.parseColor("#191919") : Color.WHITE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                w.setStatusBarColor(bg);
                w.setNavigationBarColor(bg);
            }
            int flags = 0;
            if (!dark) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                w.getDecorView().setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {}
    }

    /* ================= JS 桥 ================= */

    public class Bridge {

        /* ---- 图片 / 文件 ---- */

        @JavascriptInterface
        public void pickImages() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!launch(REQ_IMAGES, "image/*", "选择图片", true)) toast("无法打开图片选择器");
                }
            });
        }

        @JavascriptInterface
        public void pickFiles() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!launch(REQ_FILES, "*/*", "选择文件", true)) toast("无法打开文件选择器");
                }
            });
        }

        /* ---- 本地文档库（PDF → 结构化知识库） ---- */

        @JavascriptInterface
        public void docPick() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!launch(REQ_DOCS, "*/*", "选择文档", true)) toast("无法打开文件选择器");
                }
            });
        }

        @JavascriptInterface
        public void docList() {
            pool.execute(new Runnable() {
                @Override public void run() {
                    js("window.__docList&&window.__docList(" + JSONObject.quote(docs().listJson()) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docGet(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    js("window.__docGet&&window.__docGet(" + JSONObject.quote(docs().getJson(id)) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docCover(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    String cover = docs().cover(id);
                    js("window.__docCover&&window.__docCover(" + JSONObject.quote(id) + ","
                            + JSONObject.quote(cover == null ? "" : cover) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docPage(final String id, final int no) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    String text = docs().pageText(id, no);
                    js("window.__docPage&&window.__docPage(" + JSONObject.quote(id) + "," + no + ","
                            + JSONObject.quote(text == null ? "" : text) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docChunks(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    js("window.__docChunks&&window.__docChunks(" + JSONObject.quote(id) + ","
                            + JSONObject.quote(docs().chunksJson(id)) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docSummarySave(final String id, final String text) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().saveSummary(id, text);
                    js("window.__docSummarySaved&&window.__docSummarySaved("
                            + JSONObject.quote(id) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docImage(final String id, final int no, final int width) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    String url = "";
                    try {
                        String kind = docs().kindOf(id);
                        java.io.File f = new java.io.File(docs().filePath(id, kind));
                        // 只有 PDF 能按页渲染位图；其他类型不再误拼 id.pdf
                        if (f.exists() && "pdf".equals(kind)) {
                            url = DocImporter.renderPage(f, no - 1, width, 74);
                        }
                    } catch (Throwable ignored) {}
                    js("window.__docImage&&window.__docImage(" + JSONObject.quote(id) + "," + no + ","
                            + JSONObject.quote(url) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docSearch(final String q, final String idsJson, final int limit) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    js("window.__docSearch&&window.__docSearch(" + JSONObject.quote(q) + ","
                            + JSONObject.quote(docs().searchJson(q, idsJson, limit)) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docDelete(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    boolean ok = docs().delete(id);
                    if (ok) {
                        js("window.__docsChanged&&window.__docsChanged();");
                    } else {
                        js("window.__docDeleteFailed&&window.__docDeleteFailed('删除失败：数据库未提交，原件已保留');");
                    }
                }
            });
        }

        @JavascriptInterface
        public void docRename(final String id, final String title) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().rename(id, title == null ? "" : title.trim());
                    js("window.__docsChanged&&window.__docsChanged();");
                }
            });
        }

        @JavascriptInterface
        public void docSetTags(final String id, final String tags) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().setTags(id, tags);
                    js("window.__docsChanged&&window.__docsChanged();");
                }
            });
        }

        @JavascriptInterface
        public void docNote(final String id, final int page, final String quote, final String note) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().addNote(id, page, quote, note, "note");
                    js("window.__docNotes&&window.__docNotes(" + JSONObject.quote(docs().notesJson(id)) + ");");
                    toast("已保存批注");
                }
            });
        }

        @JavascriptInterface
        public void docHighlight(final String id, final int page, final String quote) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().addNote(id, page, quote, "", "hl");
                    js("window.__docNotes&&window.__docNotes(" + JSONObject.quote(docs().notesJson(id)) + ");");
                    toast("已标记摘录");
                }
            });
        }

        @JavascriptInterface
        public void docNotes(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    js("window.__docNotes&&window.__docNotes(" + JSONObject.quote(docs().notesJson(id)) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docNoteDelete(final long noteId, final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().deleteNote(noteId);
                    js("window.__docNotes&&window.__docNotes(" + JSONObject.quote(docs().notesJson(id)) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docExport(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    String md = docs().markdown(id);
                    if (md.length() == 0) { toast("导出失败：没有内容"); return; }
                    String name = "ds-doc-" + id + ".md";
                    String path = writeDownload(name, md);
                    if (path == null) { toast("导出失败"); return; }
                    js("window.__saved&&window.__saved({ok:true,path:" + JSONObject.quote(path) + "});");
                    toast("已导出到 " + path);
                }
            });
        }

        @JavascriptInterface
        public void docExportDocx(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        String json = docs().getJson(id);
                        JSONObject o = new JSONObject(json == null || json.length() == 0 ? "{}" : json);
                        JSONObject doc = o.optJSONObject("doc");
                        if (doc == null) { toast("导出失败：文档不存在"); return; }
                        String title = doc.optString("title", "文档");
                        byte[] bytes = DocExport.build(title, docs().exportBlocks(id));
                        if (bytes == null || bytes.length == 0) { toast("导出失败：没有内容"); return; }
                        String name = safeName(title) + ".docx";
                        String path = writeDownloadBytes(name, bytes,
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "ds-doc.docx");
                        if (path == null) { toast("导出失败"); return; }
                        js("window.__saved&&window.__saved({ok:true,path:" + JSONObject.quote(path) + "});");
                        toast("已导出到 " + path);
                    } catch (Throwable t) {
                        toast("导出失败：" + t.getClass().getSimpleName());
                    }
                }
            });
        }

        @JavascriptInterface
        public void docShare(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        JSONObject root = new JSONObject(docs().getJson(id));
                        JSONObject doc = root.optJSONObject("doc");
                        if (doc == null) { toast("分享失败：文档不存在"); return; }
                        String kind = doc.optString("kind", "");
                        final String title = doc.optString("title", "文档");
                        final java.io.File file = DocShare.resolve(docs().docsDir(), id + "." + kind);
                        if (file == null || !file.isFile()) { toast("分享失败：原件不存在"); return; }
                        final Uri uri = new Uri.Builder()
                                .scheme("content")
                                .authority(getPackageName() + ".share")
                                .appendPath("doc")
                                .appendPath(file.getName())
                                .build();
                        final String mime = DocShare.mimeFor(file.getName());
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                try {
                                    Intent send = new Intent(Intent.ACTION_SEND);
                                    send.setType(mime);
                                    send.putExtra(Intent.EXTRA_STREAM, uri);
                                    send.putExtra(Intent.EXTRA_SUBJECT, title);
                                    send.setClipData(ClipData.newRawUri("DS Harness document", uri));
                                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                    Intent chooser = Intent.createChooser(send, "分享 " + title);
                                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                    startActivity(chooser);
                                    diag().append("share", "open " + file.getName() + " bytes=" + file.length());
                                } catch (Throwable t) {
                                    toast("无法打开系统分享面板");
                                }
                            }
                        });
                    } catch (Throwable t) {
                        toast("分享失败：" + t.getClass().getSimpleName());
                    }
                }
            });
        }

        @JavascriptInterface
        public void shareText(final String title, final String text) {
            final String body = text == null ? "" : text;
            if (body.length() == 0) { toast("分享失败：没有内容"); return; }
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    String subject = title == null || title.length() == 0 ? "DS Harness" : title;
                    // F-19：正文先落成 files/share/share-<ts>.txt，再经只读 content://tmp/ 分享，
                    // 避免接收端截断超长 EXTRA_TEXT；写盘或分享失败时退回纯文本方式。
                    try {
                        java.io.File dir = new java.io.File(getFilesDir(), "share");
                        if (!dir.exists()) dir.mkdirs();
                        String fileName = "share-" + System.currentTimeMillis() + ".txt";
                        java.io.File tmp = new java.io.File(dir, fileName);
                        java.io.OutputStream fo = new java.io.FileOutputStream(tmp);
                        try { fo.write(body.getBytes("UTF-8")); } finally { fo.close(); }
                        Uri uri = new Uri.Builder().scheme("content")
                                .authority(getPackageName() + ".share")
                                .appendPath("tmp").appendPath(fileName).build();
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("text/plain");
                        send.putExtra(Intent.EXTRA_SUBJECT, subject);
                        send.putExtra(Intent.EXTRA_STREAM, uri);
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(send, "分享 " + subject));
                        diag().append("share", "text chars=" + body.length() + " file=" + fileName);
                    } catch (Throwable t) {
                        try {
                            String clip = body.length() > 200000 ? body.substring(0, 200000) : body;
                            Intent send = new Intent(Intent.ACTION_SEND);
                            send.setType("text/plain");
                            send.putExtra(Intent.EXTRA_SUBJECT, subject);
                            send.putExtra(Intent.EXTRA_TEXT, clip);
                            startActivity(Intent.createChooser(send, "分享 " + subject));
                            diag().append("share", "text fallback chars=" + body.length());
                        } catch (Throwable t2) {
                            toast("无法打开系统分享面板");
                        }
                    }
                }
            });
        }

        /* ---- F-06：加密备份 / 恢复（不包含 Key，文件里看不到明文） ---- */

        @JavascriptInterface
        public void backupExport(final String json, final String pwd) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        byte[] plain = (json == null ? "{}" : json).getBytes("UTF-8");
                        byte[] enc = Backup.encrypt(plain, pwd, Backup.hasSha256());
                        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                                .format(new java.util.Date());
                        String path = writeDownloadBytes("dsh-backup-" + stamp + ".dshbak", enc,
                                "application/octet-stream", "dsh-backup.dshbak");
                        if (path == null) {
                            js("window.__backupFailed&&window.__backupFailed('写入下载目录失败');");
                            return;
                        }
                        diag().append("backup", "export bytes=" + enc.length + " path=" + path);
                        js("window.__backupDone&&window.__backupDone(" + JSONObject.quote(path) + ");");
                    } catch (Throwable t) {
                        String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                        js("window.__backupFailed&&window.__backupFailed(" + JSONObject.quote(m) + ");");
                    }
                }
            });
        }

        @JavascriptInterface
        public void backupImport(final String pwd) {
            pendingBackupPwd = pwd == null ? "" : pwd;
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/octet-stream"});
                startActivityForResult(Intent.createChooser(i, "选择 .dshbak 备份文件"), REQ_BACKUP);
            } catch (Throwable t) {
                pendingBackupPwd = null;
                js("window.__backupFailed&&window.__backupFailed('无法打开文件选择器');");
            }
        }

        /* ---- F-40：生成完成通知（仅页面在后台时由 JS 调用） ---- */

        @JavascriptInterface
        public void notifyDone(final String title, final String body) {
            // 来自 WebView 的 JavaBridge 线程：权限请求与通知都必须回主线程
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                            if (nm != null) {
                                NotificationChannel ch = new NotificationChannel(CHANNEL_DONE, "生成完成",
                                        NotificationManager.IMPORTANCE_DEFAULT);
                                ch.setDescription("回答生成完成时提醒");
                                nm.createNotificationChannel(ch);
                            }
                        }
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                                "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                            pendingNotifTitle = title;
                            pendingNotifBody = body;
                            notifyAfterPerm = true;
                            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF_PERM);
                            return;
                        }
                        postDone(title, body);
                    } catch (Throwable t) {
                        diag().append("notify", "failed " + t.getClass().getSimpleName());
                    }
                }
            });
        }

        @JavascriptInterface
        public void docStats() {
            pool.execute(new Runnable() {
                @Override public void run() {
                    js("window.__docStats&&window.__docStats(" + JSONObject.quote(docs().statsJson()) + ");");
                }
            });
        }

        @JavascriptInterface
        public void docClear() {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().clearAll();
                    js("window.__docsChanged&&window.__docsChanged();");
                    toast("文档库已清空");
                }
            });
        }

        @JavascriptInterface
        public void docQa(final String id, final String q, final String a, final String cites) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    docs().saveQa(id, q, a, cites);
                }
            });
        }

        /* ---- 语音（2.3 起前端无入口，仅保留接口备用） ---- */

        @JavascriptInterface
        public void startVoice() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!hasAudioPermission()) {
                        startVoiceAfterPermission = true;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO_PERM);
                        return;
                    }
                    startVoiceInternal();
                }
            });
        }

        @JavascriptInterface
        public void stopVoice() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (sr != null && voiceActive) {
                        try { sr.stopListening(); } catch (Throwable ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public void cancelVoice() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    stopVoiceHard();
                }
            });
        }

        /* ---- 朗读 ---- */

        @JavascriptInterface
        public void speak(final String text) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    doSpeak(text);
                }
            });
        }

        @JavascriptInterface
        public void stopSpeak() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (tts != null) {
                        try { tts.stop(); } catch (Throwable ignored) {}
                    }
                    ttsEvent("stop");
                }
            });
        }

        /** F-23：逐句朗读（JS 驱动队列，完成时回调 __ttsSentenceDone(id)）。 */
        @JavascriptInterface
        public void speakSentence(final String text, final float rate, final String id) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (tts == null || !ttsReady) { ttsEvent("error"); return; }
                    final String sid = id == null ? "0" : id;
                    String t = text == null ? "" : text.trim();
                    try { tts.stop(); } catch (Throwable ignored) {}
                    if (t.length() == 0) {
                        js("window.__ttsSentenceDone&&window.__ttsSentenceDone("
                                + JSONObject.quote(sid) + ");");
                        return;
                    }
                    float r = rate <= 0f ? 1.0f : Math.max(0.5f, Math.min(2.0f, rate));
                    try { tts.setSpeechRate(r); } catch (Throwable ignored) {}
                    tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "s:" + sid);
                    ttsEvent("playing");
                }
            });
        }

        /* ---- 通用 ---- */

        @JavascriptInterface
        public void openUrl(final String url) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    openExternal(url);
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
                        cm.setPrimaryClip(ClipData.newPlainText("ds", text));
                        toast("已复制");
                    } catch (Throwable t) {
                        toast("复制失败");
                    }
                }
            });
        }

        @JavascriptInterface
        public void saveText(final String name, final String text) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    String path = writeDownload(name, text);
                    if (path != null) {
                        js("window.__saved&&window.__saved({ok:true,path:" + JSONObject.quote(path) + "});");
                        toast("已保存到 " + path);
                    } else {
                        js("window.__saved&&window.__saved({ok:false});");
                        toast("保存失败");
                    }
                }
            });
        }

        @JavascriptInterface
        public void httpFetch(final String id, final String url, final String optsJson) {
            fetchPool.execute(new Runnable() {
                @Override public void run() {
                    JSONObject opts = null;
                    try { opts = new JSONObject(optsJson == null ? "{}" : optsJson); }
                    catch (Throwable ignored) {}
                    Http.Res r = Http.request(url, opts);
                    JSONObject o = new JSONObject();
                    try {
                        o.put("ok", r.ok);
                        o.put("status", r.status);
                        o.put("url", r.url == null ? "" : r.url);
                        o.put("body", r.body == null ? "" : r.body);
                        o.put("ctype", r.ctype == null ? "" : r.ctype);
                        if (r.error != null) o.put("error", r.error);
                    } catch (Throwable ignored) {}
                    js("window.__http&&window.__http(" + JSONObject.quote(id) + "," + o.toString() + ");");
                }
            });
        }

        /* ---- A9 官方 TTS：合成后本地播放 ---- */
        /** A7：上传原件到官方 Files API，返回 file_id */
        @JavascriptInterface
        public void fileUpload(final String id, final String path, final String purpose,
                               final String key, final String base) {
            fetchPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        java.util.LinkedHashMap<String, String> f = new java.util.LinkedHashMap<String, String>();
                        f.put("purpose", purpose == null || purpose.length() == 0 ? "text_recognition" : purpose);
                        String body = ApiIo.multipart(base + "/files", key, f, path, "file", "application/octet-stream");
                        org.json.JSONObject j = new org.json.JSONObject(body);
                        js("window.__fileUp&&window.__fileUp({id:" + org.json.JSONObject.quote(id) +
                                ",ok:true,fileId:" + org.json.JSONObject.quote(j.optString("id", "")) + "})");
                    } catch (Throwable e) {
                        js("window.__fileUp&&window.__fileUp({id:" + org.json.JSONObject.quote(id) +
                                ",ok:false,msg:" + org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "})");
                    }
                }
            });
        }

        /** 前端把 API Key/Base 下发一份给文档导入用（OCR 兜底） */
        @JavascriptInterface
        public void setApiCtx(final String key, final String base) {
            DocImporter.setApi(key, base);
        }
        @JavascriptInterface
        public void ttsSay(final String id, final String text, final String key, final String base) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        org.json.JSONObject b = new org.json.JSONObject();
                        b.put("text", text == null ? "" : text);
                        b.put("voice_id", "stella");
                        b.put("format", "wav");
                        File out = new File(getCacheDir(), "tts-" + System.currentTimeMillis() + ".wav");
                        ApiIo.downloadToFile(base + "/v1/tools/tts", b.toString(), key, out);
                        playWav(out);
                        js("window.__tts2&&window.__tts2({state:'done'})");
                    } catch (Throwable e) {
                        js("window.__tts2&&window.__tts2({state:'error',msg:" +
                                org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "})");
                    }
                }
            });
        }

        @JavascriptInterface
        public void ttsStopNow() {
            try { if (mp != null) { mp.stop(); mp.release(); mp = null; } } catch (Throwable ignored) {}
            js("window.__tts2&&window.__tts2({state:'stop'})");
        }

        /* ---- A10 官方 ASR：录音 → 上传 → 回文本 ---- */
        @JavascriptInterface
        public void asrStart(final String key, final String base) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 90);
                    }
                });
                js("window.__asr&&window.__asr({state:'need_perm'})");
                return;
            }
            pool.execute(new Runnable() {
                @Override public void run() {
                    File out = new File(getCacheDir(), "asr-" + System.currentTimeMillis() + ".wav");
                    boolean ok = ApiIo.recordWav(out, 120000);
                    if (!ok) {
                        js("window.__asr&&window.__asr({state:'error',msg:'录音失败或太短'})");
                        return;
                    }
                    try {
                        String body = ApiIo.multipart(base + "/v1/tools/asr", key, null,
                                out.getAbsolutePath(), "file", "audio/wav");
                        String txt = "";
                        try {
                            org.json.JSONObject j = new org.json.JSONObject(body);
                            txt = j.optString("text", "");
                        } catch (Throwable ignored) {}
                        js("window.__asr&&window.__asr({state:'done',text:" +
                                org.json.JSONObject.quote(txt) + "})");
                    } catch (Throwable e) {
                        js("window.__asr&&window.__asr({state:'error',msg:" +
                                org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "})");
                    } finally {
                        try { out.delete(); } catch (Throwable ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public void asrStop() {
            ApiIo.stopRecording();
        }

        private void playWav(File f) {
            try {
                if (mp != null) { try { mp.release(); } catch (Throwable ignored) {} }
                mp = new MediaPlayer();
                mp.setDataSource(f.getAbsolutePath());
                mp.prepare();
                mp.start();
                mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    @Override public void onCompletion(MediaPlayer m) {
                        js("window.__tts2&&window.__tts2({state:'done'})");
                    }
                });
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public void setTheme(final String mode) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    applyBars("dark".equals(mode));
                }
            });
        }

        /* ---- 密钥加密存储（F-01） ---- */

        @JavascriptInterface
        public void secureSet(final String name, final String value) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    secure().put(name, value);
                    diag().append("secure", "set " + name + " len=" + (value == null ? 0 : value.length()));
                }
            });
        }

        @JavascriptInterface
        public void secureGet(final String name) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    String v = secure().get(name);
                    js("window.__secure&&window.__secure(" + JSONObject.quote(name) + ","
                            + JSONObject.quote(v == null ? "" : v) + ");");
                }
            });
        }

        @JavascriptInterface
        public void secureClear() {
            pool.execute(new Runnable() {
                @Override public void run() {
                    secure().clear();
                    diag().append("secure", "cleared");
                }
            });
        }

        /* ---- 诊断日志（F-05） ---- */

        @JavascriptInterface
        public void logLine(final String tag, final String msg) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    diag().append(tag, msg);
                }
            });
        }

        @JavascriptInterface
        public void logDump(final int max) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    js("window.__log&&window.__log(" + JSONObject.quote(diag().dump(max)) + ");");
                }
            });
        }

        @JavascriptInterface
        public void logClear() {
            pool.execute(new Runnable() {
                @Override public void run() {
                    diag().clear();
                    js("window.__log&&window.__log('');");
                }
            });
        }

        @JavascriptInterface
        public void logExport() {
            pool.execute(new Runnable() {
                @Override public void run() {
                    String text = diag().dump(0);
                    String name = "dsh-log-" + System.currentTimeMillis() / 1000 + ".txt";
                    String path = writeDownload(name, text);
                    if (path != null) toast("已导出 " + path);
                    else toast("导出失败");
                }
            });
        }

        /* ---- SSE 流式对话（避开 file:// 的跨域限制） ---- */

        @JavascriptInterface
        public void httpStream(final String id, final String url,
                               final String headersJson, final String body) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    HttpURLConnection c = null;
                    try {
                        c = (HttpURLConnection) new URL(url).openConnection();
                        c.setRequestMethod("POST");
                        c.setConnectTimeout(20000);
                        c.setReadTimeout(120000);
                        c.setDoOutput(true);
                        c.setRequestProperty("User-Agent", Http.UA);
                        c.setRequestProperty("Accept", "text/event-stream");
                        c.setRequestProperty("Accept-Encoding", "identity");
                        c.setRequestProperty("Cache-Control", "no-cache");
                        try {
                            JSONObject hs = new JSONObject(headersJson == null ? "{}" : headersJson);
                            java.util.Iterator<String> it = hs.keys();
                            while (it.hasNext()) {
                                String k = it.next();
                                c.setRequestProperty(k, hs.optString(k, ""));
                            }
                        } catch (Throwable ignored) {}

                        byte[] bytes = (body == null ? "" : body).getBytes("UTF-8");
                        c.setFixedLengthStreamingMode(bytes.length);
                        OutputStream os = c.getOutputStream();
                        os.write(bytes);
                        os.flush();
                        os.close();

                        int code = c.getResponseCode();
                        if (code < 200 || code >= 300) {
                            String err = readSmall(code >= 400 ? c.getErrorStream() : c.getInputStream(), 4000);
                            diag().append("http", "stream HTTP " + code + " " + err);
                            if (!isCancelled(id)) {
                                js("window.__streamError&&window.__streamError(" + JSONObject.quote(id)
                                        + "," + code + "," + JSONObject.quote(err) + ");");
                            }
                            return;
                        }

                        streams.put(id, c);
                        InputStream is = c.getInputStream();
                        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                        StringBuilder batch = new StringBuilder();
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (isCancelled(id)) break;
                            batch.append(line).append('\n');
                            if (batch.length() >= 800) {
                                js("window.__streamChunk&&window.__streamChunk(" + JSONObject.quote(id)
                                        + "," + JSONObject.quote(batch.toString()) + ");");
                                batch.setLength(0);
                            }
                        }
                        if (batch.length() > 0 && !isCancelled(id)) {
                            js("window.__streamChunk&&window.__streamChunk(" + JSONObject.quote(id)
                                    + "," + JSONObject.quote(batch.toString()) + ");");
                        }
                        if (!isCancelled(id)) {
                            js("window.__streamEnd&&window.__streamEnd(" + JSONObject.quote(id) + ");");
                        }
                    } catch (Throwable t) {
                        if (!isCancelled(id)) {
                            String m = t.getClass().getSimpleName();
                            if (t.getMessage() != null) m += ": " + t.getMessage();
                            diag().append("http", "stream fail " + m);
                            js("window.__streamError&&window.__streamError(" + JSONObject.quote(id)
                                    + ",0," + JSONObject.quote(m) + ");");
                        }
                    } finally {
                        streams.remove(id);
                        if (c != null) c.disconnect();
                    }
                }
            });
        }

        @JavascriptInterface
        public void cancelStream(final String id) {
            cancelledStreams.add(id);
            HttpURLConnection c = streams.remove(id);
            if (c != null) {
                try { c.disconnect(); } catch (Throwable ignored) {}
            }
        }

        @JavascriptInterface
        public void recoverySnapshot(final String id, final String draft) {
            webRecovery.save(id, draft);
        }

        @JavascriptInterface
        public void toastMsg(final String m) { toast(m); }

        @JavascriptInterface
        public void showKeyboard() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        if (web == null) return;
                        web.requestFocus();
                        InputMethodManager imm = (InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                        if (imm != null) imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT);
                    } catch (Throwable ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void voiceDiag() {
            pool.execute(new Runnable() {
                @Override public void run() {
                    JSONObject o = new JSONObject();
                    try {
                        o.put("available", SpeechRecognizer.isRecognitionAvailable(MainActivity.this));
                        JSONArray arr = new JSONArray();
                        Intent q = new Intent("android.speech.RecognitionService");
                        List<ResolveInfo> list = getPackageManager().queryIntentServices(q, 0);
                        if (list != null) {
                            for (ResolveInfo ri : list) {
                                if (ri.serviceInfo == null) continue;
                                arr.put(ri.serviceInfo.packageName + "/" + ri.serviceInfo.name);
                            }
                        }
                        o.put("services", arr);
                        Intent r = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                        r.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                        o.put("intentResolves", r.resolveActivity(getPackageManager()) != null);
                        String def = null;
                        try {
                            def = Settings.Secure.getString(getContentResolver(),
                                    "voice_recognition_service");
                        } catch (Throwable ignored) {}
                        o.put("defaultService", def == null ? "" : def);
                    } catch (Throwable t) {
                        try { o.put("error", t.toString()); } catch (Throwable ignored) {}
                    }
                    js("window.__voiceDiag&&window.__voiceDiag(" + o.toString() + ");");
                }
            });
        }
    }

    /* ================= 选择文件 ================= */

    private boolean launch(int req, String type, String title, boolean multiple) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(type);
            if (multiple) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, req);
            return true;
        } catch (Exception e1) {
            try {
                Intent i2 = new Intent(Intent.ACTION_GET_CONTENT);
                i2.addCategory(Intent.CATEGORY_OPENABLE);
                i2.setType(type);
                if (multiple) i2.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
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

    /** F-40：发一条「已完成」通知；点它回到应用。 */
    private void postDone(String title, String body) {
        try {
            String t = title == null || title.trim().length() == 0 ? "DS Harness" : title.trim();
            String b = body == null ? "" : body;
            if (b.length() > 300) b = b.substring(0, 300) + "…";
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_DONE)
                    : new Notification.Builder(this);
            nb.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(t)
                    .setContentText(b)
                    .setStyle(new Notification.BigTextStyle().bigText(b))
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(1001, nb.build());
            diag().append("notify", "done " + b.length() + " chars");
        } catch (Throwable t) {
            diag().append("notify", "post failed " + t.getClass().getSimpleName());
        }
    }

    private boolean isCancelled(String id) {
        return cancelledStreams.contains(id);
    }

    private void cancelAllStreams() {
        for (String id : streams.keySet()) cancelledStreams.add(id);
        for (HttpURLConnection c : streams.values()) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
        streams.clear();
    }

    private static String readSmall(InputStream is, int limit) {
        if (is == null) return "";
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = is.read(buf)) != -1) {
                int room = limit - bos.size();
                if (room <= 0) break;
                bos.write(buf, 0, Math.min(n, room));
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    /** F-06：读整个备份文件（带大小上限）。 */
    private static byte[] readAllBytes(InputStream is, int limit) throws java.io.IOException {
        if (is == null) throw new java.io.IOException("无法读取文件");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) {
            if (bos.size() + n > limit) throw new java.io.IOException("备份文件过大");
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    @Override
    protected void onActivityResult(int req, int res, final Intent data) {
        super.onActivityResult(req, res, data);

        if (req == REQ_VOICE_DIALOG) {
            if (res == RESULT_OK && data != null) {
                ArrayList<String> list =
                        data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                String text = (list != null && !list.isEmpty()) ? list.get(0) : "";
                if (text != null && text.trim().length() > 0) voiceEvent("final", text.trim(), 0);
                else voiceEvent("error", "", -1);
            } else {
                voiceEvent("cancel", "", 0);
            }
            return;
        }

        if (req == REQ_BACKUP) {
            final String pwd = pendingBackupPwd == null ? "" : pendingBackupPwd;
            pendingBackupPwd = null;
            if (res != RESULT_OK || data == null || data.getData() == null) {
                js("window.__backupFailed&&window.__backupFailed('已取消');");
                return;
            }
            final Uri uri = data.getData();
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        InputStream is = getContentResolver().openInputStream(uri);
                        byte[] all;
                        try {
                            all = readAllBytes(is, Backup.MAX_BYTES);
                        } finally {
                            try { if (is != null) is.close(); } catch (Throwable ignored) {}
                        }
                        String json = Backup.decryptToString(all, pwd);
                        diag().append("backup", "import bytes=" + all.length);
                        js("window.__backupRestored&&window.__backupRestored("
                                + JSONObject.quote(json) + ");");
                    } catch (Throwable t) {
                        String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                        diag().append("backup", "import failed " + m);
                        js("window.__backupFailed&&window.__backupFailed(" + JSONObject.quote(m) + ");");
                    }
                }
            });
            return;
        }

        if (req == REQ_DOCS) {
            if (res != RESULT_OK || data == null) { js("window.__pickDone&&window.__pickDone();"); return; }
            final List<Uri> docs = new ArrayList<Uri>();
            ClipData cd = data.getClipData();
            if (cd != null) {
                for (int i = 0; i < cd.getItemCount() && i < 9; i++) {
                    Uri u = cd.getItemAt(i).getUri();
                    if (u != null) docs.add(u);
                }
            } else if (data.getData() != null) {
                docs.add(data.getData());
            }
            for (final Uri u : docs) {
                try {
                    getContentResolver().takePersistableUriPermission(
                            u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
            }
            importDocuments(docs, false);
            return;
        }

        if (req != REQ_IMAGES && req != REQ_FILES) return;
        if (res != RESULT_OK || data == null) { js("window.__pickDone&&window.__pickDone();"); return; }

        final List<Uri> uris = new ArrayList<Uri>();
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int i = 0; i < cd.getItemCount() && i < 9; i++) {
                Uri u = cd.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) { js("window.__pickDone&&window.__pickDone();"); return; }

        for (final Uri uri : uris) {
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {}
        }

        final int mode = req;
        final String name = queryName(uris.get(0));

        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    int idx = 0;
                    for (Uri uri : uris) {
                        idx++;
                        String nm = uris.size() == 1 ? name : queryName(uri);
                        if (mode == REQ_IMAGES) {
                            String durl = readImageAsJpeg(uri);
                            if (durl == null) { cbFail("图片解码失败"); continue; }
                            cbImage(nm, durl);
                        } else {
                            processFile(uri, nm, idx, uris.size());
                        }
                    }
                } catch (Throwable t) {
                    cbFail("读取异常：" + t.getClass().getSimpleName());
                } finally {
                    js("window.__pickDone&&window.__pickDone();");
                }
            }
        });
    }

    /* ================= 外部分享接收与统一导入（F-14） ================= */

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        queueSharedIntent(intent);
        queueDeepLink(intent);
    }

    /* ================= F-43：dsharness:// 深链与快捷方式 ================= */

    private void queueDeepLink(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null) return;
        String scheme = data.getScheme();
        if (scheme == null || !"dsharness".equalsIgnoreCase(scheme)) return;
        pendingDeepLink = data.toString();
        diag().append("deeplink", pendingDeepLink);
        drainDeepLink();
    }

    private void drainDeepLink() {
        if (!webPageReady || pendingDeepLink == null) return;
        String url = pendingDeepLink;
        pendingDeepLink = null;
        js("window.__deepLink&&window.__deepLink(" + JSONObject.quote(url) + ");");
    }

    private void queueSharedIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;

        List<Uri> found = new ArrayList<Uri>();
        Set<String> seen = new HashSet<String>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (many != null) for (Uri uri : many) addSharedUri(found, seen, uri);
        }
        Object one = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (one instanceof Uri) addSharedUri(found, seen, (Uri) one);
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                addSharedUri(found, seen, clip.getItemAt(i).getUri());
            }
        }
        addSharedUri(found, seen, intent.getData());
        if (found.isEmpty()) {
            toast("分享中没有可读取的文档");
            return;
        }
        pendingSharedDocs.clear();
        pendingSharedDocs.addAll(found);
        diag().append("share", "receive count=" + found.size());
        drainSharedDocs();
    }

    private void addSharedUri(List<Uri> out, Set<String> seen, Uri uri) {
        if (uri == null || out.size() >= 9) return;
        String scheme = uri.getScheme();
        if (!"content".equals(scheme) && !"file".equals(scheme)) return;
        String key = uri.toString();
        if (seen.add(key)) out.add(uri);
    }

    private void drainSharedDocs() {
        if (!webPageReady || pendingSharedDocs.isEmpty()) return;
        List<Uri> docs = new ArrayList<Uri>(pendingSharedDocs);
        pendingSharedDocs.clear();
        importDocuments(docs, true);
    }

    /** 文档选择器与外部分享共用同一条导入流水线；重复文件仍 touch，确保排到列表首位。 */
    private void importDocuments(final List<Uri> docs, final boolean fromShare) {
        if (docs == null || docs.isEmpty()) {
            js("window.__pickDone&&window.__pickDone();");
            return;
        }
        if (fromShare) js("window.__docShareStart&&window.__docShareStart(" + docs.size() + ");");
        js("window.__docProgress&&window.__docProgress(" + JSONObject.quote("排队中")
                + ",2," + JSONObject.quote("准备导入 " + docs.size() + " 个文件…") + ");");
        pool.execute(new Runnable() {
            @Override public void run() {
                for (final Uri uri : docs) {
                    final String nm = queryName(uri);
                    try {
                        DocStore.Imported im = DocImporter.importUri(MainActivity.this, MainActivity.this.docs(),
                                uri, nm, new DocImporter.Progress() {
                                    @Override public void on(int pct, String msg) {
                                        js("window.__docProgress&&window.__docProgress("
                                                + JSONObject.quote(nm) + "," + pct + ","
                                                + JSONObject.quote(msg) + ");");
                                    }
                                });
                        JSONObject o = new JSONObject();
                        try {
                            o.put("ok", true);
                            o.put("id", im.id);
                            o.put("title", im.title);
                            o.put("kind", im.kind);
                            o.put("pages", im.pages);
                            o.put("chars", im.chars);
                            o.put("chunks", im.chunks);
                            o.put("dup", im.dup);
                        } catch (Throwable ignored) {}
                        js("window.__docImported&&window.__docImported(" + o.toString() + ");");
                    } catch (Throwable t) {
                        String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                        JSONObject o = new JSONObject();
                        try {
                            o.put("ok", false);
                            o.put("name", nm == null ? "" : nm);
                            o.put("msg", msg);
                        } catch (Throwable ignored) {}
                        js("window.__docImported&&window.__docImported(" + o.toString() + ");");
                    }
                }
                js("window.__docsChanged&&window.__docsChanged();");
                js("window.__pickDone&&window.__pickDone();");
            }
        });
    }

    private void processFile(Uri uri, String name, int idx, int total) {
        // 在文件选择器里选了图片时，直接按图片处理
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        boolean imgExt = lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".heic") || lower.endsWith(".bmp")
                || lower.endsWith(".gif");
        if (imgExt) {
            String durl = readImageAsJpeg(uri);
            if (durl != null) { cbImage(name, durl); return; }
        }

        // A7：保留原件副本，供官方 Files API 上传
        String upPath = "";
        try {
            File dir = new File(getCacheDir(), "up");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, "u" + System.currentTimeMillis() + ".bin");
            java.io.InputStream in = getContentResolver().openInputStream(uri);
            if (in != null) {
                FileOutputStream fo = new FileOutputStream(dst);
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) fo.write(b, 0, n);
                fo.close(); in.close();
                upPath = dst.getAbsolutePath();
            }
        } catch (Throwable ignored) {}

        Attachments.Result r = Attachments.read(MainActivity.this, uri);
        if (!r.ok) {
            cbFail((name == null ? "文件" : name) + "：" + r.error);
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("type", "file");
            o.put("name", name == null ? "文件" : name);
            o.put("text", r.text);
            o.put("chars", r.chars);
            o.put("truncated", r.truncated);
            o.put("kind", r.kind);
            o.put("path", upPath);
            js("window.__pickResult&&window.__pickResult(" + o.toString() + ");");
        } catch (Throwable t) {
            cbFail("回调失败");
        }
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
        } catch (Throwable ignored) {
        } finally {
            if (c != null) { try { c.close(); } catch (Throwable ignored) {} }
        }
        try {
            String p = uri.getPath();
            if (p != null) {
                int i = p.lastIndexOf('/');
                if (i >= 0 && i + 1 < p.length()) return p.substring(i + 1);
            }
            String last = uri.getLastPathSegment();
            if (last != null) return last;
        } catch (Throwable ignored) {}
        return "文件";
    }

    /* ================= 图片压缩 ================= */

    private String readImageAsJpeg(Uri uri) {
        InputStream is = null;
        try {
            BitmapFactory.Options o1 = new BitmapFactory.Options();
            o1.inJustDecodeBounds = true;
            is = getContentResolver().openInputStream(uri);
            if (is == null) return null;
            BitmapFactory.decodeStream(is, null, o1);
            is.close();

            int sample = 1;
            if (o1.outWidth > 0 && o1.outHeight > 0) {
                while (Math.max(o1.outWidth / sample, o1.outHeight / sample) > MAX_IMG_SIDE * 2) {
                    sample *= 2;
                }
            }

            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
            is = getContentResolver().openInputStream(uri);
            if (is == null) return null;
            Bitmap bmp = BitmapFactory.decodeStream(is, null, o2);
            is.close();
            if (bmp == null) return null;

            int w = bmp.getWidth(), h = bmp.getHeight();
            float sc = Math.min(1f, (float) MAX_IMG_SIDE / Math.max(w, h));
            if (sc < 1f) {
                Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, IMG_QUALITY, bos);
            int ow = bmp.getWidth(), oh = bmp.getHeight();
            bmp.recycle();

            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            return "data:image/jpeg;base64," + b64;
        } catch (Throwable t) {
            return null;
        } finally {
            if (is != null) { try { is.close(); } catch (Throwable ignored) {} }
        }
    }

    /* ================= 语音识别（保留接口，前端已不再调用） ================= */

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req == REQ_AUDIO_PERM) {
            boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            if (startVoiceAfterPermission) {
                startVoiceAfterPermission = false;
                if (granted) startVoiceInternal();
                else voiceEvent("error", "需要麦克风权限才能语音输入", -2);
            }
        }
        if (req == REQ_NOTIF_PERM) {
            boolean ok = results != null && results.length > 0
                    && results[0] == PackageManager.PERMISSION_GRANTED;
            if (ok && notifyAfterPerm) postDone(pendingNotifTitle, pendingNotifBody);
            else if (!ok) toast("通知权限被拒绝，可在系统设置里开启");
            notifyAfterPerm = false;
            pendingNotifTitle = null;
            pendingNotifBody = null;
        }
    }

    private void startVoiceInternal() {
        voiceCancelled = false;
        voiceDialogTried = false;
        try {
            if (sr == null) {
                sr = SpeechRecognizer.createSpeechRecognizer(this);
                sr.setRecognitionListener(new VoiceListener());
            }
            voiceActive = true;
            voiceFinalSent = false;

            Intent i = buildRecognizeIntent();
            sr.startListening(i);
            voiceEvent("start", "", 0);
        } catch (Throwable t) {
            voiceActive = false;
            startVoiceDialog();
        }
    }

    private Intent buildRecognizeIntent() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
        return i;
    }

    /** 没有内置识别服务时，尝试打开系统/厂商的识别对话框。 */
    private void startVoiceDialog() {
        if (voiceDialogTried) {
            voiceEvent("error", "本机没有语音识别服务，已打开键盘：可用输入法的麦克风", -3);
            return;
        }
        voiceDialogTried = true;
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "请说话…");
            startActivityForResult(i, REQ_VOICE_DIALOG);
            voiceEvent("dialog", "", 0);
        } catch (Throwable t) {
            voiceEvent("error", "本机没有语音识别服务，已打开键盘：可用输入法的麦克风", -3);
        }
    }

    private void stopVoiceHard() {
        voiceCancelled = true;
        voiceActive = false;
        if (sr != null) {
            try { sr.cancel(); } catch (Throwable ignored) {}
        }
    }

    private class VoiceListener implements RecognitionListener {
        @Override public void onReadyForSpeech(Bundle params) { voiceEvent("ready", "", 0); }

        @Override public void onBeginningOfSpeech() { voiceEvent("speaking", "", 0); }

        @Override public void onRmsChanged(float rmsdB) {
            try {
                JSONObject o = new JSONObject();
                o.put("state", "rms");
                o.put("level", (int) Math.max(0, Math.min(100, (rmsdB + 2) * 6)));
                js("window.__voice&&window.__voice(" + o.toString() + ");");
            } catch (Throwable ignored) {}
        }

        @Override public void onBufferReceived(byte[] buffer) {}

        @Override public void onEndOfSpeech() { voiceEvent("end", "", 0); }

        @Override public void onError(int error) {
            voiceActive = false;
            if (voiceFinalSent) return;
            // 识别服务缺失/网络失败：自动尝试系统识别对话框（取消时不再弹）
            if (!voiceCancelled && !voiceDialogTried &&
                    (error == SpeechRecognizer.ERROR_CLIENT
                            || error == SpeechRecognizer.ERROR_NETWORK
                            || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                            || error == SpeechRecognizer.ERROR_AUDIO
                            || error == SpeechRecognizer.ERROR_SERVER)) {
                startVoiceDialog();
                return;
            }
            String msg;
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH: msg = "没有听清，请再说一次"; break;
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: msg = "没有检测到语音"; break;
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: msg = "语音服务网络异常"; break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: msg = "缺少麦克风权限"; break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: msg = "识别器忙，请稍后再试"; break;
                case SpeechRecognizer.ERROR_AUDIO: msg = "录音出错"; break;
                case SpeechRecognizer.ERROR_CLIENT: msg = "已取消"; break;
                default: msg = "语音识别失败（" + error + "）";
            }
            if (error == SpeechRecognizer.ERROR_CLIENT) {
                voiceEvent("cancel", "", error);
            } else {
                voiceEvent("error", msg, error);
            }
        }

        @Override public void onResults(Bundle results) {
            voiceActive = false;
            voiceFinalSent = true;
            String text = best(results);
            if (text == null || text.trim().length() == 0) voiceEvent("error", "没有听清，请再说一次", -1);
            else voiceEvent("final", text.trim(), 0);
        }

        @Override public void onPartialResults(Bundle partialResults) {
            String text = best(partialResults);
            if (text != null && text.trim().length() > 0) voiceEvent("partial", text.trim(), 0);
        }

        @Override public void onEvent(int eventType, Bundle params) {}
    }

    private String best(Bundle b) {
        if (b == null) return null;
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null || list.isEmpty()) return null;
        return list.get(0);
    }

    private void voiceEvent(String state, String text, int code) {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("text", text == null ? "" : text);
            if (code != 0) o.put("code", code);
            js("window.__voice&&window.__voice(" + o.toString() + ");");
        } catch (Throwable ignored) {}
    }

    /* ================= TTS ================= */

    private void initTts() {
        try {
            tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    if (status != TextToSpeech.SUCCESS) { ttsReady = false; return; }
                    try {
                        int r = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                        ttsReady = r != TextToSpeech.LANG_MISSING_DATA
                                && r != TextToSpeech.LANG_NOT_SUPPORTED;
                        if (ttsReady) tts.setSpeechRate(1.0f);
                    } catch (Throwable t) {
                        ttsReady = false;
                    }
                }
            });
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) { ttsEvent("start"); }
                @Override public void onDone(String utteranceId) {
                    if (utteranceId != null && utteranceId.startsWith("s:")) {
                        js("window.__ttsSentenceDone&&window.__ttsSentenceDone("
                                + JSONObject.quote(utteranceId.substring(2)) + ");");
                    }
                    ttsEvent("done");
                }
                @Override public void onError(String utteranceId) {
                    if (utteranceId != null && utteranceId.startsWith("s:")) {
                        js("window.__ttsSentenceError&&window.__ttsSentenceError("
                                + JSONObject.quote(utteranceId.substring(2)) + ");");
                    }
                    ttsEvent("error");
                }
            });
        } catch (Throwable t) {
            tts = null;
        }
    }

    private void doSpeak(String text) {
        if (tts == null || !ttsReady) {
            toast("系统语音合成不可用（请安装中文 TTS 语音包）");
            ttsEvent("error");
            return;
        }
        if (text == null) text = "";
        text = text.trim();
        if (text.length() == 0) return;
        try { tts.stop(); } catch (Throwable ignored) {}
        // 分段朗读，避免超长文本被截断
        int i = 0;
        int n = 0;
        while (i < text.length()) {
            int end = Math.min(text.length(), i + 1200);
            if (end < text.length()) {
                int cut = Math.max(text.lastIndexOf('\n', end), text.lastIndexOf('。', end));
                if (cut > i + 400) end = cut + 1;
            }
            String part = text.substring(i, end);
            tts.speak(part, TextToSpeech.QUEUE_ADD, null, "ds" + (n++));
            i = end;
        }
        ttsEvent("playing");
    }

    private void ttsEvent(String state) {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            js("window.__tts&&window.__tts(" + o.toString() + ");");
        } catch (Throwable ignored) {}
    }

    /* ================= 导出 ================= */

    /** 文件名去掉路径分隔符与常见非法字符 */
    private static String safeName(String name) {
        String n = name == null ? "" : name.trim();
        n = n.replaceAll("[\\\\/:*?\"<>|]", "_").replaceAll("\\s+", " ");
        if (n.length() == 0) n = "document";
        if (n.length() > 60) n = n.substring(0, 60);
        return n;
    }

    private String writeDownload(String name, String text) {
        String mime = name != null && name.endsWith(".json") ? "application/json" : "text/plain";
        return writeDownloadBytes(name, text == null ? new byte[0] : text.getBytes(),
                mime, "ds-export.txt");
    }

    /** 二进制导出（docx 等）；写公共下载目录失败时退回应用私有目录 */
    private String writeDownloadBytes(String name, byte[] bytes, String mime, String fallbackName) {
        if (name == null || name.trim().length() == 0) name = fallbackName;
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (bytes == null) bytes = new byte[0];
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE,
                        mime == null ? "application/octet-stream" : mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/DSHarness");
                Uri uri = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return null;
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) return null;
                os.write(bytes);
                os.close();
                return "下载/DSHarness/" + name;
            } else {
                java.io.File dir = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "DSHarness");
                if (!dir.exists()) dir.mkdirs();
                java.io.File f = new java.io.File(dir, name);
                java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
                fos.write(bytes);
                fos.close();
                return f.getAbsolutePath();
            }
        } catch (Throwable t) {
            // Android 9 及以下写公共下载目录需要运行时存储权限，失败时退回应用私有目录
            try {
                java.io.File dir = getExternalFilesDir(null);
                if (dir == null) return null;
                java.io.File f = new java.io.File(dir, name);
                java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
                fos.write(bytes);
                fos.close();
                return f.getAbsolutePath();
            } catch (Throwable t2) {
                return null;
            }
        }
    }

    /* ================= 回调 ================= */

    private void cbImage(String name, String dataUrl) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("type", "img");
            o.put("name", name == null ? "图片" : name);
            o.put("dataUrl", dataUrl);
            js("window.__pickResult&&window.__pickResult(" + o.toString() + ");");
        } catch (Throwable t) {
            cbFail("图片回调失败");
        }
    }

    private void cbFail(String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            if (msg != null && msg.length() > 0) o.put("msg", msg);
            js("window.__pickResult&&window.__pickResult(" + o.toString() + ");");
        } catch (Throwable ignored) {}
    }

    private void js(final String code) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (web != null) {
                    try { web.evaluateJavascript(code, null); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            toast("无法打开链接");
        }
    }

    /* ================= 返回键 ================= */

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) {
            if (web != null) {
                web.evaluateJavascript("(window.__back&&window.__back())?'1':'0'",
                        new ValueCallback<String>() {
                            @Override public void onReceiveValue(String value) {
                                boolean handled = value != null && value.contains("1");
                                if (handled) return;
                                long now = System.currentTimeMillis();
                                if (now - lastBack < 2000L) { finish(); return; }
                                lastBack = now;
                                js("window.__toastJs&&window.__toastJs('再按一次退出');");
                            }
                        });
            }
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onPause() {
        diag().append("life", "pause");
        stopVoiceHard();
        try { if (tts != null) tts.stop(); } catch (Throwable ignored) {}
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        diag().append("life", "resume");
    }

    @Override
    protected void onDestroy() {
        try { fetchPool.shutdownNow(); } catch (Throwable ignored) {}
        try { pool.shutdownNow(); } catch (Throwable ignored) {}
        cancelAllStreams();
        if (sr != null) {
            try { sr.destroy(); } catch (Throwable ignored) {}
            sr = null;
        }
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) {}
            tts = null;
        }
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
