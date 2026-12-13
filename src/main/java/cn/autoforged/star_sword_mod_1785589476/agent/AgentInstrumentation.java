package cn.autoforged.star_sword_mod_1785589476.agent;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.lang.reflect.Method;

/**
 * agent → 模组侧的<b>运行期类枚举</b>桥接：把 agent 手里的
 * {@code java.lang.instrument.Instrumentation} 接到模组这一侧，让
 * {@link cn.autoforged.star_sword_mod_1785589476.discovery.LoadedClassProvider} 能拿到
 * "当前 JVM 已加载的类清单"，P2 静态根扫描才可能真正生效。
 *
 * <h2>链路（谁调谁）</h2>
 * <pre>
 *   agent（system 类加载器）
 *     └─ StarSwordAgent#init 拿到 Instrumentation
 *          └─ 从已加载类里找到模组类加载器，反射 Class.forName(本类, true, modLoader)
 *               └─ {@link #install(Object)}  ← 传真实 Instrumentation 实例
 *   mod（GAME 层类加载器）
 *     └─ LoadedClassProvider 反射探测 ...agent.AgentInstrumentation#loadedClasses()
 *          └─ {@link #loadedClasses()}  ← 返回 getAllLoadedClasses() 快照
 * </pre>
 *
 * <h2>为什么这个类只放在主 jar，不放 agent jar</h2>
 * <p>agent jar 由 <b>system 类加载器</b>加载，模组由 ModLauncher 的 GAME 层加载，两边是不同类加载器，
 * 同名类会是各自独立的两份、静态状态互不相通。桥接类必须放在<b>模组侧</b>（主 jar），
 * 且 agent jar 里<b>不能</b>出现同名类——否则 agent 扫描到的可能是 agent jar 那份空壳。
 *
 * <h2>为什么 {@link #install(Object)} 的形参是 {@code Object} 而不是 {@code Instrumentation}</h2>
 * <p>主 jar 的类位于 ModLauncher 的模块层，模块默认<b>不读</b> {@code java.instrument}；在方法签名里
 * 直接引用该类型，会在链接 / 反射期间引入"模块不可读"的风险（本项目 agent 侧的 Attacher 同样刻意用
 * 反射而不是直接引用，见 {@code agent/build.gradle} 的注释）。因此这里全程用反射：
 * {@code Class.forName("java.lang.instrument.Instrumentation")} 取<b>接口</b>上的
 * {@code getAllLoadedClasses()} 方法，再 {@code invoke} 到真实实例上——接口是 public 且包已导出，
 * 反射调用不需要模块可读性。agent 侧反射 {@code getMethod("install", Object.class)} 传真实实例即可。
 *
 * <h2>快照缓存</h2>
 * <p>{@code Instrumentation#getAllLoadedClasses()} 每次都是毫秒级全量枚举，不能每 tick 调。本类对结果做
 * {@value #SNAPSHOT_TTL_NANOS} 纳秒（约 1.5 秒 / 30 tick）的快照缓存：窗口内重复调用返回同一个数组，
 * 过期后才重新枚举。数组<b>不过滤</b>（调用方 {@code StaticRootWalker} 会按模组包筛选），
 * 且数组是共享的，调用方只读、不要修改。
 *
 * <h2>约束</h2>
 * <p>纯只读：不写游戏状态。全程 try/catch，任何异常只记日志；未安装时 {@link #available()} 为 false、
 * {@link #loadedClasses()} 返回空数组（{@code LoadedClassProvider} 据此继续它的降级路径）。
 */
public final class AgentInstrumentation {

    /** {@code Instrumentation} 的<b>类型名</b>（故意用字符串，原因见类注释）。 */
    private static final String INSTRUMENTATION_TYPE = "java.lang.instrument.Instrumentation";

    /** {@code Instrumentation} 接口上的枚举方法名。 */
    private static final String GET_ALL_LOADED_CLASSES = "getAllLoadedClasses";

    /** {@code Instrumentation#isModifiableClass(Class)}：判断 JVM 是否允许 redefine/retransform。 */
    private static final String IS_MODIFIABLE_CLASS = "isModifiableClass";

    /** {@code Instrumentation#redefineClasses(ClassDefinition[])}：dispatch 写打空字节的唯一入口。 */
    private static final String REDEFINE_CLASSES = "redefineClasses";

    /** {@code java.lang.instrument.ClassDefinition}：redefine 的入参类型（同样只按名字反射）。 */
    private static final String CLASS_DEFINITION_TYPE = "java.lang.instrument.ClassDefinition";

    /** 快照 TTL：约 1.5 秒（30 tick）。 */
    private static final long SNAPSHOT_TTL_NANOS = 1_500_000_000L;

    /** 未安装 / 枚举失败时返回的空数组单例（只读）。 */
    private static final Class<?>[] EMPTY = new Class<?>[0];

    private static final Object SNAPSHOT_LOCK = new Object();

