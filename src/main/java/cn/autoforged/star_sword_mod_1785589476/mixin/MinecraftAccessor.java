package cn.autoforged.star_sword_mod_1785589476.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * {@code Minecraft.screen} 字段访问器（仅客户端）。
 *
 * <p>panic 通道的硬要求：<b>不经过</b> {@code Minecraft.setScreen} 关屏——对手可能把
 * {@code setScreen} 的方法头钉住。这里用 Mixin {@code @Accessor}（编译期生成、运行期经 refmap
 * 重映射）直接读写字段，等价于反射/Unsafe，但不依赖字段名字符串。
 */
@Mixin(Minecraft.class)
public interface MinecraftAccessor {

    @Accessor("screen")
    Screen starSword$getScreen();

    @Accessor("screen")
    void starSword$setScreen(Screen screen);
}
