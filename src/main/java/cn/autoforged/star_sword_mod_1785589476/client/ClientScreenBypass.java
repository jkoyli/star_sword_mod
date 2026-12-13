package cn.autoforged.star_sword_mod_1785589476.client;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.mixin.MinecraftAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/**
 * 不经过 {@code Minecraft.setScreen} 的硬关屏（panic 与假死亡屏共用）。
 *
 * <p>顺序固定：先直接写 {@code Minecraft.screen = null}，再调旧屏 {@code removed()}，
 * 再 {@code grabMouse()}，最后恢复窗口标题。之所以不能先 {@code setScreen(null)}：对手可能把
 * {@code setScreen} 的方法头钉住，会把任何换屏改回人质页。
 */
public final class ClientScreenBypass {

    private ClientScreenBypass() {
    }

    /** 当前 {@code Minecraft.screen}（字段直读，不经过 setScreen）。 */
    public static Screen current(Minecraft mc) {
        if (mc == null) {
            return null;
        }
        try {
            return ((MinecraftAccessor) (Object) mc).starSword$getScreen();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 直接清空 screen 字段并做收尾。
     *
     * @return 被关闭的旧屏（可能为 null）
     */
    public static Screen hardClose(Minecraft mc, boolean restoreTitle) {
        if (mc == null) {
            return null;
        }
        Screen old = current(mc);
        try {
            ((MinecraftAccessor) (Object) mc).starSword$setScreen(null);
        } catch (Throwable t) {
            ModLog.defense("deathtrap.close.error stage=field reason=" + t.getClass().getSimpleName(),
                    null, "");
            return null;
        }
        if (old != null) {
            try {
                old.removed();
            } catch (Throwable ignored) {
                // 旧屏自己的移除逻辑失败不影响解封
            }
        }
        try {
            mc.mouseHandler.grabMouse();
        } catch (Throwable ignored) {
            // 输入抓取失败不阻塞解封
        }
        if (restoreTitle) {
            ClientTitleMemory.restore(mc);
        }
        return old;
    }
}
