package com.ds.harness;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 把用户选中的文件读成纯文本。
 *
 * 支持：txt / md / 代码 / csv / json、docx、xlsx、pptx、pdf（尽力提取）。
 * 所有读取都有字节上限，避免大文件把 WebView 撑爆。
 */
final class Attachments {

    static final int MAX_CHARS = 60000;          // 交给模型的字符上限
    private static final long MAX_SCAN = 48L * 1024 * 1024;
    private static final int KEEP_TEXT = 8 * 1024 * 1024;
    private static final int MAX_ZIP_ENTRY = 6 * 1024 * 1024;
    private static final int MAX_ZIP_TOTAL = 16 * 1024 * 1024;
    private static final long MAX_PDF = 20L * 1024 * 1024;

    static final class Result {
        boolean ok;
        String text = "";
        String error;
        String kind = "text";
        int chars;
        boolean truncated;
    }

    private Attachments() {}

    /* ================= 入口 ================= */

    static Result read(Context ctx, Uri uri) {
        Result r = new Result();
        ContentResolver cr = ctx.getContentResolver();

        byte[] head = new byte[8];
        int headLen = 0;
        InputStream is = null;
        try {
            is = cr.openInputStream(uri);
            if (is == null) { r.error = "无法打开文件（权限或格式不支持）"; return r; }
            headLen = is.read(head);
        } catch (Throwable t) {
            r.error = "无法打开文件：" + t.getClass().getSimpleName();
            return r;
        } finally {
            close(is);
        }
        if (headLen <= 0) { r.error = "文件内容为空"; return r; }

        boolean isZip = headLen >= 4
                && (head[0] & 0xFF) == 0x50 && (head[1] & 0xFF) == 0x4B
                && (head[2] & 0xFF) == 0x03 && (head[3] & 0xFF) == 0x04;
        boolean isPdf = headLen >= 4
                && (head[0] & 0xFF) == 0x25 && (head[1] & 0xFF) == 0x50
                && (head[2] & 0xFF) == 0x44 && (head[3] & 0xFF) == 0x46;

        String text;
        try {
            if (isPdf) {
                r.kind = "pdf";
                byte[] data = readAll(cr, uri, MAX_PDF);
                if (data == null || data.length == 0) { r.error = "PDF 读取失败"; return r; }
                text = pdfText(data);
                if (text == null || text.trim().length() < 8) {
                    r.error = "这个 PDF 没有可提取的文字（可能是扫描件），请截屏或转成 txt";
                    return r;
                }
            } else if (isZip) {
                ZipR zip = readOffice(cr, uri);
                if (zip == null) { r.error = "Office 文件读取失败"; return r; }
                if (zip.docx != null) {
                    r.kind = "docx";
                    text = docxText(zip.docx);
                } else if (!zip.sheets.isEmpty()) {
                    r.kind = "xlsx";
                    text = xlsxText(zip.shared, zip.sheets);
                } else if (!zip.slides.isEmpty()) {
                    r.kind = "pptx";
                    text = pptxText(zip.slides);
                } else {
                    r.error = "压缩包里没有可读文档（支持 docx / xlsx / pptx）";
                    return r;
                }
                if (text == null || text.trim().length() == 0) {
                    r.error = "文档里没有可提取的文字";
                    return r;
                }
            } else {
                byte[] data = readHead(cr, uri, KEEP_TEXT);
                if (data == null || data.length == 0) { r.error = "文件内容为空"; return r; }
                if (looksBinary(data)) { r.error = "不是纯文本文件（支持 txt/md/csv/json/docx/xlsx/pptx/pdf）"; return r; }
                text = decodeText(data);
            }
        } catch (OutOfMemoryError e) {
            r.error = "文件太大，内存不足";
            return r;
        } catch (Throwable t) {
            r.error = "解析失败：" + t.getClass().getSimpleName();
            return r;
        }

        text = clean(text);
        if (text.trim().length() == 0) { r.error = "文件里没有文字"; return r; }
        r.chars = text.length();
        if (text.length() > MAX_CHARS) {
            r.text = text.substring(0, MAX_CHARS);
            r.truncated = true;
        } else {
            r.text = text;
        }
        r.ok = true;
        return r;
    }

