package cn.autoforged.star_sword_mod_1785589476.mixin;

import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * <b>空 ItemOverrides 兜底</b>（同时是诊断点）。
 *
 * <p>1.20.1 的 {@code ItemRenderer.getModel} 会直接
 * {@code model.getOverrides().resolve(...)}；而 {@code BakedModel.getOverrides()} 的契约是
 * 返回非 null（默认 {@code ItemOverrides.EMPTY}）。只要链路上有任何一层包装器返回 null
 * （例如第三方为了描边重画而换上的自定义 {@code BakedModel}），这里就是必崩的 NPE。
 *
 * <p>本 Mixin 把这次调用换成"null → EMPTY"，并把真实的模型类名打出来：
 * 既让玩家不再崩，也保留"到底是谁返回了 null"的证据。
 *
 * <p>只在 {@code -Dstar_sword.diag.model=true} 时打印类名；兜底本身始终生效。
 */
@Mixin(ItemRenderer.class)
public abstract class ItemRendererOverridesGuardMixin {

    @Redirect(
            method = "getModel",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/resources/model/BakedModel;getOverrides()"
                            + "Lnet/minecraft/client/renderer/block/model/ItemOverrides;"))
    private ItemOverrides starSword$guardOverrides(BakedModel model) {
        ItemOverrides overrides = model.getOverrides();
        if (overrides != null) {
            return overrides;
        }
        try {
            if (Boolean.getBoolean("star_sword.diag.model")) {
                System.out.println("[ss-diag] NULL-overrides model=" + model.getClass().getName());
                new Throwable("[ss-diag] null-overrides stack").printStackTrace(System.out);
            }
        } catch (Throwable ignored) {
            // 诊断本身绝不抛
        }
        return ItemOverrides.EMPTY;
    }
}
