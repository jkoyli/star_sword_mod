package cn.autoforged.star_sword_mod_1785589476.hijack;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard;
import cn.autoforged.star_sword_mod_1785589476.mixin.PersistentEntitySectionManagerAccessor;
import cn.autoforged.star_sword_mod_1785589476.sever.IdentitySweeper;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTickList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>受保护玩家的"被抹除后重新挂载"看门狗</b>（P1/P2/P3 一体的落点）。
 *
 * <h2>为什么必须有它（和现有防御的分工）</h2>
 * <p>{@link PlayerDefense} 的每 tick 防御挂在<b>玩家 tick</b> 上（{@code onPlayerTick}）。而
 * "反射深度抹除"型对手（如 kkkkillgan，见
 * {@code _research/07-其他模组拆解分析/kkkkkillgan/02-防御结论.md}）做的正是：
 * 直写 {@code removalReason=DISCARDED} → 换 no-op {@code levelCallback} → 把实体从
 * {@code EntityLookup} / {@code EntitySection} / {@code EntityTickList} / {@code ChunkMap} 里重建掉。
 * <b>实体一从 tick 表消失，玩家 tick 就不再发生，{@link PlayerDefense} 的每 tick 防御随之停摆</b>——
 * 所以补偿逻辑必须挂在<b>服务器 tick</b> 上，这就是本类。</p>
 *
 * <h2>三层动作</h2>
 * <ol>
 *   <li><b>P2 移除理由巡检</b>：服务器 tick 上直读 {@code Entity.removalReason}，受保护玩家在
 *       非合法移除场景下被写成非 {@code null} → 立即还原为 {@code null}（不依赖玩家 tick）；</li>
 *   <li><b>P1 结构巡检 + 重挂载</b>：{@code EntityLookup} 里已不是这个实例（身份比较，不是 containsKey）
 *       或不在 {@code ServerLevel.players()} 里 → 清掉可能残留的身份引用，再用原版入口
 *       {@code PersistentEntitySectionManager.addNewEntityWithoutEvent} 挂回
 *       （它会把实体加进 knownUuids / EntitySection / EntityLookup，并<b>把 {@code levelCallback}
 *       重设回原版 {@code Callback}</b>）；</li>
 *   <li><b>P3 玩家路径加固</b>：补回 {@code ServerLevel.players} 列表、刷新 {@code ChunkSource} 的
 *       玩家区块票据（{@code ServerChunkCache.move} 公共入口）。</li>
 * </ol>
 *
 * <h2>安全闸门（缺一不可）</h2>
 * <ul>
 *   <li>只处理 {@link SwordGuard#isProtected(ServerPlayer)} 的玩家；</li>
 *   <li>跳过"正在离开"（{@link SwordGuard#isLeaving}）与"合法移除"（{@link PlayerDefense#isLegitimateRemoval}）；</li>
 *   <li>连接已断开则不尝试（等服务端重登重建，见类注释 §P3；重复挂载只会造出幽灵实体）；</li>
 *   <li>只在服务器主线程跑（调用点 {@code TickEvent.ServerTickEvent}），逐玩家 try-catch；</li>
 *   <li>同一玩家恢复动作限频（{@link #RECOVER_COOLDOWN_TICKS}），恢复本身按当前结构做幂等。</li>
 * </ul>
 *
 * <p>关闭开关：{@code -Dstar_sword.defense.reAttach=false}。
 */
// [DEFENSE-MARK] 防御：受保护玩家被外部抹除后，在服务器 tick 上巡检并重新挂载。
public final class ProtectedEntityWatchdog {

    private static final String PROP_ENABLED = "star_sword.defense.reAttach";

    private static final boolean ENABLED = truthy(System.getProperty(PROP_ENABLED, "true"));

    /** 同一玩家的恢复动作最小间隔（tick）：恢复是幂等的，限频只为避免日志/扫描刷屏。 */
    private static final int RECOVER_COOLDOWN_TICKS = 5;

    /** 不跟随 Entity / Level，避免清扫时走出目标对象图。 */
    private static final java.util.function.Predicate<Object> SWEEP_SKIP =
            o -> o instanceof Entity || o instanceof Level;

    private static final Map<UUID, Long> LAST_RECOVER_TICK = new ConcurrentHashMap<>();

    private static final AtomicLong REASON_RESTORED = new AtomicLong();
    private static final AtomicLong DETECTED = new AtomicLong();
    private static final AtomicLong REATTACHED = new AtomicLong();
    private static final AtomicLong PLAYER_LIST_FIXED = new AtomicLong();
    private static final AtomicLong FAILED = new AtomicLong();

    private static volatile Field removalReasonField;
    private static volatile boolean removalReasonResolved;
    private static volatile Field entityManagerField;
    private static volatile boolean entityManagerResolved;
    private static volatile Field entityTickListField;
    private static volatile boolean entityTickListResolved;
    private static volatile Method addMethod;
    private static volatile boolean addMethodResolved;

    private ProtectedEntityWatchdog() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    private static boolean truthy(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("true") || v.equalsIgnoreCase("1") || v.equalsIgnoreCase("yes")
                || v.equalsIgnoreCase("on");
    }

    public static String stats() {
        return "移除理由还原=" + REASON_RESTORED.get() + " 结构异常=" + DETECTED.get()
                + " 重挂载=" + REATTACHED.get() + " 玩家列表修复=" + PLAYER_LIST_FIXED.get()
                + " 失败=" + FAILED.get();
    }

    // ===================== 入口 =====================

    /** 每个服务器 tick 调用一次（必须早于玩家 tick，见类注释）。 */
    public static void tick(MinecraftServer server) {
        if (!ENABLED || server == null) {
            return;
        }
        long now = server.getTickCount();
        java.util.List<ServerPlayer> players;
        try {
            players = server.getPlayerList().getPlayers();
        } catch (Throwable t) {
            return;
        }
        for (ServerPlayer player : players) {
            try {
                patrol(player, now);
            } catch (Throwable t) {
                FAILED.incrementAndGet();
                ModLog.logThrottled("ProtectedEntityWatchdog.fail:" + player.getUUID(),
                        ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                        "ProtectedEntityWatchdog[层=看门狗] 巡检抛异常（已吞掉） | 玩家="
                                + ModLog.describe(player) + " 异常=" + t);
            }
        }
    }

    private static void patrol(ServerPlayer player, long now) {
        if (!SwordGuard.isProtected(player) || SwordGuard.isLeaving(player)
                || PlayerDefense.isLegitimateRemoval(player.getId())) {
            return;
        }
        if (player.connection == null || !player.connection.connection.isConnected()) {
            // 已经被踢/断线：不要往一个正在销毁的连接上恢复实体，等服务端重登重建。
            return;
        }
        ServerLevel level = player.serverLevel();

        // ---- P2：移除理由巡检（不依赖玩家 tick）----
        Entity.RemovalReason raw = rawRemovalReason(player);
        if (raw != null) {
            if (restoreRemovalReason(player)) {
                REASON_RESTORED.incrementAndGet();
                ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=移除理由巡检] 检测到受保护玩家"
                        + "被写入白名单外的移除理由，已还原为 null（服务器 tick 路径，不依赖玩家 tick） | 玩家="
                        + ModLog.describe(player) + " 移除理由=" + raw);
            }
        }

        // ---- P1：结构巡检（身份比较，不用 containsKey）----
        boolean inLookup = identityInLookup(level, player);
        boolean inPlayers = level.players().contains(player);
        boolean inTickList = inTickList(level, player);
        if (inLookup && inPlayers && inTickList) {
            return;
        }
        if (inLookup && inPlayers) {
            // 结构还在但不在 tick 表：这是"被跳过"（路径 B）——实体没被移除，只是不再 tick。
            // 玩家 tick 一旦停止，{@link PlayerDefense} 的每玩家 tick 防御也停摆，所以要把它加回 tick 表。
            // EntityTickList.add 是幂等 put（内部会先确保不在迭代中），失败只记日志。
            Long lastTickRestore = LAST_RECOVER_TICK.get(player.getUUID());
            if (lastTickRestore != null && now - lastTickRestore < RECOVER_COOLDOWN_TICKS) {
                return;
            }
            LAST_RECOVER_TICK.put(player.getUUID(), now);
            try {
                Object tickList = entityTickList(level);
                if (tickList instanceof EntityTickList list) {
                    list.add(player);
                    REATTACHED.incrementAndGet();
                    ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=调度恢复] 受保护玩家仍在查询表但"
                            + "被移出 tick 表，已重新加入调度（不重建结构） | 玩家=" + ModLog.describe(player)
                            + " | " + stats());
                }
            } catch (Throwable t) {
                FAILED.incrementAndGet();
                ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=调度恢复] 重新加入 tick 表失败 | 玩家="
                        + ModLog.describe(player) + " 异常=" + t);
            }
            return;
        }
        DETECTED.incrementAndGet();
        Long last = LAST_RECOVER_TICK.get(player.getUUID());
        if (last != null && now - last < RECOVER_COOLDOWN_TICKS) {
            return; // 刚恢复过：下一轮再看（恢复是幂等的，避免每 tick 扫全量 section）
        }
        LAST_RECOVER_TICK.put(player.getUUID(), now);
        recover(level, player, inLookup, inPlayers);
    }

    /** 是否还在 {@code EntityTickList}（读不到算"还在"，避免误判）。 */
    private static boolean inTickList(ServerLevel level, ServerPlayer player) {
        try {
            Object tickList = entityTickList(level);
            if (tickList instanceof EntityTickList list) {
                return list.contains(player);
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return true;
    }

    /**
     * 重挂载：清残留身份引用 → 原版入口挂回 → 玩家列表 → 区块票据。
     *
     * <p>顺序很重要：先清 {@code knownUuids}（否则 {@code addNewEntityWithoutEvent} 会因为
     * "UUID 已存在"直接返回 false），再清可能残留的 section/lookup/tick 表身份引用
     * （避免重复挂载后同一个实体在列表里出现两次），最后才挂。
     */
    private static void recover(ServerLevel level, ServerPlayer player, boolean inLookup, boolean inPlayers) {
        StringBuilder detail = new StringBuilder();
        detail.append("inLookup=").append(inLookup).append(" inPlayers=").append(inPlayers);

        // ① 先把可能残留的身份引用清掉（idempotent；也是"重新挂载"的前置条件）
        Object manager = entityManager(level);
        if (manager instanceof PersistentEntitySectionManagerAccessor<?> accessor) {
            try {
                Set<UUID> knownUuids = accessor.starSword$getKnownUuids();
                if (knownUuids != null) {
                    knownUuids.remove(player.getUUID());
                }
            } catch (Throwable ignored) {
                // ignore
            }
            // 只清"当前区块里的 section"：EntityLookup 里 get(uuid) 已不是本体时那个槽位不可能指向它，
            // 没必要为一张全服表做对象图清扫（那会按实体数量反射遍历，代价不成比例）。
            try {
                EntitySectionStorage<?> sections = accessor.starSword$getSectionStorage();
                if (sections != null) {
                    long chunkKey = net.minecraft.world.level.ChunkPos.asLong(player.blockPosition());
                    sections.getExistingSectionsInChunk(chunkKey).forEach(section -> {
                        try {
                            IdentitySweeper.sweep(section, player, 3, SWEEP_SKIP);
                        } catch (Throwable ignored) {
                            // 单个 section 失败不影响其它
                        }
                    });
                }
            } catch (Throwable ignored) {
                // ignore
            }
            try {
                Object tickList = entityTickList(level);
                if (tickList != null) {
                    IdentitySweeper.sweep(tickList, player, 3, SWEEP_SKIP);
                }
            } catch (Throwable ignored) {
                // ignore
            }

            // ② 原版挂载入口：写 knownUuids / EntitySection / EntityLookup，并把 levelCallback 重设回原版
            try {
                Method add = addWithoutEventMethod(manager.getClass());
                if (add == null) {
                    detail.append(" 挂回失败=找不到 addNewEntityWithoutEvent");
                } else {
                    Object result = add.invoke(manager, player);
                    boolean added = result instanceof Boolean b && b;
                    detail.append(" 挂回=").append(added);
                    if (added) {
                        REATTACHED.incrementAndGet();
                    }
                }
            } catch (Throwable t) {
                FAILED.incrementAndGet();
                detail.append(" 挂回失败=").append(t);
                ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=重挂载] 挂回入口调用抛出异常 | 玩家="
                        + ModLog.describe(player) + " 异常=" + t);
            }
        } else {
            detail.append(" entityManager不可用");
        }

        // ③ P3：玩家列表 + 区块票据
        if (!inPlayers) {
            try {
                level.players().add(player);
                level.updateSleepingPlayerList();
                PLAYER_LIST_FIXED.incrementAndGet();
                detail.append(" 玩家列表已补回");
            } catch (Throwable t) {
                detail.append(" 玩家列表补回失败=").append(t);
            }
        }
        try {
            // 公共入口：ServerChunkCache.move → ChunkMap.move → updatePlayerStatus（重新登记区块票据/追踪）
            level.getChunkSource().move(player);
            detail.append(" 区块票据已刷新");
        } catch (Throwable t) {
            detail.append(" 区块票据刷新失败=").append(t);
        }

        ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=重挂载] 检测到受保护玩家被从世界结构中抹除，"
                + "已尝试重新挂载 | 玩家=" + ModLog.describe(player) + " " + detail + " | " + stats());
    }

    // ===================== 反射 / 查询 =====================

    /** 直读 {@code Entity.removalReason}（绕过 {@code isRemoved()}，不受 Mixin/agent 影响）。 */
    private static Entity.RemovalReason rawRemovalReason(Entity entity) {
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

    private static boolean restoreRemovalReason(ServerPlayer player) {
        Field field = removalReasonField();
        if (field == null) {
            return false;
        }
        try {
            field.set(player, null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * {@code EntityLookup.getEntity(uuid) == player}（身份比较；槽位被复用时不误判）。
     *
     * <p>优先用 accessor 拿 {@code PersistentEntitySectionManager.visibleEntityStorage}（权威字段），
     * 而不是 {@code level.getEntities()}：对手可能把 {@code PESM.entityGetter} 里的引用换/绕开，
     * 只信 PESM 自己那份存储才不会读出过期视图。读不到才回退，再读不到就按"还在"处理（避免误判）。
     */
    private static boolean identityInLookup(ServerLevel level, ServerPlayer player) {
        try {
            Object manager = entityManager(level);
            if (manager instanceof PersistentEntitySectionManagerAccessor<?> accessor) {
                EntityLookup<?> lookup = accessor.starSword$getVisibleEntityStorage();
                if (lookup != null) {
                    return lookup.getEntity(player.getUUID()) == player;
                }
            }
        } catch (Throwable ignored) {
            // 回退到公共视图
        }
        try {
            Object found = level.getEntities().get(player.getUUID());
            return found == player;
        } catch (Throwable t) {
            // 读不到就当作"还在"，避免把正常状态误判成被移除
            return true;
        }
    }

    private static Object entityManager(ServerLevel level) {
        Field field = entityManagerField();
        if (field == null) {
            return null;
        }
        try {
            return field.get(level);
        } catch (Throwable t) {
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
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 解析"把实体挂回世界结构"的方法（缓存）。
     *
     * <p>优先 {@code addNewEntityWithoutEvent}（Forge 新增、不经 Forge 事件；名字在开发/生产环境都不变），
     * 退而求其次 {@code m_157533_}/{@code addNewEntity}（原版入口，会发 {@code EntityJoinLevelEvent}，
     * 但本模组自己的监听器从不取消它）。<b>不用 {@code @Invoker}：</b>Forge 新增方法不在
     * {@code namedToIntermediate.tsrg} 里、生成不了 refmap 映射，Invoker 解析失败会让整个
     * PESM accessor mixin 掉线（会连带弄坏攻击侧的 L1/L3）。
     */
    private static Method addWithoutEventMethod(Class<?> managerClass) {
        Method cached = addMethod;
        if (cached != null || addMethodResolved) {
            return cached;
        }
        synchronized (ProtectedEntityWatchdog.class) {
            if (addMethodResolved) {
                return addMethod;
            }
            String[] preferred = {"addNewEntityWithoutEvent", "m_157533_", "addNewEntity"};
            for (String name : preferred) {
                try {
                    Method method = managerClass.getMethod(name, Entity.class);
                    method.setAccessible(true);
                    if (method.getReturnType() == boolean.class) {
                        addMethod = method;
                        break;
                    }
                } catch (Throwable ignored) {
                    // 试下一个名字
                }
            }
            if (addMethod == null) {
                for (String name : preferred) {
                    for (Method method : managerClass.getMethods()) {
                        if (!method.getName().equals(name) || method.getParameterCount() != 1
                                || method.getReturnType() != boolean.class) {
                            continue;
                        }
                        method.setAccessible(true);
                        addMethod = method;
                        break;
                    }
                    if (addMethod != null) {
                        break;
                    }
                }
            }
            addMethodResolved = true;
            ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=重挂载] 挂回方法解析="
                    + (addMethod == null ? "失败" : addMethod.getName()));
            return addMethod;
        }
    }

    private static Field removalReasonField() {
        if (!removalReasonResolved) {
            synchronized (ProtectedEntityWatchdog.class) {
                if (!removalReasonResolved) {
                    removalReasonField = ReflectionHelper.findFieldCompat(
                            Entity.class, "f_146795_", "removalReason");
                    removalReasonResolved = true;
                }
            }
        }
        return removalReasonField;
    }

    private static Field entityManagerField() {
        if (!entityManagerResolved) {
            synchronized (ProtectedEntityWatchdog.class) {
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
            synchronized (ProtectedEntityWatchdog.class) {
                if (!entityTickListResolved) {
                    entityTickListField = ReflectionHelper.findFieldCompat(
                            ServerLevel.class, "f_143243_", "entityTickList");
                    entityTickListResolved = true;
                }
            }
        }
        return entityTickListField;
    }

    /** 停机/换存档清理瞬态状态（统计保留，便于排查）。 */
    public static void clearTransientState() {
        LAST_RECOVER_TICK.clear();
    }
}
