package cn.autoforged.star_sword_mod_1785589476.client.render.lightning;

import com.mojang.logging.LogUtils;
import cn.autoforged.star_sword_mod_1785589476.StarSwordMod;
import cn.autoforged.star_sword_mod_1785589476.entity.ModEntities;
import cn.autoforged.star_sword_mod_1785589476.helper.LightningPalette;
import net.minecraft.world.entity.EntityType;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

/**
 * 把 {@code EntityType.LIGHTNING_BOLT} 的渲染器换成 {@link ColoredLightningRenderer}。
 *
 * <p>用 Forge 的官方注册事件而不是 mixin：渲染器表就是一张
 * {@code Map<EntityType<?>, EntityRendererProvider<?>>}，后注册的覆盖先注册的。这样
 * "接管是否生效"不再依赖字节码注入，而是启动期一次确定的 {@code put}——对本模组这种
 * "mixin 允许失败（{@code required: false}）"的工程来说，少一个会静默失效的注入点。
 *
 * <p><b>接管 ≠ 全部着色</b>：换渲染器只是拿到了"顶点色可以改"的位置。真正上色还要
 * {@code LightningTint} 里有本模组服务端写的实体 id 标记，否则渲染结果与原版一致。
 *
 * <p><b>失败即回退</b>：任何异常只记一条 ERROR，原版渲染器保持不动，闪电退回灰白而不是崩在启动阶段。
 *
 * <p>总开关 {@code -Dstar_sword.fx.lightning=false}：<b>只</b>跳过闪电渲染器。
 * 投射物的空渲染器**必须无条件注册**——它不是装饰，缺了它那条实体就没有渲染器可用。
 */
@Mod.EventBusSubscriber(modid = StarSwordMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class LightningFx {

    private static final Logger LOGGER = LogUtils.getLogger();

    private LightningFx() {
    }

    @SubscribeEvent
    public static void onRegisterRenderers(EntityRenderersEvent.RegisterRenderers event) {
        // 投射物本身没有可见渲染（只有拖尾），但仍要注册一个明确的空渲染器，
        // 避免"实体类型没有渲染器"时的默认行为差异。这一条与配色开关无关，必须永远注册。
        try {
            event.registerEntityRenderer(ModEntities.STAR_BOLT.get(), StarBoltProjectileRenderer::new);
        } catch (Throwable throwable) {
            LOGGER.error("[star_sword] 投射物渲染器注册失败（投射物仍可用，只是没有空渲染器兜底）", throwable);
        }

        if (!LightningPalette.ENABLED) {
            LOGGER.info("[star_sword] 彩色闪电已关闭（-Dstar_sword.fx.lightning=false），沿用原版渲染");
            return;
        }
        try {
            event.registerEntityRenderer(EntityType.LIGHTNING_BOLT, ColoredLightningRenderer::new);
            // 启动期就能看到的一行：证明渲染器确实换掉了。真正上色还要等本模组的落雷。
            LOGGER.info("[star_sword] 闪电渲染器已接管（只给本模组生成的闪电上色，自然雷暴保持原版）");
        } catch (Throwable throwable) {
            // 注册阶段抛异常会被 Forge 当成致命错误；这里必须兜住，让游戏正常起来。
            LOGGER.error("[star_sword] 彩色闪电注册失败，已回退原版渲染", throwable);
        }
    }
}
