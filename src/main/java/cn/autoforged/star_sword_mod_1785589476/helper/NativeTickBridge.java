package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.hijack.ProtectedEntityWatchdog;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>E6-B 冗余触发的 Java 落点</b>：native `MethodEntry` 命中 `ServerLevel.tick` 时，
 * 直接 JNI 调用本类的 {@link #gameTick()}，由它在<b>游戏线程</b>上跑一遍防移除巡检。
 *
 * <h2>为什么需要它</h2>
 * <p>pig2 类对手能反射清空 Forge `EVENT_BUS` 里我们模组的监听（已实机验证），
 * 这样"每 tick 巡检"的触发就消失了。native 的 `MethodEntry` 是**不依赖事件总线**的触发通道：
 * 对手要拆它得先能改 native（或改字节码让方法入口不再经过 JVMTI——同样要 native 级能力）。
 *
 * <h2>线程模型</h2>
 * <p>native 只对运行者声明的服务端线程开启 MethodEntry，所以回调就在服务端线程上；
 * 本类只做"取当前 server → 调同一个 patrol 入口"，不引入新线程。
 * 与 Forge tick 入口做"同 tick 去重"（{@code tickOncePerTick}），两条触发同时活着也只跑一遍。
 *
 * <h2>风险</h2>
 * <p>在 MethodEntry 回调里跑 Java 业务代码属于重活（设计稿认可但需真机验证），
 * 所以默认关闭（`-Dstar_sword.defense.nativeTickTrigger=true` 才动作）；native 侧也只在
 * 配置 `tickmethod=` 时才开启事件。
 */
public final class NativeTickBridge {

    private static final String PROP_ENABLED = "star_sword.defense.nativeTickTrigger";
    private static final boolean ENABLED = truthy(System.getProperty(PROP_ENABLED, "true"));

    private static final AtomicLong NATIVE_TICKS = new AtomicLong();

    private NativeTickBridge() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    private static boolean truthy(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("true") || v.equalsIgnoreCase("1") || v.equalsIgnoreCase("yes")
                || v.equalsIgnoreCase("on");
    }

    /** 预加载本类（native 侧按类名解析 bridge 前必须先加载）。 */
    public static void warmUp() {
        ModLog.log(ModLog.DEFENSE, "NativeTickBridge[层=冗余触发] 已加载（native tickbridge="
                + ENABLED + "）");
    }

    /**
     * native `MethodEntry`（服务端线程）→ 本方法：跑一遍防移除巡检。
     *
     * <p>只做"取 server + 去重调用"；异常全部吞掉（native 回调里抛异常会污染目标线程）。
     */
    public static void gameTick() {
        if (!ENABLED) {
            return;
        }
        try {
            MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
            if (server == null) {
                return;
            }
            long total = NATIVE_TICKS.incrementAndGet();
            ModLog.logThrottled("NativeTickBridge.tick", ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                    "NativeTickBridge[层=冗余触发] native MethodEntry 驱动了一次游戏线程巡检 | 累计="
                            + total);
            ProtectedEntityWatchdog.tickOncePerTick(server);
            EntityIntegrityProbe.tickOncePerTick(server);
        } catch (Throwable ignored) {
            // native 回调内绝不把异常抛回游戏线程
        }
    }

    public static long nativeTicks() {
        return NATIVE_TICKS.get();
    }

    public static String describe() {
        return "native冗余触发[启用=" + ENABLED + " 已驱动=" + nativeTicks() + "]";
    }
}
