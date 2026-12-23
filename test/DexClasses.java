import java.util.Enumeration;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;

/**
 * 列出 apk 里某个包名下的所有类。
 * 用法：java DexClasses <apk> <包名前缀> [dex 文件名过滤]
 * 例：  java DexClasses app.apk com.stepos.ailauncher.task.space.credential classes4
 */
public class DexClasses {
    public static void main(String[] args) throws Exception {
        String apk = args[0];
        String pkg = args[1];
        String dexFilter = args.length > 2 ? args[2] : null;

        ZipFile z = new ZipFile(apk);
        Enumeration<? extends ZipEntry> en = z.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            String n = e.getName();
            if (!n.endsWith(".dex")) continue;
            if (dexFilter != null && !n.contains(dexFilter)) continue;
            InputStream is = z.getInputStream(e);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int rn;
            while ((rn = is.read(buf)) > 0) bos.write(buf, 0, rn);
            is.close();
            byte[] data = bos.toByteArray();
            String sd = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
            Matcher m = Pattern.compile("L" + Pattern.quote(pkg.replace('.', '/')) + "/[A-Za-z0-9_$]+;").matcher(sd);
            TreeSet<String> cls = new TreeSet<String>();
            while (m.find()) cls.add(m.group());
            if (!cls.isEmpty()) {
                System.out.println("=== " + n + " (" + data.length + ") ===");
                for (String c : cls) System.out.println("  " + c);
            }
        }
    }
}
