package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import cn.autoforged.star_sword_mod_1785589476.networking.ModMessages;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.player.LocalPlayer;

/**
 * <b>客户端保证层：假死亡屏判定</b>（名字无关）。
 *
 * <p>唯一判据：{@code mc.screen instanceof DeathScreen} <b>且</b>客户端权威血量 &gt; 0。
 * 判据里没有任何类名字符串比较；{@code instanceof DeathScreen} 天然覆盖所有子类。
 *
 * <p>真死（权威血量 ≤ 0）时<b>放行</b>，不关屏。权威血量读不到（NaN）时也不关。
 *
 * <p>限频：关闭 ≤1 次/秒；同一会话关闭 ≥3 次后改显示 {@link AnomalyNoticeScreen}，不再抢屏。
 */
public final class FakeDeathScreenGuard {

    private static volatile DeathTrapPolicy.FakeScreenGate GATE = new DeathTrapPolicy.FakeScreenGate();

    private static long lastReportMs;
    private static int lastReportedFake = -1;
    private static int lastReportedPanic = -1;

    private FakeDeathScreenGuard() {
    }

    /** 客户端 tick END 调用。 */
    public static void tick(Minecraft mc) {
        if (mc == null || !DeathTrapPolicy.enabled()) {
            return;
        }
        ClientTitleMemory.remember(mc);
        LocalPlayer player = mc.player;
        if (player == null) {
            return;
        }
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
                ModLog.defense("deathtrap.fake-death-screen class=" + runtimeClass
                        + " hp=" + authority
                        + " closes=" + GATE.closes()
                        + " detected=" + GATE.detected(), null, "");
                if (GATE.closes() >= DeathTrapPolicy.noticeAfter() && GATE.markNoticeShown()) {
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
            case RATE_LIMITED, QUIET -> {
                // 限频/已提示：不抢屏；panic 通道仍然可用。
                report(mc, false);
            }
        }
    }

    private static void showNotice(Minecraft mc, String runtimeClass, float authority) {
        try {
            // 不能走 mc.setScreen：对手（以及夹具）正是钉住这个方法。
            // 直接写 screen 字段，保证 ≥3 次后提示屏真的能显示。
            AnomalyNoticeScreen notice = new AnomalyNoticeScreen();
            try {
                ((cn.autoforged.star_sword_mod_1785589476.mixin.MinecraftAccessor) (Object) mc)
                        .starSword$setScreen(notice);
            } catch (Throwable directFailed) {
                mc.setScreen(notice);
            }
            ModLog.defense("deathtrap.fake-death-screen.notice class=" + runtimeClass
                    + " hp=" + authority + " reason=repeat", null, "");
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

    /** 换服/重连：新会话重新计数（panic 计数保留在日志里）。 */
    public static void resetSession() {
        GATE = new DeathTrapPolicy.FakeScreenGate();
        lastReportMs = 0L;
        lastReportedFake = -1;
        lastReportedPanic = -1;
    }

    /** 计数进 {@code agent status}（经上报包）。 */
    private static void report(Minecraft mc, boolean force) {
        if (mc == null || mc.getConnection() == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int fake = GATE.detected();
        int panic = GATE.panicUsed();
        if (!force && fake == lastReportedFake && panic == lastReportedPanic) {
            return;
        }
        if (!force && now - lastReportMs < 1000L) {
            return;
        }
        lastReportMs = now;
        lastReportedFake = fake;
        lastReportedPanic = panic;
        ModMessages.sendDeathTrapReport(fake, GATE.closes(), panic, GATE.noticeShown());
    }

    /** 诊断行。 */
    public static String describe() {
        return DeathTrapPolicy.describe(GATE);
    }
}
