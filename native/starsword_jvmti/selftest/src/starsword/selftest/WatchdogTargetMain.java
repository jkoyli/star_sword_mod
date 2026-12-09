package starsword.selftest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * M5（watchdog 防覆盖）端到端自测的目标 JVM（纯 JDK，无第三方依赖）。
 *
 * <p>行为：
 * <ol>
 *   <li>打印 {@code PID=<pid>} / {@code READY}；</li>
 *   <li>等 marker 文件（脚本在 attach 成功后才写 marker，保证 Guard 的第一次加载发生在
 *       ClassFileLoadHook 注册之后，走 load 期打补丁路径）；</li>
 *   <li>加载合成类 {@code starsword.selftest.Guard} 并打印一行
 *       {@code RESULT GUARD allow=.. limit=.. untouched=..}（期望是补丁后的 AFTER 值）；</li>
 *   <li>之后每 250ms 重新调用 Guard 并打印一行 {@code STATE GUARD allow=.. limit=.. untouched=..}，
 *       持续 N 秒（供脚本在 tamper 之后重读"最终是否仍为补丁值"），最后打印 {@code DONE}。</li>
 * </ol>
 *
 * <p>为什么按固定间隔重复打印：tamper 进程会把目标类覆盖回原始字节；watchdog 线程会在
 * 下一个 tick 重新回放补丁字节。脚本需要看到"最后一次 STATE 仍是 AFTER"来证明防覆盖生效。
 *
 * <p>用法：{@code WatchdogTargetMain <markerPath> <waitSeconds> <stateSeconds>}
 */
public final class WatchdogTargetMain {

    private static final long STATE_INTERVAL_MS = 250L;

    private WatchdogTargetMain() {
    }

    public static void main(String[] args) throws Exception {
        Path marker = Paths.get(args.length > 0 ? args[0] : "go.load");
        int waitSeconds = (args.length > 1) ? Integer.parseInt(args[1]) : 30;
        int stateSeconds = (args.length > 2) ? Integer.parseInt(args[2]) : 20;

        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.println("READY");
        System.out.flush();

        waitForMarker(marker, waitSeconds);
        System.out.flush();

        // attach 之后才第一次加载 Guard -> hook 以 load 模式补丁（patch.apply）。
        printGuard("RESULT");

        // 持续重读：tamper 后 watchdog 应把类重新转换回补丁版本。
        long deadline = System.currentTimeMillis() + stateSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            printGuard("STATE");
            Thread.sleep(STATE_INTERVAL_MS);
        }

        System.out.println("DONE");
        System.out.flush();

        // 保持存活，给外部脚本时间断言日志/清理。
        Thread.sleep(15000L);
    }

    private static void waitForMarker(Path marker, int maxSeconds) throws Exception {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(marker)) {
                return;
            }
            Thread.sleep(100L);
        }
        System.out.println("TIMEOUT waiting for marker: " + marker);
        System.out.flush();
        System.exit(3);
    }

    private static void printGuard(String tag) throws Exception {
        Class<?> guard = Class.forName("starsword.selftest.Guard");
        Object allow = guard.getMethod("allow").invoke(null);
        Object limit = guard.getMethod("limit").invoke(null);
        Object untouched = guard.getMethod("untouched", int.class).invoke(null, Integer.valueOf(2));
        System.out.println(tag + " GUARD allow=" + allow + " limit=" + limit + " untouched=" + untouched);
        System.out.flush();
    }
}
