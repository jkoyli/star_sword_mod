package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.client.ClientTitleMemory;
import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 记录游戏启动时的原始窗口标题（1.20.1 的 {@link Window} 没有 getter）。
 *
 * <p>只捕获第一次 {@code setTitle}：那是原版启动标题；之后对手 engage 改标题时
 * {@link ClientTitleMemory} 已经记住原值，不会再覆盖。
 */
@Mixin(Window.class)
public abstract class WindowTitleMixin {

    @Inject(method = "setTitle", at = @At("HEAD"))
    private void starSword$captureTitle(String title, CallbackInfo ci) {
        ClientTitleMemory.capture(title);
    }
}
