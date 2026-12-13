package cn.autoforged.star_sword_mod_1785589476.mixin;

import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * <b>临时诊断 Mixin（不进发布）</b>。
 *
 * <p>为什么必须在 HEAD 而不是 RETURN：目标崩溃是
 * {@code ItemRenderer.m_174264_} <b>内部</b>调用 {@code model.getOverrides()} 时抛 NPE，
 * 方法根本没走到 RETURN，RETURN 注入永远不会执行。
 *
 * <p>HEAD 记录"这次渲染的是哪个物品"，按物品变化限频打印；崩溃前最后一条就是崩溃物品。
 * 只在 {@code -Dstar_sword.diag.model=true} 时输出。
 */
@Mixin(ItemRenderer.class)
public abstract class ItemModelDiagMixin {

    private static final long DIAG_INTERVAL_MS = 2000L;
    private static long ss$lastDiagMs;
    private static String ss$lastKey = "";

    @Inject(method = "getModel", at = @At("HEAD"))
    private void starSword$diagHead(ItemStack stack, Level level, LivingEntity entity, int seed,
                             CallbackInfoReturnable<BakedModel> cir) {
        if (!Boolean.getBoolean("star_sword.diag.model")) {
            return;
        }
        try {
            String item = stack == null ? "<null-stack>"
                    : String.valueOf(net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.getItem()));
            long now = System.currentTimeMillis();
            if (item.equals(ss$lastKey) && now - ss$lastDiagMs < DIAG_INTERVAL_MS) {
                return;
            }
            ss$lastKey = item;
            ss$lastDiagMs = now;
            System.out.println("[ss-diag] getModel item=" + item
                    + " count=" + (stack == null ? -1 : stack.getCount())
                    + " entity=" + (entity == null ? "<null>" : entity.getClass().getSimpleName())
                    + " t=" + now);
        } catch (Throwable ignored) {
            // 诊断本身绝不抛
        }
    }

    @Inject(method = "getModel", at = @At("RETURN"))
    private void starSword$diagReturn(ItemStack stack, Level level, LivingEntity entity, int seed,
                               CallbackInfoReturnable<BakedModel> cir) {
        if (!Boolean.getBoolean("star_sword.diag.model")) {
            return;
        }
        try {
            BakedModel model = cir.getReturnValue();
            String item = stack == null ? "<null>"
                    : String.valueOf(net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.getItem()));
            if (model == null) {
                System.out.println("[ss-diag] getModel returned NULL model for " + item);
                return;
            }
            ItemOverrides overrides = model.getOverrides();
            if (overrides == null) {
                System.out.println("[ss-diag] getModel NULL-overrides item=" + item
                        + " model=" + model.getClass().getName());
            }
        } catch (Throwable ignored) {
            // 诊断本身绝不抛
        }
    }
}
