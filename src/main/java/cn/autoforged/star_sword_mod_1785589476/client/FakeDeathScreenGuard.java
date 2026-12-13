package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation;
import cn.autoforged.star_sword_mod_1785589476.dispatch.DispatchEngine;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapAttribution;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapCounter;
import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import cn.autoforged.star_sword_mod_1785589476.networking.ModMessages;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;

import java.util.List;

/**
 * <b>客户端保证层：假死亡屏判定 + 归因 + 反击</b>（名字无关）。
 *
 * <p>唯一判据：{@code screen instanceof DeathScreen} <b>且</b>客户端权威血量 &gt; 0。
 * 判据里没有任何类名字符串比较；{@code instanceof DeathScreen} 天然覆盖所有子类。
 *
 * <p>行为（2026-12-14 起）：
 * <ol>
 *   <li><b>永不礼让</b>：关闭动作 ≤1 次/秒（防闪烁），但不会因为“关得太多”而停手；</li>
 *   <li><b>归因</b>：在 {@code Minecraft.setScreen} 的 HEAD 抓栈，取第一个第三方模组帧；</li>
 *   <li><b>反击</b>（默认 {@code deathtrap.counter=report} 只收集）：{@code hollow} 档只对
 *       归因到的那个类走 {@link DispatchEngine#enqueueForClasses} 本地入口，硬预算见
 *       {@link DeathTrapCounter}。</li>
 * </ol>
 */
public final class FakeDeathScreenGuard {

    private static volatile DeathTrapPolicy.FakeScreenGate GATE = new DeathTrapPolicy.FakeScreenGate();
    private static volatile DeathTrapCounter.Budget BUDGET = new DeathTrapCounter.Budget();

    private static long lastReportMs;
    private static int lastReportedFake = -1;
    private static int lastReportedPanic = -1;
    private static int lastReportedCounter = -1;
    private static long lastRateLimitedLogMs;
    private static int countered;

    private FakeDeathScreenGuard() {
    }

    /** 客户端 tick END 调用：负责“关屏”（永不因次数停手）。 */
    public static void tick(Minecraft mc) {
        if (mc == null || !DeathTrapPolicy.enabled()) {
            return;
        }
        ClientTitleMemory.remember(mc);
        LocalPlayer player = mc.player;
        if (player == null) {
            return;
        }
        // A2：把本地权威血量发布给 native（NaN = 不可用 = native fail-open）。
        NativeDeathScreenBridge.update(mc);
        boolean deathScreen = mc.screen instanceof DeathScreen;
        float authority = authorityHealth(player);
        if (!DeathTrapPolicy.isFakeDeathScreen(deathScreen, authority)) {
            // 真死或读数不可用：放行原版行为，不关屏。
            return;
        }
        String runtimeClass = mc.screen.getClass().getName();
        long now = System.currentTimeMillis();
        DeathTrapPolicy.ScreenAction action = GATE.onFakeScreen(now);
        switch (action) {
            case CLOSE -> {
                ClientScreenBypass.hardClose(mc, true);
                ModLog.defense("deathtrap.close count=" + GATE.closes() + " reason=normal path=java"
                        + " class=" + runtimeClass + " hp=" + authority
                        + " detected=" + GATE.detected(), null, "");
                if (DeathTrapPolicy.yieldEnabled()
                        && GATE.closes() >= DeathTrapPolicy.noticeAfter() && GATE.markNoticeShown()) {
                    // 仅在显式 yield=on（旧行为回滚）时显示我方提示屏。
                    showNotice(mc, runtimeClass, authority);
                }
                report(mc, false);
            }
            case SHOW_NOTICE -> {
                if (GATE.markNoticeShown()) {
                    showNotice(mc, runtimeClass, authority);
                }
                report(mc, false);
            }
            case QUIET -> report(mc, false);
            case RATE_LIMITED -> {
                // 限频不改变“继续关闭”的语义：本次不关只是防闪烁，下一秒继续关。
                // 日志本身也限频，避免每 tick 刷屏。
                if (now - lastRateLimitedLogMs >= DeathTrapPolicy.closeIntervalMs()) {
                    lastRateLimitedLogMs = now;
                    ModLog.defense("deathtrap.close count=" + GATE.closes()
                            + " reason=rate-limited path=java class=" + runtimeClass
                            + " hp=" + authority + " detected=" + GATE.detected(), null, "");
                }
                report(mc, false);
            }
        }
    }

