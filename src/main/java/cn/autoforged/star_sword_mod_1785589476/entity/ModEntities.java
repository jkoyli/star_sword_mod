package cn.autoforged.star_sword_mod_1785589476.entity;

import cn.autoforged.star_sword_mod_1785589476.StarSwordMod;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

/**
 * 实体注册。目前只有星辉投射物 {@code star_bolt}。
 *
 * <p>必须在模组构造期注册到 {@code ForgeRegistries.ENTITY_TYPES}，晚一步客户端就找不到它。
 */
public final class ModEntities {

    public static final DeferredRegister<EntityType<?>> ENTITIES =
            DeferredRegister.create(ForgeRegistries.ENTITY_TYPES, StarSwordMod.MOD_ID);

    /**
     * 星辉投射物。
     *
     * <p>碰撞箱只有 0.2 格（够小，不会贴着墙就误爆），并且客户端不画它、没有影子、不撒粒子。
     *
     * <p>{@code updateInterval(1)}：速度 8 格/tick，拉长同步间隔会让命中点漂移好几格。
     * {@code clientTrackingRange(10)}：飞得快，但每条只活几十 tick，没必要广播太远。
     */
    public static final RegistryObject<EntityType<StarBoltProjectile>> STAR_BOLT =
            ENTITIES.register("star_bolt",
                    () -> EntityType.Builder.<StarBoltProjectile>of(StarBoltProjectile::new, MobCategory.MISC)
                            .sized(0.2F, 0.2F)
                            .clientTrackingRange(10)
                            .updateInterval(1)
                            .build(StarSwordMod.MOD_ID + ":star_bolt"));

    private ModEntities() {
    }

    public static void register(IEventBus modEventBus) {
        ENTITIES.register(modEventBus);
    }
}
