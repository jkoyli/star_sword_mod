package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>P4-F6a 字段写入闸门</b>：用 ASM 扫描 {@code PUTFIELD}，找出写
 * {@code IEventBus} / {@code RemovalReason}（以及可配置 owner 前缀）的指令。
 *
 * <h2>report</h2>
 * <p>{@link #analyze(byte[], String, Set)} 只读返回全部相关写入：字段 owner/name/desc、
 * 写入方类/方法、是否命中目标、是否被允许、原因。状态计数与 {@link Analysis#summary()}。
 *
 * <h2>enforce</h2>
 * <p>{@link #process(byte[], String, Set, BytecodeSink)} 只对<b>未授权写入方</b>的类做改写：
 * 把目标 {@code PUTFIELD} 换成 {@code POP2}（宽值 long/double 用两次），把栈上的
 * objectref+value 丢掉，语义等于“这次写入不存在”。本类不直接写文件/类加载器，改写后的
 * 字节必须交给注入的 {@link BytecodeSink}；sink 拒绝则原样返回，实现 fail-open。
 *
 * <p>自写永远允许：写入方类属于本模组包，或 owner jar 就是本 jar/agent（SelfExempt
 * E1/E3），即使它出现在未授权 token 集合里也不改写。平台/trust 写入方同样放行。
 *
 * <p>PUTFIELD 消费两个栈元素，替换成 POP2 后栈形状不变，因此不需要重算 StackMapTable；
 * ASM 只重算 max_stack（{@link ClassWriter#COMPUTE_MAXS}）。
 */
public final class FieldWriteGuard {

    /** IEventBus 字段描述符。 */
    public static final String IEVENTBUS_DESCRIPTOR =
            "Lnet/minecraftforge/eventbus/api/IEventBus;";
    /** RemovalReason 字段描述符片段（1.20.1 常为 Entity$RemovalReason）。 */
    public static final String REMOVAL_REASON_TOKEN = "RemovalReason";

    /** 策略/系统属性名。 */
    public static final String PROP_MODE = "star_sword.fieldwrite";

    /** 平台写入方前缀：不当作“未授权”。 */
    private static final String[] PLATFORM_PREFIXES = {
            "java/", "javax/", "jdk/", "sun/",
            "net/minecraft/", "net/minecraftforge/", "cpw/mods/",
            "org/spongepowered/", "com/mojang/", "org/lwjgl/"
    };

    /** 运行模式。 */
    public enum Mode {
        REPORT, ENFORCE;

        public static Mode normalize(String raw) {
            return raw != null && "enforce".equalsIgnoreCase(raw.trim()) ? ENFORCE : REPORT;
        }
    }

    /** 可配置目标集合。 */
    public static final class Config {
        /** 字段 owner 的类名前缀（内部名，例如 {@code com/example/}）。 */
        public List<String> fieldOwnerPrefixes = new ArrayList<>();
        /** 字段 owner 类名中包含的 token（默认 IEventBus / RemovalReason）。 */
        public List<String> fieldOwnerTokens = new ArrayList<>(
                List.of("IEventBus", REMOVAL_REASON_TOKEN));
        /** 字段描述符中包含的 token。 */
        public List<String> descriptorTokens = new ArrayList<>(
                List.of(IEVENTBUS_DESCRIPTOR, REMOVAL_REASON_TOKEN));
        /** 额外允许的写入方类前缀（平台语义）。 */
        public List<String> platformWriterPrefixes = new ArrayList<>(List.of(PLATFORM_PREFIXES));
    }

    /** 改写结果接收器：返回 {@code true} 表示接受并落盘，{@code false} 表示拒绝。 */
    @FunctionalInterface
    public interface BytecodeSink {
        boolean accept(BytecodePatch patch);
    }

    /** 一次 enforce 改写的完整证据包。 */
    public record BytecodePatch(String className, String ownerJar,
                                byte[] originalBytes, byte[] patchedBytes,
                                List<Write> strippedWrites) {
        public BytecodePatch {
            originalBytes = originalBytes == null ? new byte[0] : originalBytes;
            patchedBytes = patchedBytes == null ? new byte[0] : patchedBytes;
            strippedWrites = strippedWrites == null ? List.of() : List.copyOf(strippedWrites);
        }

        public int strippedCount() {
            return strippedWrites.size();
        }
    }

    /** 一条 PUTFIELD 证据。 */
    public record Write(String writerClass, String writerMethod, String writerDescriptor,
                        String fieldOwner, String fieldName, String fieldDescriptor,
                        int opcode, boolean target, boolean allowed, String reason) {

        public Write {
            writerClass = nullSafe(writerClass);
            writerMethod = nullSafe(writerMethod);
            writerDescriptor = nullSafe(writerDescriptor);
            fieldOwner = nullSafe(fieldOwner);
            fieldName = nullSafe(fieldName);
            fieldDescriptor = nullSafe(fieldDescriptor);
            reason = nullSafe(reason);
        }

        public boolean stripped() {
            return target && !allowed;
        }

        public String logLine() {
            return "fieldwrite class=" + writerClass
                    + " method=" + writerMethod + writerDescriptor
                    + " field=" + fieldOwner + "." + fieldName + ":" + fieldDescriptor
                    + " target=" + target
                    + " allowed=" + allowed
                    + " reason=" + reason;
        }

        private static String nullSafe(String value) {
            return value == null ? "" : value;
        }
    }

    /** 一个类的分析结果。 */
    public record Analysis(String className, String ownerJar, List<Write> writes,
                           int targetWrites, int unauthorizedWrites, int allowedWrites,
                           boolean failOpen, String detail) {

        public Analysis {
            className = className == null ? "" : className;
            ownerJar = ownerJar == null ? "" : ownerJar;
            writes = writes == null ? List.of() : List.copyOf(writes);
            detail = detail == null ? "" : detail;
        }

        public boolean hasUnauthorizedWrites() {
            return unauthorizedWrites > 0;
        }

        public List<Write> targetWriteList() {
            List<Write> out = new ArrayList<>();
            for (Write write : writes) {
                if (write.target()) {
                    out.add(write);
                }
            }
            return Collections.unmodifiableList(out);
        }

        public List<String> logLines() {
            List<String> lines = new ArrayList<>(writes.size());
            for (Write write : writes) {
                lines.add(write.logLine());
            }
            return Collections.unmodifiableList(lines);
        }

        public String summary() {
            return "fieldwrite.analysis class=" + className
                    + " owner=" + ownerJar
                    + " writes=" + writes.size()
                    + " target=" + targetWrites
                    + " unauthorized=" + unauthorizedWrites
                    + " allowed=" + allowedWrites
                    + (failOpen ? " failOpen=" + detail : "");
        }
    }

    private final Config config;
    private volatile Mode mode;

    private final AtomicLong analyzed = new AtomicLong();
    private final AtomicLong writesSeen = new AtomicLong();
    private final AtomicLong targetWrites = new AtomicLong();
    private final AtomicLong unauthorizedWrites = new AtomicLong();
    private final AtomicLong strippedWrites = new AtomicLong();
    private final AtomicLong sinkAccepted = new AtomicLong();
    private final AtomicLong sinkRejected = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();

    public FieldWriteGuard() {
        this(new Config(), Mode.REPORT);
    }

    public FieldWriteGuard(String mode) {
        this(new Config(), Mode.normalize(mode));
    }

    public FieldWriteGuard(Config config, String mode) {
        this(config, Mode.normalize(mode));
    }

    public FieldWriteGuard(Config config, Mode mode) {
        this.config = config == null ? new Config() : config;
        this.mode = mode == null ? Mode.REPORT : mode;
    }

    // ===================== report =====================

    /** 只读分析；任何异常都返回 fail-open 的空结果。 */
    public Analysis analyze(byte[] classBytes, String ownerJar,
                            Set<String> unauthorizedWriters) {
        if (classBytes == null || classBytes.length == 0) {
            failures.incrementAndGet();
            return new Analysis("", ownerJar, List.of(), 0, 0, 0, true, "empty input");
        }
        String className = "";
        try {
            ClassReader reader = new ClassReader(classBytes);
            final String actualName = reader.getClassName();
            className = actualName;
            boolean ownerAllowed = writerAllowed(actualName, ownerJar);
            boolean unauthorized = !ownerAllowed
                    && ownerMatches(actualName, ownerJar, unauthorizedWriters);
            // 不在未授权集合里的写入方等价于“已授权”，只报告不改写。
            boolean permit = ownerAllowed || !unauthorized;
            String baseReason = ownerAllowed ? allowedReason(actualName, ownerJar)
                    : (unauthorized ? "unauthorized-writer" : "writer-authorized");

            List<Write> writes = new ArrayList<>();
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitFieldInsn(int opcode, String owner, String fieldName,
                                                   String fieldDescriptor) {
                            if (opcode == Opcodes.PUTFIELD) {
                                boolean target = isTarget(owner, fieldName, fieldDescriptor);
                                writes.add(new Write(actualName, name, descriptor,
                                        owner, fieldName, fieldDescriptor, opcode,
                                        target, target && permit, baseReason));
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

            int targetCount = 0;
            int unauthorizedCount = 0;
            int allowedCount = 0;
            for (Write write : writes) {
                if (!write.target()) {
                    continue;
                }
                targetCount++;
                if (write.allowed()) {
                    allowedCount++;
                } else {
                    unauthorizedCount++;
                }
            }
            analyzed.incrementAndGet();
            writesSeen.addAndGet(writes.size());
            targetWrites.addAndGet(targetCount);
            unauthorizedWrites.addAndGet(unauthorizedCount);
            return new Analysis(className, ownerJar, writes, targetCount,
                    unauthorizedCount, allowedCount, false, "");
        } catch (Throwable failure) {
            failures.incrementAndGet();
            return new Analysis(className, ownerJar, List.of(), 0, 0, 0, true,
                    failure.getClass().getSimpleName());
        }
    }

    // ===================== enforce =====================

    /** analyze 的语义别名：report 只读清单。 */
    public Analysis report(byte[] classBytes, String ownerJar,
                           Set<String> unauthorizedWriters) {
        return analyze(classBytes, ownerJar, unauthorizedWriters);
    }

    /** 按构造模式处理。report 返回原数组；enforce 只有在 sink 接受时才返回新数组。 */
    public byte[] process(byte[] classBytes, String ownerJar,
                          Set<String> unauthorizedWriters, BytecodeSink sink) {
        if (classBytes == null || classBytes.length == 0) {
            return classBytes;
        }
        try {
            Analysis analysis = analyze(classBytes, ownerJar, unauthorizedWriters);
            if (analysis.failOpen() || !analysis.hasUnauthorizedWrites()) {
                skipped.incrementAndGet();
                return classBytes;
            }
            if (mode == Mode.REPORT) {
                skipped.incrementAndGet();
                return classBytes;
            }
            if (sink == null) {
                failures.incrementAndGet();
                return classBytes;
            }
            int[] stripped = {0};
            ClassReader reader = new ClassReader(classBytes);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor delegate = super.visitMethod(access, name, descriptor,
                            signature, exceptions);
                    if (delegate == null) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9, delegate) {
                        @Override
                        public void visitFieldInsn(int opcode, String owner, String fieldName,
                                                   String fieldDescriptor) {
                            if (opcode == Opcodes.PUTFIELD
                                    && isTarget(owner, fieldName, fieldDescriptor)) {
                                // PUTFIELD 弹出 objectref + value；POP2 恰好两槽，
                                // 宽值（J/D）分成两次 POP2。
                                if ("J".equals(fieldDescriptor)
                                        || "D".equals(fieldDescriptor)) {
                                    super.visitInsn(Opcodes.POP2);
                                    super.visitInsn(Opcodes.POP2);
                                } else {
                                    super.visitInsn(Opcodes.POP2);
                                }
                                stripped[0]++;
                                return;
                            }
                            super.visitFieldInsn(opcode, owner, fieldName, fieldDescriptor);
                        }
                    };
                }
            };
            reader.accept(visitor, 0);
            if (stripped[0] == 0) {
                skipped.incrementAndGet();
                return classBytes;
            }
            byte[] patched = writer.toByteArray();
            if (patched == null || patched.length == 0) {
                failures.incrementAndGet();
                return classBytes;
            }
            List<Write> strippedWrites = new ArrayList<>();
            for (Write write : analysis.writes()) {
                if (write.stripped()) {
                    strippedWrites.add(write);
                }
            }
            BytecodePatch patch = new BytecodePatch(analysis.className(), ownerJar,
                    classBytes, patched, strippedWrites);
            boolean accepted;
            try {
                accepted = sink.accept(patch);
            } catch (Throwable sinkFailure) {
                failures.incrementAndGet();
                return classBytes;
            }
            if (!accepted) {
                sinkRejected.incrementAndGet();
                return classBytes;
            }
            sinkAccepted.incrementAndGet();
            strippedWrites(stripped[0]);
            return patched;
        } catch (Throwable failure) {
            failures.incrementAndGet();
            return classBytes;
        }
    }

    private void strippedWrites(int count) {
        strippedWrites.addAndGet(count);
    }

    /** 语义别名：enforce 模式处理。 */
    public byte[] enforce(byte[] classBytes, String ownerJar,
                          Set<String> unauthorizedWriters, BytecodeSink sink) {
        return process(classBytes, ownerJar, unauthorizedWriters, sink);
    }

    // ===================== 目标 / 授权判定 =====================

    /** 该字段写入是否命中目标（默认 IEventBus / RemovalReason + 可配置 owner 前缀）。 */
    public boolean isTarget(String fieldOwner, String fieldName, String fieldDescriptor) {
        String owner = fieldOwner == null ? "" : fieldOwner;
        String descriptor = fieldDescriptor == null ? "" : fieldDescriptor;
        if (config.fieldOwnerPrefixes != null) {
            for (String prefix : config.fieldOwnerPrefixes) {
                if (prefix != null && !prefix.isBlank() && owner.startsWith(prefix)) {
                    return true;
                }
            }
        }
        if (config.fieldOwnerTokens != null) {
            for (String token : config.fieldOwnerTokens) {
                if (token != null && !token.isBlank() && owner.contains(token)) {
                    return true;
                }
            }
        }
        if (config.descriptorTokens != null) {
            for (String token : config.descriptorTokens) {
                if (token != null && !token.isBlank() && descriptor.contains(token)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 写入方是否被允许（自己/trust/平台）。 */
    public boolean writerAllowed(String className, String ownerJar) {
        if (className != null && SelfExempt.isSelfClass(className)) {
            return true;
        }
        if (ownerJar != null && !ownerJar.isBlank()) {
            try {
                Path path = Path.of(ownerJar);
                if (SelfExempt.isSelfJar(path) || SelfExempt.isTrusted(path)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // owner 不是合法路径时按类名前缀继续判。
            }
        }
        String internal = className == null ? "" : className.replace('.', '/');
        if (config.platformWriterPrefixes != null) {
            for (String prefix : config.platformWriterPrefixes) {
                if (prefix != null && !prefix.isBlank() && internal.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private String allowedReason(String className, String ownerJar) {
        if (className != null && SelfExempt.isSelfClass(className)) {
            return "self(E3)";
        }
        if (ownerJar != null && !ownerJar.isBlank()) {
            try {
                Path path = Path.of(ownerJar);
                if (SelfExempt.isSelfJar(path)) {
                    return "self(E1/E2)";
                }
                if (SelfExempt.isTrusted(path)) {
                    return "trusted(W3)";
                }
            } catch (Throwable ignored) {
                // 忽略：下面按平台前缀判。
            }
        }
        return "platform(E6)";
    }

    /** 写入方 owner 是否命中未授权 token 集合（self 已在 writerAllowed 排除）。 */
    public static boolean ownerMatches(String className, String ownerJar,
                                       Set<String> unauthorizedWriters) {
        if (unauthorizedWriters == null || unauthorizedWriters.isEmpty()) {
            return false;
        }
        // 直接调用本工具方法时也保持“自写永远允许”的底线。
        if (className != null && SelfExempt.isSelfClass(className)) {
            return false;
        }
        if (ownerJar != null && !ownerJar.isBlank()) {
            try {
                Path path = Path.of(ownerJar);
                if (SelfExempt.isSelfJar(path) || SelfExempt.isTrusted(path)) {
                    return false;
                }
            } catch (Throwable ignored) {
                // 非路径 owner 继续按 token 匹配。
            }
        }
        String internal = className == null ? "" : className.trim().replace('.', '/');
        String dotted = internal.replace('/', '.');
        String jar = ownerJar == null ? "" : ownerJar.trim().replace('\\', '/');
        String jarName = jar;
        int slash = jar.lastIndexOf('/');
        if (slash >= 0) {
            jarName = jar.substring(slash + 1);
        }
        for (String raw : unauthorizedWriters) {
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
            String normalized = token.replace('\\', '/');
            if (normalized.endsWith("/*")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            if (normalized.endsWith(".*")) {
                normalized = normalized.substring(0, normalized.length() - 1).replace('.', '/');
            }
            if (normalized.endsWith("/")) {
                if (internal.startsWith(normalized)
                        || dotted.startsWith(normalized.replace('/', '.'))) {
                    return true;
                }
                continue;
            }
            String normalizedDotted = normalized.replace('/', '.');
            if (normalized.equals(internal) || normalizedDotted.equals(dotted)) {
                return true;
            }
            if (!jar.isEmpty() && (normalized.equals(jar) || normalized.equalsIgnoreCase(jarName))) {
                return true;
            }
            if (!normalized.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                if (internal.startsWith(normalized + "/")
                        || dotted.startsWith(normalizedDotted + ".")) {
                    return true;
                }
            }
        }
        return false;
    }

    // ===================== 状态 =====================

    public Mode mode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = Mode.normalize(mode);
    }

    public Config config() {
        return config;
    }

    public long analyzedCount() {
        return analyzed.get();
    }

    public long writesSeen() {
        return writesSeen.get();
    }

    public long targetWriteTotal() {
        return targetWrites.get();
    }

    public long unauthorizedWriteTotal() {
        return unauthorizedWrites.get();
    }

    public long strippedWriteTotal() {
        return strippedWrites.get();
    }

    public long sinkAcceptedCount() {
        return sinkAccepted.get();
    }

    public long sinkRejectedCount() {
        return sinkRejected.get();
    }

    public long failureCount() {
        return failures.get();
    }

    public long skippedCount() {
        return skipped.get();
    }

    public void resetForTest() {
        analyzed.set(0);
        writesSeen.set(0);
        targetWrites.set(0);
        unauthorizedWrites.set(0);
        strippedWrites.set(0);
        sinkAccepted.set(0);
        sinkRejected.set(0);
        failures.set(0);
        skipped.set(0);
    }

    public String statusLine() {
        return "fieldwrite mode=" + mode.name().toLowerCase(Locale.ROOT)
                + " analyzed=" + analyzed.get()
                + " writes=" + writesSeen.get()
                + " target=" + targetWrites.get()
                + " unauthorized=" + unauthorizedWrites.get()
                + " stripped=" + strippedWrites.get()
                + " sinkOk=" + sinkAccepted.get()
                + " sinkReject=" + sinkRejected.get()
                + " failures=" + failures.get();
    }

    /** 进程级只读状态（不创建全局执行器；未实例化时给稳定零值）。 */
    public static String status() {
        return "fieldwrite mode=report analyzed=0 writes=0 target=0"
                + " unauthorized=0 stripped=0 sinkOk=0 sinkReject=0 failures=0";
    }

    /** {@link #status()} 的语义别名。 */
    public static String describe() {
        return status();
    }
}
