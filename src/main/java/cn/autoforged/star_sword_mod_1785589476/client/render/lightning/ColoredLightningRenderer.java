package cn.autoforged.star_sword_mod_1785589476.client.render.lightning;

import cn.autoforged.star_sword_mod_1785589476.helper.LightningKind;
import cn.autoforged.star_sword_mod_1785589476.helper.LightningPalette;
import cn.autoforged.star_sword_mod_1785589476.helper.LightningTint;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.logging.LogUtils;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.LightningBoltRenderer;
import net.minecraft.world.entity.LightningBolt;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 彩色闪电渲染器：几何完全沿用 {@link LightningBoltRenderer}，只给**本模组生成的**闪电换顶点色，
 * 并按触发方式取不同色系。
 *
 * <p><b>为什么没有别的接管点</b>：Forge 1.20.1 没有"闪电渲染前"事件，能改顶点色的位置只有渲染器自身。
 * 而渲染器是按 {@code EntityType} 全局挂的，所以这里接管之后**必须自己把非本模组的闪电原样放行**——
 * 否则自然雷暴也会变色。
 *
 * <p><b>归属与类型怎么判定</b>：服务端生成闪电时把实体 id 与 {@link LightningKind} 一起广播
 * （{@code LightningTintPacket}），客户端缓存进 {@link LightningTint}。没被标记的闪电直接走
 * {@code super.render(...)} 且缓冲不包装，输出与不装本模组**逐字节一致**。
 *
 * <p>这是纯客户端装饰：不改实体数据、不影响服务端落雷判定与伤害。客户端没装本模组时
 * 闪电仍是原版灰白，两端不会因此不同步。
 */
public class ColoredLightningRenderer extends LightningBoltRenderer {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 只打一次"已着色"日志，否则一次范围清场就能把 latest.log 刷满。 */
    private static final AtomicBoolean ANY_LOGGED = new AtomicBoolean(false);

    public ColoredLightningRenderer(EntityRendererProvider.Context context) {
        super(context);
    }

    @Override
    public void render(LightningBolt bolt, float entityYaw, float partialTicks, PoseStack poseStack,
                       MultiBufferSource buffer, int packedLight) {
        // 两道门：功能总开关 / 这道闪电是不是本模组生成的（以及是哪一类）。
        LightningKind kind = LightningPalette.ENABLED ? LightningTint.kindOf(bolt.getId()) : null;
        if (kind == null) {
            super.render(bolt, entityYaw, partialTicks, poseStack, buffer, packedLight);
            return;
        }
        logOnce(kind);
        LightningPalette.Style style = LightningPalette.styleOf(kind);
        // UUID 只提供"同类闪电内部的个体差异"，最终色相会被压进该类型的色带（style.baseHue）。
        float baseHue = style.baseHue(LightningPalette.baseHue(bolt.getUUID()));
        float drift = LightningPalette.drift(bolt.level().getGameTime() + partialTicks);
        super.render(bolt, entityYaw, partialTicks, poseStack,
                new LightningTintBufferSource(buffer, baseHue, drift, style), packedLight);
    }

    private static void logOnce(LightningKind kind) {
        if (!ANY_LOGGED.compareAndSet(false, true)) {
            return;
        }
        LOGGER.info("[star_sword] 本模组闪电已着色（首次类型={} 色带锚点={} 抖动={} 跨度系数={}）",
                kind, kind.hueOffset, kind.hueJitter, kind.spanFactor);
    }
}
