package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.mixin.PersistentEntitySectionManagerAccessor;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTickList;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.UUID;

/**
 * 移除模式的实体摘除实现：绕过 {@code Entity.remove(RemovalReason)} 直接操作实体存储。
 *
 * <p>其他模组（以及本模组自己的 {@code EntityMixin}）可能拦截 {@code Entity.remove(KILLED)}，
 * 这里改为手工完成原版 {@code PersistentEntitySectionManager.Callback.onRemove} 的清理工作：
 * <ol>
 *   <li>{@code EntityLookup.remove(entity)}（byUuid + byId）；</li>
 *   <li>{@code EntitySection.remove(entity)}（所属 section）；</li>
 *   <li>{@code EntityTickList.remove(entity)}（活跃 tick 列表，防止摘除后仍被 tick）；</li>
 *   <li>直写 {@code removalReason = KILLED}（不调 {@code setRemoved}，避免触发 onRemove 回调被拦截）；</li>
 *   <li>断开 levelCallback 并清理 {@code knownUuids}；</li>
 *   <li>补发 {@code ClientboundRemoveEntitiesPacket}，否则客户端会留下幽灵实体。</li>
 * </ol>
 *
 * <p>玩家不适用（走 PlayerList + ServerGamePacketListenerImpl，直接摘 EntityLookup 会导致
 * 玩家列表与实体不一致），对玩家回退到正常的 {@code remove(KILLED)}。
 *
 * <h2>为什么必须连 EntitySection 一起摘（"假移除"教训）</h2>
 * <p>1.20.1 的实体同时存在五层里：L1 {@code EntityLookup}（byId/byUuid）、L2 {@code EntityTickList}、
 * L3 {@code EntitySection → ClassInstanceMultiMap}（allInstances + byClass）、L4 实体管理器的待处理队列、
 * L5 区块存档 Entities NBT。只摘 L1+L2 会得到"命令看不见、不再 tick，但 section 里还在"的
 * <b>假移除</b>：区块卸载再加载时 L3 数据会重建出实体（实测：每次攻击位置留下静止的立方兽）。
 * 真正的删除必须走 {@code EntitySection.remove(entity)}（它同时维护 allInstances 与 byClass），
 * 这样 L5 保存时才会真正不再写入。
 */
public final class EntityRemover {

    private static volatile Field entityManagerField;
    private static volatile boolean entityManagerResolved;
    private static volatile Field entityTickListField;
    private static volatile boolean entityTickListResolved;
    private static volatile Field removalReasonField;
    private static volatile boolean removalReasonResolved;

    private EntityRemover() {
    }

    /** hardRemove：绕开 {@code remove()}，调存储对象的方法（{@link RemoveDepth#HARD}）。 */
    public static void hardRemove(LivingEntity entity, ServerLevel level) {
        if (!prepare(entity, level, RemoveDepth.HARD)) {
            return;
        }
        removeFromStorage(entity, level);
        finish(entity, level, RemoveDepth.HARD);
    }

    /**
     * 直接清列表（{@link RemoveDepth#LIST}）：<b>不调任何 remove 方法</b>，直接操作实体存储内部的
     * 三组通用集合 —— {@code EntityLookup.byId/byUuid}、section 内 {@code ClassInstanceMultiMap.all/byClass}、
     * {@code EntityTickList.active/passive}。
     *
     * <p>这是唯一能突破"存储对象的方法也被拦"的实现（例如 omni 那套）的档位。匹配规则见
     * {@link StorageListSweeper}：按"值就是目标实体"身份匹配，不依赖字段名。
     *
     * <p>风险：在服务端主线程 tick 过程中改这些集合可能触发并发问题；跳过 {@code remove()} 意味着
     * Forge 的 {@code invalidateCaps}、区块实体计数回收都不会执行。
     */
    public static void clearFromLists(LivingEntity entity, ServerLevel level) {
        if (!prepare(entity, level, RemoveDepth.LIST)) {
            return;
        }
        sweepLists(entity, level);
        finish(entity, level, RemoveDepth.LIST);
    }

