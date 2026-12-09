package starsword.selftest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * M4 jniops 端到端自测的目标 JVM（纯 JDK，无第三方依赖）。
 *
 * 本类同时充当 jniops 操作声明的目标类（classDot = starsword.selftest.M4TargetMain）：
 * 提供静态字段 / 静态方法 / 实例字段 / 实例方法，覆盖 M4 的 6 种操作：
 *   getstaticfield / setstaticfield / getinstancefield / setinstancefield /
 *   callstatic / callinstance。
 *
 * 时序：
 *   1) 启动后打印 PID / READY，然后等待 marker 文件（外部脚本 attach 前后写入）；
 *   2) marker 出现后每 200ms 打印一行 STATE，把全部静态成员当前值打出来，
 *      持续 <maxSeconds> 秒（给 jniops 线程延迟执行 + 外部断言留窗口）；
 *   3) 循环结束打印 DONE，再保持存活一小段时间供外部脚本清理。
 *
 * 输出行（供外部脚本断言）：
 *   PID=<pid>
 *   READY
 *   STATE flag=<bool> counter=<int> big=<long> label=<string> box=<int>   （循环打印）
 *   DONE
 *
 * 用法：M4TargetMain <markerFile> <maxSeconds>
 */
public final class M4TargetMain {

    /** 静态字段：jniops getstaticfield / setstaticfield 的读写目标。 */
    static boolean flag = false;
    static int counter = 7;
    static long big = 1L;
    static String label = "start";
    static M4Box box = new M4Box(1);

    private M4TargetMain() {
    }

    /** 静态方法：jniops callstatic 的调用目标（结果 int）。 */
    static int add(int a, int b) {
        return a + b;
    }

    /** 静态方法：jniops callstatic 的调用目标（参数/结果都是 String）。 */
    static String greet(String s) {
        return "hi " + s;
    }

    /** 静态方法：jniops callstatic 的调用目标（有副作用，写 counter）。 */
    static int bump() {
        counter += 100;
        return counter;
    }

    public static void main(String[] args) throws Exception {
        Path marker = Paths.get(args.length > 0 ? args[0] : "go.m4");
        int maxSeconds = args.length > 1 ? Integer.parseInt(args[1]) : 90;

        // main 类在启动时已初始化：静态字段（含 new M4Box(1)）此刻全部就绪，
        // jniops 的 GetLoadedClasses 查找因此一定能找到本类与 M4Box。
        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.println("READY");
        System.out.flush();

        long waitDeadline = System.currentTimeMillis() + maxSeconds * 1000L;
        while (System.currentTimeMillis() < waitDeadline) {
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

        long loopDeadline = System.currentTimeMillis() + maxSeconds * 1000L;
        while (System.currentTimeMillis() < loopDeadline) {
            printState();
            Thread.sleep(200L);
        }
        printState();

        System.out.println("DONE");
        System.out.flush();

        // 保持存活，给外部脚本时间做最终断言/清理；随后自行退出。
        Thread.sleep(5000L);
    }

    private static void printState() {
        M4Box b = box;
        String boxValue = (b == null) ? "null" : Integer.toString(b.getValue());
        System.out.println("STATE flag=" + flag + " counter=" + counter + " big=" + big
                + " label=" + label + " box=" + boxValue);
        System.out.flush();
    }
}
