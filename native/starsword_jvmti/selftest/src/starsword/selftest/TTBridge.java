package starsword.selftest;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * E6-B 冗余触发自测夹具：native `tickbridge=` 回调的 Java 落点（中性类名）。
 *
 * <p>真实场景里它对应 {@code NativeTickBridge.gameTick()}：在服务端线程上跑一遍防移除巡检。
 * 自测里只计数，用来断言"native 真的通过 MethodEntry 调到了 Java"。
 */
public final class TTBridge {

    private static final AtomicInteger CALLS = new AtomicInteger();

    private TTBridge() {
    }

    /** native 回调入口（`()V`）。 */
    public static void gameTick() {
        CALLS.incrementAndGet();
    }

    public static int calls() {
        return CALLS.get();
    }
}
