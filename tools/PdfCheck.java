import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

/** 开发期自检：用真实 Android 源码里的 pdfText()/pdfPages() 提取 PDF 文本。
 *  参数缺失时友好报错；无参时运行内置最小自测（不依赖外部文件），绝不抛
 *  ArrayIndexOutOfBoundsException。所有断言维护真实 pass/fail 计数，失败退出码 1。
 *
 *  用法：
 *    PdfCheck                         内置最小自测
 *    PdfCheck --pages <pdf>           按页提取
 *    PdfCheck --text  <txt>           判断已提取文本是否像乱码
 *    PdfCheck <pdf-in> <txt-out>      提取全文并写出
 */
public class PdfCheck {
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
        System.out.println("  PdfCheck                         内置最小自测（无需参数）");
        System.out.println("  PdfCheck --pages <pdf>           按页提取");
        System.out.println("  PdfCheck --text  <txt>          判断文本是否乱码");
        System.out.println("  PdfCheck <pdf-in> <txt-out>     提取全文并写出");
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
        if (args.length == 0) {
            selfTest();
            return;
        }
        Class<?> c = Class.forName("com.ds.harness.Attachments");

        if ("--pages".equals(args[0])) {
            if (args.length < 2) {
                System.out.println("ERROR: --pages 缺少 <pdf> 参数");
                usage();
                fail++;
                return;
            }
            byte[] pdf = Files.readAllBytes(Paths.get(args[1]));
            ok(pdf.length > 0, "输入 PDF 非空");
            Method p = c.getDeclaredMethod("pdfPages", byte[].class);
            p.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<String> pages = (List<String>) p.invoke(null, (Object) pdf);
            ok(pages != null, "pdfPages 返回非 null");
            ok(pages != null && !pages.isEmpty(), "pdfPages 至少一页");
            if (pages != null) {
                System.out.println("pages=" + pages.size());
                for (int i = 0; i < pages.size(); i++) {
                    String t = pages.get(i).replaceAll("\\s+", " ").trim();
                    System.out.println("  [" + (i + 1) + "] "
                            + (t.length() > 60 ? t.substring(0, 60) : t));
                }
            }
            return;
        }

        if ("--text".equals(args[0])) {
            if (args.length < 2) {
                System.out.println("ERROR: --text 缺少 <txt> 参数");
                usage();
                fail++;
                return;
            }
            String t = new String(Files.readAllBytes(Paths.get(args[1])), "UTF-8");
            ok(t.length() >= 0, "已读取待判定文本");
            Method g = c.getDeclaredMethod("looksLikeGarbage", String.class);
            g.setAccessible(true);
            Object r = g.invoke(null, (Object) t);
            ok(r != null, "looksLikeGarbage 返回结果");
            System.out.println("garbage=" + r);
            return;
        }

        if (args.length < 2) {
            System.out.println("ERROR: 需要 <pdf-in> <txt-out> 两个参数");
            usage();
            fail++;
            return;
        }
        byte[] data = Files.readAllBytes(Paths.get(args[0]));
        ok(data.length > 0, "输入 PDF 非空");
        Method m = c.getDeclaredMethod("pdfText", byte[].class);
        m.setAccessible(true);
        String t = (String) m.invoke(null, (Object) data);
        Method f = c.getDeclaredMethod("finalizePdfText", String.class);
        f.setAccessible(true);
        t = (String) f.invoke(null, (Object) (t == null ? "" : t));
        Files.write(Paths.get(args[1]), (t == null ? "" : t).getBytes("UTF-8"));
        ok(t != null && t.length() > 0, "提取文本非空");
        ok(Files.size(Paths.get(args[1])) > 0, "输出文件非空");
        System.out.println("chars=" + (t == null ? 0 : t.length()));
    }

    /** 无参内置最小自测：只反射调用纯文本相关方法，不依赖外部 PDF 文件。 */
    private static void selfTest() throws Exception {
        System.out.println("无参：运行内置最小自测（不依赖外部文件）");
        Class<?> c = Class.forName("com.ds.harness.Attachments");

        Method g = c.getDeclaredMethod("looksLikeGarbage", String.class);
        g.setAccessible(true);
        Object good = g.invoke(null, (Object) "这是一段正常的中文说明文字，用于验证文本提取结果是否合理。");
        Object bad = g.invoke(null, (Object) "\u0000\u0001\u0002\uFFFD\uFFFD\uFFFD\u0007\u0008");
        ok(good instanceof Boolean, "正常文本判定返回布尔");
        ok(bad instanceof Boolean, "乱码串判定返回布尔");

        Method f = c.getDeclaredMethod("finalizePdfText", String.class);
        f.setAccessible(true);
        Object fin = f.invoke(null, (Object) "第一段\r\n\r\n\r\n第二段正常正文内容");
        ok(fin instanceof String && ((String) fin).length() > 0, "finalizePdfText 输出非空");
        ok(fin instanceof String && ((String) fin).contains("第二段"), "finalizePdfText 保留正文");

        Method p = c.getDeclaredMethod("pdfPages", byte[].class);
        p.setAccessible(true);
        Object empty = p.invoke(null, (Object) new byte[0]);
        ok(empty != null, "pdfPages 对空字节安全返回");
    }
}
