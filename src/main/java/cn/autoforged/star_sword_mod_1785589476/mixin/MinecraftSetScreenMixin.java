package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.client.FakeDeathScreenGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>P1-B 入口拦</b>：{@code Minecraft.setScreen(Screen)} HEAD。
 *
 * <ul>
 *   <li>trap 集合命中 ⇒ {@code ci.cancel()}，记 {@code deathtrap.block}（每 tick ≤1 条日志）；</li>
 *   <li>{@code deathtrap.closeall=on} ⇒ 任何非空 screen 都拒绝，tick 再兜底清字段；</li>
 *   <li>登录期 {@code player == null} 的 DeathScreen 仍拒绝（原版 init 会空指针）；</li>
 *   <li>未命中不写返回值 = 完全放行，背包/暂停/聊天/标题零误伤。</li>
 * </ul>
 *
 * <p>本 mixin 只做入口判定，不做反击；真正的关屏在 {@link FakeDeathScreenGuard#tick}。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftSetScreenMixin {

    @Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
    private void starSword$trapScreenGate(Screen screen, CallbackInfo ci) {
        Minecraft self = (Minecraft) (Object) this;
        int tick = FakeDeathScreenGuard.clientTick(self);
        if (FakeDeathScreenGuard.shouldBlockSet(self, screen, tick)) {
            ci.cancel();
            return;
        }
        if (!(screen instanceof DeathScreen)) {
            return;
        }
        try {
            FakeDeathScreenGuard.onDeathScreenRequested(self, screen);
        } catch (Throwable ignored) {
            // 归因/反击失败绝不影响 setScreen 本身。
        }
    }
}
