package cn.autoforged.star_sword_mod_1785589476.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

/**
 * <b>native A2 守卫的输入桥</b>。
 *
 * <p>native 不能安全地在 MethodEntry 回调里做 Java 反射读血量，所以 Java 侧每 tick 把
 * “本地权威血量”发布到一个静态 float 字段；native 通过 JNI {@code GetStaticFloatField}
 * 读取它（字段名固定 {@code AUTHORITY_HEALTH}）。
 *
 * <p>读不到时写 {@link Float#NaN}：native 侧约定 NaN = fail-open（不关屏）。
 * 这个类只发布数字，不做判定、不写屏。
 */
public final class NativeDeathScreenBridge {

    /** native 读取的静态字段（float）。NaN = 不可用。 */
    public static volatile float AUTHORITY_HEALTH = Float.NaN;

    private NativeDeathScreenBridge() {
    }

    /** 客户端 tick 调用：刷新 native 可读的权威血量。 */
    public static void update(Minecraft mc) {
        float value = Float.NaN;
        try {
            LocalPlayer player = mc == null ? null : mc.player;
            if (player != null) {
                value = FakeDeathScreenGuard.effectiveAuthority(player);
            }
        } catch (Throwable ignored) {
            value = Float.NaN;
        }
        AUTHORITY_HEALTH = value;
    }

    /** 测试/诊断：当前发布值。 */
    public static float published() {
        return AUTHORITY_HEALTH;
    }

    /**
     * native 命中并关屏后同步回调：让 Java 侧仍然能做归因/反击（A3）。
     *
     * <p>native 在 {@code setScreen} 的 MethodEntry 里短路原方法，Java 的 Mixin HEAD 不会执行；
     * 但此时调用栈仍包含 {@code setScreen} 及更外层调用者，所以这里用 StackWalker 归因是有效的。
     * 该回调**不再关屏**（native 已经把 screen 写成 null），只做 `counter=report|hollow`。
     */
    public static void onNativeClose(Object screen) {
        try {
            if (screen instanceof net.minecraft.client.gui.screens.Screen value) {
                FakeDeathScreenGuard.onNativeClose(value);
            }
        } catch (Throwable ignored) {
            // 归因失败不影响 native 已经完成的关屏
        }
    }
}
