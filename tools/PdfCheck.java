import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;

/** 开发期自检：用真实 Android 源码里的 pdfText() 提取 PDF 文本。 */
public class PdfCheck {
    public static void main(String[] args) throws Exception {
        Class<?> c = Class.forName("com.ds.harness.Attachments");
        if (args.length > 0 && "--text".equals(args[0])) {
            String t = new String(Files.readAllBytes(Paths.get(args[1])), "UTF-8");
            Method g = c.getDeclaredMethod("looksLikeGarbage", String.class);
            g.setAccessible(true);
            System.out.println("garbage=" + g.invoke(null, (Object) t));
            return;
        }
        byte[] data = Files.readAllBytes(Paths.get(args[0]));
        Method m = c.getDeclaredMethod("pdfText", byte[].class);
        m.setAccessible(true);
        String t = (String) m.invoke(null, (Object) data);
        Method f = c.getDeclaredMethod("finalizePdfText", String.class);
        f.setAccessible(true);
        t = (String) f.invoke(null, (Object) t);
        Files.write(Paths.get(args[1]), t.getBytes("UTF-8"));
        System.out.println("chars=" + t.length());
    }
}