    /**
     * <b>归因入口</b>：在 {@code Minecraft.setScreen} HEAD、确认是假死亡屏后调用。
     *
     * <p>与 {@link #tick(Minecraft)} 分开：setScreen 能拿到“是谁在调用”，tick 只能看到屏。
     * 这里只做归因 / 日志 / 可选反击，不关闭屏幕（关闭仍由 tick 的限频逻辑负责）。
     */
    public static void onDeathScreenRequested(Minecraft mc, Screen screen) {
        if (mc == null || !(screen instanceof DeathScreen) || !DeathTrapPolicy.enabled()) {
            return;
        }
        LocalPlayer player = mc.player;
        if (player == null) {
            return; // 登录期空玩家：交给 MinecraftSetScreenGuardMixin 的早期守卫
        }
        float authority = authorityHealth(player);
        if (!DeathTrapPolicy.isFakeDeathScreen(true, authority)) {
            return;
        }
        attributeAndCounter(screen, authority, "java");
    }

    /**
     * native 命中并关屏后的回调（A3 衔接）：不再关屏，只做归因/反击。
     *
     * <p>native 在 MethodEntry 短路原方法后，Java 的 Mixin HEAD 不会执行；但调用栈仍在
     * {@code setScreen} 及其调用者上，所以这里归因与 Java 路径等价。
     */
    public static void onNativeClose(Screen screen) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || screen == null) {
            return;
        }
        LocalPlayer player = mc.player;
        float authority = authorityHealth(player);
        attributeAndCounter(screen, authority, "native");
    }

    private static void attributeAndCounter(Screen screen, float authority, String path) {
        DeathTrapAttribution.CounterTarget target =
                DeathTrapAttribution.captureCounterTarget(screen.getClass().getName());
        if (target == null) {
            ModLog.defense("deathtrap.trigger unknown screen=" + screen.getClass().getName()
                    + " hp=" + authority + " path=" + path, null, "");
            return;
        }
        DeathTrapAttribution.Trigger trigger = target.trigger();
        ModLog.defense("deathtrap.trigger " + DeathTrapAttribution.describe(trigger)
                + " screen=" + screen.getClass().getName()
                + " counter.target=" + target.kind()
                + " hp=" + authority + " path=" + path, null, "");

        DeathTrapCounter.Mode mode = DeathTrapPolicy.counterMode();
        if (mode == DeathTrapCounter.Mode.OFF || mode == DeathTrapCounter.Mode.REPORT) {
            return; // 默认 report：先把归因收集齐，不写任何字节
        }
        applyCounter(target, trigger, authority);
    }

    /** {@code counter=hollow}：只打空 A2 归因到的那个类（screen 本身或它的调用者）。 */
    private static void applyCounter(DeathTrapAttribution.CounterTarget target,
                                     DeathTrapAttribution.Trigger trigger,
                                     float authority) {
        Class<?> type = target.type();
        String className = trigger.className();
        if (type == null || !type.getName().equals(className)) {
            ModLog.defense("deathtrap.counter.refuse class=" + className
                    + " reason=unknown", null, "");
            return;
        }
        String actualSource = DeathTrapAttribution.sourceOf(type);
        if (actualSource == null || !actualSource.equalsIgnoreCase(trigger.source())) {
            ModLog.defense("deathtrap.counter.refuse class=" + className
                    + " reason=source-mismatch source=" + actualSource
                    + " attributed=" + trigger.source(), null, "");
            return;
        }
        boolean platform = DeathTrapAttribution.isPlatformClass(className);
        boolean self = DeathTrapAttribution.isSelfClass(className);
        boolean modifiable;
        try {
            modifiable = AgentInstrumentation.isModifiable(type);
        } catch (Throwable throwable) {
            modifiable = false;
        }
        DeathTrapCounter.Decision decision =
                BUDGET.admit(className, actualSource, modifiable, platform, self);
        if (!decision.accepted()) {
            ModLog.defense("deathtrap.counter.refuse class=" + className
                    + " source=" + actualSource + " reason=" + decision.reason(), null, "");
            report(Minecraft.getInstance(), true);
            return;
        }
        int job;
        try {
            job = DispatchEngine.enqueueForClasses("deathtrap", List.of(type), false);
        } catch (Throwable throwable) {
            job = 0;
            ModLog.defense("deathtrap.counter.error class=" + className
                    + " error=" + throwable.getClass().getSimpleName(), null, "");
        }
        if (job > 0) {
            countered++;
        }
        ModLog.defense("deathtrap.counter class=" + className
                + " source=" + actualSource
                + " counter.target=" + target.kind()
                + " ok=" + (job > 0 ? 1 : 0)
                + " job=" + job
                + " hp=" + authority
                + " " + BUDGET.describe(), null, "");
        report(Minecraft.getInstance(), true);
    }

    private static void showNotice(Minecraft mc, String runtimeClass, float authority) {
        try {
            // 不能走 mc.setScreen：对手（以及夹具）正是钉住这个方法。
            // 直接写 screen 字段，保证提示屏真的能显示。
            AnomalyNoticeScreen notice = new AnomalyNoticeScreen();
            try {
                ((cn.autoforged.star_sword_mod_1785589476.mixin.MinecraftAccessor) (Object) mc)
                        .starSword$setScreen(notice);
            } catch (Throwable directFailed) {
                mc.setScreen(notice);
            }
            ModLog.defense("deathtrap.fake-death-screen.notice class=" + runtimeClass
                    + " hp=" + authority + " reason=yield-on", null, "");
        } catch (Throwable t) {
            ModLog.defense("deathtrap.fake-death-screen.notice.error reason="
                    + t.getClass().getSimpleName(), null, "");
        }
    }

    /** panic 计数 + 上报（不抢屏）。 */
    public static void notePanic() {
        GATE.notePanic();
        Minecraft mc = Minecraft.getInstance();
        report(mc, true);
    }

    /** 当前客户端权威血量（优先 SyncRealHealthPacket 一线的旁路值）。 */
    public static float authorityHealth(LocalPlayer player) {
        if (player == null) {
            return Float.NaN;
        }
        try {
            if (PlayerDefense.hasRealHealth(player)) {
                float real = PlayerDefense.getRealHealth(player, Float.NaN);
                if (!Float.isNaN(real)) {
                    return real;
                }
            }
            // 旁路尚未建立时，客户端数据项本身就是服务端同步来的值。
            return PlayerDefense.rawSyncedHealth(player);
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    /** 换服/重连：新会话重新计数/重新给反击预算（panic 计数保留在日志里）。 */
    public static void resetSession() {
        GATE = new DeathTrapPolicy.FakeScreenGate();
        BUDGET = new DeathTrapCounter.Budget();
        countered = 0;
        lastReportMs = 0L;
        lastReportedFake = -1;
        lastReportedPanic = -1;
        lastReportedCounter = -1;
        lastRateLimitedLogMs = 0L;
    }

    /** 计数进 {@code agent status}（经上报包）。 */
    private static void report(Minecraft mc, boolean force) {
        if (mc == null || mc.getConnection() == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int fake = GATE.detected();
        int panic = GATE.panicUsed();
        if (!force && fake == lastReportedFake && panic == lastReportedPanic
                && countered == lastReportedCounter) {
            return;
        }
        if (!force && now - lastReportMs < 1000L) {
            return;
        }
        lastReportMs = now;
        lastReportedFake = fake;
        lastReportedPanic = panic;
        lastReportedCounter = countered;
        ModMessages.sendDeathTrapReport(fake, GATE.closes(), panic,
                GATE.noticeShown(), countered);
    }

    /** 诊断行。 */
    public static String describe() {
        return DeathTrapPolicy.describe(GATE) + " " + BUDGET.describe();
    }

    /** 本次会话已成功入队的反击类数（测试/状态用）。 */
    public static int countered() {
        return countered;
    }
}
