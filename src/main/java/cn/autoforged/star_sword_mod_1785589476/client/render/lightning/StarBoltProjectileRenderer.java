package cn.autoforged.star_sword_mod_1785589476.client.render.lightning;

import cn.autoforged.star_sword_mod_1785589476.entity.StarBoltProjectile;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.ResourceLocation;

/**
 * 投射物的渲染器：<b>什么都不画</b>，并且关掉影子。
 *
 * <p>需求是"透明或足够小"，这里两者都做满：渲染器空实现（不提交任何顶点）+ {@code shadowRadius = 0}
 * （{@code EntityRenderDispatcher} 只在 {@code shadowRadius > 0 && !entity.isInvisible()} 时画影子）
 * + 实体本身 {@code setInvisible(true)} + 碰撞箱 0.2 格 + 不撒任何粒子。
 * 所以它在游戏里既看不见、也没有影子，只在服务端参与碰撞与引爆判定。
 *
 * <p>之所以还注册一个渲染器：实体类型没有渲染器时，{@code EntityRenderDispatcher} 的行为取决于
 * 其它模组/版本（可能空指针），注册一个明确的"空渲染器 + 零影子"比依赖默认行为安全。
 */
public class StarBoltProjectileRenderer extends EntityRenderer<StarBoltProjectile> {

    public StarBoltProjectileRenderer(EntityRendererProvider.Context context) {
        super(context);
        // 双保险：即使别的模组把实体改成可见，也不会有影子
        this.shadowRadius = 0.0F;
        this.shadowStrength = 0.0F;
    }

    @Override
    public void render(StarBoltProjectile entity, float entityYaw, float partialTicks, PoseStack poseStack,
                       MultiBufferSource buffer, int packedLight) {
        // 刻意不画
    }

    @Override
    public ResourceLocation getTextureLocation(StarBoltProjectile entity) {
        // 不采样贴图，返回一个一定存在的图集位置即可
        return TextureAtlas.LOCATION_BLOCKS;
    }
}
