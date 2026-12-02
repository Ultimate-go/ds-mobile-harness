import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** 开发期自检：直接调用 Attachments 的 docx / xlsx / pptx 提取逻辑。
 *  - 参数缺失友好报错；无参时运行内置最小自测（优先用 build_manual/test_dates.xlsx，
 *    否则生成内置样本），不会抛 ArrayIndexOutOfBoundsException。
 *  - 对提取结果做内容非空、文件落盘、日期样式还原等真实断言。
 *  - 维护真实 pass/fail 计数，任一失败退出码 1。
 *
 *  用法：
 *    OfficeCheck                          内置最小自测（含日期样式验证）
 *    OfficeCheck <file>                    提取并打印
 *    OfficeCheck <file> <out-txt>          提取并写出
 */
public class OfficeCheck {
    private static int pass = 0;
    private static int fail = 0;

    private static void ok(boolean value, String name) {
        if (value) {
            pass++;
        } else {
            fail++;
            System.out.println("  FAIL " + name);
        }
    }

    private static void usage() {
        System.out.println("用法：");
        System.out.println("  OfficeCheck                          内置最小自测");
        System.out.println("  OfficeCheck <file>                    提取并打印");
        System.out.println("  OfficeCheck <file> <out-txt>          提取并写出");
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception e) {
            System.out.println("ERROR: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            fail++;
        }
        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static void run(String[] args) throws Exception {
        String path;
        String out = null;
        boolean selfTest = false;

        if (args.length == 0) {
            selfTest = true;
            path = "build_manual/test_dates.xlsx";
            if (!Files.exists(Paths.get(path))) {
                path = "build_manual/office_selftest.xlsx";
                generateSampleXlsx(path);
                System.out.println("无参自测：已生成内置样本 " + path);
            }
        } else {
            path = args[0];
            out = args.length > 1 ? args[1] : null;
        }

        if (!Files.exists(Paths.get(path))) {
            System.out.println("ERROR: 输入文件不存在：" + path);
            usage();
            fail++;
            return;
        }
        byte[] input = Files.readAllBytes(Paths.get(path));
        ok(input.length > 0, "输入文件非空");

        Class<?> c = Class.forName("com.ds.harness.Attachments");
        Class<?> zr = Class.forName("com.ds.harness.Attachments$ZipR");
        Constructor<?> ctor = zr.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object zip = ctor.newInstance();
        Field fDocx = zr.getDeclaredField("docx");
        Field fShared = zr.getDeclaredField("shared");
        Field fWorkbook = zr.getDeclaredField("workbook");
        Field fRels = zr.getDeclaredField("wbRels");
        Field fSheets = zr.getDeclaredField("sheetFiles");
        Field fSlides = zr.getDeclaredField("slides");
        Field fStyles = zr.getDeclaredField("styles");
        for (Field f : new Field[]{fDocx, fShared, fWorkbook, fRels, fSheets, fSlides, fStyles}) {
            f.setAccessible(true);
        }

        @SuppressWarnings("unchecked")
        Map<String, String> sheets = (Map<String, String>) fSheets.get(zip);
        @SuppressWarnings("unchecked")
        TreeMap<Integer, String> slides = (TreeMap<Integer, String>) fSlides.get(zip);

        boolean isXlsx = false;
        boolean dateCell = false;
        ZipInputStream zis = new ZipInputStream(Files.newInputStream(Paths.get(path)));
        try {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                if ("word/document.xml".equals(name)) fDocx.set(zip, read(zis));
                else if ("xl/sharedStrings.xml".equals(name)) { fShared.set(zip, read(zis)); isXlsx = true; }
                else if ("xl/workbook.xml".equals(name)) { fWorkbook.set(zip, read(zis)); isXlsx = true; }
                else if ("xl/_rels/workbook.xml.rels".equals(name)) { fRels.set(zip, read(zis)); isXlsx = true; }
                else if ("xl/styles.xml".equals(name)) { fStyles.set(zip, read(zis)); isXlsx = true; }
                else if (name.startsWith("xl/worksheets/") && name.endsWith(".xml")) {
                    String sheet = read(zis);
                    if (sheet.contains("45292")) dateCell = true;
                    sheets.put(name, sheet);
                    isXlsx = true;
                } else if (name.startsWith("ppt/slides/slide") && name.endsWith(".xml")) {
                    int n = 0;
                    StringBuilder d = new StringBuilder();
                    for (char ch : name.toCharArray()) {
                        if (ch >= '0' && ch <= '9') d.append(ch);
                        else if (d.length() > 0) break;
                    }
                    try { n = Integer.parseInt(d.toString()); } catch (Exception ignored) { }
                    slides.put(n, read(zis));
                }
                zis.closeEntry();
            }
        } finally {
            zis.close();
        }

        String text;
        if (fDocx.get(zip) != null) {
            Method m = c.getDeclaredMethod("docxText", String.class);
            m.setAccessible(true);
            text = (String) m.invoke(null, fDocx.get(zip));
        } else if (!sheets.isEmpty()) {
            Method m = c.getDeclaredMethod("xlsxText", zr);
            m.setAccessible(true);
            text = (String) m.invoke(null, zip);
        } else {
            Method m = c.getDeclaredMethod("pptxText", TreeMap.class);
            m.setAccessible(true);
            text = (String) m.invoke(null, slides);
        }

        ok(text != null && text.length() > 0, "提取文本非空（实际 "
                + (text == null ? 0 : text.length()) + " 字）");
        if (out != null) {
            Files.write(Paths.get(out), (text == null ? "" : text).getBytes("UTF-8"));
            ok(Files.size(Paths.get(out)) > 0, "输出文件非空");
        }

        // 日期样式验证：读取 styles.xml 且把序列号还原成 2024 年
        if (isXlsx) {
            ok(fStyles.get(zip) != null, "读取到 xl/styles.xml（日期样式来源）");
            if (dateCell) {
                ok(text != null && text.contains("2024"),
                        "日期序列号按样式还原为 2024（验证日期样式）");
            }
        }
        if (selfTest) System.out.println("无参自测完成");

        System.out.println("chars=" + (text == null ? 0 : text.length()));
        System.out.println(text == null ? "" : (text.length() > 800 ? text.substring(0, 800) : text));
    }

