package starsword.selftest;

/**
 * E6-B 冗余触发自测夹具：被 MethodEntry watch 的"tick 方法"（中性类名）。
 *
 * <p>对应真实场景里的 `ServerLevel.tick`：运行者用 `tickmethod=` 声明它，
 * native 在指定线程上开 MethodEntry，命中时 JNI 调 `TTBridge.gameTick()`。
 */
public final class TTTarget {

    /** 自测里被调用的 tick 入口（`()V`）。 */
    public static void tick() {
        // 空方法：只关心"方法进入事件"是否到达 native
    }
}
