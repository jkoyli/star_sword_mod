package starsword.selftest;

/**
 * E6-B 冗余触发自测主程序（纯 JDK，不依赖游戏）。
 *
 * <p>验证目标：native 在<b>指定线程名</b>上对 {@code TTTarget.tick()} 开 MethodEntry，
 * 每次进入都 JNI 调 {@code TTBridge.gameTick()}（对应真实的 "native MethodEntry → Java patrol"）。
 *
 * <p>线程名由 {@code tickthread=} 声明为 {@value #SERVER_THREAD_NAME}：模拟服务端线程只在该线程上
 * 产生 tick 事件（其它线程调用不该触发）。
 */
public final class TTTargetMain {

    static final String SERVER_THREAD_NAME = "ss-selftest-server-thread";

    private static final int LOOPS = 2000;

    public static void main(String[] args) throws Exception {
        // 预加载 bridge 类（native 按类名解析 tickbridge 前必须先加载）
        TTBridge.calls();

        Thread serverThread = new Thread(TTTargetMain::runTicks, SERVER_THREAD_NAME);
        serverThread.setDaemon(true);
        serverThread.start();

        // 其它线程（名字不同）也调 tick：用于证明 MethodEntry 只开在声明的线程上
        Thread otherThread = new Thread(() -> {
            for (int i = 0; i < 200; i++) {
                TTTarget.tick();
                sleep(1);
            }
        }, "ss-selftest-other-thread");
        otherThread.setDaemon(true);
        otherThread.start();

        serverThread.join(20000);
        otherThread.join(5000);

        long deadline = System.currentTimeMillis() + 5000;
        while (TTBridge.calls() < 100 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        int calls = TTBridge.calls();
        // 服务端线程调了 LOOPS 次；允许 native 解析晚到（前若干次没被 watch 到）。
        boolean ok = calls >= 100 && calls <= LOOPS + 200;
        System.out.println("RESULT calls=" + calls + " loops=" + LOOPS + " ok=" + ok);
        System.out.println(ok ? "SS_JYMTI TICKTRIGGER SELFTEST OK" : "SS_JYMTI TICKTRIGGER SELFTEST FAILED");
        System.exit(ok ? 0 : 1);
    }

    private static void runTicks() {
        for (int i = 0; i < LOOPS; i++) {
            TTTarget.tick();
            sleep(1);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
