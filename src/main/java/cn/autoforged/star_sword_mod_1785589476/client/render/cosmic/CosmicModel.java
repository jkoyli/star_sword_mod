package cn.autoforged.star_sword_mod_1785589476.client.render.cosmic;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.block.model.ItemTransforms;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

/**
 * 星辉剑的宇宙着色模型包装器。
 *
 * <p>1.20.1 的 {@code ItemRenderer} 在渲染时要求 {@code getOverrides()} /
 * {@code getTransforms()} 非 null。这里在烘焙期取一次快照；快照为 null 时先试原版常量，
 * 再退到原版 missing model 的实例，保证这两个方法不返回 null。
 */
public final class CosmicModel implements BakedModel {

    private final BakedModel delegate;
    private final ItemOverrides overridesSnapshot;
    private final ItemTransforms transformsSnapshot;

    public CosmicModel(BakedModel delegate) {
        this.delegate = delegate;
        this.overridesSnapshot = snapshotOverrides(delegate);
        this.transformsSnapshot = snapshotTransforms(delegate);
        if (Boolean.getBoolean("star_sword.diag.model")) {
            try {
                System.out.println("[ss-diag] wrap snapshotOverrides_null="
                        + (overridesSnapshot == null)
                        + " snapshotTransforms_null=" + (transformsSnapshot == null)
                        + " src=" + CosmicModel.class.getProtectionDomain().getCodeSource());
            } catch (Throwable ignored) {
                // 诊断本身绝不抛
            }
        }
    }

    private static ItemOverrides fallbackOverrides() {
        ItemOverrides vendor = ItemOverrides.EMPTY;
        if (vendor != null) {
            return vendor;
        }
        try {
            return net.minecraft.client.Minecraft.getInstance().getModelManager()
                    .getMissingModel().getOverrides();
        } catch (Throwable t) {
            return null;
        }
    }

    private static ItemTransforms fallbackTransforms() {
        ItemTransforms vendor = ItemTransforms.NO_TRANSFORMS;
        if (vendor != null) {
            return vendor;
        }
        try {
            return net.minecraft.client.Minecraft.getInstance().getModelManager()
                    .getMissingModel().getTransforms();
        } catch (Throwable t) {
            return null;
        }
    }

    private static ItemOverrides snapshotOverrides(BakedModel model) {
        try {
            ItemOverrides overrides = model.getOverrides();
            if (overrides != null) {
                return overrides;
            }
        } catch (Throwable ignored) {
            // 落到兜底
        }
        return fallbackOverrides();
    }

    private static ItemTransforms snapshotTransforms(BakedModel model) {
        try {
            ItemTransforms transforms = model.getTransforms();
            if (transforms != null) {
                return transforms;
            }
        } catch (Throwable ignored) {
            // 落到兜底
        }
        return fallbackTransforms();
    }

    @Override
    public List<RenderType> getRenderTypes(net.minecraft.world.item.ItemStack stack, boolean fabulous) {
        RenderType cosmic = CosmicRenderTypes.get();
        if (cosmic == null) {
            List<RenderType> delegated = delegate.getRenderTypes(stack, fabulous);
            return delegated != null ? delegated : List.of();
        }
        List<RenderType> list = new ArrayList<>(1);
        list.add(cosmic);
        return list;
    }

    @Override
    public List<BakedQuad> getQuads(BlockState state, Direction side, RandomSource rand) {
        List<BakedQuad> quads = delegate.getQuads(state, side, rand);
        return quads != null ? quads : List.of();
    }

    @Override
    public boolean useAmbientOcclusion() {
        return delegate.useAmbientOcclusion();
    }

    @Override
    public boolean isGui3d() {
        return delegate.isGui3d();
    }

    @Override
    public boolean usesBlockLight() {
        return delegate.usesBlockLight();
    }

    @Override
    public boolean isCustomRenderer() {
        return delegate.isCustomRenderer();
    }

    @SuppressWarnings("deprecation")
    @Override
    public TextureAtlasSprite getParticleIcon() {
        TextureAtlasSprite sprite = delegate.getParticleIcon();
        if (sprite != null) {
            return sprite;
        }
        return net.minecraft.client.Minecraft.getInstance().getModelManager()
                .getMissingModel().getParticleIcon();
    }

    @SuppressWarnings("deprecation")
    @Override
    public ItemTransforms getTransforms() {
        return transformsSnapshot;
    }

    @Override
    public ItemOverrides getOverrides() {
        return overridesSnapshot;
    }
}
