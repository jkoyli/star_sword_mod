package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.discovery.LoadedClassProvider;
import cn.autoforged.star_sword_mod_1785589476.mixin.PersistentEntitySectionManagerAccessor;
import cn.autoforged.star_sword_mod_1785589476.sever.IdentitySweeper;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * 移除模式的实体摘除实现：<b>只保留一份实现</b>——按"引用身份"直接清扫实体存储的底层容器，
 * 不依赖任何 {@code remove} 方法。
 *
 * <p>背景：目标模组可能把 {@code Entity.remove} / {@code setRemoved} 以及
 * {@code EntityLookup.remove} / {@code EntitySection.remove} / {@code EntityTickList.remove} /
 * {@code PersistentEntitySectionManager$Callback.onRemove} 全部用 mixin 封掉
 * （omni 的 {@code despawn_immunity} 九件套就是这一类，见 {@code _research}）。
 * 方法级防御拦不住 {@code Field.get/set} 与通用容器（HashMap/ArrayList/fastutil map）的内部改写，
 * 因此这里把"删实体"降级成"把目标引用从所有容器里按 {@code ==} 抠掉 + 直写字段"。
 *
 * <h2>清扫范围（1.20.1 实体的存储 + tracking + 目标模组重生表）</h2>
 * <ol>
 *   <li>L1 {@code EntityLookup}：{@code byId} / {@code byUuid}；</li>
 *   <li>L2 {@code EntityTickList}：{@code active} / {@code passive}；</li>
 *   <li>L3 {@code EntitySection.storage}（{@code ClassInstanceMultiMap}）：{@code allInstances} +
 *       {@code byClass}（<b>byClass 是 Map&lt;Class, List&lt;Entity&gt;&gt;，必须递归进 List 清，否则
 *       {@code getEntitiesOfClass} 还能看见幽灵</b>）；</li>
 *   <li>L4 {@code PersistentEntitySectionManager}：{@code knownUuids}、{@code loadingInbox}（待加载区块
 *       的实体列表）；</li>
 *   <li>L5 区块存档：由 L3 的 {@code allInstances} 决定（清掉后保存时不再写入）；</li>
 *   <li>L6 {@code ChunkMap.entityMap} tracking：不清会让目标模组"重生→forceAddEntity"撞上
 *       {@code IllegalStateException: Entity is already tracked!} 崩溃（2026-12-07 实测）；</li>
 *   <li>L7 目标模组"同包根下的静态容器"（不点名类/字段：包根由目标类包名前两段推导，只扫同前缀类的
 *       静态 Collection/Map，按身份摘掉目标）：这类表通常是目标模组的重生/待处理表，
 *       不清会被它每 tick {@code forceAddEntity} 加回来（不崩也会"删了又回来"）。</li>
 * </ol>
 *
 * <p>另外必须直写 {@link Entity} 的 {@code removalReason}（否则 {@code isRemoved()} 仍为 false）、
 * 把 {@code levelCallback} 字段写成 {@code EntityInLevelCallback.NULL}（否则区块卸载等时机还会回调到它），
 * 并补发 {@link ClientboundRemoveEntitiesPacket}（否则客户端保留幽灵实体）。
 *
 * <h2>和 {@link RemoveDepth} 的关系</h2>
 * <p>2.3.25 起只有两档：{@code VANILLA}（原版 remove）与 {@code LIST}（本类实现，唯一"强制移除"路径）；
 * 旧的 HARD 实现已并入 LIST，编码/字符串仍兼容（HARD → LIST）。
 * 这样即使对方封掉所有 remove 方法，也只需要维护这一条路径。
 */
public final class EntityRemover {

    /** 清扫递归深度：section → ClassInstanceMultiMap → byClass 的 List，3 层足够。 */
    private static final int SWEEP_DEPTH = 3;

    /** 不跟随 Entity / Level 引用，避免走出目标对象图。 */
    private static final Predicate<Object> SWEEP_SKIP = o -> o instanceof Entity || o instanceof Level;

