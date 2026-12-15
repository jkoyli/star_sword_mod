package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.guard.GuardSupport;
import cn.autoforged.star_sword_mod_1785589476.guard.RenderGuard;
import net.minecraft.client.Minecraft;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 4-1 F7：渲染入口的 Java 可见探针（生产调用点）。
 *
 * <p>真实 {@code SwapBuffers}/{@code wglSwapBuffers} 在 native 侧；这里只检查 Java 侧
 * 可见的两个渲染入口对象是否被替换：窗口对象（{@code Minecraft.getWindow()}）与主渲染目标
 * （{@code Minecraft.getMainRenderTarget()}）。只做检测与计数（report 语义），不改对象、
 * 不清屏；enforce 在 Java 可见层无法恢复原对象时按只读报告并显式记一条边界事件。
 *
 * <p>由 {@link ModClientForgeEvents#onClientTick} 每 tick 调用（内部按 20 tick 采样）。
 */
public final class RenderGuardProbe {

    private static final Map<String, RenderGuard.HookSlot> SLOTS = new ConcurrentHashMap<>();
    private static final AtomicBoolean ENFORCE_WARNED = new AtomicBoolean();
    private static int ticks;

    private RenderGuardProbe() {
    }

    /** 客户端 tick 调用；任何异常静默（不能影响渲染/主线程）。 */
    public static void tick(Minecraft mc) {
        try {
            if (mc == null) {
                return;
            }
            if ((++ticks % 20) != 0) {
                return;
            }
            GuardSupport.Mode configured = GuardSupport.policyMode(
                    "renderguard", GuardSupport.Mode.REPORT);
            if (configured == GuardSupport.Mode.ENFORCE && ENFORCE_WARNED.compareAndSet(false, true)) {
                GuardSupport.emit("renderguard.enforce.readonly",
                        "scope=java-window+main-render-target reason=no-restore-api"
                        + " action=report-only（真实 SwapBuffers 恢复在 native 侧）");
            }
            observe("minecraft-window", mc.getWindow());
            observe("minecraft-main-render-target", mc.getMainRenderTarget());
        } catch (Throwable ignored) {
            // fail-open
        }
    }

    private static void observe(String id, Object current) {
        if (current == null) {
            return;
        }
        RenderGuard.HookSlot slot = SLOTS.get(id);
        if (slot == null) {
            slot = new RenderGuard.HookSlot(id, current);
            SLOTS.put(id, slot);
            RenderGuard.register(slot);
            return;
        }
        if (slot.hooked()) {
            // 若对象曾偏离又回到原值，允许恢复后再比较
            if (current == slot.original()) {
                slot.restore();
            } else {
                slot.swap(current);
            }
        } else if (current != slot.original()) {
            slot.swap(current);
        }
        // Java 可见层只报告，不冒充恢复（enforce 的 native 恢复不在本类范围）。
        RenderGuard.evaluate(slot, GuardSupport.Mode.REPORT);
    }

    /** 测试隔离。 */
    public static void resetForTest() {
        SLOTS.clear();
        ticks = 0;
        ENFORCE_WARNED.set(false);
    }
}
