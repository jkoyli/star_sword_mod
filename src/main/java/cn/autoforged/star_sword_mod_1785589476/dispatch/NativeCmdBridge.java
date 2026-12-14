package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>native 命令通道的 Java 侧锚点</b>。
 *
 * <p>native 不能反向绑定 JNI（也不该依赖我们的类被完整保留），所以这里只暴露
 * <b>静态字段/静态方法</b>，由 native 在已加载类里按名读取：
 *
 * <ul>
 *   <li>{@link #REREG_LISTENER} / {@link #EVENT_BUS} / {@link #EXPECTED_LISTENERS}：
 *       B4 事件重注册所需的监听器对象、{@code MinecraftForge.EVENT_BUS} 与预期监听器数；</li>
 *   <li>{@link #SERVER_LEVELS}：B3 deepremove/swapcontainer 的入口对象（服务端关卡实例）；</li>
 *   <li>{@link #panic()}：C 段 OS 热键的最后一跳（解封 + 重注册 + 关屏 + 恢复标题）。</li>
 * </ul>
 *
 * <p>边界：如果我们的监听器类本身被对手掏空，重注册只能得到 no-op —— native 侧会报警
 * （{@code events.restore.noop}），不假装恢复。详见 {@code docs/health-defense.md}。
 */
@Mod.EventBusSubscriber(modid = "star_sword_mod_1785589476")
public final class NativeCmdBridge {

    /** 已注册进 Forge 事件总线的监听器对象（native 用它做重新注册）。 */
    public static volatile Object REREG_LISTENER;

    /** {@code MinecraftForge.EVENT_BUS} 的引用（native 读计数/重新注册）。 */
    public static volatile Object EVENT_BUS;

    /** 发布时的监听器数；native 每 2s 对比，少了就 rereg。 */
    public static volatile int EXPECTED_LISTENERS;

    /** 服务端关卡实例（首期只支持主世界/单维度；见 docs/dispatch.md）。 */
    public static volatile Object[] SERVER_LEVELS = new Object[0];

    private NativeCmdBridge() {
    }

    /**
     * 启动期调用一次：把握手信息交给 native（通过静态字段，无需 JNI 反向绑定）。
     */
    public static void publishEventBus(Object listener, Object bus) {
        REREG_LISTENER = listener;
        EVENT_BUS = bus;
        EXPECTED_LISTENERS = listenerCount(bus);
        ModLog.log(ModLog.AGENT, "nativecmd.bridge bus=" + (bus == null ? "null" : "present")
                + " listener=" + (listener == null ? "null" : "present")
                + " expected=" + EXPECTED_LISTENERS);
    }

    /** 读事件总线的监听器数；读不到返回 -1（native 会跳过自检而不是误报）。 */
    public static int listenerCount(Object bus) {
        if (bus == null) {
            return -1;
        }
        try {
            Method method = bus.getClass().getMethod("getListenerCount");
            Object value = method.invoke(bus);
            return value instanceof Number number ? number.intValue() : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** 服务端启动：刷新 native 可读的关卡数组。 */
    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        publishLevels(event.getServer());
    }

    /** 服务端停止：清空，避免 native 操作已关闭的关卡。 */
    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        SERVER_LEVELS = new Object[0];
    }

    private static void publishLevels(MinecraftServer server) {
        if (server == null) {
            SERVER_LEVELS = new Object[0];
            return;
        }
        try {
            List<Object> levels = new ArrayList<>();
            for (ServerLevel level : server.getAllLevels()) {
                levels.add(level);
            }
            SERVER_LEVELS = levels.toArray();
            ModLog.log(ModLog.AGENT, "nativecmd.bridge levels=" + levels.size());
        } catch (Throwable throwable) {
            SERVER_LEVELS = new Object[0];
            ModLog.log(ModLog.AGENT, "nativecmd.bridge levels.fail error=" + throwable);
        }
    }

    /**
     * native {@code panic} 命令的最后一跳：切回客户端线程执行 panic 序列。
     *
     * @return true = 已排队执行；false = 非客户端 / 客户端未就绪
     */
    public static boolean panic() {
        try {
            cn.autoforged.star_sword_mod_1785589476.client.HotkeyCheckpoints.mark(
                    cn.autoforged.star_sword_mod_1785589476.client.HotkeyCheckpoints.CONSUME);
            return cn.autoforged.star_sword_mod_1785589476.client.PanicKey.triggerFromNative();
        } catch (Throwable throwable) {
            return false;
        }
    }
}
