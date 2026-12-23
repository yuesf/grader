import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.instruction.Instruction;

/**
 * 精确 dump：输出每条指令的全部无参 getter（含寄存器、字面量、引用）。
 * 用法：java DexDump <dex> <classFilter> [methodFilter]
 */
public class DexDump {
    public static void main(String[] args) throws Exception {
        DexBackedDexFile dex = DexFileFactory.loadDexFile(args[0], Opcodes.getDefault());
        for (ClassDef cd : dex.getClasses()) {
            if (!cd.getType().contains(args[1])) continue;
            System.out.println("===== CLASS " + cd.getType() + " =====");
            for (Method m : cd.getMethods()) {
                if (args.length > 2 && !m.getName().contains(args[2])) continue;
                System.out.println("  ---- " + m.getName() + "(" + m.getParameters() + ") -> " + m.getReturnType());
                MethodImplementation impl = m.getImplementation();
                if (impl == null) continue;
                for (Object io : impl.getInstructions()) {
                    Instruction insn = (Instruction) io;
                    StringBuilder sb = new StringBuilder();
                    sb.append(insn.getOpcode().name);
                    for (java.lang.reflect.Method g : insn.getClass().getMethods()) {
                        String gn = g.getName();
                        if (!gn.startsWith("get") || g.getParameterCount() != 0) continue;
                        if (gn.equals("getOpcode") || gn.equals("getClass")) continue;
                        try {
                            Object v = g.invoke(insn);
                            if (v != null) sb.append(" ").append(gn.substring(3)).append("=").append(v);
                        } catch (Throwable ignored) { }
                    }
                    System.out.println("    " + sb);
                }
            }
        }
    }
}
