package cn.autoforged.star_sword_mod_1785589476.selfguard;

import java.lang.reflect.Method;

/**
 * {@link SelfGuard.Restorer} 的默认实现：反射调用 agent 侧
 * {@code cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation#redefine(Class, byte[])}，
 * 由它再用 {@code Instrumentation#redefineClasses} 写回标准字节。
 *
 * <p>为什么用反射而不是直接 import：
 * <ul>
 *   <li>selfguard 是纯 JDK 模块，不能把 agent/ModLog/MC 类型拖进编译期依赖；</li>
 *   <li>{@code AgentInstrumentation} 只在真实运行（agent 已接通）时才可用；测试进程里
 *       {@code Class.forName} 失败就直接返回 {@code false}，不抛异常。</li>
 * </ul>
 *
 * <p>约束：只做 redefine，不安装/卸载 transformer，不改变类结构；结构已变的类由 JVM 拒绝，
 * 本类只把失败原因返回为 {@code false}，由 {@link SelfGuard} 记
 * {@code selfguard.restore.failed}/{@code selfguard.restore.error}。
 */
public final class SelfGuardRestorer implements SelfGuard.Restorer {

    /** 桥接类的全名（字符串，避免编译期依赖）。 */
    public static final String BRIDGE_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation";

    private final ClassLoader loader;

    public SelfGuardRestorer() {
        this(SelfGuardRestorer.class.getClassLoader());
    }

    public SelfGuardRestorer(ClassLoader loader) {
        this.loader = loader;
    }

    /**
     * 尝试把标准字节 redefine 回目标类。
     *
     * @return true 仅当桥接类、目标类与 redefine 都成功；任何缺失/异常均返回 false
     */
    @Override
    public boolean restore(String className, byte[] standardBytes) {
        if (className == null || className.isBlank()
                || standardBytes == null || standardBytes.length < 10) {
            return false;
        }
        try {
            Class<?> bridge = Class.forName(BRIDGE_CLASS, false, loader);
            Method redefine = bridge.getMethod("redefine", Class.class, byte[].class);
            Class<?> target = findTargetClass(className);
            if (target == null) {
                return false;
            }
            Object result = redefine.invoke(null, target, standardBytes);
            // AgentInstrumentation.redefine：null 表示成功；字符串是失败原因。
            return result == null;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private Class<?> findTargetClass(String className) {
        ClassLoader[] candidates = new ClassLoader[]{loader, Thread.currentThread().getContextClassLoader()};
        for (ClassLoader candidate : candidates) {
            try {
                return Class.forName(className, false, candidate);
            } catch (Throwable ignored) {
                // 换下一个类加载器
            }
        }
        try {
            return Class.forName(className, false, ClassLoader.getSystemClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }
}
