package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>P4-F4 Mixin handler 清除器</b>：只处理名字以 {@value #HANDLER_PREFIX} 或
 * {@value #MIXIN_PREFIX} 开头的方法，且只在类 owner（jar 或类名）被判定为未授权时动手。
 *
 * <h2>为什么不用 ClassWriter 重写整类</h2>
 * <p>ClassWriter 往返会重建常量池/方法体；即使语义相同，平台原有方法的 Code 字节也可能
 * 变化。本实现用 ASM 读方法清单做判定与校验，真正落盘时对 classfile 做<b>外科式</b>方法
 * 删除/清空：未命中的方法连一个字节都不复制重写，因此平台方法逐字节不变。ASM 仍是唯一
 * 字节码解析/校验入口（{@link ClassReader}）。
 *
 * <h2>API</h2>
 * <ul>
 *   <li>{@link #transform(byte[], Set)}：按构造时的模式执行；无变化时<b>返回原数组</b>
 *       （引用相等），report 模式也返回原数组；</li>
 *   <li>{@link #transform(byte[], String, Set)}：显式给出 owner jar（推荐）；</li>
 *   <li>{@link #verify(byte[], String, Set)}：验证模式，返回删除/清空方法数 + 变更后的字节
 *       + 平台方法是否逐字节保持。</li>
 * </ul>
 *
 * <p>任何异常都 fail-open：返回原数组、failure 计数 +1，绝不把类改坏。
 */
public final class MixinHandlerEraser {

    public static final String HANDLER_PREFIX = "handler$";
    public static final String MIXIN_PREFIX = "mixin$";

    /** 构造型运行模式。 */
    public enum Mode {
        REPORT, ENFORCE;

        public static Mode normalize(String raw) {
            return raw != null && "enforce".equalsIgnoreCase(raw.trim()) ? ENFORCE : REPORT;
        }
    }

    /** 命中方法后是整方法删除，还是只把方法体清空成默认返回值。 */
    public enum EmptyMode {
        REMOVE, EMPTY
    }

    /** 可选：由上层按类名/字节提供 owner 标识（例如 jar 路径）。 */
    public interface OwnerResolver {
        String resolve(String internalName, byte[] classBytes);
    }

    /** 验证结果；{@code changedBytes} 无变化时就是调用方传入的原数组。 */
    public record Verification(int removedMethods, byte[] changedBytes, boolean changed,
                               boolean platformPreserved, String detail) {
        public Verification {
            changedBytes = changedBytes == null ? new byte[0] : changedBytes;
            detail = detail == null ? "" : detail;
        }
    }

    private volatile Mode mode;
    private final EmptyMode emptyMode;
    private final OwnerResolver ownerResolver;

    private final AtomicLong transformed = new AtomicLong();
    private final AtomicLong changed = new AtomicLong();
    private final AtomicLong removedMethods = new AtomicLong();
    private final AtomicLong reported = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private volatile String lastDetail = "";

    public MixinHandlerEraser() {
        this(Mode.REPORT, EmptyMode.REMOVE, null);
    }

    public MixinHandlerEraser(String mode) {
        this(Mode.normalize(mode), EmptyMode.REMOVE, null);
    }

    public MixinHandlerEraser(String mode, EmptyMode emptyMode) {
        this(Mode.normalize(mode), emptyMode, null);
    }

    public MixinHandlerEraser(String mode, OwnerResolver ownerResolver) {
        this(Mode.normalize(mode), EmptyMode.REMOVE, ownerResolver);
    }

    public MixinHandlerEraser(Mode mode, EmptyMode emptyMode, OwnerResolver ownerResolver) {
        this.mode = mode == null ? Mode.REPORT : mode;
        this.emptyMode = emptyMode == null ? EmptyMode.REMOVE : emptyMode;
        this.ownerResolver = ownerResolver;
    }

    // ===================== 主入口 =====================

    /** 无 owner jar 上下文：默认按类名/包名匹配；构造时注入 {@link OwnerResolver} 则先解析 owner。 */
    public byte[] transform(byte[] classBytes, Set<String> unauthorizedOwners) {
        String owner = resolveOwner(classBytes);
        return transform(classBytes, owner, unauthorizedOwners);
    }

    private String resolveOwner(byte[] classBytes) {
        OwnerResolver resolver = ownerResolver;
        if (resolver == null || classBytes == null || classBytes.length == 0) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            return resolver.resolve(reader.getClassName(), classBytes);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 按模式处理一个类。
     *
     * @return 有实际改动（enforce）时是新数组；否则严格返回传入的原数组
     */
    public byte[] transform(byte[] classBytes, String ownerJar, Set<String> unauthorizedOwners) {
        if (classBytes == null || classBytes.length == 0) {
            return classBytes;
        }
        try {
            transformed.incrementAndGet();
            ClassReader reader = new ClassReader(classBytes);
            String internalName = reader.getClassName();
            if (isSelf(internalName, ownerJar)
                    || !ownerUnauthorized(internalName, ownerJar, unauthorizedOwners)) {
                skipped.incrementAndGet();
                return classBytes;
            }
            Set<MethodRef> handlers = handlerMethods(reader);
            if (handlers.isEmpty()) {
                skipped.incrementAndGet();
                return classBytes;
            }
            if (mode == Mode.REPORT) {
                reported.addAndGet(handlers.size());
                lastDetail = "report would-remove=" + handlers.size() + " class=" + internalName;
                return classBytes;
            }
            byte[] patched = emptyMode == EmptyMode.EMPTY
                    ? emptyMethods(classBytes, handlers)
                    : removeMethods(classBytes, handlers);
            if (patched == null || patched == classBytes || Arrays.equals(classBytes, patched)) {
                skipped.incrementAndGet();
                return classBytes;
            }
            if (!platformMethodsPreserved(classBytes, patched)) {
                // SURGICAL 路径理论上不可能失败；真失败就宁可不动类，也不交出自伤字节。
                failures.incrementAndGet();
                lastDetail = "platform-bytes-changed class=" + internalName;
                return classBytes;
            }
            changed.incrementAndGet();
            removedMethods.addAndGet(handlers.size());
            lastDetail = "enforce " + (emptyMode == EmptyMode.EMPTY ? "emptied=" : "removed=")
                    + handlers.size() + " class=" + internalName;
            return patched;
        } catch (Throwable failure) {
            failures.incrementAndGet();
            lastDetail = "fail-open " + failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : ": " + failure.getMessage());
            return classBytes;
        }
    }

    /**
     * 验证模式：计算“enforce 会得到什么”，但不改变本实例计数。
     *
     * @return 删除/清空数、变更后字节（无变化时是原数组）、平台方法是否逐字节保持
     */
    public Verification verify(byte[] classBytes, String ownerJar, Set<String> unauthorizedOwners) {
        if (classBytes == null || classBytes.length == 0) {
            return new Verification(0, classBytes, false, true, "empty input");
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            String internalName = reader.getClassName();
            if (isSelf(internalName, ownerJar)
                    || !ownerUnauthorized(internalName, ownerJar, unauthorizedOwners)) {
                return new Verification(0, classBytes, false, true,
                        "owner-authorized class=" + internalName);
            }
            Set<MethodRef> handlers = handlerMethods(reader);
            if (handlers.isEmpty()) {
                return new Verification(0, classBytes, false, true,
                        "no-handler class=" + internalName);
            }
            byte[] patched = emptyMode == EmptyMode.EMPTY
                    ? emptyMethods(classBytes, handlers)
                    : removeMethods(classBytes, handlers);
            if (patched == null) {
                return new Verification(0, classBytes, false, true,
                        "no-change class=" + internalName);
            }
            boolean platform = platformMethodsPreserved(classBytes, patched);
            boolean anyChange = !Arrays.equals(classBytes, patched);
            return new Verification(anyChange ? handlers.size() : 0, patched, anyChange, platform,
                    "verify class=" + internalName + " handlers=" + handlers.size()
                            + " mode=" + emptyMode);
        } catch (Throwable failure) {
            return new Verification(0, classBytes, false, false,
                    "verify-fail-open " + failure.getClass().getSimpleName());
        }
    }

    // ===================== 方法判定 / owner 判定 =====================

    /** 方法名是否属于 Mixin 生成的 handler 命名空间。 */
    public static boolean isHandlerMethod(String name) {
        return name != null
                && (name.startsWith(HANDLER_PREFIX) || name.startsWith(MIXIN_PREFIX));
    }

    /**
     * owner 是否未授权。token 支持：
     * <ul>
     *   <li>{@code *}：任意 owner；</li>
     *   <li>内部类名 {@code com/evil/Mod} 或点号形式 {@code com.evil.Mod}；</li>
     *   <li>包前缀 {@code com/evil/}、{@code com/evil/*}、{@code com.evil.*}；</li>
     *   <li>owner jar 的完整路径或文件名 {@code evilmod.jar}。</li>
     * </ul>
     * 自己的类/自己的 jar 永远不算未授权（SelfExempt E1/E3）。
     */
    public static boolean ownerUnauthorized(String internalName, String ownerJar,
                                            Set<String> unauthorizedOwners) {
        if (unauthorizedOwners == null || unauthorizedOwners.isEmpty()) {
            return false;
        }
        if (internalName != null && SelfExempt.isSelfClass(internalName)) {
            return false;
        }
        if (ownerJar != null && !ownerJar.isBlank()) {
            try {
                Path path = Path.of(ownerJar);
                if (SelfExempt.isSelfJar(path) || SelfExempt.isTrusted(path)) {
                    return false;
                }
            } catch (Throwable ignored) {
                // ownerJar 不是合法路径时按字符串 token 继续匹配。
            }
        }
        String canonical = canonical(internalName);
        String dotted = canonical.replace('/', '.');
        String jar = canonical(ownerJar);
        String jarName = jar;
        int slash = jar.lastIndexOf('/');
        if (slash >= 0) {
            jarName = jar.substring(slash + 1);
        }
        for (String raw : unauthorizedOwners) {
            if (raw == null) {
                continue;
            }
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            if ("*".equals(token)) {
                return true;
            }
            String normalized = canonical(token);
            if (normalized.endsWith("/*")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            if (normalized.endsWith(".*")) {
                normalized = normalized.substring(0, normalized.length() - 1).replace('.', '/');
            }
            if (normalized.endsWith("/")) {
                if (canonical.startsWith(normalized)
                        || dotted.startsWith(normalized.replace('/', '.'))) {
                    return true;
                }
                continue;
            }
            String normalizedDotted = normalized.replace('/', '.');
            if (normalized.equals(canonical) || normalizedDotted.equals(dotted)) {
                return true;
            }
            if (!jar.isEmpty() && (normalized.equals(jar) || normalized.equalsIgnoreCase(jarName))) {
                return true;
            }
            // 包 token（没有 jar 后缀）：按包前缀处理，避免把 com.evil 当成 jar 名。
            if (!normalized.contains(".jar")) {
                if (canonical.startsWith(normalized + "/")
                        || dotted.startsWith(normalizedDotted + ".")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSelf(String internalName, String ownerJar) {
        if (internalName != null && SelfExempt.isSelfClass(internalName)) {
            return true;
        }
        if (ownerJar != null && !ownerJar.isBlank()) {
            try {
                return SelfExempt.isSelfJar(Path.of(ownerJar));
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    private static String canonical(String value) {
        return value == null ? "" : value.trim().replace('\\', '/');
    }

    private Set<MethodRef> handlerMethods(ClassReader reader) {
        Set<MethodRef> handlers = new LinkedHashSet<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (isHandlerMethod(name)) {
                    handlers.add(new MethodRef(name, descriptor));
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return handlers;
    }

    private record MethodRef(String name, String descriptor) {
        String key() {
            return name + descriptor;
        }
    }

    // ===================== classfile 外科手术 =====================

    /** 删除命中方法：未命中的方法原样复制字节。 */
    private static byte[] removeMethods(byte[] bytes, Set<MethodRef> handlers)
            throws IOException {
        ClassFile file = ClassFile.parse(bytes);
        Set<String> keys = new LinkedHashSet<>();
        for (MethodRef ref : handlers) {
            keys.add(ref.key());
        }
        int kept = 0;
        List<ClassFile.RawMethod> survivors = new ArrayList<>();
        for (ClassFile.RawMethod method : file.methods) {
            if (keys.contains(method.key())) {
                continue;
            }
            survivors.add(method);
            kept++;
        }
        if (survivors.size() == file.methods.size()) {
            return bytes;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
        out.write(bytes, 0, file.methodsCountOffset);
        writeU2(out, kept);
        for (ClassFile.RawMethod method : survivors) {
            out.write(bytes, method.start, method.end - method.start);
        }
        if (file.afterMethods < bytes.length) {
            out.write(bytes, file.afterMethods, bytes.length - file.afterMethods);
        }
        return out.toByteArray();
    }

    /** 清空命中方法：保留方法声明，把 Code 属性换成“默认返回值”。 */
    private static byte[] emptyMethods(byte[] bytes, Set<MethodRef> handlers)
            throws IOException {
        ClassFile file = ClassFile.parse(bytes);
        Map<String, MethodRef> keys = new LinkedHashMap<>();
        for (MethodRef ref : handlers) {
            keys.put(ref.key(), ref);
        }
        boolean any = false;
        ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
        out.write(bytes, 0, file.methodsCountOffset);
        writeU2(out, file.methods.size());
        for (ClassFile.RawMethod method : file.methods) {
            MethodRef ref = keys.get(method.key());
            if (ref == null || method.codeAttributeStart < 0) {
                out.write(bytes, method.start, method.end - method.start);
                continue;
            }
            any = true;
            // header + 在 Code 之前的其它属性
            out.write(bytes, method.start, method.codeAttributeStart - method.start);
            byte[] payload = defaultCodePayload(ref.descriptor(), method.maxLocals);
            writeAttribute(out, method.codeNameIndex, payload);
            // Code 之后的其它属性
            out.write(bytes, method.codeAttributeEnd, method.end - method.codeAttributeEnd);
        }
        if (file.afterMethods < bytes.length) {
            out.write(bytes, file.afterMethods, bytes.length - file.afterMethods);
        }
        return any ? out.toByteArray() : bytes;
    }

    private static byte[] defaultCodePayload(String descriptor, int maxLocals) {
        byte[] code = defaultReturnCode(descriptor);
        ByteArrayOutputStream payload = new ByteArrayOutputStream(16);
        writeU2(payload, 1);                 // max_stack
        writeU2(payload, Math.max(0, maxLocals));
        writeU4(payload, code.length);
        payload.write(code, 0, code.length);
        writeU2(payload, 0);                 // exception_table_length
        writeU2(payload, 0);                 // attributes_count
        return payload.toByteArray();
    }

    private static byte[] defaultReturnCode(String descriptor) {
        Type type;
        try {
            type = Type.getReturnType(descriptor);
        } catch (Throwable ignored) {
            type = Type.VOID_TYPE;
        }
        return switch (type.getSort()) {
            case Type.VOID -> new byte[]{(byte) Opcodes.RETURN};
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT ->
                    new byte[]{(byte) Opcodes.ICONST_0, (byte) Opcodes.IRETURN};
            case Type.FLOAT -> new byte[]{(byte) Opcodes.FCONST_0, (byte) Opcodes.FRETURN};
            case Type.LONG -> new byte[]{(byte) Opcodes.LCONST_0, (byte) Opcodes.LRETURN};
            case Type.DOUBLE -> new byte[]{(byte) Opcodes.DCONST_0, (byte) Opcodes.DRETURN};
            default -> new byte[]{(byte) Opcodes.ACONST_NULL, (byte) Opcodes.ARETURN};
        };
    }

    private static void writeAttribute(ByteArrayOutputStream out, int nameIndex, byte[] payload) {
        writeU2(out, nameIndex);
        writeU4(out, payload.length);
        out.write(payload, 0, payload.length);
    }

    private static void writeU2(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeU4(ByteArrayOutputStream out, long value) {
        out.write((int) ((value >>> 24) & 0xFF));
        out.write((int) ((value >>> 16) & 0xFF));
        out.write((int) ((value >>> 8) & 0xFF));
        out.write((int) (value & 0xFF));
    }

    // ===================== 逐字节校验 =====================

    /**
     * 非 handler 方法是否全部逐字节保持：每个非 handler 方法在 patched 中必须存在，
     * 且有 Code 时其 Code 属性 payload 必须与原始完全相同。
     */
    public static boolean platformMethodsPreserved(byte[] original, byte[] patched) {
        if (original == null || patched == null) {
            return false;
        }
        try {
            ClassFile before = ClassFile.parse(original);
            ClassFile after = ClassFile.parse(patched);
            Map<String, ClassFile.RawMethod> patchedMethods = new LinkedHashMap<>();
            for (ClassFile.RawMethod method : after.methods) {
                patchedMethods.put(method.key(), method);
            }
            for (ClassFile.RawMethod method : before.methods) {
                if (isHandlerMethod(method.name)) {
                    continue;
                }
                ClassFile.RawMethod counterpart = patchedMethods.get(method.key());
                if (counterpart == null) {
                    return false;
                }
                if (method.codeAttributeStart < 0) {
                    continue;
                }
                byte[] a = method.codePayload(original);
                byte[] b = counterpart.codePayload(patched);
                if (!Arrays.equals(a, b)) {
                    return false;
                }
            }
            return true;
        } catch (Throwable broken) {
            return false;
        }
    }

    /** 取一个方法原始 Code 属性 payload（含 max_stack/max_locals/code/...）；没有返回 null。 */
    public static byte[] methodCode(byte[] classBytes, String name, String descriptor) {
        if (classBytes == null || name == null) {
            return null;
        }
        try {
            ClassFile file = ClassFile.parse(classBytes);
            String wanted = name + (descriptor == null ? "" : descriptor);
            for (ClassFile.RawMethod method : file.methods) {
                if (method.key().equals(wanted)) {
                    return method.codePayload(classBytes);
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** ASM 方法名清单（测试/诊断；不含构造器区分）。 */
    public static List<String> methodNames(byte[] classBytes) {
        if (classBytes == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        try {
            ClassReader reader = new ClassReader(classBytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    names.add(name + descriptor);
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (Throwable ignored) {
            return List.of();
        }
        return names;
    }

    // ===================== 状态 =====================

    public Mode mode() {
        return mode;
    }

    /** 热切换档位（策略层每个 tick 可改）。 */
    public void setMode(String mode) {
        this.mode = Mode.normalize(mode);
    }

    public EmptyMode emptyMode() {
        return emptyMode;
    }

    public long transformedCount() {
        return transformed.get();
    }

    public long changedCount() {
        return changed.get();
    }

    public long removedMethodTotal() {
        return removedMethods.get();
    }

    public long reportedMethodTotal() {
        return reported.get();
    }

    public long skippedCount() {
        return skipped.get();
    }

    public long failureCount() {
        return failures.get();
    }

    public String lastDetail() {
        return lastDetail;
    }

    public void resetForTest() {
        transformed.set(0);
        changed.set(0);
        removedMethods.set(0);
        reported.set(0);
        skipped.set(0);
        failures.set(0);
        lastDetail = "";
    }

    public String statusLine() {
        return "mixineraser mode=" + mode.name().toLowerCase(Locale.ROOT)
                + "/" + emptyMode.name().toLowerCase(Locale.ROOT)
                + " transformed=" + transformed.get()
                + " changed=" + changed.get()
                + " removed=" + removedMethods.get()
                + " reported=" + reported.get()
                + " skipped=" + skipped.get()
                + " failures=" + failures.get();
    }

    /** 进程级只读状态（不创建全局执行器；未实例化时给稳定零值）。 */
    public static String status() {
        return "mixineraser mode=report/remove transformed=0 changed=0"
                + " removed=0 reported=0 skipped=0 failures=0";
    }

    /** {@link #status()} 的语义别名。 */
    public static String describe() {
        return status();
    }

    // ===================== classfile 解析器 =====================

    /**
     * 只解析到“方法表可定位”的程度：常量池 UTF8、方法起止偏移、Code 属性偏移、
     * max_locals、类属性起点。字段/方法属性整体保留原始字节。
     */
    private static final class ClassFile {

        final int methodsCountOffset;
        final List<RawMethod> methods;
        final int afterMethods;

        private ClassFile(int methodsCountOffset, List<RawMethod> methods, int afterMethods) {
            this.methodsCountOffset = methodsCountOffset;
            this.methods = methods;
            this.afterMethods = afterMethods;
        }

        static ClassFile parse(byte[] bytes) throws IOException {
            if (bytes == null || bytes.length < 10) {
                throw new IOException("class-too-short");
            }
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (in.readInt() != 0xCAFEBABE) {
                    throw new IOException("bad-magic");
                }
                in.readUnsignedShort(); // minor
                in.readUnsignedShort(); // major
                int cpCount = in.readUnsignedShort();
                String[] utf8 = new String[cpCount];
                for (int i = 1; i < cpCount; i++) {
                    int tag = in.readUnsignedByte();
                    switch (tag) {
                        case 1 -> utf8[i] = in.readUTF();
                        case 3, 4 -> in.skipNBytes(4);
                        case 5, 6 -> {
                            in.skipNBytes(8);
                            i++;
                        }
                        case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                        case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                        case 15 -> in.skipNBytes(3);
                        default -> throw new IOException("constant-pool-tag:" + tag);
                    }
                }
                in.readUnsignedShort(); // access
                in.readUnsignedShort(); // this
                in.readUnsignedShort(); // super
                int interfaces = in.readUnsignedShort();
                in.skipNBytes((long) interfaces * 2L);

                int fields = in.readUnsignedShort();
                for (int i = 0; i < fields; i++) {
                    in.readUnsignedShort(); // access
                    in.readUnsignedShort(); // name
                    in.readUnsignedShort(); // desc
                    skipAttributes(in);
                }

                int methodsCountOffset = position(bytes, in);
                int methodCount = in.readUnsignedShort();
                List<RawMethod> methods = new ArrayList<>(methodCount);
                for (int i = 0; i < methodCount; i++) {
                    int start = position(bytes, in);
                    in.readUnsignedShort(); // access
                    String name = utf8At(utf8, in.readUnsignedShort());
                    String descriptor = utf8At(utf8, in.readUnsignedShort());
                    int attributes = in.readUnsignedShort();
                    int codeAttributeStart = -1;
                    int codeAttributeEnd = -1;
                    int codeNameIndex = -1;
                    int maxLocals = 0;
                    for (int a = 0; a < attributes; a++) {
                        int attributeStart = position(bytes, in);
                        int nameIndex = in.readUnsignedShort();
                        long length = Integer.toUnsignedLong(in.readInt());
                        String attributeName = utf8At(utf8, nameIndex);
                        boolean code = "Code".equals(attributeName);
                        if (code) {
                            if (length < 4L) {
                                throw new IOException("short-code-attribute");
                            }
                            codeAttributeStart = attributeStart;
                            codeNameIndex = nameIndex;
                            in.readUnsignedShort(); // max_stack
                            maxLocals = in.readUnsignedShort();
                            in.skipNBytes(length - 4L);
                        } else {
                            in.skipNBytes(length);
                        }
                        int end = position(bytes, in);
                        if (code && codeAttributeEnd < 0) {
                            codeAttributeEnd = end;
                        }
                    }
                    int end = position(bytes, in);
                    methods.add(new RawMethod(name == null ? "" : name,
                            descriptor == null ? "" : descriptor, start, end,
                            codeAttributeStart, codeAttributeEnd, codeNameIndex, maxLocals));
                }
                int afterMethods = position(bytes, in);
                return new ClassFile(methodsCountOffset, methods, afterMethods);
            }
        }

        private static void skipAttributes(DataInputStream in) throws IOException {
            int count = in.readUnsignedShort();
            for (int i = 0; i < count; i++) {
                in.readUnsignedShort();
                long length = Integer.toUnsignedLong(in.readInt());
                in.skipNBytes(length);
            }
        }

        private static int position(byte[] bytes, DataInputStream in) throws IOException {
            return bytes.length - in.available();
        }

        private static String utf8At(String[] pool, int index) {
            return index > 0 && index < pool.length ? pool[index] : null;
        }

        private record RawMethod(String name, String descriptor, int start, int end,
                                 int codeAttributeStart, int codeAttributeEnd,
                                 int codeNameIndex, int maxLocals) {

            String key() {
                return name + descriptor;
            }

            byte[] codePayload(byte[] classBytes) {
                if (codeAttributeStart < 0 || codeAttributeEnd <= codeAttributeStart) {
                    return null;
                }
                // 跳过 name_index(2) + length(4)，取 Code 属性载荷。
                int payloadStart = codeAttributeStart + 6;
                if (payloadStart > codeAttributeEnd) {
                    return null;
                }
                return Arrays.copyOfRange(classBytes, payloadStart, codeAttributeEnd);
            }
        }
    }
}
