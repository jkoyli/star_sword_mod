package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.client.PanicKey;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>P1-C panic 第一入口</b>：{@code KeyboardHandler.keyPress} HEAD，priority 2000。
 *
 * <p>为什么 priority 高于对手的 -2000：Mixin 的 HEAD 注入按 priority 从高到低执行，
 * 我们在对手改写/吞键之前先看到组合键；命中后 hardClose（直接写 screen 字段）并消费。
 * {@code ScreenKeyMixin} 仍保留为第二兜底。
 */
@Mixin(value = KeyboardHandler.class, priority = 2000)
public abstract class KeyboardHandlerKeyMixin {

    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void starSword$panicAtKeyboard(long window, int key, int scancode, int action,
                                           int modifiers, CallbackInfo ci) {
        if (action != org.lwjgl.glfw.GLFW.GLFW_PRESS) {
            return;
        }
        cn.autoforged.star_sword_mod_1785589476.client.HotkeyCheckpoints.mark(
                cn.autoforged.star_sword_mod_1785589476.client.HotkeyCheckpoints.PROC);
        Minecraft mc = Minecraft.getInstance();
        if (PanicKey.onRawKeyPressed(mc, key, scancode, modifiers)) {
            ci.cancel();
        }
    }
}
