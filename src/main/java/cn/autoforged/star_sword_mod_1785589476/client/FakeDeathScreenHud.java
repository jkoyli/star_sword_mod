package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.StarSwordMod;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * <b>P1-C HUD</b>：停用 {@code AnomalyNoticeScreen} 的 setScreen 路径，改在
 * {@code RenderGuiEvent.Post} 画 3 秒淡出提示 + 计数。
 *
 * <p>P2 的 closeall 开启时显示常驻提示；HUD 不属于 Screen，所以 closeall 不会把它关掉。
 */
@Mod.EventBusSubscriber(modid = StarSwordMod.MOD_ID, value = Dist.CLIENT)
public final class FakeDeathScreenHud {

    private static final long FADE_MS = 3000L;
    private static volatile long noticedAt;
    private static volatile String noticeText = "";
    private static volatile String closeAllText = "";

    private FakeDeathScreenHud() {
    }

    public static void note(String text) {
        noticedAt = System.currentTimeMillis();
        noticeText = text == null ? "" : text;
    }

    public static void noteCloseAll(String className) {
        closeAllText = className == null || className.isBlank() ? "" : className;
    }

    @SubscribeEvent
    public static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.font == null) {
            return;
        }
        GuiGraphics graphics = event.getGuiGraphics();
        int y = 6;
        boolean closeAll = PolicyGates.closeAll();
        if (closeAll) {
            String text = "ALL SCREENS CLOSED — 关掉 deathtrap.closeall 才能打开界面"
                    + (closeAllText.isBlank() ? "" : "  last=" + shortName(closeAllText));
            graphics.drawString(mc.font, Component.literal(text), 6, y, 0xFF5555, true);
            y += 11;
            graphics.drawString(mc.font,
                    Component.literal("closed=" + FakeDeathScreenGuard.closeAllCount()
                            + "  trap=" + TrapScreenRegistry.size()),
                    6, y, 0xFFAA55, true);
            y += 11;
        }
        long age = System.currentTimeMillis() - noticedAt;
        if (noticedAt > 0L && age <= FADE_MS && !noticeText.isBlank()) {
            int alpha = (int) (255L * (FADE_MS - age) / FADE_MS);
            int color = (Math.max(0, Math.min(255, alpha)) << 24) | 0xFFAA55;
            graphics.drawString(mc.font, Component.literal(noticeText), 6, y, color, true);
        }
        if (!closeAll && noticedAt > 0L && age > FADE_MS) {
            noticeText = "";
        }
    }

    public static void reset() {
        noticedAt = 0L;
        noticeText = "";
        closeAllText = "";
    }

    private static String shortName(String className) {
        int dot = className == null ? -1 : className.lastIndexOf('.');
        return dot < 0 ? String.valueOf(className) : className.substring(dot + 1);
    }
}
