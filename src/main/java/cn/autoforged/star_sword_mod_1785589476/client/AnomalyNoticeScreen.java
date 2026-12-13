package cn.autoforged.star_sword_mod_1785589476.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * 同一会话假死亡屏出现 ≥3 次后，改为显示的<b>我方自有普通屏</b>。
 *
 * <p>只提示"检测到异常状态，已阻断本次弹屏"，并提供一个关闭按钮；不再与对方抢屏。
 * 页面本身只依赖 vanilla GUI 类与我方 {@link ClientScreenBypass}。
 */
public final class AnomalyNoticeScreen extends Screen {

    private static final Component TITLE = Component.literal("星辉剑 · 异常状态已阻断");
    private static final Component BODY = Component.literal("检测到异常状态，已阻断本次弹屏。");
    private static final Component HINT = Component.literal("点击关闭，或按 panic 组合键解封。");
    private static final Component BUTTON = Component.literal("关闭");

    public AnomalyNoticeScreen() {
        super(TITLE);
    }

    @Override
    protected void init() {
        int buttonWidth = 120;
        addRenderableWidget(Button.builder(BUTTON, button -> close())
                .bounds(this.width / 2 - buttonWidth / 2, this.height / 2 + 28, buttonWidth, 20)
                .build());
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);
        int centerX = this.width / 2;
        int centerY = this.height / 2;
        graphics.drawCenteredString(this.font, TITLE, centerX, centerY - 36, 0xFFFFFF);
        graphics.drawCenteredString(this.font, BODY, centerX, centerY - 12, 0xE0E0E0);
        graphics.drawCenteredString(this.font, HINT, centerX, centerY + 6, 0xA0A0A0);
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void close() {
        ClientScreenBypass.hardClose(Minecraft.getInstance(), true);
    }
}
