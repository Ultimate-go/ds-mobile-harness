package com.ds.harness;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 开发期自检：生成一份 .docx 样本（build_manual/export_sample.docx），
 * 并对落盘结果做文件大小/内容非空/OOXML 结构等真实断言。
 *
 *   java -cp <classes> com.ds.harness.DocExportCheck
 * 任一断言失败退出码 1。
 */
public class DocExportCheck {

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

    public static void main(String[] args) throws Exception {
        List<DocExport.Block> blocks = new ArrayList<DocExport.Block>();
        blocks.add(DocExport.Block.head(1, "差旅报销制度"));
        blocks.add(DocExport.Block.body("本制度适用于公司全体员工的费用报销，所有票据须真实合法。"));
        blocks.add(DocExport.Block.head(2, "2.1 报销标准"));
        blocks.add(DocExport.Block.body(
                "| 城市级别 | 住宿标准 | 伙食补助 |\n"
                        + "| 一线城市 | 600 元/晚 | 100 元/天 |\n"
                        + "| 二线城市 | 450 元/晚 | 80 元/天 |\n"
                        + "\n出差期间的城市间交通费凭票报销，高铁默认二等座。"));
        blocks.add(DocExport.Block.head(3, "2.1.1 备注 & 说明"));
        blocks.add(DocExport.Block.body("特殊地区按实际情况审批，<含尖括号> 与 \"引号\" 都要能正常转义。"));

        byte[] docx = DocExport.build("差旅报销制度", blocks);
        String path = args.length > 0 ? args[0] : "build_manual/export_sample.docx";
        Path target = Paths.get(path);
        Path parent = target.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.write(target, docx);

        // ---- 真实断言：文件大小 / 内容非空 ----
        ok(docx.length > 1000, "docx 字节数 > 1000（实际 " + docx.length + "）");
        ok(docx.length >= 4 && (docx[0] & 0xff) == 0x50 && (docx[1] & 0xff) == 0x4b,
                "docx 是 ZIP 容器（PK 头）");
        byte[] reread = Files.readAllBytes(target);
        ok(reread.length == docx.length, "落盘文件大小与内存一致");
        ok(Files.size(target) > 0, "样本文件非空");

        // ---- 真实断言：OOXML 结构 ----
        String xml = entryText(reread, "word/document.xml");
        ok(xml != null, "docx 含 word/document.xml");
        if (xml != null) {
            ok(xml.length() > 0, "document.xml 内容非空");
            ok(xml.contains("<w:t"), "document.xml 含正文文本节点 <w:t>");
            ok(xml.contains("差旅报销制度"), "document.xml 含标题文本");
            ok(xml.contains("<w:tbl"), "document.xml 含表格结构 <w:tbl>");
            ok(!xml.contains("<含尖括号>"), "尖括号已转义，未作为裸标签注入");
        }
        String contentTypes = entryText(reread, "[Content_Types].xml");
        ok(contentTypes != null && contentTypes.contains("wordprocessingml"),
                "含 [Content_Types].xml 且声明 docx 主类型");

        System.out.println("bytes=" + docx.length + " -> " + path);
        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static String entryText(byte[] zipBytes, String name) throws Exception {
        ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes));
        try {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (name.equals(e.getName())) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
                    return new String(bos.toByteArray(), "UTF-8");
                }
                zis.closeEntry();
            }
        } finally {
            zis.close();
        }
        return null;
    }
}
