import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.instruction.Instruction;

/**
 * 在 dex 里查找整数字面量常量（const/16, const/high16, const 等）。
 * 用法：java DexIntFind <dex> <intValue> [maxHits]
 */
public class DexIntFind {
    public static void main(String[] args) throws Exception {
        String dexPath = args[0];
        long target = Long.parseLong(args[1]);
        int max = args.length > 2 ? Integer.parseInt(args[2]) : 50;
        DexBackedDexFile dex = DexFileFactory.loadDexFile(dexPath, Opcodes.getDefault());
        int hits = 0;
        for (ClassDef cd : dex.getClasses()) {
            for (Method m : cd.getMethods()) {
                MethodImplementation impl = m.getImplementation();
                if (impl == null) continue;
                int idx = 0;
                for (Object io : impl.getInstructions()) {
                    Instruction insn = (Instruction) io;
                    try {
                        java.lang.reflect.Method g = insn.getClass().getMethod("getLiteral");
                        Object v = g.invoke(insn);
                        if (v instanceof Number && ((Number) v).longValue() == target) {
                            System.out.println(cd.getType() + " :: " + m.getName() + " @" + idx + " " + insn.getOpcode().name + " lit=" + v);
                            if (++hits >= max) return;
                        }
                    } catch (NoSuchMethodException ignored) {
                    }
                    idx++;
                }
            }
        }
        System.out.println("TOTAL " + hits);
    }
}
