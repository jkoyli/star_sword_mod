package starsword.selftest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * M0 自测的目标 JVM（纯 JDK，无第三方依赖）。
 *
 * 时序（与 ClassFileLoadHook 的语义对齐）：
 *   1) 启动后打印 PID 和 READY，然后**等待标记文件**；
 *   2) 外部 attach 进程把 native agent 通过 loadAgentPath 加载进本 JVM；
 *   3) 标记文件出现后，本进程才 Class.forName 加载 Sample / SampleAux
 *      —— 这两个类是在 hook 注册**之后**才加载的，因此会产生 mode=load 的 hook.callback；
 *   4) 打印 SAMPLE_FLAG / SAMPLE_AUX 后继续存活一段时间，等待外部脚本断言并清理。
 *
 * 用法：DummyMain <markerFile> <maxWaitSeconds>
 */
public final class DummyMain {

    private DummyMain() {
    }

    public static void main(String[] args) throws Exception {
        long pid = ProcessHandle.current().pid();
        Path marker = Paths.get(args.length > 0 ? args[0] : "go.load");
        int maxSeconds = args.length > 1 ? Integer.parseInt(args[1]) : 60;

        System.out.println("PID=" + pid);
        System.out.println("READY");
        System.out.flush();

        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(marker)) {
                break;
            }
            Thread.sleep(100L);
        }
        if (!Files.exists(marker)) {
            System.out.println("TIMEOUT waiting for marker: " + marker);
            System.out.flush();
            System.exit(3);
        }

        // attach 完成之后才加载采样类：确保 hook 已注册，能观测到 load 期的字节
        Class<?> sample = Class.forName("starsword.selftest.Sample");
        Object flag = sample.getMethod("flag").invoke(null);
        System.out.println("SAMPLE_FLAG=" + flag);

        Class<?> aux = Class.forName("starsword.selftest.SampleAux");
        Object value = aux.getMethod("value").invoke(null);
        System.out.println("SAMPLE_AUX=" + value);

        System.out.println("DONE");
        System.out.flush();

        // 保持存活，给外部脚本时间断言日志/进程仍健康；随后自行退出
        Thread.sleep(15000L);
    }
}
