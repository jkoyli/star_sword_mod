package cn.autoforged.star_sword_mod_1785589476.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>登录阶段死亡页自保</b>。
 *
 * <p>第三方模组常在 {@code ClientPacketListener.handleLogin} 里直接
 * {@code setScreen(new XxxDeathScreen(...))}；此时 {@code Minecraft.player} 还是 null。
 * 原版 {@code DeathScreen.init} 会读 {@code mc.player.isHardcore()}，于是必空指针
 * （r300 的 {@code YongyeDeathScreen} 就是这样崩的，纯它自己、不带我们也会崩）。
 *
 * <p>这里在 {@code Minecraft.setScreen} 的 HEAD 拦掉"玩家未就绪时的 DeathScreen"，
 * 只影响这一种非法时序，不改变任何正常死亡界面。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftSetScreenGuardMixin {

    @Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
    private void ss$guardEarlyDeathScreen(Screen screen, CallbackInfo ci) {
        if (screen instanceof DeathScreen) {
            Minecraft self = (Minecraft) (Object) this;
            if (self.player == null) {
                ci.cancel();
            }
        }
    }
}
