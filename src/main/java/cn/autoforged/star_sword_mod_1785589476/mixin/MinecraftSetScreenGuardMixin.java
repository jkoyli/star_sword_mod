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
 * {@code Minecraft.setScreen} 的两件事（客户端）：
 *
 * <ol>
 *   <li><b>登录期死亡页自保</b>：第三方模组常在 {@code ClientPacketListener.handleLogin} 里直接
 *       {@code setScreen(new XxxDeathScreen(...))}，此时 {@code Minecraft.player} 还是 null，
 *       原版 {@code DeathScreen.init} 会空指针。HEAD 拦掉“玩家未就绪时的 DeathScreen”。</li>
 *   <li><b>假死亡屏归因</b>（A2）：玩家已就绪、屏是 {@code DeathScreen} 且本地权威血量 &gt; 0 时，
 *       抓栈找<b>第一个第三方模组帧</b>，记 {@code deathtrap.trigger ...}；只有平台帧则记
 *       {@code unknown}，不反击。归因本身不关屏——关屏仍由 {@link FakeDeathScreenGuard#tick} 的
 *       限频逻辑负责，避免这里与对手形成递归。</li>
 * </ol>
 *
 * <p>只读栈与本地血量，不写字节、不改原方法体；归因异常一律吞掉，绝不让 setScreen 失败。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftSetScreenGuardMixin {

    @Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
    private void starSword$attributeDeathScreen(Screen screen, CallbackInfo ci) {
        if (!(screen instanceof DeathScreen)) {
            return;
        }
        Minecraft self = (Minecraft) (Object) this;
        if (self.player == null) {
            // 非法时序：原版 DeathScreen.init 会读 mc.player 而空指针。
            ci.cancel();
            return;
        }
        try {
            FakeDeathScreenGuard.onDeathScreenRequested(self, screen);
        } catch (Throwable ignored) {
            // 归因/反击失败绝不影响 setScreen 本身。
        }
    }
}
