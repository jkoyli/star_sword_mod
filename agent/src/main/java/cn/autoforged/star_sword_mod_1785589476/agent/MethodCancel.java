package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javassist.ClassClassPath;
import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtMethod;
import javassist.LoaderClassPath;

/**
 * <b>通用"取消指定方法"原语</b>：在 S3′ 已有的补丁件上做最小扩展。
 *
 * <p>复用关系（不另写一套注入接口）：
 * <ul>
 *   <li>{@link MethodCancelSpec} —— spec 解析（class/method/desc/sha256/mode=cancel）；</li>
 *   <li>{@link S3Baseline#acquire(String, CodeSource, String, String)} —— 基线 = CodeSource
 *       整类字节 + native applydump 的当前方法字节逐字节校验；</li>
 *   <li>{@link S3QuarantinePatch#patchMethodReturnDefault(byte[], String, String)} —— 只重写
 *       目标方法的 Code（同名重载按描述符区分），产出过 {@link ClassStructure}。</li>
 * </ul>
 *
 * <h2>两条执行路径</h2>
 * <ol>
 *   <li><b>已加载类</b>：必须拿到 CodeSource 基线 + applydump 校验，整类 SHA-256 与 spec 相等，
 *       才 {@code redefineClasses}；任何一步失败都 skip（fail-open），不"尽力而为"。</li>
 *   <li><b>尚未加载的类</b>：注册 {@code ClassFileTransformer}；加载期没有"当前已应用字节"，
 *       因此以<b>整类字节的完整 SHA-256</b> 作为版本锁（spec 的 {@code sha256} 就是它），
 *       指纹不符立即放弃。这条路径只改目标方法体。</li>
 * </ol>
 *
 * <p><b>默认关</b>：没有 {@code methodcancel=<spec>} 参数或 accel 开关为 {@code off} 时完全不注册。
 */
public final class MethodCancel implements ClassFileTransformer {

    /** 一键关（保证层不依赖它）。agent 与客户端读同一个属性。 */
    public static final String PROP_ACCEL = "star_sword.deathtrap.accel";

    private final Instrumentation instrumentation;
    private final Map<String, MethodCancelSpec.Entry> byClass = new HashMap<>();
    private final MappingTable mapping;
    private final Set<String> applied = ConcurrentHashMap.newKeySet();
    private final Set<String> rejectedLogged = ConcurrentHashMap.newKeySet();
    private volatile boolean loggedDisabled;

    /**
     * 发送侧取证（2026-12-13）：被取消的方法仍会被调用，只是方法体变成 return default。
     * 在改写后的方法入口插一条 hit 探针，accel=on 时计数应当为 0（或计数 &gt;0 但页面未发出，
     * 说明"调用发生了、被我们取消"）。日志格式固定：{@code methodcancel.hit site=<caller>}。
     */
    private static final AtomicLong HIT_COUNT = new AtomicLong();

    private MethodCancel(Instrumentation instrumentation, List<MethodCancelSpec.Entry> entries,
                         MappingTable mapping) {
        this.instrumentation = instrumentation;
        this.mapping = mapping == null ? MappingTable.empty() : mapping;
        for (MethodCancelSpec.Entry entry : entries) {
            byClass.put(entry.className(), entry);
        }
    }