    /**
     * 两条路径共用的前置：校验、玩家回退、主动掉落。
     *
     * @return {@code false} 表示不用继续（被拒 / 已按玩家回退处理完）
     */
    private static boolean prepare(LivingEntity entity, ServerLevel level, RemoveDepth depth) {
        if (entity == null || level == null || entity.level().isClientSide) {
            ModLog.attack("EntityRemover 被拒：null/客户端侧", null, entity,
                    "档位=" + depth.label()
                            + " entity=" + (entity == null ? "null" : "非null")
                            + " level=" + (level == null ? "null" : "非null")
                            + " clientSide=" + (entity != null && entity.level().isClientSide));
            return false;
        }
        if (entity instanceof Player) {
            // 玩家走 PlayerList + ServerGamePacketListenerImpl：直接摘 EntityLookup 会让玩家列表与实体不一致。
            ModLog.attack("EntityRemover[层=玩家回退] 对玩家改用 remove(KILLED)", null, entity,
                    "档位=" + depth.label());
            entity.remove(Entity.RemovalReason.KILLED);
            return false;
        }
        // 先主动掉落（与正常路径共用 LOOT_DROPPED 单次保证），再摘除。
        LootHelper.dropDeathLoot(entity, ModConstants.createStarSwordAbsoluteDamageSource(level, null));
        // 补上 remove() 会做、而"手工摘除"不会做的收尾（见方法注释）。
        finishHooks(entity, depth);
        return true;
    }

