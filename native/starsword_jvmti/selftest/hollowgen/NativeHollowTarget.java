/**
 * B3 native 集成测试目标 JVM：
 *  - 打印 PID 后等 flag 文件（让外部脚本写 active.tsv + 预生成标记）；
 *  - 等 1.5s（覆盖 native 的 active.tsv 1 秒刷新周期）后加载 LateTarget；
 *  - 调用 LateTarget.probe()，打空后应为 0（原始为 42）。
 */
import java.nio.file.Files;
import java.nio.file.Path;

public final class NativeHollowTarget {

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: NativeHollowTarget <load.flag> <result.file> <pid.file>");
            System.exit(2);
        }
        Path flag = Path.of(args[0]);
        Path result = Path.of(args[1]);
        Path pidFile = Path.of(args[2]);
        long pid = ProcessHandle.current().pid();
        Files.writeString(pidFile, Long.toString(pid));
        System.out.println("PID=" + pid);
        System.out.flush();

        long deadline = System.currentTimeMillis() + 30000L;
        while (!Files.exists(flag)) {
            if (System.currentTimeMillis() > deadline) {
                System.out.println("TIMEOUT waiting for " + flag);
                System.exit(3);
            }
            Thread.sleep(50L);
        }
        /* native 侧 active.tsv 刷新周期 1s；等过一轮，确保目标类加载时 PID 门已生效。 */
        Thread.sleep(1500L);

        Class<?> late = Class.forName("LateTarget");
        Object value = late.getMethod("probe").invoke(null);
        System.out.println("PROBE=" + value);

        /* 生成失败的类：只有构造器 -> native 记 noHollowableMethods，回退预生成字节。 */
        Class<?> fallback = Class.forName("FallbackOnly");
        fallback.getConstructor().newInstance();
        System.out.println("FALLBACK_LOADED");

        Files.writeString(result, "PROBE=" + value);
        System.out.println("DONE");
    }
}
