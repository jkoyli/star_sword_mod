package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.helper.selfexempt.SelfExempt;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * <b>P4-F3 事件闸门（S4）</b>：纯 JDK 判定层。
 *
 * <p>目标只有一个：在 {@code ASMEventHandler.invoke} 入口判断“这个监听器要不要跳过”，
 * 不碰事件注册、不改事件总线结构、不依赖 Minecraft/Forge 类。真正的注入在
 * {@code mixin/ASMEventHandlerMixin} 里，本类只负责可离线测试的判据与计数。
 *
 * <h2>判据</h2>
 * <ol>
 *   <li><b>注册/生命周期事件永远放行</b>：{@code Register*}、{@code *Registration*}、
 *       {@code *SetupEvent}、{@code EntityAttribute*}、{@code InterMod*}、
 *       {@code net.minecraftforge.registries.*}、{@code net.minecraftforge.fml.event.*}。
 *       漏放行注册事件 = 实体没属性 / 无法召唤 / 配方没注册，所以这里必须在“跳过”之前。</li>
 *   <li><b>E1–E7 永远放行</b>：通过 {@link SelfExempt} 判自我/平台/信任；判不出的
 *       jar 归属按 fail-open 处理。</li>
 *   <li><b>report</b>：只把“本来会跳过”的次数加进 {@code skipped}，返回 {@code false}，
 *       不写 {@code eventgate.skip} 行。</li>
 *   <li><b>enforce</b>：{@code skipped} 计数并返回 {@code true}（调用方
 *       {@code ci.cancel()}）；每个 owner 第一次跳过时写一行 {@code eventgate.skip}。</li>
 *   <li><b>off</b>：seen 计数，但绝不跳过，也不写 {@code eventgate.skip}。</li>
 * </ol>
 *
 * <h2>fail-open</h2>
 * <p>owner 解析失败、jar 路径非法、{@link SelfExempt} 抛异常、{@link PolicyGates} 不可用，
 * 一律“放行”并把 {@code unknown} 计数加一。宁可漏拦一次，也不能把合法监听器静默做掉。
 *
 * <h2>可测试性</h2>
 * <p>{@link #shouldSkip(String, String, String, String)} 显式接收 mode，测试不启动
 * 策略运行时（不触碰 {@code PolicyBootstrap}）；生产入口 {@link #shouldSkip(String, String)}
 * 才通过 {@link PolicyGates} 读 {@code eventgate}。
 *
 * <p>纯 JDK，无 Minecraft/Forge import。
 */
public final class EventGate {

    /** 策略开关 id（与 PolicyCatalog 一致）。 */
    public static final String SWITCH = "eventgate";
    /** PolicyCatalog 的代码默认值；策略运行时未启动/读值失败时回落到这里。 */
    public static final String DEFAULT_MODE = "report";
    public static final String MODE_OFF = "off";
    public static final String MODE_REPORT = "report";
    public static final String MODE_ENFORCE = "enforce";

    /** 默认日志出口；模组侧可换成 ModLog 的 sink，测试可换成 List::add。 */
    private static final System.Logger LOGGER = System.getLogger("star_sword.eventgate");

    private static final AtomicLong SEEN = new AtomicLong();
    private static final AtomicLong SKIPPED = new AtomicLong();
    private static final AtomicLong EXEMPT = new AtomicLong();
    private static final AtomicLong REGISTRATION = new AtomicLong();
    private static final AtomicLong UNKNOWN = new AtomicLong();

    /** handler 类名 -> 归属证据（owner jar / classloader / source）。 */
    private static final ConcurrentHashMap<String, Ownership> OWNERS = new ConcurrentHashMap<>();
    /** 已经写过 {@code eventgate.skip} 的 owner（避免每个事件刷一行）。 */
    private static final ConcurrentHashMap<String, Boolean> LOGGED = new ConcurrentHashMap<>();
    private static volatile Consumer<String> logSink = EventGate::defaultLog;

    private EventGate() {
    }

    // ===================== 归属登记 =====================

    /**
     * 一条 handler 归属：谁（owner 类）注册了这个 handler，来自哪个 jar/loader/源码位置。
     *
     * @param handlerClass 事件总线持有的 handler 类（通常是 ASM 生成的包装类）
     * @param ownerClass   真正声明 {@code @SubscribeEvent} 方法的类
     * @param ownerJar     owner 的 CodeSource 路径；拿不到可为 {@code null}
     * @param loaderName   owner 的 classloader 类名；拿不到可为 {@code null}
     * @param source       证据来源（如 {@code asm-handler} / {@code readable}）
     */
    public record Ownership(String handlerClass, String ownerClass, String ownerJar,
                            String loaderName, String source) {
    }

    /** 登记 handler 归属（字符串形式；mixin 反射路径用这个）。 */
    public static Ownership registerHandler(String handlerClass, String ownerClass, String ownerJar,
                                            String loaderName, String source) {
        if (isBlank(handlerClass) || isBlank(ownerClass)) {
            return null;
        }
        Ownership ownership = new Ownership(handlerClass, ownerClass, ownerJar,
                loaderName, source == null ? "" : source);
        OWNERS.put(key(handlerClass), ownership);
        return ownership;
    }

    /** 登记 handler 归属（类形式；调用方已有 Class 对象时用）。 */
    public static Ownership registerHandler(Class<?> handlerClass, Class<?> ownerClass,
                                            Path ownerJar, ClassLoader loader, String source) {
        if (handlerClass == null || ownerClass == null) {
            return null;
        }
        String jar = pathString(ownerJar);
        String loaderName = loader == null ? null : loader.getClass().getName();
        return registerHandler(handlerClass.getName(), ownerClass.getName(), jar, loaderName, source);
    }

    /** 查 handler 归属；没有返回 {@code null}。 */
    public static Ownership ownershipOf(String handlerClass) {
        return isBlank(handlerClass) ? null : OWNERS.get(key(handlerClass));
    }

    // ===================== 生产入口 =====================

    /** 生产入口：按 {@link PolicyGates} 当前 {@code eventgate} 值判定。 */
    public static boolean shouldSkip(String ownerClass, String ownerJar) {
        return shouldSkip(ownerClass, ownerJar, null, mode());
    }

    /** 生产入口：带事件类（用于注册事件放行）。 */
    public static boolean shouldSkip(String ownerClass, String ownerJar, String eventClass) {
        return shouldSkip(ownerClass, ownerJar, eventClass, mode());
    }

    /** 生产入口（Class 形式）。 */
    public static boolean shouldSkip(Class<?> ownerClass, Path ownerJar) {
        return shouldSkip(ownerClass == null ? null : ownerClass.getName(), pathString(ownerJar));
    }

    /** 生产入口（Class 形式 + 事件类）。 */
    public static boolean shouldSkip(Class<?> ownerClass, Path ownerJar, Class<?> eventClass) {
        return shouldSkip(ownerClass == null ? null : ownerClass.getName(), pathString(ownerJar),
                eventClass == null ? null : eventClass.getName());
    }

    /**
     * 显式模式入口（测试/离线判定）：不读 {@link PolicyGates}。
     *
     * @param ownerClass 监听器 owner 类名；也可以是登记过的 handler 类名
     * @param ownerJar   owner 的 jar 路径；可为 {@code null}
     * @param eventClass 事件类名；可为 {@code null}（未知事件不享受注册事件放行）
     * @param mode       {@code off}/{@code report}/{@code enforce}；空白/非法按 report
     * @return true = 调用方应 {@code ci.cancel()}
     */
    public static boolean shouldSkip(String ownerClass, String ownerJar, String eventClass, String mode) {
        String effective = normalizeMode(mode);
        SEEN.incrementAndGet();
        try {
            if (MODE_OFF.equals(effective)) {
                return false;
            }
            // 注册/平台生命周期事件先放行：这是 S4 最容易踩的坑（实体属性/召唤/配方）。
            if (isRegistrationOrPlatformEvent(eventClass)) {
                REGISTRATION.incrementAndGet();
                return false;
            }

            Ownership known = ownershipOf(ownerClass);
            String resolvedClass = known == null ? ownerClass : known.ownerClass();
            String resolvedJar = known == null ? ownerJar : known.ownerJar();
            if (isBlank(resolvedClass)) {
                UNKNOWN.incrementAndGet();
                return false; // fail-open：不知道是谁，绝不拦。
            }

            Exemption exemption = classifyOwner(resolvedClass, resolvedJar);
            if (exemption != null) {
                EXEMPT.incrementAndGet();
                return false;
            }
            // owner 类已知但 jar 归属拿不到/不是文件路径 ⇒ 无法证明“未授权”，fail-open。
            if (jarPath(resolvedJar) == null) {
                UNKNOWN.incrementAndGet();
                return false;
            }

            SKIPPED.incrementAndGet();
            if (MODE_ENFORCE.equals(effective)) {
                logSkip(resolvedClass, resolvedJar, eventClass);
                return true;
            }
            return false; // report：只计数，不跳过。
        } catch (Throwable ignored) {
            // fail-open：闸门自己出错不能影响事件分发。
            UNKNOWN.incrementAndGet();
            return false;
        }
    }

    // ===================== E1–E7 判据 =====================

    /** 豁免分类；{@code null} = 未授权（需要被 report/enforce 处理）。 */
    public enum Exemption {
        /** 本模组 jar。 */
        E1("E1", "self-jar"),
        /** agent jar / agent 主类。 */
        E2("E2", "agent"),
        /** 我方类（精确包前缀）。 */
        E3("E3", "self-class"),
        /** 我方线程。 */
        E4("E4", "self-thread"),
        /** 我方模块路径（DLL/解压根目录）。 */
        E5("E5", "self-module"),
        /** 平台类/平台 loader。 */
        E6("E6", "platform"),
        /** 不在 mods/ 下：准入/闸门不适用。 */
        E7("E7", "non-mods"),
        /** W3 信任条目（路径或 SHA）。 */
        W3("W3", "trusted");

        private final String code;
        private final String label;

        Exemption(String code, String label) {
            this.code = code;
            this.label = label;
        }

        public String code() {
            return code;
        }

        public String label() {
            return label;
        }
    }

    /**
     * 把 owner 归类成 E1–E7（或 W3）。判据全部委托 {@link SelfExempt}，
     * 本类不复制路径/前缀规则，避免两套白名单漂移。
     */
    public static Exemption classifyOwner(String ownerClass, String ownerJar) {
        String cls = normalizeClassName(ownerClass);
        Path jar = jarPath(ownerJar);
        try {
            // E2：agent 主类/agent 包，优先于 E3（两者都在 self 包下）。
            if (!cls.isEmpty() && (cls.equals(SelfExempt.AGENT_MAIN)
                    || cls.startsWith(SelfExempt.SELF_PACKAGE + "agent."))) {
                return Exemption.E2;
            }
            // E1：本模组/agent jar 的 CodeSource。
            if (jar != null && SelfExempt.isSelfJar(jar)) {
                return Exemption.E1;
            }
            // E3：我方类（精确包前缀，不是“像自己”）。
            if (!cls.isEmpty() && SelfExempt.isSelfClass(cls)) {
                return Exemption.E3;
            }
            // E4：我方线程（启动期登记 + 线程名前缀）。
            if (SelfExempt.isSelfThread(Thread.currentThread())) {
                return Exemption.E4;
            }
            // E5：我方 DLL/解压根目录。
            if (jar != null && SelfExempt.isSelfModule(jar)) {
                return Exemption.E5;
            }
            // E6：平台类。先走零 Class.forName 的名字快路径；只有归属不在 mods/ 或未知时
            // 才让 SelfExempt 用 loader 二次判定（mods 里的类不可能由平台 loader 加载，
            // 每事件一次 Class.forName 会把事件热路径拖慢）。
            if (!cls.isEmpty() && (platformName(cls)
                    || ((jar == null || !underMods(jar)) && SelfExempt.isPlatformClass(cls)))) {
                return Exemption.E6;
            }
            // E7：不在 mods/ 下 —— 闸门/准入只对 mods 目录生效。
            if (jar != null && !underMods(jar)) {
                return Exemption.E7;
            }
            // W3：trust.jsonl 里的路径/SHA；isTrusted 内部按 mtime 热加载，新增立即生效。
            if (jar != null && SelfExempt.isTrusted(jar)) {
                return Exemption.W3;
            }
        } catch (Throwable ignored) {
            // 判据异常按“未授权”继续走 fail-open/计数，不向上抛。
        }
        return null;
    }

    // ===================== 注册/平台事件 =====================

    /**
     * 是否注册/平台生命周期事件。这些事件即使监听器未授权也必须放行：
     * 事件闸门管“调用”，不管“注册”；漏放行会让实体属性、召唤、配方、命令注册全部缺失。
     */
    public static boolean isRegistrationOrPlatformEvent(String eventClass) {
        String name = normalizeClassName(eventClass);
        if (name.isEmpty()) {
            return false;
        }
        if (name.startsWith("net.minecraftforge.registries.")
                || name.startsWith("net.minecraftforge.fml.event.")) {
            return true;
        }
        String simple = name.substring(name.lastIndexOf('.') + 1);
        int nested = simple.lastIndexOf('$');
        if (nested >= 0) {
            simple = simple.substring(nested + 1);
        }
        return simple.startsWith("Register")
                || simple.contains("Registration")
                || simple.endsWith("SetupEvent")
                || simple.startsWith("EntityAttribute")
                || simple.startsWith("InterMod")
                || simple.startsWith("BuildCreativeModeTab")
                || simple.startsWith("ModifyDefaultComponents")
                || simple.startsWith("DataPackRegistry");
    }

    // ===================== 状态/日志 =====================

    /** 当前策略值（{@code off}/{@code report}/{@code enforce}）；读不到时按 report。 */
    public static String mode() {
        try {
            return normalizeMode(PolicyGates.value(SWITCH));
        } catch (Throwable ignored) {
            return DEFAULT_MODE;
        }
    }

    /** 一行审计；包含 skipped/seen，供 AgentStatus/selfcheck 汇总。 */
    public static String describe() {
        return "eventgate: skipped=" + SKIPPED.get()
                + " seen=" + SEEN.get()
                + " exempt=" + EXEMPT.get()
                + " registration=" + REGISTRATION.get()
                + " unknown=" + UNKNOWN.get()
                + " owners=" + OWNERS.size()
                + " mode=" + mode();
    }

    public static long seenCount() {
        return SEEN.get();
    }

    public static long skippedCount() {
        return SKIPPED.get();
    }

    public static long exemptCount() {
        return EXEMPT.get();
    }

    public static long registrationCount() {
        return REGISTRATION.get();
    }

    public static long unknownCount() {
        return UNKNOWN.get();
    }

    /** 替换日志出口（测试收集行；生产可接 ModLog）。 */
    public static void setLogSink(Consumer<String> sink) {
        logSink = sink == null ? EventGate::defaultLog : sink;
    }

    /** 测试用：清空归属、计数与已写日志去重。 */
    public static void resetForTest() {
        SEEN.set(0L);
        SKIPPED.set(0L);
        EXEMPT.set(0L);
        REGISTRATION.set(0L);
        UNKNOWN.set(0L);
        OWNERS.clear();
        LOGGED.clear();
        logSink = EventGate::defaultLog;
    }

    // ===================== 内部 =====================

    private static void logSkip(String ownerClass, String ownerJar, String eventClass) {
        String dedupe = key(ownerClass) + "|" + key(ownerJar);
        if (LOGGED.putIfAbsent(dedupe, Boolean.TRUE) != null) {
            return;
        }
        String line = "eventgate.skip owner=" + ownerClass
                + " jar=" + (isBlank(ownerJar) ? "unknown" : ownerJar)
                + (isBlank(eventClass) ? "" : " event=" + eventClass);
        try {
            Consumer<String> sink = logSink;
            if (sink != null) {
                sink.accept(line);
            }
        } catch (Throwable ignored) {
            // 日志失败不影响判定。
        }
    }

    private static void defaultLog(String line) {
        try {
            LOGGER.log(System.Logger.Level.WARNING, line);
        } catch (Throwable ignored) {
            // 纯 JDK 日志出口也不能反向影响事件分发。
        }
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MODE;
        }
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        return switch (mode) {
            case MODE_OFF, "false", "0" -> MODE_OFF;
            case MODE_ENFORCE, "deny", "on", "true", "1" -> MODE_ENFORCE;
            case MODE_REPORT -> MODE_REPORT;
            default -> DEFAULT_MODE;
        };
    }

    private static String normalizeClassName(String name) {
        if (name == null) {
            return "";
        }
        String value = name.trim().replace('/', '.');
        // 兼容 readable 的 "pkg.Class.method(desc)" 形式。
        int paren = value.indexOf('(');
        if (paren > 0) {
            value = value.substring(0, paren);
            int dot = value.lastIndexOf('.');
            if (dot > 0) {
                value = value.substring(0, dot);
            }
        }
        int hash = value.indexOf('#');
        if (hash > 0) {
            value = value.substring(0, hash);
        }
        return value;
    }

    private static Path jarPath(String jar) {
        if (jar == null || jar.isBlank()) {
            return null;
        }
        try {
            String value = jar.trim();
            if (value.startsWith("file:")) {
                return Paths.get(URI.create(value)).toAbsolutePath().normalize();
            }
            // URL 形式（jrt:/ 等）不当作 jar 路径。
            if (value.contains(":/") && !value.matches("^[A-Za-z]:[\\\\/].*")) {
                return null;
            }
            return Paths.get(value).toAbsolutePath().normalize();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String pathString(Path path) {
        if (path == null) {
            return null;
        }
        try {
            return path.toAbsolutePath().normalize().toString();
        } catch (Throwable ignored) {
            return path.toString();
        }
    }

    private static boolean underMods(Path jar) {
        String absolute = jar.toString().replace('/', '\\').toLowerCase(Locale.ROOT);
        return absolute.contains("\\mods\\");
    }

    /** 平台类名前缀快路径；与 SelfExempt 的前缀表保持一致，避免每事件 Class.forName。 */
    private static boolean platformName(String className) {
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("jdk.")
                || className.startsWith("sun.")
                || className.startsWith("net.minecraft.")
                || className.startsWith("net.minecraftforge.")
                || className.startsWith("cpw.mods.")
                || className.startsWith("org.spongepowered.")
                || className.startsWith("com.mojang.")
                || className.startsWith("org.lwjgl.");
    }

    private static String key(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
