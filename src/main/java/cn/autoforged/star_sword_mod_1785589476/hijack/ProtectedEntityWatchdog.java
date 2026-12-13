package cn.autoforged.star_sword_mod_1785589476.hijack;

import cn.autoforged.star_sword_mod_1785589476.helper.EntityIntegrityProbe;
import cn.autoforged.star_sword_mod_1785589476.helper.ExistenceAuthority;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard;
import cn.autoforged.star_sword_mod_1785589476.helper.RemovalTriage;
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
 * <b>受保护玩家的"存在性巡检 → 分型 → 恢复 → 验证"看门狗</b>（设计稿 E0–E3 的执行落点）。
 *
 * <h2>为什么必须有它（和现有防御的分工）</h2>
 * <p>{@link PlayerDefense} 的每 tick 防御挂在<b>玩家 tick</b> 上。而"反射深度抹除"型对手做的正是：
 * 直写 {@code removalReason} → 换 no-op {@code levelCallback} → 把实体从 {@code EntityLookup} /
 * {@code EntitySection} / {@code EntityTickList} / {@code ChunkMap} 里重建掉。
 * <b>实体一从 tick 表消失，玩家 tick 就不再发生，{@link PlayerDefense} 的每 tick 防御随之停摆</b>——
 * 所以补偿逻辑必须挂在<b>服务器 tick</b> 上，这就是本类。
 *
 * <h2>本版改动（统一链，替代原来"三个分支各写各的"）</h2>
 * <ol>
 *   <li><b>E0 存在性权威</b>：枚举源从 {@code PlayerList} 扩成
 *       "{@code PlayerList} ∪ {@link ExistenceAuthority} 仍认为应存在的 UUID"。玩家被摘出玩家列表后，
 *       只要实例还在，就还能继续巡检/恢复（原实现的"枚举源单一"缺口）；</li>
 *   <li><b>E1 统一分型</b>：{@link EntityIntegrityProbe#readStructure} 读结构，
 *       {@link RemovalTriage#classify} 出 {@link RemovalTriage.Verdict} 与
 *       {@link RemovalTriage.Action}。正常 tick 只做"够用就够"的 cheap 读（不做 section 扫描）；</li>
 *   <li><b>E2 按分型动作</b>：理由还原 / 加回 tick 表 / 补玩家列表 / 全链重挂，四档分开，
 *       全链重挂补上了原实现缺的"显式加回 {@code EntityTickList}"；</li>
 *   <li><b>E3 显式验证</b>：恢复后延迟 {@value #VERIFY_DELAY_TICKS} tick，用同一份判据验证
 *       "7 结构与 tick 推进"，失败记 {@code 恢复验证失败}——<b>禁止用 {@code isRemoved=false} 掩盖</b>。</li>
 * </ol>
 *
 * <h2>安全闸门（缺一不可）</h2>
 * <ul>
 *   <li>只处理 {@link SwordGuard#isProtected(ServerPlayer)} 的玩家；</li>
 *   <li>跳过"正在离开"与"合法移除"（{@link PlayerDefense#isLegitimateRemoval}）——合法离场只清记录；</li>
 *   <li>连接已断开则不尝试（等服务端重登重建）；</li>
 *   <li>只在服务器主线程跑（{@code TickEvent.ServerTickEvent}），逐玩家 try-catch；</li>
 *   <li>同一玩家恢复动作限频（{@value #RECOVER_COOLDOWN_TICKS} tick），恢复幂等。</li>
 * </ul>
 *
 * <p>开关（系统属性，缺省按括号内）：{@code star_sword.defense.reAttach}（true，总开关）、
 * {@code star_sword.defense.existence}（true，E0 权威表）、
 * {@code star_sword.defense.triage}（true，E1/E2/E3 统一链；false = 回退旧看门狗逻辑）。
 */
// [DEFENSE-MARK] 防御：受保护玩家被外部抹除后，在服务器 tick 上巡检、分型、恢复并验证。
public final class ProtectedEntityWatchdog {

    private static final String PROP_ENABLED = "star_sword.defense.reAttach";
    private static final String PROP_EXISTENCE = "star_sword.defense.existence";
    private static final String PROP_TRIAGE = "star_sword.defense.triage";

    private static final boolean ENABLED = truthy(System.getProperty(PROP_ENABLED, "true"));
    private static final boolean EXISTENCE = truthy(System.getProperty(PROP_EXISTENCE, "true"));
    private static final boolean TRIAGE = truthy(System.getProperty(PROP_TRIAGE, "true"));

    /** 同一玩家的恢复动作最小间隔（tick）：恢复是幂等的，限频只为避免日志/扫描刷屏。 */
    private static final int RECOVER_COOLDOWN_TICKS = 5;

    /** 恢复后等多少个 tick 再做"结构与 tick 推进"验证（给重挂/客户端 tracking 一个 tick 落地）。 */
    private static final int VERIFY_DELAY_TICKS = 2;

    /** 待验证记录超过这么多 tick 仍拿不到验证机会（实例消失/被 GC）→ 判 FAILED，不无限挂起。 */
    private static final int VERIFY_TIMEOUT_TICKS = 60;

    /** 恢复验证失败后的重试退避（tick）：失败通常是持续攻击/需要重登，频繁重试只会放大开销。 */
    private static final int FAILED_RETRY_BACKOFF_TICKS = 40;

    /** 合法离场记录保留窗口：超过这么久没再观测到就丢掉（按 UUID 记的表不能只增不减）。 */
    private static final int DEPARTED_RETENTION_TICKS = 1200;

    /** 不跟随 Entity / Level，避免清扫时走出目标对象图。 */
    private static final java.util.function.Predicate<Object> SWEEP_SKIP =
            o -> o instanceof Entity || o instanceof Level;

    private static final Map<UUID, Long> LAST_RECOVER_TICK = new ConcurrentHashMap<>();
    private static final Map<UUID, Integer> LAST_TICK_COUNT = new ConcurrentHashMap<>();
    private static final Map<UUID, PendingVerify> PENDING = new ConcurrentHashMap<>();
    /** 同 tick 去重：Forge tick 与 native MethodEntry 两条触发共用（见 tickOncePerTick）。 */
    private static volatile long LAST_TICK_RAN = Long.MIN_VALUE;

    private static final AtomicLong REASON_RESTORED = new AtomicLong();
    private static final AtomicLong DETECTED = new AtomicLong();
    private static final AtomicLong REATTACHED = new AtomicLong();
    private static final AtomicLong TICK_RESTORED = new AtomicLong();
    private static final AtomicLong PLAYER_LIST_FIXED = new AtomicLong();
    private static final AtomicLong FAILED = new AtomicLong();
    private static final AtomicLong VERIFIED = new AtomicLong();
    private static final AtomicLong VERIFY_FAILED = new AtomicLong();
    private static final AtomicLong RETRY_LATER = new AtomicLong();

    private static volatile Field removalReasonField;
    private static volatile boolean removalReasonResolved;
    private static volatile Field entityManagerField;
    private static volatile boolean entityManagerResolved;
    private static volatile Field entityTickListField;
    private static volatile boolean entityTickListResolved;
    private static volatile Method addMethod;
    private static volatile boolean addMethodResolved;

    /** 恢复后待验证的一条记录。 */
    private record PendingVerify(UUID uuid, ServerPlayer player, long actionTick,
                                 int tickCountAtAction, RemovalTriage.Action action) {
    }

    private ProtectedEntityWatchdog() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    public static boolean triageEnabled() {
        return TRIAGE;
    }

    public static boolean existenceEnabled() {
        return EXISTENCE;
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
                + " 重挂载=" + REATTACHED.get() + " 调度恢复=" + TICK_RESTORED.get()
                + " 玩家列表修复=" + PLAYER_LIST_FIXED.get()
                + " 验证通过=" + VERIFIED.get() + " 验证失败=" + VERIFY_FAILED.get()
                + " 读数不足=" + RETRY_LATER.get() + " 失败=" + FAILED.get();
    }

    /** E0 权威表摘要（{@code /starsword agent status} 展示用）。 */
    public static String authority() {
        return ExistenceAuthority.describe();
    }

    // ===================== 入口 =====================

    /**
     * 同 tick 去重入口：Forge `ServerTickEvent` 与 native `MethodEntry`（E6-B 冗余触发）都调它。
     *
     * <p>两条触发同时活着时同一 tick 只跑一遍巡检；native 那条不依赖事件总线，是"事件被摘"时的根。
     */
    public static void tickOncePerTick(MinecraftServer server) {
        if (server == null) {
            return;
        }
        long tick;
        try {
            tick = server.getTickCount();
        } catch (Throwable t) {
            tick(server);
            return;
        }
        synchronized (ProtectedEntityWatchdog.class) {
            if (LAST_TICK_RAN == tick) {
                return;
            }
            LAST_TICK_RAN = tick;
        }
        tick(server);
    }

    /** 每个服务器 tick 调用一次（必须早于玩家 tick，见类注释）。 */
    public static void tick(MinecraftServer server) {
        // L0 共享契约探针：复用这个"已经存在的服务器 tick 入口"，不新增 tick 源，
        // 也保证 reAttach 关掉时探针仍然工作（两者是独立防线）。它内部自带限频与"有玩家才跑"的门。
        cn.autoforged.star_sword_mod_1785589476.helper.ContractProbe.tick(server);
        if (!ENABLED || server == null) {
            return;
        }
        long now = server.getTickCount();
        Set<UUID> seen = new java.util.HashSet<>();
        java.util.List<ServerPlayer> players;
        try {
            players = server.getPlayerList().getPlayers();
        } catch (Throwable t) {
            return;
        }
        for (ServerPlayer player : players) {
            try {
                seen.add(player.getUUID());
                if (EXISTENCE) {
                    ExistenceAuthority.observe(player, now);
                }
                if (TRIAGE) {
                    patrol(player, now);
                } else {
                    legacyPatrol(player, now);
                }
            } catch (Throwable t) {
                FAILED.incrementAndGet();
                ModLog.logThrottled("ProtectedEntityWatchdog.fail:" + player.getUUID(),
                        ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                        "ProtectedEntityWatchdog[层=看门狗] 巡检抛异常（已吞掉） | 玩家="
                                + ModLog.describe(player) + " 异常=" + t);
            }
        }

        // E0 增量：玩家已不在 PlayerList，但权威表仍认为"应该存在"——只要实例还在就继续巡检。
        if (EXISTENCE) {
            for (UUID id : ExistenceAuthority.expectedIds()) {
                if (seen.contains(id)) {
                    continue;
                }
                Object instance = ExistenceAuthority.instance(id);
                if (instance instanceof ServerPlayer player) {
                    ExistenceAuthority.noteMissing(id);
                    try {
                        if (TRIAGE) {
                            patrol(player, now);
                        } else {
                            legacyPatrol(player, now);
                        }
                    } catch (Throwable t) {
                        FAILED.incrementAndGet();
                        ModLog.logThrottled("ProtectedEntityWatchdog.fail.orphan:" + id,
                                ModLog.TICK_INTERVAL, ModLog.DEFENSE,
                                "ProtectedEntityWatchdog[层=看门狗] 掉出玩家列表的巡检抛异常（已吞掉）"
                                        + " | uuid=" + id + " 异常=" + t);
                    }
                } else {
                    ExistenceAuthority.noteMissing(id);
                }
            }
        }

        verifyPending(now);
        cleanupDeparted(now);
    }

    // ===================== E1/E2 统一链 =====================

    private static void patrol(ServerPlayer player, long now) {
        if (!SwordGuard.isProtected(player) || SwordGuard.isLeaving(player)
                || PlayerDefense.isLegitimateRemoval(player.getId())) {
            return;
        }
        if (player.connection == null || !player.connection.connection.isConnected()) {
            // 已经被踢/断线：不要往一个正在销毁的连接上恢复实体，等服务端重登重建。
            return;
        }
        UUID id = player.getUUID();
        int tickCount;
        try {
            tickCount = player.tickCount;
        } catch (Throwable t) {
            tickCount = -1;
        }
        Boolean tickAdvanced = tickAdvanced(id, tickCount);
        int previousTick = tickCount;

        // cheap 读：不扫 section（异常确认/验证时才扫，见 readStructure(includeSection=true)）。
        EntityIntegrityProbe.Structure structure =
                EntityIntegrityProbe.readStructure(player.serverLevel(), player, false);
        boolean superseded = isSuperseded(player);
        boolean expected = !EXISTENCE || ExistenceAuthority.isExpected(id);
        RemovalTriage.Inputs inputs = new RemovalTriage.Inputs(expected, superseded,
                structure.reasonPresent(), structure.inLookup(), structure.inTickList(),
                structure.inSection(), structure.inPlayers(), structure.playerListSame(),
                tickAdvanced);
        RemovalTriage.Decision decision = RemovalTriage.classify(inputs);

        switch (decision.verdict()) {
            case CONSISTENT -> {
                if (EXISTENCE) {
                    ExistenceAuthority.markStructurallyValid(id, now);
                }
                /* E6：结构完好 + 受保护 → 登记给 native 字段写闸门（removalReason/levelCallback 直写兜底）。 */
                NativeFieldGuard.arm(player);
            }
            case DEPARTED -> {
                // 合法离场：只清"应该恢复"的状态，绝不恢复；记录由 cleanupDeparted 回收。
                NativeFieldGuard.disarm(player);
                if (EXISTENCE && !SwordGuard.isLeaving(player)) {
                    ExistenceAuthority.forget(id);
                }
            }
            case SUPERSEDED -> {
                // 旧壳（同 UUID 新实例已顶替）：不恢复、不误报，只限频记一次。
                ModLog.logThrottled("ProtectedEntityWatchdog.superseded:" + id, ModLog.TICK_INTERVAL,
                        ModLog.DEFENSE, "ProtectedEntityWatchdog[层=分型] 旧壳（同 UUID 新实例已顶替），"
                                + "跳过恢复 | 玩家=" + ModLog.describe(player));
            }
            case UNKNOWN -> {
                RETRY_LATER.incrementAndGet();
                ModLog.logThrottled("ProtectedEntityWatchdog.unknown:" + id, ModLog.TICK_INTERVAL,
                        ModLog.DEFENSE, "ProtectedEntityWatchdog[层=分型] 结构读数不足，"
                                + "本轮不动作（不把读不到当成被移除） | 玩家=" + ModLog.describe(player)
                                + " 原因=" + decision.reason());
            }
            default -> handleAnomaly(player, now, decision, structure, inputs, previousTick);
        }
        LAST_TICK_COUNT.put(id, tickCount);
    }

    private static void handleAnomaly(ServerPlayer player, long now, RemovalTriage.Decision decision,
                                      EntityIntegrityProbe.Structure structure,
                                      RemovalTriage.Inputs inputs, int previousTick) {
        UUID id = player.getUUID();
        Long last = LAST_RECOVER_TICK.get(id);
        if (last != null && now - last < RECOVER_COOLDOWN_TICKS) {
            return; // 刚恢复过：下一轮再看（恢复幂等，避免每 tick 扫全量 section）
        }
        PendingVerify pending = PENDING.get(id);
        if (pending != null && now - pending.actionTick() < VERIFY_TIMEOUT_TICKS) {
            return; // 上一轮恢复还在验证窗口内：先看验证结果，避免连续重挂造成重复实体
        }
        DETECTED.incrementAndGet();
        ServerLevel level = player.serverLevel();
        String detail = applyAction(level, player, decision.action(), now);
        LAST_RECOVER_TICK.put(id, now);
        if (EXISTENCE) {
            ExistenceAuthority.noteRecovery(id, now);
        }
        if (decision.action() == RemovalTriage.Action.NONE
                || decision.action() == RemovalTriage.Action.RETRY_LATER
                || decision.action() == RemovalTriage.Action.DROP_EXPECTATION) {
            return;
        }
        PENDING.put(id, new PendingVerify(id, player, now, previousTick, decision.action()));
        /* E6：恢复动作之后重新登记 native 字段闸门（幂等）。 */
        NativeFieldGuard.arm(player);
        ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=" + decision.action()
                + "] 检测到受保护玩家结构异常（" + decision.verdict() + "），已执行恢复动作 | 玩家="
                + ModLog.describe(player) + " 原因=" + decision.reason() + " " + detail
                + " | " + stats());
    }

    /**
     * 按分型执行动作。返回人类可读的执行摘要（写进日志）。
     *
     * <p>动作之间不共享"重活"：理由还原只写一个字段；加 tick 表只调一次 {@code add}；
     * 玩家列表只做"补回 ServerLevel.players + 刷新区块票据"，<b>不伪造 PlayerList</b>
     * （那需要同时改私有 List/Map/连接表，伪造出来的是幽灵玩家，宁可记失败等重登）。
     */
    private static String applyAction(ServerLevel level, ServerPlayer player,
                                      RemovalTriage.Action action, long now) {
        return switch (action) {
            case RESTORE_REASON_ONLY -> {
                boolean ok = restoreRemovalReason(player);
                if (ok) {
                    REASON_RESTORED.incrementAndGet();
                } else {
                    FAILED.incrementAndGet();
                }
                yield "理由还原=" + ok;
            }
            case ADD_TICK -> {
                boolean ok = addToTickList(level, player);
                if (ok) {
                    TICK_RESTORED.incrementAndGet();
                } else {
                    FAILED.incrementAndGet();
                }
                yield "加回tick表=" + ok;
            }
            case RESTORE_PLAYER_LIST -> restorePlayerList(level, player);
            case FULL_REATTACH -> recoverFull(level, player);
            default -> "动作=" + action + "（无操作）";
        };
    }

    /** 补回 {@code ServerLevel.players} + 刷新区块票据；PlayerList 缺失只记录、不伪造。 */
    private static String restorePlayerList(ServerLevel level, ServerPlayer player) {
        StringBuilder detail = new StringBuilder();
        try {
            if (!level.players().contains(player)) {
                level.players().add(player);
                PLAYER_LIST_FIXED.incrementAndGet();
                detail.append(" level.players已补回");
            }
            level.updateSleepingPlayerList();
        } catch (Throwable t) {
            FAILED.incrementAndGet();
            detail.append(" level.players补回失败=").append(t);
        }
        try {
            // 公共入口：ServerChunkCache.move → ChunkMap.move → updatePlayerStatus（重新登记区块票据/追踪）
            level.getChunkSource().move(player);
            detail.append(" 区块票据已刷新");
        } catch (Throwable t) {
            detail.append(" 区块票据刷新失败=").append(t);
        }
        try {
            var server = level.getServer();
            if (server != null && server.getPlayerList().getPlayer(player.getUUID()) != player) {
                detail.append(" PlayerList身份缺失（不伪造，等重登重建）");
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return detail.toString();
    }

    /** 全链重挂：清残留身份 → 原版挂回入口 → 显式加回 tick 表 → 玩家列表/票据 → 验证。 */
    private static String recoverFull(ServerLevel level, ServerPlayer player) {
        StringBuilder detail = new StringBuilder();
        detail.append("inLookup=").append(identityInLookup(level, player));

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

        // ③ 挂回入口不保证 tick 表：显式加回（原实现缺这一步，被跳过时仍不会 tick）
        try {
            if (!inTickList(level, player)) {
                boolean added = addToTickList(level, player);
                detail.append(" 加回tick表=").append(added);
                if (added) {
                    TICK_RESTORED.incrementAndGet();
                }
            }
        } catch (Throwable t) {
            detail.append(" 加回tick表失败=").append(t);
        }

        // ④ 玩家列表 + 区块票据/tracking
        detail.append(restorePlayerList(level, player));
        return detail.toString();
    }

    // ===================== E3 验证 =====================

    private static void verifyPending(long now) {
        if (PENDING.isEmpty()) {
            return;
        }
        for (Map.Entry<UUID, PendingVerify> entry : PENDING.entrySet()) {
            PendingVerify pending = entry.getValue();
            if (now - pending.actionTick() < VERIFY_DELAY_TICKS) {
                continue;
            }
            PENDING.remove(entry.getKey());
            ServerPlayer player = pending.player();
            if (player == null || !SwordGuard.isProtected(player)) {
                continue;
            }
            try {
                ServerLevel level = player.serverLevel();
                int tickCount = player.tickCount;
                Boolean tickAdvanced = tickCount > pending.tickCountAtAction() ? Boolean.TRUE : Boolean.FALSE;
                EntityIntegrityProbe.Structure structure =
                        EntityIntegrityProbe.readStructure(level, player, true);
                RemovalTriage.Inputs after = new RemovalTriage.Inputs(true, false,
                        structure.reasonPresent(), structure.inLookup(), structure.inTickList(),
                        structure.inSection(), structure.inPlayers(), structure.playerListSame(),
                        tickAdvanced);
                RemovalTriage.VerifyResult result = RemovalTriage.verify(after);
                if (result.ok()) {
                    VERIFIED.incrementAndGet();
                    NativeFieldGuard.arm(player);
                    if (EXISTENCE) {
                        ExistenceAuthority.markStructurallyValid(entry.getKey(), now);
                    }
                    ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=恢复验证] 恢复验证通过 | 玩家="
                            + ModLog.describe(player) + " 动作=" + pending.action()
                            + " 判据=" + result.detail());
                } else {
                    VERIFY_FAILED.incrementAndGet();
                    // 失败退避：恢复不成立时不要每 5 tick 重复全链扫描/刷日志（拉锯场景会放大开销）。
                    // 写入"未来时刻"= 让 cooldown 判定在接下来 FAILED_RETRY_BACKOFF_TICKS tick 内都成立。
                    LAST_RECOVER_TICK.put(entry.getKey(), now + FAILED_RETRY_BACKOFF_TICKS);
                    ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=恢复验证] 恢复验证失败"
                            + "（不当作已恢复，退避 " + FAILED_RETRY_BACKOFF_TICKS + " tick 后重试） | 玩家="
                            + ModLog.describe(player) + " 动作=" + pending.action()
                            + " 缺失=" + result.detail());
                }
            } catch (Throwable t) {
                VERIFY_FAILED.incrementAndGet();
                ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=恢复验证] 验证过程抛异常 | 玩家="
                        + ModLog.describe(player) + " 异常=" + t);
            }
        }
        // 超时未验证（实例消失/GC）：判失败并清掉，避免无限挂起。
        for (PendingVerify pending : PENDING.values()) {
            if (now - pending.actionTick() > VERIFY_TIMEOUT_TICKS) {
                PENDING.remove(pending.uuid());
                VERIFY_FAILED.incrementAndGet();
                ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=恢复验证] 待验证记录超时（"
                        + VERIFY_TIMEOUT_TICKS + " tick），判失败 | uuid=" + pending.uuid()
                        + " 动作=" + pending.action());
            }
        }
    }

    /** 清掉"合法离场"的权威记录（按 UUID 的表不能只增不减）。 */
    private static void cleanupDeparted(long now) {
        if (!EXISTENCE) {
            return;
        }
        for (UUID id : ExistenceAuthority.departedIds(now - DEPARTED_RETENTION_TICKS)) {
            ExistenceAuthority.forget(id);
        }
    }

    // ===================== 旧版逻辑（triage=false 时的回退，行为与改前一致） =====================

    private static void legacyPatrol(ServerPlayer player, long now) {
        if (!SwordGuard.isProtected(player) || SwordGuard.isLeaving(player)
                || PlayerDefense.isLegitimateRemoval(player.getId())) {
            return;
        }
        if (player.connection == null || !player.connection.connection.isConnected()) {
            return;
        }
        ServerLevel level = player.serverLevel();

        // 移除理由巡检（不依赖玩家 tick）
        Entity.RemovalReason raw = rawRemovalReason(player);
        if (raw != null) {
            if (restoreRemovalReason(player)) {
                REASON_RESTORED.incrementAndGet();
                ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=移除理由巡检] 检测到受保护玩家"
                        + "被写入白名单外的移除理由，已还原为 null（服务器 tick 路径，不依赖玩家 tick） | 玩家="
                        + ModLog.describe(player) + " 移除理由=" + raw);
            }
        }

        boolean inLookup = identityInLookup(level, player);
        boolean inPlayers = level.players().contains(player);
        boolean inTickList = inTickList(level, player);
        if (inLookup && inPlayers && inTickList) {
            return;
        }
        Long last = LAST_RECOVER_TICK.get(player.getUUID());
        if (last != null && now - last < RECOVER_COOLDOWN_TICKS) {
            return;
        }
        if (inLookup && inPlayers) {
            LAST_RECOVER_TICK.put(player.getUUID(), now);
            boolean ok = addToTickList(level, player);
            if (ok) {
                TICK_RESTORED.incrementAndGet();
                ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=调度恢复] 受保护玩家仍在查询表但"
                        + "被移出 tick 表，已重新加入调度（不重建结构） | 玩家=" + ModLog.describe(player)
                        + " | " + stats());
            } else {
                FAILED.incrementAndGet();
            }
            return;
        }
        DETECTED.incrementAndGet();
        LAST_RECOVER_TICK.put(player.getUUID(), now);
        recoverFull(level, player);
        ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=重挂载] 检测到受保护玩家被从世界结构中抹除，"
                + "已尝试重新挂载 | 玩家=" + ModLog.describe(player) + " | " + stats());
    }

    // ===================== 结构读取/写入辅助 =====================

    private static Boolean tickAdvanced(UUID id, int currentTick) {
        Integer previous = LAST_TICK_COUNT.get(id);
        if (previous == null || currentTick < 0) {
            return null;
        }
        return currentTick > previous;
    }

    /** 是否"被同 UUID 的新实例顶替的旧壳"（注意：不在玩家列表里但 getPlayer 为 null 不算旧壳）。 */
    private static boolean isSuperseded(ServerPlayer player) {
        try {
            var server = player.serverLevel().getServer();
            if (server == null) {
                return false;
            }
            ServerPlayer current = server.getPlayerList().getPlayer(player.getUUID());
            return current != null && current != player;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean inTickList(ServerLevel level, ServerPlayer player) {
        try {
            Object tickList = entityTickList(level);
            if (tickList instanceof EntityTickList list) {
                return list.contains(player);
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return true; // 读不到算"还在"，避免误判
    }

    private static boolean addToTickList(ServerLevel level, ServerPlayer player) {
        try {
            Object tickList = entityTickList(level);
            if (tickList instanceof EntityTickList list) {
                // EntityTickList.add 是幂等 put（内部会先确保不在迭代中）
                list.add(player);
                return list.contains(player);
            }
        } catch (Throwable t) {
            ModLog.log(ModLog.DEFENSE, "ProtectedEntityWatchdog[层=调度恢复] 重新加入 tick 表失败 | 玩家="
                    + ModLog.describe(player) + " 异常=" + t);
        }
        return false;
    }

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
            return true; // 读不到就当作"还在"，避免把正常状态误判成被移除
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
        LAST_TICK_RAN = Long.MIN_VALUE;
        LAST_RECOVER_TICK.clear();
        LAST_TICK_COUNT.clear();
        PENDING.clear();
        ExistenceAuthority.clearAll();
        NativeFieldGuard.clearAll();
    }
}
