package com.ds.harness;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 把用户选中的文件读成纯文本。
 *
 * 支持：txt / md / 代码 / csv / json、docx、xlsx、pptx、pdf。
 * PDF 采用自写提取器：逐对象解压 → 读取每个字体的 ToUnicode CMap（含 bfrange 数组） →
 * 在内容流里跟踪 Tf 切字体解码；全篇判定为乱码时返回空，由上层提示用户，
 * 而不是把乱码发给模型。扫描件（图片型 PDF）无文本层，读不出。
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
        return read(ctx, uri, MAX_CHARS);
    }

    /** maxChars：入库时的字符上限（文档库导入用比聊天附件更大的值） */
    static Result read(Context ctx, Uri uri, int maxChars) {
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
                if (text != null) text = finalizePdfText(text);
                if (text == null || text.trim().length() < 8) {
                    r.error = "这个 PDF 读不出文字（扫描件或字体缺少 Unicode 映射）。可先用 Word 另存为 txt 再上传";
                    return r;
                }
            } else if (isZip) {
                ZipR zip = readOffice(cr, uri);
                if (zip == null) { r.error = "Office 文件读取失败"; return r; }
                if (zip.docx != null) {
                    r.kind = "docx";
                    text = docxText(zip.docx);
                } else if (!zip.sheetFiles.isEmpty()) {
                    r.kind = "xlsx";
                    text = xlsxText(zip);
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
        if (maxChars <= 0) maxChars = MAX_CHARS;
        if (text.length() > maxChars) {
            r.text = text.substring(0, maxChars);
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
        String workbook;
        String wbRels;
        String styles;
        final TreeMap<String, String> sheetFiles = new TreeMap<String, String>();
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
                        || "xl/workbook.xml".equals(name)
                        || "xl/styles.xml".equals(name)
                        || "xl/_rels/workbook.xml.rels".equals(name)
                        || (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml"))
                        || (name.startsWith("ppt/slides/slide") && name.endsWith(".xml"));
                if (!want) { zis.closeEntry(); continue; }

                String xml = readEntry(zis, MAX_ZIP_ENTRY);
                total += xml.length();
                if ("word/document.xml".equals(name)) {
                    out.docx = xml;
                } else if ("xl/sharedStrings.xml".equals(name)) {
                    out.shared = xml;
                } else if ("xl/workbook.xml".equals(name)) {
                    out.workbook = xml;
                } else if ("xl/_rels/workbook.xml.rels".equals(name)) {
                    out.wbRels = xml;
                } else if ("xl/styles.xml".equals(name)) {
                    out.styles = xml;
                } else if (name.startsWith("xl/worksheets/")) {
                    if (out.sheetFiles.size() < 8) out.sheetFiles.put(name, xml);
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
        StringBuilder out = new StringBuilder();
        Matcher m = Pattern.compile("<w:(p|tbl)[ >].*?</w:\\1>", Pattern.DOTALL).matcher(xml);
        int guard = 0;
        while (m.find() && guard++ < 20000) {
            if ("tbl".equals(m.group(1))) {
                out.append(docxTable(m.group())).append('\n');
            } else {
                String line = docxPara(m.group());
                if (line.length() > 0) out.append(line).append('\n');
            }
            if (out.length() > 50000) break;
        }
        if (out.length() == 0) {
            String s = xml.replaceAll("(?i)<w:tab[^>]*/>", "\t")
                    .replaceAll("(?i)<w:br[^>]*/>", "\n")
                    .replace("</w:p>", "\n")
                    .replaceAll("<[^>]+>", "");
            return unescapeXml(s);
        }
        return out.toString();
    }

    /** 段落：识别 HeadingN / Title / 项目符号，只取 w:t 文本 */
    private static String docxPara(String seg) {
        String style = "";
        Matcher st = Pattern.compile("<w:pStyle[^>]*w:val=\"([^\"]+)\"").matcher(seg);
        if (st.find()) style = st.group(1);
        boolean list = seg.contains("<w:numPr");
        String body = seg.replaceAll("(?i)<w:tab[^>]*/>", "\t")
                .replaceAll("(?i)<w:br[^>]*/>", "\n");
        StringBuilder sb = new StringBuilder();
        Matcher tm = Pattern.compile("<w:t(?: [^>]*)?>(.*?)</w:t>", Pattern.DOTALL).matcher(body);
        while (tm.find()) sb.append(unescapeXml(tm.group(1)));
        String text = sb.toString().trim();
        if (text.length() == 0) return "";
        if (style.startsWith("Heading")) {
            int lv = 1;
            try { lv = Integer.parseInt(style.replaceAll("[^0-9]", "")); } catch (Exception ignored) { }
            StringBuilder h = new StringBuilder();
            for (int i = 0; i < Math.min(6, Math.max(1, lv)); i++) h.append('#');
            return h + " " + text;
        }
        if (style.startsWith("Title")) return "# " + text;
        if (list) return "- " + text;
        return text;
    }

    /** 表格：转成 Markdown 管道表，合并单元格标注（合并） */
    private static String docxTable(String seg) {
        StringBuilder out = new StringBuilder();
        Matcher rm = Pattern.compile("<w:tr[ >].*?</w:tr>", Pattern.DOTALL).matcher(seg);
        int rows = 0;
        while (rm.find() && rows++ < 200) {
            StringBuilder line = new StringBuilder("|");
            Matcher cm = Pattern.compile("<w:tc[ >].*?</w:tc>", Pattern.DOTALL).matcher(rm.group());
            int cols = 0;
            while (cm.find() && cols++ < 30) {
                String cell = cm.group();
                boolean span = cell.contains("<w:gridSpan") || cell.contains("<w:vMerge");
                StringBuilder sb = new StringBuilder();
                Matcher tm = Pattern.compile("<w:t(?: [^>]*)?>(.*?)</w:t>", Pattern.DOTALL).matcher(cell);
                while (tm.find()) sb.append(unescapeXml(tm.group(1)));
                String v = sb.toString().replace("\n", " ").trim();
                if (span) v += "（合并）";
                line.append(' ').append(v).append(" |");
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    private static String xlsxText(ZipR zip) {
        List<String> shared = new ArrayList<String>();
        if (zip.shared != null) {
            Matcher si = Pattern.compile("<si[ >].*?</si>", Pattern.DOTALL).matcher(zip.shared);
            while (si.find()) {
                StringBuilder sb = new StringBuilder();
                Matcher t = Pattern.compile("<t[^>]*>(.*?)</t>", Pattern.DOTALL).matcher(si.group());
                while (t.find()) sb.append(unescapeXml(t.group(1)));
                shared.add(sb.toString());
            }
        }

        // 日期/时间样式（F-18）：cellXfs 里 numFmtId 指向日期格式的索引
        Set<Integer> dateStyles = dateStyles(zip.styles);

        // rId -> xl/worksheets/xxx.xml
        Map<String, String> ridTarget = new HashMap<String, String>();
        if (zip.wbRels != null) {
            Matcher r = Pattern.compile("<Relationship[^>]*>").matcher(zip.wbRels);
            while (r.find()) {
                String tag = r.group();
                String id = attr(tag, "Id");
                String tgt = attr(tag, "Target");
                if (id == null || tgt == null) continue;
                tgt = tgt.replace('\\', '/');
                String path = tgt.startsWith("/") ? tgt.substring(1)
                        : (tgt.startsWith("xl/") ? tgt : "xl/" + tgt);
                ridTarget.put(id, path);
            }
        }
        // 工作簿里的表顺序与名字
        List<String[]> order = new ArrayList<String[]>();
        if (zip.workbook != null) {
            Matcher s = Pattern.compile("<sheet[^>]*>").matcher(zip.workbook);
            while (s.find()) {
                String tag = s.group();
                String nm = attr(tag, "name");
                String rid = attr(tag, "r:id");
                if (rid == null) rid = attr(tag, "id");
                String path = rid == null ? null : ridTarget.get(rid);
                if (path != null && zip.sheetFiles.containsKey(path)) {
                    order.add(new String[]{nm == null ? "Sheet" : unescapeXml(nm), path});
                }
            }
        }
        if (order.isEmpty()) {
            int i = 0;
            for (String k : zip.sheetFiles.keySet()) {
                order.add(new String[]{"工作表" + (++i), k});
            }
        }

        StringBuilder out = new StringBuilder();
        Pattern rowP = Pattern.compile("<row[^>]*>(.*?)</row>", Pattern.DOTALL);
        Pattern cellP = Pattern.compile("<c([^>]*)>(.*?)</c>", Pattern.DOTALL);
        Pattern vP = Pattern.compile("<v[^>]*>(.*?)</v>", Pattern.DOTALL);
        Pattern isP = Pattern.compile("<is[^>]*>(.*?)</is>", Pattern.DOTALL);

        for (String[] sh : order) {
            String xml = zip.sheetFiles.get(sh[1]);
            if (xml == null) continue;
            int merged = 0;
            Matcher mg = Pattern.compile("<mergeCell ").matcher(xml);
            while (mg.find()) merged++;
            out.append("## 工作表：").append(sh[0])
                    .append(merged > 0 ? "（合并单元格 " + merged + " 处）" : "")
                    .append('\n');
            Matcher rm = rowP.matcher(xml);
            int rows = 0;
            while (rm.find() && rows < 800) {
                rows++;
                TreeMap<Integer, String> cells = new TreeMap<Integer, String>();
                Matcher cm = cellP.matcher(rm.group(1));
                while (cm.find()) {
                    String attrs = cm.group(1);
                    String inner = cm.group(2);
                    String ref = attr(attrs, "r");
                    int col = ref == null ? cells.size() + 1 : colIndex(ref);
                    int styleIdx = -1;
                    String sAttr = attr(attrs, "s");
                    if (sAttr != null) {
                        try { styleIdx = Integer.parseInt(sAttr.trim()); } catch (Exception ignored) {}
                    }
                    String val = "";
                    if (inner.replaceAll("\\s", "").length() > 0) {
                        boolean isStr = attrs.contains("t=\"s\"") || attrs.contains("t='s'");
                        boolean inline = attrs.contains("t=\"inlineStr\"") || attrs.contains("t='inlineStr'");
                        if (isStr) {
                            Matcher vm = vP.matcher(inner);
                            if (vm.find()) {
                                try {
                                    int idx = (int) Double.parseDouble(vm.group(1).trim());
                                    if (idx >= 0 && idx < shared.size()) val = shared.get(idx);
                                } catch (Exception ignored) { }
                            }
                        } else if (inline) {
                            Matcher ism = isP.matcher(inner);
                            if (ism.find()) {
                                Matcher t = Pattern.compile("<t[^>]*>(.*?)</t>", Pattern.DOTALL)
                                        .matcher(ism.group(1));
                                while (t.find()) val += unescapeXml(t.group(1));
                            }
                        } else {
                            Matcher vm = vP.matcher(inner);
                            if (vm.find()) val = unescapeXml(vm.group(1));
                            else if (inner.contains("<f")) val = "[公式]";
                        }
                    }
                    val = val.replace("\n", " ").trim();
                    // 45292 → 2024-01-01（只看带日期样式的数字单元格）
                    if (val.length() > 0 && val.matches("-?\\d+(?:\\.\\d+)?")
                            && dateStyles.contains(Integer.valueOf(styleIdx))) {
                        try { val = fmtExcelDate(Double.parseDouble(val)); } catch (Exception ignored) {}
                    }
                    if (val.length() > 0) cells.put(col, val);
                }
                if (!cells.isEmpty()) {
                    StringBuilder line = new StringBuilder();
                    int last = cells.lastKey();
                    for (int c = 1; c <= Math.min(last, 60); c++) {
                        if (c > 1) line.append('\t');
                        String v = cells.get(c);
                        line.append(v == null ? "" : v);
                    }
                    out.append(line).append('\n');
                }
                if (out.length() > 50000) break;
            }
            out.append('\n');
            if (out.length() > 50000) break;
        }
        return out.toString();
    }

    /** 从 styles.xml 里挑出“日期/时间”样式索引 */
    private static Set<Integer> dateStyles(String stylesXml) {
        Set<Integer> out = new HashSet<Integer>();
        if (stylesXml == null || stylesXml.length() == 0) return out;
        Map<Integer, Boolean> custom = new HashMap<Integer, Boolean>();
        try {
            Matcher nf = Pattern.compile("<numFmt[^>]*numFmtId=\"(\\d+)\"[^>]*formatCode=\"([^\"]*)\"")
                    .matcher(stylesXml);
            while (nf.find()) {
                try {
                    custom.put(Integer.parseInt(nf.group(1)),
                            Boolean.valueOf(isDateFormatCode(unescapeXml(nf.group(2)))));
                } catch (Exception ignored) {
                }
            }
            Matcher cx = Pattern.compile("<cellXfs[^>]*>(.*?)</cellXfs>", Pattern.DOTALL).matcher(stylesXml);
            if (!cx.find()) return out;
            Matcher xf = Pattern.compile("<xf\\b[^>]*>").matcher(cx.group(1));
            int idx = 0;
            while (xf.find()) {
                int id = -1;
                Matcher mid = Pattern.compile("numFmtId=\"(\\d+)\"").matcher(xf.group());
                if (mid.find()) {
                    try { id = Integer.parseInt(mid.group(1)); } catch (Exception ignored) {}
                }
                Boolean c = custom.get(Integer.valueOf(id));
                boolean date = c != null ? c.booleanValue() : isBuiltinDateFmt(id);
                if (date) out.add(Integer.valueOf(idx));
                idx++;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static boolean isBuiltinDateFmt(int id) {
        return (id >= 14 && id <= 22) || (id >= 27 && id <= 36) || (id >= 45 && id <= 47);
    }

    /** 自定义格式串里出现 y/m/d/h/s（去掉引号与方括号内容）就算日期 */
    private static boolean isDateFormatCode(String code) {
        if (code == null) return false;
        String s = code.replaceAll("\"[^\"]*\"", "").replaceAll("\\[[^\\]]*\\]", "");
        s = s.toLowerCase(Locale.ROOT);
        return s.matches(".*[ymdhs].*");
    }

    /** Excel 日期序列号 → yyyy-MM-dd（带时间时 yyyy-MM-dd HH:mm） */
    private static String fmtExcelDate(double serial) {
        long days = (long) Math.floor(serial);
        double frac = serial - days;
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.clear();
        cal.set(1899, Calendar.DECEMBER, 30, 0, 0, 0);
        cal.add(Calendar.DAY_OF_MONTH, (int) days);
        long ms = cal.getTimeInMillis() + Math.round(frac * 86400000.0);
        SimpleDateFormat f = new SimpleDateFormat(frac > 1e-6 ? "yyyy-MM-dd HH:mm" : "yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    private static int colIndex(String ref) {
        int n = 0;
        for (int i = 0; i < ref.length(); i++) {
            char c = Character.toUpperCase(ref.charAt(i));
            if (c >= 'A' && c <= 'Z') n = n * 26 + (c - 'A' + 1);
            else break;
        }
        return n <= 0 ? 1 : n;
    }

    private static String attr(String tag, String name) {
        Matcher m = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*\"([^\"]*)\"").matcher(tag);
        return m.find() ? m.group(1) : null;
    }

    private static String pptxText(TreeMap<Integer, String> slides) {
        StringBuilder out = new StringBuilder();
        int n = 0;
        for (Map.Entry<Integer, String> e : slides.entrySet()) {
            n++;
            String xml = e.getValue();
            String title = slideTitle(xml);
            out.append("## 第 ").append(n).append(" 页")
                    .append(title.length() > 0 ? "：" + title : "").append('\n');
            Matcher tb = Pattern.compile("<a:tbl>.*?</a:tbl>", Pattern.DOTALL).matcher(xml);
            int tc = 0;
            while (tb.find() && tc++ < 6) out.append(pptxTable(tb.group())).append('\n');
            String noTbl = xml.replaceAll("(?s)<a:tbl>.*?</a:tbl>", " ");
            Matcher pm = Pattern.compile("<a:p[ >].*?</a:p>", Pattern.DOTALL).matcher(noTbl);
            boolean titleSkipped = title.length() == 0;
            while (pm.find()) {
                StringBuilder line = new StringBuilder();
                Matcher tm = Pattern.compile("<a:t(?: [^>]*)?>(.*?)</a:t>", Pattern.DOTALL).matcher(pm.group());
                while (tm.find()) line.append(unescapeXml(tm.group(1)));
                String v = line.toString().trim();
                if (v.length() == 0) continue;
                if (!titleSkipped && v.equals(title)) { titleSkipped = true; continue; }
                out.append(v).append('\n');
            }
            out.append('\n');
            if (out.length() > 50000) break;
        }
        return out.toString();
    }

    private static String slideTitle(String xml) {
        Matcher sp = Pattern.compile("<p:sp>.*?</p:sp>", Pattern.DOTALL).matcher(xml);
        while (sp.find()) {
            String seg = sp.group();
            if (seg.contains("type=\"title\"") || seg.contains("type=\"ctrTitle\"")) {
                StringBuilder sb = new StringBuilder();
                Matcher t = Pattern.compile("<a:t(?: [^>]*)?>(.*?)</a:t>", Pattern.DOTALL).matcher(seg);
                while (t.find()) sb.append(unescapeXml(t.group(1)));
                String v = sb.toString().trim().replace("\n", " ");
                if (v.length() > 0) return v.length() > 40 ? v.substring(0, 40) : v;
            }
        }
        return "";
    }

    private static String pptxTable(String seg) {
        StringBuilder out = new StringBuilder();
        Matcher rm = Pattern.compile("<a:tr[ >].*?</a:tr>", Pattern.DOTALL).matcher(seg);
        int rows = 0;
        while (rm.find() && rows++ < 100) {
            StringBuilder line = new StringBuilder("|");
            Matcher cm = Pattern.compile("<a:tc[ >].*?</a:tc>", Pattern.DOTALL).matcher(rm.group());
            int cols = 0;
            while (cm.find() && cols++ < 20) {
                StringBuilder sb = new StringBuilder();
                Matcher tm = Pattern.compile("<a:t(?: [^>]*)?>(.*?)</a:t>", Pattern.DOTALL).matcher(cm.group());
                while (tm.find()) sb.append(unescapeXml(tm.group(1)));
                line.append(' ').append(sb.toString().replace("\n", " ").trim()).append(" |");
            }
            out.append(line).append('\n');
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

    /* ================= PDF（提取文本层，支持 ToUnicode / Identity-H） ================= */

    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");

    private static final class PdfFont {
        final Map<String, String> cmap = new HashMap<>();
        int chunk = 1;          // 1 或 2 字节编码
        boolean mapped = false; // 是否有可用的 ToUnicode 映射
    }

    private static String pdfText(byte[] data) {
        String raw = new String(data, LATIN1);

        // 1. 扫出所有 "N G obj ... endobj"
        Map<Integer, String> objs = new HashMap<>();
        Matcher mo = Pattern.compile("(\\d+)\\s+\\d+\\s+obj\\b").matcher(raw);
        int guard = 0;
        while (mo.find() && guard++ < 4000) {
            int num;
            try {
                num = Integer.parseInt(mo.group(1));
            } catch (Exception e) {
                continue;
            }
            int end = raw.indexOf("endobj", mo.end());
            if (end < 0) end = Math.min(raw.length(), mo.end() + 300000);
            objs.put(num, raw.substring(mo.end(), end));
        }

        // 2/3. 字体表（ToUnicode 映射 + 资源名字映射），与 pdfPages 共用
        Fonts fonts = buildFonts(raw, objs);
        Map<String, PdfFont> named = fonts.named;
        PdfFont merged = fonts.merged;

        // 4. 逐个内容流提取文字
        StringBuilder out = new StringBuilder();
        int pages = 0;
        for (Map.Entry<Integer, String> e : objs.entrySet()) {
            if (out.length() > 200000 || pages > 300) break;
            String body = e.getValue();
            if (body == null) continue;
            if (body.contains("/Subtype") && body.contains("/Image")) continue;
            String content = streamOf(body);
            if (content == null || content.indexOf("BT") < 0) continue;
            if (content.indexOf("Tj") < 0 && content.indexOf("TJ") < 0) continue;
            String txt = cleanPdfText(extractOps(content, named, merged));
            if (txt.length() > 0) {
                out.append(txt.trim()).append("\n\n");
                pages++;
            }
        }
        return out.toString();
    }

    /* ---------------- 字体表（pdfText / pdfPages 共用） ---------------- */

    private static final class Fonts {
        Map<String, PdfFont> named = new HashMap<String, PdfFont>();
        PdfFont merged = new PdfFont();
    }

    private static Fonts buildFonts(String raw, Map<Integer, String> objs) {
        Map<Integer, PdfFont> fonts = new HashMap<Integer, PdfFont>();
        Pattern typeFont = Pattern.compile("/Type\\s*/Font\\b");
        Pattern toUni = Pattern.compile("/ToUnicode\\s+(\\d+)\\s+\\d+\\s+R");
        for (Map.Entry<Integer, String> e : objs.entrySet()) {
            String body = e.getValue();
            if (body == null || !typeFont.matcher(body).find()) continue;
            PdfFont f = new PdfFont();
            Matcher mc = toUni.matcher(body);
            if (mc.find()) {
                try {
                    String cm = streamOf(objs.get(Integer.parseInt(mc.group(1))));
                    if (cm != null) {
                        parseCMap(cm, f.cmap);
                        f.mapped = !f.cmap.isEmpty();
                    }
                } catch (Exception ignored) {
                }
            }
            boolean oneByte = true;
            for (String k : f.cmap.keySet()) {
                if (k.length() > 2) {
                    oneByte = false;
                    break;
                }
            }
            f.chunk = f.mapped ? (oneByte ? 1 : 2) : (body.contains("/Identity") ? 2 : 1);
            fonts.put(e.getKey(), f);
        }

        Fonts out = new Fonts();
        Matcher mf = Pattern.compile("/Font\\s*<<(.*?)>>", Pattern.DOTALL).matcher(raw);
        while (mf.find()) {
            Matcher mp = Pattern.compile("/([A-Za-z0-9#_.+-]+)\\s+(\\d+)\\s+\\d+\\s+R")
                    .matcher(mf.group(1));
            while (mp.find()) {
                try {
                    PdfFont f = fonts.get(Integer.parseInt(mp.group(2)));
                    if (f != null) out.named.put(mp.group(1), f);
                } catch (Exception ignored) {
                }
            }
        }
        for (PdfFont f : fonts.values()) out.merged.cmap.putAll(f.cmap);
        out.merged.mapped = !out.merged.cmap.isEmpty();
        boolean one = true;
        for (String k : out.merged.cmap.keySet()) {
            if (k.length() > 2) {
                one = false;
                break;
            }
        }
        out.merged.chunk = one ? 1 : 2;
        return out;
    }

    /* ---------------- 按页面树顺序逐页提取（文档库用） ---------------- */

    /**
     * 返回每一页的文字（页序 = /Pages 的 /Kids 顺序）。
     * 页面可能是空串（扫描页），调用方应改用页面图。
     * 解析不出页面树时，退回 pdfText() 的结果作为单页。
     */
    static List<String> pdfPages(byte[] data) {
        List<String> out = new ArrayList<String>();
        if (data == null || data.length == 0) return out;
        String raw = new String(data, LATIN1);
        Map<Integer, String> objs = new HashMap<Integer, String>();
        Matcher mo = Pattern.compile("(\\d+)\\s+\\d+\\s+obj\\b").matcher(raw);
        int guard = 0;
        while (mo.find() && guard++ < 4000) {
            int num;
            try {
                num = Integer.parseInt(mo.group(1));
            } catch (Exception e) {
                continue;
            }
            int end = raw.indexOf("endobj", mo.end());
            if (end < 0) end = Math.min(raw.length(), mo.end() + 300000);
            objs.put(num, raw.substring(mo.end(), end));
        }
        Fonts fonts = buildFonts(raw, objs);
        List<Integer> order = pageOrder(objs);
        for (Integer num : order) {
            String body = objs.get(num);
            if (body == null) { out.add(""); continue; }
            StringBuilder page = new StringBuilder();
            List<Integer> contents = contentRefs(body);
            if (contents.isEmpty()) {
                String s = streamOf(body);
                if (s != null && s.indexOf("BT") >= 0) {
                    page.append(cleanPdfText(extractOps(s, fonts.named, fonts.merged)));
                }
            } else {
                for (Integer cn : contents) {
                    String s = streamOf(objs.get(cn));
                    if (s == null || s.indexOf("BT") < 0) continue;
                    page.append(cleanPdfText(extractOps(s, fonts.named, fonts.merged)));
                }
            }
            out.add(page.toString().trim());
        }
        if (out.isEmpty()) {
            String t = pdfText(data);
            out.add(t == null ? "" : t.trim());
        }
        return out;
    }

    private static boolean isPageObj(String body) {
        return Pattern.compile("/Type\\s*/Page(?!s)").matcher(body).find();
    }

    private static List<Integer> pageOrder(Map<Integer, String> objs) {
        List<Integer> out = new ArrayList<Integer>();
        int root = -1;
        for (Map.Entry<Integer, String> e : objs.entrySet()) {
            String b = e.getValue();
            if (b == null) continue;
            if (Pattern.compile("/Type\\s*/Pages\\b").matcher(b).find() && !b.contains("/Parent")) {
                root = e.getKey();
                break;
            }
        }
        if (root < 0) {
            for (Map.Entry<Integer, String> e : objs.entrySet()) {
                String b = e.getValue();
                if (b != null && Pattern.compile("/Type\\s*/Pages\\b").matcher(b).find()) {
                    root = e.getKey();
                    break;
                }
            }
        }
        if (root >= 0) walkPages(objs, root, out, new HashSet<Integer>(), 0);
        if (out.isEmpty()) {
            TreeMap<Integer, Integer> nums = new TreeMap<Integer, Integer>();
            for (Map.Entry<Integer, String> e : objs.entrySet()) {
                String b = e.getValue();
                if (b != null && isPageObj(b)) nums.put(e.getKey(), e.getKey());
            }
            out.addAll(nums.values());
        }
        return out;
    }

    private static void walkPages(Map<Integer, String> objs, int num, List<Integer> out,
                                  Set<Integer> seen, int depth) {
        if (depth > 12 || !seen.add(Integer.valueOf(num))) return;
        String body = objs.get(num);
        if (body == null) return;
        if (isPageObj(body)) { out.add(Integer.valueOf(num)); return; }
        Matcher k = Pattern.compile("/Kids\\s*\\[(.*?)\\]", Pattern.DOTALL).matcher(body);
        if (!k.find()) return;
        Matcher r = Pattern.compile("(\\d+)\\s+\\d+\\s+R").matcher(k.group(1));
        while (r.find()) {
            try {
                walkPages(objs, Integer.parseInt(r.group(1)), out, seen, depth + 1);
            } catch (Exception ignored) {
            }
        }
    }

    private static List<Integer> contentRefs(String body) {
        List<Integer> out = new ArrayList<Integer>();
        Matcher m = Pattern.compile("/Contents\\s*(\\[(.*?)\\]|(\\d+)\\s+\\d+\\s+R)", Pattern.DOTALL)
                .matcher(body);
        if (!m.find()) return out;
        if (m.group(2) != null) {
            Matcher r = Pattern.compile("(\\d+)\\s+\\d+\\s+R").matcher(m.group(2));
            while (r.find()) {
                try { out.add(Integer.valueOf(Integer.parseInt(r.group(1)))); }
                catch (Exception ignored) { }
            }
        } else if (m.group(3) != null) {
            try { out.add(Integer.valueOf(Integer.parseInt(m.group(3)))); }
            catch (Exception ignored) { }
        }
        return out;
    }

    /** 取对象里的 stream 内容（FlateDecode 解压，失败则按原样返回） */
    private static String streamOf(String body) {
        if (body == null) return null;
        int s = body.indexOf("stream");
        if (s < 0) return null;
        int b = s + 6;
        if (b < body.length() && body.charAt(b) == '\r') b++;
        if (b < body.length() && body.charAt(b) == '\n') b++;
        int e = body.indexOf("endstream", b);
        if (e < 0) return null;
        byte[] seg = body.substring(b, e).getBytes(LATIN1);
        String t = inflateToString(seg);
        if (t == null) t = new String(seg, LATIN1);
        return t;
    }

    private static String inflateToString(byte[] src) {
        if (src.length < 4) return null;
        byte[] out = inflate(src, false);
        if (out == null || out.length == 0) out = inflate(src, true);
        if (out == null || out.length == 0) return null;
        if (out.length > 8 * 1024 * 1024) {
            byte[] cut = new byte[8 * 1024 * 1024];
            System.arraycopy(out, 0, cut, 0, cut.length);
            out = cut;
        }
        return new String(out, LATIN1);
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
                if (bos.size() > 8 * 1024 * 1024) break;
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
            String seg = m.group(1);
            // <lo> <hi> <dst>
            Matcher p = Pattern.compile(
                    "<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>").matcher(seg);
            while (p.find()) {
                try {
                    int lo = Integer.parseInt(p.group(1), 16);
                    int hi = Integer.parseInt(p.group(2), 16);
                    int dst = Integer.parseInt(p.group(3), 16);
                    if (hi < lo || hi - lo > 1024) continue;
                    int len = p.group(1).length();
                    for (int c = lo; c <= hi; c++) {
                        map.put(padHex(c, len).toUpperCase(),
                                new String(Character.toChars(Math.min(0x10FFFF, dst + (c - lo)))));
                    }
                } catch (Exception ignored) {
                }
            }
            // <lo> <hi> [ <d1> <d2> ... ]
            Matcher pa = Pattern.compile(
                    "<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*\\[(.*?)\\]", Pattern.DOTALL)
                    .matcher(seg);
            while (pa.find()) {
                try {
                    int lo = Integer.parseInt(pa.group(1), 16);
                    int len = pa.group(1).length();
                    Matcher pd = Pattern.compile("<([0-9A-Fa-f]+)>").matcher(pa.group(3));
                    int c = lo;
                    while (pd.find()) {
                        map.put(padHex(c, len).toUpperCase(), hexToStr(pd.group(1)));
                        c++;
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String padHex(int v, int len) {
        String h = Integer.toHexString(v).toUpperCase();
        while (h.length() < len) h = "0" + h;
        return h;
    }

    private static boolean isDelim(char c) {
        return c == '(' || c == ')' || c == '<' || c == '>' || c == '[' || c == ']'
                || c == '{' || c == '}' || c == '/' || c == '%'
                || Character.isWhitespace(c);
    }

    private static String extractOps(String content, Map<String, PdfFont> named, PdfFont fallback) {
        StringBuilder sb = new StringBuilder();
        PdfFont cur = fallback;
        int i = 0;
        int n = content.length();
        int inArray = 0;
        while (i < n && sb.length() < 300000) {
            char c = content.charAt(i);
            if (c == '/') {
                int j = i + 1;
                while (j < n && !isDelim(content.charAt(j))) j++;
                String name = content.substring(i + 1, j);
                int k = j;
                while (k < n && Character.isWhitespace(content.charAt(k))) k++;
                int numEnd = k;
                while (k < n && (Character.isDigit(content.charAt(k)) || content.charAt(k) == '.'
                        || content.charAt(k) == '-' || content.charAt(k) == '+')) k++;
                if (k > numEnd) {
                    int k2 = k;
                    while (k2 < n && Character.isWhitespace(content.charAt(k2))) k2++;
                    if (k2 + 1 < n && content.charAt(k2) == 'T' && content.charAt(k2 + 1) == 'f') {
                        PdfFont f = named.get(name);
                        if (f != null) cur = f;
                        i = k2 + 2;
                        continue;
                    }
                }
                i = j;
                continue;
            }
            if (c == '[') {
                inArray++;
                i++;
                continue;
            }
            if (c == ']') {
                if (inArray > 0) inArray--;
                i++;
                continue;
            }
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
                                        i++;
                                        k++;
                                    }
                                    lit.append((char) v);
                                    continue;
                                }
                                lit.append(esc);
                        }
                        i++;
                        continue;
                    }
                    if (ch == '(') {
                        depth++;
                    }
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
                if (inArray > 0 || isShowOp(content, i)) {
                    sb.append(decodeBytes(lit.toString(), cur));
                }
                continue;
            }
            if (c == '<') {
                if (i + 1 < n && content.charAt(i + 1) == '<') {
                    i += 2;
                    continue;
                }
                int e = content.indexOf('>', i);
                if (e < 0) break;
                String hex = content.substring(i + 1, e).replaceAll("[^0-9A-Fa-f]", "");
                i = e + 1;
                if (inArray > 0 || isShowOp(content, i)) sb.append(decodeHex(hex, cur));
                continue;
            }
            if (c == 'T' && i + 1 < n) {
                char d = content.charAt(i + 1);
                if (d == '*') {
                    sb.append('\n');
                    i += 2;
                    continue;
                }
            }
            // TJ 里的较大负调整通常代表词间距
            if (inArray > 0 && (c == '-' || Character.isDigit(c))) {
                int k = i;
                if (c == '-') k++;
                int digits = 0;
                while (k < n && Character.isDigit(content.charAt(k))) {
                    k++;
                    digits++;
                }
                if (digits > 0) {
                    try {
                        int v = Integer.parseInt(content.substring(i, k));
                        if (v <= -120) sb.append(' ');
                    } catch (Exception ignored) {
                    }
                    i = k;
                    continue;
                }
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

    /** 字面量字符串：每个字符就是一个字节 */
    private static String decodeBytes(String s, PdfFont f) {
        if (s == null || s.length() == 0) return "";
        if (f == null || !f.mapped) return s;
        StringBuilder sb = new StringBuilder();
        int chunk = f.chunk <= 0 ? 1 : f.chunk;
        if (chunk == 1) {
            for (int i = 0; i < s.length(); i++) {
                String v = f.cmap.get(padHex(s.charAt(i) & 0xFF, 2));
                if (v != null) sb.append(v);
            }
        } else {
            for (int i = 0; i + 1 < s.length(); i += 2) {
                int code = ((s.charAt(i) & 0xFF) << 8) | (s.charAt(i + 1) & 0xFF);
                String v = f.cmap.get(padHex(code, 4));
                if (v != null) sb.append(v);
            }
        }
        return sb.toString();
    }

    private static String decodeHex(String hex, PdfFont f) {
        if (hex == null || hex.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        if (f == null || !f.mapped) {
            if (hex.length() % 4 == 0) {
                for (int i = 0; i + 4 <= hex.length(); i += 4) {
                    try {
                        sb.append((char) Integer.parseInt(hex.substring(i, i + 4), 16));
                    } catch (Exception ignored) {
                    }
                }
            } else {
                for (int i = 0; i + 2 <= hex.length(); i += 2) {
                    try {
                        sb.append((char) Integer.parseInt(hex.substring(i, i + 2), 16));
                    } catch (Exception ignored) {
                    }
                }
            }
            return sb.toString();
        }
        int chunk = f.chunk <= 0 ? 1 : f.chunk;
        int step = chunk * 2;
        for (int i = 0; i + step <= hex.length(); i += step) {
            String v = f.cmap.get(hex.substring(i, i + step).toUpperCase());
            if (v != null) sb.append(v);
        }
        return sb.toString();
    }

    /** 丢掉乱码字符；可读字符太少时判定解码失败，返回空串（避免把乱码发给模型） */
    private static String cleanPdfText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        int good = 0, bad = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\n' || ch == '\t') {
                sb.append(ch);
                continue;
            }
            if (ch < 32) {
                bad++;
                continue;
            }
            boolean printable = (ch >= 0x20 && ch <= 0x7E)
                    || (ch >= 0x4E00 && ch <= 0x9FFF)
                    || (ch >= 0x3000 && ch <= 0x303F)
                    || (ch >= 0xFF00 && ch <= 0xFFEF)
                    || Character.isLetterOrDigit(ch);
            if (printable) {
                sb.append(ch);
                good++;
            } else {
                bad++;
            }
        }
        if (good < 10 || good < bad) return "";
        return sb.toString();
    }

    /**
     * 整篇判定：全篇都是“看似字符实为乱码”时，直接当读不出处理（避免把乱码发给模型）。
     */
    private static String finalizePdfText(String text) {
        if (text == null) return "";
        return looksLikeGarbage(text) ? "" : text;
    }

    /**
     * 判断“看起来像字但其实是乱码”的文本：
     * 大量重音字母、同一字符连续重复（态态态 / UUUU）、二元组多样性极低。
     */
    private static boolean looksLikeGarbage(String s) {
        if (s == null || s.length() < 20) return false;
        int n = Math.min(s.length(), 8000);
        int suspicious = 0;
        for (int i = 0; i < n; i++) {
            char ch = s.charAt(i);
            if ((ch >= 0x80 && ch <= 0x2FF) || ch == 0xFFFD) suspicious++;
        }
        if (suspicious * 100 / n > 12) return true;

        int run = 1, repeatRuns = 0;
        for (int i = 1; i < n; i++) {
            char ch = s.charAt(i);
            if (ch == s.charAt(i - 1) && ch != '\n') {
                run++;
                if (run == 3) repeatRuns++;
            } else {
                run = 1;
            }
        }
        if (repeatRuns * 100 / n > 6) return true;

        HashSet<String> uniq = new HashSet<>();
        int total = 0;
        for (int i = 0; i + 1 < n; i++) {
            char a = s.charAt(i), b = s.charAt(i + 1);
            if (a == '\n' || b == '\n' || a == ' ' || b == ' ') continue;
            uniq.add(new String(new char[] { a, b }));
            total++;
            if (total >= 5000) break;
        }
        return total > 200 && uniq.size() * 100 / total < 26;
    }

    private static String hexToStr(String hex) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 4 <= hex.length(); i += 4) {
            try {
                sb.append((char) Integer.parseInt(hex.substring(i, i + 4), 16));
            } catch (Exception ignored) {
            }
        }
        return sb.toString();
    }
}
