package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.client.PanicKey;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * <b>panic 通道：注入 vanilla {@code Screen.keyPressed} HEAD</b>（仅客户端）。
 *
 * <p>为什么是 vanilla 的 {@code Screen}：所有页面（包括伪装成死亡页的自定义子类）都继承它；
 * 对手即使吞掉自己的按键处理，只要它没有彻底替换 {@code Screen.keyPressed}，组合键就能到达这里。
 * 本 mixin 只调用我方 {@link PanicKey}，不读、不引用任何对手类。
 *
 * <p><b>返回值语义（1.20.1 {@code Screen#keyPressed} 返回 boolean）</b>：
 * <ul>
 *   <li>{@code true} = <b>已消费</b>：panic 已执行，原页面不再处理这次按键（{@code cir.setReturnValue(true)}）；</li>
 *   <li>{@code false} = <b>放行</b>：不是 panic 组合键（或未命中），原页面照常处理
 *       （不调用 {@code setReturnValue}，Mixin 保留原方法返回值路径）。</li>
 * </ul>
 *
 * <p>刻意保持「HEAD + 条件消费」的最小语义：不用 {@code @Redirect}/{@code @Overwrite}，
 * 不改原方法体，只在命中组合键时提前返回 {@code true}。
 */
@Mixin(Screen.class)
public abstract class ScreenKeyMixin {

    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void starSword$panicKey(int keyCode, int scanCode, int modifiers,
                                    CallbackInfoReturnable<Boolean> cir) {
        Minecraft mc = Minecraft.getInstance();
        if (PanicKey.onScreenKeyPressed(mc, keyCode, scanCode, modifiers)) {
            // 命中 panic：true = 已消费，原页面不再看到这次按键。
            cir.setReturnValue(Boolean.TRUE);
        }
        // 未命中：不写返回值 = 放行，原页面按自己的逻辑处理（E 开背包等正常输入不受影响）。
    }
}
