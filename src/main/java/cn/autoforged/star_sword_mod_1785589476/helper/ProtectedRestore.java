package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.entity.LivingEntity;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>服务端 L1 数据恢复</b>（名字无关，默认开）。
 *
 * <p>对每个受保护玩家做"当前值 vs 我方快照"的差异恢复：
 * <ul>
 *   <li>饥饿 / 饱和度回我方快照；</li>
 *   <li>飞行（{@code abilities.mayfly/flying}）回快照，且<b>仅当快照允许</b>；</li>
 *   <li>{@code hurtTime / deathTime / invulnerableTime} 在检测到死亡类异常时归 0；</li>
 *   <li>{@code dead} 布尔：权威血量 &gt; 0 时强制 false；</li>
 *   <li>命中我方登记的可疑 boolean 持久化键才清除，并记键名；</li>
 *   <li>时停类 gamerule：默认<b>只报不改</b>，配置显式开启才恢复。</li>
 * </ul>
 *
 * <p><b>不引用对手任何标识</b>：可疑键来自配置（{@link DeathTrapPolicy#suspiciousKeys()}，默认空），
 * gamerule 全是 vanilla。恢复动作每一条都留日志；单轮超 2ms 打 {@code deathtrap.restore.slow}。
 */
public final class ProtectedRestore {

    private static final Map<UUID, DeathTrapPolicy.Snapshot> SNAPSHOTS = new ConcurrentHashMap<>();
    private static final Map<GameRules.Key<?>, String> GAMERULE_BASELINE = new HashMap<>();
    private static final Set<String> GAMERULE_REPORTED = new HashSet<>();

    private static volatile Field deadField;
    private static volatile boolean deadFieldResolved;

    /** 上一次采样的 server tick 心跳；{@code -1} = 还没有基线（加载期门，见 ④）。 */
    private static volatile long lastObservedTick = -1L;
    /** 加载期的"只登记"提示只打一次，避免每 tick 刷屏（这不是告警，只是可见性）。 */
    private static volatile boolean loadingGateLogged;
    /**
     * 进入稳态后的轮数。首轮仍可能带着类加载/基线初始化的成本，slow 从第 2 轮稳态开始统计。
     */
    private static volatile int stableTicks;

    private static final List<GameRules.Key<?>> WATCHED_RULES = List.of(
            GameRules.RULE_DAYLIGHT,
            GameRules.RULE_WEATHER_CYCLE,
            GameRules.RULE_DOFIRETICK,
            GameRules.RULE_DOMOBSPAWNING,
            GameRules.RULE_RANDOMTICKING);

    private ProtectedRestore() {
    }

    /** 登录：丢弃旧快照，等第一次正常观测重建（跨重启不残留）。 */
    public static void onLogin(ServerPlayer player) {
        if (player != null) {
            SNAPSHOTS.remove(player.getUUID());
        }
    }

    /** 登出/换存档：连同可疑键的"已清除"记忆一起清空。 */
    public static void onLogout(ServerPlayer player) {
        if (player != null) {
            SNAPSHOTS.remove(player.getUUID());
        }
    }

    /** 停机清理。 */
    public static void clearAll() {
        SNAPSHOTS.clear();
        GAMERULE_BASELINE.clear();
        GAMERULE_REPORTED.clear();
        // 下一轮启动重新从"加载期"开始，不能沿用上一进程/上一存档的心跳基线。
        lastObservedTick = -1L;
        loadingGateLogged = false;
        stableTicks = 0;
    }

    /** 服务器 tick END 调用（在玩家 tick 之后，保证同 tick 内回到权威值）。 */
    public static void tick(MinecraftServer server) {
        if (server == null || !DeathTrapPolicy.enabled()) {
            return;
        }
        // ④ 加载期门：复用 ⑦ 的 tick 心跳（每个 server tick START 由 AgentHooks.noteServerTick 加一）。
        // 心跳还没开始前进 = 加载/注册期：只登记快照与 gamerule 基线，不写回、不告警。
        long curTick = AgentHooks.serverTickCount();
        DeathTrapPolicy.RestoreGate gate = DeathTrapPolicy.restoreGate(curTick, lastObservedTick);
        lastObservedTick = Math.max(lastObservedTick, curTick);
        boolean stable = gate.allowRestore();
        if (!stable) {
            stableTicks = 0;
        } else {
            stableTicks++;
        }
        if (!stable && !loadingGateLogged) {
            loadingGateLogged = true;
            ModLog.defense("deathtrap.restore.gate phase=" + gate.phase()
                    + " reason=" + gate.reason()
                    + " detail=register-only（加载期只登记，不修、不告警）", null, "");
        } else if (stable && loadingGateLogged) {
            loadingGateLogged = false;
            ModLog.defense("deathtrap.restore.gate phase=stable reason=stable detail=repair-enabled", null, "");
        }
        long start = System.nanoTime();
        try {
            observeGamerules(server, stable);
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (stable) {
                    tickPlayer(player);
                } else {
                    registerPlayerOnly(player);
                }
            }
        } catch (Throwable t) {
            ModLog.defense("deathtrap.restore.error " + t.getClass().getSimpleName(), null, "");
        } finally {
            long took = System.nanoTime() - start;
            // slow 只在稳态上报，且跳过进入稳态后的第一轮（那一轮还在加载判据类/初始化基线）。
            if (stable && stableTicks > 1 && took > DeathTrapPolicy.SLOW_RESTORE_NANOS) {
                ModLog.defenseThrottled("deathtrap.restore.slow", 20,
                        "deathtrap.restore.slow tookMs=" + (took / 1_000_000.0)
                                + " thresholdMs=2", null, "");
            }
        }
    }

    /** 只读观测一轮（加载期用）：只刷新我方快照，不写回任何字段。 */
    private static void registerPlayerOnly(ServerPlayer player) {
        if (player == null || !SwordGuard.isProtected(player)) {
            return;
        }
        DeathTrapPolicy.Observed now = observe(player);
        DeathTrapPolicy.Snapshot snapshot = SNAPSHOTS.get(player.getUUID());
        if (snapshot == null || DeathTrapPolicy.shouldRefreshSnapshot(now)) {
            SNAPSHOTS.put(player.getUUID(), new DeathTrapPolicy.Snapshot(
                    now.foodLevel(), now.saturation(), now.mayfly(), now.flying(), now.tick()));
        }
    }

    private static void tickPlayer(ServerPlayer player) {
        if (player == null || !SwordGuard.isProtected(player)) {
            return;
        }
        long tick = player.tickCount;
        float authority = authorityHealth(player);
        DeathTrapPolicy.Observed now = observe(player);

        DeathTrapPolicy.Snapshot snapshot = SNAPSHOTS.get(player.getUUID());
        if (snapshot == null || DeathTrapPolicy.shouldRefreshSnapshot(now)) {
            snapshot = new DeathTrapPolicy.Snapshot(now.foodLevel(), now.saturation(),
                    now.mayfly(), now.flying(), tick);
            SNAPSHOTS.put(player.getUUID(), snapshot);
        }

        DeathTrapPolicy.Plan plan = DeathTrapPolicy.plan(snapshot, now);
        if (!plan.empty()) {
            apply(player, plan, authority);
        }
        scrubSuspiciousKeys(player);
    }

    /** 把服务端玩家读成一份纯数据观测（加载期与稳态共用同一判据）。 */
    private static DeathTrapPolicy.Observed observe(ServerPlayer player) {
        return new DeathTrapPolicy.Observed(
                player.getFoodData().getFoodLevel(),
                player.getFoodData().getSaturationLevel(),
                player.getAbilities().mayfly,
                player.getAbilities().flying,
                player.hurtTime,
                player.deathTime,
                player.invulnerableTime,
                isDeadFlag(player),
                authorityHealth(player),
                player.tickCount);
    }

    private static void apply(ServerPlayer player, DeathTrapPolicy.Plan plan, float authority) {
        List<String> fields = new ArrayList<>(8);
        try {
            if (plan.food()) {
                player.getFoodData().setFoodLevel(plan.foodLevel());
                player.getFoodData().setSaturation(plan.saturation());
                fields.add("food=" + plan.foodLevel() + "/" + plan.saturation());
            }
            if (plan.flight()) {
                if (plan.mayfly()) {
                    player.getAbilities().mayfly = true;
                }
                if (plan.flying()) {
                    player.getAbilities().flying = true;
                }
                player.onUpdateAbilities();
                fields.add("flight=" + plan.mayfly() + "/" + plan.flying());
            }
            if (plan.deathFields()) {
                player.hurtTime = 0;
                player.deathTime = 0;
                player.invulnerableTime = 0;
                fields.add("deathFields=0/0/0");
            }
            if (plan.forceAliveFlag() && setDeadFlag(player, false)) {
                fields.add("dead=false");
            }
        } catch (Throwable t) {
            fields.add("error=" + t.getClass().getSimpleName());
        }
        if (fields.isEmpty()) {
            return;
        }
        DeathTrapStats.noteRestore();
        // 任何恢复都留一行；重复拉锯按 40t 限频，避免刷屏但不丢事件。
        ModLog.defenseThrottled("deathtrap.restore." + player.getUUID(), 40,
                "deathtrap.restore player=" + player.getGameProfile().getName()
                        + " hp=" + authority + " fields=" + String.join(",", fields),
                player, "");
    }

    /**
     * 只清"我方登记过"的 boolean 持久化键；未登记的一个都不动。
     * 清除的键名一定写进日志，供运维把它加入/移出配置。
     */
    private static void scrubSuspiciousKeys(ServerPlayer player) {
        Set<String> configured = DeathTrapPolicy.suspiciousKeys();
        if (configured.isEmpty()) {
            return;
        }
        try {
            var tag = player.getPersistentData();
            if (tag == null || tag.isEmpty()) {
                return;
            }
            for (String key : new ArrayList<>(tag.getAllKeys())) {
                if (!DeathTrapPolicy.isSuspiciousKey(key)) {
                    continue;
                }
                if (!tag.getBoolean(key)) {
                    continue;
                }
                tag.remove(key);
                DeathTrapStats.noteSuspiciousKeyCleared();
                ModLog.defense("deathtrap.restore.flag key=" + key,
                        player, "value=true cleared=1");
            }
        } catch (Throwable ignored) {
            // 持久化数据不可读时不影响其它恢复
        }
    }

    // ===================== 时停类全局改动（默认只报不改） =====================

    private static void observeGamerules(MinecraftServer server, boolean allowRestore) {
        if (server == null) {
            return;
        }
        GameRules rules = server.getGameRules();
        if (rules == null) {
            return;
        }
        if (GAMERULE_BASELINE.isEmpty()) {
            for (GameRules.Key<?> key : WATCHED_RULES) {
                try {
                    GAMERULE_BASELINE.put(key, rules.getRule(key).serialize());
                } catch (Throwable ignored) {
                }
            }
            ModLog.defense("deathtrap.gamerule baseline=" + GAMERULE_BASELINE.size()
                    + " restore=" + DeathTrapPolicy.restoreGamerules(), null, "");
            return;
        }
        if (!allowRestore) {
            // 加载期：基线已登记，但漂移只登记不处置，也不打“只报不改”的告警行。
            return;
        }
        for (Map.Entry<GameRules.Key<?>, String> entry : GAMERULE_BASELINE.entrySet()) {
            String baseline = entry.getValue();
            String current;
            try {
                current = rules.getRule(entry.getKey()).serialize();
            } catch (Throwable t) {
                continue;
            }
            if (baseline == null || baseline.equals(current)) {
                continue;
            }
            if (DeathTrapPolicy.restoreGamerules()) {
                try {
                    restoreRule(server, rules, entry.getKey(), baseline);
                    ModLog.defense("deathtrap.restore.gamerule rule=" + entry.getKey()
                            + " from=" + current + " to=" + baseline, null, "");
                } catch (Throwable t) {
                    ModLog.defense("deathtrap.restore.gamerule.fail rule=" + entry.getKey()
                            + " reason=" + t.getClass().getSimpleName(), null, "");
                }
            } else if (GAMERULE_REPORTED.add(entry.getKey().toString())) {
                // 默认策略：只报不改，避免与其它模组的良性设置冲突。
                ModLog.defense("deathtrap.observe.gamerule rule=" + entry.getKey()
                        + " now=" + current + " baseline=" + baseline
                        + "（默认只报不改；-D" + DeathTrapPolicy.PROP_RESTORE_GAMERULES + "=true 才恢复）",
                        null, "");
            }
        }
    }

    /** 按 vanilla 规则类型写回基线的序列化值（deserialize 是 protected，不能直接用）。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void restoreRule(MinecraftServer server, GameRules rules,
                                    GameRules.Key key, String value) {
        GameRules.Value rule = rules.getRule(key);
        if (rule instanceof GameRules.BooleanValue bool) {
            bool.set(Boolean.parseBoolean(value), server);
            return;
        }
        if (rule instanceof GameRules.IntegerValue integer) {
            integer.set(Integer.parseInt(value), server);
            return;
        }
        throw new IllegalArgumentException("unsupported-rule-type:" + rule.getClass().getSimpleName());
    }

    // ===================== vanilla 字段访问 =====================
    /**
     * 服务端权威血量：优先我方旁路（{@code REAL_HEALTH}），没有记录时才读语义层。
     * 绝不拿 {@code player.getHealth()} 当判据（它可能已被替换）。
     */
    public static float authorityHealth(ServerPlayer player) {
        try {
            if (PlayerDefense.hasRealHealth(player)) {
                return PlayerDefense.getRealHealth(player, Float.NaN);
            }
        } catch (Throwable ignored) {
        }
        try {
            return cn.autoforged.star_sword_mod_1785589476.hijack.authority.HealthAuthority.read(player);
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    public static boolean isDeadFlag(LivingEntity entity) {
        Field field = deadField();
        if (field == null || entity == null) {
            return false;
        }
        try {
            return field.getBoolean(entity);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean setDeadFlag(LivingEntity entity, boolean value) {
        Field field = deadField();
        if (field == null || entity == null) {
            return false;
        }
        try {
            field.setBoolean(entity, value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Field deadField() {
        if (!deadFieldResolved) {
            synchronized (ProtectedRestore.class) {
                if (!deadFieldResolved) {
                    deadField = ReflectionHelper.findFieldCompat(LivingEntity.class, "f_20890_", "dead");
                    deadFieldResolved = true;
                }
            }
        }
        return deadField;
    }
}