    /** agent 传进来的 Instrumentation 实例；{@code null} 表示尚未接通。 */
    private static volatile Object instrumentation;

    /** {@code Instrumentation#getAllLoadedClasses} 对应的接口方法；{@code null} 表示尚未接通。 */
    private static volatile Method getAllLoadedClasses;

    /** {@code Instrumentation#isModifiableClass(Class)} 对应的接口方法。 */
    private static volatile Method isModifiableClass;

    /** {@code Instrumentation#redefineClasses(ClassDefinition[])} 对应的接口方法。 */
    private static volatile Method redefineClasses;

    /** {@code ClassDefinition(Class,byte[])} 构造器；redefine 时逐类构造。 */
    private static volatile java.lang.reflect.Constructor<?> classDefinitionCtor;

    /** 最近一次枚举的快照（共享、只读）。 */
    private static volatile Class<?>[] snapshot;

    /** 当前快照的过期时间点（{@link System#nanoTime()}）。 */
    private static volatile long snapshotExpiresAt;

    private AgentInstrumentation() {
    }

    /**
     * 由 agent 跨类加载器反射调用，接入 {@code Instrumentation}。
     *
     * <p>幂等：重复调用同一实例只是覆盖同值；换实例会让旧快照立即作废。
     * 形参是 {@code Object}，原因见类注释。
     *
     * @param instrumentationObject agent 的 {@code Instrumentation} 实例；{@code null} 时忽略
     */
    public static void install(Object instrumentationObject) {
        if (instrumentationObject == null) {
            return;
        }
        try {
            boolean firstInstall = getAllLoadedClasses == null;
            Method method = resolveGetter();
            instrumentation = instrumentationObject;
            getAllLoadedClasses = method;
            resolveRedefineSupport();
            synchronized (SNAPSHOT_LOCK) {
                snapshot = null;
                snapshotExpiresAt = 0L;
            }
            // 立刻抓一次验证"真的能用"：抓不到也不撤安装状态，下次 loadedClasses() 会再试。
            Class<?>[] probe = invokeGetAllLoadedClasses(method, instrumentationObject);
            if (probe != null) {
                snapshot = probe;
                snapshotExpiresAt = System.nanoTime() + SNAPSHOT_TTL_NANOS;
            }
            if (firstInstall) {
                ModLog.log(ModLog.PARSE, "AgentInstrumentation 已接通运行期类枚举能力 | 已加载类="
                        + (probe == null ? "?" : probe.length) + " 快照TTL="
                        + (SNAPSHOT_TTL_NANOS / 1_000_000L) + "ms");
            } else {
                logThrottled("AgentInstrumentation.reinstall",
                        "AgentInstrumentation 被重新安装（实例已替换，旧快照作废）");
            }
        } catch (Throwable t) {
            logThrottled("AgentInstrumentation.installFail",
                    "AgentInstrumentation 安装失败，运行期类枚举不可用 | 异常=" + t);
        }
    }

    /** agent 是否已经接通（只读状态，不触发枚举）。 */
    public static boolean available() {
        return getAllLoadedClasses != null;
    }

    /**
     * 当前 JVM 已加载的类清单（快照，TTL 见类注释）。
     *
     * @return 共享的类数组，调用方只读；未接通 / 枚举失败时返回长度为 0 的数组
     */
    public static Class<?>[] loadedClasses() {
        Method method = getAllLoadedClasses;
        Object target = instrumentation;
        if (method == null || target == null) {
            return EMPTY;
        }
        long now = System.nanoTime();
        Class<?>[] cached = snapshot;
        if (cached != null && now - snapshotExpiresAt < 0) {
            return cached;
        }
        synchronized (SNAPSHOT_LOCK) {
            cached = snapshot;
            now = System.nanoTime();
            if (cached != null && now - snapshotExpiresAt < 0) {
                return cached;
            }
            Class<?>[] fresh = invokeGetAllLoadedClasses(method, target);
            if (fresh != null) {
                snapshot = fresh;
                snapshotExpiresAt = now + SNAPSHOT_TTL_NANOS;
                return fresh;
            }
            // 枚举失败：有旧快照就继续用它，没有就返回空数组（调用方按"能力暂不可用"处理）。
            return cached != null ? cached : EMPTY;
        }
    }

    // ===================== dispatch（B2/B3）写字节能力 =====================

    /**
     * JVM 是否允许对本类做 redefine（dispatch 打空的前置条件）。
     *
     * <p>未接通 agent、类为数组/基本类型、或 JVM 明确拒绝时返回 {@code false}。
     */
    public static boolean isModifiable(Class<?> type) {
        if (type == null) {
            return false;
        }
        Method method = isModifiableClass;
        Object target = instrumentation;
        if (method == null || target == null) {
            return false;
        }
        try {
            Object result = method.invoke(target, type);
            return result instanceof Boolean value && value;
        } catch (Throwable throwable) {
            logThrottled("AgentInstrumentation.isModifiableFail",
                    "AgentInstrumentation isModifiableClass 失败 | 类=" + type.getName()
                            + " 异常=" + throwable);
            return false;
        }
    }

