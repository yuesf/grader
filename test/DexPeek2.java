import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Field;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.instruction.Instruction;

import java.util.Collection;

/**
 * 打印 dex 里指定类的方法体。
 *
 * 用反射读取指令，避免依赖 dexlib2 各版本不同的包路径（iface.instruction vs iface.instruction.formats）。
 * 只输出：字符串常量、方法/字段引用、跳转目标 —— 足够还原一个 ContentProvider 的契约。
 */
public class DexPeek2 {

    public static void main(String[] args) throws Exception {
        String dexPath = args[0];
        String classFilter = args[1];
        String methodFilter = args.length > 2 ? args[2] : null;

        DexBackedDexFile dex = DexFileFactory.loadDexFile(dexPath, Opcodes.getDefault());
        for (ClassDef cd : dex.getClasses()) {
            if (!cd.getType().contains(classFilter)) continue;
            System.out.println("===== CLASS " + cd.getType() + " =====");
            System.out.println("  superclass: " + cd.getSuperclass());
            for (Field f : cd.getFields()) {
                System.out.println("  FIELD " + f.getAccessFlags() + " " + f.getName() + " : " + f.getType());
            }
            for (Method m : cd.getMethods()) {
                if (methodFilter != null && !m.getName().contains(methodFilter)) continue;
                System.out.println("  ---- METHOD " + m.getAccessFlags() + " " + m.getName()
                        + "(" + m.getParameters() + ") -> " + m.getReturnType());
                MethodImplementation impl = m.getImplementation();
                if (impl == null) { System.out.println("      <no impl>"); continue; }
                Iterable<?> ins = impl.getInstructions();
                for (Object io : ins) {
                    Instruction insn = (Instruction) io;
                    String t = render(insn);
                    if (t != null && !t.isEmpty()) System.out.println("      " + t);
                }
            }
        }
    }

    /** 反射渲染：只保留带引用（常量字符串 / 方法 / 字段）与跳转目标。 */
    static String render(Instruction insn) {
        try {
            String op = String.valueOf(insn.getOpcode());
            StringBuilder sb = new StringBuilder(op);
            for (java.lang.reflect.Method g : insn.getClass().getMethods()) {
                String gn = g.getName();
                if (!gn.startsWith("get")) continue;
                if (g.getParameterCount() != 0) continue;
                if (!gn.matches("get(String|Field|Method|Type|Register|Reference|Opcode|Width|Literal)")) continue;
                Object v;
                try { v = g.invoke(insn); } catch (Throwable t) { continue; }
                if (v == null) continue;
                String s = String.valueOf(v);
                if (s.isEmpty() || s.startsWith("v") && s.length() < 4) continue;
                sb.append("  ").append(gn.substring(3)).append("=").append(s);
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }
}
