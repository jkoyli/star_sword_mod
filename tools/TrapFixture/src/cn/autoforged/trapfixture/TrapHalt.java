package cn.autoforged.trapfixture;

/**
 * 验收专用：一个在 harness agent attach 之后才被加载的类，里面只放一个
 * {@code Runtime.halt(0)} 调用点。
 *
 * <p>为什么单独一个类：{@link TrapFixture} 由 {@code -javaagent} 在 premain 阶段加载，
 * 早于产品 agent 注册 exitblock 变换器，因此它自己的 halt 调用点不会被改写（d 的第一版
 * 只看到正常退出、没有 {@code exitblock.blocked}）。把调用点放进这个类，首次
 * {@link #halt()} 时才触发类加载，exitblock 就能看到并中和它。
 *
 * <p>默认不启用；只有 {@code -Dtrapfixture.haltOnClose=true}（默认是 true 的旧行为在
 * TrapFixture 里）且走到关窗路径时才加载。
 */
public final class TrapHalt {

    private TrapHalt() {
    }

    /** 调用点必须保持是 Runtime.halt，供 exitblock 的 scan/block 命中。 */
    public static void halt() {
        Runtime.getRuntime().halt(0);
    }
}
