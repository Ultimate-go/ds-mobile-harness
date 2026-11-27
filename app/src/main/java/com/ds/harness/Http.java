package com.ds.harness;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * 供 JS 调用的原生 HTTP（绕开 WebView 的 file:// 跨域限制）。
 *
 * 比系统 HttpURLConnection 默认行为多做三件事，搜索引擎很依赖：
 *   · 自己维护 Cookie（MUID / SRCHD 等），第二次请求才不会被判定为机器人
 *   · 手动跟随 302（www.bing.com -> cn.bing.com 这类跳转要保留 Cookie 与查询参数）
 *   · 解 gzip / deflate，并按 HTTP 头或 meta 猜字符集（国内站点常见 GBK）
 * 2.3 起还会带上 JS 传的 Referer / Accept-Language，用于抓网页正文（百度百科等会拦裸请求）。
 */
final class Http {

    static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36";

    private static final int MAX_BODY = 900 * 1024;

    private static final Map<String, Map<String, String>> COOKIES =
            new ConcurrentHashMap<String, Map<String, String>>();

    static final class Res {
        boolean ok;
        int status;
        String body = "";
        String url = "";
        String ctype = "";
        String error;
    }

    private Http() {}

    static Res request(String url, JSONObject opts) {
        Res r = new Res();

        String method = opts != null ? opts.optString("method", "GET") : "GET";
        int timeout = opts != null ? opts.optInt("timeout", 15000) : 15000;
        if (timeout < 3000) timeout = 3000;
        if (timeout > 30000) timeout = 30000;
        String body = opts != null ? opts.optString("body", "") : "";
        JSONObject headers = opts != null ? opts.optJSONObject("headers") : null;

        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(current).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(timeout);
                c.setReadTimeout(timeout);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept",
                        "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8");
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6");
                c.setRequestProperty("Accept-Encoding", "gzip");
                c.setRequestProperty("Cache-Control", "no-cache");
                applyCookies(c, current);

                if (headers != null) {
                    Iterator<String> it = headers.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        c.setRequestProperty(k, headers.optString(k, ""));
                    }
                }

                if (!"GET".equalsIgnoreCase(method)) {
                    c.setRequestMethod(method);
                    c.setDoOutput(true);
                    byte[] bytes = body.getBytes(Charset.forName("UTF-8"));
                    c.setFixedLengthStreamingMode(bytes.length);
                    OutputStream os = c.getOutputStream();
                    os.write(bytes);
                    os.flush();
                    os.close();
                }

                int code = c.getResponseCode();
                captureCookies(c, current);

                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    if (loc != null && loc.length() > 0) {
                        current = resolve(current, loc);
                        continue;
                    }
                }

                r.status = code;
                r.url = current;
                r.ctype = c.getContentType() == null ? "" : c.getContentType();

                InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (is == null) {
                    r.ok = false;
                    r.error = "HTTP " + code;
                    return r;
                }
                String enc = c.getContentEncoding();
                if (enc != null && enc.toLowerCase().contains("gzip")) {
                    is = new GZIPInputStream(is);
                }
                is = new BufferedInputStream(is, 16384);

                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) != -1) {
                    int room = MAX_BODY - bos.size();
                    if (room <= 0) break;
                    bos.write(buf, 0, Math.min(n, room));
                }
                try { is.close(); } catch (Exception ignored) {}

                r.body = decode(bos.toByteArray(), r.ctype);
                r.ok = code >= 200 && code < 400;
                if (!r.ok) r.error = "HTTP " + code;
                return r;
            } catch (Throwable t) {
                r.ok = false;
                r.status = 0;
                String m = t.getClass().getSimpleName();
                if (t.getMessage() != null) m += ": " + t.getMessage();
                r.error = m;
                return r;
            } finally {
                if (c != null) c.disconnect();
            }
        }

        r.ok = false;
        r.status = 0;
        r.error = "重定向次数过多";
        return r;
    }

    private static String resolve(String base, String loc) {
        try {
            return new URL(new URL(base), loc).toString();
        } catch (Throwable t) {
            return loc;
        }
    }

    private static void applyCookies(HttpURLConnection c, String url) {
        try {
            String host = new URL(url).getHost();
            Map<String, String> jar = COOKIES.get(host);
            if (jar == null || jar.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : jar.entrySet()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            c.setRequestProperty("Cookie", sb.toString());
        } catch (Throwable ignored) {}
    }

    private static void captureCookies(HttpURLConnection c, String url) {
        try {
            String host = new URL(url).getHost();
            Map<String, String> jar = COOKIES.get(host);
            if (jar == null) {
                jar = new ConcurrentHashMap<String, String>();
                COOKIES.put(host, jar);
            }
            Map<String, List<String>> hdrs = c.getHeaderFields();
            if (hdrs == null) return;
            for (Map.Entry<String, List<String>> e : hdrs.entrySet()) {
                String key = e.getKey();
                if (key == null || !key.equalsIgnoreCase("Set-Cookie")) continue;
                List<String> values = e.getValue();
                if (values == null) continue;
                for (String v : values) {
                    if (v == null) continue;
                    String kv = v.split(";", 2)[0];
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    String k = kv.substring(0, eq).trim();
                    String val = kv.substring(eq + 1).trim();
                    if (k.length() > 0) jar.put(k, val);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static String decode(byte[] data, String ctype) {
        String cs = null;
        try {
            int i = ctype.toLowerCase().indexOf("charset=");
            if (i >= 0) {
                cs = ctype.substring(i + 8).trim();
                int semi = cs.indexOf(';');
                if (semi > 0) cs = cs.substring(0, semi);
                cs = cs.replace("\"", "").trim();
            }
        } catch (Exception ignored) {}
        if (cs == null) {
            String head = new String(data, 0, Math.min(data.length, 2048), Charset.forName("ISO-8859-1"));
            int i = head.toLowerCase().indexOf("charset=");
            if (i >= 0) {
                int j = i + 8;
                int end = j;
                while (end < head.length() && end < j + 32
                        && (Character.isLetterOrDigit(head.charAt(end))
                        || head.charAt(end) == '-' || head.charAt(end) == '_')) end++;
                cs = head.substring(j, end).trim();
            }
        }
        if (cs != null) {
            try {
                return new String(data, Charset.forName(cs));
            } catch (Throwable ignored) {}
        }
        String s = new String(data, Charset.forName("UTF-8"));
        int bad = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\uFFFD') bad++;
        if (bad > 2 && bad > s.length() / 300) {
            try {
                s = new String(data, Charset.forName("GBK"));
            } catch (Throwable ignored) {}
        }
        return s;
    }
}
