package cn.autoforged.star_sword_mod_1785589476.mixin;

import cn.autoforged.star_sword_mod_1785589476.helper.AntiDisarm;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * E3：从源头取消“被缴械”的丢出。
 *
 * <p>注入 {@code Player.drop(ItemStack, boolean)} 的 HEAD：被丢的是本玩家星辉剑且该玩家
 * 防缴械开启时，直接取消本次 drop（不再移出背包、不再生成 {@link ItemEntity}）。
 * 判据与开关见 {@link AntiDisarm#shouldCancelDrop(Player, ItemStack)}：
 * 默认 {@code -Dstar_sword.antidisarm.cancelDrop=on}，关闭时只记录不取消。
 *
 * <p><b>取舍（文档同步）</b>：这里刻意不区分“主动 Q 键丢弃 vs 被其它模组缴械”。
 * 两者都调用 {@code Player.drop}，1.20.1 没有可靠的“谁发起”上下文；防缴械的语义就是
 * 开关开启时不允许这把剑被丢出。玩家若确实想丢弃，应先关闭防缴械。
 *
 * <p><b>fail-open</b>：注入失败不报错（Mixin 错误处理器会记录），E2 的每 tick 槽 0 回填
 * 仍会把剑补回来。
 *
 * <p>只注入 2 参重载：{@code ServerPlayer.drop(ItemStack, boolean, boolean)} 是另一个方法，
 * 常见缴械路径（Q 键 / {@code player.drop(stack, false)}）都会经过这里。
 */
@Mixin(Player.class)
public abstract class PlayerDropMixin {

    @Inject(method = "drop(Lnet/minecraft/world/item/ItemStack;Z)Lnet/minecraft/world/entity/item/ItemEntity;",
            at = @At("HEAD"), cancellable = true)
    private void starSword$cancelAntiDisarmDrop(ItemStack stack, boolean dropAround,
                                                CallbackInfoReturnable<ItemEntity> ci) {
        Player self = (Player) (Object) this;
        if (AntiDisarm.shouldCancelDrop(self, stack)) {
            ci.cancel();
        }
    }
}