    /**
     * 用 JVM 的 {@code redefineClasses} 写回一份已通过结构校验的字节。
     *
     * <p>为什么走反射：{@code ClassDefinition} 与 {@code Instrumentation} 都在 {@code java.instrument}
     * 模块，模组层默认不读该模块；用 {@code Class.forName} + {@code Method.invoke} 不要求模块可读。
     *
     * @return {@code null} 表示成功；否则是给日志用的失败原因（不抛异常）
     */
    public static String redefine(Class<?> type, byte[] bytes) {
        if (type == null) {
            return "type-null";
        }
        if (bytes == null || bytes.length < 10) {
            return "bytes-empty";
        }
        Method method = redefineClasses;
        java.lang.reflect.Constructor<?> ctor = classDefinitionCtor;
        Object target = instrumentation;
        if (method == null || ctor == null || target == null) {
            return "instrumentation-unavailable";
        }
        try {
            Object definition = ctor.newInstance(type, bytes);
            Object array = java.lang.reflect.Array.newInstance(
                    ctor.getDeclaringClass(), 1);
            java.lang.reflect.Array.set(array, 0, definition);
            method.invoke(target, array);
            return null;
        } catch (java.lang.reflect.InvocationTargetException wrapper) {
            Throwable cause = wrapper.getCause() == null ? wrapper : wrapper.getCause();
            return cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ":" + cause.getMessage());
        } catch (Throwable throwable) {
            return throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : ":" + throwable.getMessage());
        }
    }

    // ===================== 反射细节 =====================

    /**
     * 解析 {@code Instrumentation} 接口上的 {@code getAllLoadedClasses()} 方法。
     *
     * <p>必须从<b>接口</b>取：真实实现类（JDK 内部类）所在包未导出，直接反射会被访问控制拒绝；
     * 接口 {@code java.lang.instrument.Instrumentation} 是 public 且包已导出，可以正常反射调用。
     * 不调用 {@code setAccessible(true)}：public 方法 + 已导出包不需要，也避免模块未打开时的异常。
     */
    private static Method resolveGetter() throws Exception {
        Method existing = getAllLoadedClasses;
        if (existing != null) {
            return existing;
        }
        // 用本类的类加载器（模组加载器）找接口；bootstrap 类由父加载器委派，模块可读性不影响 Class.forName。
        Class<?> instrumentationType = Class.forName(INSTRUMENTATION_TYPE, false,
                AgentInstrumentation.class.getClassLoader());
        return instrumentationType.getMethod(GET_ALL_LOADED_CLASSES);
    }

    /** 解析 redefine 需要的三个反射句柄；失败只记日志，dispatch 会因此报 {@code instrumentation-unavailable}。 */
    private static void resolveRedefineSupport() {
        try {
            Class<?> instrumentationType = Class.forName(INSTRUMENTATION_TYPE, false,
                    AgentInstrumentation.class.getClassLoader());
            if (isModifiableClass == null) {
                isModifiableClass = instrumentationType.getMethod(IS_MODIFIABLE_CLASS, Class.class);
            }
            Class<?> definitionType = Class.forName(CLASS_DEFINITION_TYPE, false,
                    AgentInstrumentation.class.getClassLoader());
            if (redefineClasses == null) {
                redefineClasses = instrumentationType.getMethod(REDEFINE_CLASSES,
                        java.lang.reflect.Array.newInstance(definitionType, 0).getClass());
            }
            if (classDefinitionCtor == null) {
                classDefinitionCtor = definitionType.getConstructor(Class.class, byte[].class);
            }
        } catch (Throwable throwable) {
            logThrottled("AgentInstrumentation.redefineResolveFail",
                    "AgentInstrumentation redefine 反射句柄解析失败，dispatch 将不可用 | 异常="
                            + throwable);
        }
    }

    /** 在真实 Instrumentation 实例上调用 {@code getAllLoadedClasses()}；失败返回 {@code null}。 */
    private static Class<?>[] invokeGetAllLoadedClasses(Method method, Object target) {
        if (method == null || target == null) {
            return null;
        }
        try {
            Object result = method.invoke(target);
            return result instanceof Class<?>[] array ? array : null;
        } catch (Throwable t) {
            logThrottled("AgentInstrumentation.enumerateFail",
                    "AgentInstrumentation 枚举已加载类失败，本次返回空/旧快照 | 异常=" + t);
            return null;
        }
    }

    /** 统一的限频日志入口（每 40 tick 最多一行）。 */
    private static void logThrottled(String key, String message) {
        ModLog.logThrottled(key, ModLog.TICK_INTERVAL, ModLog.PARSE, message);
    }
}
