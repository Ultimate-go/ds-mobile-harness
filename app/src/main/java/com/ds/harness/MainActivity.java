package com.ds.harness;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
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
    private static final int REQ_AUDIO_PERM = 2001;

    private static final int MAX_IMG_SIDE = 1280;
    private static final int IMG_QUALITY = 82;

    private WebView web;
    private final ExecutorService pool = Executors.newFixedThreadPool(5);

    private SpeechRecognizer sr;
    private boolean voiceActive = false;
    private boolean startVoiceAfterPermission = false;
    private boolean voiceFinalSent = false;
    private boolean voiceCancelled = false;
    private boolean voiceDialogTried = false;

    private TextToSpeech tts;
    private boolean ttsReady = false;

    private final Map<String, HttpURLConnection> streams = new ConcurrentHashMap<String, HttpURLConnection>();
    private final Set<String> cancelledStreams = new HashSet<String>();

    private long lastBack = 0L;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        web = new WebView(this);
        web.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.setBackgroundColor(Color.WHITE);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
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

        applyBars(false);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                WebView.setWebContentsDebuggingEnabled(true);
            }
        } catch (Throwable ignored) {}

        initTts();
        web.loadUrl("file:///android_asset/index.html");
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
            pool.execute(new Runnable() {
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

        @JavascriptInterface
        public void setTheme(final String mode) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    applyBars("dark".equals(mode));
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

    private boolean isCancelled(String id) {
        return cancelledStreams.contains(id);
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
                @Override public void onDone(String utteranceId) { ttsEvent("done"); }
                @Override public void onError(String utteranceId) { ttsEvent("error"); }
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

    private String writeDownload(String name, String text) {
        if (name == null || name.trim().length() == 0) name = "ds-export.txt";
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        try {
            byte[] bytes = text == null ? new byte[0] : text.getBytes("UTF-8");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, name.endsWith(".json")
                        ? "application/json" : "text/plain");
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
                fos.write(text == null ? new byte[0] : text.getBytes("UTF-8"));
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
        stopVoiceHard();
        try { if (tts != null) tts.stop(); } catch (Throwable ignored) {}
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try { pool.shutdownNow(); } catch (Throwable ignored) {}
        for (HttpURLConnection c : streams.values()) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
        streams.clear();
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