    /**
     * 补齐 {@code Entity.remove()} 的收尾副作用 —— HARD / LIST 两档都不调它，因此以下三件事
     * 必须手工补（否则会出现"乘客骑着一个已被摘掉的实体"、"capability 不失效"）：
     *
     * <ol>
     *   <li>{@code stopRiding()}：目标自己正骑着东西时，把自己从载具的乘客表里摘掉；</li>
     *   <li>{@code getPassengers().forEach(stopRiding)}：<b>把乘客放下</b>。打掉船/矿车/马时
     *       不执行这句，上面的玩家或怪会继续"骑"一个已不在世界里的实体；</li>
     *   <li>{@code invalidateCaps()}：Forge 能力失效通知。不执行则其它模组缓存的
     *       {@code IItemHandler} 等仍可用，并把该实体钉在内存里。</li>
     * </ol>
     *
     * <p>由 {@link AttackOptions#removeFinishHooks()} 控制（默认开）；{@code VANILLA} 档走完整
     * {@code remove()}，本来就有这三步，无需补齐。
     */
    private static void finishHooks(Entity entity, RemoveDepth depth) {
        if (!AttackOptions.removeFinishHooks()) {
            ModLog.attack("EntityRemover.finishHooks 跳过：收尾补齐开关关闭", null, entity,
                    "档位=" + depth.label());
            return;
        }
        try {
            entity.stopRiding();
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.finishHooks stopRiding 抛异常", null, entity, "异常=" + t);
        }
        try {
            for (Entity passenger : entity.getPassengers()) {
                passenger.stopRiding();
            }
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.finishHooks 放下乘客抛异常（乘客可能仍骑在被摘除的实体上）",
                    null, entity, "异常=" + t);
        }
        try {
            entity.invalidateCaps();
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.finishHooks invalidateCaps 抛异常（能力不会失效）", null, entity,
                    "异常=" + t);
        }
    }

    /** 两条路径共用的收尾：通知客户端移除 + 统一日志。 */
    private static void finish(LivingEntity entity, ServerLevel level, RemoveDepth depth) {
        // 通知客户端移除；否则客户端会保留一个幽灵实体。
        try {
            level.getChunkSource().broadcastAndSend(entity, new ClientboundRemoveEntitiesPacket(entity.getId()));
            // 补一条"已发送"日志：此前只有失败分支，日志里无法证明客户端是否收到移除包
            // （验收"客户端何时看不见"时这是最大盲区）。
            ModLog.attack("EntityRemover[层=通知客户端] 已发送 ClientboundRemoveEntitiesPacket",
                    null, entity, "档位=" + depth.label());
        } catch (Throwable t) {
            ModLog.attack("EntityRemover[层=通知客户端] 发送 ClientboundRemoveEntitiesPacket 失败，"
                    + "客户端可能残留幽灵实体", null, entity, "档位=" + depth.label() + " 异常=" + t);
        }
        ModLog.attack("EntityRemover 移除完成", null, entity, "档位=" + depth.label());
    }

    /**
     * 列表级清除（{@link RemoveDepth#LIST}）：不调任何 {@code remove} 方法，
     * 直接操作实体存储内部的三组通用集合。
     *
     * <p>覆盖：{@code EntityLookup}（byId/byUuid）、区块 section 内的
     * {@code ClassInstanceMultiMap}（all/byClass）、{@code EntityTickList}（active/passive）。
     * 匹配规则见 {@link StorageListSweeper}（按"值就是目标实体"身份匹配，不依赖字段名）。
     *
     * <p>另：{@code removalReason} 仍需直写（否则 {@code isRemoved()} 仍返回 false），
     * 这一步本来就是字段写入，任何方法级防御都拦不到。
     */
    private static void sweepLists(Entity entity, ServerLevel level) {
        // 用数组计数：section 的清理放在 forEach lambda 里，局部变量不能跨 lambda 写。
        int[] removed = {0};
        Object manager = entityManager(level);
        if (manager == null) {
            ModLog.attack("EntityRemover.sweepLists[层=EntityLookup] entityManager 反射拿不到，无法清列表",
                    null, entity);
        } else {
            try {
                @SuppressWarnings("unchecked")
                PersistentEntitySectionManagerAccessor<Entity> accessor =
                        (PersistentEntitySectionManagerAccessor<Entity>) manager;
                EntityLookup<Entity> lookup = accessor.starSword$getVisibleEntityStorage();
                if (lookup != null) {
                    int n = StorageListSweeper.sweep(lookup, entity);
                    removed[0] += n;
                    ModLog.attack("EntityRemover.sweepLists[层=EntityLookup] 列表清除", null, entity, "条目=" + n);
                }
                EntitySectionStorage<Entity> sections = accessor.starSword$getSectionStorage();
                if (sections != null) {
                    long chunkKey = ChunkPos.asLong(entity.blockPosition());
                    sections.getExistingSectionsInChunk(chunkKey).forEach(section -> {
                        // L3（section 存储）必须走 EntitySection.remove：它同时维护
                        // ClassInstanceMultiMap 的 allInstances 与 byClass 两张表。
                        // 只做"按值扫字段"会漏掉 byClass，重载时可能从 section 数据重建实体。
                        boolean sectionRemoved = false;
                        try {
                            sectionRemoved = section.remove(entity);
                        } catch (Throwable t) {
                            ModLog.attack("EntityRemover.sweepLists[层=EntitySection] section.remove 抛异常",
                                    null, entity, "异常=" + t);
                        }
                        int n = StorageListSweeper.sweep(section, entity);
                        removed[0] += n;
                        if (sectionRemoved) {
                            removed[0]++;
                        }
                        ModLog.attack("EntityRemover.sweepLists[层=EntitySection] 列表清除", null, entity,
                                "chunkKey=" + chunkKey + " 条目=" + n + " sectionRemove=" + sectionRemoved);
                    });
                }
            } catch (Throwable t) {
                ModLog.attack("EntityRemover.sweepLists[层=EntityLookup/EntitySection] 抛异常，列表清除失效",
                        null, entity, "异常=" + t);
            }
        }

        Object tickList = entityTickList(level);
        if (tickList != null) {
            int n = StorageListSweeper.sweep(tickList, entity);
            removed[0] += n;
            ModLog.attack("EntityRemover.sweepLists[层=EntityTickList] 列表清除", null, entity, "条目=" + n);
        }

        // 与 API 路径一致：直写移除原因，断开回调引用。
        setRemovalReason(entity, Entity.RemovalReason.KILLED);
        try {
            entity.setLevelCallback(EntityInLevelCallback.NULL);
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.sweepLists[层=levelCallback] 断开 levelCallback 抛异常", null, entity,
                    "异常=" + t);
        }
        ModLog.attack("EntityRemover.sweepLists 列表级清除完成", null, entity, "总条目=" + removed[0]);
    }

    private static void removeFromStorage(Entity entity, ServerLevel level) {
        Object manager = entityManager(level);
        if (manager == null) {
            // 摘除实体存储失败：实体可能仍留在 level 里（幽灵/不死），必须能被看见。
            ModLog.attack("EntityRemover.removeFromStorage[层=EntityLookup] entityManager 反射拿不到，"
                    + "无法从实体存储摘除", null, entity);
        } else {
            try {
                @SuppressWarnings("unchecked")
                PersistentEntitySectionManagerAccessor<Entity> accessor =
                        (PersistentEntitySectionManagerAccessor<Entity>) manager;
                EntityLookup<Entity> lookup = accessor.starSword$getVisibleEntityStorage();
                if (lookup != null) {
                    lookup.remove(entity);
                    ModLog.attack("EntityRemover.removeFromStorage[层=EntityLookup] 已摘除", null, entity);
                } else {
                    ModLog.attack("EntityRemover.removeFromStorage[层=EntityLookup] visibleEntityStorage 为 null，"
                            + "跳过", null, entity);
                }
                EntitySectionStorage<Entity> sections = accessor.starSword$getSectionStorage();
                if (sections != null) {
                    long chunkKey = ChunkPos.asLong(entity.blockPosition());
                    sections.getExistingSectionsInChunk(chunkKey).forEach(section -> section.remove(entity));
                    ModLog.attack("EntityRemover.removeFromStorage[层=EntitySection] 已从所属 section 摘除",
                            null, entity, "chunkKey=" + chunkKey);
                } else {
                    ModLog.attack("EntityRemover.removeFromStorage[层=EntitySection] sectionStorage 为 null，跳过",
                            null, entity);
                }
                Set<UUID> knownUuids = accessor.starSword$getKnownUuids();
                if (knownUuids != null) {
                    knownUuids.remove(entity.getUUID());
                }
            } catch (Throwable t) {
                // @Accessor 织入失败 / 字段类型不符等都会走到这里：整段摘除失效。
                ModLog.attack("EntityRemover.removeFromStorage[层=EntityLookup/EntitySection] 抛异常，摘除失效",
                        null, entity, "异常=" + t);
            }
        }

        // 从活跃 tick 列表移除，否则实体被摘除后仍可能被 ServerLevel.tick 迭代到。
        Object tickList = entityTickList(level);
        if (tickList instanceof EntityTickList etl) {
            try {
                etl.remove(entity);
                ModLog.attack("EntityRemover.removeFromStorage[层=EntityTickList] 已从活跃 tick 列表移除",
                        null, entity);
            } catch (Throwable t) {
                ModLog.attack("EntityRemover.removeFromStorage[层=EntityTickList] 移除抛异常，实体可能仍被 tick",
                        null, entity, "异常=" + t);
            }
        } else {
            ModLog.attack("EntityRemover.removeFromStorage[层=EntityTickList] entityTickList 反射拿不到或类型不符，"
                    + "实体可能仍被 tick", null, entity, "tickList="
                    + (tickList == null ? "null" : tickList.getClass().getSimpleName()));
        }

        // 直写 removalReason，令 isRemoved() 返回 true（不调 remove/setRemoved，避开其他模组的拦截）。
        setRemovalReason(entity, Entity.RemovalReason.KILLED);
        // 断开 levelCallback，避免残留回调在区块卸载等时机再次操作这个实体。
        try {
            entity.setLevelCallback(EntityInLevelCallback.NULL);
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.removeFromStorage[层=levelCallback] 断开 levelCallback 抛异常",
                    null, entity, "异常=" + t);
        }
    }

    // ===================== 反射字段 =====================

    private static Object entityManager(ServerLevel level) {
        Field field = entityManagerField();
        if (field == null) {
            return null;
        }
        try {
            return field.get(level);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field entityManagerField() {
        if (!entityManagerResolved) {
            synchronized (EntityRemover.class) {
                if (!entityManagerResolved) {
                    entityManagerField = ReflectionHelper.findFieldCompat(
                            ServerLevel.class, "f_143244_", "entityManager");
                    entityManagerResolved = true;
                }
            }
        }
        return entityManagerField;
    }

    private static Object entityTickList(ServerLevel level) {
        Field field = entityTickListField();
        if (field == null) {
            return null;
        }
        try {
            return field.get(level);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field entityTickListField() {
        if (!entityTickListResolved) {
            synchronized (EntityRemover.class) {
                if (!entityTickListResolved) {
                    entityTickListField = ReflectionHelper.findFieldCompat(
                            ServerLevel.class, "f_143243_", "entityTickList");
                    entityTickListResolved = true;
                }
            }
        }
        return entityTickListField;
    }

    private static void setRemovalReason(Entity entity, Entity.RemovalReason reason) {
        Field field = removalReasonField();
        if (field == null) {
            ModLog.attack("EntityRemover.setRemovalReason[层=removalReason] 反射字段 f_146795_/removalReason 解析失败，"
                    + "isRemoved() 不会变 true", null, entity);
            return;
        }
        try {
            field.set(entity, reason);
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.setRemovalReason[层=removalReason] 直写抛出异常", null, entity,
                    "异常=" + t);
        }
    }

    private static Field removalReasonField() {
        if (!removalReasonResolved) {
            synchronized (EntityRemover.class) {
                if (!removalReasonResolved) {
                    removalReasonField = ReflectionHelper.findFieldCompat(
                            Entity.class, "f_146795_", "removalReason");
                    removalReasonResolved = true;
                }
            }
        }
        return removalReasonField;
    }
}
