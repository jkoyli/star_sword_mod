package cn.autoforged.star_sword_early;

/**
 * 可选 Java agent premain：在 ModLauncher / SERVICE 层 provider 实例化之前安装
 * {@link EarlyExecGuard}。使用：{@code -javaagent:<gameDir>/mods/star_sword_early.jar}。
 *
 * <p>为什么需要：SERVICE 层 provider 的实例化顺序由 JDK {@code ServiceLoader} 遍历
 * {@code ModuleLayer} 的 {@code Configuration.modules()} 决定，而它是 {@code Set.of(...)}，
 * 每个 JVM 迭代顺序随机（实测默认无参数 8 次里 5 次对手先），所以只靠 ITS {@code clinit}
 * 不能保证先安装 guard。premain 位于 ModLauncher 之前，能稳定阻断对手在 ITS clinit 里的重启/退出。
 *
 * <p>本类纯 JDK；任何异常都不阻断启动。默认启用 {@link EarlyExecGuard}，
 * {@code -Dstar_sword.earlyguard=off} 或 {@code star_sword.earlyentry=off} 时不安装。
 */
public final class EarlyPremain {

    private EarlyPremain() {
    }

    public static void premain(String agentArgs) {
        try {
            EarlyExecGuard.installIfEnabled();
        } catch (Throwable t) {
            try {
                EntryActivation.warn("early premain failed: " + t);
            } catch (Throwable ignored) {
                // 启动期只尽力记录，绝不阻断。
            }
        }
    }
}