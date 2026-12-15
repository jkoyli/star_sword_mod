package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;

import java.nio.file.Path;
import java.security.CodeSource;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 4-1：F4/F6/F7 的生产调用点（决策层扫描）。
 *
 * <p>本类只做“读已加载类/线程 → 调用既有决策层 → 计数 + 事件”，不安装 hook、不改写
 * 任何类字节（enforce 的字节级动作仍由 agent/native 负责）。report 档（默认）也会产出
 * 计数与事件，由 {@link GuardService} 定期写入 {@code logs/star_sword_guards.status}。
 *
 * <ul>
 *   <li>F6 字段：{@link FieldWriteGuard} 对 mods/ 下未受信任 jar 的类做只读分析；</li>
 *   <li>F4 Mixin：{@link MixinHandlerEraser} 对同类做 report 扫描（统计 handler$/mixin$ 方法）；</li>
 *   <li>F7 渲染：{@link RenderGuard#evaluateAll(GuardSupport.Mode)} 判定已登记槽位；</li>
 *   <li>F6 线程：只对“栈里只有第三方 mod 帧、没有平台/我方帧”的线程调用
 *       {@link ThreadGuard#evaluate(Thread, GuardSupport.Mode, ThreadGuard.Cleanup)}，
 *       默认 off 不动作。</li>
 * </ul>
 *
 * <p>纯 JDK（通过反射取 Instrumentation 已加载类），可在离线测试进程里安全空跑。
 */
public final class GuardProbe {

    /** 每次 tick 最多扫描多少个类（避免 5s 周期里长时间占用守卫线程）。 */
    private static final int CLASS_BUDGET = 24;
    /** 每次 tick 最多评估多少个外来线程。 */
    private static final int THREAD_BUDGET = 32;

    private static final FieldWriteGuard FIELD = new FieldWriteGuard("report");
    private static final MixinHandlerEraser MIXIN = new MixinHandlerEraser("report");
    private static final AtomicLong CLASSES_SEEN = new AtomicLong();
    private static final AtomicLong TICKS = new AtomicLong();
    private static final AtomicLong THREADS_SEEN = new AtomicLong();
    private static final AtomicLong FIELD_FINDINGS = new AtomicLong();
    private static final AtomicLong MIXIN_FINDINGS = new AtomicLong();
    private static final String AGENT_INSTRUMENTATION =
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation";

    private static int classCursor;
    private static volatile String lastDetail = "";

    private GuardProbe() {
    }

    /** GuardService 每 5s 调一次。任何异常都在调用方/本方法内吞掉。 */
    public static void tick() {
        TICKS.incrementAndGet();
        try {
            sweepClasses();
        } catch (Throwable ignored) {
            // fail-open
        }
        try {
            sweepThreads();
        } catch (Throwable ignored) {
            // fail-open
        }
        try {
            GuardSupport.Mode renderMode = GuardSupport.policyMode(
                    "renderguard", GuardSupport.Mode.REPORT);
            RenderGuard.evaluateAll(renderMode);
        } catch (Throwable ignored) {
            // fail-open
        }
    }

    private static void sweepClasses() {
        Class<?>[] loaded = loadedClasses();
        if (loaded == null || loaded.length == 0) {
            return;
        }
        GuardSupport.Mode fieldMode = GuardSupport.policyMode(
                "fieldguard", GuardSupport.Mode.REPORT);
        GuardSupport.Mode mixinMode = GuardSupport.policyMode(
                "mixinguard", GuardSupport.Mode.REPORT);
        FIELD.setMode(fieldMode == GuardSupport.Mode.ENFORCE ? "enforce" : "report");
        MIXIN.setMode(mixinMode == GuardSupport.Mode.ENFORCE ? "enforce" : "report");
        int scanned = 0;
        int span = Math.min(loaded.length, CLASS_BUDGET * 4);
        for (int i = 0; i < span && scanned < CLASS_BUDGET; i++) {
            int idx = Math.floorMod(classCursor + i, loaded.length);
            Class<?> type = loaded[idx];
            if (type == null || type.isArray() || type.isPrimitive() || type.isInterface()) {
                continue;
            }
            String name = type.getName();
            if (SelfExempt.isSelfClass(name) || SelfExempt.isPlatformClass(name)) {
                continue;
            }
            Path owner = ownerJar(type);
            if (owner == null || !GuardSupport.isUnderMods(owner.toString())) {
                continue;
            }
            try {
                if (SelfExempt.isSelfJar(owner) || SelfExempt.isTrusted(owner)) {
                    continue;
                }
            } catch (Throwable ignored) {
                continue;
            }
            byte[] bytes = classBytes(type);
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            scanned++;
            CLASSES_SEEN.incrementAndGet();
            try {
                if (fieldMode != GuardSupport.Mode.OFF) {
                    FieldWriteGuard.Analysis analysis = FIELD.analyze(bytes,
                            owner.toString(), Set.of(owner.toString()));
                    if (analysis.hasUnauthorizedWrites()) {
                        FIELD_FINDINGS.incrementAndGet();
                        lastDetail = "fieldguard class=" + name + " " + analysis.summary();
                        GuardSupport.emit("fieldguard.report", "class=" + name
                                + " owner=" + owner.getFileName() + " " + analysis.summary());
                    }
                }
            } catch (Throwable ignored) {
                // 单个类失败不中断扫描
            }
            try {
                if (mixinMode != GuardSupport.Mode.OFF) {
                    MixinHandlerEraser.Verification check =
                            MIXIN.verify(bytes, owner.toString(), Set.of(owner.toString()));
                    if (check.removedMethods() > 0) {
                        MIXIN_FINDINGS.incrementAndGet();
                        lastDetail = "mixinguard class=" + name
                                + " handlers=" + check.removedMethods();
                        GuardSupport.emit("mixinguard.report", "class=" + name
                                + " owner=" + owner.getFileName()
                                + " handlers=" + check.removedMethods());
                    }
                    // report 模式调用 transform 只累计计数并返回原数组（不改字节）。
                    MIXIN.transform(bytes, owner.toString(), Set.of(owner.toString()));
                }
            } catch (Throwable ignored) {
                // 单个类失败不中断扫描
            }
        }
        classCursor = loaded.length == 0 ? 0 : Math.floorMod(classCursor + span, loaded.length);
    }

    private static void sweepThreads() {
        GuardSupport.Mode mode = GuardSupport.policyMode(
                "threadguard", GuardSupport.Mode.OFF);
        Map<Thread, StackTraceElement[]> traces = Thread.getAllStackTraces();
        int evaluated = 0;
        for (Map.Entry<Thread, StackTraceElement[]> entry : traces.entrySet()) {
            if (evaluated >= THREAD_BUDGET) {
                break;
            }
            Thread thread = entry.getKey();
            if (thread == null || !thread.isAlive()) {
                continue;
            }
            if (!isForeignModThread(thread, entry.getValue())) {
                continue;
            }
            evaluated++;
            THREADS_SEEN.incrementAndGet();
            ThreadGuard.evaluate(thread, mode, ThreadGuard.Cleanup.DEFAULT);
        }
    }

    /**
     * 只把“栈中没有任何平台/我方帧，且至少有一帧来自 mods/ 下未受信任 jar”的线程当成
     * 外来模组线程；这样服务端主线程/客户端主线程（栈里必然有 net.minecraft 帧）不会被
     * threadguard=interrupt 误伤。
     */
    private static boolean isForeignModThread(Thread thread, StackTraceElement[] stack) {
        if (stack == null || stack.length == 0) {
            return false;
        }
        boolean foreign = false;
        ClassLoader loader = thread.getContextClassLoader();
        if (loader == null) {
            loader = GuardProbe.class.getClassLoader();
        }
        for (StackTraceElement frame : stack) {
            String name = frame.getClassName();
            if (name == null || name.isEmpty()) {
                continue;
            }
            if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                    || name.startsWith("sun.") || name.startsWith("com.sun.")
                    || SelfExempt.isSelfClass(name) || SelfExempt.isPlatformClass(name)) {
                return false;
            }
            try {
                Class<?> type = Class.forName(name, false, loader);
                Path owner = ownerJar(type);
                if (owner != null && GuardSupport.isUnderMods(owner.toString())
                        && !SelfExempt.isSelfJar(owner) && !SelfExempt.isTrusted(owner)) {
                    foreign = true;
                }
            } catch (Throwable ignored) {
                // 解析不到类时继续看下一帧
            }
        }
        return foreign;
    }

    private static Class<?>[] loadedClasses() {
        try {
            Class<?> helper = Class.forName(AGENT_INSTRUMENTATION, false,
                    GuardProbe.class.getClassLoader());
            Object result = helper.getMethod("loadedClasses").invoke(null);
            return result instanceof Class<?>[] classes ? classes : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Path ownerJar(Class<?> type) {
        try {
            CodeSource source = type.getProtectionDomain() == null
                    ? null : type.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            return Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] classBytes(Class<?> type) {
        try {
            String resource = type.getName().replace('.', '/') + ".class";
            ClassLoader loader = type.getClassLoader();
            if (loader == null) {
                return null;
            }
            try (java.io.InputStream in = loader.getResourceAsStream(resource)) {
                return in == null ? null : in.readAllBytes();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 一行可读状态（进 GuardService.statusLine 与落盘文件）。 */
    public static String status() {
        return "probe ticks=" + TICKS.get()
                + " classes=" + CLASSES_SEEN.get()
                + " fieldFindings=" + FIELD_FINDINGS.get()
                + " mixinFindings=" + MIXIN_FINDINGS.get()
                + " threads=" + THREADS_SEEN.get()
                + " field={" + FIELD.mode() + " analyzed=" + FIELD.analyzedCount()
                + " targetWrites=" + FIELD.targetWriteTotal()
                + " unauthorized=" + FIELD.unauthorizedWriteTotal() + "}"
                + " mixin={" + MIXIN.mode() + " transformed=" + MIXIN.transformedCount()
                + " reported=" + MIXIN.reportedMethodTotal() + "}"
                + (lastDetail.isEmpty() ? "" : " last=\"" + lastDetail + "\"");
    }

    /** 测试隔离。 */
    public static void resetForTest() {
        classCursor = 0;
        CLASSES_SEEN.set(0);
        TICKS.set(0);
        THREADS_SEEN.set(0);
        FIELD_FINDINGS.set(0);
        MIXIN_FINDINGS.set(0);
        lastDetail = "";
    }
}
