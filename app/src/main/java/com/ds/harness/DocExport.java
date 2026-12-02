package com.ds.harness;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 把结构化文档导出成 .docx（只导出，不回写原件）。
 *
 * 不依赖任何第三方库：手写 OOXML 的最小包
 *   [Content_Types].xml / _rels/.rels / word/document.xml /
 *   word/styles.xml / word/_rels/document.xml.rels / docProps/core.xml
 *
 * 支持：Heading1–3、正文段落、Markdown 管道表 → 真正的 Word 表格（首行加粗）。
 * 纯 java.*，可用 tools/DocExportCheck.java 在桌面生成样本再用 python-docx 校验。
 */
public final class DocExport {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private DocExport() {}

    /** 一个导出块：heading != null 时输出标题；否则输出 text（可含段落与管道表） */
    public static final class Block {
        public String heading;
        public int level = 1;
        public String text = "";

        public Block() {}

        public static Block head(int level, String title) {
            Block b = new Block();
            b.level = Math.max(1, Math.min(3, level));
            b.heading = title == null ? "" : title;
            return b;
        }

        public static Block body(String text) {
            Block b = new Block();
            b.text = text == null ? "" : text;
            return b;
        }
    }

    public static byte[] build(String title, List<Block> blocks) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
        ZipOutputStream zos = new ZipOutputStream(bos);
        zos.setLevel(9);
        put(zos, "[Content_Types].xml", contentTypes());
        put(zos, "_rels/.rels", rootRels());
        put(zos, "docProps/core.xml", core(title));
        put(zos, "word/_rels/document.xml.rels", docRels());
        put(zos, "word/styles.xml", styles());
        put(zos, "word/document.xml", document(blocks));
        zos.finish();
        zos.close();
        return bos.toByteArray();
    }

    private static void put(ZipOutputStream zos, String name, String xml) throws IOException {
        ZipEntry e = new ZipEntry(name);
        e.setTime(System.currentTimeMillis());
        zos.putNextEntry(e);
        zos.write(xml.getBytes(UTF8));
        zos.closeEntry();
    }

    /* ================= OOXML 片段 ================= */

    private static String contentTypes() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                + "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>"
                + "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>"
                + "</Types>";
    }

    private static String rootRels() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
                + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>"
                + "</Relationships>";
    }

    private static String docRels() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
                + "</Relationships>";
    }

    private static String core(String title) {
        String now;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            now = f.format(new Date());
        } catch (Throwable t) {
            now = "2026-01-01T00:00:00Z";
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                + "<dc:title>" + esc(title) + "</dc:title>"
                + "<dc:creator>DS Harness</dc:creator>"
                + "<cp:lastModifiedBy>DS Harness</cp:lastModifiedBy>"
                + "<dcterms:created xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:created>"
                + "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:modified>"
                + "</cp:coreProperties>";
    }

    private static String styles() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:docDefaults><w:rPrDefault><w:rPr>"
                + "<w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"宋体\"/>"
                + "<w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/>"
                + "</w:rPr></w:rPrDefault>"
                + "<w:pPrDefault><w:pPr><w:spacing w:after=\"120\" w:line=\"300\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault>"
                + "</w:docDefaults>"
                + "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\">"
                + "<w:name w:val=\"Normal\"/><w:qFormat/></w:style>"
                + headingStyle(1, 32, "heading 1")
                + headingStyle(2, 28, "heading 2")
                + headingStyle(3, 24, "heading 3")
                + "</w:styles>";
    }

    private static String headingStyle(int level, int halfPts, String name) {
        return "<w:style w:type=\"paragraph\" w:styleId=\"Heading" + level + "\">"
                + "<w:name w:val=\"" + name + "\"/><w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/>"
                + "<w:qFormat/>"
                + "<w:pPr><w:keepNext/><w:spacing w:before=\"240\" w:after=\"120\"/>"
                + "<w:outlineLvl w:val=\"" + (level - 1) + "\"/></w:pPr>"
                + "<w:rPr><w:b/><w:sz w:val=\"" + halfPts + "\"/><w:szCs w:val=\"" + halfPts + "\"/></w:rPr>"
                + "</w:style>";
    }

    private static String document(List<Block> blocks) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
          .append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">")
          .append("<w:body>");
        if (blocks != null) {
            for (Block b : blocks) {
                if (b == null) continue;
                if (b.heading != null) {
                    sb.append(para(b.heading, "Heading" + b.level, false));
                } else {
                    appendBody(sb, b.text);
                }
            }
        }
        sb.append("<w:p/>")
          .append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
          .append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" ")
          .append("w:header=\"851\" w:footer=\"992\" w:gutter=\"0\"/></w:sectPr>")
          .append("</w:body></w:document>");
        return sb.toString();
    }

    /** 正文：按空行拆块；管道行连起来当表格 */
    private static void appendBody(StringBuilder sb, String text) {
        String t = DocEngine.normalize(text);
        if (t.length() == 0) return;
        String[] lines = t.split("\n", -1);
        List<String> buf = new ArrayList<String>();
        boolean table = false;
        for (int i = 0; i <= lines.length; i++) {
            String line = i < lines.length ? lines[i] : "";
            boolean blank = line.trim().length() == 0;
            boolean isRow = !blank && line.trim().startsWith("|");
            if (i == lines.length || blank || isRow != table) {
                if (!buf.isEmpty()) {
                    if (table) appendTable(sb, buf);
                    else appendParagraphs(sb, buf);
                    buf.clear();
                }
                if (i == lines.length) break;
                if (blank) continue;
                table = isRow;
            }
            if (!blank) buf.add(line);
        }
    }

    private static void appendParagraphs(StringBuilder sb, List<String> lines) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) text.append("\u0001");
            text.append(lines.get(i).trim());
        }
        sb.append("<w:p><w:pPr><w:pStyle w:val=\"Normal\"/></w:pPr>");
        String[] parts = text.toString().split("\u0001", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append("<w:r><w:br/></w:r>");
            sb.append(run(parts[i], false));
        }
        sb.append("</w:p>");
    }

    private static void appendTable(StringBuilder sb, List<String> rows) {
        List<String[]> cells = new ArrayList<String[]>();
        int cols = 0;
        for (String row : rows) {
            String[] c = splitRow(row);
            cols = Math.max(cols, c.length);
            cells.add(c);
        }
        if (cells.isEmpty() || cols == 0) return;
        int width = Math.max(1200, 9000 / cols);
        sb.append("<w:tbl><w:tblPr><w:tblW w:w=\"0\" w:type=\"auto\"/>")
          .append("<w:tblBorders>")
          .append(border("top")).append(border("left")).append(border("bottom"))
          .append(border("right")).append(border("insideH")).append(border("insideV"))
          .append("</w:tblBorders></w:tblPr>")
          .append("<w:tblGrid>");
        for (int c = 0; c < cols; c++) {
            sb.append("<w:gridCol w:w=\"").append(width).append("\"/>");
        }
        sb.append("</w:tblGrid>");
        for (int r = 0; r < cells.size(); r++) {
            sb.append("<w:tr>");
            String[] row = cells.get(r);
            for (int c = 0; c < cols; c++) {
                String v = c < row.length ? row[c] : "";
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(width)
                  .append("\" w:type=\"dxa\"/></w:tcPr><w:p><w:pPr><w:pStyle w:val=\"Normal\"/></w:pPr>")
                  .append(run(v, r == 0))
                  .append("</w:p></w:tc>");
            }
            sb.append("</w:tr>");
        }
        sb.append("</w:tbl><w:p/>");
    }

    private static String border(String side) {
        return "<w:" + side + " w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/>";
    }

    private static String[] splitRow(String line) {
        String s = line.trim();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
        String[] raw = s.split("\\|", -1);
        String[] out = new String[raw.length];
        for (int i = 0; i < raw.length; i++) out[i] = raw[i].trim();
        return out;
    }

    private static String para(String text, String style, boolean bold) {
        return "<w:p><w:pPr><w:pStyle w:val=\"" + style + "\"/></w:pPr>"
                + run(text, bold) + "</w:p>";
    }

    private static String run(String text, boolean bold) {
        if (text == null) text = "";
        String t = esc(text);
        return "<w:r>" + (bold ? "<w:rPr><w:b/></w:rPr>" : "")
                + "<w:t xml:space=\"preserve\">" + t + "</w:t></w:r>";
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') sb.append("&amp;");
            else if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else if (c == '"') sb.append("&quot;");
            else if (c == 39) sb.append("&apos;");
            else if (c == '\t') sb.append(' ');
            else if (c < 32) { /* 控制字符会把 XML 弄坏，直接丢弃 */ }
            else sb.append(c);
        }
        return sb.toString();
    }
}
