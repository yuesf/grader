import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.instruction.Instruction;

/**
 * 在 dex 里搜「哪个类/方法引用了某个字符串常量」。
 * 用法：java DexFind <dex> <substring> [maxHits]
 */
public class DexFind {
    public static void main(String[] args) throws Exception {
        String dexPath = args[0];
        String needle = args[1].toLowerCase();
        int max = args.length > 2 ? Integer.parseInt(args[2]) : 40;
        DexBackedDexFile dex = DexFileFactory.loadDexFile(dexPath, Opcodes.getDefault());
        int hits = 0;
        for (ClassDef cd : dex.getClasses()) {
            for (Method m : cd.getMethods()) {
                MethodImplementation impl = m.getImplementation();
                if (impl == null) continue;
                for (Object io : impl.getInstructions()) {
                    Instruction insn = (Instruction) io;
                    String ref = refOf(insn);
                    if (ref != null && ref.toLowerCase().contains(needle)) {
                        System.out.println(cd.getType() + " :: " + m.getName() + "(" + m.getParameters() + ") -> " + ref);
                        if (++hits >= max) return;
                    }
                }
            }
        }
        System.out.println("TOTAL " + hits);
    }

    static String refOf(Instruction insn) {
        try {
            java.lang.reflect.Method g = insn.getClass().getMethod("getReference");
            Object v = g.invoke(insn);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }
}
