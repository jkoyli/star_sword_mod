package starsword.selftest;

/**
 * ⑩ attachguard 长跑目标 JVM（纯 JDK）。
 *
 * <p>用法：{@code SoakMain <秒数>}。
 *
 * <p>与 {@link DummyMain} 的分工：DummyMain 用"等标记文件"精确控制 attach 时机，只活十几秒；
 * 本类在 attachguard=audit 档下持续制造类加载 + GC 压力，用来证明
 * <b>"inline hook 常驻不会把 JVM 弄崩/弄死锁"</b>：
 * 任何"半写指令 / 在 hook 里拿了不该拿的锁"都会在这段时间里被放大成崩溃或卡死。
 */
public final class SoakMain {

    private SoakMain() {
    }

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 60;

        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.println("READY");
        System.out.flush();

        long deadline = System.currentTimeMillis() + seconds * 1000L;
        long i = 0;
        while (System.currentTimeMillis() < deadline) {
            // 持续类加载（命中 ClassFileLoadHook）+ 周期性 GC（制造线程交错）
            Class.forName("java.util.concurrent.ConcurrentHashMap");
            if ((i++ % 200) == 0) {
                System.gc();
            }
            Thread.sleep(10L);
        }

        System.out.println("DONE");
        System.out.flush();
    }
}
