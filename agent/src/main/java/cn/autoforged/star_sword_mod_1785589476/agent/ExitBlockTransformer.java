package cn.autoforged.star_sword_mod_1785589476.agent;

import javassist.ClassPool;
import javassist.CtBehavior;
import javassist.CtClass;
import javassist.LoaderClassPath;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.Opcode;
import javassist.expr.ExprEditor;
import javassist.expr.MethodCall;

import java.io.ByteArrayInputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * exitblock 的 Java {@link ClassFileTransformer}：<b>只改写模组类里的 JVM 退出调用点</b>。
 *
 * <p>处理面只有三类调用：
 * <ul>
 *   <li>{@code java/lang/System.exit (I)V}（{@code INVOKESTATIC}）</li>
 *   <li>{@code java/lang/Runtime.halt (I)V}（{@code INVOKEVIRTUAL}）</li>
 *   <li>{@code java/lang/ProcessHandle.destroy / destroyForcibly}（可选）</li>
 * </ul>
 * 不碰 {@code ProcessBuilder}/{@code Runtime.exec}，不改方法结构、不增删字段/方法、不改签名。
 *
 * <p><b>快速筛</b>：先在原始 class 字节里找常量池字符串（{@code java/lang/System} +
 * {@code exit} 等）；没命中立即返回 {@code null}，99% 的类不进入解析。
 *
 * <p><b>归属</b>：由 {@link ExitBlockScope} 判定；MC/Forge/JDK 启动 classpath 内的类一个字节
 * 都不动。我方包与显式放行的测试夹具也不动。
 *
 * <p><b>fail-open</b>：解析/改写/结构校验任一失败都返回 {@code null} 并记日志，类保持原样。
 * 改写后必须通过 {@link ClassStructure#sameStructure(byte[], byte[])}；不通过就放弃。
 */
public final class ExitBlockTransformer implements ClassFileTransformer {

    private static final String SYSTEM = "java.lang.System";
    private static final String RUNTIME = "java.lang.Runtime";
    private static final String PROCESS_HANDLE = "java.lang.ProcessHandle";

    private static final String SYS_EXIT = "(I)V";
    private static final String RUNTIME_HALT = "(I)V";
    private static final String DESTROY = "()Z";
    private static final String DESTROY_FORCIBLY = "()Z";

    /** 快速筛用的常量池子串（全部是 class 文件里原样出现的 ASCII）。 */
    private static final byte[][] QUICK_CLASS = {
            "java/lang/System".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
            "java/lang/Runtime".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
            "java/lang/ProcessHandle".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)
    };
    private static final byte[][] QUICK_METHOD = {
            "exit".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
            "halt".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
            "destroy".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)
    };

    private final ExitBlockScope scope;

    /** 最近一次成功补丁：类名 -> (输入哈希, 输出字节)。避免同一份字节重复跑 Javassist。 */
    private static final Map<String, CacheEntry> CACHE = new ConcurrentHashMap<>();

    private record CacheEntry(long inputHash, byte[] patched) {
    }

    public ExitBlockTransformer(ExitBlockScope scope) {
        this.scope = scope;
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className,
                            Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                            byte[] classfileBuffer) {
        try {
            if (className == null || classfileBuffer == null) {
                return null;
            }
            ExitBlock.Mode mode = ExitBlock.current();
            if (mode == ExitBlock.Mode.OFF) {
                return null;
            }
            String binaryName = className.replace('/', '.');
            if (!quickScreen(classfileBuffer)) {
                return null;
            }
            if (!scope.shouldTransform(binaryName, loader, module, protectionDomain)) {
                return null;
            }
            // scan 档：只读。记录"含 exit/halt 调用点"的类名与位置，**不写任何字节**，
            // 连桥接都不需要（所以放在 bridgeVisible 之前）。
            if (mode == ExitBlock.Mode.SCAN) {
                List<String> found = scanSites(classfileBuffer, loader);
                if (!found.isEmpty()) {
                    ExitBlock.noteScan(binaryName, found.size());
                    AgentLog.infoAlways("exitblock.scan class=" + binaryName
                            + " sites=" + found.size() + " detail=" + String.join(",", found)
                            + " (只读档：未写任何字节)");
                }
                return null;
            }
            if (!bridgeVisible(loader)) {
                AgentLog.warn("exitblock skip " + binaryName
                        + ": bridge " + ExitBlock.BRIDGE_CLASS + " not visible from this loader");
                return null;
            }
            long hash = hash(classfileBuffer);
            CacheEntry cached = CACHE.get(binaryName);
            if (cached != null && cached.inputHash() == hash) {
                return cached.patched();
            }
            Rewrite result = rewrite(classfileBuffer, binaryName, ExitBlock.BRIDGE_CLASS, loader);
            if (result == null || result.bytes() == null) {
                return null;
            }
            CACHE.put(binaryName, new CacheEntry(hash, result.bytes()));
            ExitBlock.noteRewrite(result.sites().size());
            AgentLog.infoAlways("exitblock.rewrite class=" + binaryName
                    + " sites=" + result.sites().size()
                    + " calls=" + result.calls()
                    + " mode=" + ExitBlock.modeName());
            return result.bytes();
        } catch (Throwable t) {
            // CFT 抛异常会让整个类加载失败，比漏掉一次改写严重得多。
            AgentLog.warn("exitblock transform failed for " + className
                    + ", leaving the class untouched", t);
            return null;
        }
    }

    // ===================== 可离线单测的改写核心 =====================

    /** 一次改写的结果：输出字节 + 命中的调用点。 */
    public record Rewrite(byte[] bytes, List<String> sites, String calls) {
    }

    /**
     * 纯改写入口（测试用）：不做归属/桥接可见性判断，字节结构不安全时返回 {@code null}。
     *
     * @param loader 目标类的加载器；测试传 {@code null}（只用 JDK 类型解析）
     */
    public static Rewrite rewrite(byte[] bytes, String binaryName, String bridgeClass,
                                  ClassLoader loader) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        ClassPool pool = new ClassPool(false);
        if (loader != null) {
            pool.insertClassPath(new LoaderClassPath(loader));
        }
        CtClass ctClass = null;
        try {
            ctClass = pool.makeClass(new ByteArrayInputStream(bytes));
            List<String> sites = new ArrayList<>();
            Set<String> calls = new HashSet<>();
            instrumentAll(ctClass, binaryName, bridgeClass, sites, calls);
            if (sites.isEmpty()) {
                return null;
            }
            byte[] patched = ctClass.toBytecode();
            if (!ClassStructure.sameStructure(bytes, patched)) {
                AgentLog.warn("exitblock rewrite of " + binaryName
                        + " changes class structure; abandoning the rewrite");
                return null;
            }
            return new Rewrite(patched, List.copyOf(sites), String.join(",", calls));
        } catch (Throwable t) {
            AgentLog.warn("exitblock rewrite failed for " + binaryName + ": " + t);
            return null;
        } finally {
            if (ctClass != null) {
                ctClass.detach();
            }
        }
    }

    /**
     * scan 档的纯逻辑：列出"含 exit/halt/destroy 调用点"的位置（不产生任何字节）。
     *
     * <p>返回形如 {@code method:java.lang.System.exit@42} 的条目（位置是 Code 属性内偏移）；
     * 解析失败返回空表（fail-open：scan 失败只等于"没观测到"，绝不能影响类加载）。
     */
    public static List<String> scanSites(byte[] bytes, ClassLoader loader) {
        List<String> found = new ArrayList<>();
        if (bytes == null || bytes.length == 0) {
            return found;
        }
        ClassPool pool = new ClassPool(false);
        if (loader != null) {
            pool.insertClassPath(new LoaderClassPath(loader));
        }
        CtClass ctClass = null;
        try {
            ctClass = pool.makeClass(new ByteArrayInputStream(bytes));
            List<CtBehavior> behaviors = new ArrayList<>();
            behaviors.addAll(List.of(ctClass.getDeclaredMethods()));
            behaviors.addAll(List.of(ctClass.getDeclaredConstructors()));
            CtBehavior initializer = ctClass.getClassInitializer();
            if (initializer != null) {
                behaviors.add(initializer);
            }
            for (CtBehavior behavior : behaviors) {
                found.addAll(collectSites(behavior));
            }
        } catch (Throwable ignored) {
            return new ArrayList<>();
        } finally {
            if (ctClass != null) {
                ctClass.detach();
            }
        }
        return found;
    }

    /** 单个行为里的目标调用点（只读：不 instrument、不 replace）。 */
    private static List<String> collectSites(CtBehavior behavior) {
        List<String> result = new ArrayList<>();
        try {
            CodeAttribute code = behavior.getMethodInfo().getCodeAttribute();
            if (code == null) {
                return result;
            }
            ConstPool pool = code.getConstPool();
            CodeIterator iterator = code.iterator();
            while (iterator.hasNext()) {
                int offset = iterator.next();
                int opcode = iterator.byteAt(offset);
                if (opcode != Opcode.INVOKESTATIC && opcode != Opcode.INVOKEVIRTUAL
                        && opcode != Opcode.INVOKEINTERFACE) {
                    continue;
                }
                int index = iterator.u16bitAt(offset + 1);
                String owner;
                String name;
                String desc;
                if (opcode == Opcode.INVOKEINTERFACE) {
                    owner = pool.getInterfaceMethodrefClassName(index);
                    name = pool.getInterfaceMethodrefName(index);
                    desc = pool.getInterfaceMethodrefType(index);
                } else {
                    owner = pool.getMethodrefClassName(index);
                    name = pool.getMethodrefName(index);
                    desc = pool.getMethodrefType(index);
                }
                if (isTarget(owner, name, desc)) {
                    result.add(behavior.getName() + ":" + owner + "." + name + "@" + offset);
                }
            }
        } catch (Throwable ignored) {
            return result;
        }
        return result;
    }

    private static void instrumentAll(CtClass ctClass, String binaryName, String bridgeClass,
                                      List<String> sites, Set<String> calls) throws Exception {
        List<CtBehavior> behaviors = new ArrayList<>();
        behaviors.addAll(List.of(ctClass.getDeclaredMethods()));
        behaviors.addAll(List.of(ctClass.getDeclaredConstructors()));
        CtBehavior initializer = ctClass.getClassInitializer();
        if (initializer != null) {
            behaviors.add(initializer);
        }
        for (CtBehavior behavior : behaviors) {
            Map<Integer, Boolean> constantSites = constantSites(behavior);
            if (constantSites.isEmpty()) {
                continue;
            }
            ExprEditor editor = new ExprEditor() {
                @Override
                public void edit(MethodCall call) throws javassist.CannotCompileException {
                    String replaced;
                    String calledMethod;
                    String calledOwner;
                    try {
                        calledMethod = call.getMethodName();
                        calledOwner = call.getClassName();
                        replaced = replacement(call, binaryName, bridgeClass, constantSites);
                    } catch (Throwable ignored) {
                        // invokedynamic 等没有 Methodref 的调用点：不是目标，跳过。
                        return;
                    }
                    if (replaced == null) {
                        return;
                    }
                    call.replace(replaced);
                    sites.add(behavior.getName() + ":" + calledMethod);
                    calls.add(calledOwner + "." + calledMethod);
                }
            };
            behavior.instrument(editor);
        }
    }

    /**
     * 判断一个 {@link MethodCall} 是不是目标调用；是则返回替换片段，否则 {@code null}。
     */
    private static String replacement(MethodCall call, String binaryName, String bridgeClass,
                                       Map<Integer, Boolean> constantSites) {
        String owner = call.getClassName();
        String name = call.getMethodName();
        String desc = call.getSignature();
        int offset = call.indexOfBytecode();
        boolean constArg = Boolean.TRUE.equals(constantSites.get(offset));
        String ownerLiteral = quote(binaryName);
        String methodLiteral = quote(call.where().getName());
        if (SYSTEM.equals(owner) && "exit".equals(name) && SYS_EXIT.equals(desc)) {
            return "{ " + bridgeClass + ".onExit($1, " + ownerLiteral + ", "
                    + methodLiteral + ", \"System.exit\", " + constArg + "); }";
        }
        if (RUNTIME.equals(owner) && "halt".equals(name) && RUNTIME_HALT.equals(desc)) {
            return "{ " + bridgeClass + ".onHalt($0, $1, " + ownerLiteral + ", "
                    + methodLiteral + ", \"Runtime.halt\", " + constArg + "); }";
        }
        if (PROCESS_HANDLE.equals(owner) && "destroy".equals(name) && DESTROY.equals(desc)) {
            return "{ $_ = " + bridgeClass + ".onDestroy($0, " + ownerLiteral + ", "
                    + methodLiteral + ", \"ProcessHandle.destroy\", false); }";
        }
        if (PROCESS_HANDLE.equals(owner) && "destroyForcibly".equals(name)
                && DESTROY_FORCIBLY.equals(desc)) {
            return "{ $_ = " + bridgeClass + ".onDestroyForcibly($0, " + ownerLiteral + ", "
                    + methodLiteral + ", \"ProcessHandle.destroyForcibly\", false); }";
        }
        return null;
    }

    /**
     * 预扫描方法字节码：只收目标调用点，并标记"紧邻的实参是不是编译期常量"。
     *
     * <p>{@code indexOfBytecode()} 给的是 invoke 指令在 Code 里的偏移，与本扫描一致。
     */
    private static Map<Integer, Boolean> constantSites(CtBehavior behavior) {
        Map<Integer, Boolean> result = new HashMap<>();
        try {
            CodeAttribute code = behavior.getMethodInfo().getCodeAttribute();
            if (code == null) {
                return result;
            }
            ConstPool pool = code.getConstPool();
            CodeIterator iterator = code.iterator();
            int previousOpcode = -1;
            while (iterator.hasNext()) {
                int offset = iterator.next();
                int opcode = iterator.byteAt(offset);
                if (opcode == Opcode.INVOKESTATIC || opcode == Opcode.INVOKEVIRTUAL
                        || opcode == Opcode.INVOKEINTERFACE) {
                    int index = iterator.u16bitAt(offset + 1);
                    String owner;
                    String name;
                    String desc;
                    if (opcode == Opcode.INVOKEINTERFACE) {
                        owner = pool.getInterfaceMethodrefClassName(index);
                        name = pool.getInterfaceMethodrefName(index);
                        desc = pool.getInterfaceMethodrefType(index);
                    } else {
                        owner = pool.getMethodrefClassName(index);
                        name = pool.getMethodrefName(index);
                        desc = pool.getMethodrefType(index);
                    }
                    if (isTarget(owner, name, desc)) {
                        result.put(offset, isConstPush(previousOpcode));
                    }
                }
                previousOpcode = opcode;
            }
        } catch (Throwable ignored) {
            // 扫不出来就不改写这个行为（fail-open）。
        }
        return result;
    }

    private static boolean isTarget(String owner, String name, String desc) {
        if (SYSTEM.equals(owner)) {
            return "exit".equals(name) && SYS_EXIT.equals(desc);
        }
        if (RUNTIME.equals(owner)) {
            return "halt".equals(name) && RUNTIME_HALT.equals(desc);
        }
        if (PROCESS_HANDLE.equals(owner)) {
            return ("destroy".equals(name) && DESTROY.equals(desc))
                    || ("destroyForcibly".equals(name) && DESTROY_FORCIBLY.equals(desc));
        }
        return false;
    }

    private static boolean isConstPush(int opcode) {
        return (opcode >= Opcode.ICONST_M1 && opcode <= Opcode.ICONST_5)
                || opcode == Opcode.BIPUSH
                || opcode == Opcode.SIPUSH
                || opcode == Opcode.LDC
                || opcode == Opcode.LDC_W;
    }

    // ===================== 快速筛 / 杂项 =====================

    /** 常量池快筛：先要有目标类名，再要有目标方法名。 */
    public static boolean quickScreen(byte[] bytes) {
        return (contains(bytes, QUICK_CLASS[0]) || contains(bytes, QUICK_CLASS[1])
                || contains(bytes, QUICK_CLASS[2]))
                && (contains(bytes, QUICK_METHOD[0]) || contains(bytes, QUICK_METHOD[1])
                || contains(bytes, QUICK_METHOD[2]));
    }

    private static boolean bridgeVisible(ClassLoader loader) {
        try {
            Class.forName(ExitBlock.BRIDGE_CLASS, false, loader);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static long hash(byte[] bytes) {
        long value = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            value ^= (b & 0xff);
            value *= 0x100000001b3L;
        }
        return value;
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /** Not part of the transformer contract; kept for bootstrap logging. */
    static boolean supported(Instrumentation instrumentation) {
        return instrumentation.isRetransformClassesSupported();
    }
}