    private static String read(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), Charset.forName("UTF-8"));
    }

    /** 内置最小 xlsx 样本：含内置日期样式(14) 与自定义日期格式(164)，用于验证日期还原。 */
    private static void generateSampleXlsx(String path) throws Exception {
        Path p = Paths.get(path);
        Path parent = p.getParent();
        if (parent != null) Files.createDirectories(parent);
        String[] names = {
            "[Content_Types].xml", "_rels/.rels", "xl/workbook.xml",
            "xl/_rels/workbook.xml.rels", "xl/sharedStrings.xml",
            "xl/styles.xml", "xl/worksheets/sheet1.xml"
        };
        String[] parts = {CT, ROOT_RELS, WORKBOOK, WB_RELS, SHARED, STYLES, SHEET};
        ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(p));
        try {
            for (int i = 0; i < names.length; i++) {
                zos.putNextEntry(new ZipEntry(names[i]));
                zos.write(parts[i].getBytes("UTF-8"));
                zos.closeEntry();
            }
        } finally {
            zos.close();
        }
    }

    private static final String CT =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
        + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
        + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
        + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
        + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
        + "<Override PartName=\"/xl/sharedStrings.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml\"/>"
        + "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
        + "</Types>";

    private static final String ROOT_RELS =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
        + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
        + "</Relationships>";

    private static final String WORKBOOK =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
        + " xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
        + "<sheets><sheet name=\"预算\" sheetId=\"1\" r:id=\"rId1\"/></sheets>"
        + "</workbook>";

    private static final String WB_RELS =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
        + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
        + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings\" Target=\"sharedStrings.xml\"/>"
        + "<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
        + "</Relationships>";

    private static final String SHARED =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\"3\" uniqueCount=\"3\">"
        + "<si><t>日期</t></si><si><t>金额</t></si><si><t>说明</t></si>"
        + "</sst>";

    private static final String STYLES =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
        + "<numFmts count=\"1\"><numFmt numFmtId=\"164\" formatCode=\"yyyy&quot;年&quot;m&quot;月&quot;d&quot;日&quot;\"/></numFmts>"
        + "<cellXfs count=\"3\"><xf numFmtId=\"0\"/><xf numFmtId=\"14\"/><xf numFmtId=\"164\"/></cellXfs>"
        + "</styleSheet>";

    private static final String SHEET =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
        + "<sheetData>"
        + "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c><c r=\"C1\" t=\"s\"><v>2</v></c></row>"
        + "<row r=\"2\"><c r=\"A2\" s=\"1\"><v>45292</v></c><c r=\"B2\"><v>1234.5</v></c><c r=\"C2\" t=\"inlineStr\"><is><t>普通行</t></is></c></row>"
        + "<row r=\"3\"><c r=\"A3\" s=\"2\"><v>45292.5</v></c><c r=\"B3\"><f>SUM(B2:B2)</f><v>1234.5</v></c></row>"
        + "</sheetData>"
        + "</worksheet>";
}
