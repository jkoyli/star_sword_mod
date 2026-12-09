package cn.autoforged.star_sword_mod_1785589476.mixin;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Set;
import java.util.UUID;

/**
 * Accessor Mixin：暴露 {@link PersistentEntitySectionManager} 的内部存储，供“移除模式”绕过
 * {@code Entity.remove} 直接摘除实体（其他模组可能拦截 {@code remove}）；防御侧的看门狗
 * （{@code hijack/ProtectedEntityWatchdog}）也用它来做“被抹除后重新挂载”。
 *
 * <p>1.20.1 的字段实名与 SRG（实证自 {@code namedToIntermediate.tsrg:90705-90706}）：
 * <ul>
 *   <li>{@code visibleEntityStorage} = {@code f_157494_}，类型 {@link EntityLookup}（按 id/UUID 索引）；</li>
 *   <li>{@code sectionStorage} = {@code f_157495_}，类型 {@link EntitySectionStorage}（按 section 索引）；</li>
 *   <li>{@code knownUuids} = {@code f_157491_}，用于去重 UUID，手动移除实体后需一并清理。</li>
 * </ul>
 *
 * <p><b>为什么这里不 @Invoker {@code addNewEntityWithoutEvent}：</b>它是 Forge 新增方法、不在
 * {@code namedToIntermediate.tsrg} 里，@Invoker 无法生成 refmap 映射，一旦运行时解析失败会让
 * <b>整个 accessor mixin</b> 掉线——那会把攻击侧的 L1/L3 一起弄坏。看门狗改成"运行时按方法名反射解析"
 * （{@code addNewEntityWithoutEvent} 在 Forge 环境名不变，另有 SRG 兜底），失败只降级这一个恢复动作。
 */
@Mixin(PersistentEntitySectionManager.class)
public interface PersistentEntitySectionManagerAccessor<T extends EntityAccess> {

    @Accessor("visibleEntityStorage")
    EntityLookup<T> starSword$getVisibleEntityStorage();

    @Accessor("sectionStorage")
    EntitySectionStorage<T> starSword$getSectionStorage();

    @Accessor("knownUuids")
    Set<UUID> starSword$getKnownUuids();
}
