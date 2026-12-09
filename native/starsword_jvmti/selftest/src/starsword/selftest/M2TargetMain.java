package starsword.selftest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * M2 通用端到端自测的目标 JVM（纯 JDK，无第三方依赖）。
 *
 * 它只做一件事：在指定时机加载/调用合成类 {@code starsword.selftest.Guard} 并打印行为，
 * 用来验证 patchDir 的"原始字节 SHA-256 命中 -> 替换 -> 行为翻转"。
 *
 * 三种模式（对应 ClassFileLoadHook 的两条应用路径）：
 *   load       —— 等 attach（hook 注册）之后才第一次加载 Guard；验证 load 期替换。
 *   preload    —— attach 之前先加载 Guard；用于观察"已加载类在 retransform 时收到的字节"。
 *   two-phase  —— 两阶段：
 *                   阶段 1：等 marker1 -> 加载 Guard（此时已有 agent 提供 retransform 能力，
 *                           JVM 会缓存该类的当前字节；本阶段不带 patchDir，所以是未补丁字节）；
 *                   阶段 2：等 marker2（第二个 agent 用 retransform 触发替换）-> 再次调用并打印，
 *                           验证 retransform 路径上的替换效果。
 *
 * 输出行（供外部脚本断言）：
 *   PID=<pid>
 *   MODE=load|preload|two-phase
 *   PRELOAD  GUARD allow=<bool> limit=<int> untouched=<int>    （仅 preload）
 *   BASELINE GUARD allow=<bool> limit=<int> untouched=<int>    （仅 two-phase，阶段 1 之后）
 *   READY
 *   RESULT   GUARD allow=<bool> limit=<int> untouched=<int>
 *   DONE
 *
 * 用法：M2TargetMain <markerBase> <maxWaitSeconds> [load|preload|two-phase]
 */
public final class M2TargetMain {

    private M2TargetMain() {
    }

    public static void main(String[] args) throws Exception {
        Path markerBase = Paths.get(args.length > 0 ? args[0] : "go.load");
        int maxSeconds = args.length > 1 ? Integer.parseInt(args[1]) : 60;
        String mode = (args.length > 2) ? args[2] : "load";

        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.println("MODE=" + mode);

        if ("preload".equals(mode)) {
            // attach 之前先加载目标类：之后由 retransform=... 触发重转换来打补丁
            printGuard("PRELOAD");
        }
        System.out.println("READY");
        System.out.flush();

        if ("two-phase".equals(mode)) {
            // 阶段 1：第一个 agent 已提供 retransform 能力，此时加载的类字节会被 JVM 缓存
            waitForMarker(Paths.get(markerBase.toString() + ".1"), maxSeconds);
            Class.forName("starsword.selftest.Guard");
            printGuard("BASELINE");
            // 阶段 2：第二个 agent 用 retransform 触发替换
            waitForMarker(Paths.get(markerBase.toString() + ".2"), maxSeconds);
            Thread.sleep(300L);
            printGuard("RESULT");
        } else {
            waitForMarker(markerBase, maxSeconds);
            // 留一点时间让 attach 侧的 post-init（retransform 等）完成
            Thread.sleep(300L);
            if (!"preload".equals(mode)) {
                // load 模式：第一次加载 Guard 发生在 hook 注册之后 -> 走 load 期替换路径
                Class.forName("starsword.selftest.Guard");
            }
            printGuard("RESULT");
        }

        System.out.println("DONE");
        System.out.flush();

        // 保持存活，给外部脚本时间断言日志/清理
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