    /**
     * 引擎/平台包的根前缀：这些包里的静态容器不扫（避免碰原版/Forge/JDK 内部状态）。
     *
     * <p>目标模组自身的根前缀不写死——由目标实体的包名**推导**（取前两段，如
     * {@code flashfur.omnimobs.entities.flashfur.Flashfur} → {@code flashfur.omnimobs}），
     * 只扫同一根前缀下的静态容器。这样不依赖任何具体模组名/类名/字段名。
     */
    private static final String[] ENGINE_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.mojang.",
            "net.minecraft.", "net.minecraftforge.", "it.unimi.", "cpw."
    };

    private static volatile Field entityManagerField;
    private static volatile boolean entityManagerResolved;
    private static volatile Field entityTickListField;
    private static volatile boolean entityTickListResolved;
    private static volatile Field removalReasonField;
    private static volatile boolean removalReasonResolved;
    private static volatile Field loadingInboxField;
    private static volatile boolean loadingInboxResolved;
    private static volatile Field levelCallbackField;
    private static volatile boolean levelCallbackResolved;
    private static volatile Field chunkMapField;
    private static volatile boolean chunkMapResolved;

    private EntityRemover() {
    }

    /**
     * 直接清列表（{@link RemoveDepth#LIST}）：唯一实现，<b>不调任何 remove 方法</b>，
     * 直接操作实体存储内部的通用集合 + 直写 removalReason / levelCallback。
     */
    public static void clearFromLists(LivingEntity entity, ServerLevel level) {
        removeCore(entity, level, RemoveDepth.LIST);
    }

    // ---------------------------------------------------------------- 核心

    /**
     * 唯一移除实现：清扫五层存储 → 直写 {@code removalReason} / {@code levelCallback} → 回读验证
     * （仍有残留则再扫一遍）→ 通知客户端。
     *
     * <p>整个流程只做 {@code Field} 读写与 JDK 容器操作，不依赖任何 Minecraft 的 remove 方法。
     */
    private static void removeCore(LivingEntity entity, ServerLevel level, RemoveDepth depth) {
        if (!prepare(entity, level, depth)) {
            return;
        }
        int swept = sweepStorage(entity, level);
        swept += sweepChunkMap(entity, level);
        swept += sweepModStaticContainers(entity);
        setRemovalReason(entity, Entity.RemovalReason.KILLED);
        setLevelCallbackNull(entity);

        boolean clean = verifyRemoved(entity, level);
        if (!clean) {
            ModLog.attack("EntityRemover[层=移除验证] 第一轮后仍有残留，重扫一次", null, entity,
                    "档位=" + depth.label() + " 首轮条目=" + swept);
            swept += sweepStorage(entity, level);
            swept += sweepChunkMap(entity, level);
            swept += sweepModStaticContainers(entity);
            setRemovalReason(entity, Entity.RemovalReason.KILLED);
            setLevelCallbackNull(entity);
            clean = verifyRemoved(entity, level);
        }
        ModLog.attack(clean
                        ? "EntityRemover[层=移除验证] 五层存储已确认清空（字段级，未依赖 remove 方法）"
                        : "EntityRemover[层=移除验证] 仍有残留（可能被目标模组每 tick 重建，需要断根/清理窗口配合）",
                null, entity, "档位=" + depth.label() + " 清扫条目=" + swept
                        + " 验证通过=" + clean);
        finish(entity, level, depth);
    }

    /**
     * 两条路共用的前置：校验、玩家回退、主动掉落、收尾补齐。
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
     * 补齐 {@code Entity.remove()} 的收尾副作用 —— 本实现不调它，因此以下三件事必须手工补
     * （否则会出现"乘客骑着一个已被摘掉的实体"、"capability 不失效"）：
     *
     * <ol>
     *   <li>{@code stopRiding()}：目标自己正骑着东西时，把自己从载具的乘客表里摘掉；</li>
     *   <li>{@code getPassengers().forEach(stopRiding)}：<b>把乘客放下</b>；</li>
     *   <li>{@code invalidateCaps()}：Forge 能力失效通知。</li>
     * </ol>
     *
     * <p>这三步是 best-effort：个别环境里方法也可能被拦，失败只记日志、不影响"从世界里摘掉"。
     * 由 {@link AttackOptions#removeFinishHooks()} 控制（默认开）。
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

    // ---------------------------------------------------------------- 字段清扫

    /** 清扫 L1/L2/L3/L4；返回删掉的条目数。全程不调任何 remove 方法。 */
    private static int sweepStorage(Entity entity, ServerLevel level) {
        int[] removed = {0};
        Object manager = entityManager(level);
        if (manager == null) {
            ModLog.attack("EntityRemover.sweep[层=EntityLookup] entityManager 反射拿不到，无法清列表",
                    null, entity);
        } else {
            try {
                @SuppressWarnings("unchecked")
                PersistentEntitySectionManagerAccessor<Entity> accessor =
                        (PersistentEntitySectionManagerAccessor<Entity>) manager;
                // L1
                EntityLookup<Entity> lookup = accessor.starSword$getVisibleEntityStorage();
                if (lookup != null) {
                    int n = IdentitySweeper.sweep(lookup, entity, SWEEP_DEPTH, SWEEP_SKIP);
                    removed[0] += n;
                    ModLog.attack("EntityRemover.sweep[层=EntityLookup] byId/byUuid 身份清扫", null, entity,
                            "条目=" + n);
                }
                // L3
                EntitySectionStorage<Entity> sections = accessor.starSword$getSectionStorage();
                if (sections != null) {
                    long chunkKey = ChunkPos.asLong(entity.blockPosition());
                    sections.getExistingSectionsInChunk(chunkKey).forEach(section -> {
                        // 不调 section.remove（会被方法级 mixin 拦）：
                        // allInstances 与 byClass 的 List 全部按身份清扫，byClass 清空后删 key。
                        int n = IdentitySweeper.sweep(section, entity, SWEEP_DEPTH, SWEEP_SKIP);
                        removed[0] += n;
                        ModLog.attack("EntityRemover.sweep[层=EntitySection] all/byClass 身份清扫", null,
                                entity, "chunkKey=" + chunkKey + " 条目=" + n);
                    });
                }
                // L4
                Set<UUID> knownUuids = accessor.starSword$getKnownUuids();
                if (knownUuids != null && knownUuids.remove(entity.getUUID())) {
                    removed[0]++;
                    ModLog.attack("EntityRemover.sweep[层=PESM.knownUuids] 已移除 UUID", null, entity);
                }
            } catch (Throwable t) {
                ModLog.attack("EntityRemover.sweep[层=EntityLookup/EntitySection] 抛异常，字段清扫失效",
                        null, entity, "异常=" + t);
            }
            removed[0] += sweepLoadingInbox(manager, entity);
        }

        // L2
        Object tickList = entityTickList(level);
        if (tickList != null) {
            int n = IdentitySweeper.sweep(tickList, entity, SWEEP_DEPTH, SWEEP_SKIP);
            removed[0] += n;
            ModLog.attack("EntityRemover.sweep[层=EntityTickList] active/passive 身份清扫", null, entity,
                    "条目=" + n);
        }
        return removed[0];
    }

    /** L4：{@code PersistentEntitySectionManager.loadingInbox} 里待加载区块的实体列表。 */
    private static int sweepLoadingInbox(Object manager, Entity entity) {
        Field field = loadingInboxField();
        if (field == null) {
            return 0;
        }
        int removed = 0;
        try {
            Object inbox = field.get(manager);
            if (inbox instanceof Queue<?> queue) {
                // 先 toArray 再扫，避免边迭代边改
                for (Object chunkEntities : queue.toArray()) {
                    if (chunkEntities != null) {
                        removed += IdentitySweeper.sweep(chunkEntities, entity, 2, SWEEP_SKIP);
                    }
                }
            }
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.sweep[层=PESM.loadingInbox] 清扫抛异常（忽略）", null, entity,
                    "异常=" + t);
        }
        if (removed > 0) {
            ModLog.attack("EntityRemover.sweep[层=PESM.loadingInbox] 待加载队列身份清扫", null, entity,
                    "条目=" + removed);
        }
        return removed;
    }

    /** L4 验证：loadingInbox 里是否还挂着这个实体。 */
    private static boolean loadingInboxContains(Object manager, Entity entity) {
        Field field = loadingInboxField();
        if (field == null) {
            return false;
        }
        try {
            Object inbox = field.get(manager);
            if (inbox instanceof Queue<?> queue) {
                for (Object chunkEntities : queue.toArray()) {
                    if (chunkEntities != null
                            && IdentitySweeper.contains(chunkEntities, entity, 2, SWEEP_SKIP)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 读不到就不当作残留
        }
        return false;
    }

    /**
     * L6（tracking 层）：{@code ChunkMap} 的实体跟踪表。
     *
     * <p>为什么必须清：目标模组的重生逻辑发现实体"不在世界里"会调
     * {@code EntityUtil.forceAddEntity} → {@code PESM.addNewEntityWithoutEvent} → {@code ChunkMap.addEntity}；
     * 如果这里还留着它的 tracking 记录，会直接抛
     * {@code IllegalStateException: Entity is already tracked!} 崩掉服务端 tick。
     *
     * <p>实现上不点名 {@code entityMap}/{@code TrackedEntity} 字段名：在 {@code ChunkMap} 的字段里
     * 找"值类型含 {@link Entity} 字段的 Map"（tracking 表的通用特征），再交给
     * {@link IdentitySweeper} 做"身份清扫 + 包装解包"（值不是目标本身、但内部引用目标 → 删该条）。
     * 只扫这一张表，不遍历 ChunkHolder 等大对象图。
     */
    private static int sweepChunkMap(Entity entity, ServerLevel level) {
        Object chunkMap = chunkMap(level);
        if (chunkMap == null) {
            return 0;
        }
        int removed = 0;
        for (Map<?, ?> map : trackingMapsOf(chunkMap)) {
            removed += IdentitySweeper.sweep(map, entity, 3, SWEEP_SKIP);
        }
        if (removed > 0) {
            ModLog.attack("EntityRemover.sweep[层=ChunkMap] tracking 身份清扫", null, entity,
                    "条目=" + removed);
        }
        return removed;
    }

    /** 通用只读检查：ChunkMap 的 tracking 表里是否还引用目标。 */
    private static boolean chunkMapContains(Entity entity, ServerLevel level) {
        Object chunkMap = chunkMap(level);
        if (chunkMap == null) {
            return false;
        }
        for (Map<?, ?> map : trackingMapsOf(chunkMap)) {
            if (IdentitySweeper.contains(map, entity, 3, SWEEP_SKIP)) {
                return true;
            }
        }
        return false;
    }

    /** ChunkMap 里"值类型含 Entity 字段的 Map"——即实体 tracking 表；不依赖字段名。 */
    private static java.util.List<Map<?, ?>> trackingMapsOf(Object chunkMap) {
        java.util.List<Map<?, ?>> out = new java.util.ArrayList<>(2);
        try {
            for (Class<?> type = chunkMap.getClass(); type != null && type != Object.class;
                 type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    try {
                        field.setAccessible(true);
                        Object value = field.get(chunkMap);
                        if (!(value instanceof Map<?, ?> map) || map.isEmpty()) {
                            continue;
                        }
                        Class<?> valueClass = firstValueClass(map);
                        if (valueClass != null && hasEntityField(valueClass)) {
                            out.add(map);
                        }
                    } catch (Throwable ignored) {
                        // 单字段失败静默
                    }
                }
            }
        } catch (Throwable ignored) {
            // 整体失败就当作没有 tracking 表
        }
        return out;
    }

    private static Class<?> firstValueClass(Map<?, ?> map) {
        try {
            for (Object value : map.values()) {
                if (value != null) {
                    return value.getClass();
                }
                return null;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    /** 类（含父类）里是否声明了 Entity 类型的字段——tracking 包装对象（TrackedEntity）的特征。 */
    private static boolean hasEntityField(Class<?> type) {
        try {
            for (Class<?> t = type; t != null && t != Object.class; t = t.getSuperclass()) {
                for (Field field : t.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    if (Entity.class.isAssignableFrom(field.getType())) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 反射失败按"不是 tracking 表"处理
        }
        return false;
    }

    private static Object chunkMap(ServerLevel level) {
        Field field = chunkMapField();
        if (field == null) {
            return null;
        }
        try {
            ServerChunkCache chunkSource = level.getChunkSource();
            return field.get(chunkSource);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 通用"同模组静态容器 identity 清扫"：不点名任何模组类/字段。
     *
     * <p>做法：从目标实体的类名推导"模组根前缀"（包名前两段），枚举运行期已加载类里同前缀的类，
     * 反射它们的<b>静态 Collection/Map</b>，按引用身份把目标摘掉。
     * 目标模组若在静态表里登记了"重生/待处理实体"（这类表通常在实体自身模组内），就会被一起清掉，
     * 避免它下一 tick 把实体 {@code forceAddEntity} 加回来。</p>
     *
     * <p>约束：不调用目标模组的任何方法；枚举能力不可用（agent 未接通）时返回 0，静默降级。</p>
     */
    private static int sweepModStaticContainers(Entity entity) {
        Class<?>[] classes = LoadedClassProvider.loadedClasses();
        if (classes == null || classes.length == 0) {
            return 0;
        }
        String prefix = modRootPrefix(entity.getClass());
        if (prefix == null) {
            return 0;
        }
        int removed = 0;
        for (Class<?> type : classes) {
            if (type == null || type == entity.getClass()) {
                continue;
            }
            String name;
            try {
                name = type.getName();
            } catch (Throwable t) {
                continue;
            }
            if (!name.startsWith(prefix)) {
                continue;
            }
            Field[] fields;
            try {
                fields = type.getDeclaredFields();
            } catch (Throwable t) {
                continue;
            }
            for (Field field : fields) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    if (field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(null);
                    if (value instanceof Collection<?> || value instanceof Map<?, ?>) {
                        removed += IdentitySweeper.sweep(value, entity, 2, SWEEP_SKIP);
                    }
                } catch (Throwable ignored) {
                    // 单个类/字段失败静默
                }
            }
        }
        if (removed > 0) {
            ModLog.attack("EntityRemover.sweep[层=同mod静态容器] 身份清扫", null, entity,
                    "prefix=" + prefix + " 条目=" + removed);
        }
        return removed;
    }

    /** 同模组静态容器里是否还挂着目标（验证用）。 */
    private static boolean modStaticContainersContain(Entity entity) {
        Class<?>[] classes = LoadedClassProvider.loadedClasses();
        if (classes == null || classes.length == 0) {
            return false;
        }
        String prefix = modRootPrefix(entity.getClass());
        if (prefix == null) {
            return false;
        }
        for (Class<?> type : classes) {
            if (type == null || type == entity.getClass()) {
                continue;
            }
            String name;
            try {
                name = type.getName();
            } catch (Throwable t) {
                continue;
            }
            if (!name.startsWith(prefix)) {
                continue;
            }
            Field[] fields;
            try {
                fields = type.getDeclaredFields();
            } catch (Throwable t) {
                continue;
            }
            for (Field field : fields) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    if (field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(null);
                    if ((value instanceof Collection<?> || value instanceof Map<?, ?>)
                            && IdentitySweeper.contains(value, entity, 2, SWEEP_SKIP)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                    // 静默
                }
            }
        }
        return false;
    }

    /**
     * 推导目标类的"模组根前缀"（包名前两段）；原版/平台包返回 null（不扫）。
     * 例：{@code flashfur.omnimobs.entities.flashfur.Flashfur} → {@code flashfur.omnimobs}。
     */
    private static String modRootPrefix(Class<?> type) {
        String pkg;
        try {
            pkg = type.getPackageName();
        } catch (Throwable t) {
            return null;
        }
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        for (String engine : ENGINE_PREFIXES) {
            if (pkg.startsWith(engine) || pkg.equals(engine.substring(0, engine.length() - 1))) {
                return null;
            }
        }
        String[] parts = pkg.split("\\.");
        if (parts.length == 0) {
            return null;
        }
        int take = Math.min(2, parts.length);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < take; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(parts[i]);
        }
        sb.append('.');
        return sb.toString();
    }

    /**
     * 移除后回读验证（全部字段读取，不调 remove 方法）：
     * L1 lookup / L3 section / L2 ticklist / L4 knownUuids 都不应再包含目标，且 removalReason 已写入。
     */
    private static boolean verifyRemoved(Entity entity, ServerLevel level) {
        boolean residual = false;
        String where = "";

        Object manager = entityManager(level);
        if (manager != null) {
            try {
                @SuppressWarnings("unchecked")
                PersistentEntitySectionManagerAccessor<Entity> accessor =
                        (PersistentEntitySectionManagerAccessor<Entity>) manager;
                EntityLookup<Entity> lookup = accessor.starSword$getVisibleEntityStorage();
                if (lookup != null
                        && IdentitySweeper.contains(lookup, entity, SWEEP_DEPTH, SWEEP_SKIP)) {
                    residual = true;
                    where += "EntityLookup,";
                }
                EntitySectionStorage<Entity> sections = accessor.starSword$getSectionStorage();
                if (sections != null) {
                    long chunkKey = ChunkPos.asLong(entity.blockPosition());
                    boolean inSection = sections.getExistingSectionsInChunk(chunkKey)
                            .anyMatch(section -> IdentitySweeper.contains(section, entity, SWEEP_DEPTH, SWEEP_SKIP));
                    if (inSection) {
                        residual = true;
                        where += "EntitySection,";
                    }
                }
                Set<UUID> knownUuids = accessor.starSword$getKnownUuids();
                if (knownUuids != null && knownUuids.contains(entity.getUUID())) {
                    residual = true;
                    where += "knownUuids,";
                }
            } catch (Throwable t) {
                // 验证失败不代表没删掉；记一笔，避免静默
                ModLog.attack("EntityRemover.verify[层=回读验证] 抛异常，无法确认", null, entity,
                        "异常=" + t);
            }
            if (loadingInboxContains(manager, entity)) {
                residual = true;
                where += "loadingInbox,";
            }
        }
        Object tickList = entityTickList(level);
        if (tickList != null && IdentitySweeper.contains(tickList, entity, SWEEP_DEPTH, SWEEP_SKIP)) {
            residual = true;
            where += "EntityTickList,";
        }
        if (chunkMapContains(entity, level)) {
            residual = true;
            where += "ChunkMap,";
        }
        if (modStaticContainersContain(entity)) {
            residual = true;
            where += "同mod静态容器,";
        }
        if (removalReason(entity) == null) {
            residual = true;
            where += "removalReason=null,";
        }
        if (residual) {
            ModLog.attack("EntityRemover.verify[层=回读验证] 仍有残留位置=" + where, null, entity);
        }
        return !residual;
    }

    // ---------------------------------------------------------------- 收尾 / 通知客户端
    /** 两条路径共用的收尾：通知客户端移除 + 统一日志。 */
    private static void finish(LivingEntity entity, ServerLevel level, RemoveDepth depth) {
        ClientboundRemoveEntitiesPacket packet = new ClientboundRemoveEntitiesPacket(entity.getId());
        boolean sent = false;
        try {
            // 通知客户端移除；否则客户端会保留一个幽灵实体。
            level.getChunkSource().broadcastAndSend(entity, packet);
            sent = true;
        } catch (Throwable t) {
            ModLog.attack("EntityRemover[层=通知客户端] broadcastAndSend 失败，改逐玩家发送", null, entity,
                    "异常=" + t);
        }
        if (!sent) {
            // 兜底：不依赖 ChunkMap 的广播方法（对方可能把它也拦了）
            try {
                for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
                    player.connection.send(packet);
                }
                sent = true;
            } catch (Throwable t) {
                ModLog.attack("EntityRemover[层=通知客户端] 逐玩家发送 ClientboundRemoveEntitiesPacket 也失败，"
                        + "客户端可能残留幽灵实体", null, entity, "异常=" + t);
            }
        }
        if (sent) {
            ModLog.attack("EntityRemover[层=通知客户端] 已发送 ClientboundRemoveEntitiesPacket", null, entity,
                    "档位=" + depth.label());
        }
        ModLog.attack("EntityRemover 移除完成", null, entity, "档位=" + depth.label());
    }

    // ---------------------------------------------------------------- 字段写入

    /** 直写 {@code removalReason}：不调 setRemoved，避开方法级拦截；isRemoved() 读的就是这个字段。 */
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

    /** 读 {@code removalReason} 字段（验证用，不调方法）。 */
    private static Entity.RemovalReason removalReason(Entity entity) {
        Field field = removalReasonField();
        if (field == null) {
            return null;
        }
        try {
            Object value = field.get(entity);
            return value instanceof Entity.RemovalReason reason ? reason : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 直写 {@code levelCallback = NULL}：不调 {@code setLevelCallback}（可能被拦），
     * 避免区块卸载/保存回调再次操作这个实体。
     */
    private static void setLevelCallbackNull(Entity entity) {
        Field field = levelCallbackField();
        if (field == null) {
            // 退化为原版 setter（best-effort）
            try {
                entity.setLevelCallback(EntityInLevelCallback.NULL);
            } catch (Throwable t) {
                ModLog.attack("EntityRemover.setLevelCallback[层=levelCallback] 字段解析失败且 setter 抛异常",
                        null, entity, "异常=" + t);
            }
            return;
        }
        try {
            field.set(entity, EntityInLevelCallback.NULL);
        } catch (Throwable t) {
            ModLog.attack("EntityRemover.setLevelCallback[层=levelCallback] 直写抛出异常", null, entity,
                    "异常=" + t);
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

    private static Field loadingInboxField() {
        if (!loadingInboxResolved) {
            synchronized (EntityRemover.class) {
                if (!loadingInboxResolved) {
                    loadingInboxField = ReflectionHelper.findFieldCompat(
                            PersistentEntitySectionManager.class, "f_157500_", "loadingInbox");
                    loadingInboxResolved = true;
                }
            }
        }
        return loadingInboxField;
    }

    private static Field levelCallbackField() {
        if (!levelCallbackResolved) {
            synchronized (EntityRemover.class) {
                if (!levelCallbackResolved) {
                    levelCallbackField = ReflectionHelper.findFieldCompat(
                            Entity.class, "f_146801_", "levelCallback");
                    levelCallbackResolved = true;
                }
            }
        }
        return levelCallbackField;
    }

    private static Field chunkMapField() {
        if (!chunkMapResolved) {
            synchronized (EntityRemover.class) {
                if (!chunkMapResolved) {
                    chunkMapField = ReflectionHelper.findFieldCompat(
                            ServerChunkCache.class, "f_8325_", "chunkMap");
                    chunkMapResolved = true;
                }
            }
        }
        return chunkMapField;
    }

}
