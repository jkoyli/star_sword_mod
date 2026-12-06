package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * "运行期已加载类清单"的<b>能力探测与优雅降级</b>入口。
 *
 * <h2>它解决什么</h2>
 * <p>{@link StaticRootWalker} 要扫描"模组类的静态字段"，前提是<b>拿到当前 JVM 里真正加载过的类</b>。
 * JDK 没有公开 API 能做这件事；唯一可靠来源是 {@code java.lang.instrument.Instrumentation}
 * （{@code getAllLoadedClasses()}），而 {@code Instrumentation} 只存在于 agent 的类加载器里，
 * 并且 agent 可能<b>根本没安装</b>（发布版关掉 / attach 失败 / 平台不允许）。
 *
 * <p>因此本类<b>不直接引用</b>任何 agent 符号（那会让主 jar 编译期就依赖一个可能不存在的模块），
 * 而是按类名反射探测：
 * <pre>
 *   Class.forName("cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation")
 *        .getMethod("loadedClasses")   // public static Class&lt;?&gt;[] loadedClasses()
 * </pre>
 * 探测到就调用它；探测不到就<b>返回空数组</b>并打一条<b>限频</b>日志说明"没有运行期类枚举能力，
 * 静态根扫描被跳过"。整个过程绝不抛异常。
 *
 * <h2>为什么允许"晚到"</h2>
 * <p>agent 是 attach 进来的，时序上可能晚于本模组的静态初始化：第一次探测失败不代表永远失败。
 * 所以负结果只记一个重试时间点（{@value #NEGATIVE_RETRY_NANOS} 纳秒，约 5 秒），到点后重新探测；
 * 一旦探测成功就缓存 {@link Method}，之后每次调用只做一次反射调用，开销可忽略。
 *
 * <h2>契约</h2>
 * <ul>
 *   <li>{@link #loadedClasses()} 返回的数组可能是<b>共享</b>的，调用方只读、不要修改；</li>
 *   <li>数组里可能混有 {@code null}、原始类型、数组类型、匿名类——由 {@link StaticRootWalker} 过滤；</li>
 *   <li>任何异常（类找不到、方法不存在、返回类型不符、InvocationTargetException）都只记日志并返回空数组。</li>
 * </ul>
 */
public final class LoadedClassProvider {

    /**
     * provider 的<b>全限定类名</b>。用字符串而不是 import：该类型可能根本不存在（agent 未构建/未安装），
     * 直接引用会让主 jar 编译失败。
     */
    public static final String PROVIDER_CLASS_NAME =
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation";

    /** provider 上的静态方法名。修改它会破坏与 agent 侧的口头契约，视为 API 变更。 */
    public static final String PROVIDER_METHOD_NAME = "loadedClasses";

    /** 空数组单例：降级时反复返回同一个对象，避免分配。调用方只读。 */
    private static final Class<?>[] EMPTY = new Class<?>[0];

    /** 探测失败后的重试间隔：约 5 秒（等 agent attach 完成）。 */
    private static final long NEGATIVE_RETRY_NANOS = 5_000_000_000L;

    private static final Object LOCK = new Object();

    /** 探测到的静态方法；非 null 即表示"有运行期类枚举能力"。 */
    private static volatile Method providerMethod;

    /** 下一次允许重新探测的时间点（{@link System#nanoTime()}）；0 表示立即可探测。 */
    private static volatile long nextResolveAt;

    private LoadedClassProvider() {
    }

    /**
     * 当前 JVM 已加载的类清单。
     *
     * <p>降级语义：没有 agent 能力时返回<b>空数组</b>（而不是抛异常，也不是 null），
     * 调用方（{@link StaticRootWalker}）据此跳过静态根扫描。
     *
     * @return 已加载类数组；不可枚举时返回长度为 0 的数组
     */
    public static Class<?>[] loadedClasses() {
        Method method = resolve();
        if (method == null) {
            return EMPTY;
        }
        try {
            Object result = method.invoke(null);
            if (result instanceof Class<?>[] array) {
                return array;
            }
            if (result instanceof Collection<?> collection) {
                // 放宽一档：provider 返回 Collection<Class<?>> 也能接受（契约更宽容，避免为签名细节卡死）。
                List<Class<?>> classes = new ArrayList<>(collection.size());
                for (Object element : collection) {
                    if (element instanceof Class<?> clazz) {
                        classes.add(clazz);
                    }
                }
                return classes.toArray(new Class<?>[0]);
            }
            logThrottled("LoadedClassProvider.badReturn",
                    "LoadedClassProvider 的 provider 方法返回类型不符合契约，静态根扫描被跳过 | 实际返回="
                            + (result == null ? "null" : result.getClass().getName()));
            return EMPTY;
        } catch (Throwable t) {
            // 反射调用失败：agent 可能刚卸载 / 内部报错。不缓存失败结论，下次调用继续尝试。
            logThrottled("LoadedClassProvider.invokeFail",
                    "LoadedClassProvider 调用运行期类枚举失败，本次跳过静态根扫描 | 异常=" + t);
            return EMPTY;
        }
    }

    /** 当前是否具备运行期类枚举能力（只读状态，不触发探测）。 */
    public static boolean available() {
        return providerMethod != null;
    }

    /**
     * 强制清除已有探测结论，下次 {@link #loadedClasses()} 重新探测。
     *
     * <p>用于"agent 明确报告已 attach"之后立刻生效，或在单测里重置状态。
     */
    public static void invalidate() {
        synchronized (LOCK) {
            providerMethod = null;
            nextResolveAt = 0L;
        }
    }

    // ===================== 能力探测 =====================

    /**
     * 探测 provider 类与静态方法；缓存成功结果，失败按 {@value #NEGATIVE_RETRY_NANOS} 纳秒限频重试。
     *
     * @return 可调用的静态方法；未探测到返回 {@code null}
     */
    private static Method resolve() {
        Method existing = providerMethod;
        if (existing != null) {
            return existing;
        }
        long now = System.nanoTime();
        // 快速失败路径：负缓存期内直接返回，避免每次调用都走一遍 Class.forName。
        if (now - nextResolveAt < 0) {
            return null;
        }
        synchronized (LOCK) {
            if (providerMethod != null) {
                return providerMethod;
            }
            now = System.nanoTime();
            if (now - nextResolveAt < 0) {
                return null;
            }
            // 先占住下一个重试时间点，失败/异常路径就不必重复赋值。
            nextResolveAt = now + NEGATIVE_RETRY_NANOS;
            try {
                Class<?> provider = Class.forName(PROVIDER_CLASS_NAME, false,
                        LoadedClassProvider.class.getClassLoader());
                Method candidate = provider.getMethod(PROVIDER_METHOD_NAME);
                if (!Modifier.isStatic(candidate.getModifiers())) {
                    logThrottled("LoadedClassProvider.notStatic",
                            "LoadedClassProvider 探测到 provider 方法但不是 static，静态根扫描被跳过 | 方法="
                                    + PROVIDER_CLASS_NAME + "." + PROVIDER_METHOD_NAME);
                    return null;
                }
                Class<?> returnType = candidate.getReturnType();
                boolean contractOk = returnType == Class[].class || Collection.class.isAssignableFrom(returnType);
                if (!contractOk) {
                    logThrottled("LoadedClassProvider.badSignature",
                            "LoadedClassProvider 探测到 provider 方法但返回类型不符合契约，静态根扫描被跳过 | 返回类型="
                                    + returnType.getName());
                    return null;
                }
                try {
                    candidate.setAccessible(true);
                } catch (Throwable ignored) {
                    // 访问不到时后面的 invoke 会失败，由 invoke 的 catch 兜底。
                }
                providerMethod = candidate;
                // 成功：清掉重试时间点，后续直接命中。
                nextResolveAt = 0L;
                ModLog.log(ModLog.PARSE, "LoadedClassProvider 已连接运行期类枚举能力 | 提供者="
                        + PROVIDER_CLASS_NAME + "#" + PROVIDER_METHOD_NAME);
                return candidate;
            } catch (Throwable t) {
                // 找不到 / 类初始化失败 / agent 没装：这正是降级路径，不是错误，只记限频日志。
                logThrottled("LoadedClassProvider.missing",
                        "LoadedClassProvider 没有运行期类枚举能力，静态根扫描被跳过（"
                                + PROVIDER_CLASS_NAME + "#" + PROVIDER_METHOD_NAME
                                + " 不存在或不可用；agent 注入后会自动重试）| 原因=" + t);
                return null;
            }
        }
    }

    /** 统一的限频日志入口（每 40 tick 最多一行）。 */
    private static void logThrottled(String key, String message) {
        ModLog.logThrottled(key, ModLog.TICK_INTERVAL, ModLog.PARSE, message);
    }
}