    /** 加速器总开关是否被人为关闭。 */
    public static boolean accelOff() {
        String value = System.getProperty(PROP_ACCEL, "on");
        return "off".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)
                || "0".equals(value);
    }

    /**
     * 发送侧入口探针：由被改写方法的第一条指令调用。它不是产品判据，只记计数与调用点。
     * 同一个方法被反复调用时按 1/10/100… 采样打印，避免刷爆日志。
     */
    public static void hit(String target) {
        long n = HIT_COUNT.incrementAndGet();
        if (n <= 10 || n % 100 == 0) {
            AgentLog.infoAlways("methodcancel.hit site=" + callerSite() + " target=" + target
                    + " count=" + n);
        }
    }

    /** 发送侧入口累计次数（accel=on 时应为 0；accel=off 时应 &gt;0）。 */
    public static long hitCount() {
        return HIT_COUNT.get();
    }

    private static String callerSite() {
        try {
            return StackWalker.getInstance().walk(frames -> frames
                    .map(f -> f.getClassName() + "." + f.getMethodName())
                    .filter(n -> !n.startsWith("cn.autoforged.star_sword_mod_1785589476.agent.MethodCancel"))
                    .filter(n -> !n.startsWith("java.lang.reflect."))
                    .filter(n -> !n.startsWith("jdk.internal.reflect."))
                    .filter(n -> !n.startsWith("java.lang.Class."))
                    .findFirst()
                    .orElse("unknown"));
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /**
     * 入口：读 spec、注册加载期变换器、对已加载类各做一次基线校验 + 取消。
     *
     * @param specPath    spec 文件（空 = 关）
     * @param mappingPath named→SRG 映射文件（可空，用内置 fallback）
     */
    public static void install(Instrumentation instrumentation, String specPath, String mappingPath) {
        if (instrumentation == null) {
            return;
        }
        if (specPath == null || specPath.isBlank()) {
            AgentLog.info("methodcancel.disabled reason=noSpec（加速器默认关）");
            return;
        }
        if (accelOff()) {
            AgentLog.infoAlways("methodcancel.disabled reason=accel-off（-D" + PROP_ACCEL + "=off）");
            return;
        }
        Path path;
        try {
            path = Paths.get(specPath);
        } catch (Throwable t) {
            AgentLog.warn("methodcancel.disabled reason=badPath spec=" + specPath);
            return;
        }
        MethodCancelSpec.LoadResult spec = MethodCancelSpec.load(path);
        for (String skipped : spec.skipped()) {
            AgentLog.warn("methodcancel.spec.skip " + skipped);
        }
        if (!spec.enabled()) {
            AgentLog.info("methodcancel.disabled reason=" + spec.reason() + " spec=" + specPath);
            return;
        }
        MappingTable mapping = MappingTable.fallback();
        if (mappingPath != null && !mappingPath.isBlank()) {
            MappingTable loaded = MappingTable.load(new File(mappingPath));
            if (loaded != null && !loaded.isEmpty()) {
                mapping = loaded;
            }
        }
        MethodCancel cancel = new MethodCancel(instrumentation, spec.entries(), mapping);
        instrumentation.addTransformer(cancel, true);
        AgentLog.infoAlways("methodcancel.ready entries=" + spec.entries().size()
                + " spec=" + specPath + " channel=" + spec.channel()
                + " packetId=" + spec.packetId()
                + " c2ClassSpecified=" + (spec.packetClass().isEmpty() ? 0 : 1)
                + " c2PrefixSpecified=" + (spec.payloadPrefix().isEmpty() ? 0 : 1)
                + "（C2 默认关；packetId 未证实前不得开启）");
        cancel.applyLoaded();
    }

    // ===================== 已加载类：基线校验后 redefine =====================

    private void applyLoaded() {
        for (Map.Entry<String, MethodCancelSpec.Entry> target : byClass.entrySet()) {
            if (accelOff()) {
                logDisabledOnce();
                return;
            }
            Class<?> loaded = findLoaded(target.getKey());
            if (loaded == null) {
                AgentLog.info("methodcancel.pending class=" + target.getKey()
                        + " reason=notLoaded（等加载期指纹路径）");
                AgentLog.infoAlways(pendingWaitLine(target.getKey()));
                continue;
            }
            try {
                applyToLoaded(loaded, target.getValue());
            } catch (Throwable t) {
                AgentLog.warn("methodcancel.skip class=" + target.getKey()
                        + " reason=" + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
    }

    private void applyToLoaded(Class<?> loaded, MethodCancelSpec.Entry entry) {
        if (applied.contains(entry.className())) {
            return;
        }
        if (!instrumentation.isModifiableClass(loaded)) {
            AgentLog.warn("methodcancel.skip class=" + entry.className() + " reason=notModifiable");
            return;
        }
        CodeSource codeSource = loaded.getProtectionDomain() == null
                ? null : loaded.getProtectionDomain().getCodeSource();
        String method = resolveLoadedMethod(loaded, entry);
        if (method == null) {
            AgentLog.warn("methodcancel.skip class=" + entry.className() + " method=" + entry.method()
                    + " desc=" + entry.desc() + " reason=method-not-found");
            return;
        }
        S3Baseline.Result baseline = S3Baseline.acquire(entry.className(), codeSource,
                method, entry.desc());
        if (!baseline.ok()) {
            AgentLog.warn("methodcancel.skip class=" + entry.className()
                    + " reason=noBaseline:" + baseline.reason());
            if (rejectedLogged.add(entry.className() + "#noBaseline")) {
                AgentLog.warn(baselineStaleLine(entry.className(), entry.method(), entry.sha256(),
                        baselineStaleActual(baseline), baseline.reason()));
            }
            return;
        }
        String actualSha = S3Baseline.sha256Hex(baseline.classBytes());
        if (!entry.sha256().equals(actualSha)) {
            AgentLog.warn("methodcancel.skip class=" + entry.className()
                    + " method=" + method + " reason=sha-mismatch shaMatch=false"
                    + " expected=" + entry.sha256() + " actual=" + actualSha);
            if (rejectedLogged.add(entry.className())) {
                AgentLog.warn(shaMismatchStaleLine(entry.className(), method, entry.sha256(),
                        actualSha));
            }
            return;
        }
        S3QuarantinePatch.Result patch = S3QuarantinePatch.patchMethodReturnDefault(
                baseline.classBytes(), method, entry.desc());
        if (!patch.ok()) {
            AgentLog.warn("methodcancel.skip class=" + entry.className()
                    + " reason=patch:" + patch.reason());
            return;
        }
        try {
            byte[] patched = injectHitHook(patch.patched(), entry.className(), method, entry.desc(),
                    loaded.getClassLoader());
            if (patched == null) {
                patched = patch.patched();
            }
            instrumentation.redefineClasses(new ClassDefinition(loaded, patched));
        } catch (Throwable t) {
            AgentLog.warn("methodcancel.skip class=" + entry.className()
                    + " reason=redefine:" + t.getClass().getSimpleName());
            return;
        }
        applied.add(entry.className());
        AgentLog.infoAlways("methodcancel.applied class=" + entry.className()
                + " method=" + method + " desc=" + entry.desc()
                + " shaMatch=true site=redefine baseline=" + baseline.source()
                + " sha12=" + baseline.sha12());
    }

    // ===================== 加载期：整类 SHA-256 版本锁 =====================

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (classfileBuffer == null || className == null) {
            return null;
        }
        String dot = className.replace('/', '.');
        MethodCancelSpec.Entry entry = byClass.get(dot);
        if (entry == null) {
            return null;
        }
        if (accelOff()) {
            logDisabledOnce();
            return null;
        }
        if (classBeingRedefined != null || applied.contains(dot)) {
            return null; // 已由 redefine 路径处理，避免二次改写
        }
        String actualSha = S3Baseline.sha256Hex(classfileBuffer);
        if (!entry.sha256().equals(actualSha)) {
            if (rejectedLogged.add(dot)) {
                AgentLog.warn("methodcancel.skip class=" + dot
                        + " reason=sha-mismatch shaMatch=false"
                        + " expected=" + entry.sha256() + " actual=" + actualSha);
                AgentLog.warn(shaMismatchStaleLine(dot, entry.method(), entry.sha256(),
                        actualSha));
            }
            return null;
        }
        String method = resolveBytecodeMethod(classfileBuffer, entry);
        if (method == null) {
            AgentLog.warn("methodcancel.skip class=" + dot + " method=" + entry.method()
                    + " desc=" + entry.desc() + " reason=method-not-found(load)");
            return null;
        }
        S3QuarantinePatch.Result patch = S3QuarantinePatch.patchMethodReturnDefault(
                classfileBuffer, method, entry.desc());
        if (!patch.ok()) {
            AgentLog.warn("methodcancel.skip class=" + dot + " reason=patch:" + patch.reason());
            return null;
        }
        applied.add(dot);
        AgentLog.infoAlways("methodcancel.applied class=" + dot + " method=" + method
                + " desc=" + entry.desc() + " shaMatch=true site=load sha12="
                + actualSha.substring(0, 12));
        byte[] patched = injectHitHook(patch.patched(), dot, method, entry.desc(), loader);
        return patched == null ? patch.patched() : patched;
    }

    /**
     * 在已改写方法的入口插入 {@code MethodCancel.hit(...)}。只改 Code，不增删成员，
     * 所以结构指纹不变。失败时返回 null，调用方回退到未插探针的补丁字节（不影响取消）。
     */
    private static byte[] injectHitHook(byte[] bytes, String target, String method, String desc,
                                        ClassLoader loader) {
        try {
            ClassPool pool = new ClassPool(true);
            if (loader != null) {
                pool.appendClassPath(new LoaderClassPath(loader));
            }
            pool.appendClassPath(new ClassClassPath(MethodCancel.class));
            CtClass cc = pool.makeClass(new ByteArrayInputStream(bytes));
            try {
                CtMethod targetMethod = cc.getMethod(method, desc);
                String fixture = "cn.autoforged.star_sword_mod_1785589476.agent.MethodCancel";
                targetMethod.insertBefore("{ try { java.lang.Class.forName(\"" + fixture + "\", true, java.lang.ClassLoader.getSystemClassLoader())"
                        + ".getMethod(\"hit\", new java.lang.Class[]{java.lang.String.class})"
                        + ".invoke(null, new java.lang.Object[]{new java.lang.String(\""
                        + target.replace("\"", "\\\"") + "\")}); } catch (java.lang.Throwable t) {} }");
                return cc.toBytecode();
            } finally {
                cc.detach();
            }
        } catch (Throwable t) {
            AgentLog.warn("methodcancel.hit-hook.skip target=" + target + " method=" + method
                    + " reason=" + t.getClass().getSimpleName() + ": " + t.getMessage());
            return null;
        }
    }

    // ===================== dev/SRG 双名解析 =====================

    /**
     * 已加载类：先按 spec 名找；找不到再用映射表把 named 方法名换成 SRG 候选逐一验证。
     * 都找不到返回 {@code null}（调用方 fail-open）。
     */
    private String resolveLoadedMethod(Class<?> owner, MethodCancelSpec.Entry entry) {
        for (var method : owner.getDeclaredMethods()) {
            if (method.getName().equals(entry.method()) && descriptorOf(method).equals(entry.desc())) {
                return entry.method();
            }
        }
        String ownerSlashed = entry.className().replace('.', '/');
        List<String> candidates = new ArrayList<>(mapping.candidates(ownerSlashed,
                entry.method(), entry.desc()));
        for (String candidate : candidates) {
            if (candidate.equals(entry.method())) {
                continue;
            }
            for (var method : owner.getDeclaredMethods()) {
                if (method.getName().equals(candidate) && descriptorOf(method).equals(entry.desc())) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** 加载期字节：先按 spec 名/描述符取 Code；找不到用映射候选重试。 */
    private String resolveBytecodeMethod(byte[] bytes, MethodCancelSpec.Entry entry) {
        if (S3QuarantinePatch.methodCode(bytes, entry.method(), entry.desc()) != null) {
            return entry.method();
        }
        String ownerSlashed = entry.className().replace('.', '/');
        for (String candidate : mapping.candidates(ownerSlashed, entry.method(), entry.desc())) {
            if (!candidate.equals(entry.method())
                    && S3QuarantinePatch.methodCode(bytes, candidate, entry.desc()) != null) {
                return candidate;
            }
        }
        return null;
    }

    /** 方法描述符（用反射对象拼，避免依赖 ASM）。 */
    private static String descriptorOf(java.lang.reflect.Method method) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> type : method.getParameterTypes()) {
            sb.append(descriptorOf(type));
        }
        sb.append(')').append(descriptorOf(method.getReturnType()));
        return sb.toString();
    }

    private static String descriptorOf(Class<?> type) {
        if (type == void.class) {
            return "V";
        }
        if (type == boolean.class) {
            return "Z";
        }
        if (type == byte.class) {
            return "B";
        }
        if (type == char.class) {
            return "C";
        }
        if (type == short.class) {
            return "S";
        }
        if (type == int.class) {
            return "I";
        }
        if (type == long.class) {
            return "J";
        }
        if (type == float.class) {
            return "F";
        }
        if (type == double.class) {
            return "D";
        }
        if (type.isArray()) {
            return type.getName().replace('.', '/');
        }
        return "L" + type.getName().replace('.', '/') + ";";
    }

    private Class<?> findLoaded(String dotName) {
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (loaded.getName().equals(dotName)) {
                return loaded;
            }
        }
        return null;
    }

    // ===================== stale / pending 日志行（固定格式，供离线测试） =====================

    /**
     * 整类指纹不符时的 stale 行。字段顺序固定：
     * {@code class / method / expected / actual / reason=sha-mismatch / classfileShaMatch=false}。
     */
    public static String shaMismatchStaleLine(String className, String method,
                                              String expected, String actual) {
        return "methodcancel.spec.stale class=" + className
                + " method=" + method
                + " expected=" + expected
                + " actual=" + actual
                + " reason=sha-mismatch classfileShaMatch=false";
    }

    /**
     * 取不到基线（类不存在 / jar 缺失或被禁用 / 来源不可用 / 源码缺失 / applydump 未配置等）
     * 时的 stale 行。字段顺序固定：
     * {@code class / method / expected / actual / reason=<baseline.reason()> / action=skip}。
     */
    public static String baselineStaleLine(String className, String method, String expected,
                                           String actual, String reason) {
        return "methodcancel.spec.stale class=" + className
                + " method=" + method
                + " expected=" + expected
                + " actual=" + actual
                + " reason=" + reason
                + " action=skip";
    }

    /** 基线失败时 stale 行的 actual 字段：拿不到整类字节就给 {@code none}，拿到则给 SHA-256。 */
    public static String baselineStaleActual(S3Baseline.Result baseline) {
        if (baseline == null || baseline.classBytes() == null) {
            return "none";
        }
        return S3Baseline.sha256Hex(baseline.classBytes());
    }

    /**
     * 运行期尚未加载的 spec 条目：不误报 stale，只说明“等类加载再判定”。
     *
     * <p>边界：spec 没有 {@code source=} 字段时，无法区分“稍后会加载”与“jar 已被禁用/缺失”，
     * 因此这里只给可解释的等待行；若最终一直未加载，由 {@code methodcancel.pending} 与加载期
     * 指纹路径共同兜底。
     */
    public static String pendingWaitLine(String className) {
        return "methodcancel.spec.pending class=" + className
                + " reason=notLoaded-until-class-load action=wait";
    }

    private void logDisabledOnce() {
        if (!loggedDisabled) {
            loggedDisabled = true;
            AgentLog.infoAlways("methodcancel.disabled reason=accel-off（运行期 panic，已改写的方法不还原）");
        }
    }

    /** 日志/测试用：当前是否认这个类。 */
    public boolean targets(String dotName) {
        return byClass.containsKey(dotName);
    }

    /** 日志/测试用：格式化的目标清单（不含真实方法名以外的任何标识）。 */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        for (MethodCancelSpec.Entry entry : byClass.values()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(entry.className()).append('#').append(entry.method())
                    .append(entry.desc()).append(" mode=").append(entry.mode().toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }
}