    /* ================= 基础 IO ================= */

    private static void close(InputStream is) {
        if (is != null) { try { is.close(); } catch (Exception ignored) {} }
    }

    private static byte[] readAll(ContentResolver cr, Uri uri, long limit) throws Exception {
        InputStream is = new BufferedInputStream(cr.openInputStream(uri), 16384);
        if (is == null) return null;
        try {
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
            close(is);
        }
    }

    private static byte[] readHead(ContentResolver cr, Uri uri, int keep) throws Exception {
        InputStream is = new BufferedInputStream(cr.openInputStream(uri), 16384);
        if (is == null) return null;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                int room = keep - bos.size();
                if (room > 0) bos.write(buf, 0, Math.min(n, room));
                total += n;
                if (total >= MAX_SCAN) break;
            }
            return bos.toByteArray();
        } finally {
            close(is);
        }
    }

    private static boolean looksBinary(byte[] data) {
        int sample = Math.min(data.length, 4096);
        int bad = 0;
        for (int i = 0; i < sample; i++) {
            int b = data[i] & 0xFF;
            if (b == 0 || b < 9 || (b > 13 && b < 32)) bad++;
        }
        return bad > sample / 50;
    }

    static String decodeText(byte[] data) {
        int off = 0;
        if (data.length >= 3 && (data[0] & 0xFF) == 0xEF
                && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) off = 3;
        String s = new String(data, off, data.length - off, Charset.forName("UTF-8"));
        int bad = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\uFFFD') bad++;
        if (bad > 2 && bad > s.length() / 200) {
            try {
                s = new String(data, off, data.length - off, Charset.forName("GBK"));
            } catch (Throwable ignored) {}
        }
        return s;
    }

    private static String clean(String s) {
        if (s == null) return "";
        s = s.replace("\r\n", "\n").replace('\r', '\n');
        s = s.replace("\u0000", "");
        s = s.replaceAll("[ \\t]+\\n", "\n");
        s = s.replaceAll("\\n{4,}", "\n\n\n");
        return s.trim();
    }

    /* ================= Office（zip 容器） ================= */

    private static final class ZipR {
        String docx;
        String shared;
        final List<String> sheets = new ArrayList<String>();
        final TreeMap<Integer, String> slides = new TreeMap<Integer, String>();
    }

    private static ZipR readOffice(ContentResolver cr, Uri uri) {
        ZipR out = new ZipR();
        InputStream is = null;
        ZipInputStream zis = null;
        long total = 0;
        try {
            is = new BufferedInputStream(cr.openInputStream(uri), 16384);
            if (is == null) return null;
            zis = new ZipInputStream(is);
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                boolean want = "word/document.xml".equals(name)
                        || "xl/sharedStrings.xml".equals(name)
                        || (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml"))
                        || (name.startsWith("ppt/slides/slide") && name.endsWith(".xml"));
                if (!want) { zis.closeEntry(); continue; }

                String xml = readEntry(zis, MAX_ZIP_ENTRY);
                total += xml.length();
                if ("word/document.xml".equals(name)) {
                    out.docx = xml;
                } else if ("xl/sharedStrings.xml".equals(name)) {
                    out.shared = xml;
                } else if (name.startsWith("xl/worksheets/")) {
                    if (out.sheets.size() < 4) out.sheets.add(xml);
                } else {
                    int n = numOf(name);
                    if (out.slides.size() < 40) out.slides.put(n, xml);
                }
                zis.closeEntry();
                if (total > MAX_ZIP_TOTAL) break;
            }
            return out;
        } catch (Throwable t) {
            return null;
        } finally {
            if (zis != null) { try { zis.close(); } catch (Exception ignored) {} }
            close(is);
        }
    }

    private static String readEntry(ZipInputStream zis, int keep) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = zis.read(b)) != -1) {
            int room = keep - bos.size();
            if (room <= 0) break;
            bos.write(b, 0, Math.min(n, room));
        }
        return new String(bos.toByteArray(), Charset.forName("UTF-8"));
    }

    private static int numOf(String name) {
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= '0' && c <= '9') d.append(c);
            else if (d.length() > 0) break;
        }
        try { return Integer.parseInt(d.toString()); } catch (Exception e) { return 0; }
    }

    private static String docxText(String xml) {
        String s = xml;
        s = s.replaceAll("(?i)<w:tab[^>]*/>", "\t");
        s = s.replaceAll("(?i)<w:br[^>]*/>", "\n");
        s = s.replace("</w:p>", "\n");
        s = s.replaceAll("<[^>]+>", "");
        return unescapeXml(s);
    }

    private static String xlsxText(String sharedXml, List<String> sheets) {
        List<String> shared = new ArrayList<String>();
        if (sharedXml != null) {
            Matcher si = Pattern.compile("<si[ >].*?</si>", Pattern.DOTALL).matcher(sharedXml);
            while (si.find()) {
                String inner = si.group();
                StringBuilder sb = new StringBuilder();
                Matcher t = Pattern.compile("<t[^>]*>(.*?)</t>", Pattern.DOTALL).matcher(inner);
                while (t.find()) sb.append(unescapeXml(t.group(1)));
                shared.add(sb.toString());
            }
        }

        StringBuilder out = new StringBuilder();
        Pattern rowP = Pattern.compile("<row[^>]*>(.*?)</row>", Pattern.DOTALL);
        Pattern cellP = Pattern.compile("<c([^>]*)>(.*?)</c>", Pattern.DOTALL);
        Pattern vP = Pattern.compile("<v[^>]*>(.*?)</v>", Pattern.DOTALL);
        Pattern isP = Pattern.compile("<is[^>]*>(.*?)</is>", Pattern.DOTALL);

        for (int s = 0; s < sheets.size(); s++) {
            out.append("【工作表 ").append(s + 1).append("】\n");
            Matcher rm = rowP.matcher(sheets.get(s));
            int rows = 0;
            while (rm.find() && rows < 800) {
                rows++;
                Matcher cm = cellP.matcher(rm.group(1));
                StringBuilder line = new StringBuilder();
                while (cm.find()) {
                    String attrs = cm.group(1);
                    String inner = cm.group(2);
                    String val = "";
                    if (inner.replaceAll("\\s", "").length() > 0) {
                        boolean isStr = attrs.contains("t=\"s\"") || attrs.contains("t='s'");
                        if (isStr) {
                            Matcher vm = vP.matcher(inner);
                            if (vm.find()) {
                                try {
                                    int idx = (int) Double.parseDouble(vm.group(1).trim());
                                    if (idx >= 0 && idx < shared.size()) val = shared.get(idx);
                                } catch (Exception ignored) {}
                            }
                        } else {
                            Matcher ism = isP.matcher(inner);
                            if (ism.find()) {
                                Matcher t = Pattern.compile("<t[^>]*>(.*?)</t>", Pattern.DOTALL)
                                        .matcher(ism.group(1));
                                while (t.find()) val += unescapeXml(t.group(1));
                            }
                            if (val.length() == 0) {
                                Matcher vm = vP.matcher(inner);
                                if (vm.find()) val = unescapeXml(vm.group(1));
                            }
                        }
                    }
                    if (val.trim().length() > 0) {
                        if (line.length() > 0) line.append(" | ");
                        line.append(val.trim());
                    }
                }
                if (line.length() > 0) out.append(line).append('\n');
                if (out.length() > 40000) break;
            }
            out.append('\n');
            if (out.length() > 40000) break;
        }
        return out.toString();
    }

    private static String pptxText(TreeMap<Integer, String> slides) {
        StringBuilder out = new StringBuilder();
        Pattern pP = Pattern.compile("<a:p[ >].*?</a:p>", Pattern.DOTALL);
        Pattern tP = Pattern.compile("<a:t[^>]*>(.*?)</a:t>", Pattern.DOTALL);
        int n = 0;
        for (Map.Entry<Integer, String> e : slides.entrySet()) {
            n++;
            out.append("【第 ").append(n).append(" 页】\n");
            Matcher pm = pP.matcher(e.getValue());
            while (pm.find() && out.length() < 40000) {
                String para = pm.group();
                StringBuilder line = new StringBuilder();
                Matcher tm = tP.matcher(para);
                while (tm.find()) line.append(unescapeXml(tm.group(1)));
                if (line.length() > 0) out.append(line).append('\n');
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static String unescapeXml(String s) {
        if (s == null) return "";
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
             .replace("&apos;", "'").replace("&amp;", "&");
        // 数字实体
        Matcher m = Pattern.compile("&#(x?)([0-9a-fA-F]+);").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            try {
                boolean hex = m.group(1) != null && m.group(1).length() > 0;
                int code = Integer.parseInt(m.group(2), hex ? 16 : 10);
                String rep = new String(Character.toChars(code));
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            } catch (Exception e) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /* ================= PDF（尽力提取） ================= */

    private static String pdfText(byte[] data) {
        String raw = new String(data, Charset.forName("ISO-8859-1"));
        Map<String, String> cmap = new HashMap<String, String>();
        StringBuilder pages = new StringBuilder();

        int idx = 0;
        int seen = 0;
        long inflatedChars = 0;
        while (true) {
            int s = raw.indexOf("stream", idx);
            if (s < 0) break;
            if (++seen > 800) break;
            int b = s + 6;
            if (b < raw.length() && raw.charAt(b) == '\r') b++;
            if (b < raw.length() && raw.charAt(b) == '\n') b++;
            int e = raw.indexOf("endstream", b);
            if (e < 0) break;

            byte[] seg = raw.substring(b, e).getBytes(Charset.forName("ISO-8859-1"));
            String content = inflateToString(seg);
            if (content != null) {
                inflatedChars += content.length();
                if (inflatedChars > 60000000L) break;
                if (content.contains("beginbfchar") || content.contains("beginbfrange")) {
                    parseCMap(content, cmap);
                } else if (content.contains("BT")
                        && (content.contains("Tj") || content.contains("TJ"))) {
                    String txt = extractOps(content, cmap);
                    if (txt.trim().length() > 0) {
                        pages.append(txt).append('\n');
                        if (pages.length() > 200000) break;
                    }
                }
            }
            idx = e + 9;
        }
        return pages.toString();
    }

    private static String inflateToString(byte[] src) {
        if (src.length < 4) return null;
        byte[] out = inflate(src, false);
        if (out == null || out.length == 0) out = inflate(src, true);
        if (out == null || out.length == 0) return null;
        if (out.length > 4 * 1024 * 1024) {
            byte[] cut = new byte[4 * 1024 * 1024];
            System.arraycopy(out, 0, cut, 0, cut.length);
            out = cut;
        }
        return new String(out, Charset.forName("ISO-8859-1"));
    }

    private static byte[] inflate(byte[] src, boolean nowrap) {
        Inflater inf = new Inflater(nowrap);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(128, src.length * 2));
        byte[] buf = new byte[8192];
        try {
            inf.setInput(src);
            for (int guard = 0; guard < 20000; guard++) {
                int n = inf.inflate(buf);
                if (n == 0) {
                    if (inf.finished() || inf.needsInput() || inf.needsDictionary()) break;
                } else {
                    bos.write(buf, 0, n);
                }
                if (bos.size() > 4 * 1024 * 1024) break;
            }
        } catch (Throwable ignored) {
        } finally {
            inf.end();
        }
        return bos.toByteArray();
    }

    private static void parseCMap(String content, Map<String, String> map) {
        Pattern bc = Pattern.compile("beginbfchar(.*?)endbfchar", Pattern.DOTALL);
        Matcher m = bc.matcher(content);
        while (m.find()) {
            Matcher p = Pattern.compile("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>").matcher(m.group(1));
            while (p.find()) map.put(p.group(1).toUpperCase(), hexToStr(p.group(2)));
        }
        Pattern br = Pattern.compile("beginbfrange(.*?)endbfrange", Pattern.DOTALL);
        m = br.matcher(content);
        while (m.find()) {
            Matcher p = Pattern.compile(
                    "<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>").matcher(m.group(1));
            while (p.find()) {
                try {
                    int lo = Integer.parseInt(p.group(1), 16);
                    int hi = Integer.parseInt(p.group(2), 16);
                    int dst = Integer.parseInt(p.group(3), 16);
                    if (hi < lo || hi - lo > 512) continue;
                    int len = p.group(1).length();
                    for (int c = lo; c <= hi; c++) {
                        String k = padHex(c, len);
                        map.put(k.toUpperCase(), new String(Character.toChars(dst + (c - lo))));
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    private static String padHex(int v, int len) {
        String h = Integer.toHexString(v).toUpperCase();
        while (h.length() < len) h = "0" + h;
        return h;
    }

    private static String extractOps(String content, Map<String, String> cmap) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        int n = content.length();
        while (i < n && sb.length() < 300000) {
            char c = content.charAt(i);
            if (c == '(') {
                StringBuilder lit = new StringBuilder();
                i++;
                int depth = 1;
                while (i < n && depth > 0) {
                    char ch = content.charAt(i);
                    if (ch == '\\') {
                        i++;
                        if (i >= n) break;
                        char esc = content.charAt(i);
                        switch (esc) {
                            case 'n': lit.append('\n'); break;
                            case 'r': lit.append('\r'); break;
                            case 't': lit.append('\t'); break;
                            case 'b': lit.append('\b'); break;
                            case 'f': lit.append('\f'); break;
                            case '(': lit.append('('); break;
                            case ')': lit.append(')'); break;
                            case '\\': lit.append('\\'); break;
                            default:
                                if (esc >= '0' && esc <= '7') {
                                    int v = 0, k = 0;
                                    while (k < 3 && i < n && content.charAt(i) >= '0'
                                            && content.charAt(i) <= '7') {
                                        v = v * 8 + (content.charAt(i) - '0');
                                        i++; k++;
                                    }
                                    lit.append((char) v);
                                    continue;
                                }
                                lit.append(esc);
                        }
                        i++;
                        continue;
                    }
                    if (ch == '(') depth++;
                    if (ch == ')') {
                        depth--;
                        i++;
                        if (depth == 0) break;
                        lit.append(')');
                        continue;
                    }
                    lit.append(ch);
                    i++;
                }
                if (isShowOp(content, i)) sb.append(lit);
                continue;
            }
            if (c == '<') {
                if (i + 1 < n && content.charAt(i + 1) == '<') { i += 2; continue; }
                int e = content.indexOf('>', i);
                if (e < 0) break;
                String hex = content.substring(i + 1, e).replaceAll("[^0-9A-Fa-f]", "");
                i = e + 1;
                if (isShowOp(content, i)) sb.append(decodeHex(hex, cmap));
                continue;
            }
            if (c == 'T' && i + 1 < n) {
                char d = content.charAt(i + 1);
                if (d == '*') { sb.append('\n'); i += 2; continue; }
                if (d == 'd' || d == 'D') { sb.append('\n'); i += 2; continue; }
            }
            i++;
        }
        return sb.toString();
    }

    private static boolean isShowOp(String content, int i) {
        int n = content.length();
        int j = i;
        while (j < n && Character.isWhitespace(content.charAt(j))) j++;
        if (j + 1 < n) {
            String two = content.substring(j, Math.min(n, j + 2));
            if (two.equals("Tj") || two.equals("TJ") || two.equals("'\"") || two.equals("'")) return true;
            if (two.equals("' ") || two.equals("'\n")) return true;
        }
        return j < n && content.charAt(j) == '\'';
    }

    private static String decodeHex(String hex, Map<String, String> cmap) {
        if (hex.length() == 0) return "";
        if (hex.length() % 2 == 1) hex = hex + "0";
        int chunk = 4;
        if (!cmap.isEmpty()) {
            chunk = cmap.keySet().iterator().next().length();
            if (chunk <= 0) chunk = 4;
        }
        StringBuilder sb = new StringBuilder();
        if (cmap.isEmpty()) {
            for (int i = 0; i + 4 <= hex.length(); i += 4) {
                try {
                    sb.append((char) Integer.parseInt(hex.substring(i, i + 4), 16));
                } catch (Exception ignored) {}
            }
            return sb.toString();
        }
        for (int i = 0; i + chunk <= hex.length(); i += chunk) {
            String key = hex.substring(i, i + chunk).toUpperCase();
            String v = cmap.get(key);
            if (v != null) sb.append(v);
        }
        return sb.toString();
    }

    private static String hexToStr(String hex) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 4 <= hex.length(); i += 4) {
            try {
                sb.append((char) Integer.parseInt(hex.substring(i, i + 4), 16));
            } catch (Exception ignored) {}
        }
        return sb.toString();
    }
}
