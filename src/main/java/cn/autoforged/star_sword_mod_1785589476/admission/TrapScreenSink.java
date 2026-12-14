package cn.autoforged.star_sword_mod_1785589476.admission;

/**
 * <b>V6 trap 屏回调</b>：准入执行器只负责“点名”，真正把窗口/按键入口标成
 * trap 的代码在客户端层（{@code client.TrapScreenRegistry} 等）。
 *
 * <p>用回调而不是直接依赖客户端类，保证 admission 包可以在无 Minecraft 的
 * 离线测试里跑；运行时由 {@code StarSwordMod} 接一个实现进来。
 */
@FunctionalInterface
public interface TrapScreenSink {

    /**
     * 标记一个 trap 屏/按键钩子类。
     *
     * @param className 第三方类内部名（{@code a/b/C}）
     * @param sha12     来源 jar 的 12 位短哈希
     */
    void markTrapScreen(String className, String sha12);
}
