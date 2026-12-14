package cn.autoforged.star_sword_mod_1785589476.policy;

/**
 * 进程内策略运行时入口（唯一实例）。
 *
 * <p>为什么需要它：{@link PolicyRuntime} 本身是可测试的普通对象；运行时只应有一个轮询线程。
 * 模组入口、early entry 服务、命令面、{@code AgentStatus} 都从这里取同一个实例。
 *
 * <p>纯 JDK：不引用 Minecraft/Forge，early service 也能安全调用。
 */
public final class PolicyBootstrap {

    private static volatile PolicyRuntime runtime;

    private PolicyBootstrap() {
    }

    /** 幂等启动；失败只记日志，不阻断调用方。 */
    public static PolicyRuntime start() {
        PolicyRuntime current = runtime;
        if (current != null) {
            if (!current.isRunning()) {
                current.start();
            }
            return current;
        }
        synchronized (PolicyBootstrap.class) {
            if (runtime == null) {
                // 2.6.0 启动断言：默认档必须保持保守；被改动时先记录，不阻断启动（fail-open）。
                java.util.List<String> defaultProblems = PolicyCatalog.assertDefaults();
                if (!defaultProblems.isEmpty()) {
                    System.err.println("[star_sword] policy.defaults.assert.fail "
                            + String.join(",", defaultProblems));
                }
                try {
                    PolicyRuntime created = new PolicyRuntime();
                    created.start();
                    runtime = created;
                } catch (Throwable throwable) {
                    // 策略层失败不能拖垮游戏/服务层启动。
                    System.err.println("[star_sword] policy.start.fail " + throwable);
                    PolicyRuntime fallback = new PolicyRuntime();
                    runtime = fallback;
                }
            }
            return runtime;
        }
    }

    /** 当前实例；{@code null} = 还没启动（状态展示走默认值）。 */
    public static PolicyRuntime get() {
        return runtime;
    }

    public static int markPluginsSeen(int count) {
        PolicyRuntime current = start();
        return current.markPluginsSeen(count).pluginsSeen();
    }

    /**
     * watchdog 的 {@code policy.reload} 命令入口：立即重读 {@code policy.json}。
     *
     * <p>只读文件、原子写 {@code policy.state.tsv}；不修改配置文件。返回 true 表示运行时
     * 已存在并完成一次 reload。
     */
    public static boolean reloadNow() {
        PolicyRuntime current = runtime;
        if (current == null) {
            return false;
        }
        try {
            current.reloadNow();
            return true;
        } catch (Throwable failed) {
            return false;
        }
    }

    public static void stop() {
        PolicyRuntime current = runtime;
        if (current != null) {
            current.stop();
        }
    }
}
